(ns tasks.nido-run
  "Bb task: run a project-declared :project-commands entry inside a session's
   worktree. The generic 'adopt a target-project command' surface.

   Usage:
     bb nido:run <command-ref> [-- <arg>…]                       in a session's worktree or home
     bb nido:run :project <p> <session> <command-ref> [-- <arg>…]

   Example (brian adopts its CI as :ci in session.edn):
     bb nido:run :project brian feat-x ci

   The command runs in the session's worktree with live output, and the task
   exits with the command's own exit code. A ref the project hasn't declared
   fails, naming the available commands. Only projects whose session.edn
   declares a matching :project-commands entry can run it — nothing
   brian-specific lives here.

   What follows `--` is handed to the command after its own words:
     bb nido:run unit-tests -- --focus some.ns-test

   A command declaring a :memory — a test run whose containers need it — starts once the machine
   has room for that much, and says while it waits. Its own time limits start only then, so put no
   `timeout` around it.

   The command ref is a bare positional word (`ci`), coerced to a keyword. Do
   not pass it as `:ci` — a leading colon makes the CLI parser treat it as a
   kwarg key."
  (:require
   [clojure.string :as str]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.run :as run]
   [nido.platform.task-args :as task-args]))

(def ^:private usage "bb nido:run [:project <p> <session>] <command-ref> [-- <arg>…]")

(defn- here
  "The [project session] of the session this process stands in, or nil: read from $PWD where it
   names this process's directory, so one reached through a link keeps the path it was reached by."
  []
  (let [dir (System/getProperty "user.dir")
        pwd (System/getenv "PWD")]
    (run/session-at (if (and (not (str/blank? pwd)) (= (lifecycle/canonical pwd) (lifecycle/canonical dir)))
                      pwd
                      dir))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run
  "Run the named project-command in a session worktree and exit with its code."
  [& args]
  (let [[own more] (split-with #(not= "--" %) args)
        [pos opts] (task-args/split-args own)
        project    (some-> (:project opts) name)
        [project session ref-str]
        (cond
          (and project (= 2 (count pos)))      (cons project pos)
          (and (not project) (= 1 (count pos))) (if-let [[p s] (here)]
                                                  [p s (first pos)]
                                                  (throw (ex-info (str "No nido session here. Usage: " usage) {})))
          :else (throw (ex-info (str (cond (not project)     (when (seq pos) "Missing :project <name>. ")
                                           (< 2 (count pos)) "Too many positional args: a command's own go after --. ")
                                     "Usage: " usage)
                                {:positionals pos
                                 :hint "e.g. bb nido:run :project brian feat-x ci"})))]
    (let [ref    (keyword (str/replace (str ref-str) #"^:" ""))
          result (run/run-command-in-session! project session ref {} (vec (rest more)))]
      ;; The command's own output is already out: what stands here is why it was not run to its end.
      (when-let [why (not-empty (str (:err result)))]
        (binding [*out* *err*] (println (str "nido: " why)) (flush)))
      (System/exit (int (:exit result))))))
