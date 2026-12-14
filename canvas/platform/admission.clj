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
   written only by the cost bench. A kind without one is never given a default: an ordinary start
   of it is refused, naming the bench that measures it, and its first cost comes only from that
   bench's first measurement.

   HIDES nothing — a value."
  [:map [:kind :keyword] [:peak-bytes :int]
   [:measured [:map [:at :string] [:host :string] [:samples :int] [:bench :string]]]])

(Kind Lease
  "One admitted start: its kind and cost, whether it is a kind's first measurement, the process
   holding it, the processes it covers, and the lease it is nested in when it was started from
   inside one. It is one of two alternatives: a costed lease, carrying its kind's measured cost,
   or a kind's first measurement, tagged `:first-measurement? true` and carrying no cost field —
   a kind with no cost yet, which reserves nothing because of that tag. What a costed lease still
   owes is derived
   from these and the live resident size of what it covers, never stored; a process covered by a
   lease nested in it is netted off that nested lease alone. Either may carry :cpu, the
   centicores it requested (none: it reserves no CPU), and a nested one :excess, what of that it
   took beyond its parent's unspent CPU when it was admitted.

   HIDES nothing — a value."
  [:or
   [:map [:id :string] [:kind :keyword] [:cost-bytes :int] [:first-measurement? [:= false]]
    [:holder :int] [:covers [:set :int]] [:nested-in [:maybe :string]]
    [:cpu {:optional true} :int] [:excess {:optional true} :int]]
   [:map {:closed true} [:id :string] [:kind :keyword] [:first-measurement? [:= true]]
    [:holder :int] [:covers [:set :int]] [:nested-in [:maybe :string]]
    [:cpu {:optional true} :int] [:excess {:optional true} :int]]])

(Kind Waiter
  "One start waiting to be admitted: its kind, priority, arrival, the process waiting, the lease it
   is nested in when it was started from inside one, and the CPU it requests where it requests
   any. Its place in line is nested before not nested, then priority, then arrival.

   HIDES nothing — a value."
  [:map [:kind :keyword] [:priority :int] [:arrival :int] [:holder :int]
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
   with its CPU, its live leases and its waiters in the order they will be admitted.

   HIDES nothing — a value."
  [:map [:measured? :boolean]
   [:unmeasured {:optional true} [:set [:enum :memory :pressure :load]]]
   [:pressure [:maybe :double]] [:available-bytes [:maybe :int]] [:cpu GateCpu]
   [:leases [:vector Lease]] [:waiters [:vector Waiter]]])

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
   helper: its Attempt is an allocation of its own in an Enclosure of its own, nested in the one
   it was opened from [nested-work-runs-on-its-allocation]. Admission happens only where a process
   begins outside any allocation, before its first lock. It never stops, signals or throttles a
   running process.

   HIDES how a waiting start and an allocation describe themselves across processes (a
   description per start, meaningful only while its cgroup or wrapper lives, parsed at one
   boundary here into a trusted description — kind, class, request bytes, arrival, cgroup or
   wrapper pid, waiting or admitted — where one that does not parse orders no waiter and adds no
   request beyond the memory its cgroup already uses, and the status names it; a cgroup whose
   population cannot be read counts as held), how liveness and
   current memory are read off cgroups or processes, the admission arithmetic, the pressure
   readings and thresholds, the class order, and how a process learns it is inside an
   allocation."
  {:child [JobCost Lease Waiter GateCpu GateStatus]}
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
    "Wait until a start of `kind` is admitted, then return its lease; a kind with no measured
     cost is refused at once, unless the start is the cost bench's first measurement of it."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:priority {:optional true} :int] [:cpu {:optional true} :int]]]]
                 [:or Lease [:map [:refused [:enum :unmeasured-kind]] [:kind :keyword]]]]})
  (Operation try-admit!
    "A start of `kind` admitted now or not at all: its lease when the gate admits it at once, else
     that it is starved and why, nothing of it left behind — what the core's dispatcher asks for a
     Job's machine-scope memory and CPU Requests, as one start, so it keeps the Job Starved rather than waiting
     [whole-request-admission]."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:priority {:optional true} :int] [:cpu {:optional true} :int]]]]
                 [:or Lease [:map [:starved :string]]
                  [:map [:refused [:enum :unmeasured-kind]] [:kind :keyword]]]]})
  (Operation with-first-measurement
    "Call `f` with every start of `kind` it makes in this thread taken as the cost bench's
     sample of that kind: admitted as any start while the kind has a measured cost, and as its
     first measurement while it has none."
    {:signature [:=> [:catn [:kind :keyword] [:f fn?]] :any]})
  (Operation refusal-message
    "What a refused start of an unmeasured kind tells a person: the bench verb that measures it."
    {:signature [:=> [:catn [:kind :keyword]] :string]})
  (Operation cover!
    "Name the processes a lease covers, whose resident memory is netted off its outstanding amount
     unless a lease nested in it covers them too."
    {:signature [:=> [:catn [:lease Lease] [:pids [:set :int]]] Lease]})
  (Operation release!
    "End a lease. A lease also ends when its holder's process does."
    {:signature [:=> [:catn [:lease Lease]] :nil]})
  (Operation wrap-command
    "The argv that runs `argv` once a start of `kind` is admitted, holding its lease for the
     command's life — what a caller prefixes a launch with so the wait happens inside the
     launched process. A start built inside a lease is nested in it, unless `:nest? false`: an
     argv run somewhere else, as a command typed into a person's terminal is, is inside none of
     the building process's leases. With `:first-measurement? true` the start is the cost bench's
     sample of `kind`, as `with-first-measurement` says. With `:end-grace-ms` — from 0 to
     `wrapper-end-grace-ms`, never longer, so `wrapper-stop-ms` still covers it — the wrapper gives
     the command that long, once asked to stop, before it kills what lives on of it, instead of
     `wrapper-end-grace-ms`. A refused kind exits non-zero without running `argv`."
    {:signature [:function
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]] [:vector :string]]
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]
                       [:opts [:map [:nest? {:optional true} :boolean]
                               [:first-measurement? {:optional true} :boolean]
                               [:end-grace-ms {:optional true} [:int {:min 0 :max 5000}]]]]]
                  [:vector :string]]]})
  (Operation with-admission-scope
    "Run a verb that takes locks and may start something under them so that no start in it waits
     for memory holding those locks: run first holding no lease, a start that needs one unwinds
     the verb, the scope waits for a lease of `kind` holding nothing, and runs the verb again
     under it. Transparent inside a scope already open; a verb that starts nothing takes no lease."
    {:signature [:=> [:catn [:kind :keyword] [:opts :map] [:f fn?]] :any]})
  (Operation admitted-start
    "Run a start of `kind` admitted: covered by the lease of the scope it is made in, else under a
     lease of its own waited for here — and inside a scope holding no lease, not waited for at all."
    {:signature [:=> [:catn [:kind :keyword] [:opts :map] [:f fn?]] :any]})
  (Operation needs-lease?
    "Whether an exception is a scope's signal that a start inside it needs a lease — which a catch
     between the scope and the start must rethrow."
    {:signature [:=> [:catn [:e :any]] :boolean]})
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
  (Operation status
    "The gate now: measured, or naming the readings it could not take, with its CPU's capacity,
     load and reservations."
    {:signature [:=> [:catn] GateStatus]}))
