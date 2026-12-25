(ns nido.proto.readings.vocab
  "The bench's host and its own readings of one workstream's ledger.

   THE HOST. The core's relations (`nido.core.vocab/declaration`) read an entry through
   `nido.coordinator.reading.entry` and a state's paths through `nido.core.aspects`, each bound by
   whoever runs the engine. The bench binds both once, on loading this namespace: an entry's content
   is read through a host-bound fetch (`*fetch*`, digest → the value its blob holds, its paths resolved
   under the store's home) and kept parsed by home, digest and kind (`read-content`), and a state's
   paths are resolved under the home that fetch names. So the host binds `*fetch*` (and
   `nido.core.fold/*fetch*`) around every step and read, and nothing else.

   THE READINGS no relation of the core holds, each declared beside the core's: activation, pause and
   closure, the open asks, the owed blocker and the unspent grants. Two are written twice, to judge
   relational operators against functions: owed-blocker as one fold (`:owed-blocker`) and as six
   relations ending in an `:anti-join` (`:owed-blocker-ops`). Unspent grants are a fold only
   (`:unspent-grants`): the operators that would write it — flat-map, an inequality anti-join — do
   not exist. Each is read through the core's discard rule, as a join with `:ws-live`
   (`discard-rels`)."
  (:require [nido.coordinator.reading.entry :as entry]
            [nido.core.aspects :as aspects]
            [nido.core.derived :as derived]
            [nido.core.domain :as d]
            [nido.core.vocab :as cv]
            [nido.platform.clutch :as clutch]
            [nido.platform.io :as io]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.parse :as blobcache]))

;; ── reading blobs from a derivation ──────────────────────────────────────────

(def ^:dynamic *fetch*
  "What reads the value a digest's blob holds, its paths resolved under the home its metadata names
   (:home, with the :rehome it resolves by). Bound by the host around every step and read."
  (fn [_] (throw (ex-info "no fetch is bound" {}))))

