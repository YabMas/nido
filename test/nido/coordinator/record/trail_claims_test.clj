(ns nido.coordinator.record.trail-claims-test
  "A trail record names the claims of the design it cites it bears on: what the schema takes, what
   the append refuses, and the :claims an :implementation-completed is stamped with from its
   layers."
  (:require
   [nido.test.old-records :as old-records]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [malli.core :as m]
   [nido.coordinator.record.qa-test :as qa]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]))

(use-fixtures :each old-records/writes-old-records)

(defn- layer [d n of & [claims]]
  (cond-> {:format :layer-completed :design {:seq d} :layer n :of of}
    claims (assoc :claims claims)))

(defn- impl [d & [extra]]
  (merge {:format :implementation-completed :summary "built" :artifacts [] :design {:seq d}} extra))

(defn- review [d rows]
  {:format :review-report :status :unresolved :base "main" :base-rev nil :rounds 1
   :fix-attempts 0 :defects-settled 0 :findings-remaining (count rows)
   :design {:seq d} :open rows})

(defn- newest [id kind] (last (ws/entries-of :brian id kind)))

(deftest claims-are-optional-and-never-empty
  (testing "every record written before the field still validates, and one carrying ids does"
    (is (m/validate report/LayerCompleted (layer 3 1 1)))
    (is (m/validate report/LayerCompleted (layer 3 1 1 ["a"])))
    (is (m/validate report/QaStep {:id "s" :action "a" :expected "e" :claims ["a"]})))
  (testing "an empty :claims says nothing and is refused"
    (is (not (m/validate report/LayerCompleted (layer 3 1 1 []))))
    (is (not (m/validate report/QaStep {:id "s" :action "a" :expected "e" :claims []})))))

(deftest the-append-holds-claims-to-the-cited-design
  (qa/with-tmp
    (fn [_]
      (let [[id add!] (qa/ledger)
            d (qa/designed! add!)]
        (testing "a layer naming its design's own claim, or one its baseline carries, is taken"
          (is (pos? (add! :layer-completed (layer d 1 2 ["one-summing-path"]))))
          (is (pos? (add! :layer-completed (layer d 2 2 ["c1"])))))
        (testing "a layer naming an id its design does not hold is refused, naming it"
          (is (thrown-with-msg? Exception #"names claims nope, which are not claims of the design"
                                (add! :layer-completed (layer d 1 2 ["nope"])))))
        (testing "a QA plan step is held the same way"
          (is (thrown-with-msg? Exception #"qa-plan names claims nope"
                                (add! :qa-plan (update (qa/product-plan d) :steps
                                                       #(assoc-in % [0 :claims] ["nope"])))))
          (is (pos? (add! :qa-plan (update (qa/product-plan d) :steps
                                           #(assoc-in % [0 :claims] ["one-summing-path"]))))))
        (testing "a review row is held the same way"
          (is (thrown-with-msg? Exception #"review names claims nope"
                                (add! :review (review d [{:title "t" :claims ["nope"]}]))))
          (is (pos? (add! :review (review d [{:title "t" :claims ["c1"]}])))))
        (testing "the conditional append holds it too"
          (is (thrown-with-msg? Exception #"names claims nope"
                                (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id)))
                                                     {:kind :layer-completed}
                                                     (pr-str (layer d 1 2 ["nope"]))))))))))

(deftest a-record-citing-no-design-names-no-claims
  (qa/with-tmp
    (fn [_]
      (let [[_ add!] (qa/ledger)]
        (add! :intent {:format :intent :goal "g" :done-when ["d"]})
        (is (thrown-with-msg? Exception #"it cites no design, so it may name none"
                              (add! :review (dissoc (review 1 [{:title "t" :claims ["c1"]}]) :design))))))))

(deftest an-implementation-carries-the-claims-its-layers-name
  (qa/with-tmp
    (fn [_]
      (testing "one supplied is refused"
        (let [[_ add!] (qa/ledger)
              d (qa/designed! add!)]
          (is (thrown-with-msg? Exception #"derived from the :claims of its design's layers"
                                (add! :implementation-completed (impl d {:claims ["c1"]}))))))
      (testing "every layer naming some: their union is stamped"
        (let [[id add!] (qa/ledger)
              d (qa/designed! add!)]
          (add! :layer-completed (layer d 1 2 ["one-summing-path"]))
          (add! :layer-completed (layer d 2 2 ["c1" "one-summing-path"]))
          (add! :implementation-completed (impl d))
          (is (= ["one-summing-path" "c1"] (:claims (newest id :implementation-completed))))))
      (testing "a layer naming none: the implementation carries none"
        (let [[id add!] (qa/ledger)
              d (qa/designed! add!)]
          (add! :layer-completed (layer d 1 2 ["c1"]))
          (add! :layer-completed (layer d 2 2))
          (add! :implementation-completed (impl d))
          (is (not (contains? (newest id :implementation-completed) :claims)))))
      (testing "no layer: none"
        (let [[id add!] (qa/ledger)
              d (qa/designed! add!)]
          (add! :implementation-completed (impl d))
          (is (not (contains? (newest id :implementation-completed) :claims))))))))
