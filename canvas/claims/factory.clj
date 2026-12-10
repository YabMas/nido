(ns canvas.claims.factory
  "The claims the factory design (ws-20261205-0d3cbd) commits nido to: one Job primitive, owned
   before it exists, admitted against one resource catalogue, placed in an Enclosure, metered into
   one AccountingRow and reaped when its owner ends; the one process seam.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.admission :as admission]
            [canvas.coordinator.agent :as agent]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.platform.enclosure :as enclosure]
            [canvas.core.job :as job]
            [canvas.platform.launch :as launch]
            [canvas.coordinator.view.machine :as machine]
            [canvas.review.passes :as passes]
            [canvas.review.record :as review-record]
            [canvas.tasks.nido-review :as nido-review]
            [canvas.core.reconcile :as reconcile]
            [canvas.core.turn :as turn]
            [canvas.metrology.sample :as sample]
            [canvas.session.service :as service]
            [canvas.coordinator.view.spend :as spend]
            [canvas.core.store :as store]
            [canvas.platform.kept-run :as kept-run]
            [canvas.platform.desk :as desk]
            [canvas.coordinator.record.triggers :as triggers]
            [canvas.coordinator.record.workstream :as record-ws]))

(Claim one-spawn-seam
  "Only nido.platform.launch starts an operating-system process; every other namespace that needs one has it started through it, whoever owns the process and whatever ends it — a Job's Attempt, an owned process, a bounded call or the desk's tethered process [desk-owned-by-its-lifetime] — and the SpawnSeam law job-launch is the only seam declared."
  {:about [launch/platform-launch] :evidence "law" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "computed"})

(Claim owned-before-it-exists
  "No process nido starts for a Job or an Enclosure starts until the launcher's recorder port has answered that its Owner is durable in the core store; a launch the core refused, or could not be reached for, is refused, never run unrecorded. Exempt by name: the command a person types to set up a clutch, which nido does not start and which may run before that clutch's store exists; and, on a machine that holds no clutch only, every process the desk starts [desk-owned-by-its-lifetime]."
  {:about [launch/platform-launch job/core-job job/Owner] :evidence "round" :reads [launch/platform-launch job/core-job job/Owner] :kind "guarantee" :source "judged"})

(Claim one-terminal-row
  "Every Job reaches exactly one terminal state and yields exactly one AccountingRow, including a Job whose process was killed or, for any Job but a session service's, whose launcher died, which the reconciler moves to a terminal state on its next pass; a session service's Job is bound to its Session instead and ends when the Session goes down."
  {:about [job/core-job job/AccountingRow reconcile/core-reconcile] :evidence "round" :reads [job/core-job job/AccountingRow reconcile/core-reconcile] :kind "guarantee" :source "judged"})

(Claim owner-ends-enclosure-ends
  "On every reconciler pass, and at core start, every live Enclosure whose Owner is terminal or no longer exists is ended through its driver, whatever the driver."
  {:about [reconcile/core-reconcile enclosure/platform-enclosure] :evidence "round" :reads [reconcile/core-reconcile enclosure/platform-enclosure] :kind "guarantee" :source "judged"})

(Claim owner-ends-state-ends
  "The sessions a workstream's or a UnitOfWork's units hold — each one's worktree, session home and database clone — are removed by the first reconciler pass that finds that Owner ended (a workstream closed or discarded, a UnitOfWork over) with every Job of it ended and every Enclosure its Attempts ran in confirmed not live, through a removal port the core's composition root supplies over the session verb's destroy; each removal is recorded as a provisioning attempt before it is made and its outcome after, so a removal done is never made again, one a kill cut short is made again, and no other component destroys such a session. A Session Owner is never terminal — its downs stop it — so its session is removed only by a person's destroy; an Owner whose stream no longer exists, and test homes, which no Owner records, are outside this claim."
  {:about [reconcile/core-reconcile job/Owner] :evidence "round" :reads [reconcile/core-reconcile job/Owner] :kind "guarantee" :source "judged"})

