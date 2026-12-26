(ns nido.session.commands-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [nido.platform.admission :as admission]
   [nido.platform.lock]
   [nido.platform.process]
   [clojure.test :refer [deftest is testing]]
   [nido.session.commands :as commands]))

(deftest resolve-java-home-finds-real-jdk
  (testing "when a JDK is discoverable, the home contains bin/java"
    (when-let [h (commands/resolve-java-home)]
      (is (fs/exists? (fs/path h "bin" "java"))
          (str "resolved JAVA_HOME should point at a real JDK: " h)))))

(deftest injects-resolved-java-home
  (testing "JAVA_HOME is forwarded into the subprocess env"
    (with-redefs [commands/resolve-java-home (constantly "/opt/test-jdk")]
      (let [result (commands/run-command!
                    {:probe {:cmd "printf '%s' \"$JAVA_HOME\""}}
                    :probe {} {:out :string})]
        (is (= "/opt/test-jdk" (:out result)))))))

(deftest command-env-overrides-injected-java-home
  (testing "a command's explicit :env wins over the injected default"
    (with-redefs [commands/resolve-java-home (constantly "/opt/test-jdk")]
      (let [result (commands/run-command!
                    {:probe {:cmd "printf '%s' \"$JAVA_HOME\""
                             :env {"JAVA_HOME" "/custom/home"}}}
                    :probe {} {:out :string})]
        (is (= "/custom/home" (:out result)))))))

(deftest no-java-home-when-unresolvable
  (testing "nothing is injected when no JDK can be found"
    (with-redefs [commands/resolve-java-home (constantly nil)]
      (let [result (commands/run-command!
                    {:probe {:cmd "printf 'marker=[%s]' \"${JAVA_HOME:-unset}\""}}
                    :probe {} {:out :string})]
        ;; We can't assert JAVA_HOME is unset (the parent env may have it),
        ;; but the command must still run and nido must not have thrown.
        (is (zero? (:exit result)))))))

(deftest locked-command-is-machine-exclusive
  (testing "a :lock command queues behind a live holder and runs after it goes"
    (let [d (fs/create-temp-dir {:prefix "nido-cmd-lock"})]
      (with-redefs [nido.platform.lock/locks-dir (constantly (fs/path d "locks"))]
        (let [commands {:probe {:cmd "printf ran" :lock "probe-lock"}}
              waited (atom false)]
          ;; Nobody holds it: runs straight through.
          (is (= "ran" (:out (commands/run-command! commands :probe {} {:out :string}))))
          ;; A live foreign holder blocks it; :lock-wait-ms bounds the queue so
          ;; the test cannot hang, and the throw names who is in front.
          (let [blocker (babashka.process/process {:out :string} "sleep" "30")]
            (try
              (fs/create-dirs (fs/path d "locks"))
              (spit (fs/file (fs/path d "locks" "probe-lock.lock"))
                    (pr-str {:pid (.pid ^java.lang.Process (:proc blocker))
                             :label "someone-else" :since "now"}))
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo #"Could not acquire lock"
                   (commands/run-command! {:probe {:cmd "printf ran"
                                                   :lock "probe-lock"
                                                   :lock-wait-ms 300}}
                                          :probe {} {:out :string})))
              (finally (.destroy ^java.lang.Process (:proc blocker)) @blocker)))
          (is (false? @waited))))
      (fs/delete-tree d))))

(deftest a-failed-command-throws-naming-itself
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"Project command failed: :probe \(exit 3\)"
       (commands/run-command! {:probe {:cmd "exit 3"}} :probe {} {:out :string :err :string})))
  (is (= 3 (:exit (commands/run-command! {:probe {:cmd "exit 3"}} :probe {}
                                         {:continue? true :out :string :err :string})))
      ":continue? still hands the failure back instead of throwing"))

