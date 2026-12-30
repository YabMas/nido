(ns canvas.claims.clutch-update
  "The claims the clutch-update design (ws-20261204-ed5346) commits nido to: a clutch shows how its
   release stands to nido main, and a person updates it from the dashboard through the gated upgrade.

   Each Claim name is the claim id, its docstring the statement, and its :reads the elements it is
   about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.control.release :as control-release]
            [canvas.ui.surface :as surface]
            [canvas.tasks.nido-land :as nido-land]
            [canvas.tasks.nido-container :as nido-container]
            [canvas.platform.runtime :as runtime]
            [canvas.core.release :as release]
            [canvas.session.chat :as chat]))

(Claim standing-is-derived
  "standing derives the current clutch's ReleaseStanding when asked and stores none of it. It reads the release, the base it records and the origin store on the control volume as its source (never a checkout on the code volume), and in that store the revision the clutch follows (standing-reads-in-order, standing-counts-to-target); the reading is fresh only when the store was last fetched successfully within ten minutes, so 0 behind means current only while fresh. When it read the release and its base, and within the last ten minutes no fetch was started, whether or not one succeeded, and none started earlier succeeded, it starts one — from the URL the release carries — in the background and answers without waiting for it."
  {:evidence "round" :owner control-release/standing :reads [control-release/standing] :kind "guarantee" :source "judged"})

(Claim release-card-and-page
  "The Operations home shows a nido release card — current only for a fresh reading 0 behind [standing-is-derived], otherwise N behind the target the reading names (main, or the release tag), as of when origin was last fetched while the reading is not fresh, or could not be read — linking to /operations/release. The standing shown is the one last read, its freshness judged when it is shown, and both the card and the page say when it was read once that is old, and that the last refresh failed where it did [failed-renewal-is-told]. The page's fragment shows the release, its base, origin's main and when it was fetched, the newest update's outcome, and the Update action only while the release is behind and no update runs."
  {:evidence "round" :owner surface/ui-views :reads [surface/operations-home-cards surface/release-page surface/release-fragment] :kind "guarantee" :source "judged"})

(Claim update-only-when-the-person-asks
  "update! is the person's: it is called only from ui-server's POST /operations/release/update, the route the Update action sends, and no landing, daemon or intake pass, trigger or timer calls it or runs bb nido:core:update."
  {:evidence "round" :owner control-release/control-release :reads [control-release/update! control-release/control-release] :kind "guarantee" :source "judged"})

