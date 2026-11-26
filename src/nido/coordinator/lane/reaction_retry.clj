(ns nido.coordinator.lane.reaction-retry
  "The retry rule: a reaction to an admitted event that failed while its item did not change is
   attempted again, beside the once-only intake rather than inside it.

   A REACTION is the unit a trigger-routed fire opened or the run it started. A trigger opts its
   reactions in by data alone — `:retry true`, or {:attempts :backoff :ceiling} (`policy`). A
   reaction that failed is attempted again after :backoff doubled per attempt made, capped at
   :ceiling, at most :attempts times (5m, 2h and 5 by default). Past the cap it is put to the
   person: a :blocker on the reaction's owner workstream, options \"Try again\" and \"Let it be\".

   This namespace holds the rule and its state; the intake host holds the world. The host arms a
   reaction when an opted-in fire opens it, tells the rule how each armed reaction ended, asks it
   which attempts are due, dispatches them through the same guards as a first fire, and writes
   the blockers it answers. The rule never calls deliver!, writes an envelope or reaches an
   adapter: admission stays once per event identity whether or not a retry of it is pending.

   STATE is one record per reaction under nido's home, keyed by (project, trigger, envelope
   identity) — never by ref — holding the attempts made, when the next is due, the item's ref, the
   owner workstream once it has one, the blockers it kept, and one :state of :pending, :settled,
   :exhausted, :superseded or :dropped. A :pending record is either awaiting its reaction's outcome
   (:awaiting? true) or due at :due-at. A restart resumes every :pending record where it was.

   Nothing here names a source type, a trigger or a skill. A skill may register one settled?
   predicate (`register-settled!`), which reads only nido's own records and is called with the
   entries the rule itself caused on the owner, which it leaves out."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.source.registry :as sources]
   [nido.platform.io :as io])
  (:import (java.security MessageDigest)))

;; ── the declaration ──────────────────────────────────────────────────────────

(def ^:private default-policy {:attempts 5 :backoff "5m" :ceiling "2h"})

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  policy
  "A trigger's :retry declaration as {:attempts :backoff-ms :ceiling-ms}, or nil when it does not
   opt in."
  [declaration]
  (when declaration
    (let [{:keys [attempts backoff ceiling]} (merge default-policy (when (map? declaration) declaration))]
      {:attempts   attempts
       :backoff-ms (sources/duration-ms backoff)
       :ceiling-ms (sources/duration-ms ceiling)})))

(defn ^{:malli/schema [:=> [:cat :map :int] :int]}
  delay-ms
  "How long attempt `n` (1-based) waits after its reaction failed: :backoff doubled per attempt
   already made, capped at :ceiling."
  [{:keys [backoff-ms ceiling-ms]} n]
  (long (min ceiling-ms (* backoff-ms (Math/pow 2 (max 0 (dec n)))))))

;; ── settled? predicates ──────────────────────────────────────────────────────

(defonce ^:private !settled (atom {}))

(defn ^{:malli/schema [:=> [:cat :keyword :any] :any]}
  register-settled!
  "Register `pred` — (fn [project payload caused-seqs] → boolean) — as how the rule tells a
   reaction of skill `skill` settled: from nido's own records alone, leaving out the entries whose
   seqs are in `caused-seqs`, which the rule itself caused on the owner."
  [skill pred]
  (swap! !settled assoc skill pred)
  nil)

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  settled-fn
  "The settled? predicate `skill` registered, or nil."
  [skill]
  (get @!settled (some-> skill keyword)))

;; ── records ──────────────────────────────────────────────────────────────────

(defn- sha1 [^String s]
  (let [md (MessageDigest/getInstance "SHA-1")]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md (.getBytes s "UTF-8"))))))

(defn- retry-dir [] (str (fs/path (cstate/coordinator-dir) "retry")))

(defn- path-of [project trigger identity]
  (str (fs/path (retry-dir) (str (sha1 (str (name project) "|" (name trigger) "|" identity)) ".edn"))))

