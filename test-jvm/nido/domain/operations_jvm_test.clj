(ns nido.domain.operations-jvm-test
  "The core held to its declared operations at a depth babashka has no time for: the property of
   `nido.domain.operations-test`, over many more generated workstreams, in the JVM suite."
  (:require [clojure.test :refer [deftest is]]
            [nido.domain.operations-test :as ot]
            [verdict.check :as check]))

(deftest the-core-keeps-its-declared-operations-at-depth
  (doseq [seed [1000 2000]]
    (let [result (check/run ot/spec {:cases 1000 :seed seed})
          unknown (ot/unknown-failures result)]
      (is (empty? unknown) (pr-str (mapv #(select-keys % [:failure :shrunk]) unknown))))))
