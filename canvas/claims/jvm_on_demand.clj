(ns canvas.claims.jvm-on-demand
  "The claims the on-demand dev JVM design commits nido to: a project may declare its REPL JVM
   `:on-demand`, and a front holding the session's ports starts it on a first byte and stops it
   when idle.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.service :refer [session-service]]
            [canvas.session.provisioning :refer [session-engine]]
            [canvas.session.state :refer [session-state]]
            [canvas.session.briefing :refer [session-launcher]]
            [canvas.session.fleet :refer [session-fleet]]
            [canvas.session.lifecycle :refer [session-lifecycle]]))

(Claim jvm-absent-until-first-byte
  "When a project's :process service declares :on-demand, a cold runtime start starts every other declared service and the front, and no JVM; the JVM is started only when a client sends at least one byte to the front's nREPL or app port, and a connection opened and closed with nothing sent starts nothing."
  {:evidence "round" :owner session-engine :reads [canvas.session.provisioning/start-session! session-engine] :kind "guarantee" :source "judged"})

(Claim front-ports-are-the-sessions
  "For an on-demand runtime, the registry entries name the front's nREPL and app ports, allocated before the runtime starts and stable for its life whether or not the JVM runs, so session-live? reads the session as up while the front answers."
  {:evidence "round" :owner session-state :reads [canvas.session.state/RegistryEntry canvas.session.state/session-live?] :kind "guarantee" :source "judged"})

(Claim front-ports-are-the-sessions-briefing
  "For an on-demand runtime, what an agent is told of its session — the briefing and the live-services prompt — names the front's nREPL and app ports, and never the JVM's own nREPL port or the app's bound port. Those inner ports are the runtime's own, kept in its context for its services' configuration."
  {:evidence "round" :owner session-launcher :reads [canvas.session.briefing/session-briefing canvas.session.briefing/live-services-prompt] :kind "guarantee" :source "judged"})

(Claim first-call-waits-and-runs
  "Bytes a client sends while the JVM is absent or starting are held and relayed in order once the inner port answers, after the app start form for the app port, and the replies are relayed back unchanged. So the client speaks the protocol it would speak to the JVM directly, and needs no step of its own whenever the JVM is ready within the client read timeout. A client that gives up first sees its call fail, the start goes on, and its retry is relayed like any call."
  {:evidence "round" :owner session-service :reads [session-service] :kind "guarantee" :source "judged"})

(Claim one-start-per-runtime
  "However many clients trigger it at once, an on-demand runtime's JVM is started once. Starting and stopping it run under the runtime's lifecycle lock, so no up, down, sync or join of that runtime interleaves with them — save one stop: a front that exits and cannot take the lock within its wait stops its JVM without it, since no JVM may outlive the front that started it."
  {:evidence "round" :owner session-engine :reads [session-engine] :kind "guarantee" :source "judged"})

(Claim idle-stop-preserves-session
  "The front stops the JVM (the app's stop form, then the process) once no byte has passed through its nREPL port for the declared idle period AND no connection through either front port is open, and stops nothing else: the runtime, its registry entries and front, its database claim, test database, config file, worktree and session home all stay, and the next byte starts the JVM again."
  {:evidence "round" :owner session-engine :reads [session-engine] :kind "guarantee" :source "judged"})

(Claim idle-period-declared
  "The idle period is declared with :on-demand on the project's :process service in session.edn (brian declares 30 minutes). A :process service with no :on-demand starts its JVM in the runtime start, as before."
  {:evidence "round" :owner session-engine :reads [session-engine] :kind "guarantee" :source "judged"})

(Claim every-start-timed
  "Every on-demand JVM start that ends, ready or failed, is recorded once: one record of project, session, instance, triggering port, the instant the first byte arrived, the instant it ended, and an outcome: ready (the JVM, and for the app port the app, answered), failed (with the cause), or ready after its first client gave up. Its duration is not stored: it is read from the two instants whenever it is asked, so the two can never disagree. The records go to a per-project log outside the per-instance state, so a destroy keeps them, and a nido verb reads them back per session, each with its duration. A record whose append fails is written in full to the front's own log, kept by the front, and appended again on every tick and as the front stops, until the cold-start log holds it — once, on a line of its own, whatever a failed append left there; so only a start whose front is killed, or still cannot append as it stops, is missing from it."
  {:evidence "round" :owner session-engine :reads [session-engine] :kind "guarantee" :source "judged"})

(Claim lazy-failures-kept
  "An on-demand start that throws is kept under ~/.nido/failures/ like a failed lifecycle start, with an origin naming the on-demand trigger, so it reaches session recovery. The connections it was holding are closed."
  {:evidence "round" :owner session-lifecycle :reads [session-lifecycle] :kind "guarantee" :source "judged"})

(Claim fleet-counts-running-jvm
  "An on-demand runtime's registry entries carry the JVM's pid while it runs and none while it does not."
  {:evidence "round" :owner session-state :reads [canvas.session.state/RegistryEntry canvas.session.state/update-runtime-entries!] :kind "guarantee" :source "judged"})

(Claim fleet-counts-running-jvm-charge
  "The fleet charges an on-demand session's memory only while its registry entries carry a JVM pid, so only while its JVM runs."
  {:evidence "round" :owner session-fleet :reads [canvas.session.fleet/snapshot canvas.session.fleet/totals] :kind "guarantee" :source "judged"})

(Claim front-ends-with-runtime
  "Every stop of an on-demand runtime (down, restart, reset, destroy, or a held unit's session) stops its JVM, if one runs, and its front. A front whose runtime record is gone exits, so no front outlives its runtime."
  {:evidence "round" :owner session-engine :reads [session-engine] :kind "guarantee" :source "judged"})

(Claim briefing-says-first-call-waits
  "For an on-demand runtime, the briefing names the front's nREPL port with the same `clj-nrepl-eval -p <port>` command, and says that the JVM starts on the first call, which waits for it, rather than that it is already warm."
  {:evidence "round" :owner session-launcher :reads [session-launcher] :kind "guarantee" :source "judged"})
