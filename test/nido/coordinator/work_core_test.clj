(ns nido.coordinator.work-core-test
  "What a surface shows as awaiting the person is exactly the open operator asks the core holds,
   and what a person does at a gate is their keyed command to the core."
  (:require
   [nido.test.drain-claim]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.standing :as standing]
   [nido.core.answers :as answers]
   [nido.core.client :as core-client]
   [nido.core.domain :as d]
   [nido.core.replica :as replica]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.view.activity :as act]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.ui.components.state :as ui-state]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]
   [nido.test.old-records :as old-records]))

(defn- with-ws
  "Call `(f core ws-id)` with a fresh nido home holding one brian workstream, and a fake core."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {:brian {:directory (str tmp)}})]
        (cstate/ensure-dirs!)
        (let [w (workstream/create! :brian {:external-refs []})]
          (workstream/append-entry! :brian (:id w) {:kind :scratch} (pr-str {:format :scratch}))
          (fake-core/with-fake-core #(f % (:id w)))))
      (finally (fs/delete-tree tmp)))))

(defn- core-state [c ws-id] (get @(:states c) (str "brian/" ws-id)))

(deftest a-reviews-claim-shows-only-while-its-turn-works
  ;; [held-rows-staleness]
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                        {:command :start-job :job "u1" :unit "u" :spec {:executor :fake :instructions "i"}}])
      ;; the claim is taken where a row reads it: in the core its record is in
      (core-client/command! (core-client/ws-key :brian ws-id) "take/r1"
                            {:command :take-review-claim :loop "r1" :kind :diff-review
                             :now (System/currentTimeMillis) :lease-ms 60000})
      (let [row #(first (work/list-workstreams :brian))]
        (is (= [:claim "r1"] ((juxt :source :run-id) (:doing (row)))))
        (fake-core/seed! c :brian ws-id [{:command :record-outcome :job "u1" :attempt 1 :outcome :completed}])
        (is (= "r1" (:run-id (act/observe :brian ws-id))) "the core holds the claim still")
        (is (not= :claim (:source (:doing (row)))) "and the row no longer shows the review")
        (testing "nor that anything runs, once the conductor has heard the turn's outcome"
          (fake-core/seed! c :brian ws-id
                           [{:command :start-job :job "c1" :unit nil :hears (vec (keys (:inbox (core-state c ws-id))))
                             :spec {:executor :fake :instructions "i"}}
                            {:command :record-outcome :job "c1" :attempt 1 :outcome :completed}])
          (is (= "r1" (:run-id (act/observe :brian ws-id))))
          (is (nil? (:doing (row))))
          (is (not (:live (:status (row))))))))))

(deftest an-open-ask-is-the-gate-and-nothing-else-is
  (with-ws
    (fn [c ws-id]
      (testing "a blocker on the ledger awaits no one: only the core decides what is asked"
        (workstream/append-entry! :brian ws-id {:kind :blocker}
                                  (pr-str {:format :blocker :summary "stuck" :needs "what now?" :after "the round resumes"}))
        (is (empty? (work/gates :brian)))
        (is (not (:needs-you (first (work/list-workstreams :brian))))))
      (fake-core/seed! c :brian ws-id fake-core/asking)
      (let [[g & more] (work/gates :brian)]
        (is (nil? more))
        (is (= ws-id (:ws-id g)))
        (is (= "a1" (:core-ask g)))
        (is (= "Ship it?" (get-in g [:ask :question])))
        (is (= [["A" "Yes" nil] ["B" "No" nil]]
               (map (juxt :letter :label :action) (get-in g [:ask :questions 0 :options])))
            "one question is chosen, then sent: no option answers by itself")
        (is (= :answer-questions (get-in g [:ask :submit])))
        (is (= [:answer-questions :reply :withdraw] (map :id (:actions g))))
        (is (:notes? (first (:actions g))) "Send answers records a comment per question"))
      (is (:needs-you (first (work/list-workstreams :brian)))))))

(deftest a-letter-answers-the-ask-with-its-option
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id fake-core/asking)
      (is (= {:decision :answered} (work/resolve-gate! :brian ws-id :option-a nil)))
      (is (= {:answered "Yes"} (get-in (core-state c ws-id) [:jobs "c1" :resolution])))
      (is (every? :input? @(:sent c)) "a person's act is input, taken ahead of background commands")
      (is (empty? (work/gates :brian)) "answered, it awaits no one")
      (is (= :core-refused (:decision (work/resolve-gate! :brian ws-id :option-b nil)))
          "a second answer finds nothing asked"))))

(def ^:private several
  "An ask putting two decisions to the person, each with its own options."
  [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
   {:command :start-job :job "c1" :unit nil :spec {:executor :fake :instructions "i"}}
   {:command :record-outcome :job "c1" :attempt 1 :outcome :asked :call {:id "call-1" :question "q?"}}
   {:command :raise-operator-ask :ask "a1" :binds #{"c1"}
    :content {:question "Two decisions about pictures?" :explored "Read the code."
              :questions [{:question "Drop the question or keep it without its picture?"
                           :context "Creation drops it."
                           :options [{:option "Drop it" :consequence "Fewer questions." :recommended true}
                                     {:option "Keep it" :consequence "A missing diagram."}]
                           :recommendation "Drop it."}
                          {:question "Tell the teacher?"
                           :options [{:option "Tell them" :consequence "That is what happens."} {:option "Stay silent" :consequence "That is what happens."}]}]
              :recommendation "Drop it; tell them." :after "The design is written next."}}])

(deftest several-decisions-are-asked-one-question-each-and-sent-together
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id several)
      (let [[g] (work/gates :brian)
            ask (:ask g)]
        (is (= "Two decisions about pictures?" (:question ask)))
        (is (= ["Drop the question or keep it without its picture?" "Tell the teacher?"]
               (map :question (:questions ask))) "each decision is a question of its own")
        (is (= [["Read the code." "Creation drops it."] []] (map :context (:questions ask)))
            "what was explored leads the first question")
        (is (= [[["A" "Drop it" true] ["B" "Keep it" nil]] [["A" "Tell them" nil] ["B" "Stay silent" nil]]]
               (for [q (:questions ask)] (map (juxt :letter :label :recommended?) (:options q))))
            "the recommended branch is the one its writer marked, never the first by position")
        (is (every? nil? (mapcat #(map :action (:options %)) (:questions ask)))
            "no option answers the whole ask by itself")
        (is (= :answer-questions (:submit ask)))
        (is (= "The design is written next." (:after (last (:questions ask)))))
        (is (= [:answer-questions :reply :withdraw] (map :id (:actions g)))))
      (is (= :core-refused (:decision (work/resolve-gate! :brian ws-id :answer-questions {:answers [{} {}]})))
          "nothing chosen answers nothing")
      (is (= {:decision :answered}
             (work/resolve-gate! :brian ws-id :answer-questions {:answers [{:letter "A"} {:letter "B"}]})))
      (is (= {:answered (str "1. Drop the question or keep it without its picture? — Drop it\n"
                             "2. Tell the teacher? — Stay silent")}
             (get-in (core-state c ws-id) [:jobs "c1" :resolution]))
          "with no note, the answer reads as the same choices always did"))))

(defn- answered-with
  "The answer text the core records when the ask `commands` raise is sent `picks` by Send answers,
   or the refusal's decision."
  [commands picks]
  (let [out (atom nil)]
    (with-ws
      (fn [c ws-id]
        (fake-core/seed! c :brian ws-id commands)
        (let [r (work/resolve-gate! :brian ws-id :answer-questions {:answers picks})]
          (reset! out (if (= :answered (:decision r))
                        (get-in (core-state c ws-id) [:jobs "c1" :resolution :answered])
                        r)))))
    @out))

(deftest a-comment-is-said-under-its-own-question
  (testing "a note beside a choice, and a note with no choice, each under its own question"
    (is (= (str "1. Drop the question or keep it without its picture? — Drop it\n"
                "   The person's comment on question 1:\n"
                "     only for this release\n"
                "     and say so in the notes\n"
                "2. Tell the teacher? — no option chosen\n"
                "   The person's comment on question 2:\n"
                "     neither — ask the school first")
           (answered-with several [{:letter "A" :note "only for this release\nand say so in the notes"}
                                   {:note "neither — ask the school first"}]))))
  (testing "a note on one question leaves another's open line as it was"
    (is (= (str "1. Drop the question or keep it without its picture? — (left open)\n"
                "2. Tell the teacher? — Tell them\n"
                "   The person's comment on question 2:\n"
                "     by mail")
           (answered-with several [{} {:letter "A" :note "by mail"}]))))
  (testing "a note alone is an answer: the wait ends on it"
    (is (string? (answered-with several [{:note "this misses the point"} {}]))))
  (testing "blank words are no note, and nothing at all answers nothing"
    (is (= :core-refused (:decision (answered-with several [{:note "   "} {}]))))))

