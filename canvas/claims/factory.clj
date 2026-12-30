(ns canvas.claims.factory
  "The claims the factory design (ws-20261205-0d3cbd) commits nido to: one Job primitive, owned
   before it exists, admitted against one resource catalogue, placed in an Enclosure, metered into
   one AccountingRow and reaped when its owner ends; the one process seam.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.canvas.core.structure :refer [defrelation]]
            [canvas.coordinator.agent :as agent]
            [canvas.coordinator.record.workstream :as record-ws]
            [canvas.coordinator.view.machine :as machine]
            [canvas.coordinator.view.spend :as spend]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.core.job :as job]
            [canvas.core.reconcile :as reconcile]
            [canvas.core.store :as store]
            [canvas.metrology.sample :as sample]
            [canvas.platform.admission :as admission]
            [canvas.platform.desk :as desk]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.kept-run :as kept-run]
            [canvas.platform.launch :as launch]))

(Claim one-spawn-seam
  "Only nido.platform.launch starts an operating-system process; every other namespace that needs one has it started through it, whoever owns the process and whatever ends it — a Job's Attempt, an owned process, a bounded call or the desk's tethered process [desk-owned-by-its-lifetime]."
  {:evidence "law" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "computed"})

(defrelation :factory-spawn-seam-breached
  "The claim `?c`, one-spawn-seam, and something breaks it: a function, a method or a namespace's own
   form that starts an operating-system process in a namespace no SpawnSeam names. That is what the SpawnSeam law
   :launch/spawn-outside-seam finds, read again here so a rule answers the claim rather than
   leaving it to no one."
  [?c]
  [(identity ?c "canvas.claims.factory/one-spawn-seam")
   (spawn-outside-seam ?_ns ?_what)])

(defrelation :factory-spawn-seam-fails
  "one-spawn-seam fails: something breaks it."
  (:sub :fabric-computed-fails)
  [?c ?c]
  [(factory-spawn-seam-breached ?c)])

(defrelation :factory-spawn-seam-holds
  "one-spawn-seam holds: nothing breaks it."
  (:sub :fabric-computed-holds)
  [?c ?c]
  [(identity ?c "canvas.claims.factory/one-spawn-seam") (not (factory-spawn-seam-breached ?c))])

(Claim job-launch-only-seam
  "The SpawnSeam law job-launch is the only SpawnSeam declared."
  {:evidence "law" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "computed"})

(defrelation :factory-only-seam-breached
  "The claim `?c`, job-launch-only-seam, and a SpawnSeam other than job-launch is declared."
  [?c]
  [(identity ?c "canvas.claims.factory/job-launch-only-seam")
   (is ?x :canvas.vocab.launch/SpawnSeam)
   (not (identity ?x "canvas.platform.launch/job-launch"))])

(defrelation :factory-only-seam-fails
  "job-launch-only-seam fails: another SpawnSeam is declared."
  (:sub :fabric-computed-fails)
  [?c ?c]
  [(factory-only-seam-breached ?c)])

(defrelation :factory-only-seam-holds
  "job-launch-only-seam holds: job-launch is the only SpawnSeam."
  (:sub :fabric-computed-holds)
  [?c ?c]
  [(identity ?c "canvas.claims.factory/job-launch-only-seam") (not (factory-only-seam-breached ?c))])

(Claim owned-before-it-exists
  "No process nido starts for a Job or an Enclosure starts until the launcher's recorder port has answered that its Owner is durable in the core store; a launch the core refused, or could not be reached for, is refused, never run unrecorded. An allocation a wrapper makes for itself is no Enclosure: a call the wrapper makes is placed in the Enclosure the wrapper was started in or, started in none, in its clutch's operator Enclosure once that answer was given for its Owner. Only a process already running inside an Enclosure places the calls it makes there without asking again. Exempt by name: the command a person types to set up a clutch, which nido does not start and which may run before that clutch's store exists; the call it makes first, which opens the store and records there the operator Owner its later starts are answered by, and the calls to the container runtime by which it or another nido:runtime verb the person runs on the runtime's host makes, removes or replaces a clutch's containers; a call the recorder's own answer makes; the calls by which an Attempt is started, what its driver asks the container runtime and the credentials it reads among them, once that Attempt's own record is answered committed, and nothing before it; and, on a machine that holds no clutch only, every process the desk starts [desk-owned-by-its-lifetime]."
  {:evidence "round" :owner launch/platform-launch :reads [launch/start-attempt! launch/start-owned! launch/Recorded] :kind "guarantee" :source "judged"})

