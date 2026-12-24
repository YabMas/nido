(ns canvas.coordinator.lane.landing
  "Self-spec: `nido.coordinator.lane.landing` — landing a workstream by its project's procedure."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.pipeline :as reading]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.integration.github :as github]
            [canvas.platform.project :as project :refer []]))

(Module lane-landing
  "Land a workstream's change on its project's main by the procedure the project declares.

   HIDES which procedure a project lands by and what each one runs: everything above asks for a
   landing, or whether a landing names a PR, and never names a merge strategy, a merge queue or a
   push. That is what lets the gate, the seat's one landing verb and the commit gate stay the same
   for every project."
  (Operation land!
    "Land by the procedure the workstream's recipe is bound to — what project/landing declared when
     it was bound, so a project that changes its declaration later moves no workstream already
     bound: :pr-auto lands the PR as one merge
     through github/land-pr! (collapsing the open stack it tops), :pr-squash squash-merges it now,
     :push-main runs `bb nido:land` in :dir. :prs is the workstream's own :github refs; the PR is
     :pr, or — with no :pr — the top of the one open stack holding every open PR of :prs, else the
     one open PR of :prs no other is based on (several: the one whose head contains the others',
     github/head-contains?), else the one ref there is. A partly stacked :prs is refused. A PR in
     no stack whose base is another own PR's head branch has its base first moved to the default
     branch (github/retarget-pr!). A PR procedure with no PR to settle on, a base that is neither
     the default branch nor an own PR's branch, a bound declaration project/landing refused, and a
     workstream bound to no recipe (:unbound, naming the backfill) are refused before anything is
     written. So is a PR that does not hold :commit, the finished commit of the working copy the
     landing runs from, where the caller names one (github/commit-contains?).
     {:status :ok :procedure … :via …} or {:error … :detail}, :detail a sentence saying what
     blocked the landing and what the person does next, :github GitHub's own words beside it."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:opts :map]] :map]
     :delegates [workstream/recipe-binding github/land-pr! github/squash-pr! github/pr-stack
                 github/pr-branches github/head-contains? github/commit-contains?
                 github/retarget-pr!]})
  (Operation on-its-way
    "Whether the landing asked of a workstream was handed to GitHub already and is still on its way:
     {:status :ok :already :queued|:auto|:merged :pr}, nil when there is a landing to make, or
     {:status :undecided :pr :detail} when GitHub's answer could not be had, or a PR only set to
     auto-merge is not known to hold the working copy's finished commit. Asks the record first,
     then GitHub; writes nothing."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:opts :map]] [:maybe :map]]
     :delegates [workstream/read-ws workstream/entries-of github/merge-state github/commit-contains?]})
  (Operation lands-pr?
    "Whether a landing declaration lands a PR, without saying which procedure it is: true for a PR
     procedure, false for one that pushes main; a refusal answered as that refusal."
    {:signature [:=> [:catn [:landing :any]] [:or :boolean [:map [:error :keyword]]]]
     :delegates [reading/lands-pr?]})
  (Operation names-pr?
    "Whether a workstream's landing names a PR — the landing its recipe is bound to: what a caller
     must supply to land! and what the commit gate checks against the workstream's own PR — without
     saying which procedure it is: true for a PR procedure, false for one that pushes main; the
     refusal its binding holds for a declaration the registry refused; and an :unbound refusal
     naming the backfill for a workstream bound to no recipe, which lands by no default."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:or :boolean [:map [:error :keyword]]]]
     :delegates [workstream/recipe-binding lands-pr?]}))
