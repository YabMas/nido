(ns canvas.claims.background-boot
  "The claims the background-boot design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.lifecycle :refer [session-lifecycle up!]]
            [canvas.session.provisioning :refer [start-session!]]
            [canvas.session.state :refer [upsert-registry! RegistryEntry entry-phase]]
            [canvas.session.briefing :refer [session-launcher session-briefing write-artifacts!]]
            [canvas.session.failure :refer [session-failure]]
            [canvas.ui.surface :refer [ui-dev dev-state-for]]))

(Claim addressable-before-services
  "up! with :wait false hands a cold runtime to a background boot and returns once the worktree, the session home and a registry entry naming that live boot process exist — the profile snapshot written first where this start made the worktree, a worktree that existed keeping the profile recorded with it — without waiting on any of the session's services. A start with nothing to wait for runs in place instead: a session whose profile provisions no services, and one joining a runtime already up, which it joins before up! returns — restarting that runtime's services under its members' profiles where they ask for more."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})

(Claim blocking-up-is-the-default
  "up! without :wait false returns only after start-session! has returned, exactly as before."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})

(Claim blocking-up-is-the-default-person-facing-callers
  "Only the person-facing starts — the session:up task, the TUI's up and add (work/start! and work/new!) — pass up! :wait false."
  {:evidence "round" :owner session-lifecycle :reads [up! session-lifecycle] :kind "guarantee" :source "judged"})

(Claim the-boot-is-an-ordinary-up
  "The background boot is a detached process running the blocking up! for the same session on the same runtime key, under the same lifecycle locks; it does not depend on the process that spawned it staying alive, and nothing in it is specific to having been spawned: it is started with none of its spawner's lease and an Enclosure tag of its own, so admission reads it as inside none of its spawner's allocations — not by cgroup, marker or descent — and it enters admission for itself."
  {:evidence "round" :owner session-lifecycle :reads [up! session-lifecycle] :kind "guarantee" :source "judged"})

(Claim placeholder-names-a-boot-and-no-port
  "A registry entry written before services are up is a RegistryEntry boot placeholder — the boot process's pid, the runtime key and session name the boot comes up under, and no app, nREPL or Postgres port — which the boot's own final upsert replaces whole; entry-phase reads a placeholder :booting, so no liveness reading treats it as up."
  {:evidence "round" :owner canvas.session.state/session-state :reads [RegistryEntry entry-phase upsert-registry!] :kind "guarantee" :source "judged"})

(Claim starting-is-derived-from-the-placeholder
  "A session whose app port answers reads :running in every process. While it does not answer, a process with an action of its own pending or failed on the session shows that action's state until it clears, and any other reads the session :starting while its registry entry names a live boot pid, and down once the boot has ended."
  {:evidence "round" :owner ui-dev :reads [dev-state-for ui-dev] :kind "guarantee" :source "judged"})

(Claim briefing-never-claims-unstarted-services
  "The briefing says services are running only when a port for them is known; a session whose profile provisions services and has no known port is briefed that they are starting and how to check, and a profile with none is briefed as lite."
  {:evidence "round" :owner session-launcher :reads [session-launcher session-briefing write-artifacts!] :kind "guarantee" :source "judged"})

(Claim a-failed-boot-is-kept-and-cleared
  "A background boot whose start throws keeps the failure as any start does and removes its placeholder; what it started is stopped, unless the runtime's record was already written, when the runtime is up and stays up, recorded."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})


(Claim one-boot-per-session
  "A :wait false up! on a session whose placeholder names a live boot process, or whose runtime is already up — which it joins in place, as a blocking up! would — spawns no boot."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})
