(ns canvas.claims.clutch-update
  "The claims the clutch-update design (ws-20261204-ed5346) commits nido to: a clutch shows how its
   release stands to nido main, and a person updates it from the dashboard through the gated upgrade.

   Each Claim name is the claim id, its docstring the statement, and its :reads the elements it is
   about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.release :as release]
            [canvas.coordinator.control.release :as control-release]
            [canvas.ui.surface :as surface]
            [canvas.tasks.nido-core :as nido-core]
            [canvas.platform.jj :as jj]
            [canvas.platform.kept-run :as kept-run]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.session.chat :as chat]
            [canvas.platform.core :as core]))

(Claim release-knows-its-base
  "A release installed from a jj checkout by bb — where every verb that installs one runs — records, at install, the newest commit of origin's main its tree contains, as the checkout then knew main@origin; release-base answers that commit, and nil for a release that recorded none."
  {:evidence "round" :owner release/core-release :reads [release/install-release! release/release-base] :kind "guarantee" :source "judged"})

(Claim standing-is-derived
  "standing derives the current clutch's ReleaseStanding when asked and stores none of it."
  {:evidence "round" :owner control-release/standing :reads [control-release/standing] :kind "guarantee" :source "judged"})

(Claim release-card-and-page
  "The Operations home shows a nido release card — current only for a fresh reading 0 behind [standing-is-derived], otherwise N behind the target the reading names (main, or the release tag), as of when origin was last fetched while the reading is not fresh, or could not be read — linking to /operations/release. The standing shown is the one last read, its freshness judged when it is shown, and both the card and the page say when it was read once that is old, and that the last refresh failed where it did [failed-renewal-is-told]. The page's fragment shows the release, its base, origin's main and when it was fetched, the newest update's outcome, and the Update action only while the release is behind and no update runs."
  {:evidence "round" :owner surface/ui-views :reads [surface/operations-home-cards surface/release-page surface/release-fragment] :kind "guarantee" :source "judged"})

(Claim update-only-when-the-person-asks
  "update! is the person's: it is called only from ui-server's POST /operations/release/update, the route the Update action sends, and no landing, daemon or intake pass, trigger or timer calls it or runs bb nido:core:update."
  {:evidence "round" :owner control-release/control-release :reads [control-release/update! control-release/control-release] :kind "guarantee" :source "judged"})

(Claim update-brings-its-own-checkout-to-main
  "bb nido:core:update acts for the clutch and machine it runs on, on the checkout its running release records as its source."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-brings-its-own-checkout-to-main-rebase-undoes-itself
  "When its rebase fails, conflicts or leaves the checkout without what it must hold, rebase-onto-main! answers :failed after reverting its own rebase operation, saying it was undone — or, where that operation could not be found or its revert failed, answers :not-undone true beside :failed, saying why it was not."
  {:evidence "round" :owner jj/rebase-onto-main! :reads [jj/rebase-onto-main!] :kind "guarantee" :source "judged"})

(Claim update-puts-its-checkout-back
  "When the bb nido:core:upgrade an update runs as a child exits non-zero, the update, still under its upgrade lock, reverts the operation platform-jj's rebase-onto-main! answered for its rebase, when that rebase recorded one, so the checkout the release still serving hands its sessions and turns holds again what it held before the update; it prints whether it put the checkout back, which control-release's last-update reports as its restored and unrestored outcomes."
  {:evidence "round" :owner nido-core/update :reads [nido-core/update] :kind "guarantee" :source "judged"})

(Claim update-reported-after-the-restart
  "update! starts the update as a kept run, through platform-kept-run's start!, whose output file lives under the home's updates/, so it survives the restart of the dashboard that started it; last-update reads the newest kept update through kept-run's outcome — its verdict from that file's lines alone, whether it still runs from the process kept-run recorded for it — and answers an UpdateOutcome: running only while it holds no exit line and the process kept-run records for it still runs; upgraded with the release the upgrade printed live; restored with the previous release and the upgrade's why when it printed REFUSED … restored; unrestored with the previous release and why when it printed FAILED … not restored; refused with why when the run exited before any upgrade started; unknown with why when the file cannot be read, the run's process ended without an exit line, or the run exited after its upgrade started without any of those verdict lines, as when the upgrade throws before printing one — never read as upgraded — or nil when no update is kept."
  {:evidence "round" :owner control-release/control-release :reads [control-release/update! control-release/last-update control-release/UpdateOutcome] :kind "guarantee" :source "judged"})

