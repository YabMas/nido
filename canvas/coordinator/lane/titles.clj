(ns canvas.coordinator.lane.titles
  "Self-spec: `nido.coordinator.lane.titles` — the board's generated workstream titles."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.platform.project :refer [ProjectName]]))

(Module lane-titles
  "One short sentence-case title per open workstream, generated from the row's basis and stored
   with it, so a sweep regenerates only the titles whose basis moved; and the table that names a
   session's terminal tab by its workstream's title.

   HIDES the prompt a title is asked for with and what counts as a title in the reply. A title is
   asked of the light model tier with no tools, through coordinator-agent's one-shot call; it
   names no provider."
  (Operation generate
    "A title summarising a basis, or nil when the call fails, times out or answers no title."
    {:signature [:=> [:catn [:basis :string]] [:maybe :string]]})
  (Operation refresh-project!
    "Generate every stale title of a project's open workstreams and clear those with no basis;
     how many were written or cleared."
    {:signature [:=> [:catn [:project ProjectName] [:gen [:? [:=> [:cat :string] [:maybe :string]]]]] :int]})
  (Operation tab-titles-path
    "Where the session-dir-to-title table a shell hook names terminal tabs by is written."
    {:signature [:=> [:catn] :string]})
  (Operation tab-titles
    "[dir title] pairs for every session home and live worktree of a project's open workstreams."
    {:signature [:=> [:catn [:project ProjectName]] [:vector [:tuple :string :string]]]})
  (Operation write-tab-titles!
    "Rewrite the tab-title table from every project given, atomically, skipping an unchanged one."
    {:signature [:=> [:catn [:projects [:sequential ProjectName]]] :boolean]}))
