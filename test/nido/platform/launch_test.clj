(ns nido.platform.launch-test
  "The job-launch floor (the factory design, ws-20261205-0d3cbd): the launcher and the Enclosure
   port, run for real on the test harness's driver (`nido.test.enclosure-driver`)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.config :as config]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.secrets :as secrets]
            [nido.platform.vcs-guard :as vcs-guard]
            [nido.test.enclosure-driver :as harness]))

(def ^:private committed
  {:attempt (fn [_] {:recorded :committed :position 1 :committed-at (System/currentTimeMillis)})
   :owner   (fn [_] {:recorded :committed :position 1 :committed-at 0})})

(def ^:dynamic ^:private *root* nil)

(use-fixtures :each
  (fn [t]
    (let [root (str (fs/create-temp-dir {:prefix "launch"}))]
      (binding [*root* root]
        (with-redefs [core/nido-root (constantly root)]
          (try (t) (finally (fs/delete-tree root))))))))

(defn- job-enclosure [id] (enclosure/make {:kind :job :id id} :job {}))

(defn- await-members [id pred]
  (let [until (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [m (enclosure/members launch/call! id)]
        (if (or (pred m) (> (System/currentTimeMillis) until)) m (do (Thread/sleep 100) (recur)))))))

(deftest a-bounded-call-answers-its-exit-its-deadline-or-why-it-did-not-start
  (is (= {:exit 0 :out "hi\n" :err ""} (launch/call! ["echo" "hi"] {:timeout-ms 5000})))
  (is (= "x" (:out (launch/call! ["cat"] {:timeout-ms 5000 :in "x"}))))
  (is (= {:timed-out true} (launch/call! ["sleep" "30"] {:timeout-ms 200})))
  (is (:not-started (launch/call! ["nido-no-such-program"] {:timeout-ms 1000})))
  (testing "a call without a deadline does not start"
    (is (:not-started (launch/call! ["true"] {})))))

(deftest a-git-call-whose-repository-s-configuration-could-not-be-read-does-not-run
  (let [r (str *root* "/r") ran (str *root* "/ran")
        planted ["git" "-c" (str "alias.planted=!touch " ran) "planted"]]
    (is (= 0 (:exit (launch/call! ["git" "init" "-q" r] {:timeout-ms 20000}))))
    (with-redefs [vcs-guard/active? (constantly true)]
      (testing "answered, it runs"
        (is (= 0 (:exit (launch/call! planted {:dir r :timeout-ms 20000}))))
        (is (fs/exists? ran))
        (fs/delete ran))
      (testing "unanswered, it does not, and says why"
        (with-redefs [launch/config-read (fn [& _] {:timed-out true})]
          (let [a (launch/call! planted {:dir r :timeout-ms 20000})]
            (is (:not-started a))
            (is (str/includes? (str (:message a)) "configuration"))
            (is (not (fs/exists? ran))))))
      (testing "the reads get what is left of the call's deadline, and no more"
        (let [given (atom [])]
          (with-redefs [launch/config-read (fn [_ _ _ ms] (swap! given conj ms) (Thread/sleep (long ms)) {:timed-out true})]
            (is (:not-started (launch/call! ["git" "status"] {:dir r :timeout-ms 300})))
            (is (= 1 (count @given)))
            (is (<= (first @given) 300))))))))

