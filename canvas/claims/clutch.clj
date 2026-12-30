(ns canvas.claims.clutch
  "The claims the clutch design (ws-20261129-00bc83) commits nido to: a clutch is a named nido
   instance with a home of its own, listed in ~/.nido/clutches.edn; its ports, credentials
   and Slack sources are derived from it or owned by it; the mothership holds the nido project and
   the others reach it by phonehome; adopt and split carve the legacy home into clutches.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as intake]
            [canvas.coordinator.lane.restore :as restore]
            [canvas.coordinator.source.phonehome :as src-phonehome]
            [canvas.coordinator.source.slack-events :as src-slack-events]
            [canvas.coordinator.source.start-failures :as src-start-failures]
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
            [canvas.platform.runtime :as runtime]
            [canvas.platform.secrets :as secrets]
            [canvas.session.briefing :as briefing]
            [canvas.session.chat :as chat]
            [canvas.session.commit-gate :as commit-gate]
            [canvas.tasks.nido-clutch :as t-clutch]
            [canvas.tasks.nido-land :as t-land]
            [canvas.ui.side-chat :as side-chat]))

(Claim clutch-registry
  "The machine directory's clutches.edn is the machine's one list of clutches: each clutch's name and port band, which of them is the mothership or where on another machine it lives, and one map from each owned Slack source to the clutch that owns it, so a source has at most one owner. A clutch's home is not stored but derived from its name, <machine directory>/homes/<name>, the machine directory being ~/.nido unless NIDO_MACHINE names another, as a test run's does."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/clutches clutch/machine-dir clutch/home-of clutch/Band] :kind "guarantee" :source "judged"})

(Claim clutch-registry-list-written-whole
  "A machine directory's list of clutches is one file, the path clutches-file answers, and every writer of it updates it whole. Updates of one list are serialised across processes: a writer acts only while it holds the lock on the lock file then standing beside the machine directory, or in it where its parent may not be written, as in nido's runtime, and remove-machine!, which deletes the directory's files and that one last of them, does so holding it. Each writer replaces the file in one rename, so a reader never sees part of a list and no update is lost to another."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/clutches-file clutch/register! clutch/claim-source! clutch/remove-machine!] :kind "guarantee" :source "judged"})

(Claim clutch-registry-paths-from-own-home
  "Every path built from a home for a clutch is built from that clutch's own home; what nido places by another rule — a session's worktree, located from its project [worktrees-outside-home] — stays where that rule places it."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/current clutch/home-of] :kind "guarantee" :source "judged"})

(Claim clutch-registry-desk-in-temp
  "The control socket of the connection the desk keeps is under the system's /tmp, never in a clutch's home or the machine directory. On a machine that holds a clutch, the launcher's record of that connection is kept under the clutch's home, as for anything started in its operator Enclosure [desk-owned-by-its-lifetime-on-a-clutch-machine]; on a machine that holds none, the desk keeps nothing of the connection in either. What performing an effect leaves in the person's own applications, such as the tab configuration Warp opens a tab from, is that application's."
  {:evidence "round" :owner desk/platform-desk :reads [desk/run! desk/platform-desk] :kind "guarantee" :source "judged"})

(Claim one-clutch-per-process
  "On an adopted machine a process acts for exactly one clutch, which platform-clutch's current alone chooses: the clutch registered in the machine directory's clutches.edn whose home NIDO_HOME names, else the one whose home holds the working directory; a NIDO_HOME naming no clutch registered there, or no clutch resolved at all, is refused with the list of clutches, never answered with a default. On a machine with no clutches.edn there is no clutch to choose, and current says so: it answers the legacy home, tagged as that."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/current clutch/platform-clutch] :kind "guarantee" :source "judged"})

