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
            [canvas.coordinator.work :refer [coordinator-work]]))

(Claim remove-only-owned-worktree
  "Session-lifecycle removes a worktree directory only when that path, judged without following a final symlink, is the named session's own worktree-path (the project's worktrees dir joined with the session name), lies strictly inside the project's worktrees dir, is not the project directory or an ancestor of it, and holds neither a .jj/repo directory nor a .git directory. Otherwise destroy! (and the poisoned-worktree recreate in up!) throws {:reason :not-owned} before stopping, detaching or removing anything."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle destroy!] :kind "guarantee" :source "judged"})

(Claim owned-destroy-unchanged
  "A destroy! of a session whose worktree is its own worktree-path — a jj workspace, git worktree or symlink inside the project's worktrees dir, under a slash-namespaced name as under any other — removes it exactly as before, unless another session is on a runtime that runs out of that worktree, when it refuses with :runtime-backed after stopping the session and removes nothing."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})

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
  "core-provision reads a :not-owned refusal the provision verb reports from any of its calls, as {:error … :refused :not-owned}, and records it as outcome :refused for a :destroyed attempt and as an ordinary :failed outcome with its detail for any other attempt."
  {:evidence "test" :owner core-provision :reads [canvas.core.provision/parse-result outcome-command] :kind "guarantee" :source "judged"})

(Claim refusal-is-a-typed-outcome-folded
  "decide accepts outcome :refused only for a :destroyed attempt, and evolve folds it to session :status :refused keeping :cwd and the reason in :detail — never :destroyed."
  {:evidence "test" :owner core-domain :reads [decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim refused-is-terminal
  "sessions-owed never offers a want for a unit whose session is :refused."
  {:evidence "test" :owner sessions-owed :reads [sessions-owed] :kind "guarantee" :source "judged"})

(Claim refused-is-terminal-refused-destroy-attempted-once
  "Since sessions-owed never offers a want for a unit whose session is :refused, a refused destroy is attempted once and never again by the core."
  {:evidence "test" :owner core-domain :reads [sessions-owed core-domain] :kind "guarantee" :source "judged"})

(Claim refused-is-shown
  "Every unit whose session is :refused, on any workstream including closed and discarded ones, is listed on the Operations page with its workstream, unit and kept path, for as long as it reads :refused."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim no-adopted-session
  "decide :open-unit refuses a command carrying :session-cwd."
  {:evidence "test" :owner decide :reads [decide] :kind "guarantee" :source "judged"})

(Claim no-adopted-session-cwd-set-only-by-up
  "A unit's session cwd is set only by a :done :up outcome. Units already folded from an adopted :session-cwd keep it."
  {:evidence "test" :owner core-domain :reads [decide core-domain] :kind "guarantee" :source "judged"})

