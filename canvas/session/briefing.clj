(ns canvas.session.briefing
  "Self-spec: `nido.session.launcher` — what an agent finds when it arrives."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.design.check :as design]
            [canvas.platform.admission :as admission]
            [canvas.platform.clutch :as clutch]
            [canvas.session.commit-gate :as commit-gate]
            [canvas.session.container :as session-container]
            [canvas.session.state :as sstate :refer []]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-launcher
  "The session home: the briefing, the MCP config, and the agent files an agent reads on arrival.

   Written per session and RE-RENDERABLE, because a briefing composed once at boot goes stale —
   a link added later, a design scope decided by a baseline round afterwards.

   The design section is the part with teeth: it is rendered by fukan rather than read off disk,
   as PROSE rather than as the forms that authored it, and it carries no violation count. A count
   written here would be true at session:up and wrong by the agent's first edit, and a stale
   green is worse than no green at all — so the section says how to ask instead."
  (Operation mcp-path "A session's MCP config."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [sstate/session-home-dir]})
  (Operation claude-md-path "A session's CLAUDE.md."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [sstate/session-home-dir]})
  (Operation agents-md-path "A session's AGENTS.md."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [sstate/session-home-dir]})
  (Operation worktree-link "The link from a session home back to its worktree."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [sstate/session-home-dir]})
  (Operation session-mcp-path
    "A session's rendered MCP config — a launch input, keyed by the session, not its runtime."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [sstate/session-key]})
  (Operation write-session-mcp!
    "Render and write a session's MCP config: the repo's and the registry's servers, and a postgres
     server at each database copy its project's services export to it (:host, :port, :db, :user)."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string] [:worktree [:maybe Path]]
                            [:services [:maybe :map]]] [:maybe Path]]
     :delegates [session-mcp-path]})
  (Operation read-project-briefing
    "A project's own briefing markdown, spliced in verbatim. Kept to domain rules nido's generic
     briefing cannot state."
    {:signature [:=> [:catn [:project-name :project/id]] [:maybe :string]]})
  (Operation nido-add-dirs "The directories an agent needs beyond its worktree."
    {:signature [:=> [:catn] [:vector :string]]})
  (Operation ensure-worktree-baseline!
    "Write nido's launch baseline into a worktree's .claude/settings.local.json, keeping what the
     file already declares. Every hook it writes — nido's session hook, and the commit gate's,
     which with-gate adds — runs prefixed with shell-env of the child-env of the clutch this
     process acts for, the session's, so it acts for that clutch whatever NIDO_HOME the agent
     inherited."
    {:signature [:=> [:catn [:worktree :string] [:home :string]] :any]
     :delegates [clutch/child-env clutch/shell-env commit-gate/with-gate]})
  (Operation release-worktree-baseline!
    "Take the hooks that run from a session home out of a worktree's .claude/settings.local.json,
     keeping everything else the file declares. The file outlives the session and may be a
     checkout's own, read by every worktree linked to it."
    {:signature [:=> [:catn [:worktree :string] [:home :string]] :any]})
  (Operation design-section
    "What a session's briefing says of the design its project declares, rendered now — for a writer
     that must not wait for fukan's admission once it holds a lease of its own."
    {:signature [:=> [:catn [:project-name :string] [:worktree :string]] [:map [:section [:maybe :string]]]]
     :delegates [design/describe]})
  (Operation write-artifacts!
    "Write every session-home artifact. Its briefing gives the session's REPL host and port, its
     app's URL and every export of its project's services, as the session container's latest up
     recorded them (session-container's read-services); none before that. Takes the owning Run's
     directory as its own argument — a per-session fact. Every hook the session home installs,
     the commit gate's included, runs prefixed with shell-env of the child-env of the clutch this
     process acts for, the session's."
    {:signature [:=> [:catn [:ctx :map] [:run-dir [:maybe Path]]] :any]
     :delegates [claude-md-path agents-md-path mcp-path write-session-mcp!
                 read-project-briefing design/describe admission/job-cap-bytes session-container/read-services
                 clutch/child-env clutch/shell-env commit-gate/with-gate]})
  (Operation session-services
    "The services record a session's latest up wrote into the session's own state directory, keyed
     by the session whatever runtime it is on; nil where it is not up."
    {:signature [:=> [:catn [:project-name [:maybe :string]] [:session-name [:maybe :string]]] [:maybe :map]]
     :delegates [session-container/read-services]})
  (Operation session-briefing
    "The briefing text, from persisted state and the services the session's latest up recorded.
     Every nido command it gives carries shell-env of the child-env of the clutch this process
     acts for, the session's."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]
                            [:instance-id [:maybe :session/instance-id]]] :string]
     :delegates [read-project-briefing design/describe session-container/read-services
                 clutch/child-env clutch/shell-env]})
  (Operation rerender-briefing!
    "Re-render only the briefing files — for when what it should say changed without the session
     restarting."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]
                            [:instance-id :session/instance-id]] :any]
     :delegates [session-briefing claude-md-path agents-md-path]})
  (Operation remove-artifacts!
    "Remove a session home, first taking its hooks out of the worktree it points at. No-op when
     it is already gone."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] :any]
     :delegates [sstate/session-home-dir release-worktree-baseline!]}))
