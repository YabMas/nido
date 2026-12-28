(ns nido.platform.admission-protocol-test
  "What the declared gate protocol version means: the files a start writes in the gate's directory
   and how each is read (`admission/gate-protocol`). Releases of different revisions run on one
   machine at once and share a gate directory exactly when they declare the same version, so a
   revision that writes or reads these files differently deletes or misreads the other's live
   leases.

   Version 2 tells a start's life by the lock its taker holds on `<id>.lock`, or by its Enclosure;
   version 1 told it by pids and cgroups, and its directory is never opened by this one.

   A failure here is therefore not repaired by editing the expectation: declare the next version in
   `admission/gate-protocol`, then restate what it pins. The expectations may be edited under one
   version only while no revision declaring that version has been released."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.admission :as admission])
  (:import
   [java.nio.channels FileChannel]
   [java.nio.file OpenOption StandardOpenOption]))

(def ^:private pinned-version
  "The version everything below states."
  2)

(def ^:private GiB (* 1024 1024 1024))
(def ^:private root (atom nil))
(def ^:private available (atom nil))

(def ^:private live-enclosures
  "The Enclosures the stubbed kernel says hold a process."
  (atom #{}))

(use-fixtures :each
  (fn [f]
    (let [d (fs/create-temp-dir {:prefix "nido-admission-protocol"})]
      (reset! root (str (fs/create-dirs (fs/path d "gate"))))
      (reset! available (* 64 GiB))
      (reset! live-enclosures #{})
      (reset! @#'admission/entered nil)
      (try
        (with-redefs-fn {#'admission/*root*            (fn [] @root)
                         #'admission/*log-root*        (fn [] (fs/path d "log"))
                         #'admission/*own-unit*        (constantly nil)
                         #'admission/*read-host*       (fn [] {:available-bytes @available :total-bytes (* 64 GiB) :pressure 0.0
                                                               :processes [] :load 0.0 :cores 14})
                         #'admission/*read-cost-table* (constantly {:light {:kind :light :peak-bytes GiB}})
                         #'admission/*inherited-lease* (constantly nil)
                         #'admission/*own-cgroup*      (constantly nil)
                         #'admission/*own-tag*         (constantly nil)
                         #'admission/*cgroup-of*       (constantly nil)
                         #'admission/*own-host*        (constantly "here")
                         #'admission/*terminal?*       (constantly false)
                         #'admission/foreign?          (fn [c] (= "foreign" (:enclosure c)))
                         #'admission/*read-container*  (fn [c] {:live? (contains? @live-enclosures (:enclosure c))})}
          f)
        (finally
          (reset! @#'admission/entered nil)
          (doseq [id (keys @@#'admission/held)] (admission/release! {:id id}))
          (doseq [id (keys @@#'admission/locks)] (#'admission/drop-lock! id))
          (fs/delete-tree d))))))

(def ^:private take-a-new-version
  "the gate protocol changed: declare the next admission/gate-protocol, then restate what it pins")

(deftest these-pins-state-the-declared-version
  (is (= pinned-version @#'admission/gate-protocol)
      "restate every expectation here for the version the code declares")
  (is (not-any? #{(#'admission/gate-dir pinned-version)} ["/tmp/nido-admission" "/tmp/nido-admission-v1"])
      "in a directory neither unversioned nor version 1 code opens"))

;; ── what a start writes ──────────────────────────────────────────────────────

(defn- files [] (set (map (comp str fs/file-name) (fs/list-dir @root))))

(defn- written
  "The description of start `id` as its file holds it, unparsed by admission: every value that
   differs from run to run replaced by what it is — this process, a moment, the start's id."
  [id]
  (let [ph    (java.lang.ProcessHandle/current)
        pid   (.pid ph)
        start (some-> ph .info .startInstant (.orElse nil) .toEpochMilli)
        now   (System/currentTimeMillis)]
    (update-vals (edn/read-string (slurp (str (first (filter fs/exists? (map #(fs/path @root (str id %))
                                                                             [".edn" ".pool"]))))))
                 (fn norm [v]
                   (cond (map? v)                              (update-vals v norm)
                         (= pid v)                             ::pid
                         (and start (= start v))               ::process-start
                         (= id v)                              ::id
                         (and (int? v) (< (- now 60000) v) (<= v now)) ::moment
                         :else                                 v)))))

(def ^:private admitted
  {:id ::id :state :admitted :kind :light :holder ::pid :holder-start ::process-start :host "here" :class :unit
   :arrival ::moment :nested-in nil :request-bytes GiB :admitted-at ::moment})

(deftest the-files-a-start-writes
  (testing "admitted: a description and the lock file its taker holds, named by its id, beside the gate's lock"
    (let [{:keys [id] :as lease} (admission/admit! :light {:class :unit})
          while-taken #{"gate.lock" (str id ".edn") (str id ".lock")}]
      (is (re-matches #"\d+-\d+-\d+-[0-9a-f]{16}" id) "no other container's pid makes the same one")
      (is (= while-taken (files)) take-a-new-version)
      (is (= admitted (written id)) take-a-new-version)
      (testing "awaiting the Enclosure its work is to run in"
        (admission/contain! lease {:enclosure "enc" :awaiting? true})
        (is (= (assoc admitted :awaits {:enclosure "enc"} :awaited-at ::moment) (written id)) take-a-new-version))
      (testing "its work begun there"
        (reset! live-enclosures #{"enc"})
        (admission/began! "enc")
        (is (= (assoc admitted :awaits {:enclosure "enc"} :awaited-at ::moment :began-at ::moment) (written id))
            take-a-new-version)
        (is (= while-taken (files)) take-a-new-version))
      (testing "contained: its life is the Enclosure's, and its taker's lock is gone"
        (admission/contain! lease {:enclosure "enc"})
        (is (= (assoc admitted :container {:enclosure "enc"} :contained-at ::moment) (written id))
            take-a-new-version)
        (is (= #{"gate.lock" (str id ".edn")} (files)) take-a-new-version))))
  (testing "waiting under a key, then admitted with its CPU and the excess it takes of its parent's"
    (fs/delete-tree @root) (fs/create-dirs @root)
    (let [parent (admission/admit! :light {:class :unit :cpu 100})]
      (reset! available 0)
      (is (contains? (admission/try-admit! :light {:key "job" :cpu 300 :class :unit :nested-in (:id parent)})
                     :starved))
      (let [id      (first (remove #{(:id parent)} (keep #(second (re-matches #"(.*)\.edn" %)) (files))))
            waiting (-> admitted
                        (dissoc :admitted-at)
                        (assoc :state :waiting :key "job" :cpu 300 :nested-in (:id parent) :asked-at ::moment))]
        (is (= waiting (written id)) take-a-new-version)
        (is (contains? (files) (str id ".lock")) (str take-a-new-version " — its place is held by its lock too"))
        (reset! available (* 64 GiB))
        (is (= id (:id (admission/try-admit! :light {:key "job" :cpu 300 :class :unit :nested-in (:id parent)})))
            "asked again, it takes up the description it left")
        (is (= (-> waiting (dissoc :asked-at) (assoc :state :admitted :admitted-at ::moment :excess 200))
               (written id))
            take-a-new-version)))))

(deftest what-a-process-that-enters-writes
  (let [allocation @#'admission/allocation]
    (with-redefs-fn {#'admission/allocation (constantly nil)}
      #(is (= :admitted (admission/enter! :light {:owner {:kind :verb :id "x"} :class :unit}))))
    (let [id (allocation)]
      (is (= (assoc admitted :container {:pid ::pid :start ::process-start} :contained-at ::moment) (written id))
          (str take-a-new-version " — a verb's own start names the process it is"))
      (testing "and, while it waits for what another start may have to end for, a mark beside it"
        (admission/stand-aside
         (fn [_]
           (is (= 1 (count (filter #(re-matches (re-pattern (str id "~[0-9a-f-]+\\.aside")) %) (files))))
               take-a-new-version)))
        (is (= #{"gate.lock" (str id ".edn") (str id ".lock")} (files)) "gone once it no longer waits")))))

(deftest what-a-process-that-reserves-for-its-containers-writes
  (with-redefs-fn {#'admission/*read-pool* (constantly {:limit-bytes nil :used-bytes nil})}
    (fn []
      (let [{:keys [id]} (admission/reserve-container! {:memory-bytes GiB :class :unit})]
        (is (= (assoc admitted :kind :container :pool "containers") (written id))
            (str take-a-new-version " — it names the pool it draws on, and holds by its taker's lock"))
        (is (= #{(str id ".pool") (str id ".lock")} (set (filter #(str/starts-with? % id) (files))))
            (str take-a-new-version " — in a file code from before pools, which reads every .edn file here, never opens"))))))

;; ── how each file is read ────────────────────────────────────────────────────

(defn- another-s-lock
  "Hold the lock on file `n` of the gate as another process would — by a channel admission does not
   know of — and answer the channel."
  ^FileChannel [n]
  (doto (FileChannel/open (.toPath (fs/file @root n))
                          (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
    (.lock)))

(defn- read-back
  "What reading the gate makes of one file holding `text`, its lock file `lock`ed — :held by another
   process, :free, or :none: the description it reads, `[:untested description]` where it holds only
   because its lock cannot be tested, `:deleted`, with its lock file, or `:unparsed` where it is left
   and named."
  [text lock]
  (let [f  (fs/path @root "s.edn")
        l  (fs/path @root "s.lock")
        ch (case lock :held (another-s-lock "s.lock") :free (do (spit (str l) "") nil) :none nil)]
    (try
      (spit (str f) text)
      (let [{:keys [records unparsed]} (#'admission/read-descriptions)
            rec   (first records)
            left? (fs/exists? f)]
        (cond rec                                 (cond->> (dissoc rec ::admission/reading)
                                                    (get-in rec [::admission/reading :untested?]) (vector :untested))
              (and left? (= ["s.edn"] unparsed))  :unparsed
              (not (or left? (seq unparsed) (fs/exists? l))) :deleted
              :else                               [:unexpected records unparsed left?]))
      (finally (some-> ch .close)
               (fs/delete-if-exists f)
               (fs/delete-if-exists l)))))

(def ^:private base
  {:id "s" :state :admitted :kind :light :holder 1001 :holder-start 5 :host "there" :class :unit :arrival 7
   :nested-in nil :request-bytes 1024 :admitted-at 8})

(deftest what-holds-each-kind-of-start
  (is (= {:waiting            #{:lock}
          :waiting-asked      #{:lock :grace}
          :process            #{:lock}
          :unplaced           #{:lock :job-end}
          :reservation        #{:lock}
          :awaiting-enclosure #{:enclosure :lock :grace :job-end}
          :began              #{:enclosure :grace :job-end}
          :foreign-enclosure  #{:lock :job-end}
          :enclosure          #{:enclosure}}
         (update-vals admission/lease-ends :held-by))
      take-a-new-version))

(deftest how-a-description-is-read
  (reset! live-enclosures #{"enc"})
  (let [now   (System/currentTimeMillis)
        ago   #(- now %)
        reads (fn [m lock] (let [r (read-back (pr-str m) lock)]
                             (cond (= m r) :as-written (= [:untested m] r) :untested :else r)))
        ;; as its taker lives, is gone, and cannot be told
        by-lock (fn [m] (mapv #(reads m %) [:held :free :none]))
        its-taker-s [:as-written :deleted :untested]
        whatever    [:as-written :as-written :as-written]
        nothing     [:deleted :deleted :deleted]]
    (testing "a waiting start holds while its taker's lock does, and its dispatcher keeps asking"
      (let [w (-> base (dissoc :admitted-at) (assoc :state :waiting))]
        (is (= its-taker-s (by-lock w)) take-a-new-version)
        (is (= its-taker-s (by-lock (assoc w :wants ["other"] :uncosted true :endless true))) take-a-new-version)
        (is (= its-taker-s (by-lock (assoc w :pool "containers"))) take-a-new-version)
        (is (= its-taker-s (by-lock (assoc w :key "job" :cpu 300 :asked-at (ago 20000)))) take-a-new-version)
        (is (= nothing (by-lock (assoc w :key "job" :asked-at (ago 30001)))) take-a-new-version)))
    (testing "an admitted one naming no Enclosure, while its taker's lock is held — never by a pid"
      (is (= its-taker-s (by-lock (assoc base :cpu 300 :excess 200 :key "job"))) take-a-new-version)
      (is (= its-taker-s (by-lock (assoc base :pool "containers"))) take-a-new-version)
      (is (= its-taker-s (by-lock (assoc base :container {:pid 1001 :start 5 :tag "t"} :contained-at 9)))
          take-a-new-version))
    (testing "one in an Enclosure, while that has a process, whatever its lock says"
      (is (= whatever (by-lock (assoc base :container {:enclosure "enc"} :contained-at 9))) take-a-new-version)
      (is (= nothing (by-lock (assoc base :container {:enclosure "gone"} :contained-at 9))) take-a-new-version))
    (testing "one awaiting an Enclosure: that, else its taker's lock, else a minute from when it was named"
      (let [a (assoc base :awaits {:enclosure "gone"} :awaited-at (ago 60001))]
        (is (= whatever (by-lock (assoc a :awaits {:enclosure "enc"}))) take-a-new-version)
        (is (= its-taker-s (by-lock a)) take-a-new-version)
        (is (= :as-written (reads (assoc a :awaited-at (ago 40000)) :free))
            (str take-a-new-version " — within the grace"))
        (testing "one whose process was started, no longer by its taker's"
          (is (= whatever (by-lock (assoc a :awaits {:enclosure "enc"} :began-at 9))) take-a-new-version)
          (is (= whatever (by-lock (assoc a :began-at (ago 40000)))) take-a-new-version)
          (is (= nothing (by-lock (assoc a :began-at (ago 60001)))) take-a-new-version))
        (testing "one no driver here made, by its taker's lock alone"
          (is (= its-taker-s (by-lock (assoc a :awaits {:enclosure "foreign"} :awaited-at (ago 1000) :began-at (ago 1000))))
              take-a-new-version))))
    (testing "a description in no known shape orders nothing, and is never deleted"
      (doseq [text ["not edn {" "[]" (pr-str (dissoc base :request-bytes)) (pr-str (assoc base :state :done))
                    (pr-str (assoc base :container {:cgroup "enc"})) (pr-str (assoc base :class :urgent))
                    (pr-str (assoc base :cpu "300")) (pr-str (assoc base :host 1))
                    (pr-str (assoc base :awaits {:pid 1001}))]]
        (is (= :unparsed (read-back text :free)) (str take-a-new-version " " text))))
    (testing "what the reader does not know is dropped, and a missing class is the last one"
      (is (= base (read-back (pr-str (assoc base :new-field 1)) :held)) take-a-new-version)
      (is (= (assoc base :class :background) (read-back (pr-str (dissoc base :class)) :held)) take-a-new-version))))

(deftest how-a-mark-is-read
  (let [mark   "s~m.aside"
        aside? (fn []
                 (spit (str (fs/path @root "s.edn")) (pr-str base))
                 (with-open [_ (another-s-lock "s.lock")]
                   (true? (::admission/aside (first (:records (#'admission/read-descriptions)))))))]
    (with-open [_ (another-s-lock mark)]
      (is (aside?) (str take-a-new-version " — the lease a live process's mark names owes nothing unspent")))
    (is (not (aside?)) (str take-a-new-version " — one whose maker is gone marks nothing"))
    (is (not (fs/exists? (fs/path @root mark))) (str take-a-new-version " — and is deleted"))))

(deftest what-a-start-cut-off-as-it-was-taken-leaves-is-deleted-by-the-next
  (spit (str (fs/path @root "gone.lock")) "")
  (spit (str (fs/path @root "gone.edn.tmp")) "{")
  (with-open [_ (another-s-lock "taken.lock")]
    (let [{:keys [id]} (admission/admit! :light {:class :unit})]
      (is (= #{"gate.lock" "taken.lock" (str id ".edn") (str id ".lock")} (files))
          (str take-a-new-version " — a lock another process holds is left")))))
