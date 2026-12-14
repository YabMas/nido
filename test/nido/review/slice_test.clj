(ns nido.review.slice-test
  "A drain slice's review against its recipe (interim, until drains are claims): the yardstick it is
   judged on, and the checks the implementation review runs from it."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.coordinator.record.drain :as drain]
            [nido.platform.core :as core]
            [nido.review.slice :as slice]))

(deftest a-slice-is-not-judged-on-a-site-its-coordinator-carved-off
  ;; A ready gate over "every site in the plan" held a slice to a site its coordinator had carved
  ;; out as a misfit, so its review could never pass and an autonomous drain stalled on it.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [p :nido
              d ((requiring-resolve 'nido.test.drain-claim/claimed!) p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
              v (drain/approve-recipe!
                 p d (drain/propose-recipe!
                      p d {:reason "r"
                           :recipe {:steps ["s"] :standing-orders []
                                    :ready-gates ["design:check --focus <site> for every site in the plan"]
                                    :counter {:command "bb countdown"}}}))
              c (drain/record-census! p d {:recipe v :remaining 3 :groups []})
              s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["reorder" "visibility" "mcp.change"]
                                                                :rests-on [] :census c})
                                    :nido)
              shape #(:shape (slice/yardstick p s))]
          (is (str/includes? (shape) "reorder, visibility, mcp.change") "nothing carved: the whole plan")
          (let [m (drain/record-misfit! p d {:slice s :site "mcp.change" :note "callers outside the plan"})]
            (drain/answer-misfit! p d m {:as :carved :site "mcp.change" :disposition {:to :closing}}))
          (let [y (slice/yardstick p s)]
            (is (str/includes? (:shape y) "on the drain): reorder, visibility. ")
                "the sites it is judged on leave the carved one out")
            (is (str/includes? (:shape y) "took mcp.change off this slice")
                "and name it, so a gate over every site in the plan reads without it")
            (is (= {:seq v} (:recipe y)))
            (is (= ["Step: s" "Ready gate: design:check --focus <site> for every site in the plan"]
                   (:items y))
                "the recipe stays verbatim"))
          (let [{:keys [yardstick check]} (slice/checks p s)]
            (is (= (slice/yardstick p s) yardstick) "a review of the slice checks that yardstick")
            (is (fn? check)))
          (is (nil? (slice/checks p d)) "a workstream that is no slice has no recipe to be judged on")))
      (finally (fs/delete-tree tmp)))))

(deftest the-judge-is-asked-each-item-verbatim-over-the-held-sites
  (let [y {:shape "Slice s of drain d applies recipe version 3 to the sites of its plan: a, b."
           :items ["Step: move it" "Ready gate: bb test green"]}
        p (slice/prompt y)]
    (is (str/includes? p (:shape y)))
    (is (str/includes? p "- Step: move it"))
    (is (str/includes? p "- Ready gate: bb test green"))))
