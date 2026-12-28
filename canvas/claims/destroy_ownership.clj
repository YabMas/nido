(ns canvas.claims.destroy-ownership
  "The claims the destroy-ownership design commits nido to, declared where they live on: a
   destroy removes only the session's own worktree, and the core records a refused one as such.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.lifecycle :refer [session-lifecycle up! down! restart! reset! destroy!]]
            [canvas.ui.surface :refer [ui-tui]]
            [canvas.core.provision :refer [core-provision outcome-command session-name]]
            [canvas.core.domain :refer [core-domain decide sessions-owed]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.tasks.nido-session :as session-tasks]))

(Claim remove-only-owned-worktree
  "Session-lifecycle removes a worktree directory only when that path, judged without following a final symlink, is the named session's own worktree-path (the project's worktrees dir joined with the session name), lies strictly inside the project's worktrees dir, is not the project directory or an ancestor of it, and holds neither a .jj/repo directory nor a .git directory. Otherwise destroy! (and the poisoned-worktree recreate in up!) throws {:reason :not-owned} before stopping, detaching or removing anything."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle destroy!] :kind "guarantee" :source "judged"})

(Claim owned-destroy-unchanged
  "A destroy! of a session whose worktree is its own worktree-path — a jj workspace, a git worktree or a symlink, its target there or gone, inside the project's worktrees dir, under a slash-namespaced name as under any other — removes it, no other session's container ever running out of it, save where the core did not commit the session's down, which is refused before anything is stopped [uncommitted-down-refuses-what-removes], and where removing it would take uncommitted work with it: that is refused after stopping the session and with nothing removed but guidance files nido itself wrote there [uncommitted-work-survives-destroy]. Of a git worktree it does not refuse it removes what git worktree remove --force does and, only where asked, the branch: one git keeps all the same — someone locked it (git worktree lock), or, told to force, its .git is missing or names nothing — stays on disk with its files, and the rest of the session with it [copies-stay-with-the-worktree]."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

(Claim copies-stay-with-the-worktree
  "destroy! stops the session's container, then removes its worktree, and only once nothing is at the worktree's path — a :lite session's removed link counts as gone — removes the container, releases the session's copies of its project's services from the record of them in its state directory — a release its service does not take now is owed to that service's next bring-up —, and deletes that directory, its links, profile, MCP config and home. Where whether anything is at that path cannot be told, it throws having done none of that. A :lite session's home alone goes just before its link, with nido's hooks in the checkout, which are found by it. Where anything is still at that path it does none of the rest and throws {:reason :worktree-left :path …}, saying what stayed and how to go on; run again once the cause is gone it finishes, a jj workspace only partly removed among them [stopped-destroy-finishes-on-its-record]."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

(Claim uncommitted-down-refuses-what-removes
  "Before a session that owes its Session's down [down-committed-by-the-last-session] is stopped, that down is committed to the core. Where the core answers neither that it is committed nor that it holds no such Session, down! and restart! say so and stop the session all the same, while destroy! and reset! throw {:reason :down-not-committed}, :force? or not, saying why and what to do, with no chat or preview ended, no container stopped and nothing removed. A session that owes none, because another is up on its runtime, is stopped, reset or destroyed whether or not the core answers. A process that binds no job port, or a session no project names, has no down to commit."
  {:evidence "test" :owner session-lifecycle :reads [down! restart! reset! destroy!] :kind "guarantee" :source "judged"})

(Claim down-committed-by-the-last-session
  "Several sessions of one workstream, each a container of its own, can be on one runtime, which is one Session in the core, whose down ends every chat on it. So down!, restart!, reset! and destroy! commit that down only where no other session is up on the runtime: none whose registry entry names it and whose container the runtime says runs — its heartbeat where the runtime does not answer, and its entry alone for a session without services, which has no container — a session still coming up counted as not up. That is asked, and the down committed, under a lock every stop on that runtime holds until its container is stopped and its registry entry gone: of sessions stopped at once only the last commits it, a stop that failed after that leaves its session up and owing it again, and one cut off after its container stopped keeps no other from committing it. A stop that commits no down records its own session down in the core and no other; where the core does not take that, the stop goes on. A restart! or a reset! brings its session back on the runtime it was up on, whether or not its caller names that runtime."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle down! restart! reset! destroy!] :kind "guarantee" :source "judged"})

