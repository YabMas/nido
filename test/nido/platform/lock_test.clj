(ns nido.platform.lock-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.lock :as lock]
   [nido.test.locks :as locks]))

(def ^:private tmp (atom nil))

(use-fixtures :each
  (fn [f]
    (let [d (fs/create-temp-dir {:prefix "nido-lock-test"})]
      (reset! tmp d)
      (with-redefs [lock/locks-dir (constantly (fs/path d "locks"))]
        (f))
      (fs/delete-tree d))))

(defn- dead-pid
  "A pid that is genuinely gone: run a process to completion and reuse its pid.
   A made-up number can collide with a live process and make a test lie."
  []
  (let [p (babashka.process/process {:out :string} "true")]
    @p
    (.pid ^java.lang.Process (:proc p))))

(deftest unheld-lock-has-no-holder
  (is (nil? (lock/holder "ci"))))

(deftest acquire-then-holder-names-this-process
  (is (true? (lock/acquire! "ci" "brian/feat-x" {})))
  (is (= (.pid (java.lang.ProcessHandle/current)) (:pid (lock/holder "ci"))))
  (is (= "brian/feat-x" (:label (lock/holder "ci"))))
  (lock/release! "ci"))

(deftest a-claim-is-never-visible-without-its-owner
  (testing "the instant the lock exists, it already says who holds it"
    ;; Creating the lock and recording the owner have to be ONE step. Were they
    ;; two, a caller arriving between them would see a lock with no owner, read
    ;; it as debris from a killed run, delete it, and claim — leaving two
    ;; processes both believing they hold it.
    (is (true? (lock/acquire! "ci" "mine" {})))
    (let [f (fs/file (fs/path (lock/locks-dir) "ci.lock"))
          owner (edn/read-string (slurp f))]
      (is (fs/exists? f))
      (is (= (.pid (java.lang.ProcessHandle/current)) (:pid owner))
          "the file must carry its owner from the moment it exists")
      (is (some? (:label owner)))
      (is (some? (:since owner))))
    (lock/release! "ci")))

(deftest a-lock-held-by-a-dead-process-reads-as-free
  (testing "debris from a killed run is not a lock"
    (fs/create-dirs (lock/locks-dir))
    (spit (fs/file (fs/path (lock/locks-dir) "ci.lock"))
          (pr-str {:pid (dead-pid) :label "killed-run" :since "2020-01-01T00:00:00Z"}))
    (is (nil? (lock/holder "ci")))
    (is (true? (lock/acquire! "ci" "next" {})))
    (is (= "next" (:label (lock/holder "ci"))))
    (lock/release! "ci")))

(deftest an-unparseable-lock-does-not-wedge-the-machine
  (testing "a half-written or corrupted lock reads as free rather than held"
    (fs/create-dirs (lock/locks-dir))
    (spit (fs/file (fs/path (lock/locks-dir) "ci.lock")) "{:pid ")
    (is (nil? (lock/holder "ci")))
    (is (true? (lock/acquire! "ci" "recovered" {})))
    (lock/release! "ci")))

