(ns nido.session.services.process-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as bp]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.session.service :as service]
   [nido.session.service-job :as service-job]
   [nido.session.services.process]
   [nido.session.state :as state]))

;; A service's program runs under the launcher's wrapper, which writes the exit it kept into the
;; home as the program ends: a test deletes its home only once every wrapper there is done.

(defn- delete-home! [home]
  (let [dirs (fs/glob (fs/path home "launch" "jobs") "*/attempt-*")
        done? (fn [d] (or (fs/exists? (fs/path d "exit"))
                          (not (some-> (fs/path d "pid") str slurp str/trim parse-long proc/process-alive?))))]
    (loop [n 0]
      (when (and (< n 250) (not (every? #(try (done? %) (catch Exception _ true)) dirs)))
        (Thread/sleep 20) (recur (inc n)))))
  (fs/delete-tree home))

;; wait-for-port-file! used to collapse two very different endings into a bare
;; nil: "the process is gone" and "the process is still working, we ran out of
;; patience". Every :process service failure then surfaced as "Timed out waiting
;; for .nrepl-port", which sent us hunting a slow REPL when the JVM had actually
;; died on a classpath error seconds in. The outcome has to survive the return.

(deftest wait-for-port-file-reports-process-death-distinctly
  (with-redefs [proc/process-alive? (constantly false)
                core/log-step (constantly nil)]
    (is (= {:outcome :process-died}
           (#'nido.session.services.process/wait-for-port-file!
            "/nonexistent/.nrepl-port" 999999 1000)))))

(deftest wait-for-port-file-reports-timeout-distinctly
  (with-redefs [proc/process-alive? (constantly true)
                core/log-step (constantly nil)]
    (is (= {:outcome :timeout}
           (#'nido.session.services.process/wait-for-port-file!
            "/nonexistent/.nrepl-port" 999999 300)))))

(deftest wait-for-port-file-returns-the-port-once-written
  (let [tmp (fs/create-temp-dir)
        port-file (str (fs/path tmp ".nrepl-port"))]
    (try
      (spit port-file "51818")
      (with-redefs [proc/process-alive? (constantly true)
                    core/log-step (constantly nil)]
        (is (= {:port 51818}
               (#'nido.session.services.process/wait-for-port-file!
                port-file 999999 1000))))
      (finally (delete-home! tmp)))))

;; A Run spawned while the laptop sleeps gets CPU only in ~2s DarkWake windows;
;; a deadline on the wall clock expired across the sleep and threw at the next
;; wake. Here the wall clock runs past the budget while the awake clock stands
;; still, which is what sleep looks like — the wait must still see the port.

(deftest wait-for-port-file-does-not-spend-its-budget-while-the-host-sleeps
  (let [tmp (fs/create-temp-dir)
        port-file (str (fs/path tmp ".nrepl-port"))]
    (try
      (future (Thread/sleep 400) (spit port-file "51818"))
      (with-redefs [proc/process-alive? (constantly true)
                    proc/awake-ms (constantly 0)
                    core/log-step (constantly nil)]
        (is (= {:port 51818}
               (#'nido.session.services.process/wait-for-port-file!
                port-file 999999 100))))
      (finally (delete-home! tmp)))))

;; End-to-end on the shape that actually bit us: the command exits before ever
;; writing its port file. The thrown message must say the process died — not
;; blame a timeout that never happened.

(deftest start-service-blames-the-dead-process-not-the-clock
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx {:session {:project-name "proj"
                             :project-dir (str tmp)
                             :instance-id "inst-dead"}}
              svc {:type :process
                   :name :repl
                   :command "exit 3"
                   :port-file ".nrepl-port"
                   :port-timeout-ms 15000}
              e (is (thrown? clojure.lang.ExceptionInfo
                             (service/start-service! svc ctx {})))
              msg (ex-message e)]
          (is (str/includes? msg "exited")
              "names process death as the cause")
          (is (not (str/includes? msg "Timed out"))
              "does not blame the timeout when the process died")))
      (finally (delete-home! tmp)))))

;; A boot the `bb` running it never finished — killed, not merely failed — used
;; to leave its JVM detached with no record: the pid was written only in
;; session.edn, at the end. The pid file is written at spawn, before anything
;; slow, and removed when the service is stopped.

