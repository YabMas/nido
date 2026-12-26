(ns canvas.claims.background-boot
  "The claims the background-boot design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.lifecycle :refer [session-lifecycle up!]]
            [canvas.session.state :refer [upsert-registry! RegistryEntry entry-phase]]
            [canvas.session.briefing :refer [session-launcher session-briefing write-artifacts!]]
            [canvas.session.failure :refer [session-failure]]
            [canvas.ui.surface :refer [ui-dev dev-state-for]]))

(Claim addressable-before-services
  "up! with :wait false returns once the worktree, the profile snapshot, the session home and a registry entry naming a live boot process exist, without waiting on the session's container or any service of it."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})

(Claim blocking-up-is-the-default
  "up! without :wait false returns only after the session's container is up and its services answer healthy, or throws."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})

(Claim blocking-up-is-the-default-person-facing-callers
  "Only the person-facing starts — the session:up task, the TUI's up and add (both work/start!) — pass up! :wait false."
  {:evidence "round" :owner session-lifecycle :reads [up! session-lifecycle] :kind "guarantee" :source "judged"})

(Claim the-boot-is-an-ordinary-up
  "The background boot is a detached process in the spawner's own container running the blocking up! for the same session on the same runtime key, under the same lifecycle lock; no connection is held to it, so it does not depend on the process that spawned it staying alive, and nothing in it is specific to having been spawned."
  {:evidence "round" :owner session-lifecycle :reads [up! session-lifecycle] :kind "guarantee" :source "judged"})

(Claim placeholder-names-a-boot-and-no-port
  "A registry entry written before services are up is a RegistryEntry boot placeholder — the boot process's pid, the runtime key and session name the boot comes up under, and no app, nREPL or Postgres port — which the boot's own final upsert replaces whole; entry-phase reads a placeholder :booting, so no liveness reading treats it as up."
  {:evidence "round" :owner canvas.session.state/session-state :reads [RegistryEntry entry-phase upsert-registry!] :kind "guarantee" :source "judged"})

(Claim starting-is-derived-from-the-placeholder
  "A session whose container is alive by its heartbeat, read through its registry entry — or, where the entry names no container, whose app port answers — reads :running in every process. While neither is so, a process with an action of its own pending or failed on the session shows that action's state until it clears, and any other reads the session :starting while its registry entry names a live boot, and down once the boot has ended; an entry naming a stopped container reads down."
  {:evidence "round" :owner ui-dev :reads [dev-state-for ui-dev] :kind "guarantee" :source "judged"})

(Claim briefing-never-claims-unstarted-services
  "The briefing says services are running only when a port for them is known; a session whose profile provisions services and has no known port is briefed that they are starting and how to check, and a profile with none is briefed as lite."
  {:evidence "round" :owner session-launcher :reads [session-launcher session-briefing write-artifacts!] :kind "guarantee" :source "judged"})

(Claim a-failed-boot-is-kept-and-cleared
  "A background boot whose start throws keeps the failure as any start does and removes its placeholder, putting back the entry of a stopped container it replaced while that container is not known to be gone; the container it made or started is stopped and kept with its log, one that ran before is left running, and a start that throws once the session's own entry was written leaves the session up, recorded."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})


(Claim one-boot-per-session
  "A :wait false up! on a session whose placeholder names a live boot process, or whose container is running by its heartbeat (session-live?) — which it briefs again in place, as a blocking up! would — spawns no boot; one whose entry names a stopped container is brought up as a down one is, behind a placeholder and through host admission."
  {:evidence "round" :owner up! :reads [up!] :kind "guarantee" :source "judged"})