(deftest a-one-question-ask-is-answered-by-send-too
  (testing "with no note, the chosen option's label alone, as its option action answered"
    (is (= "Yes" (answered-with fake-core/asking [{:letter "A"}]))))
  (testing "with a note, the question, its choice and the comment"
    (is (= (str "1. Ship it? — no option chosen\n"
                "   The person's comment on question 1:\n"
                "     not before the demo")
           (answered-with fake-core/asking [{:note "not before the demo"}]))))
  (testing "nothing chosen and nothing said is refused"
    (is (= :core-refused (:decision (answered-with fake-core/asking [{}]))))))

(deftest one-question-without-options-is-answered-in-its-own-field
  (let [open (conj (pop fake-core/asking)
                   {:command :raise-operator-ask :ask "a1" :binds #{"c1"} :content {:question "What should the page say?"}})]
    (with-ws
      (fn [c ws-id]
        (fake-core/seed! c :brian ws-id open)
        (let [[g] (work/gates :brian)]
          (is (= [:answer-questions :withdraw] (map :id (:actions g))) "no second box asks for the same answer")
          (is (= ["Send answer" "Withdraw"] (map :label (:actions g)))))))
    (is (= "Closed today.\nBack on Monday." (answered-with open [{:note " Closed today.\nBack on Monday. "}]))
        "the person's words are the answer, with nothing added")
    (is (= :core-refused (:decision (answered-with open [{:note " "}]))))))

(deftest a-single-decision-recommends-only-what-its-writer-marked
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       (conj (pop fake-core/asking)
                             {:command :raise-operator-ask :ask "a1" :binds #{"c1"}
                              :content {:question "Ship it?" :explored "x" :recommendation "No"
                                        :options [{:option "Yes" :consequence "That is what happens."} {:option "No" :consequence "That is what happens." :recommended true}]}}))
      (let [[g] (work/gates :brian)]
        (is (= [nil true] (map :recommended? (get-in g [:ask :questions 0 :options]))))
        (is (= [:primary :default] (map :style (take 2 (:actions g))))
            "Send answers is the one primary; the recommendation is marked on its option")))))

(deftest a-reply-answers-in-words-and-a-withdrawal-takes-the-ask-back
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id fake-core/asking)
      (is (= {:decision :withdrawn} (work/resolve-gate! :brian ws-id :withdraw nil)))
      (is (= :withdrawn (get-in (core-state c ws-id) [:operator-asks "a1" :status])))))
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id fake-core/asking)
      (is (= {:decision :answered} (work/resolve-gate! :brian ws-id :reply "  Only after the demo ")))
      (is (= {:answered "Only after the demo"} (get-in (core-state c ws-id) [:jobs "c1" :resolution]))))))

(deftest land-grants-promote-opens-done-closes-pause-holds
  (with-ws
    (fn [c ws-id]
      (testing "promote is the person's start: the workstream's unit opened"
        (is (= {:decision :promoted} (work/set-stage! :brian ws-id :in-progress)))
        (is (= :open (get-in (core-state c ws-id) [:units ws-id :status]))))
      (testing "land grants nothing where nothing is landable as it stands"
        (is (= {:decision :nothing-to-land} (work/resolve-gate! :brian ws-id :land nil)))
        (is (not (contains? (:grants (core-state c ws-id)) :merge))))
      (testing "land grants nothing while the implementation review has not passed"
        (doseq [pos [{:at :published} {:at :landing-refused :refusal {:review-passed? false}}]]
          (with-redefs [pipeline/of (constantly pos)]
            (is (= {:decision :review-not-passed} (work/resolve-gate! :brian ws-id :land nil))))
          (is (not (contains? (:grants (core-state c ws-id)) :merge)))))
      (testing "land grants the landing of a release candidate"
        (with-redefs [pipeline/of (constantly {:at :release-candidate})]
          (is (= {:decision :granted} (work/resolve-gate! :brian ws-id :land nil))))
        (is (contains? (:grants (core-state c ws-id)) :merge)))
      (testing "pause holds each open unit, and resume releases it"
        (work/pause! :brian ws-id "later")
        (is (get-in (core-state c ws-id) [:units ws-id :held?]))
        (is (get-in (first (work/list-workstreams :brian)) [:status :paused]))
        (work/resume! :brian ws-id)
        (is (not (get-in (core-state c ws-id) [:units ws-id :held?]))))
      (testing "done retracts the open unit and closes the workstream, in the core only"
        (is (= {:decision :done} (work/set-stage! :brian ws-id :done)))
        (is (:closed? (core-state c ws-id)))
        (is (nil? (workstream/closure (workstream/read-ws :brian ws-id))))
        (is (= :settled (:engagement (first (work/list-workstreams :brian)))))))))

(defn- reads
  "What each surface reads of the person's pause on `ws-id`: the pane, the board, and the core's
   hold on the open unit the conductor's turns start under."
  [c ws-id]
  {:pane  (some? (:pause (work/workstream :brian ws-id)))
   :board (boolean (get-in (first (work/list-workstreams :brian)) [:status :paused]))
   :held  (boolean (get-in (core-state c ws-id) [:units ws-id :held?]))})

(deftest pause-and-resume-move-every-surface-together
  (with-ws
    (fn [c ws-id]
      (work/set-stage! :brian ws-id :in-progress)
      (is (= {:pane false :board false :held false} (reads c ws-id)))
      (testing "the pane's Pause is read by the pane, the board and the core"
        (work/pause! :brian ws-id "after the demo")
        (is (= {:pane true :board true :held true} (reads c ws-id)))
        (is (= "after the demo" (:note (:pause (work/workstream :brian ws-id)))) "the note is kept"))
      (testing "the pane's Resume lifts it everywhere"
        (work/resume! :brian ws-id)
        (is (= {:pane false :board false :held false} (reads c ws-id))))
      (testing "a hold the core carries without a ledger pause still offers Resume on the pane"
        (work/deactivate! :brian ws-id nil)
        (is (= {:pane true :board true :held true} (reads c ws-id)))
        (work/resume! :brian ws-id)
        (is (= {:pane false :board false :held false} (reads c ws-id)))))))

(deftest resume-lifts-a-ledger-only-pause
  (with-ws
    (fn [c ws-id]
      (work/set-stage! :brian ws-id :in-progress)
      ;; The older path: a :paused on the ledger, and no unit held in the core.
      (workstream/pause! :brian ws-id nil)
      (is (= {:pane true :board true :held false} (reads c ws-id)))
      (work/resume! :brian ws-id)
      (is (= {:pane false :board false :held false} (reads c ws-id)))
      (is (nil? (workstream/pause (workstream/read-ws :brian ws-id)))))))

