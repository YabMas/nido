(ns nido.executor.claude
  "The Claude Code executor: a turn's run is one `claude -p` process, and everything Claude-specific
   stays here.

   A turn's first run records a new session under an id this adapter chooses and keeps in the
   turn's directory; a later run resumes it with `--resume` and no prompt, which re-offers the
   deferred call. The agent asks through nido's ask tool (`nido.core.ask-tool`), and a PreToolUse
   hook on that tool decides it:
     - the call is the turn's resolved call: allow it, with the resolution as its answer
     - a call that breaks the ask's form (`nido.core.domain/ask-problems`): deny it, with
       what is wrong in each field as the reason, so the agent writes it again
     - any other call: defer it, which ends the run with the call pending
   The hook is this namespace's -main, run under bb, and reads only the run's own directory.

   Claude does not always exit at a deferral: while a background task it started (a Monitor, a
   backgrounded shell) is alive it waits, and that task's notification wakes the agent again with
   the deferred call answered as an internal error. So every run is supervised (`supervise`), which
   ends Claude and everything it started at the first deferred result in its output. Should a run
   still go on past its deferred ask, the ask is its outcome all the same, and the resumption gives
   the agent the resolution as a prompt, since no call is left pending to re-offer.

   Every run is passed the same permission policy, because `--resume` restores none: permissions
   skipped, nothing nobody could answer (AskUserQuestion, ScheduleWakeup), and only the user's and
   project's own settings beneath the run's. A run so loads no hook nido wrote into a session's
   local settings; the hooks every run must carry whatever its directory — nido's commit gate — are
   handed to the executor (`:hooks`) and written into each run's own settings. A read-only turn (`:read-only?` on its spec) has a
   second PreToolUse hook, which refuses every file-editing tool pointed into its working copy
   outside the spec's `:writable` dirs.

   A turn's first run — and a fresh one, following a run the host refused resources to, which
   starts a new conversation rather than resuming one that may never have begun — is prompted
   with the spec's `:instructions`, followed, when the spec names
   `:images` (digests), by one image block per image in order, read through the executor's `:image`
   option. A prompt with images, or one too long for an argument, goes in as one stream-json user
   message, written among the run's files and redirected to the run's stdin by its own command line — the runner gives every run
   /dev/null.

   The same wait holds a run open after its final answer: a watcher left running (a `tail -F`
   Monitor) keeps Claude alive for as long as it runs. A Stop hook therefore asks, once per task,
   whenever the model ends a response
   with a background task still running: stop it, if that response was the final answer, or end
   again to wait for it. A task the model ended again over is awaited (`awaited.edn` in the run's
   directory), and the run is `settled?` — at rest at a final answer, held by nothing it awaits — as
   soon as its output ends on a result and every task still running is not awaited. Claude's own
   wait ceiling is pinned on every run, so no setting of the person's turns it off.

   Loads under bb as well as the JVM, because the hook runs under bb."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [nido.core.ask-tool :as ask-tool]
            [nido.core.domain :as d]
            [nido.platform.claude-accounts :as accounts]
            [nido.platform.launch :as launch]
            [nido.platform.sealed :as sealed])
  (:import [java.util UUID]))

(def ^:private ask-tool-name
  "The ask tool as Claude names it: server `nido`, tool `ask`."
  "mcp__nido__ask")

(def ^:private never-offered
  "Tools a run never gets: AskUserQuestion opens a dialog no one is at the terminal to answer,
   and ScheduleWakeup schedules a wakeup nothing delivers."
  ["AskUserQuestion" "ScheduleWakeup"])

(def ^:private file-editors
  "The tools that change files, which a read-only turn (`:read-only?` on its spec) may not point at
   its working copy outside its `:writable` dirs: a hook guards them rather than their being withheld, because a skill writes
   its reports to files elsewhere."
  "Edit|MultiEdit|Write|NotebookEdit")

(defn- src-dir
  "The source root this namespace was loaded from, which the hook and the ask tool run from."
  []
  (some-> (io/resource "nido/executor/claude.clj") io/file .getParentFile .getParentFile .getParentFile str))

(def ^:private print-wait-ceiling-ms
  "How long `claude -p` waits, idle after its last response, for background tasks before it stops
   them and exits: Claude's own default, set on every run so that a person's setting of 0 (wait
   forever) cannot hold a headless run open."
  "600000")

(defn- session-file [turn-dir] (io/file turn-dir "claude-session-id"))
(defn- resolution-file [run-dir] (io/file run-dir "resolution.edn"))
(defn- stdin-file [run-dir] (io/file run-dir "in.jsonl"))
(defn- asked-file [run-dir] (io/file run-dir "asked.edn"))
(defn- awaited-file [run-dir] (io/file run-dir "awaited.edn"))

