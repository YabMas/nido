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
   [nido.session.lifecycle :as lifecycle]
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
                             (reconcile/reap! {:states states
                                               :submit (fn [{:keys [key ws command]}] (client/command! ws key command))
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

(deftest a-new-database-where-a-session-that-moved-away-shares-the-chats-enclosure-says-the-chat-runs-on
  ;; a and b ran on p--ws-1, their chats in one Enclosure; a moved to p--ws-2, which holds it since
  (doseq [[how change!] {"c's join restarts b's runtime"
                         (fn [_ wt-c] (engine/start-session! wt-c {:runtime-key "ws-1" :session-name "c"
                                                                   :profile {:services :all :worktree {:strategy :git-worktree}}}))
                         "b restarts, alone on its runtime"
                         (fn [wt-b _] (engine/restart-session! wt-b {:runtime-key "ws-1" :session-name "b"}
                                                               #(engine/stop-session! wt-b) nil))
                         "b moves, alone on its runtime"
                         (fn [wt-b _] (engine/start-session! wt-b {:runtime-key "ws-3" :session-name "b"}))}
          [whose in] {"b's" :b "a's alone" :a}]
    (testing (str how ", the chat running being " whose)
      (run-in :shared
        (fn [{:keys [wt-a wt-b chat! reap! removed]}]
          (let [chat (chat! "p--ws-1")
                wt-c (str (fs/path (fs/parent wt-a) "c"))
                defs [(pg :isolated) repl {:type :process :name :extra}]]
            (fs/create-dirs wt-c)
            (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1"
                                          :session-name "b"})
            (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                   :project-dir (str wt-a "-checkout")
                                                   :members {wt-a "a" wt-b "b"}))
            (engine/write-profile-for-session! "p" "b" {:services :all :worktree {:strategy :git-worktree}})
            (move! wt-a)
            (with-redefs [engine/load-session-edn (constantly {:services defs})
                          engine/read-session-edn (constantly {:services defs})
                          enclosure/members (fn [_ id] (is (= chat id)) {:members [1]})
                          launch/sh! (fn [_ & _]
                                       {:exit 0 :err "" :out (str "p1\nn" (fs/canonicalize ({:a wt-a :b wt-b} in)) "\n")})]
              (let [out (with-out-str (change! wt-b wt-c))]
                (is (= (= :b in) (str/includes? out "still running and still uses the old database")))
                (is (not (str/includes? out "chat was stopped")) "nothing ended it")))
            (is (not-any? #{"b"} @removed) "so it keeps its home")
            (is (empty? (reap!)) "the Enclosure is a's still")
            (with-out-str (engine/stop-session! wt-a))
            (is (= [chat] (reap!)) "and ends with a's own down")))))))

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

(deftest a-moved-chat-a-stop-could-not-end-is-still-found-by-the-next
  (run-in :shared
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1") command! client/command!]
        (with-redefs [service/start-service! (fn [& _] (throw (ex-info "no JVM" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (move! wt-a))))
        (with-redefs [client/command! (fn [k key c]
                                        (if (= :commit-session-down (:command c))
                                          {:unavailable {:message "no core"}}
                                          (command! k key c)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"down was not committed"
                                (with-out-str (engine/stop-session! wt-a)))))
        (is (empty? (reap!)) "its chat runs on")
        (is (= "p--ws-2" (:runtime (state/chat-runtime wt-a))) "and where is not forgotten")
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)))
        (is (nil? (state/chat-runtime wt-a)))))))

(deftest the-ports-of-a-runtime-that-stops-after-a-chat-left-it-are-kept-for-that-chat
  ;; a moves away while b keeps the runtime up; then b's own down stops it
  (run-in :shared
    (fn [{:keys [wt-a wt-b chat! reap!]}]
      (let [chat (chat! "p--ws-1")
            port (hold-port! "p--ws-1" 4100)]
        (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "b"})
        (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                               :project-dir (str wt-a "-checkout")
                                               :members {wt-a "a" wt-b "b"}))
        (move! wt-a)
        (is (= "p--ws-1" (proc/port-holder port)) "the runtime's own while it is up")
        (with-out-str (engine/stop-session! wt-b))
        (is (empty? (reap!)) "a's chat runs on")
        (is (= [{:owner (str "chat:" chat) :chats [chat]}] (proc/chat-ports)) "and its ports are nobody else's")
        (is (= (str "chat:" chat) (proc/port-holder port)))
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)))
        (is (nil? (proc/port-holder port)) "until it ends")))))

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

(defn- restart!
  "Restart `a` as `lifecycle/restart!` does, its stop a plain one, then `after` between the two."
  [wt runtime-key & [after]]
  (with-out-str
    (engine/restart-session! wt {:runtime-key runtime-key :session-name "a"}
                             (fn [] (engine/stop-session! wt) (when after (after)) nil)
                             nil)))

