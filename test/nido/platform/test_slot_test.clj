(ns nido.platform.test-slot-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.core :as core]
   [nido.platform.test-slot :as slot]))

;; Every test runs against a slot directory of its own, never the machine's (<machine directory>/test-slot/slot):
;; in-process through the module's seams, and in a process of its own through NIDO_TEST_SLOT_ROOT.

(def ^:private dir (atom nil))
(def ^:private env (atom {}))

(use-fixtures :each
  (fn [f]
    (let [d (fs/create-temp-dir {:prefix "nido-test-slot-test"})]
      (reset! dir d)
      (reset! env {})
      (try
        (with-redefs-fn {#'slot/*root*     (fn [] (io/file (str (fs/path d "slot"))))
                         #'slot/*log-root* (fn [] (io/file (str (fs/path d "log"))))
                         #'slot/*getenv*   (fn [k] (get @env k))
                         #'slot/*poll-ms*  20}
          f)
        (finally (fs/delete-tree d))))))

(defn- records [] (#'slot/read-records))

(defn- wait-until
  "Poll `f` until it answers truthy or `ms` passes; its last answer."
  [ms f]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) end)
            (Thread/sleep 20)
            (recur))))))

(defn- start
  "A start of `label` on a thread of its own: it records when it is admitted into `order` and holds
   the slot until `release` is delivered. The future answers the hold it ran under."
  [label order release & [lines]]
  (future
    (slot/with-slot {:worktree (str "/w/" label) :command (str "run " label)}
                    {:on-wait (fn [w] (when lines (swap! lines conj [label w])))}
                    (fn [hold]
                      (swap! order conj label)
                      @release
                      hold))))

