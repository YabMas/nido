(ns nido.platform.admission-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.admission :as admission]
   [nido.platform.chat-relay :as relay]
   [nido.platform.enclosure]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.session.preview :as preview]))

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

(defn- host-root
  "The host's gate directory for the protocol this code declares."
  []
  (#'admission/host-root))

(def ^:private unversioned-root
  "The gate directory of code from before protocol versions were declared — written out, since that
   code is what holds it to this path."
  "/tmp/nido-admission")

(def ^:private version-1-root
  "The gate directory of code that declares version 1, written out for the same reason."
  "/tmp/nido-admission-v1")

(def ^:private root (atom nil))

(def ^:private ^:dynamic *elsewhere?*
  "True on a thread standing in for a start another process makes: every thread of this one is
   inside whatever lease it holds, so a start this test means as not nested runs with this set."
  false)

(def ^:private real-enclosing @#'admission/enclosing)
(def ^:private real-own-tag @#'admission/*own-tag*)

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
                         #'admission/*own-host*        (constantly nil)
                         #'admission/*cgroup-of*       (constantly nil)
                         #'admission/*read-pool*       (constantly {:limit-bytes nil :used-bytes nil})
                         #'admission/*terminal?*       (constantly false)
                         #'admission/enclosing         (fn [] (when-not *elsewhere?* (real-enclosing)))
                         #'admission/poll-ms           20}
          (fn [] (reset! @#'admission/entered nil) (f)))
        (finally
          (reset! @#'admission/entered nil)
          (doseq [id (keys @@#'admission/held)] (admission/release! {:id id}))
          (doseq [id (keys @@#'admission/locks)] (#'admission/drop-lock! id))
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

(defn- wait-until
  "Whether `pred` came to hold within `ms`, 5 s when not said."
  ([pred] (wait-until pred 5000))
  ([pred ms]
   (let [end (+ (System/currentTimeMillis) ms)]
     (loop []
       (cond (pred) true
             (> (System/currentTimeMillis) end) false
             :else (do (Thread/sleep 20) (recur)))))))

(deftest the-cost-table-refuses-an-entry-without-its-measurement
  (let [bad (fs/create-temp-file {:suffix ".edn"})]
    (spit (fs/file bad) (pr-str {:costs [{:kind :x :peak-bytes 10}]}))
    (with-redefs [clojure.java.io/resource (fn [_] (.toURL (fs/file bad)))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without a measurement"
                            (real-cost-table))))
    (fs/delete bad)))

(deftest the-checked-in-cost-table-measures-every-kind-nido-admits
  (let [table (real-cost-table)]
    (doseq [k [:fukan :session-start :agent-run :explorer]]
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
  ;; Its container is a wrapper process, 4242.
  (admission/contain! (admission/admit! :heavy {}) {:pid 4242})
  (swap! reading assoc
         :available-bytes (+ (* 8 GiB) headroom (* 2 GiB))
         ;; the wrapper already holds 6 GiB — and its child 1 GiB more — so the lease owes
         ;; 1 GiB, not 8: MemAvailable already reflects what they hold.
         :processes [{:pid 4242 :ppid 1 :rss-bytes (* 6 GiB)}
                     {:pid 4243 :ppid 4242 :rss-bytes (* 1 GiB)}])
  (let [second (admit-async :heavy)]
    (is (settles? second 2000) "admitted: 10 GiB + headroom available, 1 GiB owed")
    (admission/release! @second)))

(deftest a-start-whose-use-this-process-cannot-read-owes-its-whole-request
  ;; [admit-on-observed-headroom]: its memory is counted twice — in MemAvailable, and as owed —
  ;; which only ever holds a start back.
  (testing "a wrapper or verb of another container: its pids are not this one's"
    (let [procs [{:pid 100 :ppid 1 :rss-bytes (* 2 GiB)}]
          l     {:id "w" :state :admitted :request-bytes (* 3 GiB) :host "nido-c-cli" :container {:pid 100}}
          owed  (fn [host] (with-redefs-fn {#'admission/*own-host* (constantly host)}
                             #(get (#'admission/outstanding [l] procs) "w")))]
      (is (= GiB (owed "nido-c-cli")) "netted by a reader in its own container")
      (is (= (* 3 GiB) (owed "nido-c-brian-b1")) "owed whole by any other")))
  (testing "a Job's, to a reader that reaches no runtime"
    (let [asked (atom 0)]
      (with-redefs-fn {#'container/delegated? (constantly true)
                       #'launch/call!         (fn [& _] (swap! asked inc) {:exit 1 :out "" :err ""})}
        #(let [l (admission/contain! (admission/admit! :heavy {}) {:enclosure "nido-ctr-0123456789abcdef"})]
           (is (= (* 8 GiB) (get (#'admission/outstanding (#'admission/read-records) []) (:id l))))
           (is (zero? @asked)))))))

(deftest an-enclosure-lease-owes-its-request-less-its-memory-current
  (with-redefs-fn {#'admission/*read-container* (constantly {:live? true :used-bytes (* 7 GiB)})}
    (fn []
      (let [l (admission/contain! (admission/admit! :heavy {}) {:enclosure "nido-ctr-0123456789abcdef"})]
        (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom (* 1 GiB)))
        (let [second (admit-async :heavy)]
          (is (settles? second 2000) "admitted: 9 GiB + headroom available, 1 GiB owed")
          (admission/release! @second))
        (admission/release! l)))))

(defn- runtime-call
  "A bounded call standing in for the runtime: `docker top` answers one member, pid 100, of each
   container in `(live)`, and no such container for the rest; `docker stats` answers 1MiB;
   `docker ps`, the listing of every CI's containers, none. Counts each call in `calls`."
  [live calls]
  (fn [argv _]
    (swap! calls inc)
    (let [id (if (= "top" (second argv)) (nth argv 2) (last argv))]
      (cond
        (= "ps" (second argv)) {:exit 0 :err "" :out ""}
        (not ((live) id)) {:exit 1 :out "" :err (str "Error: No such container: " id)}
        (= "top" (second argv)) {:exit 0 :err "" :out "PID\n100\n"}
        (= "stats" (second argv)) {:exit 0 :err "" :out "1MiB / 8GiB|0.00%\n"}
        :else {:exit 1 :out "" :err "unexpected"}))))

(defn- job-cgroups
  "A tree of cgroups as the runtime's is mounted, holding one Job container of `mem` bytes and one
   process for each of `ids`; answers its root and what `docker ps` lists of them."
  [ids mem]
  (let [dir  (str (fs/create-temp-dir))
        full (into {} (map-indexed (fn [i id] [id (format "%064x" (inc i))])) ids)]
    (doseq [id ids :let [d (fs/path dir "nido-jobs.slice" (full id))]]
      (fs/create-dirs d)
      (spit (str (fs/path d "memory.current")) (str mem "\n"))
      (spit (str (fs/path d "memory.stat")) "anon 1\ninactive_file 0\nactive_file 0\n")
      (spit (str (fs/path d "cgroup.events")) "populated 1\nfrozen 0\n"))
    {:root dir :listing (apply str (map (fn [id] (str (full id) "\t" id "\n")) ids))}))

(deftest the-gate-reads-every-container-without-asking-the-runtime-of-each
  ;; Each ask reads every start's container. A look at any number of them costs the listings, never a
  ;; call for each: the live round's row 8 waited two seconds for every running Job, several times
  ;; over, before one was admitted.
  (let [ids   (mapv #(str "nido-ctr-0000000000000a0" %) (range 8))
        {cgroups :root :keys [listing]} (job-cgroups ids 1048576)
        calls (atom [])
        call  (fn [argv _]
                (swap! calls conj (second argv))
                (case (second argv)
                  "ps"    {:exit 0 :err "" :out (if (some #(str/includes? (str %) "nido.enclosure") argv) listing "")}
                  "top"   {:exit 0 :err "" :out "PID\n100\n"}
                  "stats" (do (Thread/sleep 2000) {:exit 0 :err "" :out "1MiB / 8GiB|0.00%\n"})
                  {:exit 1 :out "" :err "unexpected"}))]
    (try
      (with-redefs [nido.platform.launch/call! call
                    container/runtime?   (constantly true)
                    container/delegated? (constantly false)
                    nido.platform.host/runtime-cgroup-root cgroups]
        (let [leases  (mapv #(admission/contain! (admission/admit! :light {}) {:enclosure %}) ids)
              _       (reset! calls [])
              records (#'admission/read-records)]
          (is (= (set (map :id leases)) (set (map :id records))) "every one of them holds")
          (is (= #{1048576} (set (map #(get-in % [:nido.platform.admission/reading :used-bytes]) records)))
              "each read by what its own container uses")
          (is (= ["ps"] @calls) "one listing of every CI's containers, and no call of any one container")
          (let [t0 (System/nanoTime)
                l  (admission/try-admit! :light {:key "asked"})
                ms (quot (- (System/nanoTime) t0) 1000000)]
            (is (:id l) "admitted beside the eight")
            (is (< ms 1500) (str "with eight running Jobs, in " ms " ms: no Job's reading is waited for")))
          (is (= #{"ps"} (set @calls)))))
      (finally (fs/delete-tree cgroups)))))

(deftest a-description-is-read-before-the-listing-it-is-judged-by
  ;; A read without the gate's lock, under way while Enclosures start and are named on their leases:
  ;; as soon as it has asked the runtime once, the rest start. A description read before its
  ;; container was named, judged after, would be deleted though its work runs.
  (let [ls    (into {} (map (fn [_] (let [l (admission/admit! :light {})] [(:id l) l]))) (range 4))
        order (keep #(second (re-matches #"(.+)\.edn" (.getName ^java.io.File %))) (.listFiles (fs/file @root)))
        enc   (zipmap order (map #(str "nido-ctr-000000000000000" %) (range)))
        live  (atom #{}), rest-started? (atom true)
        name! (fn [id] (swap! live conj (enc id)) (admission/contain! (ls id) {:enclosure (enc id)}))
        inner (runtime-call (fn [] @live) (atom 0))
        call  (fn [argv opts]
                (let [r (inner argv opts)]
                  (when (compare-and-set! rest-started? false true)
                    (run! name! (rest order)))
                  r))]
    (with-redefs [nido.platform.launch/call! call]
      (name! (first order))
      (reset! rest-started? false)
      (#'admission/read-records)
      (is @rest-started? "the rest started while it read")
      (is (= (set (keys ls)) (set (map :id (#'admission/read-records)))) "no live lease was deleted"))))

(deftest a-start-whose-top-process-is-killed-holds-while-its-container-has-a-process
  ;; The surviving child: the process that took the lease is gone, a child lives on in its container.
  (let [kernel (atom {:live? true :used-bytes 0})
        l      (admission/admit! :heavy {})]
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (admission/contain! l {:enclosure "nido-ctr-0123456789abcdef"})
        (with-redefs-fn {#'admission/taker-state (constantly :free)}
          (fn []
            (is (= [(:id l)] (mapv :id (:leases (admission/status))))
                "held: its top process is gone, its container still has a process")
            (reset! kernel {:live? false})
            (is (empty? (:leases (admission/status))) "stale once the container is empty")
            (is (not (fs/exists? (fs/file @root (str (:id l) ".edn")))) "and its description deleted")))))))

(deftest an-unreadable-container-population-counts-as-held
  (with-redefs [nido.platform.launch/call! (fn [_ _] {:exit 1 :out "" :err "Cannot connect to the Docker daemon"})]
    (is (:live? (@#'admission/*read-container* {:enclosure "nido-ctr-0123456789abcdef"})))))

(deftest a-start-in-an-enclosure-nothing-here-made-is-held-by-its-taker-and-withdrawn
  ;; A child of nido's own suite, enclosed by the suite's driver in the suite's container: the core
  ;; that took its start has no driver for that id, and must not hold its capacity for ever.
  (let [enc  "nido-enc-job-0123456789abcdef"
        take! #(let [l (admission/try-admit! :heavy {:nest? false :key %})]
                 (admission/contain! l {:enclosure enc :awaiting? true})
                 l)]
    (with-redefs [nido.platform.enclosure/made-here? (constantly false)]
      (let [l (take! "home#ws/j8/0")]
        (is (= (:id l) (:id (admission/keyed "home#ws/j8/0"))) "held while its Job runs")
        (admission/release! l)
        (is (nil? (admission/keyed "home#ws/j8/0")) "withdrawn once its Job ended"))
      (take! "home#ws/j9/0")
      (with-redefs-fn {#'admission/taker-state (constantly :free)}
        #(is (nil? (admission/keyed "home#ws/j9/0")) "and gone with the core that took it")))))

;; ── a start's life is its lock [held-is-read-off-the-kernel] ─────────────────

(def ^:private taking
  "What a child process does once it runs, by mode: each prints `ready` when the gate holds what it
   took, and lives until it is ended — or, for :exit, until a line comes on its standard input."
  {:enter "(a/enter! :child {:owner {:kind :verb :id \"child\"} :cap-bytes 1024}) (ready) (read-line) (System/exit 0)"
   :spawn "(a/enter! :child {:owner {:kind :verb :id \"child\"} :cap-bytes 1024})
           (println \"left\" (.pid (:proc (p/process [\"sleep\" \"300\"])))) (ready) (read-line)"
   :exec  "(a/enter! :child {:owner {:kind :verb :id \"child\"} :cap-bytes 1024}) (ready) (p/exec [\"sleep\" \"300\"])"
   :wait  "(a/enter! :child {:owner {:kind :verb :id \"child\"} :cap-bytes 1024 :on-wait (fn [_] (ready))})"
   ;; a core: Jobs admitted under their keys, nested in nothing, their containers not to be read
   :core  "(alter-var-root #'a/*read-container* (constantly (fn [_] {:live? true :unread? true})))
           (let [take! #(a/try-admit! :child {:nest? false :key (str \"home#ws/\" % \"/0\") :cap-bytes 1024})]
             (take! \"admitted\")
             (a/contain! (take! \"running\") {:enclosure \"nido-ctr-00000000000000c1\" :awaiting? true})
             (a/contain! (take! \"client\") {:enclosure \"nido-ctr-00000000000000c2\" :awaiting? true}))
           (ready) (read-line)"})

(defn- child!
  "A real process of another container of the clutch (`nido-c-cli`, as it names itself), doing what
   `mode` says at this test's gate — never the machine's, which only a child of a running
   `bb nido:test` can leave — once it is ready: {:proc :left}, :left the pid it said it left
   running."
  [mode]
  (assert (@#'admission/in-test-run? (System/getenv "NIDO_TEST_HOME"))
          "run only inside a bb nido:test run: outside one the child would take the machine's gate")
  (let [out  (fs/create-temp-file {:prefix "nido-admission-child"})
        proc (babashka.process/process
              {:out (fs/file out) :err (fs/file out) :in :pipe :dir (str (fs/cwd))
               :env (assoc (into {} (System/getenv))
                           "NIDO_RUNTIME" "1" "HOSTNAME" "nido-c-cli"
                           "NIDO_ADMISSION_ROOT" (str @root)
                           "NIDO_ADMISSION_READING" (pr-str {:available-bytes (if (= :wait mode) 0 (* 64 GiB))
                                                             :pressure 0.0}))}
              "bb" "-e" (str "(require '[nido.platform.admission :as a] '[babashka.process :as p]) "
                             "(defn ready [] (println \"ready\") (flush)) " (taking mode)))
        said #(slurp (fs/file out))]
    (is (wait-until #(or (str/includes? (said) "ready") (not (.isAlive ^Process (:proc proc)))) 60000))
    (is (str/includes? (said) "ready") (said))
    (let [left (some->> (said) (re-find #"left (\d+)") second parse-long)]
      (fs/delete-if-exists out)
      {:proc proc :left left})))

(defn- end!
  "End child `c` as `how` says, and wait until it is gone."
  [{:keys [proc]} how]
  (let [^Process p (:proc proc)]
    (case how
      :exit (doto (.getOutputStream p) (.write (.getBytes "\n")) (.flush))
      :term (.destroy p)
      :kill (.destroyForcibly p))
    (is (.waitFor p 60 java.util.concurrent.TimeUnit/SECONDS) (str how))))

(defn- end-pid! [pid]
  (some-> pid java.lang.ProcessHandle/of (.orElse nil) .destroyForcibly))

(defn- reading-elsewhere
  "Run `f` as a reader in another container than the child's, any runtime command it makes counted
   in `calls` and unanswered."
  [calls f]
  (with-redefs-fn {#'admission/*own-host* (constantly "nido-c-brian-b1")
                   #'launch/call! (fn [& _] (swap! calls inc) {:timed-out true})}
    f))

(defn- gate-files [] (set (map (comp str fs/file-name) (fs/list-dir @root))))

(deftest a-start-holds-while-its-process-lives-and-no-longer
  (doseq [how [:exit :term :kill]]
    (testing (str how)
      (let [calls (atom 0)
            c     (child! :enter)]
        (try
          (reading-elsewhere calls
            (fn []
              (let [{:keys [leases untested]} (admission/status)]
                (is (= [["nido-c-cli" (.pid ^Process (:proc (:proc c)))]] (map (juxt :host :holder) leases)))
                (is (nil? untested) "its lock was tested"))
              (is (= 1 (count (:leases (admission/status)))) "and testing it took nothing from it")
              (end! c how)
              (is (= 3 (count (gate-files))) "nothing withdraws a description: gate.lock, it and its lock")
              (is (empty? (:leases (admission/status))) "gone at the first reading after its end")
              (is (= #{"gate.lock"} (gate-files)) "its description and its lock file deleted")
              (is (zero? @calls) "and no runtime was asked")))
          (finally (end-pid! (.pid ^Process (:proc (:proc c))))))))))

(deftest a-waiter-ended-by-a-signal-holds-back-nothing-behind-it
  (doseq [how [:term :kill]]
    (testing (str how)
      (let [calls (atom 0)
            c     (child! :wait)]
        (try
          (reading-elsewhere calls
            (fn []
              (is (= [(.pid ^Process (:proc (:proc c)))] (map :holder (:waiters (admission/status)))))
              (let [behind (admit-async :light)]
                (is (wait-until #(= 2 (count (:waiters (admission/status))))))
                (is (not (settles? behind 300)) "it fits, and waits its turn")
                (end! c how)
                (is (settles? behind 30000) "admitted once the one ahead is gone")
                (admission/release! @behind))
              (is (zero? @calls) "no runtime was asked")))
          (finally (end-pid! (.pid ^Process (:proc (:proc c))))))))))

(deftest a-process-s-lock-is-not-its-child-s
  ;; A wrapper killed with SIGKILL leaves its command running: the lease ends with the wrapper.
  (let [{:keys [left] :as c} (child! :spawn)]
    (try
      (is (= 1 (count (:leases (admission/status)))))
      (end! c :kill)
      (is (.isPresent (java.lang.ProcessHandle/of left)) "what it started lives on")
      (is (empty? (:leases (admission/status))))
      (finally (end-pid! left) (end-pid! (.pid ^Process (:proc (:proc c))))))))

(deftest a-process-that-becomes-another-program-keeps-its-lock
  (let [c   (child! :exec)
        pid (.pid ^Process (:proc (:proc c)))
        cmd #(some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .info .command (.orElse nil))]
    (try
      (is (wait-until #(str/ends-with? (str (cmd)) "sleep") 30000))
      (is (= [pid] (map :holder (:leases (admission/status)))) "the same process, still holding")
      (end! c :kill)
      (is (empty? (:leases (admission/status))))
      (finally (end-pid! pid)))))

(deftest a-core-that-starts-again-finds-the-leases-that-outlived-the-one-before
  (let [c    (child! :core)
        key* #(str "home#ws/" % "/0")
        file (fn [l] (fs/file @root (str (:id l) ".edn")))]
    (try
      (with-redefs-fn {#'admission/*own-host*       (constantly "nido-c-core")
                       #'admission/*read-container* (fn [e] {:live? (= "nido-ctr-00000000000000c1" (:enclosure e))})}
        (fn []
          (let [before (into {} (map (fn [n] [n (admission/keyed (key* n))])) ["admitted" "running" "client"])]
            (is (every? some? (vals before)) "all held while the core that took them runs")
            (end! c :kill)
            (testing "a Job admitted, its Attempt not recorded: its life was the old core's"
              (is (nil? (admission/keyed (key* "admitted"))))
              (let [again (admission/try-admit! :light {:nest? false :key (key* "admitted")})]
                (is (:id again) "admitted again by the new core, under its key")
                (is (not= (:id again) (:id (before "admitted"))))
                (is (= (:id again) (:id (admission/keyed (key* "admitted")))))))
            (testing "a Job whose Enclosure runs: held by it, and found under its key"
              (is (= (:id (before "running")) (:id (admission/keyed (key* "running"))))))
            (testing "a Job another process starts: held for the start grace, then taken over"
              (let [l (admission/keyed (key* "client"))]
                (is (= (:id (before "client")) (:id l)) "the lock is free, its start may still come")
                (admission/contain! l {:enclosure "nido-ctr-00000000000000c3" :awaiting? true})
                (let [d (edn/read-string (slurp (file l)))]
                  (is (= [(#'admission/self-pid) "nido-c-core"] ((juxt :holder :host) d)) "this core is its taker now")
                  (spit (file l) (pr-str (update d :awaited-at - (inc admission/await-start-grace-ms)))))
                (is (= (:id l) (:id (admission/keyed (key* "client")))) "held while this core lives")
                (admission/release! l)
                (is (nil? (admission/keyed (key* "client")))))))))
      (finally (end-pid! (.pid ^Process (:proc (:proc c))))))))

(deftest reading-the-gate-lets-go-of-none-of-this-process-s-locks
  ;; Closing any descriptor on a file drops every lock the process holds on it, so a reading that
  ;; opened this process's own lock files would end its starts for every other process.
  (let [l     (admission/admit! :light {:container (admission/wrapper-container! {:kind :verb :id "x"})})
        k     (admission/try-admit! :light {:nest? false :key "home#ws/own/0"})
        _     (dotimes [_ 3] (admission/status) (admission/allocation) (admission/keyed "home#ws/own/0"))
        r     (babashka.process/shell
               {:out :string :err :string :continue true :dir (str (fs/cwd))
                :env (assoc (into {} (System/getenv)) "NIDO_ADMISSION_ROOT" (str @root))}
               "bb" "-e" (str "(require '[nido.platform.admission :as a]) "
                              "(prn (mapv @#'a/taker-state " (pr-str [(:id l) (:id k)]) "))"))]
    (is (= "[:held :held]" (last (str/split-lines (str/trim (:out r))))) (str (:err r)))))

(deftest a-lock-that-cannot-be-tested-reads-as-held-and-is-named
  (let [l    (admission/admit! :light {})
        id   (:id l)
        lock (fs/file @root (str id ".lock"))]
    (#'admission/drop-lock! id)
    (testing "no lock file beside the description"
      (is (= [[id] [id]] ((juxt #(mapv :id (:leases %)) :untested) (admission/status)))))
    (testing "one that cannot be opened"
      (spit lock "")
      (fs/set-posix-file-permissions lock "---------")
      (if (.canRead lock)
        (println "nido.platform.admission-test: this user reads a mode-000 file; a lock that cannot be opened is skipped")
        (is (= [[id] [id]] ((juxt #(mapv :id (:leases %)) :untested) (admission/status)))))
      (fs/set-posix-file-permissions lock "rw-------"))
    (testing "one that can be, and is free"
      (is (= [[] nil] ((juxt :leases :untested) (admission/status))))
      (is (= #{"gate.lock"} (gate-files))))))

(deftest a-start-holds-its-lock-before-it-is-described
  (let [real  @#'admission/write-record!
        first-write (atom nil)]
    (with-redefs-fn {#'admission/write-record!
                     (fn [rec]
                       (compare-and-set! first-write nil (contains? @@#'admission/locks (:id rec)))
                       (real rec))}
      #(admission/release! (admission/admit! :light {})))
    (is (true? @first-write))))

(deftest a-start-that-ended-keeps-no-lock-open
  (with-redefs-fn {#'admission/*read-container* (constantly {:live? true})}
    (fn []
      (testing "released"
        (admission/release! (admission/admit! :light {}))
        (is (empty? @@#'admission/locks)))
      (testing "its Enclosure named: its life is the Enclosure's"
        (let [l (admission/contain! (admission/admit! :light {}) {:enclosure "nido-ctr-0123456789abcdef"})]
          (is (empty? @@#'admission/locks))
          (is (= [(:id l)] (mapv :id (:leases (admission/status)))) "and it holds")))
      (testing "its description deleted by another reader: let go at the next start"
        (admission/try-admit! :light {:nest? false :key "home#ws/swept/0"})
        (fs/delete (fs/file @root (str (first (keys @@#'admission/locks)) ".edn")))
        (let [l (admission/admit! :light {})]
          (is (= [(:id l)] (keys @@#'admission/locks))))))))

(deftest a-lease-that-names-its-enclosure-while-it-is-read-is-not-taken-for-gone
  ;; Read before it named its Enclosure, its lock tested after it let it go.
  (let [l    (admission/admit! :light {})
        real @#'admission/taker-state
        done (atom false)]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? true})
                     #'admission/taker-state
                     (fn [id]
                       (when (compare-and-set! done false true)
                         (admission/contain! l {:enclosure "nido-ctr-0123456789abcdef"})
                         (spit (fs/file @root (str id ".lock")) ""))
                       (real id))}
      #(do (is (= [(:id l)] (mapv :id (:leases (admission/status)))))
           (is (fs/exists? (fs/file @root (str (:id l) ".edn"))))))))

(deftest two-containers-never-take-one-id
  ;; The same pid, millisecond and count, as two containers can have them.
  (is (= 100 (count (set (repeatedly 100 #(do (reset! @#'admission/arrivals 0) (#'admission/new-id))))))
      "ids differ though the pid and the count are the same")
  (reset! @#'admission/arrivals 0)
  (let [id (#'admission/new-id)]
    (is (re-matches #"\d+-\d+-1-[0-9a-f]{16}" id))))

(deftest a-description-names-the-container-its-taker-runs-in
  (with-redefs-fn {#'admission/*own-host* (constantly "nido-c-core")}
    (fn []
      (let [l (admission/admit! :light {})]
        (is (= "nido-c-core" (:host (edn/read-string (slurp (fs/file @root (str (:id l) ".edn")))))))
        (is (= [(:id l)] (mapv :id (:leases (admission/status)))) "and its own container reads its pid")
        (admission/release! l)))))

(deftest a-dispatcher-s-lease-outlives-the-dispatcher-and-ends-with-its-enclosure
  ;; The stopped core: the process that took it is gone, its Job's Enclosure still has a process.
  (let [kernel (atom {:live? true :used-bytes 0 :members [5150]})
        l      (admission/try-admit! :heavy {:nest? false :key "home#ws/j1/0"})]
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (admission/contain! l {:enclosure "nido-jobs-job:ws/j1_0123.slice"})
        (with-redefs-fn {#'admission/taker-state (constantly :free)}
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
        enc    "nido-ctr-00000000000000d3"]
    (with-redefs-fn {#'admission/*read-container* (fn [_] @kernel)}
      (fn []
        (is (= l (admission/contain! l {:enclosure enc :awaiting? true}))
            "awaiting names no container: an empty Enclosure is yet to start")
        (is (= (:id l) (:id (admission/keyed "home#ws/j3/0"))) "held by its holder while it lives")
        (with-redefs-fn {#'admission/taker-state (constantly :free)}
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
        (admission/contain! l {:enclosure "nido-ctr-00000000000000d4" :awaiting? true})
        (with-redefs-fn {#'admission/taker-state (constantly :free)}
          (fn []
            (is (= (:id l) (:id (admission/keyed "home#ws/j4/0")))
                "its holder is gone, no process runs there yet: held while its start may still come")
            (spit file (pr-str (update (edn/read-string (slurp file)) :awaited-at
                                       - (inc admission/await-start-grace-ms))))
            (is (nil? (admission/keyed "home#ws/j4/0"))
                "past its start grace with no process run there: the Job is admitted again")))))))

(deftest a-lease-whose-work-ran-and-ended-before-its-enclosure-was-named-holds-nothing
  ;; [held-is-read-off-the-kernel]: the Attempt's process started and exited between the
  ;; dispatcher's probes, its Enclosure never seen with a process; its holder (the core) still lives.
  (let [l    (admission/try-admit! :heavy {:nest? false :key "home#ws/j8/0"})
        file (fs/file @root (str (:id l) ".edn"))
        enc  "nido-ctr-0123456789abcde8"]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? false})}
      (fn []
        (admission/contain! l {:enclosure enc :awaiting? true})
        (is (= (:id l) (:id (admission/keyed "home#ws/j8/0"))) "held while its process is yet to start")
        (admission/began! "nido-ctr-0123456789abcde9")
        (is (nil? (:began-at (edn/read-string (slurp file)))) "a start in another Enclosure leaves it as it is")
        (is (nil? (admission/began! enc)))
        (is (= (:id l) (:id (admission/keyed "home#ws/j8/0")))
            "held for the grace: its container may not list its process yet")
        (spit file (pr-str (update (edn/read-string (slurp file)) :began-at
                                   - (inc admission/await-start-grace-ms))))
        (is (nil? (admission/keyed "home#ws/j8/0"))
            "its Enclosure still empty past it: held no longer, though the core that took it lives")
        (is (nil? (admission/contain! l {:enclosure enc}))
            "and whoever would name its Enclosure is told so, rather than left to run it unleased")))))

(deftest every-kind-of-lease-has-a-named-end
  ;; [every-lease-kind-has-a-named-end]: every state a description can be in, as `parse-description`
  ;; lets it be written, reads as a kind the table names; none is held by a pid or a process group.
  (let [enc    {:enclosure "nido-ctr-0123456789abcdef"}
        kinds  (set (for [state     [:waiting :admitted]
                          container [nil {:pid 4242} enc {:enclosure "4242"}]
                          awaits    [nil enc {:enclosure "4242"}]
                          began-at  [nil 1]
                          asked-at  [nil 1]
                          pool      [nil "containers"]]
                      (#'admission/lease-kind {:state state :container container :awaits awaits :pool pool
                                               :began-at began-at :asked-at asked-at})))]
    (is (= kinds (set (keys admission/lease-ends))) "every kind is named, and no name is of none")
    (doseq [[k {:keys [held-by ends]}] admission/lease-ends]
      (testing (str k)
        (is (seq held-by))
        (is (every? #{:lock :enclosure :grace :job-end} held-by) "held by the kernel, a clock or its Job")
        (is (not (str/blank? ends)))
        (is (some held-by [:lock :enclosure :grace]) "never by a taker's withdrawal alone"))))
  (testing "a kind the table does not name holds nothing"
    (with-redefs [admission/lease-ends {}]
      (is (nil? (#'admission/reading-of {:id "x" :state :admitted :container {:pid 4242}} 0)))))
  (testing "a recorded process that lives keeps nothing: this process's own pid, its lock not held"
    (let [me  (.pid (java.lang.ProcessHandle/current))
          enc {:enclosure "nido-ctr-0123456789abcdef"}]
      (with-redefs-fn {#'admission/taker-state (constantly :free)
                       #'admission/*read-container* (constantly {:live? false})}
        #(doseq [rec [{:state :admitted :container {:pid me}}
                      {:state :admitted :holder me}
                      {:state :waiting :holder me}
                      {:state :admitted :holder me :awaits enc :awaited-at 0}
                      {:state :admitted :holder me :awaits enc :awaited-at 0 :began-at 0}
                      {:state :admitted :holder me :container enc}]]
           (is (nil? (#'admission/reading-of (assoc rec :id "x") (inc admission/await-start-grace-ms)))
               (pr-str (#'admission/lease-kind rec))))))))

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
        (admission/contain! l {:enclosure "nido-ctr-00000000000000d5" :awaiting? true})
        (admission/release! l)
        (is (nil? (admission/keyed "home#ws/j5/0")) "withdrawn: its awaited Enclosure has no process")))))

(deftest a-lease-that-holds-no-longer-refuses-to-await-an-enclosure
  (let [l (admission/try-admit! :heavy {:nest? false :key "home#ws/j6/0"})]
    (admission/release! l)
    (is (thrown? clojure.lang.ExceptionInfo
                 (admission/contain! l {:enclosure "nido-ctr-00000000000000d6" :awaiting? true}))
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
        (admission/contain! l {:enclosure "nido-ctr-00000000000000d7"})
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
        (with-redefs-fn {#'admission/taker-state (constantly :free)}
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
  ;; a heavy start runs, so the one held behind it waits on work that will end
  (let [first-in (admission/admit! :heavy {:class :unit})
        cost  (:cost-bytes first-in)
        _     (swap! reading assoc :available-bytes 0)
        big   (admit-async :heavy {:class :unit})
        _     (wait-until #(= 1 (count (:waiters (admission/status)))))
        small (admit-async :light {:class :unit})]
    (wait-until #(= 2 (count (:waiters (admission/status)))))
    ;; Enough for the light start, not the heavy one: the earlier heavy start holds its place.
    (swap! reading assoc :available-bytes (+ cost (* 2 GiB) headroom))
    (is (not (settles? small 300)) "a later start of the same class never jumps an earlier one")
    (swap! reading assoc :available-bytes (* 64 GiB))
    (is (settles? big 2000))
    (is (settles? small 2000))
    (run! admission/release! [first-in @big @small])))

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
  ;; caller must not pass it between the dispatcher's asks, while work that will end holds the room.
  (let [running (admission/admit! :heavy {})
        _ (swap! reading assoc :available-bytes (+ (* 9 GiB) headroom))
        r (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"})]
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
        (admission/release! @bg)))
    (admission/release! running)))

(deftest a-start-only-sessions-keep-out-holds-back-none-that-fits
  ;; 14 GiB free, no lease that will end: what holds the rest is what is up.
  (swap! reading assoc :available-bytes (+ (* 2 GiB) headroom) :total-bytes (* 40 GiB))
  (with-redefs-fn {#'admission/*read-sessions* (constantly ["p/one" "p/two"])}
    (fn []
      (let [head  (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"})
            [w]   (:waiters (admission/status))
            light (admission/try-admit! :light {:nest? false :class :background})]
        (is (contains? head :starved))
        (is (= ["p/one" "p/two"] (:sessions w)) "the status names what is in its way")
        (is (str/includes? (:why w) "a session has to be stopped"))
        (is (:id light) "a smaller start of a lower class goes past it")
        (is (= 1 (count (:waiters (admission/status)))) "and it keeps its place")
        (testing "a lease that did not say it is endless ends by itself, whatever it runs in"
          (is (false? (#'admission/endless? {:kind :agent-run :container {:pid 1 :tag "nido-ctr-session-0123456789abcdef-nido-b-session-x"}})))
          (is (true? (#'admission/endless? {:kind :agent-run :container {:pid 1} :endless true}))))
        (admission/release! light)
        (testing "a session stopped: it fits, and the order is strict again"
          (swap! reading assoc :available-bytes (+ (* 9 GiB) headroom))
          (is (contains? (admission/try-admit! :light {:nest? false :class :background}) :starved))
          (is (:id (doto (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"}) admission/release!)))))
      (testing "held behind work that will end, it holds back those behind it"
        (swap! reading assoc :available-bytes (* 64 GiB))
        (let [running (admission/admit! :heavy {})]
          (swap! reading assoc :available-bytes (+ (* 9 GiB) headroom))
          (is (contains? (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jr/0"}) :starved))
          (is (nil? (:sessions (first (:waiters (admission/status))))))
          (is (str/includes? (:starved (admission/try-admit! :light {:nest? false :class :background})) "behind heavy"))
          (admission/release! running))))))

(defn- a-chats-agent
  "The argv a chat's relay starts its agent with (`relay/agent!`), the agent a sleep."
  []
  (let [argv (atom nil)]
    (with-redefs [launch/start-tethered! (fn [a _] (reset! argv a) {:started true :pid 0})]
      (relay/agent! ["sleep" "60"] "NIDO_CHAT_KEY"))
    @argv))

(defn- a-preview
  "The argv a preview is started with, the dashboard it wraps a sleep."
  []
  (let [argv (atom nil)]
    (with-redefs-fn {#'preview/ended-why   (constantly nil)
                     #'launch/start-owned!   (fn [_ a & _] (reset! argv a) {:because "only its argv is wanted"})}
      #(try (#'preview/launch! ["p" "one"] (str (fs/cwd)) 1) (catch clojure.lang.ExceptionInfo _ nil)))
    (concat (take-while (complement #{"--"}) @argv) ["--" "sleep" "60"])))

(defn- from-bb
  "`argv` from the babashka it runs on, without the wrapper before it."
  [argv]
  (drop-while #(or (str/includes? % "=") (not= "bb" (fs/file-name %))) argv))

(deftest the-babashka-of-an-argv-is-found-by-its-name
  ;; a test run's own machine directory has a random name, one in 256 of them ending in bb
  (doseq [bb ["bb" "/opt/homebrew/bin/bb"]
          before ["NIDO_MACHINE=/tmp/nt-7972ba" "NIDO_MACHINE=/tmp/nt-7972bb" "X=/tmp/bb" "/tmp/nt-7972bb"]]
    (is (= [bb "-e" "x"] (from-bb ["env" before bb "-e" "x"])) before)))

(defn- with-an-open-lease
  "Call `f` while `argv`, a start as nido makes it, holds its lease at this test's gate: run by the
   real wrapper, in a process that names its container `host`."
  [argv host f]
  (let [out  (fs/create-temp-file {:prefix "nido-chat-lease"})
        proc (apply babashka.process/process
              {:out (fs/file out) :err (fs/file out) :in :pipe :dir (str (fs/cwd))
               :env (assoc (into {} (System/getenv))
                           "NIDO_RUNTIME" "1" "HOSTNAME" host
                           "NIDO_ADMISSION_ROOT" (str @root)
                           "NIDO_ADMISSION_READING" (pr-str {:available-bytes (* 64 GiB) :pressure 0.0}))}
              (from-bb argv))]
    (try
      (is (wait-until #(or (seq (:leases (admission/status))) (not (.isAlive ^Process (:proc proc)))) 60000))
      (is (= 1 (count (:leases (admission/status)))) (slurp (fs/file out)))
      (f)
      (finally
        (.destroy ^Process (:proc proc))
        (.waitFor ^Process (:proc proc))
        (fs/delete-if-exists out)))))

(deftest a-chat-or-a-preview-that-is-open-holds-back-no-start-behind-a-head-only-sessions-keep-out
  ;; round 12, I1; round 13, 1. Read as the core reads it: what holds the lease is a process of
  ;; another container.
  (assert (@#'admission/in-test-run? (System/getenv "NIDO_TEST_HOME")) "run only inside a bb nido:test run")
  (let [behind (fn []
                 (swap! reading assoc :available-bytes (+ (* 6 GiB) headroom) :total-bytes (* 40 GiB))
                 (let [head  (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"})
                       light (admission/try-admit! :light {:nest? false :class :background})]
                   (when (:id light) (admission/release! light))
                   [(:shut-out? head) (boolean (:id light)) (:starved light)]))]
    (with-redefs-fn {#'admission/*own-host*      (constantly "nido-c-core")
                     #'admission/*read-sessions* (constantly ["p/one"])}
      (fn []
        (doseq [[what argv host] [["a dashboard chat's" (a-chats-agent) "nido-c-chat-0123456789abcdef"]
                                  ["a session's own chat's" (a-chats-agent) "nido-c-p-s"]
                                  ["a session's preview's" (a-preview) "nido-ctr-0123456789abcdef"]]]
          (testing what
            (with-an-open-lease argv host
              #(do (is (= host (:host (first (:leases (admission/status))))) "the lease is that container's")
                   (is (= [true true nil] (behind)))))))
        (testing "none"
          (is (= [true true nil] (behind))))))))

(deftest a-head-is-not-called-shut-out-where-a-running-start-s-use-cannot-be-read
  ;; A Job that asked 1 GiB and uses 8, and a head its end would let in: 10 GiB free, 8 + 4 needed.
  (let [job  (admission/admit! :light {})
        _    (admission/contain! job {:enclosure "nido-ctr-00000000000000d8"})
        _    (swap! reading assoc :available-bytes (+ (* 7 GiB) headroom))
        ask  #(admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jp/0"})
        why  #(:why (first (:waiters (admission/status))))
        light #(admission/try-admit! :light {:nest? false :class :background})]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? true :members [1] :used-bytes (* 8 GiB)})}
      (fn []
        (is (contains? (ask) :starved))
        (is (not (str/includes? (why) "session")) "the core reads what the Job uses: its end is enough")
        (is (str/includes? (:starved (light)) "behind heavy"))))
    (with-redefs-fn {#'container/delegated? (constantly true)
                     #'admission/*read-sessions* (constantly ["p/one"])}
      (fn []
        (let [r (ask)]
          (is (contains? r :starved))
          (is (nil? (:shut-out? r))))
        (is (str/includes? (:starved (light)) "behind heavy") "a process that reaches no runtime lets none past it")
        (let [[w] (:waiters (admission/status))]
          (is (str/includes? (:why w) "not known"))
          (is (not (str/includes? (:why w) ": a session has to be stopped")))
          (is (nil? (:sessions w)) "nor names a session to stop"))))))

(deftest a-start-that-can-never-fit-is-refused-at-once
  (swap! reading assoc :total-bytes (+ (* 7 GiB) headroom))
  (let [r (admission/try-admit! :heavy {:nest? false :key "home#ws/jn/0"})]
    (is (string? (:never-fits r)))
    (is (= (:never-fits r) (:starved r)))
    (doseq [w ["heavy" "8192 MiB" "4096 MiB" "11264 MiB"]] (is (str/includes? (:never-fits r) w))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can never start here" (admission/admit! :heavy {})))
  (let [said (try (admission/enter! :heavy {:owner {:kind :verb :id "x"}}) (catch clojure.lang.ExceptionInfo e (ex-message e)))]
    (is (str/includes? (str said) "can never start here"))
    (is (not (str/includes? (str said) "could not be written")) "nor is it told that the gate failed"))
  (is (empty? (:waiters (admission/status))) "it leaves no place behind")
  (is (:id (doto (admission/try-admit! :light {:nest? false}) admission/release!)))
  (swap! reading dissoc :total-bytes)
  (is (:id (doto (admission/try-admit! :heavy {:nest? false}) admission/release!)) "a host that does not say refuses none"))

(deftest a-kind-no-one-measured-is-named-with-what-it-asks
  (reset! @#'admission/uncosted-said #{})
  (let [err (java.io.StringWriter.)
        l   (binding [*err* err]
              (admission/release! (admission/admit! :brand-new {:cap-bytes (* 12 GiB)}))
              (admission/admit! :brand-new {:cap-bytes (* 12 GiB)}))]
    (is (= 1 (count (re-seq #"no cost of kind brand-new is measured" (str err)))) "said once")
    (is (str/includes? (str err) "12288 MiB"))
    (is (true? (:uncosted (first (:leases (admission/status))))))
    (admission/release! l)
    (swap! reading assoc :available-bytes headroom)
    (is (str/includes? (:starved (admission/try-admit! :brand-new {:nest? false :cap-bytes (* 12 GiB)})) "no cost of kind brand-new is measured"))))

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
    ;; The outer start waits on its nested one, so what it has not used yet is not counted against
    ;; it; the nested one's own request is its own, never drawn from its parent's.
    (swap! reading assoc :available-bytes (dec GiB))
    (let [nested (admit-async :light {:nested-in (:id outer)})]
      (is (not (settles? nested 300)) "held until its own request fits")
      (swap! reading assoc :available-bytes GiB)
      (is (settles? nested 2000) "admitted once it does: no other nested start will give memory back")
      (testing "beside a nested start that runs, the next one keeps the headroom free"
        (let [other (admit-async :light {:nested-in (:id outer)})]
          (swap! reading assoc :available-bytes (+ (* 2 GiB) headroom -1))
          (is (not (settles? other 300)) "1 GiB owed by the one that runs, its own, and the headroom")
          (swap! reading assoc :available-bytes (+ (* 2 GiB) headroom))
          (is (settles? other 2000))
          (admission/release! @other)))
      (testing "a start not nested counts what every start owes, the outer one's too"
        (swap! reading assoc :available-bytes (+ (* 10 GiB) headroom -1))
        (let [plain (admit-async :light)]
          (is (not (settles? plain 300)) "8 GiB owed by the outer, 1 GiB by the nested, 1 GiB its own")
          (swap! reading assoc :available-bytes (+ (* 10 GiB) headroom))
          (is (settles? plain 2000))
          (admission/release! @plain)))
      (admission/release! @nested))
    (admission/release! outer)))

(deftest two-openers-each-waiting-on-a-nested-start-both-finish
  ;; [no-hold-and-wait]: each opener's 8 GiB, unspent while it waits, would hold the
  ;; other's nested start back for ever on a host with room for one start of theirs.
  (let [p1 (admission/admit! :heavy {:nest? false})
        p2 (admission/admit! :heavy {:nest? false})
        _  (swap! reading assoc :available-bytes (* 9 GiB))
        run (fn [p] (future (let [c (binding [*elsewhere?* true] (admission/admit! :heavy {:nested-in (:id p)}))]
                              (Thread/sleep 100)
                              (admission/release! c)
                              ;; its nested start done, the opener finishes its own work
                              (admission/release! p)
                              :done)))
        a  (run p1)
        b  (run p2)]
    (is (= [:done :done] [(deref a 10000 :stuck) (deref b 10000 :stuck)]))))

;; ── room given up [never-kills-to-make-room] ─────────────────────────────────

(defn- explorer!
  "An explorer's lease held for `ms`, its work in Enclosure `enc`."
  [enc ms]
  (let [l    (admission/contain! (admission/admit! :explorer {:nest? false :cap-bytes (* 2 GiB)}) {:enclosure enc})
        file (fs/file @root (str (:id l) ".edn"))]
    (spit file (pr-str (update (edn/read-string (slurp file)) :admitted-at - ms)))
    l))

(deftest an-explorer-s-room-is-wanted-only-by-a-waiter-it-would-let-in
  (let [e1 "nido-ctr-00000000000000e1" e2 "nido-ctr-00000000000000e2"
        long-held (* 2 admission/yield-after-ms)]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? true :used-bytes (* 1 GiB)})}
      (fn []
        (explorer! e1 long-held)
        (explorer! e2 0)
        (let [avail! (fn [gib] (swap! reading assoc :available-bytes (+ headroom (* gib GiB))))]
          ;; Each owes 1 GiB of its 2 and uses the other: ending one frees 2 GiB of the count.
          (avail! 7)
          (let [w (admit-async :heavy {:nest? false})]
            (is (wait-until #(= 1 (count (:waiters (admission/status))))))
            (is (not (settles? w 200)) "5 GiB free of what is owed, 8 wanted")
            (is (not (admission/room-wanted? e1)) "ending it would not let the waiter in: it stays")
            (avail! 9)
            (is (wait-until #(admission/room-wanted? e1)) "7 GiB free: ending it lets the waiter in")
            (is (not (admission/room-wanted? e2)) "one just started is let finish its start")
            (avail! 10)
            (is (settles? w 2000))
            (is (not (admission/room-wanted? e1)) "admitted, it wants nothing")
            (admission/release! @w)))))))

(deftest of-several-explorers-only-the-fewest-that-let-a-waiter-in-are-wanted
  ;; Two small ones, the oldest, and two large: the large two are enough, the small two are not needed.
  (let [encs (mapv #(str "nido-ctr-00000000000000" %) ["b1" "b2" "c1" "c2"])
        size {"nido-ctr-00000000000000b1" 1 "nido-ctr-00000000000000b2" 1
              "nido-ctr-00000000000000c1" 3 "nido-ctr-00000000000000c2" 3}]
    (with-redefs-fn {#'admission/*read-container* (fn [{:keys [enclosure]}] {:live? true :used-bytes (* (size enclosure) GiB)})}
      (fn []
        (doseq [e encs]
          (let [l    (admission/contain! (admission/admit! :explorer {:nest? false :cap-bytes (* (size e) GiB)}) {:enclosure e})
                file (fs/file @root (str (:id l) ".edn"))]
            (spit file (pr-str (update (edn/read-string (slurp file)) :admitted-at - (* 2 admission/yield-after-ms))))))
        ;; 2 GiB free beside the headroom, 8 wanted: 6 to be given up
        (swap! reading assoc :available-bytes (+ headroom (* 2 GiB)))
        (let [w (admit-async :heavy {:nest? false})]
          (is (wait-until #(some admission/room-wanted? encs)))
          (is (= [false false true true] (mapv admission/room-wanted? encs)))
          (swap! reading assoc :available-bytes (+ headroom (* 8 GiB)))
          (is (settles? w 2000))
          (admission/release! @w))))))

(deftest an-explorer-never-wants-another-s-room
  ;; Two dashboards on one machine: the second's explorer waits, it does not end the first's.
  (let [e1 "nido-ctr-00000000000000e1"]
    (with-redefs-fn {#'admission/*read-container* (constantly {:live? true :used-bytes GiB})}
      (fn []
        (explorer! e1 (* 2 admission/yield-after-ms))
        (swap! reading assoc :available-bytes (+ headroom (* 2 GiB)))
        (let [w (admit-async :explorer {:nest? false :cap-bytes (* 2 GiB)})]
          (is (wait-until #(= 1 (count (:waiters (admission/status))))))
          (is (not (settles? w 200)))
          (is (not (admission/room-wanted? e1)))
          (swap! reading assoc :available-bytes (+ headroom (* 3 GiB)))
          (is (settles? w 2000))
          (admission/release! @w))))))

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
      (spit (fs/file root (str id ".lock")) "")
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

(deftest a-nesting-claimed-under-another-container-s-lease-is-shown-or-refused
  (fs/create-dirs @root)
  (let [id   "7-7-7"
        rec! #(#'admission/write-record! (merge {:id id :state :admitted :kind :light :request-bytes GiB
                                                 :holder (#'admission/self-pid) :arrival 1 :host "nido-c-elsewhere"} %))
        claim (fn [redefs rec]
                (with-redefs-fn (merge {#'admission/*own-host*       (constantly "nido-c-here")
                                        #'admission/*read-container* (constantly {:live? true :members [1]})
                                        #'admission/taker-state      (constantly :held)}
                                       redefs)
                  #(do (rec! rec) (#'admission/nested-claim id))))]
    (is (nil? (claim {} {})) "its id alone shows nothing, though the holder's pid is one of this container's")
    (is (nil? (claim {} {:container {:enclosure "nido-ctr-00000000000000d9"}})))
    (is (= id (claim {#'admission/*own-tag* (constantly "nido-ctr-00000000000000d9")}
                     {:container {:enclosure "nido-ctr-00000000000000d9"}}))
        "this process runs in the lease's Enclosure")
    (is (= id (claim {#'admission/*inherited-lease* (constantly id)} {})) "it was started under the lease")
    (testing "where the host gives no process table, the claim is still shown or refused"
      (swap! reading dissoc :processes)
      (is (= id (claim {} {:host "nido-c-here"})) "taken by this very process")
      (let [other (babashka.process/process ["sleep" "60"])]
        (is (nil? (claim {} {:host "nido-c-here" :holder (.pid ^Process (:proc other))})) "not by a process of it that is no ancestor")
        (babashka.process/destroy-tree other)))
    (#'admission/forget! id)))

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
       (testing "carrying the Enclosure tag its Job's container gives every process in it"
         (lease "en" {:enclosure "nido-ctr-0123456789abcdef"})
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-0123456789abcdef")}
           (fn [] (is (= "en" (@#'admission/enclosing)))))
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-fedcba9876543210")}
           (fn [] (is (nil? (@#'admission/enclosing)) "another Job's container contains nothing of it")))
         (#'admission/forget! "en"))
       (testing "descended from the lease's container process, in its cgroup"
         (lease "pid" {:pid 4242 :start nil})
         (with-redefs-fn {#'admission/*cgroup-of*    (fn [pid] (when (= 4242 pid) "/"))
                          #'admission/*own-cgroup*   (constantly "/")}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (= "pid" (@#'admission/enclosing)))
             (is (= "pid" (@#'admission/nested-claim "pid")) "and the nesting it finds stands its check")
             (swap! reading assoc :processes [{:pid self :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/enclosing)) "outside it, it is nested in nothing"))))
       (testing "descended from it, but started in an Enclosure of its own: outside it"
         (with-redefs-fn {#'admission/*cgroup-of*    (fn [pid] (when (= 4242 pid) "/"))
                          #'admission/*own-cgroup*   (constantly "/")
                          #'admission/*own-tag*      (constantly "nido-ctr-fedcba9876543210")}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/containing (#'admission/read-records))))
             (with-redefs-fn {#'admission/*inherited-lease* (constantly "pid")}
               (fn [] (is (nil? (@#'admission/containing (#'admission/read-records)))
                          "whatever its environment names"))))))
       (testing "a process of another container: only its environment places it"
         (fs/create-dirs @root)
         (#'admission/write-record! {:id "pid" :state :admitted :kind :light :request-bytes GiB
                                     :holder 999998 :class :background :arrival 1 :host "nido-c-intake"
                                     :nested-in nil :container {:pid 4242 :start nil}})
         (with-redefs-fn {#'admission/*own-host*   (constantly "nido-c-core")
                          #'admission/*cgroup-of*  (constantly "/")
                          #'admission/*own-cgroup* (constantly "/")}
           (fn []
             (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
             (is (nil? (@#'admission/containing (#'admission/read-records))) "a pid of its is not one of ours")
             (with-redefs-fn {#'admission/*inherited-lease* (constantly "pid")}
               (fn [] (is (= "pid" (@#'admission/containing (#'admission/read-records)))))))))
       (#'admission/forget! "pid"))))

(deftest a-helper-of-an-attempt-whose-enclosure-is-only-awaited-is-inside-it
  ;; [nested-work-runs-on-its-allocation]: a Job's Attempt runs in the Enclosure its lease awaits
  ;; before the core names it the lease's container — what it starts then is inside it all the same.
  (with-redefs-fn {#'admission/*read-container* (fn [c] (cond-> {:live? true}
                                                          (:enclosure c) (assoc :members [999999])))}
    #(do
       (fs/create-dirs @root)
       (#'admission/write-record! {:id "att" :state :admitted :kind :light :request-bytes GiB
                                   :holder 999998 :class :unit :arrival 1 :nested-in nil
                                   :awaits {:enclosure "nido-ctr-0123456789abcdef"}
                                   :awaited-at (System/currentTimeMillis)})
       (testing "carrying its tag"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-0123456789abcdef")}
           (fn [] (is (= "att" (admission/allocation))))))
       (testing "and it is never entered again"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-0123456789abcdef")
                          #'admission/*own-allocation!* (fn [_] (throw (ex-info "entered again" {})))}
           (fn [] (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "t"}}))))))
       (#'admission/forget! "att"))))

(deftest a-wrappers-descendant-is-inside-it-unless-started-in-another-enclosure
  ;; A wrapper's descendant shares its cgroup — every process of a container reads one — and is
  ;; inside its allocation, untagged or carrying the tag the wrapper ran under; one carrying
  ;; another Enclosure's tag (a background boot's) is not.
  (with-redefs-fn {#'admission/*own-cgroup* (constantly "/")
                   #'admission/*cgroup-of*  (constantly "/")}
    #(let [self (.pid (java.lang.ProcessHandle/current))]
       (fs/create-dirs @root)
       (#'admission/write-record! {:id "wrap" :state :admitted :kind :light :request-bytes GiB
                                   :holder 999998 :class :background :arrival 1 :nested-in nil
                                   :container {:pid 4242 :start nil :tag "nido-ctr-self-boot"}})
       (swap! reading assoc :processes [{:pid self :ppid 4242 :rss-bytes 0} {:pid 4242 :ppid 1 :rss-bytes 0}])
       (is (= "wrap" (admission/allocation)) "untagged")
       (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-self-boot")}
         (fn [] (is (= "wrap" (admission/allocation)) "tagged as its wrapper ran")))
       (with-redefs-fn {#'admission/*own-tag* (constantly "nido-boot-0123456789abcdef")}
         (fn [] (is (nil? (admission/allocation)) "a background boot, tagged for itself, is outside it")))
       (#'admission/forget! "wrap"))))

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

(deftest the-records-are-one-set-for-the-machine-whatever-nido-home-a-process-runs-under
  ;; A root keyed by NIDO_HOME would be a gate of that home's alone, admitting without the leases
  ;; of every process under another. Only NIDO_ADMISSION_ROOT moves it.
  (let [machine (host-root)]
    (is (= (str (nido.platform.clutch/machine-dir) "/admission/gate-v2") machine)
        "under the machine directory, on the home volume — never a host's /tmp, which no other
         container shares")
    (is (= machine (#'admission/root-for nil true)))
    (is (= machine (#'admission/root-for "" true)))
    (is (= "/tmp/gate-of-its-own" (#'admission/root-for "/tmp/gate-of-its-own" true)))
    (is (= machine (#'admission/root-for "/tmp/gate-of-its-own" false))
        "outside a test run the variable moves nothing: every start decides under the machine's lock")))

(deftest each-gate-protocol-has-a-directory-of-its-own-and-none-the-unversioned-one
  (let [dirs (map #'admission/gate-dir (range 1 100))]
    (is (= (host-root) (#'admission/gate-dir @#'admission/gate-protocol)) "the host's gate is the declared version's")
    (is (= version-1-root (first dirs)) "version 1's is where its code keeps it")
    (is (apply distinct? dirs))
    (is (not-any? #{unversioned-root} dirs))
    (is (not-any? #(str/starts-with? % (str unversioned-root "/")) dirs) "nor one inside it")))

(deftest every-gate-the-host-has-had-is-read-as-the-host-s
  (is (#'admission/host-gate? (host-root)))
  (is (#'admission/host-gate? version-1-root) "code of an earlier version may still decide there")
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
    (is (= {:available-bytes (* 2 GiB) :pressure 0.0 :processes nil :load 0.0 :total-bytes nil
            :cores (.availableProcessors (Runtime/getRuntime))}
           (#'admission/declared-reading "/tmp/gate-of-its-own" declared))
        "no load declared is none, and the cores are this host's")
    (is (= {:load 3.5 :cores 4}
           (select-keys (#'admission/declared-reading "/tmp/gate-of-its-own"
                                                      (pr-str {:available-bytes 1 :pressure 0 :load 3.5 :cores 4}))
                        [:load :cores])))
    (let [machine (host-root)]
      (is (nil? (#'admission/declared-reading machine declared))
          "the machine-wide gate always reads the host: a variable never admits what it would hold")
      (doseq [earlier [unversioned-root version-1-root]]
        (is (nil? (#'admission/declared-reading earlier declared)) "nor does one older code uses"))
      (is (nil? (#'admission/declared-reading (str machine "/../" (fs/file-name machine)) declared))
          "by whatever path names it")
      (is (nil? (#'admission/declared-reading (str/upper-case machine) declared))
          "in whatever case, even before the machine's directory exists"))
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
      (with-redefs-fn {#'admission/*root* (fn [] (io/file (host-root)))}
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

(deftest a-process-descended-from-an-entered-verb-is-its-helper
  ;; [nested-work-runs-on-its-allocation]: an entered verb's allocation holds what it starts in its
  ;; container however it started it — untagged, or carrying the tag the verb ran under — and
  ;; nothing started in another Enclosure.
  (with-redefs-fn {#'admission/*own-cgroup*   (constantly "/")
                   #'admission/*cgroup-of*    (constantly "/")}
    #(let [self   (.pid (java.lang.ProcessHandle/current))
           parent (.pid ^java.lang.ProcessHandle (.get (.parent (java.lang.ProcessHandle/current))))]
       (fs/create-dirs @root)
       (swap! reading assoc :processes [{:pid self :ppid parent :rss-bytes 0} {:pid parent :ppid 1 :rss-bytes 0}])
       (#'admission/write-record! {:id "verb" :state :admitted :kind :light :request-bytes GiB
                                   :holder parent :class :background :arrival 1 :nested-in nil
                                   :container {:pid parent :start nil :tag "nido-ctr-self-boot"}})
       (testing "an untagged descendant is inside it"
         (is (= "verb" (admission/allocation))))
       (testing "one carrying the tag the verb ran under is inside it"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-self-boot")}
           (fn [] (is (= "verb" (admission/allocation))))))
       (testing "one carrying another Enclosure's is not"
         (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-0123456789abcdef")}
           (fn [] (is (nil? (admission/allocation))))))
       (#'admission/forget! "verb"))))

(deftest a-verb-run-beneath-one-docker-exec-started-is-inside-it
  ;; What `docker exec` runs carries no tag; the launcher tags what that process starts with the
  ;; container's own Enclosure. Both read the one tag, so the inner verb never waits for the outer.
  (let [self   (.pid (java.lang.ProcessHandle/current))
        parent (.pid ^java.lang.ProcessHandle (.get (.parent (java.lang.ProcessHandle/current))))
        tag    (with-redefs-fn {#'admission/enclosure-tag (constantly nil)
                                 #'container/runtime?      (constantly true)}
                 #(real-own-tag))]
    (is (= (container/self-id) tag))
    (with-redefs-fn {#'admission/*own-cgroup* (constantly "/")
                     #'admission/*cgroup-of*  (constantly "/")
                     #'admission/*own-tag*    (constantly (container/self-id))}
      #(do (fs/create-dirs @root)
           (swap! reading assoc :processes [{:pid self :ppid parent :rss-bytes 0} {:pid parent :ppid 1 :rss-bytes 0}])
           (#'admission/write-record! {:id "outer" :state :admitted :kind :nido-verb :request-bytes GiB
                                       :holder parent :class :background :arrival 1 :nested-in nil
                                       :container {:pid parent :start nil :tag tag}})
           (is (= :inside (admission/enter! :nido-verb {:owner {:kind :verb :id "inner"}})))
           (testing "a verb exec'd into the same container, beneath no holder, carries the same tag and waits"
             (swap! reading assoc :processes [{:pid self :ppid 1 :rss-bytes 0} {:pid parent :ppid 1 :rss-bytes 0}]
                    :available-bytes (long (* 0.1 GiB)))
             (is (nil? (admission/allocation)))
             (let [waits (promise)
                   e     (future (admission/enter! :light {:owner {:kind :verb :id "beside"} :on-wait (fn [w] (deliver waits w))}))]
               (is (string? (deref waits 5000 nil)) "it is held")
               (is (not (realized? e)))
               (swap! reading assoc :available-bytes (* 64 GiB))
               (is (= :admitted (deref e 5000 :still-waiting)))))
           (#'admission/forget! "outer")))))

(deftest a-wrapper-admits-on-an-allocation-of-its-own
  ;; `nido:admission:run`: its start is an allocation of its own — the wrapper — so the helpers
  ;; that find themselves inside it run on it.
  (let [made (atom nil)]
    (with-redefs-fn {#'admission/*own-allocation!* (fn [owner] (reset! made owner) (self-container))}
      #(do (is (= (self-container) (admission/wrapper-container! {:kind :verb :id "nido:admission:run"})))
           (is (= {:kind :verb :id "nido:admission:run"} @made) "made for the wrapper")))
    (testing "the allocation is the process itself, with the tag it was started under"
      (with-redefs-fn {#'admission/*own-tag* (constantly "nido-ctr-0123456789abcdef")}
        #(is (= {:pid (:pid (self-container)) :tag "nido-ctr-0123456789abcdef"}
                (dissoc (#'admission/*own-allocation!* {:kind :verb :id "x"}) :start)))))))

(deftest a-chat-wrapper-stays-in-its-session-s-enclosure
  ;; [session-enclosure] [nested-work-runs-on-its-allocation]: a wrapper started inside a :session
  ;; Enclosure — a Session's chat — is held where it runs, in its Session's container, neither moved
  ;; nor re-tagged, uncapped as that container is, so the Session's down ends it.
  (let [chat "nido-enc-session-0123456789abcdef"]
    (with-redefs-fn {#'launch/inherited-enclosure (constantly chat)
                     #'admission/*own-tag*        (constantly chat)}
      #(let [c (admission/wrapper-container! {:kind :verb :id "nido:admission:run"})]
         (is (= chat (:tag c)) "its container names the Session's Enclosure it runs in")
         (is (= (.pid (java.lang.ProcessHandle/current)) (:pid c)) "itself")
         (is (not (contains? c :marker)) "no marker of a new Enclosure")
         (is (not (contains? c :enclosure)) "no Enclosure made for it")
         (is (= {:env {"NIDO_ENCLOSURE" chat}} (#'launch/placement))
             "its bounded calls stay in the Session's Enclosure")))))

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
  (let [job-enc  "nido-ctr-0123456789abcdef"
        free-enc "nido-ctr-fedcba9876543210"
        ses-enc  "nido-ctr-self-nido-c-brian-s"
        records  [{:id "l1" :state :admitted :holder 1 :arrival 1 :container {:enclosure job-enc}}
                  {:id "w1" :state :waiting :holder 70 :arrival 2}]
        procs    [{:pid 1 :ppid 0 :command "/sbin/docker-init -- bb nido:intake:run"}
                  {:pid 10 :ppid 1 :command "bb --config /opt/nido/src/bb.edn nido:intake:run"}
                  ;; a turn inside its Job's admitted allocation
                  {:pid 20 :ppid 10 :command "claude -p hello" :tag job-enc}
                  ;; its child, whose environment ps does not show: its parent's tag places it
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
                  ;; an agent run a service started tagged for another Enclosure: no allocation
                  {:pid 60 :ppid 10 :command "claude -p session" :tag ses-enc}
                  ;; a tool call whose arguments name an agent, and an agent whose prompt names a
                  ;; service: read by their program, not their arguments
                  {:pid 61 :ppid 10 :command "rg claude src"}
                  {:pid 62 :ppid 10 :command "claude -p Please investigate nido:ui today"}
                  {:pid 63 :ppid 10 :command "node /usr/local/bin/codex exec go"}
                  {:pid 64 :ppid 10 :command "java -cp x clojure.main -m fukan.cli check"}
                  ;; the chats `nido work` hands a terminal to, begun and resumed
                  {:pid 65 :ppid 10 :command "claude --dangerously-skip-permissions --session-id 0f-1 --name x"}
                  {:pid 66 :ppid 10 :command "claude --resume 0f-1 --dangerously-skip-permissions"}
                  {:pid 67 :ppid 10 :command "codex --cd /wt --sandbox workspace-write"}
                  ;; a start still waiting at the gate
                  {:pid 70 :ppid 10 :command "bb nido:test"}
                  ;; something nobody of nido started
                  {:pid 90 :ppid 1 :command "claude -p mine"}]
        c (#'admission/census-of records procs #{"nido:review:loop" "nido:test"} #{job-enc free-enc}
                                 (constantly nil))]
    (is (= [{:enclosure free-enc}] (:jobs-slice c))
        "a running Job container no admitted start names, and not one its lease holds")
    (is (= #{30 50 60 62 63 64 65 66 67} (set (map :pid (:started-by-services c))))
        "an agent run, a fukan reading and a heavy verb a service started outside every
         allocation; not a tool call, a light verb, a start waiting at the gate, or what no
         service started")
    (is (= {30 :agent-run 50 :nido-verb 60 :agent-run 62 :agent-run 63 :agent-run 64 :fukan
            65 :agent-run 66 :agent-run 67 :agent-run}
           (into {} (map (juxt :pid :kind)) (:started-by-services c))))
    (is (every? #(= :intake (:service %)) (:started-by-services c)))))

(deftest the-census-counts-a-chats-agent-and-a-job-its-lease-awaits
  (let [job-enc  "nido-ctr-0123456789abcdef"
        await-enc "nido-ctr-00000000000000aa"
        free-enc "nido-ctr-fedcba9876543210"
        records  [{:id "l1" :state :admitted :holder 1 :arrival 1 :container {:enclosure job-enc}}
                  {:id "l2" :state :admitted :holder 1 :arrival 1 :awaits {:enclosure await-enc}}]
        procs    [{:pid 1 :ppid 0 :command "/sbin/docker-init -- bb nido:ui"}
                  {:pid 10 :ppid 1 :command "bb --config x/bb.edn nido:ui"}
                  ;; a chat's agent the dashboard started outside every allocation, as npx starts it
                  {:pid 20 :ppid 10 :command "npm exec @agentclientprotocol/claude-agent-acp@0.107.0"}
                  {:pid 21 :ppid 10 :command "npx -y @agentclientprotocol/claude-agent-acp@0.107.0"}
                  {:pid 22 :ppid 21 :command "node /nido/user/.npm/_npx/x/node_modules/.bin/claude-agent-acp"}
                  ;; a tool call whose arguments name the adapter
                  {:pid 23 :ppid 10 :command "rg claude-agent-acp src"}]
        c (#'admission/census-of records procs #{} #{job-enc await-enc free-enc} (constantly "/"))]
    (is (= [{:enclosure free-enc}] (:jobs-slice c))
        "a Job its lease only awaits is held as one it names")
    (is (= #{21 22} (set (map :pid (:started-by-services c))))
        "the ACP adapter a chat's agent runs as, through npx and as its script")
    (is (every? #(= :agent-run (:kind %)) (:started-by-services c)))))

;; [bypass-is-closed-unadmitted-reading]: a waiter's pid was looked for among this container's processes
;; whatever container it waits in, so it hid an agent here that had the same number
(deftest the-census-leaves-out-only-a-waiter-of-its-own-container
  (let [procs [{:pid 10 :ppid 1 :command "bb --config x/bb.edn nido:intake:run"}
               {:pid 70 :ppid 10 :command "claude -p stray"}]
        w     {:id "w" :state :waiting :holder 70 :arrival 1}
        seen  (fn [own rec]
                (with-redefs-fn {#'admission/*own-host* (constantly own)}
                  #(map :pid (:started-by-services (#'admission/census-of [rec] procs #{} #{} (constantly nil))))))]
    (is (= [70] (seen "nido-c-intake" (assoc w :host "nido-c-core"))) "one that waits in another container hides nothing here")
    (is (= [] (seen "nido-c-intake" (assoc w :host "nido-c-intake"))) "one that waits here is no bypass")
    (is (= [70] (seen "nido-c-intake" w)) "one that names no container is not known to wait here, so it hides nothing")
    (is (= [] (seen nil w)) "outside the runtime every process shares one table")
    (is (= [70] (seen nil (assoc w :host "nido-c-core"))) "but no container's")))

(deftest the-census-reads-a-preview-s-container-as-the-one-its-lease-runs-in
  ;; what a preview's wrapper writes in the Job container it is started in: its own process, and the
  ;; Enclosure that carries it
  (let [own "nido-ctr-0123456789abcdef" free "nido-ctr-fedcba9876543210"
        rec {:id "p1" :kind :preview :state :admitted :holder 7 :arrival 1 :host "c0ffee"
             :container {:pid 7 :start 5 :tag own}}
        seen (fn [r] (map :enclosure (:jobs-slice (#'admission/census-of [r] [] #{} #{own free} (constantly nil)))))]
    (is (= [free] (seen rec)))
    (is (= [free] (seen (assoc rec :state :waiting))) "nor is one that waits at the gate around it")
    (is (= [own free] (seen (assoc rec :pool "containers"))) "a reservation covers nothing")))

(deftest the-readings-bench-enters-admission
  (is (contains? (#'admission/heavy-verbs) "nido:bench:readings")
      "its guard replaces the verb's own process with a JVM test, so the verb is admitted before
       it starts one [bypass-is-closed]"))

(deftest a-verb-that-replaces-its-process-runs-beneath-its-allocation
  (let [argv @(requiring-resolve 'tasks.nido-admission/beneath-argv)]
    (is (= ["nido:bench:readings" "run" ":home" "/c"]
           (drop 3 (argv "nido:bench:readings" ["run" ":home" "/c"] "a1" nil)))
        "the process that became the allocation stays it: the verb runs again beneath it")
    (is (some? (argv "nido:bench:readings" nil "a1" "another"))
        "a lease the environment names that is not its allocation's is not one it runs beneath")
    (is (nil? (argv "nido:bench:readings" ["run"] "a1" "a1"))
        "beneath its allocation already, the verb replaces its own process"))
  (is (= 'nido-admission/replacing
         (first (get-in (edn/read-string {:default (fn [_ v] v)} (slurp "bb.edn"))
                        [:tasks 'nido:bench:readings :task])))
      "the readings bench, which execs its JVM, goes through it"))

(defn- with-census
  "Run `f` with the census of `procs` and the running `jobs` taken as in container `host` (nil: a
   host outside the runtime), appended under this test's directory."
  [host procs jobs f]
  (with-redefs-fn {#'admission/*own-host*              (constantly host)
                   #'admission/clutch-name             (constantly "c")
                   #'admission/*read-census-processes* (constantly procs)
                   #'admission/*read-live-jobs*        (constantly jobs)
                   #'admission/*census-root*           (constantly (fs/file @root "census"))}
    f))

(deftest a-census-says-what-it-looked-at
  (let [procs [{:pid 1 :ppid 0 :command "java -cp x clojure.main -m nido.core.release run /opt/nido/src"}
               {:pid 2 :ppid 1 :command "claude -p x"}]]
    (testing "in a container: its clutch and the services whose processes run there"
      (with-census "nido-c-core" procs #{}
        #(let [line (admission/census! 1000)]
           (is (= {:clutch "c" :host "nido-c-core" :services [:core] :jobs-slice []}
                  (select-keys line [:clutch :host :services :jobs-slice])))
           (is (= [[2 :core]] (map (juxt :pid :service) (:started-by-services line))))
           (is (= [line] (admission/censuses 0 2000)) "appended, and read back"))))
    (testing "the Jobs could not be listed: it says nothing of them, and keeps the rest"
      (with-census "nido-c-core" procs nil
        #(let [line (admission/census! 3000)]
           (is (not (contains? line :jobs-slice)))
           (is (= 1 (count (:started-by-services line)))))))
    (testing "on a host whose processes all share one table it looked at everything"
      (with-census nil procs #{}
        #(is (not-any? (admission/census! 5000) [:clutch :host :services]))))
    (testing "the processes could not be read: nothing is appended"
      (with-census "nido-c-core" nil #{}
        #(do (is (nil? (admission/census! 7000)))
             (is (empty? (admission/censuses 6000 8000))))))))

(deftest a-service-s-own-census-is-taken-in-the-runtime-alone
  (let [taken (promise)]
    (with-redefs-fn {#'admission/*own-host* (constantly nil)
                     #'admission/census!    (fn [now] (deliver taken now))}
      #(is (nil? (admission/watch-census!)) "outside the runtime the intake host's sees every process"))
    (is (not (realized? taken)))
    (with-redefs-fn {#'admission/*own-host* (constantly "nido-c-core")
                     #'admission/census!    (fn [now] (deliver taken now))}
      #(let [t (admission/watch-census!)]
         (is (int? (deref taken 10000 nil)) "one at once")
         (.interrupt ^Thread t)))))

;; ── standing aside [no-hold-and-wait] ────────────────────────────────────────

(defn- standing-aside
  "Stand the allocation `lease` aside until `:done` is delivered; answers {:resume :done :over}."
  [lease]
  (let [resume (promise) done (promise) up (promise)
        over   (future (with-redefs [admission/allocation (constantly (:id lease))]
                         (admission/stand-aside (fn [r] (deliver resume r) (deliver up true) @done :value))))]
    @up
    {:resume @resume :done done :over over}))

(deftest a-start-that-stands-aside-holds-back-no-memory-and-no-cpu
  ;; What a landing that waits for the test slot reserved would keep the suite that holds the slot
  ;; from starting, on a machine with room for one of them.
  (let [landing @(admit-async :heavy {:cpu 100})
        _       (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom) :load 0.0 :cores 2)
        suite   (admit-async :heavy {:cpu 400})]
    (is (not (settles? suite 300)) "what the landing owes holds it")
    (let [{:keys [done over]} (standing-aside landing)]
      (is (settles? suite 2000) "admitted while the landing stands aside")
      (is (= 1 (count (filter #(str/ends-with? (str %) ".aside") (fs/list-dir @root)))))
      (admission/release! @suite)
      (deliver done true)
      (is (= :value (deref over 2000 :stuck)) "it answers what f does")
      (is (empty? (filter #(str/ends-with? (str %) ".aside") (fs/list-dir @root))) "and leaves no mark"))
    (admission/release! landing)))

(def ^:private ^:dynamic *mine*
  "The allocation the running thread's start holds, as a process reads its own."
  nil)

(deftest three-preparations-and-a-landing-all-end-on-a-runtime-of-23-5-gib
  ;; Each asks for its 12 GiB cap and then only waits for the check or the suite it opens, 8 GiB: two
  ;; of them holding what they asked for would leave no room for a third, nor for the landing's suite.
  (swap! reading assoc :available-bytes (long (* 23.5 GiB)))
  (let [step      {:kind :step :peak-bytes (* 12 GiB)
                   :measured {:at "2026-12-25T00:00:00Z" :host "test" :samples 1 :bench "test"}}
        waiting   (atom 0)
        nested!   (fn [lease f]
                    (let [l (binding [*elsewhere?* true] (admission/admit! :heavy {:nested-in (:id lease)}))]
                      (try (f) (finally (admission/release! l)))))
        run       (fn [landing?]
                    (future
                      (let [lease (binding [*elsewhere?* true] (admission/admit! :step {}))]
                        (binding [*mine* (:id lease)]
                          (try
                            (admission/stand-aside
                             (fn [resume]
                               (swap! waiting inc)
                               ;; none opens anything until all four stand aside together
                               (when-not (wait-until #(= 4 @waiting) 10000)
                                 (throw (ex-info (str "only " @waiting " of the four started") {})))
                               (when landing? (binding [*elsewhere?* true] (resume)))
                               (nested! lease #(Thread/sleep 100))))
                            :done
                            (catch Throwable e (ex-message e))
                            (finally (admission/release! lease)))))))]
    (with-redefs-fn {#'admission/*read-cost-table* (constantly (assoc costs :step step))
                     #'admission/allocation        (fn [] *mine*)}
      #(is (= [:done :done :done :done]
              (mapv (fn [f] (deref f 30000 :stuck)) (mapv run [false false false true])))))
    (is (= 0 (get-in (admission/status) [:cpu :reserved])))))

(deftest a-start-that-stood-aside-owes-again-once-it-resumes
  (let [landing @(admit-async :heavy {:cpu 100})
        {:keys [resume done over]} (standing-aside landing)]
    (is (= 0 (get-in (admission/status) [:cpu :reserved])))
    (resume)
    (is (= 100 (get-in (admission/status) [:cpu :reserved])))
    (deliver done true)
    (deref over 2000 nil)
    (admission/release! landing)))

(deftest a-start-whose-room-was-taken-while-it-stood-aside-is-admitted-again-before-it-owes
  (let [reserved #(get-in (admission/status) [:cpu :reserved])
        _        (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom) :cores 2)
        turn     @(admit-async :light {:cpu 0})
        landing  @(admit-async :light {:cpu 100 :nested-in (:id turn)})
        {:keys [resume done over]} (standing-aside landing)
        ;; the room of both, and the CPU, is another start's before the slot is had
        other    @(admit-async :heavy {:cpu 100})
        back     (future (binding [*elsewhere?* true] (resume)))]
    (is (wait-until #(= 1 (count (:waiters (admission/status))))) "it asks again, in line")
    (is (not (settles? back 300)))
    (is (= 100 (reserved)) "and owes nothing while it waits: the budget holds the other start alone")
    (testing "a start that arrived after it does not pass it"
      (let [later (admit-async :light {:cpu 100})]
        (is (wait-until #(= 2 (count (:waiters (admission/status))))))
        (admission/release! other)
        (is (settles? back 5000) "it finishes once the room is free")
        (is (not (settles? later 300)))
        (is (= 100 (reserved)) "what it owes is counted once")
        (deliver done true)
        (is (= :value (deref over 2000 :stuck)))
        (admission/release! landing)
        (admission/release! turn)
        (is (settles? later 5000))
        (admission/release! @later)))
    (is (empty? (filter #(str/ends-with? % ".edn") (gate-files))) "nothing it asked with is left")))

(deftest a-start-that-owes-only-cpu-is-admitted-again-in-its-place
  ;; Its process uses more than it asked for, so it owes no memory; the CPU is another start's.
  (let [_       (swap! reading assoc :cores 2)
        landing (admission/contain! @(admit-async :light {:cpu 100 :class :person}) {:pid (#'admission/self-pid)})
        _       (swap! reading assoc :processes [{:pid (#'admission/self-pid) :ppid 1 :rss-bytes (* 2 GiB)}])
        {:keys [resume done over]} (standing-aside landing)
        other   @(admit-async :light {:cpu 100})
        back    (future (binding [*elsewhere?* true] (resume)))]
    (is (wait-until #(= 1 (count (:waiters (admission/status))))) "it waits in line, as a start every reader takes")
    (is (empty? (:unparsed (admission/status))))
    (let [later (admit-async :light {:cpu 100 :class :background})]
      (is (wait-until #(= 2 (count (:waiters (admission/status))))))
      (is (= [:person :background] (mapv :class (:waiters (admission/status)))))
      (admission/release! other)
      (is (settles? back 5000))
      (is (not (settles? later 300)) "a later start of a lower class does not pass it")
      (deliver done true)
      (deref over 2000 nil)
      (#'admission/forget! (:id landing))
      (is (settles? later 5000))
      (admission/release! @later))))

(deftest a-start-that-gives-up-waiting-to-be-admitted-again-leaves-nothing
  (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom))
  (let [landing @(admit-async :light {})
        {:keys [resume done over]} (standing-aside landing)
        other   @(admit-async :heavy {})
        t       (Thread. #(try (resume) (catch InterruptedException _ nil)))]
    (.start t)
    (is (wait-until #(= 1 (count (:waiters (admission/status))))))
    (.interrupt t)
    (.join t 5000)
    (is (empty? (:waiters (admission/status))))
    (deliver done true)
    (deref over 2000 nil)
    (admission/release! other)
    (admission/release! landing)))

(deftest what-a-start-that-stands-aside-is-nested-in-stands-aside-with-it
  (let [turn    @(admit-async :light {:cpu 200})
        landing @(admit-async :light {:cpu 100 :nested-in (:id turn)})
        {:keys [done over]} (standing-aside landing)]
    (is (= 0 (get-in (admission/status) [:cpu :reserved])))
    (deliver done true)
    (deref over 2000 nil)
    (is (= 200 (get-in (admission/status) [:cpu :reserved])))
    (admission/release! landing)
    (admission/release! turn)))

(deftest a-mark-its-maker-left-by-dying-counts-for-nothing
  (let [landing @(admit-async :light {:cpu 100})
        mark    (fs/file @root (str (:id landing) "~gone.aside"))]
    (spit mark "")
    (is (= 100 (get-in (admission/status) [:cpu :reserved])))
    (is (not (fs/exists? mark)) "and a reader deletes it")
    (admission/release! landing)))

(deftest what-a-killed-start-left-is-swept-and-a-kept-place-is-not
  (admission/release! (admission/admit! :light {}))
  (spit (fs/file @root "9-9-9-dead.lock") "")
  (spit (fs/file @root "9-9-9-dead.edn.tmp") "{:id")
  (let [l (admission/admit! :light {})]
    (is (= #{"gate.lock" (str (:id l) ".edn") (str (:id l) ".lock")} (gate-files))
        "a lock file nothing holds and a half-written description, beside none, go at the next start")
    (admission/release! l))
  (testing "a stale place taken up again before its reader deletes it keeps its files"
    (swap! reading assoc :available-bytes 0)
    (admission/try-admit! :heavy {:nest? false :class :person :key "home#ws/jt/0"})
    (let [id   (:id (first (filter #(= "home#ws/jt/0" (:key %)) (#'admission/read-records))))
          file (fs/file @root (str id ".edn"))
          text (slurp file)]
      (#'admission/forget-stale! id ".edn" (str text " "))
      (is (fs/exists? file) "it says something else than what was read stale")
      (is (fs/exists? (fs/file @root (str id ".lock"))))
      (#'admission/forget-stale! id ".edn" text)
      (is (not (fs/exists? file))))))

(deftest a-job-that-declares-its-memory-is-refused-where-it-can-never-fit
  ;; decision 28: 20 GiB declared, the headroom, and 2 GiB the clutch's always-on containers take
  (let [line  (+ (* 22 GiB) headroom)
        MiB   (* 1024 1024)
        ask   #(admission/try-admit! :light {:nest? false :key "home#ws/ci/0" :request-bytes (* 20 GiB)})]
    (with-redefs-fn {#'admission/*read-standing* (constantly (* 2 GiB))}
      (fn []
        (testing "a runtime one MiB too small: at once, with every figure and the way out, and no place kept"
          (swap! reading assoc :total-bytes (- line MiB) :available-bytes (- line MiB (* 2 GiB)))
          (let [r (ask)]
            (doseq [w ["20480 MiB" "4096 MiB" "2048 MiB" "26624 MiB" "26623 MiB" "Give the runtime more memory"]]
              (is (str/includes? (str (:never-fits r)) w))))
          (is (empty? (:waiters (admission/status)))))
        (testing "one that just holds it: admitted where it is free, and waiting, not refused, where it is not"
          (swap! reading assoc :total-bytes line :available-bytes (- line (* 2 GiB)))
          (is (:id (doto (ask) admission/release!)))
          (swap! reading update :available-bytes - MiB)
          (let [r (ask)]
            (is (string? (:starved r)))
            (is (nil? (:never-fits r)))))
        (testing "what waited is refused once it can no longer fit: it never waits for ever"
          (with-redefs-fn {#'admission/*read-standing* (constantly (* 3 GiB))}
            #(is (string? (:never-fits (ask))))))))))

(deftest what-fits-now-is-never-called-impossible
  ;; round 12, I2: 40 GiB, 36 free, 29 asked — 33 with the headroom — and 8 the clutch's containers read as.
  (swap! reading assoc :total-bytes (* 40 GiB) :available-bytes (* 36 GiB))
  (with-redefs-fn {#'admission/*read-standing* (constantly (* 8 GiB))}
    (fn []
      (let [ask #(admission/try-admit! :light {:nest? false :key "home#ws/ci/0" :request-bytes (* 29 GiB)})]
        (is (:id (doto (ask) admission/release!)))
        (swap! reading assoc :available-bytes (* 32 GiB))
        (is (str/includes? (str (:never-fits (ask))) "Run it again") "one that does not is, with the way out")))))

(deftest a-start-nested-in-another-that-fits-beside-it-is-never-called-impossible
  ;; round 13, 2: 23.5 GiB, 17 free, the clutch's containers read as 4, and a parent waiting on it
  (swap! reading assoc :total-bytes (quot (* 47 GiB) 2) :available-bytes (* 17 GiB))
  (with-redefs-fn {#'admission/*read-standing* (constantly (* 4 GiB))}
    (fn []
      (let [parent (admission/admit! :light {})
            r      (admission/try-admit! :light {:nested-in (:id parent) :key "home#ws/ci/0" :request-bytes (* 16 GiB)})]
        (is (nil? (:never-fits r)) (pr-str r))
        (is (:id r) "its parent waits on it, and the headroom is not asked twice")
        (when (:id r) (admission/release! r))
        (admission/release! parent))
      (testing "nor is what its opener still owes held against it, as the gate leaves it out"
        ;; round 14, 3
        (let [parent (admission/admit! :light {:request-bytes (* 8 GiB)})
              r      (admission/try-admit! :light {:nested-in (:id parent) :key "home#ws/ci/1" :request-bytes (* 16 GiB)})]
          (is (:id r) (pr-str r))
          (when (:id r) (admission/release! r))
          (admission/release! parent))))))

(deftest how-many-parts-are-told-is-bounded-by-the-clutchs-own-containers
  (let [told (fn [standing free]
               (swap! reading assoc :total-bytes (* 40 GiB) :available-bytes free)
               (with-redefs-fn {#'admission/*read-standing* (constantly standing)}
                 #(admission/at-once {:bytes (* 5 GiB) :cap (* 10 GiB)})))]
    (is (= 6 (:count (told 0 nil))) "36 GiB hold one of 10 and five of 5")
    (is (= 4 (:count (told (* 8 GiB) nil))))
    (is (str/includes? (:line (told (* 8 GiB) nil)) "8.0 GiB the clutch's own containers take"))
    (testing "what is told is asked for and, at the same readings, never refused as impossible"
      (doseq [standing (map #(* % GiB) [0 3 8 20]) free (map #(* % GiB) [15 20 26 33 40])
              :let [{n :count b :bytes} (told standing free)]
              :when (< 1 n)]
        (with-redefs-fn {#'admission/*read-standing* (constantly standing)}
          #(let [r (admission/try-admit! :light {:nest? false :key "home#ws/ci/0" :request-bytes b})]
             (is (:id r) (pr-str n standing free r))
             (when (:id r) (admission/release! r))))))))

(deftest only-a-job-that-declares-its-memory-is-charged-for-it
  (with-redefs-fn {#'admission/*read-standing* (fn [] (throw (ex-info "read for a start that declares none" {})))}
    (fn []
      (swap! reading assoc :total-bytes (+ (* 8 GiB) headroom) :available-bytes (+ (* 8 GiB) headroom))
      (doseq [[kind opts bytes] [[:heavy {} (* 8 GiB)]                      ; its kind's measured peak
                                 [:light {:cap-bytes (* 12 GiB)} (* 1 GiB)] ; a suite's: its cap is not its charge
                                 [:unmeasured {:cap-bytes (* 6 GiB)} (* 6 GiB)]]]
        (let [l (admission/try-admit! kind (merge {:nest? false} opts))]
          (is (= bytes (some #(when (= (:id l) (:id %)) (:cost-bytes %)) (:leases (admission/status)))) (str kind))
          (admission/release! l))))))

(deftest a-ci-job-that-ends-gives-back-all-it-was-charged
  (let [ask   #(admission/try-admit! :light {:nest? false :request-bytes %})
        live  (atom #{})]
    (with-redefs-fn {#'admission/*read-standing*  (constantly 0)
                     #'admission/*read-container* (fn [c] (if (@live (:enclosure c))
                                                            {:live? true :members [1] :used-bytes (* 5 GiB)}
                                                            {:live? false}))}
      (fn []
        (doseq [[how job end!] [["finished: its container ended and the core withdrew the lease" "nido-ctr-00000000000000a1"
                                 (fn [l job] (swap! live disj job) (admission/release! l))]
                                ["killed, with nobody to withdraw it" "nido-ctr-00000000000000a2"
                                 (fn [_ job] (swap! live disj job))]]]
          (testing how
            (swap! reading assoc :available-bytes (+ (* 29 GiB) headroom))
            (let [l (ask (* 29 GiB))]
              (is (:id l))
              (swap! live conj job)
              (is (admission/contain! l {:enclosure job}))
              ;; its containers have taken 5 of the 29: 24 free, and all of it still owed
              (swap! reading assoc :available-bytes (+ (* 24 GiB) headroom))
              (is (:starved (ask GiB)) "while it runs, the room it has yet to take is no one else's")
              (end! l job)
              (swap! reading assoc :available-bytes (+ (* 29 GiB) headroom))
              (let [n (ask (* 29 GiB))]
                (is (:id n) "all of it, to the last byte")
                (when (:id n) (admission/release! n))))))
        (testing "cancelled before it started"
          (admission/release! (ask (* 29 GiB)))
          (is (:id (doto (ask (* 29 GiB)) admission/release!))))))))

(deftest a-ci-jobs-containers-count-as-what-it-uses
  ;; decision 28: its request is for them; counted as other work, the same memory is owed and gone at once
  (let [job "nido-ctr-0123456789abcdef"]
    (with-redefs-fn {#'admission/foreign? (constantly false)
                     #'container/delegated? (constantly false)
                     ;; its cgroup is not looked at: in a container of nido's that would ask the runtime
                     #'container/populated? (constantly nil)
                     #'nido.platform.enclosure/members (fn [_ _] {:members [1]})
                     #'nido.platform.enclosure/sample (fn [_ _] {:usage {:mem-bytes {:value (* 1 GiB)}}})
                     #'container/runtime? (constantly true)
                     #'container/ci-used (fn [_] {job (* 15 GiB) "nido-ctr-ffffffffffffffff" (* 9 GiB)})}
      #(do (is (= (* 16 GiB) (:used-bytes (@#'admission/*read-container* {:enclosure job}))))
           (testing "could not be listed: its memory is unread, and its whole request owed"
             (doseq [ci [(constantly nil) (fn [_] (throw (ex-info "no answer" {})))]]
               (with-redefs-fn {#'container/ci-used ci}
                 (fn [] (is (= {:live? true :members [1] :used-bytes nil :unread? true}
                               (@#'admission/*read-container* {:enclosure job})))))))
           (testing "outside the runtime nothing is asked"
             (with-redefs-fn {#'container/runtime? (constantly false)
                              #'container/ci-used (fn [_] (throw (ex-info "asked" {})))}
               (fn [] (is (= {:live? true :members [1] :used-bytes (* 1 GiB)}
                             (@#'admission/*read-container* {:enclosure job}))))))))))

(deftest what-the-clutchs-own-containers-take-stands-as-last-read-where-it-cannot-be-read
  (let [says (atom nil)
        read #(@#'admission/*read-standing*)]
    (with-redefs-fn {#'container/runtime? (constantly true)
                     #'container/always-on (fn [_] (if (= :throw @says) (throw (ex-info "no answer" {})) @says))
                     #'admission/last-standing (atom nil)}
      (fn []
        (swap! reading assoc :total-bytes (* 40 GiB) :available-bytes (* 36 GiB))
        (testing "never read: one part is told, and a start is neither refused for it nor called impossible"
          (is (nil? (read)))
          (is (= 1 (:count (admission/at-once {:bytes (* 5 GiB) :cap (* 10 GiB)}))))
          (is (:id (doto (admission/try-admit! :light {:nest? false :key "home#ws/ci/0" :request-bytes (* 10 GiB)}) admission/release!)))
          (swap! reading assoc :available-bytes (* 5 GiB))
          (is (nil? (:never-fits (admission/try-admit! :light {:nest? false :key "home#ws/ci/1" :request-bytes (* 10 GiB)})))))
        (reset! says (* 3 GiB))
        (is (= (* 3 GiB) (read)))
        (doseq [unread [nil :throw]]
          (reset! says unread)
          (is (= (* 3 GiB) (read)) (pr-str unread)))
        (reset! says 0)
        (is (= 0 (read)) "none is a figure")))
    (with-redefs-fn {#'container/runtime? (constantly false)}
      #(is (= 0 (read)) "outside the runtime there are none"))))

;; ── the containers' share ────────────────────────────────────────────────────

(defn- with-pool
  "Run `f` with the containers' cgroup reading what the atom `pool` holds."
  [pool f]
  (with-redefs-fn {#'admission/*read-pool* (fn [_] @pool)} f))

(defn- reserve-async
  "Reserve `gib` GiB on a thread of its own, as a script of container `host` does: it is another
   process's reservation, held as long as that process's lock is."
  [host gib]
  (future (with-bindings {#'admission/*own-host* (constantly host)}
            (admission/reserve-container! {:memory-bytes (* gib GiB) :class :unit}))))

(defn- ends!
  "The script of container `host` that `reserve-async` stood in for ends: the kernel lets its lock go.
   A wait that was cancelled may have let its own go already."
  [host]
  (doseq [r (#'admission/read-records) :when (= host (:host r))]
    (locking @#'admission/lock-monitor
      (when-let [{:keys [^java.nio.channels.FileChannel channel]} (get @@#'admission/locks (:id r))]
        (swap! @#'admission/locks dissoc (:id r))
        (.close channel)))))

(deftest containers-reserve-the-most-they-may-use-of-the-share-they-have
  (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
    (fn []
      (is (settles? (reserve-async "a" 7) 5000))
      (is (settles? (reserve-async "b" 7) 5000))
      (testing "a third waits, though the first two use next to nothing yet"
        (let [third (reserve-async "c" 7)]
          (is (wait-until #(= 1 (count (:waiters (admission/status))))))
          (is (= "containers" (:pool (first (:waiters (admission/status))))))
          (is (not (settles? third 300)))
          (testing "and holds back no start that runs outside the share"
            (is (settles? (admit-async :light) 2000)))
          (testing "but does one behind it in its own line, which would fit"
            (let [small (reserve-async "d" 1)]
              (is (not (settles? small 300)))
              (testing "until a script that runs one ends"
                (ends! "a")
                (is (settles? third 5000))
                (is (settles? small 5000))))))))))

(deftest containers-nothing-asked-for-count-as-what-they-use
  (let [pool (atom {:limit-bytes (* 16 GiB) :used-bytes (* 12 GiB)})]
    (with-pool pool
      (fn []
        (let [f (reserve-async "a" 6)]
          (is (not (settles? f 400)))
          (swap! pool assoc :used-bytes (* 9 GiB))
          (is (settles? f 5000)))))))

(deftest a-container-that-can-never-fit-is-refused-at-once
  (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
    #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"can never fit"
                           (admission/reserve-container! {:memory-bytes (* 17 GiB)})))))

(deftest a-waiting-container-is-refused-once-the-limit-shows-it-can-never-fit
  (doseq [[why before] {"the limit could not be read as it asked" {:limit-bytes nil :used-bytes nil :unread? true}
                        "the limit was lowered while it waited"  {:limit-bytes (* 32 GiB) :used-bytes (* 20 GiB)}}]
    (testing why
      (let [pool (atom before) host @reading]
        (try
          (with-pool pool
            (fn []
              (swap! reading assoc :available-bytes (* 4 GiB))
              (let [big (reserve-async "a" 17)]
                (is (wait-until #(= 1 (count (:waiters (admission/status))))))
                (is (not (settles? big 300)))
                (let [small (reserve-async "b" 1)]
                  (is (wait-until #(= 2 (count (:waiters (admission/status))))))
                  (reset! pool {:limit-bytes (* 16 GiB) :used-bytes 0})
                  (is (thrown-with-msg? java.util.concurrent.ExecutionException #"can never fit"
                                        (deref big 5000 nil)))
                  (reset! reading host)
                  (is (settles? small 5000) "and holds back none behind it")
                  (ends! "b")))))
          (finally (reset! reading host)))))))

(deftest a-container-larger-than-any-machine-is-refused-whatever-the-share-reads
  (with-pool (atom {:limit-bytes nil :used-bytes nil})
    #(doseq [bytes [(inc (bit-shift-left 1 60)) Long/MAX_VALUE]]
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can never fit"
                             (admission/reserve-container! {:memory-bytes bytes})))
       (is (= [] (:waiters (admission/status)))))))

(deftest a-script-reserves-once-so-no-two-wait-for-each-other
  (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes 0})
    (fn []
      (is (settles? (reserve-async "a" 10) 5000))
      (let [other (reserve-async "b" 10)]
        (is (wait-until #(= 1 (count (:waiters (admission/status))))) "another script's waits")
        (is (thrown-with-msg? java.util.concurrent.ExecutionException #"already holds"
                              (deref (reserve-async "a" 6) 5000 nil))
            "its second would fit, and would wait behind one that waits for its first")
        (ends! "a")
        (is (settles? other 5000))))))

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
  (let [pool (atom {:limit-bytes nil :used-bytes 0})]
    (with-pool pool
      (fn []
        (is (settles? (reserve-async "a" 8) 5000) "a host whose containers share no limit holds none on it")
        (swap! reading assoc :available-bytes (+ (* 8 GiB) headroom (* 4 GiB)))
        (let [heavy (admit-async :heavy)]
          (is (not (settles? heavy 300)) "the container may still take 8 GiB of the 16")
          ;; it has grown by 4 GiB, which the host's available memory now shows too
          (swap! pool assoc :used-bytes (* 8 GiB))
          (is (settles? heavy 2000))
          (admission/release! @heavy))))))

(deftest a-container-s-reservation-is-no-allocation-of-the-script-that-runs-it
  (with-pool (atom {:limit-bytes nil :used-bytes nil})
    (fn []
      (let [l (admission/reserve-container! {:memory-bytes GiB})]
        (is (nil? (#'admission/containing [(assoc l :arrival 1)])))
        (testing "nor of the process that reserved it, whose next start is nested in nothing"
          (is (nil? (real-enclosing)))
          (is (nil? (:nested-in (admission/admit! :light {}))))
          (is (nil? (:nested-in (admission/admit! :light {:nested-in (:id l) :nest? false})))))))))

(deftest a-reservation-leaves-the-allocation-it-is-made-in-the-parent
  (let [outer (admission/admit! :light {})]
    (admission/reserve-container! {:memory-bytes GiB})
    (is (= (:id outer) (:nested-in (admission/admit! :light {}))))))

(deftest a-reservation-is-not-held-back-by-what-the-allocation-asking-for-it-has-not-used
  ;; [no-hold-and-wait]: two openers' unspent requests would hold each other's containers back for good
  (let [allocation @#'admission/allocation]
    (with-redefs-fn {#'admission/allocation (constantly nil)}
      #(admission/enter! :heavy {:owner {:kind :verb :id "x"}}))
    (swap! reading assoc :available-bytes (+ headroom (* 8 GiB)))
    (is (settles? (reserve-async "a" 8) 5000) "the 8 GiB its allocation owes are not counted while it waits")
    (is (empty? (#'admission/aside-marks)) "and are owed again once it has them")
    (is (some? (allocation)))
    (ends! "a")))

(deftest a-reservation-whose-script-ends-while-it-waits-is-given-up
  (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes (* 12 GiB)})
    (fn []
      (let [big (reserve-async "a" 8)]
        (is (wait-until #(= 1 (count (:waiters (admission/status))))))
        (future-cancel big)
        (ends! "a")
        (is (settles? (reserve-async "b" 2) 5000) "it holds back none behind it")
        (is (= [] (:waiters (admission/status))))))))

(deftest a-readable-limit-holds-though-the-use-cannot-be-read
  (with-pool (atom {:limit-bytes (* 16 GiB) :used-bytes nil :unread? true})
    (fn []
      (is (settles? (reserve-async "a" 10) 5000))
      (let [b (reserve-async "b" 8)]
        (is (not (settles? b 300)) "what was asked for counts whole")
        (ends! "a")
        (is (settles? b 5000))
        (ends! "b"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can never fit"
                            (admission/reserve-container! {:memory-bytes (* 17 GiB)}))))))

(deftest an-unreadable-containers-share-is-said
  (with-pool (atom {:limit-bytes nil :used-bytes nil :unread? true})
    (fn []
      (is (= {:measured? false :unmeasured #{:containers}}
             (select-keys (admission/status) [:measured? :unmeasured])))
      (let [err (java.io.StringWriter.)]
        (binding [*err* err]
          (admission/admit! :light {})
          (is (= "" (str err)) "a start that draws nothing on it is told nothing")
          (admission/reserve-container! {:memory-bytes GiB}))
        (is (str/includes? (str err) "could not read containers"))))))

(deftest the-census-reads-no-reservation-as-an-allocation
  (let [procs [{:pid 10 :ppid 1 :command "bb nido:intake:run"}
               {:pid 20 :ppid 10 :command "bash test.sh"}
               {:pid 30 :ppid 20 :command "claude -p stray"}]
        cg    "/user.slice/nido.service"
        seen  (fn [rec]
                (with-redefs-fn {#'admission/*cgroup-of* (constantly cg)}
                  #(map :pid (:started-by-services (#'admission/census-of [rec] procs #{} #{} (constantly cg))))))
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
      (let [own   (#'admission/self-pid)
            child 999999
            ask   (fn [bytes] (admission/reserve-container! {:memory-bytes bytes}))]
        (ask GiB)
        (testing "though it would fit, or never could: it is told of what is held, since no size would be admitted"
          (doseq [[who line] {own [own 1] child [child own 1]}, bytes [GiB (* 17 GiB) Long/MAX_VALUE]]
            (with-redefs-fn {#'admission/self-pid (constantly who) #'admission/own-ancestry (constantly line)}
              #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"already holds a reservation of 1024 MiB" (ask bytes))))))
        (testing "one of another container whose pids read the same is no ancestor's"
          (is (settles? (reserve-async "elsewhere" 1) 5000)))
        (is (= [] (:waiters (admission/status))))))))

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

(deftest the-last-good-figure-stands-while-an-always-on-container-cannot-be-read
  ;; [a-start-that-can-never-fit-is-refused]: read off made-up cgroups, the listing the runtime's
  (let [root (str (fs/create-temp-dir))
        id   (fn [c] (apply str (repeat 64 c)))
        file (fn [c] (str (fs/path root "docker" (id c) "memory.current")))
        put! (fn [c held] (fs/create-dirs (fs/parent (file c))) (spit (file c) (str held "\n")))
        up   (atom ["a" "b"])
        read #(@#'admission/*read-standing*)]
    (try
      (with-redefs-fn {#'container/runtime?      (constantly true)
                       #'container/delegated?    (constantly false)
                       #'container/clutch-name   (constantly "c1")
                       #'nido.platform.host/runtime-cgroup-root root
                       #'admission/*container-call*
                       (fn [_ _] {:exit 0 :out (str/join "\n" (map #(str/join "\t" [(id %) (str "nido-c1-p-" %) "c1" "service" (str "p/" %)]) @up))})
                       #'admission/last-standing (atom nil)}
        (fn []
          (put! "a" 500) (put! "b" 300)
          (is (= 800 (read)))
          (put! "a" 600)
          (fs/delete (file "b"))
          (is (= 800 (read)) "b cannot be read: what was read last, not a's alone")
          (is (= 800 (read)) "for as long as it is listed and cannot be")
          (put! "b" 300)
          (is (= 900 (read)))
          (fs/delete-tree (fs/parent (file "b")))
          (is (= 900 (read)) "b ended after it was listed")
          (reset! up ["a"])
          (is (= 600 (read)) "the next listing does not name it, and the figure is a's")))
      (finally (fs/delete-tree root)))))
