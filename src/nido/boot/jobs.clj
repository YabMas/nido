(ns nido.boot.jobs
  "The job port a composition root binds for the Session band (`nido.session.service-job`): a
   Session's service Jobs opened, recorded and failed, its chat's Enclosure and a chat's
   conversations recorded, and its downs committed, through the job-client and the core client.
   bb.edn's :init installs it, lazily, in every task's process, beside the launcher's own ports
   (`nido.boot.launcher`)."
  (:require [babashka.fs :as fs]
            [nido.coordinator.agent :as agent]
            [nido.core.client :as client]
            [nido.core.domain :as domain]
            [nido.metrology.sample :as sample]))

(defn- chat-conversations
  "What Session `session`'s chat spent in `dirs` since its latest down, by conversation, model and
   kind — what its AccountingRow carries [session-row]: the Claude conversations its chat recorded
   on it and no other, and the interactive Codex conversations run in `dirs`
   (`sample/dir-codex-conversations`) — a terminal Codex names its conversation only once it runs,
   so none is recorded — never a `codex exec` one; each in the window
   `domain/session-chat-windows` gives it, so a chat that came from another Session is read from
   when that one accounted for it; so a
   headless Job run in the same directories is counted on its own row alone
   [tokens-only-from-the-store]. None where nothing could be read. `st` is the Session's state,
   read here where it is not given."
  [session dirs & [st]]
  (or (when (seq dirs)
        (try (let [claude (str (fs/path (fs/home) ".claude" "projects"))
                   codex  (str (fs/path (fs/home) ".codex" "sessions"))]
               ;; the windows hold no spend twice, so a conversation in several is their sum
               (reduce
                (partial merge-with (partial merge-with (partial merge-with +)))
                {}
                (mapcat
                 (fn [{:keys [since until conversations codex-since but-dirs] own :dirs}]
                   (let [in (vec (remove (set but-dirs) (or own dirs)))]
                     [(when (and (seq conversations) (seq in))
                        (select-keys (sample/dir-conversations claude in since until) conversations))
                      ;; A terminal Codex chat's interactive rollouts in the Session's
                      ;; directories are its chat's. With no time there was no chat, and a
                      ;; window from nothing would read every rollout the machine ever wrote.
                      (when (and codex-since (seq in))
                        (sample/dir-codex-conversations codex in codex-since until))]))
                 (domain/session-chat-windows (or st (:state (client/state session)))))))
             (catch Exception _ nil)))
      {}))

