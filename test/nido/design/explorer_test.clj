(ns nido.design.explorer-test
  "Running fukan's explorer, exercised without a JVM: `:cmd` is configuration, so a shell script
   stands in for `fukan.cli explore` and announces — or fails to — the way it would."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.design.explorer :as explorer]
   [nido.platform.project :as project]))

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
                    (constantly {:design {:cmd ["sh" "-c" "echo 'fukan explorer: http://localhost:4711/'; sleep 30" "--"]}})]
        (let [h (explorer/start! "p" d)]
          (try
            (is (= {:status :serving :port 4711} (settled h)))
            (finally (explorer/stop! h)))))
      (finally (fs/delete-tree d)))))

(deftest an-explorer-that-exits-unannounced-failed-and-says-why
  (let [d (canvas-dir)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo 'the canvas would not load' >&2; exit 2" "--"]}})]
        (let [a (settled (explorer/start! "p" d))]
          (is (= :failed (:status a)))
          (is (= "the canvas would not load" (:error a)))))
      (finally (fs/delete-tree d)))))

(deftest a-directory-with-no-declaration-starts-nothing
  (testing "unmodelled is not a failure: there is simply nothing to draw"
    (let [d (fs/create-temp-dir)]
      (try
        (with-redefs [project/get-project (constantly nil)]
          (is (nil? (explorer/start! "p" d))))
        (finally (fs/delete-tree d))))))

(deftest the-explorer-starts-placed-as-a-capped-job
  ;; Regression: the explorer started straight from the dashboard, in its unit, with no job scope,
  ;; cap or rank — the one fukan verb that bypassed the placement every other verb gets.
  (let [d (canvas-dir)
        placed (atom nil)]
    (try
      (with-redefs [project/get-project
                    (constantly {:design {:cmd ["sh" "-c" "echo \"$1\" >&2; exit 2" "--"]}})
                    nido.platform.process/place
                    (fn [placement limits owner] (reset! placed [placement limits owner]) ["env"])]
        (let [a (settled (explorer/start! "p" d))]
          (is (= [:job "8G"] (some-> @placed (update 1 :memory-max) (subvec 0 2))) "a job capped as every fukan verb is")
          (is (= {:kind :fukan :parts ["explore" (str d)]} (nth @placed 2)) "owned by the verb and the canvas it reads")
          (is (= "explore" (:error a)) "the verb follows the placement, verbatim")))
      (finally (fs/delete-tree d)))))
