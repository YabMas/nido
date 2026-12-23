(ns nido.session.shared-pg-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures]]
   [nido.platform.launch]
   [nido.platform.process :as proc]
   [nido.session.services.postgresql :as pg]
   [nido.session.state :as state]
   [nido.session.shared-pg :as shared]))

;; These tests pin ports outside the run's clutch band, as a machine not yet adopted picks them.
(use-fixtures :each (fn [f] (with-redefs [nido.platform.process/rest-of-band (constantly nil)] (f))))


(deftest with-lock-serializes-and-returns-body-value
  (let [lock (str (fs/path (fs/create-temp-dir) "t.lock"))]
    (is (= :ok (shared/with-lock lock (fn [] :ok))))
    ;; lock file is released (deletable) after the body returns
    (is (= :again (shared/with-lock lock (fn [] :again))))))

(deftest with-lock-queues-threads-of-one-process
  ;; Two Runs starting shared sessions in the daemon at the same instant: an OS
  ;; file lock is per-JVM, so without an in-process monitor the second thread
  ;; throws OverlappingFileLockException instead of waiting its turn.
  (let [lock    (str (fs/path (fs/create-temp-dir) "shared.lock"))
        inside  (atom 0)
        overlap (atom false)
        body    (fn []
                  (when (> (swap! inside inc) 1) (reset! overlap true))
                  (Thread/sleep 50)
                  (swap! inside dec)
                  :done)
        futs    (doall (repeatedly 4 #(future (shared/with-lock lock body))))]
    (is (= [:done :done :done :done] (mapv deref futs)))
    (is (false? @overlap) "bodies must not run concurrently")))

(deftest resolve-shared-port-is-deterministic-per-project
  (is (= (shared/resolve-shared-port "brian")
         (shared/resolve-shared-port "brian")))
  (is (<= 5500 (shared/resolve-shared-port "brian") 7499)))

(deftest ensure-up-requires-an-initialized-template
  ;; With no template for a bogus project, ensure-up! must fail clearly rather
  ;; than initdb a blank cluster.
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"[Tt]emplate"
       (shared/ensure-up! "definitely-not-a-real-project-xyz" nil))))

(deftest down-removes-stale-pid-without-calling-pg-ctl-stop
  (let [tmp (str (fs/create-temp-dir))
        _ (spit (str (fs/path tmp "PG_VERSION")) "17")
        stop-called (atom false)
        deleted (atom nil)]
    (with-redefs [state/shared-pg-data-dir (fn [_] tmp)
                  pg/detect-running-postmaster (fn [_] {:status :stale :pid-file (str (fs/path tmp "postmaster.pid"))})
                  pg/pg-ctl-stop! (fn [_] (reset! stop-called true))
                  fs/delete-if-exists (fn [p] (reset! deleted p))]
      (shared/down! "proj")
      (is (false? @stop-called) "must NOT pg-ctl-stop a dead cluster")
      (is (= (str (fs/path tmp "postmaster.pid")) @deleted) "must remove the stale pid file"))
    (fs/delete-tree tmp)))

(deftest down-stops-a-running-cluster
  (let [tmp (str (fs/create-temp-dir))
        _ (spit (str (fs/path tmp "PG_VERSION")) "17")
        stop-called (atom false)]
    (with-redefs [state/shared-pg-data-dir (fn [_] tmp)
                  pg/detect-running-postmaster (fn [_] {:status :running :pid 123 :port 6145})
                  pg/pg-ctl-stop! (fn [_] (reset! stop-called true))]
      (shared/down! "proj")
      (is (true? @stop-called)))
    (fs/delete-tree tmp)))

;; A shared cluster caught in a smart shutdown refuses every new connection
;; while its pid stays alive; the start path must finish that shutdown and
;; start a fresh postmaster rather than hand sessions a port nothing can use.

(deftest start-existing-restarts-a-cluster-that-is-shutting-down
  (let [calls (atom [])
        state (atom {:status :stopping :pid 123 :port 6145})]
    (with-redefs [state/shared-pg-data-dir     (let [d (str (fs/create-temp-dir))] (fn [_] d))
                  state/shared-log-file        (fn [_] "/d.log")
                  state/read-shared-meta       (fn [_] {})
                  state/write-shared-meta!     (fn [& _] nil)
                  pg/find-pg-bin-dir           (constantly "/bin")
                  pg/detect-running-postmaster (fn [_] @state)
                  pg/pg-ctl-stop!              (fn [_] (swap! calls conj :stop) (reset! state nil) true)
                  pg/pg-ctl-start!             (fn [& _] (swap! calls conj :start))
                  pg/wait-for-tcp!             (fn [_] true)
                  shared/resolve-shared-port   (constantly 6145)
                  proc/tcp-open?               (fn [_] false)]
      (is (= 6145 (#'shared/start-existing! "brian" 200)))
      (is (= [:stop :start] @calls)))))

(deftest the-shared-cluster-starts-with-room-for-a-fleet-of-sessions
  ;; A stock initdb allows 100 connections — what the template's cloned
  ;; postgresql.conf carries — and a dozen brian sessions hold several hundred,
  ;; so the next session's boot was refused with `too many clients already`.
  (if-not (try (some? (pg/find-pg-bin-dir)) (catch Exception _ false))
    (println "skipping: no PostgreSQL on this machine")
    (let [tmp  (str (fs/create-temp-dir {:prefix "nido-shared-pg"}))
          dir  (str (fs/path tmp "pg-data"))
          bin  (pg/find-pg-bin-dir)
          port (proc/find-available-port 6900 200)]
      (pg/initdb! bin dir "user" nil)
      (with-redefs [state/shared-pg-data-dir   (fn [_] dir)
                    state/shared-log-file      (fn [_] (str (fs/path tmp "pg.log")))
                    state/read-shared-meta     (fn [_] {})
                    state/write-shared-meta!   (fn [& _] nil)
                    shared/resolve-shared-port (constantly port)]
        (try
          ;; A real start, so admitted as `ensure-up!` admits one, before it starts the postmaster.
          ;; The admission can wait on the memory gate after `port` was probed, and another
          ;; process may take that port meanwhile — `pick-shared-port` then moves on, so the
          ;; cluster is asked on the port it actually started on.
          (let [started (pg/with-start-admission dir #(#'shared/start-existing! "tshared" 1000))]
            (is (pos-int? started))
            (is (<= 1000 (parse-long
                          (str/trim (:out (babashka.process/shell
                                           {:out :string :err :string}
                                           (pg/pg-cmd bin "psql") "-h" "127.0.0.1" "-p" (str started)
                                           "-U" "user" "-d" "postgres" "-At"
                                           "-c" "show max_connections")))))))
          (finally
            (pg/pg-ctl-stop! dir)
            (fs/delete-tree tmp)))))))

(deftest down-stops-a-cluster-that-is-shutting-down
  (let [tmp (str (fs/create-temp-dir))
        _ (spit (str (fs/path tmp "PG_VERSION")) "17")
        stop-called (atom false)]
    (with-redefs [state/shared-pg-data-dir (fn [_] tmp)
                  pg/detect-running-postmaster (fn [_] {:status :stopping :pid 123 :port 6145})
                  pg/pg-ctl-stop! (fn [_] (reset! stop-called true))]
      (shared/down! "proj")
      (is (true? @stop-called)))
    (fs/delete-tree tmp)))

;; pick-shared-port — the shared cluster must keep its STABLE deterministic port
;; across restart/reset so it never strands sessions pinned to it. After down!
;; stops our own postmaster (pg-ctl -w waits for full shutdown), the port can
;; linger in TIME_WAIT from the closed client connections; a bind-probe
;; (find-available-port) reads that as busy and skips ahead — the bug that
;; bumped the cluster 6145→6146 and stranded ~10 live sessions. Nothing is
;; LISTENING there and PostgreSQL (SO_REUSEADDR) can rebind it, so we keep the
;; port and only scan when a real listener actually occupies it.

(deftest pick-shared-port-keeps-the-stable-port-when-nothing-is-listening
  (try
    (with-redefs [shared/resolve-shared-port (constantly 6145)
                  proc/tcp-open? (fn [_] false)]              ; free or merely TIME_WAIT
      (is (= 6145 (#'shared/pick-shared-port "brian"))
          "a TIME_WAIT-but-not-listening preferred port stays stable (PG rebinds it)")
      (is (= 6145 (#'shared/pick-shared-port "brian"))
          "the cluster's own hold on its port never pushes it off it"))
    (finally (proc/release-ports! "shared-pg:brian"))))

(deftest pick-shared-port-scans-only-when-a-real-listener-occupies-it
  ;; with nothing held for the cluster: a port it holds is taken again before its preference
  (proc/release-ports! "shared-pg:brian")
  (try
    (with-redefs [shared/resolve-shared-port (constantly 6145)
                  proc/tcp-open? (fn [p] (= p 6145))]          ; a real server is listening on 6145
      (is (= 6146 (#'shared/pick-shared-port "brian"))
          "only an actively-listening preferred port forces a scan to an alternative"))
    (finally (proc/release-ports! "shared-pg:brian"))))

(deftest pick-shared-port-skips-a-port-a-runtime-holds-unbound
  ;; An on-demand app's inner port is held in the ledger while its JVM is cold, so nothing
  ;; listens there; the shared cluster must not take it.
  (try
    (with-redefs [proc/tcp-open? (fn [_] false)]
      (binding [proc/*port-owner* "rt-cold"]
        (is (= 6245 (proc/find-available-port 6245 1 {:probe :listen}))))
      (with-redefs [shared/resolve-shared-port (constantly 6245)]
        (is (= 6246 (#'shared/pick-shared-port "held-proj"))
            "a port another owner holds is skipped even when nothing listens there")))
    (finally (proc/release-ports! "rt-cold")
             (proc/release-ports! "shared-pg:held-proj"))))

(deftest migration-file-parsing
  (is (= 258 (shared/migration-file->version "V258__create_licence_expiry_notification.sql")))
  (is (= 64  (shared/migration-file->version "V64__change-language-type.sql")))
  (is (nil?  (shared/migration-file->version "R__repeatable.sql")))
  ;; brian's timestamp-versioned migrations exceed int4 (~2.1e9); the version
  ;; must round-trip as a long, both here and in the shared-history ::bigint
  ;; cast that consumes it.
  (is (= 20260708212543 (shared/migration-file->version "V20260708212543__add_thing.sql")))
  (is (= "create email delivery event"
         (shared/migration-file->description "V232__create_email_delivery_event.sql")))
  (is (= "change-language-type"
         (shared/migration-file->description "V64__change-language-type.sql"))))

(deftest pending-migrations-are-sorted-and-filtered
  (is (= ["V234__a.sql" "V258__c.sql"]
         (shared/pending-migrations #{1 233} ["V258__c.sql" "V233__b.sql" "V234__a.sql" "not-a-migration.sql"])))
  (is (= [] (shared/pending-migrations #{1 258 300} ["V258__c.sql"])))
  ;; a fully-advanced cluster whose versions include 14-digit timestamps:
  ;; everything main holds is recorded, so nothing is pending.
  (is (= [] (shared/pending-migrations #{1 278 20260708212543}
                                       ["V1__baseline.sql" "V278__x.sql"
                                        "V20260708212543__y.sql"]))))

(deftest pending-migrations-include-a-main-migration-below-a-branch-applied-one
  ;; A branch session's Flyway applied V…164003 to the shared history; main then
  ;; delivered V…080000, numbered below it. A high-water mark skips it forever,
  ;; and the next main migration that depends on it fails to apply.
  (is (= ["V20260915080000__auth_embed_handoff_token.sql"
          "V20260916142931__auth_embed_handoff_token_sweep_window.sql"]
         (shared/pending-migrations #{1 20260911100934 20260915164003}
                                    ["V1__baseline.sql"
                                     "V20260911100934__message_attachment_file_id_index.sql"
                                     "V20260916142931__auth_embed_handoff_token_sweep_window.sql"
                                     "V20260915080000__auth_embed_handoff_token.sql"]))))

(deftest pending-migrations-never-reach-below-the-baseline
  ;; A cluster seeded from a baseline records one row for everything it folds in;
  ;; the migrations beneath it are applied, just not listed.
  (is (= ["V251__after.sql"]
         (shared/pending-migrations #{250} ["V2__early.sql" "V249__late.sql"
                                            "V250__baseline.sql" "V251__after.sql"])))
  (is (= ["V1__baseline.sql" "V2__next.sql"]
         (shared/pending-migrations #{} ["V2__next.sql" "V1__baseline.sql"]))
      "an empty history applies everything"))

(deftest app-role-sql-grants-dml-and-withholds-ddl
  (let [sql (shared/app-role-sql {:schema "brian" :app-user "brian_app"})]
    (is (re-find #"(?i)create role brian_app" sql))
    (is (re-find #"(?i)grant usage on schema brian to brian_app" sql))
    (is (re-find #"(?i)grant select, insert, update, delete on all tables in schema brian to brian_app" sql))
    (is (re-find #"(?i)alter default privileges .* in schema brian grant select, insert, update, delete on tables to brian_app" sql))
    ;; MUST NOT grant CREATE on the schema — that is the whole guard
    (is (not (re-find #"(?i)grant .*create.* on schema brian to brian_app" sql)))
    ;; DEFAULT PRIVILEGES defaults to owner "user" ...
    (is (re-find #"(?i)alter default privileges for role user in schema brian" sql)))
  ;; ... and honors a non-default owner-user (so future owner-created tables
  ;; actually inherit the app role's grants).
  (let [sql (shared/app-role-sql {:schema "brian" :app-user "brian_app" :owner-user "brian_owner"})]
    (is (re-find #"(?i)alter default privileges for role brian_owner in schema brian" sql))))

(deftest ensure-app-role-noops-without-app-user
  (let [calls (atom 0)]
    (with-redefs [shared/run-owner-sql! (fn [_ _] (swap! calls inc))]
      (shared/ensure-app-role! {:port 5555 :db-name "brian" :owner-user "user"
                                :schema "brian" :app-user nil})
      (is (zero? @calls) "no app-user configured → feature off → no SQL run"))))

(deftest history-insert-sql-is-well-formed
  (let [sql (shared/history-insert-sql {:schema "brian" :rank 232 :version 258
                                        :description "create licence expiry notification"
                                        :script "V258__create_licence_expiry_notification.sql"
                                        :checksum -616010157 :owner-user "user"})]
    (is (re-find #"insert into brian\.flyway_schema_history" (str/lower-case sql)))
    (is (re-find #"232, '258', 'create licence expiry notification', 'SQL'" sql))
    (is (re-find #"'V258__create_licence_expiry_notification.sql', -616010157, 'user', now\(\), 0, true" sql))))

(deftest advance-is-a-noop-when-shared-is-current
  (with-redefs [shared/shared-applied-history (fn [_] {:versions #{1 263} :rank 261})
                shared/list-main-migration-files (fn [_] ["V263__x.sql"])
                nido.platform.launch/sh! (fn [& _] (throw (ex-info "must not shell out when nothing is pending" {})))]
    (is (= 0 (shared/advance-shared-to-main!
              {:port 5555 :db-name "brian" :owner-user "user" :schema "brian"
               :source-repo "/Users/x/Code/brian"})))))

;; Drive the pending-apply path end to end with psql mocked. This also exercises
;; the real (now-public) pg/flyway-checksum on a materialized file — a private
;; call here would throw at runtime, which the no-op test above cannot catch.
(deftest advance-applies-pending-migration-with-checksum-and-history
  (let [shell-calls (atom [])]
    (with-redefs [shared/shared-applied-history (fn [_] {:versions #{1 233} :rank 231})
                  shared/list-main-migration-files (fn [_] ["V234__add_foo.sql"])
                  shared/materialize-one!
                  (fn [_src dest filename]
                    (spit (str (fs/path dest filename))
                          "CREATE TABLE brian.foo (id int);\n")
                    filename)
                  pg/find-pg-bin-dir (constantly "/usr/bin")
                  nido.platform.launch/sh! (fn [_opts & args]
                                           (swap! shell-calls conj (vec args))
                                           {:exit 0 :out "" :err ""})]
      (let [n   (shared/advance-shared-to-main!
                 {:port 5555 :db-name "brian" :owner-user "user" :schema "brian"
                  :source-repo "/x/Code/brian"})
            sql (last (last @shell-calls))]
        (is (= 1 n) "one pending migration applied")
        (is (str/includes? sql "CREATE TABLE brian.foo") "migration body included")
        (is (str/includes? sql "INSERT INTO brian.flyway_schema_history") "history recorded")
        ;; rank = 231+1; real checksum computed via public pg/flyway-checksum
        (is (re-find #"232, '234', 'add foo', 'SQL', 'V234__add_foo.sql', -?\d+, 'user', now\(\), 0, true" sql))))))

;; A branch session's Flyway ran this body as V100; main merged it as V234.
;; Re-running it would fail on the objects V100 created (brian's
;; V20260924105843__library_folders, applied as V20260924081646).
(defn- advance-with-history [history-out body]
  (let [shell-calls (atom [])]
    (with-redefs [shared/shared-applied-history (fn [_] {:versions #{1 100} :rank 231})
                  shared/list-main-migration-files (fn [_] ["V234__add_foo.sql"])
                  shared/materialize-one!
                  (fn [_src dest filename]
                    (spit (str (fs/path dest filename)) body)
                    filename)
                  pg/find-pg-bin-dir (constantly "/usr/bin")
                  nido.platform.launch/sh!
                  (fn [_opts & args]
                    (swap! shell-calls conj (vec args))
                    {:exit 0 :err ""
                     :out (if (some #(and (string? %) (str/starts-with? % "select version, checksum"))
                                    args)
                            history-out "")})]
      {:n     (shared/advance-shared-to-main!
               {:port 5555 :db-name "brian" :owner-user "user" :schema "brian"
                :source-repo "/x/Code/brian"})
       :sql   (last (last @shell-calls))})))

(deftest advance-rekeys-a-migration-main-re-versioned-instead-of-re-running-it
  (let [body     "CREATE TABLE brian.foo (id int);\n"
        checksum (let [f (fs/create-temp-file)]
                   (spit (str f) body)
                   (try (pg/flyway-checksum (str f)) (finally (fs/delete f))))
        {:keys [n sql]} (advance-with-history
                         (str "1\u001f5\u001f<< Flyway Baseline >>\n"
                              "100\u001f" checksum "\u001fadd foo\n")
                         body)]
    (is (= 1 n))
    (is (not (str/includes? sql "CREATE TABLE")) "the body is not run a second time")
    (is (= (str "UPDATE brian.flyway_schema_history SET version = '234', "
                "script = 'V234__add_foo.sql', checksum = " checksum
                " WHERE version = '100';")
           sql))))

;; brian's migrations open by naming their own file, so the body main carries
;; differs from the one the branch ran in exactly that line (brian's
;; V20261001101000__derivatives_name_their_variant, applied as V20260929103000).
(deftest advance-rekeys-a-re-versioned-migration-that-names-its-own-file
  (let [body-as  #(str "-- " % "\nCREATE TABLE brian.foo (id int);\n")
        checksum (let [f (fs/create-temp-file)]
                   (spit (str f) (body-as "V100__add_foo.sql"))
                   (try (pg/flyway-checksum (str f)) (finally (fs/delete f))))
        main-checksum (let [f (fs/create-temp-file)]
                        (spit (str f) (body-as "V234__add_foo.sql"))
                        (try (pg/flyway-checksum (str f)) (finally (fs/delete f))))
        {:keys [n sql]} (advance-with-history
                         (str "100\u001f" checksum "\u001fadd foo\n")
                         (body-as "V234__add_foo.sql"))]
    (is (= 1 n))
    (is (not (str/includes? sql "CREATE TABLE")) "the body is not run a second time")
    (is (str/starts-with? sql "UPDATE brian.flyway_schema_history SET version = '234'"))
    (is (str/includes? sql (str "checksum = " main-checksum " "))
        "the row records main's checksum, or Flyway validate refuses the next boot")))

(deftest advance-still-applies-a-re-versioned-migration-whose-body-changed
  (let [{:keys [sql]} (advance-with-history "100\u001f12345\u001fadd foo\n"
                                            "CREATE TABLE brian.foo (id int);\n")]
    (is (str/includes? sql "CREATE TABLE brian.foo")
        "no checksum match → applied as new, and fails loud if it collides")
    (is (str/includes? sql "INSERT INTO brian.flyway_schema_history"))))

(deftest ensure-ready-orders-up-then-advance-then-role
  (let [order (atom [])]
    (with-redefs [shared/ensure-up! (fn [_ _] (swap! order conj :up) {:port 6000})
                  shared/advance-shared-to-main! (fn [_] (swap! order conj :advance) 2)
                  shared/ensure-app-role! (fn [_] (swap! order conj :role))
                  shared/with-lock (fn [_ f] (f))]
      (let [res (shared/ensure-ready! "brian"
                  {:db-name "brian" :owner-user "user" :schema "brian"
                   :app-user "brian_app" :source-repo "/x/Code/brian"})]
        (is (= {:port 6000} res))
        (is (= [:up :advance :role] @order))))))

(deftest ensure-ready-without-opts-is-plain-ensure-up
  (let [order (atom [])]
    (with-redefs [shared/ensure-up! (fn [_ _] (swap! order conj :up) {:port 6000})
                  shared/advance-shared-to-main! (fn [_] (swap! order conj :advance))
                  shared/ensure-app-role! (fn [_] (swap! order conj :role))
                  shared/with-lock (fn [_ f] (f))]
      (is (= {:port 6000} (shared/ensure-ready! "brian" nil)))
      (is (= [:up] @order) "no opts → no advance, no role"))))

(deftest ensure-ready-serializes-advance-and-role-under-a-fresh-lock
  ;; Once ensure-up! has released its own lock, ensure-ready! must take a
  ;; SECOND, independent lock around the advance+role block — proving two
  ;; concurrent shared session:ups can't race past ensure-up! and both
  ;; compute the same pending set unlocked.
  (let [lock-calls (atom [])]
    (with-redefs [shared/ensure-up! (fn [_ _] {:port 6000})
                  shared/advance-shared-to-main! (fn [_] 1)
                  shared/ensure-app-role! (fn [_] nil)
                  shared/with-lock (fn [path f] (swap! lock-calls conj path) (f))]
      (let [res (shared/ensure-ready! "brian"
                  {:db-name "brian" :owner-user "user" :schema "brian"
                   :app-user "brian_app" :source-repo "/x/Code/brian"})]
        (is (= {:port 6000} res))
        (is (= 1 (count @lock-calls))
            "ensure-ready! itself takes exactly one lock around advance+role")))))

(deftest a-main-that-cannot-be-read-is-not-one-without-the-file
  (let [answer (fn [res rel] (with-redefs [nido.platform.launch/sh! (constantly res)]
                               (shared/main-holds-file? "/repos/brian" rel)))]
    (is (true? (answer {:exit 0 :out "db/a.sql\n" :err ""} "db/a.sql")))
    (is (false? (answer {:exit 0 :out "" :err "Warning: No matching entries"} "db/a.sql")))
    (is (false? (answer {:exit 1 :out "" :err "asked"} "/elsewhere/a.sql")) "outside the repository: jj is not asked")
    (is (thrown? clojure.lang.ExceptionInfo (answer {:exit 1 :out "" :err "no main@origin"} "db/a.sql")))))

(deftest every-jj-read-of-the-migrations-names-its-repo
  ;; [jj-reads-name-the-repo]: which repository and revision a migration reading reads never
  ;; depends on the calling process's working directory — every jj command names it by -R.
  (let [repo  "/repos/brian"
        calls (atom [])
        jj    (fn [opts & argv]
                (let [argv (mapv str (flatten argv))]
                  (swap! calls conj argv)
                  (when-let [f (:out-file opts)] (spit f (str (last argv))))
                  {:exit 0 :err ""
                   :out (cond (some #{"log"} argv)  "abc123\n"
                              (some #{"list"} argv) "resources/db/migrations/V1__a.sql\n"
                              (some #{"diff"} argv) "resources/db/migrations/V1__a.sql\n"
                              :else                 "select 1;")}))]
    (with-redefs [nido.platform.launch/sh! jj]
      (shared/list-main-migration-files repo)
      (shared/main-holds-file? repo "V1__a.sql")
      (shared/materialize-one! repo (str (fs/create-temp-dir)) "V1__a.sql")
      (shared/main-commit repo)
      (shared/offending-migrations repo "@"))
    (is (some #(some #{"show"} %) @calls) "the reading compared file contents too")
    (doseq [argv @calls]
      (is (= "jj" (first argv)))
      (is (= repo (second (drop-while #(not= "-R" %) argv)))
          (str "names its repo: " (str/join " " argv))))))

(deftest a-relative-repo-is-named-once-by-its-absolute-path
  ;; [jj-reads-name-the-repo]: a relative repo is resolved once, so jj never resolves it again
  ;; against the directory it starts in (projects/brian → projects/brian/projects/brian).
  (let [repo  "projects/brian"
        abs   (str (fs/normalize (fs/absolutize repo)))
        calls (atom [])
        jj    (fn [opts & argv]
                (let [argv (mapv str (flatten argv))]
                  (swap! calls conj [opts argv])
                  (when-let [f (:out-file opts)] (spit f (str (last argv))))
                  {:exit 0 :err ""
                   :out (cond (some #{"log"} argv)  "abc123\n"
                              (some #{"list"} argv) "resources/db/migrations/V1__a.sql\n"
                              (some #{"diff"} argv) "resources/db/migrations/V1__a.sql\n"
                              :else                 "select 1;")}))]
    (with-redefs [nido.platform.launch/sh! jj]
      (shared/list-main-migration-files repo)
      (shared/main-holds-file? repo "V1__a.sql")
      (shared/materialize-one! repo (str (fs/create-temp-dir)) "V1__a.sql")
      (shared/main-commit repo)
      (shared/offending-migrations repo "@"))
    (is (seq @calls))
    (doseq [[opts argv] @calls]
      (is (= abs (second (drop-while #(not= "-R" %) argv)))
          (str "names its repo absolutely: " (str/join " " argv)))
      (is (or (nil? (:dir opts)) (= abs (:dir opts)))
          (str "starts in no relative repo: " (pr-str opts))))))

(deftest the-paths-offending-migrations-compares-are-read-in-the-repo-root
  ;; [offence-is-add-or-change]: jj prints the paths `file list` and `diff --name-only` answer
  ;; relative to the directory it runs in, even under -R — so the reads whose paths are compared
  ;; and prefixed with root: run in the repository root, whatever directory the caller is in.
  (let [repo  "/repos/brian"
        calls (atom [])
        jj    (fn [opts & argv]
                (let [argv (mapv str (flatten argv))]
                  (swap! calls conj [opts argv])
                  (when-let [f (:out-file opts)] (spit f (str (last argv))))
                  {:exit 0 :err ""
                   :out (cond (some #{"log"} argv)  "abc123\n"
                              (some #{"list"} argv) "resources/db/migrations/V1__a.sql\n"
                              (some #{"diff"} argv) "resources/db/migrations/V1__a.sql\n"
                              :else                 "select 1;")}))]
    (with-redefs [nido.platform.launch/sh! jj]
      (shared/offending-migrations repo "@"))
    (let [path-reads (filter (fn [[_ argv]] (or (some #{"list"} argv) (some #{"diff"} argv)))
                             @calls)]
      (is (= 3 (count path-reads)))
      (doseq [[opts argv] path-reads]
        (is (= repo (:dir opts)) (str "runs in the repo root: " (str/join " " argv)))))))
