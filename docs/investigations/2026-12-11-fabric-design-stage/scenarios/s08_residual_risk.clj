;; S8 — a judge refutes a guarantee nobody can cheaply make true; the person takes it as residual
;; risk. In the fabric a guarantee cannot be accepted: the designer restates it as an assumption,
;; and the person accepts it and the finding. Editing it later voids the acceptance.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s08-residual-risk" (first *command-line-args*))
(h/intent! {:goal "Sessions survive a reboot" :done-when ["revive restores sessions"] :realizing ["revive"]})
(defn design [kind doc]
  (h/canvas! {:design (cond-> ["revive-restores"] (= kind "guarantee") (conj "revive-fits-budget"))
              :assumptions (if (= kind "assumption") ["revive-fits-budget"] [])
              :reads {"revive-restores" ["revive"] "revive-fits-budget" ["revive"]} :code-of {}
              :body (str (k/grouping "revive" "Revive.") (k/levels ["revive"])
                         (k/claim "revive-restores" "Revive restores every session that was up." "revive" ["revive"])
                         (k/claim "revive-fits-budget" doc "revive" ["revive"] :kind kind))}))
(design "guarantee" "Revive admits sessions under the memory budget.")
(h/round! :verdicts {"revive-fits-budget" :fails})
(h/step! "refuted" {:cleared? false :judge ["revive-fits-budget"]})
(h/person! :accept #{"revive-fits-budget"})
(h/step! "a person cannot accept a guarantee: nothing routes to them" {:person [] :cleared? false})
(design "assumption" "Revive admits sessions under the memory budget.")
(h/step! "restated as an assumption: it goes to the person" {:person ["revive-fits-budget"] :cleared? false})
(h/person! :accept #{"revive-fits-budget"})
(h/step! "accepted with its finding: cleared" {:person [] :cleared? true})
(design "assumption" "Revive admits sessions under the fleet's memory budget, newest first.")
(h/step! "edited: the acceptance no longer covers it" {:person ["revive-fits-budget"]})
(h/report! (str (first *command-line-args*) "/report.edn"))
