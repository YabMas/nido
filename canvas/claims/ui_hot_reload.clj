(ns canvas.claims.ui-hot-reload
  "The claims the ui-hot-reload design commits nido to: a landing is classified from what its arc
   changes against the declared bands, a Surface-only one runs the tests that reach Surface and moves the
   dashboard alone onto a release of its own, and every other landing upgrades all three services
   onto one release.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-land :as land]
            [canvas.session.chat :as chat]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.core.release :as core-release]
            [canvas.tasks.nido-core :as nido-core]))

(Claim footprint-derived-from-declaration
  "The gate classifies each landing from the paths its arc changes against origin's main, at the landed tip, attributing each path by its root first. It is Surface-only exactly when every changed path is one of three kinds — a file under src/ that is the source of a namespace under a prefix the declaration in canvas/ gives the Surface band; a file under test/ or test-jvm/ that is the source of a test namespace the scoped set holds; or a file under canvas/ that declares only Surface modules [canvas-file-declares-only-surface] — and no src namespace outside Surface and Tasks reaches a Surface namespace through its requires. A changed resource, and any other file under test/ or test-jvm/ (a fixture, a helper namespace), is never Surface-only, whatever namespace it declares. A path under any other root, or anything the classification cannot read, answers not Surface-only. No option, label or design field sets it."
  {:evidence "round" :owner land/nido-land :reads [land/gate! land/nido-land] :kind "guarantee" :source "judged"})

(Claim surface-landing-runs-reaching-tests
  "For a Surface-only landing gate! runs exactly the test namespaces, in the bb suite and the JVM suite alike, whose transitive requires at the landed tip reach a Surface namespace; for every other landing it runs the whole of both suites, less only the tests that start a real fukan where landing-skips-only-the-fukan-tests lets it leave them out."
  {:evidence "round" :owner land/gate! :reads [land/gate!] :kind "guarantee" :source "judged"})

(Claim surface-landing-moves-the-dashboard-alone
  "After a pushed Surface-only landing, land rebases the root checkout onto origin's main — undone on failure, conflict or a checkout without the landing, as for every landing — and moves the dashboard alone onto the landed tree: it installs the checkout as a new release, points the dashboard's own release link at it, and restarts the dashboard alone. The core and the intake host keep their pids and their release, and core/current keeps naming the release the core runs. land prints one `land · ` line saying the dashboard moved onto the release and the core was not upgraded. A landing not Surface-only runs the rebase and the core upgrade, which puts all three services on one release."
  {:evidence "round" :owner land/nido-land :reads [land/land land/restart-daemon!] :kind "guarantee" :source "judged"})



(Claim dashboard-keeps-a-release-only-once-it-serves
  "The dashboard keeps the release a Surface-only landing moved it onto only once it serves there; otherwise its release link is put back on the release it ran and it is restarted there, and the landing's line says the dashboard was not moved and why. land does not return before the dashboard serves on one of the two, or says that it serves on neither."
  {:evidence "round" :owner core-release/core-release :reads [core-release/core-release] :kind "guarantee" :source "judged"})

(Claim upgrade-moves-all-three
  "upgrade! points the dashboard's release link at the release it points current at, so an upgrade that goes live leaves all three services on one release whatever a Surface-only landing moved the dashboard onto before it; a restore puts each link back on the release it pointed at before the upgrade."
  {:evidence "round" :owner core-release/upgrade! :reads [core-release/upgrade!] :kind "guarantee" :source "judged"})

(Claim status-names-each-services-release
  "bb nido:core:status names the release each of the three services runs — the core's (current), the intake host's and the dashboard's — so two releases running at once never read as one."
  {:evidence "round" :owner nido-core/status :reads [nido-core/status] :kind "guarantee" :source "judged"})

(Claim landing-declaration-says-what-main-does
  "The declaration of restart-daemon! and land in canvas/, and bb.edn's nido:land doc, describe the step after a push as this design makes it — the core upgrade, or the dashboard's move onto a release of its own for a Surface-only landing — and no canvas claim states a restart owed to the daemon and paid on its tick."
  {:evidence "round" :owner land/nido-land :reads [land/restart-daemon! land/nido-land] :kind "guarantee" :source "judged"})

(Claim published-landing-outlives-its-dashboard
  "A landing the dashboard publishes (publish!) runs in a session of its own and, where a user systemd manager can start one, a transient scope of its own, so the end of the dashboard process that published it — restarted by that landing's dashboard move or by the core upgrade — does not end the landing, and its restart-daemon! still runs."
  {:evidence "round" :owner chat/publish! :reads [chat/publish!] :kind "guarantee" :source "judged"})

