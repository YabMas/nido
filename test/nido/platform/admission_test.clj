(ns nido.platform.admission-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.admission :as admission]
   [nido.platform.enclosure]
   [nido.platform.launch :as launch]))

(def ^:private GiB (* 1024 1024 1024))
(def ^:private headroom @#'admission/headroom-bytes)

(def ^:private reading
  "The stubbed host: what each read of it answers. Tests move it to release or press memory."
  (atom nil))

(def ^:private costs
  {:heavy {:kind :heavy :peak-bytes (* 8 GiB)
           :measured {:at "2026-11-28T00:00:00Z" :host "test" :samples 3 :bench "test"}}
   :light {:kind :light :peak-bytes (* 1 GiB)
           :measured {:at "2026-11-28T00:00:00Z" :host "test" :samples 3 :bench "test"}}})

(def ^:private real-cost-table
  "The cost table as nido reads it, kept before any test stubs it."
  @#'admission/*read-cost-table*)

(def ^:private real-root
  "Where the records live as nido reads it, kept before any test stubs it."
  @#'admission/*root*)

(def ^:private real-read-host
  "The reading as nido takes it, kept before any test stubs it."
  @#'admission/*read-host*)

(def ^:private real-read-pool
  "A pool's reading as nido takes it, kept before any test stubs it."
  @#'admission/*read-pool*)

(def ^:private host-root
  "The host's gate directory for the protocol this code declares."
  @#'admission/host-root)

(def ^:private unversioned-root
  "The gate directory of code from before protocol versions were declared — written out, since that
   code is what holds it to this path."
  "/tmp/nido-admission")

(def ^:private root (atom nil))

(def ^:private ^:dynamic *elsewhere?*
  "True on a thread standing in for a start another process makes: every thread of this one is
   inside whatever lease it holds, so a start this test means as not nested runs with this set."
  false)

(def ^:private real-enclosing @#'admission/enclosing)

(use-fixtures :each
  (fn [f]
    (let [d (fs/create-temp-dir {:prefix "nido-admission-test"})]
      (reset! reading {:available-bytes (* 64 GiB) :pressure 0.0 :processes [] :load 0.0 :cores 14})
      (reset! root (fs/path d "admission"))
      (try
        (with-redefs-fn {#'admission/*root*            (fn [] @root)
                         #'admission/*log-root*        (fn [] (fs/path d "log"))
                         #'admission/*own-unit*        (constantly "nido-run-x-0123456789abcdef.scope")
                         #'admission/*read-host*       (fn [] @reading)
                         #'admission/*read-cost-table* (constantly costs)
                         #'admission/*inherited-lease* (constantly nil)
                         #'admission/*own-cgroup*      (constantly nil)
                         #'admission/*own-tag*         (constantly nil)
                         #'admission/*cgroup-of*       (constantly nil)
                         #'admission/*read-pool*       (constantly {:limit-bytes nil :used-bytes nil})
                         #'admission/*terminal?*       (constantly false)
                         #'admission/enclosing         (fn [] (when-not *elsewhere?* (real-enclosing)))
                         #'admission/poll-ms           20}
          (fn [] (reset! @#'admission/entered nil) (f)))
        (finally
          (reset! @#'admission/entered nil)
          (doseq [id (keys @@#'admission/held)] (admission/release! {:id id}))
          (fs/delete-tree d))))))

(defn- admit-async
  "Start an admission on its own thread; the future answers its lease. Unless it names the lease
   it is nested in, it stands in for a start another process makes, nested in nothing here."
  ([kind] (admit-async kind {}))
  ([kind opts] (future (binding [*elsewhere?* (not (:nested-in opts))] (admission/admit! kind opts)))))

(defn- settles?
  "Whether future `f` is realized within `ms`."
  [f ms]
  (not= ::pending (deref f ms ::pending)))

(defn- wait-until [pred]
  (loop [n 0]
    (cond (pred) true
          (> n 250) false
          :else (do (Thread/sleep 20) (recur (inc n))))))

(deftest the-cost-table-refuses-an-entry-without-its-measurement
  (let [bad (fs/create-temp-file {:suffix ".edn"})]
    (spit (fs/file bad) (pr-str {:costs [{:kind :x :peak-bytes 10}]}))
    (with-redefs [clojure.java.io/resource (fn [_] (.toURL (fs/file bad)))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without a measurement"
                            (real-cost-table))))
    (fs/delete bad)))

(deftest the-checked-in-cost-table-measures-every-kind-nido-admits
  (let [table (real-cost-table)]
    (doseq [k [:fukan :session-start :agent-run]]
      (testing (str k)
        (is (pos-int? (get-in table [k :peak-bytes])))
        (is (pos-int? (get-in table [k :measured :samples])))))))

(deftest a-start-is-held-while-memory-less-what-leases-owe-is-below-its-cost
  (let [first-lease (admission/admit! :heavy {})]
    (testing "admitted while it fits"
      (is (= :heavy (:kind first-lease))))
    ;; 64 GiB available, the first lease owes its whole 8 GiB (it covers nothing yet).
    ;; Left: 56 GiB. Drop what is available to 12 GiB: 12 − 8 owed = 4 < 8 + headroom.
    (swap! reading assoc :available-bytes (* 12 GiB))
    (let [second (admit-async :heavy)]
      ;; a loaded machine can start the future late: held is its waiting, not its not yet asking
      (is (wait-until #(= 1 (count (:waiters (admission/status))))) "held: it waits")
      (is (not (settles? second 300)) "held: available less outstanding is below its cost")
      (testing "admitted once enough is released"
        (admission/release! first-lease)
        (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom))
        (is (settles? second 2000))
        (is (= :heavy (:kind @second)))
        (admission/release! @second)))))

(deftest a-lease-owes-its-request-less-what-its-container-uses
  ;; Its container is a wrapper process, 4242, which the stub reads as alive.
  (with-redefs-fn {#'admission/process-alive? (let [real @#'admission/process-alive?]
                                                (fn [pid start] (or (= 4242 pid) (real pid start))))}
    (fn []
      (let [l (admission/contain! (admission/admit! :heavy {}) {:pid 4242})]
        (swap! reading assoc
               :available-bytes (+ (* 8 GiB) headroom (* 2 GiB))
               ;; the wrapper already holds 6 GiB — and its child 1 GiB more — so the lease owes
               ;; 1 GiB, not 8: MemAvailable already reflects what they hold.
               :processes [{:pid 4242 :ppid 1 :rss-bytes (* 6 GiB)}
                           {:pid 4243 :ppid 4242 :rss-bytes (* 1 GiB)}])
        (let [second (admit-async :heavy)]
          (is (settles? second 2000) "admitted: 10 GiB + headroom available, 1 GiB owed")
          (admission/release! @second))
        (admission/release! l)))))

(deftest a-cgroup-or-enclosure-lease-owes-its-request-less-its-memory-current
  (with-redefs-fn {#'admission/*read-container* (constantly {:live? true :used-bytes (* 7 GiB)})}
    (fn []
      (let [l (admission/contain! (admission/admit! :heavy {}) {:cgroup "/nido-jobs-x.slice"})]
        (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom (* 1 GiB)))
        (let [second (admit-async :heavy)]
          (is (settles? second 2000) "admitted: 9 GiB + headroom available, 1 GiB owed")
          (admission/release! @second))
        (admission/release! l)))))

(deftest the-gate-lists-the-processes-once-however-many-starts-hold
  ;; Each ask reads every start's container; one listing per container would make a pass over the
  ;; gate's waiters slower with every start that holds.
  (let [ids   (mapv #(str "nido-enc-job-000000000000000" %) (range 5))
        calls (atom 0)
        call  (fn [_ _]
                (swap! calls inc)
                {:exit 0 :err ""
                 :out (apply str (map-indexed (fn [i id] (str " " (+ 100 i) " 1 " (+ 100 i) " 1024 0.0 /bin/x NIDO_ENCLOSURE=" id "\n"))
                                              ids))})]
    (with-redefs [nido.platform.launch/call! call]
      (let [leases  (mapv #(admission/contain! (admission/admit! :light {}) {:enclosure %}) ids)
            _       (reset! calls 0)
            records (#'admission/read-records)]
        (is (= (set (map :id leases)) (set (map :id records))) "every one of them holds")
        (is (= #{1048576} (set (map #(get-in % [:nido.platform.admission/reading :used-bytes]) records)))
            "each read by what its own member uses")
        (is (= 1 @calls)))
      (#'admission/read-records)
      (is (= 2 @calls) "the next read lists them again: a listing is never kept past the read it was made for"))))

(deftest a-description-is-read-before-the-listing-it-is-judged-by
  ;; A read without the gate's lock, under way while Enclosures start and are named on their leases:
  ;; as soon as it has listed the processes, the rest start. A description read after that listing
  ;; names an Enclosure the listing does not hold, and would be deleted though its work runs.
  (let [ls    (into {} (map (fn [_] (let [l (admission/admit! :light {})] [(:id l) l]))) (range 4))
        ;; in the order the directory lists them, so the one read first is the one that lists
        order (keep #(second (re-matches #"(.+)\.edn" (.getName ^java.io.File %))) (.listFiles (fs/file @root)))
        enc   (zipmap order (map #(str "nido-enc-job-000000000000000" %) (range)))
        live  (atom #{}), rest-started? (atom true)
        name! (fn [id] (swap! live conj (enc id)) (admission/contain! (ls id) {:enclosure (enc id)}))
        call  (fn [_ _]
                (let [out (apply str (map-indexed (fn [i e] (str " " (+ 100 i) " 1 " (+ 100 i) " 1 0.0 /bin/x NIDO_ENCLOSURE=" e "\n"))
                                                  (sort @live)))]
                  (when (compare-and-set! rest-started? false true)
                    (run! name! (rest order)))
                  {:exit 0 :err "" :out out}))]
    (with-redefs [nido.platform.launch/call! call]
      (name! (first order))
      (reset! rest-started? false)
      (#'admission/read-records)
      (is @rest-started? "the rest started while it read")
      (is (= (set (keys ls)) (set (map :id (#'admission/read-records)))) "no live lease was deleted"))))

(deftest a-start-whose-top-process-is-killed-holds-while-its-cgroup-has-a-process
  ;; The surviving child: the process that took the lease is gone, a child lives on in its cgroup.
  (let [kernel (atom {:live? true :used-bytes 0})
        l      (admission/admit! :heavy {})]
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (admission/contain! l {:cgroup "/nido-jobs-x.slice"})
        (with-redefs-fn {#'admission/process-alive? (constantly false)}
          (fn []
            (is (= [(:id l)] (mapv :id (:leases (admission/status))))
                "held: its top process is gone, its cgroup still has a process")
            (reset! kernel {:live? false})
            (is (empty? (:leases (admission/status))) "stale once the cgroup is empty")
            (is (not (fs/exists? (fs/file @root (str (:id l) ".edn")))) "and its description deleted")))))))

(deftest an-unreadable-cgroup-population-counts-as-held
  (let [d (fs/create-temp-dir)]
    (try
      ;; A cgroup directory whose cgroup.procs cannot be read.
      (fs/create-dirs (fs/path d "x"))
      (spit (fs/file d "x" "cgroup.procs") "")
      (fs/set-posix-file-permissions (fs/path d "x" "cgroup.procs") "---------")
      (with-redefs [clojure.java.io/file (let [real io/file]
                                           (fn [& xs] (if (= "/sys/fs/cgroup/x" (str (first xs)))
                                                        (apply real (str d "/x") (rest xs))
                                                        (apply real xs))))]
        (is (:live? (@#'admission/*read-container* {:cgroup "/x"}))))
      (finally (fs/set-posix-file-permissions (fs/path d "x" "cgroup.procs") "rw-------")
               (fs/delete-tree d)))))

(deftest a-dispatcher-s-lease-outlives-the-dispatcher-and-ends-with-its-enclosure
  ;; The stopped core: the process that took it is gone, its Job's Enclosure still has a process.
  (let [kernel (atom {:live? true :used-bytes 0 :members [5150]})
        l      (admission/try-admit! :heavy {:nest? false :key "home#ws/j1/0"})]
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j1_0123.slice"})
        (with-redefs-fn {#'admission/process-alive? (constantly false)}
          (fn []
            (is (= (:id l) (:id (admission/keyed "home#ws/j1/0")))
                "a core that starts again finds it under its key")
            (admission/release! l)
            (is (= (:id l) (:id (admission/keyed "home#ws/j1/0")))
                "a lease naming an Enclosure is not withdrawn: it ends with its work")
            (reset! kernel {:live? false})
            (is (nil? (admission/keyed "home#ws/j1/0")) "gone once its Enclosure is empty")))))))

(deftest a-lease-awaiting-its-enclosure-holds-through-a-dispatcher-that-stops
  ;; The core recorded the Attempt's Enclosure as awaited, its process started there, and the core
  ;; stopped before it named the Enclosure as the lease's container.
  (let [kernel (atom {:live? false})
        l      (admission/try-admit! :heavy {:nest? false :key "home#ws/j3/0"})
        enc    "nido-jobs-job:ws/j3_0123.slice"]
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (is (= l (admission/contain! l {:enclosure enc :awaiting? true}))
            "awaiting names no container: an empty Enclosure is yet to start")
        (is (= (:id l) (:id (admission/keyed "home#ws/j3/0"))) "held by its holder while it lives")
        (with-redefs-fn {#'admission/process-alive? (constantly false)}
          (fn []
            (reset! kernel {:live? true :used-bytes 0 :members [5150]})
            (is (= (:id l) (:id (admission/keyed "home#ws/j3/0")))
                "the core that starts again finds it under its key while its Enclosure has a process")
            (is (nil? (:container (admission/keyed "home#ws/j3/0"))) "still awaiting: not yet named")
            (admission/release! l)
            (is (= {:enclosure enc} (:container (admission/keyed "home#ws/j3/0")))
                "a release once a process runs there names it, and leaves it to the kernel")
            (reset! kernel {:live? false})
            (is (nil? (admission/keyed "home#ws/j3/0")) "gone once its Enclosure is empty")))))))

(deftest a-lease-awaiting-an-enclosure-holds-through-its-holder-s-death-until-its-start-grace-ends
  ;; The Attempt's record was answered committed, so its launcher may still be about to start the
  ;; process; the core that took the lease stopped first.
  (let [l    (admission/try-admit! :heavy {:nest? false :key "home#ws/j4/0"})
        file (fs/file @root (str (:id l) ".edn"))]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j4_0123.slice" :awaiting? true})
        (with-redefs-fn {#'admission/process-alive? (constantly false)}
          (fn []
            (is (= (:id l) (:id (admission/keyed "home#ws/j4/0")))
                "its holder is gone, no process runs there yet: held while its start may still come")
            (spit file (pr-str (update (edn/read-string (slurp file)) :awaited-at
                                       - (inc admission/await-start-grace-ms))))
            (is (nil? (admission/keyed "home#ws/j4/0"))
                "past its start grace with no process run there: the Job is admitted again")))))))

(deftest a-lease-awaiting-an-enclosure-holds-past-its-start-grace-while-its-starter-lives
  ;; The Attempt's record was answered committed and its launcher paused before starting the
  ;; process, past the start grace, while the core that took the lease stopped.
  (let [l       (admission/try-admit! :heavy {:nest? false :key "home#ws/j7/0"})
        file    (fs/file @root (str (:id l) ".edn"))
        starter (atom true)]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j7_0123.slice" :awaiting? true
                               :starter {:pid 4321 :start 99}})
        (with-redefs-fn {#'admission/process-alive? (fn [pid _] (and (= 4321 pid) @starter))}
          (fn []
            (spit file (pr-str (update (edn/read-string (slurp file)) :awaited-at
                                       - (inc admission/await-start-grace-ms))))
            (is (= (:id l) (:id (admission/keyed "home#ws/j7/0")))
                "past its start grace, held while the process that will start it lives")
            (reset! starter false)
            (is (nil? (admission/keyed "home#ws/j7/0"))
                "its starter gone with nothing run there: nothing is coming")))))))

(deftest a-lease-whose-work-ran-and-ended-before-its-enclosure-was-named-holds-nothing
  ;; [held-is-read-off-the-kernel]: the Attempt's process started and exited between the
  ;; dispatcher's probes, its Enclosure never seen with a process; its holder (the core) and its
  ;; launcher still live.
  (let [l    (admission/try-admit! :heavy {:nest? false :key "home#ws/j8/0"})
        enc  "nido-jobs-job:ws/j8_0123.slice"
        work (atom true)]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure enc :awaiting? true :starter {:pid 4321 :start 99}})
        (with-redefs-fn {#'admission/process-alive? (fn [pid _] (case (long pid) 4321 true 777 @work true))}
          (fn []
            (is (= (:id l) (:id (admission/keyed "home#ws/j8/0"))) "held while its process is yet to start")
            (is (nil? (admission/began! enc {:pid 777 :start 5})))
            (is (= (:id l) (:id (admission/keyed "home#ws/j8/0")))
                "held while the process started there lives, its Enclosure not yet seen populated")
            (reset! work false)
            (is (nil? (admission/keyed "home#ws/j8/0"))
                "its process gone and its Enclosure empty: held no longer, though the core that took
                 it and the launcher that started it both live")))))))

(deftest a-start-said-begun-in-another-enclosure-leaves-a-lease-as-it-is
  (let [l (admission/try-admit! :heavy {:nest? false :key "home#ws/j9/0"})]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j9_0123.slice" :awaiting? true
                               :starter {:pid 4321 :start 99}})
        (with-redefs-fn {#'admission/process-alive? (fn [pid _] (= 4321 pid))}
          (fn []
            (admission/began! "nido-jobs-job:ws/other_0123.slice" {:pid 777})
            (is (= (:id l) (:id (admission/keyed "home#ws/j9/0")))
                "still held for the launcher that will start its process")))))))

(deftest a-process-allocation-s-memory-stops-at-another-enclosure
  ;; [admit-on-observed-headroom]: a session service a verb started in an Enclosure of its own
  ;; uses memory that is that Enclosure's, never netted off the verb's request.
  (let [procs [{:pid 100 :ppid 1 :rss-bytes (* 1 GiB)}
               {:pid 101 :ppid 100 :rss-bytes (* 1 GiB)}
               {:pid 102 :ppid 100 :rss-bytes (* 4 GiB) :tag "nido-enc-session-0123456789abcdef"}
               {:pid 103 :ppid 102 :rss-bytes (* 2 GiB)}]
        leases [{:id "v" :state :admitted :request-bytes (* 8 GiB) :container {:pid 100}}]]
    (is (= {"v" (* 2 GiB)} (#'admission/used-bytes leases procs))
        "the verb and its own helper; not the service placed elsewhere, nor what that one started")
    (is (= {"v" (* 6 GiB)} (#'admission/outstanding leases procs)))))

(deftest a-lease-awaiting-an-enclosure-that-never-started-is-withdrawn-by-its-holder
  (let [l (admission/try-admit! :heavy {:nest? false :key "home#ws/j5/0"})]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j5_0123.slice" :awaiting? true})
        (admission/release! l)
        (is (nil? (admission/keyed "home#ws/j5/0")) "withdrawn: its awaited Enclosure has no process")))))

(deftest a-lease-that-holds-no-longer-refuses-to-await-an-enclosure
  (let [l (admission/try-admit! :heavy {:nest? false :key "home#ws/j6/0"})]
    (admission/release! l)
    (is (thrown? clojure.lang.ExceptionInfo
                 (admission/contain! l {:enclosure "nido-jobs-job:ws/j6_0123.slice" :awaiting? true}))
        "said, never passed over: the work it was to cover must not start unleased")))

(deftest a-lease-adopted-from-a-stopped-dispatcher-holds-the-starts-nested-in-it
  ;; The parent's lease was taken by a core that stopped (pid 777): this process is neither
  ;; descended from it nor a member of the parent's Enclosure, yet it adopted the lease by its key.
  (let [kernel (atom {:live? true :used-bytes 0 :members [5150]})
        l      (admission/try-admit! :light {:nest? false :key "home#ws/p/0"})
        id     (:id l)
        file   (fs/file @root (str id ".edn"))]
    (reset! reading (assoc @reading :processes [{:pid (#'admission/self-pid) :ppid 1 :rss-bytes 0}
                                                {:pid 777 :ppid 1 :rss-bytes 0}]))
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/p_0123.slice"})
        (spit file (pr-str (assoc (edn/read-string (slurp file)) :holder 777)))
        (swap! @#'admission/held dissoc id)
        (is (nil? (#'admission/nested-claim id)) "not held here: a claimed nesting is not taken at its word")
        (is (= id (:id (admission/keyed "home#ws/p/0"))) "the core that started again adopts it")
        (let [child (admission/try-admit! :light {:nest? false :nested-in id :cpu 100})]
          (is (:id child))
          (is (= id (:nested-in (some #(when (= (:id child) (:id %)) %) (#'admission/read-records))))
              "the child is nested in its adopted parent, drawing on its unspent CPU"))))))

(deftest an-emptied-container-has-ended-at-once
  ;; A container is named only once a process runs in it: an empty one has ended, never yet to
  ;; start, so a Job that ran and exited holds nothing past its last process.
  (let [l (admission/try-admit! :heavy {:nest? false})]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j2_0123.slice"})
        (with-redefs-fn {#'admission/process-alive? (constantly false)}
          #(is (empty? (:leases (admission/status))) "stale as soon as its Enclosure is empty"))))))

(deftest a-description-with-a-mistyped-field-is-unparsed
  (fs/create-dirs @root)
  (spit (fs/file @root "bad-class.edn")
        (pr-str {:id "bad-class" :state :waiting :kind :light :request-bytes GiB
                 :holder (#'admission/self-pid) :arrival 1 :class :urgent}))
  (is (= ["bad-class.edn"] (:unparsed (admission/status))))
  (is (empty? (:waiters (admission/status))) "it orders no waiter"))

(deftest a-description-whose-container-is-mistyped-is-unparsed
  ;; A container's every field is read: a wrapper's start that is no number would break whatever
  ;; reads the gate after it.
  (fs/create-dirs @root)
  (spit (fs/file @root "bad-start.edn")
        (pr-str {:id "bad-start" :state :admitted :kind :light :request-bytes GiB
                 :holder (#'admission/self-pid) :arrival 1
                 :container {:pid (#'admission/self-pid) :start "bad"}}))
  (let [st (admission/status)]
    (is (= ["bad-start.edn"] (:unparsed st)))
    (is (empty? (:leases st)))))

(deftest a-description-that-states-no-class-is-background
  ;; An older release's description carries a numeric :priority and no class: it waits last.
  (fs/create-dirs @root)
  (spit (fs/file @root "older.edn")
        (pr-str {:id "older" :state :waiting :kind :light :request-bytes GiB
                 :holder (#'admission/self-pid) :arrival 1 :priority 5}))
  (is (= [:background] (mapv :class (:waiters (admission/status)))))
  (is (empty? (:unparsed (admission/status)))))

(deftest a-lease-whose-wrapper-is-killed-ends-with-it
  ;; A real process as the container, as on macOS: its wrapper.
  (let [p (babashka.process/process ["sleep" "60"])
        pid (.pid ^Process (:proc p))
        l (admission/contain! (admission/admit! :light {}) {:pid pid :start (#'admission/process-start pid)})]
    (with-redefs-fn {#'admission/process-alive? (let [real @#'admission/process-alive?]
                                                  (fn [q start] (if (= q (#'admission/self-pid)) false (real q start))))}
      (fn []
        (is (= [(:id l)] (mapv :id (:leases (admission/status)))) "held while its wrapper lives")
        (babashka.process/destroy-tree p)
        @p
        (is (wait-until #(empty? (:leases (admission/status)))) "ended with it")))))

(deftest a-description-that-does-not-parse-is-no-start-and-is-named
  (fs/create-dirs @root)
  (spit (fs/file @root "garbage.edn") "{:id 1 :not")
  (spit (fs/file @root "half.edn") (pr-str {:id "half" :kind :light}))
  (let [st (admission/status)]
    (is (= ["garbage.edn" "half.edn"] (:unparsed st)))
    (is (empty? (:leases st)))
    (is (empty? (:waiters st))))
  (testing "it orders no waiter and is owed nothing"
    (swap! reading assoc :available-bytes (+ (* 1 GiB) headroom))
    (let [l (admission/admit! :light {})] (is (:id l)) (admission/release! l)))
  (is (fs/exists? (fs/file @root "garbage.edn")) "kept, for a person to see"))

(deftest a-held-start-is-admitted-only-when-its-turn-comes
  (swap! reading assoc :available-bytes 0)
  (let [big   (admit-async :heavy {:class :unit})
        _     (wait-until #(= 1 (count (:waiters (admission/status)))))
        small (admit-async :light {:class :unit})]
    (wait-until #(= 2 (count (:waiters (admission/status)))))
    ;; Enough for the light start, not the heavy one: the earlier heavy start holds its place.
    (swap! reading assoc :available-bytes (+ (* 2 GiB) headroom))
    (is (not (settles? small 300)) "a later start of the same class never jumps an earlier one")
    (swap! reading assoc :available-bytes (* 64 GiB))
    (is (settles? big 2000))
    (is (settles? small 2000))
    (admission/release! @big)
    (admission/release! @small)))

(deftest nested-starts-wait-above-every-start-not-nested-whatever-its-class
  (let [outer (admission/admit! :light {})]
    (swap! reading assoc :available-bytes 0)
    (let [plain  (admit-async :light {:class :person})
          _      (wait-until #(= 1 (count (:waiters (admission/status)))))
          nested (admit-async :light {:class :background :nested-in (:id outer)})]
      (wait-until #(= 2 (count (:waiters (admission/status)))))
      (testing "the status lists the nested start first"
        (is (= [(:id outer) nil] (mapv :nested-in (:waiters (admission/status))))))
      ;; Room for exactly one beside the outer start's 1 GiB: the nested start is admitted first,
      ;; though the start that is not nested is a person's and the nested one background.
      (swap! reading assoc :available-bytes (+ (* 2 GiB) headroom))
      (is (settles? nested 2000))
      (is (not (realized? plain)))
      (admission/release! @nested)
      (swap! reading assoc :available-bytes (* 64 GiB))
      (is (settles? plain 2000))
      (admission/release! @plain))
    (admission/release! outer)))

(deftest waiters-go-by-class-then-arrival
  (swap! reading assoc :available-bytes 0)
  (let [low  (admit-async :light {:class :background})
        _    (wait-until #(= 1 (count (:waiters (admission/status)))))
        high (admit-async :light {:class :unit})]
    (wait-until #(= 2 (count (:waiters (admission/status)))))
    (is (= [:unit :background] (mapv :class (:waiters (admission/status)))))
    (swap! reading assoc :available-bytes (+ (* 1 GiB) headroom))
    (is (settles? high 2000))
    (is (not (realized? low)))
    (admission/release! @high)
    (swap! reading assoc :available-bytes (* 64 GiB))
    (is (settles? low 2000))
    (admission/release! @low)))

(deftest a-person-s-start-goes-ahead-of-a-unit-s-and-a-unit-s-ahead-of-background
  (swap! reading assoc :available-bytes 0)
  (let [bg     (admit-async :light {:class :background})
        _      (wait-until #(= 1 (count (:waiters (admission/status)))))
        unit   (admit-async :light {:class :unit})
        _      (wait-until #(= 2 (count (:waiters (admission/status)))))]
    ;; States no class of its own: it takes the one its caller binds.
    (let [person (binding [admission/*stated-class* :person] (admit-async :light))]
      (wait-until #(= 3 (count (:waiters (admission/status)))))
      (is (= [:person :unit :background] (mapv :class (:waiters (admission/status))))
          "class first, whatever the arrival")
      ;; Room for one: the person's, though it arrived last.
      (swap! reading assoc :available-bytes (+ (* 1 GiB) headroom))
      (is (settles? person 2000))
      (is (not (realized? unit)))
      (is (not (realized? bg)))
      (admission/release! @person)
      (is (settles? unit 2000) "then the unit's")
      (is (not (realized? bg)) "and none behind it while one ahead waits")
      (admission/release! @unit)
      (is (settles? bg 2000))
      (admission/release! @bg))))

(deftest a-refused-try-keeps-its-place-in-line-while-its-dispatcher-asks
  ;; A dispatcher's :person Job is refused for memory; a smaller :background start of another
  ;; caller must not pass it between the dispatcher's asks.
  (swap! reading assoc :available-bytes (+ (* 1 GiB) headroom))
  (let [r (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"})]
    (is (contains? r :starved))
    (is (= [:person] (mapv :class (:waiters (admission/status)))) "it keeps its place, refused")
    (is (contains? (admission/try-admit! :light {:nest? false :class :background}) :starved)
        "a smaller, lower-class try is behind it")
    (let [bg (admit-async :light {:class :background})]
      (is (not (settles? bg 300)) "and so is a smaller, lower-class wait")
      (let [arrival (:arrival (first (:waiters (admission/status))))]
        (is (contains? (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"}) :starved))
        (is (= 2 (count (:waiters (admission/status)))) "the next ask takes its place up again")
        (is (= arrival (:arrival (first (:waiters (admission/status))))) "at its first arrival"))
      (swap! reading assoc :available-bytes (* 64 GiB))
      (let [l (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"})]
        (is (:id l) "admitted at its next ask")
        (is (settles? bg 2000) "then the one behind it")
        (admission/release! l)
        (admission/release! @bg)))))

(deftest a-dispatcher-s-own-kept-place-never-refuses-another-it-asks-for
  ;; A dispatcher asks for its own Jobs in the gate's order, one at a time, stating each Job's
  ;; opening as its arrival: a place it keeps for a younger Job it holds Starved is behind an older
  ;; one it asks for, which is admitted once it fits — by the order, not past it.
  (let [now (System/currentTimeMillis)]
    (swap! reading assoc :available-bytes 0)
    (is (contains? (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jb/0" :arrival (- now 1000)}) :starved))
    (swap! reading assoc :available-bytes (* 64 GiB))
    (let [a (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/ja/0" :arrival (- now 5000)})]
      (is (:id a) "the older Job, asked after its younger one's kept place, is ahead of it")
      (let [b (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jb/0" :arrival (- now 1000)})]
        (is (:id b) "and the kept one at its next ask")
        (admission/release! b))
      (admission/release! a)))
  (testing "a younger Job of the same dispatcher waits behind its kept place: no exception to the order"
    (swap! reading assoc :available-bytes 0)
    (let [now (System/currentTimeMillis)]
      (is (contains? (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jd/0" :arrival (- now 5000)}) :starved))
      (swap! reading assoc :available-bytes (* 64 GiB))
      (is (contains? (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/je/0" :arrival (- now 1000)}) :starved))
      (is (:id (doto (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jd/0"}) admission/release!)))
      (is (:id (doto (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/je/0"}) admission/release!)))))
  (testing "between Jobs opened together, the key it asks under: the order it asks for them in"
    (swap! reading assoc :available-bytes 0)
    (let [at (- (System/currentTimeMillis) 3000)]
      (is (contains? (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jh/0" :arrival at}) :starved))
      (swap! reading assoc :available-bytes (* 64 GiB))
      (is (:id (doto (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jg/0" :arrival at}) admission/release!))
          "ahead of the kept place of a Job opened with it, keyed after it")
      (is (:id (doto (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jh/0" :arrival at}) admission/release!)))))
  (testing "an arrival stated later than now is taken as now"
    (swap! reading assoc :available-bytes 0)
    (let [now (System/currentTimeMillis)]
      (is (contains? (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jf/0" :arrival (+ now 60000)}) :starved))
      (is (<= (:arrival (first (filter #(= "home#ws/jf/0" (:key %)) (#'admission/read-records))))
              (System/currentTimeMillis)))
      (swap! reading assoc :available-bytes (* 64 GiB))
      (is (:id (doto (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jf/0"}) admission/release!)))))
  (testing "another caller's start is still behind it"
    (swap! reading assoc :available-bytes 0)
    (is (contains? (admission/try-admit! :light {:nest? false :class :unit :key "home#ws/jc/0"
                                                 :arrival (- (System/currentTimeMillis) 1000)}) :starved))
    (swap! reading assoc :available-bytes (* 64 GiB))
    (is (contains? (admission/try-admit! :light {:nest? false :class :unit}) :starved)
        "a try naming no key is no dispatcher's ask: it waits behind the kept place")))

(deftest a-refused-try-its-dispatcher-stopped-asking-for-holds-its-place-no-longer
  (swap! reading assoc :available-bytes 0)
  (is (contains? (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jq/0"}) :starved))
  (let [id   (:id (first (filter #(= "home#ws/jq/0" (:key %)) (#'admission/read-records))))
        file (fs/file @root (str id ".edn"))]
    (spit file (pr-str (update (edn/read-string (slurp file)) :asked-at - (inc admission/starved-hold-ms))))
    (is (empty? (:waiters (admission/status))) "past its hold, stale"))
  (testing "a refused try naming no key leaves nothing behind"
    (is (contains? (admission/try-admit! :heavy {:nest? false :class :person}) :starved))
    (is (empty? (:waiters (admission/status))))))

(deftest a-start-states-its-class-or-takes-its-process-s
  (is (= :background (admission/own-class)) "no terminal, nothing stated")
  (binding [admission/*stated-class* :unit]
    (is (= :unit (admission/own-class)) "the class its caller binds"))
  (with-redefs-fn {#'admission/*terminal?* (constantly true)}
    #(is (= :person (admission/own-class)) "a verb a person runs in a terminal"))
  (testing "a wrapped command waits in the class its launcher states, else the launcher's own"
    (is (= ":person" (second (drop-while #(not= ":class" %) (admission/wrap-command :agent-run ["claude"] {:class :person})))))
    (is (= ":background" (second (drop-while #(not= ":class" %) (admission/wrap-command :agent-run ["claude"])))))))

(deftest a-nested-start-owes-its-own-request-never-its-parent-s
  (let [outer (admission/admit! :heavy {})]
    ;; The outer start uses nothing, so it owes its whole 8 GiB. One byte short of 8 + 1 GiB plus
    ;; headroom: a light start fits on top of that neither nested nor not — a nested start is an
    ;; allocation of its own, never drawn from its parent's request.
    (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom (* 1 GiB) -1))
    (let [nested (admit-async :light {:nested-in (:id outer)})]
      (is (not (settles? nested 300)) "nested: still counted on top of the outer start")
      (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom (* 1 GiB)))
      (is (settles? nested 2000) "admitted once its own request fits")
      (admission/release! @nested))
    (admission/release! outer)))

(deftest pressure-above-the-threshold-pauses-admission-and-signals-nothing
  (let [threshold @#'admission/pressure-threshold
        running   (babashka.process/process ["sleep" "30"])]
    (try
      (swap! reading assoc :pressure (+ threshold 5.0))
      (let [held (admit-async :light)]
        (is (not (settles? held 300)) "held while pressure is above the threshold")
        (is (.isAlive ^java.lang.Process (:proc running)) "a running process is left alone")
        (swap! reading assoc :pressure (- threshold 1.0))
        (is (settles? held 2000) "admitted once it falls back")
        (admission/release! @held))
      (finally (babashka.process/destroy running)))))

(deftest an-unreadable-reading-waives-only-its-own-condition
  (testing "no MemAvailable: memory does not hold the start, and it is told"
    (swap! reading assoc :available-bytes nil :pressure 0.0)
    (let [err (java.io.StringWriter.)
          l   (binding [*err* err] (admission/admit! :heavy {}))]
      (is (= :heavy (:kind l)))
      (is (str/includes? (str err) "could not read memory"))
      (is (= {:measured? false :unmeasured #{:memory} :available-bytes nil}
             (select-keys (admission/status) [:measured? :unmeasured :available-bytes])))
      (admission/release! l)))
  (testing "no MemAvailable, pressure read and high: still held"
    (swap! reading assoc :available-bytes nil :pressure 99.0)
    (let [held (admit-async :light)]
      (is (not (settles? held 300)))
      (swap! reading assoc :pressure 0.0)
      (is (settles? held 2000))
      (admission/release! @held)))
  (testing "no pressure, MemAvailable read and short: still held"
    (swap! reading assoc :available-bytes 0 :pressure nil)
    (let [held (admit-async :light)]
      (is (not (settles? held 300)))
      (is (= #{:pressure} (:unmeasured (admission/status))))
      (swap! reading assoc :available-bytes (* 64 GiB))
      (is (settles? held 2000))
      (admission/release! @held)))
  (testing "neither: admitted with a warning naming both"
    (swap! reading assoc :available-bytes nil :pressure nil)
    (let [err (java.io.StringWriter.)
          l   (binding [*err* err] (admission/admit! :light {}))]
      (is (str/includes? (str err) "memory or pressure"))
      (is (= #{:memory :pressure} (:unmeasured (admission/status))))
      (admission/release! l))))

(deftest a-lease-ends-with-its-holder
  (testing "a start naming no container, whose process has gone, is stale and deleted"
    (let [root @root
          id   "999999-1-1"]
      (fs/create-dirs root)
      (spit (fs/file root (str id ".edn"))
            (pr-str {:id id :state :admitted :kind :heavy :request-bytes (* 8 GiB) :holder 999999
                     :priority 0 :arrival 1 :nested-in nil}))
      (is (empty? (:leases (admission/status))))
      (is (not (fs/exists? (fs/file root (str id ".edn")))))))
  (testing "an older release's record and its lock file go the same way"
    (let [root @root
          id   "999999-1-2"]
      (spit (fs/file root (str id ".edn"))
            (pr-str {:id id :state :leased :kind :heavy :cost-bytes (* 8 GiB) :holder 999999
                     :covers #{} :priority 0 :arrival 1 :nested-in nil}))
      (spit (fs/file root (str id ".lock")) "")
      (is (empty? (:leases (admission/status))))
      (is (not (fs/exists? (fs/file root (str id ".lock"))))))))

(deftest wrap-command-prefixes-the-wait
  (let [argv (admission/wrap-command :fukan ["fukan" "check"])]
    (is (= ["fukan" "check"] (take-last 2 argv)))
    (is (= ["-m" "tasks.nido-admission" "run"] (take 3 (drop-while #(not= "-m" %) argv))))
    (is (= ":fukan" (second (drop-while #(not= ":kind" %) argv))))
    (testing "inside a lease this process holds, the wrapped start is nested in it"
      (let [l (admission/admit! :light {})]
        (is (= (pr-str (:id l)) (second (drop-while #(not= ":nested-in" %) (admission/wrap-command :fukan ["x"])))))
        (admission/release! l)))))

(deftest a-claimed-nesting-is-checked-not-taken-at-its-word
  (testing "a lease that has ended nests nothing"
    (let [gone (admission/admit! :light {})]
      (admission/release! gone)
      (swap! reading assoc :available-bytes 0)
      (let [w (admit-async :light {:nested-in (:id gone)})]
        (is (wait-until #(= 1 (count (:waiters (admission/status))))))
        (is (= [nil] (mapv :nested-in (:waiters (admission/status)))) "it waits as a start not nested")
        (future-cancel w)
        (is (wait-until #(empty? (:waiters (admission/status))))))))
  (testing "a live lease that neither holds nor covers this process nests nothing"
    (swap! reading assoc :available-bytes (* 64 GiB))
    (let [other   (admission/admit! :light {})
          sibling (babashka.process/process ["sleep" "60"])
          spid    (.pid ^Process (:proc sibling))]
      ;; The same lease, as another live process holds it: not this one, nor an ancestor of it.
      (#'admission/write-record! {:id (:id other) :state :admitted :kind :light :request-bytes GiB
                                  :holder spid :priority 0 :arrival 1 :nested-in nil})
      (swap! reading assoc :available-bytes 0)
      (let [w (admit-async :light {:nested-in (:id other)})]
        (is (wait-until #(= 1 (count (:waiters (admission/status))))))
        (is (= [nil] (mapv :nested-in (:waiters (admission/status)))))
        (future-cancel w))
      (babashka.process/destroy-tree sibling)
      (admission/release! other))))

(deftest a-start-made-inside-an-allocation-is-nested-in-it-unasked
  ;; Nothing names the lease — no environment, no lease this process holds — yet the start runs
  ;; inside the allocation's container: it is nested in it, and waits ahead of every start that is not.
  (with-redefs-fn {#'admission/*read-container* (fn [c] (cond-> {:live? true}
                                                          (:enclosure c) (assoc :members [999999])))}
    #(let [self (.pid (java.lang.ProcessHandle/current))
           lease (fn [id container]
                   (fs/create-dirs @root)
                   (#'admission/write-record! {:id id :state :admitted :kind :light :request-bytes GiB
                                               :holder 999998 :class :background :arrival 1
                                               :nested-in nil :container container}))]
       (testing "running in the lease's cgroup, or one beneath it"
         (lease "cg" {:cgroup "/nido.slice/nido-jobs.slice/nido-jobs-x.slice"})
         (with-redefs-fn {#'admission/*own-cgroup* (constantly "/nido.slice/nido-jobs.slice/nido-jobs-x.slice/nido-in-y.scope")}
           (fn [] (is (= "cg" (@#'admission/enclosing)))))
         (with-redefs-fn {#'admission/*own-cgroup* (constantly "/nido.slice/nido-jobs.slice/nido-jobs-z.slice")}
           (fn [] (is (nil? (@#'admission/enclosing)) "a sibling allocation contains nothing of it"))))
       (testing "running in the cgroup the lease's Enclosure names"
         (lease "en" {:enclosure "nido-jobs-agent-run:w_1.slice"})
         (with-redefs-fn {#'admission/*own-cgroup* (constantly "/nido.slice/nido-jobs.slice/nido-jobs-agent-run:w_1.slice/x.scope")}
           (fn [] (is (= "en" (@#'admission/enclosing))))))
       (testing "descended from the lease's container process, in its cgroup"
         (#'admission/forget! "cg") (#'admission/forget! "en")
         (lease "pid" {:pid 4242 :start nil})
         (with-redefs-fn {#'admission/process-alive? (constantly true)
                          #'admission/*cgroup-of*    (fn [pid] (when (= 4242 pid) "/user.slice/term.scope"))
                          #'admission/*own-cgroup*   (constantly "/user.slice/term.scope")}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (= "pid" (@#'admission/enclosing)))
             (is (= "pid" (@#'admission/nested-claim "pid")) "and the nesting it finds stands its check")
             (swap! reading assoc :processes [{:pid self :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/enclosing)) "outside it, it is nested in nothing"))))
       (testing "descended from it, but placed in an Enclosure of its own: outside it"
         (with-redefs-fn {#'admission/process-alive? (constantly true)
                          #'admission/*cgroup-of*    (fn [pid] (when (= 4242 pid) "/user.slice/term.scope"))
                          #'admission/*own-cgroup*   (constantly "/nido.slice/nido-operator-x.slice/boot.scope")}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/containing (#'admission/read-records))))
             (with-redefs-fn {#'admission/*inherited-lease* (constantly "pid")}
               (fn [] (is (nil? (@#'admission/containing (#'admission/read-records)))
                          "whatever its environment names"))))))
       (testing "on a host with no cgroups, ancestry alone places nothing inside it"
         (with-redefs-fn {#'admission/process-alive? (constantly true)}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/containing (#'admission/read-records)))))))
       (#'admission/forget! "pid"))))

(deftest a-helper-carrying-an-allocation-s-marker-is-inside-it-elsewhere
  ;; [nested-work-runs-on-its-allocation]: on a host with no cgroups a helper is inside the
  ;; allocation whose marker it inherits, and a process carrying another Enclosure's is not.
  (with-redefs-fn {#'admission/process-alive? (constantly true)}
    #(let [lease (fn [id container]
                   (fs/create-dirs @root)
                   (#'admission/write-record! {:id id :state :admitted :kind :light :request-bytes GiB
                                               :holder 999998 :class :background :arrival 1
                                               :nested-in nil :container container}))]
       (lease "verb" {:pid 4242 :start nil :marker "nido-enc-job-aaaa"})
       (lease "wrap" {:pid 4343 :start nil :tag "nido-enc-job-bbbb"})
       (testing "the entered verb's helpers carry its marker"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-job-aaaa")}
           (fn [] (is (= "verb" (admission/allocation))))))
       (testing "a process in another Enclosure is in neither"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-operator-cccc")}
           (fn [] (is (nil? (admission/allocation))))))
       (testing "a wrapped command's helpers: named by the environment, in its wrapper's Enclosure"
         (with-redefs-fn {#'admission/*inherited-lease* (constantly "wrap")
                          #'admission/*own-tag*         (constantly "nido-enc-job-bbbb")}
           (fn [] (is (= "wrap" (admission/allocation)))))
         (with-redefs-fn {#'admission/*inherited-lease* (constantly "wrap")
                          #'admission/*own-tag*         (constantly "nido-enc-session-dddd")}
           (fn [] (is (nil? (admission/allocation)) "placed in a Session's Enclosure, it is outside it"))))
       (#'admission/forget! "verb") (#'admission/forget! "wrap"))))

(deftest a-helper-of-an-attempt-whose-enclosure-is-only-awaited-is-inside-it
  ;; [nested-work-runs-on-its-allocation]: a Job's Attempt runs in the Enclosure its lease awaits
  ;; before the core names it the lease's container — what it starts then is inside it all the same.
  (with-redefs-fn {#'admission/*read-container* (fn [c] (cond-> {:live? true}
                                                          (:enclosure c) (assoc :members [999999])))}
    #(do
       (fs/create-dirs @root)
       (#'admission/write-record! {:id "att" :state :admitted :kind :light :request-bytes GiB
                                   :holder 999998 :class :unit :arrival 1 :nested-in nil
                                   :awaits {:enclosure "nido-jobs-agent-run:w_1.slice"}
                                   :awaited-at (System/currentTimeMillis)})
       (testing "placed there by its driver"
         (with-redefs-fn {#'admission/*own-cgroup* (constantly "/nido.slice/nido-jobs.slice/nido-jobs-agent-run:w_1.slice/x.scope")}
           (fn [] (is (= "att" (admission/allocation))))))
       (testing "tagged with it by a driver that places nothing"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-jobs-agent-run:w_1.slice")}
           (fn [] (is (= "att" (admission/allocation))))))
       (testing "and it is never entered again"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-jobs-agent-run:w_1.slice")
                          #'admission/*own-allocation!* (fn [_] (throw (ex-info "entered again" {})))}
           (fn [] (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "t"}}))))))
       (#'admission/forget! "att"))))

(deftest on-linux-without-placement-membership-follows-the-marker-not-the-cgroup
  ;; Where Linux's systemd driver declined, Enclosures tag what they start rather than placing it:
  ;; a helper carrying the allocation's marker is inside it though its cgroup names nothing, and a
  ;; descendant sharing its starter's cgroup but tagged for another Enclosure is not.
  (with-redefs-fn {#'admission/process-alive? (constantly true)
                   #'admission/*read-container* (fn [c] (cond-> {:live? true}
                                                          (:enclosure c) (assoc :members [999999])))
                   #'admission/*own-cgroup* (constantly "/user.slice/term.scope")
                   #'admission/*cgroup-of*  (constantly "/user.slice/term.scope")}
    #(let [self  (.pid (java.lang.ProcessHandle/current))
           lease (fn [id container]
                   (fs/create-dirs @root)
                   (#'admission/write-record! {:id id :state :admitted :kind :light :request-bytes GiB
                                               :holder 999998 :class :background :arrival 1
                                               :nested-in nil :container container}))]
       (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
       (testing "an Enclosure named by its tag"
         (lease "en" {:enclosure "nido-enc-job-aaaa"})
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-job-aaaa")}
           (fn [] (is (= "en" (admission/allocation)))))
         (#'admission/forget! "en"))
       (testing "an entered verb, by its marker"
         (lease "verb" {:pid 4242 :start nil :marker "nido-enc-job-bbbb"})
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-job-bbbb")}
           (fn [] (is (= "verb" (admission/allocation)))))
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-operator-cccc")}
           (fn [] (is (nil? (admission/allocation)) "a background boot it tagged for another Enclosure is outside it")))
         (#'admission/forget! "verb"))
       (testing "a wrapper's descendant tagged for another Enclosure is outside it, cgroup shared or not"
         (lease "wrap" {:pid 4242 :start nil :tag "nido-enc-job-dddd"})
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-job-dddd")}
           (fn [] (is (= "wrap" (admission/allocation)))))
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-operator-eeee")}
           (fn [] (is (nil? (admission/allocation)))))
         (#'admission/forget! "wrap"))
       (testing "a wrapper's descendant carrying no tag is inside it; a background boot is not"
         ;; [the-boot-is-an-ordinary-up]: it shares its spawner's cgroup and descends from it, but
         ;; carries a tag of its own, so nothing it does depends on that process staying alive.
         (lease "wrap" {:pid 4242 :start nil})
         (is (= "wrap" (admission/allocation)))
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-boot-0123456789abcdef")}
           (fn [] (is (nil? (admission/allocation)))))
         (#'admission/forget! "wrap"))
       (testing "a cgroup or Enclosure its cgroup shares, when its tag says it was started in another"
         ;; A readable cgroup is no proof the host places: an allocation another process's driver
         ;; placed holds a boot this process's watchdog driver left in its cgroup only by tag.
         (with-redefs-fn {#'admission/*own-cgroup* (constantly "/nido.slice/nido-jobs.slice/nido-jobs-x.slice/w.scope")}
           (fn []
             (doseq [[id container] [["cg" {:cgroup "/nido.slice/nido-jobs.slice/nido-jobs-x.slice"}]
                                     ["enc" {:enclosure "nido-jobs-x.slice" :tag "nido-enc-operator-ffff"}]]]
               (lease id container)
               (is (= id (admission/allocation)) "untagged, it is inside")
               (with-redefs-fn {#'admission/*own-tag* (constantly "nido-jobs-x.slice")}
                 (fn [] (is (= id (admission/allocation)) "tagged for the Enclosure its cgroup names")))
               (when (:tag container)
                 (with-redefs-fn {#'admission/*own-tag* (constantly (:tag container))}
                   (fn [] (is (= id (admission/allocation)) "tagged as its starter ran"))))
               (with-redefs-fn {#'admission/*own-tag* (constantly "nido-boot-0123456789abcdef")}
                 (fn [] (is (nil? (admission/allocation)) "a background boot is outside it")))
               (#'admission/forget! id))))))))

(deftest a-command-run-elsewhere-is-not-nested-in-this-process
  (let [l (admission/admit! :light {})]
    (is (not-any? #{":nested-in"} (admission/wrap-command :agent-run ["claude"] {:nest? false}))
        "a command typed into another terminal is inside none of this process's leases")
    (is (some #{":nested-in"} (admission/wrap-command :agent-run ["claude"])))
    (admission/release! l)))

;; ---------------------------------------------------------------------------
;; A kind with no measured cost
;; ---------------------------------------------------------------------------

(deftest an-unmeasured-kind-requests-its-allocation-s-cap
  (testing "it is admitted, costed at the cap the Enclosure port places a :job allocation under"
    (let [l (admission/admit! :nope {})]
      (is (= (* 12 GiB) (:cost-bytes l)))
      (is (= (:memory (:caps (nido.platform.enclosure/make {:kind :verb :id "t"} :job {})))
             (:cost-bytes l))
          "the port's figure, never one of the gate's own")
      (admission/release! l)))
  (testing "or at the cap its caller names"
    (let [l (admission/admit! :nope {:cap-bytes (* 2 GiB)})]
      (is (= (* 2 GiB) (:cost-bytes l)))
      (admission/release! l)))
  (testing "a measured kind's own cost wins over a named cap"
    (let [l (admission/admit! :light {:cap-bytes (* 2 GiB)})]
      (is (= GiB (:cost-bytes l)))
      (admission/release! l))))

(deftest an-unmeasured-start-waits-while-its-cap-does-not-fit
  (swap! reading assoc :available-bytes (dec (+ (* 12 GiB) headroom)))
  (let [f (admit-async :nope)]
    (is (not (settles? f 300)) "held: the cap plus the headroom is more than is free")
    (swap! reading assoc :available-bytes (+ (* 12 GiB) headroom))
    (is (settles? f 2000))
    (admission/release! @f))
  (testing "try-admit! answers starved, never refused"
    (swap! reading assoc :available-bytes GiB)
    (is (contains? (admission/try-admit! :nope {}) :starved))))

(deftest the-records-are-one-set-for-the-host-whatever-nido-home-a-process-runs-under
  ;; A root keyed by NIDO_HOME would be a gate of that home's alone, admitting without the leases
  ;; of every process under another. Only NIDO_ADMISSION_ROOT moves it.
  (is (= host-root (#'admission/root-for nil true)))
  (is (= host-root (#'admission/root-for "" true)))
  (is (= "/tmp/gate-of-its-own" (#'admission/root-for "/tmp/gate-of-its-own" true)))
  (is (= host-root (#'admission/root-for "/tmp/gate-of-its-own" false))
      "outside a test run the variable moves nothing: every start decides under the host's lock"))

(deftest each-gate-protocol-has-a-directory-of-its-own-and-none-the-unversioned-one
  (let [dirs (map #'admission/gate-dir (range 1 100))]
    (is (= host-root (#'admission/gate-dir @#'admission/gate-protocol)) "the host's gate is the declared version's")
    (is (apply distinct? dirs))
    (is (not-any? #{unversioned-root} dirs))
    (is (not-any? #(str/starts-with? % (str unversioned-root "/")) dirs) "nor one inside it")))

(deftest every-gate-the-host-has-had-is-read-as-the-host-s
  (is (#'admission/host-gate? host-root))
  (is (#'admission/host-gate? unversioned-root) "code from before versions may still decide there")
  (is (not (#'admission/host-gate? "/tmp/gate-of-its-own"))))

(deftest only-a-running-test-run-may-name-a-gate-of-its-own
  (let [machine (fs/create-temp-dir {:prefix "admission-run-"})
        home    (str (fs/create-dirs (fs/path machine "homes" "t")))
        mark    #(spit (str (fs/path machine "run.edn")) (pr-str %))
        me      (java.lang.ProcessHandle/current)
        started (-> me .info .startInstant (.orElse nil) .toEpochMilli)]
    (try
      (is (not (#'admission/in-test-run? nil)) "no test home, no test run")
      (is (not (#'admission/in-test-run? home)) "a home with no run's mark is no run")
      (mark {:pid (.pid me) :started-ms started})
      (is (#'admission/in-test-run? home) "a home whose run lives is inside it")
      (mark {:pid (.pid me) :started-ms (dec started)})
      (is (not (#'admission/in-test-run? home)) "a pid that started at another time is another process")
      (spit (str (fs/path machine "run.edn")) "not edn {")
      (is (not (#'admission/in-test-run? home)) "a mark that does not parse is none")
      (finally (fs/delete-tree machine)))))

(deftest this-suite-runs-inside-its-test-run
  ;; bb nido:test's child is inside its run, so its gate of its own is the one it reads.
  (is (#'admission/in-test-run? (System/getenv "NIDO_TEST_HOME"))))

(deftest a-test-run-has-a-gate-of-its-own
  ;; bb nido:test names one for the suite, so no test reaches the machine-wide gate.
  ;; Under a raw `bb -e run-tests`, outside bb nido:test, there is none, and this fails.
  (let [r (real-root)]
    (is (not (#'admission/host-gate? r)) "the suite does not use the host's gate")
    (is (= (str (fs/canonicalize (System/getenv "NIDO_ADMISSION_ROOT"))) (str (fs/canonicalize r))))))

(deftest only-a-gate-of-its-own-takes-a-declared-reading
  (let [declared (pr-str {:available-bytes (* 2 GiB) :pressure 0})]
    (is (= {:available-bytes (* 2 GiB) :pressure 0.0 :processes nil :load 0.0
            :cores (.availableProcessors (Runtime/getRuntime))}
           (#'admission/declared-reading "/tmp/gate-of-its-own" declared))
        "no load declared is none, and the cores are this host's")
    (is (= {:load 3.5 :cores 4}
           (select-keys (#'admission/declared-reading "/tmp/gate-of-its-own"
                                                      (pr-str {:available-bytes 1 :pressure 0 :load 3.5 :cores 4}))
                        [:load :cores])))
    (is (nil? (#'admission/declared-reading host-root declared))
        "the machine-wide gate always reads the host: a variable never admits what it would hold")
    (is (nil? (#'admission/declared-reading unversioned-root declared))
        "nor does the one code from before protocol versions uses")
    (is (nil? (#'admission/declared-reading (str/replace host-root #"^/tmp/" "/tmp/../tmp/") declared))
        "by whatever path names it")
    (is (nil? (#'admission/declared-reading (str (str/replace host-root "nido-admission" "NIDO-Admission") "/") declared))
        "in whatever case — macOS's filesystem ignores it, even before the host's directory exists")
    (is (nil? (#'admission/declared-reading "/tmp/gate-of-its-own" nil)))
    (is (nil? (#'admission/declared-reading "/tmp/gate-of-its-own" "{:available-bytes 1}"))
        "a reading missing one is the host's")
    (is (nil? (#'admission/declared-reading "/tmp/gate-of-its-own" "not edn {")))))

(deftest the-reading-the-suite-declares-reaches-only-its-own-gate
  ;; End to end through the reading every decision takes: bb nido:test declares one, and the
  ;; machine-wide gate still reads the host.
  (when-let [declared (System/getenv "NIDO_ADMISSION_READING")]
    (let [taken (:available-bytes (edn/read-string declared))]
      (with-redefs-fn {#'admission/*root* (fn [] @root)}
        #(is (= taken (:available-bytes (real-read-host))) "the suite's gate takes it"))
      (with-redefs-fn {#'admission/*root* (fn [] (io/file host-root))}
        #(is (not= taken (:available-bytes (real-read-host))) "the host's gate never does")))))

(deftest the-declared-headroom-override-only-ever-raises-it
  (with-redefs-fn {#'admission/*headroom-override* (constantly 0)}
    #(is (= headroom (@#'admission/headroom)) "a lower override admits nothing the gate would not"))
  (with-redefs-fn {#'admission/*headroom-override* (constantly (* 44 GiB))}
    #(is (= (* 44 GiB) (@#'admission/headroom)) "a higher one holds starts back longer")))

(deftest a-start-whose-enclosing-lease-ended-waits-as-one-not-nested
  ;; Nested is read from the leases live now: once the outer lease ends, the start made inside it
  ;; no longer jumps the line it was ahead of.
  (let [outer (admission/admit! :light {})]
    (swap! reading assoc :available-bytes 0)
    (let [plain  (admit-async :light {:class :unit})
          _      (wait-until #(= 1 (count (:waiters (admission/status)))))
          nested (admit-async :light {:class :background :nested-in (:id outer)})]
      (wait-until #(= 2 (count (:waiters (admission/status)))))
      (admission/release! outer)
      (testing "the status orders it by class alone"
        (is (= [nil nil] (mapv :nested-in (:waiters (admission/status)))))
        (is (= [:unit :background] (mapv :class (:waiters (admission/status))))))
      (swap! reading assoc :available-bytes (+ (* 1 GiB) headroom))
      (is (settles? plain 2000) "the older start, not nested now, goes first")
      (is (not (realized? nested)))
      ;; Never deref an unsettled start: a failure here must fail, not hang the run.
      (when (realized? plain) (admission/release! @plain))
      (swap! reading assoc :available-bytes (* 64 GiB))
      (is (settles? nested 2000))
      (doseq [f [plain nested]] (if (realized? f) (admission/release! @f) (future-cancel f))))))

(deftest a-start-under-a-lock-is-refused-never-waited-for
  ;; A verb takes its lease before its locks. A start under a lock that nothing covers would wait
  ;; holding it: it is refused at once, naming why, and nothing is admitted.
  (swap! reading assoc :available-bytes 0)
  (let [e (try (admission/under-lock #(admission/with-lease :light {} (constantly :started)))
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :uncovered-under-lock (:reason (ex-data e))))
    (is (re-find #"holding a lock" (ex-message e)))
    (is (empty? (:waiters (admission/status))) "nothing waited")
    (is (empty? (:leases (admission/status))) "nothing admitted"))
  (is (= :uncovered-under-lock
         (:reason (ex-data (try (admission/under-lock #(admission/admit! :light {}))
                                (catch clojure.lang.ExceptionInfo e e)))))
      "nor does a bare admission wait under a lock")
  (is (= :uncovered-under-lock
         (:reason (ex-data (try (admission/under-lock #(admission/wrap-command :heavy ["true"]))
                                (catch clojure.lang.ExceptionInfo e e)))))
      "nor a command its caller would wait for under the lock"))

(deftest a-lease-taken-before-the-lock-covers-every-start-of-its-kind-under-it
  (swap! reading assoc :available-bytes (* 64 GiB))
  (let [starts (atom 0)]
    (is (= :done
           (admission/with-lease
            :light {}
            (fn []
              (is (admission/covered? :light))
              (is (not (admission/covered? :heavy)) "another kind is not covered")
              (admission/under-lock
               #(dotimes [_ 2] (admission/with-lease :light {} (fn [] (swap! starts inc)))))
              :done))))
    (is (= 2 @starts))
    (is (empty? (:leases (admission/status))) "released once the verb ends")))

(deftest a-lease-waits-holding-nothing-then-runs-once
  ;; Outside any lock a start waits for its lease, then runs once: no pass is unwound and run again.
  (swap! reading assoc :available-bytes 0)
  (let [runs (atom 0)
        verb (future (admission/with-lease :light {} #(swap! runs inc)))]
    (is (wait-until #(= 1 (count (:waiters (admission/status))))) "it waits for its lease")
    (is (zero? @runs) "and runs nothing unleased")
    (swap! reading assoc :available-bytes (* 64 GiB))
    (is (settles? verb 2000))
    (is (= 1 @runs))
    (is (empty? (:leases (admission/status))))))

(deftest a-release-that-throws-leaves-no-other-lease-held
  (let [real   admission/release!
        tried  (atom [])]
    (is (thrown-with-msg?
         Exception #"release failed"
         (with-redefs [admission/release! (fn [lease]
                                            (swap! tried conj (:kind lease))
                                            (real lease)
                                            (when (= 1 (count @tried)) (throw (ex-info "release failed" {}))))]
           (admission/with-lease :light {} #(admission/with-lease :heavy {} (constantly :done))))))
    (is (= #{:light :heavy} (set @tried)) "every lease's release was attempted")
    (is (empty? (:leases (admission/status))))))

(deftest a-start-that-fails-before-it-waits-holds-nothing
  ;; A start whose first description write throws leaves nothing of it behind.
  (with-redefs-fn {#'admission/write-record! (fn [_] (throw (ex-info "disk full" {})))}
    #(is (thrown-with-msg? Exception #"disk full" (admission/admit! :light {}))))
  (is (empty? @@#'admission/held) "nothing held")
  ;; gate.lock is the host's one gate, kept by design.
  (is (= ["gate.lock"] (map (comp str fs/file-name) (fs/list-dir @root)))
      "no description or temporary of the start left"))

(deftest work-that-outlives-its-lease-is-admitted-on-its-own
  ;; A future conveys the binding and may run after the lease has been released: a start there
  ;; takes a lease of its own rather than run under one already released.
  (let [later (admission/with-lease
               :light {}
               #(bound-fn [] (admission/with-lease :light {} (fn [] (count (:leases (admission/status)))))))]
    (is (empty? (:leases (admission/status))) "the first lease is released")
    (is (= 1 (later)) "the late start runs under a lease of its own")))

(deftest work-on-another-thread-is-not-covered-by-this-thread-s-lease
  ;; A future started under a lease runs beside it and may outlive it: it owns its own lease for
  ;; the start's whole duration.
  (is (= 2 (admission/with-lease
            :light {}
            #(deref (future (admission/with-lease :light {} (fn [] (count (:leases (admission/status)))))))))
      "the future's start holds a lease of its own beside this thread's")
  (is (not (deref (future (admission/under-lock #(admission/covered? :light)))))
      "nothing covers a start on a thread holding no lease"))

(deftest a-start-on-another-thread-of-a-leased-process-is-nested-in-its-lease
  ;; Work on another thread owns no scope of the lease, but it runs inside the process the lease
  ;; holds: it draws on that lease and waits ahead of starts that are not nested.
  (let [outer (atom nil)
        inner (admission/with-lease
               :light {}
               (fn []
                 (reset! outer (some :id (:leases (admission/status))))
                 (let [l @(future (admission/admit! :light {}))]
                   (try (some #(when (= (:id l) (:id %)) %) (:leases (admission/status)))
                        (finally (admission/release! l))))))]
    (is (= @outer (:nested-in inner)) "nested in the lease its process holds")))

(deftest macos-memorystatus-is-read-on-the-gates-scales
  (testing "available is the kernel's free percentage of physical memory"
    (is (= {:available-bytes (quot (* 48 GiB 87) 100) :pressure 0.0 :load nil}
           (admission/darwin-reading (str (* 48 GiB) "\n87\n1\n")))))
  (testing "the load is the 1-minute figure of vm.loadavg"
    (is (= 12.13 (:load (admission/darwin-reading (str (* 48 GiB) "\n87\n1\n{ 12.13 15.02 25.84 }\n"))))))
  (testing "critical is over any threshold; warn is under it; normal is none"
    (is (= 5.0 (:pressure (admission/darwin-reading (str (* 48 GiB) "\n20\n2\n"))))
        "warn reads under the threshold: it pauses nothing, the free share still decides")
    (is (= 100.0 (:pressure (admission/darwin-reading (str (* 48 GiB) "\n5\n4\n"))))))
  (testing "a line it cannot read is that reading untaken, never a guess"
    (is (= {:available-bytes nil :pressure nil :load nil} (admission/darwin-reading "")))
    (is (= {:available-bytes nil :pressure 0.0 :load nil} (admission/darwin-reading (str (* 48 GiB) "\nx\n1\n"))))
    (is (nil? (:load (admission/darwin-reading (str (* 48 GiB) "\n87\n1\nbusy\n")))))
    (is (nil? (:pressure (admission/darwin-reading (str (* 48 GiB) "\n87\n3\n")))))))

(deftest on-macos-the-live-gate-is-measured
  ;; on macOS the gate used to read neither memory nor pressure, admit every start blind and
  ;; write "could not read memory or pressure" into each started command's stderr
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    (let [{:keys [measured? available-bytes pressure]} (admission/status)]
      (is measured?)
      (is (pos? available-bytes))
      (is (number? pressure)))))

(deftest every-admission-appends-one-line-to-the-log
  (let [t0    (System/currentTimeMillis)
        lease (admission/admit! :light {})
        lines (admission/admissions (- t0 1000) (+ (System/currentTimeMillis) 1000))]
    (is (= 1 (count lines)) "one line per admission")
    (let [l (first lines)]
      (is (= {:id (:id lease) :kind :light :holder (:holder lease) :class :background :nested? false
              :unit "nido-run-x-0123456789abcdef.scope" :cost-bytes GiB}
             (dissoc l :at :arrival)))
      (is (<= (:arrival l) (:at l)) "admitted no earlier than it arrived"))
    (admission/release! lease)
    (is (= 1 (count (admission/admissions (- t0 1000) (+ (System/currentTimeMillis) 1000))))
        "an end writes no line")
    (testing "a start that waits is logged once, when it is admitted"
      (swap! reading assoc :pressure 50.0)
      (let [f (admit-async :light)]
        ;; Waiting on the observed waiter, not on wall-clock time: the arrival is stamped inside
        ;; the future, which under load may start after any fixed sleep began.
        (is (wait-until #(= 1 (count (:waiters (admission/status))))))
        (is (= 1 (count (admission/admissions t0 (+ (System/currentTimeMillis) 1000)))) "nothing while it waits")
        (let [lifted (System/currentTimeMillis)]
          (swap! reading assoc :pressure 0.0)
          (admission/release! (deref f 5000 nil))
          (let [[_ l] (admission/admissions t0 (+ (System/currentTimeMillis) 1000))]
            (is (<= (:arrival l) lifted (:at l))
                "its wait is in the line: it arrived before the pressure lifted, and was admitted after")))))))

(deftest a-line-the-log-cannot-parse-is-left-out
  (let [t0  (System/currentTimeMillis)
        day (* 86400000 (quot t0 86400000))
        f   (fs/file (@#'admission/*log-root*) (str day ".edn"))]
    (fs/create-dirs (fs/parent f))
    (spit f (str "{:at " t0 " :id \"a\" :kind :light}\n" "not edn {\n" "{:no-at 1}\n"))
    (is (= ["a"] (map :id (admission/admissions (- t0 1) (inc t0)))))
    (is (= [] (admission/admissions (+ t0 10) (+ t0 20))) "a window holding no line: empty, never a throw")))

(deftest a-log-that-cannot-be-written-never-stops-an-admission
  (with-redefs-fn {#'admission/*log-root* (constantly (java.io.File. "/dev/null/no-such-dir"))}
    (fn []
      (let [err (java.io.StringWriter.)
            lease (binding [*err* err] (admission/admit! :light {}))]
        (is (:id lease) "admitted")
        (is (str/includes? (str err) "could not log the admission of light"))
        (admission/release! lease)))))

;; ── CPU ──────────────────────────────────────────────────────────────────────
;; The fixture's host has 14 cores: a capacity of 1300 centicores, one core kept back. Every
;; start here stands in for another process's (`admit-async`), so none is nested in a lease this
;; thread holds unless it names one.

(deftest the-cpu-capacity-is-the-hosts-cores-less-one
  (is (= {:capacity 1300 :load 0 :reserved 0} (:cpu (admission/status))))
  (swap! reading assoc :cores 1)
  (is (= 0 (get-in (admission/status) [:cpu :capacity])) "one core less one is none")
  (let [a @(admit-async :light {:cpu 800})]
    (is (:id a) "a request clamped to a capacity of none is never held on CPU")
    (admission/release! a)))

(deftest a-start-is-held-while-its-cpu-does-not-fit-what-leases-reserve
  (let [a @(admit-async :light {:cpu 800})
        b (admit-async :light {:cpu 800})]
    (is (= 800 (get-in (admission/status) [:cpu :reserved])))
    (is (not (settles? b 300)) "800 reserved and 800 asked is past 1300")
    (admission/release! a)
    (is (settles? b 2000) "admitted once the reservation ends")
    (is (= 800 (:cpu @b)))
    (admission/release! @b)))

(deftest the-live-load-holds-a-start-back-beside-the-reservations
  (let [a @(admit-async :light {:cpu 100})]
    (swap! reading assoc :load 12.5)
    (let [b (admit-async :light {:cpu 200})]
      (is (not (settles? b 300)) "a load of 1250 leaves no room for 200, though 100 is reserved")
      (swap! reading assoc :load 2.0)
      (is (settles? b 2000) "admitted once the load falls")
      (admission/release! @b))
    (admission/release! a)))

(deftest with-no-cpu-reserved-one-start-is-admitted-whatever-the-load
  (swap! reading assoc :load 50.0)
  (let [a @(admit-async :light {:cpu 5000})]
    (is (= 5000 (:cpu a)) "a request past the capacity is kept as asked")
    (is (= 1300 (get-in (admission/status) [:cpu :reserved])) "and reserves the capacity, no more")
    (let [b (admit-async :light {:cpu 100})]
      (is (not (settles? b 300)) "once one reserves, the load and the reservation hold the next")
      (admission/release! a)
      (is (settles? b 2000) "a stalled line moves as soon as nothing reserves")
      (admission/release! @b))))

(deftest a-start-requesting-no-cpu-is-never-held-on-it
  (swap! reading assoc :load 50.0)
  (let [a @(admit-async :light {:cpu 1300})
        b (admit-async :light {})]
    (is (settles? b 2000))
    (is (nil? (:cpu @b)))
    (admission/release! @b)
    (admission/release! a)))

(deftest an-unread-load-waives-only-its-own-condition-for-a-start-requesting-cpu
  (swap! reading assoc :load nil)
  (let [a @(admit-async :light {:cpu 100})
        err (java.io.StringWriter.)
        b (binding [*err* err] @(admit-async :light {:cpu 100}))]
    (is (str/includes? (str err) "could not read load"))
    (is (= #{:load} (:unmeasured (admission/status))))
    (let [c (admit-async :light {:cpu 1200})]
      (is (not (settles? c 300)) "the reservations still hold it")
      (future-cancel c))
    (admission/release! b)
    (admission/release! a)))

(deftest a-nested-start-draws-on-its-parents-unspent-cpu-first
  (let [parent @(admit-async :light {:cpu 400})]
    (swap! reading assoc :load 50.0)
    (let [child (admit-async :light {:cpu 300 :nested-in (:id parent)})]
      (is (settles? child 2000) "300 of the parent's 400: no excess, admitted whatever the load")
      (is (nil? (:excess @child)))
      (is (= 400 (get-in (admission/status) [:cpu :reserved])) "the pair reserves the parent's 400")
      (admission/release! @child))
    (admission/release! parent)))

(deftest a-nested-excess-is-judged-on-the-load-never-on-reservations
  (with-redefs-fn {#'admission/excess-lag-ms 0}
    (fn []
      (let [p1 @(admit-async :light {:cpu 600})
            p2 @(admit-async :light {:cpu 600})
            c1 (admit-async :light {:cpu 1300 :nested-in (:id p1)})]
        (is (settles? c1 2000))
        (is (= 700 (:excess @c1)) "it takes 700 beyond its parent's 600")
        (is (= 1900 (get-in (admission/status) [:cpu :reserved]))
            "and its excess counts in what the leases reserve")
        (swap! reading assoc :load 1.0)
        (let [c2 (admit-async :light {:cpu 1300 :nested-in (:id p2)})]
          (is (settles? c2 2000) "1900 reserved, yet a load of 100 leaves room for its 700")
          (let [plain (admit-async :light {:cpu 100})]
            (is (not (settles? plain 300)) "a start not nested is held by the reservations")
            (future-cancel plain))
          (admission/release! @c2))
        (admission/release! @c1)
        (admission/release! p2)
        (admission/release! p1)))))

(deftest two-parents-each-waiting-on-a-nested-start-both-see-it-admitted
  ;; Each parent holds 600 and waits on a child asking the whole machine: by reservations the two
  ;; children would hold each other back forever. The first is admitted while no excess runs;
  ;; the second, asked at once, is held only by the excess just admitted, and admitted once that
  ;; one ends — and, under a load that never falls, by the exemption alone.
  (let [p1 @(admit-async :light {:cpu 600})
        p2 @(admit-async :light {:cpu 600})
        _  (swap! reading assoc :load 50.0)
        c1 (admit-async :light {:cpu 1300 :nested-in (:id p1)})]
    (is (settles? c1 2000) "admitted whatever the load: no excess runs")
    (let [c2 (admit-async :light {:cpu 1300 :nested-in (:id p2)})]
      (is (not (settles? c2 300)) "held while the first excess runs under a load of 5000")
      (admission/release! @c1)
      (is (settles? c2 2000) "admitted once it ends, the load as high as ever")
      (admission/release! @c2))
    (admission/release! p2)
    (admission/release! p1)))

(deftest a-burst-of-nested-excesses-is-held-until-the-load-can-show-them
  (let [p1 @(admit-async :light {:cpu 100})
        p2 @(admit-async :light {:cpu 100})
        c1 (admit-async :light {:cpu 900 :nested-in (:id p1)})]
    (is (settles? c1 2000))
    (let [c2 (admit-async :light {:cpu 900 :nested-in (:id p2)})]
      (is (not (settles? c2 300))
          "the load still reads 0, but the 800 admitted a moment ago leave no room for 800 more")
      (future-cancel c2))
    (admission/release! @c1)
    (admission/release! p2)
    (admission/release! p1)))

(deftest the-log-and-the-lease-carry-the-cpu
  (let [t0 (System/currentTimeMillis)
        l  @(admit-async :light {:cpu 250})]
    (is (= [250] (mapv :cpu (:leases (admission/status)))))
    (is (= 250 (:cpu (last (admission/admissions (- t0 1000) (+ (System/currentTimeMillis) 1000))))))
    (admission/release! l)))

(def ^:private iostat-out
  (str "              disk0       cpu    load average\n"
       "    KB/t  tps  MB/s  us sy id   1m   5m   15m\n"
       "    7.10  811  5.62   9  5 87  12.13 15.02 25.84\n"
       "    6.86    7  0.05  13 15 71  12.13 15.02 25.84\n"))

(deftest macos-cpu-busy-is-read-off-iostats-second-sample
  (is (= (* 29 14) (admission/darwin-cpu-busy iostat-out 14))
      "100 less the idle share of the second sample, of every core — never the load average beside it")
  (is (nil? (admission/darwin-cpu-busy "" 14)))
  (is (nil? (admission/darwin-cpu-busy "garbage\n" 14)))
  (is (nil? (admission/darwin-cpu-busy "  1 2 3 4 5 x 7 8 9\n" 14))))

(def ^:private mac? (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac"))

(defn- stub-sh
  "A launch/sh! answering iostat with `idle`'s idle share and sysctl with a 48 GiB host whose load
   average reads 25, counting the iostat calls in `calls`."
  [idle calls]
  (fn [_ cmd & _]
    (if (str/ends-with? cmd "iostat")
      (do (swap! calls inc) {:exit 0 :out (str "x\n 1 2 3 10 10 " @idle " 5 5 5\n")})
      {:exit 0 :out (str (* 48 GiB) "\n87\n1\n{ 25.00 20.00 15.00 }\n")})))

(deftest macos-cpu-busy-is-shared-and-averaged-over-a-minute
  (when mac?
    (let [calls (atom 0)
          idle  (atom 71)
          f     #(fs/path @root "cpu-busy.reading")]
      (with-redefs [launch/sh! (stub-sh idle calls)]
        (is (= (* 0.29 14) (admission/measured-cpu-busy 14)) "the first measurement is the reading")
        (reset! idle 0)
        (is (= (* 0.29 14) (admission/measured-cpu-busy 14)) "a fresh reading answers without measuring")
        (is (= 1 @calls))
        (spit (str (f)) (pr-str {:at (- (System/currentTimeMillis) 59000) :cores (* 0.29 14) :last (* 0.29 14)}))
        (let [r (admission/measured-cpu-busy 14)]
          (is (= 2 @calls) "a stale reading is measured again")
          (is (< (* 0.29 14) r 14.0) "a busy second moves the minute average, and does not take it over"))
        (#'admission/read-records)
        (is (fs/exists? (f)) "the gate does not take the shared reading for a dead record")))))

(deftest concurrent-readers-of-a-stale-cpu-reading-measure-it-once
  (when mac?
    (let [calls (atom 0)
          slow  (fn [_ cmd & _]
                  (swap! calls inc)
                  (Thread/sleep 200)
                  {:exit 0 :out "x\n 1 2 3 10 10 50 5 5 5\n"})]
      (fs/delete-if-exists (fs/path @root "cpu-busy.reading"))
      (with-redefs [launch/sh! slow]
        (let [rs (mapv deref (mapv (fn [_] (future (admission/measured-cpu-busy 14))) (range 4)))]
          (is (= 1 @calls) "one measures; the others wait for it and read what it wrote")
          (is (apply = rs) "every reader answers the one shared reading")))
      (fs/delete-if-exists (fs/path @root "cpu-busy.reading")))))

(deftest on-macos-the-gate-reads-the-measured-cpu-not-the-load-average
  (when mac?
    ;; the suite's gate may declare a reading of its own; this test is about the host's
    (with-redefs [launch/sh! (stub-sh (atom 71) (atom 0))
                  admission/declared-reading (constantly nil)]
      ;; the reading takes this host's own cores, so the expectation does too
      (let [cores (.availableProcessors (Runtime/getRuntime))]
        (is (= (/ (* 29 cores) 100.0) (:load (real-read-host)))
            "29% of every core busy, though the load average reads 25")))
    (fs/delete-if-exists (fs/path @root "cpu-busy.reading"))
    (with-redefs [admission/declared-reading (constantly nil)
                  launch/sh! (fn [_ cmd & _]
                               (if (str/ends-with? cmd "iostat")
                                 {:exit 1 :out ""}
                                 {:exit 0 :out (str (* 48 GiB) "\n87\n1\n{ 25.00 20.00 15.00 }\n")}))]
      (is (= 25.0 (:load (real-read-host))) "iostat answering nothing, the load average is read instead"))))

(deftest a-status-that-decides-nothing-takes-the-shared-cpu-reading-and-measures-none
  (when mac?
    (let [calls (atom 0)
          file  (str (fs/path @root "cpu-busy.reading"))
          at    (- (System/currentTimeMillis) 3600000)]
      (fs/create-dirs @root)
      (fs/delete-if-exists file)
      (with-redefs [launch/sh!                  (stub-sh (atom 71) calls)
                    admission/declared-reading  (constantly nil)
                    admission/*read-host*       real-read-host]
        (let [{:keys [cpu measured? unmeasured]} (admission/shared-status)]
          (is (nil? (:load cpu)) "no reading was ever shared: none, and never the load average")
          (is (not (contains? cpu :load-at)))
          (is measured? "an admission measures for itself, so the gate is not unmeasured by it")
          (is (nil? unmeasured)))
        (spit file (pr-str {:at at :cores 3.5 :last 3.5}))
        (let [cpu (:cpu (admission/shared-status))]
          (is (= 350 (:load cpu)) "the shared reading as it is, an hour old")
          (is (= at (:load-at cpu)) "with its time"))
        (is (zero? @calls) "neither started iostat")
        (let [cpu (:cpu (admission/status))]
          (is (= 1 @calls) "the gate's own status measures")
          (is (not (contains? cpu :load-at))))
        (spit file (pr-str {:at at :cores 3.5 :last 3.5}))
        (admission/release! @(admit-async :light {:cpu 100}))
        (is (< 1 @calls) "and so does an admission")))))

(deftest a-fukan-check-job-is-admitted-as-the-fukan-kind
  (let [kinds (atom [])
        port  ((requiring-resolve 'nido.core.release/machine-port) (constantly nil))]
    (with-redefs [admission/try-admit! (fn [kind _] (swap! kinds conj kind) {:id (str "L" (count @kinds))})]
      ((:hold! port) "k1" {:kind :agent-run :type :fukan-check})
      ((:hold! port) "k2" {:kind :agent-run :type :agent}))
    (is (= [:fukan :agent-run] @kinds)
        "a fukan process leases against the fukan kind's request, an agent against the agent's")))

;; ---------------------------------------------------------------------------
;; Admission at process entry
;; ---------------------------------------------------------------------------

(defn- self-container []
  (let [pid (.pid (java.lang.ProcessHandle/current))] {:pid pid :start nil}))

(deftest a-verb-enters-as-an-allocation-of-its-own-and-everything-it-starts-runs-on-it
  ;; The process becomes its own allocation before it waits: its description names the process as
  ;; its container, and once admitted, a start it makes — a bracket, a wrapped launch — runs on it.
  (swap! reading assoc :available-bytes 0)
  (with-redefs-fn {#'admission/*own-allocation!* (fn [_] (self-container))}
    #(let [entering (future (admission/enter! :light {:owner {:kind :verb :id "nido:x"} :class :person}))]
       (is (wait-until (fn [] (= 1 (count (:waiters (admission/status)))))) "it waits at its entry")
       (is (= :person (:class (first (:waiters (admission/status))))))
       (swap! reading assoc :available-bytes (* 64 GiB))
       (is (= :admitted (deref entering 2000 ::pending)))
       (let [[lease :as leases] (:leases (admission/status))]
         (is (= 1 (count leases)))
         (is (= (:pid (self-container)) (get-in lease [:container :pid])) "its container is the process itself")
         (is (= (:id lease) (admission/allocation)) "and the process runs inside it")
         (testing "nothing it starts waits or is admitted again"
           (swap! reading assoc :available-bytes 0)
           (is (= :ran (admission/with-lease :heavy {} (constantly :ran))))
           (is (= :ran (admission/under-lock (fn [] (admission/with-lease :heavy {} (constantly :ran))))))
           (is (= 1 (count (:leases (admission/status)))) "no second lease")
           (is (= :inside (admission/enter! :heavy {:owner {:kind :verb :id "nido:y"}}))
               "a verb that enters again finds itself inside")))
       (testing "it holds while the process lives, and nothing releases it"
         (is (= 1 (count (:leases (admission/status)))))))))

(deftest a-watchdog-holds-an-entered-allocations-helpers-to-its-cap
  ;; A driver that adopts no running process (macOS's): an entered verb's allocation is its own
  ;; process tree, however each helper was started, and a watchdog ends its helpers once the tree
  ;; uses more than the allocation's memory cap — never a Job or a Session's service under it.
  (let [ended (promise) sampled (atom 0)
        procs (fn [rss] [{:pid 10 :ppid 1 :rss-bytes 100 :tag nil}
                         {:pid 11 :ppid 10 :rss-bytes rss :tag nil}            ; started any way at all
                         {:pid 12 :ppid 10 :rss-bytes 100 :tag "nido-enc-job-mark"}
                         {:pid 13 :ppid 12 :rss-bytes 100 :tag "nido-enc-job-mark"}
                         {:pid 14 :ppid 10 :rss-bytes (* 8 GiB) :tag "nido-enc-job-other"} ; a Job of its own
                         {:pid 15 :ppid 14 :rss-bytes (* 8 GiB) :tag nil}
                         {:pid 20 :ppid 1 :rss-bytes 100 :tag "nido-enc-job-mark"}   ; daemonized, reparented
                         {:pid 21 :ppid 20 :rss-bytes 100 :tag nil}
                         {:pid 30 :ppid 1 :rss-bytes (* 8 GiB) :tag nil}])]          ; nobody's
    (testing "the tree: its untagged and marked helpers, a reparented marked one among them, never
              what runs in another Enclosure"
      (is (= #{10 11 12 13 20 21}
             (set (map :pid (#'admission/allocation-tree (procs 100) 10 #{"nido-enc-job-mark"}
                                                         "nido-enc-job-mark"))))))
    (with-redefs-fn {#'admission/cap-watch-ms 10
                     #'admission/*read-tagged-processes*
                     (fn [] (swap! sampled inc) (procs (if (< @sampled 3) 100 (* 2 GiB))))
                     #'admission/*end-pids!* (fn [pids] (deliver ended pids))}
      #(let [^Thread t (#'admission/watch-cap! {:id "nido-enc-job-mark" :caps {:memory GiB}
                                                 :capabilities {:enforcement :watchdog}}
                                                10 #{"nido-enc-job-mark"})]
         (try
           (is (= #{11 12 13 20 21} (set (deref ended 5000 ::never)))
               "its helpers are ended once the allocation uses more than the cap")
           (is (<= 3 @sampled) "and not before")
           (finally (.interrupt t) (.join t 2000)))))
    (testing "a kernel-enforced Enclosure starts no watchdog"
      (is (nil? (#'admission/watch-cap! {:id "x" :caps {:memory GiB} :capabilities {:enforcement :kernel}}
                                        10 #{}))))))

(deftest a-kernel-enforced-allocation-is-placed-by-the-port-alone
  ;; [placement-is-platforms]: where the driver enforces caps in the kernel, the process is moved
  ;; and capped by the port's adopt!; admission runs no platform command of its own.
  (let [enc    {:id "nido-jobs-verb:x_0123456789abcdef.slice" :driver :systemd :class :job
                :caps {:memory GiB} :capabilities {:enforcement :kernel}}
        calls  (atom [])
        adopts (atom [])]
    (with-redefs-fn {#'launch/call!                 (fn [argv _] (swap! calls conj argv) {:exit 0 :out "" :err ""})
                     #'launch/*enclosure*           nil
                     #'launch/inherited-enclosure   (constantly nil)
                     #'admission/operator-owner     (constantly {:kind :operator :id "op"})
                     #'admission/*own-tag*          (constantly nil)
                     (resolve 'nido.platform.enclosure/make)   (fn [_ _ _] enc)
                     (resolve 'nido.platform.enclosure/adopt!) (fn [_ e pids] (swap! adopts conj [e pids])
                                                                 {:adopted (vec pids) :failed []})}
      #(do (is (= {:enclosure (:id enc)} (#'admission/*own-allocation!* {:kind :verb :id "nido:x"})))
           (is (= [[enc [(.pid (java.lang.ProcessHandle/current))]]] @adopts))
           (is (empty? @calls) "no systemctl of admission's own")))
    (with-redefs-fn {#'admission/operator-owner     (constantly {:kind :operator :id "op"})
                     (resolve 'nido.platform.enclosure/make)   (fn [_ _ _] enc)
                     (resolve 'nido.platform.enclosure/adopt!) (fn [_ _ pids]
                                                                 {:adopted [] :failed [{:pid (first pids) :why "caps were refused"}]})}
      #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"caps were refused"
                             (#'admission/*own-allocation!* {:kind :verb :id "nido:x"}))
           "a process the port could not place under its caps is no allocation"))))

(deftest an-admitted-verb-runs-in-a-job-enclosure-its-operator-owns
  ;; [operator-enclosure]: a verb admitted as it starts is placed as a Job's work is — moved into a
  ;; :job Enclosure owned by its clutch's operator Owner, its bounded calls run there.
  (let [made (atom nil)
        op   {:kind :operator :id "op"}]
    (with-redefs-fn {#'launch/*enclosure*           nil
                     #'launch/inherited-enclosure   (constantly nil)
                     #'launch/owner-durable         (constantly nil)
                     #'admission/operator-owner     (constantly op)
                     #'admission/*own-tag*          (constantly nil)
                     (resolve 'nido.platform.enclosure/make)
                     (fn [owner class _] (reset! made [owner class])
                       {:id "nido-jobs-operator:op_0123456789abcdef.slice" :driver :systemd :class class :owner owner
                        :caps {:memory GiB} :capabilities {:enforcement :kernel}})
                     (resolve 'nido.platform.enclosure/adopt!) (fn [_ _ pids] {:adopted (vec pids) :failed []})}
      #(do (#'admission/*own-allocation!* {:kind :verb :id "nido:x"})
           (is (= [op :job] @made) "a :job Enclosure, owned by the operator")
           (is (= "nido-jobs-operator:op_0123456789abcdef.slice" (get-in (#'launch/placement) [:enclosure :id]))
               "its bounded calls run in it")))))

(deftest an-entered-verb-started-in-an-enclosure-tags-its-helpers-with-its-marker
  ;; [nested-work-runs-on-its-allocation]: on a host with no cgroups, a verb that already carries
  ;; an Enclosure's tag (a background boot) places its bounded calls in its new allocation's
  ;; Enclosure, tagged with its marker, so a helper that daemonizes and is reparented away is
  ;; still read as inside it — and each call still waits on its Owner's durability
  ;; [owned-before-it-exists].
  (with-redefs-fn {#'launch/inherited-enclosure     (constantly "nido-boot-0123456789abcdef")
                   #'launch/*enclosure*             nil
                   #'launch/owner-durable           (constantly nil)
                   #'admission/*own-tag*            (constantly "nido-boot-0123456789abcdef")
                   #'admission/operator-owner       (constantly {:kind :operator :id "op"})
                   #'admission/watch-cap!           (fn [& _] nil)
                   (resolve 'nido.platform.enclosure/make)
                   (fn [_ _ _] {:id "nido-enc-job-mark" :driver :darwin :class :job
                                :caps {:memory GiB} :capabilities {:enforcement :watchdog}})}
    #(let [container (#'admission/*own-allocation!* {:kind :verb :id "nido:x"})]
       (is (= "nido-enc-job-mark" (:marker container)))
       (is (= "nido-boot-0123456789abcdef" (:tag container)))
       (is (= "nido-enc-job-mark" (get-in (#'launch/placement) [:enclosure :id]))
           "its bounded calls are placed in the allocation's Enclosure, not the one it inherited")
       (testing "and wait on the recorder's answer, as any call placed in a bound Enclosure does"
         (with-redefs-fn {#'launch/owner-durable (constantly "refused")}
           (fn [] (is (= {:refused "refused"} (#'launch/placement))))))
       (let [helper {:pid 20 :ppid 1 :rss-bytes 100
                     :tag (get-in (#'launch/placement) [:enclosure :id])}]
         (is (= #{10 20}
                (set (map :pid (#'admission/allocation-tree
                                [{:pid 10 :ppid 1 :rss-bytes 100 :tag "nido-boot-0123456789abcdef"} helper]
                                10 #{"nido-enc-job-mark" "nido-boot-0123456789abcdef"}
                                "nido-enc-job-mark"))))
             "a helper reparented away is still in the tree the watchdog caps")))))

(deftest a-bound-wrapper-tags-its-helpers-with-its-marker
  ;; [nested-work-runs-on-its-allocation] [owned-before-it-exists]: a wrapper run as
  ;; `bb -m tasks.nido-admission` binds its clutch's operator and recorder as its own composition
  ;; root (`nido.boot.launcher/bind!`); started inside an Enclosure, its bounded calls carry its new
  ;; allocation's marker, never the tag it inherited — so a helper that daemonizes stays in the
  ;; watchdog's tree — and each waits on the recorder's answer that the operator is durable.
  (let [made (atom nil)
        op   {:kind :operator :id "operator:clutch"}]
    (with-redefs-fn {#'launch/inherited-enclosure     (constantly "nido-boot-0123456789abcdef")
                     #'launch/*enclosure*             nil
                     #'launch/*operator*              nil
                     #'launch/*recorder*              nil
                     #'admission/*own-tag*            (constantly "nido-boot-0123456789abcdef")
                     #'admission/watch-cap!           (fn [& _] nil)
                     (resolve 'nido.platform.enclosure/make)
                     (fn [owner class _]
                       (if (= :operator class)
                         {:id "nido-enc-operator-0" :owner owner :driver :darwin :class :operator :caps {}
                          :capabilities {:enforcement :watchdog}}
                         (do (reset! made owner)
                             {:id "nido-enc-job-mark" :owner owner :driver :darwin :class :job
                              :caps {:memory GiB} :capabilities {:enforcement :watchdog}})))
                     (resolve 'nido.core.client/operator-key) (constantly "operator:clutch")
                     (resolve 'nido.core.client/owner-recorded)
                     (fn [o] (if (= o op) {:recorded :committed :position 0 :committed-at 1}
                                 {:recorded :refused :reason :owner-not-held}))}
      #(do ((requiring-resolve 'nido.boot.launcher/bind!))
           (let [container (#'admission/*own-allocation!* {:kind :verb :id "nido:admission:run"})]
             (is (= op @made) "the allocation's Enclosure is owned by the clutch's operator")
             (is (= "nido-enc-job-mark" (:marker container)))
             (is (= "nido-enc-job-mark" (get-in (#'launch/placement) [:enclosure :id]))
                 "its bounded calls carry the allocation's marker, not the tag it inherited, once the recorder confirmed its Owner")
             (is (= #{10 20}
                    (set (map :pid (#'admission/allocation-tree
                                    [{:pid 10 :ppid 1 :rss-bytes 100 :tag "nido-boot-0123456789abcdef"}
                                     {:pid 20 :ppid 1 :rss-bytes 100 :tag "nido-enc-job-mark"}]
                                    10 #{"nido-enc-job-mark" "nido-boot-0123456789abcdef"}
                                    "nido-enc-job-mark"))))
                 "a helper reparented away is still in the tree the watchdog caps"))))))

(deftest a-process-with-no-operator-port-is-made-no-allocation
  ;; [owned-before-it-exists]: no Enclosure is made for an Owner no recorder could confirm.
  (let [touched (atom [])]
    (with-redefs-fn {#'admission/operator-owner     (constantly nil)
                     (resolve 'nido.platform.enclosure/make)   (fn [& a] (swap! touched conj :make) {})
                     (resolve 'nido.platform.enclosure/adopt!) (fn [& a] (swap! touched conj :adopt) {})}
      #(do (is (thrown-with-msg? clojure.lang.ExceptionInfo #"binds no operator port"
                                 (#'admission/*own-allocation!* {:kind :verb :id "nido:x"})))
           (is (empty? @touched) "nothing made, nothing moved")))))

(deftest a-chat-wrapper-stays-in-its-session-s-enclosure
  ;; [session-enclosure] [nested-work-runs-on-its-allocation]: a wrapper started inside a :session
  ;; Enclosure — a Session's chat — is held where it runs, neither moved nor re-tagged, uncapped as
  ;; its Session's Enclosure is, so the Session's down ends it. The cgroup is each case's own: the
  ;; one this suite runs in is a Job's allocation on Linux, which a wrapper reads as :self.
  (doseq [[host chat cgroup held]
          [["a host that places nothing" "nido-enc-session-0123456789abcdef" nil
            {:pid (.pid (java.lang.ProcessHandle/current))}]
           ["a host that places" "nido-sessions-session:x_0123456789abcdef.slice"
            "/nido.slice/nido-sessions.slice/nido-sessions-session:x_0123456789abcdef.slice/nido-in-0123456789abcdef.scope"
            {:cgroup "/nido.slice/nido-sessions.slice/nido-sessions-session:x_0123456789abcdef.slice/nido-in-0123456789abcdef.scope"}]]]
    (testing host
      (with-redefs-fn {#'launch/inherited-enclosure (constantly chat)
                       #'admission/*own-tag*        (constantly chat)
                       #'admission/*own-cgroup*     (constantly cgroup)
                       #'admission/read-records     (constantly [])
                       #'admission/*own-allocation!* (fn [_] (throw (ex-info "moved into a Job allocation" {})))}
        #(let [c (admission/wrapper-container! {:kind :verb :id "nido:admission:run"})]
           (is (= chat (:tag c)) "its container names the Session's Enclosure it runs in")
           (is (= held (select-keys c [:pid :cgroup]))
               "itself, or the scope its driver placed it in there")
           (is (not (contains? c :marker)) "no marker of a new Enclosure")
           (is (= {:env {"NIDO_ENCLOSURE" chat}} (#'launch/placement))
               "its bounded calls stay in the Session's Enclosure")))))
  (testing "a wrapper started in another Enclosure is made a Job allocation"
    (let [made (atom false)]
      (with-redefs-fn {#'admission/*own-tag*         (constantly "nido-enc-operator-0123456789abcdef")
                       #'admission/*own-cgroup*      (constantly nil)
                       #'admission/read-records      (constantly [])
                       #'admission/*own-allocation!* (fn [_] (reset! made true) {:pid 1})}
        #(do (admission/wrapper-container! {:kind :verb :id "nido:admission:run"})
             (is @made)))))
  (testing "a wrapper placed in a Job's allocation no start names is that allocation's own"
    (with-redefs-fn {#'admission/*own-tag*         (constantly "nido-jobs-job:x_0123456789abcdef.slice")
                     #'admission/*own-cgroup*      (constantly "/nido.slice/nido-jobs.slice/nido-jobs-job:x_0123456789abcdef.slice/nido-in-0123456789abcdef.scope")
                     #'admission/read-records      (constantly [])
                     #'admission/*own-allocation!* (fn [_] (throw (ex-info "allocated twice" {})))}
      #(is (= :self (admission/wrapper-container! {:kind :verb :id "nido:admission:run"}))))))

(deftest a-helper-found-inside-with-no-tag-places-its-calls-in-the-allocation
  ;; [nested-work-runs-on-its-allocation]: a helper inside an allocation's cgroup that was handed
  ;; no Enclosure tag enters :inside and places its bounded calls in the allocation's Enclosure,
  ;; never in the operator Enclosure its root bound.
  (with-redefs-fn {#'launch/inherited-enclosure (constantly nil)
                   #'admission/allocation        (constantly "alloc")
                   #'admission/read-records      (constantly [{:id "alloc" :state :admitted
                                                               :container {:enclosure "nido-enc-job-a"}}])}
    #(do (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "v"}})))
         (is (= {:env {"NIDO_ENCLOSURE" "nido-enc-job-a"}} (#'launch/placement))))))

(deftest a-helper-inside-a-cgroup-allocation-with-no-tag-places-its-calls-there
  ;; [nested-work-runs-on-its-allocation]: an allocation whose container is a bare cgroup (a Job's
  ;; wrapper on a host that places) — a helper found inside it with no Enclosure tag runs its
  ;; bounded calls unwrapped, so they stay in its cgroup, never in the operator Enclosure.
  (with-redefs-fn {#'launch/inherited-enclosure (constantly nil)
                   #'admission/allocation        (constantly "alloc")
                   #'admission/read-records      (constantly [{:id "alloc" :state :admitted
                                                               :container {:cgroup "/user.slice/nido.slice/nido-jobs.slice/nido-jobs-attempt:x_1.slice/nido-in-a.scope"}}])}
    #(do (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "v"}})))
         (is (= {:env {"NIDO_ENCLOSURE" "nido-jobs-attempt:x_1.slice"}} (#'launch/placement)))
         (is (some? (#'admission/containment
                     {:id "alloc" :container {:cgroup "/user.slice/nido.slice/nido-jobs.slice/nido-jobs-attempt:x_1.slice/nido-in-a.scope"}}
                     "/user.slice/nido.slice/nido-jobs.slice/nido-jobs-attempt:x_1.slice/nido-in-a.scope"
                     [] "nido-jobs-attempt:x_1.slice" nil))
             "what those calls start is read as inside the allocation")))
  (testing "the tag its starter ran under, where the container names one"
    (with-redefs-fn {#'launch/inherited-enclosure (constantly nil)
                     #'admission/allocation        (constantly "alloc")
                     #'admission/read-records      (constantly [{:id "alloc" :state :admitted
                                                                 :container {:cgroup "/a/nido-jobs-b.slice" :tag "nido-enc-t"}}])}
      #(do (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "v"}})))
           (is (= {:env {"NIDO_ENCLOSURE" "nido-enc-t"}} (#'launch/placement)))))))

(deftest a-helper-handed-a-tag-keeps-it-when-it-enters-inside
  (with-redefs-fn {#'launch/inherited-enclosure (constantly "nido-enc-job-own")
                   #'admission/allocation        (constantly "alloc")
                   #'admission/read-records      (constantly [{:id "alloc" :state :admitted
                                                               :container {:enclosure "nido-enc-job-a"}}])}
    #(do (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "v"}})))
         (is (= {:env {"NIDO_ENCLOSURE" "nido-enc-job-own"}} (#'launch/placement))))))

(deftest a-process-descended-from-an-entered-verb-is-its-helper-elsewhere
  ;; [nested-work-runs-on-its-allocation]: on a host with no cgroups an entered verb's allocation
  ;; holds what it starts however it started it — untagged, or carrying the tag the verb ran under
  ;; — and nothing placed in another Enclosure.
  (with-redefs-fn {#'admission/process-alive? (constantly true)}
    #(let [parent (.pid ^java.lang.ProcessHandle (.get (.parent (java.lang.ProcessHandle/current))))]
       (fs/create-dirs @root)
       (#'admission/write-record! {:id "verb" :state :admitted :kind :light :request-bytes GiB
                                   :holder parent :class :background :arrival 1 :nested-in nil
                                   :container {:pid parent :start nil :marker "nido-enc-job-mark"
                                               :tag "nido-enc-operator-boot"}})
       (testing "an untagged descendant is inside it"
         (is (= "verb" (admission/allocation))))
       (testing "one carrying the tag the verb ran under is inside it"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-operator-boot")}
           (fn [] (is (= "verb" (admission/allocation))))))
       (testing "one placed in another Enclosure is not"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-enc-session-dddd")}
           (fn [] (is (nil? (admission/allocation))))))
       (testing "a background boot, carrying a tag of its own, is not: it enters for itself"
         ;; [the-boot-is-an-ordinary-up]: inside none of its spawner's, so nothing it does depends
         ;; on that process staying alive.
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-boot-0123456789abcdef")}
           (fn [] (is (nil? (admission/allocation))))))
       (#'admission/forget! "verb"))))

(deftest a-wrapper-outside-a-jobs-cgroup-admits-on-a-capped-allocation-of-its-own
  ;; `nido:admission:run` launched from a Session's chat (`nido work`) runs in no Job's cgroup: its
  ;; start is an allocation made for it — capped, or watched to its cap — never the bare wrapper
  ;; process, so the helpers that find themselves inside it run under a cap.
  (let [made (atom nil)]
    (with-redefs-fn {#'admission/own-container     (fn [_] (self-container))
                     #'admission/*own-allocation!* (fn [owner] (reset! made owner)
                                                     (assoc (self-container) :marker "nido-jobs-x"))}
      #(do (is (= {:pid (:pid (self-container)) :start nil :marker "nido-jobs-x"}
                  (admission/wrapper-container! {:kind :verb :id "nido:admission:run"})))
           (is (= {:kind :verb :id "nido:admission:run"} @made) "made for the wrapper")))
    (testing "one placed in a Job's allocation cgroup is under that Job's cap already"
      (reset! made nil)
      (with-redefs-fn {#'admission/own-container     (fn [_] {:cgroup "/x/nido-jobs-y.slice"})
                       #'admission/*own-allocation!* (fn [owner] (reset! made owner) (self-container))}
        #(do (is (= :self (admission/wrapper-container! {:kind :verb :id "nido:admission:run"})))
             (is (nil? @made) "no allocation made beside it"))))))

(deftest a-verb-run-inside-an-allocation-enters-as-inside-at-once
  (let [outer (admission/admit! :light {})]
    (with-redefs-fn {#'admission/*inherited-lease* (constantly (:id outer))
                     #'admission/*own-allocation!* (fn [_] (throw (ex-info "never made" {})))}
      #(do (swap! reading assoc :available-bytes 0)
           (is (= :inside (admission/enter! :heavy {:owner {:kind :verb :id "nido:x"}})))
           (is (= [(:id outer)] (map :id (:leases (admission/status)))) "it took nothing")
           (is (empty? (:waiters (admission/status))))))
    (admission/release! outer)))

(deftest a-verb-that-cannot-enter-fails-before-admitting-anything-naming-why
  (testing "the process could not become an allocation"
    (with-redefs-fn {#'admission/*own-allocation!* (fn [_] (throw (ex-info "the manager refused" {})))}
      #(let [e (try (admission/enter! :light {:owner {:kind :verb :id "nido:x"}}) nil
                    (catch clojure.lang.ExceptionInfo e e))]
         (is (some? e))
         (is (str/includes? (ex-message e) "could not become an allocation"))
         (is (str/includes? (ex-message e) "the manager refused"))
         (is (= :not-entered (:reason (ex-data e)))))))
  (testing "its description could not be written"
    (with-redefs-fn {#'admission/*own-allocation!* (fn [_] (self-container))
                     #'admission/write-record!      (fn [_] (throw (java.io.IOException. "read-only")))}
      #(let [e (try (admission/enter! :light {:owner {:kind :verb :id "nido:x"}}) nil
                    (catch clojure.lang.ExceptionInfo e e))]
         (is (str/includes? (ex-message e) "description could not be written"))
         (is (= :not-entered (:reason (ex-data e)))))))
  (is (empty? (:leases (admission/status))) "nothing admitted")
  (is (empty? (:waiters (admission/status))) "nothing left waiting")
  (is (nil? (admission/allocation))))

(deftest a-light-process-holding-a-lease-on-a-thread-is-inside-no-allocation
  ;; A service admits each start it makes on its own: a lease one of its threads holds puts the
  ;; process inside nothing, so its next start is admitted as one of its own.
  (let [l (admission/admit! :light {})]
    (is (nil? (admission/allocation)))
    (admission/release! l)))

;; ── the census [bypass-is-closed-unadmitted-reading] ─────────────────────────

(deftest the-census-counts-what-runs-around-the-gate
  (let [job-enc  "nido-enc-job-0123456789abcdef"
        free-enc "nido-enc-job-fedcba9876543210"
        ses-enc  "nido-enc-session-0123456789abcdef"
        records  [{:id "l1" :state :admitted :holder 1 :arrival 1 :container {:enclosure job-enc}}
                  {:id "w1" :state :waiting :holder 70 :arrival 2}]
        procs    [{:pid 1 :ppid 0 :command "launchd"}
                  {:pid 10 :ppid 1 :command "/opt/homebrew/bin/bb --config x/bb.edn nido:intake:run"}
                  ;; a turn inside its Job's admitted allocation
                  {:pid 20 :ppid 10 :command "claude -p hello" :tag job-enc}
                  ;; its child, whose environment ps does not show: the Enclosure still holds it
                  {:pid 21 :ppid 20 :command "codex exec child"}
                  ;; an agent's CLI asked about itself: a provider's health probe, not a run
                  {:pid 22 :ppid 10 :command "claude --version"}
                  {:pid 23 :ppid 10 :command "codex --version"}
                  {:pid 24 :ppid 10 :command "claude agents --json --all"}
                  ;; an agent run the intake host started outside every allocation
                  {:pid 30 :ppid 10 :command "/usr/local/bin/claude -p stray"}
                  ;; a tool call, and a light verb the service runs
                  {:pid 40 :ppid 10 :command "jj log -r @"}
                  {:pid 41 :ppid 10 :command "bb nido:session:status"}
                  ;; a heavy verb the service started outside an allocation
                  {:pid 50 :ppid 10 :command "bb --config x/bb.edn nido:review:loop"}
                  ;; an agent run a service started in a Session's Enclosure: no allocation
                  {:pid 60 :ppid 10 :command "claude -p session" :tag ses-enc}
                  ;; a tool call whose arguments name an agent, and an agent whose prompt names a
                  ;; service: read by their program, not their arguments
                  {:pid 61 :ppid 10 :command "rg claude src"}
                  {:pid 62 :ppid 10 :command "claude -p Please investigate nido:ui today"}
                  {:pid 63 :ppid 10 :command "node /opt/homebrew/bin/codex exec go"}
                  {:pid 64 :ppid 10 :command "java -cp x clojure.main -m fukan.cli check"}
                  ;; the chats `nido work` hands a terminal to, begun and resumed
                  {:pid 65 :ppid 10 :command "claude --dangerously-skip-permissions --session-id 0f-1 --name x"}
                  {:pid 66 :ppid 10 :command "claude --resume 0f-1 --dangerously-skip-permissions"}
                  {:pid 67 :ppid 10 :command "codex --cd /wt --sandbox workspace-write"}
                  ;; a start still waiting at the gate
                  {:pid 70 :ppid 10 :command "bb nido:test"}
                  ;; a process in a Job's Enclosure that no admitted start holds
                  {:pid 80 :ppid 1 :command "python3 job.py" :tag free-enc}
                  ;; its untagged helper: the Enclosure's member, so in the jobs slice with it
                  {:pid 81 :ppid 80 :command "python3 helper.py"}
                  ;; something nobody of nido started
                  {:pid 90 :ppid 1 :command "claude -p mine"}]
        c (#'admission/census-of records procs #{"nido:review:loop" "nido:test"} (constantly nil))]
    (is (= [80 81] (map :pid (:jobs-slice c)))
        "a process in a Job's Enclosure no admitted start holds, its untagged helper with it, and
         not one its lease holds")
    (is (= #{30 50 60 62 63 64 65 66 67} (set (map :pid (:started-by-services c))))
        "an agent run, a fukan reading and a heavy verb a service started outside every
         allocation; not a tool call, a light verb, a start waiting at the gate, or what no
         service started")
    (is (= {30 :agent-run 50 :nido-verb 60 :agent-run 62 :agent-run 63 :agent-run 64 :fukan
            65 :agent-run 66 :agent-run 67 :agent-run}
           (into {} (map (juxt :pid :kind)) (:started-by-services c))))
    (is (every? #(= :intake (:service %)) (:started-by-services c)))))

(deftest the-census-counts-a-chats-agent-and-a-tagged-job-where-the-cgroup-places-nothing
  (let [job-enc  "nido-enc-job-0123456789abcdef"
        free-enc "nido-enc-job-fedcba9876543210"
        records  [{:id "l1" :state :admitted :holder 1 :arrival 1 :container {:enclosure job-enc}}]
        procs    [{:pid 1 :ppid 0 :command "systemd --user"}
                  {:pid 10 :ppid 1 :command "bb --config x/bb.edn nido:ui"}
                  ;; a chat's agent the dashboard started outside every allocation, as npx starts it
                  {:pid 20 :ppid 10 :command "npm exec @agentclientprotocol/claude-agent-acp@0.107.0"}
                  {:pid 21 :ppid 10 :command "npx -y @agentclientprotocol/claude-agent-acp@0.107.0"}
                  {:pid 22 :ppid 21 :command "node /home/u/.npm/_npx/x/node_modules/.bin/claude-agent-acp"}
                  ;; a tool call whose arguments name the adapter
                  {:pid 23 :ppid 10 :command "rg claude-agent-acp src"}
                  ;; a Job the tagging driver started, admitted, and one no lease holds — each left in
                  ;; its starter's cgroup, which names no Enclosure
                  {:pid 30 :ppid 1 :command "python3 held.py" :tag job-enc}
                  {:pid 31 :ppid 30 :command "python3 held-helper.py"}
                  {:pid 40 :ppid 1 :command "python3 job.py" :tag free-enc}
                  {:pid 41 :ppid 40 :command "python3 helper.py"}]
        c (#'admission/census-of records procs #{} (constantly "/user.slice/user-1000.slice/session-3.scope"))]
    (is (= [40 41] (map :pid (:jobs-slice c)))
        "a tagged Job's processes no admitted start holds count, though a cgroup unrelated to any
         Enclosure is read; the admitted one's do not")
    (is (= #{21 22} (set (map :pid (:started-by-services c))))
        "the ACP adapter a chat's agent runs as, through npx and as its script")
    (is (every? #(= :agent-run (:kind %)) (:started-by-services c)))))

(deftest the-readings-bench-enters-admission
  (is (contains? (#'admission/heavy-verbs) "nido:bench:readings")
      "its guard replaces the verb's own process with a JVM test, so the verb is admitted before
       it starts one [bypass-is-closed]"))

(deftest a-verb-that-replaces-its-process-runs-beneath-its-allocation
  (let [argv @(requiring-resolve 'tasks.nido-admission/beneath-argv)]
    (is (= ["nido:bench:readings" "run" ":home" "/c"]
           (drop 3 (argv "nido:bench:readings" ["run" ":home" "/c"] "a1" nil)))
        "the process that became the allocation keeps its watchdog: the verb runs again beneath it")
    (is (some? (argv "nido:bench:readings" nil "a1" "another"))
        "a lease the environment names that is not its allocation's is not one it runs beneath")
    (is (nil? (argv "nido:bench:readings" ["run"] "a1" "a1"))
        "beneath its allocation already, the verb replaces its own process"))
  (is (= 'nido-admission/replacing
         (first (get-in (edn/read-string {:default (fn [_ v] v)} (slurp "bb.edn"))
                        [:tasks 'nido:bench:readings :task])))
      "the readings bench, which execs its JVM, goes through it"))

;; ── the containers' share ────────────────────────────────────────────────────

(defn- with-pool
  "Run `f` with the containers' cgroup reading what the atom `pool` holds."
  [pool f]
  (with-redefs-fn {#'admission/*read-pool* (fn [_] @pool)} f))

(defn- sleeper
  "A process standing in for the script that runs a container."
  []
  (.start (ProcessBuilder. ["sleep" "60"])))

(defn- reserve-async [^Process p gib]
  (future (admission/reserve-container! {:pid (.pid p) :memory-bytes (* gib GiB) :class :unit})))

(deftest containers-reserve-the-most-they-may-use-of-the-share-they-have
  (let [pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0}) ps (repeatedly 4 sleeper) [a b c d] (doall ps)]
    (try
      (with-pool pool
        (fn []
          (is (settles? (reserve-async a 7) 5000))
          (is (settles? (reserve-async b 7) 5000))
          (testing "a third waits, though the first two use next to nothing yet"
            (let [third (reserve-async c 7)]
              (is (wait-until #(= 1 (count (:waiters (admission/status))))))
              (is (= "containers" (:pool (first (:waiters (admission/status))))))
              (is (not (settles? third 300)))
              (testing "and holds back no start that runs outside the share"
                (is (settles? (admit-async :light) 2000)))
              (testing "but does one behind it in its own line, which would fit"
                (let [small (reserve-async d 1)]
                  (is (not (settles? small 300)))
                  (testing "until a script that runs one ends"
                    (.destroyForcibly a) (.waitFor a)
                    (is (settles? third 5000))
                    (is (settles? small 5000)))))))))
      (finally (run! #(.destroyForcibly ^Process %) [a b c d])))))

(deftest containers-nothing-asked-for-count-as-what-they-use
  (let [pool (atom {:limit-bytes (* 16 GiB) :used-bytes (* 12 GiB)}) p (sleeper)]
    (try
      (with-pool pool
        (fn []
          (let [f (reserve-async p 6)]
            (is (not (settles? f 400)))
            (swap! pool assoc :used-bytes (* 9 GiB))
            (is (settles? f 5000)))))
      (finally (.destroyForcibly p)))))

(deftest a-container-that-can-never-fit-is-refused-at-once
  (let [p (sleeper)]
    (try
      (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
        #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"can never fit"
                               (admission/reserve-container! {:pid (.pid p) :memory-bytes (* 17 GiB)}))))
      (finally (.destroyForcibly p) (.waitFor p)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no process"
                          (admission/reserve-container! {:pid (.pid p) :memory-bytes GiB})))))

(deftest a-waiting-container-is-refused-once-the-limit-shows-it-can-never-fit
  (doseq [[why before] {"the limit could not be read as it asked" {:limit-bytes nil :used-bytes nil :unread? true}
                        "the limit was lowered while it waited"  {:limit-bytes (* 32 GiB) :used-bytes (* 20 GiB)}}]
    (testing why
      (let [pool (atom before) [a b] (doall (repeatedly 2 sleeper)) host @reading]
        (try
          (with-pool pool
            (fn []
              (swap! reading assoc :available-bytes (* 4 GiB))
              (let [big (reserve-async a 17)]
                (is (wait-until #(= 1 (count (:waiters (admission/status))))))
                (is (not (settles? big 300)))
                (let [small (reserve-async b 1)]
                  (is (wait-until #(= 2 (count (:waiters (admission/status))))))
                  (reset! pool {:limit-bytes (* 16 GiB) :used-bytes 0})
                  (is (thrown-with-msg? java.util.concurrent.ExecutionException #"can never fit"
                                        (deref big 5000 nil)))
                  (reset! reading host)
                  (is (settles? small 5000) "and holds back none behind it")))))
          (finally (reset! reading host)
                   (run! #(.destroyForcibly ^Process %) [a b])
                   (run! #(.waitFor ^Process %) [a b])))))))

(deftest a-container-larger-than-any-machine-is-refused-whatever-the-share-reads
  (with-pool (atom {:limit-bytes nil :used-bytes nil})
    #(doseq [bytes [(inc (bit-shift-left 1 60)) Long/MAX_VALUE]]
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can never fit"
                             (admission/reserve-container! {:pid (.pid (java.lang.ProcessHandle/current))
                                                            :memory-bytes bytes})))
       (is (= [] (:waiters (admission/status)))))))

(deftest a-script-reserves-once-so-no-two-wait-for-each-other
  (let [[a b] (doall (repeatedly 2 sleeper))]
    (try
      (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
        (fn []
          (is (settles? (reserve-async a 10) 5000))
          (let [other (reserve-async b 10)]
            (is (wait-until #(= 1 (count (:waiters (admission/status))))) "another script's waits")
            (is (thrown-with-msg? java.util.concurrent.ExecutionException #"already holds"
                                  (deref (reserve-async a 6) 5000 nil))
                "its second would fit, and would wait behind one that waits for its first")
            (.destroyForcibly ^Process a) (.waitFor ^Process a)
            (is (settles? other 5000)))))
      (finally (run! #(.destroyForcibly ^Process %) [a b])))))

(deftest a-script-s-own-reservations-are-its-own-however-its-start-time-was-read
  (let [read-start @#'admission/process-start]
    (doseq [[reading later] {"a little later" #(some-> % (+ 400))
                             "not at all"     (constantly nil)}]
      (testing (str "its start time is read " reading " by its second call")
        (let [p (sleeper)]
          (try
            (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
              (fn []
                (is (settles? (reserve-async p 10) 5000))
                (with-redefs-fn {#'admission/process-start
                                 (fn [pid] (cond-> (read-start pid) (= pid (.pid ^Process p)) later))}
                  (fn []
                    (is (thrown-with-msg? java.util.concurrent.ExecutionException #"already holds"
                                          (deref (reserve-async p 10) 5000 nil)))))))
            (finally (.destroyForcibly ^Process p))))))))

(deftest a-gate-with-a-declared-reading-reads-no-real-containers
  (let [real {:limit-bytes 100 :used-bytes 90}]
    (with-redefs-fn {#'admission/container-cgroup (constantly "/containers.slice")
                     #'admission/pool-memory      (constantly real)}
      (fn []
        (with-redefs [admission/declared-reading (constantly {:available-bytes GiB :pressure 0.0})]
          (is (= {:limit-bytes nil :used-bytes nil} (real-read-pool "containers"))))
        (with-redefs [admission/declared-reading (constantly nil)]
          (is (= real (real-read-pool "containers")) "any other gate reads the host's"))))))

(deftest every-other-start-leaves-room-for-what-containers-may-still-take
  (let [pool (atom {:limit-bytes nil :used-bytes 0}) p (sleeper)]
    (try
      (with-pool pool
        (fn []
          (is (settles? (reserve-async p 8) 5000) "a host whose containers share no limit holds none on it")
          (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom (* 4 GiB)))
          (let [heavy (admit-async :heavy)]
            (is (not (settles? heavy 300)) "the container may still take 8 GiB of the 16")
            ;; it has grown by 4 GiB, which the host's available memory now shows too
            (swap! pool assoc :used-bytes (* 8 GiB))
            (is (settles? heavy 2000))
            (admission/release! @heavy))))
      (finally (.destroyForcibly p)))))

(deftest a-container-s-reservation-is-no-allocation-of-the-script-that-runs-it
  (with-pool (atom {:limit-bytes nil :used-bytes nil})
    (fn []
      (let [l (admission/reserve-container! {:pid (.pid (java.lang.ProcessHandle/current)) :memory-bytes GiB})]
        (is (nil? (#'admission/containing [(assoc l :arrival 1)])))
        (testing "nor of the process that reserved it, whose next start is nested in nothing"
          (is (nil? (real-enclosing)))
          (is (nil? (:nested-in (admission/admit! :light {}))))
          (is (nil? (:nested-in (admission/admit! :light {:nested-in (:id l) :nest? false})))))))))

(deftest a-reservation-leaves-the-allocation-it-is-made-in-the-parent
  (let [outer (admission/admit! :light {})]
    (admission/reserve-container! {:pid (.pid (java.lang.ProcessHandle/current)) :memory-bytes GiB})
    (is (= (:id outer) (:nested-in (admission/admit! :light {}))))))

(deftest a-reservation-whose-script-ends-while-it-waits-is-given-up
  (let [pool (atom {:limit-bytes (* 16 GiB) :used-bytes (* 12 GiB)}) [a b] (doall (repeatedly 2 sleeper))]
    (try
      (with-pool pool
        (fn []
          (let [big (reserve-async a 8)]
            (is (wait-until #(= 1 (count (:waiters (admission/status))))))
            (.destroyForcibly ^Process a) (.waitFor ^Process a)
            (is (settles? (reserve-async b 2) 5000) "it holds back none behind it")
            (is (thrown-with-msg? java.util.concurrent.ExecutionException #"has ended" (deref big 5000 nil))))))
      (finally (run! #(.destroyForcibly ^Process %) [a b])))))

(deftest an-unreadable-containers-share-is-said
  (with-pool (atom {:limit-bytes nil :used-bytes nil :unread? true})
    (fn []
      (is (= {:measured? false :unmeasured #{:containers}}
             (select-keys (admission/status) [:measured? :unmeasured])))
      (let [err  (java.io.StringWriter.)
            self (.pid (java.lang.ProcessHandle/current))]
        (binding [*err* err]
          (admission/admit! :light {})
          (is (= "" (str err)) "a start that draws nothing on it is told nothing")
          (admission/reserve-container! {:pid self :memory-bytes GiB}))
        (is (str/includes? (str err) "could not read containers"))))))

(deftest the-census-reads-no-reservation-as-an-allocation
  (let [procs [{:pid 10 :ppid 1 :command "bb nido:intake:run"}
               {:pid 20 :ppid 10 :command "bash test.sh"}
               {:pid 30 :ppid 20 :command "claude -p stray"}]
        cg    "/user.slice/nido.service"
        seen  (fn [rec]
                (with-redefs-fn {#'admission/*cgroup-of* (constantly cg)}
                  #(map :pid (:started-by-services (#'admission/census-of [rec] procs #{} (constantly cg))))))
        rec   {:id "r" :state :admitted :holder 21 :arrival 1 :container {:pid 20}}]
    (is (= [] (seen rec)) "a wrapper's allocation holds what runs beneath it")
    (is (= [30] (seen (assoc rec :pool "containers"))))
    (let [waits {:id "w" :state :waiting :holder 20 :arrival 1}]
      (is (not (some #{20} (seen waits))) "a start waiting at the gate is left out")
      (is (= (seen {:id "x" :state :waiting :holder 99 :arrival 1}) (seen (assoc waits :pool "containers")))
          "but a script that runs, and waits only for its container's room, is seen as it is without it"))))

(deftest a-process-beneath-one-that-holds-a-reservation-is-refused-one
  ;; its ancestor waits for it, so what the ancestor holds is freed only once it has ended
  (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
    (fn []
      (let [child (.start (ProcessBuilder. ["sleep" "60"]))]
        (try
          (admission/reserve-container! {:pid (.pid (java.lang.ProcessHandle/current)) :memory-bytes GiB})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already holds a reservation of 1024 MiB"
                                (admission/reserve-container! {:pid (.pid child) :memory-bytes GiB}))
              "though it would fit")
          (testing "or never could: it is told of what is held, since no size would be admitted"
            (doseq [pid [(.pid child) (.pid (java.lang.ProcessHandle/current))]
                    ask [(* 17 GiB) Long/MAX_VALUE]]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already holds a reservation of 1024 MiB"
                                    (admission/reserve-container! {:pid pid :memory-bytes ask})))))
          (is (= [] (:waiters (admission/status))))
          (finally (.destroyForcibly child)))))))

(deftest what-the-containers-cgroup-reads
  (is (= "/containers.slice" (#'admission/container-cgroup "{\n \"cgroup-parent\": \"containers.slice\"\n}")))
  (testing "a dashed slice is where systemd nests it, unless the daemon makes its cgroups itself"
    (is (= "/nido.slice/nido-containers.slice"
           (#'admission/container-cgroup "{\"cgroup-parent\": \"nido-containers.slice\"}")))
    (is (= "/nido-containers.slice"
           (#'admission/container-cgroup
            "{\"exec-opts\": [\"native.cgroupdriver=cgroupfs\"], \"cgroup-parent\": \"nido-containers.slice\"}")))
    (is (= "/a-b/c" (#'admission/container-cgroup "{\"cgroup-parent\": \"/a-b/c\"}"))))
  (is (nil? (#'admission/container-cgroup "{}")))
  (is (nil? (#'admission/container-cgroup nil)))
  (testing "page cache is no use, shared memory is"
    (is (= {:limit-bytes 100 :used-bytes 70}
           (#'admission/pool-memory "100\n" "90\n" "anon 50\nfile 30\nshmem 10\nfile_mapped 5\n"))))
  (testing "a limit of max is none; one that cannot be read is not taken for none"
    (is (= {:limit-bytes nil :used-bytes 90} (#'admission/pool-memory "max\n" "90\n" nil)))
    (is (= {:limit-bytes nil :used-bytes 90 :unread? true} (#'admission/pool-memory nil "90\n" nil)))
    (is (= {:limit-bytes 100 :used-bytes nil :unread? true} (#'admission/pool-memory "100\n" nil nil)))))
