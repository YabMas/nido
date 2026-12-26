(ns nido.coordinator.lane.unsettled-landing-test
  "[landing-held-by-the-one-rule], for a workstream that is no drain's slice: what is raised on it after its
   Land was pressed stops the landing just before it hands over or pushes anything, in words, and the
   landing goes on under the same Land once that has settled."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.lane.landing :as landing]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.qa-test :as qt]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work.core :as wcore]
   [nido.core.buffer :as buffer]
   [nido.core.client :as client]
   [nido.platform.project :as project]
   [nido.review.cwd :as rcwd]
   [nido.session.change :as change]
   [nido.test.old-records :as old-records]
   [nido.test.reviews :as reviews]
   [tasks.nido-envision :as envision]
   [tasks.nido-land :as land]
   [tasks.nido-owed :as owed]
   [tasks.nido-workstream :as task]))

(use-fixtures :each old-records/writes-old-records)

(def ^:private passing [["open" :pass] ["check" :pass]])

(def ^:private raised
  "What may be raised on a candidate its Land was pressed for, by where it places it: [what the refusal
   names, (fn [add! plan]) raising it, (fn [id add! plan raised]) settling it]."
  {:qa-failed     [#"QA failed"
                   (fn [add! q] (add! :qa-walk (qt/walk q [["open" :pass] ["check" :fail]])))
                   (fn [_ add! q _] (add! :qa-walk (qt/walk q passing)))]
   :findings-open [#"findings are open"
                   (fn [add! _] (add! :findings {:format :findings :round 1 :items [{:id "f1" :summary "off" :severity :tweak}]}))
                   (fn [id add! q _]
                     (findings/resolve! :brian id ["f1"] "abcdef1")
                     (when (seq (ws/entries-of :brian id :pr-opened)) ; the pull request takes the repair, as it is directed to
                       (add! :pr-opened {:format :pr-opened :design {:seq 4} :url "https://github.com/o/r/pull/1" :title "t"}))
                     (reviews/review! :brian id :converged)
                     (add! :qa-walk (qt/walk q passing)))]
   :blocked       [#"question"
                   (fn [add! _] (add! :blocker {:format :blocker :summary "s" :after "a" :needs "Which one?"}))
                   (fn [_ add! _ n] (add! :blocker-answered {:format :blocker-answered :blocker-seq n :summary "the first"}))]})

(defn- pressed-candidate!
  "A release candidate under landing `l` whose Land the person pressed: [id add! plan]. `activated?`
   whether nido's recipe runs on it."
  [l activated?]
  (let [[id add!] (qt/ledger)
        d (qt/designed! add!)
        _ (when activated? (add! :activated {:format :activated :by :nido}))]
    (add! :implementation-completed {:format :implementation-completed :design {:seq d} :summary "done" :artifacts []})
    (when (= :pr-auto l)
      (add! :pr-opened {:format :pr-opened :design {:seq d} :url "https://github.com/o/r/pull/1" :title "t"})
      (ws/add-ref! :brian id {:adapter :github :id "o/r#1"}))
    (reviews/review! :brian id :converged)
    (let [q (add! :qa-plan (qt/product-plan d))]
      (add! :qa-walk (qt/walk q passing))
      (is (= :release-candidate (:at (pipeline/of :brian id))))
      (wcore/act! :brian id {:command :give-grant :grant :merge :by "person"})
      [id add! q])))

(defn- pr-land!
  "What the landing verb run for `id` answers, or the words it refuses in; `calls` counts what it handed over."
  [id calls]
  (with-redefs [rcwd/project+ws-from-cwd (constantly [:brian id])
                ws/turn-ws               (constantly nil)
                landing/on-its-way       (constantly nil)
                landing/land!            (fn [& _] (swap! calls inc) {:status :ok :via :auto :pr "o/r#1"})
                envision/review-first!   (constantly nil)
                change/arc-tip           (constantly "abc")]
    (try (:status (task/pr-land* {})) (catch clojure.lang.ExceptionInfo e (ex-message e)))))

