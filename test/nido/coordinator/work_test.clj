(ns nido.coordinator.work-test
  (:require
   [nido.boot.intake :as intake]
   [nido.test.old-records :as old-records]
   [nido.coordinator.work.core :as wcore]
   [nido.test.fake-core :as fake-core]
   [nido.test.units :as units]
   [nido.test.drain-claim]
   [nido.coordinator.record.drain :as rdrain]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.establish :as establish]
 [babashka.fs :as fs]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.core.client :as client]
   [nido.core.domain :as d]
   [nido.core.replica :as replica]
   [nido.platform.core :as core]
   [nido.platform.config]
   [nido.coordinator.lane.start :as start]
   [nido.coordinator.lane.facets]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.board :as board]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.ask :as ask]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.session :as session]
   [nido.coordinator.record.session-events :as session-events]
   [nido.coordinator.source.state]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.tickets :as tickets]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.view.schedules :as schedules]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.notion.client :as notion-client]
   [nido.notion.views :as views]
   [nido.slack.client :as slack-client]
   [nido.platform.project]
   [nido.platform.process]
   [nido.session.lifecycle]
   [nido.session.state]
   [nido.boot.intake :as intake]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core]
   [nido.core.buffer]
   [tasks.nido-workstream]))

(use-fixtures :each old-records/writes-old-records)

(defn- one-off!
  "A ref-less workstream born a one-off: its ledger holds the :scratch birth entry the
   one-offs minted for a person's sessions carried."
  []
  (let [w (workstream/create! :brian {:external-refs []})]
    (workstream/append-entry! :brian (:id w) {:kind :scratch} (pr-str {:format :scratch}))
    (workstream/read-ws :brian (:id w))))


(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(defn- record-triggers!
  "Record `project`'s triggers in the core as the intake host does on its passes."
  [project]
  ;; what this process recorded in another test's home is not in this one's
  (with-redefs [intake/!recorded-triggers (atom nil)]
    (#'intake/record-triggers! {project (triggers/effective project)}))
  (is (some? (records/project-triggers project)) "the core holds them"))

(defn- triage-report
  "A typed triage verdict for `ticket` — what a triage run leaves for a person to accept."
  [ticket]
  (pr-str {:format :triage-report :ticket-key ticket :determination :bug
           :title "Verdict" :summary "bug — reproduced."
           :confidence {:level :high :reason "r"}
           :routing nil :questions [] :notion-writes nil :trail []}))

(defn- triaged!
  "A triage verdict on `ws-id`, and — when `accepted?` — a person's acceptance of it."
  [ws-id ticket accepted?]
  (let [path (workstream/append-entry! :brian ws-id {:kind :triage} (triage-report ticket))]
    (when accepted?
      (workstream/append-entry! :brian ws-id {:kind :triage-accepted}
                                (pr-str {:format :triage-accepted
                                         :triage-seq path})))))

(deftest stages-is-the-canonical-spine
  ;; STORED stage names (see spine-is-exactly-the-stages-the-board-honors).
  (is (= [:incoming :triage :ready :in-progress :shipping :done] work/stages)))

(deftest board-bands-is-the-driven-work
  (let [grouped {:incoming [{:ws-id "i"}]
                 :triage {:in-flight [{:ws-id "tf"}] :queued [{:ws-id "tq"}]}
                 :in-progress [{:ws-id "p"}]
                 :shipping [{:ws-id "s"}]
                 :winding-down [{:ws-id "w"}]
                 :dismissed [{:ws-id "d"}]}]
    (is (= [[:shipping ["s"]] [:in-progress ["p"]] [:triage ["tf"]] [:winding-down ["w"]]]
           (for [[stage rows] (work/board-bands grouped)]
             [stage (mapv :ws-id rows)]))
        "shipping, in-progress, then the triages nido has a session on, then winding-down;
         queued triage and the rest of intake are not banded")))

(deftest board-bands-covers-every-driven-row-exactly-once
  ;; The guarantee this whole design exists for: nothing nido drives can be
  ;; hidden by default again. Every row the model emits outside the intake
  ;; stages is on exactly one band.
  (let [grouped {:incoming [{:ws-id "i"}]
                 :triage {:in-flight [{:ws-id "tf"}] :queued [{:ws-id "tq"}]}
                 :in-progress [{:ws-id "p"}]
                 :shipping [{:ws-id "s"}]
                 :awaiting-gate [{:ws-id "g"}]
                 :winding-down [{:ws-id "w"}]
                 :dismissed [{:ws-id "d"}]}
        intake  #{"i" "tq" "d"}
        board   (map :ws-id (mapcat second (work/board-bands grouped)))]
    (is (= (set/difference (set (map :ws-id (work/grouped-rows grouped))) intake)
           (set board))
        "the board = every row grouped-rows emits, less intake")
    (is (= (count board) (count (set board)))
        "and no row appears on two bands")))

(deftest winding-down-lists-closed-ws-with-live-sessions
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :p {:external-refs []})]
        (units/open-unit! :p (:id w) "u1" {:session "s1"})
        (workstream/close! :p (:id w) :done)
        (let [[row :as rows] (work/winding-down :p #{"s1"})]
          (is (= 1 (count rows)))
          (is (= (:id w) (:ws-id row)))
          (is (= :winding-down (:stage row)))
          (is (= :done (:outcome row)))
          (is (= ["s1"] (:sessions row)))
          (is (false? (:needs-you row))))
        (is (= [] (work/winding-down :p #{})) "downed sessions → gone")))))

(deftest winding-down-ignores-open-workstreams
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :p {:external-refs []})]
        (units/open-unit! :p (:id w) "u1" {:session "s1"})
        (is (= [] (work/winding-down :p #{"s1"})) "its session is live, but it is still open")))))

(deftest winding-down-catches-a-row-notion-finished
  ;; A ticket that reached Review (or Done) projects :done with no :closed record
  ;; — stateless by design. Without the row carrier it drops off the board while
  ;; its session still holds ports.
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :p {:external-refs []})]
        (units/open-unit! :p (:id w) "u1" {:session "s1"})
        (is (= [] (work/winding-down :p #{"s1"} [{:ws-id (:id w) :stage :in-progress}]))
            "still in flight → not winding down")
        (let [[row :as rows] (work/winding-down :p #{"s1"} [{:ws-id (:id w) :stage :done}])]
          (is (= 1 (count rows)))
          (is (= (:id w) (:ws-id row)))
          (is (= :done (:outcome row)) "no :closed record to name an outcome")
          (is (= ["s1"] (:sessions row)))
          (is (nil? (workstream/closure (workstream/read-ws :p (:id w))))
              "the band is a read — the projection must not settle the record"))))))

(deftest bring-down!-downs-only-live-sessions
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :p {:external-refs []})
            downed (atom [])]
        (units/open-unit! :p (:id w) "u1" {:session "live1"})
        (units/open-unit! :p (:id w) "u2" {:session "dead1"})
        (workstream/close! :p (:id w) :done)
        (with-redefs [work/live-session-names    (constantly #{"dead1"})
                      work/running-session-names (constantly #{"live1"})
                      nido.session.lifecycle/down! (fn [n _] (swap! downed conj n))]
          (is (= {:downed ["live1"]} (work/bring-down! :p (:id w))))
          (is (= ["live1"] @downed) "what the runtime runs, not what the board shows"))))))

(deftest bring-down!-tries-every-session-and-names-each-that-failed
  ;; round 13, 17
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :p {:external-refs []}) tried (atom [])]
        (doseq [[u s] [["u1" "one"] ["u2" "two"] ["u3" "three"]]] (units/open-unit! :p (:id w) u {:session s}))
        (workstream/close! :p (:id w) :done)
        (with-redefs [work/running-session-names (constantly #{"one" "two" "three"})
                      nido.session.lifecycle/down! (fn [n _] (swap! tried conj n)
                                                     (when-not (= "two" n) (throw (ex-info (str "no answer of " n) {}))))]
          (let [e (try (work/bring-down! :p (:id w)) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= #{"one" "two" "three"} (set @tried)))
            (is (= #{"one" "three"} (set (:failed (ex-data e)))))
            (is (re-find #"one: no answer of one\." (ex-message e)))
            (is (re-find #"three: no answer of three\." (ex-message e)))))))))

(deftest screen-marks-pending-winding-down-rows
  (let [groups [{:project "p" :grouped {:winding-down [{:ws-id "w1"} {:ws-id "w2"}]}}]
        screen (work/screen {:scope "all"}
                            {:groups groups :winddown-pending #{"p/w1"}})]
    (is (= [true false]
           (->> screen :groups first :grouped :winding-down (map (comp boolean :pending?)))))))

(deftest board-bands-drops-empty-bands-and-tolerates-absent-keys
  (is (= [] (work/board-bands {:in-progress [] :shipping []}))
      "empty bands are dropped")
  (is (= [] (work/board-bands {}))
      "absent keys are not an error")
  (is (= [[:in-progress ["p"]]]
         (for [[stage rows] (work/board-bands {:in-progress [{:ws-id "p"}] :shipping []})]
           [stage (mapv :ws-id rows)]))
      "a band with rows survives while its empty sibling is dropped"))

(deftest classify-origin-delegates-to-source-classifier
  (is (= :scratch (work/classify-origin {:external-refs [] :entries [{:kind :scratch :seq 1}]})))
  (is (= :notion  (work/classify-origin {:stage :triaging
                                         :external-refs [{:adapter :notion :id "BR-1"}]})))
  (is (= :github  (work/classify-origin {:stage :ready
                                         :external-refs [{:adapter :github-issue :id "o/r#1"}]})))
  (is (= :slack   (work/classify-origin {:stage :triaging
                                         :external-refs [{:adapter :slack-message :id "slack-C1-1.0"}]}))))

(deftest list-workstreams-folds-scratch-into-in-progress
  (with-tmp
    (fn [_]
      (one-off!)
      (let [row (first (work/list-workstreams :brian))]
        (is (= :scratch (:origin row)) "origin preserved")
        (is (= :in-progress (:stage row)) "scratch enters the spine at in-progress")
        (is (nil? (:source row)) ":source is renamed to :origin")))))

(deftest list-workstreams-settled-scratch-reads-done
  (with-tmp
    (fn [_]
      (let [w (one-off!)]
        (workstream/close! :brian (:id w) :done))
      (is (= :done (:stage (first (work/list-workstreams :brian))))
          "a closed scratch workstream is :done, not :in-progress"))))

(deftest a-landed-establish-workstream-awaiting-confirmation-is-the-persons-move
  (with-tmp
    (fn [_]
      (let [id (establish/start-establish! :brian "readers go through the door")]
        (establish/propose-outcome! :brian id {:outcome    :established
                                               :pattern    "every reader goes through the door"
                                               :edge-cases ["a reader inside the door"]
                                               :leverages  {:own-landing? true :commits []}
                                               :counter    {:command "bb countdown"}})
        (workstream/append-entry! :brian id {:kind :merged}
                                  (pr-str {:format :merged :commit "abcdef1234" :url "u" :title "t"}))
        (workstream/close! :brian id :done)
        (let [row (some #(when (= id (:ws-id %)) %) (work/list-workstreams :brian))]
          (is (= :in-progress (:stage row)) "closed by its own landing, it is not done on the board")
          (is (= :establish-proposed (get-in row [:position :at])))
          (is (= :person (get-in row [:status :owed-by])) "the person owes the move")
          (is (false? (:at-rest? (#'work/compute-entry :brian id)))
              "and is not at rest, so every list refresh reaches it"))))))

(deftest list-workstreams-preserves-ref-stage
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :title "t"}]})]
        (tickets/open! :brian "BR-9" {:title "t"})
        (triaged! (:id w) "BR-9" true))
      (let [row (first (work/list-workstreams :brian))]
        (is (= :notion (:origin row)))
        (is (= :ready (:stage row)) "an accepted triage projects to :ready")))))

(deftest a-ticket-settled-in-notion-after-a-stage-choice-is-done
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-11" :title "t"}]})
            notion! (fn [status]
                      (workstream/append-entry! :brian (:id w) {:kind :notion-status}
                                                (pr-str {:format :notion-status :page-id "p"
                                                         :status status :by :poller})))
            stage   #(:stage (first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian))))]
        (workstream/advance-stage! :brian (:id w) :ready :person)
        (is (= :ready (stage)))
        (notion! "Done")
        (is (= :done (stage)) "a settlement newer than the stage choice wins")
        (let [st (pipeline/status :brian (:id w))]
          (is (= :nobody (:owed-by st)) "status owes nobody the move on a ticket Notion settled")
          (is (= "Done" (get-in st [:position :settled-in-notion]))))
        (workstream/advance-stage! :brian (:id w) :in-progress :person)
        (is (= :in-progress (stage)) "a stage chosen after the settlement takes it back out")))))

(deftest a-ticket-in-notion-review-has-left-the-board
  ;; Review settles a ticket as far as nido is concerned: it is in a person's hands outside nido,
  ;; so it leaves the board even when its ledger still holds an unaccepted triage (BR-6454).
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-12" :title "t"}]})]
        (triaged! (:id w) "BR-12" false)
        (workstream/append-entry! :brian (:id w) {:kind :notion-status}
                                  (pr-str {:format :notion-status :page-id "p" :status "Review"
                                           :by :poller}))
        (let [row (first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian)))]
          (is (= :done (:stage row)))
          (is (not (:needs-you row)) "and it asks nobody for a triage call"))))))

(deftest a-status-entry-does-not-displace-the-work-report
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian
                {:stage :incoming
                 :external-refs [{:adapter :slack-message :id "slack-C-2.0"}]
                 :intake {:trigger :triage-slack-bugs
                          :payload {:id "slack-C-2.0" :text "the app crashed on load"}}})]
        (workstream/advance-stage! :brian (:id w) :triaging :person)
        (is (= "the app crashed on load" (:markdown (work/latest-report :brian (:id w))))
            "a status-only ledger still falls back to the intake text")
        (workstream/append-entry! :brian (:id w) {:kind :note} "# Finding")
        (workstream/advance-stage! :brian (:id w) :ready :person)
        (let [pane (work/workstream :brian (:id w))]
          (is (= "# Finding" (:markdown (work/latest-report :brian (:id w)))))
          (is (= "# Finding" (:markdown (:action-report pane))))
          (is (:on-latest? (work/workstream :brian (:id w) (:seq (work/latest-report :brian (:id w)))))
              "the work entry stays current after a status entry lands on it"))))))

(deftest dismissed-rows-project-to-the-dismissed-stage
  (with-tmp
    (fn [_]
      ;; Slack-origin: derive-stage would fold :dismissed to :done, and the
      ;; closed ws reads :settled — the :dismissed? clause must beat both.
      (let [w (workstream/create! :brian
                {:stage :triage
                 :external-refs [{:adapter :slack-message :id "slack-C1-1.2" :title "t"}]})]
        (tickets/open! :brian "slack-C1-1.2" {:title "t"})
        (work/dismiss! :brian (:id w))
        (is (= [:dismissed] (map :stage (work/list-workstreams :brian)))
            "a dismissal is the close's outcome, and its band is :dismissed, not :done")
        (let [row (first (work/list-workstreams :brian))]
          (is (= :shipped (get-in row [:position :at])) "a dismissed row is drawn, so it reads status")
          (is (= {:owed-by :nobody :live false :stalled false :paused false :needs-you false :needs nil} (:status row))))))))

(deftest undismissed-rows-are-unaffected
  (with-tmp
    (fn [_]
      (workstream/create! :brian
        {:stage :triage
         :external-refs [{:adapter :slack-message :id "slack-C1-9.9" :title "t"}]})
      (tickets/open! :brian "slack-C1-9.9" {:title "t"})
      (is (= [:triage] (map :stage (work/list-workstreams :brian)))))))

(deftest grouped-folds-scratch-into-in-progress-group
  (with-tmp
    (fn [_]
      ;; a scratch one-off
      (one-off!)
      ;; a triaged notion ticket → :ready, which is NOT a board band (backlog
      ;; lives in Notion) — it doesn't appear in any group.
      (let [n (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-3" :title "t"}]})]
        (tickets/open! :brian "BR-3" {:title "t"}))
      (let [g (work/grouped :brian #{"poke"})]
        (is (not (contains? g :ready)) "no :ready band — backlog is Notion's")
        (is (= 1 (count (:in-progress g))) "the scratch one-off folds into :in-progress")))))

(def ^:private autonomy-running
  {:skill :triage-bug :first-message "x" :agent :claude :claude-session-id nil
   :trigger :triage-bug :limits {:budget "30m"} :priority 4 :uncapped? false :on-promote nil
   :phase :running :phase-history [{:at "2026-06-01T00:00:00Z" :phase :running}]
   :error nil})

(deftest workstream-detail-presents-its-units-sessions
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-5" :title "t"}]})]
        (units/open-unit! :brian (:id w) "u1" {:session "up"})
        (units/open-unit! :brian (:id w) "u2")
        (let [d  (work/workstream :brian (:id w))
              by (into {} (map (juxt :name identity)) (:sessions d))]
          (is (= (:id w) (:ws-id d)) "detail uses the same :ws-id key as list-workstreams rows")
          (is (= :notion (:origin d)))
          (is (= #{"up" "u2"} (set (keys by))) "one session per unit, named for its worktree or its unit")
          (is (every? #(= :autonomous (:autonomy-level %)) (vals by)) "the core's turns drive every one")
          (is (= :up (:status (by "up"))) "a session the core has ready reads :up")
          (is (= :down (:status (by "u2"))) "one it still owes reads :down"))))))

(deftest workstream-detail-flags-the-current-ledger-entry
  (with-tmp
    (fn [_]
      (let [w  (workstream/create! :brian {:external-refs []})
            id (:id w)]
        (workstream/append-entry! :brian id {:kind :note} "first")
        (workstream/append-entry! :brian id {:kind :note} "second")
        ;; nothing open by default — the pane at rest acts on the workstream as it
        ;; stands, so it is trivially :on-latest?
        (let [d (work/workstream :brian id)]
          (is (nil? (:selected-seq d)) "no entry opens itself")
          (is (true? (:on-latest? d)) "nothing open → the pane's live actions stand"))
        ;; explicitly viewing the older entry (seq 1) is NOT the current entry
        (is (false? (:on-latest? (work/workstream :brian id 1)))
            "an older ledger entry is not the current entry")
        ;; selecting the newest entry explicitly is still :on-latest?
        (is (true? (:on-latest? (work/workstream :brian id 2))))))))

(deftest workstream-detail-with-no-entries-is-on-latest
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (true? (:on-latest? (work/workstream :brian (:id w))))
            "an entryless workstream is trivially on its current (only) state")))))

(deftest workstream-detail-nil-for-absent
  (with-tmp
    (fn [_]
      (is (nil? (work/workstream :brian "ws-does-not-exist"))))))

(deftest spine-is-exactly-the-stages-the-board-honors
  ;; work/stages is what the TUI stage picker offers and what default-target
  ;; validates a configured override against — both feed set-stage!, so every
  ;; entry must be a stage grouped-by-stage has a key for — a name it lacks
  ;; writes a stage no band holds, and the workstream leaves the board.
  (is (= session/lifecycle-stages (set work/stages)))
  (is (= (count session/lifecycle-stages) (count work/stages)) "ordered, no dupes")
  (is (every? session/storable-stages work/stages)
      "every pickable stage survives create!/advance-stage!"))

(deftest default-target-falls-back-to-in-progress
  (with-redefs [nido.platform.config/read-projects (constantly {})]
    (is (= :in-progress (work/default-target :brian :promote)))
    (is (= :in-progress (work/default-target :brian :new)))))

(deftest default-target-honors-configured-stage
  (with-redefs [nido.platform.config/read-projects
                (constantly {'brian {:workstream-defaults {:promote :ready}}})]
    (is (= :ready (work/default-target :brian :promote))
        "configured target wins, project key matched by name")
    (is (= :in-progress (work/default-target :brian :new))
        "unset action falls back to canonical")))

(deftest default-target-rejects-non-stage-config
  (with-redefs [nido.platform.config/read-projects
                (constantly {'brian {:workstream-defaults {:promote :nonsense}}})]
    (is (= :in-progress (work/default-target :brian :promote))
        "a configured value that isn't a spine stage is ignored")))

(deftest set-stage-advance-moves-stage-without-a-leg
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (= {:decision :advanced} (work/set-stage! :brian (:id w) :ready)))
        (is (= :ready (:stage (workstream/newest-choice (workstream/read-ws :brian (:id w))))))))))

(deftest start!-brings-a-persons-own-session-up-as-no-work
  (with-tmp
    (fn [_]
      (let [ups (atom [])]
        (with-redefs [nido.session.lifecycle/up! (fn [n opts] (swap! ups conj [n opts]) nil)]
          (work/start! :brian "spike-thing" {:wait false})
          (is (= [["spike-thing" {:project "brian" :wait false}]] @ups))
          (is (empty? (workstream/project-records :brian)) "no workstream is minted for it"))))))

(deftest start!-brings-a-held-session-up-on-its-workstreams-runtime
  (with-tmp
    (fn [_]
      (let [ups (atom [])]
        (with-redefs [nido.session.lifecycle/up! (fn [n opts] (swap! ups conj [n (:runtime-key opts)]) nil)
                      workstream/of-session      (fn [_ n] (when (= "held" n) "ws-1"))]
          (work/start! :brian "held" {:wait false})
          (work/start! :brian "own" {:wait false})
          (work/start! :brian "held" {:runtime-key "ws-2"})
          (is (= [["held" "ws-1"] ["own" nil] ["held" "ws-2"]] @ups)))))))

(deftest open-target-prefers-a-ready-session
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (units/open-unit! :brian (:id w) "u1" {:session "live"})
        (units/open-unit! :brian (:id w) "u2")
        (is (= {:project :brian :session "live"} (work/open-target :brian (:id w)))
            "open lands in the session the core has ready, not one it still owes")))))

(deftest environment-is-the-last-open-units-ready-session
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (nil? (work/environment :brian (:id w))) "no unit, no environment")
        (units/open-unit! :brian (:id w) "u1" {:session "first"})
        (units/open-unit! :brian (:id w) "u2" {:session "second"})
        (units/open-unit! :brian (:id w) "u3")
        (is (= "second" (:name (work/environment :brian (:id w))))
            "the last open unit whose session is up; one still owed is not yet an environment")))))

(deftest open-target-nil-when-no-sessions
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (nil? (work/open-target :brian (:id w))))))))

