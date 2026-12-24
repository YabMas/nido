(ns nido.core.accounting-control-test
  "The AccountingRows control keeps: a function of the log through the position `accounted`
   names. Whatever was written when — a crash between the log's append and control's write, a
   write control refused, a release that kept them in memory and wrote none — a store opened
   again holds exactly the rows a clean fold of its log gives, no amendment counted twice."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.store :as store]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-home [] (str (.getCanonicalFile (io/file (str (Files/createTempDirectory "nido-acct-" (make-array FileAttribute 0)))))))

(defn- db-of [home] (str home "/core/core.db"))

(defn- commit!
  "Decide `command` against `ws`'s stored state and commit it under `key` at epoch ms `now`, as the
   writer does; answers the refusal, or nil."
  [s ws key command now]
  (let [[state events refused] (d/step (store/state s ws) (assoc command :now now :stream ws))]
    (store/commit! s [{:key key :ws ws :events (or events []) :state state
                       :outcome (if refused {:refused refused} {:events (vec events)})}])
    refused))

(def ^:private ws "p/w")

(defn- commit-all!
  "Commit `commands` ({:key :command :now}) in order, each admitted."
  [s commands]
  (doseq [{:keys [key command now]} commands]
    (is (nil? (commit! s ws key command now)) key)))

(defn- job-run
  "A client Job `j` opened, admitted and failed — its row folded with no meter — at `t`."
  [j t]
  [{:key (str "open/" j) :now t
    :command {:command :open-job :job j :owner {:kind :workstream :id ws} :type :review-judge
              :budget-ms 60000 :spec {:cwd "/w"}}}
   {:key (str "admit/" j) :now (+ t 1) :command {:command :admit-job :job j}}
   {:key (str "outcome/" j) :now (+ t 2) :command {:command :record-outcome :job j :attempt 1 :outcome :failed}}])

(defn- metered
  "A meter of Job `j`'s Attempt 1 arriving after its row was folded: it amends that row."
  [j t tokens]
  [{:key (str "meter/" j) :now t
    :command {:command :record-outcome :job j :attempt 1 :outcome :failed
              :measured {:tokens {"m" {:input tokens}} :conversation (str "conv-" j)}}}])

(def ^:private created
  [{:key "create" :now 1 :command {:command :create-workstream :identity {:project :p :created-at "2026-12-15"}}}])

(defn- rows [s] (store/accounting s 0 Long/MAX_VALUE))

(defn- control [s q & args]
  (jdbc/execute! (:control s) (into [q] args) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- through [s] (:through (first (control s "SELECT through FROM accounted WHERE id = 1"))))

(defn- clean-rows
  "The rows a store opened afresh over `home`'s log alone — its control store never written —
   holds: the clean fold."
  [home]
  (let [fresh (temp-home)
        core (io/file fresh "core")]
    (.mkdirs core)
    ;; a log a store still holds open keeps its newest transactions in its WAL
    (doseq [f ["murmur.db" "murmur.db-wal"] :when (.exists (io/file home "core" f))]
      (io/copy (io/file home "core" f) (io/file core f)))
    (let [blobs (io/file home "core" "blobs")]
      (doseq [^java.io.File f (file-seq blobs) :when (.isFile f)]
        (let [to (io/file core "blobs" (str (.relativize (.toPath blobs) (.toPath f))))]
          (.mkdirs (.getParentFile to))
          (io/copy f to))))
    (let [s (store/open (db-of fresh))]
      (try (rows s) (finally (store/close s))))))

(defn- tokens-of [rs j] (get-in (first (filter #(= j (:job %)) rs)) [:conversations]))

(deftest a-crash-between-the-logs-append-and-controls-write-is-caught-up-on-open
  (let [home (temp-home)]
    (let [s (store/open (db-of home))]
      (try
        (commit-all! s (concat created (job-run "j1" 10)))
        (is (= 1 (count (control s "SELECT * FROM accounting"))) "held in control as it commits")
        ;; the process dies after the log's appends, before control's write: nothing reaches it
        (with-redefs-fn {#'store/account! (fn [& _] (throw (ex-info "killed" {})))}
          #(commit-all! s (concat (metered "j1" 100 5) (job-run "j2" 200))))
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= (clean-rows home) (rows s)) "reopened, the rows are the clean fold's")
        (is (= {"conv-j1" {"m" {:input 5}}} (tokens-of (rows s) "j1")) "the late meter counted once")
        (is (= (:last @(:db s)) (through s)) "control holds them through the log's last position")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try (is (= {"conv-j1" {"m" {:input 5}}} (tokens-of (rows s) "j1")) "and once again on the next open")
           (finally (store/close s))))))

(deftest a-write-control-refused-is-made-by-the-next-commit-oldest-first
  (let [real @#'store/account!
        refuse? (atom false)]
    (with-redefs-fn {#'store/account! (fn [& args] (if @refuse? (throw (ex-info "disk full" {})) (apply real args)))}
      (fn []
        (let [home (temp-home)
              s (store/open (db-of home))]
          (try
            (commit-all! s created)
            (reset! refuse? true)
            (commit-all! s (job-run "j1" 10))
            (is (empty? (control s "SELECT * FROM accounting")) "control refused it")
            (is (= ["j1"] (map :job (rows s))) "the row is read pending meanwhile")
            (reset! refuse? false)
            ;; the meter amends a row only the pending write makes: written first, it is found
            (commit-all! s (metered "j1" 100 7))
            (is (= {"conv-j1" {"m" {:input 7}}}
                   (tokens-of (map (fn [r] (read-string (:row r))) (control s "SELECT row FROM accounting")) "j1"))
                "the pending row written, then the amendment applied to it")
            (is (empty? (:pending @(:db s))))
            (is (= (:last @(:db s)) (through s)))
            (is (= (clean-rows home) (rows s)))
            (finally (store/close s))))))))

(deftest a-release-that-wrote-no-rows-is-caught-up
  ;; An older release keeps AccountingRows in memory and writes none to control: rolled back to,
  ;; it moves the log past control's position, an amendment included.
  (let [home (temp-home)]
    (let [s (store/open (db-of home))]
      (try (commit-all! s (concat created (job-run "j1" 10)))
           (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (with-redefs-fn {#'store/flush-accounting! (fn [_ db] db)}
          #(commit-all! s (concat (metered "j1" 100 3) (job-run "j2" 200))))
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= (clean-rows home) (rows s)))
        (is (= ["j1" "j2"] (map :job (rows s))))
        (is (= {"conv-j1" {"m" {:input 3}}} (tokens-of (rows s) "j1")))
        (finally (store/close s))))))

(deftest a-reader-reads-what-is-pending-and-writes-no-control
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit-all! s (concat created (job-run "j1" 10)))
      (with-redefs-fn {#'store/flush-accounting! (fn [_ db] db)}
        #(commit-all! s (concat (metered "j1" 100 4) (job-run "j2" 200))))
      (let [before [(through s) (control s "SELECT ws, ref, row FROM accounting ORDER BY ref")]
            r (store/open-reader (db-of home))]
        (try
          (is (= ["j1" "j2"] (map :job (rows r))) "the rows past control's position, read pending")
          (is (= {"conv-j1" {"m" {:input 4}}} (tokens-of (rows r) "j1")) "an amendment pending laid over control's row")
          (is (= (clean-rows home) (rows r)))
          (is (= before [(through s) (control s "SELECT ws, ref, row FROM accounting ORDER BY ref")])
              "and control is as it was")
          (finally (store/close r))))
      (finally (store/close s)))))

(deftest a-reader-answers-the-fold-of-the-log-it-opened
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit-all! s (concat created (job-run "j1" 10)))
      (let [r (store/open-reader (db-of home))]
        (try
          (let [seen (rows r)]
            (commit-all! s (concat (metered "j1" 100 5) (job-run "j2" 200)))
            (is (= 2 (count (rows s))) "the writer's control moved on")
            (is (= seen (rows r)) "no row or amendment the writer committed after it opened")
            (is (= ["j1"] (map :job (rows r))))
            (is (empty? (tokens-of (rows r) "j1"))))
          (finally (store/close r))))
      (finally (store/close s)))))

(deftest a-command-is-found-by-its-key-in-the-log
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit-all! s created)
      (is (= 1 (store/command-position s "create")))
      (is (= [:workstream-created] (map :event (:events (store/command-outcome s "create")))))
      (is (nil? (store/command-position s "never")))
      (is (nil? (store/command-outcome s "never")))
      (is (not (contains? @(:db s) :cmds)) "no key is held in memory")
      (finally (store/close s)))))

(deftest accounting-reads-wait-on-no-commit
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit-all! s (concat created (job-run "j1" 10)))
      (let [held (promise) release (promise)
            holder (future (locking (:lock s) (deliver held true) @release))]
        @held
        (try
          (is (= ["j1"] (map :job (deref (future (rows s)) 60000 ::waited)))
              "read while a commit holds the store's lock")
          (finally (deliver release true) @holder)))
      (testing "a prefix is read by the database: another stream's rows are never decoded"
        (jdbc/execute! (:control s) ["INSERT INTO accounting(ws, ref, type, ended_at, row) VALUES ('q/other', 'x', 'agent', 50, '{:not edn')"])
        (is (= ["j1"] (map :job (store/accounting s 0 Long/MAX_VALUE ws)))))
      (testing "nor is another stream's row a pending meter amends"
        (swap! (:db s) (fn [{:keys [last] :as db}]
                         (update db :pending assoc (inc last)
                                 [["q/other" {:event :job-metered :job "x" :attempt 1}]])))
        (is (= ["j1"] (map :job (store/accounting s 0 Long/MAX_VALUE ws)))))
      (finally (store/close s)))))

(deftest a-job-id-with-a-row-is-recorded
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit-all! s (concat created (job-run "j1" 10)))
      (is (store/job-recorded? s ws "j1") "its row is in control")
      (is (not (store/job-recorded? s ws "j2")))
      (with-redefs-fn {#'store/flush-accounting! (fn [_ db] db)}
        #(commit-all! s (job-run "j2" 200)))
      (is (store/job-recorded? s ws "j2") "its row pending")
      (let [r (store/open-reader (db-of home))]
        (try (is (every? #(store/job-recorded? r ws %) ["j1" "j2"]) "a reader folds them itself")
             (finally (store/close r))))
      (finally (store/close s)))))
