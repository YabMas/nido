(ns canvas.tasks.nido-land
  "Self-spec: `tasks.nido-land` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.daemon.lifecycle :as daemon]
            [canvas.design.footprint :as footprint]
            [canvas.tasks.nido-envision :as nido-envision]
            [canvas.core.release :as release]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.jj :as jj]
            [canvas.platform.test-slot :as test-slot]
            [fukan.common.typing.malli]))

(Module nido-land
  "The landing gate: refuse a branch whose design does not stand right now, and record the landing
   once main holds it. HIDES the landing's workspace, the order of the gate's steps, the push, and
   what follows it — the core upgrade, or for a Surface-only arc the dashboard's move alone onto a
   release of its own — carrying the arc's classification on the gate's result."
  (Operation check
    "The landing gate: every question, and a refusal from any is a refusal."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation claims-check
    "Whether the fabric, read on the tree being landed, is clear for this change: every claim the
     change put at stake — its code or its text moved since it left main — is live there, judged at
     what it reads now with no finding open against it, and no public function it added goes
     unaccounted for; and, when its workstream's design was envisioned on the fabric, that design
     still clears. What a review judged is read back from the fabric's ledgers; a judge is asked
     only of claims that passed on this tree and that a finding alone now holds back, and not at
     all where its caller says another check refuses already. A reading that cannot be had refuses,
     and so does a tree whose project cannot be told."
    {:signature [:=> [:catn [:files :string] [:cwd :string] [:may-ask? [:? :boolean]]] :int]})
  (Operation cmd
    "bb entry point: exits non-zero on a refusal, so a recipe that runs it before"
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation record
    "Record the landing of the commit given, else the worktree's tip, once origin's main holds it:
     close the workstream and append a :merged naming that commit and the design that stands, once however often it runs.
     A tip main does not hold, or a design that does not stand, is refused with its way out."
    {:signature [:=> [:catn [:args [:* :any]]] :int]})
  (Operation record-cmd
    "bb entry point: exits non-zero when the landing is not recorded, so the recipe's step stops there."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation gate!
    "Land one revision — the one named, else the cwd's tip read once — on origin's main or refuse:
     refused before anything else unless the clutch it runs for is the mothership, or the legacy
     home on a machine not yet adopted; then fetch, duplicate its arc onto origin's main in a jj workspace of its own (the duplicate
     abandoned on a conflict, and each copy main's content empties dropped — none left is nothing
     to land, refused) and run the landing check over that workspace's files on the cwd's
     workstream; then take platform-test-slot's slot — saying it is queued, and behind whom, while
     it waits — and holding it, fetch and duplicate again, check again only when origin's main moved
     since, bb nido:test there, ask the workstream's ledger once more whether the design stands, push, and release the slot once origin has answered the push, then forget
     the workspace. Its inner bb nido:test runs under the landing's hold (hold-env), never waiting
     on it. When no revision was named, a push origin
     took is followed by rebasing the cwd's arc onto origin's main, dropping what main's content
     empties; a named revision leaves the cwd's commits where they were. The arc is classified once,
     over the copy of the tip, from its paths against origin's main (both sides of a rename) and the
     declared bands: a Surface-only arc runs only the test namespaces that reach Surface, every
     other the whole suite, less the tests that start a real fukan when it changes nothing they exercise. {:landed :footprint} or {:refused :way-out}; it records nothing."
    {:signature [:=> [:catn [:cwd :string] [:rev [:? :string]]] :map]
     :delegates [check footprint/footprint clutch/current test-slot/with-slot test-slot/hold-env]})
  (Operation restart-daemon!
    "Put the mothership's core, intake host and dashboard on the code that landed, holding the
     clutch's upgrade lock from before its rebase through the upgrade it runs, which runs under the
     hold handed down to it, and rebasing nothing while another process holds it: rebase the
     checkout the mothership's projects registry names as the nido project's :directory onto
     origin's main, then upgrade the mothership's core from it (`nido:core:upgrade`, run as a child
     given the mothership's child-env, the mothership found among clutches, or the legacy home's
     before adoption), which
     restarts the other two once the new release serves and points the dashboard's own release
     link at that release with current, so all three end on one release. A rebase that fails,
     conflicts or leaves the checkout without the landing is undone and upgrades nothing.
     {:upgraded <commit>} | {:skipped :way-out} | {:failed :way-out}."
    {:signature [:=> [:catn [:landed :string]] :map]
     :delegates [clutch/current clutch/clutches clutch/child-env jj/rebase-onto-main!
                 release/with-upgrade-lock]})
  (Operation land
    "bb nido:land: the gate over the revision given, else the worktree's tip read once; a line
     saying origin's main took the push, once it has; then the recording, on the worktree's
     workstream, of the commit the gate landed; then the services put onto it by what the gate
     classified, under the clutch's upgrade lock as restart-daemon! holds it — for a Surface-only
     arc the checkout rebased as restart-daemon! rebases it and the dashboard alone moved onto the
     landed tree (`nido:core:upgrade :only dashboard`, run there as a child): a new release, the
     dashboard's own link pointed at it and the dashboard alone restarted, the core and the intake
     host keeping their pids and their release, core/current untouched, and the dashboard put back
     on the release it ran when it does not serve; for every other, restart-daemon!. One `land · `
     line says which — `land · dashboard moved onto <commit> · core not upgraded` for the move. No
     option of the verb skips that step."
    {:signature [:=> [:catn [:args [:* :any]]] :int]
     :delegates [gate! record restart-daemon! release/with-upgrade-lock]})
  (Operation land-cmd
    "bb entry point for land: run in no landing Job and naming no revision, it first sees the worktree's change reviewed as it is (review-first!), and stops where that is refused; then it runs the landing again as the :landing Job it is, through the job-client under its clutch's operator, so every Job the landing opens is opened under it; exits non-zero when nothing was landed, the landing was not recorded, or the restart failed."
    {:signature [:=> [:catn [:args [:* :any]]] :any] :delegates [land nido-envision/review-first!]}))
