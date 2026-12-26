(ns canvas.coordinator.control.release
  "Self-spec: `nido.coordinator.control.release` — the release the current clutch's services run,
   as daemon control answers for it: how it stands to nido's main, and the person's update of it."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.release :as release]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.jj :as jj]
            [canvas.platform.kept-run :as kept-run]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind ReleaseStanding
  "How the release the current clutch runs stands to the revision it follows (`target`): origin's
   main on the mothership, the newest release tag elsewhere — derived when asked and stored
   nowhere. Its parts are read in order — the release, the main commit it records as its base, the
   checkout it came from, the target there — and each needs the ones before it. Read: all four,
   :target naming the revision followed (`main@origin` or the release tag) and :main its commit,
   :origin-main origin's main whatever is followed (nil when the checkout cannot say; no count rests on it),
   when the checkout last fetched origin successfully (nil when that cannot be told), :fresh, whether
   that was within ten minutes, and :behind, the commits of that main the release lacks — 0 meaning
   current only while :fresh. Unreadable: the first part that could not be read and
   why, with the release when it was read — no count, so never read as current. A clutch that follows releases when
   origin holds no release tag is unreadable at :main."
  [:or
   [:map {:closed true} [:reading [:= :read]] [:release :string] [:base :string] [:source :string]
    [:target :string] [:main :string] [:origin-main [:maybe :string]]
    [:fetched-at [:maybe :int]] [:fresh :boolean] [:behind [:int {:min 0}]]]
   [:map {:closed true} [:reading [:= :unreadable]] [:part [:= :release]] [:why :string]]
   [:map {:closed true} [:reading [:= :unreadable]] [:part [:enum :base :source :main]] [:why :string]
    [:release :string]]])

(Kind UpdateOutcome
  "How the newest kept update went, as last-update reads it from its file and its recorded process: :running only while it
   holds no exit line and its process still runs; :upgraded with the release made live; :restored with the previous release, serving
   again, and the upgrade's why; :kept with the release that runs, which the upgrade was refused
   before it stopped, and why; :unrestored with the previous release, which the upgrade could not
   bring back to serving, and why; :refused with why, when the run exited before any upgrade
   started; :unknown with why, when the file cannot be read, the run's process ended without an
   exit line, or the run exited after its upgrade started without any of the upgrade's verdict lines — never read as
   upgraded. A :restored, :kept or :unrestored outcome also says, as :checkout-back, whether the update
   put its checkout back where it stood before; a :refused one says
   as :checkout-back whether the checkout is where it stood — false only when its rebase failed and
   could not be undone."
  [:or
   [:map {:closed true} [:outcome [:= :running]] [:log :string]]
   [:map {:closed true} [:outcome [:= :upgraded]] [:log :string] [:release :string]]
   [:map {:closed true} [:outcome [:= :restored]] [:log :string] [:release :string] [:why :string]
    [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :kept]] [:log :string] [:release :string] [:why :string]
    [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :unrestored]] [:log :string] [:release [:maybe :string]] [:why :string]
    [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :refused]] [:log :string] [:why :string] [:checkout-back :boolean]]
   [:map {:closed true} [:outcome [:= :unknown]] [:log :string] [:why :string]]])

(Module control-release
  "The current clutch's release, for a surface: whether it is behind what the clutch follows, and
   the person's update of it, started and read back, and what did not complete of putting it onto
   a landing.

   HIDES how the standing is derived (the release's recorded base against origin's main in the
   checkout the release came from, counted by jj), how stale a fetch may be before it is made
   again in the background, how an update is started so that the dashboard it restarts does not
   end it, and where the update runs' output is kept.

   Its interface: `target`, `standing`, `standing-at`, `update!`, `last-update`, `landing-upgrade`,
   `services-at`."
  {:child [ReleaseStanding UpdateOutcome]}
  (Operation target
    "The revision the current clutch's release follows, read in checkout `dir` as it last fetched
     origin: `main@origin` for the mothership (and the legacy home); for every other clutch the
     newest release tag origin holds — the greatest `release/<yyyy-mm-dd>-<n>` by date, then n — or
     nil when it holds none."
    {:signature [:=> [:catn [:dir :string]] [:maybe :string]]
     :delegates [jj/jj! clutch/current]})
  (Operation standing
    "The current clutch's ReleaseStanding, read now from the release and its source checkout. When
     no fetch of origin there was started within the staleness bound, whether or not it succeeded,
     it starts one in the background and answers without waiting for it."
    {:signature [:=> [:catn] ReleaseStanding]
     :delegates [target release/paths release/current-release release/release-base release/release-source jj/jj! jj/fetch-origin! jj/origin-fetch]})
  (Operation standing-at
    "A standing read earlier, with whether it is fresh judged at a given moment: what a surface
     shows of one it holds."
    {:signature [:=> [:catn [:standing ReleaseStanding] [:now :int]] ReleaseStanding]})
  (Operation update!
    "Start bb nido:core:update for the current clutch as a kept run, its output kept with the
     newest ten under the home's updates/, and answer {:log <file>}; or {:refused <why>}, starting
     nothing, while an update kept there still runs."
    {:signature [:=> [:catn] [:or [:map {:closed true} [:log :string]] [:map {:closed true} [:refused :string]]]]
     :delegates [kept-run/start! release/paths release/current-release release/release-source]})
  (Operation last-update
    "How the newest kept update went, as an UpdateOutcome read through kept-run's outcome — its
     verdict from that file's lines alone, whether it still runs from the process kept-run recorded
     for it — or nil when none is kept."
    {:signature [:=> [:catn] [:maybe UpdateOutcome]]
     :delegates [kept-run/outcome]})
  (Operation services-at
    "The base each release the services named, the core or the dashboard, run records, where it holds a
     landing, or nil, read in the checkout the function given answers of the release. Throws where that
     cannot be read."
    {:signature [:=> [:catn [:commit :string] [:services [:sequential :keyword]] [:in fn?]] [:map-of :keyword [:maybe :string]]]
     :delegates [release/paths release/current-release release/dashboard-release release/release-base jj/jj!]})
  (Operation landing-upgrade
    "What did not complete of putting the clutch's services onto one landing: the words the newest
     upgrade run for it printed, and where its output is kept; nil when there is nothing to say."
    {:signature [:=> [:catn [:commit :string]]
                 [:maybe [:map {:closed true} [:words :string] [:log :string]]]]
     :delegates [services-at release/paths release/release-source kept-run/outcome]}
    (Claim an-upgrade-is-read-for-its-landing
      "landing-upgrade answers from the kept upgrade runs whose output names the landing's commit among what they pay [canvas.tasks.nido-land/an-upgrade-names-what-it-pays]. It answers nil when none of them has ended, when one of them put the services onto what it pays, when the services the newest was to move run a release that holds the landing by now, whoever put them there, and when the runs cannot be read. Otherwise it answers the newest ended one, with the path of its output, in these words: its line starting `core not upgraded`; where it printed none and no exit was recorded, that the upgrade ended without saying how; else the last line it printed. One that exited zero without a line starting `core not upgraded` put the services there."
      {:evidence "test" :kind "guarantee" :source "judged"})))
