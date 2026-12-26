(ns nido.ui.components.row-test
  "rows-say-states-through-marks: a row says a workstream's state, the needs-you mark included,
   only by calling nido.ui.components.state."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup2.core :as h]
            [nido.libraries.ui.block :as block]
            [nido.ui.components.row :as row]
            [nido.ui.components.state :as state]))

(def ^:private mark-classes
  "The classes the state module's marks are drawn with. A row naming one is writing a mark."
  ["needs" "st-mark" "arc-live" "doing-badge" "pos" "chip"])

(deftest no-row-writes-a-mark-of-its-own
  (let [src (slurp "src/nido/ui/components/row.clj")]
    (doseq [c mark-classes]
      (testing c
        (is (not (re-find (re-pattern (str ":span\\." c "\\b|\"" c "\"")) src))
            (str "a row writes the ." c " mark itself rather than asking nido.ui.components.state"))))
    (is (not (str/includes? src "\"needs you\""))
        "the needs-you mark's words are the state module's")))

(deftest a-mark-saying-one-kind-is-that-kinds-mark
  (doseq [k [:ask :landing :system-error]
          :let [km (str "kind-mark kind-" (name k))]]
    (testing k
      (is (str/includes? (str (h/html (block/render row/gate-row "w"
                                                     {:gate {:project "nido" :label "L" :stage :triage :needs k}
                                                      :href "#"}
                                                     {} (fn [& _] "#"))))
                         km)
          "a needs-you row")
      (is (str/includes? (str (h/html (state/state-mark {:needs-you true :needs k} nil))) km)
          "a board row's state mark")
      (is (str/includes? (str (h/html (state/arc-mark :current :awaiting k))) km)
          "an awaiting arc stage"))))

(deftest the-needs-you-rows-carry-the-state-modules-mark
  (let [mark (str (h/html (state/needs-mark)))]
    (testing "a board row whose next move is the person's"
      (is (str/includes? (str (h/html (block/render row/board-row "w"
                                                     {:project "nido" :row {:ws-id "w" :label "L" :needs-you true :status {:needs-you true}}
                                                      :href "#"}
                                                     {} (fn [& _] "#"))))
                         mark)))
    (testing "a needs-you row"
      (is (str/includes? (str (h/html (block/render row/gate-row "w"
                                                     {:gate {:project "nido" :label "L" :stage :triage
                                                             :ask {:question "Q?"}}
                                                      :href "#"}
                                                     {} (fn [& _] "#")))) mark)))))

(deftest a-stuck-row-that-asks-carries-both-marks
  (let [html (str (h/html (block/render row/board-row "w"
                                        {:project "nido" :row {:ws-id "w" :label "L" :needs-you true
                                                               :status {:needs-you true
                                                                        :owed-by :person :stuck true}}
                                         :href "#"}
                                        {} (fn [& _] "#"))))]
    (is (str/includes? html (str (h/html (state/needs-mark)))) "the ask is the person's")
    (is (str/includes? html "process will not exit") "and the run that will not end is marked beside it")))

(defn- board-html [row]
  (str (h/html (block/render row/board-row "w"
                             {:project "nido" :row (merge {:ws-id "w" :label "L" :status {}} row) :href "#"}
                             {} (fn [& _] "#")))))

(deftest a-queued-change-says-its-place-what-it-does-and-why-it-was-put-back
  (testing "its position and what nido is doing with it, at every step"
    (doseq [[step words] {:waiting     "waiting to be prepared"
                          :preparing   "being rebased and checked"
                          :ready       "ready, waiting its turn"
                          :landing     "running its tests"
                          :pushing     "being pushed to main"
                          :needs-work  "needs work before it can land"
                          :asks-person "stopped, interrupted too often"}]
      (is (str/includes? (board-html {:queued-landing {:step step :position 2 :of 3}})
                         (str "Landing queue 2 of 3 · " words)))))
  (testing "one put back says why, in the words it carries"
    (let [html (board-html {:queued-landing {:step :waiting :retry-at 5 :position 1 :of 1 :words "The Job died.\nmore"}})]
      (is (str/includes? html "waiting to try again"))
      (is (str/includes? html "Last try: The Job died."))))
  (testing "one that needs work says what is wrong"
    (is (str/includes? (board-html {:queued-landing {:step :needs-work :position 1 :of 1 :words "2 tests failed"}})
                       "Why: 2 tests failed")))
  (testing "one whose position the core could not say names none"
    (is (str/includes? (board-html {:queued-landing {:step :ready}}) "Landing queue · ready, waiting its turn")))
  (testing "a rebase somebody holds back says since when and who"
    (let [html (board-html {:rebase-held-back {:unit "u" :since 1790000000000 :words "a shell is open in x\nmore"}})]
      (is (re-find #"Not brought onto main since 2026-09-\d\d \d\d:\d\d: a shell is open in x<" html)))
    (is (str/includes? (board-html {:rebase-held-back {:since 1790000000000 :words "whether somebody is in /a could not be told: no answer"}})
                       ": whether somebody is in /a could not be told: no answer"))
    (is (re-find #"since \d\d:\d\d: a shell" (board-html {:rebase-held-back {:since (System/currentTimeMillis) :words "a shell"}})))
    (is (not (str/includes? (board-html {}) "Not brought onto main"))))
  (testing "a row with none says nothing of the queue"
    (is (not (str/includes? (board-html {}) "Landing queue")))))
