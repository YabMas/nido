(ns nido.executor.claude-test
  "The Claude Code executor's resumption: what the agent reads as its ask's answer."
  (:require
   [babashka.fs :as fs]
   [clojure.data.json :as json]
   [clojure.edn :as edn]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.executor.claude :as claude]
   [nido.platform.claude-accounts :as accounts]))

(defn- answer-read
  "The answer the agent reads on resuming with `resolution`, as the run's hook hands it over."
  [resolution]
  (let [dir (str (fs/create-temp-dir))]
    (try
      (spit (str (fs/path dir "claude-session-id")) "sid")
      (let [{:keys [files]} ((:launch (claude/executor {:src "/src"}))
                             {:job-dir dir :dir dir :attempt 2 :spec {}
                              :resolution resolution :resolved-call "call-1"})]
        (doseq [[f content] files] (spit f content))
        (get-in (claude/hook-decision dir {:tool_use_id "call-1" :tool_input {:question "q"}})
                [:hookSpecificOutput :updatedInput :answer]))
      (finally (fs/delete-tree dir)))))

(deftest a-withdrawn-ask-reads-as-withdrawn-with-its-reason
  (is (= "Withdrawn without an answer: The person answered in chat."
         (answer-read {:refused "The person answered in chat."})))
  (is (= "Withdrawn without an answer: taken-over" (answer-read {:refused :taken-over}))))

