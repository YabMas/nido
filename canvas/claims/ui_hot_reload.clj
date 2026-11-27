(ns canvas.claims.ui-hot-reload
  "The claims the ui-hot-reload design commits nido to: a landing is classified from what its arc
   changes against the declared bands, a Surface-only one runs the tests that reach Surface and is
   reloaded in the running dashboard, and anything short of the dashboard's confirmation takes the
   core upgrade.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-land :as land]
            [canvas.session.chat :as chat]
            [canvas.tasks.nido-test :as nido-test]
            [canvas.ui.surface :as surface]))

(Claim footprint-derived-from-declaration
  "The gate classifies each landing from the paths its arc changes against origin's main, at the landed tip. It is Surface-only exactly when every changed path is one of two kinds — a source file of a namespace under a prefix the declaration in canvas/ gives the Surface band, or a test-tree file that is the source of a test namespace the scoped set holds — and no src namespace outside Surface and Tasks reaches a Surface namespace through its requires. A changed resource, and any other test-tree file (a fixture, a helper namespace), is never Surface-only. Any other path, or anything the classification cannot read, answers not Surface-only. No option, label or design field sets it."
  {:about [land/gate! land/nido-land] :evidence "round"})

(Claim surface-landing-runs-reaching-tests
  "For a Surface-only landing the gate runs exactly the test namespaces, in the bb suite and the JVM suite alike, whose transitive requires at the landed tip reach a Surface namespace; for every other landing it runs the whole of both suites, as today."
  {:about [land/gate! nido-test/run] :evidence "round"})

(Claim surface-landing-reloads-in-place
  "After a pushed Surface-only landing, land rebases the root checkout onto origin's main — undone on failure, conflict or a checkout without the landing, as today — and asks the running dashboard, over its loopback HTTP, to reload the seed namespaces design-footprint answers for the arc. When the dashboard confirms, no core upgrade runs and the core, the intake host and the dashboard keep their pids; land prints one `land · ` line saying the dashboard reloaded and the core was not upgraded. A landing not Surface-only runs the rebase and the core upgrade exactly as today."
  {:about [land/land land/restart-daemon!] :evidence "round"})

(Claim reload-sweeps-dependents-in-order
  "The dashboard's reload re-evaluates the namespaces it is named and every loaded Surface namespace that transitively requires one of them, each after the namespaces it requires, one reload at a time. A var defined by a plain defonce or defmulti form — at the top level or inside top-level dos, bare or clojure.core-qualified, its body holding no other — that the landing changed is unmapped before its namespace is re-evaluated; every other such defonce keeps its value. When any namespace the reload would re-evaluate holds a defonce or defmulti any other way, or calls at its top level a macro from outside clojure.core or a head it does not resolve, the reload is refused before it re-evaluates anything, and the dashboard does not confirm it. It re-evaluates no namespace outside Surface."
  {:about [surface/ui-server] :evidence "round"})

(Claim server-dispatches-through-vars
  "The HTTP server start! starts calls handle-request, and the slow-request wrapper around it, through their vars on every request, so the first request after a reload completes is routed by the reloaded definitions."
  {:about [surface/start! surface/handle-request] :evidence "round"})

(Claim unconfirmed-reload-restarts
  "For a Surface-only landing, every outcome of its reload other than the dashboard's confirmation is one outcome, whatever its cause: land ends the dashboard process it asked, identified by the pid it read before asking, and waits for that process to exit; then restart-daemon! runs as for any other landing. Land does not return while that process is running. The landing's line says the reload was not confirmed and why."
  {:about [land/land land/restart-daemon!] :evidence "round"})

(Claim landing-declaration-says-what-main-does
  "The declaration of restart-daemon! and land in canvas/, and bb.edn's nido:land doc, describe the step after a push as this design makes it — the core upgrade, or the dashboard's reload for a Surface-only landing — and no canvas claim states a restart owed to the daemon and paid on its tick."
  {:about [land/restart-daemon! land/nido-land] :evidence "round"})

(Claim published-landing-outlives-its-dashboard
  "A landing the dashboard publishes (publish!) runs in a session of its own and, where a user systemd manager can start one, a transient scope of its own, so the end of the dashboard process that published it — ended by that landing after an unconfirmed reload, or restarted by the core upgrade — does not end the landing, and its restart-daemon! still runs."
  {:about [chat/publish!] :evidence "round"})
