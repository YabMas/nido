(ns canvas.metrology.sample
  "Self-spec: `nido.metrology.sample` — reading the machine as points, by unit."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Point
  "One measured value: the unit it is of (a scope or service unit name, \"host\", a block device,
   or a named directory), the metric, when, and the value as read. A counter is the cumulative
   count the kernel or tool reported; a gauge is the level at that instant. Which a metric is, and
   its unit of measure, is the metric catalog's, never the point's. A value summed from a source
   that misses part of what it counts (a unit's I/O from its live members' /proc/<pid>/io) carries
   :partial true. Where the unit holds several of what the metric measures, the point carries a
   :label naming which — a JVM's pid, a database's name — so each is a series of its own: a series
   is a unit, a metric and a label."
  [:map [:unit :string] [:metric :keyword] [:t :int] [:v number?] [:partial {:optional true} :boolean]
   [:label {:optional true} :string]])

(Module metrology-sample
  "Read the host, nido's units, their JVMs, Postgres clusters and named directories as Points.

   HIDES where each figure comes from and how its text is parsed: /proc's stat, loadavg,
   meminfo, vmstat, diskstats, pressure, file-nr and per-pid io and comm; cgroup v2's memory, cpu, pids,
   io, pressure, memory.events and cgroup.controllers files; df's columns; jstat's columns; psql's rows; du's
   lines — how long each tool call may run before it is killed — and which units exist,
   discovered from the cgroup tree at each pass. Every reader is a
   pure function of the roots and captured outputs it is handed, so a fixture tests it; the live
   read is a separate step.

   Outside, the store appends Points and the collector calls sample!; nothing else here is
   depended on."
  {:child [Point]}
  (Operation metric-catalog
    "Every metric: its layer, whether it is a counter or a gauge, its unit of measure and its source."
    {:signature [:=> [:catn] :map]})
  (Operation host-points
    "The host's points, read under a /proc root and a cgroup root, with free space from a captured
     df output."
    {:signature [:=> [:catn [:proc-root :string] [:cgroup-root :string] [:df-out :string] [:t :int]]
                 [:vector Point]]})
  (Operation unit-census
    "Every nido unit's cgroup under a cgroup root, as {unit-name dir} — nido.slice's job and session
     slices themselves, each scope under them and nido's own service units — or a throw where the
     walk does not complete."
    {:signature [:=> [:catn [:cgroup-root :string]] [:map-of :string :string]]})
  (Operation unit-points
    "The points of every unit in a census unit-census took, read from each unit's cgroup directory,
     and a /proc root for the members' /proc/<pid>/io, each named by its unit name. It walks no
     tree, so a pass's points are of the units its coverage names."
    {:signature [:=> [:catn [:units [:map-of :string :string]] [:proc-root :string] [:t :int]] [:vector Point]]})
  (Operation jvm-points
    "Every JVM's points from its jstat output, under the unit its pid's cgroup names and labelled
     with its pid — never summed over a unit's JVMs — and the live-JVM count: the processes under a
     /proc root whose comm is java."
    {:signature [:=> [:catn [:proc-root :string]
                      [:jvms [:vector [:map [:unit :string] [:pid :int] [:jstat-out :string]]]] [:t :int]]
                 [:vector Point]]})
  (Operation pg-points
    "One Postgres cluster's points from its catalog query output, under its scope's unit: each
     database's size labelled with its name, its connections and its connection limit."
    {:signature [:=> [:catn [:unit :string] [:psql-out :string] [:t :int]] [:vector Point]]})
  (Operation dir-points
    "Named directories' sizes, each under the path it was asked about, from [path du-output] pairs:
     only the size is read from each call's output."
    {:signature [:=> [:catn [:answers [:sequential [:tuple :string :string]]] [:t :int]] [:vector Point]]})
  (Operation sample!
    "Read the live host for one kind of pass — :fast (host, units), :jvm, :pg or :dirs — as a pass:
     its kind, its time, the points it read, and what it covered — for a :fast pass every nido unit
     its complete walk of the cgroup tree found, for another the JVMs, clusters or directories it
     read — or, for a pass it could not read, that pass failed: its kind, time and why. A :pg pass
     logs in to each cluster as the :db-user it is handed for that cluster's home. Every tool call
     runs under a time limit, and one that overruns is killed and costs only its own points."
    {:signature [:=> [:catn [:pass [:enum :fast :jvm :pg :dirs]]
                      [:opts [:map [:db-user-by-home {:optional true} [:map-of :string :string]]
                                  [:tool-limits-ms {:optional true} [:map-of :string :int]]]]]
                 [:or
                  [:map [:kind [:enum :fast :jvm :pg :dirs]] [:at :int] [:covered [:set :string]]
                   [:points [:vector Point]]]
                  [:map [:failed [:enum :fast :jvm :pg :dirs]] [:at :int] [:why :string]]]]
     :delegates [host-points unit-census unit-points jvm-points pg-points dir-points]}))
