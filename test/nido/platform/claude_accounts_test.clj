(ns nido.platform.claude-accounts-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.claude-accounts :as accounts]
            [nido.platform.core :as core]
            [nido.platform.secrets :as secrets]))

(def ^:dynamic ^:private *vault* nil)

(use-fixtures :each
  (fn [t]
    (let [root  (str (fs/create-temp-dir {:prefix "accounts"}))
          vault (atom {})]
      (binding [*vault* vault]
        (with-redefs [core/nido-root (constantly root)
                      secrets/store-secret! (fn [k v] (swap! vault assoc k v) {:exit 0 :err ""})
                      secrets/delete-secret! (fn [k] (swap! vault dissoc k) {:exit 0 :err ""})
                      secrets/read-secret (fn [k] (let [v (get @vault k)] (when-not (str/blank? v) v)))]
          (try (t) (finally (fs/delete-tree root))))))))

(deftest a-token-is-kept-trimmed-and-never-in-the-listing
  (is (= {:added "work"} (accounts/add! "work" "  sk-ant-oat01-abc\n")))
  (is (= "sk-ant-oat01-abc" (get @*vault* "claude-token-work"))
      "a stray newline is what the API refuses as a bad bearer")
  (is (not (str/includes? (slurp (str (core/nido-root) "/claude-accounts.edn")) "sk-ant"))
      "the state file names accounts, never tokens")
  (is (:refused (accounts/add! "w x" "t")) "an account name is one word")
  (is (:refused (accounts/add! "home" "   ")) "an empty token is refused"))

