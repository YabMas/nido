(ns nido.proto.readings.across
  "The R3 bench vocabulary: readings across groups, each fact modelled by what it is about, not by
   the ledger it was written on.

   - THE RECIPE BINDING. What a workstream's placement reads of the registry — whether its project
     declares :qa, and its landing — bound when the workstream opens, again at each :activated
     entry, or once by the backfill: the writer's `:recipe-bound` facts, read from the log
     (`:binding` their newest). It replaces R2's registry broadcast (`:declared`): nothing per
     workstream reads the registry any more.
   - DRAIN ↔ SLICE. A clearance, a landing request and the autonomy are recorded on a drain's ledger
     but are facts about a slice, or about all of a drain's slices: `:slice-of` (from the slice's own
     birth), `:cleared` and `:landing-request` (keyed by the slice they name), `:drain-mode` (per
     drain), `:roster` and `:slice-plan` (the drain's starts and plans), `:batch-move` (the instances
     it moved between plans), `:landed` (per workstream);
     then `:slice-position` is today's `drain/slice-position` over the slice's own cells and those
     relations joined on slice id, and `:drain-position` today's `drain/drain-position` over the
     drain's own ledger and its landed slices (`:roster-landed`). Neither reads another
     workstream's group. `:open-slice` is the slices a drain started that none of `:slice-shut`
     says are closed: today's `work/open-slice?`, one row per open one.
   - LOOP PROGRESS. `:loop-progress`, the newest :progress record of each loop stream, joined on the
     loop a workstream's review claim names (`:claim-loop`) as `:claim-progress`.
   - MAIN → OPEN UNITS. `:project-main`, the newest main noted of each project (a fact about the
     project, folded from every workstream's :main-noted), read as a broadcast by `:rebases-owed`,
     grouped [ws project], under the tier `:units-cold` (a closed workstream's units are cold).
   - THE REVIEW LEASE. `:claim-due`, the lease each held claim's due-at falls at — from the log's
     :review-claim facts and the renewals control keeps (`:lease-renewal`, posted by the bench at the
     head: renewal history is not in the log) — and `:claim-held`, the claims no lapse the control
     stand-in posted (`:lapse-posted`) names. The stand-in is the bench: once the log's clock passes
     a due-at, it posts the lapse into the next transaction, as control posts `:lapse-review-claim`.
   - PROJECT GATES. Each workstream's card (`:gate`, read off its board row) and, written as
     relational operators, the keyed union of the core-ask card and the card its needs make, the
     latter anti-joined on ws-id against the former (`:gate-ops`) — the precedence `row-gate` applies
     inside one group. A project's gates are either relation read with :where on :project.

   Every group function that runs today's code runs it inside its group (`nido.proto.readings.group`)."
  (:require [clojure.string :as str]
            [nido.coordinator.record.drain :as dr]
            [nido.coordinator.record.workstream :as ws]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.proto.readings.deep :as deep]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.vocab :as rv]))

(defn- key-of [project id] (str (name project) "/" id))

(defn- id-of [k] (second (deep/split-key k)))

(defn- live? [live] (boolean (seq live)))

(defn- first-parsed
  "The oldest index row of `rows` whose entry parses, parsed and stamped with :seq — as
   `drain/entries-in` reads the first entry of a kind."
  [rows]
  (some (fn [r] (some-> (rv/parsed (:kind r) (:content-digest r)) (assoc :seq (:seq r))))
        (sort-by :seq (vals rows))))

(defn- each-parsed
  "Every index row of `rows` whose entry parses, oldest first, parsed and stamped with :seq."
  [rows]
  (keep (fn [r] (some-> (rv/parsed (:kind r) (:content-digest r)) (assoc :seq (:seq r))))
        (sort-by :seq (vals rows))))

;; ── the recipe binding ───────────────────────────────────────────────────────

(defn binding-order [r] [(:tx r) (:i r)])
(defn binding-add [acc r] (if (or (nil? acc) (pos? (compare (binding-order r) (binding-order acc)))) r acc))
(defn binding-extract [acc [ws]] (when acc {:ws ws :seq (:tx acc) :qa (:qa acc) :landing (:landing acc)}))

