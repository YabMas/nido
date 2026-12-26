(ns canvas.claims.slice-landing
  "The claims the slice-landing design commits nido to: a drain slice whose review passed and whose
   landing record-drain places as the person's owes the person its Land, so Needs you cards it as a
   landing through its drain, never as a stall; one whose landing is under way, or that nido's drain
   pass lands, is no person's move and no stall.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.board :as board]
            [canvas.coordinator.lane.drain :refer [land!]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline status]]
            [canvas.coordinator.reading.drain :as reading-drain]
            [canvas.coordinator.reading.activity :refer [of]]
            [canvas.coordinator.work :refer [coordinator-work core-resolve! read-gates]]))

(Claim reviewed-slice-owes-the-persons-land
  "status gives a slice placed at :slice-reviewed or :slice-cleared :land as its next move, owed by :person; whether its drain's coordinator cleared it decides only whether the person's Land is an override, never who owes the move."
  {:evidence "test" :owner status :reads [status] :kind "guarantee" :source "judged"})

(Claim reviewed-slice-owes-the-persons-land-placement
  "slice-position places a slice at :slice-reviewed or :slice-cleared only while its landing is not under way and, once cleared, only while its drain is supervised, nido's three landing requests on it are spent, or slice-unlandable refuses it — as [positions-owed-by-mode] (canvas.claims.drain-autonomy) says; a slice whose held :merge grant's landing failed is placed there again on those same terms, by the order [granted-slice-is-the-seats] states."
  {:evidence "test" :owner reading-drain/slice-position :reads [reading-drain/slice-position] :kind "guarantee" :source "judged"})

(Claim a-slice-runs-a-recipe
  "status reads a slice :activated? true unless its own ledger's newer :activated/:deactivated entry is :deactivated: the slice recipe runs on it from its start. Any other workstream reads :activated? exactly as its own ledger's newer :activated/:deactivated entry says."
  {:evidence "test" :owner status :reads [status] :kind "guarantee" :source "judged"})

(Claim stall-candidate-reads-slice-activation
  "stall-candidate? reads whether a held workstream is activated as status's :activated? does under [a-slice-runs-a-recipe], so a slice the core holds open and idle is a stall candidate whether or not an open unit nobody holds remains."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim slice-landing-reads-as-landing
  "The observation reading-board builds of an open, unpaused, activated slice at :slice-reviewed or :slice-cleared — its :merge grant not held, or held with its landing failed — on which no failure only the person clears and no core ask stands, has :landing? true."
  {:evidence "test" :owner board/reading-board :reads [board/with-status board/observation] :kind "guarantee" :source "judged"})

(Claim slice-landing-reads-as-landing-of-answers
  "of answers the observation [slice-landing-reads-as-landing] describes — open, unpaused, activated, :owed-by :person and :landing? true, with no failure only the person clears and no core ask standing — :stalled false, :needs-you true and :needs :landing."
  {:evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

(Claim slice-landing-card-lands-through-its-drain
  "read-gates cards a slice owed the person's Land with one action, Land slice, which resolves through lane-drain's land! — an override where its drain has not cleared it — and offers no Wake."
  {:evidence "test" :owner read-gates :reads [read-gates] :kind "guarantee" :source "judged"})

(Claim slice-landing-card-lands-through-its-drain-no-merge-grant
  "core-resolve!'s Land grants :merge only at :release-candidate, and at :landing-refused with the implementation review passed, after appending a :landing :renewed that renews the refused landing — never at a slice position, whose slice lands by its drain."
  {:evidence "test" :owner core-resolve! :reads [core-resolve!] :kind "guarantee" :source "judged"})

(Claim granted-slice-is-the-seats
  "slice-position places a slice neither landed nor closed by one order, the first case that holds deciding: while its landing is under way — the person's grant or nido's, its landing not failed — at :slice-landing, the seat's move on its conductor's direction, owed by the agent and no landing; else, a cleared slice on an autonomous drain with fewer than three of nido's landing requests that slice-unlandable admits, at :slice-autonomous, nido's drain pass's move; else at the slice's other positions. A clearance, a landing request, a review and a record of the implementation place it only in the phase they were made in."
  {:evidence "test" :owner reading-drain/slice-position :reads [reading-drain/slice-position] :kind "guarantee" :source "judged"})

(Claim granted-slice-is-the-seats-placed-by-work
  "A slice's held :merge grant never re-places it: with-status places a slice where slice-position does, never at :land-granted, and its observation carries a deliberate wait — :landing-under-way at :slice-landing, :drain-pass at :slice-autonomous — so neither reads stalled and neither is carded for the position it is at: what still brings one to Needs you is a question the core holds open, or a failure only the person clears."
  {:evidence "test" :owner board/reading-board :reads [board/with-status board/observation board/row-gate] :kind "guarantee" :source "judged"})

(Claim slice-own-work-still-stalls
  "A slice at :slice-started, :implementing or :slice-implemented — its own unit open, nobody holding it, the core idle, no pause, failure or deliberate wait — still reads :stalled, :needs :system-error."
  {:evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

