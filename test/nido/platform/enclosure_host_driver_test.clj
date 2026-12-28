(ns nido.platform.enclosure-host-driver-test
  "Which driver encloses where: the test suite's wherever it registered one — in nido's runtime
   too, where the suite is the landing's gate — else the container driver in the runtime; and the
   suite's seam is the suite's alone. And whom the suite's driver counts in an Enclosure."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.test.enclosure-driver :as driver]))

(def ^:private host-driver #'enclosure/host-driver)
(def ^:private registered @#'enclosure/registered)

(defn- with-registered [v f]
  (let [was @registered]
    (reset! registered v)
    (try (f) (finally (reset! registered was)))))

(deftest the-suites-driver-encloses-in-the-runtime-too
  (with-redefs [container/runtime? (constantly true)]
    (with-registered [:process-group {}]
      #(is (= :process-group (host-driver)) "the suite's children are process groups of its own container"))))

(deftest an-environment-naming-the-seam-without-the-suites-core-names-nothing
  (let [named #(#'enclosure/named-driver %1 (constantly %2))
        seam  {"NIDO_HOST_ENCLOSURE_DRIVER" "nido.test.enclosure-driver/host"}]
    (is (nil? (named seam nil)) "a production process setting the variable reaches no harness driver")
    (is (= 'nido.test.enclosure-driver/host (named (assoc seam "NIDO_CORE_LOCAL" "1") nil)) "a child of the suite does")
    (is (= 'nido.test.enclosure-driver/host (named {} "nido.test.enclosure-driver/host")) "a JVM the test alias starts does")
    (is (nil? (named {"NIDO_CORE_LOCAL" "1"} nil)))))

(def ^:private shard "nido-enc-job-18ef5242d36a4a67")
(def ^:private attempt "nido-enc-job-fa6af4d61d9a4076")

(defn- a-host
  "A bounded call over a host running `procs`, each [pid ppid pgid tag], and the atom of the pids it
   was asked to signal, which end at once."
  [procs]
  (let [signalled (atom #{})]
    [(fn [[cmd & args] _]
       (if (= "kill" cmd)
         (do (swap! signalled into (map parse-long) (rest args)) {:exit 0 :out ""})
         {:exit 0 :out (str/join "\n" (for [[pid ppid pgid tag] procs :when (not (@signalled pid))]
                                        (str pid " " ppid " " pgid " 1024 0.0 cmd" (when tag (str " NIDO_ENCLOSURE=" tag)))))}))
     signalled]))

(deftest an-attempt-ended-in-its-launchers-group-ends-alone
  ;; as a suite's shard was seen: its `sh` (28926) shows no environment, and the Attempt (29421) it was
  ;; asked to end had not yet left the shard's group
  (let [procs [[28924 28868 28924 shard] [28926 28924 28924 nil] [28927 28926 28924 shard] [29421 28927 28924 attempt]]
        [call signalled] (a-host procs)]
    (is (= {:members [29421]} ((:members driver/driver) call attempt)))
    (is (= {:members [28924 28926 28927]} ((:members driver/driver) call shard)) "the shard's own, by its parent chain")
    (is (= {:ended true} ((:end! driver/driver) call attempt)))
    (is (= #{29421} @signalled)))
  (let [[call] (a-host [[28924 28868 28924 shard] [28927 28924 28924 shard] [29421 28927 28924 attempt] [29422 29421 28924 nil]])]
    (is (= {:members [29421 29422]} ((:members driver/driver) call attempt)) "what it started there is its own, by its parent chain")))

(deftest an-untagged-process-in-an-attempts-own-group-is-its-own
  ;; its parent has gone, so its group alone names it
  (let [[call signalled] (a-host [[28927 1 28924 shard] [29421 28927 29421 attempt] [29430 1 29421 nil]])]
    (is (= {:members [29421 29430]} ((:members driver/driver) call attempt)))
    (is (= {:ended true} ((:end! driver/driver) call attempt)))
    (is (= #{29421 29430} @signalled))))
