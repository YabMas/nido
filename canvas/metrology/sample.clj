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
  "Read the host, nido's units, their JVMs, Postgres clusters, named directories and the agent
   conversations on the machine as Points.

   HIDES where each figure comes from and how its text is parsed: the providers' conversation
   logs — Claude Code's transcripts and its subagents', Codex's rollouts — how a message's usage
   is told apart from a repeat of it, where a log records the directory its conversation ran in,
   and how long a gap between messages still counts as busy;
   /proc's stat, loadavg,
   meminfo, vmstat, diskstats, pressure, file-nr and per-pid io and comm; cgroup v2's memory, cpu, pids,
   io, pressure, memory.events and cgroup.controllers files; df's columns; jstat's columns; psql's rows; du's
   lines; on a host with no /proc (macOS), sysctl's and vm_stat's figures, launchctl's service
   list and ps's columns — how long each tool call may run before it is killed — and which units
   exist, discovered from the cgroup tree at each pass. Every reader is a
   pure function of the roots and captured outputs it is handed, so a fixture tests it; the live
   read is a separate step.

   Outside, the store appends Points and the collector calls sample!; a reader of agent series
   reads an agent conversation's unit name back with agent-unit; nothing else here is depended on."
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
  (Operation enclosure-points
    "The points of every Enclosure the Enclosure port sampled, each under the Enclosure's id as its
     unit name and partial wherever its driver could not see a figure whole — how a :fast pass
     measures the units nido placed where there is no cgroup tree to walk."
    {:signature [:=> [:catn [:samples [:map-of :string :map]] [:t :int]] [:vector Point]]})
  (Operation darwin-host-points
    "The host's points on a host with no /proc (macOS): load, swap used, total memory and the memory
     handed out without paging, from captured sysctl and vm_stat outputs, and the cores busy as the
     admission gate measured them, when given. A figure an output lacks yields no point."
    {:signature [:=> [:catn [:loadavg-out :string] [:swap-out :string] [:memsize-out :string]
                      [:vmstat-out :string] [:t :int] [:cpu-busy [:? [:maybe :double]]]]
                 [:vector Point]]})
  (Operation launchd-services
    "nido's running launchd services, from a captured launchctl list, as {label pid}."
    {:signature [:=> [:catn [:launchctl-out :string]] [:map-of :string :int]]})
  (Operation service-points
    "Each launchd service's resident memory and CPU percent from a captured ps output, under its
     label — its own process, never its tree, so every point is partial."
    {:signature [:=> [:catn [:services [:map-of :string :int]] [:ps-out :string] [:t :int]] [:vector Point]]})
  (Operation readings-points
    "The points of the readings' engine inside the core, under the core's service, from the text of
     the file the core says in what that engine is doing; none once that was written more than a
     minute before."
    {:signature [:=> [:catn [:unit :string] [:text [:maybe :string]] [:t :int]] [:vector Point]]})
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
  (Operation dir-conversations
    "The tokens each Claude Code conversation run in any of the named directories spent from a
     time on, and before another where one is given, read from their transcripts: by conversation
     id — a subagent's under its parent's — then model and kind, each message once by its id. What
     a Session's chat is metered at when its down is committed, and an operator day at its end. It
     knows directories, never the work they are for."
    {:signature [:=> [:catn [:claude-root :string] [:dirs [:sequential :string]] [:since-ms [:maybe :int]]
                         [:until-ms [:? [:maybe :int]]]]
                 [:map-of :string [:map-of :string [:map-of :keyword :int]]]]})
  (Operation dir-codex-conversations
    "The tokens each interactive Codex conversation run in any of the named directories spent from a
     time on, and before another where one is given, read from its rollouts: by conversation id,
     then model and kind, each response once. A terminal Codex names its conversation only once it
     runs, so a Session's chat records no id for it; a rollout `codex exec` started is a headless
     Job's, counted on that Job's row alone, and never one of these."
    {:signature [:=> [:catn [:codex-root :string] [:dirs [:sequential :string]] [:since-ms [:maybe :int]]
                         [:until-ms [:? [:maybe :int]]]]
                 [:map-of :string [:map-of :string [:map-of :keyword :int]]]]})
  (Operation conversation-tokens
    "What one conversation spent from a time on, by model and kind, read from its transcript — a
     Claude Code conversation's with its subagents', else a Codex conversation's rollouts, `codex
     exec`'s among them — each message once, as the agent series counts it. What an Attempt's end
     is metered at; empty where the host holds no transcript of it, and for an id that is not a
     conversation's. It knows conversations, never the Job that ran one."
    {:signature [:=> [:catn [:claude-root :string] [:codex-root :string] [:id :string] [:since-ms [:maybe :int]]]
                 [:map-of :string [:map-of :keyword :int]]]})
  (Operation dir-points
    "Named directories' sizes, each under the path it was asked about, from [path du-output] pairs:
     only the size is read from each call's output."
    {:signature [:=> [:catn [:answers [:sequential [:tuple :string :string]]] [:t :int]] [:vector Point]]})
  (Operation agent-points
    "The agent conversations' points, read from the provider logs under the roots it is handed:
     per conversation — a subagent's its own, named by its parent, its agent type and its id —
     cumulative input, output, cache-read and cache-write tokens, each labelled with the model
     that spent them, cumulative busy milliseconds and the time of its first message, labelled
     with the directory the conversation's log records it ran in, all as of the pass; and one point under a unit of its own, which names no conversation, marking that
     the pass ran. Each message is counted once, by its id, whichever of the conversation's files
     holds it."
    {:signature [:=> [:catn [:roots [:map [:claude {:optional true} :string] [:codex {:optional true} :string]]]
                      [:since-ms [:maybe :int]] [:t :int]]
                 [:vector Point]]})
  (Operation agent-unit
    "An agent conversation's unit name read back: its provider, its conversation id, and for a
     subagent its parent conversation, agent type and agent id together — or nil for a unit that
     names no conversation."
    {:signature [:=> [:catn [:unit :string]]
                 [:maybe [:or
                          [:map {:closed true} [:provider [:enum :claude :codex]] [:conversation :string]]
                          [:map {:closed true} [:provider [:enum :claude :codex]] [:conversation :string]
                           [:parent :string] [:agent-type :string] [:agent-id :string]]]]]})
  (Operation sample!
    "Read the live host for one kind of pass — :fast (host, units), :jvm, :pg, :dirs or :agents — as a pass:
     its kind, its time, the points it read, and what it covered — for a :fast pass every nido unit
     its complete walk of the cgroup tree found, for another the JVMs, clusters or directories it
     read — or, for a pass it could not read, that pass failed: its kind, time and why. A :pg pass
     logs in to each cluster as the :db-user it is handed for that cluster's home. Every tool call
     runs under a time limit, and one that overruns is killed and costs only its own points."
    {:signature [:=> [:catn [:pass [:enum :fast :jvm :pg :dirs :agents]]
                      [:opts [:map [:db-user-by-home {:optional true} [:map-of :string :string]]
                                  [:tool-limits-ms {:optional true} [:map-of :string :int]]]]]
                 [:or
                  [:map [:kind [:enum :fast :jvm :pg :dirs :agents]] [:at :int] [:covered [:set :string]]
                   [:points [:vector Point]]]
                  [:map [:failed [:enum :fast :jvm :pg :dirs :agents]] [:at :int] [:why :string]]]]
     :delegates [host-points darwin-host-points launchd-services service-points unit-census unit-points
                 enclosure-points readings-points jvm-points pg-points dir-points agent-points]}))
