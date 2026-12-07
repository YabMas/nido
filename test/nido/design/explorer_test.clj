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

;; The explorer is an owned process in its clutch's operator Enclosure: the Owner confirmed durable,
;; as the dashboard's recorder port would.
(use-fixtures :each
  (fn [t]
    (binding [launch/*recorder* {:owner (fn [_] {:recorded :committed :position 1 :committed-at 0})}
              launch/*operator* #(enclosure/make {:kind :operator :id "operator:clutch"} :operator {})]
      (t))))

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

(deftest the-explorer-starts-in-a-capped-job-enclosure
  ;; Regression: the explorer started straight from the dashboard, in its unit, with no job scope,
  ;; cap or rank — the one fukan verb that bypassed the placement every other verb gets.
  (let [d (canvas-dir)
        placed (atom nil)
        orig nido.platform.launch/start-owned!]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo \"$1\" >&2; exit 2" "--"]}})
                    nido.platform.launch/start-owned!
                    (fn [enc argv streams ends] (reset! placed enc) (orig enc argv streams ends))]
        (let [a (settled (explorer/start! "p" d))]
          (is (= :job (:class @placed)) "a :job Enclosure, as every fukan verb runs in")
          (is (= (* 8 1024 1024 1024) (get-in @placed [:caps :memory])) "capped as every fukan verb is")
          (is (= :operator (get-in @placed [:owner :kind])) "owned by its clutch's operator")
          (is (= "explore" (:error a)) "the verb runs verbatim")))
      (finally (fs/delete-tree d)))))

(deftest a-serving-explorer-gives-its-port-back-when-its-process-ends
  ;; However the process ends — here killed from outside, as a dashboard's shutdown destroys it —
  ;; the reservation ends with it: the next dashboard's explorer is another owner.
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
            (some-> (java.lang.ProcessHandle/of (:pid h)) (.orElse nil) .destroy)
            (let [deadline (+ (System/currentTimeMillis) 10000)]
              (while (and (held?) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))
            (is (not (held?)) "released once the process ended")
            (finally (explorer/stop! h)))))
      (finally (fs/delete-tree d)))))
