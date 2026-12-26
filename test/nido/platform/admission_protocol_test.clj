(ns nido.platform.admission-protocol-test
  "What the declared gate protocol version means: the files a start writes in the gate's directory
   and how each is read (`admission/gate-protocol`). Releases of different revisions run on one
   host at once and share a gate directory exactly when they declare the same version, so a
   revision that writes or reads these files differently deletes or misreads the other's live
   leases.

   A failure here is therefore not repaired by editing the expectation: declare the next version in
   `admission/gate-protocol`, then restate what it pins. The expectations may be edited under one
   version only while no revision declaring that version has been released."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.admission :as admission]
   [nido.platform.launch :as launch]))

(def ^:private pinned-version
  "The version everything below states."
  1)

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
                         #'admission/*read-host*       (fn [] {:available-bytes @available :pressure 0.0
                                                               :processes [] :load 0.0 :cores 14})
                         #'admission/*read-cost-table* (constantly {:light {:kind :light :peak-bytes GiB}})
                         #'admission/*inherited-lease* (constantly nil)
                         #'admission/*own-cgroup*      (constantly nil)
                         #'admission/*own-tag*         (constantly nil)
                         #'admission/*cgroup-of*       (constantly nil)
                         #'admission/*read-container*  (fn [c] {:live? (contains? @live-enclosures
                                                                                  (or (:enclosure c) (:cgroup c)))})}
          f)
        (finally
          (reset! @#'admission/entered nil)
          (doseq [id (keys @@#'admission/held)] (admission/release! {:id id}))
          (fs/delete-tree d))))))

(def ^:private take-a-new-version
  "the gate protocol changed: declare the next admission/gate-protocol, then restate what it pins")

(deftest these-pins-state-the-declared-version
  (is (= pinned-version @#'admission/gate-protocol)
      "restate every expectation here for the version the code declares"))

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
  {:id ::id :state :admitted :kind :light :holder ::pid :holder-start ::process-start :class :unit
   :arrival ::moment :nested-in nil :request-bytes GiB :admitted-at ::moment})

