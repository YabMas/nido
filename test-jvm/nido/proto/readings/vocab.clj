(ns nido.proto.readings.vocab
  "The R1 bench vocabulary: nido's core declaration (`nido.core.vocab/declaration`) with the R1
   slice of readings declared beside it as derived relations, and `:ws-state` widened — in this
   bench only — to rows keyed [:ws :aspect], so a reading of the stream's state reads evolve's
   state through the one fold rather than deriving it again.

   A derivation reads an entry's content through a host-bound fetch (`*fetch*`, digest → the
   value its blob holds) and parses it through a cache keyed by digest and kind (`parsed`): a
   digest fixes its bytes, so the cache is pure and a group function that reads it stays one.
   The host binds `*fetch*` (and `nido.core.fold/*fetch*`) around every step and read.

   Two readings are written twice, to judge relational operators against functions:
   owed-blocker as one fold (`:owed-blocker`) and as six relations ending in an `:anti-join`
   (`:owed-blocker-ops`). Unspent grants are a fold only (`:unspent-grants`): the operators that
   would write it — flat-map, an inequality anti-join — do not exist.

   The discard rule (R2) is declared once, as `:ws-live`: a stream is a workstream a reading
   answers for while its state holds an identity and is not discarded (`live-state?`, the rule
   `ws/record-of` applies). Every R1 reading is read through it, as a join with `:ws-live`
   (`discard-rels`), and every R2 reading (`nido.proto.readings.deep`) reads it."
  (:require [clojure.edn :as edn]
            [nido.coordinator.report :as report]
            [nido.core.domain :as d]
            [nido.core.fold :as fold]
            [nido.core.vocab :as cv]
            [nido.platform.io :as io]))

;; ── reading blobs from a derivation ──────────────────────────────────────────

(def ^:dynamic *fetch*
  "digest → the value its blob holds. Bound by the host around stepping and reading."
  (fn [d] (throw (ex-info "a derivation read a blob with no fetch bound" {:digest d}))))

