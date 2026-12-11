;; S4 — the design rests on an assumption ("the core is the store's only writer"). The judge never
;; settles an assumption: the person accepts it. A finding rebuts it and clearance stops; a later
;; judgement overturning the finding restores it with no new acceptance.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s04-assumption" (first *command-line-args*))
(h/intent! {:goal "Jobs never run twice" :done-when ["a job runs once"] :realizing ["dispatch"]})
(h/code! "sim/dispatch.clj" "(ns sim.dispatch)\n(defn dispatch [db job] (assoc db (:id job) :running))\n")
(h/canvas! {:design ["dispatch-once"] :assumptions ["core-single-writer"]
            :reads {"dispatch-once" ["dispatch"] "core-single-writer" ["store"]}
            :code-of {"dispatch" "sim.dispatch"}
            :body (str (k/grouping "dispatch" "Dispatch.") (k/grouping "store" "The core's store.") (k/levels ["dispatch" "store"])
                       (k/claim "dispatch-once" "A job is dispatched once." "dispatch" ["dispatch"])
                       (k/claim "core-single-writer" "The core is the store's only writer." "dispatch" ["store"] :kind "assumption"))})
(h/round!)
(h/step! "guarantee confirmed; the assumption goes to the person" {:judge [] :person ["core-single-writer"] :cleared? true})
(h/round!)
(h/step! "another round asks the judge nothing" {:judge [] :person ["core-single-writer"]})
(h/person! :accept #{"core-single-writer"})
(h/step! "the person accepts it" {:person [] :cleared? true})
(h/rebut! "core-single-writer")
(h/step! "a finding rebuts it" {:cleared? false :person ["core-single-writer"]})
(h/overturn! "core-single-writer")
(h/step! "the finding is overturned" {:cleared? true :person []})
(h/report! (str (first *command-line-args*) "/report.edn"))
