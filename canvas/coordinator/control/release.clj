(ns canvas.coordinator.control.release
  "Self-spec: `nido.coordinator.control.release` — the release the current clutch's services run,
   as daemon control answers for it: how it stands to what it follows — nido's main on the
   mothership, the newest release tag elsewhere — and the person's update of it."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.client :as client]
            [canvas.core.release :as release]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.runtime :as runtime]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind ReleaseStanding
  "How the release the current clutch runs stands to the revision it follows (`runtime/release-target`):
   nido's main on the mothership, the newest release tag elsewhere — derived when asked and stored
   nowhere. Its parts are read in order — the release image this container runs, the commit it was
   built from as its base, the origin store on the control volume as its source, the target there
   — and each needs the ones before it. Read: all four, :target naming the revision followed
   (`main@origin` or the release tag) and :main its commit, :origin-main nido's main whatever is
   followed, when main was last fetched into the store successfully (nil when that cannot be told),
   :fresh, whether that was within ten minutes, and :behind, the commits of the target the release
   lacks — 0 meaning current only while :fresh. Unreadable: the first part that could not be read
   and why, with the release when it was read — no count, so never read as current. A clutch that
   follows releases when origin holds no release tag is unreadable at :main."
  [:or
   [:map {:closed true} [:reading [:= :read]] [:release :string] [:base :string] [:source :string]
    [:target :string] [:main :string] [:origin-main [:maybe :string]]
    [:fetched-at [:maybe :int]] [:fresh :boolean] [:behind [:int {:min 0}]]]
   [:map {:closed true} [:reading [:= :unreadable]] [:part [:= :release]] [:why :string]]
   [:map {:closed true} [:reading [:= :unreadable]] [:part [:enum :base :source :main]] [:why :string]
    [:release :string]]])

(Kind UpdateOutcome
  "How the newest upgrade of the clutch went — the dashboard's update or a person's
   `nido core:upgrade` — as last-update reads it from its log and exit file: :running while it has
   written no exit and has not been silent longer than the cli's follower waits; :upgraded with the
   release made live; :dashboard-moved with the release a dashboard-only upgrade made live on the
   dashboard alone and the release the core still runs; :restored with the previous release, serving again, and the upgrade's why;
   :mixed with the release the core stays on, since the previous one may not read what it wrote, the
   one intake and the dashboard are back on, and why; :unrestored with the previous release, which the upgrade could not bring back to serving, and
   why; :refused with why, when nothing was stopped; :unknown with why, when the file cannot be
   read, the upgrade went silent without an exit, or it exited without any verdict line — never
   read as upgraded. An upgrade moves no checkout, so :checkout-back is always true."
  [:or
   [:map {:closed true} [:outcome [:= :running]] [:log :string]]
   [:map {:closed true} [:outcome [:= :upgraded]] [:log :string] [:release :string]]
   [:map {:closed true} [:outcome [:= :dashboard-moved]] [:log :string] [:release :string] [:core :string]]
   [:map {:closed true} [:outcome [:= :mixed]] [:log :string] [:release :string] [:others :string] [:why :string]]
   [:map {:closed true} [:outcome [:= :restored]] [:log :string] [:release :string] [:why :string]
    [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :kept]] [:log :string] [:release :string] [:why :string]
    [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :unrestored]] [:log :string] [:release [:maybe :string]] [:why :string]
    [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :refused]] [:log :string] [:why :string] [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :unknown]] [:log :string] [:why :string]]])

(Module control-release
  "The current clutch's release, for a surface: whether it is behind nido's main, and the
   person's update of it — the gated upgrade onto the release image built from nido's main —
   started and read back, and what did not complete of putting it onto a landing.

   HIDES how the standing is derived (the commit the running release image was built from against
   nido's main as the origin store on the control volume last fetched it from the URL the image
   carries — never a checkout a Job can write — counted by git), how stale a fetch may be before it
   is made again in the background, how an upgrade is started so that the dashboard it replaces
   does not end it, and where the upgrades' output is kept.

   Its interface: `standing`, `standing-at`, `update!`, `last-update`, `read-outcome`, `landing-upgrade`."
  {:child [ReleaseStanding UpdateOutcome]}
  (Operation standing
    "The current clutch's ReleaseStanding, read now from the release image and the origin store,
     against what the clutch follows there.
     When no fetch of nido's main into it was started within the staleness bound, whether or not
     it succeeded, it starts one in the background and answers without waiting for it."
    {:signature [:=> [:catn] ReleaseStanding]
     :delegates [runtime/fetch-origin! runtime/origin-fetched runtime/origin-url
                 runtime/release-target runtime/follows-releases? clutch/current]})
  (Operation standing-at
    "A standing read earlier, with whether it is fresh judged at a given moment: what a surface
     shows of one it holds."
    {:signature [:=> [:catn [:standing ReleaseStanding] [:now :int]] ReleaseStanding]})
  (Operation update!
    "Start the gated upgrade of the current clutch onto the release image built from what it
     follows — nido's main on the mothership, the newest release tag elsewhere —
     in the upgrader's container, through the core where this process reaches no runtime, and
     answer {:log <file>}; or {:refused <why>}, starting nothing, while an upgrade runs or where it
     could not be started."
    {:signature [:=> [:catn] [:or [:map {:closed true} [:log :string]] [:map {:closed true} [:refused :string]]]]
     :delegates [runtime/start-upgrader! client/runtime! release/paths]})
  (Operation last-update
    "How the newest upgrade went, as an UpdateOutcome read from its log and exit file, or nil when
     none is kept."
    {:signature [:=> [:catn] [:maybe UpdateOutcome]]
     :delegates [release/paths read-outcome]})
  (Operation read-outcome
    "The UpdateOutcome of an upgrade from its log's lines, its exit (nil while none is written) and
     how long ago it was last written. Pure."
    {:signature [:=> [:catn [:log :string] [:lines [:vector :string]] [:exit [:maybe :int]] [:age-ms :int]] UpdateOutcome]})
  (Operation landing-upgrade
    "What did not complete of putting the clutch's services onto one landing: the words the newest
     upgrade run for it printed, and where its output is kept; nil when there is nothing to say."
    {:signature [:=> [:catn [:commit :string]]
                 [:maybe [:map {:closed true} [:words :string] [:log :string]]]]
     :delegates [release/paths runtime/verb-dir runtime/verb-running? runtime/landing-served?]}
    (Claim an-upgrade-is-read-for-its-landing
      "landing-upgrade answers from the runs of the owed upgrade the core kept: those whose output names the landing's commit among what they pay [canvas.tasks.nido-land/an-upgrade-names-what-it-pays], and those that started no container and were for that landing. It answers nil when none of them has ended, when one of them put the services onto what it pays, when the services the newest was to move run a release that holds the landing by now, whoever put them there, and when the runs cannot be listed; one whose record or output cannot be read counts as none of them, and services that cannot be read are taken not to hold the landing. Otherwise it answers the newest ended one, with the path of its output, in these words: its line starting `core not upgraded`; where it printed none and no exit was recorded, that the upgrade ended without saying how; else the last line it printed, or, of one that printed nothing, that it exited with what it did and said nothing, each line without the `land · ` it began with; and of one that started no container, that it did not start and why, with the path of what the core kept of it. One that exited zero without a line starting `core not upgraded` put the services there."
      {:evidence "test" :kind "guarantee" :source "judged"})))
