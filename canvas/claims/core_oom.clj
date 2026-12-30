(ns canvas.claims.core-oom
  "The claims the core-oom-protection design (ws-20261127-d6c06a, design seq 68) commits nido to:
   a kernel out-of-memory kill lands on the job that caused it, never on nido's core or a
   session's services. Three placements, ranked — the core (rank 100), a :session Enclosure (200,
   uncapped), a :job Enclosure (900, capped). Restated by the factory design (ws-20261205-0d3cbd) over the
   Enclosure and its drivers, and by nido in the runtime over its one driver, the container driver:
   kernel-enforced by the runtime's kernel on both machines.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.provision :as provision]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.platform.enclosure :as enclosure]))

(Claim a-run-is-memory-capped-and-ranked-first
  "The Enclosure of each Attempt the core executes is a container of its own, started with --memory at the Job's own cap, 12G where its kind declares none, and --memory-swap equal to it (no swap), --pids-limit and --oom-score-adj 900 under the cgroup parent nido-jobs.slice, so every process of the Attempt that does not set its own rank has 900, and the runtime's kernel enforces its cap on the Mac as on the devbox."
  {:evidence "test" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container enclosure/run-argv] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone
  "Where a Job's processes allocate past its container's --memory, what the kernel's memory-cgroup OOM kills is a process inside that container, while the core and every container outside it, sessions' included, keep running; where the Job ends of it, the container's end reads killed for memory through exit-status, so its launcher sees an ordinary death."
  {:evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone-attempt-outcome
  "An Attempt of the core's that dies, its Enclosure ended by the kernel's OOM included, ends with the outcome its output already carries, failed when it carries none."
  {:evidence "test" :owner turn/core-turn :reads [turn/parse-outcome turn/changed!] :kind "guarantee" :source "judged"})

(Claim a-capped-job-dies-alone-check-undecidable
  "A fukan check whose Job the kernel's OOM ended reads as :undecidable."
  {:evidence "test" :owner check/check :reads [check/check] :kind "guarantee" :source "judged"})

(Claim fukan-runs-as-a-capped-job
  "In nido's runtime design-check runs every fukan verb as a Job in a :job Enclosure of its own — a container under nido-jobs.slice capped at 8G with no swap and oom_score_adj 900 — wherever it is called from — a Job, a session briefing in the core, a person's shell. From a checkout on a host outside the runtime it runs as processes of that host, under no cap of nido's. A verb that needs more than the cap is ended alone [a-capped-job-dies-alone], and a check so ended is undecidable, never satisfied [a-capped-job-dies-alone-check-undecidable]: bb nido:design:check exits 2, saying nobody could tell, and bb nido:land:check refuses the landing."
  {:evidence "test" :owner check/design-check :reads [check/check check/fukan-argv] :kind "guarantee" :source "judged"})

(Claim placement-is-platforms
  "How a command is placed in an Enclosure with its caps and rank, and which cgroup parent a Job's Enclosure sits in, are decided by the Enclosure port and its driver alone; a container nido starts that is no Enclosure of its own, a session's or a chat's among them, is given its by the one place that starts it: its callers — core-turn, design-check and every other Job's opener — name the Enclosure they want and start through platform-launch."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/platform-enclosure enclosure/make enclosure/wrap enclosure/Capabilities] :kind "guarantee" :source "judged"})

(Claim ranks-order-the-host-oom
  "A :job Enclosure's container runs at oom_score_adj 900 and a session's container at 200, the rank following the class, so a process in a Job's container, and every descendant that does not set its own, ranks above every process of a session, and of nido's own long-lived containers, that has not raised its own."
  {:evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container enclosure/run-argv] :kind "guarantee" :source "judged"})

(Claim a-capped-jvm-sizes-to-its-cap
  "A Job with a memory cap runs with JAVA_OPTS carrying a -XX:MaxRAMPercentage before whatever its own environment gave there, less the 30 or 75 that stood first in it as the share of its opener's cap, which a JVM the clojure CLI starts in it sizes its heap by: 30 where the cap equals the :job class's default, which every process a Job starts shares, so two JVMs with no -Xmx of their own fit in it together, and 75 under any other memory cap, which its caller sizes for the one command it starts; an explicit -Xmx wins; a bare java, which reads no JAVA_OPTS, keeps that quarter."
  {:evidence "test" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container enclosure/run-argv] :kind "guarantee" :source "judged"})

(Claim jobs-bounded-by-their-own-caps
  "Nothing in the kernel caps the memory of all Jobs together: each capped Job is held to its own cap by its container, what they reserve together is bounded before they start, by admission [admit-on-observed-headroom], and when the machine runs out all the same the kernel ends a Job's process before a session's or one of nido's own, by its rank [ranks-order-the-host-oom], unless one process of those alone holds more than some seven tenths of the machine's memory, which outweighs it. nido-jobs.slice, the parent of every Job's container, is where Metrology reads them together, and nido sets no limit on it."
  {:evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container enclosure/run-argv] :kind "guarantee" :source "judged"})

(Claim jobs-weigh-as-one-group-of-the-cpu
  "However many Jobs run, where the CPU is contended they get together no more of it than the sessions' containers get together: every Job's container, CI's among them, is placed under nido-jobs.slice and every session's under nido-sessions.slice, sibling cgroups of the same weight, and nido gives no container a CPU weight of its own. Nothing else of nido's holds back a Job that runs: a session alone against one Job shares a contended core evenly with it."
  {:evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container enclosure/run-argv] :kind "guarantee" :source "judged"})
