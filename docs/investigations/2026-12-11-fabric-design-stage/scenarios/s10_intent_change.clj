;; S10 — QA confirmed the Done-when; the person changes what one part means. That part is due again;
;; the other stays met; the design is untouched.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s10-intent-change" (first *command-line-args*))
(h/intent! {:goal "Spend is visible" :done-when ["tokens per workstream" "wall clock split"] :realizing ["spend"]})
(h/canvas! {:design ["spend-joins"] :reads {"spend-joins" ["spend"]} :code-of {}
            :body (str (k/grouping "spend" "Spend.") (k/levels ["spend"])
                       (k/claim "spend-joins" "Spend joins each conversation to its workstream." "spend" ["spend"]))})
(h/round!)
(h/qa!)
(h/step! "done" {:cleared? true :intent (fn [m] (every? #{:live} (vals m)))})
(h/intent! {:goal "Spend is visible" :done-when ["tokens per workstream" "wall clock split by stage"] :realizing ["spend"]})
(h/step! "a Done-when part changes" {:cleared? true :judge [] :intent (fn [m] (= [:live :due] (vec (vals m))))})
(h/report! (str (first *command-line-args*) "/report.edn"))