(deftest the-files-a-start-writes
  (testing "admitted: one description named by its id, beside the gate's lock"
    (let [{:keys [id] :as lease} (admission/admit! :light {:class :unit})]
      (is (re-matches #"\d+-\d+-\d+" id))
      (is (= #{"gate.lock" (str id ".edn")} (files)) take-a-new-version)
      (is (= admitted (written id)) take-a-new-version)
      (testing "awaiting the Enclosure its work is to run in"
        (admission/contain! lease {:enclosure "enc" :awaiting? true :starter {:pid 1001 :start 5}})
        (is (= (assoc admitted :awaits {:enclosure "enc"} :awaited-at ::moment :awaited-by {:pid 1001 :start 5})
               (written id))
            take-a-new-version))
      (testing "its work begun there"
        (reset! live-enclosures #{"enc"})
        (admission/began! "enc" {:pid 1002 :start 6})
        (is (= (assoc admitted :awaits {:enclosure "enc"} :awaited-at ::moment
                      :awaited-by {:pid 1002 :start 6} :began-at ::moment)
               (written id))
            take-a-new-version))
      (testing "contained"
        (admission/contain! lease {:enclosure "enc"})
        (is (= (assoc admitted :container {:enclosure "enc"} :contained-at ::moment) (written id))
            take-a-new-version))
      (is (= #{"gate.lock" (str id ".edn")} (files)) "and it never writes another file")))
  (testing "waiting under a key, then admitted with its CPU and the excess it takes of its parent's"
    (fs/delete-tree @root) (fs/create-dirs @root)
    (let [parent (admission/admit! :light {:class :unit :cpu 100})]
      (reset! available 0)
      (is (contains? (admission/try-admit! :light {:key "job" :cpu 300 :class :unit :nested-in (:id parent)})
                     :starved))
      (let [id (first (remove #{(:id parent)} (keep #(second (re-matches #"(.*)\.edn" %)) (files))))
            waiting (-> admitted
                        (dissoc :admitted-at)
                        (assoc :state :waiting :key "job" :cpu 300 :nested-in (:id parent) :asked-at ::moment))]
        (is (= waiting (written id)) take-a-new-version)
        (reset! available (* 64 GiB))
        (is (= id (:id (admission/try-admit! :light {:key "job" :cpu 300 :class :unit :nested-in (:id parent)})))
            "asked again, it takes up the description it left")
        (is (= (-> waiting (dissoc :asked-at) (assoc :state :admitted :admitted-at ::moment :excess 200))
               (written id))
            take-a-new-version))))
  (testing "a wrapper's own start names the process it is"
    (let [{:keys [id]} (admission/admit! :light {:class :unit :container :self :nest? false})]
      (is (= (assoc admitted :container {:pid ::pid :start ::process-start} :contained-at ::moment)
             (written id))
          take-a-new-version)))
  (testing "a container's reservation names the pool it draws on and the process that runs it"
    (with-redefs-fn {#'admission/*read-pool* (constantly {:limit-bytes nil :used-bytes nil})}
      (fn []
        (let [pid (.pid (java.lang.ProcessHandle/current))
              {:keys [id]} (admission/reserve-container! {:pid pid :memory-bytes GiB :class :unit})]
          (is (= (assoc admitted :kind :container :pool "containers"
                        :container {:pid ::pid :start ::process-start} :contained-at ::moment)
                 (written id))
              take-a-new-version)
          (is (= [(str id ".pool")] (filter #(str/starts-with? % id) (files)))
              "in a file code from before pools, which reads every .edn file here, never opens"))))))

(deftest the-shared-cpu-reading-a-start-writes
  (is (= "cpu-busy.reading" (str (fs/file-name (#'admission/cpu-busy-file))))
      (str take-a-new-version " — a name ending in .edn is read as a description, and deleted"))
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    (with-redefs [launch/sh! (fn [& _] {:exit 0 :out "x\n 1 2 3 10 10 50 5 5 5\n"})]
      (admission/measured-cpu-busy 14))
    (is (= #{"cpu-busy.lock" "cpu-busy.reading"} (files)) take-a-new-version)
    (let [r (edn/read-string (slurp (str (fs/path @root "cpu-busy.reading"))))]
      (is (= {:cores 7.0 :last 7.0} (dissoc r :at)) take-a-new-version)
      (is (int? (:at r)) take-a-new-version))))

;; ── how each file is read ────────────────────────────────────────────────────

(defn- read-back
  "What reading the gate makes of one file holding `text`, process 1001 alive and every other dead:
   the description it reads, `:deleted`, or `:unparsed` where it is left and named."
  [text]
  (let [f (fs/path @root "s.edn")]
    (spit (str f) text)
    (let [{:keys [records unparsed]} (with-redefs-fn {#'admission/process-alive? (fn [pid _] (= 1001 pid))}
                                       #'admission/read-descriptions)
          left? (fs/exists? f)]
      (fs/delete-if-exists f)
      (cond (seq records)                            (dissoc (first records) ::admission/reading)
            (and left? (= ["s.edn"] unparsed))       :unparsed
            (and (not left?) (empty? unparsed))      :deleted
            :else                                    [:unexpected records unparsed left?]))))

(def ^:private base
  {:id "s" :state :admitted :kind :light :holder 1001 :holder-start 5 :class :unit :arrival 7
   :nested-in nil :request-bytes 1024 :admitted-at 8})

(deftest how-a-description-is-read
  (reset! live-enclosures #{"enc"})
  (let [now   (System/currentTimeMillis)
        ago   #(- now %)
        dead  (assoc base :holder 1002)
        reads (fn [m] (let [r (read-back (pr-str m))] (if (= m r) :as-written r)))]
    (testing "a waiting start holds while its process lives and its dispatcher keeps asking"
      (let [w (-> base (dissoc :admitted-at) (assoc :state :waiting))]
        (is (= :as-written (reads w)) take-a-new-version)
        (is (= :deleted (reads (assoc w :holder 1002))) take-a-new-version)
        (is (= :as-written (reads (assoc w :pool "containers" :container {:pid 1001 :start 5}))) take-a-new-version)
        (is (= :deleted (reads (assoc w :pool "containers" :container {:pid 1002 :start 5}))) take-a-new-version)
        (is (= :as-written (reads (assoc w :key "job" :cpu 300 :asked-at (ago 20000)))) take-a-new-version)
        (is (= :deleted (reads (assoc w :key "job" :asked-at (ago 30001)))) take-a-new-version)))
    (testing "an admitted one naming no container, while the process that took it lives"
      (is (= :as-written (reads (assoc base :cpu 300 :excess 200 :key "job" :pool "containers"))) take-a-new-version)
      (is (= :deleted (reads dead)) take-a-new-version))
    (testing "one naming a container, while that container lives, whoever took it"
      (doseq [c [{:pid 1001 :start 5} {:pid 1001 :start 5 :marker "m" :tag "t"} {:enclosure "enc"} {:cgroup "enc"}]]
        (is (= :as-written (reads (assoc dead :container c :contained-at 9))) (str take-a-new-version " " c)))
      (doseq [c [{:pid 1002 :start 5} {:enclosure "gone"} {:cgroup "gone"}]]
        (is (= :deleted (reads (assoc base :container c :contained-at 9))) (str take-a-new-version " " c))))
    (testing "one awaiting an Enclosure"
      (let [a (assoc dead :awaits {:enclosure "gone"} :awaited-at (ago 40000))]
        (is (= :as-written (reads (assoc a :awaits {:enclosure "enc"} :began-at 9))) take-a-new-version)
        (is (= :as-written (reads (assoc a :awaited-by {:pid 1001 :start 5}))) take-a-new-version)
        (is (= :deleted (reads (assoc a :awaited-by {:pid 1002 :start 5}))) take-a-new-version)
        (is (= :deleted (reads (assoc a :holder 1001 :began-at 9))) take-a-new-version)
        (is (= :as-written (reads (assoc a :holder 1001 :awaited-at (ago 60001)))) take-a-new-version)
        (is (= :as-written (reads a)) (str take-a-new-version " — within the grace"))
        (is (= :deleted (reads (assoc a :awaited-at (ago 60001)))) (str take-a-new-version " — past it"))))
    (testing "a description in no known shape orders nothing, and is never deleted"
      (doseq [text ["not edn {" "[]" (pr-str (dissoc base :request-bytes)) (pr-str (assoc base :state :done))
                    (pr-str (assoc base :container {:vm "x"})) (pr-str (assoc base :class :urgent))
                    (pr-str (assoc base :cpu "300"))]]
        (is (= :unparsed (read-back text)) (str take-a-new-version " " text))))
    (testing "what the reader does not know is dropped, and a missing class is the last one"
      (is (= base (read-back (pr-str (assoc base :new-field 1)))) take-a-new-version)
      (is (= (assoc base :class :background) (read-back (pr-str (dissoc base :class)))) take-a-new-version))))

(deftest a-process-is-the-one-a-description-names-by-its-start
  (let [ph    (java.lang.ProcessHandle/current)
        start (some-> ph .info .startInstant (.orElse nil) .toEpochMilli)
        same? #(#'admission/process-alive? (.pid ph) %)]
    (is (same? nil) take-a-new-version)
    (when start
      (is (same? start) take-a-new-version)
      (is (same? (+ start 1000)) take-a-new-version)
      (is (not (same? (+ start 1001))) take-a-new-version))))