(deftest a-chat-outlives-its-sessions-own-restart
  (doseq [mode [:shared :isolated]]
    (testing mode
      (run-in mode
        (fn [{:keys [wt-a chat! reap! removed stopped row]}]
          (let [chat (chat! "p--ws-1")
                data (state/pg-data-dir "p--ws-1")]
            (hold-port! "p--ws-1" 4100)
            (fs/create-dirs data)
            (is (not (str/includes? (restart! wt-a "ws-1") "chat was stopped")))
            (is (seq @stopped))
            (is (int? (:down-at (row "p--ws-1"))) "its down is committed")
            (is (empty? (:chat-ends (row "p--ws-1"))) "and says, itself, that the chat runs on")
            (is (empty? (reap!)))
            (is (empty? @removed) "in the session home it was started in")
            (is (= [chat] (mapcat :chats (proc/chat-ports))))
            (with-out-str (engine/stop-session! wt-a))
            (is (= [chat] (reap!)) "until the session goes down")))))))

(deftest the-ports-of-a-chat-kept-by-a-restart-that-throws-once-stopped-are-held-for-that-chat
  (let [fail! #(throw (ex-info "cannot delete" {}))]
    (doseq [[where go!]
            {"what the restart does between its stop and its start" #(restart! % "ws-1" fail!)
             "the stop itself, past its down"
             #(with-redefs [state/delete-session! (fn [_] (fail!))] (restart! % "ws-1"))
             "the start, after a stop that failed past its down and was gone on from"
             (fn [wt]
               (with-out-str
                 (engine/restart-session!
                  wt {:runtime-key "ws-1" :session-name "a"}
                  (fn [] (try (with-redefs [state/remove-from-registry! (fn [_] (fail!))]
                                (engine/stop-session! wt))
                              (catch Exception _ nil)))
                  nil)))}]
      (testing where
        (run-in :shared
          (fn [{:keys [wt-a chat! reap! exit!]}]
            (let [chat (chat! "p--ws-1")
                  port (hold-port! "p--ws-1" 4100)]
              (with-redefs [service/start-service! (fn [& _] (fail!))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot delete" (go! wt-a))))
              (is (empty? (reap!)) "the chat runs on")
              (is (= [{:owner (str "chat:" chat) :chats [chat]}] (proc/chat-ports)))
              (exit! chat)
              (reap!)
              (is (nil? (proc/port-holder port)) "and are free once it has ended"))))))))

(defn- no-core [f] (with-redefs [client/state (fn [_] {:unavailable {:message "no core"}})] (f)))

(deftest a-restart-or-move-whose-down-the-core-does-not-answer-stops-nothing
  ;; no service runs as a Job, so a plain down would stop all the same; a restart cannot say what
  ;; became of the chat, whichever database it comes up on
  (doseq [[verb go!] {:restart      #(restart! % "ws-1")
                      :new-database #(let [defs [(pg :isolated) repl]]
                                       (with-redefs [engine/load-session-edn (constantly {:services defs})
                                                     engine/read-session-edn (constantly {:services defs})]
                                         (restart! % "ws-1")))
                      :move         move!}]
    (testing verb
      (run-in :shared
        (fn [{:keys [wt-a chat! reap! stopped removed row]}]
          (chat! "p--ws-1")
          (let [port (hold-port! "p--ws-1" 4100)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"down was not committed" (no-core #(go! wt-a))))
            (is (nil? (:down-at (row "p--ws-1"))))
            (is (empty? @stopped) "its services run on")
            (is (empty? @removed) "and its home and hooks stay")
            (is (some? (state/read-session "p--ws-1")))
            (is (= "p--ws-1" (proc/port-holder port)))
            (is (empty? (reap!)) "and the chat runs on")))))))

(deftest a-stop-the-core-does-not-answer-leaves-the-worktrees-config-files
  (run-in :shared
    (fn [{:keys [wt-a chat! stopped]}]
      (chat! "p--ws-1")
      (state/update-session! "p--ws-1" #(-> %
                                            (update :service-defs conj {:type :config-file :name :local-edn})
                                            (assoc :member-states {(str wt-a) {:local-edn {:path "local.edn"}}})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"down was not committed" (no-core #(restart! wt-a "ws-1"))))
      (is (empty? @stopped) "the services that run on keep the files they run by")
      (is (some? (get-in (state/read-session "p--ws-1") [:member-states (str wt-a) :local-edn])))
      (with-out-str (engine/stop-session! wt-a))
      (is (= :local-edn (last @stopped)) "a stop that goes through restores them, after the services"))))

(deftest a-departure-that-restarts-the-runtime-for-others-changes-nothing-while-the-core-does-not-answer
  (run-in :shared
    (fn [{:keys [wt-a wt-b chat! stopped removed]}]
      (chat! "p--ws-1")
      (with-out-str
        (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                     :profile {:services [] :worktree {:strategy :git-worktree}}}))
      ;; run out of b's worktree, so a may move away
      (state/update-session! "p--ws-1" #(assoc % :project-dir (str wt-b)))
      (reset! stopped [])
      (let [before (state/read-session "p--ws-1")]
        (is (engine/departure-restarts? wt-a))
        ;; a move beside others is refused sooner, for its chat not recorded where it goes
        (doseq [[why go!] [[#"down was not committed" #(engine/stop-session! wt-a)]
                           [#"chat was not recorded" #(move! wt-a)]]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo why (no-core #(with-out-str (go!)))))
          (is (empty? @stopped))
          (is (empty? @removed))
          (is (= before (state/read-session "p--ws-1")) "a is on it still, its files on record")
          (is (= "p--ws-1" (engine/resolve-instance-id wt-a)))))
      (with-out-str (engine/stop-session! wt-a))
      (is (seq @stopped))
      (is (= {wt-b "b"} (:members (state/read-session "p--ws-1"))) "and leaves once it answers"))))

(deftest the-ports-of-chats-a-departures-restart-keeps-are-held-for-them-where-it-throws-before-its-start
  (run-in :shared
    (fn [{:keys [wt-a wt-b chat!]}]
      (let [chat (chat! "p--ws-1")]
        (hold-port! "p--ws-1" 4100)
        (with-out-str
          (engine/start-session! wt-b {:runtime-key "ws-1" :session-name "b"
                                       :profile {:services [] :worktree {:strategy :git-worktree}}}))
        (state/update-session! "p--ws-1" #(assoc % :project-dir (str wt-b)))
        (with-redefs [state/remove-from-registry! (fn [_] (throw (ex-info "cannot write" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cannot write"
                                (with-out-str (engine/stop-session! wt-a)))))
        (is (= [{:owner (str "chat:" chat) :chats [chat]}] (proc/chat-ports)))))))

(deftest a-restart-the-core-does-not-answer-has-what-it-changed-undone
  (run-in :shared
    (fn [{:keys [wt-a chat!]}]
      (chat! "p--ws-1")
      (let [undone (atom 0)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (no-core #(with-out-str
                                 (engine/restart-session! wt-a {:runtime-key "ws-1" :session-name "a"}
                                                          (fn [] (engine/stop-session! wt-a))
                                                          (fn [] (swap! undone inc)))))))
        (is (= 1 @undone))))))

(deftest a-chat-a-plain-down-could-not-end-is-ended-by-the-next
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! stopped]}]
      (let [chat (chat! "p--ws-1")
            port (hold-port! "p--ws-1" 4100)]
        (no-core #(with-out-str (engine/stop-session! wt-a)))
        (is (seq @stopped) "no service runs as a Job, so the runtime stops")
        (is (= "p--ws-1" (proc/port-holder port)) "nobody else is handed the port")
        (is (empty? (reap!)) "and the chat runs on")
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)) "until the next down, which can be read, ends it")
        (is (nil? (proc/port-holder port)) "and lets go of the port")))))

(deftest a-chat-that-runs-on-keeps-its-home-through-a-restart-that-does-not-start
  (letfn [(failing! [wt] (with-redefs [service/start-service! (fn [& _] (throw (ex-info "no JVM" {})))]
                           (is (thrown? clojure.lang.ExceptionInfo (restart! wt "ws-1")))))]
    (run-in :shared
      (fn [{:keys [wt-a chat! removed]}]
        (chat! "p--ws-1")
        (failing! wt-a)
        (is (empty? @removed))))
    (testing "and one that ends no chat it holds leaves none"
      (run-in :shared
        (fn [{:keys [wt-a removed]}]
          (failing! wt-a)
          (is (= ["a"] @removed)))))))

(deftest a-move-beside-others-waits-until-its-chat-is-recorded-where-it-goes
  ;; b keeps the runtime up, so no down leaves a's chat to the other: its record there does
  (doseq [fails [:chat-left :arrival :read]]
    (testing fails
      (run-in :shared
        (fn [{:keys [wt-a wt-b chat! reap! row]}]
          (let [chat (chat! "p--ws-1") command! client/command! state client/state
                from (client/session-key "p" "p--ws-1") to (client/session-key "p" "p--ws-2")
                none {:unavailable {:message "no core"}}
                both {wt-a "a" wt-b "b"}]
            (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "b"})
            (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                   :project-dir (str wt-a "-checkout") :members both))
            (with-redefs [client/command! (fn [k key c]
                                            (if (and (= :open-chat-enclosure (:command c))
                                                     (or (and (= :chat-left fails) (= k from))
                                                         (and (= :arrival fails) (= k to))))
                                              none
                                              (command! k key c)))
                          client/state (fn [k] (if (and (= :read fails) (= k from)) none (state k)))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"chat was not recorded" (move! wt-a))))
            (is (= "p--ws-1" (engine/resolve-instance-id wt-a)) "the session stays where it was")
            (is (= both (:members (state/read-session "p--ws-1"))))
            (is (some #(and (or (nil? (:dirs %)) (some #{wt-a} (:dirs %)))
                            (not (contains? (:but-dirs %) wt-a)))
                      (d/session-chat-windows
                       (d/without-unreceived-leavings (row "p--ws-1") {to (row "p--ws-2")})))
                "and its chat is metered there still")
            (testing "and made again it moves, its chat outliving the runtime it left"
              (move! wt-a)
              (with-out-str (engine/stop-session! wt-b))
              (is (empty? (reap!)))
              (with-out-str (engine/stop-session! wt-a))
              (is (= [chat] (reap!))))))))))