(deftest gate-actions-are-stage-derived
  (is (= [{:id :apply   :label "Apply"   :kind :mutation              :style :primary}
          {:id :dismiss :label "Dismiss" :kind :mutation              :style :danger}
          {:id :reply   :label "Reply"   :kind :resume                :style :default}]
         (work/gate-actions :triage true))
      "a parked triage offers one-click Apply (nido mutation), Dismiss, and free-text Reply")
  (is (= [{:id :apply   :label "Apply"   :kind :mutation :style :primary}
          {:id :dismiss :label "Dismiss" :kind :mutation :style :danger}]
         (work/gate-actions :triage false))
      "an unparked triage can still be applied AND dismissed: apply! writes the
       verdict nido-side and resumes nobody, so gating it on a live session left
       the ticket unappliable in exactly the case it was already stuck in — a
       triage whose run failed after writing its report. Only Reply is gone")
  (is (= [{:id :promote :label "Promote" :kind :mutation :style :primary}
          {:id :drop    :label "Drop"    :kind :mutation :style :danger}]
         (work/gate-actions :ready false)))
  (is (= [{:id :reply :label "Reply" :kind :resume :style :default}
          {:id :done  :label "Done"  :kind :mutation :style :primary}]
         (work/gate-actions :in-progress true)))
  (is (= [] (work/gate-actions :intake true)))
  (is (= [] (work/gate-actions :done true))))

(def ^:private sample-directions
  [{:label "Round once on the total" :shape "Move the rounding to the aggregate."
    :effort :S :confidence {:level :high :reason "one call site"}}
   {:label "Introduce a Money type" :shape "Make per-line rounding unrepresentable."
    :effort :L :confidence {:level :medium :reason "touches every total"}}])

;; A button rendered with its reading position and read back without one
;; resolves as stale every time. Derived from gate-actions rather than listed,
;; so a new position-carrying action cannot be added on one side only.
(deftest every-button-given-a-position-is-read-back-with-one
  (let [descriptors (concat
                     (work/gate-actions :in-progress true nil
                                        {:options [{:label "A"} {:label "B"}] :seq 7})
                     (work/gate-actions :triage true nil
                                        {:report-format :triage-report
                                         :questions [{:directions sample-directions}] :seq 7}))
        carries-seq (into #{} (comp (filter :seq) (map :id)) descriptors)]
    (is (seq carries-seq) "the fixture must actually produce position-carrying buttons")
    (is (contains? carries-seq :apply)
        "the accept is rendered with the position it was read at, because it appends a
         record a stale click must not write")
    (doseq [id carries-seq]
      (is (work/position-carrying-action? id)
          (str id " is rendered with a :seq, so the surface must read its ?entry= back")))))

(deftest every-other-in-progress-gate-is-unchanged
  (let [usual [{:id :reply :label "Reply" :kind :resume :style :default}
               {:id :done  :label "Done"  :kind :mutation :style :primary}]]
    (is (= usual (work/gate-actions :in-progress true nil {:report-format :blocker})))
    (is (= usual (work/gate-actions :in-progress true nil {:report-format :design-decision :seq 7}))
        "a parked design decision offers no approval: a design is built when its round proceeds")
    (is (= usual (work/gate-actions :in-progress true nil {:report-format nil})))
    (is (= usual (work/gate-actions :in-progress true))
        "the arity that predates report-format keeps its answer"))
  (is (= [] (work/gate-actions :in-progress false nil {:report-format :design-decision}))
      "a decision nobody is parked on is not a gate — there is no agent to resume"))

;; ── The answerable blocker: A/B/… rather than an essay ─────────────────────
;; Same gate, same stage. A blocker that NAMED its branches is a question with
;; answers, so the gate offers them as buttons; one written as prose can only be
;; answered by typing prose back, which is the answer that never arrives.

(def ^:private sample-options
  [{:label "Drop Keep Old" :summary "Collapse the modal to Continue/Cancel."
    :consequence "Retires the /keep-old route." :recommended? true}
   {:label "Implement archive-and-clone" :summary "Build the archive path."
    :consequence "Needs a prior product call on what archived means."}])

(deftest a-parked-blocker-with-options-offers-one-button-per-branch
  (is (= [{:id :option-a :label "A" :title "Drop Keep Old"
           :kind :mutation :style :primary}
          {:id :option-b :label "B" :title "Implement archive-and-clone"
           :kind :mutation :style :default}
          {:id :reply    :label "Reply" :kind :resume :style :default}]
         (work/gate-actions :in-progress true nil
                            {:report-format :blocker :options sample-options}))
      "the recommended branch is the primary button; Reply stays for the answer
       that is none of them; Done is absent for the reason it is absent from the
       design gate — beside A/B it reads as an answer to the question")
  (is (= [7 7] (->> (work/gate-actions :in-progress true nil
                                       {:report-format :blocker :options sample-options :seq 7})
                    (filter (comp work/option-action? :id))
                    (map :seq)))
      "each button names the ledger position it was rendered from, so the click
       can be checked against the question that was on screen")
  (is (= [:option-a :option-b :reply :drop]
         (map :id (work/gate-actions :shipping true nil
                                     {:report-format :blocker :options sample-options})))
      "a drive-home halt in the merge lane is where a choice most often lands")
  (is (= [:reply :drop] (map :id (work/gate-actions :shipping true)))
      "and a shipping gate with nothing to choose between is unchanged")
  (is (= [:option-a :option-b]
         (map :id (work/gate-actions :in-progress false nil
                                     {:report-format :blocker :options sample-options :seq 3})))
      "the branches stand with NOBODY parked — the question outlives the session
       that asked it, and four of five blockers on this box outlived theirs. Reply
       and Done are absent there: both reach for an agent that is gone")
  (is (= [:option-a :option-b :apply :dismiss]
         (map :id (work/gate-actions :triage false nil
                                     {:report-format :blocker :options sample-options :seq 3})))
      "same at :triage, where a crashed triage run leaves its question behind —
       beside the accept, which is unparked-safe for the same reason the branches
       are: neither reaches for an agent")
  (is (= [] (work/gate-actions :in-progress false))
      "and a gate with no branches to offer is unchanged: still nothing"))

;; ── A blocker buried under later records ───────────────────────────────────
;; A blocker holds the workstream until an answer names it. When a review round, a verdict
;; or a close-then-reopen lands on top of it, the latest report is not the blocker any more.
;; A gate read only from that latest report then said "needs you" and offered nothing.

(defn- bury-a-blocker!
  "An activated workstream whose blocker (entry 1) sits under a later design verdict (entry 2),
   with nobody parked."
  []
  (let [w (workstream/create! :brian {:external-refs [] :activated? true})]
    (workstream/append-entry! :brian (:id w) {:kind :blocker}
      (pr-str {:format :blocker :summary "s" :needs "n?" :options sample-options :after "The work resumes once you answer."}))
    (workstream/append-entry! :brian (:id w) {:kind :design-verdict}
      (pr-str {:format :design-verdict :verdict :sound :round 1 :reason "Nothing moved."}))
    w))

(deftest a-workstream-carries-its-gate-and-the-gate-carries-no-pane-facts
  (with-tmp
    (fn [_]
      (let [w  (bury-a-blocker!)
            g  (work/gate :brian (:id w))
            ws (work/workstream :brian (:id w))]
        (is (= g (:gate ws))
            "the pane is handed the very gate the needs-you list holds, so the two ask one question")
        (is (not-any? #(contains? g %) [:arc :position])
            "the arc and position are the workstream map's alone")
        (is (some? (:arc ws)))
        (is (= [[(get-in ws [:position :stage]) :awaiting]]
               (keep #(when (:now %) [(:stage %) (:now %)]) (get-in ws [:arc :stages])))
            "the stage the blocker holds is marked as waiting on the person")))))

(deftest a-blocker-owed-an-answer-offers-no-done
  (is (= [:reply] (mapv :id (work/gate-actions :in-progress true nil {:awaiting :answer-blocker})))
      "marking the workstream done is no answer to the blocker it is halted on")
  (is (= [:reply :done] (mapv :id (work/gate-actions :in-progress true)))
      "a parked gate that owes no blocker still offers Done"))

(deftest an-unparked-blocker-without-branches-offers-an-answer
  (is (= [{:id :reply :label "Answer" :kind :resume :style :default :answers :ledger}]
         (work/gate-actions :in-progress false nil {:awaiting :answer-blocker}))
      "it says its words reach the ledger alone, so the card cannot promise a resume")
  (is (= [:conductor] (keep :answers (work/gate-actions :in-progress true nil {:reply-to :conductor})))
      "a Reply that answers a conductor's escalation says so")
  (is (= [] (work/gate-actions :in-progress false nil {}))
      "with nothing owed and nobody parked there is still nothing to offer"))


;; ── The triage gate: one Accept for every question ─────────────────────────
;; A report asks one question per defect, each with its own directions. No one
;; direction is the whole answer, so none is an action: Accept sends a choice per
;; question, and Defer decision accepts with all of them open.

(defn- triage-gate [parked? qs & {:as more}]
  (work/gate-actions :triage parked? nil (merge {:report-format :triage-report :questions qs} more)))

(deftest a-triage-that-asks-offers-accept-defer-and-dismiss
  (is (= [{:id :apply :label "Accept" :kind :mutation :style :primary :seq 7 :answers :questions}
          {:id :defer :label "Defer decision" :kind :mutation :style :default :seq 7}
          {:id :dismiss :label "Dismiss" :kind :mutation :style :danger}
          {:id :reply :label "Reply" :kind :resume :style :default}]
         (triage-gate true [{:directions sample-directions}
                            {:question "Q2?" :directions (vec (take 1 sample-directions))}] :seq 7))
      "Accept is the one primary, and both carry the position they were rendered at")
  (is (= [:apply :defer :dismiss] (map :id (triage-gate false [{:directions sample-directions}])))
      "they stand with nobody parked: apply! resumes no agent")
  (is (not-any? #(str/starts-with? (name (:id %)) "direction-")
                (triage-gate true [{:directions sample-directions}]))
      "no direction is an action of its own"))

(deftest a-triage-that-asks-nothing-offers-apply
  (is (= [:apply :dismiss] (map :id (triage-gate false []))))
  (is (= "Apply" (->> (triage-gate true [{:directions []}]) (filter #(= :apply (:id %))) first :label))
      "with nothing on offer there is nothing to defer")
  (is (= [:apply :dismiss]
         (map :id (triage-gate false [{:directions (vec (repeat 27 (first sample-directions)))}])))
      "a stored report past the alphabet cannot be lettered, so it is asked nothing"))

(deftest a-stored-report-past-the-authoring-cap-still-asks
  (is (= [:apply :defer :dismiss]
         (map :id (triage-gate false [{:directions (vec (repeat 7 (first sample-directions)))}])))))

(deftest accepted-report-is-the-only-route-a-choice-takes-to-notion
  (let [report {:format :triage-report
                :notion-writes {:effort :squirrel :description-prepend "why it broke"}}
        chosen (#'work/accepted-report report [(second sample-directions)])]
    (is (= :L (get-in chosen [:notion-writes :effort]))
        "the branch's own size replaces the deferred one")
    (is (= "why it broke" (get-in chosen [:notion-writes :description-prepend]))
        "and nothing else the branch carries lands: WHICH branch was taken lives in the acceptance")
    (is (not (str/includes? (get-in chosen [:notion-writes :description-prepend]) "Money type"))))
  (is (= {:format :proposed-ticket} (#'work/accepted-report {:format :proposed-ticket} nil))
      "a report with nothing to write to Notion is returned untouched"))

(deftest the-effort-is-the-largest-chosen-size
  (let [note   (fn [r] (get-in r [:notion-writes :description-prepend]))
        effort (fn [r] (get-in r [:notion-writes :effort]))
        sq     {:format :triage-report
                :notion-writes {:effort :squirrel :description-prepend "why it broke"}}
        sized  (assoc-in sq [:notion-writes :effort] :M)
        of     (fn [r ds] (#'work/accepted-report r ds))]
    (is (= :L (effort (of sq [{:effort :S} {:effort :L} {:effort :M}])))
        "the ticket holds every chosen fix, so it is sized by the largest")
    (is (str/includes? (note (of sq [{:effort :S} {:effort :L}]))
                       "Effort is the largest of the chosen fixes (S, L).")
        "and says so, listing the sizes, when they differ")
    (is (not (str/includes? (note (of sq [{:effort :S} {:effort :S}])) "largest"))
        "sizes that agree need no note")
    (is (= :S (effort (of sq [{:effort :S} {:effort :squirrel}])))
        "a fix that defers its size does not outweigh a sized one")
    (is (= [:squirrel true] ((juxt effort #(str/includes? (note %) "Effort left open"))
                             (of sq [{:effort :squirrel}])))
        "every chosen fix deferring its size leaves it open, and says so")
    (is (= [:squirrel true] ((juxt effort #(str/includes? (note %) "Effort left open")) (of sq nil)))
        "as does deferring every question")
    (is (= [:M false] ((juxt effort #(str/includes? (note %) "Effort left open")) (of sized nil)))
        "a sized report deferred lands its own size")))


(def ^:private decided-baseline
  ;; :intent names entry 1 — the goal is appended before the survey it scopes.
  {:format :baseline :strata [] :intent {:seq 1} :area "a" :bounded-by "b" :shape "s"
   :model {:elements [{:id "m" :sort :module :hides "h" :interface "i"}]
           :claims [{:id "c1" :about ["m"] :statement "p" :falsified-by "f"
                     :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
   :read ["src/a.clj"]})

(defn- decided-design
  "A workstream whose latest entry is a proceeding design decision on a verified
   baseline. Returns [ws-id baseline-seq design-seq decision-seq]."
  []
  (let [w  (workstream/create! :brian {:external-refs []})
        id (:id w)
        add (fn [kind r] (if (= :design-decision kind) (workstream/append-entry! :brian id {:kind :design-decision} (pr-str r)) (workstream/append-entry! :brian id {:kind kind} (pr-str r)))
              (count (:entries (workstream/read-ws :brian id))))]
    (add :intent {:format :intent :goal "g" :done-when ["d"]})
    (let [b (add :baseline decided-baseline)
          _ (add :baseline-review {:format :baseline-review :verdict :sufficient
                                   :baseline-seq b :reason "ok"})
          d (add :design {:format :design :strata [] :summary "s" :shape "sh"
                          :model {:elements [{:id "m" :sort :module}]
                                  :claims [{:id "one-path" :about ["m"] :statement "one path"
                                            :falsified-by "a second path" :evidence {:by :round}}]}
                          :standing {:relation :conforms}
                          :baseline {:seq b :relation :within} :intent {:seq 1}
                          :effort :S})
          dd (add :design-decision {:format :design-decision :recommend :proceed
                                    :design-seq d :reason "r"
                                    :checks [{:check :goal-served :status :held :note "n"}]
                                    :asks "worth doing now?"})]
      [id b d dd])))


(deftest an-option-may-not-say-it-approves-a-design
  ;; Picking an option grants nothing, so a blocker may not be written claiming it does.
  (with-tmp
    (fn [_]
      (let [[id _ d _] (decided-design)]
        (is (thrown? Exception
                     (workstream/append-entry!
                      :brian id {:kind :blocker}
                      (pr-str {:format :blocker :summary "s" :needs "Should we build this design?"
                               :after "The next decision round reads your answer."
                               :options [{:label "Build it" :summary "As designed."
                                          :approves-design d}
                                         {:label "Hold" :summary "Leave it."}]}))))))))

(deftest triaged-failed-spawn-is-not-a-gate-but-stays-on-board
  ;; The scenario the two tests above used to cover on a :ready gate: a triaged
  ;; ticket whose impl spawn failed. :ready is no longer a gate, so it drops off the
  ;; Needs-you inbox entirely — no stranded 'working…' possible — and is pulled from
  ;; the board instead, where its Promote/Drop pane actions render unconditionally.
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-11" :title "t"}]})]
        (tickets/open! :brian "BR-11" {:title "t"})
        (tickets/complete! :brian "BR-11")   ; ticket :triaged ⇒ :ready
        (is (nil? (work/gate :brian (:id w))) "a :ready workstream is not a gate")
        (is (= [:promote :drop] (map :id (work/gate-actions :ready false)))
            "board pane still offers promote/drop")))))

(def ^:private slack-edn-report
  "Valid TriageReport EDN for slack triage ledger tests."
  (pr-str {:format :triage-report :ticket-key "slack-C1-1.0" :determination :bug
           :title "Verdict" :summary "bug — slack report."
           :confidence {:level :high :reason "r"}
           :routing nil
           :questions [] :notion-writes nil :trail []}))

(deftest gates-excludes-a-ready-workstream
  (with-tmp
    (fn [_]
      ;; triaged + a non-parked session → stage :ready. Ready is a PULL queue: you
      ;; pull it off the board to promote, so it must NOT appear in the needs-you gates.
      (let [r (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-8" :title "t"}]})]
        (tickets/open! :brian "BR-8" {:title "t"})
        (triaged! (:id r) "BR-8" true))
      (is (empty? (work/gates :brian)) "a :ready workstream is not a gate")
      ;; …but it is still on the spine at :ready with its board actions available.
      (let [row (first (filter #(= :ready (:stage %)) (work/list-workstreams :brian)))]
        (is (some? row) "ready workstream is still on the board")
        (is (= [:promote :drop] (map :id (work/gate-actions :ready false)))
            "and its board pane still offers promote/drop")))))

(deftest gate-detail-nil-for-absent
  (with-tmp
    (fn [_]
      (is (nil? (work/gate :brian "ws-nope"))))))

(deftest with-shared-rows-reads-each-project-once
  ;; The board's bands are a fold of every row; the gates are not — the core answers them — so a
  ;; render reads each project's rows once, shared or not, and the gates read none.
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (triaged! (:id w) "x" false))
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [reads (atom 0)
              orig  wsv/workstream-rows]
          (with-redefs [wsv/workstream-rows (fn [& args]
                                              (swap! reads inc)
                                              (apply orig args))]
            (reset! reads 0)
            (work/all-gates)
            (is (= 0 @reads) "the gates read no row: the core answers them")

            (reset! reads 0)
            (work/with-shared-rows (fn [] (work/all-grouped) (work/all-grouped)))
            (is (= 1 @reads)
                "shared, the second projection reuses the first's rows")))))))

(defn- core-state* [ws-id] (nido.coordinator.work.core/state :brian ws-id))

(def ^:private stop-content
  {:question "This workstream's conductor has stopped. Wake it again?" :explored "e"
   :recommendation "r" :options [{:option "Wake it" :consequence "That is what happens."}]})

(defn- raise-person-ask!
  "Raise ask `ask` on workstream `ws-id` the way a conductor turn's ask reaches the person: the
   turn asks, the rules raise its call — a question, not a machine failure."
  [ws-id ask question]
  (let [k (client/ws-key :brian ws-id)
        t (str "conductor-" ask)]
    (doseq [[i c] (map-indexed vector
                               [{:command :start-job :job t :unit nil :spec {:executor :fake :instructions "i"}}
                                {:command :record-outcome :job t :attempt 1 :outcome :asked
                                 :call {:id (str "call-" ask) :question question}}
                                {:command :raise-operator-ask :ask ask :binds #{t}
                                 :content {:question question :explored "e" :recommendation "r"
                                           :options [{:option "yes" :consequence "That is what happens."} {:option "no" :consequence "That is what happens."}]}}])]
      (is (:events (client/command! k (str ws-id "/" ask "/" i) c))))))

(defn- stop-conductor!
  "Fail workstream `ws-id`'s conductor turns until the rules stop it, as a machine out of
   resources does: each turn ends without an outcome, the last saying on stderr why."
  [ws-id]
  (let [k (client/ws-key :brian ws-id)]
    (doseq [i (range 3)
            :let [t (str "conductor-" (+ 10 i))]]
      (is (:events (client/command! k (str ws-id "/start-" t) {:command :start-job :job t :unit nil
                                                                :spec {:executor :fake :instructions "i"}})))
      (is (:events (client/command! k (str ws-id "/end-" t)
                                    {:command :record-outcome :job t :attempt 1 :outcome :failed
                                     :detail (cond-> {:reason :ended-without-outcome}
                                               (= 2 i) (assoc :stderr "oh no: Bun has crashed."))}))))
    (is (:events (client/command! k (str ws-id "/stop") {:command :raise-conductor-stop :ask "conductor stopped 7"
                                                        :content stop-content})))))

(deftest a-stopped-conductor-says-why-from-each-failed-attempt
  ;; Each Attempt of a failed conductor turn that failed since one last did not is reported, with
  ;; its own recorded reason and stderr; a turn whose machine holds no Attempt, from the turn.
  (let [state {:jobs {"conductor-1" {:id "conductor-1" :status :completed}
                      "conductor-2" {:id "conductor-2" :status :failed :detail {:reason :deadline}
                                     :machine {:attempts [{:n 1 :ended :succeeded}
                                                          {:n 2 :ended :failed :detail {:reason :never-started}}
                                                          {:n 3 :ended :failed
                                                           :detail {:reason :ended-without-outcome :stderr "boom"}}]}}
                      "conductor-3" {:id "conductor-3" :status :cancelled :ended-by :takeover}}}]
    (is (= [{:turn "conductor-2" :attempt 2 :outcome :failed :why "it never started"}
            {:turn "conductor-2" :attempt 3 :outcome :failed
             :why "its agent exited without reporting an outcome" :stderr "boom"}]
           (work/conductor-failures state))
        "a cancelled turn counts toward no stop, so it is not said as what stopped it")))

(deftest failures-from-before-a-turn-that-asked-are-not-what-stopped-the-conductor
  ;; The core counts anew once a turn asks or completes, whatever that turn came to afterwards.
  (let [failed (fn [id started attempts]
                 [id {:id id :started started :status :failed :machine {:attempts attempts}}])
        bad    (fn [n] {:n n :ended :failed :detail {:reason :never-started}})
        turns  (fn [& ts] (map (juxt :turn :attempt) (work/conductor-failures {:jobs (into {} ts)})))]
    (is (= [["conductor-2" 2] ["conductor-3" 1]]
           (turns (failed "conductor-1" 1 [(bad 1)])
                  (failed "conductor-2" 2 [{:n 1 :ended :held} (bad 2)])
                  (failed "conductor-3" 3 [(bad 1)]))))
    (is (= [["conductor-3" 1]]
           (turns (failed "conductor-1" 1 [(bad 1)])
                  ["conductor-2" {:id "conductor-2" :started 2 :status :cancelled
                                  :machine {:attempts [{:n 1 :ended :held}]}}]
                  (failed "conductor-3" 3 [(bad 1)])))
        "one that asked and was then cancelled ends the list as well")
    (is (= [["conductor-1" 1] ["conductor-2" 2]]
           (turns (failed "conductor-1" 1 [(bad 1)])
                  (failed "conductor-2" 2 [{:n 1 :ended :pending} (bad 2)])))
        "an Attempt the host refused resources counts neither way")))

(deftest conductor-turns-are-read-in-the-order-they-started
  ;; Nothing makes a turn's id sort by when it started: the core's ordinal says.
  (let [t (fn [id started status] [id {:id id :started started :status status :detail {:reason :deadline}}])]
    (is (= ["conductor-9" "conductor-4"]
           (map :turn (work/conductor-failures
                       {:jobs (into {} [(t "conductor-12" 1 :completed)
                                        (t "conductor-9" 2 :failed)
                                        (t "conductor-4" 3 :failed)])}))))))

(deftest a-stopped-conductor-is-a-system-error-on-needs-you
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [a (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :title "Fix the thing"}]})
              b (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-10" :title "Ask me"}]})
              c (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-11" :title "Idle"}]})]
          (stop-conductor! (:id a))
          (raise-person-ask! (:id b) "ask-b" "Ship it?")
          (let [{:keys [gates] :as reading} (work/read-gates)
                by (into {} (map (juxt :ws-id identity)) gates)
                e  (by (:id a))]
            (is (= #{(:id a) (:id b)} (set (map :ws-id gates))) "both need the person: one Needs you list")
            (is (not (contains? reading :errors)) "and no list of its own for failures")
            (is (= :system-error (:needs e)) "the stopped conductor is a system error")
            (is (= :ask (:needs (by (:id b)))) "the question an ask")
            (is (= ["brian" "Fix the thing" "Its conductor stopped" "conductor stopped 7"]
                   ((juxt :project :label :what :core-ask) e)))
            (is (re-find #"last 3 conductor turns failed — its agent exited without reporting an outcome \(conductor-12\)"
                         (:because e))
                "it says what failed")
            (is (= "oh no: Bun has crashed." (:stderr (last (:failures e))))
                "and what the run said on its way down")
            (is (= [:wake] (map :id (:actions e))) "its one action is the recovery")
            (is (nil? (:ask e)) "and it asks no question")
            (is (= e (work/gate :brian (:id a))) "the pane's card is the list's")
            (let [pane (work/workstream :brian (:id a))]
              (is (= e (:gate pane)) "the pane carries its system-error card as its gate")
              (is (not (contains? pane :error)) "and no second key for it"))
            (is (nil? (:gate (work/workstream :brian (:id c)))) "an idle workstream's pane holds no card"))
          (testing "waking it answers the stop and takes it off Needs you"
            (is (= {:decision :woken} (work/resolve-gate! :brian (:id a) :wake)))
            (is (= [(:id b)] (map :ws-id (work/all-gates))))
            (is (= {:decision :woken} (work/resolve-gate! :brian (:id a) :wake))
                "a Wake once it is no longer stopped wakes it directly, as a stall's does")
            (is (= :woken (:kind (last (sort-by :id (vals (:inbox (core-state* (:id a)))))))))
            (is (= {:decision :core-refused :because "workstream-closed"}
                   (do (client/command! (client/ws-key :brian (:id a)) "close-a" {:command :close-workstream})
                       (work/resolve-gate! :brian (:id a) :wake)))
                "and is refused on a closed workstream"))
          (testing "a workstream holding a question and a stop needs the person as a system error first"
            (stop-conductor! (:id b))
            (let [g (work/gate :brian (:id b))]
              (is (= :system-error (:needs g)))
              (is (= [:wake] (map :id (:actions g)))))
            (testing "and an option answers the question, never the stop"
              (is (= {:decision :answered} (work/resolve-gate! :brian (:id b) :option-a)))
              (is (= :system-error (:needs (work/gate :brian (:id b))))))
            (testing "a workstream its ledger settled needs nobody, whatever the core holds open"
              (raise-person-ask! (:id b) "ask-b2" "And this?")
              (workstream/close! :brian (:id b) :done)
              (is (nil? (work/gate :brian (:id b)))))))))))

(deftest all-gates-are-the-core-s-open-asks
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [a (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :title "Fix the thing"}]})
              b (workstream/create! :brian {:external-refs []})]
          (is (empty? (work/all-gates)) "no open ask, no gate")
          (record-triggers! :brian)
          (is (= {:gates [] :unavailable {}} (work/read-gates)))
          (raise-person-ask! (:id a) "ask-1" "Carry on with the rebase?")
          (let [[g :as gs] (work/all-gates)]
            (is (= 1 (count gs)) "only the workstream with an open ask is a gate")
            (is (= :ask (:needs g)) "a question the core asks is an ask")
            (is (= [(:id a) "brian" "Fix the thing" "BR-9" "Carry on with the rebase?" "ask-1"]
                   ((juxt :ws-id :project :label :tag (comp :question :ask) :core-ask) g))))
          (testing "a closed workstream is no gate, whatever ask is open on it"
            (client/command! (client/ws-key :brian (:id a)) "close-a" {:command :close-workstream})
            (is (empty? (work/all-gates))))
          (is (some? b)))))))

(deftest an-ask-left-open-on-a-ledger-closed-workstream-is-dropped-at-its-close
  (doseq [[outcome cards] {:dismissed 0 :between-phases 1}]
    (testing (str "closed " outcome " on its ledger while the core still holds its ask open")
      (with-tmp
        (fn [_]
          (with-redefs [nido.platform.project/list-projects
                        (constantly {"brian" {:directory "/tmp/brian"}})]
            (let [{:keys [id]} (workstream/create! :brian {:external-refs []})]
              (raise-person-ask! id "ask-1" "Carry on with the rebase?")
              (workstream/append-entry! :brian id {:kind :closed}
                                        (pr-str {:format :closed :outcome outcome}))
              (is (contains? (nido.coordinator.work.core/asking :brian) id) "the core still answers it as asking")
              (let [reads    (atom 0)
                    sessions workstream/sessions]
                (with-redefs [workstream/sessions (fn [& args] (swap! reads inc) (apply sessions args))]
                  (is (= cards (count (#'work/asking-gates :brian))))
                  (is (= (pos? cards) (pos? @reads)) "a settled one's sessions are not read"))))))))))

(deftest an-ask-left-open-on-a-ticket-settled-in-notion-is-still-asked
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [{:keys [id]} (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :title "t"}]})
              row   #(first (filter (comp #{id} :ws-id) (work/list-workstreams :brian)))
              cards #(mapv (juxt :ws-id :needs) (work/all-gates))]
          (raise-person-ask! id "ask-1" "Carry on with the rebase?")
          (is (= [true [[id :ask]]] [(:needs-you (row)) (cards)]))
          (workstream/append-entry! :brian id {:kind :notion-status}
                                    (pr-str {:format :notion-status :page-id "p" :status "Done" :by :poller}))
          (is (contains? (nido.coordinator.work.core/asking :brian) id) "the core still holds the ask")
          (is (= [:done :parked-at-gate true] ((juxt :stage :engagement :needs-you) (row)))
              "an agent waits for the answer, so its row still needs the person")
          (is (= [[id :ask]] (cards)) "and is carded")
          (is (= [id] (map :ws-id (work/gates :brian))) "in its project's own list too")
          (is (= :ask (:needs (work/gate :brian id)) (:needs (:gate (work/workstream :brian id)))) "as its pane asks it")
          (workstream/append-entry! :brian id {:kind :closed} (pr-str {:format :closed :outcome :done}))
          (is (= [:settled false []] [(:engagement (row)) (:needs-you (row)) (cards)])
              "until its own ledger closes it"))))))

(deftest an-ask-on-a-ledger-that-cannot-be-read-is-still-shown
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [open! #(:id (workstream/create! :brian {:external-refs [{:adapter :notion :id % :title "t"}]}))
              [broken whole] [(open! "BR-9") (open! "BR-10")]
              read  #(update (work/read-gates) :gates (partial into #{} (map (juxt :ws-id :needs))))]
          (record-triggers! :brian)
          (raise-person-ask! broken "ask-1" "Carry on with the rebase?")
          (raise-person-ask! whole "ask-2" "Carry on with the rebase?")
          (let [both {:gates #{[broken :ask] [whole :ask]} :unavailable {}}
                seq  (workstream/append-entry!
                      :brian broken {:kind :findings}
                      (pr-str {:format :findings :round 1
                               :items [{:id "f1" :summary "a" :severity :tweak}]}))]
            (is (= both (read)))
            (history/rewrite! :brian broken seq "{:format :findings :this-will-not")
            (is (= both (read)) "neither its own ask nor another workstream's goes missing")
            (is (= :ask (:needs (work/gate :brian broken))) "and its pane asks it")))))))

(deftest a-stall-that-cannot-be-read-costs-no-other-its-card
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [open! #(:id (workstream/create! :brian {:external-refs [{:adapter :notion :id % :title "t"}]
                                                      :activated? true}))
              [asking broken stalled] (map open! ["BR-9" "BR-10" "BR-11"])
              read  #(update (work/read-gates) :gates (partial into #{} (map (juxt :ws-id :needs))))]
          (record-triggers! :brian)
          (raise-person-ask! asking "ask-1" "Carry on with the rebase?")
          ;; past its intent, so an agent owes the move, on an open unit the core does nothing on
          (doseq [id [broken stalled]]
            (workstream/append-entry! :brian id {:kind :intent}
                                      (pr-str {:format :intent :goal "g" :done-when ["d"]}))
            (client/command! (client/ws-key :brian id) (str id "/open")
                             {:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}))
          (is (= {:gates #{[asking :ask] [broken :system-error] [stalled :system-error]} :unavailable {}} (read)))
          (let [seq (workstream/append-entry!
                     :brian broken {:kind :findings}
                     (pr-str {:format :findings :round 1
                              :items [{:id "f1" :summary "a" :severity :tweak}]}))]
            (history/rewrite! :brian broken seq "{:format :findings :this-will-not"))
          (is (= {:gates #{[asking :ask] [stalled :system-error]} :unavailable {}} (read))
              "the other stall and the ask stand"))))))

(deftest a-close-only-its-ledger-holds-is-carried-to-the-core-once-nothing-runs
  (with-tmp
    (fn [_]
      (let [mint    (fn [] (:id (workstream/create! :brian {:external-refs []})))
            command (fn [id c] (is (:events (client/command! (client/ws-key :brian id) (str id "/" (random-uuid)) c))))
            open!   (fn [id] (command id {:command :open-unit :unit "u" :project "brian" :goal "g"}))
            run!    (fn [id] (command id {:command :start-job :job "t" :unit nil :spec {:executor :fake :instructions "i"}}))
            closed? (fn [id] (boolean (:closed? (core-state* id))))]
        (testing "a workstream whose own turn closed it: the turn ends as it would, then it is closed"
          (let [id (mint)]
            (open! id) (run! id)
            (workstream/close! :brian id :done nil :nido)
            (is (= [] (work/carry-closes! :brian)))
            (is (= [:running false] [(get-in (core-state* id) [:jobs "t" :status]) (closed? id)]))
            (command id {:command :record-outcome :job "t" :attempt 1 :outcome :completed})
            (is (re-find (re-pattern (str "closed brian/" id " in the core, as its ledger holds it: done"))
                         (with-out-str (is (= [id] (work/carry-closes! :brian))))))
            (is (= [:completed true :done] [(get-in (core-state* id) [:jobs "t" :status]) (closed? id)
                                            (:closed-as (core-state* id))]))
            (is (= "" (with-out-str (is (= [] (work/carry-closes! :brian))))) "once, and said once")))
        (testing "a job the core starts after the pass looked, and before it closes, runs on"
          (let [id (mint)]
            (workstream/close! :brian id :done nil :nido)
            (is (nil? (workstream/carry-close! :brian id (fn [_ _] (run! id) true))))
            (is (= [:running false] [(get-in (core-state* id) [:jobs "t" :status]) (closed? id)]))
            (command id {:command :record-outcome :job "t" :attempt 1 :outcome :completed})
            (is (= [id] (work/carry-closes! :brian)) "and a later pass closes it")))
        (testing "a birth whose unit never opened"
          (let [id (mint)]
            (workstream/close! :brian id :dropped nil :nido)
            (is (= [id] (work/carry-closes! :brian)))
            (is (closed? id))))
        (testing "one given up on its ledger alone, its conductor's stop still asking"
          (let [id (mint)]
            (stop-conductor! id)
            (workstream/close! :brian id :dismissed nil :person)
            (is (= [id] (work/carry-closes! :brian)))
            (is (closed? id))
            (is (not (contains? (nido.coordinator.work.core/asking :brian) id)))))
        (testing "one settled between phases again, its conductor's stop still asking or nothing at all"
          (let [stopped (mint) quiet (mint)]
            (stop-conductor! stopped)
            (open! quiet)
            (doseq [id [stopped quiet]] (workstream/close! :brian id :between-phases))
            (is (= #{stopped quiet} (set (work/carry-closes! :brian))))
            (is (empty? (nido.coordinator.work.core/asking :brian)))))
        (testing "between phases a question to the person is left to them"
          (let [id (mint) t "conductor-conductor stopped 1"]
            (raise-person-ask! id "conductor stopped 1" "Ship it?")
            (workstream/close! :brian id :between-phases)
            (is (= [] (work/carry-closes! :brian)) "told from a stop by its kind, never its name")
            (is (contains? (nido.coordinator.work.core/asking :brian) id))
            (command id {:command :answer-operator-ask :ask "conductor stopped 1" :answer "yes" :by :person})
            (is (= [] (work/carry-closes! :brian)) "answered, the turn that asked is still to resume")
            (command id {:command :resume-job :job t})
            (command id {:command :record-outcome :job t :attempt 2 :outcome :completed})
            (is (= [id] (work/carry-closes! :brian)))))
        (testing "between phases a call that has yet to reach the person holds it too"
          (let [id (mint)]
            (run! id)
            (command id {:command :record-outcome :job "t" :attempt 1 :outcome :asked
                         :call {:id "call-1" :question "Which way?"}})
            (workstream/close! :brian id :between-phases)
            (is (= [] (work/carry-closes! :brian)))))
        (testing "on any other close nobody is shown the question, so the close withdraws it, saying which"
          (doseq [outcome [:dismissed :done]]
            (let [id (mint)]
              (raise-person-ask! id "ask-1" "Ship it?")
              (workstream/close! :brian id outcome)
              (is (re-find (re-pattern (str "closed brian/" id " in the core, as its ledger holds it: "
                                            (name outcome) " — withdrew ask-1 \"Ship it\\?\""))
                           (with-out-str (is (= [id] (work/carry-closes! :brian))))))
              (is (= [true :withdrawn :cancelled]
                     [(closed? id) (get-in (core-state* id) [:operator-asks "ask-1" :status])
                      (get-in (core-state* id) [:jobs "conductor-ask-1" :status])])))))
        (testing "one open on its ledger, or reopened since, is left open"
          (let [open (mint) back (mint)]
            (workstream/close! :brian back :done)
            (workstream/reopen! :brian back :in-progress)
            (is (= [] (work/carry-closes! :brian)))
            (is (= [false false] (map closed? [open back])))))))))

(deftest a-landed-establish-proposal-keeps-its-card-beside-a-question-the-core-still-holds
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (doseq [[what ask!] {"a question"          #(raise-person-ask! % "ask-1" "Which way?")
                             "a conductor's stop" stop-conductor!}]
          (testing (str what " open in the core when its landing closed it on its ledger alone")
            (let [id   (establish/start-establish! :brian "readers go through the door")
                  card (juxt :needs :owes :core-ask)
                  list-cards #(mapv card (filter (comp #{id} :ws-id) (work/all-gates)))]
              (establish/propose-outcome! :brian id {:outcome    :established
                                                     :pattern    "every reader goes through the door"
                                                     :edge-cases ["a reader inside the door"]
                                                     :leverages  {:own-landing? true :commits []}
                                                     :counter    {:command "bb countdown"}})
              (ask! id)
              (is (some? (:core-ask (work/gate :brian id))) "still open, what the core asks comes first")
              (workstream/append-entry! :brian id {:kind :merged}
                                        (pr-str {:format :merged :commit "abcdef1234" :url "u" :title "t"}))
              (workstream/close! :brian id :done)
              (is (= [:ask :decide-establish nil] (card (work/gate :brian id))) "the pane offers the proposal")
              (is (= [:in-progress true :ask]
                     (some #(when (= id (:ws-id %)) ((juxt :stage :needs-you (comp :needs :status)) %))
                           (work/list-workstreams :brian)))
                  "as its row says")
              (try
                (work/hold! {:sweep? false})
                (work/grouped :brian)
                (is (= [[:ask :decide-establish nil]] (list-cards)) "and Needs you lists it")
                (finally (work/release!)))
              (is (= [id] (work/carry-closes! :brian)) "the close then reaches the core, withdrawing what it asked")
              (is (= [:ask :decide-establish nil] (card (work/gate :brian id))) "and the card stays as it was"))))))))

(deftest a-landed-establish-proposal-keeps-its-card-beside-a-session-that-failed-to-start
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (doseq [[what ask!] {"alone"                  (constantly nil)
                             "beside a question"      #(raise-person-ask! % "ask-1" "Which way?")
                             "beside a stopped conductor" stop-conductor!}]
          (testing what
            (let [id   (establish/start-establish! :brian "readers go through the door")
                  send! (fn [n c] (is (:events (client/command! (client/ws-key :brian id) (str id "/start/" n) c))))
                  card (juxt :needs :owes :core-ask)]
              (establish/propose-outcome! :brian id {:outcome    :established
                                                     :pattern    "every reader goes through the door"
                                                     :edge-cases ["a reader inside the door"]
                                                     :leverages  {:own-landing? true :commits []}
                                                     :counter    {:command "bb countdown"}})
              (send! 1 {:command :open-unit :unit "u" :project "brian" :goal "g"})
              (send! 2 {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :failed
                        :detail {:message "pg would not start"}})
              ;; the conductor hears of the failure and leaves it to the person
              (send! 3 {:command :start-job :job "c1" :unit nil :hears (vec (keys (:inbox (core-state* id))))
                        :spec {:executor :fake :instructions "i"}})
              (send! 4 {:command :record-outcome :job "c1" :attempt 1 :outcome :completed})
              (is (= [:system-error :retry-start nil] (card (work/gate :brian id)))
                  "still open, the failed start comes first")
              (ask! id)
              (workstream/append-entry! :brian id {:kind :merged}
                                        (pr-str {:format :merged :commit "abcdef1234" :url "u" :title "t"}))
              (workstream/close! :brian id :done)
              (is (= [:ask :decide-establish nil] (card (work/gate :brian id))) "the pane offers the proposal")
              (is (= [:in-progress true :ask]
                     (some #(when (= id (:ws-id %)) ((juxt :stage :needs-you (comp :needs :status)) %))
                           (work/list-workstreams :brian)))
                  "as its row says")
              (try
                (work/hold! {:sweep? false})
                (work/grouped :brian)
                (is (= [[:ask :decide-establish nil]]
                       (mapv card (filter (comp #{id} :ws-id) (work/all-gates))))
                    "and Needs you lists it")
                (finally (work/release!))))))))))

(deftest a-workstream-closed-for-good-needs-nobody-for-its-stopped-conductor
  ;; The same close as a landed Establish proposal's, with nothing left for the person to decide:
  ;; its row, its pane and Needs you all read it settled, before the core hears of the close and after.
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [{:keys [id]} (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :title "Fix the thing"}]})
              said (fn []
                     (try
                       (work/hold! {:sweep? false})
                       (work/grouped :brian)
                       {:row  (some #(when (= id (:ws-id %)) ((juxt :stage :needs-you :engagement) %))
                                    (work/list-workstreams :brian))
                        :pane (:gate (work/workstream :brian id))
                        :list (filterv (comp #{id} :ws-id) (work/all-gates))}
                       (finally (work/release!))))]
          (stop-conductor! id)
          (is (= [:system-error] (mapv :needs (:list (said)))) "open, the stop needs the person")
          (workstream/close! :brian id :done)
          (is (contains? (nido.coordinator.work.core/asking :brian) id) "the core still holds the stop open")
          (is (= {:row [:done false :settled] :pane nil :list []} (said)))
          (is (= [id] (work/carry-closes! :brian)))
          (is (= {:row [:done false :settled] :pane nil :list []} (said)) "and after the core closed it"))))))

(deftest the-pane-s-gate-is-the-list-s-card
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [a (workstream/create! :brian {:external-refs []})
              b (workstream/create! :brian {:external-refs []})]
          (raise-person-ask! (:id a) "ask-1" "Carry on with the rebase?")
          (let [reads (atom 0)
                orig  wsv/workstream-rows]
            (with-redefs [wsv/workstream-rows (fn [& args] (swap! reads inc) (apply orig args))]
              (is (= (first (filter #(= (:id a) (:ws-id %)) (work/all-gates)))
                     (work/gate :brian (:id a)))
                  "the pane's card is the one the list holds")
              (is (nil? (work/gate :brian (:id b))) "a workstream the list holds no card for has none")
              (is (= 0 @reads) "and it reads no held row"))))))))

(deftest a-project-the-core-cannot-read-is-unavailable-not-empty
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects
                    (constantly {"brian" {:directory "/tmp/brian"}})
                    client/stamps (fn [_] (client/unavailable "/tmp/core.sock"))]
        (let [r (work/read-gates)]
          (is (empty? (:gates r)))
          (is (= ["brian"] (keys (:unavailable r))))
          (is (= ["brian"] (keys (:unavailable (work/screen {:scope "all"} r))))))))))

(deftest gates-come-project-by-project-and-group-by-group
  ;; The projects are listed out of name order, the core answers its asks out of id order, and the
  ;; project between the two readable ones is not read: any two groups or projects changing places,
  ;; or a sort of either, shows here.
  (let [card (fn [project id] {:project (name project) :ws-id id})]
    (with-redefs [nido.platform.project/list-projects (constantly (array-map "nido" {} "down" {} "brian" {}))
                  wcore/asking            (fn [project]
                                            (when (= "down" (name project))
                                              (throw (ex-info "no core answers" {})))
                                            (array-map "ws-2" {} "ws-1" {}))
                  work/asking-gate        (fn [project ws-id _held] (card project ws-id))
                  work/stall-gates        (fn [project _asked] [(card project "stall")])
                  work/held-ledger-gates  (fn [project _asked] [(card project "held")])
                  schedules/red           (fn [project] {:red [{:project (name project) :trigger "nightly"}]})]
      (let [{:keys [gates unavailable]} (work/read-gates)
            order (map (juxt :project :ws-id) gates)]
        (is (= (for [project ["nido" "brian"]
                     id      ["ws-1" "ws-2" "stall" "held" "schedule/nightly"]]
                 [project id])
               order))
        (is (= {"down" "no core answers"} unavailable) "the project left out is named, with why")
        (is (= gates (work/all-gates)) "all-gates gives the same gates in the same order")))))

(deftest a-project-whose-red-triggers-are-not-known-keeps-its-other-gates
  (let [card (fn [project id] {:project (name project) :ws-id id})]
    (with-redefs [nido.platform.project/list-projects (constantly (array-map "nido" {} "fukan" {} "brian" {}))
                  wcore/asking            (constantly {"ws-1" {}})
                  work/asking-gate        (fn [project ws-id _held] (card project ws-id))
                  work/stall-gates        (constantly [])
                  work/held-ledger-gates  (constantly [])
                  schedules/red           (fn [project]
                                            (case project
                                              :nido  {:unknown "not recorded yet"}
                                              :fukan (throw (ex-info "its runs were not answered" {}))
                                              {:red []}))]
      (let [{:keys [gates unavailable red-unknown]} (work/read-gates)]
        (is (= [["nido" "ws-1"] ["fukan" "ws-1"] ["brian" "ws-1"]] (map (juxt :project :ws-id) gates)))
        (is (= {"nido" "not recorded yet" "fukan" "its runs were not answered"} red-unknown)
            "named beside them, so it never reads as fully read")
        (is (= {} unavailable) "nor as not read at all")))))

(deftest shared-rows-memo-does-not-outlive-its-render
  ;; Scoped, never global: the rows project the ledger on disk and nothing here
  ;; invalidates, so a memo that survived its render would serve a board another
  ;; tab had already moved on from.
  (is (nil? @#'work/*rows-memo*) "no memo before")
  (is (true? (work/with-shared-rows (fn [] (some? @#'work/*rows-memo*)))) "one during")
  (is (nil? @#'work/*rows-memo*) "and none after"))

(deftest resolve-gate-dismiss-settles-dismissed-and-marks-ticket
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-42"}]})]
        (is (= {:decision :dismissed} (work/resolve-gate! :brian (:id w) :dismiss)))
        (is (= :dismissed (:outcome (workstream/closure (workstream/read-ws :brian (:id w)))))
            "closed :dismissed, not :dropped — the outcome is a veto carrier in its
             own right, for rows with no ledger ref to stamp")
        (is (= :dismissed (tickets/status :brian "BR-42"))
            "dismiss records the off-radar disposition so auto-re-triage skips it")))))

(deftest dismiss-creates-ticket-record-when-absent-and-closes-ws
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-99"}]})]
        ;; never-triaged ticket: no meta record yet
        (is (nil? (tickets/status :brian "BR-99")))
        (is (= {:decision :dismissed} (work/dismiss! :brian (:id w))))
        (is (= :dismissed (tickets/status :brian "BR-99")))
        (is (some? (workstream/closure (workstream/read-ws :brian (:id w)))))))))

(deftest dismiss-marks-slack-ticket-via-ledger-key
  ;; A Slack workstream's ticket is keyed on its slack-message id, not a Notion
  ;; BR-####. dismiss! must stamp :dismissed there too (same ledger key the
  ;; triage report lives under) so the off-radar disposition isn't lost.
  (with-tmp
    (fn [_]
      (let [slack-id "slack-C1-2.0"
            w (workstream/create! :brian {:external-refs [{:adapter :slack-message
                                                           :id slack-id :title "msg"}]})]
        (is (= {:decision :dismissed} (work/dismiss! :brian (:id w))))
        (is (= :dismissed (tickets/status :brian slack-id))
            "dismiss stamps the slack-keyed ticket, not just notion ones")
        (is (some? (workstream/closure (workstream/read-ws :brian (:id w)))))))))

(deftest dismissing-a-ref-less-workstream-still-reaches-the-dismissed-band
  ;; ledger-ref is notion-or-slack only, so a ref-less coordinator workstream has
  ;; no ticket record for the veto to live on. If :closed doesn't carry it, the
  ;; :settled fold takes over and projects :done, and the veto is lost: the row
  ;; can no longer be told apart from finished work, and Restore has nothing to
  ;; undo.
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (= [:triage] (map :stage (work/list-workstreams :brian))))
        (is (= {:decision :dismissed} (work/dismiss! :brian (:id w))))
        (is (= [:dismissed] (map :stage (work/list-workstreams :brian)))
            "with no ledger key the :closed outcome is the veto's only carrier")
        (is (= [(:id w)] (mapv :ws-id (:dismissed (work/grouped :brian))))
            "and it is grouped as dismissed")
        (is (= {:decision :restored} (work/restore! :brian (:id w))))
        (is (= [:triage] (map :stage (work/list-workstreams :brian)))
            "Restore is the way back, with no ticket record involved either")))))

(deftest resolve-gate-apply-finalizes-the-ticket-nido-side
  ;; Apply is a direct nido-side mutation (an acceptance on the ledger), NOT a
  ;; claude resume — so it works for legacy pre-notion-cli reviews whose apply
  ;; conversation calls the removed Notion MCP tools (which stranded them in triage).
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-A9" :title "t"}]})
            resumed (atom false)]
        (tickets/open! :brian "BR-A9" {:title "t"})
        (with-redefs [nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
          (is (= {:decision :applied} (work/resolve-gate! :brian (:id w) :apply)))
          (is (false? @resumed) "Apply does NOT resume a conversation")
          (is (= :triaged (tickets/status :brian "BR-A9"))
              "Apply finalizes the ticket :triaged nido-side ⇒ it leaves :triage"))))))

(def ^:private notion-edn-report
  "Valid TriageReport EDN for notion triage ledger tests."
  (pr-str {:format :triage-report :ticket-key "BR-9" :determination :bug
           :title "Verdict" :summary "ticket-ledger report."
           :confidence {:level :high :reason "r"}
           :routing nil
           :questions [] :notion-writes nil :trail []}))

(deftest gates-excludes-settled-workstreams
  (with-tmp
    (fn [_]
      ;; a CLOSED workstream with a stale :ready stage-override must still fold to
      ;; :done and stay out of the inbox — closed wins over any stage-override
      (let [w (workstream/create! :brian {:external-refs []})]
        (workstream/close! :brian (:id w) :done))
      (is (empty? (work/gates :brian))
          "a settled (closed) workstream is never a gate, even with a :ready stage-override"))))

(deftest gates-resume-error-nil-when-clean
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-3" :title "t"}]})]
        (tickets/open! :brian "BR-3" {:title "t"})
        (is (nil? (:resume-error (first (work/gates :brian)))))))))

