(ns nido.session.chat-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.acp.client :as acp]
            [nido.platform.claude-accounts :as accounts]
            [nido.platform.core :as core]
            [nido.session.chat :as chat]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.preview :as preview]
            [nido.session.service-job :as service-job]))

(def ^:dynamic *home* nil)

(defonce ^:private recorded
  ;; What the fake job port was asked: [:agent request] and [:conversation opts].
  (atom []))

(def ^:private fake-port
  "The job port: every chat's agent is at one address, named so a test tells what was asked."
  {:session-key       (fn [p i] (str "session:" p "/" i))
   :chat-agent        (fn [req] (swap! recorded conj [:agent req])
                        (if (:end? req) {:ended true} {:host "chat" :port 7341 :key "k" :running? false}))
   :chat-conversation (fn [opts] (swap! recorded conj [:conversation opts]) {:answer :recorded})})

(defn- asked [] (for [[what m] @recorded :when (= :agent what)] m))

(use-fixtures :each
  (fn [t]
    (let [home (str (fs/create-temp-dir))]
      (reset! @#'chat/chats {})
      (reset! recorded [])
      (with-redefs [core/nido-home (constantly home)
                    lifecycle/runtime-of (constantly {:instance-id "x"})
                    lifecycle/session-coords (constantly {:wt-path "/wt" :instance-id "x"})
                    service-job/*port* fake-port]
        (binding [*home* home] (t)))
      (reset! @#'chat/chats {})
      (fs/delete-tree home))))

(defn- fake-acp
  "Stub the ACP client: each prompt streams `reply` to the handler and ends its turn. Returns an
   atom of what was called."
  [reply]
  (let [calls   (atom [])
        handler (atom nil)]
    {:calls calls
     :handler handler
     :redefs {#'acp/connect!      (fn [{:keys [on-message agent]}]
                                    (swap! calls conj [:connect (:dir (last (asked)))])
                                    (swap! calls conj [:agent agent])
                                    (reset! handler on-message) {:fake true})
              #'acp/new-session!  (fn [_ opts] (swap! calls conj [:new (:meta opts)]) "acp-1")
              #'acp/load-session! (fn [_ id _]
                                    (swap! calls conj [:load id])
                                    (@handler {:method "session/update"
                                               :params {:update {:sessionUpdate "user_message_chunk"
                                                                 :messageId "u0"
                                                                 :content {:type "text" :text "earlier"}}}}))
              #'acp/set-mode!     (fn [_ _ mode] (swap! calls conj [:mode mode]))
              #'acp/accepts-images? (fn [_] true)
              #'acp/prompt!       (fn [_ _ blocks]
                                    (swap! calls conj [:prompt (:text (first blocks))])
                                    (swap! calls conj [:blocks blocks])
                                    (future (@handler {:method "session/update"
                                                       :params {:update {:sessionUpdate "agent_message_chunk"
                                                                         :content {:type "text" :text reply}}}})
                                            {:stopReason "end_turn"}))
              #'acp/respond!      (fn [_ id result] (swap! calls conj [:respond id result]))
              #'acp/cancel!       (fn [_ _] (swap! calls conj [:cancel]))
              #'acp/close!        (fn [_] (swap! calls conj [:close]))}}))

(defn- within
  "Whether `pred` holds within ten seconds, polled."
  [pred]
  (let [deadline (+ (System/currentTimeMillis) 10000)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep 5) (recur))))))

(defn- await-idle
  "Wait — up to ten seconds — until the chat shows a transcript and no turn runs."
  [c]
  (within #(let [t (chat/transcript c)] (and (seq (:items t)) (not (:busy? t))))))

(defn- history-kept?
  "Whether the chat's :history-file holds the transcript this process holds for it: the turn's
   last write has landed."
  [c]
  (let [f (str (:history-file c))]
    (and (fs/exists? f)
         (= (dissoc (chat/transcript c) :busy?) (edn/read-string (slurp f))))))

(def ^:private c {:project "nido" :session "catalog-design" :name "catalog" :role :design :instructions "be brief"})

(defn- from-agent
  "Deliver `msg` as the process the chat now holds would."
  [msg]
  (let [k (#'chat/chat-key c)]
    (#'chat/on-message c k (:owner (#'chat/state k)) msg)))

(deftest a-first-send-starts-a-session-and-keeps-only-its-id
  (let [{:keys [calls redefs]} (fake-acp "done")
        turn-ends (atom 0)]
    (with-redefs-fn redefs
      (fn []
        (chat/send! (assoc c :on-turn-end (fn [_] (swap! turn-ends inc))) "hi" [{:label "row" :detail "block: row"}] [])
        (await-idle c)
        (within #(pos? @turn-ends))
        (is (= [[:user "hi"] [:agent "done"]] (map (juxt :kind :text) (:items (chat/transcript c)))))
        (is (= 1 @turn-ends) "the turn's end is told once")
        (testing "the agent runs with permissions skipped and the landing commands denied"
          (is (some #(= [:mode "bypassPermissions"] %) @calls))
          (let [meta (some #(when (= :new (first %)) (second %)) @calls)]
            (is (some #{"Bash(jj git push:*)"} (get-in meta [:claudeCode :options :disallowedTools])))
            (is (= {:append "be brief"} (:systemPrompt meta)))))
        (is (some #(= [:prompt "hi\n\n<nido-context>\n[1] row\nblock: row\n</nido-context>"] %) @calls)
            "the context goes with the words")
        (is (chat/started? c))
        (is (= "{:acp-session-id \"acp-1\", :cwd \"/wt\"}"
               (slurp (str (fs/path *home* "chats" "nido" "catalog-design" "catalog.edn"))))
            "only the session id is written down, with the directory it was started in")))))

(deftest a-refused-prompt-says-why-in-its-own-words
  (let [fails (fn [message error]
                (fn [& _] (future (throw (ex-info message {:method "session/prompt" :error error})))))
        said  (fn [prompt! listing]
                (reset! @#'chat/chats {})
                (with-redefs-fn (assoc (:redefs (fake-acp "x")) #'acp/prompt! prompt! #'accounts/listing listing)
                  (fn [] (chat/send! c "hi" [] []) (await-idle c)
                    (:text (last (filter #(= :error (:kind %)) (:items (chat/transcript c))))))))
        unsigned (fails "ACP session/prompt: Authentication required" {:code -32000 :message "Authentication required"})
        refused  "Claude did not accept this chat's sign-in: Authentication required"]
    (testing "a clutch that lists no account names the command that stores one"
      (let [text (str (said unsigned (constantly [])))]
        (is (str/starts-with? text "This clutch has no Claude account, so no agent can answer here."))
        (is (re-find #"run docker exec -i nido-\S*-cli nido container:token:add <account>" text))))
    (testing "one that lists any, spent or not, or whose list cannot be read, is not said to have none"
      (is (= refused (said unsigned (constantly [{:account "work" :current? true :in-use? true}]))))
      (is (= refused (said unsigned (constantly [{:account "work" :current? true :in-use? false :spent {:until nil :why "x"}}]))))
      (is (= refused (said unsigned (fn [_] (throw (ex-info "unreadable" {})))))))
    (testing "any other failure is its message alone"
      (is (= "ACP session/prompt: overloaded"
             (said (fails "ACP session/prompt: overloaded" {:code -32603 :message "overloaded"}) (constantly [])))))))

(defn- refusing
  "`redefs` whose prompts the agent refuses with ACP error `code` while `refused?` holds true."
  [redefs refused? code]
  (let [prompt! (get redefs #'acp/prompt!)]
    (assoc redefs
           #'accounts/listing (constantly [{:account "work" :current? true :in-use? true}])
           #'acp/prompt! (fn [& args]
                           (if @refused?
                             (future (throw (ex-info "ACP session/prompt: no" {:error {:code code :message "no"}})))
                             (apply prompt! args))))))

(deftest a-chat-whose-sign-in-is-refused-goes-on-with-a-new-agent
  ;; What an agent signs in with is fixed when its container starts, so one refused stays refused.
  (let [{:keys [calls handler redefs]} (fake-acp "done")
        refused? (atom false)
        other (assoc c :session "other")
        c     (assoc c :history-file (str (fs/path *home* "history.edn")))
        ends  (fn [] (map :chat (filter :end? (asked))))
        done  (fn [what] (count (filter #(= what (first %)) @calls)))
        said  (fn [] (map (juxt :kind :text) (:items (chat/transcript c))))
        ;; the connection's reader tells of the end of its process, as the client's does
        redefs (assoc (refusing redefs refused? -32000)
                      #'acp/close! (fn [_] (swap! calls conj [:close]) (@handler {:method "_nido/exited"})))]
    (with-redefs-fn redefs
      (fn []
        (chat/send! other "hi" [] [])
        (is (await-idle other))
        (chat/send! c "one" [] [])
        (is (await-idle c))
        (is (= [2 0 []] [(done :connect) (done :close) (ends)]))
        (reset! refused? true)
        (chat/send! c "two" [] [])
        (is (await-idle c))
        (testing "its agent is ended, and no other chat's"
          (is (= ["nido/catalog-design/catalog"] (ends)))
          (is (= 1 (done :close)))
          (is (:conn (#'chat/state (#'chat/chat-key other)))))
        (testing "the refusal is the one error, and nothing starts by itself, looked at or not"
          (is (= [:error "Claude did not accept this chat's sign-in: no"] (last (said))))
          (is (= 1 (count (filter #(= :error (first %)) (said)))))
          ((chat/subscribe! c (fn [_])))
          (Thread/sleep 200)
          (is (= [2 2] [(done :connect) (done :prompt)]) "the two agents and the two prompts from before it")
          (is (chat/started? c)))
        (reset! refused? false)
        (chat/send! c "three" [] [])
        (is (await-idle c))
        (testing "the next message is read by a new agent, in the same conversation"
          (is (= 3 (done :connect)))
          (is (= [:load "acp-1"] (last (filter #(= :load (first %)) @calls))))
          (is (= [[:user "three"] [:agent "done"]] (take-last 2 (said))))
          (is (not-any? #(= :note (first %)) (said))))))))

(deftest a-chat-refused-before-any-answer-starts-over-and-says-so
  ;; Claude Code may have kept nothing of a conversation whose first message it refused, and the
  ;; adapter answers a load of such a one that it does not exist, each time.
  (let [{:keys [calls redefs]} (fake-acp "done")
        refused? (atom true)
        notes (fn [] (filter #(= :note (:kind %)) (:items (chat/transcript c))))]
    (with-redefs-fn (refusing redefs refused? -32000)
      (fn []
        (chat/send! c "one" [] [])
        (is (await-idle c))
        (is (chat/started? c))
        (reset! refused? false)
        (chat/send! c "two" [] [])
        (is (await-idle c))
        (is (not-any? #(= :load (first %)) @calls))
        (is (= 2 (count (filter #(= :new (first %)) @calls))))
        (is (= 1 (count (notes))))
        (is (re-find #"fresh conversation" (str (:text (first (notes))))))
        (is (not (re-find #"moved" (str (:text (first (notes)))))))
        (is (= [:agent "done"] ((juxt :kind :text) (peek (:items (chat/transcript c))))))
        (testing "and goes on in that one"
          (reset! refused? true)
          (chat/send! c "three" [] [])
          (is (await-idle c))
          (reset! refused? false)
          (chat/send! c "four" [] [])
          (is (await-idle c))
          (is (= 1 (count (filter #(= :load (first %)) @calls)))))))))

(deftest a-prompt-that-fails-for-any-other-reason-keeps-its-agent
  (let [{:keys [calls redefs]} (fake-acp "done")]
    (with-redefs-fn (refusing redefs (atom true) -32603)
      (fn []
        (chat/send! c "one" [] [])
        (is (await-idle c))
        (is (:conn (#'chat/state (#'chat/chat-key c))))
        (is (not-any? #(= :close (first %)) @calls))
        (is (not-any? :end? (asked)))))))

(deftest a-send-while-a-turn-runs-is-refused
  (let [{:keys [redefs]} (fake-acp "x")
        prompted (promise)
        release  (promise)]
    (with-redefs-fn (assoc redefs #'acp/prompt! (fn [& _] (deliver prompted true)
                                                  (future (deref release 10000 nil) {:stopReason "end_turn"})))
      (fn []
        (is (true? (chat/send! c "one" [] [])))
        (is (deref prompted 10000 false) "the first turn runs")
        (is (nil? (chat/send! c "two" [] [])))
        (is (= ["one"] (map :text (filter #(= :user (:kind %)) (:items (chat/transcript c))))))
        (deliver release true)
        (await-idle c)))))

(deftest a-conversation-from-an-earlier-process-is-loaded-not-restarted
  (let [{:keys [calls redefs]} (fake-acp "again")
        f (str (fs/path *home* "chats" "nido" "catalog-design" "catalog.edn"))]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str {:acp-session-id "acp-old"}))
    (with-redefs-fn redefs
      (fn []
        (is (chat/started? c))
        (chat/send! c "and now" [] [])
        (await-idle c)
        (is (some #(= [:load "acp-old"] %) @calls))
        (is (not (some #(= :new (first %)) @calls)))
        (is (= [[:user "earlier"] [:user "and now"] [:agent "again"]]
               (map (juxt :kind :text) (:items (chat/transcript c))))
            "the history replays first, then this send")))))

(deftest a-conversation-kept-from-another-directory-starts-fresh-and-says-so
  ;; The agent keys a transcript by its directory: one moved (a split, a migration) cannot load.
  ;; One kept with no directory predates directories being kept, when the agent ran in a
  ;; session's worktree: a chat given a directory of its own (the operator) cannot resume it.
  (doseq [[c kept] [[c {:acp-session-id "acp-old" :cwd "/elsewhere"}]
                    [(assoc c :dir "/wt") {:acp-session-id "acp-old"}]]]
    (reset! @#'chat/chats {})
    (let [{:keys [calls redefs]} (fake-acp "fresh")
          f (str (fs/path *home* "chats" "nido" "catalog-design" "catalog.edn"))]
      (fs/create-dirs (fs/parent f))
      (spit f (pr-str kept))
      (with-redefs-fn redefs
        (fn []
          (is (nil? (#'chat/ensure-agent! c true)) "looking at it starts nothing")
          (chat/send! c "hello" [] [])
          (await-idle c)
          (is (not (some #(= :load (first %)) @calls)) "no load is tried where it cannot succeed")
          (is (some #(= :new (first %)) @calls))
          (is (some #(and (= :note (:kind %)) (re-find #"fresh conversation" (str (:text %))))
                    (:items (chat/transcript c)))
              "the chat says it is a fresh conversation")
          (is (= "{:acp-session-id \"acp-1\", :cwd \"/wt\"}" (slurp f))
              "the fresh one is kept, with its directory"))))))

(deftest a-permission-request-is-answered-once
  (let [{:keys [calls redefs]} (fake-acp "x")]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "go" [] [])
        (await-idle c)
        ;; The agent raises a request through the handler the chat gave it.
        (from-agent
                           {:method "session/request_permission" :id 5
                            :params {:toolCall {:title "Run it"}
                                     :options [{:optionId "allow" :name "Allow" :kind "allow_once"}]}})
        (let [item (peek (:items (chat/transcript c)))]
          (chat/answer-permission! c (:id item) "allow")
          (chat/answer-permission! c (:id item) "allow")
          (is (= 1 (count (filter #(= :respond (first %)) @calls))))
          (is (= "allow" (:answer (peek (:items (chat/transcript c)))))))))))

(deftest subscribers-hear-each-change-until-they-leave
  (let [{:keys [redefs]} (fake-acp "x")
        heard (atom 0)]
    (with-redefs-fn redefs
      (fn []
        (let [unsub (chat/subscribe! c (fn [_] (swap! heard inc)))]
          (chat/send! c "go" [] [])
          (await-idle c)
          (is (pos? @heard))
          (unsub)
          (let [n @heard]
            (chat/send! c "more" [] [])
            (await-idle c)
            (Thread/sleep 50)
            (is (= n @heard))))))))

(deftest an-agent-that-exits-mid-turn-ends-it-with-an-error
  (let [{:keys [redefs]} (fake-acp "x")
        prompted (promise)
        release  (promise)]
    (with-redefs-fn (assoc redefs #'acp/prompt! (fn [& _] (deliver prompted true)
                                                  (future (deref release 10000 nil)
                                                          (throw (ex-info "the agent process exited" {})))))
      (fn []
        (chat/send! c "go" [] [])
        (is (deref prompted 10000 false) "the turn runs")
        (from-agent {:method "_nido/exited"})
        (deliver release true)
        (within #(not (:busy? (chat/transcript c))))
        (let [t (chat/transcript c)]
          (is (false? (:busy? t)))
          (is (= :error (:kind (peek (:items t))))))))))

(deftest an-error-met-on-the-chats-behalf-reaches-its-subscribers
  (let [heard (atom nil)
        unsub (chat/subscribe! c #(reset! heard %))]
    (chat/note-error! c "the preview did not start")
    (unsub)
    (is (= [[:error "the preview did not start"]]
           (map (juxt :kind :text) (:items @heard))))
    (is (= @heard (chat/transcript c)))))

(defn- id-file [] (str (fs/path *home* "chats" "nido" "catalog-design" "catalog.edn")))

(deftest a-reset-forgets-the-conversation-and-the-next-send-starts-a-new-one
  (let [{:keys [calls redefs]} (fake-acp "done")
        heard (atom nil)]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        (chat/note! c "published")
        (let [unsub (chat/subscribe! c #(reset! heard %))]
          (is (true? (chat/reset! c)))
          (unsub))
        (is (= [] (:items (chat/transcript c))) "notes go with the conversation")
        (is (= [] (:items @heard)) "subscribers hear the empty transcript")
        (is (not (fs/exists? (id-file))))
        (is (not (chat/started? c)))
        (is (some #(= [:close] %) @calls) "the agent is stopped")
        (let [news (count (filter #(= :new (first %)) @calls))]
          (Thread/sleep 50)
          (is (= news (count (filter #(= :new (first %)) @calls))) "nothing starts before the next send")
          (chat/send! c "again" [] [])
          (await-idle c)
          (is (= (inc news) (count (filter #(= :new (first %)) @calls))))
          (is (not (some #(= :load (first %)) @calls)) "the old conversation is never loaded")
          (is (= [[:user "again"] [:agent "done"]] (map (juxt :kind :text) (:items (chat/transcript c))))))))))

(deftest a-reset-while-a-turn-runs-is-refused
  (let [{:keys [calls redefs]} (fake-acp "x")
        prompted (promise)
        release  (promise)]
    (with-redefs-fn (assoc redefs #'acp/prompt! (fn [& _] (deliver prompted true)
                                                  (future (deref release 10000 nil) {:stopReason "end_turn"})))
      (fn []
        (chat/send! c "one" [] [])
        (is (deref prompted 10000 false) "the turn runs")
        (is (nil? (chat/reset! c)))
        (is (fs/exists? (id-file)))
        (is (= ["one"] (map :text (:items (chat/transcript c)))))
        (is (not (some #(= [:close] %) @calls)))
        (deliver release true)
        (await-idle c)))))

(deftest a-reset-while-a-send-is-loading-its-conversation-is-refused
  ;; The load is held until the reset is seen waiting for it, and the turn's prompt until the reset
  ;; has answered, so the reset meets the send mid-load however the threads are scheduled.
  (let [{:keys [redefs]} (fake-acp "x")
        loading (promise)
        loaded  (promise)
        reset   (promise)
        tester  (Thread/currentThread)]
    (fs/create-dirs (fs/parent (id-file)))
    (spit (id-file) (pr-str {:acp-session-id "acp-old"}))
    (with-redefs-fn (-> redefs
                        (update #'acp/load-session! (fn [f] (fn [& args]
                                                              (deliver loading true)
                                                              (deref loaded 10000 nil)
                                                              (apply f args))))
                        (update #'acp/prompt! (fn [f] (fn [& args] (deref reset 10000 nil) (apply f args)))))
      (fn []
        (chat/send! c "and now" [] [])
        (is (deref loading 10000 false) "the send begins loading its conversation")
        (is (:busy? (chat/transcript c)) "the accepted send is busy while its conversation loads")
        ;; A reset waits for a start to finish: the load ends once the reset is blocked on it.
        (future (within #(= "BLOCKED" (str (.getState tester)))) (deliver loaded true))
        (is (nil? (chat/reset! c)) "an accepted send is not lost under a reset")
        (deliver reset true)
        (await-idle c)
        (is (fs/exists? (id-file)))))))

(deftest an-old-process-cannot-touch-the-conversation-after-it
  (let [{:keys [handler redefs]} (fake-acp "x")]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "one" [] [])
        (await-idle c)
        (let [old @handler]
          (is (true? (chat/reset! c)))
          (chat/send! c "two" [] [])
          (await-idle c)
          (old {:method "_nido/exited"})
          (is (:conn (#'chat/state (#'chat/chat-key c))) "the new process is still held")
          (is (= [[:user "two"] [:agent "x"]] (map (juxt :kind :text) (:items (chat/transcript c))))))))))

(deftest an-old-turn-that-fails-after-a-reset-cannot-end-the-new-one
  (let [{:keys [redefs]} (fake-acp "x")
        first? (atom true)
        old-prompted (promise) old-fails (promise)
        new-prompted (promise) new-ends  (promise)]
    (with-redefs-fn (assoc redefs #'acp/prompt!
                           (fn [& _] (if (compare-and-set! first? true false)
                                       (do (deliver old-prompted true)
                                           (future (deref old-fails 10000 nil)
                                                   (throw (ex-info "the old process exited" {}))))
                                       (do (deliver new-prompted true)
                                           (future (deref new-ends 10000 nil) {:stopReason "end_turn"})))))
      (fn []
        (chat/send! c "one" [] [])
        (is (deref old-prompted 10000 false) "the old turn runs")
        (from-agent {:method "_nido/exited"})
        (is (nil? (chat/reset! c)) "the old turn has not ended yet")
        (deliver old-fails true)
        (is (within #(not (:busy? (chat/transcript c)))) "the old turn ends")
        (is (true? (chat/reset! c)))
        (chat/send! c "two" [] [])
        (is (deref new-prompted 10000 false) "the new turn runs")
        (let [t (chat/transcript c)]
          (is (:busy? t) "the new turn is still running")
          (is (= [[:user "two"]] (map (juxt :kind :text) (:items t)))))
        (deliver new-ends true)
        (await-idle c)))))

(deftest the-reaper-cannot-take-a-connection-that-replaced-the-one-it-chose
  (let [{:keys [handler redefs]} (fake-acp "x")
        other {:project "nido" :session "catalog-design" :name "other"}
        k     (#'chat/chat-key c)
        long-ago (- (System/currentTimeMillis) (* 2 @#'chat/idle-ms))]
    (with-redefs-fn (assoc redefs
                           #'acp/connect! (fn [{:keys [on-message]}] (reset! handler on-message) {:conn (Object.)})
                           ;; Closing the first chat's idle process is the moment `c` is reset and
                           ;; given a new one — after the reaper chose `c`'s old connection.
                           #'acp/close! (fn [conn]
                                          (when (= :other (:which conn))
                                            (chat/reset! c)
                                            (chat/send! c "two" [] [])
                                            (await-idle c))))
      (fn []
        (chat/send! c "one" [] [])
        (await-idle c)
        (clojure.core/reset! @#'chat/chats
                             (array-map (#'chat/chat-key other) {:conn {:which :other} :last-used long-ago}
                                        k (assoc (#'chat/state k) :last-used long-ago)))
        (#'chat/reap-idle!)
        (is (:conn (#'chat/state k)) "the new process is still held")
        (is (:owner (#'chat/state k)))))))

(deftest a-process-that-exits-before-a-replayed-message-lands-ends-the-turn
  (let [{:keys [handler redefs]} (fake-acp "x")
        held (promise)
        k    (#'chat/chat-key c)]
    (fs/create-dirs (fs/parent (id-file)))
    (spit (id-file) (pr-str {:acp-session-id "acp-old"}))
    (with-redefs-fn (assoc redefs #'acp/set-mode!
                           ;; The last thing the start does: the process exits before the message
                           ;; that waited for the replay goes in — once the start has held it.
                           (fn [& _] (future (deref held 10000 nil) (@handler {:method "_nido/exited"}))))
      (fn []
        (with-redefs [chat/ensure-agent! (let [f @#'chat/ensure-agent!]
                                           (fn [& args] (let [r (apply f args)]
                                                          (deliver held true)
                                                          (within #(nil? (:conn (#'chat/state k))))
                                                          r)))]
          (chat/send! c "and now" [] [])
          (within #(and (realized? held) (not (:busy? (chat/transcript c)))))
          (is (not (:busy? (chat/transcript c))) "the chat is not left busy")
          (is (= :error (:kind (peek (:items (chat/transcript c))))))
          (is (true? (chat/reset! c)) "a reset is taken"))))))

(deftest an-old-turns-hook-cannot-write-into-the-conversation-after-it
  (let [{:keys [redefs]} (fake-acp "x")
        first? (atom true)
        hooked (promise)
        hook-ran (promise)
        old-prompted (promise) old-fails (promise)
        new-prompted (promise) new-ends  (promise)
        c' (assoc c :on-turn-end (fn [chat] @hooked (chat/note-error! chat "the old preview failed")
                                   (deliver hook-ran true)))]
    (with-redefs-fn (assoc redefs #'acp/prompt!
                           (fn [& _] (if (compare-and-set! first? true false)
                                       (do (deliver old-prompted true)
                                           (future (deref old-fails 10000 nil)
                                                   (throw (ex-info "the old process exited" {}))))
                                       (do (deliver new-prompted true)
                                           (future (deref new-ends 10000 nil) {:stopReason "end_turn"})))))
      (fn []
        (chat/send! c' "one" [] [])
        (is (deref old-prompted 10000 false) "the old turn runs")
        (from-agent {:method "_nido/exited"})
        (deliver old-fails true)
        (is (within #(not (:busy? (chat/transcript c')))) "the old turn ends")
        (is (true? (chat/reset! c')))
        (chat/send! c' "two" [] [])
        (is (deref new-prompted 10000 false) "the new turn runs")
        (deliver hooked true)
        (is (deref hook-ran 10000 false) "the old turn's hook has run")
        (let [t (chat/transcript c')]
          (is (:busy? t) "the new turn is still running")
          (is (= [[:user "two"]] (map (juxt :kind :text) (:items t)))))
        (deliver new-ends true)
        (await-idle c')))))

(deftest a-send-while-another-is-starting-its-agent-is-refused
  (let [{:keys [redefs]} (fake-acp "x")
        loading (promise)
        loaded  (promise)]
    (fs/create-dirs (fs/parent (id-file)))
    (spit (id-file) (pr-str {:acp-session-id "acp-old"}))
    (with-redefs-fn (update redefs #'acp/load-session! (fn [f] (fn [& args]
                                                                 (deliver loading true)
                                                                 (deref loaded 10000 nil)
                                                                 (apply f args))))
      (fn []
        (is (true? (chat/send! c "one" [] [])))
        (is (deref loading 10000 false) "the send begins loading its conversation")
        (is (:busy? (chat/transcript c)) "the accepted send is busy while its conversation loads")
        (is (nil? (chat/send! c "two" [] [])) "a second send cannot start while the first is starting")
        (deliver loaded true)
        (await-idle c)
        (is (= ["earlier" "one" "x"] (map :text (:items (chat/transcript c)))))))))

(deftest a-delivery-cannot-overtake-a-reset
  (let [{:keys [redefs]} (fake-acp "done")
        paused  (promise)
        go-on   (promise)
        heard   (atom nil)]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        ;; The first subscriber is slow on one delivery: the note's, made before the reset.
        (let [slow  (chat/subscribe! c (fn [t] (when (= "published" (:text (peek (:items t))))
                                                 (deliver paused true) @go-on)))
              later (chat/subscribe! c #(reset! heard %))
              noted (future (chat/note! c "published"))]
          @paused
          (let [reset (future (chat/reset! c))]
            ;; The reset has emptied the log and waits to tell it while the note's delivery runs.
            (is (within #(empty? (:items (:transcript (#'chat/state (#'chat/chat-key c))))))
                "the reset is under way before the note's delivery resumes")
            (deliver go-on true)
            @noted
            (is (true? @reset)))
          (slow) (later)
          (is (= [] (:items @heard)) "the last thing a subscriber hears is the empty log"))))))

(deftest a-send-that-fails-before-its-future-still-frees-the-chat
  (let [{:keys [redefs]} (fake-acp "x")]
    (with-redefs-fn (assoc redefs #'chat/read-acp-id (fn [_] (throw (ex-info "the id went away" {}))))
      (fn []
        (try (chat/send! c "one" [] []) (catch Throwable _ nil))
        (within #(not (:busy? (chat/transcript c))))
        (is (not (pos? (get (#'chat/state (#'chat/chat-key c)) :starting 0))) "the count is released")
        (is (true? (chat/reset! c)) "a reset is taken")))))

(deftest a-start-that-replays-after-the-send-chose-not-to-keeps-the-message
  (let [{:keys [redefs]} (fake-acp "x")
        slow? (atom false)
        prompted (promise)
        release  (promise)]
    (with-redefs-fn (assoc redefs #'acp/prompt!
                           (let [f (get redefs #'acp/prompt!)]
                             (fn [& args] (if @slow?
                                            (do (deliver prompted true)
                                                (future (deref release 10000 nil) {:stopReason "end_turn"}))
                                            (apply f args)))))
      (fn []
        (chat/send! c "one" [] [])
        (await-idle c)
        (clojure.core/reset! slow? true)
        ;; The process the chat holds exits just as the next send starts its agent: the start
        ;; loads the conversation again, after the message went in.
        (with-redefs [chat/ensure-agent! (let [f @#'chat/ensure-agent!]
                                           (fn [& args] (from-agent {:method "_nido/exited"}) (apply f args)))]
          (chat/send! c "two" [] [])
          (is (deref prompted 10000 false) "the turn's prompt goes in")
          (let [t (chat/transcript c)]
            (is (:busy? t) "the turn is running")
            (is (= "two" (:text (peek (:items t)))) "the message is after the history it replayed")
            (is (nil? (chat/reset! c)) "a reset waits for the turn"))
          (deliver release true)
          (await-idle c))))))

(deftest an-error-noted-after-one-turn-cannot-end-the-next
  (let [{:keys [redefs]} (fake-acp "x")
        first? (atom true)
        hooked (promise)
        prompted (promise)
        release  (promise)
        c' (assoc c :on-turn-end (fn [chat] (when (compare-and-set! first? true false)
                                              @hooked (chat/note-error! chat "the preview failed"))))]
    (with-redefs-fn (assoc redefs #'acp/prompt!
                           (let [f (get redefs #'acp/prompt!) n (atom 0)]
                             (fn [& args] (if (= 2 (swap! n inc))
                                            (do (deliver prompted true)
                                                (future (deref release 10000 nil) {:stopReason "end_turn"}))
                                            (apply f args)))))
      (fn []
        (chat/send! c' "one" [] [])
        (await-idle c')
        (is (true? (chat/send! c' "two" [] [])))
        (is (deref prompted 10000 false) "the second turn runs")
        (deliver hooked true)
        (is (within #(some (fn [i] (= [:error "the preview failed"] ((juxt :kind :text) i)))
                           (:items (chat/transcript c'))))
            "the first turn's hook has noted its error")
        (is (:busy? (chat/transcript c')) "the second turn still runs")
        (is (nil? (chat/reset! c')) "a reset waits for it")
        (deliver release true)
        (await-idle c')))))

(deftest a-start-failure-is-not-told-to-the-process-that-replaced-it
  (let [{:keys [redefs]} (fake-acp "x")
        loads (atom 0)]
    (fs/create-dirs (fs/parent (id-file)))
    (spit (id-file) (pr-str {:acp-session-id "acp-old"}))
    (with-redefs-fn (update redefs #'acp/load-session!
                            (fn [f] (fn [& args]
                                      (if (= 1 (swap! loads inc))
                                        ;; Someone opens the panel while the first load runs: its
                                        ;; load waits for the lock, and then starts a new process.
                                        (do (future (chat/subscribe! c (fn [_])))
                                            (Thread/sleep 50)
                                            (throw (ex-info "the first process failed to load" {})))
                                        (apply f args)))))
      (fn []
        ;; The failing send tells its failure late, after the panel's load has taken the lock.
        (with-redefs [chat/fold! (let [f @#'chat/fold!]
                                   (fn [k e] (when (= "the first process failed to load" (:text e))
                                               (Thread/sleep 200))
                                     (f k e)))]
          (chat/send! c "one" [] [])
          ;; Settled once the panel's load holds its process and the failed send's turn is over:
          ;; the failure is told under the start lock, before that load can begin.
          (is (within #(and (= 2 @loads)
                            (:conn (#'chat/state (#'chat/chat-key c)))
                            (not (:busy? (chat/transcript c)))))
              "the panel's load starts a new process and the failed send's turn ends")
          (is (= ["earlier"] (map :text (:items (chat/transcript c))))
              "the new process's conversation does not carry the old one's failure"))))))

(def ^:private png {:mime "image/png" :data "iVBORw0KGgo=" :digest "d"})

(deftest a-message-s-images-go-as-image-blocks-after-its-words
  (let [{:keys [calls redefs]} (fake-acp "a cat")]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "what is this?" [] [png])
        (await-idle c)
        (is (= [{:type "text" :text "what is this?"}
                {:type "image" :mimeType "image/png" :data "iVBORw0KGgo="}]
               (some #(when (= :blocks (first %)) (second %)) @calls)))
        (is (= [png] (:images (first (:items (chat/transcript c)))))
            "the person's message carries its image")))))

(deftest a-message-without-images-is-one-text-block
  (let [{:keys [calls redefs]} (fake-acp "ok")]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "plain" [] [])
        (await-idle c)
        (is (= [{:type "text" :text "plain"}] (some #(when (= :blocks (first %)) (second %)) @calls)))
        (is (= [] (:images (first (:items (chat/transcript c))))))))))

(deftest images-to-an-agent-that-cannot-see-them-are-not-sent
  (let [{:keys [calls redefs]} (fake-acp "x")]
    (with-redefs-fn (assoc redefs #'acp/accepts-images? (fn [_] false))
      (fn []
        (chat/send! c "look" [] [png])
        (await-idle c)
        (let [t (chat/transcript c)]
          (is (false? (:busy? t)))
          (is (= :error (:kind (peek (:items t)))))
          (is (re-find #"does not accept images" (:text (peek (:items t))))))
        (is (not (some #(= :blocks (first %)) @calls)) "nothing reached the agent")))))

(deftest a-sent-image-is-answerable-before-its-message-is-folded
  (let [{:keys [redefs]} (fake-acp "x")
        release (promise)
        fold    @#'chat/fold!]
    (with-redefs-fn (assoc redefs #'chat/fold! (fn [k e] (when (= :user (:local e)) (deref release 2000 nil)) (fold k e)))
      (fn []
        (is (true? (chat/send! c "look" [] [png])))
        (is (= png (chat/image c (:digest png))) "held from the send's acceptance")
        (deliver release true)
        (await-idle c)
        (is (= png (chat/image c (:digest png))) "then answered from the transcript")
        (is (empty? (:held (#'chat/state (#'chat/chat-key c)))) "the hold ends with the turn")))))

(deftest an-image-stays-answerable-while-its-conversation-replays
  (let [{:keys [redefs]} (fake-acp "x")
        f        (str (fs/path *home* "chats" "nido" "catalog-design" "catalog.edn"))
        entered  (promise)
        release  (promise)
        k        (#'chat/chat-key c)]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str {:acp-session-id "acp-old"}))
    (#'chat/fold! k {:local :user :text "earlier" :refs [] :images [png]})
    (with-redefs-fn (update redefs #'acp/load-session!
                            (fn [g] (fn [& args] (deliver entered true) (deref release 2000 nil) (apply g args))))
      (fn []
        (chat/send! c "and now" [] [])
        (deref entered 2000 nil)
        (is (empty? (mapcat :images (:items (chat/transcript c)))) "the transcript is replaced for the replay")
        (is (= png (chat/image c (:digest png))) "the image it showed is still answered")
        (deliver release true)
        (await-idle c)
        (is (nil? (chat/image c (:digest png))) "the hold ends with the load; the replay never held it")))))

(deftest a-chat-that-names-its-directory-runs-there-and-brings-no-session-up
  (let [{:keys [calls redefs]} (fake-acp "ok")
        upped (atom 0)
        redefs (assoc redefs
                      #'lifecycle/runtime-of (fn [& _] (swap! upped inc) nil)
                      #'lifecycle/up!        (fn [& _] (swap! upped inc) nil))]
    (with-redefs-fn redefs
      (fn []
        (testing "a directory it names is where its agent runs"
          (chat/send! (assoc c :dir (fn [_] "/the/dir")) "hi" [] [])
          (await-idle c)
          (is (some #(= [:connect "/the/dir"] %) @calls)))
        (chat/reset! c)
        (testing "a source that gives none fails the start as an error, starting no agent"
          (reset! calls [])
          (try (chat/send! (assoc c :dir (fn [_] nil)) "hi" [] []) (catch Throwable _ nil))
          (await-idle c)
          (is (not-any? #(= :connect (first %)) @calls))
          (is (some #(= :error (:kind %)) (:items (chat/transcript c)))))
        (is (zero? @upped) "no session is looked up or brought up")))))

(deftest a-sessions-chat-has-the-core-start-its-agent-and-records-its-conversation
  ;; The agent runs in a container of its own, which ends with the Session's down, and its
  ;; conversation is recorded on the Session [session-row].
  (let [{:keys [calls redefs]} (fake-acp "ok")]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (= [[:agent {:chat "nido/catalog-design/catalog" :role :design :dir "/wt" :session "nido/catalog-design"}]
                [:conversation {:session "session:nido/x" :conversation "acp-1"}]]
               @recorded)
            "the core is asked by the chat's role, directory and session alone; the conversation is the Session's")
        (is (some #(= [:agent {:host "chat" :port 7341 :key "k"}] %) @calls) "and what it answers is spoken to")))))

(deftest a-chat-given-its-own-directory-is-no-sessions
  (let [{:keys [redefs]} (fake-acp "ok")]
    (with-redefs-fn redefs
      (fn []
        (chat/send! (assoc c :dir "/the/dir" :role :operator) "hi" [] [])
        (await-idle c)
        (is (= [[:agent {:chat "nido/catalog-design/catalog" :role :operator :dir "/the/dir" :session nil}]
                [:conversation {:session nil :conversation "acp-1"}]]
               @recorded)
            "its conversation is recorded on the operator")))))

(deftest a-chat-the-core-starts-no-agent-for-says-why
  (let [{:keys [calls redefs]} (fake-acp "ok")]
    (with-redefs-fn (assoc redefs #'service-job/*port*
                           (assoc fake-port :chat-agent (fn [_] {:refused "a chat runs only in nido's runtime"})))
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (not-any? #(= :connect (first %)) @calls) "nothing is started in its place")
        (is (some #(and (= :error (:kind %)) (re-find #"only in nido's runtime" (:text %)))
                  (:items (chat/transcript c))))))))

(deftest a-reset-and-a-stop-end-the-agents-container
  (let [{:keys [redefs]} (fake-acp "ok")
        ends #(count (filter :end? (asked)))]
    (with-redefs-fn redefs
      (fn []
        (is (chat/stop! c))
        (is (= 1 (ends)) "one a dashboard since replaced left, which this one never spoke to")
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (chat/stop! c))
        (is (= 2 (ends)))
        (is (chat/started? c) "a stop keeps the conversation")
        (is (chat/reset! c))
        (is (= 3 (ends)))
        (is (not (chat/started? c)))))))

(defn- taking-over
  "`redefs` with a first connection that finds `how` (:turn or :idle), and every later one fresh."
  [redefs how]
  (let [n (atom 0) connect (get redefs #'acp/connect!)]
    (assoc redefs #'acp/connect! (fn [opts] (cond-> (connect opts) (= 1 (swap! n inc)) (assoc :took-over how))))))

(defn- keep-id! [id]
  (let [f (id-file)] (fs/create-dirs (fs/parent f)) (spit f (pr-str {:acp-session-id id :cwd "/wt"}))))

(deftest a-turn-an-earlier-dashboard-began-runs-to-its-end-and-is-then-loaded
  (let [{:keys [calls handler redefs]} (fake-acp "x")
        ended (atom 0)
        c     (assoc c :on-turn-end (fn [_] (swap! ended inc)))]
    (keep-id! "acp-old")
    (with-redefs-fn (taking-over redefs :turn)
      (fn []
        (let [unsub (chat/subscribe! c (fn [_]))]
          (is (within #(:busy? (chat/transcript c))) "looking at it finds the turn")
          (is (= [:note] (map :kind (:items (chat/transcript c)))) "and says one runs")
          (is (nil? (chat/send! c "more" [] [])) "it is a turn like any other: no send is taken")
          (is (nil? (chat/reset! c)))
          (@handler {:method "session/request_permission" :id 5
                     :params {:toolCall {:title "Run it"} :options [{:optionId "allow" :name "Allow"}]}})
          (chat/answer-permission! c (:id (peek (:items (chat/transcript c)))) "allow")
          (is (some #(= [:respond 5 {:outcome {:outcome "selected" :optionId "allow"}}] %) @calls)
              "a question it waits on is answered")
          (chat/cancel! c)
          (is (some #(= [:cancel] %) @calls) "and it can be stopped")
          (is (not-any? #(#{:new :load :prompt} (first %)) @calls) "nothing else is asked of its agent")
          (let [h @handler]
            (h {:method "_nido/turn-ended"})
            (h {:method "_nido/exited"}))
          (is (within #(pos? @ended)) "what the page does at a turn's end is done")
          (is (= 1 @ended) "once")
          (is (some #(= [:load "acp-old"] %) @calls) "its conversation is loaded again")
          (is (= [[:user "earlier"]] (map (juxt :kind :text) (:items (chat/transcript c))))
              "which is what the page then shows, and no longer that a turn runs")
          (is (not (:busy? (chat/transcript c))))
          (unsub))))))

(deftest a-turn-that-ended-with-no-dashboard-there-has-its-ends-work-done-once
  ;; round 12, nit 3. The dashboard goes while its prompt runs; the next one finds no turn.
  (let [{:keys [calls redefs]} (fake-acp "x")
        ended (atom 0)
        c     (assoc c :on-turn-end (fn [_] (swap! ended inc)))
        given (promise)
        look  (fn []
                (reset! @#'chat/chats {})
                (let [unsub (chat/subscribe! c (fn [_]))]
                  (is (within #(:conn (#'chat/state (#'chat/chat-key c)))))
                  (Thread/sleep 100)
                  (unsub)))]
    (with-redefs-fn redefs
      (fn []
        (is (not (chat/end-owed? c)))
        (with-redefs-fn {#'acp/prompt! (fn [& _] (deliver given true) (promise))}
          (fn [] (chat/send! c "hi" [] []) (is (deref given 5000 false))))
        (is (chat/end-owed? c))
        (is (= 0 @ended))
        (look)
        (is (within #(pos? @ended)) "the dashboard that follows does it")
        (is (not (chat/end-owed? c)))
        (look)
        (is (= 1 @ended) "once")
        (is (= 1 (count (filter #(= [:load "acp-1"] %) (distinct @calls)))))
        (testing "a turn that ends with its dashboard there leaves none owed"
          (chat/send! c "more" [] [])
          (await-idle c)
          (is (within #(= 2 @ended)))
          (is (not (chat/end-owed? c)))
          (look)
          (is (= 2 @ended)))
        (testing "nor does a conversation that was ended"
          (#'chat/turn-given! c)
          (chat/reset! c)
          (is (not (chat/end-owed? c))))))))

(deftest a-message-sent-as-a-turn-is-found-running-is-not-lost
  (let [{:keys [calls handler redefs]} (fake-acp "x")]
    (keep-id! "acp-old")
    (with-redefs-fn (taking-over redefs :turn)
      (fn []
        (is (chat/send! c "more" [] []))
        (is (within #(some (fn [i] (= :error (:kind i))) (:items (chat/transcript c)))) "it says it was not sent")
        (is (:busy? (chat/transcript c)) "the earlier turn still runs")
        (@handler {:method "_nido/exited"})
        (is (within #(and (not (:busy? (chat/transcript c))) (< 2 (count (:items (chat/transcript c)))))))
        (is (= [[:user "earlier"] [:user "more"]]
               (take 2 (map (juxt :kind :text) (:items (chat/transcript c))))))
        (is (not-any? #(= :prompt (first %)) @calls))))))

(deftest a-reset-as-an-earlier-dashboards-turn-ends-leaves-nothing-of-it
  ;; [old-process-cannot-touch-new]: the reset is taken before the ended turn's conversation is
  ;; loaded again, so there is nothing of it to load, to put back or to end.
  (let [{:keys [calls handler redefs]} (fake-acp "x")
        ended (atom 0)
        c     (assoc c :on-turn-end (fn [_] (swap! ended inc)))
        k     (#'chat/chat-key c)]
    (keep-id! "acp-old")
    (with-redefs-fn (taking-over redefs :turn)
      (fn []
        (chat/send! c "more" [] [])
        (is (within #(some (fn [i] (= :error (:kind i))) (:items (chat/transcript c)))))
        (locking (#'chat/start-lock k)
          (@handler {:method "_nido/turn-ended"})
          (is (chat/reset! c)))
        (Thread/sleep 300)
        (locking (#'chat/start-lock k)
          (is (= [] (vec (:items (chat/transcript c))))))
        (is (= 0 @ended))
        (is (not-any? #(= :load (first %)) @calls))
        (chat/send! c "hi" [] [])
        (is (within #(= [[:user "hi"] [:agent "x"]] (map (juxt :kind :text) (:items (chat/transcript c))))))))))

(deftest an-agent-with-no-turn-left-by-an-earlier-dashboard-is-replaced
  (let [{:keys [calls redefs]} (fake-acp "again")]
    (keep-id! "acp-old")
    (with-redefs-fn (taking-over redefs :idle)
      (fn []
        (chat/send! c "and now" [] [])
        (await-idle c)
        (is (= [nil true] (map :renew? (asked))) "the core is asked for a new one")
        (is (some #(= [:close] %) @calls))
        (is (= [[:user "earlier"] [:user "and now"] [:agent "again"]]
               (map (juxt :kind :text) (:items (chat/transcript c)))))))))

(deftest a-kept-history-that-ends-unanswered-takes-the-answer-from-the-agents
  ;; A dashboard replaced while a turn ran kept the message and not the answer.
  (let [{:keys [calls redefs]} (fake-acp "x")
        hf (str (fs/path *home* "side-chats" "c-1" "history.edn"))
        c  (assoc c :history-file hf)
        kept (fn [& items] (spit hf (pr-str {:items (vec (map-indexed #(assoc %2 :id (str "i" %1)) items))})))
        replay (fn [& updates]
                 (fn [_ _ _]
                   (doseq [[kind text] updates]
                     (#'chat/fold! (#'chat/chat-key c) {:method "session/update"
                                                        :params {:update {:sessionUpdate kind :messageId text
                                                                          :content {:type "text" :text text}}}}))))
        shown #(map (juxt :kind :text) (:items (chat/transcript c)))
        look  (fn []
                (reset! @#'chat/chats {})
                (let [unsub (chat/subscribe! c (fn [_]))]
                  (within #(:conn (#'chat/state (#'chat/chat-key c))))
                  (unsub)))]
    (keep-id! "acp-old")
    (fs/create-dirs (fs/parent hf))
    (with-redefs-fn (assoc redefs #'acp/load-session!
                           (replay ["user_message_chunk" "one"] ["agent_message_chunk" "first"]
                                   ["user_message_chunk" "two"] ["agent_message_chunk" "second"]))
      (fn []
        (kept {:kind :user :text "one" :refs [{:label "row"}]} {:kind :agent :text "first"} {:kind :user :text "two"})
        (look)
        (is (= [[:user "one"] [:agent "first"] [:user "two"] [:agent "second"]] (shown)))
        (is (= [{:label "row"}] (:refs (first (:items (chat/transcript c))))) "the rest is the kept one")
        (is (= ["i0" "i1" "i2" "i3"] (map :id (:items (chat/transcript c)))))
        (testing "a message the agent never had takes no other's answer"
          (kept {:kind :user :text "two"} {:kind :agent :text "second"} {:kind :user :text "three"})
          (look)
          (is (= [[:user "two"] [:agent "second"] [:user "three"]] (shown))))
        (testing "one that is answered, or whose error says why not, starts no agent when looked at"
          (doseq [end [{:kind :agent :text "second"} {:kind :error :text "The agent process stopped."}]]
            (reset! calls [])
            (kept {:kind :user :text "two"} end)
            (reset! @#'chat/chats {})
            ((chat/subscribe! c (fn [_])))
            (Thread/sleep 100)
            (is (empty? @calls))))))))

(deftest a-kept-answer-cut-off-half-way-is-taken-whole-from-the-agents
  ;; round 13, 12: a permission answered mid-turn is kept with what came before it, and the
  ;; dashboard goes before the turn ends
  (let [{:keys [calls redefs]} (fake-acp "x")
        ended (atom 0)
        hf (str (fs/path *home* "side-chats" "c-2" "history.edn"))
        c  (assoc c :history-file hf :on-turn-end (fn [_] (swap! ended inc)))
        kept (fn [& items] (spit hf (pr-str {:items (vec (map-indexed #(assoc %2 :id (str "i" %1)) items))})))
        said (fn [kind text] (#'chat/fold! (#'chat/chat-key c) {:method "session/update"
                                                              :params {:update {:sessionUpdate kind :messageId text
                                                                                :content {:type "text" :text text}}}}))
        shown #(map (juxt :kind :text) (:items (chat/transcript c)))
        look  (fn []
                (reset! calls [])
                (reset! @#'chat/chats {})
                (let [unsub (chat/subscribe! c (fn [_]))]
                  (Thread/sleep 300)
                  (unsub)))
        history (atom [["user_message_chunk" "two"] ["agent_message_chunk" "begun and done"]])]
    (keep-id! "acp-old")
    (fs/create-dirs (fs/parent hf))
    (with-redefs-fn (assoc redefs #'acp/load-session! (fn [_ id _] (swap! calls conj [:load id]) (run! #(apply said %) @history)))
      (fn []
        (let [cut [{:kind :user :text "two"} {:kind :agent :text "begun"} {:kind :permission :title "Run it" :chosen "allow"}
                   {:kind :note :text "main moved"}]]
          (apply kept cut)
          (#'chat/turn-given! c)
          (look)
          (is (= [[:user "two"] [:note "main moved"] [:agent "begun and done"]] (shown)))
          (is (= 1 @ended) "and its end's work is done")
          (is (not (chat/end-owed? c)))
          (look)
          (is (empty? @calls) "once: looked at again it starts no agent")
          (testing "an agent whose history holds less takes nothing away"
            (apply kept cut)
            (#'chat/turn-given! c)
            (reset! history [["user_message_chunk" "two"]])
            (look)
            (is (= [[:user "two"] [:agent "begun"]] (take 2 (shown)))))
          (testing "a load that failed is not tried again by looking"
            (kept {:kind :user :text "two"} {:kind :agent :text "begun"} {:kind :error :text "The agent did not start."})
            (#'chat/turn-given! c)
            (look)
            (is (empty? @calls))
            (kept {:kind :user :text "two"} {:kind :agent :text "begun"} {:kind :error :text "The agent did not start."}
                  {:kind :note :text "main moved"})
            (#'chat/turn-given! c)
            (look)
            (is (empty? @calls) "nor after a note")))))))

(deftest a-chat-starts-while-its-session-comes-up-again
  ;; round 14, 1: a down's mark stays until the next up has finished
  (let [{:keys [calls redefs]} (fake-acp "ok")]
    (with-redefs-fn redefs
      (fn []
        (preview/hold! "nido" "catalog-design" :down)
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (some #(= [:connect "/wt"] %) @calls))))))

(deftest the-same-words-sent-again-are-not-shown-answered-by-the-earlier-answer
  ;; round 14, 2: the kept conversation ends in "go on", its agent gone, and "go on" is sent again
  (let [{:keys [redefs]} (fake-acp "A2")
        hf (str (fs/path *home* "side-chats" "c-3" "history.edn"))
        c  (assoc c :history-file hf)
        said (fn [kind text] (#'chat/fold! (#'chat/chat-key c) {:method "session/update"
                                                              :params {:update {:sessionUpdate kind :messageId text
                                                                                :content {:type "text" :text text}}}}))
        sent (fn [answer owed?]
               (spit hf (pr-str {:items [{:kind :user :text "go on" :id "i0"} {:kind :agent :text answer :id "i1"}]}))
               (when owed? (#'chat/turn-given! c))
               (reset! @#'chat/chats {})
               (chat/send! c "go on" [] [])
               (await-idle c)
               ;; written after it reads idle: the next one's file, or its removal, would meet that write
               (within #(history-kept? c))
               (map (juxt :kind :text) (:items (chat/transcript c))))
        whole [[:user "go on"] [:agent "A1"] [:user "go on"] [:agent "A2"]]]
    (keep-id! "acp-old")
    (fs/create-dirs (fs/parent hf))
    (with-redefs-fn (assoc redefs #'acp/load-session! (fn [_ _ _] (said "user_message_chunk" "go on") (said "agent_message_chunk" "A1")))
      (fn []
        (is (= whole (sent "A1" false)))
        (is (= whole (sent "A" true)) "and an earlier answer that was cut off is made whole, above the new message")))))

(deftest a-refused-message-costs-no-answer-of-the-turn-it-met
  ;; a kept chat is sent "three" while the turn an earlier dashboard began for "two" still runs
  (let [{:keys [calls handler redefs]} (fake-acp "x")
        hf (str (fs/path *home* "side-chats" "c-4" "history.edn"))
        ended (atom 0)
        c  (assoc c :history-file hf :on-turn-end (fn [_] (swap! ended inc)))
        said (fn [kind text] (#'chat/fold! (#'chat/chat-key c) {:method "session/update"
                                                              :params {:update {:sessionUpdate kind :messageId text
                                                                                :content {:type "text" :text text}}}}))
        shown #(map (juxt :kind :text) (:items (chat/transcript c)))
        refused [:error "Not sent: the agent is still working on an earlier message."]]
    (keep-id! "acp-old")
    (fs/create-dirs (fs/parent hf))
    (doseq [looked? [false true]]
      (testing (if looked? "a page had found the turn first" "the send found the turn")
        (reset! calls [])
        (reset! ended 0)
        (reset! @#'chat/chats {})
        (spit hf (pr-str {:items [{:kind :user :text "two" :id "i0"}]}))
        (with-redefs-fn (assoc (taking-over redefs :turn)
                               #'acp/load-session! (fn [_ _ _] (said "user_message_chunk" "two") (said "agent_message_chunk" "A2")))
          (fn []
            (if looked?
              ;; the send is accepted before the page's connection finds the turn, and folds after it
              (let [connect (get redefs #'acp/connect!) n (atom 0)]
                (with-redefs-fn {#'acp/connect! (fn [opts]
                                                  (if (= 1 (swap! n inc))
                                                    (do (chat/send! c "three" [] []) (assoc (connect opts) :took-over :turn))
                                                    (connect opts)))}
                  (fn []
                    (let [unsub (chat/subscribe! c (fn [_]))]
                      (is (within #(some #{refused} (shown))))
                      (@handler {:method "_nido/exited"})
                      (is (within #(some #{[:agent "A2"]} (shown))))
                      (unsub)))))
              (do (chat/send! c "three" [] [])
                  (is (within #(some #{refused} (shown))))
                  (@handler {:method "_nido/exited"})
                  (is (within #(some #{[:agent "A2"]} (shown))))))
            (is (= [[:user "two"] [:agent "A2"] [:user "three"] refused] (shown)))
            (is (= ["i0" "i1" "i2" "i3"] (map :id (:items (chat/transcript c)))))
            (is (not-any? #(= :prompt (first %)) @calls))
            ;; the load goes on after its answer shows; the next case takes the chat away from it
            (is (within #(= 1 @ended)) "the ended turn's work is done, once")))))))

(deftest a-conversation-that-cannot-be-recorded-is-not-run
  (let [{:keys [calls redefs]} (fake-acp "ok")]
    (with-redefs-fn (assoc redefs #'service-job/*port*
                           (assoc fake-port :chat-conversation (fn [_] {:answer :unreachable :cause "down"})))
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (some #(= [:close] %) @calls) "the agent it started is stopped")
        (is (some #(= :error (:kind %)) (:items (chat/transcript c))) "and the start fails as an error")))))

(deftest a-chat-keeping-its-history-shows-it-in-a-later-process-and-after-a-move
  ;; The dashboard's history is the chat's own: kept in its :history-file, read from there by a
  ;; process that never held it, and shown above a fresh conversation where the agent cannot
  ;; resume the old one.
  (let [{:keys [calls redefs]} (fake-acp "done")
        hf (str (fs/path *home* "side-chats" "c-1" "history.edn"))
        c  (assoc c :history-file hf)]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (within #(history-kept? c)) "the turn's last write has landed")
        (is (fs/exists? hf) "the history is written to the chat's own file")
        (testing "a later process shows the kept history before any agent starts"
          (reset! @#'chat/chats {})
          (is (= [[:user "hi"] [:agent "done"]] (map (juxt :kind :text) (:items (chat/transcript c)))))
          (is (not (some #(= :load (first %)) @calls))))
        (testing "a conversation it can resume is loaded for the agent, the history left as kept"
          (reset! @#'chat/chats {})
          (chat/send! c "again" [] [])
          (await-idle c)
          (is (within #(history-kept? c)) "the turn's last write has landed")
          (is (some #(= :load (first %)) @calls))
          (is (= [[:user "hi"] [:agent "done"] [:user "again"] [:agent "done"]]
                 (map (juxt :kind :text) (:items (chat/transcript c))))
              "no replay replaces it, and the message is not put in twice"))
        (testing "moved where the agent cannot resume it, the history stays above a fresh conversation"
          (reset! @#'chat/chats {})
          (spit (str (fs/path *home* "chats" "nido" "catalog-design" "catalog.edn"))
                (pr-str {:acp-session-id "acp-1" :cwd "/elsewhere"}))
          (chat/send! c "moved" [] [])
          (await-idle c)
          (is (within #(history-kept? c)) "the turn's last write has landed")
          (let [items (:items (chat/transcript c))]
            (is (= [[:user "hi"] [:agent "done"] [:user "again"] [:agent "done"]]
                   (take 4 (map (juxt :kind :text) items))))
            (is (some #(and (= :note (:kind %)) (re-find #"fresh conversation" (str (:text %)))) items))
            (is (= [:user "moved"] ((juxt :kind :text) (last (filter #(= :user (:kind %)) items))))))
          (reset! @#'chat/chats {})
          (is (some #(re-find #"fresh conversation" (str (:text %))) (:items (chat/transcript c)))
              "…and the note is kept with it"))
        (testing "a reset forgets the kept history too"
          (await-idle c)
          (is (within #(history-kept? c)) "the turn's last write has landed")
          (chat/reset! c)
          (is (not (fs/exists? hf)))
          (reset! @#'chat/chats {})
          (is (empty? (:items (chat/transcript c)))))))))

(deftest a-note-written-while-a-kept-conversation-replays-is-kept
  ;; A load hands the agent the conversation and puts back the transcript the chat keeps; a note
  ;; written meanwhile — a publish's, said as the panel opened — is not discarded with the replay.
  (let [{:keys [redefs]} (fake-acp "done")
        hf (str (fs/path *home* "side-chats" "c-2" "history.edn"))
        c  (assoc c :history-file hf)]
    (with-redefs-fn redefs
      (fn []
        (chat/send! c "hi" [] [])
        (await-idle c)
        (is (within #(history-kept? c)) "the turn's last write has landed")
        (reset! @#'chat/chats {})
        (with-redefs-fn (update redefs #'acp/load-session!
                                (fn [g] (fn [& args] (chat/note! c "said while it replayed") (apply g args))))
          (fn []
            (chat/send! c "again" [] [])
            (await-idle c)
            (is (within #(history-kept? c)) "the replayed turn's last write has landed")))
        (let [items (:items (chat/transcript c))]
          (is (some #(and (= :note (:kind %)) (= "said while it replayed" (:text %))) items)
              (pr-str (map (juxt :kind :text) items)))
          (is (= [[:user "hi"] [:agent "done"] [:user "again"]]
                 (take 3 (map (juxt :kind :text) (remove #(= :note (:kind %)) items))))
              "the kept history is left as it was"))))))