(Claim a-release-is-of-the-tree-its-data-was-made-of
  "An upgrade whose board's data is made goes onto the very image that made it: its maker builds that image from a clean export of one commit of the origin store, or takes the one named, pins it by its content id, has a container of it make the data, and hands both to the upgrader. So nothing edited after that image was built reaches the release, and where no image is named, no edit of a checkout does."
  {:evidence "test" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim a-landing-goes-onto-the-image-its-data-was-made-by
  "start-landing! starts the upgrader of a whole clutch only onto the image that made the board's data for that landing, named by its content id, which the upgrader then does not build again; where that data does not stand, was made of another commit than the landing goes onto now, or its image is gone or could not be read, it starts nothing and says the data is what is missing. Where it cannot be read whether what serves holds the landing or runs a release past it, it starts nothing and says that."
  {:evidence "test" :owner runtime/start-landing! :reads [runtime/start-landing!] :kind "guarantee" :source "judged"})

(Claim an-upgrade-that-waited-takes-no-service-back
  "upgrade!, told which images the core and the dashboard ran when what it goes onto was made, stops nothing where either runs another one by the time it begins, once no earlier upgrade is left cut off [upgrade-refuses-before-it-stops]: it refuses, saying that another upgrade moved the services meanwhile, which of the two, and that the verb is to be run again."
  {:evidence "test" :owner runtime/upgrade! :reads [runtime/upgrade!] :kind "guarantee" :source "judged"})

(Claim a-maker-notes-what-it-upgrades-from
  "The maker of an upgrade notes which images the core and the dashboard run before it reads what the upgrade goes onto, and builds or makes anything, and the upgrader it starts, by way of a second making too, is told those. For a dashboard that is not there or not read it notes the image a bring-up would start it on. Where the core's image cannot be read, nothing is built or made, and the upgrade is one to be tried again."
  {:evidence "test" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim update-reported-after-the-restart
  "update! starts the update in containers of its own, the maker's and after it the clutch's upgrader's, whose one log and exit file lie under the home's core/upgrades/, so it survives the replacement of the dashboard that started it; last-update reads the upgrade kept there whose log was written to last, whoever asked for it, a making that only prepares a landing's data and a recovery's own log being none — its verdict from the log's lines alone, whether it still runs from its exit file — and answers an UpdateOutcome: running while no exit is written and the log was written to within the ninety minutes an upgrade is given; upgraded with the release the upgrade printed live; dashboard-moved with the release the dashboard runs and the one the core still runs; mixed with the release the core stays on, the one intake and the dashboard are back on, and why when it printed MIXED; restored with the previous release and the upgrade's why when it printed REFUSED … restored; unrestored with the previous release and why when it printed FAILED … not restored; refused with why when it printed that nothing was stopped, or that it stopped nothing itself, or it could not be started; unknown with why when the core did not say whether it started one, the log cannot be read, nothing was written to it for those ninety minutes and no exit is, or the upgrade exited without any of those verdict lines — never read as upgraded — or nil when no update is kept."
  {:evidence "round" :owner control-release/control-release :reads [control-release/update! control-release/last-update control-release/UpdateOutcome] :kind "guarantee" :source "judged"})

(Claim landing-rebases-under-the-lock
  "The upgrade the landings owe, the whole clutch's or the dashboard's alone, is asked of the core only while the verb that pays it holds the clutch's upgrade lock, which it keeps, unless it is itself ended first, until the upgrader the core started for it has said its verdict or is past its own time — save where whether one was started is not known, the core having taken the question and not answered, or having been left without an answer by the runtime: the verb then lets the lock go and the upgrade stays owed, while the core refuses to start another upgrader as long as one runs; it rebases no checkout itself. The making of its data is asked for without that lock. While another process of the clutch holds the lock, the verb asks for no upgrade and says which container the lock names, and the upgrade stays owed, with no try counted; where the lock cannot be taken for any other reason it asks for none either, and that is one more try that started no upgrade."
  {:evidence "round" :owner nido-land/nido-land :reads [nido-land/restart-daemon! nido-land/upgrade-cmd] :kind "guarantee" :source "judged"})

(Claim landing-upgrade-takes-no-service-back
  "The upgrade the landings owe, full or the dashboard's alone, never moves a service onto a commit of origin's main older than the one the release it runs was made on. It goes onto the landed commit or, where a service it is for runs a release whose base is past it, onto the furthest on of those, which pays them too. Where every service it is for runs a release whose base is the landed commit or descends from it, whoever put it there, nothing is built, started or stopped, and the landings it stands for are answered as paid. That is asked of the origin store, holding the clutch's upgrade lock, before the upgrader of the whole clutch is started; what starts before main is fetched, the dashboard's own upgrader and a maker, asks it once it is [an-upgrade-that-fetches-main-asks-again]. Where the store does not answer it of a service's release, nothing is moved, and the upgrade is one to be tried again."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/start-landing! runtime/landing-served? runtime/landing-unread runtime/landing-onto] :kind "guarantee" :source "judged"})