;; ── drain ↔ slice ────────────────────────────────────────────────────────────

(def drain-kinds
  "The kinds of entry the drain and slice relations read off a ledger."
  #{:slice :slice-cleared :slice-returned :landing-granted :autonomy-granted :autonomy-revoked :claim-approved
    :recipe :slice-started :slice-planned :moved :merged})

(defn drain-entry? [row] (contains? drain-kinds (:kind row)))
(defn slice-birth? [row] (= :slice (:kind row)))
(defn clearance? [row] (= :slice-cleared (:kind row)))
(defn slice-return? [row] (= :slice-returned (:kind row)))
(defn landing-request? [row] (= :landing-granted (:kind row)))
(defn mode-entry? [row] (contains? #{:autonomy-granted :autonomy-revoked :claim-approved :recipe} (:kind row)))
(defn slice-start? [row] (= :slice-started (:kind row)))
(defn slice-plan? [row] (= :slice-planned (:kind row)))
(defn batch-move? [row] (= :moved (:kind row)))
(defn merged? [row] (= :merged (:kind row)))

(defn slice-of
  "`:slice-of`: the slice's drain and plan, from its own :slice birth — the first that parses, as
   `drain/slice-birth` reads it — while it reads as a workstream."
  [{k :ws} {:keys [live births]}]
  (when (live? live)
    (when-let [b (first-parsed births)]
      (when (:drain b)
        [{:ws k :drain (key-of (first (deep/split-key k)) (:drain b)) :plan (:plan b)}]))))

(defn- drain-rows
  "Rows about slices drain `k` names in the entries `rows` of one kind, each `(f k entry)`, while
   the drain reads as a workstream."
  [k live rows f]
  (when (live? live)
    (keep #(f k %) (each-parsed rows))))

(defn cleared
  "`:cleared`: each clearance the drain gave a slice that still stands, as `drain/cleared?` reads
   them — every :slice-cleared entry newer than the last :slice-returned of that slice (`returns`),
   which withdraws each one before it. A fact about the slice, keyed by the entry that says it."
  [{k :ws} {:keys [live e returns]}]
  (when (live? live)
    (let [returned (into {} (map (juxt :slice :seq)) (each-parsed returns))]
      (drain-rows k live e (fn [k c]
                             (when (and (:slice c) (> (:seq c) (get returned (:slice c) 0)))
                               {:ws k :seq (:seq c) :slice (key-of (first (deep/split-key k)) (:slice c))}))))))

(defn landing-request
  "`:landing-request`: each landing nido requested for a slice on the drain (:landing-granted)."
  [{k :ws} {:keys [live e]}]
  (drain-rows k live e (fn [k c] (when (:slice c) {:ws k :seq (:seq c) :slice (key-of (first (deep/split-key k)) (:slice c))}))))

(defn roster
  "`:roster`: each slice the drain started, with the plan it started it from (:slice-started)."
  [{k :ws} {:keys [live e]}]
  (drain-rows k live e (fn [k c] (when (:ws-id c)
                                   {:ws k :seq (:seq c) :roster-slice (key-of (first (deep/split-key k)) (:ws-id c))
                                    :roster-plan (:plan c)}))))

(defn slice-plan
  "`:slice-plan`: each plan on the drain, the plans it rests on and the instances it was planned
   with (:slice-planned)."
  [{k :ws} {:keys [live e]}]
  (drain-rows k live e (fn [k c] {:ws k :planned (:seq c) :rests-on (vec (:rests-on c))
                                  :instances (vec (:instances c))})))

(defn batch-move
  "`:batch-move`: each instance the drain moved, off the plan `:from` and `:to` where (:moved)."
  [{k :ws} {:keys [live e]}]
  (drain-rows k live e (fn [k c] {:ws k :seq (:seq c) :instance (:instance c) :from (:from c) :to (:to c)})))

(defn drain-mode
  "`:drain-mode`: today's `drain/autonomy` of the workstream, over its autonomy, claim approval and
   recipe entries, while it reads as a workstream — one row for every workstream, so a slice's
   drain reads as one exactly when its row is there."
  [{k :ws} {:keys [live rec e]}]
  (when-let [g (deep/workstream-of k live rec nil e)]
    (group/run :drain-mode k (:state g) (:digests g) {}
               #(vector (merge {:ws k} (dr/autonomy (ws/read-ws (:project g) (:id g))))))))

(defn landed
  "`:landed`: the workstream stands landed — its ledger holds a :merged, or it is closed done
   (`ws/stands-landed?`) — while it reads as a workstream."
  [{k :ws} {:keys [live status merged]}]
  (when (and (live? live)
             (or (seq merged) (= :done (get-in (first (vals status)) [:closure :outcome]))))
    [{:ws k}]))

(defn closed-head? [row] (and (= :head (:aspect row)) (:closed row)))

(defn slice-shut
  "`:slice-shut`: the workstream reads closed to the drain that started it, as `work/open-slice?`
   reads a slice: the core closed it, whether or not its ledger says so and whether or not it still
   reads as a workstream; or, while it does, its ledger closed it for good — closed :between-phases
   it is still open."
  [{k :ws} {:keys [live status closed]}]
  (let [closure (when (live? live) (:closure (first (vals status))))]
    (when (or (seq closed) (and closure (not= :between-phases (:outcome closure))))
      [{:ws k}])))

(defn- batch-here
  "`ws/slice-batch-here` over the relations about the slice: the instances its plan holds (`rests`)
   less those whose newest move touching that plan (`moves`, its drain's) took them off it; nil
   while its drain holds no such plan."
  [rests moves]
  (when-let [{n :plan :keys [instances]} (first (vals rests))]
    (let [off? (reduce (fn [m {:keys [instance from to]}]
                         (cond (= {:plan n} to) (assoc m instance false)
                               (= n from)       (assoc m instance true)
                               :else            m))
                       {} (sort-by :seq (vals moves)))]
      (vec (remove off? instances)))))

(defn- slice-unlandable
  "`ws/slice-unlandable` of slice `w` over the relations about it: the plans its plan rests on
   (`rests`, from its drain's plan) that no slice standing landed was started from (`siblings`, its
   drain's landed slices), else whether its newest review of its batch passed — today's reading of
   its own ledger, against the batch `batch-here` answers it."
  [w rests siblings]
  (let [landed-plans (into #{} (map :roster-plan) (vals siblings))
        unlanded (vec (remove landed-plans (:rests-on (first (vals rests)))))]
    (cond
      (seq unlanded)
      {:reason :rests-unlanded :rests-on unlanded
       :message (str (:id w) " rests on plans not yet landed: " (str/join ", " unlanded))}
      (not (ws/slice-review-passed? w))
      {:reason :not-ready :message (str (:id w) " has not passed its newest review")})))

(defn slice-position
  "`:slice-position`: today's `drain/slice-position` of the slice, over its own ledger and core (its
   units, which its landing grants are read off) and the relations about it — its drain's mode
   (`:slice-drain-mode`, there exactly when the drain reads as a workstream), the clearances and
   landing requests naming it that its own drain wrote (another drain's say nothing of where it
   stands), the plans its plan rests on, the batch that plan holds after its drain's moves and its
   drain's landed slices. The drain it reads is a stand-in naming the drain: every reading of it is
   answered from those relations."
  [{k :ws} {:keys [live rec core ix of mode cleared requests rests moves siblings]}]
  (when-let [s (first (vals of))]
    (when-let [g (deep/workstream-of k live rec core ix)]
      (let [drain-id (id-of (:drain s))
            m (first (vals mode))
            ;; the two relations are keyed by the slice their row names, whichever drain wrote it
            by-its-drain (fn [rows] (filter #(= (:drain s) (:ws %)) (vals rows)))
            read-ws @#'ws/read-ws
            mine? (fn [sid] (= sid (:id g)))]
        (group/run :slice-position k (:state g) (:digests g)
                   {#'ws/read-ws (fn [p id] (if (= id drain-id)
                                              (when m {:project p :id id :entries []})
                                              (read-ws p id)))
                    #'dr/cleared? (fn [_ sid] (and (mine? sid) (boolean (seq (by-its-drain cleared)))))
                    #'dr/autonomous? (fn [_] (= :autonomous (:mode m)))
                    #'dr/landing-requests (fn [_ sid] (if (mine? sid) (vec (sort-by :seq (by-its-drain requests))) []))
                    #'ws/slice-batch-here (fn [_ _] (batch-here rests moves))
                    #'ws/slice-unlandable (fn [_ w] (slice-unlandable w rests siblings))}
                   #(vector {:ws k :position (dr/slice-position (:project g)
                                                                 (ws/read-ws (:project g) (:id g)))}))))))

(defn drain-position
  "`:drain-position`: today's `drain/drain-position` of a drain, over its own ledger and its slices
   that stand landed (`:roster-landed`), which answer `ws/stands-landed?`."
  [{k :ws} {:keys [live rec ix landed]}]
  (when-let [g (deep/workstream-of k live rec nil ix)]
    (when (some #(= :drain (:kind %)) (get-in g [:whole :entries]))
      (let [landed-ids (into #{} (map (comp id-of :roster-slice)) (vals landed))]
        (group/run :drain-position k (:state g) (:digests g)
                   {#'ws/stands-landed? (fn [_ id] (contains? landed-ids id))}
                   #(let [w (ws/read-ws (:project g) (:id g))]
                      [{:ws k :position (dr/drain-position (:project g) w)
                        ;; the records a person may owe a move over, which `placed-by` names
                        :proposal (:seq (last (dr/pending-proposals w)))
                        :claim    (:seq (dr/pending-claim w))
                        :census   (:seq (dr/newest-census w))}]))))))

;; ── loop progress ────────────────────────────────────────────────────────────

(defn progress-add
  "The newest :progress record of the stream: its seq and body's digest."
  [acc r]
  (if (and (= :progress (:kind r)) (or (nil? acc) (> (:seq r) (:seq acc))))
    {:seq (:seq r) :body (:body r)}
    acc))

(defn progress-extract
  "The stream's newest :progress record's progress, read as `records/newest-record` reads it: the
   record as it was appended, never parsed against a read contract (:progress has none)."
  [acc [k]]
  (when acc
    (when-let [p (:progress (rv/*fetch* (:body acc)))]
      {:ws k :progress p})))

(defn claim-loop
  "`:claim-loop`: the loop stream the workstream's review claim names."
  [{k :ws} {:keys [core]}]
  (when-let [c (get-in (first (vals core)) [:state :review-claim])]
    (when (:loop c)
      [{:ws k :loop (str "loop:" (first (str/split k #"/" 2)) "/" (:loop c))}])))

;; ── main → open units ────────────────────────────────────────────────────────

(defn main-add
  "The newest main noted of the project, by when it was observed; a later note observed no later
   keeps the first."
  [acc r]
  (if (or (nil? acc) (> (:observed-at r) (:observed-at acc))) r acc))

(defn main-extract [acc [p]] (when acc {:project p :commit (:commit acc) :observed-at (:observed-at acc)}))

(defn open-unit
  "`:open-unit`: each open unit of the workstream, with the project it names (as the core holds it,
   unnormalised), what `d/rebases-owed` reads of it — its status, its base, the main the core's tries
   were onto and whether they handed its rebase over, an agent's failed one, and the landing queue's
   hold on the workstream — and whether the workstream is closed."
  [{k :ws} {:keys [core]}]
  (when-let [st (:state (first (vals core)))]
    (for [u (vals (:units st)) :when (= :open (:status u))]
      {:ws k :unit (:id u) :project (:project u) :status (:status u) :base (:base u)
       :rebase (select-keys (:rebase u) [:onto :handed-over]) :rebase-failed (:rebase-failed u)
       :queued-landing (:queued-landing st)
       :closed (boolean (:closed? st))})))

(defn units-cold
  "`:units-cold`: a workstream's units of one project are cold while it is closed — no main moving
   reaches them."
  [{k :ws p :project} {:keys [units]}]
  (when (some :closed (vals units)) [{:ws k :project p}]))

(defn rebases-owed
  "`:rebases-owed`: the open units of a project that owe a rebase onto the project's newest main, and
   who owes it — `d/rebases-owed` over the units' rows, with the main the project's, not the one
   noted on this workstream."
  [{k :ws p :project} {:keys [units main]}]
  (when-let [onto (:commit (first (vals main)))]
    (for [owed (d/rebases-owed {:units (into {} (map (fn [u] [(:unit u) (assoc u :id (:unit u))])) (vals units))
                                :mains {p {:commit onto}}
                                :queued-landing (:queued-landing (first (vals units)))})]
      (assoc owed :ws k))))

;; ── the review lease ─────────────────────────────────────────────────────────

(def grace-ms
  "How long after its lease passed control lapses a claim."
  (policy/of [:claim :lapse-grace-ms]))

(defn lease-add
  "The claim the stream's lease facts leave held, with the lease it holds until: a :taken claim at
   its lease-until, moved by each renewal control keeps of it, gone at its release or lapse."
  [acc r]
  (case (:f r)
    :review-claim (case (:op r)
                    :taken {:loop (get-in r [:claim :loop]) :until (get-in r [:claim :lease-until])}
                    (:released :lapsed) nil
                    acc)
    :lease-renewal (if (and acc (= (:loop acc) (:loop r))) (assoc acc :until (:until r)) acc)
    acc))

(defn lease-order [r] [(:tx r) (:i r)])

(defn lease-extract
  "The held claim's loop, its lease, and when control is due to lapse it."
  [acc [ws]]
  (when (and acc (int? (:until acc)))
    {:ws ws :loop (:loop acc) :until (:until acc) :due-at (+ (:until acc) grace-ms)}))

;; ── project gates ────────────────────────────────────────────────────────────

(defn gate
  "`:gate`: the workstream's Needs you card, as its board row holds it."
  [{k :ws} {:keys [board]}]
  (when-let [g (get-in (first (vals board)) [:entry :gate])]
    [{:ws k :project (first (str/split k #"/" 2)) :gate g}]))

(defn gate-ask
  "`:gate-ask`: the card the core's ask makes of the workstream's row (`board/core-gate`), where it
   owes one."
  [{k :ws} {:keys [board]}]
  (when-let [g (get-in (first (vals board)) [:gate-parts :ask])]
    [{:ws k :project (first (str/split k #"/" 2)) :gate g}]))

(defn gate-needs
  "`:gate-needs`: the card its needs make of the row — a landing, a failed start or a stall, a move
   its position owes — where it owes one, whatever the core asks."
  [{k :ws} {:keys [board]}]
  (when-let [g (get-in (first (vals board)) [:gate-parts :needs])]
    [{:ws k :project (first (str/split k #"/" 2)) :gate g}]))

;; ── the declaration ──────────────────────────────────────────────────────────

(def ^:private ix-bound 8192)

(def base
  "The base relations the bench posts: control's renewals and the stand-in's lapses."
  {:lease-renewal {:key [:ws :tx :i] :attrs {:ws :string :tx :int :i :int :f :keyword :loop :string :until :int}
                   :append-only true}
   :lapse-posted {:key [:ws :loop :until] :attrs {:ws :string :loop :string :until :int :at :int}
                  :append-only true}})

(def slice
  "The R3 relations."
  {;; the recipe binding
   :binding {:group [:ws] :key [:ws] :reads {:b {:rel :recipe-bound}}
             :fold {:init nil :add `binding-add :extract `binding-extract :order `binding-order}}
   :binding-live {:join {:left :binding :right :ws-live :on [[:ws :ws]]} :key [:ws]}

   ;; drain ↔ slice
   :drain-entries {:select {:from :ledger-index :where `drain-entry?}}
   :slice-births {:select {:from :drain-entries :where `slice-birth?}}
   :clearances {:select {:from :drain-entries :where `clearance?}}
   :slice-returns {:select {:from :drain-entries :where `slice-return?}}
   :landing-requests {:select {:from :drain-entries :where `landing-request?}}
   :mode-entries {:select {:from :drain-entries :where `mode-entry?}}
   :slice-starts {:select {:from :drain-entries :where `slice-start?}}
   :slice-plans {:select {:from :drain-entries :where `slice-plan?}}
   :batch-moves {:select {:from :drain-entries :where `batch-move?}}
   :merged-entries {:select {:from :drain-entries :where `merged?}}
   :slice-of {:group [:ws] :key [:ws] :fn `slice-of
              :reads {:live {:rel :ws-live :bounded 1} :births {:rel :slice-births :bounded ix-bound}}}
   :cleared {:group [:ws] :key [:ws :seq] :fn `cleared
             :reads {:live {:rel :ws-live :bounded 1} :e {:rel :clearances :bounded ix-bound}
                     :returns {:rel :slice-returns :bounded ix-bound}}}
   :landing-request {:group [:ws] :key [:ws :seq] :fn `landing-request
                     :reads {:live {:rel :ws-live :bounded 1} :e {:rel :landing-requests :bounded ix-bound}}}
   :roster {:group [:ws] :key [:ws :seq] :fn `roster
            :reads {:live {:rel :ws-live :bounded 1} :e {:rel :slice-starts :bounded ix-bound}}}
   :slice-plan {:group [:ws] :key [:ws :planned] :fn `slice-plan
                :reads {:live {:rel :ws-live :bounded 1} :e {:rel :slice-plans :bounded ix-bound}}}
   :batch-move {:group [:ws] :key [:ws :seq] :fn `batch-move
                :reads {:live {:rel :ws-live :bounded 1} :e {:rel :batch-moves :bounded ix-bound}}}
   :drain-mode {:group [:ws] :key [:ws] :fn `drain-mode
                :reads {:live {:rel :ws-live :bounded 1} :rec {:rel :ws-record :bounded 1}
                        :e {:rel :mode-entries :bounded ix-bound}}}
   :landed {:group [:ws] :key [:ws] :fn `landed
            :reads {:live {:rel :ws-live :bounded 1} :status {:rel :ws-status}
                    :merged {:rel :merged-entries :bounded ix-bound}}}
   :roster-landed {:join {:left :roster :right :landed :on [[:roster-slice :ws]] :bounded {:left 64}}
                   :key [:ws :seq :roster-slice]}
   ;; the core's closure, off the stream's head: the one aspect a discarded stream keeps
   :core-closed {:select {:from :ws-state :where `closed-head?}}
   :slice-shut {:group [:ws] :key [:ws] :fn `slice-shut
                :reads {:live {:rel :ws-live :bounded 1} :status {:rel :ws-status}
                        :closed {:rel :core-closed :bounded 1}}}
   ;; a slice no row shuts is open, one the core never heard of included
   :open-slice {:anti-join {:left :roster :right :slice-shut :on [[:roster-slice :ws]] :bounded {:left 64}}
                :key [:ws :seq :roster-slice]}
   :slice-drain-mode {:join {:left :slice-of :right :drain-mode :on [[:drain :ws]] :bounded {:left 4096}}
                      :key [:ws :drain]}
   :slice-rests {:join {:left :slice-of :right :slice-plan :on [[:drain :ws] [:plan :planned]]
                        :bounded {:left 4096}}
                 :key [:ws :drain :plan]}
   :slice-moves {:join {:left :slice-of :right :batch-move :on [[:drain :ws]]
                        :bounded {:left 4096 :right 4096}}
                 :key [:ws :seq :drain]}
   :slice-siblings-landed {:join {:left :slice-of :right :roster-landed :on [[:drain :ws]]
                                  :bounded {:left 4096 :right 4096}}
                           :key [:ws :seq :drain]}
   :slice-position {:group [:ws] :key [:ws] :fn `slice-position
                    :reads {:live {:rel :ws-live :bounded 1} :rec {:rel :ws-record :bounded 1}
                            :core {:rel :ws-core :bounded 1} :ix {:rel :ledger-index :bounded ix-bound}
                            :of {:rel :slice-of :bounded 1} :mode {:rel :slice-drain-mode :bounded 1}
                            :cleared {:rel :cleared :by [:slice] :bounded 256}
                            :requests {:rel :landing-request :by [:slice] :bounded 256}
                            :rests {:rel :slice-rests :bounded 1}
                            :moves {:rel :slice-moves :bounded 4096}
                            :siblings {:rel :slice-siblings-landed :bounded 4096}}}
   :drain-position {:group [:ws] :key [:ws] :fn `drain-position
                    :reads {:live {:rel :ws-live :bounded 1} :rec {:rel :ws-record :bounded 1}
                            :ix {:rel :ledger-index :bounded ix-bound}
                            :landed {:rel :roster-landed :bounded 4096}}}

   ;; loop progress
   :loop-progress {:group [:ws] :key [:ws] :reads {:r {:rel :record}}
                   :fold {:init nil :add `progress-add :extract `progress-extract}}
   :claim-loop {:group [:ws] :key [:ws] :fn `claim-loop :reads {:core {:rel :ws-core :bounded 1}}}
   :claim-progress {:join {:left :claim-loop :right :loop-progress :on [[:loop :ws]] :bounded {:left 64}}
                    :key [:ws :loop]}

   ;; main → open units
   :project-main {:group [:project] :key [:project] :reads {:m {:rel :main-noted :by [:project] :on [:project]}}
                  :fold {:init nil :add `main-add :extract `main-extract}}
   :open-unit {:group [:ws] :key [:ws :unit] :fn `open-unit :reads {:core {:rel :ws-core :bounded 1}}}
   :units-cold {:group [:ws :project] :key [:ws :project] :fn `units-cold
                :reads {:units {:rel :open-unit :by [:ws :project] :bounded 256}}}
   :rebases-owed {:group [:ws :project] :key [:ws :project :unit] :fn `rebases-owed :tier :units-cold
                  :reads {:units {:rel :open-unit :by [:ws :project] :bounded 256}
                          :main {:rel :project-main :by [:project] :on [:project] :broadcast true :bounded 1}}}

   ;; the review lease
   :lease-facts {:union [:lease-renewal :review-claim] :key [:ws :tx :i]}
   :claim-due {:group [:ws] :key [:ws] :reads {:f {:rel :lease-facts}}
               :fold {:init nil :add `lease-add :extract `lease-extract :order `lease-order}}
   :claim-held {:anti-join {:left :claim-due :right :lapse-posted
                            :on [[:ws :ws] [:loop :loop] [:until :until]] :bounded {:left 1}}
                :key [:ws :loop :until]}
   :claim-held-live {:join {:left :claim-held :right :ws-live :on [[:ws :ws]] :bounded {:left 1}}
                     :key [:ws :loop :until]}

   ;; project gates
   :gate {:group [:ws] :key [:ws] :fn `gate :reads {:board {:rel :board-row :bounded 1}}}
   :gate-ask {:group [:ws] :key [:ws] :fn `gate-ask :reads {:board {:rel :board-row :bounded 1}}}
   :gate-needs {:group [:ws] :key [:ws] :fn `gate-needs :reads {:board {:rel :board-row :bounded 1}}}
   :gate-needs-left {:anti-join {:left :gate-needs :right :gate-ask :on [[:ws :ws]]}}
   :gate-ops {:union [:gate-ask :gate-needs-left] :key [:ws]}})

(def declaration
  "The R1 declaration with the R2 relations (`deep/slice`, which read R3's) and the R3 relations
   and base relations beside it."
  (-> rv/declaration
      (update :base merge base)
      (update :derived merge deep/slice slice)))

(def families
  "The R3 relations by the reading they make up, in the order the report lists them."
  {:binding [:binding :binding-live]
   :drain-slice [:drain-entries :slice-births :clearances :slice-returns :landing-requests :mode-entries :slice-starts
                 :slice-plans :batch-moves :merged-entries :slice-of :cleared :landing-request :roster :slice-plan
                 :batch-move :slice-moves :drain-mode :landed :roster-landed :core-closed :slice-shut :open-slice
                 :slice-drain-mode :slice-rests :slice-siblings-landed
                 :slice-position :drain-position]
   :loop-progress [:loop-progress :claim-loop :claim-progress]
   :main-broadcast [:project-main :open-unit :units-cold :rebases-owed]
   :lease [:lease-facts :claim-due :claim-held :claim-held-live]
   :gates [:gate :gate-ask :gate-needs :gate-needs-left :gate-ops]})

(def relations
  "Every R3 relation."
  (vec (mapcat val families)))
