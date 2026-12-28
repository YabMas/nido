(ns canvas.session.casualties
  "Self-spec: `nido.session.casualties` — the sessions that died with the host."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.process :as process]
            [canvas.session.state :as sstate :refer []]
            [fukan.common.typing.malli]))

(Kind Casualty
  "One session that died with the host, as its stored entry parses: the boot it died at, its
   project, its worktree, when it was registered — nil when the entry carries no readable time —
   and the runtime key and session name it was registered under, each nil when the entry has none.
   A workstream's runtime is keyed by its workstream id; a session a workstream took while it ran
   stays on its own runtime until its next down, so the key alone does not say whose it is.
   :key names the session — its project and name, or the instance where the entry names no session —
   since the sessions of one workstream share an instance. An owed one (`unsettled`) also carries :lost-at, when it was lost: the stop of its own container
   where a dockerd restart held it (each container's own, though one record holds every stop of a
   minute), else its record's instant — the host boot, or the export that carried it here."
  [:map [:boot-id :string] [:instance-id :session/instance-id]
        [:key [:or :session/instance-id [:tuple :string :string]]] [:project :string] [:worktree Path]
        [:registered-at [:maybe :string]] [:runtime-key [:maybe :string]] [:session [:maybe :string]]
        [:lost-at {:optional true} :string]])

(Kind CasualtyRecord
  "One boot's record as it is persisted: the boot, the registry entries held for it verbatim —
   the only account of each session the prune does not outlive — and what a revive has settled,
   each marked by its session's key; a record from before each session had a casualty of its own
   holds instance ids there, which are read still. Read back only through this shape, each entry parsed to a Casualty — a file that
   does not parse is reported as unreadable, never taken as empty."
  [:map [:boot [:map [:id :string] [:began-at :string]]]
        [:casualties [:vector [:map [:instance-id :session/instance-id] [:entry :map]]]]
        [:settled [:set [:or :session/instance-id [:tuple :string :string]]]]])

(Kind Holding
  "What holding the pre-boot entries answered. :held names what the record now holds; :failed says
   it could not be written, so a caller removing pre-boot entries must not; :no-boot says the host
   boot could not be read, so nothing could be classified."
  [:or
   [:map [:outcome [:enum :held]] [:held [:vector Casualty]]]
   [:map [:outcome [:enum :failed]] [:error :string]]
   [:map [:outcome [:enum :no-boot]]]])

(Kind Unsettled
  "The casualties still owed a revive, the records that could not be read or hold an entry that
   does not parse to a Casualty, and, by session, when the newest loss a revive or a dismiss
   answered began."
  [:map [:casualties [:vector Casualty]] [:unreadable [:vector Path]]
        [:settled {:optional true} [:map-of [:tuple :string :string] :string]]])

(Module session-casualties
  "Which sessions were up when the host went down, kept past the housekeeping that clears them.

   A registry entry registered before the current host boot died with the host, whatever else is
   true of it: nothing registered then can still be running. An entry with no readable
   registration time is taken as registered before it, as the prune already takes it as old. That
   test is the one thing this module decides, and it is what the prune never drew — to the prune a
   boot reads as a crash. The record is kept apart from the per-instance state root, so the reclaim
   that deletes an instance's state cannot delete the account of it.

   What it stores is only what cannot be recomputed: the entries as they were, and which of them a
   revive has settled. Whether a casualty is still unsettled is derived each time it is asked — its
   worktree still exists, no revive settled it, and no registry entry registered after its boot
   names that session."
  {:child [Casualty CasualtyRecord Holding Unsettled]}
  (Operation pre-boot? "Whether a registry entry was registered before the host boot."
    {:signature [:=> [:catn [:entry :map] [:boot [:maybe :map]]] :boolean]})
  (Operation record!
    "Hold every pre-boot entry among those given in the current boot's record. Idempotent per
     session and boot."
    {:signature [:=> [:catn [:entries [:sequential :map]]] Holding]
     :delegates [pre-boot? process/host-boot sstate/casualties-dir]})
  (Operation stopped
    "The registry entries whose session's container the runtime stopped with no word to nido — a
     Docker daemon restart, which leaves the host boot as it was — each with the boot of its stop.
     Pure."
    {:signature [:=> [:catn [:entries [:sequential :map]] [:states [:map-of :string :map]] [:now-ms :int]]
                 [:sequential [:tuple :map :map]]]})
  (Operation record-stopped!
    "Hold each stopped entry in its stop's record, as record! holds a reboot's."
    {:signature [:=> [:catn [:pairs [:sequential [:tuple :map :map]]]] Holding]
     :delegates [sstate/casualties-dir]})
  (Operation unsettled "Every casualty of every boot that is still owed a revive."
    {:signature [:=> [:catn] Unsettled]
     :delegates [sstate/casualties-dir sstate/read-registry]})
  (Operation take-projects!
    "Remove every casualty of the named projects, settled or not, from every boot's record and
     answer, per boot, the part of its record they made up — their entries verbatim and which of
     them were settled — split's half in the clutch it moves them out of."
    {:signature [:=> [:catn [:projects [:sequential :string]]] [:vector CasualtyRecord]]
     :delegates [sstate/casualties-dir]})
  (Operation put!
    "Add the records take-projects! answered, each into its boot's record as it was, settled
     marks included — split's half, in a child acting for the clutch they move into."
    {:signature [:=> [:catn [:records [:vector CasualtyRecord]]] :any]
     :delegates [sstate/casualties-dir]})
  (Operation settle!
    "Mark casualties settled — brought up or reopened by a revive, or dismissed by a person —
     answering whether the mark was written."
    {:signature [:=> [:catn [:casualties [:sequential Casualty]]] :boolean]
     :delegates [sstate/casualties-dir]}))
