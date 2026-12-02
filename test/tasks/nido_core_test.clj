(ns tasks.nido-core-test
  (:require
   [babashka.fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.daemon.supervisor :as supervisor]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.core.release :as release]
   [nido.platform.clutch :as clutch]
   [nido.platform.process]
   [tasks.nido-core :as nido-core]))

(deftest stopping-the-core-leaves-its-turns-running
  ;; A turn that runs `bb nido:core:upgrade` is a process the core started: under systemd's
  ;; default kill mode, the upgrade's stop of the core killed it, and the upgrade with it.
  (is (str/includes? (sd/render-unit (nido-core/service-spec "/home/me/Code/nido"))
                     "KillMode=process\n")))

(deftest the-core-outlives-a-childs-oom-and-ranks-lowest
  (let [unit (sd/render-unit (nido-core/service-spec "/home/me/Code/nido"))]
    (is (str/includes? unit "OOMPolicy=continue\n"))
    (is (str/includes? unit "OOMScoreAdjust=100\n"))
    (is (str/includes? unit "MemoryLow=8G\n"))))

(deftest the-intake-and-dashboard-outlive-a-childs-oom
  (let [root (str (babashka.fs/create-temp-dir {:prefix "spec-"}))
        cur  (str root "/current")]
    (try
      (babashka.fs/create-dirs cur)
      (spit (str cur "/bb.edn") "{}")
      (with-redefs [release/paths (constantly {:current cur :core root})]
        (doseq [k [:intake :dashboard]]
          (let [unit (sd/render-unit (nido-core/bb-service-spec k))]
            (is (str/includes? unit "OOMPolicy=continue\n") (name k))
            (is (not (str/includes? unit "OOMScoreAdjust=")) "they keep the manager's default rank"))))
      (finally (babashka.fs/delete-tree root)))))

(deftest the-floor-says-what-the-core-holds-and-where-it-is-lost
  (is (nil? (nido-core/memory-floor-line nil)) "nothing to say without a running core")
  (let [g (* 1024 1024 1024)]
    (with-redefs [nido.platform.process/memory-floor-blocker (constantly {:at "/user.slice" :low 0 :holds 0 :wants (* 8 g)})]
      (is (str/includes? (nido-core/memory-floor-line "/user.slice/x/nido-core.service")
                         "NOT effective — the core holds 0.0G of the 8.0G it asks for now; /user.slice grants no memory.low")))
    (with-redefs [nido.platform.process/memory-floor-blocker (constantly {:at "/user.slice/x/app.slice" :low (* 8 g) :holds (* 2 g) :wants (* 8 g)})]
      (is (str/includes? (nido-core/memory-floor-line "/user.slice/x/nido-core.service")
                         "holds 2.0G of the 8.0G it asks for now; /user.slice/x/app.slice grants only 8.0G to share"))))
  (with-redefs [nido.platform.process/memory-floor-blocker (constantly {:at "/user.slice/x/nido-core.service" :low 0 :holds 0 :wants 0})]
    (is (str/includes? (nido-core/memory-floor-line "/user.slice/x/nido-core.service") "the installed core unit asks for no memory.low")))
  (with-redefs [nido.platform.process/memory-floor-blocker (constantly nil)]
    (is (str/starts-with? (nido-core/memory-floor-line "/user.slice/x/nido-core.service") "effective"))))