(Claim a-session-moves-runtimes-only-over-a-down
  "An up! of a session the registry holds on a runtime keeps it on that runtime, whichever one its caller names, and commits no down: so a workstream that takes a session while it runs, as when a person activates it from the chat they have there, neither ends that chat nor leaves the Session it runs on without its down. The runtime a caller names is the one the session comes up on where the registry holds none for it, as after a down."
  {:evidence "test" :owner up! :reads [up!] :kind "guarantee" :source "judged"})

(Claim comes-up-in-the-log-with-its-bring-up
  "A bring-up up! makes ends by asking the core to record, under the name its workstream lists it by, that its session is up, asked while it holds the lock a stop on that runtime holds. A process that binds no job port asks nothing. It waits one bounded time for that lock and the core together, and answers as a session up whether or not either came: nothing about that record fails or holds a bring-up, and one not made is left to the core's look at the heartbeats."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle up!] :kind "guarantee" :source "judged"})

(Claim lite-destroy-leaves-the-checkout-clean
  "A destroy! of a session whose worktree is a symlink takes the launch hooks nido wrote for it out of the checkout it points at, or says that it could not and goes on, and deletes that checkout's AGENTS.override.md when nido wrote it, unless another registered session's worktree is the same checkout; one a person wrote stays."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

(Claim uncommitted-work-survives-destroy
  "A destroy! not told to force never removes work that no commit held as it looked, the session stopped, ignored files aside: what a jj workspace holds, a stale one included, is first put in a commit of its own on top of the one its files were checked out from, which stays in the repository after the workspace is forgotten, described by the session's name, the day and, where the caller names it or the session is up on its runtime, the workstream, and doing so moves no bookmark, rewrites no other commit and touches no other working copy; a git worktree with changed or new files, or one git cannot read, and a jj workspace jj cannot snapshot whole, or that holds, outside what the project ignores, a repository of its own, into which jj does not look, is refused with {:reason :uncommitted-work :path …} once the session is stopped, with everything a stop leaves on disk kept, guidance files nido itself wrote into the worktree aside: its worktree, its container and copies of its project's services, its instance state directory, its links, its profile and its MCP config. What the stop itself removes, the record of the running session, session:up writes again."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

(Claim stopped-destroy-finishes-on-its-record
  "Before destroy! removes anything of a jj workspace whose work it found to be in a commit, guidance files nido itself wrote there aside, it records in the session's state directory that commit and which directory it speaks of, by path and inode. A destroy! that finds the record of that same directory finishes without :force?: files only gone since, while the workspace is still on that commit, are no work; anything written there since is not covered, and is kept in a commit of its own or refused as any uncommitted work is [uncommitted-work-survives-destroy]; and where nothing but the .jj directory is left, jj is not asked what it holds. Without that record nothing jj cannot answer for is removed unforced. up! drops the record before it makes or uses the worktree, and a forced destroy! of a workspace jj could not take whole leaves none."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle destroy! up!] :kind "guarantee" :source "judged"})

(Claim half-removed-worktree-is-told-to-the-asker
  "Where a session's worktree carries the record of a destroy that stopped as it removed it, up!, restart! and reset! answer :warning, wherever the start itself runs and whether or not it is waited for: that files may be missing there, the commit that holds all it held, and the command that puts them back. One that throws an ExceptionInfo says it in the message."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle up! restart! reset!] :kind "guarantee" :source "judged"})

