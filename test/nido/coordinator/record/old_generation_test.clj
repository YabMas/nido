(ns nido.coordinator.record.old-generation-test
  "A ledger a generation was opened on, while a person could open one: every record of it still
   reads, and today's appends join it, but nothing opens another."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.seats :as seats]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.platform.core :as core]
   [nido.test.old-records :as old-records]))

(def ^:private a-generation
  {:format :generation :recut {:seq 2} :words "split it" :ids ["agg" "split"] :base-rev "abc"
   :falsified [{:claim "one-summing-path" :by "a second path sums the lines"}]})

(defn- an-old-ledger!
  "An intent (1), a re-cut (2) and the generation a person opened from it (3). Its id."
  []
  (let [id (:id (ws/create! :brian {:external-refs []}))]
    (old-records/writes-old-records
     (fn []
       (ws/append-entry! :brian id {:kind :intent} (pr-str {:format :intent :goal "g" :done-when ["d"]}))
       (ws/append-stamped! :brian id {:format :recut :by {:as :person} :ids ["agg" "split"] :why "two secrets"})
       (old-records/open-generation! :brian id a-generation)))
    id))

(deftest a-generation-opened-once-still-reads-and-none-is-opened-now
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [id      (an-old-ledger!)
              entries #(:entries (ws/read-ws :brian id))]
          (testing "the record reads as written, and cuts the ledger as it did"
            (is (= a-generation (select-keys (ws/entry-at-seq :brian id 3) (keys a-generation))))
            (is (= a-generation (select-keys (seats/inherited :brian id) (keys a-generation))))
            (is (str/includes? (report/report->markdown (ws/entry-at-seq :brian id 3)) "split it"))
            (is (= 2 (generation/current (entries))))
            (is (= 1 (generation/generation-of (entries) 2)))
            (is (= #{"agg" "split"} (generation/fixed-ids (ws/read-ws :brian id)))))
          (testing "today's appends join it"
            (ws/append-entry! :brian id {:kind :note} "a note")
            (is (= 2 (generation/generation-of (entries) 4))))
          (testing "and every append refuses another"
            (doseq [open [#(ws/append-entry! :brian id {:kind :generation} (pr-str a-generation))
                          #(ws/check-entry :brian id {:kind :generation} (pr-str a-generation))
                          #(ws/appending! :brian id (fn [{:keys [append!]}]
                                                      (append! {:kind :generation} (pr-str a-generation))))]]
              (is (thrown? Exception (open))))
            (is (= 4 (count (entries))) "and writes nothing"))))
      (finally (fs/delete-tree tmp)))))