(Claim one-terminal-row
  "Every Job reaches exactly one terminal state and yields exactly one AccountingRow, including a Job whose process was killed, whose launcher died or whose admission was given back — it waits again and is admitted under a key of its own, never answered with the admission it gave up; a session service's Job is bound to its Session instead and ends when the Session goes down."
  {:evidence "round" :owner job/core-job :reads [job/AccountingRow job/TerminalState job/accounting-row] :kind "guarantee" :source "judged"})

(Claim one-terminal-row-reconciler-terminates
  "The reconciler moves a Job, any but a session service's, whose launcher it reads to have died to a terminal state on that pass, once its Enclosure is confirmed ended or, made by a driver from before the runtime, is read as ended with no driver there to ask [reap-converges], save three. One whose Attempt's start was never answered for is held until nothing of it runs or will [canvas.core.turn/an-unanswered-start-holds-its-unit]. One whose Attempt was started apart from its launcher, in a detached container that its driver still keeps, running or stopped, or does not answer for, or whose Attempt has its end written on disk, wherever it ran, is taken back instead, and what the Attempt came to is awaited or read and then recorded, on that pass or after it [start-is-recovery-ends-running-turns], unless it is a turn whose executor the core does not know, or an explorer's, which is ended with the process that started it [canvas.design.explorer/an-explorer-ends-when-unused-or-its-room-is-wanted]. The other is a conductor's Dispose Job whose Attempt ended :resource-exhausted: that Attempt's end is recorded on the pass, and the Job waits for a later Attempt [an-exhausted-conductor-backs-off]. A Job whose process was killed while its launcher lives is reported ended by that launcher, which awaits it, and a session service's by the reconciler as [service-launch-unawaited] says."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/launcher-alive? reconcile/gone-when-retired] :kind "guarantee" :source "judged"})

(Claim owner-ends-enclosure-ends
  "On every reconciler pass, and at core start, every live Enclosure that an Attempt's record in the core's state names and whose Job has ended is ended through its driver: the pass asks until the driver confirms the end, or until the core stops. No such record goes with a workstream: one with a Job still active, or an open unit, is not discarded, one discarded keeps its Jobs' records in the state, and no command drops a stream. The record of a client Job, a Session's service Jobs aside, leaves its stream's state once a hundred later Jobs of that stream that leave it the same way have settled — such client Jobs and the core's own rebases — and a rebase's record does too, whether or not the Job's Enclosure was confirmed ended, and no pass ends that Enclosure after. One no record in the state names is left alone: every Enclosure of this clutch's Jobs is recorded before it exists [owned-before-it-exists], so it is another clutch's or no Job's."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/start] :kind "guarantee" :source "judged"})

(Claim owner-ends-state-ends
  "The sessions a workstream's or a UnitOfWork's units hold — each one's worktree, session home and copies of its project's services — are removed by the first reconciler pass, but for the one a start makes before the core serves, that finds that Owner ended (a workstream closed or discarded, a UnitOfWork over) with every Job of it ended and every Enclosure its Attempts ran in confirmed not live, and with the session's own Session down, every service Enclosure that Session holds confirmed ended, and every chat one it holds confirmed ended or not listed by that pass's answered live reading — or, that Session being up for another session it carries and carrying this one no more, with the verb's stop of this one answered in that same pass: those Enclosures are then the other's, and the removal ends none of them; or, that Session having never had a service Job or a chat Enclosure, or being none the core holds, whether or not a down of it is committed: nothing on it is there to end first, and the destroy itself, before it takes anything the session has on disk, has the core record it down where the core holds that Session, and stops the session's own container — through a removal port the core's composition root supplies over the session verb's destroy. What owes a removal is committed state, which keeps owing it until the removal is recorded done, refused or given up on, so a removal done is never made again and one a kill cut short is made again, destroying what is left; one that failed is made again after core-policy's backoff, and given up on after as many failures in a row as core-policy bounds: what is left of the session then stays, its unit saying why, and no pass removes it until somebody has the removal tried again; one refused, the session not being the unit's own to remove or holding work nobody committed, is never made again; a removal under way is claimed in the core's process, so two are never made at once, and no other component destroys such a session. A Session Owner is never terminal — its downs stop it — so its session is removed only by a person's destroy; an Owner whose stream no longer exists, and test homes, which no Owner records, are outside this claim."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/core-reconcile] :kind "guarantee" :source "judged"})

