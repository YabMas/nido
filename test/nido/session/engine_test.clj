(ns nido.session.engine-test
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [babashka.process :as bp]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.session.checkout :as checkout]
   [nido.session.engine :as engine]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service :as service]
   [nido.session.service-job :as service-job]
   [nido.session.services.eval :as eval-svc]
   [nido.session.services.process :as process-svc]
   [nido.session.shared-pg :as shared-pg]
   [nido.session.state :as state]
   [nido.session.test-pg :as test-pg]))

(def fake-services
  [{:type :postgresql :name :pg}
   {:type :process    :name :repl}
   {:type :eval       :name :app}])

(deftest filter-services-by-profile-allowlist
  (testing ":all returns every service"
    (is (= 3 (count (engine/filter-services fake-services :all)))))
  (testing "empty allowlist returns nothing"
    (is (= 0 (count (engine/filter-services fake-services [])))))
  (testing "specific allowlist returns matching :type"
    (is (= [:postgresql]
           (mapv :type (engine/filter-services fake-services [:postgresql])))))
  (testing "specific allowlist with multiple matches"
    (is (= [:postgresql :process]
           (mapv :type (engine/filter-services fake-services [:postgresql :process]))))))

(deftest profile-persists-across-read
  ;; A profile is kept under the session's own key, whatever runtime it is on.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (let [p {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}]
          (engine/write-profile-for-session! "p" "test-session" p)
          (is (= p (engine/read-profile-for-session "p" "test-session")))))
      (finally (fs/delete-tree tmp)))))

(deftest read-profile-returns-nil-when-absent
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (is (nil? (engine/read-profile-for-session "p" "no-profile-session"))))
      (finally (fs/delete-tree tmp)))))

;; When a service dies during start, the cause lives in the :log-tail that
;; services/process attaches to its ex-data. The rollback handler used to print
;; only (ex-message e) and drop the rest, so a classpath error 400 lines deep in
;; ~/.nido/state/<instance>/logs/repl.log surfaced as a bare one-line failure and
;; the operator had to go find the log by hand.

