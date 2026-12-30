(ns nido.coordinator.lane.drain-test
  "lane-drain: only the drain's coordinator — its conductor turn — pulls its levers and only a
   slice's turn records a misfit; a slice is briefed from its drain's recipe and its unit opened
   only once the coordinator heard its newest wake; and a slice lands by the person's grant,
   never before what it rests on or its review."
  (:require
   [nido.test.drain-claim]
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.drain :as lane]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.lane.landing :as landing]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.qa-test :as qt]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.history :as history]
   [nido.test.units :as units]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work :as work]
   [nido.core.buffer :as buffer]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.test.phases :as phases]
   [nido.test.reviews :as reviews]
   [nido.platform.project :as project]
   [nido.session.lifecycle :as lifecycle]
   [nido.review.cwd :as rcwd]
   [nido.session.state :as sstate]
   [nido.session.change :as change]
   [tasks.nido-envision :as envision]
   [tasks.nido-land :as land]
   [tasks.nido-commit-gate :as gate]
   [tasks.nido-owed :as owed]
   [tasks.nido-workstream :as task]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  (into ["g@a" "g@a2" "g@b" "g@b2" "g@c" "g@m" "g@quiz" "g@src/a.clj" "g@x" "g@y" "g@z"]
        (map #(str "g@s-" %) (range 12))))

(def ^:private next-s
  "The next of the census's spare instances a cleared slice takes, one batch each."
  (atom 0))

(def ^:private p :brian)

(def ^:dynamic ^:private *core*
  "The fake core every test reaches through: {:states (atom {ws-id {:chat [] :inbox {}}})
   :opened (atom [[slice unit brief]]) :landed (atom [slice])} plus the lane's `core` map."
  nil)

(defn- fake-core []
  (let [states (atom {}) opened (atom []) landed (atom [])]
    {:states states :opened opened :landed landed
     :state       (fn [_ ws-id] (get @states ws-id {:chat [] :inbox {}}))
     ;; As the core decides :post-notice: an id it already holds is refused, not posted again.
     :notice!     (fn [_ ws-id k text]
                    (if (contains? (get-in @states [ws-id :notices] #{}) k)
                      {:refused {:reason :notice-exists}}
                      (do (swap! states update ws-id
                                 (fn [st] (-> (or st {:chat [] :inbox {}})
                                              (update :notices (fnil conj #{}) k)
                                              (assoc-in [:notice-texts k] text)
                                              (assoc-in [:inbox k] {:kind :notice :notice k :text text}))))
                          {:events [:notice-posted]})))
     :close!      (fn [_ ws-id & [outcome]]
                    (if (get-in @states [ws-id :closed?])
                      {:refused {:reason :workstream-closed}}
                      (do (swap! states update ws-id
                                 #(cond-> (assoc % :closed? true) outcome (assoc :closed-as outcome)))
                          {:events [:workstream-closed]})))
     :open-slice! (fn [proj slice unit brief]
                    (swap! opened conj [slice unit brief])
                    (units/open-unit! proj slice unit {:session unit}))
     ;; A grant and a spend reach the suite's in-process core, so the slice's units read them; a
     ;; key asked again is answered with what the core recorded under it.
     :grant!      (fn [proj slice by k]
                    (let [o (client/command! (client/ws-key proj slice) (or k (str (random-uuid)))
                                             {:command :give-grant :grant :merge :by by})]
                      (when (and (:events o) (= "person" by)) (swap! landed conj slice))
                      o))
     :spend!      (fn [proj slice k & [by]]
                    (client/command! (client/ws-key proj slice) (or k (str (random-uuid)))
                                     (cond-> {:command :spend-grant :grant :merge} by (assoc :by by))))}))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root          (constantly (str tmp))
                       sstate/sessions-root    (constantly (str (fs/path tmp "sessions")))
                       project/list-projects   (fn [] {"brian" {:directory "/src/brian"}})
                       lifecycle/session-coords (fn [n _] {:wt-path (str "/wt/" n) :instance-id "brian--ws"})]
           (binding [*core* (fake-core)] (f)))
         (finally (fs/delete-tree tmp)))))

(defn- in-turn
  "Run `f` as if from inside a core conductor turn on brian's workstream `ws-id` (nil: outside every
   turn) — whatever turn the suite itself runs in."
  [ws-id f]
  (with-redefs-fn {#'lane/turn-ws (fn [] (when ws-id ["brian" ws-id]))
                   #'lane/turn-unit (constantly nil)} f))

(defn- start-slice! [d plan] (#'lane/start-slice! *core* p d plan))

(def ^:private a-recipe
  {:steps ["move each call site behind the owning door"]
   :ready-gates ["bb test green"]
   :standing-orders ["run the test-suite review prompt"]
   :counter {:command "bb countdown"}})

(defn- refused [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- coordinated-drain
  "A drain with an approved recipe and a census of 4. [drain drain] — the second is the workstream
   its coordinator's turns run on."
  []
  (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "wrap-conn deleted"}))]
    (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
    (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 4 :due due-all})
    [d d]))

(defn- passed-review!
  "Slice `slice`'s review under its recipe version, passed — its recipe's ready gates judged."
  [slice]
  (reviews/review! p slice :converged))

(defn- unresolved-review!
  "Slice `slice`'s review under its recipe version, ended with findings left standing."
  [slice]
  (reviews/review! p slice :agent))

(defn- landed!
  "Slice `slice` reviewed and recorded landed."
  [slice]
  (passed-review! slice)
  (ws/append-entry! p slice {:kind :closed} (pr-str {:format :closed :outcome :done :note "landed"})))

(defn- wakes
  "The wakes posted to drain `d`, as {:id :text}: every notice the fake core holds."
  [d]
  (let [st ((:state *core*) p d)]
    (vec (for [k (sort (:notices st))] {:id k :text (get-in st [:notice-texts k])}))))

(defn- deliver-wakes!
  "Post every wake owed and let the coordinator's turn hear them."
  [d]
  (lane/wakes! p *core*)
  (swap! (:states *core*) assoc-in [d :inbox] {}))

(deftest only-the-coordinator-pulls-a-lever
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a-plan {:instances ["g@a"] :rests-on [] :census census}]
        (is (= :not-the-coordinator (refused #(in-turn nil (fn [] (lane/plan! p d a-plan))))))
        (is (= :not-the-coordinator (refused #(in-turn "ws-else" (fn [] (lane/plan! p d a-plan))))))
        (is (int? (in-turn c #(lane/plan! p d a-plan))))))))

(deftest only-the-coordinator-returns-a-slice
  ;; [only-the-drains-coordinator-returns-a-slice]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            [d2 c2] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census}) :nido)
            before (count (:entries (ws/read-ws p d)))]
        (doseq [who [nil "ws-else" s c2]]
          (is (= :not-the-coordinator (refused #(in-turn who (fn [] (lane/return! p d s "more")))))))
        (is (= :not-the-coordinator
               (try (with-redefs-fn {#'lane/turn-ws (constantly ["brian" d]) #'lane/turn-unit (constantly "u")}
                      #(lane/return! p d s "more"))
                    nil
                    (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))
            "nor a unit's turn on the drain")
        (is (= before (count (:entries (ws/read-ws p d)))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no slice of" (in-turn c2 #(lane/return! p d2 s "more")))
            "another drain's coordinator returns its own slices only")
        (is (int? (in-turn c #(lane/return! p d s "more"))))))))

(deftest a-slice-starts-once-the-coordinator-heard-its-newest-wake
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@src/a.clj"] :rests-on [] :census census}))]
        (is (lane/wake-pending? p d *core*) "the census's wake is not yet posted")
        (lane/wakes! p *core*)
        (is (= 1 (count (wakes d))))
        (is (not (str/includes? (:text (first (wakes d))) "You coordinate drain"))
            "a wake carries its event, not the coordinator brief — that is read when the turn starts")
        (is (empty? (:chat ((:state *core*) p d))) "a wake is a notice, never the person's chat")
        (lane/wakes! p *core*)
        (is (= 1 (count (wakes d))) "posted once per event")
        (is (= :wake-pending (refused #(start-slice! d plan))) "posted is not heard")
        (deliver-wakes! d)
        (let [{:keys [slice session]} (start-slice! d plan)
              [[s unit brief]] @(:opened *core*)]
          (is (= [slice session] [s unit]))
          (is (= (str slice "--slice-g1") unit))
          (is (str/includes? brief "move each call site behind the owning door") "the recipe's steps, verbatim")
          (is (str/includes? brief "bb test green") "its ready gates")
          (is (str/includes? brief "src/a.clj") "the plan it started from")
          (is (drain/slice? (ws/read-ws p slice))))))))

(deftest a-slice-closed-in-the-core-alone-frees-its-place-and-wakes-the-coordinator
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)]
        (is (nil? (ws/closure (ws/read-ws p slice))))
        (testing "a Drop closes the slice in the core alone; the next pass writes it to the ledger"
          (swap! (:states *core*) assoc-in [slice :closed?] true)
          (lane/wakes! p *core*)
          (is (= {:outcome :dropped :by :nido}
                 (select-keys (ws/closure (ws/read-ws p slice)) [:outcome :by])))
          (is (not (ws/stands-landed? p slice)) "dropped, not landed"))
        (testing "and its coordinator is woken to plan its instances again, once"
          (is (some #(= (str "wake:dropped:" slice) (:id %)) (wakes d)))
          (lane/wakes! p *core*)
          (is (= 1 (count (filter #(= :closed (:kind %)) (:entries (ws/read-ws p slice))))))
          (is (= 1 (count (filter #(= (str "wake:dropped:" slice) (:id %)) (wakes d))))))
        (testing "restored and given up again, it is a second close, woken for once of its own"
          (swap! (:states *core*) update slice dissoc :closed?)
          (ws/reopen! p slice :in-progress)
          (ws/close! p slice :dropped nil :nido)
          (lane/wakes! p *core*)
          (lane/wakes! p *core*)
          (is (= 2 (count (filter #(str/starts-with? (str (:id %)) (str "wake:dropped:" slice)) (wakes d))))))))))

(deftest a-slice-that-lands-again-after-a-reopening-wakes-the-coordinator-again
  ;; [drain-wakes-are-census-and-landings]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)
            heard  (fn [] (lane/wakes! p *core*) (lane/wakes! p *core*)
                     (count (filter #(str/starts-with? (str (:id %)) (str "wake:landed:" slice)) (wakes d))))]
        (passed-review! slice)
        (ws/close! p slice :done nil :nido)
        (is (ws/stands-landed? p slice))
        (is (= 1 (heard)))
        (ws/reopen! p slice :in-progress)
        (is (= 1 (heard)))
        (passed-review! slice)
        (ws/close! p slice :done nil :nido)
        (is (= 2 (heard)))))))

(deftest a-landing-after-a-reopening-is-told-once-though-its-close-is-recorded-later
  ;; [slice-landing-heard-by-slice-drain-hears]: a landing records its :merged, then its :closed
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)
            heard  (fn [] (lane/wakes! p *core*)
                     (count (filter #(str/starts-with? (str (:id %)) (str "wake:landed:" slice)) (wakes d))))
            merge! #(ws/append-entry! p slice {:kind :merged}
                                      (pr-str {:format :merged :commit "abcdef1" :url "u" :title "t"}))]
        (ws/close! p slice :dropped nil :nido)
        (ws/reopen! p slice :in-progress)
        (doseq [n [1 2]]
          (passed-review! slice)
          (merge!)
          (is (= n (heard)) "told at the merge")
          (ws/close! p slice :done nil :nido)
          (is (= n (heard)) "and not again at its close")
          (ws/reopen! p slice :in-progress)
          (is (= n (heard)) "nor when it is reopened"))))))

(deftest a-slice-whose-review-no-longer-passes-is-placed-where-its-recipe-has-it
  ;; [newest-walk-decides-placement]: uncleared, its QA owed
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)
            qa*    (var-get #'nido.coordinator.reading.standing/qa*)
            at     #(:at (pipeline/of p slice))
            built! #(ws/append-entry! p slice {:kind :implementation-completed}
                                      (pr-str {:format :implementation-completed :summary "s" :artifacts []}))]
        (with-redefs [nido.coordinator.reading.standing/qa* (fn [& args] (assoc (apply qa* args) :state :owed))]
          (built!)
          (unresolved-review! slice)
          (is (= :slice-implemented (at)) "no review of it has passed: its recipe places it")
          (passed-review! slice)
          (is (#{:qa-owed :qa-unplanned} (at)))
          (built!)
          (is (= :slice-implemented (at)))
          (unresolved-review! slice)
          (is (= :slice-implemented (at)) "as after its first review")
          (passed-review! slice)
          (is (#{:qa-owed :qa-unplanned} (at))))))))

(deftest a-slice-the-core-closed-as-landed-is-not-recorded-dropped
  ;; the landing closes it in the core first, and its own records follow
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)]
        (doseq [outcome [:done :between-phases]]
          (swap! (:states *core*) update slice assoc :closed? true :closed-as outcome)
          (lane/wakes! p *core*)
          (is (nil? (ws/closure (ws/read-ws p slice)))))
        (is (not-any? #(= (str "wake:dropped:" slice) (:id %)) (wakes d)))))))

(deftest a-drain-dropped-in-the-core-alone-is-acted-on-no-more
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)]
        (lane/set-mode! p d :autonomous)
        (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
        (swap! (:states *core*) assoc-in [d :closed?] true)
        (lane/wakes! p *core*)
        (is (= {:outcome :dropped :by :nido}
               (select-keys (ws/closure (ws/read-ws p d)) [:outcome :by])))
        (is (empty? (lane/advance! p *core*)) "nido neither lands its slices nor closes it as done")
        (is (= :dropped (:outcome (ws/closure (ws/read-ws p d))))))
      (testing "one whose close on its exit was cut off before its ledger is finished as done"
        (let [[d _] (coordinated-drain)]
          (lane/set-mode! p d :autonomous)
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
          (with-redefs [ws/append-entry! (let [real ws/append-entry!]
                                           (fn [pr id e c]
                                             (if (= :closed (:kind e)) (throw (ex-info "cut off" {})) (real pr id e c))))]
            (lane/advance! p *core*))
          (is (true? (:closed? ((:state *core*) p d))))
          (lane/wakes! p *core*)
          (is (nil? (ws/closure (ws/read-ws p d))))
          (lane/advance! p *core*)
          (is (= :done (:outcome (ws/closure (ws/read-ws p d))))))))))

(deftest a-drain-the-core-closed-starts-no-slice
  ;; between the core's close of a drain on its exit and its ledger's, a start fired before is refused
  ;; for good: no slice is made for a drain that is over
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)]
        (swap! (:states *core*) assoc-in [d :closed?] true)
        (is (nil? (ws/closure (ws/read-ws p d))) "its ledger does not say so yet")
        (is (= :drain-closed (refused #(start-slice! d plan))))
        (is (nil? (lane/handle-fire! *core* {:kind "start-slice" :adapter :drain :id (str d "/start/" plan)
                                             :project "brian" :drain d :plan plan}))
            "an answer: the fire is not dispatched again")
        (is (empty? (drain/slices (ws/read-ws p d))))
        (is (empty? @(:opened *core*)))))))

(deftest a-start-cut-off-before-its-unit-opened-is-refused-once-its-drain-closed
  ;; the slice was made and its unit was not: replayed after the drain closed, the start opens
  ;; nothing, and the slice is closed rather than left holding the drain's cap
  (doseq [[how close!] {"by the core"    (fn [d] (swap! (:states *core*) assoc-in [d :closed?] true))
                        "on its ledger"  (fn [d] (ws/close! p d :dropped))}]
    (testing how
      (with-tmp
        (fn []
          (let [[d c] (coordinated-drain)
                census (:seq (drain/newest-census (ws/read-ws p d)))
                plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
                fire   {:kind "start-slice" :adapter :drain :id (str d "/start/" plan)
                        :project "brian" :drain d :plan plan}]
            (deliver-wakes! d)
            (binding [*core* (assoc *core* :open-slice! (fn [& _] (throw (ex-info "core down" {}))))]
              (is (= :seat-failed (refused #(lane/handle-fire! *core* fire)))))
            (close! d)
            (is (= :drain-closed (refused #(start-slice! d plan))))
            (is (nil? (lane/handle-fire! *core* fire)) "an answer: the fire is not dispatched again")
            (is (empty? @(:opened *core*)))
            (let [[s :as slices] (drain/slices (ws/read-ws p d))]
              (is (= 1 (count slices)))
              (is (= {:outcome :dropped :by :nido}
                     (select-keys (ws/closure (ws/read-ws p (:ws-id s))) [:outcome :by])))
              (is (= [true :dropped] ((juxt :closed? :closed-as) (get @(:states *core*) (:ws-id s))))
                  "in the core as on its ledger"))))))))

(deftest a-replayed-start-leaves-a-slice-whose-unit-opened-alone
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)]
        (swap! (:states *core*) assoc-in [d :closed?] true)
        (is (= :drain-closed (refused #(start-slice! d plan))))
        (is (nil? (ws/closure (ws/read-ws p slice))))))))

(deftest a-closed-drain-owes-no-start-while-a-new-recipe-waits-for-its-census
  ;; an open plan's start waits for the census, but a closed drain gets none: owed, it would be
  ;; dispatched on every pass for good
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            fire   {:kind "start-slice" :adapter :drain :id (str d "/start/" plan) :project "brian" :drain d :plan plan}]
        (deliver-wakes! d)
        (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "widen" :recipe a-recipe}))
        (is (= :not-startable (refused #(lane/handle-fire! *core* fire))) "open, it is owed")
        (swap! (:states *core*) assoc-in [d :closed?] true)
        (is (nil? (ws/closure (ws/read-ws p d))) "its ledger does not say so yet")
        (is (nil? (lane/handle-fire! *core* fire)) "closed, it is answered")
        (is (empty? (drain/slices (ws/read-ws p d))))))))

(deftest only-a-slice-records-a-misfit
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)]
        (is (= :not-a-slice (refused #(in-turn c (fn [] (lane/misfit! p {:instance "g@a" :note "n"}))))))
        (is (= d (:drain (in-turn slice #(lane/misfit! p {:instance "g@a" :note "odd"})))))))))

(deftest a-misfit-and-a-slice-handed-back-wake-the-coordinator
  ;; Reported from clutch brian: a slice's misfit, and a slice reviewed and waiting to be cleared,
  ;; were read only when a census or a landing happened to wake the coordinator.
  (with-tmp
    (fn []
      (let [[d c]  (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)
            unit   (str slice "--slice-g1")
            jobs!  (fn [& statuses]
                     (swap! (:states *core*) assoc-in [slice :jobs]
                            (into {"c" {:id "c" :unit nil :status :completed}}
                                  (map-indexed (fn [i st] [(str "u" i) {:id (str "u" i) :unit unit :status st}])) statuses)))
            handed (fn [] (lane/wakes! p *core*)
                     (count (filter #(str/starts-with? (:id %) (str "wake:handed-back:" slice)) (wakes d))))]
        (testing "a misfit wakes it once, and no slice starts until it is heard"
          (let [n (:misfit (in-turn slice #(lane/misfit! p {:instance "g@a" :note "odd"})))
                k (str "wake:misfit:" n)]
            (is (lane/wake-pending? p d *core*))
            (lane/wakes! p *core*)
            (lane/wakes! p *core*)
            (is (= 1 (count (filter #(= k (:id %)) (wakes d)))))
            (deliver-wakes! d)
            (is (not (lane/wake-pending? p d *core*)))
            (in-turn c #(lane/answer-misfit! p d n {:as :escalated :asks "Is it due?"}))))
        (jobs! :completed)
        (is (= 0 (handed)) "not reviewed")
        (passed-review! slice)
        (jobs! :completed :running)
        (is (= 0 (handed)) "reviewed, its last gates still running")
        (jobs! :completed :completed)
        (swap! (:states *core*) assoc-in [slice :inbox "j"] {:kind :job-ended})
        (is (= 0 (handed)) "its conductor has not heard that they ended")
        (swap! (:states *core*) assoc-in [slice :inbox] {})
        (swap! (:states *core*) assoc-in [slice :operator-asks "a"] {:status :open})
        (is (= 0 (handed)) "it waits on a person")
        (swap! (:states *core*) assoc-in [slice :operator-asks] {})
        (is (= 1 (handed)))
        (is (= 1 (handed)) "once")
        (jobs! :completed :completed :running)
        (is (= 1 (handed)) "sent on to more work")
        (jobs! :completed :completed :completed)
        (is (= 2 (handed)) "and handed back again")
        (in-turn c #(lane/clear! p d slice))
        (jobs! :completed :completed :completed :completed)
        (is (= 2 (handed)) "cleared, it waits on its coordinator no more")))))

(deftest a-slice-whose-unit-failed-to-open-keeps-its-plan-consumed
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            e      (binding [*core* (assoc *core* :open-slice! (fn [& _] (throw (ex-info "the core refused" {}))))]
                     (try (start-slice! d plan) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))]
        (is (= :seat-failed (:reason e)) "the slice was made; its unit, not its plan, failed")
        (is (empty? (drain/refused-plans (ws/read-ws p d))) "a consumed plan is not recorded refused")))))

(deftest a-slice-lands-by-the-persons-grant-after-what-it-rests-on
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            b      (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))
            sb     (:slice (with-redefs [lane/jj-repo? (constantly true)
                                         lane/sh (fn [_ _] {:exit 0 :out "" :err ""})]
                             (start-slice! d b)))]
        (is (= :rests-unlanded (refused #(lane/land! *core* p sb))) "b rests on a, which has not landed")
        (is (= :not-ready (refused #(lane/land! *core* p sa)))
            "nor before its review under its recipe version passed: an override waives no ready gate")
        (passed-review! sa)
        (let [r (lane/land! *core* p sa)]
          (is (= {:slice sa :override? true :granted :granted} r)
              "a landing of an uncleared slice is the person's override, granted in the core"))
        (in-turn c #(lane/clear! p d sb))
        (landed! sa)
        (passed-review! sb)
        (is (false? (:override? (lane/land! *core* p sb))) "a cleared slice is no override")
        (is (= [sa sb] @(:landed *core*)))))))

(defn- repo-stub
  "A `sh` stub answering the repository calls a start on rested-on work makes, recording each argv."
  [calls]
  (fn [_ argv]
    (swap! calls conj argv)
    (cond (some #{"list"} argv)        {:exit 0 :out "" :err ""}
          (some #{"new"} argv)         {:exit 0 :out "" :err "Created new commit kzmerge 1234abcd (empty)"}
          (some #{"log"} argv)         {:exit 0 :out (str "commit-of-" (nth argv 5)) :err ""}
          (some #{"--quiet"} argv)     {:exit 1 :out "" :err ""}
          (some #{"rev-parse"} argv)   {:exit 0 :out (str "sha-" (last argv) "\n") :err ""}
          (some #{"merge-tree"} argv)  {:exit 0 :out "tree1\n" :err ""}
          (some #{"commit-tree"} argv) {:exit 0 :out "merged-sha\n" :err ""}
          :else                        {:exit 0 :out "" :err ""})))

(deftest a-newer-unresolved-review-withdraws-an-older-pass
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))
            done   (pr-str {:format :closed :outcome :done :by :person})]
        (passed-review! sa)
        (unresolved-review! sa)
        (is (= :not-ready (refused #(lane/land! *core* p sa))) "its newest review under the version left findings")
        (is (= :not-ready (refused #(ws/append-entry! p sa {:kind :closed} done))) "nor is its landing recorded")
        (passed-review! sa)
        (is (some? (ws/append-entry! p sa {:kind :closed} done)) "passed again, it lands")))))

(deftest a-slice-on-top-of-work-that-cannot-be-snapshotted-is-not-started
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            b      (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census census}))
            _      (deliver-wakes! d)
            _      (start-slice! d a)
            stub   (repo-stub (atom []))]
        (with-redefs [lane/jj-repo? (constantly true)
                      lane/sh (fn [dir argv] (if (= ["jj" "status"] argv)
                                               {:exit 1 :out "" :err "The working copy is stale"}
                                               (stub dir argv)))]
          (is (= :base-failed (refused #(start-slice! d b)))
              "a stale snapshot is no reading of the work it rests on")
          (is (= 1 (count (drain/slices (ws/read-ws p d)))) "and no slice is made"))))))

(deftest a-git-slice-on-top-waits-for-the-work-it-rests-on-to-be-committed
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            b      (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census census}))
            _      (deliver-wakes! d)
            _      (start-slice! d a)
            stub   (repo-stub (atom []))]
        (with-redefs [lane/jj-repo? (constantly false)
                      lane/sh (fn [dir argv] (if (some #{"--porcelain"} argv)
                                               {:exit 0 :out " M src/a.clj\n" :err ""}
                                               (stub dir argv)))]
          (is (= :base-uncommitted (refused #(start-slice! d b)))
              "uncommitted edits are never left out of the work a slice starts on")
          (is (= 1 (count (drain/slices (ws/read-ws p d)))) "and no slice is made")
          (is (empty? (drain/refused-plans (ws/read-ws p d)))
              "nor is the plan refused: the next poll's fire tries again"))))))

(deftest a-git-merge-of-rested-on-work-is-signed-as-the-repository-s-commits-are
  (let [d    (str (fs/create-temp-dir {:prefix "drain-sign-"}))
        repo (str (fs/create-dirs (fs/path d "repo")))
        key  (str (fs/path d "key"))
        run! (fn [& argv]
               (let [r @(process/process (vec argv) {:dir repo :out :string :err :string})]
                 (when-not (zero? (:exit r)) (throw (ex-info (str (str/join " " argv) ": " (:err r)) {})))
                 (str/trim (:out r))))
        base #(with-redefs-fn {#'lane/project-dir            (constantly repo)
                               #'lifecycle/session-coords    (fn [b _] {:wt-path (str (fs/path d b))})}
                (fn [] (#'lane/rested-base p "ws-1" ["one" "two"])))]
    (try
      ;; a key of this test's own, never one of the person's
      (run! "ssh-keygen" "-q" "-t" "ed25519" "-N" "" "-C" "t" "-f" key)
      (spit (str (fs/path d "allowed")) (str "t@t " (slurp (str key ".pub"))))
      (run! "git" "init" "-q" "-b" "main")
      (doseq [[k v] {"user.name" "t" "user.email" "t@t" "commit.gpgSign" "false" "gpg.format" "ssh"
                     "gpg.ssh.program" "ssh-keygen" "user.signingKey" (str key ".pub")
                     "gpg.ssh.allowedSignersFile" (str (fs/path d "allowed"))}]
        (run! "git" "config" k v))
      (run! "git" "commit" "-q" "--allow-empty" "-m" "base")
      (doseq [b ["one" "two"]]
        (run! "git" "worktree" "add" "-q" "-b" b (str (fs/path d b)) "main")
        (spit (str (fs/path d b b)) b)
        (run! "git" "-C" (str (fs/path d b)) "add" "-A")
        (run! "git" "-C" (str (fs/path d b)) "commit" "-q" "-m" b))
      (testing "unsigned where they are not"
        (is (not (str/includes? (run! "git" "cat-file" "commit" (base)) "gpgsig"))))
      (run! "git" "config" "commit.gpgSign" "true")
      (testing "signed, by a signature git verifies, where they are"
        (let [m (base)]
          (is (= "one\ntwo" (run! "git" "ls-tree" "--name-only" m)))
          (is (str/includes? (run! "git" "cat-file" "commit" m) "gpgsig -----BEGIN SSH SIGNATURE"))
          (is (= "" (run! "git" "verify-commit" m)))))
      (testing "refused, not made unsigned, where the signature cannot be made"
        (run! "git" "config" "gpg.ssh.program" "false")
        (is (= :base-failed (refused base))))
      (finally (fs/delete-tree d)))))

(deftest a-slice-on-top-starts-on-the-unlanded-work-it-rests-on
  (doseq [jj? [true false]]
    (testing (if jj? "a jj project" "a git project")
      (with-tmp
        (fn []
          (let [[d c] (coordinated-drain)
                census (:seq (drain/newest-census (ws/read-ws p d)))
                a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
                a2     (in-turn c #(lane/plan! p d {:instances ["g@a2"] :rests-on [] :census census}))
                b      (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census census}))
                m      (in-turn c #(lane/plan! p d {:instances ["g@m"] :rests-on [a a2] :start :on-top :census census}))
                _      (deliver-wakes! d)
                {sa :slice na :session} (start-slice! d a)
                {na2 :session}          (start-slice! d a2)
                calls  (atom [])]
            (with-redefs [lane/jj-repo? (constantly jj?) lane/sh (repo-stub calls)]
              (let [{nb :session} (start-slice! d b)]
                (is (some #(= (if jj?
                                ["jj" "--ignore-working-copy" "bookmark" "create" nb "-r" (str "commit-of-" na "@")]
                                ["git" "branch" nb (str "sha-refs/heads/" na)])
                              %)
                          @calls)
                    "one rested-on slice: the session starts on its work"))
              (reset! calls [])
              (let [{nm :session} (start-slice! d m)]
                (is (some #(= (if jj?
                                ["jj" "--ignore-working-copy" "bookmark" "create" nm "-r" "commit-of-kzmerge"]
                                ["git" "branch" nm "merged-sha"])
                              %)
                          @calls)
                    "several: a merge of their work")))
            (testing "a merge that conflicts is refused before the slice is made, and wakes the coordinator once"
              (let [x  (in-turn c #(lane/plan! p d {:instances ["g@x"] :rests-on [a a2] :start :on-top :census census}))
                    n  (count (drain/slices (ws/read-ws p d)))
                    st (repo-stub (atom []))]
                (deliver-wakes! d)
                (with-redefs [lane/jj-repo? (constantly false)
                              lane/sh (fn [dir argv] (if (some #{"merge-tree"} argv) {:exit 1 :out "CONFLICT" :err ""} (st dir argv)))]
                  (is (= :base-failed (refused #(start-slice! d x))))
                  (dotimes [_ 2] (lane/handle-fire! *core* {:kind "start-slice" :project "brian" :drain d :plan x
                                                     :id (str d "/start/" x)})))
                (is (= n (count (drain/slices (ws/read-ws p d)))))
                (is (= #{x} (drain/refused-plans (ws/read-ws p d)))
                    "recorded refused once, so source-drain fires it no more")
                (is (= 1 (count (ws/entries-of p d :start-refused))))
                (is (= 1 (count (filter #(str/includes? (str (:text %)) "cannot be started") (wakes d)))))))
            (testing "a landed slice is on main: nothing to start on"
              (landed! sa)
              (let [b2 (in-turn c #(lane/plan! p d {:instances ["g@b2"] :rests-on [a] :start :on-top :census census}))
                    calls (atom [])]
                (deliver-wakes! d)
                (with-redefs [lane/sh (fn [_ argv] (swap! calls conj argv) {:exit 0 :out "" :err ""})]
                  (start-slice! d b2))
                (is (= [] @calls))))))))))

(deftest a-start-asks-again-what-its-plan-rests-on
  ;; A fire may wait — on a wake the coordinator has not heard — while a person gives a rested-on
  ;; slice up, or reopens one: the start is asked of the drain as it is when carried out.
  (with-tmp
    (fn []
      (let [[d c]  (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan!  (fn [m] (let [n (in-turn c #(lane/plan! p d (merge {:rests-on [] :census census} m)))]
                             (deliver-wakes! d)
                             n))
            slices #(count (drain/slices (ws/read-ws p d)))
            fire!  (fn [n] (lane/handle-fire! *core* {:kind "start-slice" :project "brian" :drain d :plan n
                                                      :id (str d "/start/" n)}))
            a      (plan! {:instances ["g@a"]})
            sa     (:slice (start-slice! d a))
            on     (plan! {:instances ["g@b"] :rests-on [a] :start :on-top})
            after  (plan! {:instances ["g@c"] :rests-on [a] :start :after-landing})]
        (testing "after a landing: not while it has not landed, and again once it was reopened"
          (is (= :rests-unmet (refused #(start-slice! d after))))
          (landed! sa)
          (ws/reopen! p sa :implementation)
          (is (= :rests-unmet (refused #(start-slice! d after))))
          (is (= 1 (slices)) "nothing was made")
          (is (= :rests-unmet (refused #(fire! after))) "and the fire stays owed")
          (is (empty? (drain/refused-plans (ws/read-ws p d))) "its plan still open"))
        (testing "a slice an earlier try made is opened all the same, holding no slot unworked"
          (let [made (drain/start-slice! p d after :nido)]
            (is (= made (:slice (start-slice! d after))))
            (is (= 2 (slices)))))
        (testing "on top: not on work given up on"
          (ws/close! p sa :dropped nil :person)
          (deliver-wakes! d)
          (is (= :rests-unmet (refused #(start-slice! d on))))
          (is (= 2 (slices))))
        (testing "a withdrawn plan's fire is answered, never owed on what it rested on"
          (in-turn c #(lane/withdraw! p d on "its base was given up on"))
          (deliver-wakes! d)
          (is (nil? (fire! on)))
          (is (= 2 (slices))))))))

(deftest a-slice-hears-each-move-on-its-batch-and-each-answer-to-its-misfit
  ;; [a-slice-hears-what-its-drain-decided]
  ;; Reported from clutch brian: a slice whose review waited on a move sat idle after the move was
  ;; made, because it is written on the drain and nothing told the slice's conductor.
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            c     (:seq (drain/newest-census (ws/read-ws p d)))
            one   (drain/plan-slice! p d {:instances ["g@a" "g@a2" "g@b"] :rests-on [] :census c})
            other (drain/plan-slice! p d {:instances ["g@c"] :rests-on [] :census c})
            _     (drain/move-instance! p d {:instance "g@a2" :from one :to :out})
            s     (drain/start-slice! p d one :nido)
            s2    (drain/start-slice! p d other :nido)
            keys-of #(mapv :id (wakes %))]
        (lane/wakes! p *core*)
        (is (empty? (keys-of s)) "a move from before it started is in its brief")
        (let [off    (drain/move-instance! p d {:instance "g@a" :from one :to :closing})
              on     (drain/move-instance! p d {:instance "g@a2" :to {:plan one}})
              misfit (drain/record-misfit! p d {:slice s :instance "g@b" :note "needs a door"})
              out    (drain/move-instance! p d {:instance "g@b" :from one :to :out})]
          (drain/answer-misfit! p d misfit {:as :moved :move out})
          (lane/wakes! p *core*)
          (is (= (set (conj (map #(str "slice:moved:" %) [off on out]) (str "slice:misfit-answered:" misfit)))
                 (set (keys-of s))))
          (is (empty? (keys-of s2)) "another batch's moves are not its")
          (let [text (fn [n] (:text (first (filter #(= (str "slice:moved:" n) (:id %)) (wakes s)))))]
            (is (str/includes? (text off) "moved g@a off your batch"))
            (is (str/includes? (text on) "moved g@a2 onto your batch")))
          (lane/wakes! p *core*)
          (is (= 4 (count (wakes s))) "each posted once"))
        (landed! s2)
        (drain/move-instance! p d {:instance "g@c" :from other :to :out})
        (lane/wakes! p *core*)
        (is (empty? (keys-of s2)) "a landed slice is not woken")))))

(deftest a-newer-census-wakes-even-after-a-landing-was-delivered
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))]
        (landed! sa)
        (deliver-wakes! d)
        (is (not (lane/wake-pending? p d *core*)))
        (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 3 :due due-all})
        (is (lane/wake-pending? p d *core*) "the new census's wake is not yet delivered")))))

(deftest every-census-recorded-between-passes-gets-its-wake
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            v     (drain/version (ws/read-ws p d))]
        (deliver-wakes! d)
        (drain/record-census! p d {:recipe v :remaining 3 :due due-all})
        (drain/record-census! p d {:recipe v :remaining 2 :due due-all})
        (lane/wakes! p *core*)
        (is (= #{"3 remaining." "2 remaining."}
               (set (for [m (wakes d)
                          :let [t (re-find #"[32] remaining\." (:text m))]
                          :when t]
                      t)))
            "neither census of the two is lost to the newer")))))

(def ^:private an-established-outcome
  {:outcome    :established
   :pattern    "every reader goes through the door"
   :edge-cases ["a reader inside the door"]
   :leverages  {:own-landing? false :commits []}
   :counter    {:command "bb countdown"}})

(deftest a-drain-starts-only-from-a-pattern-the-project-holds
  (with-tmp
    (fn []
      (with-redefs [project/list-projects (fn [] {"brian" {:directory "/src/brian"}})
                    lane/jj-repo?         (constantly false)
                    lane/sh               (fn [_ argv]
                                            (if (some #{"abcdef1^{commit}"} argv)
                                              {:exit 0 :out "abcdef1234567890\n" :err ""}
                                              {:exit 1 :out "" :err ""}))]
        (is (= :no-such-workstream (refused #(lane/start-drain! p {:established-by {:ws-id "ws-nope"} :exit "x"}))))
        (is (= :no-such-commit (refused #(lane/start-drain! p {:established-by {:commit "0000000"} :exit "x"}))))
        (let [d (nido.test.drain-claim/claimed! p (lane/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))]
          (is (drain/drain? (ws/read-ws p d)))
          (is (= :not-established (refused #(lane/start-drain! p {:established-by {:ws-id d} :exit "y"})))
              "a workstream that concluded no pattern established starts no drain"))
        (let [e (establish/start-establish! p "readers go through the door")]
          (is (= :not-established (refused #(lane/start-drain! p {:established-by {:ws-id e} :exit "y"})))
              "nor does one still stress-testing")
          (establish/conclude! p e (:seq (establish/propose-outcome! p e an-established-outcome)))
          (let [d (nido.test.drain-claim/claimed! p (lane/start-drain! p {:established-by {:ws-id e} :exit "y"}))]
            (is (drain/drain? (ws/read-ws p d)) "one concluded established does")
            (is (re-find #"Pattern: every reader goes through the door" (lane/coordinator-brief p d))
                "and its coordinator is told the conclusion")
            (is (re-find #"Census counter: bb countdown" (lane/coordinator-brief p d)))))
        (is (= 2 (count (filter #(drain/drain? (ws/read-ws p %)) (ws/list-ids p))))
            "a refused start makes no workstream")))))

(deftest a-drain-is-closed-done-only-on-its-observed-exit-and-once
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)]
        (is (= :exit-not-observed
               (refused #(ws/close! p d :done nil :person)))
            "a generic close of a drain to done is refused")
        (is (= :exit-not-observed
               (refused #(ws/append-entry! p d {:kind :closed} (pr-str {:format :closed :outcome :done :by :person})))))
        (is (nil? (ws/closure (ws/read-ws p d))))
        (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
        (is (int? (lane/close! *core* p d)))
        (is (= :done (:outcome (ws/closure (ws/read-ws p d)))))
        (let [n (count (:entries (ws/read-ws p d)))]
          (is (= :closed (refused #(lane/close! *core* p d))) "a closed drain is not closed again")
          (is (= n (count (:entries (ws/read-ws p d))))))))))

(deftest a-slice-is-reviewed-against-its-batch
  ;; [a-slice-is-ready-when-its-batch-held]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a" "g@b"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            {:keys [slice]} (start-slice! d plan)
            passed? #(ws/slice-review-passed? (ws/read-ws p slice))]
        (reviews/review! p slice :converged)
        (is (= {:plan plan :instances ["g@a" "g@b"]}
               (:batch (ws/entry-at-seq p slice (:seq (last (filter #(= :review (:kind %))
                                                                     (:entries (ws/read-ws p slice)))))))))
        (is (passed?))
        (is (= :slice-reviewed (:at (pipeline/of p slice))) "its :review cites its batch")
        (testing "a move off the batch leaves the pass standing"
          (in-turn c #(lane/move! p d {:instance "g@b" :from plan :to :out}))
          (is (passed?))
          (reviews/review! p slice :converged)
          (is (= ["g@a"] (get-in (ws/entry-at-seq p slice (:seq (last (filter #(= :review (:kind %))
                                                                              (:entries (ws/read-ws p slice))))))
                                 [:batch :instances])))
          (is (passed?)))
        (testing "a move onto the batch asks for a review again"
          (in-turn c #(lane/move! p d {:instance "g@b" :to {:plan plan}}))
          (is (not (passed?)) "g@b is held again, and the newest review did not hold the slice to it")
          (reviews/review! p slice :converged)
          (is (passed?)))
        (testing "a newer recipe version moves nothing"
          (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "widen" :recipe a-recipe}))
          (drain/rebase-slice! p slice)
          (is (passed?)))))))

(deftest a-slice-is-recorded-landed-only-after-its-rests-and-its-review
  ;; Whichever path records it — `nido:land:record`, a generic close — not only `land!`.
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            b      (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :after-landing :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))
            ;; started past the lane, which would not have: what is asked here is the recording
            sb     (drain/start-slice! p d b :nido)
            sc     (:slice (start-slice! d (in-turn c #(lane/plan! p d {:instances ["g@c"] :rests-on [] :census census}))))
            done   (pr-str {:format :closed :outcome :done :by :person})]
        (is (= :not-ready (refused #(ws/append-entry! p sa {:kind :closed} done))) "no review under its version")
        (passed-review! sb)
        (is (= :rests-unlanded (refused #(ws/close! p sb :done nil :person))) "b's rested-on a has not landed")
        (landed! sa)
        (is (some? (ws/close! p sb :done nil :person)))
        (is (some? (ws/close! p sc :dropped nil :person)) "a slice given up on closes without either")))))


;; ── the charter, failed landings, and retiring ───────────────────────────────

(deftest a-chartered-drain-wakes-its-coordinator-until-a-recipe-is-proposed
  (with-tmp
    (fn []
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "wrap-conn deleted"}))
            k (str "wake:charter:" (:seq (drain/charter (ws/read-ws p d))))]
        (is (lane/wake-pending? p d *core*) "the charter's wake is owed with no person's act")
        (lane/wakes! p *core*)
        (is (= [k] (mapv :id (wakes d))))
        (is (str/includes? (:text (first (wakes d))) "propose one"))
        (lane/wakes! p *core*)
        (is (= 1 (count (wakes d))) "posted once")
        (testing "a slice start on it names the missing recipe before the unheard wake"
          (is (= :not-startable (refused #(start-slice! d 1)))))
        (testing "a drain with a pending proposal is owed no charter wake"
          (let [d2 (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))]
            (drain/propose-recipe! p d2 {:reason "r" :recipe a-recipe})
            (lane/wakes! p *core*)
            (is (empty? (wakes d2)))))))))

(deftest a-wake-posted-as-chat-before-notices-is-not-posted-again
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            k     (str "wake:census:" (:seq (drain/newest-census (ws/read-ws p d))))]
        (swap! (:states *core*) assoc d {:chat [{:id k :from :person :text "old wake"}] :inbox {}})
        (lane/wakes! p *core*)
        (is (empty? (wakes d)) "the old chat id counts as posted")
        (is (not (lane/wake-pending? p d *core*)) "and, out of the inbox, as heard")))))

(deftest a-slice-turn-ended-under-its-landing-grant-wakes-its-drain-once
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))]
        (swap! (:states *core*) assoc sa
               {:chat [] :inbox {}
                :jobs {"t1" {:id "t1" :unit "u" :status :failed :ended-under-merge? true}
                        "t2" {:id "t2" :unit "u" :status :failed}}})
        (is (lane/wake-pending? p d *core*) "the failed landing is a wake not yet heard")
        (lane/wakes! p *core*)
        (lane/wakes! p *core*)
        (is (= [(str "wake:landing-failed:" sa ":t1")]
               (filterv #(str/starts-with? % "wake:landing-failed:") (map :id (wakes d))))
            "only the marked turn, and once")))))

(deftest a-slice-landing-step-refused-or-ejected-under-its-grant-wakes-its-drain-once-each
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))]
        (swap! (:states *core*) assoc sa
               {:chat [] :inbox {}
                :units {"u" {:id "u" :status :open :landing-refused-under 1
                             :landing-refusals [{:seq 7 :step :refused} {:seq 9 :step :ejected}]}
                        "v" {:id "v" :status :open :landing-refused-under 1
                             :landing-refusals [{:seq 7 :step :refused} {:seq 9 :step :ejected}]}}})
        (is (lane/wake-pending? p d *core*) "the refused step is a wake not yet heard")
        (lane/wakes! p *core*)
        (lane/wakes! p *core*)
        (let [ws (filterv #(str/starts-with? (:id %) "wake:landing-refused:") (wakes d))]
          (is (= [(str "wake:landing-refused:" sa ":7") (str "wake:landing-refused:" sa ":9")]
                 (mapv :id ws))
              "each marked step once, whichever units carry it"))))))

(deftest an-ejection-recorded-after-its-prs-later-add-wakes-nobody
  ;; [drain-wakes-are-census-and-landings]: the core keeps such a step and fails no landing by it
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))
            step!  (fn [step id at]
                     (ws/append-entry! p sa {:kind :landing}
                                       (pr-str {:format :landing :step step :pr "o/r#1" :event-id id :event-at at}))
                     (:seq (last (:entries (ws/read-ws p sa)))))
            _      (step! :queued "e2" "2026-12-26T10:02:00Z")
            late   (step! :ejected "e1" "2026-12-26T10:01:00Z")
            real   (step! :ejected "e3" "2026-12-26T10:03:00Z")
            _      (step! :queued "e4" "2026-12-26T10:04:00Z")]
        (swap! (:states *core*) assoc sa
               {:chat [] :inbox {}
                :units {"u" {:id "u" :status :open
                             :landing-refusals [{:seq late :step :ejected :at "2026-12-26T10:01:00Z"}
                                                {:seq real :step :ejected :at "2026-12-26T10:03:00Z"}]}}})
        (lane/wakes! p *core*)
        (is (= [(str "wake:landing-refused:" sa ":" real)]
               (filterv #(str/starts-with? % "wake:landing-refused:") (map :id (wakes d))))
            "only the removal that ended its landing, though the PR was added again since")))))

(deftest a-start-on-a-phased-slice-takes-the-open-phases-work
  ;; [slices-rest-on-slices]: the first phase's unit merged; its work is on main
  (with-tmp
    (fn []
      (let [[d c]  (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            b      (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census census}))
            _      (deliver-wakes! d)
            sa     (:slice (start-slice! d a))
            calls  (atom [])
            merged {:unit "a-first" :name "a-first" :open? false}
            units  (atom [merged])]
        (with-redefs [lane/jj-repo? (constantly true)
                      lane/sh       (repo-stub calls)
                      ws/sessions   (fn [_ id] (if (= id sa) @units []))
                      ws/units      (fn [_ id] (if (= id sa) [{:id "a-first" :merged? true} {:id "b-second" :open? true}] []))]
          (is (= :rests-unseated (refused #(start-slice! d b))) "its next phase has no unit yet: owed")
          (swap! units conj {:unit "b-second" :name "b-second" :open? true})
          (let [{nb :session} (start-slice! d b)]
            (is (some #(= ["jj" "--ignore-working-copy" "bookmark" "create" nb "-r" "commit-of-b-second@"] %) @calls))))))))

(deftest closing-a-drain-closes-it-in-the-core-and-a-pass-retires-one-closed-elsewhere
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)]
        (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
        (lane/close! *core* p d)
        (is (true? (:closed? ((:state *core*) p d))) "closed in the core")
        (is (= :done (:outcome (ws/closure (ws/read-ws p d))))))
      (testing "a drain closed on its ledger alone is closed in the core by the next pass"
        (let [[d _] (coordinated-drain)]
          (ws/append-entry! p d {:kind :closed} (pr-str {:format :closed :outcome :dropped :by :person}))
          (is (not (:closed? ((:state *core*) p d))))
          (lane/wakes! p *core*)
          (is (true? (:closed? ((:state *core*) p d))))
          (is (empty? (wakes d)) "and a closed drain is woken for nothing")))
      (testing "a close the core refuses leaves the ledger open"
        (let [[d _] (coordinated-drain)]
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
          (is (= :core-refused
                 (refused #(lane/close! (assoc *core* :close! (fn [& _] {:refused {:reason :units-not-landed}})) p d))))
          (is (nil? (ws/closure (ws/read-ws p d))))
          (is (int? (lane/close! *core* p d)) "a retry takes the exit already observed")
          (is (= 1 (count (filter #(= :exit-observed (:kind %)) (:entries (ws/read-ws p d))))))))
      (testing "a reopened drain is closed on an exit observed again, not the one before it reopened"
        (let [[d _] (coordinated-drain)]
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
          (let [n1 (lane/close! *core* p d)]
            (ws/append-entry! p d {:kind :reopened} (pr-str {:format :reopened}))
            (let [n2 (lane/close! *core* p d)]
              (is (> n2 n1) "the exit is observed anew")
              (is (= :done (:outcome (ws/closure (ws/read-ws p d))))))))))))

(deftest the-coordinator-brief-prints-runnable-levers-and-asks-for-a-recipe
  (with-tmp
    (fn []
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            b (lane/coordinator-brief p d)
            levers (filter #(re-find #"^- nido drain:" %) (str/split-lines b))]
        (is (str/includes? b "none approved yet — propose one"))
        (is (seq levers))
        (is (= 8 (count levers)) "every lever is the runtime's `nido` command, run from the core's workstream directory")
        (is (not (str/includes? b "core/current")) "no lever names an installed release a container does not hold")
        (is (str/includes? b "a failed landing") "a failed landing is among its wakes")
        (is (str/includes? b "ask the person"))
        (is (not (re-find #"(?i)act only|mcp__|conductor tools" b))
            "the brief says nothing of the tools the turn acts through, nor how an ask is made")))))

(deftest a-rejection-carries-its-reason-and-wakes-the-coordinator-once
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            prop  (drain/propose-recipe! p d {:reason "widen" :recipe a-recipe})]
        (deliver-wakes! d)
        (is (= :no-reason (refused #(lane/reject! p d prop "  "))) "a rejection gives its reason")
        (lane/reject! p d prop "too broad")
        (is (empty? (drain/pending-proposals (ws/read-ws p d))))
        (is (lane/wake-pending? p d *core*) "the rejection is a wake not yet heard")
        (lane/wakes! p *core*)
        (lane/wakes! p *core*)
        (let [ws (filter #(re-find #"rejected" (:id %)) (wakes d))]
          (is (= 1 (count ws)) "posted once")
          (is (re-find #"too broad" (:text (first ws))))
          (is (re-find (re-pattern (str "#" prop)) (:text (first ws)))))
        (is (re-find #"Rejected proposals: #\d+ — too broad" (lane/coordinator-brief p d)))))))

(deftest a-fire-refused-for-what-may-clear-is-owed-again
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@src/a.clj"] :rests-on [] :census census}))
            fire   {:kind "start-slice" :project "brian" :drain d :plan plan :id (str d "/start/" plan)}]
        (testing "a wake still pending throws, so the envelope is not retired"
          (is (= :wake-pending (refused #(lane/handle-fire! *core* fire)))))
        (deliver-wakes! d)
        (testing "a slice whose unit failed to open throws, and its fire dispatched again opens that slice"
          (let [open-slice! (:open-slice! *core*)]
            (binding [*core* (assoc *core* :open-slice! (fn [& _] (throw (ex-info "core down" {}))))]
              (is (= :seat-failed (refused #(lane/handle-fire! *core* fire)))))
            (is (= 1 (count (drain/slices (ws/read-ws p d)))))
            (binding [*core* (assoc *core* :open-slice! open-slice!)]
              (lane/handle-fire! *core* fire))
            (is (= 1 (count (drain/slices (ws/read-ws p d)))) "no second slice")
            (is (= [(:ws-id (first (drain/slices (ws/read-ws p d))))] (mapv first @(:opened *core*))))))))))

(deftest a-fire-whose-write-the-core-gave-no-answer-is-owed-again
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@src/a.clj"] :rests-on [] :census census}))
            fire   {:kind "start-slice" :project "brian" :drain d :plan plan :id (str d "/start/" plan)}]
        (deliver-wakes! d)
        (with-redefs [drain/start-slice! (fn [& _] (throw (ex-info "The core refused the :slice append"
                                                                   {:ws-id d :outcome {:error :boom}})))]
          (is (thrown? clojure.lang.ExceptionInfo (lane/handle-fire! *core* fire))
              "a write failure is no answer: the envelope stays claimed"))
        (testing "the drain's own records refusing the start is the answer"
          (with-redefs [drain/start-slice! (fn [& _] (throw (ex-info "No slice starts: plan 9 is not open"
                                                                     {:refused :drain})))]
            (is (nil? (lane/handle-fire! *core* fire)))))))))

(deftest a-start-refused-while-a-new-recipe-waits-for-its-census-is-owed-again
  ;; A source fires a plan's start once: one retired in this window never started its plan, and the
  ;; plan being the oldest, no plan after it either.
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            fire   {:kind "start-slice" :project "brian" :drain d :plan plan :id (str d "/start/" plan)}
            v2     (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "widen" :recipe a-recipe}))]
        (is (= :not-startable (refused #(lane/handle-fire! *core* fire)))
            "an open plan's start is thrown, so the envelope stays claimed")
        (testing "refused by the drain's records, when the census went between the two reads"
          (is (:owed? (try (drain/start-slice! p d plan :nido) nil
                           (catch clojure.lang.ExceptionInfo e (ex-data e))))))
        (testing "a start whose plan is not open is answered"
          (is (nil? (lane/handle-fire! *core* (assoc fire :plan 999)))))
        (drain/record-census! p d {:recipe v2 :remaining 4 :due due-all})
        (deliver-wakes! d)
        (lane/handle-fire! *core* fire)
        (is (= [plan] (mapv :plan (drain/slices (ws/read-ws p d)))) "dispatched again, it starts its slice")))))

;; ── the mode, and nido's acts under it ──────────────────────────────────────

(defn- cleared-slice
  "A slice of drain `d`, reviewed under its recipe version and cleared by its coordinator `c`."
  [d c]
  (let [census (:seq (drain/newest-census (ws/read-ws p d)))
        plan   (in-turn c #(lane/plan! p d {:instances [(str "g@s-" (mod (swap! next-s inc) 12))] :rests-on [] :census census}))
        _      (deliver-wakes! d)
        s      (:slice (start-slice! d plan))]
    (passed-review! s)
    (in-turn c #(lane/clear! p d s))
    s))

(defn- grants-of [d s] (drain/landing-grants p (ws/read-ws p d) s))

(defn- slice-cmd! [s k c]
  (client/command! (client/ws-key p s) k c))

(defn- refuse-landing-step! [s]
  (ws/append-entry! p s {:kind :landing} (pr-str {:format :landing :step :refused :words "conflict"})))

(deftest the-person-sets-a-drains-mode
  ;; [drain-mode-is-the-persons]
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)]
        (is (= :supervised (:mode (drain/autonomy (ws/read-ws p d)))))
        (lane/set-mode! p d :autonomous)
        (is (= :autonomous (:mode (drain/autonomy (ws/read-ws p d)))))
        (lane/set-mode! p d :supervised)
        (is (= :supervised (:mode (drain/autonomy (ws/read-ws p d)))))
        (is (= :no-such-mode (refused #(lane/set-mode! p d :reckless))))))))

(deftest nido-lands-nothing-on-a-supervised-drain
  ;; [autonomous-pass-grants-cleared-landings]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)]
        (is (empty? (lane/advance! p *core*)))
        (is (false? (:granted? (grants-of d s))) "the cleared slice is the person's to land")
        (testing "and no grant given before a drain turned supervised is withdrawn"
          (lane/set-mode! p d :autonomous)
          (lane/advance! p *core*)
          (lane/set-mode! p d :supervised)
          (lane/advance! p *core*)
          (is (:under-way? (grants-of d s))))))))

;; [landing-granted-in-two-places]: through the core's own doors, not this suite's stand-in for them.
(deftest a-drains-standing-permission-lands-its-slices-with-no-press-of-land
  (with-tmp
    (fn []
      (let [door  @#'work/drain-core
            [d c] (coordinated-drain)
            s1    (cleared-slice d c)
            s2    (cleared-slice d c)
            held  (fn [s] (select-keys (grants-of d s) [:granted? :grant-by :under-way?]))]
        (lane/advance! p door)
        (is (not-any? #(:granted? (held %)) [s1 s2]) "supervised, each slice waits for the person's Land")
        (lane/set-mode! p d :autonomous)
        (lane/advance! p door)
        (doseq [s [s1 s2]]
          (is (= {:granted? true :grant-by "nido" :under-way? true} (held s))))
        (lane/advance! p door)
        (is (= [1 1] (map #(count (:requests (grants-of d %))) [s1 s2])) "each asked once")
        (is (empty? @(:landed *core*)) "and the person pressed nothing")))))

(deftest nido-grants-a-cleared-admitted-slice-once-and-renews-a-failed-landing-to-a-cap
  ;; [autonomous-pass-grants-cleared-landings] [failed-landing-renewed-to-a-cap]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)
            unit  (some :name (ws/sessions p s))]
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (let [g (grants-of d s)]
          (is (= 1 (count (:requests g))) "one :landing-granted naming it")
          (is (= {:granted? true :grant-by "nido" :under-way? true}
                 (select-keys g [:granted? :grant-by :under-way?])) "nido's :merge grant, under way"))
        (is (some #(and (= :landing-granted (:kind %)) (= "nido" (:by %)))
                  (vals (:inbox (#'ws/core-state p s))))
            "the slice's conductor hears the directive, naming nido")
        (lane/advance! p *core*)
        (is (= 1 (count (:requests (grants-of d s)))) "a landing under way is granted nothing more")
        (testing "a failed landing is renewed once no turn of the slice runs"
          (is (:events (slice-cmd! s "t1" {:command :start-job :job "t1" :unit unit :spec {:executor :fake :instructions "land"}}))
              (pr-str (ws/units p s)))
          (refuse-landing-step! s)
          (is (:failed? (grants-of d s)))
          (lane/advance! p *core*)
          (is (= 1 (count (:requests (grants-of d s)))) "not while a turn of it runs")
          (slice-cmd! s "t1-end" {:command :record-outcome :job "t1" :attempt 1 :outcome :failed})
          (lane/advance! p *core*)
          (let [g (grants-of d s)]
            (is (= 2 (count (:requests g))))
            (is (= {:under-way? true :grant-by "nido"} (select-keys g [:under-way? :grant-by]))
                "spent and given again by nido")))
        (testing "three requests at most; then the slice is the person's"
          (refuse-landing-step! s)
          (lane/advance! p *core*)
          (refuse-landing-step! s)
          (lane/advance! p *core*)
          (is (= 3 (count (:requests (grants-of d s)))))
          (is (:failed? (grants-of d s)))
          (testing "and the person's Land renews the failed grant by the person"
            (is (= :granted (:granted (lane/land! *core* p s))))
            (is (= {:under-way? true :grant-by "person"} (select-keys (grants-of d s) [:under-way? :grant-by])))
            (is (= :landing-under-way (refused #(lane/land! *core* p s)))
                "a landing under way is refused, not granted twice")))))))

(deftest a-landing-retried-under-its-grant-is-neither-renewed-nor-refused-in-the-queue
  ;; [submitted-clears-the-failures-before-it] [a-landing-under-way-is-not-made-again]: a landing
  ;; refused, retried into the queue before the drain's next pass, and asked for again once the core
  ;; has rebased the working copy.
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s      (cleared-slice d c)
            github (atom :none)
            pushed (atom false)
            merges (atom 0)
            steps  #(mapv :step (ws/entries-of p s :landing))
            land   #(with-redefs [rcwd/project+ws-from-cwd            (fn [_] [p s])
                                  ws/recipe-binding                   (fn [_ _] {:qa nil :landing :pr-auto})
                                  tasks.nido-envision/review-first!   (constantly nil)
                                  nido.session.change/arc-tip         (constantly "finished")
                                  nido.github.client/sh!              (fn [a] (throw (ex-info "a real gh call" {:args a})))
                                  nido.github.client/merge-state      (fn [_ _] {:status :ok :merge @github})
                                  nido.github.client/pr-stack         (fn [_ _] {:status :ok :stack nil})
                                  nido.github.client/pr-branches      (fn [_ _] {:status :ok :state "open" :base "main" :head "h"
                                                                                 :head-sha "sha" :default-branch "main"})
                                  nido.github.client/commit-contains? (fn [& _] {:status :ok :contains? @pushed})
                                  nido.github.client/land-pr!         (fn [_ _] (swap! merges inc) (reset! github :queued)
                                                                        {:status :ok :via :queue})]
                      (task/pr-land* {}))]
        (ws/add-ref! p s {:adapter :github :id "o/r#1"})
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (testing "1: refused for a commit the PR lacks, then pushed and landed under the same grant"
          (is (= :refused (:error (land))))
          (is (:failed? (grants-of d s)))
          (reset! pushed true)
          (is (= :queue (:via (land))))
          (is (= [:refused :submitted] (steps))))
        (testing "2: the drain's next pass renews nothing"
          (lane/advance! p *core*)
          (is (= {:requests 1 :under-way? true :failed? false}
                 (-> (grants-of d s) (update :requests count) (select-keys [:requests :under-way? :failed?])))))
        (testing "3: asked again after the copy was rebased, it is on its way: nothing refused, nothing to push"
          (reset! pushed false)
          (is (= :queued (:already (land))))
          (is (= [[:refused :submitted] 1] [(steps) @merges]))
          (is (:under-way? (grants-of d s))))
        (testing "and an ejection after it is a failed landing, renewed as any is"
          (ws/append-entry! p s {:kind :landing}
                            (pr-str {:format :landing :step :ejected :pr "o/r#1" :event-id "e1" :event-at "t"}))
          (is (:failed? (grants-of d s)))
          (lane/advance! p *core*)
          (is (= 2 (count (:requests (grants-of d s))))))))))

(deftest a-drain-given-up-lands-no-further-slice
  ;; [a-drain-given-up-lands-no-further-slice]
  (with-tmp
    (fn []
      (testing "a cleared slice nido had not granted yet is not granted"
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (lane/set-mode! p d :autonomous)
          (swap! (:states *core*) assoc-in [d :closed?] true)
          (testing "on a pass that could not record the drop"
            (with-redefs [ws/close! (fn [& _] (throw (ex-info "cut off" {})))]
              (lane/wakes! p *core*))
            (is (nil? (ws/closure (ws/read-ws p d))))
            (is (empty? (lane/advance! p *core*))))
          (testing "nor on the next, which records it"
            (lane/wakes! p *core*)
            (is (= :dropped (:outcome (ws/closure (ws/read-ws p d)))))
            (lane/advance! p *core*))
          (is (empty? (:requests (grants-of d s))))
          (is (false? (:granted? (grants-of d s))))))
      (testing "one whose landing was granted, its directive waiting for the conductor, loses the grant"
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (lane/set-mode! p d :autonomous)
          (lane/advance! p *core*)
          (is (:under-way? (grants-of d s)))
          (swap! (:states *core*) assoc-in [d :closed?] true)
          (testing "asked again by a later pass when the core did not take the spend"
            (lane/wakes! p (assoc *core* :spend! (fn [& _] (throw (ex-info "no answer" {})))))
            (is (:granted? (grants-of d s)))
            (is (nil? (ws/closure (ws/read-ws p d))) "nor is the drop recorded before it is"))
          (lane/wakes! p *core*)
          (is (false? (:granted? (grants-of d s))) "no grant, so the commit gate refuses the landing verb")
          (lane/advance! p *core*)
          (lane/wakes! p *core*)
          (lane/advance! p *core*)
          (is (= 1 (count (:requests (grants-of d s)))) "and nothing asks for it again")
          (is (false? (:granted? (grants-of d s))))))
      (testing "one dropped after a close on its exit the core refused loses it the same way"
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (lane/set-mode! p d :autonomous)
          (lane/advance! p *core*)
          (is (:granted? (grants-of d s)))
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
          (is (= :core-refused
                 (refused #(lane/close! (assoc *core* :close! (fn [& _] {:refused {:reason :units-not-landed}})) p d))))
          (is (some? (drain/exit-observed (ws/read-ws p d))) "its exit stands observed")
          (swap! (:states *core*) assoc-in [d :closed?] true)
          (is (= :closed (refused #(lane/close! *core* p d))) "nor is it closed as done over the drop")
          (is (empty? (lane/advance! p *core*)))
          (is (nil? (ws/closure (ws/read-ws p d))))
          (lane/wakes! p *core*)
          (is (= :dropped (:outcome (ws/closure (ws/read-ws p d)))))
          (is (false? (:granted? (grants-of d s))))))
      (testing "one dismissed, so closed on its ledger first, loses it the same way"
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (lane/set-mode! p d :autonomous)
          (lane/advance! p *core*)
          (ws/append-entry! p d {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "no"}))
          (lane/wakes! p *core*)
          (is (false? (:granted? (grants-of d s))))))
      (testing "one the person renewed between the pass's reading and its spend stays theirs"
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)
              spend (:spend! *core*)
              renewed? (atom false)]
          (lane/set-mode! p d :autonomous)
          (lane/advance! p *core*)
          (swap! (:states *core*) assoc-in [d :closed?] true)
          (lane/wakes! p (assoc *core* :spend! (fn [proj slice k & by]
                                                 (when (compare-and-set! renewed? false true)
                                                   (spend proj slice nil)
                                                   ((:grant! *core*) proj slice "person" nil))
                                                 (apply spend proj slice k by))))
          (is @renewed?)
          (is (= [true "person"] ((juxt :granted? :grant-by) (grants-of d s))))))
      (testing "a landing the person granted stays theirs"
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (lane/land! *core* p s)
          (swap! (:states *core*) assoc-in [d :closed?] true)
          (lane/wakes! p *core*)
          (is (= {:granted? true :grant-by "person"} (select-keys (grants-of d s) [:granted? :grant-by]))))))))

(deftest a-slice-the-core-closed-takes-no-slot-before-its-ledger-says-so
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            n     (:seq (drain/newest-census (ws/read-ws p d)))
            plan  (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census n}))
            _     (deliver-wakes! d)
            s     (:slice (start-slice! d plan))
            in?   #(boolean (some #{s} (map :ws-id (#'nido.coordinator.source.drain/slotted p (ws/read-ws p d)))))]
        (is (in?))
        (is (:events (slice-cmd! s "drop" {:command :close-workstream :stop? true})))
        (is (nil? (ws/closure (ws/read-ws p s))))
        (is (not (in?)) "so a pass that failed to write the close holds no cap for it")))))

(deftest a-failed-turn-of-any-unit-of-a-slice-fails-its-landing
  ;; [failed-landing-renewed-to-a-cap]: the :merge grant is the slice's, held over every unit of it
  ;; not merged, so a unit turn ended under it fails the landing whichever unit it was.
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)]
        (is (= :granted (:granted (lane/land! *core* p s))))
        (units/open-unit! p s "zz-second" {:session "zz-second"})
        (is (= 2 (count (filter :granted? (ws/units p s)))) "the grant is held over both units")
        (slice-cmd! s "t2" {:command :start-job :job "t2" :unit "zz-second"
                            :spec {:executor :fake :instructions "land"}})
        (slice-cmd! s "t2-end" {:command :record-outcome :job "t2" :attempt 1 :outcome :failed})
        (is (= {:failed? true :under-way? false} (select-keys (grants-of d s) [:failed? :under-way?]))
            "the second unit's failed turn fails the slice's landing")
        (is (= :granted (:granted (lane/land! *core* p s))) "so the person's Land renews it")))))

(defn- slice-append! [s kind record]
  (ws/append-entry! p s {:kind kind} (pr-str (assoc record :format kind)))
  (count (:entries (ws/read-ws p s))))

(def ^:private unsettled-slices
  "What each thing left unsettled on a cleared slice whose review passed reads as, by what puts it
   there: [what the refusal's words name, (fn [slice plan]) leaving the slice so]."
  (let [plan! (fn [s plan] (slice-append! s :qa-plan (-> (qt/product-plan 1) (dissoc :design) (assoc :batch {:plan plan}))))
        walk! (fn [s q verdict] (slice-append! s :qa-walk (qt/walk q [["open" :pass] ["check" verdict]])))]
    {:qa-unplanned  [#"no QA plan"          (fn [_ _])]
     :qa-owed       [#"QA has not been walked" (fn [s plan] (plan! s plan))]
     :qa-failed     [#"QA failed"           (fn [s plan] (walk! s (plan! s plan) :fail))]
     :findings-open [#"findings are open"   (fn [s plan]
                                              (walk! s (plan! s plan) :pass)
                                              (slice-append! s :closed {:outcome :done :note "landed"})
                                              (findings/file! p s {:items [{:summary "off" :severity :tweak}]}))]
     :blocked       [#"question"            (fn [s plan]
                                              (walk! s (plan! s plan) :pass)
                                              (slice-append! s :blocker {:summary "which?" :after "a" :needs "Which one?"}))]}))

(defn- plan-of [s] (:plan (drain/slice-birth (ws/read-ws p s))))

(defn- unsettled-slice!
  "[drain slice]: a cleared, reviewed slice left as `leave!` leaves it, which the pipeline places `at`."
  [at leave!]
  (let [[d c] (coordinated-drain)
        s     (cleared-slice d c)]
    (leave! s (plan-of s))
    (is (= at (:at (pipeline/of p s))))
    [d s]))

(deftest the-person-lands-no-slice-with-something-unsettled
  ;; [no-slice-lands-unsettled]
  (doseq [[at [words leave!]] unsettled-slices]
    (testing (name at)
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d s] (unsettled-slice! at leave!)
                  e     (try (lane/land! *core* p s) nil (catch clojure.lang.ExceptionInfo e e))]
              (is (= :unsettled (:reason (ex-data e))))
              (is (re-find words (str (some-> e ex-message))) "the refusal names what has not settled")
              (is (false? (:granted? (grants-of d s))) "and grants nothing"))))))))

(deftest nido-lands-no-slice-with-something-unsettled
  ;; [no-slice-lands-unsettled]
  (doseq [[at [_ leave!]] unsettled-slices]
    (testing (name at)
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d s] (unsettled-slice! at leave!)]
              (lane/set-mode! p d :autonomous)
              (lane/advance! p *core*)
              (is (= [0 false] ((juxt (comp count :requests) :granted?) (grants-of d s)))))))))))

(deftest no-landing-verb-or-check-passes-a-slice-with-something-unsettled
  ;; [no-slice-lands-unsettled]: what a grant given before it came unsettled still meets
  (doseq [[at [words leave!]] unsettled-slices]
    (testing (name at)
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[_ s] (unsettled-slice! at leave!)
                  code  (atom nil)
                  calls (atom [])]
              (slice-cmd! s "given-before" {:command :give-grant :grant :merge :by "person"})
              (let [out (with-out-str
                          (with-redefs-fn {#'land/owner-of (constantly [p s])}
                            #(reset! code (#'land/settled-check nil "/wt"))))]
                (is (= 1 @code) "the landing check refuses it")
                (is (re-find words out)))
              (doseq [names-pr? [true false]]
                (with-redefs [rcwd/project+ws-from-cwd (constantly [p s])
                              ws/turn-ws               (constantly nil)
                              landing/names-pr?        (constantly names-pr?)
                              landing/on-its-way       (constantly nil)
                              landing/land!            (fn [& a] (swap! calls conj a) {:status :ok :via :queued})
                              envision/review-first!   (constantly nil)
                              change/arc-tip           (constantly "abc")]
                  (when names-pr? (ws/add-ref! p s {:adapter :github :id "o/r#1"}))
                  (let [e (try (task/pr-land* {}) nil (catch clojure.lang.ExceptionInfo e e))]
                    (is (re-find words (str (some-> e ex-message))) "and the landing verb refuses it"))))
              (is (empty? @calls) "landing nothing"))))))))

;; [landing-granted-in-two-places]: a landing path that gave its own grant would skip what they ask.
(deftest a-landing-is-granted-by-the-work-plane-alone
  (is (= {"src/nido/coordinator/work.clj" 3}
         (into {} (for [f     (fs/glob "src" "**.clj")
                        :let  [n (count (re-seq #":give-grant\s+:grant\s+:merge" (slurp (str f))))]
                        :when (pos? n)]
                    [(str f) n])))
      "core-resolve!'s Land, at its two positions, and the grant lane-drain asks for"))

(deftest a-slice-lands-once-everything-settled
  ;; [no-slice-lands-unsettled]
  (doseq [autonomous? [false true]]
    (with-tmp
      (fn []
        (with-redefs [project/qa (constantly :browser)]
          (let [[d c] (coordinated-drain)
                s     (cleared-slice d c)
                q     (slice-append! s :qa-plan (-> (qt/product-plan 1) (dissoc :design) (assoc :batch {:plan (plan-of s)})))]
            (when autonomous?
              (lane/set-mode! p d :autonomous)
              (lane/advance! p *core*)
              (is (empty? (:requests (grants-of d s))) "nido waits for the walk"))
            (slice-append! s :qa-walk (qt/walk q [["open" :pass] ["check" :pass]]))
            (if autonomous?
              (do (lane/advance! p *core*)
                  (is (= {:granted? true :grant-by "nido"} (select-keys (grants-of d s) [:granted? :grant-by]))
                      "and lands it with no press of Land"))
              (is (= :granted (:granted (lane/land! *core* p s)))))))))))

;; ── a slice held from landing is told what it owes ─────────────────────────────

(defn- conductor-told
  "What a conductor turn of workstream `ws-id` is told now, as the daemon makes it: from its state in the
   core, and what `nido:owed` answers for it."
  [ws-id]
  (let [spec (buffer/conductor-spec-fn {:src "/src" :socket "/sock" :bb-bin "bb" :nido-dir "/nido" :ws-dir (constantly "/ws")
                                        :owed (fn [_] (assoc (owed/owed p ws-id) :project p :ws-id ws-id))
                                        :drain-brief (constantly "the drain")})]
    (:instructions (spec (client/ws-key p ws-id) "j" (#'ws/core-state p ws-id) []))))

(defn- held-notices [s] (filterv #(str/starts-with? (:id %) "slice:held:") (wakes s)))

(defn- in-mode! [d autonomous?] (when autonomous? (lane/set-mode! p d :autonomous)))

(defn- slice-plan! [s plan] (slice-append! s :qa-plan (merge {:batch {:plan (plan-of s)}} (dissoc plan :design))))

(def ^:private nothing-visible {:surface :none :reason "Only the owner of a call moved."})

(defn- lands!
  "Slice `s` of drain `d`, everything on it settled, asked to land as its drain's mode has it: by nido's
   pass, or by the person's one press. What its landing grant says."
  [d s autonomous?]
  (if autonomous? (lane/advance! p *core*) (lane/land! *core* p s))
  (select-keys (grants-of d s) [:granted? :grant-by :under-way?]))

(deftest a-cleared-slice-with-no-qa-plan-is-told-it-owes-one
  ;; [a-held-slice-is-told-what-it-owes]
  (doseq [autonomous? [false true]]
    (testing (if autonomous? "autonomous" "supervised")
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)]
              (in-mode! d autonomous?)
              (dotimes [_ 3] (lane/advance! p *core*) (lane/wakes! p *core*))
              (is (= 1 (count (held-notices s))) "its own conductor is woken, once")
              (is (re-find #"no QA plan" (:text (first (held-notices s)))))
              (let [told (conductor-told s)]
                (is (re-find #"Owed now: the QA plan — at qa-unplanned" told))
                (is (re-find #"\{:batch \{:plan P\}\}" told) "citing its batch, since it holds no design")
                (is (re-find #":surface :none with the :reason" told) "with the way to say nothing visible changed")
                (is (not (re-find #"Recipe: not running" told))))
              (is (re-find (re-pattern (str s " \\(plan \\d+\\) — qa-unplanned, held: .*no QA plan"))
                           (lane/coordinator-brief p d))
                  "and the drain's coordinator reads what it waits for")
              (is (empty? (:requests (grants-of d s))) "nothing was granted meanwhile"))))))))

(deftest a-slice-changing-nothing-visible-says-so-and-lands
  ;; [a-held-slice-is-told-what-it-owes]
  (doseq [autonomous? [false true]]
    (testing (if autonomous? "autonomous" "supervised")
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)]
              (in-mode! d autonomous?)
              (slice-plan! s nothing-visible)
              (is (= :not-applicable (:state (:qa (pipeline/of p s)))))
              (is (= (if autonomous? :slice-autonomous :slice-cleared) (:at (pipeline/of p s))))
              (is (= {:granted? true :grant-by (if autonomous? "nido" "person") :under-way? true} (lands! d s autonomous?)))
              (is (empty? (ws/entries-of p s :blocker)) "and the person was asked nothing"))))))))

(deftest a-grant-given-before-its-slice-settled-stands-and-is-spent-once-it-has
  ;; [a-held-slice-is-told-what-it-owes]: a grant from a release that did not ask
  (doseq [autonomous? [false true]]
    (testing (if autonomous? "autonomous" "supervised")
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)
                  by    (if autonomous? "nido" "person")
                  held  (fn [] (select-keys (grants-of d s) [:granted? :grant-by :under-way?]))]
              (in-mode! d autonomous?)
              (slice-cmd! s "given-before" {:command :give-grant :grant :merge :by by})
              (dotimes [_ 3] (lane/advance! p *core*) (lane/wakes! p *core*))
              (is (= :qa-unplanned (:at (pipeline/of p s))))
              (is (= {:granted? true :grant-by by :under-way? true} (held)) "the grant is not lost")
              (is (= 0 (count (:requests (grants-of d s)))) "nor asked for again")
              (is (= 1 (count (held-notices s))) "and the slice is told once")
              (let [told (conductor-told s)]
                (is (re-find #"Owed now: the QA plan" told))
                (is (not (re-find #"Owed now: the landing" told)) "never to land meanwhile"))
              (slice-plan! s nothing-visible)
              (is (= :slice-landing (:at (pipeline/of p s))))
              (is (re-find #"Owed now: the landing granted on this slice" (conductor-told s))
                  "settled, it goes on under the same grant")
              (is (nil? (pipeline/landing-held p s))))))))))

(deftest a-walk-that-fails-or-cannot-be-done-ends-as-a-wait-somebody-hears-of
  ;; [a-held-slice-is-told-what-it-owes]
  (doseq [autonomous? [false true], [outcome] [[:fail] [:blocked]]]
    (testing (str (if autonomous? "autonomous " "supervised ") outcome)
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)]
              (in-mode! d autonomous?)
              (let [q (slice-plan! s (qt/product-plan 1))]
                (is (re-find #"Owed now: the QA walk — at qa-owed" (conductor-told s)))
                (slice-append! s :qa-walk (qt/walk q [["open" :pass] ["check" outcome]])))
              (lane/wakes! p *core*)
              (is (= [true] (mapv #(boolean (re-find #"QA failed" (:text %))) (held-notices s))) "the agent hears of it")
              (is (re-find #"Owed now: what the QA walk found — at qa-failed" (conductor-told s)))
              (testing "and a role nobody can play is the person's question"
                (slice-append! s :blocker {:summary "No teacher account." :after "The walk goes on." :needs "Which account plays the teacher?"})
                (is (= :person (pipeline/owed-by (pipeline/of p s))))
                (is (= :answer-blocker (get-in (pipeline/of p s) [:next :stage])))
                (is (re-find #"it is the person's to do" (conductor-told s)))))))))))

;; ── a review withdrawn since holds the landing, whatever the QA ───────────────────

(defn- built! [s] (slice-append! s :implementation-completed {:summary "s" :artifacts []}))

(defn- walked! [s] (slice-append! s :qa-walk (qt/walk (slice-plan! s (qt/product-plan 1)) [["open" :pass] ["check" :pass]])))

(def ^:private settled-qa
  "Every way a slice's QA holds nothing: [what its project declares, (fn [slice]) recording it]."
  {:off            [nil (fn [_])]
   :not-applicable [:browser #(slice-plan! % nothing-visible)]
   :passed         [:browser walked!]})

(deftest a-slice-built-on-since-its-review-is-landed-by-nobody-until-it-is-reviewed-again
  ;; [landing-granted-in-two-places]
  (doseq [[state [declared settle!]] settled-qa, autonomous? [false true]]
    (testing (str state (if autonomous? " autonomous" " supervised"))
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly declared)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)]
              (in-mode! d autonomous?)
              (built! s)
              (settle! s)
              (is (= state (:state (:qa (pipeline/of p s)))))
              (is (= [:slice-implemented :review-slice] ((juxt :at (comp :stage :next)) (pipeline/of p s))))
              (is (= :unsettled (refused #(lane/land! *core* p s))))
              (lane/advance! p *core*)
              (is (false? (:granted? (grants-of d s))) "neither the person's Land nor nido grants it")
              (lane/wakes! p *core*)
              (is (= [true] (mapv #(boolean (re-find #"its review has not passed" (:text %))) (held-notices s))))
              (passed-review! s)
              (is (true? (:granted? (lands! d s autonomous?))) "reviewed again, it lands"))))))))

;; [no-slice-lands-under-a-review-that-has-not-passed]: how the newest review ended, where it leaves the slice, and what its conductor is told
(def ^:private unpassed-reviews
  {:agent     [[:review-owed :address-findings] #"what the implementation review left owed"]
   :person    [[:slice-implemented :review-slice] #"the person's answer to what the implementation review left them"]
   :timed-out [[:slice-implemented :review-slice] #"the implementation review of the slice's batch"]})

(defn- review-ended!
  "The newest review of slice `s`'s batch, ended `status`, leaving the person an assumption where it owes them."
  [s status]
  (let [append! ws/append-entry!]
    (with-redefs [ws/append-entry! (fn [p' ws k body]
                                     (append! p' ws k (cond-> body
                                                        (= :person status) (str/replace ":person []" ":person [\"canvas.x/holds\"]"))))]
      (reviews/review! p s status))))

(deftest a-granted-landing-whose-newest-review-did-not-pass-goes-back-to-the-review
  (doseq [[state [declared settle!]] settled-qa, [status [placed told]] unpassed-reviews, autonomous? [false true]]
    (testing (str state " " status (if autonomous? " autonomous" " supervised"))
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly declared)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)]
              (settle! s)
              (in-mode! d autonomous?)
              (is (:under-way? (lands! d s autonomous?)))
              (let [given (:occurrence (grants-of d s))]
                (review-ended! s status)
                (is (= state (:state (:qa (pipeline/of p s)))))
                (is (= placed ((juxt :at (comp :stage :next)) (pipeline/of p s))))
                (is (some? (pipeline/slice-held p s)))
                (let [t (conductor-told s)]
                  (is (re-find told t))
                  (is (not (re-find #"nido workstream:pr:land" t)) "and no landing"))
                (lane/wakes! p *core*)
                (is (= 1 (count (held-notices s))) "its conductor is woken")
                (passed-review! s)
                (is (= :slice-landing (:at (pipeline/of p s))))
                (is (= [true given] ((juxt :granted? :occurrence) (grants-of d s))) "and it lands under the same grant")))))))))

(deftest an-uncleared-slice-hears-of-its-review-only-under-a-granted-landing
  ;; [a-held-slice-is-told-what-it-owes]: passed, then built on, with no clearance
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly nil)]
        (let [[d c]  (coordinated-drain)
              census (:seq (drain/newest-census (ws/read-ws p d)))
              plan   (in-turn c #(lane/plan! p d {:instances ["g@s-1"] :rests-on [] :census census}))
              _      (deliver-wakes! d)
              s      (:slice (start-slice! d plan))]
          (passed-review! s)
          (built! s)
          (is (= :unsettled (:reason (pipeline/slice-held p s))))
          (lane/wakes! p *core*)
          (is (empty? (held-notices s)) "its review is the next step of work already directed")
          (slice-cmd! s "pressed" {:command :give-grant :grant :merge :by "person"})
          (swap! (:states *core*) assoc-in [s :inbox] {})
          (lane/wakes! p *core*)
          (is (= [true] (mapv #(boolean (re-find #"its review has not passed" (:text %))) (held-notices s)))))))))

(deftest what-a-review-leaves-the-person-is-put-to-them
  ;; [what-a-review-leaves-the-person-reaches-them]
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly nil)]
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (is (:under-way? (lands! d s false)))
          (review-ended! s :person)
          (is (= ["canvas.x/holds"] (:review-asks (pipeline/of p s))))
          (let [t (conductor-told s)]
            (is (re-find #"canvas\.x/holds" t))
            (is (re-find #"(?s)Ask the person.*nido design:accept.*nido review:loop" t) "their answer first, then the review"))
          (built! s)
          (is (nil? (:review-asks (pipeline/of p s))) "built on since: what it asked is asked again by the next review"))))))

(deftest an-instance-moved-onto-a-granted-slice-sends-it-back-to-its-review
  ;; [no-slice-lands-under-a-review-that-has-not-passed]
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly nil)]
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)
              plan  (plan-of s)
              one   (first (:instances (first (filter #(= plan (:seq %)) (drain/plans (ws/read-ws p d))))))]
          (drain/move-instance! p d {:instance one :from plan :to :out})
          (passed-review! s)
          (is (:under-way? (lands! d s false)))
          (drain/move-instance! p d {:instance one :to {:plan plan}})
          (is (= [:slice-implemented :review-slice] ((juxt :at (comp :stage :next)) (pipeline/of p s))))
          (lane/wakes! p *core*)
          (is (= 1 (count (held-notices s)))))))))

(deftest a-slice-fixed-after-a-findings-round-owes-its-review-before-its-qa
  ;; [newest-walk-decides-placement] [a-held-slice-is-told-what-it-owes]: one that landed, reopened by the round
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly :browser)]
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)
              at    #(:at (pipeline/of p s))
              ;; what a pass posts it, once heard
              told  (fn []
                      (let [before (set (map :id (held-notices s)))]
                        (lane/wakes! p *core*)
                        (swap! (:states *core*) assoc-in [s :inbox] {})
                        (mapv :text (remove (comp before :id) (held-notices s)))))]
          (walked! s)
          (slice-append! s :merged {:commit "abcdef1" :url "u" :title "t"})
          (is (empty? (told)) "landed, its close still to be recorded: nothing is owed")
          (slice-append! s :closed {:outcome :done :note "landed"})
          (findings/file! p s {:items [{:id "f1" :summary "off" :severity :tweak}]})
          (is (ws/stands-landed? p s) "one reopened stands landed still")
          (is (= :findings-open (at)))
          (is (re-find #"findings are open" (str (first (told)))))
          (is (empty? (told)) "once")
          (findings/resolve! p s ["f1"] "abcdef2")
          (built! s)
          (is (= [:slice-implemented :review-slice] ((juxt :at (comp :stage :next)) (pipeline/of p s))))
          (is (re-find #"its review has not passed" (str (first (told)))))
          (passed-review! s)
          (is (= :qa-owed (at)) "reviewed again, its QA is next")
          (is (re-find #"QA has not been walked" (str (first (told))))))))))

(deftest a-slice-reopened-after-its-drain-closed-is-told-what-it-owes
  ;; [a-held-slice-is-told-what-it-owes]
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly :browser)]
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (walked! s)
          (slice-append! s :merged {:commit "abcdef1" :url "u" :title "t"})
          (slice-append! s :closed {:outcome :done :note "landed"})
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
          (lane/close! *core* p d)
          (is (some? (ws/closure (ws/read-ws p d))))
          (lane/wakes! p *core*)
          (is (empty? (held-notices s)) "landed and closed, it owes nothing")
          (findings/file! p s {:items [{:id "f1" :summary "off" :severity :tweak}]})
          (dotimes [_ 2] (lane/wakes! p *core*))
          (is (= [true] (mapv #(boolean (re-find #"findings are open" (:text %))) (held-notices s))) "once")
          (findings/resolve! p s ["f1"] "abcdef2")
          (built! s)
          (swap! (:states *core*) assoc-in [s :inbox] {})
          (lane/wakes! p *core*)
          (is (some #(re-find #"its review has not passed" (:text %)) (held-notices s))))))))

(defn- ask!
  "The conductor of `s` asks the person a question, which the core alone holds."
  [s]
  (slice-cmd! s "turn" {:command :start-job :job "q1" :unit nil :spec {:executor :fake :instructions "i"}})
  (slice-cmd! s "asked" {:command :record-outcome :job "q1" :attempt 1 :outcome :asked :call {:id "call-1" :question "Which one?"}})
  (slice-cmd! s "asks" {:command :raise-operator-ask :ask "a1" :binds #{"q1"} :content {:question "Which one?"}}))

(deftest a-question-only-the-core-holds-holds-the-slices-landing
  ;; [landing-granted-in-two-places]
  (doseq [autonomous? [false true]]
    (testing (if autonomous? "autonomous" "supervised")
      (with-tmp
        (fn []
          (let [[d c] (coordinated-drain)
                s     (cleared-slice d c)]
            (in-mode! d autonomous?)
            (is (:events (ask! s)))
            (is (re-find #"a question on it waits" (str (:message (pipeline/slice-held p s)))))
            (is (= :unsettled (refused #(lane/land! *core* p s))))
            (let [seen (get (#'work/drain-observed p [s]) s)]
              (is (nil? (:lands seen)) "Land slice is not offered")
              (is (= {:at :blocked :stage :answer-blocker :by :person} (:waits seen))))
            (lane/advance! p *core*)
            (is (= [0 false] ((juxt (comp count :requests) :granted?) (grants-of d s))) "and spends none of nido's requests")
            (slice-cmd! s "answers" {:command :answer-operator-ask :ask "a1" :answer "the first" :by :person})
            (is (true? (:granted? (lands! d s autonomous?))) "answered, it lands")))))))

(deftest a-slice-with-work-under-way-is-woken-for-nothing-it-waits-on
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly :browser)]
        (let [[d c] (coordinated-drain)
              s     (cleared-slice d c)]
          (swap! (:states *core*) assoc-in [s :jobs "j1"] {:id "j1" :unit "u" :status :running})
          (lane/wakes! p *core*)
          (is (empty? (held-notices s)))
          (swap! (:states *core*) assoc-in [s :jobs "j1" :status] :completed)
          (lane/wakes! p *core*)
          (is (= 1 (count (held-notices s))) "until it stops with that left"))))))

;; ── a drain is closed only with nothing open on it ─────────────────────────────

(def ^:private open-on-a-drain
  {:blocked       [#"question"          #(slice-append! % :blocker {:summary "which?" :after "a" :needs "Which one?"})]
   :findings-open [#"findings are open" #(slice-append! % :findings {:round 1 :items [{:id "f1" :summary "off" :severity :tweak}]})]})

(defn- exhausted-drain! []
  (let [[d] (coordinated-drain)]
    (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
    d))

(deftest a-drain-with-something-open-is-closed-by-nobody
  ;; [no-drain-closes-with-something-open]
  (doseq [[at [words open!]] open-on-a-drain]
    (testing (name at)
      (with-tmp
        (fn []
          (let [d (exhausted-drain!)
                e (do (open! d)
                      (is (= at (:at (pipeline/of p d))))
                      (try (lane/close! *core* p d) nil (catch clojure.lang.ExceptionInfo e e)))]
            (is (= :unsettled (:reason (ex-data e))))
            (is (re-find words (str (some-> e ex-message))) "the refusal names it")
            (lane/set-mode! p d :autonomous)
            (lane/advance! p *core*)
            (is (nil? (ws/closure (ws/read-ws p d))) "nido's pass waits too")
            (is (empty? (ws/entries-of p d :exit-observed)))
            (if (= :blocked at)
              (ws/append-entry! p d {:kind :blocker-answered}
                                (pr-str {:format :blocker-answered :blocker-seq (:seq (last (ws/entries-of p d :blocker)))
                                         :summary "The first."}))
              (do (lane/wakes! p *core*)
                  (let [[wake & more] (filter #(str/starts-with? (:id %) "wake:findings:") (wakes d))
                        named         (mapv #(str "nido:" (second %)) (re-seq #"nido ([a-z-]+:[a-z:-]*[a-z])" (str (:text wake))))]
                    (is (and wake (empty? more)) "its coordinator hears of the findings")
                    ;; [no-wake-directs-what-only-the-person-may-run]
                    (is (= ["nido:workstream:entry:add"] named))
                    (is (not-any? @#'gate/person-tasks named)))
                  (ws/append-entry! p d {:kind :findings-resolved}
                                    (pr-str {:format :findings-resolved :round 1 :items ["f1"] :by "abcdef1"}))))
            (lane/advance! p *core*)
            (is (= :done (:outcome (ws/closure (ws/read-ws p d)))) "and closes it once settled")))))))

(deftest a-question-only-the-core-holds-keeps-the-drain-open
  ;; [close-held-while-something-is-open]
  (with-tmp
    (fn []
      (let [d (exhausted-drain!)]
        (ask! d)
        (is (= :unsettled (refused #(lane/close! *core* p d))))
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (is (nil? (ws/closure (ws/read-ws p d))))
        (let [seen (get (#'work/drain-observed p [d]) d)]
          (is (re-find #"a question on it waits" (str (:close-held seen))))
          (is (= [:blocked :person] ((juxt :at :by) (:waits seen))) "the person's to answer"))
        (slice-cmd! d "answers" {:command :answer-operator-ask :ask "a1" :answer "the first" :by :person})
        (lane/advance! p *core*)
        (is (= :done (:outcome (ws/closure (ws/read-ws p d)))))))))

(deftest one-slice-nobody-can-read-stops-no-other
  ;; [wakes-pass-over-what-cannot-be-read] [advance-passes-over-what-cannot-be-read]
  (with-tmp
    (fn []
      (with-redefs [project/qa (constantly :browser)]
        (let [[d c]  (coordinated-drain)
              broken (cleared-slice d c)
              held   (cleared-slice d c)
              ready  (cleared-slice d c)]
          (slice-plan! ready nothing-visible)
          (slice-append! broken :findings {:round 1 :items [{:id "f1" :summary "off" :severity :tweak}]})
          (history/rewrite! p broken (:seq (last (filter #(= :findings (:kind %)) (:entries (ws/read-ws p broken)))))
                            "{:format :findings :this-will-not")
          (is (thrown? Exception (pipeline/of p broken)))
          (in-mode! d true)
          (lane/wakes! p *core*)
          (is (not-any? #(re-find #"findings" (:text %)) (held-notices broken)))
          (is (= 1 (count (held-notices held))) "one after it is told what it owes")
          (lane/advance! p *core*)
          (is (true? (:granted? (grants-of d ready))) "and another is landed")
          (is (false? (:granted? (grants-of d broken)))))))))

(deftest one-drain-nobody-can-read-stops-no-other
  ;; [advance-passes-over-what-cannot-be-read]
  ;; Each of the two in turn, so whichever the pass comes to first is once the unreadable one.
  (doseq [pick [first second]]
    (with-tmp
      (fn []
        (let [ds         [(exhausted-drain!) (exhausted-drain!)]
              broken     (pick ds)
              other      (first (remove #{broken} ds))
              close-held pipeline/close-held
              err        (java.io.StringWriter.)]
          (doseq [d ds] (lane/set-mode! p d :autonomous))
          (with-redefs [pipeline/close-held (fn [project id]
                                              (if (= broken id)
                                                (throw (NullPointerException. "no such field"))
                                                (close-held project id)))]
            (binding [*err* err] (lane/advance! p *core*)))
          (is (re-find (re-pattern (str broken ".*no such field")) (str err)) "it is said")
          (is (nil? (ws/closure (ws/read-ws p broken))) "nothing is closed on that reading")
          (is (= :done (:outcome (ws/closure (ws/read-ws p other)))) "and the other is closed"))))))

(deftest nido-grants-nothing-a-slice-the-land-checks-refuse-or-the-coordinator-did-not-clear
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            plan   (in-turn c #(lane/plan! p d {:instances ["g@x"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            ready  (:slice (start-slice! d plan))
            plan2  (in-turn c #(lane/plan! p d {:instances ["g@y"] :rests-on [] :census census}))
            _      (deliver-wakes! d)
            unrev  (:slice (start-slice! d plan2))]
        (passed-review! ready)
        (in-turn c #(lane/clear! p d unrev))
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (is (empty? (:requests (grants-of d ready))) "reviewed, but not cleared")
        (is (empty? (:requests (grants-of d unrev))) "cleared, but its review has not passed")))))

(deftest a-request-the-core-has-no-answer-for-is-asked-again-under-its-key
  ;; [autonomous-pass-grants-cleared-landings]: a pass cut off between the entry and the grant.
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)]
        (lane/set-mode! p d :autonomous)
        (drain/grant-landing! p d {:slice s})
        (is (false? (:granted? (grants-of d s))))
        (lane/advance! p *core*)
        (is (= 1 (count (:requests (grants-of d s)))) "the request is completed, not made again")
        (is (:under-way? (grants-of d s)))
        (lane/advance! p *core*)
        (is (= 1 (count (:requests (grants-of d s)))))))))

(deftest a-renewal-cut-off-before-its-spend-is-completed-not-wasted
  ;; [failed-landing-renewed-to-a-cap]: a renewal is its :landing-granted, the failed grant spent and
  ;; the grant given again. A pass cut off after the entry — before the spend, or by a spend that
  ;; committed nothing and threw — completes the spend and then the give under the entry's keys, so
  ;; the request is not lost to the core refusing a grant it still holds.
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)]
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (refuse-landing-step! s)
        (testing "cut off after the entry"
          (drain/grant-landing! p d {:slice s :renews (:occurrence (grants-of d s))})
          (lane/advance! p *core*)
          (is (= 2 (count (:requests (grants-of d s)))))
          (is (= {:under-way? true :grant-by "nido"} (select-keys (grants-of d s) [:under-way? :grant-by]))))
        (testing "the cap's last request, whose spend throws"
          (refuse-landing-step! s)
          (binding [*core* (assoc *core* :spend! (fn [& _] (throw (ex-info "core down" {}))))]
            (lane/advance! p *core*))
          (is (= 3 (count (:requests (grants-of d s)))))
          (is (:failed? (grants-of d s)) "the failed grant is still held")
          (lane/advance! p *core*)
          (is (= 3 (count (:requests (grants-of d s)))) "no request is spent on completing it")
          (is (= {:under-way? true :grant-by "nido"} (select-keys (grants-of d s) [:under-way? :grant-by]))
              "the last landing is attempted"))))))

(deftest a-close-rests-on-no-exit-a-newer-census-undid
  ;; [drain-closes-on-observed-exit]: an exit an earlier close observed and went no further with is
  ;; taken only while the newest census still reads zero.
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            v     (drain/version (ws/read-ws p d))]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (drain/observe-exit! p d :person)
        (drain/record-census! p d {:recipe v :remaining 2 :due due-all})
        (is (thrown? clojure.lang.ExceptionInfo (lane/close! *core* p d)))
        (is (nil? (ws/closure (ws/read-ws p d))) "the drain stays open")
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (lane/close! *core* p d)
        (is (= :done (:outcome (ws/closure (ws/read-ws p d)))) "closed on an exit observed again")))))

(deftest nido-closes-an-autonomous-drain-once-its-exit-holds
  ;; [drain-closes-on-observed-exit]
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)]
        (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
        (lane/advance! p *core*)
        (is (nil? (ws/closure (ws/read-ws p d))) "supervised: the close is the person's")
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (is (= :done (:outcome (ws/closure (ws/read-ws p d)))))
        (is (= :nido (:by (last (ws/entries-of p d :exit-observed))))
            "the exit observed names who closed it")
        (is (true? (:closed? ((:state *core*) p d))) "closed in the core"))
      (testing "an autonomous drain whose census reads above zero stays open"
        (let [[d _] (coordinated-drain)]
          (lane/set-mode! p d :autonomous)
          (lane/advance! p *core*)
          (is (nil? (ws/closure (ws/read-ws p d)))))))))

(deftest the-briefs-state-the-mode
  ;; [brief-states-the-mode]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)]
        (let [b (lane/coordinator-brief p d)]
          (is (str/includes? b "Mode: supervised"))
          (is (str/includes? b "Claim: approved (#") "the brief names the claim the recipe is a method for")
          (is (str/includes? b "Landing a slice and closing the drain are the person's"))
          (is (str/includes? b "Approving or rejecting a recipe is always the person's"))
          (is (str/includes? b "what you escalate reaches the person")))
        (lane/set-mode! p d :autonomous)
        (let [b (lane/coordinator-brief p d)]
          (is (str/includes? b "Mode: autonomous on its claim"))
          (is (str/includes? b "is landed by nido"))
          (is (str/includes? b "closes itself"))
          (is (str/includes? b "names no instance UNBOUND") "the exit is stated as exit-holds? reads it")
          (is (str/includes? b "the graduation is no part of the exit but what else the close waits for"))
          (is (not (str/includes? b "residue item")))
          (is (not (str/includes? b "Landing a slice and closing the drain are the person's"))))
        (let [census (:seq (drain/newest-census (ws/read-ws p d)))
              plan   (in-turn c #(lane/plan! p d {:instances ["g@z"] :rests-on [] :census census}))
              _      (deliver-wakes! d)
              s      (:slice (start-slice! d plan))]
          (is (str/includes? (lane/slice-brief! p s) "Landing is never yours to start")))))))

(deftest a-slice-is-briefed-on-its-batch
  ;; [a-slice-is-briefed-on-its-batch]: a slice resumed after its coordinator moved an instance off is not sent back to it.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
              v (drain/approve-recipe!
                 p d (drain/propose-recipe!
                      p d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders []
                                                :counter {:command "bb countdown"}}}))
              c (drain/record-census! p d {:recipe v :remaining 3 :due due-all})
              s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a" "g@b" "g@c"] :rests-on []
                                                                :census c})
                                    :nido)]
          (is (str/includes? (lane/slice-brief! p s) "- g@a — element a\n- g@b — element b\n- g@c — element c\n"))
          (is (not (str/includes? (lane/slice-brief! p s) "moved off this batch")))
          (let [plan (:plan (drain/slice-birth (ws/read-ws p s)))]
            (drain/move-instance! p d {:instance "g@c" :from plan :to :closing}))
          (let [b (lane/slice-brief! p s)]
            (is (str/includes? b "- g@a — element a\n- g@b — element b\n"))
            (is (not (str/includes? b "- g@c — element c")))
            (is (str/includes? b "moved off this batch by the drain's coordinator: g@c (to the closing batch) — not yours")))))
      (finally (fs/delete-tree tmp)))))

(defn- briefed-slice!
  "A drain with an approved recipe and a census, and a slice started on a plan of `instances`:
   `[drain census slice plan-seq]`."
  [instances]
  (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
        v (drain/approve-recipe!
           p d (drain/propose-recipe!
                p d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders ["o"]
                                          :counter {:command "bb countdown"}}}))
        c (drain/record-census! p d {:recipe v :remaining 3 :due due-all})
        n (drain/plan-slice! p d {:instances instances :rests-on [] :census c})
        s (drain/start-slice! p d n :nido)]
    [d c s n]))

(deftest a-slice-brief-names-where-a-moved-instance-went
  ;; [a-slice-brief-names-where-a-moved-instance-went]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [[d c s n] (briefed-slice! ["g@a" "g@b" "g@c" "g@x"])
              other    (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})]
          (drain/move-instance! p d {:instance "g@b" :from n :to {:plan other}})
          (drain/move-instance! p d {:instance "g@c" :from n :to :closing})
          (drain/move-instance! p d {:instance "g@x" :from n :to :out})
          (is (str/includes? (lane/slice-brief! p s)
                             (str "- moved off this batch by the drain's coordinator: "
                                  "g@b (to plan " other "), g@c (to the closing batch), g@x (out of every batch)"
                                  " — not yours\n"))
              "each moved instance is named with its destination, in the plan's order")
          (testing "the newest destination is the one named"
            (drain/move-instance! p d {:instance "g@b" :from other :to :out})
            (is (str/includes? (lane/slice-brief! p s) "g@b (out of every batch), g@c")))
          (testing "an instance moved back onto the batch is held again, and named as moved off no more"
            (drain/move-instance! p d {:instance "g@c" :to {:plan n}})
            (let [b (lane/slice-brief! p s)]
              (is (str/includes? b "- g@c — element c"))
              (is (str/includes? b "coordinator: g@b (out of every batch), g@x (out of every batch) — not yours\n"))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-slice-brief-is-unchanged-with-nothing-moved
  ;; [a-slice-brief-is-unchanged-with-nothing-moved]: the brief main rendered, byte for byte.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [[d _ s n] (briefed-slice! ["g@a" "g@b"])
              v         (drain/version (ws/read-ws p d))]
          (is (= (str "You are slice " s " of drain " d ", under its recipe version " v ". "
                      "The drain's claim is established; your job is to make each instance of your batch hold, "
                      "following its recipe — no more — and to write no design of your own. Your review holds "
                      "you to exactly these instances.\n\n"
                      "Your batch (plan " n " on the drain) — each instance is its generic's claim of "
                      "one element, `<generic>@<element>`:\n"
                      "- g@a — element a\n- g@b — element b\n"
                      "\n"
                      "Steps:\n- s\n\n"
                      "Ready gates — every one passes before you hand back ready:\n- g\n\n"
                      "Standing orders:\n- o\n\n"
                      "When an instance does not fit the recipe, record it — `nido drain:misfit :instance \"…\" :note \"…\"` "
                      "from this session — and end your turn: the drain's coordinator answers it. When every ready "
                      "gate passes, end your turn saying the slice is ready. Landing is never yours to start: it is "
                      "granted on this slice — by the person, or by nido on an autonomous drain — and then your "
                      "conductor directs it.")
                 (lane/slice-brief! p s)))))
      (finally (fs/delete-tree tmp)))))

;; ── the drain's claim ───────────────────────────────────────────────────────

(deftest a-canvas-claim-lands-as-its-own-canvas-only-commit-naming-the-drain
  (is (nil? (lane/canvas-landing-problem ["canvas/claims/pure.clj"] ["canvas"] "State the purity claim\n\nDrain: ws-d" "ws-d")))
  (is (re-find #"changes nothing" (lane/canvas-landing-problem [] ["canvas"] "Drain: ws-d" "ws-d")))
  (is (re-find #"more than the canvas: src/app.clj"
               (lane/canvas-landing-problem ["canvas/claims/pure.clj" "src/app.clj"] ["canvas"] "Drain: ws-d" "ws-d")))
  (is (re-find #"does not name the drain ws-d" (lane/canvas-landing-problem ["canvas/x.clj"] ["canvas"] "a claim" "ws-d")))
  (testing "a path merely starting like a spec dir is not under it"
    (is (re-find #"more than the canvas" (lane/canvas-landing-problem ["canvas-old/x.clj"] ["canvas"] "ws-d" "ws-d")))))

(defn- held-claim! [d & [holder]]
  (ws/append-entry! p d {:kind :intent}
                    (pr-str {:format :intent :goal "Every renderer is pure." :done-when ["Every renderer is pure."]}))
  (ws/append-entry! p d {:kind :design}
                    (pr-str {:format :design :envisioned true :intent {:seq (count (:entries (ws/read-ws p d)))}
                             :summary "Every renderer is pure." :scope ["app.render"]
                             :serves {} :argue [] :establishes {(or holder "rule") [1]}
                             :design {:elements {(or holder "rule") {:doc "The rule."}}
                                      :generics {"pure" {:doc "Pure." :owner (or holder "rule") :select '[(plays ?r ?n)]}}}}))
  (count (:entries (ws/read-ws p d))))

(deftest the-brief-of-a-pending-claim-says-the-answer-its-lever-takes
  (with-tmp
    (fn []
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            n (held-claim! d)
            b (lane/coordinator-brief p d)]
        (is (str/includes? b (str "#" n " waits on the person's approval as design")))
        (is (str/includes? b (str "`nido drain:claim :project brian :drain " d " :design " n)) "the lever that records their approval, naming the drain")
        (is (str/includes? b (str "one option reading exactly `Approve claim #" n "`")) "the one answer the lever takes")))))

(deftest a-claim-is-approved-by-where-the-project-declares-its-design
  (with-tmp
    (fn []
      (let [checkout (str (fs/create-temp-dir {:prefix "nido-claim-checkout"}))]
        (try
          (with-redefs [project/list-projects (fn [] {"brian" {:directory checkout}})]
            (let [d   (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit "every renderer pure"})
                  dsn (held-claim! d)]
              (testing "no canvas: a commit is refused, and the claim is folded into the held design"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no canvas" (lane/approve-claim! p d {:design dsn :commit "abcdef12"})))
                (is (= {:standing :held :generics [{:says "Pure." :held-by "rule"}]} (lane/claim-landing p d dsn)))
                (testing "a design that states no generic is not approvable, and is not said to be"
                  (ws/append-entry! p d {:kind :design}
                                    (pr-str (dissoc (ws/entry-at-seq p d dsn) :seq :at :design)))
                  (let [bare (count (:entries (ws/read-ws p d)))]
                    (is (= {:standing :missing} (lane/claim-landing p d bare)))
                    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"states no generic" (lane/approve-claim! p d {:design bare}))))
                  (ws/append-entry! p d {:kind :design} (pr-str (dissoc (ws/entry-at-seq p d dsn) :seq :at))))
                (lane/approve-claim! p d {:design (count (:entries (ws/read-ws p d)))})
                (is (contains? (:generics (rf/read-design p)) "pure")))
              (testing "with a canvas: the approval names the commit that landed it"
                (fs/create-dirs (fs/path checkout "canvas"))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"lands as its own canvas-only commit naming"
                      (lane/approve-claim! p d {:design dsn})))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds no commit"
                      (lane/approve-claim! p d {:design dsn :commit "abcdef12"}))))))
          (finally (fs/delete-tree checkout)))))))


(deftest the-brief-prints-each-open-plans-hold
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            c   (:seq (drain/newest-census (ws/read-ws p d)))
            a   (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b   (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :start :after-landing :census c})
            x   (drain/plan-slice! p d {:instances ["g@x"] :rests-on [] :census c})
            plan-line (fn [brief n] (some #(when (str/starts-with? % (str "- #" n " ")) %) (str/split-lines brief)))]
        (drain/refuse-start! p d x :base-failed "conflict")
        (let [brief (lane/coordinator-brief p d)]
          (is (str/includes? (plan-line brief a) "nothing holds it: nido starts it next"))
          (is (str/includes? (plan-line brief b) (str "held: rests on plans " a)))
          (is (str/includes? (plan-line brief x) "held: its start was refused")))
        (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "again" :recipe (assoc a-recipe :steps ["t"])}))
        (is (str/includes? (plan-line (lane/coordinator-brief p d) a) "held: the drain can start no slice — the drain has no census"))))))

(deftest the-brief-names-a-plan-nothing-can-start-without-its-batch
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            c    (:seq (drain/newest-census (ws/read-ws p d)))
            old  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            new  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c :replaces old})
            gone (drain/plan-slice! p d {:instances ["g@b"] :rests-on [new] :census c})
            _    (drain/withdraw-plan! p d gone "not now")
            brief (lane/coordinator-brief p d)
            line (fn [n] (some #(when (str/starts-with? % (str "- #" n " ")) %) (str/split-lines brief)))]
        (is (= (str "- #" old " replaced") (line old)))
        (is (= (str "- #" gone " withdrawn") (line gone)))
        (is (str/includes? (line new) "g@a"))))))

(deftest a-plan-the-cap-holds-names-each-slice-filling-it-and-is-no-residue
  ;; Reported from clutch brian: a plan whose rest was met sat behind the cap and the brief listed
  ;; its instance only as residue no started batch holds. A slice awaiting its merge fills no slot.
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)
            c     (:seq (drain/newest-census (ws/read-ws p d)))
            base  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            one   (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})
            two   (drain/plan-slice! p d {:instances ["g@c"] :rests-on [] :census c})
            held  (drain/plan-slice! p d {:instances ["g@quiz"] :rests-on [base] :start :after-landing :census c})
            sb    (drain/start-slice! p d base :nido)
            _     (landed! sb)
            s1    (drain/start-slice! p d one :nido)
            s2    (drain/start-slice! p d two :nido)]
        (passed-review! s1)
        (drain/clear-slice! p d s1)
        (let [brief   (with-redefs [nido.coordinator.source.drain/default-cap 1]
                        (lane/coordinator-brief p d))
              line    (some #(when (str/starts-with? % (str "- #" held " ")) %) (str/split-lines brief))
              residue (second (re-find #"(?s)Residue[^\n]*\n(.*?)\nOpen escalations" brief))]
          (is (str/includes? line "held: the drain's cap of 1 is full"))
          (is (not (str/includes? line s1)) "cleared, it waits on its merge alone")
          (is (str/includes? line (str s2 " started")))
          (is (not (str/includes? residue "g@quiz")) "the held plan's instance is no residue")
          (is (str/includes? residue "g@x") "an instance no plan holds still is"))))))

;; ── the graduation of a computed generic (D9) ──────────────────────────────

(defn- owing-graduation
  "A drain whose canvas claim has the computed generic `pure`, every instance live: its exit holds
   and owes a graduation. [drain drain]."
  []
  (let [[d c] (coordinated-drain)]
    (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due [] :computed ["pure"]})
    [d c]))

(def ^:private pure-generic
  "The generic `pure` as fukan's element reading lists it."
  {:sort :fukan.fabric.generic/Generic :doc "A rule is\n   pure."})

(def ^:private pure-claim
  "Its graduation claim as the element reading lists it."
  {:sort :canvas.vocab.claim/Claim
   :doc  "The law 'A rule is pure.' enforces, of every element playing its role, what the generic's instances did."})

(def ^:private before-graduation {"pure" pure-generic "other" {:sort :canvas.vocab.claim/Claim :doc "Else."}})
(def ^:private after-graduation  {"pure-graduated" pure-claim "other" {:sort :canvas.vocab.claim/Claim :doc "Else."}})

(defn- with-commits
  "Run `f` with the project's repository answering every commit as held, and `facts` — {:on-main?
   :paths :message} — of each, fukan's element reading of its canvas going from `:before` at its
   parent to `:after` at it (the generic `pure` graduated, unless `facts` says otherwise)."
  [facts f]
  (let [{:keys [before after]} (merge {:before before-graduation :after after-graduation} facts)]
    (with-redefs-fn {#'lane/commit-held?    (constantly true)
                     #'lane/canvas-elements (fn [_ rev] (if (re-find #"[-^]$" rev) before after))
                     #'lane/commit-facts    (fn [_ _] facts)}
      f)))

(def ^:private graduation-facts
  {:on-main? true :paths ["canvas/claims/pure.clj"]})

(deftest a-drain-owing-a-graduation-is-not-closed-without-it
  (with-tmp
    (fn []
      (let [[d _] (owing-graduation)]
        (is (= :graduation-owed (refused #(lane/close! *core* p d))))
        (is (nil? (ws/closure (ws/read-ws p d))) "the drain stays open")
        (is (not (:closed? ((:state *core*) p d))) "and open in the core")
        (testing "a commit that is not the graduation is refused as one"
          (with-commits (assoc graduation-facts :message (str "Graduate pure\n\nDrain: " d) :paths ["canvas/claims/pure.clj" "src/app.clj"])
            #(is (= :not-a-graduation (refused (fn [] (lane/close! *core* p d {:graduated "9a9a9a9a"}))))))
          (with-commits (assoc graduation-facts :message "Graduate pure")
            #(is (= :not-a-graduation (refused (fn [] (lane/close! *core* p d {:graduated "9a9a9a9a"}))))))
          (with-commits (assoc graduation-facts :message (str "Drain: " d) :on-main? false)
            #(is (= :not-landed (refused (fn [] (lane/close! *core* p d {:graduated "9a9a9a9a"})))))))
        (testing "nor is one that does not graduate the generic"
          (doseq [canvas [{:after (assoc after-graduation "pure" pure-generic)}
                          {:after (dissoc after-graduation "pure-graduated")}
                          {:after (assoc after-graduation "pure-graduated" {:sort :canvas.vocab.claim/Claim :doc "A law holds."})}
                          {:before (dissoc before-graduation "pure")}
                          {:after {:unread "fukan did not list its elements: timeout"}}]]
            (with-commits (merge graduation-facts {:message (str "Drain: " d)} canvas)
              #(is (= :not-a-graduation (refused (fn [] (lane/close! *core* p d {:graduated "9a9a9a9a"})))) (pr-str canvas))))
          (is (nil? (ws/closure (ws/read-ws p d)))))
        (testing "the person's close takes the graduation, and the records name it"
          (with-commits (assoc graduation-facts :message (str "Graduate pure to a law\n\nDrain: " d))
            #(lane/close! *core* p d {:graduated "9a9a9a9a"}))
          (is (= :done (:outcome (ws/closure (ws/read-ws p d)))))
          (is (= "9a9a9a9a" (:graduated (last (ws/entries-of p d :exit-observed)))))
          (is (str/includes? (str (:note (last (ws/entries-of p d :closed)))) "9a9a9a9a")))))))

(deftest a-canvas-that-could-not-be-read-lists-no-elements-and-says-so
  (with-redefs [lane/materialize-canvas! (fn [& _] (throw (ex-info "canvas/d.clj could not be read" {:unreadable "canvas/d.clj"})))]
    (is (re-find #"canvas/d.clj could not be read" (str (:unread (#'lane/canvas-elements :p "9a9a")))))))

(deftest a-graduation-is-checked-on-the-element-reading
  ;; [a-computed-generic-graduates-at-exit]: fukan's reading of the canvas decides the generic is
  ;; gone and its graduation claim declared; whether a law enforces it is the graduation claim's,
  ;; judged by the slice's review [a-graduation-is-judged-by-its-slice]
  (let [why    @#'lane/ungraduated
        before {"canvas.a/pure" pure-generic "canvas.b/pure" pure-generic "canvas.b/tidy" (assoc pure-generic :doc "Tidy.")}
        after  {"canvas.a/pure-graduated" pure-claim "canvas.b/pure" pure-generic}]
    (is (nil? (why before after ["canvas.a/pure"]))
        "the generic gone and its graduation claim declared; another namespace's generic of the same name is not the one owed")
    (is (re-find #"still declares" (why before (assoc after "canvas.a/pure" pure-generic) ["canvas.a/pure"])))
    (is (re-find #"declares no claim canvas.a/pure-graduated" (why before (dissoc after "canvas.a/pure-graduated") ["canvas.a/pure"])))
    (is (re-find #"declares no claim canvas.a/pure-graduated"
                 (why before (assoc after "canvas.a/pure-graduated" (assoc pure-claim :sort :Module)) ["canvas.a/pure"]))
        "an element of the graduation claim's id that is no Claim is not the claim")
    (is (re-find #"does not quote the generic's statement: \"A rule is pure\""
                 (why before (assoc after "canvas.a/pure-graduated" (assoc pure-claim :doc "The law holds.")) ["canvas.a/pure"])))
    (is (re-find #"canvas.b/tidy" (why before after ["canvas.a/pure" "canvas.b/tidy"]))
        "each one owed, not the first alone")
    (is (re-find #"declares no generic" (why (dissoc before "canvas.a/pure") after ["canvas.a/pure"]))
        "a commit whose parent declares no such generic replaces none")
    (is (re-find #"declares no generic" (why (assoc before "canvas.a/pure" pure-claim) after ["canvas.a/pure"]))
        "an element of that id that is no Generic is not the generic")
    (is (re-find #"timeout" (why before {:unread "fukan did not list its elements: timeout"} ["canvas.a/pure"]))
        "a reading that did not answer graduates nothing")))

(deftest a-commits-canvas-is-materialized-from-the-repository
  (let [dir (str (fs/create-temp-dir {:prefix "graduation-"}))
        git (fn [& args] (let [r (#'lane/sh dir (into ["git" "-c" "user.name=t" "-c" "user.email=t@t"] args))]
                           (assert (zero? (:exit r)) (:err r))
                           (str/trim (:out r))))
        put (fn [text] (spit (str (fs/path dir "canvas" "a.clj")) text) (git "add" ".") (git "commit" "-qm" "c"))]
    (try
      (fs/create-dirs (fs/path dir "canvas"))
      (git "init" "-q")
      (put "(ns canvas.a) (Generic pure \"A rule is pure.\" {})\n")
      (put "(ns canvas.a) (Claim pure-graduated \"…\" {})\n")
      (with-redefs-fn {#'lane/project-dir (constantly dir) #'lane/jj-repo? (constantly false)
                       #'lane/spec-dirs (constantly ["canvas"])}
        #(let [{at :dir done! :done!} (#'lane/materialize-canvas! p (str (git "rev-parse" "HEAD") "^"))]
           (is (str/includes? (slurp (str (fs/path at "canvas" "a.clj"))) "Generic pure") "the canvas as it stood at the revision")
           (done!)
           (is (not (fs/exists? at)) "and gone once done")))
      (finally (fs/delete-tree dir)))))

(deftest the-approve-claim-button-finds-the-commit-that-landed-the-claim
  ;; the button names no commit; in a canvas project the approval cites one
  (doseq [jj? [false true]]
    (testing (if jj? "in a jj repository" "in a git repository")
      (with-tmp
        (fn []
          (let [dir    (str (fs/create-temp-dir {:prefix "nido-claim-landing"}))
                run    (fn [& args] (let [r (#'lane/sh dir args)] (assert (zero? (:exit r)) (:err r)) (str/trim (:out r))))
                git    (fn [& args] (apply run "git" "-c" "user.name=t" "-c" "user.email=t@t" args))
                commit (fn [file text message]
                         (fs/create-dirs (fs/parent (fs/path dir file)))
                         (spit (str (fs/path dir file)) text)
                         (git "add" ".")
                         (git "commit" "-qm" message)
                         (git "rev-parse" "HEAD"))
                land   (fn [] (git "update-ref" "refs/remotes/origin/main" "HEAD")
                         (when jj? (if (fs/exists? (fs/path dir ".jj")) (run "jj" "git" "import") (run "jj" "git" "init" "--colocate"))))
                pure   #(str "(ns canvas.a (:require [canvas.strata :as strata] [canvas.typed] canvas.plain))\n(Module other \"o\")\n(Generic pure \"" % "\" {:owner strata/rule :select '[(plays ?r ?n)]})\n")
                press  (fn [d n] (work/resolve-gate! p d :approve-claim (str n)))]
            (try
              (git "init" "-q")
              (with-redefs [project/list-projects (fn [] {"brian" {:directory dir}})]
                (let [d    (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit "every renderer pure"})
                      at   (fn [] (drain/claim-approval (assoc (ws/read-ws p d) :project p)))
                      n    (held-claim! d "canvas.strata/rule")]
                  (commit "canvas/a.clj" "(ns canvas.a)\n" "The canvas")
                  (commit "src/a.clj" (pure "In code.") (str "Code naming " d))
                  (land)
                  (let [c (commit "canvas/a.clj" (pure "A rule is pure.") (str "State the claim\n\nDrain: " d))]
                    (is (re-find #"main holds none" (str (:because (press d n)))) "one not on main yet landed nothing")
                    ;; [claim-landing-is-what-approving-would-take]
                    (is (= {:standing :missing} (lane/claim-landing p d n)))
                    (is (nil? (at)))
                    (land)
                    (testing "a reading that failed is not a claim that is missing, and is not kept"
                      (doseq [[v fail why] [[#'lane/materialize-canvas! (fn [& _] (throw (ex-info "jj timed out" {}))) "jj timed out"]
                                            [#'lane/commit-facts        (fn [& _] (throw (ex-info "it was torn" {}))) "it was torn"]
                                            ;; a fault of the reading's own, over a canvas that is good Clojure
                                            [#'lane/generics-in         (fn [& _] (throw (ex-info "it was misread" {}))) "it was misread"]]]
                        (with-redefs-fn {v fail}
                          #(do (is (= {:standing :unread :why why} (lane/claim-landing p d n)))
                               (is (re-find (re-pattern (str "main could not be read to find it \\(" why "\\)")) (str (:because (press d n))))
                                   "and the refusal says what was thrown")))))
                    (is (= {:standing :landed :commits [c] :generics [{:says "A rule is pure." :held-by "rule"}]}
                           (lane/claim-landing p d n))
                        "found once main moved, in the words the commit states")
                    (is (= :landed (get-in (work/drain p d) [:claim :standing])) "as the drain's page reads it")
                    (with-redefs [lane/claim-landings (fn [& _] (throw (ex-info "looked again" {})))]
                      (is (= [c] (:commits (lane/claim-landing p d n))) "and not looked for again while main stands"))
                    (is (= {:decision :done} (press d n)))
                    (is (= [n c] ((juxt :design :commit) (at))))
                    (testing "a restated claim waits for a landing of its own"
                      (let [m (count (:entries (do (ws/append-entry! p d {:kind :design}
                                                                     (pr-str (dissoc (ws/entry-at-seq p d n) :seq :at)))
                                                   (ws/read-ws p d))))]
                        (is (re-find #"main holds none" (str (:because (press d m)))) "the first claim's commit is spent")
                        (doseq [[file text] [["canvas/b.clj" "(ns canvas.b)\n(Claim rule-kept \"Kept.\" {:owner strata/rule})\n"]
                                             ["canvas/c.clj" "(ns canvas.c (:require [canvas.strata :as strata]))\n(Generic tidy \"Tidy.\" {:owner strata/shelf})\n"]
                                             ;; an element of the same name in another namespace
                                             ["canvas/f.clj" "(ns canvas.f (:require [canvas.shelf :as strata]))\n(Generic pure \"Of a shelf.\" {:owner strata/rule})\n"]
                                             ["canvas/g.clj" "(ns canvas.g)\n(Pattern rule \"Its own.\" (Generic pure \"Of another.\" {}))\n"]
                                             ["canvas/a.clj" (str (pure "A rule is pure.") "(Claim more \"More.\" {:owner strata/rule})\n")]
                                             ["canvas/d.clj" "(ns canvas.d)\n(Generic pure \"Cut off"]]]
                          (commit file text (str "A slice's canvas for " d))
                          (land)
                          (is (re-find #"main holds none" (str (:because (press d m))))
                              "a slice's own canvas commit naming the drain is not the claim's landing"))
                        (fs/delete (fs/path dir "canvas" "d.clj"))
                        (commit "canvas/b.clj" "(ns canvas.b)\n" (str "Take the broken file out for " d))
                        (testing "nor is one that only moves the Generic"
                          (let [moved (str/replace (pure "A rule is pure.") "canvas.a " "canvas.moved ")]
                            (fs/delete (fs/path dir "canvas" "a.clj"))
                            (commit "canvas/moved.clj" moved (str "Rename its file for " d))
                            (spit (str (fs/path dir "canvas" "moved.clj")) "(ns canvas.moved)\n")
                            (commit "canvas/b.clj" (str "(ns canvas.b (:require [canvas.strata :as s]))\n"
                                                        "(Generic pure \"A rule is pure.\" {:owner s/rule :select '[(plays ?r ?n)]})\n")
                                    (str "Move it to another file for " d))
                            (land)
                            (is (re-find #"main holds none" (str (:because (press d m))))))
                          (commit "canvas/b.clj" "(ns canvas.b)\n" (str "Take it out for " d)))
                        (commit "canvas/a.clj" (pure "A rule reads nothing.") (str "Restate it for " d))
                        (commit "canvas/e.clj" "(ns canvas.strata)\n(Pattern rule \"The rule.\" (Generic tight \"Tight.\" {}))\n" (str "And more for " d))
                        (land)
                        (is (re-find #"main holds several" (str (:because (press d m)))) "and two are the person's to tell apart")
                        (is (= [:several 2 nil] ((juxt :standing (comp count :commits) :generics) (lane/claim-landing p d m))))
                        (is (= n (:design (at))))
                        (let [one (first (:commits (lane/claim-landing p d m)))]
                          (is (:ok (work/drain-act! p d :approve-claim (str m "@" one))) "the page's Approve names the commit it showed")
                          (is (= [m one] ((juxt :design :commit) (at)))))
                        (git "update-ref" "-d" "refs/remotes/origin/main")
                        (when jj? (run "jj" "git" "import"))
                        (is (= {:standing :unread :why "the project's checkout names no main of origin"} (lane/claim-landing p d m)) "a main that cannot be read is not one without it"))))))
              (finally (fs/delete-tree dir)))))))))

(deftest a-waiting-claim-is-looked-for-when-its-answer-can-have-changed
  (doseq [jj? [true false]]
    (testing (if jj? "in a jj checkout" "in a git checkout")
      (with-tmp
        (fn []
          (let [root   (fs/create-temp-dir {:prefix "nido-claim-look"})
                at     #(str (fs/path root %))
                run    (fn [dir & args] (let [r (#'lane/sh dir args)] (assert (zero? (:exit r)) (:err r)) (str/trim (:out r))))
                git    (fn [dir & args] (apply run dir "git" "-c" "user.name=t" "-c" "user.email=t@t" args))
                push   (fn [file text message]
                         (fs/create-dirs (fs/parent (fs/path (at "other") file)))
                         (spit (str (fs/path (at "other") file)) text)
                         (git (at "other") "add" ".")
                         (git (at "other") "commit" "-qm" message)
                         (git (at "other") "push" "-q" "origin" "HEAD:main")
                         (git (at "other") "rev-parse" "HEAD"))
                pure   "(ns canvas.a (:require [canvas.strata :as strata] [canvas.typed] canvas.plain))\n(Generic pure \"A rule is pure.\" {:owner strata/rule :select '[(plays ?r ?n)]})\n"
                notes  (atom [])
                core   {:note-claim! (fn [_ ws-id note] (swap! notes conj (assoc note :ws ws-id)) {:events []})}
                look   (fn [tip now] (reset! notes []) (lane/look-for-claims! p core tip now) @notes)
                minute 60000]
            (try
              (git (str root) "init" "-q" "--bare" "-b" "main" "origin")
              (git (str root) "clone" "-q" "origin" "other")
              (let [c1 (push "canvas/a.clj" "(ns canvas.a)\n" "The canvas")]
                (if jj? (run (str root) "jj" "git" "clone" "--colocate" "origin" "co") (git (str root) "clone" "-q" "origin" "co"))
                (with-redefs [project/list-projects (fn [] {"brian" {:directory (at "co")}})]
                  (let [d    (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit "every renderer pure"})
                        n    (held-claim! d "canvas.strata/rule")
                        here #(when jj? (run (at "co") "jj" "--ignore-working-copy" "log" "--no-graph" "-r" "@" "-T" "commit_id"))
                        was  (here)]
                    (spit (str (fs/path (at "co") "edited.txt")) "a person's edit\n")
                    (is (= [{:ws d :design n :standing :missing :main c1 :looked-at 0}] (look c1 0)))
                    (is (= [] (look c1 minute)) "not again while main stands")
                    (let [c2 (push "canvas/a.clj" pure (str "State the claim for " d))]
                      (is (= [] (look c1 minute)) "nor before main was seen to move")
                      (is (= [{:ws d :design n :standing :landed :commits [c2] :main c2 :looked-at minute
                               :generics [{:says "A rule is pure." :held-by "rule"}]}]
                             (look c2 minute))
                          "a commit the checkout did not hold is fetched, and the claim answered from it")
                      (is (= was (here)) "the person's edit is not snapshotted by the fetch")
                      (let [c3 (push "canvas/b.clj" "(ns canvas.b)\n" "Another")]
                        (fs/move (at "origin") (at "away"))
                        (let [[note & more] (look c3 0)]
                          (is (nil? more))
                          (is (= {:ws d :design n :standing :unread :main c3 :looked-at 0} (dissoc note :why))
                              "a fetch that fails is unread at the new main, never the old main's answer")
                          (is (re-find #"origin could not be fetched" (:why note))))
                        (is (= [] (look c3 (dec minute))))
                        (is (= [:unread] (map :standing (look c3 minute))) "tried again after the wait")
                        (is (= [] (look c3 (dec (* 3 minute)))) "which has doubled")
                        (fs/move (at "away") (at "origin"))
                        (testing "one the core did not take is tried again by the next pass"
                          (binding [*err* (java.io.StringWriter.)]
                            (lane/look-for-claims! p {:note-claim! (fn [& _] (throw (ex-info "down" {})))} c3 (* 3 minute))))
                        (is (= [[:landed [c2] c3]] (map (juxt :standing :commits :main) (look c3 (* 3 minute)))))
                        (is (= [] (look c3 (* 300 minute)))))
                      (testing "a claim written again is looked for at once"
                        (ws/append-entry! p d {:kind :design} (pr-str (dissoc (ws/entry-at-seq p d n) :seq :at)))
                        (is (= [(inc n)] (map :design (look (git (at "other") "rev-parse" "HEAD") 0)))))
                      (testing "and one approved no more"
                        (with-redefs [drain/pending-claim (constantly nil)]
                          (is (= [] (look "elsewhere" 0)))))))))
              (finally (fs/delete-tree root)))))))))

(deftest a-claim-nido-holds-is-looked-for-without-a-main
  (with-tmp
    (fn []
      (let [checkout (str (fs/create-temp-dir {:prefix "nido-claim-look"})) notes (atom [])]
        (try
          (with-redefs [project/list-projects (fn [] {"brian" {:directory checkout}})]
            (let [d (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit "every renderer pure"})
                  n (held-claim! d)]
              (lane/look-for-claims! p {:note-claim! (fn [_ ws-id note] (swap! notes conj [ws-id note]))} nil 5)
              (is (= [[d {:design n :standing :held :generics [{:says "Pure." :held-by "rule"}] :looked-at 5}]] @notes))))
          (finally (fs/delete-tree checkout)))))))

(deftest a-drain-owing-none-is-given-no-graduation
  (with-tmp
    (fn []
      (let [[d _] (coordinated-drain)]
        (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
        (with-commits (assoc graduation-facts :message (str "Drain: " d))
          #(is (thrown? clojure.lang.ExceptionInfo (lane/close! *core* p d {:graduated "9a9a9a9a"}))))
        (is (nil? (ws/closure (ws/read-ws p d))))
        (is (int? (lane/close! *core* p d)) "and closes as before without one")))))

(deftest the-coordinator-is-woken-to-plan-the-graduation-and-records-it
  (with-tmp
    (fn []
      (let [[d c] (owing-graduation)]
        (lane/set-mode! p d :autonomous)
        (lane/advance! p *core*)
        (is (nil? (ws/closure (ws/read-ws p d))) "nido does not close a drain owing a graduation")
        (is (= :graduation-owed (refused #(#'lane/close-as! *core* p d :nido))) "its close is refused")
        (lane/wakes! p *core*)
        (lane/wakes! p *core*)
        (let [ws (filter #(str/starts-with? (:id %) "wake:graduation-owed:") (wakes d))]
          (is (= ["wake:graduation-owed:pure"] (map :id ws)) "woken once for the generics owed")
          (is (str/includes? (:text (first ws)) ":graduation true")))
        (is (str/includes? (lane/coordinator-brief p d) "Graduation owed at exit (D9): pure"))
        (is (str/includes? (lane/coordinator-brief p d) "nido drain:graduate :commit"))
        (testing "the graduation is planned as a slice briefed on the generics it replaces"
          (deliver-wakes! d)
          (let [census (:seq (drain/newest-census (ws/read-ws p d)))
                plan   (in-turn c #(lane/plan! p d {:graduation true :rests-on [] :census census}))
                s      (:slice (start-slice! d plan))
                b      (lane/slice-brief! p s)]
            (is (str/includes? b "its GRADUATION (D9)"))
            (is (str/includes? b "- pure"))
            (is (str/includes? b (str "whose message names " d)))
            (is (str/includes? b "holds these claims:\n- pure-graduated")
                "its batch is the graduation claim of the generic owed [a-graduation-is-judged-by-its-slice]")
            (is (= ["pure-graduated"] (drain/batch-held (ws/read-ws p d) (first (filter #(= plan (:seq %)) (drain/plans (ws/read-ws p d))))))
                "which its review holds the slice's tip to")
            (is (str/includes? b "(Claim <generic>-graduated"))
            (is (str/includes? b "Steps:\n") "beside the recipe verbatim")
            (is (str/includes? b "Ready gates — every one passes"))
            (is (str/includes? b "Standing orders:\n"))))
        (testing "only the coordinator records it"
          (with-commits (assoc graduation-facts :message (str "Drain: " d))
            #(is (= :not-the-coordinator (refused (fn [] (lane/graduate! p d "7b7b7b7b")))))))
        (with-commits (assoc graduation-facts :message (str "Drain: " d) :after before-graduation)
          #(is (= :not-a-graduation (refused (fn [] (in-turn c (fn [] (lane/graduate! p d "7b7b7b7b"))))))))
        (with-commits (assoc graduation-facts :message (str "Graduate pure\n\nDrain: " d))
          #(in-turn c (fn [] (lane/graduate! p d "7b7b7b7b"))))
        (is (str/includes? (lane/coordinator-brief p d) "Graduated to laws in 7b7b7b7b: pure"))
        (lane/advance! p *core*)
        (is (= :done (:outcome (ws/closure (ws/read-ws p d)))) "recorded, nido closes it")
        (is (= "7b7b7b7b" (:graduated (last (ws/entries-of p d :exit-observed)))))))))

(deftest a-graduation-slice-is-briefed-on-its-batch-not-on-the-debt
  ;; [a-slice-is-briefed-on-its-batch]: a generic first read computed after the plan is not this
  ;; slice's — its brief follows the batch, which batch-held reads
  (with-tmp
    (fn []
      (let [[d c] (owing-graduation)]
        (deliver-wakes! d)
        (let [census (:seq (drain/newest-census (ws/read-ws p d)))
              plan   (in-turn c #(lane/plan! p d {:graduation true :rests-on [] :census census}))
              s      (:slice (start-slice! d plan))]
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due [] :computed ["pure" "tidy"]})
          (is (= ["pure" "tidy"] (drain/graduation-owed (ws/read-ws p d))))
          (let [b (lane/slice-brief! p s)]
            (is (str/includes? b "- pure"))
            (is (not (str/includes? b "tidy")))))))))

;; ── a slice returned ────────────────────────────────────────────────────────

(defn- returned-notices [s] (filterv #(str/starts-with? (:id %) "slice:returned:") (wakes s)))

(deftest a-returned-slice-hears-the-coordinators-words-once
  ;; [a-returned-slice-hears-the-coordinators-words]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)
            n     (in-turn c #(lane/return! p d s "Rerun the gate on the merged tree."))]
        (is (empty? (:jobs ((:state *core*) p s))) "nothing of the slice runs")
        (lane/wakes! p *core*)
        (lane/wakes! p *core*)
        (let [[{:keys [id text]} & more] (returned-notices s)]
          (is (empty? more) "once")
          (is (= (str "slice:returned:" n) id))
          (is (str/includes? text "Rerun the gate on the merged tree."))
          (is (str/includes? text "never the person's"))
          (is (str/includes? text "it grants nothing"))
          (is (str/includes? text "But a landing granted on this slice since goes first")))
        (is (= :notice (:kind (first (vals (:inbox ((:state *core*) p s))))))
            "it waits in the slice conductor's inbox, which wakes it")
        (testing "the brief lists the lever, and the slice with what it was returned for"
          (let [b (lane/coordinator-brief p d)]
            (is (str/includes? b "nido drain:return :slice"))
            (is (str/includes? b (str "returned by you at #" n ": Rerun the gate")))))
        (testing "one a clearance withdrew before it was posted is not posted"
          (in-turn c #(lane/return! p d s "Again."))
          (in-turn c #(lane/clear! p d s))
          (lane/wakes! p *core*)
          (is (= 1 (count (returned-notices s))))
          (is (not (str/includes? (lane/coordinator-brief p d) "returned by you"))))
        (testing "nor one a clearance withdrew after the pass read the drain"
          (in-turn c #(lane/return! p d s "Once more."))
          (let [events   @#'lane/return-events
                cleared? (atom false)]
            (with-redefs-fn {#'lane/return-events
                             (fn [w slice]
                               (let [es (doall (events w slice))]
                                 (when (and (seq es) (compare-and-set! cleared? false true))
                                   (in-turn c #(lane/clear! p d s)))
                                 es))}
              #(lane/wakes! p *core*))
            (is @cleared?)
            (is (= 1 (count (returned-notices s))))))))))

(deftest a-return-is-not-heard-under-a-landing
  ;; [a-return-is-not-heard-under-a-landing]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)
            unit  (some :name (ws/sessions p s))]
        (in-turn c #(lane/return! p d s "Rebase it."))
        (testing "a landing the person granted since the return holds it back"
          (is (= :granted (:granted (lane/land! *core* p s))))
          (lane/wakes! p *core*)
          (is (empty? (returned-notices s)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"landing is under way"
                                (in-turn c #(lane/return! p d s "More."))))
          (is (:under-way? (grants-of d s)) "and the landing is untouched"))
        (testing "failed, it is heard once no turn of the slice runs, and the person's grant stands"
          (slice-cmd! s "t1" {:command :start-job :job "t1" :unit unit :spec {:executor :fake :instructions "land"}})
          (refuse-landing-step! s)
          (lane/wakes! p *core*)
          (is (empty? (returned-notices s)) "not while a turn of it runs")
          (is (:granted? (grants-of d s)))
          (slice-cmd! s "t1-end" {:command :record-outcome :job "t1" :attempt 1 :outcome :failed})
          (lane/wakes! p *core*)
          (let [[{:keys [text]} & more] (returned-notices s)]
            (is (empty? more))
            (is (str/includes? text "The person's landing grant on this slice, whose landing failed, still stands"))
            (is (str/includes? text "return doesn't take it back"))
            (is (not (str/includes? text "Landing is still granted on this slice only"))))
          (is (= {:granted? true :failed? true :grant-by "person" :occurrence 1}
                 (select-keys (grants-of d s) [:granted? :failed? :grant-by :occurrence]))
              "the very grant the person gave"))))))

(deftest a-return-spends-only-a-failed-grant-nido-gave
  ;; [a-return-is-not-heard-under-a-landing]
  (doseq [[by spent?] [["nido" true] ["person" false] [nil false] ["someone" false]]]
    (testing (str "a grant given by " (pr-str by))
      (with-tmp
        (fn []
          (let [[d c] (coordinated-drain)
                s     (cleared-slice d c)
                unit  (some :name (ws/sessions p s))]
            (in-turn c #(lane/return! p d s "Rebase it."))
            ((:grant! *core*) p s by "give")
            (is (:under-way? (grants-of d s)))
            (lane/wakes! p *core*)
            (is (empty? (returned-notices s)) "held back while its landing is under way")
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"landing is under way"
                                  (in-turn c #(lane/return! p d s "More."))))
            (slice-cmd! s "t1" {:command :start-job :job "t1" :unit unit :spec {:executor :fake :instructions "land"}})
            (refuse-landing-step! s)
            (lane/wakes! p *core*)
            (is (empty? (returned-notices s)) "not while a turn of it runs")
            (is (:granted? (grants-of d s)) "nor is anything spent meanwhile")
            (slice-cmd! s "t1-end" {:command :record-outcome :job "t1" :attempt 1 :outcome :failed})
            (lane/wakes! p *core*)
            (lane/wakes! p *core*)
            (let [[{:keys [text]} & more] (returned-notices s)]
              (is (empty? more) "once")
              (is (= (not spent?) (:granted? (grants-of d s))))
              (is (= (not spent?) (str/includes? (str text) "The person's landing grant on this slice")))
              (is (= spent? (str/includes? (str text) "Landing is still granted on this slice only by the person"))))))))))

(deftest a-return-never-spends-a-grant-the-person-gave-meanwhile
  ;; [a-return-is-not-heard-under-a-landing]
  (with-tmp
    (fn []
      (let [[d c]    (coordinated-drain)
            s        (cleared-slice d c)
            unit     (some :name (ws/sessions p s))
            spend    (:spend! *core*)
            renewed? (atom false)]
        (in-turn c #(lane/return! p d s "Rebase it."))
        ((:grant! *core*) p s "nido" "give")
        (slice-cmd! s "t1" {:command :start-job :job "t1" :unit unit :spec {:executor :fake :instructions "land"}})
        (refuse-landing-step! s)
        (slice-cmd! s "t1-end" {:command :record-outcome :job "t1" :attempt 1 :outcome :failed})
        (lane/wakes! p (assoc *core* :spend! (fn [proj slice k & by]
                                               (when (compare-and-set! renewed? false true)
                                                 (spend proj slice nil)
                                                 ((:grant! *core*) proj slice "person" nil))
                                               (apply spend proj slice k by))))
        (is @renewed?)
        (is (= [true "person"] ((juxt :granted? :grant-by) (grants-of d s))))
        (is (empty? (returned-notices s)) "held back: the person's landing is under way")))))

(deftest nido-lands-no-returned-slice-until-it-is-cleared-again
  ;; [no-landing-granted-on-a-withdrawn-clearance]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)]
        (lane/set-mode! p d :autonomous)
        (in-turn c #(lane/return! p d s "One gate is missing."))
        (lane/advance! p *core*)
        (is (empty? (:requests (grants-of d s))) "the clearance is older than the return")
        (in-turn c #(lane/clear! p d s))
        (testing "a return between nido's request and its give keeps the grant from being given"
          (let [request! drain/grant-landing!]
            (with-redefs [drain/grant-landing! (fn [& args]
                                                 (let [n (apply request! args)]
                                                   (in-turn c #(lane/return! p d s "And another."))
                                                   n))]
              (lane/advance! p *core*)))
          (is (= 1 (count (:requests (grants-of d s)))))
          (is (false? (:granted? (grants-of d s)))))
        (testing "nor is it given by a pass that read the clearance before the return"
          (with-redefs-fn {#'lane/grantable (constantly [s])} #(lane/advance! p *core*))
          (is (= 1 (count (:requests (grants-of d s)))))
          (is (false? (:granted? (grants-of d s)))))
        (in-turn c #(lane/clear! p d s))
        (lane/advance! p *core*)
        (is (:under-way? (grants-of d s)) "cleared again, it lands")
        (is (= 1 (count (:requests (grants-of d s)))) "on the request already made")))))

(deftest a-returned-slice-hands-back-anew
  ;; [a-returned-slice-hands-back-anew]
  (with-tmp
    (fn []
      (let [[d c] (coordinated-drain)
            s     (cleared-slice d c)
            unit  (str s "--slice-g1")
            slice! (fn [k v] (swap! (:states *core*) assoc-in [s k] v))
            jobs! (fn [& statuses]
                    (slice! :jobs (into {} (map-indexed (fn [i st] [(str "u" i) {:id (str "u" i) :unit unit :status st}])) statuses)))
            handed (fn [] (lane/wakes! p *core*)
                     (count (filter #(str/starts-with? (:id %) (str "wake:handed-back:" s)) (wakes d))))]
        (jobs! :completed)
        (is (= 0 (handed)) "cleared")
        (in-turn c #(lane/return! p d s "Rerun the gate."))
        (is (= 0 (handed)) "returned, and not yet heard by the slice")
        (is (= 0 (handed)) "in its conductor's inbox")
        (slice! :inbox {})
        (jobs! :completed :running)
        (is (= 0 (handed)) "the returned work runs")
        (jobs! :completed :completed)
        (is (= 1 (handed)))
        (is (= 1 (handed)) "once")
        (testing "returned again, it hands back though its conductor started no more work"
          (in-turn c #(lane/return! p d s "Still missing."))
          (is (= 1 (handed)))
          (slice! :inbox {})
          (is (= 2 (handed))))
        (testing "and though its returned work ended on a review that did not pass"
          (in-turn c #(lane/return! p d s "And the last gate."))
          (is (= 2 (handed)))
          (unresolved-review! s)
          (slice! :inbox {})
          (is (= 3 (handed)))
          (is (= 3 (handed)) "once")
          (is (some #(str/includes? (:text %) "no passed review of it stands") (wakes d))))
        (testing "and though no unit of it ever had a job"
          (in-turn c #(lane/return! p d s "Start it."))
          (jobs!)
          (is (= 3 (handed)))
          (slice! :inbox {})
          (is (= 4 (handed))))
        (testing "but not while a landing of it is under way"
          (jobs! :completed :completed :completed)
          ((:grant! *core*) p s "person" nil)
          (is (= 4 (handed))))))))

;; [drain-wakes-are-census-and-landings]
(deftest a-rebase-the-core-makes-hands-no-slice-back-again
  (with-tmp
    (fn []
      (let [[d c]  (coordinated-drain)
            s      (cleared-slice d c)
            unit   (str s "--slice-g1")
            job!   (fn [id more] (swap! (:states *core*) assoc-in [s :jobs id]
                                        (merge {:id id :unit unit :status :completed} more)))
            handed (fn [] (lane/wakes! p *core*)
                     (count (filter #(str/starts-with? (:id %) (str "wake:handed-back:" s)) (wakes d))))]
        (in-turn c #(lane/return! p d s "Rerun the gate."))
        (handed)
        (swap! (:states *core*) assoc-in [s :inbox] {})
        (job! "u1" {})
        (is (= 1 (handed)))
        (job! "r1" {:spec {:executor :command :job-type :core-rebase}})
        (is (= 1 (handed)) "main moved, and the core rebased it")
        ;; a wake an older release posted, when it counted the rebase as a job of the slice's
        (let [review (:seq (last (filter #(= :review (:kind %)) (:entries (ws/read-ws p s)))))
              back   (:seq (last (drain/standing-returns (ws/read-ws p d) s)))]
          (swap! (:states *core*) update-in [d :notices] conj (str "wake:handed-back:" s ":" review ":2:returned-" back)))
        (is (= 2 (handed)) "the older one, and no new one")
        (job! "u2" {})
        (is (= 3 (handed)) "sent on to more work, it hands back anew")))))

(deftest a-phased-slice-wakes-its-drain-as-landed-once-its-last-phase-has
  ;; [drain-wakes-are-census-and-landings]
  (with-tmp
    (fn []
      (let [[d c]  (coordinated-drain)
            census (:seq (drain/newest-census (ws/read-ws p d)))
            a      (in-turn c #(lane/plan! p d {:instances ["g@a"] :rests-on [] :census census}))
            after  (in-turn c #(lane/plan! p d {:instances ["g@b"] :rests-on [a] :start :after-landing :census census}))
            _      (deliver-wakes! d)
            s      (:slice (start-slice! d a))
            n      (phases/two-phased! p s)
            heard  (fn [] (lane/wakes! p *core*)
                     (filterv #(re-find #"^wake:(landed|dropped):" (:id %)) (wakes d)))]
        ;; as nido told of the first merge before it knew of phases
        ((:notice! *core*) p d (str "wake:landed:" s) "told")
        (passed-review! s)
        (phases/first-landed! p s n)
        (is (= 1 (count (heard))) "between phases it is neither landed nor given up")
        (is (= :rests-unmet (refused #(start-slice! d after))))
        (phases/second-opened! p s n)
        (is (= 1 (count (heard))))
        (passed-review! s)
        (phases/merged! p s n)
        (is (= 2 (count (heard))) "told, though an earlier phase's landing was")
        (is (= 2 (count (heard))) "once")
        (deliver-wakes! d)
        (is (string? (:slice (start-slice! d after))))))))

(defn- coordinator-turn!
  "A turn of drain `d`'s coordinator, begun `after-ms` from now, having heard every wake posted to it."
  [d id after-ms]
  (swap! (:states *core*) update d
         #(-> % (assoc :inbox {})
              (assoc-in [:jobs id] {:id id :unit nil :status :completed
                                    :machine {:opened-at (+ after-ms (System/currentTimeMillis))}}))))

(deftest an-upgrade-wakes-nobody-again-for-a-landing-heard-under-its-old-name
  ;; [drain-wakes-are-census-and-landings]: before reopenings were named, every landing of a slice had one key
  (doseq [open? [true false], outcome [:done :dropped]]
    (testing (str (if open? "open" "closed") " drain, " outcome)
      (with-tmp
        (fn []
          (let [[d c] (coordinated-drain)
                s     (cleared-slice d c)
                old   (str (if (= :done outcome) "wake:landed:" "wake:dropped:") s)
                about (fn [] (filterv #(str/includes? (:id %) (str ":" s)) (wakes d)))
                end!  (fn [] (when (= :done outcome) (passed-review! s)) (ws/close! p s outcome nil :nido))]
            (ws/close! p s :dropped nil :nido)
            (ws/reopen! p s :in-progress)
            (end!)
            ((:notice! *core*) p d old "old wake")
            (let [before (count (about))]
              (coordinator-turn! d "after" 1000)
              (when-not open?
                (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
                (lane/close! *core* p d))
              (dotimes [_ 2] (lane/wakes! p *core*))
              (is (= before (count (about))) "nothing of it is told again")
              (when open?
                (testing "one that lands or closes after the upgrade is told once"
                  (ws/reopen! p s :in-progress)
                  (swap! (:states *core*) assoc-in [d :jobs "after" :machine :opened-at] 1)
                  (end!)
                  (dotimes [_ 2] (lane/wakes! p *core*))
                  (is (= (inc before) (count (about)))))))))))))

(deftest a-slice-under-way-at-the-upgrade-repeats-nothing-and-old-ones-are-left-alone
  ;; [a-held-slice-is-told-what-it-owes] [positions-owed-by-mode]
  (doseq [autonomous? [false true]]
    (testing (if autonomous? "autonomous" "supervised")
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d c]   (coordinated-drain)
                  census  (:seq (drain/newest-census (ws/read-ws p d)))
                  slice!  (fn [n] (let [plan (in-turn c #(lane/plan! p d {:instances [n] :rests-on [] :census census}))]
                                    (deliver-wakes! d)
                                    (:slice (start-slice! d plan))))
                  built   (doto (slice! "g@s-1") built!)
                  reviewd (doto (slice! "g@s-2") built! passed-review!)
                  cleared (doto (slice! "g@s-3") built! passed-review!)
                  _       (in-turn c #(lane/clear! p d cleared))
                  landed  (doto (slice! "g@s-4") built! passed-review!)
                  _       (slice-append! landed :merged {:commit "abcdef1" :url "u" :title "t"})
                  _       (ws/close! p landed :done nil :nido)
                  dropped (doto (slice! "g@s-5") built!)
                  _       (ws/close! p dropped :dropped nil :nido)
                  placed  #(let [at (pipeline/of p %)] [(:at at) (get-in at [:next :stage]) (pipeline/owed-by at)])]
              (in-mode! d autonomous?)
              (is (= [:slice-implemented :review-slice] (take 2 (placed built))) "implemented: its review is next")
              (doseq [s [reviewd cleared]]
                (is (= [:qa-unplanned :plan-qa :agent] (placed s)) "reviewed: only the QA plan it never had is owed"))
              (dotimes [_ 3] (lane/wakes! p *core*) (lane/advance! p *core*))
              (is (= [0 1 1 0 0] (mapv (comp count held-notices) [built reviewd cleared landed dropped]))
                  "each one held is told once, and one landed or closed is told nothing")
              (doseq [s [built reviewd cleared]]
                (is (not-any? #{:intent :goals :baseline :design} (map :kind (:entries (ws/read-ws p s)))))
                (is (not (re-find #"the design is NOT cleared|the intent \(" (conductor-told s))) "nor is a design asked of it"))
              (slice-plan! cleared nothing-visible)
              (is (true? (:granted? (lands! d cleared autonomous?))) "the review and the clearance it had still count"))))))))

(deftest a-press-holds-over-what-is-raised-before-the-landings-own-look
  ;; [a-held-slices-landing-waits-under-its-grant]
  (doseq [autonomous? [false true], names-pr? [true false]]
    (testing (str (if autonomous? "autonomous" "supervised") (if names-pr? " by pull request" " by push"))
      (with-tmp
        (fn []
          (with-redefs [project/qa (constantly :browser)]
            (let [[d c] (coordinated-drain)
                  s     (cleared-slice d c)
                  calls (atom 0)
                  land! #(with-redefs [rcwd/project+ws-from-cwd (constantly [p s])
                                       ws/turn-ws               (constantly nil)
                                       landing/names-pr?        (constantly names-pr?)
                                       landing/on-its-way       (constantly nil)
                                       landing/land!            (fn [& _] (swap! calls inc) {:status :ok :via :auto})
                                       envision/review-first!   (constantly nil)
                                       change/arc-tip           (constantly "abc")]
                           (try (:status (task/pr-land* {})) (catch clojure.lang.ExceptionInfo e (ex-message e))))]
              (when names-pr? (ws/add-ref! p s {:adapter :github :id "o/r#1"}))
              (slice-plan! s nothing-visible)
              (in-mode! d autonomous?)
              (is (:under-way? (lands! d s autonomous?)))
              (let [given (:occurrence (grants-of d s))]
                (slice-append! s :findings {:round 1 :items [{:id "f1" :summary "off" :severity :tweak}]})
                (is (re-find #"findings are open" (str (land!))))
                (is (zero? @calls))
                (is (:under-way? (grants-of d s)) "the landing waits, and has not failed")
                (dotimes [_ 2] (lane/advance! p *core*) (lane/wakes! p *core*))
                (is (= 1 (count (held-notices s))) "the slice is told, once")
                (findings/resolve! p s ["f1"] "abcdef2")
                (passed-review! s)
                (slice-plan! s nothing-visible)
                (is (= :slice-landing (:at (pipeline/of p s))))
                (is (re-find #"Owed now: the landing granted on this slice" (conductor-told s)))
                (is (= :ok (land!)))
                (is (= [1 given] [@calls (:occurrence (grants-of d s))]) "under the one grant")))))))))