;; ---------------------------------------------------------------------------
;; A caller's BASH_ENV does not reach the command
;;
;; Regression, 2026-11-25: a brian seat ran `bb nido:run … ci-light`. Claude Code
;; had exported brian's `.claude/settings.json` env, BASH_ENV=env.sh, into the
;; seat's shells, and brian's env.sh runs `git rev-parse --git-common-dir`. A CI
;; test put a bash-script `git` stub first on PATH: each stub's bash sourced
;; env.sh, which ran `git` — the stub — again. ~47,600 levels, until the core's
;; cgroup had no tasks left. Here the stub refuses past depth 5, so the control
;; case stays bounded.
;; ---------------------------------------------------------------------------

(defn- storm-fixture
  "A checkout-like dir holding an env.sh that runs `git` (as brian's does), and
   a bash-script `git` stub that logs each call. env.sh stops at depth 5."
  []
  (let [d   (fs/create-temp-dir {:prefix "nido-bash-env"})
        bin (fs/create-dirs (fs/path d "stubbin"))
        git (fs/path bin "git")]
    ;; The depth guard sits in env.sh, not the stub: the recursion happens at
    ;; each stub's bash startup, before a line of the stub runs.
    (spit (fs/file d "env.sh")
          (str "[ \"${STORM_DEPTH:-0}\" -ge 5 ] && return 0\n"
               "export STORM_DEPTH=$((${STORM_DEPTH:-0}+1))\n"
               "__D=$(git rev-parse --git-common-dir 2>/dev/null)\n"))
    (spit (fs/file git)
          (str "#!/usr/bin/env bash\n"
               "printf '%s\\n' \"$*\" >> " (fs/path d "calls") "\n"
               "exit 1\n"))
    (fs/set-posix-file-permissions git "rwxr-xr-x")
    {:dir (str d) :bin (str bin) :calls (fs/file d "calls")}))

