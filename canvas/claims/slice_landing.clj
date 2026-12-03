(ns canvas.claims.slice-landing
  "The claims the slice-landing design commits nido to: a drain slice whose review passed owes the
   person its Land, so Needs you cards it as a landing through its drain, never as a stall.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [land!]]
            [canvas.coordinator.lane.drive :refer [status]]
            [canvas.coordinator.record.drain :refer [slice-position]]
            [canvas.coordinator.view.activity :refer [of]]
            [canvas.coordinator.work :refer [coordinator-work core-resolve! read-gates]]))

(Claim reviewed-slice-owes-the-persons-land
  "A slice placed at :slice-reviewed or :slice-cleared has :land as its next move, owed by :person; whether its drain's coordinator cleared it decides only whether the person's Land is an override, never who owes the move."
  {:about [status slice-position] :evidence "test"})

(Claim a-slice-runs-a-recipe
  "status reads a slice :activated? true unless its own ledger's newer :activated/:deactivated entry is :deactivated: the slice recipe runs on it from its start. Any other workstream reads :activated? exactly as its own ledger's newer :activated/:deactivated entry says."
  {:about [status] :evidence "test"})

(Claim stall-candidate-reads-slice-activation
  "stall-candidate? reads whether a held workstream is activated as status's :activated? does under [a-slice-runs-a-recipe], so a slice the core holds open and idle is a stall candidate whether or not an open unit nobody holds remains."
  {:about [coordinator-work] :evidence "test"})

(Claim slice-landing-reads-as-landing
  "The observation coordinator-work builds of an open, unpaused, activated slice at :slice-reviewed or :slice-cleared, whose :merge grant the core does not hold and on which no failure only the person clears and no core ask stands, has :landing? true, and `of` answers it :stalled false, :needs-you true and :needs :landing."
  {:about [of coordinator-work] :evidence "test"})

(Claim slice-landing-card-lands-through-its-drain
  "read-gates cards such a slice with one action, Land slice, which resolves through lane-drain's land! — an override where its drain has not cleared it — and offers no Wake; core-resolve!'s Land grants :merge only at :release-candidate and :published, never at a slice position."
  {:about [read-gates core-resolve! land!] :evidence "test"})

(Claim granted-slice-is-the-seats
  "A slice at :slice-reviewed or :slice-cleared whose :merge grant the core holds is placed :land-granted, so the move its placed position names is the seat's — owed by the agent — and it is no landing. While the core does nothing on such a slice and nothing else moves it, `of` reads it as it reads any agent-owed :land-granted row: stalled, needing the person as a :system-error, carded Wake."
  {:about [coordinator-work of] :evidence "test"})

(Claim slice-own-work-still-stalls
  "A slice at :slice-started, :implementing or :slice-implemented — its own unit open, nobody holding it, the core idle, no pause, failure or deliberate wait — still reads :stalled, :needs :system-error."
  {:about [of] :evidence "test"})

(Claim slice-landing-is-verified
  "The change lands with tests that bb nido:test runs: one of [slice-landing-reads-as-landing] that fails on main before the change, one of [slice-landing-card-lands-through-its-drain], and one of [slice-own-work-still-stalls]; and bb nido:test and bb nido:design:check pass on the landed tree."
  {:about [of read-gates coordinator-work] :evidence "round"})
