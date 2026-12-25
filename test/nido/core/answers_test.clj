(ns nido.core.answers-test
  "What the core answers of a workstream for its board row, over states built here as plain values."
  (:require
   [clojure.test :refer [deftest is]]
   [nido.core.answers :as answers]
   [nido.core.domain :as d]))

(defn- unit [id & [more]] (merge {:id id :status :open :session {:status :ready}} more))
(def ^:private failed {:session {:status :failed :detail "no pg"}})
(defn- with-units [& us] (assoc d/empty-state :units (into {} (map (juxt :id identity)) us)))

(deftest the-failed-start-is-the-first-open-one-nobody-holds
  (is (nil? (answers/failed-start (with-units (unit "a")))))
  (is (= "b" (:id (answers/failed-start (with-units (unit "c" failed) (unit "b" failed) (unit "a" (assoc failed :held? true)))))))
  (is (nil? (answers/failed-start (with-units (unit "a" (assoc failed :status :finished)))))))

(deftest a-stopped-conductor-is-said-before-a-failed-start
  (let [st (with-units (unit "a" failed))]
    (is (= :start-failed (answers/failure st)))
    (is (= :conductor-stopped (answers/failure (assoc st :conductor-stopped? true))))))

(deftest units-are-held-only-when-every-open-one-is
  (is (not (answers/held-units? d/empty-state)) "a workstream with no open unit is held by nobody")
  (is (answers/held-units? (with-units (unit "a" {:held? true}) (unit "b" {:status :finished}))))
  (is (not (answers/held-units? (with-units (unit "a" {:held? true}) (unit "b"))))))

(deftest a-settled-workstream-asks-nothing-and-keeps-a-persons-hold
  (let [st (assoc (with-units (unit "a" failed) (unit "b" {:held? true})) :conductor-stopped? true)
        {:keys [failure failed-start failures questions position state]} (answers/settled st)]
    (is (= [nil nil [] [] nil] [failure failed-start failures questions position]))
    (is (:closed? state))
    (is (get-in state [:units "b" :held?]))))

(deftest a-change-the-queue-moves-on-is-said-and-one-handed-back-is-not
  (let [queued #(:moves-on? (answers/of (assoc (with-units (unit "a")) :queued-landing {:unit "a" :place 1 :step % :interrupted 0})))]
    (is (true? (queued :landing)))
    (is (false? (queued :needs-work)))
    (is (false? (:moves-on? (answers/of (with-units (unit "a"))))) "nor where none is queued")))