(defn ^{:malli/schema [:=> [:cat :any :any :string] [:maybe :map]]}
  record
  "The retry record of the reaction of `trigger` to envelope `identity` in `project`, or nil."
  [project trigger identity]
  (io/read-edn (path-of project trigger identity)))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  records
  "Every retry record, oldest armed first."
  []
  (let [d (retry-dir)]
    (if-not (fs/exists? d)
      []
      (->> (fs/glob d "*.edn") (keep #(try (io/read-edn (str %)) (catch Exception _ nil)))
           (sort-by (juxt :armed-at :identity)) vec))))

(defn- update-record!
  "Apply `f` to the record of (project trigger identity) as one serialised update; answer the
   record written. `f` may answer nil to leave it absent."
  [project trigger identity f]
  (io/update-edn! (path-of project trigger identity) f))

(defn- k [{:keys [project trigger identity]}] [project trigger identity])

;; ── the rule ─────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  arm!
  "Arm the reaction a fire just opened: {:project :trigger :identity :ref :payload :skill :policy
   :target :owner}, :target what the host will read its outcome from and :owner its owner
   workstream where it has one. Answers its record; a reaction already armed is answered as it
   stands, so a fire dispatched again arms nothing twice."
  [{:keys [project trigger identity] :as reaction}]
  (update-record! (name project) (name trigger) identity
                  (fn [existing]
                    (or existing
                        (-> (select-keys reaction [:ref :payload :skill :policy :target :owner])
                            (assoc :project (name project) :trigger (name trigger) :identity identity
                                   :state :pending :awaiting? true :attempts 0 :blockers []
                                   :armed-at (clock/now-iso)))))))

(defn ^{:malli/schema [:=> [:cat :map :keyword [:? :any]] [:maybe :keyword]]}
  ended!
  "Tell the rule how an awaited reaction ended — :settled, or :failed with `how` (what the host
   read of its last turn). Answers what follows: :settled; :owed, an attempt now scheduled after
   its delay; or :exhausted, its attempts at the cap, for the host to ask the person about
   (`exhausted!`). A record not awaiting an outcome is left as it stands and answered nil."
  [r outcome & [how]]
  (let [now     (System/currentTimeMillis)
        applied (volatile! false)
        out     (update-record! (:project r) (:trigger r) (:identity r)
                                (fn [{:keys [state awaiting? attempts policy] :as rec}]
                                  (if-not (and (= :pending state) awaiting?)
                                    rec
                                    (do (vreset! applied true)
                                        (cond
                                          (= :settled outcome)
                                          (assoc rec :state :settled :awaiting? false :settled-at (clock/now-iso))
                                          (>= attempts (:attempts policy))
                                          (assoc rec :awaiting? false :at-cap? true :last-outcome how)
                                          :else
                                          (assoc rec :awaiting? false :last-outcome how
                                                 :due-at (str (java.time.Instant/ofEpochMilli
                                                               (+ now (delay-ms policy (inc attempts)))))))))))]
    (when @applied
      (cond (= :settled (:state out)) :settled
            (:at-cap? out)            :exhausted
            :else                     :owed))))

(defn ^{:malli/schema [:=> [:cat [:? :any]] [:vector :map]]}
  due
  "The attempts owed now: each :pending record not awaiting an outcome, its delay elapsed and its
   cap not reached, as {:record :attempt}, :attempt the number it is admitted under."
  [& [now-ms]]
  (let [now (or now-ms (System/currentTimeMillis))]
    (vec (for [{:keys [state awaiting? at-cap? due-at attempts] :as r} (records)
               :when (and (= :pending state) (not awaiting?) (not at-cap?) due-at
                          (<= (.toEpochMilli (java.time.Instant/parse due-at)) now))]
           {:record r :attempt (inc attempts)}))))

