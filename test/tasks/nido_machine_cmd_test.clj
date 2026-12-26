(ns tasks.nido-machine-cmd-test
  "`bb nido:machine:show` prints the machine model it is handed: every section the Machine page
   shows, each partial or unavailable figure with why, and every live session's Enclosures by unit
   name beside their memory now."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.view.machine :as machine]
   [nido.coordinator.view.machine-test :as fixture]
   [tasks.nido-machine-cmd :as cmd]))

(def ^:private gate
  {:measured? false :unmeasured #{:pressure} :pressure nil :available-bytes 1
   :leases  [{:id "1-1-1" :kind :session-start :cost-bytes 2400000000 :holder 70 :nested-in nil}]
   :waiters [{:kind :fukan :class :unit :arrival 5 :holder 80 :nested-in "1-1-1"}]})

(defn- printed [m] (with-out-str (cmd/print-model m)))

(defn- model [& [f]] (machine/model ((or f identity) (assoc fixture/input :gate gate))))

(deftest every-section-of-the-model-is-printed
  (let [out (printed (model))]
    (doseq [h ["The host now" "Over the window" "Top consumers by owner" "Live sessions and their Enclosures"
               "By workstream" "By lane" "By stage" "JVMs" "The cost of each landed change"
               "Idle and resident" "Memory admission" "Spent on failed or redone work" "Saturation"
               "waits per trigger" "Unattributed"]]
      (is (str/includes? out h) h))
    (testing "figures as the model gives them"
      (is (str/includes? out "37.5%") "CPU busy now")
      (is (str/includes? out "owner/repo#5") "a landed change, named by its pull request")
      (is (str/includes? out "nido/feat") "the idle-resident session")
      (is (str/includes? out "appeared review job j-loop · workstream nido/ws-1") "a spike, with the events beside it")
      (is (str/includes? out "it ended failed"))
      (is (str/includes? out "unmeasured — cannot read pressure") "the gate's status"))
    (testing "a partial figure is marked and its note says why; an unavailable one is a dash with why"
      (is (re-find #"≈\d" out))
      (is (str/includes? out "read from its live members' /proc/<pid>/io"))
      (is (re-find #"—\d" out))
      (is (str/includes? out "nido declares no host-wide cap")))))

(deftest every-live-sessions-enclosure-is-named-by-its-unit
  (let [m   (model)
        out (printed m)
        units (for [{:keys [scopes]} (get-in m [:live-sessions :rows]) {:keys [unit]} scopes] unit)]
    (is (= [fixture/pg-scope] units))
    (is (str/includes? out (str "    " fixture/pg-scope "  238.4 MB")))))

(deftest a-section-whose-records-could-not-be-read-says-so
  (let [out (printed (model #(assoc % :records {:unreadable "nido's records could not be read: down"})))]
    (is (str/includes? out "could not be read: nido's records could not be read: down"))
    (is (str/includes? out "The host now"))))

(deftest an-unreadable-machine-says-so
  (is (= "The machine could not be read: no store\n" (printed {:unreadable "no store"}))))

(deftest a-column-with-nothing-in-it-prints
  (is (= "  a\n  b\n" (with-out-str (#'cmd/table ["a" ""] [["b" nil]])))))
