(ns canvas.coordinator.view.machine
  "Self-spec: `nido.coordinator.view.machine` — the machine as nido's work used it.

   One read model, read by a person (the dashboard's Machine page) and an agent
   (`bb nido:machine:show`): Metrology's unit-named series joined to the work that caused them."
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
  "The kind of work a unit did, as its name says — what its owner is, as a person sorts machine
   use by it. A workstream's turn is one lane: a run scope's name does not say whether its turn
   is the conductor's or a unit's."
  [:enum :workstream-turn :review-loop :trigger-run :runtime-service :database
   :fukan-check :nido-service :enclosure :unattributed])

(Kind Owner
  "Whose a unit is, as its name says — one alternative per lane, each carrying exactly the keys
   that join it to nido's records. A runtime service's :runtime-key is absent for a runtime on
   the project's own checkout, whose instance id is the bare project name. An Enclosure's unit is
   read by the Owner its id names, which is the unit name metrology records it under."
  [:multi {:dispatch :lane}
   [:workstream-turn [:map {:closed true} [:lane [:= :workstream-turn]] [:project :string] [:ws-id :string] [:turn :string] [:run :int]]]
   [:trigger-run [:map {:closed true} [:lane [:= :trigger-run]] [:project :string] [:trigger-run :string] [:turn :string] [:run :int]]]
   [:review-loop [:map {:closed true} [:lane [:= :review-loop]] [:loop :string]]]
   [:runtime-service [:map {:closed true} [:lane [:= :runtime-service]] [:project :string] [:runtime-key {:optional true} :string] [:service :string]]]
   [:database [:map {:closed true} [:lane [:= :database]] [:home :string] [:cluster :string]]]
   [:fukan-check [:map {:closed true} [:lane [:= :fukan-check]] [:verb :string] [:worktree :string]]]
   [:nido-service [:map {:closed true} [:lane [:= :nido-service]] [:service [:enum "core" "intake" "dashboard"]]]]
   [:enclosure [:map {:closed true} [:lane [:= :enclosure]] [:class [:enum :job :session :operator]]
                [:owner-kind :keyword] [:owner-id :string] [:truncated {:optional true} :boolean]]]
   [:unattributed [:map {:closed true} [:lane [:= :unattributed]] [:why :string]]]])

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
   or why they could not be read;
   and what it was handed: the fleet's snapshot rows and the gate's status. Facts only, already
   parsed: gather is where untrusted shape becomes trusted, and each stored point or bucket that
   is not a SeriesPoint, and each stored event that is not one, is left out and listed, with
   where it was and why, in :malformed."
  [:or Unreadable
   [:map {:closed true}
    [:now :int] [:window MachineWindow] [:tier [:enum :raw :1m :1h]] [:store-from [:maybe :int]] [:store-begun-by [:maybe :int]]
    [:series [:map-of [:tuple :string :keyword [:maybe :string]] [:vector SeriesPoint]]]
    [:history [:map-of [:tuple :string :keyword [:maybe :string]] [:vector SeriesPoint]]]
    [:malformed [:vector [:map {:closed true} [:source :string] [:why :string]]]]
    [:events [:vector [:map {:closed true} [:at :int] [:unit :string] [:event [:enum :appeared :vanished]]]]]
    [:records [:or Unreadable WorkFacts]]
    [:rows {:optional true} [:or Unreadable [:vector acct/RowFact]]]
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
  "One series-holding member of a unit, by its label: a JVM by its pid, a database by its name,
   with that member's figures."
  [:map [:unit :string] [:owner Owner] [:label :string] [:figures [:map-of :keyword Figure]]])

(Kind Section
  "A section of the model: its rows, or why what it is read from could not be read."
  [:or [:map {:closed true} [:rows [:vector :map]]] Unreadable])

(Kind MachineModel
  "The machine as nido's work used it over one window — or why it could not be read. Every
   figure in it is a Figure ([figures-say-what-they-lack]); its other numbers — times, the
   values a trend plots and a spike carries, counts of units and of live scopes, and the gate's
   status — are each read or counted from what gather read, and none stands for a missing
   source. What the Jobs and Session downs of the window used is read from their AccountingRows,
   per Pipeline and per owner [accounting-is-the-read]."
  [:or Unreadable
   [:map
    [:at :int] [:window MachineWindow] [:tier [:enum :raw :1m :1h]] [:store-from [:maybe :int]] [:store-begun-by [:maybe :int]]
    [:host [:map [:now [:map-of :keyword Figure]]
            [:trends [:vector [:map [:metric :keyword] [:points [:vector :any]]
                               [:p50 Figure] [:p95 Figure] [:max Figure]
                               [:spikes [:vector [:map [:t :int] [:v number?] [:events [:vector :map]]]]]]]]]]
    [:owners [:vector UnitFigures]]
    [:jvms [:vector Labelled]] [:databases [:vector Labelled]]
    [:rollups [:map [:workstreams Section] [:lanes [:vector Rollup]] [:stages Section]]]
    [:landed Section]
    [:waste [:map [:idle Section] [:failed-or-redone Section] [:failed-or-redone-cpu Figure]]]
    [:saturation [:map [:cpu-busy Figure] [:load-per-core Figure] [:psi [:map-of :keyword Figure]]
                  [:concurrency [:vector [:tuple :int :int]]]
                  [:trigger-waits Section]
                  [:turn-queue-wait Figure] [:admission-wait Figure] [:slot-occupancy Figure]]]
    [:malformed [:vector [:map [:source :string] [:why :string]]]]
    [:gate [:maybe GateStatus]]
    [:jobs [:map [:by-pipeline Section] [:by-owner Section]]]
    [:unattributed [:map [:units :int] [:mem-now Figure] [:cpu-seconds Figure]]]]])

(Module view-machine
  "The machine as nido's work used it: what each session, run, review loop, JVM and database
   held and spent, rolled up per workstream, lane and stage; the cost of each landed change;
   waste and saturation — one model a person and an agent both read.

   HIDES how a unit name becomes an owner and a lane, how series are joined to the records,
   which tier each window reads, the interval within which an event coincides with a spike, and
   what makes a figure partial or unavailable."
  {:child [Figure Lane Owner MachineWindow Unreadable SeriesPoint WorkFacts FleetRow MachineInput UnitFigures
           Rollup Labelled Section MachineModel]}
  (Operation gather
    "Read what one window's model needs: the window's series and every series' history through
     read-span, the lifecycle events, and the records of the work that ran or why they could not be
     read, the AccountingRows that ended in the window — handed the fleet's snapshot, which View may not read, and the gate's status. Writes
     nothing."
    {:signature [:=> [:catn [:root :string] [:now :int] [:window MachineWindow]
                  [:context [:map [:fleet [:maybe [:map [:readable? :boolean] [:rows [:vector :map]]]]] [:gate [:maybe GateStatus]]]]]
                 MachineInput]})
  (Operation model
    "The machine model of one window, a pure function of what gather read."
    {:signature [:=> [:catn [:input MachineInput]] MachineModel]})
  (Operation owner-of
    "Whose a unit is, from its name alone."
    {:signature [:=> [:catn [:unit :string]] Owner]}))
