(ns canvas.claims.ui-hot-reload
  "The claims the ui-hot-reload design commits nido to: a landing is classified from what its arc
   changes against the declared bands, a Surface-only one runs the tests that reach Surface and moves the
   dashboard's container alone onto a release of its own, and every other landing upgrades every
   role of the clutch onto one release.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-container :as nido-container]
            [canvas.tasks.nido-land :as land]
            [canvas.session.chat :as chat]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.platform.runtime :as runtime]
            [canvas.tasks.nido-core :as nido-core]))

(Claim footprint-derived-from-declaration
  "The gate classifies each landing from the paths its arc changes against origin's main, at the landed tip, attributing each path by its root first. It is Surface-only exactly when every changed path is one of three kinds — a file under src/ that is the source of a namespace under a prefix the declaration in canvas/ gives the Surface band; a file under test/ or test-jvm/ that is the source of a test namespace the scoped set holds; or a file under canvas/ that declares only Surface modules [canvas-file-declares-only-surface] — and no src namespace outside Surface and Tasks reaches a Surface namespace through its requires. A changed resource, and any other file under test/ or test-jvm/ (a fixture, a helper namespace), is never Surface-only, whatever namespace it declares. A path under any other root, or anything the classification cannot read, answers not Surface-only. No option, label or design field sets it."
  {:evidence "round" :owner land/nido-land :reads [land/gate! land/nido-land] :kind "guarantee" :source "judged"})

(Claim surface-landing-runs-reaching-tests
  "For a Surface-only landing gate! runs exactly the test namespaces, in the bb suite and the JVM suite alike, whose transitive requires at the landed tip reach a Surface namespace; for every other landing it runs the whole of both suites, less only the tests that start a real fukan where landing-skips-only-the-fukan-tests lets it leave them out."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim surface-landing-moves-the-dashboard-alone
  "An upgrade owed only Surface-only landings asks the core, by the newest one's commit marked Surface-only, to move the dashboard alone onto a release of that commit [surface-landing-moves-the-dashboard-alone-read-by-the-upgrader]; where it moved, the verb prints one `land · ` line saying the dashboard moved onto the landing and the core was not upgraded. Where the upgrader refuses that for what that release holds outside the dashboard, the landings owe the whole clutch's upgrade from then on, which begins, as any, once its data is made; that is no failure and no try. An upgrade owed any landing not Surface-only asks for the whole clutch."
  {:evidence "round" :owner land/upgrade-cmd :reads [land/upgrade-cmd] :kind "guarantee" :source "judged"})

(Claim surface-landing-moves-the-dashboard-alone-read-by-the-upgrader
  "upgrade-dashboard! moves the dashboard's container alone onto a release only where every namespace outside the Surface band, and the pinned dependencies, are what the release the running core's container runs says it holds, whoever asked. Any other release is refused, naming what differs, as is the move where one of the two does not say, and nothing is stopped by it."
  {:evidence "test" :owner runtime/platform-runtime :reads [runtime/upgrade-dashboard! runtime/outside-difference] :kind "guarantee" :source "judged"})

(Claim a-dashboard-landing-s-release-is-of-its-commit
  "upgrade-run builds the release of a landing whose dashboard alone is owed from a clean export of the commit that landing goes onto, one origin's main holds, and every release image is built saying what it holds outside the dashboard."
  {:evidence "test" :owner nido-container/nido-container :reads [nido-container/upgrade-run nido-container/record-outside-dashboard!] :kind "guarantee" :source "judged"})

(Claim dashboard-move-leaves-the-core-release
  "A move of the dashboard alone stops none of the core, intake and cli containers, each of which keeps the release it runs."
  {:evidence "round" :owner runtime/upgrade-dashboard! :reads [runtime/upgrade-dashboard!] :kind "guarantee" :source "judged"})

(Claim dashboard-keeps-a-release-only-once-it-serves
  "The dashboard keeps the release a Surface-only landing (or nido core:upgrade :only dashboard) moved it onto only once it serves there; otherwise the dashboard container set aside is put back and must serve again. The move is recorded set aside before the dashboard is stopped, so one cut off is put back by the recovery that puts back any cut-off upgrade. Once it has begun the move, upgrade-dashboard! does not return before the dashboard serves on one of the two, or answers that it serves on neither, or that whether the one put back serves could not be asked."
  {:evidence "round" :owner runtime/upgrade-dashboard! :reads [runtime/upgrade-dashboard!] :kind "guarantee" :source "judged"})

(Claim dashboard-keeps-a-release-only-once-it-serves-printed
  "Where the dashboard did not keep the release, upgrade-run's verdict line says it was not moved and why: `dashboard move REFUSED — <why> — nothing was stopped` where the move never began, `dashboard move REFUSED — <why> — restored <previous>` only where the one set aside serves again, and `dashboard move FAILED — <why> — previous <previous> not restored` where it serves on neither, or where that is not known: <previous> is the release put back, <why> saying where it could not be asked whether it serves, or `unknown` where the move broke off without an answer."
  {:evidence "round" :owner nido-container/upgrade-run :reads [nido-container/upgrade-run] :kind "guarantee" :source "judged"})

(Claim upgrade-moves-all-three
  "upgrade! replaces the dashboard's container with the others onto the release it moves the core onto, so an upgrade that goes live leaves the core, intake and the dashboard on one release whatever a Surface-only landing moved the dashboard onto before it, and the cli too unless it could not be replaced, which the answer says, and drops the record of the dashboard's own release; a restore puts each container back as it ran before the upgrade."
  {:evidence "round" :owner runtime/upgrade! :reads [runtime/upgrade!] :kind "guarantee" :source "judged"})

(Claim status-names-each-services-release
  "bb nido:core:status names the release each of the core, intake and dashboard containers was made of, running or stopped, or says why they could not be read, and says so when the dashboard's is another than the core's, so two releases running at once never read as one."
  {:evidence "round" :owner nido-core/status :reads [nido-core/status] :kind "guarantee" :source "judged"})

(Claim published-landing-outlives-its-dashboard
  "The end of the dashboard process that published a landing (publish!) does not end that landing. In nido's runtime the landing runs as a :publish Job, in a container of its own the core owns, which holds no merge lane — the :landing Job it opens for its gate takes it — and the Job itself appends the landing's output and its exit line to the publish's kept file, so a dashboard whose container was replaced, by the upgrade a landing leaves owed or any other, ends nothing, and the one that took its place reads how the landing ended from that file. Which Job it is is kept beside the file: where the Job recorded no exit — cancelled, its budget run out, reaped — the dashboard asks the core how it ended and records that end there, saying of a landing that had begun that it may have pushed."
  {:evidence "round" :owner chat/publish! :reads [chat/publish!] :kind "guarantee" :source "judged"})