(Claim landing-shares-the-rebase
  "restart-daemon! moves the mothership onto a landing only by asking the core, by the landed commit alone, for the move every landing of the clutch's release shares — the :land-upgrade runtime command, which the core's upgrader carries out [upgrade-builds-what-main-holds] — never by one of its own: it rebases, builds and reads no checkout itself."
  {:evidence "round" :owner nido-land/restart-daemon! :reads [nido-land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim upgrade-builds-what-main-holds
  "upgrade-run, where no image is named, fetches nido's main from the URL the running release's image carries into the origin store on the control volume (fetch-origin!) and builds the release from a clean export (export-origin!) of a commit main holds there (origin-commit) — for a landing the commit it goes onto [a-landing-goes-onto-its-own-commit], not always main's newest; else the named commit where main holds it, else what the clutch follows — main's tip on the mothership, and on every other clutch the newest release tag origin holds that is dated no later than today (UTC) and names a commit main holds, never main's tip, nothing being upgraded where there is none such; a landing is refused on a clutch that follows release tags — and reads no checkout, git configuration, remote or projects registry on the code volume to decide what main is; a main that does not hold the commit builds and upgrades nothing, and no upgrade replaces a gate."
  {:evidence "round" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim a-landing-goes-onto-its-own-commit
  "The commit an upgrade a landing is owed goes onto is the landed one or, where a service it is for runs a release past that, the furthest on of those, and never main's newest for being the newest; it is none, and no upgrade begins, where it cannot be read whether one is past it."
  {:evidence "test" :owner runtime/landing-onto :reads [runtime/landing-onto] :kind "guarantee" :source "judged"})

(Claim publish-through-kept-run
  "A landing publish! starts has its output kept, among the ten newest of its session, and survives a restart of the dashboard; that output ends with a `publish exited · <code>` line once the landing exited, save where what runs the landing was killed before it could write one: in nido's runtime, handed a runner of the :publish Job, as that Job, which writes that file itself [published-landing-outlives-its-dashboard], and otherwise through platform-kept-run's start! under the label publish."
  {:evidence "round" :owner chat/session-change :reads [chat/publish! chat/latest-output] :kind "guarantee" :source "judged"})

(Claim release-reached-through-control
  "The release's standing and its update reach the dashboard only through control-release's standing, standing-at, update! and last-update."
  {:evidence "round" :owner control-release/control-release :reads [control-release/control-release control-release/standing control-release/standing-at control-release/update! control-release/last-update] :kind "guarantee" :source "judged"})

(Claim landing-upgrades-the-mothership-only
  "What the restart step of the upgrade the landings owe upgrades is the mothership alone — the clutch it runs in, through its own core — and only where its services do not hold the landing yet, onto a release of the landed commit or, where the dashboard is past it, of the commit that one is on, built from the origin store on its control volume [upgrade-builds-what-main-holds], its gates excluded, and touches no other clutch's services: run for another clutch, or outside nido's runtime, it upgrades nothing."
  {:evidence "round" :owner nido-land/restart-daemon! :reads [nido-land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim one-upgrade-at-a-time
  "At most one upgrade of a clutch runs at a time, whoever asks for it — a person's verb, the dashboard, a landing, a recovery: each runs in the one container named for the clutch's upgrade, and start-upgrader! answers a second, while that container runs, by a refusal naming it, having stopped nothing. The board's data is made outside that container, by a maker that counts as no upgrade under way and stops nothing."
  {:evidence "test" :owner runtime/start-upgrader! :reads [runtime/start-upgrader!] :kind "guarantee" :source "judged"})

(Claim upgrade-refuses-before-it-stops
  "What upgrade! finds wrong before it stops the core — a running core it cannot read or that carries no settings, an image the runtime does not hold — is answered as {:refused <why>} with nothing stopped. Before it looks for any of these, where an earlier upgrade was cut off with containers set aside, it has that one's recovery run, which stops and starts what it must, and answers {:refused <why>} whatever that put back, moving nothing onto the new image."
  {:evidence "test" :owner runtime/upgrade! :reads [runtime/upgrade!] :kind "guarantee" :source "judged"})

(Claim upgrade-refuses-before-it-stops-verb
  "A failure of the upgrader's own steps before upgrade! — nido's main not fetched, a commit main does not hold, an export or a release image that did not build — stops nothing: upgrade-run prints `core upgrade REFUSED — <why> — nothing was stopped`, or the dashboard move's like line, and records exit 1."
  {:evidence "round" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim failed-recoveries-are-bounded
  "However often the core starts, it has recover-if-cut-off! start at most five recoveries of one cut-off upgrade, each at least five minutes after the one before, and none while the clutch's upgrader runs, nor where nothing is recorded set aside; each is counted before it starts, one that is known not to have started is not, one the runtime gave no answer for is, where what it left unanswered is the start itself or the freeing of the upgrader's name before it — where it is the reading of the core's settings, nothing was started and it is not —, and the count is the upgrade's alone, so a later one's begins again. After the last it starts none, and recovery-given-up answers what stayed set aside and why for as long as that upgrade's record stands."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/recover-if-cut-off! runtime/recovery-given-up runtime/start-upgrader!] :kind "guarantee" :source "judged"})

(Claim given-up-recovery-never-names-away-the-only-core
  "What the core says as it gives up a cut-off upgrade tells the person to remove the core only where that upgrade's record names the core set aside and the old core's container was read to be there, from which intake puts it back. Where the record names none, the container is gone or it could not be read, it names bringing the clutch up instead, restarting the core where it runs, and says not to remove the core."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/recover-if-cut-off! runtime/restore-cut-off-core!] :kind "guarantee" :source "judged"})

(Claim a-release-without-its-readings-is-not-kept
  "Where an upgrade names the readings' store a release goes on from, the release is kept only once its own core process is heard to go on from a store that stands [what-a-core-goes-on-from-is-told-by-its-mark]; any other is put back, for the reason heard, unless its core may have written what the previous one may not read, when it stays and the board makes its data; one put back returns without that store only where the previous release's core does not serve once put back [upgrade-restores-or-says-it-could-not]. The store named is then deleted, unless it is the previous release's too [a-store-forgotten-is-no-running-release-s], and the upgrade's log says so where it could not be. The previous release is started whether or not it has its own, so no upgrade goes back and forth between two releases for want of data."
  {:evidence "test" :owner runtime/upgrade! :reads [runtime/upgrade!] :kind "guarantee" :source "judged"})

(Claim a-store-forgotten-is-no-running-release-s
  "The store upgrade-run has an upgrade forget, where the release's core did not go on from it, is never one the release that ran before goes on from too: that one is left as it stands."
  {:evidence "test" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim an-upgrade-that-fetches-main-asks-again
  "For a landing, a maker and the upgrader of the dashboard alone ask, once they have fetched nido's main and before they build or move anything, whether it can be read that what serves holds the landing or does not, and which commit the upgrade goes onto. Where the origin store does not answer either, nothing is built or moved, and the upgrade is one to be tried again."
  {:evidence "test" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim a-maker-is-lost-only-where-it-runs-no-longer
  "A maker is taken for lost only where its container no longer runs and it wrote no verdict, never for the age of what it last wrote; one that ended before it wrote anything is found lost as well. Where no answer to whether it runs can be had, it is not taken for lost."
  {:evidence "test" :owner nido-container/making-lost? :reads [nido-container/making-lost?] :kind "guarantee" :source "judged"})

(Claim a-making-begins-beside-no-orphan
  "Before a making begins, every container still making data for this clutch whose maker no longer runs is ended, and none whose maker runs. Where that cannot be read or done, the making does not begin."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/start-maker! runtime/maker-running] :kind "guarantee" :source "judged"})

(Claim whoever-runs-the-upgrade-gives-it-its-time
  "The container of an upgrade's maker is ended no sooner than the release's build and both tries at the board's data may take together, with at least half an hour more for all else it does, its wait for the machine's memory included, and the upgrader's no sooner than an upgrade, the putting back of the previous release and the new core's one return after it may; an image the upgrader builds itself, for the dashboard alone or without the board's data, is built within that same time, and an upgrade ended there is put back as any that was cut off. A making that waits longer for memory is ended there, and is one to be tried again."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/start-maker! runtime/start-upgrader!] :kind "guarantee" :source "judged"})

