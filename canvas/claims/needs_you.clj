(ns canvas.claims.needs-you
  "The claims the needs-you design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [coordinator-report validate-event]]
            [canvas.coordinator.report.ask :refer [report-ask ask guidance Ask]]
            [canvas.coordinator.work :refer [coordinator-work gates Gate]]
            [canvas.ui.surface :refer [needs-fragment]]))

(Claim every-gate-carries-an-ask
  "Every Gate gates lists in the :ask category carries an :ask. Where the core holds an open ask on the workstream it is that ask, as its writer worded it, with the ways to answer it — save on one its ledger closed while an Establish proposal awaits the person, where it is the proposal's. Else it is the Ask report-ask's ask builds for the move the position owes, from the record that move's question was written in — the owed blocker for answer-blocker, and for every other move the record the position read when it placed the workstream there, whatever was appended after it — together with the workstream's live intent, the actions the gate offers and any conductor note recorded over that move. A Gate in the :landing or :system-error category carries no question."
  {:evidence "round" :owner coordinator-work :reads [gates Gate] :kind "guarantee" :source "judged"})

(Claim a-kind-is-one-entry
  "How a kind's record yields its Ask's question, context and options, and that kind's guidance addendum, are one entry of report.ask's registry plus the addendum's file; the generic ask and the views' rendering of an Ask name no kind, and the work plane words none of it: it hands the registry the record a move was placed on, with what the position says about it and the actions offered. An ask the core holds is no kind's record, and its card is core-ask-card's. The kind's record card renders the record as written and builds no part of the Ask."
  {:evidence "round" :owner report-ask :reads [report-ask] :kind "guarantee" :source "judged"})

(Claim prose-choices-refused
  "The write contract refuses a blocker without :options whose :needs enumerates two distinct branches as 'option a/b/1/2', '(a)/(b)', '(1)/(2)' or 'a)/b)'; a single such marker is not refused."
  {:evidence "round" :owner validate-event :reads [validate-event] :kind "guarantee" :source "judged"})


(Claim list-is-owed-moves
  "needs-fragment renders the gates and the unread-chat rows and nothing else: no casualty card and no workstream whose only claim on the person is a recorded permission denial."
  {:evidence "round" :owner needs-fragment :reads [needs-fragment] :kind "guarantee" :source "judged"})
