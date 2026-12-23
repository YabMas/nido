(ns nido.coordinator.lane.reaction-retry
  "The retry rule: a reaction to an admitted event that failed while its item did not change is
   attempted again, beside the once-only intake rather than inside it.

   A REACTION is the unit a trigger-routed fire opened or the run it started. A trigger opts its
   reactions in by data alone — `:retry true`, or {:attempts :backoff :ceiling} (`policy`). A
   reaction that failed is attempted again after :backoff doubled per attempt of its current
   budget, capped at :ceiling, at most :attempts times per budget (5m, 2h and 5 by default). Past
   the cap it is put to the person: a :blocker on the reaction's owner workstream, options
   \"Try again\" — which renews the budget — and \"Let it be\".

   Every attempt takes the next ORDINAL of its record: a count of every attempt the record ever
   admitted, never reset, so no two attempts of one record are admitted under one core key. The
   budget (:attempts) is what a \"Try again\" renews; the ordinal (:ordinal) is never renewed.

   This namespace holds the rule and its state; the intake host holds the world. The host arms a
   reaction when an opted-in fire opens it, tells the rule how each armed reaction ended, asks it
   which attempts are due, dispatches them — through the halt and the breaker, not a first fire's
   guards — and writes the blockers it answers. Dispatch tells a fire apart before any first-fire
   guard: a replay (`record` of its identity exists) arms nothing; a newer identity for an item
   whose older reaction is :pending or :exhausted is `supersede!`d onto that reaction. The rule never calls deliver!, writes an envelope or reaches an
   adapter: admission stays once per event identity whether or not a retry of it is pending.

   STATE is one record per reaction under nido's home, keyed by (project, trigger, envelope
   identity) — never by ref — holding its ordinal and budget, when the next is due, the item's ref, the
   owner workstream once it has one, the blockers it kept, the records of the reactions it took
   over (:lineage), and one :state of :pending, :settled,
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

(defn- read-records []
  (let [d (retry-dir)]
    (if-not (fs/exists? d)
      []
      (->> (fs/glob d "*.edn") (keep #(try (io/read-edn (str %)) (catch Exception _ nil)))
           (sort-by (juxt :armed-at :identity)) vec))))

(defn- replaced
  "The [project trigger identity] → newer identity of every record a newer record's :supersedes
   names: the newer record is the write that supersedes them, whether or not their own files
   were rewritten after it."
  [rs]
  (into {} (for [r rs, old (:supersedes r)] [[(:project r) (:trigger r) old] (:identity r)])))

(defn- as-superseded [rec by]
  (if (#{:pending :exhausted} (:state rec))
    (-> rec (assoc :state :superseded :awaiting? false :superseded-by by) (dissoc :due-at :at-cap?))
    rec))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  records
  "Every retry record, oldest armed first — each one a newer record superseded read as
   :superseded."
  []
  (let [rs  (read-records)
        rep (replaced rs)]
    (mapv #(if-let [by (rep [(:project %) (:trigger %) (:identity %)])] (as-superseded % by) %) rs)))

(defn- update-record!
  "Apply `f` to the record of (project trigger identity) as one serialised update; answer the
   record written. `f` may answer nil to leave it absent."
  [project trigger identity f]
  (io/update-edn! (path-of project trigger identity) f))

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
                                   :state :pending :awaiting? true :attempts 0 :ordinal 0
                                   :first-fire? true :blockers [] :armed-at (clock/now-iso)))))))

