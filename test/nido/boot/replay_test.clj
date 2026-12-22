(ns nido.boot.replay-test
  "A Lane consumer applies one event once, whatever happened to the dispatch before: an envelope
   dispatched again — after a dispatch that threw part-way, or one whose writes committed and whose
   applied mark did not — completes what the first left undone and commits nothing twice
   ([applied-once-per-identity], [lane-replay-tested])."
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.boot.intake :as intake]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.lane.github-merge-test]
   [nido.coordinator.work :as work]
   [nido.core.client :as client]
   [nido.core.domain :as d]
   [nido.github.config :as gh-config]
   [nido.notion.client :as notion]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {"brian" {:directory (str tmp)}})
                    gh-config/load-config (fn [_] {:repo "o/r" :on-merge {:notion-status "Review"}})]
        (cstate/ensure-dirs!)
        (fake-core/with-fake-core f))
      (finally (fs/delete-tree tmp)))))

(defn- forget-marks!
  "Lose every applied mark — the writes a dispatch committed stay, and what the store recorded
   beside them, but its mark does not."
  []
  (doseq [f (fs/list-dir (fs/path (cstate/coordinator-root) "applied"))]
    (io/write-edn! (str f) (dissoc (io/read-edn (str f)) :applied?))))

(def ^:private merged-pr
  {:id "o/r#7"
   :broadcast {:type :github :source-config {:type :github :project :brian :repo "o/r"}
               :payload {:kind "pr-merged" :project "brian" :repo "o/r" :pr "o/r#7" :number 7
                         :url "https://gh/7" :title "t" :merged-at "2026-11-27T10:00:00Z"
                         :base "main"}}})

(defn- merge-ws!
  "A workstream carrying the merged PR and a Notion ticket, with `units` open in the core."
  [c units]
  (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "o/r#7"}
                                              {:adapter :notion :id "BR-7" :page-id "page-7"}]})]
    (fake-core/seed! c :brian (:id w)
                     (for [u units] {:command :open-unit :unit u :project "brian" :goal "g"}))
    (:id w)))