(deftest a-persons-word-answers-what-is-asked-or-reaches-the-conductor
  (with-ws
    (fn [c ws-id]
      (is (= {:answered nil :posted true :granted [] :refused []}
             (work/person-says! :brian ws-id "how is it going?" [])))
      (is (= ["how is it going?"] (map :text (:chat (core-state c ws-id)))))
      (fake-core/seed! c :brian ws-id (rest fake-core/asking))
      (is (= {:answered "a1" :posted false :granted [:intent] :refused ["land-takes-the-button"]}
             (work/person-says! :brian ws-id "yes" [:intent :merge])))
      (is (= #{:intent} (set (keys (:grants (core-state c ws-id)))))
          "words give every grant but the landing"))))

(deftest activation-opens-a-unit-whose-session-the-core-provisions
  (with-ws
    (fn [c ws-id]
      (let [r (work/activate! :brian ws-id)]
        (is (false? (:already? r)))
        (is (= {:status :none} (get-in (core-state c ws-id) [:units ws-id :session]))
            "no session already up is adopted: the core owes the unit one"))
      (is (:already? (work/activate! :brian ws-id)))
      (is (:was? (work/deactivate! :brian ws-id nil)))
      (is (get-in (core-state c ws-id) [:units ws-id :held?])))))

(deftest activation-given-a-brief-makes-it-the-first-turn
  (with-ws
    (fn [c ws-id]
      (work/activate! :brian ws-id {:brief "do the thing"})
      (is (= {:spec {:instructions "do the thing"}}
             (get-in (core-state c ws-id) [:units ws-id :first-job]))))))

(deftest a-goal-start-opens-a-unit-named-for-its-session-with-the-brief-first
  (with-ws
    (fn [c _]
      (let [id (work/start-goal! :brian "widget" "Build the widget.")
            u  (get-in (core-state c id) [:units "widget"])]
        (is (not= id nil))
        (is (= {:status :none} (:session u)) "its session is the core's to provision")
        (is (= "Build the widget." (get-in u [:first-job :spec :instructions])))
        (is (= [:activated] (map :kind (:entries (workstream/read-ws :brian id))))
            "minted with only the person's grant: the recipe runs on it, and no :scratch mark, so no reaper takes it for a one-off")))))

(deftest a-goal-starts-own-session-is-the-one-owed-a-revive
  ;; [revive-owed-per-workstream]: of several sessions a person works in, the activation's unit's,
  ;; whatever the unit is named.
  (with-ws
    (fn [c ws-id]
      (let [open!  (fn [id unit] (wcore/act! :brian id {:command :open-unit :unit unit :project "brian" :goal "g"}))
            goal   (work/start-goal! :brian "widget" "Build the widget.")
            dead   (fn [id] {:boot-id "b" :instance-id (str "brian--" id) :project "brian" :runtime-key id
                             :worktree "/wt/x" :session (str id "--conductor")})
            owed   (fn [id]
                     (with-redefs [nido.session.casualties/unsettled
                                   (constantly {:casualties [(dead id)] :unreadable []})
                                   ;; the units the activation opened, which the fake core holds
                                   workstream/units    (fn [_ i] (mapv (fn [u] {:id (:id u) :open? true})
                                                                       (vals (:units (core-state c i)))))
                                   workstream/sessions (fn [_ i] (answers/unit-sessions (core-state c i)))
                                   nido.session.lifecycle/session-coords (fn [n _] {:wt-path (str "/wt/" n)})]
                       (mapv (juxt :session :worktree) (:casualties (work/owed-revivals)))))]
        (open! goal "another")
        (open! goal "zebra")
        (is (= [["widget" "/wt/widget"]] (owed goal)))
        (testing "an activation that does not say its unit opened the one named for the workstream"
          (workstream/append-entry! :brian ws-id {:kind :activated} (pr-str {:format :activated :by :person}))
          (open! ws-id "another")
          (open! ws-id "zebra")
          (is (= [] (owed ws-id)) "none is it, and a revive is never a guess")
          (open! ws-id ws-id)
          (is (= [[ws-id (str "/wt/" ws-id)]] (owed ws-id))
              "a unit's session is named for the unit, here the workstream's own"))
        (is (= "widget" (:unit (workstream/entry-at-seq :brian goal 1))) "as its entry records")))))

(deftest activation-records-the-grant-on-the-ledger
  (with-ws
    (fn [_c ws-id]
      (let [w          #(workstream/read-ws :brian ws-id)
            activated? #(standing/activated? (w))
            ;; what the core's code hold reads: the ledger's index rows
            held       #(d/code-held {:ledger (:entries (w))})
            at-open    (atom nil)
            act!       wcore/act!]
        (is (not (activated?)) "a one-off starts plain")
        (with-redefs [wcore/act! (fn [p id cmd & more]
                                   (when (= :open-unit (:command cmd)) (reset! at-open (activated?)))
                                   (apply act! p id cmd more))]
          (work/activate! :brian ws-id {:brief "Build it."}))
        (testing "activating writes the person's grant every recipe gate reads"
          (is (activated?))
          (is (= :design-not-cleared (held)) "so the unit's turns hold the code until a design is cleared"))
        (is (true? @at-open) "the grant is on the ledger before the unit — and its first turn — exists")
        (testing "re-activating records nothing twice"
          (let [n #(count (filter (comp #{:activated} :kind) (:entries (w))))
                before (n)]
            (work/activate! :brian ws-id)
            (is (= before (n)))))
        (testing "deactivating takes the grant back off the ledger"
          (work/deactivate! :brian ws-id nil)
          (is (standing/deactivated? (w)))
          (is (nil? (held))))))))

(deftest a-unit-opened-before-the-grant-was-recorded-gets-it-on-reactivation
  ;; Every activation between the core cut-over and this fix opened a unit and wrote no grant.
  (with-ws
    (fn [_c ws-id]
      (wcore/act! :brian ws-id {:command :open-unit :unit ws-id :project "brian" :goal "g"})
      (is (:already? (work/activate! :brian ws-id)))
      (is (standing/activated? (workstream/read-ws :brian ws-id))))))

(deftest a-workstream-the-core-works-unrecorded-reads-as-its-core-state
  (with-ws
    (fn [c ws-id]
      (let [row #(first (work/list-workstreams :brian))]
        (is (= :intake (get-in (row) [:position :at])) "nothing done anywhere: not started")
        (fake-core/seed! c :brian ws-id fake-core/asking)
        (is (= {:at :core-asking :next {:stage :answer-ask :mode :human}} (:position (row)))
            "the ledger records none of it, and the core asks the person")
        (work/resolve-gate! :brian ws-id :option-a nil)
        (fake-core/seed! c :brian ws-id
                         [{:command :start-job :job "u1" :unit "u" :spec {:executor :fake :instructions "i"}}])
        (is (= :core-under-way (get-in (row) [:position :at])) "a unit's turn ran: under way")))))

(deftest what-runs-is-read-from-the-core
  (with-ws
    (fn [c ws-id]
      (let [row    #(first (work/list-workstreams :brian))
            status #(select-keys (:status (row)) [:owed-by :live :stalled :paused])]
        (is (= {:live false :stalled false :paused false} (dissoc (status) :owed-by))
            "the core holds no unit: nothing of it is the core's to move, so nothing is stalled")
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
        (testing "an open unit the core does nothing on and is owed nothing for is stalled"
          (is (= {:live false :stalled true :paused false} (dissoc (status) :owed-by)))
          (is (= :parked-at-gate (:engagement (row))) "and a stall needs the person")
          (is (= :system-error (get-in (row) [:status :needs]))))
        (testing "an open watch is the deliberate wait it rests on: waiting on its why, never stalled"
          (fake-core/seed! c :brian ws-id
                           [{:command :set-watch :on {:kind :time :at 9999999999999} :why "the review lets go"
                             :by :conductor :now 1000}])
          (is (= {:live false :stalled false :paused false} (dissoc (status) :owed-by)))
          (is (not (:needs-you (row))))
          (let [cw  (wcore/held-ws :brian ws-id)
                obs (#'work/observation :brian ws-id cw false :in-progress nil)]
            (is (= :watch (:waits-on obs)))
            (is (= "the review lets go" (:watching obs))))
          (testing "but a slice's own wait outranks it: the landing under way is what it waits on"
            (let [obs (#'work/observation :brian ws-id (wcore/held-ws :brian ws-id) false :in-progress
                                          {:position {:at :slice-landing}})]
              (is (= :landing-under-way (:waits-on obs)))
              (is (nil? (:watching obs)))))
          (fake-core/seed! c :brian ws-id [{:command :withdraw-watch :watch "w1"}])
          (is (:stalled (:status (row))) "withdrawn, it reads by the stall reading again"))
        (fake-core/seed! c :brian ws-id
                         [{:command :start-job :job "u1" :unit "u" :spec {:executor :fake :instructions "i"}}])
        (testing "a turn the core runs is live, and is what is underway"
          (is (= {:live true :stalled false :paused false} (dissoc (status) :owed-by)))
          (is (= {:source :core :activity :working :job "u1" :unit "u"} (:doing (row))))
          (is (= :active (:engagement (row)))))
        (testing "a review's claim beside the running turn says what it is doing"
          (let [claim {:kind :design-round :run-id "r1"}]
            (with-redefs [act/observe (fn [& _] claim)]
              (is (= (assoc claim :source :claim) (:doing (row))))
              (is (= (assoc claim :source :claim) (:doing (work/workstream :brian ws-id)))
                  "and the pane says what the row says"))))
        (fake-core/seed! c :brian ws-id
                         [{:command :record-outcome :job "u1" :attempt 1 :outcome :completed}
                          {:command :start-job :job "c1" :unit nil :spec {:executor :fake :instructions "i"}}
                          {:command :record-outcome :job "c1" :attempt 1 :outcome :asked
                           :call {:id "call-1" :question "Ship it?" :explored "x" :options [{:option "Yes" :consequence "That is what happens."} {:option "No" :consequence "That is what happens."}]
                                  :recommendation "Yes"}}
                          {:command :raise-operator-ask :ask "a1" :binds #{"c1"}
                           :content {:question "Ship it?" :explored "x" :options [{:option "Yes" :consequence "That is what happens."} {:option "No" :consequence "That is what happens."}]
                                     :recommendation "Yes"}}])
        (testing "an ask the core holds owes the person; it is neither live nor stalled"
          (is (= {:owed-by :person :live false :stalled false :paused false} (status)))
          (is (:needs-you (row))))))))

(deftest a-held-unit-is-paused-not-stalled
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                        {:command :hold-unit :unit "u"}])
      (is (= {:live false :stalled false :paused true}
             (select-keys (:status (first (work/list-workstreams :brian))) [:live :stalled :paused]))))))

(deftest a-release-candidate-needs-you-as-a-landing
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (with-redefs [pipeline/of (constantly {:at :release-candidate :next {:stage :land :mode :release}})
                    nido.coordinator.reading.pipeline/activated? (constantly true)]
        (let [row  (first (work/list-workstreams :brian))
              g    (first (work/gates :brian))
              chip (str (ui-state/position-chip (:position row) nil (get-in row [:status :needs])))
              mark (str (ui-state/state-mark (:status row) (:doing row)))]
          (testing "only the person's Land moves it: the person owes it, so it needs them — as a
                    landing — and nothing has stalled"
            (is (= {:owed-by :person :live false :stalled false :paused false :needs-you true
                    :needs :landing}
                   (:status row)))
            (is (= :parked-at-gate (:engagement row))))
          (testing "carded on Needs you as a landing that offers Land and asks nothing"
            (is (= [ws-id] (map :ws-id (work/gates :brian))))
            (is (= :landing (:needs g)))
            (is (= :land (:owes g)))
            (is (nil? (:ask g)) "no question is invented")
            (is (nil? (:core-ask g)) "and no gate is raised in the core")
            (is (= [:land] (map :id (:actions g)))))
          (testing "the board lights its chip as the person's, marks it needing them as a landing,
                    and draws neither ⚠ nor a working dot"
            (is (re-find #"pos-you" chip))
            (is (re-find #"needs you · landing" mark))
            (is (not (re-find #"⚠" mark)))
            (is (not (re-find #"st-mark live" mark)))))))))

(deftest a-land-the-core-already-holds-is-no-landing
  ;; Placed :land-granted, the seat lands it by its project's procedure: an agent's move, not the
  ;; person's, so it is no landing. With the core idle and owed nothing, nothing makes that move:
  ;; a stall, carded as a system error offering Wake — never as a landing.
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (with-redefs [pipeline/of (constantly {:at :land-granted :next {:stage :land :mode :working-copy}})
                    nido.coordinator.reading.pipeline/activated? (constantly true)]
        (let [row (first (work/list-workstreams :brian))]
          (is (get-in row [:status :stalled]))
          (is (= :system-error (get-in row [:status :needs])) "a stall, not a landing")
          (is (= [[:system-error [:wake]]] (map (juxt :needs #(map :id (:actions %))) (work/gates :brian))))
          (testing "while the core is owed a move, it is the seat's and nobody's Needs you card"
            (fake-core/seed! c :brian ws-id [{:command :hand-over :summary "land it"}])
            (let [row (first (work/list-workstreams :brian))]
              (is (= :agent (get-in row [:status :owed-by])))
              (is (not (get-in row [:status :needs-you])))
              (is (empty? (work/gates :brian))))))))))

(deftest a-change-waiting-in-the-landing-queue-is-no-stall
  ;; The Land queued the change, and the core starts its steps by itself: with nothing running and
  ;; nothing owed it is waiting its turn, so the board neither calls it stalled nor offers Wake.
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                        {:command :create-workstream :identity {:project :brian :created-at "t"}
                         :binding {:qa nil :landing :push-main}}
                        {:command :give-grant :grant :merge :by "person" :position 7}])
      (with-redefs [pipeline/of (constantly {:at :land-granted :next {:stage :land :mode :working-copy}})
                    nido.coordinator.reading.pipeline/activated? (constantly true)]
        (let [row  #(first (work/list-workstreams :brian))
              seen #(select-keys (:status (row)) [:stalled :needs-you])]
          (is (= :waiting (get-in (core-state c ws-id) [:queued-landing :step])))
          (is (nil? (d/activity (core-state c ws-id))) "the core does nothing on it")
          (is (= {:stalled false :needs-you false} (seen)))
          (is (not (contains? (row) :rebase-held-back)))
          (with-redefs [d/rebase-held-back (fn [_ now] (when (pos? now) {:unit "u" :since 1 :words "a shell"}))]
            (is (= "a shell" (get-in (row) [:rebase-held-back :words])) "the row carries a rebase somebody holds back")
            (is (= {:since-at (str (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli 1) (java.time.ZoneId/systemDefault)))
                    :today    (str (java.time.LocalDate/now))}
                   (select-keys (:rebase-held-back (row)) [:since-at :today]))
                "since when and today by the host's clock, so what draws it reads none")
            (is (= "a shell" (get-in (work/workstream :brian ws-id) [:rebase-held-back :words])) "and so does its detail"))
          (is (empty? (work/gates :brian)) "no card, so no Wake")
          (testing "one the queue cannot move on is a stall still"
            (with-redefs [nido.core.landing/moves-on? (constantly false)]
              (is (= {:stalled true :needs-you true} (seen)))
              (is (= [[:system-error [:wake]]] (map (juxt :needs #(map :id (:actions %))) (work/gates :brian)))))))))))

(deftest a-closed-record-s-row-carries-its-change-while-it-is-queued
  ;; A landing closes the work record before it tells the core it ended, so for a moment, or until
  ;; the next attempt where the core could not be told, a finished row's change is still queued.
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                        {:command :create-workstream :identity {:project :brian :created-at "t"}
                         :binding {:qa nil :landing :push-main}}
                        {:command :give-grant :grant :merge :by "person" :position 7}])
      (doseq [[outcome stage] [[:done :done] [:dismissed :dismissed]]]
        (workstream/close! :brian ws-id outcome)
        (let [row    (with-redefs [replica/project (fn [_ _] {:states @(:states c)})]
                       (first (work/list-workstreams :brian)))
              queued (:queued-landing (core-state c ws-id))]
          (is (= stage (:stage row)))
          (is (= :waiting (:step queued)))
          (is (= (assoc queued :position 1 :of 1) (:queued-landing row))))))))

(deftest a-candidate-whose-land-the-core-holds-is-the-seat-s-move
  ;; The grant placed the candidate :land-granted; who owes it and whether it is landing are read
  ;; off that placed position, never the release candidate status read before placing it.
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                        {:command :give-grant :grant :merge :by "person"}])
      (with-redefs [pipeline/of (constantly {:at :release-candidate :next {:stage :land :mode :release}})
                    nido.coordinator.reading.pipeline/activated? (constantly true)]
        (let [row (first (work/list-workstreams :brian))]
          (is (= :land-granted (get-in row [:position :at])))
          (is (= :agent (get-in row [:status :owed-by])))
          (is (not (:needs-you row)))
          (is (nil? (get-in row [:status :needs])))
          (is (empty? (work/gates :brian))))))))

(deftest a-ledger-owed-move-is-carded-with-its-ask-and-actions
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (with-redefs [pipeline/of (constantly {:at :blocked :next {:stage :answer-blocker :mode :human}})
                    nido.coordinator.reading.pipeline/activated? (constantly true)]
        (let [g (first (work/gates :brian))]
          (is (= :ask (:needs g)))
          (is (= :answer-blocker (:owes g)))
          (is (string? (get-in g [:ask :question])) "it carries the Ask built for the owed move")
          (is (seq (:actions g)) "and the actions that answer it"))))))

(deftest a-slice-keeps-a-card-of-its-own
  (is (= [{:ws-id "s"}]
         (#'work/inbox-gates :brian [[{:ws-id "s" :origin :slice} {:ws-id "s"}] [{:ws-id "d" :origin :drain} nil]]))
      "a slice's card is its own, never folded into its drain's"))

(deftest the-pane-s-gate-follows-the-records-not-the-held-card
  ;; [pane-gate-from-the-core]: a held row still carrying a landing card its records no longer
  ;; owe puts that card on Needs you until it catches up, and never on the pane.
  (with-ws
    (fn [_ ws-id]
      (with-redefs [work/held-ledger-gates (fn [_ asked] (when-not (asked ws-id) [{:ws-id ws-id :needs :landing}]))]
        (is (= [ws-id] (map :ws-id (:gates (work/read-gates)))) "Needs you lists the held card")
        (is (nil? (work/gate :brian ws-id))
            "the pane's card is computed from the records, which owe nothing")))))

(deftest a-ledger-blocker-s-answer-is-recorded-on-the-ledger
  (with-ws
    (fn [_ ws-id]
      (workstream/append-entry! :brian ws-id {:kind :blocker}
                                (pr-str {:format :blocker :summary "stuck" :needs "Which way?" :after "it resumes"
                                         :options [{:label "Left" :summary "go left"} {:label "Right" :summary "go right"}]}))
      (let [n (pipeline/owed-blocker :brian ws-id)]
        (is (= {:decision :option-stale} (work/resolve-gate! :brian ws-id :option-b (inc n)))
            "a letter naming another record answers nothing")
        (is (= {:decision :answered-unresumed} (work/resolve-gate! :brian ws-id :option-b n)))
        (is (= [{:blocker-seq n :summary "Right"}]
               (map #(select-keys % [:blocker-seq :summary]) (workstream/entries-of :brian ws-id :blocker-answered))))
        (is (nil? (pipeline/owed-blocker :brian ws-id)) "and the blocker is owed no longer")))))

(deftest a-ledger-card-s-click-answers-its-blocker-whatever-the-core-asks-since
  (with-ws
    (fn [c ws-id]
      (workstream/append-entry! :brian ws-id {:kind :blocker}
                                (pr-str {:format :blocker :summary "stuck" :needs "Which way?" :after "it resumes"
                                         :options [{:label "Left" :summary "go left"} {:label "Right" :summary "go right"}]}))
      (let [n (pipeline/owed-blocker :brian ws-id)]
        ;; The core opens a question after the ledger card was drawn.
        (fake-core/seed! c :brian ws-id fake-core/asking)
        (is (= {:decision :answered-unresumed} (work/resolve-gate! :brian ws-id :option-a n)))
        (is (= :open (get-in (core-state c ws-id) [:operator-asks "a1" :status]))
            "the core's question, which the card never showed, is left unanswered")
        (is (nil? (pipeline/owed-blocker :brian ws-id)) "and the blocker the card showed is answered")))))

(deftest a-core-card-s-click-acts-only-on-the-ask-it-names
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id fake-core/asking)
      (is (= :answered (:decision (work/resolve-gate! :brian ws-id :option-a {:ask "a1"}))))
      (is (= {:decision :option-stale} (work/resolve-gate! :brian ws-id :option-a {:ask "a1"}))
          "a second click on an ask already answered is refused, never redirected")
      (is (= {:decision :option-stale} (work/resolve-gate! :brian ws-id :reply {:ask "gone" :text "hi"}))))))

(deftest a-several-question-answer-hands-on-the-grants-it-chose-and-no-landing
  (with-ws
    (fn [c ws-id]
      (workstream/append-entry! :brian ws-id {:kind :blocker}
                                (pr-str {:format :blocker :summary "stuck" :after "it resumes"
                                         :questions [{:id "q1" :question "Amend the goal?"
                                                      :options [{:label "Amend" :summary "now" :grants [:intent]}
                                                                {:label "Hold" :summary "later"}]}
                                                     {:id "q2" :question "Anything else?"}]}))
      (let [n       (pipeline/owed-blocker :brian ws-id)
            stored  @#'work/chosen-options]
        ;; As a question written while an option could grant the landing still reads.
        (with-redefs [work/chosen-options (fn [& args] (map #(update % :grants conj :merge) (apply stored args)))]
          (is (= {:decision :answered-unresumed}
                 (work/resolve-gate! :brian ws-id :answer-questions
                                     {:seq n :answers [{:letter (first nido.coordinator.report/option-letters)} {}]}))))
        (is (contains? (:grants (core-state c ws-id)) :intent) "the option chosen on the card grants what it offered")
        (is (not (contains? (:grants (core-state c ws-id)) :merge)) "but answering lands nothing")))))

(deftest a-drain-s-owed-moves-are-carded-with-their-acts
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (doseq [[at owed act] [[:recipe-proposed :approve-recipe :approve-recipe]
                             [:drain-exhausted :close-drain :close-drain]]]
        (with-redefs [pipeline/of (constantly {:at at :next {:stage owed :mode :human}})
                      nido.coordinator.reading.pipeline/activated? (constantly true)]
          (let [row (first (work/list-workstreams :brian))
                g   (first (work/gates :brian))]
            (is (not= :landing (get-in row [:status :needs])) (str at " is no landing"))
            (is (= :ask (:needs g)))
            (is (= [act] (map :id (:actions g))) (str at " offers the act that makes its move"))))))))

(deftest a-drain-whose-claim-nobody-lands-reads-stalled
  ;; [unlanded-claim-is-no-ask]
  (with-ws
    (fn [c ws-id]
      (let [standing (atom :missing)
            seen     #(let [row (first (work/list-workstreams :brian)) g (first (work/gates :brian))]
                        [(get-in row [:status :needs]) (boolean (get-in row [:status :stalled])) (mapv :id (:actions g))])]
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
        (with-redefs [pipeline/of (constantly {:at :claim-proposed :placed-by 1 :next {:stage :approve-claim :mode :human}})
                      nido.coordinator.lane.drain/claim-landing (fn [& _] {:standing @standing})]
          (doseq [s [:missing :unread]]
            (reset! standing s)
            (is (= [:system-error true [:wake]] (seen)) (str s ", with nothing at work on it")))
          (reset! standing :landed)
          (is (= [:ask false [:approve-claim]] (seen)) "on main, it is the person's to decide")
          (reset! standing :missing)
          (fake-core/seed! c :brian ws-id
                           [{:command :start-job :job "u1" :unit "u" :spec {:executor :fake :instructions "i"}}])
          (is (= [nil false []] (seen)) "while a turn runs, something is bringing it there"))))))

(defn- as-slice-at
  "Call `f` with the workstream read as a drain slice placed at `at` on the slice recipe — the
   pipeline's own fold, so who owes it is read off the next move the slice recipe names."
  [at f]
  (with-redefs [nido.coordinator.record.drain/slice?          (constantly true)
                nido.coordinator.reading.standing/slice?      (constantly true)
                nido.coordinator.record.drain/slice-position  (constantly at)
                nido.coordinator.record.drain/slice-placement (constantly {:position at})]
    (f)))

(deftest a-ready-slice-needs-you-as-a-landing-not-a-stall
  ;; ws-20261127-ab26f0 on clutch brian: its review and QA passed, its drain had not cleared it, its
  ;; unit was open and idle. It read stalled and was carded Wake, which woke a conductor that cannot
  ;; clear it. Ready, a slice is the person's to land, through its drain.
  (doseq [at [:slice-reviewed :slice-cleared]]
    (with-ws
      (fn [c ws-id]
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
        (as-slice-at at
          (fn []
            (let [row (first (work/list-workstreams :brian))
                  gs  (work/gates :brian)]
              (testing (str at ": owed by the person as a landing, never stalled")
                (is (= {:owed-by :person :stalled false :needs-you true :needs :landing}
                       (select-keys (:status row) [:owed-by :stalled :needs-you :needs]))))
              (testing (str at ": carded once, offering Land slice through its drain and no Wake")
                (is (= [[ws-id :landing [:land-slice]]]
                       (map (juxt :ws-id :needs #(mapv :id (:actions %))) gs)))
                (is (nil? (:ask (first gs))) "no question is invented"))
              (testing (str at ": the stall reading cards nothing for it")
                (is (empty? (#'work/stall-gates :brian #{}))))
              (testing (str at ": the plain Land grants nothing on a slice")
                (is (= {:decision :nothing-to-land} (work/core-resolve! :brian ws-id :land nil)))
                (is (not (contains? (:grants (core-state c ws-id)) :merge)))))))))))

(deftest a-ready-slice-whose-recipe-was-taken-off-needs-nobody
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (workstream/append-entry! :brian ws-id {:kind :deactivated} (pr-str {:format :deactivated :by :person}))
      (as-slice-at :slice-reviewed
        (fn []
          (let [row (first (work/list-workstreams :brian))]
            (is (= {:owed-by :nobody :stalled false :needs-you false}
                   (select-keys (:status row) [:owed-by :stalled :needs-you])))
            (is (empty? (work/gates :brian)))))))))

(deftest a-slice-whose-held-grant-failed-is-placed-by-its-drain-not-by-the-grant
  ;; [positions-owed-by-mode]: record-drain's `slice-position` places a slice whose :merge grant the
  ;; core still holds — :slice-landing while its landing is under way, its owner's position once that
  ;; landing failed. The grant's presence alone never re-places it :land-granted: a failed supervised
  ;; landing (or an autonomous one whose three requests are spent) is the person's Land, on the gate
  ;; inbox as on the drain's page, never a Wake.
  (doseq [at [:slice-reviewed :slice-cleared]]
    (with-ws
      (fn [c ws-id]
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                          {:command :give-grant :grant :merge :by "person"}])
        (as-slice-at at
          (fn []
            (let [row (first (work/list-workstreams :brian))]
              (is (= at (get-in row [:position :at])) (str at " stays where its drain places it"))
              (is (= {:owed-by :person :needs :landing}
                     (select-keys (:status row) [:owed-by :needs])))
              (is (= [[ws-id :landing [:land-slice]]]
                     (map (juxt :ws-id :needs #(mapv :id (:actions %))) (work/gates :brian)))
                  "Land slice, the drain page's Land, and no Wake"))))))))

(deftest a-landing-under-way-or-a-drain-pass-move-is-no-stall
  ;; [positions-owed-by-mode]: a slice whose landing is under way, a cleared slice nido's drain pass
  ;; lands on an autonomous drain, and an exhausted autonomous drain nido's pass closes are no
  ;; person's move. Idle in the core, each rests on a deliberate wait — the landing's outcome, or
  ;; the drain pass — so none reads stalled, raises a gate or reaches Needs you.
  (doseq [[at place] [[:slice-landing #(as-slice-at :slice-landing %)]
                      [:slice-autonomous #(as-slice-at :slice-autonomous %)]
                      [:drain-closing #(with-redefs [nido.coordinator.record.drain/drain?          (constantly true)
                                                     nido.coordinator.record.drain/drain-placement (constantly {:position :drain-closing})
                                                     nido.coordinator.record.drain/slices         (constantly [])]
                                         (%))]]]
    (with-ws
      (fn [c ws-id]
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
        (place
         (fn []
           (let [row (first (work/list-workstreams :brian))]
             (is (= at (get-in row [:position :at])))
             (is (= {:stalled false :needs-you false}
                    (select-keys (:status row) [:stalled :needs-you]))
                 (str at " is no stall and needs nobody"))
             (is (empty? (work/gates :brian)) (str at " is on no gate"))
             (is (empty? (#'work/stall-gates :brian #{}))))))))))

(deftest a-slice-whose-own-work-is-idle-still-stalls
  (doseq [at [:slice-started :implementing :slice-implemented]]
    (with-ws
      (fn [c ws-id]
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
        (as-slice-at at
          (fn []
            (let [row (first (work/list-workstreams :brian))]
              (is (get-in row [:status :stalled]) (str at " stalls"))
              (is (= :system-error (get-in row [:status :needs])))
              (is (= [[:system-error [:wake]]]
                     (map (juxt :needs #(mapv :id (:actions %))) (work/gates :brian)))))))))))

(deftest a-held-slice-is-a-stall-candidate-as-status-reads-its-activation
  (let [cand? #(#'work/stall-candidate? {:state {:ledger % :units {}}})]
    (is (cand? [{:kind :slice}]) "a slice the core holds idle, with no open unit left")
    (is (not (cand? [{:kind :slice} {:kind :deactivated}])) "unless a person took the recipe off it")
    (is (not (cand? [{:kind :scratch}])) "a workstream never activated is no candidate")
    (is (cand? [{:kind :scratch} {:kind :activated}]))))

(deftest dropping-a-workstream-cancels-a-job-still-waiting-to-start
  (let [waiting [{:command :open-unit :unit "u" :project "brian" :goal "g"}
                 {:command :record-provision-outcome :unit "u" :attempt "up" :want :up :outcome :done :cwd "/w"}
                 {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"} :now 100}]]
    (testing "a job never admitted has done nothing to lose: it is cancelled and the workstream closes"
      (with-ws
        (fn [c ws-id]
          (fake-core/seed! c :brian ws-id (conj waiting {:command :starve-job :job "t" :now 110}))
          (is (= {:decision :dropped} (work/core-resolve! :brian ws-id :drop nil)))
          (let [s (core-state c ws-id)]
            (is (:closed? s))
            (is (= :cancelled (get-in s [:jobs "t" :status])))))))
    (testing "a job that began is left running, and the refusal says why"
      (with-ws
        (fn [c ws-id]
          (fake-core/seed! c :brian ws-id (conj waiting {:command :admit-job :job "t" :now 110}))
          (is (= {:decision :core-refused :because "unit-has-active-job"} (work/core-resolve! :brian ws-id :drop nil)))
          (let [s (core-state c ws-id)]
            (is (not (:closed? s)))
            (is (= :running (get-in s [:jobs "t" :status])))))))
    (testing "so is one that began after the drop read it and before it was cancelled"
      (with-ws
        (fn [c ws-id]
          (fake-core/seed! c :brian ws-id (conj waiting {:command :starve-job :job "t" :now 110}))
          (let [act!  wcore/act!
                raced (fn [p w command & [opts]]
                        (when (= :hold-unit (:command command))
                          (act! p w {:command :admit-job :job "t" :now 120} {}))
                        (act! p w command (or opts {})))]
            (is (= {:decision :core-refused :because "unit-has-active-job"}
                   (with-redefs [wcore/act! raced] (work/core-resolve! :brian ws-id :drop nil)))))
          (let [s (core-state c ws-id)]
            (is (not (:closed? s)))
            (is (= :running (get-in s [:jobs "t" :status])))))))))

(deftest retry-hands-back-the-failed-start-the-card-describes
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       (vec (concat
                             (for [u ["a" "b"]
                                   c [{:command :open-unit :unit u :project "brian" :goal "g"}
                                      {:command :record-provision-outcome :unit u :attempt (str "p-" u) :want :up
                                       :outcome :failed :detail {:message (str "unit " u " would not start")}}]]
                               c)
                             [{:command :hold-unit :unit "a"}])))
      (is (= :retried (:decision (work/core-resolve! :brian ws-id :retry-start nil))))
      (is (= :failed (get-in (core-state c ws-id) [:units "a" :session :status])) "the held unit is left as it is")
      (is (= :none (get-in (core-state c ws-id) [:units "b" :session :status])) "the unheld one is retried"))))

(deftest a-session-that-failed-to-start-needs-you-as-a-system-error
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g"}
                        {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :failed
                         :detail {:message "pg would not start"}}])
      (testing "while the conductor is owed its failure, the core decides: nobody needs the person"
        (is (not (:needs-you (first (work/list-workstreams :brian))))))
      (let [heard (vec (keys (:inbox (core-state c ws-id))))]
        (fake-core/seed! c :brian ws-id
                         [{:command :start-job :job "c1" :unit nil :hears heard
                           :spec {:executor :fake :instructions "i"}}
                          {:command :record-outcome :job "c1" :attempt 1 :outcome :completed}]))
      (let [row (first (work/list-workstreams :brian))
            g   (first (work/gates :brian))]
        (testing "the conductor left it: a failure only the person clears, not a stall"
          (is (= :system-error (get-in row [:status :needs])))
          (is (= :person (get-in row [:status :owed-by])))
          (is (not (get-in row [:status :stalled]))))
        (testing "carded as a system error offering Retry, which hands the start back to the core"
          (is (= :system-error (:needs g)))
          (is (= [:retry-start] (map :id (:actions g))))
          (is (re-find #"pg would not start" (:note g)))
          (is (not (re-find #"held on a nido defect" (:note g))) "nothing holds it")
          (let [sname (nido.core.provision/session-name {:unit "u" :cwd nil})]
            (with-redefs [nido.coordinator.source.start-failures/kept-index
                          (constantly [{:kind :start-failure :id "F1" :project "brian" :session sname}])
                          nido.coordinator.source.start-failures/recoveries-in-core
                          (constantly [{:entries {:session-phoned-home [{:failures ["F1"] :release "r1"}]}}])
                          nido.coordinator.source.start-failures/running-release (constantly "r1")]
              (let [g (first (work/gates :brian))]
                (is (re-find #"held on a nido defect" (:note g))
                    "a failure held on a phoned-home defect is said on the card")
                (is (= [:retry-start] (map :id (:actions g))) "and Retry is still offered"))))
          (is (= :retried (:decision (work/core-resolve! :brian ws-id :retry-start nil))))
          (is (= :none (get-in (core-state c ws-id) [:units "u" :session :status]))))))))

(deftest a-claim-with-the-core-idle-runs-nothing
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (with-redefs [nido.coordinator.record.activity/read-live (fn [& _] {:kind :design-round :run-id "r1"})]
        (let [row (first (work/list-workstreams :brian))]
          (is (nil? (:doing row)))
          (is (false? (get-in row [:status :live])))
          (is (true? (get-in row [:status :stalled]))
              "a review the core did not start is no turn: the unit is left unmoved"))))))

(deftest a-ledger-owing-the-person-parks-nothing-the-core-does-not-ask
  (with-ws
    (fn [_ _]
      (let [status pipeline/status]
        (with-redefs [pipeline/status (fn [& args] (assoc (apply status args) :owed-by :person))]
          (let [row (first (work/list-workstreams :brian))]
            (is (false? (:needs-you row)))
            (is (not= :parked-at-gate (:engagement row)))))))))

(deftest a-feed-message-moves-the-workstream-it-names-or-its-loop-claimed
  (let [moved #'wcore/changed-workstream]
    (is (= "p/a" (moved {:ws "p/a" :pos 1 :state {}})))
    (is (= "p/a" (moved {:ws "loop:p/run-1" :pos 2 :state {:loop {:ws "p/a"}}}))
        "a loop's message moves the workstream the loop claimed")
    (is (nil? (moved {:ws "work:p/review-queue-1" :pos 3 :state {}})) "a run is no workstream")))

(deftest the-core-working-a-stage-runs-on-its-stage-row
  (with-ws
    (fn [c ws-id]
      (workstream/append-entry! :brian ws-id {:kind :intent}
                                (pr-str {:format :intent :goal "g" :done-when ["d"]}))
      (let [pane  #(work/workstream :brian ws-id)
            stage (fn [p s] (first (filter #(= s (:stage %)) (get-in p [:arc :stages]))))]
        (fake-core/seed! c :brian ws-id
                         [{:command :open-unit :unit "u" :project "brian" :goal "g"}])
        (let [p (pane)]
          (is (= :design (get-in p [:position :stage])) "an intent stated owes the design")
          (is (= {:source :core :activity :starting :unit "u"} (:doing p)))
          (is (= :running (:now (stage p :design))) "a session starting for it: the design is under way")
          (is (= "Status — Intent stated" (ui-state/status-heading (:position p) (:doing p)))
              "the heading keeps the position; the running stage row says what runs"))
        (fake-core/seed! c :brian ws-id
                         [{:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :done :cwd "/w"}])
        (fake-core/seed! c :brian ws-id
                         [{:command :start-job :job "c" :unit nil :spec {:executor :fake :instructions "i"}}
                          {:command :record-outcome :job "c" :attempt 1 :outcome :asked
                           :call {:id "k" :question "q?"}}
                          {:command :raise-operator-ask :ask "a" :binds #{"c"}
                           :content {:question "q?" :explored "x" :options [{:option "y" :consequence "That is what happens."} {:option "n" :consequence "That is what happens."}] :recommendation "y"}}])
        (let [p (pane)]
          (is (= :awaiting (:now (stage p :design))) "an ask the core holds: the stage waits on you")
          (is (nil? (:doing p))))))))

(deftest a-list-refresh-keeps-its-rows-while-the-core-is-down
  (with-ws
    (fn [_c ws-id]
      (work/hold! {:sweep? false})
      (try
        (work/refresh-list! :brian)
        (let [before (work/list-workstreams :brian)]
          ;; what nido.core.client throws when the socket is gone, from the read that reaches the
          ;; core — tests run an in-process core, which never touches the socket
          (with-redefs-fn {#'work/refresh-project
                           (fn [& _] (throw (ex-info "the core daemon is not running"
                                                   {:core :unreachable :socket "/x"})))}
            #(is (nil? (work/refresh-list! :brian)) "a core restarting is not a failure of the refresh"))
          (is (= (map :ws-id before) (map :ws-id (work/list-workstreams :brian)))
              "the rows held before the core went away are still held")
          (is (some #{ws-id} (map :ws-id before)))
          (with-redefs-fn {#'work/refresh-project (fn [& _] (throw (ex-info "other" {:core :refused})))}
            #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"other" (work/refresh-list! :brian))
                 "anything else still throws")))
        (finally (work/release!))))))

(deftest a-held-slice-row-follows-its-drains-mode
  ;; [positions-owed-by-mode]: a slice is placed by its drain's ledger as well as its own — the
  ;; drain's mode among it — so a held slice row is recomputed when its drain's ledger moves, though
  ;; nothing of the slice's own did. Returned to supervised, a cleared slice nido was to land is the
  ;; person's Land again.
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (let [d (nido.test.drain-claim/claimed! :brian (nido.coordinator.record.drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))]
        (nido.coordinator.record.drain/approve-recipe!
         :brian d (nido.coordinator.record.drain/propose-recipe!
                   :brian d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders []
                                                  :counter {:command "bb countdown"}}}))
        (nido.coordinator.record.drain/grant-autonomy! :brian d)
        (with-redefs [nido.coordinator.record.drain/slice?          (fn [w] (= ws-id (:id w)))
                      nido.coordinator.reading.standing/slice?      (fn [l] (= ws-id (:id l)))
                      nido.coordinator.record.drain/drain-of        (fn [w] (when (= ws-id (:id w)) d))
                      nido.coordinator.record.drain/slice-placement
                      (fn [p _] {:position (if (= :autonomous (:mode (nido.coordinator.record.drain/autonomy (workstream/read-ws p d))))
                                             :slice-autonomous
                                             :slice-cleared)})]
          (work/hold! {:sweep? false})
          (try
            (work/refresh-list! :brian)
            (is (= :slice-autonomous (:at (:position (first (filter #(= ws-id (:ws-id %)) (work/list-workstreams :brian)))))))
            (is (empty? (filter #(= ws-id (:ws-id %)) (work/gates :brian))) "nido's to land: no gate")
            (nido.coordinator.record.drain/revoke-autonomy! :brian d)
            (work/refresh-list! :brian)
            (is (= :slice-cleared (:at (:position (first (filter #(= ws-id (:ws-id %)) (work/list-workstreams :brian))))))
                "the held row is recomputed when its drain's mode changes")
            (is (= [[:landing [:land-slice]]]
                   (map (juxt :needs #(mapv :id (:actions %))) (filter #(= ws-id (:ws-id %)) (work/gates :brian))))
                "the person's Land is carded again")
            (finally (work/release!))))))))

(deftest a-closed-workstream-whose-run-is-stuck-stays-on-the-board
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                        {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}
                        {:command :record-stuck :job "t" :attempt 1 :reason :settled}])
      (swap! (:states c) update (wcore/ws-key :brian ws-id) assoc :closed? true)
      (let [row (first (work/list-workstreams :brian))]
        (is (= :in-progress (:stage row)) "in a band the board draws, not :done")
        (is (get-in row [:status :stuck]))
        (is (= [ws-id] (map :ws-id (get (work/grouped :brian) :in-progress)))))
      (testing "and once its exit is recorded it settles"
        (fake-core/seed! c :brian ws-id [{:command :record-outcome :job "t" :attempt 1 :outcome :completed}])
        (is (= :done (:stage (first (work/list-workstreams :brian)))))))))

(deftest a-reaction-waits-only-on-the-asks-that-hold-its-unit
  (let [st (fn [ask] {:units {"u1" {:id "u1" :status :open} "u2" {:id "u2" :status :open}}
                      :jobs {"t1" {:id "t1" :unit "u1" :status :failed}}
                      :operator-asks {"a" (merge {:id "a" :status :open :binds #{}} ask)}})
        reading #(with-redefs [nido.coordinator.work.core/state (fn [_ _] (st %))]
                   (nido.coordinator.work/reaction-reading :brian {:kind :unit :ws-id "w" :unit "u1" :turn "t1"}))]
    (is (:idle? (reading {:concerns "u2"})) "an ask about another unit holds nothing of this one")
    (is (not (:idle? (reading {:concerns "u1"}))) "an ask about it holds it")
    (is (not (:idle? (reading {:concerns nil}))) "an ask naming no unit holds the whole workstream")))

(deftest under-a-write-key-a-command-the-core-gave-no-answer-is-thrown-uncounted
  (with-ws
    (fn [_c ws-id]
      (let [refused (atom 0)
            store   {:refusals (constantly 0) :refused! (fn [_] (swap! refused inc))}]
        (with-redefs [wcore/request!       (let [r wcore/request!]
                                             (fn [req] (if (= :command (:op req)) {:error :boom} (r req))))
                      core-client/request! (let [r core-client/request!]
                                             (fn [req] (if (= :command (:op req)) {:error :boom} (r req))))]
          (is (thrown? clojure.lang.ExceptionInfo
                       (workstream/with-write-key "lane/x/ev-1" store
                         #(wcore/act! :brian ws-id {:command :close-workstream})))
              "no answer is no outcome to retire on")
          (is (= 0 @refused) "and is not counted as a refusal: the same key is asked again")
          (is (thrown? clojure.lang.ExceptionInfo
                       (workstream/with-write-key "lane/x/ev-1" store
                         #(workstream/append-entry! :brian ws-id {:kind :stage-set}
                                                    (pr-str {:format :stage-set :stage :incoming :by :nido})))))
          (is (= 0 @refused) "nor is an append the core gave no answer"))))))

(defn- choices-store
  "An applied store for one write key that keeps the choices made under it, and refuses nothing."
  []
  (let [choices (atom {})]
    {:refusals (constantly 0) :refused! (fn [_])
     :choice   (fn [target kind] (get @choices [target kind]))
     :choose!  (fn [target kind ids] (swap! choices assoc [target kind] (vec ids)))}))

(deftest a-promote-made-again-opens-the-unit-its-interrupted-dispatch-chose
  (with-ws
    (fn [c ws-id]
      (let [store (choices-store)
            asked (atom [])
            act!  wcore/act!
            again #(workstream/with-write-key "lane/x/ev-1" store
                     (fn [] (work/core-resolve! :brian ws-id :promote nil)))]
        (with-redefs [wcore/act! (fn [project ws command & more]
                                   (swap! asked conj (:unit command))
                                   (apply act! project ws command more)
                                   (throw (ex-info "cut off once the unit was opened" {})))]
          (is (thrown? Exception (again)))
          (is (thrown? Exception (again))))
        (is (= #{ws-id} (set @asked))
            "made again it asks for the unit it chose, though that unit now counts among the workstream's")
        (is (= #{ws-id} (set (keys (:units (core-state c ws-id))))) "so one start opens one unit")))))

(deftest a-retry-or-a-wake-made-again-acts-on-what-its-interrupted-dispatch-chose
  (testing "Retry hands back the start it chose, though another has failed before it is made again"
    (with-ws
      (fn [c ws-id]
        (let [store  (choices-store)
              again  #(workstream/with-write-key "lane/x/ev-1" store
                        (fn [] (work/core-resolve! :brian ws-id :retry-start nil)))
              failed (fn [u] [{:command :open-unit :unit u :project "brian" :goal "g"}
                              {:command :record-provision-outcome :unit u :attempt (str "p-" u) :want :up
                               :outcome :failed :detail {:message "no"}}])]
          (fake-core/seed! c :brian ws-id (failed "b"))
          (with-redefs [wcore/act! (fn [& _] (throw (ex-info "cut off" {})))]
            (is (thrown? Exception (again))))
          (fake-core/seed! c :brian ws-id (failed "a"))
          (is (= :retried (:decision (again))))
          (is (= :none (get-in (core-state c ws-id) [:units "b" :session :status])))
          (is (= :failed (get-in (core-state c ws-id) [:units "a" :session :status])))))))
  (testing "Wake that chose no stop wakes the conductor, though a stop is asked since"
    (with-ws
      (fn [_ ws-id]
        (let [store (choices-store)
              sent  (atom [])
              stop  {:id "s1" :status :open}
              asks  (atom {})]
          (with-redefs [wcore/state           (fn [& _] {:operator-asks @asks})
                        d/machine-ask?        (constantly true)
                        wcore/act!            (fn [_ _ command & _] (swap! sent conj (:command command)) {:events []})]
            (let [again #(workstream/with-write-key "lane/x/ev-2" store
                           (fn [] (work/core-resolve! :brian ws-id :wake nil)))]
              (again)
              (reset! asks {"s1" stop})
              (again)
              (is (= [:wake-conductor :wake-conductor] @sent)))))))))

(deftest the-person-marks-a-finding-done
  ;; [the-person-marks-a-finding-done]
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (work/activate! :brian ws-id nil)
      (let [round    (workstream/append-entry! :brian ws-id {:kind :findings}
                                               (pr-str {:format :findings :round 2
                                                        :items [{:id "f1" :severity :blocker :summary "Save fails"}
                                                                {:id "f2" :severity :tweak :summary "The date wraps"}]}))
            resolved #(count (filter (fn [e] (= :findings-resolved (:kind e))) (:entries (workstream/read-ws :brian ws-id))))
            owed     #(mapv :id (get-in (work/workstream :brian ws-id) [:findings :items]))
            told     #(filter (fn [t] (clojure.string/includes? t "marked finding"))
                              (map str (tree-seq coll? seq (core-state c ws-id))))]
        (is (= ["f1" "f2"] (owed)))
        (is (:refused (work/finding-done! :brian ws-id (dec round) "f1" nil)) "not the newest round")
        (is (:refused (work/finding-done! :brian ws-id round "f9" nil)) "no such finding")
        (is (zero? (resolved)) "a refusal records nothing")
        (is (= {:open #{"f2"}} (work/finding-done! :brian ws-id round "f1" " #812 ")))
        (is (= ["f2"] (owed)))
        (is (= "#812" (:by (workstream/latest-entry :brian ws-id :findings-resolved))))
        (is (some #(clojure.string/includes? % "f1 of round 2 done; 1 left open") (told)) "its conductor is told")
        (is (:refused (work/finding-done! :brian ws-id round "f1" nil)) "done already")
        (is (= {:open #{}} (work/finding-done! :brian ws-id round "f2" "")))
        (is (= "the person, from the dashboard" (:by (workstream/latest-entry :brian ws-id :findings-resolved))))
        (is (nil? (:findings (work/workstream :brian ws-id))) "nothing is left to mark")))))

(deftest a-finding-of-a-round-numbered-again-is-told-too
  ;; [the-person-marks-a-finding-done]
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (work/activate! :brian ws-id nil)
      (let [seq-now #(:seq (last (:entries (workstream/read-ws :brian ws-id))))
            round!  #(workstream/append-entry! :brian ws-id {:kind :findings}
                                               (pr-str {:format :findings :round 1
                                                        :items [{:id "f1" :severity :blocker :summary "Save fails"}]}))
            told    #(count (filter (fn [n] (re-find #"/done/f1$" n)) (:notices (core-state c ws-id))))
            first-round (round!)]
        (is (= {:open #{}} (work/finding-done! :brian ws-id first-round "f1" nil)))
        (is (= 1 (told)))
        (workstream/append-stamped! :brian ws-id {:format :tension :by {:as :seat :seat "agg" :session "s"} :to :conductor
                                                  :about ["agg"] :statement "two secrets"})
        (workstream/append-stamped! :brian ws-id {:format :recut :by {:as :person} :ids ["agg"] :why "split it"
                                                  :tensions [{:seq (seq-now)}]})
        (old-records/writes-old-records
         #(old-records/open-generation! :brian ws-id {:format :generation :recut {:seq (seq-now)} :words "go"
                                                      :ids ["agg"] :base-rev "abc"}))
        (let [again (round!)]
          (is (:refused (work/finding-done! :brian ws-id first-round "f1" nil))
              "a page drawn for the earlier generation's round 1 marks nothing in this one")
          (is (= #{"f1"} (standing/open-findings :brian ws-id)))
          (is (= {:open #{}} (work/finding-done! :brian ws-id again "f1" nil)))
          (is (= 2 (told)) "the new generation's round 1 is another round"))))))

(deftest a-finding-is-marked-only-on-the-ledger-it-was-checked-against
  ;; [the-person-marks-a-finding-done]
  (let [item     {:id "f1" :severity :blocker :summary "Save fails"}
        findings #(pr-str {:format :findings :round % :items [item]})]
    (doseq [[why kind content open] [["a newer round is filed meanwhile" :findings (findings 2) #{"f1"}]
                                     ["another writer resolves it meanwhile" :findings-resolved
                                      (pr-str {:format :findings-resolved :round 1 :items ["f1"] :by "#1"}) #{}]
                                     ["an unrelated entry lands meanwhile" :note "a note" nil]]]
      (testing why
        (with-ws
          (fn [_ ws-id]
            (let [round     (workstream/append-entry! :brian ws-id {:kind :findings} (findings 1))
                  append-at workstream/append-entry-at!
                  raced     (atom false)
                  answer    (with-redefs [workstream/append-entry-at!
                                          (fn [& args]
                                            (when (compare-and-set! raced false true)
                                              (workstream/append-entry! :brian ws-id {:kind kind} content))
                                            (apply append-at args))]
                              (work/finding-done! :brian ws-id round "f1" "#2"))
                  by        (map :by (workstream/entries-of :brian ws-id :findings-resolved))]
              (is @raced)
              (if open
                (do (is (:refused answer))
                    (is (= open (standing/open-findings :brian ws-id)))
                    (is (not-any? #{"#2"} by) "a refusal records nothing"))
                (do (is (= {:open #{}} answer))
                    (is (= ["#2"] by)))))))))))

(deftest a-recorded-finding-is-never-answered-as-refused
  ;; [the-person-marks-a-finding-done]
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (work/activate! :brian ws-id nil)
      (let [round  (workstream/append-entry! :brian ws-id {:kind :findings}
                                             (pr-str {:format :findings :round 1 :between-phases 3
                                                      :items [{:id "f1" :severity :blocker :summary "Save fails"}]}))
            answer (with-redefs [workstream/close! (fn [& _] (throw (ex-info "no core" {})))]
                     (work/finding-done! :brian ws-id round "f1" nil))]
        (is (= #{} (:open answer)))
        (is (clojure.string/includes? (str (:unsettled answer)) "no core"))
        (is (not (contains? answer :refused)))
        (is (some #(clojure.string/includes? (str %) "f1 of round 1 done")
                  (tree-seq coll? seq (core-state c ws-id))) "the conductor of the workstream left open is told")
        (let [settled (atom nil)]
          (with-redefs [workstream/close! (fn [& args] (reset! settled (vec args)))]
            (findings/resolve! :brian ws-id ["f1"] "again"))
          (is (= [:brian ws-id :between-phases 3] @settled) "resolving it again settles the workstream"))))))

(deftest a-round-numbered-again-reaches-the-conductor-too
  ;; [a-findings-round-reaches-the-conductor]
  (with-ws
    (fn [c ws-id]
      (fake-core/seed! c :brian ws-id
                       [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (work/activate! :brian ws-id nil)
      (let [seq-now #(:seq (last (:entries (workstream/read-ws :brian ws-id))))
            file!   #(do (workstream/close! :brian ws-id :done)
                         (:round (work/file-findings! :brian ws-id {:items [{:summary "Save fails" :severity :blocker}]})))
            told    #(count (filter (fn [n] (re-find #"^findings/entry-\d+$" n)) (:notices (core-state c ws-id))))]
        (is (= 1 (file!)))
        (is (= 1 (told)))
        (workstream/append-stamped! :brian ws-id {:format :tension :by {:as :seat :seat "agg" :session "s"} :to :conductor
                                                  :about ["agg"] :statement "two secrets"})
        (workstream/append-stamped! :brian ws-id {:format :recut :by {:as :person} :ids ["agg"] :why "split it"
                                                  :tensions [{:seq (seq-now)}]})
        (old-records/writes-old-records
         #(old-records/open-generation! :brian ws-id {:format :generation :recut {:seq (seq-now)} :words "go"
                                                      :ids ["agg"] :base-rev "abc"}))
        (is (= 1 (file!)) "a new generation numbers its rounds from 1")
        (is (= 2 (told)) "and its round 1 is told as well")))))

(deftest a-finding-done-says-when-its-conductor-was-not-told
  ;; [the-person-marks-a-finding-done]
  (doseq [[why failures untold] [["no answer once" 1 nil]
                                 ["no answer at all" 9 "timeout"]
                                 ["an unreachable core" :throw "no core"]]]
    (testing why
      (with-ws
        (fn [c ws-id]
          (fake-core/seed! c :brian ws-id
                           [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
          (work/activate! :brian ws-id nil)
          (let [round (workstream/append-entry! :brian ws-id {:kind :findings}
                                                (pr-str {:format :findings :round 1
                                                         :items [{:id "f1" :severity :blocker :summary "Save fails"}]}))
                act!  wcore/act!
                asked (atom [])]
            (with-redefs [wcore/act! (fn [p w command & [opts]]
                                       (if (= :post-notice (:command command))
                                         (let [n (count (swap! asked conj (:key opts)))]
                                           (cond (= :throw failures) (throw (ex-info "no core" {}))
                                                 (<= n failures)     {:error "timeout"}
                                                 :else               (act! p w command (or opts {}))))
                                         (act! p w command (or opts {}))))]
              (is (= (cond-> {:open #{}} untold (assoc :untold untold))
                     (work/finding-done! :brian ws-id round "f1" nil))))
            (is (= 1 (count (distinct @asked))) "asked again under the one key")
            (is (some? (workstream/latest-entry :brian ws-id :findings-resolved)) "recorded either way")))))))
