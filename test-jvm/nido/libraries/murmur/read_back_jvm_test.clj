(ns nido.libraries.murmur.read-back-jvm-test
  "`nido.libraries.murmur.read-back-test`'s property at a depth babashka has no time for, on the
   runtime the engine runs on."
  (:require [clojure.test :refer [deftest]]
            [nido.libraries.murmur.read-back-test :as t]))

(deftest reading-back-answers-what-the-round-trip-does-at-depth
  (t/holds 5000))
