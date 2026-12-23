(ns canvas.claims.triage-questions
  "The claims the triage-questions design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.tickets :refer [complete!]]
            [canvas.coordinator.report :refer [accepted-answers blocker-parts coordinator-report parse-event triage-questions validate-event]]
            [canvas.coordinator.report.ask :refer [Ask ask report-ask]]
            [canvas.coordinator.reading.card :refer [gate-actions]]
            [canvas.coordinator.work :refer [coordinator-work apply! read-gates resolve-gate! workstream]]
            [canvas.ui.surface :refer [needs-fragment ui-components-ask ui-server workstream-pane]]))

(Claim questions-write-shape
  "The write contract for :triage accepts :questions, each a :question, a :context, an :after, one to authoring-branch-cap :directions and an optional :recommendation, which a triager gives only when it genuinely holds a view on which fix is right. It refuses a new report carrying :directions; a report with no questions writes :questions []."
  {:evidence "test" :owner validate-event :reads [validate-event] :kind "guarantee" :source "judged"})

(Claim legacy-reads-as-one-question
  "report/triage-questions returns a report's questions in either era. A stored report with non-empty :directions is one question with no words of its own and those directions; one with none is no question. The Ask, the gate's actions, the accept, the report's markdown and the gate pane's triage record card read a report's questions only through it."
  {:evidence "test" :owner coordinator-report :reads [triage-questions parse-event] :kind "guarantee" :source "judged"})

(Claim blocker-parts-required
  "The write contract refuses a new :blocker that asks in :needs when that is not one line of at most 240 characters ending in '?', one that asks in :questions when any of them is not, and either when its :summary is blank or the escalation headline, or when it has no :after; :recommendation is optional. The refusal's message names the missing or malformed parts and says where each belongs, as the prose-options refusal does, and carries no schema dump; only a blocker malformed in another way, such as a part of the wrong type, is refused as any other record is."
  {:evidence "test" :owner validate-event :reads [validate-event] :kind "guarantee" :source "judged"})

(Claim legacy-blocker-is-body-text
  "blocker-parts reads a blocker in either era as {:question :context :recommendation? :after?}: a stored blocker with :after gives its :needs as the question; one without is legacy, its question the fixed line 'This work is waiting on your answer.' and its :needs leading the context; and a :summary that only says where the blocker came from — the escalation headline, or one starting 'Raised by the workstream's conductor' — is dropped from the context."
  {:evidence "test" :owner blocker-parts :reads [blocker-parts] :kind "guarantee" :source "judged"})

(Claim ask-is-typed
  "An Ask is {:kind :question :questions :answer-does} plus optional :submit, :goal and :note. :question is its one-line headline. Each question is {:question :context [strings] :options} with an optional :recommendation and :after. Each option is letter, label, summary, an optional consequence and recommended?, and an optional :action. An Ask answers in one mode: without :submit, every option it has carries an :action and answers by itself; with :submit, no option carries one, and :submit names the gate action that sends the choices — a question without options is then answered in words. `ask` constructs no other Ask, and none whose :action or :submit names an action the gate does not offer."
  {:evidence "test" :owner report-ask :reads [Ask ask] :kind "guarantee" :source "judged"})