(Claim one-upgrade-at-a-time
  "bb nido:core:upgrade and bb nido:core:update each run under the clutch's upgrade lock, core-release's with-upgrade-lock — the update across its fetch, its rebase and the upgrade it runs as a child — and a second one in the same clutch refuses, naming the process that holds it, without stopping, relinking or rebasing anything."
  {:evidence "round" :owner nido-core/nido-core :reads [nido-core/upgrade nido-core/update] :kind "guarantee" :source "judged"})

(Claim landing-rebases-under-the-lock
  "The upgrade the landings owe, full or the dashboard's alone, rebases the mothership's checkout only while it holds the clutch's upgrade lock, which it keeps through the nido:core:upgrade it runs."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/restart-daemon! nido-land/upgrade-cmd] :kind "guarantee" :source "judged"})

(Claim landing-shares-the-rebase
  "restart-daemon! brings the mothership's checkout onto origin's main through platform-jj's rebase-onto-main!, the same operation nido:core:update uses."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/restart-daemon! nido-land/nido-land] :kind "guarantee" :source "judged"})

(Claim publish-through-kept-run
  "publish! starts its landing through platform-kept-run's start! under the label publish, so its output is kept, ends with a `publish exited · <code>` line and survives a restart of the dashboard."
  {:evidence "round" :owner chat/session-change :reads [chat/publish! chat/latest-output] :kind "guarantee" :source "judged"})

(Claim release-reached-through-control
  "The release's standing and its update reach the dashboard only through control-release's standing, standing-at, update! and last-update."
  {:evidence "round" :owner control-release/control-release :reads [control-release/control-release control-release/standing control-release/standing-at control-release/update! control-release/last-update] :kind "guarantee" :source "judged"})

(Claim release-records-source-not-base
  "A release a nido verb installs records the checkout it was copied from (the .nido-source mark) and, where that checkout is a jj repository knowing main@origin, the newest main commit its tree contains as its base [release-knows-its-base]; the two are read back apart, so neither stands in for the other."
  {:evidence "round" :owner release/core-release :reads [release/install-release! release/release-source release/release-base] :kind "guarantee" :source "judged"})

(Claim release-records-source-not-base-name
  "release-name names a release by its install time, its working-copy commit and, when the checkout knows main@origin, the newest commit of that main its working copy contains — the base the release records — so a release installed from a checkout just rebased onto main@origin is named by main's tip."
  {:evidence "round" :owner nido-core/release-name :reads [nido-core/release-name] :kind "guarantee" :source "judged"})