(deftest gate-actions-incoming
  (is (= [{:id :promote :label "Promote" :kind :mutation :style :primary}
          {:id :drop    :label "Dismiss" :kind :mutation :style :danger}]
         (work/gate-actions :incoming false)))
  (is (= (work/gate-actions :incoming false) (work/gate-actions :incoming true))
      "incoming actions don't depend on parked state"))

(deftest latest-report-falls-back-to-intake-text
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian
                {:stage :incoming
                 :external-refs [{:adapter :slack-message :id "slack-C-1.0"}]
                 :intake {:trigger :triage-slack-bugs
                          :payload {:id "slack-C-1.0" :text "the app crashed on save"}}})
            r (work/latest-report :brian (:id w))]
        (is (= :slack-report (:kind r)))
        (is (= "the app crashed on save" (:markdown r)))))))

(deftest workstream-includes-its-report
  (with-redefs [nido.coordinator.record.workstream/read-ws (fn [_ _] {:id "x"})
                work/latest-report (fn [_ _] {:kind :triage :at "t" :title "V" :markdown "# V"})
                ;; minimal stubs so workstream's other projections don't throw:
                nido.coordinator.view.workstreams/workstream-row (fn [_ _ & _] {:ws-id "ws-1" :stage :triage :label "BR-7" :source :notion})
                nido.coordinator.record.workstream/closure (constantly nil)
                nido.coordinator.lane.pipeline/status (constantly {:position {:at :intake} :owed-by :agent})
                nido.coordinator.record.standing/open-findings (constantly #{})
                work/live-session-names (constantly #{})]
    (is (= "# V" (-> (work/workstream "brian" "ws-1") :report :markdown)))))

(deftest list-workstreams-rows-carry-facets
  (with-tmp
    (fn [_]
      (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-1"}]
                                  :facets {:app-domain ["Teacher"] :type "bug"}})
      (let [row (first (work/list-workstreams :brian))]
        (is (= {:app-domain ["Teacher"] :type "bug"} (:facets row)))))))

(deftest facet-dimensions-from-config
  (with-tmp
    (fn [_]
      (with-redefs [views/facet-properties (constantly ["App Domain" "Type"])]
        (is (= [:app-domain :type] (work/facet-dimensions :brian)))))))

(deftest facet-values-distinct-plus-unclassified
  (with-tmp
    (fn [_]
      (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-1"}]
                                  :facets {:app-domain ["Teacher"]}})
      (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-2"}]
                                  :facets {:app-domain ["Student" "Teacher"]}})
      (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-3"}]})
      (let [vals (work/facet-values :brian :app-domain)]
        (is (= #{"Teacher" "Student"} (set (remove #{:unclassified} vals)))
            "both present domain values, order-independent")
        (is (= :unclassified (last vals)) ":unclassified is appended last")))))

(deftest facet-match-composes-and-handles-vectors
  (let [row {:facets {:app-domain ["Teacher"] :type "bug"}}]
    (is (work/facet-match? {:app-domain :all :type :all} row) "all passes")
    (is (work/facet-match? {:app-domain "Teacher" :type "bug"} row))
    (is (not (work/facet-match? {:app-domain "Student"} row)))
    (is (work/facet-match? {:app-domain "Teacher"} row) "vector membership"))
  (is (work/facet-match? {:app-domain :unclassified} {:facets {}}) "unclassified matches missing")
  (is (not (work/facet-match? {:app-domain :unclassified} {:facets {:app-domain ["Teacher"]}}))))

(deftest facet-dimensions-is-source-aware
  (with-redefs [views/facet-properties (constantly ["App Domain" "Type"])]
    (is (= [:app-domain :type] (work/facet-dimensions :brian :notion)))
    (is (= [:app-domain :type] (work/facet-dimensions :brian :all)))
    (is (= [] (work/facet-dimensions :brian :slack)))
    (is (= [] (work/facet-dimensions :brian :github)))
    (is (= [:app-domain :type] (work/facet-dimensions :brian)) "1-arity = project-wide (:all)")))

(deftest shipping-gate-actions
  (is (= #{:reply :drop} (set (map :id (work/gate-actions :shipping true)))))
  (is (= [] (work/gate-actions :shipping false))))

(deftest grouped-rows-flattens-all-bands
  ;; :ready is not a board band — grouped-rows never includes it, even when
  ;; present in the map (e.g. a hand-built fixture).
  (let [g {:incoming [{:id 1}] :triage {:in-flight [{:id 2}] :queued [{:id 3}]}
           :ready [{:id 4}] :in-progress [{:id 5}]}]
    (is (= #{1 2 3 5} (set (map :id (work/grouped-rows g)))))))

(deftest latest-report-prefers-workstream-entries
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (workstream/append-entry! :brian (:id w) {:kind :impl} "# First\n\none")
        (workstream/append-entry! :brian (:id w) {:kind :impl} "# Second\n\ntwo")
        (let [r (work/latest-report :brian (:id w))]
          (is (= :markdown (:format r)))
          (is (str/includes? (:markdown r) "Second") "returns the LATEST workstream entry"))))))

(deftest latest-report-reads-the-workstream-ledger-routed-by-ref
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-9"}]})]
        (tickets/open! :brian "BR-9" {:title "t"})
        (workstream/append-to-ref! :brian "BR-9" {:kind :impl} "# Impl\n\ndid it")
        (let [r (work/latest-report :brian (:id w))]
          (is (str/includes? (:markdown r) "did it")
              "reads the workstream ledger routed by the BR-#### ref"))))))

(deftest active-ledger-empty-when-no-entries
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (= [] (:entries (#'work/active-ledger :brian (:id w))))
            "no entries anywhere → empty vector")))))

(deftest active-ledger-reads-the-workstream-store-only
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-1"}]})]
        (tickets/open! :brian "BR-1" {:title "t"})       ; descriptive record, no entries
        (workstream/append-to-ref! :brian "BR-1" {:kind :note} "plan")
        (tickets/complete! :brian "BR-1")                ; accepted as reported
        (let [d (work/workstream :brian (:id w) 1)]
          (is (= :triaged (:status (:ledger d))) "status derived from the workstream's ledger")
          (is (= 2 (:report-count (:ledger d))) "count from the workstream ledger")
          (is (some? (:report d)) "the workstream entry renders"))))))

(deftest workstream-browses-entries-newest-first
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "# One\n\nfirst")
        (workstream/append-entry! :brian id {:kind :impl} "# Two\n\nsecond")
        (workstream/append-entry! :brian id {:kind :impl} "# Three\n\nthird")
        (let [d (work/workstream :brian id)]
          (is (= [3 2 1] (mapv :seq (:entries d))) "index is newest-first")
          (is (= ["Three" "Two" "One"] (mapv :title (:entries d))) "titles from headings")
          (is (= [:impl :impl :impl] (mapv :kind (:entries d))) "kinds carried")
          (is (nil? (:selected-seq d)) "the index alone — nothing opens itself")
          (is (nil? (:report d)) "and no report until the reader opens one"))))))

(defn- design-ledger!
  "Seed a workstream whose ledger a :design record of the older shape may legally join: an
   :intent at seq 1 and a :baseline at seq 2, the two entries it cites. Returns the ws-id.

   The goal is appended FIRST because the survey now cites it, and a citation
   can only name an entry already on the ledger. That order is the record model
   made observable: a baseline is scoped for a goal, so the goal exists first."
  [id]
  (workstream/append-entry! :brian id {:kind :intent}
    (pr-str {:format :intent :goal "the goal" :done-when ["it is done"]}))
  (workstream/append-entry! :brian id {:kind :baseline}
    (pr-str {:format :baseline :strata [] :intent {:seq 1}
             :area "the area" :bounded-by "the bound" :shape "the shape"
             :model {:elements [{:id "mod-m" :sort :module
                                 :hides "how p is stored" :interface "p"}]
                     :claims [{:id "c1" :about ["mod-m"] :statement "p holds"
                               :falsified-by "a caller that reads p without going through m"
                               :evidence {:by :round} :read-at ["src/x.clj:1"]}]}
             :read ["src/x.clj"]}))
  id)

(defn- design-entry
  "A schema-valid :design citing design-ledger!'s baseline + intent, optionally
   amending entry `amends`."
  ([summary] (design-entry summary nil))
  ([summary amends]
   (pr-str (cond-> {:format     :design :strata []
                    :summary    summary
                    :shape      "the shape"
                    :standing   {:relation :conforms}
                    :baseline   {:seq 2 :relation :within}
                    :intent     {:seq 1}
                    :model      {:elements [{:id "mod-m" :sort :module}]
                                 :claims [{:id "holds" :about ["mod-m"]
                                           :statement "the thing holds"
                                           :falsified-by "the thing does not hold"
                                           :evidence {:by :round}}]}
                    :effort     :S}
             amends (assoc :supersedes {:seq amends :why "the premise moved"})))))

(deftest workstream-index-back-references-a-superseded-entry
  ;; The amend path appends; the superseded record stays. No single row can see
  ;; that relation — without the back-reference the index is two rows both
  ;; reading "design" and the reader has to open the newer one to learn the
  ;; older is dead.
  (with-tmp
    (fn [_]
      (let [id (design-ledger! (:id (workstream/create! :brian {:external-refs []})))]
        (workstream/append-entry! :brian id {:kind :design} (design-entry "first shape"))
        (workstream/append-entry! :brian id {:kind :design} (design-entry "better shape" 3))
        (let [by-seq (into {} (map (juxt :seq identity)) (:entries (work/workstream :brian id)))]
          (is (= 3 (:supersedes (by-seq 4))) "the amending row carries what it amends")
          (is (nil? (:superseded-by (by-seq 4))) "nothing replaced it")
          (is (= 4 (:superseded-by (by-seq 3))) "and the amended row points forward")
          (is (nil? (:superseded-by (by-seq 1))) "the baseline it cites is not superseded"))))))

