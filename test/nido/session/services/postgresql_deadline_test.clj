(ns nido.session.services.postgresql-deadline-test
  "A pg_ctl start its deadline ends is ended whole: every process it started, a child it forked and
   left behind among them, not only the wrapper it runs under
   [never-kills-to-make-room-stops-for-own-reasons]. Run for real on the host's Enclosure driver."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]
            [nido.session.services.postgresql :as pg]))

(def ^:private committed
  {:attempt (fn [_] {:recorded :committed :position 1 :committed-at (System/currentTimeMillis)})
   :owner   (fn [_] {:recorded :committed :position 1 :committed-at 0})})

(def ^:dynamic ^:private *root* nil)

(use-fixtures :each
  (fn [t]
    (let [root (str (fs/create-temp-dir {:prefix "pg-deadline"}))]
      (binding [*root* root]
        (with-redefs [core/nido-root (constantly root)]
          (try (t) (finally (fs/delete-tree root))))))))

(defn- alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- await-gone [pid]
  (let [until (+ (System/currentTimeMillis) 5000)]
    (loop [] (when (and (alive? pid) (< (System/currentTimeMillis) until)) (Thread/sleep 100) (recur)))
    (not (alive? pid))))

(deftest a-deadline-ends-every-process-the-start-left-not-only-its-wrapper
  (binding [launch/*recorder* committed]
    (let [enc    (enclosure/make {:kind :operator :id "c"} :session {})
          marker (str *root* "/child-pid")
          ;; a child backgrounded and left behind, as pg_ctl leaves the postmaster
          r      (pg/run-in-enclosure! enc {} ["sh" "-c" (str "sleep 60 & echo $! > " marker "; sleep 60")] 1500)
          pid    (parse-long (str/trim (slurp marker)))]
      (try
        (is (= 124 (:exit r)))
        (is (not (str/includes? (:err r) "not confirmed ended")) (:err r))
        (is (await-gone pid) "the child the start forked went with it")
        (is (= {:members []} (enclosure/members launch/call! (:id enc))) "nothing is left in the Enclosure")
        (finally (when (alive? pid) (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .destroyForcibly))
                 (enclosure/end! launch/call! (:id enc)))))))

(defn- timed-out-start!
  "Run a start past its deadline with Enclosure ends answered by `end!`, given the real one and its
   arguments: its result and the pid of the child it left behind."
  [end!]
  (let [real   enclosure/end!
        enc    (enclosure/make {:kind :operator :id "c"} :session {})
        marker (str *root* "/child-pid")
        r      (with-redefs [enclosure/end! (fn [call id] (end! real call id))]
                 (pg/run-in-enclosure! enc {} ["sh" "-c" (str "sleep 60 & echo $! > " marker "; sleep 60")] 1500))]
    {:r r :pid (parse-long (str/trim (slurp marker))) :id (:id enc)}))

(defn- cleanup! [{:keys [pid id]}]
  (when (alive? pid) (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .destroyForcibly))
  (enclosure/end! launch/call! id))

(deftest an-end-the-driver-fails-once-is-tried-again
  (binding [launch/*recorder* committed]
    (let [tries (atom 0)
          s     (timed-out-start! (fn [real call id]
                                    (if (= 1 (swap! tries inc))
                                      {:ended false :why "ps did not answer within its deadline"}
                                      (real call id))))]
      (try
        (is (= 124 (:exit (:r s))))
        (is (= 2 @tries))
        (is (not (str/includes? (:err (:r s)) "not confirmed ended")) (:err (:r s)))
        (is (await-gone (:pid s)))
        (finally (cleanup! s))))))

(deftest a-driver-that-cannot-end-it-leaves-nothing-running
  (doseq [fail [(fn [& _] {:ended false :why "ps did not answer within its deadline"})
                (fn [& _] (throw (ex-info "no ps" {})))]]
    (binding [launch/*recorder* committed]
      (let [s (timed-out-start! fail)]
        (try
          (is (= 124 (:exit (:r s))))
          (is (str/includes? (:err (:r s)) "not confirmed ended"))
          (is (await-gone (:pid s)) "the child is gone though no end was ever confirmed")
          (finally (cleanup! s)))))))
