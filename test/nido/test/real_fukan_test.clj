(ns nido.test.real-fukan-test
  (:require [clojure.test :as t :refer [deftest is testing]]
            [nido.design.check :as design]
            [nido.test.real-fukan :as real-fukan]))

(defn- under
  "What the fixture reported, and whether it ran the tests, where fukan's revision reads `answer`."
  [answer]
  (let [reported (atom []) ran (atom 0)]
    (with-redefs [design/fukan-revision (constantly answer)]
      (binding [t/report #(swap! reported conj %)]
        ((real-fukan/required (constantly ["clojure" "-M:fukan" "-m" "fukan.cli"])) #(swap! ran inc))))
    {:reported @reported :ran @ran}))

(deftest a-namespace-with-no-fukan-to-start-fails-once
  (let [{:keys [reported ran]}
        (under {:kind :unread :unread "the classpath could not be read: Error building classpath. Local lib fukan/fukan not found: /nido/code/fukan-pin"})]
    (is (= 0 ran))
    (is (= [:fail] (map :type reported)) "one failure, never a pass or silence")
    (is (re-find #"/nido/code/fukan-pin, which is not there. Put a checkout" (:message (first reported)))))
  (testing "with a fukan, or a classpath unread for another reason, the tests run and say for themselves"
    (is (= {:reported [] :ran 1} (under {:kind :root :root "/x"})))
    (is (= {:reported [] :ran 1} (under {:kind :unread :unread "it did not finish"})))))
