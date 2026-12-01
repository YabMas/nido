(ns nido.coordinator.daemon.held-fires
  "What an open breaker held back, waiting for a person: one record per (project, trigger,
   envelope identity) under the coordinator's home at held/, apart from the source queue, the
   retry store and every adapter's state.

   A record holds the trigger, the identity, the item's ref, the payload, when it was held, and
   one :state — :held (awaiting a person's decision), :firing (a person chose Fire; the intake
   host has yet to release it), :fired (released), :discarded (a person chose Discard) or
   :superseded (a newer identity for the same item took its place, named in :superseded-by).

   Nothing here fires anything: a person's Fire only marks a record :firing, and the intake host
   releases it. Every write is one locked update of one record's file, so a decision made from
   the dashboard or a terminal and the intake host's pass never lose each other's writes."
  (:require
   [babashka.fs :as fs]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.io :as io])
  (:import (java.security MessageDigest)))

(defn- sha1 [^String s]
  (let [md (MessageDigest/getInstance "SHA-1")]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md (.getBytes s "UTF-8"))))))

(defn- held-dir [] (str (fs/path (cstate/coordinator-dir) "held")))

(defn- path-of [project trigger identity]
  (str (fs/path (held-dir) (str (sha1 (str (name project) "|" (name trigger) "|" identity)) ".edn"))))

(defn- update-record!
  "Apply `f` to the record of (project trigger identity) as one locked update; answer what was
   written. `f` answering nil leaves an absent record absent."
  [project trigger identity f]
  (fs/create-dirs (held-dir))
  (io/update-edn! (path-of project trigger identity) f))

(defn ^{:malli/schema [:=> [:cat :any :any :string] [:maybe :HeldFire]]}
  record
  "The held record of `trigger`'s fire of envelope `identity` in `project`, or nil."
  [project trigger identity]
  (io/read-edn (path-of project trigger identity)))

(defn- records []
  (let [d (held-dir)]
    (if-not (fs/exists? d)
      []
      (->> (fs/glob d "*.edn")
           (keep #(try (io/read-edn (str %)) (catch Exception _ nil)))
           (sort-by (juxt :held-at :identity))
           vec))))

(def ^:private awaiting-states #{:held :firing})

(defn ^{:malli/schema [:=> [:cat :map] [:enum :held :repeat]]}
  hold!
  "Store fire `fire` — {:project :trigger :identity :ref :payload} — that its trigger's breaker held
   back, as :held. Answers :held, or :repeat — writing nothing — when its identity already holds a
   record, in any state."
  [{:keys [project trigger identity ref payload]}]
  (let [project (keyword (name project))
        trigger (keyword (name trigger))
        held?   (volatile! false)]
    (update-record! project trigger identity
                    (fn [existing]
                      (or existing
                          (do (vreset! held? true)
                              {:project project :trigger trigger :identity identity :ref ref
                               :payload (or payload {}) :held-at (clock/now-iso) :state :held}))))
    (if @held? :held :repeat)))

(defn ^{:malli/schema [:=> [:cat] [:vector :HeldFire]]}
  awaiting
  "Every record awaiting a decision or its release — :held and :firing — oldest held first."
  []
  (filterv #(awaiting-states (:state %)) (records)))

(defn ^{:malli/schema [:=> [:cat :any :any [:maybe :string] :string] :any]}
  supersede!
  "Make every :held and :firing record of item `ref` under `project`'s `trigger`, other than
   `identity`'s own, :superseded by `identity`. An item with no ref supersedes nothing."
  [project trigger ref identity]
  (when ref
    (let [project (keyword (name project))
          trigger (keyword (name trigger))]
      (doseq [r (awaiting)
              :when (and (= project (:project r)) (= trigger (:trigger r))
                         (= ref (:ref r)) (not= identity (:identity r)))]
        (update-record! project trigger (:identity r)
                        (fn [cur]
                          (if (awaiting-states (:state cur))
                            (assoc cur :state :superseded :superseded-by identity
                                   :superseded-at (clock/now-iso))
                            cur)))))))

(defn- decide-held! [project trigger identity decision]
  (let [refusal (volatile! nil)
        written (update-record! project trigger identity
                                (fn [cur]
                                  (if (not= :held (:state cur))
                                    (do (vreset! refusal (str "the fire is " (some-> (:state cur) name)
                                                              ", not awaiting a decision"))
                                        cur)
                                    (assoc cur
                                           :state (if (= :fire decision) :firing :discarded)
                                           :decided-at (clock/now-iso)))))]
    (if-let [why @refusal] {:refused why} written)))

(defn ^{:malli/schema [:=> [:cat :any :any :string [:enum :fire :discard]] :map]}
  decide!
  "A person's decision on a :held record: :fire makes it :firing, :discard makes it :discarded.
   Answers the record written, or {:refused why} — writing nothing — on a record that is absent
   or not :held."
  [project trigger identity decision]
  (if-not (record project trigger identity)
    ;; Asked before the update, so a refusal writes no file: a record, once written, is never
    ;; removed, so its absence here is its absence under the lock too.
    {:refused "no fire is held under that identity"}
    (decide-held! project trigger identity decision)))

(defn ^{:malli/schema [:=> [:cat :HeldFire] :any]}
  fired!
  "Make `rec`'s :firing record :fired, once the intake host's dispatch of it returned without the
   breaker holding it again. A record in any other state is left as it stands."
  [rec]
  (update-record! (:project rec) (:trigger rec) (:identity rec)
                  (fn [cur]
                    (if (= :firing (:state cur))
                      (assoc cur :state :fired :fired-at (clock/now-iso))
                      cur))))
