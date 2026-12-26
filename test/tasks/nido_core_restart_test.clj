;; test/tasks/nido_core_restart_test.clj
(ns tasks.nido-core-restart-test
  "Every landing upgrades the core, so one session's landing restarts it under every other session's
   review and landing: the verbs that run those wait the restart out."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.core.client :as client]
   [nido.core.release :as release]
   [nido.session.lifecycle :as lifecycle]
   [nido.review.cwd :as rcwd]
   [tasks.nido-envision :as envision]
   [tasks.nido-land :as land]
   [tasks.nido-workstream :as workstream]))

(defn- waits-in
  "How long a core request made while `f` runs its work waits for a core, `f` given the function
   that does the work."
  [f]
  (let [seen (atom ::never-ran)]
    (f (fn [& _] (reset! seen client/*restart-wait-ms*) 0))
    @seen))

(deftest review-and-landing-verbs-wait-out-a-core-restart
  (doseq [[verb f]
          {"nido:review:loop, nido:review:design"
           (fn [work] (with-redefs [lifecycle/worktree-from-cwd (constantly nil)
                                    rcwd/owner                  (constantly nil)]
                        (envision/as-review-job "nido:review:loop" [] work)))
           "nido:land:check"
           (fn [work] (with-redefs [land/check work
                                    ;; in a landing's own suite the mark is inherited: this is no landing
                                    tasks.nido-land/landing-env (constantly nil)]
                        (land/cmd)))
           "nido:land"
           (fn [work] (with-redefs [tasks.nido-land/in-landing-job? (constantly true)
                                    land/land work]
                        (land/land-cmd)))
           "nido:workstream:pr:land"
           (fn [work] (with-redefs [tasks.nido-workstream/pr-land*
                                    (fn [_] (work) {:status :ok :via :queued})]
                        (with-out-str (workstream/pr-land-cmd))))}]
    (testing verb
      (is (= release/upgrade-timeout-ms (waits-in f))))))
