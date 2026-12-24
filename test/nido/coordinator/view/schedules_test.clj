(ns nido.coordinator.view.schedules-test
  "What each scheduled trigger is about to do and last did, and when one is red: its newest finished
   run failed, named by the subject its run reported and its last green run's."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.boot.intake :as intake]
            [nido.coordinator.daemon.breakers :as breakers]
            [nido.coordinator.daemon.halt :as halt]
            [nido.coordinator.record.clock :as clock]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.record.triggers :as triggers]
            [nido.coordinator.source.registry :as sources]
            [nido.coordinator.source.state :as sst]
            [nido.coordinator.view.schedules :as schedules]
            [nido.coordinator.work :as work]
            [nido.platform.project :as project]))

(def nightly {:name :nightly :source {:type :schedule :at "00:00" :zone "UTC"} :command ["true"]
              :limits {:budget "3h"}})

(defn- run [id status fired subject]
  {:id id :status status :run {:trigger "nightly" :fired-at fired :payload {:instant fired}}
   :output (when subject {:subject subject :summary (str "s-" subject)})})

(defn- recorded
  "`triggers` as the intake host records them in the core."
  [triggers]
  (mapv @#'intake/recorded-trigger triggers))

(defmacro with-world [{:keys [runs state triggers]} & body]
  `(with-redefs [project/list-projects (fn [] {"nido" {:directory "/c"} "brian" {:directory "/b"}})
                 triggers/effective    (fn [p#] (if (= :nido p#) (or ~triggers [nightly (assoc nightly :name :other :command nil :skill :x)]) []))
                 records/project-triggers (fn [p#] (recorded (triggers/effective p#)))
                 records/runs          (fn [p#] (if (= :nido p#) ~runs (throw (ex-info "core down" {}))))
                 sst/read-state        (fn [k#] (when (= k# (sources/state-key (assoc (:source nightly) :project :nido))) ~state))
                 clock/now-iso         (constantly "2026-12-16T13:00:00Z")
                 breakers/tripped?     (constantly false)
                 halt/read-halt-info   (constantly nil)]
     ~@body))

(deftest a-row-per-scheduled-trigger-with-its-next-fire-and-last-run
  (with-world {:runs [(run "r1" :done "2026-12-15T00:00:01Z" "aaa") (run "r2" :failed "2026-12-16T00:00:01Z" "bbb")]
               :state {:cursor "2026-12-16T00:00:00Z" :missed []}
               :triggers [nightly {:name :manual :source {:type :manual} :skill :x :payload "p" :limits {:budget "1h"}}]}
    (let [{:keys [schedules unavailable]} (schedules/schedules)
          [r] schedules]
      (is (= 1 (count schedules)) "only the scheduled trigger")
      (is (empty? unavailable) "brian declares no schedule, so its runs are never read")
      (is (= "2026-12-17T00:00:00Z" (:next r)) "the instant after its cursor")
      (is (= {:run-id "r2" :status :failed :subject "bbb"} (select-keys (:last r) [:run-id :status :subject])))
      (is (:red? r))
      (is (= "aaa" (get-in r [:red :last-green :subject]))))))

(deftest before-its-first-poll-the-next-fire-follows-now
  (with-world {:runs [] :state nil :triggers [nightly]}
    (is (= "2026-12-17T00:00:00Z" (:next (first (:schedules (schedules/schedules))))))))

(deftest unreadable-runs-name-the-project
  (with-redefs [project/list-projects (fn [] {"nido" {}})
                triggers/effective (constantly [nightly])
                records/runs (fn [_] (throw (ex-info "core down" {})))]
    (is (= {:schedules [] :unavailable {"nido" "core down"}} (schedules/schedules)))))

(deftest red-is-the-newest-finished-run-failing
  (testing "named by the failed run's subject and the newest green before it"
    (with-world {:runs [(run "r1" :done "2026-12-14T00:00:01Z" "a1")
                        (run "r2" :failed "2026-12-15T00:00:01Z" "a2")
                        (run "r3" :failed "2026-12-16T00:00:01Z" "a3")
                        (run "r4" :running "2026-12-16T12:00:01Z" nil)]
                 :triggers [nightly]}
      (is (= [{:project "nido" :trigger "nightly" :run-id "r3" :subject "a3" :summary "s-a3" :green-subject "a1"}]
             (:red (schedules/red :nido)))
          "a run still going does not hide the failure before it")))
  (testing "gone once a later run completes"
    (with-world {:runs [(run "r2" :failed "2026-12-15T00:00:01Z" "a2") (run "r3" :done "2026-12-16T00:00:01Z" "a3")]
                 :triggers [nightly]}
      (is (= {:red []} (schedules/red :nido)))))
  (testing "a run that reported no subject is about the one it was started with"
    (with-world {:runs [(run "r1" :done "2026-12-14T00:00:01Z" "a1")
                        (assoc-in (run "r2" :failed "2026-12-15T00:00:01Z" nil) [:run :payload :subject] "m2")]
                 :triggers [nightly]}
      (is (= ["m2" "a1"] ((juxt :subject :green-subject) (first (:red (schedules/red :nido)))))))
    (with-world {:runs [(-> (run "r2" :failed "2026-12-15T00:00:01Z" "a2") (assoc-in [:run :payload :subject] "m2"))]
                 :triggers [nightly]}
      (is (= "a2" (:subject (first (:red (schedules/red :nido))))) "what it reported wins")))
  (testing "never green before: no green subject"
    (with-world {:runs [(run "r2" :failed "2026-12-15T00:00:01Z" "a2")] :triggers [nightly]}
      (is (nil? (:green-subject (first (:red (schedules/red :nido)))))))))

(deftest red-is-not-known-until-the-triggers-are-recorded
  (let [runs-read (atom 0)
        sets      (atom {})]
    (with-redefs [triggers/effective       (fn [_] (throw (ex-info "the triggers file was read" {})))
                  records/project-triggers (fn [p] (get @sets p))
                  records/runs             (fn [_] (swap! runs-read inc)
                                             [(run "r1" :failed "2026-12-15T00:00:01Z" "a1")])]
      (is (= [:unknown] (keys (schedules/red :nido))) "never that nothing is red")
      (is (string? (:unknown (schedules/red :nido))))
      (reset! sets {:nido (recorded [{:name :manual :source {:type :manual}}])})
      (is (= {:red []} (schedules/red :nido)) "recorded with nothing scheduled, none is red")
      (is (zero? @runs-read) "and its runs are not read")
      (reset! sets {:nido (recorded [nightly])})
      (is (= ["nightly"] (map :trigger (:red (schedules/red :nido))))))))

(deftest a-red-trigger-is-a-system-error-card-derived-on-every-read
  (let [red (atom [{:project "nido" :trigger "nightly" :run-id "r3" :subject "a3" :summary nil :green-subject "a1"}])]
    (with-redefs [project/list-projects (fn [] {"nido" {}})
                  nido.coordinator.work/project-gates (constantly [])
                  schedules/red (fn [_] {:red @red})]
      (let [[g & more] (:gates (work/read-gates))]
        (is (nil? more))
        (is (= :system-error (:needs g)))
        (is (= "/operations/schedules" (:href g)))
        (is (re-find #"a1\.\.a3" (:note g)) "names the range from the last green to the failure"))
      (doseq [none [nil ""]]
        (reset! red [{:project "nido" :trigger "nightly" :run-id "r4" :subject none :summary nil :green-subject "a1"}])
        (let [note (:note (first (:gates (work/read-gates))))]
          (is (re-find #"failed before it reported a subject; it last passed at a1\." note))
          (is (not (re-find #"a1\.\." note)) "no commit was reached, so no range is claimed")))
      (reset! red [])
      (is (empty? (:gates (work/read-gates))) "once it is not red, the card is gone"))))
