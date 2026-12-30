(ns canvas.claims.metrology
  "The claims the metrology design (ws-20261130-dc4f70) commits nido to, as the factory design
   (ws-20261205-0d3cbd) restates them: a headless agent runs in an Enclosure of its own; and Metrology measures named units into an append-only tiered store,
   from pure samplers, on a collector loop the daemon runs.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as intake]
            [canvas.coordinator.agent :as agent]
            [canvas.coordinator.daemon.collector :as collector]
            [canvas.metrology.sample :as sample]
            [canvas.metrology.series :as series]
            [canvas.metrology.store :as store]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.launch :as launch]
            [canvas.session.fleet :as fleet]
            [canvas.tasks.nido-metrology-cmd :as cmd]))

;; placement-hidden-in-platform-process, a-scope-is-named-for-its-owner, the-name-gives-back-the-owner
;; and every-placement-resolves are retired by the factory design (ws-20261205-0d3cbd): placement is
;; the Enclosure drivers' [placement-is-platforms], and an owner is recorded in the core store, never
;; read back from a scope's name [owner-from-the-name].

(Claim an-agent-in-a-scope-of-its-own
  "Each headless agent launch! starts is a Job owned by its calling Job, or by the Owner the call names, recorded in the core before its process starts; its Attempt runs in an Enclosure of its own, started through platform-launch with this process as its Launcher, so its use is metered on its own Job's row rather than counted in its caller's, and its caller ending — the core cancelling the calling Job, or the Launcher exiting — ends the Enclosure and everything in it."
  {:evidence "round" :owner agent/launch! :reads [agent/launch!] :kind "guarantee" :source "judged"})

(Claim metrology-measures-named-units
  "Every Point Metrology's samplers read names its unit as one of: a class slice (nido-jobs.slice, nido-sessions.slice); a container of the clutch, by the name the runtime lists it under, which for an Enclosure is the Enclosure's id, and for the core's readings the core's container; for a JVM the :jvm pass reads, the container that pass runs in, since a container sees its own processes alone, or \"host\" outside one; \"host\"; a whole block device, or the device a filesystem's df line names, less its /dev/; a named directory's path; an agent conversation or subagent, agent/<provider>/… (read back only by agent-unit); or agent-pass, the mark of an :agents pass. metrology-sample resolves no unit to a session, run or workstream: a unit's owner is decoded only by Metrology's readers — Machine, from the Enclosure the core records under its name, and the throughput reading, which reads a unit's class and owner kind off its name (enclosure owner-of, process scope-owner)."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metrology-sample sample/Point] :kind "guarantee" :source "judged"})

(Claim samplers-read-fixtures
  "host-points, unit-points, jvm-points and dir-points answer from what they are handed alone — a root directory or a walk of one, a captured tool output — and a time; only sample! runs a tool or chooses the live host's roots. A figure with no source at all (a JVM without hsperfdata) yields no point, never a zero."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metrology-sample sample/host-points sample/unit-points sample/jvm-points sample/dir-points sample/sample!] :kind "guarantee" :source "judged"})

(Claim the-catalog-covers-the-survey
  "metric-catalog names, and the samplers read: host CPU time, load, PSI (cpu, memory, io), MemAvailable, swap, disk I/O and free space, open fds, and whether the io controller is present; per unit memory current and peak, CPU time, pids, PSI and I/O bytes; per JVM — each JVM its own series — heap, GC time, threads and metaspace, and the live-JVM count; and the size of each named nido directory."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metric-catalog sample/host-points sample/unit-points sample/jvm-points sample/dir-points] :kind "guarantee" :source "judged"})

(Claim every-sampler-has-a-fixture-test
  "Every figure metric-catalog names is read in a test by its sampler from a fixture /proc or /sys/fs/cgroup tree or a recorded tool output, with no live host, and the test states the value it expects; unit I/O is tested both from io.stat and from the /proc/<pid>/io fallback."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/host-points sample/unit-points sample/jvm-points sample/dir-points sample/sample!] :kind "guarantee" :source "judged"})

(Claim unit-io-from-io-stat
  "unit-points reads a unit's I/O bytes from its cgroup's io.stat, or, where the unit's cgroup has no io.stat (the runtime's root cgroup does not hand the io controller to the cgroups below it), sums /proc/<pid>/io over those of the unit's live member processes that the /proc it is handed shows and marks every such point :partial true, because the I/O of members that already exited is not in it; a unit none of whose members that /proc shows — in nido's runtime every container but the one that measures — then has no I/O point at all, rather than one that says 0; a unit's I/O comes from one source per pass, never both, and host-points reports io-controller as 1 when io is listed in the runtime's root cgroup.subtree_control and 0 when it is not, read from the root like any other figure."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/unit-points sample/host-points] :kind "guarantee" :source "judged"})

