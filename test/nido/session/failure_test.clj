(ns nido.session.failure-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.runtime]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.failure :as failure]
   [nido.session.state :as state]
   [nido.test.containers :as containers]))

(defn- with-homes
  "Call `f` with failures kept under one temp dir and instance state under another."
  [f]
  (let [failures-dir (str (fs/create-temp-dir))
        state-dir    (str (fs/create-temp-dir))]
    (try
      (with-redefs [failure/failures-dir (constantly failures-dir)
                    state/state-dir      (constantly state-dir)]
        (f failures-dir state-dir))
      (finally (fs/delete-tree failures-dir)
               (fs/delete-tree state-dir)))))

(def ^:private attempt
  {:verb :up :session "feat-x" :project "brian" :instance-id "brian--feat-x"
   :opts {:project "brian" :session-profile :full}
   :worktree-existed? true
   :origin {:kind :run :run-id "2026-09-17-brian-triage-new-abc12345"}})

(deftest a-kept-failure-carries-the-evidence-that-teardown-would-delete
  (with-homes
   (fn [_ state-dir]
    (let [log (str (fs/path state-dir "brian--feat-x" "logs" "repl.log"))]
      (fs/create-dirs (fs/parent log))
      (spit log "starting\nCaused by: java.net.BindException: Address already in use\n")
      (let [t    (ex-info "Timed out waiting for .nrepl-port"
                          {:timeout-ms 30000 :outcome :process-died :pid 42}
                          (java.io.IOException. "port file never appeared"))
            kept (failure/record! attempt t)]
        (fs/delete-tree (str (fs/path state-dir "brian--feat-x")))
        (let [read-back (failure/failure (:id kept))]
          (is (= kept read-back)
              "the record reads back whole after the instance state dir is gone — that is the point of keeping it")
          (is (= ["Timed out waiting for .nrepl-port" "port file never appeared"]
                 (mapv :message (:error read-back)))
              "the whole cause chain is kept: a wrapper's message says where, its cause says what")
          (is (= {:timeout-ms 30000 :outcome :process-died :pid 42} (-> read-back :error first :data)))
          (is (str/includes? (get (:logs read-back) log) "Address already in use")
              "the service log's tail is snapshotted at the moment of failure")
          (is (= (:origin attempt) (:origin read-back))
              "the origin is kept verbatim for the restore to read")))))))

(deftest keeping-a-failure-never-replaces-it
  (with-redefs [failure/failures-dir (constantly "/dev/null/cannot-exist")]
    (is (nil? (binding [*err* (java.io.StringWriter.)]
                (failure/record! attempt (ex-info "boom" {}))))
        "a record that cannot be written answers nil instead of throwing, so the caller rethrows its own failure")))

(deftest unprintable-exception-data-is-kept-as-text
  (with-homes
   (fn [_ _]
    (let [kept (failure/record! attempt (ex-info "boom" {:path (fs/path "/tmp/x")
                                                         :proc (Object.)
                                                         :output (apply str (repeat 10000 "x"))}))
          data (-> (failure/failure (:id kept)) :error first :data)]
      (is (= "/tmp/x" (:path data)) "a Path is kept as its string, so the record still reads as EDN")
      (is (string? (:proc data)))
      (is (< (count (:output data)) 5000) "a program's whole output is capped")))))

(deftest failures-list-oldest-first-and-skip-a-torn-record
  (with-homes
   (fn [failures-dir _]
    (let [a (failure/record! attempt (ex-info "one" {}))
          b (do (Thread/sleep 5) (failure/record! attempt (ex-info "two" {})))]
      (spit (str (fs/path failures-dir "20260101T000000-deadbeef.edn")) "{:id \"torn")
      (is (= [(:id a) (:id b)] (mapv :id (failure/failures)))
          "one unreadable record must not blind recovery to every other failure")))))

(deftest cause-ignores-what-names-one-session
  (let [f (fn [session message]
            {:project "brian" :session session :instance-id (str "brian--" session)
             :error [{:class "clojure.lang.ExceptionInfo" :message message}]})]
    (testing "the same failure in two sessions is one cause"
      (is (= (failure/cause (f "feat-a" "Timed out waiting for PostgreSQL on port 6145 in /Users/me/.nido/state/brian--feat-a"))
             (failure/cause (f "feat-b" "Timed out waiting for PostgreSQL on port 6201 in /Users/me/.nido/state/brian--feat-b")))))
    (testing "a migration checksum mismatch is one cause whatever version it names"
      (is (= (failure/cause (f "a" "Flyway checksum mismatch on migration version 264"))
             (failure/cause (f "b" "Flyway checksum mismatch on migration version 265")))))
    (testing "different errors are different causes"
      (is (not= (failure/cause (f "a" "jj workspace add failed"))
                (failure/cause (f "a" "Could not find free port")))))
    (testing "the same error in another project is the same cause: causes are the clutch's"
      (is (= (failure/cause (f "a" "boom"))
             (failure/cause (assoc (f "a" "boom") :project "nido" :instance-id "nido--a")))))))

