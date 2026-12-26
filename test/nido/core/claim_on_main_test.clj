(ns nido.core.claim-on-main-test
  "What main holds of a drain's waiting claim, noted on its workstream
   [a-claim-s-standing-is-noted-when-it-changes]."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]))

(defn- step! [state c]
  (let [[s _ r] (d/step state c)] (is (nil? r) (pr-str c r)) s))

(defn- refusal [state c] (:reason (nth (d/step state c) 2)))

(defn- entry [after kind]
  {:command :append-entry :after after :content (pr-str {:format kind}) :row {:kind kind :at "t" :ext "edn"}})

(def ^:private drain
  "A recorded workstream with a :design at 1 and at 3, and a note between them."
  (reduce step! d/empty-state [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "t"}}
                               (entry 0 :design) (entry 1 :note) (entry 2 :design)]))

(defn- note [design at standing & {:as more}]
  (merge {:command :note-claim-on-main :design design :looked-at at :standing standing :main "m1"} more))

(def ^:private words [{:says "It holds." :held-by "rule"}])

(deftest a-claim-s-standing-is-noted-only-where-it-says-something-new
  (let [s (step! drain (note 1 10 :missing))]
    (is (= {:design 1 :standing :missing :commits [] :main "m1" :looked-at 10} (:claim-on-main s)))
    (is (= (dissoc drain :claim-on-main) (dissoc s :claim-on-main)) "and moves nothing else: nobody is woken")
    (testing "main moved and changed nothing of it: the main it was first read at stands"
      (is (= :claim-stands-as-noted (refusal s (note 1 20 :missing :main "m2")))))
    (let [landed (step! s (note 1 20 :landed :main "m2" :commits ["c1"] :generics words))
          unread (step! landed (note 1 30 :unread :main "m3" :why "no fetch"))]
      (is (= :claim-stands-as-noted (refusal landed (note 1 25 :landed :main "m3" :commits ["c1"] :generics words))))
      (is (= :unread (get-in unread [:claim-on-main :standing])) "what was read of the main before is no answer for this one")
      (is (= :claim-stands-as-noted (refusal unread (note 1 31 :unread :main "m3" :why "no fetch"))))
      (testing "one that is read again is noted, as the answer it was before"
        (is (= {:design 1 :standing :landed :commits ["c1"] :generics words :main "m3" :looked-at 40}
               (:claim-on-main (step! unread (note 1 40 :landed :main "m3" :commits ["c1"] :generics words)))))))))

(deftest a-look-that-answers-for-something-else-is-refused
  (let [s (step! drain (note 3 10 :missing))]
    (is (= :a-later-design-is-noted (refusal s (note 1 20 :landed :commits ["c"] :generics words))))
    (is (= :not-newer-than-noted (refusal s (note 3 9 :several :commits ["a" "b"]))) "a look that began before the noted one")
    (is (= :no-such-design (refusal drain (note 2 10 :missing))) "a seq that is no design's")
    (is (= :no-such-design (refusal d/empty-state (note 1 10 :missing))))
    (is (= :workstream-closed (refusal (step! drain {:command :close-workstream}) (note 1 10 :missing))))))

(deftest a-standing-says-what-it-stands-on
  (doseq [[why c] {"an unknown standing"                  (note 1 10 :approved)
                   "landed by no commit"                  (note 1 10 :landed :generics words)
                   "landed, in no words"                  (note 1 10 :landed :commits ["c"])
                   "several, naming one"                  (note 1 10 :several :commits ["c"])
                   "missing, naming one"                  (note 1 10 :missing :commits ["c"])
                   "landed on no main"                    (note 1 10 :landed :main nil :commits ["c"] :generics words)
                   "unread, not saying why"               (note 1 10 :unread)
                   "looked for at no time"                (note 1 nil :missing)}]
    (is (= :not-a-claim-standing (refusal drain c)) why))
  (is (= {:design 1 :standing :held :commits [] :generics words :looked-at 10}
         (:claim-on-main (step! drain (note 1 10 :held :main nil :generics words)))) "a held design names no main")
  (is (= {:design 1 :standing :unread :commits [] :why "no main" :looked-at 10}
         (:claim-on-main (step! drain (note 1 10 :unread :main nil :why "no main"))))))

(deftest a-noted-standing-folds-back-from-its-fact
  (doseq [c [(note 1 10 :landed :commits ["c"] :generics words) (note 1 10 :several :commits ["a" "b"])
             (note 1 10 :missing) (note 1 10 :unread :main nil :why "w") (note 1 10 :held :main nil :generics words)]
          :let [[_ events] (d/step drain c)]]
    (is (= events
           (binding [fold/*fetch* identity]
             (vec (for [e events, [f row] (#'facts/event-rows {} {} e identity)
                        back (fold/row-events (merge (facts/prune row) {:f f :ws "p/w" :tx 1 :i 0}))]
                    back)))))))
