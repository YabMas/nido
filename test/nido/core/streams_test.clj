(ns nido.core.streams-test
  "Which streams the readings keep, and which facts end one: every kind of key the core writes, and
   a stated case for each fact that ends a stream and for the ones that look as if they did."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.streams :as streams]))

(def ^:private work-k (client/unit-of-work-key :nido "nightly-ab12"))
(def ^:private ws-k (client/ws-key :nido "ws-1"))

(deftest a-streams-kind-is-read-off-its-key
  (doseq [[k kind read?] [[ws-k :workstream true]
                          [work-k :unit-of-work true]
                          [(client/journal-key :nido "archive/recovery") :journal true]
                          [(client/loop-key :nido "review-1") :loop true]
                          [(client/session-key :nido "inst-1") :session true]
                          [d/release-stream :core true]
                          [d/triggers-stream :core true]
                          [d/sources-stream :core false]
                          [(client/operator-key) :operator false]
                          ["run:nido/r1" :other false]
                          ["ws" :other false]
                          [nil :other false]]]
    (is (= kind (streams/kind k)) (pr-str k))
    (is (= read? (streams/read? k)) (pr-str k))))

(deftest each-fact-that-ends-a-stream-ends-it
  (doseq [[why family row said]
          [["a workstream closed" :ws-lifecycle {:ws ws-k :how :closed} :end]
           ["a workstream discarded" :ws-lifecycle {:ws ws-k :how :discarded} :end]
           ["a workstream reopened" :ws-lifecycle {:ws ws-k :how :reopened} :reopen]
           ["a loop ended" :loop-ended {:ws "loop:nido/r" :status :converged} :end]
           ["a unit of work's Job ended" :job-step {:ws work-k :job "j" :op :ended :outcome :completed} :end]
           ["whatever it ended as" :job-step {:ws work-k :job "j" :op :ended :outcome :failed} :end]
           ["a unit of work's Job expired" :job-step {:ws work-k :job "j" :op :expired :clock :budget} :end]
           ["a unit of work's session never came up" :session-outcome {:ws work-k :unit "u" :want :up :outcome :failed} :end]]]
    (is (= said (streams/ends family row)) why)))

(deftest a-fact-that-only-looks-like-an-end-ends-nothing
  (doseq [[why family row]
          [["a unit of a workstream finished" :unit-end {:ws ws-k :unit "u" :how :finished}]
           ["a unit of a workstream merged" :unit-end {:ws ws-k :unit "u" :how :merged}]
           ["a unit's goal retracted" :unit-end {:ws ws-k :unit "u" :how :retracted}]
           ["a workstream's Job ended" :job-step {:ws ws-k :job "j" :op :ended :outcome :completed}]
           ["a Session's service Job ended" :job-step {:ws "session:nido/i" :job "j" :op :ended :outcome :failed}]
           ["a workstream's Job expired" :job-step {:ws ws-k :job "j" :op :expired :clock :budget}]
           ["a unit of work's Job admitted" :job-step {:ws work-k :job "j" :op :admitted}]
           ["a workstream's session that did not come up" :session-outcome {:ws ws-k :unit "u" :want :up :outcome :failed}]
           ["a unit of work's session come up" :session-outcome {:ws work-k :unit "u" :want :up :outcome :done}]
           ["a unit of work's session not removed" :session-outcome {:ws work-k :unit "u" :want :destroyed :outcome :failed}]]]
    (is (nil? (streams/ends family row)) why)))

(deftest a-unit-of-work-is-over-exactly-when-the-domain-says-so
  ;; the rows read as an end are the facts evolve finishes the unit on
  (let [unit-status #(get-in % [:units "u" :status])
        started (d/evolve d/empty-state {:event :unit-of-work-started
                                         :unit-of-work {:id "u" :project "nido" :trigger "t" :goal "g"}
                                         :spec {:executor :fake :instructions "i"}})]
    (is (= :open (unit-status started)))
    (is (= :finished (unit-status (d/evolve started {:event :provision-recorded :unit "u" :attempt "a"
                                                     :want :up :outcome :failed}))))
    (is (= :open (unit-status (d/evolve started {:event :provision-recorded :unit "u" :attempt "a"
                                                 :want :up :outcome :done :cwd "/w"}))))))

(deftest the-logs-clock-is-its-transactions-commit-time
  (testing "read off :tx-meta wherever it stands"
    (is (= 7 (streams/clock [{:rel :job-step :row {:at 3}} {:rel :tx-meta :row {:at 7}}]))))
  (is (nil? (streams/clock [{:rel :job-step :row {:at 3}}]))))