(deftest the-same-process-may-re-enter
  (testing "a command composed by another command must not deadlock on its own lock"
    (let [heard (atom nil)]
      (is (true? (lock/acquire! "ci" "outer" {})))
      (is (true? (lock/acquire! "ci" "inner" {:wait-ms 0 :on-wait #(reset! heard %)})))
      (is (nil? @heard) "no wait happens when the lock is already ours")
      (lock/release! "ci")
      (lock/release! "ci"))))

(deftest with-lock-releases-even-when-the-body-throws
  (is (thrown? Exception
               (lock/with-lock* "ci" "boom" {} (fn [] (throw (ex-info "boom" {}))))))
  (is (nil? (lock/holder "ci")) "the lock must not survive a throwing body"))

(defn- write-owner! [lock-name owner]
  (fs/create-dirs (lock/locks-dir))
  (spit (str (fs/path (lock/locks-dir) (str lock-name ".lock"))) (if (string? owner) owner (pr-str owner))))

(defn- raced
  "What came of three processes that take the lock named for each of `rounds` rounds at the same
   moment, each round's file saying `debris` first: {:doubles, how often two held one at once;
   :refused, how often one was told that another holds it}."
  [rounds debris]
  (let [in    (str (fs/create-temp-dir {:dir @tmp :prefix "in"}))
        ready #(fs/path in (str "ready-" %))
        go    (str (fs/path in "go"))
        until (+ (System/currentTimeMillis) 60000)
        form  (fn [i]
                (list 'let ['in in 'go go 'rounds rounds 'ready (str (ready i))]
                  '(do
                     (spit ready "")
                     (while (not (fs/exists? go)) (Thread/sleep 5))
                     (let [at   (parse-long (slurp go))
                           said (doall
                                 (for [n (range rounds)]
                                   (do
                                     (Thread/sleep (max 0 (- (+ at (* 12 n)) (System/currentTimeMillis))))
                                     ;; refused at once: at 0 it may look once more a poll later, and fall behind
                                     (if-not (lock/acquire! (str "r" n) "one" {:wait-ms -1})
                                       :refused
                                       (let [mine (fs/path in (str n))
                                             was  (try (fs/create-file mine) (Thread/sleep 4) (fs/delete-if-exists mine) :alone
                                                       (catch java.nio.file.FileAlreadyExistsException _ :double))]
                                         (lock/release! (str "r" n))
                                         was)))))]
                       (prn (merge {:double 0 :refused 0 :alone 0} (frequencies said)))))))]
    (when debris (dotimes [n rounds] (write-owner! (str "r" n) debris)))
    (let [racers (mapv #(locks/process (lock/locks-dir) (form %)) (range 3))]
      ;; none starts before all three can
      (while (and (< (System/currentTimeMillis) until) (not-every? #(fs/exists? (ready %)) (range 3)))
        (Thread/sleep 20))
      (let [tmp-go (str go ".tmp")]
        (spit tmp-go (str (+ (System/currentTimeMillis) 200)))
        (fs/move tmp-go go))
      (let [said (mapv (fn [p] (let [{:keys [exit out err]} @p]
                                 (is (zero? exit) err)
                                 (edn/read-string (last (str/split-lines out)))))
                       racers)]
        {:doubles (reduce + (map :double said)) :refused (reduce + (map :refused said))}))))

(deftest two-processes-never-hold-one-lock-at-once
  (doseq [[what debris] {"taken as another process takes it"                nil
                         "where all find the claim of a run that is gone"   {:pid (dead-pid) :label "killed" :since "2020-01-01T00:00:00Z"}
                         "where all find a claim torn as it was written"    ""}
          :let [{:keys [doubles refused]} (raced 300 debris)]]
    (is (= 0 doubles) what)
    (is (<= 60 refused) (str what ": they met too seldom to show anything"))))

(deftest a-lock-another-process-holds-is-free-as-soon-as-that-process-is-gone
  (locks/held-elsewhere (lock/locks-dir) "svc" "other"
    (fn [pid]
      (is (= {:pid pid :label "other"} (select-keys (lock/holder "svc") [:pid :label])))
      (is (false? (lock/acquire! "svc" "me" {})))
      (is (false? (lock/release! "svc")) "nor is it cleared away")
      (is (= "other" (:label (lock/holder "svc"))))
      (.setLastModified (fs/file (fs/path (lock/locks-dir) "svc.lock")) 0)
      (is (= "other" (:label (lock/holder "svc"))) "however long ago it was taken, by any clock")
      (spit (fs/file (fs/path (lock/locks-dir) "svc.lock")) "")
      (is (false? (lock/acquire! "svc" "me" {})) "and whatever its file says")
      (is (= {} (lock/holder "svc")))))
  (is (nil? (lock/holder "svc")) "killed, it holds nothing")
  (is (true? (lock/acquire! "svc" "me" {})))
  (lock/release! "svc"))

(deftest a-claim-that-names-a-live-process-holds-nothing-by-itself
  (write-owner! "reused" {:pid (.pid (java.lang.ProcessHandle/current)) :label "old"})
  (is (nil? (lock/holder "reused")) "a pid repeats, on one host and between containers"))

(deftest a-lock-is-its-threads-and-free-once-each-taking-was-dropped
  (is (true? (lock/acquire! "t" "outer" {})))
  (is (true? (lock/acquire! "t" "inner" {})))
  (is (false? @(future (lock/acquire! "t" "another thread" {}))))
  (is (false? @(future (lock/release! "t"))))
  (lock/release! "t")
  (is (= "outer" (:label (lock/holder "t"))) "what the inner taking drops is its own")
  (is (true? (lock/release! "t")))
  (is (nil? (lock/holder "t")))
  (is (not (fs/exists? (fs/path (lock/locks-dir) "t.lock")))))

(deftest an-interrupted-thread-still-drops-its-lock
  (let [left (promise)
        t (Thread. #(deliver left (do (lock/with-lock* "i" "interrupted" {} (fn [] (.interrupt (Thread/currentThread))))
                                      (.isInterrupted (Thread/currentThread)))))]
    (.start t)
    (is (true? (deref left 10000 :never)) "and stays interrupted")
    (is (nil? (lock/holder "i")))))