(defn- read-ids [f]
  (or (try (some-> (sealed/read-text f) edn/read-string set) (catch Exception _ nil))
      #{}))

(defn- prompt-message
  "The stream-json user message prompting with `text` and the images `images` names, each read by
   `image`; an image no longer kept is said in words in its place."
  [image text images]
  (json/write-str
   {:type "user"
    :message {:role "user"
              :content (into [{:type "text" :text text}]
                             (for [digest images
                                   :let [{:keys [mime data]} (when image (image digest))]]
                               (if data
                                 {:type "image" :source {:type "base64" :media_type mime :data data}}
                                 {:type "text" :text (str "(image " digest " is no longer kept)")})))}}))

(defn- resolution-text
  "What the agent reads as the ask's answer. A withdrawn ask resolves as :refused, with the
   reason it was withdrawn for: the person's words, or a keyword such as :taken-over."
  [{:keys [answered returned refused]}]
  (cond
    answered (str "Answer: " answered)
    returned (str "Not answered yet. Explore further as follows, then ask again only if you still need to: "
                  returned)
    refused  (str "Withdrawn without an answer: "
                  (if (keyword? refused) (name refused) refused))
    :else    "No answer was given."))

(declare result-events deferred-ask?)

(defn- call-pending?
  "Whether the Attempt whose output was `stdout` ended at its deferral of call `call`, so that
   resuming re-offers it. An Attempt whose output is not there to read is taken to have ended so."
  [stdout call]
  (let [results (result-events stdout)]
    (or (empty? results)
        (let [r (last results)] (and (deferred-ask? r) (= call (get-in r [:deferred_tool_use :id])))))))

(defn- resumption-prompt
  "What a resumed run is told when the agent went on past its ask, which so has no call to
   re-offer: that the ask reached the person all the same, and how it was resolved."
  [resolved-call resolution]
  (str "Your earlier ask (call " resolved-call ") did reach the person, whatever the ask tool "
       "returned to you at the time: nido held it, and it has now been resolved.\n\n"
       (resolution-text resolution)
       "\n\nCarry on from there."))

(defn- sh-quote
  "`s` as one shell word, byte for byte: a hook's command is run by a shell, and a path it is
   handed is opaque — a space or quote in it must reach the hook as part of that one argument."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(def ^:private max-prompt-arg-bytes
  "The largest prompt passed as an argument. Linux refuses any single argument over 128 KiB
   (MAX_ARG_STRLEN) — the exec fails with E2BIG before claude starts — so a prompt past this goes
   to claude --print on stdin, which it reads as the prompt when none is given."
  100000)

(defn- prompt-on-stdin? [prompt]
  (> (alength (.getBytes (str prompt) "UTF-8")) max-prompt-arg-bytes))

(def ^:private session-briefing-file
  "The file a session's bring-up writes its briefing to at its worktree's root — its services'
   hosts and ports, its exports, its rules — which Codex reads there as its override layer
   (`nido.session.agent-guidance`)."
  "AGENTS.override.md")

(defn- session-briefing
  "The session briefing in working directory `cwd`, a path, when the turn works in a session's
   worktree; else nil. A Claude turn has it appended to its system prompt, as a person's `nido work`
   has, since Claude reads no AGENTS file."
  [cwd]
  (when cwd
    (let [f (io/file cwd session-briefing-file)]
      (when (.isFile f) (str f)))))

(defn- launch
  "What to start for Attempt `attempt`. See `nido.core.turn` for what it carries: here, the Job's
   directory (`:job-dir`), where the conversation's id is kept, the Attempt's own (`:dir`), where
   its settings, hooks' records and stdin are, and the stdout of the Attempt before it
   (`:previous-stdout`), which says whether its deferred ask is still pending to re-offer. In a
   container (`:driver`), which reads no Keychain, the agent is handed the current account's token,
   and the account's name is recorded with the conversation (`after`)."
  [{:keys [claude-bin bb-bin src add-dirs image hooks] :or {claude-bin "claude" bb-bin "bb"}}
   {:keys [job-dir dir attempt spec driver fresh? resolution resolved-call previous-stdout]}]
  (let [src (or src (src-dir))
        acct (when (= :container driver) (accounts/for-call (System/currentTimeMillis)))
        turn-dir job-dir
        run-dir dir
        ;; A fresh Attempt follows one the host refused, whose conversation may never have begun:
        ;; it starts a new one, as the first does.
        run (if fresh? 1 attempt)
        sid (if (= 1 run)
              (str (UUID/randomUUID))
              (str/trim (str (sealed/read-text (session-file turn-dir)))))
        images (when (= 1 run) (seq (:images spec)))
        prompt (when (and (< 1 run) resolution
                          (not (call-pending? previous-stdout resolved-call)))
                 (resumption-prompt resolved-call resolution))
        text   (if (= 1 run) (:instructions spec) prompt)
        ;; A prompt with images, or one too long for an argument, is read from a file of the run's own.
        stdin? (boolean (or images (and text (prompt-on-stdin? text))))
        settings (str (io/file run-dir "settings.json"))
        mcp      (str (io/file run-dir "mcp.json"))
        briefing (session-briefing (:cwd spec))]
    {:executor-state (cond-> {:conversation sid} acct (assoc :account (:account acct)))
     :argv (cond-> [bb-bin "--classpath" src "-m" "nido.executor.claude" "supervise"
                    claude-bin "-p" "--verbose" "--output-format=stream-json"
                    "--setting-sources" "user,project"
                    "--dangerously-skip-permissions"
                    "--mcp-config" mcp
                    "--settings" settings]
             briefing      (into ["--append-system-prompt-file" briefing])
             ;; Variadic too: the option after it ends its list.
             (seq add-dirs) (into (cons "--add-dir" add-dirs))
             (:model spec) (into ["--model" (:model spec)])
             ;; Variadic: the next option ends its list.
             true          (into (cons "--disallowedTools"
                                       (cond-> never-offered (false? (:ask? spec)) (conj ask-tool-name))))
             (= 1 run)     (into ["--session-id" sid])
             (< 1 run)     (into ["--resume" sid])
             stdin?        (into ["--input-format" "stream-json"])
             ;; `--` keeps the prompt from being read as one more value of a variadic option.
             (and text (not stdin?)) (into ["--" text])
             ;; The shell redirects the run's file onto stdin, then execs Claude in its place.
             stdin?        (->> (into ["/bin/sh" "-c" "f=$1; shift; exec \"$@\" < \"$f\"" "sh"
                                       (str (stdin-file run-dir))])))
     :env (cond-> {"CLAUDE_CODE_DISABLE_CRON" "1"
                   "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS" print-wait-ceiling-ms}
            acct (assoc "NIDO_CLAUDE_ACCOUNT" (:account acct)
                        "CLAUDE_CODE_OAUTH_TOKEN" (:token acct)))
     :files (cond-> {settings (json/write-str
                               {:hooks
                                (merge-with
                                 into
                                 {:Stop [{:hooks [{:type "command"
                                                   :command (str bb-bin " --classpath " src
                                                                 " -m nido.executor.claude stop " run-dir)}]}]
                                  :PreToolUse
                                  (cond-> [{:matcher ask-tool-name
                                            :hooks [{:type "command"
                                                     :command (str (sh-quote bb-bin) " --classpath " (sh-quote src)
                                                                   " -m nido.executor.claude hook " (sh-quote run-dir))}]}]
                                    (and (:read-only? spec) (:cwd spec))
                                    (conj {:matcher file-editors
                                           :hooks [{:type "command"
                                                    :command (str (sh-quote bb-bin) " --classpath " (sh-quote src)
                                                                  " -m nido.executor.claude guard " (sh-quote (:cwd spec))
                                                                  (str/join (map #(str " " (sh-quote %)) (:writable spec))))}]}))}
                                 hooks)})
                     ;; nido's ask tool, unless the spec says the turn has nobody to ask (`:ask?`
                     ;; false: a run's), and any MCP servers the turn's spec brings (a conductor's
                     ;; tools): MCP is no provider's, so a spec may name servers and stay neutral.
                     mcp (json/write-str
                          {:mcpServers (cond-> (or (:mcp-servers spec) {})
                                         (not (false? (:ask? spec)))
                                         (assoc "nido" {:command bb-bin
                                                        :args ["--classpath" src "-m" "nido.core.ask-tool"]}))})}
              (= 1 run)  (assoc (str (session-file turn-dir)) sid)
              stdin?     (assoc (str (stdin-file run-dir)) (str (prompt-message image text images) "\n"))
              resolution (assoc (str (resolution-file run-dir))
                                (pr-str {:call resolved-call :text (resolution-text resolution)})))}))

(defn- events
  "Reduce an Attempt's stream-json output `stdout`, one parsed event at a time, with `f` from
   `init`; a line that is not JSON is skipped."
  [stdout f init]
  (if (str/blank? stdout)
    init
    (with-open [r (java.io.BufferedReader. (java.io.StringReader. stdout))]
      (reduce (fn [acc line]
                (if-let [o (try (json/read-str line :key-fn keyword) (catch Exception _ nil))]
                  (f acc o)
                  acc))
              init (line-seq r)))))

(defn- result-events
  "Every `result` event in an Attempt's stream-json output, in order: one per time the agent
   stopped, and Claude may wake it again after one."
  [stdout]
  (events stdout (fn [results o] (cond-> results (= "result" (:type o)) (conj o))) []))

(defn- deferred-ask? [{:keys [stop_reason deferred_tool_use]}]
  (and (= "tool_deferred" stop_reason) (= ask-tool-name (:name deferred_tool_use))))

(defn- conversing?
  "Whether `o` is part of a model's response: what a response is made of, or the init that opens
   one. Task bookkeeping, rate-limit notices and the like are not."
  [{:keys [type subtype]}]
  (or (#{"assistant" "user" "result"} type)
      (and (= "system" type) (= "init" subtype))))

(defn ^{:malli/schema [:=> [:cat [:map [:dir :string] [:stdout :string]]] :boolean]} settled?
  "Whether an Attempt's output `stdout` is at rest at a final answer: the last of the model's
   responses has ended in a result, and no background task that still runs is one the model said it
   waits for (`awaited.edn` in its directory `dir`). An Attempt that is settled has nothing left to
   do; claude holding it open past that is holding it for nothing."
  [{run-dir :dir :keys [stdout]}]
  (let [{:keys [last-conversing running]}
        (events stdout
                (fn [acc o]
                  (cond-> acc
                    (conversing? o) (assoc :last-conversing (:type o))
                    (and (= "system" (:type o)) (= "background_tasks_changed" (:subtype o)))
                    (assoc :running (set (map :task_id (:tasks o))))))
                {:last-conversing nil :running #{}})]
    (boolean (and (= "result" last-conversing)
                  (empty? (set/intersection running (read-ids (awaited-file run-dir))))))))

(defn- outcome
  "The outcome a finished run's output carries, or nil when it carries none. A deferred ask is the
   outcome wherever the run stopped at it, also when the agent was woken past it: the ask stands
   until the person resolves it, and a run reading as anything else would leave it unseen."
  [{:keys [stdout]}]
  (let [results (result-events stdout)
        ask (last (filter deferred-ask? results))]
    (when-let [{:keys [stop_reason deferred_tool_use is_error subtype result]} (peek results)]
      (cond
        ask
        {:outcome :asked
         :call (assoc (ask-tool/content (get-in ask [:deferred_tool_use :input]))
                      :id (get-in ask [:deferred_tool_use :id]))}

        (str/starts-with? (str stop_reason) "tool_deferred")
        {:outcome :failed :detail {:reason :deferred-another-tool :tool (:name deferred_tool_use)}}

        (or is_error (not= "success" subtype))
        {:outcome :failed :detail {:reason :error :message (str result)}}

        :else
        {:outcome :completed :detail {:summary (str result)}}))))

(declare tokens)

(declare report-of)

(defn- after
  "What is left to do once an Attempt is over: where its output says the account it was handed
   refused it (`nido.platform.claude-accounts/refusal-of`), that account to mark spent, until when
   and why; nil otherwise."
  [{:keys [stdout] {:keys [account]} :executor-state}]
  (when-let [r (when account (accounts/refusal-of (report-of stdout)))]
    (assoc r :account account)))

(defn- after!
  "Mark the account `after` named spent, so the next Attempt's agent runs under the next one."
  [{:keys [account until why]}]
  (accounts/spent! account until why))

(defn ^{:malli/schema [:=> [:cat :map] :map]} executor
  "The Claude Code executor, for `nido.core.turn`. Options: :claude-bin, :bb-bin, :src (the source
   root the hook and ask tool run from; default, the one this namespace loaded from), :add-dirs
   (directories every run can reach, whose `.claude/skills` it loads: a turn runs in a bare
   worktree, so nido's own skills — the ones a trigger names — reach it only this way), :hooks
   (hook entries by event, as a settings file states them, that every run carries beside the
   executor's own), :image
   ((fn [digest] -> {:mime :data} or nil), which reads the images a spec names)."
  [opts]
  {:launch   (partial launch opts)
   :outcome  outcome
   :settled? settled?
   :tokens   tokens
   :after    after
   :after!   after!})

;; ── the hook ─────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string :map] :map]} hook-decision
  "The PreToolUse hook's answer for `event` (Claude's hook input) in run directory `run-dir`: the
   turn's resolved call allowed with its resolution; any other call denied, its reason the
   instructions `ask-problems` gives, when it breaks the ask's form; else deferred."
  [run-dir event]
  (let [{:keys [tool_use_id tool_input]} event
        f (resolution-file run-dir)
        r (when (.exists f) (edn/read-string (slurp f)))
        problems (d/ask-problems (ask-tool/content tool_input))]
    {:hookSpecificOutput
     (merge {:hookEventName "PreToolUse"}
            (cond
              (and r (= tool_use_id (:call r)))
              {:permissionDecision "allow"
               :updatedInput (assoc tool_input :answer (:text r))}

              (seq problems)
              {:permissionDecision "deny"
               :permissionDecisionReason
               (str "nido refused this ask: " (str/join "; " problems)
                    ". Fix those fields and call ask again, as the only tool call in its turn.")}

              :else
              {:permissionDecision "defer"
               :permissionDecisionReason "nido holds this ask"}))}))

(defn- canonical [base p]
  (let [f (io/file p)]
    (.getCanonicalPath (if (.isAbsolute f) f (io/file (or base ".") p)))))

(defn- guard-decision
  "The read-only hook's answer for `event`: a denial when the file-editing tool it names points
   into working copy `cwd` and under none of `writable` — the spec's `:writable` dirs, opaque
   absolute paths a held turn may still edit — else nil."
  ([cwd event] (guard-decision cwd nil event))
  ([cwd writable {:keys [tool_input] :as event}]
   (when-let [p (or (:file_path tool_input) (:notebook_path tool_input))]
     (let [root   (canonical nil cwd)
           path   (canonical (:cwd event) p)
           under? (fn [dir] (str/starts-with? path (str dir "/")))]
       (when (and (or (= path root) (under? root))
                  (not-any? #(under? (canonical nil %)) writable))
        {:hookSpecificOutput
         {:hookEventName "PreToolUse"
          :permissionDecision "deny"
          :permissionDecisionReason
          (str "nido's recipe holds this workstream's code until its design is cleared: this turn "
               "may not change files in its working copy"
               (when (seq writable)
                 (str " outside its declaration (" (str/join ", " writable) ")"))
               ". Write what the recipe owes through nido's verbs instead.")}})))))

;; ── the supervisor ───────────────────────────────────────────────────────────

(defn- deferred-line?
  "Whether `line` of Claude's output is a result that stopped at a deferred call."
  [line]
  (and (str/includes? line "tool_deferred")
       (try (let [o (json/read-str line :key-fn keyword)]
              (and (= "result" (:type o)) (str/starts-with? (str (:stop_reason o)) "tool_deferred")))
            (catch Exception _ false))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] :int]} supervise
  "Run `argv` with its output passed through to this process's, line by line, and end it with
   everything it started at its first result that stopped at a deferred call: Claude stays alive
   past a deferral while a background task of its runs, and that task's end wakes the agent with
   the deferred call answered as an error. Answers the exit code."
  [argv]
  (let [r (launch/call! (vec argv)
                        ;; A day, only so the call carries a deadline: supervise runs inside a core
                        ;; Attempt, whose own start-to-close and heartbeat clocks are what bound it.
                        {:timeout-ms 86400000
                         :in :inherit :err :inherit
                         :on-line (fn [line]
                                    (println line)
                                    (flush)
                                    (when (deferred-line? line) :stop))})]
    (or (:exit r) -1)))

(defn- task-line [{:keys [id type description command]}]
  (str "- " id " (" type "): " description (when command (str " — `" command "`"))))

(defn ^{:malli/schema [:=> [:cat :string :map] [:maybe :map]]} stop-decision
  "The Stop hook's answer for `event` in run directory `run-dir`: a block asking about the
   background tasks still running that it has not asked about, or nil to let the response end.

   It asks about each task once (`asked.edn`). A task asked about that is still running when the
   model ends again is one it waits for: it is recorded as awaited (`awaited.edn`), and the model is
   not asked about it again."
  [run-dir {:keys [background_tasks]}]
  (let [running (filterv #(#{"running" "pending"} (:status %)) background_tasks)
        ids     (set (map :id running))
        asked   (read-ids (asked-file run-dir))
        awaited (read-ids (awaited-file run-dir))
        unasked (set/difference ids asked awaited)
        ;; What the block presents is what decides it: a task asked about or awaited is never
        ;; presented again, not even beside a new one.
        asking  (filterv #(contains? unasked (:id %)) running)]
    ;; A task asked about that still runs as the model ends again is awaited, whatever else this
    ;; ending asks about.
    (when-let [newly (seq (set/difference (set/intersection ids asked) awaited))]
      (spit (awaited-file run-dir) (pr-str (vec (sort (into awaited newly))))))
    (if (seq asking)
      (do (spit (asked-file run-dir) (pr-str (vec (sort (set/union asked unasked)))))
          {:decision "block"
           :reason (str "This is a headless nido turn: it cannot end while background work you started "
                        "is still running, and nothing reads it until it ends. Still running:\n"
                        (str/join "\n" (map task-line asking))
                        "\n\nIf your response was your final answer, stop each of these with TaskStop "
                        "now, then end with your final answer again, in full: the response you end on is "
                        "what nido records as this turn's answer. If you are deliberately waiting for "
                        "one of them to finish, stop the rest, then end your response again: what is "
                        "still running then is taken as what you wait for, and you are woken when it "
                        "finishes.")})
      nil)))

;; ── the one-shot call ────────────────────────────────────────────────────────
;;
;; Claude's side of `nido.coordinator.agent/launch!`: a call that is not a Turn, given as nido's
;; data, becomes one `claude --print` command line, and the stream it leaves is read back as the
;; call's report. Nothing past this section knows a flag or the stream format.

(def ^:private call-env
  "What every one-shot claude runs with, over whatever its caller passes. Nobody is left to come
   back to a headless run once its agent returns its result, and `claude --print` then decides what
   happens to work still in flight — a background subagent is waited on for ten idle minutes and
   dropped, background Bash is killed seconds after the result. So nothing is backgrounded (no
   run_in_background on Bash or Agent), no cron is offered, and claude's own ceiling is lifted: the
   budget launch! runs the call under is the one clock. CLAUDECODE is cleared (nil): the call is
   no nested session of whatever claude the caller happens to run inside."
  {"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" "1"
   "CLAUDE_CODE_DISABLE_CRON"             "1"
   "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS" "0"
   "CLAUDECODE"                           nil})

(def ^:private call-disallowed-tools
  "Tools removed from every one-shot call that the settings above leave in place. ScheduleWakeup
   survives CLAUDE_CODE_DISABLE_CRON and would schedule a wakeup nothing can deliver.
   AskUserQuestion would open a dialog no person is at the terminal to answer."
  ["ScheduleWakeup" "AskUserQuestion"])

(def ^:private model-tiers
  "The model each tier a call may name runs on. A call naming a string names a model outright, as
   a person's configuration does; naming none leaves the CLI's own choice."
  {:light "haiku" :strong "opus"})

(defn- read-only-note
  "What a read-only call is told about its tools, after its prompt. A prompt written for any
   agent may name shell reads (`rg`, `sed`, `cat`) this one's shell does not run."
  [commands readable]
  (str "\n\nTOOLS IN THIS CALL: your shell runs only "
       (if (seq commands) (str/join ", " (map #(str "`" % " …`") commands)) "nothing")
       ".\nUse the Grep and Glob tools where the text above says `rg`, and the Read tool where it "
       "says `sed` or `cat`. Anything else is refused."
       (when (seq readable)
         (str " The Read, Grep and Glob tools also reach, at their absolute paths, these directories "
              "beyond your working directory:\n"
              (str/join "\n" (map #(str "- " %) readable))))
       "\n"))

(defn- spellings
  "Both spellings of `path` a permission rule may need to match: as given and canonical, since a
   rule matches the path as the agent spells it, which may run through a symlink or not."
  [path]
  (let [f (io/file (str path))]
    (distinct [(.getAbsolutePath f) (.getCanonicalPath f)])))

(defn- confined-rules
  "The permission rules that are ALL a :confined call may do: read anything, write `writable-files`
   and under `writable` dirs, run the `commands` prefixes and the `exact-commands` verbatim."
  [{:keys [writable writable-files commands exact-commands]}]
  (vec (concat ["Read" "Grep" "Glob"]
               (for [f writable-files, s (spellings f)] (str "Edit(/" s ")"))
               (for [d writable, s (spellings d)] (str "Edit(/" s "/**)"))
               (map #(str "Bash(" % ":*)") commands)
               (map #(str "Bash(" % ")") exact-commands))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} call-argv
  "What runs one one-shot call: {:argv :env :stdin}. `call` is
   `nido.coordinator.agent/launch!`'s, read here as:
     :first-message  the prompt
     :system-prompt  appended to the system prompt
     :schema         the answer's JSON schema, as JSON text
     :tools          :full (or absent) — everything, nothing asked; :none — no tools at all;
                     :read-only — reads, and a shell running only :commands; :confined — reads,
                     writes only under :writable dirs and to :writable-files, and a shell running
                     only :commands (prefixes) and :exact-commands
     :hooks          the hook entries a :full call carries, by event, since it loads no local
                     settings; the other profiles run no command but those they name
     :readable       dirs beyond its cwd it may read
     :model          a tier (:light, :strong) or a model's name; absent, the CLI's choice
     :session-id     the call's resume handle: recorded under it, or continued with :resume?
     :bin            the CLI to run (default `claude`)
     :contained?     whether the call's container holds it to reading: :reads-only then says it
                     writes Claude's own home alone, beside what the CLI itself refuses
   It never loads a session's local settings: a nido session home or worktree holds the launch
   baseline in its settings.local.json — nido's session event hook, the supervisor briefing — and
   none of it is this call's."
  [{:keys [first-message system-prompt schema tools readable model session-id resume? bin
           commands hooks contained?] :as call}]
  (let [profile (or tools :full)
        prompt  (cond-> (str first-message)
                  (= :read-only profile) (str (read-only-note commands readable)))
        stdin?  (or (= :read-only profile) (prompt-on-stdin? prompt))
        model   (if (keyword? model) (model-tiers model) model)]
    (cond->
      {:argv  (cond-> (into [(or bin "claude") "--print"
                             ;; stream-json in --print mode is refused without --verbose.
                             "--verbose" "--output-format=stream-json"
                             "--setting-sources" "user,project"]
                            (case profile
                              :full      ["--dangerously-skip-permissions"]
                              ;; --tools narrows only the BUILT-IN set; --strict-mcp-config keeps the
                              ;; MCP servers discovered from cwd away too.
                              :none      ["--dangerously-skip-permissions" "--tools" "" "--strict-mcp-config"]
                              ;; Read-only is enforced by the CLI, never asked for in the prompt:
                              ;; restricted mode ignores the settings files an allow rule could widen
                              ;; it from, and dontAsk denies whatever the rules do not admit. Its
                              ;; conversation is kept as a transcript like every other call's, so a
                              ;; reviewer's spend is in the provider's logs with the rest.
                              :read-only ["--restricted" "--strict-mcp-config"
                                          "--permission-mode" "dontAsk" "--tools" "Bash,Read,Grep,Glob"]
                              ;; Under --dangerously-skip-permissions an allow rule restricts nothing,
                              ;; so a confined call trades it for dontAsk.
                              :confined  ["--permission-mode" "dontAsk" "--strict-mcp-config"
                                          "--tools" "Read,Grep,Glob,Write,Edit,Bash"]))
                ;; Variadic: the next option ends its list.
                true                         (into (cons "--disallowedTools" call-disallowed-tools))
                model                        (into ["--model" model])
                (and session-id resume?)     (into ["--resume" session-id])
                (and session-id (not resume?)) (into ["--session-id" session-id])
                system-prompt                (into ["--append-system-prompt" system-prompt])
                schema                       (into ["--json-schema" schema])
                (and (= :full profile) (seq hooks)) (into ["--settings" (json/write-str {:hooks hooks})])
                (seq readable)               (into (mapcat (fn [d] ["--add-dir" d]) readable))
                ;; Last of the options: variadic, it would take whatever option followed as a rule.
                (and (= :read-only profile) (seq commands))
                (into (cons "--allowedTools" (map #(str "Bash(" % ":*)") commands)))
                (= :confined profile)        (into (cons "--allowedTools" (confined-rules call)))
                ;; `--` keeps the prompt from being read as one more value of a variadic option.
                (not stdin?)                 (into ["--" prompt]))
       :env   call-env
       :stdin (when stdin? prompt)}
      (and contained? (= :read-only profile)) (assoc :reads-only {:agent-home "claude" :writes []}))))

(defn- log-text
  "The log at `log-path` from byte `from` on, as text; nil when it cannot be read."
  [log-path from]
  (try
    (sealed/read-text log-path from)
    (catch Exception _ nil)))

(defn- call-events
  "Every JSON event of the stream `log`, in order."
  [log]
  (vec (keep #(when (str/starts-with? % "{")
                (try (json/read-str % :key-fn keyword) (catch Exception _ nil)))
             (some-> log str/split-lines))))

(def ^:private file-tool-path
  "Where each file tool names what it reads, in the input a permission denial echoes back."
  {"Read" :file_path "Glob" :path "Grep" :path})

(defn- tool-call
  "One tool_use block as the provider-neutral tool call the report carries: what it did (:op —
   :write, :edit, :write-unknown for a write it does not state, :shell, :read, :other), the :path
   a file tool names, a write's whole :content, an edit's :edits [{:old :new :all?}], a shell's
   :command, and :error? when its result came back an error."
  [{:keys [id name input]} failed]
  (let [path (or (:file_path input) (:notebook_path input) (:path input))]
    (cond-> {:op (case name
                   "Write"        :write
                   ("Edit" "MultiEdit") :edit
                   "NotebookEdit" :write-unknown
                   "Bash"         :shell
                   ("Read" "Grep" "Glob") :read
                   :other)
             :error? (contains? failed id)}
      path               (assoc :path (str path))
      (= "Write" name)   (assoc :content (str (:content input)))
      (= "Edit" name)    (assoc :edits [{:old (:old_string input) :new (:new_string input)
                                         :all? (boolean (:replace_all input))}])
      (= "MultiEdit" name) (assoc :edits (mapv (fn [{:keys [old_string new_string replace_all]}]
                                                 {:old old_string :new new_string :all? (boolean replace_all)})
                                               (:edits input)))
      (= "Bash" name)    (assoc :command (str (:command input))))))

(defn- usage-of
  "A result event's token usage, as the report states it."
  [{:keys [input_tokens output_tokens cache_read_input_tokens cache_creation_input_tokens]}]
  (let [u (cond-> {}
            input_tokens                (assoc :input input_tokens)
            output_tokens               (assoc :output output_tokens)
            cache_read_input_tokens     (assoc :cache-read cache_read_input_tokens)
            cache_creation_input_tokens (assoc :cache-write cache_creation_input_tokens))]
    (when (seq u) (assoc u :total (reduce + (vals u))))))

(def ^:private token-kinds
  {:input_tokens :input :output_tokens :output
   :cache_read_input_tokens :cache-read :cache_creation_input_tokens :cache-write})

(defn- message-tokens
  "The tokens the assistant messages among stream-json events `evs` spent, by model and kind: each
   message once, by its id, at the largest count any of its lines shows (a message written across
   several lines carries its usage on each); a subagent's messages, which the stream carries too,
   among them."
  [evs]
  (->> evs
       (reduce (fn [acc {:keys [type message]}]
                 (let [{:keys [id model usage]} message]
                   (if (and (= "assistant" type) (string? id) (map? usage) (not= "<synthetic>" model))
                     (update acc id (fn [m]
                                      (assoc (merge-with max (dissoc m ::model)
                                                         (into {} (keep (fn [[k v]] (when (int? (get usage k)) [v (get usage k)])))
                                                               token-kinds))
                                             ::model (str (or model "unknown")))))
                     acc)))
               {})
       vals
       (reduce (fn [acc m] (update acc (::model m) #(merge-with + (or % {}) (dissoc m ::model)))) {})))

(defn ^{:malli/schema [:=> [:cat [:map [:stdout :string]]] [:map-of :string [:map-of :keyword :int]]]} tokens
  "The tokens an Attempt's stream-json output `stdout` records it spent, by model and kind — each
   message counted once, by its id, as metrology's :agents pass counts it."
  [{:keys [stdout]}]
  (message-tokens (events stdout (fn [acc o] (conj acc o)) [])))

(defn- usage-limit
  "The account usage limit a call died on, from the LAST `rate_limit_event` it saw — {:type
   \"five_hour\" :resets-at-ms <epoch ms>} — or nil when that event did not reject. Claude emits
   one per request, mostly `allowed`; only the last says whether the account could still spend
   when the agent stopped."
  [event]
  (let [{:keys [status resetsAt rateLimitType]} (:rate_limit_info event)]
    (when (= "rejected" status)
      {:type rateLimitType :resets-at-ms (some-> resetsAt long (* 1000))})))

(defn- api-error
  "The API error the CLI itself says ended the call — {:status 401 :type \"authentication_error\"} —
   from the fields it sets on its own events, never from text: the `result` event's
   `api_error_status`/`api_error_type`, else the last assistant event it marked
   `is_api_error_message`. A tool's output (an HTTP 401 a turn fetched) travels inside a message's
   content and sets none of them. nil when the CLI reported no API error."
  [result events]
  (let [of (fn [e] (when (or (:api_error_status e) (:api_error_type e))
                     (cond-> {}
                       (int? (:api_error_status e)) (assoc :status (:api_error_status e))
                       (string? (:api_error_type e)) (assoc :type (:api_error_type e))
                       (string? (:error e)) (assoc :error (:error e)))))]
    (or (some-> result of)
        (some-> (last (filter #(and (= "assistant" (:type %)) (true? (:is_api_error_message %))) events)) of))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :map]} report-of
  "The provider-neutral report `read-call` reads, of the stream-json text `log` a call wrote."
  [log]
  (let [events  (call-events log)
        sid     (some #(when (and (= "system" (:type %)) (= "init" (:subtype %))) (:session_id %)) events)
        result  (last (filter #(= "result" (:type %)) events))
        limit   (usage-limit (last (filter #(= "rate_limit_event" (:type %)) events)))
        blocks  (fn [type] (for [e events
                                 :let [c (get-in e [:message :content])]
                                 :when (sequential? c)
                                 b c :when (and (map? b) (= type (:type b)))]
                             b))
        failed  (set (keep #(when (true? (:is_error %)) (:tool_use_id %)) (blocks "tool_result")))
        calls   (mapv #(tool-call % failed) (blocks "tool_use"))
        denials (:permission_denials result)
        text    (:result result)
        lines   (some->> log str/split-lines (map str/trim) (remove str/blank?))
        error?  (boolean (:is_error result))
        api-err (api-error result events)
        answered? (and result (not error?) (or (nil? (:subtype result)) (= "success" (:subtype result))))]
    (cond-> {:status        (cond limit :unavailable answered? :answered :else :failed)
             :result-error? error?
             :tool-calls    calls
             :tool-failed?  (boolean (or (seq denials) (seq failed)))
             :refused-reads (or (some->> denials
                                         (keep (fn [{:keys [tool_name tool_input]}]
                                                 (when-let [k (file-tool-path tool_name)]
                                                   (let [v (get tool_input k)]
                                                     (when-not (str/blank? (str v)) (str v))))))
                                         distinct vec)
                                [])}
      result                         (assoc :num-turns (:num_turns result))
      (some? (:structured_output result)) (assoc :answer (:structured_output result))
      (and result (nil? (:structured_output result)) text) (assoc :answer text)
      text                           (assoc :result-text text)
      (= "malformed_tool_use_exhausted" (:terminal_reason result)) (assoc :cause :malformed-tool-use)
      sid                            (assoc :session-id sid)
      (usage-of (:usage result))     (assoc :usage (usage-of (:usage result)))
      (seq (message-tokens events))  (assoc :tokens (message-tokens events))
      api-err                        (assoc :api-error api-err)
      limit                          (assoc :usage-limit limit
                                            :unavailable (cond-> {:signal :usage-limit}
                                                           (not (str/blank? (str text))) (assoc :message (str/trim (str text)))))
      ;; A failed call's own words are what its log would end on, were they not buried in a
      ;; JSON event.
      (or (and error? (not (str/blank? (str text)))) (seq lines))
      (assoc :last-line (if (and error? (not (str/blank? (str text)))) (str/trim (str text)) (last lines))))))

(defn ^{:malli/schema [:function [:=> [:cat :string] :map] [:=> [:cat :string :int] :map]]} read-call
  "The stream a call left at `log-path`, read as the call's provider-neutral report — what the log
   alone says; `nido.coordinator.agent/launch!` adds what the process said (its exit, its budget):
     :status         :answered when the stream ended on a successful result, :unavailable when the
                     account refused it, :failed otherwise
     :answer         the structured answer when a schema was asked for, else the final text
     :result-text    the agent's final words, also on an error
     :result-error?  whether it ended on an error it stated
     :num-turns      how many turns it took; nil when no result arrived (killed, or died mid-turn)
     :cause          :malformed-tool-use when it kept writing tool calls it could not parse
     :session-id     the resume handle
     :tool-calls     every tool call it made (`tool-call`), in order
     :tool-failed?   whether a call of its was refused or errored
     :refused-reads  the paths a file tool was denied, in the order first denied — each a read
                     nido did not grant
     :usage          its token usage
     :tokens         what its messages spent, by model and kind, each message once by its id
     :api-error      {:status :type :error} the API error the CLI itself reported ending the call
     :usage-limit    {:type :resets-at-ms} when the account's usage limit refused it
     :unavailable    {:signal :usage-limit :message} likewise
     :last-line      the last non-blank line of the log

   With `from`, only what the log holds from that byte on is read: the output of the one call
   that started writing there, in a log earlier calls appended to."
  ([log-path] (read-call log-path 0))
  ([log-path from] (report-of (log-text log-path from))))

(defn ^:export -main
  "`hook <run-dir>`: answer one PreToolUse event on stdin. `guard <cwd> [<writable-dir>…]`: refuse
   a file edit into working copy `cwd` outside every writable dir, for a read-only turn.
   `supervise <argv…>`: run Claude, ending it at its first deferral. `stop <run-dir>`: answer one
   Stop event on stdin."
  [& [cmd arg & more]]
  (case cmd
    "hook"      (let [event (json/read-str (slurp *in*) :key-fn keyword)]
                  (println (json/write-str (hook-decision arg event))))
    "guard"     (when-let [d (guard-decision arg more (json/read-str (slurp *in*) :key-fn keyword))]
                  (println (json/write-str d)))
    "stop"      (when-let [d (stop-decision arg (json/read-str (slurp *in*) :key-fn keyword))]
                  (println (json/write-str d)))
    "supervise" (System/exit (supervise (cons arg more)))
    nil))
