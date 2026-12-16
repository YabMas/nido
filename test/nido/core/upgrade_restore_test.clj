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
