(ns nido.session.chat
  "A conversation with a coding agent running in a session's worktree, spoken to over ACP.

   HIDES the conversation's lifetime: where its agent runs, the permission mode and deny
   list it starts under, where its ACP session id is kept, when its process is started, resumed or
   stopped, and how a change reaches whoever is watching.

   A chat is named by `{:project :session :name}`, and any map holding those three keys names it;
   the rest of the map is how to start it (`:role`, what the core starts its agent as —
   `nido.platform.chat` holds each role's directory to it; `:instructions`, appended to the agent's system prompt;
   `:id-file`, the file its ACP session id is kept in, instead of under the home's chats/;
   `:history-file`, the file its transcript is kept in, so the chat's history is read from there
   rather than replayed from the agent; `:denied`, deny rules its agent starts under on top of the
   deny list every chat has, so a caller can take tools from its agent that no other chat loses;
   `:ready!`, a function of the chat that brings its session up its caller's way before each agent
   start, in place of this namespace's own bringing it up on the project's defaults — what it
   throws is the conversation's error; or `:dir`, the directory the agent runs in instead of the
   session's worktree — or a function of the chat giving it, called before each agent start, whose
   throw is the conversation's error — bringing no session up) and what to do when a turn ends (`:on-turn-end`, a
   function of the chat). Without a `:history-file`, the only thing kept on
   disk is the ACP session id. The transcript lives in this process and is rebuilt when it is not
   there: the conversation is loaded again by id, and its history replays through the same fold.
   So a dashboard restart costs a conversation its replay time and nothing else. With one, the
   transcript is also kept there — after each message is accepted, at each turn's end and with each
   note, answer and start — and is what a process that has not held it shows; loading the
   conversation again gives the agent its history and leaves the kept transcript as it was, and a
   conversation that cannot be resumed starts fresh beneath the kept history.

   Its agent runs in a container of its own, which the core starts for the chat (`:chat-agent` of
   the job port) and which holds none of the clutch's secrets: this process, which does, only speaks
   to it. A Session's chat's container ends with the Session's down, and each conversation it starts
   or resumes is recorded on the Session, which meters its tokens from those alone; a chat given its
   own `:dir` is no Session's, its conversation recorded on the clutch's operator [session-row].

   A turn outlives this process: the agent finishes it, and the dashboard that follows finds it
   running as soon as someone looks at the chat, or sends to it. The chat is then busy, as with a
   turn of its own; it can be stopped, and a permission it waits on answered. At its end the
   conversation is loaded again, which holds that turn, and its `:on-turn-end` runs. So it does, once,
   for a turn that ended while no dashboard was there, when the conversation is next loaded.
   `end-owed?` names the chats a dashboard that starts has to look at for either.

   The agent runs with permissions skipped, as every nido session does, and is denied the commands
   that push, move main or record a landing: nothing a chat sends lands. A request for permission
   the agent still raises becomes a transcript item, answered with `answer-permission!`.

   One turn at a time: a send while a turn runs, or while an earlier send is still starting its
   agent, is refused, not queued. An agent with no turn running is ended after `idle-ms`, and the next send
   loads the conversation again.

   A conversation ends with `reset!`: its process is stopped and its id forgotten, so the next send
   starts a new one. Only the process a chat currently holds speaks for it — what an earlier
   process says, its exit included, and what a turn on it does, its `:on-turn-end` included, is
   ignored — so a stopped conversation cannot reach the one that replaced it."
  (:refer-clojure :exclude [reset!])
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.acp.client :as acp]
            [nido.acp.transcript :as transcript]
            [nido.platform.claude-accounts :as accounts]
            [nido.platform.core :as core]
            [nido.platform.runtime :as runtime]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.service-job :as service-job]))

(def ^:private denied-tools
  "What a chat's agent may not run, whatever its permission mode: the commands that push, move
   main, or land or record a landing. `bb nido:land` pushes from a process of its own, out of reach
   of the push rules, so it is denied by name; its rules match the bare verb and the verb with
   arguments but not `bb nido:land:check`, which only reads. Claude Code applies a deny rule before
   it consults the mode, so these hold with permissions skipped."
  ["Bash(jj git push:*)" "Bash(git push:*)" "Bash(command git push:*)"
   "Bash(jj bookmark set main:*)" "Bash(jj bookmark move main:*)"
   "Bash(bb nido:land:record:*)" "Bash(nido land:record:*)"
   "Bash(bb nido:land)" "Bash(bb nido:land :*)"])

(def ^:private idle-ms
  "How long an agent with no turn running is kept before it is ended."
  (* 30 60 1000))

(defonce ^:private chats
  ;; chat key -> {:transcript :conn :acp-id :owner :subs {token f} :last-used ms :loading? bool
  ;;             :turn token :sent item :loads n :held {token [Image]}}. :sent is the message of the
  ;; send whose turn it is, from its folding, or of one refused since: no history the agent holds
  ;; can answer it. :owner is the token of the process the
  ;; chat holds, set before it connects; :turn is the token of the send whose turn the chat is busy
  ;; with, from the send's acceptance to its turn's end; :loads counts the loads that replaced the
  ;; transcript. :held keeps the images a handoff carries answerable by `image` while the
  ;; transcript may lack them — a send's, from its acceptance to its turn's end, under its turn;
  ;; the replaced transcript's, while a load replays it, under the loading process's owner.
  (atom {}))