(defn ^{:malli/schema [:=> [:cat :map :int :map] :map]}
  attempted!
  "Record that attempt `n` was admitted on `target`: the reaction is awaited again. Recording the
   same attempt twice — one interrupted after its admission and dispatched again under its own
   key — counts it once."
  [r n target]
  (update-record! (:project r) (:trigger r) (:identity r)
                  (fn [rec]
                    (if (= n (inc (:attempts rec)))
                      (-> rec (assoc :attempts n :awaiting? true :target target) (dissoc :due-at))
                      rec))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  settle!
  "Settle a reaction whose owner closed or a person deactivated: it is neither attempted nor asked."
  [r]
  (update-record! (:project r) (:trigger r) (:identity r)
                  #(assoc % :state :settled :awaiting? false :settled-at (clock/now-iso))))

(defn- unanswered-blocker [rec] (when (= :exhausted (:state rec)) (last (:blockers rec))))

(defn ^{:malli/schema [:=> [:cat :any :any [:maybe :string] :string] [:vector :map]]}
  supersede!
  "A newer identity `identity` for item `ref` opened its reaction under `trigger`: every :pending
   or :exhausted record of an older identity for the same project, trigger and ref becomes
   :superseded. Answers the kept blockers that may stand unanswered, as [{:owner :seq}], for the
   host to answer. An item with no ref is superseded by nothing."
  [project trigger ref identity]
  (if-not ref
    []
    (vec (for [r (records)
               :when (and (= (name project) (:project r)) (= (name trigger) (:trigger r))
                          (= ref (:ref r)) (not= identity (:identity r))
                          (#{:pending :exhausted} (:state r)))
               :let [blocker (unanswered-blocker r)]
               :when (do (update-record! (:project r) (:trigger r) (:identity r)
                                         #(assoc % :state :superseded :awaiting? false
                                                 :superseded-by identity))
                         blocker)]
           {:owner (:owner r) :seq blocker}))))

(defn- blocker-body [{:keys [trigger ref identity attempts last-outcome]}]
  (let [item (or ref identity)]
    {:format  :blocker
     :summary (str "nido's " trigger " trigger reacted to " item " and the reaction failed "
                   (inc attempts) " time" (when (pos? attempts) "s")
                   " — the first fire and " attempts " retr" (if (= 1 attempts) "y" "ies")
                   ", the last ending " (name (or last-outcome :unknown)) ". The item has not changed "
                   "since, so nothing will try it again unless you say so.")
     :needs   (str "Should nido try reacting to " item " again?")
     :after   (str "Try again starts a fresh run of attempts with the same backoff; Let it be "
                   "leaves the item as it stands. A new change to the item reacts on its own either way.")
     :options [{:label "Try again"
                :summary (str "Attempt the " trigger " reaction to " item " again, with a fresh count.")}
               {:label "Let it be"
                :summary (str "Stop retrying the " trigger " reaction to " item ".")}]}))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]}
  exhausted!
  "The reaction's attempts reached the cap unsettled: its record becomes :exhausted with `owner`
   the workstream the host holds for it. Answers the :blocker content to append on the owner,
   whose seq the host keeps (`blocker-kept!`)."
  [r owner]
  (let [rec (update-record! (:project r) (:trigger r) (:identity r)
                            #(-> % (assoc :state :exhausted :owner owner) (dissoc :at-cap? :due-at)))]
    (blocker-body rec)))

(defn ^{:malli/schema [:=> [:cat :map :int] :map]}
  blocker-kept!
  "Keep `seq`, the blocker the host appended for an :exhausted record."
  [r seq]
  (update-record! (:project r) (:trigger r) (:identity r)
                  #(update % :blockers (fnil conj []) seq)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :any]}
  answered!
  "The person answered the record's kept blocker with the branch labelled `label`: \"Try again\"
   makes it :pending with its count reset, due now — answered :pending; \"Let it be\" makes it
   :dropped — answered :dropped. Any other answer leaves it :exhausted and answers {:blocker
   content} for a fresh blocker restating the two options."
  [r label]
  (case (some-> label str/trim)
    "Try again" (do (update-record! (:project r) (:trigger r) (:identity r)
                                    #(-> % (assoc :state :pending :awaiting? false :attempts 0
                                                  :due-at (clock/now-iso))
                                         (dissoc :at-cap?)))
                    :pending)
    "Let it be" (do (update-record! (:project r) (:trigger r) (:identity r)
                                    #(assoc % :state :dropped :dropped-at (clock/now-iso)))
                    :dropped)
    {:blocker (blocker-body r)}))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:set :int]]}
  caused-seqs
  "The seqs of the owner's entries the rule itself caused for record `r`: its kept blockers and
   every :blocker-answered naming one. `answers` are the owner's :blocker-answered entries."
  [r answers]
  (let [kept (set (:blockers r))]
    (into kept (keep #(when (kept (:blocker-seq %)) (:seq %))) answers)))
