(ns canvas.claims.test-databases
  "The claims the per-session test database design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.postgres :refer [session-shared-pg]]
            [canvas.session.test-pg :refer [session-test-pg ensure-ready! session-db-name
                                            ensure-session-db! drop-session-db!]
             :as tpg]))

(Claim test-db-per-session
  "Every session whose project declares a test database is handed, in its service context, exactly one test database, and no two sessions of a project are handed the same one: the database records the session it was made for, and a session whose id gives a name that is already another's is refused, never handed it."
  {:evidence "round" :owner tpg/session-test-pg :reads [ensure-session-db! session-db-name] :kind "guarantee" :source "judged"})

(Claim one-test-cluster-per-project
  "Every test database nido creates for a project lives in that project's one test cluster; starting a session never starts a test postmaster when the project's test cluster is already running, so a project runs at most one test postmaster however many sessions it has. A session on a private dev cluster still runs its own dev postmaster; that is the dev side's cost, not the test side's."
  {:evidence "round" :owner tpg/session-test-pg :reads [ensure-ready! session-test-pg] :kind "guarantee" :source "judged"})

(Claim test-cluster-is-disposable
  "Unless the project's declared :settings say otherwise, the test cluster runs with fsync, full_page_writes and synchronous_commit off, trading its databases' survival across a crash for speed; nothing in it is worth more than the rebuild."
  {:evidence "round" :owner session-test-pg :reads [session-test-pg] :kind "guarantee" :source "judged"})

(Claim lost-test-db-rebuilt-by-next-run
  "A session whose test database is gone is handed it again at its next bring-up, or the next time its context is made for a runtime it shares: under the same name, in the project's test cluster, made as a new session's is [template-is-nidos-alone]. The credentials its context gives may also create it, so a project's own test fixture can rebuild it within a run; what that fixture then does about its cached connections and its branch's migrations is the project's."
  {:evidence "round" :owner session-test-pg :reads [session-test-pg] :kind "guarantee" :source "judged"})

(Claim test-cluster-rebuilt-only-when-down
  "A session start never deletes or reinitializes the project's test cluster while a postmaster is running over it; the operator's reset! is the only thing that rebuilds a running test cluster."
  {:evidence "round" :owner tpg/session-test-pg :reads [ensure-ready! tpg/reset!] :kind "guarantee" :source "judged"})

(Claim dev-cluster-untouched
  "session-test-pg creates every test database in the project's test cluster and never in the shared cluster, and nothing else in nido creates a test database."
  {:evidence "round" :owner tpg/session-test-pg :reads [tpg/session-test-pg tpg/ensure-session-db!] :kind "guarantee" :source "judged"})

(Claim dev-cluster-untouched-durability
  "Nothing changes the shared cluster's durability settings: session-shared-pg, the only writer of the shared cluster's configuration, writes no durability setting into it."
  {:evidence "round" :owner session-shared-pg :reads [session-shared-pg] :kind "guarantee" :source "judged"})

(Claim template-is-nidos-alone
  "The template database every session's test database is cloned from is built by nido from the baseline main@origin holds and migrated to main@origin only, and no session's service context names it. Nido's build and its advance are all that write to it, and the advance reads every migration it applies at main@origin, so a branch's own migration has no way in. A template built from any other baseline is built again at the next session start, never while a session's database is being cloned from it, and no session's database is dropped for it. Where main@origin holds no baseline there is no template: a session is given a database built from its own checkout's baseline, which no other session's is cloned from. Where main@origin cannot be read the start is refused, saying so. Only a project with no source repository to read main from has its template built from a session's checkout."
  {:evidence "round" :owner tpg/session-test-pg :reads [ensure-ready! session-test-pg] :kind "guarantee" :source "judged"})

(Claim test-connections-bounded-apart
  "Test database connections count only against the test cluster's own max_connections, which the project's service definition declares; none count against the shared cluster's."
  {:evidence "round" :owner session-test-pg :reads [session-test-pg] :kind "guarantee" :source "judged"})

(Claim test-db-ends-with-its-session
  "The session destroy verb drops the session's test database, bringing the project's test cluster up to do so when it is down; stopping a session keeps it, unless the test cluster itself is reset or rebuilt meanwhile, which takes every session's test database with it. The one a session had before nido recorded whose each is goes at the session's next start, or with its destroy, unless another session nido knows of gives the same name, and at a start only while nothing is connected to it. A session that ends without the destroy verb leaves its test database in the test cluster until the cluster is reset or rebuilt."
  {:evidence "round" :owner tpg/session-test-pg :reads [drop-session-db! ensure-session-db!] :kind "guarantee" :source "judged"})

(Claim test-run-uses-only-its-own-db
  "The test database a session's service context names is that session's own [test-db-per-session] and lies in the project's test cluster, never in the cluster the dev database the session's :postgresql service names lies in, so a test run that connects where its context says reaches neither the dev database nor another session's."
  {:evidence "round" :owner session-test-pg :reads [session-test-pg] :kind "guarantee" :source "judged"})