(deftest upgrade-writes-every-unit-before-starting-it
  (let [installed (atom [])
        root      (str (babashka.fs/create-temp-dir {:prefix "rel-"}))
        cur       (str root "/current")]
    (try
      (babashka.fs/create-dirs cur)
      (spit (str cur "/bb.edn") "{}")
      (with-redefs [release/paths                    (constantly {:current cur :core root})
                    release/upgrade!                 (fn [{:keys [start! start-others!]}]
                                                       (start!) {:live "r" :why (start-others!)})
                    supervisor/definition            (constantly nil)
                    supervisor/install!              (fn [spec] (swap! installed conj [sd/*unit* spec]) {:ok? true})
                    supervisor/restart!              (fn [] (throw (ex-info "a bare restart would keep the old unit" {})))
                    nido-core/adopt-live-sessions!   (constantly [])
                    nido-core/serving?               (fn [_ _] true)]
        (with-out-str (nido-core/upgrade))
        (is (= (mapv #(:unit (clutch/service-name %)) [:core :intake :dashboard]) (mapv first @installed)))
        (is (= "continue" (:oom-policy (second (first @installed))))))
      (finally (babashka.fs/delete-tree root)))))

(deftest an-upgrade-reaches-a-runs-scope-whatever-its-name-form
  (let [reached? @#'nido-core/upgrade-reached
        jobs "/user.slice/u/user@1000.service/nido.slice/nido-jobs.slice/"]
    (is (reached? (str jobs (nido.platform.process/scope-name {:kind :run :parts ["p/ws" "t" "1"]}))))
    (is (reached? (str jobs (nido.platform.process/scope-name {:kind :run :parts [(apply str (repeat 300 "w")) "t" "1"]})))
        "a run's scope in the shortened form")
    (is (reached? (str jobs "nido-run-0123456789abcdef.scope"))
        "a run's scope named before scopes carried their owner, which a release older than this one placed")
    (is (not (reached? (str jobs (nido.platform.process/scope-name {:kind :fukan :parts ["check" "/w"]})))))
    (is (not (reached? (str jobs "nido-fukan-0123456789abcdef0123456789abcdef.scope"))))))

(deftest an-upgrade-moves-a-session-out-of-an-older-releases-unnamed-scope
  (let [reached? @#'nido-core/upgrade-reached
        sessions "/user.slice/u/user@1000.service/nido.slice/nido-sessions.slice/"]
    (is (reached? (str sessions "nido-pg-0123456789abcdef0123456789abcdef.scope"))
        "a postmaster an older release placed: its name names no cluster, so it is adopted under the one its record names")
    (is (reached? (str sessions "nido-session-0123456789abcdef0123456789abcdef.scope")))
    (is (not (reached? (str sessions (nido.platform.process/scope-name {:kind :pg :parts ["shared" "brian"]}))))
        "a scope already named for its owner stays where it is")
    (is (not (reached? (str sessions (nido.platform.process/scope-name {:kind :service :parts ["brian--a" "repl"]})))))))

(deftest an-upgrade-first-adopts-a-live-sessions-process-out-of-what-it-reaches
  (let [home (str (java.nio.file.Files/createTempDirectory "upgrade-home" (make-array java.nio.file.attribute.FileAttribute 0)))
        reached (.start (ProcessBuilder. ["sleep" "30"]))
        elsewhere (.start (ProcessBuilder. ["sleep" "30"]))
        orig nido.platform.process/cgroup-of
        put! (fn [rel s] (let [f (java.io.File. (str home "/" rel))] (.mkdirs (.getParentFile f)) (spit f s)))]
    (try
      (put! "state/brian--a/session.edn" (pr-str {:service-states {:repl {:pid (.pid reached)}}}))
      (put! "state/brian--b/session.edn" (pr-str {:service-states {:repl {:pid (.pid elsewhere)}}}))
      (with-redefs [nido.platform.process/cgroup-of
                    (fn [p] (let [real (orig p)]
                              (cond (= :service (:kind (nido.platform.process/scope-owner (str real)))) real
                                    (= p (.pid reached)) (str "/user.slice/u/user@1000.service/app.slice/"
                                                             (:unit (clutch/service-name :intake)) ".service")
                                    :else "/user.slice/u/user@1000.service/app.slice/somebody.scope")))]
        (let [tried (nido-core/adopt-live-sessions! {:home home})]
          (is (= [(.pid reached)] (mapv :pid tried)) "only a process the upgrade reaches is tried")
          (when (nido.platform.process/host-systemd-run)
            (is (= [(.pid reached)] (:adopted (first tried))))
            (is (str/includes? (orig (.pid reached)) "/nido-sessions.slice/"))
            (is (= {:kind :service :parts ["brian--a" "repl"]}
                   (nido.platform.process/scope-owner (orig (.pid reached))))
                "adopted into a scope named for the service its session record claims")
            (is (= "200" (str/trim (slurp (str "/proc/" (.pid reached) "/oom_score_adj"))))))))
      (finally (.destroy reached) (.destroy elsewhere)))))

(deftest every-service-is-given-the-machine-directory-registering-its-home
  (let [root (str (babashka.fs/create-temp-dir {:prefix "spec-"}))
        cur  (str root "/current")]
    (try
      (babashka.fs/create-dirs cur)
      (spit (str cur "/bb.edn") "{}")
      (with-redefs [clutch/current (constantly [:clutch {:name "c" :home "/tmp/m-c" :machine "/tmp/m"}])
                    release/paths  (constantly {:current cur :core root})]
        (is (= "/tmp/m" (:nido-machine (nido-core/service-spec "/n"))))
        (is (= "/tmp/m" (:nido-machine (nido-core/bb-service-spec :intake)))))
      (finally (babashka.fs/delete-tree root))))
  (with-redefs [clutch/current (constantly [:legacy "/tmp/legacy"])]
    (is (nil? (:nido-machine (nido-core/service-spec "/n"))) "the legacy home has no machine directory")))

(deftest an-upgrade-restarts-the-intake-host-and-dashboard-inside-its-gate
  ;; The release is kept only once all three services serve on it: the start of the other two is
  ;; upgrade!'s :start-others!, so a failed one is the upgrade's failure, which restores all three.
  (let [installed (atom []) passed (atom nil)
        root      (str (babashka.fs/create-temp-dir {:prefix "rel-"}))
        cur       (str root "/current")]
    (babashka.fs/create-dirs cur)
    (spit (str cur "/bb.edn") "{}")
    (with-redefs [release/paths            (constantly {:current cur :core root})
                  release/upgrade!         (fn [o] (reset! passed o) {:live "r2" :why ((:start-others! o))})
                  supervisor/with-service  (fn [_ f] (f))
                  supervisor/definition    (constantly "old unit")
                  supervisor/restart!      (fn [] (throw (ex-info "a restart keeps the old definition" {})))
                  supervisor/install!      (fn [spec] (swap! installed conj spec) {:ok? true})
                  nido-core/serving?       (fn [_ _] true)
                  nido-core/adopt-live-sessions! (constantly [])]
      (with-out-str (nido-core/upgrade))
      (is (fn? (:start-others! @passed)) "the start is the gate's, not run after it")
      (is (fn? (:restore-others! @passed)) "and so is putting them back")
      (testing "each definition is written again, running the release, not the one installed before"
        (is (= 2 (count @installed)))
        (is (every? #(str/ends-with? (second (:argv %)) "--config") @installed))
        (is (every? #(= (str cur "/bb.edn") (nth (:argv %) 2)) @installed))))
    (babashka.fs/delete-tree root)
    (with-redefs [supervisor/with-service  (fn [k f] (if (= :dashboard k) {:ok? false :err "boom"} (f)))
                  nido-core/bb-service-spec (fn [k] {:service k})
                  supervisor/install!      (fn [_] {:ok? true})
                  nido-core/serving?       (fn [_ _] true)]
      (let [why (atom nil)
            out (with-out-str (reset! why (#'nido-core/start-others!)))]
        (is (= "dashboard boom" @why) "a failed start is answered, for the gate to restore")
        (is (str/includes? out "dashboard: NOT started — boom"))))))

(deftest a-service-the-manager-started-that-does-not-serve-fails-the-gate
  ;; systemd's Type=simple answers a restart once the process is forked: a dashboard that dies
  ;; loading its namespaces, or cannot bind, still answers 0.
  (with-redefs [supervisor/with-service      (fn [_ f] (f))
                nido-core/bb-service-spec    (fn [k] {:service k})
                supervisor/install!          (fn [_] {:ok? true})
                nido-core/ready-timeout-ms   0
                nido-core/serving?           (fn [k _] (= :intake k))]
    (let [why (atom nil)]
      (with-out-str (reset! why (#'nido-core/start-others!)))
      (is (= "dashboard did not serve within 0s" @why)))))

(deftest no-service-is-defined-to-run-the-checkout
  ;; A release installed before releases carried a bb.edn cannot run a bb service, and the
  ;; checkout is the code a failed upgrade is leaving: bb-service-spec refuses rather than run it.
  (let [root (str (babashka.fs/create-temp-dir {:prefix "spec-"}))
        cur  (str root "/current")]
    (try
      (babashka.fs/create-dirs cur)
      (with-redefs [release/paths (constantly {:current cur :core root})]
        (is (= :release-without-bb-edn
               (:refused (ex-data (try (nido-core/bb-service-spec :intake) (catch Exception e e))))))
        (spit (str cur "/bb.edn") "{}")
        (is (= [(str cur "/bb.edn") cur]
               ((juxt #(nth (:argv %) 2) :nido-dir) (nido-core/bb-service-spec :intake)))))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-rollback-onto-a-release-from-before-bb-services-puts-back-the-old-definitions
  ;; The upgrade read both definitions before rewriting them; a rollback onto a release with no
  ;; bb.edn gives them back as they were, and removes a service that had none.
  (let [root (str (babashka.fs/create-temp-dir {:prefix "spec-"}))
        cur  (str root "/current")
        put  (atom {})
        role (atom nil)]
    (try
      (babashka.fs/create-dirs cur)
      (with-redefs [release/paths              (constantly {:current cur :core root})
                    supervisor/with-service    (fn [k f] (reset! role k) (f))
                    supervisor/put-definition! (fn [d] (swap! put assoc @role d) {:ok? true})
                    supervisor/install!        (fn [_] (throw (ex-info "installed from a spec" {})))
                    nido-core/serving?         (fn [_ _] true)]
        (let [why (atom ::unset)]
          (with-out-str (reset! why (#'nido-core/restore-others! {:intake "intake unit" :dashboard nil})))
          (is (nil? @why))
          (is (= {:intake "intake unit" :dashboard nil} @put)
              "the intake host gets its old unit back; the dashboard, which had none, is removed")))
      (finally (babashka.fs/delete-tree root)))))
