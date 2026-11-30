(ns tasks.nido-core-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.daemon.supervisor]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.core.release]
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
  (doseq [k [:intake :dashboard]]
    (let [unit (sd/render-unit (nido-core/bb-service-spec k "/home/me/Code/nido"))]
      (is (str/includes? unit "OOMPolicy=continue\n") (name k))
      (is (not (str/includes? unit "OOMScoreAdjust=")) "they keep the manager's default rank"))))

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
  (let [installed (atom [])]
    (with-redefs [nido.core.release/upgrade! (fn [{:keys [start!]}] (start!) {:live "r"})
                  nido.coordinator.daemon.supervisor/install!
                  (fn [spec] (swap! installed conj [sd/*unit* spec]) {:ok? true})
                  nido.coordinator.daemon.supervisor/restart!
                  (fn [] (throw (ex-info "a bare restart would keep the old unit" {})))]
      (with-out-str (nido-core/upgrade))
      (is (= ["nido-core" "nido-intake" "nido-dashboard"] (mapv first @installed)))
      (is (= "continue" (:oom-policy (second (first @installed))))))))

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
                                    (= p (.pid reached)) "/user.slice/u/user@1000.service/app.slice/nido-intake.service"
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
