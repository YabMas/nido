(ns nido.core.mains-test
  "The rebases owed onto each project's newest main, whichever workstream was told of it."
  (:require
   [clojure.test :refer [deftest is]]
   [nido.test.relations :as r]))

(def ^:private streams ["p/a" "p/b" "q/a"])

(defn- noted [project at] {:command :note-main-moved :project project :commit (str "c" at) :observed-at at :holding []})

(defn- a-command [rng w]
  (let [k (r/pick rng streams)
        p (r/pick rng ["p" "p" "q"])]
    (case (int (r/pick rng (range 6)))
      (0 1 2) [k (noted p (r/pick rng (range 1 40)))]
      3 [k {:command :open-unit :unit (r/pick rng ["u" "v"]) :project p :goal "g"}]
      4 [k {:command :hold-unit :unit (r/pick rng ["u" "v"])}]
      5 [k (r/pick rng [(when (zero? (r/pick rng (range 10))) {:command :close-workstream :by "person"})
                        {:command :give-grant :grant :merge :by "person" :position (r/pick rng (range 9))}])])))

(deftest every-open-unit-owes-a-rebase-onto-its-projects-newest-main
  (r/call-in-world
   (fn [w]
     (doseq [k streams] (r/commit! w k (r/born (subs k 0 1) {:qa nil :landing :push-main})))
     (r/commit! w "p/a" {:command :open-unit :unit "u" :project "p" :goal "g"} (noted "p" 5))
     (r/commit! w "p/b" (noted "p" 9))
     (is (= #{{:ws "p/a" :onto "c9"}} (set (map #(select-keys % [:ws :onto]) (r/rows w :rebases-owed))))
         "told on another workstream")
     (r/a-walk w 3 200 a-command (fn [i] (is (= [] (r/differences w [:rebases-owed])) (str "at " i))))
     (is (empty? (r/undeclared w))))))
