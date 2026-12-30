(ns canvas.platform.admission
  "Self-spec: `nido.platform.admission` — the host-wide admission gate for the machine's memory
   and cores, which every process starting heavy work takes a lease from.

   In Platform so that every band that starts work (Core's turns, Session's bring-ups, Design's
   fukan readings) may reach it without reaching the core."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.fabric.claim :refer [Rely]]
            [canvas.coordinator.agent :as agent]
            [canvas.core.buffer :as buffer]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.design.explorer :as explorer]
            [canvas.platform.launch :as launch]
            [canvas.platform.process :as process]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.misc :as misc]))

(Kind JobCost
  "A job kind's expected peak bytes and the measurement it came from: when, on which host, how
   many samples, and the bench or the reading by hand that produced it. One entry of the single
   checked-in cost table.   A kind without one requests its allocation's memory cap; no
   start is refused for want of a measurement.

   HIDES nothing — a value."
  [:map [:kind :keyword] [:peak-bytes :int]
   [:measured [:map [:at :string] [:host :string] [:samples :int] [:bench :string]]]])

(Kind Container
  "Where an admitted start's work lives: the process that took it, its wrapper (:pid, with when it
   started), whose life its lock tells; or the Enclosure — a Job's container — a dispatcher's Job
   runs in (its id), which the runtime says is live or not.

   HIDES nothing — a value."
  [:or [:map [:pid :int] [:start {:optional true} [:maybe :int]]]
   [:map [:enclosure :string]]])

(Kind Lease
  "One admitted start: its kind and cost — its kind's measured cost, or, for a kind with none,
   its allocation's memory cap — the process that took it, the container its work lives in where
   one is named, and the lease it is nested in when it was started
   from inside one. What a lease still owes is derived from these and what its container uses now,
   never stored. It may carry :cpu, the centicores it requested (none: it reserves no CPU), a
   nested one :excess, what of that it took beyond its parent's unspent CPU when it was admitted,
   :key, what a dispatcher took it under, :uncosted, true where its kind has no measured cost
   and it requested its cap, and :pool, the share of the machine a start whose work runs in a
   container draws on.

   HIDES nothing — a value."
  [:map [:id :string] [:kind :keyword] [:cost-bytes :int]
   [:holder :int] [:nested-in [:maybe :string]] [:container {:optional true} Container]
   [:cpu {:optional true} :int] [:excess {:optional true} :int] [:key {:optional true} :string]
   [:uncosted {:optional true} [:= true]] [:pool {:optional true} :string]])

(Kind Waiter
  "One start waiting to be admitted: its kind, admission class, arrival, the process waiting, the
   lease it is nested in when it was started from inside one, the CPU it requests where it
   requests any, and the pool it draws on where its work runs in a container. Its place in line is nested before not nested, then class (:person, :unit,
   :background), then arrival. It says why it waits, whether its kind
   has no measured cost, and, where only what is up keeps it out, the clutch's sessions that run.

   HIDES nothing — a value."
  [:map [:kind :keyword] [:class [:enum :person :unit :background]] [:arrival :int] [:holder :int]
   [:nested-in [:maybe :string]] [:cpu {:optional true} :int] [:pool {:optional true} :string]
   [:uncosted {:optional true} [:= true]] [:why {:optional true} :string]
   [:sessions {:optional true} [:vector :string]]])

(Kind GateCpu
  "The gate's CPU now, in centicores (100 is one core): the capacity starts are admitted into — the
   host's cores less one — the 1-minute load average, nil where it could not be read, and what the
   live leases reserve.

   HIDES nothing — a value."
  [:map [:capacity :int] [:load [:maybe :int]] [:reserved :int]])

(Kind GateStatus
  "The gate now: measured, carrying every reading, or unmeasured, naming exactly the readings it
   could not take (:memory, :pressure, :load, and :containers where the cgroup this host's containers
   share, its limit or its use could not be read) — each named reading nil, each reading taken present;
   with its CPU, its live leases and its waiters in the order they will be admitted, and the names
   of the description files that do not parse and the ids of the starts held only because their
   lock cannot be tested, where there are any.

   HIDES nothing — a value."
  [:map [:measured? :boolean]
   [:unmeasured {:optional true} [:set [:enum :memory :pressure :load :containers]]]
   [:pressure [:maybe :double]] [:available-bytes [:maybe :int]] [:cpu GateCpu]
   [:leases [:vector Lease]] [:waiters [:vector Waiter]]
   [:unparsed {:optional true} [:vector :string]] [:untested {:optional true} [:vector :string]]])