(deftest workstream-index-keeps-the-newest-superseder-of-a-twice-amended-entry
  ;; Two records amending the same seq is the patching /design §5 warns about,
  ;; but the index must still resolve: a reader follows the newest.
  (with-tmp
    (fn [_]
      (let [id (design-ledger! (:id (workstream/create! :brian {:external-refs []})))]
        (workstream/append-entry! :brian id {:kind :design} (design-entry "first"))
        (workstream/append-entry! :brian id {:kind :design} (design-entry "second" 3))
        (workstream/append-entry! :brian id {:kind :design} (design-entry "third" 3))
        (let [by-seq (into {} (map (juxt :seq identity)) (:entries (work/workstream :brian id)))]
          (is (= 5 (:superseded-by (by-seq 3))) "newest superseder wins")
          (is (nil? (:superseded-by (by-seq 5)))))))))

(deftest workstream-index-leaves-an-unamended-ledger-unmarked
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "# One\n\nfirst")
        (workstream/append-entry! :brian id {:kind :impl} "# Two\n\nsecond")
        (is (every? #(and (nil? (:supersedes %)) (nil? (:superseded-by %)))
                    (:entries (work/workstream :brian id)))
            "markdown entries carry no supersession, and nothing is stamped")))))

(deftest workstream-at-rest-still-carries-the-current-report-for-its-actions
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "# One\n\nfirst")
        (workstream/append-entry! :brian id {:kind :blocker}
          (pr-str {:format :blocker :summary "s" :needs "n?" :options sample-options :after "The work resumes once you answer."}))
        (let [at-rest (work/workstream :brian id)]
          (is (nil? (:report at-rest)) "the viewer stays closed — nothing opens itself")
          (is (= sample-options (:options (:action-report at-rest)))
              "the ACTIONS still see the parked blocker's branches: at rest the pane
               acts on the workstream as it stands, so the option buttons must not
               wait for the reader to open the entry first")
          (is (= 2 (:seq (:action-report at-rest)))
              "and it names its ledger position, which is what the click carries back"))
        (is (some? (:action-report (work/workstream :brian id 2)))
            "opening the CURRENT entry changes nothing")
        (is (nil? (:action-report (work/workstream :brian id 1)))
            "an older entry is a read-back — :on-latest? is false and no actions render")))))

(deftest workstream-selects-requested-entry
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "# One\n\nfirst")
        (workstream/append-entry! :brian id {:kind :impl} "# Two\n\nsecond")
        (let [picked (work/workstream :brian id 1)]
          (is (= 1 (:selected-seq picked)))
          (is (str/includes? (:markdown (:report picked)) "first")))
        (let [oob (work/workstream :brian id 99)]
          (is (nil? (:selected-seq oob)) "a seq no entry carries opens nothing")
          (is (nil? (:report oob)) "…rather than silently substituting another entry"))))))

(deftest workstream-single-entry-still-gets-an-index
  ;; Nothing opens by default, so the index is the ONLY way to reach an entry — a
  ;; single-entry ledger that skipped it would be unreadable.
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "# Solo\n\nonly")
        (is (= ["Solo"] (mapv :title (:entries (work/workstream :brian id)))))
        (is (str/includes? (:markdown (:report (work/workstream :brian id 1))) "only"))))))

(deftest workstream-index-title-falls-back-to-first-line
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "just prose no heading")
        (workstream/append-entry! :brian id {:kind :impl} "# Has heading\n\nx")
        (is (= ["Has heading" "just prose no heading"]
               (mapv :title (:entries (work/workstream :brian id))))
            "no markdown heading → first non-blank line")))))

(deftest workstream-index-title-uses-event-fields
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :implementation-plan}
          (pr-str {:format :implementation-plan :summary "x" :direction "First direction" :effort :S}))
        (workstream/append-entry! :brian id {:kind :blocker}
          (pr-str {:format :blocker :summary "y" :needs "Second needs?" :after "The work resumes once you answer."}))
        (let [d (work/workstream :brian id)]
          (is (= ["Second needs?" "First direction"] (mapv :title (:entries d)))
              "index titles come from each event's fields via report/report-title"))))))

(defn- review-event
  "A :review ledger event naming loop `run-id`."
  [run-id]
  (pr-str {:format :review-report :status :converged :base "main" :base-rev "abc123"
           :rounds 2 :fix-attempts 1 :defects-settled 1 :findings-remaining 0
           :targets-reviewed 1 :targets-skipped 0 :run-id run-id}))

(def ^:private review-report-json
  {:schema 1 :run-id "review-1" :status "converged"
   :target {:cwd "/w" :base "main" :base-rev "abc123" :files ["src/a.clj"]}
   :rounds [{:round 1 :status "continued"
             :phases [{:phase "review" :status "ok" :overall-correctness "incorrect"
                       :findings [{:title "[P2] Off by one" :body "the loop runs once too many"
                                   :priority 2 :file "/w/src/a.clj"
                                   :line-start 10 :line-end 12}]}
                      {:phase "fix" :status "ok" :commit "deadbeefcafe" :fixed-count 1}]}]})

(deftest review-entry-hydrates-its-rounds-from-the-loop-it-names
  ;; The ledger event carries the verdict + counts and NAMES its loop; the reader
  ;; hydrates the rounds from the report the loop's stream was sealed with, so a
  ;; surface can show what the review found.
  (old-records/writes-old-records
   #(with-tmp
    (fn [_tmp]
      (let [id (:id (workstream/create! :brian {:external-refs []}))
            k  (records/open-loop! :brian "review-1" {:ws (str "brian/" id) :kind :diff-review})]
        (records/append-loop! k [{:kind :report-final :report review-report-json}])
        (records/end-loop! k :converged "2026-01-01T00:00:00Z")
        (workstream/append-entry! :brian id {:kind :review} (review-event "review-1"))
        (let [r (:report (work/workstream :brian id 1))]
          (is (= :review-report (:format r)))
          (is (= 1 (count (get-in r [:detail :rounds]))) "rounds come from the loop's stream")
          (is (= "Off by one"
                 (-> r :detail :rounds first :phases first :findings first :title
                     (str/replace #"^\[P\d\]\s*" "")))
              "findings ride along with their round")))))))

(deftest review-entry-degrades-when-the-loop-holds-no-report
  ;; A loop the core holds no sealed report of: the event must still render its verdict.
  (old-records/writes-old-records
   #(with-tmp
    (fn [_tmp]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :review} (review-event "review-gone"))
        (let [r (:report (work/workstream :brian id 1))]
          (is (= :converged (:status r)) "the verdict survives")
          (is (nil? (:detail r)) "no sealed report hydrates to nil, not a throw")))))))

(deftest review-index-row-does-not-hydrate
  ;; The index needs titles, not every round of every review — a corrupt or absent
  ;; report.json must not cost the index anything.
  (old-records/writes-old-records
   #(with-tmp
    (fn [_tmp]
      (let [id (:id (workstream/create! :brian {:external-refs []}))]
        (workstream/append-entry! :brian id {:kind :impl} "# One\n\nx")
        (workstream/append-entry! :brian id {:kind :review} (review-event "review-unsealed"))
        (is (= ["Review: converged" "One"] (mapv :title (:entries (work/workstream :brian id))))
            "the index reads titles off the events themselves, never the loop's stream")
        (is (nil? (:detail (:report (work/workstream :brian id 2))))
            "and opening the entry survives a loop with no sealed report — no detail"))))))

(deftest screen-overview-and-detail-groups-are-identical
  ;; The same view-state must produce the same :groups regardless of whether a
  ;; selection is present (the overview vs detail bug).
  (let [grouped {:incoming [] :triage {:in-flight [] :queued []}
                 :in-progress [{:ws-id "p1" :origin :github :stage :in-progress}]
                 :shipping []}
        groups [{:project "brian" :grouped grouped}]
        vs-over {:surface :workstreams :scope "all" :selection nil}
        vs-det  (assoc vs-over :selection {:project "brian" :ws-id "p1"})
        g1 (:groups (work/screen vs-over {:groups groups :gates [] :pending #{}}))
        g2 (:groups (work/screen vs-det  {:groups groups :gates [] :pending #{}}))]
    (is (= g1 g2) "selection must not change the list")
    (is (= ["p1"] (map :ws-id (get-in (first g1) [:grouped :in-progress])))
        "rows survive regardless of origin — screen does not filter")))

(deftest screen-does-not-filter-rows
  ;; The regression guard for the bug this design fixes: a scratch :in-progress
  ;; row used to be invisible because the surface defaulted to source=notion.
  ;; screen must now return every row it is given, whatever the origin.
  (let [grouped {:incoming [{:ws-id "i1" :origin :slack :stage :incoming}]
                 :triage {:in-flight [{:ws-id "t1" :origin :notion :stage :triage}]
                          :queued []}
                 :in-progress [{:ws-id "p1" :origin :scratch :stage :in-progress}]
                 :shipping [{:ws-id "s1" :origin :github :stage :shipping}]}
        s (work/screen {:surface :workstreams :scope "all" :selection nil}
                       {:groups [{:project "brian" :grouped grouped}]
                        :gates [] :pending #{}})
        ids (set (map :ws-id (work/grouped-rows (:grouped (first (:groups s))))))]
    (is (= #{"i1" "t1" "p1" "s1"} ids) "every row survives, every origin")
    (is (not (contains? s :source-counts)) "source-counts is gone")
    (is (not (contains? s :facet-dims)) "facet-dims is gone")))

(deftest environment-nil-while-no-open-unit-s-session-is-up
  (with-redefs [nido.coordinator.record.workstream/sessions
                (fn [_ _] [{:name "u1-s" :unit "u1" :open? true :status :starting}
                           {:name "u0-s" :unit "u0" :open? false :status :ready}])]
    (is (nil? (work/environment :brian "ws-1"))
        "a session still starting, or one of a closed unit, is no environment")))


(deftest screen-keeps-every-gate-at-scope-all
  (let [gates [{:ws-id "a" :project "brian"} {:ws-id "b" :project "brian"}]
        s (work/screen {:surface :needs :scope "all" :source :notion :facets {}}
                       {:groups [] :gates gates :pending #{}})]
    (is (= 2 (count (:gates s))))))

(deftest screen-keeps-the-scopes-gates
  (let [gates [{:ws-id "a" :project "brian"} {:ws-id "b" :project "nido"}]
        s (work/screen {:scope "nido"} {:groups [] :gates gates :pending #{}})]
    (is (= ["b"] (map :ws-id (:gates s))) "the scoped view keeps its own")))

(deftest screen-marks-pending-gates-working
  (let [gates [{:ws-id "a" :project "brian" :working? false}
               {:ws-id "b" :project "brian" :working? true}]
        s (work/screen {:surface :needs :scope "all" :source :notion :facets {}}
                       {:groups [] :gates gates :pending #{"brian/a"}})]
    (is (true? (:pending? (first (filter #(= "a" (:ws-id %)) (:gates s)))))
        "optimistic bridge key marks pending")
    (is (true? (:pending? (first (filter #(= "b" (:ws-id %)) (:gates s)))))
        "a running (resumed) session marks pending")))

(deftest screen-scope-filters-both-groups-and-gates
  (let [groups [{:project "brian" :grouped {:incoming [] :triage {:in-flight [] :queued []}
                                            :ready [{:ws-id "r1" :origin :notion :facets {} :stage :ready}]
                                            :in-progress [] :shipping []}}
                {:project "foo" :grouped {:incoming [] :triage {:in-flight [] :queued []}
                                          :ready [{:ws-id "r2" :origin :notion :facets {} :stage :ready}]
                                          :in-progress [] :shipping []}}]
        gates [{:ws-id "r1" :project "brian"} {:ws-id "r2" :project "foo"}]
        s (work/screen {:surface :workstreams :scope "brian" :source :notion :facets {} :selection nil}
                       {:groups groups :gates gates :pending #{}})]
    (is (= ["brian"] (map :project (:groups s))))
    (is (= ["r1"] (map :ws-id (:gates s))))))

(deftest triage-dismiss-offered-for-every-origin
  ;; Reverses the retirement in 2026-07-17-triage-routing-model-design.md §5.
  ;; Dismiss is a nido-side veto now, made safe by the Dismissed band + Restore
  ;; rather than by refusing the action.
  (is (some #{:dismiss} (map :id (work/gate-actions :triage true :notion)))
      "Notion parked triage: Dismiss offered")
  (is (some #{:dismiss} (map :id (work/gate-actions :triage true :slack)))
      "Slack parked triage: Dismiss offered")
  (is (= [:apply :dismiss] (map :id (work/gate-actions :triage false :notion)))
      "Notion unparked triage: Dismiss, beside the accept that needs no agent")
  (is (= [:apply :dismiss] (map :id (work/gate-actions :triage false :slack)))
      "Slack unparked triage: same")
  (is (= (work/gate-actions :triage true :notion) (work/gate-actions :triage true))
      "origin no longer changes the result"))

(deftest dismissed-stage-offers-only-restore
  (let [restore [{:id :restore :label "Restore" :kind :mutation :style :default}]]
    (is (= restore (work/gate-actions :dismissed false)))
    (is (= restore (work/gate-actions :dismissed true))
        "a dismissed row offers Restore whether or not a session is still parked")
    (is (= restore (work/gate-actions :dismissed false :notion)))))

(def ^:private product-proposal
  {:format      :proposed-ticket
   :title       "Long links run past the chat bubble"
   :ticket-type "bug"
   :priority    "3 - Could"
   :source-url  "https://myco.slack.com/archives/C1/p100"
   :problem     "Message text overflows the bubble."
   :root-cause  "The body paragraph has no break-words; verified live in REPL."
   :fix         "Add break-words at chat.clj:477. Small."
   :app-domain  "Teacher"
   :product     {:where           "The Teaching Assistant chat, as a teacher."
                 :what-happens    "Long links run past the right edge of the bubble."
                 :expected        "Text wraps inside the bubble."
                 :who-is-affected "Any teacher using the chat."}})

(def ^:private proposed-ticket-edn
  "A ProposedTicket as written before :product/:doubt — no longer writable, still on disk in
   ledgers, and still accepted the way it was when written. Plant it with `legacy-append!`."
  (pr-str {:format :proposed-ticket
           :title "Logo bug on the pricing page"
           :ticket-type "bug"
           :priority "2 - Should"
           :source-url "https://myco.slack.com/archives/C1/p100"
           :problem "The logo disappears on mobile Safari."
           :root-cause "CSS media-query regression; verified live in REPL."
           :fix "Restore the logo rule for the mobile breakpoint. pricing.clj:42. Revert-shaped, small."}))

(defn- legacy-append!
  "Append `edn` as an old-era entry: what the write contract accepted when it was written."
  [ref edn]
  (with-redefs [report/validate-event (fn [_kind r] r)]
    (workstream/append-to-ref! :brian ref {:kind :proposed-ticket} edn)))

(deftest apply-proposed-creates-ticket-associates-ref-and-posts-link
  (with-tmp
    (fn [_]
      (let [ws       (workstream/create! :brian {:external-refs [{:adapter :slack-message
                                                                  :id "slack-C1-100.0" :title "msg"}]})
            posted   (atom nil)
            captured (atom nil)]
        (tickets/open! :brian "slack-C1-100.0" {:title "msg"})
        (legacy-append! "slack-C1-100.0" proposed-ticket-edn)
        (with-redefs [views/load-registry (fn [_] {:database "db-1"})
                      notion-client/keychain-token (fn [] "ntok")
                      notion-client/resolve-data-source-id (fn [_ _] "ds-1")
                      notion-client/create-page!
                      (fn [_ds _tok fields]
                        (reset! captured fields)
                        {:id "BR-4900" :page-id "pg" :url "https://notion/pg"})
                      slack-client/keychain-token (fn [] "stok")
                      slack-client/post-message (fn [ch _ opts] (reset! posted {:ch ch :opts opts}) {:ok true})]
          (let [r (work/apply! :brian (:id ws))]
            (is (= :created (:decision r)))
            (is (= "BR-4900" (:br r)))
            (is (= (:id ws) (:id (workstream/find-by-ref-id :brian "BR-4900")))
                "the BR-#### associates to THIS workstream — one ledger")
            (is (str/includes? (:description @captured) "**Problem**")
                "Notion body is the compact render, not a raw :description essay")
            (is (str/includes? (:description @captured) "**Fix**"))
            (is (= "C1" (:ch @posted)) "posts to the origin channel")
            (is (= "100.0" (get-in @posted [:opts :thread-ts])) "threaded on the message ts")
            (is (re-find #"notion/pg" (get-in @posted [:opts :text])) "link-back carries the page url")
            (is (= :triaged (tickets/status :brian "slack-C1-100.0"))
                "the slack-id ticket record completes → parked session sweeps to :done")))))))

(deftest apply-legacy-proposal-files-at-most-once
  (with-tmp
    (fn [_]
      (let [ws      (workstream/create! :brian {:external-refs [{:adapter :slack-message
                                                                 :id "slack-C1-100.0" :title "msg"}]})
            creates (atom 0)]
        (tickets/open! :brian "slack-C1-100.0" {:title "msg"})
        (legacy-append! "slack-C1-100.0" proposed-ticket-edn)
        (with-redefs [views/load-registry (fn [_] {:database "db-1"})
                      notion-client/keychain-token (fn [] "ntok")
                      notion-client/resolve-data-source-id (fn [_ _] "ds-1")
                      notion-client/create-page! (fn [& _] (swap! creates inc) {:error :network})
                      slack-client/keychain-token (fn [] "stok")
                      slack-client/post-message (fn [& _] {:ok true})]
          (is (= :network (:error (work/apply! :brian (:id ws)))))
          (is (= {:decision :error :error :filing-interrupted} (work/apply! :brian (:id ws)))
              "an Apply whose create may have landed is not retried blind")
          (is (= 1 @creates)))))))

(deftest apply-proposed-error-leaves-ws-parked
  (with-tmp
    (fn [_]
      (let [ws     (workstream/create! :brian {:external-refs [{:adapter :slack-message
                                                                :id "slack-C1-100.0" :title "msg"}]})
            posted (atom nil)]
        (tickets/open! :brian "slack-C1-100.0" {:title "msg"})
        (workstream/append-to-ref! :brian "slack-C1-100.0" {:kind :proposed-ticket}
                                   (pr-str product-proposal))
        (with-redefs [views/load-registry (fn [_] {:database "db-1"})
                      notion-client/keychain-token (fn [] "ntok")
                      notion-client/resolve-data-source-id (fn [_ _] "ds-1")
                      notion-client/create-page! (fn [_ds _tok _fields] {:error :auth})
                      slack-client/keychain-token (fn [] "stok")
                      slack-client/post-message (fn [ch _ opts] (reset! posted {:ch ch :opts opts}) {:ok true})]
          (let [r (work/apply! :brian (:id ws))]
            (is (= {:decision :error :error :auth} r))
            (is (nil? (workstream/find-by-ref-id :brian "BR-4900")) "no notion ref added on error")
            (is (nil? @posted) "no Slack post on error")
            (is (= :awaiting-input (tickets/status :brian "slack-C1-100.0"))
                "ticket not completed → ws stays parked & re-approvable")))))))

(deftest apply-proposed-guards-against-missing-slack-ref
  ;; Defensive: apply-proposed! is only reachable via the real Slack intake path,
  ;; where a proposal workstream always carries a :slack-message ref — but if one
  ;; ever lacked it (or carried a malformed id), the guard must short-circuit
  ;; BEFORE create-page! rather than create a Notion page and write ticket meta
  ;; under a nil key.
  (with-tmp
    (fn [_]
      (let [ws (workstream/create! :brian {:external-refs []})]
        (workstream/append-entry! :brian (:id ws) {:kind :proposed-ticket} (pr-str product-proposal))
        (with-redefs [notion-client/create-page!
                      (fn [& _] (throw (ex-info "create-page! must not be called" {})))]
          (let [r (work/apply! :brian (:id ws))]
            (is (= {:decision :error :error :no-slack-ref} r))
            (is (nil? (workstream/find-by-ref-id :brian "BR-4900"))
                "no notion ref added")))))))

;; ── Slack proposals concluded before acceptance ─────────────────────────────

(defn- slack-proposal-ws!
  "A triaging Slack workstream whose skill has recorded its ticket and appended `proposal`."
  [proposal]
  (let [ws (workstream/create! :brian {:external-refs [{:adapter :slack-message
                                                        :id "slack-C1-100.0" :title "msg"}]})]
    (tickets/open! :brian "slack-C1-100.0" {:title "msg"})
    (workstream/append-to-ref! :brian "slack-C1-100.0" {:kind :proposed-ticket} (pr-str proposal))
    ws))

(defn- with-slack-stubs
  "Run `f` with Notion and Slack stubbed. `opts`: :create (fn [fields] result), :post (fn
   [opts] result), :toggle (fn [page-id title sections] result). Returns what was called:
   {:created [fields …] :posted [opts …] :toggled [[page title sections] …] :started [ws-id …]}, a
   start being the workstream's unit opened in the core."
  [{:keys [create post toggle]} f]
  (let [calls (atom {:created [] :posted [] :toggled [] :started []})]
    (with-redefs [views/load-registry                  (fn [_] {:database "db-1"})
                  notion-client/keychain-token         (fn [] "ntok")
                  notion-client/resolve-data-source-id (fn [_ _] "ds-1")
                  notion-client/create-page!
                  (fn [_ds _tok fields]
                    (swap! calls update :created conj fields)
                    ((or create (constantly {:id "BR-4900" :page-id "pg" :url "https://notion/pg"}))
                     fields))
                  notion-client/append-to-toggle!
                  (fn [page-id title sections _tok]
                    (swap! calls update :toggled conj [page-id title sections])
                    ((or toggle (constantly {:ok true})) page-id title sections))
                  slack-client/keychain-token          (fn [] "stok")
                  slack-client/post-message
                  (fn [_ch _tok opts]
                    (swap! calls update :posted conj opts)
                    ((or post (constantly {:ok true})) opts))
                  work/core-resolve!                   (fn [_ ws-id action _]
                                                         (when (= :promote action) (swap! calls update :started conj ws-id))
                                                         {:decision :promoted})]
      (f)
      @calls)))

(deftest conclude-files-the-product-page-for-verification
  (with-tmp
    (fn [_]
      (let [ws (slack-proposal-ws! product-proposal)
            r  (atom nil)
            c  (with-slack-stubs {} #(reset! r (work/conclude! :brian (:id ws))))
            fields (first (:created c))]
        (is (= :filed (:decision @r)))
        (is (= :posted (:link @r)))
        (is (= {:status "Needs verification" :lifecycle "Development" :app-domain "Teacher"
                :ball-holder "169d872b-594c-8160-b432-000250f98e86"}
               (select-keys fields [:status :lifecycle :app-domain :ball-holder])))
        (let [body (pr-str (:children fields))]
          (is (= 1 (count (:children fields))) "the body is one callout")
          (is (= "callout" (:type (first (:children fields)))))
          (is (str/includes? body "Long links run past the right edge"))
          (is (not (str/includes? body "break-words")) "no technical text on the page")
          (is (not (str/includes? body "3 - Could")) "no property restated in the body"))
        (is (= (:id ws) (:id (workstream/find-by-ref-id :brian "BR-4900"))))
        (is (= "100.0" (:thread-ts (first (:posted c)))))
        (is (str/includes? (:text (first (:posted c))) "https://notion/pg"))
        (is (empty? (:started c)) "conclude never starts a drive")
        (is (tickets/held-by-gate? :brian "BR-4900"))
        (is (= :skip-active (tickets/gate-decision :brian "BR-4900"))
            "the Notion-side triage stands down for the filed page")))))

(deftest conclude-files-once-and-retries-a-failed-link
  (with-tmp
    (fn [_]
      (let [ws (slack-proposal-ws! product-proposal)
            c1 (with-slack-stubs {:post (constantly {:error :network})}
                 #(is (= :failed (:link (work/conclude! :brian (:id ws))))))
            r  (atom nil)
            c2 (with-slack-stubs {} #(reset! r (work/conclude! :brian (:id ws))))]
        (is (= 1 (count (:created c1))))
        (is (= :already-filed (:decision @r)))
        (is (empty? (:created c2)) "a filed workstream is never filed again")
        (is (= :posted (:link @r)) "the link that failed is posted on the next call")
        (let [c3 (with-slack-stubs {} #(reset! r (work/conclude! :brian (:id ws))))]
          (is (= :already (:link @r)))
          (is (empty? (:posted c3)) "a link Slack confirmed is not posted twice"))))))

(deftest conclude-mark-refuses-an-interrupted-filing
  (with-tmp
    (fn [_]
      (let [ws (slack-proposal-ws! product-proposal)]
        (with-slack-stubs {:create (constantly {:error :http :status 400})}
          #(is (= :http (:error (work/conclude! :brian (:id ws))))))
        (is (nil? (:filing-started-at (tickets/read-meta :brian "slack-C1-100.0")))
            "a definite refusal created nothing, so the mark is cleared and filing may retry")
        (with-slack-stubs {:create (constantly {:error :network})}
          #(is (= :network (:error (work/conclude! :brian (:id ws))))))
        (let [c (with-slack-stubs {}
                  #(is (= {:decision :error :error :filing-interrupted}
                          (work/conclude! :brian (:id ws)))))]
          (is (empty? (:created c)) "an unknown outcome is never retried blind"))))))

(deftest conclude-doubt-mentions-the-owner-and-files-nothing
  (with-tmp
    (fn [_]
      (let [doubt (-> product-proposal (dissoc :product :app-domain)
                      (assoc :doubt "Works as designed at normal zoom."))
            ws    (slack-proposal-ws! doubt)
            c     (with-slack-stubs {}
                    #(is (= {:decision :doubted} (work/conclude! :brian (:id ws)))))]
        (is (empty? (:created c)))
        (is (= "<@U08720YNAT1> Works as designed at normal zoom." (:text (first (:posted c)))))
        (is (= "100.0" (:thread-ts (first (:posted c)))))
        (with-slack-stubs {}
          #(is (= {:decision :error :error :doubted} (work/apply! :brian (:id ws)))
               "a doubt is overridden by a revised proposal, never accepted"))))))

(deftest apply-writes-the-analysis-then-starts-the-drive
  (with-tmp
    (fn [_]
      (let [ws (slack-proposal-ws! product-proposal)
            _  (with-slack-stubs {} #(work/conclude! :brian (:id ws)))
            r  (atom nil)
            c  (with-slack-stubs {} #(reset! r (work/apply! :brian (:id ws))))
            [page title sections] (first (:toggled c))]
        (is (= {:decision :created :br "BR-4900"} @r))
        (is (empty? (:created c)) "apply after conclude files nothing more")
        (is (= ["pg" "Engineering notes & history"] [page title]))
        (is (= ["Problem" "Root cause" "Fix"] (map :heading sections)))
        (is (= 1 (count (:started c))) "the ticket is started at once, its impl session brought up")
        (is (= :planning (tickets/status :brian "BR-4900") (tickets/status :brian "slack-C1-100.0"))
            "both refs name the one workstream, whose drive is now claimed")))))

(deftest a-link-that-failed-at-the-accept-is-retried-by-the-next-conclude
  (with-tmp
    (fn [_]
      (let [ws (slack-proposal-ws! product-proposal)
            r  (atom nil)]
        (with-slack-stubs {:post (constantly {:error :network})}
          #(do (work/conclude! :brian (:id ws)) (work/apply! :brian (:id ws))))
        (is (seq (workstream/entries-of :brian (:id ws) :triage-accepted)))
        (let [c (with-slack-stubs {} #(reset! r (work/conclude! :brian (:id ws))))]
          (is (= {:decision :already-filed :link :posted} (select-keys @r [:decision :link])))
          (is (= 1 (count (:posted c))))
          (is (empty? (:created c)) "and nothing is filed again"))))))

(deftest apply-starts-nothing-when-the-analysis-write-fails
  (with-tmp
    (fn [_]
      (let [ws (slack-proposal-ws! product-proposal)
            c  (with-slack-stubs {:toggle (constantly {:error :server})}
                 #(is (= {:decision :error :error :server} (work/apply! :brian (:id ws)))))]
        (is (= 1 (count (:created c))) "an unfiled proposal is filed first")
        (is (empty? (:started c)))
        (is (tickets/held-by-gate? :brian "BR-4900") "the gate keeps holding the ticket")))))

(deftest apply-non-proposal-still-finalizes-nido-side
  ;; Regression: the proposal branch must not disturb the legacy nido-only apply.
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-B1" :title "t"}]})]
        (tickets/open! :brian "BR-B1" {:title "t"})
        (with-redefs [nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
          (is (= {:decision :applied} (work/apply! :brian (:id w))))
          (is (= :triaged (tickets/status :brian "BR-B1"))))))))

(defn- routed-report-edn
  "TriageReport EDN string for a routed triage. `depth` :shallow ⇒ notion-writes nil.
   `directions` are asked as one question; `questions` adds further ones after it. Both, and
   `effort`, default to the questionless shape the older apply tests were written against."
  [{:keys [owner app-domain depth directions questions effort]}]
  (pr-str
   (cond-> {:format :triage-report :ticket-key "BR-77" :determination :bug
            :title "t" :summary "s" :confidence {:level :high :reason "r"}
            :routing {:owner owner :app-domain app-domain :depth depth}
            :questions (into (if (seq directions)
                               [{:question "Where should the total be rounded?" :context "c"
                                 :after "The ticket moves on with the fix you chose."
                                 :directions directions}]
                               [])
                             questions)
            :notion-writes nil :trail []}
     (= depth :deep)
     (assoc :notion-writes {:type "bug" :effort (or effort :M)
                            :status-transition ["Needs verification" "Not started"]
                            :title "enriched title"
                            :description-prepend "the enriched body"}))))

(defn- with-routed-ws
  "A parked Notion triage ws whose latest ledger entry is a routed :triage-report.
   `opts` reaches routed-report-edn, so a caller can give the report directions."
  ([depth owner app-domain f] (with-routed-ws depth owner app-domain nil f))
  ([depth owner app-domain opts f]
   (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-77"
                                                        :page-id "pg-77" :title "t"}]})]
     (tickets/open! :brian "BR-77" {:title "t"})
     (workstream/append-to-ref! :brian "BR-77" {:kind :triage}
                                (routed-report-edn (merge {:owner owner :app-domain app-domain
                                                           :depth depth}
                                                          opts)))
     (f w))))

(deftest apply-routed-shallow-writes-ball-holder-and-additive-app-domain
  (with-tmp
    (fn [_]
      (with-routed-ws :shallow :eric "Backend"
        (fn [w]
          (let [props (atom nil)]
            (with-redefs [notion-client/keychain-token (fn [] "tok")
                          notion-client/retrieve-page
                          (fn [_ _] {:properties {(keyword "App Domain")
                                                  {:multi_select [{:name "Teacher"}]}}})
                          notion-client/update-page-properties!
                          (fn [_pg p _tok] (reset! props p) {:ok true})
                          nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
              (let [r (work/apply! :brian (:id w))]
                (is (= :applied (:decision r)))
                (is (= {:people [{:id "955b4c25-7bce-4ca2-ab5e-d99acbcd423a"}]}
                       (get @props "Ball Holder")))
                (is (= #{"Teacher" "Backend"}
                       (set (map :name (:multi_select (get @props "App Domain")))))
                    "App Domain unions the routed value with the page's current tags")
                (is (nil? (get @props "Status")) "shallow writes no Status")
                (is (nil? (get @props "Type")) "shallow writes no Type")
                (is (= :triaged (tickets/status :brian "BR-77")))))))))))

(deftest apply-routed-deep-writes-properties-and-prepends-callout
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs [notion-client/keychain-token (fn [] "tok")
                          notion-client/retrieve-page (fn [_ _] {:properties {}})
                          notion-client/update-page-properties!
                          (fn [_pg p _tok] (reset! props p) {:ok true})
                          notion-client/retrieve-block-children (fn [_ _ _] {:results []})
                          notion-client/prepend-block-children!
                          (fn [_pg children _tok] (reset! prepended children) {:ok true})
                          nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
              ;; make the placement verify pass: first child after prepend is our callout
              (with-redefs [notion-client/retrieve-block-children
                            (fn [_ _ _] {:results [{:type "callout"
                                                    :callout {:rich_text [{:text {:content "🤖 Enriched (triage BR-77)\nx"}}]}}]})]
                (let [r (work/apply! :brian (:id w))]
                  (is (= :applied (:decision r)))
                  (is (= {:name "Not started"} (:status (get @props "Status"))) "deep sets Status to the transition target")
                  (is (= {:name "bug"} (:select (get @props "Type"))))
                  (is (= {:name "M"} (:select (get @props "Effort"))))
                  (is (= "enriched title" (get-in @props ["Task result" :title 0 :text :content])))
                  (is (some? @prepended) "deep prepends a callout")
                  (is (= :triaged (tickets/status :brian "BR-77"))))))))))))


;; ── Accepting a verdict, and choosing a branch while you do it ─────────────
;; Every other answer at a gate appends an entry naming what was decided. Apply
;; wrote to Notion and to the ticket record and left the ledger silent, so a
;; later session could not tell an accepted verdict from an unanswered one.

(defn- notion-write-redefs
  "with-redefs bindings for a deep apply that succeeds. `props` and `prepended`
   capture what would have been written."
  [props prepended]
  {#'notion-client/keychain-token        (fn [] "tok")
   #'notion-client/retrieve-page         (fn [_ _] {:properties {}})
   #'notion-client/update-page-properties! (fn [_pg p _tok] (reset! props p) {:ok true})
   #'notion-client/retrieve-block-children
   (fn [_ _ _] {:results [{:type "callout"
                           :callout {:rich_text [{:text {:content "🤖 Enriched (triage BR-77)\nx"}}]}}]})
   #'notion-client/prepend-block-children! (fn [_pg children _tok]
                                             (reset! prepended children) {:ok true})
   #'nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)})

(deftest choosing-a-direction-lands-its-size-and-records-the-choice
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        {:directions sample-directions :effort :squirrel}
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn []
                (is (= :applied (:decision (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["B"]}))))
                (is (= {:name "L"} (:select (get @props "Effort")))
                    "the branch's own size lands, in place of the deferred one the
                     report carried — which is the whole reason to click a branch")))
            (let [accepted (:report (work/workstream :brian (:id w) 2))]
              (is (= :triage-accepted (:format accepted)))
              (is (= 1 (:triage-seq accepted)) "it cites the report it accepted")
              (is (= [{:question  "Where should the total be rounded?"
                       :direction {:letter "B" :label "Introduce a Money type"
                                   :shape "Make per-line rounding unrepresentable." :effort :L}}]
                     (:answers accepted))
                  "and carries the branch in full — a reader of the timeline should
                   not have to open the entry this points at to learn what was decided"))
            (is (not (str/includes? (get-in (first @prepended) [:callout :rich_text 0 :text :content])
                                    "Money type"))
                "the label reaches Notion nowhere: which branch was taken is the
                 decision itself, and it lives in the acceptance entry alone")))))))

(deftest deferring-the-decision-applies-the-routing-and-says-so
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        {:directions sample-directions :effort :squirrel}
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn []
                (is (= :applied (:decision (work/resolve-gate! :brian (:id w) :defer 1))))
                (is (nil? (get @props "Effort"))
                    "nothing guesses a size to fill the hole — :squirrel is not a
                     value the Effort select holds")
                (is (str/includes? (get-in (first @prepended) [:callout :rich_text 0 :text :content])
                                   "Effort left open")
                    "so the page says the size is open on purpose, which is what
                     keeps the seam visible rather than reading as neglect")))
            (let [accepted (:report (work/workstream :brian (:id w) 2))]
              (is (= :triage-accepted (:format accepted)))
              (is (= [{:question "Where should the total be rounded?"}] (:answers accepted))
                  "every question answered as open — the routing stands and the
                   fixes were deliberately left to whoever builds it"))))))))

(def ^:private second-question
  {:question "Should the receipt show the rounding?" :context "c2"
   :after "The receipt is built as you choose."
   :directions [{:label "Show it" :shape "Print a rounding line." :effort :XS
                 :confidence {:level :high :reason "r"}}
                {:label "Hide it" :shape "Print nothing." :effort :M
                 :confidence {:level :high :reason "r"}}]})

(deftest accepting-several-questions-records-an-answer-for-each
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        {:directions sample-directions :questions [second-question] :effort :squirrel}
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn []
                (is (= :applied (:decision (work/resolve-gate! :brian (:id w) :apply
                                                               {:seq 1 :answers ["A" "B"]}))))
                (is (= {:name "M"} (:select (get @props "Effort")))
                    "the largest of the chosen sizes — S and M — is the ticket's")
                (is (str/includes? (get-in (first @prepended) [:callout :rich_text 0 :text :content])
                                   "Effort is the largest of the chosen fixes (S, M).")
                    "and the page says the sizes differed")))
            (is (= [["Where should the total be rounded?" "A"]
                    ["Should the receipt show the rounding?" "B"]]
                   (map (juxt :question (comp :letter :direction))
                        (:answers (workstream/latest-entry :brian (:id w) :triage-accepted))))
                "one answer per question, in the report's order")))))))

(deftest a-question-may-be-left-open
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        {:directions sample-directions :questions [second-question] :effort :squirrel}
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn []
                (is (= :applied (:decision (work/resolve-gate! :brian (:id w) :apply
                                                               {:seq 1 :answers [nil "A"]}))))
                (is (= {:name "XS"} (:select (get @props "Effort"))))))
            (is (= [nil "A"]
                   (map (comp :letter :direction)
                        (:answers (workstream/latest-entry :brian (:id w) :triage-accepted)))))))))))

(deftest an-accept-that-does-not-answer-this-report-writes-nothing
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        {:directions sample-directions :questions [second-question]}
        (fn [w]
          (with-redefs [notion-client/keychain-token
                        (fn [] (throw (ex-info "Notion must not be touched" {})))]
            (is (= {:decision :triage-stale}
                   (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]}))
                "one answer for two questions was given over a different report")
            (is (= {:decision :triage-stale}
                   (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A" "C"]}))
                "a letter that names no direction of its question")
            (is (= {:decision :triage-stale} (work/resolve-gate! :brian (:id w) :apply 1))
                "an Accept that carried no answers answers none of the questions"))
          (is (= 1 (count (:entries (workstream/read-ws :brian (:id w)))))))))))

(deftest accepting-a-report-the-ledger-has-moved-past-writes-nothing
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          ;; Another tab answered; the ledger's latest entry is the acceptance.
          (workstream/append-to-ref! :brian "BR-77" {:kind :triage-accepted}
                                     (pr-str {:format :triage-accepted :triage-seq 1}))
          (with-redefs [notion-client/keychain-token
                        (fn [] (throw (ex-info "Notion must not be touched" {})))]
            (is (= {:decision :triage-stale} (work/resolve-gate! :brian (:id w) :apply 1)))
            (is (= {:decision :triage-stale} (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]}))
                "a click against a page the ledger has moved past accepts a verdict
                 the human was not looking at"))
          (is (= 2 (count (:entries (workstream/read-ws :brian (:id w)))))
              "and nothing was appended for the refusal either"))))))

(deftest accepting-twice-is-refused-by-the-same-position-check
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn []
                (is (= :applied (:decision (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]}))))
                (reset! props nil)
                (reset! prepended nil)
                (is (= {:decision :triage-stale}
                       (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["B"]}))
                    "a second click of the same rendered page answers a report already accepted")
                (is (nil? @props) "and carries nothing out to Notion again")
                (is (nil? @prepended))
                (is (= 1 (count (workstream/entries-of :brian (:id w) :triage-accepted)))
                    "nor records a second acceptance")))))))))

(deftest a-letter-no-direction-answers-is-refused
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (with-redefs [notion-client/keychain-token
                        (fn [] (throw (ex-info "Notion must not be touched" {})))]
            (is (= {:decision :triage-stale} (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["C"]}))
                "the click carries a letter; the CURRENT ledger decides what it meant")))))))

(deftest a-failed-notion-write-records-nothing-and-stays-retryable
  ;; The order is the point, and it is the OPPOSITE of choose-option!'s. A resume
  ;; is a notification the decision stands without, so that record goes first. The
  ;; Notion write is the decision being carried out — it can fail, and the gate's
  ;; contract is that a failed apply is retried — so recording first would make the
  ;; acceptance the latest entry and the position check would refuse the retry.
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (with-redefs [notion-client/keychain-token (fn [] "tok")
                        notion-client/retrieve-page (fn [_ _] {:error :http})]
            (is (= {:decision :notion-failed :error :http}
                   (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]}))))
          (is (= 1 (count (:entries (workstream/read-ws :brian (:id w)))))
              "nothing was appended, so the gate is exactly as it was")
          (is (= :awaiting-input (tickets/status :brian "BR-77"))
              "and the ticket is still parked")
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn []
                (is (= :applied (:decision (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]})))
                    "so the same click, from the same page, works on the retry")))))))))

