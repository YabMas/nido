(ns tasks.nido-admission-test
  "The admission wrapper's call of its command (r3-core 1): every stream is this process's own, so
   nothing the command leaves running — an MCP server outliving claude in its group — holds it."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tasks.nido-admission]))

(deftest the-wrapper-answers-as-its-command-exits-whatever-it-left-running
  (let [dir    (fs/create-temp-dir {:prefix "admission"})
        marker (str dir "/left-pid")
        t0     (System/currentTimeMillis)]
    (try
      ;; its signal handlers left alone: they would outlast the test in the test runner's process
      (with-redefs-fn {#'tasks.nido-admission/hold-terminal-signals! (fn [])}
        #(is (= 0 (#'tasks.nido-admission/run-holding!
                   {:id "test-lease"}
                   ["sh" "-c" (str "sleep 20 & echo $! > " marker "; (sleep 20 | cat) & exit 0")]
                   false 1000 :test))))
      (is (< (- (System/currentTimeMillis) t0) 5000) "never held to its year-long deadline")
      (finally
        (some-> (try (parse-long (str/trim (slurp marker))) (catch Exception _ nil))
                (java.lang.ProcessHandle/of) (.orElse nil) .destroyForcibly)
        (fs/delete-tree dir)))))
