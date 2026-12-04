(ns nido.coordinator.lane.rebase-test
  "lane-rebase notes a moved main on every workstream it concerns [every-open-workstream-noted]."
  (:require [clojure.test :refer [deftest is]]
            [nido.coordinator.lane.rebase :as lane]
            [nido.session.change :as change]))

(deftest every-open-workstream-with-a-unit-in-the-project-is-noted
  (let [sent (atom [])
        core {:workstreams (fn [p] (is (= :brian p))
                             [{:ws "brian/ws-a" :units [{:unit "u1" :session "s1"} {:unit "u2" :session "s2"}]}
                              {:ws "nido/ws-b" :units [{:unit "u3" :session "s3"}]}])
              :note!       (fn [ws id cmd] (swap! sent conj [ws id cmd]))}]
    (with-redefs [change/holds? (fn [p s c]
                                  (is (= [:brian "c1"] [p c]))
                                  (case s "s1" {:holds? true} "s2" {:holds? false} "s3" {:failed "worktree gone"}))]
      (lane/on-main-moved! :brian {:id "brian/c1/10" :commit "c1" :observed-at 10} core))
    (is (= [["brian/ws-a" "brian/c1/10" {:command :note-main-moved :project "brian" :commit "c1"
                                          :observed-at 10 :holding ["u1"]}]
            ["nido/ws-b" "brian/c1/10" {:command :note-main-moved :project "brian" :commit "c1"
                                         :observed-at 10 :holding []}]]
           @sent)
        "one note per workstream, keyed by the event; a working copy that cannot be read holds nothing")))
