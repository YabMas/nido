(ns nido.core.upgrade-restore-test
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.release :as release]
            [nido.platform.launch :as launch]))

(defn- home! [old?]
  (let [home (str (fs/create-temp-dir {:prefix "restore"}))
        from (str (fs/create-temp-dir {:prefix "from"}))
        ps   (release/paths home)]
    (spit (str (fs/path from "deps.edn")) "{}")
    (fs/create-dirs (:core ps))
    (when old?
      (fs/create-sym-link (:current ps) (release/install-release! ps from "r1" nil)))
    {:home home :from from :ps ps}))

(defn- upgrade! [{:keys [home from]} restored overrides]
  (release/upgrade! (merge {:home home :from-dir from :rev "r2" :timeout-ms 10
                            :stop! (fn []) :start! (fn []) :rebuild! (fn [_])
                            :start-others! (constantly nil)
                            :restore-others! (fn [] (reset! restored true) nil)}
                           overrides)))

(deftest a-check-that-throws-still-puts-the-others-back
  (let [h (home! true) restored (atom false)
        r (with-redefs [release/serving? (fn [& _] (throw (ex-info "api namespace failed to load" {})))]
            (upgrade! h restored {}))]
    (is @restored "the intake host and the dashboard are put back")
    (is (= "r1" (:unrestored r)) (pr-str r))
    (is (str/includes? (:why r) "checking that the previous core serves failed") (pr-str r))))

(deftest with-no-previous-release-the-others-are-still-put-back
  (let [{:keys [ps] :as h} (home! false) restored (atom false)
        r (with-redefs [release/serving? (constantly true)]
            (upgrade! h restored {:start-others! (constantly "the dashboard did not serve")}))]
    (is @restored "the intake host and the dashboard are put back")
    (is (contains? r :unrestored) (pr-str r))
    (is (nil? (:unrestored r)))
    (is (str/includes? (:why r) "no previous release for the core to serve as") (pr-str r))
    (is (not (fs/exists? (:current ps))) "current no longer names the failed release")))

