(ns tasks.nido-core-test
  (:require
   [babashka.fs]
   [babashka.process :as process]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.daemon.launchctl :as lc]
   [nido.coordinator.daemon.supervisor :as supervisor]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.coordinator.control.release]
   [nido.core.policy :as policy]
   [nido.core.release :as release]
   [nido.platform.clutch :as clutch]
   [nido.platform.enclosure]
   [nido.platform.jj :as jj]
   [nido.platform.launch]
   [nido.platform.process]
   [nido.test.repos :as repos]
   [tasks.nido-core :as nido-core]))

(def ^:private with-its-tree @#'nido-core/with-tree)

;; What an upgrade makes first is a JVM's work of minutes, out of a copy of the checkout; the tests below
;; ask what it does with it, and those that ask of the copy itself put `with-its-tree` back.
(use-fixtures :each (fn [t] (with-redefs [release/make-readings! (constantly {:ready "g"}) release/readings-stand? (constantly true)
                                          nido-core/with-tree (fn [_ commit f] (f {:tree "/tree" :commit (or commit "abc1234")}))]
                              (t))))

(deftest an-upgrade-goes-live-only-with-its-board-s-data
  (let [did (atom []) exited (atom nil)
        run (fn [answer & args]
              (reset! did []) (reset! exited nil)
              (with-redefs [release/make-readings! (fn [_ say!] (swap! did conj :made) (when (:failed answer) (say! "said")) answer)
                            release/paths          (constantly {})
                            release/with-upgrade-lock (fn [_ f] (or (:lock answer) (f)))
                            release/current-release (constantly "/h/core/releases/r1")
                            release/dashboard-release (constantly "/h/core/releases/r1")
                            nido-core/serves-now   (constantly nil)
                            nido-core/exit!        #(reset! exited %)
                            nido-core/upgrade*     (fn [_ data] (swap! did conj [:upgraded data]) 0)]
                (with-out-str (apply nido-core/upgrade args))))]
    (is (= "Preparing the board's data for release abc1234. The current release goes on until it is ready.\n" (run {:ready "g"})))
    (is (= [:made [:upgraded "g"]] @did))
    (is (= "" (run {:ready "g"} ":readings" "groups-1-0a.db")))
    (is (= [[:upgraded "groups-1-0a.db"]] @did) "the verb that runs it as a child made it, and it makes none")
    (is (str/includes? (run {:ready "g" :lock {:refused "another upgrade of this clutch runs (pid 1)"}}) "core upgrade REFUSED — another upgrade of this clutch runs (pid 1)"))
    (is (= [[:made] 1] [@did @exited]))
    (is (str/includes? (run {:failed "it broke"}) "said\ncore upgrade REFUSED — the board's data could not be prepared: it broke — r1 goes on"))
    (is (= [[:made] 1] [@did @exited]) "nothing was stopped")
    (is (str/includes? (run {:failed "it broke"} ":without-data" "true") "the board shows no rows for some minutes"))
    (is (= [[:upgraded nil]] @did) "only a person who says so goes without")))

(deftest an-upgrade-names-the-data-its-release-is-to-go-on-from
  (let [root (str (babashka.fs/create-temp-dir {:prefix "named-"})) named (atom []) made (atom 0)
        run (fn [stand? & args]
              (with-redefs [release/paths (constantly {:core root :current (str root "/current") :dashboard (str root "/dashboard")})
                            release/readings-stand? (constantly stand?)
                            release/make-readings! (fn [_ _] {:ready (str "g" (swap! made inc))})
                            release/upgrade! (fn [o] (swap! named conj (:readings o)) {:live "r2"})
                            nido-core/adopt-live-sessions! (constantly [])
                            nido-core/checkout-base (constantly nil)
                            nido-core/exit! (constantly nil)]
                (with-out-str (apply nido-core/upgrade args))))]
    (try
      (run true) (run false) (run true ":without-data" "true")
      (is (= ["g1" nil] @named) "one that stands, and none where the person goes without")
      (is (= 3 @made) "gone once the lock is held, it is made once more, and then refused")
      (finally (babashka.fs/delete-tree root)))))

(deftest nothing-is-made-under-the-upgrade-lock
  (let [root (str (babashka.fs/create-temp-dir {:prefix "lock-"})) lock (io/file root "upgrade.lock")
        other (process/process ["sleep" "120"]) pid (.pid (:proc other))
        did (atom []) made (atom 0)
        held? #(.exists lock)
        ps {:core root :current (str root "/current") :releases root}
        ;; `gone`: how many of the stores made are deleted before the lock is taken
        runs (atom nil)
        run (fn [verb gone making]
              (reset! did []) (reset! made 0) (reset! runs {:core "/r1" :dashboard "/r1"})
              (with-redefs [release/paths (constantly ps)
                            release/make-readings! (fn [dir _] (swap! did conj [:made (held?) dir]) (swap! made inc) (making) {:ready (str "g" @made)})
                            release/readings-stand? (fn [_ g] (assert (held?)) (< gone (parse-long (subs g 1))))
                            release/upgrade! (fn [o] (swap! did conj [:upgraded (held?) (:readings o)]) {:live "r2"})
                            release/release-source (constantly "/src")
                            release/current-release (fn [_] (:core @runs))
                            release/dashboard-release (fn [_] (:dashboard @runs))
                            nido-core/with-tree with-its-tree
                            jj/repo? (constantly true)
                            jj/jj! (constantly {:exit 0 :out ""})
                            jj/materialize-files! (fn [& [dir commit]] (str (babashka.fs/create-dirs (str root "/tree-" (subs commit 0 3)))))
                            jj/rebase-onto-main! (fn [dir main onto] (swap! did conj [:rebased (held?) dir main onto]) {:op "op1"})
                            nido.platform.launch/sh! (fn [_ & argv] (swap! did conj [:child (held?) (vec (drop 3 argv))]) {:exit 0})
                            nido-core/running-rev (constantly "r1")
                            nido-core/update-target (fn [source] (is (not (held?))) {:main "abcdef0123456789" :tgt "main@origin"})
                            nido-core/own-copied-changes (constantly nil)
                            nido-core/nido-dir (constantly "/checkout")
                            nido-core/fetch-for-tag! (constantly nil)
                            nido-core/checkout-base (constantly nil)
                            nido-core/release-name (constantly "r2")
                            nido-core/adopt-live-sessions! (constantly [])
                            nido-core/checkout-commit (constantly "abc1234")
                            nido-core/serves-now (constantly nil)
                            nido-core/exit! (constantly nil)]
                (with-out-str (verb))))
        tree (str root "/tree-abc")
        verbs [[nido-core/upgrade tree (fn [g] [[:upgraded true g]])]
               [nido-core/update tree (fn [g] [[:rebased true "/src" "abcdef0123456789" "abcdef0123456789"]
                                               [:child true ["nido:core:upgrade" ":readings" g ":made-of" "abcdef0123456789"]]])]]]
    (try
      (babashka.fs/create-dirs (str root "/r1"))
      (doseq [[verb from goes-on] verbs]
        (run verb 0 (constantly nil))
        (is (= (into [[:made false from]] (goes-on "g1")) @did) "made first, then all under one hold")
        (is (not (held?)))
        (run verb 1 (constantly nil))
        (is (= (into [[:made false from] [:made false from]] (goes-on "g2")) @did) "deleted meanwhile, it is begun again with the lock let go")
        (is (str/includes? (run verb 2 (constantly nil)) "the board's data was made twice, and deleted each time before the upgrade began"))
        (is (= [[:made false from] [:made false from]] @did) "once, and nothing was moved")
        (testing "one that took the lock while the data was made goes first"
          (is (str/includes? (run verb 0 #(spit lock (pr-str {:pid pid}))) (str "another upgrade of this clutch runs (pid " pid ")")))
          (is (= [[:made false from]] @did))
          (.delete lock))
        (testing "and one that moved a service and let the lock go is not taken back"
          (doseq [service [:core :dashboard]]
            (is (str/includes? (run verb 0 #(swap! runs assoc service "/r9")) "another upgrade moved the services meanwhile; run it again"))
            (is (= [[:made false from]] @did) "nothing is rebased, installed or stopped"))))
      (is (not (babashka.fs/exists? tree)) "the tree it was made out of is gone")
      (finally (process/destroy other) (babashka.fs/delete-tree root)))))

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
      (with-redefs [release/paths (constantly {:current cur :core root :dashboard (str root "/dashboard")})]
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
      (with-redefs [release/paths                    (constantly {:current cur :core root :dashboard (str root "/dashboard")})
                    release/upgrade!                 (fn [{:keys [start! start-others!]}]
                                                       (start!) {:live "r" :why (start-others!)})
                    supervisor/definition            (constantly nil)
                    supervisor/install!              (fn [spec] (swap! installed conj [sd/*unit* spec]) {:ok? true})
                    supervisor/restart!              (fn [] (throw (ex-info "a bare restart would keep the old unit" {})))
                    nido-core/adopt-live-sessions!   (constantly [])
                    nido-core/serving?               (fn [_ _] true)
                    nido-core/separate-read-model? (constantly false)
                    supervisor/uninstall!      (fn [] {:ok? true})]
        (with-out-str (nido-core/upgrade))
        (is (= (mapv #(:unit (clutch/service-name %)) [:core :intake :dashboard]) (mapv first @installed)))
        (is (= "continue" (:oom-policy (second (first @installed))))))
      (finally (babashka.fs/delete-tree root)))))

(deftest an-upgrade-reaches-whatever-sits-in-a-jobs-enclosure
  (let [reached? @#'nido-core/upgrade-reached
        jobs "/user.slice/u/user@1000.service/nido.slice/nido-jobs.slice/"]
    (is (reached? (str jobs "nido-jobs-job:p\\x2fws_0123456789abcdef.slice/nido-in-0123456789abcdef.scope"))
        "a Job's Enclosure, whose cap or end would reach a session sitting in it")
    (is (reached? (str jobs (nido.platform.process/scope-name {:kind :run :parts ["p/ws" "t" "1"]})))
        "a job scope an older release placed")
    (is (reached? (str "/user.slice/u/user@1000.service/app.slice/" (:unit (clutch/service-name :core)) ".service")))
    (is (reached? (str "/user.slice/u/user@1000.service/app.slice/" (:unit (clutch/service-name :intake)) ".service")))))

(deftest an-upgrade-leaves-a-process-already-in-a-session-enclosure
  (let [reached? @#'nido-core/upgrade-reached
        sessions "/user.slice/u/user@1000.service/nido.slice/nido-sessions.slice/"]
    (is (not (reached? (str sessions "nido-sessions-session:brian\\x2fa_0123456789abcdef.slice/nido-in-0123456789abcdef.scope"))))
    (is (not (reached? "/user.slice/u/user@1000.service/app.slice/somebody.scope")))))

(deftest an-upgrade-first-adopts-a-live-sessions-process-out-of-what-it-reaches
  (let [home (str (java.nio.file.Files/createTempDirectory "upgrade-home" (make-array java.nio.file.attribute.FileAttribute 0)))
        reached (.start (ProcessBuilder. ["sleep" "30"]))
        elsewhere (.start (ProcessBuilder. ["sleep" "30"]))
        orig nido.platform.process/cgroup-of
        put! (fn [rel s] (let [f (java.io.File. (str home "/" rel))] (.mkdirs (.getParentFile f)) (spit f s)))]
    (try
      (put! "state/brian--a/session.edn" (pr-str {:project-name "brian" :service-states {:repl {:pid (.pid reached)}}}))
      (put! "state/brian--b/session.edn" (pr-str {:project-name "brian" :service-states {:repl {:pid (.pid elsewhere)}}}))
      (with-redefs [nido.platform.process/cgroup-of
                    (fn [p] (let [real (orig p)]
                              (cond (and real (str/includes? (str real) "/nido-sessions.slice/")) real
                                    (= p (.pid reached)) (str "/user.slice/u/user@1000.service/app.slice/"
                                                             (:unit (clutch/service-name :intake)) ".service")
                                    :else "/user.slice/u/user@1000.service/app.slice/somebody.scope")))]
        (let [tried (nido-core/adopt-live-sessions! {:home home})]
          (is (= [(.pid reached)] (mapv :pid tried)) "only a process the upgrade reaches is tried")
          (when (= :systemd (:driver (nido.platform.enclosure/make {:kind :operator :id "x"} :session {})))
            (is (= [(.pid reached)] (:adopted (first tried))))
            (is (str/includes? (orig (.pid reached)) (str "/" (:scope (first tried)) "/")))
            (is (= {:class :session :owner {:kind :session :id (nido.core.client/session-key "brian" "brian--a")}}
                   (nido.platform.enclosure/owner-of (:scope (first tried))))
                "adopted into a :session Enclosure owned by the Session its record names")
            (is (= "200" (str/trim (slurp (str "/proc/" (.pid reached) "/oom_score_adj"))))))))
      (finally (.destroy reached) (.destroy elsewhere)))))

(deftest every-service-is-given-the-machine-directory-registering-its-home
  (let [root (str (babashka.fs/create-temp-dir {:prefix "spec-"}))
        cur  (str root "/current")]
    (try
      (babashka.fs/create-dirs cur)
      (spit (str cur "/bb.edn") "{}")
      (with-redefs [clutch/current (constantly [:clutch {:name "c" :home "/tmp/m-c" :machine "/tmp/m"}])
                    release/paths  (constantly {:current cur :core root :dashboard (str root "/dashboard")})]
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
    (with-redefs [release/paths            (constantly {:current cur :core root :dashboard (str root "/dashboard")})
                  release/upgrade!         (fn [o] (reset! passed o) {:live "r2" :why ((:start-others! o))})
                  supervisor/with-service  (fn [_ f] (f))
                  supervisor/definition    (constantly "old unit")
                  supervisor/restart!      (fn [] (throw (ex-info "a restart keeps the old definition" {})))
                  supervisor/install!      (fn [spec] (swap! installed conj spec) {:ok? true})
                  nido-core/serving?       (fn [_ _] true)
                  nido-core/separate-read-model? (constantly false)
                  supervisor/uninstall!      (fn [] {:ok? true})
                  nido-core/adopt-live-sessions! (constantly [])]
      (with-out-str (nido-core/upgrade))
      (is (fn? (:start-others! @passed)) "the start is the gate's, not run after it")
      (is (fn? (:restore-others! @passed)) "and so is putting them back")
      (testing "each definition is written again, running the release, not the one installed before"
        (is (= 2 (count @installed)))
        (is (every? #(str/ends-with? (second (:argv %)) "--config") @installed))
        (is (= [(str cur "/bb.edn") (str root "/dashboard/bb.edn")] (map #(nth (% :argv) 2) @installed))
            "the intake host runs current's release, the dashboard its own link's")
        (is (= cur (str (babashka.fs/read-link (str root "/dashboard")))) "which points where current does")))
    (babashka.fs/delete-tree root)
    (with-redefs [supervisor/with-service  (fn [k f] (if (= :dashboard k) {:ok? false :err "boom"} (f)))
                  nido-core/bb-service-spec (fn [k] {:service k})
                  supervisor/install!      (fn [_] {:ok? true})
                  nido-core/serving?       (fn [_ _] true)
                  nido-core/separate-read-model? (constantly false)
                  supervisor/uninstall!      (fn [] {:ok? true})]
      (let [why (atom nil)
            out (with-out-str (reset! why (#'nido-core/start-others!)))]
        (is (= "dashboard boom" @why) "a failed start is answered, for the gate to restore")
        (is (str/includes? out "dashboard: NOT started — boom"))))))

(deftest a-core-that-serves-its-reads-runs-no-separate-read-model
  ;; every release but 9f7df2d6 serves its reads in the core: the separate read model one installed
  ;; is removed, not waited for
  (let [done (atom [])]
    (with-redefs [supervisor/with-service    (fn [k f] (swap! done conj k) (f))
                  nido-core/bb-service-spec  (fn [k] {:service k})
                  supervisor/install!        (fn [_] {:ok? true})
                  supervisor/uninstall!      (fn [] {:ok? true :did "uninstalled"})
                  nido-core/separate-read-model? (constantly false)
                  nido-core/ready-timeout-ms 0
                  nido-core/serving?         (fn [k _] (not= :read k))]
      (let [why (atom ::unset)]
        (with-out-str (reset! why (#'nido-core/start-others!)))
        (is (nil? @why) "nothing waits on a read model the release does not run")
        (is (= [:read :intake :dashboard] @done))))))

(deftest only-the-release-whose-read-model-defines-start-runs-it-apart
  (let [root (str (babashka.fs/create-temp-dir {:prefix "sep-"}))
        cur  (str root "/current")
        put! #(do (babashka.fs/create-dirs (str cur "/src/nido/core")) (spit (str cur "/src/nido/core/read.clj") %))]
    (try
      (with-redefs [release/paths (constantly {:current cur :core root :dashboard (str root "/dashboard")})]
        (is (false? (#'nido-core/separate-read-model?)) "a release with no read model")
        (put! "(ns nido.core.read)\n\n(defn ^{:malli/schema [:=> [:cat :map] :map]} start\n  [opts])\n")
        (is (true? (#'nido-core/separate-read-model?)) "9f7df2d6's, which ran as a service")
        (put! (slurp "src/nido/core/read.clj"))
        (is (false? (#'nido-core/separate-read-model?)) "this release's, served in the core"))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-rollback-onto-the-release-with-a-separate-read-model-runs-it
  (let [installed (atom [])]
    (with-redefs [supervisor/with-service       (fn [_ f] (f))
                  nido-core/bb-service-spec     (fn [k] {:service k})
                  supervisor/install!           (fn [spec] (swap! installed conj (:service spec)) {:ok? true})
                  nido-core/separate-read-model? (constantly true)
                  nido-core/serving?            (fn [_ _] true)]
      (let [why (atom ::unset)]
        (with-out-str (reset! why (#'nido-core/start-others!)))
        (is (nil? @why))
        (is (= [:read :intake :dashboard] @installed))))))

(deftest a-service-the-manager-started-that-does-not-serve-fails-the-gate
  ;; systemd's Type=simple answers a restart once the process is forked: a dashboard that dies
  ;; loading its namespaces, or cannot bind, still answers 0.
  (with-redefs [supervisor/with-service      (fn [_ f] (f))
                nido-core/bb-service-spec    (fn [k] {:service k})
                supervisor/install!          (fn [_] {:ok? true})
                nido-core/ready-timeout-ms   0
                nido-core/serving?           (fn [k _] (#{:read :intake} k))
                nido-core/separate-read-model? (constantly false)
                supervisor/uninstall!      (fn [] {:ok? true})]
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
      (with-redefs [release/paths (constantly {:current cur :core root :dashboard (str root "/dashboard")})]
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
      (with-redefs [release/paths              (constantly {:current cur :core root :dashboard (str root "/dashboard")})
                    supervisor/with-service    (fn [k f] (reset! role k) (f))
                    supervisor/put-definition! (fn [d] (swap! put assoc @role d) {:ok? true})
                    supervisor/install!        (fn [_] (throw (ex-info "installed from a spec" {})))
                    nido-core/serving?         (fn [_ _] true)
                    nido-core/separate-read-model? (constantly false)
                    supervisor/uninstall!      (fn [] {:ok? true})]
        (let [why (atom ::unset)]
          (with-out-str (reset! why (#'nido-core/restore-others! {:intake "intake unit" :dashboard nil})))
          (is (nil? @why))
          (is (= {:read nil :intake "intake unit" :dashboard nil} @put)
              "the intake host gets its old unit back; the read model and the dashboard, which had none, are removed")))
      (finally (babashka.fs/delete-tree root)))))

;; ── the verdict lines, and the person's update ──────────────────────────────

(defn- verdict [r serves]
  (let [code (atom nil)
        out  (with-redefs [nido-core/serves-now (constantly serves)
                           release/current-release (constantly "/h/core/releases/r1")]
               (with-out-str (reset! code (#'nido-core/verdict! {} r []))))]
    [@code (str/trim out)]))

(deftest an-upgrade-prints-one-verdict-of-three
  (is (= 0 (first (verdict {:live "r2"} nil))))
  (is (= [1 "core upgrade REFUSED — r2 did not serve — restored r1"] (verdict {:restored "r1" :why "r2 did not serve"} nil)))
  (is (= [1 "core upgrade FAILED — r2 did not serve; dashboard did not serve — previous r1 not restored"]
         (verdict {:unrestored "r1" :why "r2 did not serve; dashboard did not serve"} nil)))
  (testing "a failure before the stop says the release goes on only while everything serves on the release current names"
    (is (= [1 "core upgrade REFUSED — installing failed — r1 goes on"] (verdict {:refused "installing failed"} nil)))
    (is (= [1 "core upgrade FAILED — installing failed; dashboard does not serve — previous r1 not restored"]
           (verdict {:refused "installing failed"} "dashboard does not serve")))))

(deftest a-refusal-whose-serving-cannot-be-read-still-prints-its-verdict
  (let [code (atom nil)
        out  (with-redefs [nido-core/serves-now (fn [_] (throw (ex-info "socket unreadable" {})))
                           release/current-release (constantly "/h/core/releases/r1")]
               (with-out-str (reset! code (#'nido-core/verdict! {} {:refused "the upgrade lock could not be taken: x"} []))))]
    (is (= 1 @code))
    (is (re-find #"^core upgrade FAILED — the upgrade lock could not be taken: x; .*socket unreadable — previous r1 not restored$"
                 (str/trim out))
        out)))

(deftest a-failure-with-no-previous-release-reads-unrestored
  (let [[code out] (verdict {:unrestored nil :why "dashboard did not serve"} nil)]
    (is (= 1 code))
    (is (= {:outcome :unrestored :log "/l" :release nil :why "dashboard did not serve" :checkout-back false}
           (#'nido.coordinator.control.release/read-outcome
            "/l" {:lines ["update · upgrading from /c" out "update exited · 1"] :exit 1 :running false}))
        out)))

(deftest every-verdict-is-one-line-whatever-its-reason-carries
  (let [why "rebuilding failed: Exception in thread \"main\"\n\tat clojure.main\r\nCaused by: x"]
    (doseq [r [{:restored "r1" :why why} {:unrestored "r1" :why why} {:refused why}]]
      (let [[_ out] (verdict r nil)]
        (is (= 1 (count (str/split-lines out))) out)
        (is (re-find #"^core upgrade (REFUSED|FAILED) — .* — ((restored|previous) r1( not restored)?|r1 goes on)$" out) out)))
    (is (= "update REFUSED · a ⏎ b"
           (str/trim (with-out-str (#'nido-core/line! "update REFUSED · a\nb")))))))

(deftest a-preparation-that-throws-is-a-refusal-not-an-escape
  (let [root (str (babashka.fs/create-temp-dir {:prefix "rel-"}))
        printed (atom nil) exited (atom nil)]
    (try
      (with-redefs [release/paths                  (constantly {:core root :current (str root "/current") :dashboard (str root "/dashboard")})
                    nido-core/definitions          (fn [] (throw (ex-info "manager unreachable" {})))
                    release/upgrade!               (fn [_] (throw (ex-info "must not run" {})))
                    nido-core/verdict!             (fn [_ r _] (reset! printed r) 1)
                    nido-core/exit!                (fn [c] (reset! exited c))
                    nido-core/adopt-live-sessions! (constantly [])]
        (nido-core/upgrade))
      (is (= 1 @exited))
      (is (re-find #"manager unreachable" (:refused @printed)))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-services-path-that-throws-is-a-refusal-before-the-stop
  ;; [upgrade-refuses-before-it-stops-verb]: reading the services' PATH is one of the verb's own
  ;; steps before upgrade!, so its throw is a refusal the verdict reads, never an escape.
  (let [root (str (babashka.fs/create-temp-dir {:prefix "rel-"}))
        printed (atom nil) exited (atom nil)]
    (try
      (with-redefs [release/paths                  (constantly {:core root :current (str root "/current") :dashboard (str root "/dashboard")})
                    nido-core/definitions          (constantly {})
                    nido-core/service-path         (fn [& _] (throw (ex-info "PATH unreadable" {})))
                    release/upgrade!               (fn [_] (throw (ex-info "must not run" {})))
                    nido-core/verdict!             (fn [_ r _] (reset! printed r) 1)
                    nido-core/exit!                (fn [c] (reset! exited c))
                    nido-core/adopt-live-sessions! (constantly [])]
        (nido-core/upgrade))
      (is (= 1 @exited))
      (is (re-find #"PATH unreadable" (str (:refused @printed))) (pr-str @printed))
      (finally (babashka.fs/delete-tree root)))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply babashka.process/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- build-update-repo!
  "Under `root`: a checkout `co` of an origin whose main moved on after it was cloned, by `seed`,
   with `own` (path → text) committed above its main."
  [root own]
  (let [origin (str (babashka.fs/path root "origin.git"))
        seed   (str (babashka.fs/path root "seed"))
        co     (str (babashka.fs/path root "co"))]
    (sh! root "git" "init" "--bare" "-b" "main" origin)
    (sh! root "jj" "git" "clone" origin seed)
    (spit (str (babashka.fs/path seed "bb.edn")) "{}")
    (sh! seed "jj" "commit" "-m" "base")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")
    (sh! root "jj" "git" "clone" origin co)
    (doseq [[path text] own]
      (babashka.fs/create-dirs (babashka.fs/parent (babashka.fs/path co path)))
      (spit (str (babashka.fs/path co path)) text))
    (sh! co "jj" "commit" "-m" "own")
    (spit (str (babashka.fs/path seed "new.txt")) "x")
    (sh! seed "jj" "commit" "-m" "move")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")))

(defn- update-repo!
  "The test's own copy of what `build-update-repo!` makes of `own`: its checkout and the clone that
   moves origin's main."
  [own]
  (let [root (repos/copy! [::update-repo own] #(build-update-repo! % own))]
    {:co (str (babashka.fs/path root "co")) :seed (str (babashka.fs/path root "seed"))}))

(defn- run-update [co upgrade-exit]
  (let [ran (atom nil) code (atom nil) given (atom nil)
        out (with-redefs [nido.platform.launch/sh! (let [real nido.platform.launch/sh!]
                                                     (fn [opts & args]
                                                       (if (some #{"nido:core:upgrade"} args)
                                                         (do (reset! ran (:dir opts)) (reset! given (:timeout-ms opts)) {:exit upgrade-exit :out "" :err ""})
                                                         (apply real opts args))))]
              (with-out-str (let [r (#'nido-core/update* (let [core (str (babashka.fs/create-temp-dir {:prefix "upd-core"}))]
                                                               {:core core :current (str core "/current") :dashboard (str core "/dashboard")}) co)]
                              (when (map? r) (println (str "update REFUSED · " (:refused r))))
                              (reset! code (if (map? r) 1 r)))))]
    {:out out :code @code :upgraded-in @ran :timeout-ms @given}))

(deftest an-update-rebases-its-checkout-and-upgrades-from-it
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        {:keys [out code upgraded-in]} (run-update co 0)]
    (is (= 0 code) out)
    (is (= co upgraded-in) "the upgrade runs in the checkout")
    (is (str/includes? out "update · upgrading from"))
    (is (not (str/blank? (sh! co "jj" "log" "--no-graph" "-r" "main@origin & ::@" "-T" "commit_id")))
        "the checkout holds origin's main")))

(deftest whoever-runs-the-upgrade-gives-it-its-time
  (let [at-most (fn []
                  (+ release/upgrade-timeout-ms                         ; the new core
                     @#'nido-core/ready-timeout-ms                      ; the other two
                     release/upgrade-timeout-ms                         ; and back again
                     @#'nido-core/ready-timeout-ms))]
    (doseq [factor [1 10]]
      (with-redefs [policy/table (update-in policy/table [:landing :readings-budget-ms] * factor)]
        (is (<= (at-most) (nido-core/upgrade-ms)))
        (is (<= (* 2 (policy/of [:landing :readings-budget-ms])) (release/readings-ms)))
        (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})]
          (is (<= (nido-core/upgrade-ms) (:timeout-ms (run-update co 0))) "an update"))))))

(deftest an-update-follows-origins-release-tag-not-a-local-one-that-moved
  (let [{:keys [co seed]} (update-repo! {"docs/note.md" "mine"})
        tag "release/2026-12-16-1"]
    ;; origin's release is main's first commit; the checkout's own tag of that name names main
    (sh! seed "jj" "tag" "set" tag "-r" "@--")
    (sh! seed "jj" "git" "push" "--tag" (str "exact:" tag))
    (sh! co "jj" "git" "fetch")
    (sh! co "jj" "tag" "set" tag "-r" "main@origin" "--allow-move")
    (let [release (sh! co "jj" "log" "--no-graph" "-r" (str tag "@origin") "-T" "commit_id")
          {:keys [out code]} (with-redefs [clutch/current (constantly [:clutch {:name "devbox" :home "/tmp/x"
                                                                               :band [1 2] :mothership? false}])]
                               (run-update co 0))]
      (is (= 0 code) out)
      (is (str/includes? out (str "rebasing onto " tag " " (subs release 0 12))) out)
      (is (not (str/blank? (sh! co "jj" "log" "--no-graph" "-r" (str release " & ::@-") "-T" "commit_id")))
          "the checkout sits on origin's release")
      (is (str/blank? (sh! co "jj" "log" "--no-graph" "-r" "main@origin & ::@" "-T" "commit_id"))
          "and not on the commit the local tag names"))))

(deftest an-update-whose-upgrade-fails-puts-the-checkout-back
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        before (sh! co "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")
        {:keys [out code]} (run-update co 1)]
    (is (= 1 code))
    (is (str/includes? out "update · checkout put back") out)
    (is (= before (sh! co "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")) "the checkout holds what it held")))

(deftest an-update-refuses-own-changes-a-release-would-copy
  (let [{:keys [co]} (update-repo! {"src/x.clj" "(ns x)"})
        before (sh! co "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")
        {:keys [out code upgraded-in]} (run-update co 0)]
    (is (= 1 code))
    (is (str/includes? out "update REFUSED · the checkout's own changes, in no commit of origin's, touch what a release copies: src/x.clj") out)
    (is (nil? upgraded-in))
    (is (= before (sh! co "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")) "nothing rebased")))

(deftest an-update-refuses-own-changes-made-while-the-data-was
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        before (sh! co "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")
        {:keys [out code upgraded-in]}
        (with-redefs [release/make-readings! (fn [& _]
                                               (babashka.fs/create-dirs (babashka.fs/path co "src"))
                                               (spit (str (babashka.fs/path co "src/x.clj")) "(ns x)")
                                               {:ready "g"})]
          (run-update co 0))]
    (is (= 1 code))
    (is (str/includes? out "update REFUSED · the checkout's own changes, in no commit of origin's, touch what a release copies: src/x.clj") out)
    (is (nil? upgraded-in))
    (is (= before (sh! co "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id")) "nothing rebased")
    (is (= "(ns x)" (slurp (str (babashka.fs/path co "src/x.clj")))) "the edit stands")))

(deftest an-update-refuses-an-own-change-a-later-own-commit-undoes
  (let [{:keys [co]} (update-repo! {"src/x.clj" "(ns x)"})
        _ (babashka.fs/delete (babashka.fs/path co "src/x.clj"))
        _ (sh! co "jj" "commit" "-m" "undo")
        {:keys [out code upgraded-in]} (run-update co 0)]
    (is (= 1 code))
    (is (str/includes? out "touch what a release copies: src/x.clj") out)
    (is (nil? upgraded-in))))

(deftest an-update-refuses-own-changes-to-a-library-a-release-copies
  (let [{:keys [co]} (update-repo! {"libraries/dock/src/d.clj" "(ns d)"})
        {:keys [out code upgraded-in]} (run-update co 0)]
    (is (= 1 code))
    (is (str/includes? out "touch what a release copies: libraries/dock/src/d.clj") out)
    (is (nil? upgraded-in))))

(deftest an-update-refuses-a-checkout-that-is-not-jj
  (let [dir (str (babashka.fs/create-temp-dir {:prefix "plain"}))
        {:keys [out code upgraded-in]} (run-update dir 0)]
    (is (= 1 code))
    (is (str/includes? out "is not a jj repository"))
    (is (nil? upgraded-in))))

(deftest an-update-acts-on-the-source-the-running-release-records
  (let [home    (str (babashka.fs/create-temp-dir {:prefix "upd-src"}))
        ps      (nido.core.release/paths home)
        running (str (babashka.fs/path (:releases ps) "r1"))
        seen    (atom nil)]
    (babashka.fs/create-dirs running)
    (babashka.fs/create-dirs (babashka.fs/parent (:release-file ps)))
    (spit (:release-file ps) (pr-str {:rev "r1" :pid 1}))
    (with-redefs [nido.core.release/paths           (fn ([] ps) ([h] (nido.core.release/paths h)))
                  ;; an upgrade in flight has moved core/current past the running release
                  nido.core.release/current-release (constantly "/rel/r2")
                  nido.core.release/release-source  (fn [dir] (cond (= running dir) "/src/recorded"
                                                                    (= "/rel/r2" dir) "/src/current"))
                  nido.platform.core/nido-source-dir (constantly "/src/invoking")
                  nido-core/update*                 (fn [_ source] (reset! seen source) 0)]
      (nido-core/update)
      (is (= "/src/recorded" @seen)
          "the running release's source — never core/current's, nor the invoking code's"))))

(deftest an-update-with-no-running-release-refuses
  (let [home   (str (babashka.fs/create-temp-dir {:prefix "upd-none"}))
        ps     (nido.core.release/paths home)
        _      (babashka.fs/create-dirs (:core ps))
        exited (atom nil)
        out    (with-redefs [nido.core.release/paths (fn ([] ps) ([h] (nido.core.release/paths h)))
                             nido-core/exit!         (fn [c] (reset! exited c))
                             nido-core/update*       (fn [& _] (throw (ex-info "must not run" {})))]
                 (with-out-str (nido-core/update)))]
    (is (= 1 @exited))
    (is (str/includes? out "update REFUSED · no running release is recorded") out)))

(deftest an-update-whose-rebase-operation-is-unknown-says-it-did-not-put-it-back
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        {:keys [out code]} (with-redefs [nido.platform.jj/rebase-onto-main!
                                         (fn [& _] {:op-unknown "its operation could not be found: x"})]
                             (run-update co 1))]
    (is (= 1 code))
    (is (str/includes? out "update · checkout NOT put back") out)
    (is (not (str/includes? out "update · checkout put back")) out)))

(deftest an-update-whose-rebase-is-not-undone-says-the-checkout-was-not-put-back
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        {:keys [out code]} (with-redefs [nido.platform.jj/rebase-onto-main!
                                         (fn [& _] {:failed "rebasing conflicts — NOT undone: e" :not-undone true})]
                             (run-update co 0))]
    (is (= 1 code))
    (is (str/includes? out "update · checkout NOT put back") out)))

(deftest an-update-step-that-throws-ends-in-its-refusal
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})]
    (testing "before the rebase: a refusal that changed nothing"
      (let [{:keys [out code]} (with-redefs [nido.platform.jj/fetch-origin! (fn [& _] (throw (ex-info "jj vanished" {})))]
                                 (run-update co 0))]
        (is (= 1 code))
        (is (re-find #"(?m)^update REFUSED · .*jj vanished$" out) out)
        (is (not (str/includes? out "checkout NOT put back")) out)))
    (testing "from the rebase: refused, and the checkout said NOT put back"
      (let [{:keys [out code]} (with-redefs [nido.platform.jj/rebase-onto-main! (fn [& _] (throw (ex-info "jj died" {})))]
                                 (run-update co 0))]
        (is (= 1 code))
        (is (str/includes? out "update · checkout NOT put back") out)
        (is (re-find #"(?m)^update REFUSED · .*jj died$" out) out)))))

(deftest a-clutch-that-cannot-be-resolved-still-ends-each-verb-in-its-line
  (let [exited (atom nil)
        run    (fn [verb]
                 (with-redefs [release/paths  (fn [& _] (throw (ex-info "NIDO_HOME names no clutch" {})))
                               nido-core/exit! (fn [c] (reset! exited c))]
                   (str/trim (with-out-str (verb)))))]
    (let [out (run nido-core/upgrade)]
      (is (= 1 @exited))
      (is (re-find #"^core upgrade FAILED — .*NIDO_HOME names no clutch; whether the services serve could not be read: NIDO_HOME names no clutch — previous unknown not restored$" out) out))
    (reset! exited nil)
    (let [out (run nido-core/update)]
      (is (= 1 @exited))
      (is (re-find #"^update REFUSED · .*NIDO_HOME names no clutch$" out) out))))

(deftest a-failure-outside-the-upgrades-steps-is-judged-by-what-serves
  ;; [upgrade-refuses-before-it-stops-verb]
  (let [run (fn [serves args]
              (let [exited (atom nil)
                    out    (with-redefs [release/paths           (constantly {})
                                         release/with-upgrade-lock (fn [_ f] (f))
                                         release/current-release (constantly "/h/core/releases/r1")
                                         release/dashboard-release (constantly "/h/core/releases/r1")
                                         nido-core/serves-now    (constantly serves)
                                         nido-core/upgrade*      (fn [& _] (throw (ex-info "boom" {})))
                                         nido-core/exit!         (fn [c] (reset! exited c))]
                             (str/trim (with-out-str (apply nido-core/upgrade args))))]
                ;; an upgrade says first that it prepares its data
                [@exited (last (str/split-lines out))]))]
    (doseq [[args why] [[[] "the upgrade failed: boom"]
                        [[":only" "core"] ":only takes dashboard alone, not core"]]]
      (is (= [1 (str "core upgrade REFUSED — " why " — r1 goes on")] (run nil args)))
      (is (= [1 (str "core upgrade FAILED — " why "; dashboard does not serve — previous r1 not restored")]
             (run "dashboard does not serve" args))))
    (let [[code out] (run nil [":only"])]
      (is (= 1 code))
      (is (re-find #"^core upgrade REFUSED — .* — r1 goes on$" out) "an argument that cannot be read"))))

(deftest a-service-whose-restore-throws-does-not-stop-the-other
  (let [root (str (babashka.fs/create-temp-dir {:prefix "others"}))
        ran  (atom [])]
    (babashka.fs/create-dirs (str root "/current"))
    (with-redefs [release/paths (fn [& _] {:core root :current (str root "/current")})
                  supervisor/with-service (fn [k _]
                                            (swap! ran conj k)
                                            (if (= k :intake)
                                              (throw (java.io.IOException. "plist not writable"))
                                              {:ok? true}))]
      (let [why (let [r (atom nil)] (with-out-str (reset! r (#'nido-core/restore-others! {:intake nil :dashboard nil}))) @r)]
        (is (= [:read :intake :dashboard] @ran) "the dashboard is put back after the intake host threw")
        (is (str/includes? (str why) "plist not writable") (pr-str why))))))

(deftest install-on-a-clutch-whose-store-records-no-operator-sets-it-up-first
  ;; [operator-enclosure]: install opens its clutch's store and records the operator before any
  ;; other bounded call (`release/set-up!`); every call after it is asked about that Owner, which
  ;; the record answers — no call runs unconfirmed.
  (let [root (str (babashka.fs/create-temp-dir {:prefix "install-"}))
        enc  (nido.platform.enclosure/make {:kind :operator :id "operator:clutch"} :operator {})
        op   (str root "/core/operator.edn")
        install! (fn [set-up!]
                   (let [calls (atom [])]
                     (with-redefs [release/paths              (constantly {:home root :core (str root "/core")
                                                                           :current (str root "/core/current")
                                                                           :socket (str root "/core/core.sock")
                                                                           :operator-file op})
                                   release/set-up!            (fn [& args] (swap! calls conj :set-up) (apply set-up! args))
                                   nido-core/release-name     (constantly "r1")
                                   nido-core/checkout-base    (constantly nil)
                                   release/install-release!   (fn [& _] (str (babashka.fs/create-dirs (str root "/rel"))))
                                   nido-core/service!         (fn [_] (swap! calls conj (nido.platform.launch/call! ["sh" "-c" "echo $NIDO_ENCLOSURE"]
                                                                                                                  {:timeout-ms 5000}))
                                                                {:ok? true})
                                   release/serving?           (constantly true)
                                   nido-core/start-others!    (constantly nil)
                                   nido-core/definitions      (constantly {})
                                   nido-core/unreachable      (constantly nil)
                                   nido.platform.launch/inherited-enclosure (constantly nil)]
                       (binding [nido.platform.launch/*enclosure* (delay enc)
                                 nido.platform.launch/*recorder* {:owner (fn [_] (if (babashka.fs/exists? op)
                                                                                   {:recorded :committed :position 0}
                                                                                   {:recorded :unreachable :cause "no core"}))}]
                         (with-out-str (nido-core/install))))
                     @calls))]
    (try
      (testing "a store that records no operator is set up before the install's first call"
        (let [[first-call call] (install! (fn [& _] (babashka.fs/create-dirs (str root "/core"))
                                            (spit op (pr-str {:id "operator:clutch" :at 1}))))]
          (is (= :set-up first-call))
          (is (= (str (:id enc) "\n") (:out call)) "then the call runs, inside the operator Enclosure, its Owner durable")))
      (testing "an Owner the recorder does not confirm is refused — no call runs unconfirmed"
        (babashka.fs/delete-if-exists op)
        (let [[_ r] (install! (fn [& _] nil))]
          (is (:not-started r))
          (is (str/includes? (str (:message r)) "not confirmed durable"))))
      (finally (babashka.fs/delete-tree root)))))


;; ── what a restore gives back, and the PATH the services run with ───────────

(deftest the-services-path-keeps-what-they-ran-with-and-adds-the-callers
  ;; 2026-12-16: an upgrade run over a plain `ssh host 'bb nido:core:upgrade'` wrote that non-login
  ;; shell's PATH, without ~/.local/bin, into every unit, and the core's gate could no longer run
  ;; claude [service-path-never-narrows].
  (with-redefs [supervisor/manager (constantly :systemd)]
    (is (= "/usr/bin:/bin:/home/u/.local/bin:/opt/x"
           (nido-core/service-path "/usr/bin:/bin"
                                   {:core      "[Service]\nEnvironment=PATH=/home/u/.local/bin:/usr/bin\n"
                                    :intake    "[Service]\nEnvironment=PATH=/opt/x\n"
                                    :dashboard nil :read "[Service]\nNo path here\n"})))
    (is (= "/usr/bin:/opt/tools"
           (nido-core/service-path "/usr/bin" {:core "[Service]\nEnvironment=\"PATH=/opt/tools:/usr/bin\" NIDO_HOME=/h\n"}))
        "a quoted assignment is read")
    (is (= "/usr/bin:/new/bin"
           (nido-core/service-path "/usr/bin" {:core "[Service]\nEnvironment=PATH=/old/bin\nEnvironment=PATH=/new/bin\n"}))
        "a later assignment overrides an earlier one, as systemd reads them")
    (is (= "/usr/bin:/bin" (nido-core/service-path "/usr/bin::/bin:" {})) "with nothing installed, the caller's")
    (testing "a PATH a unit is rendered with is read back whole, a directory with a space or a quote in it included"
      (let [path "/opt/Tool Bin:/odd\\\"dir:/usr/bin"
            unit (sd/render-unit {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})]
        (is (= path (sd/path-env-of unit)))
        (is (= (str "/usr/bin:/opt/Tool Bin:/odd\\\"dir") (nido-core/service-path "/usr/bin" {:core unit}))))
      (let [unit (sd/render-unit {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env "/opt/50%h/bin:/usr/bin"})]
        (is (str/includes? unit "\"PATH=/opt/50%%h/bin:/usr/bin\"") "a % is written %%, which systemd resolves to %")
        (is (= "/opt/50%h/bin:/usr/bin" (sd/path-env-of unit))))
      (let [path "/usr/bin:/opt/tools "]
        (is (= path (sd/path-env-of (sd/render-unit {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})))
            "a directory ending in whitespace is read back whole, never trimmed"))
      (let [path "/usr/bin:/opt/line\nbreak/bin:/opt/tab\tbin"
            unit (sd/render-unit {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})]
        (is (str/includes? unit "\"PATH=/usr/bin:/opt/line\\x0abreak/bin:/opt/tab\\x09bin\"")
            "a control character is written as an escape, never a line break")
        (is (= path (sd/path-env-of unit)) "a directory with a newline in it is read back whole"))
      (let [path "/usr/bin:/opt/a\u0085b/bin:/opt/c\u2028Environment=x/bin:/opt/d\u2029e/bin:/opt/f\u2003g/bin:/last"]
        (is (= path (sd/path-env-of (sd/render-unit {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})))
            "a directory holding what other readers take for a line's end is read back whole")
        (is (= "/a\u2028b:/c" (sd/path-env-of "[Service]\nEnvironment=PATH=/a\u2028b:/c\n")) "unquoted too"))
      (is (= "/opt/Tool Bin:/usr/bin"
             (sd/path-env-of "[Service]\nEnvironment=\"PATH=/opt/Tool\\x20Bin:/usr/bin\"\n"))
          "a C-style escape is decoded, as systemd decodes it")
      (is (= "/opt/a b\tc/A:/x"
             (sd/path-env-of "[Service]\nEnvironment=PATH=/opt/a\\sb\\tc/\\101:/x\n"))
          "\\s, \\t and an octal escape are decoded")))
  (with-redefs [supervisor/manager (constantly :launchd)]
    (let [plist (lc/render-plist {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env "/opt/homebrew/bin:/usr/bin"})]
      (is (= "/opt/homebrew/bin:/usr/bin" (supervisor/path-env-of plist)))
      (is (= "/usr/bin:/opt/homebrew/bin" (nido-core/service-path "/usr/bin" {:core plist}))))
    (testing "a plist's PATH is the directories launchd hands the service, its entities decoded"
      (is (= "/usr/bin:/opt/A&B/bin"
             (nido-core/service-path "/usr/bin" {:core "<key>PATH</key>\n<string>/opt/A&amp;B/bin:/usr/bin</string>"})))
      (let [path  "/opt/A&B/bin:/opt/<x>:/usr/bin"
            plist (lc/render-plist {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})]
        (is (str/includes? plist "<string>/opt/A&amp;B/bin:/opt/&lt;x&gt;:/usr/bin</string>"))
        (is (= path (supervisor/path-env-of plist)) "rendered and read back whole"))
      (let [path "/opt/&lt;t&#38;:/usr/bin"]
        (is (= path (supervisor/path-env-of (lc/render-plist {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})))
            "a reference's decoding is never decoded again"))
      (let [path "/usr/bin:/opt/tools "]
        (is (= path (supervisor/path-env-of (lc/render-plist {:bb-path "/b/bb" :nido-dir "/n" :log-path "/l" :path-env path})))
            "a directory ending in whitespace is read back whole, never trimmed")))))

(defn- unit-home!
  "A clutch home holding release r1 as current, a checkout to upgrade from, and a unit directory
   holding the three services' units as r1 ran them."
  []
  (let [root  (str (babashka.fs/create-temp-dir {:prefix "units"}))
        home  (str root "/home")
        from  (str root "/from")
        units (str root "/units")
        ps    (release/paths home)
        orig  (into {} (for [k [:core :intake :dashboard]]
                         [k (str "[Service]\nExecStart=/old/" (name k) "\nEnvironment=PATH=/good/bin:/usr/bin\n")]))]
    (babashka.fs/create-dirs from)
    (spit (str from "/deps.edn") "{}")
    (spit (str from "/bb.edn") "{}")
    (babashka.fs/create-dirs (:core ps))
    (babashka.fs/create-sym-link (:current ps) (release/install-release! ps from "r1" nil))
    (babashka.fs/create-dirs units)
    (doseq [[k text] orig] (spit (str units "/nido-t-" (name k) ".service") text))
    {:root root :home home :from from :units units :ps ps :orig orig}))

(defn- unit-text [units k]
  (let [f (str units "/nido-t-" (name k) ".service")]
    (when (babashka.fs/exists? f) (slurp f))))

(defn- upgrade-in! [{:keys [home from units]} redefs & args]
  (let [exited (atom nil) calls (atom [])]
    (with-redefs [release/nido-home              (constantly home)
                  nido-core/nido-dir             (constantly from)
                  nido-core/release-name         (constantly "r2")
                  nido-core/checkout-base        (constantly nil)
                  nido-core/with-tree            with-its-tree
                  nido-core/adopt-live-sessions! (constantly [])
                  nido-core/not-the-cores        (constantly nil)
                  nido-core/ready-timeout-ms     0
                  ;; the core of these goes on from its readings
                  release/readings-refusal       (constantly nil)
                  nido-core/exit!                (fn [c] (reset! exited c))
                  supervisor/manager             (constantly :systemd)
                  supervisor/with-service        (fn [k f] (binding [sd/*unit* (str "nido-t-" (name k))] (f)))
                  sd/unit-dir                    (constantly units)
                  sd/sh!                         (fn [args] (swap! calls conj args) {:exit 0 :out "" :err ""})]
      (let [out (with-redefs-fn redefs #(with-out-str (apply nido-core/upgrade args)))]
        {:out out :exit @exited :calls @calls}))))

(deftest a-refused-upgrade-gives-every-service-back-the-unit-it-ran-under
  ;; The new release's core served but its intake host and dashboard did not; each service serves
  ;; only under the unit it had. The restore must put all three units back as they were — the
  ;; core's included — not render them again with what the upgrade brought.
  (let [{:keys [units orig root ps] :as h} (unit-home!)]
    (try
      (let [{:keys [out exit calls]}
            (upgrade-in! h {#'release/serving?         (constantly true)
                            #'nido-core/serving?       (fn [k _] (= (get orig k) (unit-text units k)))
                            #'nido-core/separate-read-model? (constantly false)
                            #'nido-core/unreachable    (constantly nil)
                            #'nido-core/service-path   (constantly "/narrow/bin")})]
        (is (= 1 exit))
        (is (re-find #"core upgrade REFUSED — .*did not both serve.* — restored r1" out) out)
        (is (str/ends-with? (str (release/current-release ps)) "/r1"))
        (doseq [k [:core :intake :dashboard]]
          (is (= (get orig k) (unit-text units k)) (str (name k) "'s unit is the one it ran under")))
        (is (some #{["systemctl" "--user" "daemon-reload"]} calls) "the manager re-read what was put back"))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-refused-dashboard-move-gives-the-dashboard-back-the-unit-it-ran-under
  ;; The dashboard serves only under the unit it had: the move's rollback must put that text back,
  ;; not render one anew with what the move brought [restore-puts-back-every-definition].
  (let [{:keys [units orig root ps] :as h} (unit-home!)
        written (atom nil)]
    (try
      (let [{:keys [out exit]}
            (upgrade-in! h {#'nido-core/serving?     (fn [k _]
                                                       (swap! written #(or % (unit-text units k)))
                                                       (= (get orig k) (unit-text units k)))
                            #'nido-core/dashboard-on-its-release? (constantly true)
                            #'nido-core/service-path (constantly "/narrow/bin")}
                         ":only" "dashboard")]
        (is (= 1 exit))
        (is (re-find #"dashboard move REFUSED — .* — restored r1" out) out)
        (is (str/includes? (str @written) "/narrow/bin") "the move had rewritten the unit")
        (is (str/ends-with? (str (release/dashboard-release ps)) "/r1"))
        (doseq [k [:core :intake :dashboard]]
          (is (= (get orig k) (unit-text units k)) (str (name k) "'s unit is the one it ran under"))))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-port-another-process-answers-never-keeps-a-dashboard-move
  ;; The port is open throughout; only what listens there tells which release, if any, serves.
  (doseq [[listener verdict exits link]
          [["r2"    #"dashboard moved: release r2 is live" nil "/r2"]
           ["r1"    #"dashboard move REFUSED — .* — restored r1" 1 "/r1"]
           [nil     #"dashboard move FAILED — .* — previous r1 not restored" 1 "/r1"]]]
    (let [{:keys [root ps] :as h} (unit-home!)]
      (try
        (let [{:keys [out exit]}
              (upgrade-in! h {#'nido.platform.process/tcp-open? (constantly true)
                              #'nido-core/dashboard-port        (constantly 1)
                              #'nido-core/listener-dirs
                              (fn [_] [(if listener
                                         (str (babashka.fs/canonicalize (str (:core ps) "/releases/" listener)))
                                         "/somewhere/else")])}
                           ":only" "dashboard")]
          (is (re-find verdict out) out)
          (is (= exits exit))
          (is (str/ends-with? (str (release/dashboard-release ps)) link)))
        (finally (babashka.fs/delete-tree root))))))

(deftest a-port-another-process-answers-never-keeps-an-upgrade
  ;; The core and the intake host serve; the dashboard's port is open whoever listens there.
  (doseq [[listener verdict exits link]
          [["r2"  #"release r2" nil "/r2"]
           ["r1"  #"core upgrade REFUSED — .*dashboard did not serve.* — restored r1" 1 "/r1"]
           [nil   #"core upgrade FAILED — .*dashboard did not serve.* — previous r1 not restored" 1 "/r1"]]]
    (let [{:keys [root ps] :as h} (unit-home!)]
      (try
        (let [{:keys [out exit]}
              (upgrade-in! h {#'release/serving?                (constantly true)
                              #'nido-core/intake-heartbeat-since? (constantly true)
                              #'nido-core/separate-read-model?  (constantly false)
                              #'nido-core/unreachable           (constantly nil)
                              #'nido-core/service-path          (constantly "/narrow/bin")
                              #'nido.platform.process/tcp-open? (constantly true)
                              #'nido-core/dashboard-port        (constantly 1)
                              #'nido-core/listener-dirs
                              (fn [_] [(if listener
                                         (str (babashka.fs/canonicalize (str (:core ps) "/releases/" listener)))
                                         "/somewhere/else")])})]
          (is (re-find verdict out) out)
          (is (= exits exit) out)
          (is (str/ends-with? (str (release/current-release ps)) link)))
        (finally (babashka.fs/delete-tree root))))))

(deftest a-listener-is-known-by-the-directory-it-runs-in
  (with-open [s (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))]
    (is (= [(str (babashka.fs/canonicalize "."))]
           (distinct (#'nido-core/listener-dirs (.getLocalPort s)))))))

(deftest a-dashboard-that-had-no-unit-has-none-after-a-refused-move
  (let [{:keys [units root] :as h} (unit-home!)]
    (try
      (babashka.fs/delete (str units "/nido-t-dashboard.service"))
      (let [{:keys [out exit]} (upgrade-in! h {#'nido-core/serving? (constantly false)} ":only" "dashboard")]
        (is (= 1 exit))
        (is (re-find #"dashboard move FAILED — .* serves on neither release — previous r1 not restored" out) out)
        (is (nil? (unit-text units :dashboard)) "the unit the move wrote is gone"))
      (finally (babashka.fs/delete-tree root)))))

(deftest an-upgrade-whose-path-cannot-reach-the-gate-is-refused-before-the-stop
  (let [{:keys [units orig root ps] :as h} (unit-home!)]
    (try
      (let [{:keys [out exit calls]}
            (upgrade-in! h {#'release/gate-probes (constantly {:claude ["nido-no-such-command-for-test" "--version"]})
                            #'release/serving?    (constantly true)
                            #'nido-core/serving?  (constantly true)
                            #'nido-core/separate-read-model? (constantly false)})]
        (is (= 1 exit))
        (is (re-find #"core upgrade REFUSED — release r2 would not pass its gate: claude \(nido-no-such-command-for-test is not on it\) under the services' PATH .*/good/bin" out)
            out)
        (is (empty? calls) "systemctl was never asked to stop, write or start anything")
        (doseq [k [:core :intake :dashboard]]
          (is (= (get orig k) (unit-text units k))))
        (is (str/ends-with? (str (release/current-release ps)) "/r1")))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-core-that-had-no-unit-has-none-after-a-refused-upgrade
  ;; The restore renders nothing anew: the core's unit the upgrade wrote is removed, as a service
  ;; that had none is, and the verdict says no previous core serves.
  (let [{:keys [units root] :as h} (unit-home!)]
    (try
      (babashka.fs/delete (str units "/nido-t-core.service"))
      (let [{:keys [out exit]}
            (upgrade-in! h {#'release/serving?         (constantly false)
                            #'nido-core/serving?       (constantly true)
                            #'nido-core/separate-read-model? (constantly false)
                            #'nido-core/unreachable    (constantly nil)})]
        (is (= 1 exit))
        (is (re-find #"core upgrade FAILED — .* — previous r1 not restored" out) out)
        (is (nil? (unit-text units :core)) "the unit the upgrade wrote is gone"))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-core-definition-the-manager-refuses-to-put-back-is-a-failed-step
  ;; restore!'s step! reads a return as success: a refusal must throw, or the verdict would omit it.
  (with-redefs [nido-core/service!         (fn [f] (f))
                supervisor/write-definition! (fn [_] {:ok? false :did "launchctl bootout" :err "Boot-out failed: 5\n"})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"launchctl bootout: Boot-out failed: 5"
                          (#'nido-core/put-back-core! {:core "unit"}))))
  (with-redefs [nido-core/service!         (fn [f] (f))
                supervisor/write-definition! (fn [_] {:ok? true})]
    (is (:ok? (#'nido-core/put-back-core! {:core "unit"})))))

(deftest a-stop-the-manager-refused-fails-only-while-the-core-still-runs
  (let [stop (fn [outcome running?]
               (with-redefs [nido-core/service! (fn [f] (f))
                             supervisor/stop!   (fn [] outcome)
                             supervisor/status  (fn [] {:running? running?})]
                 (#'nido-core/stop-core!)))
        refused {:ok? false :did "launchctl bootout" :err "Boot-out failed: 5\n"}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"launchctl bootout: Boot-out failed: 5" (stop refused true))
        "a step reads as done unless it throws, so the restore names this one")
    (is (some? (stop refused false)) "nothing ran, so there was nothing to stop")
    (is (:ok? (stop {:ok? true} false)))))

(deftest a-core-the-manager-refuses-to-start-again-is-a-failed-step
  (with-redefs [nido-core/service!          (fn [f] (f))
                supervisor/put-definition!  (fn [_] {:ok? false :did "systemctl --user daemon-reload" :err "Access denied"})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"systemctl --user daemon-reload: Access denied"
                          (#'nido-core/start-previous! {:core "unit"})))))

;; ── the release tag a release records ───────────────────────────────────────

(defn- sh-in! [dir & args]
  (let [{:keys [exit out err]} (apply babashka.process/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(deftest the-tag-naming-the-base-is-the-greatest-on-it
  (let [root   (babashka.fs/create-temp-dir {:prefix "base-tag"})
        origin (str (babashka.fs/path root "origin.git"))
        seed   (str (babashka.fs/path root "seed"))
        co     (str (babashka.fs/path root "co"))]
    (sh-in! root "git" "init" "--bare" "-b" "main" origin)
    (sh-in! root "jj" "git" "clone" origin seed)
    (spit (str (babashka.fs/path seed "a.txt")) "a")
    (sh-in! seed "jj" "commit" "-m" "one")
    (spit (str (babashka.fs/path seed "b.txt")) "b")
    (sh-in! seed "jj" "commit" "-m" "two")
    (sh-in! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh-in! seed "jj" "git" "push" "-b" "main")
    (doseq [[t r] [["release/2026-12-15-3" "@--"] ["release/2026-12-16-1" "@--"] ["release/2026-12-17-1" "@-"]]]
      (sh-in! seed "jj" "tag" "set" t "-r" r)
      (sh-in! seed "jj" "git" "push" "--tag" (str "exact:" t)))
    (sh-in! root "jj" "git" "clone" origin co)
    (let [first-c (sh-in! co "jj" "log" "--no-graph" "-r" "main@origin-" "-T" "commit_id")
          base-tag #'nido-core/base-tag]
      (is (= "release/2026-12-16-1" (base-tag co first-c)) "by date, then n, among the tags on the base")
      (is (nil? (base-tag co "0000000000000000000000000000000000000001")) "no tag names it")
      (is (nil? (base-tag co nil))))))

(deftest status-prints-the-tag-of-the-running-release-not-currents
  (let [root (str (babashka.fs/create-temp-dir {:prefix "status"}))
        ps   (release/paths root)
        rel  (fn [rev tag]
               (let [d (babashka.fs/path (:releases ps) rev)]
                 (babashka.fs/create-dirs d)
                 (when tag (spit (str (babashka.fs/path d ".nido-release-tag")) (str tag "\n")))
                 (str d)))
        print-status #(with-redefs [release/paths (constantly ps)
                                    release/serving? (constantly true)
                                    nido-core/read-model-answers? (constantly true)
                                    supervisor/with-service (fn [& _] :ok)
                                    nido.platform.process/unit-cgroup (constantly nil)]
                        (with-out-str (nido-core/status)))]
    (try
      (rel "running" "release/2026-12-16-1")
      (let [cur (rel "newer" "release/2026-12-16-2")]
        (babashka.fs/create-sym-link (:current ps) cur))
      (spit (:release-file ps) (pr-str {:rev "running" :pid 1}))
      (is (re-find #"tag:\s+release/2026-12-16-1" (print-status)) "the running release's tag, not current's")
      (rel "plain" nil)
      (spit (:release-file ps) (pr-str {:rev "plain" :pid 1}))
      (is (re-find #"tag:\s+none" (print-status)))
      (babashka.fs/delete (:release-file ps))
      (is (re-find #"tag:\s+unknown" (print-status)))
      (finally (babashka.fs/delete-tree root)))))

;; ── the dashboard's own release link ────────────────────────────────────────

(deftest the-dashboard-runs-its-own-link-and-the-intake-host-current
  (let [root (str (babashka.fs/create-temp-dir {:prefix "spec-"}))
        ps   (release/paths root)
        r1   (str (babashka.fs/create-dirs (str (:releases ps) "/r1")))]
    (try
      (spit (str r1 "/bb.edn") "{}")
      (babashka.fs/create-sym-link (:current ps) r1)
      (with-redefs [release/paths (constantly ps)]
        (is (not (babashka.fs/exists? (:dashboard ps))))
        (let [spec (nido-core/bb-service-spec :dashboard)]
          (is (= [(str (:dashboard ps) "/bb.edn") (:dashboard ps)] ((juxt #(nth (:argv %) 2) :nido-dir) spec))
              "the definition names the link, not the release it points at")
          (is (= r1 (str (babashka.fs/read-link (:dashboard ps)))) "a missing link is made where current points"))
        (is (= (:current ps) (:nido-dir (nido-core/bb-service-spec :intake)))))
      (finally (babashka.fs/delete-tree root)))))

(deftest status-says-what-the-readings-engine-last-said
  (let [root (str (babashka.fs/create-temp-dir {:prefix "status"}))
        ps   (release/paths root)
        line #(with-redefs [release/paths (constantly ps)
                            release/serving? (constantly true)
                            nido-core/read-model-answers? (constantly true)
                            supervisor/with-service (fn [& _] :ok)
                            nido.platform.process/unit-cgroup (constantly nil)]
                (re-find #"(?m)^readings:.*$" (with-out-str (nido-core/status))))
        say! #(spit (str root "/core/derivation.edn") (pr-str (merge {:at (System/currentTimeMillis) :pid 7 :lag 0} %)))]
    (try
      (babashka.fs/create-dirs (:core ps))
      (spit (:release-file ps) (pr-str {:rev "r" :pid 7}))
      (is (re-find #"never started here" (line)))
      (say! {:state :starting})
      (is (re-find #"starting at 0, 0 behind" (line)) "before it stepped or counted anything")
      (say! {:state :running :position 42 :lag 3 :caught-up-s 1.3 :step-ms {:p50-ms 1.0 :p99-ms 15.0}
             :commit-ms {:p50-ms 3.0 :p99-ms 16.0} :resident 12 :evicted 900 :store-bytes 0 :halts 2
             :failure {:why "a step failed" :in-a-row 4}})
      (is (re-find #"running at 42, 3 behind · caught up in 1.3 s · step 1.0/15.0 ms · commit 3.0/16.0 ms" (line)))
      (is (re-find #"halted 2x for memory · last failure 4 in a row: a step failed" (line)))
      (is (not (re-find #"not declared" (line))) "every read of an entry was a declared one")
      (say! {:state :running :undeclared {:standing 3}})
      (is (re-find #"entries read by relations not declared to: \{:standing 3\}" (line)))
      (is (not (re-find #"not kept" (line))))
      (say! {:state :running :parses-not-kept 4})
      (is (re-find #"4 parsed entries not kept on disk" (line)))
      (say! {:state :running :followers-wrong {:n 2 :rel :board :why "not the core's" :at 1}})
      (is (re-find #"rows a screen held were wrong and sent again 2x, last of :board: not the core's" (line)))
      (say! {:state :running :pid 6})
      (is (re-find #"not started since the core did" (line)) "another core's word is not this one's")
      (finally (babashka.fs/delete-tree root)))))

(deftest status-names-the-release-each-service-runs
  (let [root (str (babashka.fs/create-temp-dir {:prefix "status"}))
        ps   (release/paths root)
        rel  (fn [rev] (str (babashka.fs/create-dirs (babashka.fs/path (:releases ps) rev))))
        print-status #(with-redefs [release/paths (constantly ps)
                                    release/serving? (constantly true)
                                    nido-core/read-model-answers? (constantly true)
                                    supervisor/with-service (fn [& _] :ok)
                                    nido.platform.process/unit-cgroup (constantly nil)]
                        (with-out-str (nido-core/status)))]
    (try
      (babashka.fs/create-sym-link (:current ps) (rel "r1"))
      (let [out (print-status)]
        (is (re-find #"(?m)^core:\s+r1$" out))
        (is (re-find #"(?m)^intake:\s+r1$" out))
        (is (re-find #"(?m)^dashboard:\s+r1 \(the core's release\)$" out) "a clutch without the link reads current's"))
      (babashka.fs/create-sym-link (:dashboard ps) (rel "r2"))
      (let [out (print-status)]
        (is (re-find #"(?m)^core:\s+r1$" out))
        (is (re-find #"(?m)^dashboard:\s+r2 — NOT the core's release" out) out))
      (finally (babashka.fs/delete-tree root)))))

(deftest only-dashboard-moves-the-dashboard-alone
  (let [ran (atom []) exited (atom nil)]
    (with-redefs [nido-core/upgrade*           (fn [& _] (swap! ran conj :all) 0)
                  nido-core/upgrade-dashboard* (fn [_] (swap! ran conj :dashboard) 0)
                  nido-core/serves-now         (constantly nil)
                  nido-core/exit!              (fn [c] (reset! exited c))]
      (nido-core/upgrade ":only" "dashboard")
      (is (= [:dashboard] @ran))
      (nido-core/upgrade)
      (is (= [:dashboard :all] @ran))
      (is (re-find #"REFUSED — :only takes dashboard alone, not core"
                   (with-out-str (nido-core/upgrade ":only" "core"))))
      (is (= 1 @exited))
      (is (= [:dashboard :all] @ran) "nothing ran for an :only it does not take"))))

(deftest a-dashboard-is-moved-by-hand-only-onto-the-core-s-own-tree
  (let [root (str (babashka.fs/create-temp-dir {:prefix "beside-"}))
        file! (fn [tree path text] (let [f (str root "/" tree "/" path)] (babashka.fs/create-dirs (babashka.fs/parent f)) (spit f text)))
        tree! (fn [tree] (file! tree "deps.edn" "{:paths [\"src\"]}")
                (file! tree "src/app/ui/page.clj" "(ns app.ui.page (:require [app.rows]))")
                (file! tree "src/app/rows.clj" "(ns app.rows)")
                ;; a namespace outside Surface that reaches it changes with none of its own text
                (file! tree "src/app/boot.clj" "(ns app.boot (:require [app.ui.page]))"))
        why  #(with-redefs [release/current-release (constantly (str root "/r1"))
                            nido.design.footprint/surface-prefixes (constantly ["app.ui."])]
                (#'nido-core/not-the-cores {} (str root "/here")))]
    (try
      (run! tree! ["r1" "here"])
      (is (nil? (why)))
      (file! "here" "src/app/ui/page.clj" "(ns app.ui.page (:require [app.rows])) (def x 1)")
      (is (nil? (why)) "a page may differ")
      (file! "here" "deps.edn" "{:paths [\"src\"] :deps {a/b {:mvn/version \"2\"}}}")
      (is (re-find #"\(r1\) outside the dashboard: a pinned dependency\. " (str (why))))
      (file! "here" "src/app/rows.clj" "(ns app.rows) (def shape 2)")
      (is (re-find #"\(r1\) outside the dashboard: app\.rows\. " (str (why))))
      (file! "here" "src/app/more.clj" "(ns app.more)")
      (is (re-find #"app\.more and 1 more\. Upgrade" (str (why))) "one the core has not at all, too")
      (is (string? (with-redefs [release/current-release (constantly nil)] (#'nido-core/not-the-cores {} root))))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-dashboard-s-tree-carries-the-declaration-it-is-compared-by
  (let [root  (str (babashka.fs/create-temp-dir {:prefix "beside-tree-"}))
        repo  (str root "/repo")
        file! (fn [tree path text] (let [f (str root "/" tree "/" path)] (babashka.fs/create-dirs (babashka.fs/parent f)) (spit f text)))
        jj!   (fn [& args] (str/trim (:out (apply process/shell {:dir repo :out :string :err :string
                                                                 :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} "jj" args))))
        why   (fn [commit] (with-its-tree repo commit
                             (fn [{:keys [tree]}]
                               (with-redefs [release/current-release (constantly (str root "/r1"))]
                                 (#'nido-core/not-the-cores {} tree)))))]
    (try
      (doseq [tree ["r1" "repo"]]
        (file! tree "deps.edn" "{:paths [\"src\"]}")
        (file! tree "src/app/ui/page.clj" "(ns app.ui.page)")
        (file! tree "src/app/rows.clj" "(ns app.rows)"))
      (file! "repo" "canvas/bands.clj" "(ns canvas.bands)\n(Band Surface {:prefix [\"app.ui.\"]})")
      (file! "repo" "src/app/ui/page.clj" "(ns app.ui.page) (def x 1)")
      (testing "a checkout that is no jj repository"
        (is (nil? (why nil))))
      (testing "a commit, by its own declaration and not the checkout's"
        (jj! "git" "init")
        (jj! "commit" "-m" "landed")
        (let [commit (jj! "log" "--no-graph" "-r" "@-" "-T" "commit_id")]
          (file! "repo" "canvas/bands.clj" "(ns canvas.bands)")
          (is (nil? (why commit)))))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-dashboard-move-prints-one-verdict
  (let [ps (release/paths (str (babashka.fs/create-temp-dir {:prefix "verdict"})))
        line (fn [r] (let [code (atom nil)
                           out (with-out-str (reset! code (#'nido-core/dashboard-verdict! ps r)))]
                       [code out]))]
    (let [[c out] (line {:live "r2"})]
      (is (zero? @c))
      (is (re-find #"^dashboard moved: release r2 is live on the dashboard alone" out)))
    (let [[c out] (line {:restored "r1" :why "did not serve"})]
      (is (= 1 @c))
      (is (re-find #"^dashboard move REFUSED — did not serve — restored r1" out)))
    (let [[c out] (line {:unrestored "r1" :why "x"})]
      (is (= 1 @c))
      (is (re-find #"^dashboard move FAILED" out)))
    (let [[c out] (line {:refused "installing release r2 failed: disk"})]
      (is (= 1 @c))
      (is (re-find #"Nothing was moved" out)))))

(deftest install-on-a-clutch-already-installed-refuses-and-installs-nothing
  ;; [landing-upgrades-the-mothership-services-other-clutches-upgrade-themselves]: an installed
  ;; clutch takes a new release only through its own nido:core:upgrade.
  (let [root      (str (babashka.fs/create-temp-dir {:prefix "install-again-"}))
        exited    (atom nil)
        installed (atom [])]
    (try
      (let [out (with-redefs [release/paths            (constantly {:home root :core (str root "/core")
                                                                    :current (str root "/core/current")
                                                                    :socket (str root "/core/core.sock")})
                              release/set-up!          (fn [& _] nil)
                              release/install-release! (fn [& _] (swap! installed conj :release) root)
                              nido-core/service!       (fn [verb] (if (= verb supervisor/status)
                                                                    {:manager :launchd :installed? true :running? true}
                                                                    (do (swap! installed conj :service) {:ok? true})))
                              nido-core/exit!          (fn [c] (reset! exited c))]
                  (with-out-str (nido-core/install)))]
        (is (= 1 @exited))
        (is (= [] @installed) "no release and no service is installed")
        (is (str/includes? out "bb nido:core:upgrade") out))
      (finally (babashka.fs/delete-tree root)))))

(deftest a-restore-names-what-a-units-restart-ended-too
  ;; A restore restarts the bb units as a live release does, so the processes adoption could not move
  ;; out of one, and that restart ended, are named on every verdict that stopped the core.
  (let [unit  (:unit (clutch/service-name :intake))
        tried [{:cgroup (str "/user.slice/" unit ".service") :failed [{:pid 4242}]}]
        out   #(with-redefs [nido.platform.process/process-alive? (constantly false)
                             release/current-release (constantly "/h/core/releases/r1")]
                 (with-out-str (#'nido-core/verdict! {} % tried)))]
    (doseq [r [{:live "r2"} {:restored "r1" :why "x"} {:unrestored "r1" :why "x"}]]
      (is (str/includes? (out r) (str "ended by the restart of " unit ".service: 4242")) (pr-str r)))))

;; ── what a release is a copy of ─────────────────────────────────────────────

(defn- parts-of
  "Every file of the parts a release copies that `dir` holds, to the bytes of it."
  [dir]
  (into {} (for [part release/copied-parts
                 f    (file-seq (io/file dir part))
                 :when (.isFile ^java.io.File f)]
             [(str (babashka.fs/relativize dir f)) (vec (babashka.fs/read-all-bytes f))])))

(defn- jj! [dir & args]
  (let [{:keys [exit out err]} (apply jj/jj! dir args)]
    (assert (zero? exit) err)
    out))

(defn- write! [dir path content]
  (let [f (io/file dir path)]
    (babashka.fs/create-dirs (.getParentFile f))
    (if (string? content) (spit f content) (babashka.fs/write-bytes f (byte-array content)))))

(defn- a-checkout!
  "`from` of a unit home made a jj checkout knowing main@origin, holding a file of every kind a release copies."
  [{:keys [root from]}]
  (let [origin (str root "/origin")]
    (jj! root "git" "init" origin)
    (write! origin "bb.edn" "{}") (write! origin "deps.edn" "{}")
    (write! origin "src/a.clj" "(ns a)\r\n(def v \"\u00e9\u2028\")")
    (write! origin "resources/lib.so" (map unchecked-byte (concat (range 256) [0 10 13 10 0 -61 40])))
    (write! origin "resources/a b/empty" "") (write! origin "libraries/m/src/m.clj" "(ns m)\n\n")
    (jj! origin "commit" "-m" "one") (jj! origin "bookmark" "create" "main" "-r" "@-")
    (babashka.fs/delete-tree from)
    (jj! root "git" "clone" "--colocate" origin from)))

(deftest a-release-is-the-tree-its-data-was-made-of
  (let [{:keys [root from ps] :as h} (unit-home!)
        r2     (str (:releases ps) "/r2")
        trees  (atom [])
        ;; the data is made, and the checkout edited while it is
        making (fn [dir _]
                 (swap! trees conj {:dir dir :held (parts-of dir)})
                 (write! from "src/a.clj" "(ns a) (def v :edited-meanwhile)")
                 (write! from "src/new.clj" "(ns new)")
                 {:ready "g"})
        run    (fn [redefs & args]
                 (babashka.fs/delete-tree r2) (reset! trees [])
                 (apply upgrade-in! h (merge {#'release/make-readings! making
                                              #'release/readings-stand? (constantly true)
                                              #'release/serving? (constantly true)
                                              #'nido-core/serving? (constantly true)
                                              #'nido-core/checkout-base @#'nido-core/checkout-base} redefs) args))
        gone?  #(every? (fn [{:keys [dir]}] (not (babashka.fs/exists? dir))) @trees)]
    (try
      (testing "of a checkout that is no jj repository, one copy of its files"
        (write! from "src/a.clj" "(ns a)")
        (let [as-it-was (parts-of from)]
          (run {})
          (is (= [as-it-was] (map :held @trees)))
          (is (= as-it-was (parts-of r2)))
          (is (gone?))))
      (a-checkout! h)
      (write! from "src/own.clj" "(ns own)")
      (let [as-it-was (parts-of from)
            commit    (#'nido-core/checkout-commit from)
            base      (jj! from "log" "--no-graph" "-r" "main@origin" "-T" "commit_id")]
        (testing "by hand, the checkout as it was when the verb was called, its uncommitted edits included, byte for byte"
          (run {})
          (is (= [as-it-was] (map :held @trees)))
          (is (= as-it-was (parts-of r2)))
          (is (= (str (babashka.fs/canonicalize from)) (str (babashka.fs/canonicalize (release/release-source r2)))) "its source is the checkout, not the tree")
          (is (= base (release/release-base r2)))
          (is (gone?)))
        (testing "from a verb that made its data of a commit, that commit, whatever the checkout holds"
          (run {} ":readings" "g" ":made-of" commit)
          (is (= as-it-was (parts-of r2)))
          (is (= (str (babashka.fs/canonicalize from)) (str (babashka.fs/canonicalize (release/release-source r2)))))
          (run {} ":without-data" "true" ":made-of" commit)
          (is (= as-it-was (parts-of r2)))
          (run {} ":only" "dashboard" ":made-of" commit)
          (is (= as-it-was (parts-of r2))))
        (testing "its base is that commit's, wherever the checkout is by then"
          (jj! from "new" "root()")
          (run {} ":readings" "g" ":made-of" commit)
          (is (= base (release/release-base r2)))
          (jj! from "edit" commit))
        (testing "the tree is gone where the making threw, too"
          (run {#'release/make-readings! (fn [dir _] (swap! trees conj {:dir dir}) (throw (ex-info "broke" {})))})
          (is (= 1 (count @trees)))
          (is (gone?)))
        (testing "one that holds a conflict in what a release copies is refused, and nothing is stopped"
          (jj! from "new" "main@origin") (write! from "src/a.clj" "(ns left)")
          (let [left (#'nido-core/checkout-commit from)]
            (jj! from "new" "main@origin") (write! from "src/a.clj" "(ns right)")
            (jj! from "new" left "@"))
          (doseq [args [[] [":without-data" "true"] [":only" "dashboard"]]]
            (let [{:keys [out exit calls]} (apply run {} args)]
              (is (str/includes? out "holds conflicts in src/a.clj") out)
              (is (= 1 exit))
              (is (empty? (filter #(some #{"stop" "restart" "start" "disable"} %) calls)))
              (is (not (babashka.fs/exists? r2))))))
        (testing "and one in another file is not"
          (jj! from "new" "main@origin") (write! from "notes.md" "left")
          (let [left (#'nido-core/checkout-commit from)]
            (jj! from "new" "main@origin") (write! from "notes.md" "right")
            (jj! from "new" left "@"))
          (run {})
          (is (babashka.fs/exists? r2))))
      (finally (babashka.fs/delete-tree root)))))
