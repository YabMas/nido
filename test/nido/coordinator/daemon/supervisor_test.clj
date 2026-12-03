(ns nido.coordinator.daemon.supervisor-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.daemon.launchctl :as lc]
   [nido.coordinator.daemon.supervisor :as sup]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.platform.clutch]))

(def ^:private spec
  {:bb-path "/usr/local/bin/bb" :nido-dir "/home/me/Code/nido"
   :log-path "/home/me/.nido/coordinator/coordinator.log" :path-env "/usr/bin:/bin"})

(defn- on-systemd [f]
  (let [tmp (fs/create-temp-dir) calls (atom [])]
    (try
      (with-redefs [sup/manager (constantly :systemd)
                    sd/unit-dir (constantly (str tmp))
                    sd/sh!      (fn [args] (swap! calls conj (vec (drop 2 args))) {:exit 0 :out "" :err ""})]
        (f calls))
      (finally (fs/delete-tree tmp)))))

(deftest on-linux-install-writes-a-restarting-unit-and-enables-it
  (on-systemd
   (fn [calls]
     (is (:ok? (sup/install! spec)))
     (let [unit (slurp (sd/unit-path))]
       (is (str/includes? unit "ExecStart=/usr/local/bin/bb nido:coordinator:run"))
       (is (str/includes? unit "Restart=always") "a daemon that exits is started again — how a landing's restart is paid")
       (is (str/includes? unit "WantedBy=default.target") "enabled at boot, which lingering makes login-free")
       (is (not (str/includes? unit "NIDO_HOME")) "no home named, the daemon's default"))
     (is (str/includes? (sd/render-unit (assoc spec :nido-home "/tmp/h")) "Environment=NIDO_HOME=/tmp/h\n"))
     (is (str/includes? (sd/render-unit (assoc spec :nido-home "/tmp/m-h" :nido-machine "/tmp/m"))
                        "Environment=NIDO_HOME=/tmp/m-h\nEnvironment=NIDO_MACHINE=/tmp/m\n")
         "a home goes to the unit with the machine directory that registers it")
     (is (not (str/includes? (slurp (sd/unit-path)) "KillMode")) "no kill mode named, systemd's default")
     (is (str/includes? (sd/render-unit (assoc spec :kill-mode "process")) "KillMode=process\n"))
     (is (= [["daemon-reload"] ["enable" "nido-coordinator.service"] ["restart" "nido-coordinator.service"]] @calls))
     (testing "status reads the installed unit"
       (is (= {:manager :systemd :installed? true :running? true} (sup/status)))))))

