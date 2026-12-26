(ns canvas.platform.vcs-guard
  "Self-spec: `nido.platform.vcs-guard` — jj and git, run by nido in its runtime, under
   configuration that cannot run a program of the repository's choosing (the runtime design, §7)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-vcs-guard
  "A git or jj call rewritten so that no setting of the repository's — on the code volume, which
   every Job and session writes — runs a program for nido: every setting `git help --config`
   documents as running one (hooks and config-defined hooks, fsmonitor, alternates' refs command,
   an external diff, a filter, textconv or merge driver, a credential helper but nido's, an ssh
   command, a remote helper or any transport but https, http and ssh, a signing program but nido's, a pager,
   editor or tool, a trailer's or a submodule's command, automatic gc), jj's git executable or diff
   formatter. Every such setting is overridden from the command line, which outranks every file
   git or jj reads: git's system configuration ignored and the image's own carried back in, the
   fixed settings pinned off, each per-name one the repository's configuration names pinned by
   name, and jj's own given on its command line; the few no override removes are unreachable from
   any call nido makes. The list is checked against `git help --config` by the tests, so a key a
   newer git documents fails them until it is placed. Applied by the bounded call to every git and
   jj call, in the runtime only.

   What such a call commits is signed over ssh through the clutch's signer, whose place it names.

   HIDES which settings run programs, how each is overridden, and how a commit is signed."
  (Claim commits-carry-the-clutchs-name
    "Every commit made in nido's runtime — by an agent or a person in a session, by a Job, or by nido itself in a process that mounts the clutch's secrets — carries the one name and email the clutch keeps, carried in from the host with its credentials; a carry that finds none says the clutch could push nothing and exits non-zero."
    {:evidence "round" :reads [platform-vcs-guard identity-env] :kind "guarantee" :source "judged"})
  (Claim nothing-is-committed-unsigned
    "In nido's runtime every commit nido makes or rewrites through its bounded call, and every commit an agent or a person makes with jj or git's own commands in a container that commits, is signed by the clutch's signer; where the signer does not answer, holds no key or was given to the container not at all, the call fails, naming the signer and the way out, and writes no commit. No setting a repository's configuration holds changes the program, the format, the key or whether nido's own calls sign."
    {:evidence "round" :reads [platform-vcs-guard guard] :kind "guarantee" :source "judged"})
  (Claim an-unread-configuration-runs-nothing
    "In nido's runtime a git or jj call whose repository's or image's configuration could not be read whole — the read did not start, ran out of time, was killed or failed in any way — does not start, and says why: what the repository names is not known to be overridden. Only git's own word that there is no such repository, directory or system file counts as a configuration that names nothing, so a clone or an init runs where there is none yet."
    {:evidence "test" :reads [platform-vcs-guard guard] :kind "guarantee" :source "judged"})
  (Claim a-configuration-changed-meanwhile-runs-nothing
    "In nido's runtime a git call, and every git a jj call runs, on a repository that was there before it, is governed by the one reading made of that repository just before it: whatever is written meanwhile to its configuration, a file that one includes, its worktree's, or what says where the repository lies, runs no program in that call, and neither does a repository made where the reading found none. Of what was read only settings known to be data are used. Held for the repository the call is made on; one nested in it is `a-nested-repository-runs-nothing-beside-the-credentials`."
    {:evidence "test" :reads [platform-vcs-guard guard] :kind "guarantee" :source "judged"})
  (Claim a-nested-repository-runs-nothing-beside-the-credentials
    "In a process of nido's runtime that holds the clutch's credentials no git call starts a program that a repository nested in the one it is made on names, a submodule or one merely added: a call that compares files is told not to look inside, and answers only whether the nested one is on another commit; every other call git could start itself there from is refused before anything is read, by its kind and whether or not there is such a repository, naming the credentials and the command to run in the session. A kind of git call nobody has read is refused the same."
    {:evidence "test" :reads [platform-vcs-guard guard holds-secrets?] :kind "guarantee" :source "judged"})
  (Claim beside-the-credentials-a-repository-is-its-own
    "In a process of nido's runtime that holds the clutch's credentials a git or jj call runs only on a repository whose common directory, which holds its refs, is the one in its own work tree or jj workspace, the one in a registered project's checkout, or the very directory nido's call names; any other is refused before git is asked for or changes a ref there, naming both paths, and so is every call while the registered projects cannot be read, where the repository is not its own. This is read once, just before the call: a Job that changes where a worktree's common directory lies between that reading and git's own can still have git read or write the refs of the repository it then names, though no program runs, and links a Job lays inside a repository are followed."
    {:evidence "test" :reads [platform-vcs-guard guard holds-secrets?] :kind "guarantee" :source "judged"})
  (Claim what-a-guarded-call-makes-is-the-repository-s
    "What a guarded git or jj call makes, changes or takes away in a repository — refs packed or loose, its shallow boundary, logs, worktrees, a stash, a branch's upstream — is so in that repository once the call has ended, also where the repository had none of it before. Work that could not be brought there fails the call, which says what it is and where it is kept; it is never deleted unsaid. A repository with an extension nido does not know is refused by the extension's name."
    {:evidence "test" :reads [platform-vcs-guard guard] :kind "guarantee" :source "judged"})
  (Operation signer-volumes
    "The names of a clutch's two signer volumes: its socket's and its signing key's. Pure."
    {:signature [:=> [:catn [:clutch :string]] [:map [:socket :string] [:key :string]]]})
  (Operation signer-mount
    "The run arguments that mount a clutch's signer socket, read-only, in a container that commits. Pure."
    {:signature [:=> [:catn [:clutch :string]] [:vector :string]]})
  (Operation identity-env
    "The environment jj and git make commits under a `Name <email>` with; empty for anything else. Pure."
    {:signature [:=> [:catn [:who [:maybe :string]]] [:map-of :string :string]]})
  (Operation program-keys
    "The overrides of each per-name program setting among config names — a driver's, a URL's, a
     hook's, a tool's, a remote's, a protocol's — each pinned to its harmless value. Pure."
    {:signature [:=> [:catn [:names [:sequential :string]]] [:vector [:tuple :string :string]]]})
  (Operation config-env
    "The GIT_CONFIG_COUNT/KEY/VALUE environment carrying pairs as command-line configuration. Pure."
    {:signature [:=> [:catn [:pairs [:sequential [:tuple :string :string]]]] [:map-of :string :string]]})
  (Operation guard
    "A git or jj call's argv and the environment to add, rewritten so that no setting of its
     repository's can run a program; that it must not run, and why, where what the repository names
     could not be read; what ends the call's own files once it is over; nil for any other program."
    {:signature [:=> [:catn [:argv [:sequential :string]] [:opts [:? :map]]] [:maybe :map]]})
  (Operation holds-secrets?
    "Whether this process runs in a container of nido's runtime that holds the clutch's credentials."
    {:signature [:=> [:catn] :boolean]})
  (Operation active?
    "Whether calls are guarded in this process: in nido's runtime."
    {:signature [:=> [:catn] :boolean]}))
