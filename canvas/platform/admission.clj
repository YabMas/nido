(ns canvas.platform.admission
  "Self-spec: `nido.platform.admission` — the host-wide memory admission gate every process
   starting memory-heavy work takes a lease from.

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
   lease nested in it is netted off that nested lease alone.

   HIDES nothing — a value."
  [:or
   [:map [:id :string] [:kind :keyword] [:cost-bytes :int] [:first-measurement? [:= false]]
    [:holder :int] [:covers [:set :int]] [:nested-in [:maybe :string]]]
   [:map {:closed true} [:id :string] [:kind :keyword] [:first-measurement? [:= true]]
    [:holder :int] [:covers [:set :int]] [:nested-in [:maybe :string]]]])

(Kind Waiter
  "One start waiting to be admitted: its kind, priority, arrival, the process waiting, and the
   lease it is nested in when it was started from inside one. Its place in line is nested before
   not nested, then priority, then arrival.

   HIDES nothing — a value."
  [:map [:kind :keyword] [:priority :int] [:arrival :int] [:holder :int]
   [:nested-in [:maybe :string]]])

(Kind GateStatus
  "The gate now: measured, carrying both readings, or unmeasured, naming exactly the readings it
   could not take — each named reading absent, each reading taken present.

   HIDES nothing — a value."
  [:or
   [:map [:measured? [:= true]] [:pressure :double] [:available-bytes :int]
    [:leases [:vector Lease]] [:waiters [:vector Waiter]]]
   [:map [:measured? [:= false]] [:unmeasured [:= #{:memory}]]
    [:pressure :double] [:available-bytes :nil]
    [:leases [:vector Lease]] [:waiters [:vector Waiter]]]
   [:map [:measured? [:= false]] [:unmeasured [:= #{:pressure}]]
    [:pressure :nil] [:available-bytes :int]
    [:leases [:vector Lease]] [:waiters [:vector Waiter]]]
   [:map [:measured? [:= false]] [:unmeasured [:= #{:memory :pressure}]]
    [:pressure :nil] [:available-bytes :nil]
    [:leases [:vector Lease]] [:waiters [:vector Waiter]]]])

(Module platform-admission
  "Admit memory-heavy starts against one host-wide set of leases: where available memory can be
   read, a start is admitted only when it, less what every live lease still owes, covers its kind's
   cost plus a declared headroom; where pressure can be read, nothing is admitted while it is above
   a declared threshold. A start made from inside a leased process is nested in that lease and
   draws on it first. Waiters are admitted strictly in one order: every nested start before every
   start that is not, then the caller's priority within each, then arrival. A kind with no
   measured cost is admitted only as the cost bench's first measurement of it, only once no lease
   is live and the readings allow, reserving nothing; while it holds, only starts nested in it are
   admitted. A reading that cannot
   be taken waives only its own condition, and the status says the gate is unmeasured; a reading
   that can be taken still refuses. It never stops, signals or throttles a running process.

   HIDES how outstanding reservations are kept across processes (a Lease or Waiter record per
   start, held under an OS lock by its holder so it ends when the holder does) and where those
   records and the cost table are parsed into Lease, Waiter and JobCost values; how a start learns
   the lease it is nested in; the admission arithmetic, the pressure reading and its threshold,
   and the order waiters are admitted in."
  {:child [JobCost Lease Waiter GateStatus]}
  (Operation darwin-reading
    "The memory reading macOS gives, from the output of one sysctl of hw.memsize,
     kern.memorystatus_level and kern.memorystatus_vm_pressure_level: available bytes as the
     kernel's own free percentage of physical memory, and its pressure level put on the gate's
     PSI scale — normal 0.0, warn or critical 100.0. Each nil where its line is missing."
    {:signature [:=> [:catn [:text :string]]
                 [:map [:available-bytes [:maybe :int]] [:pressure [:maybe :double]]]]})
  (Operation admit!
    "Wait until a start of `kind` is admitted, then return its lease; a kind with no measured
     cost is refused at once, unless the start is the cost bench's first measurement of it."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:priority {:optional true} :int]]]]
                 [:or Lease [:map [:refused [:enum :unmeasured-kind]] [:kind :keyword]]]]})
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
     sample of `kind`, as `with-first-measurement` says. A refused kind exits non-zero without
     running `argv`."
    {:signature [:function
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]] [:vector :string]]
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]
                       [:opts [:map [:nest? {:optional true} :boolean]
                               [:first-measurement? {:optional true} :boolean]]]]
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
  (Operation status
    "The gate now: measured, or naming the readings it could not take."
    {:signature [:=> [:catn] GateStatus]}))
