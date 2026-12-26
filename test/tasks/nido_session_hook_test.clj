(ns tasks.nido-session-hook-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.session-events :as events]
   [tasks.nido-session-hook :as hook]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (f))
         (finally (fs/delete-tree tmp)))))

(deftest each-hook-records-the-facts-the-driver-reads
  (is (= {:event :prompt :prompt "go [nido-send t1]" :cwd "/w" :permission-mode "auto"}
         (hook/->event "UserPromptSubmit" {:prompt "go [nido-send t1]" :cwd "/w"
                                           :permission_mode "auto" :transcript_path "/t"})))
  (is (= {:event :stop :last-message "done" :background-tasks 2 :crons 0
          :cwd nil :permission-mode "auto"}
         (hook/->event "Stop" {:last_assistant_message "done" :background_tasks [{} {}]
                               :session_crons [] :permission_mode "auto"})))
  (is (= {:event :stop :failure "server_error" :last-message "API Error: Connection lost"
          :cwd "/w" :permission-mode nil}
         (hook/->event "StopFailure" {:error "server_error" :last_assistant_message "API Error: Connection lost"
                                      :cwd "/w"}))
      "a turn an API error ended is over all the same")
  (is (= :permission-denied (:event (hook/->event "PermissionDenied" {:tool_name "Bash"}))))
  (is (= :notification (:event (hook/->event "Notification" {:notification_type "permission_prompt"}))))
  (is (= {:event :session-end :reason "prompt_input_exit" :cwd "/w" :permission-mode nil}
         (hook/->event "SessionEnd" {:reason "prompt_input_exit" :cwd "/w"}))
      "an end keeps the reason Claude Code gives")
  (is (nil? (hook/->event "PreToolUse" {})) "a hook it does not record"))

(deftest a-session-s-end-lands-in-its-log-with-its-reason
  (with-tmp
    (fn []
      (hook/hook* "SessionEnd" (json/generate-string {:session_id "s1" :reason "other" :cwd "/w"}))
      (is (= [[:session-end "other"]]
             (map (juxt :event :reason) (:events (events/events-since "s1" nil))))))))

(deftest a-long-prompt-is-clipped
  (is (= 4000 (count (:prompt (hook/->event "UserPromptSubmit" {:prompt (apply str (repeat 5000 "x"))}))))))

(deftest a-long-prompt-keeps-its-send-token
  (let [p (:prompt (hook/->event "UserPromptSubmit"
                                 {:prompt (str (apply str (repeat 5000 "x")) "\n[nido-send t9]")}))]
    (is (str/ends-with? p "[nido-send t9]") "the token nido appends survives the clip")
    (is (str/starts-with? p "xxx"))))

(deftest a-recorded-hook-lands-in-its-sessions-log
  (with-tmp
    (fn []
      (is (nil? (hook/hook* "UserPromptSubmit"
                            (json/generate-string {:session_id "s1" :prompt "hi"}))))
      (is (= ["hi"] (map :prompt (:events (events/events-since "s1" nil))))))))

(deftest session-start-gives-the-briefing-whatever-it-is-handed
  (doseq [raw [(json/generate-string {:session_id "s1" :source "startup"}) "not json" nil]]
    (let [out (some-> (with-tmp #(hook/hook* "SessionStart" raw)) (json/parse-string true))]
      (testing (pr-str raw)
        (is (= "SessionStart" (get-in out [:hookSpecificOutput :hookEventName])))
        (is (str/includes? (get-in out [:hookSpecificOutput :additionalContext]) "nido"))))))

(deftest nothing-it-is-handed-makes-it-throw
  (with-tmp
    (fn []
      (doseq [raw ["" "{" "[]" (json/generate-string {:session_id 7}) nil]]
        (is (nil? (hook/hook* "Stop" raw)) (pr-str raw))))))

(deftest a-session-start-writes-no-credential
  ;; The hook as Claude Code runs it, in a container that reaches the clutch's secrets (the
  ;; dashboard's, the cli's) and holds no Notion token in its environment.
  (let [dir      (str (fs/create-temp-dir))
        env-file (str (fs/path dir "env.sh"))
        vol      (str (fs/create-dirs (fs/path dir "secrets")))]
    (try
      (spit env-file "")
      (spit (str (fs/path vol "nido-notion")) "ntn_planted")
      (let [r (p/sh {:in (json/generate-string {:session_id "s1" :source "startup"})
                     :extra-env {"CLAUDE_ENV_FILE" env-file "NIDO_SECRETS" vol "NIDO_RUNTIME" "1"
                                 "NIDO_HOME" dir "NOTION_TOKEN" ""}}
                    "bb" "--config" (str (fs/absolutize "bb.edn")) "nido:session:hook" "SessionStart")]
        (is (zero? (:exit r)) (:err r))
        (is (str/includes? (:out r) "additionalContext") "it ran: the briefing is answered")
        (is (= "" (slurp env-file)))
        (is (empty? (for [f (fs/glob dir "**" {:hidden true})
                          :when (and (fs/regular-file? f) (not (fs/starts-with? f vol))
                                     (str/includes? (slurp (str f)) "ntn_planted"))]
                      (str f)))
            "nor to any other file"))
      (finally (fs/delete-tree dir)))))