(defonce ^{:doc "What was read of entries' contents, by home, digest and kind, where no parse service runs:
             two generations of `parse-cap`."}
  parse-cache
  (atom {}))

(def ^:dynamic parse-cap
  "How many parsed entries each generation of `parse-cache` holds."
  8192)

(def stats
  "What the parse cache did: misses (parses) and hits."
  (atom {:hits 0 :misses 0}))

(def undeclared
  "Every read of a content made while the engine repaired a relation not declared to read one, by that
   relation: how many."
  (atom {}))

(defonce ^{:doc "The byte-bounded parse service (`nido.libraries.murmur.parse`) the host
             runs under the engine, or nil — then `parse-cache` is read."}
  parse-service
  (atom nil))

(def entry-readers
  "The relations declared to read what an entry says: the core's, and the bench's own."
  (into derived/entry-readers [:ws-status :owed-blocker :blocker-answers :unspent-grants]))

(defn- home-digest
  "What names the text `*fetch*` answers for `digest`: the digest, and the home the fetch resolves
   its paths under (its :home metadata), since the same bytes read under two homes differ."
  [digest]
  (str (:home (meta *fetch*)) "#" digest))

(defn read-content
  "What `read-as` makes of the content kept under `digest`, read as `kind`: kept in the host's parse
   service when one runs, else in `parse-cache`."
  [kind digest read-as]
  (let [rel engine/*repairing*]
    (when-not (or (nil? rel) (some #{rel} entry-readers)) (swap! undeclared update rel (fnil inc 0))))
  (if-let [svc @parse-service]
    (blobcache/parsed svc kind (home-digest digest) #(read-as (*fetch* digest)))
    (let [k [(home-digest digest) kind]
          hit (io/cache-lookup parse-cache k)]
      (if (nil? hit)
        (let [v (read-as (*fetch* digest))]
          (swap! stats update :misses inc)
          (io/cache-store parse-cache parse-cap k (if (nil? v) ::unparsed v))
          v)
        (do (swap! stats update :hits inc)
            (when-not (= ::unparsed hit) hit))))))

(alter-var-root #'entry/*read* (constantly read-content))
(alter-var-root #'aspects/*resolve*
                (constantly (fn [v] (let [{:keys [home rehome]} (meta *fetch*)]
                                      (clutch/resolve-home-refs home v (or rehome identity))))))

(def ^{:doc "The entry of a kind whose content is a digest's (`entry/parsed`)."} parsed entry/parsed)

(defn entry-seq [r] (:seq r))

;; ── activation, pause, closure ───────────────────────────────────────────────

(def ^:private closure-kinds #{:closed :reopened :phase-gate})

(defn status-add
  "The newest :activated/:deactivated kind, the newest :paused/:resumed, and the newest of the
   closure kinds, each as the row that said it. Handed in :seq order."
  [acc r]
  (let [k (:kind r)
        here {:seq (:seq r) :kind k :at (:at r) :content (:content r)}]
    (cond
      (#{:activated :deactivated} k) (assoc acc :activation k)
      (#{:paused :resumed} k)        (assoc acc :pause here)
      (closure-kinds k)              (assoc acc :closure here)
      :else acc)))

(defn closure-of
  "`ws/closure` over the newest closure-kind row: nil unless it is :closed; else the entry parsed
   and stamped with :seq :at, or {:seq n :unreadable? true}."
  [{:keys [seq kind at content]}]
  (when (= :closed kind)
    (if-let [p (parsed :closed content)]
      (assoc p :seq seq :at at)
      {:seq seq :unreadable? true})))

(defn status-extract [{:keys [activation pause closure]} [ws]]
  {:ws ws
   :activation activation
   :pause-seq (when (= :paused (:kind pause)) (:seq pause))
   :closure (closure-of closure)})

;; ── owed blocker, as one fold ────────────────────────────────────────────────

(defn blocker-add
  "Every :blocker's seq, every :blocker-seq a parsed :blocker-answered names, and the newest
   :generation opening."
  [acc r]
  (case (:kind r)
    ;; a plain set: a sorted one reads back from a snapshot as a plain one, and is refused
    :blocker (update acc :blockers (fnil conj #{}) (:seq r))
    :blocker-answered (if-let [b (:blocker-seq (parsed :blocker-answered (:content r)))]
                        (update acc :answered (fnil conj #{}) b)
                        acc)
    :generation (update acc :opening (fnil max 0) (:seq r))
    acc))

(defn blocker-extract
  "The newest blocker in the current generation no answer names."
  [{:keys [blockers answered opening]} [ws]]
  (when-let [n (->> blockers
                    (filter #(>= % (or opening 0)))
                    (remove #(contains? answered %))
                    (reduce (fnil max 0) nil))]
    {:ws ws :seq n}))

;; ── owed blocker, as relational operators ────────────────────────────────────

(defn blocker? [row] (= :blocker (:kind row)))

(defn opening-add [acc r] (if (= :generation (:kind r)) (max acc (:seq r)) acc))
(defn opening-extract [acc [ws]] {:ws ws :opening acc})

(defn in-span? [{:keys [seq opening]}] (>= seq opening))

(defn blocker-answer
  "The group function of `:blocker-answers`: at a :blocker-answered entry, the blocker it names."
  [{:keys [ws seq]} {:keys [e]}]
  (for [row (vals e)
        :when (= :blocker-answered (:kind row))
        :let [b (:blocker-seq (parsed :blocker-answered (:content-digest row)))]
        :when b]
    {:ws ws :seq seq :blocker-seq b}))

(defn max-seq-add [_ _ ms] (some-> (rseq ms) first val :seq))
(defn max-seq-extract [m [ws]] (when m {:ws ws :seq m}))
(defn row-seq [row] (:seq row))

;; ── unspent grants, as one fold ──────────────────────────────────────────────

(def ^:private grant-spent-by
  "`nido.coordinator.record.workstream/grant-spent-by`, as of the bench's release."
  {:intent #{:intent}
   :merge  #{:merged :sent-back}})

(def ^:private spending-kinds #{:intent :merged :sent-back})

(defn grants-add
  "The person's grants, each {:kind act :seq n} in the order given, and the newest seq of each
   spending kind whose entry parses."
  [acc r]
  (let [k (:kind r)]
    (cond
      (#{:blocker-answered :grant} k)
      (let [a (parsed k (:content r))]
        (if (and a (not (:act a)) (not= :nido (:by a)) (not (:carried a)))
          (update acc :grants (fnil into [])
                  (for [g (:grants a) :when (grant-spent-by g)] {:kind g :seq (:seq r)}))
          acc))
      (spending-kinds k)
      (if (parsed k (:content r))
        (update-in acc [:spend k] (fnil max 0) (:seq r))
        acc)
      :else acc)))

(defn grants-extract
  "The grants no entry of a spending kind follows, oldest first."
  [{:keys [grants spend]} [ws]]
  (let [unspent (->> grants
                     (filter (fn [{:keys [kind seq]}]
                               (not-any? #(> (get spend % -1) seq) (grant-spent-by kind))))
                     (sort-by :seq)
                     vec)]
    (when (seq unspent) {:ws ws :grants unspent})))

;; ── the declaration ──────────────────────────────────────────────────────────

(defn open-asks
  "`:open-asks`'s group function: the ids of the workstream's open operator asks."
  [{:keys [ws]} {:keys [core]}]
  (when-let [open (seq (sort (map :id (d/awaiting-person (get-in (first (vals core)) [:core :state])))))]
    [{:ws ws :asks (vec open)}]))

(def slice
  "The bench's own relations of one workstream, over the core's."
  {:open-asks {:group [:ws] :key [:ws] :fn `open-asks :reads {:core {:rel :ws-core :bounded 1}}}

   ;; 2. activation, pause, closure: latest-of, handed in :seq order
   :ws-status {:group [:ws] :key [:ws] :reads {:e {:rel :ledger-entry}}
               :fold {:init {} :add `status-add :extract `status-extract :order `entry-seq}}

   ;; 4a. owed blocker as one fold
   :owed-blocker {:group [:ws] :key [:ws] :reads {:e {:rel :ledger-entry}}
                  :fold {:init {} :add `blocker-add :extract `blocker-extract}}

   ;; 4b. owed blocker as relational operators
   :ledger-blockers {:select {:from :ledger-index :where `blocker?}}
   :generation-opening {:group [:ws] :key [:ws] :reads {:e {:rel :ledger-entry}}
                        :fold {:init 0 :add `opening-add :extract `opening-extract}}
   :blockers-opened {:join {:left :ledger-blockers :right :generation-opening :on [[:ws :ws]]
                            :bounded {:left 4096}}
                     :key [:ws :seq]}
   :span-blockers {:select {:from :blockers-opened :where `in-span?}}
   :blocker-answers {:group [:ws :seq] :key [:ws :seq] :fn `blocker-answer
                     :reads {:e {:rel :ledger-index :bounded 1}}}
   :unanswered-blockers {:anti-join {:left :span-blockers :right :blocker-answers
                                     :on [[:ws :ws] [:seq :blocker-seq]] :bounded {:right 64}}}
   :owed-blocker-ops {:group [:ws] :key [:ws] :reads {:u {:rel :unanswered-blockers}}
                      :fold {:init nil :add `max-seq-add :retract `max-seq-add
                             :extract `max-seq-extract :needs-rows true :order `row-seq}}

   ;; 5. unspent grants as one fold
   :unspent-grants {:group [:ws] :key [:ws] :reads {:e {:rel :ledger-entry}}
                    :fold {:init {} :add `grants-add :extract `grants-extract}}

   ;; every R1 reading as it is read: through the discard rule
   :ledger-index-live {:join {:left :ledger-index :right :ws-live :on [[:ws :ws]] :bounded {:left 8192 :right 1}}
                       :key [:ws :seq]}
   :ws-status-live {:join {:left :ws-status :right :ws-live :on [[:ws :ws]] :bounded {:right 1}} :key [:ws]}
   :owed-blocker-live {:join {:left :owed-blocker :right :ws-live :on [[:ws :ws]] :bounded {:right 1}} :key [:ws]}
   :owed-blocker-ops-live {:join {:left :owed-blocker-ops :right :ws-live :on [[:ws :ws]] :bounded {:right 1}} :key [:ws]}
   :unspent-grants-live {:join {:left :unspent-grants :right :ws-live :on [[:ws :ws]] :bounded {:right 1}} :key [:ws]}})

(def discard-rels
  "Each R1 reading's relation, and the relation reading it through the discard rule."
  {:ledger-index :ledger-index-live :ws-status :ws-status-live
   :owed-blocker :owed-blocker-live :owed-blocker-ops :owed-blocker-ops-live
   :unspent-grants :unspent-grants-live})

(def every-stream
  "The core's declaration without its admission and residency: every stream derived and held in
   memory, as the readings are compared with today's over every stream."
  (dissoc cv/declaration :admission :residency))

(def declaration
  "The core's declaration, every stream derived, with the bench's own readings of one workstream beside
   it."
  (update every-stream :derived merge slice))

(def relations
  "The bench's own relations of one workstream, in the order the report lists them."
  [:ws-status :open-asks :owed-blocker :owed-blocker-ops :unspent-grants
   :ledger-blockers :generation-opening :blockers-opened :span-blockers :blocker-answers
   :unanswered-blockers :ledger-index-live :ws-status-live :owed-blocker-live :owed-blocker-ops-live
   :unspent-grants-live])
