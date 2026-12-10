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
            [canvas.ui.reload :as reload]
            [canvas.ui.surface :as surface]))

(Claim footprint-derived-from-declaration
  "The gate classifies each landing from the paths its arc changes against origin's main, at the landed tip, attributing each path by its root first. It is Surface-only exactly when every changed path is one of three kinds — a file under src/ that is the source of a namespace under a prefix the declaration in canvas/ gives the Surface band; a file under test/ or test-jvm/ that is the source of a test namespace the scoped set holds; or a file under canvas/ that declares only Surface modules [canvas-file-declares-only-surface] — and no src namespace outside Surface and Tasks reaches a Surface namespace through its requires. A changed resource, and any other file under test/ or test-jvm/ (a fixture, a helper namespace), is never Surface-only, whatever namespace it declares. A path under any other root, or anything the classification cannot read, answers not Surface-only. No option, label or design field sets it."
  {:about [land/gate! land/nido-land] :evidence "round" :reads [land/gate! land/nido-land] :kind "guarantee" :source "judged"})

(Claim surface-landing-runs-reaching-tests
  "For a Surface-only landing the gate runs exactly the test namespaces, in the bb suite and the JVM suite alike, whose transitive requires at the landed tip reach a Surface namespace; for every other landing it runs the whole of both suites, as today."
  {:about [land/gate! nido-test/run] :evidence "round" :reads [land/gate! nido-test/run] :kind "guarantee" :source "judged"})

(Claim surface-landing-reloads-in-place
  "After a pushed Surface-only landing, land rebases the root checkout onto origin's main — undone on failure, conflict or a checkout without the landing, as today — and asks the running dashboard, over its loopback HTTP, to reload the seed namespaces design-footprint answers for the arc. When the dashboard confirms, no core upgrade runs and the core, the intake host and the dashboard keep their pids; land prints one `land · ` line saying the dashboard reloaded and the core was not upgraded. A landing not Surface-only runs the rebase and the core upgrade exactly as today."
  {:about [land/land land/restart-daemon!] :evidence "round" :reads [land/land land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim reload-sweeps-dependents-in-order
  "The dashboard's reload re-evaluates the namespaces it is named that the dashboard has loaded, and every loaded Surface namespace that transitively requires one of them; a named namespace the dashboard never loaded is left out, and nothing is restarted for it, each after the namespaces it requires, one reload at a time. Surface means the prefixes the declaration in canvas/ gives the Surface band, read as design-footprint reads them. Each top-level defonce a namespace's source shows is compared, by its text, with the one its loaded code was evaluated from: one the landing added, changed or removed is unmapped before its namespace is re-evaluated; every other keeps its value, even when its initializer calls a definition the landing changed. The reload is refused before it re-evaluates anything when a namespace it would evaluate breaks [surface-load-shape], when it would re-evaluate a namespace whose loaded defonce forms it did not record, or when the ns forms it would evaluate would load for the first time a namespace outside Surface or one with no source. A refused reload, and one that throws, is not confirmed. It requires with :reload no namespace outside Surface. It trusts [surface-load-shape] for what loading defines and does not vet what a definition's body or initializer calls: whatever such a call does at load time — define a defonce, load or evaluate code, change a name mapping — is outside these guarantees."
  {:about [surface/ui-server] :evidence "round" :owner surface/ui-server :reads [surface/ui-server] :kind "guarantee" :source "judged"})

(Claim server-dispatches-through-vars
  "The HTTP server start! starts calls handle-request, and the slow-request wrapper around it, through their vars on every request, so the first request after a reload completes is routed by the reloaded definitions."
  {:about [surface/start! surface/handle-request] :evidence "round" :reads [surface/start! surface/handle-request] :kind "guarantee" :source "judged"})

(Claim unconfirmed-reload-restarts
  "For a Surface-only landing, every outcome of its reload other than the dashboard's confirmation is one outcome, whatever its cause: land ends the dashboard process it asked, identified by the pid it read before asking, and waits for that process to exit; then restart-daemon! runs as for any other landing. Land does not return while that process is running. The landing's line says the reload was not confirmed and why."
  {:about [land/land land/restart-daemon!] :evidence "round" :reads [land/land land/restart-daemon!] :kind "guarantee" :source "judged"})

(Claim landing-declaration-says-what-main-does
  "The declaration of restart-daemon! and land in canvas/, and bb.edn's nido:land doc, describe the step after a push as this design makes it — the core upgrade, or the dashboard's reload for a Surface-only landing — and no canvas claim states a restart owed to the daemon and paid on its tick."
  {:about [land/restart-daemon! land/nido-land] :evidence "round" :reads [land/restart-daemon! land/nido-land] :kind "guarantee" :source "judged"})

(Claim published-landing-outlives-its-dashboard
  "A landing the dashboard publishes (publish!) runs in a session of its own and, where a user systemd manager can start one, a transient scope of its own, so the end of the dashboard process that published it — ended by that landing after an unconfirmed reload, or restarted by the core upgrade — does not end the landing, and its restart-daemon! still runs."
  {:about [chat/publish!] :evidence "round" :owner chat/publish! :reads [chat/publish!] :kind "guarantee" :source "judged"})

(Claim surface-load-shape
  "Every Surface source — a file under src/ whose namespace is under a prefix the declaration in canvas/ gives the Surface band — has the one shape the reload is built on: no reader conditional anywhere in it; exactly one ns form, its first top-level form, naming its own namespace, whose only clauses are :require — each libspec a namespace with at most :as — and :import; and after it only top-level def, defn, defn-, declare and defonce forms, each headed by that bare symbol and naming a symbol that is none of those five, with no symbol named defonce or defmulti anywhere else. One predicate in ui-reload decides it. The suite runs that predicate over every Surface source, in a test whose requires reach Surface, so every landing's gate runs it — a Surface-only one included. The reload runs the same predicate over every namespace it would evaluate. The rule is about the shape of what loading evaluates, never about what a definition calls."
  {:about [reload/ui-reload] :evidence "round" :owner reload/ui-reload :reads [reload/ui-reload] :kind "guarantee" :source "judged"})
