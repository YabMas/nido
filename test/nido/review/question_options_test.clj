(ns nido.review.question-options-test
  "question-options-acceptance (ws-20261204-16c790), stop-ask-shown (ws-20261206-fea9aa): a design
   run's questions carry the branches their judge posed through the reconciling read, the stop
   blocker and the gate, to the next design round. Each step is the real one — the read's parse, the stop's blocker, the ledger, the gate's
   Ask and card, its resolver, and `record/answered` — so the chain is what is tested, not its
   parts."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [hiccup2.core :as h]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.ask :as ask]
   [nido.coordinator.work :as work]
   [nido.libraries.ui.block :as block]
   [nido.platform.core :as core]
   [nido.platform.project]
   [nido.review.record :as record]
   [nido.ui.components.ask :as card]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    nido.platform.project/list-projects (constantly {"brian" {:directory (str tmp)}})
                    work/live-session-names (constantly #{})]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(def ^:private questions
  "The questions a judge posed: the first with the two branches it offers, the second open."
  [{:id "q1" :claim "pool-in-scope" :text "Is the pool in scope?" :posed true
    :options [{:label "Keep the pool in scope" :summary "The design carries the pool." :recommended? true}
              {:label "Leave the pool out" :summary "The pool is a later change."}]}
   {:id "q2" :claim nil :text "Should it land in phases?" :posed true}])

(def ^:private read-answer
  "What the stop's reconciling read answers: each question kept, asked as itself."
  {:settled [] :ordered []
   :kept [{:questions ["q1"] :claim "pool-in-scope" :asked_as "q1"}
          {:questions ["q2"] :claim "" :asked_as "q2"}]})

(defn- stop-blocker
  "The blocker the stop appends over decision entry 26 of run r1, from the read's `answer`."
  [answer qs]
  (let [r (#'record/parse-reconciled (json/generate-string answer) qs #{} 24)]
    (is (= :reconciled (:outcome r)))
    (#'record/stop-blocker {:format :design-decision} 26 "r1" "The pool moves into the design." (:kept r) [] false)))

(defn- next-round-reading
  "What the next design round over design 24 reads as the person's replies, on a ledger holding the
   decision that asked (26), the stop blocker (28) and the person's answer to it (29)."
  [blocker answer]
  (let [entries {24 {:format :design :seq 24 :summary "s" :shape "sh" :standing {:relation :conforms}
                     :baseline {:seq 3 :relation :within} :effort :M}
                 26 {:format :design-decision :seq 26 :design-seq 24 :recommend :ask
                     :asks "Is the pool in scope?\n\nShould it land in phases?"
                     :questions [{:id "q1" :text "Is the pool in scope?"} {:id "q2" :text "Should it land in phases?"}]}
                 28 (assoc blocker :seq 28)
                 29 (assoc answer :seq 29 :blocker-seq 28)}
        of-kind (fn [k] (->> (vals entries) (filter #(= k (:format %))) (sort-by :seq) vec))]
    (with-redefs [ws/amended-seqs (constantly #{})
                  ws/entry-at-seq (fn [_ _ n] (get entries n))
                  ws/entries-of   (fn [_ _ k] (of-kind k))]
      (record/answered :nido "ws-1" (get entries 24)))))

(deftest a-design-stops-choices-are-offered-and-their-answers-reach-the-next-round
  (with-tmp
    (fn []
      (let [blocker (stop-blocker read-answer questions)
            id      (:id (ws/create! :brian {:external-refs [] :activated? true}))
            n       (ws/append-entry! :brian id {:kind :blocker} (pr-str blocker))]
        (testing "the stop blocker carries the choice's branches, recommended marked, the other in words"
          (is (= [["Keep the pool in scope" true] ["Leave the pool out" nil]]
                 (mapv (juxt :label :recommended?) (get-in blocker [:questions 0 :options]))))
          (is (nil? (get-in blocker [:questions 1 :options])))
          (is (= n (pipeline/owed-blocker :brian id)) "it is the blocker the ledger owes"))
        (testing "the gate's Ask offers the first question its branches and both a text field"
          (let [actions (work/gate-actions :in-progress false nil {:report-format :blocker :several? true
                                                                   :seq n :awaiting :answer-blocker})
                a       (ask/ask :answer-blocker {:report blocker :actions actions})
                html    (str (h/html (block/render card/card id {:project "brian" :ws-id id :ask a :actions actions}
                                                   {} (fn [_ {:keys [action]}] (str "/a/" (name action))))))]
            (is (= [:answer-questions] (mapv :id actions)))
            (is (:notes? (first actions)) "Send answers records the person's words on every question")
            (is (= [["A" "Keep the pool in scope" true] ["B" "Leave the pool out" nil]]
                   (mapv (juxt :letter :label :recommended?) (get-in a [:questions 0 :options]))))
            (is (empty? (get-in a [:questions 1 :options])))
            (is (str/includes? html "notes.q0\"") "a field beside the first question's branches")
            (is (str/includes? html "notes.q1\"") "and one for the second")
            (is (str/includes? html "recommended") "the recommended branch is marked")))
        (testing "Send answers — a branch on the first, words on the second — reaches the next round"
          (is (= :answered-unresumed
                 (:decision (work/resolve-gate! :brian id :answer-questions
                                                {:seq n :answers [{:letter "A"} {:note "After the pool lands."}]}))))
          (let [answer (last (ws/entries-of :brian id :blocker-answered))
                said   (:summary answer)]
            (is (str/includes? said "1. Is the pool in scope? — Keep the pool in scope"))
            (is (str/includes? said "2. Should it land in phases?"))
            (is (str/includes? said "After the pool lands."))
            (let [[reply] (:answered-since (next-round-reading blocker (dissoc answer :seq :at :blocker-seq)))]
              (is (= :blocker (:kind reply)))
              (is (= said (:why reply)) "the next round reads the person's answer in their words")
              (is (= [26] (mapv :seq (:to reply))) "paired with the decision the blocker asked about"))))))))

(deftest a-branch-clicked-on-a-one-question-stop-names-its-question
  ;; option-answer-reaches-next-round: the click keeps the branch's letter and label, and its words
  ;; name the question it answers, which is all the next round reads.
  (with-tmp
    (fn []
      (let [blocker (stop-blocker (update read-answer :kept (comp vec butlast)) (filterv #(not= "q2" (:id %)) questions))
            id      (:id (ws/create! :brian {:external-refs [] :activated? true}))
            n       (ws/append-entry! :brian id {:kind :blocker} (pr-str blocker))]
        (is (= "Is the pool in scope?" (:needs blocker)))
        (is (= ["Keep the pool in scope" "Leave the pool out"] (mapv :label (:options blocker))))
        (testing "the gate offers a button per branch and a free-text Answer beside them"
          (is (= [:option-a :option-b :reply]
                 (mapv :id (work/gate-actions :in-progress false nil
                                              {:report-format :blocker :seq n :awaiting :answer-blocker
                                               :options (:options blocker)})))))
        (is (= :answered-unresumed (:decision (work/resolve-gate! :brian id :option-b {:seq n}))))
        (let [answer (last (ws/entries-of :brian id :blocker-answered))]
          (is (= {:letter "B" :label "Leave the pool out" :summary "Is the pool in scope? — Leave the pool out"}
                 (select-keys answer [:letter :label :summary])))
          (is (= "Answered B — Leave the pool out" (report/report-title answer)))
          (let [[reply] (:answered-since (next-round-reading blocker (dissoc answer :seq :at :blocker-seq)))]
            (is (= "Is the pool in scope? — Leave the pool out" (:why reply)))
            (is (= [26] (mapv :seq (:to reply))))))))))
