(ns nido.session.container-test
  "A session in nido's runtime as a container: its name, the argv it starts with, the scripts that
   supervise its services, its session image's tag, and what up, down and destroy ask the runtime."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure.container :as enclosure]
            [nido.platform.core :as core]
            [nido.platform.runtime]
            [nido.platform.secrets :as secrets]
            [nido.platform.vcs-guard :as vcs-guard]
            [nido.session.container :as csession]
            [nido.session.declared :as declared]
            [nido.session.service-job :as service-job]
            [nido.session.state :as state]
            [nido.test.containers :as containers]))

(def ^:private volumes {:machine "nido-machine" :code "nido-b-code" :claude "nido-b-claude" :cache "nido-b-cache"})

(defn- pairs [argv flag] (keep (fn [[a b]] (when (= a flag) b)) (partition 2 1 argv)))

(defn- signs?
  "Whether runtime call `argv` asks a container whether its image holds the signing program."
  [argv]
  (= vcs-guard/sign-program (last argv)))

(deftest a-session-is-named-for-its-clutch-project-and-session-one-name-to-one-container
  (is (= "nido-b-brian-feat-x" (csession/container-name "b" "brian" "feat-x")) "a name that is a label is itself")
  (is (= "feat-x.brian" (csession/host-of "brian" "feat-x")))
  (testing "review2 #3: names that fold alike are two containers"
    (is (re-matches #"feat-x-[0-9a-f]{8}" (csession/session-part "feat/x")))
    (is (not= (csession/session-part "feat/x") (csession/session-part "feat-x")))
    (is (not= (csession/session-part "Feat-X") (csession/session-part "feat-x"))))
  (testing "a long name stays a DNS label"
    (let [p (csession/session-part (apply str (repeat 90 "ab/")))]
      (is (<= (count p) 39))
      (is (re-matches #"[a-z0-9-]+" p)))))

(deftest a-session-runs-in-its-clutch-s-zone
  (is (some #{"TZ"} @#'csession/passed-env) "what the starting container runs in, by value"))

(deftest a-session-container-is-detached-labelled-on-the-network-and-mounts-the-clutch
  (let [argv (csession/run-argv {:clutch "b" :project "brian" :session "s1" :worktree "/nido/code/brian/.worktrees/s1"
                                 :user "501:20" :volumes volumes :image "nido-session-brian:x" :memory "8g"
                                 :env {"NIDO_CLUTCH" "b"} :script "/nido/home/state/i/supervise.sh"})]
    (is (= ["docker" "run" "-d" "--init"] (take 4 argv)))
    (is (= ["nido-b-brian-s1"] (pairs argv "--name") (pairs argv "--hostname")))
    (is (= ["nido-b" "nido-b-ci"] (pairs argv "--network")) "on the clutch's network and its CI gate's, never the core's gate's")
    (is (some #{"DOCKER_HOST=tcp://nido-b-ci-gate:2375"} (pairs argv "-e")) "decision 4: Docker only through the CI gate")
    (is (= ["s1.brian"] (pairs argv "--network-alias")))
    (is (= ["no"] (pairs argv "--restart")) "never restarted by the runtime: a reboot leaves it for revive")
    (is (= #{"nido.clutch=b" "nido.role=session" "nido.session=brian/s1"} (set (pairs argv "--label"))))
    (is (= ["501:20"] (pairs argv "-u")))
    (is (some #{"type=volume,src=nido-b-signer,dst=/nido/signer,readonly"} (pairs argv "--mount")) "decision 18: its commits are signed")
    (is (not-any? #(str/includes? % "signer-key") (pairs argv "--mount")))
    (is (every? (set (pairs argv "-e")) ["JJ_CONFIG=/etc/nido/jj-signing.toml" "GIT_CONFIG_VALUE_0=true"]))
    (is (some #{"type=bind,src=/sys/fs/cgroup,dst=/nido/host-cgroup,readonly"} (pairs argv "--mount"))
        "review3 #7: admission in a session reads the runtime's pressure, read-only")
    (is (= #{"NIDO_CLUTCH=b" "HOME=/nido/user" "CLAUDE_CODE_OAUTH_TOKEN" "NIDO_GITHUB_TOKEN" "GH_TOKEN" "NOTION_TOKEN"
             "JJ_USER" "JJ_EMAIL" "GIT_AUTHOR_NAME" "GIT_AUTHOR_EMAIL" "GIT_COMMITTER_NAME" "GIT_COMMITTER_EMAIL"
             "DOCKER_HOST=tcp://nido-b-ci-gate:2375" "TMPDIR=/nido/code/.ci-tmp/brian_-.worktrees_-s1"
             "NIDO_CI_IMAGE=nido-session-brian:x"}
           (set (remove #(re-find #"^(GIT_CONFIG_|JJ_CONFIG=)" %) (pairs argv "-e"))))
        "credentials by name alone: their values never in its argv")
    (is (not-any? #(re-find #"secrets|ctl" %) (pairs argv "--mount")) "it mounts neither the secrets nor ctl.sock")
    (is (some #(str/includes? % "src=nido-b-code,dst=/nido/code") (pairs argv "--mount")))
    (is (= ["8g"] (pairs argv "--memory")))
    (is (= ["no-new-privileges"] (pairs argv "--security-opt")) "no program in its worktree gives it another user")
    (is (= ["200"] (pairs argv "--oom-score-adj")) "after every Job, before nido's services")
    (is (= ["nido-sessions.slice"] (pairs argv "--cgroup-parent")) "under the one slice Metrology reads")
    (is (= ["/nido/code/brian/.worktrees/s1"] (pairs argv "-w")))
    (is (empty? (pairs argv "-p")) "a session publishes no port")
    (is (empty? (pairs argv "-v")) "and binds nothing of the host")
    (is (= ["nido-session-brian:x" "sh" "/nido/home/state/i/supervise.sh"] (take-last 3 argv)))))

(deftest services-run-from-scripts-the-supervisor-restarts
  (let [decl {:services [{:name :repl :scope :session :command "clojure -M:dev"
                          :env {"A" "{{session.name}}'s"}}
                         {:name :app :scope :session :eval {:repl :repl :form "(start)"}}]}
        sup  (csession/supervise-script decl "/st" "/wt")]
    (is (str/includes? sup "setup-done"))
    (is (str/includes? sup "touch '/st/alive'") "its heartbeat, which every container of the clutch reads it running by")
    (is (str/includes? sup "cat /sys/fs/cgroup/memory.peak > '/st/memory-peak.tmp'")
        "its container's memory peak beside it, which the :session-start bench reads")
    (is (str/includes? sup "mv '/st/memory-peak.tmp' '/st/memory-peak'") "written whole, never read half-written")
    (is (str/includes? sup "svc 'repl' '/st/svc-repl.sh' '/st/logs/repl.log' &"))
    (is (not (str/includes? sup "svc 'app'")) "an :eval service is no process")
    (is (= "# nido: session service repl\nexport A='s1'\\''s'\nexec clojure -M:dev\n"
           (csession/service-script (first (:services decl)) {"session.name" "s1"})))
    (is (= "# nido: session service x\nexec 'a b' 'c'\n"
           (csession/service-script {:name :x :command ["a b" "c"]} {})))))

(deftest the-dashboard-serves-the-routed-or-app-service
  (is (= 8000 (:port (csession/route-service {:services [{:name :repl :scope :session :port 7888}
                                                         {:name :app :scope :session :port 8000}]}))))
  (is (= 3 (:port (csession/route-service {:services [{:name :app :scope :session :port 8000}
                                                      {:name :web :scope :session :port 3 :route true}]}))))
  (is (nil? (csession/route-service {:services []}))))

(deftest a-session-image-is-tagged-for-its-dockerfile-and-release
  (is (= (csession/image-tag "brian" "FROM x" "nido:1") (csession/image-tag "brian" "FROM x" "nido:1")))
  (is (not= (csession/image-tag "brian" "FROM x" "nido:1") (csession/image-tag "brian" "FROM x" "nido:2")))
  (is (str/starts-with? (csession/image-tag "brian" "FROM x" "nido:1") "nido-session-brian:")))

(deftest up-makes-the-container-once-then-starts-what-is-stopped
  (let [state (str (fs/create-temp-dir))
        wt    (str (fs/create-temp-dir))
        home  (str (fs/create-temp-dir))
        calls (atom [])
        exists (atom nil)
        call  (fn [argv _]
                (swap! calls conj argv)
                (case (second argv)
                  "inspect" (if @exists {:exit 0 :out @exists} {:exit 1 :err "No such object"})
                  "run"     (do (reset! exists "true nido:1") {:exit 0 :out "id"})
                  {:exit 0 :out ""}))
        ctx   {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
               :release-image "nido:1" :user "1:1" :volumes volumes}
        decl  {:services [] :setup [{:name "m" :command "echo hi"}]}]
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)
                    ]
        (let [r (csession/up! (containers/owned call "session" "p/s1") ctx decl)]
          (is (= "nido-b-p-s1" (:container r)))
          (is (nil? (:route r)) "no session service, no app to serve")
          (is (some #(= (enclosure/own-exec :works "docker" "nido-b-p-s1" ["sh" "-c" "echo hi"] {:user "1:1" :dir wt}) %) @calls)
              "setup runs in the session's container")
          (is (fs/exists? (fs/path state "setup-done")))
          (is (not-any? keyword? (map first @calls)) "no record of its image is written: Jobs read it from its container"))
        (reset! calls [])
        (reset! exists "false nido:1")
        (csession/up! (containers/owned call "session" "p/s1") ctx decl)
        (is (some #(= ["docker" "start" "nido-b-p-s1"] %) @calls) "a stopped container is started again")
        (is (not-any? #(= "run" (second %)) @calls))
        (is (not-any? #(= "exec" (second %)) @calls) "setup is not run again"))
      (finally (run! fs/delete-tree [state wt home])))))

(deftest a-container-gone-since-it-was-looked-at-is-made-again-and-none-is-started-by-its-name
  (let [state (str (fs/create-temp-dir))
        wt    (str (fs/create-temp-dir))
        calls (atom [])
        call  (fn [argv _]
                (swap! calls conj argv)
                (cond (containers/whose? argv)        {:exit 1 :err "No such container"}
                      (= "inspect" (second argv)) {:exit 0 :out "false nido:1"}
                      :else                           {:exit 0 :out ""}))]
    (try
      (spit (str (fs/path state "setup-done")) "x")
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
        (csession/up! call {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
                            :release-image "nido:1" :user "1:1" :volumes volumes}
                      {:services []}))
      (is (= ["run"] (filterv #{"run" "start" "rm"} (map second @calls))))
      (finally (run! fs/delete-tree [state wt])))))

(deftest a-stopped-session-is-made-again-for-newer-settings-and-a-running-one-is-named
  (let [root  (str (fs/create-temp-dir))
        state (str (fs/path root "state" "p--s1"))
        wt    (str (fs/create-temp-dir))
        calls (atom [])
        logs  (atom [])
        st    (atom nil)
        call  (fn [argv _]
                (swap! calls conj argv)
                (case (second argv)
                  "inspect" (if @st {:exit 0 :out @st} {:exit 1 :err "No such object"})
                  {:exit 0 :out ""}))
        ctx   {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
               :release-image "nido:1" :user "1:1" :volumes volumes :memory "4g" :log #(swap! logs conj %)}
        decl  {:services [] :setup [{:name "m" :command "echo hi"}]}
        did   (fn [& [c]] (reset! calls []) (reset! logs []) (csession/up! (containers/owned call "session" "p/s1") (merge ctx c) decl)
                (into [] (comp (remove signs?) (map second) (filter #{"run" "rm" "start" "exec"})) @calls))
        later #(Thread/sleep 5)
        entry {"/w" {:project-name "p" :session-name "s1"}}]
    (fs/create-dirs state)
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)
                    core/nido-root (constantly root)
                    core/nido-home (constantly root)
                    state/read-registry (constantly entry)
                    ;; this test's process hands over what it read as it made the container
                    nido.session.container/credentials-read-at #(java.time.Instant/now)]
        (secrets/store-secret! "nido-github" "planted-old")
        (later)
        (is (= ["run" "exec"] (did)))
        (reset! st "false nido:1")
        (is (= ["start"] (did)) "nothing changed: started again as it is")
        (later)
        (secrets/store-secret! "nido-github" "planted-new")
        (testing "running: left, and named"
          (reset! st "true nido:1")
          (spit (str (fs/path state "alive")) "")
          (is (= [] (did)))
          (is (some #(and (str/includes? % "nido-github") (str/includes? % "a down and an up")) @logs))
          (is (= ["p/s1"] (csession/running-before "nido-github")))
          (is (= [] (csession/running-before "nido-notion") (csession/running-before "nido-slack")))
          (is (str/includes? (csession/running-before-note "nido-github") "p/s1"))
          (is (nil? (csession/running-before-note "nido-notion"))))
        (testing "stopped: made again, and its setup run in the new container"
          (reset! st "false nido:1")
          (fs/delete (fs/path state "alive"))
          (later)
          (is (= ["rm" "run" "exec"] (did)))
          (is (= [] (csession/running-before "nido-github")))
          (is (= ["start"] (did)) "once"))
        (testing "another memory cap"
          (is (= ["rm" "run" "exec"] (did {:memory "6g"})))
          (is (= ["start"] (did {:memory "6g"}))))
        (testing "a newer image runs setup in its container too"
          (reset! st "false nido:0")
          (is (= ["rm" "run" "exec"] (did {:memory "6g"}))))
        (testing "one made before anything was recorded"
          (reset! st "false nido:1")
          (fs/delete (fs/path state "made-with.edn"))
          (is (= ["rm" "run" "exec"] (did {:memory "6g"}))))
        (testing "no record holds a credential"
          (is (not-any? #(str/includes? (slurp (str %)) "planted")
                        (filter fs/regular-file? (concat (fs/glob state "**") (fs/glob (fs/path root "credential-changes") "**")))))))
      (finally (run! fs/delete-tree [root wt])))))

(deftest the-credentials-an-up-watches-are-those-a-session-is-given
  (let [read (atom #{})]
    (with-redefs [secrets/read-secret (fn [s] (swap! read conj s) nil)]
      (enclosure/credential-env))
    (is (= @read (set csession/kept-credentials)))))

(deftest a-setup-step-that-failed-runs-again-at-the-next-up
  ;; r2-sessions 9: a non-required step's transient failure was never retried
  (let [state (str (fs/create-temp-dir))
        wt    (str (fs/create-temp-dir))
        calls (atom [])
        fail? (atom true)
        call  (fn [argv _]
                (swap! calls conj argv)
                (case (second argv)
                  "inspect" {:exit 0 :out "true nido:1"}
                  "exec"    (if (and @fail? (= "npm ci" (last argv))) {:exit 1 :out "ECONNRESET"} {:exit 0 :out ""})
                  {:exit 0 :out ""}))
        ctx   {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
               :release-image "nido:1" :user "1:1" :volumes volumes}
        decl  {:services [] :setup [{:name "fe" :command "npm ci"}]}
        execs (fn [] (filter #(and (= "exec" (second %)) (not (signs? %))) @calls))]
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
        (csession/up! (containers/owned call "session" "p/s1") ctx decl)
        (is (= 1 (count (execs))))
        (is (fs/exists? (fs/path state "setup-incomplete")) "the failed step is named for the next up")
        (reset! calls []) (reset! fail? false)
        (csession/up! (containers/owned call "session" "p/s1") ctx decl)
        (is (= 1 (count (execs))) "run again")
        (is (not (fs/exists? (fs/path state "setup-incomplete"))))
        (reset! calls [])
        (csession/up! (containers/owned call "session" "p/s1") ctx decl)
        (is (empty? (execs)) "and once it succeeded, not again"))
      (finally (run! fs/delete-tree [state wt])))))

(deftest destroy-removes-and-releases-and-forgets
  (let [calls (atom [])
        call  (fn [argv _] (swap! calls conj argv) {:exit 0 :out ""})
        state (str (fs/create-temp-dir))]
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
        (csession/destroy! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :worktree "/wt" :state-dir state} {:services []}))
      (is (= [["docker" "rm" "-f" "-v" "nido-b-p-s1"]] (remove #(#{"inspect" "ps"} (second %)) @calls)))
      (finally (fs/delete-tree state)))))

(deftest a-sessions-anonymous-volumes-go-with-its-container-a-named-one-stays
  ;; codex finding 6: an image may declare VOLUME, and no name leads back to what the runtime made for it
  (let [held (atom nil)
        ;; Docker's own rule: rm -v takes what no name was given to, and nothing takes a named one but
        ;; a volume rm
        call (fn [[_ verb & more :as argv] _]
               (cond (= "inspect" verb) {:exit 0 :out "false nido:0"}
                     (and (= "rm" verb) (some #{"-v"} more)) (swap! held disj :anonymous)
                     (= "volume" verb) (swap! held empty))
               (if (= "inspect" (second argv)) {:exit 0 :out "false nido:0"} {:exit 0 :out ""}))
        root  (str (fs/create-temp-dir))
        state (str (fs/path root "state" "p--s1"))
        ctx  {:clutch "b" :project "p" :session "s1" :worktree root :state-dir state :config-dir state
              :release-image "nido:1" :user "1:1" :volumes volumes :memory "4g" :log (fn [_])}]
    (fs/create-dirs state)
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)
                    core/nido-root (constantly root) core/nido-home (constantly root)]
        (doseq [[what act] {"destroyed" #(csession/destroy! (containers/owned call "session" "p/s1") ctx {:services []})
                            "made again on a newer image" #(csession/up! (containers/owned call "session" "p/s1") ctx {:services []})}]
          (testing what
            (reset! held #{:anonymous :named})
            (act)
            (is (= #{:named} @held)))))
      (finally (fs/delete-tree root)))))

(def ^:private not-gone
  "Answers that say of a container neither that it is there nor that it is gone."
  {"refused"  {:exit 1 :err "Error response from daemon: nido gate: container x is not one the gate acts on"}
   "not read" {:exit 1 :err "Error response from daemon: nido gate: container x could not be read, so nothing was done to it: the runtime answered 500"}
   "unanswered" {:exit -1 :timed-out true :err ""}})

(deftest a-down-or-a-destroy-takes-for-gone-only-what-the-runtime-does-not-hold
  (let [with (fn [res f & [whose-unread?]]
               (let [state (str (fs/create-temp-dir)) released (atom 0) calls (atom [])]
                 (try
                   (spit (str (fs/path state "alive")) "")
                   (with-redefs [declared/release! (fn [& _] (swap! released inc) ["pg"])]
                     (let [r (try (f (fn [argv _] (swap! calls conj argv)
                                       (cond (and (containers/whose? argv) (not whose-unread?))
                                             {:exit 0 :out (str (last argv) "\tb\tsession\tp/s1\t")}
                                             (#{"stop" "rm" "inspect"} (second argv)) res
                                             :else {:exit 0 :out ""}))
                                     {:clutch "b" :project "p" :session "s1" :state-dir state :config-dir state
                                      :worktree state :release-image "nido:1" :user "1:1" :volumes volumes})
                                  (catch clojure.lang.ExceptionInfo e {:threw (ex-message e)}))]
                       {:r r :released @released :alive? (fs/exists? (fs/path state "alive")) :verbs (map second @calls)}))
                   (finally (fs/delete-tree state)))))
        destroy #(csession/destroy! %1 %2 {:services []})
        gone    {:exit 1 :err "Error response from daemon: No such container: nido-b-p-s1"}]
    (is (= :absent (get-in (with gone csession/down!) [:r :did])))
    (is (= {:released 1 :alive? false} (select-keys (with gone destroy) [:released :alive?])) "gone: its copies are released")
    (doseq [[what res] not-gone]
      (testing what
        (is (re-find #"stopping nido-b-p-s1" (str (get-in (with res csession/down!) [:r :threw]))))
        (let [d (with res destroy)]
          (is (re-find #"removing nido-b-p-s1" (str (get-in d [:r :threw]))))
          (is (= {:released 0 :alive? true} (select-keys d [:released :alive?])) "its database and its marks stay: it may run"))
        (testing "nor where whose it is could not be read"
          (is (re-find #"nido-b-p-s1 could not be read" (str (get-in (with res csession/down! true) [:r :threw]))))
          (let [d (with res destroy true)]
            (is (re-find #"nido-b-p-s1 could not be read" (str (get-in d [:r :threw]))))
            (is (= {:released 0 :alive? true} (select-keys d [:released :alive?])))
            (is (not-any? #{"stop" "rm"} (:verbs d)))))
        (let [u (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
                  (with res #(csession/up! %1 %2 {:services []})))]
          (is (re-find #"inspecting nido-b-p-s1" (str (get-in u [:r :threw]))))
          (is (not-any? #{"run" "stop" "rm"} (:verbs u)) "an up makes none over it, and stops none"))))))

(deftest a-destroy-takes-the-files-its-sessions-ci-kept-and-no-other
  (let [calls (atom []) call (fn [argv _] (swap! calls conj argv) {:exit 0 :out ""})]
    (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)
                  nido.platform.enclosure.container/runtime? (constantly true)]
      (csession/destroy! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :worktree "/nido/code/p-worktrees/s1"} {:services []}))
    (is (= [["/nido/code/.ci-tmp" "p-worktrees_-s1"]] (keep #(when (= "sh" (first %)) (vec (take-last 2 %))) @calls)))))

(deftest a-destroy-says-a-ci-run-was-going-and-leaves-no-lock-of-the-checkouts-it-took
  ;; round 13, 19
  (let [code (str (fs/canonicalize (fs/create-temp-dir))) wt (str code "/p-worktrees/s1") home (str (fs/create-temp-dir))
        runs (fs/path (nido.platform.docker-gate/ci-tmpdir code wt) "run-checkouts") said (atom [])
        lock #(nido.platform.enclosure.container/checkout-lock %)
        file #(#'nido.platform.lock/lock-path (lock %))
        call (fn [_ _] {:exit 0 :out ""})]
    (try
      (with-redefs-fn {#'nido.platform.enclosure.container/mount-points (assoc @#'nido.platform.enclosure.container/mount-points :code code)
                       #'nido.platform.enclosure.container/runtime? (constantly true)
                       #'nido.platform.lock/locks-dir (constantly (fs/path home "locks"))
                       #'nido.platform.runtime/image-id (fn [_ i] i)}
        (fn []
          (doseq [r ["1766600000000-1" "1766600000000-2"]] (fs/create-dirs (fs/path runs r)))
          (fs/create-dirs (fs/path home "locks"))
          (spit (str (file "1766600000000-1")) (pr-str {:pid 0}))
          (nido.platform.lock/with-lock* (lock "1766600000000-2") "a run" {}
            (fn []
              (csession/destroy! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :worktree wt :log #(swap! said conj %)} {:services []})
              (is (some #(re-find #"a CI run of s1 was going" %) @said))
              (is (not (fs/exists? (file "1766600000000-1"))) "a killed run's lock goes with its checkout")
              (is (fs/exists? (file "1766600000000-2")) "a held one is its run's")))
          (reset! said [])
          (csession/destroy! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :worktree wt :log #(swap! said conj %)} {:services []})
          (is (empty? @said) "none going, nothing said")))
      (finally (run! fs/delete-tree [code home])))))

(deftest an-up-records-the-repl-app-and-exports-its-briefings-give
  (let [decl {:services [{:name :pg :scope :project
                          :session {:exports {:host "{{service.host}}" :db "{{session.id}}"}}}
                         {:name :repl :scope :session :port 7888 :command "nrepl"}
                         {:name :app :scope :session :port 8000 :route true :eval {:repl :repl :form "(go)"}}]}
        r (csession/services-record decl "brian" "feat/x" "nido-b-brian-feat-x")]
    (is (= {:host (csession/host-of "brian" "feat/x") :port 7888} (:repl r))
        "the REPL the app is evaluated on, by its container's network alias")
    (is (str/starts-with? (get-in r [:app :url]) (str "http://" (csession/session-part "feat/x") ".brian.localhost")))
    (is (= "pg.brian" (get-in r [:exports "services.pg.host"])))
    (is (= (nido.session.declared/session-id "feat/x") (get-in r [:exports "services.pg.db"])))
    (is (= "8000" (get-in r [:exports "services.app.port"])))
    (is (nil? (:repl (csession/services-record {:services []} "p" "s" "n"))) "no REPL, none named")))

(deftest down-and-destroy-forget-the-recorded-services
  (let [state (str (fs/create-temp-dir))
        call  (fn [_ _] {:exit 0 :out ""})]
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
        (spit (str (fs/path state "alive")) "")
        (spit (str (fs/path state "services.edn")) "{:container \"n\"}")
        (is (= {:container "n"} (csession/read-services state)))
        (csession/down! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :state-dir state})
        (is (nil? (csession/read-services state)) "a session that is down is briefed with no services")
        (is (not (fs/exists? (fs/path state "alive"))) "and reads down at once")
        (spit (str (fs/path state "services.edn")) "{:container \"n\"}")
        (csession/destroy! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :worktree "/wt" :state-dir state} {:services []})
        (is (nil? (csession/read-services state))))
      (finally (fs/delete-tree state)))))

(deftest a-refresh-runs-each-step-as-a-job-in-the-session-image
  (let [jobs  (atom [])
        noted (atom [])
        run   (fn [argv opts] (swap! jobs conj [argv opts])
                (if (str/includes? (last argv) "fails") {:exit 3 :out "boom" :err ""} {:exit 0 :out "ok\n" :err ""}))
        ctx   {:clutch "b" :project "p" :project-dir "/nido/code/p" :release-image "nido:1" :run-job run}
        decl  {:services [{:name :pg :scope :project :refresh ["psql -h {{service.host}} -c 1" "echo two"]}]}
        calls (atom [])]
    (with-redefs [nido.platform.runtime/image-id (fn [_ _] (str "sha256:" (apply str (repeat 64 "c"))))]
      (is (= ["psql -h pg.p -c 1" "echo two"]
             (csession/refresh! (fn [argv _] (swap! calls conj argv) {:exit 0}) ctx decl "pg")))
      (is (= [["sh" "-c" "cd '/nido/code/p' && psql -h pg.p -c 1"] ["sh" "-c" "cd '/nido/code/p' && echo two"]]
             (mapv first @jobs))
          "each step a Job of its own, working in the project's checkout")
      (is (not-any? #(= "run" (second %)) @calls) "no container is run outside a Job")
      (is (= #{{:image (str "nido-pin:" (apply str (repeat 64 "c")))}} (set (map (comp :caps second) @jobs)))
          "its Jobs ask for the session image by its pinned anchor, which only nido may tag (r4-core 7)")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refresh step failed"
                            (csession/refresh! (fn [_ _] {:exit 0}) ctx
                                               {:services [{:name :pg :scope :project :refresh ["fails"]}]} "pg")))
      (is (empty? @noted) "nothing is recorded where a Job could write"))))

(deftest a-session-runs-its-image-by-content-never-by-tag
  ;; decision 2: a retag of the session image's tag (a CI build) changes nothing a session runs
  (let [id    (str "sha256:" (apply str (repeat 64 "c")))
        calls (atom [])
        call  (fn [argv _] (swap! calls conj argv)
                (cond (= ["image" "inspect" "-f"] (subvec argv 1 4)) {:exit 0 :out (str id "\n")}
                      (= "inspect" (second argv)) {:exit 1 :err "No such object"}
                      :else {:exit 0 :out ""}))]
    (binding [nido.platform.runtime/*image-records* (str (fs/create-temp-dir))]
      (is (= id (csession/session-image! call {:project "p" :release-image "nido:1"} {:services []}))
          "the release, pinned")
      (is (= id (csession/session-image! call {:project "p" :release-image "nido:1"} {:image "postgres:18"})))
      (is (thrown? clojure.lang.ExceptionInfo
                   (csession/session-image! (fn [_ _] {:exit 1 :err "No such image"}) {:project "p" :release-image "nido:1"} {:services []}))
          "an image the runtime does not hold is never run by its tag")
      (is (not-any? #(and (= ["image" "tag"] (subvec % 1 3)) (str/starts-with? (str (last %)) "nido-pin:")) @calls)
          "and it puts no anchor on it: a session's up runs in a verb container, whose anchor tag the clutch gate refuses"))))

(deftest a-session-image-is-built-from-the-releases-content-id-and-run-by-what-the-build-reported
  ;; r4-core 5: BuildKit names its output inside /grpc, which no gate reads, so a tag — the session
  ;; image's, or the anchor a FROM named — could be moved by a build; the classic builder resolves
  ;; FROM by a local id, and the id it reports is recorded where no Job, session or CI writes
  (let [hex   (apply str (repeat 64 "a"))
        rel   (str "sha256:" hex)
        built (str "sha256:" (apply str (repeat 64 "d")))
        dir   (str (fs/create-temp-dir))
        recs  (str (fs/create-temp-dir))
        calls (atom [])
        call  (fn [argv opts] (swap! calls conj [argv opts])
                (cond (= "build" (second argv)) {:exit 0 :out (str built "\n")}
                      (and (= "inspect" (get argv 2)) (= built (last argv))) {:exit 0 :out (str built "\n")}
                      (= "inspect" (get argv 2)) {:exit 1 :err "No such image"}
                      :else {:exit 0 :out ""}))
        up    #(csession/session-image! call {:project "p" :config-dir dir :release-image rel}
                                        {:image {:dockerfile "session.Dockerfile"}})]
    (try
      (spit (str dir "/session.Dockerfile") "ARG BASE\nFROM ${BASE}\n")
      (binding [nido.platform.runtime/*image-records* recs]
        (is (= built (up)) "run by the id the build reported")
        (let [[argv opts] (first (filter #(= "build" (second (first %))) @calls))]
          (is (some #{(str "BASE=" rel)} argv) "FROM the release's content id")
          (is (= "0" (get-in opts [:env "DOCKER_BUILDKIT"])))
          (is (not-any? #{"buildx"} argv)))
        (is (not-any? #(= ["image" "tag"] (subvec (first %) 1 3)) @calls) "and no anchor is tagged")
        (reset! calls [])
        (is (= built (up)) "a later up runs the recorded id")
        (is (not-any? #(= "build" (second (first %))) @calls) "without building again")
        (reset! calls [])
        (spit (str dir "/other") "TOKEN=t")
        (fs/delete (str dir "/session.Dockerfile"))
        (fs/create-sym-link (str dir "/session.Dockerfile") (str dir "/other"))
        (is (thrown-with-msg? Exception #"a link" (up)) "a Dockerfile that is a link is not read")
        (is (empty? @calls) "and nothing is built of it"))
      (finally (fs/delete-tree dir) (fs/delete-tree recs)))))

(deftest a-long-session-name-is-reached-by-its-alias-a-dns-name
  ;; every client reaches the session by its network alias; its container's name is a host name too
  (let [n    (csession/container-name "brian" "conversion-service" "a-very-long-session-name-for-dns-labels-x")
        h    (csession/host-of "conversion-service" "a-very-long-session-name-for-dns-labels-x")
        decl {:services [{:name :repl :scope :session :port 7888 :command "nrepl"}
                         {:name :app :scope :session :port 3100 :route true}]}
        r    (csession/services-record decl "conversion-service" "a-very-long-session-name-for-dns-labels-x" n)]
    (is (= 63 (count n)) "nido-<c>-<p>-<part> would pass 63 characters: cut, and ended in a hash")
    (is (every? #(<= (count %) 63) (str/split h #"\\.")) "each label of the alias is one")
    (is (= h (get-in r [:repl :host])))
    (is (= h (get-in r [:exports "services.repl.host"])))))

(deftest an-up-of-a-running-session-whose-services-changed-says-so-at-once
  ;; r4-sessions I10: the running supervisor never starts a service added since, and the up waited
  ;; out its ready timeout before failing with nothing to say why.
  (let [state (str (fs/create-temp-dir))
        wt    (str (fs/create-temp-dir))
        call  (fn [argv _] (case (second argv)
                             "inspect" {:exit 0 :out "true nido:1"}
                             {:exit 0 :out ""}))
        ctx   {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
               :release-image "nido:1" :user "1:1" :volumes volumes}
        one   {:services [{:name :repl :scope :session :command "nrepl"}]}
        two   {:services [{:name :repl :scope :session :command "nrepl"}
                          {:name :web :scope :session :command "web" :port 9000}]}]
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)
                    nido.session.declared/await-healthy! (fn [& _] true)]
        (spit (str (fs/path state "setup-done")) "x")
        (spit (str (fs/path state "supervise.sh")) (csession/supervise-script one state wt))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"down and up again"
                              (csession/up! (containers/owned call "session" "p/s1") ctx two)))
        (is (= (csession/supervise-script one state wt) (slurp (str (fs/path state "supervise.sh"))))
            "the script the running supervisor runs is kept, so the next up says so again")
        (is (map? (csession/up! (containers/owned call "session" "p/s1") ctx one)) "the same services: briefed again, as ever"))
      (finally (run! fs/delete-tree [state wt])))))

(deftest a-container-is-gone-only-when-the-runtime-says-so
  ;; r8-sessions N1: an unanswered call is not a container gone
  (let [g #(csession/gone? (fn [_ _] %) nil "nido-b-brian-x")]
    (is (true? (g {:exit 1 :err "Error: No such container: nido-b-brian-x" :out ""})))
    (is (true? (g {:exit 1 :err "Error response from daemon: No such object: nido-b-brian-x" :out ""})))
    (is (false? (g {:exit 0 :out "abc123" :err ""})) "it is there")
    (is (false? (g {:exit 1 :err "error during connect: dial tcp 10.0.0.2:2375: connection refused" :out ""}))
        "the runtime did not answer")
    (is (false? (g {:exit -1 :timed-out true :err "" :out ""})) "a call that ran out of time")))

(deftest a-long-named-sessions-recorded-host-is-the-container-the-runtime-finds
  (let [session "fix-upload-size-limit-for-slide-decks"
        s       {:clutch "brian" :project "conversion-service" :session session :worktree "/nido/code/w"
                 :user "1:1" :volumes volumes :image "nido:1" :env {} :script "/s"}
        argv    (csession/run-argv s)
        after   (fn [flag] (second (drop-while #(not= flag %) argv)))
        n       (csession/container-name "brian" "conversion-service" session)]
    (is (= n (after "--name") (after "--hostname")) "a process in it records the container's own name as its host")
    (is (<= (count n) 63))
    (is (not= n (csession/container-name "brian" "conversion-service" (str session "-2"))) "a cut name is its session's own")
    (is (= "nido-brian-brian-s1" (csession/container-name "brian" "brian" "s1")) "a short one is not cut")
    (testing "so its opener, asked of the runtime by that name, is not read as gone and its queued Job stays"
      (with-redefs [enclosure/runtime? (constantly true) enclosure/delegated? (constantly false)]
        (let [runtime (fn [argv _] (if (= n (last argv))
                                     {:exit 0 :out "true 2026-12-22T00:00:00Z"}
                                     {:exit 1 :err (str "Error: No such container: " (last argv))}))]
          (is (nil? (enclosure/host-running? runtime (after "--hostname") 1797984000000)) "it runs, and may hold the opener")
          (is (false? (enclosure/host-running? runtime (str n "x") 1797984000000))))))))

(deftest an-up-says-when-its-sessions-image-cannot-sign-a-commit
  (let [up (fn [answer]
             (let [state (str (fs/create-temp-dir)) wt (str (fs/create-temp-dir)) logs (atom [])]
               (try
                 (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
                   (csession/up! (fn [argv _]
                                   (cond (= "inspect" (second argv)) {:exit 1 :err "No such object"}
                                         (signs? argv) answer
                                         :else {:exit 0 :out ""}))
                                 {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
                                  :release-image "nido:1" :user "1:1" :volumes volumes :log #(swap! logs conj %)}
                                 {:services []}))
                 (first (filter #(re-find #"no commit can be made" %) @logs))
                 (finally (run! fs/delete-tree [state wt])))))]
    (is (re-find #"nido-sign, which nido:1 does not hold.*FROM \$\{BASE\}" (str (up {:exit 1 :out ""}))))
    (is (nil? (up {:exit 0 :out ""})))
    (is (nil? (up {:timed-out true})) "a runtime that did not answer says nothing of the image")))

(deftest a-failed-bring-up-stops-the-container-it-made-or-started-and-keeps-it
  (doseq [[what st0 stops?] [["made" nil true]
                             ["started again" "false nido:1" true]
                             ["made again, on a newer image" "false nido:0" true]
                             ["left as it ran" "true nido:1" false]]]
    (testing what
      (let [state (str (fs/create-temp-dir))
            wt    (str (fs/create-temp-dir))
            now   (atom st0)
            calls (atom [])
            call  (fn [argv _]
                    (swap! calls conj argv)
                    (case (second argv)
                      "inspect" (if @now {:exit 0 :out @now} {:exit 1 :err "No such object"})
                      "run"     (do (reset! now "true nido:1") {:exit 0 :out "id"})
                      "exec"    (if (some #{"boom"} argv) {:exit 3 :out "no such thing"} {:exit 0 :out ""})
                      {:exit 0 :out ""}))
            stopped #(some (fn [a] (= ["docker" "stop" "-t" "30" "nido-b-p-s1"] a)) @calls)]
        (try
          (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
            (is (thrown-with-msg? Exception #"setup step m"
                  (csession/up! (containers/owned call "session" "p/s1") {:clutch "b" :project "p" :session "s1" :worktree wt :state-dir state :config-dir state
                                      :release-image "nido:1" :user "1:1" :volumes volumes}
                                {:services [] :setup [{:name "m" :command "boom" :required? true}]})))
            (is (= stops? (boolean (stopped))))
            (when stops?
              (is (not= "rm" (second (last @calls))) "it is kept, its log with it")
              (is (not (fs/exists? (fs/path state "alive"))) "and reads down")))
          (finally (run! fs/delete-tree [state wt])))))))

(deftest a-current-token-that-could-not-be-read-is-said
  ;; codex-keep finding 7: the token of the container's start was taken without a word, for an account
  ;; the person had moved off
  (let [asked (atom 0)
        run (fn [answers]
              (reset! asked 0)
              (let [err (java.io.StringWriter.)]
                (binding [*err* err]
                  (with-redefs [enclosure/delegated? (constantly true)
                                csession/token-retry-ms 1
                                csession/known-token (constantly "known-here")
                                service-job/claude-token (fn [] (let [a (nth answers (min @asked (dec (count answers))))] (swap! asked inc) (if (fn? a) (a) a)))]
                    [(csession/claude-token) @asked (str err)]))))]
    (is (= ["b" 1 ""] (run [{:account "b" :token "b"}])))
    (testing "asked once more, and its answer taken"
      (is (= ["b" 2 ""] (run [{:refused "could not be read" :unread true} {:account "b" :token "b"}])))
      (is (= ["b" 2 ""] (run [#(throw (ex-info "x" {})) {:account "b" :token "b"}]))))
    (testing "then the newest known here, and it says so"
      (doseq [a [{:refused "it could not be read" :unread true} {:unavailable true :why "the core does not answer"} #(throw (ex-info "no port" {}))]]
        (let [[t n said] (run [a])]
          (is (= ["known-here" 2] [t n]))
          (is (re-find #"newest token known here" said))
          (is (not (str/includes? said "known-here"))))))
    (testing "no account to name is an answer"
      (is (= ["known-here" 1 ""] (run [{:refused "no Claude account is listed, or every one is spent"}]))))))

(deftest what-acts-on-a-sessions-container-leaves-one-that-is-anothers
  (doseq [[what project session whose] [["its project's service" "p" "pg" {:id "i1" :clutch "b" :role "service" :of "p/pg"}]
                                        ["another project's session" "p" "q-r" {:id "i2" :clutch "b" :role "session" :of "p-q/r"}]
                                        ["one with no label of nido's" "p" "s1" {:id "i3" :clutch "" :role "" :of ""}]]]
    (testing what
      (let [state (str (fs/create-temp-dir))
            n     (csession/container-name "b" project session)
            held  (atom {n whose})
            calls (atom [])
            said  (atom [])
            call  (containers/runtime held calls)
            ctx   {:clutch "b" :project project :session session :state-dir state :config-dir state :worktree state
                   :release-image "nido:1" :user "1:1" :volumes volumes :log #(swap! said conj %)}
            acts  #(filter (fn [a] (#{"stop" "rm" "start" "run" "exec"} (second a))) @calls)]
        (try
          (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
            (is (= {:container n :did :absent} (csession/down! call ctx)))
            (is (some #(str/includes? % (str "container " n " is ")) @said) "the one left is said")
            (csession/stop-failed! call ctx)
            (csession/destroy! call ctx {:services []})
            (let [e (try (csession/up! call ctx {:services []}) nil (catch clojure.lang.ExceptionInfo e e))]
              (is (= :another-s-container (:reason (ex-data e))))
              (is (str/includes? (str (ex-message e)) (str project "/" session)))
              (when (seq (:of whose)) (is (str/includes? (str (ex-message e)) (:of whose)) "and names the other")))
            (is (= [] (acts)))
            (is (= {n whose} @held)))
          (finally (fs/delete-tree state)))))))

(deftest a-projects-services-outlive-a-session-that-goes-down-or-is-destroyed
  (let [root (str (fs/create-temp-dir))
        state (str (fs/path root "state" "p--s1"))
        ctx  {:clutch "b" :project "p" :session "s1" :worktree root :state-dir state :log (fn [_])}
        decl {:services [{:name :pg :scope :project :image "pg:1" :port 5432
                          :session {:provision [["createdb" "{{session.id}}"]] :release ["dropdb" "{{session.id}}"]}}]}
        pg   {:id "id-pg" :clutch "b" :role "service" :of "p/pg"}]
    (fs/create-dirs state)
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)
                    core/nido-root (constantly root) core/nido-home (constantly root)]
        (doseq [[what act kept] [["down" #(csession/down! % ctx) {:id "id-s1" :clutch "b" :role "session" :of "p/s1" :stopped? true}]
                                 ["an up that fails" #(csession/stop-failed! % ctx) {:id "id-s1" :clutch "b" :role "session" :of "p/s1" :stopped? true}]
                                 ["destroy" #(csession/destroy! % ctx decl) nil]]
                :let [calls (atom [])
                      held  (atom {"nido-b-p-s1" {:id "id-s1" :clutch "b" :role "session" :of "p/s1"}
                                   "nido-b-p-pg" pg})]]
          (testing what
            (act (containers/runtime held calls))
            (is (= kept (get @held "nido-b-p-s1")) "the session's own container goes")
            (is (= pg (get @held "nido-b-p-pg")) "its project's service is there, and not stopped")
            (when (= "destroy" what)
              (is (some #(and (some #{"dropdb"} %) (some #{"nido-b-p-pg" "id-pg"} %)) @calls)
                  "though the session's copy is released in it")))))
      (finally (fs/delete-tree root)))))

(deftest a-sessions-own-container-is-stopped-and-removed-by-its-id
  (let [state (str (fs/create-temp-dir)) calls (atom [])
        held  (atom {"nido-b-p-s1" {:id "i1" :clutch "b" :role "session" :of "p/s1"}})
        ctx   {:clutch "b" :project "p" :session "s1" :state-dir state :worktree state}]
    (try
      (is (= :stopped (:did (csession/down! (containers/runtime held calls) ctx))))
      (csession/destroy! (containers/runtime held calls) ctx {:services []})
      (is (= [["docker" "stop" "-t" "30" "i1"] ["docker" "rm" "-f" "-v" "i1"]] (filter #(#{"stop" "rm"} (second %)) @calls)))
      (is (= {} @held))
      (finally (fs/delete-tree state)))))

(deftest a-session-named-as-its-projects-service-is-refused-before-either-is-made
  (let [state (str (fs/create-temp-dir)) calls (atom []) held (atom {})
        decl  {:services [{:name :pg :scope :project :image "pg:1"}]}]
    (try
      (with-redefs [nido.platform.runtime/image-id (fn [_ i] i)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"session p/pg and service p/pg would both be container nido-b-p-pg"
              (csession/up! (containers/runtime held calls)
                            {:clutch "b" :project "p" :session "pg" :state-dir state :config-dir state :worktree state
                             :release-image "nido:1" :user "1:1" :volumes volumes} decl))))
      (is (= [] (remove #(= "inspect" (second %)) @calls)))
      (finally (fs/delete-tree state)))))

(deftest a-shell-is-not-opened-in-anothers-container
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"session p/q-r and session p-q/r"
        (csession/refuse-a-taken-name! {:clutch "b" :project "p" :session "q-r"} {:services []}
                                       [{:container "nido-b-p-q-r" :project-name "p-q" :session-name "r"}])))
  (is (nil? (csession/refuse-a-taken-name! {:clutch "b" :project "p" :session "q-r"} {:services []}
                                           [{:container "nido-b-p-q-r" :project-name "p" :session-name "q-r"}]))))

(deftest a-shell-goes-on-with-the-newest-token-it-learnt
  ;; `nido session:claude-token` answers its caller's own token where the current one cannot be read
  (let [bin (str (fs/create-temp-dir {:prefix "shellrc-"}))
        script! (fn [n text] (let [f (str (fs/path bin n))] (spit f (str "#!/bin/sh\n" text)) (fs/set-posix-file-permissions f "rwx------")))]
    (try
      (script! "nido" (str "if [ -e " bin "/lost ]; then printf %s \"$CLAUDE_CODE_OAUTH_TOKEN\"; else printf newer; fi\n"))
      (script! "claude" "echo \"$CLAUDE_CODE_OAUTH_TOKEN\"\n")
      (is (= ["newer" "newer"]
             (str/split-lines
              (:out (process/shell {:out :string :extra-env {"PATH" (str bin ":" (System/getenv "PATH")) "CLAUDE_CODE_OAUTH_TOKEN" "of-the-start"}}
                                   "bash" "--noprofile" "--norc" "-c"
                                   (str ". resources/runtime/nido-shellrc; claude; : > " bin "/lost; claude"))))))
      (finally (fs/delete-tree bin)))))