(Claim one-clutch-per-process-child-machine-dir
  "child-env is how a process hands another clutch's home on: a registered clutch's home goes with the machine directory that registers it, and only the legacy home, which no directory registers, goes alone. A machine directory a verb makes for a child holds that child's home as home-of derives it, registers it before the child runs, is the child's NIDO_MACHINE, and is removed with the home in it, by remove-machine!, once the child has exited."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/child-env clutch/register! clutch/remove-machine!] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands
  "On an adopted machine every port nido chooses for a server of a clutch lies in that clutch's band: the band's first port is the dashboard's by construction, which no pick and no reserve-band! answers, and platform-process picks every other from the rest of the band, within the range a project declares where the two share a port. A port the desk forwards on the person's machine is no server of a clutch there: it is the host's own port, forwarded under the number it has there, except the host's dashboard's, for which the person may name another local port."
  {:evidence "round" :owner process/platform-process :reads [process/find-available-port process/held-port! process/release-ports!] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands-held-until-released
  "A port picked for a named owner is held for that owner in the clutch's port ledger from the pick, so no pick or reservation for another owner answers it, until release-ports! of the owner — or, for an owner whose one server was stopped and is started again, until that start picks another port and nothing holds the old one open, or, for an owner that names a directory, until that directory is gone. release-ports! keeps a port something still listens on, until a later release or the owner's next pick. A pick made for no owner is held for nobody."
  {:evidence "round" :owner process/platform-process :reads [process/held-port! process/release-ports!] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands-child-bands
  "A verb that makes a machine directory for a child it runs gives the child's clutch as its band a range that reserve-band! takes from the rest of the band of the clutch the verb runs for and holds in that clutch's port ledger until the child has exited, so no two clutches running at once, a child and its parent or two children included, can pick one port."
  {:evidence "round" :owner process/platform-process :reads [process/reserve-band! process/platform-process] :kind "guarantee" :source "judged"})

(Claim disjoint-port-bands-register-refuses-overlap
  "register! refuses a band that shares a port with another clutch's in the list it writes."
  {:evidence "round" :owner clutch/register! :reads [clutch/register!] :kind "guarantee" :source "judged"})

(Claim services-run-a-release-loaded-root
  "A reading of the code a service runs is taken from where that code was loaded: loaded-root in the intake host and the dashboard, and in the core, a JVM that cannot load platform-core, its own files' location."
  {:evidence "round" :owner core/platform-core :reads [core/loaded-root core/platform-core] :kind "guarantee" :source "judged"})

(Claim services-run-a-release-verbs-run-the-checkout
  "The skills, hooks and verbs of nido's own that a clutch's services hand an agent or run for it are the source of the release the service runs, never a checkout on the code volume: nido-source-dir is loaded-root, in nido's runtime the release image's /opt/nido/src, for the intake host, the dashboard and a session's launcher alike, and the core takes the same tree as nido-dir, its run argument — so a verb, a hook or a skill changes only when a release does. What must agree with the core that runs — the conductor's tools, the executor's hook and ask tool, and the nido verbs a core turn is told to run — comes from that same tree."
  {:evidence "round" :owner core/platform-core :reads [core/nido-source-dir core/platform-core] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership
  "nido:land lands only from the mothership, or from the legacy home on a machine not yet adopted: gate! refuses in any other clutch."
  {:evidence "round" :owner t-land/gate! :reads [t-land/gate!] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-services
  "What the upgrade the landings owe does to services, it does to the mothership's alone, by asking its core by the landed commit; what is built is a clean export of a commit nido's main holds in the origin store on the control volume, never a checkout or the projects registry, which decides nothing about the landing. Acting for any other clutch, or outside nido's runtime, restart-daemon! upgrades nothing."
  {:evidence "round" :owner t-land/restart-daemon! :reads [t-land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-services-other-clutches-upgrade-themselves
  "No landing puts a release on a clutch other than the mothership: run for another clutch, the step that upgrades the services onto a landing upgrades nothing, and names that clutch's own `nido core:upgrade` as what puts it onto a new release."
  {:evidence "round" :owner t-land/nido-land :reads [t-land/restart-daemon! t-land/nido-land] :kind "guarantee" :source "judged"})

(Claim clutch-owns-its-sources
  "clutches.edn names at most one owner clutch for each Slack source — a channel, or the Socket Mode intake of one Slack app. claim-source! makes a source no clutch owns the current clutch's and refuses one another clutch owns, and no other clutch takes an owned one. It leaves its owner only by a split run for the owner, whose register! hands the moved projects' sources to the clutch it registers, or by the person recording, with move-away!, that the owner has left the machine, which leaves them owned by no clutch there."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/claim-source! clutch/register! clutch/move-away! clutch/clutches-file] :kind "guarantee" :source "judged"})

(Claim clutch-owns-its-sources-claimed-before-start
  "On an adopted machine an intake host starts an enabled trigger's Slack source only once platform-clutch's claim-source! has made it its clutch's, so a Slack source runs only in the clutch clutches.edn names as its owner. A machine not yet adopted has one home and no list, and that home runs every source it declares."
  {:evidence "round" :owner src-slack-events/source-slack-events :reads [src-slack-events/start-instance! src-slack-events/source-slack-events] :kind "guarantee" :source "judged"})

(Claim credentials-per-clutch
  "A credential belongs to one clutch: a file only its owner reads — in nido's runtime its secrets volume, NIDO_SECRETS, mounted only by the clutch's core, intake, dashboard, cli and what upgrades or imports it, where it is the keeper's (platform-secrets) and no container's user can open it; on a host its home's secrets/, 0600 in 0700. read-secret answers from that place alone: on a host it follows no link in place of secrets/ or of a file there, saying so instead — but for a secrets/ swapped for a link while it is read, by someone who can write in that home and so holds its credentials already — it reaches none in the runtime unless NIDO_SECRETS says the volume is mounted, and nothing in nido's runtime reads a host's Keychain."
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

(Claim recovery-in-every-clutch-phoned-home-body-says-what-is-held
  "The body of the :defect phone-home! sends for a recovery is the diagnosis it was given, followed by the cause, the ids of the failures of that cause owed in the origin clutch when the message was first recorded, and the release that clutch ran, so what the mothership receives names them without reading the origin clutch's records."
  {:evidence "round" :owner restore/phone-home! :reads [restore/phone-home!] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-phoned-home-once-per-release-no-landing-verb
  "A recovery repairs state and runtime in place and has no verb that lands nido's source."
  {:evidence "round" :owner restore/lane-restore :reads [restore/phone-home! restore/lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-phoned-home-once-per-release-only-lane-restore-sends
  "A recovery's :defect is handed to send! only by lane-restore, and the only other :defect is a person's report, sent from a process whose environment names no core turn, which holds nothing [person-requested-defect]."
  {:evidence "round" :owner restore/lane-restore :reads [restore/phone-home! restore/lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-hand-off-again
  "hand-off-phoned-home!, which the clutch's intake host runs on its passes while it is not halted, at most once a minute (:phoned-home-interval-ms), hands send! again, under its recorded id, every defect a :session-phoned-home names under the release the clutch runs, so a defect whose send a crash cut off after its record was written is still handed off, under its one id, which send! hands off once."
  {:evidence "round" :owner restore/lane-restore :reads [restore/hand-off-phoned-home! restore/lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-in-every-clutch-held-until-other-code
  "The start-failures source fires no recovery of a cause whose owed failures are all named by a :session-phoned-home under the release the clutch runs now, so the failed sessions it names stay failed until a release fixes it; a release is told apart from another, for every hold and phone-home, by release-source, the commit its name ends in, not by its name, so reinstalling the same code, an upgrade that changed nothing or the new clutch of a split installing what its source ran keeps a failure held and its defect phoned home once, and only a release built from other code lifts the hold. A held failure's session may still be retried from the dashboard, where Retry is offered on it as on any failed start and its card says the failure is held on a nido defect reported home."
  {:evidence "round" :owner src-start-failures/source-start-failures :reads [src-start-failures/held? src-start-failures/release-source src-start-failures/poll-once!] :kind "guarantee" :source "judged"})

(Claim phonehome-fire-and-forget
  "send! hands one message — its kind, body and origin clutch — to the mothership, or on a machine not yet adopted to the legacy home, which holds the nido project, and returns once the message is written whole where that home finds it, whether or not its services run and wherever it lives, no caller naming how it travels; its kind is :defect and it refuses any other. A message handed off waits, through an adoption of the home it waits in too, until ack! acknowledges it there."
  {:evidence "round" :owner phonehome/platform-phonehome :reads [phonehome/send! phonehome/ack!] :kind "guarantee" :source "judged"})

(Claim phonehome-drops-a-retired-daily-report
  "pending acknowledges every message of the retired :daily-report kind it finds in the home's inbox — one a clutch still on an older release phoned home, or one fetched from a remote clutch's outbox — and answers none of them, so such a message is never emitted, never moved aside as malformed, and never taken up again, though an outbox that could not be cleared offers it once more."
  {:evidence "round" :owner phonehome/platform-phonehome :reads [phonehome/pending phonehome/ack!] :kind "guarantee" :source "judged"})

(Claim phonehome-fire-and-forget-source
  "In the home messages are handed to, the one phonehome source its intake host starts reads the pending messages with platform-phonehome's pending, emits each as an event, and only then acknowledges it with ack!, so a crash at any point leaves no message taken without its event; a message emitted again after a crash is answered, not run twice, because the built-in triggers' fires are keyed by the message's id. The nido project's built-in trigger for its kind takes the message up — a :defect opens a nido workstream whose first turn is the fix-nido-defect skill — and no trigger a project declares on the :phonehome source is started or matched."
  {:evidence "round" :owner src-phonehome/source-phonehome :reads [src-phonehome/poll-once! src-phonehome/start-instance!] :kind "guarantee" :source "judged"})

(Claim one-mothership
  "Every list of clutches names exactly one mothership, the one its clutches' phonehome messages go to: register! names the first clutch a machine registers the mothership, unless that registration says the mothership lives on another machine, which it records instead, and no later one, and a mothership that moves to another machine leaves behind the record of where it lives now, so mothership then answers that and no clutch listed there is one."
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
  "nido:clutch:adopt turns the legacy ~/.nido into the mothership, handing each thing another module keeps to that module. It refuses while any session or turn of the legacy home runs, or any of its services. It removes every checkout a repository records under the home, whatever made it, together with that record — and each generated session home, whose hooks name the clutch they were made in and which session:up writes again. It moves every other file of the home into the mothership's home, <machine directory>/homes/mothership, a directory under projects/ whose project the legacy registry does not register going to its archive/projects/ instead. register! then writes clutches.edn naming the mothership with its band and, in the same write, as the owner of every Slack channel a trigger of the legacy home's registered projects names as its source and, where one hears Slack events, of the Slack app whose token the home keeps, recorded there by a fingerprint of that token alone. It hands no credential over: those the home keeps under secrets/ move with it as its other files do, and any kept elsewhere stay there. It starts no service, naming the bb nido:runtime:up that brings the mothership's containers up."
  {:evidence "round" :owner t-clutch/adopt :reads [t-clutch/adopt] :kind "guarantee" :source "judged"})

(Claim across-clutches-by-owner
  "No operation reads or writes what another clutch keeps, but for those made for the crossing, each reaching past its own clutch to one kind of thing: platform-clutch's writers to the machine directory's list of clutches, which every clutch shares; platform-phonehome's send! to the message it leaves in its destination's home, and pending, in the mothership, to the messages waiting in the outboxes of the clutches on its remote machines; platform-runtime's prune-images! to what each clutch of its machine records of the releases it keeps, so that no image one of them needs is removed; and a verb a person runs on a clutch the verb names — adopting, splitting, importing, moving or measuring it, or bringing its containers up, down or onto another release — to that clutch."
  {:evidence "round" :owner clutch/platform-clutch :reads [clutch/platform-clutch clutch/register! clutch/claim-source!] :kind "guarantee" :source "judged"})

(Claim across-clutches-by-owner-adopt-and-split
  "adopt and split change what a module keeps for another clutch only through that module's own operation, run in a child acting for that clutch, and between homes they only move whole files and directories, editing none of them. A core's streams are the one thing no operation hands over: a split of a clutch whose home holds a core store is refused before anything is removed, moved or registered."
  {:evidence "round" :owner t-clutch/nido-clutch :reads [t-clutch/adopt t-clutch/split] :kind "guarantee" :source "judged"})

(Claim operator-per-clutch
  "The dashboard's operator belongs to the clutch, not to a project, so it runs in every clutch alike: its agent runs in <home>/operator/, which the side chat writes before each agent start — a briefing naming the clutch and the projects it registers, every command it gives carrying that clutch's NIDO_HOME, and a bb.edn linked to that of the release the dashboard runs — with no session brought up. A chat with the operator keeps its ACP conversation id and its dashboard history in its directory under <home>/side-chats/<id>/, so whatever moves the directory moves both with it, and a conversation id kept where an earlier release put it is moved there the first time the chat reads it. The images attached to it lie beside, in the one store of the home's chats, <home>/chats/images, and its history names them. The agent's own transcript is not the clutch's: it lies outside every home, keyed by the directory the operator ran in, so a chat moved to another home begins a fresh conversation at its next start and says so."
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
  "In the mothership the nido project's built-in :phonehome-defect trigger opens one fix-nido-defect workstream per :defect message id. The workstream's payload carries that id, the origin clutch and the body whole, as the source read them from the message, whatever produced the body — only a path in it under a home this clutch was adopted or split from is named under this clutch's own. The trigger reads nothing out of a body and leaves nothing of it out; what a body says of its defect is the promise of whoever composes it, a recovery's phone-home [recovery-in-every-clutch-phoned-home-body-says-what-is-held] or the verb a person reports by [person-requested-defect]."
  {:evidence "round" :owner intake/boot-intake :reads [intake/boot-intake intake/dispatch!] :kind "guarantee" :source "judged"})

(Claim defect-message-reaches-fix-nido-defect-message-shape
  "Every :defect message send! hands off, a recovery's or a person's report, carries only its id, kind, body, origin clutch and when it was sent."
  {:evidence "round" :owner phonehome/send! :reads [phonehome/send!] :kind "guarantee" :source "judged"})

(Claim phonehome-verb-describes-and-tests-the-persons-path
  "The bb nido:phonehome task's :doc, phonehome-cmd's docstring and CLAUDE.md — its paragraph on failed starts recovering themselves and its Clutches paragraph on phonehome — describe the person-requested path — a :defect run in no core turn, with the person's words under :asked — beside a recovery's, so none presents the verb as a recovery's alone. bb nido:test runs tests of the verb's four behaviours: a person's report handed off once under its header, a missing or blank :asked or body refused with nothing sent, a turn that names no run refused with nothing sent, and a recovery run's turn going to phone-home! with :asked refused there; those tests pass, and bb nido:design:check and bb nido:land:check pass on the landing."
  {:evidence "round" :owner t-clutch/nido-clutch :reads [t-clutch/phonehome-cmd t-clutch/nido-clutch] :kind "guarantee" :source "judged"})

(Claim clutch-named-services
  "Every container nido starts for a clutch and leaves running carries the label nido.clutch=<clutch>, but for the clutch's two gates and its signer, which carry none and are found by their names alone, nido-<clutch>-gate, nido-<clutch>-ci-gate and nido-<clutch>-signer: a gate acts only on containers so labelled, so nothing that passes one can act on the gates or on the holder of the signing key. A verb that brings a clutch up, takes it down, upgrades it or replaces its gates acts on containers so labelled or so named alone — taking a clutch down also on the ci-* containers its CIs made, which the CI gate labels nido-ci.owner=<clutch>:<worktree> in place of nido.clutch — so it touches no other clutch's; one run for a single step and removed as it ends may carry neither. What runs inside a clutch reaches the container runtime only through one of that clutch's gates, which acts on no container of another."
  {:evidence "round" :owner runtime/platform-runtime :reads [runtime/platform-runtime runtime/names runtime/role-argv runtime/gate-argv runtime/ci-gate-argv runtime/signer-argv runtime/up! runtime/down! runtime/upgrade! runtime/replace-gates!] :kind "guarantee" :source "judged"})

(Claim no-clutch-beside-one-its-name-extends
  "The bring-up, the import and the making of a signing key make no network, volume or signing key of a clutch where the networks of another clutch already stand and one's name is the other's followed by -…, nor where the runtime does not say which clutches it holds: each is refused before anything of the clutch is made, in the first case naming both. What stands is looked for under no lock: of two such clutches brought up or imported for the first time at the same moment, each may find nothing of the other's and make its networks and volumes, but no more than one of them comes up, since a bring-up looks again before it has its signer sign. Two such clutches that stand already are refused the same, but what of them runs goes on, and makes volumes of its own as before. A volume left there under such a name, with none of its clutch's networks beside it, is not looked for."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/settled-zone runtime/ensure-signer! runtime/up!] :kind "guarantee" :source "judged"})

(Claim one-supervisor-door
  "Each of a clutch's long-lived containers — the core, the intake host, the dashboard, the cli, the two gates and the signer — is created with the runtime's restart policy unless-stopped, the one thing that starts nido's own services again after a crash or a reboot, but for one an upgrade cut off left stopped, which that upgrade's recovery or intake's look starts; a session's container and a Job's carry none."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/platform-runtime runtime/up!] :kind "guarantee" :source "judged"})
