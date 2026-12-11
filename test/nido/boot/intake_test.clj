(ns nido.boot.intake-test
  "An arrival becomes core commands: a spawning fire opens its trigger's unit, with the skill as
   its first turn; a re-emit while that unit works opens nothing; a queue-mode fire pens the
   workstream and opens nothing in the core."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.events :as events]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]))

(defn- with-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {"brian" {:directory (str tmp)}})]
        (cstate/ensure-dirs!)
        (fake-core/with-fake-core f))
      ;; A source's cursor write can still be renaming its .tmp into place as the home is deleted;
      ;; a file vanishing mid-walk, or appearing in a directory the walk already emptied, is that
      ;; race, not a failure — walk again.
      (finally (loop [n 5]
                 (when (try (fs/delete-tree tmp) false
                            (catch java.nio.file.NoSuchFileException e
                              (if (pos? n) true (throw e)))
                            (catch java.nio.file.DirectoryNotEmptyException e
                              (if (pos? n) true (throw e))))
                   (Thread/sleep 50)
                   (recur (dec n))))))))

(def ^:private triage
  {:name :triage :skill :triage-bug :payload "{{event/id}} {{event/title}}"
   :source {:type :manual}})

(defn- fire [trigger payload] {:project :brian :trigger trigger :payload payload})

(defn- the-ws [] (ws/find-by-ref :brian :notion "BR-9"))

(deftest a-fire-opens-its-triggers-unit-with-the-skill-as-first-turn
  (with-home
    (fn [c]
      (is (= :opened (work/open-fire! (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash"}))))
      (let [w (the-ws)
            st (get @(:states c) (str "brian/" (:id w)))
            [u & more] (vals (:units st))]
        (is (nil? more))
        (is (= "triage" (:trigger u)))
        (is (= {:spec {:instructions "/fix BR-9 Crash"}} (:first-job u)))
        (is (= {:status :none} (:session u)) "the core provisions its session before the first turn")
        (testing "a re-emit while the unit is open opens nothing"
          (is (= :running (work/open-fire! (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash"}))))
          (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id w)))))))))
      (testing "a source that works a ref once opens nothing on a ref it has a workstream for"
        (is (= :settled (work/open-fire! (fire (assoc triage :name :other)
                                                 {:id "BR-9" :once-per-ref? true}))))))))

(deftest a-phoned-home-fire-is-answered-after-its-unit-has-ended
  ;; The phonehome source keys each event by its message's id, so a replay is the same event.
  (with-home
    (fn [c]
      (let [defect (assoc triage :name :phonehome-defect :skill :fix-nido-defect)
            msg    {:id "BR-9" :kind "defect" :title "Crash"}
            fire   (fn [t p] (assoc (fire t p) :event-id (:id p)))]
        (is (= :opened (work/open-fire! (fire defect msg))))
        (let [k (str "brian/" (:id (the-ws)))]
          ;; The first fix ends before intake, restarted after a crash, emits the message again.
          (swap! (:states c) update-in [k :units]
                 update-vals #(assoc % :status :finished))
          (is (= :opened (work/open-fire! (fire defect msg))) "answered with the first fire's outcome")
          (is (= 1 (count (get-in @(:states c) [k :units])))
              "the message's replay opens no second fix"))))))

(deftest a-display-payload-key-does-not-merge-two-events
  ;; :payload-key may name a display field; two events sharing its value are still two events.
  (with-home
    (fn [c]
      (let [t (assoc triage :payload-key :title)]
        (is (= :opened (work/open-fire! (fire t {:id "BR-9" :title "Crash"}))))
        (is (= :opened (work/open-fire! (fire t {:id "BR-10" :title "Crash"}))))
        (let [w10 (ws/find-by-ref :brian :notion "BR-10")]
          (is (some? w10))
          (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id w10))))))
              "the second event's workstream has its own unit"))))))

(deftest a-queue-mode-fire-pens-and-opens-nothing
  (with-home
    (fn [c]
      (#'intake/route-fire! (fire (assoc triage :intake :queue :skill :fix) {:id "BR-9" :title "Crash"}))
      (is (some? (the-ws)) "penned for the person")
      (is (empty? @(:states c)) "the core is told nothing until the person promotes it"))))

(deftest a-once-per-ref-fire-cut-off-after-its-workstream-is-completed-on-replay
  ;; [fire-key-from-event]: the workstream this fire made is its own birth, not an earlier
  ;; reaction the once-per-ref guard reads as settled — dispatched again, it opens its unit.
  (with-home
    (fn [c]
      (let [routed (assoc (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash" :once-per-ref? true})
                          :event-id "C1|1.0")
            act!   nido.coordinator.work.core/act!]
        (with-redefs [nido.coordinator.work.core/act! (fn [& _] (throw (ex-info "cut off" {})))]
          (is (thrown? Exception (work/open-fire! routed))))
        (is (some? (the-ws)) "its workstream was made before the cut")
        (with-redefs [nido.coordinator.work.core/act! act!]
          (is (= :opened (work/open-fire! routed)) "the interrupted fire is completed, not :settled"))
        (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id (the-ws))))))))
        (testing "another fire on the ref is still settled by it"
          (is (= :settled (work/open-fire! (assoc routed :event-id "C1|2.0")))))))))

