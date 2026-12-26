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
            [canvas.platform.launch :as launch]
            [canvas.session.service :as service]))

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
  "No process nido starts for a Job or an Enclosure starts until the launcher's recorder port has answered that its Owner is durable in the core store; a launch the core refused, or could not be reached for, is refused, never run unrecorded. An allocation a wrapper makes for itself is bound as the Enclosure its calls are placed in, so each still waits on that answer; only a process already running inside an Enclosure, or inside an allocation, places what it starts there without asking again. Exempt by name: the command a person types to set up a clutch, which nido does not start and which may run before that clutch's store exists; the one call that command makes first, which opens the store and records there the operator Owner every later start of it is answered by; a call the recorder's own answer makes; the probe that learns, once per process, which driver encloses on this host, and so precedes the first Enclosure it makes [no-manager-no-scope]; and, on a machine that holds no clutch only, every process the desk starts [desk-owned-by-its-lifetime]."
  {:evidence "round" :owner launch/platform-launch :reads [launch/start-attempt! launch/start-owned! launch/Recorded] :kind "guarantee" :source "judged"})

(Claim one-terminal-row
  "Every Job reaches exactly one terminal state and yields exactly one AccountingRow, including a Job whose process was killed, whose launcher died or whose admission was given back — it waits again and is admitted under a key of its own, never answered with the admission it gave up; a session service's Job is bound to its Session instead and ends when the Session goes down."
  {:evidence "round" :owner job/core-job :reads [job/AccountingRow job/TerminalState job/accounting-row] :kind "guarantee" :source "judged"})

(Claim one-terminal-row-reconciler-terminates
  "The reconciler moves a Job, any but a session service's, whose launcher died to a terminal state on its next pass, save two. A Job is ended there only once its Enclosure is known to be ended: where a driver that no longer encloses on this host made it, and that driver does not say whether it lives or does not confirm its end, the Job stays as it is, and each later pass asks again [reap-converges]. The other is a conductor's Dispose Job whose Attempt ended :resource-exhausted: that Attempt's end is recorded on the pass, and the Job waits for a later Attempt [an-exhausted-conductor-backs-off]. A Job whose process was killed while its launcher lives is reported ended by that launcher, which awaits it, and a session service's by the reconciler as [service-launch-unawaited] says."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/launcher-alive?] :kind "guarantee" :source "judged"})

(Claim owner-ends-enclosure-ends
  "On every reconciler pass, and at core start, every live Enclosure that an Attempt's record in the core's state names and whose Job has ended is ended through its driver, whatever the driver: the pass asks until the driver confirms the end, or until the core stops, except where the driver that made the Enclosure no longer encloses on this host — that one is asked once in each pass, and an end it does not confirm is asked for again in the next. No such record goes with a workstream: one with a Job still active, or an open unit, is not discarded, one discarded keeps its Jobs' records in the state, and no command drops a stream. The record of a client Job, a Session's service Jobs aside, leaves its stream's state once a hundred later Jobs of that stream that leave it the same way have settled — such client Jobs and the core's own rebases — and a rebase's record does too, whether or not the Job's Enclosure was confirmed ended, and no pass ends that Enclosure after. What a driver cannot see of an Enclosure it cannot end: darwin's finds a process by the tag it carries, or by the process group or the descent it shares with one that carries it. One no record in the state names is left alone: every Enclosure of this clutch's Jobs is recorded before it exists [owned-before-it-exists], so it is another clutch's or no Job's."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/start] :kind "guarantee" :source "judged"})

