(ns nido.coordinator.lane.github-issue-intake-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]
   [nido.coordinator.lane.github-issue-intake :as intake]
   [nido.test.units :as units]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work.core :as wcore]
   [nido.github.client :as gh]))

(def ^:private !listed (atom nil))

(def ^:private core
  "The core's reading of whether a workstream is open, as the intake host hands it."
  {:open? (fn [project id] (not (:closed? (wcore/state project id))))})

(defn- poll-and-reconcile!
  "What the :github adapter and the intake host do with a listing: an issue newly listed is an
   issue-assigned event, one no longer listed an issue-unassigned one, each handed to the Lane."
  [project {:keys [repo]}]
  (let [now   (into {} (map (juxt :number identity)) (:issues (gh/list-assigned-issues repo "@me")))
        prior (or @!listed {})]
    (doseq [[n i] now :when (not (contains? prior n))]
      (intake/on-assignment! project (assoc i :kind "issue-assigned" :repo repo) core))
    (doseq [[n i] prior :when (not (contains? now n))]
      (intake/on-assignment! project (assoc i :kind "issue-unassigned" :repo repo) core))
    (reset! !listed now)))

(defn- with-tmp [f]
  (reset! !listed nil)
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (cstate/ensure-dirs!) (f tmp))
         (finally (fs/delete-tree tmp)))))

(def ^:private cfg {:repo "o/r" :issues {:assignee "@me"}})

(defn- issue-ids [project]
  (->> (ws/list-ids project) (map #(ws/read-ws project %))
       (keep (fn [w] (some #(when (= :github-issue (:adapter %)) (:id %)) (:external-refs w))))
       set))

(deftest cold-start-creates-a-ready-workstream-per-assigned-issue
  (with-tmp
    (fn [_]
      (with-redefs [gh/list-assigned-issues
                    (fn [_ _] {:status :ok :issues [{:number 1 :url "u1" :title "a"}
                                                    {:number 2 :url "u2" :title "b"}]})]
        (poll-and-reconcile! :brian cfg)
        (is (= #{"o/r#1" "o/r#2"} (issue-ids :brian)))
        (let [w (ws/find-by-ref :brian :github-issue "o/r#1")]
          (is (nil? (ws/newest-choice w))
              "nothing chosen: an issue waits in Ready by how it arrived, which its :issue entry says")
          (is (some #(= :issue (:kind %)) (:entries w)))
          (is (= "a" (some #(when (= :github-issue (:adapter %)) (:title %)) (:external-refs w)))))))))

(deftest re-poll-is-idempotent
  (with-tmp
    (fn [_]
      (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues [{:number 1 :url "u1" :title "t1"}]})]
        (poll-and-reconcile! :brian cfg)
        (poll-and-reconcile! :brian cfg)
        (is (= 1 (count (ws/list-ids :brian))))))))

(deftest a-re-poll-completes-an-interrupted-issue-entry
  (with-tmp
    (fn [_]
      (let [kinds #(->> (ws/find-by-ref :brian :github-issue "o/r#1") :entries
                        (filter (comp #{:issue} :kind)) count)]
        (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues [{:number 1 :url "u1" :title "t1"}]})]
          (with-redefs [ws/append-entry! (fn [& _] (throw (ex-info "died after the mint" {})))]
            (try (poll-and-reconcile! :brian cfg) (catch Exception _)))
          (is (= 1 (count (ws/list-ids :brian))))
          (is (= 0 (kinds)) "the mint landed, its entry did not")
          (poll-and-reconcile! :brian cfg)
          (is (= 1 (kinds)) "the next poll completes it")
          (poll-and-reconcile! :brian cfg)
          (is (= 1 (kinds)) "and only once"))))))

(deftest unassigned-unpromoted-issue-is-dropped
  (with-tmp
    (fn [_]
      (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues [{:number 1 :url "u1" :title "t1"}]})]
        (poll-and-reconcile! :brian cfg))
      (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues []})]
        (poll-and-reconcile! :brian cfg))
      (is (empty? (ws/list-ids :brian))))))

(deftest unassigned-promoted-issue-is-kept
  (with-tmp
    (fn [_]
      (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues [{:number 1 :url "u1" :title "t1"}]})]
        (poll-and-reconcile! :brian cfg))
      (let [ws-id (:id (ws/find-by-ref :brian :github-issue "o/r#1"))]
        (ws/advance-stage! :brian ws-id :in-progress)
        (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues []})]
          (poll-and-reconcile! :brian cfg))
        (is (some? (ws/read-ws :brian ws-id)) "promoted ⇒ left alone")))))

(deftest unpromoted-considers-sessions-not-just-stage
  (with-tmp
    (fn [_]
      (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues [{:number 1 :url "u1" :title "t1"}]})]
        (poll-and-reconcile! :brian cfg))
      (let [ws-id (:id (ws/find-by-ref :brian :github-issue "o/r#1"))]
        ;; still :ready but now has a unit's session ⇒ promoted ⇒ must be kept on unassign
        (units/open-unit! :brian ws-id "impl-1" {:session "impl-1"})
        (with-redefs [gh/list-assigned-issues (fn [_ _] {:status :ok :issues []})]
          (poll-and-reconcile! :brian cfg))
        (is (some? (ws/read-ws :brian ws-id)) ":ready + has-session ⇒ kept")))))

