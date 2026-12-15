(ns nido.platform.admission-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.admission :as admission]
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
       (testing "descended from the lease's container process"
         (#'admission/forget! "cg") (#'admission/forget! "en")
         (lease "pid" {:pid 4242 :start nil})
         (with-redefs-fn {#'admission/process-alive? (constantly true)}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (= "pid" (@#'admission/enclosing)))
             (is (= "pid" (@#'admission/nested-claim "pid")) "and the nesting it finds stands its check")
             (swap! reading assoc :processes [{:pid self :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/enclosing)) "outside it, it is nested in nothing"))))
       (#'admission/forget! "pid"))))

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
  (testing "it is admitted, costed at the Job Enclosure's cap"
    (let [l (admission/admit! :nope {})]
      (is (= (* 12 GiB) (:cost-bytes l)))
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
  (is (= "/tmp/nido-admission" (#'admission/root-for nil)))
  (is (= "/tmp/nido-admission" (#'admission/root-for "")))
  (is (= "/tmp/gate-of-its-own" (#'admission/root-for "/tmp/gate-of-its-own"))))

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
    (is (nil? (#'admission/declared-reading "/tmp/nido-admission" declared))
        "the machine-wide gate always reads the host: a variable never admits what it would hold")
    (is (nil? (#'admission/declared-reading "/tmp/../tmp/nido-admission" declared))
        "by whatever path names it")
    (is (nil? (#'admission/declared-reading "/tmp/NIDO-Admission/" declared))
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
      (with-redefs-fn {#'admission/*root* (fn [] (io/file "/tmp/nido-admission"))}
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

(deftest a-scope-waits-for-memory-holding-none-of-its-locks
  ;; A verb's locks are taken inside its scope; a start under them needs a lease the host cannot
  ;; give yet. The wait is the scope's, with the verb unwound — not the start's, under its locks.
  (swap! reading assoc :available-bytes 0)
  (let [locked (atom false) runs (atom 0) started (atom [])
        verb   (future
                 (admission/with-admission-scope
                  :light {}
                  (fn []
                    (swap! runs inc)
                    (reset! locked true)
                    (try (admission/admitted-start :light {} #(swap! started conj :light))
                         (finally (reset! locked false))))))]
    (is (wait-until #(= 1 (count (:waiters (admission/status))))) "the scope waits for its lease")
    (is (not @locked) "holding no lock of the verb's")
    (is (empty? @started) "and nothing started unleased")
    (swap! reading assoc :available-bytes (* 64 GiB))
    (is (settles? verb 2000))
    (is (= 2 @runs) "the verb runs again, under the lease")
    (is (= [:light] @started))
    (is (empty? (:leases (admission/status))) "released once the verb ends")))

(deftest a-scope-that-starts-nothing-takes-no-lease
  (swap! reading assoc :available-bytes 0)
  (is (= :done (admission/with-admission-scope :light {} (constantly :done)))))

(deftest a-scope-takes-every-lease-it-needs-before-its-first-run
  ;; A lease-first scope runs its verb once, every lease taken before it; a command of a kind the
  ;; scope holds runs under that lease instead of waiting for one under the verb's locks.
  (let [runs (atom 0) argv (atom nil)]
    (admission/with-admission-scope
     :light {:lease-first? true :with #{:heavy}}
     (fn []
       (swap! runs inc)
       (is (= 2 (count (:leases (admission/status)))) "both leases held before the verb runs")
       (admission/admitted-start :light {} (constantly nil))
       (reset! argv (admission/wrap-command :heavy ["true"]))))
    (is (= 1 @runs))
    (is (some #{":held"} @argv))
    (is (not (some #{":nested-in"} @argv)))
    (is (empty? (:leases (admission/status))) "released once the verb ends")))

(deftest a-scope-takes-a-kind-it-was-not-told-of-holding-nothing
  (let [runs (atom 0) locked (atom false) argv (atom nil)]
    (admission/with-admission-scope
     :light {}
     (fn []
       (swap! runs inc)
       (reset! locked true)
       (try
         (admission/admitted-start :light {} (constantly nil))
         (reset! argv (admission/wrap-command :heavy ["true"]))
         (finally (reset! locked false)))))
    (is (= 3 @runs) "run again once per lease it found it needed")
    (is (some #{":held"} @argv))))

(deftest a-signal-a-handler-swallowed-still-gets-its-lease
  ;; A catch between the start and its scope cannot leave the start undone: the scope was told.
  (let [runs (atom 0) started (atom 0)]
    (admission/with-admission-scope
     :light {}
     (fn []
       (swap! runs inc)
       (try (admission/admitted-start :light {} #(swap! started inc))
            (catch Exception _ :swallowed))))
    (is (= 2 @runs) "run again under the lease")
    (is (= 1 @started) "and the start it needed made")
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
           (admission/with-admission-scope :light {:lease-first? true :with #{:heavy}} (constantly :done)))))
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

(deftest work-that-outlives-its-scope-is-admitted-on-its-own
  ;; A future conveys the scope's binding and may run after the scope has ended — its leases
  ;; released, its locks let go. A start there takes a lease of its own: it neither signals the
  ;; dead scope nor runs under a lease already released.
  (testing "a scope that held the kind"
    (let [later (admission/with-admission-scope
                 :light {:lease-first? true}
                 #(bound-fn [] (admission/admitted-start :light {} (fn [] (count (:leases (admission/status)))))))]
      (is (empty? (:leases (admission/status))) "the scope's lease is released")
      (is (= 1 (later)) "the late start runs under a lease of its own")))
  (testing "a scope that held nothing"
    (let [later (admission/with-admission-scope :light {} #(bound-fn [] (admission/admitted-start :light {} (constantly :ran))))]
      (is (= :ran (later)) "not a signal to a scope that is gone"))))

(deftest work-on-another-thread-never-adopts-the-scope-it-was-started-in
  ;; A future started inside a live scope runs beside it: the scope may release its lease while
  ;; that work still starts, and a lock the work takes is not the scope's. It owns its own lease
  ;; for the start's whole duration, and a lock it takes opens a scope of its own before it.
  (testing "a start on another thread while the scope still holds its lease"
    (is (= 2 (admission/with-admission-scope
              :light {:lease-first? true}
              #(deref (future (admission/admitted-start :light {} (fn [] (count (:leases (admission/status)))))))))
        "the future's start holds a lease of its own beside the scope's"))
  (testing "a lock taken on another thread inside a scope that holds nothing"
    (let [lk (Object.)]
      (is (= :ran (admission/with-admission-scope
                   :light {}
                   #(deref (future (admission/with-admission-scope
                                    :light {}
                                    (fn [] (locking lk (admission/admitted-start :light {} (constantly :ran)))))))))
          "its own scope takes the lease, not the parent's: no signal reaches a scope on another thread"))))

(deftest a-start-on-another-thread-of-a-leased-process-is-nested-in-its-lease
  ;; Work on another thread owns no scope of the lease, but it runs inside the process the lease
  ;; holds: it draws on that lease and waits ahead of starts that are not nested.
  (let [outer (atom nil)
        inner (admission/admitted-start
               :light {}
               (fn []
                 (reset! outer (some :id (:leases (admission/status))))
                 (let [l @(future (admission/admit! :light {}))]
                   (try (some #(when (= (:id l) (:id %)) %) (:leases (admission/status)))
                        (finally (admission/release! l))))))]
    (is (= @outer (:nested-in inner)) "nested in the lease its process holds")))

(deftest a-pass-that-asked-for-a-lease-goes-no-further
  ;; A step that logs a failure and goes on — a `catch Exception` between the start and its scope —
  ;; never holds the request: the pass that asked does nothing after it, and runs once, leased.
  (let [after (atom 0)]
    (admission/with-admission-scope
     :light {}
     (fn []
       (try (admission/admitted-start :light {} (constantly nil))
            (catch Exception _ nil))
       (swap! after inc)))
    (is (= 1 @after) "the step after the request ran only in the leased pass")))

(deftest macos-memorystatus-is-read-on-the-gates-scales
  (testing "available is the kernel's free percentage of physical memory"
    (is (= {:available-bytes (quot (* 48 GiB 87) 100) :pressure 0.0 :load nil}
           (admission/darwin-reading (str (* 48 GiB) "\n87\n1\n")))))
  (testing "the load is the 1-minute figure of vm.loadavg"
    (is (= 12.13 (:load (admission/darwin-reading (str (* 48 GiB) "\n87\n1\n{ 12.13 15.02 25.84 }\n"))))))
  (testing "a warn or critical level is over any threshold; normal is none"
    (is (= 100.0 (:pressure (admission/darwin-reading (str (* 48 GiB) "\n20\n2\n")))))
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
           (is (= :ran (admission/admitted-start :heavy {} (constantly :ran))))
           (is (= :ran (admission/with-admission-scope :heavy {} (constantly :ran))))
           (is (= 1 (count (:leases (admission/status)))) "no second lease")
           (is (= :inside (admission/enter! :heavy {:owner {:kind :verb :id "nido:y"}}))
               "a verb that enters again finds itself inside")))
       (testing "it holds while the process lives, and nothing releases it"
         (is (= 1 (count (:leases (admission/status)))))))))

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
