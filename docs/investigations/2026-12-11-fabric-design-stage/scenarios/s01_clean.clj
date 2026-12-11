;; S1 — a clean feature ("add the fabric's figures verb"): two judged guarantees and a third that a
;; justification derives from them. The judge is asked the two, the justification and the forms —
;; never the derived claim's truth. Built, then QA confirms the Done-when.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s01-clean" (first *command-line-args*))
(h/intent! {:goal "A person can see how often nido and the fabric disagree"
            :done-when ["figures prints counts by gate" "figures prints counts by class"] :realizing ["figures"]})
(h/code! "sim/figures.clj" "(ns sim.figures)\n(defn by-gate [rows] (frequencies (map :gate rows)))\n(defn by-class [rows] (frequencies (map :class rows)))\n")
(h/canvas! {:design ["counts-by-gate" "counts-by-class" "figures-complete"]
            :justifications {"why-complete" {:target "figures-complete" :premises ["counts-by-gate" "counts-by-class"]}}
            :reads {"counts-by-gate" ["figures"] "counts-by-class" ["figures"] "figures-complete" ["figures"]}
            :code-of {"figures" "sim.figures"}
            :body (str (k/grouping "figures" "The disagreement figures.") (k/levels ["figures"])
                       (k/claim "counts-by-gate" "figures counts the log's rows by gate." "figures" ["figures"])
                       (k/claim "counts-by-class" "figures counts the log's rows by class." "figures" ["figures"])
                       (k/claim "figures-complete" "figures answers every question a reader of the log asks." "figures" ["figures"])
                       (k/justify "why-complete" "figures" "figures-complete" ["counts-by-gate" "counts-by-class"]))})
(h/step! "designed: judge gets the premises, the justification, the forms"
         {:judge ["counts-by-class" "counts-by-gate" "figures-complete" "why-complete"]
          :judge-truth ["counts-by-class" "counts-by-gate"] :cleared? false})
(h/round!)
(h/step! "one round settles everything" {:judge [] :cleared? true :settled ["counts-by-class" "counts-by-gate" "figures-complete"]})
(h/layer! "layer-1" ["counts-by-gate" "counts-by-class"])
(h/step! "built; trail current" {:stale-trail [] :cleared? true})
(h/qa!)
(h/step! "QA confirms the Done-when" {:intent (fn [m] (every? #{:live} (vals m)))})
(h/report! (str (first *command-line-args*) "/report.edn"))