(deftest a-spent-account-hands-over-to-the-next-and-takes-over-again-once-it-resets
  (accounts/add! "work" "t-work")
  (accounts/add! "home" "t-home")
  (is (= {:account "work" :token "t-work"} (accounts/for-call 1000)) "the first added is current")
  (accounts/spent! "work" 5000 "usage limit five_hour")
  (is (= "home" (:account (accounts/for-call 2000))) "a spent account hands over by itself")
  (is (= "work" (:account (accounts/for-call 6000))) "and takes over again once its limit resets")
  (testing "a refused token is spent until a person acts"
    (accounts/spent! "home" nil "the token was refused")
    (accounts/spent! "work" 9000 "usage limit")
    (is (nil? (accounts/for-call 7000)) "no account can take the call")
    (accounts/add! "home" "t-home-2")
    (is (= {:account "home" :token "t-home-2"} (accounts/for-call 7000)) "adding it again clears it"))
  (testing "the person's choice comes first"
    (accounts/use! "home")
    (is (= "home" (:account (accounts/for-call 20000))))
    (is (= [{:account "work" :current? false :in-use? false}
            {:account "home" :current? true :in-use? true}]
           (map #(dissoc % :spent) (accounts/listing 20000))))))

(deftest a-call-s-report-says-whether-its-account-refused-it
  (is (= {:until 123 :why "usage limit five_hour"}
         (accounts/refusal-of {:usage-limit {:type "five_hour" :resets-at-ms 123}})))
  (is (= {:until nil :why "the token was refused"}
         (accounts/refusal-of {:status :failed :api-error {:status 401 :type "authentication_error"}})))
  (is (nil? (accounts/refusal-of {:status :answered :result-text "pong"}))))

(def ^:private cli-refusal
  "What the claude CLI writes when the API refuses its token (captured from claude 2.x with a bogus
   CLAUDE_CODE_OAUTH_TOKEN): the assistant event it marks is_api_error_message, and the result
   event carrying api_error_status/api_error_type."
  (str "{\"type\":\"system\",\"subtype\":\"api_retry\",\"attempt\":1,\"error_status\":401,\"error\":\"authentication_failed\"}\n"
       "{\"type\":\"assistant\",\"error\":\"authentication_failed\",\"is_api_error_message\":true,\"api_error_status\":401,\"api_error_type\":\"authentication_error\",\"message\":{\"model\":\"<synthetic>\",\"content\":[{\"type\":\"text\",\"text\":\"Failed to authenticate. API Error: 401 OAuth access token is invalid.\"}]}}\n"
       "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"terminal_reason\":\"api_error\",\"api_error_status\":401,\"api_error_type\":\"authentication_error\",\"result\":\"Failed to authenticate. API Error: 401 OAuth access token is invalid.\"}\n"))

(deftest a-turn-s-output-names-the-refusal-that-spends-its-account
  (let [report-of (requiring-resolve 'nido.executor.claude/report-of)
        limited (str "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"rejected\",\"resetsAt\":1900000000,\"rateLimitType\":\"five_hour\"}}\n"
                     "{\"type\":\"result\",\"is_error\":true,\"result\":\"limit reached\"}\n")
        fine    "{\"type\":\"result\",\"subtype\":\"success\",\"result\":\"done\"}\n"]
    (is (= {:until 1900000000000 :why "usage limit five_hour"} (accounts/refusal-of (report-of limited))))
    (is (= {:until nil :why "the token was refused"} (accounts/refusal-of (report-of cli-refusal))))
    (is (nil? (accounts/refusal-of (report-of fine))))))

(deftest only-the-cli-s-own-api-error-spends-an-account
  ;; r4-core 8: a turn cut at its deadline whose last streamed event was a tool result reading
  ;; `HTTP/1.1 401 Unauthorized` marked its account spent until a person acted.
  (let [report-of (requiring-resolve 'nido.executor.claude/report-of)
        tool-401 (str "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"Bash\",\"input\":{\"command\":\"curl -i x\"}}]}}\n"
                      "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"t1\",\"content\":\"HTTP/1.1 401 Unauthorized\\nauthentication_error: invalid bearer token\"}]}}\n")
        said-401 "{\"type\":\"result\",\"subtype\":\"error_during_execution\",\"is_error\":true,\"result\":\"The endpoint answered API Error: 401 Unauthorized (authentication_error)\"}\n"]
    (is (nil? (accounts/refusal-of (report-of tool-401))) "a tool's 401, as the killed call's last line")
    (is (nil? (accounts/refusal-of (report-of said-401))) "the agent's own words about a 401")
    (is (nil? (accounts/refusal-of {:status :failed :last-line "HTTP/1.1 401 Unauthorized"})))
    (is (nil? (accounts/refusal-of {:status :failed :result-text "API Error: 401 invalid bearer token"})))
    (is (nil? (accounts/refusal-of {:status :answered :api-error {:status 401}}))
        "a call that answered was refused nothing")))

(deftest a-change-made-by-another-process-is-never-lost
  ;; Two processes' writes, simulated by threads racing past the in-process monitor: the file lock
  ;; is what holds them apart.
  (accounts/add! "a" "t")
  (let [n 40
        fs (doall (for [i (range n)]
                    (future (accounts/spent! (str "acct" i) nil "x"))))]
    (run! deref fs)
    (is (= n (count (filter #(str/starts-with? (key %) "acct")
                            (:spent (read-string (slurp (str (core/nido-root) "/claude-accounts.edn"))))))))))

(deftest for-call-names-the-account-where-no-token-is-readable
  (accounts/add! "work" "t-work")
  (with-redefs [secrets/read-secret (constantly nil)]
    (is (= {:account "work"} (accounts/for-call 1000)))
    (is (nil? (accounts/token-of "work")))))

(deftest an-account-whose-token-cannot-be-forgotten-or-read-is-not-taken-for-one-without
  (accounts/add! "work" "t1")
  (with-redefs [secrets/delete-secret! (constantly {:exit 1 :err "disk full"})]
    (is (re-find #"disk full" (:refused (accounts/remove! "work")))))
  (is (= "t1" (accounts/token-of "work")) "it is still listed")
  (accounts/add! "home" "t2")
  (with-redefs [secrets/read-secret (fn [_] (throw (ex-info "credential claude-token-work could not be reached: x" {:credential :unreadable})))]
    (is (thrown-with-msg? Exception #"could not be reached" (accounts/for-call 1)))
    (is (thrown-with-msg? Exception #"could not be reached" (accounts/token-of "work")))))

(deftest a-removed-account-leaves-no-token-behind
  ;; r2-core N4: forgetting an account removed nothing — its token stayed on, blank
  (accounts/add! "work" "t-work")
  (is (= {:removed "work"} (accounts/remove! "work")))
  (is (not (contains? @*vault* "claude-token-work")) "its secret is gone, not blanked"))

(deftest a-list-that-is-there-and-cannot-be-read-is-never-taken-for-none-nor-written-over
  (let [f (str (core/nido-root) "/claude-accounts.edn")
        said #"claude-accounts.edn, is there but .*repair it, or move it aside.*container:token:add"]
    (is (= [] (accounts/listing 1)) "no file lists no account")
    (doseq [[what text] {"cut short" "{:accounts [\"work\" \"ho" "empty" "" "no list" "[\"work\"]"
                         "accounts of another shape" "{:accounts \"work\"}"}]
      (testing what
        (spit f text)
        (reset! *vault* {"claude-token-work" "t1"})
        (doseq [[verb g] {"add!" #(accounts/add! "home" "t2") "remove!" #(accounts/remove! "work")
                          "use!" #(accounts/use! "work") "spent!" #(accounts/spent! "work" 5 "limit")
                          "for-call" #(accounts/for-call 1) "token-of" #(accounts/token-of "work")
                          "listing" #(accounts/listing 1)}]
          (is (thrown-with-msg? Exception said (g)) verb))
        (is (= text (slurp f)) "the file is as it was")
        (is (= {"claude-token-work" "t1"} @*vault*) "and no token was kept or forgotten")))
    (testing "one that cannot be read at all"
      (fs/delete f)
      (fs/create-dirs f)
      (is (thrown-with-msg? Exception said (accounts/for-call 1)))
      (is (fs/directory? f)))))
