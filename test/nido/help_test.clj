(ns nido.help-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tasks.nido-help :as help]))

(deftest help-covers-the-coordination-layer
  (let [titles (set (map :title @#'help/groups))
        all-tasks (set (map first (mapcat :tasks @#'help/groups)))]
    (is (contains? titles "Workstreams / coordination"))
    (is (contains? all-tasks "nido:tui"))
    (is (contains? all-tasks "nido:runtime:up"))
    (is (contains? all-tasks "nido:tickets:list"))))

(deftest every-verb-a-text-tells-a-person-to-run-is-a-task
  (let [task? (into #{} (map str) (keys (:tasks (edn/read-string {:default (fn [_ v] v)} (slurp "bb.edn")))))
        ;; a prefix of its namespace's verbs, as in `nido:ticket:*`, is no verb
        ;; the core store names the verb of the older release that carries a store onto its log
        older? #{"nido:core:migrate"}
        group? (into #{} (mapcat #(rest (reductions (fn [a b] (str a ":" b)) (str/split % #":")))) task?)]
    (is (= [] (vec (remove task? (map first (mapcat :tasks @#'help/groups))))) "listed by nido:help")
    (is (= [] (vec (for [f (concat (fs/glob "src" "**.clj") ["README.md" "CLAUDE.md" "docs/reference/cutover.md" "docs/reference/runtime.md"])
                         [_ verb] (re-seq #"\bbb (nido:[a-z][a-z0-9:-]*[a-z0-9])" (slurp (str f)))
                         :when (not (or (task? verb) (group? verb) (older? verb)))]
                     [(str f) verb]))))))