(defn- waiting-count [] (count (filter #(= :waiting (:state %)) (records))))

(deftest one-holder-at-a-time-in-arrival-order
  (let [order (atom [])
        ra (promise) rb (promise) rc (promise)
        a (start "a" order ra)
        _ (is (wait-until 5000 #(= ["a"] @order)) "the first start takes the free slot at once")
        b (start "b" order rb)
        _ (is (wait-until 5000 #(= 1 (waiting-count))))
        c (start "c" order rc)
        _ (is (wait-until 5000 #(= 2 (waiting-count))))]
    (Thread/sleep 200)
    (is (= ["a"] @order) "nobody else holds while a does")
    (deliver ra true) @a
    (is (wait-until 5000 #(= ["a" "b"] @order)) "b, which arrived first, is admitted next")
    (Thread/sleep 200)
    (is (= ["a" "b"] @order) "c waits while b holds")
    (deliver rb true) @b
    (is (wait-until 5000 #(= ["a" "b" "c"] @order)))
    (deliver rc true) @c
    (is (= [] (records)) "every record is gone once its start ended")))

(deftest a-waiter-says-whom-it-waits-behind
  (let [order (atom []) lines (atom [])
        ra (promise) rb (promise)
        a (start "a" order ra lines)
        _ (wait-until 5000 #(= ["a"] @order))
        b (start "b" order rb lines)]
    (is (wait-until 5000 #(seq @lines)) "a waiter says so as soon as it waits")
    (let [[label w] (first @lines)]
      (is (= "b" label))
      (is (= 1 (:place w)))
      (is (= "/w/a" (:worktree (:ahead w))))
      (is (= "run a" (:command (:ahead w))))
      (is (= :holding (:state (:ahead w))))
      (let [line (#'slot/wait-line w)]
        (is (str/includes? line "worktree /w/a"))
        (is (str/includes? line "command run a"))
        (is (str/includes? line "place 1 in line"))))
    (Thread/sleep 200)
    (is (= 1 (count @lines)) "nothing more is said while whom it waits behind is unchanged")
    (with-redefs-fn {#'slot/*say-every-ms* 0}
      #(is (wait-until 5000 (fn [] (> (count @lines) 1))) "and it says it again once its interval passes"))
    (deliver ra true) (deliver rb true) @a @b))

(deftest a-start-under-a-live-hold-runs-at-once
  (let [order (atom []) ra (promise)
        a (start "a" order ra)
        _ (wait-until 5000 #(= ["a"] @order))
        hold (first (records))]
    (testing "a start whose environment names the live hold runs under it, writing nothing"
      (reset! env (slot/hold-env hold))
      (is (= (:id hold)
             (:id (deref (future (slot/with-slot {:worktree "/w/inner" :command "inner"} {}
                                                 (fn [h] (is (= 1 (count (records)))) h)))
                         2000 nil)))))
    (testing "a name that is not a live hold here is ignored: the start queues"
      (reset! env {"NIDO_TEST_SLOT_LEASE" "1-2-dead"})
      (let [ran (atom false)
            q   (future (slot/with-slot {:worktree "/w/q" :command "q"} {:on-wait (fn [_])}
                                        (fn [_] (reset! ran true))))]
        (is (wait-until 5000 #(= 1 (waiting-count))))
        (is (false? @ran))
        (deliver ra true) @a
        (is (wait-until 5000 #(deref ran)))
        @q))))

(deftest a-hold-is-this-process-s-own-only-when-it-took-it
  (let [own? #(slot/with-slot {:worktree "/w/a" :command "a"} {:on-wait (fn [_])} (fn [h] (slot/own? h)))]
    (is (true? (own?)) "it waited for it itself")
    (slot/with-slot {:worktree "/w/a" :command "a"} {}
                    (fn [h]
                      (reset! env (slot/hold-env h))
                      (is (false? (own?)) "it runs under the hold of the process that started it")))
    (is (true? (own?)) "the hold its environment names is gone, so it took one of its own")))

(deftest hold-env-and-isolated-env
  (let [order (atom []) ra (promise)
        a (start "a" order ra)
        _ (wait-until 5000 #(= ["a"] @order))
        hold (first (records))
        he   (slot/hold-env hold)]
    (is (= (:id hold) (get he "NIDO_TEST_SLOT_LEASE")))
    (is (= {"PATH" "/bin" "NIDO_TEST_SLOT_ROOT" "/m/test-slot"}
           (slot/isolated-env (merge {"PATH" "/bin"} he) "/m/test-slot"))
        "a suite child's environment names no hold and a slot of its own")
    (deliver ra true) @a))

;; ── In processes of their own ───────────────────────────────────────────────

(defn- proc-env
  "The environment of a process that acts at the slot this test made: not a suite child, so it is
   the runner's parent rather than a shard, and its machine directory is the test's."
  []
  (-> (into {} (System/getenv))
      (dissoc "NIDO_TEST_HOME" "NIDO_TEST_TIMINGS_OUT" "NIDO_TEST_SLOT_LEASE")
      (assoc "NIDO_TEST_SLOT_ROOT" (str (fs/path @dir "slot"))
             "NIDO_MACHINE" (str (fs/create-dirs (fs/path @dir "machine"))))))

(deftest a-holder-killed-mid-run-frees-the-slot
  ;; SIGKILL, so no cleanup of the holder's own runs: its record outlives it on disk, and the
  ;; lock its process held is all that ends.
  (let [root   (core/nido-source-dir)
        holder (p/process {:dir root :env (proc-env) :err :inherit}
                          "bb" "--classpath" (str (fs/path root "src") ":" (fs/path root "resources")) "-e"
                          (str "(require '[nido.platform.test-slot :as s])"
                               "(s/with-slot {:worktree \"/w/killed\" :command \"held\"} {}"
                               "  (fn [_] (println \"held\") (flush) (Thread/sleep 600000)))"))]
    (try
      (is (= "held" (str/trim (str (.readLine (io/reader (:out holder))))))
          "the holder took the slot")
      (let [order (atom []) rb (promise)
            b     (start "b" order rb)]
        (is (wait-until 5000 #(= 1 (waiting-count))) "the next start waits behind it")
        (Thread/sleep 200)
        (is (= [] @order))
        (p/shell "kill" "-KILL" (str (.pid ^Process (:proc holder))))
        (is (wait-until 10000 #(= ["b"] @order))
            "once its process is gone the next waiter is admitted, with no cleanup step")
        (is (not-any? #(= "/w/killed" (:worktree %)) (records)) "and the dead record is removed")
        (deliver rb true) @b)
      (finally (p/destroy-tree holder)))))

(deftest a-killed-holders-slot-stands-while-the-suite-it-started-runs
  (let [root   (core/nido-source-dir)
        holder (p/process {:dir root :env (proc-env) :err :inherit}
                          "bb" "--classpath" (str (fs/path root "src") ":" (fs/path root "resources")) "-e"
                          (str "(require '[nido.platform.test-slot :as s])"
                               "(s/with-slot {:worktree \"/w/killed\" :command \"held\"} {}"
                               "  (fn [h] (s/note-job! (s/hold-env h) \"nido-ctr-x\") (println \"held\") (flush) (Thread/sleep 600000)))"))
        reads  (atom (constantly true)) asked (atom #{})]
    (try
      (is (= "held" (str/trim (str (.readLine (io/reader (:out holder)))))))
      (let [admitted (promise)
            w (future (slot/with-slot {:worktree "/w/b" :command "run b"}
                                      {:on-wait (fn [_]) :may-run? (fn [id] (swap! asked conj id) (@reads id))}
                                      (fn [_] (deliver admitted true))))]
        (is (wait-until 5000 #(= 1 (waiting-count))))
        (p/shell "kill" "-KILL" (str (.pid ^Process (:proc holder))))
        (is (wait-until 5000 #(not (.isAlive ^Process (:proc holder)))))
        (reset! @#'slot/ran-at {})
        (is (= :waits (deref admitted 1500 :waits)) "its caller is gone and the suite is not")
        (is (= #{"nido-ctr-x"} @asked))
        (testing "a start inside that suite still runs under its hold"
          (reset! env (slot/hold-env (first (filter #(= "/w/killed" (:worktree %)) (records)))))
          (is (= "/w/killed" (slot/with-slot {:worktree "/w/in" :command "in"} {} :worktree)))
          (reset! env {}))
        (reset! reads (constantly false))
        (reset! @#'slot/ran-at {})
        (is (true? (deref admitted 5000 :waits)) "it ended, and the next is admitted")
        @w
        (is (= [] (filter #(str/includes? (fs/file-name %) ".job-") (fs/list-dir (fs/path @dir "slot"))))))
      (finally (p/destroy-tree holder)))))

(defn- dead-hold!
  "The hold `id` of a process that is gone, which noted a Job in Enclosure `enc`."
  [id enc]
  (fs/create-dirs (fs/path @dir "slot"))
  (spit (str (fs/path @dir "slot" (str id ".edn")))
        (pr-str {:id id :pid 1 :arrival 1 :worktree "/w/gone" :command "gone" :state :holding :since 1}))
  (spit (str (fs/path @dir "slot" (str id ".job-1"))) enc)
  (reset! @#'slot/ran-at {}))

(deftest a-start-whose-hold-is-over-takes-its-own-turn
  ;; the hold its environment names is of a process that is gone, and the Job started under it is over
  (dead-hold! "gone" "nido-ctr-x")
  (reset! env {"NIDO_TEST_SLOT_LEASE" "gone"})
  (is (= [false "/w/new"]
         (slot/with-slot {:worktree "/w/new" :command "new"} {:on-wait (fn [_]) :may-run? (constantly false)}
                         (fn [h] [(= "gone" (:id h)) (:worktree h)])))
      "it runs under no hold that is over")
  (testing "while that Job may still run, it runs under the hold"
    (dead-hold! "gone" "nido-ctr-x")
    (is (= "gone" (slot/with-slot {:worktree "/w/new" :command "new"} {:may-run? (constantly true)} :id)))))

(deftest a-hold-outlasts-its-work-while-a-job-started-under-it-runs
  (let [runs?    (atom true)
        opts     {:on-wait (fn [_]) :may-run? (fn [_] @runs?)}
        admitted (promise)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (slot/with-slot {:worktree "/w/a" :command "a"} opts
                                 (fn [h]
                                   (slot/note-job! (slot/hold-env h) "nido-ctr-y")
                                   (throw (ex-info "gave up on its Job" {}))))))
    (let [w (future (slot/with-slot {:worktree "/w/b" :command "b"} opts (fn [_] (deliver admitted true))))]
      (is (= :waits (deref admitted 700 :waits)) "the suite it started still runs")
      (reset! runs? false)
      (reset! @#'slot/ran-at {})
      (is (true? (deref admitted 5000 :waits)) "it is over, and the next is admitted")
      (deref w 5000 nil))
    (testing "one whose Jobs are over leaves nothing behind"
      (slot/with-slot {:worktree "/w/c" :command "c"} opts (fn [h] (slot/note-job! (slot/hold-env h) "nido-ctr-z")))
      (is (= ["gate.lock"] (mapv fs/file-name (fs/list-dir (fs/path @dir "slot"))))))))

(deftest a-hold-whose-lock-cannot-be-tested-stands
  (let [rec {:id "h" :pid 1 :arrival 1 :worktree "/w/h" :command "h" :state :holding :since 1}
        at  (fn [n] (fs/path @dir "slot" n))]
    ;; a lock file that cannot be opened: a directory of its name
    (fs/create-dirs (at "h.lock"))
    (spit (str (at "h.edn")) (pr-str rec))
    (is (= [rec] (records)) "read as held, never as let go")
    (is (fs/exists? (at "h.edn")))))

(deftest a-relative-slot-root-reaches-a-child-in-another-cwd
  ;; The holder names its slot relatively; its child starts in another directory, where the same
  ;; name would be another slot — one where the lease names no live hold, so the child would start
  ;; a hold of its own beside its parent's. hold-env hands it the slot as the holder resolved it,
  ;; so the child runs under the parent's hold.
  (let [root  (core/nido-source-dir)
        cp    (str (fs/path root "src") ":" (fs/path root "resources"))
        else  (str (fs/create-dirs (fs/path @dir "elsewhere")))
        inner (str (fs/path @dir "inner.clj"))
        outer (str (fs/path @dir "outer.clj"))]
    (spit inner (pr-str '(do (require '[nido.platform.test-slot :as s])
                             (s/with-slot {:worktree "/w/inner" :command "inner"} {}
                                          (fn [h] (println "inner ran under" (:id h)))))))
    (spit outer (pr-str `(do (require '[nido.platform.test-slot :as ~'s] '[babashka.process :as ~'p])
                             (~'s/with-slot {:worktree "/w/outer" :command "outer"} {}
                              (fn [~'h]
                                (let [~'c (~'p/process {:dir ~else :out :string :err :inherit
                                                        :env (merge (into {} (System/getenv)) (~'s/hold-env ~'h))}
                                           "bb" "--classpath" ~cp ~inner)
                                      ~'r (deref ~'c 30000 nil)]
                                  (if ~'r
                                    (print (str (:out ~'r) "outer held " (:id ~'h) "\n"))
                                    (do (println "inner waited") (~'p/destroy-tree ~'c)))))))))
    (let [r @(p/process {:dir (str @dir) :out :string :err :inherit
                         :env (assoc (proc-env) "NIDO_TEST_SLOT_ROOT" "slot")}
                        "bb" "--classpath" cp outer)]
      (is (= 0 (:exit r)))
      (let [[_ inner-id] (re-find #"inner ran under (\S+)" (:out r))
            [_ outer-id] (re-find #"outer held (\S+)" (:out r))]
        (is (some? outer-id) (:out r))
        (is (= outer-id inner-id) "the child ran at once under its parent's hold, in the same slot")))))
