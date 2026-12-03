(ns canvas.session.snapshot
  "Self-spec: `nido.session.snapshot` — a read-only checkout of a project's main."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module session-snapshot
  "A copy of a project's main for an agent that reads a project's code and must not change it,
   owned by whoever asked for it: main's files alone, with no repository behind them.

   HIDES how main's files are read out of the project's repository — jj or plain git — where the
   copy is kept, that its files are written read-only, and that it is pinned to the commit main
   named when it was made. Nothing in it is a repository, a workspace of one or a link into one,
   so nothing done in it reaches the project's repository, its checkout or any session's worktree.
   Its owner releases it, which deletes it."
  (Operation checkout!
    "A read-only copy of `project`'s main for `owner`, made once and answered again while it
     stands: `{:dir :commit}`, or `{:refused :no-main :why}` when the project has no main."
    {:signature [:=> [:catn [:project :string] [:owner :string]]
                 [:or [:map [:dir :string] [:commit :string]]
                      [:map [:refused [:= :no-main]] [:why :string]]]]})
  (Operation release!
    "Delete `owner`'s copy of `project`'s main, when there is one."
    {:signature [:=> [:catn [:project :string] [:owner :string]] :any]}))
