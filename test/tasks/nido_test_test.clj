(ns tasks.nido-test-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.io :as io]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.enclosure]
   [tasks.nido-test :as nido-test]
   [tasks.nido-test-hold :as hold]))

(def ^:private real-home
  (str (fs/path (System/getProperty "user.home") ".nido")))

(deftest this-suite-runs-in-the-home-made-for-it
  ;; The claim the runner exists for, checked from inside the run it governs.
  (is (= (System/getenv "NIDO_TEST_HOME") (core/nido-home)))
  (is (not= (str (fs/canonicalize real-home)) (str (fs/canonicalize (core/nido-home)))))
  (is (= #{"brian" "nido"} (set (keys (config/read-projects))))
      "the registry the tests see is the fixture's, not the machine's")
  (is (fs/starts-with? (fs/canonicalize (System/getenv "CODEX_HOME"))
                       (fs/canonicalize (core/nido-home)))
      "the legacy session registry is read from inside the test home")
  (is (fs/starts-with? (fs/canonicalize (fs/create-temp-dir))
                       (fs/canonicalize (core/nido-home)))
      "a temp home a test makes for itself is inside the run's, and removed with it")
  (is (some? (System/getenv "FUKAN_CACHE_DIR"))
      "every fukan the suite starts remembers its extractions in the suite's own store")
  (is (not= (some-> (System/getenv "FUKAN_CACHE_DIR") fs/canonicalize str)
            (str (fs/canonicalize (fs/temp-dir))))
      "not the host's, whose slots a test's small trees would evict"))

(deftest home-refusal
  (let [tmp (fs/create-temp-dir)
        home (str tmp)]
    (try
      (testing "a home bb nido:test did not make is refused, even when named as the run's"
        (is (re-find #"was not made by bb nido:test" (nido-test/home-refusal home home))))
      (testing "the marked home made for the run is accepted"
        (spit (str (fs/path tmp ".nido-test-home")) "")
        (is (nil? (nido-test/home-refusal home home))))
      (testing "no home was made — the suite was not started through bb nido:test"
        (is (re-find #"no test home" (nido-test/home-refusal nil home))))
      (testing "a blank expected home is no home made"
        (is (re-find #"no test home" (nido-test/home-refusal "" home)))
        (is (re-find #"no test home" (nido-test/home-refusal "  " home))))
      (testing "NIDO_HOME was pointed somewhere other than the home made for the run"
        (is (re-find #"is not the one made" (nido-test/home-refusal home real-home)))
        (let [other (fs/create-temp-dir)]
          (try
            (spit (str (fs/path other ".nido-test-home")) "")
            (is (re-find #"is not the one made" (nido-test/home-refusal home (str other)))
                "another marked home is still not the one made for this run")
            (finally (fs/delete-tree other)))))
      (testing "the real home is refused by name, marker or not"
        (is (re-find #"is the real one" (nido-test/home-refusal real-home real-home))))
      (testing "the marked home is accepted named through a symlink on either side"
        (let [link (str (fs/path (fs/create-temp-dir) "link"))]
          (try
            (fs/create-sym-link link home)
            (is (nil? (nido-test/home-refusal link home)))
            (is (nil? (nido-test/home-refusal home link)))
            (finally (fs/delete-tree (fs/parent link))))))
      (if-not (and (fs/exists? "/private/tmp")
                   (= "/private/tmp" (str (fs/canonicalize "/tmp"))))
        (println "tasks.nido-test-test: /tmp is no link to /private/tmp here; the home named through both is skipped")
        (testing "the marked home is accepted named through /tmp while NIDO_HOME names it through /private/tmp"
          ;; made in this child's temp dir, which bb nido:test names through /tmp — inside its home
          (let [made        (fs/create-temp-dir {:prefix "nido-test-refusal-"})
                via-tmp     (str made)
                via-private (str "/private" via-tmp)]
            (try
              (is (.startsWith via-tmp "/tmp/") "the temp dir is named through /tmp")
              (is (= (str (fs/canonicalize via-tmp)) (str (fs/canonicalize via-private)))
                  "both names are the one directory")
              (is (not= via-tmp via-private))
              (is (re-find #"was not made by bb nido:test" (nido-test/home-refusal via-tmp via-private))
                  "unmarked, it is refused under either name")
              (spit (str (fs/path made ".nido-test-home")) "")
              (is (nil? (nido-test/home-refusal via-tmp via-private)))
              (is (nil? (nido-test/home-refusal via-private via-tmp)))
              (finally (fs/delete-tree made))))))
      (finally (fs/delete-tree tmp)))))

(deftest shard-plan-is-longest-first
  (let [plan nido-test/shard-plan
        every-once? (fn [nses shards] (= (sort (map str nses)) (sort (map str (apply concat shards)))))]
    (testing "heaviest first, each onto the lightest shard so far, ties to the lowest-numbered"
      (is (= '[[a d] [b c]]
             (plan '[a b c d] '{a 10 b 8 c 5 d 2} 2))
          "a(10)→0, b(8)→1, c(5)→1 (8<10), d(2)→0 (10<13)"))
    (testing "ties in weight are broken by name, ties in total by the lowest-numbered shard"
      (is (= '[[x] [y] [z]] (plan '[z y x] '{x 5 y 5 z 5} 3))))
    (testing "no recorded time: every namespace weighs 1, placed in name order round the shards"
      (is (= '[[a c e] [b d]] (plan '[e d c b a] {} 2))))
    (testing "a namespace with no recorded time weighs the median of the others'"
      ;; recorded 2, 6, 100 → median 6: n weighs 6, ties with c by weight and goes after it by name
      (is (= '[[big] [c n s]] (plan '[big c s n] '{big 100 c 6 s 2} 2))))
    (testing "no more shards than namespaces, and none empty"
      (let [p (plan '[a b] {} 5)]
        (is (= 2 (count p)))
        (is (every? seq p)))
      (is (= [] (plan [] {} 4)) "no namespace, no shard")
      (is (every? seq (plan '[a b c] '{a 0 b 0 c 0} 3)) "a recorded 0 still weighs something"))
    (testing "every namespace in exactly one shard, and the same arguments give the same plan"
      (let [nses    (mapv #(symbol (str "ns-" %)) (range 40))
            timings (into {} (map (fn [n] [n (mod (hash (str n)) 97)])) (take 30 nses))
            p       (plan nses timings 7)]
        (is (= 7 (count p)))
        (is (every? seq p))
        (is (every-once? nses p))
        (is (= p (plan nses timings 7)))
        (is (= p (plan (reverse nses) timings 7)) "the order the namespaces arrive in does not matter")))))

(deftest the-namespaces-that-start-fukan-share-one-shard
  (let [plan (fn [nses times n] (#'nido-test/suite-plan nses times n '#{f1 f2}))
        nses '[a b c f1 f2]]
    (doseq [n (range 1 7)]
      (let [p (plan nses '{a 9 b 8 c 7 f1 6 f2 5} n)]
        (is (= 1 (count (filter #(some '#{f1 f2} %) p))) (str n " shards"))
        (is (= nses (sort (apply concat p))) "every namespace once")))
    (is (= '[[f1 f2] [a c] [b]] (plan nses '{a 4 b 4 c 1 f1 6 f2 5} 3))
        "weighed together: 11 fills a shard alone, where 6 would have had c beside it")
    (is (= (nido-test/shard-plan '[a b] '{a 2} 2) (plan '[a b] '{a 2} 2)) "none selected changes nothing")))

(deftest every-test-that-starts-a-real-fukan-says-so
  (let [fukan? (partial #'nido-test/starts-fukan? ".")]
    (is (= '[nido.review.envision-fabric-test nido.review.implementation-fabric-test]
           (filter fukan? (#'nido-test/discover-test-namespaces nil nil))))))

(deftest a-named-set-narrows-the-suite
  (let [narrow    #'tasks.nido-test/narrow
        named-set #'tasks.nido-test/named-set
        nses      '[a.x-test a.y-test b.z-test]]
    (is (= '[a.x-test b.z-test] (narrow nses nil (named-set {:namespaces '[a.x-test b.z-test]})))
        "only the named namespaces")
    (is (= '[a.x-test] (narrow nses "a." (named-set {:namespaces '[a.x-test b.z-test]})))
        "a prefix and a set narrow together")
    (is (= [] (vec (narrow nses nil (named-set {:namespaces []}))))
        "an empty set names nothing, which is not the same as naming no set")
    (is (= nses (vec (narrow nses nil (named-set {})))) "no set runs everything")))

(deftest a-prefix-narrows-the-jvm-suite-to-its-test-namespaces
  (let [selection #'tasks.nido-test/jvm-selection
        [flag re] (selection "." "nido.proto" nil {})
        runs? #(boolean (re-matches (re-pattern re) %))]
    (is (= "-r" flag))
    (is (runs? "nido.proto.readings.bench-test"))
    (is (not (runs? "nido.proto.readings.bench")) "a bench under the prefix is not loaded as a test")
    (is (not (runs? "nido.other-test")) "nor a test outside it")
    (is (re-matches (re-pattern (second (selection "." "nido.core.store-test" nil {}))) "nido.core.store-test")
        "a test namespace named in full as the prefix runs")
    (is (= ["-n" "a.x-test"] (selection "." "a" '[a.x-test] {})) "a named set wins over the prefix")
    (is (= [] (selection "." nil nil {})) "neither runs the whole suite")))

(deftest named-tests-are-run-and-no-other
  (let [named #'tasks.nido-test/named-tests
        ran   (atom [])
        n     (create-ns 'tasks.nido-test-test.scratch)]
    (is (= {'a.x-test #{"t1" "t2"} 'b.y-test nil} (named {:tests '[a.x-test/t1 a.x-test/t2 b.y-test]})))
    (is (= {'a.x-test nil} (named {:tests ["a.x-test/t1" "a.x-test"]})) "a whole namespace holds each of its tests")
    (is (nil? (named {})))
    (is (= '#{a.x-test b.y-test} (#'tasks.nido-test/named-set {:tests '[a.x-test/t1 b.y-test]})))
    (try
      (doseq [t ["one" "two" "three"]]
        (intern n (with-meta (symbol t) {:test #(do (swap! ran conj t) (is true))}) nil))
      (alter-meta! n assoc :clojure.test/each-fixtures [(fn [f] (swap! ran conj :fixture) (f))])
      (with-redefs [clojure.core/require (fn [& _] nil)]
        (let [reported (atom [])
              run (fn [names] (reset! ran [])
                    (binding [clojure.test/report #(do (swap! reported conj (:type %))
                                                       (when (#{:pass :fail :error} (:type %))
                                                         (clojure.test/inc-report-counter (:type %))))]
                      (#'nido-test/run-ns! 'tasks.nido-test-test.scratch names)))]
          (is (= 2 (:pass (run #{"one" "three"}))))
          (is (= #{"one" "three" :fixture} (set @ran)) "under the namespace's fixtures")
          (is (= 1 (:error (run #{"gone"}))) "a test that is gone never reads as passed")
          (is (= [] (remove #{:fixture} @ran)))))
      (finally (remove-ns 'tasks.nido-test-test.scratch)))
    (testing "the JVM suite's runner is asked for the same"
      (let [selection #'tasks.nido-test/jvm-selection]
        (is (= ["-n" "a.x-test" "-v" "a.x-test/t1"] (selection "." nil '[a.x-test] '{a.x-test #{"t1"}})))
        (let [args (selection "." nil '[a.x-test nido.core.store-test] '{a.x-test #{"t1"} nido.core.store-test nil})]
          (is (some #{"nido.core.store-test/a-record-count-is-a-long"} args)
              "a whole namespace beside single tests is named test by test"))))))

(defn- wait-until
  "Poll `f` every 100 ms until it answers truthy, or `ms` have passed: its answer, or nil."
  [ms f]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) end)
            (Thread/sleep 100)
            (recur))))))

(deftest an-interrupted-run-leaves-nothing-behind
  ;; The runner itself, in a process of its own on a small slice — one bb namespace and one JVM
  ;; one — acting for a home made here and making its children's machine directories in a
  ;; directory made here, so what the run leaves is told apart from any other run's. Both
  ;; namespaces hold in a directory made here until it is removed (tasks.nido-test-hold), and the
  ;; runner is signalled once each child reports itself there: neither can have finished, however
  ;; slowly a loaded machine started it. Neither a child process, nor a machine directory with
  ;; the home and temp dir inside it, nor a band survives it.
  (let [base     (fs/create-temp-dir {:prefix "interrupted-"})
        home     (str (fs/create-dirs (fs/path base "home")))
        machine  (str (fs/create-dirs (fs/path base "machine")))
        machines (str (fs/create-dirs (fs/path base "children")))
        holding  (str (fs/create-dirs (fs/path base "holding")))
        root     (core/nido-source-dir)
        env      (-> (into {} (System/getenv))
                     ;; not a shard: the nested runner is the parent of its own run
                     (dissoc "NIDO_TEST_HOME" "NIDO_TEST_TIMINGS_OUT")
                     (assoc "NIDO_HOME" home "NIDO_MACHINE" machine "NIDO_TEST_MACHINE_ROOT" machines
                            hold/hold-env holding))
        proc     (p/process {:dir root :env env :out :string :err :out}
                            "bb" "--config" (str (fs/path root "bb.edn")) "nido:test"
                            ":namespaces" "[tasks.nido-test-hold-test tasks.nido-test-hold-jvm-test]"
                            ":shards" "1")]
    (try
      (let [;; answers as soon as both are held, or the runner has ended without holding them
            _      (wait-until 300000 #(or (= 2 (count (hold/held holding))) (not (p/alive? proc))))
            up?    (let [hs (hold/held holding)]
                     (and (= 2 (count hs)) (every? (fn [h] (.isAlive h)) hs)))
            ;; everything below the runner just before it is signalled, grandchildren included, and
            ;; the two held children, whose launcher need not be below it
            below  (into (hold/held holding)
                         (iterator-seq (.iterator (.descendants (.toHandle ^Process (:proc proc))))))
            _      (is up? (str "both children are held in their tests — the runner said: "
                                (when-not up? (do (p/destroy-tree proc) (:out @proc)))))
            _      (is (some #(.isAlive %) below)
                       "a child was still running when the runner was signalled")
            _      (p/shell {:continue true} "kill" "-TERM" (str (.pid ^Process (:proc proc))))
            ended  (deref proc 60000 nil)]
        (is ended "the runner exited once signalled")
        (is (not= 0 (:exit ended)) "an interrupted run does not read as a pass")
        (is (re-find #"interrupted" (str (:out ended))) "the runner said it was interrupted")
        (is (not-any? (fn [h] (.isAlive h)) below)
            "no child process, nor anything a child started, outlives the runner: it waits for each")
        (is (= [] (mapv str (fs/list-dir machines)))
            "no machine directory — nor the home and temp dir inside it, nor a lock beside it — is left")
        (is (empty? (filter (fn [[_ owner]] (str/starts-with? (str owner) machines))
                            (or (io/read-edn (str (fs/path home "state" "ports.edn"))) {})))
            "every band the run reserved is released"))
      (finally
        (when (p/alive? proc) (p/destroy-tree proc))
        (fs/delete-tree base)))))

(deftest a-child-whose-job-did-not-run-fails-the-suite
  (is (= 0 (nido-test/worst-exit [0 0 0])))
  (is (= 1 (nido-test/worst-exit [0 -1 0])) "a child that did not run to an exit answers -1, never read as 0")
  (is (= 1 (nido-test/worst-exit [0 nil])) "nor one that answered nothing")
  (is (= 2 (nido-test/worst-exit [0 -1 2 1])) "the largest positive exit where any child exited positive")
  (is (= 0 (nido-test/worst-exit [])) "no child, nothing failed"))

(deftest a-queued-suite-launch-is-cancelled-before-its-machine-goes
  ;; A child whose Job still waits to be admitted is cancelled, never left to start later against
  ;; the machine directory release! then removes.
  (let [enc     (promise)
        settled (promise)
        started (atom false)
        run     (Thread. ^Runnable
                 (fn []
                   (try
                     (Thread/sleep 300)          ; Pending: admitted only after this
                     (reset! started true)
                     (deliver enc ::enclosure)
                     (Thread/sleep 60000)
                     (catch InterruptedException _ nil)
                     (finally (deliver enc nil) (deliver settled true)))))
        _       (.start run)
        ended   (atom [])]
    (with-redefs [nido.platform.enclosure/end! (fn [_ e] (swap! ended conj e) {:ended true})]
      (is (true? (#'nido-test/stop-child! {:enclosure enc :settled settled :thread run}))
          "its launch settled"))
    (Thread/sleep 500)
    (is (false? @started) "the queued launch never started")
    (is (empty? @ended))))

(deftest a-machine-directory-a-killed-run-left-is-reclaimed-by-the-next
  ;; A run SIGKILLed mid-release (an Enclosure ended past its grace) leaves its machine directories
  ;; and the port bands held for them; the next run removes them, and nothing a live run holds.
  (let [root  (str (fs/create-temp-dir))
        me    (#'nido-test/this-run)
        dead  (update me :started-ms dec)   ; this pid, another start: a process that is gone
        mk    (fn [n mark] (let [d (str (fs/path root n))]
                             (fs/create-dirs (fs/path d "homes" "t"))
                             (when mark (spit (str (fs/path d "run.edn")) (pr-str mark)))
                             d))
        gone  (mk "nt-00000a" dead)
        live  (mk "nt-00000b" me)
        bare  (mk "nt-00000c" nil)
        other (mk "keep-me" dead)]
    (try
      (testing "a run reads as live only by its pid and the start it was marked with"
        (is (#'nido-test/run-live? me))
        (is (not (#'nido-test/run-live? dead)))
        (is (#'nido-test/run-live? nil) "no mark is never a sign its run is gone")
        (is (#'nido-test/run-live? {:pid 1}) "nor is a mark it cannot read whole"))
      (with-redefs [tasks.nido-test/machine-root (constantly root)]
        (is (= 1 (#'nido-test/sweep-orphans!)))
        (is (not (fs/exists? gone)) "the dead run's directory is removed")
        (is (fs/exists? live) "a live run's is kept")
        (is (fs/exists? bare) "an unmarked one is kept: its run may be marking it")
        (is (fs/exists? other) "and nothing that is not a machine directory is touched"))
      (finally (fs/delete-tree root)))))

(deftest a-machine-directory-is-marked-with-its-run
  (let [root (str (fs/create-temp-dir))]
    (try
      (with-redefs [tasks.nido-test/machine-root (constantly root)]
        (let [d (#'nido-test/short-machine-dir!)]
          (is (= (#'nido-test/this-run) (read-string (slurp (str (fs/path d "run.edn"))))))))
      (finally (fs/delete-tree root)))))

;; ── the suite report ────────────────────────────────────────────────────────

(deftest a-shard-names-each-failing-test-and-each-namespace-it-died-in
  (let [f (str (fs/create-temp-file {:prefix "failures" :suffix ".edn"}))]
    (spit f (str/join "\n" (map pr-str [[:start "a-test"] [:fail "a-test" "t1"] [:fail "a-test" nil] [:end "a-test"]
                                        [:start "b-test"] [:end "b-test"]
                                        [:start "c-test"]])))
    (is (= {:reported [{:ns "a-test" :test "t1"} {:ns "a-test" :test nil}]
            :unended  [{:ns "c-test" :test nil}]}
           (#'nido-test/shard-failing f)))
    (is (= {:reported [] :unended []} (#'nido-test/shard-failing (str f ".absent"))))))

(deftest a-shard-that-died-in-a-namespace-reported-no-failure
  (let [f (str (fs/create-temp-file {:prefix "failures" :suffix ".edn"}))]
    (spit f (pr-str [:start "c-test"]))
    (let [r (#'nido-test/suite-report 1 [{:label "bb shard 1/1" :exit 1 :failures-file f}])]
      (is (= [{:ns "c-test" :test nil}] (:failing r)) "the namespace it died in fails whole")
      (is (= [true] (mapv :unnamed-failure (:children r)))
          "yet the shard reported no failing test, so it is marked an unnamed failure"))))

(deftest a-report-is-written-however-the-run-ends
  (let [dir (str (fs/create-temp-dir))
        f   #(str (fs/path dir (str % ".edn")))]
    (try
      (is (= 2 (#'nido-test/reporting {:report (f "refused")} (fn [_] 2))))
      (is (= {:exit 2 :children [] :failing []} (read-string (slurp (f "refused")))) "a refusal writes one")
      (is (thrown? Exception (#'nido-test/reporting {:report (f "threw")} (fn [_] (throw (ex-info "boom" {}))))))
      (is (= {:exit 2 :children [] :failing []} (read-string (slurp (f "threw")))) "a throw writes one")
      (let [r {:exit 1 :children [{:child "x" :exit 1 :unnamed-failure false}] :failing [{:ns "a" :test "t"}]}]
        (is (= 1 (#'nido-test/reporting {:report (f "ran")} (fn [a] (reset! a r) 1))))
        (is (= r (read-string (slurp (f "ran")))) "a run that set its report writes that"))
      (is (= 0 (#'nido-test/reporting {} (fn [_] 0))) "no :report, nothing written")
      (finally (fs/delete-tree dir)))))

(deftest a-report-that-cannot-be-written-is-red-and-said
  (let [dir     (str (fs/create-temp-dir))
        blocker (str (fs/path dir "a-file"))
        file    (str (fs/path blocker "report.edn"))]
    (spit blocker "")
    (try
      (with-redefs [nido-test/report-retry-ms 1]
        (let [err  (java.io.StringWriter.)
              exit (binding [*err* err] (#'nido-test/reporting {:report file} (fn [_] 0)))]
          (is (= 2 exit) "a green run whose report could not be written exits 2")
          (is (re-find #"could not be written to" (str err)) "and says so on stderr")
          (let [err  (java.io.StringWriter.)
                exit (binding [*err* err]
                       (#'nido-test/reporting {:report file} (fn [_] (throw (ex-info "boom" {})))))]
            (is (= 2 exit) "a run that threw exits 2 for the missing report too")
            (is (re-find #"the run failed: boom" (str err)) "with what it threw said beside it"))
          (is (not (fs/exists? file)))))
      (finally (fs/delete-tree dir)))))

(deftest a-namespace-that-does-not-load-is-its-one-error
  (let [reported (atom [])
        r        (binding [clojure.test/report #(swap! reported conj (:type %))]
                   (#'nido-test/run-ns! 'no.such.namespace-test nil))]
    (is (= {:test 0 :pass 0 :fail 0 :error 1} r))
    (is (= [:error] @reported))))

(deftest a-run-ended-before-its-children-all-exited-reports-what-they-reported
  (let [dir (str (fs/create-temp-dir))
        ff  (str (fs/path dir "failures.edn"))
        out (str (fs/path dir "out.log"))
        h   (#'nido-test/holdings)]
    (try
      (spit ff (str (pr-str [:start "a-test"]) "\n" (pr-str [:fail "a-test" "t1"]) "\n" (pr-str [:end "a-test"]) "\n"))
      (spit out "")
      (let [done (doto (promise) (deliver 1))]
        (swap! (:started h) conj {:label "bb shard 1/2" :failures-file ff :out out :proc {:run done}}
               {:label "bb shard 2/2" :failures-file (str ff ".absent") :out out :proc {:run (promise)}}))
      (#'nido-test/snapshot-report! h)
      (let [r @(:report h)]
        (is (= 2 (:exit r)))
        (is (= [{:ns "a-test" :test "t1"}] (:failing r)) "the exited shard's failure is named")
        (is (= [1 nil] (mapv :exit (:children r))) "the shard still running had no exit"))
      (testing "a shard that exited 0 before it ran all it was given is no pass here either"
        ;; [report-marks-a-child-cut-short]
        (let [h4 (#'nido-test/holdings)]
          (swap! (:started h4) conj
                 {:label "cut" :nses ['a-test 'z-test] :failures-file ff :out out :proc {:run (doto (promise) (deliver 0))}}
                 {:label "whole" :nses ['a-test] :failures-file ff :out out :proc {:run (doto (promise) (deliver 0))}})
          (#'nido-test/snapshot-report! h4)
          (is (= [["cut" 1 true] ["whole" 0 false]]
                 (map (juxt :child :exit :unnamed-failure) (:children @(:report h4)))))))
      (testing "a report the run set itself is kept"
        (let [h2 (#'nido-test/holdings)]
          (reset! (:report h2) {:exit 0 :children [] :failing []})
          (swap! (:started h2) conj {:label "x" :failures-file ff :out out :proc {:run (promise)}})
          (#'nido-test/snapshot-report! h2)
          (is (= {:exit 0 :children [] :failing []} @(:report h2)))))
      (testing "a later snapshot replaces an earlier one, naming what was reported meanwhile"
        (let [h3   (#'nido-test/holdings)
              ff3  (str (fs/path dir "failures3.edn"))
              run  (promise)]
          (spit ff3 (str (pr-str [:start "b-test"]) "\n"))
          (swap! (:started h3) conj {:label "bb shard 1/1" :failures-file ff3 :out out :proc {:run run}})
          (#'nido-test/snapshot-report! h3)
          (is (= [{:ns "b-test" :test nil}] (:failing @(:report h3))))
          (spit ff3 (str (pr-str [:fail "b-test" "t2"]) "\n" (pr-str [:end "b-test"]) "\n") :append true)
          (deliver run 1)
          (#'nido-test/snapshot-report! h3)
          (is (= [{:ns "b-test" :test "t2"}] (:failing @(:report h3))))
          (is (= [1] (mapv :exit (:children @(:report h3)))))))
      (finally (fs/delete-tree dir)))))

(deftest a-report-says-which-child-failed-naming-nothing
  (let [f (str (fs/create-temp-file {:prefix "failures" :suffix ".edn"}))
        _ (spit f (pr-str [:fail "q-test" "t"]))
        r (#'nido-test/suite-report 1 [{:label "bb shard 1/2" :exit 0 :text ""}
                                       {:label "JVM suite" :exit 1 :failures-file f}
                                       {:label "bb shard 2/2" :exit -1 :text "killed"}])]
    (is (= 1 (:exit r)))
    (is (= [{:ns "q-test" :test "t"}] (:failing r)))
    (is (= [false false true] (mapv :unnamed-failure (:children r))))))

(deftest a-child-that-ended-early-is-no-pass
  ;; [child-cut-short-fails-the-run] [report-marks-a-child-cut-short]
  (let [f    (str (fs/create-temp-file {:prefix "failures" :suffix ".edn"}))
        ran  (str f ".ran")
        cut? #(#'nido-test/cut-short? (merge {:exit 0 :nses ['a-test 'b-test] :failures-file f} %))]
    (spit f (str/join "\n" (map pr-str [[:start "a-test"] [:end "a-test"] [:start "b-test"]])))
    (is (cut? {}) "a namespace it died in")
    (is (cut? {:nses ['a-test 'z-test]}) "one it never came to")
    (is (cut? {:failures-file (str f ".absent")}))
    (is (not (cut? {:nses ['a-test]})))
    (is (not (cut? {:exit -1})) "one that ran to no exit is told apart already")
    (is (cut? {:nses nil :ran-file ran :text "Testing q-test\n\nRan 3 tests containing 4 assertions.\n0 failures, 0 errors.\n\nTesting r-test\n"})
        "the JVM suite, whatever summary a test of it printed before it ended the process")
    (spit ran "ran\n")
    (is (not (cut? {:nses nil :ran-file ran :text "Testing q-test"})))
    (spit f (str/join "\n" (map pr-str [[:start "a-test"] [:fail "a-test" "t"] [:end "a-test"] [:start "b-test"]])))
    (is (= [true] (mapv :unnamed-failure
                        (:children (#'nido-test/suite-report 1 [{:label "bb shard 1/1" :exit 1 :failures-file f :cut-short? true}]))))
        "also where it named a failing test, which is all a rerun would run")))

(deftest a-test-that-asks-docker-fails-the-run
  ;; [a-test-that-asks-docker-fails-the-run]
  (is (fs/starts-with? (fs/canonicalize (str (fs/which "docker"))) (fs/canonicalize (System/getenv "NIDO_MACHINE")))
      "the docker this very shard finds is the one its run made for it")
  (let [machine (str (fs/create-temp-dir {:prefix "asks-docker-"}))
        out     (str (fs/path machine "out.log"))
        ff      (str (fs/path machine "failures.edn"))
        child   {:label "bb shard 1/1" :machine machine :out out :failures-file ff :nses ['a-test] :exit 0}
        started (atom nil)
        ;; what a child is started with, run here: the command of its Job, in its environment
        run!    (fn [& argv]
                  (with-redefs [nido-test/suite-job! (fn [argv dir env _ _] (reset! started [argv dir env]))]
                    (#'nido-test/suite-child! argv machine machine {} out 1))
                  (let [[argv dir env] @started]
                    (apply p/shell {:dir dir :extra-env env :out :string :err :string :continue true} argv)))]
    (try
      (spit out "")
      (spit ff (str/join "\n" (map pr-str [[:start "a-test"] [:end "a-test"]])))
      (is (= [0 "ok\n"] ((juxt :exit :out) (run! "echo" "ok"))))
      (is (= 3 (:exit (run! "sh" "-c" "exit 3"))) "a child's own exit is its Job's")
      (is (= [0 []] ((juxt :exit :docker-calls) (#'nido-test/marked child))) "a child that asked nothing passes")
      ;; the test it stands for passes over the failure
      (let [r (run! "sh" "-c" "docker ps --filter 'label=a b'; echo \"answered $?\"; docker info || true")]
        (is (= [1 "answered 1\n"] ((juxt :exit :out) r)) "[full-suite-exit-is-every-jobs]: its Job itself fails, whatever its tests made of it")
        (is (str/includes? (:err r) "a unit test asked Docker: docker ps --filter label=a b")))
      (let [c (#'nido-test/marked (assoc child :exit (:exit (run! "true"))))]
        (is (= [1 ["docker ps --filter label=a b" "docker info"]] ((juxt :exit :docker-calls) c))
            "one that asked is no pass, though every test of it did, and each call is named")
        (is (= -1 (:exit (#'nido-test/marked (assoc child :exit -1)))) "one that failed already keeps its exit")
        (is (nil? (:exit (#'nido-test/marked (assoc child :exit nil)))) "one still running has none")
        (is (= [{:child "bb shard 1/1" :exit 1 :unnamed-failure true}] (:children (#'nido-test/suite-report 1 [c]))))
        (spit ff (str/join "\n" (map pr-str [[:start "a-test"] [:fail "a-test" "t"] [:end "a-test"]])))
        (is (= [true] (mapv :unnamed-failure (:children (#'nido-test/suite-report 1 [c]))))
            "also beside a failing test it named: that one passing on a rerun would hide the call"))
      (finally (fs/delete-tree machine)))))

(deftest a-jvm-suite-whose-test-runs-tests-of-its-own-is-read-right
  ;; [child-cut-short-fails-the-run] [report-names-every-failure]: the suite itself, over a tree whose one
  ;; JVM test runs a failing test of its own, which prints a failure and a summary, and then ends the
  ;; process with 0, fails or passes
  (let [base (str (fs/create-temp-dir {:prefix "cut-jvm-"}))
        root (core/nido-source-dir)
        run  (fn [ends & [before]]
               (spit (str (fs/path base "test-jvm" "early_test.clj"))
                     (str "(ns early-test (:require [clojure.test :refer [deftest is run-tests]]))\n"
                          "(create-ns 'inner)\n"
                          "(intern 'inner (with-meta 'fails {:test (fn [] (is false))}))\n"
                          before
                          "(deftest t (binding [clojure.test/*report-counters* nil] (run-tests 'inner)) (is true) " ends ")\n"))
               (let [child (#'nido-test/start-jvm-suite!
                            base {:machine (str (fs/create-temp-dir {:dir base})) :tmp base
                                  :env (assoc (select-keys (into {} (System/getenv)) ["NIDO_HOME" "NIDO_MACHINE"])
                                              "NIDO_TEST_HOME" (System/getenv "NIDO_HOME"))}
                            nil ['early-test] nil)]
                 (#'nido-test/marked (assoc child :exit (deref (:run (:proc child)) 300000 nil)))))]
    (try
      (doseq [d ["src" "resources" "test" "deps.edn"]] (fs/create-sym-link (fs/path base d) (fs/path root d)))
      (fs/create-dirs (fs/path base "test-jvm" "nido"))
      (fs/copy (fs/path root "test-jvm" "nido" "test_home_guard.clj") (fs/path base "test-jvm" "nido"))
      (let [c (run "(System/exit 0)")]
        (is (re-find #"Ran 1 tests containing 1 assertions" (:text c)) (:text c))
        (is (= [1 true] ((juxt :exit :cut-short?) c)) (:text c)))
      (let [c (run "")]
        (is (= [0 false] ((juxt :exit :cut-short?) c)) (:text c))
        (is (= [] (:failing (#'nido-test/suite-report 0 [c]))) "a failure the test itself brought about is none of the suite's"))
      (let [c (run "(is false)")]
        (is (= [1 false] ((juxt :exit :cut-short?) c)) (:text c))
        (is (= [{:ns "early-test" :test "t"}] (:failing (#'nido-test/suite-report 1 [c])))
            "the test that failed, by its own namespace and not by the last one it ran"))
      (let [c (run "(is false)" "(clojure.test/use-fixtures :once (fn [f] (run-tests 'inner) (f)))\n")]
        (is (= [1 false] ((juxt :exit :cut-short?) c)) (:text c))
        (is (= [{:ns "early-test" :test "t"}] (:failing (#'nido-test/suite-report 1 [c])))
            "a fixture that ran another namespace first takes no failure from its own, and brings none of that one's"))
      (finally (fs/delete-tree base)))))

(deftest the-suite-run-is-the-loaded-tree-s-own
  ;; [test-verb-dispatch]
  (with-redefs [core/nido-source-dir (constantly "/the/loaded/tree")
                nido-test/discover-test-namespaces (fn [root & _] (throw (ex-info "looked" {:root root})))]
    (is (= "/the/loaded/tree" (try (#'nido-test/run-in-children! {} {} 1) (catch clojure.lang.ExceptionInfo e (:root (ex-data e))))))))

(deftest skip-fukan-leaves-the-other-named-tests-to-run
  (let [planned (atom nil)
        run (fn [tests]
              (reset! planned nil)
              (with-redefs [nido-test/reserve-children! (fn [_ n] (reset! planned n) {:refused "planned"})]
                (binding [*err* (java.io.StringWriter.)]
                  (#'nido-test/run-in-children! {} {:skip-fukan true :tests tests} 1))))]
    (run '[nido.review.implementation-fabric-test tasks.nido-test-test])
    (is (= 1 @planned) "the marked namespace is left out and the other planned")
    (run '[no.such-test tasks.nido-test-test])
    (is (nil? @planned) "one that is not there still refuses the run")))
