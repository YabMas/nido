(ns tasks.nido-session-hook-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.session-events :as events]
   [nido.session.state :as state]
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

(defn- telling
  "Run `f` with a session `told` whose addresses it sets, as {:up! :fire :prompt :home}: `:fire`
   runs a hook in the chat process and conversation bound, answering what it adds."
  [f]
  ;; The registry is one for the whole test run, so the session's name is this test's own.
  (with-tmp
    (fn []
      (with-redefs [core/nido-home core/nido-root]
        (let [process (atom "process-1-1") conv (atom "s1")
              home (state/session-home-dir "p" "told")
              fire (fn [ev m]
                     (with-redefs [hook/chat-process #(deref process)]
                       (some-> (hook/hook* ev (json/generate-string (merge {:session_id @conv :cwd home} m)))
                               (json/parse-string true) :hookSpecificOutput)))]
          (try
            (f {:up!     (fn [app pg]
                           (state/upsert-registry! "/w/told"
                             {:project-name "p" :session-name "told" :instance-id "i"
                              :url (str "http://localhost:" app) :app-port app
                              :nrepl-port (inc app) :pg-port pg}))
                :process process :conv conv
                :start   #(:additionalContext (fire "SessionStart" {:source %}))
                :prompt  (fn ([] (fire "UserPromptSubmit" {:prompt "hi"}))
                             ([cwd] (fire "UserPromptSubmit" {:prompt "hi" :cwd cwd})))})
            (finally (state/remove-from-registry! "/w/told"))))))))

(deftest a-chat-is-told-its-services-new-addresses-once
  (telling
    (fn [{:keys [up! process conv start prompt]}]
      (up! 4100 5500)
      (start "startup")
      (is (nil? (prompt)) "it was started with the addresses that stand")
      (is (not (str/includes? (start "compact") "4100")) "and nothing moved")
      (up! 4200 5500)
      (let [{:keys [hookEventName additionalContext]} (prompt)]
        (is (= "UserPromptSubmit" hookEventName))
        (is (every? #(str/includes? additionalContext %) ["http://localhost:4200" "4201" "from nido"]))
        (is (str/includes? additionalContext "So is the database"))
        (is (not (str/includes? additionalContext "Do not change any data"))))
      (is (nil? (prompt "/w/told/src")) "once, wherever in the session it is asked from")
      (is (str/includes? (start "compact") "4200") "and again when the conversation was compacted")
      (reset! conv "s2")
      (is (str/includes? (start "clear") "4200") "or cleared, which begins another in the same process")
      (testing "never beside a briefing written now"
        (reset! process "process-2-2")
        (is (not (str/includes? (start "resume") "4200")))
        (is (nil? (prompt))))
      (is (nil? (prompt "/elsewhere")))
      (state/remove-from-registry! "/w/told")
      (is (nil? (prompt)) "nor while its services are not up"))))

(deftest a-chat-of-a-session-with-no-database-is-told-its-new-addresses-too
  (telling
    (fn [{:keys [up! start prompt]}]
      (up! 4100 nil)
      (start "startup")
      (up! 4200 nil)
      (let [note (str (:additionalContext (prompt)))]
        (is (every? #(str/includes? note %) ["http://localhost:4200" "4201"]))
        (is (not (re-find #"(?i)database|postgres" note)) "and nothing of a database it has not"))
      (is (nil? (prompt)) "once"))))

(deftest a-chat-still-on-its-old-database-is-told-to-change-no-data
  ;; What a chat left running by a move to another database meets [chat-told-new-addresses]: the
  ;; old one, up for other sessions, holds its port.
  (telling
    (fn [{:keys [up! process conv start prompt]}]
      (up! 4100 5500)
      (start "startup")
      (up! 4200 5601)
      (let [warned? (fn [note]
                      (and (every? #(str/includes? note %)
                                   ["to PostgreSQL port 5500" "now on port 5601" "Do not change any data"
                                    "stopped and resumed"])
                           (not (str/includes? note "So is the database"))))]
        (is (warned? (:additionalContext (prompt))))
        (is (warned? (start "compact")))
        (reset! conv "s2")
        (is (warned? (start "clear")) "in another conversation of the same process too")
        (up! 4300 5601)
        (is (warned? (:additionalContext (prompt))) "and with every later change, for as long as it runs")
        (reset! process "process-2-2")
        (is (not (warned? (start "resume"))) "until it was stopped and resumed")
        (is (nil? (prompt)))
        (is (= #{"s1" "s2"} (set (map :id (events/conversations))))
            "what is kept of a process is no conversation")))))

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

(deftest the-notion-token-reaches-the-session-s-shell-and-no-one-else
  (let [dir (fs/create-temp-dir)
        f   (str (fs/path dir "sessionstart-hook-0.sh"))]
    (try
      (spit f "export ALREADY=there\n")
      (fs/set-posix-file-permissions f "rw-rw-r--")
      (is (true? (hook/export-notion-token! f "ntn_it's")))
      (testing "what was there stays, and a shell reads the token back exactly"
        (is (str/starts-with? (slurp f) "export ALREADY=there\n"))
        (is (= "ntn_it's|there"
               (str/trim (:out (babashka.process/sh
                                ["sh" "-c" (str ". '" f "'; printf '%s|%s' \"$NOTION_TOKEN\" \"$ALREADY\"")]))))))
      (testing "the file is its owner's alone once it holds a token"
        (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions f)))))
      (finally (fs/delete-tree dir)))))

(deftest without-a-file-or-a-token-nothing-is-written
  (let [dir (fs/create-temp-dir)
        f   (str (fs/path dir "env.sh"))]
    (try
      (is (false? (hook/export-notion-token! nil "ntn_x")))
      (is (false? (hook/export-notion-token! f nil)))
      (is (false? (hook/export-notion-token! f "  ")))
      (is (not (fs/exists? f)))
      (is (false? (hook/export-notion-token! (str (fs/path dir "no" "such" "dir" "env.sh")) "ntn_x")))
      (finally (fs/delete-tree dir)))))