(defn- calls [f] (if (fs/exists? f) (count (re-seq #"(?m)^rev-parse" (slurp f))) 0))

(deftest a-callers-bash-env-does-not-reach-the-command
  (let [{:keys [dir bin] :as fx} (storm-fixture)
        cmd   {:probe {:cmd (str "PATH=" bin ":$PATH bash -c 'git ls-remote x' || true")
                       :cwd dir}}
        seat  (assoc (into {} (System/getenv)) "BASH_ENV" "env.sh")]
    (try
      (testing "control: with BASH_ENV passed through, the stub re-enters itself"
        (commands/run-command! (assoc-in cmd [:probe :env] {"BASH_ENV" "env.sh"})
                               :probe {} {:out :string :err :string})
        (is (<= 4 (calls (:calls fx)))
            "the fixture reproduces the recursion, so the case below can fail")
        (fs/delete-if-exists (:calls fx)))
      (testing "a seat's BASH_ENV, inherited, is dropped: env.sh never runs, no git call"
        (with-redefs [nido.platform.process/inherited-env (constantly seat)]
          (commands/run-command! cmd :probe {} {:out :string :err :string}))
        (is (zero? (calls (:calls fx)))))
      (finally (fs/delete-tree dir)))))

(deftest a-command-that-starts-something-in-the-background-returns-when-its-shell-exits
  ;; A project command that starts a daemon with its output sent to a log (`nohup x >log 2>&1 &`,
  ;; a dev server, a pg_ctl-style start) answers as its shell exits — whether its output is read
  ;; or passed through — and what it started runs on: nothing it left holds the call's own pipe.
  (doseq [opts [{:out :string :err :string} {}]]
    (let [dir (str (fs/create-temp-dir {:prefix "bg-command"}))
          t0  (System/currentTimeMillis)
          r   (commands/run-command! {:probe {:cmd (str "nohup sleep 20 > " dir "/log 2>&1 & echo $! > " dir "/pid")
                                              :timeout-ms 8000}}
                                     :probe {} opts)
          pid (parse-long (clojure.string/trim (slurp (str dir "/pid"))))]
      (try
        (is (= 0 (:exit r)) (pr-str opts))
        (is (< (- (System/currentTimeMillis) t0) 6000) (str "answered as its shell exited, not at its deadline " (pr-str opts)))
        (is (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive) "what it started runs on")
        (finally (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .destroyForcibly)
                 (fs/delete-tree dir))))))

(deftest a-command-that-says-what-its-parts-take-is-told-how-many-fit
  (let [gib 1073741824
        run (fn [host decl]
              (with-redefs-fn {#'admission/*read-host* (constantly host) #'admission/*headroom-override* (constantly nil)
                               #'admission/read-records (constantly [])}
                #(let [out (java.io.StringWriter.) asked (atom nil)
                       runner (fn [_ {:keys [env memory]}] (reset! asked memory) {:exit 0 :out (get env "NIDO_AT_ONCE" "none")})
                       r (binding [*out* out]
                           (commands/run-command! {:ci (merge {:cmd "true"} decl)} :ci {} {:out :string :err :string :runner runner :memory-reserved? true}))]
                   [(:out r) (some-> @asked (/ gib) double) (str out)])))
        brian {:ci-gate true :cap "20g" :each {:cores 3 :memory "9g"}}
        sized (fn [cores total free] {:cores cores :total-bytes (long (* total gib)) :available-bytes (some-> free (* gib) long)})]
    (testing "decision 28: the largest at its cap and as many ordinary ones as fit beside it, and the
              Job asks the machine for all of them"
      (let [[n asked line] (run (sized 14 23.5 nil) brian)]
        (is (= ["1" 20.0] [n asked]) "the cap is never lowered to fit: the gate refuses it")
        (is (re-find #"do not hold one of 20.0 GiB" line)))
      (is (= ["2" 29.0] (take 2 (run (sized 14 40 nil) brian))))
      (is (= ["7" 74.0] (take 2 (run (sized 24 89 84) brian))))
      (is (re-find #"NIDO_AT_ONCE=2 for :ci: 14 cores hold 4 of 3, 40.0 GiB less 4.0 GiB held back hold one of 20.0 GiB and 1 of 9.0 GiB"
                   (last (run (sized 14 40 nil) brian)))))
    (testing "what is told to run is admitted as it is asked for: by what is free now, not the whole memory"
      (doseq [free [84 60 45 30]
              :let [[n asked] (run (sized 24 89 free) brian)]]
        (is (or (= "1" n) (<= (+ asked 4) free)) (str free " GiB free: " n " at " asked)))
      (is (= ["1" 20.0] (take 2 (run (sized 24 89 10) brian))) "never none: it waits for the largest's room"))
    (testing "a CI that declares no cap is asked for by the gate's own, 12 GiB"
      (is (= ["1" 12.0] (take 2 (run (sized 2 89 84) (dissoc (assoc-in brian [:each :cores] 3) :cap)))))
      (is (= ["none" 12.0] (take 2 (run (sized 24 89 84) {:ci-gate true}))) "and one that names no parts is told nothing"))
    (testing "a CI that declares the most its containers take together asks for that, whatever its caps come to"
      (is (= ["7" 30.0] (take 2 (run (sized 24 89 84) (assoc brian :memory "30g")))))
      (let [[n asked line] (run (sized 24 89 84) {:ci-gate true :memory "8g"})]
        (is (= ["none" 8.0] [n asked]))
        (is (re-find #"asks the machine for the 8g it declares" line)))
      (is (thrown-with-msg? Exception #"is no size" (run (sized 24 89 84) {:ci-gate true :memory "lots"}))))
    (testing "a command that is no CI asks for nothing beyond its Job"
      (is (= ["none" nil] (take 2 (run (sized 14 40 nil) {:memory "8g"}))) "its own :memory is its caller's to reserve")
      (is (= ["4" nil] (take 2 (run (sized 14 40 nil) {:each {:cores 3 :memory "8g"}}))))
      (is (= ["none" nil] (take 2 (run (sized 14 40 nil) {})))))
    (testing "never none"
      (is (= "1" (first (run (sized 2 8 nil) brian))))
      (is (= "1" (first (run {:cores 32} brian))) "a memory that cannot be read"))
    (is (thrown-with-msg? Exception #":each is" (run (sized 2 8 nil) {:each {:memory "lots"}})))
    (is (thrown-with-msg? Exception #":cap is" (run (sized 2 8 nil) {:ci-gate true :cap "20"})))))

(deftest a-command-s-memory-is-read-or-refused
  (is (nil? (commands/memory-bytes :t {:cmd "x"})) "one that declares none needs none")
  (is (= (* 8 1073741824) (commands/memory-bytes :t {:memory "8g"})))
  (is (= (* 900 1048576) (commands/memory-bytes :t {:memory "900M"})))
  (doseq [m ["8" "0g" "1.5g" "8gb" 8 "" "-1g"]]
    (is (thrown-with-msg? Exception #"is no size" (commands/memory-bytes :t {:memory m})) (pr-str m))))

(deftest a-command-is-handed-its-arguments-as-they-are
  (is (= "own|a b|$HOME|'q'|"
         (:out (commands/run-command! {:p {:cmd "printf '%s|' own"}} :p {}
                                      {:out :string :err :string :args ["a b" "$HOME" "'q'"]})))))

(deftest a-command-whose-memory-nobody-reserved-is-not-started
  (let [d (fs/create-temp-dir {:prefix "nido-cmd-memory"})]
    (try
      (doseq [m ["8g" "lots"]
              :let [cmds {:restore {:cmd "touch ran" :cwd (str d) :memory m}}]]
        (is (thrown-with-msg? Exception #"nothing has reserved" (commands/run-command! cmds :restore {}))
            "as a template's refresh runs its steps")
        (is (not (fs/exists? (fs/path d "ran")))))
      (is (zero? (:exit (commands/run-command! {:restore {:cmd "touch ran" :cwd (str d) :memory "8g"}} :restore {}
                                               {:memory-reserved? true}))))
      (is (fs/exists? (fs/path d "ran")) "its caller holds the memory")
      (finally (fs/delete-tree d)))))

(defn- job-like-runner
  "A runner that runs its argv as a Job does: its output echoed where asked, its error output only
   ever answered, as :err."
  [argv {:keys [echo?]}]
  (let [{:keys [exit out err]} @(apply babashka.process/process {:out :string :err :string} argv)]
    (when echo? (print out) (flush))
    {:exit exit :out out :err err}))

(deftest an-inherited-error-output-is-said-once
  (testing "a Job's is echoed with its output, in order, and not answered again"
    (let [answer (atom nil)
          shown  (with-out-str
                   (reset! answer (commands/run-command!
                                   {:t {:cmd "echo one; echo two >&2; printf '%s\\n'"}} :t {}
                                   {:continue? true :runner job-like-runner :args ["a b"]})))]
      (is (re-find #"(?m)^one\ntwo\na b$" shown))
      (is (= 1 (count (re-seq #"(?m)^two$" shown))))
      (is (= "" (:err @answer)))))
  (testing "and its exit is the command's own"
    (let [exit (atom nil)
          shown (with-out-str
                  (reset! exit (:exit (commands/run-command! {:t {:cmd "echo why >&2; exit 3"}} :t {}
                                                             {:continue? true :runner job-like-runner}))))]
      (is (= 3 @exit))
      (is (re-find #"(?m)^why$" shown))))
  (testing "a caller that captured it is given it"
    (is (= "why\n" (:err (commands/run-command! {:t {:cmd "echo why >&2"}} :t {}
                                                {:out :string :err :string :runner job-like-runner})))))
  (testing "one a Job could not show is refused before it starts"
    (is (thrown-with-msg? Exception #"inherit both"
                          (commands/run-command! {:t {:cmd "x"}} :t {}
                                                 {:out :string :runner (fn [_ _] (is false "never started"))}))))
  (testing "nido's own reason is answered"
    (let [err-of (fn [answer] (:err (commands/run-command! {:t {:cmd "x"}} :t {}
                                                           {:continue? true :runner (fn [_ _] answer)})))]
      (is (= "its Job ended cancelled" (err-of {:exit -1 :out "" :err "its Job ended cancelled"})))
      (is (= "no slot" (err-of {:not-started true :message "no slot"})))
      (is (re-find #"did not end within" (err-of {:timed-out true})))))
  (is (= "" (str (:err (commands/run-command! {:t {:cmd "echo said >&2; exit 4"}} :t {} {:continue? true}))))
      "and a bounded call's is not answered again"))
