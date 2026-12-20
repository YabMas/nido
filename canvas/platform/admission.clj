(ns canvas.platform.admission
  "Self-spec: `nido.platform.admission` — the host-wide admission gate for the machine's memory
   and cores, which every process starting heavy work takes a lease from.

   In Platform so that every band that starts work (Core's turns, Session's bring-ups, Design's
   fukan readings) may reach it without reaching the core."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind JobCost
  "A job kind's expected peak bytes and the measurement it came from: when, on which host, how
   many samples, and the bench that produced it. One entry of the single checked-in cost table,
   written only by the cost bench. A kind without one requests its allocation's memory cap; no
   start is refused for want of a measurement [request-is-the-kinds-peak].

   HIDES nothing — a value."
  [:map [:kind :keyword] [:peak-bytes :int]
   [:measured [:map [:at :string] [:host :string] [:samples :int] [:bench :string]]]])

(Kind Container
  "Where an admitted start's work lives, which the kernel says is live or not: the process that is
   its wrapper (:pid, with when it started, so a later process given the same pid is not it), the
   cgroup it was placed in (a path under /sys/fs/cgroup), or the Enclosure a dispatcher's Job runs
   in (its id).

   HIDES nothing — a value."
  [:or [:map [:pid :int] [:start {:optional true} [:maybe :int]]]
   [:map [:cgroup :string]]
   [:map [:enclosure :string]]])

(Kind Lease
  "One admitted start: its kind and cost — its kind's measured cost, or, for a kind with none,
   its allocation's memory cap — the process that took it, the container its work lives in where
   one is named [held-is-read-off-the-kernel], and the lease it is nested in when it was started
   from inside one. What a lease still owes is derived from these and what its container uses now,
   never stored. It may carry :cpu, the centicores it requested (none: it reserves no CPU), a
   nested one :excess, what of that it took beyond its parent's unspent CPU when it was admitted,
   and :key, what a dispatcher took it under.

   HIDES nothing — a value."
  [:map [:id :string] [:kind :keyword] [:cost-bytes :int]
   [:holder :int] [:nested-in [:maybe :string]] [:container {:optional true} Container]
   [:cpu {:optional true} :int] [:excess {:optional true} :int] [:key {:optional true} :string]])

(Kind Waiter
  "One start waiting to be admitted: its kind, admission class, arrival, the process waiting, the
   lease it is nested in when it was started from inside one, and the CPU it requests where it
   requests any. Its place in line is nested before not nested, then class (:person, :unit,
   :background), then arrival [order-is-class-then-arrival].

   HIDES nothing — a value."
  [:map [:kind :keyword] [:class [:enum :person :unit :background]] [:arrival :int] [:holder :int]
   [:nested-in [:maybe :string]] [:cpu {:optional true} :int]])

(Kind GateCpu
  "The gate's CPU now, in centicores (100 is one core): the capacity starts are admitted into — the
   host's cores less one — the 1-minute load average, nil where it could not be read, and what the
   live leases reserve.

   HIDES nothing — a value."
  [:map [:capacity :int] [:load [:maybe :int]] [:reserved :int]])

(Kind GateStatus
  "The gate now: measured, carrying every reading, or unmeasured, naming exactly the readings it
   could not take (:memory, :pressure, :load) — each named reading nil, each reading taken present;
   with its CPU, its live leases and its waiters in the order they will be admitted, and the names
   of the description files that do not parse, where there are any [one-description-parse].

   HIDES nothing — a value."
  [:map [:measured? :boolean]
   [:unmeasured {:optional true} [:set [:enum :memory :pressure :load]]]
   [:pressure [:maybe :double]] [:available-bytes [:maybe :int]] [:cpu GateCpu]
   [:leases [:vector Lease]] [:waiters [:vector Waiter]]
   [:unparsed {:optional true} [:vector :string]]])