(defonce ^:private start-locks (atom {}))

(defonce ^:private notify-locks (atom {}))

(defn- chat-key [chat] (select-keys chat [:project :session :name]))

(defn- id-file
  "Where the chat's ACP session id is kept: the file its :id-file names, else under the home's
   chats/, by its name."
  [{:keys [project session name id-file]}]
  (or (some-> id-file str)
      (str (fs/path (core/nido-home) "chats" (str project) session (str name ".edn")))))

(defn- read-kept
  "What `chat` keeps of its conversation — `{:acp-session-id :cwd}` — or nil. A reset
   deletes the file without waiting for readers, so one gone between looking and reading is none,
   not a failure."
  [chat]
  (try (edn/read-string (slurp (id-file chat)))
       (catch java.io.FileNotFoundException _ nil)
       (catch java.nio.file.NoSuchFileException _ nil)))

(defn- read-acp-id
  "The kept ACP session id of `chat`, or nil."
  [chat]
  (:acp-session-id (read-kept chat)))

(defn- resumable-id
  "The kept conversation's id when `chat`'s agent can resume it in `cwd`, else nil. The agent keys
   a conversation's transcript by the directory it ran in, so one is resumed only there: one kept
   with the directory it was started in, from that directory. One kept with none was written
   before directories were kept, when every chat ran in its session's worktree: a chat that still
   does resumes it, and a chat given its own `:dir` — the operator, once a session's — does not.
   One whose agent was refused before it answered anything (`end-refused!`) is resumed nowhere: the
   agent may have kept nothing of it, and then every load of it fails."
  [chat kept cwd]
  (when (and (not (:unanswered? kept))
             (if (contains? kept :cwd) (= (:cwd kept) (str cwd)) (not (:dir chat))))
    (:acp-session-id kept)))

(defn- write-acp-id!
  "Keep `chat`'s conversation id `id`, with the directory `cwd` its agent started it in."
  [chat id cwd]
  (let [f (id-file chat)]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str {:acp-session-id id :cwd (str cwd)}))))

(defn- turn-file
  "The file that is there while a turn `chat`'s agent was given has not had its end's work done
   (`:on-turn-end`): written before the turn is, and gone once that work is taken up, so a
   dashboard that finds it with no turn running knows the turn ended while none was there."
  [chat]
  (str (id-file chat) ".turn"))

(defn- turn-given! [chat]
  (let [f (turn-file chat)] (fs/create-dirs (fs/parent f)) (spit f "")))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  end-owed?
  "Whether a turn of the chat's, begun by this dashboard or an earlier one, has not had its end's work
   done: it still runs, or ended while no dashboard was there."
  [chat]
  (fs/exists? (turn-file chat)))

(defn- do-end! [chat]
  (when-let [f (:on-turn-end chat)] (try (f chat) (catch Throwable _ nil))))

(defn- turn-ended!
  "Do what the chat's owner does at a turn's end (`:on-turn-end`), at most once: what `turn-file` says is owed is taken
   up first, so a dashboard that stops in between leaves it undone."
  [chat]
  (fs/delete-if-exists (turn-file chat))
  (do-end! chat))

(defn- state [k] (get @chats k))

(defonce ^:private history-locks (atom {}))

(defn- read-history
  "The transcript `chat` keeps in its :history-file, or nil when it keeps none."
  [{:keys [history-file]}]
  (when history-file
    (try (edn/read-string (slurp (str history-file)))
         (catch java.io.FileNotFoundException _ nil)
         (catch java.nio.file.NoSuchFileException _ nil))))

