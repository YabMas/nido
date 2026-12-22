(ns nido.coordinator.source.emit-test
  "deliver! — `registry/emit-broadcast!` — is where an adapter's event becomes trusted: it answers
   :delivered, :duplicate, :rejected or :failed, never throws, and admits each (source-config,
   event id) once however long apart two deliveries are."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.coordinator.source.github :as github]
   [nido.coordinator.source.notion :as notion]
   [nido.coordinator.source.notion-pages :as notion-pages]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.record.state :as cstate]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (sources/register-source! {:type :test-src :schema [:map]
                                   :events [:map [:kind [:= "seen"]] [:page-id :string]]
                                   :start! (fn [_ _] {:stop! (fn [])})})
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- event [id & [sc]]
  {:type :test-src :source-config (merge {:type :test-src :project :p} (or sc {:database "x"}))
   :event-id id :payload {:kind "seen" :page-id id}})

(deftest a-delivered-event-is-queued-under-its-identity
  (with-tmp
    (fn []
      (is (= :delivered (sources/emit-broadcast! (event "p1"))))
      (let [[env & more] (queue/drain!)]
        (is (nil? more))
        (is (= "p1" (:id env)) "a broadcast's identity is its event id")
        (is (= :test-src (-> env :broadcast :type)))
        (is (= {:kind "seen" :page-id "p1"} (-> env :broadcast :payload)))))))

(deftest an-identity-is-taken-once-waiting-claimed-or-retired
  (with-tmp
    (fn []
      (is (= :delivered (sources/emit-broadcast! (event "p1"))))
      (is (= :duplicate (sources/emit-broadcast! (event "p1"))) "while it waits")
      (let [[env] (queue/drain!)]
        (is (= :duplicate (sources/emit-broadcast! (event "p1"))) "while it is claimed")
        (queue/retire! env))
      (is (= :duplicate (sources/emit-broadcast! (event "p1"))) "and once it is retired")
      (is (empty? (queue/drain!)))
      (testing "another id, or the same id under another source-config, is its own"
        (is (= :delivered (sources/emit-broadcast! (event "p2"))))
        (is (= :delivered (sources/emit-broadcast! (event "p1" {:database "y"}))))
        (is (= 2 (count (queue/drain!))))))))

(deftest a-malformed-event-is-rejected-into-the-quarantine
  (with-tmp
    (fn []
      (doseq [bad [(dissoc (event "p1") :event-id)
                   (assoc (event "p1") :event-id "  ")
                   (assoc (event "p1") :type :nobody-registered-this)
                   (assoc (event "p1") :payload "not a map")
                   (dissoc (event "p1") :source-config)
                   (update (event "p1") :source-config dissoc :project)
                   (assoc-in (event "p1") [:payload :kind] "never-registered")
                   (update (event "p1") :payload dissoc :page-id)
                   "not even a map"]]
        (is (= :rejected (sources/emit-broadcast! bad)) (pr-str bad)))
      (is (empty? (queue/drain!)) "nothing rejected is queued")
      (is (= 9 (count (fs/list-dir (queue/quarantine-dir)))) "each is kept for a person to read")
      (let [whys (map #(:why (io/read-edn (str %))) (fs/list-dir (queue/quarantine-dir)))]
        (is (= #{:no-event-id :unregistered-type :no-payload :no-source-config :not-a-map}
               (set (filter keyword? whys)))
            "the quarantine says why")
        (is (= 2 (count (filter :payload whys)))
            "a payload its plugin's :events union refuses is rejected, with malli's explanation")))))

(deftest an-event-whose-time-does-not-read-is-quarantined
  ;; What consumers order or settle by is parsed here, so none of them meets a time it cannot read.
  (with-tmp
    (fn []
      (doseq [register! [github/register! notion/register! notion-pages/register!]] (register!))
      (doseq [[type field payload]
              [[:github :merged-at {:kind "pr-merged" :project "p" :repo "o/r" :pr "o/r#1" :number 1
                                    :url "u" :title "t"}]
               [:github :updated-at {:kind "issue-assigned" :project "p" :repo "o/r" :issue "o/r#1"
                                     :number 1 :url "u" :title "t"}]
               [:github :at {:kind "merge-queue-step" :project "p" :repo "o/r" :pr "o/r#1" :number 1
                             :step "added" :queue-event "A1"}]
               [:notion-view :edited-time {:kind "page-status" :lane-only? true :page-id "pg" :br "BR-1"
                                           :status "Done" :ballholders []}]
               [:notion-pages :edited-time {:kind "page-changed" :project "p" :page-id "pg"
                                            :status "Done" :ballholders []}]]
              :let [send! (fn [id t] (sources/emit-broadcast!
                                      {:type type :source-config {:type type :project :p} :event-id id
                                       :payload (assoc payload field t)}))]]
        (is (= :delivered (send! (str (:kind payload) "-good") "2026-11-27T10:00:00.000Z")) (:kind payload))
        (doseq [bad ["" "yesterday" "2026-11-27"]]
          (is (= :rejected (send! (str (:kind payload) "-" bad) bad)) (str (:kind payload) " " (pr-str bad)))))
      (is (= 5 (count (queue/drain!))) "only the readable ones are queued")
      (is (= 15 (count (fs/list-dir (queue/quarantine-dir))))))))

(deftest a-clutch-wide-sources-event-names-no-project
  (with-tmp
    (fn []
      (sources/register-source! {:clutch-wide? true :type :clutch-src :schema [:map]
                                 :events [:map [:kind [:= "seen"]]]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (is (= :delivered (sources/emit-broadcast! {:type :clutch-src :source-config {:type :clutch-src :poll "1m"}
                                                  :event-id "c1" :payload {:kind "seen"}}))
          "one source for the whole clutch carries no project, and its events are admitted")
      (is (= :rejected (sources/emit-broadcast! (update (event "p1") :source-config dissoc :project)))
          "a per-project source's event without its project is still refused"))))

(deftest a-delivery-that-writes-nothing-answers-failed-and-does-not-throw
  (with-tmp
    (fn []
      (with-redefs [io/with-file-lock (fn [& _] (throw (ex-info "disk full" {})))]
        (is (= :failed (sources/emit-broadcast! (event "p1")))))
      (is (empty? (queue/drain!)) "nothing durable was written")
      (is (= :delivered (sources/emit-broadcast! (event "p1"))) "so its identity is still free"))))

(deftest two-ball-holder-changes-stamped-alike-are-two-events
  ;; Notion stamps edits to the minute: a second change in one minute is still its own change.
  (let [page  (fn [holder] {"p1" {:status "Review" :br "BR-1" :linked? true
                                  :edited-time "2026-11-26T12:00:00.000Z"
                                  :ball-ids #{holder} :ballholders [{:id holder}]}})
        id    (fn [now seen] (:event-id (first (notion/status-events :brian (page now) (page seen)))))]
    (is (not= (id "b" "a") (id "c" "b")) "each change has an identity of its own")
    (is (= (id "b" "a") (id "b" "c")) "one page state at one edit is one identity, whatever was seen before")))
