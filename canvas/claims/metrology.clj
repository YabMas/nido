(ns canvas.claims.metrology
  "The claims the metrology design (ws-20261130-dc4f70) commits nido to, as the factory design
   (ws-20261205-0d3cbd) restates them: a headless agent runs in an Enclosure of its own; and Metrology measures named units into an append-only tiered store,
   from pure samplers, on a collector loop the daemon runs.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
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
  {:about [agent/launch! launch/platform-launch] :evidence "round" :reads [agent/launch! launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim metrology-measures-named-units
  "Every point Metrology reads or stores names its unit by a unit name (a scope or service unit), \"host\", a block device or a named directory, and nothing in nido.metrology resolves a unit to a session, run or workstream; Machine, its reader, reads a unit's owner from the Enclosure the core records under its name."
  {:about [sample/metrology-sample store/metrology-store] :evidence "round" :reads [sample/metrology-sample store/metrology-store] :kind "guarantee" :source "judged"})

(Claim samplers-read-fixtures
  "host-points, unit-points, jvm-points, pg-points and dir-points are pure functions of a root directory or a captured tool output and a time; only sample! reads the live host or runs a tool. A figure with no source at all (a JVM without hsperfdata, a cluster that refuses the login) yields no point, never a zero."
  {:about [sample/metrology-sample sample/host-points sample/unit-points sample/jvm-points sample/pg-points sample/dir-points sample/sample!] :evidence "round" :reads [sample/metrology-sample sample/host-points sample/unit-points sample/jvm-points sample/pg-points sample/dir-points sample/sample!] :kind "guarantee" :source "judged"})

(Claim the-catalog-covers-the-survey
  "metric-catalog names, and the samplers read: host CPU time, load, PSI (cpu, memory, io), MemAvailable, swap, disk I/O and free space, open fds, and whether the io controller is present; per unit memory current and peak, CPU time, pids, PSI and I/O bytes; per JVM — each JVM its own series — heap, GC time, threads and metaspace, and the live-JVM count; per Postgres cluster each database's size, a series per database, and its connections; and the size of each named nido directory."
  {:about [sample/metric-catalog sample/host-points sample/unit-points sample/jvm-points sample/pg-points sample/dir-points] :evidence "round" :reads [sample/metric-catalog sample/host-points sample/unit-points sample/jvm-points sample/pg-points sample/dir-points] :kind "guarantee" :source "judged"})

(Claim every-sampler-has-a-fixture-test
  "Every figure metric-catalog names is read in a test by its sampler from a fixture /proc or /sys/fs/cgroup tree or a recorded tool output, with no live host, and the test states the value it expects; unit I/O is tested both from io.stat and from the /proc/<pid>/io fallback; and the Postgres tests cover a test-pg cluster — pg-points reads its recorded output, and the login sample! uses for a :pg scope is tested for each of the four homes, test-pg's included."
  {:about [sample/host-points sample/unit-points sample/jvm-points sample/pg-points sample/dir-points sample/sample!] :evidence "round" :reads [sample/host-points sample/unit-points sample/jvm-points sample/pg-points sample/dir-points sample/sample!] :kind "guarantee" :source "judged"})

(Claim unit-io-from-io-stat
  "A unit's I/O bytes are read from its cgroup's io.stat. Where the unit's cgroup has no io.stat (the io controller is not delegated to the user manager), they are the sum of /proc/<pid>/io over the unit's live member processes, and every such point carries :partial true, because the I/O of members that already exited is not in it; a unit's I/O comes from one source per pass, never both. host-points reports io-controller as 1 when io is listed in the cgroup.controllers of nido.slice and 0 when it is not, read from the root like any other figure. The systemd driver places every Enclosure's scope with IOAccounting=yes, so where io is delegated, systemd enables it down to each scope. nido's docs give the person's one-time root step: the drop-in /etc/systemd/system/user@.service.d/50-nido-io-delegate.conf holding [Service] Delegate=cpu cpuset io memory pids, then systemctl daemon-reload, then a restart of the user manager — logging out of every session and back in, or, where lingering keeps the manager running, a reboot."
  {:about [sample/unit-points sample/host-points enclosure/enclosure-systemd] :evidence "round" :reads [sample/unit-points sample/host-points enclosure/enclosure-systemd] :kind "guarantee" :source "judged"})

(Claim pg-reads-as-the-owner
  "sample! reads each running cluster nido placed — a :pg scope's postmaster, whose owner names the cluster's home — with one psql over TCP to 127.0.0.1 at the port the cluster's own postmaster.pid records, against the maintenance database postgres, as the cluster's :db-user with no password, which it is handed per cluster home — state, shared, templates and test-pg — in its :db-user-by-home: one login per home, the :db-user of the first project by name that declares a cluster there. sample! reads no session state to find a cluster. Where the projects declaring clusters in one home declare different :db-users, boot-intake's run! warns once at start, naming the home, each :db-user with the projects declaring it, and the login the collector uses there."
  {:about [sample/sample! sample/pg-points intake/run!] :evidence "round" :reads [sample/sample! sample/pg-points intake/run!] :kind "guarantee" :source "judged"})

(Claim sampler-tools-are-time-limited
  "Every subprocess sample! starts — df on a :fast pass, jstat twice per JVM on a :jvm pass, psql once per cluster on a :pg pass, du once per directory on a :dirs pass — runs under a per-call time limit (df 5 s, jstat 10 s, psql 10 s, du 300 s). A call that has not exited at its limit is killed with every process it started and answers nothing: it costs that pass only the points that call would have read — the host's free-space points for df, that JVM's for jstat, that cluster's for psql, that directory's for du — and the pass completes with every other point and appends as any pass does, so the :fast pass, the downsample after it and the store's 15-minute hold deadline never wait on a hung tool. A test runs each of the four through a fixture tool that hangs and asserts the pass ends within the limit, with that call's points missing and the others present."
  {:about [sample/sample! collector/collect!] :evidence "round" :reads [sample/sample! collector/collect!] :kind "guarantee" :source "judged"})

(Claim counters-at-rest-rates-derived
  "A counter is stored as the cumulative value read and a gauge as sampled; which a metric is lives in metric-catalog. No rate is stored: rates derives per-second rates at read, treating a decrease as a reset."
  {:about [sample/metric-catalog series/rates store/metrology-store] :evidence "round" :reads [sample/metric-catalog series/rates store/metrology-store] :kind "guarantee" :source "judged"})

(Claim the-store-only-appends
  "The store appends raw points and, once a bucket closes, one aggregate per series — unit, metric and label — and bucket — min, max, sum, count, last — for each coarser tier (1 minute, 1 hour); it never rewrites what it wrote, and retention removes whole expired segments, each tier keeping its own span (raw 48 hours, 1 minute 14 days, 1 hour 400 days)."
  {:about [store/append! store/downsample! store/metrology-store] :evidence "round" :reads [store/append! store/downsample! store/metrology-store] :kind "guarantee" :source "judged"})

(Claim a-window-says-its-tier
  "read-window answers one series — a unit, a metric and a label, or none — from the finest tier whose retention covers the window and says which; window-stats over a coarse tier's buckets is computed over the bucket aggregates (p50 and p95 of the bucket means, max of the bucket maxima) and is labelled with that tier, never presented as raw."
  {:about [store/read-window series/window-stats] :evidence "round" :reads [store/read-window series/window-stats] :kind "guarantee" :source "judged"})

(Claim spikes-are-median-and-mad
  "spikes flags a point when its distance from the trailing window's median exceeds a threshold: 3 x 1.4826 x the window's median absolute deviation; where that MAD is 0, 3 x 1.2533 x the window's mean absolute deviation from its median; and where both are 0 — every value in the window equal, the median 0 included — a point is flagged exactly when it differs from that common value."
  {:about [series/spikes] :evidence "round" :owner series/spikes :reads [series/spikes] :kind "guarantee" :source "judged"})

(Claim series-math-on-known-inputs
  "window-stats, rates and spikes are each tested against series whose p50, p95, max, per-second rates and spike flags are known in advance, a counter reset, a zero-MAD window and a constant window among them."
  {:about [series/window-stats series/rates series/spikes] :evidence "round" :reads [series/window-stats series/rates series/spikes] :kind "guarantee" :source "judged"})

(Claim units-appear-and-vanish
  "Every pass reaches the store as one append! of {:kind :at :covered :points}: the pass kind (:fast, :jvm, :pg or :dirs), its time, what it covered and the points it read. A :fast pass covers every unit directly under nido-jobs.slice and nido-sessions.slice and each of nido's service units that its walk of the cgroup tree found, the empty set included; a walk that does not complete fails the pass, which then appends nothing. The store derives lifecycle events from :fast passes alone: each unit a :fast pass covers that the newest :fast pass before it, across collector restarts, did not cover is recorded as appeared, each unit that one covered and this one does not as vanished, each event carrying the unit name and this pass's :at; the first :fast pass the store ever holds records every unit it covers as appeared. A :jvm, :pg or :dirs pass, whatever it covered, records no lifecycle event. events reads them back."
  {:about [sample/sample! collector/collect! store/append! store/events] :evidence "round" :reads [sample/sample! collector/collect! store/append! store/events] :kind "guarantee" :source "judged"})

(Claim the-daemon-collects-outside-the-halt
  "boot-intake's run! starts the collector on a thread of its own, and nothing in tick! or the halt flag stops it or skips a pass. It runs a :fast pass (host and units) every 15 seconds, :jvm every 60 seconds, :pg every 5 minutes and :dirs every hour, and downsamples after each :fast pass. A pass may fail — sample! answers it failed, or the previous pass of its kind is still running when it is due — and then nothing of it is appended, and no other pass waits on it; the halt is never a cause of a skip."
  {:about [collector/daemon-collector collector/start! collector/collect! intake/run!] :evidence "round" :reads [collector/daemon-collector collector/start! collector/collect! intake/run!] :kind "guarantee" :source "judged"})

(Claim a-person-reads-the-same-numbers
  "bb nido:metrology:show prints the units the store holds with their last values, and for a named unit and metric — one label's series, else each label's in turn — its last value and window-stats over a window with the tier it came from — computed by the same metrology-series functions any later reader uses."
  {:about [cmd/show-cmd series/window-stats store/read-window] :evidence "round" :reads [cmd/show-cmd series/window-stats store/read-window] :kind "guarantee" :source "judged"})

(Claim metrology-is-a-band
  "canvas/bands.clj declares the band Metrology with prefix nido.metrology. and :may-depend [Platform] alone, Daemon's :may-depend names Metrology, and bb nido:design:check exits 0 on the landed tree."
  {:about [sample/metrology-sample store/metrology-store series/metrology-series collector/daemon-collector] :evidence "round" :reads [sample/metrology-sample store/metrology-store series/metrology-series collector/daemon-collector] :kind "guarantee" :source "judged"})

(Claim the-fleet-reads-linux-memory
  "On a host with /proc/meminfo, machine-bytes is its MemTotal and in-use-bytes is MemTotal minus MemAvailable; sysctl and vm_stat are read only where there is no /proc."
  {:about [fleet/machine-bytes fleet/in-use-bytes] :evidence "round" :reads [fleet/machine-bytes fleet/in-use-bytes] :kind "guarantee" :source "judged"})

(Claim each-jvm-and-database-is-a-series
  "A series is a unit, a metric and a label: a Point carries a :label exactly where its unit holds several of what its metric measures — each JVM's figures (heap used and capacity, metaspace, GC time, threads) labelled with that JVM's pid, each database's size (:pg/db-size-bytes) with that database's name — and carries none otherwise. jvm-points answers one point per JVM per figure, never a sum over a unit's JVMs, and pg-points one :pg/db-size-bytes point per database. The store appends the label with the point, aggregates per series (two labels of one unit and metric are never folded together, at any tier), and read-window and latest answer one series by its label, so a JVM that exits ends its own series and is never read as a reset of another's."
  {:about [sample/Point sample/jvm-points sample/pg-points store/append! store/downsample! store/read-window store/latest] :evidence "round" :reads [sample/Point sample/jvm-points sample/pg-points store/append! store/downsample! store/read-window store/latest] :kind "guarantee" :source "judged"})

(Claim a-catalog-entry-says-its-source
  "Each metric in metric-catalog states its layer (host, unit, jvm, pg or dir), whether it is a counter or a gauge, its unit of measure, what its label names where its points carry one, and the source it is read from — the /proc or cgroup file, jstat column, catalog query, du line or captured df/statvfs line its sampler reads it from."
  {:about [sample/metric-catalog] :evidence "round" :owner sample/metric-catalog :reads [sample/metric-catalog] :kind "guarantee" :source "judged"})
