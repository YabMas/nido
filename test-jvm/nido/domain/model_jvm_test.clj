(ns nido.domain.model-jvm-test
  "The core held to its declared domain at a depth babashka has no time for: the property of
   `nido.domain.model-test`, over many more generated workstreams, in the JVM suite."
  (:require [clojure.test :refer [deftest is]]
            [nido.domain.model-test :as mt]
            [verdict.check :as check]))

(deftest the-core-keeps-its-declared-domain-at-depth
  (doseq [seed [1000 2000]]
    (let [result (check/run mt/spec {:cases 1000 :seed seed :observe mt/multi-call-asks})
          unknown (mt/unknown-failures result)
          c (check/coverage mt/spec result)]
      (is (empty? unknown) (pr-str (mapv #(select-keys % [:failure :shrunk]) unknown)))
      (println "domain coverage, 1000 cases at seed" seed ":" (:steps result) "steps,"
               (:admitted result) "admitted; asks binding several calls:" (reduce + (:observed result))
               "; never fired:" (:consequences-never-fired c) "; edges never taken:" (:edges-never-taken c)))))
