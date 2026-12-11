;; S7 — a claim about a neighbouring module the workstream's intent does not reach is moot: never
;; asked, never blocking. The intent widens to reach it, and only then is it asked.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s07-scope" (first *command-line-args*))
(h/intent! {:goal "Triage files tickets" :done-when ["a ticket is filed"] :realizing ["triage"]})
(h/canvas! {:design ["triage-files" "notion-limits"]
            :reads {"triage-files" ["triage"] "notion-limits" ["notion"]} :code-of {}
            :body (str (k/grouping "triage" "Triage.") (k/grouping "notion" "The Notion client.") (k/levels ["triage" "notion"])
                       (k/claim "triage-files" "Triage files one ticket per finding." "triage" ["triage"])
                       (k/claim "notion-limits" "Notion text is cut at 2000 characters." "notion" ["notion"]))})
(h/step! "the neighbour's claim is moot" {:judge ["triage-files"] :moot ["notion-limits"]})
(h/round!)
(h/step! "cleared without it" {:judge [] :cleared? true})
(h/intent! {:goal "Triage files tickets" :done-when ["a ticket is filed"] :realizing ["triage" "notion"]})
(h/step! "scope widens: now it is asked and blocks" {:judge ["notion-limits"] :moot [] :cleared? false})
(h/report! (str (first *command-line-args*) "/report.edn"))
