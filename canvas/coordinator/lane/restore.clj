(ns canvas.coordinator.lane.restore
  "Self-spec: `nido.coordinator.lane.restore` — bringing back what a failed session start stopped."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.project :refer [ProjectName]]
            [canvas.platform.phonehome :as phonehome]
            [canvas.coordinator.source.start-failures :as start-failures]
            [canvas.coordinator.record.workstream :as workstream]
            [fukan.common.typing.malli]))

(Module lane-restore
  "Bring back what a failed session start stopped.

   What a person was working in comes back up HERE, in the process running the restore — the
   recovery's own session, never the daemon: when the failure was a defect a recovery has just
   fixed, a bring-up the daemon performed would run the code that failed.

   A start kept on behalf of a Run or a reply's turn is withdrawn: the core runs every turn, and a
   turn whose session did not come up ended failed there, so nothing is left here to continue."

  (Operation continuation
    "What continues a failed start once its session is up: nothing for a person's start. Withdrawn
     for a start made for a Run or a reply's turn, or one naming a session `up!` now refuses —
     restoring it could only be refused again, and a refusal is not a failure, so it would stay
     owed forever. Withdrawn, naming :no-person, for a start kept as a person's in a session
     nobody typed a prompt in within the day before it failed — restoring it brings up what nobody
     works in. When the prompt log cannot be read it answers :unread and the failure is left
     :not-restored, still owed — an unreadable log says nothing about who typed."
    {:signature [:=> [:catn [:failure :map] [:facts :map]] :map]})
  (Operation restore!
    "Restore every failure of a recovery run's cause still owed but those held under the release
     the clutch runs, and record one :session-restored on the run saying what happened to each.
     Refuses for a run that is not a recovery, or has recorded no :session-diagnosis, or whose
     cause's owed failures are all held."
    {:signature [:=> [:catn [:project ProjectName] [:run-key :string]] :map]
     :delegates [continuation workstream/of-session]})
  (Operation recovery-run-key
    "The core key of the run the calling turn runs in, or nothing — never a run a caller names, so
     what acts for a recovery run is that run's own turn."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation phone-home!
    "Phone home the defect in nido's source that the recovery run the calling turn runs in
     (recovery-run-key) diagnosed — it takes no run from its caller: first record on the run a
     :session-phoned-home naming its cause's owed failures, the release the clutch runs and the
     defect with the id it is sent under — derived from the cause, the release's source
     (start-failures' release-source) and the clutch phoning it home, so a retry, or a reinstall of
     the same code, names the same message and writes no second record, while the same defect
     from another clutch reaches the mothership as a message of its own [recovery-in-every-clutch] — and only once that is written hand it to
     phonehome's send! under that id. Refuses in a process running in no turn, for a run that is
     not a recovery, one not diagnosed a nido defect, a cause that owes nothing, and a clutch that
     runs no release."
    {:signature [:=> [:catn [:body :string]] :map]
     :delegates [recovery-run-key phonehome/send! phonehome/origin start-failures/owed-failures
                 start-failures/running-release start-failures/release-source]})
  (Operation hand-off-phoned-home!
    "Hand to phonehome's send! again, under its recorded id, every defect a :session-phoned-home of
     the clutch's recoveries names under a release built from the source the clutch runs now — so a
     send a crash cut off after its record is still made, and one already handed off changes
     nothing."
    {:signature [:=> [:catn] [:vector :string]]
     :delegates [phonehome/send! start-failures/recoveries start-failures/running-release
                 start-failures/release-source]})
  (Operation dismiss!
    "Record a person's dismissal of a recovery run in the project's recovery journal, settling every
     failure it named without restoring it. Refuses for a run that is no recovery, one still queued
     or running, and one already settled — so two dismissals of one run record one."
    {:signature [:=> [:catn [:project ProjectName] [:run-id :string] [:note [:maybe :string]]] :map]}))
