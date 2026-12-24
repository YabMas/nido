(ns nido.boot.carry-closes-test
  "The intake host's own pass over a project closes in the core what a lane closed on its ledger
   alone, and nothing it reads as open work is left of it."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.boot.intake :as intake]
   [nido.coordinator.lane.establish :as establish]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.lane.start :as start]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (f))
         (finally (fs/delete-tree tmp)))))

(defn- read-as
  "How `ws-id` stands: open in the core, and its page among those intake polls."
  [ws-id]
  [(work/core-open? :brian ws-id) (count (intake/linked-pages :brian))])

(deftest a-round-resolved-between-phases-is-closed-in-the-core-again
  (with-tmp
    (fn []
      (let [id (:id (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-1" :page-id "p1" :title "T"}]}))]
        (ws/close! :brian id :between-phases 3)
        (#'intake/settle-project! :brian)
        (is (= [false 0] (read-as id)))
        (with-redefs [start/start-ticket! (constantly {:decision :none})]
          (work/file-findings! :brian id {:items [{:summary "A" :severity :tweak}]}))
        (#'intake/settle-project! :brian)
        (is (= [true 1] (read-as id)) "a round under way is open work")
        (findings/resolve! :brian id ["f1"] "commit abc")
        (#'intake/settle-project! :brian)
        (is (= [false 0] (read-as id)))))))

(deftest a-birth-whose-unit-never-opened-is-closed-in-the-core-once-it-answers
  (with-tmp
    (fn []
      (let [away (fn [& _] (throw (ex-info "core away" {})))]
        (is (thrown? Exception (establish/start! {:open! away :state away :close! away} :brian "candidate")))
        (let [[{:keys [id]}] (ws/project-records :brian)]
          (is (true? (work/core-open? :brian id)))
          (#'intake/settle-project! :brian)
          (is (= [false 0] (read-as id))))))))
