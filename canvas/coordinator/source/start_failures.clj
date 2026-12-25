(ns canvas.coordinator.source.start-failures
  "Self-spec: `nido.coordinator.source.start-failures` — a source plugin.

   Named for what it polls rather than for the session substrate it reads: a module named
   `source-session-failure` would suffix-match `nido.session.failure` as well as this namespace,
   and a module pairing two namespaces is ambiguous."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.recovery :as recovery]
            [canvas.coordinator.record.records :as records]
            [canvas.coordinator.source.core :as source]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module source-start-failures
  "The `:session-failure` source: kept session-start failures nothing has recovered yet, one
   arrival per cause.

   An arrival rather than a direct fire from where the start failed, because the session substrate
   cannot reach the queue and because one cause failing five sessions is one thing to recover, not
   five. Every clutch's intake host runs it once, for its built-in recovery trigger, over all that
   clutch's registered projects, and fires each event as one recovery run of the recover-session
   skill, filed under the event's :project — the project of the cause's earliest owed failure. A recovery is such a run, its
   records what that run did; a recovery from before runs is read as one from its archived holder.
   Owed is DERIVED on every poll: a failure stops being owed when a recovery run records it
   restored or withdrawn, or when a recovery that named it closed — a person's dismissal of the run
   in the recovery journal of the project it is filed under, or an archived recovery's own close —
   or when a split kept it settled with keep-settled!, as a split leaves a settled failure in the
   source clutch and moves the runs that settled it. Nothing else marks a failure as handled, so a
   recovery that dies or gives up leaves its failures owed and the cause is fired again.

   PACED PER CAUSE, not braked per trigger. A breaker counts a trigger, so one cause whose recovery
   keeps failing would silence the recovery of every other; here a cause waits a delay that doubles
   with each consecutive recovery run that ended leaving it owed, up to a declared ceiling, and the
   other causes are untouched. A cause whose owed failures a recovery has all recorded phoned home
   as a nido-source defect, under a release built from the source the clutch runs now, is held: no
   event is emitted for it until the clutch runs a release built from other source, so one defect
   is not phoned home on every delay, nor again by a reinstall of the same code.
   A failure a split left in this clutch while moving the recovery that recorded its hold, or
   moved into it while leaving that recovery behind, stays held by the record keep-held! kept
   here. A failure is held under a release when any record names it under that release.

   It never emits for a failure whose origin is a Run this source fired, from before runs — a
   recovery whose own session cannot start is not something another recovery could fix."
  (Operation duration-ms "A declared duration — 90s, 2m, 1h, 1d — in milliseconds, or nil."
    {:signature [:=> [:catn [:s :string]] [:maybe :int]]})
  (Operation pacing
    "The pacing a :session-failure source config declares, in milliseconds, with the defaults."
    {:signature [:=> [:catn [:source-config [:maybe :map]]] :map] :delegates [duration-ms]})
  (Operation failed-in-a-row
    "How many of a cause's recovery runs ended leaving it owed — failed, or stopped for a person —
     at the end of the list."
    {:signature [:=> [:catn [:runs [:vector :map]]] :int]})
  (Operation pacing-runs
    "The runs that pace a cause, oldest first: every recovery run of it."
    {:signature [:=> [:catn [:recoveries [:vector :map]] [:cause :string]] [:vector :map]]})
  (Operation due-at
    "When a cause may next be recovered — nil when it may be at any time. After k consecutive
     failures, the last one's end plus one poll interval doubled k-1 times, capped at the ceiling."
    {:signature [:=> [:catn [:runs [:vector :map]] [:pacing :map]] :any]
     :delegates [failed-in-a-row]})
  (Operation recoveries
    "Every recovery of the current clutch as data, oldest first — one per recovery run filed under
     any of its registered projects, a recovery from before runs read from its archived holder: its
     cause, whether and when it ended, the failures named on it and those it settled, its runs, and
     its records by kind; and, as one closed recovery with no runs, naming and settling them, the
     failures a split kept settled in this clutch, holding as its :session-phoned-home records
     those it kept held here."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [recovery/recoveries]})
  (Operation keep-settled!
    "Keep the failures given settled in the current clutch's home, whatever becomes of the
     recoveries that settled them: what nido:clutch:split calls for the kept failures it leaves
     settled in the source clutch, before it moves the runs and journals of the projects it moves."
    {:signature [:=> [:catn [:failure-ids [:set :string]]] :any]})
  (Operation keep-held!
    "Keep the :session-phoned-home records given in the current clutch's home, whatever becomes of
     the recoveries that recorded them, so each failure they name stays held under its release:
     what nido:clutch:split calls in the source clutch, before it moves anything, for the records
     of the recoveries it moves narrowed to the failures it leaves there, and in the new clutch for
     the records of the recoveries it leaves narrowed to the failures it moves."
    {:signature [:=> [:catn [:phoned [:sequential :map]]] :any]})
  (Operation owed
    "The failures still owed a recovery: not settled, and not the start of a recovery Run from
     before runs."
    {:signature [:=> [:catn [:failures [:vector :map]] [:recoveries [:vector :map]]] [:vector :map]]
     :delegates [recovery/owed]})
  (Operation discharged-ids
    "The ids of every failure settled — recorded restored or withdrawn by a recovery run, or named
     by a recovery that closed — known without opening a record."
    {:signature [:=> [:catn [:recoveries [:vector :map]]] [:set :string]]
     :delegates [recovery/discharged-ids]})
  (Operation kept-index
    "Every start failure the core holds for the clutch's projects, oldest first: the index a reader
     that must be told when one is kept reads, instead of the kept failures' files."
    {:signature [:=> [:catn] [:vector :map]]})
  (Operation observe!
    "Record in the core, once each, every kept failure it does not hold yet, on its project's
     recovery journal: the process whose start failed may not reach the core, so the one watching
     what is kept records it. Answers the ids it recorded."
    {:signature [:=> [:catn] [:vector :string]]
     :delegates [kept-index]})
  (Operation undischarged-failures
    "Every kept failure the core holds and no recovery settled, each read whole from where it was
     kept; settled records stay unopened."
    {:signature [:=> [:catn [:recoveries [:vector :map]]] [:vector :map]]
     :delegates [discharged-ids kept-index]})
  (Operation owed-index
    "The core's records of the failures still owed a recovery — what `owed` keeps, read from the
     core alone, so a surface reading it is told when one is kept or settled."
    {:signature [:=> [:catn [:recoveries [:vector :map]]] [:vector :map]]
     :delegates [owed kept-index]})
  (Operation owed-failures "The failures the current clutch's recoveries still owe, read now."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [recoveries undischarged-failures owed]})
  (Operation in-flight?
    "Whether a recovery of a cause is in flight: a recovery run of it starting or running."
    {:signature [:=> [:catn [:recoveries [:vector :map]] [:cause :string]] :boolean]})
  (Operation due?
    "Whether a cause may be recovered now, given the runs that pace it: always when the latest did
     not end leaving it owed, else once the doubled delay since the last has passed."
    {:signature [:=> [:catn [:runs [:vector :map]] [:now :any] [:pacing :map]] :boolean]
     :delegates [due-at]})
  (Operation release-source
    "The source a release name was built from: the commit its name ends in, a release being named
     <yyyyMMdd>-<HHmmss>-<commit>. Two releases of one source answer the same."
    {:signature [:=> [:catn [:release [:maybe :string]]] [:maybe :string]]
     :delegates [recovery/release-source]})
  (Operation held
    "Which failures are held under the release the clutch runs: those a recovery's
     :session-phoned-home names under a release whose release-source is that release's. A held
     failure is not restored, whatever else its cause owes, until the clutch runs a release built
     from other source."
    {:signature [:=> [:catn [:recoveries [:vector :map]] [:ids [:sequential :string]] [:release [:maybe :string]]]
                 [:set :string]]
     :delegates [recovery/held]})
  (Operation held?
    "Whether failures are all held under the release the clutch runs, and there are some: a cause
     whose owed failures all are is not recovered."
    {:signature [:=> [:catn [:recoveries [:vector :map]] [:ids [:sequential :string]] [:release [:maybe :string]]]
                 :boolean]
     :delegates [held]})
  (Operation running-release
    "The release the clutch runs now, as its core recorded it when it last started, or nothing when
     no core recorded one; holds read it through release-source."
    {:signature [:=> [:catn] [:maybe :string]]
     :delegates [records/running-release]})
  (Operation recoveries-in-core
    "Every recovery as recoveries answers it, without its cause, read from the core alone: what the
     failure gate reads, so that it opens no kept failure."
    {:signature [:=> [:catn] [:vector :map]]
     :delegates [recovery/recoveries]})
  (Operation waiting-on
    "What a poll must wait for before it can tell what is owed and held, or nothing: the kept
     import while a split's hand-off files are not yet recorded in the core, and the running
     release while the core has recorded none."
    {:signature [:=> [:catn] [:maybe :keyword]]
     :delegates [running-release]})
  (Operation record-kept!
    "Record in the core what a split handed the clutch to keep — the failures it kept settled and
     the holds it kept — as one :recovery-kept record on each failure's project's recovery journal,
     then set the files it handed them in aside; a journal already holding the same record takes
     none. Answers how many projects took one, or nothing when there was nothing to record or the
     core is away."
    {:signature [:=> [:catn] [:maybe :int]]
     :delegates [kept-index]})
  (Operation recovery-events
    "One event per cause among owed failures that is due and not held, naming every owed failure of it, under an
     id keyed by the cause, its earliest owed failure and how many recovery runs it has had — the
     key a run is started under, so a re-emitted fire is answered and a retry is a new run."
    {:signature [:=> [:catn [:owed [:vector :map]] [:recoveries [:vector :map]] [:now :any] [:pacing :map]]
                 [:vector :map]]
     :delegates [in-flight? due? pacing-runs held?]})
  (Operation poll-once!
    "One iteration: derive the owed failures, emit the due causes' events, return the state to
     persist."
    {:signature [:=> [:catn [:source-config :map] [:emit-fn :any]] :map]
     :delegates [recoveries undischarged-failures owed recovery-events]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs each pass,
     and the handle answers {:stop!} to the host (and :poll-now! to a test)."
    {:signature [:function [:=> [:catn [:source-config :map] [:deliver :any]] :map] [:=> [:catn [:source-config :map] [:deliver :any] [:opts :map]] :map]]
     :delegates [poll-once! source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]})
  (Claim recovers-only-kept-failures
    "The recovery source emits a recovery only for failures session-failure keeps: a start that failed and was not kept there sets off none."
    {:evidence "round" :kind "guarantee" :source "judged"}))
