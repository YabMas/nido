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
    "Every commit made in nido's runtime — by an agent or a person in a session, by a Job, or by nido itself in a process that mounts the clutch's secrets — carries the one name and email the clutch keeps, carried in from the host with its credentials, unless the command that makes it names another itself, as git's --author or a variable set for it does: the name is handed over as jj's and git's own variables, which no configuration of a repository's or a person's outranks, and is not enforced. No call of nido's own on a project's repository names another, and a commit rewritten keeps its author. A carry that finds none says the clutch could push nothing and exits non-zero."
    {:evidence "round" :reads [platform-vcs-guard identity-env] :kind "guarantee" :source "judged"})
  (Claim nothing-is-committed-unsigned
    "In nido's runtime every commit nido makes or rewrites through its bounded call, and every commit an agent or a person makes or rewrites with jj or git's own commands in a container that commits, is signed by the clutch's signer, whoever its author is, unless the command itself asks for none, as git's --no-gpg-sign or a setting given with it does, or is one that signs only when told to, as `git commit-tree` is. No call of nido's own asks for none; what it leaves unsigned is a commit that keeps a git worktree's uncommitted edits while it is rebased, which is on no branch and in no push. Where the signer does not answer, holds no key or was given to the container not at all, a call that signs fails, naming the signer and the way out, and writes no commit. No setting a repository's configuration holds changes the program, the format, the key or whether nido's own calls sign; in a session jj reads its repository's own settings over the ones it is given, so one there can."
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
    "In a process of nido's runtime that holds the clutch's credentials a git or jj call runs only on a repository whose common directory, which holds its refs, is the one in its own work tree or jj workspace, the one in a registered project's checkout, or the very directory nido's call names; any other is refused before git is asked for or changes a ref there, naming both paths, and so is every call while the registered projects cannot be read, where the repository is not its own. Its work tree is the one the call is made in or names: a repository whose own setting names another is refused. This is read once, just before the call: a Job that changes where a worktree's common directory lies between that reading and git's own can still have git read or write the refs of the repository it then names, though no program runs."
    {:evidence "test" :reads [platform-vcs-guard guard holds-secrets?] :kind "guarantee" :source "judged"})
  (Claim beside-the-credentials-no-link-in-a-repository-is-followed
    "In a process of nido's runtime that holds the clutch's credentials no git or jj call runs on a repository with a link among the files the repository keeps for itself: its git directory, what lies in that or its common one, their objects', info and worktrees' directories, any worktree's own, what a rebase under way keeps, anywhere below its refs and, for a call that may move a ref, below its logs, and in jj's directories: its working copy's state, its repository, and each directory in that, down to the directories of its operations, views, commit records and index, but not the files these hold, a hundred thousand of them in a large repository, which jj names by their content. The call is refused by the place alone, and what the link leads to is neither read nor named. A directory among these that cannot be listed refuses the call too, and is never taken for an empty one; one gone by then holds nothing. One link is let be, the `config.toml` jj itself leaves in a repository whose settings it moved: only beside an ordinary `config-id`, with which jj does not read it, and which must be an id as jj writes one. This is one look, just before the call. A link swapped in after it is still followed. What it leads to can then be read, and part of it printed in the call's answer: never the clutch's passwords, which no nido process can open (nido-keep), but any other file nido can read, the rest of the control volume among them. And it can be written, wherever nido may write: a ref's log is added to, an index, packed refs or configuration the call sets is written over, and a ref, an object or a worktree's files are made in a directory so replaced. A fetch writes no FETCH_HEAD, and a call that only reads rewrites no index, whatever is swapped."
    {:evidence "test" :reads [platform-vcs-guard guard holds-secrets?] :kind "guarantee" :source "judged"})
  (Claim what-nido-would-read-otherwise-than-git-or-jj-refuses-the-call
    "In nido's runtime no git or jj call runs on another repository, or with another subcommand, than the one nido looked at, or git itself named when nido asked it. A file that says where a part of the repository lies is followed by nido - jj's repo and git_target before every jj call, a worktree's .git and a common directory's in a process that holds the clutch's credentials, while any other leaves those two to git - only where it holds one plain path in printable ASCII, no space at either end and no line's end but the one git writes, and else refuses the call by its place. Everywhere a global option nido does not know refuses the call too, and so does a jj repository named otherwise than by -R or --repository with the path as the next argument, wherever in the call it stands. A repository such a file names at a path with other characters in it is refused with the rest; one that no such file leads to may lie at any path."
    {:evidence "test" :reads [platform-vcs-guard guard] :kind "guarantee" :source "judged"})
  (Claim beside-the-credentials-no-file-s-content-is-printed
    "In a process of nido's runtime that holds the clutch's credentials a git call that would print what files of a work tree or the index hold is refused, naming the command to run in the session: a comparison is answered in names, or in whether anything differs."
    {:evidence "test" :reads [platform-vcs-guard guard holds-secrets?] :kind "guarantee" :source "judged"})
  (Claim a-pipe-in-a-repository-holds-no-call-for-good
    "In nido's runtime no git or jj call waits for good on a pipe, or anything else that is no ordinary file, put where git, jj or nido reads a file of the repository. What nido itself reads there before the call starts, a file that says where a part of the repository lies or holds an id, is read only as an ordinary file of at most 8 KiB: anything else refuses the call by its place, and one swapped in just after that look is waited for no longer than the call's deadline. Where git or jj waits on one, in the call or in the reading of its configuration before it, the deadline ends it. What git is asked after the call, to bring the call's work into the repository, has ten seconds for each question, past the deadline. Under none is the look through the repository's own directories for links, which takes as long as a Job made them large."
    {:evidence "test" :reads [platform-vcs-guard guard] :kind "guarantee" :source "judged"})
  (Claim what-a-guarded-call-makes-is-the-repository-s
    "What a guarded git or jj call makes, changes or takes away in a repository — refs packed or loose, its shallow boundary, logs, worktrees, a stash, a branch's upstream — is so in that repository once the call has ended, also where the repository had none of it before. Work that could not be brought there fails the call, which says what it is and where it is kept; it is never deleted unsaid. An extension of the repository's that nido does not know, or a value of one, is never kept from git or jj: a call that would be given a configuration of nido's own in place of the repository's is refused by the extension's name, and any other finds the extension where the repository has it."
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
