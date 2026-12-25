(ns canvas.claims.ui-principles
  "The claims the UI-principles design commits the web dashboard to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [arc stage-active]]
            [canvas.coordinator.report.ask :refer [report-ask Ask]]
            [canvas.coordinator.work :refer [coordinator-work gates workstream]]
            [canvas.ui.surface :refer [ui-views ui-stylesheet ui-components-ask shell workstream-pane workstreams-fragment]]))

(Claim principles-stated
  "docs/reference/ui-principles.md states the web dashboard's principles of hierarchy, type, colour, actions, disclosure and orientation, each as a rule a reader can check a page against and each naming the established pattern it is drawn from; it governs the web dashboard and says it does not govern the TUI."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim tokens-defined-once
  "Every colour and font size in the styles nido writes for the dashboard is a CSS custom property declared once in the :root block shell emits: a type scale of four text sizes, plus one size for a glyph standing alone as a control (fs-icon), and colour tokens each named for the role the colour plays — what it is (a surface, a border, a text tier) or what it marks (a state the dashboard's colours distinguish, the source a workstream came from, an action's emphasis) — and never for its hue; each state has one hue, as a foreground and its tint. No rule, card block or inline style in nido.ui.views or nido.ui.server states a colour literal (hex, functional notation or a named hue) or a font size in any unit other than a token outside that block; the keywords transparent, inherit and none state no colour and are not literals. What the dashboard draws through a library it vendors takes its colours and font sizes from the same tokens; a library's rule for a part the dashboard never draws is outside this claim. The component catalog's own chrome, which nido.libraries.ui.catalog-page draws in the browser's system colours so that only the scenes on it are in nido's look, is outside this claim."
  {:evidence "round" :owner ui-views :reads [ui-views shell] :kind "guarantee" :source "judged"})

(Claim prose-is-proportional
  "The dashboard's body text is set in the prose face token (a system-ui stack); the mono face token is applied only to code, pre, kbd and the classes that carry identifiers, paths, commands and machine facts. Prose on the gate pane is drawn only in paragraphs and in the blocks held to the reading measure [prose-keeps-the-reading-measure] [prose-keeps-the-reading-measure-ask]."
  {:evidence "round" :owner ui-views :reads [ui-views shell] :kind "guarantee" :source "judged"})

(Claim prose-keeps-the-reading-measure
  "ui-stylesheet's rules bound every paragraph on the gate pane, and every other block of prose there that is not the ask card's or its action bar's, to the reading measure, a width in ch, and truncate none: what a plan's phases claim, the evidence and criteria of their gates and why one cannot be undone; what a standing record says and its verdict; why a workstream is paused; what failed and why; a refused action's words; an environment's error; an opened entry's text. A title or a line of facts, a ledger row's or a review round's, is no block of prose."
  {:evidence "round" :owner ui-stylesheet :reads [ui-stylesheet] :kind "guarantee" :source "judged"})

(Claim prose-keeps-the-reading-measure-ask
  "The rules the ask card and its action bar carry bound every block of prose they style, a question, its recommendation, what an answer does and a gate's criterion among them, to the reading measure and truncate none."
  {:evidence "round" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})

(Claim gate-carries-no-pane-facts
  "A gate map carries no :arc and no :position key; of the gate and workstream maps, only the workstream map carries them."
  {:evidence "test" :owner coordinator-work :reads [gates workstream] :kind "guarantee" :source "judged"})

(Claim stage-list-marks-waiting
  "arc takes :awaiting, the stage the person is awaited on, beside :active, and in place of :active? gives a facet one :now value: :awaiting on the stage :awaiting names, otherwise :running on the stage :active names."
  {:evidence "test" :owner canvas.coordinator.lane.drive/lane-pipeline :reads [arc stage-active] :kind "guarantee" :source "judged"})

(Claim stage-list-marks-waiting-awaited-while-live
  "workstream says the person is awaited where and exactly while [needs-you-list-is-the-activity] says the arc does, and passes :active only while the row's activity answers :live."
  {:evidence "test" :owner coordinator-work :reads [workstream coordinator-work] :kind "guarantee" :source "judged"})

(Claim stage-list-marks-waiting-drawn
  "The pane's stage list dispatches each facet on :now: :awaiting draws a mark of its own in the --needs colour, titled with the category the person is needed in, in needs-words; :running draws the running mark; a facet without :now draws its state's glyph."
  {:evidence "test" :owner workstream-pane :reads [workstream-pane] :kind "guarantee" :source "judged"})

(Claim no-restated-lines
  "workstream-pane renders no position line (next · … — waiting on …) and no board band word, and text wsv/doing-label produces appears in it only in the marks state-mark draws and beside the stage-list row whose :now is :running. Its Status heading carries the position label and the same state mark a Workstreams board row shows. A Workstreams board row renders its position and its activity's state mark, with the next move, who owes it and what runs only in titles; a merge phase and a change's place in the landing queue alone keep their words. The position labels for a baseline or design not yet verified or decided read \"Baseline written\" and \"Design written\", and an unverified baseline card is not drawn as an error."
  {:evidence "test" :owner ui-views :reads [workstream-pane workstreams-fragment] :kind "guarantee" :source "judged"})

(Claim ask-carries-no-holding
  "The Ask schema has no :holding key, and no registry entry of report.ask builds one."
  {:evidence "test" :owner report-ask :reads [Ask report-ask] :kind "guarantee" :source "judged"})

(Claim principles-say-context-first
  "docs/reference/ui-principles.md orientation rule says a pane that asks first sets out the context that orients a cold reader — the workstream pane's own status heading, plan, stage list and standing records — and then asks, the question card below that context and above History; its disclosure rule orders overview, then the ask, then evidence; and a rule of its own says a pane never states what its placement already says. The orientation rule names the person's two reviews as its source."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})
