(ns canvas.tasks.nido-clutch
  "Self-spec: `tasks.nido-clutch` — the bb task entry points for clutches.

   A COMPOSITION ROOT: listing the machine's clutches, making the mothership, from the legacy
   ~/.nido or on a fresh machine, splitting a project group out of a clutch into a new one, and phoning home."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.phonehome :as phonehome]
            [canvas.platform.secrets :as secrets]
            [canvas.platform.project :as project]
            [canvas.platform.process :as process]
            [canvas.core.store :as store]
            [canvas.coordinator.daemon.lifecycle :as lifecycle]
            [canvas.session.provisioning :as provisioning]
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
     another module keeps goes through that module: acting for the legacy home, it removes today's units with the supervisor's uninstall!, and a
     runtime's checkout with session-checkout's remove!, and every other checkout a project
     repository records under the home with that repository's record — a review's or a probe's
     reading tree with review-tree's remove-reading!; a directory under the legacy projects/
     whose project the legacy registry does not register it moves to the mothership's
     archive/projects/ rather than its projects/; register! writes clutches.edn naming the
     mothership and, in the same write, the owner of the legacy triggers' Slack sources; and in a
     child given the mothership's child-env, each legacy Keychain credential is moved by
     adopt-legacy-secrets!, the one operation that writes a credential for an adoption — a move it
     fails fails the adoption once the rest is done, and `:secrets true` on an adopted machine runs
     it again, and nothing else; on a fresh machine the nido project is added with platform-project's add!, and the services
     are installed by nido:core:install, each in that child too."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/register! clutch/current clutch/home-of clutch/child-env secrets/adopt-legacy-secrets!
                 lifecycle/uninstall! provisioning/remove! review-tree/remove-reading! project/add!]})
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
     while an open review-loop analysis run and the run directory it reads as its evidence, or an
     open recovery and a kept start failure it still owes, would end on different sides — one
     moved, the other left — naming each, until they finish: each reads what it depends on in the
     home it was opened in, and no clutch reads another's. Refused likewise while a moved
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
     remove-reading!; the core store's rows move with
     move-workstreams!, in a JVM; the source's port ledger drops what the moved clusters held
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
                 project/get-project project/remove! project/add! provisioning/remove!
                 review-tree/remove-reading!
                 store/move-workstreams! process/release-ports!
                 sstate/read-registry sstate/remove-many-from-registry! sstate/upsert-registry!
                 brakes/take-projects! brakes/put-records!
                 casualties/take-projects! casualties/put!
                 start-failures/recoveries start-failures/discharged-ids
                 start-failures/keep-settled! start-failures/keep-held!]})
  (Operation export-cmd
    "`bb nido:clutch:export :to <dir>`: acting for a clutch whose services, sessions and recorded
     processes are stopped, write into a new directory a copy of its home less what is
     machine-local, its credentials read with read-secret, and a manifest of where it was and each
     project's checkout — what another machine's import needs. Changes nothing of the clutch.
     Refused for a clutch whose core runs on its Murmur log, which import would refuse."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/current secrets/read-secret]})
  (Operation import-cmd
    "`bb nido:clutch:import :from <dir>`: run here a clutch another machine exported — its home
     moved into this machine directory, every path it names under the source's home or a
     project's checkout relocated with relocator in its files and core-store rows, the clutch
     registered with register! after check-registration!, its credentials stored with store-secret!
     in a child given its child-env, an imported mothership given the source machine as a remote
     with add-remote!, and its services installed. Refused for an export whose core runs on its
     Murmur log, whose rows are not relocated yet, and on a machine whose directory holds a home
     not yet adopted."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/home-of clutch/check-registration! clutch/register! clutch/relocator
                 clutch/child-env clutch/add-remote! clutch/mothership secrets/store-secret!]})
  (Operation moved-away-cmd
    "`bb nido:clutch:moved-away :name <c>`: once a clutch runs on another machine, remove its
     units here with the supervisor's uninstall!, in a child given its child-env, and drop it from
     this machine's list with move-away! — for the mothership, naming where it runs now."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/clutches clutch/child-env clutch/move-away! lifecycle/uninstall!]})
  (Operation phonehome-cmd
    "`bb nido:phonehome :kind <k> :body <text> [:asked <the person's words>]`: phone a message
     home. A :defect sent in a turn the core runs goes to lane-restore's phone-home!, which acts
     for the recovery run that turn runs in; in any other turn it is refused, and :asked is refused
     in every turn. Sent in no turn — the operator chat, a person's shell — a :defect is a person's
     report: it needs the person's words under :asked, and is handed to phonehome's send! under an
     id derived from the origin clutch, those words and the body, behind a header naming it a
     person's report, their words, the origin clutch and the release it runs; it records nothing
     and holds no cause. The verb takes no run option. A :daily-report is handed to send!; any
     other kind send! refuses."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [restore/phone-home! phonehome/send! phonehome/origin start-failures/running-release]}))
