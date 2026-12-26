(ns canvas.coordinator.view.machine
  "Self-spec: `nido.coordinator.view.machine` — the machine as nido's work used it.

   One read model, read by a person (the dashboard's Machine page) and an agent
   (`bb nido:machine:show`): Metrology's unit-named series, each unit read as the Enclosure the core
   records under that name, with the AccountingRows of the work that ran there."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.admission :refer [GateStatus]]
            [canvas.coordinator.record.accounting :as acct]
            [fukan.common.typing.malli]))

(Kind Figure
  "One figure of the model, in one of three states: measured — a number; partial — a number with
   why its source missed part of what it counts; unavailable — why, and no number. A source that
   does not exist is never written as 0."
  [:or number?
   [:map {:closed true} [:value number?] [:partial :string]]
   [:map {:closed true} [:unavailable :string]]])

(Kind Lane
  "The kind of work a unit did, as the core's records say — a Job's JobType, a Session, the
   operator, or no one nido records — as a person sorts machine use by it."
  [:or [:enum :session :operator :unattributed] :keyword])

(Kind Owner
  "Whose a unit is, as the core's records say — the Enclosure the unit is, and the Job, Session or
   clutch operator that Enclosure belongs to, each with the owner chain the core recorded; or
   unattributed, saying why, for a unit that is no Enclosure the core records."
  [:multi {:dispatch :kind}
   [:job [:map {:closed true} [:kind [:= :job]] [:lane Lane] [:job :string] [:owners [:vector :map]]]]
   [:session [:map {:closed true} [:kind [:= :session]] [:lane [:= :session]] [:session :string]
              [:owners [:vector :map]]]]
   [:operator [:map {:closed true} [:kind [:= :operator]] [:lane [:= :operator]] [:clutch :string]]]
   [:unattributed [:map {:closed true} [:kind [:= :unattributed]] [:lane [:= :unattributed]] [:why :string]]]])

(Kind MachineWindow
  "The span a model's trends read: the last hour from raw points, or the last day or week from
   hour buckets."
  [:enum :1h :24h :7d])

(Kind Unreadable
  "A source that could not be read, and why."
  [:map {:closed true} [:unreadable :string]])

(Kind SeriesPoint
  "One stored value of a series, as gather parsed it: a raw point at the time it was sampled, or
   a tier's bucket aggregate, stamped with its start and carrying its width in milliseconds."
  [:or [:map {:closed true} [:t :int] [:v number?] [:partial {:optional true} [:= true]]]
   [:map {:closed true} [:t :int] [:width :int] [:min number?] [:max number?] [:sum number?] [:count :int]
    [:last number?] [:partial {:optional true} [:= true]]]])

(Kind WorkFacts
  "What the records hold of the work that ran, as gather parsed it: each workstream with its
   stage, when its ledger began, its units' sessions with the path Record holds for each, its
   turns and its landings; each review loop with the workstream it reviews; each trigger run with
   when it was fired and its turns, each with its status."
  [:map {:closed true}
   [:workstreams [:vector [:map {:closed true} [:project :string] [:ws-id :string] [:stage :keyword]
                           [:title [:maybe :string]] [:first-at [:maybe :int]]
                           [:sessions [:vector [:map {:closed true} [:name :string] [:cwd [:maybe :string]]]]]
                           [:turns [:vector [:map {:closed true} [:id :string] [:unit [:maybe :string]]
                                             [:status :keyword]]]]
                           [:landings [:vector [:map {:closed true} [:at :int] [:landed-as :string]
                                                [:title [:maybe :string]]]]]]]]
   [:loops [:vector [:map {:closed true} [:run-id :string] [:project :string] [:ws-id [:maybe :string]]
                     [:kind :keyword] [:status :keyword]]]]
   [:runs [:vector [:map {:closed true} [:id :string] [:project :string] [:trigger :string]
                    [:status :keyword] [:fired-at [:maybe :int]]
                    [:turns [:vector [:map {:closed true} [:id :string] [:status :keyword]]]]]]]
   [:malformed [:vector [:map {:closed true} [:source :string] [:why :string]]]]])

