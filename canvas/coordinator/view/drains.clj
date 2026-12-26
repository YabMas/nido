(ns canvas.coordinator.view.drains
  "Self-spec: `nido.coordinator.view.drains` — the drains surface, read-only."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Observed
  "What runs on a drain and on each of its slices, keyed by ws-id: for each, the Activity
   view-activity's of answered over that workstream's observation in the work plane, trusted as
   given — and :lands, who lands it where the pipeline places it to land with nothing unsettled: the
   person or nido. A workstream absent from it has nothing running and is nobody's to land."
  [:map-of :workstream/id [:map [:engagement :keyword] [:lands {:optional true} [:enum :person :nido]]]])

(Kind Landings
  "Where each drain's waiting claim stands for approving, keyed by ws-id: what lane-drain's
   claim-landing answered in the work plane, trusted as given. A drain absent from it reads as one
   whose claim could not be looked for."
  [:map-of :workstream/id [:map [:standing :keyword]]])

(Kind Need
  "One decision a drain owes the person, tagged by :kind, each kind carrying what deciding it
   needs: a claim its :design seq, the reason its :design gives, where it stands for approving, its
   own words where they are known, and the commits on main that can have landed it; an escalation its workstream and every question it asks, each with its context,
   recommendation and full options; a proposal its seq, reason, lines
   added and removed per recipe field, and its diff; a landing its slice, checks, batch, PR (nil
   where the slice's ledger records none) and the instances moved off its batch; a close the
   census at zero; a lapsed autonomy the claim it lapsed from and the current one."
  [:multi {:dispatch :kind}
   [:claim      [:map [:kind [:= :claim]] [:seq :int] [:at :any] [:summary :any] [:standing :keyword]
                 [:generics [:vector :map]] [:commits [:vector :string]]]]
   [:escalation [:map [:kind [:= :escalation]] [:ws-id :workstream/id] [:questions [:vector :map]]]]
   [:proposal   [:map [:kind [:= :proposal]] [:seq :int] [:reason :any] [:counts :any] [:diff :any]]]
   [:land       [:map [:kind [:= :land]] [:ws-id :workstream/id] [:checks :map] [:instances :any]
                 [:pr [:maybe :string]] [:moved-off :any]]]
   [:close      [:map [:kind [:= :close]] [:census :any]]]
   [:autonomy   [:map [:kind [:= :autonomy]] [:lapsed-from :int] [:claim [:maybe :int]]]]])

(Module view-drains
  "Each open drain as its surfaces show it: what it is for, where it stands, what is in flight,
   what it owes the person and who owes its next move. Pure read model — NO WRITES.

   HIDES how a drain's records, its slices' ledgers, the core's units, the census source's last
   poll and what runs (handed in, never read) are combined: each slice's board column, the
   progress figures and their base, each instance's status and the tally of them, the decisions owed the person and the
   next move. It reads positions through record-drain, never deriving one itself, and reads no
   core, pipeline or activity.

   Its interface is one value per open drain: :project, :ws-id, :charter, :position, :steps (the
   drain's phase steps), :version, :recipe, :recipes (every version, its reason and the recipe it
   replaced), :proposals (each with how it stands), :census (newest), :readings
   (every reading, each :seq :at :remaining :recipe :exempt — its exempt count, nil where it
   reported none), :start, :progress (:remaining :drained :rise :in-flight :untouched :exempt —
   :not-reported where the newest reading reported none — change since the previous reading and
   since the start, :rose?),
   :poll (the source's last read), :next-start (the plan the source would start now, or nil), :marks (landings and recipe changes, by time), :plans,
   :slices (each :ws-id :plan :instances :rests-on :position :column :landing? :landed-at :pr
   :review :unlandable :lands :cleared? :moved-off :misfits :doing :checks), :instances (each :instance :generic :element :status :by, and
   :why where its status is :exempt), :tally (instances per status, and :total),
   :misfits (every one, open or answered), :residue, :moved-out (those moved out of every batch and still due), :escalations, :claim (the claim waiting
   on the person, a claim Need, whether or not it can be approved yet), :needs (the decisions owed the
   person, each a Need), :next (:owner :why :slices), :entries (the drain's ledger, oldest
   first)."
  {:child [Observed Landings Need]}
  (Operation drain
    "Drain `drain-id` of `project` as its page shows it, with `observed` — what runs on the drain
     and on each of its slices, keyed by ws-id — and `landings` — where its waiting claim stands —
     as the work plane read them; nil when it is no drain."
    {:signature [:function
                 [:=> [:catn [:project :project/id] [:drain-id :workstream/id]] :any]
                 [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:observed Observed]] :any]
                 [:=> [:catn [:project :project/id] [:drain-id :workstream/id] [:observed Observed] [:landings Landings]] :any]]})
  (Operation drains
    "Every open drain of `project`, as `drain` reads it."
    {:signature [:function
                 [:=> [:catn [:project :project/id]] :any]
                 [:=> [:catn [:project :project/id] [:observed Observed]] :any]
                 [:=> [:catn [:project :project/id] [:observed Observed] [:landings Landings]] :any]]}))