(deftest a-git-call-whose-committer-could-not-be-read-is-answered-and-does-not-run
  (let [r (str *root* "/r") ran (str *root* "/ran")
        call! #(launch/call! ["git" "-c" (str "alias.planted=!touch " ran) "planted"] {:dir r :timeout-ms 20000})]
    (is (= 0 (:exit (launch/call! ["git" "init" "-q" r] {:timeout-ms 20000}))))
    (with-redefs [vcs-guard/active? (constantly true) launch/named-committer? (constantly false)]
      (with-redefs [secrets/read-secret (fn [s] (throw (ex-info (str "credential " s " could not be reached: x") {:credential :unreadable})))]
        (let [a (call!)]
          (is (true? (:not-started a)))
          (is (str/includes? (str (:message a)) "nido-committer could not be reached"))
          (is (not (fs/exists? ran)))))
      (testing "a clutch that keeps none has its calls run"
        (with-redefs [secrets/read-secret (constantly nil)]
          (is (= 0 (:exit (call!))))
          (is (fs/exists? ran)))))))

(deftest a-git-call-that-could-enter-a-nested-repository-does-not-run-beside-the-credentials
  (let [r (str *root* "/r")]
    (is (= 0 (:exit (launch/call! ["git" "init" "-q" r] {:timeout-ms 20000}))))
    (with-redefs [vcs-guard/active? (constantly true)]
      (doseq [held? [true false]]
        (with-redefs [vcs-guard/holds-secrets? (constantly held?)]
          (let [a (launch/call! ["git" "add" "--all"] {:dir r :timeout-ms 20000})]
            (is (= held? (boolean (:not-started a))))
            (is (= held? (str/includes? (str (:message a)) "run it in the session instead")))))))))

;; ── a FIFO where a repository keeps a file: opened to be read, it holds its reader until someone writes ──

(defn- timed
  "What bounded call `argv` answers under `opts`, and the ms it took; :held where it is not over after 12 s."
  [argv opts]
  (let [from (System/currentTimeMillis)]
    (deref (future [(try (launch/call! argv opts) (catch Throwable t {:threw t})) (- (System/currentTimeMillis) from)]) 12000 [:held 12000])))

(defn- with-repositories
  "Call `f` with a git repository, a worktree of it, and a jj repository with its git store inside, below a new
   directory, while calls are guarded as they are beside the credentials."
  [f]
  (let [d (str *root* "/" (random-uuid)) git (str d "/git") wt (str d "/wt") jj (str d "/jj")
        ok! (fn [& argv] (let [r (launch/call! (vec argv) {:dir d :timeout-ms 20000 :env {"XDG_CONFIG_HOME" (str d "/xdg") "JJ_CONFIG" "/dev/null"}})]
                           (assert (= 0 (:exit r)) (str argv r))))]
    (fs/create-dirs d)
    (ok! "git" "init" "-q" "-b" "main" git)
    (ok! "git" "-C" git "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "--allow-empty" "-m" "a")
    (ok! "git" "-C" git "worktree" "add" "-q" wt "-b" "w")
    (ok! "jj" "git" "init" "--no-colocate" jj)
    (with-redefs [vcs-guard/active? (constantly true) vcs-guard/holds-secrets? (constantly true)
                  config/read-projects (constantly {"p" {:directory git}})]
      (f {:git git :wt wt :jj jj}))))

(defn- fifo! [f]
  (fs/delete-tree f)
  (assert (= 0 (:exit (launch/call! ["mkfifo" (str f)] {:timeout-ms 5000})))))

(deftest a-pipe-where-nido-reads-a-repository-s-file-refuses-the-call-at-once
  (doseq [[at place & argv] [[:git ".git/commondir" "git" "log" "-1"] [:wt ".git" "git" "status"] [:wt "../git/.git/worktrees/wt/commondir" "git" "status"]
                             [:jj ".jj/repo" "jj" "log"] [:jj ".jj/repo/config-id" "jj" "log"] [:jj ".jj/workspace-config-id" "jj" "log"]
                             [:jj ".jj/repo/store/git_target" "jj" "log"]]]
    (testing place
      (with-repositories
        (fn [at-of]
          (let [f    (fs/normalize (fs/path (at-of at) place))
                call #(timed (vec argv) {:dir (at-of at) :timeout-ms 11000})
                refused? (fn [[r ms]]
                           (is (:not-started r))
                           (is (str/includes? (str (:message r)) (str f)))
                           (is (> 9000 ms) "at once, and not by its deadline"))]
            (fifo! f)
            (refused? (call))
            (when-not (str/ends-with? place "-id")     ; which a process without the credentials does not read
              (with-redefs [vcs-guard/holds-secrets? (constantly false)]
                (is (not= :held (first (call))))))
            (testing "nor is one longer than such a file is read"
              (fs/delete f)
              (with-open [o (java.io.RandomAccessFile. (str f) "rw")] (.setLength o 100000000))
              (refused? (call))))))))
  (testing "one put there right after the look at it is waited for to the call's deadline"
    (with-repositories
      (fn [{:keys [git]}]
        (fifo! (str git "/.git/commondir"))
        (with-redefs [fs/regular-file? (constantly true)]
          (let [[r ms] (timed ["git" "log" "-1"] {:dir git :timeout-ms 1000})]
            (is (:not-started r))
            (is (> 6000 ms))))))))

(deftest a-pipe-where-git-or-jj-reads-a-file-of-its-own-holds-the-call-to-its-deadline
  (doseq [[at place & argv] [[:git ".git/index" "git" "status"] [:git ".git/packed-refs" "git" "log" "-1"] [:git ".git/HEAD" "git" "rev-parse" "HEAD"]
                             [:git ".git/config" "git" "log" "-1"] [:git ".git/config" "git" "config" "--list"] [:git ".git/refs/heads/main" "git" "log" "-1"]
                             [:git ".git/objects/info/alternates" "git" "log" "-1"] [:git ".git/logs/HEAD" "git" "update-ref" "HEAD" "HEAD"]
                             [:wt ".gitignore" "git" "status"]
                             [:jj ".jj/repo/config.toml" "jj" "log"] [:jj ".jj/working_copy/checkout" "jj" "log"]
                             [:jj ".jj/repo/store/git/config" "jj" "log"] [:jj ".jj/repo/store/git/packed-refs" "jj" "git" "export"]]]
    (testing (str place " " argv)
      (with-repositories
        (fn [at-of]
          (fifo! (str (at-of at) "/" place))
          (let [[r ms] (timed (vec argv) {:dir (at-of at) :timeout-ms 1000})]
            (is (or (:timed-out r) (:not-started r)) (pr-str r))
            (is (> 9000 ms))))))))

(deftest the-files-a-git-call-was-given-go-with-it-however-it-ended
  (let [r     (str *root* "/r2")
        made  #(set (filter (fn [n] (str/starts-with? n "nido-git-")) (.list (io/file (System/getProperty "java.io.tmpdir")))))
        call! (fn [argv & [more]] (launch/call! argv (merge {:dir r :timeout-ms 20000} more)))
        was   (made)]
    (is (= 0 (:exit (launch/call! ["git" "init" "-q" "-b" "main" r] {:timeout-ms 20000}))))
    (with-redefs [vcs-guard/active? (constantly true)]
      (testing "its end, its deadline, a start that fails, a throw"
        (is (= 0 (:exit (call! ["git" "status"]))))
        (is (= {:timed-out true} (call! ["git" "-c" "alias.w=!sleep 30" "w"] {:timeout-ms 3000})))
        (is (:not-started (call! ["git" "status"] {:env {"PATH" "/nowhere"}})))
        (is (= "thrown" (try (call! ["git" "status"] {:on-start (fn [_] (throw (ex-info "thrown" {})))}) (catch Exception e (ex-message e)))))
        (is (= was (made))))
      (testing "but for what is not in the repository: the call failed, and says where it lies"
        (let [a (call! ["git" "-c" "alias.w=!echo x > \"$GIT_COMMON_DIR/new-thing\"" "w"])
              [_ d] (re-find #"kept in (\S+): new-thing" (str (:err a)))]
          (is (= 1 (:exit a)))
          (is (= "x\n" (slurp (str d "/new-thing"))))
          (fs/delete-tree d))))))

(deftest a-configuration-read-is-ended-whole-however-it-is-cut-short
  (let [pid-in   (fn [f] (loop [n 0] (or (when (fs/exists? f) (parse-long (str/trim (slurp f))))
                                         (when (< n 200) (Thread/sleep 50) (recur (inc n))))))
        sleeper  (fn [f] ["sh" "-c" (str "sleep 60 & echo $! > " f ".t; mv " f ".t " f "; wait")])
        gone?    (fn [pid] (loop [n 0] (cond (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)) true
                                             (< n 100) (do (Thread/sleep 50) (recur (inc n)))
                                             :else false)))]
    (testing "by its deadline"
      (let [f (str *root* "/a")]
        (is (= {:timed-out true} (#'launch/config-read (sleeper f) nil {} 1500)))
        (is (gone? (pid-in f)))))
    (testing "by an interrupt, which is thrown on"
      (let [f (str *root* "/b") thrown (promise)
            t (Thread. #(deliver thrown (try (#'launch/config-read (sleeper f) nil {} 60000) (catch InterruptedException _ ::interrupted))))]
        (.start t)
        (let [pid (pid-in f)]
          (.interrupt t)
          (is (= ::interrupted (deref thrown 10000 ::pending)))
          (is (gone? pid)))))
    (testing "one that cannot start says so"
      (is (:not-started (#'launch/config-read ["nido-no-such-program"] nil {} 1000))))))

(deftest a-bounded-call-ends-its-descendants-at-its-deadline
  (let [marker (str *root* "/child-pid")]
    (is (= {:timed-out true}
           (launch/call! ["sh" "-c" (str "sleep 30 & echo $! > " marker "; wait")] {:timeout-ms 500})))
    (let [pid (parse-long (str/trim (slurp marker)))]
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))
          "the backgrounded child went with the call"))))

(defn- alive? [pid] (boolean (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- ended-soon? [pid]
  (let [until (+ (System/currentTimeMillis) 5000)]
    (loop [] (cond (not (alive? pid)) true
                   (> (System/currentTimeMillis) until) false
                   :else (do (Thread/sleep 50) (recur))))))

(defn- pid-in
  "The pid `file` comes to hold, waited for up to 5s."
  [file]
  (let [until (+ (System/currentTimeMillis) 5000)]
    (loop []
      (or (when (fs/exists? file) (parse-long (str/trim (slurp file))))
          (when (< (System/currentTimeMillis) until) (Thread/sleep 50) (recur))))))

(deftest a-bounded-call-whose-wait-is-cut-short-is-ended-first
  ;; [bounded-call-in-caller-enclosure]: nobody is left to hold it to its deadline
  (testing "by an interrupt of the calling thread, while it runs and while its output drains"
    (doseq [[label end] {"runs" "wait" "drains" "exit 0"}]
      (let [own    (str *root* "/" label "-own") child (str *root* "/" label "-child")
            answer (promise)
            caller (doto (Thread. (bound-fn []
                                    (deliver answer
                                             (try (launch/call! ["sh" "-c" (str "echo $$ > " own "; sleep 30 & echo $! > " child "; " end)]
                                                                {:timeout-ms 25000})
                                                  (catch InterruptedException _ :interrupted)))))
                     (.start))
            pids   [(pid-in own) (pid-in child)]]
        (Thread/sleep 400)
        (.interrupt caller)
        (is (= :interrupted (deref answer 15000 :never)) label)
        (is (every? ended-soon? pids) label))))
  (testing "by an :on-start that throws"
    (let [pid (promise)]
      (is (thrown-with-msg? Exception #"no" (launch/call! ["sleep" "30"] {:timeout-ms 25000
                                                                         :on-start (fn [^java.lang.ProcessHandle h]
                                                                                     (deliver pid (.pid h))
                                                                                     (throw (ex-info "no" {})))})))
      (is (ended-soon? @pid)))))

(defn- call-leaving-two!
  "Run a bounded call past its deadline that starts two processes, each in a process group of its
   own, `f` handed their pids as the call's Enclosure is asked which of them are elsewhere. Answers
   the call's answer and the pids."
  [f]
  (let [a (str *root* "/a-pid") b (str *root* "/b-pid")
        own-group (fn [marker] (str "perl -e 'setpgrp(0,0); exec @ARGV' sleep 30 >/dev/null 2>&1 & echo $! > " marker "; "))
        pid #(parse-long (str/trim (slurp %)))
        r   (with-redefs [enclosure/elsewhere (fn [_ _ pids] (f (pid a) (pid b) pids))]
              (launch/call! ["sh" "-c" (str (own-group a) (own-group b) "wait")] {:timeout-ms 1000}))]
    [r (pid a) (pid b)]))

(deftest a-bounded-call-s-deadline-spares-a-descendant-in-another-enclosure
  ;; [never-kills-to-make-room-stops-for-own-reasons]: a Session's service started beneath a call
  ;; that runs out of time is its Session's to end.
  (let [[r theirs ours] (call-leaving-two! (fn [a _ pids] {:elsewhere (filterv #{a} pids)}))]
    (try
      (is (= {:timed-out true} r))
      (is (ended-soon? ours) "the call's own descendant goes, though it left the call's group")
      (is (alive? theirs) "the other Enclosure's is left running")
      (finally (some-> (java.lang.ProcessHandle/of theirs) (.orElse nil) .destroyForcibly)))))

(deftest a-bounded-call-whose-descendants-cannot-be-placed-ends-itself-alone
  (let [[r a b] (call-leaving-two! (fn [_ _ _] {:unavailable true :why "ps did not answer"}))]
    (try
      (is (= {:timed-out true} r) "the call still ends, and says so")
      (is (and (alive? a) (alive? b)) "what may be another Enclosure's is not ended")
      (finally (doseq [p [a b]] (some-> (java.lang.ProcessHandle/of p) (.orElse nil) .destroyForcibly))))))

;; A process adopted into another Enclosure keeps the process group it was started in.
(deftest a-bounded-call-s-deadline-spares-one-of-its-group-in-another-enclosure
  (let [a (str *root* "/adopted-pid") b (str *root* "/own-pid")
        pid #(parse-long (str/trim (slurp %)))
        script (str "sleep 30 >/dev/null 2>&1 & echo $! > " a "; sleep 30 >/dev/null 2>&1 & echo $! > " b "; wait")
        r (with-redefs [enclosure/elsewhere (fn [_ _ pids] {:elsewhere (filterv #{(pid a)} pids)})]
            (launch/call! ["sh" "-c" script] {:timeout-ms 1000}))]
    (try
      (is (= {:timed-out true} r))
      (is (ended-soon? (pid b)) "the call's own goes")
      (is (alive? (pid a)) "the adopted one is its Enclosure's to end")
      (finally (some-> (java.lang.ProcessHandle/of (pid a)) (.orElse nil) .destroyForcibly)))))

;; Both descendants hold the call's output open past its deadline; one is another Enclosure's.
(deftest a-deadline-ends-its-own-holder-of-the-output-and-waits-for-no-spared-one
  (let [a (str *root* "/holder-spared") b (str *root* "/holder-own")
        pid #(parse-long (str/trim (slurp %)))
        script (str "sleep 30 & echo $! > " a "; sleep 30 & echo $! > " b "; echo begun")
        t0 (System/currentTimeMillis)
        r (with-redefs [enclosure/elsewhere (fn [_ _ pids] {:elsewhere (filterv #{(pid a)} pids)})]
            (launch/call! ["sh" "-c" script] {:timeout-ms 1000}))]
    (try
      (is (= {:timed-out true} r) "its program has exited, its output is still held")
      (is (< (- (System/currentTimeMillis) t0) 10000) "nobody waits for the spared one to let go")
      (is (ended-soon? (pid b)) "the call's own holder goes")
      (is (alive? (pid a)) "the other Enclosure's stays")
      (finally (some-> (java.lang.ProcessHandle/of (pid a)) (.orElse nil) .destroyForcibly)))))

(deftest a-bounded-call-is-ended-before-its-descendants-are-placed
  (let [root (promise) at-reading (promise) child (str *root* "/slow-child")]
    (with-redefs [enclosure/elsewhere (fn [call _ _]
                                        (deliver at-reading (alive? (deref root 1000 nil)))
                                        ;; a lookup that stalls: ended within the end's own bound
                                        (call ["sleep" "60"] {:timeout-ms 60000})
                                        {:unavailable true :why "stalled"})]
      (let [t0 (System/currentTimeMillis)
            r  (launch/call! ["sh" "-c" (str "sleep 30 >/dev/null 2>&1 & echo $! > " child "; wait")]
                             {:timeout-ms 1000 :on-start #(deliver root (.pid ^java.lang.ProcessHandle %))})]
        (is (= {:timed-out true} r))
        (is (false? (deref at-reading 0 nil)) "the call's own process was gone before anything was read")
        (is (< (- (System/currentTimeMillis) t0) 20000) "a stalled lookup does not hold the end")
        (is (ended-soon? (parse-long (str/trim (slurp child)))) "and its group went, unread")))))

;; [bounded-call-in-caller-enclosure]: the desk's call is in no Enclosure, and none is elsewhere where no
;; driver encloses, so all it started goes.
(deftest a-desk-s-call-ends-with-all-it-started-where-no-driver-encloses
  (let [declared @#'launch/desk-without-clutch
        was      @declared
        out      (str *root* "/desk-out-of-group")]
    (try
      (with-redefs-fn {#'launch/inherited-enclosure  (constantly nil)
                       #'enclosure/host-registered   (constantly nil)
                       #'container/runtime?          (constantly false)}
        (fn []
          (launch/desk-unenclosed!)
          (is (= {:elsewhere []} (enclosure/elsewhere nil {:pid 1 :marker nil} [1])))
          (is (= {:timed-out true}
                 (launch/call! ["sh" "-c" (str "perl -e 'setpgrp(0,0); exec @ARGV' sleep 30 >/dev/null 2>&1 & echo $! > " out "; wait")]
                               {:timeout-ms 1000})))
          (is (ended-soon? (parse-long (str/trim (slurp out)))) "one that left the call's group too")))
      (finally (reset! declared was)))))

(defn- macos-table
  "A process table the macOS driver reads and signals through `:call`. `rows` is pid → [ppid pgid
   tag], on pids no host process has; `on-signal`, given the table, the signal and its pids, answers
   the table after it, or nil where kill could not be started."
  [rows on-signal]
  (let [table (atom rows), sent (atom [])]
    {:table table
     :sent  sent
     :call  (fn [[cmd sig & pids] _]
              (if (= "ps" cmd)
                {:exit 0 :out (str/join "\n" (for [[pid [ppid pgid tag]] (sort @table)]
                                               (str pid " " ppid " " pgid " 100 0.0 prog"
                                                    (when tag (str " NIDO_ENCLOSURE=" tag)))))}
                (let [pids (mapv parse-long pids)]
                  (swap! sent conj [sig pids])
                  (if-let [t (on-signal @table sig pids)]
                    (do (reset! table t) {:exit 0 :out ""})
                    {:not-started true :message "no process to spare"}))))}))

(deftest the-harness-driver-names-the-processes-of-other-enclosures
  (let [d   @(requiring-resolve 'nido.test.enclosure-driver/driver)
        a   "nido-enc-job-aaaaaaaaaaaaaaaa" s "nido-enc-session-cccccccccccccccc"
        out (str "  10     1    10   1024   0.0 /bin/a NIDO_ENCLOSURE=" a "\n"
                 "  11    10    10   1024   0.0 /bin/helper\n"
                 "  30    10    30   1024   0.0 /bin/service NIDO_ENCLOSURE=" s "\n"
                 "  31    30    31   1024   0.0 /bin/beneath-it\n"
                 "  40     1    40   1024   0.0 /bin/untagged-orphan\n")
        call (fn [_ _] {:exit 0 :out out :err ""})]
    (is (= {:elsewhere [30 31]} ((:elsewhere d) call a [10 11 30 31 40])))
    (is (= {:elsewhere [10 11 30 31]} ((:elsewhere d) call {:pid 40 :marker nil} [10 11 30 31 40]))
        "in any, for a call in none")
    (is (= {:elsewhere [30 31]} ((:elsewhere d) call {:pid 40 :marker a} [10 11 30 31]))
        "the marker a call is given is what places it, wherever its caller runs")
    (is (:unavailable ((:elsewhere d) (constantly {:timed-out true}) a [30])) "never none where ps did not answer")))

(deftest the-harness-driver-places-no-process-by-a-marker-that-names-no-enclosure
  ;; [bounded-call-in-caller-enclosure]: such a marker proves no membership, so its process is the
  ;; call's to end — but where its group or its parent chain puts it in another Enclosure.
  (let [d    @(requiring-resolve 'nido.test.enclosure-driver/driver)
        a    "nido-enc-job-aaaaaaaaaaaaaaaa" o "nido-enc-operator-bbbbbbbbbbbbbbbb"
        s    "nido-ctr-session-0000000000000000-box"
        boot "nido-boot-0123456789abcdef"
        {:keys [call]} (macos-table {9000010 [1 9000010 a]
                                     9000020 [1 9000020 boot], 9000021 [9000020 9000021 nil]
                                     ;; a background boot beneath its operator Enclosure's wrapper
                                     9000030 [9000010 9000030 o], 9000031 [9000030 9000030 boot]
                                     9000032 [9000031 9000032 boot]
                                     9000040 [1 9000040 s]}
                                    (constantly nil))
        pids [9000010 9000020 9000021 9000030 9000031 9000032 9000040]]
    (is (= {:elsewhere [9000030 9000031 9000032 9000040]} ((:elsewhere d) call a pids)))
    (is (= {:elsewhere [9000010 9000030 9000031 9000032 9000040]}
           ((:elsewhere d) call {:pid 9000020 :marker nil} pids))
        "for a call in none")
    (is (= {:members [9000010]} ((:members d) call a)) "the boot is no member of its spawner's Enclosure")))

(defn- with-environs
  "Call `f` with this container's processes read from a directory that gives each pid of `markers` the
   marker it maps to, or :none, or :unreadable."
  [markers f]
  (let [proc (str (fs/create-temp-dir))]
    (try
      (fs/create-dirs (str proc "/self"))
      (doseq [[pid m] markers :let [d (str proc "/" pid)]]
        (fs/create-dirs d)
        (when-not (= :unreadable m)
          (spit (str d "/environ") (str "PATH=/bin\u0000" (when (string? m) (str "NIDO_ENCLOSURE=" m "\u0000")) "X=NIDO_ENCLOSURE=no\u0000"))))
      (with-redefs-fn {#'container/proc-root proc} f)
      (finally (fs/delete-tree proc)))))

(deftest the-container-driver-names-the-processes-of-other-enclosures-by-their-marker
  (let [elsewhere (:elsewhere container/driver)
        self (container/self-id) job "nido-ctr-aaaaaaaaaaaaaaaa"
        chat "nido-ctr-session-cccccccccccccccc-box" other "nido-ctr-session-dddddddddddddddd-box"]
    (with-environs {1 self 2 chat 3 :none 4 "nido-boot-0123456789abcdef" 5 other 6 job}
      (fn []
        (is (= {:elsewhere [2 5 6]} (elsewhere nil self [1 2 3 4 5 6 99])) "one that has ended is in none")
        (is (= {:elsewhere [1 5 6]} (elsewhere nil chat [1 2 3 4 5 6])) "a call made in the chat")
        (is (= {:elsewhere [2 5 6]} (elsewhere nil {:pid 3 :marker nil} [1 2 3 4 5 6])))
        (is (= {:elsewhere [1 5 6]} (elsewhere nil {:pid 1 :marker chat} [1 2 3 4 5 6]))
            "the marker a call is given places it")))
    (with-environs {1 self 2 :unreadable 5 other}
      #(is (= {:elsewhere [5] :unread [2]} (elsewhere nil self [1 2 5])) "one that cannot be read is named, and hides no other"))
    (testing "one that carries no marker is where what started it is"
      (with-environs {1 self 5 other 6 :none 7 :none 8 :none 9 :unreadable 10 :none 11 :unreadable}
        (fn []
          (doseq [[pid ppid state] [[1 0 "S"] [5 1 "S"] [6 5 "S"] [7 6 "S"] [8 1 "S"] [9 1 "S"] [10 9 "S"] [11 5 "Z"]]]
            (spit (str @#'container/proc-root "/" pid "/stat") (str pid " (a) b) " state " " ppid " 1 1 0\n")))
          (is (= {:elsewhere [5 6 7 11] :unread [9 10]} (elsewhere nil self [1 5 6 7 8 9 10 11]))
              "through a parent with none, never through one that cannot be read; a zombie is read"))))
    (with-redefs-fn {#'container/proc-root "/nowhere"}
      #(is (:unavailable (elsewhere nil self [1])) "nor where there is no /proc"))))

(deftest a-bounded-call-s-deadline-spares-a-chat-in-the-same-container
  ;; a Session's chat runs in one container with whatever else is called there: beneath the call, in a
  ;; group of its own and in the call's, its processes are its Enclosure's to end
  (let [pid-file #(str *root* "/chat-" %)
        pid  #(parse-long (str/trim (slurp (pid-file %))))
        self (container/self-id) chat "nido-ctr-session-cccccccccccccccc-box"
        own-group "perl -e 'setpgrp(0,0); exec @ARGV' "
        bg   (fn [pre n] (str pre "sleep 30 >/dev/null 2>&1 & echo $! > " (pid-file n) "; "))
        r    (with-redefs [enclosure/elsewhere
                           (fn [call _ pids]
                             (with-environs (merge (zipmap pids (repeat self)) {(pid "far") chat (pid "near") chat})
                               #((:elsewhere container/driver) call self pids)))]
               (launch/call! ["sh" "-c" (str (bg own-group "far") (bg "" "near") (bg own-group "own-far") (bg "" "own-near") "wait")]
                             {:timeout-ms 1000}))]
    (try
      (is (= {:timed-out true} r))
      (is (every? ended-soon? [(pid "own-far") (pid "own-near")]) "the call's own go")
      (is (every? alive? [(pid "far") (pid "near")]) "the chat's live")
      (finally (doseq [n ["far" "near"]] (some-> (java.lang.ProcessHandle/of (pid n)) (.orElse nil) .destroyForcibly))))))

(deftest a-process-that-outlives-its-starter-in-the-operator-enclosure-has-an-id-of-its-own
  (let [self (container/self-id)
        op   {:id self :driver :container :class :operator :owner {:kind :operator :id "c"} :caps {} :capabilities {}}
        run  (fn [ends]
               (let [f (str *root* "/marker-" (name ends))
                     s (binding [launch/*recorder* committed]
                         (launch/start-owned! op ["sh" "-c" (str "echo $NIDO_ENCLOSURE > " f ".t && mv " f ".t " f "; sleep 1")]
                                              {:in :kept :out :kept :err :kept} ends))]
                 (loop [n 0] (when (and (not (fs/exists? f)) (< n 200)) (Thread/sleep 50) (recur (inc n))))
                 [(:enclosure s) (str/trim (slurp f))]))
        [a a-carried] (run :enclosure) [b b-carried] (run :caller)]
    (is (= a a-carried)) (is (= b b-carried self) "one that ends with its caller is in its caller's")
    (is (not= self a))
    (is (= :operator (enclosure/class-of a)) "still the operator's")
    (with-environs {1 self 2 a}
      #(is (= {:elsewhere [2]} ((:elsewhere container/driver) nil self [1 2])) "so a call's deadline above it leaves it"))
    (let [job (assoc op :class :job :id "nido-ctr-aaaaaaaaaaaaaaaa")]
      (is (= job (enclosure/past-itself job))))))

(deftest nothing-starts-unless-the-recorder-commits
  (testing "no recorder bound"
    (binding [launch/*recorder* nil]
      (is (= :unrecorded (:refused (launch/start-attempt! {:id "j" :attempt 1 :argv ["true"]} (job-enclosure "j")))))
      (is (= :unreachable (:refused (launch/start-owned! (job-enclosure "j") ["true"]
                                                         {:in :kept :out :kept :err :kept} :enclosure))))))
  (testing "the core refused"
    (binding [launch/*recorder* {:attempt (fn [_] {:recorded :refused :reason :owner-gone})
                                 :owner   (fn [_] {:recorded :refused :reason :owner-gone})}]
      (is (= :unrecorded (:refused (launch/start-attempt! {:id "j" :attempt 1 :argv ["true"]} (job-enclosure "j")))))
      (is (= :unowned (:refused (launch/start-owned! (job-enclosure "j") ["true"]
                                                     {:in :kept :out :kept :err :kept} :enclosure)))))))

(deftest an-attempt-ends-in-one-outcome-and-keeps-its-record
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j1" :attempt 1
                                    :argv ["sh" "-c" "echo out; echo boom >&2; exit 3"]}
                                   (job-enclosure "j1"))]
      (is (:started s))
      (is (= {:ended :exited :exit 3} (launch/await-outcome! s)))
      (let [r (launch/kept-record "j1" 1)]
        (is (= "boom\n" (:stderr r)))
        (is (int? (:started-ms r)))
        (is (int? (:last-write-ms r)))
        (is (= [] (:unreadable r)))))))

(deftest only-an-old-finished-attempt-of-the-type-loses-its-output
  (let [now  (System/currentTimeMillis)
        day  (* 24 60 60 1000)
        keep! (fn [job age exit]
                (let [dir (io/file *root* "launch" "jobs" (java.net.URLEncoder/encode job "UTF-8") "attempt-1")
                      at  (- now age)]
                  (.mkdirs dir)
                  (doseq [[f s] (cond-> {"out" "report" "err" "why"} exit (assoc "exit" exit))]
                    (spit (io/file dir f) s)
                    (.setLastModified (io/file dir f) at))))
        old    "operator:clutch/fukan-check-0a1b2c3d"
        fresh  "nido/ws-1/fukan-check-0a1b2c3e"
        going  "nido/ws-1/fukan-check-0a1b2c3f"
        agent  "nido/ws-1/agent-run-0a1b2c3d"
        named  "nido/fukan-check-0a1b2c3d/agent-run-0a1b2c3d"
        out    #(:stdout (launch/kept-record % 1))]
    (is (= {:files 0 :bytes 0} (launch/expire-outputs! "fukan-check" day now)) "no job has run yet")
    (keep! old (* 2 day) "0")
    (keep! fresh 1000 "0")
    (keep! going (* 2 day) nil)
    (keep! agent (* 2 day) "0")
    (keep! named (* 2 day) "0")
    (is (= {:files 1 :bytes 6} (launch/expire-outputs! "fukan-check" day now)))
    (is (nil? (out old)))
    (is (= "why" (:stderr (launch/kept-record old 1))) "the rest of its record stays")
    (is (= {:exit 0} (launch/exit-of (str "attempt:1:" old))))
    (doseq [j [fresh going agent named]] (is (= "report" (out j)) j))
    (is (= {:files 0 :bytes 0} (launch/expire-outputs! "fukan-check" day now)) "and goes once")))

(deftest a-program-the-host-cannot-run-exits-127-with-why
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j" :attempt 1 :argv ["nido-no-such-program"]} (job-enclosure "j"))]
      (is (= {:ended :exited :exit 127} (launch/await-outcome! s)))
      (is (str/includes? (:stderr (launch/kept-record "j" 1)) "nido-no-such-program")))))

(deftest a-clock-that-runs-out-ends-the-attempt-and-its-enclosure-empties
  (binding [launch/*recorder* committed]
    (let [enc (job-enclosure "j2")
          s   (launch/start-attempt! {:id "j2" :attempt 1 :argv ["sleep" "30"]
                                      :timeouts {:budget 60000 :start-to-close 1000}}
                                     enc)]
      (is (seq (:members (await-members (:id enc) #(seq (:members %))))) "the Attempt is a member")
      (is (= {:ended :clock :clock :start-to-close} (launch/await-outcome! s)))
      (is (= {:members []} (await-members (:id enc) #(empty? (:members %))))))))

(defn- await-dead? [^java.lang.ProcessHandle h]
  (let [until (+ (System/currentTimeMillis) 5000)]
    (loop []
      (cond (or (nil? h) (not (.isAlive h))) true
            (> (System/currentTimeMillis) until) false
            :else (do (Thread/sleep 100) (recur))))))

(deftest a-clock-ends-a-member-whose-parent-already-exited
  (binding [launch/*recorder* committed]
    (let [marker (str *root* "/child-pid")
          enc    (job-enclosure "orphan")
          s      (launch/start-attempt! {:id "orphan" :attempt 1
                                         :argv ["sh" "-c" (str "(sleep 60 & echo $! > " marker "); sleep 60")]
                                         :timeouts {:budget 60000 :start-to-close 2500}}
                                        enc)
          out    (launch/await-outcome! s)
          child  (.orElse (java.lang.ProcessHandle/of (parse-long (str/trim (slurp marker)))) nil)]
      (try
        (is (= {:ended :clock :clock :start-to-close} out))
        (is (await-dead? child) "the child no process tree names went with the Attempt")
        (is (= {:members []} (enclosure/members launch/call! (:id enc))))
        (finally (some-> ^java.lang.ProcessHandle child .destroyForcibly))))))

(deftest what-was-refused-after-an-attempt-s-end-is-none-of-its-own
  ;; [a-refused-run-is-resource-exhausted]: one that ended before it was taken back
  (binding [launch/*recorder* committed]
    (let [refusals (atom 5)
          run (fn [id before-await]
                (with-redefs [launch/cgroup-pid-refusals (fn [] @refusals)]
                  (let [s (launch/start-attempt! {:id id :attempt 1 :argv ["sh" "-c" "exit 3"]
                                                  :timeouts {:budget 60000 :start-to-close 60000}}
                                                 (job-enclosure id))]
                    (before-await id)
                    (is (= {:ended :exited :exit 3} (launch/await-outcome! s)))
                    (:forks-refused (launch/kept-record id 1)))))]
      (is (= 2 (run "watched" (fn [_] (swap! refusals + 2)))) "the one that started it counts to its end")
      (is (nil? (run "taken-back"
                     (fn [id]
                       (.waitFor ^Process (get @@#'launch/live-attempts [id 1]))
                       (swap! @#'launch/live-attempts dissoc [id 1])
                       (swap! refusals + 2))))))))

(deftest an-attempt-s-end-is-asked-again-until-its-driver-confirms-it
  (let [real enclosure/end!, tries (atom 0), enc (job-enclosure "again")]
    (with-redefs [enclosure/end! (fn [call id]
                                   (if (and (= (:id enc) id) (< (swap! tries inc) 3))
                                     {:ended false :why "ps did not answer within its deadline"}
                                     (real call id)))]
      (binding [launch/*recorder* committed]
        (let [s (launch/start-attempt! {:id "again" :attempt 1 :argv ["sleep" "30"]
                                        :timeouts {:budget 60000 :start-to-close 1000}}
                                       enc)]
          (is (= {:ended :clock :clock :start-to-close} (launch/await-outcome! s)))
          (is (= 3 @tries)))))))

(deftest a-member-nothing-named-in-time-still-goes-with-its-attempt
  ;; No reading of the members is answered through the grace; the wrapper is what names the orphan.
  (with-redefs [enclosure/members (fn [_ _] {:unavailable true :why "ps did not answer"})]
    (binding [launch/*recorder*      committed
              launch/*kill-grace-ms* 1000]
      (let [marker (str *root* "/unnamed-pid")
            s      (launch/start-attempt! {:id "unnamed" :attempt 1
                                           :argv ["sh" "-c" (str "(sleep 60 & echo $! > " marker "); sleep 60")]
                                           :timeouts {:budget 60000 :start-to-close 1500}}
                                          (job-enclosure "unnamed"))
            out    (launch/await-outcome! s)
            child  (.orElse (java.lang.ProcessHandle/of (parse-long (str/trim (slurp marker)))) nil)]
        (try
          (is (= {:ended :clock :clock :start-to-close} out))
          (is (await-dead? child) "its driver ended the orphan")
          (finally (some-> ^java.lang.ProcessHandle child .destroyForcibly)))))))

(deftest the-harness-driver-ends-a-member-its-tagged-parent-no-longer-names
  ;; The tagged wrapper goes at the SIGTERM; the untagged member of its group ignores it.
  (let [id     "nido-enc-job-0123456789abcdef"
        alive  (atom #{41 42})
        killed (atom [])
        row    {41 (str "41 1 41 100 0.0 python3 w.py NIDO_ENCLOSURE=" id), 42 "42 1 41 100 0.0 sleep 60"}
        call   (fn [[cmd sig & pids] _]
                 (if (= "ps" cmd)
                   {:exit 0 :out (str/join "\n" (map row (sort @alive)))}
                   (do (swap! killed conj [sig (vec pids)])
                       (swap! alive #(if (= "-KILL" sig) (reduce disj % (map parse-long pids)) (disj % 41)))
                       {:exit 0 :out ""})))]
    (is (= {:ended true} ((:end! harness/driver) call id)))
    (is (= [["-TERM" ["41" "42"]] ["-KILL" ["42"]]] @killed))
    (is (= #{} @alive))))

(defn- process-table
  "A process table the harness's driver reads and signals through `:call`. `rows` is pid → [ppid pgid
   tag], on pids no host process has; `on-signal`, given the table, the signal and its pids, answers
   the table after it, or nil where kill could not be started."
  [rows on-signal]
  (let [table (atom rows), sent (atom [])]
    {:table table
     :sent  sent
     :call  (fn [[cmd sig & pids] _]
              (if (= "ps" cmd)
                {:exit 0 :out (str/join "\n" (for [[pid [ppid pgid tag]] (sort @table)]
                                               (str pid " " ppid " " pgid " 100 0.0 prog"
                                                    (when tag (str " NIDO_ENCLOSURE=" tag)))))}
                (let [pids (mapv parse-long pids)]
                  (swap! sent conj [sig pids])
                  (if-let [t (on-signal @table sig pids)]
                    (do (reset! table t) {:exit 0 :out ""})
                    {:not-started true :message "no process to spare"}))))}))

(deftest the-harness-driver-signals-no-member-that-became-another-enclosure-s
  ;; At the SIGTERM the tagged parent goes and 72 stays; 73 takes another Enclosure's tag
  ;; in a group of its own, and 74 a
  ;; process group of its own.
  (let [id    "nido-enc-job-2123456789abcdef"
        other "nido-enc-job-3123456789abcdef"
        end!  (:end! harness/driver)
        {:keys [table sent call]}
        (process-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil]
                      9000073 [9000071 9000071 nil], 9000074 [9000071 9000071 nil]}
                     (fn [t sig pids]
                       (if (= "-TERM" sig)
                         {9000072 [1 9000071 nil], 9000073 [1 9000073 other], 9000074 [1 9000074 nil]}
                         (apply dissoc t pids))))]
    (is (= {:ended true} (end! call id)))
    (is (= [["-TERM" [9000071 9000072 9000073 9000074]] ["-KILL" [9000072]]] @sent))
    (is (= #{9000073 9000074} (set (keys @table))))))

(deftest the-harness-driver-drops-a-member-seen-in-another-enclosure-though-ps-then-fails
  ;; One reading after the SIGTERM shows 9000073 in another Enclosure; ps then answers nothing more
  ;; until the SIGKILL, which goes to what that reading left.
  (let [id    "nido-enc-job-4123456789abcdef"
        other "nido-enc-job-5123456789abcdef"
        end!  (:end! harness/driver)
        {:keys [table sent call]}
        (process-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil], 9000073 [9000071 9000071 nil]}
                     (fn [t sig pids]
                       (if (= "-TERM" sig)
                         {9000072 [1 9000071 nil], 9000073 [1 9000073 other]}
                         (apply dissoc t pids))))
        after-term (atom 0)
        flaky      (fn [[cmd :as argv] opts]
                     (if (and (= "ps" cmd) (= ["-TERM"] (map first @sent)) (< 1 (swap! after-term inc)))
                       {:timed-out true}
                       (call argv opts)))]
    (is (= {:ended true} (end! flaky id)))
    (is (< 1 @after-term) "ps failed after its one answer")
    (is (= [["-TERM" [9000071 9000072 9000073]] ["-KILL" [9000072]]] @sent))
    (is (= #{9000073} (set (keys @table))))))

(deftest the-harness-driver-signals-no-helper-of-the-enclosure-a-member-became
  ;; The tagged parent goes at the SIGTERM and 9000072 takes another Enclosure's tag: the untagged
  ;; helper in its process group is that one's too.
  (let [id    "nido-enc-job-6123456789abcdef"
        other "nido-enc-job-7123456789abcdef"
        end!  (:end! harness/driver)
        {:keys [table sent call]}
        (process-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil], 9000073 [9000071 9000071 nil]}
                     (fn [t sig pids]
                       (if (= "-TERM" sig)
                         {9000072 [1 9000071 other], 9000073 [1 9000071 nil]}
                         (apply dissoc t pids))))]
    (is (= {:ended true} (end! call id)))
    (is (= [["-TERM" [9000071 9000072 9000073]]] @sent))
    (is (= #{9000072 9000073} (set (keys @table))))))

(deftest the-harness-driver-signals-no-descendant-of-a-member-that-became-another-enclosure-s
  ;; The tagged parent goes at the SIGTERM and 9000072 takes another Enclosure's tag in a group of
  ;; its own: its untagged child and grandchild, still in the group they were found in, are that
  ;; one's by the parent chain. 9000075, in that same group under nobody, is still this one's.
  (let [id    "nido-enc-job-8123456789abcdef"
        other "nido-enc-job-9123456789abcdef"
        end!  (:end! harness/driver)
        {:keys [table sent call]}
        (process-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil], 9000073 [9000072 9000071 nil]
                      9000074 [9000073 9000071 nil], 9000075 [9000071 9000071 nil]}
                     (fn [t sig pids]
                       (if (= "-TERM" sig)
                         {9000072 [1 9000072 other], 9000073 [9000072 9000071 nil]
                          9000074 [9000073 9000071 nil], 9000075 [1 9000071 nil]}
                         (apply dissoc t pids))))]
    (is (= {:ended true} (end! call id)))
    (is (= [["-TERM" [9000071 9000072 9000073 9000074 9000075]] ["-KILL" [9000075]]] @sent))
    (is (= #{9000072 9000073 9000074} (set (keys @table))))))

(deftest the-harness-driver-ends-what-a-member-nothing-names-started-since
  ;; The tagged parent goes at the SIGTERM; 9000072 stays and starts 9000073, in a group of its own.
  (let [id   "nido-enc-job-a123456789abcdef"
        end! (:end! harness/driver)
        {:keys [table sent call]}
        (process-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil]}
                     (fn [t sig pids]
                       (if (= "-TERM" sig)
                         {9000072 [1 9000071 nil], 9000073 [9000072 9000073 nil]}
                         (apply dissoc t pids))))]
    (is (= {:ended true} (end! call id)))
    (is (= [["-TERM" [9000071 9000072]] ["-KILL" [9000072 9000073]]] @sent))
    (is (= {} @table))))

(deftest the-harness-driver-asked-again-still-ends-a-member-nothing-names
  ;; The tagged parent goes at the SIGTERM and kill cannot be started for the SIGKILL: the end is not
  ;; confirmed, and the next one still finds the untagged member, though its first reading fails.
  (let [id    "nido-enc-job-b123456789abcdef"
        end!  (:end! harness/driver)
        kills (atom 0)
        {:keys [table sent call]}
        (process-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil]}
                     (fn [t sig pids]
                       (cond (= "-TERM" sig)          {9000072 [1 9000071 nil]}
                             (= 1 (swap! kills inc)) nil
                             :else                    (apply dissoc t pids))))]
    (is (false? (:ended (end! call id))))
    (is (= #{9000072} (set (keys @table))))
    (is (false? (:ended (end! (fn [_ _] {:timed-out true}) id))) "a reading ps did not answer")
    (is (= {:ended true} (end! call id)))
    (is (= [["-TERM" [9000071 9000072]] ["-KILL" [9000072]] ["-TERM" [9000072]] ["-KILL" [9000072]]]
           @sent))
    (is (= {} @table))))

(deftest the-harness-driver-still-names-what-is-left-of-another-enclosure-being-ended
  ;; The tagged parent goes at the SIGTERM; its untagged member 9000072 stays, with 9000073 beneath
  ;; it in a group of its own. 9000074 is in no Enclosure, 9000081 in the asking call's.
  (let [id   "nido-enc-job-c123456789abcdef"
        home "nido-enc-job-d123456789abcdef"
        {:keys [end! elsewhere]} @(requiring-resolve 'nido.test.enclosure-driver/driver)
        pids [9000072 9000073 9000074 9000081]
        during (atom nil)
        {:keys [table call]}
        (macos-table {9000071 [1 9000071 id], 9000072 [9000071 9000071 nil], 9000073 [9000072 9000073 nil]
                      9000074 [1 9000074 nil], 9000081 [1 9000081 home]}
                     (fn [t sig pids]
                       (if (= "-TERM" sig)
                         (-> t (dissoc 9000071) (assoc 9000072 [1 9000071 nil]))
                         (apply dissoc t pids))))
        asking (fn [[cmd sig :as argv] opts]
                 (when (and (= "kill" cmd) (= "-KILL" sig))
                   (reset! during {:in-one  (elsewhere call home pids)
                                   :in-none (elsewhere call {:pid 9000074 :marker nil} pids)
                                   :in-it   (elsewhere call id pids)}))
                 (call argv opts))]
    (is (= {:ended true} (end! asking id)))
    (is (= {:in-one  {:elsewhere [9000072 9000073]}
            :in-none {:elsewhere [9000072 9000073 9000081]}
            :in-it   {:elsewhere [9000081]}}
           @during))
    (is (= #{9000074 9000081} (set (keys @table))))
    (swap! table assoc 9000072 [1 9000071 nil])
    (is (= {:elsewhere []} (elsewhere call home [9000072])) "nothing is remembered of one that has ended")))

(deftest a-member-first-read-that-is-no-member-at-the-kill-is-not-killed
  ;; A driver whose membership is exact names the child at first and, once the grace is past, not:
  ;; it is another Enclosure's by then. Every other Enclosure keeps its own driver: another thread
  ;; of the suite may be reading or ending one meanwhile.
  (let [id      "nido-ctr-session-first-read-only"
        members enclosure/members
        end!    enclosure/end!
        child   (.start (ProcessBuilder. ^java.util.List ["sh" "-c" "trap '' TERM; while :; do sleep 1; done"]))
        reads   (atom 0)
        wrapper (.start (ProcessBuilder. ^java.util.List ["sleep" "60"]))
        dir     (doto (java.io.File. (str *root*) "exact") .mkdirs)]
    (try
      (Thread/sleep 300) ; the child's trap is set
      (spit (java.io.File. dir "pid") (str (.pid wrapper)))
      (spit (java.io.File. dir "spec.edn")
            (pr-str {:enclosure {:id id :driver :container :class :session :capabilities {:membership :exact}}}))
      (with-redefs [enclosure/members (fn [call i]
                                        (if (= id i)
                                          {:members (if (= 1 (swap! reads inc)) [(.pid child)] [])}
                                          (members call i)))
                    enclosure/end!    (fn [call i] (if (= id i) {:ended true} (end! call i)))]
        (binding [launch/*kill-grace-ms* 500]
          (#'launch/end-attempt! ["exact" 1] dir)))
      (is (= 2 @reads))
      (is (not (.isAlive wrapper)))
      (is (.isAlive child))
      (finally (.destroyForcibly child) (.destroyForcibly wrapper)))))

(deftest an-attempt-in-this-process-s-own-container-ends-alone
  ;; an :operator Enclosure is, in the runtime, the container this process runs in: the person's
  ;; shells are members of it, and no part of the Attempt
  (let [child   (.start (ProcessBuilder. ^java.util.List ["sleep" "60"]))
        wrapper (.start (ProcessBuilder. ^java.util.List ["sh" "-c" "sleep 60 & wait"]))
        ended   (atom [])
        dir     (doto (java.io.File. (str *root*) "operator") .mkdirs)]
    (try
      (Thread/sleep 300)
      (let [own (first (iterator-seq (.iterator (.descendants (.toHandle wrapper)))))]
        (spit (java.io.File. dir "pid") (str (.pid wrapper)))
        (spit (java.io.File. dir "spec.edn")
              (pr-str {:enclosure {:id "nido-ctr-op" :driver :container :class :operator :capabilities {:membership :exact}}}))
        (with-redefs [enclosure/members (fn [_ _] {:members [(.pid child)]})
                      enclosure/end!    (fn [_ i] (swap! ended conj i) {:ended true})]
          (binding [launch/*kill-grace-ms* 500]
            (#'launch/end-attempt! ["operator" 1] dir)))
        (is (not (.isAlive wrapper)))
        (is (some? own))
        (is (not (.isAlive ^java.lang.ProcessHandle own)) "what the Attempt started goes with it")
        (is (.isAlive child) "a person's shell in the same container stays")
        (is (empty? @ended)))
      (finally (.destroyForcibly child) (.destroyForcibly wrapper)))))

(deftest an-interrupt-while-an-attempt-is-ended-does-not-cut-its-end-short
  ;; The driver confirms nothing until the bounded grace is past, so the background retry must.
  (let [real enclosure/end!, tries (atom 0), confirm? (atom false), confirmed (promise)
        enc  (job-enclosure "twice")]
    (with-redefs [enclosure/end! (fn [call id]
                                   (if (not= (:id enc) id)
                                     (real call id)
                                     (do (swap! tries inc)
                                         (if @confirm?
                                           (let [r (real call id)]
                                             (when (:ended r) (deliver confirmed true))
                                             r)
                                           {:ended false :why "not yet"}))))]
      (binding [launch/*recorder* committed
                launch/*kill-grace-ms* 1500]
        (let [s       (launch/start-attempt! {:id "twice" :attempt 1 :argv ["sleep" "30"]
                                              :timeouts {:budget 60000}}
                                             enc)
              outcome (promise)
              waiter  (Thread. ^Runnable (bound-fn []
                                           (deliver outcome
                                                    (try [(launch/await-outcome! s)
                                                          (.isInterrupted (Thread/currentThread))]
                                                         (catch Throwable t t)))))]
          (.start waiter)
          (Thread/sleep 500)
          (.interrupt waiter)
          (let [until (+ (System/currentTimeMillis) 20000)]
            (while (and (zero? @tries) (< (System/currentTimeMillis) until)) (Thread/sleep 20)))
          (.interrupt waiter)
          (is (= [{:ended :on-request} true] (deref outcome 30000 :none))
              "its Outcome is answered, the interrupt kept")
          (reset! confirm? true)
          (is (true? (deref confirmed 20000 :never)) "its driver is still asked until it confirms"))))))

(deftest a-container-s-member-pids-are-never-signalled-on-the-host
  ;; The runtime answers the container's pids; here one that also names a live process of ours.
  (let [bystander (.start (ProcessBuilder. ^java.util.List ["sleep" "60"]))
        ended     (atom [])
        enc       (enclosure/make {:kind :job :id "ctr"} :job {:driver :container})
        ;; Every other Enclosure keeps its own driver.
        own       (fn [real f] (fn [call id] (if (= (:id enc) id) (f id) (real call id))))]
    (try
      (with-redefs [enclosure/wrap    (fn [_ _ _] {:argv ["true"] :env {} :detached true})
                    enclosure/members (own enclosure/members (fn [_] {:members [(.pid bystander)]}))
                    enclosure/sample  (own enclosure/sample (fn [_] {:usage {}}))
                    enclosure/end!    (own enclosure/end! (fn [id] (swap! ended conj id) {:ended true}))]
        (binding [launch/*recorder* committed]
          (let [s (launch/start-attempt! {:id "ctr" :attempt 1 :argv ["sleep" "30"]
                                          :timeouts {:budget 60000 :start-to-close 1000}}
                                         enc)]
            (is (= {:ended :clock :clock :start-to-close} (launch/await-outcome! s)))
            (is (not (.waitFor bystander 500 java.util.concurrent.TimeUnit/MILLISECONDS))
                "a host process sharing a member's number is left alone")
            (is (= [(:id enc)] @ended) "its driver ends the container"))))
      (finally (.destroyForcibly bystander)))))

(deftest a-heartbeat-ends-a-silent-attempt
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j3" :attempt 1 :argv ["sleep" "30"]
                                    :timeouts {:budget 60000 :heartbeat 800}}
                                   (job-enclosure "j3"))]
      (is (= {:ended :clock :clock :heartbeat} (launch/await-outcome! s))))))

(deftest an-attempt-whose-wrapper-has-kept-no-pid-yet-reads-running
  ;; The wrapper keeps its pid once its interpreter is up; until then the start was answered and
  ;; nothing of it is gone. Stood in for by a process that never keeps one.
  (binding [launch/*recorder* committed]
    (let [spawned (atom nil)]
      (with-redefs-fn {#'launch/spawn! (fn [& _] (reset! spawned (.start (ProcessBuilder. ["sleep" "30"]))))}
        #(launch/start-attempt! {:id "slow" :attempt 1 :argv ["true"]} (job-enclosure "slow")))
      (let [^Process p @spawned
            dir (io/file *root* "launch" "jobs" "slow" "attempt-1")]
        (try
          (is (not (.exists (io/file dir "pid"))))
          (is (= {:running true} (launch/exit-of (str dir))))
          (finally (.destroyForcibly p) (.waitFor p)))
        (is (= {:unrecorded true} (launch/exit-of (str dir))) "gone before it kept anything")))))

(deftest an-owned-process-speaks-over-its-pipes
  (binding [launch/*recorder* committed]
    (let [enc (enclosure/make {:kind :operator :id "c"} :operator {})
          s   (launch/start-owned! enc ["sh" "-c" "read x; echo got $x"]
                                   {:in :pipe :out :pipe :err :kept} :caller)]
      (is (:started s))
      (with-open [w (io/writer (:in s))] (.write w "hello\n"))
      (is (= "got hello\n" (slurp (:out s))))
      (let [kept (str (:enclosure s) "/" (:pid s))
            until (+ (System/currentTimeMillis) 5000)]
        (loop [] (when (and (:running (launch/exit-of kept)) (< (System/currentTimeMillis) until))
                   (Thread/sleep 50) (recur)))
        (is (= {:exit 0} (launch/exit-of kept)))))))

(deftest a-tethered-process-starts-with-no-recorder
  (binding [launch/*recorder* nil]
    (let [s (launch/start-tethered! ["echo" "here"] {:in :kept :out :pipe :err :kept})]
      (is (:started s))
      (is (= "here\n" (slurp (:out s)))))))

(deftest outside-the-runtime-no-enclosure-is-made-without-a-harness-s-driver
  (with-redefs-fn {#'enclosure/host-registered (constantly nil)
                   #'nido.platform.enclosure.container/runtime? (constantly false)}
    (fn []
      (let [e (try (enclosure/make {:kind :job :id "x"} :job {}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= :outside-runtime (:reason (ex-data e))))
        (is (str/includes? (ex-message e) "bb nido:runtime:up"))))))

(deftest a-bounded-call-s-deadline-covers-draining-its-output
  (let [t0 (System/currentTimeMillis)
        r  (launch/call! ["sh" "-c" "sleep 30 & echo started"] {:timeout-ms 1500})]
    (is (:timed-out r) "a descendant left holding its output keeps it past its deadline: timed out")
    (is (< (- (System/currentTimeMillis) t0) 10000) "answered at its deadline, not when the descendant ends")))

(defn- end-tree!
  "End the process `pid` names and everything under it."
  [pid]
  (some-> (java.lang.ProcessHandle/of pid) (.orElse nil)
          (as-> h (do (run! #(.destroyForcibly ^java.lang.ProcessHandle %) (iterator-seq (.iterator (.descendants h))))
                      (.destroyForcibly h)))))

(defn- read-late
  "`opts` with every reader of the call's output started only once its program has exited, a moment on:
   what a busy machine does to a program that exits at once."
  [opts]
  (assoc opts :on-start (fn [^java.lang.ProcessHandle h] (.get (.onExit h)) (Thread/sleep 200))))

(deftest a-call-reads-its-output-however-late-it-starts-to
  (testing "what the program wrote, and what it left running writes after it"
    (is (= {:exit 3 :out "now\nlater\n" :err "bad\nworse\n"}
           (launch/call! ["sh" "-c" "echo now; echo bad >&2; (sleep 1; echo later; echo worse >&2) & exit 3"]
                         (read-late {:timeout-ms 20000}))))
    (is (= {:exit 0 :out "now\nbad\nlater\n" :err ""}
           (launch/call! ["sh" "-c" "echo now; echo bad >&2; (sleep 1; echo later) &"] (read-late {:timeout-ms 20000 :err :out}))))
    (let [lines (atom [])]
      (is (= 0 (:exit (launch/call! ["sh" "-c" "echo now; (sleep 1; echo later) &"]
                                    (read-late {:timeout-ms 20000 :on-line #(do (swap! lines conj %) nil)})))))
      (is (= ["now" "later"] @lines))))
  (testing "one it left holding its output holds the call to its deadline, and is ended there"
    (doseq [[opts cmd] [[{} "sleep 30 &"] [{} "sleep 30 >/dev/null &"] [{:err :out} "sleep 30 &"]
                        [{:on-line (constantly nil)} "sleep 30 &"] [{:in :inherit} "sleep 30 &"]
                        [{:out-file (str *root* "/late.out")} "sleep 30 &"]]
            :let [marker (str *root* "/late-pid")]]
      (is (= {:timed-out true} (launch/call! ["sh" "-c" (str cmd " echo $! > " marker)] (read-late (assoc opts :timeout-ms 700))))
          (pr-str opts cmd))
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of (parse-long (str/trim (slurp marker)))) (.orElse nil) .isAlive))))))

(deftest a-line-that-stops-a-call-ends-what-it-started
  (let [t0 (System/currentTimeMillis)
        r  (launch/call! ["sh" "-c" "sleep 30 & echo one; echo two; wait"] {:timeout-ms 20000 :on-line {"one" :stop}})]
    (is (int? (:exit r)))
    (is (< (- (System/currentTimeMillis) t0) 15000)))
  (testing "a program that exited meanwhile too, whatever output what it started holds"
    (doseq [held ["" " >/dev/null 2>&1"]]
      (let [marker (str *root* "/stopped-pid")
            t0     (System/currentTimeMillis)
            r      (launch/call! ["sh" "-c" (str "sleep 30" held " & echo $! > " marker "; echo one")]
                                 (read-late {:timeout-ms 20000 :on-line {"one" :stop}}))
            pid    (parse-long (str/trim (slurp marker)))]
        (try
          (is (= 0 (:exit r)) held)
          (is (< (- (System/currentTimeMillis) t0) 15000) held)
          (Thread/sleep 300)
          (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)) (str "it is ended" held))
          (finally (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .destroyForcibly)))))))

(deftest a-call-writes-and-reads-more-than-a-pipe-holds
  (let [in (apply str (repeat 40000 "0123456789"))]
    (is (= {:exit 0 :out in :err in} (launch/call! ["sh" "-c" "tee /dev/stderr"] {:timeout-ms 60000 :in in})))))

(deftest calls-made-side-by-side-each-read-to-their-own-end
  ;; A writing end that reached a sibling started at the same moment would hold the short call open
  ;; for as long as that sibling runs.
  (let [go    (promise)
        long  (doall (for [_ (range 12)] (future @go (launch/call! ["sleep" "20"] {:timeout-ms 15000}))))
        short (doall (for [i (range 36)] (future @go (launch/call! ["sh" "-c" (str "echo " i "; echo e" i " >&2")] {:timeout-ms 12000}))))]
    (deliver go true)
    (is (= (for [i (range 36)] {:exit 0 :out (str i "\n") :err (str "e" i "\n")}) (map deref short)))
    (is (not-any? realized? long) "while its siblings still ran")
    (is (every? :timed-out (map deref long)))))

(defn- open-files
  "How many files this process holds open, once that is `n` or fewer or ten seconds have passed."
  [n]
  (let [until (+ (System/currentTimeMillis) 10000)]
    (loop []
      (let [c (count (.list (io/file "/dev/fd")))]
        (if (or (<= c n) (> (System/currentTimeMillis) until)) c (do (Thread/sleep 50) (recur)))))))

(deftest a-call-leaves-no-file-open-however-it-ends
  (let [start  #(launch/call! ["sh" "-c" %1] (merge {:timeout-ms 20000} %2))
        ends   {"its end"            #(start "echo a; echo b >&2" {})
                "its end, fed"       #(start "cat" {:in "x"})
                "its deadline"       #(start "sleep 30 & echo a" {:timeout-ms 200})
                "a line that stops"  #(start "echo a; sleep 30" {:on-line (constantly :stop)})
                "no such program"    #(launch/call! ["no-such-program-of-nido"] {:timeout-ms 1000})
                "no such directory"  #(start "echo a" {:dir "/no/such/directory"})
                "an interrupt"       #(let [started (promise)
                                            f (future (start "echo a; exec sleep 3" {:on-start (fn [h] (deliver started h))}))]
                                        @started
                                        (Thread/sleep 100)
                                        (future-cancel f))}]
    (doseq [end (vals ends)] (end))
    (doseq [[how end] ends
            :let [before (do (Thread/sleep 500) (count (.list (io/file "/dev/fd"))))]]
      (dotimes [_ 6] (end))
      (is (<= (open-files before) before) how))
    (let [{:keys [dir unused]} @@#'launch/!pipes]
      (is (= (set unused) (set (.listFiles ^java.io.File dir))) "nor the name of a pipe a call took"))))

(defn- with-no-pipes-yet
  "Run `f` as a process that has made no pipe, with `tmp` its directory of temporary files."
  [tmp f]
  (let [pipes @#'launch/!pipes was @pipes prop (System/getProperty "java.io.tmpdir")]
    (try
      ;; its shutdown hook is this process's one
      (reset! pipes {:dir (io/file *root* "gone") :unused () :next 4 :hooked? true})
      (System/setProperty "java.io.tmpdir" (str tmp))
      (f)
      (finally (System/setProperty "java.io.tmpdir" prop)
               (some-> (:dir @pipes) (#'launch/delete-pipes!))
               (reset! pipes was)))))

(defn- said
  "What `f` answers, with the lines it had printed to stderr of a pipe that was not to be had."
  [f]
  (let [err (java.io.StringWriter.)
        r   (binding [*err* err] (f))]
    [r (filterv #(str/includes? % "no pipe of its own") (str/split-lines (str err)))]))

(deftest a-call-that-can-have-no-pipe-of-its-own-runs-all-the-same-and-that-is-said-once
  (let [locked   (doto (io/file *root* "locked") .mkdirs (fs/set-posix-file-permissions "r-x------"))
        call     #(launch/call! ["sh" "-c" "echo out; echo err >&2; exit 3"] {:timeout-ms 20000})
        answered {:exit 3 :out "out\n" :err "err\n"}
        no-pipes (fn [how]
                   (let [[rs lines] (said #(vec (repeatedly 3 call)))]
                     (is (= [answered answered answered] rs) how)
                     (is (= 1 (count lines)) (str how ": " lines)))
                   (is (= [{:timed-out true} []]
                          (said #(launch/call! ["sleep" "30"] {:timeout-ms 200}))) (str how ", at its deadline"))
                   (let [lines (atom [])]
                     (is (= [0 []] (said #(:exit (launch/call! ["sh" "-c" "echo a; echo b"]
                                                               {:timeout-ms 20000 :err :out :on-line (fn [l] (swap! lines conj l) nil)})))))
                     (is (= ["a" "b"] @lines) how)))]
    (with-no-pipes-yet locked
      (fn []
        (no-pipes "its directory of temporary files not writable")
        (System/setProperty "java.io.tmpdir" *root*)
        (is (= [answered []] (said call)))
        (is (= "gone" (.getName ^java.io.File (:dir @@#'launch/!pipes))) "none is tried again at once")
        (with-redefs [launch/pipes-retry-ms 0] (is (= [answered []] (said call)) "but a while on one is made"))
        (let [^java.io.File dir (:dir @@#'launch/!pipes)]
          (is (seq (.listFiles dir)) "is what a call reads through")
          (fs/set-posix-file-permissions dir "r-x------")
          (swap! @#'launch/!pipes assoc :unused ())
          (no-pipes "its directory of pipes not writable, after they had been to be had")
          (fs/set-posix-file-permissions dir "rwx------"))))
    (with-no-pipes-yet (io/file *root* "no-such") #(no-pipes "its directory of temporary files gone"))
    (with-no-pipes-yet *root*
      #(with-redefs [launch/mkfifo "nido-no-such-mkfifo"] (no-pipes "no mkfifo")))))

(deftest however-often-its-directory-cannot-be-made-a-process-is-to-delete-its-pipes-once
  (with-no-pipes-yet (io/file *root* "no-such")
    (fn []
      (let [hooks (atom 0) call #(:exit (launch/call! ["true"] {:timeout-ms 20000}))]
        (reset! @#'launch/!pipes {:dir nil :unused () :next 4})
        (with-redefs [launch/at-exit! (fn [_] (swap! hooks inc)) launch/pipes-retry-ms 0]
          (is (= [0 0 0] (first (said #(vec (repeatedly 3 call))))))
          (is (= 1 @hooks) "tried three times, none made")
          (System/setProperty "java.io.tmpdir" *root*)
          (is (= 0 (first (said call))))
          (is (.isDirectory ^java.io.File (:dir @@#'launch/!pipes)))
          (is (= 1 @hooks) "nor once more when it can be made"))))))

(deftest calls-side-by-side-wait-once-for-a-mkfifo-that-hangs
  (let [hangs (str (io/file *root* "mkfifo"))]
    (spit hangs "#!/bin/sh\nexec sleep 60\n")
    (fs/set-posix-file-permissions hangs "rwx------")
    (with-no-pipes-yet *root*
      #(with-redefs [launch/mkfifo hangs]
         (let [t0 (System/currentTimeMillis)
               [rs lines] (said (fn [] (mapv deref (doall (for [i (range 6)]
                                                            (future (launch/call! ["echo" (str i)] {:timeout-ms 20000})))))))
               took (- (System/currentTimeMillis) t0)]
           (is (= (for [i (range 6)] {:exit 0 :out (str i "\n") :err ""}) rs))
           (is (= 1 (count lines)) (pr-str lines))
           (is (< 4000 took 9500) (str "the one wait, not one for each call: " took " ms")))))))

(deftest a-call-made-as-its-process-exits-runs-once-its-pipes-are-deleted
  (let [tmp  (doto (io/file *root* "tmp") .mkdirs)
        code (pr-str
              '(do (require '[nido.platform.launch :as launch])
                   (let [call #(#'launch/run-call ["sh" "-c" "echo out; echo err >&2; exit 3"] {:timeout-ms 20000} {})]
                     (call)
                     (let [^java.io.File dir (:dir @@#'launch/!pipes)]
                       (println "made" (.isDirectory dir))
                       (.addShutdownHook (Runtime/getRuntime)
                                         (Thread. (fn []
                                                    (loop [n 0] (when (and (.exists dir) (< n 200)) (Thread/sleep 50) (recur (inc n))))
                                                    (println "gone" (not (.exists dir)))
                                                    (prn (call))
                                                    (flush)))))
                     (System/exit 0))))
        r    (p/sh {:continue true} "bb" (str "-Djava.io.tmpdir=" tmp) "-cp" (str (fs/absolutize "src")) "-e" code)]
    (is (= ["made true" "gone true" (pr-str {:exit 3 :out "out\n" :err "err\n"})] (str/split-lines (:out r))) (:err r))
    (is (= "" (:err r)) "with nothing to say of it")
    (is (empty? (.list tmp)) "nor anything left")))

;; The launcher's own shutdown hook runs to its end at one step of a call under way: the step starts
;; the exit and waits until the hook has said so, and the process stays until the call is answered.
(deftest a-call-under-way-as-its-process-exits-is-started-all-the-same
  (doseq [[when-run step] [["once its :out is taken and before its program is started"
                            '(alter-var-root #'launch/open-pipe! (fn [f] (fn [] (let [pipe (f)] (exit!) pipe))))]
                           ["as it asks for a pipe"
                            '(alter-var-root #'launch/next-pipe! (fn [f] (fn [] (exit!) (f))))]]]
    (let [tmp  (doto (io/file *root* (str "tmp-" (random-uuid))) .mkdirs)
          code (str "(require '[nido.platform.launch :as launch])"
                    (pr-str
                     '(def pipes @#'launch/!pipes)
                     '(def deleted (promise))
                     '(def answered (promise))
                     '(def exiting (atom false))
                     '(defn exit! []
                        (when (compare-and-set! exiting false true)
                          (.start (Thread. (fn [] (System/exit 0))))
                          (when-not (deref deleted 20000 nil) (println "the hook did not run"))
                          (locking pipes nil)))
                     '(defn call [] (#'launch/run-call ["sh" "-c" "echo out; echo err >&2; exit 3"] {:timeout-ms 20000} {}))
                     '(call)
                     '(add-watch pipes :exiting (fn [_ _ _ now] (when (:exiting? now) (deliver deleted true))))
                     '(.addShutdownHook (Runtime/getRuntime) (Thread. (fn [] (deref answered 40000 nil))))
                     step
                     '(prn (call))
                     '(flush)
                     ;; nil, which bb does not print where it gets that far before the exit
                     '(do (deliver answered true) nil)))
          r    (p/sh {:continue true} "bb" (str "-Djava.io.tmpdir=" tmp) "-cp" (str (fs/absolutize "src")) "-e" code)]
      (is (= (pr-str {:exit 3 :out "out\n" :err "err\n"}) (str/trim (:out r))) (str when-run ": " (:err r)))
      (is (= "" (:err r)) (str when-run ", with nothing to say of it"))
      (is (empty? (.list tmp)) (str when-run ", nor anything left")))))

(deftest the-pipes-a-process-killed-outright-left-are-deleted-by-the-next
  (let [day    (* 24 60 60 1000)
        gone   (let [p (.start (ProcessBuilder. ["true"]))] (.waitFor p) (.pid p))
        dir!   (fn [nm age & files]
                 (let [d (doto (io/file *root* nm) .mkdirs)]
                   (doseq [f files] (spit (io/file d f) ""))
                   (.setLastModified d (- (System/currentTimeMillis) age))
                   nm))
        pipe   (str (random-uuid))
        stays  [(dir! (str "nido-pipes-" gone "-1") (- day 60000) pipe)
                (dir! (str "nido-pipes-" (.pid (java.lang.ProcessHandle/current)) "-2") (* 2 day) pipe)
                (dir! (str "nido-pipes-" gone "-3") (* 2 day) pipe "not-ours")
                (dir! (str "nido-pipes-" gone "-x") (* 2 day) pipe)
                (dir! "another" (* 2 day) pipe)]
        aimed  (dir! "aimed-at" (* 2 day) pipe)
        link   (str "nido-pipes-" gone "-4")]
    (fs/create-sym-link (io/file *root* link) (io/file *root* aimed))
    (dir! (str "nido-pipes-" gone "-5") (* 2 day) pipe)
    (let [mine (doto (io/file *root* (str "nido-pipes-" (.pid (java.lang.ProcessHandle/current)) "-6")) .mkdirs)]
      (#'launch/drop-abandoned! mine)
      (is (= (into #{link aimed (.getName mine)} stays) (set (.list (io/file *root*))))))
    (is (= [[pipe] ["not-ours"] [pipe]] (map #(vec (.list (io/file *root* %))) [(stays 0) (stays 2) aimed])))))

(deftest a-bounded-call-is-held-by-what-holds-its-output-not-by-what-it-left-running
  ;; A process it leaves with its output elsewhere — a daemon, a `cmd >log 2>&1 &` — holds nothing
  ;; the call reads, and the call answers as its program exits.
  (let [marker (str *root* "/quiet-pid")
        t0     (System/currentTimeMillis)
        r      (launch/call! ["sh" "-c" (str "sleep 30 >/dev/null 2>&1 </dev/null & echo $! > " marker "; echo done")]
                             {:timeout-ms 5000})
        pid    (parse-long (str/trim (slurp marker)))]
    (try
      (is (= 0 (:exit r)) "answered as its program exited")
      (is (= "done" (str/trim (:out r))))
      (is (< (- (System/currentTimeMillis) t0) 4000) "not held to its deadline")
      (is (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)
          "what it left running is left running")
      (finally (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .destroyForcibly)))))

(deftest a-bounded-call-is-not-held-by-a-pipe-of-what-it-left-running
  ;; A pipeline it leaves behind holds pipes of its own, never the call's: answered as its program
  ;; exits, whether the call reads its output or inherits it (the admission wrapper's way).
  (doseq [opts [{} {:out :inherit :err :inherit}]]
    (let [marker (str *root* "/pipeline-pgid")
          t0     (System/currentTimeMillis)
          r      (launch/call! ["sh" "-c" (str "(sleep 20 | cat >/dev/null) >/dev/null 2>&1 & echo $! > " marker)]
                               (assoc opts :timeout-ms 4000))]
      (try
        (is (= 0 (:exit r)) (str "answered as its program exited " (pr-str opts)))
        (is (< (- (System/currentTimeMillis) t0) 3000) (str "not held to its deadline " (pr-str opts)))
        (finally (end-tree! (parse-long (str/trim (slurp marker)))))))))

(deftest a-bounded-call-that-reads-no-pipe-is-held-by-nothing-it-left
  (let [marker (str *root* "/inherit-pid")
        t0     (System/currentTimeMillis)
        r      (launch/call! ["sh" "-c" (str "sleep 20 & echo $! > " marker)]
                             {:timeout-ms 4000 :out-file (str *root* "/inherit.out") :err :out})
        pid    (parse-long (str/trim (slurp marker)))]
    (try
      (is (= 0 (:exit r)))
      (is (< (- (System/currentTimeMillis) t0) 3000) "its output went to a file: nothing it left holds the call")
      (finally (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .destroyForcibly)))))

(deftest a-bounded-call-whose-streams-are-all-inherited-is-held-by-nothing-it-left
  ;; The admission wrapper's call (tasks.nido-admission/run-holding!): stdin, stdout and stderr
  ;; this process's own. Nothing the call reads is a pipe, so a straggler — an MCP server outliving
  ;; claude in its group — never holds it, even one still writing to the shared stdout.
  (let [marker (str *root* "/all-inherit-pid")
        t0     (System/currentTimeMillis)
        r      (launch/call! ["sh" "-c" (str "sleep 20 & echo $! > " marker)]
                             {:timeout-ms 4000 :in :inherit :out :inherit :err :inherit})
        pid    (parse-long (str/trim (slurp marker)))]
    (try
      (is (= 0 (:exit r)))
      (is (< (- (System/currentTimeMillis) t0) 3000) "answered as its program exited")
      (finally (end-tree! pid)))))

(deftest a-bounded-call-is-held-by-what-holds-its-stderr-pipe-alone
  ;; Its stdout sent elsewhere, its stderr still the call's pipe: held, and ended at the deadline.
  (let [marker (str *root* "/stderr-pid")
        r      (launch/call! ["sh" "-c" (str "sleep 20 >/dev/null & echo $! > " marker)] {:timeout-ms 1500})
        pid    (parse-long (str/trim (slurp marker)))]
    (is (:timed-out r) "a descendant holding the call's stderr pipe holds the call")
    (Thread/sleep 300)
    (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)) "and is ended with its group")))

(deftest a-bounded-call-read-line-by-line-reads-a-pipe
  ;; :on-line reads stdout as a pipe: a descendant holding it holds the call.
  (let [lines (atom [])
        r     (launch/call! ["sh" "-c" "sleep 20 & echo hi"] {:timeout-ms 1500 :on-line #(do (swap! lines conj %) nil)})]
    (is (:timed-out r))
    (is (= ["hi"] @lines))))

(deftest a-bounded-call-is-held-by-a-descendant-holding-its-output-on-every-run
  ;; A program that exits at once, its descendant holding the output.
  (dotimes [_ 20]
    (is (:timed-out (launch/call! ["sh" "-c" "sleep 30 & true"] {:timeout-ms 300})))))

(deftest a-bounded-call-ends-what-it-left-in-its-group-whatever-it-was-seen-to-start
  (let [marker (str *root* "/left-pid")
        r      (launch/call! ["sh" "-c" (str "sleep 30 & echo $! > " marker)] {:timeout-ms 1500})]
    (is (:timed-out r) "the child it left holds its output past the deadline")
    (let [pid (parse-long (str/trim (slurp marker)))]
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))
          "ended with the call's group, though the call exited before any snapshot saw it"))))

(deftest a-bounded-call-reading-a-stdin-that-is-no-terminal-keeps-its-group
  ;; This process's stdin is a pipe here, as it is inside every Attempt: a call that inherits it
  ;; still runs in a group of its own, and its deadline ends what it left behind.
  (let [marker (str *root* "/left-pid-inherit")
        r      (launch/call! ["sh" "-c" (str "sleep 30 & echo $! > " marker)] {:timeout-ms 1500 :in :inherit})]
    (is (:timed-out r) "the child it left holds its output past the deadline")
    (let [pid (parse-long (str/trim (slurp marker)))]
      (Thread/sleep 300)
      (is (not (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive))
          "ended with the call's group, though the call exited before any snapshot saw it"))))

(deftest what-could-not-make-an-owned-processs-container-is-kept-saying-why
  (with-redefs [enclosure/wrap (fn [& _] {:argv ["sh" "-c" "echo the core refused it >&2; exit 1"] :env {} :detached true})]
    (binding [launch/*recorder* committed]
      (let [{:keys [pid start-log]} (launch/start-owned! (enclosure/make {:kind :operator :id "c"} :operator {}) ["true"]
                                                         {:in :kept :out :kept :err :kept} :enclosure)]
        (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .onExit (deref 5000 nil))
        (is (= "the core refused it\n" (slurp start-log)))))))

(deftest an-owned-process-inherits-no-job-identity
  (let [seen (atom nil)]
    (with-redefs [launch/spawn! (fn [_ env _ _] (reset! seen env) {:host-refused "not started in this test"})]
      (binding [launch/*recorder* committed]
        (launch/start-owned! (enclosure/make {:kind :operator :id "c"} :operator {}) ["true"]
                             {:in :kept :out :kept :err :kept} :caller)))
    (is (= {"NIDO_CORE_JOB" nil "NIDO_CORE_WS" nil "NIDO_CORE_WORK" nil}
           (select-keys @seen ["NIDO_CORE_JOB" "NIDO_CORE_WS" "NIDO_CORE_WORK"])))))

(deftest what-the-wrapper-writes-follows-no-link
  ;; the wrapper keeps an Attempt's record where Jobs write
  (let [dir   (java.nio.file.Files/createTempDirectory "wrap" (make-array java.nio.file.attribute.FileAttribute 0))
        kept  (io/file (str dir) "kept")
        in    #(io/file (str dir) "run" %)
        run   (fn [links]
                (fs/delete-tree (io/file (str dir) "run"))
                (fs/create-dirs (io/file (str dir) "run"))
                (spit kept "kept")
                (doseq [l links] (fs/create-sym-link (in l) kept))
                (let [p (.start (doto (ProcessBuilder. ^java.util.List
                                        (#'launch/wrapper-argv (str (io/file (str dir) "run"))
                                                               {:lock 1 :piddir 0 :tether 0 :refusals 0 :in :other :out :kept :err :kept}
                                                               nil ["sh" "-c" "echo out; echo err >&2"]))
                                  (.redirectErrorStream true)))
                      said (slurp (.getInputStream p))]
                  {:exit (.waitFor p) :said said}))]
    (try
      (testing "the records', under the name each was made by or its own"
        (is (= 0 (:exit (run ["pid.tmp" "launched.tmp" "exit.tmp" "pid" "launched" "exit"]))))
        (is (= "kept" (slurp kept)))
        (is (= "0" (slurp (in "exit"))))
        (is (not (fs/sym-link? (in "exit"))) "a link in its place is replaced")
        (is (= "out\n" (slurp (in "out")))))
      (testing "the output's, and the lock's: refused"
        (doseq [l ["out" "err" "lock"]]
          (is (not= 0 (:exit (run [l]))) l)
          (is (= "kept" (slurp kept)) l)))
      (finally (fs/delete-tree dir)))))

(deftest a-tethered-process-s-group-is-gone-before-its-wrapper-exits
  (let [marker (str *root* "/grandchild")
        argv   (#'launch/wrapper-argv "" {:lock 0 :piddir 0 :tether 1 :refusals 0 :in :kept :out :kept :err :kept}
                                      nil
                                      ["sh" "-c" (str "trap '' TERM; (trap '' TERM; exec sleep 60) & echo $! > " marker "; wait")])
        parent (.start (doto (ProcessBuilder. ^java.util.List (into ["sh" "-c" "\"$@\" & echo $!; wait" "sh"] argv))
                         (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))
        wrapper (parse-long (str/trim (.readLine (io/reader (.getInputStream parent)))))
        alive? #(boolean (some-> (java.lang.ProcessHandle/of %) (.orElse nil) .isAlive))]
    (try
      (let [until (+ (System/currentTimeMillis) 5000)]
        (while (and (not (fs/exists? marker)) (< (System/currentTimeMillis) until)) (Thread/sleep 50)))
      (let [grandchild (parse-long (str/trim (slurp marker)))]
        (.destroyForcibly parent)
        (let [until (+ (System/currentTimeMillis) 15000)]
          (while (and (alive? wrapper) (< (System/currentTimeMillis) until)) (Thread/sleep 100)))
        (is (not (alive? wrapper)) "its wrapper ends once its caller is gone")
        (is (not (alive? grandchild)) "and only once a descendant that ignored SIGTERM was killed"))
      (finally (.destroyForcibly parent)))))

(deftest an-attempt-s-usage-is-kept-from-while-it-lived
  (binding [launch/*recorder* committed]
    (let [s (launch/start-attempt! {:id "j9" :attempt 1 :argv ["sh" "-c" "sleep 6"]} (job-enclosure "j9"))]
      (is (= {:ended :exited :exit 0} (launch/await-outcome! s)))
      (is (seq (:usage (launch/kept-record "j9" 1)))
          "what its Enclosure was sampled at while it lived outlasts its end"))))

;; ── the caller's Enclosure [bounded-call-in-caller-enclosure] ────────────────

(defn- placed-in
  "Run `f` as a process started inside no Enclosure, whose composition root bound `port`."
  [port f]
  (with-redefs [launch/inherited-enclosure (constantly nil)]
    (binding [launch/*enclosure* port]
      (f))))

(def ^:private bb-path
  (-> (java.lang.ProcessHandle/current) .info .command (.orElse "bb")))

(deftest a-verb-s-bounded-call-runs-inside-its-operator-enclosure
  (let [enc (enclosure/make {:kind :operator :id "operator:clutch"} :operator {})]
    (placed-in
     (delay enc)
     (fn []
       (is (= (str (:id enc) "\n") (:out (launch/call! ["sh" "-c" "echo $NIDO_ENCLOSURE"] {:timeout-ms 5000})))
           "the call carries its Enclosure's id, so what it starts is in it too")
       (testing "and is found among that Enclosure's members while it runs"
         (let [pid  (promise)
               call (future (launch/call! [bb-path "-e" "(Thread/sleep 6000)"]
                                          {:timeout-ms 20000 :on-start #(deliver pid (.pid ^java.lang.ProcessHandle %))}))
               m    (await-members (:id enc) #(some #{(deref pid 5000 nil)} (:members %)))]
           (is (some #{(deref pid 5000 nil)} (:members m)))
           (enclosure/end! launch/call! (:id enc))
           (deref call 20000 nil)))))))

(deftest a-bounded-call-in-no-enclosure-is-refused
  (placed-in
   nil
   (fn []
     (let [r (launch/call! ["true"] {:timeout-ms 5000})]
       (is (= :unenclosed (:refused r)))
       (is (:not-started r))
       (is (str/includes? (:message r) "no Enclosure")))
     (is (= 127 (:exit (launch/sh! {:timeout-ms 5000} "true"))) "answered as a start that did not happen")))
  (testing "nor where the root's Enclosure could not be made"
    (placed-in
     (delay (throw (ex-info "no host driver" {})))
     #(let [r (launch/call! ["true"] {:timeout-ms 5000})]
        (is (= :unenclosed (:refused r)))
        (is (str/includes? (:message r) "no host driver"))))))

(deftest a-process-started-in-an-enclosure-calls-inside-it
  (with-redefs [launch/inherited-enclosure (constantly "nido-enc-job-0123456789abcdef")]
    (binding [launch/*enclosure* nil]
      (is (= "nido-enc-job-0123456789abcdef\n"
             (:out (launch/call! ["/bin/sh" "-c" "echo $NIDO_ENCLOSURE"] {:timeout-ms 5000 :clear-env? true})))
          "its call carries the Enclosure it inherited, even with its environment cleared"))))

(deftest a-marker-that-names-no-enclosure-places-no-call
  ;; A background boot carries a tag of its own that no driver made: its calls run in the Enclosure
  ;; its composition root bound, and with none bound they are refused.
  (let [inherited (fn [tag]
                    (let [r @(p/process {:out :string :err :string :extra-env {"NIDO_ENCLOSURE" tag}}
                                        bb-path "-cp" ((requiring-resolve 'babashka.classpath/get-classpath)) "-e"
                                        (pr-str '(do (require '[nido.platform.launch :as l])
                                                     (prn [(@#'l/inherited-enclosure)
                                                           (:refused (l/call! ["true"] {:timeout-ms 5000}))]))))]
                      (try (read-string (:out r)) (catch Exception _ r))))]
    (is (= [nil :unenclosed] (inherited "nido-boot-0123456789abcdef")))
    (doseq [id ["nido-enc-job-0123456789abcdef" "nido-ctr-0123456789abcdef"
                "nido-ctr-session-0123456789abcdef-box"]]
      (is (= [id nil] (inherited id)) "an id any driver made is believed"))))

(deftest the-desk-without-a-clutch-calls-in-no-enclosure
  (let [declared @#'launch/desk-without-clutch]
    (try
      (placed-in
       nil
       (fn []
         (launch/desk-unenclosed!)
         (is (= {:exit 0 :out "" :err ""} (launch/call! ["true"] {:timeout-ms 5000})))))
      (finally (reset! declared false)))))

(deftest every-verb-s-root-binds-its-clutch-s-operator-enclosure
  ;; This process runs under bb.edn's :init, as every verb, the dashboard and the intake host do.
  (let [enc (let [p launch/*enclosure*] (if (delay? p) @p p))]
    (is (= :operator (:class enc)))
    (is (= {:kind :operator :id "operator:clutch"} (:owner enc)))))

(deftest a-handoff-into-an-enclosure-starts-its-program-inside-it
  ;; A running process cannot be moved into an Enclosure: the program it hands its terminal to is
  ;; started inside it, wrapped by its driver, once its Owner is durable [session-enclosure].
  (let [enc  (enclosure/make {:kind :session :id "session:nido/i"} :session {})
        exec (atom nil)]
    (with-redefs [babashka.process/exec (fn [argv] (reset! exec argv) :replaced)]
      (binding [launch/*recorder* committed]
        (launch/exec! ["claude" "--x"] "/wt" enc)
        (let [argv @exec]
          (is (some #{(str "NIDO_ENCLOSURE=" (:id enc))} argv) "it carries its Enclosure's id")
          (is (some #{"NIDO_CORE_JOB"} argv) "and no Job identity of its starter's")
          (is (= ["claude" "--x"] (take-last 2 argv)) "the program runs last")
          (is (some #{(first (:argv (enclosure/wrap enc ["claude" "--x"] {})))} argv)
              "under its driver's wrap")
          (is (some #{"/wt"} argv) "run in its directory")))
      (testing "an Owner the core does not hold starts nothing"
        (reset! exec nil)
        (binding [launch/*recorder* {:owner (fn [_] {:recorded :refused :reason :owner-not-held})}]
          (is (thrown? clojure.lang.ExceptionInfo (launch/exec! ["claude"] "/wt" enc)))
          (is (nil? @exec)))))))

(deftest a-handoff-given-no-directory-enters-the-one-this-process-was-started-in
  (let [exec (atom nil) here (System/getProperty "user.dir")]
    (with-redefs [babashka.process/exec (fn [argv] (reset! exec argv) :replaced)]
      (launch/exec! ["claude"] nil)
      (is (some #{here} @exec) "by its path, never the directory as it is inherited")
      (binding [launch/*recorder* committed]
        (launch/exec! ["claude"] nil (enclosure/make {:kind :session :id "session:nido/i"} :session {}))
        (is (some #{here} @exec))))))

(deftest a-bound-enclosure-authorizes-no-call-until-its-owner-is-durable
  ;; [owned-before-it-exists]: binding an Enclosure is not owning one — the recorder port answers
  ;; for its Owner before the first bounded call runs in it.
  (let [enc (enclosure/make {:kind :operator :id "operator:unrecorded"} :operator {})]
    (doseq [[why rec] [[:refused {:owner (fn [_] {:recorded :refused :reason :owner-not-held})}]
                       [:unreachable {:owner (fn [_] {:recorded :unreachable :cause "no core"})}]
                       [:unbound nil]]]
      (binding [launch/*recorder* rec]
        (placed-in (delay enc)
                   #(let [r (launch/call! ["true"] {:timeout-ms 5000})]
                      (is (:not-started r) (str why))
                      (is (str/includes? (str (:message r)) "not confirmed durable") (str why))))))
    (testing "and runs it once the recorder answers it committed"
      (binding [launch/*recorder* {:owner (fn [_] {:recorded :committed :position 0 :committed-at 1})}]
        (placed-in (delay enc)
                   #(is (= 0 (:exit (launch/call! ["true"] {:timeout-ms 5000})))))))))

(deftest the-setup-call-runs-enclosed-before-its-owner-is-durable
  ;; [operator-enclosure]: the one call that opens a clutch's store and records its operator runs
  ;; before any Owner could be answered for — inside its Enclosure all the same; nothing else does.
  (let [enc (enclosure/make {:kind :operator :id "operator:unset-up"} :operator {})
        rec {:owner (fn [_] {:recorded :unreachable :cause "no core"})}]
    (binding [launch/*recorder* rec]
      (placed-in (delay enc)
                 (fn []
                   (binding [launch/*bootstrapping* true]
                     (is (= (str (:id enc) "\n")
                            (:out (launch/call! ["sh" "-c" "echo $NIDO_ENCLOSURE"] {:timeout-ms 5000})))
                         "it runs, carrying its Enclosure's id"))
                   (testing "and every other call is asked about its Owner"
                     (let [r (launch/call! ["true"] {:timeout-ms 5000})]
                       (is (:not-started r))
                       (is (str/includes? (str (:message r)) "not confirmed durable")))))))))

(defn- calls-from-a-removed-start-dir
  "What a child bb, started in a fresh directory that it then removes — and, with `recreate?`, makes
   again at the same path — reads back from /bin/pwd run through both of the launcher's starts."
  [recreate?]
  (let [start (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-start"})))
        bb    (.orElse (.command (.info (java.lang.ProcessHandle/current))) "bb")
        cp    ((requiring-resolve 'babashka.classpath/get-classpath))
        script (pr-str
                `(do (require '[nido.platform.launch])
                     (let [d# (System/getProperty "user.dir")]
                       (.delete (java.io.File. d#))
                       (when ~recreate? (.mkdir (java.io.File. d#))))
                     (let [called#  (@#'nido.platform.launch/run-call ["/bin/pwd"] {:timeout-ms 10000} {})
                           spawned# (@#'nido.platform.launch/spawn! ["/bin/pwd"] {} nil
                                     {:in :pipe :out :pipe :err :pipe})]
                       (prn {:call  (select-keys called# [:exit :out :err :not-started :message])
                             :spawn {:exit (.waitFor ^Process spawned#)
                                     :out  (slurp (.getInputStream ^Process spawned#))}}))))]
    (try
      (let [r @(p/process {:dir start :out :string :err :string} bb "-cp" cp "-e" script)]
        (assoc (try (read-string (:out r)) (catch Exception _ {:unreadable (str (:out r) (:err r))}))
               :start start))
      (finally (fs/delete-tree start)))))

(deftest a-process-started-with-no-directory-runs-where-its-caller-was-started-or-at-home
  ;; [started-in-an-existing-directory]: a child inheriting a removed working directory cannot
  ;; read it back (/bin/pwd exits 1); the launcher enters its caller's start directory again by
  ;; path, and the person's home directory where that path names none.
  (testing "the caller's start directory was removed: the child runs at home"
    (let [{:keys [call spawn] :as r} (calls-from-a-removed-start-dir false)
          home (str (fs/canonicalize (System/getProperty "user.home")))]
      (is (= 0 (:exit call)) (pr-str r))
      (is (= home (str/trim (str (:out call)))))
      (is (= 0 (:exit spawn)) (pr-str r))
      (is (= home (str/trim (str (:out spawn)))))))
  (testing "the caller's start directory was made again at its path: the child runs in it"
    (let [{:keys [call spawn start] :as r} (calls-from-a-removed-start-dir true)]
      (is (= 0 (:exit call)) (pr-str r))
      (is (= start (str/trim (str (:out call)))))
      (is (= 0 (:exit spawn)) (pr-str r))
      (is (= start (str/trim (str (:out spawn))))))))

(deftest a-relative-directory-is-one-below-where-its-caller-was-started
  ;; [started-in-an-existing-directory]: the system read a relative :dir from the process's own
  ;; directory, which may have been moved away and made again at its path since
  (let [start (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-start"})))
        moved (str start "-moved")
        bb    (.orElse (.command (.info (java.lang.ProcessHandle/current))) "bb")
        cp    ((requiring-resolve 'babashka.classpath/get-classpath))
        script (pr-str
                `(do (require '[nido.platform.launch])
                     (.mkdir (java.io.File. ~(str start "/s")))
                     (.renameTo (java.io.File. ~start) (java.io.File. ~moved))
                     (.mkdirs (java.io.File. ~(str start "/s")))
                     (let [spawned# (@#'nido.platform.launch/spawn! ["/bin/pwd"] {} "s" {:in :pipe :out :pipe :err :pipe})]
                       (prn [(:out (@#'nido.platform.launch/run-call ["/bin/pwd"] {:timeout-ms 10000 :dir "s"} {}))
                             (:out (@#'nido.platform.launch/config-read ["/bin/pwd"] "s" {} 10000))
                             (slurp (.getInputStream ^Process spawned#))]))))]
    (try
      (let [r @(p/process {:dir start :out :string :err :string} bb "-cp" cp "-e" script)]
        (is (= (repeat 3 (str start "/s")) (try (map str/trim (read-string (:out r))) (catch Exception _ (:err r))))))
      (finally (fs/delete-tree start) (fs/delete-tree moved)))))

(deftest a-relative-program-is-found-in-the-directory-the-call-runs-in
  ;; [started-in-an-existing-directory]: with its caller's start directory removed, a bounded call
  ;; runs at home, and a program named relative to it is looked for there, not where it was started.
  (let [start (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-start"})))
        home  (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-home"})))
        tool  (fs/file home "tool")
        bb    (.orElse (.command (.info (java.lang.ProcessHandle/current))) "bb")
        cp    ((requiring-resolve 'babashka.classpath/get-classpath))
        script (pr-str
                `(do (require '[nido.platform.launch])
                     (System/setProperty "user.home" ~home)
                     (.delete (java.io.File. (System/getProperty "user.dir")))
                     (prn (select-keys (@#'nido.platform.launch/run-call ["./tool"] {:timeout-ms 10000} {})
                                       [:exit :out :not-started :message]))))]
    (spit tool "#!/bin/sh\necho ran\n")
    (.setExecutable tool true)
    (try
      (let [r @(p/process {:dir start :out :string :err :string} bb "-cp" cp "-e" script)
            call (try (read-string (:out r)) (catch Exception _ {:unreadable (str (:out r) (:err r))}))]
        (is (= 0 (:exit call)) (pr-str call))
        (is (= "ran" (str/trim (str (:out call))))))
      (finally (fs/delete-tree start) (fs/delete-tree home)))))

(defn- call-after-removing-own-directory
  "Run a bb process whose working directory is a fresh directory, which it removes — and, with
   `remake?`, makes again at the same path — before a bounded call of `pwd` given no :dir. Answers
   the directory, and the call's answer as the child printed it."
  [remake?]
  (let [dir  (str (fs/canonicalize (fs/create-temp-dir {:prefix "launch-cwd"})))
        conf (str (fs/absolutize "bb.edn"))
        form (pr-str `(do (require '[nido.platform.launch :as ~'l] '[babashka.fs :as ~'fs])
                          (fs/delete-tree ~dir)
                          ~@(when remake? [`(fs/create-dirs ~dir)])
                          (prn (nido.platform.launch/sh! {:timeout-ms 10000} "pwd"))))
        out  (launch/sh! {:timeout-ms 120000 :dir dir
                          :env {"NIDO_ENCLOSURE" "nido-enc-job-00000000000000cd"}}
                         bb-path "--config" conf "-e" form)]
    (try [dir (read-string (str/trim (:out out)))]
         (finally (fs/delete-tree dir)))))

(defn- canonical-out [r] (str (fs/canonicalize (str/trim (str (:out r))))))

(deftest a-process-whose-directory-is-gone-still-starts-what-it-calls
  ;; [started-in-an-existing-directory]
  (testing "removed: the call runs in the user's home"
    (let [[_ r] (call-after-removing-own-directory false)]
      (is (= 0 (:exit r)) (pr-str r))
      (is (= (str (fs/canonicalize (System/getProperty "user.home"))) (canonical-out r)))))
  (testing "removed and made again at its path: the call runs in the one made again"
    (let [[dir r] (call-after-removing-own-directory true)]
      (is (= 0 (:exit r)) (pr-str r))
      (is (= dir (canonical-out r)))))
  (testing "a directory the caller gives is the one it runs in"
    (let [r (launch/call! ["pwd"] {:timeout-ms 5000 :dir *root*})]
      (is (= (str (fs/canonicalize *root*)) (canonical-out r)) (pr-str r)))))

(deftest an-attempt-that-wrote-its-exit-is-awaited-by-any-process-wherever-it-ran
  ;; r3-cutover I2b: a host's Attempt that ended while retire-host waited for it is carried with
  ;; its run directory (its pid and lock files left behind); the runtime's core takes it back and
  ;; records its real outcome rather than failing it as launcher-gone
  (let [enc (job-enclosure "host-attempt")
        dir (#'launch/attempt-dir "w/j" 1)]
    (is (not (#'launch/apart? enc)) "a host's Enclosure, not a Job's container")
    (.mkdirs dir)
    (spit (io/file dir "spec.edn") (pr-str {:enclosure enc :timeouts {} :started-at 0}))
    (is (false? (launch/apart-attempt? "w/j" 1)) "running on the host, no exit yet: not to be awaited here")
    (spit (io/file dir "exit") "0")
    (is (true? (launch/apart-attempt? "w/j" 1)) "its exit written: awaited by any process")
    (is (= {:ended :exited :exit 0}
           (launch/await-outcome! {:job "w/j" :attempt 1 :started-at (System/currentTimeMillis)}))
        "its outcome read from its exit, at once — no pid or lock file is needed")))

(deftest the-start-of-a-recorded-detached-attempt-is-authorized-by-its-record
  ;; Seen live (fix round 4): every Job the core started failed with "this process's Enclosure's
  ;; Owner is not confirmed durable … not-an-owned-process" — the detached start's bounded call was
  ;; placed while the Attempt's own recorder was bound, which answers for the Attempt and refuses
  ;; every Owner. The committed record authorizes that one call; nothing else is let through.
  (let [enc {:id "operator-x" :owner {:kind :operator :id "x"}}
        attempt-recorder {:attempt (fn [_] {:recorded :committed :position 1 :committed-at 0})
                          :owner (fn [_] {:recorded :refused :reason :not-an-owned-process})}]
    (binding [launch/*recorder* attempt-recorder]
      (is (re-find #"not-an-owned-process" (str (#'launch/owner-durable enc)))
          "any other call under an Attempt's recorder is refused, as before")
      (with-bindings {#'launch/*starting-recorded* true}
        (is (nil? (#'launch/owner-durable enc)) "the detached start the record authorizes"))
      (is (re-find #"not-an-owned-process" (str (#'launch/owner-durable enc)))
          "and it is not remembered as confirmed"))))

;; ── the forks refused [a-refused-run-is-resource-exhausted] ──────────────────

(deftest no-count-of-refused-forks-is-not-a-count-of-none
  (let [above #(#'launch/refusals-above (str *root* "/cg") "/a/b")
        put!  (fn [f s] (fs/create-dirs (fs/parent (str *root* "/cg/" f))) (spit (str *root* "/cg/" f) s))]
    (fs/create-dirs (str *root* "/cg/a/b"))
    (is (nil? (above)) "no level keeps one")
    (put! "a/b/pids.events" "max 0\n")
    (is (= 0 (above)) "one level does, and nothing was refused")
    (put! "a/pids.events" "max 9\n")
    (put! "a/pids.events.local" "max 4\n")
    (is (= 4 (above)) "each level's own, not what it sums of those below"))
  (testing "nor is it kept as one"
    (let [kept (fn [n] (with-redefs [launch/cgroup-pid-refusals (constantly n)]
                         (let [dir (io/file (str *root* "/kept-" n))]
                           (fs/create-dirs dir)
                           (#'launch/keep-pid-refusals! dir "pid-refusals-before")
                           (when (fs/exists? (io/file dir "pid-refusals-before"))
                             (slurp (io/file dir "pid-refusals-before"))))))]
      (is (nil? (kept nil)))
      (is (= "0" (kept 0))))))

(deftest the-forks-this-machine-refused-are-read-off-its-own-cgroup
  (let [;; read by another program; nil where this process's cgroup keeps no count
        said    (fn [f] (some-> (launch/call! ["sh" "-c" (str "g=$(sed -n 's/^0:://p' /proc/self/cgroup) && sed -n 's/^max //p' \"/sys/fs/cgroup$g/" f "\"")]
                                              {:timeout-ms 5000})
                                :out str/trim parse-long))
        dir     (io/file (str *root* "/refusals"))
        wrapped (fn []
                  (fs/create-dirs dir)
                  (let [p (.start (doto (ProcessBuilder. ^java.util.List
                                         (#'launch/wrapper-argv (str dir) {:lock 1 :piddir 0 :tether 0 :refusals 1 :in :other :out :kept :err :kept}
                                                                nil ["true"]))
                                    (.redirectErrorStream true)))]
                    (slurp (.getInputStream p))
                    (is (= 0 (.waitFor p)))
                    (when (fs/exists? (io/file dir "pid-refusals")) (parse-long (slurp (io/file dir "pid-refusals"))))))
        before  (said "pids.events")
        own     (or (said "pids.events.local") before)
        kept    (wrapped)]
    (if (nil? before)
      (do (println "nido.platform.launch-test: this process's cgroup keeps no count of refused forks; reading a real one checked nothing")
          (is (nil? kept) "and the wrapper keeps none, rather than 0"))
      (let [above (#'launch/cgroup-pid-refusals)]
        ;; the count only rises, and may between two readings
        (is (some? kept) "the wrapper read it")
        (is (<= before (or kept -1) (said "pids.events")))
        (is (some? above) "the launcher read it")
        (is (<= own (or above -1)) "its own level's, and its ancestors' with it")))))
