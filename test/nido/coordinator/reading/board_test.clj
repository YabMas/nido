(ns nido.coordinator.reading.board-test
  "The board row read over inputs built here as plain values — the ledger from each entry's own text,
   beside what the core and the other readings answer — is the row the work plane holds for that
   workstream; and a settled row asks for nothing that costs a read of its own."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.board :as board]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.view.activity :as act]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.core.answers :as answers]
   [nido.core.landing :as landing]
   [nido.core.replica :as replica]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.drain-claim]
   [nido.test.fake-core :as fake-core]))

(defn- with-core
  "Call `(f core)` in a home of its own, holding project :brian and a fake core."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {:brian {:directory (str tmp)}})]
        (cstate/ensure-dirs!)
        (fake-core/with-fake-core f))
      (finally (fs/delete-tree tmp)))))

(defn- append! [id kind entry]
  (ws/append-entry! :brian id {:kind kind} (if (string? entry) entry (pr-str entry))))

(def ^:private failed-start
  "A unit whose session failed to start, which the core's conductor heard and left."
  [{:command :open-unit :unit "u" :project "brian" :goal "g"}
   {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :failed
    :detail {:message "pg would not start"}}])

(def ^:private open-unit
  {:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"})

(def ^:private queued-land
  "A unit whose change the person's Land put in the landing queue."
  [open-unit
   {:command :create-workstream :identity {:project :brian :created-at "t"}
    :binding {:qa nil :landing :push-main}}
   {:command :give-grant :grant :merge :by "person" :position 7}])

(def ^:private blocker
  {:format :blocker :summary "stuck" :needs "what now?" :after "the round resumes"})

(def ^:private cases
  "What is made of a fresh workstream `id`, with core `c`, for each kind of row, and the :needs of the
   card it owes, if any."
  {"nothing yet"           [nil (fn [_ _])]
   "a one-off"             [nil (fn [_ id] (append! id :scratch {:format :scratch}))]
   "a blocker unanswered"  [:ask (fn [_ id] (ws/activate! :brian id "s") (append! id :blocker blocker)
                                   (append! id :note "# Meanwhile\nsomething"))]
   "the core asking"       [:ask (fn [c id] (fake-core/seed! c :brian id fake-core/asking))]
   "a failed start"        [:system-error
                            (fn [c id]
                              (fake-core/seed! c :brian id failed-start)
                              (let [heard (vec (keys (:inbox (get @(:states c) (str "brian/" id)))))]
                                (fake-core/seed! c :brian id
                                                 [{:command :start-job :job "c1" :unit nil :hears heard
                                                   :spec {:executor :fake :instructions "i"}}
                                                  {:command :record-outcome :job "c1" :attempt 1 :outcome :completed}])))]
   "a stall"               [:system-error
                            (fn [c id] (append! id :scratch {:format :scratch})
                              (fake-core/seed! c :brian id [open-unit]))]
   "a turn running"        [nil (fn [c id]
                                  (fake-core/seed! c :brian id
                                                   [open-unit
                                                    {:command :start-job :job "u1" :unit "u"
                                                     :spec {:executor :fake :instructions "i"}}]))]
   "a queued change"       [nil (fn [c id] (append! id :scratch {:format :scratch})
                                  (fake-core/seed! c :brian id queued-land))]
   "one queued, closed"    [nil (fn [c id] (fake-core/seed! c :brian id queued-land)
                                  (ws/close! :brian id :done))]
   "done"                  [nil (fn [_ id] (ws/close! :brian id :done))]
   "dismissed"             [nil (fn [_ id] (ws/close! :brian id :dismissed))]})

(defn- read-by-text
  "The reader of `w`'s entries, each parsed from its own text, nil when it does not read."
  [w]
  (fn [n]
    (let [{:keys [kind seq at]} (some #(when (= n (:seq %)) %) (:entries w))]
      (try (some-> (ws/entry-text w seq) edn/read-string (->> (report/parse-event kind))
                   (assoc :seq seq :at at))
           (catch Throwable _ nil)))))

(defn- plain-inputs
  "Every input of workstream `id`'s row as a plain value, each read from what owns it."
  [id]
  (let [w  (ws/read-ws :brian id)
        cw (wcore/held-ws :brian id)]
    {:project     :brian
     :record      w
     :ledger      (ledger/with-text (ledger/read-by :brian id (vec (:entries w)) (read-by-text w))
                    #(ws/entry-text w %))
     :sessions    (ws/sessions :brian id)
     :core        (some-> cw :state answers/of)
     :status      (pipeline/status :brian id)
     :standing-of #(standing/of-design :brian id %)
     :open-slice? false
     :claim       (act/observe :brian id)
     :queued      (some-> (get-in cw [:state :queued-landing]) (assoc :position 1 :of 1))
     :held-start? false}))

(deftest the-row-read-over-plain-values-is-the-one-the-work-plane-holds
  (with-core
    (fn [c]
      (doseq [[what [needs make!]] cases]
        (testing what
          (let [id   (:id (ws/create! :brian {:external-refs []}))
                _    (make! c id)
                ;; the queue is read over this workstream's stream alone: each case queues its own
                held (with-redefs [replica/project (fn [_ _] {:states (select-keys @(:states c) [(str "brian/" id)])})]
                       (#'work/compute-entry :brian id))
                pure (board/entry (plain-inputs id))]
            (is (= (select-keys held [:row :settled? :gate :wind])
                   (dissoc pure :finished?)))
            (is (= needs (get-in pure [:gate :needs])))
            (is (= (:at-rest? held) (or (:settled? pure) (:finished? pure))))
            (testing "and so is the card made of that row alone"
              (is (= (:gate pure) (when (:gate pure) (#'work/row-gate :brian (:row held))))))))))))

(deftest a-refused-landing-no-land-is-held-for-is-the-persons-once-its-review-passed
  (with-core
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs []}))
            in     (plain-inputs id)
            words  "land REFUSED · the copy conflicts with origin's main"
            ;; one refusal, as the pipeline places it: nido's to clear, were a Land held for it
            of     (fn [passed? grants]
                     (board/entry
                      (-> in
                          (assoc :status {:activated? true :owed-by :agent
                                          :position {:at :landing-refused :stage :land
                                                     :next {:stage :clear-refusal :mode :working-copy}
                                                     :refusal {:seq 3 :words words :in-a-row 1
                                                               :row [{:seq 3 :words words}]
                                                               :review-passed? passed?}}})
                          ;; the conductor at work, so that a move nothing makes is no stall here
                          (assoc-in [:core :activity] {:kind :deciding})
                          (assoc-in [:core :state :grants] grants))))
            placed #(select-keys (get-in % [:row :position]) [:at :next])
            offers #(into #{} (map :id) (get-in % [:gate :actions]))]
        (testing "its review passed: the person's move, and Land is offered"
          (let [e (of true {})]
            (is (= {:at :landing-refused :next {:stage :land :mode :release}} (placed e)))
            (is (= :person (get-in e [:row :status :owed-by])))
            (is (= :landing (get-in e [:gate :needs])))
            (is (contains? (offers e) :land))
            (is (str/includes? (get-in e [:gate :note]) words) "the card quotes the refusal")))
        (testing "its review not passed: the implementation review is owed, and no card offers Land"
          (let [e (of false {})]
            (is (= {:at :landing-refused :next {:stage :review-implementation :mode :mechanical}} (placed e)))
            (is (= :implementation (get-in e [:row :position :stage])))
            (is (= :machine (get-in e [:row :status :owed-by])))
            (is (nil? (:gate e)))))
        (testing "a Land already held: the refusal stays nido's to clear, whatever the review"
          (doseq [passed? [true false]
                  :let [e (of passed? {:merge {:by "person" :occurrence 1}})]]
            (is (= {:at :landing-refused :next {:stage :clear-refusal :mode :working-copy}} (placed e)))
            (is (nil? (:gate e)))))))))

(deftest a-settled-row-forces-none-of-what-costs-a-read
  (with-core
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs []}))
            never  (fn [k] (delay (throw (ex-info (str k " was forced") {:input k}))))
            costly [:status :open-slice? :claim :queued :held-start?]
            in     #(-> (merge (plain-inputs id) (into {} (map (juxt identity never)) costly))
                        (assoc :standing-of (fn [_] (throw (ex-info "a standing was asked" {})))))]
        (is (thrown-with-msg? Exception #"status was forced" (board/entry (in)))
            "an open row asks for its status, so the delays here do tell")
        (ws/close! :brian id :done)
        (let [e (board/entry (in))]
          (is (:settled? e))
          (is (:finished? e))
          (is (= :done (get-in e [:row :stage])))
          (is (= {:ws-id id :project "brian" :stage :winding-down :outcome :done}
                 (select-keys (:wind e) [:ws-id :project :stage :outcome]))))))))

(deftest what-a-close-withdraws-is-not-heard-beside-an-establish-proposal
  (with-core
    (fn [_]
      (let [id      (establish/start-establish! :brian "readers go through the door")
            asked   {:activity {:kind :asking} :position {:at :core-asking}
                     :questions [{:id "ask-1" :kind :question :question "Which way?" :status :open}]}
            failed  {:failure :start-failed :failed-start {:id "u"}}
            settled {:state {:closed? true}}
            never   (delay (throw (ex-info "the settled answers were asked for" {})))
            card    (fn [core core-settled]
                      (-> (board/entry (assoc (plain-inputs id) :core core :core-settled core-settled))
                          :gate (select-keys [:needs :owes :core-ask])))]
        (establish/propose-outcome! :brian id {:outcome    :established
                                               :pattern    "every reader goes through the door"
                                               :edge-cases ["a reader inside the door"]
                                               :leverages  {:own-landing? true :commits []}
                                               :counter    {:command "bb countdown"}})
        (testing "open, what the core says comes first"
          (is (= "ask-1" (:core-ask (card asked never))))
          (is (= {:needs :system-error :owes :retry-start :core-ask nil} (card failed never))))
        (append! id :merged {:format :merged :commit "abcdef1234" :url "u" :title "t"})
        (ws/close! :brian id :done)
        (testing "closed for good, the proposal is what needs the person"
          (is (= {:needs :ask :owes :decide-establish :core-ask nil}
                 (card asked (delay settled)) (card failed (delay settled)))))
        (testing "a failed start is not the person's while the core is at work"
          (is (map? (card (assoc failed :activity {:kind :deciding}) never))))))))

(deftest a-change-the-landing-queue-moves-on-is-waited-on
  (let [waits (fn [moves-on? facts] (:waits-on (board/observation {:core {:moves-on? moves-on?
                                                                          :state {:watches {"w" {:id "w" :why "y" :lapses-at 1}}}}}
                                                                  false :in-progress facts)))]
    (is (= :landing-under-way (waits true nil)) "whatever its position, and before an open watch")
    (is (= :watch (waits false nil)))
    (is (= :landing-under-way (waits false {:position {:at :slice-landing}})) "as a slice's landing is")))

(deftest a-row-carries-its-queued-change-while-the-core-holds-one
  (with-core
    (fn [c]
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            read #(get-in (board/entry (plain-inputs id)) [:row :queued-landing])]
        (is (nil? (read)))
        (fake-core/seed! c :brian id queued-land)
        (is (= {:step :waiting :position 1 :of 1} (select-keys (read) [:step :position :of])))
        (ws/close! :brian id :done)
        (is (= :waiting (:step (read))) "a record closed by hand while its change is still queued")))))

(deftest a-drain-waits-on-its-open-slice-alone
  (let [waits #(:waits-on (board/observation {:core nil :open-slice? %} false :drained nil))]
    (is (= :open-slice (waits true)))
    (is (= :open-slice (waits (delay true))) "a delay is read as what it holds")
    (is (nil? (waits false)))))

(deftest a-claim-stands-on-main-as-it-was-last-noted-and-otherwise-was-not-looked-for
  (let [noted {:design 3 :standing :landed :commits ["c"] :generics [{:says "s" :held-by "h"}] :main "m" :looked-at 1}]
    (is (= (dissoc noted :design :looked-at) (board/claim-on-main noted 3)))
    (is (= {:standing :not-looked} (board/claim-on-main nil 3) (board/claim-on-main noted 5) (board/claim-on-main noted 1))
        "what was noted of another design says nothing of this one")))

(deftest a-claim-not-looked-for-yet-rests-on-that-look
  (let [waits (fn [standing state] (:waits-on (board/observation {:core {:state state}} false :drained
                                                                 {:position {:at :claim-proposed :claim-landing {:standing standing}}})))]
    (is (= :main-look (waits :not-looked {})))
    (is (= [nil nil] [(waits :missing {}) (waits :unread {})]) "one that was looked for rests on nothing")
    (is (= :watch (waits :not-looked {:watches {"w" {:id "w" :why "y" :lapses-at 1}}})))))

(deftest a-card-carries-the-record-and-the-pane-what-the-record-points-at
  ;; The rounds of a review are its loop's; the card shows none of them, so its report is the entry.
  (with-core
    (fn [_]
      (let [id (:id (ws/create! :brian {:external-refs []}))]
        (ws/activate! :brian id "s")
        (append! id :blocker blocker)
        (with-redefs [records/entry-loop-id (constantly "r1")
                      records/sealed-report (constantly {:rounds [:one]})
                      ;; the newest record, read as though it were a review's report
                      ledger/cited          (fn [_ n] {:format :review-report :seq n})]
          (is (= {:format :review-report :seq 2} (:report (#'work/row-gate :brian (:row (#'work/compute-entry :brian id))))))
          (is (= {:rounds [:one]} (:detail (work/latest-report :brian id)))))))))

(deftest a-ledger-handed-no-words-says-so
  (let [l (ledger/handed :p "w" [{:seq 1 :kind :note :ext "md"}] {})]
    (is (thrown-with-msg? Exception #"did not hand it" (board/entry->report l {:seq 1 :kind :note :ext "md"})))
    (is (= {:format :markdown :kind :note :seq 1 :at nil :title "T" :markdown "# T"}
           (board/entry->report (ledger/with-text l {1 "# T"}) {:seq 1 :kind :note :ext "md"})))
    (testing "a typed entry that does not parse is its words, saying which it is"
      (is (= {:kind :no-such :reason :unknown-kind}
             (:degraded (board/entry->report (-> (ledger/read-by :p "w" [{:seq 1 :kind :no-such :ext "edn"}] (constantly nil))
                                                 (ledger/with-text {1 "{}"}))
                                             {:seq 1 :kind :no-such :ext "edn"})))))))

(deftest a-claim-waiting-on-the-person-is-placed-by-what-main-holds-of-it
  ;; [unlanded-claim-is-no-ask]
  (let [position {:at :claim-proposed :placed-by 3 :next {:stage :approve-claim :mode :human}}
        placed   (fn [standing] (board/place-claim (fn [design] {:standing standing :design design}) position))]
    (testing "one main does not state yet, or that could not be read, is not the person's to approve"
      (is (= {:stage :land-claim :mode :authoring} (:next (placed :missing))))
      (is (= {:stage :land-claim :mode :mechanical} (:next (placed :unread)) (:next (placed :not-looked)))))
    (testing "one main states, once or more than once, or that nido holds, is"
      (doseq [standing [:landed :several :held]]
        (is (= (:next position) (:next (placed standing))) (name standing))
        (is (= {:standing standing :design 3} (:claim-landing (placed standing))) "asked of the design that placed it")))
    (testing "any other position, and one no answer was handed in for, is as it was"
      (is (= {:at :draining} (board/place-claim (fn [_] (throw (ex-info "asked" {}))) {:at :draining})))
      (is (= position (board/place-claim nil position)))
      (is (nil? (board/place-claim nil nil))))))