(deftest a-move-whose-chat-was-not-recorded-where-it-went-is-completed-by-the-reaper
  ;; the core is lost right after the down that left the chat to the other Session
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! row]}]
      (let [chat (chat! "p--ws-1") command! client/command!
            to   (client/session-key "p" "p--ws-2")
            came #(filter :moved (:chat-enclosures (row "p--ws-2")))]
        (service-job/record-chat-conversation! ["p" "p--ws-1"] "conv")
        (with-redefs [client/command! (fn [k key c]
                                        (if (and (= k to) (= :open-chat-enclosure (:command c)))
                                          {:unavailable {:message "no core"}}
                                          (command! k key c)))]
          (move! wt-a))
        (is (= "p--ws-2" (engine/resolve-instance-id wt-a)))
        (is (empty? (came)))
        (is (empty? (reap!)) "the chat runs on")
        (is (= [[chat (:down-at (row "p--ws-1"))]]
               (map (juxt (comp :id :enclosure) #(get-in % [:moved :from :left-at])) (came))))
        (let [w (last (d/session-chat-windows (row "p--ws-2")))]
          (is (= [(:down-at (row "p--ws-1")) #{"conv"}] ((juxt :since :conversations) w))
              "metered there from when the other accounted for it")
          (is (some #{wt-a} (:dirs w))))
        (testing "once, whoever records it again"
          (reap!)
          (service-job/carry-chat! "p" "p--ws-1" "p--ws-2" [wt-a (str (state/session-home-dir "p" "a"))])
          (is (= 1 (count (came)))))
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)) "and it ends with the Session it moved to")
        (is (= 1 (count (came))) "which records it no more")
        (is (= :chat-ended-since
               (:reason (nth (d/step (row "p--ws-2")
                                     {:command :open-chat-enclosure :completing? true :now 9e15
                                      :enclosure (:enclosure (first (came)))
                                      :moved {:from {:session "session:p/other" :left-at 1} :dirs ["/a"]
                                              :windows [{:since 1}]}}) 2))))))))

(deftest a-chat-is-on-the-row-of-the-session-it-moved-to-though-that-one-is-down-before-the-reaper-ran
  ;; the core is lost right after the down that left the chat, and answers again for the next one
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! row]}]
      (let [chat (chat! "p--ws-1") command! client/command! rows (atom [])
            to   (client/session-key "p" "p--ws-2")]
        (service-job/record-chat-conversation! ["p" "p--ws-1"] "conv")
        (with-redefs [client/command! (fn [k key c]
                                        (if (and (= k to) (= :open-chat-enclosure (:command c)))
                                          {:unavailable {:message "no core"}}
                                          (command! k key c)))]
          (move! wt-a)
          (testing "a down that cannot record it is not committed"
            (is (= :unreachable (:answer (service-job/commit-down! "p" "p--ws-2" [wt-a]))))
            (is (nil? (:down-at (row "p--ws-2"))))))
        (let [left (:down-at (row "p--ws-1"))]
          (with-redefs [sample/dir-conversations       (fn [_ dirs since & _]
                                                         (if (and (= left since) (some #{wt-a} dirs))
                                                           {"conv" {"m" {:input 7}}} {}))
                        sample/dir-codex-conversations (constantly {})
                        client/command! (fn [k key c]
                                          (when (= :commit-session-down (:command c))
                                            (swap! rows conj (get-in c [:measured :conversations])))
                                          (command! k key c))]
            (with-out-str (engine/stop-session! wt-a)))
          (is (= [{"conv" {"m" {:input 7}}}] @rows) "what it spent since it left is on that down's row"))
        (is (= [chat] (reap!)))))))

(deftest a-chat-in-several-enclosures-moves-whole-or-not-at-all
  (doseq [fails [:refused :answer-lost]]
    (testing fails
      (run-in :shared
        (fn [{:keys [row]}]
          (let [from (client/session-key "p" "p--ws-1") to (client/session-key "p" "p--ws-2")
                enc  (fn [id s] {:id id :class :session :owner {:kind :session :id s}})
                command! client/command!
                opened #(service-job/chat-enclosure "p" %)
                own  (opened "p--ws-1")
                _    (command! from "came" {:command :open-chat-enclosure :enclosure (enc "e2" "session:p/r")
                                            :moved {:from {:session "session:p/r" :left-at 1} :dirs ["/r"]
                                                    :windows [{:since 1}]}})
                came #(filter :moved (:chat-enclosures (row "p--ws-2")))
                in-a? (fn [k others]
                        (boolean (some #(and (or (nil? (:dirs %)) (some #{"/a"} (:dirs %)))
                                             (not (contains? (:but-dirs %) "/a")))
                                       (d/session-chat-windows
                                        (d/without-unreceived-leavings (row k) others)))))
                a    (with-redefs [client/command!
                                   (fn [k key c]
                                     (if (and (= k to) (= :open-chat-enclosure (:command c)))
                                       (case fails
                                         :refused     {:refused {:reason :no}}
                                         :answer-lost (do (command! k key c) {:unavailable {:message "lost"}}))
                                       (command! k key c)))]
                       (service-job/carry-chat! "p" "p--ws-1" "p--ws-2" ["/a"]))]
            (if (= :refused fails)
              (do (is (= :core-refused (:answer a)))
                  (is (empty? (came)))
                  (is (in-a? "p--ws-1" {to (row "p--ws-2")}) "it is the chat of the one it is on still"))
              (do (is (= :recorded (:answer a)) "found recorded, though the answer was lost")
                  (is (= #{(:id own) "e2"} (set (map (comp :id :enclosure) (came)))))
                  (is (= 1 (count (distinct (map :at (came))))) "in one commit")
                  (is (not (in-a? "p--ws-1" {to (row "p--ws-2")})) "and metered on the one it went to alone")))))))))

(deftest a-chat-in-several-enclosures-its-mover-never-recorded-is-one-command
  (let [step (fn [st c] (let [[st2 _ r] (d/step st c)] (is (nil? (:refused r)) (pr-str r)) st2))
        a "session:p/a" b "session:p/b"
        opened #(step d/empty-state {:command :open-session :session {:id % :project "p" :instance-id %}})
        enc  (fn [id s] {:id id :class :session :owner {:kind :session :id s}})
        from (-> (opened a)
                 (step {:command :open-chat-enclosure :enclosure (enc "e1" a) :now 10})
                 (step {:command :open-chat-enclosure :enclosure (enc "e2" "session:p/r") :now 11
                        :moved {:from {:session "session:p/r" :left-at 9} :dirs ["/r"] :windows [{:since 5}]}})
                 (step {:command :commit-session-down :now 20 :chat b :dirs ["/a"]}))
        owed (d/uncarried-chats {a from b (opened b)})]
    (is (= [b] (map :ws owed)))
    (let [to (step (opened b) (assoc (:command (first owed)) :now 30))]
      (is (= [["e1" 30] ["e2" 30]] (map (juxt (comp :id :enclosure) :at) (:chat-enclosures to))))
      (is (empty? (d/uncarried-chats {a from b to})) "owed no more once recorded"))
    (is (empty? (d/uncarried-chats {a from b (step (opened b) {:command :commit-session-down :now 25})}))
        "nor to a Session whose chat ended since")))

(deftest a-leaving-nobody-received-leaves-the-chat-on-the-row-of-the-session-it-is-on
  ;; the core is lost right after the leaving is recorded, so neither the arrival nor its undoing is
  (run-in :shared
    (fn [{:keys [wt-a wt-b chat! reap! row]}]
      (let [chat (chat! "p--ws-1") command! client/command! lost (atom false)
            reads (atom [])]
        (service-job/record-chat-conversation! ["p" "p--ws-1"] "conv")
        (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "b"})
        (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                               :project-dir (str wt-a "-checkout") :members {wt-a "a" wt-b "b"}))
        (with-redefs [client/command! (fn [k key c]
                                        (if @lost
                                          {:unavailable {:message "no core"}}
                                          (let [o (command! k key c)]
                                            (when (get-in c [:moved :to]) (reset! lost true))
                                            o)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"chat was not recorded" (move! wt-a))))
        (is (= "p--ws-1" (engine/resolve-instance-id wt-a)))
        (is (some #(get-in % [:moved :to]) (:chat-enclosures (row "p--ws-1"))))
        (with-out-str (engine/stop-session! wt-b))
        (with-redefs [sample/dir-conversations       (fn [_ dirs & _] (swap! reads conj dirs) {})
                      sample/dir-codex-conversations (constantly {})]
          (with-out-str (engine/stop-session! wt-a)))
        (is (= 1 (count (filter #(some #{wt-a} %) @reads))) "its down meters the chat, once")
        (is (= [chat] (reap!)) "and ends it")))))

(deftest a-chat-outlives-the-dashboards-restart
  ;; whose stop is `lifecycle/down!`, a verb of its own that names no chat
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! removed stopped row]}]
      (let [chat (chat! "p--ws-1")]
        (with-redefs [lifecycle/resolve-project (constantly ["p" {:directory (str (fs/parent wt-a))}])]
          (with-out-str (lifecycle/restart! "a" {:project "p" :path wt-a})))
        (is (seq @stopped))
        (is (= "p--ws-1" (engine/resolve-instance-id wt-a)))
        (is (int? (:down-at (row "p--ws-1"))) "its down is committed")
        (is (empty? (:chat-ends (row "p--ws-1"))) "and says, itself, that the chat runs on")
        (is (empty? (reap!)))
        (is (empty? @removed) "in the session home it was started in")
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)) "until the session goes down")))))

