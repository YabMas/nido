(ns nido.session.front-test
  "The on-demand front, driven in-process: a fake JVM — an echo server on a filesystem socket —
   stands in for the one `process/start-jvm!` would start, so what is checked is the front's own
   rule: what starts the JVM, how often, what reaches it, and what stops it."
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.session.cold-starts :as cold-starts]
   [nido.session.engine :as engine]
   [nido.session.failure :as failure]
   [nido.session.front :as front]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.services.eval :as eval-svc]
   [nido.session.services.postgresql :as pg]
   [nido.session.services.process :as process]
   [nido.session.shared-pg :as shared]
   [nido.session.state :as state]
   [nido.test.ports :as ports])
  (:import
   [java.net ServerSocket Socket UnixDomainSocketAddress StandardProtocolFamily]
   [java.nio ByteBuffer]
   [java.nio.channels ServerSocketChannel]))

(defn- echo-server!
  "An echo server on filesystem socket `path`, standing in for a JVM's nREPL. Returns a fn that
   stops it."
  [path]
  (fs/delete-if-exists path)
  (let [ss (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
    (.bind ss (UnixDomainSocketAddress/of (str path)))
    (future
      (try
        (loop []
          (let [c (.accept ss)]
            (future
              (try
                (let [b (ByteBuffer/allocate 4096)]
                  (loop []
                    (.clear b)
                    (let [n (.read c b)]
                      (when (pos? n)
                        (.flip b)
                        (while (.hasRemaining b) (.write c b))
                        (recur)))))
                (catch Exception _ nil)
                (finally (.close c))))
            (recur)))
        (catch Exception _ nil)))
    (fn [] (.close ss) (fs/delete-if-exists path))))

(defn- fixture
  "A front over a fake runtime, its listener, and a log of what it did."
  [{:keys [idle-ms start-fails? start-ms] :or {idle-ms 60000 start-ms 0}}]
  (let [dir    (str (fs/create-temp-dir))
        sock   (str (fs/path dir "repl.sock"))
        ss     (#'front/listen! {:kind :repl :port 0})
        cfg    {:instance-id "proj--t" :service :repl :project-name "proj" :project-dir dir
                :nrepl-port (.getLocalPort ss) :apps [] :socket sock :port-file ".nrepl-port"
                :idle-ms idle-ms}
        log    (atom [])
        server (atom nil)
        fr     (atom {:cfg cfg :phase :absent :conns 0 :last-traffic (System/currentTimeMillis)})]
    (future (loop [] (let [c (.accept ss)] (future (#'front/serve! fr {:kind :repl :port (:nrepl-port cfg)} c)) (recur))))
    {:cfg cfg :front fr :log log :server server :ss ss :dir dir
     :redefs {#'process/start-jvm!         (fn [c] (swap! log conj :start)
                                             (when-let [f (:on-spawn c)] (f 4242))
                                             (Thread/sleep start-ms)
                                             (when start-fails? (throw (ex-info "boom: classpath" {})))
                                             (reset! server (echo-server! sock))
                                             4242)
              #'process/stop-jvm!          (fn [_] (swap! log conj :stop)
                                             (when-let [f @server] (f) (reset! server nil)))
              #'lifecycle/with-runtime-lock (fn [_ _ f] (f))
              ;; The gate stands in too: a start's lease is logged, never taken on this host.
              #'admission/admit!           (fn [k _] (swap! log conj [:admit k])
                                             {:id "lease" :kind k :holder 1
                                              :nested-in nil :cost-bytes 1})
              #'admission/release!         (fn [_] (swap! log conj :release) nil)
              #'state/read-session         (fn [_] {:name "t" :service-defs [] :service-states {}})
              #'state/write-session!       (fn [& _] nil)
              #'state/update-runtime-entries! (fn [_ f] (swap! log conj [:registry (f {})]))
              #'cold-starts/record!        (fn [e] (swap! log conj [:record e]) e)
              #'failure/record!            (fn [a e] (swap! log conj [:failure (:origin a) (ex-message e)]) {:id "f"})
              #'core/log-step              (constantly nil)
              ;; The fake JVM lives as long as its server does.
              #'nido.platform.process/process-alive? (fn [_] (some? @server))}}))

(defn- call
  "Send `s` on a fresh connection to `port` and read the reply, `timeout-ms` at most; nil when
   none comes."
  [port s timeout-ms]
  (with-open [c (Socket. "127.0.0.1" (int port))]
    (.setSoTimeout c timeout-ms)
    (.write (.getOutputStream c) (.getBytes ^String s))
    (.flush (.getOutputStream c))
    (let [b (byte-array 4096)
          n (try (.read (.getInputStream c) b) (catch java.net.SocketTimeoutException _ -1))]
      (when (pos? n) (String. b 0 n)))))

(defn- cleanup [{:keys [ss server dir]}]
  (.close ^ServerSocket ss)
  (when-let [f @server] (f))
  (fs/delete-tree dir))

(defn- wait-until
  "Poll `pred` every 10ms until it returns truthy or `ms` (default 10s) pass; its last value."
  ([pred] (wait-until pred 10000))
  ([pred ms]
   (let [deadline (+ (System/currentTimeMillis) ms)]
     (loop []
       (or (pred)
           (if (< (System/currentTimeMillis) deadline)
             (do (Thread/sleep 10) (recur))
             (pred)))))))

(defn- await-phase [fr phase]
  (wait-until #(= phase (:phase @fr)) 5000))

(defn- await-idle
  "Wait until the front reads as idle (`front/idle?`): running, no connection open, and no nREPL
   traffic for its `:idle-ms`."
  [fr]
  (wait-until #(#'front/idle? @fr (System/currentTimeMillis))))

(defn- logged-record [log]
  (some #(when (and (vector? %) (= :record (first %))) %) @log))

(deftest a-connection-that-sends-nothing-starts-no-jvm
  (let [{:keys [cfg log redefs] :as fx} (fixture {})]
    (try
      (with-redefs-fn redefs
        (fn []
          (with-open [_ (Socket. "127.0.0.1" (int (:nrepl-port cfg)))])
          (Thread/sleep 300)
          (is (empty? @log) "a probe that opens and closes starts nothing")))
      (finally (cleanup fx)))))

(deftest the-first-byte-starts-the-jvm-once-and-the-call-is-relayed
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:start-ms 400})]
    (try
      (with-redefs-fn redefs
        (fn []
          (let [calls (doall (for [i (range 4)] (future (call (:nrepl-port cfg) (str "ping" i) 5000))))]
            (is (= #{"ping0" "ping1" "ping2" "ping3"} (set (map deref calls)))
                "every client's bytes, held through the start, reach the JVM and its reply comes back"))
          (is (= 1 (count (filter #{:start} @log))) "four clients at once start one JVM")
          (await-phase front :running)
          (let [[_ rec] (some #(when (and (vector? %) (= :record (first %))) %) @log)]
            (is (= :ready (:outcome rec)))
            (is (= :repl (:port rec)))
            (is (string? (:requested-at rec)))
            (is (string? (:ended-at rec)))
            (is (not (contains? rec :duration-ms)) "the record stores the instants, never a duration"))
          (is (some #{[:registry {:repl-pid 4242}]} @log) "the registry names the JVM's pid while it runs")
          (is (= (str (:nrepl-port cfg)) (slurp (str (fs/path (:project-dir cfg) ".nrepl-port"))))
              ".nrepl-port names the front's port")
          (is (= "again" (call (:nrepl-port cfg) "again" 2000)) "a later call is relayed to the same JVM")
          (is (= 1 (count (filter #{:start} @log))))))
      (finally (cleanup fx)))))

(deftest idle-stops-only-with-no-traffic-and-no-open-connection
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:idle-ms 100})]
    (try
      (with-redefs-fn redefs
        (fn []
          (is (= "x" (call (:nrepl-port cfg) "x" 3000)))
          (await-phase front :running)
          ;; The call's own connection is gone before the held one opens.
          (is (wait-until #(zero? (:conns @front))))
          (testing "an open connection holds the JVM however long it is quiet"
            (with-open [c (Socket. "127.0.0.1" (int (:nrepl-port cfg)))]
              (is (wait-until #(= 1 (:conns @front))) "the open connection is counted")
              ;; Quiet past the idle period: only the open connection keeps it from idle.
              (is (wait-until #(>= (- (System/currentTimeMillis) (:last-traffic @front))
                                   (+ 50 (:idle-ms (:cfg @front))))))
              (#'front/stop-idle! front)
              (is (not-any? #{:stop} @log))
              (is (= :running (:phase @front)))
              (.close c)))
          (is (await-idle front) "once the connection closes, the front reads as idle")
          (#'front/stop-idle! front)
          (is (= 1 (count (filter #{:stop} @log))) "idle and unconnected, the JVM is stopped")
          (is (= :absent (:phase @front)))
          (is (some #{[:registry {}]} @log) "and the registry no longer names its pid")
          (testing "the next byte starts it again"
            (is (= "y" (call (:nrepl-port cfg) "y" 3000)))
            (is (= 2 (count (filter #{:start} @log)))))))
      (finally (cleanup fx)))))

(deftest a-failed-start-is-kept-recorded-and-closes-its-client
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:start-fails? true})]
    (try
      (with-redefs-fn redefs
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 3000)) "the held connection is closed, no reply")
          (await-phase front :absent)
          (wait-until #(and (logged-record log)
                            (some (fn [e] (and (vector? e) (= :failure (first e)))) @log)))
          (is (some #(and (vector? %) (= :failure (first %)) (= {:kind :on-demand :port :repl} (second %))) @log)
              "the failure is kept, its origin the on-demand trigger")
          (let [[_ rec] (some #(when (and (vector? %) (= :record (first %))) %) @log)]
            (is (= :failed (:outcome rec)))
            (is (= "boom: classpath" (:cause rec))))
          (is (= :absent (:phase @front)) "and the next byte may try again")))
      (finally (cleanup fx)))))

(deftest a-start-that-outlasts-its-first-client-is-recorded-as-given-up-on
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:start-ms 500})]
    (try
      (with-redefs-fn redefs
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 200)) "the client gives up before the JVM is ready")
          (await-phase front :running)
          (let [[_ rec] (some #(when (and (vector? %) (= :record (first %))) %) @log)]
            (is (= :ready-after-give-up (:outcome rec))))
          (is (= "z" (call (:nrepl-port cfg) "z" 2000)) "its retry is relayed like any call")))
      (finally (cleanup fx)))))

(deftest a-start-whose-first-client-resets-is-recorded-as-given-up-on
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:start-ms 300})]
    (try
      (with-redefs-fn redefs
        (fn []
          ;; A linger of 0 makes the close a reset, not an end of sending.
          (with-open [c (Socket. "127.0.0.1" (int (:nrepl-port cfg)))]
            (.setSoLinger c true 0)
            (.write (.getOutputStream c) (.getBytes "x"))
            (.flush (.getOutputStream c))
            ;; Reset only once the byte has started the JVM.
            (is (await-phase front :starting)))
          (await-phase front :running)
          (let [[_ rec] (some #(when (and (vector? %) (= :record (first %))) %) @log)]
            (is (= :ready-after-give-up (:outcome rec))
                "a reset before the JVM is ready is the first client giving up"))))
      (finally (cleanup fx)))))

(deftest the-cold-start-log-derives-duration-and-survives-by-project
  (let [entry {:project "p" :session "s" :instance-id "p--s" :port :repl
               :requested-at "2026-11-27T10:00:00Z" :ended-at "2026-11-27T10:01:05.500Z"
               :outcome :ready}]
   (with-redefs [core/nido-home (constantly (str (fs/create-temp-dir)))]
    (cold-starts/record! entry)
    (cold-starts/record! (assoc entry :session "other"))
    (is (= [entry] (cold-starts/starts "p" "s")))
    (is (= 2 (count (cold-starts/starts "p" nil))))
    (is (= 65500 (cold-starts/duration-ms entry)))
    (is (thrown? clojure.lang.ExceptionInfo (cold-starts/record! (assoc entry :outcome :failed)))
        "a failed start with no cause is no record")
    (is (not (fs/starts-with? (cold-starts/log-path "p") (state/state-dir)))
        "kept outside every instance's state, so a destroy keeps it"))))

(deftest a-cold-start-append-tried-again-leaves-one-whole-record
  (let [entry {:project "p" :session "s" :instance-id "p--s" :port :repl
               :requested-at "2026-11-27T10:00:00Z" :ended-at "2026-11-27T10:00:01Z"
               :outcome :ready}
        later (assoc entry :requested-at "2026-11-27T11:00:00Z" :ended-at "2026-11-27T11:00:01Z")]
    (with-redefs [core/nido-home (constantly (str (fs/create-temp-dir)))]
      (testing "an append that failed after its line was written"
        (cold-starts/record! entry)
        (cold-starts/record! entry)
        (is (= [entry] (cold-starts/starts "p" nil))))
      (testing "an append that failed part of the way through its line"
        (spit (cold-starts/log-path "p") "{:ended-at \"2026-11-27T11:0" :append true)
        (cold-starts/record! later)
        (is (= [entry later] (cold-starts/starts "p" nil)))))))

(deftest a-start-whose-record-fails-is-recorded-on-a-later-tick
  (let [{:keys [cfg log redefs dir front] :as fx} (fixture {})
        failing? (atom true)
        tried    (atom 0)
        cfg-f    (str (fs/path dir "front.edn"))]
    (spit cfg-f "{}")
    (try
      (with-redefs-fn (assoc redefs
                             #'front/tick-ms 20
                             ;; the real one ends this process, and with it every namespace after this one
                             #'front/exit! (fn [& _])
                             #'state/front-config-file (constantly cfg-f)
                             #'cold-starts/record! (fn [e]
                                                     (swap! tried inc)
                                                     (when @failing? (throw (java.io.IOException. "disk full")))
                                                     (swap! log conj [:record e]) e))
        (fn []
          (let [watcher (future (#'front/watch! front (:instance-id cfg) :repl))]
            (try
              (is (= "x" (call (:nrepl-port cfg) "x" 3000)) "a start whose record fails still serves its client")
              (is (wait-until #(pos? @tried)))
              (is (nil? (logged-record log)) "nothing was written")
              (reset! failing? false)
              (is (wait-until #(logged-record log)) "the next tick writes it")
              (is (= [:ready "proj"] ((juxt :outcome :project) (second (logged-record log)))))
              (let [n @tried]
                (Thread/sleep 200)
                (is (= n @tried) "and once written it is written no more"))
              ;; ended by its config file going, while `exit!` is still stubbed: a cancel may be
              ;; swallowed by the tick it interrupts, leaving it to run on past the stub
              (finally (fs/delete-if-exists cfg-f)
                       (is (not= ::running (deref watcher 5000 ::running))))))))
      (finally (cleanup fx)))))

(deftest a-stopping-front-writes-the-starts-it-has-yet-to-record
  (let [{:keys [cfg log redefs front] :as fx} (fixture {})
        failing? (atom true)]
    (try
      (with-redefs-fn (assoc redefs #'cold-starts/record! (fn [e]
                                                            (when @failing? (throw (java.io.IOException. "disk full")))
                                                            (swap! log conj [:record e]) e))
        (fn []
          (call (:nrepl-port cfg) "x" 3000)
          (is (wait-until #(seq (:unrecorded @front))))
          (reset! failing? false)
          (#'front/wind-up! front)
          (is (= :ready (:outcome (second (logged-record log)))))
          (is (empty? (:unrecorded @front)))))
      (finally (cleanup fx)))))

(deftest a-stopping-front-writes-its-starts-though-its-port-file-cannot-be-removed
  (let [dir     (str (fs/create-temp-dir))
        entry   {:project "p" :session "s" :outcome :ready}
        front   (atom {:cfg {:project-dir dir :port-file ".nrepl-port" :nrepl-port 4321}
                       :unrecorded [entry]})
        written (atom [])]
    (try
      (spit (str (fs/path dir ".nrepl-port")) "4321")
      (with-redefs [fs/delete-if-exists  (fn [& _] (throw (java.io.IOException. "permission denied")))
                    cold-starts/record!  (fn [e] (swap! written conj e) e)
                    core/log-step        (fn [_])]
        (#'front/wind-up! front))
      (is (= [entry] @written))
      (finally (fs/delete-tree dir)))))

(deftest a-failed-append-logs-its-own-entry-in-full-once
  (let [entry    {:project "p" :session "s" :outcome :ready}
        front    (atom {:cfg {} :unrecorded [entry]})
        failing? (atom true)
        lines    (atom [])]
    (with-redefs [cold-starts/record! (fn [e] (when @failing? (throw (java.io.IOException. "disk full"))) e)
                  core/log-step       (fn [l]
                                        (is (= [entry] (:unrecorded @front))
                                            "logged before another call can write and drop it")
                                        (is (Thread/holdsLock @#'front/writing-records))
                                        (swap! lines conj l))]
      (is (= [entry] (#'front/write-records! front)))
      (is (= [entry] (#'front/write-records! front)))
      (is (= 1 (count @lines)) "a retry that fails again says nothing new")
      (is (str/includes? (first @lines) (pr-str entry)))
      (is (str/includes? (first @lines) "disk full"))
      (reset! failing? false)
      (is (= [] (#'front/write-records! front)))
      (is (empty? (:unrecorded @front))))))

(defn- hold-file-lock!
  "Another process holding `lock-path`'s file lock for `ms`; returns once it holds it."
  [lock-path ms]
  (let [p (babashka.process/process
           ["bb" "-e" (str "(let [ch (java.nio.channels.FileChannel/open (java.nio.file.Paths/get "
                           (pr-str (str lock-path)) " (make-array String 0)) "
                           "(into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE "
                           "java.nio.file.StandardOpenOption/WRITE]))] "
                           "(.lock ch) (println :locked) (flush) (Thread/sleep " ms "))")]
           {:out :stream :err :inherit})]
    (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out p))))
    p))

(deftest a-cold-start-append-waits-for-another-process-appending
  (with-redefs [core/nido-home (constantly (str (fs/create-temp-dir)))]
    (let [path   (cold-starts/log-path "p")
          _      (fs/create-dirs (fs/parent path))
          holder (hold-file-lock! (nido.platform.io/lock-path-for path) 1500)
          t0     (System/currentTimeMillis)]
      (cold-starts/record! {:project "p" :session "s" :instance-id "p--s" :port :repl
                            :requested-at "2026-11-27T10:00:00Z" :ended-at "2026-11-27T10:00:01Z"
                            :outcome :ready})
      (is (>= (- (System/currentTimeMillis) t0) 1000)
          "the append is made only once the other front's is whole")
      @holder)))

(deftest a-jvm-noted-from-the-front-does-not-overwrite-a-write-made-meanwhile
  (with-redefs [core/nido-home (constantly (str (fs/create-temp-dir)))]
    (state/write-session! "p--s" {:instance-id "p--s" :members {"/wt" "s"}})
    (let [read-it (promise) go-on (promise)
          real    state/read-session]
      (with-redefs [state/read-session (fn [id] (let [s (real id)] (deliver read-it true) @go-on s))]
        (let [noted (future (#'front/note-jvm! {:instance-id "p--s" :service :repl} 4242))
              _     @read-it
              ;; A join elsewhere records its member while the front holds what it read.
              joiner (promise)
              join  (future (deliver joiner (Thread/currentThread))
                            (state/write-session! "p--s" {:instance-id "p--s"
                                                          :members {"/wt" "s" "/wt2" "t"}}))]
          ;; released only once the join waits on the lock the front holds
          (is (wait-until #(= Thread$State/BLOCKED (.getState ^Thread @joiner)))
              "the join's write is in flight, waiting on the front's lock")
          (deliver go-on true)
          @noted @join)))
    (is (= {"/wt" "s" "/wt2" "t"} (:members (state/read-session "p--s")))
        "the join's member survives the front's update")))

(deftest eval-on-demand-reserves-ports-and-starts-no-app
  (let [started (atom 0)]
    (with-redefs [eval-svc/start-app! (fn [& _] (swap! started inc) true)
                  core/log-step       (constantly nil)]
      (let [{:keys [state context]}
            (nido.session.service/start-service!
             {:type :eval :name :app :repl-service :repl :start-form "(start)"}
             {:session {:project-dir "/tmp/x" :project-name "brian" :instance-id "brian--x"}
              :repl {:port 5200 :socket "/tmp/x.sock" :on-demand true}
              :app {:port 3300 :bind-port 3301}}
             {})]
        (is (zero? @started) "no JVM runs, so no app is started")
        (is (= 3300 (:port context)) "the session's app port is the front's")
        (is (= 3301 (:bind-port context)) "and the app binds another, behind it")
        (is (= "/tmp/x.sock" (:socket state)) "its stop reaches the JVM's socket, never the front")))))

(deftest a-jvm-that-exits-on-its-own-is-started-again-by-the-next-call
  (let [{:keys [cfg log redefs front server] :as fx} (fixture {})]
    (try
      (with-redefs-fn (assoc redefs #'nido.platform.process/process-alive? (fn [_] (some? @server)))
        (fn []
          (is (= "a" (call (:nrepl-port cfg) "a" 3000)))
          (await-phase front :running)
          ;; The JVM dies: its socket goes with it.
          (@server) (reset! server nil)
          (#'front/forget-dead-jvm! front)
          (is (= :absent (:phase @front)))
          (is (= "b" (call (:nrepl-port cfg) "b" 3000)) "the next call starts it again")
          (is (= 2 (count (filter #{:start} @log))))))
      (finally (cleanup fx)))))

(defn- half-closed-call
  "Send `s` on a fresh connection to `port`, close the sending side, and read the reply until the
   front closes — `timeout-ms` at most; nil when none comes."
  [port s timeout-ms]
  (with-open [c (Socket. "127.0.0.1" (int port))]
    (.setSoTimeout c timeout-ms)
    (.write (.getOutputStream c) (.getBytes ^String s))
    (.flush (.getOutputStream c))
    (.shutdownOutput c)
    (let [r (try (slurp (.getInputStream c)) (catch java.net.SocketTimeoutException _ nil))]
      (when (seq r) r))))

(deftest a-client-that-half-closes-still-gets-its-reply
  (let [{:keys [cfg redefs front] :as fx} (fixture {:start-ms 300})]
    (try
      (with-redefs-fn redefs
        (fn []
          (is (= "held" (half-closed-call (:nrepl-port cfg) "held" 3000))
              "sent and half-closed while the JVM starts, the call still gets its reply")
          (await-phase front :running)
          (is (= "live" (half-closed-call (:nrepl-port cfg) "live" 3000))
              "and so does one half-closed while it runs")
          (wait-until #(zero? (:conns @front)))
          (is (zero? (:conns @front)) "once both directions end, the connection is no longer open")))
      (finally (cleanup fx)))))

(deftest a-failed-start-is-rolled-back-under-the-runtime-lock
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:start-fails? true})
        held? (atom false)]
    (try
      (with-redefs-fn (assoc redefs
                             #'lifecycle/with-runtime-lock (fn [_ _ f]
                                                             (reset! held? true)
                                                             (try (f) (finally (reset! held? false))))
                             #'process/stop-jvm! (fn [_] (swap! log conj [:stop-held? @held?]))
                             #'state/update-runtime-entries! (fn [_ f]
                                                               (swap! log conj [:registry-held? @held? (f {})])))
        (fn []
          (call (:nrepl-port cfg) "x" 3000)
          (await-phase front :absent)
          (wait-until #(some (fn [e] (and (vector? e) (= :stop-held? (first e)))) @log))
          (is (= [[:stop-held? true]] (filter #(and (vector? %) (= :stop-held? (first %))) @log))
              "the failed JVM is stopped while the lock is still held")
          (is (every? #(second %) (filter #(and (vector? %) (= :registry-held? (first %))) @log))
              "and its pid cleared from the registry under it")))
      (finally (cleanup fx)))))

(deftest every-cold-start-record-says-its-admission-was-bypassed
  (doseq [opts [{} {:start-fails? true} {:start-ms 400}]]
    (let [{:keys [cfg log redefs front] :as fx} (fixture opts)]
      (try
        (with-redefs-fn redefs
          (fn []
            (call (:nrepl-port cfg) "x" (if (:start-ms opts) 100 3000))
            (wait-until #(logged-record log))
            (let [[_ rec] (some #(when (and (vector? %) (= :record (first %))) %) @log)]
              (is (= :bypassed (:admission rec)) (str (:outcome rec) " records its admission bypassed")))))
        (finally (cleanup fx))))))

(defn- app-fixture
  "A fixture whose runtime runs one app, `:app`, with `start-app!` standing in for its start form."
  [start-app!]
  (let [{:keys [cfg front redefs] :as fx} (fixture {})
        cfg (assoc cfg :apps [{:service :app :port 1 :bind-port 2}])]
    (swap! front assoc :cfg cfg)
    (assoc fx :cfg cfg
           :redefs (assoc redefs
                          #'state/read-session (fn [_] {:name "t"
                                                        :service-defs [{:type :eval :name :app}]
                                                        :service-states {:app {:bind-port 2}}})
                          #'eval-svc/start-app! start-app!))))

(defn- start-records [log]
  (keep #(when (and (vector? %) (= :record (first %))) (second %)) @log))

;; Failure 20261130T113818183-4963cc05: an agent's `(require … :reload)` was let through while the
;; start form's `(require 'development :reload)` ran, the two loads raced, and the start failed on
;; "No such var: p/unwrap".
(deftest an-nrepl-call-is-not-relayed-while-a-start-form-runs
  (let [app-done (atom nil)
        {:keys [cfg log redefs front] :as fx}
        (app-fixture (fn [& _] (Thread/sleep 400) (reset! app-done (System/currentTimeMillis)) true))]
    (try
      (with-redefs-fn redefs
        (fn []
          (is (= "x" (call (:nrepl-port cfg) "x" 3000)) "the nREPL call is answered once the app has started")
          (let [answered (System/currentTimeMillis)]
            (is (some? @app-done))
            (is (<= @app-done answered) "and not while its start form ran"))
          (await-phase front :running)
          (let [[rec :as recs] (start-records log)]
            (is (= 1 (count recs)) (str "one start, one record: " (pr-str recs)))
            (is (= :ready (:outcome rec)))
            (is (<= @app-done (.toEpochMilli (java.time.Instant/parse (:ended-at rec))))
                "and it is ready when the app is, not when the JVM answered"))))
      (finally (cleanup fx)))))

(deftest an-nrepl-triggered-start-whose-app-fails-fails
  (let [{:keys [cfg log redefs front] :as fx} (app-fixture (fn [& _] (Thread/sleep 100) false))]
    (try
      (with-redefs-fn redefs
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 3000))
              "the JVM a failed app start leaves is rolled back, so its nREPL never answers the call")
          (await-phase front :absent)
          (wait-until #(and (seq (start-records log))
                            (some (fn [e] (and (vector? e) (= :failure (first e)))) @log)))
          (is (= [:failed] (map :outcome (start-records log))))
          (is (some #(and (vector? %) (= :failure (first %))) @log) "the app's failure is kept")))
      (finally (cleanup fx)))))

(deftest a-client-sending-during-a-start-is-held-only-up-to-the-limit
  (let [{:keys [cfg redefs front] :as fx} (fixture {:start-ms 1500})]
    (try
      (with-redefs-fn redefs
        (fn []
          (with-open [c (Socket. "127.0.0.1" (int (:nrepl-port cfg)))]
            (let [out  (.getOutputStream c)
                  sent (atom 0)
                  w    (future (try (let [b (byte-array 65536)]
                                      (dotimes [_ 1024] (.write out b) (swap! sent + 65536)))
                                    (catch Exception _ nil)))]
              ;; settled once the client's writes stop moving: blocked on a front that has
              ;; stopped reading it, or all written to one that never did
              (wait-until (fn [] (let [n @sent] (Thread/sleep 200) (or (realized? w) (= n @sent)))))
              (is (= :starting (:phase @front)))
              (is (< @sent (* 16 1024 1024))
                  "the front stops reading the client once it holds its limit, so the client's writes block")
              (future-cancel w)))
          ;; Its start runs on after the client goes; left running, it would land in the next
          ;; test's redefinitions.
          (await-phase front :running)))
      (finally (cleanup fx)))))

(defn- answers-first-server!
  "A server on filesystem socket `path` standing in for a JVM that answers before it has read what
   it was sent: it reads one byte, writes `reply-bytes`, then reads to the end. Returns a fn that
   stops it."
  [path reply-bytes]
  (fs/delete-if-exists path)
  (let [ss (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
    (.bind ss (UnixDomainSocketAddress/of (str path)))
    (future
      (try
        (let [c (.accept ss)]
          (.read c (ByteBuffer/allocate 1))
          (let [b (ByteBuffer/wrap (byte-array reply-bytes))]
            (while (.hasRemaining b) (.write c b)))
          (let [b (ByteBuffer/allocate 65536)]
            (loop [] (.clear b) (when (pos? (.read c b)) (recur))))
          (.close c))
        (catch Exception _ nil)))
    (fn [] (.close ss) (fs/delete-if-exists path))))

(deftest a-reply-is-read-while-the-held-bytes-are-still-being-written
  (let [{:keys [cfg redefs server] :as fx} (fixture {})
        reply (* 8 1024 1024)]
    (try
      (with-redefs-fn (assoc redefs #'process/start-jvm!
                             (fn [c] (when-let [f (:on-spawn c)] (f 4242))
                               (Thread/sleep 300)
                               (reset! server (answers-first-server! (:socket c) reply))
                               4242))
        (fn []
          (with-open [c (Socket. "127.0.0.1" (int (:nrepl-port cfg)))]
            (.setSoTimeout c 5000)
            (let [got (future (let [in (.getInputStream c) b (byte-array 65536)]
                                (loop [n 0]
                                  (let [r (try (.read in b) (catch Exception _ -1))]
                                    (if (or (neg? r) (>= (+ n r) reply)) (+ n (max r 0)) (recur (+ n r)))))))]
              ;; Sent while the JVM starts, so it is held and flushed once it answers.
              (try (.write (.getOutputStream c) (byte-array (* 1024 1024)))
                   (catch Exception _ nil))
              (is (= reply (deref got 6000 :stuck))
                  "the whole reply arrives although the target answers before reading its input")))))
      (finally (cleanup fx)))))

(deftest a-failed-start-is-kept-and-recorded-under-the-runtime-lock
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:start-fails? true})
        held? (atom false)]
    (try
      (with-redefs-fn (assoc redefs
                             #'lifecycle/with-runtime-lock (fn [_ _ f]
                                                             (reset! held? true)
                                                             (try (f) (finally (reset! held? false))))
                             #'failure/record! (fn [_ _] (swap! log conj [:failure-held? @held?]) {:id "f"})
                             #'cold-starts/record! (fn [e] (swap! log conj [:record-held? @held? (:outcome e)]) e))
        (fn []
          (call (:nrepl-port cfg) "x" 3000)
          (await-phase front :absent)
          (wait-until #(and (some #{[:failure-held? true]} @log)
                            (some (fn [e] (and (vector? e) (= :record-held? (first e)))) @log)))
          (is (some #{[:failure-held? true]} @log) "the failure is kept before the lock is let go")
          (is (some #{[:record-held? true :failed]} @log) "and the start recorded failed under it")))
      (finally (cleanup fx)))))

(defn- loopback
  "A listener on loopback `port`; 0 is one the system picks."
  [port]
  (ServerSocket. (int port) 50 (java.net.InetAddress/getLoopbackAddress)))

(defn- tcp-echo!
  "An echo server on `ss`, a loopback listener (`loopback`), standing in for an app. Returns a fn
   that stops it, returning once the port refuses."
  [^ServerSocket ss]
  (let [port (.getLocalPort ss)]
    (future
      (try
        (loop []
          (let [c (.accept ss)]
            (future (try (let [in (.getInputStream c) out (.getOutputStream c) b (byte-array 4096)]
                           (loop [] (let [n (.read in b)]
                                      (when (pos? n) (.write out b 0 n) (.flush out) (recur)))))
                         (catch Exception _ nil)
                         (finally (.close c))))
            (recur)))
        (catch Exception _ nil)))
    (fn []
      (.close ss)
      ;; A process forked meanwhile holds the listening socket until it execs, so the port can go on
      ;; accepting for a moment after the close: stopped is when it refuses.
      (wait-until #(not (nido.platform.process/tcp-open? port))))))

(deftest each-app-port-waits-for-its-own-app-alone
  (let [{:keys [cfg log redefs front] :as fx} (fixture {})
        a     (loopback 0)
        app-a (tcp-echo! a)
        ssa   (#'front/listen! {:kind :app :port 0})
        [pa ba] [(.getLocalPort ssa) (.getLocalPort a)]
        [pb bb] [1 2]                    ; b never runs, and nothing calls it
        cfg   (assoc cfg :apps [{:service :a :port pa :bind-port ba} {:service :b :port pb :bind-port bb}])
        _     (swap! front assoc :cfg cfg)
        la    {:kind :app :service :a :port pa :bind-port ba}
        ;; b's start form fails only once a's call has been answered, so a cannot have waited for it.
        a-answered (promise)]
    (future (loop [] (let [c (.accept ssa)] (future (#'front/serve! front la c)) (recur))))
    (try
      (with-redefs-fn (assoc redefs
                             #'state/read-session (fn [_] {:name "t"
                                                           :service-defs [{:type :eval :name :a} {:type :eval :name :b}]
                                                           :service-states {:a {:bind-port ba} :b {:bind-port bb}}})
                             #'eval-svc/start-app! (fn [d & _] (if (= :a (:name d)) true (do (deref a-answered 5000 nil) false))))
        (fn []
          (is (= "hi" (call pa "hi" 1000))
              "app a's call is relayed once a answers, not once every app on the JVM has")
          (deliver a-answered true)
          (await-phase front :absent)
          (wait-until #(some (fn [e] (and (vector? e) (= :failure (first e)))) @log))
          (let [recs (keep #(when (and (vector? %) (= :record (first %))) (second %)) @log)]
            (is (= [:ready] (map :outcome recs)) "b failing later does not fail the start a triggered")
            (is (= :app (:port (first recs)))))))
      (finally (.close ssa) (app-a) (cleanup fx)))))

(deftest the-first-call-after-the-jvm-exits-waits-for-a-new-one
  (let [{:keys [cfg log redefs front server] :as fx} (fixture {})]
    (try
      (with-redefs-fn (assoc redefs #'nido.platform.process/process-alive? (fn [_] (some? @server)))
        (fn []
          (is (= "a" (call (:nrepl-port cfg) "a" 3000)))
          (await-phase front :running)
          ;; The JVM dies between the front's ticks: nothing has noticed yet.
          (@server) (reset! server nil)
          (is (= "b" (call (:nrepl-port cfg) "b" 3000)) "the call starts a new JVM and is answered by it")
          (is (= 2 (count (filter #{:start} @log))))))
      (finally (cleanup fx)))))

(deftest a-start-waiting-out-a-stop-is-timed-from-its-first-byte
  (let [{:keys [cfg log redefs front server] :as fx} (fixture {:idle-ms 100})]
    (try
      (with-redefs-fn (assoc redefs #'process/stop-jvm!
                             (fn [_] (Thread/sleep 800) (swap! log conj :stop)
                               (when-let [f @server] (f) (reset! server nil))))
        (fn []
          (is (= "a" (call (:nrepl-port cfg) "a" 3000)))
          (await-phase front :running)
          (is (await-idle front))
          (let [stopping (future (#'front/stop-idle! front))]
            (await-phase front :stopping)
            (let [sent (java.time.Instant/now)]
              (is (= "b" (call (:nrepl-port cfg) "b" 5000)) "the call waits out the stop, then is answered")
              @stopping
              (let [rec (last (keep #(when (and (vector? %) (= :record (first %))) (second %)) @log))
                    req (java.time.Instant/parse (:requested-at rec))]
                (is (< (Math/abs (- (.toEpochMilli req) (.toEpochMilli sent))) 300)
                    "the start is timed from the byte that asked for it, not from the end of the stop")
                (is (>= (cold-starts/duration-ms rec) 500) "so its duration includes the stop it waited out"))))))
      (finally (cleanup fx)))))

(deftest an-idle-stop-that-leaves-the-jvm-running-keeps-reading-it-as-running
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:idle-ms 100})]
    (try
      (with-redefs-fn (assoc redefs #'process/stop-jvm!
                             (fn [_] (swap! log conj :stop-refused)
                               (throw (ex-info "ownership of the recorded pid cannot be told" {}))))
        (fn []
          (is (= "a" (call (:nrepl-port cfg) "a" 3000)))
          (await-phase front :running)
          (is (await-idle front))
          (#'front/stop-idle! front)
          (is (some #{:stop-refused} @log))
          (is (= :running (:phase @front)) "the JVM still runs, so the front reads it as running")
          (is (= 4242 (:jvm-pid @front)) "and keeps its pid")
          (is (= [:registry {:repl-pid 4242}] (last (filter #(and (vector? %) (= :registry (first %))) @log)))
              "as does the registry, which the fleet charges by")
          (is (= "b" (call (:nrepl-port cfg) "b" 3000)) "the next call is relayed to it")
          (is (= 1 (count (filter #{:start} @log))) "rather than starting another")))
      (finally (cleanup fx)))))

(deftest the-pid-is-published-while-the-jvm-is-still-starting
  (let [{:keys [cfg log redefs front server] :as fx} (fixture {})
        seen  (atom nil)]
    (try
      (with-redefs-fn (assoc redefs #'process/start-jvm!
                             (fn [c] (when-let [f (:on-spawn c)] (f 4242))
                               (reset! seen (some #{[:registry {:repl-pid 4242}]} @log))
                               (reset! server (echo-server! (:socket c)))
                               4242))
        (fn []
          (is (= "a" (call (:nrepl-port cfg) "a" 3000)))
          (is (some? @seen) "the registry names the JVM's pid before it answers")))
      (finally (cleanup fx)))))

(deftest an-app-stopped-by-a-failed-idle-stop-is-started-again-before-its-call-is-relayed
  (let [{:keys [cfg log redefs front] :as fx} (fixture {:idle-ms 100})
        ssa   (#'front/listen! {:kind :app :port 0})
        pa    (.getLocalPort ssa)
        ba    (ports/quiet-port)         ; closed until the app starts, and between its two runs
        cfg   (assoc cfg :apps [{:service :a :port pa :bind-port ba}])
        _     (swap! front assoc :cfg cfg)
        app   (atom nil)
        la    {:kind :app :service :a :port pa :bind-port ba}]
    (future (loop [] (let [c (.accept ssa)] (future (#'front/serve! front la c)) (recur))))
    (try
      (with-redefs-fn (assoc redefs
                             #'state/read-session (fn [_] {:name "t"
                                                           :service-defs [{:type :eval :name :a}]
                                                           :service-states {:a {:bind-port ba}}})
                             #'eval-svc/start-app! (fn [& _] (reset! app (tcp-echo! (loopback ba))) (swap! log conj :app-start) true)
                             #'eval-svc/stop-app!  (fn [& _] (swap! log conj :app-stop) (when-let [f @app] (f) (reset! app nil)))
                             #'process/stop-jvm!   (fn [_] (throw (ex-info "cannot tell the pid's owner" {}))))
        (fn []
          (is (= "x" (call pa "x" 10000)))
          (await-phase front :running)
          (is (await-idle front))
          (#'front/stop-idle! front)
          (is (= :running (:phase @front)) "the JVM survived its stop")
          ;; The restart runs on a future of its own and the call waits on its readiness, so the
          ;; timeout bounds only how long a loaded host may take to schedule it.
          (is (= "y" (call pa "y" 10000)) "the stopped app is started again, then the call relayed to it")
          (is (= 2 (count (filter #{:app-start} @log))))))
      (finally (.close ssa) (some-> @app (apply [])) (cleanup fx)))))

(deftest a-client-gone-while-its-target-is-connected-has-none-of-its-bytes-written
  (let [{:keys [cfg redefs] :as fx} (fixture {:start-ms 200})
        got   (promise)
        connecting (promise)
        orig  @#'front/connect-inner]
    (try
      (with-redefs-fn (assoc redefs
                             #'process/start-jvm!
                             (fn [c] (when-let [f (:on-spawn c)] (f 4242))
                               (Thread/sleep 100)
                               ;; A target that reads nothing for a while, then counts what reached it.
                               (fs/delete-if-exists (:socket c))
                               (let [ss (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
                                 (.bind ss (UnixDomainSocketAddress/of (str (:socket c))))
                                 (future (try (let [ch (.accept ss)]
                                                (Thread/sleep 1500)
                                                (let [b (ByteBuffer/allocate 65536)]
                                                  (deliver got (loop [n 0] (.clear b)
                                                                 (let [r (try (.read ch b) (catch Exception _ -1))]
                                                                   (if (pos? r) (recur (+ n r)) n))))))
                                              (catch Exception _ (deliver got :error)))))
                               4242)
                             #'front/connect-inner (fn [c l] (deliver connecting true) (Thread/sleep 400) (orig c l)))
        (fn []
          (let [c (Socket. "127.0.0.1" (int (:nrepl-port cfg)))]
            ;; Under the held limit, so the front goes on reading the client and sees it go.
            (try (.write (.getOutputStream c) (byte-array (* 512 1024))) (catch Exception _ nil))
            ;; Reset while the front connects to its target.
            (is (deref connecting 5000 false) "the front is connecting to its target")
            (.setSoLinger c true 0)
            (.close c))
          (is (= 0 (deref got 5000 :stuck)) "the inner connection was closed before any held byte went to it")))
      (finally (cleanup fx)))))

(deftest a-failed-start-whose-jvm-runs-without-answering-is-not-read-as-ready
  (let [{:keys [cfg log redefs front] :as fx} (fixture {})
        starts (atom 0)]
    (try
      (with-redefs-fn (assoc redefs
                             #'process/start-jvm! (fn [c] (swap! starts inc) ((:on-spawn c) 4242)
                                                    (throw (ex-info "Timed out waiting for repl's nREPL" {:pid 4242})))
                             #'process/stop-jvm! (fn [_] (throw (ex-info "it survives its stop" {})))
                             #'nido.platform.process/process-alive? (constantly true))
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 3000)) "the call fails rather than being relayed")
          (await-phase front :absent)
          (wait-until #(= 4242 (:jvm-pid @front)))
          (is (= :absent (:phase @front)) "a JVM whose nREPL does not answer is not read as running")
          (is (= 4242 (:jvm-pid @front)) "but it runs, so its pid is kept")
          (is (= [:registry {:repl-pid 4242}] (last (filter #(and (vector? %) (= :registry (first %))) @log)))
              "as the fleet charges it")
          (call (:nrepl-port cfg) "y" 3000)
          (is (= 2 @starts) "the next call starts it again rather than taking the dead socket")))
      (finally (cleanup fx)))))

(deftest a-pid-kept-after-a-failed-start-is-cleared-once-its-process-exits
  (let [{:keys [cfg log redefs front] :as fx} (fixture {})
        alive? (atom true)]
    (try
      (with-redefs-fn (assoc redefs
                             #'process/start-jvm! (fn [c] ((:on-spawn c) 4242)
                                                    (throw (ex-info "Timed out waiting for repl's nREPL" {:pid 4242})))
                             #'process/stop-jvm! (fn [_] (throw (ex-info "it survives its stop" {})))
                             #'nido.platform.process/process-alive? (fn [_] @alive?))
        (fn []
          (call (:nrepl-port cfg) "x" 3000)
          (await-phase front :absent)
          (wait-until #(= 4242 (:jvm-pid @front)))
          (is (= 4242 (:jvm-pid @front)) "the JVM still runs, so its pid is kept")
          (reset! alive? false)
          (#'front/forget-dead-jvm! front)
          (is (nil? (:jvm-pid @front)) "once it exits, the front no longer reads its pid")
          (is (= [:registry {}] (last (filter #(and (vector? %) (= :registry (first %))) @log)))
              "and the fleet no longer charges it")))
      (finally (cleanup fx)))))

(deftest a-start-deferred-behind-a-stop-is-recorded-as-given-up-on-when-its-client-went
  (let [{:keys [cfg log redefs front] :as fx} (fixture {})
        stopped (promise)
        demanded (promise)
        orig    @#'front/demand!]
    (try
      (with-redefs-fn (assoc redefs #'front/demand!
                             (fn [f c] (let [r (orig f c)] (deliver demanded c) r)))
        (fn []
          (swap! front assoc :phase :stopping :stopped stopped :start {:first {:id :previous}})
          (with-open [c (Socket. "127.0.0.1" (int (:nrepl-port cfg)))]
            (.write (.getOutputStream c) (.getBytes "x"))
            (.flush (.getOutputStream c))
            ;; Closed only once the byte has asked for a start, while the stop runs.
            (is (deref demanded 5000 false)))
          ;; The stop ends only once the front has read the client as gone.
          (is (wait-until #(some-> (deref demanded 0 nil) :gave-up? deref)))
          (swap! front assoc :phase :absent)
          (deliver stopped true)
          (await-phase front :running)
          (wait-until #(logged-record log))
          (let [[_ rec] (some #(when (and (vector? %) (= :record (first %))) %) @log)]
            (is (= :ready-after-give-up (:outcome rec))
                "its client went while the stop ran, before the start began"))))
      (finally (cleanup fx)))))

(deftest a-recycled-pid-is-not-read-as-the-jvm
  (doseq [fails? [true false]]
    (let [{:keys [cfg log redefs front] :as fx} (fixture {})
          started (atom 100)]
      (try
        (with-redefs-fn (cond-> (assoc redefs
                                       #'nido.platform.process/process-alive? (constantly true)
                                       #'nido.platform.process/process-started (fn [_] @started))
                          fails? (assoc #'process/start-jvm! (fn [c] ((:on-spawn c) 4242)
                                                               (throw (ex-info "Timed out waiting for repl's nREPL" {:pid 4242})))
                                        #'process/stop-jvm! (fn [_] (throw (ex-info "it survives its stop" {})))))
          (fn []
            (call (:nrepl-port cfg) "x" 3000)
            (await-phase front (if fails? :absent :running))
            (wait-until #(= 4242 (:jvm-pid @front)))
            (is (= 4242 (:jvm-pid @front)) "the JVM it spawned runs, so its pid is kept")
            ;; The JVM exits and another process is given its number.
            (reset! started 200)
            (#'front/forget-dead-jvm! front)
            (is (nil? (:jvm-pid @front))
                (str "a process started after the spawn is not the JVM, "
                     (if fails? "after a failed start" "while it read as running")))
            (is (= [:registry {}] (last (filter #(and (vector? %) (= :registry (first %))) @log)))
                "and the fleet does not charge it")))
        (finally (cleanup fx))))))

(deftest an-on-demand-jvm-start-is-admitted-before-it-spawns
  (testing "its lease is waited for before the runtime's lock is taken, and the JVM spawned under it"
    (let [{:keys [cfg log redefs front] :as fx} (fixture {})]
      (try
        (with-redefs-fn (assoc redefs #'lifecycle/with-runtime-lock
                               (fn [_ _ f]
                                 (swap! log conj :locked) (try (f) (finally (swap! log conj :unlocked)))))
          (fn []
            (is (= "x" (call (:nrepl-port cfg) "x" 3000)))
            (await-phase front :running)
            ;; The front reads as running before the start lets go of the lock, then of its lease.
            (wait-until #(some #{:release} @log))
            (let [l (remove #(and (vector? %) (#{:registry :record} (first %))) @log)]
              (is (= [[:admit :session-start] :locked :start :unlocked :release] l)
                  "the lease is taken outside the lock, once, and the JVM starts under it"))
            (is (not-any? #(and (vector? %) (= :failure (first %))) @log))))
        (finally (cleanup fx))))))

;; ---------------------------------------------------------------------------
;; A shared runtime's on-demand start advances the shared cluster first
;; ---------------------------------------------------------------------------

;; Failure 20261204T142423796-8b501a92 (phoned home as defect-bf6837b006ca677abb71b0ff): brian
;; #6743 restamped V20251125171700 as V20261204090000 on main while a shared runtime was up; its
;; JVM was stopped as idle, and the next byte's start ran the app's Flyway against a history that
;; still named the old version, which re-ran the migration's DDL on the shared cluster.

(def ^:private foo-body "CREATE TABLE brian.foo (id int);\n")

(defn- fake-cluster
  "A shared cluster whose history holds `applied` (version → description) for `foo-body`, and a
   main@origin whose migration files are `@main`. `:redefs` stand its psql, jj and lock in for
   the advance's; `:flyway!` is the app's Flyway at its start, which applies every main migration
   its history lacks and fails, as Postgres does, on a table that already exists."
  [applied]
  (let [checksum (let [f (fs/create-temp-file)]
                   (spit (str f) foo-body)
                   (try (pg/flyway-checksum (str f)) (finally (fs/delete f))))
        history  (atom (into {} (for [[v d] applied] [v {:checksum checksum :description d}])))
        tables   (atom (if (seq applied) #{"foo"} #{}))
        main     (atom [])
        version  #(parse-long (second (re-find #"^V(\d+)__" %)))
        desc     #(-> % (str/replace #"^V\d+__" "") (str/replace #"\.sql$" "") (str/replace "_" " "))]
    {:history history
     :main    main
     :flyway! (fn []
                (doseq [f @main :let [v (version f)] :when (not (contains? @history v))]
                  (when (contains? @tables "foo")
                    (throw (ex-info (str "Migration " f " failed: ERROR: relation \"foo\" already exists") {})))
                  (swap! tables conj "foo")
                  (swap! history assoc v {:checksum checksum :description (desc f)})))
     :redefs  {#'shared/ensure-up!                (fn [_ _] {:port 7450})
               #'shared/with-lock                 (fn [_ f] (f))
               #'shared/shared-applied-history    (fn [_] {:versions (set (keys @history)) :rank (count @history)})
               #'shared/list-main-migration-files (fn [_] @main)
               #'shared/materialize-one!          (fn [_ dest f] (spit (str (fs/path dest f)) foo-body) f)
               #'pg/find-pg-bin-dir               (constantly "/usr/bin")
               #'engine/source-project-root       (fn [_] "/src/brian")
               #'nido.platform.launch/sh!
               (fn [_opts & args]
                 (let [sql (str (last (flatten args)))]
                   (cond
                     (str/starts-with? sql "select version, checksum")
                     {:exit 0 :err ""
                      :out (str/join "\n" (for [[v {:keys [checksum description]}] @history]
                                            (str v "\u001f" checksum "\u001f" description)))}

                     (str/starts-with? sql "UPDATE brian.flyway_schema_history")
                     (let [[_ to from] (re-find #"SET version = '(\d+)'.*WHERE version = '(\d+)'" sql)]
                       (swap! history (fn [h] (-> h (dissoc (parse-long from))
                                                  (assoc (parse-long to) (get h (parse-long from))))))
                       {:exit 0 :out "" :err ""})

                     (str/includes? sql "CREATE TABLE brian.foo")
                     (if (contains? @tables "foo")
                       {:exit 1 :out "" :err "ERROR:  relation \"foo\" already exists"}
                       (let [[_ v] (re-find #"VALUES \(\d+, '(\d+)'" sql)]
                         (swap! tables conj "foo")
                         (swap! history assoc (parse-long v) {:checksum 0 :description "add foo"})
                         {:exit 0 :out "" :err ""}))

                     :else (throw (ex-info (str "unexpected shell: " (pr-str args)) {})))))}}))

(defn- shared-session [dir]
  {:name           "t"
   :project-name   "brian"
   :project-dir    dir
   :service-defs   [{:type :postgresql :name :pg :mode :shared :db-name "brian" :db-user "user"
                     :schema "brian" :session-connections 45}
                    {:type :eval :name :app}]
   :service-states {:pg {:mode :shared} :app {:bind-port 2}}})

(deftest a-shared-runtimes-on-demand-start-re-keys-a-migration-main-restamped-while-it-was-up
  (let [{:keys [cfg log redefs front dir] :as fx} (app-fixture (fn [& _] true))
        {:keys [history main flyway!] :as cluster} (fake-cluster {100 "add foo"})]
    (swap! front assoc-in [:cfg :idle-ms] 100)
    (reset! main ["V100__add_foo.sql"])
    (try
      (with-redefs-fn (merge redefs
                             (:redefs cluster)
                             {#'state/read-session  (fn [_] (shared-session dir))
                              #'eval-svc/start-app! (fn [& _] (swap! log conj :app-start) (flyway!) true)
                              #'eval-svc/stop-app!  (fn [& _] nil)})
        (fn []
          (is (= "x" (call (:nrepl-port cfg) "x" 3000)) "the runtime's JVM starts on its first byte")
          (await-phase front :running)
          (is (await-idle front))
          (#'front/stop-idle! front)
          (is (= :absent (:phase @front)) "the JVM is stopped as idle")
          ;; brian #6743: main restamps the migration the shared cluster already applied.
          (reset! main ["V234__add_foo.sql"])
          (is (= "y" (call (:nrepl-port cfg) "y" 3000)) "the on-demand start succeeds")
          (await-phase front :running)
          (is (= 2 (count (filter #{:app-start} @log))))
          (is (not-any? #(and (vector? %) (= :failure (first %))) @log) "and no start failed")
          (is (= [234] (keys (filter (fn [[_ r]] (= "add foo" (:description r))) @history)))
              "the shared history holds one row for the migration, under main's new version")))
      (finally (cleanup fx)))))

(deftest a-failed-advance-fails-the-on-demand-start-with-its-cause
  (let [{:keys [cfg log redefs front dir] :as fx} (app-fixture (fn [& _] true))]
    (try
      (with-redefs-fn (assoc redefs
                             #'state/read-session         (fn [_] (shared-session dir))
                             #'engine/source-project-root (fn [_] "/src/brian")
                             #'shared/ensure-ready!       (fn [& _] (throw (ex-info "Advancing shared cluster failed applying V234__add_foo.sql" {})))
                             #'eval-svc/start-app!        (fn [& _] (swap! log conj :app-start) true))
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 3000)) "the held connection is closed, no reply")
          (await-phase front :absent)
          (wait-until #(and (seq (start-records log))
                            (some (fn [e] (and (vector? e) (= :failure (first e)))) @log)))
          (is (not-any? #{:app-start :start} @log) "neither the JVM nor any start form was started")
          (is (some #(and (vector? %) (= :failure (first %))
                          (str/starts-with? (nth % 2) "Advancing shared cluster failed"))
                    @log)
              "the start's kept failure is the advance's error, not Flyway's")
          (is (= ["Advancing shared cluster failed applying V234__add_foo.sql"]
                 (map :cause (start-records log))))))
      (finally (cleanup fx)))))

(deftest an-app-restarted-inside-a-running-jvm-advances-first-and-gets-a-failed-advance-as-its-error
  (let [{:keys [cfg log redefs front dir] :as fx} (fixture {})
        [pa ba] [1 (ports/quiet-port)]
        cfg     (assoc cfg :apps [{:service :app :port pa :bind-port ba}])
        _       (swap! front assoc :cfg cfg)
        app     (atom nil)
        fail?   (atom false)]
    (try
      (with-redefs-fn (assoc redefs
                             #'state/read-session         (fn [_] (assoc-in (shared-session dir) [:service-states :app :bind-port] ba))
                             #'engine/source-project-root (fn [_] "/src/brian")
                             #'shared/ensure-ready!       (fn [& _] (swap! log conj :advance)
                                                            (when @fail? (throw (ex-info "Advancing shared cluster failed" {})))
                                                            {:port 7450})
                             ;; The app is its server before its start is logged: a wait on the
                             ;; log then never reads the app a start has already replaced.
                             #'eval-svc/start-app!        (fn [& _] (reset! app (tcp-echo! (loopback ba))) (swap! log conj :app-start) true))
        (fn []
          (is (= "x" (call (:nrepl-port cfg) "x" 3000)))
          (await-phase front :running)
          (is (= [:advance :app-start] (filterv #{:advance :app-start} @log)))
          (testing "an app found down is started again only after an advance"
            (@app) (reset! app nil)
            (#'front/settle-jvm! front 4242)
            (is (wait-until #(= 2 (count (filter #{:app-start} @log)))))
            (is (= [:advance :app-start :advance :app-start] (filterv #{:advance :app-start} @log))))
          (testing "a failed advance is that app's readiness error, and no start form runs"
            (@app) (reset! app nil)
            (reset! fail? true)
            (#'front/settle-jvm! front 4242)
            (let [r (deref (get-in @front [:ready :app]) 5000 :timeout)]
              (is (= "Advancing shared cluster failed" (some-> (:error r) ex-message))))
            (is (= 2 (count (filter #{:app-start} @log)))))))
      (finally (some-> @app (apply [])) (cleanup fx)))))

;; The connection budget of a runtime whose project declares a sleeping share.

(defn- share-log
  "`redefs` with the runtime's claim moves logged, and `admit` deciding an admission."
  [{:keys [redefs log]} admit]
  (assoc redefs
         #'pg/ready-shared-for-app! (fn [_] (swap! log conj :advance))
         #'pg/admit-awake!          (fn [_] (swap! log conj :awake) (admit))
         #'pg/lower-asleep!         (fn [_] (swap! log conj :asleep))))

(defn- moves [log] (filterv #{:awake :asleep :advance :start :stop} @log))

(def ^:private figures
  {:project-name "proj" :max-connections 100 :reserved-connections 20 :runtimes 3 :claimed 36
   :connections 45})

(deftest a-wake-is-admitted-before-the-jvm-and-an-idle-stop-lowers-the-share-after-it
  (let [{:keys [cfg log front] :as fx} (fixture {:idle-ms 100})]
    (try
      (with-redefs-fn (share-log fx (constantly nil))
        (fn []
          (is (= "x" (call (:nrepl-port cfg) "x" 3000)))
          (await-phase front :running)
          (is (= [:awake :advance :start] (moves log)))
          (is (await-idle front))
          (#'front/stop-idle! front)
          (is (= [:awake :advance :start :stop :asleep] (moves log)))))
      (finally (cleanup fx)))))

(deftest a-wake-refused-on-the-budget-drops-its-caller-and-is-recorded-but-not-kept
  (let [{:keys [cfg log front] :as fx} (fixture {})
        full? (atom true)]
    (try
      (with-redefs-fn (share-log fx #(when @full? (throw (shared/refusal figures))))
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 3000)) "the call is dropped, no reply")
          (await-phase front :absent)
          (let [[rec & more] (start-records log)]
            (is (empty? more))
            (is (= :failed (:outcome rec)))
            (is (= (ex-message (shared/refusal figures)) (:cause rec))))
          (is (not-any? #{:start :advance} @log) "no JVM was spawned, and nothing done for one")
          (is (not-any? #(and (vector? %) (= :failure (first %))) @log)
              "nothing is kept, so no recovery is fired")
          (is (= :asleep (last (moves log))))
          (testing "and the next call is a new attempt"
            (reset! full? false)
            (is (= "y" (call (:nrepl-port cfg) "y" 3000))))))
      (finally (cleanup fx)))))

(deftest a-refused-wake-whose-record-fails-is-written-later-and-still-not-kept
  (let [{:keys [cfg log front] :as fx} (fixture {})
        failing? (atom true)]
    (try
      (with-redefs-fn (assoc (share-log fx #(throw (shared/refusal figures)))
                             #'cold-starts/record! (fn [e]
                                                     (when @failing? (throw (java.io.IOException. "disk full")))
                                                     (swap! log conj [:record e]) e))
        (fn []
          (is (nil? (call (:nrepl-port cfg) "x" 3000)))
          (is (wait-until #(seq (:unrecorded @front))))
          (await-phase front :absent)
          (is (nil? (logged-record log)))
          (reset! failing? false)
          (is (= [] (#'front/write-records! front)))
          (is (= [[:failed (ex-message (shared/refusal figures))]]
                 (map (juxt :outcome :cause) (start-records log))))
          (is (not-any? #(and (vector? %) (= :failure (first %))) @log)
              "nothing is kept, so no recovery is fired")))
      (finally (cleanup fx)))))

(deftest an-unreadable-budget-is-a-failure-like-any-other
  (let [{:keys [cfg log front] :as fx} (fixture {})]
    (try
      (with-redefs-fn (share-log fx #(shared/validated-budget "proj" {:session-connections 45
                                                                      :sleeping-connections 46}))
        (fn []
          (call (:nrepl-port cfg) "x" 3000)
          (await-phase front :absent)
          (is (some #(and (vector? %) (= :failure (first %))) @log))))
      (finally (cleanup fx)))))

(deftest a-failed-start-and-a-jvm-that-exits-lower-the-share
  (testing "a start that fails after it was admitted"
    (let [{:keys [cfg log front] :as fx} (fixture {:start-fails? true})]
      (try
        (with-redefs-fn (share-log fx (constantly nil))
          (fn []
            (call (:nrepl-port cfg) "x" 3000)
            (await-phase front :absent)
            (is (= [:awake :advance :start :stop :asleep] (moves log)))))
        (finally (cleanup fx)))))
  (testing "a JVM that exits on its own"
    (let [{:keys [cfg log front server] :as fx} (fixture {})]
      (try
        (with-redefs-fn (share-log fx (constantly nil))
          (fn []
            (call (:nrepl-port cfg) "x" 3000)
            (await-phase front :running)
            (@server) (reset! server nil)
            (#'front/forget-dead-jvm! front)
            (is (= :asleep (last (moves log))))))
        (finally (cleanup fx))))))

(deftest the-share-is-not-lowered-while-a-jvm-that-survived-its-stop-runs
  (let [{:keys [cfg log front] :as fx} (fixture {:idle-ms 100})
        alive? (atom true)]
    (try
      (with-redefs-fn (assoc (share-log fx (constantly nil))
                             #'process/start-jvm! (fn [c] ((:on-spawn c) 4242)
                                                    (throw (ex-info "Timed out waiting for repl's nREPL" {:pid 4242})))
                             #'process/stop-jvm! (fn [_] (throw (ex-info "it survives its stop" {})))
                             #'nido.platform.process/process-alive? (fn [_] @alive?))
        (fn []
          (call (:nrepl-port cfg) "x" 3000)
          (await-phase front :absent)
          (is (not-any? #{:asleep} @log) "it runs, answering or not, so it holds its full share")
          (reset! alive? false)
          (#'front/forget-dead-jvm! front)
          (is (= :asleep (last (moves log))) "lowered once its process is gone")))
      (finally (cleanup fx)))))
