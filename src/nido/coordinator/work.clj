(ns nido.coordinator.work
  "The work-plane core: the single vocabulary every surface (TUI, web) wraps.

   Sits ABOVE the coordinator record layer (nido.coordinator.record.workstream/.session/
   .workstreams-view/.promote/.scratch/.tickets) and presents the ONE coherent
   model from docs/superpowers/specs/2026-06-16-coherent-workstream-core-and-thin-
   surfaces-design.md: a single stage spine (intake→triage→ready→in-progress→done),
   scratch folded in at :in-progress, and runs presented as autonomous sessions.
   Surfaces render + route; all model logic lives here. Ships as a projection over
   today's storage — no migration."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [cognitect.transit :as transit]
   [malli.core :as m]
   [nido.platform.jj :as jj]
   [nido.platform.clutch :as clutch]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.lane.facets :as facets]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.lane.phase :as lphase]
   [nido.coordinator.source.start-failures :as start-failures]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.ask :as ask]
   [nido.coordinator.lane.drain :as drain-lane]
   [nido.coordinator.lane.establish :as establish-lane]
   [nido.coordinator.lane.start :as start]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.review-queue :as review-queue]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.tickets :as tickets]
   [nido.coordinator.record.triggers :as triggers]
   [nido.platform.io :as io]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.drain :as rdrain]
   [nido.coordinator.record.establish :as restablish]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.view.drains :as drains-view]
   [nido.coordinator.view.establish :as establish-view]
   [nido.coordinator.view.landings :as landings-view]
   [nido.coordinator.view.recoveries :as recoveries-view]
   [nido.coordinator.view.review-queue :as review-queue-view]
   [nido.coordinator.view.activity :as act]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.coordinator.view.schedules :as schedules]
   [nido.coordinator.work.core :as wcore]
   [nido.core.provision :as provision]
   [nido.core.client :as core-client]
   [nido.core.replica :as replica]
   [nido.core.domain :as domain]
   [nido.core.landing :as landing]
   [nido.notion.client :as notion]
   [nido.notion.views :as views]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.slack.client :as slack]
   [nido.platform.process :as proc]
   [nido.platform.project :as project]
   [nido.session.casualties :as casualties]
   [nido.session.failure :as failure]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.state :as sstate]))

(def stages
  "The canonical spine, in order — session/lifecycle-stages, sequenced. A PR merge
   is the event that advances :shipping → :done; :shipping is the merge-pipeline
   stage entered by `nido ship`.

   These are STORED stage names, because both readers turn them into one: the TUI
   stage picker feeds set-stage! straight from this vector, and default-target
   validates a project's configured override against it. Every entry must be a
   key grouped-by-stage emits: picking a name it has no key for writes a stage
   no band holds, and the workstream drops off the board."
  [:incoming :triage :ready :in-progress :shipping :done])

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  board-bands
  "Ordered [stage rows] pairs the board renders out of a `grouped` map, empty
   bands dropped: :shipping, :in-progress (most-advanced first), :awaiting-gate —
   closed between phases, live session or not, since what they wait on is a
   person rather than a session — then :triage, the triages nido has a session on (in flight
   or parked) — then :winding-down — finished workstreams still holding live resources, whether
   nido settled them or Notion did (bring-down! is their one action). The ONE
   place the band list lives, so no surface can disagree about it.

   The board is work nido is driving, and nothing else. A triage with a session on it is
   driven work: its sessions are the ones a person picks up, and with the band off the board
   they were reachable only through the gate inbox, and not at all between a reply and the
   next park. Queued triage, :incoming and :dismissed rows are grouped but deliberately NOT
   banded — intake nido has not started is not something the surfaces offer — so a row in one
   of those is off the board; it still shows on needs-you when gated. The backlog (:ready)
   and the archive (:done) live in Notion and are never emitted by grouped-by-stage.

   Every row `grouped-rows` emits outside those is on exactly one band — the guarantee that
   nothing nido drives can be hidden (a source filter defaulting to :notion once hid every
   :in-progress row)."
  [grouped]
  (into []
        (keep (fn [[stage rows]] (when (seq rows) [stage (vec rows)])))
        [[:shipping      (:shipping grouped)]
         [:in-progress   (:in-progress grouped)]
         [:awaiting-gate (:awaiting-gate grouped)]
         [:triage        (get-in grouped [:triage :in-flight])]
         [:winding-down  (:winding-down grouped)]]))

