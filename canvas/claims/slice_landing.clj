(ns canvas.claims.slice-landing
  "The claims the slice-landing design commits nido to: a drain slice whose review passed and whose
   landing record-drain places as the person's owes the person its Land, so Needs you cards it as a
   landing through its drain, never as a stall; one whose landing is under way, or that nido's drain
   pass lands, is no person's move and no stall.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [land!]]
            [canvas.coordinator.lane.drive :refer [status]]
            [canvas.coordinator.record.drain :refer [slice-position]]
            [canvas.coordinator.view.activity :refer [of]]
            [canvas.coordinator.work :refer [coordinator-work core-resolve! read-gates]]))

(Claim reviewed-slice-owes-the-persons-land
  "A slice placed at :slice-reviewed or :slice-cleared has :land as its next move, owed by :person; whether its drain's coordinator cleared it decides only whether the person's Land is an override, never who owes the move. slice-position places a slice there only while its landing is not under way and, once cleared, only while its drain is supervised, nido's three landing requests on it are spent, or slice-unlandable refuses it — as [positions-owed-by-mode] (canvas.claims.drain-autonomy) says; a slice whose held :merge grant's landing failed is placed there again on those same terms, by the order [granted-slice-is-the-seats] states."
  {:about [status slice-position] :evidence "test" :reads [status slice-position] :kind "guarantee" :source "judged"})

(Claim a-slice-runs-a-recipe
  "status reads a slice :activated? true unless its own ledger's newer :activated/:deactivated entry is :deactivated: the slice recipe runs on it from its start. Any other workstream reads :activated? exactly as its own ledger's newer :activated/:deactivated entry says."
  {:about [status] :evidence "test" :owner status :reads [status] :kind "guarantee" :source "judged"})

(Claim stall-candidate-reads-slice-activation
  "stall-candidate? reads whether a held workstream is activated as status's :activated? does under [a-slice-runs-a-recipe], so a slice the core holds open and idle is a stall candidate whether or not an open unit nobody holds remains."
  {:about [coordinator-work] :evidence "test" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim slice-landing-reads-as-landing
  "The observation coordinator-work builds of an open, unpaused, activated slice at :slice-reviewed or :slice-cleared — its :merge grant not held, or held with its landing failed — on which no failure only the person clears and no core ask stands, has :landing? true, and `of` answers it :stalled false, :needs-you true and :needs :landing."
  {:about [of coordinator-work] :evidence "test" :reads [of coordinator-work] :kind "guarantee" :source "judged"})

(Claim slice-landing-card-lands-through-its-drain
  "read-gates cards such a slice with one action, Land slice, which resolves through lane-drain's land! — an override where its drain has not cleared it — and offers no Wake; core-resolve!'s Land grants :merge only at :release-candidate and :published, never at a slice position."
  {:about [read-gates core-resolve! land!] :evidence "test" :reads [read-gates core-resolve! land!] :kind "guarantee" :source "judged"})

(Claim granted-slice-is-the-seats
  "A slice's held :merge grant never re-places it: coordinator-work places it where slice-position does, never at :land-granted. slice-position places a slice neither landed nor closed by one order, the first case that holds deciding: while its landing is under way — the person's grant or nido's, its landing not failed — at :slice-landing, the seat's move on its conductor's direction, owed by the agent and no landing; else, a cleared slice on an autonomous drain with fewer than three of nido's landing requests that slice-unlandable admits, at :slice-autonomous, nido's drain pass's move; else at the slice's other positions. The observation of either carries a deliberate wait — :landing-under-way at :slice-landing, :drain-pass at :slice-autonomous — so `of` reads neither stalled: neither raises a gate nor reaches Needs you, and neither is carded Wake."
  {:about [coordinator-work of slice-position] :evidence "test" :reads [coordinator-work of slice-position] :kind "guarantee" :source "judged"})

(Claim slice-own-work-still-stalls
  "A slice at :slice-started, :implementing or :slice-implemented — its own unit open, nobody holding it, the core idle, no pause, failure or deliberate wait — still reads :stalled, :needs :system-error."
  {:about [of] :evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

(Claim slice-landing-is-verified
  "The change lands with tests that bb nido:test runs: one of [slice-landing-reads-as-landing] that fails on main before the change, one of [slice-landing-card-lands-through-its-drain], and one of [slice-own-work-still-stalls]; and bb nido:test and bb nido:design:check pass on the landed tree."
  {:about [of read-gates coordinator-work] :evidence "round" :reads [of read-gates coordinator-work] :kind "guarantee" :source "judged"})
