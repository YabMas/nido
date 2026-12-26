(ns canvas.platform.jj
  "Self-spec: `nido.platform.jj` — running jj from nido."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [fukan.common.typing.malli]))

(Kind ShellResult
  "What a shell-out did: its exit code and both streams. Answered rather than thrown, so a
   caller decides whether a non-zero exit is a failure or an answer."
  [:map [:exit :int] [:out :string] [:err :string]])

(Module platform-jj
  "A jj command run in a directory, and a project's spec dirs read back as files at a revision.

   On the floor because jj is a tool, not a subject: the review loop, the landing and design tasks,
   the composition root and the dashboard's explorer all run it, and nothing about running it
   knows which of them asked. Not every jj call in nido comes through here yet — several session,
   lane and daemon namespaces still shell to jj themselves."
  {:child [ShellResult]}
  (Operation jj!
    "Run a jj command in a directory and answer with what happened."
    {:signature [:=> [:catn [:dir Path] [:args [:* :any]]] ShellResult]})
  (Operation repo?
    "Whether a directory is a jj repository — its own directory, or any workspace of it, colocated
     or not."
    {:signature [:=> [:catn [:dir Path]] :boolean]})
  (Operation git-store
    "The git store behind a jj repository or any workspace of it, as jj names it, or nil when jj
     answers none."
    {:signature [:=> [:catn [:dir Path]] [:maybe :string]] :delegates [jj!]})
  (Operation fetch-origin!
    "Fetch origin in a checkout, recording at the repository's git store when it started and, when
     it succeeded, when it did — whether or not it changed anything. The one way nido fetches
     origin. With :async? it records the start, fetches in the background and answers nil; with
     :timeout-ms a fetch that takes longer has failed."
    {:signature [:=> [:catn [:dir Path] [:opts [:? [:map [:ignore-working-copy? {:optional true} :boolean]
                                                         [:async? {:optional true} :boolean]
                                                         [:timeout-ms {:optional true} :int]]]]]
                 [:maybe ShellResult]]
     :delegates [jj! git-store]})
  (Operation origin-fetch
    "When nido last started a fetch of origin in a repository, and when one last succeeded, in
     epoch ms — each nil when none is recorded."
    {:signature [:=> [:catn [:dir Path]] [:map [:started [:maybe :int]] [:succeeded [:maybe :int]]]]
     :delegates [git-store]})
  (Operation base-revset
    "A base named by a bare bookmark, widened to its copy on origin — what a branch counts as
     already on its base, so a local bookmark behind origin cannot make others' merged work read
     as the branch's. Any other base is answered as given."
    {:signature [:=> [:catn [:base :any]] :string]})
  (Operation on-main!
    "A workspace of a checkout's repository, at a path and named as given, made where missing, with
     origin fetched and its working copy moved onto main as origin holds it whenever it sits
     elsewhere — the path, or nil when jj could not make or move it. What a reader of main reads in
     place of a person's checkout. A lock beside it keeps two callers from moving it at once."
    {:signature [:=> [:catn [:dir Path] [:path Path] [:ws-name :string]] [:maybe :string]]
     :delegates [jj! repo? fetch-origin! base-revset]})
  (Operation rebase-onto-main!
    "Rebase the working copy's arc of a checkout onto origin's main, as the checkout last fetched
     it — or onto the revision `onto` names, when given — and answer {:op <id>} — the operation its rebase recorded, found by a mark it carries, nil
     when it recorded none — once the checkout holds the commit it must hold cleanly, with no commit
     of origin's main beyond that destination under it, so a caller
     can revert that rebase later, or {:op-unknown <why>} when it holds it but its operation could
     not be found, so nothing can revert it; otherwise undo that rebase — reverting its own operation, never
     restoring the repository — and answer {:failed <why>}; or {:failed <why> :not-undone true}
     when that undo did not land, so the checkout may still hold the rebase."
    {:signature [:=> [:catn [:dir Path] [:must-hold :string] [:onto [:? :string]]]
                 [:or [:map {:closed true} [:op [:maybe :string]]]
                      [:map {:closed true} [:op-unknown :string]]
                      [:map {:closed true} [:failed :string] [:not-undone {:optional true} :boolean]]]]
     :delegates [jj!]})
  (Operation current-change-id
    "The change id of the working copy."
    {:signature [:=> [:catn [:dir Path]] [:maybe :string]] :delegates [jj!]})
  (Operation materialize-files!
    "Every file under the dirs given, and the files named, as they stood at a
     revision, written into a fresh directory the caller deletes — nil when the revision names
     nothing. Everything else the worktree holds is linked in beside them, except a top-level
     directory holding a named file or under the dirs, which holds only those files; a named file
     the revision does not hold is left out. The design seam is handed that directory, never the
     revision."
    {:signature [:=> [:catn [:worktree :string] [:rev :string] [:dirs [:vector :string]]
                 [:paths [:vector :string]]]
                 [:maybe :string]]
     :delegates [jj!]})
  (Operation materialize-spec-dirs!
    "The spec dirs as they stood at a revision, written into a fresh directory the caller deletes —
     nil when the revision names nothing. Everything else the worktree holds is linked in beside
     them, so fukan runs there on the project's own dependency configuration. The design seam is
     handed that directory, never the revision."
    {:signature [:=> [:catn [:worktree :string] [:rev :string] [:spec-dirs [:vector :string]]]
                 [:maybe :string]]
     :delegates [jj!]})
  (Operation materialize-tree!
    "Every file under the named dirs as it stood at a revision, written into a fresh directory the
     caller deletes, with everything else the worktree holds linked in beside them — nil when the
     revision names nothing. For a reading that needs the code as well as the declaration; read
     without snapshotting the working copy, which may be a person's checkout."
    {:signature [:=> [:catn [:worktree :string] [:rev :string] [:dirs [:vector :string]]]
                 [:maybe :string]]
     :delegates [jj!]}))
