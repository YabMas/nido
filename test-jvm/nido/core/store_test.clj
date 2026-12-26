(ns nido.core.store-test
  "The core's store over its Murmur log: what a commit leaves is what a replay of the log folds to,
   what control keeps — leases, running sources, refusals — outlives a reopening, and history a
   migration has not carried is refused."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.core.domain :as d]
            [nido.core.domain-test :as dt]
            [nido.core.facts :as facts]
            [nido.core.store :as store]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.store :as mstore]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-home [] (str (.getCanonicalFile (io/file (str (Files/createTempDirectory "nido-store-" (make-array FileAttribute 0)))))))

(defn- db-of [home] (str home "/core/core.db"))

(defn- commit!
  "Decide `command` against the stored state of `ws` and commit it under `key`, as the writer
   does: at epoch ms `now` (1000 unless given), a :lapse-review-claim stamped with control's lease.
   Answers [state-step-folded position refusal]."
  [s ws key command & {:keys [now] :or {now 1000}}]
  (let [before (store/state s ws)
        command (cond-> command
                  (= :lapse-review-claim (:command command)) (assoc :lease (store/lease s ws)))
        [state events refused] (d/step before (assoc (dt/resolve-command before command) :now now :stream ws))
        [pos] (store/commit! s [{:key key :ws ws :events (or events []) :state state
                                 :outcome (if refused {:refused refused} {:events (vec events)})}])]
    [state pos refused]))

