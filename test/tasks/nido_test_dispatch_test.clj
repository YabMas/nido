(ns tasks.nido-test-dispatch-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as cws]
   [nido.platform.core :as core]
   [nido.platform.enclosure.container :as container]
   [nido.platform.project :as project]
   [nido.platform.test-slot :as test-slot]
   [nido.session.run :as session-run]
   [tasks.nido-test :as nido-test]))

(def ^:private dispatch #'tasks.nido-test/dispatch)

(def ^:private unbuildable #'tasks.nido-test/unbuildable)

(defn- observed
  "Run `(dispatch args)` with nothing real started: which suite ran, with what options and shard
   count, whether it held the slot, and what a declared command was handed."
  [args {:keys [session test-command why runtime?] :or {runtime? true}}]
  (let [seen (atom {:held 0})]
    (with-redefs [tasks.nido-test/register-harness-driver! #(swap! seen update :harness (fnil inc 0))
                  container/runtime?               (constantly runtime?)
                  tasks.nido-test/session-here     (constantly session)
                  tasks.nido-test/unbuildable      (constantly why)
                  tasks.nido-test/run-argv         (fn [_ argv] (test-slot/with-slot {} {} (fn [_] (swap! seen assoc :argv argv) 0)))
                  tasks.nido-test/run-children!    (fn [opts n _report] (swap! seen assoc :suite opts :shards n) 0)
                  project/test-command             (fn [_] test-command)
                  test-slot/with-slot              (fn [_ _ f] (swap! seen update :held inc)
                                                     (f {:id "h-1" :pid 1 :arrival 1 :workstream nil
                                                         :worktree "/w" :command "c" :state :holding :since 1}))
                  session-run/run-command-in-session!
                  (fn [p s ref env] (swap! seen assoc :declared [p s ref env]) {:exit 3})]
      (let [code (binding [*err* (java.io.StringWriter.)] (dispatch args))]
        (assoc @seen :exit code)))))

(def ^:private half
  "The shards a suite takes unless told: half of the processors less two."
  (max 1 (quot (- (.availableProcessors (Runtime/getRuntime)) 2) 2)))

(deftest a-narrowed-run-takes-no-slot-wherever-it-runs
  (doseq [session [nil {:project "brian" :session "x" :worktree "/w"}]]
    (let [r (observed [":only" "nido.platform"] {:session session :test-command {:project-command :ci}})]
      (is (= 0 (:held r)) "no slot is taken, in a session or outside one")
      (is (= "nido.platform" (str (:only (:suite r)))) "nido's own suite, narrowed")
      (is (= (min 10 half) (:shards r)))
      (is (= 1 (:harness r)) "nido's own suite runs its children in the harness's driver")))
  (is (= 0 (:held (observed [":namespaces" "[a.b-test]"] {:session nil})))))

(deftest a-full-run-of-nidos-own-suite-holds-the-slot-and-sizes-for-the-machine
  (testing "outside every session"
    (let [r (observed [] {:session nil})]
      (is (= 1 (:held r)))
      (is (= half (:shards r)) "the rest of the machine is left to what else runs on it")))
  (testing ":suite :own, even from a session whose project declares something else"
    (let [r (observed [":suite" ":own"] {:session {:project "brian" :session "x" :worktree "/w"}
                                         :test-command {:project-command :ci}})]
      (is (= 1 (:held r)))
      (is (nil? (:declared r)))
      (is (= {} (:suite r)) "it is nido's own full suite")))
  (testing ":shards still says"
    (is (= 3 (:shards (observed [":shards" "3"] {:session nil}))))
    (is (= 2 (:exit (observed [":shards" "0"] {:session nil}))) "a bad :shards is refused"))
  (is (= 2 (:exit (observed [":suite" ":theirs"] {:session nil}))) "an unknown :suite is refused"))

(deftest a-session-runs-its-projects-declaration-holding-the-slot
  (let [s {:project "brian" :session "feat" :worktree "/w"}]
    (testing "a project-command, through the session, handed the hold"
      (let [r (observed [] {:session s :test-command {:project-command :ci}})]
        (is (= 1 (:held r)))
        (is (= ["brian" "feat" :ci {"NIDO_TEST_SLOT_LEASE" "h-1"}]
               (update (:declared r) 3 select-keys ["NIDO_TEST_SLOT_LEASE"])))
        (is (= 3 (:exit r)) "the run exits with the command's code")
        (is (nil? (:suite r)) "nido's own suite does not run")
        (is (nil? (:harness r))
            "r3-sessions B2: its Job is a real one — a CI Job reaches the CI gate — not the harness's")))
    (testing "a command run through the slot opens a real Job too"
      (let [r (with-redefs [tasks.nido-test/cwd (constantly "/w")] (observed ["--" "nido" "run" "ci"] {:session s}))]
        (is (= ["nido" "run" "ci"] (:argv r)))
        (is (nil? (:harness r)))))
    (testing "outside the runtime no driver of nido's encloses a Job: both run in the harness's driver"
      (let [r (observed [] {:session s :test-command {:project-command :ci} :runtime? false})]
        (is (= 1 (:harness r)))
        (is (= 3 (:exit r))))
      (let [r (with-redefs [tasks.nido-test/cwd (constantly "/w")]
                (observed ["--" "nido" "run" "ci"] {:session s :runtime? false}))]
        (is (= 1 (:harness r)))))
    (testing "none declared, or a shape platform-project refuses: refused by name, nothing run"
      (doseq [tc [nil {:error :undeclared-test-command :value "bb ci"}]]
        (let [r (observed [] {:session s :test-command tc})]
          (is (= 2 (:exit r)))
          (is (= 0 (:held r)))
          (is (nil? (:declared r)))
          (is (nil? (:suite r))))))))

(deftest a-session-whose-design-may-not-be-built-waits-for-no-slot
  (let [s {:project "nido" :session "feat" :worktree "/w"}
        in {:session s :test-command ["bb" "x"]}]
    (doseq [args [[] [":suite" ":own"] ["--" "bb" "ci"]]]
      (testing (pr-str args)
        (let [r (observed args (assoc in :why "the design is not cleared"))]
          (is (= 2 (:exit r)))
          (is (= 0 (:held r)) "refused before it queues")
          (is (= {:held 0 :exit 2} r) "and nothing runs"))
        (is (= 1 (:held (observed args in))) "once it may be built, it runs")
        (is (= 1 (:held (observed args (assoc in :session nil :why "x"))))
            "outside every session no design is asked about")))
    (is (= 0 (:exit (observed [":only" "nido.platform"] (assoc in :why "x"))))
        "a narrowed run is never held")))

(deftest a-refused-run-of-nidos-own-suite-still-writes-its-report
  (let [dir (str (fs/create-temp-dir))
        f   (str (fs/path dir "r.edn"))]
    (try
      (let [r (observed [":suite" ":own" ":report" f]
                        {:session {:project "nido" :session "feat" :worktree "/w"}
                         :why     "the design is not cleared"})]
        (is (= {:held 0 :exit 2} r) "refused, nothing run")
        (is (= {:exit 2 :children [] :failing []} (read-string (slurp f)))))
      (finally (fs/delete-tree dir)))))

(deftest a-full-suite-asks-whether-the-design-may-be-built
  (let [ask (fn [{:keys [ws entries design standing]}]
              (with-redefs [cws/turn-ws               (constantly nil)
                            cws/of-session            (fn [p n] (when (= [:nido "feat"] [p n]) ws))
                            cws/read-ws               (constantly {:entries entries})
                            standing/governing-design (constantly design)
                            standing/of-design        (constantly standing)]
                (unbuildable {:project "nido" :session "feat" :worktree "/w"})))
        ws        "ws-1"
        design    {:seq 4}
        activated [{:kind :activated}]]
    (is (nil? (ask {:ws nil})) "a session no workstream owns")
    (is (nil? (ask {:ws ws})) "a plain workstream with no design")
    (is (re-find #"holds no design" (ask {:ws ws :entries activated})))
    (is (re-find #"entry 4 of ws-1 is not cleared \(not-cleared\)"
                 (ask {:ws ws :design design :standing {:buildable? false}})))
    (is (re-find #"premise-retracted"
                 (ask {:ws ws :entries activated :design design
                       :standing {:buildable? false :blocked {:reason :premise-retracted}}})))
    (is (nil? (ask {:ws ws :entries activated :design design :standing {:buildable? true :cleared? false}}))
        "a person's grant lets it be built, so tested")
    (is (nil? (ask {:ws ws :entries [{:kind :activated} {:kind :deactivated}] :design design
                    :standing {:buildable? false}}))
        "a deactivated recipe holds nothing")))

(deftest a-session-the-registry-does-not-hold-is-asked-about-too
  (let [root (fs/create-temp-dir {:prefix "nido-test-unregistered"})
        wts  (fs/path root "p-worktrees")]
    (try
      (fs/create-dirs (fs/path root "p" ".jj"))
      (fs/create-dirs (fs/path wts "stopped" ".jj"))
      (fs/create-sym-link (fs/path wts "lite") (fs/path root "p"))
      (doseq [session ["stopped" "lite"]]
        (testing session
          (let [held (atom 0)]
            (with-redefs [nido.platform.config/read-projects      (constantly {"p" {:directory (str (fs/path root "p"))}})
                          nido.session.lifecycle/session-from-cwd (constantly nil)
                          tasks.nido-test/cwd                     (constantly (str (fs/path wts session)))
                          cws/turn-ws                             (constantly nil)
                          cws/of-session                          (fn [p n] (when (= [:p session] [p n]) "ws-1"))
                          cws/read-ws                             (constantly {:entries [{:kind :activated}]})
                          standing/governing-design               (constantly {:seq 4})
                          standing/of-design                      (constantly {:buildable? false})
                          test-slot/with-slot                     (fn [_ _ _] (swap! held inc) 0)]
              (is (= 2 (binding [*err* (java.io.StringWriter.)] (dispatch ["--" "bb" "ci"]))))
              (is (= 0 @held))))))
      (finally (fs/delete-tree root)))))

(deftest a-stopped-session-is-still-the-session-its-worktree-is
  (let [root (fs/create-temp-dir {:prefix "nido-test-stopped"})
        wt   (fs/path root "p-worktrees" "feat" "x")]
    (try
      (fs/create-dirs (fs/path root "p"))
      (fs/create-dirs (fs/path wt ".jj"))
      (fs/create-dirs (fs/path wt "src" "deep"))
      (with-redefs [nido.platform.config/read-projects   (constantly {"p" {:directory (str (fs/path root "p"))}})
                    nido.session.lifecycle/session-from-cwd (constantly nil)
                    tasks.nido-test/cwd                    (constantly (str (fs/path wt "src" "deep")))]
        (let [s (#'tasks.nido-test/session-here)]
          (is (= ["p" "feat/x"] [(:project s) (:session s)])
              "no registry entry, yet the retained worktree names its session")
          (is (= (str (fs/canonicalize wt)) (str (fs/canonicalize (:worktree s))))))
        (with-redefs [tasks.nido-test/cwd (constantly (str (fs/path root "p")))]
          (is (nil? (#'tasks.nido-test/session-here)) "the project's own checkout is no session")))
      (finally (fs/delete-tree root)))))

(deftest a-project-with-no-worktrees-yet-stops-no-one
  (let [root (fs/create-temp-dir {:prefix "nido-test-nowt"})
        wt   (fs/path root "p-worktrees" "s")]
    (try
      (fs/create-dirs (fs/path root "q"))
      (fs/create-dirs (fs/path wt ".jj"))
      (with-redefs [nido.platform.config/read-projects   (constantly (array-map "q" {:directory (str (fs/path root "q"))}
                                                                                "p" {:directory (str (fs/path root "p"))}))
                    nido.session.lifecycle/session-from-cwd (constantly nil)]
        (with-redefs [tasks.nido-test/cwd (constantly (str (fs/path root "q")))]
          (is (nil? (#'tasks.nido-test/session-here))
              "q's worktrees dir does not exist: outside every session, and nothing throws"))
        (with-redefs [tasks.nido-test/cwd (constantly (str wt))]
          (is (= ["p" "s"] ((juxt :project :session) (#'tasks.nido-test/session-here)))
              "a project after it is still found")))
      (finally (fs/delete-tree root)))))

(deftest a-lite-session-is-the-session-its-link-is-named-as
  (let [root (fs/create-temp-dir {:prefix "nido-test-lite"})
        co   (fs/path root "p")
        link (fs/path root "p-worktrees" "lite")]
    (try
      (fs/create-dirs (fs/path co ".jj"))
      (fs/create-dirs (fs/path co "src"))
      (fs/create-dirs (fs/parent link))
      (fs/create-sym-link link co)
      (with-redefs [nido.platform.config/read-projects   (constantly {"p" {:directory (str co)}})
                    nido.session.lifecycle/session-from-cwd (constantly nil)]
        (with-redefs [tasks.nido-test/cwd (constantly (str (fs/path link "src")))]
          (is (= ["p" "lite"] ((juxt :project :session) (#'tasks.nido-test/session-here)))))
        (with-redefs [tasks.nido-test/cwd (constantly (str (fs/path co "src")))]
          (is (nil? (#'tasks.nido-test/session-here)) "the checkout it links to is no session")))
      (testing "the cwd keeps the name a shell reached it by, and only that shell's"
        (let [src  (core/nido-source-dir)
              here (fn [pwd]
                     (-> (p/process {:dir (str (fs/path link "src")) :out :string :err :inherit
                                     :extra-env {"PWD" pwd}}
                                    "bb" "--config" (str (fs/path src "bb.edn"))
                                    "-e" "(require 'tasks.nido-test) (print ((var tasks.nido-test/cwd)))")
                         deref :out))]
          (is (= (str (fs/path link "src")) (here (str (fs/path link "src")))))
          (is (= (str (fs/canonicalize (fs/path co "src"))) (here (str root)))
              "a $PWD naming another directory is not taken")))
      (finally (fs/delete-tree root)))))

(deftest a-session-home-is-its-session-wherever-in-it-the-cwd-stands
  (let [root  (fs/create-temp-dir {:prefix "nido-test-home"})
        co    (fs/path root "p")
        lite  (fs/path root "p-worktrees" "lite")
        homes (fs/path root "sessions")
        home  (fs/path homes "p" "feat" "lite")]
    (try
      (fs/create-dirs (fs/path co ".jj"))
      (fs/create-dirs (fs/path co "src" "deep"))
      (fs/create-dirs (fs/path co ".claude"))
      (fs/create-dirs (fs/parent lite))
      (fs/create-sym-link lite co)
      (fs/create-dirs home)
      (fs/create-sym-link (fs/path home "worktree") lite)
      (fs/create-sym-link (fs/path home ".claude") (fs/path home "worktree" ".claude"))
      (with-redefs [nido.platform.config/read-projects     (constantly {"p" {:directory (str co)}})
                    nido.session.state/sessions-root       (constantly (str homes))
                    nido.session.lifecycle/session-from-cwd (constantly nil)]
        (doseq [at [home (fs/path home "worktree") (fs/path home "worktree" "src" "deep")
                    (fs/path home ".claude")]]
          (with-redefs [tasks.nido-test/cwd (constantly (str at))]
            (let [s (#'tasks.nido-test/session-here)]
              (is (= ["p" "feat/lite"] [(:project s) (:session s)]) (str "standing in " at))
              (is (= (str (fs/path root "p-worktrees" "feat" "lite")) (str (:worktree s))))))))
      (finally (fs/delete-tree root)))))

(deftest a-declared-argv-runs-in-the-sessions-worktree-under-the-hold
  (let [wt  (str (fs/create-temp-dir {:prefix "nido-test-wt"}))
        out (str (fs/path wt "seen"))]
    (try
      (with-redefs [tasks.nido-test/session-here (constantly {:project "p" :session "s" :worktree wt})
                    project/test-command          (constantly ["sh" "-c" "printf '%s %s' \"$PWD\" \"$NIDO_TEST_SLOT_LEASE\" > seen; exit 5"])]
        (is (= 5 (binding [*err* (java.io.StringWriter.)] (dispatch []))))
        (let [[dir lease] (str/split (slurp out) #" ")]
          (is (= (str (fs/canonicalize wt)) (str (fs/canonicalize dir))))
          (is (not (str/blank? lease)) "the command ran under the hold it was handed")))
      (finally (fs/delete-tree wt)))))

(deftest every-suite-child-gets-a-slot-of-its-own
  (let [env (#'tasks.nido-test/suite-env "/tmp/nt-abc" {"X" "1"})]
    (is (= "/tmp/nt-abc/test-slot" (get env "NIDO_TEST_SLOT_ROOT")))
    (is (not (contains? env "NIDO_TEST_SLOT_LEASE")))
    (is (= "1" (get env "X"))))
  (is (= {"NIDO_ADMISSION_ROOT" "/m/admission"}
         (select-keys (#'tasks.nido-test/test-gate-env "/m") ["NIDO_ADMISSION_ROOT"]))
      "the admission gate a child gets is as it was"))

(deftest a-suite-child-reads-only-what-the-suite-names
  ;; The image a child's Job runs in sets variables of its own, so the child's command drops every
  ;; one the suite does not name: one nobody has thought of yet included.
  (let [env (assoc (#'tasks.nido-test/suite-env "/tmp/nt-abc" {"NIDO_TEST_KEPT" "a \"b\" $c"}) "NIDO_ENCLOSURE" "e")
        r   (apply p/shell {:out :string :continue true
                            :extra-env (merge env (zipmap ["NIDO_RUNTIME" "NIDO_SECRETS" "NIDO_CTL_SOCKET" "NIDO_JOB_TOKEN"
                                                            "GH_TOKEN" "CLAUDE_CODE_OAUTH_TOKEN" "NIDO_CORE_JOB"
                                                            "JJ_CONFIG" "GIT_CONFIG_COUNT" "GIT_CONFIG_KEY_0" "GIT_CONFIG_VALUE_0"
                                                            "SSH_AUTH_SOCK" "SOMETHING_NEW"] (repeat "1")))}
                   (#'tasks.nido-test/allowed-only (keys env) ["sh" "-c" "env; printf '%s\n' \"KEPT:$NIDO_TEST_KEPT\""]))
        got (into #{} (map #(first (str/split % #"=" 2))) (str/split-lines (:out r)))]
    (is (zero? (:exit r)))
    (is (empty? (remove (into #{"PWD" "SHLVL" "_" "OLDPWD"} (keys env)) (remove #(str/starts-with? % "KEPT:") got))))
    (is (str/includes? (:out r) "KEPT:a \"b\" $c") "its value as it is")
    (is (not-any? #(re-find #"^(GIT_CONFIG|JJ_CONFIG|SSH_)" %) got)
        "no signer: what the suite's tests commit is never signed by the clutch's key")
    (is (= ["suite@nido.invalid" "suite@nido.invalid"] (map env ["GIT_AUTHOR_EMAIL" "JJ_EMAIL"]))
        "and a commit has an author anywhere, git's or jj's")))

;; ── The verb, in processes of its own, at a slot made here ──────────────────

(defn- proc-env
  "Not a suite child — so `bb nido:test` is a parent — acting at a slot directory made here."
  [base]
  (-> (into {} (System/getenv))
      (dissoc "NIDO_TEST_HOME" "NIDO_TEST_TIMINGS_OUT" "NIDO_TEST_SLOT_LEASE")
      (assoc "NIDO_TEST_SLOT_ROOT" (str (fs/path base "slot")))))

(deftest two-full-runs-started-together-run-one-after-the-other
  ;; Whichever run holds the slot keeps it until the other is seen waiting behind it: the two
  ;; overlap by construction, not by how fast two bb processes happen to start on a loaded host.
  (let [base (fs/create-temp-dir {:prefix "nido-test-verb"})
        root (core/nido-source-dir)
        go   (str (fs/path base "go"))
        err  (fn [label] (str (fs/path base (str label ".err"))))
        run  (fn [label]
               (p/process {:dir root :env (proc-env base) :out :string
                           :err :write :err-file (fs/file (err label))}
                          "bb" "--config" (str (fs/path root "bb.edn")) "nido:test" "--"
                          "bb" "-e" (str "(println \"" label " start\" (System/currentTimeMillis))"
                                         "(loop [n 0] (when (and (not (.exists (java.io.File. \"" go "\")))"
                                         " (< n 3600)) (Thread/sleep 50) (recur (inc n))))"
                                         "(println \"" label " end\" (System/currentTimeMillis))")))
        x    (run "x")
        y    (run "y")
        err-of (fn [label] (let [f (err label)] (if (fs/exists? f) (slurp f) "")))
        waited? #(re-find #"nido test slot: waiting behind the holder" (str (err-of "x") (err-of "y")))
        times (fn [r label]
                (into {} (for [[_ k ms] (re-seq (re-pattern (str label " (start|end) (\\d+)")) (str (:out r)))]
                           [(keyword k) (parse-long ms)])))]
    (try
      (let [deadline (+ (System/currentTimeMillis) 180000)]
        (while (and (not (waited?)) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))
      (is (waited?) "the later one said whom it waited behind")
      (spit go "")
      (let [rx (deref x 180000 nil) ry (deref y 180000 nil)]
        (is (= 0 (:exit rx)) (err-of "x"))
        (is (= 0 (:exit ry)) (err-of "y"))
        (let [tx (times rx "x") ty (times ry "y")
              [a b] (sort-by :start [tx ty])]
          (is (= #{:start :end} (set (keys tx)) (set (keys ty))))
          (is (<= (:end a) (:start b)) "the second starts only after the first has released the slot")))
      (finally (spit go "") (p/destroy-tree x) (p/destroy-tree y) (fs/delete-tree base)))))

(deftest the-verb-exits-with-the-commands-code
  (let [base (fs/create-temp-dir {:prefix "nido-test-verb"})
        root (core/nido-source-dir)]
    (try
      (let [r @(p/process {:dir root :env (proc-env base) :out :string :err :string}
                          "bb" "--config" (str (fs/path root "bb.edn")) "nido:test" "--" "sh" "-c" "exit 7")]
        (is (= 7 (:exit r)) (:err r)))
      (finally (fs/delete-tree base)))))