(Claim one-job-machine
  "Every Job type moves through the one JobState machine, in which Held (waiting on the person), Starved (waiting on capacity) and Aborted (a budget, deadline or heartbeat ran out) are distinct states, and a terminal Job never leaves its state."
  {:evidence "round" :owner job/core-job :reads [job/core-job job/JobState] :kind "guarantee" :source "judged"})

(Claim held-releases-execution
  "A Held Job holds no execution resource — no memory, WIP or in-flight count — and keeps its Enclosure's environment, so its next Attempt resumes where it stopped."
  {:evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim whole-request-admission
  "A Job is admitted from Starved on all of its Requests at once or on none of them."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/queues] :kind "guarantee" :source "judged"})

(Claim whole-request-admission-machine-scope
  "machine-scope? names exactly the memory and the CPU Requests."
  {:evidence "round" :owner buffer/machine-scope? :reads [buffer/machine-scope?] :kind "guarantee" :source "judged"})

(Claim whole-request-admission-counted-by-the-core
  "Every Request machine-scope? does not name is admitted against what the dispatcher counts held of its resource over every stream as last committed."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/queues] :kind "guarantee" :source "judged"})

(Claim measured-admission-costs
  "measured-request answers a JobType's memory Request as the 95th-percentile peak its AccountingRows measured over the last fourteen days once at least five rows measured one, and the static cost table's figure before that; the dispatcher does not ask it yet — every agent Job requests memory-request, the memory gate's static figure for its kind, a seam spun out as FU-1022. cpu-request answers a JobType's CPU Request as its static figure raised to the 95th-percentile CPU peak its rows measured over the last fourteen days once at least five measured one, never lowered by them, except that of a Job which mostly waits on a model (an agent, a review fixer, an agent call, a review judge, a dispose turn, a board title, a review loop) or of a fukan check, which stays its static figure whatever its rows measured; every Job the machine's gate admits — every Job but a Session's service Job and the core's own rebase of a unit, which request nothing — requests its JobType's static figure, or the figure its opener declared, and the core's machine port raises an undeclared one to the measured figure, read at most once every ten minutes, as it asks the gate."
  {:evidence "round" :owner job/core-job :reads [job/measured-request job/cpu-request job/Request] :kind "guarantee" :source "judged"})

(Claim cpu-admission-every-job-requests-cpu
  "Every Job requests CPU in centicores, held on the machine's gate with its memory, but a Session's service Jobs and the core's own rebase of a unit, which request nothing at the gate: a session's services are admitted when the session is, not per Job, and the rebase in the commit that opens it."
  {:evidence "round" :owner job/core-job :reads [job/Request job/cpu-request] :kind "guarantee" :source "judged"})

(Claim cpu-admission-one-refusal-per-pass
  "Inside one clutch, once the machine's gate has left a Job requesting CPU to wait its turn in a dispatch pass, no Job after it in the gate's order [canvas.platform.admission/order-is-class-then-arrival] that requests CPU and is not nested is asked of the gate in that pass. A Job that no end of other work would let in has no such turn and holds back none: one the gate says the machine could never run, which ends saying so, and one it says is kept out by what is up alone, which waits."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/queues] :kind "guarantee" :source "judged"})

(Claim tokens-metered-only
  "Tokens are recorded on every AccountingRow and never requested: no admission, dispatch or abort decision reads a token count."
  {:evidence "round" :owner job/core-job :reads [job/core-job job/AccountingRow] :kind "guarantee" :source "judged"})

(Claim trigger-budget-bounds-jobs
  "Every Job a trigger's fire opens a unit to do its work with carries that trigger's :limits :budget as its :budget Timeout, so it is Aborted once it has been admitted for that long; a child Job a Job opens (:open-job) carries the budget its opener gives it, and a Session's service Jobs carry none."
  {:evidence "round" :owner job/core-job :reads [job/Timeouts job/expired] :kind "guarantee" :source "judged"})

(Claim max-in-flight-at-dispatch
  "A trigger's :max-in-flight is the capacity of that trigger's in-flight resource, a unit of which the UnitOfWork a fire opens holds from its first Job's admission until that UnitOfWork ends, except while its active Job is Held, when the unit is released and taken again as that Job resumes, Starved where none is free; so for every trigger a fire past the cap is Starved at dispatch and kept waiting, never turned away, and the trigger's waiting fires are admitted without being fired again, within an admission class in the order their Jobs were opened, as units of its in-flight resource free."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/core-buffer buffer/queues] :kind "guarantee" :source "judged"})

