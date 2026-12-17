(ns tasks.nido-test-hold-jvm-test
  "The JVM namespace tasks.nido-test-test's nested runner holds in; in any other run it waits for
   nothing."
  (:require
   [clojure.test :refer [deftest is]]
   [tasks.nido-test-hold :as hold]))

(deftest holds-only-where-a-directory-is-named
  (is (= (when (not-empty (System/getenv hold/hold-env)) :held) (hold/hold!))))