(Claim owner-ends-state-ends
  "The sessions a workstream's or a UnitOfWork's units hold — each one's worktree, session home and database clone — are removed by the first reconciler pass that finds that Owner ended (a workstream closed or discarded, a UnitOfWork over) with every Job of it ended and every Enclosure its Attempts ran in confirmed not live, and with the session's own Session down, every service Enclosure that Session holds confirmed ended, and every chat one it holds confirmed ended or not listed by that pass's answered live reading, through a removal port the core's composition root supplies over the session verb's destroy. What owes a removal is committed state, which keeps owing it until the removal's outcome is recorded, so a removal done is never made again and one a kill cut short is made again, destroying what is left; a removal under way is claimed in the core's process, so two are never made at once, and no other component destroys such a session. A Session Owner is never terminal — its downs stop it — so its session is removed only by a person's destroy; an Owner whose stream no longer exists, and test homes, which no Owner records, are outside this claim."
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
  "Inside one clutch, once the machine's gate refused a Job requesting CPU in a dispatch pass, no younger Job requesting CPU that is not nested is asked of the gate in that pass."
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
  "The host protections the landed claims in canvas/claims/core_oom.clj and canvas/claims/run_scopes.clj state, other than a run's owner read back from its scope's name and a detached service outliving its run's cancel, hold over the Enclosure and its drivers, kernel-enforced only where the Enclosure's driver reports its enforcement as :kernel, as systemd's does, and the container's where a caller names it, and macOS's does not [darwin-is-honest], a scope a running process was adopted into included: a Job's Attempt is an allocation of its own in an Enclosure of its own, even when the Job is opened from inside another Job's allocation, and a helper process it starts runs in that Enclosure [nested-work-runs-on-its-allocation]."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/platform-enclosure enclosure/Capabilities enclosure/make] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read
  "Spend is a read model over the core's AccountingRows — one per Job that ended, one per Session down and one per operator day — read through record-accounting: it joins no owner, role, stage, trigger or token figure from a conversation series, a ledger, a loop's launch records or a unit's name, takes what a row carries as folded (its owner chain, each conversation's tokens, the Enclosure each Attempt ran in, the trigger a UnitOfWork was fired by, the review loop, round, role and attempt a loop's Job was opened as) and derives the rest itself: the project from the stream's key read in today's form, a review loop's terminal status from that loop's stream at read time."
  {:evidence "round" :owner spend/view-spend :reads [spend/view-spend spend/gather spend/model] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read-at-machine
  "Machine is a read model over the core's AccountingRows — one per Job that ended, one per Session down and one per operator day — read through record-accounting: every owner, role, trigger and token figure it shows of an ended Job, a down or an operator day is what a row carries as folded, never joined from a conversation series, a ledger, a loop's launch records or a unit's name; a measured unit, live or ended, is an Enclosure and no row, and has its owner from the Enclosure the core's state records, never from its name. What it says about a workstream a row names — its title, stage, sessions and landings — is read from that workstream's records, and it derives the rest itself: the project from the stream's key read in today's form, a review loop's terminal status from that loop's stream at read time."
  {:evidence "round" :owner machine/view-machine :reads [machine/view-machine machine/gather machine/model] :kind "guarantee" :source "judged"})

(Claim accounting-is-the-read-metrology-knows-no-work
  "Metrology measures named units and knows no work: an Enclosure's usage is recorded under the Enclosure's id as its unit name."
  {:evidence "round" :owner sample/metrology-sample :reads [sample/metrology-sample sample/enclosure-points] :kind "guarantee" :source "judged"})

(Claim darwin-is-honest
  "The macOS driver reports its enforcement as :watchdog and its membership as :reconstructed."
  {:evidence "round" :owner enclosure/enclosure-darwin :reads [enclosure/enclosure-darwin] :kind "guarantee" :source "judged"})

(Claim darwin-is-honest-cap-read-from-capabilities
  "Whether an Enclosure's cap is kernel-enforced is read only from its driver's Capabilities, so no macOS Enclosure's cap is read as kernel-enforced."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/Capabilities enclosure/platform-enclosure] :kind "guarantee" :source "judged"})

(Claim container-is-opt-in
  "The container driver encloses only an Enclosure whose maker named it: none is given it by default, whatever the host or the Job's type, and none of a Session's is ever given it, since enclosure/make refuses the container driver for a :session Enclosure."
  {:evidence "round" :owner enclosure/enclosure-container :reads [enclosure/enclosure-container] :kind "guarantee" :source "judged"})

(Claim session-enclosure
  "A person's chat in a Session — one the dashboard speaks to over ACP, or the agent `nido work` hands a terminal to, started inside it since the verb cannot be moved — runs in an Enclosure owned by the Session and recorded on it, opened as the chat first starts after the Session is brought up and ended by the reconciler once a down that ends the chat is committed on the Session. Every down ends it but one committed for a restart of the runtime or for a move of the chat's session to another runtime, where its database stays the same: that one says, in the same commit, that the chat runs on, on this Session or on the other runtime's, whose down then ends it; an Enclosure several Sessions recorded is ended once each has had such a down. The chat is never a Job: it is metered from the conversations it records on the Session and, for a terminal Codex, which names its conversation only once it runs, from its interactive rollouts in the Session's directories."
  {:evidence "round" :owner enclosure/platform-enclosure :reads [enclosure/platform-enclosure enclosure/Enclosure] :kind "guarantee" :source "judged"})

