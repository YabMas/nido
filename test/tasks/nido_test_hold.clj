(ns tasks.nido-test-hold
  "Holds a child of a nested `bb nido:test` inside its test run for as long as the test that started
   the runner wants, so that test signals a runner whose children are provably still working. Read
   on bb and on the JVM alike."
  (:require
   [babashka.fs :as fs]))

(def hold-env
  "Names the directory a held child reports itself in. Unset, nothing holds."
  "NIDO_TEST_HOLD")

(defn hold!
  "Report this process in the directory `hold-env` names, as a file named by its pid, and wait there
   for as long as that directory exists. Nothing but its removal, or the end of the process, ends
   the wait: the directory is the test's, removed when the test is over, so a child the runner
   failed to end is not held for ever. Answers :held, or nil at once when no directory is named."
  []
  (when-let [dir (not-empty (System/getenv hold-env))]
    (spit (str (fs/path dir (str (.pid (java.lang.ProcessHandle/current))))) "")
    (while (fs/exists? dir) (Thread/sleep 100))
    :held))

(defn held
  "The processes holding in `dir`, each a ProcessHandle, those gone by now left out."
  [dir]
  (into []
        (keep #(.orElse (java.lang.ProcessHandle/of (parse-long (str (fs/file-name %)))) nil))
        (fs/list-dir dir)))