(deftest the-position-check-is-equality-not-presence
  ;; A click that carried NO position is stale against a ledger holding a
  ;; positioned report — that is the fail-closed. It is NOT stale against a ledger
  ;; holding none: the intake-text fallback has no :seq, and a ledger with nothing
  ;; in it cannot have moved past what was on screen. Reading the rule as
  ;; "a position is required" instead took the legacy nido-side apply away from
  ;; exactly the rows it exists for.
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (with-redefs [notion-client/keychain-token
                        (fn [] (throw (ex-info "Notion must not be touched" {})))]
            (is (= {:decision :triage-stale} (work/resolve-gate! :brian (:id w) :apply))
                "a positioned report, a click with no position → refused"))))))
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-L1" :title "t"}]})]
        (tickets/open! :brian "BR-L1" {:title "t"})
        (with-redefs [nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
          (is (= {:decision :applied} (work/resolve-gate! :brian (:id w) :apply))
              "an empty ledger, a click with no position → applied")
          (is (= :triaged (tickets/status :brian "BR-L1")))
          (is (= [{:format :triage-accepted}]
                 (map #(select-keys % [:format :triage-seq])
                      (workstream/entries-of :brian (:id w) :triage-accepted)))
              "and the acceptance cites nothing — there is no report to cite — accepting the
               ticket as reported"))))))

(deftest the-cli-apply-carries-no-position-and-still-records
  ;; `bb nido:ticket:apply` is the agent executing its own verdict inside its own
  ;; turn: there is no render-and-click gap for a position to guard. It still
  ;; leaves the trace, because a human confirmed it in chat.
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (let [props (atom nil) prepended (atom nil)]
            (with-redefs-fn (notion-write-redefs props prepended)
              (fn [] (is (= :applied (:decision (work/apply! :brian (:id w)))))))
            (let [accepted (:report (work/workstream :brian (:id w) 2))]
              (is (= :triage-accepted (:format accepted)))
              (is (= 1 (:triage-seq accepted)))
              (is (not-any? :direction (:answers accepted))
                  "the CLI path chooses no branch — it applies the report as written"))))))))