(defn- kinds [ws-id kind]
  (count (filter #(= kind (:kind %)) (:entries (ws/read-ws :brian ws-id)))))

(defn- core-state [c ws-id] (get @(:states c) (str "brian/" ws-id)))

(defmacro ^:private with-notion [nudges & body]
  `(with-redefs [notion/keychain-token (constantly "tok")
                 notion/retrieve-page (fn [& _#] {:properties {}})
                 notion/update-page-properties! (fn [& _#] (swap! ~nudges inc) {:ok true})]
     ~@body))

(deftest a-merge-whose-dispatch-threw-before-the-core-heard-it-is-completed
  (with-home
    (fn [c]
      (let [id (merge-ws! c ["u1"]) nudges (atom 0)]
        (with-notion nudges
          (with-redefs [work/core-merged! (fn [& _] (throw (ex-info "core away" {})))]
            (is (thrown? Exception (intake/dispatch! merged-pr {}))))
          (is (= 0 (kinds id :closed)) "the ledger stays open until the core has heard the merge")
          (intake/dispatch! merged-pr {})
          (is (= 1 (kinds id :closed)) "no second close")
          (is (= 1 (kinds id :merged)) "no second :merged")
          (is (:closed? (core-state c id)) "the core is told the merge by the later dispatch")
          (is (= 1 @nudges) "the ticket nudged once"))))))

(deftest a-merge-cut-off-after-the-core-closed-it-still-nudges-its-ticket
  (with-home
    (fn [c]
      (let [id (merge-ws! c ["u1"]) nudges (atom 0)]
        (with-notion nudges
          (with-redefs [ws/outbound-once! (fn [& _] (throw (ex-info "cut off" {})))]
            (is (thrown? Exception (intake/dispatch! merged-pr {}))))
          (is (:closed? (core-state c id)) "the core heard the merge before the cut")
          (is (= 0 @nudges))
          (intake/dispatch! merged-pr {})
          (is (= 1 @nudges) "the later dispatch completes the nudge its own close left undone")
          (is (= 1 (kinds id :closed)) "no second close")
          (is (= 1 (kinds id :merged)) "no second :merged")
          (forget-marks!)
          (intake/dispatch! merged-pr {})
          (is (= 1 @nudges) "marked, the nudge is not made again"))))))

(deftest a-merge-dispatched-again-after-a-later-unit-opened-acts-on-what-it-chose
  (with-home
    (fn [c]
      (let [id (merge-ws! c ["u1"]) nudges (atom 0)]
        (with-notion nudges
          (intake/dispatch! merged-pr {})
          (is (:closed? (core-state c id)))
          (forget-marks!)
          ;; the next phase: the core reopens the workstream and opens its unit
          (fake-core/seed! c :brian id [{:command :reopen-workstream}
                                        {:command :open-unit :unit "u2" :project "brian" :goal "g"}])
          (intake/dispatch! merged-pr {})
          (is (= 1 (kinds id :closed)) "no second close")
          (is (= 1 (kinds id :merged)) "no second :merged")
          (is (= 1 @nudges) "no second nudge")
          (is (= :open (get-in (core-state c id) [:units "u2" :status]))
              "the next phase's unit is not merged by the replay")
          (is (not (:closed? (core-state c id))) "nor is the workstream closed over it"))))))

;; The ledger's close is what lets the next phase open (`open-phase!` requires it), so a next phase
;; can open the moment it commits. A dispatch cut off just after that close must not, on replay,
;; take the next phase's unit for one this merge built.
(deftest a-merge-cut-off-after-its-close-does-not-merge-the-next-phase-s-unit
  (with-home
    (fn [c]
      (let [id (merge-ws! c ["u1"]) nudges (atom 0)]
        (with-notion nudges
          (let [close! ws/close!]
            (with-redefs [ws/close! (fn [& args]
                                      (apply close! args)
                                      ;; the next phase opens on the close, then the dispatch is cut
                                      (fake-core/seed! c :brian id
                                                       (cond->> [{:command :open-unit :unit "u2" :project "brian" :goal "g"}]
                                                         (:closed? (core-state c id)) (cons {:command :reopen-workstream})))
                                      (throw (ex-info "cut off" {})))]
              (is (thrown? Exception (intake/dispatch! merged-pr {})))))
          (intake/dispatch! merged-pr {})
          (is (= :merged (get-in (core-state c id) [:units "u1" :status])) "the unit this merge built is merged")
          (is (= :open (get-in (core-state c id) [:units "u2" :status]))
              "the next phase's unit is not merged by the replay")
          (is (= 1 (kinds id :closed)) "no second close")
          (is (= 1 (kinds id :merged)) "no second :merged"))))))

(deftest a-merge-cut-off-between-two-units-records-the-second-and-closes
  (with-home
    (fn [c]
      (let [id (merge-ws! c ["u1" "u2"]) nudges (atom 0) acts (atom 0)]
        (with-notion nudges
          (let [act! nido.coordinator.work.core/act!]
            (with-redefs [nido.coordinator.work.core/act!
                          (fn [& args]
                            (when (= 2 (swap! acts inc)) (throw (ex-info "cut off" {})))
                            (apply act! args))]
              (is (thrown? Exception (intake/dispatch! merged-pr {})))))
          (is (= :merged (get-in (core-state c id) [:units "u1" :status])) "the first unit's merge recorded")
          (is (= :open (get-in (core-state c id) [:units "u2" :status])))
          (intake/dispatch! merged-pr {})
          (is (= :merged (get-in (core-state c id) [:units "u2" :status])) "the later dispatch records the second")
          (is (:closed? (core-state c id)) "and closes the workstream")
          (is (= 1 (kinds id :merged))))))))

(def ^:private assigned
  {:id "issue-assigned:o/r#3@2026-11-27T09:00:00Z"
   :broadcast {:type :github :source-config {:type :github :project :brian :repo "o/r"}
               :payload {:kind "issue-assigned" :project "brian" :repo "o/r" :issue "o/r#3"
                         :number 3 :url "https://gh/i3" :title "Issue" :updated-at "2026-11-27T09:00:00Z"}}})

(deftest a-write-the-core-refused-is-decided-afresh-and-what-committed-is-not-committed-again
  (with-home
    (fn [_]
      (let [real    client/command!
            refused (atom 0)]
        (with-redefs [client/command!
                      (fn [k key command & opts]
                        (if (and (= :append-entry (:command command)) (= :issue (get-in command [:row :kind]))
                                 (zero? @refused))
                          ;; the core refuses it, and records the refusal under its key
                          (do (swap! refused inc) (apply real k key (assoc command :after 999) opts))
                          (apply real k key command opts)))]
          (is (thrown? Exception (intake/dispatch! assigned {})) "the refusal is thrown")
          (let [w (ws/find-by-ref :brian :github-issue "o/r#3")]
            (is (some? w) "the create committed before the refusal")
            (is (zero? (kinds (:id w) :issue))))
          (intake/dispatch! assigned {})
          (let [ids (filter #(some (fn [r] (= "o/r#3" (:id r))) (:external-refs (ws/read-ws :brian %)))
                            (ws/list-ids :brian))
                w   (ws/read-ws :brian (first ids))]
            (is (= 1 (count ids)) "no second workstream")
            (is (= 1 (kinds (:id w) :activated)) "the earlier write is not committed again")
            (is (= 1 (kinds (:id w) :issue)) "the refused write is decided afresh, and commits")))))))

(deftest an-assignment-whose-dispatch-threw-after-its-create-is-completed
  (with-home
    (fn [_]
      (let [append! ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e c]
                                         (when (= :issue (:kind e)) (throw (ex-info "cut off" {})))
                                         (append! p id e c))]
          (is (thrown? Exception (intake/dispatch! assigned {}))))
        (intake/dispatch! assigned {})
        (testing "one workstream, its arrival recorded once"
          (let [w (ws/find-by-ref :brian :github-issue "o/r#3")]
            (is (= 1 (count (ws/list-ids :brian))))
            (is (= 1 (kinds (:id w) :issue)))))
        (forget-marks!)
        (intake/dispatch! assigned {})
        (is (= 1 (count (ws/list-ids :brian))) "a replay with its mark lost creates nothing")
        (is (= 1 (kinds (:id (ws/find-by-ref :brian :github-issue "o/r#3")) :issue)))))))

(deftest an-assignment-cut-off-before-its-activation-is-born-activated-by-the-later-dispatch
  (with-home
    (fn [_]
      (let [append! ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e c]
                                         (when (= :activated (:kind e)) (throw (ex-info "cut off" {})))
                                         (append! p id e c))]
          (is (thrown? Exception (intake/dispatch! assigned {}))))
        (intake/dispatch! assigned {})
        (let [w (ws/find-by-ref :brian :github-issue "o/r#3")]
          (is (= 1 (count (ws/list-ids :brian))))
          (is (= 1 (kinds (:id w) :activated)) "born activated, as the first dispatch chose")
          (is (= :activated (:kind (first (:entries (ws/read-ws :brian (:id w)))))) "first, before its arrival")
          (is (= 1 (kinds (:id w) :issue))))))))

;; ── Notion reports, and ordering an item's changes ───────────────────────────

(def ^:private sync-cfg
  {:me "me" :terminal #{"Done" "Not Done"} :status->stage {"In progress" :in-progress}
   :dry-run? false})

(defn- notion-ws!
  "A workstream linked to page `pg`, its unit open in the core."
  [c]
  (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-5" :page-id "pg"}]})]
    (fake-core/seed! c :brian (:id w) [{:command :open-unit :unit "u1" :project "brian" :goal "g"}])
    (:id w)))

(defn- page-changed [eid status t]
  {:id eid
   :broadcast {:type :notion-pages :source-config {:type :notion-pages :project :brian}
               :payload {:kind "page-changed" :project "brian" :page-id "pg" :edited-time t
                         :status status :ballholders []}}})

(defn- page-status [eid ws-id status t]
  {:id eid
   :broadcast {:type :notion-view :source-config {:type :notion-view :project :brian :view :v}
               :payload {:kind "page-status" :lane-only? true :page-id "pg" :br "BR-5"
                         :status status :edited-time t :ballholders []}}})

(defmacro ^:private with-sync [& body]
  `(with-redefs [nido.coordinator.lane.notion-sync/load-config (fn [_#] sync-cfg)]
     ~@body))

(deftest a-notion-page-change-dispatched-again-completes-and-commits-nothing-twice
  (with-home
    (fn [c]
      (with-sync
        (let [id  (notion-ws! c)
              env (page-changed "page:pg@t2|Done|" "Done" "2026-11-27T10:02:00Z")
]
          (with-redefs [work/core-resolve! (fn [& _] (throw (ex-info "core away" {})))]
            (is (thrown? Exception (intake/dispatch! env {}))))
          (is (= 1 (kinds id :notion-status)) "recorded before the throw")
          (intake/dispatch! env {})
          (is (= 1 (kinds id :notion-status)) "a replay finds its own report, and records nothing more")
          (is (:closed? (core-state c id)) "and completes the sync action the first left undone")
          (is (= 1 (kinds id :note)))
          (forget-marks!)
          (intake/dispatch! env {})
          (is (= 1 (kinds id :notion-status)))
          (is (= 1 (kinds id :note)) "its writes committed and its mark lost, nothing is committed twice"))))))

(deftest a-notion-view-status-dispatched-again-completes-and-commits-nothing-twice
  (with-home
    (fn [c]
      (with-sync
        (let [id  (notion-ws! c)
              env (page-status "page-status:pg@t2|In progress" id "In progress" "2026-11-27T10:02:00Z")]
          (with-redefs [ws/advance-stage! (fn [& _] (throw (ex-info "cut off" {})))]
            (is (thrown? Exception (intake/dispatch! env {}))))
          (is (= 1 (kinds id :notion-status)))
          (intake/dispatch! env {})
          (is (= :in-progress (:stage (ws/newest-choice (ws/read-ws :brian id))))
              "the view's report applies the sync action too, completed by the later dispatch")
          (is (= 1 (kinds id :notion-status)))
          (is (= 1 (kinds id :note)))
          (forget-marks!)
          (intake/dispatch! env {})
          (is (= 1 (kinds id :stage-set)))
          (is (= 1 (kinds id :note))))))))

(deftest a-notion-advance-cut-off-before-its-note-is-completed-by-the-later-dispatch
  ;; The advance committed; its note did not. The later dispatch applies what the first chose —
  ;; not the :noop the stage its own advance set would give — so the note is written, once.
  (with-home
    (fn [c]
      (with-sync
        (let [id     (notion-ws! c)
              env    (page-status "page-status:pg@t2|In progress" id "In progress" "2026-11-27T10:02:00Z")
              append ws/append-entry!]
          (with-redefs [ws/append-entry! (fn [p w {:keys [kind] :as e} body]
                                           (if (= :note kind) (throw (ex-info "cut off" {})) (append p w e body)))]
            (is (thrown? Exception (intake/dispatch! env {}))))
          (is (= 1 (kinds id :stage-set)) "the advance committed before the cut")
          (is (= 0 (kinds id :note)))
          (intake/dispatch! env {})
          (is (= 1 (kinds id :stage-set)) "no second advance")
          (is (= 1 (kinds id :note)) "the note the cut left undone is written"))))))

(deftest a-status-of-a-queued-workstream-is-recorded-before-any-unit-opens
  ;; Queued at intake, its page linked and no unit opened in the core yet: notion-sync is the only
  ;; recorder of the page's status, so a report it skipped would be lost once its event is marked.
  (with-home
    (fn [c]
      (with-sync
        (let [refs [{:adapter :notion :id "BR-5" :page-id "pg"}]
              id   (:id (ws/create! :brian {:external-refs refs}))]
          ;; The fake core is apart from the store the record was created in: it hears the
          ;; creation the daemon's one core would hold, and no unit.
          (fake-core/seed! c :brian id [{:command :create-workstream
                                         :identity {:project :brian :external-refs refs
                                                    :created-at "2026-11-27T10:00:00Z"}}])
          (intake/dispatch! (page-status "page-status:pg@t2|In progress" id "In progress" "2026-11-27T10:02:00Z") {})
          (intake/dispatch! (page-changed "page:pg@t3|Blocked|" "Blocked" "2026-11-27T10:03:00Z") {})
          (is (= ["In progress" "Blocked"] (mapv :status (ws/entries-of :brian id :notion-status)))
              "both reports recorded on the unit-less workstream"))))))

(deftest a-status-older-than-one-another-watcher-recorded-changes-nothing
  (with-home
    (fn [c]
      (with-sync
        (let [id (notion-ws! c)]
          (intake/dispatch! (page-status "page-status:pg@t3|In progress" id "In progress" "2026-11-27T10:03:00Z") {})
          (intake/dispatch! (page-changed "page:pg@t1|Done|" "Done" "2026-11-27T10:01:00Z") {})
          (is (= ["In progress"] (mapv :status (ws/entries-of :brian id :notion-status)))
              "no new :notion-status")
          (is (not (:closed? (core-state c id))) "and no sync action: the older Done closes nothing"))))))

(deftest an-assignment-older-than-its-later-unassignment-makes-no-workstream
  (with-home
    (fn [_]
      (let [ev (fn [kind eid t]
                 {:id eid
                  :broadcast {:type :github :source-config {:type :github :project :brian :repo "o/r"}
                              :payload {:kind kind :project "brian" :repo "o/r" :issue "o/r#4" :number 4
                                        :url "https://gh/i4" :title "Four" :updated-at t}}})]
        (intake/dispatch! (ev "issue-unassigned" "issue-unassigned:o/r#4@t2" "2026-11-27T10:02:00Z") {})
        (intake/dispatch! (ev "issue-assigned" "issue-assigned:o/r#4@t1" "2026-11-27T10:01:00Z") {})
        (is (nil? (ws/find-by-ref :brian :github-issue "o/r#4"))
            "the older assignment, dispatched after, under another event id, changes nothing")
        (intake/dispatch! (ev "issue-assigned" "issue-assigned:o/r#4@t3" "2026-11-27T10:03:00Z") {})
        (is (some? (ws/find-by-ref :brian :github-issue "o/r#4")) "a newer one is applied")))))

(deftest an-older-report-replayed-after-a-newer-one-applied-changes-nothing
  (with-home
    (fn [c]
      (with-sync
        (let [id   (notion-ws! c)
              done (page-changed "page:pg@t1|Done|" "Done" "2026-11-27T10:01:00Z")]
          (with-redefs [work/core-resolve! (fn [& _] (throw (ex-info "core away" {})))]
            (is (thrown? Exception (intake/dispatch! done {}))))
          (intake/dispatch! (page-status "page-status:pg@t3|In progress" id "In progress" "2026-11-27T10:03:00Z") {})
          (intake/dispatch! done {})
          (is (not (:closed? (core-state c id)))
              "the older Done, dispatched again, is compared against the newer report and closes nothing"))))))

(deftest two-projects-watching-one-repository-each-apply-its-event
  (with-home
    (fn [_]
      (with-redefs [project/list-projects (fn [] {"brian" {:directory (str (core/nido-root))}
                                                  "other" {:directory (str (core/nido-root))}})]
        (let [ev (fn [p]
                   {:id "issue-assigned:o/r#4@t1"
                    :broadcast {:type :github :source-config {:type :github :project p :repo "o/r"}
                                :payload {:kind "issue-assigned" :project (name p) :repo "o/r" :issue "o/r#4"
                                          :number 4 :url "https://gh/i4" :title "Four"
                                          :updated-at "2026-11-27T10:01:00Z"}}})]
          (intake/dispatch! (ev :brian) {})
          (intake/dispatch! (ev :other) {})
          (is (some? (ws/find-by-ref :brian :github-issue "o/r#4")))
          (is (some? (ws/find-by-ref :other :github-issue "o/r#4"))
              "the second project's consumer is not taken as applied by the first's"))))))

(deftest a-report-clearing-the-status-orders-an-older-done-after-it
  (with-home
    (fn [c]
      (with-sync
        (let [id (notion-ws! c)]
          (intake/dispatch! (page-changed "page:pg@t3||" nil "2026-11-27T10:03:00Z") {})
          (intake/dispatch! (page-status "page-status:pg@t1|Done" id "Done" "2026-11-27T10:01:00Z") {})
          (is (not (:closed? (core-state c id)))
              "the cleared status is recorded with its edit time, so the older Done closes nothing"))))))

(deftest a-notion-close-cut-off-before-its-note-is-completed-by-the-later-dispatch
  (with-home
    (fn [c]
      (with-sync
        (let [id     (notion-ws! c)
              env    (page-changed "page:pg@t2|Done|" "Done" "2026-11-27T10:02:00Z")
              append ws/append-entry!]
          (with-redefs [ws/append-entry! (fn [p w {:keys [kind] :as e} body]
                                           (if (= :note kind) (throw (ex-info "cut off" {})) (append p w e body)))]
            (is (thrown? Exception (intake/dispatch! env {}))))
          (is (:closed? (core-state c id)) "the close committed before the cut")
          (is (= 0 (kinds id :note)))
          (intake/dispatch! env {})
          (is (= 1 (kinds id :note)) "the later dispatch settles the workstream its own close took off the open ones"))))))

(defn- run-turn! [c ws-id unit turn]
  (swap! (:states c) update (str "brian/" ws-id)
         (fn [st] (let [st (assoc-in st [:units unit :session] {:status :ready :cwd "/w"})
                        [st2 _ r] (d/step st {:command :start-job :job turn :unit unit
                                              :spec {:executor :claude :instructions "go"}})]
                    (when r (throw (ex-info "refused" r)))
                    st2))))

(defn- end-turn! [c ws-id turn]
  (swap! (:states c) update (str "brian/" ws-id)
         (fn [st] (first (d/step st {:command :record-outcome :job turn :outcome :completed})))))

(deftest a-notion-close-the-core-refuses-fails-the-dispatch-and-is-decided-afresh
  (with-home
    (fn [c]
      (with-sync
        (let [id  (notion-ws! c)
              env (page-changed "page:pg@t2|Done|" "Done" "2026-11-27T10:02:00Z")]
          (run-turn! c id "u1" "t1")
          (is (thrown? Exception (intake/dispatch! env {}))
              "a turn running on its unit, the core refuses the close: the dispatch fails, not marked applied")
          (is (not (:closed? (core-state c id))))
          (end-turn! c id "t1")
          (intake/dispatch! env {})
          (is (:closed? (core-state c id)) "dispatched again once the turn ended, the close is decided afresh")
          (is (= 1 (kinds id :note))))))))

(deftest a-failed-merged-append-is-not-attempted-again
  (with-home
    (fn [c]
      (let [id (merge-ws! c ["u1"]) nudges (atom 0) append ws/append-entry!]
        (with-notion nudges
          (with-redefs [ws/append-entry! (fn [p w {:keys [kind] :as e} body]
                                           (if (= :merged kind) (throw (ex-info "disk" {})) (append p w e body)))
                        work/core-merged! (fn [& _] (throw (ex-info "core away" {})))]
            (is (thrown? Exception (intake/dispatch! merged-pr {}))))
          (intake/dispatch! merged-pr {})
          (is (:closed? (core-state c id)) "the later dispatch completes the landing")
          (is (= 0 (kinds id :merged)) "the best-effort :merged was attempted once, and is not made after the close"))))))

(deftest a-stack-merge-cut-off-before-its-close-closes-under-the-design-it-chose
  ;; A collapsed stack's top PR is named by no record: the landing is attributed through the
  ;; shipment's :pr-opened, which the dispatch's own :merged then ends. A dispatch cut off between
  ;; that :merged and the close must close, when dispatched again, under the design it chose —
  ;; not the nil a ledger its own write moved would give ([applied-once-per-identity]).
  (with-home
    (fn [c]
      (let [w    (ws/create! :brian {:external-refs [{:adapter :github :id "o/r#7"}]})
            id   (:id w)
            add! #(ws/append-entry! :brian id {:kind %1} (pr-str %2))]
        (add! :intent {:format :intent :goal "g" :done-when ["d"]})
        (add! :baseline @#'nido.coordinator.lane.github-merge-test/a-baseline)
        (add! :design @#'nido.coordinator.lane.github-merge-test/a-phased-design)          ; 3, phased
        (#'nido.coordinator.lane.github-merge-test/decide-and-clear! id 3)
        (ws/add-ref! :brian id {:adapter :github :id "o/r#5" :url "https://gh/5" :title "[1/2]"}
                     {:design 3})                                                         ; the shipment
        (fake-core/seed! c :brian id [{:command :open-unit :unit "u1" :project "brian" :goal "g"}])
        (let [close! ws/close!]
          (with-redefs [ws/close! (fn [& _] (throw (ex-info "cut off" {})))]
            (is (thrown? Exception (intake/dispatch! merged-pr {}))))
          (is (= 1 (kinds id :merged)) "the :merged committed before the cut")
          (with-redefs [ws/close! close!]
            (intake/dispatch! merged-pr {})))
        (let [closure (ws/closure (ws/read-ws :brian id))]
          (is (= :between-phases (:outcome closure)))
          (is (= {:seq 3} (:design closure)) "the close names the plan the landing was attributed to"))))))
