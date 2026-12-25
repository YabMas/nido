(ns nido.ui.schedules-views-test
  "What the person sees of each scheduled trigger: a schedules card on the Operations home, a line
   per trigger with its next fire and its last outcome, linking to the schedules page, which renders
   every row the same way."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.ui.views :as views]))

(def ^:private host {:cores 4 :load nil :memory nil :disk nil :coordinator nil :kinds nil :need nil})

(def ^:private green
  {:project "nido" :trigger "nightly-suite" :cadence {:at "00:00"} :missed :catch-up
   :enabled? true :paused? false :halted? false :dry-run? false
   :next "2099-01-01T00:00:00Z" :missed-instants []
   :last {:run-id "r1" :status :done :subject "aaa111" :fired-at "2026-12-16T00:00:01Z"}
   :red? false :red nil})

(def ^:private red
  (assoc green :trigger "other" :red? true
         :last {:run-id "r3" :status :failed :subject "ccc333" :fired-at "2026-12-16T00:00:01Z"}
         :red {:failed {:run-id "r3" :status :failed :subject "ccc333"}
               :last-green {:run-id "r2" :status :done :subject "bbb222"}}))

(defn- home [schedules]
  (str (views/operations-home-fragment (views/operations-home-cards nil [] {} host nil schedules))))

(deftest the-schedules-card-lists-every-scheduled-trigger
  (let [h (home {:schedules [green red] :unavailable {}})]
    (is (str/includes? h "href=\"/operations/schedules\"") "the card links to the schedules page")
    (is (str/includes? h "1 red"))
    (testing "a line per row, with its next fire and its last outcome"
      (is (str/includes? h "nido/nightly-suite"))
      (is (str/includes? h "nido/other"))
      (is (str/includes? h "last done at aaa111"))
      (is (str/includes? h "last failed at ccc333"))
      (is (re-find #"nido/nightly-suite · next " h)))
    (is (< (str/index-of h "nido/other") (str/index-of h "nido/nightly-suite")) "red ones first")))

(deftest the-card-names-a-commit-by-its-short-id
  (let [id    "db1790d60e0b08150a77318b471a181089513cd0"
        model {:schedules [(assoc-in green [:last :subject] id)] :unavailable {}}
        text  #(str/replace % #"<[^>]+>" "")]
    (is (str/includes? (text (home model)) "last done at db1790d60e0b · ") "short enough for the card")
    (is (not (str/includes? (text (home model)) id)))
    (is (str/includes? (home model) (str "title=\"" id "\"")) "the whole id on hover")
    (is (str/includes? (text (views/schedules-fragment model)) (str "done at " id)) "the page has the room")))

(deftest a-line-with-no-next-fire-says-so-beside-the-projects-that-could-not-be-read
  (let [h (home {:schedules [(assoc green :next nil)] :unavailable {"brian" "core down"}})]
    (is (re-find #"nido/nightly-suite · no next fire" h))
    (is (str/includes? h "brian: could not be read — core down"))))

(deftest the-card-appears-only-where-something-is-scheduled
  (is (not (str/includes? (home {:schedules [] :unavailable {}}) "/operations/schedules")))
  (is (str/includes? (home nil) "/operations/schedules") "an unread view is said, not read as none")
  (let [h (home {:schedules [] :unavailable {"nido" "core down"}})]
    (is (str/includes? h "nido: could not be read"))
    (is (not (str/includes? h "0 scheduled")) "no count is stated of schedules nothing read")))

(deftest the-page-renders-every-row
  (let [f (views/schedules-fragment {:schedules [green red] :unavailable {"brian" "core down"}})]
    (is (str/includes? f "id=\"schedules\""))
    (is (str/includes? f "nido/nightly-suite"))
    (is (str/includes? f "daily at 00:00"))
    (is (str/includes? f "done at aaa111"))
    (is (str/includes? f "bbb222..ccc333") "a red row names its range, last green to the failure")
    (is (str/includes? f "brian: its runs could not be read")))
  (testing "a row that would start nothing still shows its next fire, beside why"
    (let [f (views/schedules-fragment {:schedules [(assoc green :enabled? false)
                                                   (assoc green :trigger "h" :halted? true)
                                                   (assoc green :trigger "q" :paused? true)]
                                       :unavailable {}})]
      (is (= 3 (count (re-seq #"next in" f))))
      (is (str/includes? f "off"))
      (is (str/includes? f "halted"))
      (is (str/includes? f "breaker open"))))
  (is (str/includes? (views/schedules-fragment {:schedules [] :unavailable {}}) "No project declares"))
  (is (str/includes? (views/schedules-fragment nil) "could not be read")))

(deftest the-page-shows-its-fragment-under-a-poll
  (let [model {:schedules [green] :unavailable {}}
        page  (str (views/schedules-page {} model))]
    (is (str/includes? page (views/schedules-fragment model)))
    (is (str/includes? page "/_fragment/operations/schedules"))))
