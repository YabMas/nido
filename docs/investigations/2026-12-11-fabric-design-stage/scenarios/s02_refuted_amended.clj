;; S2 — a round refutes a claim ("the ask is flat"); the designer amends its text only. Only the
;; amended claim is asked again, and confirming it must clear the old finding. Then the code under
;; the module changes, and both claims that read it are due.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s02-refuted-amended" (first *command-line-args*))
(h/intent! {:goal "An agent can ask the person several questions at once" :done-when ["an ask carries questions"] :realizing ["ask"]})
(h/code! "sim/ask.clj" "(ns sim.ask)\n(defn ask [qs] {:questions qs})\n")
(defn design [ask-doc]
  (h/canvas! {:design ["ask-takes-questions" "ask-halts-turn"]
              :reads {"ask-takes-questions" ["ask"] "ask-halts-turn" ["ask"]} :code-of {"ask" "sim.ask"}
              :body (str (k/grouping "ask" "Asking the person.") (k/levels ["ask"])
                         (k/claim "ask-takes-questions" ask-doc "ask" ["ask"])
                         (k/claim "ask-halts-turn" "An ask halts its turn until answered." "ask" ["ask"]))}))
(design "An ask carries a single question.")
(h/round! :verdicts {"ask-takes-questions" :fails})
(h/step! "round 1 refutes ask-takes-questions" {:judge ["ask-takes-questions"] :cleared? false :settled ["ask-halts-turn"]})
(design "An ask carries one or more questions.")
(h/step! "text amended: only it is asked, its sibling stays settled" {:judge ["ask-takes-questions"] :settled ["ask-halts-turn"]})
(h/round!)
(h/step! "round 2 confirms the amendment; the old finding is cleared" {:judge [] :cleared? true})
(h/code! "sim/ask.clj" "(ns sim.ask)\n(defn ask [qs] {:questions (vec qs)})\n")
(h/step! "code under the module changes: both are due" {:judge ["ask-halts-turn" "ask-takes-questions"] :cleared? false})
(h/report! (str (first *command-line-args*) "/report.edn"))