(defn- held-elsewhere
  "Those of the chat Enclosures `ids`, held on Session `session` before a down of it that ended its
   chat, that another Session holds still, as one does a chat that moved there while this one stayed
   up: that chat runs on [session-enclosure]. `st` is this Session's state before the down. All of
   them where a Session that may hold one could not be read: what is kept for a chat that has ended
   is let go of by the reaper, and what is let go of under one that runs is not had back."
  [session st ids]
  (loop [todo (domain/session-chat-others st) seen #{session} held #{}]
    (if-let [k (first (remove seen todo))]
      (let [other (try (:state (client/state k)) (catch Exception _ nil))]
        (if (nil? other)
          (vec ids)
          (recur (into (set (remove seen todo)) (domain/session-chat-others other)) (conj seen k)
                 (into held (map :id) (domain/session-chat-enclosures other)))))
      (filterv held ids))))

(defn- unread
  "The answer that the core was not reached, where `read`, its answer to a read or a command, is none
   or an error; nil where it answered."
  [read]
  (cond
    (client/unavailable? read)
    {:answer :unreachable
     :cause  (str (get-in read [:unavailable :message] "the core did not answer"))}
    (:error read)
    {:answer :unreachable :cause (pr-str (:error read))}))

(defn- without-unreceived
  "Session state `st` without the leavings nobody received (`domain/without-unreceived-leavings`):
   {:state st}, or {:unread answer} where a Session a chat left to could not be read."
  [st]
  (let [reads (into {} (map (fn [k] [k (client/state k)]))
                    (into #{} (keep #(get-in % [:moved :to])) (:chat-enclosures st)))]
    (if-let [failed (some unread (vals reads))]
      {:unread failed}
      {:state (domain/without-unreceived-leavings st (update-vals reads :state))})))

(defn- complete-moves!
  "Record on Session `session` each chat another Session's down left to it that its mover did not
   (`domain/uncarried-chats`), before a down of this one: that down's row is the last that can carry
   what such a chat spent since it left [session-row]. nil once done, or the answer that the core was
   not reached. One the core refuses is recorded already, or no longer to be."
  [session]
  (let [read (client/states (client/session-key (client/key-project session) ""))]
    (or (unread read)
        (some (fn [{:keys [key ws command]}] (unread (client/command! ws key command)))
              (filter #(= session (:ws %)) (domain/uncarried-chats (:states read)))))))

(declare command-runner)

(defn ^{:malli/schema [:=> [:cat] :map]}
  port
  "The job port, over this process's core client."
  []
  {:session-key client/session-key
   :open        agent/open-handed!
   :recorder    agent/recorder
   :fail        (fn [session job why]
                  (client/command! session (str "outcome/" session "/" job "/1")
                                   {:command :record-outcome :job job :attempt 1 :outcome :failed
                                    :detail {:reason :not-started :because (str why)}}))
   ;; no down is committed over a state that could not be read: which chat it would keep or end is
   ;; unknown, and that is never answered as none
   :down        (fn [{:keys [session dirs chat]}]
                  (let [owed  (complete-moves! session)
                        read  (client/state session)
                        st    (:state read)
                        chats (mapv :id (some-> st domain/session-chat-enclosures))
                        own   (when st (without-unreceived st))
                        a (or owed
                              (unread read)
                              (:unread own)
                              (agent/commit-session-down!
                               {:session session :chat chat :dirs dirs
                                :measured {:conversations (chat-conversations session dirs (:state own))}}))]
                    ;; which Enclosures the chat it kept, or ended, ran in, and which of them a
                    ;; down that ended it leaves running, held by another Session
                    (cond-> a
                      (and (= :committed (:answer a)) (seq chats))
                      (merge {:chats chats}
                             (when (nil? chat)
                               (when-let [held (seq (held-elsewhere session st chats))]
                                 {:held (vec held)}))))))
   ;; read after the down that left the chat to `to`, or while `from` stays up for others, which
   ;; then holds the chat's Enclosure still and is told the chat run in `dirs` is no longer its own
   :carry-chat  (fn [{:keys [from to dirs]}]
                  (let [read (client/state from)
                        own  (some-> (:state read) without-unreceived)
                        chat (some-> (:state own) (domain/session-chat-to-carry (:session to) (vec dirs)))]
                    (cond-> (or (unread read)
                                (:unread own)
                                (agent/carry-chat! (merge {:from from :to to :dirs dirs} chat)))
                      chat (assoc :chats (mapv :id (:enclosures chat))))))
   :chat-enclosure    agent/open-chat-enclosure!
   :chat-conversation agent/record-chat-conversation!
   :runner      (fn [type] (command-runner type))})

(defn- slurp-quietly [f] (try (slurp (str f)) (catch Exception _ "")))

(defn ^{:malli/schema [:=> [:cat :keyword] fn?]}
  command-runner
  "(fn [argv {:dir :env :timeout-ms :echo? :caps :cpu :on-start}]) running `argv` to its end as a Job of
   JobType `type`, in a :job Enclosure with `:caps` over its class's (a fukan check's memory cap),
   requesting `:cpu` centicores of the machine where it says (else its JobType's figure),
   opened through the job-client under the calling Job, else its clutch's :operator Owner, its
   :timeout-ms its budget; answered as platform-launch's CallResult — its exit and output, that
   its budget ended it, or that it did not start and why. Its output is echoed as it runs only
   when `:echo?` says so; `:on-start` is handed its Attempt's Started — its :enclosure — once it
   runs. What a band that may not reach the job-client is handed to run a fukan
   check, a test suite or a landing as the Job it is [jobs-by-type]."
  [type]
  (fn [argv {:keys [dir env timeout-ms echo? caps cpu on-start]}]
    (let [tmp (fs/create-temp-dir {:prefix (str "nido-" (name type) "-")})
          out (str (fs/path tmp "out"))
          err (str (fs/path tmp "err"))]
      (try
        (let [a (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :env env :job-type type
                                :caps caps :cpu cpu :on-start on-start
                                :or-operator? true :quiet? (not echo?) :fresh-log? true
                                :out-file out :err-file err
                                :budget (str (max 1 (quot (long (+ timeout-ms 999)) 1000)) "s")})]
          (case (:answer a)
            :succeeded {:exit 0 :out (slurp-quietly out) :err (slurp-quietly err)}
            :ended     (let [o (:outcome a)]
                         (cond (= :exited (:ended o)) {:exit (:exit o) :out (slurp-quietly out) :err (slurp-quietly err)}
                               (= :clock (:ended o))  {:timed-out true}
                               :else {:exit -1 :out (slurp-quietly out)
                                      :err (str "its Job ended " (name (:state a)))}))
            {:not-started true
             :message (str "its Job did not run: " (name (:answer a)) " "
                           (or (some-> (:reason a) name) (:cause a) (:because a)
                               (some-> (:refused a) name) ""))}))
        (finally (try (fs/delete-tree tmp) (catch Exception _ nil)))))))

(defn ^{:malli/schema [:=> [:cat :keyword] fn?]}
  background-runner
  "(fn [argv {:dir :caps :budget :out-file :err-file}]) starting `argv` as a Job of JobType `type`
   — opened through the job-client under the calling Job, else its clutch's :operator Owner, in a
   :job Enclosure with `:caps` over its class's, its :budget its budget — and returning at once:
   {:enclosure p :answer f}, `p` a promise delivered the Enclosure its Attempt runs in once it is
   admitted and started (nil if it never is), `f` a future of the launch's JobAnswer. Its stdout
   goes to `:out-file` as it runs. Interrupting `f` while it waits to be admitted cancels its Job.
   What a band that may not reach the job-client is handed to run a long-lived fukan verb, the
   explorer, as the Job it is [fukan-runs-as-a-capped-job]."
  [type]
  (fn [argv {:keys [dir caps budget out-file err-file]}]
    (let [enc (promise)]
      {:enclosure enc
       :answer (future
                 (try (agent/launch! {:argv (mapv str argv) :cwd (some-> dir str) :job-type type
                                      :caps caps :or-operator? true :quiet? true :fresh-log? true
                                      :out-file out-file :err-file err-file :budget budget
                                      :on-start #(deliver enc (:enclosure %))})
                      (finally (deliver enc nil))))})))