(Kind FleetRow
  "One of the fleet's snapshot rows as gather parsed it: the runtime its session is on, the
   session, the repl RSS the fleet judged it by, how long it has been idle and whether it is a
   candidate to stop."
  [:map {:closed true} [:instance-id :string] [:project :string] [:session :string]
   [:runtime-bytes [:maybe number?]] [:idle-ms [:maybe :int]] [:candidate? :boolean]])

(Kind MachineInput
  "What gather read: the selected window's series from one tier; every series' history over the
   store's retention, stitched from raw points for the last ten minutes, 1-minute buckets for
   the two hours before and 1-hour buckets for the rest — the coarser tier where a finer one also
   holds the span, for what a read costs; the lifecycle events over
   the retention; the records of the work that ran — workstreams with their units' sessions and
   their paths, turns, ledger landings and stage, review loops, trigger runs with their turns —
   or why they could not be read; the AccountingRows that ended in the window and the Enclosures
   the core records with whose each is, each or why it could not be read;
   and what it was handed: the fleet's snapshot rows and the gate's status. Facts only, already
   parsed: gather is where untrusted shape becomes trusted, and each stored point or bucket that
   is not a SeriesPoint, each stored event that is not one, and each AccountingRow and Enclosure
   record-accounting could not parse, is left out and listed, with where it was and why, in
   :malformed."
  [:or Unreadable
   [:map {:closed true}
    [:now :int] [:window MachineWindow] [:tier [:enum :raw :1m :1h]] [:store-from [:maybe :int]] [:store-begun-by [:maybe :int]]
    [:series [:map-of [:tuple :string :keyword [:maybe :string]] [:vector SeriesPoint]]]
    [:history [:map-of [:tuple :string :keyword [:maybe :string]] [:vector SeriesPoint]]]
    [:malformed [:vector [:map {:closed true} [:source :string] [:why :string]]]]
    [:events [:vector [:map {:closed true} [:at :int] [:unit :string] [:event [:enum :appeared :vanished]]]]]
    [:records [:or Unreadable WorkFacts]]
    [:rows [:or Unreadable [:vector acct/RowFact]]]
    [:enclosures [:or Unreadable [:map-of :string acct/EnclosureFact]]]
    [:fleet [:maybe [:map {:closed true} [:readable? :boolean] [:rows [:vector FleetRow]]
                     [:malformed [:vector [:map {:closed true} [:source :string] [:why :string]]]]]]]
    [:gate [:maybe GateStatus]]]])

(Kind UnitFigures
  "One unit as the model reads it: its name, owner and lane, whether it is live, when it appeared
   and vanished, and its figures."
  [:map [:unit :string] [:owner Owner] [:live? :boolean]
   [:appeared [:maybe :int]] [:vanished [:maybe :int]]
   [:mem-now Figure] [:mem-peak Figure] [:cpu-seconds Figure] [:cpu-seconds-window Figure]
   [:io-read Figure] [:io-write Figure]])

(Kind Rollup
  "Figures summed over a group of units — a workstream, a lane or a stage: memory now as the live
   units' current memory summed, CPU-seconds and I/O read and write summed, the largest single
   unit's peak (never a sum of peaks) and the mean memory."
  [:map [:key :any] [:units :int] [:mem-now Figure] [:largest-unit-peak Figure]
   [:cpu-seconds Figure] [:io-read Figure] [:io-write Figure] [:mean-mem Figure]])

(Kind Labelled
  "One series-holding member of a unit, by its label: a JVM by its pid, with that member's
   figures."
  [:map [:unit :string] [:owner Owner] [:label :string] [:figures [:map-of :keyword Figure]]])

(Kind Section
  "A section of the model: its rows, or why what it is read from could not be read."
  [:or [:map {:closed true} [:rows [:vector :map]]] Unreadable])