(deftest start-service-records-the-pid-before-waiting-and-stop-removes-it
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx {:session {:project-name "proj"
                             :project-dir (str tmp)
                             :instance-id "inst-live"}}
              svc {:type :process :name :repl :command "sleep 30"}
              {:keys [state]} (service/start-service! svc ctx {})
              pid-file (state/pid-file "inst-live" :repl)]
          (try
            (is (= pid-file (:pid-file state)) "the saved state names the pid file")
            (is (= (str (:pid state)) (slurp pid-file)) "the file holds the spawned pid")
            (service/stop-service! svc state)
            (is (not (fs/exists? pid-file)) "stopping the service removes it")
            (is (not (proc/process-alive? (:pid state))) "and the process is gone")
            (finally (proc/stop-process! (:pid state))))))
      (finally (delete-home! tmp)))))

;; A runtime run out of its own checkout is outside every git repository; its processes are told
;; where git is, or a project that shells to git at boot dies before writing its port file.

(deftest start-service-hands-the-process-the-sessions-git-dir
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [seen (str (fs/path tmp "seen"))
              svc  {:type :process :name :repl
                    :command (str "printf %s \"$GIT_DIR\" > " seen ".tmp && mv " seen ".tmp " seen)}
              run  (fn [session]
                     (fs/delete-if-exists seen)
                     (let [{:keys [state]} (service/start-service! svc {:session (merge {:project-name "proj"
                                                                                         :project-dir (str tmp)
                                                                                         :instance-id "inst-git"}
                                                                                        session)} {})
                           out (loop [n 0]
                                 (cond (fs/exists? seen) (slurp seen)
                                       (< n 100) (do (Thread/sleep 20) (recur (inc n)))))]
                       ;; Its wrapper is done writing — the exit it keeps — before the home goes.
                       (loop [n 0]
                         (when (and (not (:exit (service-job/exit (:job state)))) (< n 250))
                           (Thread/sleep 20) (recur (inc n))))
                       out))]
          (is (= "/src/.git" (run {:git-dir "/src/.git"})))
          (is (= "" (run {})) "and nothing, when the session names none")))
      (finally (delete-home! tmp)))))

(deftest start-service-removes-the-pid-file-of-a-process-that-died-at-boot
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx {:session {:project-name "proj"
                             :project-dir (str tmp)
                             :instance-id "inst-dead"}}
              svc {:type :process :name :repl :command "exit 3"
                   :port-file ".nrepl-port" :port-timeout-ms 15000}]
          (is (thrown? clojure.lang.ExceptionInfo (service/start-service! svc ctx {})))
          (is (not (fs/exists? (state/pid-file "inst-dead" :repl)))
              "a failed boot leaves no pid file to be mistaken for a live process")))
      (finally (delete-home! tmp)))))

;; The pid file is the only record of a process a start spawned and never saw
;; through to session.edn — its bb was killed, or its rollback could not stop it.
;; The next start of the same instance used to overwrite that record unread,
;; leaving the earlier JVM running and named by nothing: six brian REPLs ran that
;; way on 2026-10-22, burning cores the next start then timed out for lack of.

(defn- spawn-sleep!
  "A `sleep` this instance never started."
  []
  (.pid ^Process (:proc (bp/process ["sleep" "30"]))))

(deftest start-service-stops-the-process-an-earlier-start-left-on-record
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst"}}
              svc {:type :process :name :repl :command "sleep 30"}
              first-start  (:state (service/start-service! svc ctx {}))
              second-start (:state (service/start-service! svc ctx {}))]
          (try
            (is (not (proc/process-alive? (:pid first-start)))
                "the earlier start's process is stopped before the new one spawns")
            (is (proc/process-alive? (:pid second-start)))
            (is (= (str (:pid second-start)) (slurp (state/pid-file "inst" :repl)))
                "and the record names the one process left")
            (finally (proc/stop-process! (:pid first-start))
                     (proc/stop-process! (:pid second-start))))))
      (finally (delete-home! tmp)))))

(deftest start-service-leaves-a-recycled-pid-running
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx      {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst"}}
              svc      {:type :process :name :repl :command "sleep 30"}
              pid-file (state/pid-file "inst" :repl)
              stranger (spawn-sleep!)]
          ;; A record older than the process it names: the pid was reused after
          ;; the recorded process died.
          (fs/create-dirs (fs/parent pid-file))
          (spit pid-file (str stranger))
          (fs/set-last-modified-time pid-file (java.time.Instant/parse "2026-01-01T00:00:00Z"))
          (let [{:keys [state]} (service/start-service! svc ctx {})]
            (try
              (is (proc/process-alive? stranger) "a process this instance never started is left alone")
              (is (= (str (:pid state)) (slurp pid-file)))
              (finally (proc/stop-process! stranger)
                       (proc/stop-process! (:pid state)))))))
      (finally (delete-home! tmp)))))