(deftest an-answer-and-a-return-read-as-before
  (is (= "Answer: go" (answer-read {:answered "go"})))
  (is (re-find #"^Not answered yet\. .*look again$" (answer-read {:returned "look again"}))))

(deftest a-resolution-file-is-read-back-as-written
  ;; The hook reads the file launch wrote; keep the two in one shape.
  (let [dir (str (fs/create-temp-dir))]
    (try
      (spit (str (fs/path dir "claude-session-id")) "sid")
      (let [{:keys [files]} ((:launch (claude/executor {:src "/src"}))
                             {:job-dir dir :dir dir :attempt 2 :spec {}
                              :resolution {:refused :taken-over} :resolved-call "call-1"})
            [_ content] (first (filter #(re-find #"resolution\.edn$" (key %)) files))]
        (is (= {:call "call-1" :text "Withdrawn without an answer: taken-over"}
               (edn/read-string content))))
      (finally (fs/delete-tree dir)))))

(deftest every-run-reaches-the-directories-it-was-given
  ;; A unit's turn runs in its bare worktree; nido's skills, which a trigger's turn is told to run,
  ;; reach it only through --add-dir.
  (let [dir (str (fs/create-temp-dir))]
    (try
      (let [argv (fn [opts run]
                   (when (= 2 run) (spit (str (fs/path dir "claude-session-id")) "sid"))
                   (:argv ((:launch (claude/executor (assoc opts :src "/src")))
                           {:job-dir dir :dir dir :attempt run :spec {:instructions "/triage-slack"}})))]
        (doseq [run [1 2]]
          (let [a (argv {:add-dirs ["/home/me/Code/nido"]} run)
                i (.indexOf ^java.util.List a "--add-dir")]
            (is (= "/home/me/Code/nido" (nth a (inc i))))
            (is (.startsWith ^String (nth a (+ 2 i)) "--") "the next option ends the variadic list")))
        (is (not-any? #{"--add-dir"} (argv {} 1))))
      (finally (fs/delete-tree dir)))))

(deftest every-run-carries-the-hooks-it-was-given
  ;; A run loads no local settings, so nido's commit gate — which a session's directory holds only
  ;; there — reaches it only through the settings the executor writes.
  (let [dir (str (fs/create-temp-dir))]
    (try
      (spit (str (fs/path dir "claude-session-id")) "sid")
      (let [gate  {:matcher "Bash" :hooks [{:type "command" :command "the-gate"}]}
            hooks (fn [opts attempt spec]
                    (let [{:keys [files argv]} ((:launch (claude/executor (merge {:src "/src"} opts)))
                                                {:job-dir dir :dir dir :attempt attempt :spec (merge {:instructions "i"} spec)})]
                      (is (= "user,project" (second (drop-while #(not= "--setting-sources" %) argv))))
                      (:hooks (json/read-str (get files (str (fs/path dir "settings.json"))) :key-fn keyword))))]
        (doseq [attempt [1 2], spec [{} {:read-only? true :cwd "/w"} {:ask? false}]
                :let [own (hooks {} attempt spec)
                      all (hooks {:hooks {:PreToolUse [gate]}} attempt spec)]]
          (is (= (conj (:PreToolUse own) gate) (:PreToolUse all)) "beside every hook of the executor's own")
          (is (= (:Stop own) (:Stop all)))))
      (finally (fs/delete-tree dir)))))

(deftest a-turn-in-a-session-worktree-is-briefed-on-its-session
  ;; A unit's turn works in its session's worktree, where the session's bring-up wrote its briefing
  ;; (services, ports, exports, rules); Codex reads it there itself, Claude is handed it.
  (let [dir (str (fs/create-temp-dir))
        wt  (str (fs/create-temp-dir))]
    (try
      (let [argv (fn [spec] (:argv ((:launch (claude/executor {:src "/src"}))
                                    {:job-dir dir :dir dir :attempt 1 :spec (merge {:instructions "go"} spec)})))
            file (str (fs/path wt "AGENTS.override.md"))]
        (is (not-any? #{"--append-system-prompt-file"} (argv {:cwd wt})) "no briefing written: none handed")
        (is (not-any? #{"--append-system-prompt-file"} (argv {})) "no working directory: none handed")
        (spit file "# Nido-managed session\nrepl on 7888\n")
        (let [a (argv {:cwd wt})
              i (.indexOf ^java.util.List a "--append-system-prompt-file")]
          (is (pos? i))
          (is (= file (nth a (inc i))))
          (is (= ["--" "go"] (take-last 2 a)) "the prompt stays last")))
      (finally (fs/delete-tree dir) (fs/delete-tree wt)))))

(deftest a-read-only-turn-may-not-edit-its-working-copy
  (let [dir (str (fs/create-temp-dir))]
    (try
      (let [hooks (fn [spec]
                    (let [{:keys [files]} ((:launch (claude/executor {:src "/src"}))
                                           {:job-dir dir :dir dir :attempt 1 :spec (merge {:instructions "i"} spec)})]
                      (->> (get files (str (fs/path dir "settings.json"))) json/read-str
                           (#(get-in % ["hooks" "PreToolUse"])) (map #(get % "matcher")))))
            guard #'claude/guard-decision]
        (is (some #{"Edit|MultiEdit|Write|NotebookEdit"} (hooks {:read-only? true :cwd "/w"})))
        (is (= 1 (count (hooks {:cwd "/w"}))) "a turn that may build has the ask hook alone")
        (is (some? (guard "/w" {:tool_input {:file_path "/w/src/a.clj"}})))
        (is (some? (guard "/w" {:cwd "/w" :tool_input {:file_path "src/a.clj"}})) "relative to the tool's cwd")
        (is (nil? (guard "/w" {:tool_input {:file_path "/tmp/report.edn"}})) "a report elsewhere is the skill's")
        (is (nil? (guard "/w" {:tool_input {:file_path "/wx/a"}}))))
      (finally (fs/delete-tree dir)))))

(deftest a-read-only-turn-may-edit-its-writable-dirs
  (let [dir (str (fs/create-temp-dir))]
    (try
      (let [guard   #'claude/guard-decision
            command (fn [spec]
                      (let [{:keys [files]} ((:launch (claude/executor {:src "/src"}))
                                             {:job-dir dir :dir dir :attempt 1 :spec (merge {:instructions "i"} spec)})]
                        (->> (get files (str (fs/path dir "settings.json"))) json/read-str
                             (#(get-in % ["hooks" "PreToolUse"]))
                             (some #(when (= "Edit|MultiEdit|Write|NotebookEdit" (get % "matcher"))
                                      (get-in % ["hooks" 0 "command"]))))))]
        (is (str/ends-with? (command {:read-only? true :cwd "/w" :writable ["/w/canvas"]})
                            "guard '/w' '/w/canvas'")
            "the hook is handed the spec's writable dirs")
        (is (str/ends-with? (command {:read-only? true :cwd "/w"}) "guard '/w'"))
        (testing "each path reaches the guard as one argument, byte for byte"
          (let [cmd (command {:read-only? true :cwd "/w x" :writable ["/w x/design specs" "/w x/it's"]})
                {:keys [out]} (shell/sh "sh" "-c" (str "set -- " (subs cmd (+ (str/index-of cmd " guard ") 7))
                                                         "; printf '%s\\n' \"$@\""))]
            (is (= ["/w x" "/w x/design specs" "/w x/it's"] (str/split-lines out)))))
        (is (nil? (guard "/w" ["/w/canvas"] {:tool_input {:file_path "/w/canvas/review/core.clj"}}))
            "an edit under a writable dir is admitted")
        (is (nil? (guard "/w" ["/w/canvas"] {:cwd "/w" :tool_input {:file_path "canvas/a.clj"}})))
        (is (some? (guard "/w" ["/w/canvas"] {:tool_input {:file_path "/w/src/a.clj"}}))
            "every other path in the working copy is denied as before")
        (is (some? (guard "/w" ["/w/canvas"] {:tool_input {:file_path "/w/canvasx/a.clj"}})))
        (is (some? (guard "/w" ["/w/canvas"] {:tool_input {:file_path "/w/canvas"}}))
            "the dir itself is no path under it")
        (is (some? (guard "/w" ["/w/canvas"] {:tool_input {:file_path "/w/canvas/../src/a.clj"}}))
            "a path is read canonical, so no .. walks out of the dir")
        (is (some? (guard "/w" nil {:tool_input {:file_path "/w/canvas/a.clj"}}))
            "a turn with no writable dirs is held exactly as before"))
      (finally (fs/delete-tree dir)))))

;; ── an ask the agent was woken past ──────────────────────────────────────────

(defn- result-line [m] (json/write-str (merge {:type "result" :subtype "success"} m)))

(def ^:private deferred-ask
  (result-line {:stop_reason "tool_deferred"
                :deferred_tool_use {:id "toolu_01EjtRm65T17YPeFTr218aSd" :name "mcp__nido__ask"
                                    :input {:question "How should the stack handle it?"
                                            :explored "The copy fails with 55P03." :recommendation "Accept it."}}}))

(def ^:private woken-past-it
  ;; ws-20261120-d22b85's run: a Monitor's notification woke the agent past its deferred ask, which
  ;; Claude answered as an internal error, and the agent ended on end_turn.
  [deferred-ask
   (json/write-str {:type "system" :subtype "task_notification" :status "stopped"})
   (json/write-str {:type "system" :subtype "init"})
   (result-line {:stop_reason "end_turn" :result "The ask card may not have been posted."})])

(defn- write-out! [dir lines]
  (fs/create-dirs dir)
  (spit (str (fs/path dir "out")) (str (str/join "\n" lines) "\n")))

(defn- out-of
  "What the executor reads of an Attempt kept in `dir`: the directory, and its stdout."
  [dir]
  {:dir dir :stdout (slurp (str (fs/path dir "out")))})

(deftest an-ask-the-agent-was-woken-past-is-still-the-runs-outcome
  (let [dir (str (fs/create-temp-dir))
        outcome (:outcome (claude/executor {:src "/src"}))]
    (try
      (write-out! dir woken-past-it)
      (is (= {:outcome :asked
              :call {:id "toolu_01EjtRm65T17YPeFTr218aSd" :question "How should the stack handle it?"
                     :explored "The copy fails with 55P03." :recommendation "Accept it."}}
             (outcome (out-of dir))))
      (write-out! dir [deferred-ask])
      (is (= :asked (:outcome (outcome (out-of dir)))) "a run that stopped at its ask, as before")
      (write-out! dir [(result-line {:stop_reason "end_turn" :result "done"})])
      (is (= :completed (:outcome (outcome (out-of dir)))))
      (finally (fs/delete-tree dir)))))

(deftest a-containers-agent-runs-under-an-account-that-is-marked-spent-where-it-refused
  (let [{:keys [launch after after!]} (claude/executor {:src "/src"})
        spent  (atom nil)
        start  (fn [driver] (launch {:job-dir "/j" :dir "/j/a" :attempt 1 :driver driver :spec {:instructions "go"}}))
        limit  (json/write-str {:type "rate_limit_event"
                                :rate_limit_info {:status "rejected" :resetsAt 5 :rateLimitType "five_hour"}})]
    (with-redefs [accounts/for-call (fn [_] {:account "work" :token "t"})
                  accounts/spent!   (fn [& args] (reset! spent args))]
      (let [{:keys [env executor-state]} (start :container)]
        (is (= ["work" "t"] (map env ["NIDO_CLAUDE_ACCOUNT" "CLAUDE_CODE_OAUTH_TOKEN"])))
        (is (= "work" (:account executor-state)) "its record names it, and never holds its token")
        (is (= #{:conversation :account} (set (keys executor-state))))
        (is (nil? (after {:executor-state executor-state :stdout (result-line {:result "done"})})))
        (is (nil? (after {:executor-state {:conversation "c"} :stdout limit})) "it ran under none")
        (let [left (after {:executor-state executor-state :stdout limit})]
          (is (= {:account "work" :until 5000 :why "usage limit five_hour"} left))
          (is (nil? @spent) "saying it marks nothing")
          (after! left)
          (is (= ["work" 5000 "usage limit five_hour"] @spent))))
      (let [{:keys [env executor-state]} (start :darwin)]
        (is (nil? (:account executor-state)) "outside a container its agent logs in by itself")
        (is (not (contains? env "CLAUDE_CODE_OAUTH_TOKEN")))))))

(deftest a-resumption-re-offers-a-pending-ask-and-tells-one-that-is-not
  (let [tdir (str (fs/create-temp-dir))
        argv (fn []
               (:argv ((:launch (claude/executor {:src "/src"}))
                       {:job-dir tdir :dir (str (fs/path tdir "attempt-2")) :attempt 2 :spec {}
                        :resolution {:answered "Accept it and file a follow-up."}
                        :resolved-call "toolu_01EjtRm65T17YPeFTr218aSd"
                        :previous-stdout (slurp (str (fs/path tdir "run-1" "out")))})))
        prompt (fn [a] (let [i (.indexOf ^java.util.List a "--")] (when (<= 0 i) (nth a (inc i)))))]
    (try
      (spit (str (fs/path tdir "claude-session-id")) "sid")
      (write-out! (str (fs/path tdir "run-1")) [deferred-ask])
      (is (nil? (prompt (argv))) "the call is pending: resuming re-offers it")
      (write-out! (str (fs/path tdir "run-1")) woken-past-it)
      (let [p (prompt (argv))]
        (is (some? p) "no call is pending: the resolution goes in as a prompt")
        (is (str/includes? p "Answer: Accept it and file a follow-up."))
        (is (str/includes? p "toolu_01EjtRm65T17YPeFTr218aSd")))
      (finally (fs/delete-tree tdir)))))

(deftest a-run-prompted-past-an-argument-s-limit-reads-it-from-a-file
  ;; Reported from clutch brian: a drain coordinator's brief grew past the 128 KiB Linux allows one
  ;; argument, so every start failed and nothing woke the drain again.
  (let [tdir   (str (fs/create-temp-dir))
        big    (apply str (repeat 131072 "x"))
        launch (fn [m] ((:launch (claude/executor {:src "/src"}))
                        (merge {:job-dir tdir :dir (str (fs/path tdir "a")) :attempt 1 :spec {}} m)))
        sent   (fn [{:keys [files]}]
                 (some-> (get files (str (fs/path tdir "a" "in.jsonl")))
                         (json/read-str :key-fn keyword) (get-in [:message :content])))
        on-stdin? (fn [{:keys [argv]}]
                    (and (some #{(str (fs/path tdir "a" "in.jsonl"))} argv)
                         (some #{"stream-json"} argv)
                         (not-any? #{"--"} argv)
                         (every? #(< (count %) 100000) argv)))]
    (try
      (testing "a first run's instructions"
        (let [l (launch {:spec {:instructions big}})]
          (is (on-stdin? l))
          (is (= [{:type "text" :text big}] (sent l)))))
      (testing "a resolution a resumed run is told"
        (spit (str (fs/path tdir "claude-session-id")) "sid")
        (write-out! (str (fs/path tdir "run-1")) woken-past-it)
        (let [l (launch {:attempt 2 :resolution {:answered big} :resolved-call "toolu_01EjtRm65T17YPeFTr218aSd"
                         :previous-stdout (slurp (str (fs/path tdir "run-1" "out")))})]
          (is (on-stdin? l))
          (is (str/includes? (:text (first (sent l))) big))))
      (testing "a short one stays an argument"
        (let [l (launch {:spec {:instructions "go"}})]
          (is (= ["--" "go"] (take-last 2 (:argv l))))
          (is (nil? (sent l)))))
      (finally (fs/delete-tree tdir)))))

(deftest a-fresh-attempt-starts-a-new-conversation
  ;; It follows an Attempt the host refused, whose conversation may never have begun: nothing to
  ;; resume, and nothing read from the Job's directory.
  (let [tdir (str (fs/create-temp-dir))]
    (try
      (let [{:keys [argv files executor-state]}
            ((:launch (claude/executor {:src "/src"}))
             {:job-dir tdir :dir (str (fs/path tdir "attempt-2")) :attempt 2 :fresh? true
              :spec {:instructions "go"}})
            sid (:conversation executor-state)]
        (is (= ["--session-id" sid] (take 2 (drop (.indexOf ^java.util.List argv "--session-id") argv))))
        (is (not-any? #{"--resume"} argv))
        (is (= "go" (last argv)) "prompted with its instructions, as a first Attempt is")
        (is (= sid (get files (str (fs/path tdir "claude-session-id")))) "the new conversation is the Job's"))
      (finally (fs/delete-tree tdir)))))

(defn- alive? [pid] (zero? (.waitFor (.start (ProcessBuilder. ^java.util.List ["kill" "-0" (str pid)])))))

(deftest a-run-ends-with-its-background-tasks-at-its-deferral
  (let [dir (str (fs/create-temp-dir))
        pid-file (str (fs/path dir "bg.pid"))
        script (str "sleep 60 & echo $! > " pid-file "; echo '" deferred-ask "'; sleep 60; "
                    "echo '{\"type\":\"result\",\"stop_reason\":\"end_turn\"}'")]
    (try
      (let [t0 (System/currentTimeMillis)
            out (with-out-str (claude/supervise ["sh" "-c" script]))
            bg (parse-long (str/trim (slurp pid-file)))]
        (is (< (- (System/currentTimeMillis) t0) 20000) "it did not wait for the process to exit")
        (is (str/includes? out "tool_deferred") "the output is passed through")
        (is (not (str/includes? out "end_turn")) "nothing woke the agent past its ask")
        (Thread/sleep 200)
        (is (not (alive? bg)) "the background task it started is ended too"))
      (finally (fs/delete-tree dir)))))

(deftest a-turn-with-nobody-to-ask-is-offered-no-ask-tool
  (let [dir (str (fs/create-temp-dir))]
    (try
      (let [launch (fn [spec] ((:launch (claude/executor {:src "/src"}))
                               {:job-dir dir :dir dir :attempt 1 :spec (assoc spec :instructions "/review-queue")}))
            servers (fn [{:keys [files]}]
                      (-> (get files (str (fs/path dir "mcp.json"))) (json/read-str :key-fn keyword) :mcpServers))
            disallowed (fn [{:keys [argv]}]
                         (let [i (.indexOf ^java.util.List argv "--disallowedTools")]
                           (set (take-while #(not (str/starts-with? % "--")) (drop (inc i) argv)))))]
        (is (contains? (servers (launch {})) :nido))
        (is (not (contains? (disallowed (launch {})) "mcp__nido__ask")))
        (is (not (contains? (servers (launch {:ask? false})) :nido)))
        (is (contains? (disallowed (launch {:ask? false})) "mcp__nido__ask")))
      (finally (fs/delete-tree dir)))))

;; ── the one-shot call ───────────────────────────────────────────────────────

(defn- call-argv [call] (claude/call-argv (merge {:first-message "hi"} call)))
(defn- argv [call] (:argv (call-argv call)))
(defn- flag-value [args flag] (second (drop-while #(not= flag %) args)))
(defn- after [args flag] (vec (rest (drop-while #(not= flag %) args))))

(deftest a-call-never-loads-the-local-settings-source
  (doseq [tools [nil :full :none :read-only :confined]]
    (is (= "user,project" (flag-value (argv {:tools tools}) "--setting-sources")) (str tools))))

(deftest a-call-with-an-open-shell-carries-the-hooks-it-was-given
  (let [hooks {:PreToolUse [{:matcher "Bash" :hooks [{:type "command" :command "the-gate"}]}]}
        given (fn [call] (some-> (second (drop-while #(not= "--settings" %) (:argv (claude/call-argv (merge {:first-message "x"} call)))))
                                 (json/read-str :key-fn keyword)))]
    (is (= {:hooks hooks} (given {:tools :full :hooks hooks})))
    (is (nil? (given {:tools :full})))))

(deftest a-call-is-offered-no-way-to-schedule-itself-or-ask-a-dialog
  (let [args (argv {:tools :none})]
    (is (= ["--disallowedTools" "ScheduleWakeup" "AskUserQuestion"]
           (take 3 (drop-while #(not= "--disallowedTools" %) args))))
    (is (= ["--" "hi"] (take-last 2 args)) "and no variadic flag can swallow the prompt")))

(deftest a-call-runs-everything-in-the-foreground
  (let [env (:env (call-argv {}))]
    (is (= "1" (env "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS")))
    (is (= "1" (env "CLAUDE_CODE_DISABLE_CRON")))
    (is (= "0" (env "CLAUDE_CODE_PRINT_BG_WAIT_CEILING_MS")) "the budget is the one clock")
    (is (and (contains? env "CLAUDECODE") (nil? (env "CLAUDECODE")))
        "cleared: the call is no nested session")))

(deftest every-call-keeps-its-conversation-as-a-transcript
  (doseq [tools [nil :full :none :read-only :confined]]
    (is (not (some #{"--no-session-persistence"} (argv {:tools tools})))
        (str tools " — a reviewer's conversation is in the provider's logs like every other's"))))

(deftest each-tools-profile-is-enforced-by-the-cli
  (testing ":full skips permissions, as a fixer runs"
    (let [args (argv {})]
      (is (some #{"--dangerously-skip-permissions"} args))
      (is (not (some #{"--tools"} args)))))
  (testing ":none has no tools and no ambient MCP server"
    (let [args (argv {:tools :none})]
      (is (= "" (flag-value args "--tools")))
      (is (some #{"--strict-mcp-config"} args))))
  (testing ":read-only cannot write, and its shell runs only the commands named"
    (let [args (argv {:tools :read-only :commands ["jj --ignore-working-copy diff" "grep"]})]
      (is (some #{"--restricted"} args) "the settings an allow rule could widen it from are ignored")
      (is (= "dontAsk" (flag-value args "--permission-mode")))
      (is (not (some #{"--dangerously-skip-permissions"} args)))
      (is (= "Bash,Read,Grep,Glob" (flag-value args "--tools")))
      (is (= ["Bash(jj --ignore-working-copy diff:*)" "Bash(grep:*)"] (after args "--allowedTools"))
          "--allowedTools is last — an option after it would be read as a rule")))
  (testing ":confined writes only where it is let, and runs only what it is let"
    (let [tmp  (str (fs/canonicalize (fs/create-temp-dir)))
          link (str (fs/path (fs/create-temp-dir) "link"))
          _    (fs/create-sym-link link tmp)
          args (argv {:tools :confined :writable-files [(str link "/out.json")] :writable [(str tmp "/canvas")]
                      :commands ["jj --ignore-working-copy log"] :exact-commands ["bb nido:design:check"]})
          rules (set (after args "--allowedTools"))]
      (is (= "dontAsk" (flag-value args "--permission-mode")))
      (is (not (some #{"--dangerously-skip-permissions"} args)))
      (is (= "Read,Grep,Glob,Write,Edit,Bash" (flag-value args "--tools")))
      (is (every? rules ["Read" "Grep" "Glob" (str "Edit(/" tmp "/canvas/**)")
                         "Bash(jj --ignore-working-copy log:*)" "Bash(bb nido:design:check)"]))
      (is (rules (str "Edit(/" link "/out.json)")) "the path as given")
      (is (rules (str "Edit(/" tmp "/out.json)")) "and as the symlink resolves"))))

(deftest a-model-is-a-tier-or-a-name-and-absent-is-the-cli-s-choice
  (is (= "haiku" (flag-value (argv {:model :light}) "--model")))
  (is (= "opus" (flag-value (argv {:model :strong}) "--model")))
  (is (= "sonnet" (flag-value (argv {:model "sonnet"}) "--model")))
  (is (not (some #{"--model"} (argv {})))))

(deftest a-handle-records-or-resumes
  (is (= "sid" (flag-value (argv {:session-id "sid"}) "--session-id")))
  (is (= "sid" (flag-value (argv {:session-id "sid" :resume? true}) "--resume")))
  (is (not (some #{"--session-id"} (argv {:session-id "sid" :resume? true})))))

(deftest a-call-s-system-prompt-schema-and-readable-dirs
  (let [args (argv {:system-prompt "sys" :schema "{\"type\":\"object\"}" :readable ["/a" "/b"]})]
    (is (= "sys" (flag-value args "--append-system-prompt")))
    (is (= "{\"type\":\"object\"}" (flag-value args "--json-schema")) "the schema's text, inline")
    (is (= ["--add-dir" "/a" "--add-dir" "/b" "--" "hi"] (take-last 6 args)))))

(deftest a-prompt-too-large-for-an-argument-goes-on-stdin
  (let [big (apply str (repeat 150000 "x"))
        {:keys [argv stdin]} (call-argv {:first-message big})]
    (is (not-any? #{big "--"} argv) "Linux refuses an argument over 128 KiB")
    (is (= big stdin)))
  (is (nil? (:stdin (call-argv {})))))

(deftest a-read-only-call-says-what-its-container-is-to-let-it-write
  (let [call {:first-message "p" :tools :read-only :commands ["grep"]}]
    (is (= {:agent-home "claude" :writes []} (:reads-only (call-argv (assoc call :contained? true)))))
    (is (= (:argv (call-argv call)) (:argv (call-argv (assoc call :contained? true))))
        "the CLI refuses in it what it refuses anywhere")
    (is (nil? (:reads-only (call-argv call))))
    (is (nil? (:reads-only (call-argv {:first-message "p" :contained? true}))) "no other call is held to reading")))

(deftest a-read-only-prompt-goes-on-stdin-with-the-tool-limits-after-it
  (let [{:keys [argv stdin]} (call-argv {:first-message "review this" :tools :read-only
                                         :commands ["grep"] :readable ["/Code/svc"]})]
    (is (str/starts-with? stdin "review this"))
    (is (str/includes? stdin "Anything else is refused") "the shared prompt names rg and cat")
    (is (str/includes? stdin "/Code/svc"))
    (is (not (some #{"review this" "--"} argv)))))

;; ── its stream, read ────────────────────────────────────────────────────────

(defn- read-stream
  "`read-call` over a log holding `events` as stream-json, then `tail` verbatim."
  ([events] (read-stream events nil))
  ([events tail]
   (let [f (str (fs/path (fs/create-temp-dir) "l.log"))]
     (spit f (str (str/join (map #(str (json/write-str %) "\n") events)) tail))
     (claude/read-call f))))

(deftest a-successful-result-is-answered
  (let [r (read-stream [{:type "system" :subtype "init" :session_id "s1"}
                        {:type "result" :subtype "success" :is_error false :num_turns 4 :result "done"
                         :usage {:input_tokens 10 :output_tokens 5 :cache_read_input_tokens 100}}])]
    (is (= :answered (:status r)))
    (is (= "done" (:answer r)) "with no schema, the final text is the answer")
    (is (= "done" (:result-text r)))
    (is (= 4 (:num-turns r)))
    (is (false? (:result-error? r)))
    (is (= "s1" (:session-id r)))
    (is (= {:input 10 :output 5 :cache-read 100 :total 115} (:usage r)))))

(deftest a-structured-answer-is-the-answer
  (is (= {:findings []} (:answer (read-stream [{:type "result" :subtype "success" :is_error false
                                                :result "" :structured_output {:findings []}}])))))

(deftest an-error-is-failed-and-ends-on-its-own-words
  (let [r (read-stream [{:type "result" :subtype "error_during_execution" :is_error true :num_turns 1
                         :result "API Error: 500" :terminal_reason "malformed_tool_use_exhausted"}])]
    (is (= :failed (:status r)))
    (is (true? (:result-error? r)))
    (is (= :malformed-tool-use (:cause r)))
    (is (= "API Error: 500" (:last-line r)) "the words a JSON event would bury"))
  (let [r (read-stream [{:type "system" :subtype "init" :session_id "s"}])]
    (is (= :failed (:status r)) "no result: it died mid-turn")
    (is (nil? (:num-turns r)))))

(deftest a-rejected-rate-limit-is-the-agent-unavailable
  (let [r (read-stream [{:type "rate_limit_event" :rate_limit_info {:status "allowed"}}
                        {:type "rate_limit_event" :rate_limit_info {:status "rejected" :resetsAt 1790077200
                                                                    :rateLimitType "five_hour"}}
                        {:type "result" :is_error true :result "Claude AI usage limit reached"}])]
    (is (= :unavailable (:status r)))
    (is (= {:type "five_hour" :resets-at-ms 1790077200000} (:usage-limit r)))
    (is (= {:signal :usage-limit :message "Claude AI usage limit reached"} (:unavailable r))))
  (is (nil? (:usage-limit (read-stream [{:type "rate_limit_event" :rate_limit_info {:status "allowed_warning"}}
                                        {:type "result" :is_error false :result "ok"}])))
      "only the last event's rejection counts"))

(deftest its-tool-calls-are-read-as-provider-neutral-ops
  (let [use (fn [id name input] {:type "tool_use" :id id :name name :input input})
        r (read-stream [{:type "assistant" :message {:content [(use "1" "Write" {:file_path "/a" :content "A"})
                                                               (use "2" "Edit" {:file_path "/b" :old_string "x" :new_string "y"
                                                                                :replace_all true})
                                                               (use "3" "MultiEdit" {:file_path "/c" :edits [{:old_string "p" :new_string "q"}]})
                                                               (use "4" "Bash" {:command "ls"})
                                                               (use "5" "Read" {:file_path "/d"})
                                                               (use "6" "NotebookEdit" {:notebook_path "/e"})]}}
                        {:type "user" :message {:content [{:type "tool_result" :tool_use_id "4" :is_error true}]}}])]
    (is (= [{:op :write :path "/a" :content "A" :error? false}
            {:op :edit :path "/b" :edits [{:old "x" :new "y" :all? true}] :error? false}
            {:op :edit :path "/c" :edits [{:old "p" :new "q" :all? false}] :error? false}
            {:op :shell :command "ls" :error? true}
            {:op :read :path "/d" :error? false}
            {:op :write-unknown :path "/e" :error? false}]
           (:tool-calls r)))
    (is (:tool-failed? r) "a tool_result the CLI marked an error is a failed call")))

(deftest refused-reads-are-the-file-tool-denials
  (let [den (fn [tool input] {:tool_name tool :tool_use_id "x" :tool_input input})
        r (read-stream [{:type "result" :is_error false
                         :permission_denials [(den "Bash" {:command "ls /x"})
                                              (den "Glob" {:pattern "*.clj" :path "/svc"})
                                              (den "Read" {:file_path "/svc/a.clj"})
                                              (den "Read" {:file_path "/svc/a.clj"})]}])]
    (is (= ["/svc" "/svc/a.clj"] (:refused-reads r)) "a refused shell command is the narrowed shell")
    (is (:tool-failed? r) "a permission denial is a failed call"))
  (is (not (:tool-failed? (read-stream [{:type "user" :message {:content [{:type "tool_result" :is_error false}]}}
                                        {:type "result" :is_error false :permission_denials []}]))))
  (is (= [] (:refused-reads (claude/read-call "/no/such/log")))))

(deftest an-attempts-tokens-count-each-message-once-by-its-id
  (let [line (fn [id model usage] (json/write-str {:type "assistant" :message {:id id :model model :usage usage}}))
        out  (str/join "\n" [(line "m1" "opus" {:input_tokens 10 :output_tokens 1})
                             ;; the same message on a later line, its usage more complete
                             (line "m1" "opus" {:input_tokens 10 :output_tokens 7 :cache_read_input_tokens 3})
                             (line "m2" "haiku" {:input_tokens 2 :output_tokens 2 :cache_creation_input_tokens 4})
                             (line "m3" "<synthetic>" {:input_tokens 99})
                             "not json"
                             (json/write-str {:type "result" :usage {:input_tokens 1000}})])]
    (is (= {"opus" {:input 10 :output 7 :cache-read 3} "haiku" {:input 2 :output 2 :cache-write 4}}
           (claude/tokens {:stdout out})))
    (is (= {} (claude/tokens {:stdout ""})))))
