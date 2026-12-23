(ns nido.session.moving-chat-test
  "A session's running chat outlives its runtime being left or restarted
   [runtime-per-workstream] [runtime-per-workstream-union-restart], unless its database changes:
   the session engine over fake services, the job port over an in-process core, and the reaper's own
   pass over that core's states. No process, daemon or session of the machine is touched."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.jobs :as jobs]
   [nido.core.client :as client]
   [nido.core.domain :as d]
   [nido.core.reconcile :as reconcile]
   [nido.metrology.sample :as sample]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch :as launch]
   [nido.platform.process :as proc]
   [nido.session.engine :as engine]
   [nido.session.engine-test]
   [nido.session.launcher :as launcher]
   [nido.session.service :as service]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]))

(def ^:private with-runtime-home @#'nido.session.engine-test/with-runtime-home)

(defn- pg [mode] {:type :postgresql :name :pg :mode mode})
(def ^:private repl {:type :process :name :repl})

(defn- run-in
  "Run `f` with session `a` up on runtime p--ws-1, which gives it a `:mode` database, over services
   that only record their stops. `f` gets a map of what it drives the test with."
  [mode f]
  (with-runtime-home
    (fn [wt-a wt-b]
      (with-redefs [core/nido-root              (constantly (core/nido-home))
                    engine/load-session-edn     (constantly {:services [(pg mode) repl]})
                    engine/read-session-edn     (constantly {:services [(pg mode) repl]})]
        (let [running (atom #{}) stopped (atom []) removed (atom [])
              port    (jobs/port)
              states  (fn [] (into {} (for [i ["p--ws-1" "p--ws-2"]
                                            :let [k (client/session-key "p" i)
                                                  s (:state (client/state k))]
                                            :when (:session-stream s)]
                                        [k s])))]
          (with-redefs [service/stop-service!      (fn [d _] (swap! stopped conj (:name d)))
                        service/stop-recorded!     (fn [& _] nil)
                        service/start-service!     (fn [d & _] {:state {:pid 2 :mode (:mode d)} :context {:port 1}})
                        launcher/remove-artifacts! (fn [_ n] (swap! removed conj n))]
            (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                   :service-defs [(pg mode) repl]
                                                   :service-states {:pg {:mode mode} :repl {:pid 1}}))
            (engine/write-profile-for-session! "p" "a" {:services :all :worktree {:strategy :git-worktree}})
            (binding [service-job/*port* port]
              (f {:wt-a wt-a :wt-b wt-b :stopped stopped :removed removed :states states
                  :chat! (fn [i]
                           (let [id (:id (service-job/chat-enclosure "p" i))]
                             (swap! running conj id)
                             id))
                  :exit! (fn [id] (swap! running disj id))
                  :row   (fn [i] (get (states) (client/session-key "p" i)))
                  :reap! (fn []
                           (let [ended (atom [])]
                             (reconcile/reap! {:states states :submit (constantly nil)
                                               :alive? (constantly true)
                                               :live    (fn [] {:live @running})
                                               :members (fn [id] {:members (if (@running id) [1] [])})
                                               :end!    (fn [id] (swap! ended conj id) (swap! running disj id)
                                                          {:ended true})
                                               :retry-ms 1})
                             @ended))}))))))))

(defn- move! [wt] (with-out-str (engine/start-session! wt {:runtime-key "ws-2" :session-name "a"})))

(defn- hold-port! [owner port]
  (binding [proc/*port-owner* owner]
    (with-redefs [proc/port-free? (constantly true)] (proc/find-available-port port 1))))

(deftest a-chat-outlives-its-sessions-move-to-its-workstreams-runtime
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! removed exit!]}]
      (let [chat (chat! "p--ws-1")
            port (hold-port! "p--ws-1" 4100)]
        (is (empty? (reap!)) "the chat runs while the session is up")
        (is (not (str/includes? (move! wt-a) "chat was stopped")))
        (is (= "p--ws-2" (engine/resolve-instance-id wt-a)) "the session has moved")
        (is (empty? (reap!)) "and its chat still runs")
        (is (empty? @removed) "in the session home it was started in")
        (is (= [{:owner (str "chat:" chat) :chats [chat]}] (proc/chat-ports))
            "the ports it knows are nobody else's while it runs")
        (testing "and are free again once it has ended, with no down and whoever saw it end"
          (exit! chat)
          (reap!)
          (is (nil? (proc/port-holder port))))))))

(deftest a-moved-chat-ends-with-the-session-it-moved-to
  (run-in :shared
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1")]
        (move! wt-a)
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)))
        (is (empty? (proc/chat-ports)) "in the same pass its ports are let go of")))))

(deftest a-chat-ends-with-its-sessions-own-down
  (run-in :shared
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1")]
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)))))))

(deftest a-move-to-another-database-ends-the-chat-and-says-so
  (run-in :isolated
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1")
            out  (move! wt-a)]
        (is (str/includes? out "chat was stopped"))
        (is (str/includes? out "Resume it"))
        (is (= [chat] (reap!)))))))

(deftest a-move-to-another-database-beside-others-leaves-the-chat-running-and-says-so
  ;; b stays on the shared runtime a leaves for an isolated one; their chats run in one Enclosure
  (doseq [[whose members cwd-of says?] [["a's own"           [1 2] first  true]
                                        ["b's alone"         [2]   second false]
                                        ["a's, for all it can read" nil first true]]]
    (testing whose
      (run-in :shared
        (fn [{:keys [wt-a wt-b chat! reap! stopped]}]
          (let [chat (chat! "p--ws-1")
                defs [(pg :isolated) repl]]
            (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1"
                                          :session-name "b"})
            (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                   ;; out of a checkout of its own, neither's worktree
                                                   :project-dir (str wt-a "-checkout")
                                                   :members {wt-a "a" wt-b "b"}))
            (engine/write-profile-for-session! "p" "b" {:services :all :worktree {:strategy :git-worktree}})
            (with-redefs [engine/load-session-edn (constantly {:services defs})
                          engine/read-session-edn (constantly {:services defs})
                          enclosure/members (fn [_ id]
                                              (is (= chat id))
                                              (if members {:members members} {:unavailable {:why "x"}}))
                          launch/sh! (fn [_ & _]
                                       {:exit 0 :err "" :out (str "p1\nn" (fs/canonicalize (cwd-of [wt-a wt-b])) "\n")})]
              (let [out (move! wt-a)]
                (is (= says? (str/includes? out "This session's chat is still running and still uses the old database")))
                (is (not (str/includes? out "chat was stopped")))))
            (is (= "p--ws-2" (engine/resolve-instance-id wt-a)))
            (is (= {wt-b "b"} (:members (state/read-session "p--ws-1"))) "b's runtime runs on")
            (is (empty? @stopped))
            (is (empty? (reap!)) "and so do the chats in the Enclosure they share")
            (with-out-str (engine/stop-session! wt-a))
            (is (empty? (reap!)) "b's outlives a's down")
            (with-out-str (engine/stop-session! wt-b))
            (is (= [chat] (reap!)) "and both end once both runtimes went down")))))))

(deftest a-move-whose-destination-cannot-be-recorded-is-refused
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! stopped]}]
      (chat! "p--ws-1")
      (state/write-session! "p--ws-1" (assoc-in (state/read-session "p--ws-1") [:service-states :repl :job] "j"))
      (let [command! client/command!]
        (with-redefs [client/command! (fn [k key c]
                                        (if (= k (client/session-key "p" "p--ws-2"))
                                          {:unavailable {:message "no core"}}
                                          (command! k key c)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"down was not committed" (move! wt-a)))))
      (is (empty? @stopped) "nothing of the old runtime was stopped")
      (is (= "p--ws-1" (engine/resolve-instance-id wt-a)))
      (is (empty? (reap!)) "and the chat runs on")
      (testing "and made again it moves"
        (move! wt-a)
        (is (= "p--ws-2" (engine/resolve-instance-id wt-a)))
        (is (empty? (reap!)))))))

(deftest a-move-that-does-not-start-leaves-the-chat-until-the-sessions-next-down
  (run-in :shared
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1")]
        (with-redefs [service/start-service! (fn [& _] (throw (ex-info "no JVM" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (move! wt-a))))
        (is (nil? (engine/resolve-instance-id wt-a)) "the session is on no runtime")
        (is (empty? (reap!)) "its chat runs on")
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)) "and a down reaches it all the same")))))

(deftest a-chat-a-failed-move-left-elsewhere-ends-with-the-sessions-next-start
  (run-in :shared
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1")]
        (with-redefs [service/start-service! (fn [& _] (throw (ex-info "no JVM" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (move! wt-a))))
        (with-out-str (engine/start-session! wt-a {:runtime-key "ws-3" :session-name "a"}))
        (is (= [chat] (reap!)) "on another runtime, whose down could not reach it")))))

(defn- join! [wt-b]
  (with-out-str
    (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                 :profile {:services :all :worktree {:strategy :git-worktree}}})))

(deftest a-chat-outlives-a-restart-of-its-runtime
  (run-in :shared
    (fn [{:keys [wt-a wt-b chat! reap! stopped row]}]
      (let [chat (chat! "p--ws-1")]
        (hold-port! "p--ws-1" 4100)
        ;; the runtime runs no REPL yet, so b, which asks for one, restarts it
        (state/write-session! "p--ws-1" (-> (state/read-session "p--ws-1")
                                            (assoc :service-defs [(pg :shared)])
                                            (update :service-states dissoc :repl)
                                            (assoc-in [:service-states :pg :pid] 1)))
        (join! wt-b)
        (is (= {wt-a "a" wt-b "b"} (:members (state/read-session "p--ws-1"))) "b joined")
        (is (seq @stopped) "by a restart")
        (is (int? (:down-at (row "p--ws-1"))) "whose down is committed")
        (is (empty? (reap!)) "and a's chat still runs")
        (is (= [chat] (mapcat :chats (proc/chat-ports))) "a port not taken again is kept for it")
        (is (= chat (:id (service-job/chat-enclosure "p" "p--ws-1")))
            "the Session's next chat start is in the same Enclosure")
        (with-out-str (engine/stop-session! wt-b))
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)) "until the runtime goes down")))))

(deftest what-a-moved-chat-spent-is-on-one-row-and-never-on-two
  (run-in :shared
    (fn [{:keys [wt-a chat! row]}]
      (let [reads  (atom [])
            meter! #(do (reset! reads [])
                        (with-redefs [sample/dir-conversations       (fn [_ dirs since & _]
                                                                       (swap! reads conj [:claude dirs since])
                                                                       {"conv" {"m" {:input 1}} "a-job" {"m" {:input 9}}})
                                      sample/dir-codex-conversations (fn [_ dirs since & _]
                                                                       (swap! reads conj [:codex dirs since])
                                                                       {})]
                          (%))
                        @reads)]
        (chat! "p--ws-1")
        (service-job/record-chat-conversation! ["p" "p--ws-1"] "conv")
        (let [opened  (:at (first (:chat-enclosures (row "p--ws-1"))))
              at-move (meter! #(move! wt-a))
              left    (:down-at (row "p--ws-1"))
              after   (meter! #(with-out-str (engine/stop-session! wt-a)))]
          (is (= #{nil opened} (set (map peek at-move)))
              "the Session it leaves accounts for it up to the move")
          (is (= #{[:claude left] [:codex left]} (set (map (juxt first peek) after)))
              "and the one it moved to from there, Claude and Codex alike, nothing read twice")
          (is (every? #(some #{wt-a} (second %)) after)))))))

(deftest a-down-recorded-before-chats-could-outlive-one-ends-the-chat
  ;; Its fact says nothing of the chat.
  (let [st (reduce d/evolve d/empty-state
                   [{:event :session-opened :session {:id "s" :project "p" :instance-id "i"}}
                    {:event :chat-enclosure-opened :enclosure {:id "e"} :at 10}
                    {:event :session-down :at 20}])]
    (is (nil? (d/session-chat-enclosure st)))
    (is (= ["e"] (#'reconcile/downed-chat-enclosures {"s" st})))))
