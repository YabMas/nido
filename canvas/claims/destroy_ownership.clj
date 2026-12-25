(ns canvas.claims.destroy-ownership
  "The claims the destroy-ownership design commits nido to, declared where they live on: a
   destroy removes only the session's own worktree, and the core records a refused one as such.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.lifecycle :refer [session-lifecycle destroy!]]
            [canvas.ui.surface :refer [ui-tui]]
            [canvas.core.provision :refer [core-provision outcome-command session-name]]
            [canvas.core.domain :refer [core-domain decide sessions-owed]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.tasks.nido-session :as session-tasks]))

(Claim remove-only-owned-worktree
  "Session-lifecycle removes a worktree directory only when that path, judged without following a final symlink, is the named session's own worktree-path (the project's worktrees dir joined with the session name), lies strictly inside the project's worktrees dir, is not the project directory or an ancestor of it, and holds neither a .jj/repo directory nor a .git directory. Otherwise destroy! (and the poisoned-worktree recreate in up!) throws {:reason :not-owned} before stopping, detaching or removing anything."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle destroy!] :kind "guarantee" :source "judged"})

(Claim owned-destroy-unchanged
  "A destroy! of a session whose worktree is its own worktree-path — a jj workspace, a git worktree or a symlink, its target there or gone, inside the project's worktrees dir, under a slash-namespaced name as under any other — removes it, save in two cases, each refused after stopping the session and with nothing removed: another session is on a runtime that runs out of that worktree (:runtime-backed), or removing it would take uncommitted work with it [uncommitted-work-survives-destroy]. Of a git worktree it does not refuse it removes what git worktree remove --force does and no more: one git keeps all the same — someone locked it (git worktree lock), or, told to force, its .git is missing or names nothing — stays on disk with its files, which the output says with its path, and so does its own test database, though the rest of the session is gone."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

(Claim uncommitted-work-survives-destroy
  "A destroy! not told to force never removes work no commit holds, ignored files aside: what a jj workspace holds, a stale one included, is first put in a commit of its own on top of the one its files were checked out from, which stays in the repository after the workspace is forgotten, described by the session's name, the day and, where the caller names it or the session is up on its runtime, the workstream, and doing so moves no bookmark, rewrites no other commit and touches no other working copy; a git worktree with changed or new files, or one git cannot read, and a jj workspace jj cannot snapshot whole, is refused with {:reason :uncommitted-work :path …} once the session is stopped, with everything a stop leaves on disk kept: its worktree, its instance state directory with any private PGDATA, its test databases, its links, its profile and its MCP config. What the stop itself removes, the record of the running session and its home, session:up writes again."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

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

