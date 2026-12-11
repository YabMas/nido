;; S6 — a claim a rule answers ("no placeholder element"), beside a judged one. The judge is asked
;; its form only, never its truth; a change breaking the rule fails it with no judge, and routes it
;; to the designer.
(require '[sim.harness :as h] '[sim.kit :as k])
(h/start! "s06-computed" (first *command-line-args*))
(h/intent! {:goal "Every element says what it is" :done-when ["no placeholders"] :realizing ["names"]})
(def claim-id "canvas.sim.s06-computed/no-placeholders")
(defn design [extra]
  (h/canvas! {:design ["no-placeholders" "names-stable"] :computed ["no-placeholders"]
              :reads {"no-placeholders" ["names"] "names-stable" ["names"]} :code-of {}
              :body (str (k/grouping "names" "Naming.") extra (k/levels ["names"])
                         (k/claim "no-placeholders" "No placeholder grouping exists." "names" ["names"] :source "computed")
                         (k/claim "names-stable" "Names do not change." "names" ["names"])
                         "(defrelation :sim-placeholder \"The claim ?c, and a placeholder grouping exists.\" [?c]\n"
                         "  [(identity ?c \"" claim-id "\") (is ?g :fukan.common.vocab.grouping/Grouping) (identity ?g \"canvas.sim.s06-computed/placeholder\")])\n"
                         "(defrelation :sim-placeholder-fails \"no-placeholders fails.\" (:sub :fabric-computed-fails) [?c ?c] [(sim-placeholder ?c)])\n"
                         "(defrelation :sim-placeholder-holds \"no-placeholders holds.\" (:sub :fabric-computed-holds) [?c ?c]\n"
                         "  [(identity ?c \"" claim-id "\") (not (sim-placeholder ?c))])\n")}))
(design "")
(h/step! "the rule answers truth; the judge gets forms and the judged claim"
         {:judge ["names-stable" "no-placeholders"] :judge-truth ["names-stable"]})
(h/round!)
(h/step! "settled" {:judge [] :cleared? true})
(design "(Grouping placeholder \"TODO\")\n")
(h/step! "a placeholder appears: the rule fails it, the designer is asked, not the judge"
         {:cleared? false :judge [] :designer ["no-placeholders"]})
(h/report! (str (first *command-line-args*) "/report.edn"))
