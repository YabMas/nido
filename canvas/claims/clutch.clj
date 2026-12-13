(ns canvas.claims.clutch
  "The claims the clutch design (ws-20261129-00bc83) commits nido to: a clutch is a named nido
   instance with a home of its own, listed in ~/.nido/clutches.edn; its units, ports, credentials
   and Slack sources are derived from it or owned by it; the mothership holds the nido project and
   the others reach it by phonehome; adopt and split carve the legacy home into clutches.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as intake]
            [canvas.coordinator.daemon.lifecycle :as lifecycle]
            [canvas.coordinator.lane.restore :as restore]
            [canvas.coordinator.source.daily-report :as src-daily-report]
            [canvas.coordinator.source.phonehome :as src-phonehome]
            [canvas.coordinator.source.slack-events :as src-slack-events]
            [canvas.coordinator.source.start-failures :as src-start-failures]
            [canvas.coordinator.source.sweep :as src-sweep]
            [canvas.coordinator.work :as work]
            [canvas.core.release :as release]
            [canvas.core.store :as store]
            [canvas.core.turn :as turn]
            [canvas.coordinator.record.session-events :as session-events]
            [canvas.session.failure :as failure]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.core :as core]
            [canvas.platform.desk :as desk]
            [canvas.platform.phonehome :as phonehome]
            [canvas.platform.process :as process]
            [canvas.platform.project :as project]
            [canvas.platform.secrets :as secrets]
            [canvas.session.briefing :as briefing]
            [canvas.session.chat :as chat]
            [canvas.session.commit-gate :as commit-gate]
            [canvas.tasks.nido-clutch :as t-clutch]
            [canvas.tasks.nido-core :as t-core]
            [canvas.tasks.nido-land :as t-land]
            [canvas.ui.side-chat :as side-chat]))

(Claim clutch-registry
  "The machine directory's clutches.edn is the machine's one list of clutches: each clutch's name and port band, which one is the mothership, and one map from each owned Slack source to the clutch that owns it, so a source has exactly one owner; a clutch's home is not stored but derived, <machine directory>-<name>, the machine directory being ~/.nido unless NIDO_MACHINE names another, as a test run's does."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/clutches clutch/machine-dir clutch/home-of clutch/Band] :kind "guarantee" :source "judged"})

(Claim clutch-registry-machine-dir-holds-only-the-list
  "Once clutches.edn exists the machine directory holds nothing else: clutches-file names the one path built under it, and register! and claim-source!, which update it, serialise their updates on one lock file and write through a temp file renamed into place, both beside the machine directory in its parent, never inside it."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/clutches-file clutch/register! clutch/claim-source!] :kind "guarantee" :source "judged"})

(Claim clutch-registry-paths-from-own-home
  "Every path built from a home for a clutch is built from that clutch's own home; what nido places by another rule — a session's worktree, located from its project [worktrees-outside-home], and a unit file the supervisor writes into the service manager's own directory — stays where that rule places it."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/current clutch/home-of] :kind "guarantee" :source "judged"})

(Claim clutch-registry-desk-in-temp
  "The desk on the person's machine, which acts for no clutch, keeps what it makes under the system temp directory."
  {:evidence "round" :owner desk/platform-desk :reads [desk/run! desk/platform-desk] :kind "guarantee" :source "judged"})

(Claim one-clutch-per-process
  "A process acts for exactly one clutch, which platform-clutch's current alone chooses: the clutch registered in the machine directory's clutches.edn whose home NIDO_HOME names, else the one whose home holds the working directory; a NIDO_HOME naming no clutch registered there, or no clutch resolved at all, is refused with the list of clutches, and no verb falls back to a default."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/current clutch/platform-clutch] :kind "guarantee" :source "judged"})

(Claim one-clutch-per-process-child-machine-dir
  "A home is handed to a child only with a machine directory that registers it, through child-env; a machine directory a verb gives a child, as nido:test and nido:bench:surfaces do, holds the child's home <that machine directory>-<name>, written into only before register! given that directory registers it, is set as the child's NIDO_MACHINE, and once the child has exited is removed by remove-machine! before the home."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/child-env clutch/register! clutch/remove-machine!] :kind "guarantee" :source "judged"})