(deftest an-unassignment-at-its-assignments-update-time-is-the-later
  ;; [lane-settles-by-version]: a departed issue carries the update time its last complete listing
  ;; reported — its assignment's own — and at an equal version an unassignment is the later.
  (with-tmp
    (fn [_]
      (let [t  "2026-11-27T10:00:00Z"
            ev {:repo "o/r" :number 1 :issue "o/r#1" :url "u1" :title "t1" :updated-at t}]
        (intake/on-assignment! :brian (assoc ev :kind "issue-assigned" :event-id "a@t") core)
        (is (= #{"o/r#1"} (issue-ids :brian)))
        (intake/on-assignment! :brian (assoc ev :kind "issue-unassigned" :event-id "u@t") core)
        (is (empty? (ws/list-ids :brian)) "the departure at the same time is applied")
        (intake/on-assignment! :brian (assoc ev :kind "issue-assigned" :event-id "a@t") core)
        (is (empty? (ws/list-ids :brian)) "a replayed assignment of that time changes nothing")))))

(deftest an-issue-the-core-alone-holds-closed-is-kept-when-it-is-unassigned
  (with-tmp
    (fn [_]
      (let [ev {:repo "o/r" :number 1 :issue "o/r#1" :url "u1" :title "a"}]
        (intake/on-assignment! :brian (assoc ev :kind "issue-assigned" :event-id "a" :updated-at "2026-01-01T00:00:00Z") core)
        (let [id (:id (ws/find-by-ref :brian :github-issue "o/r#1"))]
          (intake/on-assignment! :brian (assoc ev :kind "issue-unassigned" :event-id "u" :updated-at "2026-01-02T00:00:00Z")
                                 {:open? (constantly false)})
          (is (nil? (ws/closure (ws/read-ws :brian id))) "the ledger holds no close")
          (is (some? (ws/find-by-ref :brian :github-issue "o/r#1")) "the closed workstream is not deleted"))))))

(deftest an-issue-dismissed-on-its-ledger-is-kept-when-it-is-unassigned
  (with-tmp
    (fn [_]
      (let [ev {:repo "o/r" :number 1 :issue "o/r#1" :url "u1" :title "a"}]
        (intake/on-assignment! :brian (assoc ev :kind "issue-assigned" :event-id "a" :updated-at "2026-01-01T00:00:00Z") core)
        (let [id (:id (ws/find-by-ref :brian :github-issue "o/r#1"))]
          (ws/close! :brian id :dismissed nil :person)
          (intake/on-assignment! :brian (assoc ev :kind "issue-unassigned" :event-id "u" :updated-at "2026-01-02T00:00:00Z")
                                 {:open? (constantly true)})
          (is (some? (ws/find-by-ref :brian :github-issue "o/r#1")) "the dismissal stands"))))))
