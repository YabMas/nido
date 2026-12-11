;; S9 — a claim that says two things. Its form fails: it goes to the designer, and the judge is not
;; asked it again round after round. Split, each half is asked once.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s09-compound" (first *command-line-args*))
(h/intent! {:goal "Landing is safe" :done-when ["land refuses red"] :realizing ["land"]})
(h/canvas! {:design ["land-safe"] :reads {"land-safe" ["land"]} :code-of {}
            :body (str (k/grouping "land" "Landing.") (k/levels ["land"])
                       (k/claim "land-safe" "Landing refuses a red suite. Landing never pushes a conflict." "land" ["land"]))})
(h/round! :compound #{"land-safe"})
(h/step! "form fails: the designer splits it" {:designer ["land-safe"] :judge [] :cleared? false})
(h/round!)
(h/step! "a second round asks the judge nothing" {:judge [] :designer ["land-safe"]})
(h/canvas! {:design ["land-refuses-red" "land-no-conflict"] :reads {"land-refuses-red" ["land"] "land-no-conflict" ["land"]} :code-of {}
            :body (str (k/grouping "land" "Landing.") (k/levels ["land"])
                       (k/claim "land-refuses-red" "Landing refuses a red suite." "land" ["land"])
                       (k/claim "land-no-conflict" "Landing never pushes a conflict." "land" ["land"]))})
(h/step! "split" {:judge ["land-no-conflict" "land-refuses-red"] :designer []})
(h/round!)
(h/step! "asked once, cleared" {:judge [] :cleared? true})
(h/report! (str (first *command-line-args*) "/report.edn"))
