(ns canvas.platform.host
  "Self-spec: `nido.platform.host` — one reading of the machine nido runs on."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind HostReading
  "The machine at one instant — the runtime's Linux, read from inside one of its containers: its
   cores, load, memory and memory pressure, the volume a path lives on, and the reading user's own
   processes. Bytes are bytes and CPU time is seconds, whatever unit the kernel reported. Load,
   memory and processes come from /proc and pressure from PSI, each nil where its file is absent;
   cores and disk come from the JVM, and disk is nil only when the volume cannot be read.
   :cpu-seconds is present only on the pids the read was asked to time."
  [:map [:at-ms :int] [:cores :int]
   [:load [:maybe [:map [:one :double] [:five :double] [:fifteen :double]]]]
   [:memory [:maybe [:map [:total-bytes :int] [:available-bytes :int]
                     [:swap-total-bytes :int] [:swap-free-bytes :int]]]]
   [:pressure [:maybe :double]]
   [:disk [:maybe [:map [:path :string] [:total-bytes :int] [:free-bytes :int]]]]
   [:processes [:maybe [:vector [:map [:pid :int] [:ppid :int] [:argv [:vector :string]]
                                 [:rss-bytes [:maybe :int]]
                                 [:cpu-seconds {:optional true} :double]]]]]])

(Module platform-host
  "Read the host from the kernel's own files and the JVM, without starting a process.

   HIDES where each figure comes from — /proc's loadavg, meminfo, pressure and per-pid status,
   cmdline and stat, the runtime's cgroup tree where it is mounted (`runtime-cgroup-root`), Runtime
   and the filesystem — how each is parsed into bytes and seconds, and that a figure the host will
   not give is nil rather than an error."
  {:child [HostReading]}
  (Operation cgroup-root
    "The runtime's cgroup v2 tree as this process sees it: its read-only mount where the runtime
     gave it one, else /sys/fs/cgroup."
    {:signature [:=> [:catn] :string]})
  (Operation size-bytes
    "The bytes a memory size a project's declaration writes says, or nil for anything else. Pure."
    {:signature [:=> [:catn [:s :any]] [:maybe :int]]})
  (Operation read-host
    "The host now: load, memory and its pressure, the volume `:path` lives on, every process the
     reading user owns, and CPU seconds for the `:cpu-pids` asked — read under `:proc-root` and
     `:cgroup-root` where given. Never throws."
    {:signature [:=> [:catn [:opts [:map [:path :string] [:cpu-pids {:optional true} [:set :int]]
                                   [:proc-root {:optional true} :string]
                                   [:cgroup-root {:optional true} :string]]]] HostReading]}))