(defn- last-look
  "How the landing check's last look before the push ends the attempt for `id`, or nil when it passes.
   The design stands, so only what is unsettled can refuse."
  [id]
  (let [real standing/of-design]
    (with-redefs-fn {#'land/owner-of      (constantly [:brian id])
                     #'standing/of-design (fn [& args] (assoc (apply real args) :cleared? true))}
      #(#'land/ledger-check "/wt"))))

(defn- granted? [id] (contains? (:grants (wcore/state :brian id)) :merge))

(defn- conductor-told [id]
  (let [state (wcore/state :brian id)]
    (buffer/brief (client/ws-key :brian id) state [] (assoc (owed/owed :brian id) :project :brian :ws-id id))))

(defn- landing-on [l f]
  (qt/with-tmp
    (fn [_]
      (with-redefs [project/qa (constantly :browser) project/landing (constantly l)] (f)))))

(deftest what-is-raised-after-the-press-stops-the-landing-and-it-goes-on-once-settled
  ;; [landing-held-by-the-one-rule]
  (doseq [l [:push-main :pr-auto], [at [words raise! settle!]] raised]
    (testing (str l " " at)
      (landing-on l
        (fn []
          (let [[id add! q] (pressed-candidate! l true)
                n     (raise! add! q)
                calls (atom 0)]
            (is (= at (:at (pipeline/of :brian id))))
            (let [{:keys [outcome cause] :as look} (last-look id)]
              (is (= [:needs-work :check-refused] [outcome cause]) "the change needs work, and was not interrupted")
              (is (re-find words (str (:words look))) "in its own words"))
            (is (re-find words (str (pr-land! id calls))))
            (is (zero? @calls) "nothing was handed over")
            (is (re-find words (str (:words (last (ws/entries-of :brian id :landing))))) "the refusal is recorded")
            (is (granted? id) "the person's press stands")
            (is (re-find #"Owed" (conductor-told id)))
            (settle! id add! q n)
            (testing "settled"
              (is (= [:landing-refused :clear-refusal] ((juxt :at (comp :stage :next)) (pipeline/of :brian id))))
              (is (re-find #"nido workstream:pr:land` again" (conductor-told id)) "its unit is directed to land again")
              (is (re-find #"Their Land still stands" (conductor-told id)) "with no second press")
              (is (nil? (last-look id)))
              (is (= :ok (pr-land! id calls)))
              (is (= 1 @calls)))))))))

(deftest a-question-only-the-core-holds-stops-the-landing-until-it-is-answered
  ;; [landing-held-by-the-one-rule]: a ticket settled in Notion closes nothing, so one is held there too
  (doseq [settled? [false true]]
   (landing-on :push-main
    (fn []
      (let [[id add!] (pressed-candidate! :push-main true)
            cmd! #(client/command! (client/ws-key :brian id) %1 %2)]
        (when settled?
          (add! :notion-status {:format :notion-status :page-id "abc" :status "Review" :by :poller})
          (is (= :shipped (:at (pipeline/of :brian id)))))
        (is (nil? (last-look id)))
        (cmd! "turn" {:command :start-job :job "q1" :unit nil :spec {:executor :fake :instructions "i"}})
        (cmd! "asked" {:command :record-outcome :job "q1" :attempt 1 :outcome :asked :call {:id "call-1" :question "Which one?"}})
        (is (:events (cmd! "asks" {:command :raise-operator-ask :ask "a1" :binds #{"q1"} :content {:question "Which one?"}})))
        (is (re-find #"a question on it waits" (str (:words (last-look id)))))
        (cmd! "answers" {:command :answer-operator-ask :ask "a1" :answer "the first" :by :person})
        (is (nil? (last-look id)))
        (is (granted? id) "under the same press"))))))

(deftest a-workstream-nidos-recipe-does-not-run-on-owes-none-of-it
  ;; [landing-held-by-the-one-rule]: a session landing by hand records nothing, which is not unsettled
  (doseq [l [:push-main :pr-auto]]
    (landing-on l
      (fn []
        (let [[id add! q] (pressed-candidate! l false)
              calls (atom 0)]
          ((second (raised :qa-failed)) add! q)
          (is (nil? (pipeline/landing-held :brian id)))
          (is (nil? (last-look id)))
          (is (= :ok (pr-land! id calls))))
        (let [[bare] (qt/ledger)]
          (is (nil? (pipeline/landing-held :brian bare)) "one with nothing recorded at all"))
        (is (nil? (with-redefs-fn {#'land/owner-of (constantly nil)} #(#'land/ledger-check "/wt")))
            "and a change of no workstream")))))

(deftest an-activated-workstream-that-never-reached-a-candidate-does-not-land
  (landing-on :push-main
    (fn []
      (let [[id add!] (qt/ledger)]
        (qt/designed! add!)
        (add! :activated {:format :activated :by :nido})
        (is (str/includes? (:message (pipeline/landing-held :brian id)) "its review has not passed"))))))

(deftest a-ticket-settled-in-notion-settles-nothing-of-the-landing
  ;; [unsettled-is-the-one-landing-rule]
  (doseq [[at [words raise!]] raised :when (not= :blocked at)]
    (landing-on :push-main
      (fn []
        (let [[id add! q] (pressed-candidate! :push-main true)]
          (add! :notion-status {:format :notion-status :page-id "abc" :status "Review" :by :poller})
          (is (= :shipped (:at (pipeline/of :brian id))))
          (is (nil? (last-look id)) "its review and its QA passed")
          (raise! add! q)
          (is (= :shipped (:at (pipeline/of :brian id))))
          (is (re-find words (str (:words (last-look id)))) (str at)))))))

(deftest a-landing-stopped-over-a-ticket-settled-in-notion-is-told-and-goes-on
  ;; [a-landing-held-over-a-settled-ticket-is-told]
  (doseq [status ["Review" "Done"], [at [words raise! settle!]] raised :when (not= :blocked at)]
    (testing (str status " " at)
      (landing-on :push-main
        (fn []
          (let [[id add! q] (pressed-candidate! :push-main true)
                calls (atom 0)
                _     (add! :notion-status {:format :notion-status :page-id "abc" :status status :by :poller})
                n     (raise! add! q)]
            (is (re-find words (str (pr-land! id calls))))
            (is (zero? @calls))
            (let [told (conductor-told id)]
              (is (re-find (if (= :qa-failed at) #"at qa-failed" #"at findings-open") told) "its conductor is told what holds it")
              (is (re-find #"settled in Notion" told))
              (is (not (re-find #"Owed: nothing" told))))
            (settle! id add! q n)
            (is (= :shipped (:at (pipeline/of :brian id))) "the ticket still settled")
            (is (re-find #"nido workstream:pr:land` again" (conductor-told id)) "then told to land")
            (is (granted? id))
            (is (= :ok (pr-land! id calls)) "with no second press")
            (is (= 1 @calls))))))))

(deftest a-review-owed-again-over-a-settled-ticket-is-told-before-the-landing
  ;; [a-landing-held-over-a-settled-ticket-is-told]: no QA holds it, so its records leave it :published
  (qt/with-tmp
    (fn [_]
      (with-redefs [project/qa (constantly nil) project/landing (constantly :push-main)]
        (let [[id add!] (qt/ledger)
              d      (qt/designed! add!)
              built! #(add! :implementation-completed {:format :implementation-completed :design {:seq d} :summary "done" :artifacts []})]
          (add! :activated {:format :activated :by :nido})
          (built!)
          (reviews/review! :brian id :converged)
          (wcore/act! :brian id {:command :give-grant :grant :merge :by "person"})
          (add! :notion-status {:format :notion-status :page-id "abc" :status "Review" :by :poller})
          (built!)
          (is (= [:shipped :published] ((juxt :at (comp :at :beneath)) (pipeline/of :brian id))))
          (is (re-find #"review has not passed" (str (:message (pipeline/landing-held :brian id)))))
          (let [told (conductor-told id)]
            (is (re-find #"Owed now: the implementation review, then the landing the person granted" told))
            (is (re-find #"(?s)nido review:loop.*nido workstream:pr:land" (subs told (str/index-of told "Owed now:")))
                "the review first")
            (is (re-find #"settled in Notion" told))))))))

(deftest what-the-review-left-the-person-is-asked-before-the-granted-landing-goes-on
  ;; [what-a-review-leaves-the-person-reaches-them]
  (landing-on :push-main
    (fn []
      (let [[id add!] (pressed-candidate! :push-main true)]
        (add! :review {:format :fabric-review :status :person :base "abc" :rounds 1 :at-stake [] :live [] :unaccounted []
                       :agent [] :fixer [] :person ["canvas.x/holds"] :judged 0 :dropped 0
                       :design {:seq (:seq (last (filter #(= :design (:kind %)) (:entries (ws/read-ws :brian id)))))}})
        (is (= [:published ["canvas.x/holds"]] ((juxt :at :review-asks) (pipeline/of :brian id))))
        (let [told (conductor-told id)
              owed (subs told (str/index-of told "Owed now:"))]
          (is (re-find #"(?s)canvas\.x/holds.*Ask the person first.*nido design:accept.*nido review:loop" owed))
          (is (not (re-find #"nido workstream:pr:land" owed))))
        (reviews/review! :brian id :converged)
        (is (nil? (last-look id)))
        (is (granted? id) "under the same press")))))

(defn- left-to-the-person!
  "A review of candidate `id` recorded that ended owing the person one assumption alone."
  [id add!]
  (add! :review {:format :fabric-review :status :person :base "abc" :rounds 1 :at-stake [] :live [] :unaccounted []
                 :agent [] :fixer [] :person ["canvas.x/holds"] :judged 0 :dropped 0
                 :design {:seq (:seq (last (filter #(= :design (:kind %)) (:entries (ws/read-ws :brian id)))))}}))

(defn- put-to-the-person? [told]
  (let [owed (subs told (str/index-of told "Owed now:"))]
    (and (re-find #"(?s)canvas\.x/holds.*Ask the person first.*accept it and one to reject it.*only on their word.*nido design:accept.*only once they answered runs.*nido review:loop" owed)
         (not (re-find #"nido workstream:pr:land" told)))))

(deftest what-the-review-left-the-person-is-asked-at-a-refused-landing-too
  ;; [what-a-review-leaves-the-person-reaches-them]: the landing verb's own review can end so, and that refusal is recorded
  (doseq [granted [true false], refusals [1 3]]
    (testing (str "granted " granted ", refused " refusals)
      (landing-on :push-main
        (fn []
          (let [[id add!] (pressed-candidate! :push-main true)]
            (left-to-the-person! id add!)
            (dotimes [_ refusals] (add! :landing {:format :landing :step :refused :words "the review did not end clear"}))
            (is (= [:landing-refused ["canvas.x/holds"]] ((juxt :at :review-asks) (pipeline/of :brian id))))
            (let [state (cond-> (wcore/state :brian id) (not granted) (update :grants dissoc :merge))
                  told  (buffer/brief (client/ws-key :brian id) state [{:kind :landing-granted :by "person"}]
                                      (assoc (owed/owed :brian id) :project :brian :ws-id id))]
              (is (put-to-the-person? told))
              (is (str/includes? told "the review did not end clear") "the refusal still quoted"))
            (reviews/review! :brian id :converged)
            (is (nil? (:review-asks (pipeline/of :brian id))))
            (when (= [true 1] [granted refusals])
              (is (re-find #"nido workstream:pr:land` again" (conductor-told id)) "passed, the refusal is cleared"))))))))

(deftest what-the-review-left-the-person-is-named-whatever-else-waits
  ;; [what-a-review-leaves-the-person-reaches-them]: a question open, or the change in the landing queue
  (landing-on :push-main
    (fn []
      (let [[id add!] (pressed-candidate! :push-main true)
            _     (left-to-the-person! id add!)
            asked {:operator-asks {"a1" {:id "a1" :status :open :binds #{"c-1"} :content {:question "Which one?"}}}}]
        (doseq [question [{} asked]
                queued   (cons {} (for [step [:waiting :preparing :ready :landing :asks-person]]
                                    {:queued-landing {:unit "u" :step step}}))
                :let [told (buffer/brief (client/ws-key :brian id) (merge (wcore/state :brian id) question queued)
                                         [{:kind :landing-granted :by "person"}]
                                         (assoc (owed/owed :brian id) :project :brian :ws-id id))]]
          (testing (pr-str (keys question) queued)
            (is (put-to-the-person? told))
            (when (seq question)
              (is (re-find #"start nothing until you hear the answer, save a unit's rebase onto a moved main" told)))))))))

(deftest a-passed-review-with-no-pull-request-standing-is-held-by-the-pull-request
  ;; [unsettled-is-the-one-landing-rule]: a findings round restarts the trail, dropping the earlier :pr-opened
  (landing-on :pr-auto
    (fn []
      (let [[id add! q] (pressed-candidate! :pr-auto true)
            [_ raise!]  (raised :findings-open)
            held        #(:message (pipeline/landing-held :brian id))]
        (raise! add! q)
        (findings/resolve! :brian id ["f1"] "abcdef1")
        (reviews/review! :brian id :converged)
        (add! :qa-walk (qt/walk q passing))
        (is (= :reviewed (:at (pipeline/of :brian id))))
        (is (str/includes? (held) "no pull request is recorded"))
        (is (not (str/includes? (held) "has not passed")))))))

(deftest a-goal-restated-over-an-envisioned-design-is-named-not-its-passed-review
  ;; [unsettled-is-the-one-landing-rule]: such a design cites no survey, so it places the work at its goal
  (landing-on :push-main
    (fn []
      (let [[id add!] (qt/ledger)
            i (add! :intent {:format :intent :goal "g" :done-when ["d"]})
            d (add! :design {:format :design :envisioned true :intent {:seq i} :summary "one summing path"
                             :scope ["shop.totals"] :serves {"totals" [1]}
                             :argue [{:element "totals" :part 1 :premises ["one-path"] :because "it agrees with itself"}]})
            held #(:message (pipeline/landing-held :brian id))]
        (add! :design-cleared {:format :design-cleared :design {:seq d}
                               :fabric {:fukan "pin" :records 0} :claims []})
        (add! :activated {:format :activated :by :nido})
        (add! :implementation-completed {:format :implementation-completed :design {:seq d} :summary "done" :artifacts []})
        (reviews/review! :brian id :converged)
        (let [q (add! :qa-plan (qt/product-plan d))]
          (add! :qa-walk (qt/walk q passing)))
        (is (nil? (held)))
        (add! :intent {:format :intent :goal "g2" :done-when ["d"] :supersedes {:seq i :why "restated"}})
        (is (str/includes? (held) "its goal has no design"))
        (is (not (str/includes? (held) "review")))))))