(Kind MachineModel
  "The machine as nido's work used it over one window — or why it could not be read. Every
   figure in it is a Figure; its other numbers — times, the
   values a trend plots and a spike carries, counts of units and of live scopes, and the gate's
   status — are each read or counted from what gather read, and none stands for a missing
   source. What the Jobs and Session downs of the window used is read from their AccountingRows,
   per Pipeline and per owner."
  [:or Unreadable
   [:map
    [:at :int] [:window MachineWindow] [:tier [:enum :raw :1m :1h]] [:store-from [:maybe :int]] [:store-begun-by [:maybe :int]]
    [:host [:map [:now [:map-of :keyword Figure]]
            [:trends [:vector [:map [:metric :keyword] [:points [:vector :any]]
                               [:p50 Figure] [:p95 Figure] [:max Figure]
                               [:spikes [:vector [:map [:t :int] [:v number?] [:events [:vector :map]]]]]]]]]]
    [:owners [:vector UnitFigures]]
    [:jvms [:vector Labelled]]
    [:rollups [:map [:workstreams Section] [:lanes [:vector Rollup]] [:stages Section]]]
    [:landed Section]
    [:waste [:map [:idle Section] [:failed-or-redone Section] [:failed-or-redone-cpu Figure]]]
    [:saturation [:map [:cpu-busy Figure] [:load-per-core Figure] [:psi [:map-of :keyword Figure]]
                  [:concurrency [:vector [:tuple :int :int]]]
                  [:trigger-waits Section]
                  [:queue-wait Figure] [:starved-wait Figure] [:slot-occupancy Figure]]]
    [:malformed [:vector [:map [:source :string] [:why :string]]]]
    [:gate [:maybe GateStatus]]
    [:jobs [:map [:by-pipeline Section] [:by-owner Section]]]
    [:unattributed [:map [:units :int] [:mem-now Figure] [:cpu-seconds Figure]]]]])

(Module view-machine
  "The machine as nido's work used it: what each session, run, review loop and JVM
   held and spent, rolled up per workstream, lane and stage; the cost of each landed change;
   waste and saturation — one model a person and an agent both read.

   HIDES how a unit is matched to the Enclosure the core records under the same id and to the
   AccountingRow naming it, how a lane is read off that record, which tier each window reads, the interval within which an event coincides with a spike, and
   what makes a figure partial or unavailable."
  {:child [Figure Lane Owner MachineWindow Unreadable SeriesPoint WorkFacts FleetRow MachineInput UnitFigures
           Rollup Labelled Section MachineModel]}
  (Operation container-usage
    "What each container of the runtime holds now, {container-name bytes}: the newest
     :unit/mem-bytes of each in the two minutes before now, nil where the store cannot be read —
     the usage a fleet snapshot is handed by a reader that may not read Metrology."
    {:signature [:=> [:catn [:root :string] [:now :int]] [:maybe [:map-of :string number?]]]})
  (Operation gather
    "Read what one window's model needs: the window's series and every series' history through
     read-span, the lifecycle events, and the records of the work that ran or why they could not be
     read, the AccountingRows that ended in the window and the Enclosures the core records, read
     through record-accounting — handed the fleet's snapshot, which View may not read, and the gate's status. Writes
     nothing."
    {:signature [:=> [:catn [:root :string] [:now :int] [:window MachineWindow]
                  [:context [:map [:fleet [:maybe [:map [:readable? :boolean] [:rows [:vector :map]]]]] [:gate [:maybe GateStatus]]]]]
                 MachineInput]
     :delegates [acct/rows acct/enclosures]})
  (Operation model
    "The machine model of one window, a pure function of what gather read."
    {:signature [:=> [:catn [:input MachineInput]] MachineModel]})
  (Operation owner-of
    "Whose a unit is, from the Enclosure the core records under the unit's name and the Job,
     Session or clutch operator it records that Enclosure for; unattributed, saying why, for a unit
     no recorded Enclosure is. Never decoded from the name."
    {:signature [:=> [:catn [:unit :string] [:enclosures [:map-of :string acct/EnclosureFact]]] Owner]}))