(defn- seed!
  "Put the transcript `chat` keeps in its :history-file in place, when this process holds none for
   it yet."
  [chat]
  (let [k (chat-key chat)]
    (when (and (:history-file chat) (nil? (:transcript (state k))))
      (when-let [t (read-history chat)]
        (swap! chats update k #(if (:transcript %) % (assoc % :transcript t)))))))

(defn- keep-history!
  "Write the transcript this process holds for `chat` to its :history-file — not while a load
   replays into it, nor when it holds none. A write that fails leaves the file as it was and is
   not the conversation's failure: the next one writes the whole transcript again."
  [chat]
  (when-let [f (some-> (:history-file chat) str)]
    (let [k (chat-key chat)]
      (locking (get (swap! history-locks update k #(or % (Object.))) k)
        (let [{:keys [transcript loading?]} (state k)]
          (when (and transcript (not loading?))
            (try (fs/create-dirs (fs/parent f))
                 (spit (str f ".tmp") (pr-str (dissoc transcript :busy?)))
                 (fs/move (str f ".tmp") f {:replace-existing true :atomic-move true})
                 (catch java.io.IOException _ nil))))))))

(declare published)

(defn- notify!
  "Tell every subscriber the chat's transcript as it stands. Deliveries for one chat run one at a
   time, each reading the state once it holds the chat's turn, so no subscriber is told an older
   transcript after a newer one — a reset's empty log is never followed by the log it discarded."
  [k]
  (locking (get (swap! notify-locks update k #(or % (Object.))) k)
    (let [{:keys [subs loading?] :as s} (state k)
          transcript (published s)]
      (when-not loading?
        (doseq [f (vals subs)] (try (f transcript) (catch Throwable _ nil)))))))

(def ^:private ^:dynamic *owner*
  "The process on whose behalf the running code changes chat state: every change is applied only
   while the chat still holds it. Bound for a process's messages and for everything a turn does
   once its process is known — the caller's `:on-turn-end` included, so what that writes through
   `note!` or `note-error!` cannot reach a conversation that replaced the turn's. `::any` outside."
  ::any)

(defn- change!
  "Apply `f` to the chat's state — unless `*owner*` names a process the chat no longer holds,
   decided in the same swap that applies it — and tell subscribers when the transcript changed.
   True when applied."
  [k f]
  (let [owner *owner*
        [before after] (swap-vals! chats (fn [m] (if (or (= ::any owner)
                                                         (identical? owner (get-in m [k :owner])))
                                                   (update m k f)
                                                   m)))]
    (when-not (and (identical? (get-in before [k :transcript]) (get-in after [k :transcript]))
                   (identical? (get-in before [k :turn]) (get-in after [k :turn])))
      (notify! k))
    (not (identical? before after))))

(defn- fold! [k event]
  (change! k (fn [s] (update s :transcript #(transcript/fold (or % (transcript/empty-transcript)) event)))))

(defn- working?
  "Whether the chat `s` is busy with a turn: a send was accepted and its turn has not ended. Only
   that send sets and clears it — nothing folded into the transcript does, so an error noted from
   outside the turn cannot end it. While it is set nothing else may start or end a conversation —
   no second send, no reset — so whatever the send writes lands on the conversation it was sent to."
  [s]
  (some? (:turn s)))

(defn- published
  "The chat's transcript as subscribers and readers see it: busy exactly while the chat is
   `working?`, whatever the items folded into it last said."
  [s]
  (assoc (or (:transcript s) (transcript/empty-transcript)) :busy? (working? s)))

(def ^:private turn-still-runs
  ;; What the transcript says while one runs.
  "A turn begun before the dashboard was replaced is still running. Its answer shows here when it ends.")

(declare turn-over!)

(defn- on-message
  "A message from the process `owner` started. Ignored once the chat holds another process, or
   none — a stopped conversation never speaks for the one after it. The end of a turn an earlier
   dashboard began, or of the process that ran it, is `turn-over!`'s."
  [chat k owner msg]
  (binding [*owner* owner]
    (case (if (and (#{"_nido/exited" "_nido/turn-ended"} (:method msg)) (identical? owner (:turn (state k))))
            ::turn-over
            (:method msg))
      ::turn-over (turn-over! chat owner)
      "_nido/exited" (change! k (fn [s]
                                  (cond-> (dissoc s :conn :acp-id :owner)
                                    (working? s)
                                    (update :transcript transcript/fold
                                            {:local :error :text "The agent process stopped."}))))
      (fold! k msg))))

(defn- session-meta [chat]
  (cond-> {:claudeCode {:options {:disallowedTools (into denied-tools (:denied chat))}}}
    (:instructions chat) (assoc :systemPrompt {:append (:instructions chat)})))

(defn- session-of
  "[project instance-id] of the Session whose chat `chat` is — the runtime its session is up on,
   or would come up on — or nil for a chat given its own `:dir`, which is no Session's."
  [{:keys [project session dir]}]
  (when-not dir
    [project (:instance-id (lifecycle/session-coords session {:project (name project)}))]))

(defn- worktree!
  "Where the chat's agent runs: the chat's `:dir` when it has one — a directory, or a function of
   the chat giving one; giving none fails the start, bringing no session up — else its session's
   worktree, with the session brought up first: by the
   chat's `:ready!` when it has one, else by this namespace when the session is down or does not
   exist, a warning of that start noted in the transcript."
  [{:keys [project session ready! dir] :as chat}]
  (if dir
    (or (if (fn? dir) (dir chat) dir)
        (throw (ex-info "This chat has no directory to run its agent in." {:chat (select-keys chat [:project :session :name])})))
    (let [opts {:project (name project)}]
      (cond
        ready!                                     (ready! chat)
        (not (lifecycle/runtime-of session opts))  (when-let [w (:warning (lifecycle/up! session opts))]
                                                     (fold! (chat-key chat) {:local :note :text (str "Note: " w)})))
      (:wt-path (lifecycle/session-coords session opts)))))

(defn- start-lock [k] (get (swap! start-locks update k #(or % (Object.))) k))

(defn- error-of
  "What the agent answered a request that failed with `e`: its ACP error, or nil."
  [e]
  (:error (ex-data (or (when (instance? java.util.concurrent.ExecutionException e) (ex-cause e)) e))))

(defn- refused?
  "Whether failure `e` is the agent saying that it is not signed in: ACP's error -32000."
  [e]
  (= -32000 (:code (error-of e))))

(defn- words-of
  "What the transcript says of failure `e`: its message, or that of the failure a future wrapped.
   Where the agent answered that it is not signed in (`refused?`), whether the clutch lists
   a Claude account decides the words, and one whose list cannot be read is not said to have none."
  [e]
  (let [e (or (when (instance? java.util.concurrent.ExecutionException e) (ex-cause e)) e)
        {:keys [message]} (error-of e)]
    (cond
      (not (refused? e)) (or (ex-message e) (str e))
      (= [] (try (accounts/listing (System/currentTimeMillis)) (catch Exception _ nil)))
      (str "This clutch has no Claude account, so no agent can answer here. To store one, on the machine the clutch runs on, run "
           (runtime/typed-nido (str (System/getenv "NIDO_CLUTCH")) "-i")
           " container:token:add <account> and paste the token `claude setup-token` prints.")
      :else (str "Claude did not accept this chat's sign-in: " message))))

(defn- failed!
  "Put the failure `e` of a start in the chat's transcript and throw it on, marked as told. Called
   only under the chat's start lock, by the start that failed, so it lands on the conversation
   whose process failed: no other start can come between the failure and its telling."
  [k e]
  (let [text (words-of e)]
    (fold! k {:local :error :text text})
    (throw (ex-info text {::told true} e))))

(defn- untold
  "A failure for its catcher to tell, or nil when the start that failed has told it already."
  [e]
  (when-not (::told (ex-data e)) e))

(defn- replied-tail
  "The items of transcript `t` after its last message of the person's that are the agent's."
  [t]
  (remove #(#{:note :error :permission} (:kind %))
          (reduce (fn [acc i] (if (= :user (:kind i)) [] (conj acc i))) [] (:items t))))

(defn- last-message [t] (last (filter #(= :user (:kind %)) (:items t))))

(defn- unanswered?
  "Whether transcript `t` ends in a message of the person's with nothing of the agent's after it, nor
   an error saying why: what a dashboard that was replaced while the turn ran kept."
  [t]
  (let [after (reduce (fn [acc i] (if (= :user (:kind i)) [] (some-> acc (conj i)))) nil (:items t))]
    (boolean (and after (every? #(#{:note :permission} (:kind %)) after)))))

(defn- failed?
  "Whether an error follows transcript `t`'s last message of the person's."
  [t]
  (boolean (some #(= :error (:kind %)) (take-while #(not= :user (:kind %)) (reverse (:items t))))))

(defn- named-by-place [items] (vec (map-indexed (fn [i item] (assoc item :id (str "i" i))) items)))

(defn- answered-from
  "The kept transcript `kept` with what its last message was answered taken from `replayed`, the
   agent's own history, where that ends in the same message, else as it is: where it holds none
   (`unanswered?`), and where the turn's end is `owed?` (`end-owed?`), so that what it holds may be
   the answer's beginning alone — unless the agent's history holds less. Less is fewer items, and a
   subagent's own steps are items the replay may leave out: a cut answer that used one can stay cut.
   Its notes stay, before the answer. What stands from `sent` on, the message of a send under way,
   is no part of what is compared, and follows as it is. Items are named by their place."
  [whole replayed owed? sent]
  (let [[old new] (split-with #(not (and sent (identical? sent %))) (:items whole))
        kept (assoc whole :items (vec old))
        mine (replied-tail kept) theirs (replied-tail replayed)]
    (if (and (or (unanswered? kept) (and owed? (<= (count mine) (count theirs))))
             (last-message kept)
             (= (some-> (:text (last-message kept)) str/trim)
                (some-> (:text (last-message replayed)) str/trim)))
      (let [from  (count (take-while #(not (identical? (last-message kept) %)) (:items kept)))
            [before after] (split-at (inc from) (:items kept))
            keep? #(and (#{:note :error} (:kind %)) (not= turn-still-runs (:text %)))]
        (assoc kept :items (named-by-place (concat (remove #(or (= :permission (:kind %)) (= turn-still-runs (:text %))) before)
                                                   (filter keep? after) theirs new))))
      whole)))

(defn- unloaded-items
  "The items of `transcript` when nothing has been loaded, sent or failed into it — every one a note
   this process wrote outside any turn (`note!`), empty when it has none — else nil. A failed load
   leaves an error, so a panel opened after it does not load again."
  [transcript]
  (let [items (vec (:items transcript))]
    (when (every? #(= :note (:kind %)) items) items)))

(defn- reloaded
  "The transcript a load that replaced `replaced` leaves, given `replayed`, what the load folded —
   the agent's history and the notes and errors this process wrote outside any turn while it ran,
   which are the only notes or errors it holds. A chat that keeps its transcript (`kept?`, and
   `replaced` is it) keeps `replaced`, with an answer it missed, whole or in part (`answered-from`,
   told whether the turn's end is `owed?` and the message being `sent`); one that does not takes the replay. Either way every note and error written while the
   load ran goes in again after it, and so do the notes `replaced` held when nothing had been
   loaded into it (`unloaded-items`), which the agent's history never held."
  [kept? replaced replayed owed? sent]
  (let [during (filter #(#{:note :error} (:kind %)) (:items replayed))
        refold (fn [t items] (reduce transcript/fold t (for [{:keys [kind text]} items] {:local kind :text text})))]
    (if kept?
      (refold (answered-from (or replaced (transcript/empty-transcript)) replayed owed? sent) during)
      (refold replayed (unloaded-items replaced)))))

(defn- agent-request
  "What the core is asked for `chat`'s agent running in `cwd`: which chat, its role, its directory
   and, for a Session's, the session."
  [{:keys [project session name role dir]} cwd]
  {:chat (str (some-> project clojure.core/name) "/" session "/" name) :role role :dir (str cwd)
   :session (when-not dir (str (clojure.core/name project) "/" session))})

(defn- end-agent!
  "End `chat`'s agent's container, whatever it does, whether or not this process speaks to it. One
   the core does not end ends by itself, once nobody is connected to it."
  [chat]
  (try (service-job/chat-agent! (assoc (agent-request chat nil) :end? true)) (catch Throwable _ nil))
  nil)

(defn- connect-agent!
  "A connection to `chat`'s agent in `cwd`, spoken for by `owner`: the one the core starts for it,
   or — `:took-over` :turn — one that still runs a turn an earlier dashboard began. One that runs
   with no turn holds a conversation nobody can take up, so it is ended and another started."
  [chat cwd owner]
  (let [k (chat-key chat)
        connect (fn [req]
                  (let [{:keys [wait] :as a} (service-job/chat-agent! req)]
                    ;; its agent waits for memory in its container, which marks the wait with this
                    ;; file; initialize's timeout does not run while it is there
                    (acp/connect! {:agent (select-keys a [:host :port :key])
                                   :held? #(boolean (and wait (fs/exists? wait)))
                                   :on-message #(on-message chat k owner %)})))
        req  (agent-request chat cwd)
        conn (connect req)]
    (if (= :idle (:took-over conn))
      (do (acp/close! conn) (connect (assoc req :renew? true)))
      conn)))

(defn- still-working []
  (ex-info "Not sent: the agent is still working on an earlier message." {}))

(defn- hold!
  "Make `conn`, on conversation `acp-id`, the connection `chat` holds for the process `owner`, `more`
   merged into its state; throws where that process stopped while it started."
  [k owner conn acp-id more]
  (let [[_ after] (swap-vals! chats (fn [m] (if (identical? owner (get-in m [k :owner]))
                                             (update m k merge {:conn conn :acp-id acp-id} more)
                                             m)))]
    (when-not (identical? conn (get-in after [k :conn]))
      (throw (ex-info "The agent process stopped." {})))))

(defn- ensure-agent!
  "The chat's connection, ACP session id and the token of the process holding them, having the core
   start the agent — and loading the conversation, when one was started before in the directory it
   runs in now (`resumable-id`) — if this process speaks to none. A conversation kept from another
   directory, one a split or a migration moved, cannot be resumed there: the start begins a fresh
   one in its place and says so in the transcript. Where a turn a dashboard since replaced began
   still runs, the chat is busy with that turn, as with one of its own, until it ends
   (`turn-over!`), and this throws, saying so. Serialised per chat, so two sends cannot start two
   agents, and a reset waits for a start to finish. With `load-only?`, a chat with no conversation
   it can resume starts nothing and answers nil. A process that exits before it is held is not
   held, and the start throws. A start that throws has already put its failure in the transcript,
   under the lock (`failed!`)."
  ([chat] (ensure-agent! chat false))
  ([chat load-only?]
   (seed! chat)
   (let [k (chat-key chat)]
     (locking (start-lock k)
      (try
       (or (when-let [{:keys [conn acp-id owner turn]} (state k)]
             (when conn
               ;; the turn an earlier dashboard began, taken over while this send waited for the lock
               (when (and (identical? owner turn) (not load-only?)) (throw (still-working)))
               [conn acp-id owner]))
           (when-let [cwd (when (or (not load-only?) (read-acp-id chat)) (worktree! chat))]
            (when (or (not load-only?) (resumable-id chat (read-kept chat) cwd))
             (let [owner  (Object.)
                   _      (swap! chats update k assoc :owner owner)
                   conn   (connect-agent! chat cwd owner)
                   meta   (session-meta chat)
                   kept   (read-kept chat)
                   known  (resumable-id chat kept cwd)]
              (if (= :turn (:took-over conn))
                (do
                  (hold! k owner conn known {:turn owner :last-used (System/currentTimeMillis)})
                  (fold! k {:local :note :text turn-still-runs})
                  (when-not load-only?
                    (throw (still-working))))
                (let [;; Whether the chat keeps its transcript in its :history-file: then the one this
                      ;; process holds is what a load gives the agent and leaves as it is.
                      kept-t? (some? (read-history chat))
                      acp-id (if known
                               ;; The replay is the whole conversation, so it is folded into an
                               ;; empty transcript, and subscribers hear once, when it is done. What the
                               ;; transcript held is read from the swap that empties it, so no note falls
                               ;; between the reading and the emptying; and one written while the replay
                               ;; runs is folded into the replay's transcript, which holds no note of the
                               ;; agent's — both are put back in `reloaded`.
                               (let [[before] (swap-vals! chats update k #(cond-> (-> %
                                                                                      (assoc-in [:held owner]
                                                                                                (into [] (mapcat :images) (:items (:transcript %))))
                                                                                      (assoc :loading? true
                                                                                             :transcript (transcript/empty-transcript)))
                                                                            (not (and kept-t? (:transcript %)))
                                                                            (update :loads (fnil inc 0))))
                                     replaced (get-in before [k :transcript])
                                     kept?    (and kept-t? (some? replaced))
                                     sent     (get-in before [k :sent])
                                     owed?    (end-owed? chat)]
                                   (try (acp/load-session! conn known {:cwd cwd :meta meta}) known
                                        (finally (swap! chats update k #(-> % (assoc :loading? false)
                                                                            (update :held dissoc owner)
                                                                            (update :transcript (fn [replayed] (reloaded kept? replaced replayed owed? sent)))))
                                                 (notify! k)
                                                 (keep-history! chat))))
                               (let [id (acp/new-session! conn {:cwd cwd :meta meta})]
                                 (write-acp-id! chat id cwd)
                                 (when (:acp-session-id kept)
                                   (fold! k {:local :note
                                             :text (str (if (:unanswered? kept)
                                                          "Claude's sign-in was refused before it answered anything here"
                                                          "This conversation was moved from where its agent kept it, so the agent cannot resume it here")
                                                        ": this is a fresh conversation, and the agent remembers nothing said before.")})
                                   (keep-history! chat))
                                 id))]
                  ;; a Session's chat's conversation is recorded on the Session, any other's on the
                  ;; clutch's operator [session-row]
                  (try (service-job/record-chat-conversation! (session-of chat) acp-id)
                       (catch Throwable e (acp/close! conn) (throw e)))
                  (acp/set-mode! conn acp-id "bypassPermissions")
                  ;; A process that exited while it started is no longer the chat's: it is not held.
                  (hold! k owner conn acp-id {:unanswered? (not known)})
                  [conn acp-id owner]))))))
       (catch Throwable e (failed! k e)))))))

(defn- end-refused!
  "End `chat`'s agent, the process `owner`, which answered its prompt that it is not signed in. What it
   signs in with is fixed when its container starts, so the next send starts another, which goes on
   with the conversation — or, where no agent has answered in it, begins a fresh one and says so
   (`resumable-id`). Called within the turn, which keeps every other start and end out. Answers
   whom the rest of the turn speaks for, so that the ended process no longer does."
  [chat owner]
  (let [k (chat-key chat) after (Object.)]
    (locking (start-lock k)
      (let [[before] (swap-vals! chats (fn [m] (if (identical? owner (get-in m [k :owner]))
                                                 (update m k #(-> % (dissoc :conn :acp-id) (assoc :owner after)))
                                                 m)))
            {:keys [conn unanswered?] :as s} (get before k)]
        (if (identical? owner (:owner s))
          (do (when unanswered? (spit (id-file chat) (pr-str (assoc (read-kept chat) :unanswered? true))))
              (try (acp/close! conn) (catch Throwable _ nil))
              (end-agent! chat)
              after)
          owner)))))

(defn- turn-over!
  "The turn an earlier dashboard began for `chat`, held by `owner`, has ended, and its agent with
   it: the chat is no longer busy, its conversation is loaded again, which holds the turn, and its
   `:on-turn-end` runs. What was sent and refused while it ran goes in again after it. Once, off the
   thread that heard it, and none of it where the conversation was reset first (`reset!`)."
  [chat owner]
  (let [k (chat-key chat)
        ours? (fn [m] (identical? owner (get-in m [k :owner])))
        ;; stands in the chat's state until the end's work is taken up; a reset takes it out
        ending (Object.)
        ;; the items without the note that a turn runs; `:sent`, by now the message refused, stays the
        ;; item it was, so the load compares what stands before it (`answered-from`)
        settled (fn [{:keys [sent transcript] :as s}]
                  (let [items (remove #(= turn-still-runs (:text %)) (:items transcript))
                        named (named-by-place items)]
                    (assoc s :transcript (assoc transcript :items named)
                             :sent (some (fn [[was now]] (when (identical? was sent) now)) (map vector items named)))))
        [before] (swap-vals! chats (fn [m]
                                     (if (ours? m)
                                       (update m k #(-> (settled (dissoc % :conn :acp-id :owner :turn))
                                                        (assoc :ending ending)
                                                        ;; what was asked of the person meanwhile is the turn's own
                                                        (cond-> (not (:history-file chat)) (assoc :transcript (transcript/empty-transcript)))))
                                       m)))]
    (when (ours? before)
      (future
        (binding [*owner* ::any]
          (some-> (get-in before [k :conn]) acp/close!)
          ;; under the lock a reset takes, so it comes wholly before this or wholly after
          (when-let [[now-held] (locking (start-lock k)
                                  (when (identical? ending (:ending (state k)))
                                    (try (ensure-agent! chat true) (catch Throwable _ nil))
                                    (when-not (:history-file chat)
                                      (doseq [{:keys [kind text refs images]} (get-in before [k :transcript :items])
                                              :when (#{:user :error} kind)]
                                        (fold! k (cond-> {:local kind :text text} (= :user kind) (assoc :refs refs :images images)))))
                                    (swap! chats update k dissoc :ending)
                                    (notify! k)
                                    (fs/delete-if-exists (turn-file chat))
                                    [(:owner (state k))]))]
            ;; what the end's work writes reaches no conversation that has since replaced this one
            (binding [*owner* now-held] (do-end! chat))))))))

(defn- ended-unattended!
  "Do the end's work of a turn that ended while no dashboard was there, at most once — what is owed is
   forgotten before the work is done, so a dashboard that stops in between leaves it undone: called with what a load
   found (`ensure-agent!`), it does nothing where that found a turn running, where a send was taken
   since — whose own end does it — or where none is owed (`turn-file`)."
  [chat [_ _ owner :as loaded]]
  (let [k (chat-key chat)]
    (when (and loaded
               ;; a send gives its turn only once it has had this lock, after it is counted as working
               (locking (start-lock k) (and (not (working? (state k))) (fs/delete-if-exists (turn-file chat)))))
      (binding [*owner* owner] (do-end! chat)))))

(defn- reap-idle! []
  (let [now   (System/currentTimeMillis)
        idle? (fn [{:keys [last-used] :as s}]
                (and (not (working? s)) (> (- now (or last-used now)) idle-ms)))]
    (doseq [[k {:keys [conn]}] @chats
            :when conn]
      ;; Decided in the swap: the connection seen above may since have been reset and replaced.
      (let [[before after] (swap-vals! chats (fn [m] (let [s (get m k)]
                                                       (if (and (identical? conn (:conn s)) (idle? s))
                                                         (update m k dissoc :conn :acp-id :owner)
                                                         m))))]
        (when-not (identical? before after)
          (acp/close! conn))))))

(defonce ^:private reaper
  (delay (doto (Thread. #(loop [] (Thread/sleep 60000) (try (reap-idle!) (catch Throwable _ nil)) (recur))
                        "chat-reaper")
           (.setDaemon true)
           (.start))))

(defn ^{:malli/schema [:=> [:cat :map] :Conversation]}
  transcript
  "The chat's transcript as it stands in this process: for a conversation not yet opened here,
   the one the chat keeps in its :history-file, else empty even when one exists on disk — the
   first send loads it."
  [chat]
  (seed! chat)
  (published (state (chat-key chat))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  image
  "The Image with `digest` the chat's transcript shows, or one a handoff holds while the transcript
   lacks it — a send's images from its acceptance to its turn's end, and the images of a
   transcript a load is replaying — or nil. Nothing outlives its handoff: what the conversation
   no longer shows is answered only while that handoff runs."
  [chat digest]
  (seed! chat)
  (let [s (state (chat-key chat))]
    (some #(when (= digest (:digest %)) %)
          (concat (mapcat :images (:items (:transcript s))) (mapcat val (:held s))))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  started?
  "Whether the chat's conversation has been started — here, or by an earlier process whose
   conversation is kept by id."
  [chat]
  (boolean (or (:conn (state (chat-key chat))) (read-acp-id chat))))

(defn ^{:malli/schema [:=> [:cat :map :string [:sequential :map] [:sequential :map]] :any]}
  send!
  "Send the person's `text`, with the references it came with — each `{:label :detail}`, in the
   order the person numbered them, possibly none — and its `images`, each a trusted
   `{:mime :data :digest}`, possibly none; return at once. The message, the agent's reply and the
   turn's end each reach subscribers as they happen. Images go only to an agent that advertised it
   accepts them; to any other the turn ends with an error saying so, and nothing is sent. Refused — nil, and nothing
   changes — while a turn is running or a send accepted before it has not begun its turn."
  [chat text refs images]
  (seed! chat)
  (let [k    (chat-key chat)
        turn (Object.)
        ;; Accepted with its images held, so they stay answerable from before the caller lets go
        ;; of them until the turn ends, whatever the transcript holds meanwhile.
        [before] (swap-vals! chats (fn [m] (if (working? (get m k))
                                             m
                                             (-> m (assoc-in [k :turn] turn)
                                                 (assoc-in [k :held turn] (vec images))))))]
    (when-not (working? (get before k))
      ;; Everything after the send is accepted runs in the future, inside the one scope whose
      ;; `finally` ends the turn, so nothing between its start and its end can skip the end.
      (future
        ;; While the turn is the chat's no reset and no other send is taken, so a failure to start
        ;; lands on this conversation; from the moment its process is known, everything the turn
        ;; does — the message, its end, the caller's hook — speaks only while that process is held.
        (let [owner
              (try
                (when-let [[conn acp-id owner]
                           (try @reaper
                                (swap! chats update k assoc :last-used (System/currentTimeMillis))
                                (let [message {:local :user :text text :refs (vec refs)
                                               :images (vec images)
                                               :at (System/currentTimeMillis)}
                                      ;; Folded between loads, never inside one; a load that
                                      ;; replaces the transcript after it — this send's own start
                                      ;; or anyone's — is seen by its count, and the message goes
                                      ;; in again after the history it replayed.
                                      loads   (locking (start-lock k)
                                                (fold! k message)
                                                (swap! chats update k #(assoc % :sent (last-message (:transcript %))))
                                                (keep-history! chat)
                                                (:loads (state k)))
                                      [_ _ owner :as started] (ensure-agent! chat)]
                                  (locking (start-lock k)
                                    ;; Told as the turn's process: when another start has
                                    ;; replaced it since, the failure is that process's, not
                                    ;; the conversation's now.
                                    (binding [*owner* owner]
                                      (when (and (not= loads (:loads (state k)))
                                                 (not (fold! k message)))
                                        (failed! k (ex-info "The agent process stopped." {})))))
                                  started)
                                (catch Throwable e
                                  (when-let [e (untold e)]
                                    (fold! k {:local :error :text (words-of e)}))
                                  nil))]
                  (binding [*owner* owner]
                    (let [why (try
                                (if (and (seq images) (not (acp/accepts-images? conn)))
                                  (fold! k {:local :error :text "This agent does not accept images; nothing was sent."})
                                  (do (turn-given! chat)
                                      @(acp/prompt! conn acp-id (transcript/prompt-blocks text refs images))
                                      (fold! k {:local :turn-ended})))
                                nil
                                (catch Throwable e
                                  (fold! k {:local :error :text (words-of e)})
                                  e))]
                      (change! k (fn [s] (-> (assoc s :last-used (System/currentTimeMillis))
                                             (update :unanswered? #(and % (empty? (replied-tail (:transcript s))))))))
                      (if (refused? why) (end-refused! chat owner) owner))))
                (finally
                  (binding [*owner* ::any]
                    (change! k #(cond-> (update % :held dissoc turn)
                                   (identical? turn (:turn %)) (dissoc :turn :sent))))
                  (keep-history! chat)))]
          (when owner
            (binding [*owner* owner] (turn-ended! chat)))))
      true)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  cancel!
  "Ask the agent to stop the running turn. The turn then ends as it would have, with what it had
   done so far."
  [chat]
  (let [{:keys [conn acp-id]} (state (chat-key chat))]
    (when conn (acp/cancel! conn acp-id))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  reset!
  "End the chat's conversation, so the next send starts a new one: end its agent, forget its ACP
   session id, and empty its transcript — notes and errors put in from outside a turn included,
   and the transcript it keeps in its :history-file —
   telling every subscriber. True when done; refused — nil, and nothing changes — while a turn
   runs or a send accepted before it has not begun its turn. Starts nothing: no agent runs for
   the chat again until the next send."
  [chat]
  (let [k (chat-key chat)]
    (locking (start-lock k)
      (let [[before] (swap-vals! chats (fn [m]
                                         (if (working? (get m k))
                                           m
                                           (update m k #(-> %
                                                            (dissoc :conn :acp-id :owner :ending)
                                                            (assoc :transcript (transcript/empty-transcript)
                                                                   :loading? false))))))
            {:keys [conn]} (get before k)]
        (when-not (working? (get before k))
          (fs/delete-if-exists (id-file chat))
          (fs/delete-if-exists (turn-file chat))
          (some-> (:history-file chat) str fs/delete-if-exists)
          (when conn (try (acp/close! conn) (catch Throwable _ nil)))
          (end-agent! chat)
          (notify! k)
          true)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  stop!
  "End the chat's agent, keeping its conversation: the next send loads it again. True when done;
   refused — nil, and nothing changes — while a turn runs or a send accepted before it has not begun
   its turn."
  [chat]
  (let [k (chat-key chat)]
    (locking (start-lock k)
      (let [[before] (swap-vals! chats (fn [m] (if (working? (get m k)) m (update m k dissoc :conn :acp-id :owner))))
            {:keys [conn]} (get before k)]
        (when-not (working? (get before k))
          (when conn (try (acp/close! conn) (catch Throwable _ nil)))
          (end-agent! chat)
          true)))))

(defn ^{:malli/schema [:=> [:cat :map :string :string] :any]}
  answer-permission!
  "Answer the permission request held by transcript item `item-id` with option `option-id`. A
   request already answered, or one whose agent has gone, is left as it is."
  [chat item-id option-id]
  (let [k (chat-key chat)
        {:keys [conn transcript]} (state k)
        item (some #(when (= item-id (:id %)) %) (:items transcript))]
    (when (and conn item (= :permission (:kind item)) (nil? (:answer item)))
      (acp/respond! conn (:request-id item) {:outcome {:outcome "selected" :optionId option-id}})
      (fold! k {:local :answered :item-id item-id :option-id option-id})
      (keep-history! chat))))

(defn ^{:malli/schema [:=> [:cat :map :string] :any]}
  note-error!
  "Put an error its caller met on the chat's behalf — after a turn, in work the turn set off —
   into the transcript as an item under the latest turn, so every subscriber shows it and a
   page opened later still does. Like every transcript item it lasts as long as this process's
   transcript, or the one the chat keeps in its :history-file: a conversation loaded again without
   one replays the agent's history, which never held it."
  [chat text]
  (seed! chat)
  (fold! (chat-key chat) {:local :error :text text})
  (keep-history! chat))

(defn ^{:malli/schema [:=> [:cat :map :string] :any]}
  note!
  "Put a note about something done to the chat's worktree from outside a turn — a change published
   or reverted — into the transcript, so every subscriber shows it. It does not reach the agent,
   and like every transcript item it lasts as long as this process's transcript, or the one the
   chat keeps in its :history-file — a note written before this process first loads the
   conversation goes in again after the history that load replays."
  [chat text]
  (seed! chat)
  (fold! (chat-key chat) {:local :note :text text})
  (keep-history! chat))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  subscribe!
  "Call `f` with the chat's transcript each time it changes, from whichever thread changed it.
   Returns a function that unsubscribes. Subscribing to a conversation this process has not
   opened yet — whose transcript holds nothing but notes — loads it, so its history arrives as one
   change — unless the chat keeps its history in its :history-file, which is shown from there and
   leaves the load to the next send, but where it ends in a message with no answer (`unanswered?`)
   or its last turn's end is owed (`end-owed?`): the turn may still run, or have ended while no
   dashboard was there, a part of its answer kept or none. One that did has its end's work done then
   (`:on-turn-end`), at most once. A load that failed is not tried again by looking."
  [chat f]
  (let [k     (chat-key chat)
        token (Object.)]
    (swap! chats update-in [k :subs] assoc token f)
    ;; A conversation started before this process is loaded as soon as someone looks at it, so
    ;; its history is on the panel before the next message rather than after it.
    (when (and (not (:conn (state k)))
               ;; a send that is starting answers its own message, or says why not
               (let [t (transcript chat)] (or (unloaded-items t)
                     (and (not (working? (state k)))
                          (or (unanswered? t)
                              (and (end-owed? chat) (not (failed? t)))))))
               (read-acp-id chat))
      @reaper
      (swap! chats update k assoc :last-used (System/currentTimeMillis))
      ;; A failed load tells its failure itself, under the start lock (`failed!`).
      (future (try (ended-unattended! chat (ensure-agent! chat true)) (catch Throwable _ nil))))
    (fn [] (swap! chats update-in [k :subs] dissoc token))))
