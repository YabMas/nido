(ns nido.session.lifecycle-shared-runtime-test
  "Two sessions of one workstream are two containers on one runtime, which is one Session in the
   core. A down of that Session ends the chat of every session on it, so it is committed only as
   the last of them stops."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.session.container :as csession]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]
   [nido.test.lifecycle :refer [with-session]]))

(def ^:private on-ws {:project "brian" :runtime-key "ws-1"})

(defn- with-two
  "Call `(f {:keys [running wt rec]})` with sessions `feat` and `other` up on runtime `brian--ws-1`,
   a container each. `running` holds the containers the runtime says run, and `(wt name)` answers a
   session's worktree."
  [f]
  (let [running (atom #{})
        n       #(str "c-" (:session %))]
    (with-session {:up (fn [ctx] (swap! running conj (n ctx)) {:container (n ctx)})}
      (fn [feat rec]
        (let [wt #(str (fs/path (fs/parent feat) %))]
          (fs/create-dirs (wt "other"))
          (with-redefs [lifecycle/worktree-path (fn [_ _ s] (wt s))
                        lifecycle/worktrees-dir (fn [& _] (str (fs/parent feat)))
                        csession/runs?          (fn [_ _ c] (contains? @running c))
                        csession/down!          (fn [_ ctx]
                                                  (Thread/sleep 100)
                                                  (swap! running disj (n ctx))
                                                  (swap! (:down rec) conj (:session ctx))
                                                  {:container (n ctx) :did :stopped})]
            (doseq [s ["feat" "other"]] (lifecycle/up! s (assoc on-ws :wait true)))
            (is (= #{"brian--ws-1"} (into #{} (map :instance-id) (vals (state/read-registry))))
                "both are on one runtime")
            (f {:running running :wt wt :rec rec})))))))

(defn- instances [rec] (mapv second @(:downs rec)))

(deftest only-the-last-session-stopped-commits-the-runtimes-down
  (with-two
    (fn [{:keys [rec]}]
      (lifecycle/down! "feat" {:project "brian"})
      (is (= ["feat"] @(:down rec)) "its container stops")
      (is (= [] (instances rec)) "and no down ends the chat of the session still up")
      (lifecycle/down! "other" {:project "brian"})
      (is (= ["brian--ws-1"] (instances rec)) "the last one commits it"))))

(deftest a-restart-or-a-reset-beside-another-session-commits-no-down
  (doseq [verb [lifecycle/restart! lifecycle/reset!]]
    (with-two
      (fn [{:keys [rec]}]
        (verb "feat" on-ws)
        (is (= ["feat"] @(:down rec)))
        (is (= [] (instances rec)))))))

(deftest a-restart-or-a-reset-comes-back-on-the-runtime-it-was-on
  (doseq [verb [lifecycle/restart! lifecycle/reset!]]
    (with-two
      (fn [{:keys [wt]}]
        (verb "feat" {:project "brian"})
        (is (= "brian--ws-1" (:instance-id (get (state/read-registry) (wt "feat"))))
            "though the caller names no runtime, as a reset of a person's own session does not")))))

(deftest a-stop-is-of-the-runtime-its-session-is-on-whatever-its-caller-names
  ;; The workstream that holds a session may have changed since it came up.
  (let [elsewhere {:project "brian" :runtime-key "ws-new"}
        gone      #(with-redefs [nido.session.lifecycle/keep-uncommitted-work! (constantly nil)
                                 nido.session.lifecycle/remove-worktree!       (fn [ctx & _] (fs/delete-tree (:wt-path ctx)))]
                     (lifecycle/destroy! %1 %2))]
    (doseq [verb [lifecycle/down! lifecycle/restart! lifecycle/reset! gone]]
      (with-two
        (fn [{:keys [rec wt]}]
          (verb "feat" elsewhere)
          (is (= [] (instances rec)) "the other session on it is seen")
          (when-let [e (get (state/read-registry) (wt "feat"))]
            (is (= ["brian--ws-1" "ws-1"] ((juxt :instance-id :runtime-key) e)) "and it comes back there"))
          (when (get (state/read-registry) (wt "feat")) (lifecycle/down! "feat" elsewhere))
          (is (= [] (instances rec)))
          (verb "other" elsewhere)
          (is (= ["brian--ws-1"] (instances rec)) "and the down committed is its own"))))))

(deftest what-removes-is-refused-only-where-a-down-is-owed
  (with-two
    (fn [{:keys [rec wt]}]
      (with-redefs [service-job/commit-down! (fn [& _] {:answer :unreachable :cause "no core"})
                    nido.session.lifecycle/keep-uncommitted-work! (constantly nil)
                    nido.session.lifecycle/remove-worktree!       (fn [ctx & _] (fs/delete-tree (:wt-path ctx)))]
        (lifecycle/destroy! "feat" {:project "brian"})
        (is (= ["feat"] @(:down rec)) "another session is up, so none is owed and the destroy goes on")
        (is (not (fs/exists? (wt "feat"))))
        (is (= :down-not-committed
               (try (lifecycle/destroy! "other" {:project "brian"}) nil
                    (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))
            "the last one owes it")
        (is (= ["feat"] @(:down rec)))
        (is (fs/exists? (wt "other")))))))

(deftest two-sessions-stopped-at-once-leave-one-down
  (dotimes [_ 3]
    (with-two
      (fn [{:keys [rec]}]
        (let [a (future (lifecycle/down! "feat" {:project "brian"}))
              b (future (lifecycle/down! "other" {:project "brian"}))]
          @a @b
          (is (= #{"feat" "other"} (set @(:down rec))))
          (is (= ["brian--ws-1"] (instances rec)) "neither counts on the other to commit it"))))))

(deftest a-stop-that-failed-or-was-cut-off-loses-no-down
  (testing "one that failed leaves its session up, which still owes the down"
    (with-two
      (fn [{:keys [rec]}]
        (let [stop! csession/down!]
          (with-redefs [csession/down! (fn [& _] (throw (ex-info "the runtime refused" {})))]
            (is (thrown? Exception (lifecycle/down! "feat" {:project "brian"}))))
          (with-redefs [csession/down! stop!]
            (lifecycle/down! "other" {:project "brian"})
            (is (= [] (instances rec)) "it is up still")
            (lifecycle/down! "feat" {:project "brian"})
            (is (= ["brian--ws-1"] (instances rec))))))))
  (testing "one cut off after its container stopped leaves its entry, which is no session up"
    (with-two
      (fn [{:keys [rec running wt]}]
        (swap! running disj "c-feat")
        (is (contains? (state/read-registry) (wt "feat")))
        (lifecycle/down! "other" {:project "brian"})
        (is (= ["brian--ws-1"] (instances rec)))))))

(deftest a-session-still-coming-up-or-one-nobody-can-ask-about
  (testing "a bring-up that has not ended is no session up"
    (with-two
      (fn [{:keys [rec wt]}]
        (state/upsert-registry! (wt "feat") {:instance-id "brian--ws-1" :project-name "brian"
                                             :session-name "feat" :boot-verb "v1"})
        (lifecycle/down! "other" {:project "brian"})
        (is (= ["brian--ws-1"] (instances rec))))))
  (testing "where the runtime does not answer, its heartbeat says whether it is"
    (doseq [[alive? downs] [[true []] [false ["brian--ws-1"]]]]
      (with-two
        (fn [{:keys [rec]}]
          (with-redefs [csession/runs?         (constantly nil)
                        state/container-alive? (constantly alive?)]
            (lifecycle/down! "other" {:project "brian"})
            (is (= downs (instances rec)))))))))

(deftest a-stop-ends-the-dashboard-chats-of-its-own-session-alone
  (with-two
    (fn [_]
      (let [ended (atom [])]
        (with-redefs [csession/end-chats! (fn [_ ctx] (swap! ended conj (str (:project ctx) "/" (:session ctx))) {:gone 0})]
          (lifecycle/down! "feat" {:project "brian"})
          (is (= ["brian/feat"] @ended) "named by its session, never by the runtime both are on"))))))
