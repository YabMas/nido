(ns nido.platform.enclosure-host-driver-test
  "Which driver encloses where: the test suite's wherever it registered one — in nido's runtime
   too, where the suite is the landing's gate — else the container driver in the runtime; and the
   suite's seam is the suite's alone."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]))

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
