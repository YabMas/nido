(ns canvas.claims.shared-advance-app-start
  "The claims the shared-advance-before-app-start design (workstream ws-20261204-60fc3a, phoned
   home from clutch brian as defect-bf6837b006ca677abb71b0ff) commits nido to. Each Claim's name
   is the claim's id, its docstring the statement, and its :about the elements it is about — the
   same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.misc :refer [start-app!]]
            [canvas.session.postgres :refer [ensure-ready! ready-shared-for-app! services-postgresql]]
            [canvas.session.provisioning :refer [reconcile-app! session-engine]]))

(Claim shared-advance-before-every-app-start
  "On a runtime whose :postgresql service is in :shared mode, start-app! evaluates an app's start form — at an on-demand JVM start, at the front's restart of an app found down in a running JVM, or from reconcile-app! — only after ready-shared-for-app! has returned for that runtime in the same start, under the runtime's lock. So the app's Flyway finds the shared cluster already at main@origin, with a migration main re-versioned re-keyed rather than pending."
  {:about [start-app! reconcile-app! session-engine ready-shared-for-app!] :evidence "round" :reads [start-app! reconcile-app! session-engine ready-shared-for-app!] :kind "guarantee" :source "judged"})

(Claim one-derivation-of-shared-ready-opts
  "The opts the :postgresql service's shared start and ready-shared-for-app! pass to ensure-ready! (database, owner, schema, app role, source repo, max connections) are computed by one function of the service definition and the runtime's project, so the two cannot advance the cluster differently."
  {:about [services-postgresql ready-shared-for-app! ensure-ready!] :evidence "round" :reads [services-postgresql ready-shared-for-app! ensure-ready!] :kind "guarantee" :source "judged"})

(Claim advance-failure-fails-the-app-start
  "When ready-shared-for-app! throws, no start form is evaluated by that start. An on-demand start keeps it as its failure, with the advance's error as the cause, and settles the front as for any failed start. The front's restart of an app found down in a running JVM delivers it as that app's readiness error, with the advance's error as the cause, and logs it, as it does a failed start-app! there. reconcile-app! lets it propagate to its caller, as an exception from start-app! would."
  {:about [ready-shared-for-app! reconcile-app! session-engine] :evidence "round" :reads [ready-shared-for-app! reconcile-app! session-engine] :kind "guarantee" :source "judged"})

(Claim private-runtimes-not-advanced
  "For a runtime whose :postgresql service is in :clone or :isolated mode, or which declares no :postgresql service, ready-shared-for-app! does nothing. It starts no cluster, takes no shared lock and runs no jj or psql."
  {:about [ready-shared-for-app!] :evidence "round" :owner ready-shared-for-app! :reads [ready-shared-for-app!] :kind "guarantee" :source "judged"})

(Claim app-start-advance-verified-by-tests
  "With this change, tests run by `bb nido:test` include one in which a :shared runtime is up, main restamps a migration the shared cluster already applied, and the runtime's on-demand JVM then starts again. The start succeeds, and the shared history holds exactly one row for that migration, under main's new version. Further tests show reconcile-app! advancing before it starts a down app on a :shared runtime, an advance failure failing the on-demand start with that cause, and a private-mode runtime running no advance. `bb nido:test` and `bb nido:design:check` pass."
  {:about [ready-shared-for-app! reconcile-app! session-engine] :evidence "round" :reads [ready-shared-for-app! reconcile-app! session-engine] :kind "guarantee" :source "judged"})

(Claim fix-lands-through-nido-land
  "The change reaches main through `bb nido:land`, which runs `bb nido:test` and `bb nido:land:check` before it pushes main, and not by a push that bypasses it."
  {:about [ready-shared-for-app! reconcile-app! session-engine] :evidence "round" :reads [ready-shared-for-app! reconcile-app! session-engine] :kind "guarantee" :source "judged"})