(Claim host-protections-kept
  "The host protections the landed claims in canvas/claims/core_oom.clj and canvas/claims/run_scopes.clj state, other than a run's owner read back from its scope's name and a detached service outliving its run's cancel, hold over the Enclosure and its one driver in nido's runtime, the container driver, which reports its enforcement as :kernel [cap-read-from-capabilities]: a Job's Attempt is an allocation of its own in an Enclosure of its own, even when the Job is opened from inside another Job's allocation, and a helper process it starts runs in that Enclosure [nested-work-runs-on-its-allocation]."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/platform-enclosure enclosure/Capabilities enclosure/make] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read
  "Spend is a read model over the core's AccountingRows — one per Job that ended, one per Session down and one per operator day — read through record-accounting: it joins no owner, role, stage, trigger or token figure from a conversation series, a ledger, a loop's launch records or a unit's name, takes what a row carries as folded (its owner chain, each conversation's tokens, the Enclosure each Attempt ran in, the trigger a UnitOfWork was fired by, the review loop, round, role and attempt a loop's Job was opened as) and derives the rest itself: the project from the stream's key read in today's form, a review loop's terminal status from that loop's stream at read time."
  {:evidence "round" :owner spend/view-spend :reads [spend/view-spend spend/gather spend/model] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read-at-machine
  "Machine is a read model over the core's AccountingRows — one per Job that ended, one per Session down and one per operator day — read through record-accounting: every owner, role, trigger and token figure it shows of an ended Job, a down or an operator day is what a row carries as folded, never joined from a conversation series, a ledger, a loop's launch records or a unit's name; a measured unit, live or ended, is an Enclosure and no row, and has its owner from the Enclosure the core's state records, never from its name. What it says about a workstream a row names — its title, stage, sessions and landings — is read from that workstream's records, and it derives the rest itself: the project from the stream's key read in today's form, a review loop's terminal status from that loop's stream at read time."
  {:evidence "round" :owner machine/view-machine :reads [machine/view-machine machine/gather machine/model] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read-metrology-knows-no-work
  "Metrology's samplers and store measure named units and know no work: the usage of an Enclosure that is a container is recorded under the Enclosure's id, the container's name, as its unit name, and whose it is is for a reader to tell."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metrology-sample sample/unit-census] :kind "guarantee" :source "judged"})

(Claim cap-read-from-capabilities
  "Whether an Enclosure's cap is kernel-enforced is read only from its driver's Capabilities, so no Enclosure of a driver that enforces none — a test harness's — is read as capped."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/Capabilities enclosure/platform-enclosure] :kind "guarantee" :source "judged"})

(Claim container-encloses-every-class
  "In nido's runtime the container driver encloses every Enclosure, but for those nido's own test suite opens, which the driver it registers encloses: a Job's is a container of its own; a Session's chat Enclosure, `nido work`'s, is the processes carrying its id in the container it was made in — the session's, in `nido shell` — and ending it ends those processes and leaves that container running; a process there whose environment cannot be read and that no ancestor places is named with the end and not ended."
  {:evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container] :kind "guarantee" :source "judged"})

(Claim session-enclosure
  "The agent `nido work` hands a person's terminal to in a Session, started inside it since the verb cannot be moved, runs in an Enclosure owned by the Session and recorded on it, opened as the first chat of any session on it starts after its latest down, shared by every chat they start until the next — each running in its own session's container, and ended with that container when its session stops while another is up — and ended by the reconciler once a down of the Session is committed; a chat the dashboard speaks to runs in a container of its own instead [a-chats-agent-runs-beside-no-secret], which the stop of its own session removes, and no other's. Either is metered from the conversations it records on the Session, or on the operator where it is none's — and, for a terminal Codex, which names its conversation only once it runs, from its interactive rollouts in the Session's directories — and is never a Job."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/platform-enclosure enclosure/Enclosure] :kind "guarantee" :source "judged"})

(Claim history-folds
  "Events committed under the earlier turn and run vocabulary reach today's state only through the release that migrated them into the log — a unit's events as a UnitOfWork's facts, a turn's runs as a Job's Attempts — and core-store folds that log, refuses to open a store whose history no release migrated, and never rewrites its history, but for the paths an import changes in the store of a clutch it carried from another machine [one-store-per-workstream]."
  {:evidence "round" :owner store/core-store :reads [store/core-store store/open-reader] :kind "guarantee" :source "judged"})

(Claim factory-vocabulary
  "The core's commands, events, store and API name Job, Attempt, Recipe and UnitOfWork; neither Run nor Turn names a core entity."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain domain/decide domain/evolve] :kind "guarantee" :source "judged"})