(deftest a-role-is-the-current-clutchs-unit
  (on-systemd
   (fn [calls]
     (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "brian"}])]
       (sup/with-service :intake #(sup/start!)))
     (with-redefs [nido.platform.clutch/current (constantly [:legacy "/h"])]
       (sup/with-service :intake #(sup/start!)))
     (is (= [["start" "nido-brian-intake.service"] ["start" "nido-intake.service"]] @calls)
         "derived from the clutch, today's name before adoption")
     (is (thrown? clojure.lang.ExceptionInfo (sup/with-service :coordinator #(sup/start!)))))))

(deftest on-linux-stop-leaves-the-unit-and-uninstall-removes-it
  (on-systemd
   (fn [calls]
     (sup/install! spec)
     (reset! calls [])
     (is (:ok? (sup/stop!)))
     (is (sd/installed?))
     (is (:ok? (sup/start!)))
     (is (:ok? (sup/restart!)))
     (is (:ok? (sup/uninstall!)))
     (is (not (sd/installed?)))
     (is (= [["stop" "nido-coordinator.service"] ["start" "nido-coordinator.service"]
             ["restart" "nido-coordinator.service"] ["disable" "--now" "nido-coordinator.service"]
             ["daemon-reload"]]
            @calls)))))

(deftest a-failed-verb-answers-in-the-managers-words
  (with-redefs [sup/manager (constantly :systemd)
                sd/sh!      (constantly {:exit 5 :out "" :err "Unit not found"})]
    (is (= {:ok? false :exit 5 :err "Unit not found" :manager :systemd :did "systemctl --user start"}
           (sup/start!)))))

(deftest on-macos-restart-kickstarts-a-loaded-agent-and-bootstraps-one-that-is-not
  (let [did (atom [])]
    (with-redefs [sup/manager   (constantly :launchd)
                  lc/kickstart! (fn [] (swap! did conj :kickstart) {:exit 0 :err ""})
                  lc/bootstrap! (fn [] (swap! did conj :bootstrap) {:exit 0 :err ""})]
      (with-redefs [lc/loaded? (constantly true)] (sup/restart!))
      (with-redefs [lc/loaded? (constantly false)] (sup/restart!))
      (is (= [:kickstart :bootstrap] @did)))))

(deftest a-service-that-cannot-be-unloaded-is-not-uninstalled
  ;; adopt reads :ok? before it moves the home the service reads; a launchd bootout that failed
  ;; used to answer success and leave the agent loaded.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [sup/manager            (constantly :launchd)
                    lc/launch-agents-dir   (constantly (str tmp))
                    lc/current-uid         (constantly "501")
                    lc/sh!                 (fn [[_ verb]] (case verb
                                                            "print"   {:exit 0 :out "" :err ""}
                                                            "bootout" {:exit 5 :out "" :err "Boot-out failed: 5: Input/output error"}))]
        (sup/with-service :intake
          (fn []
            (lc/write-plist! "<plist/>")
            (let [r (sup/uninstall!)]
              (is (false? (:ok? r)))
              (is (str/includes? (:err r) "Boot-out failed")))
            (is (lc/installed?) "its definition stays while it may still run"))))
      (finally (fs/delete-tree tmp)))))

(deftest a-unit-that-cannot-be-disabled-is-not-uninstalled
  (on-systemd
   (fn [_]
     (sup/install! spec)
     (with-redefs [sd/sh! (fn [args] (if (some #{"disable"} args)
                                       {:exit 1 :out "" :err "Failed to stop unit"}
                                       {:exit 0 :out "" :err ""}))]
       (let [r (sup/uninstall!)]
         (is (false? (:ok? r)))
         (is (= "Failed to stop unit" (:err r)))))
     (is (sd/installed?)))))

(deftest on-macos-a-failed-bootstrap-is-tried-once-more-after-the-label-is-let-go
  ;; A refused upgrade's rollback reinstalled the intake host and the dashboard while launchd still
  ;; held their labels: bootstrap failed with error 5 and both stayed down.
  (let [tmp (fs/create-temp-dir) did (atom []) loaded (atom true)
        tries (atom [{:exit 5 :err "Bootstrap failed: 5: Input/output error"} {:exit 0 :err ""}])]
    (try
      (with-redefs [sup/manager          (constantly :launchd)
                    lc/launch-agents-dir (constantly (str tmp))
                    lc/loaded?           (fn [] @loaded)
                    lc/bootout!          (fn [] (swap! did conj :bootout) (reset! loaded false) {:exit 0 :err ""})
                    lc/bootstrap!        (fn [] (swap! did conj :bootstrap)
                                           (let [r (first @tries)] (swap! tries rest) r))]
        (sup/with-service :intake
          (fn []
            (is (:ok? (sup/put-definition! "<plist/>")))
            (is (= [:bootout :bootstrap :bootstrap] @did) "the second bootstrap is the one that takes")
            (reset! did []) (reset! loaded true)
            (reset! tries [{:exit 5 :err "Bootstrap failed: 5"} {:exit 5 :err "Bootstrap failed: 5"}])
            (let [r (sup/put-definition! "<plist/>")]
              (is (false? (:ok? r)) "twice refused is refused, in launchd's words")
              (is (str/includes? (:err r) "Bootstrap failed"))))))
      (finally (fs/delete-tree tmp)))))
