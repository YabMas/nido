(ns canvas.core.landing
  "Self-spec: `nido.core.landing` — the landing queue's rules, pure."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind LandingOutcome
  "How one landing attempt ended, one of three. :landed names the commit main took and the tests
   that passed only when rerun. :needs-work says by :cause what only a change to the work can
   settle, with the words its worker reads. :interrupted says by :cause that the attempt ended
   with no answer about the change. :ms is what each part of the attempt took."
  [:multi {:dispatch :outcome}
   [:landed [:map {:closed true}
             [:outcome [:= :landed]] [:commit :string]
             [:flaky [:vector [:map {:closed true} [:ns :string] [:test :string]]]]
             [:ms [:map-of :keyword :int]]]]
   [:needs-work [:map {:closed true}
                 [:outcome [:= :needs-work]]
                 [:cause [:enum :conflict :check-refused :claim-refuted :claim-unjudged :tests-red
                          :nothing-to-land :gate-failed]]
                 [:words :string]
                 [:ms [:map-of :keyword :int]]]]
   [:interrupted [:map {:closed true}
                  [:outcome [:= :interrupted]]
                  [:cause [:enum :core-unreachable :timed-out :cancelled :unreadable :not-started :never-fits :died]]
                  [:words :string]
                  [:ms [:map-of :keyword :int]]]]])

(Kind QueuedLanding
  "One change in the landing queue: its unit, its place — the log position of the Land that queued
   it — and the step it is at. :onto and :tip are the main it was prepared against and the arc's
   tip then; :interrupted counts its interruptions in a row; :retry-at is when a backoff ends;
   :words is why it last left a step unfinished; :pushing is the commit an admitted push names."
  [:map {:closed true}
   [:unit :string] [:place :int]
   [:step [:enum :waiting :preparing :ready :landing :pushing :needs-work :asks-person]]
   [:onto {:optional true} :string] [:tip {:optional true} :string]
   [:interrupted :int] [:retry-at {:optional true} :int]
   [:words {:optional true} :string] [:pushing {:optional true} :string]])

(Kind UpgradeOwed
  "An upgrade the services owe, for all the unpaid landings or for the older of them: the newest
   commit it pays for, when the oldest landed, whether the dashboard alone is owed and, once a try
   started no upgrade, how many in a row did not, when the next one is due and why the last one did
   not start."
  [:map {:closed true} [:commit :string] [:since :int] [:dashboard-only :boolean]
   [:tries {:optional true} :int] [:retry-at {:optional true} :int] [:words {:optional true} [:maybe :string]]])

(Module core-landing
  "The landing queue's rules: how a queued change moves from step to step, in what order changes
   stand, which steps are owed now, and when the upgrade the landings owe is due. Pure: core-domain
   folds the queue and refuses what these rules refuse, core-buffer opens the Jobs they owe.

   HIDES the table of steps, what each outcome does to a place in the queue, how a second
   interruption differs from a first, and how long an upgrade may wait for the queue to empty."
  {:child [LandingOutcome QueuedLanding UpgradeOwed]}
  (Operation transition
    "A queued change moved by an event to its next step, or a refusal naming why it cannot move."
    {:signature [:=> [:catn [:queued QueuedLanding] [:event :map]]
                 [:or QueuedLanding [:map [:refused :keyword]]]]})
  (Operation queue
    "Every queued change over the committed states of the workstreams, in Land order."
    {:signature [:=> [:catn [:states [:map-of :string :map]]] [:vector :map]]})
  (Operation queued
    "`:queued-change`: a workstream's change in the landing queue, by its place."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]})
  (Operation positions
    "`:landing-order`: each queued change's position in the clutch's one queue, and how many it holds."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [queue]}
    (Claim a-row-s-place-is-the-queue-s
      "After any commit, positions gives each queued change the place queue gives it among every queued change of the clutch, whichever project each is of, and the number of them."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation owed
    "The landing steps to start now, each a workstream, a unit and :prepare or :land."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int] [:ready? fn?]] [:vector :map]]
     :delegates [queue upgrade-due]})
  (Operation waits-for-the-landing?
    "Whether a Job is a unit's turn that never began and waits for the landing of its unit's change
     to end, so that no step of the landing waits for it."
    {:signature [:=> [:catn [:state :map] [:job :map]] :boolean]})
  (Operation moves-on?
    "Whether the queue moves a workstream's queued change on by itself: its step runs, or its unit may
     start the next one."
    {:signature [:=> [:catn [:state :map]] :boolean]})
  (Operation join-upgrade
    "The upgrade owed once one more landing has reached main."
    {:signature [:=> [:catn [:owed [:maybe UpgradeOwed]] [:landed :map]] UpgradeOwed]})
  (Operation after-another
    "When an owed upgrade that found another one under way is looked at again, uncounted."
    {:signature [:=> [:catn [:now :int]] :int]})
  (Operation put-off
    "What one more try that started no upgrade makes of the one owed: its count, and when the next
     try is due or that there is none."
    {:signature [:=> [:catn [:owed [:maybe UpgradeOwed]] [:now :int]] :map]})
  (Operation upgrade-due
    "The upgrade due now, onto the commit it names, or nil."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int] [:ready? fn?]] [:maybe UpgradeOwed]]
     :delegates [queue upgrade-owed upgrade-ready]})
  (Operation upgrade-ready
    "The part of the owed upgrade whose release has what it goes on from, or nil."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:ready? fn?]] [:maybe UpgradeOwed]]
     :delegates [upgrade-owed join-upgrade]})
  (Operation preparation-due
    "The upgrade owed whose release's data is to be made now, or nil."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int] [:ready? fn?]] [:maybe UpgradeOwed]]
     :delegates [upgrade-owed upgrade-due]})
  (Operation stands-for
    "The commits of the unpaid landings an upgrade onto a commit pays."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:commit :string]] [:set :string]]})
  (Operation upgrade-missing
    "What the services are without: every unpaid landing joined, those an upgrade failed for included."
    {:signature [:=> [:catn [:states [:map-of :string :map]]] [:maybe UpgradeOwed]]
     :delegates [join-upgrade]})
  (Operation upgrade-owed
    "The one upgrade owed over the committed states: every unpaid landing joined, or none while an
     upgrade onto all of them failed."
    {:signature [:=> [:catn [:states [:map-of :string :map]]] [:maybe UpgradeOwed]]
     :delegates [join-upgrade]})
  (Operation next-due
    "The next moment a landing backoff or the owed upgrade's wait ends, which no commit announces, or nil."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int]] [:maybe :int]]
     :delegates [queue upgrade-owed]})
  (Operation outcome?
    "Whether a value is a LandingOutcome, read without a schema library."
    {:signature [:=> [:catn [:o :any]] :boolean]}))
