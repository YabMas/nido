(ns nido.test-home-guard
  "The JVM suite's entry point (deps.edn's :core-test): the guard bb nido:test's bb shards run
   (`tasks.nido-test/home-refusal`), asked before any test namespace loads, then cognitect's runner.
   The JVM cannot load that bb namespace, so the guard is restated here over the same three facts:
   the home NIDO_TEST_HOME names, the home NIDO_HOME names, and the marker bb nido:test writes into
   every home it makes [foreign-home-refused]. It also says when the runner has run all it was given
   [child-cut-short-fails-the-run], and which tests failed [report-names-every-failure]: no output
   does, since a test may run tests of its own, which print failures and a summary."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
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

(defn marking-the-end
  "`run`, a run of the tests selected, as a function that makes the file `ran` names, where it names one,
   once `run` has answered: a run a test cut short, by ending the process or by throwing past the runner,
   leaves none."
  [run ran]
  (fn [options]
    (let [answer (run options)]
      (when-not (str/blank? ran) (spit ran "ran\n"))
      answer)))

(defn naming-failures!
  "Have every failure and error clojure.test reports of the runner's own tests written to the file `out`
   names, where it names one, as `[:fail ns test]`: the namespace the runner was in and the deftest it ran,
   nil for one reported outside every test (a fixture). What a run started by a test or a fixture of theirs
   reports is counted apart, and is not written."
  [out]
  (when-not (str/blank? out)
    (let [in    (atom nil)
          also! (fn [type f]
                  (let [report (get-method t/report type)]
                    (.addMethod ^clojure.lang.MultiFn t/report type (fn [m] (f m) (report m)))))
          fail! (fn [_]
                  (let [{:keys [ns counters]} @in]
                    (when (identical? counters t/*report-counters*)
                      (spit out (str (pr-str [:fail (str ns) (some-> (last t/*testing-vars*) meta :name str)]) "\n") :append true))))]
      ;; the namespace the runner began, until that one ends: one begun meanwhile is a test's or a fixture's
      (also! :begin-test-ns (fn [m] (swap! in #(or % {:ns (ns-name (:ns m)) :counters t/*report-counters*}))))
      (also! :end-test-ns (fn [_] (when (identical? (:counters @in) t/*report-counters*) (reset! in nil))))
      (also! :fail fail!)
      (also! :error fail!))))

(defn -main [& args]
  (when-let [why (refusal (System/getenv "NIDO_TEST_HOME") (System/getenv "NIDO_HOME"))]
    (binding [*out* *err*]
      (println (str "clojure -M:core-test refused: " why)))
    (System/exit 2))
  ;; the runner ends the process itself, so its end is told from inside
  (alter-var-root #'runner/test marking-the-end (System/getenv "NIDO_TEST_RAN_OUT"))
  (naming-failures! (System/getenv "NIDO_TEST_FAILURES_OUT"))
  (apply runner/-main args))
