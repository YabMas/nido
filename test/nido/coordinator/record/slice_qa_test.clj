(ns nido.coordinator.record.slice-qa-test
  "A drain slice's QA: its plan cites its batch — the plan it was started from — the QA reading
   counts plans by that yardstick, and nothing writes a :design on the slice's ledger to make it so."
  (:require
   [nido.test.drain-claim]
   [nido.test.old-records :as old-records]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.standing :as reading]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.qa-test :as qt]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.platform.project :as project]
   [tasks.nido-workstream :as tw]))

(use-fixtures :each old-records/writes-old-records)

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@b" "g@quiz"])

(def ^:private p :nido)

(def ^:private a-recipe
  {:steps ["move each call site behind the owning door"]
   :ready-gates ["bb test green"]
   :standing-orders ["run the test-suite review prompt"]
   :counter {:command "bb countdown"}})

(defn- a-slice
  "A drain with an approved recipe and a census under it, and one slice started on it:
   {:drain d :version v :slice s}."
  []
  (let [d    (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit "wrap-conn deleted"}))
        v    (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe}))
        c    (drain/record-census! p d {:recipe v :remaining 5 :due due-all})
        plan (drain/plan-slice! p d {:instances ["g@quiz"] :rests-on [] :census c})]
    {:drain d :version v :plan plan :slice (drain/start-slice! p d plan :nido)}))

(defn- recipe-plan [v plan] (-> plan (dissoc :design) (assoc :recipe {:seq v})))

(defn- batch-plan [n plan] (-> plan (dissoc :design) (assoc :batch {:plan n})))

(defn- add! [ws-id kind record]
  (ws/append-entry! p ws-id {:kind kind} (pr-str record))
  (count (:entries (ws/read-ws p ws-id))))

(defn- refusal [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(defn- yardstick
  ([ws-id] (yardstick p ws-id))
  ([project ws-id] (reading/qa-yardstick (entry/ledger-of project ws-id (ws/read-ws project ws-id)))))

(deftest the-yardstick-is-chosen-by-class
  (qt/with-tmp
    (fn [_]
      (testing "a slice's yardstick is its batch, and it has no governing design"
        (let [{:keys [drain plan slice]} (a-slice)]
          (is (= {:batch {:plan plan}} (yardstick slice)))
          (is (nil? (standing/governing-design p slice)))
          (testing "a newer recipe version is method under the same claim: the yardstick stays"
            (drain/approve-recipe! p drain (drain/propose-recipe! p drain {:reason "second" :recipe a-recipe}))
            (drain/rebase-slice! p slice)
            (is (= {:batch {:plan plan}} (yardstick slice))))))
      (testing "any other workstream's yardstick is its governing design, and nil while it has none"
        (let [[id add!] (qt/ledger)]
          (is (nil? (yardstick :brian id)))
          (let [d (qt/designed! add!)]
            (is (= {:design {:seq d}} (yardstick :brian id)))
            (is (= d (:seq (standing/governing-design :brian id))))))))))

(deftest a-plan-cites-exactly-the-yardstick-its-reading-counts
  (qt/with-tmp
    (fn [_]
      (testing "the schema takes exactly one citation"
        (is (report/validate-event :qa-plan (batch-plan 3 (qt/none-plan 1))))
        (is (report/validate-event :qa-plan (recipe-plan 3 (qt/none-plan 1))) "one from before claims reads")
        (is (thrown? Exception (report/validate-event :qa-plan (assoc (qt/none-plan 1) :batch {:plan 3}))))
        (is (thrown? Exception (report/validate-event :qa-plan (dissoc (qt/none-plan 1) :design)))))
      (let [{:keys [drain version plan slice]} (a-slice)]
        (testing "a slice's plan citing a design is refused, naming the batch citation it must carry"
          (is (str/includes? (str (refusal #(add! slice :qa-plan (qt/none-plan 1))))
                             (str "{:batch {:plan " plan "}}"))))
        (testing "a slice's plan citing a recipe version is refused: method is no yardstick"
          (is (str/includes? (str (refusal #(add! slice :qa-plan (recipe-plan version (qt/none-plan 1)))))
                             (str "{:batch {:plan " plan "}}"))))
        (testing "a slice's plan citing another batch is refused"
          (is (some? (refusal #(add! slice :qa-plan (batch-plan (inc plan) (qt/none-plan 1)))))))
        (testing "a slice's plan citing its batch is taken, before and after a rebase"
          (is (nil? (refusal #(add! slice :qa-plan (batch-plan plan (qt/product-plan 1))))))
          (drain/approve-recipe! p drain (drain/propose-recipe! p drain {:reason "second" :recipe a-recipe}))
          (drain/rebase-slice! p slice)
          (is (nil? (refusal #(add! slice :qa-plan (batch-plan plan (qt/none-plan 1)))))))
        (testing "nothing on the slice's ledger is a :design"
          (is (not-any? #(= :design (:kind %)) (:entries (ws/read-ws p slice))))))
      (testing "any other workstream's plan citing a batch is refused, naming the design citation"
        (let [[id add!] (qt/ledger)
              d (qt/designed! add!)]
          (is (str/includes? (str (refusal #(add! :qa-plan (batch-plan d (qt/none-plan d)))))
                             "{:design {:seq N}}"))
          (is (nil? (refusal #(add! :qa-plan (qt/none-plan d))))))))))

(deftest a-slice-reads-qa-from-its-plan-as-soon-as-it-is-recorded
  (qt/with-tmp
    (fn [_]
      (with-redefs [project/qa (constantly :browser)]
        (testing "a :none plan reads not applicable at once, and the brief renders from it"
          (let [{:keys [plan slice]} (a-slice)
                out #(with-out-str (tw/show* {:project "nido" :ws-id slice}))]
            (is (= :owed (:state (pipeline/qa p slice))))
            (is (str/includes? (out) "no QA plan cites its QA yardstick"))
            (let [pl (add! slice :qa-plan (batch-plan plan (qt/none-plan 1)))]
              (is (= {:state :not-applicable :plan pl :surface :none :walks [] :earlier []}
                     (select-keys (pipeline/qa p slice) [:state :plan :surface :walks :earlier])))
              (is (str/includes? (out) "── landing QA brief ──\nQA instructions\n\nNothing a user sees changes")))))
        (testing "a :product plan stands owed until a walk of it passes, and the brief carries its steps"
          (let [{:keys [plan slice]} (a-slice)
                pl (add! slice :qa-plan (batch-plan plan (qt/product-plan 1)))]
            (is (= {:state :owed :plan pl :surface :product}
                   (select-keys (pipeline/qa p slice) [:state :plan :surface])))
            (let [w (add! slice :qa-walk (qt/walk pl [["open" :pass] ["check" :pass]]))
                  o (with-out-str (tw/show* {:project "nido" :ws-id slice}))]
              (is (= {:state :passed :plan pl :walks [w]}
                     (select-keys (pipeline/qa p slice) [:state :plan :walks])))
              (is (str/includes? o "1. As teacher: Do open.")))))))))

(deftest a-plan-renders-the-citation-it-carries
  (is (str/includes? (report/report->markdown (batch-plan 7 (qt/none-plan 1))) "Plans batch plan 7."))
  (is (str/includes? (report/report->markdown (recipe-plan 7 (qt/none-plan 1))) "Plans recipe version 7."))
  (is (str/includes? (report/report->markdown (qt/none-plan 4)) "Plans design 4.")))
