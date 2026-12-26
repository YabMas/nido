(ns nido.coordinator.reading.board
  "A workstream's board row, whole: where it sits, who owes it, what it is doing, the card it puts on
   Needs you, and its winding-down row once it is finished. Pure over the inputs its caller hands in;
   `nido.coordinator.work` fetches them.

   THE INPUTS, one map per workstream:

     :project      its project
     :record       its record — identity, refs, intake and index rows
     :ledger       its ledger, each entry parsed, and its text for one that does not parse
     :sessions     its units' sessions, in unit order
     :core         what the core answers of it (`nido.core.answers/of`), nil when the core holds none: its :state, its
                   :activity, its :failure, whether a person holds every open unit (:held-units?), its
                   :position, the unit whose start failed (:failed-start), whether the landing queue
                   moves its change on by itself (:moves-on?), the rebase it has long tried in vain
                   (:rebase-held-back), and the asks awaiting the person, the machine's :failures
                   apart from the :questions
     :core-settled what the core would answer of it once its close reached the core: nothing asked,
                   and no failed start
     :status       the pipeline's status of it
     :standing-of  a function of a design record, how that design stands
     :claim-landing a function of a :design's seq, how the claim that design holds stands on the
                   project's main, for a drain whose claim waits on the person
     :open-slice?  whether a slice of it is open, for a drain
     :claim        the claim its running turn holds
     :queued       its change in the landing queue with its place there, nil when it has none there
     :held-start?  whether its failed start is held on a nido defect phoned home

   :core-settled, :sessions, :status, :open-slice?, :claim, :queued and :held-start? may each be a
   delay, forced only where the row asks for it: :queued only while the core holds a queued change. A
   settled row with none, unless it is dismissed, forces none of them but :sessions and asks how no design stands, which is what keeps a board of a thousand settled workstreams cheap."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.activity :as activity]
   [nido.coordinator.reading.card :as card]
   [nido.coordinator.reading.establish :as establish]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.naming :as naming]
   [nido.coordinator.reading.phase :as phase]
   [nido.coordinator.reading.pipeline :as pipeline]
   [nido.coordinator.reading.standing :as standing]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.ask :as ask]))

;; ── what a ledger entry renders as ────────────────────────────────────────────

