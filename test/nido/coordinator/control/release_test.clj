(ns nido.coordinator.control.release-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.control.release :as control-release]
            [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {})))
    (str/trim out)))

(defn- source!
  "An origin whose main then gained `n` commits, and an origin store (`runtime/origin-store`) that
   fetched it; answers the origin, the store and the main commit the release was built at."
  [n]
  (let [root   (fs/create-temp-dir {:prefix "standing"})
        origin (str (fs/path root "origin.git"))
        seed   (str (fs/path root "seed"))
        store  (str (fs/path root "ctl" "origin.git"))
        commit! (fn [msg] (sh! seed "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "--allow-empty" "-m" msg))]
    (sh! root "git" "init" "-q" "--bare" "-b" "main" origin)
    (sh! root "git" "init" "-q" "-b" "main" seed)
    (commit! "base")
    (sh! seed "git" "push" "-q" origin "main")
    (let [base (sh! seed "git" "rev-parse" "HEAD")]
      (dotimes [i n] (commit! (str "c" i)))
      (when (pos? n) (sh! seed "git" "push" "-q" origin "main"))
      {:origin origin :store store :base base :home (str (fs/path root "home"))})))

(def ^:private ^:dynamic *current*
  "The clutch the release under test runs for: the mothership, which follows nido's main."
  [:clutch {:name "m" :home "/h" :band [1 2] :mothership? true}])

(defn- with-release
  "Run `f` in a container whose image is release `rel` (the commit it was built from), carrying
   `origin` as nido's origin, with its origin store at `store`, its home `home`, for the clutch
   `*current*` names."
  [{:keys [home origin store]} rel f]
  (let [paths release/paths
        ps    (paths home)]
    (fs/create-dirs (:core ps))
    (with-redefs [release/paths                    (fn ([] ps) ([h] (paths h)))
                  control-release/running-release  (constantly rel)
                  runtime/origin-store             store
                  runtime/origin-url               (constantly origin)
                  clutch/current                   (constantly *current*)]
      (f))))

(defn- fetched! [s] (with-release s nil #(runtime/fetch-origin! launch/call!)))

(deftest a-release-behind-main-reads-how-far
  (let [{:keys [base] :as s} (source! 2)
        rel (subs base 0 12)]
    (is (nil? (fetched! s)))
    (with-release s rel
      (fn []
        (let [r (control-release/standing)]
          (is (= :read (:reading r)) (pr-str r))
          (is (= 2 (:behind r)) "the release image's commit, counted against nido's main in the origin store")
          (is (= rel (:release r) (:base r)))
          (is (true? (:fresh r)) "fetched just now"))))))

(deftest a-release-at-main-reads-current-only-while-fresh
  (let [{:keys [base store] :as s} (source! 0)]
    (with-release s (subs base 0 12)
      (fn []
        (testing "no fetch is known yet: main unread — and one is started"
          (is (= :main (:part (control-release/standing)))))
        (testing "once the background fetch succeeded, it reads current and fresh"
          (let [deadline (+ (System/currentTimeMillis) 20000)]
            (loop []
              (when (and (not (:fresh (control-release/standing))) (< (System/currentTimeMillis) deadline))
                (Thread/sleep 100) (recur))))
          (let [r (control-release/standing)]
            (is (true? (:fresh r)))
            (is (= 0 (:behind r)))
            (is (= store (:source r)) "read from the origin store, never a checkout")))))))

(deftest the-first-part-that-cannot-be-read-is-named
  (let [s (source! 0)]
    (fetched! s)
    (with-release s nil
      (fn [] (is (= {:reading :unreadable :part :release} (dissoc (control-release/standing) :why))
                 "a container of no release image")))
    (with-release s "dev"
      (fn [] (is (= {:reading :unreadable :part :base :release "dev"} (dissoc (control-release/standing) :why))
                 "an image built from no commit")))
    (with-release (assoc s :store (str (fs/create-temp-dir) "/none.git")) "abcdef123456"
      (fn [] (is (= :main (:part (control-release/standing))) "an origin store that holds no main yet")))
    (with-release s "abcdef123456"
      (fn [] (is (= {:reading :unreadable :part :base :release "abcdef123456"} (dissoc (control-release/standing) :why))
                 "a commit the store does not know")))))

(deftest the-origin-is-the-images-never-a-checkouts
  (testing "a release carrying no origin fetches nothing"
    (with-redefs [runtime/origin-url (constantly nil)]
      (is (re-find #"carries no origin" (str (runtime/fetch-origin! launch/call!))))))
  (testing "what main holds is read from the store alone: a commit main does not hold is none"
    (let [{:keys [base] :as s} (source! 1)]
      (fetched! s)
      (with-release s nil
        (fn []
          (is (= base (runtime/origin-commit launch/call! base)) "main holds its base")
          (is (nil? (runtime/origin-commit launch/call! "0000000000000000000000000000000000000000")))
          (let [dest (str (fs/create-temp-dir) "/x")]
            (spit (str (:origin s) ".unused") "")
            (is (re-find #"failed" (str (runtime/export-origin! launch/call! base dest)))
                "a commit with no bb.edn is no release source")))))))

(deftest an-upgrade-is-read-from-its-log-and-exit
  (let [o #(control-release/read-outcome "/u/x.log" %1 %2 %3)]
    (is (= {:outcome :running :log "/u/x.log"} (o ["building"] nil 1000)))
    (is (= :unknown (:outcome (o ["building"] nil (* 91 60 1000)))) "an upgrade silent past the follower's wait")
    (is (= {:outcome :upgraded :log "/u/x.log" :release "abc"}
           (o ["core upgraded: release abc is live, with the intake host and the dashboard"] 0 5)))
    (is (= {:outcome :refused :log "/u/x.log" :why "an upgrade runs"}
           (o ["core upgrade REFUSED — an upgrade runs — nothing was stopped"] 1 5)))
    (is (= {:outcome :refused :log "/u/x.log" :why "an earlier upgrade was cut off; it is put back now"}
           (o ["core upgrade REFUSED — an earlier upgrade was cut off; it is put back now — this upgrade itself stopped nothing"] 1 5)))
    (is (= {:outcome :restored :log "/u/x.log" :release "old" :why "it did not serve"}
           (o ["core upgrade REFUSED — it did not serve — restored old"] 1 5)))
    (is (= {:outcome :unrestored :log "/u/x.log" :release nil :why "boom"}
           (o ["core upgrade FAILED — boom — previous none not restored"] 1 5)))
    (is (= {:outcome :mixed :log "/u/x.log" :release "new" :others "old" :why "release new served, but intake did not"}
           (o [(runtime/mixed-line {:mixed "new" :others "old" :why "release new served, but intake did not"})] 1 5))
        "in the words the upgrade itself writes")
    (is (= :unrestored (:outcome (o ["core upgrade FAILED — it was cut off, and putting back intake: no; the core stays on new — previous old not restored"] 1 5))))
    (is (= :unknown (:outcome (o ["half"] 1 5))) "an exit with no verdict line is never read as upgraded")))

(deftest a-dashboard-move-is-read-from-its-own-verdict-lines
  ;; r6-rebase I1: a Surface-only landing's dashboard move, and `nido core:upgrade :only dashboard`,
  ;; write their own verdict lines into the same upgrades/ log; none reads as "no verdict line".
  (let [o #(control-release/read-outcome "/u/d.log" %1 %2 5)]
    (is (= {:outcome :dashboard-moved :log "/u/d.log" :release "new" :core "old"}
           (o ["dashboard moved: release new is live on the dashboard alone · the core and the intake host still run old"] 0)))
    (is (= {:outcome :refused :log "/u/d.log" :why "no image"}
           (o ["dashboard move REFUSED — no image — nothing was stopped"] 1)))
    (is (= {:outcome :restored :log "/u/d.log" :release "old" :why "it did not answer"}
           (o ["dashboard move REFUSED — it did not answer — restored old"] 1)))
    (is (= {:outcome :unrestored :log "/u/d.log" :release nil :why "boom"}
           (o ["dashboard move FAILED — boom — previous none not restored"] 1)))))

(deftest the-newest-upgrade-is-the-last-update
  (let [home (str (fs/create-temp-dir))
        ps   (release/paths home)
        dir  (fs/create-dirs (fs/path (:core ps) "upgrades"))]
    (with-redefs [release/paths (fn ([] ps) ([h] (release/paths h)))]
      (is (nil? (control-release/last-update)))
      (spit (str (fs/path dir "20261218-100000-aaaaaa.log")) "core upgraded: release old is live\n")
      (spit (str (fs/path dir "20261218-100000-aaaaaa.exit")) "0")
      (spit (str (fs/path dir "20261219-100000-bbbbbb.log")) "building the release image\n")
      (is (= :running (:outcome (control-release/last-update))) "a person's upgrade from the cli reads here too")
      (spit (str (fs/path dir "20261219-100000-bbbbbb.exit")) "0\n")
      (spit (str (fs/path dir "20261219-100000-bbbbbb.log")) "core upgraded: release new is live\n" :append true)
      (is (= {:outcome :upgraded :log (str (fs/path dir "20261219-100000-bbbbbb.log")) :release "new"}
             (control-release/last-update)))
      (spit (str (fs/path dir "recover-0123456789ab.log")) "{:recovered [:core]}\n")
      (spit (str (fs/path dir "recover-0123456789ab.exit")) "0")
      (is (= "new" (:release (control-release/last-update)))
          "a recovery's own log, which holds no verdict line, stands for no upgrade")
      (spit (str (fs/path dir "prep-0123456789ab.log")) "prepared: the board's data is ready\n")
      (is (= "new" (:release (control-release/last-update))) "nor does a making that only prepares")
      (let [landing (str (fs/path dir "land-fedcba987654.log"))]
        (spit landing "core upgraded: release landed is live\n")
        (spit (str (fs/path dir "land-fedcba987654.exit")) "0")
        (fs/set-last-modified-time landing (- (System/currentTimeMillis) 3600000))
        (is (= "new" (:release (control-release/last-update))) "a landing's from before it is not the newest, whatever its name"))
      (testing "one that goes while they are looked through is none of them"
        ;; as it is found then: listed, and nothing there to read
        (fs/create-sym-link (fs/path dir "20261220-100000-cccccc.log") (fs/path dir "gone"))
        (is (= "new" (:release (control-release/last-update)))))
      (testing "where what is kept cannot be looked through, that is said"
        (with-redefs [fs/glob (fn [& _] (throw (java.io.IOException. "upgrades")))]
          (is (= [:unknown (str dir)] ((juxt :outcome :log) (control-release/last-update)))))))))

(deftest an-update-upgrades-from-nidos-main-through-the-core
  (let [s (source! 1)
        asked (atom [])]
    (with-release s "abcdef123456"
      (fn []
        (with-redefs [container/delegated? (constantly true)
                      client/runtime!      (fn [verb arg & _] (swap! asked conj [verb arg]) {:started "nido-x-upgrade"})]
          (let [r (control-release/update!)]
            (is (re-find #"/core/upgrades/\d{8}-\d{6}-\d{3}-[0-9a-f]{6}\.log$" (:log r)))
            (is (= :upgrade (ffirst @asked)) "the core starts the upgrader")
            (is (= #{:id} (set (keys (second (first @asked))))) "naming no checkout: what is built is nido's main")
            (testing "while that upgrade writes no exit, another is refused"
              (fs/create-dirs (fs/parent (:log r)))
              (spit (:log r) "building the release image\n")
              (is (= {:refused "an upgrade of this clutch is already running"} (control-release/update!)))
              (is (= 1 (count @asked))))))))))

(deftest an-update-the-core-never-answered-keeps-what-it-began
  (let [s (source! 1)
        kept (atom nil)]
    (with-release s "abcdef123456"
      (fn []
        (with-redefs [container/delegated? (constantly true)
                      client/runtime!
                      (fn [_ {:keys [id]} & _]
                        (let [log (str (fs/path (#'control-release/upgrades-dir) (str id ".log")))]
                          (fs/create-dirs (fs/parent log))
                          (spit log "building the release image\n")
                          (reset! kept log))
                        {:silent true :unavailable {:socket "s" :message "the core did not say"}})]
          (let [r (control-release/update!)] (is (= {:log @kept} r)))
          (is (= "building the release image\n" (slurp @kept)) "never written over as refused"))
        (with-redefs [container/delegated? (constantly true)
                      client/runtime! (fn [_ {:keys [id]} & _]
                                        (reset! kept (str (fs/path (#'control-release/upgrades-dir) (str id ".log"))))
                                        {:silent true :unavailable {:socket "s" :message "the core did not say"}})]
          (fs/delete-if-exists @kept)
          (is (= {:refused "the core did not say"} (control-release/update!)))
          (is (= [:unknown "the core did not say"] ((juxt :outcome :why) (control-release/last-update)))
              "never that nothing was stopped")
          (doseq [[line outcome] [["core upgrade REFUSED — it did not serve — restored a" :restored]
                                  ["core upgraded: release b is live, with the intake host and the dashboard" :upgraded]]]
            (spit @kept (str line "\n") :append true)
            (is (= outcome (:outcome (control-release/last-update))) "what began after all says what became of it")))))))

(def ^:private follower [:clutch {:name "b" :home "/b" :band [3 4] :mothership? false}])

(defn- tag! [{:keys [origin]} commit tag]
  (sh! (fs/parent origin) "git" "--git-dir" origin "tag" tag commit))

(deftest a-clutch-following-releases-reads-behind-its-tag-not-main
  (let [{:keys [base origin] :as s} (source! 3)
        commits (str/split-lines (sh! (fs/parent origin) "git" "--git-dir" origin "rev-list" "--reverse" "main"))
        tip (last commits)]
    ;; base, c0, c1, c2: c0 released first, c1 later the same day; c2 unreleased
    (tag! s (nth commits 1) "release/2026-12-20-9")
    (tag! s (nth commits 2) "release/2026-12-20-10")
    (is (nil? (fetched! s)))
    (binding [*current* follower]
      (with-release s (subs base 0 12)
        (fn []
          (let [r (control-release/standing)]
            (is (= :read (:reading r)) (pr-str r))
            (is (= "release/2026-12-20-10" (:target r)) "the newest by date, then n (10 after 9)")
            (is (= (nth commits 2) (:main r)))
            (is (= 2 (:behind r)) "counted to the tag, not to main's tip")
            (is (= tip (:origin-main r)) "origin's main is read whatever is followed")))))
    (with-release s (subs base 0 12)
      (fn []
        (let [r (control-release/standing)]
          (is (= "main@origin" (:target r)) "the mothership follows main")
          (is (= 3 (:behind r))))))))

(deftest a-clutch-following-releases-with-none-reads-unreadable-at-main
  (let [{:keys [base] :as s} (source! 1)]
    (is (nil? (fetched! s)))
    (binding [*current* follower]
      (with-release s (subs base 0 12)
        (fn []
          (let [r (control-release/standing)]
            (is (= :unreadable (:reading r)))
            (is (= :main (:part r)))
            (is (re-find #"no release tag" (:why r)))))))))

(deftest a-release-tag-origin-moves-or-deletes-is-read-as-origin-holds-it
  (let [{:keys [origin] :as s} (source! 2)
        commits (str/split-lines (sh! (fs/parent origin) "git" "--git-dir" origin "rev-list" "--reverse" "main"))]
    (tag! s (nth commits 1) "release/2026-12-20-1")
    (is (nil? (fetched! s)))
    (with-release s nil
      (fn []
        (is (= ["release/2026-12-20-1"] (runtime/release-tags launch/call!)))
        (sh! (fs/parent origin) "git" "--git-dir" origin "tag" "-d" "release/2026-12-20-1")
        (tag! s (nth commits 2) "release/2026-12-21-1")
        (is (nil? (runtime/fetch-origin! launch/call!)))
        (is (= ["release/2026-12-21-1"] (runtime/release-tags launch/call!)) "pruned, and the new one fetched")
        (is (= "release/2026-12-21-1" (runtime/tag-naming launch/call! (nth commits 2))))
        (is (nil? (runtime/tag-naming launch/call! (nth commits 1))))))))

;; ── the upgrade a landing owes ───────────────────────────────────────────────

(def ^:private not-upgraded "land · core not upgraded · FAILED · the core upgrade refused: r2 did not serve")

(defn- landing-upgrade-of
  "What landing-upgrade answers for the landing `:landed` of source `s` where `runs`, each
   {:at :lines :exit :kept}, are the runs of the owed upgrade the core kept (`:exit` nil for one that
   wrote none, `:kept` what the runtime answered where it started none, `:prepare?` one that
   only has its data made), the core runs release
   `:core` and the dashboard `:dashboard`."
  [{:keys [s landed core dashboard running]} & runs]
  (let [home (str (fs/create-temp-dir {:prefix "upg-home"}))
        dir  #(fs/path (:core (release/paths home)) (if % "landing-prepares" "landing-upgrades"))
        verb #(str (fs/path home "verbs" %))]
    (run! (comp fs/create-dirs dir) [true false])
    (with-release (assoc s :home home) nil
      (fn []
        (when core (spit (:release-file (release/paths)) (pr-str {:rev core})))
        (doseq [{:keys [at lines exit kept prepare?]} runs :let [id (format "%012d" at)]]
          (spit (str (fs/path (dir prepare?) (str at "-" (subs landed 0 12) ".edn"))) (pr-str (or kept {:started id :dir (verb id)})))
          (when-not kept
            (fs/create-dirs (verb id))
            (spit (str (fs/path (verb id) "out")) (str (str/join "\n" lines) "\n"))
            (when exit (spit (str (fs/path (verb id) "exit")) (str exit)))))
        (with-redefs [runtime/verb-dir          verb
                      runtime/verb-running?     (fn [id] (= id (some->> running (format "%012d"))))
                      runtime/dashboard-release (constantly (when dashboard {:image "i" :release dashboard}))]
          (some-> (control-release/landing-upgrade (subs landed 0 12))
                  (update :log #(str (fs/relativize home %)))))))))

(defn- landed-source
  "A source whose main gained a landing after `:old`, the commit the services were built from."
  []
  (let [{:keys [origin base] :as s} (source! 2)]
    (fetched! s)
    (let [[_ landed later] (str/split-lines (sh! (fs/parent origin) "git" "--git-dir" origin "rev-list" "--reverse" "main"))]
      {:s s :old base :landed landed :later later})))

;; [an-upgrade-is-read-for-its-landing]
(deftest an-upgrade-that-did-not-complete-is-read-for-its-landing
  (let [{:keys [s old landed]} (landed-source)
        w     {:s s :landed landed :core old}
        went  (partial landing-upgrade-of w)
        pays  (str "land · pays ffffffffffffffff " landed)
        words (fn [exit & lines] (:words (went {:at 90 :exit exit :lines (into [pays] lines)})))
        bad   {:at 90 :exit 1 :lines [pays not-upgraded "  way out"]}
        done  "land · core upgraded onto 0123456789ab"]
    (is (nil? (went)) "no upgrade yet")
    (is (= {:words "core not upgraded · FAILED · the core upgrade refused: r2 did not serve" :log "verbs/000000000090/out"}
           (went bad)))
    (is (nil? (went {:at 90 :exit 0 :lines [pays done]})))
    (is (nil? (went bad {:at 200 :exit 0 :lines [pays done]})) "a later run that paid it too")
    (is (nil? (went {:at 200 :exit 1 :lines ["land · pays eeeeeeeeeeeeeeee" not-upgraded]})) "one that pays others")
    (is (nil? (went {:at 200 :exit 1 :lines [not-upgraded]})) "one that names nothing it pays")
    (is (= "verbs/000000000300/out" (:log (went bad {:at 300 :exit 1 :lines [pays not-upgraded]}))) "the newest speaks")
    (testing "one whose data could not be made speaks for the landings it failed, and one that made it says nothing"
      (let [failed {:at 300 :exit 1 :prepare? true
                    :lines [pays "land · core not upgraded · the board's data could not be prepared: x"]}]
        (is (= "core not upgraded · the board's data could not be prepared: x" (:words (went failed)) (:words (went bad failed)))))
      (is (nil? (went {:at 300 :exit 0 :prepare? true :lines ["land · the board's data for ffffffffffff is ready"]}))))
    (testing "one that skipped the upgrade put the services nowhere, though it exited zero"
      (is (= "core not upgraded · no checkout" (words 0 "land · core not upgraded · no checkout"))))
    (testing "one that says no reason is said by its last line"
      (is (= "Killed" (words 137 "Killed"))))
    (testing "one that ended with no exit recorded has no words of its own"
      (is (= "the upgrade ended without saying how" (words nil "land · putting the services onto 0123456789ab"))))
    (testing "one that still runs says nothing"
      (is (nil? (landing-upgrade-of (assoc w :running 90) bad))))
    (testing "one that started no container says so, by what the core kept of it"
      (is (= {:words "the upgrade did not start: no settings"
              :log   (str "core/landing-upgrades/90-" (subs landed 0 12) ".edn")}
             (went {:at 90 :kept {:refused "no settings"}}))))
    (testing "one whose output was swept says nothing, and hides no other"
      (is (= "verbs/000000000090/out"
             (:log (went bad {:at 100 :kept {:started "ffffffffffff"}})))))))

(deftest a-failed-upgrade-is-said-no-more-once-the-services-run-the-landing
  (let [{:keys [s old landed later]} (landed-source)
        said? (fn [alone core dashboard]
                (some? (landing-upgrade-of {:s s :landed landed :core core :dashboard dashboard}
                                           {:at 90 :exit 1 :lines [(str "land · pays " alone landed) not-upgraded]})))]
    (is (true? (said? "" old nil)))
    (is (false? (said? "" later nil)) "whoever put them there: the dashboard runs the core's release")
    (is (true? (said? "" old later)) "the dashboard alone is not the services")
    (is (false? (said? "the dashboard alone · " old later)) "but is all this upgrade was to move")
    (testing "one that never started, by what the core kept of it"
      (let [said? (fn [kept] (some? (landing-upgrade-of {:s s :landed landed :core old :dashboard later} {:at 90 :kept kept})))]
        (is (true? (said? {:refused "no settings"})))
        (is (false? (said? {:refused "no settings" :dashboard-only true})))))
    (is (true? (said? "" "dev" nil)) "a release built from no commit is not said to hold it")
    (is (true? (said? "" nil nil)) "nor one the home does not name")))