(defn- lettered-ids
  "One action id per letter, `prefix`-<letter>. The vector IS the letter->position
   mapping both ways, so a letter is never stored anywhere."
  [prefix]
  (mapv #(keyword (str prefix "-" (str/lower-case %))) report/option-letters))

(def option-action-ids
  "Gate action id per blocker-option position — :option-a … :option-f. Fixed ids
   rather than an encoded payload: a click POSTs an id and nothing else, so the
   text the agent is resumed with is built HERE, from the ledger, at click time
   (choose-option! → option-input). Same reasoning as approval-input — an answer
   the browser could compose is an answer that can arrive saying anything."
  (lettered-ids "option"))

(def ^:private option-index
  "Action id → the blocker-option position it selects."
  (into {} (map-indexed (fn [i id] [id i])) option-action-ids))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  option-action?
  "True for an :option-<letter> gate action id."
  [action-id]
  (contains? option-index action-id))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  position-carrying-action?
  "True for a gate action whose button is rendered with the ledger position it
   was read at, and whose resolver refuses a click that no longer names the
   report the gate answers (`gate-report`).

   It answers a question about `gate-actions`' output, so it lives beside it: a
   surface that decided for itself which ids carry a position would be holding a
   second copy of this, free to disagree — which is exactly what happened. The
   web read the position back for option buttons only, so a positioned button
   arrived with no position, took the stale branch, and nothing it answered was
   ever recorded from the dashboard.

   Anything added here needs the same two things an option button has: a :seq on
   its descriptor, and a resolver that compares it before acting."
  [action-id]
  (or (option-action? action-id)
      (contains? #{:apply :defer :land :answer-questions :approve-recipe :approve-claim :try-again} action-id)))

(defn- lettered-actions
  "One button per branch of an enumerated question, lettered by position. `:kind
   :mutation` because these are resolved nido-side, like :land — the descriptor
   carries no input for the browser to send. Order is the record's order, so the
   letters here and the letters on the card cannot disagree.

   `ids` is the action-id vector the letters resolve into and `title` builds a
   branch's hover text from its position and itself: the two things that differ
   between the kinds of question this shape answers. `:recommended?` is read off the branch, so a vocabulary
   that has no such notion simply gets no primary button rather than a rule of
   its own.

   `entry-seq` is the ledger position of the report these were built from. It
   rides on every button and comes back with the click, because a LETTER ALONE
   IS NOT AN ANSWER: it only means something relative to the question that was on
   screen, and by click time the ledger may hold a different one (the agent
   appended, another tab answered). The resolver refuses on the mismatch. Omitted
   when unknown, which fails closed there rather than resolving blind.

   Branches past the letter set get no button. Both writers are capped at it, so
   this bites only on a record written before the cap."
  [ids entry-seq branches title]
  (vec (map-indexed
        (fn [i branch]
          (cond-> {:id    (nth ids i)
                   ;; The LETTER alone. The branch is spelled out on the card
                   ;; directly above, which is the whole reason the branches are
                   ;; lettered: the reader picks by matching a letter, not by
                   ;; re-reading the branch on a button. Putting the label here
                   ;; too made a row of buttons as wide as three sentences.
                   :label (report/option-letter i)
                   ;; …but a button reading "A" says nothing on its own once the
                   ;; card scrolls away, so the branch rides along as the hover
                   ;; title, where it costs no layout.
                   :title (title i branch)
                   :kind  :mutation
                   :style (if (:recommended? branch) :primary :default)}
            entry-seq (assoc :seq entry-seq)))
        (take (count ids) branches))))

(defn- option-actions
  "One button per branch of a blocker's :options, lettered. None is a Land: choosing a branch
   answers the question, and landing is the gate's own Land."
  [entry-seq options]
  (lettered-actions option-action-ids entry-seq options (fn [_ opt] (:label opt))))

(defn ^{:malli/schema [:=> [:cat :keyword :boolean [:? :any] [:? :map]] :any]}
  gate-actions
  "Follow-actions for a gate, derived from its spine `stage` and whether a session is
   `parked?`. Each is a descriptor {:id :label :kind :style (:input)}:
     :kind :mutation -> one-click button, resolved nido-side (resolve-gate! on :id).
     :kind :resume   -> resume the parked agent. With :input it renders a one-click
                        button carrying that canned input (e.g. Apply -> \"apply\");
                        without :input it renders the free-text reply textarea.
   :style is a render hint (:primary | :danger | :default).

   `origin` is accepted and ignored — it once fenced Dismiss off Notion triage rows
   (2026-07-17-triage-routing-model-design.md §5, on the grounds that a local dismiss
   was a no-op there). It is no longer: to-spine's :dismissed stamp makes the veto
   stick, and the Dismissed band + Restore make it reversible instead of silent.
   The arg stays for call-site compatibility.

   `{:options [...]}` is the CURRENT report's blocker options, when it has any:
   a parked gate whose latest entry named its branches offers one button per
   branch (option-actions) instead of only a textarea. The call sites read
   :report-format, :options, :questions AND :seq off the SAME report the reader
   is looking at, so the buttons and the card can never disagree about the
   question — and :seq is what lets the resolver notice that the question itself
   has since changed.

   `{:questions [...]}` is a triage report's questions (report/triage-questions). A
   report that asks one with directions is accepted with an answer per question, all
   sent by one Accept — so no direction is an action of its own: a direction chosen
   is page state until Accept carries it, and Defer decision accepts with every
   question left open. A report whose directions a gate cannot letter
   (report/answerable?) is offered the questionless set rather than a partial one.

   `{:awaiting <stage>}` is the stage the pipeline says a PERSON owes this
   workstream, or nil — `(:stage (:next position))` when that position's mode is
   :human. It is what offers a person's move on a workstream nobody is parked on:
   a blocker a mechanical round raised, a triage verdict, a phase gate, a landing —
   or :retry-start, a unit's session that failed to start, offered as Retry.

   `{:several? true}` says the gate's report is a blocker asking several questions: they are
   answered together by :answer-questions, and no :reply is offered beside it.

   `{:reply-to :conductor}` says a Reply answers a conductor's open escalation rather than resuming
   a parked agent; the reply descriptors then carry `:answers :conductor`, as the free-text Answer
   offered with nobody parked carries `:answers :ledger`."
  ([stage parked?] (gate-actions stage parked? nil nil))
  ([stage parked? origin] (gate-actions stage parked? origin nil))
  ([stage parked? _origin {:keys [report-format options questions awaiting
                                  gate-criterion reply-to several? landable?]
                           entry-seq :seq}]
   (let [;; The branches of the CURRENT blocker, or [] — offered whether or not a
         ;; session is parked, because answering no longer depends on one being
         ;; alive to hear it (choose-option! records the answer on the ledger and
         ;; resumes only if there is someone to resume). Reply and Done stay gated
         ;; on parked?: each one resumes an agent, and offering it with none is a
         ;; button that can only fail.
         answers (option-actions entry-seq options)
         ;; Whether the CURRENT triage report asks anything — gated on nothing but
         ;; the report, for the reason the accept below is: apply! writes the
         ;; verdict itself and resumes nobody, so a triage whose run died is
         ;; exactly the one that most needs answering.
         asking? (and (= :triage-report report-format)
                      (some (comp seq :directions) questions)
                      (every? (comp report/answerable? :directions) questions))
         ;; A person owes the blocker an answer, whether or not anyone is parked to hear it.
         ;; With nobody parked, :reply records the words as the blocker's answer (`answer-owed!`).
         ;; So the button is "Answer": no agent hears it now, and "Reply" would say one does.
         answering?     (= :answer-blocker awaiting)
         ;; :answers says which resolver the words reach, so what the card says the button does is
         ;; what it does: here the ledger alone, nobody resumed.
         answer-action  (cond-> {:id :reply :label "Answer" :kind :resume :style :default :answers :ledger}
                          entry-seq (assoc :seq entry-seq))
         ;; Reply reaches a parked agent, unless a conductor's escalation is owed the answer — then
         ;; resolve-gate! records it for the conductor's next pass and resumes nobody (`reply-to`).
         reply-action   (cond-> {:id :reply :label "Reply" :kind :resume :style :default}
                          (= :conductor reply-to) (assoc :answers :conductor))
         actions
         (cond
           ;; A gate is asserted with what a person observed, so its one action
           ;; carries free text; the criterion rides on it for the surface to show.
           (= :assert-gate awaiting)
           [(cond-> {:id :assert-gate :label "Assert gate" :kind :evidence :style :primary}
              gate-criterion (assoc :criterion gate-criterion))]

           ;; The third refusal in a row of a landing their Land granted: the person tries again —
           ;; their Land standing — or sends the work back. Land is never offered here.
           (= :answer-refusal awaiting)
           [(cond-> {:id :try-again :label "Try again" :kind :mutation :style :primary}
              entry-seq (assoc :seq entry-seq))
            {:id :send-back :label "Send back" :kind :mutation :style :danger}]

           ;; A session that failed to start is a failure only the person clears: Retry hands its
           ;; bring-up back to the core.
           (= :retry-start awaiting)
           [{:id :retry-start :label "Retry" :kind :mutation :style :primary}]

           ;; A blocker is answered whatever band its workstream sits in: its branches, then Reply
           ;; to a parked agent or, with nobody parked, the Answer the ledger records.
           (= :answer-blocker awaiting)
           (cond-> answers
             parked?       (conj reply-action)
             (not parked?) (conj answer-action))

           ;; A drain's moves are the person's acts on it, the ones the drains page makes.
           (= :approve-recipe awaiting)
           [(cond-> {:id :approve-recipe :label "Approve recipe" :kind :mutation :style :primary}
              entry-seq (assoc :seq entry-seq))]
           (= :approve-claim awaiting)
           [(cond-> {:id :approve-claim :label "Approve claim" :kind :mutation :style :primary}
              entry-seq (assoc :seq entry-seq))]
           (= :close-drain awaiting)
           [{:id :close-drain :label "Close drain" :kind :mutation :style :primary}]
           ;; A cleared slice lands by its drain (`drain-land!`), never by the gate's Land.
           (= :land-slice awaiting)
           [{:id :land-slice :label "Land slice" :kind :mutation :style :primary}]

           ;; Landing is a person's gesture, given as one button: it grants the landing, and the
           ;; seat lands by the procedure its project declares. Offered only where a grant has
           ;; someone to act on it (`landable?`: activated, its review passed); a drain's slice lands
           ;; by its drain, and a workstream not activated by its own session.
           (= :land awaiting)
           (cond-> (if landable?
                     [(cond-> {:id :land :label "Land" :kind :mutation :style :primary}
                        entry-seq (assoc :seq entry-seq))]
                     [])
             parked? (conj reply-action))

           :else
           (case stage
           :incoming    [{:id :promote :label "Promote" :kind :mutation :style :primary}
                         {:id :drop    :label "Dismiss" :kind :mutation :style :danger}]
           :triage      (let [dismiss {:id :dismiss :label "Dismiss" :kind :mutation :style :danger}
                              ;; The forward action: accept the verdict. It executes the routed
                              ;; report to Notion nido-side (Ball Holder + App Domain, deep
                              ;; properties/callout — apply-routed!, no conversation), falling back
                              ;; to nido-only ticket:complete for legacy/Slack reports, and appends
                              ;; the acceptance to the ledger.
                              ;;
                              ;; A report that asks is accepted with its answers: Accept sends the
                              ;; choice made on each question (`:answers :questions`), and Defer
                              ;; decision accepts with every question left open — the routing
                              ;; lands and the fixes are left to whoever builds it. One that asks
                              ;; nothing has nothing to defer, so it is one Apply.
                              accept  (cond-> {:id :apply :kind :mutation
                                               :label (if asking? "Accept" "Apply")
                                               :style :primary}
                                        entry-seq (assoc :seq entry-seq)
                                        asking?   (assoc :answers :questions)
                                        ;; apply! files a Slack proposal as a new ticket
                                        ;; rather than writing a triage to its own.
                                        (#{:proposed-ticket :proposed-tickets} report-format)
                                        (assoc :answers :proposal))
                              defer   (cond-> {:id :defer :label "Defer decision"
                                               :kind :mutation :style :default}
                                        entry-seq (assoc :seq entry-seq))]
                          ;; Reply (free-text overrides/redo) resumes the agent; Dismiss takes it
                          ;; off the radar nido-side, writing nothing to Notion.
                          ;;
                          ;; The accept is NOT gated on parked?, and neither is the defer.
                          ;; apply! writes the verdict itself and resumes nobody, so tying them
                          ;; to a live session ordered two things nothing orders — and left the
                          ;; ticket unappliable in exactly the case it was stuck in already, a
                          ;; triage whose run failed or was budget-killed after writing its
                          ;; report. Reply is gated, because it is the one that reaches for an
                          ;; agent.
                          (cond-> answers
                            true    (conj accept)
                            asking? (conj defer)
                            true    (conj dismiss)
                            parked? (conj reply-action)))
           ;; The nido-side veto, reversible: Restore clears the ticket status so the row
           ;; rejoins the triage queue and the auto-triage gate can pick it up again.
           :dismissed   [{:id :restore :label "Restore" :kind :mutation :style :default}]
           :ready       [{:id :promote :label "Promote" :kind :mutation :style :primary}
                         {:id :drop    :label "Drop"    :kind :mutation :style :danger}]
           :in-progress (cond
                          ;; A blocker that named its branches is the same shape of
                          ;; gate: one question, answerable. Each option is a button;
                          ;; Reply stays for the answer that is none of them ("B, but
                          ;; keep the i18n key") — and only while someone is parked to
                          ;; hear it. Done is absent for the reason it is absent above:
                          ;; settling the workstream is not an answer to the question,
                          ;; and beside A/B it reads as one.
                          (seq answers)
                          (cond-> answers
                            parked?          (conj reply-action)
                            (and (not parked?) answering?) (conj answer-action))

                          ;; Halted on a blocker with nobody parked. A free-text answer is
                          ;; still owed, and the :reply resolver records it against the
                          ;; blocker. With neither, nothing here can be answered.
                          (and (not parked?) answering?) [answer-action]

                          (not parked?) []

                          ;; Done is left out while a blocker is owed an answer, for the reason
                          ;; it is left out beside the branches above: settling the workstream is
                          ;; no answer to the question it is halted on.
                          :else
                          (cond-> [reply-action]
                            (not answering?)
                            (conj {:id :done :label "Done" :kind :mutation :style :primary})))
           ;; Blocked in the merge lane: any named branches first (a drive-home
           ;; halt is where they most often appear), then Reply to resume the agent
           ;; with a note and Drop to take it off the queue (back to :in-progress).
           ;; The usual path is to fix in the worktree and `nido ship` again. The
           ;; branches stand without a parked session; Reply and Drop do not.
           :shipping    (cond
                          (seq answers) (cond-> answers
                                          parked?
                                          (into [reply-action
                                                 {:id :drop  :label "Drop"  :kind :mutation :style :danger}]))
                          parked?       [reply-action
                                         {:id :drop  :label "Drop"  :kind :mutation :style :danger}]
                          :else         [])
           []))
         ;; A blocker asking several questions is answered on its card, one answer per question,
         ;; and sent together: no whole-blocker Reply or Answer beside it, which would record words
         ;; no question could be told it answered.
         actions
         (if several?
           (conj (filterv #(not= :reply (:id %)) actions)
                 ;; :notes? — the resolver records a comment per question (`questions-answer`), so
                 ;; the card offers every question a field for the person's own words beside its
                 ;; options: each is answered by a choice, by words, both, or left open.
                 (cond-> {:id :answer-questions :label "Send answers" :kind :mutation :style :primary
                          :notes? true}
                   entry-seq (assoc :seq entry-seq)))
           actions)]
     actions)))

(defn ^{:malli/schema [:=> [:cat :Workstream] :keyword]}
  classify-origin
  "Origin of a workstream from its RAW record: :notion :github :slack :scratch.
   Delegates to the battle-tested source classifier (ref-less-but-autonomous
   workstreams are NOT scratch — scratch is keyed on the :scratch stage marker)."
  [ws]
  (wsv/ws-source ws))

(defn- to-spine
  "Project one wsv row onto the single spine: its :source is the spine's :origin.

   The one function BOTH row paths pass through — list-workstreams (the board list) and
   work/workstream (the detail pane). Where a workstream's row sits is status's answer and is
   added by `with-status`."
  [row]
  (-> row
      (assoc :origin (:source row))
      (dissoc :source)))

(def ^:private unrendered-bands
  "Stages with no band on the board (`board-bands`), whose rows carry no phase progress.
   :done is dropped by grouped-by-stage outright; :dismissed is grouped there and never
   banded; :drained is every drain and slice, whose own page is /drains."
  #{:done :dismissed :drained})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  release-candidate?
  "Whether `position` is a release candidate: its implementation review converged and it is
   landable as it stands. Land is offered on it, and the move is the person's: on an activated
   workstream it needs them as a :landing — carded on Needs you with Land, never as a question."
  [position]
  (= :release-candidate (:at position)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :keyword]]}
  awaiting-human
  "The stage a PERSON owes this position, or nil when the next move is nido's.

   One reading of `:next`, named because three surfaces need exactly it: the
   spine marks the workstream as wanting you, the gate offers the decision, and
   the pane draws the same button beside the report. Spelling it three times is
   how they come to disagree about which workstreams are waiting.

   A workstream stops at a :human stage whether or not an agent is asleep inside
   it — the rounds that hand work back to a person run as tasks and park nobody —
   so this, and not a session phase, is what says a person is holding things up."
  [position]
  (let [{:keys [stage mode]} (:next position)]
    (when (= :human mode) stage)))

(def ^:private ^:dynamic *rows-memo*
  "Atom memoizing `list-workstreams` by project for the extent of one
   `with-shared-rows` call, or nil when nothing is sharing.

   Scoped, never global. The rows are a projection of the ledger on disk, so a
   memo outliving the render it serves is a board that shows a decision taken in
   another tab only once something invalidates it — and nothing here invalidates.
   Nil by default, so every caller outside a render reads the disk as it always
   has."
  nil)

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  with-shared-rows
  "Call `f` with one `list-workstreams` memo shared across it, so a render asking
   two questions of the same project reads that project's workstreams once.

   The board asks exactly two — `all-grouped` for the bands, `all-gates` for the
   queue — and they are two folds of the same rows. Reading per question costs a
   full ledger pass per project per question, which is the bulk of a render, paid
   twice over for one screen. Both must be inside the SAME call for the second to
   hit the first's rows; wrapping them separately shares nothing."
  [f]
  (binding [*rows-memo* (atom {})] (f)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  with-request-read
  "Call `f` — one render — with one request read open across it: every history derivation inside
   it (`session-recovery`, and what it reads) answers from one read of each project's runs, so a
   page cannot show two moments of them. Nothing it reads outlives the call. For a read-only render: a run appended
   inside it is not seen by a later read inside it."
  [f]
  (records/with-request-read f))

(defn ^{:malli/schema [:=> [:cat fn?] [:tuple :any :map]]}
  traced-render
  "[(f) reads]: a render and everything it read of the core (`replica/traced`), so a surface can
   tell which commits can change it (`touches?`)."
  [f]
  (replica/traced f))

(defn ^{:malli/schema [:=> [:cat :any [:maybe ifn?]] :any]}
  on-commit!
  "Call `(f k)` with the stream key of every commit as the feed delivers it, and `(f nil)` after a
   catch-up (`replica/on-commit!`). nil `f` removes what `id` named."
  [id f]
  (replica/on-commit! id f))

(defn ^{:malli/schema [:=> [:cat :map [:set :any]] :boolean]}
  touches?
  "Whether what `ks` names — committed stream keys, or `[:outside kind]` — can change a render that
   read `reads` (`replica/touches?`)."
  [reads ks]
  (replica/touches? reads ks))

(declare live-session-names replyable? held-project held-value winding-down* gates*)

(defn- band-of
  "The board band of an OPEN workstream, read off its ledger: :drained for a drain or a slice,
   whatever it holds — /drains shows them, never the overview; in progress while status places it
   at an unanswered blocker; for a ledger the pipeline cannot read, the
   stage chosen for it else in progress; settled when status's position says a person
   settled it in Notion; a person's or nido's recorded stage choice, while no record of the work
   is newer than it — the intake pen among them, which queueing a report records; a one-off's own band;
   else where its position says the work is."
  [project ws-id origin position]
  (let [chosen   (standing/chosen-stage project ws-id (cws/read-ws project ws-id))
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

(defn- core-of
  "Workstream `ws-id`'s coordination in the core (`wcore/held-ws`), or nil when the core holds
   none. Inside a pass over its project (`cws/over-project`) it answers from the pass's one read."
  [project ws-id]
  (wcore/held-ws project ws-id))

;; What a row says about its coordination — its band, who owes it, whether anything runs, whether
;; it needs the person — is one reading: `act/of` over the row's observation, built here because
;; this is the band that reaches every source it takes (records and the core).

(def ^:private landing-positions
  "The positions a Land the core already holds lands from: a release candidate, or a change
   landable but for a review that passed (:published), as a fix made while landing leaves it. The
   grant stands there and the landing goes on. Where Land is offered is `person-lands?`'s."
  #{:release-candidate :published})

(def ^:private slice-landing-positions
  "The positions where a drain slice is the person's to land: its review under its recipe version
   passed, cleared by its drain's coordinator or not. Its Land is the drain's (`drain-land!`, an
   override while uncleared), never `core-resolve!`'s grant, which would skip the checks every slice
   landing passes."
  #{:slice-reviewed :slice-cleared})

(defn- person-lands?
  "Whether the person's Land lands `position`, so it is offered: a release candidate, whose
   implementation review passed; a slice its drain lands (`slice-landing-positions`); or a refused
   landing no Land of theirs is held for and whose review passed — which `with-status` places with
   :land next. A :published change is not: its review did not pass, and it owes that first. While
   the core holds their Land a refused landing is nido's to clear, and Land is not offered."
  [position]
  (or (= :release-candidate (:at position))
      (contains? slice-landing-positions (:at position))
      (and (= :landing-refused (:at position)) (= :land (get-in position [:next :stage])))))

(def ^:private intake-bands
  "The bands whose rows wait on the person's Promote or Apply, which the board offers them."
  #{:incoming :triage :ready})

(def ^:private drain-pass-positions
  "The positions record-drain places as nido's move on an autonomous drain: a cleared slice whose
   landing nido's drain pass grants or renews, and an exhausted drain it closes. That pass, not
   the core, makes the move, so the idle core owes it nothing."
  #{:slice-autonomous :drain-closing})

(defn- waits-on
  "The deliberate wait workstream `ws-id`, open in band `band` at position `at`, rests on, or nil:
   :landing-under-way for a slice whose landing is under way (record-drain's :slice-landing),
   which its merge or its landing's failure moves, and for a change the landing queue moves on by
   itself, as the core holds it in `cw` (`landing/moves-on?`); :drain-pass for a position nido's
   drain pass moves (`drain-pass-positions`); :person-act for a row on an intake band; :open-slice for a
   drain while a slice of it is open — that slice's own row says whether it is stalled. A slice
   is closed as its row reads it: by its ledger's closure, or by the core's, which Done and Drop
   record without one."
  [project ws-id band at cw]
  (cond
    (or (= :slice-landing at)
        (landing/moves-on? (:state cw))) :landing-under-way
    (drain-pass-positions at)      :drain-pass
    (contains? intake-bands band) :person-act
    (= :drained band)
    (let [w (cws/read-ws project ws-id)]
      (when (and w (rdrain/drain? w)
                 (some (fn [{sid :ws-id}]
                         (let [c (some->> sid (cws/read-ws project) cws/closure)]
                           (and (or (nil? c) (= :between-phases (:outcome c)))
                                (not (get-in (some->> sid (core-of project)) [:state :closed?])))))
                       (rdrain/slices w)))
        :open-slice))))

(defn- observation
  "Workstream `ws-id`'s `act/Observation`: the record facts `facts` (`pipeline/status`, or nil for
   a settled row nobody reads it for), whether it is settled, its band, and the core's state of it
   in held entry `cw` (nil when the core holds none) — its activity, whether it holds an open unit
   nobody holds, and the claim its turn holds while that turn is :working."
  [project ws-id cw closed? band facts]
  (let [core    (wcore/activity cw)
        ;; An open watch is the deliberate wait it rests on, named by the why of the one that
        ;; lapses soonest: it wakes the conductor when it fires or lapses, so it is no stall. A
        ;; landing under way — a slice's, or a change the landing queue moves on, or the drain
        ;; pass that moves a slice — outranks it: that is the move the row is waiting on.
        own     (when-not closed? (waits-on project ws-id band (get-in facts [:position :at]) cw))
        watched (when-not (or closed? (#{:landing-under-way :drain-pass} own))
                  (first (sort-by (juxt :lapses-at :id) (vals (get-in cw [:state :watches])))))]
    {:closed?    (boolean closed?)
     :band       band
     :owed-by    (:owed-by facts)
     ;; A refused landing owes its moves whether or not the recipe runs: the ledger alone places
     ;; it, under a Land the person may have pressed after taking the recipe off.
     :activated? (boolean (or (:activated? facts) (= :landing-refused (get-in facts [:position :at]))))
     :at         (get-in facts [:position :at])
     ;; A Land the person makes. A Land the core already holds as a grant (placed :land-granted) is
     ;; no landing: it is the landing queue's move where the project pushes main, else the seat's.
     ;; Read off `person-lands?`, never the move's mode: a cleared slice's :land is its drain's
     ;; to make.
     :landing?   (person-lands? (:position facts))
     :failure    (wcore/failure cw)
     :paused?    (boolean (or (:paused facts) (wcore/held-units? cw)))
     :held?    (some? cw)
     :core     core
     :movable? (boolean (some #(and (= :open (:status %)) (not (:held? %)))
                              (vals (get-in cw [:state :units]))))
     :waits-on (if watched :watch own)
     :watching (:why watched)
     :claim    (when (and (not closed?) (= :working (:kind core))) (act/observe project ws-id))}))

(defn- coordination
  "The row fields `act/of`'s answer `a` sets: :status as the marks read it, :needs-you, :failed,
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
  "Whether the workstream record `w` is an Establish workstream whose proposal awaits the person
   (record-establish's `establish-position` :establish-proposed) — theirs to decide, whatever
   closed it: its own landing closes it before the person decides."
  [w]
  (= :establish-proposed (restablish/establish-position w)))

(defn- heard
  "The core's entry `cw` for workstream record `w` as its person is to hear it: `cw` itself, but
   on a workstream its ledger closed for good with an Establish proposal awaiting them
   (`proposed?`), while the core still asks, or does nothing over a unit whose session failed to
   start, the entry with that settled — closed, asking nothing and no failed start on it. Nobody
   is shown a question on a workstream closed for good, whose core close withdraws it
   (`carry-closes!`), nor asked to retry a session for work that is over, so what needs the person
   on it is the proposal. A person's hold on its units stands."
  [w cw]
  (let [closed (cws/closure w)
        state  (:state cw)]
    (if (and state closed (not= :between-phases (:outcome closed)) (proposed? w)
             (or (domain/asks-the-person? state)
                 ;; While the core is at work the failed start is not the person's, and what runs shows.
                 (and (nil? (wcore/activity cw)) (wcore/failure cw))))
      (wcore/of-state
       (-> state
           (assoc :closed? true :conductor-stopped? false :operator-asks {})
           (update :units update-vals
                   #(cond-> % (= :failed (get-in % [:session :status])) (dissoc :session)))))
      cw)))

(defn- finished?
  "Whether the workstream record `w` is finished for the board: its records close it other than
   between phases (`closure`), or its row reads :done (`stage`) — and no run of it is stuck
   (`stuck?`, the core's `nido.core.domain/activity` :stuck), and no Establish proposal of it
   awaits the person (`proposed?`). A stuck run's process will not exit, whatever closed the
   workstream, and only its recorded exit finishes it. The one reading the band, winding-down and
   the listing take, so none of them can place a stuck or undecided row where the others do not."
  [w closure stage stuck?]
  (boolean (and (not stuck?)
                (or (and closure (not= :between-phases (:outcome closure)))
                    (= :done stage))
                (not (proposed? w)))))

(defn- row-settled?
  "Whether nothing is underway on the workstream record `w`, whose ledger's `closure` is `closure`
   and whose core entry is `cw`: its ledger closed it, or the core did — but never one between
   phases, whose plan goes on, nor an Establish workstream whose proposal awaits the person
   (`proposed?`). The :closed? of the observation a board row and the drains pages both read, so
   neither says something runs where the other says nothing does."
  [w closure cw]
  (boolean (and (or closure (get-in cw [:state :closed?]))
                (not= :between-phases (:outcome closure))
                (not (proposed? w)))))

;; The names of the clutch's registered projects, a sorted set: whose landings share the queue, and
;; whose recovery journals and runs say what is held.
(replica/outside! ::registered-projects
  (fn [] (into (sorted-set) (map name) (keys (project/list-projects)))))

(defn- landing-order
  "Every change in the landing queue, of every project, in the order `landing/queue` stands them: the
   clutch has one queue, so a change of another project may stand before one of `project`'s. nil when
   the core does not answer. Read through the copy, and the registry as an outside input
   (`::registered-projects`), so a row computed from it is traced to every project's streams and to
   which projects are registered, and computed again when another change's landing moves it up or a
   project registered with a change queued stands before it."
  [project]
  (try
    (landing/queue (into {} (mapcat (fn [p] (filter (comp :queued-landing val) (:states (replica/project p [])))))
                         (conj (replica/observed [::registered-projects]) (name project))))
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- in-queue
  "Queued change `q` of workstream `ws-id`, given its 1-based :position in the landing queue and how
   many the queue holds (:of) — neither while the core cannot say (`landing-order`)."
  [project ws-id q]
  (let [order (landing-order project)
        k     (wcore/ws-key project ws-id)
        n     (some (fn [[i x]] (when (= k (:ws x)) (inc i))) (map-indexed vector order))]
    (cond-> q n (assoc :position n :of (count order)))))

(defn- with-status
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

   An Establish workstream whose proposal awaits the person (record-establish's
   `establish-position` :establish-proposed) is :in-progress and the person's move whatever closed
   it — its own landing closes it before the person decides.

   A row whose change is in the landing queue carries it (`in-queue`), settled or not: a work
   record may be closed by hand while its change is still queued.

   A row the ledger settled takes its band from its closure and reads no status — ~1000
   workstreams sit on a board and nearly all are settled and drawn nowhere, so skipping it is
   what keeps a refresh to the rows a person can see. It is still SHOWN, with status's position,
   when it is dismissed or a pane is open on it (`whole?`)."
  ([project row] (with-status project row false))
  ([project row whole?] (with-status project row whole? nil))
  ([project row whole? held]
   (let [ws-id   (:ws-id row)
         w       (cws/read-ws project ws-id)
         closed  (cws/closure w)
         outcome (:outcome closed)
         spine   (to-spine row)
         ;; `held`, the core's entry as a caller already read it, else the one held here.
         cw      (heard w (or held (core-of project ws-id)))
         queued  (get-in cw [:state :queued-landing])
         obs     #(act/of (observation project ws-id cw %1 %2 %3))
         between? (= :between-phases outcome)
         stuck?  (let [a (wcore/activity cw)] (boolean (or (= :stuck (:kind a)) (:stuck a))))
         ;; An Establish workstream its own landing closed while its proposal awaits the person
         ;; is theirs to decide, not finished: status places it at :establish-proposed, and the
         ;; board shows it there, in progress and owed by the person.
         proposed? (proposed? w)]
     (if (finished? w closed nil stuck?)
       (let [stage  (if (= :dismissed outcome) :dismissed :done)
             shown? (or whole? (= :dismissed outcome))
             st     (when shown? (pipeline/status project ws-id))]
         (cond-> (merge (assoc spine :stage stage :dismissed? (= :dismissed outcome))
                        (coordination (obs true stage st)))
           (not st) (dissoc :status)
           st       (assoc :position (:position st))
           queued   (assoc :queued-landing (in-queue project ws-id queued))))
       (let [st       (pipeline/status project ws-id)
             pos      (:position st)
             core-at  (when (= :intake (:at pos)) (wcore/position cw))
             core-closed? (get-in cw [:state :closed?])
             ;; The person's Land is a grant the core holds until a merge spends it, never a
             ;; ledger record: until then the candidate is landing, the seat's move on nido's
             ;; instruction. Never a slice's: record-drain's `slice-position` places a slice
             ;; whose grant is held — :slice-landing while its landing is under way, its owner's
             ;; position once it failed — so grant presence alone must not re-place it.
             granted? (contains? (get-in cw [:state :grants]) :merge)
             landing? (and granted? (landing-positions (:at pos)))
             band     (cond
                        stuck?                                 :in-progress
                        proposed?                              :in-progress
                        between?                               :awaiting-gate
                        core-closed?                           :done
                        :else (let [b (band-of project ws-id (:origin spine) pos)]
                                (if (and core-at (#{:triage :ready} b)) :in-progress b)))
             ;; The one position the row is placed at: the observation's owed-by and landing
             ;; are read off it, never off the unplaced status.
             placed   (cond-> (or core-at pos)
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
                        (coordination (obs (or (= :done band) (row-settled? w closed cw))
                                           band facts)))
           (not (contains? unrendered-bands band))
           (assoc :phase (wsv/phase-progress project ws-id))

           queued (assoc :queued-landing (in-queue project ws-id queued))))))))

(defn- par-mapv
  "`(mapv f xs)`, folded in chunks across the processors. Each row's status is its own ledger's
   fold, independent of every other's, and a project holds thousands; the chunks run in futures,
   which convey the enclosing pass (`cws/over-project`)."
  [f xs]
  (let [xs (vec xs)
        n  (max 1 (quot (count xs) (* 2 (.availableProcessors (Runtime/getRuntime)))))]
    (if (<= (count xs) n)
      (mapv f xs)
      (into [] (mapcat deref) (mapv #(future (mapv f %)) (partition-all n xs))))))

(defn- read-rows
  "`list-workstreams` without the memo — one full read of a project's workstreams, in one request
   to the core, which every fold of the read answers from."
  [project]
  (cws/over-project project
                    (fn [_] (par-mapv #(with-status project %)
                                      (wsv/workstream-rows project)))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :map]]}
  list-workstreams
  "All of a project's workstreams as enriched rows on the single spine.

   Each rendered row carries :position — where the pipeline says it is and what
   would happen next. The board used to show only which BAND a workstream was in,
   so everything between authoring an intent and opening a draft PR looked
   identical: forty rows reading :in-progress, saying nothing about which of them
   was waiting on a baseline and which on a human."
  [project]
  (if-let [memo *rows-memo*]
    (or (some-> (held-project project) :rows)
        (get @memo project)
        (let [rows (read-rows project)]
          (swap! memo assoc project rows)
          rows))
    (or (some-> (held-project project) :rows)
        (read-rows project))))

(def ^:private board-stages
  "The stages `wsv/grouped-by-stage` groups rows under. Not every one is a band of the board:
   which are is `board-bands`'s to say."
  [:incoming :awaiting-gate :in-progress :shipping :triage :dismissed])

(declare held-winding-down)

(defn- held-grouped
  "`grouped` from `project`'s held rows `p`: the rows of the stages grouped-by-stage groups, and the
   winding-down band."
  [project p]
  (assoc (wsv/grouped-by-stage (into [] (mapcat #(get (:by-stage p) %)) board-stages))
         :winding-down (held-winding-down p)))

(defn- held-winding-down
  "The winding-down band from `p`'s held rows: each finished workstream one of the held
   live sessions (`live-session-names`) belongs to, found by that session's name, so no other finished row is visited."
  [p]
  (let [live (:live p)
        ids  (distinct (keep #(get (:finished-by-session p) %) live))]
    (->> ids
         (keep (fn [id]
                 (let [w (:wind (get (:entries p) id))]
                   (when-let [s (seq (filter live (:workers w)))]
                     (-> (dissoc w :workers) (assoc :sessions (vec s) :needs-you false))))))
         (sort-by :ws-id)
         vec)))

(defn ^{:malli/schema [:=> [:cat :project/id :any [:? :any]] [:vector :map]]}
  winding-down
  "Workstreams of `project` that are FINISHED and still holding ≥1 live session —
   resources you're paying for on work that is over. Never gates (:needs-you
   false); rendered as the Active tab's trailing band with one action:
   bring-down!. Empty when live-names is empty/nil.

   Finished has two carriers, and both are needed. A standing close on the ledger is
   nido's own settlement. `rows` (from list-workstreams) supplies the other: a row in
   :done, which is where a workstream lands the moment a person settles its ticket in
   Notion — Review included — without nido closing it. Keying this band on the close
   alone would drop such a row off the board while its session still held ports. That
   is precisely the silent loss board-bands' reachability guarantee exists to prevent.
   Omit `rows` (or pass nil) for closes alone.

   A row in :done with no close has no outcome to name, so it reports :done — the
   stage the board put it in."
  ([project live-names] (winding-down project live-names nil))
  ([project live-names rows]
   (if-let [p (held-project project)]
     (held-winding-down p)
     (winding-down* project live-names rows))))

(defn- winding-down*
  "`winding-down` read off the records: every finished workstream's sessions."
  [project live-names rows]
  (let [live     (set live-names)
        row-of   (into {} (map (juxt :ws-id identity)) rows)]
    (if (empty? live)
      []
      (->> (cws/project-records project)
           (keep (fn [w]
                   (let [closed (cws/closure w)]
                     ;; Between phases is closed and not finished: it has its own band,
                     ;; and a row is on exactly one.
                     (when (let [row (row-of (:id w))]
                             (finished? w closed (:stage row) (get-in row [:status :stuck])))
                       (let [sessions (cws/sessions project (:id w))
                             live-s   (filterv #(contains? live (:name %)) sessions)]
                         (when (seq live-s)
                           {:ws-id     (:id w)
                            :project   (name project)
                            :stage     :winding-down
                            :origin    (classify-origin w)
                            :label     (wsv/label w sessions)
                            :outcome   (or (:outcome closed) :done)
                            :sessions  (mapv :name live-s)
                            :needs-you false}))))))
           vec))))

(defn ^{:malli/schema [:=> [:cat :project/id [:? :any]] :map]}
  grouped
  "Workstreams grouped along the single spine for the board:
   {:triage {:in-flight [..] :queued [..]} :ready [..] :in-progress [..]}.
   Scratch one-offs fold into :in-progress (done via list-workstreams' remap);
   :done is omitted. The board renders these groups directly."
  ([project] (if-let [p (held-project project)]
                (held-grouped project p)
                (grouped project (live-session-names project))))
  ([project live-names]
   (if-let [p (held-project project)]
     (held-grouped project p)
     (let [rows (list-workstreams project)]
       (assoc (wsv/grouped-by-stage rows)
              ;; rows, not just the records: a Notion-driven row can be finished
              ;; without nido ever writing :closed (see winding-down).
              :winding-down (winding-down project live-names rows))))))

(defn ^{:malli/schema [:=> [:cat :project/id] :any]}
  board-stamp
  "A value that changes whenever what `grouped` answers for `project` may have changed, cheap
   enough to take on every board tick — so a board can skip a rebuild while it is equal: the held
   rows' version (`hold!`), which moves only when a refresh changed a row — a queued change's place
   in the queue included, which its row is computed again for when another change moves it. A
   caller wanting the rows current makes the refresh first (`refresh-list!`). A process that holds
   no rows gets a value equal to no other, and so rebuilds every time."
  [project]
  (if-let [p (held-project project)]
    [:held (:version p)]
    [:unheld (Object.)]))

(defn- session-facet
  "One of the workstream's sessions (`cws/sessions`) as the pane lists it: the core's turns drive
   every one, so each is autonomous, and it reads :up while the core has it ready, :down
   otherwise. No session waits on a reply — an ask is the core's — and none carries brakes."
  [s]
  {:name           (:name s)
   :autonomy-level :autonomous
   :parked?        false
   :status         (if (= :ready (:status s)) :up :down)
   :brakes         nil
   :error          nil})

(defn- ledger-summary
  "Light ledger facet for the detail view: its key (BR-#### / slack id), where its triage stands
   (`tickets/status-of` the workstream carrying it), and report count (from that workstream's
   ledger). nil when `k` is nil (the workstream carries no ledger ref)."
  [project k]
  (when k
    (let [w (cws/find-by-ref-id project k)]
      {:key          k
       :status       (tickets/status-of project w)
       :report-count (count (:entries w))})))

;; What a ledger entry renders as, read the same way by every reader below.

(defn- first-heading
  "The text of the first markdown heading in `md` (e.g. '# Verdict' -> \"Verdict\"),
   or nil."
  [md]
  (some->> md
           str/split-lines
           (some #(second (re-matches #"#+\s+(.*)" %)))))

(defn- entry->report
  "Render the entry `entry` (an index row) of the workstream record `ledger` as a
   `:format`-tagged gate report. An entry written as EDN is a typed event — read + validated against the schema for its `:kind`
   (report/parse-event — the read contract, which accepts any shape that was
   writable when the entry was written), :seq/:at stamped from the entry (the same
   stamp cws/latest-entry applies); any other entry is markdown
   (:format :markdown). A typed EDN entry that fails to read/validate degrades to a
   :markdown payload of its raw text rather than blanking the pane.

   :seq is load-bearing, not decoration: it is the ledger position a rendered
   gate binds its buttons to, so a click can be checked against the report that
   drew it (option-actions -> choose-option!)."
  [ledger entry]
  (let [text (when ledger (cws/entry-text ledger (:seq entry)))
        edn? (= "edn" (:ext entry))]
    (or (when edn?
          (try (-> (report/parse-event (:kind entry) (edn/read-string text))
                   (assoc :seq (:seq entry) :at (:at entry)))
               (catch Throwable _ nil)))
        (let [md text]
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

(defn- active-ledger
  "The workstream's own ledger — the single event store. {:ledger <the record|nil>
   :entries <vector>}, oldest-first; `entry->report` reads an entry's content through :ledger."
  [project ws-id]
  (if-let [w (cws/read-ws project ws-id)]
    {:ledger w :entries (vec (:entries w))}
    {:ledger nil :entries []}))

(defn ^{:malli/schema [:=> [:cat [:? [:maybe :map]]] :map]}
  session-recovery
  "Session recovery as the Operations page shows it: counts, one row per live or
   recently settled cause, and the activity feed — see view.recoveries/overview.

   The door, not the derivation. It gathers what recovery keeps — each recovery of
   every project that declares a :session-failure trigger, with what it recorded, and the
   pacing that trigger declares, so the waiting times shown are the ones the source
   fires on. Read on every call.

   Failure records are read only where the page needs them: undischarged ones,
   the newest few a shown recovery names, and ones on the feed page being asked
   for. Every
   other failure is known by its id alone. Kept failures are never pruned and
   each carries its log tails, so reading all of them on a five-second poll
   would cost more with every failure nido has ever recovered.

   `opts`: :now (an Instant, default the present) and :feed-from (the feed
   position to page from, nil for the newest)."
  ([] (session-recovery nil))
  ([{:keys [now feed-from]}]
   (let [recs (start-failures/recoveries)]
     (let [now   (or now (java.time.Instant/now))
           ;; the core's index of what was kept, so the page is told when one is; each record
           ;; itself is read from where it was kept, which never changes once written
           index (mapv (fn [{:keys [id]}] {:id id :ms (failure/id-ms id)}) (start-failures/kept-index))
           gone  (start-failures/discharged-ids recs)
           need  (-> #{}
                     (into (comp (map :id) (remove gone)) index)
                     (into (recoveries-view/page-failure-ids index feed-from))
                     (into (comp (filter #(recoveries-view/shown? % now))
                                 (mapcat #(recoveries-view/row-sample (:named %))))
                           recs))]
       (recoveries-view/overview
      {:failures      (vec (keep #(some-> (failure/failure %) (as-> f (assoc f :cause (failure/cause f))))
                                 (sort need)))
       :failure-index index
       :recoveries recs
       :now        now
       :feed-from  feed-from
       ;; The clutch's recovery source runs with the source's own pacing: the built-in recovery
       ;; trigger declares none of its own.
       :pacing     (start-failures/pacing nil)})))))

;; ---------------------------------------------------------------------------
;; Review-queue grooming

(def ^:private review-queue-log-size
  "How many groomings the log shows: two weeks of nightly runs."
  14)

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  review-queues
  "The latest review-queue grooming of every project whose triggers declare the
   plan trigger, as view.review-queue/overview shows one, with `:log` — its newest
   groomings, newest first, as view.review-queue/log-entry shows each. A project
   that declares it and was never groomed is there too, at `:stage :none` with an
   empty log, so the surface can offer to run it. Read on every call."
  []
  (vec (for [[pname _] (project/list-projects)
             :let  [pk (keyword pname)]
             :when (some #(= review-queue/plan-trigger (:name %))
                         (triggers/load-for-project pk))
             :let  [applies (review-queue/apply-runs-by-plan pk)
                    grooming (fn [run]
                               (let [id (:id run)]
                                 {:project   pk
                                  :plan-run  run
                                  :plan      (some-> id review-queue/read-plan)
                                  :decisions (if id (review-queue/read-decisions id) {:decisions {}})
                                  :results   (if id (review-queue/read-results id) {})
                                  :apply-run (get applies id)}))
                    runs (take review-queue-log-size (review-queue/plan-runs pk))]]
         (assoc (review-queue-view/overview (grooming (first runs)))
                :log (mapv (comp review-queue-view/log-entry grooming) runs)))))

(defn ^{:malli/schema [:=> [:cat :RunId :int :keyword] :map]}
  decide-review-item!
  "Approve or skip item `n` of plan run `run-id`. A verdict other than :approved
   or :skipped records nothing — there is no safe default for a choice nobody
   made. See record.review-queue/decide! for the refusals."
  [run-id n verdict]
  (if (#{:approved :skipped} verdict)
    (review-queue/decide! run-id n verdict)
    {:decision :no-verdict}))

(defn ^{:malli/schema [:=> [:cat :RunId [:=> [:cat :keyword :map :string] :any]] :map]}
  begin-review-apply!
  "Freeze plan run `run-id`'s decisions and queue its apply by calling `fire` with the apply
   trigger, its payload and a key naming the plan — the caller's control/fire!, since an
   envelope is something done to the daemon, which is the control facade's vocabulary rather
   than this one's. The key is what makes the apply queued once per plan: a retry after any
   stop finds it taken. Refusals are record.review-queue/apply!'s."
  [run-id fire]
  (review-queue/apply! run-id #(fire review-queue/apply-trigger
                                     (review-queue/apply-payload run-id)
                                     (review-queue/apply-key run-id))))

(defn- review-detail
  "The review loop's own report — target, rounds, per-round phases and their findings — for a
   `:review-report` event, read from the :report-final record its loop stream in the core ends
   with. The ledger event carries the verdict and the counts and NAMES the loop (report/
   ReviewReport, deliberately: the rounds are too big to embed), so a surface that wants the
   rounds hydrates them at read time. nil when the entry names no loop, its stream holds no
   sealed report, or the core cannot answer — the reader then shows the counts alone."
  [project report]
  (when-let [run-id (records/entry-loop-id report)]
    (try (records/sealed-report project run-id)
         (catch Throwable _ nil))))

(defn- hydrate
  "Attach the read-time detail a typed event points at but does not embed. Only
   `:review-report` has any today; every other format passes through untouched.
   Applied where ONE report is rendered (report-at / latest-report), never in
   index-row — an index needs titles, not every round of every review."
  [project report]
  (if (= :review-report (:format report))
    (assoc report :detail (review-detail project report))
    report))

(defn- first-line
  "First non-blank line of `s`, trimmed, or nil."
  [s]
  (some->> (some-> s str/split-lines)
           (map str/trim)
           (some not-empty)))

(defn- index-row
  "Lightweight index entry for the pane list: {:seq :kind :at :title :supersedes}.
   Title is the typed report's :title / markdown's first heading / first line / the
   kind name — never blank. :supersedes is the seq this entry AMENDS (nil for the
   ordinary entry); the report is already hydrated here, so reading it costs
   nothing."
  [ledger entry]
  (let [r (entry->report ledger entry)]
    {:seq        (:seq entry)
     :kind       (:kind entry)
     :at         (:at entry)
     :supersedes (:seq (:supersedes r))
     :title      (or (report/report-title r)
                     (not-empty (:title r))
                     (first-line (:markdown r))
                     (name (:kind entry)))}))

(defn- mark-superseded
  "Stamp :superseded-by on every row a LATER row amends (report/Supersedes).

   The amend path appends rather than edits — a superseded design record stays in
   the ledger on purpose (/design §5), so the reasoning that failed stays
   recoverable. But the index renders kind + day + title, which makes an amended
   design and its replacement two rows reading `design`, with the `:supersedes`
   pointer buried in the body of the one that did the amending. Two identical
   rows read as a double-write; you had to open the newer entry to learn the
   older one was dead.

   The back-reference is derived here rather than rendered, because it is a
   relation between two entries and no single row can see it. `rows` must be
   OLDEST-FIRST: a target amended more than once keeps its newest superseder,
   which is the one a reader would follow."
  [rows]
  (let [by-target (into {} (keep (fn [{:keys [seq supersedes]}]
                                   (when supersedes [supersedes seq])))
                        rows)]
    (mapv #(assoc % :superseded-by (get by-target (:seq %))) rows)))

(declare hydrate-qa)

(defn- report-at
  "The entry whose :seq is `seq`, rendered via entry->report and hydrated with
   whatever detail it points at — a :qa-walk with its plan's steps (`hydrate-qa`). Callers select `seq` from the entries themselves,
   so a miss means the ledger changed under the read — nil, not the latest entry
   silently swapped in."
  [project ledger entries seq]
  (let [by-seq (into {} (map (juxt :seq identity)) entries)]
    (some->> (get by-seq seq) (entry->report ledger) (hydrate project)
             (hydrate-qa (:project ledger) (:id ledger)))))

(defn- intake-fallback
  "Synthetic markdown report from a workstream's stored intake text (un-triaged
   Slack inbox), or nil. The last-resort report when no ledger entry exists."
  [project ws-id]
  (when-let [w (cws/read-ws project ws-id)]
    (when-let [intake (:intake w)]
      (let [text (or (-> intake :payload :text) (-> intake :payload :title) "")]
        (when (seq text)
          {:format   :markdown
           :kind     :slack-report
           :at       (:created-at w)
           :title    (first-heading text)
           :markdown text})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  latest-report
  "The workstream's most recent record of its work as a `:format`-tagged gate report,
   or nil. Resolves the active ledger (the workstream's own event store), reads
   its newest entry that is not a status entry — a close or a stage set says nothing
   a gate shows — and finally falls back to stored intake text so an un-triaged
   :incoming Slack report still shows its message body."
  [project ws-id]
  (let [{:keys [ledger entries]} (active-ledger project ws-id)
        newest (last (remove #(cws/status-kinds (:kind %)) entries))]
    (if newest
      (hydrate project (entry->report ledger newest))
      (intake-fallback project ws-id))))

(defn- owed-seq
  "The :seq of the record the move `position` owes a person was placed on — the record its
   question was written in — or nil when the position owes a person nothing or its move reads no
   record. The position's own reading (`:placed-by`, what `pipeline/of`'s fold read to place it),
   never a second one: a later record of the same kind leaves the move owed over the earlier one."
  [position]
  (when (awaiting-human position) (:placed-by position)))

(defn- answered-report
  "The report a gate's actions answer: the record the move `position` owes a person was placed on
   (`owed-seq`) — whatever was appended after it — or `report` (the latest) when the position owes
   no such record, or its record cannot be read.

   A blocker holds the workstream until an answer names it, whatever lands on top: a review
   round, a verdict, or a close that a reopen undoes. So does every other owed move: a triage
   verdict until it is accepted. A gate built from the latest report then answered the wrong record: a note
   appended over a triage took its directions away, and Apply accepted the note.

   The one reading of which record a gate acts on. The gate builds its actions from it, the Ask
   reads it (`ask-inputs`), and every resolver a positioned button reaches re-reads it
   (`gate-report`) as its freshness check: a click is current while the record it was rendered
   from is still the one owed."
  [project ws-id report position]
  (let [{:keys [ledger entries]} (active-ledger project ws-id)
        owed (owed-seq position)]
    (if (and owed (not= owed (:seq report)))
      (or (report-at project ledger entries owed) report)
      report)))

(defn- gate-report
  "The report a gate's actions answer NOW: `answered-report` over the latest report and the
   position the pipeline derives at this moment. What a resolver checks a click's :seq against."
  [project ws-id]
  (answered-report project ws-id (latest-report project ws-id) (pipeline/of project ws-id)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  environment
  "The workstream's single current environment: the session of its last open unit the core has
   ready (`cws/sessions`), or nil when no open unit's session is up yet. Callers use (:name env)
   to resolve dev-state/facts."
  [project ws-id]
  (->> (cws/sessions project ws-id)
       (filter #(and (:open? %) (= :ready (:status %))))
       last))

(defn- owed-findings
  "What the newest findings round of workstream record `w` still owes: {:round n :seq s :items
   [item …]}, the round's items not done yet and the seq of the entry that filed it, or nil when it
   holds no round or none of it is open. Only the seq names a round for good: a new generation
   numbers its rounds from 1 again."
  [project ws-id w]
  (when-let [{:keys [round items seq]} (standing/newest-findings project ws-id w)]
    (when-let [open (not-empty (filterv (comp (standing/open-findings project ws-id) :id) items))]
      {:round round :seq seq :items open})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  holds
  "The three records that CURRENTLY hold — what this workstream is for, what it
   found, and what it committed to — each with how many revisions it took to get
   there.

   The pane used to answer this by rendering every revision of each and leaving
   the reader to work out which one was live. On a workstream whose baseline took
   seven rounds that is fourteen rows saying one thing, and the one thing is the
   only thing a reader wanted. So: the standing record, plus a count of what it
   supersedes, and the log underneath for anyone who needs the trail.

   :verified? and :decided? are asked of the modules that own them — nothing here
   re-derives whether a baseline held or a design was cleared, because a second
   implementation of that join is a second answer to it."
  [project ws-id]
  (let [entries (:entries (cws/read-ws project ws-id))
        ;; Counted by the ledger KIND, never by the record's :format — a triage
        ;; entry is kind :triage carrying format :triage-report, and counting by
        ;; the latter silently matches nothing.
        n-of    (fn [kind] (count (filter #(= kind (:kind %)) entries)))
        [i-kind
         intent] (if-let [i (cws/latest-entry project ws-id :intent)]
                   [:intent i]
                   [:triage (cws/latest-entry project ws-id :triage)])
        baseline (cws/latest-entry project ws-id :baseline)
        design  (standing/governing-design project ws-id)
        st      (when design (standing/of-design project ws-id design))]
    (cond-> {}
      intent (assoc :intent {:seq (:seq intent) :at (:at intent)
                             :kind i-kind
                             :revisions (n-of i-kind)
                             :record intent})
      baseline (assoc :baseline {:seq (:seq baseline) :at (:at baseline)
                                 :revisions (n-of :baseline)
                                 :verified? (boolean (pipeline/baseline-verified?
                                                      project ws-id))
                                 :record baseline})
      design (assoc :design {:seq (:seq design) :at (:at design)
                             :revisions (n-of :design)
                             ;; The premise this design cites, which need not be
                             ;; the baseline above: a workstream can baseline again
                             ;; after deciding, and the design was judged against
                             ;; the one it named.
                             :premise (:seq (:premise st))
                             ;; True only on a ledger holding a person's grant from
                             ;; before every design was cleared by its round.
                             :decided? (boolean (:decided? st))
                             ;; Its round's clearance, or an older grant — either says
                             ;; it may be built.
                             :cleared? (boolean (:buildable? st))
                             ;; What the landing still waits on: premises no round confirmed.
                             :unconfirmed (get-in st [:premises :unconfirmed])
                             ;; What no round can confirm, named for the person who lands it.
                             :out-of-reach (get-in st [:premises :out-of-reach])
                             :blocked (:blocked st)
                             :record design}))))

(defn- plan
  "Where the workstream stands in the plan that governs it (`standing/governing-design`), phase by
   phase, or nil for an unphased one: {:current n :of m :waiting? :owed-gate <exit> :phases
   [{:n :claim :habitable :exit :undo :state :opened-by} …]}.

   `:state` is :landed below the current phase — and the current one once it has landed —
   :current while its work is underway, :ahead above it. `:opened-by` is the gate that opened
   a phase, joined by `record.phase/opened-by` — `record.phase/progress`'s reading, so the
   phase a gate is shown against is the phase it opened. `:owed-gate` is the landed phase's exit while the
   workstream waits between phases, the gate a person asserts."
  [project ws-id w]
  (when-let [d (standing/governing-design project ws-id)]
    (when-let [p (phase/progress d (:entries w))]
      (let [phases   (vec (:phases d))
            opened   (let [rows (into {} (map (juxt :seq identity))
                                      (cws/entries-of project ws-id :phase-gate))]
                       (update-vals (phase/opened-by d (:entries w)) #(get rows (:seq %) %)))
            waiting? (= :between-phases (:outcome (cws/closure w)))
            cur      (:current p)]
        {:current   cur
         :of        (:of p)
         :waiting?  waiting?
         :owed-gate (when waiting? (:exit p))
         :phases    (vec (map-indexed
                          (fn [i ph]
                            (let [n (inc i)]
                              (cond-> (assoc (select-keys ph [:claim :habitable :exit :undo]) :n n
                                             :state (cond (< n cur)       :landed
                                                          (> n cur)       :ahead
                                                          (:landed? p)    :landed
                                                          :else           :current))
                                (opened i) (assoc :opened-by (select-keys (opened i) [:evidence :at :seq])))))
                          phases))}))))

(def ^:private phase-trail-kinds
  "What a phase's own landing leaves behind — the kinds a gate puts behind the next phase."
  #{:implementation-completed :review :pr-opened :ship-submitted :landing :merged})

(def ^:private landing-kinds
  "What one landing leaves behind — the records the Land rung holds, of the newest landing only."
  #{:landing :merged})

(defn- current-phase-entries
  "`entries` as the arc reads them: a :phase-gate drops, and so does the implementation
   trail written before the newest one — that was the landed phase's work, and the arc
   draws the phase underway. A landing's records written before the newest :reopened drop
   too: the workstream was reopened past that landing, so the Land rung holds only the newest
   one. Every entry stays in the index; the Plan section is where earlier phases and their
   gates are read."
  [entries]
  (let [newest (fn [k] (->> entries (filter #(= k (:kind %))) (map :seq) (reduce max 0)))
        g      (newest :phase-gate)
        r      (newest :reopened)]
    (remove #(or (= :phase-gate (:kind %))
                 (and (< (:seq %) g) (phase-trail-kinds (:kind %)))
                 (and (< (:seq %) r) (landing-kinds (:kind %))))
            entries)))

(declare fresh-gate pause-of)

(defn- arc-at
  "The arc of stages `entries` travelled, read at `position`: the stage the work is in marked
   :awaiting while the activity says the person is needed — `needs`, its category, the answer the
   Needs you list and the row's mark read, which the awaiting stage carries as its :needs — and
   otherwise the stage `doing` has something running in marked :running, only while the activity
   says it is `live?`: a merge waiting its turn and a paused turn run nothing, so no stage reads
   running for them.

   Where the position names no spine stage — a move past the implementation, a landing or a
   blocker there among them — the person is still awaited, past the spine: the arc carries
   `:past {:needs needs}`, so it says so for every workstream the activity says needs them.

   A merge lies past the spine too — :shipping is no stage of the unit's arc — so while one is
   underway the arc carries it as `:past {:doing doing}`, the same `doing` the row's mark and the
   status heading's mark read: the arc says `merging · queued` where they do, and marks no stage
   running for it."
  [entries position doing live? needs]
  (cond-> (-> (pipeline/arc (current-phase-entries entries)
                            {:at       (:stage position)
                             ;; QA that does not apply draws the :qa stage :off.
                             :qa-off?  (contains? #{:off :not-applicable} (get-in position [:qa :state]))
                             :active   (when live? (pipeline/stage-active position doing))
                             :awaiting (when needs (:stage position))})
              (update :stages (fn [ss] (mapv #(cond-> % (= :awaiting (:now %)) (assoc :needs needs)) ss))))
    (and needs (nil? (:stage position))) (assoc-in [:past :needs] needs)
    (= :merge (:source doing))           (assoc-in [:past :doing] doing)))

(defn- land-trail
  "The Land rung's trail: `:granted?` — read from the core's grant at this moment, never a
   record — and the landing's recorded steps, oldest first, read from the snapshot `entries`
   already holds for `seqs`."
  [ledger entries seqs granted?]
  (let [by-seq (into {} (map (juxt :seq identity)) entries)]
    {:granted? (boolean granted?)
     :steps    (vec (for [s seqs
                          :let [r (some->> (get by-seq s) (entry->report ledger))]
                          :when (landing-kinds (:format r))]
                      (select-keys r [:format :step :pr :via :words :reason :event-at :commit])))}))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] [:map-of :int :map]] [:maybe :map]]}
  qa-report*
  "The QA report of a workstream, from its QA reading `reading`, the plan that reading stands on
   `plan` and the walks it names (`walks`, by seq) — or nil when there is none to make: the plan is
   no :product plan, or no walk of it counts. Derived on every read and stored nowhere.

   {:steps [{:n :id :action :expected :outcome :note :screenshots} …]  every plan step in plan
                                       order, with what the NEWEST counted walk recorded of it
    :newest <seq>                      that walk
    :cast [{:role :account} …]         who played each of the plan's roles in that walk; [] for a
                                       walk of a plan from before roles
    :walks [{:seq :app :note :passed? :results} …]  every counted walk, oldest first; one a newer
                                       walk superseded that did not pass carries :results, its
                                       steps not :pass as :earlier's do
    :earlier [{:seq :app :note :results [step result …]} …]  every walk recorded before the
                                       newest build that did not pass, with its steps not :pass
    :also-check? <bool>                the plan carries Also check items, which no walk carries out
    :tally {:passed n :of m}}          the newest counted walk's passed steps, of the plan's"
  [reading plan walks]
  (let [counted (keep walks (:walks reading))
        newest  (last counted)]
    (when (and (= :product (:surface plan)) newest)
      (let [by-step (fn [w] (into {} (map (juxt :step identity)) (:results w)))
            numbered (map-indexed (fn [i st] [(inc i) st]) (:steps plan))
            n-of     (into {} (map (fn [[n st]] [(:id st) [n st]])) numbered)
            failing  (fn [w] (vec (for [r (sort-by #(first (n-of (:step %))) (:results w))
                                        :when (not= :pass (:outcome r))
                                        :let [[n st] (n-of (:step r))]]
                                    (cond-> {:n n :id (:step r) :action (:action st)
                                             :outcome (:outcome r)
                                             :screenshots (vec (:screenshots r))}
                                      (:note r) (assoc :note (:note r))))))
            results  (by-step newest)
            steps    (vec (for [[n {:keys [id action expected]}] numbered
                                :let [r (get results id)]]
                            (cond-> {:n n :id id :action action :expected expected
                                     :outcome (:outcome r) :screenshots (vec (:screenshots r))}
                              (:note r) (assoc :note (:note r)))))]
        {:steps       steps
         :newest      (:seq newest)
         :cast        (vec (:cast newest))
         :walks       (vec (for [w counted
                                 :let [passed? (report/walk-passed? w)]]
                             (cond-> {:seq (:seq w) :passed? passed?}
                               (:app w)  (assoc :app (:app w))
                               (:note w) (assoc :note (:note w))
                               (and (not passed?) (not= (:seq w) (:seq newest))) (assoc :results (failing w)))))
         :earlier     (vec (for [s (:earlier reading)
                                 :let [w (get walks s)]
                                 :when (and w (not (report/walk-passed? w)))]
                             (cond-> {:seq s :results (failing w)}
                               (:app w)  (assoc :app (:app w))
                               (:note w) (assoc :note (:note w)))))
         :also-check? (boolean (seq (:also-check plan)))
         :tally       {:passed (count (filter #(= :pass (:outcome %)) steps))
                       :of     (count steps)}}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:? [:maybe :map]]] :map]}
  workstream-qa
  "Workstream `ws-id`'s QA as the surfaces read it: {:reading :plan :report} — its QA reading
   (`reading` when the caller already holds one, else `pipeline/qa`'s), the plan record that reading
   stands on (nil when none), and the QA report (`qa-report*`) composed from the plan and the walks
   the reading names by seq, and from no other record."
  ([project ws-id] (workstream-qa project ws-id nil))
  ([project ws-id reading]
   (let [reading (or reading (pipeline/qa project ws-id))
         at      #(cws/entry-at-seq project ws-id %)
         plan    (some-> (:plan reading) at)
         walks   (into {} (keep (fn [s] (when-let [w (at s)] [s w])))
                       (concat (:walks reading) (:earlier reading)))]
     {:reading reading
      :plan    plan
      :report  (qa-report* reading plan walks)})))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  qa-screenshot
  "The QA screenshot kept by `digest` — {:mime :data :digest}, `:data` in base64 — or nil, for the
   dashboard to serve."
  [digest]
  (cws/screenshot digest))

(defn- land-qa
  "What the Land rung says of QA: the reading's state and, when a report exists, the seqs of every
   walk it is built from — its counted walks, then its earlier walks that did not pass — with its
   tally."
  [{:keys [reading report]}]
  (cond-> {:state (:state reading)}
    report (assoc :walks (into (mapv :seq (:walks report)) (map :seq (:earlier report)))
                  :earlier (mapv :seq (:earlier report))
                  :tally (:tally report))))

(defn- hydrate-qa
  "An opened :qa-walk report, with its cited plan's steps (`:plan-steps`), whether the QA
   reading counts it (`:counted?`) and whether the reading names it as a walk of its plan before
   the newest build (`:earlier?`) — what its rows are numbered and worded by, and why it is not
   counted. A walk it neither counts nor names is outside the plan and span it reads. Every other
   report passes through."
  [project ws-id report]
  (if (= :qa-walk (:format report))
    (let [reading (pipeline/qa project ws-id)
          plan    (cws/entry-at-seq project ws-id (get-in report [:plan :seq]))]
      (assoc report
             :plan-steps (vec (:steps plan))
             :counted?   (boolean (some #{(:seq report)} (:walks reading)))
             :earlier?   (boolean (some #{(:seq report)} (:earlier reading)))))
    report))

(defn- land-rung
  "The Land rung past `arc`'s stages — a projection of the row's activity, its position and the
   core's grant, never a stage the arc is read at. It holds the newest landing's records (the
   :landing and :merged entries the arc's phase cut keeps) and reads :done once they hold a merge,
   whoever merged it, or while the position is :awaiting-gate, which only a landing's close (or a
   findings round re-settling the landed phase) places; else :current while the core holds the
   person's :merge grant (`granted?`); else :ahead.

   While :current it carries what `arc` says past its stages and only that: the person awaited
   (`:past :needs`), a merge underway (`:past :doing`, its words on the rung's line), and running
   while the activity is `live?` and no stage of the arc carries a mark. Where the position names
   a spine stage, that stage keeps its marks and the rung carries none.

   Whatever its state it carries `:qa` (`land-qa`): the QA reading's state and, when a QA report
   exists, the walks it is built from and its tally — what the brief a landing writes will report."
  [ledger entries arc position live? granted? qa]
  (let [recs    (filter #(landing-kinds (:kind %)) (current-phase-entries entries))
        seqs    (mapv :seq recs)
        state   (cond (or (some #(= :merged (:kind %)) recs) (= :awaiting-gate (:at position))) :done
                      granted?                                                                 :current
                      :else                                                                    :ahead)
        {:keys [needs doing]} (when (= :current state) (:past arc))
        marked? (some :now (:stages arc))]
    (cond-> {:stage   :land
             :state   state
             :entries (count seqs)
             :visits  (if (seq seqs) 1 0)
             :trail   (land-trail ledger entries seqs granted?)
             :qa      (land-qa qa)}
      (seq seqs)                                        (assoc :seqs seqs :last-seq (peek seqs)
                                                               :last-at (:at (last recs)))
      needs                                             (assoc :now :awaiting :needs needs)
      (and (= :current state) (not needs) live? (not marked?)) (assoc :now :running)
      doing                                             (assoc :doing doing))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:? :any]] :map]}
  workstream
  "Full detail for one workstream: origin, spine stage, label, a light ledger
   facet, a newest-first entry INDEX, the report of the entry `selected-seq` names
   (nil — nothing open — unless it names one), `:action-report` (the CURRENT report,
   which is what the live actions derive from — see the key), `:on-latest?` (is the
   open entry the current one — gates the pane's live actions), `:environment` (the
   one current session — `work/environment`), and its sessions on the autonomy axis.
   nil when the workstream is absent.

   Nothing is selected by default: the ledger index is the pane's resting state and
   opening an entry is the reader's choice, so `selected-seq` nil (and a seq no
   entry carries — a stale link, or one the ledger has since dropped) both read as
   'nothing open' rather than quietly falling back to the newest entry. For the
   same reason the index renders whenever there ARE entries, single-entry ledgers
   included — it is the only way to reach one."
  ([project ws-id] (workstream project ws-id nil))
  ([project ws-id selected-seq]
   (if-let [w (cws/read-ws project ws-id)]
     (let [sessions (cws/sessions project ws-id)
           ;; The same row the board list builds, with the same status over it, so the pane and
           ;; the list cannot place one workstream two ways.
           row      (with-status project (wsv/workstream-row project w) true)
           {:keys [ledger entries]} (active-ledger project ws-id)
           sel      ((set (map :seq entries)) selected-seq)
           index    (when (seq entries)
                      ;; mark BEFORE reversing — mark-superseded reads oldest-first
                      (vec (reverse (mark-superseded (mapv #(index-row ledger %) entries)))))
           ;; The newest record of the WORK: a close, reopen or stage move appended after a
           ;; blocker or a gate report says nothing a gate shows, so it neither displaces that
           ;; report nor makes it stale. Opening such a status entry still reads as current.
           work-e   (last (remove #(cws/status-kinds (:kind %)) entries))
           latest?  (or (nil? sel)
                        (= sel (:seq (last entries)))
                        (and work-e (= sel (:seq work-e))))
           ;; The current report, derived from the snapshot `entries` ALREADY
           ;; holds rather than re-read from disk. A second read is a second
           ;; moment: an entry landing between them leaves :on-latest? true with
           ;; the viewer showing one question and the action bar — and the :seq
           ;; its option buttons carry — built from the next one, which is
           ;; precisely the card/button binding the seq check exists to enforce.
           ;; Only a ledger with no work record still reads (there is no entry to
           ;; bind to, and latest-report is where the intake-text fallback lives).
           latest-r (if work-e
                      (hydrate project (entry->report ledger work-e))
                      (latest-report project ws-id))
           ;; Read ONCE and used twice — by the heading and by the arc beneath
           ;; it. Asking pipeline/of a second time for the arc would be a second
           ;; moment, and a heading clamped back to the approval above an arc
           ;; that still called implementation done is exactly the disagreement
           ;; the clamp exists to remove.
           position (or (:position row) (pipeline/of project ws-id))
           ;; The QA reading rides on `of`'s answer; a position the core placed carries none, so
           ;; it is asked for — the arc draws the :qa stage by it.
           position (cond-> position
                      (nil? (:qa position)) (assoc :qa (pipeline/qa project ws-id)))
           ;; The person's Land, as the core holds it until a merge spends it — read where the
           ;; row's :land-granted placing reads it, and never from the ledger.
           granted? (contains? (get-in (core-of project ws-id) [:state :grants]) :merge)
           arc      (arc-at entries position (:doing row) (get-in row [:status :live]) (get-in row [:status :needs]))]
       {:ws-id        ws-id
        ;; Who owes the next move and whether anything is live — status's, as the board row
        ;; carries it, so the pane and the row cannot say different things.
        :status       (:status row)
        ;; The person's standing pause, with the note they gave — what the pane says beside
        ;; its Resume.
        :pause        (pause-of project ws-id w row)
        :project      project
        :origin       (classify-origin w)
        :stage        (:stage row)
        :label        (:label row)
        :tag          (:tag row)
        :links        (:links row)
        ;; What is underway right now, taken from the row rather than re-derived:
        ;; a second read is a second moment, and a pane whose heading disagreed
        ;; with the board row beside it would be the disagreement this facade
        ;; exists to prevent.
        :doing        (:doing row)
        :ledger       (ledger-summary project (:br-id row))
        ;; What the pane LEADS with: where this is and what currently holds. The
        ;; entry index below stays exactly as it was — it is the log underneath,
        ;; not the answer.
        :position     position
        ;; The trail, at the granularity work actually moves in. Folded from the
        ;; snapshot `entries` already holds rather than re-read, for the reason
        ;; :report is: a second read is a second moment, and an arc built from a
        ;; later ledger than the index below it would disagree with the rows a
        ;; reader is looking at.
        ;; The stage the work is in comes off the position read above, so the
        ;; heading and the arc under it are one reading and cannot disagree.
        ;; What is running rides beside it, on the stage it is running in.
        ;; Past the stages, the Land rung: a projection of the same reading, never a stage.
        :arc          (assoc arc :land (land-rung ledger entries arc position
                                                  (get-in row [:status :live]) granted?
                                                  (workstream-qa project ws-id (:qa position))))
        ;; This workstream's card, when it owes one: its question, the actions that answer it
        ;; and the session a reply reaches, which the pane renders through the question card.
        ;; Computed afresh (`gate`), of the row read above, so it is the card Needs you will
        ;; hold once its held row catches up and never lags it. A core that does not answer
        ;; leaves the pane without a card — the rail badge says the project was not read —
        ;; rather than failing the whole pane.
        :gate         (try (fresh-gate project ws-id row) (catch Exception _ nil))
        ;; A phased workstream's plan, phase by phase — nil for an unphased one.
        :plan         (plan project ws-id w)
        :holds        (holds project ws-id)
        ;; What a findings round still owes, while the workstream is open: the person's to mark done.
        :findings     (when-not (cws/closure w) (owed-findings project ws-id w))
        :entries      index
        :selected-seq sel
        ;; Nothing open, or the open entry is the CURRENT one. Live actions are
        ;; offered only on the current entry — older entries are an immutable
        ;; read-back, not something you act on — and the resting pane, which is
        ;; reading nothing at all, acts on the workstream as it stands.
        :on-latest?   latest?
        ;; A ledger renders only what the reader opened. With no record of the work —
        ;; no ledger, or only status entries a close or stage move wrote — the intake
        ;; text is the pane's only content, so it stands in unasked.
        :report       (cond sel    (report-at project ledger entries sel)
                            work-e nil
                            :else  latest-r)
        ;; What the pane's live ACTIONS derive from — which is not what the
        ;; viewer is showing. The resting pane has nothing open (:report nil) and
        ;; still acts on the workstream as it stands, so a parked blocker's
        ;; branches must reach the action bar without the reader first opening
        ;; the entry; deriving from :report there would offer generic Reply/Done —
        ;; including the Done the option branch deliberately withholds — for a
        ;; question that named its answers. nil once an OLDER entry is open:
        ;; :on-latest? is false there and no actions render at all.
        :action-report (when latest? (answered-report project ws-id latest-r position))
        :environment  (environment project ws-id)
        ;; Whether :reply reaches anyone — a conductor's open escalation counts with a parked agent.
        :replyable?   (replyable? project ws-id)
        :sessions     (mapv session-facet sessions)}))))


(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  replyable?
  "Whether a :reply has someone to reach on the workstream: an ask the core holds open for the
   person. What every surface offering Reply reads."
  [project ws-id]
  (boolean (seq (wcore/open-asks (core-of project ws-id)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  asks-several?
  "True when `report` is a blocker asking more than one question — answered on its card, one
   answer per question, by :answer-questions."
  [report]
  (boolean (and (= :blocker (:format report)) (next (report/blocker-questions report)))))

(def ^:private ask-kinds
  "The ledger kinds a person's question can live in beside the gate's report — a triage verdict
   or a Slack proposal — and the intent the question is judged against. Which of
   them a question reads is the ask registry's to say; this only fetches them."
  #{:triage :proposed-ticket :proposed-tickets :intent})

(defn- ask-inputs
  "What `ask/ask` reads for a gate: a hydrated record of each of `ask-kinds`, oldest first — for
   the kind the owed move was placed on, that record (`owed-seq`), whatever was appended after it;
   for every other kind, its newest — the live intent (the newest :intent — an amendment is
   appended, so the newest is the one standing), and the conductor's note when its newest decision
   is an escalation that parked nothing and was recorded over the very move `position` owes — its
   :owes equal to the position's."
  [project ws-id report position actions]
  (let [{:keys [ledger entries]} (active-ledger project ws-id)
        owed     (owed-seq position)
        owed-e   (some #(when (= owed (:seq %)) %) entries)
        chosen   (->> entries
                      (filter #(ask-kinds (:kind %)))
                      (group-by :kind)
                      (map (fn [[k es]] (if (and owed-e (= k (:kind owed-e))) owed-e (last es))))
                      (sort-by :seq))
        records  (mapv #(hydrate project (entry->report ledger %)) chosen)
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

(defn- ask-options
  "An operator ask's options as {:option :consequence :recommended?}, whether its writer gave
   strings or maps. A string option recommends nothing: which one is recommended is the writer's
   to say, never its position."
  [options]
  (mapv #(if (map? %)
           (cond-> {:option (str (or (:option %) (:label %))) :consequence (some-> (:consequence %) str)}
             (true? (:recommended %)) (assoc :recommended? true))
           {:option (str %)})
        options))

(defn- core-questions
  "The questions operator ask content puts to the person, one per decision, each as
   {:question :context :options :recommendation}: its `:questions` when it asks several, else its
   one question with its options."
  [{:keys [question explored options questions recommendation]}]
  (let [q (or (some-> question str str/trim not-empty) "What should happen next?")]
    (if (seq questions)
      (vec (map-indexed (fn [i x]
                          {:question       (str/trim (str (:question x)))
                           ;; What was explored is what every question depends on: it leads.
                           :context        (vec (remove str/blank? (cond-> [(str (:context x))]
                                                                    (= 0 i) (->> (cons (str explored))))))
                           :options        (ask-options (:options x))
                           :recommendation (some-> (:recommendation x) str str/trim not-empty)})
                        questions))
      [{:question q :context (vec (remove str/blank? [(str explored)]))
        :options (ask-options options)
        :recommendation (some-> recommendation str str/trim not-empty)}])))

(defn- several? [content] (boolean (seq (:questions content))))

(defn- open-question?
  "Whether ask `content` puts one question that offers no options, so the person's words are its
   whole answer."
  [content]
  (let [qs (core-questions content)]
    (and (= 1 (count qs)) (empty? (:options (first qs))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  core-ask-card
  "The question card for operator ask `a`, in the Ask shape every card renders. Whatever its
   number of questions, the person chooses within each and sends them together by
   :answer-questions — each question its choice, a comment of their own on it, both, or left
   open — beside a free answer and a withdrawal. No option answers by itself, so a comment
   written after choosing is never lost to a click that already sent. One question offering no
   options has no free answer beside it: its own field is where the person's words go."
  [{:keys [content]}]
  (let [qs     (core-questions content)
        after  (some-> (:after content) str str/trim not-empty)
        head   (or (some-> (:question content) str str/trim not-empty) (:question (first qs)))
        card-q (fn [i {:keys [question context options recommendation]}]
                 (cond-> {:question question
                          :context  context
                          :options  (vec (map-indexed
                                          (fn [j {:keys [option consequence recommended?]}]
                                            (cond-> {:letter  (report/option-letter j)
                                                     :label   option
                                                     :summary (or consequence "")}
                                              recommended? (assoc :recommended? true)))
                                          options))}
                   recommendation                           (assoc :recommendation recommendation)
                   (and after (= i (dec (count qs))))       (assoc :after after)))]
    {:kind        :operator-ask
     :question    head
     :questions   (vec (map-indexed card-q qs))
     :submit      :answer-questions
     :answer-does (conj (if (open-question? content)
                          [{:action :answer-questions :label "Send answer"
                            :does "Sends your words as the answer; the conductor hears them."}]
                          [{:action :answer-questions :label "Send answers"
                            :does "Sends what you chose and wrote for each question — a choice, a comment, both, or left open; the conductor hears them."}
                           {:action :reply :label "Answer" :does "Sends your words as the answer; the conductor hears them."}])
                        {:action :withdraw :label "Withdraw" :does "Takes the question back unanswered; the conductor hears that."})}))

(defn- next-ask
  "The ask a card offers, and its answer answers, of the open asks `asks`: a stopped conductor's
   first — the failure that makes the workstream a :system-error — else the oldest. nil when
   there are none."
  [asks]
  (first (sort-by (juxt #(not= :conductor-stopped (:kind %)) :id) asks)))

(defn- gate-of-asks
  "The gate of spine row `row` whose asks awaiting the person are `awaiting`: the one `next-ask`
   names, offered for answer, in the category the row's activity needs the person in. nil when
   there are none."
  [project row awaiting]
  (when-let [a (next-ask awaiting)]
    ;; :notes? — the resolver records a comment per question, so the card offers every question
    ;; a note field beside its options.
    (let [open?   (open-question? (:content a))
          actions (cond-> [{:id :answer-questions :label (if open? "Send answer" "Send answers") :kind :mutation
                            :style :primary :notes? true}]
                    ;; one open question's own field is its free answer; a second box would be the
                    ;; same answer asked for twice
                    (not open?) (conj {:id :reply :label "Answer" :kind :resume :style :default})
                    true        (conj {:id :withdraw :label "Withdraw" :kind :mutation :style :danger}))
          ;; Every action names the ask it answers, so its click acts on that ask alone.
          actions (mapv #(assoc % :ask-id (:id a)) actions)]
      {:ws-id        (:ws-id row)
       :project      (name project)
       :origin       (:origin row)
       :stage        (:stage row)
       :label        (:label row)
       :tag          (:tag row)
       :links        (:links row)
       :doing        (:doing row)
       :status       (:status row)
       :needs        (get-in row [:status :needs] :ask)
       :report       nil
       :actions      actions
       :ask          (core-ask-card a)
       :core-ask     (:id a)
       :session      nil
       :resume-error nil
       :working?     false})))

(defn- comment-lines
  "The person's comment `note` on question `n`, marked as theirs and indented under the question's
   line, every line of it."
  [n note]
  (str/join "\n" (cons (str "   The person's comment on question " n ":")
                        (map #(str "     " %) (str/split-lines note)))))

(defn- questions-answer
  "The person's answers to the questions of ask content, as the one string the asker reads, from
   `picks` — one {:letter? :note?} per question, in question order. nil when no question has an
   option or a note.

   With no note anywhere it reads as it always did: for content without :questions, the chosen
   option's label alone, as its option action answered; for content with :questions, one line per
   question, its choice or left open. Once any question carries a note, every question is a line —
   its option, that none was chosen, or left open — and a noted question's comment follows its own
   line, marked as the person's comment on that question. One question offering no options is
   answered by the person's words alone, as a free answer is."
  [content picks]
  (let [qs    (core-questions content)
        picks (vec picks)
        rows  (map-indexed
               (fn [i {:keys [question options]}]
                 (let [{:keys [letter note]} (get picks i)
                       j    (when letter (first (keep-indexed #(when (= letter %2) %1) report/option-letters)))
                       opt  (when j (get options j))
                       note (some-> note str str/trim not-empty)]
                   {:n (inc i) :question question :options options :opt opt :note note}))
               qs)
        noted? (some :note rows)]
    (cond
      (not (some #(or (:opt %) (:note %)) rows)) nil

      (and (not noted?) (not (several? content)))
      (str (:option (:opt (first rows))))

      (open-question? content) (:note (first rows))

      :else
      (str/join "\n"
                (for [{:keys [n question options opt note]} rows]
                  (str n ". " question " — "
                       (cond opt (str (:option opt))
                             (and note (seq options)) "no option chosen"
                             note "no options were offered"
                             :else "(left open)")
                       (when note (str "\n" (comment-lines n note)))))))))

(declare asks-gate)

(defn- core-gate
  "The gate of spine row `row` from the asks the core holds awaiting the person (`asks-gate`). nil
   when the core holds none for it."
  [project row]
  (let [held (heard (cws/read-ws project (:ws-id row)) (core-of project (:ws-id row)))]
    (asks-gate project row (:state held) (:awaiting held))))

(def ^:private failure-words
  "What each reason the core records on a failed or cancelled turn means, in a person's words."
  {:ended-without-outcome "its agent exited without reporting an outcome"
   :never-started         "it never started"
   :no-such-executor      "no executor could run it"
   :ask-without-call      "it asked without saying what"
   :not-an-outcome        "it reported something that is not an outcome"
   :deadline              "it ran past its deadline"})

(defn- turn-pos
  "Where conductor turn `t` falls among its workstream's: the ordinal the core gave it when it
   opened — among those opened before Jobs carried one, the position its id ends in."
  [t]
  [(or (:started t) 0) (or (some-> (re-find #"(\d+)$" (str (:id t))) second parse-long) 0)])

(defn- why-of
  "Recorded reason `detail` of a turn that ended `status` (`ended-by` naming who cancelled it), in
   a person's words."
  [status detail ended-by]
  (let [reason (:reason detail)]
    (or (failure-words reason)
        (some-> reason name (str/replace "-" " "))
        (some-> ended-by name (str/replace "-" " ") (->> (str "cancelled: ")))
        (name status))))

(def ^:private failed-ends
  "How an Attempt that did not succeed ended, as its Job's machine records it."
  #{:failed :aborted :cancelled})

(def ^:private counts-anew
  "How an Attempt ended after which the core counts its conductor's failures from none again: it
   completed, or asked. One the host refused resources (:pending) counts neither way."
  #{:succeeded :held})

(defn- attempts-of [turn] (get-in turn [:machine :attempts]))

(defn- since-last-anew
  "Conductor `turns`, newest first, as far back as failures count toward a stop: up to the newest
   that neither failed nor was cancelled, and no further than one of whose Attempts completed or
   asked, itself among them for the Attempts it failed at afterwards."
  [turns]
  (reduce (fn [acc {:keys [status] :as t}]
            (cond
              (not (#{:failed :cancelled} status))        (reduced acc)
              (some (comp counts-anew :ended) (attempts-of t)) (reduced (conj acc t))
              :else                                       (conj acc t)))
          [] turns))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:vector :map]]}
  conductor-failures
  "The Attempts of the conductor turns of core state `state` that failed since one last completed,
   asked or ran, oldest first — what stopped its conductor, a cancelled turn among them counting
   toward no stop [handover-wakes-are-capped] — each as
   {:turn :attempt :outcome :why :stderr?}: every Attempt that failed since any Attempt of a
   conductor turn last completed or asked, as its Job's machine recorded it, :why saying its recorded reason in
   words and :stderr the last its run wrote there when the core kept it. A turn whose machine
   records no Attempt is reported once, from what the turn itself recorded."
  [state]
  (->> (vals (:jobs state))
       (filter #(and (nil? (:unit %)) (nil? (:owner %))))
       (sort-by turn-pos)
       reverse
       since-last-anew
       reverse
       (filter #(= :failed (:status %)))
       (into [] (mapcat
                 (fn [{:keys [id status detail ended-by] :as t}]
                   (let [as (->> (attempts-of t) reverse
                                 (take-while #(not (counts-anew (:ended %))))
                                 (filter #(failed-ends (:ended %))) reverse)]
                     (if (seq as)
                       (for [{:keys [n ended] :as a} as
                             :let [d (or (:detail a) (when (= n (:n (last as))) detail))]]
                         (cond-> {:turn id :attempt n :outcome (if (= :cancelled ended) :cancelled :failed)
                                  :why (why-of ended d ended-by)}
                           (:stderr d) (assoc :stderr (:stderr d))))
                       [(cond-> {:turn id :outcome status :why (why-of status detail ended-by)}
                          (:stderr detail) (assoc :stderr (:stderr detail)))])))))))

(defn- error-of-asks
  "The error card of spine row `row`, whose core state is `state`, when `failures` — its open
   machine-side asks (`domain/machine-ask?`) — hold one: what failed, saying why from the turns
   that failed, and the one recovery, :wake. nil when there are none. It asks the person nothing:
   `asks-gate` cards it on Needs you as a :system-error."
  [project row state failures]
  (when-let [a (first (sort-by :id failures))]
    (let [fs (conductor-failures state)
          n  (count (distinct (map :turn fs)))]
      {:ws-id    (:ws-id row)
       :project  (name project)
       :origin   (:origin row)
       :label    (:label row)
       :tag      (:tag row)
       :links    (:links row)
       :what     "Its conductor stopped"
       :because  (if (seq fs)
                   (str "The last " (if (= 1 n) "conductor turn" (str n " conductor turns"))
                        " failed — " (:why (last fs)) " (" (:turn (last fs)) ").")
                   "Its conductor turns failed, so nothing wakes it.")
       :failures fs
       :core-ask (:id a)
       :actions  [{:id :wake :label "Wake it again" :kind :mutation :style :primary :ask-id (:id a)
                   :title "Its next turn hears everything it has yet to hear."}]})))

(declare card)

(defn- asks-gate
  "The one card the core's asks `awaiting` put on Needs you for spine row `row`, whose core state
   is `state`: while a machine-side failure stands among them (`domain/machine-ask?` — its
   conductor stopped) the :system-error card that says what failed and offers its recovery, Wake
   (`error-of-asks`), which comes before any question; else the oldest question, offered for
   answer (`gate-of-asks`). nil when the core holds no ask for it."
  [project row state awaiting]
  (if-let [e (error-of-asks project row state (filter domain/machine-ask? awaiting))]
    (merge (card project row :wake nil (:because e) (:actions e))
           (select-keys e [:what :because :failures :core-ask])
           {:needs :system-error})
    (gate-of-asks project row (remove domain/machine-ask? awaiting))))

(defn- card
  "A Needs you card for spine row `row` that no core ask makes: the move `owes`, with `report`
   and the `actions` that make it, and `note` — what the card says in place of a question, since
   only an ask asks one."
  [project row owes report note actions]
  {:ws-id        (:ws-id row)
   :project      (name project)
   :origin       (:origin row)
   :stage        (:stage row)
   :label        (:label row)
   :tag          (:tag row)
   :links        (:links row)
   :doing        (:doing row)
   :status       (:status row)
   :owes         owes
   :note         note
   :report       report
   :actions      actions
   :ask          nil
   :core-ask     nil
   :session      nil
   :resume-error nil
   :working?     false})

(defn- ledger-gate
  "The :ask card of spine row `row` whose position owes the person a move rather than the core
   asking: a blocker's answer, a verdict to accept, a phase gate — with the record that move was
   placed on as its report, the actions that make the move, and the Ask built for it from that
   record (`ask-inputs`). nil when the position owes the person nothing."
  [project row]
  (when-let [owed (awaiting-human (:position row))]
    (let [ws-id   (:ws-id row)
          report  (cond-> (try (answered-report project ws-id (latest-report project ws-id) (:position row))
                               (catch Exception _ nil))
                    ;; The refusals in a row, each in its words, which the card quotes.
                    (= :answer-refusal owed) (assoc :refusal (get-in row [:position :refusal])))
          ;; The actions are the owed move's, never the board band's: a triage verdict is
          ;; accepted as the triage band offers, and a cleared slice lands by its drain.
          actions (gate-actions (if (= :accept-triage owed) :triage (:stage row)) false (:origin row)
                                {:report-format  (:format report)
                                 :options        (:options report)
                                 :questions      (report/triage-questions report)
                                 :several?       (asks-several? report)
                                 :awaiting       (if (= :slice-cleared (get-in row [:position :at]))
                                                   :land-slice
                                                   owed)
                                 :gate-criterion (get-in row [:phase :exit :criterion])
                                 :seq            (:seq report)})]
      (assoc (card project row owed report nil actions)
             :ask (ask/ask owed (ask-inputs project ws-id report (:position row) actions))))))

(defn- landing-gate
  "The :landing card of spine row `row`, one the person's Land lands (`person-lands?`): Land, and
   nothing asked. It is no question and raises
   none — the person lands when they choose — so it offers the one gesture the pane does, which
   `core-resolve!` grants, and records nothing until it is given. A
   drain slice ready to land offers Land slice instead, which lands it through its drain."
  [project row]
  (let [at (get-in row [:position :at])]
    (cond
      (slice-landing-positions at)
      (card project row :land-slice nil
            (if (= :slice-cleared at)
              "Ready to land — its drain cleared it."
              "Ready to land — its drain has not cleared it, so landing it is your override.")
            (gate-actions (:stage row) false nil {:awaiting :land-slice}))

      (person-lands? (:position row))
      (card project row :land nil
            (if-let [words (get-in row [:position :refusal :words])]
              (str "The landing was refused: " words)
              "Ready to land.")
            (gate-actions (:stage row) false nil {:awaiting :land :landable? true})))))

(defn- held-start?
  "Whether a start failure the clutch keeps for session `session` of `project` is held on a nido
   defect phoned home under the release the clutch runs (`start-failures/held`): its sessions stay
   failed until other code runs, unless a person retries one."
  [project session]
  (boolean
   (when session
     ;; the core's records of what was kept, what recoveries did with it and the release that
     ;; runs, so a row reading it is told when any moves. Which projects' records those are is the
     ;; registry's, outside the core: noted before they are read, so a project registered or
     ;; removed moves the row too
     (replica/observed [::registered-projects])
     (let [recs (start-failures/recoveries-in-core)
           ids  (->> (start-failures/owed-index recs)
                     (filter #(and (= (name project) (:project %)) (= session (:session %))))
                     (map :id))]
       (seq (start-failures/held recs ids (start-failures/running-release)))))))

(defn- failure-gate
  "The :system-error card of spine row `row` whose failure is not an ask: a unit's session that
   failed to start, which nothing in the core will retry — offered as Retry, which hands the
   bring-up back to the core. nil when no unit's start failed. Retry is offered even when the
   session's start failure is held on a nido defect phoned home (`held-start?`) — a person may
   know the cause is gone — but the card says so, so it is not given blind."
  [project row]
  (when-let [u (wcore/failed-start (wcore/state project (:ws-id row)))]
    (card project row :retry-start nil
          (str "A session failed to start"
               (when-let [d (some-> (get-in u [:session :detail]) (as-> d (or (:message d) d)) str not-empty)]
                 (str ": " d))
               (when (held-start? project (provision/unit-session-name u))
                 (str ". It is held on a nido defect reported home: the clutch runs the code that "
                      "failed, so a retry may fail the same way.")))
          (gate-actions (:stage row) false nil {:awaiting :retry-start}))))

(defn- stall-gate
  "The :system-error card of spine row `row` whose activity reads it stalled (`act/of`'s
   :stalled): a move is owed to an agent or the machine and nothing the core runs, schedules or
   is owed will make it. It offers Wake, which takes no words and puts the person's waking in its
   conductor's inbox. nil when the row is not stalled."
  [project row]
  (when (get-in row [:status :stalled])
    (card project row :wake nil
          "Stalled — an agent or the machine owes its next move, and nothing is running, scheduled or owed that would make it."
          [{:id :wake :label "Wake" :kind :mutation :style :primary
            :title "Its conductor hears that you woke it, and directs the next move."}])))

(defn- row-gate
  "The card `row`'s activity puts on Needs you, in the category it needs the person in (its
   :needs): the core's ask when it holds one — a stopped conductor's among them — else the
   landing a candidate waits on, the failed start, the stall, or the move its position owes
   them. nil for a row whose activity does not need the person."
  [project row]
  (when-let [needs (get-in row [:status :needs])]
    (some-> (or (core-gate project row)
                (case needs
                  :landing      (landing-gate project row)
                  :system-error (or (failure-gate project row) (stall-gate project row))
                  :ask          (ledger-gate project row)))
            (assoc :needs needs))))

(defn- stall-candidate?
  "Whether held core entry `cw` could be stalled, read off the core's state alone, so a reading
   of stalls builds rows only for these: open, the core doing nothing and owed nothing on it, and
   either the recipe running on it as status reads it (`pipeline/activated?`, over its ledger
   index), a landing on that index, or an open unit nobody holds. The row built from its records
   says whether it is."
  [cw]
  (let [st (:state cw)]
    (boolean
     (and st
          (not (:closed? st))
          (not (:discarded? st))
          (nil? (domain/activity st))
          (or (pipeline/activated? {:entries (:ledger st)})
              ;; A landing that may have been refused owes moves whether or not the recipe runs.
              (some #(= :landing (:kind %)) (:ledger st))
              (some #(and (= :open (:status %)) (not (:held? %))) (vals (:units st))))))))

(defn- stall-gates
  "The Needs you cards of every workstream of `project` the core holds whose activity reads it
   stalled (`stall-gate`), each built from the core's held state and that workstream's own
   records — never from rows this process holds, so a process that holds none, or has built
   none yet, still cards every stall. Leaves out the workstreams in `asked`, and with `only` every
   workstream but that one."
  ([project asked] (stall-gates project asked nil))
  ([project asked only]
   (let [;; The project's open workstreams as the core holds them now: the process's copy of the
         ;; core re-reads every state that moved, so a stall is never read from a state a moment old.
         open  (into {} (remove (fn [[_ st]] (or (:closed? st) (:discarded? st))))
                     (:states (replica/project project [])))]
     (into []
           (keep (fn [[k st]]
                   (when-let [[_ ws-id] (core-client/split-key k)]
                     (when (and (or (nil? only) (= only ws-id))
                                (not (contains? asked ws-id)) (stall-candidate? {:state st}))
                       (when-let [w (cws/read-ws project ws-id)]
                         (let [row (with-status project (wsv/workstream-row project w) false
                                                (wcore/of-state st))]
                           (when (not= :dismissed (:stage row))
                             (some-> (stall-gate project row) (assoc :needs :system-error)))))))))
           (sort-by key open)))))

(defn- asking-gate
  "What Needs you shows of workstream `ws-id`, which the core answered as asking with `held`
   ({:state :awaiting}): its gate, built from no row but what the record and its sessions say of
   it — label, tag, links and origin as the board names them, :awaiting-gate as its stage, what
   runs as the core holds it. nil for one its ledger settled — closed with any outcome but
   :between-phases, as its board row reads it settled — whatever the core still holds open: a
   settled workstream asks nothing and has nothing to wake, so nothing of it is read past the
   close that says so."
  [project ws-id held]
  (let [w      (cws/record-of-state ws-id (:state held))
        closed (when w (cws/closure w))]
    (when (or (nil? closed) (= :between-phases (:outcome closed)))
      (let [a        (act/of (observation project ws-id held false nil nil))
            sessions (when w (cws/sessions project ws-id))
            row      {:ws-id  ws-id
                      :origin (if w (classify-origin w) :notion)
                      :stage  :awaiting-gate
                      :label  (if w (wsv/label w sessions) ws-id)
                      :tag    (if w (wsv/tag w sessions) ws-id)
                      :links  (if w (wsv/ref-links w) [])
                      ;; What still runs beside the ask, as every row reads it.
                      :doing  (:doing a)
                      :status (:status (coordination a))}]
        (asks-gate project row (:state held) (:awaiting held))))))

(defn- asking-reading
  "`project`'s gates as the core answers them in one request (`wcore/asking`), in key order: one
   per workstream whose asks need the person — a question, or its stopped conductor as a
   :system-error (`asks-gate`) — each its own workstream's card, a slice's as any other's.
   Throws when the core does not answer."
  ([project] (asking-reading project nil))
  ([project only]
   {:gates (into []
                 (keep (fn [[ws-id held]] (asking-gate project ws-id held)))
                 (sort-by key (cond-> (wcore/asking project) only (select-keys [only]))))}))

(defn- asking-gates
  "`project`'s gates as the core answers them in one request (`asking-reading`): one per
   workstream whose asks need the person, in key order — only `only`'s when given. Throws when
   the core does not answer."
  ([project] (asking-gates project nil))
  ([project only] (:gates (asking-reading project only))))


(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :Gate]]}
  gates
  "A project's gates: workstreams that owe a person a move now (needs-you), each hydrated
   with its report, its follow-actions and the question it asks. A PAUSED workstream is
   never a gate: a person's pause takes it off :needs-you until they lift it. A SETTLED (closed) workstream is never a gate,
   even if a stale stage-override still projects :needs-you.
   A DISMISSED row is never a gate either — and the filter is load-bearing, not
   cosmetic: Notion-driven rows ignore nido :closed for engagement, and the parked
   session is torn down asynchronously by review/sweep-resolved!, so without this a
   just-dismissed row keeps its :needs-you until the daemon next ticks."
  [project]
  (if-let [p (held-project project)]
    (:gates p)
    (gates* project)))

(defn- inbox-gates
  "The inbox's gates from `pairs` — each workstream's [row gate-or-nil], in listing order — and
   the one derivation both the held model and an unheld read take them from: one card per row
   that has one, each its own workstream's, a slice's as any other's."
  [_project pairs]
  (into [] (keep second) pairs))

(defn- gates*
  [project]
  (let [owes? (fn [r] (and (:needs-you r)
                           ;; Between phases is closed, so it reads :settled — and is still owed
                           ;; a person's :assert-gate, which only a gate carries.
                           (not (and (= :settled (:engagement r))
                                     (not= :awaiting-gate (:stage r))))))]
    (inbox-gates project
                 (for [r (remove #(= :dismissed (:stage %)) (list-workstreams project))]
                   [r (when (owes? r) (row-gate project r))]))))


(declare owes-card?)

(defn- record-gate
  "The card the Needs you derivation makes (`row-gate`) of `row`, workstream `ws-id`'s row as
   computed from its own records on this call — never the row this process holds — when that row
   owes one (`owes-card?`); nil otherwise, or when the workstream no longer exists. Without `row`
   it is computed here. Installs nothing into the held rows and takes no project lock."
  [project ws-id row]
  (when-let [row (or row
                     (some->> (cws/read-ws project ws-id)
                              (wsv/workstream-row project)
                              (with-status project)))]
    (let [settled? (and (= :settled (:engagement row)) (not (get-in row [:status :stuck])))]
      (when (owes-card? row settled?)
        (row-gate project row)))))

(defn- fresh-gate
  "`gate` of workstream `ws-id`, its card made of `row` when a caller has just computed that row
   from the workstream's records (the pane's detail), else of one computed here."
  [project ws-id row]
  (or (first (asking-gates project ws-id))
      (first (stall-gates project #{} ws-id))
      ;; The core's ask and its stall were read just now; a row's own reading of them is not.
      (some-> (record-gate project ws-id row)
              (#(when (and (nil? (:core-ask %)) (not (get-in % [:status :stalled]))) %)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :Gate]]}
  gate
  "Full gate detail for one workstream, answered afresh on each call: the core's ask for it, else
   its stall, both read from its project's states as the core holds them now (`asking-gates`,
   `stall-gates`), else the card a landing, a failed start or a move its position owes makes of
   its row computed from its own records now (`record-gate`) — never of the row this process
   holds, so the pane's card may lead the held one Needs you lists until a refresh installs it.
   nil when it is not gating. Refreshes and installs no held row and takes no project lock.
   Throws when the core does not answer."
  [project ws-id]
  ;; Only this workstream's: the pane polls it every few seconds.
  (fresh-gate project ws-id nil))

;; Defined below, with the session functions it reads — the liveness oracle
;; belongs beside those, and both cross-project projections need it up here.
(declare live-session-names)

(def GateReading
  "What reading every project's gates came to: the gates of the projects the core answered for,
   and, by project name, why each other project could not be read. A project is in exactly one of
   them, so an unread project is never mistaken for one with nothing to ask."
  [:map
   [:gates [:vector :map]]
   [:unavailable [:map-of :string :string]]])

(declare held-ledger-gates)

(defn- project-gates
  "`project`'s gates as `read-gates` lists them: the core's asks, in key order, from one request
   (`asking-gates`), then every stall the core holds (`stall-gates`), then the cards of the rows
   this process holds that neither makes (`held-ledger-gates`). Throws when the core does not
   answer."
  [project]
  (let [asked     (asking-gates project)
        asked-ids (into #{} (map :ws-id) asked)
        stalled   (stall-gates project asked-ids)]
    (-> asked
        (into stalled)
        (into (held-ledger-gates project (into asked-ids (map :ws-id) stalled))))))

(defn- red-schedule-gate
  "The :system-error card of red scheduled trigger `r` (`schedules/red`), which is no workstream's:
   it names the trigger, the subject its failed run reported and the subject of its newest run that
   completed before it — the range a person reads from — and links to the schedules page. A run
   that failed before it reported a subject reached none, so its card says that and names no range."
  [{:keys [project trigger run-id subject summary green-subject]}]
  {:ws-id        (str "schedule/" trigger)
   :project      project
   :schedule     {:trigger trigger :run-id run-id :subject subject :green-subject green-subject}
   :href         "/operations/schedules"
   :needs        :system-error
   :origin       :schedule
   :stage        :scheduled
   :label        (str trigger " failed")
   :tag          nil
   :links        []
   :doing        nil
   :status       nil
   :owes         nil
   :note         (str "The scheduled " trigger " failed "
                      (if (str/blank? subject) "before it reported a subject" (str "at " subject))
                      (if green-subject
                        (str "; it last passed at " green-subject
                             (when-not (str/blank? subject)
                               (str " — the cause is in " green-subject ".." subject)))
                        "; it has not passed before")
                      (when summary (str " — " summary)) ".")
   :report       nil
   :actions      []
   :ask          nil
   :core-ask     nil
   :session      nil
   :resume-error nil
   :working?     false})

(defn ^{:malli/schema [:=> [:cat] GateReading]}
  read-gates
  "Every registered project's gates, in list-projects order: first the core's asks, in key order
   — read from the core, one request per project (`asking-gates`), so they answer as soon as the
   core does — then the cards the rows this process already holds need the person for with no
   core ask beside them — a landing, a failed start, a move their position owes
   (`held-ledger-gates`) — building and refreshing no row. A stopped conductor is among the
   core's: a :system-error card offering Wake (`asks-gate`). So is every stall, carded from the
   core's held state and the workstream's own records (`stall-gates`), whatever rows this process
   holds. A process that holds no rows has only the core's asks and its stalls. The boundary where each project's core
   reply becomes its outcome: its gates, or its key in :unavailable with the reason it could not
   be read. Last of each project's, one :system-error card per red scheduled trigger
   (`red-schedule-gate`), derived from `schedules/red` on every read and kept nowhere between
   reads — so once a later run of it completes, its card is gone."
  []
  (reduce (fn [acc [pname _entry]]
            (try (update acc :gates into (concat (project-gates pname)
                                                 (map red-schedule-gate (schedules/red (keyword pname)))))
                 (catch Throwable t
                   (assoc-in acc [:unavailable (name pname)] (or (ex-message t) (str t))))))
          {:gates [] :unavailable {}}
          (project/list-projects)))

(defn ^{:malli/schema [:=> [:cat] [:vector :Gate]]}
  all-gates
  "The gates `read-gates` reads, of every project the core answered for, in the order it reads them:
   projects in list-projects order; within one, the core's asks in key order, then its stalls, then
   the cards held rows need the person for, then one per red scheduled trigger. A caller that must
   tell an unread project from one with nothing to ask reads `read-gates`."
  []
  (:gates (read-gates)))

(def sweep-period-ms
  "How often the sweep runs: how long, at most, a write that moves a row no render reaches waits
   to show — a proposal decided or a reopening on a workstream at rest."
  10000)

(defonce ^:private model
  ;; nil while this process holds nothing. Holding: {:projects {"<project>" P} :casualties U},
  ;; where P is `refresh-project`'s value.
  (atom nil))

(defonce ^:private model-locks
  ;; One lock per project, so a sweep over brian never holds a render of nido.
  (atom {}))

(defn- project-lock [pname]
  (or (get @model-locks pname)
      (get (swap! model-locks #(if (contains? % pname) % (assoc % pname (Object.)))) pname)))

(declare owed-revivals)


(defn- owes-card?
  "Whether spine row `row`, `settled?` as its engagement reads it, gets a Needs you card — the
   rule gates* applies, and the one the held rows and `gate`'s fresh reading share: not
   dismissed, needing the person, and not settled unless it awaits a gate."
  [row settled?]
  (boolean (and (not= :dismissed (:stage row))
                (:needs-you row)
                ;; Between phases is closed, so it reads :settled — and is still owed a person's
                ;; :assert-gate, which only a gate carries.
                (not (and settled? (not= :awaiting-gate (:stage row)))))))

(defn- compute-entry
  "One held row for `ws-id`, read whole from its records, or nil when it no longer exists.
   Carries what the passes answer from, and under :reads everything it was derived from
   (`replica/traced`): every stream of the core at the stamp it read it at — the workstream's own,
   its loop's, its drain's or slices' and any other — and every input outside the core it reads.
   Nothing is listed by hand, so nothing the row reads can be left out; `replica/moved?` over :reads says when it would
   read otherwise."
  [project ws-id]
  (let [[e reads]
        ;; a commit landing during the read moves a stamp past the one first read, and the row
        ;; is read again
        (replica/traced
         #(when-let [w (cws/read-ws project ws-id)]
    (let [sessions  (cws/sessions project ws-id)
          row       (with-status project (wsv/workstream-row project w))
          ;; A stuck run is read apart from the engagement, which reads a closed workstream
          ;; :settled whatever runs on it; a row whose process will not exit is never at rest.
          settled?  (and (= :settled (:engagement row)) (not (get-in row [:status :stuck])))
          gate?     (owes-card? row settled?)
          closed    (cws/closure w)
          ;; Not finished while stuck: a listing refresh reaches the row, so its exit is seen.
          done?     (finished? w closed (:stage row) (get-in row [:status :stuck]))
          e         {:row       row
                     :sessions  (set (map :name sessions))
                     :settled?  settled?
                     ;; At rest: only the sweep reaches it — settled history, as the core's
                     ;; engagement or the ledger's own close says (the core keeps most closed
                     ;; ledgers open). Decides nothing else; the gate above reads `settled?`.
                     :at-rest?  (or settled? done?)
                     :gate      (when gate? (row-gate project row))
                     ;; The winding-down band's row, less its live sessions, which are
                     ;; `live-session-names`'s and change without this row being recomputed.
                     :wind      (when done?
                                  {:ws-id   ws-id
                                   :project (name project)
                                   :stage   :winding-down
                                   :origin  (classify-origin w)
                                   :label   (wsv/label w sessions)
                                   :outcome (or (:outcome closed) :done)
                                   :workers (mapv :name (remove :conductor sessions))})}]
      e)))]
    (some-> e (assoc :reads reads))))

(defn- refresh-entry
  "`e`, the held row for `ws-id`, as a refresh that reaches it leaves it: recomputed when
   anything it read moved (`replica/moved?`), kept otherwise — so a kept row is what recomputing
   it would answer. nil when the workstream is gone: the core no longer holds it."
  [project ws-id e]
  (if (and e (not (replica/moved? (:reads e))))
    e
    (compute-entry project ws-id)))

(defn- index-project
  "The selections the passes answer from, over `p`'s entries: every row in listing order, each
   band's rows, the gates, and the finished workstreams by session name — so a pass visits only
   the rows it returns."
  [project p]
  (let [entries (:entries p)
        order   (filterv #(contains? entries %) (:order p))
        rows    (mapv #(:row (get entries %)) order)]
    (assoc p
           :order    order
           :rows     rows
           :by-stage (reduce (fn [m r] (if (= :done (:stage r)) m (update m (:stage r) (fnil conj []) r)))
                             {} rows)
           :gates    (inbox-gates project (for [id order :let [e (get entries id)]] [(:row e) (:gate e)]))
           :finished-by-session (into {} (for [[id e] entries :when (:wind e) s (:workers (:wind e))] [s id])))))

(def ^:private read-seq
  "Orders every refresh's reads in this process: a refresh takes the next number before it reads
   anything, and stamps each key it re-read with it (`:read`). What a sweep run installs is
   decided by these stamps, never by comparing values: a reading re-read after the run's own,
   whatever it found, keeps its place."
  (java.util.concurrent.atomic.AtomicLong.))

(defn- next-read! [] (.incrementAndGet ^java.util.concurrent.atomic.AtomicLong read-seq))

(defn- read-at
  "The number of the refresh that last re-read key `k` of `p` — [:entry id] or [:session name] —
   counting a refresh that re-read every session's liveness (`:live`) as having re-read each
   session, and one that read which workstreams there are (`:members`) as having read each that
   `p` holds no row for: it found none. 0 for a key no refresh of this process read."
  [p [kind id :as k]]
  (max (get-in p [:read k] 0)
       (case kind
         :session (get-in p [:read :live] 0)
         :entry   (if (contains? (:entries p) id) 0 (get-in p [:read :members] 0)))))

(defn- read-whole
  "`read`, a held value's read stamps, after a refresh numbered `at` re-read the project's
   membership, every session's liveness and the rows of `reached`: those stamped `at`, and every
   per-session stamp it subsumes dropped, as are the rows no longer held."
  [read at entries reached]
  (-> (into {} (remove (fn [[k v]] (and (vector? k)
                                        (case (first k)
                                          :session (<= v at)
                                          :entry   (not (contains? entries (second k)))
                                          false))))
            read)
      (assoc :live at :members at)
      (into (map (fn [id] [[:entry id] at])) reached)))

(declare refresh-project*)

(defn- refresh-project
  "`p`, a project's held value (nil for none), refreshed as `mode` says:
     :list   every row not :at-rest?, plus a workstream new to the core;
     :sweep  every row.
   Both take the project's membership and every state from one request to the core
   (`cws/over-project`), which every row's fold answers from — so one the core newly holds is
   reached at once."
  [project p mode]
  (let [at (next-read!)]
    (cws/over-project project (fn [records] (refresh-project* project p mode (mapv :id records) at)))))

(defn- refresh-project*
  [project p mode order at]
  (let [live       (live-session-names project)
        reach?     (fn [e]
                     (or (nil? e)
                         (= :sweep mode)
                         (not (:at-rest? e))))
        reached    (volatile! [])
        entries    (reduce (fn [m id]
                             (let [e     (get (:entries p) id)
                                   e'    (if (reach? e)
                                           (do (vswap! reached conj id) (refresh-entry project id e))
                                           e)]
                               (if e' (assoc m id e') m)))
                           {} order)]
    (index-project project (assoc p :order order :live live
                                    :entries entries
                                    :read (read-whole (:read p) at entries @reached)))))

(defn- with-own-liveness
  "`live`, the held live session names of `project`, with `names` set as the core has them now;
   every other name kept as held. Nothing is read when `names` is empty."
  [live project names]
  (if (empty? names)
    live
    (into (reduce disj (or live #{}) names) (filter (live-session-names project names)) names)))

(declare swap-project! held-value)

(defonce ^{:private true
           :doc "Projects whose liveness a refresh is reading now, each to :again when a Session
                 moved meanwhile."}
  liveness-refreshes
  (atom {}))

(defn- refresh-liveness!
  "Read again which of `project`'s sessions are up, into its held rows (the winding-down band
   filters by them), when this process holds them: what a Session moving on the feed calls. Read
   outside the project's lock, as a sweep reads, and installed under it; one read at a time per
   project — a Session moving while one runs reads once more after it, however many moved."
  [project]
  (let [pname (name project)
        [old _] (swap-vals! liveness-refreshes update pname #(if % :again :running))]
    (when-not (get old pname)
      (let [read! (fn []
                    (when (held-value pname)
                      (let [at   (next-read!)
                            live (live-session-names pname)]
                        (swap-project! pname
                                       (fn [pr p]
                                         (when p
                                           (index-project pr (-> p (assoc :live live) (assoc-in [:read :live] at)))))))))]
        (let [cleared? (volatile! false)]
          (try
            (loop []
              (try (read!)
                   (catch Exception e
                     (binding [*out* *err*] (println "nido work: liveness of" pname "not read —" (ex-message e)))))
              ;; read once more if a Session moved meanwhile, else clear this project's mark — in one
              ;; swap, so a move landing now is either read again or starts a read of its own
              (let [[old _] (swap-vals! liveness-refreshes
                                        (fn [m] (if (= :again (get m pname)) (assoc m pname :running) (dissoc m pname))))]
                (if (= :again (get old pname)) (recur) (vreset! cleared? true))))
            ;; whatever escaped the read, the mark never outlives it
            (finally (when-not @cleared? (swap! liveness-refreshes dissoc pname)))))))))

(defn- refresh-one
  "`p` with the row for `ws-id` alone refreshed against its own sessions' liveness — the selection
   refresh, so a wind-down's stopped sessions leave the winding-down band — each key it re-read
   stamped (`read-seq`). A workstream not yet held is read and added."
  [project p ws-id]
  (let [at (next-read!)
        e  (get (:entries p) ws-id)]
    (if (or e (cws/ledger-stamp project ws-id))
      (let [e'    (refresh-entry project ws-id e)
            own   (remove nil? [e e'])
            names (into #{} (mapcat #(concat (:sessions %) (:workers (:wind %)))) own)]
        (index-project project
                       (cond-> (assoc p
                                      :live    (with-own-liveness (:live p) project names)
                                      :entries (if e' (assoc (:entries p) ws-id e') (dissoc (:entries p) ws-id))
                                      :read    (into (assoc (:read p) [:entry ws-id] at)
                                                     (map (fn [n] [[:session n] at])) names))
                         (and e' (not (some #{ws-id} (:order p)))) (update :order conj ws-id))))
      p)))

(defn- shown
  "What a render reads of a held value: the rows, the gates, which sessions are live (the
   winding-down band filters by them), and which workstream finished in each session. Its
   `:version` moves exactly when this does."
  [p]
  (select-keys p [:rows :gates :live :finished-by-session]))

(defn- swap-project!
  "Replace `project`'s held value with `(f project old)` under the project's lock; answers the
   new value. A no-op answering nil when this process holds nothing, and one answering what is
   held when `f` answers nil."
  [project f]
  (let [pname (name project)]
    (when @model
      (locking (project-lock pname)
        (let [p  (get-in @model [:projects pname])
              p' (f project p)]
          (if (nil? p')
            p
            ;; What `board-stamp` and every render read while holding: it moves only when
            ;; something they show did (`shown`).
            (let [p' (assoc p' :version (if (and p (= (shown p) (shown p'))) (:version p 0) (inc (:version p 0))))]
              (swap! model #(when % (assoc-in % [:projects pname] p')))
              ;; a render that read the rows learns they moved (`held-version`)
              (when (not= (:version p) (:version p'))
                (replica/outside-changed! ::held-version))
              p')))))))

(def ^:private snapshot-schema-version 3)

(def HeldEntry
  "One held row as the snapshot carries it: the row the board draws, what a refresh compares
   it by, and what the passes answer from."
  [:map
   [:row :map]
   [:sessions [:set :string]]
   [:settled? :boolean]
   [:at-rest? :boolean]
   [:gate [:maybe :map]]
   [:wind [:maybe :map]]
   [:reads :map]])

(def HeldSnapshot
  "A project's held rows as `write-snapshot!` writes them. Nothing in it is a record: every part
   is recomputed from the record files when it is missing, malformed or from another revision."
  [:map
   [:format [:= :held-rows]]
   [:schema [:= snapshot-schema-version]]
   [:revision :string]
   [:project :string]
   [:held [:map
           [:order [:vector :string]]
           [:live [:set :string]]
           [:entries [:map-of :string HeldEntry]]]]])

(def ^:private valid-snapshot? (m/validator HeldSnapshot))

(def ^:private source-revision
  ;; Read once per process: the source a process runs cannot change under it.
  (delay
    (let [root (fs/path (core/loaded-root) "src")
          md   (java.security.MessageDigest/getInstance "SHA-256")]
      (doseq [f (sort (map str (fs/glob root "**.clj")))]
        (.update md (.getBytes (str (fs/relativize root f) "\n") "UTF-8"))
        (.update md ^bytes (fs/read-all-bytes f)))
      (apply str (map #(format "%02x" %) (.digest md))))))

(defn- snapshot-path
  "Where `project`'s snapshot lives: under the nido home's cache/, outside every workstream
   directory, so writing it never moves a stamp. Deleting it costs one cold build."
  [project]
  (fs/path (core/nido-root) "cache" (name project) "held-rows.transit.json"))

(def ^:private snapshot-keys [:order :live :entries])

(defn- write-snapshot!
  "Write `p`, `project`'s held value, as its snapshot: the rows as they were last computed.
   Written whole to a temporary file and renamed into place, so a
   reader sees one snapshot or the previous one, never a torn one. Answers whether it was
   written; a value transit cannot carry is a snapshot not written, never an error."
  [project p]
  (try
    (let [path (snapshot-path project)
          tmp  (fs/path (fs/parent path) (str ".held-rows." (System/nanoTime) ".tmp"))]
      (fs/create-dirs (fs/parent path))
      (with-open [out (java.io.FileOutputStream. (str tmp))]
        (transit/write (transit/writer out :json)
                       {:format   :held-rows
                        :schema   snapshot-schema-version
                        :revision @source-revision
                        :project  (name project)
                        :held     (select-keys p snapshot-keys)}))
      (fs/move tmp path {:replace-existing true :atomic-move true})
      true)
    (catch Throwable _ false)))

(defn- read-snapshot
  "`project`'s held value seeded from its snapshot, or nil when there is none usable: one
   that does not parse, does not conform to `HeldSnapshot`, or was written by another nido
   source revision is discarded whole. A seeded row is kept until a refresh that reaches it
   finds something it read moved."
  [project]
  (let [path (snapshot-path project)]
    (when (fs/exists? path)
      (let [snap (try (with-open [in (java.io.FileInputStream. (str path))]
                        (transit/read (transit/reader in :json)))
                      (catch Throwable _ nil))]
        (if (and (valid-snapshot? snap)
                 (= (name project) (:project snap))
                 (= @source-revision (:revision snap)))
          (index-project project (:held snap))
          (do (try (fs/delete-if-exists path) (catch Throwable _ nil))
              nil))))))

(replica/outside! ::held-version
  (fn [pname] (:version (get-in @model [:projects pname]))))

(defn- noted
  "`p`, the held value for `project` (nil while it is not built), noted in the trace of a render
   reading it as its version (`::held-version`): every change to what a render shows of it moves
   that (`swap-project!`), so a render that read it is touched when one does."
  [project p]
  ;; nil too: a render drawn while the rows are still being built is touched by the build
  (replica/saw! [::held-version (name project)] (:version p))
  p)

(defn- held-value
  "The held value for `project` as it is — nil when this process holds nothing or has not built
   it yet. Builds nothing and takes no lock: what a render reads."
  [project]
  (noted project (get-in @model [:projects (name project)])))

(defn- held-project
  "The held value for `project`, seeding it from its snapshot or else building it — one full
   read — under its lock, when this process holds and has neither; nil when this process
   holds nothing."
  [project]
  (when-let [m @model]
    (noted project
           (or (get-in m [:projects (name project)])
               (swap-project! project (fn [pr p] (or p (read-snapshot pr) (refresh-project pr nil :list))))))))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  holding?
  "Whether this process holds its rows (`hold!`)."
  []
  (some? @model))

(defn ^{:malli/schema [:=> [:cat :project/id] :boolean]}
  held?
  "Whether this process holds `project`'s rows yet. False until their first build has
   finished — a full read when no usable snapshot seeds it, as after every upgrade, which
   for a project of thousands of workstreams takes a minute. The sweep makes that build
   on its own thread, so a render that must not wait asks this before it reads the rows."
  [project]
  (some? (held-value project)))

(defn ^{:malli/schema [:=> [:cat [:? :project/id]] :any]}
  refresh-list!
  "The list refresh, for `project` or every registered project: what the feed makes after a
   catch-up and the TUI board makes before it renders; no dashboard render makes it. Reaches
   every workstream not at rest and any workstream new to the core, and recomputes the ones where something they read moved. At rest is settled history and finished review-loop
   analyses; only the sweep reaches those. A no-op when this process does not hold `project`'s
   rows yet: their first build is the sweep's, and it reads every workstream as it is then.

   A core that cannot be reached leaves the held rows as they were: it is down for seconds on
   every landing while a release swaps, and a surface refreshing then renders what it last read
   rather than failing."
  ;; A project that cannot be read keeps the rows it had, as `all-gates` and `all-grouped` skip
  ;; it: one unreadable project must not cost every other project's board.
  ([] (doseq [[pname _] (project/list-projects)]
        (try (refresh-list! pname) (catch Throwable _ nil))))
  ([project]
   (when (held? project)
     (try
       (swap-project! project (fn [pr p] (refresh-project pr p :list)))
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :unreachable (:core (ex-data e))) (throw e))))
     nil)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  refresh-selected!
  "The selection refresh: that workstream's row alone, against its own sessions; every other
   row stays as held. The feed makes one for each workstream a core commit changes, and a
   dashboard POST that acted on a workstream makes one of it; no render does. A no-op when this
   process does not hold `project`'s rows yet: their first build is the sweep's, made on its
   thread, so no feed delivery or POST waits on it."
  [project ws-id]
  (when (held? project)
    (swap-project! project (fn [pr p] (refresh-one pr p ws-id)))
    nil))

(defn- install-over
  "A sweep run's reading `run` of one keyed part of a project's held value, installed over `cur`,
   the part as held now: each of `ks` that no refresh re-read after the run's own read
   (`newer?` false) takes the run's value — dropped when the run has none — and each that one
   did keeps `cur`'s, whatever it found. The one rule every part of a sweep's install follows:
   the rows and each session name's liveness."
  [newer? ks run cur]
  (reduce (fn [m k]
            (if (newer? k)
              m
              (if-let [[_ v] (find run k)] (assoc m k v) (dissoc m k))))
          cur ks))

(defn- sweep-project!
  "The sweep's refresh of `project`, read outside the project's lock so no render waits on it,
   then installed under it. Whatever a refresh re-read after the run read it — a row or a
   session's liveness — keeps that refresh's reading (`read-seq`); the run's stands for
   everything else (`install-over`). A project not yet built is built under the lock, as a
   render's first read would."
  [project]
  (let [pname (name project)
        p0    (get-in @model [:projects pname])]
    (if (nil? p0)
      (held-project project)
      (let [p1 (refresh-project project p0 :sweep)
            at (get-in p1 [:read :live])]
        (swap-project! project
                       (fn [pr cur]
                         (if (identical? cur p0)
                           p1
                           (let [ks      (fn [& ms] (into #{} (mapcat keys) ms))
                                 by-name (fn [p] (zipmap (:live p) (repeat true)))
                                 newer?  (fn [kind] (fn [k] (> (read-at cur [kind k]) at)))]
                             (index-project
                              pr (assoc cur
                                        ;; what the run found new is last, as a refresh adds it
                                        :order   (into (vec (:order cur)) (remove (set (:order cur))) (:order p1))
                                        :entries (install-over (newer? :entry) (ks (:entries p0) (:entries p1))
                                                               (:entries p1) (:entries cur))
                                        :live    (set (keys (install-over (newer? :session)
                                                                          (ks (by-name p1) (by-name cur))
                                                                          (by-name p1) (by-name cur))))
                                        :read    (merge-with max (:read cur) (:read p1))))))))))))

(defn- persist!
  "Write `project`'s snapshot when its rows moved since this process last wrote it — the
   sweep's, after each run, so a process starting next seeds from rows at most one run old."
  [project]
  (let [pname (name project)
        p     (get-in @model [:projects pname])]
    (when (and p (not= (:version p) (get-in @model [:written pname])))
      (when (write-snapshot! pname p)
        (swap! model #(when % (assoc-in % [:written pname] (:version p))))))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  sweep!
  "One run of the sweep: every project refreshed as `refresh-project` :sweep says, then the
   held casualty reading recomputed whole."
  []
  (doseq [[pname _] (project/list-projects)]
    (try (sweep-project! pname)
         (persist! pname)
         (catch Throwable t
           (binding [*out* *err*] (println "[nido] sweep of" (name pname) "failed:" (ex-message t))))))
  (let [u (try (owed-revivals) (catch Throwable _ nil))]
    (when u (swap! model #(when % (assoc % :casualties u))))))

(defn- refresh-moved-session!
  "What a commit to stream `k` asks when `k` is a Session: its project's liveness read again
   (`refresh-liveness!`), off the feed's thread. Told by `on-commit!`, which names every stream;
   `wcore/follow!` names only the workstreams a commit moves."
  [k]
  (when (core-client/session-key? k)
    (when-let [p (core-client/key-project k)]
      (future (refresh-liveness! p))))
  nil)

(defn ^{:malli/schema [:=> [:cat [:? :map]] :any]}
  hold!
  "Make this process hold its rows, and start the sweep and the feed that keep them. Idempotent.
   Every board reading answers from what is held from now on; a surface that acts decides when
   to refresh (`refresh-list!`, `refresh-selected!`). The first build runs on the sweep's thread
   — seeded from each project's snapshot when it has a usable one (`read-snapshot`) — and a
   render that must not wait for it asks `held?` first (`all-grouped` does). `{:sweep? false}` holds with no sweep running, for
   a caller that drives `sweep!` itself — a test."
  ([] (hold! {}))
  ([{:keys [sweep?] :or {sweep? true}}]
   (let [held {:projects {} :hold (Object.)}]
     ;; Coordination arrives on the core's feed: each workstream a commit changed is refreshed as
     ;; it lands, so what is held never waits for the sweep to show an ask or a closure.
     (when (and (compare-and-set! model nil held) sweep?)
       (on-commit! ::session-liveness refresh-moved-session!)
       (wcore/follow! {:on-change    (fn [k]
                                       (when-let [[p ws] (wcore/split-key k)]
                                         (when (some #(= p (name (key %))) (project/list-projects))
                                           (refresh-selected! p ws))))
                       ;; A catch-up is applied whole and then refreshes once, off the feed's
                       ;; thread so live messages keep arriving: every row a build read before
                       ;; the mirror held its workstream is recomputed by its stamp.
                       :on-caught-up #(future (refresh-list!))}))
     (when (and (identical? @model held) sweep?)
       ;; The thread belongs to this hold: it ends once the model is no longer the one it
       ;; started with, so a release followed by a new hold never leaves two sweeps running.
       (let [mine? #(identical? (:hold @model) (:hold held))
             t     (Thread. ^Runnable
                            (fn []
                              (loop []
                                (when (mine?)
                                  (let [t0 (System/currentTimeMillis)]
                                    (sweep!)
                                    (Thread/sleep (long (max 0 (- sweep-period-ms (- (System/currentTimeMillis) t0)))))
                                    (recur)))))
                            "nido-held-rows-sweep")]
         (.setDaemon t true)
         (.start t))))
   nil))

(defn ^{:malli/schema [:=> [:cat] :any]}
  release!
  "Stop holding: drop every held row and let the sweep end. Readings read the disk again."
  []
  (reset! model nil)
  nil)

(defn ^{:malli/schema [:=> [:cat] :Unsettled]}
  shown-revivals
  "`owed-revivals` as a render shows it: the held copy while this process holds, which the sweep
   replaces; computed directly otherwise. A render that finds none held yet computes one and holds
   it only where a sweep has not held a reading meanwhile, so an older reading never replaces a
   newer. The daemon's attention notifier and the revive command call `owed-revivals` and never
   read this."
  []
  (if-let [m @model]
    (or (:casualties m)
        (let [u (owed-revivals)
              m (swap! model #(cond-> % (and % (nil? (:casualties %))) (assoc :casualties u)))]
          (or (:casualties m) u)))
    (owed-revivals)))

(defn ^{:malli/schema [:=> [:cat :project/id] [:maybe :string]]}
  newest-workstream
  "The id of `project`'s newest minted workstream the core holds — the greatest `ws-<day>-…` id —
   or nil when it holds none. Throws when the core is unreachable."
  [project]
  (->> (core-client/value! (core-client/workstreams) :workstreams)
       (keep #(when-let [[p id] (core-client/split-key %)]
                (when (and (= p (name project)) (str/starts-with? id "ws-")) id)))
       sort last))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  refused-sessions
  "Every unit session whose destroy session-lifecycle refused, because its working copy is not the
   session's own to remove, on any workstream or run of any project — closed and discarded ones
   above all, which no other read shows: [{:project :ws :run? :unit :path :detail :why-kept :closed? :discarded?}],
   by project and workstream. A refusal is terminal, so one is listed for as long as it reads
   refused; a run's lists its run id as :ws and carries :run? true. Read off the core's own
   records, never the project registry, so a project removed from it keeps its refusals listed:
   the core's keys name every project it holds a workstream or run of, and each project's
   summaries and runs are read from there, each through the replica (`replica/derived`), so a page
   showing them is told when one moves; a read that fails throws, so a surface says it could not
   read rather than that nothing was refused."
  []
  (vec (for [pname (->> (core-client/value! (core-client/workstreams) :workstreams)
                        (keep #(when (or (core-client/workstream-key? %) (core-client/unit-of-work-key? %))
                                 (core-client/key-project %)))
                        distinct sort)
             [ws run? sm] (concat
                           (for [[k sm] (sort-by key (replica/derived (str pname "/")
                                                                      #(core-client/value! (core-client/summaries pname) :summaries)))]
                             [(or (second (core-client/split-key k)) k) false sm])
                           (for [{:keys [id] :as sm} (sort-by :id (records/runs pname))]
                             [id true sm]))
             {:keys [unit cwd detail why-kept]} (:refused-sessions sm)]
         {:project    (name pname)
          :ws         ws
          :run?       run?
          :unit       unit
          :path       cwd
          :detail     detail
          :why-kept   why-kept
          :closed?    (boolean (:closed? sm))
          :discarded? (boolean (:discarded? sm))})))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  flaky-tests
  "Every test that passed only when run again on a landing of a registered project, as
   `landings-view/flaky` answers it with its :project, the most recently seen first. A read that
   fails throws, so a surface says it could not read rather than that none was."
  []
  (->> (for [[pname _] (config/read-projects)
             t (landings-view/flaky (keyword (name pname)) 0)]
         (assoc t :project (name pname)))
       (sort-by (comp str :at first :landings) #(compare %2 %1))
       vec))

(def ^:private canonical-default-target
  "Fallback when a project hasn't configured a default for the action."
  {:promote :in-progress :new :in-progress})

(defn- project-entry
  "projects.edn entry for `project`, tolerating symbol / keyword / string keys."
  [projects project]
  (or (get projects project)
      (get projects (symbol (name project)))
      (get projects (keyword (name project)))
      (get projects (name project))))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword] :keyword]}
  default-target
  "Default target stage for a `new`/`promote` gesture in `project`. `action` is
   :promote or :new. A value configured under the project's :workstream-defaults
   is honored only when it names a spine stage; otherwise the canonical default."
  [project action]
  (let [configured (get-in (project-entry (config/read-projects) project)
                           [:workstream-defaults action])]
    (if (some #{configured} stages)
      configured
      (canonical-default-target action))))

(declare core-resolve! start-ticket! resolve-ref open-fire!)

(declare drain-act!)

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] :any]}
  set-stage!
  "Move a workstream to `target` stage — the single mutation behind the
   new/promote/done surface verbs. A workstream-less ws-id is a no-op: {:decision
   :no-workstream}. Dispatch:
     :in-progress → the person's start, opening its unit in the core (`core-resolve!` :promote)
     :done        → close it in the core (`core-resolve!` :done); a drain through lane-drain's
                    close, and a slice is refused, since it is done only by landing
     other        → advance the stored stage only (no autonomous leg)
   Returns {:decision <kw>}: :promoted, :done or :advanced, the core's refusal, or
   {:decision :refused :message …} for a slice or a drain whose exit is not observed.

   A person's choice is recorded even when it names the stage already stored — `advance-stage!`
   records every `:person` choice, validated like any other move — because status reads the
   choice off the ledger: a ticket Notion settled since, or one minted at the stage and never
   chosen there, is moved only by an entry, so a choice reported :advanced must be one."
  [project ws-id target]
  (if-let [w (cws/read-ws project ws-id)]
    (case target
      :in-progress (core-resolve! project ws-id :promote nil)
      ;; A slice is done only by landing, and a drain only by lane-drain's close on its observed
      ;; exit — so neither is closed done here on the person's word alone.
      :done        (cond
                     (rdrain/slice? w)
                     {:decision :refused
                      :message  "A slice is done when it lands — land it from the drains page."}
                     (rdrain/drain? w)
                     (let [{:keys [refused]} (drain-act! project ws-id :close nil)]
                       (if refused {:decision :refused :message refused} {:decision :done}))
                     :else
                     (core-resolve! project ws-id :done nil))
      (do (cws/advance-stage! project ws-id target :person)
          {:decision :advanced}))
    {:decision :no-workstream}))

(defn- or-refused
  "{:decision `decision`} once `act` ran, or why the core refused it."
  [act decision]
  (try (act)
       {:decision decision}
       (catch clojure.lang.ExceptionInfo e
         (if (= :core-refused (:reason (ex-data e)))
           {:decision :core-refused :because (:because (ex-data e))}
           (throw e)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  dismiss!
  "Take a workstream off the triage radar (`cws/dismiss!`): closed in the core, whatever runs on it
   stopped, and settled :dismissed — which frees its trigger's in-flight slot, removes it from the
   queue and is what makes its ticket read :dismissed, so auto-re-triage skips it.

   Returns {:decision :dismissed}, {:decision :core-refused :because why} with nothing written when
   the core refuses, or {:decision :no-workstream} for a workstream-less ws-id."
  [project ws-id]
  (if (cws/read-ws project ws-id)
    (or-refused #(cws/dismiss! project ws-id) :dismissed)
    {:decision :no-workstream}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  restore!
  "Undo a dismiss (`cws/restore!`): reopen the workstream in the core and on its ledger, by a
   person; one the core refuses is {:decision :core-refused :because why}, nothing written. It wakes
   no conductor. The reopen is what returns its ticket to
   triage — nothing recorded before the dismissal counts toward the ticket's status any more
   (`standing/restored-at`), so the auto-triage gate treats it as never triaged and the row lands
   in the triage queue. Dismiss gives the triage session up, so the
   verdict it left is deliberately not revived: it would name a conversation that no longer
   exists.

   Reopens at :triaging, which names no board stage, so the reopen chooses none and the row's band
   comes from where its ledger places it.

   A ws-id with no workstream has nothing to restore: {:decision :no-workstream}.

   A workstream closed :between-phases is refused, {:decision :between-phases}: it was never
   dismissed, and reopening it would start its next phase with no gate asserted. Its ways back
   are a findings round and advance-phase!."
  [project ws-id]
  (if-let [w (cws/read-ws project ws-id)]
    (if (= :between-phases (:outcome (cws/closure w)))
      {:decision :between-phases}
      (or-refused #(cws/restore! project ws-id) :restored))
    {:decision :no-workstream}))

(declare core-decision)

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :map]]}
  closed-with-asks
  "Every workstream of `project` the core holds closed with an ask still open on it — one closed
   before a close settled its asks — as {:ws-id :label :questions}, by id. One its ledger holds
   closed :between-phases is marked :between-phases?: its next phase is still to come."
  [project]
  (->> (wcore/closed-asking project)
       (mapv (fn [[ws-id asks]]
               (let [w (cws/read-ws project ws-id)]
                 (cond-> {:ws-id ws-id :label (or (some-> w (wsv/label nil) str not-empty) ws-id)
                          :questions (mapv #(get-in % [:content :question]) asks)}
                   (= :between-phases (:outcome (some-> w cws/closure))) (assoc :between-phases? true)))))
       (sort-by :ws-id) vec))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  settle-closed!
  "Settle what is still open on workstream `ws-id`, which the core holds closed: every open ask
   withdrawn and every turn waiting on one ended, answered by nobody and waking nobody. Closes
   nothing: {:decision :core-refused :because why} for one open again, or with nothing left."
  [project ws-id]
  (core-decision (wcore/act! project ws-id {:command :close-workstream :settle-only? true}) :settled))

(defn- slack-ref-of
  "The workstream's :slack-message external-ref map, or nil."
  [w]
  (some #(when (= :slack-message (:adapter %)) %) (:external-refs w)))

(def ^:private slack-ticket-owner
  "Who a Slack-born ticket is handed to: its Ball Holder, and who a doubt is put to."
  :jaap)

(def ^:private engineering-notes
  "The toggle an accepted proposal's technical analysis goes into. The QA-brief step folds a
   page's engineering record into a toggle of this title too, so both writers share one."
  "Engineering notes & history")

(defn- slack-thread
  "{:slack-id :channel :ts} of the thread the workstream's Slack ref names — its message, its
   thread or, for a ticket proposed from a thread, that thread — or nil. :ts is the thread's root,
   which is what a reply is threaded under."
  [w]
  (let [slack-id (:id (slack-ref-of w))]
    (when-let [{:keys [channel ts]} (slack/parse-id slack-id)]
      {:slack-id slack-id :channel channel :ts ts})))

(defn- post-in-thread!
  "Post `text` as a reply in the Slack thread. Returns true on {:ok true}; never throws —
   a Slack write acknowledges work and must not fail it."
  [{:keys [channel ts]} text]
  (boolean (:ok (try (slack/post-message channel (slack/keychain-token)
                                         {:text text :thread-ts ts})
                     (catch Throwable _ nil)))))

(defn- link-filed!
  "Post the filed page's URL in the thread unless the slack-keyed record says it already is,
   recording it once Slack confirms. Returns :posted, :already or :failed; a :failed link is
   posted by the next conclude! or apply!."
  [project {:keys [slack-id] :as thread} url]
  (cond
    (:link-posted-at (tickets/read-meta project slack-id)) :already
    (post-in-thread! thread (str "Ticket filed: " url))
    (do (tickets/mark! project slack-id :link-posted-at (clock/now-iso)) :posted)
    :else :failed))

(defn- catch-up!
  "Ask the core for workstream `ws-id`, so every later read of it in this process sees at least what
   is committed now: a copy that follows the feed may not hold yet what another process has just
   written. Answers the seq of its newest entry, or 0."
  [project ws-id]
  (cws/latest-seq project ws-id))

(defn- one-at-a-time
  "Run `f` with no other `act` — :accept, :conclude or :filing — of workstream `ws-id` running, in
   this process or another, so what `f` reads still holds when it writes. Each act has a lock of its
   own beside the append lock, because `f` appends and a held lock is not taken again; an act that
   runs inside another nests in that order, so no two can wait on each other."
  [project ws-id act f]
  (io/with-file-lock (fs/path (cstate/workstream-dir project ws-id) (str "." (name act) ".lock"))
    (fn []
      (catch-up! project ws-id)
      (f))))

(defn- outcome-unknown?
  "Whether a failed create may still have made the page: the request never got a definite
   answer (:network, which covers a timeout) or Notion failed on its side (:server). An :auth
   or :http error is Notion refusing the request, so nothing was created."
  [error]
  (contains? #{:network :server} error))

(defn- create-once!
  "Create the workstream's one Notion page with `fields` and add it as the :notion ref, guarded
   so no workstream ever gets two: a :filing-started-at mark goes on the slack-keyed record
   BEFORE the create and is cleared only by a definite refusal, so a mark with no :notion ref
   means a create that may have made a page nobody recorded — that refuses rather than risk a
   second one, and a person has to check Notion. The caller has already checked for a ref, under
   the :filing lock (`one-at-a-time`) it still holds, so the check and the mark are one step.
   Returns {:br … :page-id … :url …} or {:error kw [:status n]}."
  [project ws-id slack-id fields]
  (let [record (tickets/read-meta project slack-id)]
    (cond
      (nil? record)               {:error :no-ticket-record}
      (:filing-started-at record) {:error :filing-interrupted}
      :else
      (let [ntok    (notion/keychain-token)
            ds      (notion/resolve-data-source-id (:database (views/load-registry project)) ntok)
            _       (tickets/mark! project slack-id :filing-started-at (clock/now-iso))
            created (notion/create-page! ds ntok fields)]
        (if (:error created)
          (do (when-not (outcome-unknown? (:error created))
                (tickets/unmark! project slack-id :filing-started-at))
              (select-keys created [:error :status]))
          (do (cws/add-ref! project ws-id {:adapter :notion :id (:id created)
                                           :page-id (:page-id created) :url (:url created)})
              {:br (:id created) :page-id (:page-id created) :url (:url created)}))))))

(defn- error-decision
  "A create-once! error as a verb's decision. Carries :status through — an :http error is only
   actionable with the code (a 400 is a payload we built wrong; a 404 a sharing problem)."
  [{:keys [error status]}]
  (cond-> {:decision :error :error error}
    status (assoc :status status)))

(defn- ensure-filed!
  "File `proposal`'s product page for the Slack workstream `w` (at most once — see
   create-once!), unless it is already filed, and make sure its link is in the thread. Filing
   makes the page a ref of the workstream whose unaccepted proposal then holds it
   (tickets/held-by-gate?), so no triage or pickup starts on it before acceptance.
   Returns {:decision :filed|:already-filed :br … :url … :link :posted|:already|:failed} or
   {:decision :error :error kw [:status n]}."
  [project ws-id proposal]
  (one-at-a-time project ws-id :filing
    (fn []
      (let [w     (cws/read-ws project ws-id)
            {:keys [slack-id] :as thread} (slack-thread w)
            filed (wsv/notion-ref w)]
        (cond
          (nil? thread) {:decision :error :error :no-slack-ref}
          filed         {:decision :already-filed :br (:id filed) :url (:url filed)
                         :link (link-filed! project thread (:url filed))}
          :else
          (let [page (create-once! project ws-id slack-id
                       {:title       (:title proposal)
                        :type        (:ticket-type proposal)
                        :priority    (:priority proposal)
                        :status      "Needs verification"
                        :lifecycle   "Development"
                        :app-domain  (:app-domain proposal)
                        :ball-holder (report/owner->user-id slack-ticket-owner)
                        :children    [(notion/callout-block (report/product-page proposal))]})]
            (if (:error page)
              (error-decision page)
              (do (tickets/open! project (:br page) {:notion-page-id (:page-id page) :url (:url page)
                                                      :title (:title proposal) :opened-by :slack-proposal})
                  {:decision :filed :br (:br page) :url (:url page)
                   :link (link-filed! project thread (:url page))}))))))))

(defn- file-legacy-proposal!
  "Accept a proposal written before :product/:doubt existed, as such proposals were accepted
   when written: one page at Not started carrying the gate card, linked in the thread — filed at
   most once, like every Slack page (create-once!)."
  [project ws-id proposal]
  (one-at-a-time project ws-id :filing
    (fn []
      (let [w     (cws/read-ws project ws-id)
            {:keys [slack-id] :as thread} (slack-thread w)
            filed (wsv/notion-ref w)
            page  (cond
                    (nil? thread) {:error :no-slack-ref}
                    filed         {:br (:id filed) :url (:url filed)}
                    :else         (create-once! project ws-id slack-id
                                    {:title       (:title proposal)
                                     :description (report/report->markdown proposal)
                                     :type        (:ticket-type proposal)
                                     :status      "Not started"
                                     :priority    (:priority proposal)}))]
        (if (:error page)
          (error-decision page)
          (do (link-filed! project thread (:url page))
              {:decision :created :br (:br page)}))))))

(defn- thread-workstream?
  "Whether `ws-id` came to exist for a Slack thread: it holds a unit a fire of a :slack-events
   trigger opened. Read off how the workstream came to be, never its ref's text or its newest
   verdict — a once-per-ref fire opens a unit only on a workstream its own fire made."
  [project ws-id]
  (let [opened (set (keep :trigger (cws/units project ws-id)))]
    (boolean (and (seq opened)
                  (some #(and (opened (name (:name %))) (= :slack-events (-> % :source :type)))
                        (triggers/load-for-project project))))))

(defn- apply-proposed!
  "Accept a Slack proposal: make sure its product page is filed, add the technical analysis
   to that page's engineering notes, record the acceptance, and only then claim the ticket and
   start it, as a person's start. The acceptance comes first because a claim is a stage choice, and
   a record appended after a choice moves the work past it (standing/chosen-stage). A failed
   Notion write starts nothing and leaves the gate to retry; a doubt is refused, because
   overriding one means a revised proposal, not an accept.
   Returns {:decision :created :br …} | {:decision :error :error kw}."
  [project ws-id proposal w]
  (cond
    ;; A thread's verdict is a :proposed-tickets; its own workstream files nothing.
    (thread-workstream? project ws-id) {:decision :error :error :wrong-kind}
    (:doubt proposal)          {:decision :error :error :doubted}
    (nil? (:product proposal)) (file-legacy-proposal! project ws-id proposal)
    :else
    (let [filed (ensure-filed! project ws-id proposal)]
      (if (= :error (:decision filed))
        filed
        (let [w'   (cws/read-ws project ws-id)
              page (wsv/notion-ref w')
              res  (notion/append-to-toggle! (:page-id page) engineering-notes
                                             (report/analysis-sections proposal)
                                             (notion/keychain-token))]
          (if (:error res)
            {:decision :error :error (:error res)}
            (do (tickets/complete! project (:slack-id (slack-thread w')))
                (start-ticket! project {:id (:id page) :page-id (:page-id page)
                                        :url (:url page) :title (:title proposal)})
                {:decision :created :br (:id page)})))))))

(declare conclude!)

(defn- ensure-ticket-workstream!
  "The workstream of the ticket proposed under `key` from the thread workstream `w`, brought to
   initialised: found by its ticket-scoped Slack id or minted with it, its ticket record opened,
   and `ticket` appended as its :proposed-ticket — each only where missing, so an interrupted
   fan-out is completed by running it again and never doubled. Returns the workstream."
  [project w {:keys [key ticket]}]
  (let [tid  (slack/ticket-id (:slack-id (slack-thread w)) key)
        ref  {:adapter :slack-message :id tid :title (:title ticket) :url (:source-url ticket)}
        tw   (cws/find-or-mint-by-ref! project tid ref)]
    ;; The ticket-scoped id is minted here alone, so an empty ledger is this fan-out's own birth,
    ;; cut off before its :activated: completed, as every other missing step is.
    (when (zero? (catch-up! project (:id tw)))
      (cws/append-entry! project (:id tw) {:kind :activated}
                         (pr-str {:format :activated :by :nido})))
    (when-not (tickets/read-meta project tid)
      (tickets/open! project tid {:url (:source-url ticket) :title (:title ticket)
                                  :opened-by :slack-thread}))
    (when-not (seq (cws/entries-of project (:id tw) :proposed-ticket))
      (cws/append-entry! project (:id tw) {:kind :proposed-ticket} (pr-str ticket)))
    (cws/read-ws project (:id tw))))

(defn- conclude-thread!
  "Carry out a Slack thread's verdict (`report/ProposedTickets`). A doubt is put to the owner in
   the thread and nothing is minted. Tickets each get a workstream of their own
   (ensure-ticket-workstream!), which is then concluded as any single proposal is — filed for
   verification and linked in the thread — so each is gated, accepted and driven on its own. The
   thread workstream files nothing and is closed once every ticket's workstream is initialised;
   a ticket whose filing failed is retried by its own workstream's gate, not by this one.
   Returns {:decision :doubted} | {:decision :fanned-out :tickets [{:key :ws-id :decision …}]} |
   {:decision :error :error kw}."
  [project ws-id {:keys [doubt tickets]} w]
  (if-let [thread (slack-thread w)]
    (if doubt
      (if (post-in-thread! thread (str (report/slack-mention slack-ticket-owner) " " doubt))
        {:decision :doubted}
        {:decision :error :error :slack-failed})
      ;; One fan-out at a time: finding a ticket's workstream and minting it is one step.
      (one-at-a-time project ws-id :conclude
        (fn []
          (let [results (mapv (fn [t]
                                (let [tw (ensure-ticket-workstream! project w t)]
                                  (merge {:key (:key t) :ws-id (:id tw)}
                                         (select-keys (conclude! project (:id tw))
                                                      [:decision :error :br :url]))))
                              tickets)]
            (cws/close! project ws-id :done nil :nido)
            {:decision :fanned-out :tickets results}))))
    {:decision :error :error :no-slack-ref}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  conclude!
  "Carry the workstream's concluded Slack proposal out before anyone accepts it. A :doubt is
   put to the owner as a thread reply mentioning them, and nothing is filed. A :product is
   filed for verification and linked in the thread (see ensure-filed!); on a workstream already
   filed it only retries a link that failed — once accepted too, when the proposal is no longer
   the latest record. Never starts a drive — that is apply!'s, after a person has read the analysis.
   Returns {:decision :doubted|:filed|:already-filed …} or {:decision :error :error kw}."
  [project ws-id]
  (if-let [w (cws/read-ws project ws-id)]
    (let [proposal (latest-report project ws-id)]
      (cond
        (= :proposed-tickets (:format proposal)) (conclude-thread! project ws-id proposal w)
        (not= :proposed-ticket (:format proposal))
        ;; Accepted: its proposal is no longer the latest record, and its link may still be owed.
        (if-let [filed (when (and (slack-thread w) (seq (cws/entries-of project ws-id :proposed-ticket)))
                         (wsv/notion-ref w))]
          {:decision :already-filed :br (:id filed) :url (:url filed)
           :link (one-at-a-time project ws-id :filing #(link-filed! project (slack-thread w) (:url filed)))}
          {:decision :error :error :no-proposal})
        (thread-workstream? project ws-id)       {:decision :error :error :wrong-kind}
        (:doubt proposal)
        (if-let [thread (slack-thread w)]
          (if (post-in-thread! thread (str (report/slack-mention slack-ticket-owner) " "
                                           (:doubt proposal)))
            {:decision :doubted}
            {:decision :error :error :slack-failed})
          {:decision :error :error :no-slack-ref})
        (:product proposal) (ensure-filed! project ws-id proposal)
        :else               {:decision :error :error :no-conclusion}))
    {:decision :error :error :no-workstream}))

(defn- triage-notion-props
  "Notion :properties map for a routed :triage-report. Ball Holder replaces; App Domain
   unions `current-domains` (the page's existing multi_select names) with the routed one.
   Deep (`:notion-writes` present) adds Type/Effort/Status/Title; Effort is skipped when
   :squirrel (not a real select option)."
  [{:keys [routing notion-writes]} current-domains]
  (let [domains (->> (conj (vec current-domains) (:app-domain routing))
                     (remove nil?) distinct (mapv (fn [n] {:name n})))]
    (cond-> {"Ball Holder" {:people [{:id (report/owner->user-id (:owner routing))}]}
             "App Domain"  {:multi_select domains}}
      notion-writes
      (into (cond-> {}
              (:type notion-writes)
              (assoc "Type" {:select {:name (:type notion-writes)}})
              (and (:effort notion-writes) (not= :squirrel (:effort notion-writes)))
              (assoc "Effort" {:select {:name (name (:effort notion-writes))}})
              (:status-transition notion-writes)
              (assoc "Status" {:status {:name (second (:status-transition notion-writes))}})
              (:title notion-writes)
              (assoc "Task result" {:title [{:text {:content (:title notion-writes)}}]}))))))

(defn- our-callout?
  "True when `block` is our enriched callout carrying `marker`."
  [block marker]
  (and (= "callout" (:type block))
       (some #(str/includes? (or (get-in % [:text :content]) "") marker)
             (get-in block [:callout :rich_text]))))

(defn- prepend-enriched-callout!
  "Best-effort deep enrichment: delete our prior callout (idempotency), prepend a fresh
   one, verify it landed at the top. Returns :ok | :warn. Never throws.

   The callout body is split into capped rich_text runs — a single run over 2000
   chars 400s the request, and since this leg is best-effort that failure showed
   up only as a :warn, silently dropping the enrichment on the longest (i.e. most
   valuable) reports."
  [page-id br desc token]
  (try
    (let [marker (str "🤖 Enriched (triage " br ")")
          block  {:object "block" :type "callout"
                  :callout {:icon {:type "emoji" :emoji "🤖"}
                            :rich_text (notion/rich-text-runs (str marker "\n" desc))}}
          first0 (-> (notion/retrieve-block-children page-id token {}) :results first)]
      (when (and first0 (our-callout? first0 marker))
        (notion/delete-block! (:id first0) token))
      (if (:error (notion/prepend-block-children! page-id [block] token))
        :warn
        (if (our-callout? (-> (notion/retrieve-block-children page-id token {}) :results first) marker)
          :ok :warn)))
    (catch Throwable _ :warn)))

(defn- apply-routed!
  "Execute a routed :triage-report's Notion writes, then complete the record. Property
   writes gate completion; the deep callout is best-effort. Returns {:decision :applied
   [:callout :warn]} on success, {:decision :notion-failed :error <kw>} otherwise."
  [project _ws-id report w]
  (let [page-id (:page-id (wsv/notion-ref w))
        br      (:id (wsv/ledger-ref w))
        token   (notion/keychain-token)]
    (cond
      (nil? token)          {:decision :notion-failed :error :no-token}
      (str/blank? page-id)  {:decision :notion-failed :error :no-page-id}
      :else
      (let [page (notion/retrieve-page page-id token)]
        (if (:error page)
          ;; Can't read the current App Domain tags, so we can't honor "additive, never
          ;; clobber" — fail closed and leave the ticket parked for retry rather than
          ;; write with incomplete data (a start's Participants write in nido.coordinator.lane.start
          ;; keeps the same additive contract).
          {:decision :notion-failed :error (:error page)}
          (let [current (keep :name (get-in page [:properties (keyword "App Domain") :multi_select]))
                res     (notion/update-page-properties! page-id (triage-notion-props report current) token)]
            (if (:error res)
              {:decision :notion-failed :error (:error res)}
              (let [callout (when-let [desc (get-in report [:notion-writes :description-prepend])]
                              (prepend-enriched-callout! page-id br desc token))]
                (when br
                  (try (facets/refresh-for-ticket! project br) (catch Throwable _ nil)))
                (cond-> {:decision :applied}
                  (= :warn callout) (assoc :callout :warn))))))))))

(def ^:private deferred-size-note
  "The sentence an acceptance leaves on the Notion page when no size lands.

   It is what keeps the seam visible. `:squirrel` is not a value the Effort select
   holds, so triage-notion-props writes no Effort at all and the page keeps the
   size it already carried — which reads exactly like a size nobody got round to
   setting. This says the size is open on purpose.

   It is about the SIZE and names no branch, because both ways of reaching it are
   the same fact about the ticket: nobody deferred, and a chosen branch that defers
   its own size, both leave the sizing to the design record."
  "Effort left open at triage — the size follows from the design.")

(def ^:private effort-order
  "Concrete sizes, smallest first — what `largest` compares by."
  [:XS :S :M :L :XL])

(defn- size-note
  "The sentence an acceptance adds when the chosen fixes differ in size: the Effort written is
   the largest of them, and these are all their sizes. Names no branch, for the reason
   `deferred-size-note` names none."
  [efforts]
  (str "Effort is the largest of the chosen fixes (" (str/join ", " (map report/effort-label efforts)) ")."))

(defn- add-note [report note]
  (update-in report [:notion-writes :description-prepend]
             (fn [d] (str (when-not (str/blank? d) (str d "\n\n")) note))))

(defn- accepted-report
  "`report` as the acceptance makes it — the ONE route by which a human's choices
   reach Notion.

   The chosen `directions` (one per answered question; open questions contribute
   nothing) decide the size, and that is the whole of what a choice changes here.
   WHICH branches were taken is the decision itself and lives in the acceptance
   entry; writing their labels into the callout too would put them in a second
   durable place nothing afterwards can correct.

   The Effort is the largest concrete size among the chosen fixes, because the
   ticket has to hold all of them. When the chosen sizes differ the callout says so
   and lists them. When every chosen fix defers its size, or none was chosen and the
   report itself defers it, no Effort lands and the page says the size is open on
   purpose. With none chosen, the report's own size is the one written.

   A report with no `:notion-writes` is returned untouched — there is nothing for
   either half to land on."
  [report directions]
  (if-not (:notion-writes report)
    report
    (let [chosen   (keep :effort directions)
          concrete (filter (set effort-order) chosen)
          largest  (when (seq concrete) (apply max-key #(.indexOf ^java.util.List effort-order %) concrete))
          effort   (cond largest      largest
                         (seq chosen) :squirrel
                         :else        (get-in report [:notion-writes :effort]))]
      ;; A deferred size replaces the report's own too: every chosen fix left it open.
      (cond-> (cond-> (assoc-in report [:notion-writes :effort] effort)
                (= :squirrel effort) (add-note deferred-size-note))
        (< 1 (count (distinct chosen))) (add-note (size-note chosen))))))

(defn- execute-report!
  "Write `report` out and finalize the ticket. Three paths:

   • Slack proposal (`:proposed-ticket`) → file its page if conclude! has not, add the
     technical analysis, start the drive (apply-proposed!). Returns {:decision :created …}
     | {:decision :error …}.
   • Routed Notion triage (`:triage-report` with :routing, on a :notion-backed ws) →
     execute the routing outcome to Notion (apply-routed!): Ball Holder + App Domain,
     deep properties, deep callout. Returns {:decision :applied [:callout :warn]} or
     {:decision :notion-failed :error <kw>} (ticket left parked to retry).
   • Legacy / Slack-triage (any other report, or a ref-less ws) → finalize the ticket
     :triaged/:applied nido-side only. Returns {:decision :applied}."
  [project ws-id report w]
  (cond
    (= :proposed-ticket (:format report))
    (apply-proposed! project ws-id report w)

    ;; A thread's verdict is never accepted on the thread: a doubt is overridden by a Reply, and
    ;; tickets are carried out by the fan-out, each then accepted on its own workstream.
    (= :proposed-tickets (:format report))
    (if (:doubt report)
      {:decision :error :error :doubted}
      (conclude-thread! project ws-id report w))

    (and (= :triage-report (:format report)) (:routing report) (wsv/notion-ref w))
    (apply-routed! project ws-id report w)

    :else
    (do
      (when-let [br (:id (wsv/ledger-ref w))]
        (try (facets/refresh-for-ticket! project br)
             (catch Throwable _ nil)))
      {:decision :applied})))

(defn- answers-for
  "The acceptance's answers for `report`'s questions given `letters` — one letter or nil per
   question, in order — or nil when they do not answer this report: a different count, or a letter
   that names no direction of its question. nil `letters` leave every question open."
  [report letters]
  (let [qs      (report/triage-questions report)
        letters (if (nil? letters) (repeat (count qs) nil) letters)]
    (when (= (count qs) (count letters))
      (reduce (fn [acc [{:keys [question directions]} l]]
                (let [i (when-not (str/blank? l) (.indexOf ^java.util.List report/option-letters (str/upper-case l)))
                      d (when (and i (<= 0 i)) (get (vec directions) i))]
                  (if (and (not (str/blank? l)) (nil? d))
                    (reduced nil)
                    (conj acc (cond-> {}
                                (not (str/blank? question)) (assoc :question question)
                                d (assoc :direction {:letter (report/option-letter i)
                                                     :label  (:label d)
                                                     :shape  (:shape d)
                                                     :effort (:effort d)}))))))
              [] (map vector qs letters)))))

(defn- accept-now!
  "`accept!`, its caller holding the workstream's :accept lock.

   Execute the report the gate answers (`gate-report`) — the verdict a person owes an acceptance,
   whatever was appended after it, else the latest — and record that a human accepted it.

   `at-seq`, when given, is the ledger position the click was rendered at, and the
   acceptance is refused unless that is still the report the gate answers.
   `letters` is one direction letter or nil per question of that report, in order —
   nil altogether for an acceptance that answers none (Defer, the CLI).

   Shared by both of apply!'s arities, which differ only in `checked?` — see there
   for why the two writes happen in the order they do."
  [project ws-id at-seq letters checked?]
  (if-let [w (cws/read-ws project ws-id)]
    (let [report  (gate-report project ws-id)
          ;; Resolved against the CURRENT report, never against what the browser
          ;; was showing — the same discipline choose-option! holds, and for the
          ;; same reason: the ledger decides what each letter meant, and the
          ;; position decides whether those questions are still being asked.
          answers (answers-for report letters)]
      (cond
        ;; Equality, not presence: a click that carried NO position is stale
        ;; against a ledger that holds a positioned report, and is not stale
        ;; against one that holds none — an intake-text fallback has no :seq, and
        ;; a ledger with nothing in it cannot have moved past what was on screen.
        (and checked? (not= at-seq (:seq report))) {:decision :triage-stale}
        (nil? answers)                             {:decision :triage-stale}
        ;; A second click on a report already accepted answers a question nobody is asking any
        ;; more, and would carry the verdict out again. The CLI path is not a click and stays
        ;; repeatable; a failed write records no acceptance, so its retry is not refused here.
        (and checked?
             (let [v (standing/verdict project ws-id w)]
               (and (:accepted? v) (= (:seq v) (:seq report)))))
        {:decision :triage-stale}

        :else
        (let [chosen  (keep :direction answers)
              outcome (execute-report! project ws-id (accepted-report report chosen) w)]
          ;; Only what landed is recorded. :notion-failed and :error leave the
          ;; gate exactly as they found it, which is what keeps the click
          ;; repeatable. An acceptance cites the report it accepted; on an empty
          ;; ledger the workstream's only content is its intake text
          ;; (latest-report's fallback), which has no :seq, and the acceptance
          ;; cites nothing — the ticket accepted as reported. One already standing
          ;; is not recorded twice: a Slack accept records its own before it
          ;; claims the drive (apply-proposed!).
          (when (and (contains? #{:applied :created} (:decision outcome))
                     (not (:accepted? (standing/verdict project ws-id (cws/read-ws project ws-id)))))
            (cws/append-entry!
             project ws-id {:kind :triage-accepted}
             (pr-str (cond-> {:format :triage-accepted}
                       (int? (:seq report)) (assoc :triage-seq (:seq report))
                       (seq answers)        (assoc :answers answers)))))
          outcome)))
    {:decision :applied}))

(defn- accept!
  "Accept workstream `ws-id`'s verdict (`accept-now!`), one acceptance at a time: a second click
   made while the first is being carried out reads the acceptance the first recorded."
  [project ws-id at-seq letters checked?]
  ;; Only a workstream there is gets a lock: taking one makes the directory it lies in.
  (if (cws/read-ws project ws-id)
    (one-at-a-time project ws-id :accept #(accept-now! project ws-id at-seq letters checked?))
    {:decision :applied}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:? :map]] :any]}
  apply!
  "ACCEPT a triage verdict — execute it, then record that a human accepted it.
   Resumes nobody: the verdict is already written and nido is what carries it out.

   `opts` is what a GATE click carries and a CLI apply does not:

     :at-seq  — the ledger position the button was rendered at. This arity
                CHECKS it: anything but the report the gate answers
                (`gate-report`) — a stale position,
                or none where the ledger holds one — is refused
                ({:decision :triage-stale}) and nothing is written, as is a
                click on a report whose acceptance already stands. The
                two-argument arity is the CLI path and checks nothing: the agent
                executing its own verdict inside its own turn has no
                render-and-click gap for a position to guard.
     :answers — one direction letter, or nil for a question left open, per
                question of that report, in order. Absent leaves every question
                open, which is what Defer decision sends. A count that is not the
                report's question count, or a letter naming no direction of its
                question, is refused as stale, writing nothing.

   The acceptance is appended AFTER the write, which is the opposite order to
   choose-option!. The difference is what the second write IS. A resume is a
   notification the decision stands without, so the record goes first there. The
   Notion write is the decision being CARRIED OUT, it can fail, and a failed apply
   leaves the ticket parked to retry — so appending first would make the
   acceptance the ledger's latest entry and the position check above would then
   refuse the very retry that contract promises.

   The daemon's sweep settles the now-resolved parked session."
  ([project ws-id] (accept! project ws-id nil nil false))
  ([project ws-id {:keys [at-seq answers]}]
   (accept! project ws-id at-seq answers true)))

(defn- tell-phase-opened!
  "Tell workstream `ws-id`'s conductor which phase its newest :phase-gate opened, while that phase
   has not landed: a notice keyed by the gate's entry, so a core that already holds it, or has the
   workstream closed, is asked nothing. Answers {:opened <claim> :phase n :of m} when this call told
   it, else nil. Throws when the core did not take it."
  [project ws-id]
  (let [entries (:entries (cws/read-ws project ws-id))
        gate    (last (sort-by :seq (filter #(= :phase-gate (:kind %)) entries)))
        p       (when gate (phase/progress (standing/governing-design project ws-id) entries))
        st      (when (and p (not (:landed? p))) (wcore/state project ws-id))
        k       (str "phase-opened/" (:seq gate))]
    (when (and st (not (:closed? st)) (not (contains? (:notices st) k)))
      (let [o (wcore/act! project ws-id
                          {:command :post-notice
                           :notice  k
                           :text    (str "The person asserted the gate: phase " (:current p) " of " (:of p)
                                         " is open — " (:opens gate) ". Its implementation is owed.")})]
        ;; :notice-exists is another pass having told it meanwhile.
        (when-not (or (wcore/admitted? o) (= :notice-exists (get-in o [:refused :reason])))
          (throw (ex-info (str "the core did not take the notice: " (pr-str (or (:refused o) (:error o))))
                          {:ws-id ws-id :outcome o})))
        {:opened (:opens gate) :phase (:current p) :of (:of p)}))))

(defn- try-tell-phase-opened!
  "`tell-phase-opened!`, a failure said rather than thrown and answered nil: the gate stands without
   its notice, and the next `renewal-wakes!` pass, or a second press, posts it."
  [project ws-id]
  (try (tell-phase-opened! project ws-id)
       (catch Exception e
         (println "nido: the notice of the phase opened on" (str (name project) "/" ws-id)
                  "was not posted yet —" (ex-message e)))))

(defn- tell-conductor!
  "Post `text` to `ws-id`'s conductor as nido's notice `id`, which wakes it. Nil once the core holds
   it, else why it does not. The core keeps an id once for the workstream's life, so `id` names the
   event and nothing later. A post the core gave no answer is asked once more under the same key,
   which posts it once however the first ended."
  [project ws-id id text]
  (let [k    (str "notice/" (name project) "/" ws-id "/" id "@" (random-uuid))
        ask! #(wcore/act! project ws-id {:command :post-notice :notice id :text text} {:key k})
        o    (ask!)
        o    (if (contains? o :error) (ask!) o)]
    (when-not (or (wcore/admitted? o) (= :notice-exists (get-in o [:refused :reason])))
      (str (or (some-> (get-in o [:refused :reason]) name) (:error o) "refused")))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string]] :map]}
  advance-phase!
  "Assert a phased workstream's gate with `evidence` and open its next phase.
   Returns {:decision :phase-opened :opened <claim> :phase n :of m}, or
   {:decision :phase-refused :because <why>} — a gate that will not open is an
   answer a person reads, not a failure of the click.

   The landing that owed the gate closed the workstream in the core, so it is reopened there, and
   its conductor told which phase opened. Reopened before the gate is written: a core that does
   not answer then leaves the gate still to assert, never an open phase on a closed workstream.
   The notice follows the gate it names; one the core did not take is posted again by every
   `renewal-wakes!` pass until the core holds it, so the phase opened stays the answer. A second
   press meanwhile posts it too, and is answered with the phase it told of."
  [project ws-id evidence]
  (try
    ;; The plan whose gate this is — the one the close names (`standing/governing-design`),
    ;; the same one the board showed — and only while it still stands: a
    ;; retracted design supplies no gate to open.
    (when-let [d (standing/governing-design project ws-id)]
      (when-not (:buildable? (standing/of-design project ws-id d))
        (throw (ex-info (str "the design at entry " (:seq d) " no longer stands")
                        {:ws-id ws-id}))))
    (when (and (not (str/blank? evidence))
               (= :between-phases (:outcome (some-> (cws/read-ws project ws-id) cws/closure)))
               (:closed? (wcore/state project ws-id)))
      (let [o (wcore/act! project ws-id {:command :reopen-workstream})]
        (when-not (wcore/admitted? o)
          (throw (ex-info (str "the core did not reopen " ws-id " — "
                               (or (some-> (get-in o [:refused :reason]) name) (:error o)))
                          {:ws-id ws-id :outcome o})))))
    (let [r (lphase/advance! project ws-id {:evidence evidence})]
      (try-tell-phase-opened! project ws-id)
      (assoc r :decision :phase-opened))
    (catch clojure.lang.ExceptionInfo e
      (if-let [told (try-tell-phase-opened! project ws-id)]
        (assoc told :decision :phase-opened)
        {:decision :phase-refused :because (ex-message e)}))))

(defn- core-decision
  "A resolver's answer for core outcome `o`, deciding `decision` when it was admitted."
  [o decision]
  (if (wcore/admitted? o)
    {:decision decision}
    {:decision :core-refused
     :because  (str (or (some-> (get-in o [:refused :reason]) name) (:error o) "refused"))}))

(defn- intent-goal
  "Workstream `ws-id`'s goal as a unit opened for it states it: its board label."
  [project ws-id]
  (or (some-> (cws/read-ws project ws-id) (wsv/label nil) str not-empty) ws-id))

(defn- run-briefing
  "What a run's turn is told of where it stands: its run, and where its status and artifacts go —
   named by `{{path/status}}` and `{{path/artifacts}}`, the paths answered beside the text as
   [text paths] for the turn's spec to carry as whole values, so a run adopt or split carries
   before it starts is told the paths under the home it starts in (`core.turn`)."
  [run-id]
  [(str "This is nido run " run-id ". It has no workstream: write to no ledger. Its status file is "
        "{{path/status}} and its artifacts directory {{path/artifacts}}"
        "; whatever this run leaves for others to read goes there.")
   {"status" (str (cstate/run-status-path run-id)) "artifacts" (str (cstate/run-artifacts-dir run-id))}])

(defn- turn-spec
  "The spec of a first turn that runs `trigger`'s skill on `payload`, then `extra` — [text paths]
   as `run-briefing` answers it — when given: the home paths it names kept as whole values under
   `:paths` and named in the text by `{{path/<n>}}` (`triggers/render-payload-paths`)."
  [trigger payload & [[extra extra-paths]]]
  (let [[text paths] (triggers/render-payload-paths (:payload trigger) payload)
        paths        (merge paths extra-paths)]
    ;; The trigger's agent when it names one; otherwise the core's default executor runs it.
    (cond-> {:instructions (str "/" (name (:skill trigger)) " " text (when extra (str "\n\n" extra)))}
      (:agent trigger) (assoc :executor (:agent trigger))
      (seq paths)      (assoc :paths paths))))

(defn- trigger-limits
  "What bounds the jobs of a unit `trigger`'s fire on `payload` opens in `project`, as the core
   admits them, or nil: its :max-in-flight as the capacity of the trigger's in-flight resource, its
   :exclusive — each rendered on the payload, as its :payload is — as the catalogue's exclusives
   every job requests, and its :limits :budget as each job's :budget."
  [project trigger payload]
  (let [cap    (:max-in-flight trigger)
        excl   (vec (distinct (map #(triggers/render-payload % (or payload {})) (:exclusive trigger))))
        budget (some-> (get-in trigger [:limits :budget]) sources/duration-ms)]
    (not-empty (cond-> {}
                 cap        (assoc :resource (str "trigger:" (name project) "/" (name (:name trigger)))
                                   :capacity cap)
                 (seq excl) (assoc :exclusive excl)
                 budget     (assoc :budget-ms budget)))))

(defn ^{:malli/schema [:=> [:cat :map :string :string] :map]}
  fire-unit
  "The :open-unit command a trigger's fire `routed` ({:project :trigger :payload}) opens as `unit`
   toward `goal`: its first turn is the trigger's skill on the rendered payload, run by the
   trigger's agent once the unit's session is up."
  [{:keys [project trigger payload]} unit goal]
  (cond-> {:command    :open-unit :unit unit :project (name project) :goal goal
           :trigger    (name (:name trigger))
           :first-job {:spec (turn-spec trigger payload)}}
    (trigger-limits project trigger payload) (assoc :limits (trigger-limits project trigger payload))))

;; ── arrivals: a fire, a pen, a pickup ─────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  external-ref
  "The external ref an event payload names, or nil when it carries no usable id: its :adapter
   (default :notion) and :id, with :title, :url and :page-id where present."
  [payload]
  (let [id (:id payload)]
    (when (and id (not (str/blank? id)))
      (cond-> {:adapter (or (:adapter payload) :notion) :id id}
        (:title payload)   (assoc :title (:title payload))
        (:url payload)     (assoc :url (:url payload))
        (:page-id payload) (assoc :page-id (:page-id payload))))))

(defn- fired-workstream
  "The workstream of `project` the arrival keyed `k` made, or nil."
  [project k]
  (some #(when (= k (:fired-by %)) %) (cws/project-records project)))

(defn- born-of?
  "Whether workstream `w` was made by the arrival keyed `k` — its own birth, which that arrival
   dispatched again completes, never a prior reaction that a first-fire guard reads as done."
  [w k]
  (boolean (and k (= k (:fired-by w)))))

(defn- born!
  "`w` with its birth complete: a workstream the arrival keyed `k` made activated (`born-of?`),
   cut off before its :activated, gets it now. Any other workstream is answered as it is."
  [project w k]
  (if (and w (born-of? w k) (empty? (:entries w)))
    (do (cws/append-entry! project (:id w) {:kind :activated} (pr-str {:format :activated :by :nido}))
        (cws/read-ws project (:id w)))
    w))

(defn ^{:malli/schema [:=> [:cat :project/id :map [:? [:maybe :map]]] :Workstream]}
  ensure-workstream!
  "The workstream an arrival's `payload` is for: the one its ref already names, or a new one
   stamped with the payload's facets, born running nido's recipe. A payload naming no ref is
   found by `:fired-by`, the key of the arrival making it, when one is given — so that arrival
   made again finds its own workstream. Every one it makes is stamped with that key, so the
   arrival dispatched again tells its own birth from an earlier reaction's (`born-of?`). Not atomic: arrivals are
   dispatched one at a time."
  ([project payload] (ensure-workstream! project payload nil))
  ([project payload {:keys [fired-by]}]
   (let [facets (facets/select-facets (views/facet-properties project) payload)
         base   {:facets facets :activated? true}]
     (if-let [ref (external-ref payload)]
       (or (born! project (cws/find-by-ref project (:adapter ref) (:id ref)) fired-by)
           (cws/create! project (cond-> (assoc base :external-refs [ref])
                                  fired-by (assoc :fired-by fired-by))))
       (or (when fired-by (born! project (fired-workstream project fired-by) fired-by))
           (cws/create! project (cond-> (assoc base :external-refs [])
                                  fired-by (assoc :fired-by fired-by))))))))

(declare core-open?)

(defn ^{:malli/schema [:=> [:cat :string :any :string :map :any] :string]}
  fire-key
  "The core command key a fire `routed` of trigger `tname` is admitted under. A trigger-routed
   fire carries its envelope's identity (:event-id), and is keyed by its target and that identity
   — plus its attempt ordinal when the retry rule issued it (:attempt), and how often the core
   refused that attempt (:refusals), so a refused attempt is decided afresh — so the same envelope
   dispatched again repeats as a no-op. A fire made by hand carries none, and is keyed by
   `fallback`, as it always was."
  [kind project tname {:keys [event-id attempt refusals]} fallback]
  (if event-id
    (cond-> (str kind "/" (name project) "/" tname "/event/" event-id)
      attempt (str "/attempt/" attempt)
      (and attempt refusals (pos? refusals)) (str "/r" refusals))
    (str kind "/" (name project) "/" tname "/" fallback)))

(defn- digest8
  "Eight hex characters of `s`'s SHA-1: the suffix a reaction's unit or run is named by when its
   fire carries an envelope identity, so the same fire names the same reaction."
  [^String s]
  (let [md (java.security.MessageDigest/getInstance "SHA-1")]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md (.getBytes s "UTF-8")))) 0 8)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  run-trigger?
  "Whether a fire of `trigger` is a run rather than a workstream's unit: a `:run?` trigger's, and
   every `:command` trigger's — a command has no ledger to write to."
  [trigger]
  (boolean (or (:run? trigger) (:command trigger))))

(defn- command-spec
  "The spec of the one Job a fire of `:command` trigger `trigger` in `project` runs: the command
   executor running the trigger's argv in the project's registered directory, its start-to-close
   the trigger's budget so the budget alone is its wall clock."
  [project trigger]
  (let [budget (some-> (get-in trigger [:limits :budget]) sources/duration-ms)]
    (cond-> {:executor domain/command-executor
             :argv     (vec (:command trigger))
             :cwd      (str (:directory (project/get-project (name project))))}
      budget (assoc :deadline-ms budget))))

(defn- with-start-subject
  "The payload a run of `trigger` in `project` is recorded with: `payload`, carrying as :subject
   what the trigger declares its runs are about — :main, the commit main@origin names in the
   project's checkout now — so a run that ends before it reports one still has it. Throws, so the
   run is not started and its envelope is dispatched again, when that commit cannot be read."
  [project trigger payload]
  (if-not (= :main (:subject trigger))
    payload
    (let [dir (str (:directory (project/get-project (name project))))
          {:keys [exit out err]} (jj/jj! dir "--ignore-working-copy" "log" "--no-graph" "-r" "main@origin" "-T" "commit_id")
          tip (str/trim (str out))]
      (if (and (= 0 exit) (re-matches #"[0-9a-f]{40,}" tip))
        (assoc payload :subject tip)
        (throw (ex-info (str "the run of " (name (:name trigger)) " is not started: main@origin could not be read in " dir
                             " — " (str/trim (str err)))
                        {:project project :trigger (:name trigger) :exit exit}))))))

(defn- with-fire
  "`payload` as the run it starts records it: carrying as :fired-by the identity of the envelope
   that fired it, or no :fired-by for a fire that has none. Whatever the fire's own payload says
   there is replaced, so what a reader finds is who fired the run and not who it says fired it."
  [payload event-id]
  (cond-> (dissoc payload :fired-by) event-id (assoc :fired-by event-id)))

(defn- run-spec [project trigger payload id]
  (if (:command trigger)
    (command-spec project trigger)
    (assoc (turn-spec trigger payload (run-briefing id)) :ask? false)))

(defn- run-id-of
  "The id of the run a fire `routed` of a `:run?` trigger names. One carrying an envelope identity
   is named from exactly what its command key is made of — the trigger's name and that key's
   digest — and from no other trigger config, so every dispatch of it, whatever the config has
   become since, names the run its key admitted. One made by hand, keyed by nothing that repeats,
   is named fresh under the trigger's session-name prefix."
  [{:keys [project trigger] :as routed}]
  (let [tname (name (:name trigger))]
    (if (:event-id routed)
      (str tname "-" (digest8 (fire-key "run" project tname routed nil)))
      (str (or (:session-name-prefix trigger) (str tname "-")) (subs (str (random-uuid)) 0 8)))))

(defn ^{:malli/schema [:function [:=> [:cat :map] :map] [:=> [:cat :map :string] :map]]}
  start-reaction!
  "Start the run a fire `routed` ({:project :trigger :payload}) of a `:run?` or `:command` trigger
   (`run-trigger?`) asks for: its id named from the fire's key when it carries an envelope identity,
   else fresh (`run-id-of`) — its artifacts directory made, and `:start-unit-of-work` sent to the
   core keyed by the trigger and the fire's event identity (`fire-key`), so an envelope dispatched
   again is answered rather than run twice. A skill trigger's turn runs the trigger's skill on the
   rendered payload, offered no ask tool, in a session of the trigger's profile; a command
   trigger's one Job runs its argv on the command executor in the project's directory, with no
   session and no agent (`command-spec`). Either's Jobs carry the trigger's limits, its :limits
   :budget as each one's :budget Timeout, and a trigger declaring :subject has it recorded in its
   run's payload first (`with-start-subject`); the run's payload names the envelope that fired it
   (`with-fire`). Answers {:result :opened|:refused :run-id}, :run-id the run the core recorded under
   that key — the one an earlier dispatch admitted, when one did — else the one it named; throws
   when the core committed nothing (`wcore/committed!`). Given `id`, the run it names is that one
   — a retry attempt's recorded target."
  ([routed] (start-reaction! routed (run-id-of routed)))
  ([{:keys [project trigger payload] :as routed} id]
   (let [tname (name (:name trigger))
         goal  (str/trim (str (name (or (:skill trigger) (:name trigger))) " "
                              (or (:title payload) (:id payload) "")))]
     (fs/create-dirs (cstate/run-artifacts-dir id))
     (let [o        (wcore/committed!
                     (wcore/request!
                      {:op      :command
                       :ws      (core-client/unit-of-work-key project id)
                       :key     (fire-key "run" project tname routed (or (:id payload) id))
                       :command {:command :start-unit-of-work
                                 :unit-of-work (cond-> {:id id :project (name project) :trigger tname :goal goal
                                                   :payload (with-fire (with-start-subject project trigger payload) (:event-id routed)) :fired-at (str (java.time.Instant/now))}
                                            (and (:session-profile trigger) (not (:command trigger)))
                                            (assoc :profile (:session-profile trigger))
                                            (trigger-limits project trigger payload) (assoc :limits (trigger-limits project trigger payload)))
                                 :spec    (run-spec project trigger payload id)}}))
           ;; A repeated key is answered with the events it admitted: their run is this fire's.
           admitted (some #(get-in % [:unit-of-work :id]) (:events o))]
       {:run-id (or admitted id)
        :result (if (wcore/admitted? o) :opened :refused)}))))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  start-run!
  "`start-reaction!`, answering :opened or :refused."
  [routed]
  (:result (start-reaction! routed)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  own-reaction
  "The reaction a trigger-routed fire `routed` already produced, found by its target and its
   envelope's identity — {:kind :unit :ws-id :unit} or {:kind :run :run-id} — or nil when it
   produced none yet. What tells a replay from a first fire, whatever else was or was not
   written after it: a unit or a run exists once its admission did."
  [{:keys [project trigger payload event-id] :as routed}]
  (when event-id
    (let [tname (name (:name trigger))]
      (if (run-trigger? trigger)
        (let [id (run-id-of routed)]
          (when (:unit-of-work (:state (wcore/request! {:op :state :ws (core-client/unit-of-work-key project id)})))
            {:kind :run :run-id id}))
        (let [fk   (fire-key "fire" project tname routed nil)
              ref  (external-ref payload)
              home (if ref
                     (cws/find-by-ref project (:adapter ref) (:id ref))
                     (fired-workstream project fk))
              own  (str tname "-" (digest8 fk))]
          (when (and home (contains? (:units (wcore/state project (:id home))) own))
            {:kind :unit :ws-id (:id home) :unit own}))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  open-reaction!
  "Open the unit a spawning fire `routed` ({:project :trigger :payload}) asks for: its workstream
   found by the event's ref or made, then the trigger's unit opened in the core, keyed by the
   trigger and the fire's event identity (`fire-key`) so an envelope dispatched again is answered
   rather than repeated — its unit named from that key, so the same fire names the same unit.
   Answers {:result :ws-id :unit}, :result one of :opened, :running (a unit of this trigger is
   still open there), :settled (the source works a ref once, and it has a workstream) or :refused."
  [routed]
  (let [project (:project routed)
        ref     (external-ref (:payload routed))
        tname   (name (-> routed :trigger :name))
        fk      (when (:event-id routed) (fire-key "fire" project tname routed nil))
        pre     (when ref (cws/find-by-ref project (:adapter ref) (:id ref)))
        ;; Naming no ref, the workstream this very fire made, found by its key.
        mine    (when (and (nil? ref) fk) (fired-workstream project fk))
        units   #(vals (:units (wcore/state project %)))
        ;; The unit this very fire made: dispatched again, it finds it — open, or ended since —
        ;; which is its own outcome repeating, not another reaction underway, and writes
        ;; nothing: no reopen, no second unit.
        prior   (own-reaction routed)
        home    (born! project (or pre mine) fk)
        ;; A workstream this fire made, cut off before its unit opened, is its own birth to
        ;; complete — not the earlier reaction the first-fire guards below read a workstream as.
        before  (when-not (born-of? pre fk) pre)]
    (cond
      prior (assoc prior :result :opened)
      (and before (true? (:once-per-ref? (:payload routed)))) {:result :settled :ws-id (:id before)}
      (and before (some #(and (= :open (:status %)) (= tname (:trigger %))) (units (:id before))))
      {:result :running :ws-id (:id before)}
      :else
      (let [w    (or home (ensure-workstream! project (:payload routed) {:fired-by fk}))
            k    (if (:event-id routed)
                   (fire-key "fire" project tname routed nil)
                   (str "fire/" (wcore/ws-key project (:id w)) "/" tname "/"
                        (or (:id ref) (random-uuid)) "/" (count (units (:id w)))))
            unit (str tname "-" (if (:event-id routed) (digest8 k) (subs (str (random-uuid)) 0 8)))
            goal (str/trim (str (name (-> routed :trigger :skill)) " "
                                (or (-> routed :payload :title) (-> routed :payload :id) "")))]
        ;; A later fire on the ref of a workstream the core closed reopens it.
        (when (:closed? (wcore/state project (:id w)))
          (wcore/committed! (wcore/act! project (:id w) {:command :reopen-workstream} {:key (str k "/reopen")})))
        {:ws-id (:id w)
         :unit  unit
         :result (if (wcore/admitted? (wcore/committed! (wcore/act! project (:id w)
                                                                    (fire-unit routed unit goal)
                                                                    {:key k})))
                   :opened
                   :refused)}))))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  open-fire!
  "`open-reaction!`, answering its :result."
  [routed]
  (:result (open-reaction! routed)))

;; ── a reaction, as the retry rule reads and attempts it ──────────────────────

(def ^:private busy-turn #{:running :asked :resolved})

(defn ^{:malli/schema [:=> [:cat :project/id :map] :map]}
  reaction-reading
  "How the reaction at `target` stands in the core — {:kind :unit :ws-id :unit :turn} or {:kind
   :run :run-id :turn} — as {:idle? :outcome :owner-closed?}. Idle when no turn of it runs and no
   ask awaits the person on it, and it has ended: its latest turn ended, its unit is no longer
   open, or its session failed to come up. A unit whose first turn has not started — its session
   still coming up — is underway. :outcome is how its latest turn ended (:failed when its session
   failed), nil when it never ran — read from the unit's latest turn by start, not the one the
   target names, so a turn that succeeded after a failed one is read as the outcome; only where
   no turn of the unit carries its start (a store from before turns did) the target's."
  [project {:keys [kind ws-id unit run-id turn]}]
  (let [st      (if (= :run kind)
                  (:state (wcore/request! {:op :state :ws (core-client/unit-of-work-key project run-id)}))
                  (wcore/state project ws-id))
        u-id    (if (= :run kind) run-id unit)
        u       (get-in st [:units u-id])
        turns   (filter #(and (= u-id (:unit %)) (not (domain/core-rebase? %))) (vals (:jobs st)))
        t       (if-let [started (seq (filter :started turns))]
                  (apply max-key :started started)
                  (get-in st [:jobs turn]))
        ;; Only an ask that holds this unit — naming it, naming none, or binding its call.
        asking? (domain/concerns-open-ask? st u-id)
        busy?   (some #(busy-turn (:status %)) turns)
        failed? (= :failed (get-in u [:session :status]))]
    {:owner-closed? (boolean (and (not= :run kind) (:closed? st)))
     :idle?   (boolean (and (not asking?) (not busy?)
                            (or (nil? u) (not= :open (:status u)) failed?
                                (and t (not (busy-turn (:status t)))))))
     ;; Its committed JobState where Aborted: its public status reads :cancelled.
     :outcome (cond (and t (not (busy-turn (:status t))))
                    (if (= :aborted (get-in t [:machine :state])) :aborted (:status t))
                    failed? :failed)}))

(defn ^{:malli/schema [:function [:=> [:cat :map :map] :map] [:=> [:cat :map :map fn?] :map]]}
  attempt!
  "Dispatch the attempt of ordinal `(:attempt routed)` of the reaction at `target` for fire
   `routed`, keyed by its target, the envelope's identity and that ordinal (`fire-key`): a new turn of the
   trigger's skill on the reaction's own unit while it is open, else a new unit on the item's
   workstream, or for a run reaction a new run. Which of them, and on what target, is a plan
   {:branch :target} decided from the core's state and handed to `choose` before any command is
   issued; `choose` answers the plan to dispatch — the caller's recorded one for this attempt,
   else the one handed it, recorded — so an attempt dispatched again after its admission issues
   the same command for the same target, never another branch under the same key. Answers
   {:result :opened|:refused :target}, the target the attempt's outcome is read from. A refusal —
   the unit's session not up, say — is an attempt not made, which the caller counts on its record
   and dispatches again under the key that count extends (:refusals), so the core decides it
   afresh. An attempt the core committed nothing for is thrown (`wcore/committed!`), counted as
   no attempt, and asked again under the same key."
  ([routed target] (attempt! routed target identity))
  ([{:keys [project trigger payload] :as routed} {:keys [kind ws-id unit] :as target} choose]
   (let [tname (name (:name trigger))
         k     (fire-key "fire" project tname routed nil)
         plan  (choose
                (cond
                  (= :run kind)
                  (let [id (run-id-of routed)]
                    {:branch :run :target {:kind :run :run-id id :turn (str id " first")}})

                  (= :open (get-in (wcore/state project ws-id) [:units unit :status]))
                  ;; Named from the key: a newer identity that took the reaction over attempts on
                  ;; the same unit under ordinals the older one also used.
                  {:branch :turn
                   :target (assoc target :turn (str unit " attempt " (:attempt routed) " " (digest8 k)))}

                  :else
                  (let [unit' (str tname "-" (digest8 k))]
                    {:branch :unit
                     :target {:kind :unit :ws-id ws-id :unit unit' :turn (str unit' " first")}})))
         t     (:target plan)]
     {:target t
      :result
      (case (:branch plan)
        :run  (:result (start-reaction! routed (:run-id t)))
        :turn (let [spec (get-in (fire-unit routed (:unit t) "") [:first-job :spec])]
                (if (wcore/admitted? (wcore/committed! (wcore/act! project (:ws-id t) {:command :start-job :job (:turn t)
                                                                                       :unit (:unit t) :spec spec}
                                                                   {:key k})))
                  :opened :refused))
        :unit (let [goal (str/trim (str (name (:skill trigger)) " " (or (:title payload) (:id payload) "")))]
                (if (wcore/admitted? (wcore/committed! (wcore/act! project (:ws-id t) (fire-unit routed (:unit t) goal) {:key k})))
                  :opened :refused)))})))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :boolean]}
  attempt-admitted?
  "Whether the core holds what the retry attempt planned as `plan` ({:branch :target}, `attempt!`)
   makes: its turn, its unit or its run, each named for that attempt alone."
  [project {:keys [branch target]}]
  (let [{:keys [ws-id unit run-id turn]} target]
    (case branch
      :run  (some? (:unit-of-work (:state (wcore/request! {:op :state :ws (core-client/unit-of-work-key project run-id)}))))
      :turn (contains? (:jobs (wcore/state project ws-id)) turn)
      :unit (contains? (:units (wcore/state project ws-id)) unit))))

(defn ^{:malli/schema [:=> [:cat :project/id :map [:set :int]] :boolean]}
  triage-settled?
  "Whether a bug-report triage reaction to `payload` is settled, over the ticket's workstream with
   the entries the retry rule caused (`caused`) left out: a standing verdict holds, or the
   ticket's status is :triaged, :dismissed, :planning or :implementing. No workstream, no status,
   or :investigating with no verdict is unsettled — so a failed triage whose unit is still open
   and idle counts as unsettled. :triage-bug registers it with the retry rule."
  [project payload caused]
  (boolean
   (when-let [ref (external-ref payload)]
     (when-let [w (cws/find-by-ref project (:adapter ref) (:id ref))]
       (let [w' (update w :entries (fn [es] (vec (remove #(caused (:seq %)) es))))]
         (or (some? (standing/verdict project (:id w) w'))
             (contains? #{:triaged :dismissed :planning :implementing} (tickets/status-of project w'))))))))

(defn ^{:malli/schema [:=> [:cat :map] :Workstream]}
  enqueue-inbox!
  "Pen a queue-mode fire for the person: its workstream, found before one is made by the key of
   this trigger's fire of the envelope (`fire-key`, stamped :fired-by) or the payload's ref, made
   with the trigger and payload under :intake so a promote opens what the fire would have, and
   placed at :incoming. The core is told nothing until the person promotes it."
  [{:keys [project payload trigger event-id] :as routed}]
  (let [ref (external-ref payload)
        fk  (when event-id (fire-key "pen" project (name (:name trigger)) routed nil))
        pen! #(cws/append-entry! project % {:kind :stage-set}
                                 (pr-str {:format :stage-set :stage :incoming :by :nido}))]
    (if-let [existing (born! project
                             (or (when fk (fired-workstream project fk))
                                 (when ref (cws/find-by-ref project (:adapter ref) (:id ref))))
                             fk)]
      ;; Penned is what the pen wrote, not any entry: this pen's own birth — its :activated
      ;; written, the dispatch cut off before the pen — is completed on its replay.
      (if (or (empty? (:entries existing))
              (and (born-of? existing fk)
                   (not-any? #(= :incoming (:stage %)) (cws/entries-of project (:id existing) :stage-set))))
        (do (pen! (:id existing)) (cws/read-ws project (:id existing)))
        existing)
      (let [w (cws/create! project {:activated?    true
                                    :external-refs (if ref [ref] [])
                                    :facets (facets/select-facets (views/facet-properties project) payload)
                                    :fired-by fk
                                    :intake {:trigger (:name trigger) :payload payload}})]
        (pen! (:id w))
        (cws/read-ws project (:id w))))))

(defn ^{:malli/schema [:=> [:cat :project/id :int :int] [:vector :string]]}
  expire-stale!
  "Drop every penned workstream of `project` still at :incoming and older than `max-age-ms` at
   `now-ms`, in the core where it holds it open and then in its work records — one the core
   refuses, or cannot be asked, to close is left open in both, for a later pass. Whether it is
   stale is decided again on the ledger read under its append lock, and the core's drop is taken
   and the close written inside that same lock (`close-when!`), so a promote or any other append
   cannot land between the decision and the close. Answers the ids dropped."
  [project max-age-ms now-ms]
  (let [stale? (fn [w] (and (nil? (cws/closure w))
                            (= :incoming (standing/chosen-stage project (:id w) w))
                            (>= (- now-ms (if-let [c (:created-at w)] (.toEpochMilli (java.time.Instant/parse c)) now-ms))
                                max-age-ms)))]
    (->> (cws/project-records project)
         (filter stale?)
         (keep (fn [{:keys [id]}]
                 (when (cws/close-when!
                        project id :dropped
                        (fn [w]
                          (and (stale? w)
                               (let [r (try (when (core-open? project id) (core-resolve! project id :drop nil))
                                            (catch Exception _ {:decision :core-refused}))]
                                 (not= :core-refused (:decision r))))))
                   id)))
         vec)))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :string]]}
  carry-closes!
  "Close in the core every workstream of `project` its ledger holds closed and the core still holds
   open, with nothing on it left to finish (`domain/finished-for?`, `cws/carry-close!`), saying each with the
   questions its close withdrew. One that cannot be closed now is left for a later pass, and stops
   no other. Answers the ids closed."
  [project]
  (vec (for [w (cws/project-records project {:open? true})
             :let [closed    (cws/closure w)
                   withdrawn (when closed
                               (try (cws/carry-close! project (:id w) domain/finished-for?)
                                    (catch Exception e
                                      (binding [*out* *err*]
                                        (println (str "nido: closing " (:id w) " in the core failed — " (ex-message e))))
                                      nil)))]
             :when withdrawn]
         (do (println (str "nido: closed " (name project) "/" (:id w) " in the core, as its ledger holds it: "
                           (some-> (:outcome closed) name)
                           (when (seq withdrawn)
                             (str " — withdrew " (str/join ", " (for [{:keys [id content]} withdrawn]
                                                                  (str id " " (pr-str (:question content)))))))))
             (:id w)))))

(defn- resolve-ref
  "Resolve `input` — a Notion URL, page id or BR-#### — to {:id :page-id :url :title}, or
   {:error <kw>}."
  [project input token]
  (let [norm #(select-keys (notion/normalise-page %) [:id :page-id :url :title])]
    (cond
      (str/blank? token) {:error :no-token}
      (notion/extract-page-id input)
      (let [page (notion/retrieve-page (notion/extract-page-id input) token)]
        (cond (:error page) {:error (:error page)}
              (str/blank? (:id (norm page))) {:error :not-a-ticket}
              :else (norm page)))
      :else
      (if-let [[_ n] (re-matches #"(?i)(?:BR-)?(\d+)" (str/trim (str input)))]
        (try
          (let [ds   (notion/resolve-data-source-id (:database (views/load-registry project)) token)
                resp (notion/data-source-query ds token {:filter {:property "ID" :unique_id {:equals (parse-long n)}}})]
            (cond (:error resp) {:error (:error resp)}
                  (first (:results resp)) (norm (first (:results resp)))
                  :else {:error :not-found}))
          (catch Exception _ {:error :notion-error}))
        {:error :unrecognized-input}))))

(defn- start-ticket!
  "Start ticket `r` ({:id :page-id :url :title}) as the person's: its work records written
   (`start/start-ticket!`, which makes its workstream where none carries it yet), its ticket record
   opened, and its unit opened in the core, which provisions its session. A start refused there
   records nothing. Answers {:decision :driving :ref :continuing? :ws-id} or {:decision :unresolved
   :error <why> :ref}."
  [project {:keys [id page-id url title] :as r}]
  (let [existing (cws/find-by-ref-id project id)
        s        (start/start-ticket! project (if existing
                                                {:ws-id (:id existing)}
                                                {:ref {:adapter :notion :id id :page-id page-id
                                                       :url url :title title}}))
        ws-id    (:ws-id s)
        d        (when (= :started (:decision s))
                   (tickets/open! project id {:notion-page-id page-id :url url :title title :opened-by :pickup})
                   (core-resolve! project ws-id :promote nil))]
    (if (= :promoted (:decision d))
      {:decision :driving :ref r :continuing? (some? existing) :ws-id ws-id}
      {:decision :unresolved :error (or (when-not d (:decision s)) (:because d) :core-refused) :ref r})))

(defn- penned-fire
  "The fire a workstream penned by queue-mode intake was held back from, rebuilt from what the pen
   stored, or nil when it holds none or its trigger is gone."
  [project ws-id]
  (when-let [{:keys [trigger payload]} (:intake (cws/read-ws project ws-id))]
    (when-let [t (triggers/find-by-name (triggers/load-for-project project) trigger)]
      {:project project :trigger t :payload payload})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  core-open?
  "Whether the core holds workstream `ws-id` open: it has heard of it — created it, or opened a
   unit on it — and has neither closed nor discarded it. A workstream queued at intake, no unit
   opened yet, is open."
  [project ws-id]
  (let [s (wcore/state project ws-id)]
    (boolean (and (or (:identity s) (seq (:units s))) (not (:closed? s)) (not (:discarded? s))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  core-landing?
  "Whether the core holds workstream `ws-id`'s :merge grant — the person's Land, which a merge
   spends — so its landing is under way."
  [project ws-id]
  (contains? (:grants (wcore/state project ws-id)) :merge))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string [:maybe :keyword]] :boolean]}
  core-merged!
  "Tell the core that what `ws-id`'s open units built has landed — `landing` names the landing, so
   a retry is answered rather than repeated — and close it as `outcome`, what its ledger's close is
   about to say. Whether it is closed. Inside a bound
   write key each command is keyed from it instead, and the units recorded merged are the ones
   `chosen-targets` answers — chosen once, before any is acted on — not the ones open now — and a
   refused command throws (`wcore/act!`) rather than answering false."
  [project ws-id landing outcome]
  (let [k (wcore/ws-key project ws-id)]
    (doseq [u (cws/chosen-targets ws-id :record-merge
                                  #(->> (vals (:units (wcore/state project ws-id)))
                                        (filter (fn [u] (= :open (:status u))))
                                        (map :id)))]
      (wcore/act! project ws-id {:command :record-merge :unit u}
                  {:key (str "merged/" k "/" u "/" landing)}))
    (wcore/admitted? (wcore/act! project ws-id (cond-> {:command :close-workstream}
                                                 outcome (assoc :outcome outcome))
                                 {:key (str "merged/" k "/close/" landing)}))))

(defn- click-ask
  "The core ask a gate click names — the :ask its card's action carried — or nil."
  [payload]
  (when (map? payload) (:ask payload)))

(defn- click-seq
  "The ledger record a gate click names — the :seq its card's action carried — or nil."
  [payload]
  (cond (map? payload) (:seq payload) (integer? payload) payload))

(defn- click-text
  "The person's words a gate click carries, or nil."
  [payload]
  (cond (map? payload) (:text payload) (string? payload) payload))

(defn- renew-refused-landing!
  "Append a :landing :renewed to workstream `ws-id`, the person's Land at a refused landing, so the
   refusals in a row start again before their grant reaches the core: the conductor that hears the
   Land then reads a row the grant meets, never one already at the person's three. Decided again
   under the append lock that writes it, so a Land read against a ledger that has since left
   :landing-refused appends nothing. The seq appended, or nil."
  [project ws-id]
  (let [p (keyword (name project))]
    (cws/appending! p ws-id
                    (fn [{:keys [append!]}]
                      (when (= :landing-refused (:at (pipeline/of p ws-id)))
                        (append! {:kind :landing} (pr-str {:format :landing :step :renewed})))))))

(defn- landing-underway?
  "Whether the landing queue is moving workstream `ws-id`'s change on by itself (`landing/underway`),
   so a Try again there is told to nobody. One it holds at :needs-work or :asks-person is not: the
   conductor is told, clears the refusal and queues it again."
  [p ws-id]
  (contains? landing/underway (get-in (wcore/state p ws-id) [:queued-landing :step])))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any [:? :any]] [:maybe :map]]}
  core-resolve!
  "Do what gate action `action-id` asks of the core, as the person's keyed command; nil when the
   action is not one the core answers. An answer acts on the ask the click names (`click-ask`) —
   a click naming one no longer open is refused as :option-stale — or, from a caller naming none,
   the oldest open one. An option answers that ask, a question (never a machine failure), with its
   option, a reply with the person's words, Send answers with
   the one string `questions-answer` renders from a pick per question — its option, the person's
   comment on it, both — a withdrawal takes it back; Wake answers the machine's stop,
   the one recovery an error offers; Land grants the landing; Promote is
   the person's start, opening the workstream's unit; Done and Drop retract its open units — a job
   of theirs that was never admitted cancelled first — and close it. On one waiting between phases,
   which its landing closed in the core already, they end the plan: a question still open there is
   withdrawn, as any close withdraws it, then the ledger is closed by the person as done or dropped,
   and no gate is owed."
  [project ws-id action-id payload]
  (let [w     (wcore/state project ws-id)
        open  (sort-by :id (filter #(= :open (:status %)) (vals (:operator-asks w))))
        named (click-ask payload)
        ;; A click names the ask its card showed: only that one is acted on, and one no longer
        ;; open is a stale click. A caller naming none (the CLI) acts on the oldest.
        pick  (fn [asks] (if named (some #(when (= named (:id %)) %) asks) (first asks)))
        ;; With none named, the oldest open ask is the choice, recorded under a bound write key
        ;; before anything acts on it (`chosen-targets`), so a dispatch made again acts on the ask
        ;; its interrupted one chose rather than on whichever is oldest now.
        chosen (fn [kind asks]
                 (if named
                   (pick asks)
                   (let [[id] (cws/chosen-targets ws-id kind #(some-> (first asks) :id str vector))]
                     (when id (some #(when (= id (str (:id %))) %) (vals (:operator-asks w)))))))
        ask   (chosen :answer-operator-ask (remove domain/machine-ask? open))
        act!  #(wcore/act! project ws-id %)
        text  (some-> (click-text payload) str str/trim not-empty)]
    (cond
      (and named (not-any? #(= named (:id %)) open))
      {:decision :option-stale}

      ;; Wake answers a stopped conductor's stop ask — how that one is woken — and otherwise wakes
      ;; a stalled conductor directly: the person's waking is put in its inbox.
      (= :wake action-id)
      (if-let [stop (chosen :wake-conductor (filter domain/machine-ask? open))]
        (core-decision (act! {:command :answer-operator-ask :ask (:id stop) :answer "Wake it" :by :person})
                       :woken)
        (core-decision (act! {:command :wake-conductor :by :person}) :woken))

      (option-action? action-id)
      (let [opt (nth (ask-options (get-in ask [:content :options])) (option-index action-id) nil)]
        (cond (nil? ask) {:decision :core-refused :because "nothing is asked"}
              (nil? opt) {:decision :option-stale}
              :else (core-decision (act! {:command :answer-operator-ask :ask (:id ask)
                                          :answer (:option opt) :by :person})
                                   :answered)))

      (= :answer-questions action-id)
      (let [said (when ask (questions-answer (:content ask) (:answers payload)))]
        (cond (nil? ask) {:decision :core-refused :because "nothing is asked"}
              (nil? said) {:decision :core-refused :because "every question was left open"}
              :else (core-decision (act! {:command :answer-operator-ask :ask (:id ask) :answer said :by :person})
                                   :answered)))

      (= :reply action-id)
      (if ask
        (if text
          (core-decision (act! {:command :answer-operator-ask :ask (:id ask) :answer text :by :person})
                         :answered)
          {:decision :core-refused :because "an answer needs words"})
        (when text
          (core-decision (act! {:command :post-chat :message (str "m-" (random-uuid)) :text text})
                         :posted)))

      (= :withdraw action-id)
      (if ask
        (core-decision (act! {:command :withdraw-operator-ask :ask (:id ask)
                              :reason (or text "withdrawn by the person") :by :person})
                       :withdrawn)
        {:decision :core-refused :because "nothing is asked"})

      ;; Land is the person's grant, and only over a change whose implementation review passed: a
      ;; release candidate, or a refused landing of one. A grant given anywhere else would be
      ;; spent on whatever the arc reaches next. At a refused landing it first renews it, as Try
      ;; again does (`renew-refused-landing!`) — unless a Land is held already, which the core
      ;; refuses to give twice: starting that landing again is Try again's.
      (= :land action-id)
      (let [{:keys [at refusal]} (pipeline/of project ws-id)]
        (cond
          (= :release-candidate at)
          (core-decision (act! {:command :give-grant :grant :merge :by "person"}) :granted)

          (and (= :landing-refused at) (:review-passed? refusal))
          (do (when-not (contains? (:grants w) :merge) (renew-refused-landing! project ws-id))
              (core-decision (act! {:command :give-grant :grant :merge :by "person"}) :granted))

          (or (= :published at) (= :landing-refused at)) {:decision :review-not-passed}

          :else {:decision :nothing-to-land}))

      ;; A session that failed to start, which nothing in the core retries, is the person's to hand
      ;; back to the core: its bring-up starts again.
      (= :retry-start action-id)
      (if-let [[u] (seq (cws/chosen-targets ws-id :retry-provision #(some-> (wcore/failed-start w) :id vector)))]
        (core-decision (act! {:command :retry-provision :unit u}) :retried)
        {:decision :core-refused :because "no session failed to start"})

      ;; A workstream the pen held back starts as its fire would have.
      ;; The workstream's first unit is named for it; a later arc's, after its own count.
      (= :promote action-id)
      (let [[unit] (cws/chosen-targets ws-id :open-unit
                                       #(vector (if (contains? (:units w) ws-id)
                                                  (str ws-id "-" (count (:units w)))
                                                  ws-id)))]
        (core-decision (act! (if-let [fire (penned-fire project ws-id)]
                               (fire-unit fire unit (intent-goal project ws-id))
                               {:command :open-unit :unit unit :project (name project)
                                :goal (intent-goal project ws-id)}))
                       :promoted))

      (#{:done :drop} action-id)
      (let [units   (cws/chosen-targets ws-id :retract-unit-goal
                                        #(->> (vals (:units w)) (filter (fn [u] (= :open (:status u)))) (map :id)))
            waiting (set (keep #(when (and (= :running (:status %)) (domain/never-admitted? %)) (:unit %))
                               (vals (:jobs w))))
            refused (doall (for [u units
                                 ;; A job still waiting for its first admission has done nothing to
                                 ;; lose: holding its unit cancels it, so it never keeps a
                                 ;; workstream open. The core refuses the hold when the job was
                                 ;; admitted since `w` was read, and the retraction then says why.
                                 :let [_ (when (and (waiting u) (not (get-in w [:units u :held?])))
                                           (act! {:command :hold-unit :unit u :waiting-only? true}))
                                       o (act! {:command :retract-unit-goal :unit u})]
                                 :when (not (wcore/admitted? o))]
                             o))
            p        (keyword (name project))
            between? (= :between-phases (:outcome (some-> (cws/read-ws p ws-id) cws/closure)))
            closed   (let [o (act! {:command :close-workstream})]
                       ;; its landing closed it already, and nothing on it waited on an answer
                       (if (and between? (= :workstream-closed (get-in o [:refused :reason]))) {:events []} o))]
        (when (and between? (wcore/admitted? closed))
          (cws/close! p ws-id (if (= :done action-id) :done :dropped) nil :person))
        ;; A unit that could not be retracted is why the close was refused, so its reason is told.
        (core-decision (if (wcore/admitted? closed) closed (or (first refused) closed))
                       (if (= :done action-id) :done :dropped)))

      :else nil)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string] [:maybe [:sequential :keyword]]
                           [:? [:maybe [:sequential :string]]]]
                     :map]}
  person-says!
  "What a person said to workstream `ws-id` outside a gate — from a bb verb, or passed on by the
   workstream's chat — as their commands to the core: `words` answer the oldest question awaiting
   them, or, when none does, are posted to the conductor's chat — and wake a conductor that
   stopped on a failure, so it hears them; each of `grants` is given, save :merge, which words
   never give and only the Land button does: it is answered among :refused. `images`
   (digests, kept in the core's image store) go with the words to the conductor's chat — with an
   answer, on a chat message carrying the answer's words and saying which ask they answered. Answers
   {:answered ask-id-or-nil :posted bool :granted [kind] :refused [reason]}."
  ([project ws-id words grants] (person-says! project ws-id words grants nil))
  ([project ws-id words grants images]
   (let [w      (wcore/state project ws-id)
         open   (sort-by :id (filter #(= :open (:status %)) (vals (:operator-asks w))))
         ;; Words answer a question, never a machine failure: on a stopped conductor they are
         ;; posted, and the stop is then woken so its next turn hears them.
         ask    (first (remove domain/machine-ask? open))
         stop   (first (filter domain/machine-ask? open))
         images (vec images)
         post!  #(wcore/act! project ws-id (cond-> {:command :post-chat :message (str "m-" (random-uuid))
                                                    :text %}
                                             (seq images) (assoc :images images)))
         said   (when-not (str/blank? (str words))
                  (if ask
                    [:answered (wcore/act! project ws-id {:command :answer-operator-ask :ask (:id ask)
                                                          :answer (str words) :by :person})]
                    [:posted (post! (str words))]))
         ;; Images that went with an answer reach the conductor beside it, said to be its.
         shown  (when (and (= :answered (first said)) (seq images))
                  (post! (str words "\n\n(The person's answer to ask " (:id ask) ", with the images it carried.)")))
         woken  (when (and stop (= :posted (first said)) (wcore/admitted? (second said)))
                  (wcore/act! project ws-id {:command :answer-operator-ask :ask (:id stop)
                                             :answer "Wake it" :by :person}))
         gs     (for [g (filter report/answer-grants grants)] [g (wcore/act! project ws-id {:command :give-grant :grant g :by "person"})])
         outs   (cond-> (vec (map second gs)) said (conj (second said)) shown (conj shown)
                  woken (conj woken))]
     {:answered (when (and (= :answered (first said)) (wcore/admitted? (second said))) (:id ask))
      :posted   (boolean (or (and (= :posted (first said)) (wcore/admitted? (second said)))
                             (and shown (wcore/admitted? shown))))
      :granted  (vec (for [[g o] gs :when (wcore/admitted? o)] g))
      :refused  (into (if (some #{:merge} grants) ["land-takes-the-button"] [])
                      (for [o outs :when (not (wcore/admitted? o))]
                        (or (some-> (get-in o [:refused :reason]) name) (str (:error o)))))})))

(declare drain-act! drain-land!)

(defn- core-asking?
  "Whether the core holds a question open for the person on `ws-id` — an ask that is no machine
   failure."
  [project ws-id]
  (boolean (some #(and (= :open (:status %)) (not (domain/machine-ask? %)))
                 (vals (:operator-asks (wcore/state project ws-id))))))

(defn- drain-decision
  "A resolver's answer for drain act result `r` ({:ok …} or {:refused message})."
  [{:keys [refused]}]
  (if refused {:decision :core-refused :because refused} {:decision :done}))

(defn- chosen-options
  "The branches of blocker `report` an answer chooses: the one `action-id` letters, or for
   :answer-questions each question's option its pick in `payload` letters. What an answer's words
   and its grants are both read from, so no path records the one without the other."
  [report action-id payload]
  (let [letter-at (fn [opts letter]
                    (when letter
                      (some (fn [[j l]] (when (= letter l) (get (vec opts) j)))
                            (map-indexed vector report/option-letters))))]
    (cond
      (option-action? action-id)
      (keep identity [(get (vec (:options report)) (option-index action-id))])

      (= :answer-questions action-id)
      (keep identity (map (fn [q pick] (letter-at (:options q) (:letter pick)))
                          (report/blocker-questions report)
                          (concat (:answers payload) (repeat nil)))))))

(defn- answer-blocker!
  "Record the person's answer to the blocker the ledger owes (`pipeline/owed-blocker`) as their
   :blocker-answered work record: the branch `action-id` letters, the answer to each of its
   several questions (`:answer-questions`, `payload` {:seq :answers}), or their words (:reply).
   A branch clicked is recorded with its letter and label, its words the label — on a design run's
   stop blocker (:design-ask) the question with the label, since the next design round reads the
   words alone. A lettered or several-question click must name that blocker's :seq, else it is stale. Every
   branch the answer chooses (`chosen-options`) hands the core the :grants it carries, as the
   person's — those answering may hand over (`report/answer-grants`), so a :merge on a branch
   written before landing left the questions grants nothing. Answers {:decision :answered-unresumed}."
  [project ws-id action-id payload]
  (let [p      (keyword (name project))
        n      (pipeline/owed-blocker p ws-id)
        {:keys [ledger entries]} (active-ledger p ws-id)
        report (report-at project ledger entries n)
        at     (click-seq payload)
        chosen (chosen-options report action-id payload)
        label  (when (option-action? action-id) (some-> (first chosen) :label str str/trim not-empty))
        answer (cond
                 (= :reply action-id)            (some-> (click-text payload) str str/trim not-empty)
                 ;; A design run's stop is answered for its next round, which reads the words alone:
                 ;; they name the question the branch answers as well as the branch.
                 (and label (:design-ask report))
                 (str (some-> (:question (first (report/blocker-questions report))) str str/trim) " — " label)
                 label                           label
                 (= :answer-questions action-id) (questions-answer {:questions (report/blocker-questions report)}
                                                                   (:answers payload)))]
    (cond
      (and (or at (not= :reply action-id)) (not= at n)) {:decision :option-stale}
      (nil? answer) {:decision :core-refused :because "an answer needs a choice or words"}
      :else
      ;; Owed again under the append lock that writes the answer, so two answers read against the
      ;; same blocker never both land, and none lands on a blocker answered since.
      (if (cws/appending! p ws-id
                          (fn [{:keys [append!]}]
                            (when (= n (pipeline/owed-blocker p ws-id))
                              ;; A branch clicked is recorded as the branch: its letter and label
                              ;; beside the words, which is what a reader keyed on the branch
                              ;; (a retry's Try again, a run-gate pick) reads.
                              (append! {:kind :blocker-answered}
                                       (pr-str (cond-> {:format :blocker-answered :blocker-seq n :summary answer}
                                                 label (assoc :letter (nth report/option-letters (option-index action-id))
                                                              :label label)))))))
        (do (doseq [g (filter report/answer-grants (distinct (mapcat :grants chosen)))]
              (wcore/act! p ws-id {:command :give-grant :grant g :by "person"}))
            {:decision :answered-unresumed})
        {:decision :option-stale}))))

(defn- renewal-notice!
  "Post workstream `ws-id`'s conductor the notice of the :landing :renewed at seq `n` — the
   person's Try again, which no unit turn's end follows — keyed by that entry, so a post asked
   again is answered rather than repeated; the core keeps a notice once per id. Answers the
   core's outcome."
  [p ws-id n]
  (wcore/act! p ws-id {:command :post-notice :notice (str "landing-renewed/" n)
                       :text (str "The person pressed Try again at the refused landing "
                                  "(entry " n "): their Land stands. What to direct, "
                                  "if anything, is said under Recipe below, and only there.")}
              {:key (str "renewed/" (name p) "/" ws-id "/" n)}))

(defn ^{:malli/schema [:=> [:cat :project/id] :any]}
  renewal-wakes!
  "Post again the notice of each Try again whose post committed nothing after its :renewed did:
   for every open workstream of `project` placed at a refused landing (`pipeline/of`) whose newest
   :renewed no refusal follows, while the core holds the :merge grant and no notice for that
   :renewed, and the landing queue is not moving its change on (`landing/underway`) — one it holds
   at :needs-work or :asks-person moves only when somebody is told. And, the same way, the notice
   of each phase opened whose post committed nothing after its :phase-gate did
   (`tell-phase-opened!`). What one workstream's post throws is said, and stops no other."
  [project]
  (let [p (keyword (name project))]
    ;; inside one read of the project (`cws/over-project`), so each workstream read below asks nothing more
    (cws/over-project p (fn [_]
     (doseq [w (cws/project-records p {:open? true})
             :when (some #(= :phase-gate (:kind %)) (:entries w))]
       (try-tell-phase-opened! p (:id w)))
     (doseq [w (cws/project-records p {:open? true})
            :let [id (:id w)]
            :when (some #(= :renewed (:step %)) (cws/entries-of p id :landing))
            :let [refusal (:refusal (pipeline/of p id))
                  n       (:renewed refusal)]
            :when (and n (zero? (:in-a-row refusal)))
            :let [st (wcore/state p id)]
            :when (and (contains? (:grants st) :merge)
                       ;; one the landing queue moves on is landed from there, told to nobody
                       (not (contains? landing/underway (get-in st [:queued-landing :step])))
                       (not (contains? (:notices st) (str "landing-renewed/" n))))]
      (try (wcore/committed! (renewal-notice! p id n))
           (catch Exception e
             (println "nido: the Try again notice of" (str (name p) "/" id) "was not posted —" (ex-message e)))))))))

(defn- answer-refusal!
  "The person's answer to a landing their Land granted and nido could not land three times in a
   row, while that is still what is owed (`pipeline/of` owes :answer-refusal, placed by the refusal
   the click names, and the core holds the :merge grant). Try again appends a :landing :renewed —
   the person's act, which leaves the grant held, so the refusals in a row start again — and posts
   the conductor a notice keyed by that entry, since no unit turn's end will wake it. The notice
   is posted after the entry commits, so one that committed nothing is posted again by
   `renewal-wakes!`, and a Try again pressed again over that same refused landing, with no refusal
   since the :renewed, posts the notice for that entry again — the key answers it once the core
   holds it. Send back passes the person's word to the conductor, which records the :sent-back."
  [project ws-id action-id payload]
  (let [p       (keyword (name project))
        pos     (pipeline/of p ws-id)
        merge?  (contains? (:grants (wcore/state p ws-id)) :merge)
        owed?   (and merge? (= :answer-refusal (get-in pos [:next :stage])))
        renewed (get-in pos [:refusal :renewed])
        notice! #(if (landing-underway? p ws-id)
                   {:decision :renewed}
                   (core-decision (renewal-notice! p ws-id %) :renewed))]
    (cond
      ;; Renewed already, no refusal since: the notice for that :renewed, again.
      (and merge? (= :try-again action-id) renewed
           (zero? (get-in pos [:refusal :in-a-row] -1))
           (= (click-seq payload) (:placed-by pos)))
      (notice! renewed)

      (not owed?) {:decision :core-refused :because "no refused landing waits on you"}

      (= :send-back action-id)
      (core-decision (wcore/act! p ws-id {:command :post-chat :message (str "m-" (random-uuid))
                                          :text (str "Send it back for rework: nido could not land it after "
                                                     (get-in pos [:refusal :in-a-row]) " refusals in a row, "
                                                     "and I am not trying again.")})
                     :posted)

      (not= (click-seq payload) (:placed-by pos)) {:decision :option-stale}

      :else
      ;; Decided again under the append lock that writes it, so a click read against a ledger a
      ;; newer refusal or renewal has moved since appends nothing.
      (if-let [n (cws/appending! p ws-id
                                 (fn [{:keys [append!]}]
                                   (let [now (pipeline/of p ws-id)]
                                     (when (and (= :answer-refusal (get-in now [:next :stage]))
                                                (= (click-seq payload) (:placed-by now)))
                                       (append! {:kind :landing} (pr-str {:format :landing :step :renewed}))))))]
        (notice! n)
        {:decision :option-stale}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any [:? :any]] :map]}
  resolve-gate!
  "Apply a gate follow-action, dispatching on `action-id`. A workstream-less ws-id is a no-op —
   {:decision :no-workstream}.
     :promote -> set-stage! :in-progress   :dismiss -> off-radar (ticket + ws :dismissed)
     :drop    -> close! :dropped            :done    -> set-stage! :done
     :apply   -> apply! the verdict with the answers `payload` carries and record the
                 acceptance, iff `payload` still names the latest report
     :defer   -> apply! it with every question left open, under the same check
     :reply   -> answer a conductor's escalation with `payload`, else resume! the
                 parked agent with it
     :option-a … :option-f -> resume! with the blocker branch that letter names,
                              iff `payload` still names the latest report
     :answer-questions -> record one answer per question of a blocker asking several, and
                          resume with them all, iff `payload` {:seq :answers} still names it
     :assert-gate -> advance-phase! with `payload` as the gate's evidence
     :land    -> queue the published PR on the merge lane, iff `payload` still names
                 the record the landing is owed over
     :retry-start -> hand a unit's failed session start back to the core (`core-resolve!`)
     :approve-recipe / :close-drain / :land-slice -> the drain's acts (`drain-act!`, `drain-land!`)
   A lettered option, :reply or :answer-questions with no question the core asks, on a workstream
   the ledger holds owed a blocker, records the answer on the ledger (`answer-blocker!`).
     :restore -> restore! (clear ticket status + reopen at :triaging)

   `payload` is whatever the click carried besides its id, and what that is
   depends on the action: the reply text for :reply, the evidence for :assert-gate,
   and the :seq of the report the button was rendered from for every id
   position-carrying-action? names — for :apply, {:seq <that> :answers [<letter or
   nil per question>]} when the gate asked questions, else the :seq alone.
   Every other action resolves entirely nido-side and ignores it.
   Returns the resolver's result map."
  ([project ws-id action-id] (resolve-gate! project ws-id action-id nil))
  ([project ws-id action-id payload]
   (cond
     (nil? (cws/read-ws project ws-id)) {:decision :no-workstream}

     ;; An answer is resolved at the source its card was built from, which the click carries —
     ;; a ledger record (here, `answer-blocker!`, which refuses one no longer owed) or a core
     ;; ask's id (`core-resolve!`, which refuses one no longer open) — never redirected to the
     ;; other. A click naming neither (the CLI) is a ledger answer while the ledger owes a
     ;; blocker and the core asks nothing.
     (and (or (option-action? action-id) (#{:reply :answer-questions} action-id))
          (not (click-ask payload))
          (or (click-seq payload)
              (and (not (core-asking? project ws-id))
                   (pipeline/owed-blocker (keyword (name project)) ws-id))))
     (answer-blocker! project ws-id action-id payload)

     ;; A drain's acts, as the drains page makes them: approve its recipe, close it, land a slice.
     (= :approve-recipe action-id) (drain-decision (drain-act! project ws-id :approve payload))
     (= :approve-claim action-id)  (drain-decision (drain-act! project ws-id :approve-claim payload))
     (= :close-drain action-id)    (drain-decision (drain-act! project ws-id :close nil))
     (= :land-slice action-id)
     (drain-decision (try {:ok (drain-land! (keyword (name project)) ws-id)}
                          (catch clojure.lang.ExceptionInfo e {:refused (ex-message e)})))

     ;; The person's answer to the third refusal in a row: try again under their Land, or send
     ;; the work back.
     (#{:try-again :send-back} action-id) (answer-refusal! project ws-id action-id payload)

     ;; Coordination is the core's: every action it answers is the person's command to it.
     (contains? #{:reply :withdraw :wake :land :retry-start :promote :done :drop :answer-questions} action-id)
     (or (core-resolve! project ws-id action-id payload) {:decision :core-refused :because "nothing to do"})

     ;; Not a `case` branch: the id set is derived from report/option-letters, and case needs
     ;; literals — spelling six of them here is a second copy of that vector.
     (option-action? action-id)
     (core-resolve! project ws-id action-id payload)

     :else
     (case action-id
       ;; An Accept answers every question it was shown, open ones as nil: one that carried no
       ;; answers answers none, so a report that asks is refused it — only Defer leaves all open.
       :apply   (apply! project ws-id (if (map? payload)
                                        {:at-seq (:seq payload) :answers (vec (:answers payload))}
                                        {:at-seq payload :answers []}))
       :defer   (apply! project ws-id {:at-seq payload})
       :assert-gate  (advance-phase! project ws-id payload)
       :restore      (restore! project ws-id)
       :dismiss      (dismiss! project ws-id)
       (throw (ex-info "Unknown gate action" {:action-id action-id :ws-id ws-id}))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:? [:map [:brief {:optional true} [:maybe :string]]
                                                                   [:unit {:optional true} :string]]]] :map]}
  activate!
  "Hand `ws-id` to the core for a person: their :activated entry on its ledger — the grant every
   recipe gate reads (the core's code hold, the conductor's recipe lines, nido:owed, review,
   land:check) — then their command opening its unit — named `:unit`, else for the workstream —
   whose session the core provisions, named for the unit, never one already up. Given `:brief`,
   that is the unit's first turn, run once its session is ready; without one the conductor hears
   the session ready and decides what it is for. The entry is written first, so that first turn
   already starts under the recipe's hold. Activating twice changes nothing, but records the
   grant when an earlier activation left the ledger without it. Answers {:ws-id :already?};
   throws when the workstream is closed or the core refuses."
  [project ws-id & [{:keys [brief unit] :or {unit ws-id}}]]
  (let [p        (keyword (name project))
        already? (volatile! false)
        o        (volatile! nil)]
    ;; The unit is opened under the ledger's append lock, once the grant stands, so no close lands
    ;; between the grant and the core's open.
    (cws/activate! p ws-id nil
                   (fn [_]
                     (vreset! already? (contains? (:units (wcore/state p ws-id)) unit))
                     (when-not @already?
                       (vreset! o (wcore/act! p ws-id (cond-> {:command :open-unit :unit unit :project (name p)
                                                               :goal (intent-goal p ws-id)}
                                                        brief (assoc :first-job {:spec {:instructions brief}}))))))
                   unit)
    (when (and @o (not (wcore/admitted? @o)))
      (throw (ex-info (str "the core refused — " (or (some-> (get-in @o [:refused :reason]) name) (:error @o)))
                      {:ws-id ws-id :outcome @o})))
    {:ws-id ws-id :already? @already?}))

(defn ^{:malli/schema [:=> [:cat :project/id :session/name :string] :workstream/id]}
  start-goal!
  "Start work on a goal: a workstream minted for it, handed to the core with `brief` as its unit's
   first turn, in a session named `session` that the core provisions. The way an exploration
   becomes nido's work — its findings go in the brief, never a session already up. Answers the
   workstream's id; throws when the core refuses, leaving the minted workstream behind."
  [project session brief]
  (let [p  (keyword (name project))
        id (:id (cws/create! p {:external-refs []}))]
    (activate! p id {:brief brief :unit session})
    id))

(defn- pause-of
  "The person's pause the pane shows, or nil when none stands: the ledger's standing pause as
   {:at :note}, else {} when the board row `row` reads paused all the same — the core holds every
   open unit — so the pane offers Resume exactly when the board reads Paused."
  [project ws-id w row]
  (if-let [p (cws/pause w)]
    {:at (:at p) :note (:note (cws/entry-at-seq project ws-id (:seq p)))}
    (when (get-in row [:status :paused]) {})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string]] :map]}
  pause!
  "Pause `ws-id` for a person — their choice not to push it forward for now. Both records of it
   are written together: the ledger's :paused, with `note`, which the pane and the pipeline read,
   and each open unit held by their command to the core, so no turn starts on it — under the
   ledger's append lock once the pause stands, so no resume lands between. Answers {:ws-id}."
  [project ws-id note]
  (cws/pause! project ws-id note
              (fn [_]
                (doseq [u (vals (:units (wcore/state project ws-id))) :when (= :open (:status u)) :when (not (:held? u))]
                  (wcore/act! project ws-id {:command :hold-unit :unit (:id u)}))))
  {:ws-id ws-id})

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  resume!
  "Lift the person's pause on `ws-id`, whichever record carries it: a standing ledger :paused
   answered with :resumed — including one written before the core held anything — and each held
   unit released by their command to the core, under the ledger's append lock once the pause is
   lifted, so no pause lands between. Answers {:ws-id}."
  [project ws-id]
  (cws/resume! project ws-id
               (fn [_]
                 (doseq [u (vals (:units (wcore/state project ws-id))) :when (:held? u)]
                   (wcore/act! project ws-id {:command :release-unit :unit (:id u)}))))
  {:ws-id ws-id})

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string]] :map]}
  deactivate!
  "Take nido's recipe off `ws-id` for a person: their :deactivated entry on its ledger — so its
   designs stop gating its landing and nothing is owed on it — and each open unit held by their
   command to the core, so no turn starts on it until they release it (`resume!`) — under the
   ledger's append lock once the recipe is off, so no activation lands between. Answers {:ws-id
   :was?}, :was? false when no open unit was running free."
  [project ws-id session]
  (let [was? (volatile! false)]
    (cws/deactivate! project ws-id session
                     (fn [_]
                       (let [open (filter #(and (= :open (:status %)) (not (:held? %)))
                                          (vals (:units (wcore/state project ws-id))))]
                         (vreset! was? (boolean (seq open)))
                         (doseq [u open] (wcore/act! project ws-id {:command :hold-unit :unit (:id u)})))))
    {:ws-id ws-id :was? @was?}))



(defn ^{:malli/schema [:=> [:cat :project/id :session/name :map] :any]}
  start!
  "Bring session `session-name` up for a person, recorded as no work — a workstream's session is
   the core's to provision. One a workstream's unit already holds comes up on that workstream's
   runtime, unless `opts` name a :runtime-key; any other on its own. Heavy and slow: surfaces wrap it in their own
   progress UI. Idempotent on a live session. `project` may be a keyword or string; `opts` are
   lifecycle/up!'s."
  [project session-name opts]
  (lifecycle/up! session-name
                 (let [held-by (when-not (:runtime-key opts)
                                 (cws/of-session (keyword (name project)) session-name))]
                   (cond-> (assoc opts :project (name project))
                     held-by (assoc :runtime-key held-by)))))


(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  open-target
  "Where `open` lands for a workstream: the session of an open unit the core has ready, else of
   any unit it has ready, else nil — the latest unit first. Returns {:project :session}."
  [project ws-id]
  (let [ss   (rseq (cws/sessions project ws-id))
        up?  #(= :ready (:status %))
        pick (or (first (filter #(and (:open? %) (up? %)) ss)) (first (filter up? ss)))]
    (when pick {:project project :session (:name pick)})))



(defn ^{:malli/schema [:=> [:cat :project/id [:? :any]] :any]}
  facet-dimensions
  "Ordered facet keys (kebab keywords) for `source` in `project`. :notion and :all
   resolve to the configured Notion dimensions (today the only configured source);
   other sources have none yet. 1-arity = project-wide (:all).

   The 2-arity `source` dispatch has no production caller today — the TUI's three
   call sites (tui.clj) all use the 1-arity, and server/facet-dims-for (the web
   caller) was deleted with the source/facet chips. Kept for the TUI's later
   migration onto the band model; do not remove."
  ([project] (facet-dimensions project :all))
  ([project source]
   (if (contains? #{:all :notion} source)
     (mapv notion/normalise-property-name (views/facet-properties project))
     [])))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  grouped-rows
  "Flat seq of every workstream row in a `work/grouped` map (all board bands).

   No production caller today (views/facet-rows, its last one, is gone with the
   source/facet chips) — but it is load-bearing as a test oracle: it is the
   independent traversal work_test.clj's board-bands-covers-every-driven-row-exactly-once
   cross-checks board-bands against, so a one-sided edit to either breaks that test.
   Do not delete as 'unused'."
  [grouped]
  (concat (:incoming grouped)
          (get-in grouped [:triage :in-flight])
          (get-in grouped [:triage :queued])
          (:in-progress grouped)
          (:shipping grouped)
          (:awaiting-gate grouped)
          (:winding-down grouped)
          (:dismissed grouped)))

(defn- facet-row-values
  "The value(s) a row carries for facet `k`, as a seq (vector facets expand to
   their elements; a scalar yields a 1-seq; absent/empty yields nil)."
  [k row]
  (let [v (get-in row [:facets k])]
    (cond (nil? v) nil
          (coll? v) (seq v)
          :else [v])))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword] :any]}
  facet-values
  "Ordered distinct values present for facet `k` across the project's non-done
   workstreams, with :unclassified appended when any such row lacks a value."
  [project k]
  (let [rows (if-let [p (held-project project)]
               (into [] (mapcat val) (:by-stage p))
               (remove #(= :done (:stage %)) (list-workstreams project)))
        present (->> rows (mapcat #(facet-row-values k %)) distinct vec)
        any-missing? (some #(nil? (facet-row-values k %)) rows)]
    (cond-> present any-missing? (conj :unclassified))))

(defn ^{:malli/schema [:=> [:cat :map :map] :boolean]}
  facet-match?
  "True when `row` satisfies every active selection in `facet-filter`. A value of
   :all (or absent) does not constrain. :unclassified matches a row missing that
   facet. A scalar/vector facet matches by =/contains?."
  [facet-filter row]
  (every?
   (fn [[k v]]
     (or (= v :all)
         (let [vals (facet-row-values k row)]
           (if (= v :unclassified)
             (nil? vals)
             (boolean (some #(= v %) vals))))))
   facet-filter))

(defn ^{:malli/schema [:=> [:cat :project/id [:? [:set :string]]] :any]}
  live-session-names
  "Set of session names for `project` that are up — of `names` alone when given, no other session's
   liveness being asked — as the core knows it: the members of the
   project's Sessions `domain/session-members-up` reads as up — a member that runs no service while
   it is one, and one whose Session has a service Job running. THE liveness oracle of the surfaces: the TUI, the
   board's held rows and winding-down band, the pane's machine facts and bring-down! read this one
   fn; the session band's own mechanics read the registry. Read through the replica's copy of the
   project's Session streams (`session:<project>/…`, their own project as the store keys them), so a
   render reading it is told when a Session moves, and a sweep inside a feed-backed view that is
   current reads nothing of the core for it [records-read-from-core-sweep].

   A runtime brought up before its services ran as Jobs (2026-12-08) opened none, so the core
   cannot say whether it runs: its serving members are probed on their ports as before, until it
   is brought up again. Look back: none should remain past 2026-12-25."
  ([project] (live-session-names project nil))
  ([project names]
   (into #{}
         (comp (map (fn [[_ st]] (cond-> st names (update :members select-keys names))))
               (filter #(seq (:members %)))
               (mapcat (fn [st]
                         (domain/session-members-up
                          st (fn [m] (boolean (some #(and (pos-int? %) (proc/tcp-open? %))
                                                    [(:app-port m) (:nrepl-port m)])))))))
         (:states (replica/project (str "session:" (name project)) [])))))

(defn- activation-unit
  "The unit workstream `ws-id`'s newest activation opened, as its entry names it; one that names
   none opened the unit named by the workstream's id."
  [project ws-id]
  (or (some->> (:entries (cws/read-ws project ws-id)) (filter #(= :activated (:kind %))) last :seq
               (cws/entry-at-seq project ws-id) :unit)
      ws-id))

(defn- person-session
  "The session of workstream `ws-id` a person works in, as the core holds its units: of the open
   units no trigger opened, the one holding `registered` (the session the runtime was registered
   under), else the workstream's own (its activation's unit, `activation-unit`), else the only one.
   nil when none is, or when several are and none of those picks one — a revive offered is never a
   guess."
  [project ws-id registered]
  (let [own  (activation-unit project ws-id)
        mine (into #{} (keep #(when (and (:open? %) (not (:trigger %))) (:id %)))
                   (cws/units project ws-id))
        ss   (filterv #(and (mine (:unit %)) (:name %)) (cws/sessions project ws-id))]
    (or (some #(when (= registered (:name %)) %) ss)
        (some #(when (= own (:unit %)) %) ss)
        (when (= 1 (count ss)) (first ss)))))

(defn ^{:malli/schema [:=> [:cat] :Unsettled]}
  owed-revivals
  "The unsettled casualties a person is owed a revive of — one per workstream. A casualty whose
   runtime key names a workstream is owed while that workstream is open and holds a session a
   person works in (`person-session`: an open unit no trigger opened, on a workstream that is no
   drain's slice) and carries that session, with its worktree, even when the runtime was last
   registered under another (its conductor's): a workstream only Runs worked is the daemon's to
   account for, a slice its drain's, and a conductor the conduct pass's to start. A casualty whose workstream
   cannot be read, or that names none, is owed nothing: every revive offered is known to be an
   open workstream holding a person's session."
  []
  (let [{:keys [casualties] :as unsettled} (casualties/unsettled)
        owed (keep (fn [{:keys [project runtime-key] :as c}]
                     (let [p (keyword project)
                           w (when runtime-key (try (cws/read-ws p runtime-key) (catch Exception _ nil)))]
                       (cond
                         (nil? w)          nil
                         ;; the core closes it before its ledger says so; one that cannot be read is owed nothing
                         (try (cws/shut? p runtime-key) (catch Exception _ true)) nil
                         (rdrain/slice? w) nil
                         :else
                         (when-let [s (try (person-session p runtime-key (:session c))
                                           (catch Exception _ nil))]
                           (let [wt (try (:wt-path (lifecycle/session-coords (:name s) {:project project}))
                                         (catch Exception _ nil))]
                             ;; Its own worktree or nothing: the one the casualty was registered
                             ;; under may be another session's.
                             (when wt
                               (assoc c :session (:name s) :worktree (str wt))))))))
                   casualties)]
    (assoc unsettled :casualties
           (->> owed
                (reduce (fn [[seen acc] c]
                          (let [k [(:project c) (or (:runtime-key c) (:instance-id c))]]
                            (if (seen k) [seen acc] [(conj seen k) (conj acc c)])))
                        [#{} []])
                second))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  bring-down!
  "Down every live session of a workstream — the winding-down band's one action.
   Synchronous and slow (lifecycle/down! per session); callers own async + UI
   optimism. Returns {:downed [names]}."
  [project ws-id]
  (let [live  (live-session-names project)
        names (->> (cws/sessions project ws-id)
                   (map :name)
                   (filterv live))]
    (doseq [n names]
      (lifecycle/down! n {:project (name project)}))
    {:downed names}))

(defn ^{:malli/schema [:=> [:cat :project/id :Path] [:vector :map]]}
  machine-rows
  "Machine facts for every worktree of one project: registry entry, liveness as the core knows it
   (`live-session-names`),
   RSS for the repl JVM + PG, and the configured heap ceiling. No UI-optimistic
   state — that is a surface concern injected by callers that need it.

   The RSS is the runtime's, which every session on it shares, and the PG's, which in shared mode
   every session of the project shares: :runtime and :pg-pid name what each was read from, so a
   sum across rows counts each once."
  [project-name project-dir]
  (let [base     (lifecycle/worktrees-dir project-name project-dir)
        registry (sstate/read-registry)
        up       (live-session-names project-name)]
    (when (fs/exists? base)
      (->> (fs/list-dir base)
           (filter fs/directory?)
           (map (fn [d]
                  (let [nm       (str (fs/file-name d))
                        wt-path  (str d)
                        entry    (get registry wt-path)
                        live?    (contains? up nm)
                        iid      (:instance-id entry)
                        repl-rss (when (and live? (:repl-pid entry))
                                   (proc/rss-bytes (:repl-pid entry)))
                        session  (when (and live? iid) (sstate/read-session iid))
                        pg-pid   (when session
                                   (get-in session [:service-states :pg :pg-pid]))
                        pg-rss   (when (and live? pg-pid) (proc/rss-bytes pg-pid))
                        heap-max (when session
                                   (get-in session [:context :session :jvm :heap-max]))]
                    {:name nm :wt-path wt-path :entry entry :live? live?
                     :runtime iid :pg-pid pg-pid
                     :repl-rss repl-rss :pg-rss pg-rss :heap-max heap-max})))
           (sort-by :name)))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :map]}
  machine-facts
  "Machine facts for `names` (sessions of `project`), keyed by session name.
   The workstream pane's per-session ports/RSS/heap column feed."
  [project names]
  (let [dir  (:directory (get (project/list-projects) (name project)))
        keep (set names)]
    (into {}
          (for [{:keys [name entry live? runtime pg-pid repl-rss pg-rss heap-max]}
                (machine-rows (clojure.core/name project) dir)
                :when (contains? keep name)]
            [name {:live? live? :url (:url entry)
                   :pg-port (:pg-port entry) :nrepl-port (:nrepl-port entry)
                   :app-port (:app-port entry) :runtime runtime :pg-pid pg-pid
                   :repl-rss repl-rss :pg-rss pg-rss :heap-max heap-max}]))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  all-grouped
  "[{:project <string> :grouped <grouped-map>} …] across every registered
   project (mirrors all-gates). A project that can't be read contributes
   nothing rather than failing the board.

   While this process holds its rows, a project whose rows are not held yet (`held?`) is
   `{:project <string> :loading? true}`: its first build is the sweep's to make, so a render
   never waits on it, and the board draws it as loading rather than as a project with no
   workstreams."
  []
  (->> (project/list-projects)
       (keep (fn [[pname _]]
               (if (and (holding?) (not (held? pname)))
                 {:project (name pname) :loading? true}
                 (try {:project (name pname) :grouped (grouped pname)}
                      (catch Throwable _ nil)))))
       vec))

(defn- scope-keep
  "Keep only entries whose :project matches `scope` (no-op on \"all\")."
  [scope xs] (if (= "all" scope) xs (filterv #(= scope (:project %)) xs)))

(defn ^{:malli/schema [:=> [:cat :map] :Screen]}
  screen
  "The single pure derivation from view-state to the screen-model. Every render
   site (full page + SSE poll, overview + detail) renders a slice of THIS value,
   so they cannot disagree. `data` injects what only IO can produce:
     :groups  (all-grouped)  :gates / :unavailable (read-gates)  :pending (#{\"project/ws-id\"} optimistic bridge keys)
     :winddown-pending (#{\"project/ws-id\"} optimistic bridge keys for pending bring-down!s).
   Selection detail is attached by the caller (needs work/workstream + dev-states).

   NO row filtering: the board selects BANDS (board-bands), never rows —
   filtering here is what hid every :in-progress row behind the source chip's
   `source=notion` default."
  [{:keys [scope] :or {scope "all"}}
   {:keys [groups gates unavailable pending winddown-pending]
    :or {groups [] gates [] pending #{} winddown-pending #{}}}]
  (let [scoped     (->> (scope-keep scope groups)
                        (mapv (fn [{:keys [project] :as g}]
                                (if (:loading? g)
                                  g
                                  (update-in g [:grouped :winding-down]
                                             (fn [rows]
                                               (mapv #(assoc % :pending?
                                                             (contains? winddown-pending
                                                                        (str project "/" (:ws-id %))))
                                                     rows)))))))
        kept-gates (->> (scope-keep scope gates)
                        (mapv (fn [g] (assoc g :pending?
                                             (or (boolean (:working? g))
                                                 (contains? pending (str (:project g) "/" (:ws-id g))))))))]
    {:scope       scope
     :groups      scoped
     :gates       kept-gates
     ;; The projects whose gates could not be read (`read-gates`), so Needs you says so rather
     ;; than reading as nothing waiting.
     :unavailable (or unavailable {})}))

;; ── the acts a surface performs on the work plane ────────────────────────────
;;
;; The TUI and the dashboard reached `lane.pickup` and `lane.findings` directly for these. Each
;; one IS work-plane vocabulary — resolve a pasted ref into a workstream, file a findings round on
;; one — so it belongs at this altitude
;; rather than behind a require of the lane that happens to implement it today.

(def arc-stages
  "The stages a unit of work travels, in order. The plane naming its own spine — a surface
   deciding whether a key is a stage should ask the work plane, not the lane that happens to
   compute the arc today."
  pipeline/unit-stages)

(def arc-rows
  "The rows the pane's arc block draws, in order: the arc's stages, then the Land rung past
   them — which is no stage. What a surface checks a row key it was handed against."
  (conj arc-stages :land))

(defn ^{:malli/schema [:=> [:cat :project/id :string :NotionToken] :map]}
  pickup!
  "Resolve a pasted Notion URL / page-id / BR-#### and start its ticket: its workstream
   activated, its impl session brought up."
  [project input token]
  (let [r (resolve-ref project input token)]
    (cond
      (:error r) {:decision :unresolved :error (:error r)}
      ;; An unaccepted Slack proposal holds the ticket: only accepting it at its gate starts it.
      (tickets/held-by-gate? project (:id r)) {:decision :unresolved :error :awaiting-gate :ref r}
      :else (start-ticket! project r))))

(def start-intent-trigger
  "The leg a described intent is enqueued at. Named here because a surface asking whether a
   description would actually be processed is asking about this specific trigger's breaker, and
   neither side should hardcode the answer."
  :start-intent)

(defn ^{:malli/schema [:=> [:cat :project/id :string] :map]}
  start-intent!
  "Start work from a description: enqueue it at the project's `:start-intent` leg. The daemon
   resolves the envelope into a ref-less workstream and a session holding the text as its first
   message, where the agent establishes the workstream's `:intent` — or halts on a `:blocker`
   asking what the description did not say.

   Resolves the leg BEFORE writing anything. A project declaring no `:start-intent` trigger is
   refused here, with the leg named, rather than by an envelope the daemon drains, routes to
   nothing and drops to stderr — where the person who typed the description would never see it.
   That refusal is also the whole of phase one: the bar ships before any project declares the
   leg, and answering `:no-leg` is what makes that state habitable rather than half-built.

   Writes no workstream and no `:intent`. Both belong to what the envelope starts, not to the
   act of starting it."
  [project text]
  (let [text (str/trim (str text))]
    (cond
      (str/blank? text)
      {:decision :blank :trigger start-intent-trigger}

      (nil? (triggers/find-by-name (triggers/load-for-project project) start-intent-trigger))
      {:decision :no-leg :trigger start-intent-trigger}

      :else
      {:decision :queued
       :trigger  start-intent-trigger
       :queued   (queue/enqueue! {:target  {:project (keyword (name project))
                                            :trigger start-intent-trigger}
                                  :payload {:description text}})})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :map]}
  file-findings!
  "File a staging findings round on a shipped workstream. `opts` = {:items […] :staging-ref?
   :note? :session?}. Appends the event, seeds the tracker, reopens to :in-progress, on the ledger
   and in the core, and then says what is to hear of it: for a ticket it started again its unit is
   opened, whose session coming up wakes the conductor; any other activated workstream's conductor
   is told of the round. One never activated has no conductor, and waits for the person."
  [project ws-id opts]
  (let [r (findings/file! project ws-id opts)]
    (wcore/act! project ws-id {:command :reopen-workstream})
    (cond
      (= :started (get-in r [:start :decision]))
      (core-resolve! project ws-id :promote nil)

      (= :activated (cws/activation (cws/read-ws project ws-id)))
      ;; By the entry, not the round's number, which a new generation counts from 1 again: the core
      ;; keeps a notice's id once for the workstream's life.
      (tell-conductor! project ws-id (str "findings/entry-" (:seq r))
                       (str "The person filed findings round " (:round r) " on this workstream.")))
    r))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int :string [:maybe :string]] :map]}
  finding-done!
  "The person marks finding `id` done, `by` naming what fixed it — a PR or a commit — or nil, which
   records that the person said so. `round` names its findings round by the seq of the entry that
   filed it, since a new generation numbers its rounds from 1 again. The same :findings-resolved
   entry an agent records (`findings/resolve!`), so the round's last one lets the work go on, and an
   activated workstream's conductor is told of it. Answers {:open #{ids still open}}, with
   :unsettled why when the finding is recorded but the workstream could not be returned to its phase
   gate, and :untold why when the core did not take the conductor's notice; or {:refused why} —
   another round is the newest, or the finding is not open in it — recording nothing."
  [project ws-id round id by]
  (let [{:keys [refused unsettled open] n :round}
        (try (findings/resolve! project ws-id [id]
                                (or (some-> by str/trim not-empty) "the person, from the dashboard")
                                {:person? true :filed-at round})
             (catch clojure.lang.ExceptionInfo e
               (if-let [recorded (:recorded (ex-data e))]
                 (assoc recorded :unsettled (ex-message e))
                 (throw e))))]
    (if refused
      {:refused refused}
      ;; the finding is recorded by now, so nothing below is a refusal of it
      (let [untold (try
                     (let [w (cws/read-ws project ws-id)]
                       (when (and (nil? (cws/closure w)) (= :activated (cws/activation w)))
                         (tell-conductor! project ws-id (str "findings/entry-" round "/done/" id)
                                          (str "The person marked finding " id " of round " n " done"
                                               (if (empty? open) "; none of the round is left open."
                                                   (str "; " (count open) " left open."))
                                               (when unsettled (str " But " unsettled "."))))))
                     (catch Exception e (or (ex-message e) "the core could not be asked")))]
        (cond-> {:open open}
          unsettled (assoc :unsettled unsettled)
          untold    (assoc :untold untold))))))

;; ── drains ──────────────────────────────────────────────────────────────────

(defn- drain-observed
  "What runs on each workstream of `ws-ids` — a drain and its slices — keyed by ws-id: view-activity's
   `of` over each one's observation, composed as a board row's :doing is (`observation`, settled as
   `row-settled?` says), a drain and a slice sitting on the :drained band. A workstream whose
   reading throws reads as nothing running."
  [project ws-ids]
  (into {}
        (for [id ws-ids
              :let [a (try
                        (let [w       (cws/read-ws project id)
                              cw      (core-of project id)
                              closed? (row-settled? w (some-> w cws/closure) cw)
                              facts   (when-not closed? (pipeline/status project id))]
                          (act/of (observation project id cw closed? :drained facts)))
                        (catch Throwable _ nil))]]
          [id (cond-> {:engagement (or (:engagement a) :settled)}
                (:doing a) (assoc :doing (:doing a))
                (:live a)  (assoc :live true)
                (:stuck a) (assoc :stuck true))])))

(defonce ^:private !censuses
  ;; [project ws-id] → {:running? bool :started-at iso :outcome take-census!'s answer :at iso}:
  ;; the person's takes of a drain's census in this process, at most one running per drain.
  (atom {}))

(defn- drain-ids
  "Drain `ws-id` and every slice its records name."
  [project ws-id]
  (let [w (cws/read-ws project ws-id)]
    (cons ws-id (when (and w (rdrain/drain? w)) (map :ws-id (rdrain/slices w))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  drain
  "One drain as its page shows it: view-drains' value with what runs on the drain and on each of
   its slices, composed from view-activity's reading of each row as the board composes it — and
   :take, the person's newest take of its census in this process ({:running? :started-at :outcome
   :at}, `drain-census!`), when there is one; nil when it is no drain."
  [project ws-id]
  (let [project (keyword (name project))]
    (some-> (drains-view/drain project ws-id (drain-observed project (drain-ids project ws-id)))
            (cond-> (get @!censuses [(name project) ws-id])
              (assoc :take (get @!censuses [(name project) ws-id]))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:vector :map]]}
  drains
  "Every open drain, as the drains index shows it (`view.drains`), across every project — or the
   one `scope` names, when it names one other than \"all\" — with what runs on each and its
   slices. A project whose drains cannot be read is listed with why, as {:project p :unreadable
   message}, never as having none."
  [scope]
  (vec (mapcat (fn [[pname _]]
                 (when (or (nil? scope) (= "all" scope) (= scope pname))
                   (let [project (keyword pname)]
                     (try
                       (let [ids (mapcat #(drain-ids project %) (source-drain/open-drains project))]
                         (drains-view/drains project (drain-observed project ids)))
                       (catch Throwable t
                         [{:project pname :unreadable (or (ex-message t) (str (class t)))}])))))
               (project/list-projects))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id fn?] :map]}
  drain-census!
  "The person's take of a drain's census now: source-drain's take-census! through `read` — the
   drain's reading on main, which the caller supplies — started off the request, at most one at a
   time per drain in this process. Answers {:started true}, or {:running true} when one is already
   running."
  [project ws-id read]
  (let [k       [(name project) ws-id]
        started (clock/now-iso)
        [old _] (swap-vals! !censuses
                            (fn [m] (if (get-in m [k :running?]) m
                                        (assoc m k {:running? true :started-at started}))))]
    (if (get-in old [k :running?])
      {:running true}
      (do (future
            (let [r (try (source-drain/take-census! (keyword (name project)) ws-id read)
                         (catch Throwable t {:failed :take-failed :detail (ex-message t)}))]
              (swap! !censuses assoc k {:running? false :started-at started
                                        :outcome r :at (clock/now-iso)})))
          {:started true}))))

(defn ^{:malli/schema [:=> [:cat :string :map] :map]}
  start-drain!
  "The person starting a drain from the drains page in `project`: `:exit` the exit criterion, and
   what established the pattern — `:established-by-ws` a workstream, else `:established-by-commit`
   a landed commit. Answers {:ok ws-id} or {:refused message}, as `drain-act!` does."
  [project {:keys [exit established-by-ws established-by-commit]}]
  (let [blank? #(str/blank? (str %))]
    (cond
      (blank? project) {:refused "Name the project the drain belongs to."}
      (blank? exit)    {:refused "Name the drain's exit criterion."}
      (and (blank? established-by-ws) (blank? established-by-commit))
      {:refused "Name the workstream or the landed commit that established the pattern."}
      :else
      (try
        {:ok (drain-lane/start-drain!
              (keyword (name project))
              {:exit (str/trim (str exit))
               :established-by (if-not (blank? established-by-ws)
                                 {:ws-id (str/trim (str established-by-ws))}
                                 {:commit (str/trim (str established-by-commit))})})}
        (catch clojure.lang.ExceptionInfo e
          {:refused (ex-message e)})))))

(def ^:private drain-core
  "How lane-drain reaches the core: a drain's state, a notice to its conductor keyed by its event, a
   slice's unit opened on its brief, a slice's :merge grant given or spent, and a drain's workstream
   closed."
  {:state       (fn [project ws-id] (wcore/state project ws-id))
   ;; Each keyed also by the core state it is decided on: the writer answers a key with the outcome
   ;; first committed under it, a refusal included, so a key that outlived that state would replay
   ;; a close refused while a unit was open, or a notice refused while the drain was closed, after
   ;; the state moved. A retry over the same state is answered once; the domain keeps a notice once.
   ;; A notice the core committed nothing for is thrown (`wcore/committed!`), so the fire that
   ;; posted it is dispatched again. One the core already holds under id `k` is posted: the write
   ;; key hashes the state, which the post itself changed, so a fire dispatched again after a post
   ;; whose answer was lost asks under a new key and is refused :notice-exists — retried on every
   ;; pass, and never retired, until this read it as done.
   :notice!     (fn [project ws-id k text]
                  (try
                    (wcore/committed!
                     (wcore/act! project ws-id {:command :post-notice :notice k :text text}
                                 {:key (str "drain/" (name project) "/" ws-id "/" k "@"
                                            (hash (wcore/state project ws-id)))}))
                    (catch clojure.lang.ExceptionInfo e
                      (let [r (get-in (ex-data e) [:outcome :refused])]
                        (when-not (and (= :notice-exists (:reason r)) (= k (:notice r)))
                          (throw e))))))
   ;; A close retried — by the person, or by a wakes pass finding the ledger closed and the core
   ;; open — over the same state closes it once.
   :close!      (fn [project ws-id & [outcome]]
                  (wcore/act! project ws-id (cond-> {:command :close-workstream}
                                              outcome (assoc :outcome outcome))
                              {:key (str "drain/" (name project) "/" ws-id "/close@"
                                         (hash (wcore/state project ws-id)))}))
   :open-slice! (fn [project slice-id unit brief]
                  (let [r (wcore/act! project slice-id
                                      {:command :open-unit :unit unit :project (name project)
                                       :goal (str "slice " slice-id)
                                       :first-job {:spec {:instructions brief}}}
                                      {:key (str "slice/" (name project) "/" slice-id "/" unit)})]
                    (when-not (wcore/admitted? r)
                      (throw (ex-info (str "the core refused the slice's unit: " (pr-str (or (:refused r) (:error r))))
                                      {:reason :core-refused})))
                    r))
   ;; A slice's :merge grant, given here by the person or by nido: a slice lands by its drain,
   ;; never through the gate's Land, which grants only once a change's review passed. Keyed when nido requests it, so the request asked again is answered, not repeated.
   ;; A command the core committed nothing for is thrown, so the pass asks the same key again.
   :grant!      (fn [project slice-id by k]
                  (cond-> (wcore/act! project slice-id {:command :give-grant :grant :merge :by by}
                                      (if k {:key k} {}))
                    k wcore/committed!))
   :spend!      (fn [project slice-id k & [by]]
                  (cond-> (wcore/act! project slice-id (cond-> {:command :spend-grant :grant :merge} by (assoc :by by))
                                      (if k {:key k} {}))
                    k wcore/committed!))})

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  drain-fire!
  "Carry out one fire a drain source emitted (`lane-drain/handle-fire!`), reaching the core."
  [fire]
  (drain-lane/handle-fire! drain-core fire))

(defn ^{:malli/schema [:=> [:cat :project/id] :any]}
  drain-wakes!
  "The intake host's drain pass: wake each open drain's coordinator for each event it has not been
   woken for, then carry out nido's acts on each autonomous drain (`lane-drain/advance!`) — a
   landing granted or renewed, a drain closed on its observed exit — which nothing but this pass
   runs."
  [project]
  (let [woken (drain-lane/wakes! project drain-core)]
    (into woken (drain-lane/advance! project drain-core))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :map]}
  drain-land!
  "The person landing slice `slice-id` (`lane-drain/land!`)."
  [project slice-id]
  (drain-lane/land! drain-core project slice-id))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword [:maybe :string]] :map]}
  drain-act!
  "Carry out one of the person's acts on drain `ws-id` — from the drains page, the drain verbs, or a
   drain marked done: :approve the recipe proposal whose seq is `arg`, :reject the proposal `arg`
   names as `<seq> <reason>` — its seq, then the person's reason — :land the slice `arg`, :mode
   set the drain's mode to `arg`, autonomous or supervised (`lane-drain/set-mode!`),
   :approve-claim the drain's claim — `arg` the :design seq, then, in a canvas project, the
   canvas-only commit that landed it (`lane-drain/approve-claim!`) — or
   :close the drain, which closes it in the core too (`lane-drain/close!`, handed the drain-core
   map; every close of a drain comes through here) — `arg`, when given, the commit that graduated
   its computed generics to laws (D9). Answers {:ok result} or {:refused message}: a
   refusal names what the act's records did not support."
  [project ws-id act arg]
  (let [project (keyword (name project))]
    (try
      {:ok (case act
             :approve (drain-lane/approve! project ws-id (parse-long (str arg)))
             :approve-claim
             (let [[_ n commit] (re-matches #"\s*(\d+)\s*(\S*)\s*" (str arg))]
               (when-not n
                 (throw (ex-info "Name the claim to approve: its :design seq, then the commit that landed it where the project has a canvas" {})))
               (drain-lane/approve-claim! project ws-id (cond-> {:design (parse-long n)}
                                                          (seq commit) (assoc :commit commit))))
             :reject  (let [[_ n reason] (re-matches #"(?s)\s*(\d+)\s*(.*)" (str arg))]
                        (when-not n
                          (throw (ex-info "Name the proposal to reject, then the reason" {})))
                        (drain-lane/reject! project ws-id (parse-long n) reason))
             :land    (:slice (drain-land! project (str arg)))
             :mode    (drain-lane/set-mode! project ws-id (keyword (str arg)))
             :close   (drain-lane/close! drain-core project ws-id
                                         (when-not (str/blank? (str arg)) {:graduated (str/trim (str arg))})))}
      (catch clojure.lang.ExceptionInfo e
        {:refused (ex-message e)}))))

(def ^:private establish-core
  "How lane-establish reaches the core: an Establish workstream activated and its unit opened on
   its session's brief, a notice to its conductor keyed by its event and its state, as a drain's
   are, and its closing: each unit still open retired, then the workstream closed, keyed as a
   drain's close is — answering the outcome of the first command the core refused, else of the
   close."
  {:open!   (fn [project ws-id brief]
              (activate! project ws-id {:brief brief
                                        :unit  (str "establish-" (last (str/split ws-id #"-")))}))
   :notice! (:notice! drain-core)
   :state   (:state drain-core)
   :close!  (fn [project ws-id]
              (let [open    (->> (vals (:units (wcore/state project ws-id)))
                                 (filter #(= :open (:status %)))
                                 (map :id) sort)
                    retired (mapv #(wcore/act! project ws-id {:command :retract-unit-goal :unit %}) open)]
                (or (first (remove wcore/admitted? retired))
                    ((:close! drain-core) project ws-id))))})

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:vector :map]]}
  establishes
  "Every Establish workstream of the project `scope` names, as the Establish tab shows it
   (`view.establish`) — of every project when it names none or \"all\". A project whose
   workstreams cannot be read is listed with why, as {:project p :unreadable message}, never as
   having none."
  [scope]
  (vec (mapcat (fn [[pname _]]
                 (when (or (nil? scope) (= "all" scope) (= scope pname))
                   (try (establish-view/establishes (keyword pname))
                        (catch Throwable t
                          [{:project pname :unreadable (or (ex-message t) (str (class t)))}]))))
               (project/list-projects))))

(defn ^{:malli/schema [:=> [:cat :string :map] :map]}
  start-establish!
  "The person's start of an Establish workstream on `:candidate`, a candidate pattern, in
   `project` — from the Establish tab or the establish start verb — through lane-establish's start
   with the core reached. Answers {:ok ws-id} or {:refused message}."
  [project {:keys [candidate]}]
  (cond
    (str/blank? (str project))   {:refused "Name the project the pattern is in."}
    (str/blank? (str candidate)) {:refused "Name the candidate pattern to stress-test."}
    :else
    (try
      {:ok (establish-lane/start! establish-core (keyword (name project)) (str/trim (str candidate)))}
      (catch clojure.lang.ExceptionInfo e
        {:refused (ex-message e)}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword [:maybe :string]] :map]}
  establish-act!
  "Carry out one of the person's acts on Establish workstream `ws-id` — from the Establish tab or
   the establish verbs: :confirm the pending proposal whose seq is `arg`, or :reject the proposal
   `arg` names as `<seq> <reason>`. Answers {:ok {:seq n}} or {:refused message}: a refusal names
   what the workstream's records, or main, did not support."
  [project ws-id act arg]
  (let [project (keyword (name project))]
    (try
      (let [r (case act
                :confirm (if-let [n (some-> arg str str/trim parse-long)]
                           (establish-lane/confirm! establish-core project ws-id n)
                           {:refused :invalid :why "Name the proposal to confirm"})
                :reject  (let [[_ n reason] (re-matches #"(?s)\s*(\d+)\s*(.*)" (str arg))]
                           (cond
                             (nil? n)               {:refused :invalid :why "Name the proposal to reject, then the reason"}
                             (str/blank? reason)    {:refused :invalid :why "A rejection gives its reason"}
                             :else (establish-lane/reject! establish-core project ws-id (parse-long n) reason))))]
        (if (:refused r) {:refused (:why r)} {:ok r}))
      (catch clojure.lang.ExceptionInfo e
        {:refused (ex-message e)}))))

(defn- held-ledger-gates
  "The gates of `project`'s held rows that no core ask makes — a landing, a failed start, or a
   move the row's position owes the person (`row-gate`) — leaving out the workstreams in `asked`,
   which the core's asks already card. Over only the rows this process already holds, building none: empty before the first
   build, or in a process that holds nothing. A held stall card is never among them: `stall-gates`
   reads every stall fresh, so one it no longer cards — woken, say — has stopped being one."
  [project asked]
  (when-let [p (held-value project)]
    (into [] (filter #(and (nil? (:core-ask %))
                           (not (get-in % [:status :stalled]))
                           (not (contains? asked (:ws-id %)))))
          (:gates p))))
