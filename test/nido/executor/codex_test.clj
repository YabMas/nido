(ns nido.executor.codex-test
  "codex's side of the one-shot call: its command line, its degenerate watch, and its log read as
   the call's report."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.executor.codex :as codex]))

(defn- argv [call]
  (codex/call-argv (merge {:first-message "REVIEW\n\n<huge diff>" :tools :read-only
                           :schema "{}" :log-path "/r/l.log"}
                          call)))

(deftest the-prompt-goes-in-on-stdin-not-as-an-argument
  (let [{:keys [argv stdin]} (argv {})]
    (is (= "REVIEW\n\n<huge diff>" stdin))
    (is (not-any? #{"REVIEW\n\n<huge diff>"} argv) "the prompt is NOT an argv element")
    (is (= "-" (last argv)) "the positional prompt is '-' (read from stdin)")))

(deftest a-call-runs-in-the-read-only-sandbox
  (is (= ["codex" "exec" "--skip-git-repo-check" "-s" "read-only"] (take 5 (:argv (argv {}))))))

(deftest a-call-its-container-holds-to-reading-runs-in-no-sandbox-of-codexs
  ;; codex's sandbox makes a namespace, which a container of nido's runtime may not: every command
  ;; a judge ran there failed.
  (let [{:keys [argv files clears reads-only]} (argv {:contained? true})]
    (is (= ["codex" "exec" "--skip-git-repo-check" "-s" "danger-full-access"] (take 5 argv)))
    (is (= {:agent-home "codex" :writes ["/r/l.log.answer"]} reads-only)
        "and says what its container is to let it write")
    (is (= {"/r/l.log.schema.json" "{}" "/r/l.log.answer" ""} files)
        "the answer's file is there to be mounted, and empty, which is no answer")
    (is (= ["/r/l.log.answer"] clears)))
  (is (nil? (:reads-only (argv {}))) "where codex's own sandbox holds it, no container is asked to"))

(deftest the-answer-and-schema-go-beside-the-log
  (let [{:keys [argv files clears]} (argv {})]
    (is (= "/r/l.log.answer" (second (drop-while #(not= "-o" %) argv))))
    (is (= "/r/l.log.schema.json" (second (drop-while #(not= "--output-schema" %) argv))))
    (is (= {"/r/l.log.schema.json" "{}"} files))
    (is (= ["/r/l.log.answer"] clears) "an earlier attempt's answer is never read as this one's"))
  (is (not-any? #{"--output-schema"} (:argv (argv {:schema nil}))) "no schema, no schema file"))

(deftest a-call-codex-cannot-make-is-refused
  (is (:refused (argv {:tools :full})) "codex writes nothing")
  (is (:refused (argv {:tools :confined})))
  (is (:refused (argv {:session-id "s"})) "and resumes nothing")
  (is (:refused (argv {:tools :none})) "its sandbox still runs commands, so it cannot run with none"))

(deftest a-system-prompt-goes-ahead-of-the-prompt
  (is (= "SYS\n\nREVIEW\n\n<huge diff>" (:stdin (argv {:system-prompt "SYS"}))))
  (is (= "REVIEW\n\n<huge diff>" (:stdin (argv {})))))

(deftest the-log-stamps-each-exec-header-with-its-time
  (let [line (:line (argv {}))]
    (is (re-matches #"exec \d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ" (line "exec")))
    (is (= "exec rg y" (line "exec rg y")) "only the bare header line is stamped")
    (is (= "codex" (line "codex")))))

(deftest a-reply-that-runs-to-whitespace-is-degenerate
  ;; Watched: 14 KB of valid JSON, then 15.8 million spaces over thirty minutes.
  (is (= :whitespace-run (codex/degenerate (str "{\"findings\": []}" (apply str (repeat 70000 \space))))))
  (is (= :line-cap (codex/degenerate (apply str (repeat (+ 1 (* 4 1024 1024)) \x))))
      "a line no request could carry back is degenerate, whatever it holds")
  (is (nil? (codex/degenerate "src/a.clj:1:  (x)")) "an ordinary line is not"))

(deftest a-stream-ending-in-its-own-message-has-concluded
  (let [concluded? (fn [log] (let [f (str (fs/path (fs/create-temp-dir) "l.log"))]
                               (spit f log)
                               (codex/concluded? f)))]
    ;; Watched twice on one workstream: codex said what it found, then wrote nothing for 15m while
    ;; it produced a ~100-claim answer.
    (is (concluded? (str "user\np\nexec 2026-12-09T00:40:00Z\nrg x in /w\n succeeded in 1ms:\nhit\n\n"
                         "codex\nThe premises hold. Execution is blocked by repairable gaps.\n")))
    (is (not (concluded? (str "codex\nI'll read the writer first.\n"
                              "exec 2026-12-09T00:40:00Z\nrg x in /w\n")))
        "a message the stream has gone on past is not where it ends")
    (is (not (concluded? "codex\n\n")) "a message with nothing said yet")
    (is (not (concluded? "")) "an empty log")
    (is (not (codex/concluded? (str (fs/path (fs/create-temp-dir) "absent.log")))) "no log at all")))

;; ── its log, read ───────────────────────────────────────────────────────────

(defn- read-log
  "`read-call` over a log holding `log`, with `answer` beside it when given."
  ([log] (read-log log nil))
  ([log answer]
   (let [f (str (fs/path (fs/create-temp-dir) "l.log"))]
     (spit f log)
     (when answer (spit (str f ".answer") answer))
     (codex/read-call f))))

(def usage-limit-log
  (str "thinking\n"
       "exec jj diff --name-only in /w\n"
       "ERROR: You've hit your usage limit. Visit"
       " https://chatgpt.com/codex/settings/usage to purchase more credits or"
       " try again at Sep 7th, 2026 9:42 AM.\n"))

(deftest an-answer-is-the-call-answered
  (let [r (read-log "codex\n" "{\"findings\": []}")]
    (is (= :answered (:status r)))
    (is (= {:findings []} (:answer r)) "parsed when it parses")
    (is (= "{\"findings\": []}" (:result-text r))))
  (is (= "plain words" (:answer (read-log "" "plain words"))) "and kept as text when it does not"))

(deftest a-quota-exhaustion-keeps-the-sentence-and-the-hour-it-lifts
  (let [{:keys [status unavailable]} (read-log usage-limit-log)]
    (is (= :unavailable status))
    (is (= :usage-limit (:signal unavailable)))
    (is (= "Sep 7th, 2026 9:42 AM" (:retry-at unavailable)))
    (is (str/includes? (:message unavailable) "purchase more credits") "the line verbatim")))

(deftest an-empty-answer-file-is-no-answer
  ;; codex makes the answer file before it is refused, and leaves it empty. Read as an answer it
  ;; hid the quota line, so the reviewer that stands in on a quota never ran.
  (let [r (read-log usage-limit-log "")]
    (is (= :unavailable (:status r)))
    (is (= :usage-limit (get-in r [:unavailable :signal])))
    (is (not (contains? r :answer))))
  (is (= :failed (:status (read-log "ERROR: something else\n" "\n"))) "and no reason to be unavailable by itself"))

(deftest a-quota-line-in-typographic-punctuation-is-still-a-quota
  (let [line (str "ERROR: You\u2019ve hit your usage limit. Visit"
                  " https://chatgpt.com/codex/settings/usage to purchase more credits or"
                  " try again at Oct 9th, 2026 11:12 PM.")
        u    (:unavailable (read-log (str "thinking\n" line "\n" line "\ntokens used\n39,431\n")))]
    (is (= :usage-limit (:signal u)))
    (is (= "Oct 9th, 2026 11:12 PM" (:retry-at u)))
    (is (= line (:message u)) "kept as printed — normalising is for matching")))

(deftest a-credential-failure-names-no-hour-to-come-back-at
  (let [u (:unavailable (read-log "stream error: unexpected status 401 Unauthorized\n"))]
    (is (= :unauthorized (:signal u)))
    (is (not (contains? u :retry-at)))))

(deftest a-model-at-capacity-and-a-degenerate-reply-are-unavailable
  (is (= :capacity (get-in (read-log "ERROR: Selected model is at capacity. Please try a different model.\n")
                           [:unavailable :signal])))
  (is (= :degenerate-output
         (get-in (read-log (str "ERROR: unexpected status 400 Bad Request: string too long. Expected a"
                                " string with maximum length 10485760, but got 15815586 instead.\n"))
                 [:unavailable :signal]))))

(deftest an-ordinary-failure-is-not-classified-as-an-absent-agent
  (let [r (read-log "exec jj diff in /w\nERROR: unexpected EOF from model stream\n")]
    (is (= :failed (:status r)))
    (is (nil? (:unavailable r))))
  (is (= :failed (:status (codex/read-call "/no/such/log")))))

(deftest the-line-that-ended-the-run-wins-over-the-ones-before-it
  (is (str/includes? (get-in (read-log (str "stream error: unexpected status 429 Too Many Requests; retrying\n"
                                            "stream error: unexpected status 429 Too Many Requests; giving up\n"))
                             [:unavailable :message])
                     "giving up")))

(deftest a-log-s-last-line-is-its-error-not-the-token-footer-under-it
  (is (= "ERROR: model stream closed" (:last-line (read-log "thinking\nERROR: model stream closed\n\n   \n"))))
  (is (= "ERROR: unexpected EOF from model stream"
         (:last-line (read-log "exec rg foo\nERROR: unexpected EOF from model stream\ntokens used\n55,746\n"))))
  (is (= "ERROR: stream closed"
         (:last-line (read-log "ERROR: stream retry 1\nreconnecting\nERROR: stream closed\nsummary text\n")))
      "the last ERROR is preferred over whatever codex narrated after it")
  (is (= "working on it" (:last-line (read-log "thinking\nworking on it\ntokens used\n1,203\n"))))
  (is (nil? (:last-line (codex/read-call "/no/such/log")))))

(deftest only-a-failed-command-grounds-a-tool-failure
  (is (not (:tool-failed? (read-log "exec\n/bin/zsh -lc 'rg x' in /t\n succeeded in 0ms:\nsrc/a.clj:1:x\n"))))
  (is (:tool-failed? (read-log "exec\n/bin/zsh -lc 'x' in /t\n exited 1 in 12ms:\ncannot create temp file\n")))
  (is (= [] (:refused-reads (read-log ""))) "its read-only sandbox reads the whole disk"))

(deftest the-commands-it-ran-are-its-tool-calls
  (is (= [{:op :shell :command "/bin/zsh -lc 'rg x'" :error? false}
          {:op :shell :command "/bin/zsh -lc 'x'" :error? true}]
         (:tool-calls (read-log (str "exec 2026-11-30T19:19:53Z\n/bin/zsh -lc 'rg x' in /t\n succeeded in 0ms:\nsrc/a.clj:1:x\n"
                                     "exec\n/bin/zsh -lc 'x' in /t\n exited 1 in 12ms:\ncannot create temp file\n")))))
  (is (= [] (:tool-calls (read-log "thinking\n"))) "none run, none recorded")
  (is (= [{:op :shell :command "/bin/zsh -lc 'cat <<EOF\na in b\nEOF'" :error? false}
          {:op :shell :command "/bin/zsh -lc 'rg y'" :error? false}]
         (:tool-calls (read-log (str "exec\n/bin/zsh -lc 'cat <<EOF\na in b\nEOF' in /t\n succeeded in 1ms:\na in b\n"
                                     "exec\n/bin/zsh -lc 'rg y' in /t\n"))))
      "a command over several lines is kept whole, and one the call ended during is kept too")
  (is (= [{:op :shell :command "jj diff --name-only" :error? false}]
         (:tool-calls (read-log "exec jj diff --name-only in /w\nERROR: x\n")))
      "the older one-line header"))

(deftest its-usage-is-the-footer-s-total-an-estimate
  (is (= {:total 39431 :estimate? true} (:usage (read-log "x\ntokens used\n39,431\n"))))
  (testing "no footer, no usage"
    (is (nil? (:usage (read-log "x\n"))))))

(deftest its-report-names-the-conversation-codex-started
  (is (= "019a2b3c-0000-7000-8000-00000000abcd"
         (:session-id (read-log (str "OpenAI Codex v0.50\n--------\nworkdir: /w\nmodel: gpt-5-codex\n"
                                     "session id: 019a2b3c-0000-7000-8000-00000000abcd\n--------\n"
                                     "user\nhi\ncodex\nok\n")
                                "{}")))
      "by the id its `session id:` line prints — the id its rollout is named by")
  (testing "a log that printed no such line names none"
    (is (not (contains? (read-log "codex\nok\n" "{}") :session-id))))
  (testing "with `from`, only the call that started writing there is read"
    (let [f (str (fs/path (fs/create-temp-dir) "l.log"))
          first-call "session id: aaaa-1\ncodex\nok\n"]
      (spit f (str first-call "codex\nno header in this call\n"))
      (is (nil? (:session-id (codex/read-call f (count first-call)))))
      (is (= "aaaa-1" (:session-id (codex/read-call f 0)))))))
