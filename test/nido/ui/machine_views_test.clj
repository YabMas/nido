(ns nido.ui.machine-views-test
  "The Machine page renders the machine model it is handed — every section, every figure as the
   model gives it — and computes none of its own."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.view.machine :as machine]
   [nido.coordinator.view.machine-test :as fixture]
   [nido.ui.views :as views]))

(def ^:private gate
  {:measured? false :unmeasured #{:pressure} :pressure nil :available-bytes 1
   :leases  [{:id "1-1-1" :kind :session-start :cost-bytes 2400000000 :holder 70 :covers #{} :nested-in nil}]
   :waiters [{:kind :fukan :priority 0 :arrival 5 :holder 80 :nested-in "1-1-1"}]})

(defn- model [& [f]] (machine/model ((or f identity) (assoc fixture/input :gate gate))))

(deftest every-section-of-the-model-is-on-the-page
  (let [page (views/machine-fragment (model))]
    (doseq [h ["The host now" "Over the window" "Top consumers by owner" "By workstream" "By lane"
               "By stage" "JVMs" "Databases" "The cost of each landed change" "Idle and resident"
               "Memory admission" "Spent on failed or redone work" "Saturation"
               "Waits per trigger" "Unattributed"]]
      (is (str/includes? page h) h))
    (testing "figures as the model gives them"
      (is (str/includes? page "37.5%") "CPU busy now")
      (is (str/includes? page "2.8 GB") "the JVM Job's Enclosure's 3e9 bytes now")
      (is (str/includes? page "owner/repo#5") "a landed change, named by its pull request")
      (is (str/includes? page "nido/feat") "the idle-resident session")
      (is (str/includes? page "spike ") "a spike, with the events beside it")
      (is (str/includes? page "appeared review job j-loop · workstream nido/ws-1"))
      (is (str/includes? page "agent job j-bad · unit-of-work u-feat") "a failed Job, by its JobType and nearest owner"))
    (testing "a partial figure is marked with why; an unavailable one is a dash with why"
      (is (str/includes? page "figure-partial"))
      (is (str/includes? page "partial: read from its live members"))
      (is (str/includes? page "figure-unavailable"))
      (is (str/includes? page "unavailable: nido declares no host-wide cap")))
    (testing "the gate's status, naming the reading it could not take"
      (is (str/includes? page "unmeasured — cannot read pressure")))
    (testing "a database cluster's connections, once, on its unit's row"
      (is (str/includes? page "12</span> of ")))
    (testing "the gate's leases and waiters"
      (is (str/includes? page "session-start"))
      (is (str/includes? page "Waiting, in the order they will start")))
    (is (not (str/includes? page "<button")) "an idle session is offered, never stopped from here")))

(deftest a-section-whose-records-could-not-be-read-says-so
  (let [page (views/machine-fragment (model #(assoc % :records {:unreadable "nido's records could not be read: down"})))]
    (is (str/includes? page "Could not be read: nido&apos;s records could not be read: down"))
    (is (str/includes? page "The host now"))))

(deftest before-its-first-model-and-when-unreadable
  (is (str/includes? (views/machine-fragment nil) "being computed"))
  (is (str/includes? (views/machine-fragment {:unreadable "no store"}) "could not be read: no store")))

(deftest the-window-is-chosen-by-tabs-kept-in-the-url
  (let [page (str (views/machine-page {:window :24h} (model)))]
    (is (str/includes? page "href=\"/operations/machine?window=7d\""))
    (is (re-find #"aria-current=\"page\"[^>]*>24h|tab-current[^>]*href=\"/operations/machine\?window=24h\"" page))
    (is (str/includes? page "/_fragment/operations/machine?window=24h") "its poll asks for the same window")))

(deftest every-trend-s-spikes-are-listed-charted-or-not
  (let [s (into {} [[["host" :host/load5 nil]
                     (mapv (fn [i] {:t (- (:now fixture/input) (* (- 25 i) 15000)) :v (if (= i 25) 9.0 2.0)}) (range 1 26))]])
        page (views/machine-fragment (model #(-> % (update :series merge s) (update :history merge s))))]
    (is (str/includes? page "spike load5-per-core") "load 5 is not charted, and its spike is still listed with its events")))