(deftest start-failure-report-surfaces-the-service-log-tail
  (let [e (ex-info "repl process exited before writing .nrepl-port"
                   {:outcome :process-died
                    :log-path "/tmp/logs/repl.log"
                    :log-tail (str "Error building classpath.\n"
                                   "fatal: could not read Username for 'https://github.com'")})
        report (#'engine/start-failure-report e 2)]
    (is (str/includes? report "repl process exited before writing .nrepl-port")
        "keeps the original failure message")
    (is (str/includes? report "rolling back 2 started service(s)")
        "keeps the rollback count")
    (is (str/includes? report "Error building classpath.")
        "surfaces the log tail that actually explains the failure")
    (is (str/includes? report "/tmp/logs/repl.log")
        "points at the full log for everything the tail cut off")))

(deftest start-failure-report-omits-log-section-when-service-captured-none
  (let [e (ex-info "Timed out waiting for PostgreSQL" {:port 5499})
        report (#'engine/start-failure-report e 1)]
    (is (str/includes? report "Timed out waiting for PostgreSQL"))
    (is (str/includes? report "rolling back 1 started service(s)"))
    (is (not (str/includes? report "last output"))
        "no empty log heading when the service never captured output")))

(deftest start-failure-report-ignores-a-blank-log-tail
  (let [e (ex-info "boom" {:log-tail "   \n  "})
        report (#'engine/start-failure-report e 0)]
    (is (not (str/includes? report "last output"))
        "whitespace-only tail is treated as no tail")))

;; ---------------------------------------------------------------------------
;; App reconciliation on the idempotent `up` path
;; ---------------------------------------------------------------------------

(def ^:private live-jvm-dead-app
  "A session as it looks on disk after its app died inside a JVM that kept
   running: the repl pid is alive, the :eval service holds saved state, and
   nothing is listening on the app port."
  {:instance-id     "p--s"
   :project-name    "p"
   :service-defs    [{:type :process :name :repl}
                     {:type :eval :name :app :start-form "(start)"}]
   :service-states  {:repl {:pid 4242}
                     :app  {:app-port 3646 :nrepl-port 53250 :host "s.p.localhost"}}
   :context         {:session {:instance-id "p--s"}
                     :app {:port 3646}}})

(defn- start-session-on-live-session!
  "Drive `start-session!` down its idempotent branch, collecting the
   `start-app!` calls it makes. Returns the collected argument vectors, each with
   the meta `:lease`, the kind of lease held while it ran. `opts`' `:app-open?`
   is what the app's port answers (default: nothing listens); `:admits`, an atom,
   collects every kind admitted."
  [existing & [{:keys [app-open? admits] :or {admits (atom [])}}]]
  (let [calls (atom [])
        held  (atom nil)]
    (with-redefs [admission/admit!            (fn [kind & _] (swap! admits conj kind) (reset! held kind)
                                                {:id "l" :kind kind})
                  admission/release!          (fn [_] (reset! held nil))
                  proc/tcp-open?              (constantly (boolean app-open?))
                  engine/resolve-project-name (constantly "p")
                  engine/resolve-instance-id  (constantly "p--s")
                  engine/load-session-edn     (constantly {:services []})
                  state/read-session          (constantly existing)
                  state/write-session!        (fn [& _] nil)
                  state/update-session!       (fn [_ f] (f existing))
                  state/upsert-registry!      (fn [& _] nil)
                  state/update-registry-entry! (fn [& _] nil)
                  proc/process-alive?         (constantly true)
                  launcher/write-artifacts!   (fn [& _] nil)
                  eval-svc/start-app!         (fn [& args] (swap! calls conj (with-meta (vec args) {:lease @held})) true)]
      (engine/start-session! "/tmp/wt" {:runtime-key "s" :session-name "s"}))
    @calls))

(deftest idempotent-up-restarts-a-dead-app-under-a-session-start-lease
  ;; Starting the app again is a start of the session's services, admitted like a cold one.
  (let [admits (atom [])
        calls  (start-session-on-live-session! live-jvm-dead-app {:admits admits})]
    (is (= [:session-start] @admits))
    (is (= [:session-start] (map (comp :lease meta) calls)) "the app starts holding the lease")))

(deftest idempotent-up-of-a-healthy-runtime-takes-no-lease
  (let [admits (atom [])]
    (start-session-on-live-session! live-jvm-dead-app {:app-open? true :admits admits})
    (is (empty? @admits) "a runtime whose app listens starts nothing, so waits for nothing")))

(deftest idempotent-up-restarts-an-app-that-died-inside-a-live-jvm
  ;; The regression: `session-alive?` answers a question about processes, and
  ;; the :eval service owns none — so `up` (and the dashboard retry behind it)
  ;; short-circuited on the live repl pid and never evaluated the start-form.
  (let [calls (start-session-on-live-session! live-jvm-dead-app)]
    (is (= 1 (count calls))
        "the app is started even though the session is 'already running'")
    (let [[svc-def saved-state session-ctx] (first calls)]
      (is (= "(start)" (:start-form svc-def)))
      (is (= 3646 (:app-port saved-state))
          "hands over the saved state, so the app returns on its own port")
      (is (= 53250 (:nrepl-port saved-state))
          "targets the JVM that is still running, not a fresh one")
      (is (= (:context live-jvm-dead-app) session-ctx)
          "substitutes the start-form against the persisted session context"))))

(deftest idempotent-up-leaves-a-session-without-an-app-alone
  (testing "no :eval service at all (an nrepl-only project)"
    (is (empty? (start-session-on-live-session!
                 (-> live-jvm-dead-app
                     (update :service-defs #(filterv (comp #{:process} :type) %))
                     (update :service-states dissoc :app))))))
  (testing ":eval service the session's profile never started"
    (is (empty? (start-session-on-live-session!
                 (update live-jvm-dead-app :service-states dissoc :app)))
        "no saved state means no reserved port — provisioning is not this path's job")))

(deftest reconcile-app-lets-the-real-failure-through
  ;; `dev-action!` turns a thrown cause into the message it shows; swallowing
  ;; here is what produced the fabricated "did not open its port" report.
  (with-redefs [eval-svc/start-app! (fn [& _] (throw (ex-info "nREPL is not listening" {})))]
    (is (thrown-with-msg? Exception #"nREPL is not listening"
                          (engine/reconcile-app! live-jvm-dead-app)))))

(def ^:private shared-live-jvm-dead-app
  "`live-jvm-dead-app` on the project's shared cluster."
  (-> live-jvm-dead-app
      (assoc :project-dir "/tmp/wt")
      (update :service-defs conj {:type :postgresql :name :pg :mode :shared :db-name "p"
                                  :schema "p" :session-connections 5})
      (assoc-in [:service-states :pg] {:mode :shared})))

(defn- reconcile-on-shared!
  "Run `reconcile-app!` on `existing` with the app's port answering `app-open?`; the ordered log
   of shared-cluster readyings and app starts."
  [existing {:keys [app-open?]}]
  (let [order (atom [])]
    (with-redefs [proc/tcp-open?              (constantly (boolean app-open?))
                  engine/source-project-root  (fn [_] "/src")
                  shared-pg/ensure-ready!     (fn [p opts] (swap! order conj [:advance p (:source-repo opts)])
                                                {:port 7450})
                  eval-svc/start-app!         (fn [d & _] (swap! order conj [:start-app (:name d)]) true)]
      (engine/reconcile-app! existing))
    @order))

(deftest reconcile-advances-a-shared-cluster-before-it-starts-a-down-app
  (is (= [[:advance "p" "/src"] [:start-app :app]]
         (reconcile-on-shared! shared-live-jvm-dead-app {}))
      "the start form runs only once the cluster is at main@origin")
  (is (= [] (reconcile-on-shared! shared-live-jvm-dead-app {:app-open? true}))
      "an app that listens is started by no one, so nothing is advanced for it")
  (is (= [[:start-app :app]] (reconcile-on-shared! live-jvm-dead-app {}))
      "a runtime with no shared :postgresql service is not advanced"))

(deftest reconcile-starts-no-app-that-stopped-after-its-probe-without-an-advance
  ;; The app listens at reconcile's probe and has stopped by the time `start-app!` probes its
  ;; port: `start-app!` would evaluate its start form then, so it must never be reached without
  ;; the advance that probe skipped.
  (let [order  (atom [])
        probes (atom 0)]
    (with-redefs [proc/tcp-open?             (fn [_] (= 1 (swap! probes inc)))
                  engine/source-project-root (fn [_] "/src")
                  shared-pg/ensure-ready!    (fn [p _] (swap! order conj [:advance p]) {:port 7450})
                  eval-svc/start-app!        (fn [d s & _]
                                               (when-not (proc/tcp-open? (:app-port s))
                                                 (swap! order conj [:start-form (:name d)]))
                                               true)]
      (engine/reconcile-app! shared-live-jvm-dead-app))
    (is (every? (fn [[i [kind]]] (or (not= :start-form kind)
                                     (some #(= :advance (first %)) (take i @order))))
                (map-indexed vector @order))
        "no start form is evaluated before the advance of the same reconciliation")))

(deftest reconcile-lets-a-failed-advance-through-before-any-start-form
  (let [started (atom 0)]
    (with-redefs [proc/tcp-open?             (constantly false)
                  engine/source-project-root (fn [_] "/src")
                  shared-pg/ensure-ready!    (fn [& _] (throw (ex-info "Advancing shared cluster failed applying V234__add_foo.sql" {})))
                  eval-svc/start-app!        (fn [& _] (swap! started inc) true)]
      (is (thrown-with-msg? Exception #"Advancing shared cluster failed"
                            (engine/reconcile-app! shared-live-jvm-dead-app)))
      (is (zero? @started) "no start form is evaluated after a thrown advance"))))

;; ---------------------------------------------------------------------------
;; Stopping a session whose start never completed
;; ---------------------------------------------------------------------------

(deftest stop-session-without-session-edn-stops-what-the-pid-files-name
  ;; A start killed after spawning writes no session.edn, so down used to find
  ;; "no session" and leave the detached process running.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)
                    engine/resolve-project-name (constantly "p")
                    engine/resolve-instance-id  (constantly "p--s")
                    engine/read-session-edn     (constantly {:services fake-services})]
        (binding [service-job/*port* {:session-key (fn [p i] (str "session:" p "/" i))
                                      :down (constantly {:answer :committed})}]
        (let [proc     (bp/process ["sleep" "30"])
              pid      (.pid ^Process (:proc proc))
              pid-file (state/pid-file "p--s" :repl)]
          (try
            (fs/create-dirs (fs/parent pid-file))
            (spit pid-file (str pid))
            (with-out-str (engine/stop-session! (str tmp)))
            (is (not (proc/process-alive? pid)))
            (is (not (fs/exists? pid-file)))
            (finally (proc/stop-process! pid))))))
      (finally (fs/delete-tree tmp)))))

(deftest stop-session-reaches-the-record-of-a-service-session-edn-never-saved
  ;; session.edn from a start that completed without this :process service
  ;; (a narrower profile), and a later start killed after spawning it.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)
                    engine/resolve-instance-id (constantly "p--s")
                    state/read-session (constantly {:project-dir (str tmp) :name "s"
                                                    :service-defs fake-services
                                                    :service-states {}})
                    state/delete-session! (fn [_] nil)
                    state/remove-from-registry! (fn [_] nil)
                    launcher/remove-artifacts! (fn [& _] nil)]
        (let [proc     (bp/process ["sleep" "30"])
              pid      (.pid ^Process (:proc proc))
              pid-file (state/pid-file "p--s" :repl)]
          (try
            (fs/create-dirs (fs/parent pid-file))
            (spit pid-file (str pid))
            (with-out-str (engine/stop-session! (str tmp)))
            (is (not (proc/process-alive? pid)))
            (finally (proc/stop-process! pid)))))
      (finally (fs/delete-tree tmp)))))

;; ---------------------------------------------------------------------------
;; A runtime's down is committed before any of its services is stopped [service-launch-unawaited]
;; ---------------------------------------------------------------------------

(defn- stop-with-down
  "Stop a runtime running one :repl service — its saved state `saved` — with the job port's down
   answering `down`: the events, in order — :down, then :stopped once its process was stopped —
   and what was thrown."
  [saved down]
  (let [tmp    (fs/create-temp-dir)
        events (atom [])]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))
                    core/log-step (constantly nil)
                    engine/resolve-instance-id (constantly "p--s")
                    state/read-session (constantly {:project-dir (str tmp) :name "s" :project-name "p"
                                                    :instance-id "p--s"
                                                    :service-defs fake-services
                                                    :service-states {:repl saved}})
                    state/delete-session! (fn [_] nil)
                    state/remove-from-registry! (fn [_] nil)
                    launcher/remove-artifacts! (fn [& _] nil)
                    proc/stop-process! (fn [_] (swap! events conj :stopped))]
        (binding [service-job/*port* {:session-key (fn [p i] (str "session:" p "/" i))
                                      :down (fn [o] (swap! events conj [:down (:session o)]) down)}]
          (let [thrown (try (with-out-str (engine/stop-session! (str tmp))) nil
                            (catch clojure.lang.ExceptionInfo e (ex-data e)))]
            {:events @events :thrown thrown})))
      (finally (fs/delete-tree tmp)))))

(deftest a-runtime-s-down-is-committed-before-its-services-stop
  (let [{:keys [events thrown]}
        (stop-with-down {:pid 999999 :job {:job "service-repl-1"}} {:answer :committed})]
    (is (nil? thrown))
    (is (= [:down "session:p/p--s"] (first events))
        "the Session's down is committed first, so the reaper reads the end as its down")))

(deftest a-runtime-whose-down-is-not-committed-stops-none-of-its-service-jobs
  (let [{:keys [events thrown]}
        (stop-with-down {:pid (.pid (java.lang.ProcessHandle/current)) :job {:job "service-repl-1"}}
                        {:answer :unreachable :cause "the core did not answer"})]
    (is (= :down-not-committed (:reason thrown)))
    (is (not-any? #{:stopped} events) "nothing is stopped"))
  (testing "nor one whose start left the pid file of a service it saved no state for"
    (let [pf (str (fs/create-temp-file))]
      (try
        (with-redefs [state/pid-file (fn [_ _] pf)]
          (let [{:keys [events thrown]} (stop-with-down {:pid 999999}
                                                        {:answer :unreachable :cause "the core did not answer"})]
            (is (= :down-not-committed (:reason thrown)))
            (is (not-any? #{:stopped} events))))
        (finally (fs/delete-if-exists pf)))))
  (testing "nor one whose on-demand start left only its front's pid file"
    (let [pf (str (fs/create-temp-file))]
      (try
        (with-redefs [state/pid-file (fn [_ n] (if (= "repl-front" (name n)) pf (str pf "-none")))]
          (let [{:keys [events thrown]} (stop-with-down {:pid 999999}
                                                        {:answer :unreachable :cause "the core did not answer"})]
            (is (= :down-not-committed (:reason thrown)))
            (is (not-any? #{:stopped} events))))
        (finally (fs/delete-if-exists pf)))))
  (testing "a runtime running no service Job stops whatever the core answers"
    (let [{:keys [thrown]} (stop-with-down {:pid 999999} {:answer :core-refused :reason :not-a-session})]
      (is (nil? thrown)))))

;; ---------------------------------------------------------------------------
;; One runtime per key: sessions join it, and it stops with its last member
;; ---------------------------------------------------------------------------

(deftest an-instance-id-is-the-whole-key
  (is (= "p--ws-1" (engine/instance-id-for-key "p" "ws-1")))
  (is (= "p--feat~x" (engine/instance-id-for-key "p" "feat/x"))
      "a slashed key keeps its whole name, as one path segment")
  (is (not= (engine/instance-id-for-key "p" "a/x") (engine/instance-id-for-key "p" "b/x"))
      "two sessions that share a leaf do not share a runtime"))

(defn- with-runtime-home
  "Run `f` against a temp nido home holding a live runtime `p--ws-1` that the session `a` in
   worktree `wt-a` started; `f` gets the two worktree paths."
  [f]
  (let [tmp  (fs/create-temp-dir)
        wt-a (str (fs/path tmp "worktrees" "a"))
        wt-b (str (fs/path tmp "worktrees" "b"))]
    (try
      (with-redefs [core/nido-home               (constantly (str tmp))
                    engine/resolve-project-name  (constantly "p")
                    engine/load-session-edn      (constantly {:services []})
                    proc/process-alive?          (constantly true)
                    launcher/write-artifacts!    (fn [& _] nil)
                    launcher/remove-artifacts!   (fn [& _] nil)
                    eval-svc/start-app!          (fn [& _] true)]
        (fs/create-dirs wt-a)
        (fs/create-dirs wt-b)
        (state/write-session! "p--ws-1" {:project-dir wt-a :project-name "p" :instance-id "p--ws-1"
                                         :runtime-key "ws-1" :name "a" :members {wt-a "a"}
                                         :service-defs [] :service-states {:repl {:pid 1}}
                                         :context {:session {:instance-id "p--ws-1" :name "a"}}})
        (state/upsert-registry! wt-a {:instance-id "p--ws-1" :runtime-key "ws-1" :session-name "a"})
        (f wt-a wt-b))
      (finally (fs/delete-tree tmp)))))

(deftest a-start-killed-before-it-registered-is-stopped-on-its-own-runtime
  ;; A synchronous first start is killed after a service took something on the runtime's behalf
  ;; (a shared-cluster claim) and before the session was registered: no rollback runs, no
  ;; session.edn is written. Its stop must still reach that service under the runtime's id.
  (with-runtime-home
    (fn [_ _]
      (let [wt-c    (str (fs/path (core/nido-home) "worktrees" "c"))
            stopped (atom [])
            svcs    {:services [{:type :postgresql :name :pg}]}]
        (fs/create-dirs wt-c)
        (with-redefs [engine/load-session-edn (constantly svcs)
                      engine/read-session-edn (constantly svcs)
                      service/start-service!  (fn [& _] (throw (Error. "killed")))
                      service/stop-recorded!  (fn [_ id] (swap! stopped conj id))]
          (is (thrown? Error (engine/start-session! wt-c {:runtime-key "ws-9" :session-name "c"})))
          (with-out-str (engine/stop-session! wt-c)))
        (is (= ["p--ws-9"] @stopped))
        (is (nil? (get (state/read-registry) wt-c)) "the stop removes the placeholder")))))

(deftest a-stop-over-older-saved-state-still-stops-the-runtimes-record
  ;; A restart of a runtime nido started before admission existed is killed after the new start
  ;; took a claim and before it wrote its state: the saved state is the older one, naming no
  ;; :instance-id. The stop must still reach that service's record under the runtime's own id.
  (with-runtime-home
    (fn [wt-a _]
      (let [recorded (atom [])]
        (state/write-session! "p--ws-1"
                              (assoc (state/read-session "p--ws-1")
                                     :service-defs [{:type :postgresql :name :pg}]
                                     :service-states {:pg {:mode :shared :project-name "p"}}))
        (with-redefs [service/stop-service!  (fn [& _] nil)
                      service/stop-recorded! (fn [_ id] (swap! recorded conj id))]
          (with-out-str (engine/stop-session! wt-a)))
        (is (= ["p--ws-1"] @recorded))))))

(deftest a-stop-reaches-the-record-of-a-service-the-runtime-never-saved
  ;; A runtime that ran no :postgresql (a conductor's) is restarted for a joiner that asks for one,
  ;; and killed after the new start took a claim and before it wrote its state: the saved state
  ;; declares no :postgresql at all. The stop must still reach its record under the runtime's id.
  (with-runtime-home
    (fn [wt-a _]
      (let [recorded (atom [])]
        (with-redefs [engine/read-session-edn (constantly {:services [{:type :postgresql :name :pg}]})
                      service/stop-recorded!  (fn [d id] (swap! recorded conj [(:name d) id]))]
          (with-out-str (engine/stop-session! wt-a)))
        (is (= [[:pg "p--ws-1"]] @recorded))))))

(deftest a-stop-releases-the-runtimes-claim-whatever-its-definitions-name
  ;; A restart for a joiner took a claim and was killed before saving state, and :postgresql has
  ;; since left the project's session.edn: neither the saved nor the declared definitions name
  ;; it. The claim is the runtime's, and its stop still releases it.
  (with-runtime-home
    (fn [wt-a _]
      (let [released (atom [])]
        (with-redefs [engine/read-session-edn       (constantly {:services []})
                      shared-pg/release-claims-of!  (fn [id] (swap! released conj id))]
          (with-out-str (engine/stop-session! wt-a)))
        (is (= ["p--ws-1"] @released))))))

(deftest an-older-saved-pid-the-pid-file-names-is-stopped-only-through-the-files-check
  ;; State saved before a :process service's state named its pid file: the pid it holds is the one
  ;; the instance's pid file names, and whose process that is now cannot be told.
  (with-runtime-home
    (fn [wt-a _]
      (let [svc      {:type :process :name :repl}
            pid-file (state/pid-file "p--ws-1" :repl)
            stopped  (atom [])]
        (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                               :service-defs [svc] :service-states {:repl {:pid 4242}}))
        (fs/create-dirs (fs/parent pid-file))
        (spit pid-file "4242")
        (with-redefs [engine/read-session-edn      (constantly {:services [svc]})
                      service-job/commit-down!     (constantly {:answer :committed})
                      process-svc/recorded-owner   (constantly :unknown)
                      proc/stop-process!           (fn [p] (swap! stopped conj p) :killed)
                      shared-pg/release-claims-of! (fn [_] nil)]
          (let [said (with-out-str (engine/stop-session! wt-a))]
            (is (empty? @stopped) "nothing is signalled")
            (is (= "4242" (slurp pid-file)) "its pid file is kept")
            (is (str/includes? said "Cannot tell whether pid 4242") "and the failure is reported")))))))

(deftest unsaved-services-stop-in-reverse-start-order-and-the-claim-goes-last
  ;; An interrupted start saved no definitions: what it left is the project's services, which stop
  ;; JVM first, then the :postgresql whose claim the JVM's connections drew on, then the claim.
  (with-runtime-home
    (fn [wt-a _]
      (let [order (atom [])]
        (with-redefs [engine/read-session-edn      (constantly {:services [{:type :postgresql :name :pg}
                                                                           {:type :process :name :repl}]})
                      service/stop-recorded!       (fn [d _] (swap! order conj (:name d)))
                      shared-pg/release-claims-of! (fn [_] (swap! order conj :claim))]
          (with-out-str (engine/stop-session! wt-a)))
        (is (= [:repl :pg :claim] @order))))))

(deftest a-start-that-throws-leaves-no-placeholder
  (with-runtime-home
    (fn [_ _]
      (let [wt-c (str (fs/path (core/nido-home) "worktrees" "c"))]
        (fs/create-dirs wt-c)
        (with-redefs [engine/load-session-edn (constantly {:services [{:type :postgresql :name :pg}]})
                      service/start-service!  (fn [& _] (throw (ex-info "failed" {})))]
          (is (thrown? Exception
                       (with-out-str (engine/start-session! wt-c {:runtime-key "ws-9" :session-name "c"})))))
        (is (nil? (get (state/read-registry) wt-c)))))))

(deftest a-start-whose-record-cannot-be-written-rolls-back-what-it-started
  (with-runtime-home
    (fn [_ _]
      (let [wt-c    (str (fs/path (core/nido-home) "worktrees" "c"))
            stopped (atom [])]
        (fs/create-dirs wt-c)
        (with-redefs [engine/load-session-edn (constantly {:services [{:type :postgresql :name :pg}
                                                                      {:type :process :name :repl}]})
                      service/start-service!  (fn [d & _] {:state {:for (:name d)} :context {}})
                      service/stop-service!   (fn [d s] (swap! stopped conj [(:name d) (:for s)]))
                      state/write-session!    (fn [& _] (throw (ex-info "disk full" {})))]
          (is (thrown-with-msg? Exception #"disk full"
                                (with-out-str (engine/start-session! wt-c {:runtime-key "ws-9" :session-name "c"})))))
        (is (= [[:repl :repl] [:pg :pg]] @stopped)
            "with no record to find them by, what started is stopped, last first")))))

(deftest a-second-session-joins-the-live-runtime
  (with-runtime-home
    (fn [wt-a wt-b]
      (let [started (atom 0)]
        (with-redefs [service/start-service! (fn [& _] (swap! started inc) {:state {} :context {}})]
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"}))
        (is (zero? @started) "joining provisions nothing")
        (is (= {wt-a "a" wt-b "b"} (:members (state/read-session "p--ws-1"))))
        (is (= "p--ws-1" (engine/resolve-instance-id wt-b)))
        (is (= ["a" "b"] (sort (engine/sessions-on "p--ws-1"))))))))

(deftest a-join-keeps-a-jvm-pid-cleared-while-it-ran
  ;; An on-demand front writes the record from outside the runtime's lock: a JVM it settled as
  ;; stopped while the join ran stays stopped in the record and in the joiner's entry.
  (with-runtime-home
    (fn [_ wt-b]
      (state/write-session! "p--ws-1" (-> (state/read-session "p--ws-1")
                                          (assoc-in [:context :repl :pid] 4242)
                                          (assoc-in [:service-states :repl :jvm-pid] 4242)))
      (let [sync @#'engine/sync-checkout!]
        (with-redefs [engine/sync-checkout! (fn [& args]
                                              (state/update-session! "p--ws-1"
                                                                     #(-> %
                                                                          (assoc-in [:context :repl :pid] nil)
                                                                          (assoc-in [:service-states :repl :jvm-pid] nil)))
                                              (apply sync args))]
          (with-out-str (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"}))))
      (let [rt (state/read-session "p--ws-1")]
        (is (contains? (:members rt) wt-b) "the joiner is recorded")
        (is (nil? (get-in rt [:context :repl :pid])) "the cleared pid is not written back")
        (is (nil? (get-in rt [:service-states :repl :jvm-pid]))))
      (is (nil? (:repl-pid (get (state/read-registry) wt-b)))
          "the joiner's entry charges no JVM that has stopped"))))

(deftest leaving-a-shared-runtime-stops-nothing
  (with-runtime-home
    (fn [wt-a wt-b]
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
      (let [stopped (atom 0)]
        (with-redefs [service/stop-service! (fn [& _] (swap! stopped inc))]
          (engine/stop-session! wt-a)
          (is (zero? @stopped) "b is still on it")
          (is (= {wt-b "b"} (:members (state/read-session "p--ws-1"))))
          (is (nil? (engine/resolve-instance-id wt-a)))
          (engine/stop-session! wt-b)
          (is (nil? (state/read-session "p--ws-1")) "the last member takes the runtime down"))))))

(deftest the-last-member-asking-for-services-takes-them-down-when-it-leaves
  ;; A conductor asks for no services; a person's session leaving must not leave its JVM running
  ;; for the conductor alone.
  (with-runtime-home
    (fn [wt-a wt-b]
      (let [repl {:type :process :name :repl}
            rt   (state/read-session "p--ws-1")]
        (state/write-session! "p--ws-1" (assoc rt :service-defs [repl]))
        (engine/write-profile-for-session! "p" "a" {:services :all :worktree {:strategy :git-worktree}})
        (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                     :profile {:services [] :worktree {:strategy :git-worktree}}})
        (let [stopped (atom [])]
          (with-redefs [service/stop-service! (fn [d _] (swap! stopped conj (:name d)))]
            (engine/stop-session! wt-a))
          (is (= [:repl] @stopped) "a was the last member asking for the repl")
          (let [left (state/read-session "p--ws-1")]
            (is (= {wt-b "b"} (:members left)) "b stays on the runtime")
            (is (empty? (:service-defs left)) "which now runs nothing")
            (is (= "p--ws-1" (engine/resolve-instance-id wt-b)))))))))

(deftest a-joiner-is-rendered-a-test-database-of-its-own
  (with-runtime-home
    (fn [wt-a wt-b]
      (let [defs [{:type :test-pg :name :test-pg :db-stem "t"}
                  {:type :config-file :name :local-edn :path "local.edn"
                   :template {:test-db "{{test-pg.db-name}}" :repl "{{repl.port}}"}}]
            rt   (state/read-session "p--ws-1")
            keys (atom [])]
        (state/write-session! "p--ws-1" (assoc rt :service-defs defs
                                               :service-states {:test-pg {} :local-edn {} :repl {:pid 1}}
                                               :context (assoc (:context rt)
                                                               :test-pg {:db-name "t_runtime"}
                                                               :repl {:port 7})))
        (with-redefs [test-pg/member-context (fn [_ _ own] (swap! keys conj own) {:db-name (str "t_" own)})]
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"}))
        (is (= ["p--b"] @keys) "keyed by the joining session, not the runtime")
        (is (= {:test-db "t_p--b" :repl 7} (edn/read-string (slurp (str (fs/path wt-b "local.edn")))))
            "its own test database beside the runtime's ports")
        (is (not (fs/exists? (str (fs/path wt-a "local.edn"))))
            "the worktree the runtime runs out of is its services' to render")
        (engine/stop-session! wt-b)
        (is (not (fs/exists? (str (fs/path wt-b "local.edn")))) "leaving restores what was there")
        (is (nil? (get-in (state/read-session "p--ws-1") [:member-states wt-b])))))))

(deftest a-session-on-another-runtime-leaves-it-first
  (with-runtime-home
    (fn [wt-a _]
      (with-redefs [service/start-service! (fn [& _] {:state {} :context {}})]
        (engine/start-session! wt-a {:runtime-key "ws-2" :session-name "a"}))
      (is (nil? (state/read-session "p--ws-1")) "a was its only member")
      (is (= "p--ws-2" (engine/resolve-instance-id wt-a)))
      (is (= "ws-2" (engine/runtime-key-of wt-a))))))

(deftest a-worktree-with-no-key-is-refused
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home              (constantly (str tmp))
                    engine/resolve-project-name (constantly "p")
                    engine/load-session-edn     (constantly {:services []})]
        (is (thrown-with-msg? Exception #"No runtime key"
                              (engine/start-session! (str (fs/path tmp "wt")) {:session-name "x"}))))
      (finally (fs/delete-tree tmp)))))

(deftest recovering-a-dead-runtime-keeps-every-member
  (with-runtime-home
    (fn [wt-a wt-b]
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
      (let [briefed (atom [])]
        (with-redefs [proc/process-alive?       (constantly false)
                      launcher/write-artifacts! (fn [ctx & _] (swap! briefed conj (get-in ctx [:session :name])))]
          (engine/start-session! wt-a {:runtime-key "ws-1" :session-name "a"}))
        (is (= {wt-a "a" wt-b "b"} (:members (state/read-session "p--ws-1")))
            "b is still on the runtime a restarted")
        (is (= "p--ws-1" (engine/resolve-instance-id wt-b)))
        (is (= ["a" "b"] (sort @briefed)) "b is briefed with the recovered runtime too")
        (let [stopped (atom 0)]
          (with-redefs [service/stop-service! (fn [& _] (swap! stopped inc))]
            (engine/stop-session! wt-a))
          (is (zero? @stopped) "a leaving does not stop the runtime b is on"))))))

(deftest leaving-another-runtime-keeps-the-run-link
  (with-runtime-home
    (fn [wt-a _]
      (let [home    (state/session-home-dir "p" "a")
            run-dir (str (fs/create-dirs (fs/path (fs/parent home) "run-1")))
            written (atom ::none)]
        (fs/create-dirs home)
        (fs/create-sym-link (fs/path home "run-link") run-dir)
        (with-redefs [service/start-service!     (fn [& _] {:state {} :context {}})
                      launcher/remove-artifacts! (fn [& _] (fs/delete-tree home))
                      launcher/write-artifacts!  (fn [_ _ rd] (reset! written rd))]
          (engine/start-session! wt-a {:runtime-key "ws-2" :session-name "a"}))
        (is (= run-dir @written)
            "the home's run link is written back on the runtime the session moved to")))))

(deftest a-joining-session-keeps-its-own-profile-and-setup
  (with-runtime-home
    (fn [wt-a wt-b]
      (let [full  {:services :all :worktree {:strategy :git-worktree}}
            lite  {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}
            setup (atom [])]
        (engine/write-profile-for-session! "p" "a" full)
        (with-redefs [engine/load-session-edn (constantly {:services [] :setup [{:type :probe}]})
                      engine/run-setup-step!  (fn [_ dir] (swap! setup conj dir))]
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b" :profile lite}))
        (is (= [wt-b] @setup) "the joiner's own working copy is set up")
        (is (= lite (engine/read-profile-for-session "p" "b")) "the joiner keeps its own profile")
        (is (= full (engine/read-profile-for-session "p" "a")) "and leaves the starter's alone")))))

(deftest a-profile-kept-before-sessions-had-their-own-is-still-read
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (let [p {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}]
          (fs/create-dirs (state/instance-state-dir "p--old"))
          (spit (str (fs/path (state/instance-state-dir "p--old") "profile.edn")) (pr-str p))
          (is (= p (engine/read-profile-for-session "p" "old"))
              "a lite session restarted onto its workstream does not come back full")
          (fs/delete-tree (state/instance-state-dir "p--old"))
          (is (= p (engine/read-profile-for-session "p" "old"))
              "the profile outlives the runtime directory it was kept in, once reclaim takes it")))
      (finally (fs/delete-tree tmp)))))

(deftest a-slash-named-sessions-old-profile-is-read-under-its-worktree-leaf
  ;; Before runtimes were keyed by session, `feat/x`'s worktree leaf `x` keyed its state.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-home (constantly (str tmp))]
        (let [p {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}]
          (fs/create-dirs (state/instance-state-dir "p--x"))
          (spit (str (fs/path (state/instance-state-dir "p--x") "profile.edn")) (pr-str p))
          (is (= p (engine/read-profile-for-session "p" "feat/x"))
              "a lite session named with a slash does not come back full")
          (is (fs/exists? (state/session-profile-path "p" "feat/x")) "and is copied to its own key")))
      (finally (fs/delete-tree tmp)))))

(deftest starting-a-member-again-keeps-its-recorded-profile
  (with-runtime-home
    (fn [_ wt-b]
      (let [lite {:services [] :worktree {:strategy :symlink :target "/tmp/x"}}
            full {:services :all :worktree {:strategy :git-worktree}}]
        (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b" :profile lite})
        (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b" :profile full})
        (is (= lite (engine/read-profile-for-session "p" "b"))
            "an idempotent start with a defaulted profile does not rewrite how b's working copy was made")))))

(deftest recovering-a-runtime-provides-what-every-member-asks-for
  (with-runtime-home
    (fn [wt-a wt-b]
      (engine/write-profile-for-session! "p" "a" {:services :all :worktree {:strategy :git-worktree}})
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                   :profile {:services [] :worktree {:strategy :symlink :target "/x"}}})
      (let [started (atom [])]
        (with-redefs [proc/process-alive?     (constantly false)
                      engine/load-session-edn (constantly {:services fake-services})
                      service/start-service!  (fn [svc & _] (swap! started conj (:name svc))
                                                {:state {:pid 1} :context {}})]
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                       :profile {:services [] :worktree {:strategy :symlink :target "/x"}}}))
        (is (= [:pg :repl :app] @started)
            "b restarting the dead runtime brings back the services a, still on it, needs")))))

(deftest a-worktree-backing-a-runtime-others-are-on-is-named
  (with-runtime-home
    (fn [wt-a wt-b]
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
      (is (= ["b"] (engine/sessions-backed-by wt-a nil)) "a started the runtime b is on")
      (engine/stop-session! wt-a)
      (is (= ["b"] (engine/sessions-backed-by wt-a nil)) "and it still runs out of a's worktree after a leaves")
      (is (empty? (engine/sessions-backed-by wt-b nil)) "b's own worktree backs nothing"))))

(deftest a-worktree-backing-a-runtime-others-are-on-starts-no-other-runtime
  ;; Moving a to a fresh runtime would start it in the worktree the first one still runs out of
  ;; for b, so the two would overwrite and delete each other's generated config and port file.
  (with-runtime-home
    (fn [wt-a wt-b]
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
      (let [started (atom 0)]
        (with-redefs [service/start-service! (fn [& _] (swap! started inc) {:state {} :context {}})]
          (is (= :runtime-backed
                 (try (engine/start-session! wt-a {:runtime-key "ws-2" :session-name "a"}) nil
                      (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
        (is (zero? @started) "nothing is provisioned in a's worktree")
        (is (nil? (state/read-session "p--ws-2")))
        (is (= #{"a" "b"} (set (engine/sessions-on "p--ws-1"))) "refused before a left anything"))
      (engine/stop-session! wt-b)
      (with-redefs [service/start-service! (fn [& _] {:state {} :context {}})]
        (engine/start-session! wt-a {:runtime-key "ws-2" :session-name "a"})
        (is (= ["a"] (engine/sessions-on "p--ws-2")) "with nobody else on it, a moves")))))

(deftest a-stopped-session-keeps-no-key-of-its-own
  ;; Which workstream holds a session is nido's to say each time, and can change while it is down:
  ;; once stopped, a start that names no key brings it up on its own runtime, never on one a key
  ;; kept from an earlier start names.
  (with-runtime-home
    (fn [_ wt-b]
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
      (engine/stop-session! wt-b)
      (with-redefs [lifecycle/resolve-project (constantly ["p" {:directory "/nonexistent"}])]
        (is (= "b" (:runtime-key (#'lifecycle/with-context "b" {:project "p" :path wt-b}))))))))

(deftest a-joiner-asking-for-a-missing-service-restarts-the-runtime-under-the-union
  ;; a's runtime runs only its repl; b asks for everything. The runtime is not grown by the
  ;; services it lacks: it is stopped whole and started cold under a's and b's union, out of the
  ;; worktree it ran out of, and both are told what it came up on.
  (with-runtime-home
    (fn [wt-a wt-b]
      (engine/write-profile-for-session! "p" "a" {:services [:process] :worktree {:strategy :git-worktree}})
      (let [calls   (atom [])
            briefed (atom [])]
        (with-redefs [engine/load-session-edn   (constantly {:services fake-services})
                      service/stop-service!     (fn [d _] (swap! calls conj [:stop (:name d)]))
                      service/start-service!    (fn [svc & _] (swap! calls conj [:start (:name svc)])
                                                  {:state {:pid 2} :context {:port 1}})
                      launcher/write-artifacts! (fn [ctx & _] (swap! briefed conj (get-in ctx [:session :name])))]
          (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                 :service-defs [{:type :process :name :repl}]))
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                       :profile {:services :all :worktree {:strategy :git-worktree}}}))
        (is (= [[:stop :repl] [:start :pg] [:start :repl] [:start :app]] @calls)
            "the running repl is stopped and everything the union asks for started from nothing")
        (let [rt (state/read-session "p--ws-1")]
          (is (= {wt-a "a" wt-b "b"} (:members rt)) "every member stays on it")
          (is (= wt-a (:project-dir rt)) "out of the worktree it ran out of")
          (is (= #{:repl :pg :app} (set (keys (:service-states rt))))))
        (is (= #{"a" "b"} (set @briefed)) "a is told what the runtime came up on")))))

(deftest a-restarting-join-starts-the-runtime-under-a-session-start-lease
  ;; The cold restart a join makes is a full bring-up, and it is admitted like any other.
  (with-runtime-home
    (fn [_ wt-b]
      (let [held    (atom nil)
            starts  (atom [])]
        (with-redefs [engine/load-session-edn (constantly {:services fake-services})
                      admission/admit!        (fn [kind & _] (reset! held kind) {:id "l" :kind kind})
                      admission/release!      (fn [_] (reset! held nil))
                      service/stop-service!   (fn [& _] nil)
                      service/start-service!  (fn [svc & _] (swap! starts conj [(:name svc) @held])
                                                {:state {:pid 2} :context {:port 1}})
                      launcher/write-artifacts! (fn [& _] nil)]
          (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                 :service-defs [{:type :process :name :repl}]))
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                       :profile {:services :all :worktree {:strategy :git-worktree}}}))
        (is (= [[:pg :session-start] [:repl :session-start] [:app :session-start]] @starts)
            "every service the restart starts, starts under the lease")
        (is (nil? @held) "and the lease is released once it is done")))))

(deftest a-joiner-asking-for-nothing-new-provisions-nothing
  (with-runtime-home
    (fn [_ wt-b]
      (let [calls (atom 0)]
        (with-redefs [service/stop-service!  (fn [& _] (swap! calls inc))
                      service/start-service! (fn [& _] (swap! calls inc) {:state {} :context {}})]
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                       :profile {:services [] :worktree {:strategy :git-worktree}}}))
        (is (zero? @calls) "nothing is stopped or started")))))

;; ---------------------------------------------------------------------------
;; A runtime in its shutdown hooks is waited out, not joined
;; ---------------------------------------------------------------------------

(defn- with-deaf-runtime
  "Run `f` in `with-runtime-home` with the runtime's repl recorded as having listened on a port
   that is now closed — a JVM in its shutdown hooks. `alive?` answers whether its pid still runs."
  [alive? f]
  (with-runtime-home
    (fn [wt-a wt-b]
      (state/write-session! "p--ws-1" (assoc-in (state/read-session "p--ws-1")
                                                [:service-states :repl] {:pid 1 :port 59999}))
      (with-redefs [proc/process-alive? (fn [_] (alive?))
                    proc/tcp-open?      (constantly false)]
        (f wt-a wt-b)))))

(deftest up-starts-fresh-once-an-exiting-jvm-has-gone
  ;; The failure: up ran 11s into the repl JVM's shutdown, read its still-live pid as a live
  ;; runtime, joined it, and the app start threw "nREPL is not listening" on the closed port.
  (let [polls (atom 0)]
    (with-deaf-runtime #(< (swap! polls inc) 4)
      (fn [_ wt-b]
        (let [started (atom 0)
              app     (atom 0)]
          (with-redefs [service/start-service! (fn [& _] (swap! started inc) {:state {} :context {}})
                        eval-svc/start-app!    (fn [& _] (swap! app inc) true)]
            (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"}))
          (is (zero? @app) "the exiting JVM is not joined, so no app start is aimed at it")
          (is (= {(str wt-b) "b"} (select-keys (:members (state/read-session "p--ws-1")) [(str wt-b)]))
              "b is on the runtime, started fresh")
          (is (<= 4 @polls) "up waited for the pid to go before deciding"))))))

(deftest up-refuses-a-runtime-whose-deaf-process-never-exits
  (with-deaf-runtime (constantly true)
    (fn [_ wt-b]
      (with-redefs [engine/exiting-grace-ms 0]
        (let [e (try (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"}) nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :process-wedged (:reason (ex-data e))))
          (is (= [1] (:pids (ex-data e))))
          (is (not (contains? (:members (state/read-session "p--ws-1")) (str wt-b)))
              "the wedged runtime is not joined"))))))

(deftest a-process-that-never-recorded-a-port-is-not-waited-on
  (with-runtime-home
    (fn [_ wt-b]
      (with-redefs [proc/tcp-open?          (constantly false)
                    engine/exiting-grace-ms 0]
        (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
        (is (contains? (:members (state/read-session "p--ws-1")) wt-b)
            "the live runtime is joined as before")))))

;; ---------------------------------------------------------------------------
;; A runtime of jj workspaces runs out of a checkout of its own
;; ---------------------------------------------------------------------------

(defn- with-checkout-stubs
  "Run `f` with every worktree a jj workspace and the checkout's refresh recorded in `refreshes`
   (the members each was asked for) — or throwing a conflict when `conflict?` holds."
  [refreshes conflict? f]
  (with-redefs [checkout/jj-workspace? (constantly true)
                checkout/refresh!      (fn [id members & _]
                                         (when @conflict?
                                           (throw (ex-info "conflict" {:reason :checkout-conflict
                                                                       :paths ["x"]})))
                                         (swap! refreshes conj (set (vals members)))
                                         (str "/state/" id "/checkout"))
                checkout/examine!      (fn [_ _ _]
                                         (when @conflict?
                                           (throw (ex-info "conflict" {:reason :checkout-conflict
                                                                       :paths ["x"]})))
                                         "candidate")
                checkout/remove!       (fn [id _] (swap! refreshes conj [:removed id]) nil)
                checkout/git-dir       (constantly "/src/.git")
                ;; No repository stands behind these worktrees, so main has no commit to read.
                shared-pg/main-commit  (constantly "main")]
    (f)))

(deftest a-runtime-of-jj-workspaces-runs-out-of-its-own-checkout
  (let [tmp (fs/create-temp-dir)
        wt  (str (fs/path tmp "wt"))
        refreshes (atom [])]
    (try
      (with-redefs [core/nido-home              (constantly (str tmp))
                    engine/resolve-project-name (constantly "p")
                    engine/load-session-edn     (constantly {:services []})
                    launcher/write-artifacts!   (fn [& _] nil)
                    launcher/remove-artifacts!  (fn [& _] nil)
                    service/start-service!      (fn [& _] {:state {} :context {}})]
        (with-checkout-stubs refreshes (atom false)
          (fn []
            (engine/start-session! wt {:runtime-key "ws-9" :session-name "s"})
            (let [rt (state/read-session "p--ws-9")]
              (is (= "/state/p--ws-9/checkout" (:project-dir rt) (:checkout rt))
                  "the JVM runs out of the checkout, not the worktree")
              (is (= {wt "s"} (:members rt))))
            (is (= "/state/p--ws-9/checkout" (engine/sync-runtime! wt)))
            (engine/stop-session! wt)
            (is (= [:removed "p--ws-9"] (last @refreshes)) "the last stop removes the checkout"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-conflicting-checkout-refuses-a-restarting-join-before-anything-stops
  (with-runtime-home
    (fn [wt-a wt-b]
      (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1") :checkout "/co" :project-dir "/co"))
      (engine/write-profile-for-session! "p" "a" {:services [] :worktree {:strategy :git-worktree}})
      (let [stopped (atom 0)]
        (with-checkout-stubs (atom []) (atom true)
          (fn []
            (with-redefs [engine/load-session-edn (constantly {:services fake-services})
                          service/stop-service!   (fn [& _] (swap! stopped inc))]
              (is (= :checkout-conflict
                     (try (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                                       :profile {:services :all :worktree {:strategy :git-worktree}}})
                          nil
                          (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))))
        (is (zero? @stopped) "the runtime keeps running what it ran")
        (is (= {wt-a "a"} (:members (state/read-session "p--ws-1"))))))))

(deftest a-join-and-a-leave-bring-the-checkout-up-to-date
  (with-runtime-home
    (fn [wt-a wt-b]
      (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1") :checkout "/co" :project-dir "/co"))
      (let [refreshes (atom [])
            conflict? (atom false)]
        (with-checkout-stubs refreshes conflict?
          (fn []
            (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
            (is (= [#{"a" "b"}] @refreshes) "b's working copy is merged in as it joins")
            (reset! conflict? true)
            (engine/stop-session! wt-b)
            (is (= {wt-a "a"} (:members (state/read-session "p--ws-1")))
                "a conflict while leaving keeps the old checkout and still lets b go")
            (reset! conflict? false)
            (is (thrown? clojure.lang.ExceptionInfo
                         (do (reset! conflict? true) (engine/sync-runtime! wt-a)))
                "a sync that conflicts is refused")))))))

(deftest a-member-asking-for-no-services-stays-out-of-the-checkout
  ;; A conductor on main beside a session on an older base conflicted in the merge, and every sync
  ;; was refused: the session's edits stopped reaching its own JVM.
  (with-runtime-home
    (fn [wt-a wt-b]
      (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                             :checkout "/co" :project-dir "/co"
                                             :service-defs [{:type :process :name :repl}]))
      (let [refreshes (atom [])]
        (with-checkout-stubs refreshes (atom false)
          (fn []
            (with-redefs [service/stop-service! (fn [& _] nil)]
              (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                           :profile {:services [] :worktree {:strategy :git-worktree}}})
              (is (= [#{"a"}] @refreshes) "b joins without its working copy merged in")
              (engine/sync-runtime! wt-a)
              (is (= #{"a"} (last @refreshes)) "nor does a sync merge it")
              (engine/stop-session! wt-a)
              (is (= [:removed "p--ws-1"] (last @refreshes))
                  "a runtime left serving no member's code drops its checkout")
              (is (= {wt-b "b"} (:members (state/read-session "p--ws-1")))))))))))

(deftest joining-a-runtime-recorded-before-members-keeps-its-starter
  ;; A runtime written before runtimes recorded :members has one member, the session that
  ;; started it; a joiner is added beside it, so the starter leaving stops nothing.
  (with-runtime-home
    (fn [wt-a wt-b]
      (state/write-session! "p--ws-1" (dissoc (state/read-session "p--ws-1") :members))
      (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"})
      (is (= {wt-a "a" wt-b "b"} (:members (state/read-session "p--ws-1"))))
      (let [stopped (atom 0)]
        (with-redefs [service/stop-service! (fn [& _] (swap! stopped inc))]
          (engine/stop-session! wt-b)
          (is (zero? @stopped) "a is still on it")
          (is (= {wt-a "a"} (:members (state/read-session "p--ws-1")))))))))

(deftest a-live-runtime-of-jj-workspaces-is-moved-onto-a-checkout-of-its-own
  ;; Started before runtimes of jj workspaces ran out of a checkout: it runs out of a's worktree.
  ;; The next session to come up on it restarts it onto one, every member kept.
  (with-runtime-home
    (fn [wt-a wt-b]
      (is (true? (with-redefs [checkout/jj-workspace? (constantly true)]
                   (engine/owes-checkout? (state/read-session "p--ws-1"))))
          "every member a jj workspace, and no checkout")
      (let [refreshes (atom [])
            stopped   (atom 0)]
        (with-checkout-stubs refreshes (atom false)
          (fn []
            (with-redefs [service/stop-service!  (fn [& _] (swap! stopped inc))
                          service/start-service! (fn [& _] {:state {} :context {}})]
              (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"}))
            (let [rt (state/read-session "p--ws-1")]
              (is (= "/state/p--ws-1/checkout" (:checkout rt) (:project-dir rt)))
              (is (= {wt-a "a" wt-b "b"} (:members rt)))
              (is (false? (engine/owes-checkout? rt))))))))))

(deftest a-departure-that-restarts-the-runtime-is-admitted-before-it-starts-leaving
  ;; The last session that wanted services leaves a runtime the others still use: the restart for
  ;; them is a start. Its verb sees that before its locks (`departure-restarts?`) and takes the
  ;; lease there, so the departure runs once, under it, and nothing waits under the locks. Nothing
  ;; stops before it is admitted, and it leaves only once the stop was not refused.
  (with-runtime-home
    (fn [wt-a wt-b]
      (let [events (atom [])]
        (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                               :members {wt-a "a" wt-b "b"}
                                               :service-defs [{:type :process :name :repl}]))
        (with-redefs-fn {#'engine/runtime-services (constantly [])
                         #'engine/unrender-member! (fn [& _] (swap! events conj :depart))
                         #'engine/sync-checkout!   (constantly nil)
                         #'engine/stop-services!   (fn [& _] (swap! events conj :stop))
                         #'engine/start-services!  (fn [& _]
                                                     (admission/with-lease
                                                      :session-start {} #(swap! events conj :start))
                                                     {})
                         #'admission/admit!        (fn [kind _] (swap! events conj :admit) {:id "l" :kind kind})
                         #'admission/release!      (constantly nil)}
          (fn []
            (is (engine/departure-restarts? wt-a) "the departure is seen to restart before any lock")
            (admission/with-lease :session-start {}
              (fn [] (admission/under-lock #(with-out-str (engine/stop-session! wt-a)))))))
        (is (= [:admit :stop :depart :start] @events)
            "admitted before anything leaves, then the whole departure once")))))