(Claim a-follower-outwaits-the-upgrade
  "follow-upgrade waits past the ends of every container the upgrade it follows may run one after the other: the maker's and the upgrader's, and once more each where the data was deleted between them. So it gives up on no upgrade that is within its own budgets."
  {:evidence "test" :owner nido-container/follow-upgrade :reads [nido-container/follow-upgrade] :kind "guarantee" :source "judged"})

(Claim clutch-keeps-its-zone
  "Every role container, upgrader and verb container of a clutch runs with TZ the zone the clutch was brought up in and carries it as a label, off which every later bring-up and upgrade reads it. A clutch with no container is brought up only in a zone named to it that Java and the image's own programs both know, and is refused, with nothing made, where none is; one that has containers keeps theirs, and a bring-up asked for another says that it did not apply it."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/settled-zone runtime/settings-of runtime/role-argv runtime/up!] :kind "guarantee" :source "judged"})

(Claim upgrade-restores-or-says-it-could-not
  "Once upgrade! has set a container aside, a failure to start the new core, to see it serve, to hear from it, where the previous core may still be put back, that it goes on from the board's data it was given [a-release-without-its-readings-is-not-kept], or to replace intake and the dashboard and see them serve puts back every container set aside, each tried even when another could not be put back; it answers {:restored <previous> :why} only when every one came back, the core then serves as the previous release, and intake and the dashboard serve too, each waited for up to a bound; otherwise {:unrestored <previous> :why} names what did not come back or does not serve, and what to do — intake and the dashboard are asked only of a core that serves, and where it does not the answer says they were not. A core started without a throw is judged by whether it serves. Where the new core may write what the previous one cannot read, its having served ends the way back for the core: a failure after that puts intake and the dashboard back and leaves the core, answered {:mixed <new> :others <previous> :why}, <why> naming which of those two does not serve again. A core that was put back, was asked and does not serve within its bound gives way, once, to the new release's, which may have written what it cannot read: where that one serves, it stays, answered {:mixed …} too, <why> naming why the previous one did not; where it is started and does not serve either, no core is tried again, and {:unrestored …} names both, which of them is left and what to do that needs no core. The one left is the new one only where it may write what the previous one cannot read. An upgrade cut off is put back by the recovery that finds it (recover!), but for a new core that serves and may have written what the previous one cannot read, which stays [a-core-that-serves-is-not-taken-down-for-one-that-may-not]; a core it does put back gives way likewise, and it gives the upgrade its verdict under the same condition: restored only once all three serve on the previous release. The cli is replaced last, once the release is decided, and one that cannot be is put back without undoing it."
  {:evidence "round" :owner runtime/platform-runtime :reads [runtime/upgrade! runtime/recover!] :kind "guarantee" :source "judged"})

