(ns nido.coordinator.control.release-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.control.release :as control-release]
            [nido.core.release :as release]
            [nido.platform.clutch :as clutch]
            [nido.platform.jj :as jj]
            [nido.platform.kept-run :as kept-run]
            [nido.platform.launch :as launch]
            [nido.test.repos :as repos]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(def ^:private paths release/paths)

(defn- commit-id [dir r] (sh! dir "jj" "log" "--no-graph" "--ignore-working-copy" "-r" r "-T" "commit_id"))

(defn- build!
  "Under `root`: a checkout `co` cloned from an origin whose main then gained `n` commits, fetched."
  [root n]
  (let [origin (str (fs/path root "origin.git"))
        seed   (str (fs/path root "seed"))
        co     (str (fs/path root "co"))]
    (sh! root "git" "init" "--bare" "-b" "main" origin)
    (sh! root "jj" "git" "clone" origin seed)
    (spit (str (fs/path seed "a.txt")) "a")
    (sh! seed "jj" "commit" "-m" "base")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")
    (sh! root "jj" "git" "clone" origin co)
    (dotimes [i n]
      (spit (str (fs/path seed (str "f" i))) "x")
      (sh! seed "jj" "commit" "-m" (str "c" i)))
    (when (pos? n)
      (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
      (sh! seed "jj" "git" "push" "-b" "main")
      (sh! co "jj" "git" "fetch"))))

(defn- source!
  "The test's own copy of what `build!` makes of `n`; answers the checkout and the main commit it
   was cloned at."
  [n]
  (let [root (repos/copy! [::source n] #(build! % n))
        co   (str (fs/path root "co"))]
    {:co co :base (commit-id co (str "main@origin" (apply str (repeat n "-"))))
     :home (str (fs/path root "home"))}))

(defn- with-release
  "Run `f` with a home whose current release records `base` (none when nil), its source `co`."
  [{:keys [home co]} base f]
  (let [ps (release/paths home)
        from (str (fs/create-temp-dir))
        _   (spit (str (fs/path from "deps.edn")) "{}")
        rel (release/install-release! ps from "r1" base)]
    (fs/create-dirs (:core ps))
    (fs/create-sym-link (:current ps) rel)
    (with-redefs [release/paths       (fn ([] ps) ([h] (paths h)))
                  release/release-source  (fn [dir] (when (= (str dir) (str rel)) co))]
      (f))))

(deftest a-release-behind-main-reads-how-far
  (let [{:keys [base] :as s} (source! 2)]
    (with-release s base
      (fn []
        (let [r (control-release/standing)]
          (is (= :read (:reading r)) (pr-str r))
          (is (= 2 (:behind r)))
          (is (= "r1" (:release r)))
          (is (= base (:base r))))))))

(deftest a-release-at-main-reads-current-only-while-fresh
  (let [{:keys [co] :as s} (source! 0)
        main (commit-id co "main@origin")]
    (with-release s main
      (fn []
       (with-redefs [control-release/op-log-fetched-at (constantly nil)]
        (testing "no fetch is known yet: 0 behind, not fresh — and one is started"
          (let [r (control-release/standing)]
            (is (= 0 (:behind r)))
            (is (false? (:fresh r)))))
        (testing "once the background fetch succeeded, it reads fresh"
          (let [deadline (+ (System/currentTimeMillis) 20000)]
            (loop []
              (when (and (not (:fresh (control-release/standing))) (< (System/currentTimeMillis) deadline))
                (Thread/sleep 100) (recur))))
          (is (true? (:fresh (control-release/standing))))))))))

(deftest a-fetch-of-origin-made-anywhere-in-nido-makes-the-reading-fresh
  (let [{:keys [co] :as s} (source! 0)
        main (commit-id co "main@origin")]
    (with-release s main
      (fn []
        (with-redefs [control-release/op-log-fetched-at (constantly nil)]
          (testing "a fetch that changed nothing, as the update makes, records no jj operation"
            (is (zero? (:exit (jj/fetch-origin! co))))
            (is (true? (:fresh (control-release/standing))))))))))

(deftest the-first-part-that-cannot-be-read-is-named
  (let [s (source! 0)]
    (with-release s nil
      (fn []
        (is (= {:reading :unreadable :part :base :release "r1"} (dissoc (control-release/standing) :why))
            "a release from before releases recorded a base")))
    (with-redefs [release/paths (fn ([] (paths (str (fs/create-temp-dir)))) ([h] (paths h)))]
      (is (= :release (:part (control-release/standing)))))
    (with-release (assoc s :co (str (fs/create-temp-dir)) :home (str (fs/create-temp-dir))) "abc"
      (fn [] (is (= :source (:part (control-release/standing))))))))

(deftest the-part-that-threw-is-the-one-named
  (let [s (source! 0)]
    (with-release s "abc"
      (fn []
        (with-redefs [release/release-base (fn [_] (throw (ex-info "base unreadable" {})))]
          (is (= {:reading :unreadable :part :base :release "r1"} (dissoc (control-release/standing) :why))))
        (with-redefs [release/release-source (fn [_] (throw (ex-info "mark unreadable" {})))]
          (is (= {:reading :unreadable :part :source :release "r1"} (dissoc (control-release/standing) :why))))))))

(deftest only-a-fetch-of-origin-is-evidence-origin-was-fetched
  (let [f #'control-release/fetched-origin?]
    (is (f "fetch from git remote(s) origin"))
    (is (f "fetch from git remote(s) upstream,origin"))
    (is (not (f "fetch from git remote(s) upstream")))
    (is (not (f "fetch from git remote(s) originals")))
    (is (not (f "rebase commit abc")))))

(defn- outcome-of [lines exit running]
  (#'control-release/read-outcome "/u/x.log" {:lines lines :exit exit :running running}))

(deftest an-update-is-read-from-its-kept-lines
  (is (= :running (:outcome (outcome-of ["update · fetching origin"] nil true))))
  (is (= :unknown (:outcome (outcome-of ["update · fetching origin"] nil false)))
      "a process that ended without its exit line is never read as running")
  (is (= {:outcome :refused :log "/u/x.log" :why "a — NOT undone: x" :checkout-back false}
         (outcome-of ["update · rebasing onto origin's main abc" "update · checkout NOT put back · its failed rebase could not be undone"
                      "update REFUSED · a — NOT undone: x" "update exited · 1"] 1 false))
      "a refusal whose rebase was not undone says the checkout is not where it stood")
  (is (= {:outcome :refused :log "/u/x.log" :why "origin could not be fetched: denied" :checkout-back true}
         (outcome-of ["update · fetching origin" "update REFUSED · origin could not be fetched: denied" "update exited · 1"] 1 false)))
  (is (= {:outcome :upgraded :log "/u/x.log" :release "r2"}
         (outcome-of ["update · upgrading from /c" "core upgraded: release r2 is live, with the intake host and the dashboard" "update exited · 0"] 0 false)))
  (is (= {:outcome :restored :log "/u/x.log" :release "r1" :why "r2 did not bind — in time" :checkout-back true}
         (outcome-of ["update · upgrading from /c" "core upgrade REFUSED — r2 did not bind — in time — restored r1"
                      "update · checkout put back · reverted its rebase op" "update exited · 1"] 1 false)))
  (is (= {:outcome :kept :log "/u/x.log" :release "r1" :why "the board's data could not be prepared: a — b" :checkout-back true}
         (outcome-of ["update · upgrading from /c" "core upgrade REFUSED — the board's data could not be prepared: a — b — r1 goes on"
                      "update · checkout put back · reverted its rebase op" "update exited · 1"] 1 false)))
  (is (= {:outcome :unrestored :log "/u/x.log" :release "r1" :why "x; dashboard did not serve" :checkout-back false}
         (outcome-of ["update · upgrading from /c" "core upgrade FAILED — x; dashboard did not serve — previous r1 not restored"
                      "update · checkout NOT put back · reverting its rebase op failed: e" "update exited · 1"] 1 false)))
  (is (= :unknown (:outcome (outcome-of ["update · upgrading from /c" "Exception in thread" "update exited · 1"] 1 false)))
      "an upgrade that threw before its verdict is never read as upgraded"))

(def ^:private landed "0123456789abcdef0123456789abcdef01234567")
(def ^:private not-upgraded "land · core not upgraded · FAILED · the core upgrade refused: r2 did not serve")

(defn- landing-upgrade-of
  "What landing-upgrade answers for `landed` where `runs`, each [started-at & lines], are the kept
   upgrade runs, one that only makes its data marked :prepare, and the services run the releases `core` and `dashboard`."
  [{:keys [core dashboard]} & runs]
  (let [home (str (fs/create-temp-dir {:prefix "upg-home"}))
        file (fn [prepare? at]
               (let [dir (fs/path (:core (paths home)) (if prepare? "landing-prepares" "landing-upgrades"))]
                 (fs/create-dirs dir)
                 (str (fs/path dir (str at "-aaaaaaaaaaaa.log")))))]
    (doseq [[at & lines] runs :let [prepare? (= :prepare (first lines))]]
      (spit (file prepare? at) (str (str/join "\n" (cond-> lines prepare? rest)) "\n")))
    (with-redefs [release/paths             (constantly (paths home))
                  release/current-release   (constantly core)
                  release/dashboard-release (constantly dashboard)
                  release/release-base      {"/r/old" "a0" "/r/past" "d2" "/r/odd" "e3"}
                  release/release-source    (constantly "/src/nido")
                  jj/jj!                    (fn [_ & args]
                                              (condp #(str/ends-with? %2 %1) (nth args (inc (.indexOf (vec args) "-r")))
                                                "& ::d2" {:exit 0 :out landed :err ""}
                                                "& ::a0" {:exit 0 :out "" :err ""}
                                                {:exit 1 :out "" :err "no such revision"}))]
      (some-> (control-release/landing-upgrade (subs landed 0 12)) (update :log #(str (fs/file-name %)))))))

;; [an-upgrade-is-read-for-its-landing]
(deftest an-upgrade-that-did-not-complete-is-read-for-its-landing
  (let [went  (partial landing-upgrade-of {:core "/r/old" :dashboard "/r/old"})
        pays  (str "land · pays ffffffffffffffff " landed)
        words (fn [& lines] (:words (went (into [90 pays] lines))))
        bad   [90 pays not-upgraded "  way out" "upgrade exited · 1"]]
    (is (nil? (went)) "no upgrade yet")
    (is (= {:words "core not upgraded · FAILED · the core upgrade refused: r2 did not serve" :log "90-aaaaaaaaaaaa.log"}
           (went bad))
        "a run that pays it, whatever commit its file is named for")
    (is (nil? (went [90 pays "land · core upgraded onto 0123456789ab" "upgrade exited · 0"])))
    (is (nil? (went bad [200 pays "land · core upgraded onto ffffffffffff" "upgrade exited · 0"])) "a later run that paid it too")
    (is (nil? (went [200 "land · pays eeeeeeeeeeeeeeee" not-upgraded "upgrade exited · 1"])) "one that pays others, though it started later")
    (is (nil? (went [200 not-upgraded "upgrade exited · 1"])) "one that names nothing it pays")
    (is (= "300-aaaaaaaaaaaa.log" (:log (went bad [300 pays not-upgraded "upgrade exited · 1"]))) "the newest speaks")
    (testing "one whose data could not be made speaks for the landings it failed, and one that made it says nothing"
      (let [failed [300 :prepare pays "land · core not upgraded · the board's data could not be prepared: x" "upgrade exited · 1"]]
        (is (= "core not upgraded · the board's data could not be prepared: x" (:words (went failed)) (:words (went bad failed)))))
      (is (nil? (went [300 :prepare "land · the board's data for ffffffffffff is ready" "upgrade exited · 0"]))))
    (testing "one that skipped the upgrade put the services nowhere, though it exited zero"
      (is (= "core not upgraded · no checkout" (words "land · core not upgraded · no checkout" "upgrade exited · 0"))))
    (testing "one that says no reason is said by its last line"
      (is (= "Killed" (words "Killed" "upgrade exited · 137"))))
    (testing "one that ended with no exit recorded has no words of its own"
      (is (= "the upgrade ended without saying how" (words "land · putting the services onto 0123456789ab"))))
    (testing "one that still runs says nothing"
      (with-redefs [kept-run/outcome (fn [_ _] {:lines [pays] :exit nil :running true})]
        (is (nil? (went bad)))))))

(deftest a-failed-upgrade-is-said-no-more-once-the-services-run-the-landing
  (let [said? (fn [alone core dashboard]
                (some? (landing-upgrade-of {:core core :dashboard dashboard}
                                           [90 (str "land · pays " alone landed) not-upgraded "upgrade exited · 1"])))]
    (is (true? (said? "" "/r/old" "/r/old")))
    (is (false? (said? "" "/r/past" "/r/past")) "whoever put them there")
    (is (true? (said? "" "/r/old" "/r/past")) "the dashboard alone is not the services")
    (is (false? (said? "the dashboard alone · " "/r/old" "/r/past")) "but is all this upgrade was to move")
    (is (true? (said? "" "/r/none" "/r/odd")) "no base recorded, or one jj does not know, is not said to hold it")
    (is (true? (said? "" nil nil)))))

(deftest how-each-service-stands-to-a-landing-is-asked-by-ancestry
  (let [at (fn [core dashboard & [in]]
                 (with-redefs [release/paths             (constantly {})
                               release/current-release   (constantly core)
                               release/dashboard-release (constantly dashboard)
                               release/release-base      {"/r/old" "a0" "/r/past" "d2" "/r/odd" "e3" "/r/on" landed}
                               jj/jj!                    (fn [dir & args]
                                                           (cond (not= "/checkout" dir)              {:exit 1 :out "" :err "not here"}
                                                                 (some #{(str landed " & ::" landed)} args) {:exit 0 :out landed :err ""}
                                                                 (some #{(str landed " & ::d2")} args) {:exit 0 :out landed :err ""}
                                                                 (some #{(str landed " & ::a0")} args) {:exit 0 :out "" :err ""}
                                                                 :else                               {:exit 1 :out "" :err "no such revision"}))]
                   (try (control-release/services-at landed [:core :dashboard] (or in (constantly "/checkout")))
                        (catch Exception e (ex-message e)))))]
    (is (= {:core "d2" :dashboard landed} (at "/r/past" "/r/on")) "a base past the landing holds it, though it is another commit")
    (is (= {:core nil :dashboard "d2"} (at "/r/old" "/r/past")) "each on its own")
    (is (= {:core nil :dashboard nil} (at nil "/r/none")) "no release, or one that records no base")
    (is (= "no such revision" (at "/r/odd" "/r/old")) "what cannot be read is said, never answered")
    (is (= "the release records no checkout" (at "/r/past" "/r/past" (constantly nil))))))

(deftest an-update-is-started-as-a-kept-run-and-refused-while-one-runs
  (let [home (str (fs/create-temp-dir {:prefix "upd-home"}))
        started (atom [])]
    (with-redefs [release/paths        (fn ([] (paths home)) ([h] (paths h)))
                  launch/operator-enclosure (constantly {:id "op-1" :class :operator})
                  release/current-release (constantly "/rel/r1")
                  release/release-source   (fn [dir] (when (= "/rel/r1" dir) "/src/nido"))
                  kept-run/start!      (fn [spec] (swap! started conj spec) (spit (:log spec) "update · fetching origin\n") nil)
                  kept-run/outcome     (fn [_ _] {:lines ["update · fetching origin"] :exit nil :running true})]
      (let [{:keys [log]} (control-release/update!)]
        (is (str/starts-with? log (str home "/updates/")))
        (is (= ["bb" "--config" "/src/nido/bb.edn" "nido:core:update"] (:argv (first @started))))
        (is (= "update" (:label (first @started))))
        (is (= "op-1" (:id (:enclosure (first @started)))) "in its clutch's operator Enclosure")
        (is (= :running (:outcome (control-release/last-update))))
        (is (:refused (control-release/update!)) "a second is refused while the first runs")
        (is (= 1 (count @started)))))))

(deftest two-requests-at-once-start-one-update
  (let [home    (str (fs/create-temp-dir {:prefix "upd-race"}))
        started (atom #{})]
    (with-redefs [release/paths           (fn ([] (paths home)) ([h] (paths h)))
                  launch/operator-enclosure (constantly {:id "op-1" :class :operator})
                  release/current-release (constantly "/rel/r1")
                  release/release-source  (fn [dir] (when (= "/rel/r1" dir) "/src/nido"))
                  ;; A start that takes a while to record its process, as a real one does.
                  kept-run/start!         (fn [spec] (Thread/sleep 300) (swap! started conj (:log spec)) nil)
                  kept-run/outcome        (fn [log _] {:lines [] :exit nil :running (contains? @started log)})]
      (let [rs (mapv deref (doall (repeatedly 2 #(future (control-release/update!)))))]
        (is (= 1 (count @started)) (pr-str rs))
        (is (= 1 (count (filter :refused rs))) (pr-str rs))))))

;; ── what a clutch follows ───────────────────────────────────────────────────

(defn- build-tagged!
  "Fill `root` with an origin with two commits on main, its first tagged on origin with every name
   of `tags` and its second untagged, and a checkout `co` of it, fetched."
  [tags root]
  (let [origin (str (fs/path root "origin.git"))
        seed   (str (fs/path root "seed"))]
    (sh! root "git" "init" "--bare" "-b" "main" origin)
    (sh! root "jj" "git" "clone" origin seed)
    (spit (str (fs/path seed "a.txt")) "a")
    (sh! seed "jj" "commit" "-m" "one")
    (spit (str (fs/path seed "b.txt")) "b")
    (sh! seed "jj" "commit" "-m" "two")
    (sh! seed "jj" "bookmark" "set" "main" "-r" "@-")
    (sh! seed "jj" "git" "push" "-b" "main")
    (doseq [t tags]
      (sh! seed "jj" "tag" "set" t "-r" "@--")
      (sh! seed "jj" "git" "push" "--tag" (str "exact:" t)))
    (sh! root "jj" "git" "clone" origin (str (fs/path root "co")))))

(defn- tagged!
  "A test's own copy of a checkout of an origin with two commits on main, its first tagged on
   origin with every name of `tags` and its second untagged, built once a process for each `tags`;
   answers the checkout and both commits."
  [tags]
  (let [root (repos/copy! [::tagged tags] (partial build-tagged! tags))
        co   (str (fs/path root "co"))]
    {:co co :first (commit-id co "main@origin-") :main (commit-id co "main@origin")}))

(def ^:private satellite [:clutch {:name "devbox" :home "/tmp/x" :band [1 2] :mothership? false}])
(def ^:private mothership [:clutch {:name "mothership" :home "/tmp/y" :band [1 2] :mothership? true}])

(deftest the-mothership-follows-main
  (let [{:keys [co]} (tagged! ["release/2026-12-16-1"])]
    (with-redefs [clutch/current (constantly mothership)]
      (is (= "main@origin" (control-release/target co))))
    (with-redefs [clutch/current (constantly [:legacy "/tmp/z"])]
      (is (= "main@origin" (control-release/target co))))))

(deftest every-other-clutch-follows-the-newest-release-tag
  (let [{:keys [co]} (tagged! ["release/2026-12-09-7" "release/2026-12-16-2" "release/2026-12-16-10"
                               "release/2026-12-15-30" "v9.9"])]
    (with-redefs [clutch/current (constantly satellite)]
      (is (= "release/2026-12-16-10" (control-release/target co)) "by date, then n — never main"))))

(deftest a-clutch-following-releases-with-none-has-no-target
  (let [{:keys [co] :as s} (tagged! [])]
    (with-redefs [clutch/current (constantly satellite)]
      (is (nil? (control-release/target co)))
      (with-release {:home (str (fs/create-temp-dir)) :co co} (commit-id co "main@origin-")
        (fn []
          (let [r (control-release/standing)]
            (is (= :unreadable (:reading r)) (pr-str r))
            (is (= :main (:part r)))))))
    s))

(deftest a-release-following-clutch-is-behind-the-tag-not-main
  (let [{:keys [co first main]} (tagged! ["release/2026-12-16-1"])]
    (with-redefs [clutch/current (constantly satellite)]
      (with-release {:home (str (fs/create-temp-dir)) :co co} (commit-id co "main@origin--")
        (fn []
          (let [r (control-release/standing)]
            (is (= :read (:reading r)) (pr-str r))
            (is (= "release/2026-12-16-1" (:target r)))
            (is (= first (:main r)))
            (is (= main (:origin-main r)) "and still says where origin's main is")
            (is (= 1 (:behind r)) "one commit to the release, though main is two ahead")))))))

(deftest a-local-tag-that-moved-does-not-move-the-target
  (let [{:keys [co first main]} (tagged! ["release/2026-12-16-1"])]
    (sh! co "jj" "tag" "set" "release/2026-12-16-1" "-r" "main@origin" "--allow-move")
    (is (= main (commit-id co "release/2026-12-16-1")) "the local tag now names main")
    (with-redefs [clutch/current (constantly satellite)]
      (with-release {:home (str (fs/create-temp-dir)) :co co} (commit-id co "main@origin--")
        (fn []
          (let [r (control-release/standing)]
            (is (= :read (:reading r)) (pr-str r))
            (is (= first (:main r)) "origin's release, not the local tag")
            (is (= 1 (:behind r)))))))))

(deftest a-release-from-a-jj-checkout-records-the-base-it-derives
  ;; [release-knows-its-base]: the base is derived at install, whatever the caller hands in.
  (let [{:keys [co base home]} (source! 0)
        ps (release/paths home)]
    (testing "a caller's other commit is not recorded"
      (is (= base (release/release-base (release/install-release! ps co "r1" (apply str (repeat 40 "f")))))))
    (testing "nor is a base the caller omits left out"
      (is (= base (release/release-base (release/install-release! ps co "r2" nil)))))))