(Module platform-admission
  "Decides whether a start may take the machine's memory and the CPU it requests now, and nothing
   else: clutch-scope
   capacity, and so whether a Job is dispatched, is the core's dispatcher's, which asks try-admit!
   for a Job's machine-scope memory and CPU Requests as one start [whole-request-admission]. Every separately admitted
   start — a Job's Attempt, or a start a verb asks admission for — runs as an allocation: on a
   host that places (Linux), a cgroup of its own whose first process is the start's wrapper,
   holding capacity exactly while that cgroup holds a process; where nothing places (macOS), while
   its wrapper lives. Admission writes no end of a start and reads none.
   Each waiting start decides for itself under one host-wide file lock: it is admitted while
   memory pressure is at or below its threshold and MemAvailable, less what each admitted live
   allocation's request still exceeds its cgroup's current memory by, covers its kind's request
   plus a declared headroom. A kind's request is its cost-table entry, else its allocation's cap.
   A start's CPU request (centicores, clamped to the capacity — the host's cores less one) is
   decided in the same decision: a start not nested in a live allocation is admitted while the
   larger of what the live allocations reserve and the 1-minute load average, plus its request,
   fits the capacity, or whatever they read while nothing reserves CPU; a nested start draws on
   its parent's unspent CPU first and its excess is judged on the load alone — with the excesses
   admitted in the last minute, which the load cannot show yet — and admitted whatever the load
   while no allocation admitted with an excess is live, so neither kind of start can wait on the
   other forever [cpu-admission]. A start requesting no CPU is never held on it.
   Waiters go strictly by class (person, unit, background), then arrival. A helper process started
   inside an allocation — a bounded call, or any process of its tree that is no Job — is never
   admitted again: it runs in that allocation. A Job opened from inside an allocation is no
   helper: its Attempt is an allocation of its own in an Enclosure of its own, nested in its
   owning Job's lease where a Job opened it [nested-work-runs-on-its-allocation]. Admission happens
   only where a process begins outside any allocation, before its first lock. It never stops,
   signals or throttles running work to make room; where no kernel enforces an allocation's cap,
   it ends that allocation's helpers once they exceed it [never-kills-to-make-room]. Beside the
   gate, a census counts what runs around it — the processes in the jobs slice no allocation
   holds, and those of a named kind nido's long-running services started outside every allocation
   — for the throughput reading alone [bypass-is-closed-unadmitted-reading].

   HIDES how a waiting start and an allocation describe themselves across processes (a
   description per start, meaningful only while its cgroup or wrapper lives, parsed at one
   boundary here into a trusted description — kind, class, request bytes, arrival, cgroup or
   wrapper pid, waiting or admitted — where one that does not parse orders no waiter and adds no
   request beyond the memory its cgroup already uses, and the status names it; a cgroup whose
   population cannot be read counts as held), how liveness and
   current memory are read off cgroups or processes, the admission arithmetic, the pressure
   readings and thresholds, the class order, how a process learns it is inside an
   allocation, and how the census tells a service, a declared launcher's command and a tool call
   apart."
  {:child [JobCost Container Lease Waiter GateCpu GateStatus]}
  (Operation darwin-reading
    "The reading macOS gives, from the output of one sysctl of hw.memsize,
     kern.memorystatus_level, kern.memorystatus_vm_pressure_level and vm.loadavg: available bytes
     as the kernel's own free percentage of physical memory, its pressure level put on the gate's
     PSI scale — normal 0.0, warn or critical 100.0 — and the 1-minute load average. Each nil
     where its line is missing."
    {:signature [:=> [:catn [:text :string]]
                 [:map [:available-bytes [:maybe :int]] [:pressure [:maybe :double]]
                  [:load [:maybe :double]]]]})
  (Operation darwin-cpu-busy
    "The centicores busy on a host of `cores`, from the output of `iostat -c 2 -w 1`: 100 less the
     idle share of its second sample, the one second between them, of every core. Nil where that
     line holds no such columns."
    {:signature [:=> [:catn [:text :string] [:cores :int]] [:maybe :int]]})
  (Operation measured-cpu-busy
    "The CPU busy on this macOS host, in cores, averaged over about a minute: each measurement folded
     into one reading every process on the host shares, kept a few seconds so a burst of starts
     measures once. What the gate reads as busy on macOS, whose load average counts more than
     CPU-runnable work. Nil off macOS or where the measurement fails."
    {:signature [:=> [:catn [:cores :int]] [:maybe :double]]})
  (Operation admit!
    "Wait until a start of `kind` is admitted, then return its lease. Its cost is its kind's
     measured cost, or for a kind with none `:cap-bytes`, the memory cap of the allocation it
     will run in, else the Job Enclosure's cap; no start is refused for want of a measurement
     [request-is-the-kinds-peak]."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                                   [:cap-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]]]]
                 Lease]})
  (Operation try-admit!
    "A start of `kind` admitted now or not at all: its lease when the gate admits it at once, else
     that it is starved and why, nothing of it left behind — what the core's dispatcher asks for a
     Job's machine-scope memory and CPU Requests, as one start, so it keeps the Job Starved rather than waiting
     [whole-request-admission]."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                                   [:cap-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]]]]
                 [:or Lease [:map [:starved :string]]]]})
  (Operation stated-class
    "The admission class the starts this process makes are stated in when they state none, or
     nothing where nothing states one: the class its caller binds around the work, else the one
     the environment names — what a wrapper hands the command it runs — else :person where the
     process has a terminal, a verb a person runs [order-is-class-then-arrival]."
    {:signature [:=> [:catn] [:maybe [:enum :person :unit :background]]]})
  (Operation own-class
    "The admission class of a start that states none: the stated class, else :background
     [order-is-class-then-arrival]."
    {:signature [:=> [:catn] [:enum :person :unit :background]]})
  (Operation contain!
    "Name the container a lease's work lives in — the Enclosure a dispatcher's Job runs in, once a
     process runs in it: the lease then holds exactly while that container has a process, whatever
     becomes of the process that took it, and what the container uses is netted off what it still
     owes [held-is-read-off-the-kernel]."
    {:signature [:=> [:catn [:lease Lease] [:container Container]] Lease]})
  (Operation began!
    "Say that an Attempt's top process was started in the Enclosure a lease awaits: from then on the
     lease holds only while that process or the Enclosure lives, never for its taker's sake, so
     work that ran and ended before the Enclosure was named its container holds nothing
     [held-is-read-off-the-kernel]."
    {:signature [:=> [:catn [:enclosure-id :string] [:process [:map [:pid :int] [:start {:optional true} :int]]]] :nil]})
  (Operation keyed
    "The admitted start a dispatcher took under a key, read off the gate, or nil where none holds:
     how a dispatcher that started again finds its Jobs' leases rather than admitting them again."
    {:signature [:=> [:catn [:key :string]] [:maybe Lease]]})
  (Operation release!
    "Withdraw a lease that names no container: its description is deleted. One naming a container —
     a cgroup, an Enclosure or a wrapper process — is left to the kernel: it holds while its
     container has a process, so admission writes no end of a start the kernel holds
     [held-is-read-off-the-kernel]."
    {:signature [:=> [:catn [:lease Lease]] :nil]})
  (Operation wrap-command
    "The argv that runs `argv` once a start of `kind` is admitted, holding its lease for the
     command's life — what a caller prefixes a launch with so the wait happens inside the
     launched process. A start built inside a lease is nested in it, unless `:nest? false`: an
     argv run somewhere else, as a command typed into a person's terminal is, is inside none of
     the building process's leases. `:class` is the admission class it waits in, else the
     building process's own (`own-class`) [order-is-class-then-arrival]. With `:end-grace-ms` — from 0 to
     `wrapper-end-grace-ms`, never longer, so `wrapper-stop-ms` still covers it — the wrapper gives
     the command that long, once asked to stop, before it kills what lives on of it, instead of
     `wrapper-end-grace-ms`."
    {:signature [:function
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]] [:vector :string]]
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]
                       [:opts [:map [:nest? {:optional true} :boolean]
                               [:class {:optional true} [:enum :person :unit :background]]
                               [:end-grace-ms {:optional true} [:int {:min 0 :max 5000}]]]]]
                  [:vector :string]]]})
  (Operation enter!
    "Enter admission as this process starts, as a start of `kind`, before it takes any lock
     [admission-at-process-entry]: :inside at once where the process already runs inside an
     allocation, never admitted again [nested-work-runs-on-its-allocation]; else the process first
     becomes an allocation of its own — on a host that places, moved into a :job Enclosure of its
     own for `:owner`; elsewhere, the process itself — its description naming that container, and
     waits there until admitted, answering :admitted. Everything it starts from then on is inside
     it, and it holds while its container lives. Otherwise it fails before admitting anything,
     naming why — the process could not become an allocation, its description could not be
     written or the gate's lock taken [one-description-parse]."
    {:signature [:=> [:catn [:kind :keyword]
                      [:opts [:map [:owner [:map [:kind :keyword] [:id :string]]]
                              [:class {:optional true} [:enum :person :unit :background]]
                              [:cap-bytes {:optional true} :int]
                              [:on-wait {:optional true} fn?]]]]
                 [:enum :admitted :inside]]})
  (Operation enter-verb!
    "Enter admission as nido verb `task` starts — what bb.edn's :enter runs for every task it does
     not declare light — as the kind it declares, else :nido-verb, admitted all the same since
     nobody classified it [admission-at-process-entry]; a verb that cannot enter ends before it
     does anything, naming why."
    {:signature [:=> [:catn [:task :string] [:declared :any]] [:enum :admitted :inside]]})
  (Operation allocation
    "The id of the live allocation this process runs inside, or nil: the one it entered as it
     started, else the one its environment names, else the innermost whose container holds it. A
     lease one of its threads holds makes no process inside it."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation wrapper-container!
    "The container a launched command's wrapper, run inside no allocation, admits its start in,
     made before it waits: itself where it was placed in a Job's allocation cgroup no live start
     names yet — that Job's capped Enclosure; where it was started inside a :session Enclosure — a
     Session's chat — where it runs now, neither moved nor re-tagged and uncapped as that Enclosure
     is [session-enclosure]; else a Job allocation of its own, capped at its class's memory cap or
     held to it by a watchdog where the driver adopts no running process, so the helpers inside it
     run under that cap [nested-work-runs-on-its-allocation]. Throws, naming why, where the
     allocation cannot be made."
    {:signature [:=> [:catn [:owner [:map [:kind :keyword] [:id :string]]]] :any]})
  (Operation covered?
    "Whether a start of `kind` made here runs on what is already admitted: the allocation this
     process runs inside, or a lease of `kind` this thread holds."
    {:signature [:=> [:catn [:kind :keyword]] :boolean]})
  (Operation with-lease
    "Run a start of `kind` admitted: at once when it is covered, else under a lease of `kind`
     waited for here, before any lock, and held by this thread while it runs — refused, never
     waited for, under a lock."
    {:signature [:=> [:catn [:kind :keyword] [:opts :map] [:f fn?]] :any]})
  (Operation under-lock
    "Run code that holds a lock so that no start in it waits for memory: one nothing covers is
     refused there, naming why."
    {:signature [:=> [:catn [:f fn?]] :any]})
  (Operation valid-cost?
    "Whether a cost-table entry is one the gate reads as measured — what the cost bench checks
     every entry against before it writes the table."
    {:signature [:=> [:catn [:entry :any]] :boolean]})
  (Operation admissions
    "The append-only log of admissions over a window, oldest first: one entry per admitted start —
     when it was admitted and arrived, its kind, the process holding it and the unit it ran in.
     It outlives the host's boot; an end is never logged, and a line that does not parse is left
     out. Nothing that admits, orders or ends work reads it."
    {:signature [:=> [:catn [:from :int] [:to :int]] [:vector :map]]})
  (Operation census!
    "Count, at a moment, what runs around the gate — every process in the jobs slice no admitted
     start's allocation holds, and every process of a named kind (an agent's CLI, a fukan reading,
     a nido verb not declared light) one of nido's long-running services started outside every
     allocation and outside every Session's Enclosure — and append it to the census beside the
     admission log; nil where the processes could not be read. It admits, orders and ends nothing
     [bypass-is-closed-unadmitted-reading]."
    {:signature [:=> [:catn [:now :int]] [:maybe :map]]})
  (Operation censuses
    "The census lines over a window, oldest first; a line that does not parse is left out."
    {:signature [:=> [:catn [:from :int] [:to :int]] [:vector :map]]})
  (Operation status
    "The gate now: measured, or naming the readings it could not take, with its CPU's capacity,
     load and reservations."
    {:signature [:=> [:catn] GateStatus]}))
