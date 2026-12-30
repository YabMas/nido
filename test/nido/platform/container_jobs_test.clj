(ns nido.platform.container-jobs-test
  "In nido's runtime every Job runs in a container of its own, started detached: which Enclosures
   are containers, what a Job container's run argv carries, and how the launcher starts, reads,
   ends and lets go of an Attempt whose members are no processes of its own."
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.turn :as turn]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]))

(defn- pairs [argv flag]
  (keep (fn [[a b]] (when (= a flag) b)) (partition 2 1 argv)))

(deftest in-the-runtime-every-job-is-a-container-and-the-operator-is-this-one
  (with-redefs [nido.platform.enclosure/host-registered (constantly nil)
                container/runtime? (constantly true)]
    (let [job (enclosure/make {:kind :job :id "a"} :job {})
          op  (enclosure/make {:kind :operator :id "o"} :operator {})]
      (is (= :container (:driver job)))
      (is (re-matches #"nido-ctr-[0-9a-f]{16}" (:id job)))
      (is (= :container (:driver op)) "the operator Enclosure is the container itself")
      (is (str/starts-with? (:id op) "nido-ctr-self-"))
      (is (= {:argv ["bb" "x"] :env {}} (enclosure/wrap op ["bb" "x"] {}))
          "read, never started: what runs in it runs here")
      (is (not (str/starts-with? (:id op) "nido-ctr-session-")))))
  (with-redefs [container/runtime? (constantly false)]
    (is (not= :container (:driver (enclosure/make {:kind :job :id "b"} :job {})))
        "outside the runtime the host's driver encloses")))

(deftest a-session-s-chat-is-the-processes-carrying-its-id-in-the-container-it-was-made-in
  (with-redefs [nido.platform.enclosure/host-registered (constantly nil)
                container/runtime? (constantly true)
                container/delegated? (constantly false)]
    (let [here  (str/replace (.getHostName (java.net.InetAddress/getLocalHost)) #"[^A-Za-z0-9_.-]" "-")
          enc   (enclosure/make {:kind :session :id "p/s"} :session {})
          id    (:id enc)
          calls (atom [])
          call  (fn [argv opts] (swap! calls conj [argv opts]) {:exit 0 :out "41\n42\n" :err ""})]
      (is (= :container (:driver enc)))
      (is (= (str "nido-ctr-session-" (subs id 17 33) "-" here) id) "a nonce, then the container it runs in")
      (is (= :session (enclosure/class-of id)) "its class read back from its id")
      (is (= {} (:caps enc)) "a person's chat is capped by its session's container, not by itself")
      (is (= {:argv ["claude" "x"] :env {}} (enclosure/wrap enc ["claude" "x"] {}))
          "what runs in it runs where it is started: the launcher's NIDO_ENCLOSURE marks it")
      (testing "here, its members are read by a program in this container"
        (is (= {:members [41 42]} (enclosure/members call id)))
        (let [[argv] (last @calls)]
          (is (= ["python3" "-c"] (take 2 argv)))
          (is (= [id "read" "/proc"] (drop 3 argv)))))
      (testing "ending it ends what carries its id and leaves the container running"
        (reset! calls [])
        (let [ok (fn [argv opts] (swap! calls conj [argv opts]) {:exit 0 :out "" :err ""})]
          (is (= {:ended true} (enclosure/end! ok id)))
          (let [[argv] (first @calls)]
            (is (= [id "end" "/proc"] (drop 3 argv)))
            (is (not-any? #{"stop" "rm" "kill"} argv) "never the container")))
        (is (= {:ended true :undecided [9]} (enclosure/end! (fn [_ _] {:exit 0 :out "undecided 9\n" :err ""}) id))
            "one nothing places is said, and holds up no end")
        (is (= {:ended false :why (str "processes 7 of " id " still run")}
               (enclosure/end! (fn [_ _] {:exit 0 :out "7\n" :err ""}) id)))
        (is (= {:removed true} (enclosure/remove! call id)) "nothing of it is kept past its end"))
      (testing "made in another container — the session's — it is reached through the runtime's exec"
        (let [other "nido-ctr-session-0123456789abcdef-nido-b-p-s"
              seen  (atom nil)]
          (is (= {:members [5]}
                 (enclosure/members (fn [argv _] (reset! seen argv) {:exit 0 :out "5\n" :err ""}) other)))
          (is (= (container/own-exec :asks "docker" "nido-b-p-s" ["python3" "-c" (nth @seen (- (count @seen) 4)) other "read" "/proc"] {:timeout-ms 30000}) @seen))
          (is (= {:members []}
                 (enclosure/members (fn [_ _] {:exit 1 :out "" :err "Error response from daemon: container abc is not running"}) other))
              "its container stopped: no member is left")
          (is (= {:ended true}
                 (enclosure/end! (fn [_ _] {:exit 1 :out "" :err "Error: No such container: nido-b-p-s"}) other))))))))

(deftest a-chats-members-are-what-carries-its-id-or-was-started-by-what-does
  (let [root  (str (fs/create-temp-dir)) id "nido-ctr-session-cccccccccccccccc-box"
        proc! (fn [pid ppid state mark]
                (fs/create-dirs (str root "/" pid))
                (spit (str root "/" pid "/stat") (str pid " (a) b) " state " " ppid (apply str (repeat 17 " 0")) " " (* 10 pid) " 0\n"))
                (spit (str root "/" pid "/environ") (str "A=b\u0000" (when (string? mark) (str "NIDO_ENCLOSURE=" mark "\u0000"))))
                (when (= :unreadable mark) (fs/set-posix-file-permissions (str root "/" pid "/environ") "---------")))]
    (try
      (doseq [p [[1 0 "S" nil] [2 1 "S" id] [3 2 "S" nil] [4 2 "S" :unreadable] [5 2 "Z" id]
                 [6 1 "S" "nido-ctr-session-dddddddddddddddd-box"] [7 6 "S" :unreadable] [8 1 "S" :unreadable]
                 [9 8 "S" nil] [10 2 "S" "nido-boot-0123456789abcdef"]
                 ;; below one that cannot be read, a readable one further up still places it
                 [11 4 "S" :unreadable] [12 11 "S" nil] [13 7 "S" :unreadable]]]
        (apply proc! p))
      (let [r (launch/call! ["python3" "-c" @#'container/session-script id "read" root] {:timeout-ms 20000})]
        (is (= ["2" "3" "4" "10" "11" "12" "undecided 8" "undecided 9"] (str/split-lines (:out r))) (:err r)))
      (finally (fs/delete-tree root)))))

(deftest no-program-gives-a-job-another-user
  (doseq [ci [nil {:network "nido-a-ci" :docker-host "tcp://g:2375" :tmpdir "/nido/code/.ci-tmp/w"}]]
    (let [argv (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :user "1:1" :clutch "a"
                                    :volumes (container/volumes "" "a") :image "nido:abc" :ci ci}
                                   ["true"] {:dir "/nido/code/p" :env {}})]
      (is (= ["no-new-privileges"] (pairs (take-while #(not= "nido:abc" %) argv) "--security-opt")) (if ci "a CI Job" "a Job")))))

(deftest a-job-container-is-detached-labelled-capped-and-mounts-the-clutchs-volumes
  (let [vols (container/volumes "machine=nido-build-machine,cache=nido-build-cache" "a")
        argv (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {:memory 1024 :tasks 64}
                                  :user "501:20" :clutch "a" :attempt "ws-1/j-1/1" :volumes vols
                                  :image "nido:abc"}
                                 ["python3" "-c" "w"]
                                 {:dir "/nido/code/p" :env {"NIDO_CORE_JOB" "j-1" "PATH" "/x" "GONE" nil
                                                            "NIDO_HOME" "/nido/home" "DOCKER_HOST" "tcp://gate"
                                                            "NIDO_CTL_SOCKET" "/nido/ctl/ctl.sock" "NIDO_SECRETS" "/nido/secrets"}})
        mounts (set (pairs argv "--mount"))
        labels (set (pairs argv "--label"))
        names  (set (pairs argv "-e"))]
    (is (= {:machine "nido-build-machine" :code "nido-a-code" :claude "nido-claude" :cache "nido-build-cache"
            :ctl "nido-a-ctl" :secrets "nido-a-secrets"} vols)
        "named by the environment, else after the clutch")
    (is (= ["docker" "run" "-d" "--init"] (take 4 argv)) "detached, with an init first")
    (is (not (some #{"--rm" "-i"} argv)) "kept for its exit, holding no stream open")
    (is (= #{"nido.enclosure=nido-ctr-0123456789abcdef" "nido.clutch=a" "nido.attempt=ws-1/j-1/1"} labels))
    (is (= "nido-ctr-0123456789abcdef" (first (pairs argv "--name"))))
    (is (= "/nido/code/p" (first (pairs argv "-w"))))
    (is (= "501:20" (first (pairs argv "-u"))))
    (is (= #{"type=volume,src=nido-build-machine,dst=/nido/machine"
             "type=volume,src=nido-a-code,dst=/nido/code"
             "type=volume,src=nido-build-cache,dst=/nido/cache"
             "type=volume,src=nido-claude,dst=/nido/user/.claude,volume-subpath=claude"
             "type=volume,src=nido-claude,dst=/nido/user/.codex,volume-subpath=codex"
             "type=volume,src=nido-build-cache,dst=/nido/user/.m2,volume-subpath=m2"
             "type=volume,src=nido-a-signer,dst=/nido/signer,readonly"
             "type=bind,src=/sys/fs/cgroup,dst=/nido/host-cgroup,readonly"}
           mounts)
        "every volume mounted by name, and of the runtime only its cgroup tree, read-only — never the control socket's or the secrets'")
    (is (not-any? #(re-find #"ctl|secrets" %) mounts))
    (is (not-any? #(re-find #"NIDO_CTL_SOCKET|NIDO_SECRETS" %) (pairs argv "-e")))
    (is (not (some #{"--volumes-from" "-v"} argv)))
    (is (= ["/nido/user:uid=501,gid=20,mode=0755,exec"] (pairs argv "--tmpfs")) "a HOME of its own, a native library in it executable")
    (is (contains? names "HOME=/nido/user"))
    (is (some #(str/starts-with? % "NIDO_ENCLOSURE=nido-ctr-") (pairs argv "-e")) "its Enclosure, by value: what admission finds it by")
    (is (= ["1024"] (pairs argv "--memory")))
    (is (= ["64"] (pairs argv "--pids-limit")))
    (is (= ["900"] (pairs argv "--oom-score-adj")) "a Job is the first the kernel kills")
    (is (= ["nido-jobs.slice"] (pairs argv "--cgroup-parent")) "every Job under the one slice Metrology reads")
    (is (every? names ["NIDO_CORE_JOB" "NIDO_HOME" "CLAUDE_CODE_OAUTH_TOKEN"]) "passed by name")
    (is (not-any? names ["PATH" "GONE" "DOCKER_HOST"]) "never this container's toolchain, nor the gate")
    (is (not-any? #(str/includes? % "j-1") (remove #{"nido.attempt=ws-1/j-1/1"} argv)) "never a value")
    (is (= ["nido:abc" "python3" "-c" "w"] (take-last 4 argv)) "the image, then the program")))

(def ^:private reader {:agent-home "codex" :writes ["/nido/machine/r/j.log.answer" "/nido/machine/launch/jobs/ws%2F1/attempt-1"]})

(deftest a-job-that-only-reads-mounts-its-volumes-read-only-and-writes-what-it-names
  (let [run    (fn [reads] (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :user "501:20" :clutch "a"
                                                :volumes (container/volumes "" "a") :image "nido:abc" :reads-only reads}
                                               ["codex"]
                                               {:dir "/nido/code/p" :env {"NIDO_JOB_TOKEN" "t" "GH_TOKEN" "g" "NOTION_TOKEN" "n"
                                                                          "NIDO_CORE_JOB" "j"}}))
        argv   (run (assoc reader :hide ["/nido/machine/core"]))
        mounts (pairs argv "--mount")
        names  (set (pairs argv "-e"))]
    (is (= #{"type=volume,src=nido-machine,dst=/nido/machine,readonly"
             "type=volume,src=nido-a-code,dst=/nido/code,readonly"
             "type=volume,src=nido-cache,dst=/nido/cache,readonly"
             "type=volume,src=nido-cache,dst=/nido/user/.m2,volume-subpath=m2,readonly"
             "type=volume,src=nido-claude,dst=/nido/user/.codex,volume-subpath=codex"
             "type=volume,src=nido-machine,dst=/nido/machine/r/j.log.answer,volume-subpath=r/j.log.answer"
             "type=volume,src=nido-machine,dst=/nido/machine/launch/jobs/ws%2F1/attempt-1,volume-subpath=launch/jobs/ws%2F1/attempt-1"
             "type=bind,src=/sys/fs/cgroup,dst=/nido/host-cgroup,readonly"}
           (set mounts))
        "no signer and no other agent's home among them")
    (is (= ["/nido/user:uid=501,gid=20,mode=0755,exec" "/nido/machine/core:mode=0555,size=4k"] (pairs argv "--tmpfs")))
    (is (contains? names "NIDO_CORE_JOB"))
    (is (not-any? names ["NIDO_JOB_TOKEN" "GH_TOKEN" "NOTION_TOKEN" "CLAUDE_CODE_OAUTH_TOKEN"]))
    (is (not-any? #(str/starts-with? % "GIT_CONFIG") names) "told of no signer it does not have")
    (is (contains? (set (pairs (run (assoc reader :agent-home "claude")) "-e")) "CLAUDE_CODE_OAUTH_TOKEN")
        "a Claude judge is signed in")))

(deftest a-job-that-only-reads-is-off-its-clutchs-network
  (let [seen (atom nil)
        run! (fn [caps]
               (with-redefs [container/run-argv  (fn [opts _ _] (reset! seen opts) ["docker"])
                             container/image-for (constantly "sha256:x")]
                 (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps caps} ["codex"] {:dir "/nido/code/p"})
                 @seen))]
    (is (nil? (:network (run! {:reads-only reader}))))
    (is (= (select-keys reader [:writes :agent-home]) (dissoc (:reads-only @seen) :hide)))
    (is (some? (:network (run! {}))))
    (is (nil? (:reads-only @seen)))))

(deftest a-job-that-only-reads-is-refused-rather-than-given-more
  (doseq [[why bad] {"no map"            true
                     "no such agent"     (assoc reader :agent-home "..")
                     "no writes"         {:agent-home "codex"}
                     "a whole volume"    (assoc reader :writes ["/nido/machine"])
                     "its root, slashed" (assoc reader :writes ["/nido/machine/"])
                     "the cache"         (assoc reader :writes ["/nido/cache/x"])
                     "a path that climbs" (assoc reader :writes ["/nido/machine/a/../b"])
                     "a second option"   (assoc reader :writes ["/nido/machine/a,readonly=false"])
                     "a quote"           (assoc reader :writes ["/nido/machine/a\"b"])
                     "a line of its own" (assoc reader :writes ["/nido/machine/a\nb"])
                     "false"             false}]
    (testing why
      (is (string? (#'container/reads-only-refusal bad)))
      (is (thrown? Exception (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {:reads-only bad}} ["x"] {})))
      (let [calls (atom [])]
        (with-redefs [container/delegated? (constantly false)]
          (is (:refused (container/answer-delegated (fn [& c] (swap! calls conj c) {:exit 0 :out "" :err ""})
                                                    {:verb :run :arg {:id "nido-ctr-0123456789abcde0" :argv ["x"]
                                                                      :caps {:reads-only bad}}})))
          (is (not-any? #(= "run" (second (first %))) @calls))))))
  (testing "nor as a CI Job, whose gate makes containers that write its worktree"
    (is (thrown-with-msg? Exception #"no CI Job" (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {:ci true :reads-only reader}} ["x"] {})))
    (is (re-find #"no CI Job" (str (:refused (container/answer-delegated (fn [& _] {:exit 0 :out ""})
                                                                         {:verb :run :arg {:id "nido-ctr-0123456789abcdef" :argv ["x"] :dir "/nido/code/w"
                                                                                           :caps {:ci true :reads-only reader}}}))))))
  (is (nil? (#'container/reads-only-refusal reader)))
  (is (= reader (:reads-only (container/job-caps {:reads-only reader}))) "an asker's is passed on"))

(defn- with-root [f]
  (let [root (str (fs/create-temp-dir {:prefix "ctr-launch"}))]
    (try (with-redefs [core/nido-root (constantly root)] (f root))
         (finally (fs/delete-tree root)))))

(deftest a-detached-start-is-a-bounded-call-and-holds-no-process
  (with-root
    (fn [root]
      (let [calls (atom [])
            enc   {:id "nido-ctr-0123456789abcdef" :owner {:kind :job :id "j"} :class :job :driver :container
                   :caps {} :capabilities {:enforcement :kernel :measures #{} :membership :exact}}]
        (binding [launch/*recorder* {:attempt (fn [_] {:recorded :committed :committed-at 1000})}]
          (with-redefs [enclosure/wrap (fn [_ argv opts] {:argv (into ["docker" "run" "-d"] argv) :env {} :detached true
                                                          :opts opts})
                        launch/call! (fn [argv opts] (swap! calls conj [argv opts]) {:exit 0 :out "cid\n" :err ""})]
            (let [st (launch/start-attempt! {:id "j" :attempt 1 :argv ["claude" "-p"] :dir "/nido/code/p"
                                             :env {"A" "1"} :stdin "hello"}
                                            enc)]
              (is (= {:started true :job "j" :attempt 1 :enclosure (:id enc) :started-at 1000} st))
              (is (= 1 (count @calls)) "its start is one bounded call, run to its end")
              (is (= ["docker" "run" "-d"] (take 3 (ffirst @calls))))
              (is (= "1" (get-in (first @calls) [1 :env "A"])) "the runtime's CLI holds the values it passes by name")
              (is (str/includes? (str/join " " (ffirst @calls)) "in=file") "its wrapper reads stdin from its record")
              (is (= "hello" (slurp (fs/file root "launch" "jobs" "j" "attempt-1" "stdin")))))))))))

(def ^:private ctr-enclosure
  {:id "nido-ctr-0123456789abcdef" :owner {:kind :job :id "j"} :class :job :driver :container
   :caps {} :capabilities {:enforcement :kernel :measures #{} :membership :exact}})

;; Seen live (final round, row 6-0): no Attempt the core started in a container began, "credential …
;; could not be reached: … not-an-owned-process". Putting its argv together reads the clutch's
;; credentials, each through nido-keep, a bounded call, while the Attempt's own recorder was bound,
;; which answers for no Owner. The committed record authorizes those calls as it does the start's own.
(deftest what-a-container-is-given-is-read-under-its-attempts-committed-record
  (with-root
    (fn [root]
      (let [operator (enclosure/make {:kind :operator :id "operator:x"} :operator {})
            asked (atom 0) read (atom [])
            start (fn [n committed]
                    (binding [launch/*recorder* {:attempt (fn [_] (if committed {:recorded :committed :committed-at 1000}
                                                                      {:recorded :refused :reason :owner-gone}))
                                                 :owner (fn [_] (swap! asked inc) {:recorded :refused :reason :not-an-owned-process})}
                              launch/*enclosure* operator]
                      (with-redefs [launch/inherited-enclosure (constantly nil)
                                    launch/desk-without-clutch (delay false)
                                    enclosure/wrap (fn [enc argv _]
                                                     (if (= ctr-enclosure enc)
                                                       (do (swap! read conj (launch/call! ["echo" "the-token"] {:timeout-ms 5000}))
                                                           {:argv ["true"] :env {} :detached true})
                                                       {:argv argv :env {}}))]
                        (launch/start-attempt! {:id "j" :attempt n :argv ["x"] :dir root} ctr-enclosure))))]
        (is (:started (start 1 true)))
        (is (= ["the-token\n"] (map :out @read)) (pr-str @read))
        (is (zero? @asked) "the Attempt's recorder is asked for no Owner")
        (is (= :unrecorded (:refused (start 2 false))))
        (is (= 1 (count @read)) "and without its record nothing is read")))))

(defn- start-answered
  "What `start-attempt!` answers for Attempt `n` of Job j in a container, its start's bounded call
   answering as `call` does."
  [n call]
  (binding [launch/*recorder* {:attempt (fn [_] {:recorded :committed :committed-at 1000})}]
    (with-redefs [container/delegated? (constantly false)
                  enclosure/wrap (fn [_ argv _] {:argv (into ["docker" "run" "-d"] argv) :env {} :detached true})
                  enclosure/end! (fn [& _] (throw (ex-info "the starting thread ends nothing" {})))
                  launch/call!   call]
      (launch/start-attempt! {:id "j" :attempt n :argv ["x"]} ctr-enclosure))))

(deftest a-start-that-was-not-plainly-refused-may-run
  ;; the runtime may have started it all the same: what is tried again would run beside it. The
  ;; core's one executor thread waits for the answer, so nothing is ended on it
  (with-root
    (fn [_]
      (doseq [[n why res] [[1 "no answer by the deadline" {:timed-out true}]
                           [2 "a connection lost" {:exit 125 :out "" :err "docker: error during connect: Post \"http://gate/v1/containers/create\": EOF"}]
                           [3 "lost past a pull" {:exit 125 :out "" :err "Unable to find image 'x' locally\ndocker: No such image: x\nCannot connect to the Docker daemon"}]
                           [4 "words nobody listed" {:exit 126 :out "" :err "OCI runtime create failed"}]
                           [5 "the core's own deadline" {:exit 1 :out (pr-str {:exit -1 :err "the start did not end within its deadline"}) :err ""}]]]
        (let [st (start-answered n (fn [_ _] res))]
          (is (= [false :host-refused (:id ctr-enclosure)] ((juxt :started :refused :may-run) st)) why)
          (is (launch/start-open? "j" n) why)))
      (testing "thrown past its start, by an interrupt say"
        (let [st (start-answered 6 (fn [_ _] (throw (InterruptedException. "interrupted"))))]
          (is (Thread/interrupted) "the interrupt is kept")
          (is (= (:id ctr-enclosure) (:may-run st)))))
      (testing "a plain refusal started nothing"
        (doseq [[n res] [[7 {:exit 125 :out "" :err "docker: Error response from daemon: No such image: x"}]
                         [8 {:exit 125 :out "" :err "unknown flag: --x"}]
                         [9 {:exit 125 :out "" :err "Conflict. The container name \"/x\" is already in use by container \"y\"."}]
                         [10 {:not-started true :message "no docker"}]]]
          (let [st (start-answered n (fn [_ _] res))]
            (is (= :host-refused (:refused st)))
            (is (not (contains? st :may-run)) (pr-str res))
            (is (not (launch/start-open? "j" n))))))
      (testing "and one that started is answered for"
        (is (:started (start-answered 11 (fn [_ _] {:exit 0 :out "id" :err ""}))))
        (is (not (launch/start-open? "j" 11)))))))

(deftest a-job-started-under-a-test-slots-hold-is-noted-there-before-it-starts
  (with-root
    (fn [root]
      (let [slot (fs/create-dirs (fs/path root "slot")) noted #(mapv (comp slurp str) (fs/glob slot "h1.job-*")) at-start (atom nil)
            env  {"NIDO_TEST_SLOT_LEASE" "h1" "NIDO_TEST_SLOT_ROOT" (str slot)}
            go   (fn [n env]
                   (binding [launch/*recorder* {:attempt (fn [_] {:recorded :committed :committed-at 1000})}]
                     (with-redefs [enclosure/wrap (fn [_ argv _] {:argv (into ["docker" "run" "-d"] argv) :env {} :detached true})
                                   launch/call!   (fn [_ _] (reset! at-start (noted)) {:exit 0 :out "id" :err ""})]
                       (launch/start-attempt! {:id "j" :attempt n :argv ["x"] :env env} ctr-enclosure))))]
        (spit (str (fs/path slot "h1.edn")) "{}")
        (is (:started (go 1 {})))
        (is (= [] @at-start) "under none, none")
        (is (:started (go 2 env)))
        (is (= [(:id ctr-enclosure)] @at-start))))))

(deftest what-the-core-passes-on-of-a-start-is-read-as-the-runtimes
  (with-redefs [container/delegated? (constantly true)]
    (let [refused? (fn [m] (enclosure/refused-start? ctr-enclosure {:exit 1 :out (str (pr-str m) "\n") :err "x"}))]
      (is (refused? {:refused "there is no image x"}) "the core made none")
      (is (refused? {:exit 125 :err "No such image: x"}))
      (is (not (refused? {:exit -1 :err " the start did not end within its deadline"})))
      (is (not (refused? {:unavailable {:message "no core answers"}})) "the core may have made it, and gone")
      (is (not (enclosure/refused-start? ctr-enclosure {:exit 1 :out "" :err "No such image: x"})) "nor said nothing"))))

(deftest an-unanswered-start-is-over-only-once-its-call-and-its-container-are-gone
  (with-root
    (fn [_]
      (let [log (atom []) client (atom nil)
            removed (atom {:removed false :why "no answer"}) status (atom {:unavailable true :why "no answer"})
            over? #(do (reset! log [])
                       (with-redefs [enclosure/end!        (fn [_ _] (swap! log conj [:end (.isAlive ^Process @client)]) {:ended true})
                                     enclosure/remove!     (fn [_ _] (swap! log conj :remove) @removed)
                                     enclosure/exit-status (fn [_ _] (swap! log conj :status) @status)
                                     enclosure/members     (fn [_ _] {:members []})]
                         [(launch/unanswered? "j" 1) (launch/end-unanswered! "j" 1 nil)]))]
        (start-answered 1 (fn [_ {:keys [on-start]}]
                            (reset! client (.start (ProcessBuilder. ^java.util.List ["sleep" "60"])))
                            (on-start (.toHandle ^Process @client))
                            {:timed-out true}))
        (try
          (is (= [true {:over false :enclosure (:id ctr-enclosure) :why "no answer"}] (over?)) "its removal was not answered")
          (is (= [[:end false] :remove] @log) "the call that makes it is ended before its container is looked for")
          (reset! removed {:removed true})
          (reset! status {:unavailable true :why "the daemon is away"})
          (is (= "the daemon is away" (:why (second (over?)))) "nor whether it is gone, and the reason is the newest")
          (reset! status {:running true})
          (is (false? (:over (second (over?)))) "ended, removed, and there all the same")
          (is (= [[:end false] :remove :status] @log) "asked after the removal")
          (reset! status {:gone true})
          (is (= [true {:over true}] (over?)))
          (is (not (launch/start-open? "j" 1)) "over, and its record says so")
          (finally (.destroyForcibly ^Process @client)))))))

(deftest a-start-never-made-is-over-at-once-and-one-made-is-held-without-its-directory
  (with-root
    (fn [root]
      (let [dir   (fn [n] (fs/file root "launch" "jobs" "j" (str "attempt-" n)))
            asked (atom [])
            gone  (atom false)
            over? (fn [n id]
                    (reset! asked [])
                    (with-redefs [enclosure/end!        (fn [_ id] (swap! asked conj id) {:ended @gone})
                                  enclosure/remove!     (fn [& _] {:removed @gone})
                                  enclosure/exit-status (fn [& _] (if @gone {:gone true} {:unavailable true}))]
                      (launch/end-unanswered! "j" n id)))
            made  (atom 0)
            lost  (fn [_ _] (swap! made inc) {:timed-out true})]
        (testing "thrown before its record was committed: nothing of it is kept"
          (is (not (launch/start-open? "j" 1)))
          (is (= {:over true} (over? 1 nil)))
          (is (= [] @asked) "nothing is asked of the runtime"))
        (testing "thrown between its record and its start's call, which is then never made"
          (fs/create-dirs (fs/path (dir 2) "unanswered")) ; no file can be written there
          (is (thrown? Exception (start-answered 2 lost)))
          (is (= 0 @made))
          (is (not (launch/start-open? "j" 2)))
          (is (not (launch/unanswered? "j" 2)) "nor does a core started again hold it"))
        (testing "made, and its run directory gone since: held by the process that made it"
          (start-answered 3 lost)
          (fs/delete-tree (dir 3))
          (is (launch/start-open? "j" 3))
          (is (false? (:over (over? 3 nil))))
          (is (= [(:id ctr-enclosure)] @asked)))
        (testing "made, and its record alone lost: held by the note of its start, by any process"
          (start-answered 4 lost)
          (fs/delete (fs/path (dir 4) "spec.edn"))
          (reset! @#'launch/open-starts {})
          (with-redefs [enclosure/members (fn [& _] {:members []})]
            (is (launch/unanswered? "j" 4)))
          (is (false? (:over (over? 4 nil))))
          (is (= [(:id ctr-enclosure)] @asked)))
        (testing "started, and its run directory gone: ended by the id its caller holds"
          (start-answered 5 (fn [_ _] {:exit 0 :out "id" :err ""}))
          (fs/delete-tree (dir 5))
          (is (false? (:over (over? 5 (:id ctr-enclosure)))))
          (is (= [(:id ctr-enclosure)] @asked))
          (reset! gone true)
          (is (true? (:over (over? 5 (:id ctr-enclosure))))))
        (testing "and what was held is over once it is gone"
          (is (true? (:over (over? 4 nil))))
          (is (not (launch/start-open? "j" 4))))))))

(deftest one-read-to-run-is-awaited-not-ended
  (with-root
    (fn [root]
      (start-answered 1 (fn [_ _] {:timed-out true}))
      (with-redefs [enclosure/members (fn [_ _] {:members [7]})]
        (is (not (launch/unanswered? "j" 1)) "it did start"))
      (with-redefs [enclosure/members (fn [_ _] {:unavailable true :why "no answer"})]
        (is (nil? (launch/unanswered? "j" 1)) "no answer decides nothing: it may be a healthy turn's"))
      (with-redefs [enclosure/members (fn [_ _] {:members []})]
        (is (true? (launch/unanswered? "j" 1)) "nothing runs, so it can only be ended")
        (spit (fs/file root "launch" "jobs" "j" "attempt-1" "exit") "0")
        (is (not (launch/unanswered? "j" 1)) "it ran to its end")))))

(deftest a-container-the-core-removed-is-not-made-after
  (let [id "nido-ctr-00000000000000d1" other "nido-ctr-00000000000000d2"
        made (promise) making (promise) held (atom #{}) runs (atom 0)
        call (fn [argv _]
               (case (second argv)
                 "run" (do (swap! runs inc) (deliver making true) (deref made 5000 nil)
                           (swap! held into (filter #{id other} argv)) {:exit 0 :out "" :err ""})
                 "rm"  (do (swap! held disj (last argv)) {:exit 0 :out "" :err ""})
                 "stop" {:exit 0 :out "" :err ""}
                 (if (@held (last argv))
                   {:exit 0 :out (if (some #(re-find #"WorkingDir" %) argv) "\"/\"\t{}" "false") :err ""}
                   {:exit 1 :out "" :err (str "No such container: " (last argv))})))
        run! (fn [id] (container/answer-delegated call {:verb :run :arg {:id id :argv ["x"] :dir "/nido/code/p"}}))
        remove! (fn [id] ((:remove! container/driver) call id))]
    (with-redefs-fn {#'container/delegated? (constantly false)
                     #'container/job-run (fn [e argv _] {:argv (into ["docker" "run" (:id e)] argv) :env {}})}
      (fn []
        (let [start (future (run! id))]
          (deref making 5000 nil)
          (is (false? (:removed (remove! id))) "there is none yet, and one is being made")
          (deliver made true)
          (is (not= 0 (:exit (deref start 5000 nil))) "the start is answered as given up")
          (is (empty? @held) "what it made is gone")
          (is (= {:removed true} (remove! id))))
        (is (= {:removed true} (remove! other)))
        (is (:refused (run! other)) "a start that reaches the core after the removal makes nothing")
        (is (= 1 @runs))))))

(deftest a-removal-waits-for-every-start-that-names-its-container
  ;; An asker says which container it starts, so two starts may name one: the second ends first, and
  ;; its end says nothing of the first.
  (doseq [[second-by id] {"nido-session-b-p-s" "nido-ctr-00000000000000e1" "nido-session-b-p-other" "nido-ctr-00000000000000e2"}]
    (let [by "nido-session-b-p-s" made (promise) making (promise) runs (atom 0) held (atom #{})
          call (fn [argv _]
                 (let [id (last argv)]
                   (case (second argv)
                     "run"  (if (= 1 (swap! runs inc))
                              (do (deliver making true) (deref made 5000 nil) (swap! held conj (nth argv 2)) {:exit 0 :out ""})
                              {:exit 125 :err "it did not start"})
                     "stop" (if (@held id) {:exit 0} {:exit 1 :err "No such container"})
                     "rm"   (do (swap! held disj id) {:exit 0})
                     (cond (not (@held id)) {:exit 1 :err "Error: No such container"}
                           (some #(re-find #"WorkingDir" %) argv) {:exit 0 :out "\"/\"\t{}"}
                           :else {:exit 0 :out "false"}))))
          ask  (fn [by verb arg] (container/answer-delegated call {:verb verb :arg arg} {:asker by}))]
      (with-redefs [container/delegated? (constantly false)
                    container/opener-of (constantly ::container/gone)
                    container/job-run (fn [enc argv _] {:argv (into ["docker" "run" (:id enc)] argv) :env {}})]
        (testing (str "the second asked by " second-by)
          (let [first-start (future (ask by :run {:id id :argv ["true"]}))]
            (deref making 5000 nil)
            (is (= 125 (:exit (ask second-by :run {:id id :argv ["true"]}))))
            (let [removal (future (ask by :remove! id))]
              (is (= :waits (deref removal 300 :waits)) "the first is still under way")
              ;; what another asks of that container takes nothing of the first asker's back
              (when (not= by second-by) (ask second-by :remove! id))
              (deliver made true)
              (is (= -1 (:exit (deref first-start 5000 nil))) "the first is given up, not left running")
              (is (= {:removed true} (deref removal 5000 nil)))
              (is (= #{} @held)))))))))

(deftest a-start-cut-off-after-its-container-was-made-leaves-it-to-the-removal
  (let [id "nido-ctr-00000000000000d4" held (atom #{}) asked (atom [])
        call (fn [argv _]
               (swap! asked conj (second argv))
               (case (second argv)
                 "run" (do (swap! held conj id) {:timed-out true})
                 "rm"  (do (is (some #{"-f"} argv)) (swap! held disj (last argv)) {:exit 0 :out "" :err ""})
                 (if (@held (last argv)) {:exit 0 :out "\"/\"\t{}" :err ""} {:exit 1 :out "" :err "No such container"})))]
    (with-redefs-fn {#'container/delegated? (constantly false)
                     #'container/job-run (fn [e argv _] {:argv (into ["docker" "run" (:id e)] argv) :env {}})}
      (fn []
        (is (re-find #"deadline" (str (:err (container/answer-delegated call {:verb :run :arg {:id id :argv ["x"] :dir "/nido/code/p"}})))))
        (is (= {:removed true} ((:remove! container/driver) call id)))
        (is (empty? @held))
        (is (= ["run" "rm"] (filter #{"run" "rm" "start" "create"} @asked)) "and nothing asked for its start again")))))

(deftest a-given-up-start-whose-container-was-not-ended-is-not-said-to-be
  (let [id "nido-ctr-00000000000000d3"
        call (fn [argv _] (case (second argv)
                            "run"  (do (#'container/give-up! id ::container/core) {:exit 0 :out "" :err ""})
                            "stop" {:timed-out true}
                            {:exit 0 :out "true" :err ""}))]
    (with-redefs-fn {#'container/delegated? (constantly false)
                     #'container/job-run (fn [e argv _] {:argv (into ["docker" "run" (:id e)] argv) :env {}})}
      (fn []
        (is (re-find #"whether it was ended is not known: .*deadline"
                     (str (:err (container/answer-delegated call {:verb :run :arg {:id id :argv ["x"] :dir "/nido/code/p"}})))))))))

(deftest an-attempt-in-a-container-is-read-ended-and-let-go-through-its-driver
  ;; A container's wrapper writes its own namespace's pid (1, often): only the driver can say
  ;; whether its members live, end them, say how it ended where the wrapper wrote nothing, and
  ;; forget it once its outcome is recorded.
  (with-root
    (fn [root]
      (let [dir (fs/file root "launch" "jobs" "j" "attempt-1")
            live (atom true)
            ended (atom [])
            removed (atom [])]
        (fs/create-dirs dir)
        (spit (fs/file dir "spec.edn") (pr-str {:enclosure {:id "nido-ctr-0123456789abcdef" :driver :container :class :job}
                                                :timeouts {} :started-at (System/currentTimeMillis)}))
        (spit (fs/file dir "pid") "1")
        (spit (fs/file dir "launched") (str (System/currentTimeMillis)))
        (with-redefs [enclosure/members (fn [_ _] {:members (if @live [4242] [])})
                      enclosure/end! (fn [_ id] (swap! ended conj id) (reset! live false) {:ended true})
                      enclosure/exit-status (fn [_ _] (if @live {:running true} {:exit 137 :oom-killed true}))
                      enclosure/sample (constantly {:usage {}})
                      enclosure/remove! (fn [_ id] (swap! removed conj id) {:removed true})]
          (is (= {:running true} (launch/exit-of "attempt:1:j"))
              "running while its container has a member — never read from pid 1, a process of the host's")
          (is (launch/apart-attempt? "j" 1) "another process can take it back while its container is kept")
          (#'launch/end-attempt! ["j" 1] dir)
          (is (= ["nido-ctr-0123456789abcdef"] @ended) "ended by its driver, its pid file never signalled")
          (is (= {:unrecorded true} (launch/exit-of "attempt:1:j")) "gone with no exit written")
          (is (= {:ended :exited :exit 137}
                 (launch/await-outcome! {:job "j" :attempt 1 :started-at (System/currentTimeMillis)}))
              "its exit, where the wrapper wrote none, is the runtime's record of it")
          (launch/release! "j" 1)
          (is (= ["nido-ctr-0123456789abcdef"] @removed) "let go of once its outcome is recorded")
          (testing "an exit the wrapper wrote is the outcome"
            (spit (fs/file dir "exit") "3")
            (is (= {:ended :exited :exit 3}
                   (launch/await-outcome! {:job "j" :attempt 1 :started-at (System/currentTimeMillis)})))))))))

(deftest an-attempt-taken-back-counts-refusals-to-its-end-only-where-it-was-seen-running
  ;; [a-refused-run-is-resource-exhausted]
  (doseq [[what first-look counted?] [["its driver did not say" {:unavailable true :why "no answer"} false]
                                      ["it had a member" {:members [4242]} true]]]
    (with-root
      (fn [root]
        (let [dir (fs/file root "launch" "jobs" "j" "attempt-1") looks (atom 0)]
          (fs/create-dirs dir)
          (spit (fs/file dir "spec.edn") (pr-str {:enclosure {:id "nido-ctr-0123456789abcdef" :driver :container :class :job}
                                                  :timeouts {} :started-at (System/currentTimeMillis)}))
          (spit (fs/file dir "pid-refusals-before") "5")
          (swap! @#'launch/apart-read-at dissoc ["j" 1])
          (with-redefs [launch/apart-read-ms 0
                        launch/cgroup-pid-refusals (constantly 7)
                        enclosure/members (fn [_ _] (if (= 1 (swap! looks inc)) first-look {:members []}))
                        enclosure/exit-status (fn [_ _] {:exit 137})
                        enclosure/sample (constantly {:usage {}})]
            (is (= {:ended :exited :exit 137}
                   (launch/await-outcome! {:job "j" :attempt 1 :started-at (System/currentTimeMillis)})) what)
            (is (= (when counted? 2) (:forks-refused (launch/kept-record "j" 1))) what)))))))

(deftest a-process-that-reaches-no-runtime-asks-the-core-and-passes-only-names
  (with-redefs [nido.platform.enclosure/host-registered (constantly nil)
                container/runtime? (constantly true)
                container/delegated? (constantly true)]
    (let [job (enclosure/make {:kind :job :id "d"} :job {})
          w   (enclosure/wrap job ["bb" "work"] {:dir "/nido/code/p" :attempt "ws/j/1"
                                                 :env {"NIDO_CORE_JOB" "j" "SECRET_TOKEN" "s3cret" "PATH" "/x"}})
          [verb edn] (drop 4 (:argv w))
          arg (clojure.edn/read-string edn)]
      (is (:detached w) "its start ends once the core has started the container")
      (is (= ["bb" "--config" "/opt/nido/src/bb.edn" "nido:runtime:job" "run"] (take 5 (:argv w))))
      (is (= "run" verb))
      (is (= (:id job) (:id arg)))
      (is (= ["bb" "work"] (:argv arg)))
      (is (= ["NIDO_CORE_JOB" "SECRET_TOKEN"] (:env-names arg)) "names only, never the layout's")
      (is (not (str/includes? (str/join " " (:argv w)) "s3cret")) "no value is ever in the argv"))))

(deftest the-core-answers-only-for-a-job-container
  (let [calls (atom [])
        call  (fn [argv opts] (swap! calls conj [argv opts]) {:exit 0 :out "" :err ""})]
    (with-redefs [container/delegated? (constantly false)]
      (is (:refused (container/answer-delegated call {:verb :end! :arg "nido-build-b-core"}))
          "a role container is no Job's")
      (is (:refused (container/answer-delegated call {:verb :remove! :arg "nido-ctr-self-x"}))
          "nor is an :operator one")
      (is (:refused (container/answer-delegated call {:verb :exec :arg "nido-ctr-0123456789abcde0"})))
      (is (:refused (container/answer-delegated call {:verb :run :arg {:id "nido-ctr-0123456789abcde0" :argv "rm -rf /"}}))
          "a start's argv is a vector of strings")
      (is (empty? @calls) "a refusal runs nothing")
      (let [seen (atom nil)]
        (with-redefs [container/job-run (fn [enc argv opts] (reset! seen [enc opts])
                                          {:argv (into ["docker" "run" (:id enc)] argv) :env {"NIDO_JOB_TOKEN" "t"}})]
          (let [r (container/answer-delegated call {:verb :run :env {"NIDO_CORE_JOB" "1" "B" nil
                                                                     "DOCKER_HOST" "tcp://evil" "DOCKER_CONFIG" "/tmp/x"
                                                                     "PATH" "/evil" "LD_PRELOAD" "/x.so"}
                                                    :arg {:id "nido-ctr-0123456789abcde0" :argv ["true"]
                                                          :caps {:memory (* 1024 1024 1024 1024) :tasks 999999 :privileged true}}})
                [argv opts] (last @calls)]
            (is (= {:exit 0 :err ""} r))
            (is (= ["docker" "run" "nido-ctr-0123456789abcde0" "true"] argv))
            (is (= {"NIDO_CORE_JOB" "1" "NIDO_JOB_TOKEN" "t"} (:env opts))
                "of the asker's values only what a Job may carry reaches the runtime's CLI — never its DOCKER_*, PATH or loader")
            (is (= (container/job-caps nil) (:caps (first @seen)))
                "an asker's caps are clamped to the Job class's: no unbounded memory, no privilege")))))))

(deftest an-end-asked-for-holds-for-a-container-made-after-it
  ;; r12-sessions N1: whoever asked for the start gave it up while the runtime still made it
  (let [made (promise) making (promise) held (atom #{}) argvs (atom [])
        call (fn [argv _]
               (swap! argvs conj (second argv))
               (let [id (last argv)]
                 (case (second argv)
                   "run"     (do (deliver making true) (deref made 5000 nil) (swap! held conj (nth argv 2)) {:exit 0 :out ""})
                   "stop"    (if (@held id) {:exit 0} {:exit 1 :err "No such container"})
                   "rm"      (do (swap! held disj id) {:exit 0})
                   "inspect" (cond (not (@held id)) {:exit 1 :err "Error: No such container"}
                                   (some #(re-find #"WorkingDir" %) argv) {:exit 0 :out "\"/\"\t{}"}
                                   :else {:exit 0 :out "false"})
                   {:exit 0 :out ""})))
        ask  (fn [verb arg] (container/answer-delegated call {:verb verb :arg arg}))
        start (fn [id] (ask :run {:id id :argv ["true"]}))]
    (with-redefs [container/delegated? (constantly false)
                  container/job-run (fn [enc argv _] {:argv (into ["docker" "run" (:id enc)] argv) :env {}})]
      (let [id "nido-ctr-00000000000000a1" run (future (start id))]
        (deref making 5000 nil)
        (let [end (future (ask :end! id))]
          (is (= :waits (deref end 300 :waits)) "an end is not confirmed while the container is still being made")
          (deliver made true)
          (is (= -1 (:exit (deref run 5000 nil))) "its starter is told")
          (is (= {:ended true} (deref end 5000 nil))))
        (is (= #{} @held) "ended and removed, though nobody is left to ask"))
      (testing "one asked for before its start even reached the core is never made"
        (let [id "nido-ctr-00000000000000a2"]
          (is (= {:ended true} (ask :end! id)))
          (reset! argvs [])
          (is (re-find #"given up" (:refused (start id))))
          (is (not-any? #{"run"} @argvs)))))))

(deftest a-removal-asked-for-holds-for-a-container-made-after-it
  ;; [a-removed-container-is-not-made-after], asked by the process that asked for the start
  (let [made (promise) making (promise) held (atom #{}) argvs (atom [])
        call (fn [argv _]
               (swap! argvs conj (second argv))
               (let [id (last argv)]
                 (case (second argv)
                   "run"     (do (deliver making true) (deref made 5000 nil) (swap! held conj (nth argv 2)) {:exit 0 :out ""})
                   "stop"    (if (@held id) {:exit 0} {:exit 1 :err "No such container"})
                   "rm"      (do (swap! held disj id) {:exit 0})
                   "inspect" (cond (not (@held id)) {:exit 1 :err "Error: No such container"}
                                   (some #(re-find #"WorkingDir" %) argv) {:exit 0 :out "\"/\"\t{}"}
                                   :else {:exit 0 :out "false"})
                   {:exit 0 :out ""})))
        ask  (fn [verb arg] (container/answer-delegated call {:verb verb :arg arg}))
        start (fn [id] (ask :run {:id id :argv ["true"]}))
        session "nido-session-b-p-s"
        its-start (fn [id] (container/answer-delegated call {:verb :run :arg {:id id :argv ["true"]}} {:asker session}))]
    (with-redefs [container/delegated? (constantly false)
                  container/job-run (fn [enc argv _] {:argv (into ["docker" "run" (:id enc)] argv) :env {}})]
      (let [id "nido-ctr-00000000000000b1" run (future (start id))]
        (deref making 5000 nil)
        (let [removal (future (ask :remove! id))]
          (is (= :waits (deref removal 300 :waits)) "not confirmed while the container is still being made")
          (deliver made true)
          (is (= -1 (:exit (deref run 5000 nil))) "its starter is told")
          (is (= {:removed true} (deref removal 5000 nil))))
        (is (= #{} @held) "nothing is left of it"))
      (testing "one asked for before its start reached the core is never made"
        (let [id "nido-ctr-00000000000000b2"]
          (is (= {:removed true} (ask :remove! id)))
          (reset! argvs [])
          (is (re-find #"given up" (str (:refused (start id)))))
          (is (not-any? #{"run"} @argvs))))
      (testing "one on the core's control socket holds back a start a session asked for"
        (doseq [[verb end] {:remove! {:removed true} :end! {:ended true}}]
          (let [id (str "nido-ctr-00000000000000c" (if (= :end! verb) 1 2))]
            (reset! argvs [])
            (is (= end (select-keys (ask verb id) (keys end))) (str verb))
            (is (re-find #"given up" (str (:refused (its-start id)))) (str verb))
            (is (not-any? #{"run"} @argvs) (str verb)))))
      (testing "and waits for one under way"
        (let [id "nido-ctr-00000000000000c3" making (promise) made (promise)
              slow (fn [argv o] (when (= "run" (second argv)) (deliver making true) (deref made 5000 nil)) (call argv o))
              run  (future (container/answer-delegated slow {:verb :run :arg {:id id :argv ["true"]}} {:asker session}))]
          (deref making 5000 nil)
          (let [removal (future (ask :remove! id))]
            (is (= :waits (deref removal 300 :waits)))
            (deliver made true)
            (is (= -1 (:exit (deref run 5000 nil))))
            (is (= {:removed true} (deref removal 5000 nil)))
            (is (= #{} @held)))))
      (testing "a session's holds back none another asked for"
        (let [id "nido-ctr-00000000000000c4"]
          (is (= {:removed true} (container/answer-delegated call {:verb :remove! :arg id} {:asker session})))
          (is (= 0 (:exit (start id)))))))))

(deftest what-holds-a-unit-is-said-with-the-command-that-frees-it
  (is (str/includes? (launch/held-for "nido-ctr-0123456789abcdef" "no answer") "no answer"))
  (is (str/includes? (launch/held-for "nido-ctr-0123456789abcdef" "no answer") "docker rm -f nido-ctr-0123456789abcdef"))
  (is (not (str/includes? (launch/held-for "a-nonce" "no answer") "docker"))))

(deftest a-job-acts-only-on-the-jobs-it-opened
  (let [labels {"nido-ctr-0123456789abcdef" "nido-ctr-aaaaaaaaaaaaaaaa"
                "nido-ctr-bbbbbbbbbbbbbbbb" ""}
        calls (atom [])
        call (fn [argv _]
               (swap! calls conj argv)
               (if (= "inspect" (second argv))
                 (if-let [v (get labels (last argv))] {:exit 0 :out (str (if (= "" v) "<no value>" v) "\n")} {:exit 1 :err "No such"})
                 {:exit 0 :out "" :err ""}))]
    (with-redefs [container/delegated? (constantly false)]
      (is (:refused (container/answer-delegated call {:verb :end! :arg "nido-ctr-0123456789abcdef"} {:privileged? false}))
          "no asker, no answer")
      (is (:refused (container/answer-delegated call {:verb :end! :arg "nido-ctr-0123456789abcdef"}
                                                {:asker "nido-ctr-cccccccccccccccc"}))
          "another Job's Job")
      (is (:refused (container/answer-delegated call {:verb :remove! :arg "nido-ctr-bbbbbbbbbbbbbbbb"}
                                                {:asker "nido-ctr-aaaaaaaaaaaaaaaa"}))
          "one the core opened for itself")
      (is (not (:refused (container/answer-delegated call {:verb :end! :arg "nido-ctr-0123456789abcdef"}
                                                     {:asker "nido-ctr-aaaaaaaaaaaaaaaa"})))
          "its own"))))

(deftest what-an-asker-may-pass-to-a-job
  (doseq [k ["NIDO_CORE_JOB" "CLAUDE_CONFIG_DIR" "LANG" "JAVA_OPTS" "JAVA_TOOL_OPTIONS" "GIT_AUTHOR_NAME"]]
    (is (container/asker-env? k) k))
  (doseq [k ["PATH" "DOCKER_HOST" "DOCKER_CONFIG" "BUILDKIT_HOST" "LD_PRELOAD" "HOME" "NIDO_JOB_TOKEN"
             "NIDO_CTL_SOCKET" "NIDO_SECRETS" "NIDO_GITHUB_TOKEN" "NOTION_TOKEN" "bad name" "A=B"]]
    (is (not (container/asker-env? k)) k)))

(deftest a-launcher-in-another-container-is-gone-once-its-container-is
  (with-redefs [container/delegated? (constantly false)]
    (let [answer (fn [res] (fn [_ _] res))
          t0 (.toEpochMilli (java.time.Instant/parse "2026-12-18T10:00:00Z"))]
      (is (false? (container/host-running? (answer {:exit 1 :err "Error: No such container: nido-b-cli"}) "nido-b-cli" t0)))
      (is (false? (container/host-running? (answer {:exit 0 :out "false 2026-12-18T09:00:00Z\n"}) "nido-b-cli" t0))
          "stopped")
      (is (false? (container/host-running? (answer {:exit 0 :out "true 2026-12-18T10:05:00.123456789Z\n"}) "nido-b-cli" t0))
          "replaced under its name, or started again, since the launcher started")
      (is (nil? (container/host-running? (answer {:exit 0 :out "true 2026-12-18T09:59:00Z\n"}) "nido-b-cli" t0))
          "running since before: only the container itself could tell")
      (is (nil? (container/host-running? (answer {:exit 1 :err "Cannot connect"}) "nido-b-cli" t0))
          "a runtime that does not answer tells nothing")
      (is (nil? (container/host-running? (answer {:exit 1 :err "Error response from daemon: nido gate: container nido-b-cli could not be read, so nothing was done to it: the runtime answered 500"})
                                         "nido-b-cli" t0))
          "nor is one the gate could not read")
      (is (nil? (container/host-running? (answer {:exit 1 :err "Error response from daemon: container nido-b-cli is not one the gate acts on"})
                                         "nido-b-cli" t0))
          "r2-cutover B1: a container a gate will not read (another clutch's, CI's) is held, never gone"))))

(deftest a-ci-gate-is-not-nido-s-runtime
  ;; r2-cutover B1: a session's container and a CI Job have the CI gate as DOCKER_HOST for CI's own
  ;; docker calls; everything of nido's they ask the core for, over core.sock with their token
  (let [reaches? #'container/reaches-runtime?]
    (is (not (reaches? "tcp://nido-mothership-ci-gate:2375" false)) "a session's / a CI Job's DOCKER_HOST")
    (is (not (reaches? "tcp://nido-build-s-ci-gate:2375" false)))
    (is (reaches? "tcp://nido-mothership-gate:2375" false) "the core's and intake's: the clutch gate")
    (is (reaches? "tcp://nido-a-ci-gate:2375" true) "a mounted socket is the runtime's")
    (is (not (reaches? nil false)))
    (is (not (reaches? "" false)))))

(deftest what-a-job-commits-is-signed-and-a-ci-job-is-given-no-signer
  ;; decision 18
  (let [argv (fn [ci] (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :user "1:1" :clutch "a"
                                           :volumes (container/volumes "" "a") :image "nido:abc" :network "nido-a" :ci ci}
                                          ["true"] {:dir "/w" :env {"GIT_CONFIG_COUNT" "0"}}))
        signer? #(boolean (some (fn [m] (str/includes? m "signer")) (pairs % "--mount")))
        env #(set (pairs % "-e"))]
    (is (signer? (argv nil)))
    (is (every? (env (argv nil)) ["JJ_CONFIG=/etc/nido/jj-signing.toml" "GIT_CONFIG_KEY_0=commit.gpgSign" "GIT_CONFIG_VALUE_0=true"]))
    (is (not-any? #(re-find #"signer-key" %) (pairs (argv nil) "--mount")) "the key's volume, never")
    (let [ci (argv {:network "nido-a-ci" :docker-host "tcp://x" :tmpdir "/t"})]
      (is (not (signer? ci)))
      (is (contains? (env ci) "JJ_CONFIG=/etc/nido/jj-signing.toml") "what jj would commit there fails, never goes unsigned")
      (is (not-any? #(str/starts-with? % "GIT_CONFIG_KEY") (env ci))))))

(deftest a-job-joins-the-clutch-network-and-runs-in-its-sessions-image
  (let [argv (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :user "1:1" :clutch "a"
                                  :volumes (container/volumes "" "a") :image "nido:abc" :network "nido-a"}
                                 ["true"] {:dir "/w" :env {}})]
    (is (= ["nido-a"] (pairs argv "--network")) "a unit's turn reaches its session's services by name")
    (is (some #{"type=bind,src=/sys/fs/cgroup,dst=/nido/host-cgroup,readonly"} (pairs argv "--mount"))
        "review3 #7: admission in a Job reads the runtime's pressure, read-only"))
  ;; r4-core 7: the image a Job runs in is read from the session's container, never a file a Job writes
  (let [id1 (str "sha256:" (apply str (repeat 64 "1")))
        id0 (str "sha256:" (apply str (repeat 64 "0")))
        rows [["nido-a-p-s1" "/nido/code/p/.worktrees/s1" id1]
              ["nido-a-p-main" "/nido/code/p" id0]
              ["ci-x" "/nido/code/q" id1]
              ["nido-a-p-tagged" "/nido/code/r" "nido-session-p:1"]]]
    (is (= id1 (container/image-in rows "a" "/nido/code/p/.worktrees/s1/src")) "the nearest worktree's")
    (is (= id0 (container/image-in rows "a" "/nido/code/p")))
    (is (nil? (container/image-in rows "a" "/nido/code/p2")) "a prefix that is no parent names none")
    (is (nil? (container/image-in rows "a" "/nido/code/q")) "a container not named as the clutch's own is not read")
    (is (nil? (container/image-in rows "a" "/nido/code/r")) "only a content id is run, never a name")
    (is (nil? (container/image-in rows "b" "/nido/code/p")) "another clutch's sessions name none")))

(deftest a-capped-jobs-jvm-sizes-its-heap-to-the-cap-silently
  (let [argv #(container/run-argv {:id "nido-ctr-0123456789abcdef" :caps %1 :user "1:1" :clutch "a"
                                   :volumes (container/volumes "" "a") :image "nido:abc"}
                                  ["clojure" "-M:test"] {:dir "/w" :env %2})]
    (is (= ["JAVA_OPTS=-XX:MaxRAMPercentage=75"] (filter #(str/starts-with? % "JAVA_OPTS") (pairs (argv {:memory 1024} {}) "-e")))
        "by JAVA_OPTS, which the clojure CLI passes on without a word on stderr")
    (is (= ["JAVA_OPTS=-XX:MaxRAMPercentage=75 -Dx=1"]
           (filter #(str/starts-with? % "JAVA_OPTS") (pairs (argv {:memory 1024} {"JAVA_OPTS" "-Dx=1"}) "-e")))
        "before the Job's own, which may name its own -Xmx")
    (is (= ["JAVA_OPTS=-XX:MaxRAMPercentage=75 -Xmx2g"]
           (filter #(str/starts-with? % "JAVA_OPTS")
                   (pairs (argv {:memory 1024} {"JAVA_OPTS" "-XX:MaxRAMPercentage=30 -Xmx2g"}) "-e")))
        "not after the share of its opener's own cap, which a Job opened by a Job inherits and which would win")
    (is (= ["JAVA_OPTS=-XX:MaxRAMPercentage=30"]
           (filter #(str/starts-with? % "JAVA_OPTS")
                   (pairs (argv (:caps (nido.platform.enclosure/make {:kind :job :id "x"} :job {:driver :container})) {}) "-e")))
        "under the class's default cap, shared by all a Job starts, two JVMs fit")
    (is (not-any? #(re-find #"JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS" %) (pairs (argv {:memory 1024} {}) "-e")))
    (is (empty? (filter #(str/starts-with? % "JAVA_OPTS") (pairs (argv {} {}) "-e"))) "uncapped: the JVM's own default")))

(deftest a-job-may-ask-for-the-census-image-and-no-other
  ;; review3 #8: the census runs in its own image, which the core builds FROM the release;
  ;; round 4: asked only by its anchor, which spells its content id — never by a tag a build moves
  (let [pin (str "nido-pin:" (apply str (repeat 64 "c")))]
    (is (= pin (:image (container/job-caps {:image pin}))) "the census's or a session image, by its anchor"))
  (doseq [other ["alpine" "nido:x" "nido-census:latest" "nido-census:0123456789ab" "nido-census:0123456789ab;x"
                 "nido-session-p:0123456789ab" (str "sha256:" (apply str (repeat 64 "c"))) "nido-pin:abc"]]
    (is (nil? (:image (container/job-caps {:image other}))) other))
  ;; r4-core 5: run by the content id the anchor spells, never by a tag
  (let [hex  (apply str (repeat 64 "e"))
        id   (str "sha256:" hex)
        seen (atom [])
        call (fn [argv _] (swap! seen conj argv) (if (= id (last argv)) {:exit 0 :out (str id "\n")} {:exit 1 :out ""}))]
    (is (= id (#'container/image-id-of call (str "nido-pin:" hex))) "an anchor is looked up by the id it spells")
    (is (every? #(= id (last %)) @seen) "and never by its tag, which need not exist")
    (let [argv (:argv (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {:image (str "nido-pin:" hex)}}
                                           ["true"] {:dir "/w" :env {} :image-id id}))]
      (is (some #{id} argv) "its container runs from that id")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NIDO_CONTAINER_IMAGE"
                        (with-redefs [container/image-for (constantly nil)]
                          (when-not (System/getenv "NIDO_CONTAINER_IMAGE")
                            (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {:image "alpine"}}
                                                 ["true"] {:dir "/w" :env {}}))
                          (throw (ex-info "NIDO_CONTAINER_IMAGE set here" {}))))
      "any other is ignored: a Job with no image of its own runs in the release's alone"))

;; Row 6-0's fault hid a second one: a docker nobody could ask read as "no session has this worktree",
;; and the Job ran in the clutch's image, without its project's toolchain.
(deftest a-job-of-a-sessions-worktree-runs-its-image-or-does-not-start
  (with-root
    (fn [root]
      (let [img (str "sha256:" (apply str (repeat 64 "5")))
            log (fs/file root "log") bin (fs/file root "docker") n (atom 0)
            ;; the first look finds no such container where `gone`: a session went after the listing
            stub! (fn [ps inspect]
                    (spit bin (str "#!/bin/sh\necho \"$*\" >> " log "\ncase \"$1\" in\n"
                                   "ps) " ps ";;\ninspect) " inspect ";;\nrun) echo cid;;\nesac\n"))
                    (fs/set-posix-file-permissions bin "rwxr-xr-x") (spit log ""))
            row   (str "printf '/nido-a-p-s1\\t/nido/code/w/s1\\t" img "\\n'")
            submitted (atom [])
            runner {:submit (fn [c] (swap! submitted conj c) (deliver (promise) {:events [{:at 1000}] :position 1}))}
            ;; as the core starts one: under its Attempt's own recorder, in its operator's Enclosure
            start (fn [dir call-ms]
                    (binding [launch/*recorder* (#'turn/recorder runner "ws" "j" (swap! n inc) 0 nil)
                              launch/*enclosure* (enclosure/make {:kind :operator :id "operator:x"} :operator {})]
                      (with-redefs [launch/inherited-enclosure   (constantly nil)
                                    container/delegated?         (constantly false)
                                    container/clutch-name        (constantly "a")
                                    container/runtime            (constantly (str bin))
                                    container/call-ms            call-ms
                                    enclosure/wrap (fn [enc argv opts]
                                                     (if (= :job (:class enc))
                                                       (#'container/wrap enc argv opts)
                                                       {:argv argv :env {}}))]
                        (launch/start-attempt! {:id "j" :attempt @n :argv ["claude"] :dir dir} ctr-enclosure))))
            ran   (fn [] (first (filter #(str/starts-with? % "run ") (str/split-lines (slurp log)))))]
        (testing "the image its session's container runs"
          (stub! "echo nido-a-p-s1" row)
          (is (:started (start "/nido/code/w/s1/src" 20000)) (slurp log))
          (is (str/includes? (str (ran)) (str " " img " ")))
          (is (= :record-attempt (get-in (first @submitted) [:command :command])) "its record was committed"))
        (testing "a session that went after the listing: they are listed again"
          (stub! "echo nido-a-p-s1" (str "if [ -e " root "/looked ]; then " row "; else touch " root
                                         "/looked; echo 'Error: No such container: nido-a-p-s0' >&2; exit 1; fi"))
          (is (:started (start "/nido/code/w/s1" 20000)))
          (is (str/includes? (str (ran)) (str " " img " "))))
        (testing "a docker that could not be asked: nothing starts, and why is said"
          (doseq [[what ps inspect why call-ms]
                  [["refused the listing" "echo 'permission denied' >&2; exit 1" row #"docker ps exited 1: permission denied" 20000]
                   ["refused the look" "echo nido-a-p-s1" "echo 'cannot connect' >&2; exit 1" #"docker inspect exited 1: cannot connect" 20000]
                   ["never found them" "echo nido-a-p-s1" "echo 'No such container: x' >&2; exit 1" #"docker inspect exited 1: No such container" 20000]
                   ["did not answer" "exec sleep 20" row #"docker ps did not answer within its deadline" 1500]]]
            (stub! ps inspect)
            (let [st (start "/nido/code/w/s1" call-ms)]
              (is (= [false :enclosure-failed] ((juxt :started :refused) st)) what)
              (is (re-find #"the image its session runs could not be read" (str (:because st))) what)
              (is (re-find why (str (:because st))) what)
              (is (not (contains? st :may-run)) what)
              (is (nil? (ran)) what)))
          (fs/delete bin)
          (let [st (start "/nido/code/w/s1" 20000)]
            (is (= [false :enclosure-failed] ((juxt :started :refused) st)) "one that is not there")
            (is (re-find #"docker ps could not be started" (str (:because st))))))
        (testing "asked, and no session's container has this worktree: the clutch's own image is looked to"
          (doseq [[ps inspect] [["true" "exit 1"] ["echo nido-a-p-s1" row]]]
            (stub! ps inspect)
            (binding [launch/*recorder* {:owner (fn [_] {:recorded :committed :position 0 :committed-at 1})}
                      launch/*enclosure* (enclosure/make {:kind :operator :id "operator:x"} :operator {})]
              (with-redefs [container/clutch-name (constantly "a") container/runtime (constantly (str bin))]
                (is (nil? (container/image-for "/nido/code/w/s2")))
                (is (str/includes? (slurp log) "ps -a") "it was asked")))))))))

(deftest a-job-asked-of-the-core-is-refused-where-its-image-could-not-be-read
  (with-redefs [container/delegated? (constantly false)
                container/image-for  (fn [_] (throw (ex-info "the image its session runs could not be read: docker ps exited 1: x" {})))]
    (let [calls (atom [])]
      (is (= {:refused "the image its session runs could not be read: docker ps exited 1: x"}
             (container/answer-delegated (fn [& c] (swap! calls conj c) {:exit 0 :out "" :err ""})
                                         {:verb :run :arg {:id "nido-ctr-0123456789abcde1" :argv ["x"] :dir "/nido/code/w"}})))
      (is (not-any? #(= "run" (second (first %))) @calls)))))

(deftest a-job-runs-in-its-clutch-s-zone-unless-its-asker-names-one
  (let [zone-env @#'container/zone-env]
    (is (= {"TZ" "Asia/Tokyo"} (zone-env {} "Asia/Tokyo") (zone-env {"TZ" ""} "Asia/Tokyo")))
    (is (nil? (zone-env {"TZ" "UTC"} "Asia/Tokyo")) "a test that sets its own zone keeps it")
    (is (nil? (zone-env {} nil)))
    (with-redefs [container/zone-env (fn [_ _] {"TZ" "Asia/Tokyo"})
                  container/image-for (constantly "sha256:x")]
      (let [{:keys [argv env]} (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {}} ["true"] {:dir "/w" :env {}})]
        (is (= "Asia/Tokyo" (get env "TZ")) "its value goes in the runtime CLI's environment")
        (is (some #(= ["-e" "TZ"] %) (partition 2 1 argv)) "which its argv names")))))

;; r2-core I6: what the core sets itself never crosses from an asker; a turn's variables only as the
;; asker's own container was labelled with them
(deftest an-asker-never-poses-as-another-turn-or-names-what-the-core-sets
  (doseq [k ["GH_TOKEN" "GITHUB_TOKEN" "NIDO_CLAUDE_ACCOUNT" "NIDO_VERB"]]
    (is (not (container/asker-env? k)) k))
  (let [mine (container/scope-labels {"NIDO_CORE_WS" "ws-a" "NIDO_CORE_UNIT" "u1" "NIDO_CORE_JOB" "j1"})]
    (is (= {"nido.core.NIDO_CORE_WS" "ws-a" "nido.core.NIDO_CORE_UNIT" "u1" "nido.core.NIDO_CORE_JOB" "j1"} mine))
    (is (= {"NIDO_CORE_WS" "ws-a" "NIDO_CORE_JOB" "j2" "LANG" "C"}
           (container/scoped-env mine {"NIDO_CORE_WS" "ws-a" "NIDO_CORE_JOB" "j2" "LANG" "C"}))
        "its own workstream, and a Job of its turn")
    (is (= {"LANG" "C"} (container/scoped-env mine {"NIDO_CORE_WS" "ws-b" "NIDO_CORE_UNIT" "u9" "LANG" "C"}))
        "never another workstream's or unit's")
    (is (= {} (container/scoped-env nil {"NIDO_CORE_WS" "ws-a" "NIDO_CORE_JOB" "j1" "NIDO_CORE_DEADLINE" "1"}))
        "a container whose labels cannot be read is a turn of none")))

(deftest a-job-asked-for-with-an-account-starts-without-one-only-where-there-is-none
  (let [ran  (atom [])
        run! (fn [env for-call]
               (reset! ran [])
               (with-redefs [container/delegated? (constantly false)
                             container/run-argv   (fn [_ _ {:keys [env]}] ["docker" "run" (get env "NIDO_CLAUDE_ACCOUNT")])
                             container/image-for  (constantly "sha256:x")
                             nido.platform.claude-accounts/for-call for-call
                             nido.platform.claude-accounts/token-of (constantly nil)]
                 (container/answer-delegated (fn [argv _] (swap! ran conj argv) {:exit 0 :out "" :err ""})
                                             {:verb :run :env env :arg {:id "nido-ctr-0123456789abcdef" :argv ["true"]}}
                                             {:asker "nido-c-nido-w1" :asker-labels {}})))
        asks {"NIDO_CLAUDE_ACCOUNT" "its-own-choice"}
        unread (fn [_] (throw (ex-info "credential claude-token-work could not be reached" {})))]
    (let [{:keys [refused]} (run! asks unread)]
      (is (re-find #"the Claude accounts could not be read.*could not be reached" (str refused)))
      (is (= [] @ran) "and nothing is started"))
    (is (= 0 (:exit (run! asks (constantly nil)))))
    (is (= [["docker" "run" nil]] @ran) "none is listed, or every one is spent")
    (is (= 0 (:exit (run! asks (constantly {:account "work" :token "t"})))))
    (is (= [["docker" "run" "work"]] @ran) "the core's pick, never the asker's")
    (is (= 0 (:exit (run! {} unread))) "a Job that runs no agent asks for none")))

(deftest a-job-opened-from-a-session-s-shell-is-told-which-job-it-is-and-labelled-as-no-turn
  ;; Told nothing, a review verb run as its own Job opened a Job of itself, and so on without end.
  (let [ids   {"NIDO_CORE_WS" "nido/ws-a" "NIDO_CORE_JOB" "review-1"}
        env   (assoc ids "NIDO_CORE_UNIT" "u9" "LANG" "C")
        seen  (atom nil)
        run!  (fn [attempt]
                (with-redefs [container/delegated? (constantly false)
                              container/run-argv   (fn [opts _ {:keys [env]}] (reset! seen {:labels (:labels opts) :env env}) ["docker"])
                              container/image-for  (constantly "sha256:x")]
                  (container/answer-delegated (fn [_ _] {:exit 0 :out "" :err ""})
                                              {:verb :run :env env
                                               :arg {:id "nido-ctr-0123456789abcdef" :argv ["true"] :attempt attempt}}
                                              {:asker "nido-c-nido-w1" :asker-labels {"nido.session" "nido/w1"}}))
                (update @seen :env select-keys container/turn-vars))]
    (let [{:keys [env labels]} (run! "nido/ws-a/review-1/1")]
      (is (= ids env) "the Job and its stream; never a unit its asker is not")
      (is (not-any? #(str/starts-with? % "nido.core.") (keys labels)) "and it acts for no turn's sessions"))
    (is (= {} (:env (run! "nido/ws-b/review-1/1"))) "naming another Job than the one it is started for tells it nothing")))

(deftest an-inspection-of-a-job-s-container-names-it-a-container
  ;; An untyped inspect of a container that is gone goes on to ask for an image, a network, a plugin
  ;; of that name, which nido's gate refuses: its answer is then the gate's, never that it is gone,
  ;; and a Job whose container is gone is awaited until its budget runs out.
  (let [id   "nido-ctr-0123456789abcdef"
        call (fn [argv _]
               (if (and (= "inspect" (second argv)) (not= ["--type" "container"] (take 2 (drop 2 argv))))
                 {:exit 1 :out "" :err "Error response from daemon: nido gate: GET /plugins/x/json is not an endpoint the gate passes"}
                 {:exit 1 :out "" :err (str "Error response from daemon: No such container: " id)}))]
    (with-redefs [container/delegated? (constantly false)]
      (is (= {:gone true} ((:exit-status container/driver) call id)))
      (is (= {:members []} ((:members container/driver) call id)))
      (is (= {:ended true} ((:end! container/driver) call id)))
      (is (= {:gone true} (container/answer-delegated call {:verb :exit-status :arg id} {:asker "nido-c-nido-w1"}))
          "and an asker is told so too"))))

(deftest a-runtime-that-does-not-say-is-not-a-container-that-is-gone
  (let [id  "nido-ctr-0123456789abcdef"
        ask (fn [res] (with-redefs [container/delegated? (constantly false)]
                        (container/answer-delegated (constantly res) {:verb :exit-status :arg id} {:asker "nido-c-a"})))]
    (is (= {:gone true} (ask {:exit 1 :out "" :err (str "No such container: " id)})))
    (is (:unavailable (ask {:exit 1 :out "" :err "Cannot connect to the Docker daemon"})) "it could not be asked")
    (is (:refused (ask {:exit 0 :out "nido-c-b\n" :err ""})) "another's"))
  (testing "what the asker reads: a refusal to say is no word on the container"
    (with-redefs [container/delegated? (constantly true)]
      (let [core (fn [m] (constantly {:exit 0 :out (pr-str m) :err ""}))
            id   "nido-ctr-0123456789abcdef"]
        (is (= {:gone true} ((:exit-status container/driver) (core {:gone true}) id)))
        (is (= {:unavailable true :why "no"} ((:exit-status container/driver) (core {:refused "no"}) id)))
        (is (= {:unavailable true :why "no"} ((:members container/driver) (core {:refused "no"}) id)))
        (is (= {:ended false :why "no"} ((:end! container/driver) (core {:refused "no"}) id)))
        (is (= {:removed false :why "no"} ((:remove! container/driver) (core {:refused "no"}) id)))))))

;; r2-core I7: an ownership check that cannot read the owner refuses
(deftest a-job-whose-opener-cannot-be-read-is-acted-on-by-no-asker
  (let [call (fn [argv _]
               (if (= "inspect" (second argv))
                 {:exit 1 :err "Cannot connect to the Docker daemon"}
                 {:exit 0 :out "" :err ""}))]
    (with-redefs [container/delegated? (constantly false)]
      (let [r (container/answer-delegated call {:verb :end! :arg "nido-ctr-0123456789abcdef"}
                                          {:asker "nido-ctr-aaaaaaaaaaaaaaaa"})]
        (is (:unavailable r))
        (is (not (:ended r)))))))

;; G's CI gate takes a CI Job's -w as its scope: an asker hands only its own worktree's
(deftest a-ci-job-works-only-in-the-askers-own-worktree
  (is (nil? (container/ci-scope-refusal "/nido/code/brian-worktrees/feat" "/nido/code/brian-worktrees/feat")))
  (is (nil? (container/ci-scope-refusal "/nido/code/brian-worktrees/feat/" "/nido/code/brian-worktrees/feat/sub")))
  (is (container/ci-scope-refusal "/nido/code/brian-worktrees/feat" "/nido/code/brian-worktrees/other"))
  (is (container/ci-scope-refusal "/nido/code/brian-worktrees/feat" "/nido/code/brian-worktrees/feat-2"))
  (is (container/ci-scope-refusal "/nido/code/brian-worktrees/feat" "/nido/code/brian-worktrees/feat/../other"))
  (is (container/ci-scope-refusal "/nido/code" "/nido/code/brian") "never the whole code volume")
  (is (container/ci-scope-refusal nil "/nido/code/brian") "an asker whose directory is unread, none")
  (let [argv (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :clutch "b" :image "nido@sha256:x"
                                  :volumes {} :ci {:network "nido-b-ci" :docker-host "tcp://g:2375" :tmpdir "/nido/code/.ci-tmp/a"}}
                                 ["bb" "ci"] {:dir "/nido/code/a"})]
    (is (= ["nido@sha256:x" "sh" "-c" "mkdir -p \"$TMPDIR\" && exec \"$@\"" "sh" "bb" "ci"] (take-last 7 argv))
        "its temporary directory is made before it runs")
    (is (some #{"NIDO_CI_IMAGE=nido@sha256:x"} argv) "it is told the image it runs on, to start a container of its own from")
    (is (not-any? #(str/starts-with? % "NIDO_CI_IMAGE") (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :clutch "b" :image "i" :volumes {}} ["true"] {:dir "/w"}))
        "and no other Job is"))
  (is (= ["A"] (#'container/passed-names {"A" "1" "NIDO_CI_IMAGE" "sha256:other"})) "an opener's own is not handed on"))

(deftest a-pinned-anchor-is-run-by-the-id-it-spells
  ;; a refresh Job asks for its session image by its anchor, from a verb container whose process
  ;; may make no runtime call of its own: the anchor names its id, which no gate lets be moved
  (let [hex  (apply str (repeat 64 "b"))
        argv (with-redefs-fn {#'container/runtime-out (fn [_] (throw (ex-info "no lookup" {})))}
               #(:argv (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {:image (str "nido-pin:" hex)}}
                                            ["true"] {:dir "/w" :env {}})))]
    (is (some #{(str "sha256:" hex)} argv))))

(deftest a-job-handed-a-path-of-its-openers-own-container-is-refused-by-name
  (let [why #(container/unshared {} %)]
    (testing "its directory: on a volume, or the release's source, or refused"
      (doseq [d ["/nido/machine/homes/a/handed/1/x" "/nido/code/p" "/nido/cache" "/opt/nido/src" "/nido/user/.m2/r" nil]]
        (is (nil? (why {:dir d})) (str d)))
      (doseq [d ["/tmp/nido-land-1/tree" "/nido/user/x" "/nido/codex" "/nido/code/../../tmp/x" "."]]
        (is (str/includes? (str (why {:dir d})) (str " " d ",")) d)))
    (testing "a path its argv names"
      (doseq [a [["fukan" "--ledger" "/tmp/none.edn"] ["fukan" "--stats=/tmp/s.edn"]
                 ["fukan" "--ledger" "/nido/machine/a.edn,/tmp/none.edn"]
                 ["cat" "/tmp/a b"] ["fukan" "--stats=/tmp/a b.edn"] ["cat" "/var/tmp/a\tb"]
                 ["fukan" "--ledger" "/nido/machine/a b.edn,/tmp/none.edn"]]]
        (is (re-find #"/tmp/" (str (why {:dir "/nido/code/p" :argv a}))) (str a)))
      (doseq [a [["claude" "-p" "read /tmp/x and say what it holds"] ["java" "-Djava.io.tmpdir=/tmp"]
                 ["sh" "-c" "cat /tmp/x"] ["curl" "http://h/tmp/x"]
                 ["claude" "-p" "/triage-slack a log:/tmp/x, and more"] ["sh" "-c" "D=/tmp/x; mkdir $D"]]]
        (is (nil? (why {:dir "/nido/code/p" :argv a})) (str a))))
    (testing "a path a variable it is given names, but not one it merely inherits, nor one no Job is passed"
      (is (str/includes? (str (why {:env {"X_FILE" "/tmp/x"}})) "X_FILE"))
      (is (str/includes? (str (why {:env {"X_FILE" "/tmp/a b"}})) "X_FILE"))
      (is (= {"JAVA_OPTS" "-Djava.io.tmpdir=/tmp/x -Xmx2g"}
             (#'container/without-private {"JAVA_OPTS" "-Djava.io.tmpdir=/tmp/x -Xmx2g" "X" "/tmp/a b"}))
          "options are no path")
      (is (nil? (container/unshared {"X_FILE" "/tmp/x"} {:env {"X_FILE" "/tmp/x"}})))
      (is (nil? (why {:env {"TMPDIR" "/tmp/x" "GONE" nil}})))))
  (with-redefs [nido.platform.enclosure/host-registered (constantly nil)
                container/runtime? (constantly true)
                container/delegated? (constantly true)]
    (let [job (enclosure/make {:kind :job :id "a"} :job {})]
      (is (thrown-with-msg? Exception #"/tmp/t.*this container's own"
                            (enclosure/wrap job ["bb" "x"] {:dir "/tmp/t"})) "nothing is started")
      (is (:detached (enclosure/wrap job ["bb" "x"] {:dir "/nido/code/p"}))))))

(deftest a-list-a-job-inherits-loses-only-what-lies-in-its-openers-own-container
  (is (= {"PATH" "/nido/code/bin:/usr/bin" "LIST" "/nido/code/a" "PLAIN" "x,y" "NIL" nil}
         (#'container/without-private {"PATH" "/tmp/x/bin:/nido/code/bin:/usr/bin" "LIST" "/nido/code/a,/tmp/y" "PLAIN" "x,y" "NIL" nil
                                       "ONE" "/tmp/x" "ALL" "/tmp/x:/tmp/y" "OPT" "a=/tmp/x"})))
  (doseq [v ["/nido/a,/tmp/y:/z" "/nido/a:/tmp/b,/z" "/nido/a b,/tmp/y" "/tmp/a b:/c,/tmp/d" "x=/tmp/a:b" "/nido/a,/nido/../tmp/x y"]
          :let [kept (get (#'container/without-private {"X" v}) "X")]]
    (is (nil? (some-> kept (#'container/private-path))) (str v " leaves " kept))))

;; Every way a variable its opener inherited reaches a Job's container: through this process's own runtime
;; CLI, through the core, and as what `job-run` adds of this process's own. The CLI is a stand-in that,
;; as Docker does, gives a container `-e NAME=value` as it is and `-e NAME` from its own environment.
(defn- given-by-the-cli
  "What the container the runtime CLI `argv` makes, run with `env` added, holds of `names`."
  [argv env names]
  (fs/with-temp-dir [d {}]
    (let [cli (str (fs/path d "docker"))]
      (spit cli (str "#!/bin/sh\nwhile [ $# -gt 0 ]; do\n"
                     "  if [ \"$1\" = -e ]; then shift; case \"$1\" in\n"
                     "    *=*) echo \"$1\" ;;\n"
                     "    *) if printenv \"$1\" >/dev/null; then echo \"$1=$(printenv \"$1\")\"; fi ;;\n"
                     "  esac; fi\n  shift\ndone\n"))
      (fs/set-posix-file-permissions cli "rwxr-xr-x")
      (let [r (launch/call! (into [cli] (rest argv)) {:timeout-ms 20000 :env env})]
        (assert (= 0 (:exit r)) (pr-str r))
        (select-keys (into {} (map #(str/split % #"=" 2)) (str/split-lines (str (:out r)))) names)))))

(def ^:private inherited-lists
  {"NIDO_INPUT_PATHS" "/nido/code/a:/tmp/y" "NIDO_COMMAS" "/var/tmp/z,/nido/code/b" "NIDO_PLAIN" "x,y"
   "NIDO_ONE" "/tmp/x" "NIDO_ALL" "/tmp/x:/var/tmp/y" "JAVA_OPTS" "/nido/code/j,/tmp/j"})

(def ^:private handed-lists
  {"NIDO_INPUT_PATHS" "/nido/code/a" "NIDO_COMMAS" "/nido/code/b" "NIDO_PLAIN" "x,y"})

(deftest a-job-this-process-starts-itself-holds-no-private-item-of-a-list-it-inherits
  (with-redefs [nido.platform.enclosure/host-registered (constantly nil)
                container/runtime? (constantly true)
                container/delegated? (constantly false)
                container/image-for (constantly "sha256:x")
                ;; the test's own process inherited none of them: as if it had
                container/unshared (constantly nil)]
    (doseq [caps [{} {:memory (* 4 1024 1024 1024)}]]
      (let [job (enclosure/make {:kind :job :id "a"} :job caps)
            w   (enclosure/wrap job ["true"] {:dir "/nido/code/p" :env inherited-lists})
            ;; as every start of the launcher's puts the two together
            got (given-by-the-cli (:argv w) (merge inherited-lists (:env w)) (keys inherited-lists))]
        (is (= handed-lists (dissoc got "JAVA_OPTS")))
        (is (str/includes? (str (get got "JAVA_OPTS")) "/nido/code/j"))
        (is (not (str/includes? (str (get got "JAVA_OPTS")) "/tmp/")) "nor one passed by value")))))

(deftest a-job-the-core-starts-for-another-holds-no-private-item-of-a-list-its-asker-inherits
  (let [w     (with-redefs [nido.platform.enclosure/host-registered (constantly nil)
                            container/runtime? (constantly true)
                            container/delegated? (constantly true)
                            container/unshared (constantly nil)]
                (enclosure/wrap (enclosure/make {:kind :job :id "a"} :job {}) ["true"]
                                {:dir "/nido/code/p" :env inherited-lists}))
        arg   (clojure.edn/read-string (last (:argv w)))
        ;; what `nido:runtime:job` reads of its own environment and sends
        sent  (select-keys (merge inherited-lists (:env w)) (:env-names arg))]
    (doseq [[who asks] {"another container" {:asker "nido-c-nido-w1" :asker-labels {}} "the control socket" {:privileged? true}}
            env [sent inherited-lists]]
      (let [got (atom nil)]
        (with-redefs [container/image-for (constantly "sha256:x")]
          (is (= 0 (:exit (container/answer-delegated
                           (fn [argv {:keys [env]}]
                             (reset! got (given-by-the-cli argv env (keys inherited-lists)))
                             {:exit 0 :out "" :err ""})
                           {:verb :run :env env :arg (dissoc arg :env-names)} asks)))))
        (is (= handed-lists (dissoc @got "JAVA_OPTS")) who)
        (is (not (str/includes? (str (get @got "JAVA_OPTS")) "/tmp/")) who)))))

(deftest a-turn-s-variable-cut-of-a-private-path-labels-no-job-as-that-turn-s
  ;; an asker of turn ws-a names ws-b with a private path behind it, which its own labels never match:
  ;; what is left once that is cut must not label the Job as ws-b's
  (let [ran (atom nil) ws "nido/ws-b:/tmp/y"]
    (with-redefs [container/image-for (constantly "sha256:x")]
      (container/answer-delegated (fn [argv _] (reset! ran argv) {:exit 0 :out "" :err ""})
                                  {:verb :run :env {"NIDO_CORE_WS" ws "NIDO_CORE_JOB" "j"}
                                   :arg {:id "nido-ctr-0123456789abcdef" :argv ["true"] :attempt (str ws "/j/1")}}
                                  {:asker "nido-c-nido-w1" :asker-labels {"nido.core.NIDO_CORE_WS" "nido/ws-a"}}))
    (is (some #{"nido.opener=nido-c-nido-w1"} (pairs @ran "--label")))
    (is (not-any? #(str/starts-with? % "nido.core.NIDO_CORE_WS=") (pairs @ran "--label")))))

(deftest a-job-is-given-its-clutch-s-zone-only-where-it-names-no-private-path
  (doseq [[zone given] {"Asia/Tokyo" {"TZ" "Asia/Tokyo"} "/tmp/zone" {}}]
    (with-redefs [container/zone-env (fn [_ _] {"TZ" zone})
                  container/image-for (constantly "sha256:x")]
      (let [{:keys [argv env]} (#'container/job-run {:id "nido-ctr-0123456789abcdef" :caps {}} ["true"] {:dir "/nido/code/p" :env {}})]
        (is (= given (given-by-the-cli argv (merge {"TZ" nil} env) ["TZ"])) zone)))))

(deftest the-core-refuses-a-job-asked-with-such-a-path
  (let [ran (atom [])
        r (container/answer-delegated (fn [argv _] (swap! ran conj argv) {:exit 0 :out "" :err ""})
                                      {:verb :run :arg {:id "nido-ctr-0123456789abcdef" :dir "/tmp/t" :argv ["x"]}})]
    (is (str/includes? (str (:refused r)) "/tmp/t"))
    (is (empty? @ran))))

(deftest what-the-live-jobs-name-is-read-whole-or-not-at-all
  (let [answers (fn [ps inspect] (fn [argv _] (if (= "ps" (second argv)) ps inspect)))]
    (is (= "" (container/live-jobs-text (answers {:exit 0 :out "\n"} nil))) "no Job lives")
    (is (= "all" (container/live-jobs-text (answers {:exit 0 :out "nido-ctr-aaaaaaaaaaaaaaaa\nnido-ctr-bbbbbbbbbbbbbbbb\n"} {:exit 0 :out "all"}))))
    (is (= "" (container/live-jobs-text (answers {:exit 0 :out "adoring_turing\n"} {:exit 0 :out "all"}))) "a build's step labelled a Job's is none")
    (is (nil? (container/live-jobs-text (answers {:exit 1 :err "no"} nil))))
    (is (nil? (container/live-jobs-text (answers {:exit 0 :out "nido-ctr-aaaaaaaaaaaaaaaa"} {:exit 1 :err "No such container"}))))))

(defn- ci-runtime
  "A runtime's CLI over `state`, an atom of {:jobs {id {:dir :status :ci?}} :containers|:networks|:volumes
   {name {:owner :by}}}: what the driver asks of it to clear a CI Job's leftovers, and what is then
   gone. `log` keeps each argv."
  [state log]
  (let [opt (fn [argv k] (set (keep (fn [[a b]] (when (= "--filter" a) (when (str/starts-with? b k) (subs b (count k))))) (partition 2 1 argv))))
        ok  (fn [out] {:exit 0 :out out :err ""})
        ls  (fn [kind argv] (let [owner (first (opt argv "label=nido-ci.owner="))]
                              (ok (str/join "\n" (for [[n m] (get @state kind) :when (= owner (:owner m))]
                                                (str (if (= :volumes kind) n (:id m n)) "\t" n "\t" (:by m)))))))
        ;; what the runtime takes away is what has that id, or, of a volume, that name
        gone (fn [s kind x] (update s kind (fn [m] (into {} (remove (fn [[n v]] (= x (if (= :volumes kind) n (:id v n))))) m))))]
    (fn [argv _]
      (swap! log conj argv)
      (let [[_ a b] argv named (fn [n] (drop-while #(str/starts-with? % "-") (drop n argv)))]
        (cond
          (= "inspect" a)
          (if-let [{:keys [dir ci?]} (get-in @state [:jobs (last argv)])]
            (ok (str "\"" dir "\"\t{\"nido-c1\":{}" (when ci? ",\"nido-c1-ci\":{}") "}\n"))
            {:exit 1 :out "" :err "Error: No such container"})
          (and (= "ps" a) (seq (opt argv "network=")))
          (ok (str/join "\n" (for [[id j] (:jobs @state) :when (and (:ci? j) ((opt argv "status=") (:status j)))] id)))
          (= "ps" a) (ls :containers argv)
          (= ["network" "ls"] [a b]) (ls :networks argv)
          (= ["volume" "ls"] [a b]) (ls :volumes argv)
          (= "rm" a) (do (swap! state (fn [s] (reduce (fn [s n] (-> s (gone :containers n) (update :jobs dissoc n))) s (named 2)))) (ok ""))
          (= ["network" "rm"] [a b])
          (if (seq (:containers @state)) {:exit 1 :out "" :err "has active endpoints"}
              (do (swap! state (fn [s] (reduce #(gone %1 :networks %2) s (named 3)))) (ok "")))
          (= ["volume" "inspect"] [a b])
          (if-let [v (get-in @state [:volumes (last argv)])] (ok (str (:owner v) "\t" (:by v) "\n")) {:exit 1 :out "" :err "Error: No such volume"})
          (= ["volume" "rm"] [a b]) (do (swap! state (fn [s] (reduce #(update %1 :volumes dissoc %2) s (named 3)))) (ok ""))
          :else {:exit 1 :out "" :err (str "unasked " argv)})))))

(deftest a-ci-job-killed-in-the-middle-of-its-compose-stack-leaves-nothing-of-it
  (let [job "nido-ctr-aaaaaaaaaaaaaaaa" next-job "nido-ctr-bbbbbbbbbbbbbbbb"
        w1 "/nido/code/brian-worktrees/w1"
        of (fn [w by] {:owner (str "c1:" w) :by by})
        stack {:jobs {job {:dir w1 :status "exited" :ci? true}}
               :containers {"ci-pg" (of w1 job) "ci-app" (of w1 job)
                            "ci-by-hand" (of w1 "nido-c1-brian-w1") "ci-other" (of (str w1 "-b") next-job)}
               :networks {"ci-net" (of w1 job)}
               :volumes {"ci-pgdata" (of w1 job) "ci-kept" (of w1 "nido-c1-brian-w1")}}
        remove! (:remove! container/driver)
        run (fn [state] (let [s (atom state) log (atom [])
                              s* (atom nil)]
                          (with-redefs [container/runtime? (constantly true)
                                        container/delegated? (constantly false)
                                        container/clutch-name (constantly "c1")]
                            (reset! s* (remove! (ci-runtime s log) job)))
                          [@s* @s @log]))]
    (testing "its own go, and the session's and another worktree's stay"
      (let [[r left] (run (update stack :containers select-keys ["ci-pg" "ci-app"]))]
        (is (= {:removed true} r))
        (is (= {:jobs {} :containers {} :networks {} :volumes {"ci-kept" (of w1 "nido-c1-brian-w1")}} left)))
      (let [[r left] (run stack)]
        (is (= {:removed true} r))
        (is (= #{"ci-by-hand" "ci-other"} (set (keys (:containers left)))))))
    (testing "nothing of it is touched while another CI Job of the worktree has not ended"
      (doseq [status ["running" "created"]]
        (let [[r left] (run (assoc-in stack [:jobs next-job] {:dir w1 :status status :ci? true}))]
          (is (= {:removed true} r) "the ended Job's own container goes")
          (is (= [(:containers stack) (:networks stack) (:volumes stack)] ((juxt :containers :networks :volumes) left)) status))))
    (testing "one of another worktree holds nothing back"
      (let [[_ left] (run (assoc-in stack [:jobs next-job] {:dir (str w1 "-b") :status "running" :ci? true}))]
        (is (not (contains? (:containers left) "ci-pg")))))
    (testing "a Job that is no CI's asks for nothing to be cleared"
      (let [[r left log] (run (assoc-in stack [:jobs job :ci?] false))]
        (is (= {:removed true} r))
        (is (= (:containers stack) (:containers left)))
        (is (= 2 (count log)))))
    (testing "a runtime that does not answer keeps the Job's container, so the next pass tries again"
      (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false) container/clutch-name (constantly "c1")]
        (let [r (remove! (fn [_ _] {:timed-out true}) job)]
          (is (false? (:removed r))))))))

(deftest what-took-a-name-of-an-ended-cis-stays
  ;; codex-sessions finding 4: a new Job removes the leftover ci-pg and makes its own under that name
  ;; between the listing and the removal, which then took the new one away by the name
  (let [job "nido-ctr-aaaaaaaaaaaaaaaa" late "nido-ctr-bbbbbbbbbbbbbbbb" w1 "/nido/code/brian-worktrees/w1"
        of (fn [by id] {:owner (str "c1:" w1) :by by :id id})
        after (fn [kind rm-argv]
                (let [s (atom {:jobs {job {:dir w1 :status "exited" :ci? true}}
                               kind {"ci-x" (of job "0ld")}})
                      log (atom []) ask (ci-runtime s log) once (atom false)
                      call (fn [argv opts]
                             ;; another process's start, right before the removal is asked for
                             (when (and (= rm-argv (take (count rm-argv) (rest argv))) (not= job (last argv))
                                        (compare-and-set! once false true))
                               (swap! s assoc-in [kind "ci-x"] (of late "new")))
                             (ask argv opts))]
                  (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false)
                                container/clutch-name (constantly "c1")]
                    (is (= {:removed true} ((:remove! container/driver) call job))))
                  (is @once "the removal was asked for")
                  [(get-in @s [kind "ci-x" :id]) @log]))]
    (testing "a container or a network is removed by the id that was listed, in full"
      (doseq [[kind rm-argv] {:containers ["rm" "-f" "-v"] :networks ["network" "rm"]}]
        (let [[left log] (after kind rm-argv)]
          (is (= "new" left) (name kind))
          (is (every? #(some #{"--no-trunc"} %)
                      (filter #(and (some #{"--format"} %) (not-any? #{"volume"} %)
                                    (some (fn [a] (str/includes? a "nido-ci.owner")) %)) log))))))
    (testing "a volume, which has a name alone, is asked again whose it is right before its removal"
      (is (= "new" (first (after :volumes ["volume" "inspect"]))))
      (let [s (atom {:jobs {job {:dir w1 :status "exited" :ci? true}} :containers {} :networks {} :volumes {"ci-x" (of job nil)}})
            ask (ci-runtime s (atom []))]
        (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false)
                      container/clutch-name (constantly "c1")]
          (is (false? (:removed ((:remove! container/driver)
                                 (fn [argv opts] (if (= ["volume" "inspect"] (take 2 (rest argv))) {:timed-out true} (ask argv opts))) job)))
              "one that cannot be asked about is left for the next pass, which still has the Job to go by"))
        (is (= #{"ci-x"} (set (keys (:volumes @s)))))))))

(deftest what-a-ci-job-that-started-meanwhile-made-stays
  ;; r12-core nit 1: it was not there when the worktree's other CI Jobs were read
  (let [job "nido-ctr-aaaaaaaaaaaaaaaa" late "nido-ctr-bbbbbbbbbbbbbbbb" gone "nido-ctr-cccccccccccccccc"
        w1 "/nido/code/brian-worktrees/w1" of (fn [by] {:owner (str "c1:" w1) :by by})
        s (atom {:jobs {job {:dir w1 :status "exited" :ci? true}}
                 :containers {"ci-pg" (of job) "ci-older" (of gone)} :networks {} :volumes {}})
        ask (ci-runtime s (atom []))
        started? (atom false)
        call (fn [argv opts]
               (when (and (= ["ps" "-a"] (take 2 (rest argv))) (not-any? #(str/starts-with? % "network=") argv)
                          (compare-and-set! started? false true))
                 (swap! s #(-> % (assoc-in [:jobs late] {:dir w1 :status "running" :ci? true})
                               (assoc-in [:containers "ci-pg-2"] (of late)))))
               (ask argv opts))]
    (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false) container/clutch-name (constantly "c1")]
      (is (= {:removed true} ((:remove! container/driver) call job))))
    (is (= #{"ci-pg" "ci-older" "ci-pg-2"} (set (keys (:containers @s)))) "nothing goes: it may have taken any over")
    (swap! s assoc-in [:jobs late :status] "exited")
    (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false) container/clutch-name (constantly "c1")]
      (is (= {:removed true} ((:remove! container/driver) ask late))))
    (is (= {} (:containers @s)) "the last to end clears for all")))

(deftest a-stack-a-newer-ci-job-took-over-is-not-removed-with-the-one-that-made-it
  ;; codex finding 5: compose reuses unchanged containers, whose maker stays the Job that made them
  (let [job "nido-ctr-aaaaaaaaaaaaaaaa" late "nido-ctr-bbbbbbbbbbbbbbbb" w1 "/nido/code/brian-worktrees/w1"
        of {:owner (str "c1:" w1) :by job}
        state #(atom {:jobs {job {:dir w1 :status "exited" :ci? true}}
                      :containers {"ci-pg" of} :networks {"ci-net" of} :volumes {"ci-pgdata" of}})
        kept #(is (= [#{"ci-pg"} #{"ci-net"} #{"ci-pgdata"}] (map (comp set keys) ((juxt :containers :networks :volumes) @%))))
        start (fn [call id] (container/answer-delegated call {:verb :run :arg {:id id :dir w1 :argv ["x"] :caps {:ci true}}}))
        runs (fn [s ask] (fn [argv opts]
                           (if (= "run" (second argv))
                             (do (swap! s assoc-in [:jobs late] {:dir w1 :status "running" :ci? true}) {:exit 0 :out "" :err ""})
                             (ask argv opts))))]
    (with-redefs-fn {#'container/runtime? (constantly true) #'container/delegated? (constantly false)
                     #'container/clutch-name (constantly "c1") #'container/runtime-out (constantly nil)
                     #'container/job-run (fn [_ _ _] {:argv ["docker" "run"] :env {}})}
      #(do
         (testing "one started, by whatever process, before the leftovers are listed holds them back"
           (let [s (state) ask (ci-runtime s (atom [])) once (atom false)
                 call (fn [argv opts]
                        (when (and (= ["ps" "-a"] (take 2 (rest argv))) (not-any? (fn [a] (str/starts-with? a "network=")) argv)
                                   (compare-and-set! once false true))
                          (swap! s assoc-in [:jobs late] {:dir w1 :status "running" :ci? true}))
                        (ask argv opts))]
             (is (= {:removed true} ((:remove! container/driver) call job)))
             (kept s)))
         (testing "one the core is asked to start between the look and the removal starts once it is over"
           (let [s (state) log (atom []) ask (ci-runtime s log) started (atom nil)
                 run (runs s (fn [argv opts] (swap! log conj argv) (ask argv opts)))
                 call (fn [argv opts]
                        (when (and (= ["rm" "-f" "-v" "ci-pg"] (rest argv)) (nil? @started))
                          (reset! started (future (start (runs s ask) "nido-ctr-dddddddddddddddd")))
                          (is (= ::waits (deref @started 500 ::waits)) "it waits while the stack goes"))
                        (run argv opts))]
             (is (= {:removed true} ((:remove! container/driver) call job)))
             (is (= {:exit 0 :err ""} (deref @started 5000 ::never)))
             (is (= {} (:containers @s)) "and finds none of it")))
         (testing "one being started is seen: what it may take over stays"
           (let [s (state) ask (ci-runtime s (atom [])) in-run (promise) go (promise)
                 slow (let [r (runs s ask)] (fn [argv opts] (when (= "run" (second argv)) (deliver in-run true) (deref go 5000 nil)) (r argv opts)))
                 st (future (start slow "nido-ctr-eeeeeeeeeeeeeeee"))]
             (deref in-run 5000 nil)
             (let [r ((:remove! container/driver) ask job)]
               (is (false? (:removed r)) "the ended Job's container stays, so the next pass asks again")
               (is (re-find #"is being started" (:why r))))
             (deliver go true)
             (is (= {:exit 0 :err ""} (deref st 5000 ::never)))
             (is (= {:removed true} ((:remove! container/driver) ask job)))
             (kept s)))))))

(deftest a-jobs-anonymous-volumes-go-with-its-container
  ;; codex finding 6: a session image may declare VOLUME
  (let [log (atom []) job "nido-ctr-aaaaaaaaaaaaaaaa"
        s (atom {:jobs {job {:dir "/nido/code/w1" :status "exited"}} :containers {} :networks {} :volumes {}})]
    (with-redefs [container/runtime? (constantly true) container/delegated? (constantly false) container/clutch-name (constantly "c1")]
      (is (= {:removed true} ((:remove! container/driver) (ci-runtime s log) job))))
    (is (= [["docker" "rm" "-f" "-v" job]] (filter #(= "rm" (second %)) @log)))))

(deftest a-ci-run-killed-leaves-no-checkout
  (let [code (str (fs/canonicalize (fs/create-temp-dir))) wt (str code "/brian-worktrees/w1")
        job "nido-ctr-aaaaaaaaaaaaaaaa"
        tmp (nido.platform.docker-gate/ci-tmpdir code wt)
        made (fn [run] (let [d (fs/path tmp "run-checkouts" run "w1")] (fs/create-dirs d) (spit (str (fs/path d "f")) "x") d))
        fresh #(atom {:jobs {job {:dir wt :status "exited" :ci? true}} :containers {} :networks {} :volumes {}})
        end! (fn [s] (let [ask (ci-runtime s (atom []))]
                       (with-redefs-fn {#'container/mount-points (assoc @#'container/mount-points :code code)
                                        #'container/runtime? (constantly true) #'container/delegated? (constantly false)
                                        #'container/clutch-name (constantly "c1")}
                         #((:remove! container/driver) (fn [argv opts] (if (= "sh" (first argv)) (launch/call! argv opts) (ask argv opts))) job))))]
    (try
      (let [killed (made "1766600000000-1") held (made "1766600000000-2") kept (fs/path tmp "ci-runs" "r1")
            s (fresh)]
        (fs/create-dirs kept)
        (nido.platform.lock/with-lock* (container/checkout-lock "1766600000000-2") "a run" {}
          (fn []
            (is (re-find #"1766600000000-2.*has not ended" (str (:why (end! s)))) "one whose run still reads it is looked at again")
            (is (not (fs/exists? killed)))
            (is (fs/exists? held))))
        (is (= {:removed true} (end! s)) "its run ended, it goes")
        (is (not (fs/exists? held)))
        (is (fs/exists? kept) "a run's logs stay until its session is destroyed"))
      (testing "a link left where the checkouts are leads nowhere"
        (let [out (fs/path code "elsewhere" "1766600000000-3")]
          (fs/create-dirs out)
          (fs/delete-tree (fs/path tmp "run-checkouts"))
          (fs/create-sym-link (fs/path tmp "run-checkouts") (fs/path code "elsewhere"))
          (is (= {:removed true} (end! (fresh))))
          (is (fs/exists? out))
          (is (re-find #"through a link" (container/remove-below! launch/call! (str (fs/path tmp "run-checkouts")) "1766600000000-3")))
          (is (container/remove-below! launch/call! tmp "..") "nor is a path one name")))
      (finally (fs/delete-tree code)))))

(deftest the-core-reads-what-a-cis-containers-may-take-from-the-declaration
  ;; decision 28: never from who asks, and never lowered to what the machine holds
  (let [gib  1073741824
        home (str (fs/create-temp-dir))
        of   (fn [caps]
               (with-redefs-fn {#'container/own-home (constantly home)
                                #'nido.platform.host/read-host (fn [_] {:memory {:total-bytes (* 8 gib)}})}
                 #(let [argv (:argv (#'container/job-run {:id "nido-ctr-0123456789abcdef"
                                                         :caps (container/job-caps (assoc caps :image (str "nido-pin:" (apply str (repeat 64 "b")))))}
                                                        ["true"] {:dir "/nido/code/w" :env {}}))]
                    (some (fn [a] (some->> a (re-matches #"nido\.ci-memory=(.*)") second parse-long)) argv))))]
    (try
      (fs/create-dirs (fs/path home "projects" "p"))
      (spit (str (fs/path home "projects" "p" "session.edn"))
            (pr-str {:project-commands {:ci {:cmd "x" :ci-gate true :cap "20g"} :plain {:cmd "x" :cap "20g"} :none {:cmd "x" :ci-gate true}}}))
      (is (= (* 20 gib) (of {:ci true :ci-command ["p" :ci]})))
      (is (= (* 20 gib) (of {:ci true :ci-command ["p" :ci] :ci-memory (* 39 gib) :cap "39g"})) "an asker's own figure is nothing")
      (doseq [[c why] [[["p" :none] "declares none"] [["p" :plain] "is no CI"] [["p" :gone] "is not declared"]
                       [["../p" :ci] "is a path"] [["q" :ci] "is no project's"] [nil "names none"]]]
        (is (nil? (of {:ci true :ci-command c})) why))
      (is (nil? (of {:ci-command ["p" :ci]})) "a Job that is no CI Job")
      (finally (fs/delete-tree home)))))

(deftest what-the-clutchs-always-on-containers-use-is-read-together
  (let [root (str (fs/create-temp-dir))
        id   (fn [c] (apply str (repeat 64 c)))
        put! (fn [dir held cache] (fs/create-dirs (fs/path root dir))
                                  (spit (str (fs/path root dir "memory.current")) (str held "\n"))
                                  (spit (str (fs/path root dir "memory.stat"))
                                        (str "shmem 100\ninactive_file " (quot cache 3) "\nactive_file " (- cache (quot cache 3)) "\n")))
        rows (fn [& rs] {:exit 0 :out (str/join "\n" (map #(str/join "\t" %) rs))})]
    (try
      (put! (str "system.slice/docker-" (id "a") ".scope") 1000 300)
      (put! (str "docker/" (id "b")) 500 0)
      (doseq [c ["c" "d" "e" "f"]] (put! (str "docker/" (id c)) 70000 0))
      (with-redefs [nido.platform.host/runtime-cgroup-root root
                    container/clutch-name (constantly "c1")]
        (is (= 1200 (container/always-on
                     (fn [_ _] (rows [(id "a") "nido-c1-core" "c1" "core" ""] [(id "b") "nido-c1-ci-gate" "" "" ""]
                                     [(id "c") "nido-c1-p-s" "c1" "session" ""] [(id "d") "nido-c2-core" "c2" "core" ""]
                                     [(id "e") "ci-app" "" "" ""] [(id "f") "nido-ctr-1" "c1" "job" ""]))))
            "its roles and its gates, less all their file cache, under either cgroup driver; no session, Job, CI or other clutch's")
        (is (= 500 (container/always-on (fn [_ _] (rows [(id "b") "nido-c1-p-pg" "c1" "service" "p/pg"])))) "a project's service")
        (testing "a build's step says what its Dockerfile does, under a name that is none of nido's"
          (is (= 500 (container/always-on
                      (fn [_ _] (rows [(id "b") "nido-c1-p-pg" "c1" "service" "p/pg"] [(id "c") "adoring_turing" "c1" "service" "p/pg"]
                                      [(id "d") "adoring_core" "c1" "core" ""]))))))
        (is (nil? (container/always-on (fn [_ _] {:exit 1 :err "no"}))))
        (is (= 0 (container/always-on (fn [_ _] (rows [(id "c") "nido-c1-p-s" "c1" "session" ""])))) "none is no failure to read")
        (testing "one that cannot be read is no figure, never one without it"
          (fs/create-dirs (fs/path root "docker" (id "9")))
          (is (nil? (container/always-on (fn [_ _] (rows [(id "b") "nido-c1-p-pg" "c1" "service" "p/pg"] [(id "9") "nido-c1-core" "c1" "core" ""]))))))
        (testing "one that ended since it was listed costs that one read: the next listing does not name it"
          (let [listed (atom [[[(id "b") "nido-c1-p-pg" "c1" "service" "p/pg"] [(id "0") "nido-c1-cli" "c1" "cli" ""]]
                              [[(id "b") "nido-c1-p-pg" "c1" "service" "p/pg"]]])
                call   (fn [_ _] (let [l (first @listed)] (swap! listed rest) (apply rows l)))]
            (is (nil? (container/always-on call)))
            (is (= 500 (container/always-on call)))))
        (testing "a process that reaches no runtime asks the core, whoever asks"
          (is (= {:bytes 500} (container/answer-delegated (fn [_ _] (rows [(id "b") "nido-c1-p-pg" "c1" "service" "p/pg"]))
                                                          {:verb :always-on} {:asker "nido-c1-p-s"})))
          (with-redefs-fn {#'container/delegated? (constantly true)}
            #(do (is (= 7 (container/always-on (fn [argv _] (is (= ["nido:runtime:job" "always-on"] (take 2 (drop 3 argv)))) {:exit 0 :out "{:bytes 7}\n"}))))
                 (is (nil? (container/always-on (fn [_ _] {:exit 1 :err "no"}))))))))
      (finally (fs/delete-tree root)))))

(deftest a-jobs-own-figure-is-less-the-cache-it-uses-too
  ;; round 13, 5: the runtime's own figure keeps the active cache, which the kernel takes back. The
  ;; live round, row 8: the runtime's `stats` takes two seconds a container, so it is asked of none.
  (let [root (str (fs/create-temp-dir)) job "nido-ctr-00000000000000e5" full (apply str (repeat 64 "9"))
        asked (atom []) listed (atom (str full "\t" job "\n"))
        call (fn [argv _] (swap! asked conj (second argv)) {:exit 0 :out (if (= "ps" (second argv)) @listed "") :err ""})
        sample #((:sample container/driver) call job)
        d (fs/path root "nido.slice" "nido-jobs.slice" (str "docker-" full ".scope"))]
    (try
      (with-redefs [nido.platform.host/runtime-cgroup-root root
                    container/runtime? (constantly true) container/delegated? (constantly false)]
        (is (:unavailable (sample)) "listed, and its cgroup cannot be read: unknown, never 0")
        (is (nil? (container/populated? call job)))
        (fs/create-dirs d)
        (spit (str (fs/path d "memory.current")) "1000\n")
        (spit (str (fs/path d "memory.stat")) "anon 1\ninactive_file 100\nactive_file 300\n")
        (reset! asked [])
        (is (= {:usage {:mem-bytes {:value 600 :partial false}}} (sample)) "no CPU time counted, no figure of it")
        (spit (str (fs/path d "cgroup.events")) "populated 0\nfrozen 0\n")
        (is (nil? (container/populated? call job)) "empty: the runtime says whether it has ended")
        (spit (str (fs/path d "cgroup.events")) "populated 1\nfrozen 0\n")
        (is (true? (container/populated? call job)))
        (with-redefs-fn {#'container/cpu-window-ms 200}
          #(do (spit (str (fs/path d "cpu.stat")) "usage_usec 1000000\nuser_usec 1\n")
               (is (nil? (get-in (sample) [:usage :cpu-pct])) "a first reading has nothing to be measured over")
               (spit (str (fs/path d "cpu.stat")) "usage_usec 1400000\nuser_usec 1\n")
               (is (nil? (get-in (sample) [:usage :cpu-pct])) "nor has one made too soon after it")
               (Thread/sleep 400)
               (let [pct (get-in (sample) [:usage :cpu-pct :value])]
                 (is (and (int? pct) (< 20 pct 101)) "0.4 s of CPU over the 0.4 s and more since the first")
                 (is (= pct (get-in (sample) [:usage :cpu-pct :value])) "asked again at once, the same figure"))))
        (is (= [] @asked) "named once, the runtime is asked nothing more of it")
        (fs/delete-tree d)
        (reset! listed "")
        (is (= {:usage {}} (sample)) "gone: it uses nothing")
        (is (= ["ps"] @asked))
        (with-redefs [nido.platform.host/runtime-cgroup-root "/nonexistent"]
          (is (:unavailable (sample)) "no tree of cgroups here: unknown")))
      (finally (fs/delete-tree root)))))

(deftest what-a-cis-containers-use-is-read-by-the-job-that-asked
  (let [root (str (fs/create-temp-dir)) job "nido-ctr-0123456789abcdef"
        id   (fn [c] (apply str (repeat 64 c)))
        put! (fn [c held cache] (let [d (fs/path root "nido.slice" "nido-jobs.slice" (str "docker-" (id c) ".scope"))]
                                  (fs/create-dirs d)
                                  (spit (str (fs/path d "memory.current")) (str held "\n"))
                                  (spit (str (fs/path d "memory.stat")) (str "anon 1\ninactive_file 100\nactive_file " (max 0 (- cache 100)) "\n"))))
        call (fn [out] (fn [argv _] (is (= "ps" (second argv))) out))]
    (try
      (put! "a" 1000 300) (put! "b" 600 100) (put! "c" 70 0)
      (with-redefs [nido.platform.host/runtime-cgroup-root root]
        (is (= {job 1200}
               (container/ci-used (call {:exit 0 :out (str (id "a") "\t" job "\n" (id "b") "\t" job "\n"
                                                           (id "c") "\tnido-c1-brian-s\n" (id "d") "\t" job "\n")})))
            "its own alone, less the file cache; one already gone counts nothing")
        (is (= {} (container/ci-used (call {:exit 0 :out ""}))) "none")
        (is (nil? (container/ci-used (call {:exit 1 :err "no"}))) "unread is not none"))
      (finally (fs/delete-tree root)))))
