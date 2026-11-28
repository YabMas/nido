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
   many samples, and the bench that produced it. One entry of the single checked-in cost table;
   a kind without one is refused when the table is read, never given a default.

   HIDES nothing — a value."
  [:map [:kind :keyword] [:peak-bytes :int]
   [:measured [:map [:at :string] [:host :string] [:samples :int] [:bench :string]]]])

(Kind Lease
  "One admitted start: its kind and cost, the process holding it, the processes it covers, and
   the lease it is nested in when it was started from inside one. What it still owes is derived
   from these and the live resident size of what it covers, never stored; a process covered by a
   lease nested in it is netted off that nested lease alone.

   HIDES nothing — a value."
  [:map [:id :string] [:kind :keyword] [:cost-bytes :int] [:holder :int]
   [:covers [:set :int]] [:nested-in [:maybe :string]]])

(Kind Waiter
  "One start waiting to be admitted: its kind, priority, arrival, the process waiting, and the
   lease it is nested in when it was started from inside one.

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
   draws on it first. Waiters are admitted in priority order, then arrival. A reading that cannot
   be taken waives only its own condition, and the status says the gate is unmeasured; a reading
   that can be taken still refuses. It never stops, signals or throttles a running process.

   HIDES how outstanding reservations are kept across processes (a Lease or Waiter record per
   start, held under an OS lock by its holder so it ends when the holder does) and where those
   records and the cost table are parsed into Lease, Waiter and JobCost values; how a start learns
   the lease it is nested in; the admission arithmetic, the pressure reading and its threshold,
   and the order waiters are admitted in."
  {:child [JobCost Lease Waiter GateStatus]}
  (Operation admit!
    "Wait until a start of `kind` is admitted, then return its lease; a kind with no measured
     cost is refused at once."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:priority {:optional true} :int]]]]
                 [:or Lease [:map [:refused [:enum :unmeasured-kind]] [:kind :keyword]]]]})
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
     the building process's leases. A refused kind exits non-zero without running `argv`."
    {:signature [:function
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]] [:vector :string]]
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]
                       [:opts [:map [:nest? {:optional true} :boolean]]]]
                  [:vector :string]]]})
  (Operation status
    "The gate now: measured, or naming the readings it could not take."
    {:signature [:=> [:catn] GateStatus]}))
