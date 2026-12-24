(ns canvas.session.postgres
  "Self-spec: `nido.session.shared-pg` and `nido.session.services.postgresql` — the database a
   session works against.

   Two modes, and the whole design is the trade between them. A PRIVATE cluster is an APFS clone
   of the project template: seconds to make, safe to destroy, and one per session. A SHARED
   cluster is one instance many sessions attach to: no clone cost at all, and everyone sees
   everyone's writes. A session picks per its profile and can switch with `isolate!`."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.patterns.fulfilment :refer [Fulfilment]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.launch :as launch]
            [canvas.session.service :as service]
            [canvas.session.state :as sstate]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-shared-pg
  "The per-project shared Postgres cluster: bringing it up, keeping it at main, and the
   application role that may not run DDL.

   Creation is under an OS FILE LOCK, because two sessions coming up at once would otherwise
   both find no cluster and both build one. The port is DERIVED from the project name rather
   than allocated, so the same project always lands on the same port and a stale connection
   string does not silently reach someone else's database.

   Migrations are advanced to `main@origin` rather than to the working copy: a shared cluster
   that followed one session's branch would break every other session on it.

   It owns the cluster's CONNECTION BUDGET, which the project declares on its shared
   :postgresql service: :max-connections, :reserved-connections, :session-connections and,
   for a runtime whose on-demand JVM is not running, :sleeping-connections. A start of the cluster writes the declared limit into a settings file its postgresql.conf
   includes, immediately before the postmaster starts; a running cluster is never restarted to
   apply a changed one. A shared-mode session start is admitted only when every runtime's claim,
   its own share and the reserve fit the limit the cluster STARTED with — admissions taken one at
   a time under the cluster's lock. A claim is taken at admission and released by an ATTEMPT to
   remove it from the claims file, made at every stop of its runtime and at a throw from the start
   that took it. An attempt has two outcomes: its write persists and the claim is gone, or its
   write throws, and it is reported naming the claims file and the runtime, does not throw on, and
   leaves the claim counted, with nothing kept to retry it."
  (Operation resolve-shared-port
    "A project's shared-cluster port, derived from its name within the clutch's band so it is
     stable across restarts, and held in the port ledger for the cluster."
    {:signature [:=> [:catn [:project-name :project/id]] :int]})
  (Operation with-lock
    "Run a function holding an exclusive OS file lock — what stops two sessions building the
     cluster at the same time."
    {:signature [:=> [:catn [:lock-path Path] [:f :any]] :any]})
  (Operation ensure-up!
    "Ensure the shared cluster exists and is running; a start runs it with the declared
     :max-connections. Opens no client connection."
    {:signature [:=> [:catn [:project-name :project/id] [:service-def [:maybe :map]]] :any]
     :delegates [with-lock resolve-shared-port sstate/shared-lock-file sstate/shared-pg-data-dir
                 sstate/write-shared-meta!]})
  (Operation validated-budget
    "A shared-mode definition's connection budget, parsed — refused, naming the field and the
     project, when :session-connections is not a positive integer. Touches no cluster."
    {:signature [:=> [:catn [:project-name :project/id] [:service-def :map]] :map]}
    (Claim sleeping-share-validated
      "validated-budget refuses a shared definition whose :sleeping-connections is declared as anything but a non-negative integer no greater than its :session-connections, naming the field and the project."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation started-with-limit
    "The max_connections the running shared cluster started with."
    {:signature [:=> [:catn [:project-name :project/id]] :int] :delegates [sstate/shared-pg-data-dir]})
  (Operation admit!
    "Admit a runtime on the cluster's budget for the connections the budget asks for — its
     :connections, else its :session-connections — answered as a value: admitted, holding a claim,
     or refused with the figures."
    {:signature [:=> [:catn [:project-name :project/id] [:instance-id :string] [:budget :map]] :map]
     :delegates [ensure-up! with-lock started-with-limit sstate/shared-claims-file sstate/shared-lock-file]}
    (Claim claim-is-the-share-asked
      "An admission leaves the runtime holding one claim, of exactly the connections it asked for, in place of any claim it held."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim refusal-leaves-the-claim-held
      "A refused admission changes no claim: a runtime that held one goes on holding it at the connections it had."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation refusal "The error a budget refusal is thrown as, naming the budget's figures."
    {:signature [:=> [:catn [:figures :map]] :any]}
    (Claim refusal-names-budget
      "A budget refusal's error names the project's shared cluster, its started-with max_connections, the reserve, how many runtimes are on it, what they claim, the connections the session asked for, and the ways out: stop a session, or raise :max-connections and restart the shared cluster."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation release-claim! "Release a runtime's claim on the cluster's budget."
    {:signature [:=> [:catn [:project-name :project/id] [:instance-id :string]] :any]
     :delegates [with-lock sstate/shared-claims-file sstate/shared-lock-file]})
  (Operation lower-claim! "Lower a runtime's claim on the cluster's budget to a smaller share."
    {:signature [:=> [:catn [:project-name :project/id] [:instance-id :string] [:connections :int]] :any]
     :delegates [with-lock sstate/shared-claims-file sstate/shared-lock-file]}
    (Claim lowering-only-lowers
      "lower-claim! never raises a claim, and gives none to a runtime that holds none."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim lowering-sets-the-share
      "A lower-claim! whose write succeeds leaves a claim that was above the share it is given at exactly that share."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation release-claims-of! "Release a runtime's claim on whichever project's cluster holds one."
    {:signature [:=> [:catn [:instance-id :string]] :any]
     :delegates [release-claim! sstate/shared-dir]})
  (Operation status "What state the shared cluster is in, and its connection budget."
    {:signature [:=> [:catn [:project-name :project/id] [:service-def [:maybe :map]]] :any]
     :delegates [sstate/read-shared-meta started-with-limit]})
  (Operation down! "Stop the shared cluster, preserving its data."
    {:signature [:=> [:catn [:project-name :project/id]] :any] :delegates [sstate/shared-pg-data-dir]})
  (Operation reset! "Drop the cluster's data and re-clone it from the template."
    {:signature [:=> [:catn [:project-name :project/id] [:service-def [:maybe :map]]] :any]
     :delegates [down! sstate/shared-pg-data-dir]})
  (Operation destroy! "Stop and remove the shared cluster entirely."
    {:signature [:=> [:catn [:project-name :project/id]] :any]})
  (Operation migration-file->version "A migration filename's version, or nil."
    {:signature [:=> [:catn [:filename :string]] [:maybe :int]]})
  (Operation migration-file->description "A migration filename's description."
    {:signature [:=> [:catn [:filename :string]] :string]})
  (Operation pending-migrations
    "The migrations the cluster has not applied — by membership, not by version order, since a
     branch session can apply a migration numbered above one main has yet to deliver."
    {:signature [:=> [:catn [:applied-versions [:set :int]] [:filenames [:vector :string]]] [:vector :string]]
     :delegates [migration-file->version]})
  (Operation app-role-sql
    "Idempotent SQL establishing the application role — which may read and write but NOT run
     DDL, so a session cannot migrate the cluster everyone else is on."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation run-owner-sql! "Run SQL against the shared cluster as its owner."
    {:signature [:=> [:catn [:opts :map]] :any]})
  (Operation ensure-app-role! "Create or refresh the DDL-less application role."
    {:signature [:=> [:catn [:opts :map]] :any] :delegates [app-role-sql run-owner-sql!]})
  (Operation history-insert-sql "One row matching what Flyway itself would have written."
    {:signature [:=> [:catn [:opts :map]] :string]})
  (Operation shared-applied-history "Every version the cluster has applied, and its highest rank."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation list-main-migration-files
    "The migration files on `main@origin`, read through jj — one checkout-free read, so a
     session's own branch cannot influence what the shared cluster migrates to."
    {:signature [:=> [:catn [:source-repo Path]] [:vector :string]]})
  (Operation main-holds-file? "Whether `main@origin` holds a file."
    {:signature [:=> [:catn [:source-repo Path] [:rel :string]] :boolean]})
  (Operation materialize-main-file! "Write one file as `main@origin` holds it to a path."
    {:signature [:=> [:catn [:source-repo Path] [:rel :string] [:target Path]] :any]})
  (Operation materialize-one! "Write one `main@origin` migration file into a directory."
    {:signature [:=> [:catn [:source-repo Path] [:dest-dir Path] [:filename :string]] :any]
     :delegates [materialize-main-file!]})
  (Operation main-commit
    "The commit `main@origin` names now: the main a shared runtime's checkout refresh is admitted
     against, pinned from the tree's examination to its write."
    {:signature [:=> [:catn [:repo Path]] :string]})
  (Operation offending-migrations
    "The migration files a revision would put in front of the shared cluster: every one it holds
     that `main@origin` lacks or holds with other content, read from the same directory and main
     revision `advance-shared-to-main!` applies — main as a commit pinned (`main`, else the one
     `main-commit` resolves once), so every read of one comparison sees one main. One identical
     to main's, or one deleted, is not."
    {:signature [:function
                 [:=> [:catn [:repo Path] [:rev :string]] [:vector :string]]
                 [:=> [:catn [:repo Path] [:rev :string] [:main [:maybe :string]]] [:vector :string]]]
     :delegates [main-commit]})
  (Operation migration-refusal
    "The error a shared runtime's checkout refresh is refused with for its offending migrations:
     it names them and the runtime's sessions, and says how to isolate the session's database,
     what isolating does, how `share` returns it, and the other ways out."
    {:signature [:=> [:catn [:refused :map]] :any]})
  (Operation advance-shared-to-main! "Apply every pending `main@origin` migration."
    {:signature [:=> [:catn [:opts :map]] :any]
     :delegates [list-main-migration-files pending-migrations materialize-one! shared-applied-history history-insert-sql]})
  (Operation ensure-ready! "Bring the shared cluster up, migrated and with its app role in place."
    {:signature [:=> [:catn [:project-name :project/id] [:opts :map]] :any]
     :delegates [ensure-up! advance-shared-to-main! ensure-app-role!]})
  (Claim shared-limit-declared
    "Every start nido makes of a project's shared cluster runs its postmaster with the
   max_connections the project's shared :postgresql service declares as :max-connections at that
   start, or nido's default when it declares none, written into a settings file the cluster's
   postgresql.conf includes as its last line, immediately before that start and at no other time;
   that start also drops any max_connections an ALTER SYSTEM left in postgresql.auto.conf, so the
   settings file is what the postmaster applies. The limit a running cluster started with is read
   from that file, or, for a postmaster nido found running with no such file, from what PostgreSQL
   applied: the max_connections postgresql.auto.conf sets, else the one the cluster's own
   postgresql.conf sets, else PostgreSQL's stock 100."
    {:evidence "round" :reads [session-shared-pg ensure-up!] :kind "guarantee" :source "judged"})
  (Claim no-restart-to-apply
    "nido never stops or restarts a serving shared cluster to apply a changed :max-connections; a
   changed value reaches the cluster at its next start, and until then admission judges against the
   value it is running with."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim admitted-before-jvm
    "admit! answers a runtime admitted exactly when the connections the other runtimes on the cluster claim, plus the connections it asks for, plus :reserved-connections, are at most the cluster's started-with limit."
    {:evidence "round" :reads [admit! started-with-limit] :kind "guarantee" :source "judged"})
  (Claim one-admission-at-a-time
    "Admissions, releases and lowerings of claims on one project's cluster are made one at a time, so each reads the claims every earlier one left."
    {:evidence "round" :reads [admit! release-claim! lower-claim!] :kind "guarantee" :source "judged"})
  (Claim claims-count-every-sibling
    "The connections claimed on a shared cluster are the sum, over every runtime on it that holds a claim or is registered as up, of what its claim holds, a runtime registered as up with no claim being counted at the :session-connections of the definition being admitted."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim claims-end-with-the-boot
    "A claim taken before the host last booted is not counted, and one whose time cannot be read is."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim failed-release-is-reported
    "A release or a lowering whose write fails is reported naming the claims file and the runtime."
    {:evidence "round" :reads [release-claim! lower-claim!] :kind "guarantee" :source "judged"})
  (Claim failed-release-throws-nothing
    "A release or a lowering whose write fails throws nothing, so the stop it is part of goes on."
    {:evidence "round" :reads [release-claim! lower-claim!] :kind "guarantee" :source "judged"})
  (Claim failed-release-stays-counted
    "A release or a lowering whose write fails leaves the claim counted as it was."
    {:evidence "round" :reads [release-claim! lower-claim!] :kind "guarantee" :source "judged"}))

(Module services-postgresql
  "The Postgres service itself: initdb, clone, start, stop, and the fresh-database setup.

   `clone-pgdata!` is the reason a session comes up in seconds — an APFS copy-on-write clone of
   the project template rather than an initdb and a migration run per session."
  (Operation find-pg-bin-dir "Where the Postgres binaries are."
    {:signature [:=> [:catn] [:maybe Path]]})
  (Operation pg-cmd "One Postgres command's full path."
    {:signature [:=> [:catn [:bin-dir Path] [:cmd :string]] :string]})
  (Operation flyway-checksum
    "A Flyway-compatible checksum of a migration file — computed here so a row nido inserts is
     indistinguishable from one Flyway would have."
    {:signature [:=> [:catn [:file-path Path]] :any]})
  (Operation initdb!
    "Initialise a cluster if it is not already. Idempotent. A nil locale is C; any other is the
     default collation of every database later created without one of its own."
    {:signature [:=> [:catn [:bin-dir Path] [:data-dir Path] [:db-user :string]
                         [:locale [:maybe :string]]] :any]
     :delegates [pg-cmd]})
  (Operation template-stopped?
    "Whether a data directory has no live postmaster — checked before cloning, because cloning a
     running cluster copies its in-flight state."
    {:signature [:=> [:catn [:data-dir Path]] :boolean]})
  (Operation clone-pgdata! "APFS copy-on-write clone of a data directory."
    {:signature [:=> [:catn [:source-data-dir Path] [:target-data-dir Path]] :any]
     :delegates [template-stopped?]})
  (Operation pg-ctl-start!
    "Start a project-wide cluster — the shared one Sessions use, the test cluster, a template — on
     a port, with server settings that override its postgresql.conf, pg_ctl started through
     platform-launch's start-owned! in a :session Enclosure of its own owned by its clutch's
     :operator Owner, so its postmaster sits there, uncapped and ranked as a session, whoever
     started it."
    {:signature [:=> [:catn [:bin-dir Path] [:data-dir Path] [:pg-port :int] [:log-path Path]
                            [:socket-dir [:? :any]] [:server-settings [:? [:map-of :string :any]]]] :any]
     :delegates [pg-cmd run-in-enclosure! enclosure/make launch/operator-enclosure]})
  (Operation run-in-enclosure!
    "Run a command in a given Enclosure through platform-launch's start-owned!, to its exit or a
     deadline, answered as its exit and output — 124 when the deadline ended it, 127 when it did
     not start. What it forks stays in the Enclosure past its exit, whatever ends its starter."
    {:signature [:=> [:catn [:enclosure :map] [:env [:map-of :string :string]] [:argv [:sequential :string]]
                            [:timeout-ms :int]]
                 [:map [:exit :int] [:out :string] [:err :string]]]
     :delegates [launch/start-owned! launch/argv-in launch/exit-of]})
  (Operation wait-for-tcp! "Block until a port accepts connections, or give up."
    {:signature [:=> [:catn [:pg-port :int] [:opts [:? :any]]] :any]})
  (Operation pg-ctl-stop! "Stop a cluster. True on a clean shutdown."
    {:signature [:=> [:catn [:data-dir Path]] :boolean] :delegates [pg-cmd find-pg-bin-dir]})
  (Operation read-pg-pid "A running cluster's postmaster pid."
    {:signature [:=> [:catn [:data-dir Path]] [:maybe :int]]})
  (Operation detect-running-postmaster "Whether a data directory has a live postmaster, and which."
    {:signature [:=> [:catn [:data-dir Path]] :map]})
  (Operation with-start-admission
    "Run a function that may start a cluster admitted: under a memory lease taken before any lock
     the function takes, unless a start already admitted covers it or the cluster already runs."
    {:signature [:=> [:catn [:data-dir Path] [:f :any]] :any]
     :delegates [detect-running-postmaster]})
  (Operation finish-stopping!
    "Complete a postmaster's requested shutdown, so a start never adopts a cluster refusing connections."
    {:signature [:=> [:catn [:data-dir Path] [:existing [:maybe :map]]] [:maybe :map]]
     :delegates [pg-ctl-stop! detect-running-postmaster]})
  (Operation dropdb! "Drop a database if it exists."
    {:signature [:=> [:catn [:bin-dir Path] [:pg-port :int] [:db-user :string] [:db-name :string]] :any]
     :delegates [pg-cmd]})
  (Operation setup-fresh-database! "Create the application database and apply its baseline."
    {:signature [:=> [:catn [:opts :map]] :any] :delegates [pg-cmd flyway-checksum]})
  (Operation resolve-pg-mode
    "The effective provisioning mode for a service — private clone or shared cluster."
    {:signature [:=> [:catn [:service-def :map]] :keyword]})
  (Operation ready-shared-for-app!
    "Ready a running runtime's database for an app start: when its :postgresql service is in
     :shared mode, bring the shared cluster up and to main@origin through ensure-ready!, with the
     opts the service's own start derives; for any other runtime, nothing. Every app start on a
     running runtime calls it first, because the app's own Flyway migrates whatever schema it
     finds, and the service's start ran only once, when the runtime came up."
    {:signature [:=> [:catn [:session :map]] :any]})
  (Operation admit-awake!
    "Admit a running runtime at its full share, before its on-demand JVM starts."
    {:signature [:=> [:catn [:session :map]] :any]
     :delegates [resolve-pg-mode validated-budget admit! refusal]}
    (Claim awake-share-admitted-or-thrown
      "For a runtime on the shared cluster whose service declares :sleeping-connections, admit-awake! returns only once the runtime holds a claim of its full :session-connections, and throws the budget refusal when it is not admitted at that."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim no-sleeping-share-no-admission
      "For a runtime whose :postgresql service is not shared or declares no :sleeping-connections, admit-awake! returns without asking for admission."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Operation lower-asleep!
    "Lower a running runtime's claim to its declared sleeping share, once its on-demand JVM is gone."
    {:signature [:=> [:catn [:session :map]] :any]
     :delegates [resolve-pg-mode validated-budget lower-claim!]}
    (Claim asleep-share-lowers-the-claim
      "For a runtime on the shared cluster whose service declares :sleeping-connections, lower-asleep! has lower-claim! lower the runtime's claim to exactly that share."
      {:evidence "round" :kind "guarantee" :source "judged"})
    (Claim no-sleeping-share-no-lowering
      "For a runtime whose :postgresql service is not shared or declares no :sleeping-connections, lower-asleep! lowers no claim."
      {:evidence "round" :kind "guarantee" :source "judged"}))
  (Claim admitted-before-jvm-refusal-throws
    "On a refused admission the :postgresql service throws, so no service declared after it — the session's JVM included — is started."
    {:evidence "round" :reads [services-postgresql with-start-admission] :kind "guarantee" :source "judged"})
  (Claim declared-or-refused
    "The :postgresql service refuses a shared-mode start whose definition does not declare :session-connections as a positive integer before session-shared-pg is asked to admit it or ensure-ready! is called — so before the shared cluster is seeded, started or connected to, and before any later service, the session's JVM included, is started — with an error that names the missing or invalid field :session-connections and the project whose shared :postgresql service lacks it, kept as a failed start like any other; no shared-mode start proceeds without it."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim demand-declared-not-derived
    "A runtime's connection demand is what its project declares on its shared :postgresql service: nido neither reads pool sizes out of a project's configuration or templates to derive it nor rewrites them to fit."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim sleeping-start-asks-the-sleeping-share
    "The :postgresql service's shared start asks admission for the declared :sleeping-connections when the runtime's JVM is started on demand and its project declares that share, and for the full :session-connections otherwise."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim claim-released-at-every-stop
    "nido attempts to release a runtime's claim at the :postgresql stop, rollback included, at its stop-recorded!, and at a throw from the shared start that took the claim, whether or not the runtime's processes were confirmed gone."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim refused-start-is-kept
    "A session start refused on the connection budget is kept as a failed start like any other."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim only-a-front-moves-a-share
    "Between a runtime's start and its stop nothing changes its claim but the front of its on-demand JVM, so a runtime whose JVM is not started on demand keeps the claim its start took."
    {:evidence "round" :kind "guarantee" :source "judged"}))

;; The Postgres service is one implementation of the session-service protocol, by dispatch on
;; :postgresql. Declared beside the supplier because the protocol must not name its implementations.
(Fulfilment postgresql-starts-service {:satisfier services-postgresql :surface service/start-service!})
(Fulfilment postgresql-stops-service {:satisfier services-postgresql :surface service/stop-service!})
(Fulfilment postgresql-stops-recorded {:satisfier services-postgresql :surface service/stop-recorded!})
(Fulfilment postgresql-reports-status {:satisfier services-postgresql :surface service/service-status})
