(ns nido.acp.client-test
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.acp.client :as acp]
            [nido.platform.chat-relay :as relay])
  (:import (java.io PipedInputStream PipedOutputStream)))

(defn- fake-agent
  "Pipes standing in for an agent process. `respond` maps each request the client sends to the
   lines the agent writes back; it runs on the agent's thread."
  [respond]
  (let [to-agent   (PipedOutputStream.)
        agent-in   (PipedInputStream. to-agent)
        from-agent (PipedOutputStream.)
        client-in  (PipedInputStream. from-agent)
        w          (io/writer from-agent)
        out!       (fn [m] (locking w (.write w (str (json/generate-string m) "\n")) (.flush w)))
        seen       (atom [])]
    (future
      (doseq [line (line-seq (io/reader agent-in))]
        (let [m (json/parse-string line true)]
          (swap! seen conj m)
          (doseq [r (respond m)] (out! r)))))
    {:streams {:in to-agent :out client-in :destroy #(.close from-agent)}
     :seen seen :out! out!}))

(defn- agent-responder [m]
  (case (:method m)
    "initialize"     [{:jsonrpc "2.0" :id (:id m) :result {:protocolVersion 1
                                                         :agentCapabilities {:promptCapabilities {:image true}}}}]
    "session/new"    [{:jsonrpc "2.0" :id (:id m) :result {:sessionId "s-1"}}]
    "session/load"   [{:jsonrpc "2.0" :method "session/update"
                       :params {:sessionId "s-1" :update {:sessionUpdate "user_message_chunk"
                                                          :content {:type "text" :text "hi"}}}}
                      {:jsonrpc "2.0" :id (:id m) :result {}}]
    "session/prompt" [{:jsonrpc "2.0" :method "session/update"
                       :params {:sessionId "s-1" :update {:sessionUpdate "agent_message_chunk"
                                                          :content {:type "text" :text "ok"}}}}
                      "not json"
                      {:jsonrpc "2.0" :id (:id m) :result {:stopReason "end_turn"}}]
    "session/set_mode" [{:jsonrpc "2.0" :id (:id m) :error {:code -32602 :message "no such mode"}}]
    []))

(deftest a-conversation-round-trips
  (let [{:keys [streams seen]} (fake-agent #(remove string? (agent-responder %)))
        got (atom [])]
    (with-redefs [acp/open-process (fn [_] streams)]
      (let [conn (acp/connect! {:agent {} :on-message #(swap! got conj %)})]
        (testing "a session is created and its id returned"
          (is (= "s-1" (acp/new-session! conn {:cwd "/w" :meta {:claudeCode {:options {}}}})))
          (is (= {:claudeCode {:options {}}}
                 (:_meta (:params (first (filter #(= "session/new" (:method %)) @seen)))))))
        (testing "what the agent advertised is kept"
          (is (true? (acp/accepts-images? conn)))
          (is (false? (acp/accepts-images? {}))))
        (testing "a prompt's blocks go as given"
          @(acp/prompt! conn "s-1" [{:type "text" :text "see"} {:type "image" :mimeType "image/png" :data "AA=="}])
          (is (= [{:type "text" :text "see"} {:type "image" :mimeType "image/png" :data "AA=="}]
                 (:prompt (:params (last (filter #(= "session/prompt" (:method %)) @seen)))))))
        (testing "a prompt's updates reach the handler before its result"
          (is (= "end_turn" (:stopReason @(acp/prompt! conn "s-1" [{:type "text" :text "go"}]))))
          (is (some #(= "agent_message_chunk" (get-in % [:params :update :sessionUpdate])) @got)))
        (testing "a load replays history to the handler"
          (acp/load-session! conn "s-1" {:cwd "/w"})
          (is (some #(= "user_message_chunk" (get-in % [:params :update :sessionUpdate])) @got)))
        (testing "an error answer throws with the agent's error"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such mode"
                                (acp/set-mode! conn "s-1" "nope"))))
        (acp/close! conn)))))

(deftest an-agent-request-is-answered-by-id
  (let [{:keys [streams seen out!]} (fake-agent #(remove string? (agent-responder %)))
        got (promise)]
    (with-redefs [acp/open-process (fn [_] streams)]
      (let [conn (acp/connect! {:agent {}
                                :on-message #(when (= "session/request_permission" (:method %))
                                               (deliver got %))})]
        (out! {:jsonrpc "2.0" :id 77 :method "session/request_permission"
               :params {:sessionId "s-1" :options [{:optionId "allow" :name "Allow" :kind "allow_once"}]}})
        (is (= 77 (:id (deref got 2000 nil))))
        (acp/respond! conn 77 {:outcome {:outcome "selected" :optionId "allow"}})
        (Thread/sleep 100)
        (is (some #(and (= 77 (:id %)) (= "allow" (get-in % [:result :outcome :optionId]))) @seen))
        (acp/close! conn)))))

(deftest an-exit-fails-what-is-waiting
  (let [{:keys [streams]} (fake-agent (fn [m] (when (= "initialize" (:method m))
                                                [{:jsonrpc "2.0" :id (:id m) :result {}}])))
        exited (promise)]
    (with-redefs [acp/open-process (fn [_] streams)]
      (let [conn (acp/connect! {:agent {}
                                :on-message #(when (= "_nido/exited" (:method %)) (deliver exited true))})
            turn (acp/prompt! conn "s-1" [{:type "text" :text "go"}])]
        (Thread/sleep 100)
        ((:destroy streams))
        (is (true? (deref exited 2000 nil)))
        (is (thrown? Exception @turn))))))

(deftest initialize-does-not-time-out-while-the-process-waits-to-start-the-agent
  ;; An admission wrapper waits for memory before the adapter exists; that wait is not the agent's.
  (let [{:keys [streams out!]} (fake-agent (constantly nil))
        waiting  (atom true)
        answered (promise)]
    (with-redefs [acp/request-timeout-ms 300
                  acp/open-process       (fn [_] streams)]
      (future (deliver answered (try (acp/connect! {:agent {} :held? #(deref waiting)})
                                     (catch Throwable e e))))
      (Thread/sleep 2500)
      (is (not (realized? answered)) "held past its timeout, initialize is still waiting")
      (reset! waiting false)
      (out! {:jsonrpc "2.0" :id 1 :result {:protocolVersion 1}})
      (let [conn (deref answered 3000 ::none)]
        (is (map? conn) "answered once the agent starts, it connects")
        (when (map? conn) (acp/close! conn))))))

(defn- timer-slack-ms
  "How late this host wakes a 200ms sleep, in ms. A process at background priority on macOS (a
   core run) has its timers coalesced and wakes ~190ms late; an on-time bound that ignored it would
   read the host's lateness as the client's."
  []
  (let [t0 (System/nanoTime)]
    (Thread/sleep 200)
    (max 0.0 (- (/ (- (System/nanoTime) t0) 1e6) 200))))

(deftest await-answer-times-out-on-time
  ;; The deadline ends the wait, not the next second's reading of held?.
  (let [await-answer #'acp/await-answer
        slack        (timer-slack-ms)
        t0           (System/nanoTime)
        r            (await-answer (promise) 200 (constantly false))
        ms           (/ (- (System/nanoTime) t0) 1e6)]
    (is (= ::acp/timeout r))
    ;; Well short of the 1s poll: a process the suite runs detached has its timers coalesced by the
    ;; host, so a 200ms wait can end some 150ms late — later still where the host's slack measures more.
    (is (<= 200 ms (max 700 (+ 300 slack))) (str "a 200ms wait timed out after " ms "ms (host timer slack " slack "ms)"))))

(deftest a-slow-held-reading-past-the-deadline-times-out-at-once
  ;; [await-answer-on-time]: the clock is read after held? answers, so a reading that ends past
  ;; the deadline is the last one — held? is not read again.
  (let [await-answer #'acp/await-answer
        reads        (atom 0)
        held?        (fn [] (swap! reads inc) (Thread/sleep 300) false)
        r            (await-answer (promise) 100 held?)]
    (is (= ::acp/timeout r))
    (is (= 1 @reads) "one reading of held?, at the deadline")))

(deftest a-request-times-out-on-time
  (let [{:keys [streams]} (fake-agent (constantly nil))]
    (with-redefs [acp/request-timeout-ms 200
                  acp/open-process       (fn [_] streams)]
      (let [slack (timer-slack-ms)
            t0 (System/nanoTime)
            e  (try (acp/connect! {:agent {}}) nil (catch clojure.lang.ExceptionInfo e e))
            ms (/ (- (System/nanoTime) t0) 1e6)]
        (is (re-find #"initialize timed out" (str (ex-message e))))
        (is (<= 200 ms (max 700 (+ 300 slack))) (str "a 200ms request threw after " ms "ms (host timer slack " slack "ms)"))))))

(deftest a-connect-that-fails-destroys-its-process
  (let [{:keys [streams]} (fake-agent (constantly nil))
        destroyed (promise)]
    (with-redefs [acp/request-timeout-ms 200
                  acp/open-process       (fn [_] (assoc streams :destroy #(do ((:destroy streams))
                                                                              (deliver destroyed true))))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"initialize timed out"
                            (acp/connect! {:agent {}})))
      (is (true? (deref destroyed 1000 false)) "the process it started is not left waiting"))))

(defn- relayed
  "A relay on a free loopback port whose agent is `respond`'s (`fake-agent`), and what its agent was
   sent: {:relay :agent :seen :out!}, :agent as the core answers it."
  [respond]
  (let [{:keys [streams seen out!]} (fake-agent respond)
        r (relay/serve! {:port 0 :bind "127.0.0.1" :key "k1" :tick-ms 20
                         :agent! (fn [] {:in (:in streams) :out (:out streams) :end! (:destroy streams)})})]
    {:relay r :agent {:host "127.0.0.1" :port (:port r) :key "k1"} :seen seen :out! out!}))

(deftest a-conversation-over-a-containers-relay
  (let [{:keys [relay agent]} (relayed #(remove string? (agent-responder %)))
        exited (promise)
        conn (acp/connect! {:agent agent :on-message #(when (= "_nido/exited" (:method %)) (deliver exited true))})]
    (is (nil? (:took-over conn)) "the agent was started for it")
    (is (= "s-1" (acp/new-session! conn {:cwd "/w"})))
    (is (= "end_turn" (:stopReason (deref (acp/prompt! conn "s-1" [{:type "text" :text "go"}]) 5000 nil))))
    (acp/close! conn)
    (is (true? (deref (:over relay) 5000 false)) "closing it ends the agent and its relay")
    (is (true? (deref exited 5000 false)))))

(deftest a-second-connection-is-told-what-it-found
  (let [silent #(when-not (= "session/prompt" (:method %)) (remove string? (agent-responder %)))
        {:keys [relay agent seen out!]} (relayed silent)
        first-conn (acp/connect! {:agent agent})
        turn  (acp/prompt! first-conn "s-1" [{:type "text" :text "go"}])
        got   (atom [])]
    (while (not-any? #(= "session/prompt" (:method %)) @seen) (Thread/sleep 5))
    (let [c2 (acp/connect! {:agent agent :on-message #(swap! got conj (:method %))})]
      (is (= :turn (:took-over c2)))
      (is (thrown? Exception (deref turn 5000 nil)) "the one it replaced is closed")
      (is (= 1 (count (filter #(= "initialize" (:method %)) @seen))) "the agent is initialized once")
      (out! {:jsonrpc "2.0" :id (:id (first (filter #(= "session/prompt" (:method %)) @seen))) :result {:stopReason "end_turn"}})
      (is (true? (deref (:over relay) 5000 false)))
      (loop [n 0] (when (and (< n 500) (not (some #{"_nido/exited"} @got))) (Thread/sleep 10) (recur (inc n))))
      (is (= ["_nido/turn-ended" "_nido/exited"] @got)))))

(deftest a-container-that-never-answers-fails-the-start
  (with-redefs [acp/reach-ms 300]
    (let [{:keys [relay agent]} (relayed (constantly nil))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not answer: it did not take the key"
                            (acp/connect! {:agent (assoc agent :key "another's")})))
      ((:stop! relay))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not answer"
                            (acp/connect! {:agent agent}))))))
