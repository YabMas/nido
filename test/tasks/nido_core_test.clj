(ns tasks.nido-core-test
  (:require
   [babashka.fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.daemon.supervisor :as supervisor]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.coordinator.control.release]
   [nido.core.release :as release]
   [nido.platform.clutch :as clutch]
   [nido.platform.enclosure]
   [nido.platform.launch]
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
                  nido-core/separate-read-model? (constantly false)
                  supervisor/uninstall!      (fn [] {:ok? true})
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
      (with-redefs [release/paths (constantly {:current cur :core root})]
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
  (testing "a failure before the stop reads restored only while everything serves on the release current names"
    (is (= [1 "core upgrade REFUSED — installing failed — restored r1"] (verdict {:refused "installing failed"} nil)))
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
        (is (re-find #"^core upgrade (REFUSED|FAILED) — .* — (restored|previous) r1( not restored)?$" out) out)))
    (is (= "update REFUSED · a ⏎ b"
           (str/trim (with-out-str (#'nido-core/line! "update REFUSED · a\nb")))))))

(deftest a-preparation-that-throws-is-a-refusal-not-an-escape
  (let [root (str (babashka.fs/create-temp-dir {:prefix "rel-"}))
        printed (atom nil) exited (atom nil)]
    (try
      (with-redefs [release/paths                  (constantly {:core root :current (str root "/current")})
                    nido-core/definitions          (fn [] (throw (ex-info "manager unreachable" {})))
                    release/upgrade!               (fn [_] (throw (ex-info "must not run" {})))
                    nido-core/verdict!             (fn [_ r _] (reset! printed r) 1)
                    nido-core/exit!                (fn [c] (reset! exited c))
                    nido-core/adopt-live-sessions! (constantly [])]
        (nido-core/upgrade))
      (is (= 1 @exited))
      (is (re-find #"manager unreachable" (:refused @printed)))
      (finally (babashka.fs/delete-tree root)))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply babashka.process/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- update-repo!
  "A checkout of an origin whose main moved on after it was cloned, with `own` (path → text)
   committed above its main."
  [own]
  (let [root   (babashka.fs/create-temp-dir {:prefix "update"})
        origin (str (babashka.fs/path root "origin.git"))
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
    (sh! seed "jj" "git" "push" "-b" "main")
    {:co co :seed seed}))

(defn- run-update [co upgrade-exit]
  (let [ran (atom nil) code (atom nil)
        out (with-redefs [nido.platform.launch/sh! (let [real nido.platform.launch/sh!]
                                                     (fn [opts & args]
                                                       (if (some #{"nido:core:upgrade"} args)
                                                         (do (reset! ran (:dir opts)) {:exit upgrade-exit :out "" :err ""})
                                                         (apply real opts args))))]
              (with-out-str (reset! code (#'nido-core/update* co))))]
    {:out out :code @code :upgraded-in @ran}))

(deftest an-update-rebases-its-checkout-and-upgrades-from-it
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        {:keys [out code upgraded-in]} (run-update co 0)]
    (is (= 0 code) out)
    (is (= co upgraded-in) "the upgrade runs in the checkout")
    (is (str/includes? out "update · upgrading from"))
    (is (not (str/blank? (sh! co "jj" "log" "--no-graph" "-r" "main@origin & ::@" "-T" "commit_id")))
        "the checkout holds origin's main")))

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
    (is (str/includes? out "update REFUSED · the checkout's own changes above origin's main touch what a release copies: src/x.clj") out)
    (is (nil? upgraded-in))
    (is (= before (sh! co "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")) "nothing rebased")))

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

(deftest an-update-acts-on-the-source-the-current-release-records
  (let [home (str (babashka.fs/create-temp-dir {:prefix "upd-src"}))
        ps   (nido.core.release/paths home)
        seen (atom nil)]
    (with-redefs [nido.core.release/paths           (fn ([] ps) ([h] (nido.core.release/paths h)))
                  nido.core.release/current-release (constantly "/rel/r1")
                  nido.core.release/release-source  (fn [dir] (when (= "/rel/r1" dir) "/src/recorded"))
                  nido.platform.core/nido-source-dir (constantly "/src/invoking")
                  nido-core/update*                 (fn [source] (reset! seen source) 0)]
      (nido-core/update)
      (is (= "/src/recorded" @seen) "never the checkout the invoking code was loaded from"))))

(deftest an-update-whose-rebase-operation-is-unknown-says-it-did-not-put-it-back
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        {:keys [out code]} (with-redefs [nido.platform.jj/rebase-onto-main!
                                         (fn [_ _] {:op-unknown "its operation could not be found: x"})]
                             (run-update co 1))]
    (is (= 1 code))
    (is (str/includes? out "update · checkout NOT put back") out)
    (is (not (str/includes? out "update · checkout put back")) out)))

(deftest an-update-whose-rebase-is-not-undone-says-the-checkout-was-not-put-back
  (let [{:keys [co]} (update-repo! {"docs/note.md" "mine"})
        {:keys [out code]} (with-redefs [nido.platform.jj/rebase-onto-main!
                                         (fn [_ _] {:failed "rebasing conflicts — NOT undone: e" :not-undone true})]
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
      (is (re-find #"^core upgrade FAILED — .*NIDO_HOME names no clutch — previous unknown not restored$" out) out))
    (reset! exited nil)
    (let [out (run nido-core/update)]
      (is (= 1 @exited))
      (is (re-find #"^update REFUSED · .*NIDO_HOME names no clutch$" out) out))))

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