(Module platform-admission
  "Decides whether a start may take the machine's memory and the CPU it requests now, and nothing
   else: clutch-scope
   capacity, and so whether a Job is dispatched, is the core's dispatcher's, which asks try-admit!
   for a Job's machine-scope memory and CPU Requests as one start. Every separately admitted
   start — a Job's Attempt, or a start a verb asks admission for — runs as an allocation: a Job's
   Attempt in its container, holding capacity exactly while that container runs; a start a verb
   asks for, while its process lives. Admission writes no end of a start and reads none.
   Each waiting start decides for itself under the one machine-wide file lock of its gate
   protocol, in the machine directory on the clutch's home volume: it is admitted while the
   runtime's memory pressure is at or below its threshold and its MemAvailable, less what each admitted live allocation's request still
   exceeds its container's current memory by, covers its kind's request
   plus a declared headroom. A kind's request is its cost-table entry, else its allocation's cap.
   A start's CPU request (centicores, clamped to the capacity — the host's cores less one) is
   decided in the same decision: a start not nested in a live allocation is admitted while the
   larger of what the live allocations reserve and the 1-minute load average, plus its request,
   fits the capacity, or whatever they read while nothing reserves CPU; a nested start draws on
   its parent's unspent CPU first and its excess is judged on the load alone — with the excesses
   admitted in the last minute, which the load cannot show yet — and admitted whatever the load
   while no allocation admitted with an excess is live, so neither kind of start can wait on the
   other forever. A start requesting no CPU is never held on it.
   A container is the container daemon's child and no allocation's, so whoever runs one reserves
   the most it may use from the share the machine's containers have together, held while the
   process that runs it lives; those starts wait in a line of their own.
   Waiters go strictly by class (person, unit, background), then arrival. A helper process started
   inside an allocation — a bounded call, or any process of its tree that is no Job — is never
   admitted again: it runs in that allocation. A Job opened from inside an allocation is no
   helper: its Attempt is an allocation of its own in an Enclosure of its own, nested in its
   owning Job's lease where a Job opened it. Admission happens
   only where a process begins outside any allocation, before its first lock. It never stops,
   signals or throttles running work to make room. Beside the gate, a
   census counts what runs around it — the Job containers no allocation holds, and the processes
   of a named kind nido's long-running services started outside every allocation — for the
   throughput reading alone.

   HIDES how a waiting start and an allocation describe themselves across processes (a
   description per start, meaningful only while its container or the process that took it lives, and
   a lock file beside it that process holds for its life; parsed at one
   boundary here into a trusted description — kind, class, request bytes, arrival, the container
   its taker runs in, Enclosure or wrapper pid, waiting or admitted — where one that does not parse
   orders no waiter and adds no request beyond the memory its container already uses, and the
   status names it; a container whose population cannot be read counts as held), how a process's
   life is read off its lock from any container and what a start uses now off the runtime's
   containers or this container's processes, the admission arithmetic, the pressure
   readings and thresholds, the class order, how a process learns it is inside an
   allocation, and how the census tells a service, a declared launcher's command and a tool call
   apart."
  {:child [JobCost Container Lease Waiter GateCpu GateStatus]}
  (Operation admit!
    "Wait until a start of `kind` is admitted, then return its lease. Its cost is its kind's
     measured cost, or for a kind with none `:cap-bytes`, the memory cap of the allocation it
     will run in, else the Job Enclosure's cap; no start is refused for want of a measurement. `:request-bytes`, what its caller knows it takes, goes before all
     three. `:endless? true` says the start has no end of its own, so none waits for it to end."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                                   [:cap-bytes {:optional true} :int] [:request-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]
                                         [:endless? {:optional true} :boolean]]]]
                 Lease]})
  (Operation try-admit!
    "A start of `kind` admitted now or not at all: its lease when the gate admits it at once, else
     that it is starved and why — and whether only what sessions hold keeps it out, so a start behind
     it that fits may go — nothing of it left behind — what the core's dispatcher asks for a
     Job's machine-scope memory and CPU Requests, as one start, so it keeps the Job Starved rather than waiting."
    {:signature [:=> [:catn [:kind :keyword] [:opts [:map [:class {:optional true} [:enum :person :unit :background]] [:cpu {:optional true} :int]
                                                   [:cap-bytes {:optional true} :int] [:request-bytes {:optional true} :int]
                                         [:container {:optional true} :any] [:key {:optional true} :string]]]]
                 [:or Lease [:map [:starved :string] [:never-fits {:optional true} :string]
                            [:shut-out? {:optional true} :boolean]]]]}
    (Claim whole-request-admission-one-machine-start
      "A Job's memory and CPU Requests are asked of the machine's gate as one start and decided at once."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation stated-class
    "The admission class the starts this process makes are stated in when they state none, or
     nothing where nothing states one: the class its caller binds around the work, else the one
     the environment names — what a wrapper hands the command it runs — else :person where the
     process has a terminal, a verb a person runs."
    {:signature [:=> [:catn] [:maybe [:enum :person :unit :background]]]})
  (Operation own-class
    "The admission class of a start that states none: the stated class, else :background."
    {:signature [:=> [:catn] [:enum :person :unit :background]]})
  (Operation contain!
    "Name the container a lease's work lives in — the Enclosure a dispatcher's Job runs in, once a
     process runs in it: the lease then holds exactly while that container has a process, whatever
     becomes of the process that took it, and what the container uses is netted off what it still
     owes. Nothing is named, and nil answered, where the lease holds
     no longer."
    {:signature [:=> [:catn [:lease Lease] [:container Container]] [:maybe Lease]]})
  (Operation began!
    "Say that an Attempt's top process was started in the Enclosure a lease awaits: from then on the
     lease holds only while the Enclosure has a process, but for a minute's grace, never for its
     taker's sake, so work that ran and ended before the Enclosure was named its container holds
     nothing."
    {:signature [:=> [:catn [:enclosure-id :string]] :nil]})
  (Operation stand-aside
    "Call `f` while the allocation this process runs in, and every start it is nested in, owes the
     gate nothing of what it has not used, since `f` waits for what a start behind it may have to
     end first; the function `f` is handed returns once the gate has admitted it again for what it
     then owes, the room it left having been any start's to take."
    {:signature [:=> [:catn [:f fn?]] :any]})
  (Operation room-wanted?
    "Whether a start waiting now would be let in by the end of the work in an Enclosure whose kind
     gives its room up — an explorer — so that whoever owns that work may end it."
    {:signature [:=> [:catn [:enclosure-id :string]] :boolean]})
  (Operation keyed
    "The admitted start a dispatcher took under a key, read off the gate, or nil where none holds:
     how a dispatcher that started again finds its Jobs' leases rather than admitting them again."
    {:signature [:=> [:catn [:key :string]] [:maybe Lease]]})
  (Operation release!
    "Withdraw a lease that names no container: its description is deleted. One naming a container —
     an Enclosure or a wrapper process — is left to the kernel: it holds while its
     container has a process, so admission writes no end of a start the kernel holds."
    {:signature [:=> [:catn [:lease Lease]] :nil]})
  (Operation job-cap-bytes
    "The memory cap this host puts a :job allocation under, everything it starts included — what an
     unmeasured start requests, and what a briefing tells an agent its job may hold. nil where the
     host sets none."
    {:signature [:=> [:catn] [:maybe :int]]})
  (Operation wrap-command
    "The argv that runs `argv` once a start of `kind` is admitted, holding its lease for the
     command's life — what a caller prefixes a launch with so the wait happens inside the
     launched process. A start built inside a lease is nested in it, unless `:nest? false`: an
     argv run somewhere else, as a command typed into a person's terminal is, is inside none of
     the building process's leases. `:class` is the admission class it waits in, else the
     building process's own (`own-class`). With `:end-grace-ms` — from 0 to
     `wrapper-end-grace-ms`, never longer, so `wrapper-stop-ms` still covers it — the wrapper gives
     the command that long, once asked to stop, before it kills what lives on of it, instead of
     `wrapper-end-grace-ms`. `:endless? true` says on the lease that the command has no end of its
     own, a chat's agent: no start waits for it to end."
    {:signature [:function
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]] [:vector :string]]
                 [:=> [:catn [:kind :keyword] [:argv [:vector :string]]
                       [:opts [:map [:nest? {:optional true} :boolean]
                               [:class {:optional true} [:enum :person :unit :background]]
                               [:endless? {:optional true} :boolean]
                               [:end-grace-ms {:optional true} [:int {:min 0 :max 5000}]]]]]
                  [:vector :string]]]})
  (Operation reserve-container!
    "Wait until the machine's containers have room for what this process runs in them, which may use
     `:memory-bytes` together, then return its lease, held while this process lives. Refused at once,
     naming why, where this process or one it descends from already holds a reservation, or the
     request is over what the containers may ever use together."
    {:signature [:=> [:catn [:opts [:map [:memory-bytes :int]
                                    [:class {:optional true} [:enum :person :unit :background]]
                                    [:on-wait {:optional true} fn?]]]]
                 Lease]}
    (Claim one-reservation-a-process
      "A process holds one container reservation, for all the containers it and what it runs use together: reserve-container! refuses a further one at once, naming the one held, asked by a process that holds an admitted reservation or descends, in the container it runs in, from one that does, whether or not it would fit, so no process waits for room while it, or an ancestor in its container, holds some. A Job such a process opened runs in a container of its own, where that ancestry is not seen: a reservation asked for there is judged as any. Prior art: deadlock prevention by denying hold-and-wait."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation enter!
    "Enter admission as this process starts, as a start of `kind`, before it takes any lock: :inside at once where the process already runs inside an
     allocation, never admitted again; else the process first
     becomes an allocation of its own — the process itself — its description naming that container, and
     waits there until admitted, answering :admitted. Everything it starts from then on is inside
     it, and it holds until the process ends, however it ends. Otherwise it fails before admitting anything,
     naming why — the process could not become an allocation, its description could not be
     written or the gate's lock taken."
    {:signature [:=> [:catn [:kind :keyword]
                      [:opts [:map [:owner [:map [:kind :keyword] [:id :string]]]
                              [:class {:optional true} [:enum :person :unit :background]]
                              [:cap-bytes {:optional true} :int]
                              [:on-wait {:optional true} fn?]]]]
                 [:enum :admitted :inside]]})
  (Operation enter-verb!
    "Enter admission as nido verb `task` starts — what bb.edn's :enter runs for every task it does
     not declare light — as the kind it declares, else :nido-verb, admitted all the same since
     nobody classified it; a verb that cannot enter ends before it
     does anything, naming why."
    {:signature [:=> [:catn [:task :string] [:declared :any]] [:enum :admitted :inside]]})
  (Operation allocation
    "The id of the live allocation this process runs inside, or nil: the one it entered as it
     started, else the one its environment names, else the innermost whose container holds it. A
     lease one of its threads holds makes no process inside it."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation wrapper-container!
    "The container a launched command's wrapper, run inside no allocation, admits its start in,
     made before it waits: an allocation of its own — the wrapper itself — so the helpers inside it
     run on it; one started inside a :session Enclosure — a
     Session's chat — therefore stays where it runs, neither moved nor re-tagged and uncapped as
     its Session's container is. Throws, naming why, where the allocation
     cannot be made."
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
    "Count, at a moment, what runs around the gate as this process sees it — every running Job container no admitted
     start names, and every process of a named kind (an agent's CLI, a fukan reading, a nido verb
     not declared light) one of nido's long-running services in this container started outside
     every allocation — and append it, with the clutch and the services it looked at, to the census
     beside the admission log; nil where the processes could not be read. It admits, orders and ends nothing."
    {:signature [:=> [:catn [:now :int]] [:maybe :map]]})
  (Operation watch-census!
    "Take a census every minute from now on where this process runs in a container of nido's
     runtime, so each service counts what its own container holds; nothing elsewhere."
    {:signature [:=> [:catn] :any] :delegates [census!]})
  (Operation censuses
    "The census lines over a window, oldest first; a line that does not parse is left out."
    {:signature [:=> [:catn [:from :int] [:to :int]] [:vector :map]]})
  (Operation at-once
    "How many parts of one piece of work the host holds side by side now, at least one: the largest at
     its cap and ordinary ones beside it, by the gate's own reading less the headroom no start is
     admitted into; the memory they take together, and what that came from. The cap is never lowered."
    {:signature [:=> [:catn [:each [:map [:cores {:optional true} [:maybe :int]] [:bytes {:optional true} [:maybe :int]]
                                   [:cap {:optional true} [:maybe :int]]]]]
                 [:map [:count :int] [:bytes {:optional true} :int] [:line :string]]]})
  (Operation status
    "The gate now: measured, or naming the readings it could not take, with its CPU's capacity,
     load and reservations."
    {:signature [:=> [:catn] GateStatus]})
  (Claim admission-is-host-wide
    "Every start of an admitted kind — an agent run [agent-launches-take-leases], a start of a session's services or JVM or a fukan reading [fukan-and-bringup-take-leases] — takes a lease and is admitted against the one set of leases its gate protocol keeps at the host's gate, or at that of another machine directory its process was given [gate-per-protocol] (the starts a `bb nido:test` run's children make are admitted against that run's own gate instead, `NIDO_ADMISSION_ROOT`, so a test's stand-in starts neither wait behind nor hold up a real one); an Attempt the core records for a Job whose lease no longer holds — one a core before it took and lost before naming its Enclosure — is admitted before its record is committed, so it never starts unadmitted; where the gate does not admit it at once, its record is refused with nothing committed and whoever starts it starts it again later — nothing waits once its Attempt's clock runs [waiting-spends-no-wall-clock-turn]. A caller's own bound in front of the gate may only hold a start back longer, never admit one the gate has not."
    {:evidence "round" :reads [admit! wrap-command Lease] :kind "guarantee" :source "judged"})
  (Claim gate-per-protocol
    "The host's gate is one directory per gate protocol version, in the machine directory the host's clutches share: outside a test run, a process reads, writes and deletes start descriptions only in the directory of the version its own code declares, in the machine directory it was given (NIDO_MACHINE, else ~/.nido). A process given another than the one those clutches share — as a scratch clutch is, or one run on the host beside clutches in nido's runtime, which share its machine volume — stands at that one's gate, and neither gate reads the other's descriptions."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim gate-apart-from-unversioned-code
    "The gate directory of a declared protocol version is never the directory used by code from before gate protocol versions were declared."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim incompatible-protocol-takes-a-new-version
    "Two revisions of nido's code that both declare a gate protocol version declare different ones whenever one of them would delete, or read as anything but what it is, a live start's description the other writes."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim protocol-version-is-pinned
    "A test holds, for the declared gate protocol version, the files a start writes and how each is read, and fails when either changes while the version stays the same."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim pressure-pauses-never-kills
    "While memory pressure (/proc/pressure/memory 'some' avg10) is above a declared threshold, nothing new is admitted; admission never stops, signals or throttles a running process to make room for memory — a stop its wrapper passes on to the job it runs is its caller's."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim unreadable-admits-and-says-so
    "A host reading the gate cannot take waives only its own condition: an unreadable MemAvailable never by itself holds a start back, nor does an unreadable pressure reading, while a reading that was taken still refuses as [admit-on-observed-headroom] and [pressure-pauses-never-kills] say; the status then says the gate is unmeasured, naming the readings it could not take."
    {:evidence "round" :reads [admit! status GateStatus] :kind "guarantee" :source "judged"})
  (Claim held-is-read-off-the-kernel
    "An admitted start runs as an allocation whose capacity is held exactly while the kernel says its work lives: while the Enclosure a Job runs in has a process, and, for a start whose work is the process that took it or whose Enclosure is not yet named, while that process lives; a waiting start holds its place while the process that took it lives, and one a dispatcher asks for without waiting only while it also keeps asking. That process's life is an exclusive lock the kernel keeps on a file beside the start's description, taken before the description is written and let go by the kernel at the process's death, whatever kills it, and never inherited by what it starts: any process of any container reads it, held as living and free as gone, and asks no runtime; a lock that cannot be tested reads as held, never as gone, and the gate's status names it. The process that holds a lock never opens its file again, since closing any descriptor on it would let it go: it knows its own starts in memory. The only per-start record admission reads is a description the start writes of itself, read as [one-description-parse] says, beside a log line of each admission no decision reads; the description means nothing once what this claim says holds it does no longer, and any reader deletes it then, its lock file with it, under an id no other start is ever given. A Job's start, admitted before its Attempt's process runs, holds from its Attempt's record while the core that took it lives, or for a minute from that record whatever becomes of that core, and from that process's start only while the Job's Enclosure has a process, or for a minute from that start while the runtime may not list it yet, whatever the core that took it does; to a reader that reaches no runtime every Enclosure reads as having a process; admission writes no end of a start and reads none, so a Job whose top process is killed while a child outlives it in its Enclosure is held until that child exits, while a wrapper's start ends with the wrapper. A start a light process leases in itself for as long as one piece of its work runs is held by that process, and withdrawn by it when that work returns; a container's reservation is no allocation either: it is held while the process that runs the container lives. A Job whose Enclosure no driver of the core's made — a child nido's test suite runs as a process group of its own container — has no process the core can read: its start is held by the core that took it, which withdraws it once the Job's end is recorded, and by nothing once that core is gone; a core that starts again takes one anew for such a Job still running. Prior art: kubelet/cAdvisor (what runs is the cgroups that exist), systemd's scope lifecycle (a scope ends when its cgroup empties) and flock(1)'s lock held for a command's life."
    {:evidence "round" :reads [platform-admission Lease] :kind "guarantee" :source "judged"})
  (Claim every-lease-kind-has-a-named-end
    "Every kind of start the gate holds is named in one table with what ends it, the gate reads a start's life through that table alone, and a kind the table does not name holds nothing. The kinds: a waiting start, held by its taker's lock; a place in line a dispatcher keeps, by that lock and only while it keeps asking; a start whose work is the process that took it, by that process's lock; a start with no work named yet, by its taker's lock until its taker releases it; a Job's start awaiting its Enclosure, by that Enclosure, else its taker's lock, else a minute from its Attempt's record; one whose process was started, by the Enclosure or a minute from that start; one in an Enclosure no driver here made, by its taker's lock until its Job's end is recorded; one in a named Enclosure, by that Enclosure alone; and a container's reservation, by the lock of the process that runs the container. None is held by a pid or by a process group, which another container cannot read and a host reuses."
    {:evidence "round" :reads [platform-admission Lease] :kind "guarantee" :source "judged"})
  (Claim no-hold-and-wait
    "Nothing holds an admitted start while it waits for another start's admission, but a process inside an allocation that opens a Job of its own, which nesting is for where a Job opens it, or reserves room for the containers it runs. Whatever else a start needs admitted — the briefing's rendered design, a project's service to be built — is asked for before the start asks for itself, so on a machine with room for one start, two asked for together both finish. A nested start waits on no other opener: what the openers of waiting nested starts have not used yet is not counted against a nested start, and while no other nested start is admitted it needs its own request alone, without the headroom, so the first in line is let in by the memory that is free and the next by its end. Deviation from [admit-on-observed-headroom], whose sum and headroom hold for every start that is not nested: an opener that waits spends nothing more until its nested work ends, and a rule that counted its unspent request would let two openers hold each other's back for good. The same holds of a wait for anything else a start at the gate may have to end first: while an admitted process waits for the machine's test slot, for a Job it opened to be admitted, or for its containers' room, its allocation and every one that one is nested in owe nothing of what they have not used, against any start, as a lock the waiting process holds says. The room they left is then any start's: once a process has the test slot it asks the gate again for what they would owe, in line by its class and first arrival, owing nothing until it is admitted and then all of it at once, asking for no more than the machine could ever have free, and whoever holds the room it waits for never waits for the slot while owing. A process whose Job was admitted, or whose containers have their room, owes again at once, though that may be more than is then free: it waits for nothing its Job or its containers do not."
    {:evidence "round" :reads [platform-admission admit! try-admit!] :kind "guarantee" :source "judged"})
  (Claim one-decision-lock
    "Every admission decision is made under the one file lock its gate protocol has at the gate the start stands at, the host's save where its process was given another machine directory [gate-per-protocol], from the readings and the live records at that moment, by the process the start is for — the one exception a `bb nido:test` run, which hands its children a gate of their own (`NIDO_ADMISSION_ROOT`, with a declared reading) so a test's stand-in starts neither wait behind nor hold up a real one; every start outside a test run decides under that lock: a waiting process deciding for itself, or the core's dispatcher deciding, without waiting, for the Jobs it dispatches [whole-request-admission], keeping one it cannot admit Starved; no other daemon takes part. Before that lock is taken, the process that asks refuses only what no wait would admit: a request that with the headroom is more than all the memory the host has, or, where the start declared its memory and does not fit as it asks, more than the clutch's always-up containers leave of it; and a reservation for containers that is over the limit they share or is asked for where the process, or one it descends from, already holds one. Prior art: make's jobserver, where cooperating processes share an OS object instead of a scheduler process. Kept from ws-20261127-83859e; the core's part is the factory design's (ws-20261205-0d3cbd), settled after this recut, whose core sequences the Jobs it runs."
    {:evidence "round" :reads [platform-admission try-admit!] :kind "guarantee" :source "judged"})
  (Claim admit-on-observed-headroom
    "A start of kind k is admitted, its turn come [order-is-class-then-arrival] and its CPU granted [cpu-admission], once memory pressure is at or below its threshold (the runtime's PSI memory some avg10, where its kernel keeps it) and MemAvailable, less the sum over admitted live allocations of their request less what their container uses now — an Enclosure's memory, or the resident memory of a wrapper and its descendants — (never below zero, and nothing for one that stands aside [no-hold-and-wait]) and less what containers may still take [pool-holds-whole-requests], covers k's request plus a declared headroom — a start nested in a live allocation as [no-hold-and-wait] says. What a container uses is netted off only by a reader that can read it, and a start whose use a reader cannot read owes that reader its whole request: a wrapper's or a verb's start, to every reader outside the container it runs in; one that names nothing its work runs in, as a start a light process leases in itself, to every reader; and every Job's, to a reader that reaches no runtime. So does a session's command that declares the memory of the containers it starts, while it runs in its session's container, where what those containers use is not read. Its memory is then counted twice, in MemAvailable and in what it owes, which only ever holds a start back longer, never admits one. A reading the host will not give waives only its own condition and the status says so. Prior art: kube-scheduler's requests-fit with kubelet's MemoryPressure condition stopping placement, PSI as systemd-oomd reads it. Deviation: Kubernetes fits requests against allocatable alone; nido subtracts observed headroom too, because sessions, a project's own services — its Postgres among them —, the desktop and the kernel are under no request and MemAvailable already counts them."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim pool-holds-whole-requests
    "A start whose work runs in a container — asked for by reserve-container! from inside an allocation or outside every one, and nested in none, since a container is the container daemon's child and runs on no allocation of its starter's — is admitted only while the larger of what the containers' admitted starts requested, each counted whole however little it uses yet, and what the cgroup all containers share uses now, its page cache left out, plus its own whole request, fits that cgroup's memory limit, and while the host's memory and pressure admit it as any start; what those starts requested beyond what that cgroup uses is owed of the host's memory like any lease's debt. Where the host gives its containers no such cgroup, or no limit on it, or that limit cannot be read, only the host's conditions hold it; where the limit can be read and what the cgroup uses cannot, the admitted starts' whole requests alone are what is taken of that limit. These starts wait in a line of their own, by class and arrival, so one waiting for the containers' share holds back no start outside it, nor one outside it any of them. One that asks more than the limit is refused at once, since no wait would admit it. Prior art: Kubernetes requests, fitted whole against a node's allocatable. Deviation: use counts where it exceeds the requests, because containers nothing asked for share the cgroup."
    {:evidence "round" :reads [reserve-container! platform-admission Lease Waiter] :kind "guarantee" :source "judged"})
  (Claim status-names-only-declared-readings
    "Every name status puts in :unmeasured is one GateStatus enumerates: :memory, :pressure, :load, or :containers where the containers' shared cgroup, its limit or its use could not be read."
    {:evidence "round" :reads [status GateStatus] :kind "guarantee" :source "judged"})
  (Claim request-is-the-kinds-peak
    "A kind's request is its entry in the checked-in cost table, each with the measurement it came from; a kind with no entry requests its allocation's memory cap — the one its caller names, else the :job class's — and is named as unmeasured the first time a process starts one, and on each such start in the gate's status; a start whose opener declares what it takes requests that instead, a CI Job, whose containers are in no Enclosure of its own, what they may take together, what they use counting as used by it, and a container reserved from outside such a Job the memory limit whoever runs it states for it; a process that stood aside for the test slot asks again for what it then owes [no-hold-and-wait]; no start is refused for want of a measurement, and there is no first-measurement mode. Prior art: Kubernetes LimitRange, which defaults a container's request from its limit."
    {:evidence "round" :reads [JobCost valid-cost?] :kind "guarantee" :source "judged"})
  (Claim order-is-class-then-arrival
    "Waiters are admitted strictly by class — :person (a person is waiting on it now), then :unit (a workstream's unit needs it), then :background (sweeps, analyses, trigger fires) — then by arrival, and none is admitted while one ahead of it waits for work that will end, so a large start is not starved by starts after it — in one line for the starts that run on the machine itself and one for those that run in its containers [pool-holds-whole-requests]; one that would not fit though every admitted start with an end of its own had ended and given back what it holds — what has none holds the memory: sessions, which only a person's stop frees, a chat's agent, a preview in use — keeps its place and holds back no start that fits, and the gate's status names the sessions that run, where the runtime lists them; that is never concluded where what an ending start uses cannot be read, and the order is strict again once enough has stopped that the ends to come would let it in; a start nested in a live allocation — one made from inside a process that allocation's lease holds or contains, or naming it as the lease it is nested in — whose parent holds its memory and waits on it, goes ahead of every start that is not, whatever either's class; a Job is nested only when another Job owns it, so one opened by a verb's own process, or from a chat, takes its place by class and arrival like any start that is not nested. The class is the one the launcher states, for the start or for the process that makes it; a start with none so stated is :person from a process with a terminal, a verb a person runs, and else :background. A lower class has no bound on how long it waits: it goes behind every start of a higher one that arrives meanwhile. Prior art: Kubernetes PriorityClass and Slurm QOS, both set by the submitter; Slurm job steps, which run inside an allocation already granted rather than queue behind new jobs. Deviation: no backfill (Slurm) past a start that waits for work that will end, which needs run-time estimates nido does not have."
    {:evidence "round" :reads [Waiter admit!] :kind "guarantee" :source "judged"})
  (Claim a-start-that-can-never-fit-is-refused
    "A start whose request and the headroom together are more than all the memory the host has is refused when it is asked for, naming its kind, what it requests and what the host has: a start that waits is told so at once, and a Job the core's dispatcher asks for ends failed with those words, never left Starved. A Job that declares its memory, and does not fit as it asks, is refused so too where what it declares, the headroom and what the clutch's always-on containers use, as last read, are together more than that memory: it is told every figure and to give the runtime more, and what it declared is never lowered to fit. No waiter behind it is held back by it. Where the host does not say how much memory it has, no start is refused so."
    {:evidence "round" :reads [admit! try-admit!] :kind "guarantee" :source "judged"})
  (Claim nested-work-runs-on-its-allocation
    "A helper process started inside an allocation (one that carries the Enclosure id of an allocation's container in its environment, or one that descends from an allocation's wrapper or carries that wrapper's lease id in its environment) — a bounded call, or any process of the allocation's tree that is no Job, such as a test JVM or a browser an agent starts — is never admitted again and is never placed: it runs in its allocation, on that allocation's request and under that allocation's memory cap where it has one — a Job's Attempt runs in a :job Enclosure, a container the runtime always caps, and an admitted verb or a wrapper started outside any Session is its own process, under the cap of the container it runs in, while a Session's chat, which is Session work and never a Job, is an allocation held where it runs in its Session's container and uncapped as that container is [session-enclosure], so work a chat starts that needs a cap is a Job of its own, capped where it is admitted; a Job opened from inside an allocation — a judge or a fukan check among them — is no helper: its Attempt is admitted by the core's dispatcher as an allocation of its own and runs in an Enclosure of its own, nested in its parent's lease when a Job owns it (a Job's Attempt opening another), so it is asked for first; one a verb's own process opens is admitted as any Job is, its opener awaiting it while holding its own allocation. Prior art: Slurm job steps running inside their allocation, and the Kubernetes pod. Deviation: helpers do not queue inside their allocation; its cap bounds them. Deviation: the recut nested a Job a verb opens in that verb's allocation; the factory's dispatcher admits Jobs on what the core holds, which names no verb's allocation, so such a Job is not nested and can wait behind other waiters while its opener holds its lease."
    {:evidence "round" :reads [platform-admission allocation] :kind "guarantee" :source "judged"})
  (Claim admission-at-process-entry
    "A start waits for admission where a process begins outside any allocation, before it does anything, and nowhere else but where this claim says: a launched command waits inside its own wrapper, and a nido verb bb.edn declares neither light nor :self, run outside any allocation, enters admission as its process starts, before its first lock, as a :self verb does once it knows it brings something up; a session's bring-up, in the verb container that makes it, waits holding the lock of the session it brings up, so a down or a destroy asked meanwhile waits behind it, and a stop, a destroy or a probe takes no lease; a light process that makes such a start in itself — an upgrade making a release's data, the check of an agent account's token — takes that start's lease around it instead, since it has no entry of its own to wait at, and one asked for under a lock its thread has named (under-lock) and that nothing covers is refused, naming why, never waited for; a Job it opens (a fukan reading among them) is no such start: it is admitted by the core's dispatcher as an allocation of its own [nested-work-runs-on-its-allocation], and its opener awaits it as it awaits any Job; and a container's reservation is none either: it is asked for by a script as it is about to run the container, inside an allocation or outside every one, and waits there [pool-holds-whole-requests]; and a process that stood aside for the machine's test slot waits at the gate once more when it has the slot, before it starts what it took the slot for [no-hold-and-wait]. Deviation: the recut's design launched those in-process starts as wrapped verbs; they run in the light process, leased there."
    {:evidence "round" :reads [platform-admission enter! enter-verb! wrap-command with-lease under-lock] :kind "guarantee" :source "judged"})
  (Claim waiting-spends-no-wall-clock
    "A start's wrapper makes its admission visible the moment it happens, so a deadline armed over an admitted start can count from its admission. Prior art: a batch job's time limit runs from its start, not its submission (Slurm --time)."
    {:evidence "round" :reads [wrap-command with-lease] :kind "guarantee" :source "judged"})
  (Claim never-kills-to-make-room
    "Admission never stops, signals or throttles running work to free memory or make room for another start, and ends no process for what it uses: an allocation's memory cap is its container's, enforced by the kernel through the runtime — the hard limit the cap declares, never a choice among running work under pressure. What it does is say, on a waiting start's own description, which starts of a kind that gives its room up — an explorer alone, the process that draws a page of the declared design, a design drawing [nothing-else-makes-room] — would by their end let that start in: only the fewest that together do, none when their room together would not, none within two minutes of its admission, and none for a waiting start of such a kind itself, so two of them never end each other in turns; the dashboard that started the explorer reads that and ends it. Prior art followed: a container's memory limit, as systemd resource control's hard limits. Prior art declined: systemd-oomd's kill under pressure, which turns overload into lost and retried work."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim bypass-is-closed
    "No start nido makes of a kind the intent names (agent turns, unit and session provisions, review and design runs, fukan checks, tests) begins around the gate, save in a session that runs already, by its heartbeat, where what is found stopped is started again under no lease: every other operation that starts a process of such a kind is a declared launcher, reached only through platform-admission — its wrap, its enter, a lease taken before the start, or the core's dispatcher asking for a Job — or from inside an allocation [nested-work-runs-on-its-allocation]; every nido verb enters admission at its process's start unless bb.edn declares it light or :self — a :self verb enters admission itself before it starts anything of such a kind — and a light verb — nido's long-running services (the core, the intake host, the dashboard, the TUI) among them, which are not admitted themselves — reaches a declared launcher only through platform-admission, so each chat agent or explorer a service starts queues on its own. A project's command run by `nido run` is a start of such a kind where the project declares it so: its test command and its CI run as Jobs the dispatcher admits, and one that declares a :memory starts once its containers' room is reserved [pool-holds-whole-requests]; one that declares none of these is the project's own program, run where its asker stands as if typed there — inside the asker's allocation where there is one — and is not admitted, whatever it does. Prior art: the kubelet as the one way work reaches a cgroup on a node; a fail-closed default for what nobody classified."
    {:evidence "round" :reads [platform-admission wrap-command admit!] :kind "guarantee" :source "judged"})
  (Claim bypass-is-closed-unadmitted-reading
    "The throughput reading counts as unadmitted every Job container a census finds running that no admitted start names and in which no start was taken, and every process of a named kind it finds one of nido's services (the core, the intake host, the dashboard) started outside an allocation — one whose command is a form a declared launcher starts; the services' own processes, their tool calls, the light verbs they run and a start still waiting at the gate are not counted. Each service's container is looked at from inside it, every minute, so what begins and ends between two censuses is not seen, and by no other, since no other container sees its processes; the reading joins what they saw. It never reports as none what nobody looked at: a service no census looked at that day, or not within ten minutes of every census taken that day, reads :unknown, as does the services' sum while any of them does and the Job containers where no census could list them. What no census is told to look at — a session's container, the clutch's cli — the reading does not speak of."
    {:evidence "round" :reads [admissions census! platform-admission] :kind "guarantee" :source "judged"})
  (Claim one-description-parse
    "A start's description is parsed in one place, platform-admission's reading of the descriptions, into one trusted shape: kind (keyword), class (:person, :unit or :background), request bytes (positive integer), arrival, the pool it draws on where its work runs in a container, its container (the Enclosure a Job runs in, else a wrapper pid), named once its work runs there, and state (:waiting or :admitted); nothing else reads a description file. The description of a start that draws on a pool is in a file of a name of its own, which code from before pools, sharing the gate under the same protocol version, never opens, so it neither misreads it nor holds a start behind it. A start whose container already exists names it from its first description, waiting or admitted — a wrapper's own process, the process of a verb entering admission; one whose work runs nowhere yet — a start a light process leases before its first lock, a Job admitted before its Attempt is recorded — names none and is held by the process that took it; a Job's, from its Attempt's record on, as [held-is-read-off-the-kernel] says. Deviation: the recut's every description names its container; the factory's dispatcher admits a Job before its Attempt, and so its Enclosure, exists. A file that does not parse is :unparsed — it orders no waiter, adds nothing outstanding beyond the memory its container already uses, and the gate's status names it; one that nothing holds any longer, as [held-is-read-off-the-kernel] says, is :stale and is deleted; a container whose population cannot be read counts as held. Entering admission returns :admitted after the start's description is written and admitted, returns :inside at once when the process is already in an allocation, and otherwise fails before admitting anything, naming why (the process could not become an allocation, its request can never fit, the description could not be written, the lock could not be taken); a reading the host will not give waives only its own condition, as [admit-on-observed-headroom] says."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim cpu-admission
    "The machine's gate holds a start's CPU request, in centicores, together with its memory: a start not nested in a live lease is admitted only while the larger of what the live leases reserve and the CPU busy — the runtime's 1-minute load average, none where it cannot be read — plus its request clamped to the capacity — the runtime's cores less one — fits that capacity, or while no live lease reserves CPU; a start nested in a live lease draws on its parent's unspent CPU first, and what it asks beyond that is admitted at once when it is nothing, else while the larger of the load and the excesses admitted in the last minute leaves room for it, never judged on reservations, or while no lease admitted with an excess is live; once admitted, it reserves like any lease, and one that stands aside [no-hold-and-wait] reserves nothing, though an excess it was admitted with still counts as one against a nested start; a start requesting no CPU is never held on it."
    {:evidence "round" :reads [platform-admission try-admit! GateCpu Lease] :kind "guarantee" :source "judged"})
  (Rely launch-paths-are-declared
    "Every operation that reaches the process-starting primitive is declared either a launcher or a
   tool call."
    {:reads [launch/platform-launch] :source "judged"})
  (Rely launchers-take-leases
    "Every fukan process the design check or the design explorer starts, every fukan process and
   session sample the cost bench starts, and every start of a session's services or JVM a
   session-lifecycle verb makes runs under a lease of its kind and does not begin before
   admission, save in a session that runs already, by its heartbeat, where what is found stopped
   is started again under none."
    {:reads [check/design-check explorer/design-explorer misc/bench-memory lifecycle/session-lifecycle]
     :source "judged"})
  (Rely starts-ask-holding-nothing
    "A session's start has the design its briefing carries rendered, and any service of its project
   that must be built up, before it asks for its own admission."
    {:reads [lifecycle/session-lifecycle] :source "judged"})
  (Rely core-dispatches-only-admitted-jobs
    "The core asks the machine's gate for every Job it dispatches, and a Job whose lease the gate
   no longer holds before its Attempt is recorded asks the gate again, never starting unadmitted."
    {:reads [buffer/core-buffer] :source "judged"})
  (Rely core-keeps-no-decision
    "The core keeps no admission decision of its own: stopping, killing or restarting it changes no
   decision of the gate, and a core that starts again reads its leases back off the gate by their
   keys — but those of the Jobs nido's own test suite starts inside its Enclosure, which end with
   the core that took them and are taken anew."
    {:reads [buffer/core-buffer] :source "judged"})
  (Rely core-states-each-jobs-class
    "Every Job the core asks the machine's gate to admit is asked for in the admission class its
   committed state gives it."
    {:reads [buffer/core-buffer] :source "judged"})
  (Rely core-holds-none-of-its-own-back
    "A place in line the core keeps for a Job it holds Starved never holds back a Job of its own
   that the gate's order puts ahead of it, save in the merge lane, whose waiting Jobs are admitted
   to it in the order they were opened, whatever their class."
    {:reads [buffer/core-buffer] :source "judged"})
  (Rely deadlines-count-from-admission
    "Every deadline the core arms over a turn's start, the budget launch! arms over an agent call
   and the deadline a fukan check arms count from that start's admission, so a start held longer
   than its deadline still runs its full deadline once admitted, less the moments of an admission
   given back because the host's gate did not honour it; while a core turn waits for admission, its run reads as waiting for memory, not working."
    {:reads [turn/core-turn agent/launch! check/check]
     :source "judged"})
  (Rely nothing-else-makes-room
    "Nothing else in nido stops running work to free memory or make room for other work, except a design drawing, which holds no work and is drawn again when its page is used; the only memory reason work is ended for is a declared memory limit reached."
    {:reads [process/platform-process launch/platform-launch explorer/design-explorer] :source "judged"})
  (Claim agent-launches-take-leases
    "Every agent session nido starts or reopens is admitted as a start of the agent-run kind before it runs: one the core runs as a Job — a turn, a judge, a review or design run's agent, the cost bench's agent sample — is admitted by the core's dispatcher on the agent-run Request every agent Job makes, and one started outside the core — a session's chat adapter, a `nido work` session, whether nido spawns the process, execs into it or hands its command to a person's terminal tab — runs inside a command launched through wrap-command with the agent-run kind, but the one-word call that tries a Claude token, whose verb takes an agent-run lease itself and holds it while the call runs. A claude or codex invocation that runs no agent session, such as a version probe or an agent listing, is not an agent run and takes no lease."
    {:evidence "round" :reads [platform-admission wrap-command turn/core-turn buffer/core-buffer]
     :kind "guarantee" :source "judged"}))
