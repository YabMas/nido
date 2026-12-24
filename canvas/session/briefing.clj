(ns canvas.session.briefing
  "Self-spec: `nido.session.launcher` — what an agent finds when it arrives."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.design.check :as design]
            [canvas.platform.admission :as admission]
            [canvas.platform.clutch :as clutch]
            [canvas.session.commit-gate :as commit-gate]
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
  (Operation write-session-mcp! "Render and write a session's MCP config."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string] [:worktree Path]
                            [:pg-svc :any] [:pg-port :any]] [:maybe Path]]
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
  (Operation write-artifacts!
    "Write every session-home artifact. Takes the owning Run's directory as its own argument —
     a per-session fact, kept out of the project's shared session.edn. Every hook the session
     home installs, the commit gate's included, runs prefixed with shell-env of the child-env of
     the clutch this process acts for, the session's."
    {:signature [:=> [:catn [:ctx :map] [:session-edn :map] [:run-dir [:maybe Path]]] :any]
     :delegates [claude-md-path agents-md-path mcp-path write-session-mcp!
                 read-project-briefing design/describe admission/job-cap-bytes
                 clutch/child-env clutch/shell-env commit-gate/with-gate]})
  (Operation live-services-prompt
    "What is already RUNNING for a worktree, as a system-prompt block — nil when nothing is.

     The briefing's own answer to this question, addressed to the one reader that cannot receive
     the briefing. An agent launched with the worktree as its cwd discovers instruction files by
     walking up from there, and what it finds is the PROJECT's — `agent-guidance` writes nido's
     rules beside them only where the project ships none. So the system prompt is the only layer
     left, and this is the part of the briefing that has to reach it: which services this session
     already provisions, and on which ports — and, when its JVM runs out of another working copy,
     how the reader loads what it changes from its own, by that copy's path when it is given."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:worktree [:maybe Path]]] [:maybe :string]]
     :delegates [sstate/read-session]})
  (Operation session-briefing
    "The briefing text, from persisted state and live readings. Every nido command it gives
     carries shell-env of the child-env of the clutch this process acts for, the session's."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]
                            [:instance-id [:maybe :session/instance-id]]] :string]
     :delegates [read-project-briefing design/describe clutch/child-env clutch/shell-env]})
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
     :delegates [sstate/session-home-dir release-worktree-baseline!]})
  (Claim front-ports-are-the-sessions-briefing
    "For an on-demand runtime, what an agent is told of its session — the briefing and the live-services prompt — names the front's nREPL and app ports, and never the JVM's own nREPL port or the app's bound port. Those inner ports are the runtime's own, kept in its context for its services' configuration."
    {:evidence "round" :reads [session-briefing live-services-prompt] :kind "guarantee" :source "judged"})
  (Claim briefing-says-first-call-waits
    "For an on-demand runtime, the briefing names the front's nREPL port with the same `clj-nrepl-eval -p <port>` command, and says that the JVM starts on the first call, which waits for it, rather than that it is already warm."
    {:evidence "round" :kind "guarantee" :source "judged"}))
