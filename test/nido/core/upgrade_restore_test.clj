(ns nido.core.upgrade-restore-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.release :as release]
            [nido.executor.registry :as registry]
            [nido.platform.launch :as launch]
            [tasks.nido-commit-gate]))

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

(deftest a-core-hands-its-runs-the-commit-gate-or-does-not-serve
  (let [asked (atom nil)
        with  (fn [r] (with-redefs [launch/call! (fn [argv _] (reset! asked argv) (if (fn? r) (r) r))]
                        (release/commit-gate-hooks "/n" nil)))
        doc   (with-out-str (tasks.nido-commit-gate/settings-cmd))]
    (testing "what nido's own verb prints is what every run carries"
      (let [h (with {:exit 0 :out doc})]
        (is (= ["bb" "--config" "/n/bb.edn" "nido:commit:gate:settings"] @asked))
        (is (= "Bash" (get-in h [:PreToolUse 0 :matcher])))
        (is (str/includes? (get-in h [:PreToolUse 0 :hooks 0 :command]) "nido:commit:gate"))))
    (testing "no gate is nil, never an empty one"
      (is (nil? (with {:exit 1 :out doc})))
      (is (nil? (with {:exit 0 :out ""})))
      (is (nil? (with {:exit 0 :out "{\"hooks\":{}}"})))
      (is (nil? (with {:timed-out true})))
      (is (nil? (with #(throw (ex-info "not started" {}))))))
    (is (= @asked (:commit-gate (release/gate-probes "/n" nil))) "an upgrade asks for it before it stops anything")))

(deftest a-core-that-reads-no-gate-refuses-and-the-restore-says-so
  (let [start-gate @#'release/start-gate]
    (is (= {:refused [{:problem :no-commit-gate}]} (start-gate [] (constantly nil))))
    (is (= {:hooks {:PreToolUse [1]}} (start-gate [] (constantly {:PreToolUse [1]}))))
    (is (= {:refused [:p]} (start-gate [:p] #(throw (ex-info "never asked" {}))))))
  (let [{:keys [ps] :as h} (home! true)
        log  (io/file (:core ps) "core.log")
        _    (spit log "nido.core.release: gate refused: [an older start]\n")
        r (with-redefs [release/serving? (fn [{:keys [rev]} _] (= "r1" rev))]
            (upgrade! h (atom false)
                      {:start! #(spit log "nido.core.release: gate refused: [{:problem :no-commit-gate}]\n" :append true)
                       :start-previous! (fn [])}))]
    (is (= "r1" (:restored r)) (pr-str r))
    (is (str/includes? (:why r) ":no-commit-gate") (pr-str r))
    (is (not (str/includes? (:why r) "older start")))))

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

(deftest the-settings-of-a-units-turn-refuse-a-raw-merge
  ;; From the verb that prints the gate to the settings the executor writes, run as the host runs
  ;; them: a verb left out of any step would let the merge through, and nothing else would say so.
  (let [doc  (with-out-str (tasks.nido-commit-gate/settings-cmd))
        gate (with-redefs [launch/call! (fn [_ _] {:exit 0 :out doc})] (release/commit-gate-hooks "/n" nil))
        dir  (str (fs/create-temp-dir))]
    (try
      (let [{:keys [files argv]} ((:launch (:claude (registry/executors {:hooks gate})))
                                  {:job-dir dir :dir dir :attempt 1 :spec {:instructions "i"}})
            settings (json/read-str (get files (second (drop-while #(not= "--settings" %) argv))) :key-fn keyword)
            commands (for [{:keys [matcher hooks]} (get-in settings [:hooks :PreToolUse])
                           :when (= "Bash" matcher), h hooks] (:command h))
            run      (fn [env command]
                       (let [r (p/shell {:in (json/write-str {:tool_name "Bash" :cwd dir :tool_input {:command command}})
                                         :out :string :err :string :continue true :extra-env env}
                                        "sh" "-c" (first commands))]
                         [(:exit r) (:err r)]))
            unit     {"NIDO_CORE_WS" "nido/ws-none" "NIDO_CORE_UNIT" "u"}]
        (is (= 1 (count commands)) "the gate is the one hook on Bash")
        (let [[exit why] (run unit "gh pr merge 12 --squash")]
          (is (= 2 exit) "the code that blocks a command")
          (is (str/includes? why "gh pr merge is the person's to do")))
        (is (= 2 (first (run unit "bb nido:land"))))
        (is (= 0 (first (run unit "gh pr view 12"))) "a read runs"))
      (finally (fs/delete-tree dir)))))

(deftest a-release-is-kept-only-once-it-goes-on-from-its-readings
  (let [store "groups-1-aa.db"
        file  (fn [ps & more] (apply io/file (:core ps) more))
        put!  (fn [f v] (io/make-parents f) (spit f v))
        ;; an upgrade to a core that writes `said` of its readings
        run   (fn [said & {:keys [shared? overrides]}]
                (let [{:keys [ps] :as h} (home! true) others (atom 0) started (atom []) restored (atom false)
                      where (if shared? "readings" "readings-next")]
                  (put! (file ps where store) "")
                  (put! (file ps where (str store ".whole")) "")
                  (put! (file ps "readings" "groups-1-bb.db") "")
                  (release/readings-prepared! ps "c2")
                  (put! (file ps "derivation.edn") (pr-str {:pid 1 :state :running :making? false}))
                  (let [r (with-redefs [release/serving? (constantly true)]
                            (upgrade! h restored
                                      (merge {:readings store :timeout-ms 600
                                              :start! (fn []
                                                        (swap! started conj (fs/file-name (release/current-release ps)))
                                                        (spit (:release-file ps) (pr-str {:rev "r2" :pid 2}))
                                                        (when said (put! (file ps "derivation.edn") (pr-str (assoc said :pid 2)))))
                                              ;; the one put back has none either, and is not asked
                                              :start-previous! (fn []
                                                                 (swap! started conj (fs/file-name (release/current-release ps)))
                                                                 (spit (:release-file ps) (pr-str {:rev "r1" :pid 3}))
                                                                 (put! (file ps "derivation.edn") (pr-str {:pid 3 :state :catching-up :making? true})))
                                              :start-others! (fn [] (swap! others inc) nil)}
                                             overrides)))]
                    {:r r :others @others :started @started :stands? (release/readings-stand? ps store)
                     :prepared? (release/readings-prepared? ps "c2") :old? (.exists (file ps "readings" "groups-1-bb.db"))})))
        back  (fn [why] {:r {:restored "r1" :why why} :others 0 :started ["r2" "r1"] :stands? false :prepared? false :old? true})]
    (testing "one that goes on from it is kept"
      (is (= {:r {:live "r2"} :others 1 :started ["r2"] :stands? true :prepared? true :old? true}
             (run {:state :catching-up :making? false}))))
    (testing "one that does not is put back once, with why, and its store stands as ready no longer"
      (is (= (back "release r2 had to make the board's data again") (run {:state :catching-up :making? true})))
      (is (= (back "release r2 could not open the board's data: it broke") (run {:state :failed :failure {:why "it broke"}}))))
    (testing "what the core before it wrote is not its word"
      (is (= (back "release r2 did not say within 0 s whether it has the board's data") (run nil))))
    (testing "a store that is the previous release's too is left to it"
      (is (:stands? (run {:state :catching-up :making? true} :shared? true))))
    (testing "where the person goes without, it is not asked"
      (is (= {:live "r2"} (:r (run {:state :catching-up :making? true} :overrides {:readings nil})))))))
