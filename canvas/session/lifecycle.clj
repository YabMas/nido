(ns canvas.session.lifecycle
  "Self-spec: `nido.session.lifecycle` — bringing a session up, down and back."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.desk :as desk]
            [canvas.session.state :as sstate :refer []]
            [canvas.session.test-pg :as tpg]
            [fukan.common.typing.malli]))

(Kind BootHandoff
  "What `up!` with `:wait false` returns when a background boot carries the session's services:
   the session, the boot's pid and the log it writes. The services are not up yet; the session's
   registry placeholder names the same pid until the boot's registration replaces it."
  [:map [:session :string] [:boot-pid :int] [:log Path]])

(Module session-lifecycle
  "The verbs a person or a lane uses on a session: up, down, restart, reset, destroy, enter.

   Everything here is keyed by a session NAME and resolves its own coordinates, which is what
   lets a task say `up! \"fix-thing\"` without knowing where a worktree lives or what an instance
   id is. The resolution order — explicit option, then cwd, then registry — is why a command run
   inside a worktree needs no arguments at all.

   Down PRESERVES the worktree and the state directory; destroy is the one that does not. Two
   verbs rather than a flag, because the destructive one should have to be named.

   It also hides which directories are a session's own to remove: only its worktree-path inside
   the project's worktrees dir, never the project directory, anything above it, or a source
   checkout. destroy! and the recreating up! refuse any other with {:reason :not-owned :path …},
   before they stop or remove anything — the one place every removal path ends.

   Every verb's start of a session's services waits for a lease of the :session-start kind from
   platform-admission, held for that start: a bring-up waits for memory measured to fit it."
  {:child [BootHandoff]}
  (Operation resolve-project "The active project: explicit, then cwd, then registry."
    {:signature [:=> [:catn [:opts :map]] [:maybe :project/id]]})
  (Operation worktrees-dir "Where this project's worktrees live."
    {:signature [:=> [:catn [:project-name :project/id] [:project-dir Path]] Path]})
  (Operation worktree-path "A named session's worktree."
    {:signature [:=> [:catn [:project-name :project/id] [:project-dir Path] [:name :string]] Path]
     :delegates [worktrees-dir]})
  (Operation canonical "An absolute, symlink-resolved path — how two spellings of one worktree
     are recognised as the same worktree."
    {:signature [:=> [:catn [:p :any]] Path]})
  (Operation session-from-cwd "Which session a directory belongs to, via the worktree registry."
    {:signature [:=> [:catn [:cwd [:? :any]]] [:maybe :map]] :delegates [canonical sstate/read-registry]})
  (Operation workspace-stale?
    "Whether a jj result is the stale-working-copy refusal — the one jj failure that names its
     own remedy. Whether running that remedy is safe is the caller's call: it is where the
     workspace holds nothing jj has not recorded, and not where it may hold an agent's edits."
    {:signature [:=> [:catn [:result :map]] :boolean]})
  (Operation create-symlink-worktree!
    "Point a worktree at an existing checkout. Refuses when something is already there — a lite
     session must never overwrite a real worktree."
    {:signature [:=> [:catn [:wt-path Path] [:target Path]] :any]})
  (Operation remove-symlink-worktree!
    "Delete the symlink. Refuses to recurse, because following it would delete the checkout."
    {:signature [:=> [:catn [:wt-path Path]] :any]})
  (Operation with-runtime-lock
    "Run a function holding one runtime's lifecycle lock, the one every verb that starts or stops
     its services takes — for what changes a runtime's services outside a verb: an on-demand
     front starting or stopping its JVM."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:verb :keyword] [:f [:=> [:cat] :any]]] :any]})
  (Operation session-coords "A named session's worktree path and instance id."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :map]
     :delegates [resolve-project worktree-path]})
  (Operation session-weight "The weight a named session's record should carry, read from its profile."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :keyword] :delegates [session-coords]})
  (Operation session-name-problem
    "Why a string cannot name a session, or nil when it can. The name becomes a directory, a jj
     bookmark and a revset pattern, so it admits only what all three accept."
    {:signature [:=> [:catn [:s :any]] [:maybe :string]]})
  (Operation up!
    "Bring a session up: worktree if missing, then its services. REFUSES a name
     `session-name-problem` rejects, before the start — so it is never kept as a failure.
     `:wait false` returns once the session is addressable and leaves its services to a
     detached boot that is this same verb, blocking — returning that boot's BootHandoff."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]
     :delegates [worktree-path session-name-problem]})
  (Operation down! "Stop a session. Worktree and state are PRESERVED."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation sync!
    "Bring the checkout a worktree's runtime runs out of up to date with every member's working
     copy, holding that runtime's lifecycle lock, so no join or departure falls between reading
     its members and refreshing its checkout."
    {:signature [:=> [:catn [:worktree Path]] [:maybe Path]]})
  (Operation restart! "Stop then start, worktree untouched."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation with-runtime-to-itself
    "Run a verb that alters or measures a runtime as a whole under the locks of every runtime the
     session touches, refusing while any other session is on one."
    {:signature [:=> [:catn [:verb :keyword] [:name :string] [:opts :map] [:f :any]] :any]
     :delegates [session-coords]})
  (Operation reset!
    "Recovery for a session in a bad state: stop it, clear what can be rebuilt, bring it back."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation isolate!
    "Move a session onto a PRIVATE Postgres clone — what you do before something destructive,
     so the shared cluster is not what you are experimenting on."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]
     :delegates [sstate/write-pg-mode-override!]})
  (Operation share! "Move a session back onto the shared cluster."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]
     :delegates [sstate/clear-pg-mode-override!]})
  (Operation destroy! "Bring a session down and remove its worktree and state — REFUSING, before it stops anything, a worktree that is not the session's own (`:not-owned`), and once it is stopped one whose uncommitted work would go with it (`:uncommitted-work`), unless forced. The one that does not preserve — except the state of a process the stop could not show was gone, which is its only record, and a runtime other sessions are still on.
     Drops the runtime's test database itself once no other session is on it: the service protocol has no destroy, and stop keeps it."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]
     :delegates [tpg/drop-session-db!]})
  (Operation runtime-of
    "The runtime a named session is up on, with the key it was started under and whether it still
     owes a checkout of its own, or nil when it is down. The key is nil for a runtime started
     before runtimes recorded one."
    {:signature [:=> [:catn [:name :string] [:opts :map]]
                 [:maybe [:map [:instance-id :string] [:key [:maybe :string]]
                          [:owes-checkout? :boolean]]]]})
  (Operation status "What state a named session is in."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation cd-target-file
    "The file a shell wrapper polls to learn where to cd. A process cannot change its parent's
     directory, so the handoff is a file the wrapper reads after nido exits."
    {:signature [:=> [:catn] Path]})
  (Operation resolve-cd-target "The directory entering a session should land in."
    {:signature [:=> [:catn [:name :string] [:opts :map]] [:maybe Path]]})
  (Operation enter! "Hand a directory to the parent shell."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any] :delegates [resolve-cd-target cd-target-file]})
  (Operation warp? "Whether a spawned session opens as a tab for the person — inside Warp here, or
     always when their desk is on another machine."
    {:signature [:=> [:catn] :boolean] :delegates [desk/opens-terminals?]})
  (Operation spawn-tab! "Ask the person's desk for a terminal tab at a session's cd target — its
     home unless :cd says worktree. Given :command, the tab runs it, on nido's host, as though
     typed at its prompt; given none, the tab is a bare shell."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]
     :delegates [resolve-cd-target desk/request!]})
  (Operation list-all-data "Every session for a project, as data."
    {:signature [:=> [:catn [:opts :map]] :map] :delegates [resolve-project sstate/read-registry]})
  (Operation list-all "Every session for a project, printed."
    {:signature [:=> [:catn [:opts :map]] :any] :delegates [list-all-data]})
  (Operation session-home-coords-from-cwd "The session whose HOME a directory is, if it is one."
    {:signature [:=> [:catn [:cwd [:? :any]]] [:maybe :map]]})
  (Operation worktree-from-cwd "The worktree a directory belongs to, from anywhere inside it."
    {:signature [:=> [:catn [:cwd [:? :any]]] [:maybe Path]]
     :delegates [session-home-coords-from-cwd]})
  (Operation link-add! "Add a link to the resolved session."
    {:signature [:=> [:catn [:session-arg :any] [:opts :map]] :any]})
  (Operation link-remove! "Drop a link from the resolved session."
    {:signature [:=> [:catn [:session-arg :any] [:opts :map]] :any]})
  (Operation link-list "Print the resolved session's links, grouped."
    {:signature [:=> [:catn [:session-arg :any] [:opts :map]] :any]})

  (Operation classify-push
    "What a `jj git push` actually did, read from its output rather than its exit code.
     Pure, and separate from the push because this is the fact a landing is recorded on:
     jj exits 0 whether it pushed, the remote already matched, or there was no such
     bookmark, and the last two both print `Nothing changed.` — so exit status cannot
     tell a landing from a bookmark that was never set. :advanced and :already-there are
     both safe to record against; an unrecognised shape is refused rather than assumed."
    {:signature [:=> [:catn [:result :map]] :map]})
  (Operation advance-remote!
    "Point a bookmark at a revision and push it — the only thing in nido that advances a
     remote ref. Never throws on a push that did not land: the outcome is the caller's to
     read, because the caller is the only one that knows what an unpushed revision means
     for the record it was about to write."
    {:signature [:=> [:catn [:worktree Path] [:bookmark :string] [:rev :string]] :map]
     :delegates [classify-push]}))
