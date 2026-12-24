(ns nido.coordinator.view.queues-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.record.accounting :as accounting]
   [nido.coordinator.record.queues :as record]
   [nido.coordinator.view.queues :as view]
   [nido.core.buffer :as b]
   [nido.core.domain :as d]
   [nido.core.local :as local]
   [nido.ui.views :as views]))

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(defn- fire
  "A UnitOfWork `id` of trigger t, opened at `now` under a capacity of one, its first Job started
   at `now`, so it opens Pending."
  [id now]
  (let [s (reduce step! d/empty-state
                  [{:command :start-unit-of-work :now now
                    :unit-of-work {:id id :project "p" :goal "g" :trigger "t"
                                   :limits {:resource "trigger:p/t" :capacity 1}}
                    :spec {:executor :fake :instructions "i"}}
                   {:command :record-provision-outcome :unit id :attempt (str "a-" id) :want :up :outcome :done :cwd "/w"}])]
    (step! s (merge {:command :start-job :now now} (first (d/first-jobs-owed s))))))

(defn- admitted
  "`states` with what the dispatcher issues at `now` committed."
  [states now]
  (reduce (fn [st {:keys [ws command]}] (update-in st [ws :state] step! (assoc command :now now)))
          states (remove nil? (#'b/dispatch states now (constantly true)))))

(deftest the-core-s-catalogue-is-read-through-the-client-as-the-dispatcher-counts-it
  (let [states (admitted {"work:p/a" {:state (fire "a" 100)}
                          "work:p/b" {:state (fire "b" 200)}}
                         300)]
    (doseq [[k {:keys [state]}] states] (local/put! k (constantly state)))
    (let [{:keys [queues unreadable gate]} (record/now)
          cap (some #(when (= "trigger:p/t" (:resource %)) %) queues)]
      (is (nil? unreadable))
      (is (map? gate) "the machine's gate is read beside it")
      (is (= ["work:p/a"] (mapv :ws (:holders cap))))
      (is (= [["work:p/b" 1]] (mapv (juxt :ws :position) (:waiting cap))) "first in line: positions count only the Jobs still waiting"))))

(deftest a-full-resource-s-waiters-are-aged-and-come-first
  (let [qs [{:resource "a-free" :capacity 2 :held 1 :holders [{:ws "x" :by :job :since 0}] :waiting []}
            {:resource "z-full" :capacity 1 :held 1
             :holders [{:ws "y" :by :job :since 1000}]
             :waiting [{:ws "w" :position 1 :state :starved :since 4000}]}]
        rs (view/resources qs 10000)]
    (is (= ["z-full" "a-free"] (mapv :resource rs)) "a resource Jobs wait on is read first")
    (is (= [true false] (mapv :full? rs)))
    (is (= 6000 (:for-ms (first (:waiting (first rs))))) "a waiter's wait, from when it opened")
    (is (= 9000 (:for-ms (first (:holders (first rs))))) "a holder's hold, from its admission")))

(deftest queue-time-is-read-per-job-type-from-the-rows-of-jobs-alone
  (let [row (fn [type ms] {:ws "p/w" :ended-at 1 :row {:job (str (gensym)) :type type :queue-ms ms}})
        ts  (view/queue-times (concat (map #(row :agent %) [10 20 30 40])
                                      [(row :landing 5)
                                       {:ws "session:p/s" :ended-at 1 :row {:session "s" :type :session}}]))]
    (is (= [{:type :agent :jobs 4 :p50-ms 20 :p95-ms 40 :max-ms 40}
            {:type :landing :jobs 1 :p50-ms 5 :p95-ms 5 :max-ms 5}]
           ts)
        "a Session's row has no queue time, and is not counted")))

(deftest the-page-lays-out-each-resource-s-holders-and-waiters-in-order
  (with-redefs [record/now      (constantly {:queues [{:resource "trigger:p/t" :capacity 1 :held 1
                                                       :holders [{:ws "work:p/a" :job "a-1" :type :agent :by :job :since 0}]
                                                       :waiting [{:ws "work:p/b" :job "b-1" :type :agent :position 1
                                                                  :state :starved :since 0}]}]
                                             :gate {:measured? true :available-bytes 0 :pressure 0.0
                                                    :leases [] :waiters []}})
                accounting/rows (constantly {:rows []})]
    (let [html (views/queues-fragment (view/read-at 60000))]
      (is (str/includes? html "1 / 1 held · full"))
      (is (< (str/index-of html "a-1") (str/index-of html "#1") (str/index-of html "b-1"))
          "the holder, then the first waiter")
      (is (str/includes? html "No Job ended in the window.")))))

(deftest the-page-shows-the-cpu-each-job-asks-and-the-gate-s-cpu
  (with-redefs [record/now      (constantly {:queues [{:resource "cpu" :machine-scope? true
                                                       :holders [{:ws "p/w" :job "f-1" :type :fukan-check :by :job
                                                                  :since 0 :amount 300}]
                                                       :waiting [{:ws "p/w" :job "t-1" :type :test-suite :position 1
                                                                  :state :starved :since 0 :amount 1300}]}]
                                             :gate {:measured? true :available-bytes 0 :pressure 0.0
                                                    :cpu {:capacity 1300 :load 5660 :reserved 300}
                                                    :leases [{:id "L1" :kind :agent-run
                                                              :cost-bytes 1 :holder 7 :nested-in nil
                                                              :cpu 300}]
                                                    :waiters []}})
                accounting/rows (constantly {:rows []})]
    (let [html (views/queues-fragment (view/read-at 60000))]
      (is (str/includes? html "machine-scope · the machine"))
      (is (str/includes? html "running · 3.0 cores"))
      (is (str/includes? html "starved · 13.0 cores"))
      (is (str/includes? html "CPU · capacity 13.0 cores · load 56.6 cores · reserved 3.0 cores")))))

(deftest the-page-says-how-many-rows-its-queue-times-leave-out
  (with-redefs [record/now      (constantly {:queues [] :gate {:measured? true :leases [] :waiters []}})
                accounting/rows (constantly {:rows [] :malformed [{:source "accounting row j" :why "its usage does not read"}]})]
    (is (str/includes? (views/queues-fragment (view/read-at 60000)) "1 row could not be read and is not counted here")))
  (with-redefs [record/now      (constantly {:queues [] :gate {:measured? true :leases [] :waiters []}})
                accounting/rows (constantly {:rows []})]
    (is (not (str/includes? (views/queues-fragment (view/read-at 60000)) "not counted here")))))

(deftest the-page-says-when-the-gate-s-cpu-was-read
  (let [model {:resources [] :queue-times []
               :gate {:measured? true :cpu {:capacity 1300 :load 350 :load-at 1 :reserved 0} :leases [] :waiters []}}
        html  #(views/queues-fragment %1 {:queues {:at 1 :old? false} :cpu %2})]
    (is (str/includes? (html model {:at 1 :old? false}) "load 3.5 cores · reserved"))
    (is (re-find #"load 3\.5 cores <span class=\"as-of\">as of [^<]+</span> · reserved" (html model {:at 1 :old? true})))
    (is (str/includes? (html (update-in model [:gate :cpu] assoc :load nil) nil) "load could not be read")))
  (is (str/includes? (views/queues-fragment nil {:queues {:at nil}}) "Reading the queues")))
