(ns nido.core.rebase-owed-test
  "A moved main noted on a workstream, the rebase its units then owe, and the outcome each records —
   the core's half of keeping a workstream rebased on its project's main [rebase-owed-is-state]
   [code-held-admits-the-rebase]."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.test.sessions :as sessions]))

(def ^:private id* {:project :nido :external-refs [] :created-at "2026-12-04T00:00:00Z"})
(def ^:private spec {:executor :fake :instructions "do the thing"})

(defn- step! [state c]
  (let [[s _ r] (d/step state c)]
    (is (nil? r) (pr-str c r))
    s))

(defn- steps [state commands] (reduce step! state (sessions/expand commands)))

(defn- refusal [state command] (:reason (nth (d/step state command) 2)))

(defn- ws
  "A recorded workstream with open units u1 (project p) and u2 (project q), each with a session."
  []
  (steps d/empty-state [{:command :create-workstream :identity id*}
                        {:command :open-unit :unit "u1" :project "p" :goal "g" :session-cwd "/w1"}
                        {:command :open-unit :unit "u2" :project "q" :goal "g" :session-cwd "/w2"}]))

(defn- note [project commit at & holding]
  {:command :note-main-moved :project project :commit commit :observed-at at :holding (vec holding)})

(defn- main-moved-items [state]
  (filter #(= :main-moved (:kind %)) (vals (:inbox state))))

(deftest a-noted-main-makes-the-units-of-its-project-owe-a-rebase
  (let [s (steps (ws) [(note "p" "c1" 10)])]
    (is (= [{:unit "u1" :project "p" :onto "c1"}] (d/rebases-owed s)) "only the unit in that project")
    (is (= [{:kind :main-moved :project "p" :commit "c1"}]
           (map #(dissoc % :id) (main-moved-items s))) "and the conductor is told, naming the commit")
    (testing "a unit already holding the commit owes nothing, and nobody is told"
      (let [s (steps (ws) [(note "p" "c1" 10 "u1")])]
        (is (empty? (d/rebases-owed s)))
        (is (empty? (main-moved-items s)))))))

(deftest admission-is-ordered-by-observation-time-alone
  (let [s (steps (ws) [(note "p" "c2" 20)])]
    (is (= :not-newer-than-noted (refusal s (note "p" "c1" 10))) "an older observation arriving late")
    (is (= :not-newer-than-noted (refusal s (note "p" "c3" 20))) "or one no later")
    (testing "a newer observation of the same commit is accepted, and tells nobody again"
      (let [s2 (steps s [(note "p" "c2" 30)])]
        (is (= 1 (count (main-moved-items s2))))
        (is (= 30 (get-in s2 [:mains "p" :observed-at])))))
    (testing "a newer observation returning to an older commit is accepted"
      (let [s2 (steps s [(note "p" "c1" 40)])]
        (is (= "c1" (get-in s2 [:mains "p" :commit])))))))

(deftest a-second-move-supersedes-the-first-unheard-item
  (let [s (steps (ws) [(note "p" "c1" 10) (note "p" "c2" 20)])]
    (is (= [{:kind :main-moved :project "p" :commit "c2"}] (map #(dissoc % :id) (main-moved-items s))))
    (is (= [{:unit "u1" :project "p" :onto "c2"}] (d/rebases-owed s)))))

(deftest a-recorded-rebase-sets-the-base-and-lands-on-the-ledger-in-one-commit
  (let [s (steps (ws) [(note "p" "c1" 10)])
        [s2 events] (d/step s {:command :record-rebase :unit "u1" :onto "c1" :at "2026-12-04T01:00:00Z"})]
    (is (empty? (d/rebases-owed s2)))
    (is (= [:rebase-recorded :entry-appended] (map :event events)))
    (is (= {:format :rebased :unit "u1" :onto "c1"} (edn/read-string (:content (second events)))))
    (is (= :rebased (:kind (peek (:ledger s2)))))
    (is (= (:jobs s) (:jobs s2)) "no job changes")
    (is (= :not-the-noted-main (refusal s {:command :record-rebase :unit "u1" :onto "c0" :at "t"})))))

(deftest a-failed-rebase-discharges-that-commit-until-main-moves-again
  (let [s (steps (ws) [(note "p" "c1" 10)])
        [s2 events] (d/step s {:command :record-rebase-failed :unit "u1" :onto "c1" :at "t"
                               :reason "main's checks fail"})]
    (is (= [:rebase-failure-recorded :entry-appended] (map :event events)))
    (is (= {:format :rebase-failed :unit "u1" :onto "c1" :reason "main's checks fail"}
           (edn/read-string (:content (second events)))))
    (is (nil? (get-in s2 [:units "u1" :base])) "the base is left as it was")
    (is (empty? (d/rebases-owed s2)) "no retry onto the same commit")
    (is (= :failure-needs-a-reason
           (refusal s {:command :record-rebase-failed :unit "u1" :onto "c1" :at "t" :reason " "})))
    (let [s3 (steps s2 [(note "p" "c2" 20)])]
      (is (= [{:unit "u1" :project "p" :onto "c2"}] (d/rebases-owed s3)) "owed again once main moves on"))))

(deftest no-rebase-outcome-is-recorded-while-no-main-is-noted
  (doseq [c [{:command :record-rebase :unit "u1" :at "t"}
             {:command :record-rebase-failed :unit "u1" :at "t" :reason "r"}]]
    (is (= :no-noted-main (refusal (ws) c)) (str (:command c) " onto no commit"))))

(deftest a-unit-opened-under-a-noted-main-takes-it-as-its-base
  (let [s (steps (ws) [(note "p" "c1" 10 "u1")
                       {:command :open-unit :unit "u3" :project "p" :goal "g"}])]
    (is (= "c1" (get-in s [:units "u3" :base])))
    (is (empty? (d/rebases-owed s)))))

(deftest a-closed-workstream-notes-nothing
  (let [s (steps d/empty-state [{:command :create-workstream :identity id*} {:command :close-workstream}])]
    (is (= :workstream-closed (refusal s (note "p" "c1" 10))))))

(deftest runs-journals-and-loops-note-nothing
  (doseq [s [(first (d/step d/empty-state {:command :start-unit-of-work :unit-of-work {:id "r" :project "p" :goal "g"} :spec spec}))
             (first (d/step d/empty-state {:command :open-journal :journal {:project "p" :name "j"}}))]]
    (is (some? (refusal s (note "p" "c1" 10))))))

(defn- held
  "`state` with the recipe running and no design cleared."
  [state]
  (reduce (fn [s kind] (step! s {:command :append-entry :after (d/latest-seq s)
                                 :row {:kind kind :at "t" :ext "edn"} :content "{}"}))
          state [:activated :design]))

(defn- started [state cmd]
  (get-in (first (d/step state (merge {:command :start-job :job "t" :unit "u1" :spec spec} cmd)))
          [:jobs "t" :spec]))

(deftest a-held-workstream-still-rebases
  (let [s (held (steps (ws) [(note "p" "c1" 10)]))]
    (is (= :design-not-cleared (d/code-held s)))
    (is (= [{:unit "u1" :project "p" :onto "c1"}] (d/rebases-owed s)) "the rebase is owed while held")
    (testing "the job marked as the rebase of an owing unit is not read-only"
      (let [sp (started s {:rebase? true})]
        (is (not (:read-only? sp)))
        (is (= "c1" (:rebase-onto sp)))
        (is (re-find #"owed rebase" (:instructions sp)))
        (is (re-find #"nido:workstream:rebase" (:instructions sp)))))
    (testing "an unmarked held job stays read-only, and its preamble names the verb as allowed"
      (let [sp (started s {})]
        (is (:read-only? sp))
        (is (re-find #"nido:workstream:rebase" (:instructions sp)))))
    (testing "a job marked as the rebase on a unit that owes none is read-only"
      (is (:read-only? (started (held (ws)) {:rebase? true}))))
    (testing "the command cannot mark itself :read-only? false or name its own rebase"
      (is (not (contains? (started (ws) {:spec (assoc spec :rebase-onto "x")}) :rebase-onto))))))

(deftest only-the-held-rebase-turn-drops-a-caller-s-read-only
  ;; [code-held-admits-the-rebase]: the design declares no break of job admission outside
  ;; code-held, so a caller's :read-only? stands on every job but the held rebase job
  (let [ro    (assoc spec :read-only? true)
        owing (steps (ws) [(note "p" "c1" 10)])]
    (testing "a job outside code-held keeps the :read-only? its command gave"
      (is (true? (:read-only? (started (ws) {:spec ro}))))
      (is (true? (:read-only? (started owing {:spec ro}))) "an owing unit's unmarked job too")
      (is (true? (:read-only? (started owing {:spec ro :rebase? true})))
          "and an unheld rebase job: nothing held is lifted, so nothing is dropped"))
    (testing "a command that gives none is started without one outside code-held"
      (is (not (contains? (started owing {:rebase? true}) :read-only?))))
    (testing "the held rebase job of an owing unit has it dropped"
      (let [sp (started (held owing) {:spec ro :rebase? true})]
        (is (not (contains? sp :read-only?)))
        (is (= "c1" (:rebase-onto sp)))))
    (testing "every other held job is read-only, whatever its command gave"
      (is (true? (:read-only? (started (held owing) {:spec (assoc spec :read-only? false)}))))
      (is (true? (:read-only? (started (held (ws)) {:spec ro :rebase? true})))))))