(deftest a-core-not-started-again-still-gets-its-definition-back
  ;; With no previous core to start, the definition the upgrade wrote must not stay installed
  ;; [restore-puts-back-every-definition].
  (testing "no previous release"
    (let [h (home! false) put-back (atom 0)
          r (with-redefs [release/serving? (constantly true)]
              (upgrade! h (atom false) {:start-others!   (constantly "the dashboard did not serve")
                                        :start-previous! #(throw (ex-info "must not start" {}))
                                        :put-back-core!  #(swap! put-back inc)}))]
      (is (contains? r :unrestored) (pr-str r))
      (is (= 1 @put-back))))
  (testing "a previous core that is started is not also put back"
    (let [h (home! true) put-back (atom 0)
          r (with-redefs [release/serving? (fn [{:keys [rev]} _] (= "r1" rev))]
              (upgrade! h (atom false) {:start-previous! (fn [])
                                        :put-back-core!  #(swap! put-back inc)}))]
      (is (= "r1" (:restored r)) (pr-str r))
      (is (zero? @put-back)))))

(deftest a-clutch-that-cannot-be-read-is-a-refusal-before-the-stop
  (let [stopped (atom false)
        r (with-redefs [release/nido-home (fn [] (throw (java.io.IOException. "home unreadable")))]
            (release/upgrade! {:from-dir "/nowhere" :rev "r2" :stop! #(reset! stopped true) :start! (fn [])
                               :rebuild! (fn [_]) :start-others! (constantly nil) :restore-others! (constantly nil)}))]
    (is (str/includes? (str (:refused r)) "home unreadable") (pr-str r))
    (is (false? @stopped) "nothing was stopped")))

(deftest a-dashboard-link-that-cannot-be-read-is-a-refusal-before-the-stop
  (let [{:keys [ps] :as h} (home! true) stopped (atom false)
        r (with-redefs [release/dashboard-release (fn [_] (throw (java.io.IOException. "link unreadable")))]
            (upgrade! h (atom false) {:stop! #(reset! stopped true)}))]
    (is (str/includes? (str (:refused r)) "link unreadable") (pr-str r))
    (is (false? @stopped) "nothing was stopped")
    (is (str/ends-with? (str (release/current-release ps)) "/r1") "current still names the release that ran")))

(deftest a-release-holds-the-libraries-its-deps-name-from-the-checkout
  ;; bb.edn and deps.edn name nido's own libraries by :local/root under libraries/: a release
  ;; without them cannot build its classpath, and neither the intake host nor the dashboard starts.
  (let [{:keys [ps from]} (home! false)]
    (fs/create-dirs (fs/path from "libraries" "dock" "src"))
    (spit (str (fs/path from "libraries" "dock" "deps.edn")) "{:paths [\"src\"]}")
    (let [dir (release/install-release! ps from "r3" nil)]
      (is (fs/exists? (fs/path dir "libraries" "dock" "deps.edn"))))))

(deftest a-refused-upgrade-starts-the-previous-core-as-it-ran
  ;; The forward start writes the core's definition as it renders now; what it wrote may be why the
  ;; new release does not serve, so the restore starts the previous core under what it ran with.
  (let [h (home! true) restored (atom false) started (atom [])
        r (with-redefs [release/serving? (fn [{:keys [rev]} _] (= "r1" rev))]
            (upgrade! h restored {:start!          #(swap! started conj :as-rendered-now)
                                  :start-previous! #(swap! started conj :as-it-ran)}))]
    (is (= {:restored "r1"} (select-keys r [:restored])) (pr-str r))
    (is (= [:as-rendered-now :as-it-ran] @started))
    (is @restored)))

(deftest without-a-start-previous-the-restore-starts-as-the-upgrade-did
  (let [h (home! true) started (atom 0)
        r (with-redefs [release/serving? (fn [{:keys [rev]} _] (= "r1" rev))]
            (upgrade! h (atom false) {:start! #(swap! started inc)}))]
    (is (= "r1" (:restored r)) (pr-str r))
    (is (= 2 @started))))

(deftest a-preflight-that-answers-why-refuses-before-the-stop
  (let [{:keys [ps] :as h} (home! true) stopped (atom false) asked (atom nil)
        r (upgrade! h (atom false) {:stop!      #(reset! stopped true)
                                    :preflight! (fn [dir] (reset! asked dir) "claude (claude is not on it)")})]
    (is (str/includes? (str (:refused r)) "release r2 would not pass its gate: claude (claude is not on it)")
        (pr-str r))
    (is (false? @stopped) "nothing was stopped")
    (is (str/ends-with? (str @asked) "/r2") "it asks about the release it installed")
    (is (str/ends-with? (str (release/current-release ps)) "/r1") "current still names the release that ran")))

(deftest a-preflight-that-throws-is-a-refusal-too
  (let [h (home! true) stopped (atom false)
        r (upgrade! h (atom false) {:stop! #(reset! stopped true)
                                    :preflight! (fn [_] (throw (ex-info "probe exploded" {})))})]
    (is (str/includes? (str (:refused r)) "probe exploded") (pr-str r))
    (is (false? @stopped))))

(deftest a-passing-preflight-lets-the-upgrade-go-live
  (let [h (home! true)
        r (with-redefs [release/serving? (constantly true)]
            (upgrade! h (atom false) {:preflight! (constantly nil)}))]
    (is (= {:live "r2"} r))))

(deftest the-gate-under-a-path-finds-each-command-on-that-path
  (let [bin  (str (fs/create-temp-dir {:prefix "bin"}))
        exe! (fn [n] (let [f (str (fs/path bin n))] (spit f "#!/bin/sh\nexit 0\n") (.setExecutable (io/file f) true) f))
        ran  (atom [])]
    (exe! "claude")
    (with-redefs [launch/call! (fn [argv opts] (swap! ran conj [argv (get-in opts [:env "PATH"])]) {:exit 0})]
      (testing "a command not on the PATH is named, and never run"
        (is (= [{:problem :not-on-path :what :codex :command "codex"}]
               (release/gate nil {:probes {:claude ["claude" "--version"] :codex ["codex" "--version"]}
                                  :path-env (str "/nowhere:" bin)})))
        (is (= [[[(str bin "/claude") "--version"] (str "/nowhere:" bin)]] @ran)
            "the one found runs by its path on that PATH, with that PATH"))
      (testing "a command found that does not answer"
        (with-redefs [launch/call! (fn [_ _] {:exit 1})]
          (is (= [{:problem :does-not-answer :what :claude}]
                 (release/gate nil {:probes {:claude ["claude" "--version"]} :path-env bin}))))))
    (testing "on-path"
      (is (= (str bin "/claude") (release/on-path "claude" (str "::/nowhere:" bin))))
      (is (nil? (release/on-path "claude" "/nowhere")))
      (spit (str (fs/path bin "plain")) "not executable")
      (is (nil? (release/on-path "plain" bin)) "a file that is not executable is not found"))))

;; ── the dashboard's own link ────────────────────────────────────────────────

(defn- checkout!
  "A checkout whose Surface source src/nido/ui/page.clj holds `text`."
  [text]
  (let [from (str (fs/create-temp-dir {:prefix "from"}))]
    (spit (str (fs/path from "deps.edn")) "{}")
    (spit (str (fs/path from "bb.edn")) "{}")
    (fs/create-dirs (fs/path from "src" "nido" "ui"))
    (spit (str (fs/path from "src" "nido" "ui" "page.clj")) text)
    from))

(defn- served-home!
  "A clutch home whose core, intake host and dashboard all run release r1 of a checkout whose
   Surface page holds `(def v :old)`: current and dashboard point at it, previous at nothing."
  []
  (let [home (str (fs/create-temp-dir {:prefix "dash"}))
        ps   (release/paths home)]
    (fs/create-dirs (:core ps))
    (let [r1 (release/install-release! ps (checkout! "(ns nido.ui.page)\n(def v :old)\n") "r1" nil)]
      (fs/create-sym-link (:current ps) r1)
      (fs/create-sym-link (:dashboard ps) r1)
      (spit (:release-file ps) (pr-str {:rev "r1" :pid 4242})))
    {:home home :ps ps}))

(defn- page-the-dashboard-loads [ps]
  (slurp (str (fs/path (:dashboard ps) "src" "nido" "ui" "page.clj"))))

(deftest a-surface-only-move-has-the-dashboard-load-the-landed-code
  ;; The in-place reload re-evaluated the dashboard's own classpath — the release's src/, which a
  ;; Surface-only landing never changed — so it could only serve the old code again. The move makes
  ;; the dashboard load the landed tree.
  (let [{:keys [home ps]} (served-home!)
        landed (checkout! "(ns nido.ui.page)\n(def v :landed)\n")]
    (is (str/includes? (page-the-dashboard-loads ps) ":old"))
    (let [r (release/move-dashboard! {:home home :from-dir landed :rev "r2"
                                      :restart! (fn []) :serves? (constantly true) :timeout-ms 10})]
      (is (= {:live "r2"} r))
      (is (str/includes? (page-the-dashboard-loads ps) ":landed") "the dashboard serves the landed code")
      (is (str/ends-with? (release/dashboard-release ps) "/r2"))
      (is (str/ends-with? (str (fs/read-link (:dashboard-previous ps))) "/r1")))))

(deftest a-dashboard-move-leaves-the-core-alone
  (let [{:keys [home ps]} (served-home!)
        landed  (checkout! "(ns nido.ui.page)\n(def v :landed)\n")
        core    (atom [])
        current (release/current-release ps)
        record  (slurp (:release-file ps))]
    (testing "a move that serves"
      (release/move-dashboard! {:home home :from-dir landed :rev "r2"
                                :stop! #(swap! core conj :stop) :start! #(swap! core conj :start)
                                :restart! (fn []) :serves? (constantly true) :timeout-ms 10})
      (is (= current (release/current-release ps)) "current still names the release the core runs")
      (is (not (fs/exists? (:previous ps))) "previous is not touched")
      (is (= record (slurp (:release-file ps))) "the core's release and pid are as they were")
      (is (empty? @core) "the core is never stopped or started"))
    (testing "a move that does not serve puts the dashboard back on the release it ran"
      (let [restarts (atom 0)
            answers  (atom [false true])
            r (release/move-dashboard! {:home home :from-dir (checkout! "(ns nido.ui.page)\n(def v :broken)\n") :rev "r3"
                                        :restart! #(swap! restarts inc)
                                        :serves? (fn [_] (let [a (first @answers)] (swap! answers rest) a))
                                        :timeout-ms 10})]
        (is (= "r2" (:restored r)) (pr-str r))
        (is (str/includes? (:why r) "did not serve on release r3") (pr-str r))
        (is (str/ends-with? (release/dashboard-release ps) "/r2") "the dashboard is back on the release it ran")
        (is (= 2 @restarts) "restarted onto the new release, then back onto the previous one")
        (is (= current (release/current-release ps)))
        (is (= record (slurp (:release-file ps))))))
    (testing "a dashboard that serves on neither is unrestored"
      (let [r (release/move-dashboard! {:home home :from-dir landed :rev "r4"
                                        :restart! (fn []) :serves? (constantly false) :timeout-ms 10})]
        (is (= "r2" (:unrestored r)) (pr-str r))
        (is (= current (release/current-release ps)))))
    (testing "a given :restore! puts the dashboard back, after its link, in place of :restart!"
      (let [restarts (atom 0)
            on       (atom nil)
            move!    (fn [restore!]
                       (release/move-dashboard! {:home home :from-dir landed :rev "r6"
                                                 :restart! #(swap! restarts inc) :restore! restore!
                                                 :serves? (constantly false) :timeout-ms 10}))]
        (is (= "r2" (:restored (move! #(do (reset! on (release/dashboard-release ps)) nil)))))
        (is (= 1 @restarts) "the rollback renders nothing anew")
        (is (str/ends-with? @on "/r2"))
        (let [r (move! (constantly "it stayed down"))]
          (is (= "r2" (:unrestored r)))
          (is (str/includes? (:why r) "it stayed down")))
        (let [r (move! #(throw (ex-info "manager refused" {})))]
          (is (= "r2" (:unrestored r)))
          (is (str/includes? (:why r) "manager refused")))))
    (testing "an install that fails moves nothing"
      (let [r (with-redefs [release/install-release! (fn [& _] (throw (ex-info "disk full" {})))]
                (release/move-dashboard! {:home home :from-dir landed :rev "r5"
                                          :restart! #(throw (ex-info "must not restart" {}))
                                          :serves? (constantly true)}))]
        (is (str/includes? (str (:refused r)) "disk full") (pr-str r))
        (is (str/ends-with? (release/dashboard-release ps) "/r2"))))))

(deftest an-upgrade-moves-the-dashboard-with-current-and-a-restore-moves-it-back
  (let [{:keys [home ps]} (served-home!)
        moved (checkout! "(ns nido.ui.page)\n(def v :surface)\n")]
    ;; a Surface-only landing left the dashboard alone on a release of its own
    (release/move-dashboard! {:home home :from-dir moved :rev "r2"
                              :restart! (fn []) :serves? (constantly true) :timeout-ms 10})
    (testing "a refused upgrade puts each link back where it was"
      (let [r (with-redefs [release/serving? (fn [{:keys [rev]} _] (= "r1" rev))]
                (release/upgrade! {:home home :from-dir (checkout! "(ns nido.ui.page)\n") :rev "r3" :timeout-ms 10
                                   :stop! (fn []) :start! (fn []) :rebuild! (fn [_])
                                   :start-others! (constantly nil) :restore-others! (constantly nil)}))]
        (is (= "r1" (:restored r)) (pr-str r))
        (is (str/ends-with? (release/current-release ps) "/r1"))
        (is (str/ends-with? (release/dashboard-release ps) "/r2") "the dashboard runs again what it ran")))
    (testing "an upgrade that goes live puts all three on one release"
      (let [r (with-redefs [release/serving? (constantly true)]
                (release/upgrade! {:home home :from-dir (checkout! "(ns nido.ui.page)\n") :rev "r4" :timeout-ms 10
                                   :stop! (fn []) :start! (fn []) :rebuild! (fn [_])
                                   :start-others! (constantly nil) :restore-others! (constantly nil)}))]
        (is (= {:live "r4"} r))
        (is (= (release/current-release ps) (release/dashboard-release ps)))
        (is (str/ends-with? (release/dashboard-release ps) "/r4"))
        (is (str/ends-with? (str (fs/read-link (:dashboard-previous ps))) "/r2"))))))

(deftest a-clutch-without-the-dashboards-link-reads-currents-release
  (let [{:keys [ps] :as h} (home! true)]
    (is (not (fs/exists? (:dashboard ps))))
    (is (= (release/current-release ps) (release/dashboard-release ps)))
    (testing "and a restore leaves the dashboard on the release current runs again"
      (let [r (with-redefs [release/serving? (fn [{:keys [rev]} _] (= "r1" rev))]
                (upgrade! h (atom false) {}))]
        (is (= "r1" (:restored r)) (pr-str r))
        (is (str/ends-with? (release/dashboard-release ps) "/r1"))))))
