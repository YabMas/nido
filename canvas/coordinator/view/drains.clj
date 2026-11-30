(ns canvas.coordinator.view.drains
  "Self-spec: `nido.coordinator.view.drains` — the drains surface, read-only."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.platform.project :refer [ProjectName]]))

(Kind Observed
  "What runs on a drain and on each of its slices, keyed by ws-id: for each, the Activity
   view-activity's of answered over that workstream's observation in the work plane, trusted as
   given. A workstream absent from it has nothing running."
  [:map-of WorkstreamId [:map [:engagement :keyword]]])

(Kind Need
  "One decision a drain owes the person, tagged by :kind, each kind carrying what deciding it
   needs: an escalation its workstream and every question it asks, each with its context,
   recommendation and full options; a proposal its seq, reason, lines
   added and removed per recipe field, and its diff; a landing its slice, checks, sites, PR (nil
   where the slice's ledger records none) and the residue its clearance leaves; a close the
   census at zero and the uncovered residue."
  [:multi {:dispatch :kind}
   [:escalation [:map [:kind [:= :escalation]] [:ws-id WorkstreamId] [:questions [:vector :map]]]]
   [:proposal   [:map [:kind [:= :proposal]] [:seq :int] [:reason :any] [:counts :any] [:diff :any]]]
   [:land       [:map [:kind [:= :land]] [:ws-id WorkstreamId] [:checks :map] [:sites :any]
                 [:pr [:maybe :string]] [:residue :any]]]
   [:close      [:map [:kind [:= :close]] [:census :any] [:residue :any]]]])

(Module view-drains
  "Each open drain as its surfaces show it: what it is for, where it stands, what is in flight,
   what it owes the person and who owes its next move. Pure read model — NO WRITES.

   HIDES how a drain's records, its slices' ledgers, the core's units, the census source's last
   poll and what runs (handed in, never read) are combined: each slice's board column, the
   progress figures and their base, each site's status and the tally of them, the decisions owed the person and the
   next move. It reads positions through record-drain, never deriving one itself, and reads no
   core, pipeline or activity.

   Its interface is one value per open drain: :project, :ws-id, :charter, :position, :steps (the
   drain's phase steps), :version, :recipe, :recipes (every version, its reason and the recipe it
   replaced), :proposals (each with how it stands), :census (newest, with :groups), :readings
   (every reading, each :seq :at :remaining :recipe :exempt — its exempt-site count, nil where it
   reported none), :start, :progress (:remaining :drained :rise :in-flight :untouched :exempt —
   :not-reported where the newest reading reported none — change since the previous reading and
   since the start, :rose?),
   :poll (the source's last read), :next-start (the plan the source would start now, or nil), :marks (landings and recipe changes, by time), :plans,
   :slices (each :ws-id :plan :sites :rests-on :position :column :landing? :landed-at :pr
   :review :unlandable :cleared? :misfits :doing), :sites (each :site :area :n :status :by, and
   :why where its status is :exempt), :tally (sites per status, and :total),
   :misfits (every one, open or answered), :residue, :escalations, :needs (the decisions owed the
   person, each a Need), :next (:owner :why :slices), :entries (the drain's ledger, oldest
   first)."
  {:child [Observed Need]}
  (Operation drain
    "Drain `drain-id` of `project` as its page shows it, with `observed` — what runs on the drain
     and on each of its slices, keyed by ws-id — as the work plane read it; nil when it is no drain."
    {:signature [:function
                 [:=> [:catn [:project ProjectName] [:drain-id WorkstreamId]] :any]
                 [:=> [:catn [:project ProjectName] [:drain-id WorkstreamId] [:observed Observed]] :any]]})
  (Operation drains
    "Every open drain of `project`, as `drain` reads it."
    {:signature [:function
                 [:=> [:catn [:project ProjectName]] :any]
                 [:=> [:catn [:project ProjectName] [:observed Observed]] :any]]}))
