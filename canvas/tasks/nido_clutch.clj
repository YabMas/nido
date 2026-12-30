(ns canvas.tasks.nido-clutch
  "Self-spec: `tasks.nido-clutch` — the bb task entry points for clutches.

   A COMPOSITION ROOT: listing the machine's clutches, making the mothership, from the legacy
   ~/.nido or on a fresh machine, splitting a project group out of a clutch into a new one, and phoning home."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.metrology.store :as metrology]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.runtime :as runtime]
            [canvas.platform.phonehome :as phonehome]
            [canvas.platform.secrets :as secrets]
            [canvas.platform.project :as project]
            [canvas.platform.launch :as launch]
            [canvas.platform.process :as process]
            [canvas.core.release :as release]
            [canvas.review.tree :as review-tree]
            [canvas.session.state :as sstate]
            [canvas.session.casualties :as casualties]
            [canvas.coordinator.daemon.brakes :as brakes]
            [canvas.coordinator.source.start-failures :as start-failures]
            [canvas.coordinator.lane.restore :as restore]
            [canvas.boot.intake :as intake]
            [canvas.ui.side-chat :as side-chat]
            [fukan.common.typing.malli]))

(Module nido-clutch
  "Bb task entry points for clutches: parse the args, act, report."
  (Operation list-cmd
    "`bb nido:clutch:list`: the machine's clutches, and which one this process acts for."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/clutches clutch/current]})
  (Operation adopt
    "`bb nido:clutch:adopt`: make a machine's mothership at <machine directory>/homes/mothership — from
     the legacy ~/.nido where there is one, else as a new home whose registry holds the nido
     project at the checkout adopt runs in. Refused once clutches.edn exists, and, before it
     changes anything, while a first turn a release before specs kept their paths queued still
     waits in the legacy store — no `:paths`, its text naming the legacy home — naming each: that
     text is kept as written wherever it is carried and nothing renders it again. What it moves that
     another module keeps goes through that module: acting for the legacy home, it removes a
     runtime's checkout with session-checkout's remove!, and every other checkout a project
     repository records under the home with that repository's record — a review's or a probe's
     reading tree with review-tree's remove-reading!; a directory under the legacy projects/
     whose project the legacy registry does not register it moves to the mothership's
     archive/projects/ rather than its projects/; register! writes clutches.edn naming the
     mothership and, in the same write, the owner of the legacy triggers' Slack sources; it hands
     over no credential — those under the home's secrets/ move as its other files do; on a fresh machine the
     nido project is added with platform-project's add!, in a child given the mothership's
     child-env. It starts no service: it names the `bb nido:runtime:up` that brings the clutch's
     containers up."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/register! clutch/current clutch/home-of clutch/child-env
                 review-tree/remove-reading! project/add!]})
  (Operation split
    "`bb nido:clutch:split :name <clutch> :projects [<p> …]`: move a project group out of the
     current clutch into a new one. Refused, before anything is removed or moved, for a clutch
     whose core runs on its Murmur log, whose streams are not moved between logs yet. Refused
     while current answers [:legacy …], naming
     nido:clutch:adopt, so the first clutch a machine registers is adopt's mothership. Refused,
     before it moves anything, when check-registration! would refuse the new clutch's name or
     band, and when a project it leaves behind would start a Slack source the moved projects
     would — the sources each side would start being boot-intake's sources-for of those projects —
     naming the projects that share it and the ways out: add them to the
     group, or disable their trigger on that source. Refused too, before it moves anything,
     while an open recovery and a kept start failure it still owes would end on different sides —
     one moved, the other left — naming each, until they finish: a recovery reads what it owes in
     the home it was opened in, and no clutch reads another's. Refused likewise while a moved
     project's first turn queued before specs kept their paths still waits, as adopt is. What stays
     in the source keeps its reading from records that stay: before it moves anything, it keeps
     settled with start-failures' keep-settled! every kept start failure it leaves in the source
     that the source's recoveries settle, so moving the runs and journals that settled one revives
     none; and a hold keeps its reading on whichever side its failure ends: before it moves
     anything it keeps with keep-held! in the source the :session-phoned-home records of the
     recoveries it moves, narrowed to the failures it leaves, and in the child acting for the new
     clutch, keep-held! keeps the records of the recoveries it leaves, narrowed to the failures it
     moves. What it moves that another module keeps goes through that module: register! makes the new clutch and hands it the moved projects' Slack sources in the
     same write; each credential their triggers read is read with read-secret and stored with
     store-secret!, and each registry entry is read whole, removed with remove! and added whole
     with add!, the store-secret! and the add! in a child given the new clutch's child-env;
     a runtime's checkout goes through session-checkout's remove!, and every other checkout the
     moved projects' repositories record under the home, a reading tree through review-tree's
     remove-reading!; the source's port ledger drops what the moved clusters held
     with release-ports!; and the rows of the files other projects share go through their
     modules, taken in split's process and added in that child — the moved projects' session
     registry entries read with read-registry, removed with remove-many-from-registry! and added
     with upsert-registry!, their trigger breakers with take-projects! and put-records!, and their
     casualties, settled ones included, with take-projects! and put!. A file or directory kept
     for the moved projects alone it moves whole, a side chat's directory being one when
     side-chat's kept-for names a moved project."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/register! clutch/current clutch/home-of clutch/check-registration! clutch/child-env
                 intake/sources-for side-chat/kept-for
                 secrets/read-secret secrets/store-secret!
                 project/get-project project/remove! project/add!
                 review-tree/remove-reading!
                 process/release-ports!
                 sstate/read-registry sstate/remove-many-from-registry! sstate/upsert-registry!
                 brakes/take-projects! brakes/put-records!
                 casualties/take-projects! casualties/put!
                 start-failures/recoveries start-failures/discharged-ids
                 start-failures/keep-settled! start-failures/keep-held!]})
  (Operation export-cmd
    "`bb nido:clutch:export :to <dir> [:user-home <dir>] [:source-machine <dir>]`: acting for a clutch whose services, sessions and recorded
     processes are stopped, write into a new directory — never a copy of its home, which the
     import streams from where it lies — the filter it is streamed with (what is machine-local, and
     the history left on the host: stream-filter, carried-logs), its credentials as they are kept
     (whole-credential), a manifest of where it lies and was — under the user home it is told, never
     a container's own (user-home-refusal) — and each project's checkout, its sessions
     registry, and what its services last wrote, by which the import finds one that ran since; the
     copy of a home (copied-from) marked a rehearsal's. Changes nothing of the
     clutch. Fails, writing no manifest, where a service ran at any time while it was made. Run in nido's runtime on a host's home, whose processes it cannot see, refused until
     host-export-refusal finds the host's retire recorded; a retired intake's last heartbeat waited
     out (heartbeat-wait-ms), never refused for."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/current secrets/read-secret whole-credential user-home-refusal worktrees-of
                 retired-kinds-in host-export-refusal recorded-processes copied-from
                 export-exclusions measurements-line stream-filter carried-logs copy-bytes heartbeat-wait-ms]})
  (Operation whole-credential
    "A credential's value as it is carried: byte for byte, an ssh file of nido's given the last
     newline OpenSSH needs where it was kept without. Pure."
    {:signature [:=> [:catn [:svc :string] [:v :string]] :string]})
  (Operation user-home-refusal
    "Why an export is refused for the user home it was told, or nil: none told in a container, whose
     own is not the person's, or one that is no absolute directory. Pure."
    {:signature [:=> [:catn [:told [:maybe :string]] [:in-container? :boolean]] [:maybe :string]]})
  (Operation worktrees-of
    "A project's worktrees directory as its session.edn names it, for a person whose home directory
     is given. Pure."
    {:signature [:=> [:catn [:p :string] [:dir :string] [:configured [:maybe :string]] [:user-home :string]] :string]})
  (Operation heartbeat-wait-ms
    "How long an export of a retired host home waits for its intake's last heartbeat to read stale:
     none where it is stale already or was written after the retire — an intake still running. Pure."
    {:signature [:=> [:catn [:heartbeat [:maybe :int]] [:retired [:maybe :int]] [:now :int]] :int]})
  (Operation attempt-logs-left?
    "Whether an Attempt's logs stay on the host as history: only one that ended before the cutoff.
     Pure."
    {:signature [:=> [:catn [:exit-ms [:maybe :int]] [:cutoff-ms :int]] :boolean]})
  (Operation carried-logs
    "The logs of Attempts that ended lately, or wrote no exit, which an export carries although
     Attempt logs stay on the host as history."
    {:signature [:=> [:catn [:home :string] [:cutoff-ms :int]] [:vector :string]]
     :delegates [attempt-logs-left?]})
  (Operation stream-filter
    "The rsync filter a home is streamed with: what export leaves behind, every pid, lock and socket
     file by one pattern, and the history left on the host. Pure."
    {:signature [:=> [:catn [:excludes [:sequential :string]]] [:vector :string]]})
  (Operation export-exclusions
    "Every path of a home an export leaves behind: what is machine-local or retired, every checkout
     found under it, every pid, lock and socket file, and the measurements the hour tier holds
     already."
    {:signature [:=> [:catn [:home :any]] [:vector :string]]
     :delegates [metrology/left-by-a-move]})
  (Operation measurements-line
    "What an import says of the measurements left on the host the clutch left; nil where none were.
     Pure."
    {:signature [:=> [:catn [:man :map]] [:maybe :string]]})
  (Operation copy-bytes
    "How many bytes streaming a home with a filter writes, as rsync's dry run counts them."
    {:signature [:=> [:catn [:from :string] [:filter [:sequential :string]]] [:maybe :int]]
     :delegates [rsync-total-bytes]})
  (Operation rsync-total-bytes
    "The total file size rsync's stats name, as GNU rsync and the Mac's openrsync each write it, or
     nil where they name none. Pure."
    {:signature [:=> [:catn [:out [:maybe :string]]] [:maybe :int]]})
  (Operation volume-moved-at
    "The export that moved a clutch's home onto the runtime's machine volume, as that home records
     it, read through a container of the release image — or nil where there is no such volume or home;
     whatever else keeps it from being read throws, saying nothing of what the volume holds."
    {:signature [:=> [:catn [:call fn?] [:image :string] [:machine-vol :string] [:clutch :string]] [:maybe :string]]})
  (Operation import-standing
    "What an import finds of its clutch in the runtime: nothing yet, its own home moved in by an
     earlier run, none though its export says so, or one another export moved in. Pure."
    {:signature [:=> [:catn [:exported-at :string] [:marked? :boolean] [:held [:maybe :string]]] [:enum :fresh :resume :stale :held]]})
  (Operation claim-import!
    "Take a clutch for one import, before anything of it is written, by a container of a name only one
     can have, labelled with the container that holds it; or why not: another import that runs, named.
     One whose holder is gone is taken over."
    {:signature [:=> [:catn [:call fn?] [:image :string] [:clutch :string] [:from :string] [:holder :string]] :map]})
  (Operation volumes-hold
    "What a clutch's home and code volume in the runtime hold, neither made where missing, and which
     export an unfinished import was copying there; whatever keeps it from being read throws."
    {:signature [:=> [:catn [:call fn?] [:image :string] [:vols :map] [:clutch :string]] :map]})
  (Operation held-refusal
    "Why an import is refused for what the clutch's volumes hold, or nil: a home, or code its own
     interrupted run did not copy. Pure."
    {:signature [:=> [:catn [:exported-at :string] [:held :map] [:clutch :string]] [:maybe :string]]})
  (Operation code-plan
    "Where the import copies each directory :code names, decided before any is: each to the place the
     records' paths under it are relocated to and nido looks for it — or why not: two in one place,
     one named twice, a checkout not named, worktrees no copied directory accounts for where a session lay
     in them or the project names their directory (said, not refused, where neither), a directory
     whose recorded paths would point elsewhere. One may be named by the path it had at the source. For one copied from elsewhere, where the
     source had it too. Pure."
    {:signature [:=> [:catn [:man :map] [:code [:maybe :map]] [:declared [:map-of :string [:maybe :string]]]] :map]
     :delegates [worktrees-of clutch/relocator]})
  (Operation sources-argv
    "The argv that asks, before anything is copied, whether every source is there, the old home
     unused since its export and the machine volume with room for it, and then records there which
     import begins. Pure."
    {:signature [:=> [:catn [:settings :map] [:from-home [:maybe :string]] [:export :string] [:need [:maybe :int]] [:sources [:sequential :string]]] [:vector :string]]
     :delegates [import-staging]})
  (Operation import-staging
    "Where on the machine volume a home is streamed before the import moves it in by renames. Pure."
    {:signature [:=> [:catn [:clutch :string]] :string]})
  (Operation home-in-argv
    "The argv that streams a home from where it lies on the host, read-only, onto the machine
     volume, with the export's filter and then the recent Attempt logs it carries; what a failed stream
     left there removed first, then refused, before anything is written, where the volume has less
     free than the home needs and a tenth more; refused too, before the copy and after it, where a
     service ran on the old home since the export. Pure."
    {:signature [:=> [:catn [:settings :map] [:from-home :string] [:export :string] [:need [:maybe :int]]] [:vector :string]]
     :delegates [import-staging]})
  (Operation history-of
    "The history a clutch carried in reads read-only: exactly the trees of the old home it was
     streamed from that hold its Attempts' and runs' logs (launch/history-trees), as the export found
     them — nothing else of the home, nothing of the person's ~/.claude or ~/.codex. Pure."
    {:signature [:=> [:catn [:man :map]] [:maybe [:map-of :string :string]]]})
  (Operation history-drop-cmd
    "`bb nido:runtime:history:drop :clutch <c> [:names […]]`: stop a cut-over clutch reading the
     history it left on the host — its gate and role containers made again without those mounts
     (runtime/drop-history!) — after which the host directories may be deleted."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/drop-history! runtime/settings-of runtime/inspect runtime/names]})
  (Operation runtime?
    "Whether this process runs in nido's runtime."
    {:signature [:=> [:catn] :boolean]})
  (Operation host-export-refusal
    "Why an export of a home is refused for want of its host's retire, or nil: run in nido's
     runtime on a home not on its machine volume, with no retired-host.edn at its root."
    {:signature [:=> [:catn [:home :string]] [:maybe :string]]
     :delegates [runtime?]})
  (Operation cutover-casualties
    "The casualty record an import writes for the sessions registry an export carried: each
     entry's paths relocated, held as a casualty of a boot named for the export, so revive offers
     it. Pure."
    {:signature [:=> [:catn [:sessions :map] [:moves [:map-of :string :string]] [:exported-at :string]] :map]
     :delegates [clutch/relocator]})
  (Operation transcript-dir-name
    "The name a Claude conversation directory takes once the directory its session ran in moved:
     the longest move whose encoded name prefixes it, renamed to the move's target. Pure."
    {:signature [:=> [:catn [:moves [:map-of :string :string]] [:name :string]] :string]})
  (Operation agent-dirs-in-argv
    "The argv that copies what a resume and the person's own setup need of their Claude or Codex
     directory onto a clutch's claude volume, never its credentials, in a container removed once it
     ends, which names what could not be read and fails for it. Pure."
    {:signature [:=> [:catn [:settings :map] [:agent :keyword] [:dir :string]] [:vector :string]]})
  (Operation import-cmd
    "`bb nido:clutch:import :from <dir> :claim <id> [:home <dir>]`: the step of `bb nido:runtime:import` that,
     refused unless handed the claim that verb took (claim-import!), runs here a clutch another machine exported —
     its home (where the runtime's import streamed it, or an older export's own) moved into this
     machine directory, every path it names under the source's home or a
     project's checkout relocated with relocator in its files and its core store's rows (with
     core-release's relocate-store!), the files by which a repository names a moved directory and
     the links outside a working copy with them, however deep (one inside follows only
     where it is a session's worktree and untracked: else left and named), the records of a session's last rebase renamed for where
     its working copy lies here, the clutch registered with register! after check-registration!, its
     credentials stored with store-secret! in a child given its child-env — before the clutch's
     services start — every start failure it carried kept settled by the move with
     start-failures' keep-settled!, an imported mothership given the source machine as a remote
     with add-remote!, the sessions registry carried written as a casualty record of the move
     (cutover-casualties), the runtime's declarations installed where :declarations names them,
     and in nido's runtime each conversation directory renamed (transcript-dir-name). What the runtime's
     import copied is relocated to where it was copied (:copied); with :check it changes nothing and
     answers what it would refuse for. Refused on a
     machine whose directory holds a home not yet adopted, and for a project whose session.edn
     still declares a kind the runtime retired (declarations-refusal)."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/home-of clutch/check-registration! clutch/register! clutch/relocator
                 clutch/child-env clutch/add-remote! clutch/mothership secrets/store-secret!
                 start-failures/keep-settled! release/relocate-store!
                 cutover-casualties transcript-dir-name declarations-refusal]})
  (Operation retired-kinds-in
    "The built-in service kinds nido's runtime retired that a session.edn still declares. Pure."
    {:signature [:=> [:catn [:cfg [:maybe :map]]] [:vector :keyword]]})
  (Operation declarations-refusal
    "Why an import is refused for its declarations, or nil: a project whose session.edn — the
     declared one, else the carried one, by the retired kinds it still names — declares a retired kind."
    {:signature [:=> [:catn [:carried [:map-of :string [:sequential :keyword]]] [:decl [:maybe :string]] [:projects [:sequential :string]]] [:maybe :string]]
     :delegates [retired-kinds-in]})
  (Operation recorded-processes
    "Every pid a record under a home names — any file recording one — that a process holds now, as
     {:dir :file :pid}, whether that process is younger than the record, and what its entry says of
     it: when it was written, the directories and the instance it names. The records are held against
     one listing of the host's processes; refused where it gives none."
    {:signature [:=> [:catn [:home :string] [:paths [:sequential :any]]] [:vector :map]]
     :delegates [launch/sh!]})
  (Operation copied-from
    "What home a home is a copy of (a rehearsal's copy-home.sh writes copied-from.edn), or nil."
    {:signature [:=> [:catn [:home :string]] [:maybe :map]]})
  (Operation claude-json-in-argv
    "The argv that copies the person's ~/.claude.json onto a clutch's claude volume as
     .claude/nido-claude.json, which each container copies to its own HOME at start. Pure."
    {:signature [:=> [:catn [:settings :map] [:file :string]] [:vector :string]]})
  (Operation runtime-import-cmd
    "`bb nido:runtime:import :from <dir> :user <uid:gid> …`: the cutover in nido's runtime — all that
     can refuse it asked before a byte is copied, by one import at a time (claim-import!, code-plan, held-refusal, import-cmd's check,
     sources-argv), the clutch's volumes made ready, each named checkout copied onto its code volume, the export
     imported onto its machine volume in a container of the release, and the clutch brought up;
     the home streamed from where it lies (home-in-argv) and its history — the old home's Attempt
     and run logs — bound read-only into the clutch's own containers (history-of); run again after
     a failure that came once the home was moved in, resumed after the move, and refused, changing nothing, on an export the way back made stale or
     while the runtime holds the clutch another export moved in; with :claude/:codex, what a resume and the person's setup need of ~/.claude and
     ~/.codex (agent-carried), never their credential files, and with :claude-json their
     ~/.claude.json, copied onto the claude volume first."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [agent-dirs-in-argv claude-json-in-argv home-in-argv history-of measurements-line volume-moved-at import-standing
                 claim-import! code-plan volumes-hold held-refusal sources-argv]})
  (Operation moved-away-cmd
    "`bb nido:clutch:moved-away :name <c>`: once a clutch runs on another machine, refused while
     its services run, drop it from this machine's list with move-away! — for the mothership, naming where it runs now."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/clutches clutch/child-env clutch/move-away!]})
  (Operation phonehome-cmd
    "`bb nido:phonehome :kind <k> :body <text> [:asked <the person's words>]`: phone a message
     home. A :defect sent in a turn the core runs goes to lane-restore's phone-home!, which acts
     for the recovery run that turn runs in; in any other turn it is refused, and :asked is refused
     in every turn. Sent in no turn — the operator chat, a person's shell — a :defect is a person's
     report: it needs the person's words under :asked, and is handed to phonehome's send! under an
     id derived from the origin clutch, those words and the body, behind a header naming it a
     person's report, their words, the origin clutch and the release it runs; it records nothing
     and holds no cause. The verb takes no run option. Any other kind send! refuses."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [restore/phone-home! phonehome/send! phonehome/origin start-failures/running-release]}))