(deftest stop-service-with-only-a-pid-file-stops-the-process-it-names
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx      {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst"}}
              svc      {:type :process :name :repl :command "sleep 30"}
              {:keys [state]} (service/start-service! svc ctx {})
              pid-file (state/pid-file "inst" :repl)]
          (try
            (service/stop-service! svc {:pid-file pid-file})
            (is (not (proc/process-alive? (:pid state))))
            (is (not (fs/exists? pid-file)))
            (finally (proc/stop-process! (:pid state))))))
      (finally (delete-home! tmp)))))

(deftest stop-service-keeps-the-record-of-a-process-that-survives
  (let [tmp (fs/create-temp-dir)
        pid-file (str (fs/path tmp "repl.pid"))]
    (try
      (spit pid-file "4242")
      (with-redefs [proc/process-alive? (constantly true)
                    proc/stop-process!  (constantly :killed)
                    core/log-step       (constantly nil)
                    nido.session.services.process/recorded-owner (constantly :ours)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (service/stop-service! {:type :process :name :repl}
                                            {:pid 4242 :pid-file pid-file})))
        (is (fs/exists? pid-file) "the only record of a running process is not thrown away"))
      (finally (delete-home! tmp)))))

(deftest stop-service-leaves-a-saved-pid-the-file-names-when-its-owner-is-unknown
  ;; The saved pid is the one the file names: it is stopped through the ownership check alone,
  ;; never signalled first, so a process whose ownership cannot be shown keeps running and its
  ;; record stays.
  (let [tmp (fs/create-temp-dir)
        pid-file (str (fs/path tmp "repl.pid"))
        stopped (atom [])]
    (try
      (spit pid-file "4242")
      (with-redefs [proc/process-alive? (constantly true)
                    proc/stop-process!  (fn [p] (swap! stopped conj p) :killed)
                    core/log-step       (constantly nil)
                    nido.session.services.process/recorded-owner (constantly :unknown)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (service/stop-service! {:type :process :name :repl}
                                            {:pid 4242 :pid-file pid-file})))
        (is (empty? @stopped) "nothing is signalled")
        (is (fs/exists? pid-file) "and the record is kept"))
      (finally (delete-home! tmp)))))

(deftest stop-service-stops-what-the-pid-file-names-beside-a-dead-saved-pid
  ;; session.edn from an earlier start whose process died; a later start killed
  ;; after spawning, which overwrote the pid file. Stopping from session.edn used
  ;; to stop the dead pid and delete the only record of the live one.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx      {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst"}}
              svc      {:type :process :name :repl :command "sleep 30"}
              {:keys [state]} (service/start-service! svc ctx {})
              pid-file (state/pid-file "inst" :repl)]
          (try
            (service/stop-service! svc {:pid 999999 :pid-file pid-file})
            (is (not (proc/process-alive? (:pid state))) "the process the file names is stopped")
            (is (not (fs/exists? pid-file)))
            (finally (proc/stop-process! (:pid state))))))
      (finally (delete-home! tmp)))))

