(ns canvas.claims.shared-advance-app-start
  "The claims the shared-advance-before-app-start design (workstream ws-20261204-60fc3a, phoned
   home from clutch brian as defect-bf6837b006ca677abb71b0ff) commits nido to. Each Claim's name
   is the claim's id, its docstring the statement, and its :reads the elements it is about — the
   same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.misc :refer [start-app!]]
            [canvas.session.postgres :refer [ensure-ready! ready-shared-for-app! services-postgresql]]
            [canvas.session.provisioning :refer [reconcile-app! session-engine]]))

(Claim shared-advance-before-every-app-start
  "On a runtime whose :postgresql service is in :shared mode, session-engine has start-app! evaluate an app's start form — at an on-demand JVM start, at the front's restart of an app found down in a running JVM, or from reconcile-app! — only after ready-shared-for-app! has returned for that runtime in the same start, under the runtime's lock, so the app's Flyway finds the shared cluster already at main@origin, with a migration main re-versioned re-keyed rather than pending."
  {:evidence "round" :owner session-engine :reads [session-engine reconcile-app! canvas.session.provisioning/start-session!] :kind "guarantee" :source "judged"})

(Claim one-derivation-of-shared-ready-opts
  "The :postgresql service's shared start and ready-shared-for-app! pass session-shared-pg's ensure-ready! opts (database, owner, schema, app role, source repo, max connections) computed by one derivation from the service definition and the runtime's project, so the two cannot advance the cluster differently."
  {:evidence "round" :owner services-postgresql :reads [services-postgresql ready-shared-for-app!] :kind "guarantee" :source "judged"})

(Claim advance-failure-fails-the-app-start
  "When ready-shared-for-app! throws, session-engine evaluates no start form in that start: an on-demand start keeps it as its failure, with the advance's error as the cause, and settles the front as for any failed start; the front's restart of an app found down in a running JVM delivers it as that app's readiness error, with the advance's error as the cause, and logs it, as it does a failed start-app! there; and reconcile-app! lets it propagate to its caller, as an exception from start-app! would."
  {:evidence "round" :owner session-engine :reads [session-engine reconcile-app!] :kind "guarantee" :source "judged"})

(Claim private-runtimes-not-advanced
  "For a runtime whose :postgresql service is in :clone or :isolated mode, or which declares no :postgresql service, ready-shared-for-app! does nothing. It starts no cluster, takes no shared lock and runs no jj or psql."
  {:evidence "round" :owner ready-shared-for-app! :reads [ready-shared-for-app!] :kind "guarantee" :source "judged"})

