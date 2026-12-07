(ns nido.core.recipe-test
  "The recipe arc as data, advanced from a terminal Job's output (the factory design,
   ws-20261205-0d3cbd)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.recipe :as recipe]))

(defn- ended [state & {:as over}]
  (merge {:id "j" :type :x :owner {:kind :unit-of-work :id "u"} :input {} :requests []
          :timeouts {:budget 1} :opened-at 0 :admissions [] :state state :attempts []}
         over))

(def arc (recipe/recipe :arc 1))

(deftest the-arc-advances-from-typed-outputs
  (is (= {:advance :next :stage :write-baseline
          :open [{:type :survey :stage :write-baseline :input {:after "j" :output {}}}]}
         (recipe/advance arc :establish-intent (ended :succeeded :output {}))))
  (testing "the design's decision routes on its status"
    (is (= :implement (:stage (recipe/advance arc :decide-design (ended :succeeded :output {:status :cleared})))))
    (is (= :write-baseline (:stage (recipe/advance arc :decide-design (ended :succeeded :output {:status :resurvey})))))
    (is (= :design (:stage (recipe/advance arc :decide-design (ended :succeeded :output {:status :redesign}))))))
  (is (= {:advance :done} (recipe/advance arc :land (ended :succeeded :output {:landed true})))))

(deftest what-no-exit-matches-holds-for-the-person
  (is (= :held (:advance (recipe/advance arc :decide-design (ended :succeeded :output {:status :asked})))))
  (is (= :held (:advance (recipe/advance arc :implement (ended :failed)))) "no :on declared")
  (is (= :held (:advance (recipe/advance arc :implement (ended :cancelled)))))
  (is (= :held (:advance (recipe/advance arc :no-such-stage (ended :succeeded :output {}))))))

(deftest a-dispose-job-takes-only-a-declared-transition
  (let [r {:name :t :version 1 :entry :judge
           :stages [{:id :judge :job-type :dispose :mode :mechanical :exits [] :on {:failed :b}}
                    {:id :a :job-type :x :mode :authoring :exits [] :on {}}
                    {:id :b :job-type :x :mode :authoring :exits [] :on {}}]}
        in {:transitions [:a :b]}]
    (is (= :a (:stage (recipe/advance r :judge (ended :succeeded :input in :output {:transition :a})))))
    (is (= :held (:advance (recipe/advance r :judge (ended :succeeded :input in :output {:transition :c})))))
    (is (= :held (:advance (recipe/advance r :judge (ended :failed :input in))))
        "a Dispose stage's exception transitions are never taken")))

(deftest an-unknown-recipe-is-refused
  (is (thrown? clojure.lang.ExceptionInfo (recipe/recipe :arc 99))))
