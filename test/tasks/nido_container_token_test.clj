(ns tasks.nido-container-token-test
  "r4-core 3: `nido container:token:add` checks a token by running claude in the cli container,
   which holds the clutch's secrets and control socket. It must never read the claude volume every
   Job writes (/nido/user/.claude), where a planted hook would run beside them."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.admission :as admission]
   [nido.platform.launch :as launch]
   [tasks.nido-container :as nido-container]))

(deftest a-token-check-runs-claude-under-a-private-throwaway-home
  (let [seen (atom nil)]
    (with-redefs [launch/call! (fn [argv opts]
                                 (reset! seen {:argv argv :opts opts
                                               :home-existed? (fs/exists? (get-in opts [:env "HOME"]))})
                                 {:exit 0 :out "ok" :err ""})]
      (is (= {:ok true} (#'nido-container/ping "tok"))))
    (let [{:keys [argv opts home-existed?]} @seen
          env  (:env opts)
          home (get env "HOME")]
      (is (= "claude" (first argv)))
      (is (not (str/includes? (pr-str argv) "tok")) "the token never rides in argv")
      (is (= "tok" (get env "CLAUDE_CODE_OAUTH_TOKEN")))
      (is home-existed? "the HOME existed while claude ran")
      (is (not (str/starts-with? home "/nido/user")) "never the shared HOME of the clutch's containers")
      (is (= (str (fs/path home ".claude")) (get env "CLAUDE_CONFIG_DIR"))
          "claude's config is read from the private HOME alone")
      (doseq [k ["XDG_CONFIG_HOME" "XDG_CACHE_HOME" "XDG_DATA_HOME"]]
        (is (str/starts-with? (get env k) home) k))
      (is (= home (:dir opts)) "run in a directory of its own, so no project settings are read")
      (is (not (fs/exists? home)) "the throwaway HOME is removed after the check"))))

(deftest a-token-check-is-admitted-as-the-agent-run-it-is
  ;; [bypass-is-closed]: it runs claude, in a light verb nothing else admits
  (let [covered (atom nil)]
    (with-redefs [launch/call! (fn [_ _] (reset! covered (admission/covered? :agent-run)) {:exit 0 :out "ok" :err ""})]
      (#'nido-container/ping "tok"))
    (is (true? @covered))
    (is (false? (admission/covered? :agent-run)) "for as long as it runs")))

(deftest a-failed-token-check-still-removes-its-home
  (let [home (atom nil)]
    (with-redefs [launch/call! (fn [_ opts] (reset! home (get-in opts [:env "HOME"]))
                                 {:exit 1 :out "" :err "Invalid API key"})]
      (is (= false (:ok (#'nido-container/ping "tok")))))
    (is (not (fs/exists? @home)))))

(deftest a-token-of-an-account-out-of-usage-is-valid-and-one-the-api-refuses-is-not
  (let [at     4102444800
        lines  (fn [& es] (str/join "\n" (map json/generate-string es)))
        spent  (lines {:type "rate_limit_event" :rate_limit_info {:status "rejected" :resetsAt at :rateLimitType "five_hour"}}
                      {:type "result" :subtype "success" :is_error true :result "You've hit your limit"})
        bad    (lines {:type "result" :subtype "success" :is_error true :api_error_status 401 :result "Invalid bearer token"})]
    (is (= {:ok true :spent {:until (* 1000 at) :why "usage limit five_hour"}}
           (#'nido-container/token-answer {:exit 1 :out spent :err ""})))
    (is (= {:ok false :why "Invalid bearer token"} (#'nido-container/token-answer {:exit 1 :out bad :err ""})))
    (is (= false (:ok (#'nido-container/token-answer {:exit 1 :out "You've hit your limit" :err ""})))
        "words alone are no refusal of the account's")))