(deftest start-service-names-the-process-when-the-shell-output-is-not-a-pid
  ;; `bash -l` runs the login profile, which may print. Reading the pid from
  ;; stdout made such noise a start that detached a process and recorded none.
  (let [tmp (fs/create-temp-dir)
        real-shell bp/shell]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step  (constantly nil)
                    bp/shell       (fn [& args]
                                     (update (apply real-shell args) :out #(str "Welcome!\n" %)))]
        (let [ctx {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst"}}
              svc {:type :process :name :repl :command "sleep 30"}
              {:keys [state]} (service/start-service! svc ctx {})]
          (try
            (is (proc/process-alive? (:pid state)))
            (is (= (str (:pid state)) (str/trim (slurp (state/pid-file "inst" :repl)))))
            (finally (proc/stop-process! (:pid state))))))
      (finally (delete-home! tmp)))))

;; tools.deps expands dependencies in parallel, and Maven's model validator races on a shared
;; HashMap often enough to have failed five brian starts with `Error building classpath.`, each
;; restored by starting again. One more spawn is made for that death, and for no other.

(deftest start-service-starts-again-a-process-that-died-building-its-classpath
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [marker (str (fs/path tmp "tried"))
              ctx {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst-cp"}}
              ;; The first run dies the way the race does; the second writes its port file.
              svc {:type :process :name :repl :port-file ".nrepl-port" :port-timeout-ms 15000
                   :command (str "bash -c 'if [ -e " marker " ]; then echo 4242 > .nrepl-port;"
                                 " sleep 30; else touch " marker ";"
                                 " echo \"Error building classpath. boom\"; exit 1; fi'")}
              {:keys [state]} (service/start-service! svc ctx {})]
          (try
            (is (= 4242 (:port state)) "the second spawn's port is the service's")
            (is (proc/process-alive? (:pid state)))
            (finally (proc/stop-process! (:pid state))))))
      (finally (delete-home! tmp)))))

(deftest start-service-does-not-start-again-a-process-that-died-otherwise
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [count-file (str (fs/path tmp "runs"))
              ctx {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst-np"}}
              svc {:type :process :name :repl :port-file ".nrepl-port" :port-timeout-ms 15000
                   :command (str "bash -c 'echo x >> " count-file "; exit 3'")}]
          (is (thrown? clojure.lang.ExceptionInfo (service/start-service! svc ctx {})))
          (is (= 1 (count (str/split-lines (slurp count-file)))) "spawned exactly once")))
      (finally (delete-home! tmp)))))

