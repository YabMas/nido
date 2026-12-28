(ns canvas.session.lifecycle
  "Self-spec: `nido.session.lifecycle` — bringing a session up, down and back."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.desk :as desk]
            [canvas.session.state :as sstate :refer []]
            [fukan.common.typing.malli]))

(Kind BootHandoff
  "What `up!` with `:wait false` returns when a background boot carries the session's services:
   the session, the boot — by the id of its verb container (`:verb`) in nido's runtime, by its pid
   (`:boot-pid`) outside it — and the log it writes. The services are not up yet; the session's
   registry placeholder names the boot that has taken the session until its registration replaces it."
  [:map [:session :string] [:verb {:optional true} :string] [:boot-pid {:optional true} :int] [:log Path]])

(Module session-lifecycle
  "The verbs a person or a lane uses on a session: up, down, restart, reset, destroy.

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

   A session is one container of nido's runtime: up! makes it and brings its project's declared
   services up, down! stops it, destroy! removes it. Every verb holds the session's own lock, in
   this process and across processes, for as long as it acts."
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
  (Operation session-coords "A named session's worktree path and instance id."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :map]
     :delegates [resolve-project worktree-path]})
  (Operation session-weight "The weight a named session's record should carry, read from its profile."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :keyword] :delegates [session-coords]})
  (Operation session-name-problem
    "Why a string cannot name a session, or nil when it can. The name becomes a directory, a jj
     bookmark and a revset pattern, so it admits only what all three accept."
    {:signature [:=> [:catn [:s :any]] [:maybe :string]]})
  (Operation holding-session!
    "Run a function under a session's lifecycle lock, which each of its verbs holds from beginning to
     end; throws at once where a verb holds it."
    {:signature [:=> [:catn [:key :string] [:verb :keyword] [:f [:=> [:cat] :any]]] :any]})
  (Operation up!
    "Bring a session up: worktree if missing, then its services. REFUSES a name
     `session-name-problem` rejects, before the start — so it is never kept as a failure.
     `:wait false` returns once the session is addressable and leaves its services to a
     detached boot that is this same verb, blocking — returning that boot's BootHandoff.
     Answers a :warning where a destroy stopped as it removed the worktree."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]
     :delegates [worktree-path session-name-problem]})
  (Operation verb-id
    "The id of the verb container this process runs in, or nil outside one. In nido's runtime every
     session verb — up, down, restart, reset, destroy, service — run outside a verb container runs
     in one, detached from whoever asked, so a core upgrade meanwhile leaves it to finish."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation plain-data
    "A value as plain data a verb's request and answer carry across containers. Pure."
    {:signature [:=> [:catn [:x :any]] :any]})
  (Operation verb-outcome
    "What a verb answered, from its verb container's end: the answer it printed, or a throw carrying
     the failure it printed, or its exit and last lines."
    {:signature [:=> [:catn [:verb :string] [:name :string] [:end :map]] :any]})
  (Operation runtime-ctx
    "What a session's container is brought up from in this clutch: its clutch, project, worktree,
     state and config directories, release image, user and volumes."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :map]})
  (Operation app-url
    "Where a person's browser reaches a session's app in the runtime: <s>.<p>.localhost on the
     dashboard's published port."
    {:signature [:=> [:catn [:project :string] [:session :string]] :string]})
  (Operation service!
    "Act on a project's declared service in the runtime: advance its container to the image its
     declaration names, renew its data by its refresh steps, or bring every one up."
    {:signature [:=> [:catn [:verb :keyword] [:svc [:maybe :string]] [:opts :map]] :any]})
  (Operation down! "Stop a session. Worktree and state are PRESERVED."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation restart! "Stop then start, worktree untouched."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation reset!
    "Recovery for a session in a bad state: stop its container, release its copies of its
     project's services, and bring it up with fresh ones. Refused, before it stops anything,
     where the core did not commit the session's down (`:down-not-committed`)."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation destroy! "Bring a session down and remove its container, worktree and state — REFUSING, before it stops anything, a worktree that is not the session's own (`:not-owned`), and once its container is stopped one whose uncommitted work would go with it (`:uncommitted-work`), unless forced. Refused too, before anything is stopped, where the core did not commit the session's down (`:down-not-committed`); a worktree that stays keeps the rest of the session with it (`:worktree-left`). The one that does not preserve."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation removal-begun?
    "Whether a destroy of a named session stopped after it began to remove its worktree, so files
     may be missing there that nobody deleted. A new up of it ends this."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :boolean]})
  (Operation runtime-of
    "The runtime a named session is up on, with the key it was started under, or nil when it is
     down. The key is nil for a runtime started before runtimes recorded one."
    {:signature [:=> [:catn [:name :string] [:opts :map]]
                 [:maybe [:map [:instance-id :string] [:key [:maybe :string]]]]]})
  (Operation status "What state a named session is in."
    {:signature [:=> [:catn [:name :string] [:opts :map]] :any]})
  (Operation resolve-cd-target "The directory entering a session should land in."
    {:signature [:=> [:catn [:name :string] [:opts :map]] [:maybe Path]]})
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