(defmacro with-store [[s home] & body]
  `(let [~home (temp-home)
         ~s (store/open (db-of ~home))]
     (try ~@body (finally (store/close ~s)))))

(defn- txs [home]
  (let [lg (mlog/open (str home "/core/murmur.db") (#'store/vocabulary) {:read-only true})]
    (try (vec (mlog/read-from lg 0)) (finally (mlog/close! lg)))))

(defn- comparable
  "Stream state `st` with its inbox items and the items a Job heard counted without their ids,
   which the row they were heard from renames, and without the inbox counter."
  [st]
  (let [items (fn [m] (frequencies (map #(dissoc % :id) (vals m))))]
    (-> st
        (update :inbox items)
        (dissoc :inbox-seq)
        (update :jobs (fn [js] (update-vals js #(cond-> % (:hears %) (update :hears items))))))))

;; ── the property ─────────────────────────────────────────────────────────────

(def every-commit-is-what-step-folds-and-a-replay-reads
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (let [home (temp-home)
          s (store/open (db-of home))]
      (try
        (let [each (for [[i c] (map-indexed vector commands)]
                     (let [[st _ refused] (commit! s "w" (str "k" i) c)]
                       (or refused
                           ;; the state the log folds to is the one `step` folded, but for the
                           ;; names the rows give the items; control keeps a lease for the claim
                           ;; it holds, and for no other
                           (and (= (comparable st) (comparable (store/state s "w")))
                                (= (some-> (:review-claim st) :loop) (:loop (store/lease s "w")))
                                ;; a Job's :status and its machine agree in every committed state
                                ;; [status-agrees-with-machine]
                                (not-any? #(= :status-disagrees-with-machine (:violation %))
                                          (d/violations (store/state s "w")))))))
              ok (every? identity (doall each))
              r (store/open-reader (db-of home))]
          (try (and ok (= (store/state s "w") (store/state r "w")))
               (finally (store/close r))))
        (finally (store/close s))))))

(deftest every-commit-is-what-step-folds-and-a-replay-reads-test
  (let [r (tc/quick-check 60 every-commit-is-what-step-folds-and-a-replay-reads)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :result-data])))))

(def a-stream-state-reads-back-as-a-snapshot-holds-it
  ;; An engine stepped over the vocabulary keeps :ws-state as a fold, and its snapshot is refused
  ;; unless every value reads back as the type it was held as: a count boxed as an Integer reads
  ;; back a Long, so `evolve` must store counts as longs.
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (let [st (reduce (fn [st c]
                       (let [[s' _ refused] (d/step st (assoc (dt/resolve-command st c) :now 1000 :stream "w"))]
                         (if refused st s')))
                     d/empty-state commands)]
      (@#'mstore/reads-back? st (@#'mstore/printed st)))))

(deftest a-stream-state-reads-back-as-a-snapshot-holds-it-test
  (let [r (tc/quick-check 200 a-stream-state-reads-back-as-a-snapshot-holds-it)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :result-data])))))

(deftest a-record-count-is-a-long
  ;; `count` answers an int, boxed an Integer wherever it is kept: the case the property guards.
  (is (instance? Long (:record-count (d/without-records {:records [{:kind :a} {:kind :b}]})))))

(deftest a-client-jobs-place-among-the-jobs-is-a-long
  ;; :job-opened, a client Job's opening, is reached by no command `dt/gen-command` generates, so
  ;; the property above never steps it: its :started is counted here, for the second Job too.
  (let [owner {:kind :workstream :id "nido/ws-1"}
        open (fn [id] {:command :open-job :job id :type :review-judge :owner owner :budget-ms 60000
                       :spec {} :now 1000})
        born (assoc d/empty-state :identity {:project :nido :created-at "2026-12-10T00:00:00Z"})
        [s1 es1 r1] (d/step born (open "j1"))
        [s2 _ r2] (d/step s1 (open "j2"))]
    (is (nil? r1)) (is (nil? r2))
    (is (= [:job-opened] (mapv :event es1)))
    (is (instance? Long (get-in s2 [:jobs "j1" :started])))
    (is (instance? Long (get-in s2 [:jobs "j2" :started])))
    (is (= [0 1] (map #(get-in s2 [:jobs % :started]) ["j1" "j2"])))
    (is (@#'mstore/reads-back? s2 (@#'mstore/printed s2)) "its state reads back as a snapshot holds it")))

(deftest which-of-a-sessions-jobs-serve-outlives-a-reopening
  (let [home (temp-home)
        k    "session:nido/inst-1"
        job  (fn [id svc] {:command :open-job :job id :type (keyword "service" svc)
                           :owner {:kind :session :id k} :spec {:service svc}})
        s    (store/open (db-of home))
        held (try
               (doseq [[i [now c]] (map-indexed vector
                                                [[1 {:command :open-session
                                                     :session {:id k :project "nido" :instance-id "inst-1"}}]
                                                 [2 (job "old" "repl")]
                                                 [3 {:command :commit-session-down}]
                                                 [4 (job "pg" "pg")]
                                                 [4 (job "repl" "repl")]
                                                 [4 (job "app" "app")]
                                                 [5 {:command :record-outcome :job "app" :attempt 1 :outcome :failed
                                                     :exit {:unrecorded true}}]])]
                 (is (nil? (peek (commit! s k (str "k" i) c :now now))) (pr-str c)))
               (store/state s k)
               (finally (store/close s)))
        r    (store/open (db-of home))]
    (try
      (is (= #{"repl"} (:serving held)))
      (is (= #{"repl"} (:serving (store/state r k))) "the log folds to it again")
      (is (= held (store/state r k)))
      (finally (store/close r)))))

(deftest the-same-failure-again-before-it-is-heard-is-one-item-live-and-replayed
  ;; the case the property shrank to on 2026-12-11: the log writes no repeat of an unheard
  ;; failure, so the fold that committed it must not hear it twice either
  (with-store [s home]
    (commit! s "w" "k0" {:command :open-unit :unit "u1" :project "u1" :goal "g"})
    (dotimes [i 2]
      (let [[st] (commit! s "w" (str "k" (inc i)) {:command :record-provision-outcome :unit "u1" :attempt "p-u1"
                                                   :want :destroyed :outcome :failed})]
        (is (= 1 (count (:inbox st))))
        (is (= (comparable st) (comparable (store/state s "w"))))))))

(deftest the-same-unit-ready-again-before-it-is-heard-is-one-item-live-and-replayed
  ;; the case the property shrank to on 2026-12-16: a second :up :done while the first unit-ready
  ;; is unheard is not written to the log, so the fold that committed it must not hear it twice
  (with-store [s home]
    (commit! s "w" "k0" {:command :open-unit :unit "u1" :project "u1" :goal "g"})
    (dotimes [i 2]
      (let [[st _ refused] (commit! s "w" (str "k" (inc i)) {:command :record-provision-outcome :unit "u1" :attempt "p-u1"
                                                             :want :up :outcome :done :cwd "/w"})]
        (is (nil? refused))
        (is (= {{:kind :unit-ready :unit "u1"} 1} (:inbox (comparable st))))
        (is (= (comparable st) (comparable (store/state s "w"))))))))

(deftest a-job-ended-before-it-is-admitted-ends-its-machine-too
  ;; the case the property shrank to on 2026-12-19: an outcome reported for a Job still waiting to
  ;; be admitted ended it while its machine stayed :pending [status-agrees-with-machine]
  (doseq [outcome [:completed :failed :cancelled]]
    (with-store [s home]
      (commit! s "w" "k0" {:command :start-job :job "t" :unit nil :spec {:executor :fake :instructions "do"} :hears []})
      (let [[st _ refused] (commit! s "w" "k1" {:command :record-outcome :job "t" :outcome outcome})]
        (is (nil? refused))
        (is (= outcome (get-in st [:jobs "t" :status])))
        (is (= :cancelled (get-in st [:jobs "t" :machine :state])) "no Attempt of it ever ran")
        (is (empty? (d/violations (store/state s "w"))))
        (is (= (comparable st) (comparable (store/state s "w"))))))))

;; ── the core's own rebase ────────────────────────────────────────────────────

(deftest a-rebase-and-what-it-left-replays-as-it-was-committed
  ;; every way the core's rebase ends, a turn told its base moved, and a hand-over put back by a
  ;; conductor job that failed: the log holds enough of each for a replay to read the same state
  (with-store [s home]
    (let [n (atom 0)
          ok! (fn [c & [now]]
                (let [[st _ refused] (commit! s "w" (str "k" (swap! n inc)) c :now (or now 1000))]
                  (is (nil? refused) (pr-str (:command c) refused))
                  (is (= (comparable st) (comparable (store/state s "w"))) (pr-str c))
                  st))
          rebase! (fn [job onto now outcome output]
                    (ok! {:command :start-job :job job :unit "u1"
                          :spec {:executor :command :job-type :core-rebase :argv ["step"] :cwd "/w" :rebase-onto onto}} now)
                    (ok! (cond-> {:command :record-outcome :job job :attempt 1 :outcome outcome}
                           output (assoc :output output)) (inc now)))
          noted! (fn [commit at] (ok! {:command :note-main-moved :project "p" :commit commit :observed-at at :holding []}))]
      (ok! {:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-20T00:00:00Z"}})
      (ok! {:command :open-unit :unit "u1" :project "p" :goal "g"})
      (ok! {:command :record-provision-outcome :unit "u1" :attempt "a" :want :up :outcome :done :cwd "/w"})
      (noted! "c1" 1)
      (let [st (rebase! "r1" "c1" 1000 :completed {:outcome :rebased :onto "c1" :from "c0"})]
        (is (= {:from "c0"} (get-in st [:units "u1" :moved]))))
      (ok! {:command :start-job :job "t1" :unit "u1" :spec {:executor :claude :instructions "go"}} 1100)
      (let [st (ok! {:command :admit-job :job "t1"} 1101)]
        (is (re-find #"its base was c0 and is now c1.*go" (str/replace (get-in st [:jobs "t1" :spec :instructions]) "\n" " "))))
      (ok! {:command :record-outcome :job "t1" :attempt 1 :outcome :completed} 1200)
      (noted! "c2" 2)
      (rebase! "r2" "c2" 2000 :failed nil)
      (rebase! "r3" "c2" 10000000 :completed {:outcome :occupied :onto "c2" :words "open"})
      (let [st (rebase! "r4" "c2" 20000000 :completed {:outcome :conflicted :onto "c2" :paths ["a"]})
            item (some (fn [[id i]] (when (= :rebase-handed-over (:kind i)) id)) (:inbox (store/state s "w")))]
        (is (= {:paths ["a"]} (get-in st [:units "u1" :rebase :handed-over])))
        (ok! {:command :start-job :job "k1" :unit nil :hears [item] :spec {:executor :claude :instructions "hear"}} 20000100)
        (ok! {:command :record-outcome :job "k1" :attempt 1 :outcome :failed} 20000200))
      (ok! {:command :hold-unit :unit "u1"})
      (ok! {:command :release-unit :unit "u1"})
      (ok! {:command :record-rebase :unit "u1" :onto "c2" :at "2026-12-20T01:00:00Z"})
      (let [st (store/state s "w")
            r  (store/open-reader (db-of home))]
        (try (is (= st (store/state r "w")))
             (finally (store/close r)))
        ;; a commit to another stream is in no reading of this one's prefix
        (commit! s "other" "o1" {:command :create-workstream
                                 :identity {:project :nido :external-refs [] :created-at "2026-12-20T00:00:00Z"}})
        (let [txs (store/history (db-of home) "w" conj [])]
          (is (= #{"w"} (set (map :ws txs))))
          (is (= st (:state (last txs))) "each transaction comes with the state it left")
          (is (= ["c1" "c2"] (for [t txs e (:events t) :when (= :rebase-recorded (:event e))] (:onto e))))
          (is (= [(first txs)] (store/history (db-of home) "w" (fn [a t] (reduced (conj a t))) []))))
        ;; a clutch carried here from another machine: a Job's spec still names that machine's paths
        (spit (io/file (:dir s) "relocated.edn") (pr-str {"/w" "/nido/code/w"}))
        (let [cwds (into #{} (keep #(get-in % [:spec :cwd]))
                         (vals (:jobs (:state (last (store/history (db-of home) "w" conj []))))))]
          (is (seq cwds))
          (is (every? #(str/starts-with? % "/nido/code/w") cwds) (pr-str cwds)))))))

;; ── what one commit writes ───────────────────────────────────────────────────

(deftest a-command-is-one-transaction-naming-its-key
  (with-store [s home]
    (let [[_ pos] (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
          [t] (txs home)]
      (is (int? pos))
      (is (= #{:unit :tx-meta} (set (map :rel (:changes t)))))
      (is (= {:cmd "k1" :ws "p/w"} (select-keys (:row (first (filter #(= :tx-meta (:rel %)) (:changes t)))) [:cmd :ws])))
      (testing "a resent key is answered with what its facts fold to, where its stream stands"
        (is (= {:events [{:event :unit-opened :unit "u" :project "p" :goal "g"}]} (store/command-outcome s "k1")))
        (is (= pos (store/command-position s "k1")))))))

(deftest a-refusal-is-kept-by-control-and-writes-no-transaction
  (with-store [s home]
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (let [[_ pos refused] (commit! s "p/w" "k2" {:command :open-unit :unit "u" :project "p" :goal "g"})]
      (is refused)
      (is (nil? pos))
      (is (= 1 (count (txs home))))
      (let [r (store/open-reader (db-of home))]
        (try (is (= {:refused refused} (store/command-outcome r "k2")))
             (is (nil? (store/command-position r "k2")))
             (finally (store/close r)))))))

(deftest what-control-keeps-outlives-a-reopening-and-the-log-never-holds-it
  (with-store [s home]
    (let [n (count (txs home))
          [st pos] (commit! s d/sources-stream "k1" {:command :record-running-sources :sources ["a" "b"]})]
      (is (= #{"a" "b"} (:running-sources st)) "step recorded them")
      (is (nil? pos) "a change control alone keeps is given no position: the log holds nothing new")
      (is (= n (count (txs home))) "and written to no transaction")
      (is (= #{"a" "b"} (:running-sources (store/state s d/sources-stream))))
      (let [r (store/open-reader (db-of home))]
        (try (is (= (store/state s d/sources-stream) (store/state r d/sources-stream)) "read again from control")
             (finally (store/close r)))))))

(deftest a-provision-outcome-carries-its-own-want-into-the-log
  ;; No attempt is opened in the log before it is made: the outcome names the want it answered.
  (with-store [s home]
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (commit! s "p/w" "k2" {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up :outcome :failed
                           :detail {:why "x"}})
    (is (= :failed (get-in (store/state s "p/w") [:units "u" :session :status])))
    (is (= :up (some #(when (= :session-outcome (:rel %)) (get-in % [:row :want])) (:changes (last (txs home))))))
    (let [r (store/open-reader (db-of home))]
      (try (is (= (store/state s "p/w") (store/state r "p/w")) "and a replay folds the same")
           (finally (store/close r))))))

(deftest why-a-refused-destroy-kept-its-path-is-read-back-from-the-log
  (with-store [s home]
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (commit! s "p/w" "k2" {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up :outcome :done :cwd "/w"})
    (commit! s "p/w" "k3" {:command :retract-unit-goal :unit "u"})
    (commit! s "p/w" "k4" {:command :record-provision-outcome :unit "u" :attempt "a2" :want :destroyed :outcome :refused
                           :detail "kept. Commit it, or force it." :why-kept "kept. Commit it."})
    (let [kept [{:unit "u" :cwd "/w" :detail "kept. Commit it, or force it." :why-kept "kept. Commit it."}]
          r    (store/open-reader (db-of home))]
      (is (= kept (d/refused-sessions (store/state s "p/w"))))
      (try (is (= kept (d/refused-sessions (store/state r "p/w"))) "and a replay folds the same")
           (finally (store/close r))))))

(deftest control-keeps-a-units-failed-provision-attempts-until-they-are-forgotten
  ;; Kept by a command the writer decides, which writes control alone: the log holds nothing of it.
  (let [home (temp-home)
        a {:want :destroyed :n 2 :next-at 5000 :reason "jj lock"}
        keep! (fn [s ws unit a k] (commit! s ws k {:command :keep-provision-attempts :unit unit :record a}))]
    (let [s (store/open (db-of home))]
      (try
        (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
        (commit! s "p/x" "k2" {:command :open-unit :unit "u" :project "p" :goal "g"})
        (is (nil? (store/attempt s "p/w" "u")) "none failed")
        (let [[_ pos refused] (keep! s "p/w" "u" a "a1")]
          (is (nil? refused) (pr-str refused))
          (is (nil? pos) "no transaction of the log"))
        (is (= a (store/attempt s "p/w" "u")))
        (is (nil? (store/attempt s "p/w" "v")) "kept per unit")
        (is (nil? (store/attempt s "p/x" "u")) "and per stream")
        (is (some? (nth (keep! s "p/w" "nope" a "a0") 2)) "refused for a unit the stream does not hold")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= a (store/attempt s "p/w" "u")) "outliving a reopening")
        (keep! s "p/w" "u" (assoc a :n 3 :reason nil) "a2")
        (is (= (assoc a :n 3 :reason nil) (store/attempt s "p/w" "u")) "replaced whole")
        (keep! s "p/w" "u" nil "a3")
        (is (nil? (store/attempt s "p/w" "u")) "and forgotten")
        (finally (store/close s))))))

(deftest paths-under-the-home-are-kept-relative-and-read-under-the-home-that-reads-them
  (let [a (temp-home)
        b (temp-home)]
    (let [s (store/open (db-of a))]
      (try
        (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
        (commit! s "p/w" "k3" {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up
                               :outcome :done :cwd (str a "/sessions/p/s") :writable [(str a "/sessions/p/s") "/elsewhere"]})
        (is (= (str a "/sessions/p/s") (get-in (store/state s "p/w") [:units "u" :session :cwd])))
        (finally (store/close s))))
    (is (= "sessions/p/s" (some #(when (= :session-outcome (:rel %)) (get-in % [:row :cwd])) (:changes (last (txs a)))))
        "the log keeps it relative to the home")
    ;; the home moved whole: its core directory read under the other home
    (.delete (io/file b "core"))
    (Files/move (.toPath (io/file a "core")) (.toPath (io/file b "core")) (make-array java.nio.file.CopyOption 0))
    (let [r (store/open-reader (db-of b))]
      (try (is (= (str b "/sessions/p/s") (get-in (store/state r "p/w") [:units "u" :session :cwd])))
           (is (= [(str b "/sessions/p/s") "/elsewhere"] (get-in (store/state r "p/w") [:units "u" :session :writable])))
           (finally (store/close r))))))

(deftest records-and-entries-are-read-from-their-blobs
  (with-store [s home]
    (commit! s "journal:p/j" "k0" {:command :open-journal :journal {:project "p" :name "j"}})
    (commit! s "journal:p/j" "k1" {:command :append-record :after 0 :record {:kind :note :text (str "see " home "/runs/r")}})
    (commit! s "journal:p/j" "k2" {:command :append-record :after 1 :record {:kind :other :path (str home "/runs/r")}})
    (is (= [{:kind :note :text (str "see " home "/runs/r") :seq 1} {:kind :other :path (str home "/runs/r") :seq 2}]
           (store/records s "journal:p/j")))
    (is (= [2] (map :seq (store/records s "journal:p/j" {:kinds [:other]}))))
    (is (= {"journal:p/j" [{:kind :note :text (str "see " home "/runs/r") :seq 1}]}
           (store/prefix-records s "journal:" {:kinds [:note]})))))

(deftest an-ended-job-is-accounted-when-it-commits
  (with-store [s home]
    (commit! s "p/w" "c" {:command :create-workstream :identity {:project :p :created-at "2026-12-11T00:00:00Z"}})
    (is (nil? (last (commit! s "p/w" "k0" {:command :open-job :job "j1" :owner {:kind :workstream :id "p/w"} :type :review-judge
                                            :budget-ms 60000 :spec {:cwd "/w"}}))))
    (commit! s "p/w" "k1" {:command :admit-job :job "j1"})
    (is (nil? (last (commit! s "p/w" "k2" {:command :record-outcome :job "j1" :attempt 1 :outcome :failed}))))
    (let [rows (store/accounting s 0 Long/MAX_VALUE)]
      (is (= ["j1"] (map :job rows)))
      (is (= "p/w" (:ws (first rows)))))))

(deftest a-command-jobs-report-outlives-its-jobs-end-before-its-process
  ;; Its budget ran out, which ends the Job before its process has gone, so the report that process
  ;; printed arrives with the Attempt's exit alone.
  (let [spec {:executor :command :argv ["bb" "x"] :cwd "/c"}
        job  "n-1 first"
        ws   "work:n-1"]
    (with-store [s home]
      (doseq [[k c] {"a" {:command :start-unit-of-work :spec spec
                          :unit-of-work {:id "n-1" :project "nido" :trigger "n" :goal "g" :payload {:id "i"}
                                         :limits {:budget-ms 1000}}}
                     "b" {:command :start-job :job job :unit "n-1" :spec spec}
                     "c" {:command :admit-job :job job}
                     ;; no process of it starts, so none reports, until this has committed
                     "c2" {:command :record-attempt :job job :attempt 1 :enclosure "e1"
                           :bound {:launcher {:host "h" :pid 1 :process-started 0}}}
                     "d" {:command :expire-job :job job :clock :budget}
                     "e" {:command :record-outcome :job job :attempt 1 :outcome :cancelled
                          :output {:subject "abc"}}}]
        (is (nil? (last (commit! s ws k c :now (if (#{"d" "e"} k) 9000 1000)))) k))
      (is (= :cancelled (get-in (store/state s ws) [:jobs job :status])))
      (is (= {:subject "abc"} (get-in (store/state s ws) [:jobs job :output])) "live")
      (let [r (store/open-reader (db-of home))]
        (try (is (= {:subject "abc"} (get-in (store/state r ws) [:jobs job :output])) "and replayed")
             (finally (store/close r)))))))

;; ── a store the log does not hold whole ──────────────────────────────────────

(deftest an-old-store-the-log-does-not-hold-is-refused
  (let [home (temp-home)
        db (db-of home)
        dir (io/file home "core")
        refused #(:refused (try (store/close (store/open db)) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (.mkdirs dir)
    (spit db "old")
    (.setLastModified (io/file db) 1000000)
    (is (= :unmigrated (refused)) "never carried onto its log")
    (spit (io/file dir "migrate.edn") (pr-str {:finished? false}))
    (is (= :unmigrated (refused)) "carried by a migration that did not finish")
    (spit (io/file dir "migrate.edn") (pr-str {:finished? true}))
    (is (nil? (refused)) "carried whole: the old store is never read again")
    (let [wal (io/file (str db "-wal")) later (+ 60000 (.lastModified (io/file dir "migrate.edn")))]
      (spit wal "")
      (.setLastModified wal later)
      (is (nil? (refused)) "a WAL a reader left, holding no frames, says nothing was written")
      (spit wal (apply str (repeat 64 "x")))
      (.setLastModified wal later)
      (is (= :unmigrated (refused)) "a WAL holding frames past the migration was written")
      (.delete wal))
    (.setLastModified (io/file db) (+ 60000 (.lastModified (io/file dir "migrate.edn"))))
    (is (= :unmigrated (refused)) "written after its migration finished")
    (is (= :unmigrated (:refused (try (store/close (store/open-reader db)) nil
                                      (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        "a reader is refused alike")))

(deftest history-the-migration-wrote-reads-with-what-it-kept-beside-the-log
  ;; A transaction the migration wrote carries :src-pos on its :tx-meta: its AccountingRows are
  ;; those `accounting.edn` kept, never folded again, and a claim it took holds with the lease it
  ;; was taken with.
  (let [src (temp-home)
        _ (with-store [s h] (commit! s "p/w" "k0" {:command :create-workstream :identity {:project :p :created-at "2026-12-05"}})
            (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
            (let [[_ _ refused] (commit! s "p/w" "k2" {:command :take-review-claim :loop "r" :kind :diff-review :target nil :lease-ms 60000})]
              (is (nil? refused) (pr-str refused)))
            (spit (str src "/changes.edn") (pr-str (mapv :changes (txs h)))))
        home (temp-home)
        dir (io/file home "core")]
    (.mkdirs dir)
    (let [lg (mlog/open (str dir "/murmur.db") (#'store/vocabulary) {})]
      (try (doseq [cs (read-string (slurp (str src "/changes.edn")))]
             (mlog/append! lg (mapv #(cond-> % (= :tx-meta (:rel %)) (assoc-in [:row :src-pos] 7)) cs)))
           (finally (mlog/close! lg))))
    (spit (io/file dir "accounting.edn")
          (pr-str [{:ws "p/w" :ref "j1" :type "agent" :ended-at 5000 :row {:type :agent :cpu-ms 3}}]))
    (let [s (store/open (db-of home))]
      (try (is (= :open (get-in (store/state s "p/w") [:units "u" :status])))
           (is (= 61000 (get-in (store/state s "p/w") [:review-claim :lease-until])))
           (is (= {:loop "r" :until 61000} (store/lease s "p/w")) "control's lease, made from the claim")
           (is (= [{:ws "p/w" :cpu-ms 3}] (map #(select-keys % [:ws :cpu-ms]) (store/accounting s 0 10000)))
               "the rows accounting.edn kept, and no other")
           (finally (store/close s))))))

(deftest a-change-only-control-keeps-is-answered-again-by-its-key
  (with-store [s home]
    (let [[_ pos] (commit! s d/sources-stream "k2" {:command :record-running-sources :sources ["a"]})
          outcome (store/command-outcome s "k2")]
      (is (= [:running-sources-recorded] (map :event (:events outcome))))
      (is (= pos (store/command-position s "k2")))
      (let [r (store/open-reader (db-of home))]
        (try (is (= outcome (store/command-outcome r "k2")) "and after the store is opened again")
             (is (= pos (store/command-position r "k2")))
             (finally (store/close r)))))))

;; ── review-claim leases and running sources, control's ──────────────────────

(defn- claimed!
  "Create workstream `ws` in `s` and take its review claim for `run` at `now`, leased `lease-ms`."
  [s ws run now lease-ms]
  (commit! s ws (str "create/" ws) {:command :create-workstream :identity {:project :p :created-at "2026-12-11"}})
  (let [[_ _ refused] (commit! s ws (str "take/" ws "/" run)
                               {:command :take-review-claim :loop run :kind :diff-review :target nil :lease-ms lease-ms}
                               :now now)]
    (is (nil? refused) (pr-str refused))))

(defn- tables [s]
  (set (map :name (jdbc/execute! (:control s) ["SELECT name FROM sqlite_master WHERE type = 'table'"]
                                 {:builder-fn rs/as-unqualified-lower-maps}))))

(deftest a-renewal-keeps-the-lease-in-control-and-leaves-the-claim-as-taken
  (let [home (temp-home)]
    (let [s (store/open (db-of home))]
      (try
        (claimed! s "p/w" "r" 1000 100)
        (is (= {:loop "r" :until 1100} (store/lease s "p/w")) "taking it writes its lease")
        (let [n (count (txs home))
              [_ pos refused] (commit! s "p/w" "renew" {:command :renew-review-claim :loop "r" :lease-ms 100} :now 1090)]
          (is (nil? refused))
          (is (nil? pos) "a renewal is given no position")
          (is (= n (count (txs home))) "and written to no transaction of the log"))
        (is (= {:loop "r" :until 1190} (store/lease s "p/w")))
        (is (= {"p/w" {:loop "r" :until 1190}} (store/leases s)))
        (is (= 1100 (get-in (store/state s "p/w") [:review-claim :lease-until])) "the claim keeps the lease it was taken with")
        (is (= {:events [{:event :review-claim-renewed :lease-until 1190}]} (store/command-outcome s "renew"))
            "and the renewal's key is answered again as it was")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= {:loop "r" :until 1190} (store/lease s "p/w")) "a reopened store holds the renewed lease")
        (commit! s "p/w" "release" {:command :release-review-claim :loop "r"})
        (is (nil? (store/lease s "p/w")) "a released claim has no lease")
        (is (= {} (store/leases s)))
        (finally (store/close s))))
    (let [r (store/open-reader (db-of home))]
      (try (is (nil? (store/lease r "p/w")) "nor once read again")
           (finally (store/close r))))))

(deftest a-lapse-is-stamped-with-controls-lease-and-ends-it
  (with-store [s home]
    (claimed! s "p/w" "r" 1000 100)
    (commit! s "p/w" "renew" {:command :renew-review-claim :loop "r" :lease-ms 100} :now 1090)
    (is (= :lease-renewed (:reason (last (commit! s "p/w" "lapse-old" {:command :lapse-review-claim :loop "r" :until 1100}
                                                  :now 1500))))
        "a lapse posted for the lease the renewal replaced is refused")
    (let [[st pos refused] (commit! s "p/w" "lapse" {:command :lapse-review-claim :loop "r" :until 1190} :now 1500)]
      (is (nil? refused))
      (is (int? pos))
      (is (nil? (:review-claim st)))
      (is (nil? (store/lease s "p/w")) "the lapse ends control's lease")
      (is (= [{:op :lapsed :claim {:loop "r" :lease-until 1190}}]
             (for [{:keys [rel row]} (:changes (last (txs home))) :when (= :review-claim rel)]
               (select-keys row [:op :claim])))
          "and is a fact of the log"))
    (let [r (store/open-reader (db-of home))]
      (try (is (nil? (:review-claim (store/state r "p/w"))) "a replay folds the lapse")
           (is (= (store/state s "p/w") (store/state r "p/w")) "to the state the commit published")
           (finally (store/close r))))))

(deftest a-lease-a-crash-left-unwritten-is-made-again-from-the-claim
  (let [home (temp-home)]
    (let [s (store/open (db-of home))]
      (try
        (claimed! s "p/w" "r" 1000 100)
        (claimed! s "p/v" "q" 1000 100)
        ;; as a crash between the log's append and control's lease write leaves it, plus a row a
        ;; claim since ended left, and one naming a run that no longer holds its claim
        (jdbc/execute! (:control s) ["DELETE FROM leases WHERE ws = 'p/w'"])
        (jdbc/execute! (:control s) ["INSERT INTO leases(ws, loop, until) VALUES ('p/gone', 'x', 9)"])
        (jdbc/execute! (:control s) ["UPDATE leases SET loop = 'other', until = 7 WHERE ws = 'p/v'"])
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= {"p/w" {:loop "r" :until 1100} "p/v" {:loop "q" :until 1100}} (store/leases s))
            "every held claim has its lease, the one it was taken with; none is kept for a claim not held")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try (is (= {"p/w" {:loop "r" :until 1100} "p/v" {:loop "q" :until 1100}} (store/leases s)) "and they were written")
           (finally (store/close s))))))

(deftest a-store-with-the-old-overlay-carries-its-leases-and-sources-and-drops-it
  (let [home (temp-home)]
    (let [s (store/open (db-of home))]
      (try
        (claimed! s "p/w" "r" 1000 100)
        (claimed! s "p/v" "q" 1000 100)
        ;; as a release before leases left control: every mark in the overlay table
        (jdbc/execute! (:control s) ["DELETE FROM leases"])
        (jdbc/execute! (:control s) ["DELETE FROM sources"])
        (jdbc/execute! (:control s) ["CREATE TABLE overlay(ws TEXT PRIMARY KEY, data TEXT NOT NULL, prev TEXT, cmd TEXT)"])
        (jdbc/execute! (:control s) ["INSERT INTO overlay(ws, data) VALUES (?, ?)" "p/w" (pr-str {:lease-until 5000})])
        (jdbc/execute! (:control s) ["INSERT INTO overlay(ws, data) VALUES (?, ?)" d/sources-stream
                                     (pr-str {:running-sources #{"a" "b"}})])
        ;; one written ahead of a log transaction that never happened reads as the one before it
        (jdbc/execute! (:control s) ["INSERT INTO overlay(ws, data, prev, cmd) VALUES (?, ?, ?, ?)" "p/v"
                                     (pr-str {:lease-until 9000}) (pr-str {:lease-until 4000}) "never-appended"])
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= {"p/w" {:loop "r" :until 5000} "p/v" {:loop "q" :until 4000}} (store/leases s)) "the overlay's leases")
        (is (= #{"a" "b"} (:running-sources (store/state s d/sources-stream))) "and its running sources")
        (is (contains? (tables s) "overlay") "the open itself writes nothing of control [one-writer]")
        ;; the writer's first commit — here one answered refused — writes control as derived
        (store/commit! s [{:key "first" :ws "p/w" :events [] :outcome {:refused {:reason :test}}}])
        (is (not (contains? (tables s) "overlay")) "and the overlay table is gone")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= {"p/w" {:loop "r" :until 5000} "p/v" {:loop "q" :until 4000}} (store/leases s)) "carried into control's tables")
        (is (= #{"a" "b"} (:running-sources (store/state s d/sources-stream))))
        (finally (store/close s))))))

(deftest resuming-extends-only-the-leases-unexpired-at-the-stop
  ;; Resumed by its holder's renewal, a command the writer decides (`d/claims-resuming`).
  (let [home (temp-home)
        resume! (fn [s stopped-at now]
                  (count (for [{:keys [key ws command]} (d/claims-resuming (store/leases s) stopped-at)
                               :let [[_ _ refused] (commit! s ws key command :now now)]
                               :when (nil? refused)]
                           ws)))]
    (let [s (store/open (db-of home))]
      (try
        (claimed! s "p/live" "r1" 1000 100)
        (claimed! s "p/ended" "r2" 1000 30)
        (is (= 1 (resume! s 1050 5000)))
        (is (= {"p/live" {:loop "r1" :until 5050} "p/ended" {:loop "r2" :until 1030}} (store/leases s))
            "the lease unexpired at the stop gets the time it had left; the other is left to lapse")
        (is (= 1100 (get-in (store/state s "p/live") [:review-claim :lease-until])) "the log is not written")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try (is (= {:loop "r1" :until 5050} (store/lease s "p/live")) "control keeps the resumed lease")
           (is (= 0 (resume! s 6000 7000)) "a stop after every lease ended resumes none")
           (finally (store/close s))))))

(deftest a-log-that-holds-a-moved-chat-opens-and-goes-on
  ;; A release from before nido's runtime let a chat outlive its Session's down on another Session,
  ;; and wrote so in its rows: `older` adds them as it did. This one reads that log and adds to it.
  (let [home (temp-home) k "session:p/i"
        enc  (fn [id s] {:id id :class :session :owner {:kind :session :id s}})
        rows @#'facts/event-rows
        rows-of (fn [fam] (keep #(when (= fam (:rel %)) (:row %)) (mapcat :changes (txs home))))
        older (fn [extra f]
                (with-redefs-fn {#'facts/event-rows
                                 (fn [& args] (map (fn [[fam row]] [fam (merge row (get extra fam))]) (apply rows args)))}
                  f))
        came {:from {:session "session:p/j" :left-at 36} :dirs ["/a"] :windows [{:since 15 :conversations #{"c"}}]}]
    (let [s (store/open (db-of home))]
      (try
        (commit! s k "k0" {:command :open-session :session {:id k :project "p" :instance-id "i"}} :now 10)
        (commit! s k "k1" {:command :open-chat-enclosure :enclosure (enc "e1" k)} :now 20)
        (older {:session-down {:chat :kept}}
               #(commit! s k "k2" {:command :commit-session-down} :now 30))
        (older {:chat-enclosure {:moved came}}
               #(commit! s k "k3" {:command :open-chat-enclosure :enclosure (enc "e2" k)} :now 40))
        (commit! s k "k4" {:command :record-chat-conversation :conversation "c"} :now 45)
        (finally (store/close s))))
    (is (= [:kept] (keep :chat (rows-of :session-down))) "the log holds the older row")
    (is (= [came] (keep :moved (rows-of :chat-enclosure))))
    (let [s (store/open (db-of home))]
      (try
        (is (= "e2" (:id (d/session-chat-enclosure (store/state s k)))) "the chat that came runs until the next down")
        (is (= #{"c"} (d/session-chat-conversations (store/state s k))))
        (commit! s k "k5" {:command :commit-session-down} :now 50)
        (is (nil? (d/session-chat-enclosure (store/state s k))))
        (commit! s k "k6" {:command :open-chat-enclosure :enclosure (enc "e3" k)} :now 60)
        (finally (store/close s))))
    (let [r (store/open-reader (db-of home))]
      (try
        (let [st (store/state r k)]
          (is (= 50 (:down-at st)))
          (is (= ["e1" "e2" "e3"] (map (comp :id :enclosure) (:chat-enclosures st))))
          (is (= "e3" (:id (d/session-chat-enclosure st)))))
        (finally (store/close r))))))

(deftest a-value-this-release-cannot-fold-is-a-refusal-the-store-names
  (let [home (temp-home)]
    (let [s (store/open (db-of home))]
      (commit! s "w" "k1" {:command :open-unit :unit "u1" :goal "g" :project "p"})
      (store/close s))
    (with-redefs [nido.core.fold/apply-row (fn [_ _] (throw (IllegalArgumentException. "No matching clause: :brand-new")))]
      (let [e (try (store/close (store/open (db-of home))) nil (catch Exception e e))]
        (is (= :unfoldable (:refused (ex-data e))) (pr-str e))
        (is (re-find #"position 1: No matching clause: :brand-new" (str (ex-message e))))))
    (with-redefs [nido.core.fold/apply-row (fn [_ _] (throw (IllegalArgumentException. "No matching clause: :brand-new")))]
      (is (= {:refused :unfoldable :pos 1}
             (ex-data (try (store/history (db-of home) "w" conj []) (catch Exception e e))))
          "its history says so too"))
    (with-redefs [nido.core.fold/apply-row (fn [_ _] (throw (java.io.IOException. "disk")))]
      (is (nil? (:refused (ex-data (try (store/close (store/open (db-of home))) nil (catch Exception e e)))))
          "a disk that fails is no refusal"))))
