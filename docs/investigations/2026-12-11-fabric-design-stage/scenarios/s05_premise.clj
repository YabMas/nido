;; S5 — a guarantee derived by a justification from two premises. One premise is refuted: the
;; derived claim falls with it, the judge is asked the premise alone (the root cause), and
;; confirming the premise again restores both.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s05-premise" (first *command-line-args*))
(h/intent! {:goal "The board says what each workstream owes" :done-when ["owed is right"] :realizing ["standing"]})
(h/code! "sim/standing.clj" "(ns sim.standing)\n(defn cleared? [w] (:cleared w))\n(defn stale [w] (:stale w))\n")
(h/canvas! {:design ["cleared-read" "stale-read" "owed-right"]
            :justifications {"why-owed" {:target "owed-right" :premises ["cleared-read" "stale-read"]}}
            :reads {"cleared-read" ["standing"] "stale-read" ["standing"] "owed-right" ["standing"]}
            :code-of {"standing" "sim.standing"}
            :body (str (k/grouping "standing" "Standing.") (k/levels ["standing"])
                       (k/claim "cleared-read" "Clearance is read from the decision." "standing" ["standing"])
                       (k/claim "stale-read" "Staleness is read from the trail." "standing" ["standing"])
                       (k/claim "owed-right" "What is owed follows clearance and staleness." "standing" ["standing"])
                       (k/justify "why-owed" "standing" "owed-right" ["cleared-read" "stale-read"]))})
(h/round!)
(h/step! "all settled" {:judge [] :cleared? true})
(h/rebut! "stale-read")
(h/step! "a premise is rebutted: the derived claim falls; only the premise is asked"
         {:cleared? false :judge ["stale-read"] :settled ["cleared-read"]})
(h/round!)
(h/step! "the premise is confirmed again: the finding clears, both stand" {:judge [] :cleared? true})
(h/report! (str (first *command-line-args*) "/report.edn"))