(Claim service-jobs
  "Each service a Session declares that starts a program of its own runs as its own Job of a service JobType, owned by the Session, its Attempt started through job-launch in an Enclosure of its own; it carries no :budget, is bound by no trigger's budget, and runs until the Session goes down, which ends it :succeeded, while its process exiting while the Session is up ends it :failed; a service that starts no program of its own — a generated config file, a form run in another service's REPL, its Session's database in a project-wide cluster Sessions share, the shared cluster or the test cluster, which is the project's and no Session's even when that Session's bring-up starts it — is set up by the Session's bring-up and is no Job of its own."
  {:evidence "round" :owner service/session-service :reads [service/session-service service/start-service!] :kind "guarantee" :source "judged"})

(Claim history-folds
  "Events committed under the earlier turn and run vocabulary reach today's state only through the release that migrated them into the log — a unit's events as a UnitOfWork's facts, a turn's runs as a Job's Attempts — and core-store folds that log, refuses to open a store whose history no release migrated, and never rewrites its history."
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
  "The operator chat, which is neither a Job nor a Session, is accounted one AccountingRow per finished UTC day: the collector's :operator-days pass, hourly, reads each conversation the chats run in its clutch's operator Enclosure recorded on its operator, as it ran in its clutch's operator directory that day, off its transcripts and commits that day's row as one keyed command, which the core refuses for a day not yet over or one already accounted; it looks back seven days."
  {:evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim status-agrees-with-machine
  "A Job's :status and its JobState machine agree on whether it has ended in every committed state: core-domain's violations name a Job where they disagree, so a machine transition core-job refused is visible, not silent, to the store's generated-sequence test, which commits generated commands — the Job machine's own moves among them — through the log and finds no such violation in any committed state."
  {:evidence "round" :owner job/core-job :reads [job/core-job] :kind "guarantee" :source "judged"})

(Claim bounded-call-in-caller-enclosure
  "A bounded call refuses to run without a deadline, runs inside its caller's Enclosure — in none only for one the desk makes on a machine that holds no clutch [desk-owned-by-its-lifetime], and for the host's one probe of how it encloses, which every Enclosure made once the launcher has loaded waits on, but one that names the container driver, the only driver a caller may name — refuses, as :unenclosed, to run anywhere else in none, and is ended at its deadline: its process, its process group and every descendant observed of it but those in another Enclosure than the call's, which are that one's to end. Where it cannot be read which Enclosure its descendants are in, those outside its group are left, since an unread membership never widens what is ended. Membership is read by the driver of the call's own Enclosure, the host's where it has none of its own: a descendant in an Enclosure another driver made on that host — the userland one, for a process whose own probe of systemd declined — is not known to be another's and is ended as the call's; named here as the limit. Where the platform's Enclosure is not kernel-enforced (darwin, by watchdog) the descendants are sampled about every 250 ms, so one that leaves the group and is orphaned between two samples can outlive the deadline; ending the call's Enclosure is what reaches whatever of its own outlives it."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim relative-program-checked-where-it-runs
  "A bounded call looks for a program named by a relative path in the directory it will run in — the one named for it, else its caller's start directory, else the person's home directory [started-in-an-existing-directory] — so a program the call would start is never refused as missing for being looked for elsewhere."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim spawn-classified
  "After fukan PR #53 merges and the person moves the fukan pin onto it — both the person's to do, and neither a condition of this landing — fukan's effect classifier attributes :spawn to every babashka.process function that starts a process, to clojure.java.shell, to ProcessBuilder construction and to Runtime.exec, and a fixture shows the job-launch law naming an offender of each of those four kinds outside the seam; it is checked then, and until then the job-launch law reads only what the pinned fukan attributes."
  {:evidence "round" :owner launch/platform-launch :reads [launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim jobs-by-type
  "Every kind of work whose concurrent starts make the host's memory spikes — agent judges, fukan checks, test suites, session services that start a program of their own, landings and the core's own agent work — runs as Jobs of a named JobType and is never made as a bounded call, a short command such as a jj, git, gh, psql or sysctl call. What runs unqueued is work done once at a time by its nature: a bounded call, which a Job waiting on its own call would deadlock behind other Jobs; the core, intake and dashboard processes [operator-enclosure]; an update's release rebuild and decode, one per landing behind the merge lane; the read-only core a clutch's adopt or import starts; the store-opening process a clutch's setup starts before its core exists; a dashboard preview; and the wrapper process the dashboard starts for a landing, an update or a Session's bring-up, whose own work is queued."
  {:evidence "round" :owner job/core-job :reads [job/JobType job/Job job/core-job] :kind "guarantee" :source "judged"})

(Claim session-row
  "When a down of a Session is committed [service-launch-unawaited], its Enclosure yields exactly one AccountingRow, folded at that commit, of type :session and owned by the Session, carrying what was metered in it since the down before — its chat's tokens, those of a chat that came from another Session from when that one accounted for it, so none is on two rows — while each of its services that starts a program is accounted on its own Job's row. One limit: where a move from a Session that stays up was committed on the Session it goes to, but its answer and the look for it after were both lost, the session stays where it was while its chat is metered on the Session it was to move to, and what it spends after a down of that one is on no row until the move is made again."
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
  "On a machine that holds a clutch, what the factory starts or calls outside any Job's or Session's Enclosure — a bounded call the core, intake, dashboard or a person's verb makes (the desk among them), a process one of them starts through start-owned!, an upgrade's rebuild or decode, a project-wide Postgres cluster Sessions share — runs in an Enclosure owned by the :operator Owner its clutch's core store records when it is first opened: its clutch's operator Enclosure; for a project-wide cluster, a :session Enclosure of its own [service-jobs]; and for a verb admitted as its process starts — any verb bb.edn declares neither light nor :self, and a :self verb (nido:session:provision) when it brings something up — the :job Enclosure that verb is moved into as it enters admission, an allocation of its own [admission-at-process-entry] [nested-work-runs-on-its-allocation]; the composition-root processes themselves — the core, intake and dashboard services and a light verb's own process, or a :self verb's when it starts nothing (a stop, a destroy, a probe) — are not placed in an Enclosure and each stays in the unit its service manager runs it in [core-stop-takes-its-leftovers] [ranks-order-the-host-oom], while an admitted verb's own process is placed by class as any Job's work is, in its :job Enclosure; the verb a person types to set up a clutch is exempt from that Owner while no operator is recorded, its calls and the store-opening process it starts running in the operator Enclosure it names, and once the store has recorded it every later call and start is owned as above; on a machine that holds no clutch the desk runs in no Enclosure [desk-owned-by-its-lifetime]."
  {:evidence "round" :owner launch/platform-launch :reads [launch/operator-enclosure launch/start-owned! launch/call!] :kind "guarantee" :source "judged"})

(Claim budget-counts-admitted-time
  "A Job's :budget runs only while the Job is admitted — from the commit time of each event admitting it to that of the event that Holds it, hands its admission back or ends it, summed — so time it spends Pending, Starved or Held spends none of it; that wait is bounded only by a schedule-to-start its JobType declares, and is recorded as queue-ms, starved-ms and held-ms on its AccountingRow. A Job is admitted no earlier than the commit that opens it under its Owner — in that same commit for a Session's service Job, for every client Job of an in-process core, which runs no dispatcher, and for a Job that requests no resource, as the core's own rebase of a unit does; after it otherwise — and an Attempt's start-to-close counts from the Attempt's start, committed through the recorder port before its process begins; a core or launcher that restarts arms each clock again from those committed times, and neither the budget nor start-to-close is counted from a launcher's own reading of the time or from a process's output; a heartbeat counts from the process's last output, or from its start before any."
  {:evidence "round" :owner job/core-job :reads [job/core-job job/Timeouts] :kind "guarantee" :source "judged"})

(Claim service-launch-unawaited
  "The reconciler ends a session service Job from committed state [reap-converges]: on the pass that finds a down of its Session committed since the Job was opened — a down being an event committed on the Session's :session Owner, without ending that Owner, before any of the Session's service processes is stopped — it ends the Enclosure, whether or not a listing showed it live, and, once end! has answered it ended, commits the Job :succeeded; while no such down is committed, on a pass whose reading of its Enclosure's members answers none it commits the Job :failed with the exit exit-of reads, or, where no exit was kept, with none once the service's start grace has passed and its wrapper no longer runs."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/core-reconcile] :kind "guarantee" :source "judged"})

(Claim service-launch-unawaited-start
  "start-service! starts a session service Job's Attempt only once that Job is committed under its Session's Owner and admitted and the recorder port has committed the Attempt, in an Enclosure of its own under the exit-keeping wrapper, and returns without awaiting it or arming any clock."
  {:evidence "round" :owner launch/platform-launch :reads [launch/start-service! launch/exit-of] :kind "guarantee" :source "judged"})

(Claim service-launch-unawaited-row
  "A session service Job's one AccountingRow is folded when its terminal event is committed, from what its Enclosure's samples measured."
  {:evidence "round" :owner job/core-job :reads [job/AccountingRow job/accounting-row] :kind "guarantee" :source "judged"})

(Claim kept-verb-outlives-starter
  "A landing or core update the dashboard starts is started by platform-kept-run through platform-launch's start-owned! in its clutch's operator Enclosure, ending with that Enclosure rather than its starter, its output and exit line kept in the file the dashboard names, so it lives until it exits or that Enclosure is ended, whatever becomes of the dashboard or the core."
  {:evidence "round" :owner kept-run/platform-kept-run :reads [kept-run/platform-kept-run kept-run/start! kept-run/outcome] :kind "guarantee" :source "judged"})

(Claim kept-verb-outlives-starter-landing-job-launcher
  "A landing Job that a kept landing opens through job-client has the landing's own process as its Launcher, so the dashboard's end does not end that Job."
  {:evidence "round" :owner launch/platform-launch :reads [launch/launcher launch/platform-launch] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime
  "On a machine that holds no clutch, every process the desk starts — itself or through an Effect it performs there — is owned by the desk process's lifetime and nothing records its owner: one that lives on is started through platform-launch's start-tethered!, ending with the desk as the desk's ssh connection ends today [desk-connection-ends-with-desk]; any other is a bounded call under a deadline in no Enclosure; and no ownership store, clutch or core is set up on that machine for the desk. A terminal tab the desk asks the person's terminal application to open, with whatever runs in it, is that application's and the person's, started by neither the desk nor nido, and outlives the desk as any tab they opened would."
  {:evidence "round" :owner desk/platform-desk :reads [desk/platform-desk desk/perform! desk/Effect] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime-on-a-clutch-machine
  "On a machine that holds a clutch, the desk starts nothing through start-tethered! and starts its connection through platform-launch's start-owned! in its clutch's operator Enclosure [operator-enclosure], ending with the desk."
  {:evidence "round" :owner desk/platform-desk :reads [desk/platform-desk] :kind "guarantee" :source "judged"})

(Claim desk-owned-by-its-lifetime-tethered-start
  "start-tethered! asks no recorder port, places what it starts in no Enclosure, starts it as the leader of a process group of its own, and ends that group — SIGTERM, then SIGKILL after five seconds — when its starter ends while the process still runs. A descendant that left the group, or one still running after the process itself exited, is not reached: no Enclosure holds them, which is why only a process that starts no such descendant, as the desk's ssh connection does not, is started this way."
  {:evidence "round" :owner launch/platform-launch :reads [launch/start-tethered! launch/Tethered] :kind "guarantee" :source "judged"})

(Claim reap-converges
  "A reconciler pass completes only once every live or members reading it makes has answered and every end! it makes has answered :ended true: a reading answered Unavailable, or an end not confirmed, is made again within that pass, never read as an empty Enclosure or an ended one, and until it is answered the pass commits no terminal state and removes no on-disk state that rests on it; the next pass starts only once this one completes. The Enclosures a pass ends are those [owner-ends-enclosure-ends] names, every one a Session's service Job holds that was opened before a down of that Session the pass finds committed, and every chat one the pass's live reading lists that no Session holds any more [session-enclosure]; a chat one it does not list is left for the first pass that does. An Enclosure made by a driver that no longer encloses on this host, as one that fell back from systemd leaves, is the one a pass does not wait for: where that driver lists none for want of an answer, or an end or a reading of such an Enclosure is not answered, the pass goes on, commits no terminal state and removes no on-disk state that rests on it, and the next pass asks again."
  {:evidence "round" :owner reconcile/core-reconcile :reads [reconcile/reap! reconcile/start] :kind "guarantee" :source "judged"})