(Claim answer-is-its-button
  "On an Ask's card (nido.ui.components.ask/card) that is not pending, each Ask option carrying an :action is the one button that gives it, labelled as the option, beside its summary and consequence; when the Ask has no :submit the recommended option is the primary button; every other button the gate offers is a row of that button beside the Ask's :does for it; the reply and the evidence form come last, under the Ask's :does for each, so the card says whom a reply reaches and what evidence opens; no option action is rendered as a button anywhere else; and a pending card renders no control for any action, showing its options without buttons and the working message in place of every other row."
  {:evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim option-does-said-once
  "What giving a lettered option does is worded without its letter, so every option action on one gate has the same :does."
  {:evidence "test" :owner report-ask :reads [ask Ask] :kind "guarantee" :source "judged"})

(Claim option-does-said-once-on-the-card
  "An Ask's card (nido.ui.components.ask/card) states the options' shared :does once, under the options, and never once per option."
  {:evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim card-leads-with-the-question
  "A needs-you row in the :ask category previews its Ask's :question."
  {:evidence "test" :owner needs-fragment :reads [needs-fragment] :kind "guarantee" :source "judged"})

(Claim card-leads-with-the-question-error-atop
  "A failed action's error line, when there is one, sits at the top of the question card, above its first question."
  {:evidence "test" :owner canvas.ui.surface/ui-views :reads [canvas.ui.surface/ui-views] :kind "guarantee" :source "judged"})

(Claim ask-carries-questions
  "The accept-triage Ask is read from the newest of a triage report, a Slack proposal and a Slack thread's verdict. Over a triage report it carries one question per question of the report, in order; a report with no questions is asked as its own acceptance — one question, the headline's, over its determination and summary, with no options. Each has its words ('Which fix should be built?' where a legacy question has none), its context, recommendation and after, and its directions as options with no :action, label, summary and the effort as consequence. :submit is :apply when the report asks a question; a report with none has no :submit, its Apply answering as its own button. The headline asks to accept the triage. Over a Slack proposal it asks to file it as a ticket, as one option-less question over the proposal's sections, answered by Apply with no :submit. Over a Slack thread's verdict it asks one option-less question too, with no :submit: to file the tickets the verdict proposes, over their titles, or, where the verdict carries a doubt, whether to override it with a reply or dismiss it, over the doubt. An answer-blocker Ask carries one question per question of the blocker (report/blocker-questions): a blocker asking one has options carrying their :option-<letter> actions and no :submit, and one asking several has options with no action and :submit :answer-questions. Every other kind yields one question from its own record."
  {:evidence "test" :owner report-ask :reads [report-ask] :kind "guarantee" :source "judged"})

(Claim no-letter-actions
  "resolve-gate! knows no :direction-<letter> action."
  {:evidence "test" :owner resolve-gate! :reads [resolve-gate!] :kind "guarantee" :source "judged"})

(Claim no-letter-actions-offered
  "A triage gate whose report asks at least one question, each with no more directions than there are letters to answer by (report/answerable?), offers Accept (:apply, the one primary), Defer decision (:defer) and Dismiss, plus Reply when parked. With no question, or with a stored one whose directions outrun the letters, it offers Apply and Dismiss. No gate offers a :direction-<letter> action."
  {:evidence "test" :owner gate-actions :reads [gate-actions] :kind "guarantee" :source "judged"})

(Claim accept-once-checked
  "apply! writes nothing and answers :triage-stale unless the Accept's :seq names the report the gate answers, no acceptance of that report already stands, the answer count equals that report's question count, and each letter names a direction of its question; Defer accepts with every question left open."
  {:evidence "test" :owner coordinator-work :reads [apply! resolve-gate!] :kind "guarantee" :source "judged"})

(Claim accept-once-checked-what-accept-carries
  "A triage choice reaches a record only in a gate Accept, which carries the :seq it was rendered at and one letter or blank per question; a choice made before Accept stays page state."
  {:evidence "test" :owner ui-server :reads [canvas.ui.surface/handle-request ui-server] :kind "guarantee" :source "judged"})

(Claim acceptance-per-question
  "Accepting a report with questions appends one :triage-accepted whose :answers holds one entry per question, in report order, each with the question's words when it has any and either the chosen direction's letter, label, shape and effort (:squirrel included) or no direction for a question left open; the append comes only after the Notion write lands, and only while the report is not yet accepted."
  {:evidence "test" :owner apply! :reads [apply!] :kind "guarantee" :source "judged"})

(Claim acceptance-per-question-other-writers
  "Every other writer of an acceptance that cites a report — complete! and the ledger backfill — records one open answer per question of that report (report/open-answers), so a reader tells a question left open from one never asked."
  {:evidence "test" :owner canvas.coordinator.record.tickets/record-tickets :reads [complete! canvas.coordinator.record.tickets/record-tickets] :kind "guarantee" :source "judged"})

(Claim acceptance-per-question-read
  "accepted-answers reads a stored single :direction as one answer."
  {:evidence "test" :owner coordinator-report :reads [accepted-answers canvas.coordinator.report/open-answers] :kind "guarantee" :source "judged"})

(Claim effort-is-largest
  "The Notion Effort an accept writes is the largest concrete effort (XS < S < M < L < XL) among the chosen directions. When every chosen direction defers its size, no Effort is written and the deferred-size note is added. When none is chosen, the report's own effort is used. When the chosen efforts differ, the callout says the effort is the largest of the chosen fixes and lists their sizes, naming no branch."
  {:evidence "test" :owner apply! :reads [apply!] :kind "guarantee" :source "judged"})

(Claim card-is-self-contained
  "nido.ui.components.ask/card is a block registration rendered over props {:project :ws-id :ask :actions :pending? :error-msg :session}, the context and the page's router. It renders every control the Ask's gate offers — the questions with their choices, Previous/Next, and each action the gate offers beside the Ask's :does for it — and reads nothing but its props, context and router: no orientation band, no :holding, no position or doing line. Every POST it renders goes to the path the router builds; the card adds only what the click answers, as an action's descriptor carries it: the ledger record's position as ?entry=<seq>, the core's ask as ?ask=<id>."
  {:evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim stepper-card
  "The card shows one question at a time. With several questions it shows a 'Question i of n' line, one marker per question saying whether it is answered and which is shown, and Previous/Next controls. Each option is a button whose first line is its label in bold, then its summary, then its consequence; no letter appears on screen. An option with an :action posts that action. One without marks itself chosen, and choosing it again leaves its question open. The :submit action's row is the one primary button and posts the chosen letters. A pending card shows its questions with no button that answers: its options are drawn without one and its actions are not drawn, while its markers and Previous/Next still move between questions."
  {:evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim question-line-calm
  "A question's line is set at --fs-lg, the largest step of the scale, at weight 500 — lighter than the bold a title and a section heading carry. Its context, recommendation and after-the-answer text follow as body text at --fs-md, the recommendation and the after each led by a short label. No Ask text is set larger than a title."
  {:evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim panes-use-the-card
  "workstream-pane over a map whose :gate carries an :ask renders the card registration over that gate's :ask, :actions and :session, routed to pane-route, after its status section — the status heading, the plan, the stage list and holds — and before History, passing it the pane's :error-msg and, as :pending?, the reading work/screen gives a needs gate (the gate's :working?, or a gate action on the workstream still resolving), and then renders no error line of its own and no pane-action-bar, the card's step and choices surviving the pane's refresh. Over a map whose :gate carries no :ask it renders pane-action-bar, or, while that gate is working or pending, a line saying so in its place; over one with no :gate it renders pane-action-bar while the workstream's latest entry is what the pane acts on, and no bar otherwise. That bar never holds the actions that answer an Ask's questions (an action with :answers :questions, and :defer), and none of its actions is a link to another page."
  {:evidence "test" :owner workstream-pane :reads [workstream-pane] :kind "guarantee" :source "judged"})

(Claim panes-use-the-card-only-pane-with-ask
  "An Ask is rendered only by pane-ask, which workstream-pane and the Ask dock panel beside a pane (ask-region) both call; no other pane renders one."
  {:evidence "test" :owner canvas.ui.surface/ui-views :reads [workstream-pane canvas.ui.surface/ui-views] :kind "guarantee" :source "judged"})

(Claim panes-use-the-card-gate-fresh
  "The workstream map carries :gate exactly when the workstream has a card for Needs you: what the core's asks or its stall make of it, read from the core on this call as read-gates reads them, else the card its row, computed on this call from its own records, owes by the rule the held rows use. So the pane never shows a question or offers an answer that read-gates has already let go of, nor waits on a held row to catch up, and it asks the same question and offers the same actions as the card read-gates lists once that row has. A question the core still holds open is shown by both, whatever status its ticket was given meanwhile, until the workstream's own ledger closes it other than between phases: an agent waits for the answer."
  {:evidence "test" :owner coordinator-work :reads [workstream read-gates] :kind "guarantee" :source "judged"})

(Claim skill-splits-defects
  "The triage-bug skill's report template writes :questions. It tells the agent to write one question per independent defect, each with its question, context and after and a recommendation only when it genuinely holds one; to list within a question only alternatives that exclude one another; and that a question may carry a single direction."
  {:evidence "round" :owner coordinator-report :reads [validate-event coordinator-report] :kind "guarantee" :source "judged"})

(Claim continue-ticket-reads-answers
  "The continue-ticket skill's stage table has a :triage-accepted row. It tells the implementing session to read the acceptance's answers and the report it cites, to proceed on every chosen direction as a decision already made, and to settle each question left open in its own design."
  {:evidence "round" :owner coordinator-report :reads [accepted-answers coordinator-report] :kind "guarantee" :source "judged"})

(Claim principles-say-questions
  "docs/reference/ui-principles.md §1 makes the question line the focal point by place and weight rather than by being the largest text. §2 states the type scale as four steps, the question at the titles' step. §4 says an Ask of several questions is answered in one card, a question at a time, each answer a choice within its question, with the one submitting action as the primary button."
  {:evidence "round" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})
