(ns tasks.nido-verify-test
  (:require [babashka.fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string]
            [clojure.test :refer [deftest is testing]]
            [nido.boot.jobs]
            [nido.platform.jj]
            [nido.platform.test-slot]
            [nido.platform.verdict]
            [tasks.nido-verify]))

(def ^:private judge #'tasks.nido-verify/judge)
(def ^:private fails? #'tasks.nido-verify/fails?)
(def ^:private bisect #'tasks.nido-verify/bisect)

(deftest green-only-when-both-pass
  (is (= {:verdict :green} (judge nil 0 0)))
  (is (= :red (:verdict (judge nil 1 0))) "the suite failed")
  (is (= :red (:verdict (judge nil 0 1))) "the design check found a violation")
  (is (= :red (:verdict (judge nil 2 0))) "a suite that ran to a non-zero exit")
  (testing "undecided, saying why"
    (is (= :undecided (:verdict (judge "no workspace" nil nil))))
    (is (= "no workspace" (:why (judge "no workspace" nil nil))))
    (is (= :undecided (:verdict (judge nil nil 0))) "the suite did not run to an exit")
    (is (= :undecided (:verdict (judge nil 0 2))) "the design check could not decide")
    (is (string? (:why (judge nil 0 nil))))))

(deftest a-report-names-a-test-or-its-namespace-failing
  (let [r {:failing [{:ns "a-test" :test "t1"} {:ns "b-test" :test nil}]}]
    (is (fails? r {:ns "a-test" :test "t1"}))
    (is (not (fails? r {:ns "a-test" :test "t2"})))
    (is (not (fails? r {:ns "b-test" :test "anything"}))
        "its namespace failing as a whole is not the named test reported failing")
    (is (fails? r {:ns "b-test" :test nil}) "a namespace whole fails when it failed as a whole")
    (is (fails? r {:ns "a-test" :test nil}) "a namespace whole fails when any of its tests does")
    (is (not (fails? r {:ns "c-test" :test nil})))
    (is (not (fails? nil {:ns "a-test" :test "t1"})))))

(deftest bisection-finds-the-transition
  (let [range ["c1" "c2" "c3" "c4" "c5" "c6"]
        t     {:ns "a-test" :test "t"}
        runs  (atom [])
        at    (fn [first-bad]
                (fn [c ns]
                  (swap! runs conj [c ns])
                  (if (>= (.indexOf range c) (.indexOf range first-bad))
                    {:failing [t]}
                    {:failing []})))]
    (doseq [first-bad range]
      (reset! runs [])
      (is (= {:first-failing first-bad} (bisect range t (at first-bad))) first-bad)
      (is (every? #(= "a-test" (second %)) @runs) "each run runs only the test's namespace")
      (is (not (some #{["c6" "a-test"]} @runs)) "the red commit is known to fail and not run again"))
    (testing "a run that failed some other test, named, says the bisected one passes"
      (let [at (fn [c _]
                 (if (#{"c1" "c2" "c3" "c4"} c)
                   {:exit 1 :failing [{:ns "a-test" :test "other"}] :children [{:child "x" :exit 1 :unnamed-failure false}]}
                   {:exit 1 :failing [t] :children [{:child "x" :exit 1 :unnamed-failure false}]}))]
        (is (= {:first-failing "c5"} (bisect range t at)))))
    (testing "a single commit after the green base is it"
      (is (= {:first-failing "c1"} (bisect ["c1"] t (fn [& _] (throw (ex-info "not run" {})))))))
    (testing "a bisection run that did not run to an exit says why"
      (is (:unbisected (bisect range t (fn [_ _] {:failed "did not run to an exit"})))))))

(deftest an-inconclusive-bisection-run-is-no-pass
  (let [range   ["c1" "c2" "c3" "c4" "c5" "c6"]
        t       {:ns "a-test" :test "t"}
        unnamed [{:child "bb shard 1/1" :exit 1 :unnamed-failure true}]
        named   [{:child "x" :exit 1 :unnamed-failure false}]]
    (doseq [[label report why]
            [["a child failed naming no failing test"
              {:exit 1 :failing [] :children unnamed} #"naming no failing test"]
             ["one child failed so beside one that named another test"
              {:exit 1 :failing [{:ns "a-test" :test "other"}] :children (into named unnamed)} #"naming no failing test"]
             ["the run failed with no child and no failure named"
              {:exit 2 :failing [] :children []} #"exit 2\) naming no failing test"]
             ["the namespace did not load"
              {:exit 1 :failing [{:ns "a-test" :test nil}] :children unnamed} #"naming no failing test"]
             ["the namespace named another test and never ended"
              {:exit 1 :failing [{:ns "a-test" :test "other"} {:ns "a-test" :test nil}] :children named} #"as a whole"]]]
      (testing label
        (let [r (bisect range t (fn [_ _] report))]
          (is (nil? (:first-failing r)) "no commit is blamed")
          (is (re-find why (str (:unbisected r))))
          (is (re-find #"the bisection run at c3 " (str (:unbisected r))) "naming the commit"))))
    (testing "a run that reports the test failing is a failure, whatever else failed unnamed"
      (is (= {:first-failing "c1"}
             (bisect range t (fn [_ _] {:exit 1 :failing [t] :children (into named unnamed)})))))
    (testing "a namespace bisected whole fails where it fails as a whole"
      (is (= {:first-failing "c1"}
             (bisect range {:ns "a-test" :test nil}
                     (fn [_ _] {:exit 1 :failing [{:ns "a-test" :test nil}] :children unnamed})))))))

(deftest a-bisection-run-answers-for-its-own-exit
  (with-redefs [tasks.nido-verify/jj-out       (fn [& _] "c1\nc2\n")
                tasks.nido-verify/in-workspace (fn [_ _ f] (f "/ws/tree"))
                tasks.nido-verify/suite!       (fn [& _] {:exit 2 :report {:exit 0 :failing [] :children []}})]
    (with-out-str
      (let [[r] (#'tasks.nido-verify/bisect-all "/co" "c2" "base" [{:ns "a-test" :test "t"}] {})]
        (is (nil? (:first-failing r)))
        (is (re-find #"exit 2" (str (:unbisected r))))))))

(deftest a-red-verdict-says-when-its-suite-named-no-failure
  (let [why #'tasks.nido-verify/red-why]
    (is (re-find #"exited 1 naming no failing test.*bb shard 1/1"
                 (why {:exit 1 :design 0
                       :report {:exit 1 :failing []
                                :children [{:child "bb shard 1/1" :exit 1 :unnamed-failure true}]}})))
    (is (re-find #"wrote no report" (why {:exit 1 :design 0 :report nil})))
    (is (nil? (why {:exit 1 :design 0 :report {:exit 1 :failing [{:ns "a" :test "t"}]
                                               :children [{:child "x" :exit 1 :unnamed-failure false}]}}))
        "failing tests named, nothing more to say")))

(deftest a-job-ended-without-an-exit-is-no-exit
  (with-redefs [nido.boot.jobs/command-runner (fn [_] (fn [_ _] {:exit -1 :err "its Job ended cancelled"}))]
    (is (nil? (#'tasks.nido-verify/run-job! :test-suite "/tmp" {} ["bb"])))))

(deftest a-verification-that-is-ended-ends-the-job-it-runs-and-starts-no-other
  (let [hook (atom nil) ended (atom 0) running (promise)
        on-shutdown! (fn [f] (reset! hook f) (fn [] nil))]
    (with-redefs [tasks.nido-verify/on-shutdown! on-shutdown!
                  nido.boot.jobs/command-runner
                  (fn [_] (fn [_ _]
                            (deliver running true)
                            (try (Thread/sleep 60000) {:exit 0 :out ""}
                                 ;; as the job-client does: the interrupt ends the Job, and is answered
                                 (catch InterruptedException _ (swap! ended inc) {:exit -1 :err "its Job ended cancelled"}))))]
      (let [run (future (try (#'tasks.nido-verify/run-job! :test-suite "/tmp" {} ["bb"])
                             (catch Exception e (ex-message e))))]
        @running
        (@hook)
        (is (= 1 @ended) "the hook returns once the Job has ended")
        (is (re-find #"was ended" (str (deref run 5000 :stuck))) "and its caller goes no further")))))

(deftest the-green-base-is-read-over-every-ancestor
  (let [revsets (atom [])]
    (with-redefs [tasks.nido-verify/jj-out (fn [_ & args] (swap! revsets conj (nth args 3)) "b\nc\n")
                  nido.platform.verdict/verdict-of (fn [c] (when (= "c" c) {:verdict :green}))]
      (is (= "c" (#'tasks.nido-verify/green-base "/co" "a")))
      (is (= ["::a ~ a"] @revsets)))))

(deftest a-workspace-is-forgotten-when-the-process-is-ended
  (let [ran (atom 0)
        f   (#'tasks.nido-verify/on-shutdown! #(swap! ran inc))]
    (f) (f)
    (is (= 1 @ran) "run once, and its hook unregistered")))

(deftest the-bisection-range-excludes-every-ancestor-of-the-green-base
  (let [revsets (atom [])]
    (with-redefs [tasks.nido-verify/jj-out (fn [_ & args] (swap! revsets conj (nth args 4)) "c\n")]
      (#'tasks.nido-verify/bisect-all "/co" "c" "b" [{:ns "x" :test "t"}] {})
      (is (= ["first_ancestors(c) ~ ::b"] @revsets)
          "the base may sit off the first-parent line, through a merge: all of its ancestors are excluded"))))

(deftest a-design-check-that-checked-nothing-is-undecided
  (let [answer (atom nil)]
    (with-redefs [nido.boot.jobs/command-runner (fn [_] (fn [_ _] @answer))]
      (reset! answer {:exit 0 :out "design:check ok · /tmp/x belongs to no registered project — nothing to check\n"})
      (is (= 2 (#'tasks.nido-verify/design-check! "/tmp/x")) "exit 0 for no project is no reading")
      (reset! answer {:exit 0 :out "design:check · fukan: /f @ abc\ndesign:check ok · nido stands up its declared design\n"})
      (is (= 0 (#'tasks.nido-verify/design-check! "/tmp/x")))
      (reset! answer {:exit 1 :out "design:check REFUSED · 1 violation of nido's declared design\n"})
      (is (= 1 (#'tasks.nido-verify/design-check! "/tmp/x"))))))

(deftest a-workspace-is-made-inside-the-checkout-where-it-is-ignored
  (is (= "/co/.cpcache/nido-verify" (#'tasks.nido-verify/workspace-root "/co"))))

(deftest a-workspace-holds-every-file-of-the-commit-whatever-the-checkout-leaves-out
  (let [co  (str (babashka.fs/create-temp-dir {:prefix "sparse"}))
        jj! (fn [& args]
              (let [r (apply nido.platform.jj/jj! co args)]
                (is (zero? (:exit r)) (str args " " (:err r)))))]
    (try
      (jj! "git" "init")
      (doseq [f ["src/a.clj" "test-jvm/a_test.clj"]]
        (babashka.fs/create-dirs (babashka.fs/parent (babashka.fs/path co f)))
        (spit (str (babashka.fs/path co f)) "(ns a)"))
      (jj! "commit" "-m" "both")
      (jj! "sparse" "set" "--clear" "--add" "src")
      (is (not (babashka.fs/exists? (babashka.fs/path co "test-jvm/a_test.clj"))) "the checkout leaves it out")
      (let [{:keys [name dir failed] :as ws} (#'tasks.nido-verify/workspace! co "@-")
            listed #(:out (nido.platform.jj/jj! co "workspace" "list" "-T" "name ++ \"\\n\""))]
        (is (nil? failed))
        (is (babashka.fs/exists? (babashka.fs/path (str dir) "src/a.clj")))
        (is (babashka.fs/exists? (babashka.fs/path (str dir) "test-jvm/a_test.clj")))
        (is (= #{"default" name} (set (clojure.string/split-lines (listed)))))
        (#'tasks.nido-verify/forget! co ws)
        (is (= "default" (listed)))
        (is (not (babashka.fs/exists? (str dir)))))
      (finally (babashka.fs/delete-tree co {:force true})))))

(deftest the-sweep-forgets-and-removes-what-an-earlier-run-left
  (let [co     (str (babashka.fs/create-temp-dir {:prefix "sweep"}))
        root   (#'tasks.nido-verify/workspace-root co)
        left   (str (babashka.fs/path root "nido-verify-old"))
        forgot (atom [])]
    (babashka.fs/create-dirs (babashka.fs/path left "tree"))
    (with-redefs [tasks.nido-verify/jj-out (fn [_ & _] "default\nnido-verify-abc\nsession-x\n")
                  nido.platform.jj/jj!     (fn [_ & args] (swap! forgot conj (last args)) {:exit 0})]
      (#'tasks.nido-verify/sweep! co))
    (is (= ["nido-verify-abc"] @forgot) "only a verification's workspaces")
    (is (not (babashka.fs/exists? left)))))

(defn- stderr-of [f]
  (let [err (java.io.StringWriter.)]
    (with-out-str (binding [*err* err] (f)))
    (str err)))

(deftest a-cleanup-step-is-tried-a-bounded-number-of-times
  (let [n (atom 0)]
    (with-redefs [tasks.nido-verify/tries 3]
      (is (= "no" (#'tasks.nido-verify/attempt #(do (swap! n inc) "no"))))
      (is (= 3 @n) "given up after that many tries")
      (reset! n 0)
      (is (nil? (#'tasks.nido-verify/attempt #(when (< (swap! n inc) 2) (throw (ex-info "busy" {}))))))
      (is (= 2 @n) "and tried no more once it did"))))

(deftest a-cleanup-given-up-on-is-named-and-tried-again-by-a-later-sweep
  (let [co     (str (babashka.fs/create-temp-dir {:prefix "uncleaned"}))
        left   (babashka.fs/path (#'tasks.nido-verify/workspace-root co) "nido-verify-old")
        broken (atom true)
        forgot (atom [])
        ws     {:name "nido-verify-abc" :dir (str (babashka.fs/path left "tree"))}
        delete babashka.fs/delete-tree
        named? (fn [err]
                 (is (re-find #"could not forget workspace nido-verify-abc: jj is busy" err))
                 (is (re-find #"could not remove \S*nido-verify-old: it is held" err)))]
    (try
      (babashka.fs/create-dirs (:dir ws))
      (with-redefs [tasks.nido-verify/tries      1
                    tasks.nido-verify/jj-out     (fn [& _] "default\nnido-verify-abc\n")
                    nido.platform.jj/jj!         (fn [_ & args]
                                                   (if @broken {:exit 1 :err "jj is busy"}
                                                       (do (swap! forgot conj (last args)) {:exit 0})))
                    babashka.fs/delete-tree      (fn [& args]
                                                   (if @broken (throw (ex-info "it is held" {})) (apply delete args)))]
        (testing "by the run that made it" (named? (stderr-of #(#'tasks.nido-verify/forget! co ws))))
        (testing "by a sweep" (named? (stderr-of #(#'tasks.nido-verify/sweep! co))))
        (is (babashka.fs/exists? left))
        (reset! broken false)
        (is (= "" (stderr-of #(#'tasks.nido-verify/sweep! co))))
        (is (= ["nido-verify-abc"] @forgot))
        (is (not (babashka.fs/exists? left)) "a later sweep cleaned it"))
      (finally (delete co {:force true})))))

(deftest a-sweep-that-cannot-read-what-is-left-says-so-and-still-removes-the-directories
  (doseq [[label jj-out] {"jj failed" (constantly nil)
                          "jj threw"  (fn [& _] (throw (ex-info "jj ran out of its time" {})))}]
    (testing label
      (let [co   (str (babashka.fs/create-temp-dir {:prefix "unlisted"}))
            left (babashka.fs/path (#'tasks.nido-verify/workspace-root co) "nido-verify-old")]
        (try
          (babashka.fs/create-dirs left)
          (with-redefs [tasks.nido-verify/tries 1 tasks.nido-verify/jj-out jj-out]
            (is (re-find #"could not read which workspaces are left"
                         (stderr-of #(#'tasks.nido-verify/sweep! co)))))
          (is (not (babashka.fs/exists? left)))
          (finally (babashka.fs/delete-tree co {:force true})))))))

;; ── what a run records however it ends ──────────────────────────────────────

(def ^:private commit "0123456789abcdef0123456789abcdef01234567")

(def ^:private red-suite
  {:exit 1 :wall-ms 5 :report {:exit 1 :failing [{:ns "a-test" :test "t"}] :children []}})

(defn- verifying
  "Run `verify*` of `commit` with the machine stubbed out of it — no jj, no Job, no slot, no real
   shutdown hook — under `stubs` ({:suite :design :green-base :bisect-all :sweep :record :slot}, each a
   function standing in for the verification's own), and answer {:exit :recorded}: its exit code,
   or what it threw, and every verdict it kept, in order. `stubs`'s :suite and :design are handed
   `interrupt!`, which does what a signal would: it runs the registered hooks."
  [{:keys [suite design green-base bisect-all sweep record slot]}]
  (let [recorded   (atom [])
        hooks      (atom [])
        interrupt! #(doseq [f @hooks] (f))]
    (with-redefs [tasks.nido-verify/nido-checkout       (constantly {:dir "/co"})
                  tasks.nido-verify/resolve-main-commit (constantly {:commit commit})
                  tasks.nido-verify/in-workspace        (fn [_ _ f] (f "/ws/tree"))
                  tasks.nido-verify/sweep!              (or sweep (constantly nil))
                  tasks.nido-verify/suite!              (fn [& _] (suite interrupt!))
                  tasks.nido-verify/design-check!       (fn [_] (design interrupt!))
                  tasks.nido-verify/green-base          (or green-base (constantly nil))
                  tasks.nido-verify/bisect-all          (or bisect-all @#'tasks.nido-verify/bisect-all)
                  tasks.nido-verify/on-shutdown!        (fn [f] (let [once (let [d (delay (f))] (fn [] @d))]
                                                                  (swap! hooks conj once)
                                                                  once))
                  tasks.nido-verify/tries               1
                  nido.platform.jj/fetch-origin!        (constantly {:exit 0})
                  nido.platform.test-slot/with-slot     (or slot (fn [_ _ f] (f {:id "h"})))
                  nido.platform.test-slot/hold-env      (constantly {})
                  nido.platform.verdict/record!         (fn [v] (when record (record v)) (swap! recorded conj v) v)]
      (let [exit (atom nil)]
        (with-out-str (reset! exit (try (#'tasks.nido-verify/verify* nil) (catch Throwable t t))))
        {:exit @exit :recorded @recorded}))))

(defn- red-with-its-failing-test? [{:keys [recorded]}]
  (is (= 1 (count recorded)) "one verdict, no more")
  (let [v (first recorded)]
    (is (= :red (:verdict v)) (str "recorded " (pr-str v)))
    (is (= 1 (:exit (:suite v))))
    (is (= [["a-test" "t"]] (mapv (juxt :ns :test) (:failing v))) "what the report named is kept")
    (is (every? #(or (:unbisected %) (:first-failing %)) (:failing v)))))

(deftest a-red-found-before-the-run-failed-is-recorded-red
  (testing "the design check threw after the suite failed"
    (let [r (verifying {:suite (constantly red-suite) :design (fn [_] (throw (ex-info "boom" {})))})]
      (red-with-its-failing-test? r)
      (is (= 1 (:exit r)))
      (is (re-find #"boom" (:why (first (:recorded r)))) "and says how the run ended")))
  (testing "an Error, not only an Exception"
    (let [r (verifying {:suite (constantly red-suite) :design (fn [_] (throw (AssertionError. "boom")))})]
      (red-with-its-failing-test? r)
      (is (= 1 (:exit r)))))
  (testing "reading the green ancestor, bisecting or the closing sweep threw"
    (let [boom (fn [& _] (throw (ex-info "boom" {})))
          swept (atom 0)]
      (red-with-its-failing-test? (verifying {:suite (constantly red-suite) :design (constantly 0) :green-base boom}))
      (red-with-its-failing-test? (verifying {:suite (constantly red-suite) :design (constantly 0)
                                              :green-base (constantly "base") :bisect-all boom}))
      (red-with-its-failing-test? (verifying {:suite (constantly red-suite) :design (constantly 0)
                                              :sweep (fn [_] (when (= 2 (swap! swept inc)) (boom)))}))))
  (testing "the store refused it at first"
    (let [n (atom 0)]
      (red-with-its-failing-test? (verifying {:suite (constantly red-suite) :design (constantly 0)
                                              :record (fn [_] (when (= 1 (swap! n inc)) (throw (ex-info "disk full" {}))))}))))
  (testing "the store took it only on the run's last try: the exit code still answers for it"
    (let [n (atom 0)
          r (verifying {:suite (constantly red-suite) :design (constantly 0)
                        :record (fn [_] (when (<= (swap! n inc) 2) (throw (ex-info "disk full" {}))))})]
      (red-with-its-failing-test? r)
      (is (= 1 (:exit r)))))
  (testing "the design check found the violation"
    (let [r (verifying {:suite (constantly {:exit 0 :wall-ms 5 :report {:exit 0 :failing []}}) :design (constantly 1)
                        :green-base (fn [& _] (throw (ex-info "boom" {})))})]
      (is (= [:red] (mapv :verdict (:recorded r))))
      (is (= {:exit 1} (:design (first (:recorded r))))))))

(deftest a-red-found-before-the-run-was-interrupted-is-recorded-red
  (let [r (verifying {:suite (constantly red-suite) :design (fn [interrupt!] (interrupt!) 0)
                      :green-base (constantly "base")
                      :bisect-all (fn [& _] (throw (ex-info "the process is ending" {})))})]
    (red-with-its-failing-test? r)
    (is (= "base" (:green-base (first (:recorded r)))))))

(deftest a-run-that-found-nothing-red-is-recorded-undecided-once
  (doseq [[label stubs] {"the suite threw"        {:suite (fn [_] (throw (ex-info "boom" {}))) :design (constantly 0)}
                         "interrupted in the suite" {:suite (fn [interrupt!] (interrupt!) red-suite) :design (constantly 0)}
                         "the design check threw" {:suite (constantly {:exit 0 :wall-ms 5 :report nil})
                                                   :design (fn [_] (throw (ex-info "boom" {})))}}]
    (testing label
      (let [{:keys [recorded exit]} (verifying stubs)]
        (is (= [:undecided] (mapv :verdict recorded)))
        (is (not-empty (:why (first recorded))) "saying why")
        (is (= 2 exit))))))

(deftest a-cleanup-that-fails-leaves-the-verdict-as-it-was
  (let [sweep @#'tasks.nido-verify/sweep!
        boom  (fn [& _] (throw (ex-info "jj is busy" {})))
        green {:exit 0 :wall-ms 5 :report {:exit 0 :failing [] :children []}}]
    (doseq [[suite verdict exit] [[green :green 0] [red-suite :red 1]]]
      (let [r   (atom nil)
            err (stderr-of #(reset! r (with-redefs [tasks.nido-verify/jj-out boom]
                                        (verifying {:suite (constantly suite) :design (constantly 0) :sweep sweep}))))]
        (is (= [verdict] (mapv :verdict (:recorded @r))))
        (is (= exit (:exit @r)))
        (is (= 2 (count (re-seq #"could not read which workspaces are left" err)))
            "the sweep before and the sweep after each said so")))))

(deftest every-attempt-to-record-is-made-while-the-slot-is-held
  (let [holding  (atom false)
        attempts (atom [])
        slot     (fn [_ _ f] (reset! holding true) (try (f {:id "h"}) (finally (reset! holding false))))
        run      (fn [takes?]
                   (reset! attempts [])
                   (verifying {:suite (constantly red-suite) :design (constantly 0) :slot slot
                               :record (fn [_]
                                         (swap! attempts conj @holding)
                                         (when-not (takes? (count @attempts)) (throw (ex-info "disk full" {}))))}))]
    (testing "a store that never takes it"
      (let [{:keys [exit recorded]} (run (constantly false))]
        (is (= [] recorded))
        (is (re-find #"disk full" (str (ex-message exit))) "the run fails, saying why nothing was recorded")
        (is (seq @attempts))
        (is (every? true? @attempts) (pr-str @attempts))))
    (testing "a store that takes it on a later try"
      (doseq [n [2 3]]
        (let [{:keys [exit recorded]} (run #(>= % n))]
          (is (= [:red] (mapv :verdict recorded)))
          (is (= 1 exit))
          (is (every? true? @attempts) (pr-str @attempts)))))))

(deftest an-interrupt-after-the-slot-is-released-records-nothing
  (let [holding  (atom false)
        attempts (atom [])
        late     (atom nil)
        {:keys [recorded]}
        (verifying {:suite  (fn [interrupt!] (reset! late interrupt!) red-suite) :design (constantly 0)
                    ;; the hook has begun, and its attempt comes only once the hold has ended
                    :slot   (fn [_ _ f]
                              (reset! holding true)
                              (try (f {:id "h"}) (finally (reset! holding false) (@late))))
                    :record (fn [_] (swap! attempts conj @holding) (throw (ex-info "disk full" {})))})]
    (is (= [] recorded))
    (is (every? true? @attempts) (pr-str @attempts))))

(deftest a-slot-never-granted-is-recorded-undecided
  (let [{:keys [recorded exit]} (verifying {:suite (fn [_] (throw (ex-info "never started" {}))) :design (constantly 0)
                                            :slot  (fn [& _] (throw (ex-info "the line could not be joined" {})))})]
    (is (= [:undecided] (mapv :verdict recorded)))
    (is (re-find #"the line could not be joined" (:why (first recorded))))
    (is (= 2 exit))))

(deftest a-run-that-resolved-no-commit-refuses
  (let [recorded (atom [])
        boom     (fn [& _] (throw (ex-info "jj ran out of its time" {})))]
    (with-redefs [tasks.nido-verify/nido-checkout (constantly {:dir "/co"})
                  nido.platform.jj/fetch-origin!  boom
                  tasks.nido-verify/sweep!        (constantly nil)
                  nido.platform.test-slot/with-slot (fn [_ _ f] (f {:id "h"}))
                  nido.platform.verdict/record!   #(swap! recorded conj %)]
      (let [exit (atom nil)
            out  (with-out-str (reset! exit (#'tasks.nido-verify/verify* nil)))]
        (is (= 2 @exit))
        (is (re-find #"REFUSED — .*jj ran out of its time" out))
        (is (= [] @recorded))))))

(deftest a-refused-run-still-sweeps-what-an-earlier-run-left
  (let [swept (atom [])
        held  (atom false)]
    (with-redefs [tasks.nido-verify/nido-checkout       (constantly {:dir "/co"})
                  tasks.nido-verify/resolve-main-commit (constantly {:refused "nope does not resolve in /co"})
                  tasks.nido-verify/sweep!              #(swap! swept conj [% @held])
                  nido.platform.jj/fetch-origin!        (constantly {:exit 0})
                  nido.platform.test-slot/with-slot     (fn [_ _ f] (reset! held true)
                                                          (try (f {:id "h"}) (finally (reset! held false))))
                  nido.platform.verdict/record!         (fn [_] (throw (ex-info "never recorded" {})))]
      (let [exit (atom nil)
            out  (with-out-str (reset! exit (#'tasks.nido-verify/verify* "nope")))]
        (is (= 2 @exit))
        (is (re-find #"REFUSED — nope does not resolve" out))
        (is (= [["/co" true]] @swept) "the checkout is swept, under the slot")))))

(deftest a-signalled-verification-keeps-the-red-it-found
  ;; A process of its own, ended by SIGTERM while its design check runs: the hook's recording, for
  ;; real, into a store of its own.
  (let [home   (str (babashka.fs/create-temp-dir {:prefix "verify-signal"}))
        in     (str (babashka.fs/path home "in-design-check"))
        file   (str (babashka.fs/path home "verdicts" (str commit ".edn")))
        script (pr-str
                `(do (require 'tasks.nido-verify)
                     (with-redefs [tasks.nido-verify/nido-checkout       (constantly {:dir "/co"})
                                   tasks.nido-verify/resolve-main-commit (constantly {:commit ~commit})
                                   tasks.nido-verify/in-workspace        (fn [a# b# f#] (f# "/ws/tree"))
                                   tasks.nido-verify/sweep!              (constantly nil)
                                   tasks.nido-verify/suite!              (constantly ~red-suite)
                                   tasks.nido-verify/design-check!       (fn [a#] (spit ~in "") (Thread/sleep 60000) 0)
                                   tasks.nido-verify/green-base          (constantly nil)
                                   nido.platform.jj/fetch-origin!        (constantly {:exit 0})
                                   nido.platform.test-slot/with-slot     (fn [a# b# f#] (f# {:id "h"}))
                                   nido.platform.test-slot/hold-env      (constantly {})
                                   nido.platform.clutch/current          (constantly [:legacy ~home])]
                       (tasks.nido-verify/verify))))
        proc   (p/process {:out :string :err :out :shutdown nil}
                          "bb" "--config" (str (babashka.fs/absolutize "bb.edn")) "-e" script)
        until  (System/currentTimeMillis)]
    (try
      (while (and (p/alive? proc) (not (babashka.fs/exists? in)) (< (- (System/currentTimeMillis) until) 60000))
        (Thread/sleep 50))
      (is (babashka.fs/exists? in) (str "it reached its design check" (when-not (p/alive? proc) (str ": " (:out @proc)))))
      (p/shell {:continue true} "kill" "-TERM" (str (.pid ^Process (:proc proc))))
      (is (deref proc 30000 nil) "it ended once signalled")
      (is (= :red (:verdict (edn/read-string (slurp file)))))
      (finally
        (when (p/alive? proc) (p/destroy-tree proc))
        (babashka.fs/delete-tree home)))))
