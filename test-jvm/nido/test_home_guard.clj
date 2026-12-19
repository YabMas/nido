(ns nido.test-home-guard
  "The JVM suite's entry point (deps.edn's :core-test): the guard bb nido:test's bb shards run
   (`tasks.nido-test/home-refusal`), asked before any test namespace loads, then cognitect's runner.
   The JVM cannot load that bb namespace, so the guard is restated here over the same three facts:
   the home NIDO_TEST_HOME names, the home NIDO_HOME names, and the marker bb nido:test writes into
   every home it makes [foreign-home-refused]."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cognitect.test-runner :as runner]))

(def ^:private marker
  "The file bb nido:test writes into every home it makes (`tasks.nido-test/marker`)."
  ".nido-test-home")

(defn- canonical [p] (.getCanonicalPath (io/file p)))

(defn refusal
  "Why the JVM suite must not run against `home`, given the home the run made, `expected` — nil
   when it may."
  [expected home]
  (cond
    (str/blank? expected)
    "no test home was made for this run — start the suite with `bb nido:test`"

    (str/blank? home)
    "no nido home is named (NIDO_HOME), so the tests would see the real one"

    (not= (canonical expected) (canonical home))
    (str "the nido home the tests would see (" home ") is not the one made for this run (" expected ")")

    (= (canonical home) (canonical (io/file (System/getProperty "user.home") ".nido")))
    (str "the nido home the tests would see is the real one (" home ")")

    (not (.exists (io/file home marker)))
    (str "the nido home the tests would see (" home ") was not made by bb nido:test")))

(defn -main [& args]
  (when-let [why (refusal (System/getenv "NIDO_TEST_HOME") (System/getenv "NIDO_HOME"))]
    (binding [*out* *err*]
      (println (str "clojure -M:core-test refused: " why)))
    (System/exit 2))
  (apply runner/-main args))