(deftest a-failures-id-carries-its-time
  (with-homes
   (fn [_ _]
    (let [kept (failure/record! attempt (ex-info "boom" {}))]
      (is (= (.toEpochMilli (java.time.Instant/parse (:at kept))) (failure/id-ms (:id kept)))
          "a reader can order and page failures by id without opening them")
      (is (= [(:id kept)] (failure/ids)))
      (is (nil? (failure/id-ms "not-an-id")))))))

(deftest ids-are-listed-without-reading-records
  (with-homes
   (fn [failures-dir _]
    (spit (str (fs/path failures-dir "20260917T100000000-aaaaaaaa.edn")) "{:id \"torn")
    (is (= ["20260917T100000000-aaaaaaaa"] (failure/ids))
        "an unreadable record is still an id; reading it is the caller's choice"))))

(deftest a-failure-carried-from-another-home-names-its-files-here
  ;; Adopt moved it out of the legacy home: the run directory its start was given is read here.
  (with-homes
   (fn [_ _]
     (let [id (binding [*err* (java.io.StringWriter.)]
                (failure/record! (assoc-in attempt [:opts :run-dir] "/m/runs/r1") (ex-info "boom" {})))]
       (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "mothership" :home "/m-mothership"
                                                                        :machine "/m"}])]
         (is (= "/m-mothership/runs/r1" (get-in (failure/failure (:id id id)) [:opts :run-dir]))))))))

(deftest a-failure-names-its-homes-files-relative-to-its-home
  ;; Kept relative to the home it was kept in, it names them under whichever home it is read in.
  (let [a (str (fs/create-temp-dir)) b (str (fs/create-temp-dir))]
    (try
      (fs/create-dirs (fs/path a "failures"))
      (fs/create-dirs (fs/path b "failures"))
      (let [rec (with-redefs [failure/failures-dir (constantly (str (fs/path a "failures")))]
                  (binding [*err* (java.io.StringWriter.)]
                    (failure/record! (assoc-in attempt [:opts :run-dir] (str a "/runs/r1")) (ex-info "boom" {}))))
            file (str (:id rec) ".edn")]
        (is (str/includes? (slurp (str (fs/path a "failures" file))) ":home-relative \"runs/r1\""))
        (fs/copy (fs/path a "failures" file) (fs/path b "failures" file))
        (with-redefs [failure/failures-dir (constantly (str (fs/path b "failures")))]
          (is (= (str b "/runs/r1") (get-in (failure/failure (:id rec)) [:opts :run-dir])))))
      (finally (fs/delete-tree a) (fs/delete-tree b)))))

(defn- failed-up
  "What the real bring-up of session `session` throws where its :repl service's command exits at once
   printing `lines`: its state directory, named for the session, holds the log its supervisor writes."
  [session lines]
  (let [state-dir (str (state/instance-state-dir (state/session-key "brian" session)))
        wt        (str (fs/create-temp-dir))
        n         (csession/container-name "b" "brian" session)
        call      (fn [argv _]
                    (case (second argv)
                      "inspect" {:exit 0 :out "true nido:1"}
                      "exec"    {:exit 1 :err (str "in " n)}
                      {:exit 0 :out ""}))]
    (fs/create-dirs (fs/path state-dir "logs"))
    (spit (str (fs/path state-dir "setup-done")) "x")
    (spit (str (fs/path state-dir "logs" "repl.log"))
          (str "nido: repl starting 2026-12-23T00:00:00Z\nan earlier run's own trouble\nnido: repl exited 2 — again in 3s\n"
               "nido: repl starting 2026-12-23T00:00:05Z\n" (str/join "\n" lines) "\nnido: repl exited 1 — again in 3s\n"
               ;; begun as the bring-up waits, so after it began to, however long that takes: the run
               ;; before it ended in this one
               "nido: repl starting " (.truncatedTo (.plusSeconds (java.time.Instant/now) 60) java.time.temporal.ChronoUnit/SECONDS) "\n"))
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
        (csession/up! (containers/owned call "session" (str "brian/" session)) {:clutch "b" :project "brian" :session session :worktree wt :state-dir state-dir
                            :config-dir state-dir :release-image "nido:1" :user "1:1"
                            :volumes {:machine "m" :code "c" :claude "cl" :cache "ca"}}
                      {:services [{:name :repl :scope :session :command "clojure -M:dev" :port 7888
                                   :health {:exec ["false"]} :ready-timeout-ms 1}]})
        nil)
      (catch clojure.lang.ExceptionInfo e e)
      (finally (fs/delete-tree wt)))))

