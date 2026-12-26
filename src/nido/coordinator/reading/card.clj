(ns nido.coordinator.reading.card
  "What a Needs you card offers and says, made from what it is handed: the actions a gate's stage and
   owed move give the person, the question card of an operator ask, the error card of a stopped
   conductor, and the cards of a landing and a stall. Every one is built from a spine row, a report
   or the core's state as the caller holds it, so nothing here is fetched and one row makes one card.

   Which card a row makes, and the report a move is owed over, are the work plane's to decide
   (`nido.coordinator.work`), which hands this the pieces."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.pipeline :as pipeline]
   [nido.coordinator.report :as report]))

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

(def option-index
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

(def landing-positions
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

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  person-lands?
  "Whether the person's Land lands `position`, so it is offered: a release candidate, whose
   implementation review passed; a slice its drain lands (`slice-landing-positions`); or a refused
   landing no Land of theirs is held for and whose review passed — which `with-status` places with
   :land next. Never one with something unsettled (`pipeline/unsettled`), a :published change whose
   review did not pass among them. While the core holds their Land a refused landing is nido's to
   clear, and Land is not offered."
  [position]
  (and (nil? (pipeline/unsettled position))
       (or (= :release-candidate (:at position))
           (contains? slice-landing-positions (:at position))
           (and (= :landing-refused (:at position)) (= :land (get-in position [:next :stage]))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  asks-several?
  "True when `report` is a blocker asking more than one question — answered on its card, one
   answer per question, by :answer-questions."
  [report]
  (boolean (and (= :blocker (:format report)) (next (report/blocker-questions report)))))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :map]]}
  ask-options
  "An operator ask's options as {:option :consequence :recommended?}, whether its writer gave
   strings or maps. A string option recommends nothing: which one is recommended is the writer's
   to say, never its position."
  [options]
  (mapv #(if (map? %)
           (cond-> {:option (str (or (:option %) (:label %))) :consequence (some-> (:consequence %) str)}
             (true? (:recommended %)) (assoc :recommended? true))
           {:option (str %)})
        options))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  core-questions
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

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  several?
  "Whether operator ask content `content` asks several questions, by its `:questions`."
  [content] (boolean (seq (:questions content))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  open-question?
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

(defn ^{:malli/schema [:=> [:cat :project/id :map :any] [:maybe :map]]}
  gate-of-asks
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

(defn ^{:malli/schema [:=> [:cat :project/id :map [:maybe :map] :any] [:maybe :map]]}
  error-of-asks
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

(defn ^{:malli/schema [:=> [:cat :project/id :map :keyword [:maybe :map] [:maybe :string] :any] :map]}
  card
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

(defn ^{:malli/schema [:=> [:cat :project/id :map] [:maybe :map]]}
  landing-gate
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

(defn ^{:malli/schema [:=> [:cat :project/id :map] [:maybe :map]]}
  stall-gate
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

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  red-schedule-gate
  "The :system-error card of red scheduled trigger `r` (`reading.schedule/red`), which is no workstream's:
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

(defn ^{:malli/schema [:=> [:cat :map :any] :boolean]}
  owes-card?
  "Whether spine row `row`, `settled?` as its engagement reads it, gets a Needs you card — the
   rule gates* applies, and the one the held rows and `gate`'s fresh reading share: not
   dismissed, needing the person, and not settled unless it awaits a gate."
  [row settled?]
  (boolean (and (not= :dismissed (:stage row))
                (:needs-you row)
                ;; Between phases is closed, so it reads :settled — and is still owed a person's
                ;; :assert-gate, which only a gate carries.
                (not (and settled? (not= :awaiting-gate (:stage row)))))))

(defn ^{:malli/schema [:=> [:cat :map] :keyword]}
  needs-kind
  "The kind a gate is counted under: its :needs. One that names none of the three would be a move the
   person is asked for, so it is counted as an ask rather than nowhere."
  [{:keys [needs]}]
  (case needs (:landing :system-error) needs :ask))
