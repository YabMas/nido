(ns tasks.nido-work-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [babashka.fs :as fs]
   [nido.platform.enclosure.container :as container]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.launch :as launch]
   [nido.session.launcher :as launcher]
   [nido.session.service-job :as service-job]
   [tasks.nido-work :as work]))

(deftest builds-claude-invocation-with-injected-flags
  (let [mcp (str (fs/create-temp-file))]   ; exists → --mcp-config included
    (with-redefs [lifecycle/session-from-cwd
                  (fn [] {:project "brian" :session "fix/x"
                          :worktree "/Code/brian/.worktrees/fix/x"
                          :instance-id "brian--x"})
                  launcher/session-briefing (fn [_p _s _i] "BRIEF")
                  launcher/session-mcp-path (fn [_p _s] mcp)
                  launcher/nido-add-dirs    (fn [] ["/opt/nido"])]
      (let [{:keys [cmd dir]} (work/work-cmd* {:claude-bin "claude"})]
        (is (= "/Code/brian/.worktrees/fix/x" dir))
        (is (= "claude" (first cmd)))
        (is (= ["--append-system-prompt" "BRIEF"]
               (->> cmd (drop-while #(not= % "--append-system-prompt")) (take 2))))
        (is (= ["--mcp-config" mcp]
               (->> cmd (drop-while #(not= % "--mcp-config")) (take 2))))
        (is (= ["--add-dir" "/opt/nido"]
               (->> cmd (drop-while #(not= % "--add-dir")) (take 2))))))))

(deftest omits-mcp-when-absent
  (with-redefs [lifecycle/session-from-cwd
                (fn [] {:project "brian" :session "fix/x"
                        :worktree "/wt" :instance-id "brian--x"})
                launcher/session-briefing (fn [_ _ _] "B")
                launcher/session-mcp-path (fn [_ _] "/does/not/exist.json")
                launcher/nido-add-dirs    (fn [] ["/opt/nido"])]
    (is (not (some #{"--mcp-config"} (:cmd (work/work-cmd* {:claude-bin "claude"})))))))

(deftest builds-codex-invocation-with-agents-and-mcp-config
  (let [tmp (fs/create-temp-dir)
        mcp (str (fs/path tmp "mcp.json"))]
    (try
      (spit mcp "{\"mcpServers\":{\"postgres\":{\"command\":\"npx\",\"args\":[\"-y\",\"@modelcontextprotocol/server-postgres\",\"postgresql://u:p@localhost:5432/db\"],\"env\":{}}}}")
      (with-redefs [lifecycle/session-from-cwd
                    (fn [] {:project "brian" :session "fix/x"
                            :worktree "/Code/brian/.worktrees/fix/x"
                            :instance-id "brian--x"})
                    launcher/session-mcp-path (fn [_p _s] mcp)
                    launcher/nido-add-dirs (fn [] ["/opt/nido"])]
        (let [{:keys [cmd dir]} (work/work-cmd* {:agent :codex :codex-bin "codex"})]
          (is (= "/Code/brian/.worktrees/fix/x" dir))
          (is (= "codex" (first cmd)))
          (is (= ["--cd" "/Code/brian/.worktrees/fix/x"]
                 (->> cmd (drop-while #(not= % "--cd")) (take 2))))
          (is (= ["--sandbox" "workspace-write"]
                 (->> cmd (drop-while #(not= % "--sandbox")) (take 2))))
          (is (= ["--add-dir" "/opt/nido"]
                 (->> cmd (drop-while #(not= % "--add-dir")) (take 2))))
          (is (some #{"mcp_servers.postgres.command=\"npx\""} cmd))
          (is (some #{"mcp_servers.postgres.args=[\"-y\",\"@modelcontextprotocol/server-postgres\",\"postgresql://u:p@localhost:5432/db\"]"} cmd))))
      (finally
        (fs/delete-tree tmp)))))

(deftest codex-invocation-skips-http-mcp-servers
  ;; The session .mcp.json can now carry http servers (betterstack and the
  ;; like). They have no :command, and the -c overrides here only describe
  ;; codex's stdio shape — emitting them yields `command=null`.
  (let [tmp (fs/create-temp-dir)
        mcp (str (fs/path tmp "mcp.json"))]
    (try
      (spit mcp (str "{\"mcpServers\":{"
                     "\"betterstack\":{\"type\":\"http\",\"url\":\"https://mcp.betterstack.com\"},"
                     "\"chiasmus\":{\"type\":\"stdio\",\"command\":\"npx\",\"args\":[\"-y\",\"chiasmus\"]}}}"))
      (with-redefs [lifecycle/session-from-cwd
                    (fn [] {:project "brian" :session "fix/x"
                            :worktree "/Code/brian/.worktrees/fix/x"
                            :instance-id "brian--x"})
                    launcher/session-mcp-path (fn [_p _s] mcp)
                    launcher/nido-add-dirs (fn [] ["/opt/nido"])]
        (let [{:keys [cmd]} (work/work-cmd* {:agent :codex :codex-bin "codex"})]
          (is (some #{"mcp_servers.chiasmus.command=\"npx\""} cmd)
              "stdio servers are still translated")
          (is (not-any? #(str/includes? % "betterstack") cmd)
              "http servers are omitted rather than emitted with a null command")))
      (finally
        (fs/delete-tree tmp)))))

(deftest a-name-and-prompt-file-start-claude-named-on-that-turn
  (let [prompt (str (fs/create-temp-file))]
    (spit prompt "Do the thing.\nThen report.")
    (with-redefs [lifecycle/session-from-cwd
                  (fn [] {:project "nido" :session "kid" :worktree "/wt" :instance-id "nido--kid"})
                  launcher/session-briefing (fn [_ _ _] "B")
                  launcher/session-mcp-path (fn [_ _] "/does/not/exist.json")
                  launcher/nido-add-dirs    (fn [] ["/opt/nido"])]
      (let [{:keys [cmd]} (work/work-cmd* {:claude-bin "claude" :name "kid" :prompt-file prompt})]
        (is (= ["claude" "Do the thing.\nThen report."] (take 2 cmd))
            "the prompt precedes every flag, so the variadic --add-dir cannot swallow it")
        (is (= ["--name" "kid"] (->> cmd (drop-while #(not= % "--name")) (take 2))))))))

(deftest neither-option-leaves-the-invocation-as-it-was
  (with-redefs [lifecycle/session-from-cwd
                (fn [] {:project "nido" :session "kid" :worktree "/wt" :instance-id "nido--kid"})
                launcher/session-briefing (fn [_ _ _] "B")
                launcher/session-mcp-path (fn [_ _] "/does/not/exist.json")
                launcher/nido-add-dirs    (fn [] ["/opt/nido"])]
    (is (= ["claude" "--dangerously-skip-permissions" "--append-system-prompt" "B" "--add-dir" "/opt/nido"]
           (:cmd (work/work-cmd* {:claude-bin "claude"})))
        "no settings ride the command line: the gate is the worktree's launch baseline, and bypass is a flag")))

(deftest permissions-are-bypassed-by-the-flag
  (with-redefs [lifecycle/session-from-cwd
                (fn [] {:project "nido" :session "kid" :worktree "/wt" :instance-id "nido--kid"})
                launcher/session-briefing (fn [_ _ _] "B")
                launcher/session-mcp-path (fn [_ _] "/does/not/exist.json")
                launcher/nido-add-dirs    (fn [] ["/opt/nido"])]
    (let [cmd (:cmd (work/work-cmd* {:claude-bin "claude" :permission-mode "default"}))]
      (is (some #{"--dangerously-skip-permissions"} cmd)
          "a settings file cannot turn bypass on, so the flag does")
      (is (not-any? #{"--permission-mode"} cmd) "no other mode can be asked for"))))

(deftest a-model-is-passed-to-claude
  (with-redefs [lifecycle/session-from-cwd
                (fn [] {:project "nido" :session "kid" :worktree "/wt" :instance-id "nido--kid"})
                launcher/session-briefing (fn [_ _ _] "B")
                launcher/session-mcp-path (fn [_ _] "/does/not/exist.json")
                launcher/nido-add-dirs    (fn [] ["/opt/nido"])]
    (is (= ["--model" "claude-opus-5-5"]
           (->> (:cmd (work/work-cmd* {:claude-bin "claude" :model "claude-opus-5-5"}))
                (drop-while #(not= % "--model")) (take 2))))))

(deftest the-terminal-handoff-starts-the-agent-in-the-sessions-chat-enclosure
  ;; `nido work` cannot be moved into an Enclosure, so the agent it hands its terminal to is started
  ;; inside the Session's chat Enclosure, under a conversation id recorded on the Session first
  ;; [session-enclosure] [session-row].
  (let [enc      {:id "nido-enc-session-00000000000000d1" :owner {:kind :session :id "session:brian/brian--x"}
                  :class :session :driver :process-group :caps {} :capabilities {}}
        recorded (atom [])
        handed   (atom nil)]
    (with-redefs [lifecycle/session-from-cwd (fn [] {:project "brian" :session "fix/x" :worktree "/wt"
                                                     :instance-id "brian--x"})
                  lifecycle/session-coords   (fn [_ _] {:wt-path "/wt" :instance-id "brian--x"})
                  launcher/session-briefing  (fn [_ _ _] "B")
                  launcher/session-mcp-path  (fn [_ _] "/does/not/exist.json")
                  launcher/nido-add-dirs     (fn [] [])
                  launcher/ensure-worktree-baseline! (fn [& _] nil)
                  service-job/*port* {:session-key (fn [p i] (str "session:" p "/" i))
                                      :chat-enclosure (fn [o] (swap! recorded conj [:enclosure o])
                                                        {:answer :opened :enclosure enc})
                                      :chat-conversation (fn [o] (swap! recorded conj [:conversation o])
                                                           {:answer :recorded})}
                  launch/exec! (fn [argv dir e] (reset! handed {:argv argv :dir dir :enclosure e}))]
      (work/work)
      (let [{:keys [argv dir enclosure]} @handed
            conv (second (drop-while #(not= % "--session-id") argv))]
        (is (= enc enclosure) "handed off inside the Session's chat Enclosure")
        (is (= "/wt" dir))
        (is (string? conv) "claude is started under a conversation id")
        (is (= [[:enclosure {:session "session:brian/brian--x" :project "brian" :instance-id "brian--x"}]
                [:conversation {:session "session:brian/brian--x" :conversation conv}]]
               @recorded)
            "both recorded on the Session before the agent runs")))))

(deftest a-reopened-conversation-resumes-in-the-sessions-chat-enclosure
  ;; [session-enclosure] [session-row]: a revived Session's conversation is its chat again — recorded
  ;; on the Session, and resumed inside its chat Enclosure, where it stands (Claude finds a
  ;; conversation by the directory it ran in).
  (let [enc      {:id "nido-enc-session-00000000000000d2" :owner {:kind :session :id "session:brian/brian--x"}
                  :class :session :driver :process-group :caps {} :capabilities {}}
        recorded (atom [])
        handed   (atom nil)]
    (with-redefs [service-job/*port* {:session-key (fn [p i] (str "session:" p "/" i))
                                      :chat-enclosure (fn [o] (swap! recorded conj [:enclosure o])
                                                        {:answer :opened :enclosure enc})
                                      :chat-conversation (fn [o] (swap! recorded conj [:conversation o])
                                                           {:answer :recorded})}
                  launch/exec! (fn [argv dir e] (reset! handed {:argv argv :dir dir :enclosure e}))]
      (work/work ":resume" "c-1" ":project" "brian" ":instance-id" "brian--x")
      (let [{:keys [argv dir enclosure]} @handed]
        (is (= enc enclosure) "resumed inside the Session's chat Enclosure")
        (is (nil? dir) "where it stands")
        (is (= ["claude" "--resume" "c-1" "--dangerously-skip-permissions"] (take-last 4 argv)))
        (is (some #{":agent-run"} argv) "under an agent-run lease")
        (is (= [[:enclosure {:session "session:brian/brian--x" :project "brian" :instance-id "brian--x"}]
                [:conversation {:session "session:brian/brian--x" :conversation "c-1"}]]
               @recorded))))))

(deftest a-codex-in-a-sessions-container-runs-without-a-sandbox-of-its-own
  ;; the container is its boundary; codex's own could start no command there
  (with-redefs [lifecycle/session-from-cwd (fn [] {:project "brian" :session "x" :worktree "/w" :instance-id "brian--x"})
                launcher/session-mcp-path  (fn [_ _] "/none.json")
                launcher/nido-add-dirs     (fn [] [])
                container/runtime?         (constantly true)]
    (is (= ["--sandbox" "danger-full-access"]
           (->> (:cmd (work/work-cmd* {:agent :codex :codex-bin "codex"}))
                (drop-while #(not= % "--sandbox")) (take 2))))))