(defn ^{:malli/schema [:=> [:cat :any :any [:maybe :string] :string] [:vector :map]]}
  older
  "The :pending or :exhausted records of identities other than `identity` for item `ref` under
   `project` and `trigger` — what a newer identity for the item supersedes. None for an item with
   no ref."
  [project trigger ref identity]
  (if-not ref
    []
    (filterv #(and (= (name project) (:project %)) (= (name trigger) (:trigger %))
                   (= ref (:ref %)) (not= identity (:identity %))
                   (#{:pending :exhausted} (:state %)))
             (records))))

(defn- record-part
  "The part of an ask's key that names its record: its project, trigger and identity."
  [{:keys [project trigger identity]}]
  (str project "|" trigger "|" identity))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  supersede!
  "A newer identity's reaction to an item whose older reactions are :pending or :exhausted —
   {:project :trigger :identity :ref :payload :skill :policy}: in one write its record is armed,
   taking over the newest older reaction's target and owner and naming every older one under
   :supersedes, which makes them :superseded (`records` reads them so from that write on). Its
   first attempt is due at once, admitted once its unit is idle and unsettled. Answers its
   record, or nil where the item holds no older record; a record already armed for the identity
   is answered as it stands."
  [{:keys [project trigger identity ref] :as reaction}]
  (let [olds (older project trigger ref identity)]
    (when (seq olds)
      (let [newest (last olds)
            rec    (update-record! (name project) (name trigger) identity
                                   (fn [existing]
                                     (or existing
                                         (-> (select-keys reaction [:ref :payload :skill :policy])
                                             (assoc :project (name project) :trigger (name trigger)
                                                    :identity identity :state :pending :awaiting? false
                                                    :attempts 0 :ordinal 0 :first-fire? false :blockers []
                                                    :target (:target newest) :owner (:owner newest)
                                                    :supersedes (mapv :identity olds)
                                                    ;; The older reactions' asks stand on the owner
                                                    ;; it takes over: still the rule's own entries,
                                                    ;; known by the records their keys name.
                                                    :lineage (vec (distinct (mapcat #(cons (record-part %) (:lineage %)) olds)))
                                                    :armed-at (clock/now-iso) :due-at (clock/now-iso))))))]
        ;; The older files are rewritten after, for whoever reads one alone; `heal!` completes a
        ;; rewrite a crash cut short.
        (doseq [o olds]
          (update-record! (:project o) (:trigger o) (:identity o) #(as-superseded % identity)))
        rec))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  heal!
  "Rewrite as :superseded every record a newer record's :supersedes names that a crash left
   :pending or :exhausted on disk."
  []
  (let [rs (read-records)]
    (doseq [[[p t id] by] (replaced rs)
            :let [r (some #(when (= [p t id] [(:project %) (:trigger %) (:identity %)]) %) rs)]
            :when (and r (#{:pending :exhausted} (:state r)))]
      (update-record! p t id #(as-superseded % by)))))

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
   budget's cap not reached, as {:record :attempt}, :attempt the ordinal it is admitted under —
   the record's next, never one an earlier attempt of it used."
  [& [now-ms]]
  (let [now (or now-ms (System/currentTimeMillis))]
    (vec (for [{:keys [state awaiting? at-cap? due-at ordinal] :as r} (records)
               :when (and (= :pending state) (not awaiting?) (not at-cap?) due-at
                          (<= (.toEpochMilli (java.time.Instant/parse due-at)) now))]
           {:record r :attempt (inc (or ordinal 0))}))))

(defn ^{:malli/schema [:=> [:cat :map :int :map] :map]}
  attempted!
  "Record that the attempt of ordinal `n` was admitted on `target`: the record's ordinal becomes
   `n`, its budget counts one more attempt, and the reaction is awaited again. Recording the same
   ordinal twice — an attempt interrupted after its admission and dispatched again under its own
   key — counts it once."
  [r n target]
  (update-record! (:project r) (:trigger r) (:identity r)
                  (fn [rec]
                    (if (= n (inc (or (:ordinal rec) 0)))
                      (-> rec (assoc :ordinal n :attempts (inc (:attempts rec)) :awaiting? true
                                     :target target)
                          (dissoc :due-at))
                      rec))))

(defn ^{:malli/schema [:=> [:cat :map :int] :map]}
  refused!
  "Count that the core refused the attempt of ordinal `n`: the core answers a repeated key with
   the outcome it recorded, so the attempt is next issued under its key extended by this count
   (`refusals`) and decided afresh, while one it admitted stays answered under its own key. A
   refusal is no attempt: the ordinal and the budget are untouched."
  [r n]
  (update-record! (:project r) (:trigger r) (:identity r)
                  #(update-in % [:refusals n] (fnil inc 0))))

(defn ^{:malli/schema [:=> [:cat :map :int :int :map] :map]}
  plan!
  "The plan — which command and which target — the attempt of ordinal `n`, issued under refusal
   count `refusals`, is dispatched with: the one recorded for it, else `plan`, recorded before it
   is answered. Written before the attempt's command is issued, so an attempt cut off after its
   admission and dispatched again issues the same command for the same target under its own key,
   whatever the core's state has become."
  [r n refusals plan]
  (get-in (update-record! (:project r) (:trigger r) (:identity r)
                          #(update-in % [:plans [n refusals]] (fn [p] (or p plan))))
          [:plans [n refusals]]))

(defn ^{:malli/schema [:=> [:cat :map :int] :int]}
  refusals
  "How often the core refused the attempt of ordinal `n` of record `r` (`refused!`)."
  [r n]
  (get-in r [:refusals n] 0))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  unfinished
  "The attempt of record `r` a stop may have cut off between its admission and `attempted!`, as
   {:attempt :plan}: the plan recorded for the record's next ordinal, under the refusals counted
   so far. Nil when none was planned, or the record waits on an outcome or is no longer :pending.
   Whether the core admitted it is the host's to read."
  [{:keys [state awaiting? ordinal] :as r}]
  (let [n (inc (or ordinal 0))]
    (when (and (= :pending state) (not awaiting?))
      (when-let [plan (get-in r [:plans [n (refusals r n)]])]
        {:attempt n :plan plan}))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  settle!
  "Settle a reaction whose owner closed or a person deactivated: it is neither attempted nor asked."
  [r]
  (update-record! (:project r) (:trigger r) (:identity r)
                  #(assoc % :state :settled :awaiting? false :settled-at (clock/now-iso))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  stale-answered!
  "Record that superseded record `r` has no kept blocker left standing — answered, or never kept
   — so no later pass reads its owner for one."
  [r]
  (update-record! (:project r) (:trigger r) (:identity r) #(assoc % :stale-answered? true)))

(defn- ask-key
  "The identity of the next ask record `r` puts to the person: the record and how many asks it
   kept before — one per budget's exhaustion, and one per restating."
  [{:keys [blockers] :as r}]
  (str (record-part r) "#" (count blockers)))

(defn- blocker-body [{:keys [trigger ref identity ordinal first-fire? last-outcome asking] :as r}]
  (let [item  (or ref identity)
        tries (+ (or ordinal 0) (if (false? first-fire?) 0 1))]
    {:format  :blocker
     ;; Which ask of which record this is: the host finds a blocker it wrote and did not keep by it.
     :retry   {:key (or asking (ask-key r))}
     :summary (str "nido's " trigger " trigger reacted to " item " and the reaction failed "
                   tries " time" (when (not= 1 tries) "s")
                   (if (false? first-fire?)
                     " — every attempt since it took over an earlier change's reaction"
                     (str " — the first fire and " ordinal " retr" (if (= 1 ordinal) "y" "ies")))
                   ", the last ending " (name (or last-outcome :unknown)) ". The item has not changed "
                   "since, so nothing will try it again unless you say so.")
     :needs   (str "Should nido try reacting to " item " again?")
     :after   (str "Try again renews its budget of attempts, with the same backoff; Let it be "
                   "leaves the item as it stands. A new change to the item reacts on its own either way.")
     :options [{:label "Try again"
                :summary (str "Attempt the " trigger " reaction to " item " again, with a renewed budget.")}
               {:label "Let it be"
                :summary (str "Stop retrying the " trigger " reaction to " item ".")}]}))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]}
  exhausted!
  "The reaction's attempts reached the cap unsettled: its record becomes :exhausted with `owner`
   the workstream the host holds for it, and :asking the key of the ask it now owes the person —
   the record's one statement of which ask is outstanding, until `blocker-kept!` keeps its seq.
   Answers the :blocker content to append on the owner. Called again for an ask still owed, it
   owes the same one."
  [r owner]
  (let [rec (update-record! (:project r) (:trigger r) (:identity r)
                            #(-> % (assoc :state :exhausted :owner owner :asking (or (:asking %) (ask-key %)))
                                 (dissoc :at-cap? :due-at)))]
    (blocker-body rec)))

(defn ^{:malli/schema [:=> [:cat :map :int] :map]}
  blocker-kept!
  "Keep `seq`, the blocker the host appended for the ask an :exhausted record owed: the ask is
   answered for from then on, and no longer owed."
  [r seq]
  (update-record! (:project r) (:trigger r) (:identity r)
                  #(-> % (update :blockers (fnil conj []) seq) (dissoc :asking))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :any]}
  answered!
  "The person answered the record's kept blocker with the branch labelled `label`: \"Try again\"
   makes it :pending with its budget renewed and its ordinal kept, due now — so its next attempt
   is admitted under an ordinal no earlier attempt used — answered :pending; \"Let it be\" makes it
   :dropped — answered :dropped. Any other answer leaves it :exhausted, owing a fresh ask that
   restates the two options (:asking), and answers {:blocker content} for it."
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
    {:blocker (blocker-body (update-record! (:project r) (:trigger r) (:identity r)
                                            #(assoc % :asking (or (:asking %) (ask-key %)))))}))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :map]] [:set :int]]}
  caused-seqs
  "The seqs of the owner's entries the rule itself caused for record `r`: every :blocker whose
   `:retry :key` names `r` or a reaction it took over (:lineage) — kept or not, since an ask is
   the rule's from the moment it is written — every seq `r` kept, and every :blocker-answered
   naming one of them. `blockers` and `answers` are the owner's :blocker and :blocker-answered
   entries."
  [r blockers answers]
  (let [mine (into #{(record-part r)} (:lineage r))
        of   #(when-let [k (get-in % [:retry :key])] (subs k 0 (str/last-index-of k "#")))
        kept (into (set (:blockers r)) (keep #(when (mine (of %)) (:seq %))) blockers)]
    (into kept (keep #(when (kept (:blocker-seq %)) (:seq %))) answers)))
