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

(deftest the-floor-says-which-ancestor-grants-none
  (is (nil? (nido-core/memory-floor-line nil)) "nothing to say without a running core")
  (with-redefs [nido.platform.process/memory-floor-blocker (constantly "/user.slice")]
    (is (str/includes? (nido-core/memory-floor-line "/user.slice/x/nido-core.service") "NOT effective — /user.slice")))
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