(deftest a-fire-cut-off-before-its-birth-is-activated-is-completed-on-replay
  (with-home
    (fn [c]
      (let [routed (assoc (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash"}) :event-id "e1")
            append ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e body]
                                         (if (= :activated (:kind e)) (throw (ex-info "cut off" {})) (append p id e body)))]
          (is (thrown? Exception (work/open-fire! routed))))
        (is (empty? (:entries (the-ws))) "made, and cut off before its :activated")
        (is (= :opened (work/open-fire! routed)))
        (is (= 1 (count (ws/entries-of :brian (:id (the-ws)) :activated))) "born activated, as it chose")
        (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id (the-ws))))))))))))

(deftest a-pen-cut-off-after-its-workstream-is-completed-on-replay
  (with-home
    (fn [_]
      (let [routed (assoc (fire (assoc triage :intake :queue :skill :fix) {:id "BR-9" :title "Crash"})
                          :event-id "e1")
            append ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e body]
                                         (if (= :stage-set (:kind e)) (throw (ex-info "cut off" {})) (append p id e body)))]
          (is (thrown? Exception (work/enqueue-inbox! routed))))
        (work/enqueue-inbox! routed)
        (is (= [:incoming] (map :stage (ws/entries-of :brian (:id (the-ws)) :stage-set)))
            "the replay pens it")
        (work/enqueue-inbox! routed)
        (is (= 1 (count (ws/entries-of :brian (:id (the-ws)) :stage-set))) "and pens it once")))))