(Claim sampler-tools-are-time-limited
  "Every subprocess sample! starts — the runtime's listing of the clutch's containers and df on a :fast pass, jstat twice per JVM on a :jvm pass, du once per directory on a :dirs pass — runs under a per-call time limit (the listing 10 s, df 5 s, jstat 10 s, du 300 s). A call that has not exited at its limit is killed with every process it started and answers nothing. The listing's silence fails its :fast pass, which then appends nothing, since a pass that knew no container would record every one as vanished. Any other costs its pass only the points that call would have read — the host's free-space points for df, that JVM's for jstat, that directory's for du — and sample! still answers every other point, so the pass appends as any pass does. No pass, the downsample after a :fast one or the store's 15-minute hold deadline waits on a hung tool past those limits. A test runs each of the four through a fixture tool that hangs and asserts the pass ends at the limit: failed for the listing, and for the others with that call's points missing and the others present."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/sample! sample/metrology-sample] :kind "guarantee" :source "judged"})

(Claim counters-at-rest-rates-derived
  "The store keeps a counter as the cumulative value read and a gauge as sampled, and stores no rate."
  {:evidence "round" :owner store/metrology-store :reads [store/append! store/metrology-store] :kind "guarantee" :source "judged"})

(Claim counters-at-rest-rates-derived-catalog
  "Whether a metric is a counter or a gauge lives in metric-catalog."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metric-catalog sample/metrology-sample] :kind "guarantee" :source "judged"})

(Claim counters-at-rest-rates-derived-at-read
  "rates derives per-second rates from stored counters at read, treating a decrease as a reset."
  {:evidence "round" :owner series/rates :reads [series/rates] :kind "guarantee" :source "judged"})

(Claim the-store-only-appends
  "The store appends raw points and, once a bucket closes, one aggregate per series — unit, metric and label — and bucket — min, max, sum, count, last — for each coarser tier (1 minute, 1 hour); it never rewrites what it wrote, and retention removes whole expired segments, each tier keeping its own span (raw 48 hours, 1 minute 14 days, 1 hour 400 days)."
  {:evidence "round" :owner store/metrology-store :reads [store/append! store/downsample! store/metrology-store] :kind "guarantee" :source "judged"})

(Claim a-window-says-its-tier
  "read-window answers one series — a unit, a metric and a label, or none — from the finest tier that holds the window's beginning, and says which tier. What a tier holds is what its segments on disk hold, from the oldest of them on, whatever its retention says; one that begins after the window does answers where no coarser tier holds a bucket of the window from before that. The series is answered as that one tier holds it: what is missing from it there is not filled from another."
  {:evidence "round" :owner store/read-window :reads [store/read-window] :kind "guarantee" :source "judged"})

(Claim a-window-says-its-tier-coarse-stats
  "window-stats over a coarse tier's buckets is computed over the bucket aggregates (p50 and p95 of the bucket means, max of the bucket maxima) and says it is over buckets, never presented as raw; which tier they are is what the caller read them from."
  {:evidence "round" :owner series/window-stats :reads [series/window-stats] :kind "guarantee" :source "judged"})

(Claim spikes-are-median-and-mad
  "spikes flags a point when its distance from the trailing window's median exceeds a threshold: 3 x 1.4826 x the window's median absolute deviation; where that MAD is 0, 3 x 1.2533 x the window's mean absolute deviation from its median; and where both are 0 — every value in the window equal, the median 0 included — a point is flagged exactly when it differs from that common value."
  {:evidence "round" :owner series/spikes :reads [series/spikes] :kind "guarantee" :source "judged"})

(Claim series-math-on-known-inputs
  "window-stats, rates and spikes are each tested against series whose p50, p95, max, per-second rates and spike flags are known in advance, a counter reset, a zero-MAD window and a constant window among them."
  {:evidence "round" :owner series/metrology-series :reads [series/window-stats series/rates series/spikes] :kind "guarantee" :source "judged"})