(Claim one-job-machine
  "Every Job type moves through the one JobState machine, in which Held (waiting on the person), Starved (waiting on capacity) and Aborted (a budget, deadline or heartbeat ran out) are distinct states, and a terminal Job never leaves its state."
  {:about [job/core-job job/JobState] :evidence "round" :reads [job/core-job job/JobState] :kind "guarantee" :source "judged"})

(Claim held-releases-execution
  "A Held Job holds no execution resource — no memory, WIP or in-flight count — and keeps its Enclosure's environment, so its next Attempt resumes where it stopped."
  {:about [job/core-job] :evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim whole-request-admission
  "A Job leaves Starved only when every one of its Requests fits at once; capacity gates are resources of one catalogue — machine-scope ones (memory, CPU, the test slot) held through Platform's cross-process mechanisms because several clutches share a machine, clutch-scope ones (pipeline WIP, a trigger's in-flight count, the catalogue's exclusives, conductor wakes, PG connections, the review claim) counted by the core; a Job is admitted on all of its Requests or on none, its memory and its CPU asked of the machine's gate as one start, decided at once, and only once every count fits."
  {:about [job/core-job buffer/core-buffer admission/platform-admission] :evidence "round" :reads [job/core-job buffer/core-buffer admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim measured-admission-costs
  "core-job's measured-request answers a JobType's memory Request as the 95th-percentile peak its AccountingRows measured over the last fourteen days once at least five rows measured one, and the static cost table's figure before that. The dispatcher does not ask it yet: every agent Job requests memory-request, the memory gate's static figure for its kind — a seam spun out as FU-1022. core-job's cpu-request answers a JobType's CPU Request as its static figure raised to the 95th-percentile CPU peak its rows measured over the last fourteen days once at least five measured one, never lowered by them; every Job requests its JobType's static figure, or the figure its opener declared, and the core's machine port raises an undeclared one to the measured figure, read at most once every ten minutes, as it asks the gate."
  {:about [job/core-job admission/platform-admission] :evidence "round" :reads [job/core-job admission/platform-admission] :kind "guarantee" :source "judged"})

(Claim cpu-admission
  "Every Job requests CPU in centicores, held on the machine's gate with its memory. A start not nested in a live lease is admitted only while the larger of what the live leases reserve and the host's 1-minute load average, plus its request clamped to the capacity — the host's cores less one — fits that capacity, or while no live lease reserves CPU; a start nested in a live lease draws on its parent's unspent CPU first, and what it asks beyond that is admitted at once when it is nothing, else while the load — and the excesses admitted in the last minute — leave room for it, never judged on reservations, or while no lease admitted with an excess is live; once admitted, it reserves like any lease. A start requesting no CPU is never held on it. Inside one clutch, once the gate refused a Job requesting CPU in a dispatch pass, no younger Job requesting CPU that is not nested is asked of it in that pass. On macOS a Job's process runs under `nice -n 10`, never macOS's background policy."
  {:about [admission/platform-admission buffer/core-buffer job/core-job] :evidence "round" :reads [admission/platform-admission buffer/core-buffer job/core-job] :kind "guarantee" :source "judged"})

(Claim tokens-metered-only
  "Tokens are recorded on every AccountingRow and never requested: no admission, dispatch or abort decision reads a token count."
  {:about [job/core-job job/AccountingRow] :evidence "round" :reads [job/core-job job/AccountingRow] :kind "guarantee" :source "judged"})

(Claim trigger-budget-bounds-jobs
  "A trigger's :limits :budget is the :budget Timeout of every Job its fire starts to do its work — every one but the service Jobs of a Session it brings up — so such a Job is Aborted once it has been admitted for that long."
  {:about [triggers/record-triggers job/Timeouts] :evidence "round" :reads [triggers/record-triggers job/Timeouts] :kind "guarantee" :source "judged"})

(Claim max-in-flight-at-dispatch
  "A trigger's :max-in-flight is the capacity of that trigger's in-flight resource, a unit of which the UnitOfWork a fire opens holds from its first Job's admission until that UnitOfWork ends, except while its active Job is Held, when the unit is released and taken again as that Job resumes, Starved where none is free; so for every trigger a fire past the cap is Starved at dispatch and kept waiting, never turned away, and the trigger's waiting fires are admitted without being fired again, in the order they arrived, as units of its in-flight resource free."
  {:about [triggers/record-triggers buffer/core-buffer] :evidence "round" :reads [triggers/record-triggers buffer/core-buffer] :kind "guarantee" :source "judged"})

(Claim judges-are-child-jobs
  "A review loop runs as a Job — the Job that started it, or, for a review a person runs by hand in no Job, a review Job its verb opens through job-client under the Owner it names and runs the loop as that Job's Attempt — and its judges, wardens, fixers and amenders are Jobs owned by that review's own Job, so the core admits, counts, accounts for and reaps them like any other Job."
  {:about [passes/review-launch passes/review-stages review-record/review-record passes/review-verdict nido-review/nido-review agent/coordinator-agent] :evidence "round" :reads [passes/review-launch passes/review-stages review-record/review-record passes/review-verdict nido-review/nido-review agent/coordinator-agent] :kind "guarantee" :source "judged"})

(Claim host-protections-kept
  "The host protections the landed claims in canvas/claims/core_oom.clj and canvas/claims/run_scopes.clj state hold over the Enclosure and its drivers rather than over a core run and platform-process placement, kernel-enforced only where the systemd driver encloses [darwin-is-honest]; of them, a run's owner read back from its scope's name and a detached service outliving its run's cancel are retired. A Job's Attempt is an allocation of its own in an Enclosure of its own, even when the Job is opened from inside another Job's allocation, and a helper process it starts runs in that Enclosure [nested-work-runs-on-its-allocation]."
  {:about [enclosure/platform-enclosure enclosure/enclosure-systemd enclosure/enclosure-darwin] :evidence "round" :reads [enclosure/platform-enclosure enclosure/enclosure-systemd enclosure/enclosure-darwin] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read
  "Spend and Machine are read models over the core's AccountingRows — one per Job that ended, one per Session down and one per operator day — read through record-accounting: no owner, role, stage, trigger or token figure is joined from a conversation series, a ledger, a loop's launch records or a unit's name. A row carries what was only knowable when it was folded — its owner chain, each conversation's tokens, the Enclosure each Attempt ran in, the trigger a UnitOfWork was fired by, the review loop, round, role and attempt a loop's Job was opened as — and the reader derives the rest: the project from the stream's key read in today's form, a review loop's terminal status from that loop's stream at read time. An Enclosure's id is the unit name metrology records its usage under, so metrology still measures named units and knows no work."
  {:about [spend/view-spend machine/view-machine sample/metrology-sample] :evidence "round" :reads [spend/view-spend machine/view-machine sample/metrology-sample] :kind "guarantee" :source "judged"})

(Claim darwin-is-honest
  "The macOS driver reports its enforcement as :watchdog and its membership as :reconstructed, and nothing reads a macOS Enclosure's cap as kernel-enforced."
  {:about [enclosure/enclosure-darwin enclosure/Capabilities] :evidence "round" :reads [enclosure/enclosure-darwin enclosure/Capabilities] :kind "guarantee" :source "judged"})

(Claim container-is-opt-in
  "A Job runs under the container driver only when its JobType lists it, and a Session's Enclosure never does."
  {:about [enclosure/enclosure-container job/JobType] :evidence "round" :reads [enclosure/enclosure-container job/JobType] :kind "guarantee" :source "judged"})

(Claim session-enclosure
  "A person's chat in a Session — one the dashboard speaks to over ACP, or the agent `nido work` hands a terminal to, started inside it since the verb cannot be moved — runs in an Enclosure owned by the Session and recorded on it, opened as the chat first starts after the Session is brought up and ended by the reconciler once a down of the Session is committed; the chat is metered from the conversations it records on the Session and is never a Job."
  {:about [enclosure/platform-enclosure job/Owner] :evidence "round" :reads [enclosure/platform-enclosure job/Owner] :kind "guarantee" :source "judged"})

(Claim service-jobs
  "Each service a Session declares that starts a program of its own runs as its own Job of a service JobType, owned by the Session, its Attempt started through job-launch in an Enclosure of its own; it carries no :budget, is bound by no trigger's budget, and runs until the Session goes down, which ends it :succeeded, and its process exiting while the Session is up ends it :failed; a service that starts no program of its own — a generated config file, a form run in another service's REPL, its Session's database in a project-wide cluster Sessions share, the shared cluster or the test cluster, which is the project's and no Session's even when that Session's bring-up starts it — is set up by the Session's bring-up and is no Job of its own."
  {:about [job/JobType job/Owner service/session-service] :evidence "round" :reads [job/JobType job/Owner service/session-service] :kind "guarantee" :source "judged"})

(Claim history-folds
  "Events committed before this change fold into the new state — a unit's events as a UnitOfWork's, a turn's runs as a Job's Attempts — and the store's history is never rewritten."
  {:about [domain/core-domain store/core-store] :evidence "round" :reads [domain/core-domain store/core-store] :kind "guarantee" :source "judged"})

(Claim factory-vocabulary
  "The core's commands, events, store and API name Job, Attempt, Recipe, Pipeline and UnitOfWork; neither Run nor Turn names a core entity."
  {:about [domain/core-domain job/core-job] :evidence "round" :reads [domain/core-domain job/core-job] :kind "guarantee" :source "judged"})

(Claim spawn-law-on-main
  "After this change lands, and once the fukan the mothership's :fukan alias resolves to attributes :spawn as [spawn-classified] states, `bb nido:design:check` is run on main with the job-launch SpawnSeam law in force and whether it passes is recorded on this workstream; it is checked after landing and is not a condition of the landing."
  {:about [launch/platform-launch] :evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim killed-job-accounted
  "A test kills a running Job's process and shows that Job reach a terminal state with exactly one AccountingRow."
  {:about [job/core-job reconcile/core-reconcile] :evidence "round" :reads [job/core-job reconcile/core-reconcile] :kind "guarantee" :source "judged"})

(Claim trigger-limits-tested
  "One test shows a Job started by a trigger's fire Aborted when the trigger's :budget runs out, another shows at least two fires past a trigger's :max-in-flight Starved at dispatch and then started, neither fired again, in the order they arrived as running fires of that trigger end and free units one at a time, and no docstring under src/ cites runs/in-progress-count-by-trigger."
  {:about [triggers/record-triggers buffer/core-buffer] :evidence "round" :reads [triggers/record-triggers buffer/core-buffer] :kind "guarantee" :source "judged"})

(Claim sigkill-leaves-nothing
  "After this change lands, a scripted check, run by the person on this Mac and on the Linux devbox, SIGKILLs the core and, separately, the dashboard while Jobs they started, a Session's service Jobs and a landing started through start-owned! run, and once the reconciler's next pass has run asserts both halves: no process whose Owner is gone is alive [owner-ends-enclosure-ends], and every process whose Owner is still alive is — a Session's service Jobs while the Session is up [service-launch-unawaited], a landing or core update started through start-owned! in the operator Enclosure [kept-verb-outlives-starter]; its result on each machine is recorded on this workstream, and it is not a condition of the landing."
  {:about [reconcile/core-reconcile enclosure/platform-enclosure] :evidence "round" :reads [reconcile/core-reconcile enclosure/platform-enclosure] :kind "guarantee" :source "judged"})

(Claim every-attempt-is-metered
  "An Attempt's meter — its tokens, by model and kind, under the conversation it recorded (else under <job>/<n>), and its Enclosure's usage — is a fact of its end. Its tokens are read when its end is reported, from that conversation's transcript on the host, counting each message once, as the :agents pass counts it, from the Attempt's committed start on, so a later Attempt resuming the conversation counts only its own messages and an Attempt whose Launcher died is metered from what its conversation wrote; only where the host holds no transcript of it — it named no conversation, or ran where the host cannot read it — do the tokens its executor read stand. That meter is kept on its Job whatever the Job's state: a Job's AccountingRow folds every Attempt's meter, not only the last; and an Attempt whose end is reported after its Job's row was folded — a Job its owner's end cancelled, whose outcome is then refused — is still metered once, and amends that one row (:job-metered) in the store and the in-process core alike, so a row is never short of what a late Attempt spent and never written twice."
  {:about [job/core-job] :evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim operator-day-row
  "The operator chat, which is neither a Job nor a Session, is accounted one AccountingRow per finished UTC day: the collector's :operator-days pass, hourly, reads each conversation the chats run in its clutch's operator Enclosure recorded on its operator, as it ran in its clutch's operator directory that day, off its transcripts and commits that day's row as one keyed command, which the core refuses for a day not yet over or one already accounted; it looks back seven days."
  {:about [job/core-job] :evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim status-agrees-with-machine
  "A Job's :status and its JobState machine agree on whether it has ended in every committed state: core-domain's violations name a Job where they disagree, so a machine transition core-job refused is visible to the generated-sequence test and to the store's verify rather than silent."
  {:about [job/core-job] :evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim flow-snapshot-and-lookback
  "Before this change lands, a dated snapshot of six figures over the weeks before the landing — cycle time per recipe, hand-off-to-person rate, review rounds, tokens per landed change, orphaned processes and job queue wait — is recorded on this workstream's ledger as a :measurement record, read from the ledger, transcripts and process table rather than from Spend, and a look-back comparing the same figures over the two weeks after the landing is scheduled to run about two weeks after it, its result to be recorded there; the snapshot and the scheduled look-back are conditions of the landing, the look-back's result is not."
  {:about [record-ws/record-workstream] :evidence "round" :owner record-ws/record-workstream :reads [record-ws/record-workstream] :kind "guarantee" :source "judged"})

(Claim container-measured
  "After this change lands, one judge Job and one test-suite Job are each run under the OrbStack container driver and natively, and their wall clock, peak memory and failure modes, with the decision they lead to about which JobTypes the container driver is offered to, are recorded on this workstream; it is not a condition of the landing."
  {:about [enclosure/enclosure-container] :evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container] :kind "guarantee" :source "judged"})

(Claim vocabulary-grep
  "A grep over src/nido/core finds no run or turn entity."
  {:about [domain/core-domain job/core-job] :evidence "round" :reads [domain/core-domain job/core-job] :kind "guarantee" :source "judged"})

(Claim bounded-call-in-caller-enclosure
  "A bounded call refuses to run without a deadline, runs inside its caller's Enclosure — in none only for one the desk makes on a machine that holds no clutch [desk-owned-by-its-lifetime], and for the host's one probe of how it encloses, which every Enclosure waits on — refuses, as :unenclosed, to run anywhere else in none, and is ended with every descendant it has at its deadline."
  {:about [launch/platform-launch] :evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim spawn-classified
  "After fukan PR #53 merges and the person moves the fukan pin onto it — both the person's to do, and neither a condition of this landing — fukan's effect classifier attributes :spawn to every babashka.process function that starts a process, to clojure.java.shell, to ProcessBuilder construction and to Runtime.exec, and a fixture shows the job-launch law naming an offender of each of those four kinds outside the seam; it is checked then, and until then the job-launch law reads only what the pinned fukan attributes."
  {:about [launch/platform-launch] :evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim jobs-by-type
  "Agent judges, fukan checks, test suites, session services that start a program of their own, landings and the core's own agent work each run as Jobs of a named JobType; a bounded call is a short command such as a jj, git, gh, psql or sysctl call, and none of those six is made as one. What the queue covers is the work whose concurrent starts make the host's memory spikes; these run unqueued, each once at a time by its nature: a bounded call, which a Job waiting on its own call would deadlock behind other Jobs; the core, intake and dashboard processes [operator-enclosure]; an update's release rebuild and decode, one per landing behind the merge lane; the read-only core a clutch's adopt or import starts; the store-opening process a clutch's setup starts before its core exists; a dashboard preview; and the wrapper process the dashboard starts for a landing, an update or a Session's bring-up, whose own work is queued."
  {:about [job/JobType launch/platform-launch turn/core-turn agent/coordinator-agent] :evidence "round" :reads [job/JobType launch/platform-launch turn/core-turn agent/coordinator-agent] :kind "guarantee" :source "judged"})

(Claim session-row
  "When a down of a Session is committed [service-launch-unawaited], its Enclosure yields exactly one AccountingRow, folded at that commit, of type :session and owned by the Session, carrying what was metered in it — its chat's tokens — while each of its services that starts a program is accounted on its own Job's row."
  {:about [job/core-job job/AccountingRow service/session-service] :evidence "round" :reads [job/core-job job/AccountingRow service/session-service] :kind "guarantee" :source "judged"})

(Claim exclusive-not-capacity
  "The improvement sweep's one slot, one recovery per cause and the merge lane's one landing at a time are clutch-scope resources of the catalogue, each of capacity one: the sweep's slot, which both sweep legs' triggers name, is held by the workstream its Job serves and released only when that workstream closes — for a fire that is a UnitOfWork with no workstream, only when that UnitOfWork is over; a recovery's, which the recovery trigger names per cause, and the merge lane, which every :landing Job requests, are held by the Job; a Job waiting on one is Starved, never refused. The sweep's poll still emits no fire while an improvement attempt is open, because a fire's session is brought up before its Job can request the slot; one active Job per UnitOfWork and one running Dispose Job per workstream are not capacity gates but the core store's uniqueness constraints on one aggregate's own Jobs, so a second is refused, never Starved."
  {:about [job/core-job buffer/core-buffer store/core-store] :evidence "round" :reads [job/core-job buffer/core-buffer store/core-store] :kind "guarantee" :source "judged"})

(Claim legacy-names-upcast
  "The event kinds, stream keys and projection tables that named a turn or a run before this change are named only in one upcasting table kept as data outside src/nido/core, which core-store applies as it reads each stored event, so folding sees only Job, Attempt and UnitOfWork events and no stored event is rewritten; a run stream's events read as those of a UnitOfWork with no workstream, and a review claim's :run-id as the loop it names."
  {:about [store/core-store domain/core-domain] :evidence "round" :reads [store/core-store domain/core-domain] :kind "guarantee" :source "judged"})

(Claim operator-enclosure
  "On a machine that holds a clutch, what the factory starts or calls outside any Job's or Session's Enclosure — a bounded call the core, intake, dashboard or a person's verb makes (the desk among them), a process one of them starts through start-owned!, an upgrade's rebuild or decode, a project-wide Postgres cluster Sessions share — runs in one Enclosure owned by the :operator Owner its clutch's core store records when it is first opened, its clutch's operator Enclosure or, for a project-wide cluster, a :session Enclosure of its own [service-jobs]. The composition-root processes themselves — the core, intake and dashboard services and a verb's own process — are the factory's own and are not placed in it: each stays in the unit its service manager runs it in [core-stop-takes-its-leftovers] [ranks-order-the-host-oom], and what is measured and controlled is what flows through and is driven by them. The verb a person types to set up a clutch is exempt from that Owner and may run before that store exists: while no operator is recorded its calls, and the store-opening process it starts, run in the operator Enclosure it names before that Owner is recorded, and once the store has recorded it, every later call and start is owned as above. On a machine that holds no clutch the desk runs in no Enclosure [desk-owned-by-its-lifetime]."
  {:about [enclosure/platform-enclosure job/Owner launch/platform-launch] :evidence "round" :reads [enclosure/platform-enclosure job/Owner launch/platform-launch] :kind "guarantee" :source "judged"})


(Claim budget-counts-admitted-time
  "A Job's :budget runs only while the Job is admitted — from the commit time of each event admitting it to that of the event that Holds or ends it, summed — so time it spends Pending, Starved or Held spends none of it; that wait is bounded only by a schedule-to-start its JobType declares, and is recorded as queue-ms, starved-ms and held-ms on its AccountingRow. A Job is admitted only after the event opening it under its Owner is committed, and an Attempt's start-to-close counts from the Attempt's start, committed through the recorder port before its process begins; a core or launcher that restarts arms each clock again from those committed times, and no clock is counted from a launcher's own reading of the time or from a process's first output."
  {:about [job/core-job job/Timeouts] :evidence "round" :reads [job/core-job job/Timeouts] :kind "guarantee" :source "judged"})

(Claim service-launch-unawaited
  "start-service! starts a session service Job's Attempt only once that Job is committed under its Session's Owner and admitted and the recorder port has committed the Attempt, in an Enclosure of its own under the exit-keeping wrapper, and returns without awaiting it or arming any clock. The reconciler ends it from committed state [reap-converges]: on the pass that finds a down of its Session committed since the Job was opened it ends the Enclosure, whatever it still holds, and, once end! has answered it ended, commits the Job :succeeded; on a pass whose reading of its Enclosure's members answers none while no such down is committed it commits the Job :failed, its Attempt carrying the exit exit-of reads, or none where the process went without one. The Job's one AccountingRow is folded when that terminal event is committed, from what its Enclosure's samples measured. A Session's down is an event the composition-root program bringing it down commits on the Session's :session Owner through job-client, without ending that Owner, before it stops any of the Session's service processes."
  {:about [launch/platform-launch reconcile/core-reconcile job/AccountingRow] :evidence "round" :reads [launch/platform-launch reconcile/core-reconcile job/AccountingRow] :kind "guarantee" :source "judged"})

(Claim kept-verb-outlives-starter
  "A landing or core update the dashboard starts is started by platform-kept-run through platform-launch's start-owned! in its clutch's operator Enclosure, ending with that Enclosure rather than its starter, its output and exit line kept in the file the dashboard names, so it lives until it exits or that Enclosure is ended, whatever becomes of the dashboard or the core; a landing Job that landing opens through job-client has the landing's own process as its Launcher, so neither the dashboard's end nor a core restart the landing performs ends that Job."
  {:about [kept-run/platform-kept-run launch/platform-launch] :evidence "round" :reads [kept-run/platform-kept-run launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime
  "On a machine that holds no clutch, every process the desk starts — itself or through an effect it performs there — is owned by the desk process's lifetime, and nothing records its owner: one that lives on is started through platform-launch's start-tethered!, which asks no recorder port, places it in no Enclosure and ends it with every process under it when the desk ends, as the desk's ssh connection ends today [desk-connection-ends-with-desk]; any other is a bounded call under a deadline in no Enclosure. start-tethered! has no caller but the desk, which on a machine that holds a clutch starts nothing through it. No ownership store, clutch or core is set up on a machine that holds no clutch for the desk. On a machine that holds a clutch, the desk starts its connection through start-owned! in its clutch's operator Enclosure [operator-enclosure], ending with the desk."
  {:about [desk/platform-desk launch/platform-launch] :evidence "round" :reads [desk/platform-desk launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim reap-converges
  "A reconciler pass completes only once every live or members reading it makes has answered and every end! it makes has answered :ended true: a reading answered Unavailable, or an end not confirmed, is made again within that pass, never read as an empty Enclosure or an ended one, and until it is answered the pass commits no terminal state and removes no on-disk state that rests on it; the next pass starts only once this one completes. The Enclosures a pass ends are every live one whose Owner is terminal or gone, and every one a Session's chat or service Job holds that was opened before a down of that Session the pass finds committed. A test has the Enclosure port answer Unavailable, then end! answer :ended false, and shows the pass commit nothing and remove nothing resting on that Enclosure until the port answers, then end it, commit and complete."
  {:about [reconcile/core-reconcile enclosure/platform-enclosure] :evidence "round" :reads [reconcile/core-reconcile enclosure/platform-enclosure] :kind "guarantee" :source "judged"})
