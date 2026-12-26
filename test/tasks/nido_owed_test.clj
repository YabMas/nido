;; test/tasks/nido_owed_test.clj
(ns tasks.nido-owed-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.lane.drain :as drain-lane]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.activity :as reading]
   [nido.coordinator.reading.board :as board]
   [nido.coordinator.reading.pipeline :as reading-pipeline]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.workstream :as ws]
   [tasks.nido-owed :as owed]))

(defn- at
  "What `position` owes on a workstream whose ledger is `entries` (default: one activated)."
  [position & [entries]]
  (with-redefs [pipeline/of        (constantly position)
                activity/read-live (constantly nil)
                ws/read-ws         (constantly {:entries (or entries [{:kind :activated}])})]
    (owed/owed :brian "ws-1")))

(deftest a-workstream-not-activated-owes-nothing
  (let [a (at {:at :intent-only :next {:stage :baseline :mode :authoring}} [])]
    (is (false? (:activated? a)))
    (is (str/includes? (owed/owed-line a) "not activated"))
    (is (str/includes? (owed/owed-line a) "nido activate")
        "and the line names the act that hands it the recipe")))

(deftest the-board-and-the-line-ask-the-person-for-the-same-moves
  ;; [what-is-owed-unactivated] [what-is-owed-unactivated-on-the-board]
  ;; [what-is-owed-unactivated-in-the-line], over every position, whoever owes its move, and
  ;; wherever main has a waiting claim: both place it by what main holds of it (`board/place-claim`)
  (let [asked (atom #{})]
    (doseq [pos      pipeline/positions
            mode     [:human :authoring :mechanical]
            drain?   [true false]
            standing (if (= :claim-proposed pos) [:held :landed :several :missing :unread :not-looked] [nil])]
      (with-redefs [drain-lane/claim-landing (fn [& _] {:standing standing})]
        (let [given  {:at pos :next {:stage :s :mode mode} :placed-by 3}
              placed (board/place-claim (fn [_] {:standing standing}) given)
              line   (owed/owed-line (at given (if drain? [{:kind :drain}] [])))
              seen   (reading/of (board/observation {} false :in-progress
                                                    {:position placed :owed-by (reading-pipeline/owed-by placed)
                                                     :activated? false :drain? drain? :paused false}))]
          (when (:needs-you seen) (swap! asked conj [pos drain? standing]))
          (is (= (:needs-you seen) (str/includes? line "a person owes")) (pr-str pos mode drain? standing line)))))
    (is (= (into #{[:blocked true nil]}
                 (for [[p standings] {:landing-refused [nil] :establish-proposed [nil] :recipe-proposed [nil] :drain-exhausted [nil]
                                      :claim-proposed [:held :landed :several]}
                       standing standings
                       d [true false]] [p d standing]))
           @asked))))

(deftest a-terminal-position-owes-nothing
  (let [a (at {:at :shipped :next nil})]
    (is (nil? (:stage a)))
    (is (nil? (:person a)))
    (is (str/includes? (owed/owed-line a) "nothing owed")
        "and the line says the arc is over rather than naming a stage")))

(deftest a-human-mode-names-the-person-and-the-stage-they-owe
  (let [a (at {:at :awaiting-gate :next {:stage :assert-gate :mode :human}})]
    (is (= :assert-gate (:person a))
        "the stage itself, because a person needs to know WHICH")
    (is (str/includes? (owed/owed-line a) "a person owes assert-gate"))
    (is (str/includes? (owed/owed-line a) "needs-you")
        "and is pointed at the inbox the workstream already stands in")))

(deftest a-stage-nobody-owes-is-not-a-persons
  (let [a (at {:at :design-cleared :next {:stage :implement :mode :working-copy}})]
    (is (nil? (:person a)) "nobody is waited on")
    (is (= [:implement :working-copy] [(:stage a) (:mode a)]))
    (is (str/includes? (owed/owed-line a) "bb nido:attach")
        "the line names what would run it")))

(deftest whether-a-person-owes-it-is-asked-of-one-function
  ;; The property that keeps the inbox and the turn boundary from disagreeing:
  ;; this asks work/awaiting-human rather than testing the mode itself, so a
  ;; change to what counts as a person's move reaches both at once.
  (doseq [mode [:mechanical :authoring :working-copy]]
    (is (nil? (:person (at {:at :baselined :next {:stage :verify-baseline :mode mode}})))
        (str "nothing but :human is a person's — " mode)))
  (is (some? (:person (at {:at :blocked :next {:stage :answer-blocker :mode :human}})))))

(deftest a-claimed-workstream-owes-this-caller-nothing
  (let [a (with-redefs [pipeline/of (constantly {:at :baselined
                                                 :next {:stage :verify-baseline
                                                        :mode :mechanical}})
                        activity/read-live (constantly {:run-id "baseline-loop-7"})
                        ws/read-ws (constantly {:entries [{:kind :activated}]})]
            (owed/owed :brian "ws-1"))]
    (is (= "baseline-loop-7" (:held-by a)))
    (is (str/includes? (owed/owed-line a) "held by baseline-loop-7")
        "the claim outranks the position in what the caller is told, because a
         stage something else is already running is not this caller's to take")))

(deftest a-path-that-is-no-workstream-answers-nil
  (is (nil? (owed/owed-at "/tmp/nowhere-that-is-a-nido-session"))
      "a reading asked outside a session answers nothing rather than throwing"))

(deftest a-named-workstream-answers-as-edn
  (let [out (with-out-str
              (with-redefs [pipeline/of        (constantly {:at :implemented
                                                            :next {:stage :review-implementation :mode :mechanical}})
                            activity/read-live (constantly nil)
                            ws/read-ws         (constantly {:entries [{:kind :activated}]})]
                (owed/owed-cmd* {:project "brian" :ws-id "ws-1" :edn true})))
        a   (read-string out)]
    (is (= [:review-implementation :brian "ws-1"] [(:stage a) (:project a) (:ws-id a)])
        "the core asks this way, from no worktree, and reads one EDN map")))
