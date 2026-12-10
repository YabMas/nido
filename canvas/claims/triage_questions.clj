(ns canvas.claims.triage-questions
  "The claims the triage-questions design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.tickets :refer [complete!]]
            [canvas.coordinator.report :refer [accepted-answers blocker-parts coordinator-report parse-event triage-questions validate-event]]
            [canvas.coordinator.report.ask :refer [Ask ask report-ask]]
            [canvas.coordinator.work :refer [apply! gate-actions gates resolve-gate! workstream]]
            [canvas.tasks.nido-review :refer [parked-blocker]]
            [canvas.ui.surface :refer [needs-fragment ui-components-ask ui-server workstream-pane]]))

(Claim questions-write-shape
  "The write contract for :triage accepts :questions, each a :question, a :context, an :after, one to authoring-branch-cap :directions and an optional :recommendation, which a triager gives only when it genuinely holds a view on which fix is right. It refuses a new report carrying :directions; a report with no questions writes :questions []."
  {:about [validate-event] :evidence "test" :owner validate-event :reads [validate-event] :kind "guarantee" :source "judged"})

(Claim legacy-reads-as-one-question
  "report/triage-questions returns a report's questions in either era. A stored report with non-empty :directions is one question with no words of its own and those directions; one with none is no question. The Ask, the gate's actions, the accept, the report's markdown and the gate pane's triage record card read a report's questions only through it."
  {:about [triage-questions parse-event] :evidence "test" :reads [triage-questions parse-event] :kind "guarantee" :source "judged"})

(Claim blocker-parts-required
  "The write contract refuses a new :blocker whose :needs is not one line of at most 240 characters ending in '?', whose :summary is blank or the escalation headline, or which has no :after; :recommendation is optional. The refusal's message names the missing or malformed parts and says where each belongs, as the prose-options refusal does, and carries no schema dump."
  {:about [validate-event] :evidence "test" :owner validate-event :reads [validate-event] :kind "guarantee" :source "judged"})

(Claim legacy-blocker-is-body-text
  "report/blocker-parts reads a blocker in either era as {:question :context :recommendation? :after?}. A stored blocker with :after gives its :needs as the question. One without is legacy: its question is the fixed line 'This work is waiting on your answer.' and its :needs leads the context. A :summary that only says where the blocker came from — the escalation headline, or one starting 'Raised by the workstream's conductor' — is dropped from the context."
  {:about [blocker-parts ask] :evidence "test" :reads [blocker-parts ask] :kind "guarantee" :source "judged"})

(Claim ask-is-typed
  "An Ask is {:kind :question :questions :answer-does} plus optional :submit, :goal and :note. :question is its one-line headline. Each question is {:question :context [strings] :options} with an optional :recommendation and :after. Each option is letter, label, summary, an optional consequence and recommended?, and an optional :action. An Ask answers in one mode: without :submit, every option carries an :action and answers by itself; with :submit, no option carries one, there is at least one option, and :submit names the gate action that sends the choices. `ask` constructs no other Ask, and none whose :action or :submit names an action the gate does not offer."
  {:about [Ask ask] :evidence "test" :reads [Ask ask] :kind "guarantee" :source "judged"})

(Claim answer-is-its-button
  "On a card that is not pending, each Ask option carrying an :action is the one button that gives it, labelled as the option, beside its summary and consequence. When the Ask has no :submit, the recommended option is the primary button. Every other action the gate offers is a row of its control beside the Ask's :does for it, so the reply says whom it reaches and the evidence what it opens. No option action is rendered as a button anywhere else. A pending card renders no control for any action: it shows its options without buttons and the working message in place of every other row."
  {:about [ui-components-ask Ask] :evidence "test" :reads [ui-components-ask Ask] :kind "guarantee" :source "judged"})

(Claim option-does-said-once
  "What giving a lettered option does is worded without its letter, so every option action on one gate has the same :does. The card states that sentence once, under the options, and never once per option."
  {:about [report-ask ui-components-ask] :evidence "test" :reads [report-ask ui-components-ask] :kind "guarantee" :source "judged"})

(Claim card-leads-with-the-question
  "A needs-you row in the :ask category previews its Ask :question. A failed action's error line, when there is one, sits at the top of the question card, above its first question."
  {:about [needs-fragment Ask] :evidence "test" :reads [needs-fragment Ask] :kind "guarantee" :source "judged"})

(Claim ask-carries-questions
  "The accept-triage Ask is read from the newer of a triage report and a Slack proposal. Over a triage report it carries one question per question of the report, in order; a report with no questions is asked as its own acceptance — one question, the headline's, over its determination and summary, with no options. Each has its words ('Which fix should be built?' where a legacy question has none), its context, recommendation and after, and its directions as options with no :action, label, summary and the effort as consequence. :submit is :apply when the report asks a question; a report with none has no :submit, its Apply answering as its own button. The headline asks to accept the triage. Over a Slack proposal it asks to file it as a ticket, as one option-less question over the proposal's sections, answered by Apply with no :submit. An answer-blocker Ask carries one question from report/blocker-parts, whose options carry their :option-<letter> actions. Every other kind yields one question from its own record."
  {:about [report-ask] :evidence "test" :owner report-ask :reads [report-ask] :kind "guarantee" :source "judged"})

