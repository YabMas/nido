(ns tasks.nido-help)

(def ^:private groups
  [{:title "Setup"
    :tasks [["nido:init"               "Create ~/.nido/ skeleton directory structure"]
            ["nido:project:add"        "<name> <directory> — register a project"]
            ["nido:project:list"       "List registered projects"]
            ["nido:project:remove"     "<name> — unregister a project"]]}

   {:title "Sessions  (all take :project <p> <session>)"
    :tasks [["nido:session:up"         "Worktree (if missing) + its container and services — idempotent"]
            ["nido:session:down"       "Stop the session's container; worktree + state preserved"]
            ["nido:session:reset"      "Recovery: down + release its copies of its services + up"]
            ["nido:session:destroy"    "Down + remove the worktree"]
            ["nido:session:status"     "Show session status"]
            ["nido:session:list"       ":project <p> — list sessions for a project"]]}

   {:title "Reclaim"
    :tasks [["nido:reclaim"             "List orphan state dirs (:force? true to delete)"]]}

   {:title "Bench"
    :tasks [["nido:bench:costs"         "[:kinds [:fukan :agent-run]] [:samples 3] — measure the admission cost table"]]}

   {:title "Project commands"
    :tasks [["nido:run" ":project <p> <session> <command-ref> — run an adopted command in the worktree"]]}

   {:title "Workstreams / coordination"
    :tasks [["nido:tui"                "Terminal UI — stage board + system surface"]
            ["nido:runtime:up"         ":clutch <c> — bring a clutch's containers up, from the runtime's host"]
            ["nido:coordinator:status" "Daemon heartbeat + halt/breaker/sources"]
            ["nido:halt"               "Panic button — pause autonomous spawns"]
            ["nido:trigger:fire"       ":project <p> <trigger> :<k> <v> — fire a trigger"]
            ["nido:tickets:list"       "Triage records grouped by stage"]
            ["nido:ticket:promote"     ":project <p> :br BR-#### — gate → planning leg"]
            ["nido:runs:list"          "List autonomous runs (legacy inspection)"]
            ["nido:facets:refresh"     "Re-sync workstream classification facets"]]}

   {:title "Follow-ups  (work spun out of a branch — see /spin-out)"
    :tasks [["nido:followup:add"       ":title :kind :reason :decay :cold-start [:effort :origin]"]
            ["nido:followup:list"      "Open follow-ups, worst-decay first"]]}

   {:title "UI"
    :tasks [["nido:ui" "start the nido dashboard on its clutch's band's first port (8800 before adoption)"]]}

])

(def ^:private examples
  ["bb nido:project:add brian ~/Code/brian"
   "bb nido:session:up :project brian feature-x"
   "bb nido:session:reset :project brian feature-x"
   "bb nido:session:list :project brian"])

(defn- pad [s n]
  (let [s (str s)]
    (str s (apply str (repeat (max 0 (- n (count s))) \space)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show
  "Print a curated, grouped overview of nido tasks."
  [& _args]
  (let [width (->> groups
                   (mapcat :tasks)
                   (map (comp count first))
                   (apply max 0))]
    (println "nido — agent orchestrator for dev sessions")
    (println)
    (println "Usage: bb <task> [args...]    (run `bb tasks` for the flat list)")
    (doseq [{:keys [title tasks]} groups]
      (println)
      (println title)
      (doseq [[name doc] tasks]
        (println (str "  " (pad name (+ width 2)) doc))))
    (println)
    (println "Examples")
    (doseq [ex examples]
      (println (str "  " ex)))
    (println)
    (println "More: see CLAUDE.md for session lifecycle, landing and the coordination layer, docs/reference/runtime.md for the containers nido runs.")))
