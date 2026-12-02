(ns canvas.coordinator.lane.landing
  "Self-spec: `nido.coordinator.lane.landing` — landing a workstream by its project's procedure."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.integration.github :as github]
            [canvas.platform.project :as project :refer [ProjectName]]))

(Module lane-landing
  "Land a workstream's change on its project's main by the procedure the project declares.

   HIDES which procedure a project lands by and what each one runs: everything above asks for a
   landing, or whether a landing names a PR, and never names a merge strategy, a merge queue or a
   push. That is what lets the gate, the seat's one landing verb and the commit gate stay the same
   for every project."
  (Operation land!
    "Land by the project's declared procedure (project/landing): :pr-auto lands the PR as one merge
     through github/land-pr! (collapsing the open stack it tops), :pr-squash squash-merges it now,
     :push-main runs `bb nido:land` in :dir. :prs is the workstream's own :github refs; the PR is
     :pr, or — with no :pr — the top of the one open stack holding every open PR of :prs, else the
     one open PR of :prs no other is based on (several: the one whose head contains the others',
     github/head-contains?), else the one ref there is. A partly stacked :prs is refused. A PR in
     no stack whose base is another own PR's head branch has its base first moved to the default
     branch (github/retarget-pr!). A PR procedure with no PR to settle on, a base that is neither
     the default branch nor an own PR's branch, and a declaration project/landing refuses are
     refused before anything is written.
     {:status :ok :procedure … :via …} or {:error … :detail}, :detail a sentence saying what
     blocked the landing and what the person does next, :github GitHub's own words beside it."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:opts :map]] :map]
     :delegates [project/landing github/land-pr! github/squash-pr! github/pr-stack
                 github/pr-branches github/head-contains? github/retarget-pr!]})
  (Operation names-pr?
    "Whether the project's landing names a PR — what a caller must supply to land! and what the
     commit gate checks against the workstream's own PR — without saying which procedure it is:
     true for a PR procedure, false for one that pushes main; project/landing's refusal for a
     declaration it refuses."
    {:signature [:=> [:catn [:project ProjectName]] [:or :boolean [:map [:error :keyword]]]]
     :delegates [project/landing]}))