(Claim clutch-named-services
  "daemon-supervisor names a clutch's supervised units from its name, through platform-clutch's service-name — systemd nido-<clutch>-<role>, launchd dev.nido.<clutch>.<role> — for the roles core, intake and dashboard, so every supervisor verb run for one clutch acts on that clutch's units alone."
  {:evidence "round" :owner lifecycle/daemon-supervisor :reads [lifecycle/daemon-supervisor lifecycle/install! lifecycle/start! lifecycle/stop! lifecycle/restart!] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands
  "Every port a clutch binds or reserves lies in that clutch's band: its first port is the clutch's dashboard's by construction, which no pick and no reserve-band! answers, and platform-process alone chooses every other port — every other server nido starts for a clutch, its sessions' app, on-demand and preview servers, a project's REPL (whose start command is given its port), fukan's explorer, and its per-session, shared, test and template Postgres clusters, listens on a port platform-process picked for it from the effective range: the range a project's session.edn declares clipped to the rest of the band, or the whole of that rest where they share no port."
  {:evidence "round" :owner process/platform-process :reads [process/find-available-port process/held-port! process/release-ports!] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands-held-until-released
  "A picked port is held in the clutch's port ledger for its owner from the pick until release-ports!, so nothing binds a port it let go of and picked again later."
  {:evidence "round" :owner process/platform-process :reads [process/held-port! process/release-ports!] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands-child-bands
  "A verb that makes a machine directory for a child it runs gives the child's clutch as its band a range that reserve-band! takes from the rest of the band of the clutch the verb runs for and holds in that clutch's port ledger until the child has exited, so no two clutches running at once, a child and its parent or two children included, can pick one port."
  {:evidence "round" :owner process/platform-process :reads [process/reserve-band! process/platform-process] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands-register-refuses-overlap
  "register! refuses a band that shares a port with another clutch's in the list it writes."
  {:evidence "round" :owner clutch/register! :reads [clutch/register!] :kind "guarantee" :source "judged"})

(Claim services-run-a-release
  "A clutch's core, intake host and dashboard each run their own code from the one release <home>/core/current points at, and no service is ever started from the checkout in place of a release: upgrade! points current at the new release and restarts the core, whose definition it does not rewrite, then installs the intake host's and the dashboard's definitions anew from the new release and starts them, so a service an earlier revision installed to run the checkout runs the release too; it keeps the new release once each serves — the core binds its socket, the intake host writes a heartbeat after its restart from a live process, and the dashboard answers on its port, the first sign of each within a bounded wait being enough — and otherwise links the previous release back and starts all three on it, installing the intake host and the dashboard from that release's bb.edn when it carries one and, when it carries none, giving them back the definitions they were installed under before the upgrade began, which it read before rewriting them, removing a service that had no definition then."
  {:evidence "round" :owner release/core-release :reads [release/upgrade! release/current-release release/serving?] :kind "guarantee" :source "judged"})

(Claim services-run-a-release-loaded-root
  "A reading of the code a service runs is taken from where that code was loaded: loaded-root in the intake host and the dashboard, and in the core, a JVM that cannot load platform-core, its own files' location."
  {:evidence "round" :owner core/platform-core :reads [core/loaded-root core/platform-core] :kind "guarantee" :source "judged"})

(Claim services-run-a-release-verbs-run-the-checkout
  "The nido verbs a service starts, and the hooks and skills it hands an agent, run nido's live source, the checkout, never a release's copy, as CLI verbs and hooks do: the intake host and the dashboard take nido-source-dir, and the core takes nido-dir, its run argument, the checkout nido:core:install ran in, which an upgrade leaves as it was."
  {:evidence "round" :owner core/platform-core :reads [core/nido-source-dir core/platform-core] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership
  "nido:land lands only from the mothership, or from the legacy home on a machine not yet adopted: gate! refuses in any other clutch."
  {:evidence "round" :owner t-land/gate! :reads [t-land/gate!] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-discharge
  "discharge-claim!, which pushes nido's main for nido:improvement:discharge, refuses in any clutch other than the mothership, or the legacy home on a machine not yet adopted, and upgrades no clutch's services."
  {:evidence "round" :owner work/discharge-claim! :reads [work/discharge-claim!] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-services
  "nido:land's restart-daemon! upgrades the mothership's services alone, from the checkout the mothership's projects registry names as the nido project's :directory."
  {:evidence "round" :owner t-land/restart-daemon! :reads [t-land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-services-other-clutches-upgrade-themselves
  "Any clutch other than the mothership takes a new release only when its own nido:core:upgrade is run."
  {:evidence "round" :owner t-land/nido-land :reads [t-land/restart-daemon! t-land/nido-land] :kind "guarantee" :source "judged"})

(Claim clutch-owns-its-sources
  "clutches.edn names one owner clutch for each Slack source — a channel poll, or the Socket Mode reaction intake of one Slack app: claim-source! makes a source the current clutch's and refuses one another clutch owns, and a source changes owner only by a split, whose register! hands the moved projects' sources to the clutch it registers."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/claim-source! clutch/register! clutch/clutches-file] :kind "guarantee" :source "judged"})

(Claim clutch-owns-its-sources-claimed-before-start
  "An intake host starts an enabled trigger's Slack source only once platform-clutch's claim-source! has made it its clutch's, so a Slack source runs only in the clutch clutches.edn names as its owner."
  {:evidence "round" :owner src-slack-events/source-slack-events :reads [src-slack-events/start-instance! src-slack-events/source-slack-events] :kind "guarantee" :source "judged"})

(Claim credentials-per-clutch
  "A credential belongs to one clutch: a 0600 file under its home's secrets/ where there is no Keychain, and on macOS a login-Keychain item whose service name carries the clutch's name. read-secret never answers with another clutch's credential. The legacy home's Keychain items, which carry no clutch's name, are touched by adopt-legacy-secrets! alone: run by adopt alone, for the mothership alone, it stores each under the mothership's name, reads it back, and only then removes the legacy item."
  {:evidence "round" :owner secrets/platform-secrets :reads [secrets/platform-secrets] :kind "guarantee" :source "judged"})

(Claim session-home-names-its-clutch
  "Every hook write-artifacts! installs in a session home, and every command its session-briefing gives, carries the clutch the session belongs to, through platform-clutch's child-env, so it runs against that clutch whatever NIDO_HOME the agent's environment holds."
  {:evidence "round" :owner briefing/session-launcher :reads [briefing/write-artifacts! briefing/session-briefing] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch
  "Session-failure recovery is part of every clutch: the intake host's built-in recovery trigger, declared in nido's code with the skill, profile, session-name prefix, payload and limits of today's :session-recovery trigger, has one start-failures source run over the kept start failures and recoveries of all that clutch's registered projects, and fires each due cause's event as one recovery run of the recover-session skill, filed under the project of the cause's earliest owed failure; no trigger a project declares on the :session-failure source is started or matched."
  {:evidence "round" :owner intake/boot-intake :reads [intake/sources-for intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-clutch-wide-readings
  "The recoveries and owed failures start-failures answers are the clutch's, and no reader of them passes a project."
  {:evidence "round" :owner src-start-failures/source-start-failures :reads [src-start-failures/recoveries src-start-failures/owed-failures] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-phoned-home-once-per-release
  "A failure whose cause is a defect in nido's source is phoned home once per release by each clutch it fails in, under an id derived from its cause, the source of the release the clutch runs and the clutch's name — so the same defect phoned home from two clutches reaches the mothership as two messages, each naming its origin clutch — by phone-home!, which nido:phonehome runs for the recovery run calling it and which first records on that run a :session-phoned-home naming the cause's owed failures, the release the clutch runs and the defect with the id it is sent under, and sends nothing unless that record is written."
  {:evidence "round" :owner restore/phone-home! :reads [restore/phone-home!] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-phoned-home-once-per-release-no-landing-verb
  "A recovery repairs state and runtime in place and has no verb that lands nido's source."
  {:evidence "round" :owner restore/lane-restore :reads [restore/phone-home! restore/lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-phoned-home-once-per-release-only-lane-restore-sends
  "A recovery's :defect is handed to send! only by lane-restore, and the only other :defect is a person's report, sent from a process whose environment names no core turn, which holds nothing [person-requested-defect]."
  {:evidence "round" :owner restore/lane-restore :reads [restore/phone-home! restore/lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-hand-off-again
  "hand-off-phoned-home!, which the clutch's intake host runs on each pass it is not halted, hands send! again, under its recorded id, every defect a :session-phoned-home names under the release the clutch runs, so a defect whose send a crash cut off after its record was written is still handed off, under its one id, which send! hands off once."
  {:evidence "round" :owner restore/lane-restore :reads [restore/hand-off-phoned-home! restore/lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-held-until-other-code
  "The start-failures source fires no recovery of a cause whose owed failures are all named by a :session-phoned-home under the release the clutch runs now, so the failed sessions it names stay failed until a release fixes it; a release is told apart from another, for every hold and phone-home, by release-source, the commit its name ends in, not by its name, so reinstalling the same code, an upgrade that changed nothing or the new clutch of a split installing what its source ran keeps a failure held and its defect phoned home once, and only a release built from other code lifts the hold. A held failure's session may still be retried from the dashboard, where Retry is offered on it as on any failed start and its card says the failure is held on a nido defect reported home."
  {:evidence "round" :owner src-start-failures/source-start-failures :reads [src-start-failures/held? src-start-failures/release-source src-start-failures/poll-once!] :kind "guarantee" :source "judged"})

(Claim phonehome-fire-and-forget
  "send! hands one message — its kind, body and origin clutch — to the mothership, or on a machine not yet adopted to the legacy home, which holds the nido project, and returns once it is handed off, whether or not that home's services run, no caller naming how it travels; its kind is :defect or :daily-report and it refuses any other, and a handed-off message waits in that home, which adopt carries whole into ~/.nido-mothership, until ack! acknowledges it."
  {:evidence "round" :owner phonehome/platform-phonehome :reads [phonehome/send! phonehome/ack!] :kind "guarantee" :source "judged"})

(Claim phonehome-fire-and-forget-source
  "In the home messages are handed to, the one phonehome source its intake host starts reads the pending messages with platform-phonehome's pending, emits each as an event, and only then acknowledges it with ack!, so a crash at any point leaves no message taken without its event; a message emitted again after a crash is answered, not run twice, because the built-in triggers' fires are keyed by the message's id. The nido project's built-in trigger for its kind takes the message up — a :defect opens a nido workstream whose first turn is the fix-nido-defect skill, and a :daily-report is recorded [daily-report-sweep-at-mothership] — and no trigger a project declares on the :phonehome source is started or matched."
  {:evidence "round" :owner src-phonehome/source-phonehome :reads [src-phonehome/poll-once! src-phonehome/start-instance!] :kind "guarantee" :source "judged"})

(Claim daily-report-sweep-at-mothership
  "In each clutch other than the mothership one daily-report source runs, started by the intake host's built-in :daily-report trigger, which fires nothing; once a day it phones home the review-loop analyses that clutch finished since the last report its source state records, under a message id derived from the analyses it carries, so a report sent again because a crash lost the state write is the same message and is absorbed."
  {:evidence "round" :owner src-daily-report/source-daily-report :reads [src-daily-report/poll-once! src-daily-report/start-instance!] :kind "guarantee" :source "judged"})

(Claim daily-report-sweep-at-mothership-recorded-at-mothership
  "In the mothership a built-in trigger of the nido project on the phonehome source routes each received daily report to a run of the record-daily-report skill, which records every analysis it carries as a :review-analysis record of its own, so the improvement sweep plans over its own analyses and every one received as the nido project's proposals."
  {:evidence "round" :owner intake/boot-intake :reads [intake/sources-for intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim daily-report-sweep-at-mothership-sweep-only-at-mothership
  "The improvement sweep runs only in the mothership, or in the legacy home before adoption: no other clutch's intake host starts an :improvement-sweep source or matches a trigger on one."
  {:evidence "round" :owner intake/boot-intake :reads [intake/sources-for intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim one-mothership
  "In every machine directory but one a verb makes for a child it runs, exactly one registered clutch is the mothership, the one phonehome messages go to: register! names the first clutch a machine registers the mothership and no later one."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/register! clutch/mothership] :kind "guarantee" :source "judged"})

(Claim one-mothership-holds-the-nido-project
  "platform-project refuses to register the nido project in a clutch other than the mothership or to remove it from the mothership, so the mothership is the one clutch whose registry holds the nido project."
  {:evidence "round" :owner project/platform-project :reads [project/add! project/remove!] :kind "guarantee" :source "judged"})

(Claim one-mothership-adopt-registers-nido
  "adopt, which makes a machine's first clutch, registers the nido project in it: from the legacy home's registry, refusing a legacy home whose registry lacks it, or, on a machine with no legacy home, at the checkout adopt runs in."
  {:evidence "round" :owner t-clutch/adopt :reads [t-clutch/adopt] :kind "guarantee" :source "judged"})

(Claim one-mothership-split-refuses
  "split refuses on a machine not yet adopted, naming nido:clutch:adopt, and refuses a group holding the nido project."
  {:evidence "round" :owner t-clutch/split :reads [t-clutch/split] :kind "guarantee" :source "judged"})

(Claim adopt-makes-the-mothership
  "nido:clutch:adopt turns the legacy ~/.nido into the mothership, handing each thing another module keeps to that module. It refuses while any session, turn or shared cluster runs. Acting for the legacy home, it stops and removes the services under today's names with the supervisor's uninstall!. It removes every checkout a repository records under the home as a workspace or worktree, whatever made it, together with that record — a runtime's checkout through session-checkout's remove!, any other jj workspace through review-tree's remove-reading!, a git worktree deleted and pruned — a runtime's being made again at its session's next start. It removes each generated session home under sessions/, which session:up writes again at the session's next start and whose hooks name the clutch they were made in, so a moved one would act for the wrong clutch. It moves every other file of the home to ~/.nido-mothership, a directory under projects/ whose project the legacy registry does not register, brian-next's today, to the mothership's archive/projects/ rather than its projects/. register! then writes clutches.edn naming the mothership with its band and, in the same write, as the owner of every Slack source the legacy home's triggers declare. In a child whose NIDO_HOME is ~/.nido-mothership, platform-secrets' adopt-legacy-secrets! moves each credential the legacy home stored in the Keychain to the item named for the mothership, and nido:core:install installs the services under derived names, which then serve."
  {:evidence "round" :owner t-clutch/adopt :reads [t-clutch/adopt] :kind "guarantee" :source "judged"})

(Claim split-conserves-workstreams
  "nido:clutch:split moves a named group of projects out of a clutch into a new one with a band of its own: everything the source home keeps for those projects goes to the new clutch's home, but for four things. Every checkout the moved projects' repositories record under the source home as a workspace or worktree, whatever made it, is removed together with that record — a runtime's checkout through session-checkout's remove!, any other jj workspace through review-tree's remove-reading!, a git worktree deleted and pruned — a runtime's being made again at its session's next start; and a kept start failure a recovery already settled stays in the source home as its history, kept settled there by start-failures' keep-settled! before anything moves, so its settlement no longer rests on the recovery runs and journals the split moves. Each generated session home of a moved project under sessions/ is removed, not moved, because session:up writes it again at the session's next start and its hooks name the clutch it was made in. The home's probes/ stays in the source clutch whole, because a probe plan may sample several projects. It refuses while either clutch's services or any of those projects' sessions, turns or clusters run, and when a project it leaves behind shares a Slack source with them [clutch-owns-its-sources]. A file or directory kept for those projects alone it moves whole; a row of a file or store other projects share it moves through the module that keeps it, which removes it in split's own process and adds it in a child whose NIDO_HOME is the new clutch's home, but for the core store's rows — workstreams, runs and journals — which core-store's move-workstreams! moves between the two stores. register! registers the new clutch and, in the same write, hands it every Slack source the moved projects' triggers declare, and each credential those triggers read, as read-secret answers it, is stored with store-secret! in that child. A trigger stopped after repeated failures stays stopped in the new clutch. Afterwards every workstream of the group is in the new clutch's store and no other, every other workstream stays where it was, and both clutches start and serve."
  {:evidence "round" :owner t-clutch/split :reads [t-clutch/split] :kind "guarantee" :source "judged"})

(Claim across-clutches-by-owner
  "No operation reads or writes what another clutch keeps, but for five that each reach past their own clutch to one thing: register! and claim-source! to the machine directory's list, platform-phonehome's send! to the message it leaves in its destination's home, platform-secrets' adopt-legacy-secrets! to the legacy home's Keychain items, and core-store's move-workstreams! to the two core stores split gives it."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/platform-clutch clutch/register! clutch/claim-source!] :kind "guarantee" :source "judged"})

(Claim across-clutches-by-owner-adopt-and-split
  "adopt and split change what a module keeps for another clutch only by running that module's operation in a child acting for that clutch, and between homes they only move whole files and directories, editing none of them."
  {:evidence "round" :owner t-clutch/nido-clutch :reads [t-clutch/adopt t-clutch/split] :kind "guarantee" :source "judged"})

(Claim operator-per-clutch
  "The dashboard's operator belongs to the clutch, not to a project, so it runs in every clutch alike: its agent runs in <home>/operator/, which the side chat writes before each agent start — a briefing naming the clutch and the projects it registers, every command it gives carrying that clutch's NIDO_HOME, and a bb.edn linked to nido's checkout (platform-core's nido-source-dir) — with no session brought up. Each side chat keeps everything that is its own in its directory under <home>/side-chats/<id>/, its ACP conversation id and its dashboard history included, so a split that moves a chat's directory moves both with it; the agent's own transcript, which the agent keeps outside every home keyed by the directory the operator ran in, is not the clutch's, so after a split the moved chat's next agent start begins a fresh conversation and the chat says so, rather than reaching into the agent's store. A conversation id kept under the old place, <home>/chats/nido/operator/<id>.edn, is moved into its chat's directory the first time the chat reads it."
  {:evidence "round" :owner side-chat/ui-side-chat :reads [side-chat/ui-side-chat side-chat/write-operator! side-chat/kept-for] :kind "guarantee" :source "judged"})

(Claim records-name-their-home-relatively
  "The records a clutch keeps that adopt and split carry whole into another home — the core store's events and the state it keeps from them, kept start failures, session event logs and trigger events — name a file under the home they are kept in as {:home-relative <path under that home>}, encoded by home-refs when written and resolved by resolve-home-refs under the home that reads them; only a value that is wholly a path is encoded or resolved, a string inside prose (a diagnosis, a prompt, an error message) being kept as written, and a record written before this encoding, whose value is wholly a path under a home this clutch's records can have been carried from, is rebased onto the current home when read by rehomer, which rebases whole values only, so no reader rewrites a path inside a longer text."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/home-refs clutch/resolve-home-refs clutch/rehomer] :kind "guarantee" :source "judged"})

(Claim records-name-their-home-relatively-store-home
  "core-store encodes and resolves home-relative paths under its own home, the directory its database lies two levels under, so a record moved between stores resolves where it now is."
  {:evidence "round" :owner store/core-store :reads [store/core-store store/open store/commit!] :kind "guarantee" :source "judged"})

(Claim person-requested-defect
  "A person can phone a nido defect home without a recovery: nido:phonehome :kind defect run in no turn the core runs — from the operator chat or the person's own shell — with the person's words under :asked and a body, both non-blank, hands one :defect to platform-phonehome's send!, its body led by a header saying it was reported at the person's request, quoting their words and naming the origin clutch and the release it runs (or that it runs none), then the body as given, under an id derived from the origin clutch, the words and the body, so the same report sent twice is one message. It writes no record and holds no cause: no failed session is kept from restoring and no recovery is kept from firing by it, and the verb's success line names the message id and says it is the person's report, attached to no run. Missing or blank :asked or body is refused with exit 1 before anything is sent."
  {:evidence "round" :owner t-clutch/phonehome-cmd :reads [t-clutch/phonehome-cmd] :kind "guarantee" :source "judged"})

(Claim turn-sends-only-a-recoverys-defect
  "In a process whose environment names a core turn, nido:phonehome :kind defect goes only to lane-restore's phone-home!, which acts for the recovery run that turn runs in, and in a turn that names no run — a conductor's or a unit's — it is refused with exit 1, before anything is recorded or sent, saying a turn phones home only a recovery's defect and telling the agent to raise the defect to the person, who reports it with their words under :asked from outside every turn; :asked is refused in every such process. A process whose NIDO_CORE_* variables were removed — by a launcher between, or by an agent that drops them on purpose — is read as no turn."
  {:evidence "round" :owner t-clutch/phonehome-cmd :reads [t-clutch/phonehome-cmd] :kind "guarantee" :source "judged"})

(Claim turn-sends-only-a-recoverys-defect-no-turn-sends-another-defect
  "No turn the core runs sends a :defect other than a recovery's while its process keeps the environment the core gave it, so a turn's agent cannot pass its own report off as a person's by the verb's front door. A process whose NIDO_CORE_* variables were removed is that guard's stated limit, the trust the writable phonehome spool already extends to every turn."
  {:evidence "round" :owner t-clutch/nido-clutch :reads [t-clutch/phonehome-cmd t-clutch/nido-clutch] :kind "guarantee" :source "judged"})

(Claim operator-acts-on-the-persons-ask
  "The operator is told to take an action that changes something or posts outside only when the person asked for it, to propose and wait when it is its own idea, and never to change nido's code; phoning a nido defect home is such an action, so it runs nido:phonehome :kind defect only when the person asked it to report the defect, passing the person's words under :asked and a body a fix-nido-defect session can act on cold, and a defect it notices itself it names and offers to report, sending nothing until the person asks."
  {:evidence "round" :owner side-chat/ui-side-chat :reads [side-chat/ui-side-chat side-chat/write-operator!] :kind "guarantee" :source "judged"})

(Claim defect-message-reaches-fix-nido-defect
  "In the mothership the nido project's built-in :phonehome-defect trigger opens one fix-nido-defect workstream per :defect message id with the body and origin in its payload, whatever produced the body, so the fix-nido-defect skill reads which it is from the body alone: a recovery's diagnosis names the cause, the failures held in the origin clutch and the release; a person's report names the person's words and the release, and holds nothing in the origin clutch."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim defect-message-reaches-fix-nido-defect-message-shape
  "Every :defect message send! hands off, a recovery's or a person's report, carries only its id, kind, body, origin clutch and when it was sent."
  {:evidence "round" :owner phonehome/send! :reads [phonehome/send!] :kind "guarantee" :source "judged"})

(Claim phonehome-verb-describes-and-tests-the-persons-path
  "The bb nido:phonehome task's :doc, phonehome-cmd's docstring and CLAUDE.md — its paragraph on failed starts recovering themselves and its Clutches paragraph on phonehome — describe the person-requested path — a :defect run in no core turn, with the person's words under :asked — beside a recovery's, so none presents the verb as a recovery's alone. bb nido:test runs tests of the verb's four behaviours: a person's report handed off once under its header, a missing or blank :asked or body refused with nothing sent, a turn that names no run refused with nothing sent, and a recovery run's turn going to phone-home! with :asked refused there; those tests pass, and bb nido:design:check and bb nido:land:check pass on the landing."
  {:evidence "round" :owner t-clutch/nido-clutch :reads [t-clutch/phonehome-cmd t-clutch/nido-clutch] :kind "guarantee" :source "judged"})
