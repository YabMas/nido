(ns nido.test-home-guard-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [nido.test-home-guard :as guard]))

(deftest a-run-says-it-ended-only-once-it-has
  ;; [child-cut-short-fails-the-run]
  (let [f (io/file (System/getProperty "java.io.tmpdir") (str "ran-" (System/nanoTime)))]
    (is (thrown? Exception ((guard/marking-the-end (fn [_] (throw (Exception. "cut"))) (str f)) {})))
    (is (not (.exists f)))
    (is (= {:fail 1} ((guard/marking-the-end (fn [o] (is (not (.exists f))) o) (str f)) {:fail 1})) "it answers as it did")
    (is (.exists f))
    (is (= {} ((guard/marking-the-end identity nil) {})) "a run told of no file makes none")))

(deftest the-jvm-suite-refuses-any-home-but-the-one-made-for-it
  (let [home (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "guard-" (System/nanoTime))) .mkdirs))]
    (is (re-find #"no test home was made" (guard/refusal nil home)))
    (is (re-find #"no nido home is named" (guard/refusal home nil)))
    (is (re-find #"not the one made" (guard/refusal home (str home "-other"))))
    (is (re-find #"was not made by bb nido:test" (guard/refusal home home)))
    (spit (io/file home ".nido-test-home") "made by bb nido:test\n")
    (is (nil? (guard/refusal home home)) "the home made for the run, carrying its marker")))
