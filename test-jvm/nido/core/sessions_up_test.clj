(ns nido.core.sessions-up-test
  "Which sessions of the clutch are up, as the relation keeps them, against what each Session's state says."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.test.relations :as r]))

(defn- opens [id] {:command :open-session :session {:id id :project "p" :instance-id id}})
(defn- joins [n] {:command :record-session-member :name n :member {:lite? true}})
(defn- leaves [n] {:command :record-session-member-left :name n})

(defn- up [w] (into #{} (map (juxt :project :name)) (r/rows w :live-session)))

(deftest a-session-is-up-while-any-session-of-its-project-holds-it
  (r/call-in-world
   (fn [w]
     (r/commit! w "session:p/s1" (opens "s1") (joins "a") (joins "b"))
     (r/commit! w "session:p/s2" (opens "s2") (joins "a"))
     (is (= #{["p" "a"] ["p" "b"]} (up w)))
     (r/commit! w "session:p/s1" (leaves "a"))
     (is (= #{["p" "a"] ["p" "b"]} (up w)) "the other Session still holds it")
     (r/commit! w "session:p/s2" (leaves "a"))
     (is (= #{["p" "b"]} (up w)))
     (testing "a subscriber hears of a session that goes, and nothing of a move that changes none"
       (is (= [["p" "a"]] (keys (r/told w :live-session))))
       (r/commit! w "session:p/s2" (joins "b"))
       (is (nil? (r/told w :live-session))))
     (is (= [] (r/differences w [:live-session]))))))

(deftest what-is-up-is-what-the-states-say-whatever-moves
  (doseq [seed (range 1 5)]
    (r/call-in-world
     (fn [w]
       (r/a-walk w seed 80
                 (fn [rng _]
                   (let [id (r/pick rng ["s1" "s2" "s3"]) n (r/pick rng ["a" "b" "c"])]
                     [(str "session:p/" id) (case (int (r/pick rng (range 5))) 0 (opens id) (1 2) (joins n) (leaves n))]))
                 (fn [i] (is (= [] (r/differences w [:live-session])) (str "seed " seed " at " i))))))))
