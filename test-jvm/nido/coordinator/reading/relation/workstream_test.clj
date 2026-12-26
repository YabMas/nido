(ns nido.coordinator.reading.relation.workstream-test
  "What the relations hold of one workstream alone: its ledger's index, how it was closed, what it was
   bound to and the progress of the review it is claimed for."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.core.derived :as derived]
   [nido.core.facts :as facts]
   [nido.test.relations :as r]))

(def ^:private k "p/ws-a")
(def ^:private rels [:ledger-index :ws-closure :binding])

(deftest a-ledger-reads-as-its-index-whatever-is-appended
  (r/call-in-world
   (fn [w]
     (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                (r/append {:format :intent :goal "g" :done-when ["d"]})
                (r/append {:format :closed :outcome :done :by :nido}))
     (is (= {:outcome :done} (select-keys (:closure (first (r/rows w :ws-closure {:ws k}))) [:outcome])))
     (r/commit! w k (r/append {:format :reopened :stage :in-progress :by :person}))
     (is (empty? (r/rows w :ws-closure {:ws k})) "opened again, it stands closed no more")
     (r/a-walk w 7 80 #(r/an-entry %1 %2 k) (fn [_] (is (= [] (r/differences w rels)))))
     (is (empty? (r/undeclared w))))))

(deftest a-claim-shows-the-progress-its-own-loop-wrote-last
  (r/call-in-world
   (fn [w]
     (let [claim {:command :take-review-claim :loop "l1" :kind :diff-review :target "t" :lease-ms 1000000}
           held  #(map :progress (r/rows w :claim-progress {:ws k}))
           wrote (fn [l n] {:command :append-record :after n :record {:kind :progress :progress {:round n}}})]
       (r/commit! w k (r/born "p" {:qa nil :landing :push-main}))
       (doseq [l ["l1" "l2"]]
         (r/commit! w (str "loop:p/" l) {:command :open-loop :loop {:id l :project "p" :ws "ws-a" :kind :diff-review}}))
       (r/commit! w k claim)
       (is (empty? (held)) "it wrote none")
       (r/commit! w "loop:p/l1" (wrote "l1" 0) (wrote "l1" 1))
       (r/commit! w "loop:p/l2" (wrote "l2" 0))
       (is (= [{:round 1}] (held)) "its newest, and no other loop's")
       (r/commit! w k {:command :release-review-claim :loop "l1"})
       (testing "let go, it shows none" (is (empty? (held))))
       (is (empty? (r/undeclared w)))))))

(deftest a-path-in-a-row-is-the-one-it-is-under-the-home
  (r/call-in-world
   (fn [w]
     (binding [facts/*home* {:home r/home :rehome identity}]
       (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                  {:command :open-unit :unit "u" :project "p" :goal "g"}
                  {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :done
                   :session-name "s" :cwd (str r/home "/sessions/p/s") :writable [(str r/home "/wt/s")]}))
     (let [kept?  #(or (#{"sessions/p/s" "wt/s"} %) (and (map? %) (contains? % :home-relative)))
           holds  (fn [rel found?] (some found? (tree-seq coll? seq (r/rows w rel))))]
       (is (holds :ws-state kept?) "the log's form, which the stream fold keeps")
       (is (= [] (filterv #(holds % kept?) (keys derived/relations))))
       (is (holds :ws-aspect #{(str r/home "/sessions/p/s")}))))))
