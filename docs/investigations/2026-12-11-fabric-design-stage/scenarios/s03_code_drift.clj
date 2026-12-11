;; S3 — settled and built; then another landing changes one module's code. Only the claim reading it
;; is due, and only the layer built on it is owed again (the release-skew class).
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s03-code-drift" (first *command-line-args*))
(h/intent! {:goal "Runs are visible to the person" :done-when ["the board lists runs"] :realizing ["store" "board"]})
(h/code! "sim/store.clj" "(ns sim.store)\n(defn runs [db] (:runs db))\n")
(h/code! "sim/board.clj" "(ns sim.board)\n(defn render [runs] (map :id runs))\n")
(h/canvas! {:design ["store-keeps-runs" "board-lists-runs"]
            :reads {"store-keeps-runs" ["store"] "board-lists-runs" ["board"]}
            :code-of {"store" "sim.store" "board" "sim.board"}
            :body (str (k/grouping "store" "The run store.") (k/grouping "board" "The board.") (k/levels ["store" "board"])
                       (k/claim "store-keeps-runs" "The store keeps every run." "store" ["store"])
                       (k/claim "board-lists-runs" "The board lists every run the store keeps." "board" ["board"]))})
(h/round!)
(h/layer! "layer-store" ["store-keeps-runs"])
(h/layer! "layer-board" ["board-lists-runs"])
(h/step! "settled and built" {:judge [] :cleared? true :stale-trail []})
(h/code! "sim/store.clj" "(ns sim.store)\n(defn runs [db] (filter :work-stream (:runs db)))\n")
(h/step! "store code changed under its claim" {:judge ["store-keeps-runs"] :settled ["board-lists-runs"] :cleared? false
                                                :stale-trail ["layer-store"]})
(h/round! :verdicts {"store-keeps-runs" :fails})
(h/step! "re-judged: the drift broke it" {:judge ["store-keeps-runs"] :cleared? false})
(h/report! (str (first *command-line-args*) "/report.edn"))
