(ns nido.design.explorer-test
  "Running fukan's explorer, exercised without a JVM: `:cmd` is configuration, so a shell script
   stands in for `fukan.cli explore` and announces — or fails to — the way it would."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.design.explorer :as explorer]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch :as launch]
   [nido.platform.project :as project]))

;; The explorer runs as a :fukan-check Job (`explorer/*runner*`): a stand-in job port runs it as a
;; bounded call to stdout's file, and ends it — its "Enclosure" here the call's process — whole.
(defn- stand-in-runner [argv {:keys [dir out-file err-file]}]
  (let [enc (promise)]
    {:enclosure enc
     :answer (future
               (try (let [r (launch/call! argv {:dir dir :timeout-ms 60000 :out-file out-file
                                                :on-start #(deliver enc %)})]
                      (spit err-file (str (:err r)))
                      {:answer :ended :outcome r})
                    (finally (deliver enc nil))))}))

(def ^:private job-types (atom []))

(use-fixtures :each
  (fn [t]
    (reset! job-types [])
    (binding [explorer/*runner* (fn [argv opts] (swap! job-types conj opts) (stand-in-runner argv opts))]
      (with-redefs [enclosure/end! (fn [_ ^java.lang.ProcessHandle h]
                                     (doseq [^java.lang.ProcessHandle d (iterator-seq (.iterator (.descendants h)))]
                                       (.destroyForcibly d))
                                     (.destroyForcibly h)
                                     {:ended true})]
        (t)))))

(defn- canvas-dir []
  (let [d (fs/create-temp-dir)]
    (fs/create-dirs (fs/path d "canvas"))
    (spit (str (fs/path d "canvas" "bands.clj")) "(ns canvas.bands)")
    d))

(defn- settled
  "The handle's address once it stops answering `:starting`, or `:starting` after 20s — generous,
   since a loaded host can take seconds to start the stand-in and notice it exit."
  [h]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (loop []
      (let [a (explorer/address h)]
        (if (and (= :starting (:status a)) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep 50) (recur))
          a)))))

(deftest the-announced-port-is-where-it-serves
  (let [d (canvas-dir)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo \"fukan explorer: http://localhost:$5/\"; sleep 30" "--"]}})]
        (let [h (explorer/start! "p" d)]
          (try
            (let [a (settled h)]
              (is (= :serving (:status a)))
              (is (pos-int? (:port a)) "it serves on the port it was given"))
            (finally (explorer/stop! h)))))
      (finally (fs/delete-tree d)))))

(deftest an-explorer-announcing-a-port-it-was-not-given-failed
  ;; A port fukan chose itself is not the one the clutch's ledger holds for the explorer.
  (let [d (canvas-dir)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo 'fukan explorer: http://localhost:4711/'; sleep 30" "--"]}})]
        (let [h (explorer/start! "p" d)]
          (try
            (let [a (settled h)]
              (is (= :failed (:status a)))
              (is (re-find #"announced port 4711" (str (:error a)))))
            (finally (explorer/stop! h)))))
      (finally (fs/delete-tree d)))))

(deftest an-explorer-that-exits-unannounced-failed-and-says-why
  (let [d (canvas-dir)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo 'the canvas would not load' >&2; exit 2" "--"]}})]
        (let [h (explorer/start! "p" d)
              a (settled h)]
          (is (= :failed (:status a)))
          (is (= "the canvas would not load" (:error a)))
          (is (empty? (filter #(= (:owner h) (val %)) (nido.platform.io/read-edn (#'nido.platform.process/port-ledger-path))))
              "nothing listens on its port any more, so the ledger holds none for it")))
      (finally (fs/delete-tree d)))))

(deftest a-directory-with-no-declaration-starts-nothing
  (testing "unmodelled is not a failure: there is simply nothing to draw"
    (let [d (fs/create-temp-dir)]
      (try
        (with-redefs [project/get-project (constantly nil)]
          (is (nil? (explorer/start! "p" d))))
        (finally (fs/delete-tree d))))))

(deftest the-explorer-runs-as-a-capped-fukan-job
  ;; Regression: the explorer was started as an owned process with no Job — bypassing dispatch,
  ;; with no AccountingRow — the one fukan verb that ran as no Job [fukan-runs-as-a-capped-job].
  (let [d (canvas-dir)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo \"$1\" >&2; exit 2" "--"]}})]
        (let [a (settled (explorer/start! "p" d))
              [opts] @job-types]
          (is (= 1 (count @job-types)) "started through the job port, as a Job")
          (is (= (* 8 1024 1024 1024) (get-in opts [:caps :memory])) "capped as every fukan verb is")
          (is (string? (:budget opts)) "under a budget, as every Job is")
          (is (= "explore" (:error a)) "the verb runs verbatim")))
      (finally (fs/delete-tree d)))))

(deftest unbound-no-explorer-starts
  (let [d (canvas-dir)]
    (try
      (binding [explorer/*runner* nil]
        (with-redefs [project/get-project
                      (constantly {:design {:cmd ["sh" "-c" "echo hi" "--"]}})]
          (let [a (explorer/address (explorer/start! "p" d))]
            (is (= :failed (:status a)))
            (is (re-find #"only as a Job" (:error a))))))
      (finally (fs/delete-tree d)))))

(deftest a-serving-explorer-gives-its-port-back-when-its-process-ends
  ;; However its Job ends — here its process killed from outside, as the reaper ends a Job whose
  ;; dashboard is gone — the reservation ends with it: the next dashboard's explorer is another owner.
  (let [d (canvas-dir)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo \"fukan explorer: http://localhost:$5/\"; sleep 30" "--"]}})]
        (let [h      (explorer/start! "p" d)
              held?  #(some (fn [[_ o]] (= (:owner h) o))
                            (nido.platform.io/read-edn (#'nido.platform.process/port-ledger-path)))]
          (try
            (is (= :serving (:status (settled h))))
            (is (held? ) "held while it serves")
            (enclosure/end! launch/call! @(get-in h [:job :enclosure]))
            (let [deadline (+ (System/currentTimeMillis) 10000)]
              (while (and (held?) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))
            (is (not (held?)) "released once the process ended")
            (finally (explorer/stop! h)))))
      (finally (fs/delete-tree d)))))