(defn- first-heading
  "The text of the first markdown heading in `md` (e.g. '# Verdict' -> \"Verdict\"),
   or nil."
  [md]
  (some->> md
           str/split-lines
           (some #(second (re-matches #"#+\s+(.*)" %)))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :map]}
  entry->report
  "Render the entry `entry` (an index row) of `ledger` as a `:format`-tagged gate report. An
   entry written as EDN is a typed event, which the ledger answers parsed through the
   read contract (report/parse-event, which accepts any shape that was writable when
   the entry was written) and stamped with its :seq and :at; any other entry is
   markdown (:format :markdown). A typed EDN entry that fails to read/validate degrades to a
   :markdown payload of its raw text rather than blanking the pane.

   :seq is load-bearing, not decoration: it is the ledger position a rendered
   gate binds its buttons to, so a click can be checked against the report that
   drew it (option-actions -> choose-option!)."
  [ledger entry]
  (let [edn? (= "edn" (:ext entry))]
    (or (when edn? (ledger/cited ledger (:seq entry)))
        (let [md (ledger/text-at ledger (:seq entry))]
          (cond-> {:format   :markdown
                   :kind     (:kind entry)
                   :seq      (:seq entry)
                   :at       (:at entry)
                   :title    (first-heading md)
                   :markdown md}
            ;; A typed entry that would not read is NOT freeform markdown, and
            ;; rendering it as if it were is the same conflation this codebase
            ;; keeps having to undo: the reader cannot tell a corrupt record from
            ;; one it is simply too old to understand. Unmerged stacks writing
            ;; kinds the running daemon has never heard of is a NORMAL condition
            ;; here — the daemon reads src/ once at startup — so the honest answer
            ;; is the common one, and it says which of the two it is.
            edn? (assoc :degraded
                        {:kind   (:kind entry)
                         :reason (if (contains? report/event-schemas (:kind entry))
                                   :schema-mismatch
                                   :unknown-kind)}))))))

(defn ^{:malli/schema [:=> [:cat :Ledger :any] [:maybe :map]]}
  report-at
  "The entry of `ledger` whose :seq is `seq-n`, rendered via entry->report, or nil when it holds none
   there. It carries what the entry says and nothing the entry points at: a review's sealed rounds and
   a walk's plan are the work plane's to add where it shows them."
  [ledger seq-n]
  (some->> (some #(when (= seq-n (:seq %)) %) (:entries ledger)) (entry->report ledger)))

(defn- intake-fallback
  "Synthetic markdown report from a workstream's stored intake text (un-triaged
   Slack inbox), or nil. The last-resort report when no ledger entry exists."
  [w]
  (when-let [intake (:intake w)]
    (let [text (or (-> intake :payload :text) (-> intake :payload :title) "")]
      (when (seq text)
        {:format   :markdown
         :kind     :slack-report
         :at       (:created-at w)
         :title    (first-heading text)
         :markdown text}))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :Ledger] [:maybe :map]]}
  latest-report
  "The most recent record of its work of the workstream whose record is `w` and ledger `ledger`, as a
   `:format`-tagged gate report, or nil: its newest entry that is not a status entry — a close or a
   stage set says nothing a gate shows — falling back to its stored intake text, so an un-triaged
   :incoming Slack report still shows its message body."
  [w ledger]
  (if-let [newest (ledger/newest-record ledger)]
    (entry->report ledger newest)
    (intake-fallback w)))

(defn- owed-seq
  "The :seq of the record the move `position` owes a person was placed on — the record its
   question was written in — or nil when the position owes a person nothing or its move reads no
   record. The position's own reading (`:placed-by`, what `pipeline/of`'s fold read to place it),
   never a second one: a later record of the same kind leaves the move owed over the earlier one."
  [position]
  (when (card/awaiting-human position) (:placed-by position)))

(defn ^{:malli/schema [:=> [:cat :Ledger [:maybe :map] [:maybe :map]] [:maybe :map]]}
  answered-report
  "The report a gate's actions answer: the record the move `position` owes a person was placed on
   (`owed-seq`) — whatever was appended after it — or `report` (the latest) when the position owes
   no such record, or its record cannot be read.

   A blocker holds the workstream until an answer names it, whatever lands on top: a review
   round, a verdict, or a close that a reopen undoes. So does every other owed move: a triage
   verdict until it is accepted. A gate built from the latest report then answered the wrong record: a note
   appended over a triage took its directions away, and Apply accepted the note.

   The one reading of which record a gate acts on. The gate builds its actions from it, the Ask
   reads it (`ask-inputs`), and every resolver a positioned button reaches re-reads it as its
   freshness check: a click is current while the record it was rendered from is still the one owed."
  [ledger report position]
  (let [owed (owed-seq position)]
    (if (and owed (not= owed (:seq report)))
      (or (report-at ledger owed) report)
      report)))

;; ── where a row sits ──────────────────────────────────────────────────────────

(defn- to-spine
  "Project one wsv row onto the single spine: its :source is the spine's :origin.

   The one function BOTH row paths pass through — the board list and the detail pane. Where a workstream's row
   sits is status's answer and is added by `with-status`."
  [row]
  (-> row
      (assoc :origin (:source row))
      (dissoc :source)))

(def ^:private unrendered-bands
  "Stages with no band on the board (`board-bands`), whose rows carry no phase progress.
   :done is dropped by grouped-by-stage outright; :dismissed is grouped there and never
   banded; :drained is every drain and slice, whose own page is /drains."
  #{:done :dismissed :drained})

(defn- band-of
  "The board band of an OPEN workstream, read off its `ledger`: :drained for a drain or a slice,
   whatever it holds — /drains shows them, never the overview; in progress while status places it
   at an unanswered blocker; for a ledger the pipeline cannot read, the
   stage chosen for it else in progress; settled when status's position says a person
   settled it in Notion; a person's or nido's recorded stage choice, while no record of the work
   is newer than it — the intake pen among them, which queueing a report records; a one-off's own band;
   else where its position says the work is."
  [ledger origin position]
  (let [chosen   (standing/chosen-stage ledger)
        ;; Status places a ticket settled in Notion since its last stage choice; read off the
        ;; position, never off the entry, so the band and the pane's owed-by are one answer.
        settled? (some? (:settled-in-notion position))]
    (cond
      ;; An unanswered blocker is answered only by an entry naming it, never by a stage choice
      ;; made over it nor by where the workstream came from: status places it :blocked, and the
      ;; band takes that from status. (A settlement never stands over one, so this is not ahead
      ;; of :done.)
      (contains? #{:drain :slice} origin)            :drained
      (= :blocked (:at position))                    :in-progress
      ;; A ledger of records the pipeline cannot read is a person's reading, not a derivation:
      ;; it keeps the stage a person chose for it, and is otherwise in progress — never moved
      ;; on to a later band by a default.
      (= :unplaceable (:at position))                (or chosen :in-progress)
      settled?                                       :done
      chosen                                         chosen
      (= :scratch origin)                            :in-progress
      (= :triage-awaiting (:at position))            :triage
      ;; An assigned issue needs no triage: its body is the brief, so it waits for a person to
      ;; pick it up, as a triaged ticket does.
      (= :intake (:at position))                     (if (#{:triaged :issue} (:intake position))
                                                       :ready
                                                       :triage)
      :else                                          :in-progress)))

;; What a row says about its coordination — its band, who owes it, whether anything runs, whether
;; it needs the person — is one reading: `activity/of` over the row's observation, built here from
;; what the caller hands in of the records and the core.

(def ^:private intake-bands
  "The bands whose rows wait on the person's Promote or Apply, which the board offers them."
  #{:incoming :triage :ready})

(def ^:private drain-pass-positions
  "The positions record-drain places as nido's move on an autonomous drain: a cleared slice whose
   landing nido's drain pass grants or renews, and an exhausted drain it closes. That pass, not
   the core, makes the move, so the idle core owes it nothing."
  #{:slice-autonomous :drain-closing})

(defn- waits-on
  "The deliberate wait a workstream open in band `band` at position `at` rests on, or nil:
   :landing-under-way for a slice whose landing is under way (record-drain's :slice-landing),
   which its merge or its landing's failure moves, and for a change the landing queue moves on by
   itself, as the core answers (`moves-on?`); :drain-pass for a position nido's drain pass moves
   (`drain-pass-positions`); :person-act for a row on an intake band; :open-slice for a drain while a
   slice of it is open (`open-slice?`, forced only on the band drains sit on) — that slice's own row
   says whether it is stalled; and :main-look for a claim nobody has looked for on main yet
   (`unlooked?`), which the intake host does."
  [band at moves-on? unlooked? open-slice?]
  (cond
    (or (= :slice-landing at) moves-on?) :landing-under-way
    (drain-pass-positions at)      :drain-pass
    unlooked?                      :main-look
    (contains? intake-bands band) :person-act
    (= :drained band)              (when (force open-slice?) :open-slice)))

(defn ^{:malli/schema [:=> [:cat :map :any [:maybe :keyword] [:maybe :map]] :Observation]}
  observation
  "The workstream's `activity/Observation`: the record facts `facts` (`pipeline/status`, or nil for
   a settled row nobody reads it for), whether it is settled, its band, and what the core answers of
   it (:core of the inputs, nil when the core holds none) — its activity, whether it holds an open
   unit nobody holds, and the claim its turn holds while that turn is :working."
  [{:keys [core open-slice? claim]} closed? band facts]
  (let [;; An open watch is the deliberate wait it rests on, named by the why of the one that
        ;; lapses soonest: it wakes the conductor when it fires or lapses, so it is no stall. A
        ;; landing under way — a slice's, or a change the landing queue moves on, or the drain
        ;; pass that moves a slice — outranks it: that is the move the row is waiting on.
        own     (when-not closed?
                  (waits-on band (get-in facts [:position :at]) (:moves-on? core)
                            (= :not-looked (get-in facts [:position :claim-landing :standing])) open-slice?))
        watched (when-not (or closed? (#{:landing-under-way :drain-pass} own))
                  (first (sort-by (juxt :lapses-at :id) (vals (get-in core [:state :watches])))))]
    {:closed?    (boolean closed?)
     :band       band
     :owed-by    (:owed-by facts)
     ;; Some moves are owed whether or not the recipe runs, a refused landing's among them: the person
     ;; may have pressed Land after taking the recipe off.
     :activated? (boolean (or (:activated? facts)
                              (activity/owed-regardless? {:at      (get-in facts [:position :at])
                                                          :person? (= :person (:owed-by facts))
                                                          :drain?  (:drain? facts)})))
     :at         (get-in facts [:position :at])
     ;; A Land the person makes. A Land the core already holds as a grant (placed :land-granted) is
     ;; no landing: it is the landing queue's move where the project pushes main, else the seat's.
     ;; Read off `person-lands?`, never the move's mode: a cleared slice's :land is its drain's
     ;; to make.
     :landing?   (card/person-lands? (:position facts))
     :failure    (:failure core)
     :paused?    (boolean (or (:paused facts) (:held-units? core)))
     :held?    (some? core)
     :core     (:activity core)
     :movable? (boolean (some #(and (= :open (:status %)) (not (:held? %)))
                              (vals (get-in core [:state :units]))))
     :waits-on (if watched :watch own)
     :watching (:why watched)
     :claim    (when (and (not closed?) (= :working (:kind (:activity core)))) (force claim))}))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  coordination
  "The row fields `activity/of`'s answer `a` sets: :status as the marks read it, :needs-you, :failed,
   :engagement and :doing — one answer, so no two of them can disagree."
  [a]
  {:status     (cond-> (select-keys a [:owed-by :live :stalled :paused :needs-you :needs])
                 ;; Only when it is: a stuck turn is rare, and its mark is the only reader.
                 (:stuck a) (assoc :stuck true))
   :needs-you  (:needs-you a)
   :needs      (:needs a)
   :engagement (:engagement a)
   :doing      (:doing a)})

(defn- proposed?
  "Whether the workstream of `ledger` is an Establish workstream whose proposal awaits the person
   (`establish/establish-position` :establish-proposed) — theirs to decide, whatever
   closed it: its own landing closes it before the person decides."
  [ledger]
  (= :establish-proposed (establish/establish-position ledger)))

(defn- heard
  "The inputs `in` with the core as the workstream's person is to hear it: as they are, but on a
   workstream its ledger closed for good with an Establish proposal awaiting them (`proposed?`),
   while the core still asks, or does nothing over a unit whose session failed to start, with the
   core's answers once settled (:core-settled). Nobody is shown a question on a workstream closed
   for good, whose core close withdraws it, nor asked to retry a session for work that is over, so
   what needs the person on it is the proposal."
  [{:keys [core core-settled ledger] :as in}]
  (let [{:keys [activity failure]} core]
    (if (and (or (= :asking (:kind activity))
                 ;; While the core is at work the failed start is not the person's, and what runs shows.
                 (and (nil? activity) failure))
             (when-let [closed (standing/closure ledger)]
               (not= :between-phases (:outcome closed)))
             (proposed? ledger))
      (assoc in :core (force core-settled))
      in)))

(defn ^{:malli/schema [:=> [:cat :Ledger [:maybe :map] [:maybe :keyword] :any] :boolean]}
  finished?
  "Whether the workstream of `ledger` is finished for the board: its records close it other than
   between phases (`closure`), or its row reads :done (`stage`) — and no run of it is stuck
   (`stuck?`, the core's `nido.core.domain/activity` :stuck), and no Establish proposal of it
   awaits the person (`proposed?`). A stuck run's process will not exit, whatever closed the
   workstream, and only its recorded exit finishes it. The one reading the band, winding-down and
   the listing take, so none of them can place a stuck or undecided row where the others do not."
  [ledger closure stage stuck?]
  (boolean (and (not stuck?)
                (or (and closure (not= :between-phases (:outcome closure)))
                    (= :done stage))
                (not (proposed? ledger)))))

(defn ^{:malli/schema [:=> [:cat :Ledger [:maybe :map] :any] :boolean]}
  row-settled?
  "Whether nothing is underway on the workstream of `ledger`: its records close it (`closure`), or
   the core did (`core-closed?`) — but never one between phases, whose plan goes on, nor an
   Establish workstream whose proposal awaits the person (`proposed?`). The :closed? of the
   observation a board row and the drains pages both read, so neither says something runs where the
   other says nothing does."
  [ledger closure core-closed?]
  (boolean (and (or closure core-closed?)
                (not= :between-phases (:outcome closure))
                (not (proposed? ledger)))))

(defn- standing-design
  "The design whose plan governs the workstream (`standing/governing-design` — the one
   its gate opens under) when it stands — something let it be built (`:buildable?`), as
   `standing-of` answers of a design — or nil. Only a phased one is asked, so an unphased row pays no standing read: it has no progress
   whether or not its design stands."
  [ledger standing-of]
  (when-let [d (standing/governing-design ledger)]
    (when (and (seq (:phases d))
               (:buildable? (standing-of d)))
      d)))

(defn ^{:malli/schema [:=> [:cat :Ledger ifn?] [:maybe :map]]}
  phase-progress
  "Where the workstream of `ledger` is in its standing design's phase plan, nil for an
   unphased one, or one whose design no longer stands. `standing-of` answers a design's standing.

   Not part of `workstream-row`: it reads the design's standing, the costliest
   thing a row asks, and every row paid it — ~1000 rows per board refresh, nearly
   all of them in :done, which nothing draws."
  [ledger standing-of]
  (phase/progress (standing-design ledger standing-of) (:entries ledger)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :int] :map]}
  claim-on-main
  "How the claim the :design at seq `design` states stands on main, by what intake last noted of the
   workstream's waiting claim (`noted`, the core's :claim-on-main): its :standing, :commits, :generics
   and, unread, :why. :not-looked while nothing is noted of that design, which is no answer of main's."
  [noted design]
  (if (= design (:design noted))
    (select-keys noted [:standing :commits :generics :main :why])
    {:standing :not-looked}))

(defn ^{:malli/schema [:=> [:cat [:maybe ifn?] [:maybe :map]] [:maybe :map]]}
  place-claim
  "`position`, with what a claim waiting on the person takes from the project's main: the
   :claim-landing it has there — what `claim-landing` answers of the :design's seq — and, while main
   does not state it yet (:missing), could not be read (:unread) or was not looked at for it yet
   (:not-looked), its landing as the next move,
   since the person has nothing to approve until then. Any other position as it is, and so is a
   claim's where no `claim-landing` was handed in."
  [claim-landing position]
  (if (and claim-landing (= :claim-proposed (:at position)))
    (let [{:keys [standing] :as landing} (claim-landing (:placed-by position))]
      (cond-> (assoc position :claim-landing landing)
        (= :missing standing) (assoc :next {:stage :land-claim :mode :authoring})
        (#{:unread :not-looked} standing) (assoc :next {:stage :land-claim :mode :mechanical})))
    position))

(defn ^{:malli/schema [:=> [:cat :map :map :any] :map]}
  with-status
  "A spine row with its band, position and coordination.

   The band and position are the work records'. The core moves them too: the ledger reads
   :intake when it records none of the work — so does a workstream nobody activated, whose units
   the core ran all the same — and then the core's coordination says where it stands, and a
   workstream under way is out of the triage pen; a workstream the core closed is :done, unless its
   ledger waits between phases: a phase's landing closes it in the core too, and the gate is still
   the person's to assert.

   A row the core reads stuck (`nido.core.domain/activity` :stuck) is :in-progress whatever else
   would place it — settled, closed by the core, a background run — so no band the board leaves
   undrawn hides a process that will not exit; only its recorded exit moves it on.

   An Establish workstream whose proposal awaits the person (`establish/establish-position`
   :establish-proposed) is :in-progress and the person's move whatever closed it — its own landing
   closes it before the person decides.

   A row the core still asks the person about is not settled by its band: at :done by its ticket's
   status or a stage choice, it needs them until they answer or its ledger closes it.

   A row whose change is in the landing queue carries it (:queued), settled or not: a work record may
   be closed by hand while its change is still queued.

   A row that is not settled carries the rebase the core has long tried in vain
   (:rebase-held-back), as its caller read it: every further try reads it again.

   A row the ledger settled takes its band from its closure and reads no status — ~1000
   workstreams sit on a board and nearly all are settled and drawn nowhere, so skipping it is
   what keeps a refresh to the rows a person can see. It is still SHOWN, with status's position,
   when it is dismissed or a pane is open on it (`whole?`)."
  [{:keys [ledger status standing-of queued claim-landing] :as in} row whole?]
  (let [{:keys [core] :as in} (heard in)
        queued  (when (get-in core [:state :queued-landing]) (force queued))
        closed  (standing/closure ledger)
        outcome (:outcome closed)
        spine   (to-spine row)
        obs     #(activity/of (observation in %1 %2 %3))
        between? (= :between-phases outcome)
        stuck?  (let [a (:activity core)] (boolean (or (= :stuck (:kind a)) (:stuck a))))
        ;; An Establish workstream its own landing closed while its proposal awaits the person
        ;; is theirs to decide, not finished: status places it at :establish-proposed, and the
        ;; board shows it there, in progress and owed by the person.
        proposed? (proposed? ledger)]
    (if (finished? ledger closed nil stuck?)
      (let [stage  (if (= :dismissed outcome) :dismissed :done)
            shown? (or whole? (= :dismissed outcome))
            st     (when shown? (force status))]
        (cond-> (merge (assoc spine :stage stage :dismissed? (= :dismissed outcome))
                       (coordination (obs true stage st)))
          (not st) (dissoc :status)
          st       (assoc :position (:position st))
          queued   (assoc :queued-landing queued)))
      (let [st       (force status)
            pos      (:position st)
            core-at  (when (= :intake (:at pos)) (:position core))
            core-closed? (get-in core [:state :closed?])
            ;; An agent waits for the answer to what the core still asks, so only the ledger's own
            ;; close settles the row over it: never a :done band alone, which a ticket's status in
            ;; Notion or a stage choice gives.
            asking?  (= :asking (:kind (:activity core)))
            ;; The person's Land is a grant the core holds until a merge spends it, never a
            ;; ledger record: until then the candidate is landing, the seat's move on nido's
            ;; instruction. Never a slice's: record-drain's `slice-position` places a slice
            ;; whose grant is held — :slice-landing while its landing is under way, its owner's
            ;; position once it failed — so grant presence alone must not re-place it.
            granted? (contains? (get-in core [:state :grants]) :merge)
            landing? (and granted? (card/landing-positions (:at pos)))
            band     (cond
                       stuck?                                 :in-progress
                       proposed?                              :in-progress
                       between?                               :awaiting-gate
                       core-closed?                           :done
                       :else (let [b (band-of ledger (:origin spine) pos)]
                               (if (and core-at (#{:triage :ready} b)) :in-progress b)))
            ;; The one position the row is placed at: the observation's owed-by and landing
            ;; are read off it, never off the unplaced status.
            placed   (cond-> (or core-at (place-claim claim-landing pos))
                       ;; Past the spine, as a landing is: a :published change's own stage is the
                       ;; review it owes, which the standing Land goes on from.
                       landing? (assoc :at :land-granted :stage nil
                                       :next {:stage :land :mode :working-copy})
                       ;; A refused landing nobody's Land is held for — one the person ran
                       ;; themselves — is theirs to land again, with Land, once its review
                       ;; passed; until then it owes the review. Held, it is nido's to
                       ;; clear, or theirs from the third refusal in a row: the pipeline's next.
                       (and (= :landing-refused (:at pos)) (not granted?))
                       (merge (if (get-in pos [:refusal :review-passed?])
                                {:next {:stage :land :mode :release}}
                                {:next  {:stage :review-implementation :mode :mechanical}
                                 :stage :implementation})))
            facts    (assoc st :position placed :owed-by (pipeline/owed-by placed))]
        (cond-> (merge (assoc spine
                              :stage      band
                              :dismissed? false
                              :position   placed)
                       (coordination (obs (row-settled? ledger closed
                                                        (and (or (= :done band) core-closed?) (not asking?)))
                                          band facts)))
          (not (contains? unrendered-bands band))
          (assoc :phase (phase-progress ledger standing-of))

          queued (assoc :queued-landing queued)

          (:rebase-held-back core) (assoc :rebase-held-back (:rebase-held-back core)))))))

(defn ^{:malli/schema [:=> [:cat :map] :WorkstreamRow]}
  workstream-row
  "One display row for a workstream: what it is and where it came from — label, links, source,
   priorities, activity, open findings. Where it sits on the board, whether it needs a person and
   what is underway are status's to answer, and `with-status` adds them."
  [{:keys [project ledger sessions] ws :record}]
  (let [sessions (force sessions)]
    {:ws-id           (:id ws)
     :project         project
     :br-id           (:id (naming/ledger-ref ws))
     ;; promote-id stays Notion-or-GitHub. A Slack inbox workstream IS promotable,
     ;; but its promote decisions (:triaging etc.) are reported br-independently,
     ;; so it needs no promote-id.
     :promote-id      (or (:id (naming/notion-ref ws))
                          (some #(when (= :github-issue (:adapter %)) (:id %)) (:external-refs ws)))
     :label           (naming/label ws sessions)
     :tag             (naming/tag ws sessions)
     :links           (naming/ref-links ws)
     :source          (naming/ws-source ws)
     :priority        0
     :session-count   (count sessions)
     :last-activity   (naming/last-activity ws)
     :facets          (:facets ws)
     ;; Standing's answer, read off the ledger — the one placement asks. Asked only of a ledger
     ;; holding a findings round that is not settled: nearly none are, a board reads thousands
     ;; of rows, and only the board draws the count, never on a settled row — while a settled
     ;; review's findings are the costliest ledgers to read.
     :open-findings   (if (and (some #(= :findings (:kind %)) (:entries ws))
                               (let [c (standing/closure ledger)]
                                 (or (nil? c) (= :between-phases (:outcome c)))))
                        (count (standing/open-findings ledger))
                        0)}))

;; ── the card a row makes ──────────────────────────────────────────────────────

(def ^:private ask-kinds
  "The ledger kinds a person's question can live in beside the gate's report — a triage verdict
   or a Slack proposal — and the intent the question is judged against. Which of
   them a question reads is the ask registry's to say; this only fetches them."
  #{:triage :proposed-ticket :proposed-tickets :intent})

(defn- ask-inputs
  "What `ask/ask` reads for a gate: the record of each of `ask-kinds`, oldest first — for
   the kind the owed move was placed on, that record (`owed-seq`), whatever was appended after it;
   for every other kind, its newest — the live intent (the newest :intent — an amendment is
   appended, so the newest is the one standing), and the conductor's note when its newest decision
   is an escalation that parked nothing and was recorded over the very move `position` owes — its
   :owes equal to the position's."
  [{:keys [entries] :as ledger} report position actions]
  (let [owed     (owed-seq position)
        owed-e   (some #(when (= owed (:seq %)) %) entries)
        chosen   (->> entries
                      (filter #(ask-kinds (:kind %)))
                      (group-by :kind)
                      (map (fn [[k es]] (if (and owed-e (= k (:kind owed-e))) owed-e (last es))))
                      (sort-by :seq))
        records  (mapv #(entry->report ledger %) chosen)
        intent   (last (filter #(= :intent (:format %)) records))
        decision (->> entries (filter #(= :conduct-decision (:kind %))) last)
        d        (some->> decision (entry->report ledger))
        ;; Bound by identity, never by order: the escalation names the move it was written over
        ;; (:owes), and rides only on that same move.
        note     (when (and d
                            (= :escalate (first (:decision d)))
                            (nil? (:parked d))
                            (some? (:owes position))
                            (= (:owes d) (:owes position)))
                   (some-> (get-in d [:decision 1]) report/blocker-question-text str/trim not-empty
                           (->> (str "The conductor adds: "))))]
    (cond-> {:report  report
             :entries (vec (remove #(= :intent (:format %)) records))
             :actions (vec actions)}
      intent (assoc :intent intent)
      note   (assoc :note note))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :map]]}
  core-gate
  "The one card the asks the core holds awaiting the person put on Needs you for spine row `row`:
   while a machine-side failure stands among them (:failures of the core's answers — its conductor
   stopped) the :system-error card that says what failed and offers its recovery, Wake
   (`error-of-asks`), which comes before any question; else the oldest question, offered for
   answer (`gate-of-asks`). nil when the core holds no ask for it."
  [{:keys [project core]} row]
  (if-let [e (card/error-of-asks project row (:state core) (:failures core))]
    (merge (card/card project row :wake nil (:because e) (:actions e))
           (select-keys e [:what :because :failures :core-ask])
           {:needs :system-error})
    (card/gate-of-asks project row (:questions core))))

(defn- ledger-gate
  "The :ask card of spine row `row` whose position owes the person a move rather than the core
   asking: a blocker's answer, a verdict to accept, a phase gate — with the record that move was
   placed on as its report, the actions that make the move, and the Ask built for it from that
   record (`ask-inputs`). nil when the position owes the person nothing."
  [{:keys [project record ledger]} row]
  (when-let [owed (card/awaiting-human (:position row))]
    (let [{:keys [standing generics commits]} (get-in row [:position :claim-landing])
          several? (= :several standing)
          report  (cond-> (try (answered-report ledger (latest-report record ledger) (:position row))
                               (catch Exception _ nil))
                    ;; The refusals in a row, each in its words, which the card quotes.
                    (= :answer-refusal owed) (assoc :refusal (get-in row [:position :refusal]))
                    ;; The claim in the words approving it takes, or the commits that could be it.
                    (= :approve-claim owed)  (assoc :claim      generics
                                                    :candidates (when several? commits)
                                                    :drain      {:project project :ws-id (:ws-id row)}))
          ;; The actions are the owed move's, never the board band's: a triage verdict is
          ;; accepted as the triage band offers, and a cleared slice lands by its drain.
          actions (card/gate-actions (if (= :accept-triage owed) :triage (:stage row)) false (:origin row)
                                     {:report-format  (:format report)
                                      :options        (:options report)
                                      :questions      (report/triage-questions report)
                                      :several?       (card/asks-several? report)
                                      :awaiting       (cond
                                                        (= :slice-cleared (get-in row [:position :at])) :land-slice
                                                        ;; Main holds several commits that could be the
                                                        ;; claim: a button that names none is refused.
                                                        several? :name-the-commit
                                                        :else owed)
                                      :gate-criterion (get-in row [:phase :exit :criterion])
                                      :seq            (:seq report)})]
      (assoc (card/card project row owed report nil actions)
             :ask (ask/ask owed (ask-inputs ledger report (:position row) actions))))))

(defn- failure-gate
  "The :system-error card of spine row `row` whose failure is not an ask: a unit's session that
   failed to start, which nothing in the core will retry — offered as Retry, which hands the
   bring-up back to the core. nil when no unit's start failed. Retry is offered even when the
   session's start failure is held on a nido defect phoned home (`held-start?`) — a person may
   know the cause is gone — but the card says so, so it is not given blind."
  [{:keys [project core held-start?]} row]
  (when-let [u (:failed-start core)]
    (card/card project row :retry-start nil
          (str "A session failed to start"
               (when-let [d (some-> (get-in u [:session :detail]) (as-> d (or (:message d) d)) str not-empty)]
                 (str ": " d))
               (when (force held-start?)
                 (str ". It is held on a nido defect reported home: the clutch runs the code that "
                      "failed, so a retry may fail the same way.")))
          (card/gate-actions (:stage row) false nil {:awaiting :retry-start}))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :map]]}
  needs-gate
  "The card spine row `row` makes in the category it needs the person in (its :needs) when no core
   ask makes one: the landing a candidate waits on, the failed start or else the stall, or the move
   its position owes them."
  [{:keys [project] :as in} row]
  (case (get-in row [:status :needs])
    :landing      (card/landing-gate project row)
    :system-error (or (failure-gate in row) (card/stall-gate project row))
    :ask          (ledger-gate in row)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :map]]}
  row-gate
  "The card `row`'s activity puts on Needs you, in the category it needs the person in (its
   :needs): the core's ask when it holds one — a stopped conductor's among them — else the
   landing a candidate waits on, the failed start, the stall, or the move its position owes
   them. nil for a row whose activity does not need the person."
  [in row]
  (when-let [needs (get-in row [:status :needs])]
    (let [in (heard in)]
      (some-> (or (core-gate in row) (needs-gate in row))
              (assoc :needs needs)))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  unread-gate
  "The card of a workstream whose row cannot be told because its ledger claims an entry that cannot be
   read: the one the core's ask makes, which needs nothing of that ledger but whether it is closed —
   its row what the record and its sessions name, its activity what the core alone says. nil when the
   core asks the person nothing, and for one its ledger closed for good."
  [{:keys [project record ledger sessions] :as in}]
  (let [closed (standing/closure ledger)]
    (when (or (nil? closed) (= :between-phases (:outcome closed)))
      (let [a (coordination (activity/of (observation in false nil nil)))]
        (when (:needs-you a)
          (let [sessions (force sessions)]
            (core-gate in (merge a {:ws-id   (:id record)
                                    :project project
                                    :origin  (naming/ws-source record)
                                    :stage   :awaiting-gate
                                    :label   (naming/label record sessions)
                                    :tag     (naming/tag record sessions)
                                    :links   (naming/ref-links record)}))))))))

;; ── the row whole ─────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  settled?
  "Whether spine row `row` is settled. A stuck run is read apart from the engagement, which reads a
   closed workstream :settled whatever runs on it; a row whose process will not exit is never at rest."
  [row]
  (and (= :settled (:engagement row)) (not (get-in row [:status :stuck]))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  wind
  "The winding-down band's row of a finished workstream, less its live sessions, which change
   without this row being recomputed: the names of all its sessions are :workers."
  [{:keys [project ledger sessions] w :record}]
  (let [sessions (force sessions)]
    {:ws-id   (:id w)
     :project (name project)
     :stage   :winding-down
     :origin  (naming/ws-source w)
     :label   (naming/label w sessions)
     :outcome (or (:outcome (standing/closure ledger)) :done)
     :workers (mapv :name (remove :conductor sessions))}))

(defn ^{:malli/schema [:=> [:cat :map [:set :string]] [:maybe :map]]}
  still-live
  "Winding-down row `wind` of a finished workstream (`wind`) as the band shows it: with those of its
   sessions that are among `live`, or nil when none is."
  [wind live]
  (when-let [s (seq (filter live (:workers wind)))]
    (-> (dissoc wind :workers) (assoc :sessions (vec s) :needs-you false))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  entry
  "The board row of one workstream, whole, over its inputs: its :row, whether that row is :settled?,
   the :gate it puts on Needs you when it owes a card, whether the workstream is :finished?, and, when
   it is, its winding-down row as :wind."
  [{:keys [ledger] :as in}]
  (let [row       (with-status in (workstream-row in) false)
        settled?  (settled? row)
        ;; Not finished while stuck: a listing refresh reaches the row, so its exit is seen.
        finished? (finished? ledger (standing/closure ledger) (:stage row) (get-in row [:status :stuck]))]
    {:row       row
     :settled?  settled?
     :gate      (when (card/owes-card? row settled?) (row-gate in row))
     :finished? finished?
     :wind      (when finished? (wind in))}))
