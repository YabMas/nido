(ns nido.coordinator.daemon.breakers-split-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.core :as core]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (cstate/ensure-dirs!)
           (f))
         (finally (fs/delete-tree tmp)))))

(deftest a-group-s-breakers-move-as-they-were
  (let [taken (atom nil)]
    (with-tmp
      (fn []
        (breakers/record-failure! :brian :t 3)
        (breakers/record-failure! :brian :t 3)
        (breakers/record-failure! :brian :t 3)
        (breakers/record-failure! :other :u 3)
        (reset! taken (breakers/take-projects! [:brian]))
        (is (= [[:brian :t]] (map (juxt :project :trigger) @taken)))
        (is (not (breakers/tripped? :brian :t)) "gone from the source")
        (is (= 1 (breakers/consecutive-failures :other :u)) "another project's stays")))
    (with-tmp
      (fn []
        (breakers/put-records! @taken)
        (is (breakers/tripped? :brian :t) "a tripped trigger stays tripped where it lands")
        (is (= :breaker-held (try (breakers/put-records! @taken) nil
                                  (catch clojure.lang.ExceptionInfo e (:refused (ex-data e))))))
        (is (= 3 (breakers/consecutive-failures :brian :t)) "the refusal wrote nothing")))))