(deftest enriched-callout-splits-a-long-body-into-capped-runs
  ;; The callout is best-effort, so an over-2000-char run only ever showed up as
  ;; :warn — silently dropping the enrichment on the longest reports.
  (let [prepended (atom nil)
        desc      (apply str (repeat 700 "long body "))]   ; 7000 chars
    (with-redefs [notion-client/retrieve-block-children
                  (fn [_ _ _] {:results [{:type "callout"
                                          :callout {:rich_text [{:text {:content "🤖 Enriched (triage BR-77)\nx"}}]}}]})
                  notion-client/prepend-block-children!
                  (fn [_pg children _tok] (reset! prepended children) {:ok true})]
      (is (= :ok (#'work/prepend-enriched-callout! "pg-77" "BR-77" desc "tok")))
      (let [runs (get-in (first @prepended) [:callout :rich_text])]
        (is (< 1 (count runs)) "a 7000-char body must be split across runs")
        (is (every? #(<= (count (get-in % [:text :content])) notion-client/rich-text-limit) runs))
        (is (str/starts-with? (get-in (first runs) [:text :content]) "🤖 Enriched (triage BR-77)")
            "the marker stays in the FIRST run — our-callout? idempotency reads it there")))))

(deftest apply-routed-notion-failure-does-not-complete
  (with-tmp
    (fn [_]
      (with-routed-ws :shallow :eric "Backend"
        (fn [w]
          (with-redefs [notion-client/keychain-token (fn [] "tok")
                        notion-client/retrieve-page (fn [_ _] {:properties {}})
                        notion-client/update-page-properties! (fn [_ _ _] {:error :server})
                        nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
            (let [r (work/apply! :brian (:id w))]
              (is (= :notion-failed (:decision r)))
              (is (= :server (:error r)))
              (is (= :awaiting-input (tickets/status :brian "BR-77"))
                  "a failed Notion write leaves the ticket parked, NOT triaged"))))))))

(deftest apply-routed-page-read-failure-does-not-clobber-or-complete
  (with-tmp
    (fn [_]
      (with-routed-ws :shallow :eric "Backend"
        (fn [w]
          (let [wrote (atom false)]
            (with-redefs [notion-client/keychain-token (fn [] "tok")
                          notion-client/retrieve-page (fn [_ _] {:error :server})
                          notion-client/update-page-properties! (fn [_ _ _] (reset! wrote true) {:ok true})
                          nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
              (let [r (work/apply! :brian (:id w))]
                (is (= :notion-failed (:decision r)))
                (is (false? @wrote) "no property write is attempted when the page read failed — never clobber")
                (is (= :awaiting-input (tickets/status :brian "BR-77"))
                    "a failed read leaves the ticket parked, not triaged")))))))))

(deftest apply-routed-callout-bottom-landing-warns-but-completes
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher"
        (fn [w]
          (with-redefs [notion-client/keychain-token (fn [] "tok")
                        notion-client/retrieve-page (fn [_ _] {:properties {}})
                        notion-client/update-page-properties! (fn [_ _ _] {:ok true})
                        ;; first child never becomes our callout ⇒ position stripped
                        notion-client/retrieve-block-children (fn [_ _ _] {:results [{:type "paragraph"}]})
                        notion-client/prepend-block-children! (fn [_ _ _] {:ok true})
                        nido.coordinator.lane.facets/refresh-for-ticket! (fn [& _] nil)]
            (let [r (work/apply! :brian (:id w))]
              (is (= :applied (:decision r)) "properties landed ⇒ still applied")
              (is (= :warn (:callout r)) "callout didn't land at the top ⇒ flagged")
              (is (= :triaged (tickets/status :brian "BR-77"))))))))))

(deftest mutations-noop-on-workstream-less-id
  (with-tmp
    (fn [_]
      ;; A page-id that is not a real workstream (a bare row's ws-id).
      (is (= {:decision :no-workstream} (work/set-stage! :brian "pg-bare" :in-progress)))
      (is (= {:decision :no-workstream} (work/set-stage! :brian "pg-bare" :done)))
      (is (= {:decision :no-workstream} (work/resolve-gate! :brian "pg-bare" :promote)))
      (is (= {:decision :no-workstream} (work/resolve-gate! :brian "pg-bare" :drop))
          "drop would otherwise throw Workstream-not-found")
      (is (= {:decision :no-workstream} (work/dismiss! :brian "pg-bare"))))))


(deftest nothing-but-the-core-says-a-row-runs
  (with-tmp
    (fn [_]
      (let [w   (workstream/create! :brian {:external-refs []})
            id  (:id w)
            row #(first (filter (fn [r] (= id (:ws-id r))) (work/list-workstreams :brian)))
            quiet {:owed-by :agent :live false :stalled false :paused false :needs-you false :needs nil}]
        (testing "an agent owes it and the core holds no unit of it: nothing is the core's to move"
          (is (= quiet (:status (row))))
          (is (= :idle (:engagement (row)))))
        (testing "a claim and a session up are processes, not what runs"
          (with-redefs [nido.coordinator.record.activity/read-live (constantly {:kind :diff-review})
                        work/live-session-names                    (constantly #{"human-1"})]
            (is (= quiet (:status (row))))
            (is (nil? (:doing (row))))))))))

(deftest a-blocker-at-an-idle-workstream-reads-one-way-on-every-surface
  ;; brian ws-20261124-35a103 and ws-20261119-1c9605: a unit's agent wrote a blocker to the ledger
  ;; instead of asking through the core, and the core does nothing on it. They read Blocked with a
  ;; working dot, owed by the person, and were missing from Needs you.
  (with-tmp
    (fn [_]
      (let [w  (workstream/create! :brian {:external-refs [] :activated? true})
            id (:id w)
            _  (workstream/append-entry! :brian id {:kind :blocker}
                 (pr-str {:format :blocker :summary "s" :needs "Leave the template change out?"
                          :options sample-options :after "The work resumes once you answer."}))
            row (first (filter #(= id (:ws-id %)) (work/list-workstreams :brian)))
            ws  (work/workstream :brian id)
            g   (first (filter #(= id (:ws-id %)) (work/gates :brian)))]
        (is (= :blocked (get-in row [:position :at])))
        (is (= {:owed-by :person :live false :stalled false :paused false :needs-you true :needs :ask}
               (:status row)))
        (is (nil? (:doing row)))
        (is (:needs-you row) "the board row needs the person")
        (is (= :parked-at-gate (:engagement row)))
        (is (= (:status row) (:status ws)) "the pane reads the row's activity")
        (is (= [[(get-in ws [:position :stage]) :awaiting]]
               (keep #(when (:now %) [(:stage %) (:now %)]) (get-in ws [:arc :stages])))
            "the arc waits on the person at the stage the blocker holds")
        (is (some? g) "it is on Needs you")
        (is (= :answer-blocker (:owes g)))
        (is (= :ask (:needs g)) "carded as an ask")
        (is (= :blocker (get-in g [:report :format])) "the card carries the blocker it answers")))))

(deftest a-blocker-past-the-implementation-is-awaited-past-the-spine
  ;; A position past the implementation names no spine stage, so no stage can be the one the
  ;; person is awaited at — and the arc still says they are, past the spine, in the category the
  ;; activity names: a blocker there as an ask, a release candidate as a landing.
  (with-tmp
    (fn [_]
      (let [w  (workstream/create! :brian {:external-refs [] :activated? true})
            id (:id w)]
        (doseq [[pos needs] [[{:at :blocked :next {:stage :answer-blocker :mode :human}} :ask]
                             [{:at :release-candidate :next {:stage :land :mode :release}} :landing]]]
          (with-redefs [pipeline/of (constantly pos)]
            (let [ws (work/workstream :brian id)]
              (is (nil? (get-in ws [:position :stage])) "the position names no spine stage")
              (is (= needs (get-in ws [:status :needs])))
              (is (empty? (filter :now (get-in ws [:arc :stages]))) "no stage is marked")
              (is (= {:needs needs} (get-in ws [:arc :past]))
                  "the arc says the person is awaited past the spine, in the activity's category"))))
        (with-redefs [pipeline/of (constantly {:at :implementing :next {:stage :implement :mode :authoring}
                                               :stage :implementation})]
          (is (nil? (get-in (work/workstream :brian id) [:arc :past]))
              "nothing is awaited past the spine while the person is not needed"))))))

(deftest a-merge-waiting-its-turn-reads-merging-queued-and-runs-nothing
  (with-tmp
    (fn [_]
      (let [w  (workstream/create! :brian {:external-refs [] :activated? true})
            id (:id w)]
        (with-redefs-fn {#'board/band-of (fn [& _] :shipping)}
          (fn []
            (let [row (first (filter #(= id (:ws-id %)) (work/list-workstreams :brian)))
                  ws  (work/workstream :brian id)]
              (is (= :shipping (:stage row)))
              (is (= {:source :merge :phase :queued} (:doing row)))
              (is (false? (get-in row [:status :live])) "no working dot")
              (is (= (:doing row) (:doing ws)))
              (is (empty? (filter #(= :running (:now %)) (get-in ws [:arc :stages])))
                  "no arc stage reads running")
              (is (= (:doing row) (get-in ws [:arc :past :doing]))
                  "the arc carries the queued merge past the spine, as the row's mark reads it"))))))))

(deftest entry-phase-reads-the-kind-of-entry
  (is (= :serving (nido.session.state/entry-phase {:instance-id "i" :app-port 4000})))
  (is (= :serving (nido.session.state/entry-phase {:instance-id "i" :nrepl-port 4000 :boot-pid 7}))
      "a recorded port wins: the boot's registration replaced the placeholder")
  (is (= :booting (nido.session.state/entry-phase {:instance-id "i" :boot-pid 7})))
  (is (= :lite    (nido.session.state/entry-phase {:instance-id "i"})))
  (is (nil? (nido.session.state/entry-phase {})))
  (is (nil? (nido.session.state/entry-phase nil))))

(deftest session-live?-reads-app-or-nrepl-only
  ;; this boot's start as the runtime's kernel gives it (/proc), whatever host runs the test
  (with-redefs [nido.platform.process/tcp-open? (fn [port] (= 4000 port))
                nido.session.state/boot-began   (delay (.minusSeconds (java.time.Instant/now) 3600))]
    (is (true?  (nido.session.state/session-live? {:app-port 4000})))
    (is (true?  (nido.session.state/session-live? {:nrepl-port 4000})))
    (is (false? (nido.session.state/session-live? {:app-port 4001 :nrepl-port 4002})))
    (is (false? (nido.session.state/session-live? {:pg-port 4000}))  "pg excluded")
    (is (false? (nido.session.state/session-live? {:repl-pid 12345})) "pid excluded — PIDs get recycled")
    (is (false? (nido.session.state/session-live? {})))
    (is (false? (nido.session.state/session-live? nil)) "no entry is a session that is down")
    (is (true?  (nido.session.state/session-live? {:instance-id "i"})) "a :lite entry records no port")
    (is (false? (nido.session.state/session-live? {:instance-id "i" :boot-pid 77}))
        "a boot placeholder records no port and is not up")
    (is (false? (nido.session.state/session-live? {:instance-id "i" :app-port 4001}))
        "a recorded port is probed, whatever else the entry holds")
    (is (false? (nido.session.state/session-live? {:instance-id "i" :created-at "2000-01-01T00:00:00Z"}))
        "a :lite entry registered before this host boot died with it")
    (is (true?  (nido.session.state/session-live? {:instance-id "i" :created-at (str (java.time.Instant/now))}))
        "a :lite entry registered in this boot stands")))

(deftest machine-facts-keyed-by-session-name
  (let [base (fs/create-temp-dir)
        at   #(str (fs/path base %))]
    (try
      (doseq [n ["a" "b" "c" "feat/x"]] (fs/create-dirs (at n)))
      (with-redefs [nido.platform.project/list-projects (constantly {"p" {:directory "/x"}})
                    nido.session.lifecycle/worktrees-dir (constantly (str base))
                    nido.session.state/read-registry
                    (constantly {(at "a")      {:instance-id "p--ws" :container "nido-t-p-a" :url "u"}
                                 (at "b")      {:instance-id "p--ws" :container "nido-t-p-b"}
                                 (at "feat/x") {:instance-id "p--ws-2" :container "nido-t-p-feat-x"}
                                 (at "gone")   {:instance-id "p--ws-3" :container "nido-t-p-gone"}})
                    work/live-session-names (constantly #{"a" "c" "feat/x"})]
        (let [facts (work/machine-facts "p" ["a" "b" "feat/x" "gone"])]
          (is (= #{"a" "b" "feat/x"} (set (keys facts)))
              "the sessions asked for whose worktree is there")
          (is (= {:live? true :url "u" :runtime "p--ws" :container "nido-t-p-a"} (get facts "a")))
          (is (= {:live? false :url nil :runtime "p--ws" :container "nido-t-p-b"} (get facts "b"))
              "two sessions of one workstream are two containers")
          (is (= {:live? true :url nil :runtime "p--ws-2" :container "nido-t-p-feat-x"} (get facts "feat/x"))
              "a session whose name holds a slash is one as any other")))
      (finally (fs/delete-tree base)))))

(deftest restore-clears-the-status-and-reopens-the-workstream
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian
                {:stage :triage
                 :external-refs [{:adapter :notion :id "BR-77" :page-id "pg" :url "u"}]})]
        (tickets/open! :brian "BR-77" {:title "t"})
        (workstream/append-entry! :brian (:id w) {:kind :impl} "# Verdict\n\nneeds-info.")
        (is (= {:decision :dismissed} (work/dismiss! :brian (:id w))))
        (is (= :dismissed (tickets/status :brian "BR-77")))

        (is (= {:decision :restored} (work/restore! :brian (:id w))))
        (is (nil? (tickets/status :brian "BR-77"))
            "the auto-triage gate treats it as never-triaged")
        (is (nil? (workstream/closure (workstream/read-ws :brian (:id w))))
            "workstream reopened")
        (is (= :triaging (:stage (workstream/newest-choice (workstream/read-ws :brian (:id w)))))
            "stored OUTSIDE lifecycle-stages so it never becomes a manual override")))))

(deftest dismiss-and-restore-act-on-the-core-before-the-ledger
  (with-tmp
    (fn [_]
      (let [mint    (fn [br] (:id (workstream/create! :brian {:external-refs [{:adapter :notion :id br}]})))
            command (fn [id k c] (client/command! (client/ws-key :brian id) (str id "/" k) c))
            closes  (fn [id] (count (filter #(= :closed (:kind %)) (:entries (workstream/read-ws :brian id)))))
            settled (fn [id] (:outcome (workstream/closure (workstream/read-ws :brian id))))]
        (testing "a dismissed workstream is closed in the core, its unit, its turn and its question with it"
          (let [id (mint "BR-501")]
            (is (:events (command id "open" {:command :open-unit :unit id :project "brian" :goal "g"})))
            (raise-person-ask! id "ask-501" "Go on?")
            (is (= {:decision :dismissed} (work/dismiss! :brian id)))
            (let [st (core-state* id)]
              (is (:closed? st))
              (is (empty? (d/awaiting-person st)))
              (is (= #{:retracted} (set (map :status (vals (:units st)))))))
            (is (= :dismissed (settled id)))
            (testing "restored, it is open in both, asks nothing again, and a new triage may start on it"
              (is (= {:decision :restored} (work/restore! :brian id)))
              (is (not (:closed? (core-state* id))))
              (is (nil? (settled id)))
              (is (nil? (work/gate :brian id)))
              (is (:events (command id "again" {:command :open-unit :unit (str id "-1") :project "brian" :goal "g"}))))))
        (testing "one the core refuses is told so, and nothing is written"
          (let [id (mint "BR-502")]
            (with-redefs [client/command! (fn [& _] {:refused {:reason :not-now}})]
              (is (= {:decision :core-refused :because "not-now"} (work/dismiss! :brian id))))
            (is (nil? (settled id)))
            (is (not (:closed? (core-state* id))))
            (work/dismiss! :brian id)
            (with-redefs [client/command! (fn [& _] {:error "no answer"})]
              (is (= {:decision :core-refused :because "no answer"} (work/restore! :brian id))))
            (is (= :dismissed (settled id)))))
        (testing "one dismissed on its ledger alone is closed in the core by the ticket verb"
          (let [id (mint "BR-503")]
            (workstream/close! :brian id :dismissed nil :person)
            (is (not (:closed? (core-state* id))))
            (tickets/dismiss! :brian "BR-503")
            (is (:closed? (core-state* id)))
            (is (= 1 (closes id)) "with no second entry")))))))

(deftest every-reopen-but-an-undone-dismissal-leaves-its-conductor-something-to-wake-on
  (with-tmp
    (fn [_]
      (let [command (fn [id k c] (client/command! (client/ws-key :brian id) (str id "/" k) c))
            owed?   (fn [id] (nido.core.buffer/wake-owed? (core-state* id) 3))
            up      (fn [id unit] (command id (str "up/" unit) {:command :record-provision-outcome :unit unit :attempt "a"
                                                                :want :up :outcome :done :cwd "/wt"}))
            shipped (fn [identity]
                      (let [id (:id (workstream/create! :brian identity))]
                        (command id "close" {:command :close-workstream})
                        (workstream/close! :brian id :done)
                        id))
            round   {:items [{:summary "broken" :severity :blocker}]}]
        (testing "findings on a ticket: its unit is opened, and its session coming up wakes"
          (let [id (shipped {:external-refs [{:adapter :notion :id "BR-601"}]})]
            (with-redefs [nido.coordinator.lane.start/start-ticket! (fn [& _] {:decision :started :ws-id id})]
              (work/file-findings! :brian id round))
            (is (not (:closed? (core-state* id))))
            (is (:events (up id id)))
            (is (owed? id))))
        (testing "findings on any other activated workstream: a notice of the round wakes"
          (let [id (shipped {:external-refs [] :activated? true})]
            (work/file-findings! :brian id round)
            (is (not (:closed? (core-state* id))))
            (is (owed? id))))
        (testing "findings on one never activated: open again, and the person's own words wake"
          (let [id (shipped {:external-refs []})]
            (work/file-findings! :brian id round)
            (is (not (:closed? (core-state* id))))
            (is (not (owed? id)))
            (work/person-says! :brian id "fix it" [])
            (is (owed? id))))
        (testing "a message sent while it was closed is heard once a fire reopens it"
          (let [id (shipped {:external-refs [{:adapter :notion :id "BR-602"}]})]
            (work/person-says! :brian id "look again" [])
            (is (not (owed? id)))
            (is (= :opened (:result (work/open-reaction!
                                     {:project :brian :event-id "e-602"
                                      :trigger {:name :triage :skill :triage-bug :session-profile :full :payload "x"}
                                      :payload {:adapter :notion :id "BR-602" :title "T"}}))))
            (is (not (:closed? (core-state* id))))
            (is (owed? id))))
        (testing "undoing a dismissal wakes nobody"
          (let [id (:id (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-603"}]}))]
            (work/person-says! :brian id "hello" [])
            (work/dismiss! :brian id)
            (is (= :dismissed (:closed-as (core-state* id))))
            (work/restore! :brian id)
            (is (not (:closed? (core-state* id))))
            (is (not (owed? id)))))))))

(deftest a-closed-workstream-with-an-ask-is-listed-and-settled
  (with-tmp
    (fn [_]
      (let [id   (:id (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-504" :title "Old one"}]}))
            open (:id (workstream/create! :brian {:external-refs []}))
            st*  (atom nil)]
        (raise-person-ask! id "ask-504" "Go on?")
        (raise-person-ask! open "ask-505" "And this?")
        (is (empty? (work/closed-with-asks :brian)) "an open workstream's ask is the person's, not a leftover")
        (is (= {:decision :core-refused :because "workstream-not-closed"} (work/settle-closed! :brian open)))
        (is (seq (d/awaiting-person (core-state* open))))
        ;; closed as it was before a close settled its asks
        (reset! st* (d/evolve (core-state* id) {:event :workstream-closed}))
        (with-redefs [nido.core.replica/project (fn [& _] {:states {(client/ws-key :brian id) @st*}})]
          (is (= [{:ws-id id :label "Old one" :questions ["Go on?"]}]
                 (map #(select-keys % [:ws-id :label :questions]) (work/closed-with-asks :brian))))
          (let [[st2 _ r] (d/step @st* {:command :close-workstream :settle-only? true})]
            (is (nil? r))
            (reset! st* st2)
            (is (empty? (work/closed-with-asks :brian)) "settled, it is listed no more")))))))

(deftest restore-leaves-the-row-free-to-progress-past-triage
  ;; stage-projection honors a stored lifecycle stage as a manual override on any
  ;; open workstream, and :triage IS one — so reopening there stops the projection
  ;; deriving from the ticket status for the rest of the workstream's life. A
  ;; restored legacy/Slack row would pin at :triage forever: never :ready, never
  ;; promotable. :triaging is the create! default, deliberately absent from
  ;; lifecycle-stages, and still derives to :triage on a status-less ticket.
  (with-tmp
    (fn [_]
      (let [slack-id "slack-C1-3.3"
            w (workstream/create! :brian
                {:stage :triage
                 :external-refs [{:adapter :slack-message :id slack-id :title "t"}]})]
        (tickets/open! :brian slack-id {:title "t"})
        (work/dismiss! :brian (:id w))
        (work/restore! :brian (:id w))
        (is (= [:triage] (map :stage (work/list-workstreams :brian)))
            "restore still lands in the triage queue")
        (triaged! (:id w) slack-id true)
        (is (= [:ready] (map :stage (work/list-workstreams :brian)))
            "and triaging it afterwards reaches :ready — i.e. it is promotable again")))))

(deftest restore-is-a-no-op-without-a-workstream
  (with-tmp
    (fn [_]
      (is (= {:decision :no-workstream} (work/restore! :brian "nope"))))))


(deftest resolve-gate-dispatches-restore
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian
                {:stage :triage
                 :external-refs [{:adapter :notion :id "BR-78" :page-id "pg" :url "u"}]})]
        (tickets/open! :brian "BR-78" {:title "t"})
        (work/dismiss! :brian (:id w))
        (is (= {:decision :restored} (work/resolve-gate! :brian (:id w) :restore)))))))

;; ── The move a person owes ─────────────────────────────────────────────────
;; Rounds run as tasks and park nobody, so a move gated on a parked session would
;; be unreachable for most of what a person owes. What is owed is a fact about the
;; POSITION, and these pin that it is read from there.

(deftest awaiting-human-reads-a-human-position-and-nothing-else
  (is (= :accept-triage
         (work/awaiting-human {:next {:stage :accept-triage :mode :human}})))
  (is (= :answer-blocker
         (work/awaiting-human {:next {:stage :answer-blocker :mode :human}}))
      "every human stage answers — which one it is belongs to the caller")
  (is (nil? (work/awaiting-human {:next {:stage :decide-design :mode :mechanical}}))
      "a stage nido runs itself owes a person nothing")
  (is (nil? (work/awaiting-human {:next nil})) "a terminal position owes nothing")
  (is (nil? (work/awaiting-human nil))
      "and a row that carries no position at all must not throw — :done and
       :dismissed are never stamped with one"))

(deftest a-published-pr-is-landed-from-its-own-button
  (is (= [{:id :land :label "Land" :kind :mutation :style :primary :seq 37}]
         (work/gate-actions :shipping false nil {:report-format :pr-opened :seq 37 :awaiting :land
                                                 :landable? true}))
      "a landing owed is one button carrying the record it was owed over — not a bare question")
  (is (work/position-carrying-action? :land)
      "so the click comes back with the record it answers, and a stale page is refused")
  (is (not (some #{:land} (ask/kinds)))
      "and landing is no kind of question"))

(deftest reply-still-needs-an-agent-to-resume
  (is (= [:land]
         (mapv :id (work/gate-actions :shipping false nil
                                      {:report-format :pr-opened :seq 7 :awaiting :land :landable? true})))
      "Reply resumes a parked agent; beside a landing with none it could only fail")
  (is (= [:land :reply]
         (mapv :id (work/gate-actions :shipping true nil
                                      {:report-format :pr-opened :seq 7 :awaiting :land :landable? true})))
      "and when there is one, a note to it is still an answer"))

(deftest a-blocker-raised-over-a-design-decision-is-answered-not-approved
  (is (= [{:id :reply :label "Answer" :kind :resume :style :default :answers :ledger :seq 7}]
         (work/gate-actions :in-progress false nil
                            {:report-format :design-decision :seq 7 :awaiting :answer-blocker}))
      "the person's judgement reaches the next round as the blocker's answer, naming the record it answers"))

(defn- invalidated
  "A workstream whose cleared design a review round has just called invalid.
   Returns [ws-id baseline-seq design-seq verdict-seq]."
  []
  (let [[id b d _] (decided-design)
        add (fn [kind r] (if (= :design-decision kind) (workstream/append-entry! :brian id {:kind :design-decision} (pr-str r)) (workstream/append-entry! :brian id {:kind kind} (pr-str r)))
              (count (:entries (workstream/read-ws :brian id))))]
    (workstream/append-entry-at! :brian id (count (:entries (workstream/read-ws :brian id)))
                                 {:kind :design-cleared}
                                 (pr-str {:format :design-cleared :design {:seq d}}))
    (let [v (add :design-verdict
                 {:format :design-verdict :verdict :invalidated :round 2
                  :design-seq d :reason "a second path sums lines"
                  :invariants-broken [{:invariant "one summing path"
                                       :finding "the invoice renderer sums independently"}]
                  :needs "redesign the totalling seam"})]
      [id b d v])))

(deftest an-invalidated-design-goes-back-to-be-redesigned-with-nobody-asked
  (with-tmp
    (fn [_]
      (let [[id _ _ v] (invalidated)
            pos (pipeline/of :brian id)]
        (is (= :design-invalidated (:at pos)))
        (is (= {:stage :design :mode :authoring} (:next pos))
            "the redesign is nido's own move")
        (is (nil? (work/awaiting-human pos)) "so no person owes it anything")
        (is (empty? (work/gate-actions :in-progress false nil
                                       {:awaiting (work/awaiting-human pos) :seq v}))
            "and no gate offers a way to answer the verdict")))))

(deftest a-superseding-design-answers-the-verdict
  (with-tmp
    (fn [_]
      (let [[id _ d _] (invalidated)]
        (workstream/append-entry!
         :brian id {:kind :design}
         (pr-str {:format :design :envisioned true :intent {:seq 1} :summary "one totalling seam"
                  :scope ["m"] :serves {"m" [1]}
                  :argue [{:element "m" :part 1 :premises ["one-path"] :because "one path agrees"}]
                  :supersedes {:seq d :why "the renderer sums independently"}}))
        (let [pos (pipeline/of :brian id)]
          (is (= :designed (:at pos)) "the verdict is answered by the design that replaced it")
          (is (= :decide-design (:stage (:next pos))) "which its own round decides next"))))))

;; ── Phases ──────────────────────────────────────────────────────────────────

(def ^:private phase-baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "a" :bounded-by "b" :shape "s"
   :model {:elements [{:id "m" :sort :module :hides "h" :interface "i"}]
           :claims [{:id "c1" :about ["m"] :statement "st" :falsified-by "f" :evidence {:by :round}}]}
   :read ["src/a.clj"]})

(def ^:private phase-design
  {:format :design :strata [] :summary "s" :shape "sh"
   :model {:elements [{:id "m" :sort :module}]
           :claims [{:id "c" :about ["m"] :statement "st" :falsified-by "f" :evidence {:by :round}}]}
   :holds {"c" :on-completion}
   :standing {:relation :conforms} :intent {:seq 1}
   :baseline {:seq 2 :relation :within} :effort :S
   :phases [{:claim "both paths run" :habitable "h" :exit {:kind :soak :criterion "a quiet week"}
             :undo {:how :revert :by "r"}}
            {:claim "the old path is removed" :habitable "h"
             :exit {:kind :completion :criterion "nothing reads the old path"}
             :undo {:how :none :why "gone"}}]})

(defn- landed-between-phases!
  "A ref-less workstream on the two-phase design, standing and cleared by its
   round, its first phase landed."
  []
  (let [id   (:id (workstream/create! :brian {:external-refs []}))
        add! #(if (= :design-decision %1) (workstream/append-entry! :brian id {:kind :design-decision} (pr-str %2)) (workstream/append-entry! :brian id {:kind %1} (pr-str %2)))]
    (add! :intent {:format :intent :goal "g" :done-when ["d"]})
    (add! :baseline phase-baseline)
    (add! :baseline-review {:format :baseline-review :verdict :sufficient
                            :baseline-seq 2 :reason "ok"})
    (add! :design phase-design)
    (add! :design-decision {:format :design-decision :recommend :proceed :design-seq 4 :reason "r"
                            :checks [{:check :relation-honest :status :held :note "n"}]})
    (workstream/append-entry-at! :brian id 5 {:kind :design-cleared}
                                 (pr-str {:format :design-cleared :design {:seq 4}
                                          :premises {:baseline {:seq 2} :confirmed ["c1"]}}))
    (add! :merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq 4}})
    (workstream/close! :brian id :between-phases 4)
    id))

(defn- escalate-over!
  "Record a conductor escalation that parks nothing, over the move the workstream owes now."
  [id needs]
  (let [pos (pipeline/of :brian id)]
    (workstream/append-stamped! :brian id (cond-> {:format :conduct-decision :hand-back "m-1"
                                                   :position (:at pos) :by :conductor
                                                   :decision [:escalate {:needs needs}]}
                                            (:next pos) (assoc :next (:next pos))
                                            (:owes pos) (assoc :owes (:owes pos))))))

(deftest a-retracted-design-supplies-no-plan-and-opens-no-phase
  (with-tmp
    (fn [_]
      (let [id (landed-between-phases!)]
        (workstream/append-entry! :brian id {:kind :retraction}
                                  (pr-str {:format :retraction :retracts {:seq 4}
                                           :because "the design is not true of the code"
                                           :evidence ["src/a.clj:9"]}))
        (is (nil? (:phase (first (:awaiting-gate (work/grouped :brian #{}))))))
        (is (= :phase-refused
               (:decision (work/resolve-gate! :brian id :assert-gate "flat for a week"))))))))

(deftest a-between-phases-workstream-with-a-live-session-is-not-winding-down
  (with-tmp
    (fn [_]
      (let [id (landed-between-phases!)]
        (units/open-unit! :brian id "u-p1" {:session "p1"})
        (is (empty? (work/winding-down :brian #{"p1"})) "one band, not two")
        (is (= [id] (map :ws-id (:awaiting-gate (work/grouped :brian #{"p1"})))))))))

(deftest the-gate-is-asserted-with-evidence-and-carries-its-criterion
  (is (= [{:id :assert-gate :label "Assert gate" :kind :evidence :style :primary
           :criterion "a quiet week"}]
         (work/gate-actions :awaiting-gate false nil {:awaiting :assert-gate
                                                      :gate-criterion "a quiet week"}))))

(deftest asserting-the-gate-opens-the-next-phase
  (with-tmp
    (fn [_]
      (let [id (landed-between-phases!)]
        (is (= :phase-refused (:decision (work/resolve-gate! :brian id :assert-gate "  "))))
        (is (= {:decision :phase-opened :opened "the old path is removed" :phase 2 :of 2}
               (work/resolve-gate! :brian id :assert-gate "error rate flat for a week")))
        (is (empty? (:awaiting-gate (work/grouped :brian #{}))) "off the gate band, back to work")))))

(defn- core-closed-between-phases!
  "`landed-between-phases!`, closed in fake core `core` as its landing closes it."
  [core]
  (let [id (landed-between-phases!)]
    (fake-core/seed! core :brian id [{:command :open-unit :unit "u" :project "brian" :goal "g"}
                                     {:command :record-merge :unit "u"}
                                     {:command :close-workstream}])
    id))

(deftest a-phases-landing-leaves-its-gate-on-the-board
  ;; [awaiting-gate-on-the-board]: the landing closed the workstream in the core as well
  (with-tmp
    (fn [_]
      (fake-core/with-fake-core
        (fn [core]
          (let [id (core-closed-between-phases! core)]
            (is (= [id] (map :ws-id (:awaiting-gate (work/grouped :brian #{})))))
            ;; a move is owed the person only while the recipe runs, as it does under a phased landing
            (workstream/append-entry! :brian id {:kind :activated} (pr-str {:format :activated :by :person}))
            (let [g (first (filter #(= id (:ws-id %)) (work/gates :brian)))]
              (is (= :ask (:needs g)) "the gate is on Needs you")
              (is (= [:assert-gate] (map :id (:actions g)))))))))))

(deftest asserting-the-gate-reopens-the-workstream-in-the-core
  ;; [awaiting-gate-on-the-board-gate-reopens]
  (with-tmp
    (fn [_]
      (fake-core/with-fake-core
        (fn [core]
          (let [id (core-closed-between-phases! core)
                st #(get @(:states core) (str "brian/" id))]
            (is (= :phase-refused (:decision (work/resolve-gate! :brian id :assert-gate " "))))
            (is (:closed? (st)) "a refused assertion reopens nothing")
            (with-redefs [wcore/act! (fn [& _] {:error "no answer"})]
              (is (= :phase-refused (:decision (work/resolve-gate! :brian id :assert-gate "quiet for a week")))))
            (is (= :between-phases (:outcome (workstream/closure (workstream/read-ws :brian id))))
                "a core that did not reopen it leaves the gate owed")
            (is (= :phase-opened (:decision (work/resolve-gate! :brian id :assert-gate "quiet for a week"))))
            (is (not (:closed? (st))))
            (is (= 1 (count (:notices (st)))) "its conductor is told the phase opened")
            (is (empty? (:awaiting-gate (work/grouped :brian #{}))))
            (is (not= :done (:stage (first (filter #(= id (:ws-id %)) (work/list-workstreams :brian))))))))))))

(deftest a-lost-phase-opened-notice-is-posted-again
  ;; [awaiting-gate-on-the-board-gate-reopens]
  (doseq [lost [(fn [] {:error :timeout}) (fn [] (throw (ex-info "core away" {})))]]
    (with-tmp
      (fn [_]
        (fake-core/with-fake-core
          (fn [core]
            (let [id      (core-closed-between-phases! core)
                  notices #(:notices (get @(:states core) (str "brian/" id)))
                  act!    wcore/act!]
              (with-redefs [wcore/act! (fn [p w c & more]
                                         (if (= :post-notice (:command c)) (lost) (apply act! p w c more)))]
                (is (= :phase-opened (:decision (work/resolve-gate! :brian id :assert-gate "quiet for a week")))
                    "the gate stands, so the answer is that it opened")
                (work/renewal-wakes! :brian))
              (is (empty? (notices)))
              (work/renewal-wakes! :brian)
              (is (= #{(str "phase-opened/" (:seq (workstream/latest-entry :brian id :phase-gate)))}
                     (set (notices))))
              (with-redefs [wcore/act! (fn [& _] (throw (ex-info "asked again" {})))]
                (is (= "" (with-out-str (work/renewal-wakes! :brian))) "told once")))))))))

(deftest a-second-press-tells-of-the-phase-the-first-could-not
  ;; [awaiting-gate-on-the-board-gate-reopens]
  (with-tmp
    (fn [_]
      (fake-core/with-fake-core
        (fn [core]
          (let [id      (core-closed-between-phases! core)
                notices #(:notices (get @(:states core) (str "brian/" id)))
                gates   #(count (workstream/entries-of :brian id :phase-gate))
                press!  #(work/resolve-gate! :brian id :assert-gate "quiet for a week")
                act!    wcore/act!
                before  (gates)]
            (with-redefs [wcore/act! (fn [p w c & more]
                                       (if (= :post-notice (:command c))
                                         (throw (ex-info "core away" {}))
                                         (apply act! p w c more)))]
              (press!)
              (is (= :phase-refused (:decision (press!))) "a press that could tell nothing says so"))
            (is (empty? (notices)))
            (is (= :phase-opened (:decision (press!))))
            (is (= 1 (count (notices))))
            (is (= (inc before) (gates)) "the gate is asserted once, however often it is pressed")
            (is (= :phase-refused (:decision (press!))) "with the phase told, a press opens nothing")
            (is (= 1 (count (notices))))))))))

(deftest done-or-drop-at-the-gate-ends-the-plan
  ;; [awaiting-gate-on-the-board-done-ends-the-plan]
  (doseq [[action outcome] [[:done :done] [:drop :dropped]]
          core-closed?     [true false]]
    (with-tmp
      (fn [_]
        (fake-core/with-fake-core
          (fn [core]
            (let [id (if core-closed? (core-closed-between-phases! core) (landed-between-phases!))]
              (is (not= :core-refused (:decision (work/resolve-gate! :brian id action))))
              (is (= outcome (:outcome (workstream/closure (workstream/read-ws :brian id)))))
              (is (empty? (:awaiting-gate (work/grouped :brian #{}))))
              (is (empty? (filter #(= id (:ws-id %)) (work/gates :brian)))))))))))

(defn- asked-between-phases!
  "`landed-between-phases!`, closed in fake core `core` as its landing closes it while a turn still
   runs, which then asks the person."
  [core]
  (let [id   (landed-between-phases!)
        asks (drop 1 fake-core/asking)]
    (fake-core/seed! core :brian id
                     (concat [{:command :open-unit :unit "u" :project "brian" :goal "g"}
                              (first asks)
                              {:command :record-merge :unit "u"}
                              {:command :close-workstream :outcome :between-phases}]
                             (rest asks)))
    id))

(deftest done-or-drop-at-the-gate-withdraws-a-question-still-open
  ;; [awaiting-gate-on-the-board-done-ends-the-plan] [a-close-leaves-nothing-waiting-on-an-answer]
  (doseq [[action outcome] [[:done :done] [:drop :dropped]]]
    (with-tmp
      (fn [_]
        (fake-core/with-fake-core
          (fn [core]
            (let [id  (asked-between-phases! core)
                  st  #(get @(:states core) (str "brian/" id))
                  act! wcore/act!]
              (is (d/asks-the-person? (st)))
              (with-redefs [wcore/act! (fn [& _] {:error "no answer"})]
                (is (= :core-refused (:decision (work/resolve-gate! :brian id action)))))
              (is (= :between-phases (:outcome (workstream/closure (workstream/read-ws :brian id))))
                  "a core that did not settle it leaves the plan open")
              (with-redefs [wcore/act! act!]
                (is (= action ({:done :done :dropped :drop} (:decision (work/resolve-gate! :brian id action))))))
              (is (= outcome (:outcome (workstream/closure (workstream/read-ws :brian id)))))
              (is (= :withdrawn (get-in (st) [:operator-asks "a1" :status])))
              (is (= :cancelled (get-in (st) [:jobs "c1" :status])) "nothing waits on an answer nobody can give"))))))))

(deftest a-dismissal-between-phases-stops-the-turn-still-running
  ;; [dismiss-and-restore-agree-with-the-core]
  (with-tmp
    (fn [_]
      (let [id   (landed-between-phases!)
            cmd! (fn [k c] (is (:events (client/command! (client/ws-key :brian id) (str id "/" k) c))))
            job  #(get-in (core-state* id) [:jobs "k1" :status])]
        (cmd! "turn" {:command :start-job :job "k1" :unit nil :spec {:instructions "x"}})
        (cmd! "close" {:command :close-workstream :outcome :between-phases})
        (is (= :running (job)) "closed between phases, its turn runs on")
        (is (= {:decision :dismissed} (work/dismiss! :brian id)))
        (is (= :cancelled (job)))
        (is (= :dismissed (:outcome (workstream/closure (workstream/read-ws :brian id)))))))))

(deftest a-question-open-between-phases-outlives-the-gate
  ;; [a-question-between-phases-reaches-the-person]
  (with-tmp
    (fn [_]
      (fake-core/with-fake-core
        (fn [core]
          (let [id (asked-between-phases! core)
                st #(get @(:states core) (str "brian/" id))]
            (is (= :phase-opened (:decision (work/resolve-gate! :brian id :assert-gate "quiet for a week"))))
            (is (not (:closed? (st))))
            (is (= :open (get-in (st) [:operator-asks "a1" :status])))
            (is (d/asks-the-person? (st)))
            (is (= :answered (:decision (work/core-resolve! :brian id :reply {:text "Yes"}))))
            (is (not= :asked (get-in (st) [:jobs "c1" :status])) "its answer reaches the job that asked")))))))

(deftest the-gate-opens-the-next-phase-alike-after-a-carried-close-and-a-landing-s
  ;; [awaiting-gate-on-the-board-gate-reopens]
  (with-tmp
    (fn [_]
      (let [cmd!  (fn [id k c] (is (:events (client/command! (client/ws-key :brian id) (str id "/" k) c))))
            stand (fn [id] (let [st (core-state* id)]
                             [(boolean (:closed? st)) (:closed-as st) (count (:notices st))
                              (empty? (filter #(= :open (:status %)) (vals (:units st))))]))
            landed (landed-between-phases!)
            round  (landed-between-phases!)]
        (doseq [id [landed round]]
          (cmd! id "open" {:command :open-unit :unit "u" :project "brian" :goal "g"})
          (cmd! id "merge" {:command :record-merge :unit "u"})
          (cmd! id "close" {:command :close-workstream :outcome :between-phases}))
        (with-redefs [nido.coordinator.lane.start/start-ticket! (constantly nil)]
          (work/file-findings! :brian round {:items [{:summary "A" :severity :tweak}]}))
        (cmd! round "fix" {:command :open-unit :unit "fix" :project "brian" :goal "g"})
        (findings/resolve! :brian round ["f1"] "commit abc")
        (is (= [round] (work/carry-closes! :brian)))
        (is (= [true :between-phases 0 true] (stand landed) (stand round)))
        (doseq [id [landed round]]
          (is (= {:decision :phase-opened :opened "the old path is removed" :phase 2 :of 2}
                 (work/resolve-gate! :brian id :assert-gate "quiet for a week"))))
        (is (= [false nil 1 true] (stand landed) (stand round)) "reopened, its conductor told once")
        (is (= [] (work/carry-closes! :brian)) "and a phase under way is closed by nobody")
        (doseq [id [landed round]]
          (cmd! id "next" {:command :open-unit :unit "u2" :project "brian" :goal "g"}))))))

(deftest restore-refuses-a-workstream-between-phases
  (with-tmp
    (fn [_]
      (let [id (landed-between-phases!)]
        (is (= {:decision :between-phases} (work/restore! :brian id)))
        (is (= :between-phases (:outcome (workstream/closure (workstream/read-ws :brian id)))))))))

(deftest the-detail-carries-the-plan-phase-by-phase
  (with-tmp
    (fn [_]
      (let [id   (landed-between-phases!)
            plan (:plan (work/workstream :brian id))]
        (is (= {:current 1 :of 2 :waiting? true} (select-keys plan [:current :of :waiting?])))
        (is (= "a quiet week" (get-in plan [:owed-gate :criterion])))
        (is (= [:landed :ahead] (mapv :state (:phases plan))))
        (work/resolve-gate! :brian id :assert-gate "error rate flat for a week")
        (let [plan (:plan (work/workstream :brian id))]
          (is (= [:landed :current] (mapv :state (:phases plan))))
          (is (nil? (:owed-gate plan)))
          (is (= "error rate flat for a week" (get-in plan [:phases 1 :opened-by :evidence]))))))))

(deftest the-arc-draws-the-phase-underway
  (with-tmp
    (fn [_]
      (let [id (landed-between-phases!)]
        (workstream/append-entry! :brian id {:kind :implementation-completed}
                                  (pr-str {:format :implementation-completed :summary "p1" :artifacts []
                                           :design {:seq 4}}))
        (work/resolve-gate! :brian id :assert-gate "a quiet week, observed")
        (let [arc  (:arc (work/workstream :brian id))
              impl (first (filter #(= :implementation (:stage %)) (:stages arc)))]
          (is (zero? (:entries impl)) "phase 1's implementation is not phase 2's")
          (is (empty? (:excursions arc)) "nor are its landing or the gate"))))))

(defn- land-rung [id] (:land (:arc (work/workstream :brian id))))

(deftest the-land-rung-follows-a-landing-from-the-grant-to-the-merge
  (with-tmp
    (fn [_]
      (let [id    (:id (workstream/create! :brian {:external-refs [{:adapter :github :id "o/r#57"}]}))
            step! #(workstream/append-entry! :brian id {:kind :landing}
                                             (pr-str (merge {:format :landing :pr "o/r#57"} %)))]
        (is (= :ahead (:state (land-rung id))) "never granted: not reached")
        (is (= {:granted? false :steps []} (:trail (land-rung id))))
        (is (= work/arc-stages (mapv :stage (:stages (:arc (work/workstream :brian id)))))
            "the arc's stages stay the unit's: the rung is past them, never one of them")
        (with-redefs [work/core-of (fn [_ _] {:state {:grants #{:merge}}})]
          (is (= :current (:state (land-rung id))) "the person's grant makes the rung current")
          (step! {:step :submitted :via :queue})
          (step! {:step :queued :event-id "A1" :event-at "t1"})
          (step! {:step :ejected :event-id "R1" :event-at "t2" :reason "CI failed"})
          (step! {:step :queued :event-id "A2" :event-at "t3"})
          (let [{:keys [trail entries seqs]} (land-rung id)]
            (is (= 4 entries))
            (is (= 4 (count seqs)) "its records open like a stage's")
            (is (:granted? trail) "granted is read from the grant")
            (is (= [:submitted :queued :ejected :queued] (mapv :step (:steps trail)))
                "every step, the ejection kept after the re-queue")))
        (workstream/append-entry! :brian id {:kind :merged}
                                  (pr-str {:format :merged :pr "o/r#57" :url "u" :title "t"}))
        (let [{:keys [state trail]} (land-rung id)]
          (is (= :done state) "the merge is recorded: the rung is done")
          (is (not (:granted? trail)) "and the spent grant is no longer a step")
          (is (= [:landing :landing :landing :landing :merged] (mapv :format (:steps trail)))))))))

(deftest a-merge-nobody-landed-still-reads-done
  (with-tmp
    (fn [_]
      (let [id (:id (workstream/create! :brian {}))]
        (workstream/append-entry! :brian id {:kind :merged}
                                  (pr-str {:format :merged :pr "o/r#9" :url "u" :title "t"}))
        (is (= :done (:state (land-rung id))) "whoever merged it")))))

(deftest the-land-rung-carries-only-what-the-arc-says-past-its-stages
  (let [rung (fn [arc & {:keys [live? granted?] :or {granted? true}}]
               (#'work/land-rung {} [] arc {:at :land-granted} live? granted? {:reading {:state :off}}))
        bare {:stages [{:stage :implementation :state :done}]}]
    (is (= [:awaiting :ask] ((juxt :now :needs) (rung (assoc bare :past {:needs :ask}))))
        "the person awaited past the stages is awaited on the rung")
    (is (= :running (:now (rung bare :live? true))) "a live landing runs on the rung")
    (is (nil? (:now (rung {:stages [{:stage :implementation :state :current :now :running}]} :live? true)))
        "where a stage carries the mark, the rung carries none")
    (is (= {:source :merge :phase :queued}
           (:doing (rung (assoc bare :past {:doing {:source :merge :phase :queued}}))))
        "a merge underway rides on the rung in its own words")
    (let [r (rung (assoc bare :past {:needs :landing :doing {:source :merge :phase :queued}}) :granted? false)]
      (is (= :ahead (:state r)) "no grant: not reached")
      (is (not-any? r [:now :needs :doing]) "and a rung that is not current carries no mark"))))

(deftest a-phase-landed-between-phases-reads-the-land-rung-done
  (with-tmp
    (fn [_]
      (let [id (landed-between-phases!)
            d  (work/workstream :brian id)]
        (is (= :done (:state (land-rung id))))
        (is (= :awaiting-gate (get-in d [:position :at])))))))

(deftest an-unphased-detail-has-no-plan
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (is (nil? (:plan (work/workstream :brian (:id w)))))))))

(deftest the-stage-a-workstream-was-minted-at-places-nothing
  (with-tmp
    (fn [_]
      (let [w   (workstream/create! :brian {:external-refs []})
            row #(first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian)))]
        (is (= :intake (get-in (row) [:position :at])))
        (is (= :triage (:stage (row))) "the band is status's, not the stored stage")
        (is (= {:decision :advanced} (work/set-stage! :brian (:id w) :ready)))
        (is (= :ready (:stage (row))) "choosing the stored stage records the choice")))))

(deftest choosing-a-foreign-stored-stage-is-refused
  (with-tmp
    (fn [_]
      (let [w (workstream/create! :brian {:external-refs []})]
        (history/write! (assoc (workstream/read-ws :brian (:id w)) :stage :planning))
        (is (thrown-with-msg? Exception #"Unknown workstream stage"
                              (work/set-stage! :brian (:id w) :planning))
            "naming the stage already stored does not skip the vocabulary check")
        (is (empty? (workstream/entries-of :brian (:id w) :stage-set)) "and records no choice")))))

(deftest an-issue-arrival-recorded-after-a-stage-choice-leaves-the-choice-standing
  (with-tmp
    (fn [_]
      (let [w   (workstream/create! :brian {:external-refs []})
            row #(first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian)))]
        (workstream/advance-stage! :brian (:id w) :ready :person)
        (workstream/append-entry! :brian (:id w) {:kind :issue}
                                  (pr-str {:format :issue :id "brian#1"}))
        (is (= :ready (:stage (row)))
            "the backfill records an issue's arrival after the stage chosen for it")))))

(deftest a-queued-intake-stays-in-the-pen
  (with-tmp
    (fn [_]
      (let [w   (with-redefs [nido.notion.views/facet-properties (constantly nil)]
                  (work/enqueue-inbox! {:project :brian
                                          :trigger {:name :t :skill :triage-bug}
                                          :payload {:adapter :slack-message :id "slack-C-1.0"
                                                    :title "hi" :text "hi" :url "u"}}))
            row #(first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian)))]
        (is (= :incoming (:stage (row))) "queueing records the pen; status alone reads :intake")
        (workstream/advance-stage! :brian (:id w) :triaging)
        (is (= :triage (:stage (row))) "once let in, status places it")))))

(deftest every-arrival-is-born-running-the-recipe
  (with-tmp
    (fn [_]
      (with-redefs [nido.notion.views/facet-properties (constantly nil)]
        (let [penned (work/enqueue-inbox! {:project :brian :trigger {:name :t :skill :triage-bug}
                                           :payload {:adapter :slack-message :id "slack-C-2.0"
                                                     :title "hi" :text "hi" :url "u"}})
              fired  (work/ensure-workstream! :brian {:id "BR-77" :title "t"})
              bare   (work/ensure-workstream! :brian {:title "no ref"})
              minted (workstream/find-or-mint-by-ref! :brian "BR-78")]
          (doseq [w [penned fired bare minted]]
            (is (standing/activated? (workstream/read-ws :brian (:id w))) (str (:id w))))
          (is (= :intake (:at (pipeline/of :brian (:id fired))))
              "activation is a status entry: the arc still starts at the intent"))))))

;; The dismissal set the blocker aside; with its close unread the blocker would read as standing work,
;; and the person's choice would be left out while they are told the ticket started.
(deftest a-start-refuses-an-entry-it-cannot-read-and-names-it
  (with-tmp
    (fn [_]
      (let [id     (:id (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-80"}]}))
            _      (workstream/append-entry! :brian id {:kind :ticket} "already told")
            _      (workstream/append-entry! :brian id {:kind :blocker}
                                             (pr-str {:format :blocker :summary "Two ways are open."
                                                      :needs "Which one?" :after "It is built that way."}))
            _      (workstream/dismiss! :brian id)
            shut   (:seq (last (:entries (workstream/read-ws :brian id))))
            _      (workstream/restore! :brian id)
            real   client/entry-contents
            chosen #(map (juxt :stage :by) (workstream/entries-of :brian id :stage-set))
            start! #(with-redefs [notion-client/keychain-token (constantly nil)]
                      (#'work/start-ticket! :brian {:id "BR-80"}))]
        (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
        (is (= [:entry-unread shut]
               (with-redefs [client/entry-contents
                             (fn [k seqs] (if (some #{shut} seqs)
                                            {:error {:message "a blob the log names is not held"} :entries {}}
                                            (real k seqs)))]
                 (try (start!) (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq) (ex-data e)))))))
        (is (empty? (chosen)) "nothing is recorded")
        (start!)
        (is (= [[:in-progress :person]] (chosen)) "read again, the person's start is recorded")))))

;; The round's own reopen is the person's choice, which settles where the ticket stands: an older
;; dismissal the start does not weigh, lost, must not cut the filing off after the round is recorded.
(deftest findings-are-filed-whole-past-an-older-entry-nothing-weighs
  (with-tmp
    (fn [_]
      (let [id   (:id (workstream/create! :brian {:external-refs [{:adapter :notion :id "BR-81"}]}))
            _    (workstream/append-entry! :brian id {:kind :ticket} "already told")
            _    (workstream/dismiss! :brian id)
            shut (:seq (last (:entries (workstream/read-ws :brian id))))
            _    (workstream/restore! :brian id)
            _    (workstream/close! :brian id :done)
            text entry/text]
        (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
        (with-redefs [notion-client/keychain-token (constantly nil)
                      entry/text (fn [w n] (when-not (= shut n) (text w n)))]
          (is (= :started (get-in (work/file-findings! :brian id {:items [{:summary "broken" :severity :blocker}]})
                                  [:start :decision]))))
        (is (empty? (workstream/entries-of :brian id :stage-set))
            "the reopen is the choice, so the start records no second one")))))

;; [a-findings-round-reaches-the-conductor] The round is recorded before its ticket is started, and
;; cannot be filed again.
(deftest a-round-recorded-reaches-the-core-whatever-its-start-throws
  (with-tmp
    (fn [_]
      (let [round   {:items [{:summary "broken" :severity :blocker}]}
            shipped (fn [br]
                      (let [id (:id (workstream/create! :brian {:external-refs [{:adapter :notion :id br}] :activated? true}))]
                        (workstream/append-entry! :brian id {:kind :ticket} "already told")
                        (workstream/advance-stage! :brian id :ready :person)
                        (workstream/close! :brian id :done)
                        (client/command! (client/ws-key :brian id) (str id "/close") {:command :close-workstream})
                        (is (:closed? (core-state* id)))
                        id))
            rounds  #(count (workstream/entries-of :brian % :findings))]
        (testing "an older stage choice that cannot be read: the ticket is started, its unit opened"
          (let [id   (shipped "BR-82")
                lost (:seq (first (filter #(= :stage-set (:kind %)) (:entries (workstream/read-ws :brian id)))))
                text entry/text]
            (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
            (with-redefs [notion-client/keychain-token (constantly nil)
                          entry/text (fn [w n] (when-not (and (= id (:id w)) (= lost n)) (text w n)))]
              (is (= {:round 1 :start {:decision :started :ws-id id}}
                     (dissoc (work/file-findings! :brian id round) :seq))))
            (is (= 1 (rounds id)))
            (is (not (:closed? (core-state* id))))
            (is (some #(= :open (:status %)) (vals (:units (core-state* id)))))))
        (testing "a start that fails whatever is read: the conductor is told of the round, and why"
          (let [id (shipped "BR-83")]
            (with-redefs [nido.coordinator.lane.start/start-ticket! (fn [& _] (throw (ex-info "no start" {})))]
              (is (= {:decision :failed :error "no start"} (:start (work/file-findings! :brian id round)))))
            (is (= 1 (rounds id)))
            (is (not (:closed? (core-state* id))))
            (is (nido.core.buffer/wake-owed? (core-state* id) 3))))
        (testing "a filing refused before anything is recorded still throws"
          (let [id (:id (workstream/create! :brian {:external-refs []}))]
            (is (thrown-with-msg? Exception #"settled" (work/file-findings! :brian id round)))
            (is (zero? (rounds id)))))))))

(deftest a-pickup-whose-ticket-cannot-be-read-records-nothing
  (with-tmp
    (fn [_]
      (with-redefs [work/resolve-ref (fn [& _] {:id "BR-79" :page-id "PG79" :url "u" :title "t"})
                    nido.coordinator.lane.brief/ticket-brief (constantly {:unreadable "Notion answered 502"})]
        (is (= {:decision :unresolved :error :ticket-unreadable}
               (select-keys (work/pickup! :brian "BR-79" "tok") [:decision :error])))
        (is (nil? (workstream/find-by-ref-id :brian "BR-79")) "no workstream is minted for it")
        (is (nil? (nido.coordinator.record.tickets/read-meta :brian "BR-79")) "and no ticket record opened")))))

(deftest a-stage-choice-takes-a-ticket-back-from-a-notion-settlement
  (with-tmp
    (fn [_]
      (let [w   (workstream/create! :brian {:external-refs []})
            row #(first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian)))]
        (workstream/advance-stage! :brian (:id w) :ready :person)
        (workstream/append-entry! :brian (:id w) {:kind :notion-status}
          (pr-str {:format :notion-status :page-id "abc" :status "Done" :by :poller}))
        (is (= :done (:stage (row))))
        (work/set-stage! :brian (:id w) :ready)
        (is (= :ready (:stage (row))) "re-choosing the stored stage reverses the settlement")))))

(deftest a-shipment-carries-its-shipping-choice-out
  (with-tmp
    (fn [_]
      (let [w   (workstream/create! :brian {:external-refs []})
            row #(first (filter (comp #{(:id w)} :ws-id) (work/list-workstreams :brian)))]
        (workstream/advance-stage! :brian (:id w) :shipping)
        (workstream/append-entry! :brian (:id w) {:kind :ship-submitted :session "s" :run-id "r"}
          (pr-str {:format :ship-submitted :session "s"}))
        (is (= :shipping (:stage (row))) "the shipment it started does not supersede the choice")
        (workstream/append-entry! :brian (:id w) {:kind :note} "notion-sync: an account of it")
        (is (= :shipping (:stage (row))) "nor does a note")
        (workstream/append-entry! :brian (:id w) {:kind :blocker}
          (pr-str {:format :blocker :summary "s" :needs "n?" :options sample-options :after "The work resumes once you answer."}))
        (is (not= :shipping (:stage (row))) "work past the shipment still moves it on")))))

(deftest a-settled-row-skips-status
  (with-tmp
    (fn [_]
      (let [w    (workstream/create! :brian {:external-refs []})
            _    (workstream/close! :brian (:id w) :done)
            row  #(#'work/with-status :brian (wsv/workstream-row :brian (workstream/read-ws :brian (:id w))))]
        (is (nil? (:status (row))) "settled: nothing reads its status")))))

(deftest a-revive-is-owed-by-the-workstream-that-holds-the-session-whatever-its-runtime
  (with-tmp
    (fn [_]
      (let [ws   (:id (workstream/create! :brian {:external-refs []}))
            old  (:id (workstream/create! :brian {:external-refs []}))
            dead (fn [k n] {:boot-id "b" :instance-id (str "brian--" k) :project "brian" :worktree (str "/wt/" n)
                            :registered-at nil :runtime-key k :session n})
            owed (fn [& cs]
                   (with-redefs [nido.session.casualties/unsettled (constantly {:casualties (vec cs) :unreadable []})
                                 nido.session.lifecycle/session-coords (fn [n _] {:wt-path (str "/wt/" n)})]
                     (mapv :session (:casualties (work/owed-revivals)))))]
        (units/open-unit! :brian ws "feat" {:session "feat"})
        (workstream/close! :brian old :done)
        (is (= ["feat"] (owed (dead "feat" "feat"))) "registered under its own name")
        (is (= ["feat"] (owed (dead old "feat"))) "or on the runtime of a workstream closed since")
        (is (= ["feat"] (owed (dead "feat" "feat") (dead ws (str ws "--conductor")))) "once per workstream")
        (is (= [] (owed (dead "loose" "loose"))) "no workstream holds this one, by its key or its name")))))

(deftest a-revive-is-owed-to-a-workstream-a-person-works-in
  (with-tmp
    (fn [_]
      (let [mk      (fn [] (:id (workstream/create! :brian {:external-refs []})))
            person  (mk)
            run     (mk)
            closed  (mk)
            slice   (mk)
            several (mk)
            ;; the core's units and their sessions: a person's unit has no trigger, a Run's has one
            units   {person  [{:id "a-merged" :open? false} {:id person :open? true}
                              {:id "z-run" :open? true :trigger "t"}]
                     run     [{:id "u1" :open? true :trigger "review-analysis"}]
                     closed  [{:id "u1" :open? true}]
                     slice   [{:id "u1" :open? true}]
                     several [{:id "u1" :open? true} {:id "u2" :open? true}]}
            sessions {person  [{:name "old-one" :unit "a-merged"} {:name "fix-it" :unit person}
                               {:name "z-run-s" :unit "z-run"}]
                      run     [{:name "review-analysis-x" :unit "u1"}]
                      closed  [{:name "done-already" :unit "u1"}]
                      slice   [{:name "slice-g1" :unit "u1"}]
                      several [{:name "one" :unit "u1"} {:name "two" :unit "u2"}]}
            dead    (fn [id n] {:boot-id "b" :instance-id (str "brian--" id) :project "brian"
                                :worktree (str "/wt/" n) :registered-at nil :runtime-key id :session n})]
        (workstream/close! :brian closed :done)
        (with-redefs [nido.session.casualties/unsettled
                      (constantly {:casualties [(dead person (str person "--conductor"))
                                                (dead run (str run "--conductor"))
                                                (dead closed "done-already")
                                                (dead slice "slice-g1")
                                                (dead several (str several "--conductor"))
                                                (dead "not-a-ws" "legacy")]
                                   :unreadable []})
                      nido.coordinator.record.drain/slice?        (fn [w] (= slice (:id w)))
                      nido.coordinator.record.workstream/units    (fn [_ id] (get units id []))
                      nido.coordinator.record.workstream/sessions (fn [_ id] (get sessions id []))
                      nido.session.lifecycle/session-coords (fn [n _] {:wt-path (str "/wt/" n)})]
          (let [owed (:casualties (work/owed-revivals))]
            (is (= [[person "fix-it" "/wt/fix-it"]]
                   (map (juxt :runtime-key :session :worktree) owed))
                "the person's session comes back — its open activation unit's, not a merged unit's or a
                 Run's beside it, nor the conductor it was registered under; a Run's workstream, a
                 closed one, a drain's slice, one with two candidates and none to choose by, and one
                 naming no readable workstream are owed nothing"))
          (with-redefs [nido.coordinator.record.workstream/core-state (constantly {:closed? true})]
            (is (empty? (:casualties (work/owed-revivals)))
                "nor is one the core closed whose ledger does not say so yet"))
          (with-redefs [nido.session.lifecycle/session-coords (fn [& _] (throw (ex-info "no such project" {})))]
            (is (empty? (:casualties (work/owed-revivals)))
                "a session whose own worktree cannot be told is offered under no other's"))
          (with-redefs [nido.session.casualties/unsettled
                        (constantly {:casualties [(dead several "two")] :unreadable []})]
            (is (= ["two"] (map :session (:casualties (work/owed-revivals))))
                "of several, the one the runtime was registered under"))
          (let [unit    (assoc (dead person (str person "--conductor")) :registered-at "2026-12-01T00:00:00Z")
                mine    (assoc (dead person "fix-it") :registered-at "2026-12-01T00:00:00Z" :lost-at "mine")
                up      (atom #{})
                offered (fn [cs settled]
                          (with-redefs [nido.session.casualties/unsettled
                                        (constantly {:casualties cs :settled settled :unreadable []})
                                        work/live-session-names (fn [_ names] (into #{} (filter @up) names))]
                            (:casualties (work/owed-revivals))))]
            (testing "each session has a casualty of its own: the person's own is the one offered, once"
              (is (= [["fix-it" "mine"]] (map (juxt :session :lost-at) (offered [unit mine] {})))))
            (testing "another session's offers the person's while that one is down, to be settled as its"
              (is (= [["fix-it" ["brian" "fix-it"]]] (map (juxt :session :key) (offered [unit] {})))))
            (testing "never once the person's came back, or was revived or dismissed at that loss"
              (is (empty? (offered [unit] {["brian" "fix-it"] "2026-12-20T00:00:00Z"})))
              (is (= 1 (count (offered [unit] {["brian" "fix-it"] "2026-11-20T00:00:00Z"})))
                  "an older loss answered is not this one")
              (reset! up #{"fix-it"})
              (is (empty? (offered [unit] {}))))))))))

;; ── A Slack thread's verdict: one workstream per proposed ticket ─────────────

(defn- slack-thread-ws!
  "A thread workstream whose triage appended `verdict` (a :proposed-tickets)."
  [verdict]
  (let [ws (workstream/create! :brian {:external-refs [{:adapter :slack-message
                                                        :id "slack-C1-100.0" :title "thread"}]})]
    (tickets/open! :brian "slack-C1-100.0" {:title "thread"})
    (workstream/append-entry! :brian (:id ws) {:kind :proposed-tickets} (pr-str verdict))
    ws))

(defn- thread-verdict [& keys]
  {:format :proposed-tickets :title "thread" :source-url "https://slack/p100"
   :tickets (vec (for [k keys] {:key k :ticket (assoc product-proposal :title (str "Ticket " k))}))})

(defn- counting-create []
  (let [n (atom 4900)]
    (fn [_] (let [br (str "BR-" (swap! n inc))]
              {:id br :page-id (str "pg-" br) :url (str "https://notion/" br)}))))

(deftest conclude-thread-gives-each-ticket-a-workstream-and-closes-the-thread
  (with-tmp
    (fn [_]
      (let [ws (slack-thread-ws! (thread-verdict "a" "b"))
            r  (atom nil)
            c  (with-slack-stubs {:create (counting-create)}
                 #(reset! r (work/conclude! :brian (:id ws))))
            ta (workstream/find-by-ref :brian :slack-message "slack-C1-100.0~a")
            tb (workstream/find-by-ref :brian :slack-message "slack-C1-100.0~b")]
        (is (= :fanned-out (:decision @r)))
        (is (= [:filed :filed] (map :decision (:tickets @r))))
        (is (= 2 (count (:created c))) "one page per ticket")
        (is (and ta tb (not= (:id ta) (:id tb))))
        (is (= (:id ta) (:id (workstream/find-by-ref-id :brian "BR-4901")))
            "the page is a ref of its ticket's workstream, where its drive will land")
        (is (nil? (some #(= :notion (:adapter %)) (:external-refs (workstream/read-ws :brian (:id ws)))))
            "the thread workstream files nothing itself")
        (is (= ["100.0" "100.0"] (map :thread-ts (:posted c))) "both links go into the thread")
        (is (= :done (:outcome (workstream/closure (workstream/read-ws :brian (:id ws))))))
        (#'intake/settle-project! :brian)
        (is (= [false true true] (map #(work/core-open? :brian (:id %)) [ws ta tb]))
            "and is then closed in the core, its tickets' left open")
        (is (empty? (:started c)) "nothing is driven before a person accepts it")
        (is (tickets/held-by-gate? :brian "BR-4901"))))))

(deftest a-ticket-split-off-a-thread-waits-for-a-person-while-the-threads-triage-is-open
  (with-tmp
    (fn [_]
      (let [ws   (slack-thread-ws! (thread-verdict "a"))
            unit (units/fire! :brian (:id ws) :triage-slack-threads)
            seen (atom nil)]
        (with-redefs [triggers/load-for-project
                      (constantly [{:name :triage-slack-threads :skill :triage-slack
                                    :source {:type :slack-events :emoji "owl"}}])]
          (with-slack-stubs {:create (counting-create)
                             ;; The link is posted once the page is a ref of the ticket's workstream.
                             :post   (fn [_]
                                       (reset! seen {:thread-unit-open? (boolean (some #(and (= unit (:id %)) (:open? %))
                                                                                       (workstream/units :brian (:id ws))))
                                                     :thread (tickets/status :brian "slack-C1-100.0")
                                                     :status (tickets/status :brian "BR-4901")
                                                     :gate   (tickets/gate-decision :brian "BR-4901")})
                                       {:ok true})}
            #(is (= :fanned-out (:decision (work/conclude! :brian (:id ws)))))))
        (is (= {:thread-unit-open? true :thread :investigating
                :status :awaiting-input :gate :skip-active}
               @seen)
            "the thread is still being triaged; the ticket's analysis already waits for a person")))))

(deftest conclude-thread-re-run-completes-and-never-doubles
  (with-tmp
    (fn [_]
      (let [ws (slack-thread-ws! (thread-verdict "a" "b"))]
        ;; Filing fails definitely for both: the workstreams exist, nothing is filed.
        (with-slack-stubs {:create (constantly {:error :http :status 400})}
          #(work/conclude! :brian (:id ws)))
        (let [ids (set (map :id (keep #(workstream/find-by-ref :brian :slack-message %)
                                      ["slack-C1-100.0~a" "slack-C1-100.0~b"])))
              c   (with-slack-stubs {:create (counting-create)} #(work/conclude! :brian (:id ws)))]
          (is (= 2 (count ids)))
          (is (= 2 (count (:created c))) "the re-run files what the first could not")
          (is (= ids (set (map :id (keep #(workstream/find-by-ref :brian :slack-message %)
                                         ["slack-C1-100.0~a" "slack-C1-100.0~b"]))))
              "no second workstream for a key")
          (is (= 1 (count (workstream/entries-of :brian (first ids) :proposed-ticket)))
              "the ticket is appended once"))))))

(deftest a-ticket-that-cannot-be-brought-to-its-workstream-stops-none-beside-it
  (with-tmp
    (fn [_]
      (let [ws    (slack-thread-ws! (thread-verdict "a" "b"))
            of    #(workstream/find-by-ref :brian :slack-message (str "slack-C1-100.0~" %))
            every workstream/every-entry-of]
        (with-slack-stubs {:create (counting-create)}
          #(with-redefs [workstream/every-entry-of (fn [p id kind]
                                                     (if (= id (:id (of "a")))
                                                       (throw (ex-info "could not be read" {}))
                                                       (every p id kind)))]
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"on \[.a.\]" (work/conclude! :brian (:id ws))))))
        (is (= 1 (count (workstream/entries-of :brian (:id (of "b")) :proposed-ticket))))
        (is (nil? (workstream/closure (workstream/read-ws :brian (:id ws)))) "the thread still owes the first")
        (with-slack-stubs {:create (counting-create)} #(work/conclude! :brian (:id ws)))
        (is (= [1 1] (map #(count (workstream/entries-of :brian (:id (of %)) :proposed-ticket)) ["a" "b"])))
        (is (= :done (:outcome (workstream/closure (workstream/read-ws :brian (:id ws))))))))))

(deftest accepting-a-thread-one-of-whose-tickets-cannot-be-read-names-the-entry
  (with-tmp
    (fn [_]
      (let [ws     (slack-thread-ws! (thread-verdict "a" "b" "c"))
            of     #(:id (workstream/find-by-ref :brian :slack-message (str "slack-C1-100.0~" %)))
            _      (with-slack-stubs {:create (constantly {:error :http :status 400})}
                     #(work/conclude! :brian (:id ws)))
            n      (:seq (first (workstream/entries-of :brian (of "a") :proposed-ticket)))
            every  entry/every-of
            accept (fn [throws]
                     (let [r (atom nil)]
                       (with-slack-stubs {:create (counting-create)}
                         #(with-redefs [entry/every-of (fn [w kind]
                                                         (if-let [t (throws (:id w))] (throw t) (every w kind)))]
                            (reset! r (work/resolve-gate! :brian (:id ws) :apply {:seq 1}))))
                       @r))
            unread (ex-info (str "Entry " n " of " (of "a") ", a :proposed-ticket, could not be read")
                            {:reason :entry-unread})
            {:keys [decision because]} (accept {(of "a") unread (of "b") (ex-info "the disk is full" {})})]
        (is (= :core-refused decision))
        (is (str/includes? because (str "Entry " n " of " (of "a") ", a :proposed-ticket, could not be read")))
        (is (str/includes? because "the disk is full") "each one's own failure is said")
        (is (some? (wsv/notion-ref (workstream/read-ws :brian (of "c")))) "the one behind them is filed")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the disk is full"
                              (accept {(of "a") (ex-info "the disk is full" {})}))
            "a failure of any other kind is thrown, as ever")))))

(deftest accepting-one-ticket-leaves-its-sibling-gated
  (with-tmp
    (fn [_]
      (let [ws (slack-thread-ws! (thread-verdict "a" "b"))
            _  (with-slack-stubs {:create (counting-create)} #(work/conclude! :brian (:id ws)))
            ta (workstream/find-by-ref :brian :slack-message "slack-C1-100.0~a")
            c  (with-slack-stubs {} #(work/apply! :brian (:id ta)))]
        (is (= 1 (count (:started c))))
        (is (= :planning (tickets/status :brian "BR-4901")))
        (is (tickets/held-by-gate? :brian "BR-4902") "the sibling still waits for a person")))))

(deftest a-thread-doubt-is-posted-and-never-accepted
  (with-tmp
    (fn [_]
      (let [ws (slack-thread-ws! {:format :proposed-tickets :title "thread"
                                  :source-url "https://slack/p100" :doubt "Works as designed."})
            c  (with-slack-stubs {}
                 #(is (= {:decision :doubted} (work/conclude! :brian (:id ws)))))]
        (is (empty? (:created c)))
        (is (= "<@U08720YNAT1> Works as designed." (:text (first (:posted c)))))
        (is (nil? (workstream/closure (workstream/read-ws :brian (:id ws))))
            "a doubted thread stays at the gate for a Reply")
        (with-slack-stubs {}
          #(is (= {:decision :error :error :doubted} (work/apply! :brian (:id ws)))))
        (is (empty? (workstream/entries-of :brian (:id ws) :triage-accepted)))))))

(deftest a-single-proposal-on-a-thread-workstream-is-refused
  (with-tmp
    (fn [_]
      ;; A thread triage that wrote the single-ticket kind under the thread id.
      (let [ws (slack-proposal-ws! product-proposal)]
        ;; It came to exist for a thread: a fire of a :slack-events trigger opened its unit.
        (units/fire! :brian (:id ws) :triage-slack-threads)
        (let [c (with-redefs [triggers/load-for-project
                              (constantly [{:name :triage-slack-threads :skill :triage-slack
                                            :source {:type :slack-events :emoji "owl"}}])]
                  (with-slack-stubs {}
                  #(do (is (= {:decision :error :error :wrong-kind} (work/conclude! :brian (:id ws))))
                       (is (= {:decision :error :error :wrong-kind} (work/apply! :brian (:id ws)))))))]
          (is (empty? (:created c)) "nothing is filed onto the thread")
          (is (nil? (workstream/find-by-ref-id :brian "BR-4900")))
          (is (empty? (workstream/entries-of :brian (:id ws) :triage-accepted))))))))

;; ── A blocker that asks several questions ───────────────────────────────────

(def ^:private two-question-blocker
  {:format    :blocker
   :summary   "The design round stopped on two things only you can decide."
   :after     "The seat amends the design with your answers."
   :questions [{:id "q1" :question "Should the card ask the general question?"
                :options [{:label "General" :summary "Ask the general question." :grants [:intent]}
                          {:label "As written" :summary "Show the long question."}]}
               {:id "q2" :question "May alternatives show as their own questions?"}]})

(deftest a-blocker-asking-several-is-answered-together-and-never-by-reply
  (is (= [{:id :answer-questions :label "Send answers" :kind :mutation :style :primary :seq 5 :notes? true}]
         (work/gate-actions :in-progress true nil {:report-format :blocker :several? true :seq 5
                                                   :awaiting :answer-blocker}))
      "parked or not, a card's per-question answers are sent together — no whole-blocker Reply")
  (is (= [:answer-questions]
         (mapv :id (work/gate-actions :in-progress false nil
                                      {:report-format :blocker :several? true :seq 5 :awaiting :answer-blocker})))
      "nor the Answer offered with nobody parked")
  (is (not-any? #(= :answer-questions (:id %))
                (work/gate-actions :in-progress true nil {:report-format :blocker :options sample-options}))
      "a one-question blocker is answered as before")
  (is (work/position-carrying-action? :answer-questions))
  (is (work/asks-several? two-question-blocker))
  (is (not (work/asks-several? {:format :blocker :needs "One?" :summary "s" :after "a"}))))

(deftest land-is-offered-only-where-a-seat-can-act-on-it
  (is (= [] (work/gate-actions :shipping false nil {:report-format :pr-opened :seq 7 :awaiting :land}))
      "a workstream with nobody to land it — not activated, or a drain's slice — is offered no Land")
  (is (= [:reply] (mapv :id (work/gate-actions :shipping true nil {:report-format :pr-opened :seq 7
                                                                    :awaiting :land})))
      "though a parked agent can still be replied to")
  (is (= ["A" "B" "Answer"]
         (mapv :label (work/gate-actions :in-progress false nil
                                         {:report-format :blocker :seq 9 :awaiting :answer-blocker
                                          :options [{:label "Land it now" :grants [:merge]}
                                                    {:label "Hold"}]})))
      "a question offers no Land, even over an option an older one wrote to grant it"))


(deftest a-drain-s-keyed-close-and-notice-are-decided-again-once-the-core-state-moves
  (fake-core/with-fake-core
    (fn [core]
      (let [{:keys [close! notice!]} @#'work/drain-core]
        (fake-core/seed! core :brian "ws-d" [{:command :open-unit :unit "u" :project "brian" :goal "g"}])
        (is (= :units-not-landed (get-in (close! :brian "ws-d") [:refused :reason])))
        (is (= :units-not-landed (get-in (close! :brian "ws-d") [:refused :reason])) "the same state, the same answer")
        (fake-core/seed! core :brian "ws-d" [{:command :record-merge :unit "u"}])
        (is (contains? (close! :brian "ws-d") :events) "a close refused before the unit landed closes it after")
        (is (= :workstream-closed (get-in (notice! :brian "ws-d" "wake:census:9" "census") [:refused :reason])))
        (fake-core/seed! core :brian "ws-d" [{:command :reopen-workstream}])
        (is (contains? (notice! :brian "ws-d" "wake:census:9" "census") :events)
            "a notice refused while the drain was closed is posted once it is open")
        (is (= :notice-exists (get-in (notice! :brian "ws-d" "wake:census:9" "census") [:refused :reason]))
            "and once only")))))

(deftest a-drain-notice-the-core-already-holds-under-its-id-is-posted
  ;; The write key hashes the state the post changes, so a census-failed fire dispatched again
  ;; asked under a new key; the core refused :notice-exists, the throw left the envelope claimed,
  ;; and brian's intake retried it every pass from 2026-12-03 14:02.
  (let [{:keys [notice!]} @#'work/drain-core
        refusal (fn [n] (ex-info "The core refused post-notice on ws-d"
                                 {:ws-id "ws-d" :command :post-notice
                                  :outcome {:refused {:reason :notice-exists :notice n}}}))]
    (with-redefs [nido.coordinator.work.core/state (constantly {})
                  nido.coordinator.work.core/act! (fn [_ _ _ _] (throw (refusal "wake:ws-d/census-failed/13")))]
      (is (nil? (notice! :brian "ws-d" "wake:ws-d/census-failed/13" "census")) "its own id: already posted")
      (is (thrown? clojure.lang.ExceptionInfo (notice! :brian "ws-d" "wake:ws-d/census-failed/14" "census"))
          "another notice's id is still a refusal"))
    (with-redefs [nido.coordinator.work.core/state (constantly {})
                  nido.coordinator.work.core/act! (fn [_ _ _ _] (throw (ex-info "The core refused post-notice"
                                                                                {:outcome {:refused {:reason :workstream-closed}}})))]
      (is (thrown? clojure.lang.ExceptionInfo (notice! :brian "ws-d" "wake:x" "t")) "any other refusal is thrown as before"))))

;; ── a silent stall needs the person; their answer and their Wake reach the conductor ──────────


(deftest a-stall-is-on-needs-you-in-a-process-holding-no-rows
  ;; Done-when 2: an activated workstream the core holds, owed a move by an agent, with nothing
  ;; running, scheduled or owed and no pause, no open unit at all — it used to read :queued or
  ;; :idle and showed nowhere.
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects (constantly {"brian" {:directory "/tmp/brian"}})
                    work/held-ledger-gates (fn [_ _] [])]
        (let [w  (workstream/create! :brian {:external-refs [] :activated? true})
              id (:id w)]
          (record-triggers! :brian)
          (with-redefs [pipeline/of (constantly {:at :intent-owed :next {:stage :intent :mode :authoring}})]
            (let [row (first (filter #(= id (:ws-id %)) (work/list-workstreams :brian)))]
              (is (= :agent (pipeline/owed-by (:position row))) "an agent owes the move")
              (is (= {:owed-by :person :live false :stalled true :paused false :needs-you true
                      :needs :system-error}
                     (:status row))
                  "the row reads stalled, needing the person as a system error"))
            (let [{:keys [gates unavailable]} (work/read-gates)
                  g (first (filter #(= id (:ws-id %)) gates))]
              (is (empty? unavailable))
              (is (some? g) "it is on Needs you, read from the core and its records, not held rows")
              (is (= :system-error (:needs g)))
              (is (= [:wake] (map :id (:actions g))) "its one action is Wake, which takes no words")
              (is (= g (work/gate :brian id)) "the pane's card is the list's"))
            (testing "Wake puts the person's waking in the conductor's inbox"
              (is (= {:decision :woken} (work/resolve-gate! :brian id :wake)))
              (let [st (core-state* id)]
                (is (= [:woken] (map :kind (vals (:inbox st)))))
                (is (nido.core.buffer/wake-owed? st 3) "the conductor is owed a wake")
                (is (nido.core.buffer/person-input? st) "as by the person's input")))
            (testing "and it is no longer stalled: the core is owed a move"
              (is (not (some #(= id (:ws-id %)) (:gates (work/read-gates))))))))))))

(deftest a-held-stall-card-is-not-carded-once-the-stall-reading-drops-it
  ;; Woken, a stall stops being one at once; the rows this process holds still carry its card
  ;; until they refresh, and Needs you must not show it from them.
  (let [stall   {:ws-id "w-stall" :core-ask nil :status {:stalled true :needs-you true :needs :system-error}}
        landing {:ws-id "w-land" :core-ask nil :status {:needs-you true :needs :landing}}]
    (with-redefs [work/model (atom {:projects {"brian" {:gates [stall landing]}}})]
      (is (= [landing] (#'work/held-ledger-gates :brian #{}))
          "the held stall card is left to stall-gates, which no longer cards it"))))

(deftest nothing-the-core-is-not-the-mover-of-stalls
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects (constantly {"brian" {:directory "/tmp/brian"}})
                    work/held-ledger-gates (fn [_ _] [])]
        (let [w (workstream/create! :brian {:external-refs []})]
          (with-redefs [pipeline/of (constantly {:at :intent-owed :next {:stage :intent :mode :authoring}})]
            (is (not (get-in (first (work/list-workstreams :brian)) [:status :stalled]))
                "not activated, no open unit: nothing of it is the core's to move")
            (is (empty? (:gates (work/read-gates))))
            (is (some? w))))))))

(deftest a-drain-whose-slice-the-core-closed-waits-on-no-slice
  ;; Done and Drop close a slice in the core alone, recording no ledger closure; its row reads it
  ;; settled, so its drain is no longer waiting on it.
  (let [slice-closed-in-core? (atom false)]
    (with-redefs [nido.coordinator.record.workstream/read-ws    (fn [_ id] {:id id})
                  nido.coordinator.record.workstream/closure    (constantly nil)
                  nido.coordinator.record.drain/drain?          (fn [w] (= "d" (:id w)))
                  nido.coordinator.record.drain/slices          (constantly [{:ws-id "s"}])
                  work/core-of (fn [_ id] (when (= "s" id) {:state {:closed? @slice-closed-in-core?}}))]
      (is (true? (#'work/open-slice? :brian "d")) "an open slice is waited on")
      (reset! slice-closed-in-core? true)
      (is (false? (#'work/open-slice? :brian "d"))
          "a slice the core closed is no deliberate wait"))))

(deftest a-queued-arrival-waits-on-the-person-and-is-no-stall
  ;; enqueue-inbox! creates it activated at :incoming, its :intake position owing an agent move
  ;; and the core idle until the person promotes it: a deliberate wait, not a stall.
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects (constantly {"brian" {:directory "/tmp/brian"}})
                    nido.notion.views/facet-properties (constantly nil)
                    work/held-ledger-gates (fn [_ _] [])]
        (let [w   (work/enqueue-inbox! {:project :brian
                                        :trigger {:name :t :skill :triage-bug}
                                        :payload {:adapter :slack-message :id "slack-C-9.0"
                                                  :title "hi" :text "hi" :url "u"}})
              row (first (filter #(= (:id w) (:ws-id %)) (work/list-workstreams :brian)))]
          (is (= :incoming (:stage row)))
          (is (not (get-in row [:status :stalled])) "it waits on the person's Promote")
          (is (not (get-in row [:status :needs-you])) "and is no system error")
          (is (not (some #(= (:id w) (:ws-id %)) (:gates (work/read-gates))))
              "nor carded with Wake on Needs you"))))))

(deftest an-answered-blocker-with-no-live-session-runs-again-or-needs-you
  ;; The incident: a review's blocker answered with no session live recorded the answer on the
  ;; ledger, and nothing heard it — the workstream sat with nothing running and on no list.
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects (constantly {"brian" {:directory "/tmp/brian"}})
                    work/held-ledger-gates (fn [_ _] [])
                    work/live-session-names (constantly #{})]
        (doseq [[how answer!] [["a gate click" (fn [id n] (work/resolve-gate! :brian id :option-a n))]
                               ["the CLI verb" (fn [id _]
                                                 (with-redefs [tasks.nido-workstream/here (fn [_] [:brian id])]
                                                   (tasks.nido-workstream/blocker-answer* {:answer "Left"})))]]]
          (testing how
            (let [w  (workstream/create! :brian {:external-refs [] :activated? true})
                  id (:id w)
                  _  (workstream/append-entry! :brian id {:kind :blocker}
                                               (pr-str {:format :blocker :summary "stuck" :needs "Which way?"
                                                        :after "it resumes"
                                                        :options [{:label "Left" :summary "l"} {:label "Right" :summary "r"}]}))
                  n  (pipeline/owed-blocker :brian id)]
              (answer! id n)
              (let [st (core-state* id)
                    a  (:seq (last (workstream/entries-of :brian id :blocker-answered)))]
                (is (= [{:kind :blocker-answered :seq a}] (map #(dissoc % :id) (vals (:inbox st))))
                    "the answer is in the conductor's inbox, naming its entry")
                (is (nido.core.buffer/wake-owed? st 3) "so the conductor runs again")
                (is (= [:start-job] (map (comp :command :command) (nido.core.buffer/decisions
                                                                     {:spec-fn (constantly {:executor :fake :instructions "i"})
                                                                      :max-failures 3}
                                                                     (client/ws-key :brian id) st 1)))))
              (testing "and should its turn end moving nothing, the workstream is on Needs you"
                (let [k (client/ws-key :brian id)
                      t (str "conductor-" id)]
                  (is (:events (client/command! k (str t "/start") {:command :start-job :job t :unit nil
                                                                    :hears (vec (keys (:inbox (core-state* id))))
                                                                    :spec {:executor :fake :instructions "i"}})))
                  (is (:events (client/command! k (str t "/end") {:command :record-outcome :job t :attempt 1
                                                                  :outcome :completed})))
                  (with-redefs [pipeline/of (constantly {:at :implementing :next {:stage :implement :mode :authoring}})]
                    (let [g (first (filter #(= id (:ws-id %)) (:gates (work/read-gates))))]
                      (is (= :system-error (:needs g)) "a stall, carded as a system error")
                      (is (= [:wake] (map :id (:actions g)))))))))))))))

(deftest a-run-names-its-home-paths-as-whole-values-not-in-its-prose
  ;; A run queued before adopt or split moves it starts in another home: the status file, the
  ;; artifacts directory and any home path its payload names must reach its agent as that home's,
  ;; so they travel as whole values the store names home-relatively, never inside the text.
  (let [sent (atom nil)
        home (str (cstate/nido-root))]
    (with-redefs [nido.coordinator.work.core/request! (fn [req] (reset! sent req) {:admitted? true})
                  nido.coordinator.work.core/admitted? (constantly true)]
      (work/start-run! {:project :nido
                        :trigger {:name :recover :skill :recover-session :session-name-prefix "recover-"
                                  :payload "Failures: {{event/failures}}"}
                        :payload {:id "c-1" :failures {:home-relative "failures/f1.edn"}}}))
    (let [{:keys [instructions paths]} (get-in @sent [:command :spec])]
      (is (not (str/includes? instructions home)) "no path of this home inside the text")
      (is (str/includes? instructions "{{path/status}}"))
      (is (= (str home "/failures/f1.edn") (get paths "0")))
      (is (str/starts-with? (get paths "status") (str home "/")))
      (is (str/starts-with? (get paths "artifacts") (str home "/"))))))

(deftest a-repair-of-a-phoned-home-defect-requests-no-exclusive
  ;; [exclusive-not-capacity]: repairs run side by side; their landings take the merge lane.
  (let [limits #'nido.coordinator.work/trigger-limits]
    (is (nil? (:exclusive (limits :nido {:name :phonehome-defect :source {:type :phonehome} :skill :fix-nido-defect} {}))))
    (is (= ["recovery/jvm"]
           (:exclusive (limits :nido {:name :r :source {:type :session-failure} :skill :recover-session
                                      :exclusive ["recovery/{{event/cause}}"]} {:cause "jvm"})))
        "a trigger that declares one takes it")))

;; ── Two at once: an act on a workstream is carried out one at a time ─────────

(defn- both-at-once
  "The answers of `f` called twice at once, the second begun while the first is inside `slow` — a
   stub `f` reaches, which `f` is handed to call. The first is held there until the second has had
   time to run into whatever holds it."
  [f]
  (let [inside (promise)
        slow   (fn [] (when (deliver inside true) (Thread/sleep 400)))
        one    (future (f slow))
        _      (deref inside 5000 nil)
        two    (future (f slow))]
    [(deref one 20000 :timeout) (deref two 20000 :timeout)]))

(deftest two-accepts-at-once-write-to-notion-once
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (let [writes (atom 0) slow! (atom nil)]
            (with-redefs-fn (assoc (notion-write-redefs (atom nil) (atom nil))
                                   #'notion-client/update-page-properties!
                                   (fn [& _] (swap! writes inc) (@slow!) {:ok true}))
              (fn []
                (let [answers (both-at-once
                               (fn [slow]
                                 (reset! slow! slow)
                                 (:decision (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]}))))]
                  (is (= [:applied :triage-stale] answers)
                      "the second answers a question the first has settled")
                  (is (= 1 @writes))
                  (is (= 1 (count (workstream/entries-of :brian (:id w) :triage-accepted)))))))))))))

(deftest two-conclusions-at-once-file-one-page
  (with-tmp
    (fn [_]
      (let [ws      (slack-proposal-ws! product-proposal)
            slow!   (atom nil)
            answers (atom nil)
            c       (with-slack-stubs {:create (fn [_] (@slow!) {:id "BR-4900" :page-id "pg" :url "https://notion/pg"})}
                      (fn []
                        (reset! answers (both-at-once (fn [slow]
                                                        (reset! slow! slow)
                                                        (:decision (work/conclude! :brian (:id ws))))))))]
        (is (= 1 (count (:created c))))
        (is (= [:filed :already-filed] @answers) "the second finds the page the first filed")))))

(deftest two-fan-outs-at-once-mint-one-workstream-per-ticket
  (with-tmp
    (fn [_]
      (let [ws     (slack-thread-ws! (thread-verdict "a"))
            before (count (workstream/list-ids :brian))
            create workstream/create!
            slow!  (atom nil)]
        (with-slack-stubs {:create (counting-create)}
          #(with-redefs [workstream/create! (fn [& args] (@slow!) (apply create args))]
             (both-at-once (fn [slow] (reset! slow! slow) (work/conclude! :brian (:id ws))))))
        (is (= 1 (- (count (workstream/list-ids :brian)) before)))))))

(defn- again-on-a-lagging-copy
  "The answers of `f` called twice: once as another process would, then by one that follows a feed
   which has not delivered that call yet — its copy of the core, and what it knows itself to have
   written, still as they were before it — so what it holds answers it unless it asks the core."
  [f]
  ;; the whole project held, as a process following the feed holds it
  (workstream/find-by-ref :brian :none "none")
  (let [own    [@#'replica/copies @#'client/wrote-on]
        before (mapv deref own)
        one    (f)]
    (run! (fn [[a v]] (reset! a v)) (map vector own before))
    [one (with-redefs-fn {#'replica/live? (constantly true)} f)]))

(deftest an-accept-another-process-made-is-seen-by-a-lagging-copy
  (with-tmp
    (fn [_]
      (with-routed-ws :deep :jaap "Teacher" {:directions sample-directions}
        (fn [w]
          (let [writes (atom 0)
                accept #(:decision (work/resolve-gate! :brian (:id w) :apply {:seq 1 :answers ["A"]}))]
            (with-redefs-fn (assoc (notion-write-redefs (atom nil) (atom nil))
                                   #'notion-client/update-page-properties!
                                   (fn [& _] (swap! writes inc) {:ok true}))
              (fn []
                (is (= [:applied :triage-stale] (again-on-a-lagging-copy accept)))
                (is (= 1 @writes) "the verdict is not carried out a second time")))))))))

(deftest a-fan-out-on-a-lagging-copy-finds-the-ticket-workstream-already-minted
  (with-tmp
    (fn [_]
      (let [ws     (slack-thread-ws! (thread-verdict "a"))
            before (set (workstream/list-ids :brian))]
        (with-slack-stubs {:create (counting-create)}
          (fn [] (again-on-a-lagging-copy #(work/conclude! :brian (:id ws)))))
        (let [minted (remove before (workstream/list-ids :brian))]
          (is (= 1 (count minted)))
          (is (= 1 (count (workstream/entries-of :brian (first minted) :proposed-ticket)))))))))

(deftest a-choice-that-defers-its-size-writes-no-effort
  (let [sized {:format :triage-report :routing {:owner :jaap}
               :notion-writes {:effort :M :description-prepend "why it broke"}}
        props (fn [ds] (#'work/triage-notion-props (#'work/accepted-report sized ds) []))]
    (is (not (contains? (props [{:effort :squirrel}]) "Effort"))
        "every chosen fix left the size open, so the report's own is not written beside the note saying so")
    (is (= {:select {:name "M"}} (get (props nil) "Effort")) "with none chosen, the report's own is")))

(deftest a-drains-escalated-misfit-is-on-needs-you-until-it-is-answered
  ;; [drains-page-and-one-inbox-row-inbox]: nobody activates a drain, and its escalation asks the person
  (with-tmp
    (fn [_]
      (with-redefs [nido.platform.project/list-projects (constantly {"brian" {:directory "/tmp/brian"}})]
        (let [d    (nido.test.drain-claim/claimed! :brian (rdrain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
              v    (rdrain/approve-recipe! :brian d (rdrain/propose-recipe! :brian d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders [] :counter {:command "c"}}}))
              c    (rdrain/record-census! :brian d {:recipe v :remaining 1 :due ["g@a"]})
              s    (rdrain/start-slice! :brian d (rdrain/plan-slice! :brian d {:instances ["g@a"] :rests-on [] :census c}) :nido)
              m    (rdrain/record-misfit! :brian d {:slice s :instance "g@a" :note "job shape"})
              card (fn [] (first (filter #(= d (:ws-id %)) (work/gates :brian))))]
          (is (nil? (card)) "an open misfit is its coordinator's")
          (rdrain/answer-misfit! :brian d m {:as :escalated :asks "Should the job shape be in the claim?"})
          (is (= [:ask :answer-blocker :blocker]
                 ((juxt :needs :owes (comp :format :report)) (card))))
          (try (work/hold! {:sweep? false})
               (work/grouped :brian)
               (is (some #(= d (:ws-id %)) (:gates (work/read-gates))) "the list every page counts")
               (finally (work/release!)))
          (is (true? (:needs-you (first (filter #(= d (:ws-id %)) (work/list-workstreams :brian))))))
          (testing "paused, it waits on the person's own word"
            (let [f {:position {:at :blocked :next {:mode :human}} :owed-by :person :activated? false :drain? true :paused true}]
              (is (not (:needs-you (nido.coordinator.reading.activity/of
                                    (#'work/observation :brian d nil false :drained f)))))
              (is (:needs-you (nido.coordinator.reading.activity/of
                               (#'work/observation :brian d nil false :drained (assoc f :paused false)))))
              (is (not (:needs-you (nido.coordinator.reading.activity/of
                                    (#'work/observation :brian d nil false :active (assoc f :paused false :drain? false)))))
                  "and an unactivated workstream that is no drain owes as it did")))
          (is (= :answered-unresumed (:decision (work/resolve-gate! :brian d :reply {:seq (:seq (:report (card))) :text "Yes, in the claim."}))))
          (is (nil? (card)) "answered"))))))