(Claim units-appear-and-vanish
  "append! derives lifecycle events from :fast passes alone: each unit a :fast pass covers that the newest :fast pass the store still holds before it, across collector restarts, did not cover is recorded as appeared, and each unit that one covered and this one does not as vanished, each event carrying the unit name and this pass's :at; a :fast pass before which the store holds none — the first ever, or the first after a gap longer than raw :fast passes are kept — records every unit it covers as appeared, a :jvm, :dirs or :agents pass records no lifecycle event whatever it covered, and events reads them back."
  {:evidence "round" :owner store/metrology-store :reads [store/append! store/events] :kind "guarantee" :source "judged"})

(Claim units-appear-and-vanish-one-append-per-pass
  "collect! brings every pass to the store as one append! of {:kind :at :covered :points} — the pass kind (:fast, :jvm, :dirs or :agents), its time, what it covered and the points it read — where a :fast pass covers every container of the clutch the runtime listed — its services', its sessions' and its Jobs' — and each class slice, of those whose cgroup its walk of the cgroup tree found, the empty set included — a container listed whose cgroup is not there, as one that exited in between, is not covered — and a listing the runtime does not answer or a walk that does not complete fails the pass, which then appends nothing."
  {:evidence "round" :owner collector/collect! :reads [collector/collect!] :kind "guarantee" :source "judged"})

(Claim the-daemon-collects-outside-the-halt
  "The collector start! starts runs a :fast pass (host and units) every 15 seconds, :jvm every 60 seconds and :dirs every hour, and downsamples after each :fast pass it kept; a pass may fail — sample! answers it failed or throws, it reads on past the time the store holds its minute open, or the previous pass of its kind is still running when it is due — and then nothing of it is appended and no other pass waits on it, and the halt is never a cause of a skip."
  {:evidence "round" :owner collector/daemon-collector :reads [collector/start! collector/collect!] :kind "guarantee" :source "judged"})

(Claim the-daemon-collects-outside-the-halt-own-thread
  "run! starts the collector on a thread of its own, and nothing in tick! or the halt flag stops it or skips a pass."
  {:evidence "round" :owner intake/boot-intake :reads [intake/run! intake/tick!] :kind "guarantee" :source "judged"})

(Claim a-person-reads-the-same-numbers
  "show-cmd (bb nido:metrology:show) prints the units the store holds with their last values, and for a named unit and metric — one label's series, else each label's in turn — its last value and its statistics over a window with the tier it came from, read through metrology-store's read-window and computed by metrology-series' window-stats."
  {:evidence "round" :owner cmd/show-cmd :reads [cmd/show-cmd] :kind "guarantee" :source "judged"})

(Claim a-person-reads-the-same-numbers-same-functions
  "The functions show-cmd reads and computes through, metrology-store's read-window and metrology-series' window-stats, are the same functions any later reader uses."
  {:evidence "round" :owner cmd/nido-metrology-cmd :reads [cmd/show-cmd cmd/nido-metrology-cmd] :kind "guarantee" :source "judged"})

(Claim the-fleet-reads-linux-memory
  "machine-bytes is the runtime's /proc/meminfo MemTotal and in-use-bytes is MemTotal minus MemAvailable, nil where it cannot be read."
  {:evidence "round" :owner fleet/session-fleet :reads [fleet/machine-bytes fleet/in-use-bytes] :kind "guarantee" :source "judged"})

(Claim each-jvm-and-database-is-a-series
  "A series is a unit, a metric and a label: the store appends a Point's label with it and aggregates per series, never folding two labels of one unit and metric together at any tier, and read-window and latest answer one series by its label, so a JVM that exits ends its own series and is never read as a reset of another's."
  {:evidence "round" :owner store/metrology-store :reads [store/append! store/downsample! store/read-window store/latest] :kind "guarantee" :source "judged"})

(Claim each-jvm-and-database-is-a-series-labelled
  "jvm-points answers one point per JVM per figure, labelled with that JVM's pid and never summed over a unit's JVMs, and beside them how many JVMs run, one point with no label. Any point's :label is what metric-catalog says that metric's label names, and a metric whose entry names none carries none."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/Point sample/jvm-points] :kind "guarantee" :source "judged"})

(Claim a-catalog-entry-says-its-source
  "Each metric in metric-catalog states its layer (host, unit, jvm, dir or agent), whether it is a counter or a gauge, its unit of measure, what its label names where its points carry one, and the source its sampler reads it from."
  {:evidence "round" :owner sample/metric-catalog :reads [sample/metric-catalog] :kind "guarantee" :source "judged"})