(Claim destroy-goes-ahead-without-the-workstreams-name
  "The session:destroy verb hands the session to destroy! whether or not the workstream that has it can be read: when it can, and the caller named none, the verb names it to destroy!; when the core does not answer, the verb says so and passes the caller's options as they are, so the work a jj workspace leaves [uncommitted-work-survives-destroy] is kept without the name the verb would have given."
  {:evidence "test" :owner session-tasks/destroy :reads [session-tasks/destroy] :kind "guarantee" :source "judged"})

(Claim tui-removes-nothing-itself
  "The TUI's destroy action removes no directory itself: it calls destroy! and, when the session's listed worktree survives it, reports that worktree and leaves it in place."
  {:evidence "test" :owner ui-tui :reads [ui-tui] :kind "guarantee" :source "judged"})

(Claim unit-named-session
  "core-provision names an attempt's session by its unit when the unit has no recorded cwd or the cwd's path ends in the unit's id, and by the cwd's last segment otherwise."
  {:evidence "test" :owner session-name :reads [session-name] :kind "guarantee" :source "judged"})

(Claim unit-named-session-destroyed-under-unit-id
  "So a unit that never carried an adopted :session-cwd, whose cwd only :up outcomes of the provision verb recorded, is destroyed under its unit's id, whose worktree-path that cwd is, a slash-namespaced unit included."
  {:evidence "test" :owner core-provision :reads [session-name core-provision] :kind "guarantee" :source "judged"})

(Claim refusal-is-a-typed-outcome
  "core-provision reads a :not-owned or an :uncommitted-work refusal the provision verb reports from any of its calls, as {:error … :refused <which>}, and records it as outcome :refused for a :destroyed attempt, with the reason the verb gave for keeping the path (:why-kept) beside the whole message, and as an ordinary :failed outcome with its detail for any other attempt."
  {:evidence "test" :owner core-provision :reads [canvas.core.provision/parse-result outcome-command] :kind "guarantee" :source "judged"})

(Claim refusal-is-a-typed-outcome-folded
  "decide accepts outcome :refused only for a :destroyed attempt, and evolve folds it to session :status :refused keeping :cwd, the refusal's message in :detail and, where the outcome carried it, the reason the path was kept in :why-kept — never :destroyed."
  {:evidence "test" :owner core-domain :reads [decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim refusal-reason-names-no-forced-removal
  "The :why-kept of a refusal destroy! throws for work no commit holds says what would be lost and that it can be committed or discarded, and does not name :force, which its message does."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

(Claim refused-is-terminal
  "sessions-owed never offers a want for a unit whose session is :refused."
  {:evidence "test" :owner sessions-owed :reads [sessions-owed] :kind "guarantee" :source "judged"})

(Claim refused-is-terminal-refused-destroy-attempted-once
  "Since sessions-owed never offers a want for a unit whose session is :refused, a destroy whose refusal is committed is never attempted again by the core. A refusal that is not committed — the core stopped, or its writer gave no answer, between the verb's refusal and its commit — leaves the destroy owed, so it is attempted again, and the verb decides that attempt anew on the working copy as it then stands."
  {:evidence "test" :owner core-domain :reads [sessions-owed core-domain] :kind "guarantee" :source "judged"})

(Claim refused-is-shown
  "Every unit whose session is :refused, on any workstream including closed and discarded ones, is listed on the Operations page with its workstream, unit, kept path and, where the refusal carried it, the reason the path was kept, for as long as it reads :refused."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim no-adopted-session
  "decide :open-unit refuses a command carrying :session-cwd."
  {:evidence "test" :owner decide :reads [decide] :kind "guarantee" :source "judged"})

(Claim no-adopted-session-cwd-set-only-by-up
  "A unit's session cwd is set only by a :done :up outcome. Units already folded from an adopted :session-cwd keep it."
  {:evidence "test" :owner core-domain :reads [decide core-domain] :kind "guarantee" :source "judged"})

