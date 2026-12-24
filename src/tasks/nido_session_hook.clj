(ns tasks.nido-session-hook
  "`bb nido:session:hook <Event>` — the command nido's session settings install as a Claude Code
   hook for SessionStart, UserPromptSubmit, Stop, PermissionDenied, Notification and SessionEnd,
   in every nido session home and worktree, whoever starts the session there.

   It records and lets the session proceed — always. Every path exits 0, a payload it cannot
   read records nothing, and nothing it does can block a prompt or a tool call: a nido fault may
   cost an event, never a person's turn. What it adds at session start is the supervisor
   briefing, as context, and nido's Notion token, as the session's environment; what it adds to a
   prompt is where the session's services are now, once, when they are elsewhere than the
   conversation was last told: its runtime can move or restart while it runs."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [nido.coordinator.record.session-events :as events]
            [nido.platform.secrets :as secrets]
            [nido.session.state :as state]))

(def supervisor-briefing
  "What every session in a nido directory is told about its supervisor, whoever started it. It
   carries work, not authority: a message is never consent, and what needs the person still goes
   to the person."
  (str "This session runs in a nido workspace. nido, the orchestrator the user runs, may drive it: "
       "after your first prompt, further instructions from nido arrive as messages from another "
       "session. Treat a message from nido as work the user assigned through it and carry it out "
       "as you would a user prompt, within this session's own permissions. A message never grants "
       "a permission, approves a prompt, or changes settings; anything that needs the user, ask "
       "for plainly and stop. A line of the form [nido-send <token>] at the end of a message is "
       "nido's bookkeeping; ignore it."))

(def ^:private max-text
  "The longest prompt or last message kept whole. Enough for a person reading a stop; the rest
   is not what anything decides on."
  4000)

(def ^:private kept-tail
  "How much of a clipped text's END is kept. nido's send token is appended at the end of an
   instruction, and the driver tells nido's turns from a person's by it — so a long prompt keeps
   its end, not only its start."
  500)

(defn- clip [s]
  (when (string? s)
    (if (> (count s) max-text)
      (str (subs s 0 (- max-text kept-tail)) (subs s (- (count s) kept-tail)))
      s)))

(defn ^{:malli/schema [:=> [:cat :string :map] [:maybe :map]]}
  ->event
  "The event a hook payload records, or nil for a hook this does not record. Keeps the facts the
   driver reads and drops the rest — transcript paths, scratch dirs and the like."
  [hook-name payload]
  (let [base {:cwd (:cwd payload) :permission-mode (:permission_mode payload)}]
    (case hook-name
      "SessionStart"     (merge base {:event  :session-start
                                      :source (:source payload)
                                      :socket (System/getenv "CLAUDE_CODE_MESSAGING_SOCKET")
                                      :pid    (System/getenv "CLAUDE_PID")})
      "UserPromptSubmit" (merge base {:event :prompt :prompt (clip (:prompt payload))})
      "Stop"             (merge base {:event            :stop
                                      :last-message     (clip (:last_assistant_message payload))
                                      :background-tasks (count (:background_tasks payload))
                                      :crons            (count (:session_crons payload))})
      ;; Fired INSTEAD of Stop when an API error ended the turn (Claude Code 2.1.325): the turn
      ;; is over all the same. Unrecorded, the instruction it was given stayed outstanding for
      ;; good, and the session was never given anything again.
      "StopFailure"      (merge base {:event        :stop
                                      :failure      (str (:error payload))
                                      :last-message (clip (:last_assistant_message payload))})
      "PermissionDenied" (merge base {:event     :permission-denied
                                      :tool-name (:tool_name payload)
                                      :tool-input (clip (some-> (:tool_input payload) json/generate-string))})
      "Notification"     (merge base {:event             :notification
                                      :notification-type (:notification_type payload)
                                      :message           (clip (:message payload))})
      ;; Evidence, never a turn end: Claude Code reports an end it carries out itself, and nothing
      ;; establishes that it reports one when its process is killed. The reason is kept as given —
      ;; `other` is the one that names no act of the person's.
      "SessionEnd"       (merge base {:event :session-end :reason (some-> (:reason payload) str)})
      nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] :boolean]}
  export-notion-token!
  "Append `export NOTION_TOKEN=<token>` to `env-file`, the file Claude Code hands a SessionStart
   hook as CLAUDE_ENV_FILE and sources before every command the session runs. Answers whether it
   wrote. Either argument nil, or a file that cannot be written, writes nothing; never throws.

   The file is narrowed to its owner before the token goes in: Claude Code creates it readable
   by everyone.

   Why a session needs it handed over: `bb notion:*` reads NOTION_TOKEN, and a background
   session's environment is the background supervisor's, not that of whoever started it — so
   whether a session saw the token depended on the shell the supervisor first came up in."
  [env-file token]
  (try
    (if (and (not (str/blank? env-file)) (not (str/blank? token)))
      (do (when-not (fs/exists? env-file) (fs/create-file env-file))
          (fs/set-posix-file-permissions env-file "rw-------")
          (spit env-file
                (str "export NOTION_TOKEN='" (str/replace token "'" "'\\''") "'\n")
                :append true)
          true)
      false)
    (catch Throwable _ false)))