(deftest a-restart-onto-another-runtime-is-a-move-its-chat-outlives
  (run-in :shared
    (fn [{:keys [wt-a chat! reap! row]}]
      (let [chat (chat! "p--ws-1")]
        (restart! wt-a "ws-2")
        (is (= "p--ws-2" (engine/resolve-instance-id wt-a)))
        (is (= (client/session-key "p" "p--ws-2") (:to (peek (:chat-ends (row "p--ws-1"))))))
        (is (empty? (reap!)))
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)))))))

(deftest a-restart-that-changes-the-database-ends-the-chat-and-says-so
  (testing "its mode changed before the restart"
    (run-in :shared
      (fn [{:keys [wt-a chat! reap!]}]
        (let [chat (chat! "p--ws-1") defs [(pg :isolated) repl]]
          (with-redefs [engine/load-session-edn (constantly {:services defs})
                        engine/read-session-edn (constantly {:services defs})]
            (is (str/includes? (restart! wt-a "ws-1") "chat was stopped")))
          (is (= [chat] (reap!)))))))
  (testing "its own cluster dropped between the stop and the start"
    (run-in :isolated
      (fn [{:keys [wt-a chat! reap!]}]
        (let [chat (chat! "p--ws-1") data (state/pg-data-dir "p--ws-1")]
          (fs/create-dirs data)
          (is (str/includes? (restart! wt-a "ws-1" #(fs/delete-tree data)) "chat was stopped"))
          (is (= [chat] (reap!))))))))

(deftest a-restart-that-does-not-start-leaves-the-chat-until-the-sessions-next-down
  (run-in :shared
    (fn [{:keys [wt-a chat! reap!]}]
      (let [chat (chat! "p--ws-1")]
        (with-redefs [service/start-service! (fn [& _] (throw (ex-info "no JVM" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (restart! wt-a "ws-1"))))
        (is (empty? (reap!)))
        (with-out-str (engine/stop-session! wt-a))
        (is (= [chat] (reap!)))))))

(defn- session-state
  "The state of Session `id` after `commands`."
  [id & commands]
  (reduce (fn [st c] (let [[st' _ refused] (d/step st c)] (assert (nil? refused) (pr-str refused)) st'))
          d/empty-state
          (cons {:command :open-session :session {:id id :project "p" :instance-id id}} commands)))

(defn- arrival
  "The command recording that the chat run in /a, in Enclosure `e`, came as move `from` with `windows`."
  [e now from & windows]
  {:command :open-chat-enclosure :enclosure e :now now :moved {:from from :dirs ["/a"] :windows (vec windows)}})

(deftest a-session-that-moves-here-again-brings-another-chat
  ;; its first chat ended here, where others keep the runtime up; it began the next on r, whose
  ;; Enclosure is held here still, and moved again
  (let [e       {:id "e" :class :session :owner {:kind :session :id "r"}}
        once    (arrival e 110 {:session "r" :left-at 105} {:since 100 :began 90 :conversations #{"c1"}})
        again   (arrival e 410 {:session "r" :left-at 405} {:since 350 :began 300 :conversations #{"c2"}})
        s       (session-state "s" once again)
        windows (fn [st] (mapv (juxt :since :until) (rest (d/session-chat-windows st))))]
    (is (= [[100 300] [350 nil]] (windows s)) "each is metered, the first no further than where the second began")
    (testing "either move recorded again changes nothing"
      (doseq [c [once again]]
        (is (= :chat-already-carried (:reason (nth (d/step s (assoc c :now 500)) 2))))))
    (testing "a down accounts for both, and is read past once"
      (is (= [[600 nil]] (windows (first (d/step s {:command :commit-session-down :now 600 :chat :kept}))))))
    (testing "moving on, it takes along all that is not accounted for"
      (let [{:keys [windows]} (d/session-chat-to-carry s "t" ["/a"])]
        (is (= [[100 300] [350 nil]] (map (juxt :since :until) windows)))))))

(deftest chats-that-share-an-enclosure-are-counted-once-wherever-they-move
  ;; a and b, whose chats run in one Enclosure, move one after the other to the same runtime, and
  ;; b's move is recorded again; what each spends at every step is on one row
  (doseq [c-stays? [true false]]
    (testing (if c-stays? "a third session keeps the runtime up" "b's move takes the runtime down")
      (run-in :shared
        (fn [{:keys [wt-a wt-b chat! row]}]
          (let [spent  (atom [])
                spend! (fn [& dir-convs]
                         (Thread/sleep 3)
                         (doseq [[dir conv n] dir-convs]
                           (swap! spent conj {:dir dir :conv conv :n n :at (System/currentTimeMillis)}))
                         (Thread/sleep 3))
                read   (fn [_ dirs since & [until]]
                         (reduce (fn [m {:keys [conv n]}] (update-in m [conv "m" :input] (fnil + 0) n)) {}
                                 (filter #(and (some #{(:dir %)} dirs) (or (nil? since) (>= (:at %) since))
                                               (or (nil? until) (< (:at %) until)))
                                         @spent)))
                rows   (atom [])
                command! client/command!
                wt-c   (str wt-a "-c")]
            (with-redefs [sample/dir-conversations       read
                          sample/dir-codex-conversations (constantly {})
                          client/command! (fn [k key c & more]
                                            (when (= :commit-session-down (:command c))
                                              (swap! rows conj (get-in c [:measured :conversations])))
                                            (apply command! k key c more))]
              (chat! "p--ws-1")
              (run! #(service-job/record-chat-conversation! ["p" "p--ws-1"] %) ["conv-a" "conv-b"])
              (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "b"})
              (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                     :project-dir (str wt-a "-checkout")
                                                     :members (cond-> {wt-a "a" wt-b "b"} c-stays? (assoc wt-c "c"))))
              (spend! [wt-a "conv-a" 1] [wt-b "conv-b" 2])
              (move! wt-a)
              (spend! [wt-a "conv-a" 10] [wt-b "conv-b" 20])
              (with-out-str (engine/start-session! wt-b {:runtime-key "ws-2" :session-name "b"}))
              (spend! [wt-a "conv-a" 100] [wt-b "conv-b" 200])
              (testing "the same move again changes nothing"
                (let [before (map (comp :chat-enclosures row) ["p--ws-1" "p--ws-2"])]
                  (is (= :recorded (:answer (service-job/carry-chat! "p" "p--ws-1" "p--ws-2"
                                                                     [wt-b (str (state/session-home-dir "p" "b"))]))))
                  (is (= before (map (comp :chat-enclosures row) ["p--ws-1" "p--ws-2"])))))
              (spend! [wt-a "conv-a" 1000] [wt-b "conv-b" 2000])
              (with-out-str (engine/stop-session! wt-a) (engine/stop-session! wt-b))
              (when c-stays?
                (state/upsert-registry! wt-c {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "c"})
                (with-out-str (engine/stop-session! wt-c)))
              (is (= {"conv-a" 1111 "conv-b" 2222}
                     (reduce (fn [m [conv models]] (update m conv (fnil + 0) (get-in models ["m" :input])))
                             {} (mapcat seq @rows)))))))))))

(deftest a-chat-that-moves-on-while-its-runtime-stays-up-is-on-no-row-twice
  ;; from r to s at 100, then on to t while others keep s, whose own latest down was at 50
  (let [e     {:id "e" :class :session :owner {:kind :session :id "r"}}
        came  (arrival e 110 {:session "r" :left-at 105} {:since 100 :conversations #{"c"}})
        own   {:command :open-chat-enclosure :enclosure (assoc e :id "o" :owner {:kind :session :id "s"}) :now 60}
        s     (session-state "s" {:command :commit-session-down :now 50} own
                             {:command :record-chat-conversation :conversation "b" :now 61} came)
        going (d/session-chat-to-carry s "t" ["/a"])
        left  {:command :open-chat-enclosure :enclosure e :now 200
               :moved {:to "t" :dirs ["/a"] :windows (:windows going)}}
        gone  (first (d/step s left))
        reads (fn [st] (set (map (juxt :dirs :since) (rest (d/session-chat-windows st)))))]
    (is (= [100] (map :since (:windows going))) "it is accounted for up to when r did, not s's earlier down")
    (is (= [50] (map :since (:windows (d/session-chat-to-carry s "t" ["/b"])))) "s's own chat up to that down")
    (is (= (assoc going :left-at 200) (d/session-chat-to-carry gone "t" ["/a"]))
        "asked again once it left, it answers the same move")
    (is (= #{[["/a"] 100]} (reads s)))
    (testing "once it left, s meters it no more and still holds the Enclosure for the others"
      (is (empty? (reads gone)))
      (is (= #{"/a"} (:but-dirs (first (d/session-chat-windows gone)))))
      (is (contains? (:conversations (first (d/session-chat-windows gone))) "b") "b's chat stays metered")
      (is (= #{"o" "e"} (set (map :id (d/session-chat-enclosures gone))))))
    (testing "and back again, it is metered from when t accounted for it"
      (let [back (first (d/step gone (arrival e 300 {:session "t" :left-at 290} {:since 250 :conversations #{"c"}})))]
        (is (= #{[["/a"] 250]} (reads back)))))
    (testing "a session that comes back with no chat of t's is metered from its return"
      (let [back (first (d/step gone {:command :record-session-member :name "a" :member {:worktree "/a"} :now 400}))]
        (is (= #{[["/a"] 400]} (reads back)))))
    (is (= :chat-enclosure-not-held
           (:reason (nth (d/step (session-state "s") left) 2))))))

(deftest a-chat-that-comes-after-a-down-is-metered-from-before-it
  ;; from r, which stays up and accounted for it up to 100, to s, whose own latest down was at 500
  (let [e     {:id "e" :class :session :owner {:kind :session :id "r"}}
        s     (session-state "s" {:command :commit-session-down :now 500}
                             (arrival e 510 {:session "r" :left-at 505} {:since 100 :conversations #{"c"}}))
        since (fn [st] (map :since (rest (d/session-chat-windows st))))]
    (is (= [100] (since s)) "s's row at 500 carried none of it")
    (is (= [600] (since (first (d/step s {:command :commit-session-down :now 600 :chat :kept}))))
        "and what a down after it came accounted for is not read again")))

(deftest a-chat-that-left-a-runtime-others-keep-up-is-metered-on-the-one-it-moved-to-alone
  (run-in :shared
    (fn [{:keys [wt-a wt-b chat! row]}]
      (chat! "p--ws-1")
      (service-job/record-chat-conversation! ["p" "p--ws-1"] "conv")
      (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "b"})
      (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                             :project-dir (str wt-a "-checkout")
                                             :members {wt-a "a" wt-b "b"}))
      (move! wt-a)
      (let [in-a? (fn [i] (boolean (some #(and (:since %) (some #{wt-a} (:dirs %)))
                                         (d/session-chat-windows (row i)))))]
        (is (in-a? "p--ws-2"))
        (is (not (in-a? "p--ws-1")))
        (is (contains? (:but-dirs (first (d/session-chat-windows (row "p--ws-1")))) wt-a))))))

(deftest chats-that-share-an-enclosure-are-each-metered-where-they-move
  ;; a and then b leave one runtime, whose chats run in one Enclosure, for the same other
  (doseq [c-stays? [true false]]
    (testing (if c-stays? "a third session keeps the runtime up" "b's move takes the runtime down")
      (run-in :shared
        (fn [{:keys [wt-a wt-b chat! row reap!]}]
          (let [chat (chat! "p--ws-1")
                wt-c (str wt-a "-c")
                metered? (fn [i wt] (some #(and (:since %) (some #{wt} (:dirs %)))
                                          (rest (d/session-chat-windows (row i)))))]
            (service-job/record-chat-conversation! ["p" "p--ws-1"] "conv")
            (state/upsert-registry! wt-b {:project-name "p" :instance-id "p--ws-1" :runtime-key "ws-1" :session-name "b"})
            (state/write-session! "p--ws-1" (assoc (state/read-session "p--ws-1")
                                                   :project-dir (str wt-a "-checkout")
                                                   :members (cond-> {wt-a "a" wt-b "b"} c-stays? (assoc wt-c "c"))))
            (move! wt-a)
            (with-out-str (engine/start-session! wt-b {:runtime-key "ws-2" :session-name "b"}))
            (is (= "p--ws-2" (engine/resolve-instance-id wt-b)))
            (is (metered? "p--ws-2" wt-a))
            (is (metered? "p--ws-2" wt-b))
            (is (every? #(contains? (:conversations %) "conv") (rest (d/session-chat-windows (row "p--ws-2")))))
            (is (not (metered? "p--ws-1" wt-b)))
            (is (= [chat] (map :id (d/session-chat-enclosures (row "p--ws-2")))) "in the one Enclosure")
            (is (empty? (reap!)))))))))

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

(deftest a-moved-chat-ends-with-a-down-stamped-the-time-it-moved
  (let [opened {:session-stream {:id "a"} :chat-enclosures [{:enclosure {:id "e"} :at 50}]}
        ended  (fn [a-ends b-ends]
                 (#'reconcile/downed-chat-enclosures
                  {"a" (assoc opened :chat-ends a-ends)
                   "b" {:session-stream {:id "b"} :chat-ends b-ends}}))]
    (is (= [] (ended [{:at 100 :to "b"}] [])))
    (is (= [] (ended [{:at 100 :to "b"}] [{:at 99}])) "a down before it came is not its end")
    (is (= ["e"] (ended [{:at 100 :to "b"}] [{:at 100}])))
    (is (= ["e"] (ended [{:at 100 :to "b"}] [{:at 101}])))
    (testing "there and back at one time, it is held where it came back to until a down there"
      (is (= [] (ended [{:at 100 :to "b"}] [{:at 100 :to "a"}])))
      (is (= ["e"] (ended [{:at 100 :to "b"} {:at 100}] [{:at 100 :to "a"}]))))))

(deftest no-two-commands-on-a-session-are-given-one-time
  (run-in :shared
    (fn [{:keys [row]}]
      (let [k (client/session-key "p" "p--ws-1") ids (mapv #(str "c" %) (range 200))]
        (client/command! k "open" {:command :open-session :session {:id k :project "p" :instance-id "p--ws-1"}})
        (doseq [id ids] (client/command! k id {:command :record-chat-conversation :conversation id}))
        (is (apply < (map (:chat-conversations (row "p--ws-1")) ids)))))))
