(ns nido.test.real-fukan
  "What a test namespace that starts a real fukan asks first: that there is one to start."
  (:require [clojure.test :as t]
            [nido.design.check :as design]))

(defn missing
  "The path fukan's configured command `cmd` names as its local root and this machine does not hold,
   or nil: read off the classpath's own refusal, so a classpath that could not be read for any
   other reason is left to the tests to meet."
  [cmd]
  (some->> (:unread (design/fukan-revision {:cmd cmd} (System/getProperty "java.io.tmpdir")))
           (re-find #"Local lib \S+ not found: (\S+)")
           second))

(defn required
  "A :once fixture for a namespace whose every test starts the fukan `(cmd)` names. Where that
   fukan's root is missing the namespace FAILS, once, naming the path and what puts it there, and
   none of its tests runs: each would fail on the same absence, some with no word of it. Never a
   pass and never a skip."
  [cmd]
  (fn [run-tests]
    (if-let [path (missing (cmd))]
      (t/do-report {:type     :fail
                    :message  (str "no fukan to run these tests on: the :fukan alias of the Clojure CLI's deps.edn names "
                                   path ", which is not there. Put a checkout of fukan at that path — CLAUDE.md, "
                                   "\"Which fukan answers — the pin\" — or point the alias at one.")
                    :expected (list 'fukan-at path)
                    :actual   nil})
      (run-tests))))