(deftest a-fire-of-a-run-trigger-starts-a-run-and-no-workstream
  (with-home
    (fn [c]
      (let [groom {:name :review-queue :skill :review-queue :payload "Groom ({{event/id}})."
                   :source {:type :manual} :run? true :session-profile :lite
                   :session-name-prefix "review-queue-"}]
        (#'intake/route-fire! (fire groom {:id "nightly-2026-11-25" :nightly "true"}))
        (let [[[k st] & more] (seq @(:states c))
              id (get-in st [:unit-of-work :id])
              u  (get-in st [:units id])]
          (is (nil? more) "one stream, and it is the run's")
          (is (= (str "work:brian/" id) k))
          (is (re-matches #"review-queue-[0-9a-f]{8}" id))
          (is (= {:trigger "review-queue" :profile :lite :payload {:id "nightly-2026-11-25" :nightly "true"}}
                 (select-keys (:unit-of-work st) [:trigger :profile :payload])))
          (is (= :lite (:profile u)) "its session is made with the trigger's profile")
          (is (false? (get-in u [:first-job :spec :ask?])) "it has nobody to ask")
          (is (.startsWith ^String (get-in u [:first-job :spec :instructions]) "/review-queue Groom (nightly-2026-11-25)."))
          (is (.contains ^String (get-in u [:first-job :spec :instructions]) "{{path/artifacts}}")
              "its turn is told where its artifacts go…")
          (is (= (str (cstate/run-artifacts-dir id)) (get-in u [:first-job :spec :paths "artifacts"]))
              "…by a path kept whole beside the text")
          (is (fs/directory? (cstate/run-artifacts-dir id)))
          (is (nil? (ws/find-by-ref :brian :notion "nightly-2026-11-25")) "no workstream is made for it"))
        (testing "the same fire again starts no second run"
          (#'intake/route-fire! (fire groom {:id "nightly-2026-11-25" :nightly "true"}))
          (is (= 1 (count @(:states c)))))))))

(deftest each-cluster-home-logs-in-as-its-own-declared-role
  (with-redefs [project/list-projects (fn [] {"a" {} "b" {}})
                nido.session.engine/read-session-edn
                (fn [p] (case p
                          "a" {:services [{:type :test-pg :db-user "tester"}
                                          {:type :postgresql :mode :isolated :db-user "dev"}]}
                          "b" {:templates {:pg {:db-user "tmpl"}}
                               :services [{:type :postgresql :mode :shared :db-user "owner"}]}))]
    (is (= {"test-pg" "tester" "state" "dev" "templates" "tmpl" "shared" "tmpl"}
           (#'intake/cluster-db-users))
        "each home from its own declaration — no first-found user broadcast across homes"))
  (with-redefs [project/list-projects (fn [] {"a" {} "b" {}})
                nido.session.engine/read-session-edn
                (fn [p] (case p
                          "a" {:templates {:pg {:db-user "alice"}}}
                          "b" {:templates {:pg {:db-user "bob"}}
                               :services [{:type :postgresql :mode :shared}]}))]
    (is (= {"templates" "alice" "shared" "bob" "state" "user" "test-pg" "user"}
           (#'intake/cluster-db-users))
        "a template-only project declares no shared cluster, so it supplies no shared login")
    (is (= [{:home "templates" :login "alice" :by {"alice" ["a"] "bob" ["b"]}}]
           (#'intake/db-user-conflicts (#'intake/declared-db-users)))
        "and is not a shared-home candidate in the warning either"))
  (with-redefs [project/list-projects (fn [] {"a" {} "b" {}})
                nido.session.engine/read-session-edn
                (fn [p] (case p
                          "a" {:services [{:type :postgresql :mode :isolated :db-user "dev"}]}
                          "b" {:templates {:pg {:db-user "bob"}}
                               :services [{:type :postgresql :mode :shared :clone-from-template true}]}))]
    (is (= "bob" (get (#'intake/home-db-users (nido.session.engine/read-session-edn "b")) "state"))
        "an isolated session of a shared, template-cloned service is a state cluster owned by bob")
    (is (= {"templates" "bob" "shared" "bob" "state" "dev" "test-pg" "user"}
           (#'intake/cluster-db-users)))
    (is (= [{:home "state" :login "dev" :by {"bob" ["b"] "dev" ["a"]}}]
           (#'intake/db-user-conflicts (#'intake/declared-db-users)))
        "so the state home's warning names it beside the private declaration"))
  (with-redefs [project/list-projects (fn [] {"b" {}})
                nido.session.engine/read-session-edn
                (fn [_] {:templates {:pg {:db-user "bob"}}
                         :services [{:type :postgresql :mode :shared :clone-from-template true}]})]
    (is (= "bob" (get (#'intake/cluster-db-users) "state"))
        "with no private declaration anywhere, the state login is still bob's, not the default")))

(deftest a-home-whose-projects-disagree-on-the-db-user-is-warned-of
  (let [declared [["a" {"state" "dev" "test-pg" "user"}]
                  ["b" {"state" "owner" "test-pg" "user" "shared" "tmpl"}]
                  ["c" {"state" "dev"}]]]
    (is (= {"state" "dev" "test-pg" "user" "shared" "tmpl" "templates" "user"}
           (#'intake/cluster-db-users declared))
        "one login per home: the first project by name")
    (is (= [{:home "state" :login "dev" :by {"dev" ["a" "c"] "owner" ["b"]}}]
           (#'intake/db-user-conflicts declared))
        "only the home whose projects disagree; agreeing homes are not conflicts")
    (let [err (java.io.StringWriter.)]
      (binding [*err* err] (#'intake/warn-db-user-conflicts! declared))
      (is (str/includes? (str err) "cluster home state"))
      (is (str/includes? (str err) "logs in to every cluster there as dev"))
      (is (str/includes? (str err) "a cluster of b that refuses it is not measured")))
    (let [err (java.io.StringWriter.)]
      (binding [*err* err] (#'intake/warn-db-user-conflicts! (take 1 declared)))
      (is (= "" (str err)) "no conflict, no warning"))))

;; ── one event, one fire ──────────────────────────────────────────────────────

(def ^:private watched
  {:name :watch :skill :fix :payload "{{event/id}}" :source {:type :test-src :view :bugs}
   :limits {:budget "1h"}})

(defn- deliver-bug! []
  (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                            :event-id "page-1@2026-11-26T10:00:00Z"
                            :payload {:id "BR-9" :title "Crash"}}))

(deftest one-external-event-delivered-twice-fires-once
  (with-home
    (fn [c]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (let [tbp {:brian [watched]}
            units #(count (:units (get @(:states c) (str "brian/" (:id (the-ws))))))]
        (is (= :delivered (deliver-bug!)))
        (is (= :duplicate (deliver-bug!)) "a retry of the delivery, a reconnect, push beside poll")
        (intake/dispatch-claims! tbp)
        (is (= 1 (units)) "one fire")
        (is (= :duplicate (deliver-bug!)) "and its identity stays taken once dispatched")
        (intake/dispatch-claims! tbp)
        (is (= 1 (units)))
        (testing "an envelope dispatched again whole — a host stopped part-way — repeats as a no-op"
          (let [env {:id "page-1@2026-11-26T10:00:00Z"
                     :broadcast {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                                 :payload {:id "BR-9" :title "Crash"}}}]
            ;; the unit is closed meanwhile, so no :running guard stands in front of the key
            (swap! (:states c) update (str "brian/" (:id (the-ws)))
                   (fn [st] (update st :units update-vals #(assoc % :status :closed))))
            (intake/dispatch! env tbp)
            (is (= 1 (units)) "keyed by its target and the envelope's identity")))))))

(deftest a-failed-dispatch-stops-no-other-and-is-taken-back-on-the-next-pass
  (with-home
    (fn [_]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (let [sc       {:type :test-src :view :bugs :project :brian}
            deliver! (fn [sc id] (sources/emit-broadcast! {:type :test-src :source-config sc
                                                           :event-id id :payload {:id id}}))
            seen     (atom [])
            fail?    (atom true)]
        (deliver! sc "a") (deliver! sc "b")
        (with-redefs [intake/dispatch! (fn [env _]
                                         (when (and (= "a" (:id env)) @fail?)
                                           (reset! fail? false)
                                           (throw (ex-info "transient" {})))
                                         (swap! seen conj (:id env)))]
          (intake/dispatch-claims! {})
          (is (= ["b"] @seen) "a later envelope of the same source-config is dispatched in the same pass")
          (is (= #{"a"} (set (map :id (queue/claimed)))) "the failed one stays claimed")
          (intake/dispatch-claims! {})
          (is (= ["b" "a"] @seen) "and is dispatched on the next pass")
          (is (empty? (queue/claimed))))))))

(deftest a-thrown-dispatch-is-kept-with-the-refusal-under-its-wrapper
  ;; [refused-dispatch-shown]: a consumer that aggregates or wraps the core's refusal on its way
  ;; out still has that refusal listed, not only its own words.
  (with-home
    (fn [_]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :project :brian}
                                :event-id "a" :payload {:id "a"}})
      (with-redefs [intake/dispatch! (fn [_ _]
                                       (let [agg (ex-info "notion-sync: p1 not settled on [\"ws-1\"]" {})]
                                         (.addSuppressed agg (ex-info "wrapped"
                                                                      {} (ex-info "unit u1 already retracted" {})))
                                         (throw agg)))]
        (intake/dispatch-claims! {})
        (let [{:keys [refusal]} (first (queue/refused))]
          (is (re-find #"not settled on" refusal))
          (is (re-find #"unit u1 already retracted" refusal) "the core's refusal is kept"))))))

(deftest the-host-starts-and-stops-instances-and-never-calls-into-one
  (with-home
    (fn [_]
      (let [started (atom []) stopped (atom 0)]
        (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                   :start! (fn [sc deliver]
                                             (swap! started conj [sc deliver])
                                             {:stop! #(swap! stopped inc)})})
        (let [t   {:name :push :skill :fix :payload "{{event/id}}" :source {:type :test-push :x 1}
                   :limits {:budget "1h"}}
              tbp {:brian [t]}]
          (#'intake/reconcile-sources! tbp)
          (#'intake/reconcile-sources! tbp)
          (is (= 1 (count @started)) "one instance per source-config, started once")
          (let [[[sc deliver]] @started]
            (is (= {:type :test-push :x 1 :project :brian} sc))
            (is (= :delivered (deliver {:type :test-push :source-config sc :event-id "e1"
                                        :payload {:id "BR-9"}}))
                "the instance delivers when it decides to, through deliver!"))
          (#'intake/reconcile-sources! {:brian []})
          (is (= 1 @stopped) "a source no trigger wants any more is stopped")
          (doseq [k (keys @@#'intake/!sources)] (#'intake/stop-source! k)))))))

(deftest a-lane-consumer-receives-its-projects-events-whether-or-not-a-trigger-matches
  (with-home
    (fn [_]
      (let [merged (atom []) assigned (atom []) changed (atom []) status (atom [])]
        (with-redefs [nido.github.config/load-config               (fn [_] {:repo "o/r"})
                      nido.coordinator.lane.github-merge/on-merged!  (fn [p _ pr & _] (swap! merged conj [p (:pr pr)]))
                      nido.coordinator.lane.github-issue-intake/on-assignment! (fn [p i] (swap! assigned conj [p (:kind i)]))
                      nido.coordinator.lane.notion-sync/load-config   (fn [_] nil)
                      nido.coordinator.lane.notion-sync/on-page-changed! (fn [p e _ & _] (swap! changed conj [p (:page-id e)]))
                      nido.coordinator.lane.notion-sync/on-page-status!  (fn [p e & _] (swap! status conj [p (:br e)]))]
          (doseq [[type payload] [[:github {:kind "pr-merged" :pr "o/r#1"}]
                                  [:github {:kind "issue-assigned" :issue "o/r#2"}]
                                  [:github {:kind "issue-unassigned" :issue "o/r#2"}]
                                  [:notion-pages {:kind "page-changed" :page-id "p1"}]
                                  [:notion-view {:kind "page-status" :lane-only? true :br "BR-1"}]
                                  [:notion-view {:id "BR-1" :title "a view arrival"}]]]
            (intake/dispatch! {:id (str type (:kind payload))
                               :broadcast {:type type :source-config {:type type :project :brian}
                                           :payload payload}}
                              {}))
          (is (= [[:brian "o/r#1"]] @merged) "no trigger is configured, and the merge still reaches the Lane")
          (is (= [[:brian "issue-assigned"] [:brian "issue-unassigned"]] @assigned))
          (is (= [[:brian "p1"]] @changed))
          (is (= [[:brian "BR-1"]] @status) "a view's page-status reaches the Lane; its arrival does not"))))))

(deftest a-github-instance-is-one-repository-s
  ;; The cursor and the snapshot of issue numbers belong to the repository observed: github.edn
  ;; naming another repository is another instance, with a state of its own.
  (nido.coordinator.source.github/register!)
  (let [configs (fn [repo]
                  (with-redefs [nido.github.config/load-config (fn [_] {:repo repo})
                                nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                                nido.notion.views/board-views (fn [_] [])]
                    (filter #(= :github (:type %)) (#'intake/source-configs {:brian []}))))
        [a] (configs "o/a")
        [b] (configs "o/b")]
    (is (= "o/a" (:repo a)))
    (is (not= (sources/state-key a) (sources/state-key b)))))

(deftest a-board-view-covered-only-by-a-disabled-trigger-is-still-polled
  ;; A disabled trigger starts no instance, so its view is no trigger's poll: the board's own
  ;; poll of it must still run, or the view's snapshot stops updating.
  (let [configs (with-redefs [nido.github.config/load-config (fn [_] nil)
                              nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                              nido.notion.views/board-views (fn [_] ["Bugs"])
                              nido.notion.views/board-poll (fn [_] "5m")
                              sources/lookup (fn [t] (when (= :notion-view t) {:start! identity}))]
                  (#'intake/source-configs
                   {:brian [{:name :t :enabled? false :source {:type :notion-view :view "Bugs" :poll "1m"}}]}))]
    (is (= [{:type :notion-view :view "Bugs" :project :brian :poll "5m"}]
           (filter #(= :notion-view (:type %)) configs)))))

;; ── a drain fire ─────────────────────────────────────────────────────────────

(deftest a-drain-fire-cut-off-before-its-slice-is-recorded-makes-no-second-slice
  (with-home
    (fn [_]
      ;; Registered here: the registry is process-wide and another namespace's test may reset it.
      ((requiring-resolve 'nido.coordinator.source.drain/register!))
      (let [drain       (requiring-resolve 'nido.coordinator.record.drain/start-drain!)
            approve!    (requiring-resolve 'nido.coordinator.record.drain/approve-recipe!)
            propose!    (requiring-resolve 'nido.coordinator.record.drain/propose-recipe!)
            census!     (requiring-resolve 'nido.coordinator.record.drain/record-census!)
            plan!       (requiring-resolve 'nido.coordinator.record.drain/plan-slice!)
            slice-birth (requiring-resolve 'nido.coordinator.record.drain/slice-birth)
            d    (drain :brian {:established-by {:commit "abcdef1"} :exit "x"})
            v    (approve! :brian d (propose! :brian d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"]
                                                                            :standing-orders []
                                                                            :counter {:command "c"}}}))
            c    (census! :brian d {:recipe v :remaining 3 :groups []})
            p    (plan! :brian d {:sites ["a"] :rests-on [] :census c})
            id   (str d "/start/" p)
            fire {:adapter :drain :id id :project "brian" :drain d :kind "start-slice" :plan p}
            slices #(count (filter (fn [w] (some? (slice-birth (ws/read-ws :brian (:id w)))))
                                   (ws/project-records :brian)))
            orig ws/appending-drain!]
        (with-redefs [nido.coordinator.lane.drain/wake-pending? (constantly false)]
          (is (= :delivered (sources/emit-broadcast! {:type :drain :source-config {:type :drain :project :brian}
                                                      :event-id id :payload fire})))
          ;; Cut off after the slice is made and born, before the drain records it started.
          (with-redefs [ws/appending-drain! (fn [proj ws-id f]
                                              (if (= ws-id d)
                                                (orig proj ws-id #(f (assoc % :append! (fn [_] (throw (ex-info "cut off" {}))))))
                                                (orig proj ws-id f)))]
            (intake/dispatch-claims! {}))
          (is (= 1 (slices)) "the slice was made before the stop")
          (intake/dispatch-claims! {})
          (is (= 1 (slices)) "dispatched again, it completes that slice rather than making another")
          (is (= 1 (count (filter #(= p (:plan %)) (nido.coordinator.record.drain/slices (ws/read-ws :brian d)))))))))))

(deftest two-drain-fires-make-two-slices
  (with-home
    (fn [_]
      ;; Registered here: the registry is process-wide and another namespace's test may reset it.
      ((requiring-resolve 'nido.coordinator.source.drain/register!))
      (let [rd   #(requiring-resolve (symbol "nido.coordinator.record.drain" %))
            d    ((rd "start-drain!") :brian {:established-by {:commit "abcdef1"} :exit "x"})
            v    ((rd "approve-recipe!") :brian d ((rd "propose-recipe!") :brian d
                                                   {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"]
                                                                         :standing-orders []
                                                                         :counter {:command "c"}}}))
            c    ((rd "record-census!") :brian d {:recipe v :remaining 3 :groups []})
            plans (vec (for [site ["a" "b"]] ((rd "plan-slice!") :brian d {:sites [site] :rests-on [] :census c})))]
        (with-redefs [nido.coordinator.lane.drain/wake-pending? (constantly false)]
          (doseq [p plans
                  :let [id (str d "/start/" p)]]
            (is (= :delivered (sources/emit-broadcast!
                               {:type :drain :source-config {:type :drain :project :brian} :event-id id
                                :payload {:adapter :drain :id id :project "brian" :drain d
                                          :kind "start-slice" :plan p}}))))
          (intake/dispatch-claims! {})
          (let [started ((rd "slices") (ws/read-ws :brian d))]
            (is (= (set plans) (set (map :plan started))) "each plan's fire started its own slice")
            (is (= 2 (count (set (map :ws-id started)))) "two slices, not one reused")))))))

;; ── the built-in triggers ───────────────────────────────────────────────────

(def ^:private with-builtins #'intake/with-builtins)

(defn- names [ts] (set (map :name ts)))

(deftest every-clutch-builds-in-recovery-filtered-to-its-project
  (let [ts (with-builtins :brian [] {:nido? true :sweep? true})
        r  (first (filter #(= :session-recovery (:name %)) ts))]
    (is (= {:project "brian"} (:filter r)))
    (is (= :recover-session (:skill r)))))

(deftest a-declared-trigger-on-a-reserved-source-is-dropped
  (let [declared [{:name :my-recovery :source {:type :session-failure}}
                  {:name :my-phone :source {:type :phonehome}}
                  {:name :triage :source {:type :manual}}]]
    (is (= #{:triage :session-recovery} (names (with-builtins :brian declared {:nido? true :sweep? true}))))))

(deftest outside-the-mothership-analysis-and-the-daily-report-are-built-in-and-the-sweep-is-not
  (let [declared [{:name :improvement-sweep :source {:type :improvement-sweep}}]]
    (is (= #{:session-recovery :review-analysis :daily-report}
           (names (with-builtins :brian declared {:nido? false :sweep? false}))))
    (is (contains? (names (with-builtins :nido declared {:nido? true :sweep? true})) :improvement-sweep)
        "the mothership keeps its sweep")))

(deftest the-nido-project-in-the-mothership-takes-up-what-is-phoned-home
  (let [ts (with-builtins :nido [] {:nido? true :sweep? true})
        by (into {} (map (juxt :name identity)) (filter #(= :phonehome (-> % :source :type)) ts))]
    (is (= 2 (count by)))
    (is (= #{{:kind "defect"} {:kind "daily-report"}} (set (map :filter (vals by)))))
    (is (= 1 (count (filter #(= :review-analysis (:name %)) ts))))))

(deftest a-fresh-mothership-has-the-nido-projects-analysis-and-sweep-triggers
  ;; A mothership adopted on a machine with no legacy home declares no triggers: the analysis
  ;; review-analysis enqueues for the nido project, and the sweep that plans over it, are built in.
  (let [ts (with-builtins :nido [] {:nido? true :sweep? true})]
    (is (every? (names ts) [:review-analysis :improvement-plan :improvement-claim]))
    (is (= 1 (count (distinct (map :source (filter #(= :improvement-sweep (-> % :source :type)) ts)))))
        "both legs share one source"))
  (testing "a declared trigger of a default's name is kept in its place"
    (let [mine {:name :review-analysis :source {:type :manual} :skill :analyze-review-loop :mine true}
          ts   (with-builtins :nido [mine] {:nido? true :sweep? true})]
      (is (= [mine] (filter #(= :review-analysis (:name %)) ts)))))
  (testing "no sweep leg is supplied where the sweep does not run"
    (is (not-any? #(= :improvement-sweep (-> % :source :type))
                  (with-builtins :nido [] {:nido? true :sweep? false})))))

(deftest every-source-the-clutch-reserves-is-registered-clutch-wide
  ;; intake starts a reserved source once for the clutch, with no :project on its config;
  ;; deliver! admits such an event only from a plugin registered clutch-wide, so the two must agree
  ;; or every event of the source is quarantined as :no-source-config.
  (#'intake/register-sources!)
  (doseq [t @#'intake/reserved-sources]
    (is (:clutch-wide? (sources/lookup t)) (str t " is reserved for the clutch but not registered clutch-wide"))))

(deftest an-envelope-aimed-at-a-project-the-clutch-lacks-is-quarantined-not-retried
  ;; The brian clutch held review-analysis envelopes aimed at :nido, which it does not register:
  ;; each pass threw a NullPointerException on the routing error and left them claimed, 18k times.
  (with-home
    (fn [_]
      (queue/enqueue! {:target {:project :nido :trigger :review-analysis} :payload {:id "review-1"}})
      (let [out (with-out-str (binding [*err* *out*] (intake/dispatch-claims! {:brian []})))]
        (is (empty? (queue/claimed)) "retired, not left claimed for the next pass")
        (is (empty? (queue/refused)) "not counted as a thrown dispatch")
        (is (str/includes? out "unknown-project"))
        (let [kept (map #(clojure.edn/read-string (slurp (str %))) (fs/list-dir (queue/quarantine-dir)))]
          (is (= [{:error :unknown-project :project :nido}] (map :why kept)) "kept, saying why")
          (is (= {:id "review-1"} (:payload (:value (first kept))))))))))

(deftest an-event-watch-in-any-held-project-is-fired-by-the-source-it-names
  (with-home
    (fn [c]
      (with-redefs [project/list-projects (fn [] {"brian" {} "nido" {}})]
        (let [started (atom [])]
          (reset! @#'intake/!recorded-sources nil)
          (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                     :start! (fn [sc _] (swap! started conj sc) {:stop! (fn [])})})
          (let [tbp {:brian [{:name :push :skill :fix :payload "{{event/id}}" :source {:type :test-push :y 2}
                              :limits {:budget "1h"}}]}]
            (fake-core/seed! c :nido "ws-9" [{:command :open-unit :unit "u" :project "nido" :goal "g" :session-cwd "/w"}])
            (#'intake/reconcile-sources! tbp)
            (#'intake/record-running-sources!)
            (let [[sc] @started
                  src (#'intake/instance-key sc)]
              (is (= :brian (:project sc)) "the source is brian's")
              (is (:events (nido.coordinator.work.core/request!
                            {:op :command :ws "nido/ws-9" :key "w-nido"
                             :command {:command :set-watch :by :conductor :why "brian's PR merges"
                                       :on {:kind :event :source src :filter {}}}}))
                  "the core admits a watch in another project naming it")
              (intake/event-watches! {:id "e1" :received-at (str (java.time.Instant/now))
                                      :broadcast {:type :test-push :source-config sc :payload {:kind "x"}}})
              (is (empty? (:watches (get @(:states c) "nido/ws-9"))) "and its event fires it"))
            (#'intake/reconcile-sources! {:brian []})
            (doseq [k (keys @@#'intake/!sources)] (#'intake/stop-source! k))))))))

(deftest an-event-watch-is-fired-by-the-source-it-names-and-starts-none
  (with-home
    (fn [c]
      (let [started (atom [])]
        (reset! @#'intake/!recorded-sources nil)
        (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                   :start! (fn [sc _] (swap! started conj sc) {:stop! (fn [])})})
        (let [tbp {:brian [{:name :push :skill :fix :payload "{{event/id}}" :source {:type :test-push :x 1}
                            :limits {:budget "1h"}}]}
              cmd (fn [k command] (nido.coordinator.work.core/request! {:op :command :ws "brian/ws-1" :key k :command command}))
              watch (fn [k src filter] (cmd k {:command :set-watch :by :conductor :why "the PR merges"
                                              :on {:kind :event :source src :filter filter}}))]
          (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
          (#'intake/reconcile-sources! tbp)
          (#'intake/record-running-sources!)
          (let [[sc] @started
                src (#'intake/instance-key sc)
                env (fn [id payload at] {:id id :received-at at
                                         :broadcast {:type :test-push :source-config sc :payload payload}})
                now-iso #(str (java.time.Instant/now))]
            (is (contains? (:running-sources (get @(:states c) nido.core.domain/sources-stream)) src)
                "the host recorded the instance it runs, by its id")
            (is (= :source-not-running (get-in (watch "w-bad" "github:nope" {}) [:refused :reason]))
                "a watch names only a source the host runs, and starts none")
            (is (= 1 (count @started)))
            (let [before (str (java.time.Instant/ofEpochMilli (- (System/currentTimeMillis) 60000)))]
              (is (:events (watch "w-ok" src {:kind "pr-merged"})))
              (intake/event-watches! (env "e0" {:kind "pr-merged"} before))
              (is (seq (:watches (get @(:states c) "brian/ws-1"))) "an event admitted before the watch was set fires nothing")
              (intake/event-watches! (env "e1" {:kind "pr-opened"} (now-iso)))
              (is (seq (:watches (get @(:states c) "brian/ws-1"))) "one its filter refuses fires nothing")
              (intake/dispatch! (env "e2" {:kind "pr-merged" :pr 7} (now-iso)) tbp)
              (let [st (get @(:states c) "brian/ws-1")
                    [item] (filter #(= :watch-fired (:kind %)) (vals (:inbox st)))]
                (is (empty? (:watches st)) "the event fired it, through :fire-watch")
                (is (= "the PR merges" (:why item)))
                (is (= {:source src :event-id "e2" :payload {:kind "pr-merged" :pr 7}} (:observed item))))))
          (#'intake/reconcile-sources! {:brian []})
          (#'intake/record-running-sources!)
          (is (not-any? #(str/starts-with? % "test-push:")
                        (:running-sources (get @(:states c) nido.core.domain/sources-stream)))
              "a stopped instance is recorded as no longer running")
          (doseq [k (keys @@#'intake/!sources)] (#'intake/stop-source! k)))))))

;; ── a moved main [main-move-observed] [every-open-workstream-noted] ──────────

(deftest every-project-with-a-checkout-has-its-main-watched
  (nido.coordinator.source.main/register!)
  (let [configs (with-redefs [nido.github.config/load-config (fn [_] nil)
                              nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                              nido.notion.views/board-views (fn [_] [])
                              project/get-project (fn [p] (when (#{"brian" "lexicon"} p) {:directory (str "/c/" p)}))]
                  (filter #(= :main (:type %)) (#'intake/source-configs {:brian [] :lexicon [] :gone []})))]
    (is (= #{:brian :lexicon} (set (map :project configs)))
        "no github.edn and no landing declaration needed; a project with no checkout has none")))

(deftest a-trigger-s-own-main-source-is-the-project-s-one-watcher
  (nido.coordinator.source.main/register!)
  (let [own     {:type :main :poll "30s"}
        configs (with-redefs [nido.github.config/load-config (fn [_] nil)
                              nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                              nido.notion.views/board-views (fn [_] [])
                              project/get-project (fn [_] {:directory "/c/brian"})]
                  (filter #(= :main (:type %))
                          (#'intake/source-configs {:brian [{:name :t :source own :skill :s}]})))]
    (is (= [(assoc own :project :brian)] configs) "one instance, the trigger's, beside no default")))

(deftest every-main-trigger-of-the-project-hears-its-one-watcher
  (let [t1  {:name :fast :source {:type :main :poll "30s"} :skill :s}
        t2  {:name :slow :source {:type :main :poll "2m"} :skill :s}
        t3  {:name :elsewhere :source {:type :main :poll "30s"} :skill :s}
        env {:id "brian/c1/10"
             :broadcast {:type :main :source-config {:type :main :project :brian}
                         :payload {:kind "main-moved" :project "brian" :commit "c1"}}}]
    (is (= #{:fast :slow}
           (set (map (comp :name :trigger) (events/route env {:brian [t1 t2] :lexicon [t3]}))))
        "whatever each declares beside its type, and no other project's")))

(deftest a-main-moved-event-reaches-lane-rebase-once
  (with-home
    (fn [_]
      (let [seen (atom [])]
        (with-redefs [nido.coordinator.lane.rebase/on-main-moved! (fn [p e core] (swap! seen conj [p (:commit e) (set (keys core))]))]
          (let [env {:id "brian/c1/10"
                     :broadcast {:type :main :source-config {:type :main :project :brian}
                                 :payload {:kind "main-moved" :adapter :main :id "brian/c1/10" :project "brian"
                                           :commit "c1" :observed-at 10}}}]
            (intake/dispatch! env {})
            (intake/dispatch! env {})
            (is (= [[:brian "c1" #{:workstreams :note!}]] @seen) "once per event, with the core handed in")))))))

(deftest the-workstreams-a-moved-main-concerns-are-the-open-ones-with-an-open-unit-in-it
  (let [st (fn [& {:as m}] (merge {:units {} :closed? false} m))
        unit (fn [id project status] {:id id :project project :status status :session {:status :ready :cwd (str "/wt/" id)}})]
    (with-redefs [;; "gone" is no longer registered; the core still holds its workstream
                  project/list-projects (fn [] {"brian" {} "nido" {}})
                  nido.core.client/workstreams
                  (fn [] {:workstreams ["brian/ws-a" "brian/ws-b" "brian/ws-c" "nido/ws-d" "gone/ws-e"
                                        "work:brian/r1"]})
                  nido.core.client/project-states
                  (fn [p _]
                    {:states (case p
                               "brian" {"brian/ws-a" (st :units {"u1" (unit "u1" "brian" :open)
                                                                 "u2" (unit "u2" "brian" :merged)})
                                        "brian/ws-b" (st :units {"u3" (unit "u3" "nido" :open)})
                                        "brian/ws-c" (st :closed? true :units {"u4" (unit "u4" "brian" :open)})}
                               ;; an adopted unit: its working copy is the checkout recorded as its cwd
                               "nido"  {"nido/ws-d" (st :units {"u5" (assoc-in (unit "u5" "brian" :open)
                                                                                [:session :cwd] "/home/me/Code/nido")})}
                               "gone"  {"gone/ws-e" (st :units {"u6" (unit "u6" "brian" :open)})})})]
      (is (= [{:ws "brian/ws-a" :units [{:unit "u1" :session {:name "u1" :path "/wt/u1"}}]}
              {:ws "gone/ws-e" :units [{:unit "u6" :session {:name "u6" :path "/wt/u6"}}]}
              {:ws "nido/ws-d" :units [{:unit "u5" :session {:name "nido" :path "/home/me/Code/nido"}}]}]
             (#'intake/rebase-workstreams :brian))))))
