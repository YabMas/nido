(ns nido.platform.chat-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.chat :as chat]
            [nido.platform.docker-gate :as gate]
            [nido.platform.enclosure.container :as container]))

(def ^:dynamic *root* nil)

(use-fixtures :each
  (fn [t]
    (let [d (str (fs/create-temp-dir))]
      (doseq [p ["home/operator" "home/snapshots/brian/c-1/tree" "home/other" "home/secrets-like"
                 "code/brian-worktrees/feat/src" "code/brian-worktrees/other" "elsewhere"]]
        (fs/create-dirs (fs/path d p)))
      (fs/create-sym-link (fs/path d "code" "link") (fs/path d "elsewhere"))
      (fs/create-sym-link (fs/path d "code" "alias") (fs/path d "code/brian-worktrees/feat"))
      (try (binding [*root* d] (t)) (finally (fs/delete-tree d))))))

(defn- at [p] (str *root* "/" p))

(defn- why [req]
  (chat/refusal {:home (at "home") :code (at "code") :worktrees #{(at "code/brian-worktrees/feat")}}
                (merge {:chat "x"} req)))

(deftest a-chats-agent-works-only-where-its-role-does
  (testing "each role in its own place"
    (is (nil? (why {:role :operator :dir (at "home/operator")})))
    (is (nil? (why {:role :explorer :dir (at "home/snapshots/brian/c-1/tree")})))
    (doseq [role [:ui :design]]
      (is (nil? (why {:role role :session "brian/feat" :dir (at "code/brian-worktrees/feat")})))))
  (testing "nowhere else"
    (doseq [[req what] [[{:role :operator :dir (at "home/other")} "operator directory"]
                        [{:role :operator :dir (at "home/operator") :session "brian/feat"} "of no session"]
                        [{:role :explorer :dir (at "home/operator")} "no copy"]
                        [{:role :explorer :dir (at "home/snapshots/brian/c-1")} "no copy"]
                        [{:role :ui :dir (at "code/brian-worktrees/feat")} "names its session"]
                        [{:role :ui :session "brian/feat" :dir (at "code/brian-worktrees/other")} "is not session"]
                        [{:role :ui :session "brian/feat" :dir (at "code/brian-worktrees/feat/src")} "is not session"]
                        [{:role :ui :session "brian/feat" :dir (at "home/operator")} "is not session"]
                        [{:role :admin :dir (at "home/operator")} "no chat has role"]
                        [{:role nil :dir (at "home/operator")} "no chat has role"]
                        [{:role :operator :dir (at "elsewhere")} "is not under"]
                        [{:role :operator :dir (at "home/../elsewhere")} "is not under"]
                        [{:role :operator :dir (at "home/none")} "is no directory"]
                        [{:role :operator :dir "/"} "is not under"]
                        [{:role :operator :dir nil} "no directory"]
                        [{:role :operator :dir "/a\n/b"} "no directory"]
                        [{:chat nil :role :operator :dir (at "home/operator")} "names no chat"]]]
      (is (str/includes? (str (why req)) what) (pr-str req))))
  (testing "nor through a link, whatever it leads to"
    (is (str/includes? (why {:role :ui :session "brian/feat" :dir (at "code/link")}) "through a link"))
    (is (str/includes? (why {:role :ui :session "brian/feat" :dir (at "code/alias")}) "through a link")))
  (is (str/includes? (chat/refusal {:home (at "home") :code (at "code") :worktrees nil}
                                   {:chat "x" :role :ui :session "brian/feat" :dir (at "code/brian-worktrees/feat")})
                     "did not say")
      "a runtime that does not answer clears nothing"))

(def ^:private settings
  {:cli "docker" :clutch "b" :user "501:20" :image "sha256:rel" :source "/opt/nido/src"
   :volumes {:machine "vm" :code "vc" :cache "vk" :claude "vl" :ctl "vctl" :secrets "vsec"}
   :env {"NIDO_CLUTCH" "b"}})

(defn- runtime
  "A runtime holding `containers` {name {:running? :labels :env :dir}}, answering what `ask!` runs
   on it: {:call :argvs :held}."
  [containers]
  (let [held (atom containers) argvs (atom [])
        call (fn [[_ verb & more :as argv] opts]
               (swap! argvs conj [argv opts])
               (let [n (last argv)
                     filters (map second (filter #(= "--filter" (first %)) (partition 2 1 argv)))]
                 (case verb
                   "ps" (let [state #(cond (:running? %) "running" (:created %) "created" :else "exited")
                              states (set (keep #(second (re-matches #"status=(.*)" %)) filters))]
                          {:exit 0 :out (str/join "\n" (for [[n c] @held
                                                              :when (and (every? (fn [f]
                                                                                   (if-let [[_ k v] (re-matches #"label=([^=]+)=(.*)" f)]
                                                                                     (= v (get (:labels c) k))
                                                                                     true))
                                                                                 filters)
                                                                         (or (empty? states) (states (state c))))]
                                                          (if (some #{"{{.Names}}"} argv)
                                                            n
                                                            (str n "|" (state c) "|" (:created c "2026-01-01 10:00:00 +0000 UTC")))))})
                   "inspect" (if-let [c (get @held n)]
                               {:exit 0 :out (if (some #{"{{.Config.WorkingDir}}"} more)
                                               (:dir c)
                                               (str (:running? c) "\t" (json/generate-string (:labels c)) "\t"
                                                    (when (str/includes? (str (first (filter #(str/includes? % "{{") more))) "WorkingDir")
                                                      (str (json/generate-string (:dir c)) "\t"))
                                                    (json/generate-string (:env c))))}
                               {:exit 1 :err "Error: No such container: x"})
                   "rm" (if (get @held n) (do (swap! held dissoc n) {:exit 0}) {:exit 1 :err "No such container"})
                   "run" (let [opt (fn [k] (map second (filter #(= k (first %)) (partition 2 1 argv))))]
                           (swap! held assoc (first (opt "--name"))
                                  {:running? true :dir (first (opt "-w"))
                                   :labels (into {} (map #(vec (str/split % #"=" 2))) (opt "--label"))
                                   :env (for [e (opt "-e")] (if (str/includes? e "=") e (str e "=" (get (:env opts) e))))})
                           {:exit 0 :out "id"}))))]
    {:call call :argvs argvs :held held}))

(defn- ask [{:keys [call]} req]
  (with-redefs [container/image-for (constantly nil)
                container/session-credentials (constantly {"CLAUDE_CODE_OAUTH_TOKEN" "tok-secret" "NOTION_TOKEN" "ntn-secret"})]
    (chat/ask! call (assoc settings :home (at "home") :code (at "code")) req)))

(def ^:private operator #(hash-map :chat "/operator/c-1" :role :operator :dir (at "home/operator")))

(defn- runs [{:keys [argvs]}] (filter #(= "run" (second (first %))) @argvs))

(deftest no-program-gives-a-chats-agent-another-user
  (let [argv (chat/run-argv settings {:chat "x" :role :operator :dir "/nido/home/operator"})]
    (is (= ["no-new-privileges"]
           (keep (fn [[k v]] (when (= "--security-opt" k) v)) (partition 2 1 (take-while #(not= "sha256:rel" %) argv)))))))

(deftest an-agent-is-started-with-neither-the-clutchs-secrets-nor-its-control-socket
  (let [r (runtime {}) a (ask r (operator))
        [[argv opts]] (runs r)
        text (str/join " " argv)]
    (is (= {:host (chat/container-name "b" "/operator/c-1") :port 7341 :running? false}
           (select-keys a [:host :port :running?])))
    (is (re-matches #"nido-b-chat-[0-9a-f]{16}" (:host a)))
    (is (re-matches #"[0-9a-f]{64}" (:key a)))
    (doseq [no ["vsec" "vctl" "/nido/secrets" "/nido/ctl" "DOCKER_HOST" "docker.sock" "nido-b-api" "nido-b-ci"
                "tok-secret" "ntn-secret" (:key a)]]
      (is (not (str/includes? text no)) no))
    (testing "every token is given by name, its value by the runtime client's environment alone"
      (is (= "tok-secret" (get-in opts [:env "CLAUDE_CODE_OAUTH_TOKEN"])))
      (is (= (:key a) (get-in opts [:env "NIDO_CHAT_KEY"])))
      (doseq [k ["CLAUDE_CODE_OAUTH_TOKEN" "NOTION_TOKEN" "NIDO_CHAT_KEY" "NIDO_JOB_TOKEN"]]
        (is (some #{["-e" k]} (partition 2 1 argv)) k)))
    (is (= "nido-b" (second (drop-while #(not= "--network" %) argv))))
    (is (some #{["--oom-score-adj" "200"]} (partition 2 1 argv)))
    (is (= ["sha256:rel" "bb" "--config" "/opt/nido/src/bb.edn" "nido:chat:relay" ":port" "7341"] (take-last 7 argv)))
    (is (= {"nido.clutch" "b" "nido.role" "chat" "nido.chat.role" "operator"}
           (dissoc (get-in @(:held r) [(:host a) :labels]) "nido.asker" "nido.token-sha")
           (into {} (filter (fn [[k _]] (#{"nido.clutch" "nido.role" "nido.chat.role"} k)))
                 (get-in @(:held r) [(:host a) :labels]))))))

(deftest a-running-one-is-answered-to-the-dashboard-that-replaced-its-own
  (let [r (runtime {}) a (ask r (operator)) b (ask r (operator))]
    (is (= (assoc a :running? true) b) "with the key it was given")
    (is (= 1 (count (runs r))))
    (testing "asked for anew, it is ended first, and the new one's key is its own"
      (let [c (ask r (assoc (operator) :renew? true))]
        (is (false? (:running? c)))
        (is (not= (:key a) (:key c)))
        (is (= 2 (count (runs r))))))
    (testing "and one that ended is replaced"
      (swap! (:held r) assoc-in [(:host a) :running?] false)
      (is (false? (:running? (ask r (operator)))))
      (is (= 3 (count (runs r)))))
    (is (= {:ended true} (ask r (assoc (operator) :end? true))))
    (is (empty? @(:held r)))
    (is (= {:ended true} (ask r (assoc (operator) :end? true))) "ending none is done")))

(deftest an-ended-chats-container-is-removed-at-the-next-ask
  (let [chat-of (fn [clutch running?] {:running? running? :labels {"nido.clutch" clutch "nido.role" "chat"}})
        r (runtime {"gone" (chat-of "b" false) "live" (chat-of "b" true) "others" (chat-of "c" false)
                    "session" {:running? false :labels {"nido.clutch" "b" "nido.role" "session"}}})]
    (ask r (operator))
    (is (= #{"live" "others" "session"} (disj (set (keys @(:held r))) (chat/container-name "b" "/operator/c-1"))))))

(deftest a-container-of-that-name-that-is-no-chats-is-left-alone
  (let [n (chat/container-name "b" "/operator/c-1")
        r (runtime {n {:running? true :labels {"nido.clutch" "b" "nido.role" "session"} :env ["NIDO_CHAT_KEY=x"]}})]
    (is (re-find #"no chat's" (:refused (ask r (operator)))))
    (is (re-find #"no chat's" (:refused (ask r (assoc (operator) :end? true)))))
    (is (contains? @(:held r) n))))

(deftest a-sessions-chat-ends-with-its-session
  (let [wt (at "code/brian-worktrees/feat")
        r (runtime {"nido-b-brian-feat" {:running? true :dir wt
                                         :labels {"nido.clutch" "b" "nido.role" "session" "nido.session" "brian/feat"}}})
        a (ask r {:chat "brian/feat/x" :role :ui :session "brian/feat" :dir wt})]
    (is (:key a))
    (is (:refused (ask r {:chat "y" :role :ui :session "brian/other" :dir wt})) "a session is held to its own worktree")
    (ask r (operator))
    (is (= {:gone 1} (chat/sweep! (:call r) "docker" "b" "brian/feat")) "running or not")
    (is (= #{"nido-b-brian-feat" (chat/container-name "b" "/operator/c-1")} (set (keys @(:held r))))
        "the session's own container and every other chat stay")))

(deftest a-sweep-that-could-not-look-or-remove-says-so
  (let [chat (fn [m] (assoc m :labels {"nido.clutch" "b" "nido.role" "chat" "nido.session" "brian/feat"}))
        r (runtime {"nido-b-chat-1" (chat {:running? true})})
        failing (fn [verb res] (fn [argv opts] (if (= verb (second argv)) res ((:call r) argv opts))))]
    (is (re-find #"did not say which.*no answer"
                 (:why (chat/sweep! (failing "ps" {:exit 1 :err "no answer"}) "docker" "b" "brian/feat"))))
    (is (re-find #"nido-b-chat-1 was not removed: no answer"
                 (:why (chat/sweep! (failing "rm" {:exit 1 :err "no answer"}) "docker" "b" "brian/feat"))))
    (is (= {:gone 1} (chat/sweep! (failing "rm" {:exit 1 :err "Error: No such container: x"}) "docker" "b" "brian/feat"))
        "one gone meanwhile is gone")))

(deftest a-chats-container-made-long-ago-that-never-started-is-swept
  (let [chat (fn [m] (assoc m :labels {"nido.clutch" "b" "nido.role" "chat"}))
        now (.format (java.time.ZonedDateTime/now) (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss Z"))
        r (runtime {"stuck" (chat {:created "2026-01-01 10:00:00 +0100 CET"})
                    "starting" (chat {:created (str now " CET")})})]
    (is (= {:gone 1} (chat/sweep! (:call r) "docker" "b")))
    (is (= #{"starting"} (set (keys @(:held r)))) "one whose start may still be under way stays")))

(deftest a-new-agent-in-the-place-of-one-that-runs-is-of-the-same-role-session-and-directory
  (fs/create-dirs (fs/path *root* "home/snapshots/brian/c-2/tree"))
  (let [explorer {:chat "x" :role :explorer :dir (at "home/snapshots/brian/c-1/tree")}
        ;; the session's own container, which says where it works
        r (runtime {"nido-b-brian-feat" {:running? true :dir (at "code/brian-worktrees/feat")
                                         :labels {"nido.clutch" "b" "nido.role" "session" "nido.session" "brian/feat"}}})
        first-key (:key (ask r explorer))]
    (doseq [[what other] {"directory" {:dir (at "home/snapshots/brian/c-2/tree")}
                          "role" {:role :operator :dir (at "home/operator")}
                          "session" {:role :ui :session "brian/feat" :dir (at "code/brian-worktrees/feat")}
                          "a directory that is no role's" {:dir (at "elsewhere")}}]
      (is (:refused (ask r (merge explorer other {:renew? true}))) what)
      (is (= first-key (:key (ask r explorer))) (str what ": the one that runs is left")))
    (let [again (ask r (assoc explorer :renew? true))]
      (is (false? (:running? again)))
      (is (string? (:key again)))
      (is (not= first-key (:key again)) "one of the same is started in its place"))
    (is (= {:ended true} (ask r (assoc explorer :end? true))))
    (is (false? (:running? (ask r (merge explorer {:role :operator :dir (at "home/operator")}))))
        "once it has ended, the chat may be another's")))

(deftest a-start-the-runtime-refuses-is-a-refusal
  (let [r (runtime {})
        call (fn [argv opts] (if (= "run" (second argv)) {:exit 125 :err "no memory"} ((:call r) argv opts)))]
    (is (re-find #"did not start: no memory" (:refused (ask {:call call} (operator)))))
    (is (re-find #"did not answer" (:refused (ask {:call (fn [_ _] {:exit 1 :err "cannot connect"})} (operator)))))))

(deftest only-the-core-makes-a-chats-container-and-anyone-of-the-clutch-may-end-it
  (let [n (chat/container-name "b" "x")
        cfg {:mode :clutch :clutch "b"}
        chat-c {"Name" (str "/" n) "Config" {"Labels" {"nido.clutch" "b" "nido.role" "chat"}}}]
    (is (= :role (gate/reserved-name "b" n)))
    (is (seq (gate/role-refusals cfg {} {"name" n})))
    (is (seq (gate/role-refusals cfg {"Labels" {"nido.role" "chat" "nido.chat.role" "operator"}} {"name" "nido-b-x"})))
    (is (= [] (gate/role-refusals (assoc cfg :privileged? true) {"Labels" {"nido.role" "chat"}} {"name" n})))
    (doseq [a ["stop" "kill" "delete"]] (is (= [] (gate/act-refusals cfg chat-c a {})) a))
    (doseq [a ["exec" "attach" "start" "rename" "update"]] (is (seq (gate/act-refusals cfg chat-c a {"name" "nido-b-y"})) a))
    (is (seq (gate/act-refusals cfg (assoc-in chat-c ["Config" "Labels" "nido.role"] "core") "stop" {})) "of a chat's alone")))

(deftest credentials-that-cannot-be-read-are-why-no-agent-started
  (let [{:keys [call] :as r} (runtime {})
        a (with-redefs [container/image-for (constantly nil)
                        container/session-credentials
                        (fn [] (throw (ex-info "the list of Claude accounts, /h/claude-accounts.edn, is there but could not be read" {})))]
            (chat/ask! call (assoc settings :home (at "home") :code (at "code")) (operator)))]
    (is (re-find #"did not start: .*claude-accounts.edn, is there but" (str (:refused a))) "the line the chat's page shows")
    (is (empty? (runs r)) "and nothing was started")))

(deftest a-chat-whose-sessions-image-could-not-be-read-starts-in-no-other
  (let [{:keys [call] :as r} (runtime {})
        a (with-redefs [container/image-for (fn [_] (throw (ex-info "the image its session runs could not be read: docker ps exited 1: x" {})))
                        container/session-credentials (constantly {})]
            (chat/ask! call (assoc settings :home (at "home") :code (at "code")) (operator)))]
    (is (re-find #"did not start: the image its session runs could not be read: docker ps exited 1" (str (:refused a))))
    (is (empty? (runs r)))))