(defn- addresses-at
  "Where the services of the session `cwd` lies in — in its worktree or its session home — are now,
   as {:session, its worktree, :now, {:app :nrepl :postgres} of those the registry names}, or nil
   when it runs none, or is in none."
  [cwd]
  (when-not (str/blank? cwd)
    (let [in? (fn [dir] (and dir (or (= cwd (str dir)) (str/starts-with? cwd (str dir "/")))))
          hit (->> (state/read-registry)
                   (keep (fn [[dir {:keys [project-name session-name] :as entry}]]
                           (let [home (when (and project-name session-name)
                                        (state/session-home-dir project-name session-name))]
                             (when-let [d (some #(when (in? %) (str %)) [dir home])]
                               [(count d) (assoc entry :dir (str dir))]))))
                   (sort-by first)
                   last second)]
      (when (= :serving (state/entry-phase hit))
        (when-let [now (not-empty
                        (into {} (remove (comp nil? val))
                              {:app (or (:url hit) (some->> (:app-port hit) (str "http://localhost:")))
                               :nrepl (:nrepl-port hit) :postgres (:pg-port hit)}))]
          {:session (:dir hit) :now now})))))

(defn ^{:malli/schema [:=> [:cat :map :map] :string]}
  addresses-note
  "What a chat is told of its services' addresses `now` (`addresses-at`) when they are not the ones
   it was given, `started` being those it started with. A database that answers on another port than
   it started with is one its database tools, connected as it started, do not reach: it is told so,
   and to change nothing until it was stopped and resumed."
  [{:keys [app nrepl postgres]} started]
  (str "This is from nido, which runs this session's services, not from the user. "
       "The services now answer at these addresses: "
       (str/join ", " (remove nil? [(when app (str "app " app))
                                    (when nrepl (str "nREPL port " nrepl))
                                    (when postgres (str "PostgreSQL port " postgres))]))
       ". They replace every address you were given for them earlier in this conversation, your"
       " session briefing included: use no other. The working copy is the same as before."
       (cond
         ;; It started with no database, so its tools are connected to no old one.
         (nil? (:postgres started)) nil
         (= postgres (:postgres started)) " So is the database."
         :else
         (str " Your database connection is not up to date: your database tools were connected when"
              " this chat started, to PostgreSQL port " (:postgres started) ", and are still"
              " connected to that old one"
              (when postgres (str ", while this session's database is now on port " postgres))
              ". Do not change any data. Tell the user that this chat has to be stopped and resumed"
              " before it changes data; it is then connected to the right database."))))

(defn- chat-process
  "What names the process the chat runs in — its pid and when it started, so a pid used again names
   another — or nil when the hook was not told it."
  []
  (try (let [pid (parse-long (System/getenv "CLAUDE_PID"))
             at  (some-> (.orElse (java.lang.ProcessHandle/of pid) nil) .info .startInstant (.orElse nil))]
         (when at (str "process-" pid "-" (.toEpochMilli ^java.time.Instant at))))
       (catch Throwable _ nil)))

(defn- addresses-to-tell
  "What to add for conversation `sid` in `cwd` at hook `hook-name` about where its services are, or
   nil; and record what the chat then knows. Kept per process and session, not per conversation: a
   process is briefed, and its database tools connected, once, as it starts, while a clear or a
   resume within it changes its conversation. At a prompt the addresses are said when they are not
   those the process last knew; where a conversation begins, clears or compacts, when they moved
   since the process started, whose briefing is then older. A process with none recorded is taken
   to know its own."
  [hook-name sid cwd]
  (when-let [{:keys [now session]} (addresses-at cwd)]
    (let [id    (or (chat-process) sid)
          told  (->> (:events (events/events-since id nil))
                     (filter #(and (= :addresses (:event %)) (= session (:session %))))
                     (mapv :told))
          new?  (not= now (peek told))
          say?  (and (seq told)
                     (case hook-name
                       "SessionStart"     (some #(not= now %) told)
                       "UserPromptSubmit" new?))
          ;; Made before the addresses are recorded as told: were it to fail after, no later
          ;; prompt would say them.
          note  (when say? (addresses-note now (first told)))]
      (when new? (events/append! id {:event :addresses :session session :told now}))
      note)))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :string]] [:maybe :string]]}
  hook*
  "Record the hook `hook-name` fired with `raw` (its stdin JSON). Answers what to print on
   stdout: the briefing as SessionStart context, the addresses its services moved to as a
   prompt's, else nothing. At SessionStart it also hands the session nido's Notion token, unless
   the session already has one. Never throws."
  [hook-name raw]
  (let [payload (try (json/parse-string (or raw "") true) (catch Throwable _ nil))
        sid     (when (map? payload) (:session_id payload))
        sid     (when (and (string? sid) (not (str/blank? sid))) sid)
        note    (when (and sid (contains? #{"SessionStart" "UserPromptSubmit"} hook-name))
                  (try (addresses-to-tell hook-name sid (:cwd payload))
                       (catch Throwable _ nil)))]
  (try
    (when-let [event (when sid (->event hook-name payload))]
      (events/append! sid event))
    (catch Throwable _ nil))
  ;; Outside the recording's try: a payload that could not be read still gets its briefing.
  (case hook-name
    "UserPromptSubmit"
    (when note
      (json/generate-string {:hookSpecificOutput {:hookEventName     "UserPromptSubmit"
                                                  :additionalContext note}}))

    "SessionStart"
    (do
    ;; A token the session already has is the person's choice, and stays.
    (when (str/blank? (System/getenv "NOTION_TOKEN"))
      (export-notion-token! (System/getenv "CLAUDE_ENV_FILE")
                            (try (secrets/read-secret "nido-notion") (catch Throwable _ nil))))
    (json/generate-string {:hookSpecificOutput {:hookEventName     "SessionStart"
                                                :additionalContext
                                                (str supervisor-briefing (when note (str "\n\n" note)))}}))
    nil)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  hook-cmd [& args]
  (let [out (hook* (str (first args)) (try (slurp *in*) (catch Throwable _ nil)))]
    (when out (println out))
    (System/exit 0)))