(defonce ^{:doc "THE ONE PLACE PARSED ENTRIES ARE KEPT (R3): [digest kind] → the entry parsed,
             or ::unparsed — pure, since a digest fixes its bytes, and so shared by every reading
             and every workstream whose entry holds those bytes. Bounded as today's caches are
             (`io/cache-store`, two generations of `parse-cap`), so its size is chosen, not grown.
             Every R1 fold, and from R3 every group function's `entry/parsed` and `entry/text`
             (`nido.proto.readings.group`), reads entries through it; today's per-purpose caches
             (`nido.coordinator.record.entry`'s texts and parses, keyed by home, stream and seq)
             are never filled by the engine."}
  parse-cache
  (atom {}))

(def ^:dynamic parse-cap
  "How many parsed entries each generation of `parse-cache` holds."
  8192)

(def stats
  "What the parse cache did: misses (parses) and hits."
  (atom {:hits 0 :misses 0}))

(defn parse-text
  "An entry's text parsed through the read contract, as `nido.coordinator.record.entry/parsed`
   parses it, or nil when it does not parse."
  [kind text]
  (try (when text (report/parse-event kind (edn/read-string text)))
       (catch Throwable _ nil)))

(defn parsed
  "The entry of `kind` whose content is the blob `digest`, parsed through the read contract — nil
   when it holds no content or does not parse. Kept in `parse-cache` by [digest kind]."
  [kind digest]
  (when digest
    (let [k [digest kind]
          hit (io/cache-lookup parse-cache k)]
      (if (nil? hit)
        (let [v (parse-text kind (*fetch* digest))]
          (swap! stats update :misses inc)
          (io/cache-store parse-cache parse-cap k (if (nil? v) ::unparsed v))
          v)
        (do (swap! stats update :hits inc)
            (when-not (= ::unparsed hit) hit))))))

;; ── :ws-state, keyed by aspect ───────────────────────────────────────────────

(def ^:private record-families
  "The families whose facts can move whether a stream reads as a workstream, and its identity:
   its opening, an identity attribute, its lifecycle (a discard)."
  #{:stream-opened :ws-identity :ws-lifecycle})

(def ^:private ask-families
  "The families whose facts can open or close an operator ask: the ask's own, and a unit held,
   which withdraws the asks concerning it (`d/evolve :unit-held`)."
  #{:operator-ask :unit-hold})

(def ^:private unit-families
  "The families whose facts can move a unit, or a unit's session: every family `d/evolve` writes
   :units from (a unit opened, ended, held, an unknown, a landing, a session outcome or mark, a main
   noted, a job that expired or ended, a UnitOfWork started) and the ledger's rebase entries, which
   are folded as rebase events."
  #{:unit :unit-end :unit-hold :unknown :landing :session-outcome :session-mark :main-noted
    :job-step :stream-opened})

(def ^:private coreless-families
  "The families whose facts move nothing `core-view` reads — no unit, grant, Job, ask, inbox item,
   watch, claim, main or closure: `d/evolve` folds them into nothing it holds (a record, a loop's
   end, a session going down, a chat's enclosure or conversation, a member, an operator's day), or,
   for a ledger entry of any kind but `unit-entry-kinds`, into the ledger alone."
  #{:record :loop-ended :session-down :chat-enclosure :chat-conversation :session-member
    :operator-day :ledger-entry})

(def ^:private unit-entry-kinds
  "The ledger entries whose folding moves units, not the ledger alone: a rebase and a failed rebase
   (folded as their own events, which set a unit's :base or :rebase-failed), and a :landing step —
   `d/evolve :entry-appended` marks every open unit :landing-refused-under the :merge grant held and
   adds to its :landing-refusals when the step was refused or ejected while the grant is held
   (`landing-refused-under`). R3's first cut missed the :landing case; the bench now checks every
   position (`nido.proto.readings.bench`'s exhaustive touches check)."
  #{:rebased :rebase-failed :landing})

(defn ws-touches
  "The aspects a fact can move, by its family (`:f`), read off what `d/evolve` does with it: the
   :head always (it names the newest transaction); :record, and the aspects gated on it (:sessions,
   :core), on a fact of `record-families`; :asks on one of `ask-families`; :sessions on one of
   `unit-families`; and :core on every fact but one of `coreless-families` — a ledger entry moving
   :sessions and :core only when it is of `unit-entry-kinds`. R2 touched every aspect with every
   fact. The bench checks the narrowing at every position: after each step, every aspect a fact of
   that transaction did not name is extracted again and compared with what the engine holds."
  [r]
  (let [f (:f r) ws (:ws r)
        unit-entry? (and (= :ledger-entry f) (unit-entry-kinds (:kind r)))
        rec? (record-families f)]
    (cond-> [[ws :head]]
      rec? (conj [ws :record])
      (ask-families f) (conj [ws :asks])
      (or rec? unit-entry? (unit-families f)) (conj [ws :sessions])
      (or unit-entry? (not (coreless-families f))) (conj [ws :core]))))

(def aspects
  "Every aspect `ws-extract` answers."
  [:head :asks :record :sessions :core])

(def ^:private completed-cache
  "The one accumulator whose completed state (`fold/state`, which runs the transaction's cascade
   again) was last computed, and that state: the aspects of one fact read it in turn."
  (atom [nil nil]))

(defn- completed
  "`fold/state` of `acc`, computed once for the aspects one fact touches. Pure: an accumulator is
   a value, so the state completed from it is."
  [acc]
  (let [[a s] @completed-cache]
    (if (identical? a acc)
      s
      (let [s (fold/state acc)]
        (reset! completed-cache [acc s])
        s))))

(defn live-state?
  "THE DISCARD RULE, as today's readers apply it (`ws/record-of`): a stream is a workstream a
   reading answers for exactly when its state holds an identity and is not discarded. A discarded
   workstream, and every stream that is no workstream (a journal, a loop, a unit of work), reads
   as none — `ws/read-ws` answers nil, and every reading built on it answers nothing."
  [st]
  (boolean (and (:identity st) (not (:discarded? st)))))

(def core-keys
  "What the R2 readings read of a workstream's state besides its identity, ledger and Jobs, as the
   code they call reads it (`ws/units`, `ws/sessions`, `d/activity` and its `first-jobs-owed`,
   `wcore/failure`, `with-status`'s watches and grants, `act/observe`'s claim) — read off the
   code, and checked only by the bench's agreement with today's functions over the whole state."
  [:units :grants :closed? :operator-asks :inbox :conductor-stopped? :watches :review-claim :mains])

(defn- job-view
  "A Job as the R2 readings read it: what `d/activity`, `ws/units`, `wcore/position` and
   `d/first-jobs-owed` read of it — never its spec, but whether it is a rebase."
  [j]
  (cond-> (select-keys j [:id :unit :owner :status :attempt :exited :machine :stuck :started
                          :ended-under-merge? :merge-occurrence])
    (get-in j [:spec :rebase-onto]) (assoc :spec {:rebase-onto (get-in j [:spec :rebase-onto])})))

(defn- jobs-view
  "The Jobs of state `st` every R2 reading's question about Jobs is answered by alone, so the view
   is bounded by the units and what runs, never by the history: every Job not ended or whose
   Attempt's end is still awaited (`d/attempt-awaited?` — what `d/activity` and its stuck reading
   ask of); every Job that ended under the merge grant held now (`ws/units`'s :landing-failed?);
   and, of each unit, its newest Job and its newest that is not a rebase (whether a unit has run
   at all, `wcore/position`, and whether its first Job is owed, `d/first-jobs-owed`)."
  [st]
  (let [jobs (vals (:jobs st))
        occ (get-in st [:grants :merge :occurrence])
        newest (fn [js] (when (seq js) (apply max-key #(or (:started %) 0) (sort-by :id js))))
        kept (concat
              (filter #(or (not (d/job-ended-statuses (:status %))) (d/attempt-awaited? %)) jobs)
              (filter #(and occ (:ended-under-merge? %) (= occ (:merge-occurrence %))) jobs)
              (for [[_ js] (group-by :unit (filter :unit jobs))
                    j [(newest js) (newest (remove #(get-in % [:spec :rebase-onto]) js))]
                    :when j]
                j))]
    (into {} (map (fn [j] [(:id j) (job-view j)])) kept)))

(defn core-view
  "The part of state `st` the R2 readings read: `core-keys`, and the Jobs `jobs-view` keeps — not
   the ledger, which `:ledger-index` holds, nor a Job's spec, which only the executor reads and is
   most of what a stream's state weighs."
  [st]
  (cond-> (select-keys st core-keys)
    (seq (:jobs st)) (assoc :jobs (jobs-view st))))

(defn sessions-view
  "What `pipeline/of` reads of state `st`'s units: each unit's id and status, and its session's
   cwd and status — what `ws/sessions` answers its sessions from (`unit-sessions`), and nothing a
   Job's step moves. The pipeline reads this aspect, never :core, so a step that moves only Jobs
   repairs no placement (R3; R2's pipeline read :core)."
  [st]
  {:units (into {} (map (fn [[id u]]
                          [id (cond-> {:id (:id u) :status (:status u)}
                                (:session u) (assoc :session (select-keys (:session u) [:cwd :status])))]))
                (:units st))})

(defn ws-extract
  "The stream's row at `aspect`: :head as `fold/head` answers it; :asks the ids of its open
   operator asks (`d/awaiting-person` over the completed state), absent when none is open;
   :record its identity while it is a workstream (`live-state?`), absent otherwise; :sessions what
   the pipeline reads of its units (`sessions-view`) and :core what the board row reads of its
   state (`core-view`), each while it is a workstream."
  [acc [ws aspect]]
  (case aspect
    :head (assoc (fold/head acc [ws]) :aspect :head)
    :asks (let [open (sort (map :id (d/awaiting-person (completed acc))))]
            (when (seq open) {:ws ws :aspect :asks :asks (vec open)}))
    :record (let [st (completed acc)]
              (when (live-state? st) {:ws ws :aspect :record :identity (:identity st)}))
    :sessions (let [st (completed acc)]
                (when (live-state? st) {:ws ws :aspect :sessions :state (sessions-view st)}))
    :core (let [st (completed acc)]
            (when (live-state? st) {:ws ws :aspect :core :state (core-view st)}))))

(defn asks-aspect? [row] (= :asks (:aspect row)))
(defn record-aspect? [row] (= :record (:aspect row)))
(defn core-aspect? [row] (= :core (:aspect row)))
(defn sessions-aspect? [row] (= :sessions (:aspect row)))

;; ── the discard rule, as a relation ──────────────────────────────────────────

(defn live-ws
  "`:ws-live`'s group function: the workstream's one row while its state reads as a workstream
   (`live-state?`, which the :record aspect is present for)."
  [{:keys [ws]} {:keys [st]}]
  (when (some #(= :record (:aspect %)) (vals st))
    [{:ws ws}]))

(defn gone-ws
  "`:ws-gone`'s group function: the stream's one row while its state does not read as a
   workstream — the tier every per-workstream reading that reads a broadcast reads as cold."
  [{:keys [ws]} {:keys [st]}]
  (when-not (some #(= :record (:aspect %)) (vals st))
    [{:ws ws}]))

;; ── the ledger entry index ───────────────────────────────────────────────────

(defn index-row
  "A :ledger-entry row as the index holds it: the row `index-row` wrote, with :seq :kind :at :ext
   stamped as evolve stamps them, and the content's digest under :content-digest."
  [r]
  (-> (merge (:row r) (into {} (remove (comp nil? val)) (select-keys r [:seq :kind :at :ext])))
      (assoc :ws (:ws r) :content-digest (:content r))))

(defn index-add [acc r] (assoc acc (:seq r) (index-row r)))
(defn index-touches [r] [[(:ws r) (:seq r)]])
(defn index-extract [acc [_ n]] (get acc n))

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

(def slice
  "The R1 relations, beside the core's."
  {;; evolve's state, read by aspect
   :ws-state {:group [:ws] :key [:ws :aspect] :reads {:facts {:rel :fact}}
              :fold {:init nil :add `fold/add :extract `ws-extract :order `fold/order
                     :touches `ws-touches}}
   :open-asks {:select {:from :ws-state :where `asks-aspect?}}

   ;; 1. the ledger entry index
   :ledger-index {:group [:ws] :key [:ws :seq] :reads {:e {:rel :ledger-entry}}
                  :fold {:init {} :add `index-add :touches `index-touches :extract `index-extract}}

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

   ;; the aspects the R2 readings read, apart, so a fact that moves only the head moves none
   :ws-record {:select {:from :ws-state :where `record-aspect?}}
   :ws-core {:select {:from :ws-state :where `core-aspect?}}
   :ws-sessions {:select {:from :ws-state :where `sessions-aspect?}}

   ;; the discard rule: a workstream a reading answers for, and every other stream
   :ws-live {:group [:ws] :key [:ws] :fn `live-ws :reads {:st {:rel :ws-record :bounded 1}}}
   :ws-gone {:group [:ws] :key [:ws] :fn `gone-ws :reads {:st {:rel :ws-state}}}

   ;; every R1 reading as it is read: through the discard rule
   :ledger-index-live {:join {:left :ledger-index :right :ws-live :on [[:ws :ws]] :bounded {:left 8192}}
                       :key [:ws :seq]}
   :ws-status-live {:join {:left :ws-status :right :ws-live :on [[:ws :ws]]} :key [:ws]}
   :open-asks-live {:join {:left :open-asks :right :ws-live :on [[:ws :ws]] :bounded {:left 8}}
                    :key [:ws :aspect]}
   :owed-blocker-live {:join {:left :owed-blocker :right :ws-live :on [[:ws :ws]]} :key [:ws]}
   :owed-blocker-ops-live {:join {:left :owed-blocker-ops :right :ws-live :on [[:ws :ws]]} :key [:ws]}
   :unspent-grants-live {:join {:left :unspent-grants :right :ws-live :on [[:ws :ws]]} :key [:ws]}})

(def discard-rels
  "Each R1 reading's relation, and the relation reading it through the discard rule."
  {:ledger-index :ledger-index-live :ws-status :ws-status-live :open-asks :open-asks-live
   :owed-blocker :owed-blocker-live :owed-blocker-ops :owed-blocker-ops-live
   :unspent-grants :unspent-grants-live})

(def declaration
  "The core's declaration with the slice beside it, :ws-state replaced."
  (update cv/declaration :derived merge slice))

(def relations
  "The slice's relations, in the order the report lists them."
  [:ledger-index :ws-status :open-asks :owed-blocker :owed-blocker-ops :unspent-grants
   :ledger-blockers :generation-opening :blockers-opened :span-blockers :blocker-answers
   :unanswered-blockers :ws-record :ws-core :ws-sessions :ws-live :ws-gone :ledger-index-live :ws-status-live :open-asks-live
   :owed-blocker-live :owed-blocker-ops-live :unspent-grants-live])