(Claim a-core-put-back-stays-recorded-until-it-serves
  "A core an upgrade set aside stays in that upgrade's record, with both releases, after its container is put back by the upgrade itself, a recovery or a bring-up, until it is seen to serve and intake and the dashboard were asked too, or it was asked, did not, and gave way to the new release's or had none to give way to. Where that one could not be started and the core put back may not read what it writes, the core stays recorded, the answer says so, and the next recovery tries the new one again, as often as recoveries are tried. So whoever is killed while it waits for that core, however often, leaves what the next recovery needs to end on the core that serves; and it is the same upgrade's record, so the recoveries of it are counted on [failed-recoveries-are-bounded]. Where nobody could tell whether the core serves, it stays recorded too. A core that no longer runs either of the upgrade's releases is settled at once [a-core-of-neither-release-is-left-alone]."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/upgrade! runtime/recover! runtime/up! runtime/recover-if-cut-off!] :kind "guarantee" :source "judged"})

(Claim a-core-that-serves-is-not-taken-down-for-one-that-may-not
  "Where a recovery finds the new release's core running, serving within the bound a core has to, and able to have written what the previous one cannot read, or one of the two releases does not say, that core stays and the previous one is not tried; intake and the dashboard are put back, and the verdict says that the core stays. Where the previous release says it reads all the new one writes, the previous one is put back. A recovery that cannot read the core's container before it puts anything back throws, with nothing changed and the record kept."
  {:evidence "test" :owner runtime/recover! :reads [runtime/recover!] :kind "guarantee" :source "judged"})

(Claim intake-ends-on-a-core-that-can-start
  "Where an upgrade cut off left the new release's core made and stopped, and the runtime refuses to start it, in the runtime's own words, intake's look starts the previous core, kept under its -prev name, in that same look, and leaves it running at every later one. It removes no container and renames none onto a name that is taken: the core it started has the recovery give it its own name back."
  {:evidence "test" :owner runtime/restore-cut-off-core! :reads [runtime/restore-cut-off-core!] :kind "guarantee" :source "judged"})

(Claim no-second-core-beside-one-that-runs
  "Neither a bring-up nor intake's look starts a core of the clutch beside one that runs, under its own name or its -prev name: a bring-up takes a core that runs as -prev for the clutch's core and leaves it, and intake, after a start the runtime did not answer, by deadline or a lost connection, starts nothing else in that look, since that start may still come through."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/up! runtime/restore-cut-off-core!] :kind "guarantee" :source "judged"})

(Claim a-core-of-neither-release-is-left-alone
  "Where the container under the core's name was made from an image that is neither the old nor the new one of the upgrade recorded cut off, a recovery, the one an upgrade runs first included, and intake's look settle the core in that record and neither stop, start, rename nor replace that container, whether or not it runs or serves. What else the upgrade set aside is still put back by the recovery, and the verdict it gives names the release the core runs."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/recover! runtime/upgrade! runtime/restore-cut-off-core!] :kind "guarantee" :source "judged"})

(Claim one-process-writes-the-store
  "Each process of a release that opens the clutch's store to write, the core, setup, gate and an import, which rewrites the paths in a store it carried in, first takes an exclusive lock of the kernel's on core/serving.lock in the clutch's home, and has the store open only while it holds that lock: the core until its process ends, or until it could not open the store, and setup, gate and the import until they have closed it. A core that finds it held says so once, opens nothing and binds no socket, and goes on once it is free, still looking for a cut-off upgrade meanwhile; setup, gate and the import refuse at once, naming why. What reads the store takes no lock. No process opens that file again while it holds the lock, since closing any descriptor of it would give the lock up."
  {:evidence "test" :owner release/core-release :reads [release/run! release/-main release/relocate-store!] :kind "guarantee" :source "judged"})

(Claim upgrade-restores-or-says-it-could-not-printed
  "upgrade-run prints one verdict line for what became of the clutch, `core upgrade REFUSED — <why> — restored <previous>` for upgrade!'s {:restored …}, `core upgrade FAILED — <why> — previous <previous> not restored` for its {:unrestored …}, and `core upgrade MIXED — <why> — the core stays on <new>, …` for its {:mixed …}, saying that intake, the dashboard and the cli are on the previous release; it records exit 1 for all three. A stop the container runtime refused, and a refused start of the previous core, are named in <why>."
  {:evidence "round" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})
