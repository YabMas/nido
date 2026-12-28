(ns nido.session.change-test
  "A session's change read, sealed and brought onto main, against a real jj repository."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.kept-run :as kept-run]
            [nido.platform.launch :as launch]
            [nido.session.change :as change]
            [nido.test.repos :as repos]
            [nido.ui.chat-change :as chat-change]))

(def ^:private owner-committed
  {:owner (fn [_] {:recorded :committed :position 1 :committed-at 0})})

;; A landing is an owned process in its clutch's operator Enclosure: the Owner confirmed durable,
;; as the dashboard's recorder port would.
(use-fixtures :each
  (fn [t]
    (binding [launch/*recorder* owner-committed
              launch/*operator* #(enclosure/make {:kind :operator :id "operator:clutch"} :operator {})]
      (t))))

(defn- sh! [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true} args)]
    (when-not (zero? exit) (throw (ex-info (str (str/join " " args) ": " err) {})))
    (str/trim out)))

(defn- jj [dir & args] (apply sh! dir "jj" args))

(defn- rev [dir r] (jj dir "log" "--no-graph" "-r" r "-T" "commit_id"))

(defn- build-repo!
  "At `root`: a bare origin, and a worktree `wt` whose origin's main is one commit and whose
   working copy writes a.txt, described."
  [root]
  (let [bare (str (fs/path root "origin.git"))
        wt   (str (fs/path root "wt"))]
    (sh! root "git" "init" "--bare" "-q" bare)
    (sh! root "jj" "git" "init" wt)
    (spit (str (fs/path wt "base.txt")) "base\n")
    (jj wt "describe" "-m" "base")
    (jj wt "bookmark" "create" "main" "-r" "@")
    (jj wt "new")
    (jj wt "git" "remote" "add" "origin" bare)
    (jj wt "git" "push" "-b" "main")
    (spit (str (fs/path wt "a.txt")) "a\n")
    (jj wt "describe" "-m" "Write a")))

(defn- repo!
  "A copy of the namespace's one starting repo (`build-repo!`): a worktree whose origin's main is
   one commit, and whose working copy writes a.txt, described. Its parent is the copy, which the
   caller removes."
  []
  (str (fs/path (repos/copy! ::repo build-repo!) "wt")))

(defn- land-copy!
  "What a landing does to origin: main gains a copy of `r`'s arc. Returns the copy's commit."
  [wt r]
  (jj wt "duplicate" (str "main@origin.." r) "-d" "main@origin")
  (let [copy (rev wt (str "heads((main@origin..) ~ ::@ ~ ::" r ")"))]
    (jj wt "bookmark" "set" "main" "-r" copy)
    (jj wt "git" "push" "-b" "main")
    copy))

(defmacro with-wt [[wt] & body]
  `(let [~wt (repo!)]
     (try
       (with-redefs [change/worktree (fn [_# _#] ~wt)]
         ~@body)
       (finally (fs/delete-tree (fs/parent ~wt))))))

(deftest a-change-is-read-with-the-revision-it-was-read-at
  (with-wt [wt]
    (let [c (change/pending :nido "s")]
      (is (= [{:path "a.txt" :status :added}] (:files c)))
      (is (= "Write a" (str/trim (:description c))))
      (is (= (rev wt "@") (:rev c)))
      (is (= [] (:conflicts c))))))

(deftest the-arcs-tip-is-its-newest-finished-commit
  (with-wt [wt]
    (let [a (rev wt "@")]
      (is (= a (change/arc-tip wt)) "the described commit the working copy holds")
      (jj wt "new")
      (is (= a (change/arc-tip wt)) "an empty working copy above it is passed over")
      (spit (str (fs/path wt "b.txt")) "b\n")
      (is (= a (change/arc-tip wt)) "and so is undescribed work above it")
      (jj wt "describe" "-m" "Write b")
      (is (= (rev wt "@") (change/arc-tip wt)) "once described, that work is the tip"))
    (jj wt "new" "main@origin")
    (is (nil? (change/arc-tip wt)) "an arc that holds nothing has no tip"))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read" (change/arc-tip "/nonexistent"))
      "a directory that cannot be read is never answered as holding none"))

(deftest a-jj-workspace-nested-in-a-git-checkout-answers-for-itself-from-any-directory-in-it
  (with-wt [wt]
    (let [a     (rev wt "@")
          outer (str (fs/create-temp-dir))
          inner (str (fs/path outer "worktrees" "s"))]
      (try
        (p/shell {:dir outer :out :string :err :string} "git" "init" "-b" "main")
        (fs/create-dirs (fs/parent inner))
        (fs/move wt inner)
        (fs/create-dirs (fs/path inner "src" "deep"))
        (is (= a (change/arc-tip inner)))
        (is (= a (change/arc-tip (str (fs/path inner "src" "deep"))))
            "never read as the checkout around it")
        (finally (fs/delete-tree outer))))))

(deftest several-finished-tips-side-by-side-are-refused
  (with-wt [wt]
    (let [a (rev wt "@")]
      (jj wt "new" "main@origin" "-m" "Write b")
      (spit (str (fs/path wt "b.txt")) "b\n")
      (jj wt "new" a "@")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"side by side" (change/arc-tip wt))))))

(deftest a-git-worktrees-tip-is-read-too
  (let [root (str (fs/create-temp-dir))
        up   (str (fs/path root "up.git"))
        wt   (str (fs/path root "wt"))
        git  (fn [dir & args]
               (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true}
                                                   "git" "-c" "user.name=t" "-c" "user.email=t@example.com" args)]
                 (when-not (zero? exit) (throw (ex-info err {:args args})))
                 (str/trim out)))]
    (try
      (git root "init" "--bare" "-b" "main" up)
      (git root "init" "-b" "main" wt)
      (git wt "commit" "--allow-empty" "-m" "base")
      (git wt "remote" "add" "origin" up)
      (git wt "push" "-u" "origin" "main")
      (is (nil? (change/arc-tip wt)) "main holds everything it has")
      (git wt "commit" "--allow-empty" "-m" "mine")
      (is (= (git wt "rev-parse" "HEAD") (change/arc-tip wt)))
      (finally (fs/delete-tree root)))))

(deftest a-seal-fixes-the-change-it-was-shown-and-nothing-newer
  (with-wt [wt]
    (let [{r :rev} (change/pending :nido "s")]
      (testing "a working copy that moved since the reading is not sealed"
        (spit (str (fs/path wt "b.txt")) "b\n")
        (is (nil? (change/seal! :nido "s" r)))
        (is (= #{"a.txt" "b.txt"} (set (map :path (:files (change/pending :nido "s")))))))
      (let [{r :rev} (change/pending :nido "s")
            sealed   (change/seal! :nido "s" r)]
        (is (= r sealed))
        (is (= sealed (rev wt "@-")) "the agent's next edits go on a change above the seal")
        (spit (str (fs/path wt "c.txt")) "c\n")
        (is (= ["c.txt"] (map :path (:files (change/pending :nido "s" sealed)))) "pending is only what is above it")
        (is (= #{"a.txt" "b.txt"} (set (map :path (:files (change/landing :nido "s" sealed))))) "the landing is the seal's arc")))))

(deftest a-change-not-on-main-is-not-sealed
  (with-wt [wt]
    (let [other (str (fs/path (fs/parent wt) "other"))]
      (jj wt "workspace" "add" "--name" "other" "-r" "main@origin" other)
      (spit (str (fs/path other "m.txt")) "m\n")
      (jj other "describe" "-m" "m")
      (jj other "bookmark" "set" "main" "-r" "@")
      (jj other "git" "push" "-b" "main")
      (let [{r :rev} (change/pending :nido "s")]
        (is (nil? (change/seal! :nido "s" r)))))))

(deftest a-rejoin-after-a-landing-keeps-only-the-newer-work
  (with-wt [wt]
    (let [{r :rev} (change/pending :nido "s")
          sealed   (change/seal! :nido "s" r)]
      (spit (str (fs/path wt "c.txt")) "c\n")
      (land-copy! wt sealed)
      (is (= [] (change/onto-main! :nido "s")))
      (is (some? (not-empty (jj wt "log" "--no-graph" "-r" "main@origin & ::@" "-T" "commit_id"))))
      (is (= ["c.txt"] (map :path (:files (change/pending :nido "s")))) "the landed change is dropped, the newer edit stays")
      (is (= [] (change/onto-main! :nido "s")) "a worktree already on main is left alone"))))

(deftest a-conflicting-rejoin-stays-and-names-its-paths
  (with-wt [wt]
    (let [{r :rev} (change/pending :nido "s")
          sealed   (change/seal! :nido "s" r)]
      (spit (str (fs/path wt "a.txt")) "a, edited after the seal\n")
      ;; main gets the sealed change and then someone else rewrites a.txt
      (let [copy  (land-copy! wt sealed)
            other (str (fs/path (fs/parent wt) "other"))]
        (jj wt "workspace" "add" "--name" "other" "-r" copy other)
        (spit (str (fs/path other "a.txt")) "a, by someone else\n")
        (jj other "describe" "-m" "other")
        (jj other "bookmark" "set" "main" "-r" "@")
        (jj other "git" "push" "-b" "main"))
      (is (= ["a.txt"] (change/onto-main! :nido "s")))
      (is (= ["a.txt"] (:conflicts (change/pending :nido "s"))))
      (is (str/includes? (slurp (str (fs/path wt "a.txt"))) "edited after the seal")
          "the newer edit is a side of the conflict, not lost")
      (is (nil? (change/seal! :nido "s" (:rev (change/pending :nido "s")))) "a conflicted change is not sealed"))))

(deftest a-merge-with-nothing-of-its-own-is-sealed-as-itself
  (doseq [above? [false true]]
    (with-wt [wt]
      (let [a (rev wt "@")]
        (jj wt "new" "main@origin" "-m" "Write b")
        (spit (str (fs/path wt "b.txt")) "b\n")
        (let [b (rev wt "@")]
          (jj wt "new" a b "-m" "Join a and b")
          (let [merge (rev wt "@")]
            (when above? (jj wt "new"))
            (let [{r :rev} (change/pending :nido "s")
                  sealed   (change/seal! :nido "s" r)]
              (is (= merge sealed) (str "the merge, not its parents" (when above? ", under an empty working copy")))
              (is (= merge (rev wt "@-")) "the agent's next edits go on a change above it")
              (is (= #{"a.txt" "b.txt"} (set (map :path (:files (change/landing :nido "s" sealed)))))))))))))

(defn- fake-land!
  "A directory whose bb.edn's nido:land prints a line with no newline after a UTF-8 one, writes
   `started`, waits a second, then writes `finished` and exits 3."
  []
  (let [dir (fs/create-temp-dir {:prefix "publish-test"})]
    (spit (str (fs/path dir "bb.edn"))
          (pr-str {:tasks {'nido:land
                           (list 'do
                                 '(println "land · één")
                                 (list 'spit (str (fs/path dir "started")) "")
                                 '(Thread/sleep 1000)
                                 (list 'spit (str (fs/path dir "finished")) "")
                                 '(print "land last") '(flush)
                                 '(System/exit 3))}}))
    (str dir)))

(defn- wait-for [f ms]
  (loop [n 0] (cond (fs/exists? f) true (>= n ms) false :else (do (Thread/sleep 50) (recur (+ n 50))))))

(deftest publish-forwards-each-line-and-keeps-the-output
  (let [dir (fake-land!) lines (atom []) home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] dir)
                  core/nido-root  (constantly home)]
      (let [{:keys [exit log]} (change/publish! :p "s" "0123456789abcdef" #(swap! lines conj %))]
        (is (= 3 exit))
        (is (= ["land · één" "land last"] @lines) "the exit line is the output's, never a line of the landing")
        (is (= (str (fs/path home "publishes" "p" "s")) (str (fs/parent log))) "kept under the home, outside the worktree")
        (is (str/includes? (str (fs/file-name log)) "0123456789ab") "named for the revision it lands")
        (is (= ["land · één" "land last" "publish exited · 3"] (str/split-lines (slurp log)))
            "the whole output, then the exit its own session recorded")
        (is (= log (change/latest-output :p "s")))
        (is (= 3 (:exit (#'chat-change/read-outcome (str/split-lines (slurp log)))))
            "the exit line it writes is the one the chat reads an end from")))))

(deftest a-follower-that-throws-loses-its-line-not-the-landing
  (let [dir (fake-land!) lines (atom []) home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] dir)
                  core/nido-root  (constantly home)]
      (let [{:keys [exit log]} (binding [*err* (java.io.StringWriter.)]
                                 (change/publish! :p "s" "0123456789abcdef"
                                                  #(do (swap! lines conj %)
                                                       (when (= 1 (count @lines)) (throw (ex-info "bar gone" {}))))))]
        (is (= 3 exit) "the landing's own end is answered")
        (is (= ["land · één" "land last"] @lines) "and the lines after it are still followed")
        (is (fs/exists? log))))))

(deftest a-landing-whose-process-cannot-be-recorded-is-still-followed-to-its-end
  (let [dir (fake-land!) lines (atom []) home (str (fs/create-temp-dir {:prefix "publish-home"}))
        real @#'kept-run/record-path]
    (with-redefs [change/worktree      (fn [_ _] dir)
                  core/nido-root       (constantly home)
                  ;; A record that cannot be written: its directory is not there.
                  kept-run/record-path (fn [log] (str (fs/path (real log) "missing" "pid")))]
      (let [{:keys [exit log]} (change/publish! :p "s" "0123456789abcdef" #(swap! lines conj %))]
        (is (= 3 exit) "the landing had started, so its own end is answered, not a throw")
        (is (= ["land · één" "land last"] @lines))
        (is (str/ends-with? (slurp log) "publish exited · 3\n"))))))

(deftest a-start-that-throws-with-nothing-running-ends
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] home)
                  core/nido-root  (constantly home)
                  kept-run/start! (fn [_] (throw (ex-info "disk full" {})))]
      (is (= -1 (:exit (deref (future (change/publish! :p "s" "0123456789abcdef" (fn [_]))) 60000 nil)))))))

(deftest a-publish-whose-worktree-is-unknown-makes-no-output
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] (throw (ex-info "no such session" {})))
                  core/nido-root  (constantly home)]
      (is (thrown? Exception (change/publish! :p "s" "0123456789abcdef" (fn [_]))))
      (is (nil? (change/latest-output :p "s")) "so no output stands for a landing never started"))))

(defn- job-runner
  "A stand-in for the :publish Job runner the dashboard hands publish! in nido's runtime: runs the
   argv detached, its stdout going nowhere a publisher reads, and answers {:answer future}."
  [ran]
  (fn [argv {:keys [dir]}]
    (reset! ran {:argv argv :dir dir})
    {:answer (future (let [r @(p/process argv {:dir dir :out :string :err :string})]
                       {:answer :succeeded :exit (:exit r)}))}))

(deftest a-landing-run-as-a-job-writes-its-own-end-where-the-publisher-reads
  ;; r6 decision 3: the Job itself appends the landing's output and `publish exited · <code>` to the
  ;; kept file, so a dashboard that replaced the publisher reads how the landing ended.
  (let [dir (fake-land!) lines (atom []) ran (atom nil) home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] dir)
                  core/nido-root  (constantly home)]
      (let [{:keys [exit log]} (change/publish! :p "s" "0123456789abcdef" #(swap! lines conj %)
                                                {:job! (job-runner ran)})]
        (is (= 3 exit))
        (is (= ["land · één" "land last"] @lines))
        (is (= ["land · één" "land last" "publish exited · 3"] (str/split-lines (slurp log)))
            "the Job's own exit line, written by the Job")
        (is (= dir (:dir @ran)) "run in the session's worktree")
        (is (not-any? #(str/starts-with? % "NIDO_LANDING_JOB") (:argv @ran)) "not marked as the :landing Job, which it opens for its gate")
        (is (= ["bb" "nido:land" ":rev" "0123456789abcdef"] (take-last 4 (:argv @ran))))))))

(deftest a-landing-job-that-never-ran-is-an-end-the-publisher-writes
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] home)
                  core/nido-root  (constantly home)]
      (let [{:keys [exit log]} (change/publish! :p "s" "0123456789abcdef" (fn [_])
                                                {:job! (fn [_ _] {:answer (future {:answer :refused})})})]
        (is (= -1 exit))
        (is (str/ends-with? (str/trim (slurp log)) "publish exited · -1"))
        (is (str/includes? (slurp log) "the landing's Job did not run (refused)") "saying why")
        (is (not (str/includes? (slurp log) "may have pushed"))))
      (testing "though it was opened, and named beside its output: refused by the machine, or ended while it waited"
        (doseq [[a says] [[{:answer :not-started :refused :never-fits :because "it asks 40.0G and this host has 23.5G"}
                           "did not run (it asks 40.0G and this host has 23.5G)"]
                          [{:answer :ended :state :cancelled} "ended cancelled before its landing began"]]]
          (let [log (:log (change/publish! :p "s" "0123456789abcdef" (fn [_])
                                           {:job! (fn [_ {:keys [on-open]}]
                                                    (on-open {:stream "operator" :job "j1"})
                                                    {:answer (future a)})}))]
            (is (str/includes? (slurp log) says) (slurp log))
            (is (not (str/includes? (slurp log) "may have pushed")))))))))

(deftest a-landing-job-that-ended-without-recording-an-exit-may-have-pushed
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [change/worktree (fn [_ _] home)
                  core/nido-root  (constantly home)]
      (let [named (atom nil)
            {:keys [exit log]} (change/publish! :p "s" "0123456789abcdef" (fn [_])
                                                {:job! (fn [_ {:keys [on-open]}]
                                                         (on-open {:stream "operator" :job "j1"})
                                                         (reset! named (change/landing-job (change/latest-output :p "s")))
                                                         {:answer (future {:answer :ended :state :cancelled :outcome :cancelled})})})]
        (is (= -1 exit))
        (is (= {:stream "operator" :job "j1"} @named (change/landing-job log))
            "which Job it is is kept beside its output from the moment it is opened")
        (is (str/includes? (slurp log) "the landing's Job ended cancelled and recorded no exit: the landing may have pushed"))
        (is (not (str/includes? (#'chat-change/outcome-text (assoc (#'chat-change/read-outcome (str/split-lines (slurp log))) :log log))
                                "Nothing was pushed")))
        (testing "an end recorded once is not recorded again"
          (let [before (slurp log)]
            (change/record-job-end! log {:state :aborted :why "budget" :ran? true})
            (is (= before (slurp log)))))))))

(deftest a-landing-whose-output-no-longer-reads-still-ends-with-its-exit-and-path
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))
        lost (fn [a] (fn [_ _]
                       (let [log (change/latest-output :p "s")] (fs/delete log) (fs/create-dir log))
                       {:answer (future a)}))]
    (with-redefs [change/worktree (fn [_ _] home)
                  core/nido-root  (constantly home)]
      (doseq [[a exit] [[{:answer :succeeded :exit 0} 0] [{:answer :ended :outcome :failed :exit 3} 3]
                        [{:answer :ended :state :aborted} -1]]]
        (let [r (change/publish! :p "s" "0123456789abcdef" (fn [_]) {:job! (lost a)})]
          (is (= {:exit exit :log (change/latest-output :p "s")} r)))))))

(deftest an-output-whose-landing-named-no-job-has-none
  (is (nil? (change/landing-job "/nowhere/at/all.log"))))

(deftest a-session-keeps-its-newest-ten-outputs
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [core/nido-root (constantly home)]
      (is (nil? (change/latest-output :p "s")))
      (let [made (vec (for [i (range 12)]
                        (do (Thread/sleep 2) (#'change/new-output! :p "s" (format "%016x" i)))))]
        (is (= (subvec made 2) (mapv str (#'change/outputs :p "s"))) "the oldest go, at a publish's start")
        (is (= (peek made) (change/latest-output :p "s")))))))

(deftest a-publish-whose-output-cannot-be-kept-starts-nothing-and-names-no-path
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))
        started (atom false)]
    ;; A file where the outputs' directory would go: the directory cannot be made.
    (fs/create-dirs (fs/path home "publishes" "p"))
    (spit (str (fs/path home "publishes" "p" "s")) "")
    (with-redefs [core/nido-root  (constantly home)
                  change/worktree (fn [_ _] home)
                  p/process       (fn [& _] (reset! started true) nil)]
      (let [e (try (change/publish! :p "s" "0123456789abcdef" (fn [_])) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e) "it throws")
        (is (not (str/includes? (ex-message e) home)) "naming no path")
        (is (not @started) "and starts no landing")))))

(deftest a-landing-outlives-the-process-that-published-it
  (testing "the dashboard a landing ends is its publisher: ending it does not end the landing"
    (let [dir (fake-land!)
          cp  (str/join ":" [(str/trim (:out (p/sh "bb" "print-deps" "--format" "classpath"))) "src"])
          home (str (fs/create-temp-dir {:prefix "publish-home"}))
          publisher (p/process ["bb" "-cp" cp "-e"
                                (pr-str (list 'do '(require 'nido.session.change 'nido.platform.core
                                                            'nido.platform.launch 'nido.platform.enclosure)
                                              ;; The publisher's composition root, as the dashboard's binds it.
                                              '(alter-var-root #'nido.platform.launch/*recorder*
                                                               (constantly {:owner (fn [_] {:recorded :committed :position 1 :committed-at 0})}))
                                              '(alter-var-root #'nido.platform.launch/*operator*
                                                               (constantly #(nido.platform.enclosure/make {:kind :operator :id "operator:clutch"} :operator {})))
                                              (list 'alter-var-root '#'nido.session.change/worktree
                                                    (list 'constantly (list 'constantly dir)))
                                              (list 'alter-var-root '#'nido.platform.core/nido-root
                                                    (list 'constantly (list 'constantly home)))
                                              '(nido.session.change/publish! :p "s" "rev" println)))]
                               {:out :discard :err :discard})]
      (is (wait-for (fs/path dir "started") 60000) "the landing started")
      (p/destroy publisher)
      (deref publisher 10000 nil)
      (is (not (p/alive? publisher)) "its publisher has ended")
      (is (wait-for (fs/path dir "finished") 10000) "and the landing ran on to its end")
      (let [log (with-redefs [core/nido-root (constantly home)] (change/latest-output :p "s"))
            deadline (+ (System/currentTimeMillis) 10000)]
        (while (and (not (str/includes? (slurp log) "publish exited")) (< (System/currentTimeMillis) deadline))
          (Thread/sleep 50))
        (is (str/ends-with? (slurp log) "publish exited · 3\n")
            "and its own session recorded its exit, with no publisher left to")))))

(defn- exit-recorded
  "The exit code `log`'s last line records, or nil when it records none."
  [log]
  (some->> (last (str/split-lines (slurp log))) (re-find #"^publish exited · (-?\d+)$") second parse-long))

(deftest every-way-a-landing-ends-records-an-end
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (testing "a bb the wrapper cannot launch"
      ;; A PATH that holds python3 and no bb.
      (let [bin (fs/create-temp-dir {:prefix "publish-bin"})]
        (fs/create-sym-link (fs/path bin "python3") (fs/which "python3"))
        (with-redefs [core/nido-root   (constantly home)
                      change/worktree  (fn [_ _] (str (fake-land!)))
                      clutch/child-env (constantly {"PATH" (str bin)})]
          (let [{:keys [log]} (change/publish! :p "s" "aaaaaaaaaaaaaaaa" (fn [_]))]
          (is (= -1 (exit-recorded log)) (slurp log))
            (is (str/includes? (slurp log) "could not be started"))))))
    (testing "a landing whose Owner the core does not hold never runs"
      (with-redefs [core/nido-root  (constantly home)
                    change/worktree (fn [_ _] (str (fake-land!)))]
        (binding [launch/*recorder* {:owner (fn [_] {:recorded :refused :reason :owner-not-held})}]
          (let [{:keys [log]} (change/publish! :p "s" "bbbbbbbbbbbbbbbb" (fn [_]))]
            (is (= -1 (exit-recorded log)) (slurp log))))))
    (testing "a wrapper that is signalled while its landing runs"
      (let [dir  (fake-land!)
            proc (promise)
            real kept-run/start!]
        (with-redefs [core/nido-root  (constantly home)
                      change/worktree (fn [_ _] dir)
                      kept-run/start! (fn [spec] (let [r (real spec)] (deliver proc r) r))]
          (let [run (future (change/publish! :p "s" "cccccccccccccccc" (fn [_])))]
            (is (wait-for (fs/path dir "started") 60000))
            (enclosure/end! launch/call! (:enclosure @proc))
            (let [{:keys [log]} (deref run 20000 nil)]
              (is (some? log))
              (is (some? (exit-recorded log)) (slurp log)))))))))

(deftest an-output-is-named-for-the-instant-it-started
  ;; Named in a local time, a fall-back would sort a later publish before an earlier one.
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))
        tz   (java.util.TimeZone/getDefault)]
    (try
      (java.util.TimeZone/setDefault (java.util.TimeZone/getTimeZone "GMT+05:00"))
      (with-redefs [core/nido-root (constantly home)]
        (let [before (java.time.Instant/now)
              f      (#'change/new-output! :p "s" "0123456789abcdef")
              stamp  (subs (str (fs/file-name f)) 0 15)
              utc    #(.format (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss")
                                          java.time.ZoneOffset/UTC) %)]
          (is (<= (compare (utc before) stamp) 0) f)
          (is (<= (compare stamp (utc (java.time.Instant/now))) 0) f)))
      (finally (java.util.TimeZone/setDefault tz)))))

(deftest an-output-that-cannot-be-pruned-does-not-stop-the-publish
  (let [home (str (fs/create-temp-dir {:prefix "publish-home"}))]
    (with-redefs [core/nido-root (constantly home)]
      (dotimes [i 10] (Thread/sleep 1) (#'change/new-output! :p "s" (format "%016x" i)))
      (with-redefs [fs/delete-if-exists (fn [_] (throw (java.io.IOException. "busy")))]
        (let [f (#'change/new-output! :p "s" "ffffffffffffffff")]
          (is (= f (change/latest-output :p "s")) "the file is made, and is the newest"))))))

(deftest a-signal-before-the-landing-is-held-waits-for-its-exit
  ;; The signal lands as Popen returns, before the wrapper holds the landing's handle.
  (let [dir  (fs/create-temp-dir {:prefix "publish-signal"})
        log  (str (fs/path dir "out.log"))
        hook (str "import subprocess,os,signal\n"
                  "_P=subprocess.Popen\n"
                  "class P(_P):\n"
                  "  def __init__(s,*a,**k):\n"
                  "    _P.__init__(s,*a,**k)\n"
                  "    os.kill(os.getpid(),signal.SIGTERM)\n"
                  "subprocess.Popen=P\n")
        _    (spit log "")
        r    @(p/process ["python3" "-c" (str hook @#'kept-run/keeper) log "publish" (str dir) "{}" "--"
                          "sh" "-c" "sleep 1; echo late; exit 4"]
                         {:out :append :out-file (fs/file log) :err :out})]
    ;; Long enough for a landing left running to print after the line.
    (Thread/sleep 1500)
    (let [lines (str/split-lines (slurp log))]
      (is (re-find #"^publish exited · " (str (last lines))) (str "nothing follows the exit line: " (pr-str lines)))
      (is (not= "publish exited · -1" (last lines)) "the landing started, and its exit is the one recorded")
      (is (not (p/alive? r))))))

(deftest publishing-acts-for-the-clutch-that-asks-for-it
  ;; bb nido:land runs in the session's worktree, outside the home: it is handed the clutch.
  (let [dir  (fake-land!)
        opts (atom nil)
        real kept-run/start!]
    (with-redefs [clutch/current               (constantly [:clutch {:name "m" :home "/tmp/x-m" :machine "/tmp/x"}])
                  core/nido-root               (constantly (str (fs/create-temp-dir {:prefix "publish-home"})))
                  change/worktree              (fn [_ _] dir)
                  kept-run/start!              (fn [spec]
                                                 (when (some #{"nido:land"} (:argv spec)) (reset! opts spec))
                                                 (real spec))]
      (is (= 3 (:exit (change/publish! :p "s" "abc" (fn [_])))))
      (is (= {"NIDO_HOME" "/tmp/x-m" "NIDO_MACHINE" "/tmp/x"} (:env @opts)))
      (is (= :operator (get-in @opts [:enclosure :class])) "in its clutch's operator Enclosure"))))

;; ── rebasing onto a named commit, and undoing it ─────────────────────────────

(defn- move-main!
  "Another workspace pushes a commit to origin's main writing `path` with `text`; answers it."
  [wt path text]
  (let [other (str (fs/path (fs/parent wt) (str "mover-" (random-uuid))))]
    (jj wt "workspace" "add" "--name" (str (fs/file-name other)) "-r" "main@origin" other)
    (spit (str (fs/path other path)) text)
    (jj other "describe" "-m" (str "main writes " path))
    (jj other "bookmark" "set" "main" "-r" "@")
    (jj other "git" "push" "-b" "main")
    (rev other "@")))

(defmacro with-home [[home] & body]
  `(let [~home (str (fs/create-temp-dir {:prefix "rebase-home"}))]
     (try (with-redefs [core/nido-root (constantly ~home)] ~@body)
          (finally (fs/delete-tree ~home)))))

(deftest holds-answers-whether-the-working-copy-contains-a-commit
  (with-wt [wt]
    (with-home [_]
      (is (:holds? (change/holds? :nido "s" (rev wt "main@origin"))) "its base is held")
      (let [m (move-main! wt "m.txt" "m\n")]
        (is (not (:holds? (change/holds? :nido "s" m))) "a newer main is not")
        (change/rebase-onto! :nido "s" m)
        (is (:holds? (change/holds? :nido "s" m)) "until it is rebased onto it")))))

(deftest a-rebase-onto-a-named-commit-moves-the-arc-there
  (with-wt [wt]
    (with-home [_]
      (let [m1 (move-main! wt "m.txt" "m\n")
            m2 (move-main! wt "n.txt" "n\n")]
        (is (= {:conflicts []} (change/rebase-onto! :nido "s" m1)))
        (is (= m1 (rev wt "@-")) "onto the commit named, not origin's newer main")
        (is (not (:holds? (change/holds? :nido "s" m2))))
        (is (fs/exists? (fs/path wt "a.txt")) "the arc's own work stays")))))

(deftest a-conflict-in-a-layer-above-the-working-copy-is-named
  (with-wt [wt]
    (with-home [_]
      (let [layer (rev wt "@")]
        (jj wt "new")
        (spit (str (fs/path wt "b.txt")) "b\n")
        (jj wt "describe" "-m" "Write b")
        (jj wt "edit" layer)
        (let [m (move-main! wt "b.txt" "b, by main\n")]
          (is (= {:conflicts ["b.txt"]} (change/rebase-onto! :nido "s" m)) "the upper layer's conflict is named")
          (is (= {:conflicts ["b.txt"]} (change/rebase-onto! :nido "s" m)) "and still named once the commit is held"))))))

(deftest an-abandoned-rebase-returns-the-arc-to-its-commits
  (with-wt [wt]
    (with-home [_]
      (let [before (rev wt "@")
            m      (move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m)) "a conflict is named")
        (is (= {:restored m} (change/abandon-rebase! :nido "s")) "restored, naming the commit tried")
        (is (= before (rev wt "@")) "the working copy is its old commit again")
        (is (= "a\n" (slurp (str (fs/path wt "a.txt")))))
        (is (= "" (jj wt "log" "--no-graph" "-r" "conflicts()" "-T" "commit_id")) "no conflicted commit is left")
        (is (= "" (jj wt "log" "--no-graph" "-r" "divergent()" "-T" "commit_id")) "nor a divergent copy")
        (let [again (change/abandon-rebase! :nido "s")]
          (is (:failed again) "a rebase is abandoned once")
          (is (= m (:abandoned again)) "and the commit it tried is still named"))))))

(deftest an-abandoned-rebase-brings-back-the-arc-s-bookmarks-and-layers-above-the-working-copy
  (with-wt [wt]
    (with-home [_]
      (jj wt "bookmark" "create" "layer-a" "-r" "@")
      (let [layer (rev wt "@")]
        (jj wt "new")
        (spit (str (fs/path wt "b.txt")) "b\n")
        (jj wt "describe" "-m" "Write b")
        (jj wt "bookmark" "create" "layer-b" "-r" "@")
        (let [above (rev wt "@")]
          (jj wt "edit" layer)
          (change/rebase-onto! :nido "s" (move-main! wt "m.txt" "m\n"))
          (change/abandon-rebase! :nido "s")
          (is (= layer (rev wt "@")))
          (is (= layer (rev wt "layer-a")) "the working copy's bookmark is back on it")
          (is (= above (rev wt "layer-b")) "the layer above the working copy is its old commit again")
          (is (= "" (jj wt "log" "--no-graph" "-r" "divergent()" "-T" "commit_id")) "no copy is left")
          (is (= "" (jj wt "log" "--no-graph" "-r" "bookmarks(glob:\"nido-*\")" "-T" "commit_id"))
              "no bookmark of the undo's own is left"))))))

(deftest an-abandoned-rebase-leaves-a-commit-another-workspace-stacked-on-the-arc
  (with-wt [wt]
    (with-home [_]
      (let [m     (move-main! wt "m.txt" "m\n")
            _     (change/rebase-onto! :nido "s" m)
            other (str (fs/path (fs/parent wt) "stacker"))]
        (jj wt "workspace" "add" "--name" "stacker" "-r" "@" other)
        (spit (str (fs/path other "s.txt")) "s\n")
        (jj other "describe" "-m" "stacked on the arc")
        (let [theirs (rev other "@")
              parent (rev other "@-")]
          (change/abandon-rebase! :nido "s")
          (is (= theirs (rev other "@")) "the other workspace's commit is neither abandoned nor moved")
          (is (= parent (rev other "@-")) "and still stands where it stood"))))))

(deftest an-abandoned-rebase-brings-back-the-layer-above-under-another-workspace-s-commit
  ;; [rebase-is-undoable]: another workspace stacking on the rebased upper layer keeps that layer's
  ;; rewrite alive, and the undo still brings back the arc's own layer above the working copy
  (with-wt [wt]
    (with-home [_]
      (let [layer (rev wt "@")]
        (jj wt "new")
        (spit (str (fs/path wt "b.txt")) "b\n")
        (jj wt "describe" "-m" "Write b")
        (jj wt "bookmark" "create" "layer-b" "-r" "@")
        (let [above (rev wt "@")
              other (str (fs/path (fs/parent wt) "upper"))]
          (jj wt "edit" layer)
          (let [m (move-main! wt "m.txt" "m\n")]
            (change/rebase-onto! :nido "s" m)
            (jj wt "workspace" "add" "--name" "upper" "-r" "layer-b" other)
            (spit (str (fs/path other "s.txt")) "s\n")
            (jj other "describe" "-m" "stacked on the rebased upper layer")
            (let [theirs (rev other "@")
                  parent (rev other "@-")]
              (is (= {:restored m} (change/abandon-rebase! :nido "s")))
              (is (= layer (rev wt "@")) "the working copy is its old commit again")
              (is (= above (rev wt (str "visible_heads() & " above)))
                  "the layer above the working copy is its old commit again, visible")
              (is (= above (rev wt "layer-b")) "and its bookmark is back on it")
              (is (= theirs (rev other "@")) "the other workspace's commit is neither abandoned nor moved")
              (is (= parent (rev other "@-")) "and still stands where it stood"))))))))

(deftest an-abandoned-rebase-gives-back-a-workspace-already-stacked-on-the-arc
  (with-wt [wt]
    (with-home [_]
      (let [other (str (fs/path (fs/parent wt) "carried"))]
        (jj wt "workspace" "add" "--name" "carried" "-r" "@" other)
        (spit (str (fs/path other "s.txt")) "s\n")
        (jj other "describe" "-m" "stacked on the arc before the rebase")
        (let [theirs (rev other "@")
              parent (rev other "@-")]
          (change/rebase-onto! :nido "s" (move-main! wt "m.txt" "m\n"))
          (change/abandon-rebase! :nido "s")
          (is (= theirs (rev other "@")) "the other workspace is back on the commit it had")
          (is (= parent (rev other "@-")) "standing where it stood")
          (is (= "s\n" (slurp (str (fs/path other "s.txt")))) "its work is kept")
          (is (= "" (jj wt "log" "--no-graph" "-r" "divergent()" "-T" "commit_id")) "no copy is left"))))))

(deftest an-abandoned-rebase-changes-no-other-workspace
  (with-wt [wt]
    (with-home [_]
      (let [other (str (fs/path (fs/parent wt) "bystander"))]
        (jj wt "workspace" "add" "--name" "bystander" "-r" "main@origin" other)
        (spit (str (fs/path other "x.txt")) "x\n")
        (jj other "describe" "-m" "bystander's work")
        (let [theirs (rev other "@")
              m      (move-main! wt "m.txt" "m\n")]
          (change/rebase-onto! :nido "s" m)
          (change/abandon-rebase! :nido "s")
          (is (= theirs (rev other "@")) "another workspace's working copy is untouched"))))))

(defn- git [dir & args] (apply sh! dir "git" args))

(defn- build-git-repo!
  "At `root`: a bare origin and a plain git clone `wt` on a branch with one commit writing a.txt
   above main."
  [root]
  (let [bare (str (fs/path root "origin.git"))
        seed (str (fs/path root "seed"))
        wt   (str (fs/path root "wt"))]
    (sh! root "git" "init" "--bare" "-q" "-b" "main" bare)
    (sh! root "git" "init" "-q" "-b" "main" seed)
    (spit (str (fs/path seed "base.txt")) "base\n")
    (git seed "add" ".")
    (git seed "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "base")
    (git seed "remote" "add" "origin" bare)
    (git seed "push" "-q" "origin" "main")
    (sh! root "git" "clone" "-q" bare wt)
    (git wt "checkout" "-q" "-b" "work")
    (spit (str (fs/path wt "a.txt")) "a\n")
    (git wt "add" ".")
    (git wt "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "Write a")))

(defn- git-move-main! [wt path text]
  (let [seed (str (fs/path (fs/parent wt) "seed"))]
    (git seed "pull" "-q" "origin" "main")
    (spit (str (fs/path seed path)) text)
    (git seed "add" ".")
    (git seed "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" (str "main writes " path))
    (git seed "push" "-q" "origin" "main")
    (git seed "rev-parse" "HEAD")))

(defmacro with-git-wt [[wt] & body]
  `(let [~wt (str (fs/path (repos/copy! ::git-repo build-git-repo!) "wt"))]
     (try
       (with-redefs [change/worktree (fn [_# _#] ~wt)]
         ~@body)
       (finally (fs/delete-tree (fs/parent ~wt))))))

(deftest a-git-worktree-is-rebased-and-the-rebase-undone
  (with-git-wt [wt]
    (with-home [_]
      (let [before (git wt "rev-parse" "HEAD")
            m      (git-move-main! wt "m.txt" "m\n")]
        (is (not (:holds? (change/holds? :nido "s" m))) "fetched, and not yet held")
        (is (= {:conflicts []} (change/rebase-onto! :nido "s" m)))
        (is (:holds? (change/holds? :nido "s" m)))
        (is (= m (git wt "rev-parse" "HEAD~1")))
        (change/abandon-rebase! :nido "s")
        (is (= before (git wt "rev-parse" "HEAD")) "back on its old commit")))
    (with-home [_]
      (let [before (git wt "rev-parse" "HEAD")
            m      (git-move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m)) "a conflict stops the rebase and is named")
        (change/abandon-rebase! :nido "s")
        (is (= before (git wt "rev-parse" "HEAD")))
        (is (= "a\n" (slurp (str (fs/path wt "a.txt")))))))))

(deftest a-git-conflict-is-named-by-its-path-on-disk
  ;; git quotes a path holding a quote, a tab or a non-ASCII byte in its line output; the answer
  ;; names the file itself [rebase-answers-its-own-conflicts]
  (with-git-wt [wt]
    (with-home [_]
      (let [path "é \"q\"\tx.txt"]
        (spit (str (fs/path wt path)) "ours\n")
        (git wt "add" ".")
        (git wt "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "Write the odd path")
        (let [m (git-move-main! wt path "theirs\n")]
          (is (= {:conflicts [path]} (change/rebase-onto! :nido "s" m)))
          (change/abandon-rebase! :nido "s"))))))

(deftest an-abandoned-git-rebase-keeps-the-uncommitted-edits
  (with-git-wt [wt]
    (doseq [[label path] [["a clean rebase" "m.txt"] ["a conflicted rebase" "a.txt"]]]
      (with-home [_]
        (spit (str (fs/path wt "base.txt")) "base, staged\n")
        (git wt "add" "base.txt")
        (spit (str (fs/path wt "base.txt")) "base, staged, then edited\n")
        (let [before (git wt "rev-parse" "HEAD")
              m      (git-move-main! wt path (str label "\n"))
              r      (change/rebase-onto! :nido "s" m)]
          (if (= "m.txt" path)
            (is (= {:restored m} (change/abandon-rebase! :nido "s")) (str label ": answers the commit tried"))
            (is (:failed r) (str label ": is undone by the rebase itself, holding the edits aside")))
          (is (= before (git wt "rev-parse" "HEAD")) label)
          (is (= "base, staged, then edited\n" (slurp (str (fs/path wt "base.txt"))))
              (str label ": the working tree's edit is back"))
          (is (= "base, staged" (git wt "show" ":base.txt")) (str label ": and the index's"))
          (is (= "" (git wt "stash" "list")) (str label ": the shared stash list is untouched")))))))

(deftest a-git-rebase-under-way-keeps-its-record-whatever-is-asked-next
  (with-git-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "u.txt")) "edited\n")
      (let [before (git wt "rev-parse" "HEAD")
            m2     (git-move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m2)))
        (spit (str (fs/path wt "a.txt")) "resolved\n")
        (git wt "add" "a.txt")
        (let [m3 (git-move-main! wt "n.txt" "n\n")]
          (is (:failed (change/rebase-onto! :nido "s" m3))
              "a new rebase is refused while one is under way")
          (is (= {:restored m2} (change/abandon-rebase! :nido "s")) "the undo is still the first rebase's")
          (is (= before (git wt "rev-parse" "HEAD")) "back on the arc before it")
          (is (= "edited\n" (slurp (str (fs/path wt "u.txt")))) "with its edits"))))))

(deftest a-git-rebase-resolved-and-not-continued-answers-no-path
  ;; [rebase-answers-its-own-conflicts]: nothing but a conflicted path is answered as one
  (with-git-wt [wt]
    (with-home [_]
      (let [m (git-move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m)))
        (spit (str (fs/path wt "a.txt")) "resolved\n")
        (git wt "add" "a.txt")
        (is (:failed (change/rebase-onto! :nido "s" m)) "stopped part-way, it is no rebase onto the commit yet")
        (is (= {:restored m} (change/abandon-rebase! :nido "s")))))))

(deftest a-conflicted-git-rebase-holding-tracked-edits-aside-is-undone
  ;; [uncommitted-work-survives-the-rebase]: git's autostash is neither the working copy nor a path
  (with-git-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "base.txt")) "edited\n")
      (let [before (git wt "rev-parse" "HEAD")
            m      (git-move-main! wt "a.txt" "a, by main\n")]
        (let [r (change/rebase-onto! :nido "s" m)]
          (is (re-find #"conflicts in a.txt" (:failed r)))
          (is (= ["a.txt"] (:put-back r)) "the conflicted paths, the arc being back"))
        (is (= before (git wt "rev-parse" "HEAD")))
        (is (= "edited\n" (slurp (str (fs/path wt "base.txt")))) "the edit is in the working copy")
        (is (= "" (git wt "stash" "list")))))))

(deftest a-git-rebase-git-refuses-is-no-rebase
  (with-git-wt [wt]
    (with-home [_]
      (let [m (git-move-main! wt "n.txt" "n, by main\n")]
        (spit (str (fs/path wt "n.txt")) "untracked\n")
        (is (:failed (change/rebase-onto! :nido "s" m))
            "a rebase that never started is not answered as one without conflicts")
        (is (not (:holds? (change/holds? :nido "s" m))))
        (is (:failed (change/abandon-rebase! :nido "s"))
            "and it leaves no record of a rebase to undo")))))

(deftest a-conflicted-path-holding-a-space-is-named-whole
  (with-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "my notes.txt")) "mine\n")
      (let [m (move-main! wt "my notes.txt" "main's\n")]
        (is (= {:conflicts ["my notes.txt"]} (change/rebase-onto! :nido "s" m)))))))

(deftest a-conflicted-path-beginning-with-a-space-is-named-as-it-is
  (with-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt " lead.txt")) "mine\n")
      (let [m (move-main! wt " lead.txt" "main's\n")]
        (is (= {:conflicts [" lead.txt"]} (change/rebase-onto! :nido "s" m)))))))

(deftest a-rebase-answers-the-conflicts-of-every-commit-of-the-arc
  (with-wt [wt]
    (with-home [_]
      (jj wt "new")
      (spit (str (fs/path wt "b.txt")) "b\n")
      (jj wt "describe" "-m" "Write b")
      (let [_  (move-main! wt "a.txt" "a, by main\n")
            m2 (move-main! wt "b.txt" "b, by main\n")]
        (is (= #{"a.txt" "b.txt"} (set (:conflicts (change/rebase-onto! :nido "s" m2)))))
        (spit (str (fs/path wt "a.txt")) "a, resolved above\n")
        (is (= #{"a.txt" "b.txt"} (set (:conflicts (change/rebase-onto! :nido "s" m2))))
            "a.txt resolved in the working copy is still conflicted in the commit below it")))))

(deftest a-rebase-onto-a-held-commit-only-reads-what-is-left
  (with-wt [wt]
    (with-home [_]
      (let [before (rev wt "@")
            m      (move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m)))
        (let [after (rev wt "@")]
          (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m)) "the conflict still left is answered")
          (is (= after (rev wt "@")) "and nothing is rebased again"))
        (change/abandon-rebase! :nido "s")
        (is (= before (rev wt "@")) "the abandon point is still the arc before the first rebase")))))

(deftest a-failure-is-answered-never-thrown
  ;; [rebase-is-undoable]: each of the three names a failure in what it answers
  (with-home [_]
    (with-redefs [change/worktree (fn [_ _] "/nonexistent/nido-worktree")]
      (is (string? (:failed (change/holds? :nido "s" "abc"))) "holds?, when the worktree cannot be read")
      (is (string? (:failed (change/rebase-onto! :nido "s" "abc"))) "rebase-onto!, likewise")
      (is (string? (:failed (change/abandon-rebase! :nido "s"))) "abandon-rebase!, with no rebase recorded")))
  (with-wt [wt]
    (with-home [_]
      (let [before (rev wt "@")]
        (is (re-find #"not known" (:failed (change/rebase-onto! :nido "s" "0123456789abcdef0123456789abcdef01234567")))
            "a commit not found, even after a fetch")
        (is (= before (rev wt "@")) "and nothing changed")))))

(deftest a-new-rebase-is-refused-while-an-earlier-one-s-conflicts-remain
  (with-wt [wt]
    (with-home [_]
      (let [before (rev wt "@")
            m1     (move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1)))
        (let [rebased (rev wt "@")
              m2      (move-main! wt "n.txt" "n\n")
              r       (change/rebase-onto! :nido "s" m2)]
          (is (re-find #"still holds conflicts in a\.txt" (str (:failed r))) "refused, naming what is left")
          (is (re-find #"abandon" (:failed r)) "and the way out")
          (is (= rebased (rev wt "@")) "changing nothing")
          (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1))
              "a rebase onto the commit it holds still reads what is left")
          (is (= {:restored m1} (change/abandon-rebase! :nido "s")) "the record kept is the earlier rebase's")
          (is (= before (rev wt "@")) "so the undo reaches the arc before it, unresolved")
          (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m2))
              "once abandoned, the next rebase runs — onto m2, which holds m1's a.txt too")
          (is (:holds? (change/holds? :nido "s" m2))))))))

(deftest a-new-rebase-runs-once-the-earlier-one-s-conflicts-are-resolved
  (with-wt [wt]
    (with-home [_]
      (let [m1 (move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1)))
        (spit (str (fs/path wt "a.txt")) "a, resolved\n")
        (let [m2 (move-main! wt "n.txt" "n\n")]
          (is (= {:conflicts []} (change/rebase-onto! :nido "s" m2)))
          (is (:holds? (change/holds? :nido "s" m2))))))))

(deftest conflicts-of-other-work-on-main-do-not-stop-an-arc-moved-past-the-recorded-main
  ;; [others-conflicts-stop-no-rebase]: the arc is moved by hand onto a newer main than the one
  ;; recorded, so main's own commits lie between that one and the working copy
  (with-wt [wt]
    (with-home [_]
      (let [main! (fn [path text] (move-main! wt path text) (rev wt "main@origin"))
            m1    (main! "m.txt" "m\n")
            _     (is (= {:conflicts []} (change/rebase-onto! :nido "s" m1)))
            m2    (main! "n.txt" "n\n")
            _     (jj wt "rebase" "-b" "@" "-d" m2)
            at    (rev wt "@")]
        ;; somebody else's commit on that main, no workspace on it, conflicted by its own rebase
        (jj wt "new" m1)
        (spit (str (fs/path wt "n.txt")) "n, by another\n")
        (jj wt "describe" "-m" "Another's work")
        (let [other (rev wt "@")]
          (jj wt "edit" at)
          (jj wt "rebase" "-r" other "-d" m2))
        (is (seq (rev wt "conflicts()")) "the other work holds a conflict")
        (let [m3 (main! "o.txt" "o\n")]
          (is (= {:conflicts []} (change/rebase-onto! :nido "s" m3)))
          (is (:holds? (change/holds? :nido "s" m3))))))))

(deftest only-the-arc-s-own-commits-count-as-its-conflicts
  ;; [rebase-is-undoable]: a commit another workspace's working copy stands on is that workspace's,
  ;; and so are its conflicts
  (with-wt [wt]
    (with-home [_]
      (let [other (str (fs/path (fs/parent wt) "stacker"))]
        (jj wt "workspace" "add" "--name" "stacker" "-r" "@" other)
        (spit (str (fs/path other "b.txt")) "b\n")
        (jj other "describe" "-m" "stacked on the arc, writing b")
        (let [m1 (move-main! wt "b.txt" "b, by main\n")]
          (is (= {:conflicts []} (change/rebase-onto! :nido "s" m1))
              "the stacked commit's conflict is not the arc's")
          (is (not= "" (jj wt "log" "--no-graph" "-r" "conflicts()" "-T" "commit_id"))
              "though the rebase carried it along, conflicted")
          (is (= {:conflicts []} (change/rebase-onto! :nido "s" m1)) "nor once the commit is held")
          (let [m2 (move-main! wt "n.txt" "n\n")]
            (is (= {:conflicts []} (change/rebase-onto! :nido "s" m2))
                "and it does not hold the arc's next rebase")))))))

(deftest a-conflict-below-the-working-copy-in-another-workspace-s-commit-is-not-the-arc-s
  ;; [rebase-is-undoable]: the exclusion holds below the working copy as above it — a commit the
  ;; arc's working copy sits on that is another workspace's working-copy commit is that workspace's
  (with-wt [wt]
    (with-home [_]
      (let [other (str (fs/path (fs/parent wt) "below"))
            a     (rev wt "@")]
        (jj wt "workspace" "add" "--name" "below" "-r" "@" other)
        (jj other "edit" a)
        (jj wt "new" "-m" "the arc's own layer")
        (let [m1 (move-main! wt "a.txt" "a, by main\n")]
          (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1))
              "the working copy inherits the conflict, and it is the arc's own")
          (spit (str (fs/path wt "a.txt")) "a, resolved\n")
          (is (not= "" (jj wt "log" "--no-graph" "-r" "(::@ ~ @) & conflicts()" "-T" "commit_id"))
              "the commit below, another workspace's, still holds its conflict")
          (is (= {:conflicts []} (change/rebase-onto! :nido "s" m1))
              "once resolved in the working copy, none is left in the arc's own commits")
          (let [m2 (move-main! wt "n.txt" "n\n")]
            (is (= {:conflicts []} (change/rebase-onto! :nido "s" m2))
                "and the other workspace's conflict does not hold the arc's next rebase")))))))

(deftest the-arc-s-own-commit-under-another-workspace-s-is-still-the-arc-s
  ;; [rebase-is-undoable]: only the commit another workspace's working copy stands on is that
  ;; workspace's — the arc's own commit beneath it, conflicted by main, stays the arc's
  (with-wt [wt]
    (with-home [_]
      (let [other (str (fs/path (fs/parent wt) "stacked"))]
        (jj wt "workspace" "add" "--name" "stacked" "-r" "@" other)
        (spit (str (fs/path other "b.txt")) "b\n")
        (jj other "describe" "-m" "stacked on the arc's working copy")
        (let [m1 (move-main! wt "a.txt" "a, by main\n")]
          (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1))
              "the working copy's own conflict is named though another workspace stands above it")
          (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1)) "and once the commit is held")
          (let [m2 (move-main! wt "n.txt" "n\n")]
            (is (re-find #"still holds conflicts in a\.txt" (str (:failed (change/rebase-onto! :nido "s" m2))))
                "and it holds the arc's next rebase, keeping the undo")))))))

(deftest a-working-copy-recorded-at-a-path-is-the-one-acted-on
  ;; a unit's recorded cwd — an adopted checkout outside the worktrees dir included — is its working
  ;; copy: never rebuilt from the session's name
  (let [wt (repo!)]
    (try
      (with-home [_]
        (let [s {:name "not-under-the-worktrees-dir" :path wt}]
          (is (= {:holds? true} (change/holds? :nido s (rev wt "main@origin"))))
          (let [m (move-main! wt "m.txt" "m\n")]
            (is (= {:conflicts []} (change/rebase-onto! :nido s m)))
            (is (:holds? (change/holds? :nido s m)) "the rebase was made in that working copy")
            (is (= {:restored m} (change/abandon-rebase! :nido s)))
            (is (false? (:holds? (change/holds? :nido s m))) "and undone there"))))
      (finally (fs/delete-tree (fs/parent wt))))))

(deftest two-working-copies-of-one-name-keep-their-own-undo
  ;; [rebase-is-undoable]: the record of a rebase is the working copy's, never shared by name
  (let [wt1 (repo!) wt2 (repo!)]
    (try
      (with-home [_]
        (let [s1 {:name "work" :path wt1} s2 {:name "work" :path wt2}
              b1 (rev wt1 "@") b2 (rev wt2 "@")
              m1 (move-main! wt1 "m.txt" "m\n")
              m2 (move-main! wt2 "n.txt" "n\n")]
          (is (= {:conflicts []} (change/rebase-onto! :nido s1 m1)))
          (is (= {:conflicts []} (change/rebase-onto! :nido s2 m2)))
          (is (= m1 (:onto (change/rebase-standing :nido s1))))
          (is (= {:restored m1} (change/abandon-rebase! :nido s1)) "the first's own rebase is undone")
          (is (= b1 (rev wt1 "@")) "back on the commit it had")
          (is (nil? (:onto (change/rebase-standing :nido s1))))
          (is (= {:onto m2 :tried m2} (change/rebase-standing :nido s2)) "the second's record is untouched")
          (is (= {:restored m2} (change/abandon-rebase! :nido s2)))
          (is (= b2 (rev wt2 "@")))))
      (finally (fs/delete-tree (fs/parent wt1)) (fs/delete-tree (fs/parent wt2))))))

(deftest holds-without-a-fetch-answers-from-local-evidence
  ;; a commit the repository does not know is one the working copy does not hold — answered even
  ;; when the fetch that would learn it fails
  (with-wt [wt]
    (let [unknown "0123456789abcdef0123456789abcdef01234567"]
      (jj wt "git" "remote" "set-url" "origin" (str (fs/path (fs/parent wt) "gone.git")))
      (is (:failed (change/holds? :nido "s" unknown)) "the fetching read fails on the unreachable origin")
      (is (= {:holds? false} (change/holds? :nido "s" unknown {:fetch? false})))
      (is (= {:holds? true} (change/holds? :nido "s" (rev wt "@-") {:fetch? false}))))))

(deftest every-attempt-keeps-the-commit-it-tried
  ;; [rebase-recorded-by-the-unit]: a failure is recorded onto the commit an attempt tried, so what
  ;; was tried is kept however the attempt ends — never read back from the main owed now
  (with-wt [wt]
    (with-home [_]
      (is (= {:onto nil :tried nil} (change/rebase-standing :nido "s")) "nothing tried yet")
      (let [m1 (move-main! wt "a.txt" "a, by main\n")]
        (is (= {:conflicts ["a.txt"]} (change/rebase-onto! :nido "s" m1)))
        (is (= {:onto m1 :tried m1} (change/rebase-standing :nido "s")) "a rebase that stands")
        (let [m2 (move-main! wt "n.txt" "n\n")]
          (is (:failed (change/rebase-onto! :nido "s" m2)) "refused while m1's conflicts remain")
          (is (= {:onto m1 :tried m2} (change/rebase-standing :nido "s"))
              "the refused attempt is the one tried; the rebase standing is still m1's")
          (is (= {:restored m1} (change/abandon-rebase! :nido "s")))
          (is (= {:onto nil :tried m2} (change/rebase-standing :nido "s")) "kept through the abandon"))
        (let [unknown "0123456789abcdef0123456789abcdef01234567"]
          (jj wt "git" "remote" "set-url" "origin" (str (fs/path (fs/parent wt) "gone.git")))
          (is (re-find #"fetch" (str (:failed (change/rebase-onto! :nido "s" unknown)))) "a fetch that fails")
          (is (= {:onto nil :tried unknown} (change/rebase-standing :nido "s")) "is an attempt tried too"))))))

;; ── nothing uncommitted is lost, whatever becomes of the rebase ──────────────

(defn- file [wt f] (let [p (fs/path wt f)] (when (fs/exists? p) (slurp (str p)))))

(deftest uncommitted-edits-survive-a-git-rebase-and-its-undo
  (doseq [[label path] [["a clean rebase" "m.txt"] ["a conflicted one" "a.txt"]]]
    (with-git-wt [wt]
      (with-home [_]
        (spit (str (fs/path wt "base.txt")) "edited\n")
        (spit (str (fs/path wt "new.txt")) "untracked\n")
        (let [m (git-move-main! wt path "by main\n")
              {:keys [failed]} (change/rebase-onto! :nido "s" m)
              rec  (#'change/rebase-record (#'change/rebase-record-path :nido wt))
              held (:uncommitted rec)]
          (is (= "untracked\n" (file wt "new.txt")) label)
          (if failed
            (is (= "a.txt" path) (str label ": only the conflicted one fails, undone"))
            (do (is (= "edited" (git wt "show" (str held ":base.txt"))) (str label ": the record names a commit holding the edit"))
                (is (= "untracked" (git wt "show" (str held ":new.txt"))) (str label ": and the untracked file"))
                (is (= "edited\n" (file wt "base.txt")))
                (is (= {:restored m} (change/abandon-rebase! :nido "s")))))
          (is (= ["edited\n" "untracked\n"] [(file wt "base.txt") (file wt "new.txt")]) (str label ": undone")))))))

(defn- ending-rebase
  "`launch/sh!` with `tool`'s rebase run for real and then answered as `end`, and, where `broken`
   is given, every command beginning with it failing."
  [tool end & [broken]]
  (let [sh! launch/sh!]
    (fn [opts & argv]
      (let [argv' (vec (flatten argv))]
        (cond
          (= [tool "rebase"] (take 2 argv'))
          (let [r (apply sh! opts argv)] (if (some #{"--abort"} argv') r (merge r end)))
          (and broken (= broken (take (count broken) argv'))) {:exit 1 :out "" :err "no space left"}
          :else (apply sh! opts argv))))))

(defn- stage-apart!
  "Stage `text` in base.txt and give the file back what HEAD has, so the index alone holds the edit."
  [wt text]
  (spit (str (fs/path wt "base.txt")) text)
  (git wt "add" "base.txt")
  (spit (str (fs/path wt "base.txt")) "base\n"))

(deftest an-edit-only-the-index-holds-survives-a-git-rebase
  ;; [uncommitted-work-survives-the-rebase]: the files read as HEAD does, and the edit is staged
  (doseq [[label path] [["a clean rebase" "m.txt"]
                        ["one conflicting elsewhere" "a.txt"]
                        ["one whose main moved the staged file" "base.txt"]]]
    (testing label
      (with-git-wt [wt]
        (with-home [_]
          (stage-apart! wt "staged\n")
          (let [before (git wt "rev-parse" "HEAD")
                m      (git-move-main! wt path "by main\n")
                r      (change/rebase-onto! :nido "s" m)]
            (if (= "m.txt" path)
              (do (is (= {:conflicts []} r))
                  (is (:holds? (change/holds? :nido "s" m)))
                  (is (= "staged" (git wt "show" ":base.txt")) "still staged on the new base")
                  (is (= {:restored m} (change/abandon-rebase! :nido "s"))))
              (is (:failed r) "undone"))
            (when (= "a.txt" path) (is (= ["a.txt"] (:put-back r))))
            (is (= before (git wt "rev-parse" "HEAD")))
            (is (= "staged" (git wt "show" ":base.txt")))
            (is (= "base\n" (file wt "base.txt")))
            (is (= "" (git wt "stash" "list")))))))))

(deftest an-undo-that-fails-names-the-commit-holding-an-edit-only-the-index-held
  (with-git-wt [wt]
    (with-home [_]
      (stage-apart! wt "staged\n")
      (let [m (git-move-main! wt "a.txt" "a, by main\n")
            r (with-redefs [launch/sh! (ending-rebase "git" {} ["git" "stash" "apply"])]
                (change/rebase-onto! :nido "s" m))
            named (second (re-find #"uncommitted edits are in commit (\S+)" (:failed r)))]
        (is (= "staged" (git wt "show" (str named "^2:base.txt"))))))))

(deftest a-git-rebase-cut-off-part-way-is-undone-before-it-is-answered
  (with-git-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "base.txt")) "edited\n")
      (let [before (git wt "rev-parse" "HEAD")
            m      (git-move-main! wt "a.txt" "a, by main\n")
            sh!    launch/sh!
            ;; the rebase runs and stops on its conflict, and its deadline ends it there
            cut    (fn [opts & argv]
                     (let [r (apply sh! opts argv)]
                       (if (= ["git" "rebase" "--autostash"] (take 3 (flatten argv)))
                         {:exit 124 :out "" :err "did not end" :timed-out true} r)))]
        (with-redefs [launch/sh! cut]
          (is (re-find #"deadline" (:failed (change/rebase-onto! :nido "s" m)))))
        (is (= before (git wt "rev-parse" "HEAD")))
        (is (= "edited\n" (file wt "base.txt")) "the working copy holds what it held before the call")
        (is (not (:under-way (change/rebase-standing :nido "s"))))
        (is (nil? (:onto (change/rebase-standing :nido "s"))) "and no rebase is recorded as standing")))))

(deftest a-git-rebase-killed-on-a-conflict-is-undone
  ;; [cut-off-rebase-is-undone]: with nothing held aside, the exit alone tells it from one that stopped
  (with-git-wt [wt]
    (with-home [_]
      (let [before (git wt "rev-parse" "HEAD")
            m      (git-move-main! wt "a.txt" "a, by main\n")
            r      (with-redefs [launch/sh! (ending-rebase "git" {:exit 137 :err "killed"})]
                     (change/rebase-onto! :nido "s" m))]
        (is (re-find #"cut off" (str (:failed r))))
        (is (not (or (:put-back r) (:left r))) "undone, it leaves no conflict to name")
        (is (= before (git wt "rev-parse" "HEAD")))
        (is (= {:onto nil :tried m} (change/rebase-standing :nido "s")))))))

(deftest a-cut-off-rebase-whose-undo-fails-names-its-conflicts
  ;; [a-conflict-not-put-back-is-named]
  (let [late {:exit 124 :err "did not end" :timed-out true}]
    (with-git-wt [wt]
      (with-home [_]
        (let [m (git-move-main! wt "a.txt" "a, by main\n")]
          (with-redefs [launch/sh! (ending-rebase "git" late ["git" "reset"])]
            (is (= ["a.txt"] (:left (change/rebase-onto! :nido "s" m))))))))
    (with-wt [wt]
      (with-home [_]
        (let [m (move-main! wt "a.txt" "a, by main\n")]
          (with-redefs [launch/sh! (ending-rebase "jj" late ["jj" "edit"])]
            (is (= ["a.txt"] (:left (change/rebase-onto! :nido "s" m))))))))))

(deftest a-cut-off-git-rebase-names-the-conflicts-it-read-before-the-undo
  ;; [a-conflict-not-put-back-is-named]: a second reading that fails loses none of the first
  (doseq [end [{:exit 124 :err "did not end" :timed-out true} {:exit 137 :err "killed"}]]
    (with-git-wt [wt]
      (with-home [_]
        (let [m     (git-move-main! wt "a.txt" "a, by main\n")
              read! @#'change/git-conflicts
              reads (atom 0)]
          (with-redefs [launch/sh! (ending-rebase "git" end ["git" "reset"])
                        change/git-conflicts (fn [dir] (if (= 1 (swap! reads inc)) (read! dir) (throw (ex-info "unread" {}))))]
            (is (= ["a.txt"] (:left (change/rebase-onto! :nido "s" m))) (pr-str end))))))))

(deftest an-abandon-after-a-rebase-undone-by-itself-still-names-the-commit-holding-the-edits
  ;; [failed-undo-loses-no-work]
  (with-git-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "base.txt")) "edited\n")
      (spit (str (fs/path wt "new.txt")) "untracked\n")
      (let [m    (git-move-main! wt "a.txt" "a, by main\n")
            held #(:uncommitted (#'change/rebase-record (#'change/rebase-record-path :nido wt)))]
        (is (= ["a.txt"] (:put-back (change/rebase-onto! :nido "s" m))))
        (is (:failed (change/abandon-rebase! :nido "s")) "undone already")
        (is (some? (held)))
        (is (= ["edited" "untracked"] [(git wt "show" (str (held) ":base.txt")) (git wt "show" (str (held) ":new.txt"))])))))
  (testing "a rebase still standing keeps the commit its own undo needs named"
    (with-git-wt [wt]
      (with-home [_]
        (spit (str (fs/path wt "base.txt")) "edited\n")
        (let [held #(:uncommitted (#'change/rebase-record (#'change/rebase-record-path :nido wt)))
              m1   (git-move-main! wt "m.txt" "by main\n")
              _    (is (= {:conflicts []} (change/rebase-onto! :nido "s" m1)))
              was  (held)
              m2   (git-move-main! wt "a.txt" "a, by main\n")]
          (spit (str (fs/path wt "base.txt")) "edited again\n")
          (is (:put-back (change/rebase-onto! :nido "s" m2)))
          (is (= was (held))))))))

(deftest an-undo-that-fails-names-the-commit-holding-the-edits
  (with-git-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "base.txt")) "edited\n")
      (spit (str (fs/path wt "new.txt")) "untracked\n")
      (let [m   (git-move-main! wt "a.txt" "a, by main\n")
            sh! launch/sh!]
        ;; the conflicted rebase holding the edits aside is undone at once, and that undo fails
        (with-redefs [launch/sh! (fn [opts & argv]
                                   (if (= ["git" "stash" "apply"] (take 3 (flatten argv)))
                                     {:exit 1 :out "" :err "no space left"}
                                     (apply sh! opts argv)))]
          ;; [uncommitted-work-survives-the-rebase]: the commit the failure names holds every edit
          (let [named (second (re-find #"uncommitted edits are in commit (\S+)" (:failed (change/rebase-onto! :nido "s" m))))
                held  (:uncommitted (#'change/rebase-record (#'change/rebase-record-path :nido wt)))]
            (is (some? named) "the failure names the commit holding the edits")
            (is (= held named) "the one the session's rebase record names")
            (is (= ["edited" "untracked"] [(git wt "show" (str named ":base.txt")) (git wt "show" (str named ":new.txt"))])))
          (is (:failed (change/abandon-rebase! :nido "s"))))))))

(deftest an-abandon-again-that-fails-still-names-the-commit-holding-the-edits
  ;; [failed-undo-loses-no-work]: the record a successful undo leaves names where the edits were
  (with-git-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "base.txt")) "edited\n")
      (spit (str (fs/path wt "new.txt")) "untracked\n")
      (let [m (git-move-main! wt "m.txt" "by main\n")]
        (is (= {:conflicts []} (change/rebase-onto! :nido "s" m)))
        (is (= {:restored m} (change/abandon-rebase! :nido "s")))
        (is (:failed (change/abandon-rebase! :nido "s")) "abandoned already")
        (let [held (:uncommitted (#'change/rebase-record (#'change/rebase-record-path :nido wt)))]
          (is (= ["edited" "untracked"] [(git wt "show" (str held ":base.txt")) (git wt "show" (str held ":new.txt"))])))))))

(deftest uncommitted-edits-survive-a-jj-rebase-cut-off-part-way
  (with-wt [wt]
    (with-home [_]
      (spit (str (fs/path wt "new.txt")) "never committed\n")
      (let [before (rev wt "@")
            m      (move-main! wt "a.txt" "a, by main\n")
            sh!    launch/sh!]
        (with-redefs [launch/sh! (fn [opts & argv]
                                   (let [r (apply sh! opts argv)]
                                     (if (= ["jj" "rebase"] (take 2 (flatten argv)))
                                       {:exit 124 :out "" :err "did not end" :timed-out true} r)))]
          (is (:failed (change/rebase-onto! :nido "s" m))))
        (is (= before (rev wt "@")) "a rebase that had taken effect is undone")
        (is (= ["a\n" "never committed\n"] [(file wt "a.txt") (file wt "new.txt")]))))))

(deftest a-jj-rebase-cut-off-after-it-took-effect-puts-carried-workspaces-back
  (with-wt [wt]
    (with-home [_]
      (let [on-arc (str (fs/path (fs/parent wt) "on-arc"))]
        (jj wt "workspace" "add" "--name" "on-arc" "-r" "@" on-arc)
        (let [was    (rev wt "on-arc@")
              before (rev wt "@")
              m      (move-main! wt "m.txt" "m\n")
              sh!    launch/sh!]
          ;; jj commits the rewrite, then the command is cut off before it answers
          (with-redefs [launch/sh! (fn [opts & argv]
                                     (let [r (apply sh! opts argv)]
                                       (if (= ["jj" "rebase"] (take 2 (flatten argv)))
                                         {:exit 124 :out "" :err "did not end" :timed-out true} r)))]
            (is (:failed (change/rebase-onto! :nido "s" m))))
          (is (= before (rev wt "@")) "the session is undone")
          (is (= was (rev wt "on-arc@")) "and the workspace it carried along is back on the commit it had"))))))

(deftest a-jj-rebase-whose-carried-workspaces-cannot-be-read-is-undone
  (doseq [by-name? [true false]]
    (with-wt [wt]
      (with-home [_]
        (let [on-arc (str (fs/path (fs/parent wt) "on-arc"))]
          (jj wt "workspace" "add" "--name" "on-arc" "-r" "@" on-arc)
          (let [was      (rev wt "on-arc@")
                before   (rev wt "@")
                m        (move-main! wt "m.txt" "m\n")
                rebased? (atom false)
                sh!      launch/sh!
                [answer undone]
                         (with-redefs [launch/sh!
                                       (fn [opts & argv]
                                         (let [argv' (vec (flatten argv))]
                                           (when (= ["jj" "rebase"] (take 2 argv')) (reset! rebased? true))
                                           ;; once the rewrite took effect the list never answers again
                                           (if (and @rebased?
                                                    (or (= ["jj" "workspace" "list"] (take 3 argv'))
                                                        (and (not by-name?) (some #{"\"on-arc\"@"} argv'))))
                                             {:exit 1 :out "" :err "the workspaces could not be read"}
                                             (apply sh! opts argv))))]
                           [(change/rebase-onto! :nido "s" m)
                            (when by-name? (change/abandon-rebase! :nido "s"))])]
            (is @rebased?)
            (is (= before (rev wt "@")) "the arc is back on the commit it had")
            (if by-name?
              (do (is (= [{:conflicts []} {:restored m}] [answer undone]) "read by its name, nothing failed")
                  (is (= was (rev wt "on-arc@")) "and the workspace is put back too"))
              (is (re-find #"another workspace \(.*on-arc.*\).*none was put back" (str (:failed answer)))
                  "one that could not be read at all is said not to be put back"))))))))

(deftest no-rebase-or-undo-pushes
  (let [pushed (atom []) sh! launch/sh!
        spy (fn [opts & argv] (when (some #{"push"} (flatten argv)) (swap! pushed conj argv)) (apply sh! opts argv))]
    (with-wt [wt]
      (with-home [_]
        (let [m (move-main! wt "a.txt" "a, by main\n")]
          (with-redefs [launch/sh! spy]
            (change/rebase-onto! :nido "s" m)
            (change/abandon-rebase! :nido "s")))))
    (with-git-wt [wt]
      (with-home [_]
        (let [m (git-move-main! wt "m.txt" "m\n")]
          (with-redefs [launch/sh! spy] (change/rebase-onto! :nido "s" m)))))
    (is (= [] @pushed))))

(deftest the-workspaces-a-rebase-would-carry-along-are-named-and-nothing-moves
  (with-wt [wt]
    (with-home [_]
      (let [on-arc (str (fs/path (fs/parent wt) "on-arc"))
            beside (str (fs/path (fs/parent wt) "beside"))]
        (jj wt "workspace" "add" "--name" "on-arc" "-r" "@" on-arc)
        (jj wt "workspace" "add" "--name" "beside" "-r" "main@origin" beside)
        (let [m      (move-main! wt "m.txt" "m\n")
              before (rev wt "@")
              {:keys [carried]} (change/carried :nido "s" m)]
          (is (= ["on-arc"] (map :name carried)) "only the one standing on the arc")
          (is (= [(str (fs/canonicalize on-arc))] (map (comp str fs/canonicalize :path) carried)))
          (is (= before (rev wt "@")))
          (change/rebase-onto! :nido "s" m)
          (is (= {:carried []} (change/carried :nido "s" m)) "held already: nothing would be rewritten"))))
    (is (:failed (change/carried :nido "s" "0123456789012345678901234567890123456789"))))
  (with-git-wt [wt]
    (with-home [_]
      (is (= {:carried []} (change/carried :nido "s" (git-move-main! wt "m.txt" "m\n")))))))