(Claim status-names-the-release-only
  "bb nido:core:status reports the release current points at, the rev release.edn records, whether the core serves, the service status and the memory floor, and derives nothing of how a clutch release stands to nido main, which control-release's standing alone derives [standing-is-derived]."
  {:evidence "round" :owner nido-core/status :reads [nido-core/status] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-only
  "The restart step of the upgrade the landings owe brings the checkout the mothership's projects registry names for the nido project onto origin main and upgrades the mothership from it, and touches no other clutch's services: run for another clutch, it upgrades nothing. On a machine not yet adopted the legacy home stands for the mothership."
  {:evidence "round" :owner nido-land/restart-daemon! :reads [nido-land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-only-one-other-path-is-update
  "Two verbs bring a nido checkout onto what its clutch follows and put services on it, each for the clutch it runs for: nido:land:upgrade, which pays the upgrade the landings owe, for the mothership — all three of its services, or its dashboard alone while every landing owed is Surface-only — and bb nido:core:update, for any clutch, all three [update-brings-its-own-checkout-to-main]. nido:core:upgrade moves no checkout: it installs the one it is run in as that stands."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/restart-daemon! nido-land/upgrade-cmd nido-land/nido-land] :kind "guarantee" :source "judged"})

(Claim upgrade-restores-or-says-it-could-not
  "Once upgrade! has stopped the core, every failure leads to the restore — a core that does not serve in time, :start-others! answering why, or an exception from :start!, :rebuild! or :start-others! — and each restore step runs even when one before it threw, except that the previous core is not started when converting the store back failed; it answers {:restored <previous> :why} only when the core then serves as the previous release and :restore-others! answers nil, and otherwise {:unrestored <previous> :why} naming each step that did not come back. A step it is handed tells it of a failure by throwing, :start-others! and :restore-others! also by answering why, and a core started without a throw is judged by whether it serves."
  {:evidence "round" :owner release/upgrade! :reads [release/upgrade!] :kind "guarantee" :source "judged"})

(Claim upgrade-restores-or-says-it-could-not-printed
  "nido:core:upgrade prints `core upgrade REFUSED — <why> — restored <previous>` for upgrade!'s {:restored …} and `core upgrade FAILED — <why> — previous <previous> not restored` for its {:unrestored …}, and exits 1 for both. A stop the service manager refused while the core still runs, and a refused start of the previous core, are named in <why>."
  {:evidence "round" :owner nido-core/upgrade :reads [nido-core/upgrade] :kind "guarantee" :source "judged"})

(Claim upgrade-refuses-before-it-stops
  "A failure of upgrade! before it stops the core — in its own steps, installing the release and a store format with no way back among them — changes no release, never throws, leaves current on the release that ran and no service stopped, and is answered as {:refused <why>}."
  {:evidence "round" :owner release/upgrade! :reads [release/upgrade!] :kind "guarantee" :source "judged"})

(Claim upgrade-refuses-before-it-stops-verb
  "bb nido:core:upgrade answers a failure of its own before it stops the core as upgrade! answers one: it changes no release, stops no service and never throws. For either it prints one verdict line: `core upgrade REFUSED — <why> — restored <previous>`, <previous> being the release current still names, only when it has seen all three services serve, the core as that release; otherwise `core upgrade FAILED — <why> — previous <previous> not restored`, naming what does not serve, or saying that whether they serve could not be read. It exits 1 for both, so an update reads it as restored or unrestored [update-reported-after-the-restart] and puts its checkout back [update-puts-its-checkout-back]."
  {:evidence "round" :owner nido-core/nido-core :reads [nido-core/upgrade nido-core/nido-core] :kind "guarantee" :source "judged"})

(Claim restore-puts-back-every-definition
  "After a refused upgrade, nido:core:upgrade starts the core, the intake host and the dashboard on the previous release under the definitions — unit files or LaunchAgent plists — each was installed under before the upgrade began, which it read before rewriting any, removing a service that had none then; it never renders one anew for the restore, so nothing the upgrade wrote, its PATH included, outlives the refusal."
  {:evidence "round" :owner nido-core/upgrade :reads [nido-core/upgrade] :kind "guarantee" :source "judged"})

(Claim service-path-never-narrows
  "nido:core:install and nido:core:upgrade install every service with service-path's PATH: the invoking shell's PATH, then each directory it lacks of the PATH a definition nido installed before gives its service, which nido's own rendering of a definition reads back whole — rendering a PATH and reading it back answers that PATH — so an install or upgrade never takes from a service a directory nido installed it with, whichever shell ran it."
  {:evidence "round" :owner nido-core/nido-core :reads [nido-core/service-path nido-core/upgrade nido-core/install] :kind "guarantee" :source "judged"})

(Claim upgrade-refuses-an-unreachable-gate
  "Before it stops anything, nido:core:upgrade of the core and its services asks the gate's probes — the check of each provider that runs Turns, as the core's start asks them, and the session verb — as processes with the PATH the services will be installed with, and refuses the upgrade, as a failure before the stop, naming each probe whose command is not on that PATH or does not answer; nido:core:install installs nothing on the same answer. An upgrade of the dashboard alone (:only dashboard), which stops neither the core nor a Turn, asks none."
  {:evidence "round" :owner nido-core/nido-core :reads [nido-core/upgrade nido-core/install] :kind "guarantee" :source "judged"})
