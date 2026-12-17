(ns nido.boot.scheduled-command-test
  "A :command trigger on the :schedule source: each instant it delivers starts one run, whose one
   Job runs the trigger's argv on the command executor in the project's directory under the
   trigger's budget, with no session — once, however often its envelope is dispatched."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.daemon.held-fires :as held]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.schedule :as schedule]
   [nido.core.client :as core-client]
   [nido.core.domain :as d]
   [nido.platform.core :as core]
   [nido.platform.jj :as jj]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]))

(def ^:private source {:type :schedule :at "00:00" :zone "UTC"})

(def ^:private nightly
  {:name :nightly :source source :command ["sh" "-c" "true"] :limits {:budget "3h"} :max-in-flight 1})

(defn- with-home [dir f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {"nido" {:directory dir}})
                    project/get-project (fn [_] {:directory dir})]
        (cstate/ensure-dirs!)
        (schedule/register!)
        (fake-core/with-fake-core f))
      (finally (fs/delete-tree tmp)))))

(defn- deliver! [instant]
  (sources/emit-broadcast! {:type :schedule :source-config (assoc source :project :nido) :event-id instant
                            :payload {:kind "scheduled" :id instant :project "nido" :instant instant}}))

(defn- runs [c]
  (into {} (filter (fn [[k _]] (.startsWith ^String k (core-client/unit-of-work-key :nido "")))) @(:states c)))

(deftest an-instant-starts-one-command-run
  (with-home "/c/nido"
    (fn [c]
      (let [tbp {:nido [nightly]}]
        (is (= :delivered (deliver! "2026-12-17T00:00:00Z")))
        (intake/dispatch-claims! tbp)
        (let [[[_ st] :as rs] (seq (runs c))
              u (:unit-of-work st)
              unit (get-in st [:units (:id u)])]
          (is (= 1 (count rs)) "one run")
          (is (= "nightly" (:trigger u)))
          (is (= {:executor :command :argv ["sh" "-c" "true"] :cwd "/c/nido" :deadline-ms (* 3 3600000)}
                 (get-in unit [:first-job :spec])))
          (is (= (* 3 3600000) (get-in unit [:limits :budget-ms])) "the trigger's budget bounds its Job")
          (is (nil? (d/session-want st unit)) "it owes no session")
          (is (seq (d/first-jobs-owed st)) "its first Job is owed at once"))
        (testing "the same instant dispatched again starts no second run"
          (queue/admit! "again" {:id "2026-12-17T00:00:00Z"
                                 :broadcast {:type :schedule :source-config (assoc source :project :nido)
                                             :payload {:kind "scheduled" :id "2026-12-17T00:00:00Z"
                                                       :project "nido" :instant "2026-12-17T00:00:00Z"}}})
          (intake/dispatch-claims! tbp)
          (is (= 1 (count (runs c)))))
        (testing "the next instant starts the next"
          (deliver! "2026-12-18T00:00:00Z")
          (intake/dispatch-claims! tbp)
          (is (= 2 (count (runs c)))))
        (testing "a disabled trigger fires nothing; a dry run says so and starts nothing"
          (deliver! "2026-12-19T00:00:00Z")
          (intake/dispatch-claims! {:nido [(assoc nightly :enabled? false)]})
          (deliver! "2026-12-20T00:00:00Z")
          (is (re-find #"dry run" (with-out-str (intake/dispatch-claims! {:nido [(assoc nightly :dry-run? true)]}))))
          (is (= 2 (count (runs c))))))
        (testing "a dry run's fire an earlier breaker held still says it would fire, and starts nothing"
          (held/hold! {:project :nido :trigger :nightly :identity "2026-12-21T00:00:00Z"
                       :payload {:kind "scheduled" :id "2026-12-21T00:00:00Z"}})
          (deliver! "2026-12-21T00:00:00Z")
          (is (re-find #"would fire" (with-out-str (intake/dispatch-claims! {:nido [(assoc nightly :dry-run? true)]}))))
          (is (= 2 (count (runs c))))))))

(deftest a-run-of-a-trigger-declaring-its-subject-starts-with-it-or-not-at-all
  (with-home "/c/nido"
    (fn [c]
      (let [tbp {:nido [(assoc nightly :subject :main)]}
            tip (apply str (repeat 40 "a"))]
        (deliver! "2026-12-17T00:00:00Z")
        (testing "main@origin unreadable: nothing starts, and the envelope waits"
          (with-redefs [jj/jj! (fn [& _] {:exit 1 :out "" :err "no such revision"})]
            (intake/dispatch-claims! tbp))
          (is (empty? (runs c))))
        (testing "read on the next pass: the run carries it before its command printed anything"
          (with-redefs [jj/jj! (fn [dir & args]
                                 (is (= "/c/nido" dir))
                                 (is (some #{"main@origin"} args))
                                 {:exit 0 :out tip :err ""})]
            (intake/dispatch-claims! tbp))
          (is (= [tip] (map #(get-in % [:unit-of-work :payload :subject]) (vals (runs c))))))))))
