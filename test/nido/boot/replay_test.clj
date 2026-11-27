(ns nido.boot.replay-test
  "A Lane consumer applies one event once, whatever happened to the dispatch before: an envelope
   dispatched again — after a dispatch that threw part-way, or one whose writes committed and whose
   applied mark did not — completes what the first left undone and commits nothing twice
   ([applied-once-per-identity], [lane-replay-tested])."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work :as work]
   [nido.core.client :as client]
   [nido.github.config :as gh-config]
   [nido.notion.client :as notion]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]))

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

(defn- kinds [ws-id kind] (count (ws/entries-of :brian ws-id kind)))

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
          (is (= 1 (kinds id :closed)) "the ledger close committed before the throw")
          (intake/dispatch! merged-pr {})
          (is (= 1 (kinds id :closed)) "no second close")
          (is (= 1 (kinds id :merged)) "no second :merged")
          (is (:closed? (core-state c id)) "the core is told the merge by the later dispatch")
          (is (= 1 @nudges) "the ticket nudged once"))))))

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
                      (fn [k key command]
                        (if (and (= :append-entry (:command command)) (= :issue (get-in command [:row :kind]))
                                 (zero? @refused))
                          ;; the core refuses it, and records the refusal under its key
                          (do (swap! refused inc) (real k key (assoc command :after 999)))
                          (real k key command)))]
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
