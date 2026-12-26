(ns nido.platform.chat-relay
  "The program of a chat's container (`nido.platform.chat`): it starts the chat's agent adapter as
   its child and passes ACP lines, unchanged, between the child's pipes and one TCP connection, the
   dashboard's.

   Every session and Job of the clutch is on its network, so a connection is nobody's until its
   first line gives the container's key: a JSON object {\"nido-relay\" 1, \"key\" k} of at most
   `hello-bytes`, whole within `hello-ms`, compared in constant time. Until then it holds nothing of
   the relay but its own thread and one of `max-unkeyed` places, the oldest of which gives way to a
   newer one, so no number of them keeps the keyed one out, and none of them displaces it. A wrong
   line is answered nothing. The right one is answered {\"nido-relay\" 1, \"fresh\" b, \"turn\" b}:
   whether it is the first, for which the agent is started, and whether a turn is running that an
   earlier one began. A connection that is neither found a conversation nobody can take up here,
   and asks the core for a new container.

   The agent is started for the first keyed connection. What happens when that connection is gone —
   its dashboard replaced — is this namespace's one rule (`due`):
   - a turn is running: it runs to its end. The agent's output is read on, so it never blocks, and
     kept nowhere: the agent's own transcript holds it. A later keyed connection takes over: it is
     told `turn` true, handed the questions the agent still waits on, may answer them and cancel the
     turn, and is told of its end ({\"method\" \"_nido/turn-ended\"}); then the agent is ended and the
     relay exits, and whoever wants the conversation starts it anew from the transcript.
   - no turn is running: it exits after `lost-ms`.
   - nobody is connected and the agent has written nothing for `silent-ms`: it exits, a turn or not.
   A connection says it is done with the line {\"nido-relay\" \"end\"}, which ends the agent and the
   relay at once.

   HIDES the framing, who holds the relay and which turn runs. `heard`, `said`, `gone` and `due` are
   pure over its state; `serve!` is the sockets, its clock and its agent handed to it."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [nido.platform.admission :as admission]
            [nido.platform.launch :as launch])
  (:import [java.io BufferedInputStream InputStream OutputStream]
           [java.net InetAddress InetSocketAddress ServerSocket Socket]
           [java.security MessageDigest]))

(def version
  "The version of what a keyed connection and the relay say to each other."
  1)

(def ^:private hello-bytes 256)
(def ^:private hello-ms 5000)
(def ^:private max-unkeyed 32)

(def lost-ms
  "How long the relay stays with no connection and no turn running."
  60000)

(def silent-ms
  "How long the relay stays with no connection while a turn runs whose agent writes nothing."
  (* 30 60 1000))

;; ── who holds it and which turn runs, pure ───────────────────────────────────
;; {:holder n      the number of the keyed connection that holds it, or nil
;;  :began n       the first one, which the agent was started for, or nil
;;  :turns #{id}   the prompts sent the agent and not answered
;;  :asks {id line} the agent's requests of the client not answered, as it wrote them
;;  :heard ms      when the agent last wrote, or was started
;;  :lost ms       since when nobody holds it
;;  :over? b       that it is to exit}

(defn ^{:malli/schema [:=> [:cat :int] :map]}
  waiting
  "A relay nobody has reached yet, at `now`. Pure."
  [now]
  {:holder nil :began nil :turns #{} :asks {} :heard now :lost now :over? false})

(defn ^{:malli/schema [:=> [:cat :map :int :int] :map]}
  taken
  "The relay once keyed connection `n` takes it at `now`, from whoever held it. Pure."
  [state n now]
  (-> state (assoc :holder n :lost nil) (update :began #(or % n)) (assoc :heard (if (:began state) (:heard state) now))))

(defn ^{:malli/schema [:=> [:cat :map :int :int] :map]}
  gone
  "The relay once connection `n` is gone at `now`: nobody's where `n` held it, else as it was. Pure."
  [state n now]
  (if (= n (:holder state)) (assoc state :holder nil :lost now) state))

(defn- turn? [state] (boolean (seq (:turns state))))

(defn- orphan?
  "Whether the connection the agent was started for is gone, so its conversation is no one's here."
  [state]
  (boolean (and (:began state) (not= (:began state) (:holder state)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] [:map [:state :map] [:pass? :boolean]]]}
  said
  "The relay once its holder sent the agent `msg` (decoded, nil where it is no JSON object): the
   state, and whether the line goes to the agent. A connection that took a running turn over may
   answer a question that still waits and cancel the turn, and nothing else: it began no
   conversation here. Pure."
  [state msg]
  (let [id (get msg "id") method (get msg "method")
        answer? (and (some? id) (nil? method))]
    (cond
      (= "end" (get msg "nido-relay")) {:state (assoc state :over? true) :pass? false}
      (nil? msg) {:state state :pass? false}
      answer? {:state (update state :asks dissoc id) :pass? (contains? (:asks state) id)}
      (orphan? state) {:state state :pass? (= "session/cancel" method)}
      (= "session/prompt" method) {:state (update state :turns conj id) :pass? true}
      :else {:state state :pass? true})))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] :string :int] [:map [:state :map] [:pass [:maybe :string]]]]}
  heard
  "The relay once its agent wrote `line` (decoded, `msg`; nil where it is no JSON object) at `now`:
   the state, and the line its holder is sent, or nil. The connection the agent was started for is
   sent every line; one that took a running turn over, the agent's questions and the turn's end,
   with which the relay is over. Pure."
  [state msg line now]
  (let [id (get msg "id") method (get msg "method")
        ask? (and (some? id) (some? method))
        ended? (and (some? id) (nil? method) (contains? (:turns state) id))
        state (cond-> (assoc state :heard now)
                ask? (assoc-in [:asks id] line)
                ended? (update :turns disj id))
        done? (and ended? (orphan? state) (not (turn? state)))]
    {:state (cond-> state done? (assoc :over? true))
     :pass (cond (nil? (:holder state)) nil
                 (not (orphan? state)) line
                 done? "{\"jsonrpc\":\"2.0\",\"method\":\"_nido/turn-ended\"}"
                 ask? line)}))

(defn ^{:malli/schema [:=> [:cat :map :int] :boolean]}
  due
  "Whether the relay is to end its agent and exit at `now`. Pure."
  [{:keys [holder lost over?] :as state} now]
  (boolean
   (or over?
       (and (nil? holder)
            (if (turn? state)
              (<= silent-ms (- now (max (:heard state) (or lost 0))))
              (<= lost-ms (- now (or lost now))))))))

;; ── the sockets ──────────────────────────────────────────────────────────────

(defn- same?
  "Whether text `a` is key `b`, in a time that says nothing of where they differ."
  [a b]
  (MessageDigest/isEqual (.getBytes (str a) "UTF-8") (.getBytes (str b) "UTF-8")))

(defn- first-line
  "The first line on `in`, of at most `hello-bytes` and whole by `deadline` (epoch ms on the
   machine's own clock), else nil."
  [^Socket s ^InputStream in deadline]
  (let [b (java.io.ByteArrayOutputStream.)]
    (loop []
      (let [left (- deadline (System/currentTimeMillis))]
        (when (pos? left)
          (.setSoTimeout s (int left))
          (let [c (.read in)]
            (cond (neg? c) nil
                  (= 10 c) (.toString b "UTF-8")
                  (<= hello-bytes (.size b)) nil
                  :else (do (.write b c) (recur)))))))))

(defn- object [line]
  (try (let [v (json/parse-string line)] (when (map? v) v)) (catch Exception _ nil)))

(defn- keyed?
  "Whether `line` is the first line of a connection that holds the key `k`."
  [line k]
  (let [m (some-> line object)]
    (boolean (and (seq k) (int? (get m "nido-relay")) (string? (get m "key")) (same? (get m "key") k)))))

(defn- write-line! [^OutputStream out line]
  (.write out (.getBytes (str line "\n") "UTF-8"))
  (.flush out))

(defn- quiet [f] (try (f) (catch Throwable _ nil)))

(defn- thread! [n f]
  (doto (Thread. ^Runnable f (str n)) (.setDaemon true) (.start)))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  serve!
  "Serve the relay on TCP `:port` (0 for any free one) of `:bind` (default every address) for the
   holder of `:key`: its agent started by `:agent!` (a function of nothing answering {:in :out :end!},
   the agent's stdin and stdout and what ends it) for the first keyed connection. `:now` is its
   clock (default the machine's), read every `:tick-ms` (default 1000) to decide whether it is over
   (`due`). Answers {:port :over :stop!}: `:over` a promise delivered once its agent is ended and its
   port closed. Throws where no key is given."
  [{:keys [port bind key agent! now tick-ms] :or {now #(System/currentTimeMillis) tick-ms 1000}}]
  (when-not (seq key) (throw (ex-info "a relay is started with its container's key" {})))
  (let [ss    (doto (ServerSocket.) (.setReuseAddress true)
                (.bind (InetSocketAddress. (InetAddress/getByName (or bind "0.0.0.0")) (int port))))
        state (atom (waiting (now)))
        lock  (Object.)
        ;; [connection number, its socket] of the holder, and the agent once started
        held  (atom nil)
        agent (atom nil)
        unkeyed (atom [])
        numbers (atom 0)
        over  (promise)
        stop! (fn []
                (locking lock
                  (swap! state assoc :over? true)
                  (quiet #(.close ss))
                  (quiet #((:end! @agent)))
                  (quiet #(.close ^Socket (second @held)))
                  (doseq [^Socket s @unkeyed] (quiet #(.close s)))
                  (deliver over true)))
        tell! (fn [line] (when-let [[n ^Socket s] @held]
                           (try (write-line! (.getOutputStream s) line)
                                (catch Exception _ (swap! state gone n (now)) (quiet #(.close s))))))
        on-agent! (fn [line]
                    (locking lock
                      (let [{st :state :keys [pass]} (heard @state (object line) line (now))]
                        (reset! state st)
                        (when pass (tell! pass)))))
        start! (fn []
                 (let [{:keys [out] :as a} (agent!)]
                   (reset! agent a)
                   (thread! "nido-relay-agent"
                            (fn []
                              (quiet #(with-open [r (java.io.BufferedReader. (java.io.InputStreamReader. ^InputStream out "UTF-8"))]
                                        (loop [] (when-let [l (.readLine r)] (on-agent! l) (recur)))))
                              ;; an agent that is gone has nothing more to relay
                              (stop!)))))
        serve-keyed! (fn [^Socket s ^InputStream in]
                       (let [n (swap! numbers inc)
                             ;; closed before the lock is asked for: a write to one that reads
                             ;; nothing holds the lock until it is
                             _ (when-let [[_ ^Socket old] @held] (quiet #(.close old)))
                             first? (locking lock
                                      (let [before @state]
                                        (swap! state taken n (now))
                                        (reset! held [n s])
                                        (write-line! (.getOutputStream s)
                                                     (json/generate-string {"nido-relay" version "fresh" (nil? (:began before)) "turn" (turn? before)}))
                                        ;; what the agent still waits on, asked again of whoever can answer
                                        (when (:began before) (doseq [l (vals (:asks before))] (tell! l)))
                                        (nil? (:began before))))]
                         (when first? (try (start!) (catch Throwable e (stop!) (throw e))))
                         (try
                           (let [r (java.io.BufferedReader. (java.io.InputStreamReader. in "UTF-8"))]
                             (loop []
                               (when-let [l (.readLine r)]
                                 (when (locking lock
                                         (when (= n (:holder @state))
                                           (let [{st :state :keys [pass?]} (said @state (object l))]
                                             (reset! state st)
                                             (when pass? (write-line! (:in @agent) l))
                                             (when (:over? st) (stop!))
                                             (not (:over? st)))))
                                   (recur)))))
                           (catch Exception _ nil)
                           (finally
                             (locking lock (swap! state gone n (now)))
                             (quiet #(.close s))))))
        greet! (fn [^Socket s]
                 (try
                   (let [in (BufferedInputStream. (.getInputStream s))
                         line (first-line s in (+ (System/currentTimeMillis) hello-ms))]
                     (swap! unkeyed (fn [v] (vec (remove #(identical? s %) v))))
                     (if (and (keyed? line key) (not (:over? @state)))
                       (do (.setSoTimeout s 0) (.setTcpNoDelay s true) (.setKeepAlive s true)
                           (serve-keyed! s in))
                       (.close s)))
                   (catch Throwable _
                     (swap! unkeyed (fn [v] (vec (remove #(identical? s %) v))))
                     (quiet #(.close s)))))]
    (thread! "nido-relay-accept"
             (fn [] (loop []
                      (when-let [s (try (.accept ss) (catch Exception _ nil))]
                        (let [[before] (swap-vals! unkeyed (fn [v] (conj (if (<= max-unkeyed (count v)) (subvec v 1) v) s)))]
                          (when (<= max-unkeyed (count before)) (quiet #(.close ^Socket (first before)))))
                        (thread! "nido-relay-connection" #(greet! s))
                        (recur)))))
    (thread! "nido-relay-clock"
             (fn [] (loop []
                      (when-not (realized? over)
                        (Thread/sleep (long tick-ms))
                        (when (locking lock (due @state (now))) (stop!))
                        (recur)))))
    {:port (.getLocalPort ss) :over over :stop! stop!}))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] :string] :map]}
  agent!
  "Start the agent `command` for the relay: once admitted, a person waiting on it
   [order-is-class-then-arrival], its lease saying it has no end of its own, as this process's own, ended with it, its environment without the
   variable `secret` names — the relay's key. {:in :out :end!}. Throws where it does not start."
  [command secret]
  ;; the wrapper marks its wait with this file, whose directory is the relay's to make
  (some-> (System/getenv "NIDO_ADMISSION_WAIT_FILE") not-empty io/make-parents)
  (let [sp (launch/start-tethered!
            (launch/argv-in nil {secret nil} (admission/wrap-command :agent-run (vec command) {:class :person :endless? true}))
            {:in :pipe :out :pipe :err :inherit})]
    (when-not (:started sp)
      (throw (ex-info (str "the agent could not be started: " (:because sp)) {})))
    {:in (:in sp) :out (:out sp)
     :end! #(when-let [h (.orElse (java.lang.ProcessHandle/of (long (:pid sp))) nil)]
              (doseq [^java.lang.ProcessHandle d (cons h (iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle h))))]
                (.destroy d)))}))