(deftest one-failure-of-two-sessions-services-is-one-cause
  (with-homes
   (fn [_ _]
     (let [long-name "fix-upload-size-limit-for-slide-decks-in-lessons"
           kept (fn [session line]
                  (let [e (failed-up session [line])]
                    (is (some? e))
                    [e (failure/record! {:verb :up :session session :project "brian" :instance-id "brian--ws-20261223-1a2b3c"
                                         :log-ids [(state/session-key "brian" session)]} e)]))
           [ea a] (kept "feat-a" "FATAL: database \"feat_a\" on feat-a.brian:7888 is gone")
           [_  b] (kept long-name (str "FATAL: database \"feat_a\" on " (csession/host-of "brian" long-name) ":7999 is gone"))
           [_  c] (kept "feat-c" "java.lang.OutOfMemoryError: Java heap space")]
       (is (str/starts-with? (ex-message ea) "repl is not healthy after 0s: ") "the service is named")
       (is (not (str/includes? (ex-message ea) "nido-b-brian")) "never its container")
       (is (= "nido-b-brian-feat-a" (:container (ex-data ea))) "which its data keeps")
       (is (str/includes? (ex-message ea) "FATAL: database") "its own log's last ended run is quoted")
       (is (not (str/includes? (ex-message ea) "earlier run")))
       (is (= (failure/cause a) (failure/cause b)))
       (is (not= (failure/cause a) (failure/cause c)) "another failure of the same service is another cause")
       (testing "and the log is kept, though the runtime's id is not the session's"
         (is (some #(str/includes? % "FATAL: database") (vals (:logs a)))))))))

(deftest one-failure-whose-log-ends-elsewhere-is-one-cause
  ;; r11-sessions N1: the cause was keyed by the last eight lines, which every later line shifts
  (with-homes
   (fn [_ _]
     (let [kept (fn [session & lines]
                  (failure/cause (failure/record! {:verb :up :session session :project "brian" :instance-id (str "brian--" session)}
                                                  (failed-up session lines))))
           noise (map #(str "  at frame " %) "abcdefg")
           fatal "FATAL: Foo@3f2a1b9c at 0x3f2a1b9c has no database"]
       (is (= (apply kept "s1" fatal noise)
              (apply kept "s2" fatal (rest noise))
              (kept "s3" "warming up" "FATAL: Foo@1b2c3d at 0x11 has no database" "bye")))
       (is (not= (kept "s1" fatal) (kept "s2" "FATAL: no password")))))))

(deftest an-address-names-no-cause
  (let [c (fn [m] (failure/cause {:project "p" :session "s" :error [{:class "X" :message m}]}))]
    (is (= (c "no lock on Foo@3f2a1b") (c "no lock on Foo@9e1") (c "no lock on Foo@abcdef")))
    (is (= (c "fault at 0x3f2a1b9c") (c "fault at 0xF1")))
    (is (not= (c "no lock on Foo@3f2a1b") (c "no lock on Bar@3f2a1b")))))

(deftest cause-ignores-every-name-a-session-is-known-by
  (let [f (fn [session message]
            {:project "brian" :session session :instance-id "brian--ws-1"
             :error [{:class "X" :message message}]})
        id  declared/session-id
        c   #(csession/container-name "b" "brian" %)
        hex (fn [ch] (apply str (repeat 64 ch)))
        one (fn [m] (is (= (failure/cause (f "explore/x" (m "explore/x" (hex "a"))))
                           (failure/cause (f "a-session-whose-name-is-well-past-thirty" (m "a-session-whose-name-is-well-past-thirty" (hex "b")))))))]
    (one (fn [s _] (str "docker start " (c s) ": exit 1 no such network")))
    (one (fn [s _] (str "role \"" (id s) "\" already exists; database " (id s) "_test too")))
    (one (fn [s _] (str "connection to " (csession/host-of "brian" s) ":7888 refused")))
    (one (fn [s _] (str "state " (state/session-key "brian" s) " is gone")))
    (one (fn [_ h] (str "the image sha256:" h " is not in the runtime")))))

(deftest a-cause-an-earlier-release-keyed-is-still-found
  (let [f {:project "brian" :session "s1" :instance-id "brian--ws-1"
           :error [{:class "X" :message "docker start nido-b-brian-s1: exit 1"}]}
        earlier (first (filter #(str/starts-with? % "cause-") (#'failure/earlier-causes f)))]
    (is (not= earlier (failure/cause f)))
    (is (failure/of-cause? earlier f))
    (is (= (failure/cause f) (failure/current-cause earlier [f])))))