(Claim no-letter-actions
  "A triage gate with at least one question offers Accept (:apply, the one primary), Defer decision (:defer) and Dismiss, plus Reply when parked. With none it offers Apply and Dismiss. No gate offers a :direction-<letter> action, and resolve-gate! knows none."
  {:about [gate-actions resolve-gate!] :evidence "test" :reads [gate-actions resolve-gate!] :kind "guarantee" :source "judged"})

(Claim accept-once-checked
  "A gate Accept carries the :seq it was rendered at and one letter or blank per question. apply! writes nothing and answers :triage-stale unless the :seq names the report the gate answers, no acceptance of that report already stands, the answer count equals that report's question count, and each letter names a direction of its question. Defer accepts with every question left open. A choice made before Accept stays page state and reaches no record."
  {:about [apply! resolve-gate! ui-server] :evidence "test" :reads [apply! resolve-gate! ui-server] :kind "guarantee" :source "judged"})

(Claim acceptance-per-question
  "Accepting a report with questions appends one :triage-accepted whose :answers holds one entry per question, in report order. Each entry has the question's words when it has any, and either the chosen direction's letter, label, shape and effort (:squirrel included) or no direction for a question left open. The append still comes only after the Notion write lands, and only while the report is not yet accepted. Every other writer of an acceptance that cites a report — `bb nido:ticket:complete` (tickets/complete!) and the ledger backfill — records one open answer per question of that report (report/open-answers), so a reader tells a question left open from one never asked. report/accepted-answers reads a stored single :direction as one answer."
  {:about [coordinator-report accepted-answers apply! complete!] :evidence "test" :reads [coordinator-report accepted-answers apply! complete!] :kind "guarantee" :source "judged"})

(Claim effort-is-largest
  "The Notion Effort an accept writes is the largest concrete effort (XS < S < M < L < XL) among the chosen directions. When every chosen direction defers its size, no Effort is written and the deferred-size note is added. When none is chosen, the report's own effort is used. When the chosen efforts differ, the callout says the effort is the largest of the chosen fixes and lists their sizes, naming no branch."
  {:about [apply!] :evidence "test" :owner apply! :reads [apply!] :kind "guarantee" :source "judged"})

(Claim card-is-self-contained
  "nido.ui.components.ask/card is a block registration rendered over props {:project :ws-id :ask :actions :pending? :error-msg :session}, the context and the page's router. It renders every control the Ask's gate offers — the questions with their choices, Previous/Next, and each action the gate offers beside the Ask's :does for it — and reads nothing but its props, context and router: no orientation band, no :holding, no position or doing line. Every POST it renders goes to the path the router builds; the card adds only the reading position, as ?entry=<seq>, for an action descriptor that carries :seq."
  {:about [ui-components-ask] :evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim stepper-card
  "The card shows one question at a time. With several questions it shows a 'Question i of n' line, one marker per question saying whether it is answered and which is shown, and Previous/Next controls. Each option is a button whose first line is its label in bold, then its summary, then its consequence; no letter appears on screen. An option with an :action posts that action. One without marks itself chosen, and choosing it again leaves its question open. The :submit action's row is the one primary button and posts the chosen letters. A pending card shows its questions with no button."
  {:about [ui-components-ask] :evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim question-line-calm
  "A question's line is set at --fs-lg, the largest step of the scale, at weight 500 — lighter than the bold title and than the 600 a section heading carries. Its context, recommendation and after-the-answer text follow as body text at --fs-md, the recommendation and the after each led by a short label. No Ask text is set larger than a title."
  {:about [ui-components-ask] :evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim panes-use-the-card
  "The workstream map carries :gate exactly when `gates` lists a gate for the workstream, and it is that gate. workstream-pane over a map whose :gate carries an :ask renders the card registration over that gate's :ask, :actions and :session, routed to pane-route, after its status section — the status heading, the plan, the stage list, holds and denials — and before History, passing it the pane's :error-msg and, as :pending?, the reading work/screen gives a needs gate: the gate's :working?, or a gate action on the workstream still resolving. It then renders no error line of its own and no pane-action-bar. The card's step and choices survive the pane's refresh. A pane over a map whose :gate carries no :ask, or that carries no :gate, renders pane-action-bar without the actions that answer an Ask's questions (an action with :answers :questions, and :defer), and none of its actions is a link to another page. No other pane renders an Ask."
  {:about [workstream-pane workstream gates] :evidence "test" :reads [workstream-pane workstream gates] :kind "guarantee" :source "judged"})

(Claim skill-splits-defects
  "The triage-bug skill's report template writes :questions. It tells the agent to write one question per independent defect, each with its question, context and after and a recommendation only when it genuinely holds one; to list within a question only alternatives that exclude one another; and that a question may carry a single direction."
  {:about [validate-event] :evidence "round" :owner validate-event :reads [validate-event] :kind "guarantee" :source "judged"})

(Claim continue-ticket-reads-answers
  "The continue-ticket skill's stage table has a :triage-accepted row. It tells the implementing session to read the acceptance's answers and the report it cites, to proceed on every chosen direction as a decision already made, and to settle each question left open in its own design."
  {:about [accepted-answers] :evidence "round" :owner accepted-answers :reads [accepted-answers] :kind "guarantee" :source "judged"})

(Claim principles-say-questions
  "docs/reference/ui-principles.md §1 makes the question line the focal point by place and weight rather than by being the largest text. §2 states the type scale as four steps, the question at the titles' step. §4 says an Ask of several questions is answered in one card, a question at a time, each answer a choice within its question, with the one submitting action as the primary button."
  {:about [ui-components-ask] :evidence "round" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})