(deftest an-on-demand-jvm-is-heard-of-when-it-is-spawned-not-when-it-answers
  (let [heard (atom [])
        tmp   (str (fs/create-temp-dir))]
    (with-redefs-fn {#'nido.session.services.process/start-job!       (fn [_] {:pid 777})
                     #'nido.session.services.process/wait-for-socket! (fn [_ _ _]
                                                                        ;; Waiting on it to answer: already heard of.
                                                                        (swap! heard conj [:waiting (count @heard)])
                                                                        {:ready true})
                     #'nido.session.services.process/retire-recorded! (fn [_] nil)
                     #'core/log-step (constantly nil)}
      (fn []
        (is (= 777 (nido.session.services.process/start-jvm!
                    {:command "java" :socket (str tmp "/s") :socket-args [] :project-dir tmp
                     :log-path (str tmp "/log") :pid-file (str tmp "/pid") :port-timeout-ms 1000
                     :service :repl :on-spawn #(swap! heard conj [:spawned %])})))
        (is (= [[:spawned 777] [:waiting 1]] @heard)
            "its pid is published before the wait for its socket begins")))))

(deftest concurrent-starts-each-get-the-front-link
  ;; Every runtime's front runs under the one link in the nido home; starts of different runtimes
  ;; hold no lock in common, and none of them may fail on another's making it.
  (let [home (str (fs/create-temp-dir))]
    (try
      (with-redefs [core/nido-home (constantly home)]
        (dotimes [_ 20]
          (fs/delete-if-exists (fs/path home "bin" "nido-front"))
          (let [rs (mapv deref (mapv (fn [_] (future (try (#'nido.session.services.process/front-executable)
                                                           (catch Exception e e))))
                                     (range 8)))]
            (is (every? string? rs) "no start fails on the link")
            (is (fs/sym-link? (fs/path home "bin" "nido-front"))))))
      (finally (fs/delete-tree home)))))

;; A session's service runs as its own Job, owned by its Session, its process started through the
;; launcher in a :session Enclosure of its own — whatever starts it [service-jobs].

(deftest start-service-runs-the-process-as-its-sessions-service-job
  (let [tmp    (fs/create-temp-dir)
        opened (atom [])
        recs   (atom [])]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/nido-root (constantly (str tmp))
                    core/log-step (constantly nil)]
        (binding [service-job/*port*
                  {:session-key (fn [p i] (str "session:" p "/" i))
                   :open        (fn [o] (swap! opened conj o) {:answer :admitted :job "service-repl-1"})
                   :recorder    (fn [session job]
                                  {:attempt (fn [r] (swap! recs conj [session job r])
                                              {:recorded :committed :position 1
                                               :committed-at (System/currentTimeMillis)})})
                   :fail        (fn [& _] nil)
                   :down        (fn [_] {:answer :committed})}]
          (let [svc {:type :process :name :repl :command "sleep 30"}
                {:keys [state]} (service/start-service! svc {:session {:project-name "proj"
                                                                      :project-dir (str tmp)
                                                                      :instance-id "inst-placed"}} {})]
            (try
              (is (= [{:session "session:proj/inst-placed" :project "proj" :instance-id "inst-placed"
                       :type :service/repl}]
                     (mapv #(dissoc % :spec) @opened))
                  "its Job is opened under the runtime's Session, of the service's JobType")
              (let [[session job r] (first @recs)]
                (is (= ["session:proj/inst-placed" "service-repl-1"] [session job]))
                (is (= {:session "session:proj/inst-placed"} (:bound r)) "bound to its Session, not to its starter")
                (is (str/includes? (:enclosure r) "session") "in a :session Enclosure"))
              (is (= "service-repl-1" (get-in state [:job :job])) "the Job is kept with what it saved")
              (is (proc/process-alive? (:pid state)) "and its program runs")
              (finally (proc/stop-process! (:pid state)))))))
      (finally (delete-home! tmp)))))

(deftest start-service-starts-nothing-without-a-job-port
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (binding [service-job/*port* nil]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No job port"
                                (service/start-service! {:type :process :name :repl :command "sleep 30"}
                                                        {:session {:project-name "proj" :project-dir (str tmp)
                                                                   :instance-id "inst-unowned"}} {})))))
      (finally (delete-home! tmp)))))

(deftest start-service-refuses-a-command-not-given-its-picked-port
  ;; A REPL that announces its port in a file is given the port platform-process picked; a
  ;; command without it would let the server choose one outside the clutch's band.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst-np"}
                   :repl {:port 41234}}
              e (is (thrown? clojure.lang.ExceptionInfo
                             (service/start-service! {:type :process :name :repl
                                                      :command "echo 55555 > .nrepl-port; sleep 30"
                                                      :port-file ".nrepl-port" :port-timeout-ms 15000}
                                                     ctx {})))]
          (is (str/includes? (ex-message e) "{{repl.port}}"))
          (is (not (fs/exists? (fs/path tmp ".nrepl-port"))) "nothing was started")))
      (finally (delete-home! tmp)))))

(deftest start-service-refuses-a-process-announcing-another-port
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)]
        (let [ctx {:session {:project-name "proj" :project-dir (str tmp) :instance-id "inst-op"}
                   :repl {:port 41234}}
              e (is (thrown? clojure.lang.ExceptionInfo
                             (service/start-service! {:type :process :name :repl
                                                      :command "echo 55555 > .nrepl-port; true 41234; sleep 30"
                                                      :port-file ".nrepl-port" :port-timeout-ms 15000}
                                                     ctx {})))]
          (is (str/includes? (ex-message e) "announced port 55555"))))
      (finally (delete-home! tmp)))))

(deftest a-front-is-started-from-its-starters-release-and-works-in-it
  ;; A front shares the admission gate with the release that starts it and outlives any checkout's
  ;; currency: it runs that release's code, not the checkout the release was copied from.
  (let [tmp     (str (fs/canonicalize (fs/create-temp-dir)))
        release (str (fs/path tmp "core" "releases" "r1"))
        started (atom nil)]
    (try
      (fs/create-dirs release)
      (spit (str (fs/path release "bb.edn")) "{}")
      (core/mark-source! release (str (fs/create-dirs (fs/path tmp "checkout"))))
      (with-redefs-fn {#'core/nido-home    (constantly tmp)
                       #'core/nido-root    (constantly tmp)
                       #'core/log-step     (constantly nil)
                       #'core/running-tree release
                       #'nido.session.services.process/start-job!      (fn [job] (reset! started job) {:pid 777 :job "j"})
                       #'nido.session.services.process/wait-for-front! (constantly :up)}
        #(service/start-service! {:type :process :name :repl :command "clojure" :on-demand {}}
                                 {:session {:project-name "proj" :project-dir tmp :instance-id "inst-f"}
                                  :repl    {:port 5123 :front-apps []}}
                                 {}))
      (is (str/includes? (str (:command @started)) (str (proc/quoted (str release "/bb.edn")) " ")))
      (is (str/includes? (str (:command @started)) "nido:session:front"))
      (is (= release (:project-dir @started)) "its working directory is that release")
      (finally (fs/delete-tree tmp)))))