(Claim spawn-law-on-main
  "After this change lands, and once the fukan the mothership's :fukan alias resolves to attributes :spawn as [spawn-classified] states, `bb nido:design:check` is run on main with the job-launch SpawnSeam law in force and whether it passes is recorded on this workstream; it is checked after landing and is not a condition of the landing."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim a-one-shot-call-is-metered-however-it-ends
  "launch! ends the Job of an Attempt it started with that Attempt's meter, whatever throws once it ran: the tokens and the conversation of the output it had read, or else of what the Attempt's launcher kept, and the Enclosure's usage the launcher kept — empty where nothing of it is known, never absent."
  {:evidence "test" :owner agent/launch! :reads [agent/launch!] :kind "guarantee" :source "judged"})

(Claim every-attempt-is-metered
  "An Attempt's meter — its tokens, by model and kind, under the conversation it recorded (else under <job>/<n>), and its Enclosure's usage — is a fact of its end, which whoever ends its Job reports with it, one that threw after its Attempt ran included [a-one-shot-call-is-metered-however-it-ends]. Its tokens are read when its end is reported, from that conversation's transcript on the host, counting each message once, as the :agents pass counts it, from the Attempt's committed start on, so a later Attempt resuming the conversation counts only its own messages and an Attempt whose Launcher died is metered from what its conversation wrote; the tokens its executor read stand only where that transcript cannot say what the Attempt spent: the host holds none of it — it named no conversation, or ran where the host cannot read it — or the one it holds does not read whole, whose part is never taken for the count, or an Attempt after its Job's first has no recorded start to count from. That meter is kept on its Job whatever the Job's state: a Job's AccountingRow folds every Attempt's meter, not only the last; and an Attempt whose end is reported after its Job's row was folded — a Job its owner's end cancelled, whose outcome is then refused — is still metered, and amends that one row (:job-metered) in the store and the in-process core alike, so a row is never short of what a late Attempt spent and never written twice. An Attempt is metered once because core-writer and the in-process core take a report that carries a meter only under that Attempt's own command key, outcome/<stream>/<job>/<attempt>, refusing it under any other, and decide a key at most once [commands-are-keyed]: a second report of that end adds no meter, a retired Job's among them, whose Attempts its stream no longer holds to compare with."
  {:evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim operator-day-row
  "The operator chat, which is neither a Job nor a Session, is accounted at most one AccountingRow per finished UTC day: the collector's :operator-days pass, hourly, reads each Claude conversation its clutch's chats recorded on its operator, as it ran in its clutch's operator directory that day, off its transcripts and commits that day's row as one keyed command, which the core refuses for a day not yet over or one already accounted. It looks back seven days, so a day no pass could account within them has no row."
  {:evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim status-agrees-with-machine
  "A Job's :status and its JobState machine agree on whether it has ended in every committed state: core-domain's violations name a Job where they disagree, so a machine transition core-job refused is visible, not silent, to the store's generated-sequence test, which commits generated commands — the Job machine's own moves among them — through the log and finds no such violation in any committed state."
  {:evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim bounded-call-in-caller-enclosure
  "A bounded call refuses to run without a deadline, runs inside its caller's Enclosure — in none only for one made by a process that has declared it runs where no Enclosure can hold it: the desk on a machine that holds no clutch [desk-owned-by-its-lifetime]; on a host, outside the runtime, the build of the runtime's images, the replacement of a clutch's gates, and the host's retire with its preflight and its carrying of credentials; and a gate, which reaches no core — refuses, as :unenclosed, to run anywhere else in none, and is ended at its deadline: its process, its process group and every descendant observed of it but those in another Enclosure than the call's, which are that one's to end. A process whose place cannot be read is left alone and named, and decides nothing of the others; where none can be read, those outside its group are left, since an unread membership never widens what is ended. Membership is read by the marker each process carries, and of one that carries none, its environment cleared, by its nearest living ancestor's; named here as the limit: one whose every marked ancestor has ended by then is ended as the call's. What a process starts past itself in the operator Enclosure is told from what it calls there, so a deadline above it leaves it. A Job's processes are in a container of their own, which nothing here reaches. The descendants are sampled about every 250 ms while the call runs, so one that leaves the group and is orphaned between two samples can outlive the deadline; ending the call's Enclosure, its container, is what reaches whatever of its own outlives it."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim relative-program-checked-where-it-runs
  "A bounded call looks for a program named by a relative path in the directory it will run in — the one named for it, else its caller's start directory, else the person's home directory [started-in-an-existing-directory] — so a program the call would start is never refused as missing for being looked for elsewhere."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim spawn-classified
  "After fukan PR #53 merges and the person moves the fukan pin onto it — both the person's to do, and neither a condition of this landing — fukan's effect classifier attributes :spawn to every babashka.process function that starts a process, to clojure.java.shell, to ProcessBuilder construction and to Runtime.exec, and a fixture shows the job-launch law naming an offender of each of those four kinds outside the seam; it is checked then, and until then the job-launch law reads only what the pinned fukan attributes."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim jobs-by-type
  "Every kind of work whose concurrent starts make the host's memory spikes — agent judges, fukan checks, test suites, the build and refresh steps of a project's declared services, landings and the core's own agent work — runs, where nido starts it, as Jobs of a named JobType and is never made as a bounded call, a short command such as a jj, git, gh, psql or sysctl call. What a session's own services and shells start in the session's container is no Job: what waits for the machine's admission is the session's bring-up, and a project's command run through nido that declares its memory waits for that memory. Of the rest nido starts as no Job, what takes much memory runs one at a time in a clutch or waits for the machine's admission as itself: an upgrade runs in the one upgrader container a clutch has; the build of the release image an upgrade goes onto, whichever container of the clutch makes it, waits for that admission, as the making of the board's data after it does, each for a request of 6 GiB, which for the build nobody has measured, and gives it back as it ends; the image of a service declared with a build is made, from what its steps' Job left, one at a time in a clutch; a project's session image is built by the bring-up that first needs it, once admitted, or, where none has yet, by the refresh a person asks for, once admitted as that bring-up would be; a dashboard preview waits [a-preview-is-admitted], and so does the bring-up a Session's verb makes. A chat's agent, a session's or the operator's, waits for that admission too, as an agent run [agent-launches-take-leases], in a container of its own under a memory cap. What a person's setup, adopt or import of a clutch starts is that one verb's, before the clutch's core admits anything. A release image a person builds by hand on the runtime's host, by the image build verb or as they replace the gates, is that person's own command outside the runtime, which nido does not start and no admission holds. A bounded call is no Job because a Job waiting on its own call would deadlock behind other Jobs."
  {:evidence "round" :owner job/core-job :reads [job/JobType job/Job job/core-job] :kind "guarantee" :source "judged"})

(Claim session-row
  "When a down of a Session is committed [service-launch-unawaited], that down yields exactly one AccountingRow, folded at that commit, of type :session and owned by the Session, carrying the tokens its chats spent since the down before — those of every session it carried since then, one stopped while another was up among them. Where one of those transcripts could not be read the row carries the tokens of the others and says, as its :unread, why; a line of one that does not parse, or its last while unfinished, is left out unsaid. A session stopped while the Session goes on for another commits no down of the Session, and no row. A service Job opened under the Session is accounted on its own row; what a service in the session's container uses is on none."
  {:evidence "round" :owner job/core-job :reads [job/session-row job/AccountingRow] :kind "guarantee" :source "judged"})

(Claim exclusive-not-capacity
  "One recovery per cause and the merge lane's one landing at a time are clutch-scope Resources of the catalogue, each of capacity one, the first named per cause by the recovery trigger and the second by a landing [every-landing-requests-the-merge-lane]; an exclusive is held by the Job it is granted to and released when that Job is Held or terminal, so a workstream none of whose Jobs runs — one waiting on the person, on a landing or on its own queue — holds none of them and keeps no other work waiting; a Job waiting on one is Starved, never refused. The repair of a phoned-home nido defect requests none: repairs run side by side, and only their landings are one at a time."
  {:evidence "round" :owner job/core-job :reads [job/Resource job/exclusive job/fits?] :kind "guarantee" :source "judged"})

(Claim every-landing-requests-the-merge-lane
  "Every :landing Job the core opens requests the merge lane, whoever its Owner is and whichever command opens it."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain domain/decide] :kind "guarantee" :source "judged"})

(Claim service-job-is-no-landing
  "decide refuses to open a session's service Job of the JobType :landing."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim exclusive-not-capacity-store-uniqueness
  "One active Job per UnitOfWork — save that Jobs never admitted may wait beside a rebase of their unit: the unit's first beside the Job started as the rebase the unit owes, and beside the core's rebase Job any one such Job, or that first Job and that rebase Job together while neither was admitted, and beside a step of the unit's queued landing the same Jobs [canvas.claims.landing-queue/landing-goes-before-a-waiting-turn] — and one running Dispose Job per workstream are core-store's uniqueness constraints on one aggregate's own Jobs, not capacity gates, so a second is refused at commit, never Starved."
  {:evidence "round" :owner store/core-store :reads [store/core-store store/commit!] :kind "guarantee" :source "judged"})

(Claim legacy-names-upcast
  "One upcasting table, kept as data outside src/nido/core (legacy-names.edn) and the only place naming the event kinds, stream keys and projection tables that once named a turn or a run, is what the release that carried the old store onto the core's log applied to each stored event, so the log holds only Job, Attempt and UnitOfWork events and no stored event was rewritten in place. Today's core-store reads only the table's stream prefixes: a stream key asked for under a legacy prefix (a run stream's, read as a UnitOfWork's with no workstream) reads as the same key under the new one, as core-turn reads a Job's directory made before the change."
  {:evidence "round" :owner store/core-store :reads [store/core-store store/open-reader] :kind "guarantee" :source "judged"})

(Claim operator-enclosure
  "On a machine that holds a clutch, what the factory starts or calls outside any Job's or Session's Enclosure — a bounded call the core, intake, dashboard or a person's verb makes (the desk among them), a process one of them starts through start-owned!, an upgrade's rebuild or decode — runs in its clutch's operator Enclosure where it is started, owned by the :operator Owner that clutch's core store records when it is first opened. In nido's runtime that Enclosure is the container the starting process itself runs in, so there is one for each container a service or a verb runs in, every one of them that one Owner's: wherever a claim says a clutch's operator Enclosure, it is the one of the container spoken of. Its members are the processes of that container, the service's or the verb's own among them, which is there because the container runs it and is placed by no launch: the core, the intake and the dashboard each run in a container of their own, and a verb in the one made for it or the one it was typed in [ranks-order-the-host-oom]. What is started there is charged to that container's memory and ends at the latest when the container stops. Asked to end an operator Enclosure, its driver refuses: no launch, call or reconciler pass ends one. A call's deadline ends what is that call's [bounded-call-in-caller-enclosure], never the process that made the call, a service's own among them, and a process started past its starter carries an id of its own there, by which such an end leaves it. A verb admitted as its process starts — any verb bb.edn declares neither light nor :self, and a :self verb (nido:session:provision) when it brings something up — being an allocation of its own there, its own process in that container [admission-at-process-entry] [nested-work-runs-on-its-allocation], is still no Enclosure of its own; the verb a person types to set up a clutch is exempt from that Owner while no operator is recorded, its calls and the store-opening process it starts running in the operator Enclosure it names, and once the store has recorded it every later call and start is owned as above; on a machine that holds no clutch the desk runs in no Enclosure [desk-owned-by-its-lifetime]."
  {:evidence "round" :owner launch/platform-launch :reads [launch/operator-enclosure launch/start-owned! launch/call!] :kind "guarantee" :source "judged"})

(Claim budget-counts-admitted-time
  "A Job's :budget runs only while the Job is admitted — from the commit time of each event admitting it to that of the event that Holds it, hands its admission back or ends it, summed — so time it spends Pending, Starved or Held spends none of it; that wait is bounded only by a schedule-to-start its JobType declares, and is recorded as queue-ms, starved-ms and held-ms on its AccountingRow. A Job is admitted no earlier than the commit that opens it under its Owner — in that same commit for a Session's service Job, for every client Job of an in-process core, which runs no dispatcher, and for a Job that requests no resource, as the core's own rebase of a unit does; after it otherwise — and an Attempt's start-to-close counts from the Attempt's start, committed through the recorder port before its process begins; a core or launcher that restarts arms each clock again from those committed times, and neither the budget nor start-to-close is counted from a launcher's own reading of the time or from a process's output; a heartbeat counts from the process's last output, or from its start before any."
  {:evidence "round" :owner job/core-job :reads [job/core-job job/Timeouts] :kind "guarantee" :source "judged"})

(Claim service-launch-unawaited
  "The reconciler ends a session service Job from committed state [reap-converges]: on the pass that finds a down of its Session committed since the Job was opened — a down being an event committed on the Session's :session Owner, without ending that Owner, before any of the Session's service processes is stopped — it ends the Enclosure, whether or not a listing showed it live, and, once end! has answered it ended, commits the Job :succeeded; while no such down is committed, on a pass whose reading of its Enclosure's members answers none it commits the Job :failed with the exit exit-of reads, or, where no exit was kept, with none once the service's start grace has passed and its wrapper no longer runs."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/core-reconcile] :kind "guarantee" :source "judged"})

(Claim service-launch-unawaited-row
  "A session service Job's one AccountingRow is folded when its terminal event is committed, from what its Enclosure's samples measured."
  {:evidence "round" :owner job/core-job :reads [job/AccountingRow job/accounting-row] :kind "guarantee" :source "judged"})

(Claim kept-verb-outlives-starter
  "A landing the dashboard starts outside nido's runtime is started by platform-kept-run through platform-launch's start-owned! in its clutch's operator Enclosure, ending with that Enclosure rather than its starter, its output kept in the file the dashboard names, so it lives until it exits, is killed or that Enclosure is ended, whatever becomes of the dashboard or the core. A line with its exit code follows its output there however it ended but by SIGKILL, which leaves none; one that could not be started has why and an exit of -1. Inside the runtime such a landing is a :publish Job, which opens the :landing Job of its gate [published-landing-outlives-its-dashboard], and a core update runs in the clutch's upgrader container [update-reported-after-the-restart]."
  {:evidence "round" :owner kept-run/platform-kept-run :reads [kept-run/platform-kept-run kept-run/start! kept-run/outcome] :kind "guarantee" :source "judged"})

(Claim kept-verb-outlives-starter-landing-job-launcher
  "A landing Job that a kept landing opens through job-client has the landing's own process as its Launcher, so the dashboard's end does not end that Job."
  {:evidence "round" :owner launch/platform-launch :reads [launch/launcher launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime
  "On a machine that holds no clutch, every process the desk starts — itself or through an Effect it performs there — is owned by the desk process's lifetime and nothing records its owner: one that lives on is started through platform-launch's start-tethered!, ending with the desk as the desk's ssh connection ends today [desk-connection-ends-with-desk]; any other is a bounded call under a deadline in no Enclosure; and no ownership store, clutch or core is set up on that machine for the desk. A terminal tab the desk asks the person's terminal application to open, with whatever runs in it, is that application's and the person's, started by neither the desk nor nido, and outlives the desk as any tab they opened would."
  {:evidence "round" :owner desk/platform-desk :reads [desk/platform-desk desk/perform! desk/Effect] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime-on-a-clutch-machine
  "A machine holds a clutch, for the desk, only inside nido's runtime with its clutch resolving; there the desk starts nothing through start-tethered! and starts its connection through platform-launch's start-owned! in its clutch's operator Enclosure [operator-enclosure], ending with the desk. The person's machine holds none, whatever home or clutches.edn it kept from before the cutover, so a desk there runs as desk-owned-by-its-lifetime says."
  {:evidence "round" :owner desk/platform-desk :reads [desk/platform-desk] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime-tethered-start
  "start-tethered! asks no recorder port, places what it starts in no Enclosure, starts it as the leader of a process group of its own, and ends that group — SIGTERM, then SIGKILL after five seconds — when its starter ends while the process still runs. A descendant that left the group, or one still running after the process itself exited, is not reached: no Enclosure holds them, which is why only a process that starts no such descendant, as the desk's ssh connection does not, is started this way."
  {:evidence "round" :owner launch/platform-launch :reads [launch/start-tethered! launch/Tethered] :kind "guarantee" :source "judged"})

(Claim reap-converges
  "A reconciler pass, cut short only where the core stops or a call of it throws, which commits nothing of what it was at, completes only once every live or members reading it makes has answered and every end! it makes has answered :ended true: a reading answered Unavailable, or an end not confirmed, is made again within that pass, never read as an empty Enclosure or an ended one, and until it is answered the pass commits no terminal state and removes no on-disk state that rests on it; the next pass starts only once this one completes. The exception is an Enclosure whose id no driver of this process made, a systemd scope or a process group in a store kept from before the runtime: no host driver is there to answer for it and nothing here could reach what it held, so it is read as ended and empty, and the Job recorded in it is settled as lost. The Enclosures a pass ends are those [owner-ends-enclosure-ends] names, that of an Attempt whose Launcher is gone, before its Job is recorded ended, every one a Session's service Job holds that was opened before a down of that Session the pass finds committed, every one the Jobs of a Session hold whose session it is about to remove, and every chat one the pass's live reading lists that was opened before such a down [session-enclosure]; a chat one it does not list is read by its members and ended while it holds any, until one reading finds none or an end made of it is answered :ended true, as its driver answers once no member is left, after which this core asks of it no more."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/start reconcile/gone-when-retired] :kind "guarantee" :source "judged"})
