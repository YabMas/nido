(ns tasks.nido-clutch-test
  "adopt and split against machine directories made in the temp dir — never ~/.nido. Every seam
   that would reach the host (units, children, the JVM store move, the Keychain, the port ledger,
   jj workspaces, the shared session registry) is redefined."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.supervisor :as sup]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.source.start-failures :as sf]
   [nido.boot.intake :as intake]
   [nido.core.images]
   [nido.core.release :as release]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.launch]
   [nido.platform.process :as process]
   [nido.platform.secrets :as secrets]
   [nido.session.checkout :as checkout]
   [nido.session.launcher :as launcher]
   [nido.session.services.postgresql :as pg]
   [nido.session.state :as sstate]
   [nido.test.ports :as ports]
   [tasks.nido-clutch :as nc]))

(def ^:private set-ups
  "Every home a setup verb set up (`release/set-up!`) in the running test — never a JVM."
  (atom []))

(def ^:private real-set-up!
  "`release/set-up!` itself, which the fixture stubs for every other test."
  release/set-up!)

(use-fixtures :each
  (fn [t] (reset! set-ups [])
    (with-redefs [release/set-up! (fn [home _ _] (swap! set-ups conj home) nil)] (t))))

(defn- with-parent [f]
  (let [d (fs/create-temp-dir {:prefix "clutch-machine-"})]
    (try (f (str d)) (finally (fs/delete-tree d)))))

(defn- put-file! [& parts]
  (let [content (last parts) f (apply fs/path (butlast parts))]
    (fs/create-dirs (fs/parent f))
    (spit (str f) content)))

(defn- edn-at [& parts] (edn/read-string (slurp (str (apply fs/path parts)))))

(deftest adopt-moves-the-legacy-home-into-the-mothership
  (with-parent
    (fn [parent]
      (let [m        (str parent "/.nido")
            src      (str (fs/create-dirs (fs/path parent "src")))
            children (atom [])
            units    (atom [])
            removed  (atom [])
            homes    (atom [])
            exited   (atom nil)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory src}}))
        (put-file! m "sessions" "nido" "s" "CLAUDE.md" "NIDO_HOME='/old'")
        (put-file! m "projects" "nido" "session.edn" "{}")
        (put-file! m "projects" "stray" "session.edn" "{}")
        (put-file! m "state" "nido--s" "checkout" "f" "x")
        (put-file! m "phonehome" "inbox" "1.edn" "{}")
        (with-redefs [nc/machine                   (constantly m)
                      clutch/current               (constantly [:legacy m])
                      core/nido-home               (constantly m)
                      triggers/load-for-project    (constantly [])
                      sstate/read-registry         (constantly {})
                      sup/with-service             (fn [r _] (swap! units conj r) {:ok? true})
                      nc/services-running          (constantly [])
                      launcher/remove-artifacts!   (fn [p sn] (swap! homes conj [p sn]))
                      checkout/remove!             (fn [i _] (swap! removed conj i) nil)
                      nc/run-child!                (fn [c form _] (swap! children conj [c form]) (pr-str [:moved {:moved [] :failed {}}]))
                      nc/install-services!         (fn [_ _] (throw (ex-info "not under :install false" {})))
                      nc/exit!                     (fn [c] (reset! exited c))]
          (testing "today's units go, then the home moves whole"
            (nc/adopt ":install" "false")
            (is (nil? @exited))
            (is (= [:core :intake :dashboard :read] @units))
            (is (= ["nido--s"] @removed) "a runtime's checkout is removed through session-checkout")
            (is (= [["nido" "s"]] @homes) "a session home pinned to the legacy home is removed through the launcher")
            (is (= #{"clutches.edn" "homes"} (set (map (comp str fs/file-name) (fs/list-dir m))))
                "the machine directory holds nothing but clutches.edn and the homes, inside it")
            (let [h (str parent "/.nido/homes/mothership")]
              (is (fs/exists? (fs/path h "projects.edn")))
              (is (fs/exists? (fs/path h "projects" "nido" "session.edn")))
              (is (fs/exists? (fs/path h "archive" "projects" "stray" "session.edn"))
                  "an unregistered project's definitions are archived")
              (is (fs/exists? (fs/path h "phonehome" "inbox" "1.edn")) "what waits is carried"))
            (is (= {:mothership "mothership" :clutches [{:name "mothership" :band [8800 12799]}] :sources {}}
                   (edn-at m "clutches.edn")))
            (is (= 1 (count @children)) "the waiting analyses move with the home; no child refires them")
            (is (str/includes? (second (first @children)) "adopt-legacy-secrets!"))
            (is (every? #(= (str parent "/.nido/homes/mothership") (:home (first %))) @children)
                "the credentials are adopted by a child acting for the mothership"))
          (testing "adopting again is refused"
            (nc/adopt ":install" "false")
            (is (= 1 @exited))))))))

(deftest adopt-installs-from-the-checkout-it-read-before-registering
  (with-parent
    (fn [parent]
      (let [m       (str parent "/.nido")
            src     (str (fs/create-dirs (fs/path parent "src")))
            shelled (atom [])
            ;; As the real resolver: once clutches.edn exists, this process — whose home moved
            ;; away — acts for no clutch, so every read of its own home refuses.
            home    (fn [] (if (fs/exists? (clutch/clutches-file m))
                             (throw (ex-info "no clutch resolved" {}))
                             m))]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory src}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (fn [] [:legacy (home)])
                      core/nido-home            home
                      core/nido-root            home
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (constantly {:ok? true})
                      nc/services-running       (constantly [])
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nido.platform.launch/sh!  (fn [opts & args] (swap! shelled conj [(:dir opts) (:env opts) (vec args)]) {:exit 0 :out "" :err ""})
                      nc/exit!                  (fn [c] (throw (ex-info "exited" {:code c})))]
          (nc/adopt)
          (let [[dir env args] (last @shelled)]
            (is (= src dir) "nido:core:install runs in the nido checkout the legacy registry named")
            (is (= "nido:core:install" (last args)))
            (is (= (str parent "/.nido/homes/mothership") (get env "NIDO_HOME")))
            (is (= m (get env "NIDO_MACHINE")))))))))

(deftest adopt-refuses-when-a-unit-cannot-be-removed
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil) out (atom "")]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (fn [r _] (if (= :intake r) {:ok? false :err "still running"} {:ok? true}))
                      nc/services-running       (constantly [])
                      nc/exit!                  (fn [c] (reset! exited c))]
          (reset! out (with-out-str (nc/adopt ":install" "false")))
          (is (= 1 @exited))
          (is (str/includes? @out "intake: still running"))
          (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
          (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))))))

(deftest adopt-refuses-while-a-service-runs-outside-the-supervisor
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil) removed (atom 0)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (constantly {:ok? true})
                      ;; a core started by hand still answers once today's units are gone
                      nc/services-running       (constantly [:core])
                      checkout/remove!          (fn [& _] (swap! removed inc) nil)
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt ":install" "false"))]
            (is (= 1 @exited))
            (is (str/includes? out "outside the supervisor: core")))
          (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
          (is (fs/exists? (fs/path m "projects.edn")) "nothing moved")
          (is (zero? @removed) "no checkout removed"))))))

(deftest services-running-reads-what-runs
  (with-parent
    (fn [parent]
      (let [sock (str (fs/path parent "core.sock"))
            run  (fn [{:keys [intake dashboard core]}]
                   (when core (spit sock ""))
                   (when-not core (fs/delete-if-exists sock))
                   (with-redefs [clutch/current               (constantly [:clutch {:name "m" :band [9100 9199]}])
                                 sup/with-service             (constantly {:running? false})
                                 nido.core.client/socket      (constantly sock)
                                 nido.core.api/connect        (fn [_] :conn)
                                 nido.core.api/disconnect     (fn [_] nil)
                                 nido.coordinator.control/coordinator-pid (constantly (when intake 42))
                                 process/tcp-open?            (fn [port] (and dashboard (= 9100 port)))]
                     (#'nc/services-running)))]
        (is (= [] (run {})) "nothing runs")
        (is (= [:intake] (run {:intake true})) "an intake host run in the foreground")
        (is (= [:dashboard] (run {:dashboard true})) "a dashboard run in the foreground, on its band's first port")
        (is (= [:core] (run {:core true})) "a core answering on the clutch's socket")))))

(deftest adopt-refuses-when-a-checkout-workspace-cannot-be-forgotten
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil) forgets (atom [])
            failing? (atom true)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (put-file! m "state" "nido--s" "checkout" "f" "x")
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (constantly {:ok? true})
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      ;; as the real one: the directory is deleted whether the forget fails or not
                      checkout/remove!          (fn [i _]
                                                  (swap! forgets conj i)
                                                  (fs/delete-tree (fs/path m "state" i "checkout"))
                                                  (when @failing? "jj: workspace forget failed"))
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt ":install" "false"))]
            (is (= 1 @exited))
            (is (str/includes? out "workspace forget failed"))
            (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
            (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))
          (testing "adopting again makes the forget its checkout's directory no longer shows"
            (reset! failing? false) (reset! exited nil)
            (nc/adopt ":install" "false")
            (is (nil? @exited))
            (is (= ["nido--s" "nido--s"] @forgets))))))))

(deftest adopt-fails-on-a-credential-it-could-not-move-and-moves-it-again-on-request
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil) children (atom []) failing? (atom true)
            installed (atom 0)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (constantly {:ok? true})
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      nc/install-services!      (fn [_ _] (swap! installed inc))
                      ;; as the real one: adopt-legacy-secrets! answers what failed as data
                      nc/run-child!             (fn [c form _]
                                                  (when (str/includes? form "adopt-legacy-secrets!")
                                                    (swap! children conj [(:home c) form]))
                                                  ;; adopt-legacy-secrets! answers as data, its failures included
                                                  (if (and @failing? (str/includes? form "adopt-legacy-secrets!"))
                                                    (pr-str [:moved {:moved [] :failed {"nido-slack" "nido-slack@mothership did not read back what was stored"}}])
                                                    (pr-str [:moved {:moved ["nido-slack"] :failed {}}])))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt))]
            (is (= 1 @exited) "the adoption fails visibly")
            (is (str/includes? out "nido-slack"))
            (is (str/includes? out ":secrets true") "naming the way to move them again")
            (is (= 1 @installed) "after everything else is done"))
          (testing ":secrets true on the adopted machine runs the move again for the mothership"
            (reset! failing? false) (reset! exited nil)
            (let [out (with-out-str (nc/adopt ":secrets" "true"))]
              (is (nil? @exited))
              (is (str/includes? out "adopt ok")))
            (is (= [(str parent "/.nido/homes/mothership") (str parent "/.nido/homes/mothership")] (map first @children)))
            (is (every? #(str/includes? (second %) "adopt-legacy-secrets!") @children))
            (is (= 1 @installed) "and nothing else")))))))

(deftest adopt-removes-every-checkout-a-repository-records-under-the-home
  (with-parent
    (fn [parent]
      (let [m    (str parent "/.nido")
            src  (str (fs/create-dirs (fs/path parent "src")))
            sh   (fn [& args] (apply babashka.process/shell {:dir src :out :string :err :string} args))
            tree (str (fs/path m "runs" "baseline-loop-1" "tree"))
            orphan (str (fs/path m "runs" "baseline-loop-2" "tree"))
            exited (atom nil)]
        (sh "jj" "git" "init" "--colocate")
        (spit (str (fs/path src "f.txt")) "x\n")
        (sh "jj" "commit" "-m" "base")
        (fs/create-dirs (fs/parent tree))
        (sh "jj" "workspace" "add" "--name" "baseline-loop-1" tree)
        ;; a reading tree its repository has already forgotten: nothing records it, so it is deleted
        (fs/create-dirs (fs/parent orphan))
        (sh "jj" "workspace" "add" "--name" "baseline-loop-2" orphan)
        (sh "jj" "workspace" "forget" "baseline-loop-2")
        (put-file! m "projects.edn" (pr-str {"nido" {:directory src}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (constantly {:ok? true})
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (nc/adopt ":install" "false")
          (is (nil? @exited))
          (is (not (str/includes? (:out (sh "jj" "workspace" "list")) "baseline-loop-1"))
              "a review's reading tree is forgotten by the repository that records it")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "runs" "baseline-loop-1" "tree")))
              "and not moved with the home")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "runs" "baseline-loop-2" "tree")))
              "a tree its repository no longer names is deleted, not refused on"))))))

(deftest adopt-refuses-a-legacy-home-with-anything-running
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido")]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (doseq [[what entry] [["a serving session" {:instance-id "nido--s" :project-name "nido" :app-port 4000}]
                              ["a lite session of this boot" {:instance-id "nido--s" :project-name "nido"
                                                              :created-at (str (java.time.Instant/now))}]]]
          (let [exited (atom nil)]
            (with-redefs [nc/machine                (constantly m)
                          clutch/current            (constantly [:legacy m])
                          core/nido-home            (constantly m)
                          triggers/load-for-project (constantly [])
                          process/tcp-open?         (fn [port] (= 4000 port))
                          sstate/read-registry      (constantly {"/w" entry})
                          sup/with-service          (fn [& _] (throw (ex-info "units touched" {})))
                          nc/exit!                  (fn [c] (reset! exited c))]
              (let [out (with-out-str (nc/adopt))]
                (is (= 1 @exited) what)
                (is (str/includes? out "sessions run") what))
              (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
              (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))))))))

(defn- waiting-first-turn
  "A store's open state holding unit `u` whose first turn has not started, its spec `spec`."
  [u spec]
  {:units {u {:id u :status :open :first-job {:spec spec}}} :jobs {}})

(deftest adopt-and-split-refuse-while-a-turn-queued-before-specs-kept-their-paths-waits
  (with-parent
    (fn [parent]
      (let [m      (str parent "/.nido data")
            legacy (fn [home] {:executor :claude
                               :instructions (str "/analyze-review-loop r1\n\nRun dir: " home "/runs/r1\n\n"
                                                  "This is nido run review-analysis-1. Its status file is "
                                                  home "/runs/review-analysis-1/_run-status.edn")})
            kept   (fn [home] {:executor :claude :instructions "/x {{path/0}}" :paths {"0" (str home "/runs/r1")}})]
        (fs/create-dirs m)
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (testing "adopt"
          (let [exited (atom nil) asked (atom [])
                states (fn [spec] (fn [k _] (swap! asked conj k)
                                    {:states (if (= "work:nido" k) {"work:nido/review-analysis-1" (waiting-first-turn "review-analysis-1" spec)} {})}))
                run    (fn [spec]
                         (reset! exited nil)
                         (with-redefs [nc/machine                (constantly m)
                                       clutch/current            (constantly [:legacy m])
                                       core/nido-home            (constantly m)
                                       triggers/load-for-project (constantly [])
                                       sstate/read-registry      (constantly {})
                                       nc/with-store-read        (fn [_ f] (f))
                                       nido.core.client/project-states (states spec)
                                       sup/with-service          (fn [& _] (throw (ex-info "units touched" {})))
                                       nc/exit!                  (fn [c] (reset! exited c))]
                           (try [(with-out-str (nc/adopt)) @exited] (catch Exception e [(ex-message e) @exited]))))]
            (let [[out code] (run (legacy m))]
              (is (= 1 code))
              (is (str/includes? out "work:nido/review-analysis-1 review-analysis-1")
                  "a legacy turn naming the home — a home whose path holds a space — refuses the adoption")
              (is (some #{"nido" "work:nido"} @asked))
              (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
              (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))
            (let [[out _] (run (kept m))]
              (is (not (str/includes? out "queued before specs kept their paths"))
                  "a turn keeping its paths beside its text is carried"))))
        (testing "split"
          (let [h (str (fs/create-dirs (fs/path parent "home x")))
                exited (atom nil) moved? (atom false)]
            (with-redefs [clutch/current (constantly [:clutch {:name "m" :home h :machine "/m" :mothership? true}])
                          nido.platform.project/list-projects (constantly {"nido" {:directory parent} "a" {:directory parent}})
                          nc/services-running (constantly [])
                          sstate/read-registry (constantly {})
                          intake/sources-for (constantly [])
                          nc/with-store-served (fn [_ f] (f))
                          sf/recoveries (constantly [])
                          nido.core.client/units-of-work (fn [_] {:units-of-work {}})
                          nido.core.client/project-states
                          (fn [k _] {:states (if (= "a" k) {"a/ws-1" (waiting-first-turn "u1" (legacy h))} {})})
                          sf/keep-settled! (fn [_] (reset! moved? true) (throw (ex-info "stop here" {})))
                          nc/exit! (fn [c] (reset! exited c))]
              (let [out (with-out-str (try (nc/split ":name" "x" ":projects" "[a]") (catch Exception _ nil)))]
                (is (= 1 @exited))
                (is (str/includes? out "a/ws-1 u1"))
                (is (not @moved?) "it refuses before anything is kept or moved")))))))))

(deftest adopt-makes-a-fresh-mothership-on-a-new-machine
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") children (atom [])]
        (with-redefs [nc/machine      (constantly m)
                      clutch/current  (constantly [:legacy m])
                      nc/run-child!   (fn [c form _] (swap! children conj [c form]) (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!        (fn [c] (throw (ex-info "exited" {:code c})))]
          (nc/adopt ":install" "false")
          (is (fs/directory? (str parent "/.nido/homes/mothership")))
          (is (= "mothership" (:mothership (edn-at m "clutches.edn"))))
          (is (str/includes? (second (first @children)) "nido.platform.project/add!")
              "the nido project is registered by a child acting for the new home"))))))

(deftest a-setup-verb-records-its-operator-before-any-call
  ;; [operator-enclosure]: adopt reads what it is refused on first, then opens the store of the home
  ;; its calls are confirmed against and records the operator (`release/set-up!`), so its children
  ;; and its install run with that Owner durable — never through a bypass of the recorder port —
  ;; and a fresh machine's directory is never set up, so it never reads as a legacy home.
  (with-parent
    (fn [parent]
      (let [m    (str parent "/.nido")
            home (str m "/homes/mothership")
            seen (atom [])]
        (with-redefs [nc/machine      (constantly m)
                      clutch/current  (constantly [:legacy m])
                      release/set-up! (fn [h _ _] (swap! seen conj [:set-up h (fs/directory? h)]))
                      nc/run-child!   (fn [_ _ _] (swap! seen conj [:child nido.platform.launch/*bootstrapping*]) "")
                      nc/install-services! (fn [_ _] (swap! seen conj [:install nido.platform.launch/*bootstrapping*]))
                      nc/exit!        (fn [c] (throw (ex-info "exited" {:code c})))]
          (is (str/includes? (with-out-str (nc/adopt)) "a fresh mothership")
              "a fresh machine is adopted as one, never read as a legacy home")
          (is (= [:set-up home true] (first @seen)) "the new home is set up once it exists, before any call")
          (is (= [[:child false] [:install false]] (rest @seen))
              "and its child and its install ask the recorder port as any other")
          (is (not (fs/exists? (str m "/core"))) "the machine directory holds no store"))
        (testing "a setup that fails refuses the verb before any call"
          (fs/delete-tree m)
          (let [seen (atom [])]
            (with-redefs [nc/machine      (constantly m)
                          clutch/current  (constantly [:legacy m])
                          release/set-up! (fn [_ _ _] (throw (ex-info "setting up failed" {})))
                          nc/run-child!   (fn [_ _ _] (swap! seen conj :child) "")
                          nc/install-services! (fn [_ _] (swap! seen conj :install))
                          nc/exit!        (fn [c] (throw (ex-info "exited" {:code c})))]
              (is (re-find #"setting up failed|exited" (try (with-out-str (nc/adopt)) (catch Exception e (ex-message e)))))
              (is (empty? @seen)))))))))

(deftest a-setup-never-creates-the-home-it-sets-up
  ;; The common source of a machine directory read as a legacy home: a setup that made the home it
  ;; was handed. It refuses one that does not exist, and makes nothing.
  (with-parent
    (fn [parent]
      (let [home (str parent "/.nido")]
        (is (= :no-home (:refused (ex-data (try (real-set-up! home parent {}) nil
                                                (catch clojure.lang.ExceptionInfo e e))))))
        (is (not (fs/exists? home)))))))

(deftest adopt-refuses-a-band-register-would-refuse-before-it-changes-anything
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") units (atom []) exited (atom nil)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (fn [r _] (swap! units conj r) {:ok? true})
                      nc/services-running       (constantly [])
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt ":band" "[9000 8999]" ":install" "false"))]
            (is (= 1 @exited))
            (is (str/includes? out "a band is"))
            (is (empty? @units) "no unit was removed")
            (is (fs/exists? (str m "/projects.edn")) "the legacy home was not moved")
            (is (not (fs/exists? (str parent "/.nido/homes/mothership"))))))))))

(deftest adopt-refuses-a-legacy-home-with-no-projects-registry
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") children (atom []) exited (atom nil)]
        (put-file! m "phonehome" "inbox" "1.edn" "{}")
        (with-redefs [nc/machine      (constantly m)
                      clutch/current  (constantly [:legacy m])
                      core/nido-home  (constantly m)
                      nc/run-child!   (fn [c form _] (swap! children conj [c form]) (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!        (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt ":install" "false"))]
            (is (= 1 @exited))
            (is (str/includes? out "lacks the nido project")
                "an existing legacy home is never taken for a fresh machine")
            (is (not (fs/exists? (str parent "/.nido/homes/mothership"))))
            (is (not (fs/exists? (str m "/clutches.edn"))))
            (is (fs/exists? (str m "/phonehome/inbox/1.edn")) "what waits there stays where it was")
            (is (empty? @children))))))))

(deftest split-moves-a-project-group-into-a-new-clutch
  (with-parent
    (fn [parent]
      (let [m        (str parent "/.nido")
            reg      clutch/register!
            check    clutch/check-registration!
            mother   (reg {:name "mothership" :band [8800 12800]} m)
            h        (:home mother)
            dir-a    (str (fs/create-dirs (fs/path parent "a")))
            ;; lite sessions registered before this boot: down, as session-live? reads them
            registry (atom {"/wt/a" {:instance-id "a--s1" :project-name "a" :created-at "2000-01-01T00:00:00Z"}
                            "/wt/n" {:instance-id "nido--s" :project-name "nido" :created-at "2000-01-01T00:00:00Z"}})
            stored   (atom {})
            ported   (atom [])
            served   (atom [])
            homes    (atom [])
            pruned   (atom [])
            exited   (atom nil)
            home     (atom h)
            chat-data  (.encodeToString (java.util.Base64/getEncoder) (.getBytes "chat-png"))
            old-data   (.encodeToString (java.util.Base64/getEncoder) (.getBytes "old-png"))
            old-digest (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes "old-png"))))
            chat-digest (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes "chat-png"))))]
        (put-file! h "projects.edn" (pr-str {"nido" {:directory parent} "a" {:directory dir-a :landing :pr-squash}}))
        (doseq [d [["projects" "a" "session.edn"] ["templates" "a" "x"] ["shared" "a" "x"] ["sessions" "a" "x"]
                   ["chats" "a" "x"] ["state" "a--s1" "worktree.edn"] ["state" "nido--s" "worktree.edn"]
                   ["links" "a--s1.edn"] ["cold-starts" "a.edn"] ["runs" "a-123" "x"]
                   ["core" "turns" "a%2Fws-1" "t" "x"] ["core" "workstreams" "a" "x"]
                   ["core" "turns" "nido%2Fws-2" "t" "x"] ["core" "turns" "run%3Aa%2Fr-1" "t" "x"]
                   ["core" "turns" "run%3Anido%2Fr-2" "t" "x"]]]
          (apply put-file! h (conj d "{}")))
        (put-file! h "cache" "a" "x" "{}")
        (put-file! h "sessions" "a" "s1" "CLAUDE.md" "pinned")
        (put-file! h "sessions" "nido" "s2" "CLAUDE.md" "pinned")
        (put-file! h "previews" "a--s1.edn" "{}")
        (put-file! h "side-chats" "c-1" "anchor.log" (pr-str {:event :started :anchor {:project "a" :ws-id "ws-1"} :at 1}))
        (put-file! h "side-chats" "c-1" "state.edn" (pr-str {:label "x" :images #{chat-digest}}))
        (nido.core.images/put! (str h "/chats/images") {:mime "image/png" :data chat-data :digest chat-digest})
        (put-file! h "side-chats" "c-2" "anchor.log" (pr-str {:event :started :anchor {:project "nido" :ws-id "ws-2"} :at 1}))
        ;; re-pinned since: where a chat is now is its log's last entry
        (put-file! h "side-chats" "c-3" "anchor.log"
                   (str (pr-str {:event :started :anchor {:project "nido" :ws-id "ws-2"} :at 1}) "\n"
                        (pr-str {:event :pinned :anchor {:project "a" :ws-id "ws-1"} :at 2}) "\n"))
        (put-file! h "side-chats" "c-4" "anchor.log"
                   (str (pr-str {:event :started :anchor {:project "a" :ws-id "ws-1"} :at 1}) "\n"
                        (pr-str {:event :pinned :anchor {:project "nido" :ws-id "ws-2"} :at 2}) "\n"))
        (put-file! h "chats" "nido" "operator" "c-1.edn" (pr-str {:acp-session-id "acp-1"}))
        (put-file! h "chats" "nido" "operator" "c-2.edn" (pr-str {:acp-session-id "acp-2"}))
        (put-file! h "session-events" "e1.edn" (pr-str {:cwd (str dir-a "-worktrees/s1") :event :session-start}))
        (put-file! h "session-events" "e2.edn" (pr-str {:cwd (str parent "/elsewhere") :event :session-start}))
        (put-file! h "session-events" "e3.edn" (pr-str {:cwd (str h "/sessions/a/s1") :event :session-start}))
        ;; as a log is written now: its cwd in the session's home named home-relatively
        (put-file! h "session-events" "e4.edn" (pr-str {:cwd {:home-relative "sessions/a/s2"} :event :session-start}))
        ;; a review run at the project's checkout itself
        (put-file! h "runs" "review-root" "report.json" (cheshire.core/generate-string {:target {:cwd dir-a}}))
        ;; what its run left beside the run directory, where a round's reading trees are produced
        (put-file! h "review-trees" "review-root" "resurvey-trees" "x" "{}")
        (put-file! h "state" "bench" "a" "x" "{}")
        ;; runs whose names say nothing of the project, or the wrong one: run.edn says whose they are
        (put-file! h "runs" "recover-1a" "artifacts" "x" "{}")
        (put-file! h "runs" "recover-1a" "run.edn" (pr-str {:project :a}))
        (put-file! h "runs" "a-run-of-nido" "artifacts" "x" "{}")
        (put-file! h "runs" "a-run-of-nido" "run.edn" (pr-str {:project :nido}))
        ;; a side chat from before chats recorded their attachments
        (put-file! h "side-chats" "c-5" "anchor.log" (pr-str {:event :started :anchor {:project "a" :ws-id "ws-1"} :at 1}))
        (put-file! h "side-chats" "c-5" "state.edn" (pr-str {:label "old"}))
        (nido.core.images/put! (str h "/chats/images") {:mime "image/png" :data old-data :digest old-digest})
        ;; a run's committed checkout: a git worktree project a's repository records
        (let [git (fn [& args] (apply babashka.process/shell {:dir dir-a :out :string :err :string} "git" args))]
          (git "init" "-q")
          (spit (str (fs/path dir-a "f")) "x")
          (git "add" "f")
          (git "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "base")
          (fs/create-dirs (fs/path h "run-checkouts" "a"))
          (git "worktree" "add" "-q" "--detach" (str (fs/path h "run-checkouts" "a" "r1"))))
        (put-file! h "projects" "a" "notion-views.edn" (pr-str {:database "db"}))
        (put-file! h "coordinator" "sources" "s-a.edn" (pr-str {:source-config {:type :slack-channel :channel "C9" :project :a}}))
        (put-file! h "coordinator" "sources" "s-n.edn" (pr-str {:source-config {:type :drain :project :nido}}))
        (put-file! h "coordinator" "queue" "e-a.edn" (pr-str {:target {:project :a :trigger :t}}))
        (put-file! h "coordinator" "queue" "e-b.edn" (pr-str {:broadcast {:source-config {:type :drain :project :a}}}))
        (put-file! h "coordinator" "queue" "e-n.edn" (pr-str {:target {:project :nido :trigger :t}}))
        (put-file! h "coordinator" "fired-keys" "k-a.edn" (pr-str {:target {:project :a :trigger :t}}))
        (put-file! h "failures" "f1.edn" (pr-str {:id "f1" :project "a"}))
        (put-file! h "failures" "f2.edn" (pr-str {:id "f2" :project "a"}))
        (put-file! h "failures" "f3.edn" (pr-str {:id "f3" :project "nido"}))
        (put-file! h "failures" "f4.edn" (pr-str {:id "f4" :project "a"}))
        (put-file! h "casualties" "1.edn" (pr-str {:boot {:id "1"} :casualties [{:instance-id "a--s1" :entry {:project-name "a"}}] :settled #{}}))
        (with-redefs [core/nido-home             (fn [] @home)
                      core/nido-root             (fn [] @home)
                      clutch/current             (constantly [:clutch mother])
                      clutch/clutches            (fn [] (#'clutch/clutches-in m))
                      clutch/register!           (fn [c] (reg c m))
                      ;; split's pre-check reads the same list it registers into — never the list
                      ;; of the clutch running the suite, whose band may lie where split's goes
                      clutch/check-registration! (fn [c] (check c m))
                      triggers/load-for-project  (fn [p] (when (= :a p) [{:source {:type :slack-channel :channel "C9"}}]))
                      sstate/read-registry       (fn [] @registry)
                      sstate/upsert-registry!    (fn [k e] (swap! registry assoc k e))
                      sstate/remove-many-from-registry! (fn [ks] (swap! registry #(apply dissoc % ks)))
                      sf/recoveries              (constantly [{:settled #{"f2"}}
                                                              ;; a recovery of a, holding a failure of nido's too
                                                              {:project :a :settled #{}
                                                               :entries {:session-phoned-home
                                                                         [{:failures ["f1" "f3"] :release "r1"
                                                                           :defect {:id "d1" :body "b"}}]}}
                                                              ;; a recovery of nido, holding a failure of a's too
                                                              {:project :nido :settled #{}
                                                               :entries {:session-phoned-home
                                                                         [{:failures ["f3" "f4"] :release "r1"
                                                                           :defect {:id "d2" :body "c"}}]}}])
                      sup/with-service           (fn [_ f] (f))
                      nc/services-running        (constantly [])
                      sup/status                 (constantly {:running? false})
                      sup/stop!                  (constantly {:ok? true})
                      checkout/remove!           (constantly nil)
                      launcher/remove-artifacts! (fn [p sn] (swap! homes conj [p sn]) (fs/delete-tree (fs/path @home "sessions" p sn)))
                      nc/prune-worktrees!        (fn [d] (swap! pruned conj d))
                      process/release-ports!     (fn [o] (swap! ported conj o))
                      secrets/read-secret        (fn [s] ({"nido-slack" "tok" "nido-notion" "ntok"} s))
                      secrets/store-secret!      (fn [s v] (swap! stored assoc s v) {:exit 0})
                      nc/with-store-served       (fn [hm f] (swap! served conj hm) (f))
                      nido.core.client/project-states (fn [_ _] {:states {}})
                      ;; the child's half, run here acting for the new home
                      nc/run-child!              (fn [c _ in]
                                                   (with-out-str
                                                     (let [was @home]
                                                       (reset! home (:home c))
                                                       (try (binding [*in* (java.io.StringReader. in)]
                                                              (#'nc/apply-child!))
                                                            (finally (reset! home was))))))
                      nc/exit!                   (fn [c] (reset! exited c))]
          (breakers/record-failure! :a :t 1)
          (nc/split ":name" "x" ":projects" "[a]" ":install" "false")
          (is (nil? @exited))
          (let [x (str m "/homes/x")]
            (testing "the new clutch is registered, owning the group's Slack source"
              (is (= {:name "x" :band [12801 16800]} (last (:clutches (edn-at m "clutches.edn"))))
                  "the 4000 ports above the mothership's, both ends in it")
              (is (= {{:slack-channel "C9"} "x"} (:sources (edn-at m "clutches.edn")))))
            (testing "the shared files' rows move through their modules"
              (is (= {"nido" {:directory parent}} (edn-at h "projects.edn")))
              (is (= {"a" {:directory dir-a :landing :pr-squash}} (edn-at x "projects.edn")))
              (is (= #{"/wt/a" "/wt/n"} (set (keys @registry))) "registry entry re-added by the child")
              (is (= {:a {:t true}} (update-vals (edn-at x "coordinator" "breakers.edn") #(update-vals % :tripped?))))
              (is (= {} (edn-at h "coordinator" "breakers.edn")))
              (is (= ["a--s1"] (map :instance-id (:casualties (edn-at x "casualties" "1.edn")))))
              (is (not (fs/exists? (fs/path h "casualties" "1.edn"))))
              (is (= {"nido-slack" "tok" "nido-notion" "ntok"} @stored)
                  "credentials passed, never on disk — the Notion one for the project that declares Notion views")
              (is (= #{"shared-pg:a" "test-pg:a" "template-pg:a" "a--s1"} (set @ported))))
            (testing "whole files and directories move; the source keeps the rest"
              (doseq [d [["projects" "a"] ["templates" "a"] ["shared" "a"] ["sessions" "a"] ["chats" "a"]
                         ["state" "a--s1"] ["links" "a--s1.edn"] ["cold-starts" "a.edn"] ["runs" "a-123"]
                         ["core" "turns" "a%2Fws-1"] ["core" "workstreams" "a"] ["failures" "f1.edn"]]]
                (is (fs/exists? (apply fs/path x d)) (str d " moved"))
                (is (not (fs/exists? (apply fs/path h d))) (str d " gone from the source")))
              (is (fs/exists? (fs/path h "state" "nido--s")))
              (is (fs/exists? (fs/path h "core" "turns" "nido%2Fws-2")))
              (is (fs/exists? (fs/path h "failures" "f2.edn")) "a settled failure stays")
              (is (= #{"f2"} (edn-at h "state" "recovery-kept-settled.edn")) "…kept settled")
              (is (fs/exists? (fs/path h "failures" "f3.edn")) "another project's failure stays")
              (is (= [{:failures ["f3"] :release "r1" :defect {:id "d1" :body "b"}}]
                     (edn-at h "state" "recovery-kept-held.edn"))
                  "…held under its release, though the recovery holding it moves")
              (is (fs/exists? (fs/path x "failures" "f4.edn")) "a's unsettled failure moves")
              (is (= [{:failures ["f4"] :release "r1" :defect {:id "d2" :body "c"}}]
                     (edn-at x "state" "recovery-kept-held.edn"))
                  "…held in the new clutch, though the recovery holding it stays")
              (is (= [h] @served) "the settled failures are read from the source's own store"))
            (testing "the group's session homes are removed through the launcher, not moved"
              (is (= [["a" "s1"]] @homes))
              (is (not (fs/exists? (fs/path x "sessions" "a" "s1"))))
              (is (fs/exists? (fs/path h "sessions" "nido" "s2"))))
            (testing "a run's turn directory moves with its project"
              (is (fs/exists? (fs/path x "core" "turns" "run%3Aa%2Fr-1")))
              (is (not (fs/exists? (fs/path h "core" "turns" "run%3Aa%2Fr-1"))))
              (is (fs/exists? (fs/path h "core" "turns" "run%3Anido%2Fr-2"))))
            (testing "the group's source state, envelopes, caches, previews, side chats and event logs move"
              (doseq [d [["coordinator" "sources" "s-a.edn"] ["coordinator" "queue" "e-a.edn"]
                         ["coordinator" "queue" "e-b.edn"] ["coordinator" "fired-keys" "k-a.edn"]
                         ["cache" "a"] ["previews" "a--s1.edn"] ["side-chats" "c-1"] ["session-events" "e1.edn"]]]
                (is (fs/exists? (apply fs/path x d)) (str d " moved"))
                (is (not (fs/exists? (apply fs/path h d))) (str d " gone from the source")))
              (is (fs/exists? (fs/path h "coordinator" "sources" "s-n.edn")))
              (is (fs/exists? (fs/path h "coordinator" "queue" "e-n.edn")))
              (is (fs/exists? (fs/path h "side-chats" "c-2")))
              (is (fs/exists? (fs/path x "side-chats" "c-3")) "a chat pinned to a moved project since it began moves")
              (is (not (fs/exists? (fs/path h "side-chats" "c-3"))))
              (is (fs/exists? (fs/path h "side-chats" "c-4")) "a chat pinned away from it since stays")
              (is (not (fs/exists? (fs/path x "side-chats" "c-4"))))
              (is (= {:acp-session-id "acp-1"}
                     (edn/read-string (slurp (str (fs/path x "side-chats" "c-1" "conversation.edn")))))
                  "a moved side chat's conversation id moves with it")
              (is (not (fs/exists? (fs/path h "chats" "nido" "operator" "c-1.edn"))))
              (is (fs/exists? (fs/path h "chats" "nido" "operator" "c-2.edn")) "one that stays is left as it was")
              (is (fs/exists? (fs/path h "session-events" "e2.edn")))
              (is (fs/exists? (fs/path x "session-events" "e3.edn")) "one run in the session's home moves too")
              (is (fs/exists? (fs/path x "session-events" "e4.edn")) "one naming its session's home home-relatively moves too")
              (is (not (fs/exists? (fs/path h "session-events" "e4.edn"))))
              (is (not (fs/exists? (fs/path h "run-checkouts" "a" "r1"))) "a run's checkout is removed, not moved")
              (is (not (fs/exists? (fs/path x "run-checkouts" "a" "r1"))))
              (is (= [dir-a] @pruned) "its repository's worktree record is pruned"))
            (testing "an image a person attached to a moved side chat, never relayed, moves with it"
              (is (= chat-data (:data (nido.core.images/fetch (str x "/chats/images") chat-digest))))
              (is (= old-data (:data (nido.core.images/fetch (str x "/chats/images") old-digest)))
                  "…one attached before chats recorded theirs too"))
            (testing "a run's directory goes where its run.edn says"
              (is (fs/exists? (fs/path x "runs" "recover-1a" "artifacts" "x")))
              (is (not (fs/exists? (fs/path h "runs" "recover-1a"))))
              (is (fs/exists? (fs/path h "runs" "a-run-of-nido")) "named like the group's, its run.edn says nido")
              (is (not (fs/exists? (fs/path x "runs" "a-run-of-nido")))))
            (testing "a review run at the checkout itself and the project's bench output move"
              (is (fs/exists? (fs/path x "runs" "review-root")))
              (is (not (fs/exists? (fs/path h "runs" "review-root"))))
              (is (fs/exists? (fs/path x "review-trees" "review-root" "resurvey-trees" "x"))
                  "with the reading trees produced for it")
              (is (not (fs/exists? (fs/path h "review-trees" "review-root"))))
              (is (fs/exists? (fs/path x "state" "bench" "a" "x")))
              (is (not (fs/exists? (fs/path h "state" "bench" "a")))))
))))))

(deftest split-refuses
  (let [exited (atom nil) out (atom nil)
        run (fn [current & args]
              (reset! exited nil)
              (with-redefs [clutch/current (constantly current)
                            nido.platform.project/list-projects (constantly {"nido" {} "a" {}})
                            nc/exit! (fn [c] (reset! exited c))]
                (reset! out (with-out-str (apply nc/split args))))
              [@exited @out])]
    (is (str/includes? (second (run [:legacy "/h"] ":name" "x" ":projects" "[a]")) "nido:clutch:adopt"))
    (is (= 1 (first (run [:legacy "/h"] ":name" "x" ":projects" "[a]"))))
    (is (str/includes? (second (run [:clutch {:name "m" :home "/h" :machine "/m"}] ":name" "x" ":projects" "[nido a]"))
                       "stays in the mothership"))
    (is (str/includes? (second (run [:clutch {:name "m" :home "/h" :machine "/m"}] ":name" "x" ":projects" "[zz]"))
                       "registers no zz"))
    (with-parent
      (fn [h]
        (doseq [store ["murmur.db" "core.db"]]
          (put-file! h "core" store "")
          (with-redefs [nc/services-running (constantly [])
                        sstate/read-registry (constantly {})]
            (let [[code out] (run [:clutch {:name "m" :home h :machine "/m"}] ":name" "x" ":projects" "[a]")]
              (is (= 1 code))
              (is (str/includes? out "core holds a store") (str "a clutch whose core keeps " store " is not split"))))
          (fs/delete (fs/path h "core" store)))))
    (with-parent
      (fn [h]
        (put-file! h "core" "turns" "run%3Aa%2Fr-1" "t" "run-1" "pid" (str (.pid (java.lang.ProcessHandle/current))))
        (with-redefs [nc/services-running (constantly [])
                      sstate/read-registry (constantly {})]
          (is (str/includes? (second (run [:clutch {:name "m" :home h :machine "/m"}] ":name" "x" ":projects" "[a]"))
                             "processes run out of core/turns/run%3Aa%2Fr-1/t/run-1")
              "a running run of the group refuses the split"))))
    (with-parent
      (fn [h]
        (fs/create-dirs (fs/path h "state" "a--s1" "pg-data"))
        (fs/create-dirs (fs/path h "state" "b--s1" "pg-data"))
        (with-redefs [nc/services-running (constantly [])
                      sstate/read-registry (constantly {})
                      pg/detect-running-postmaster (fn [_] {:status :running})]
          (let [out (second (run [:clutch {:name "m" :home h :machine "/m"}] ":name" "x" ":projects" "[a]"))]
            (is (str/includes? out "processes run out of state/a--s1")
                "a private cluster a failed start left running, with no registry entry, refuses the split")
            (is (not (str/includes? out "b--s1")) "another project's private cluster is not the group's")))))
    (with-parent
      (fn [h]
        (put-file! h "state" "a--s2" "repl.pid" (str (.pid (java.lang.ProcessHandle/current))))
        ;; a link whose target is gone, as a session home's `.claude/` mirror can hold, is no record
        (fs/create-dirs (fs/path h "sessions" "a" "s2" ".claude"))
        (fs/create-sym-link (fs/path h "sessions" "a" "s2" ".claude" "gone.md") (fs/path h "nowhere.md"))
        (with-redefs [nc/services-running (constantly [])
                      sstate/read-registry (constantly {})]
          (is (str/includes? (second (run [:clutch {:name "m" :home h :machine "/m"}] ":name" "x" ":projects" "[a]"))
                             "processes run out of state/a--s2")
              "a session process a failed start left running, with no registry entry, refuses the split"))))
    (with-redefs [nc/services-running (constantly [:core])]
      (is (str/includes? (second (run [:clutch {:name "m" :home "/h" :machine "/m"}] ":name" "x" ":projects" "[a]"))
                         "services run")
          "split refuses while the source clutch's services run"))))

(deftest split-refuses-while-an-open-recovery-would-be-parted-from-a-failure-it-owes
  (with-parent
    (fn [parent]
      (let [h     (str (fs/create-dirs (fs/path parent "home")))
            dir-a (str (fs/create-dirs (fs/path parent "a")))
            run   (fn [recs]
                    (let [exited (atom nil) moved? (atom false)]
                      (with-redefs [clutch/current (constantly [:clutch {:name "m" :home h :machine "/m" :mothership? true}])
                                    nido.platform.project/list-projects (constantly {"nido" {:directory parent} "a" {:directory dir-a}})
                                    nc/services-running (constantly [])
                                    sstate/read-registry (constantly {})
                                    intake/sources-for (constantly [])
                                    nc/with-store-served (fn [_ f] (f))
                                    sf/recoveries (constantly (vec recs))
                                    nido.session.failure/failure (fn [id] ({"f1" {:id "f1" :project "a"}
                                                                            "f2" {:id "f2" :project "nido"}} id))
                                    nido.core.client/project-states (fn [_ _] {:states {}})
                                    sf/keep-settled! (fn [_] (reset! moved? true) (throw (ex-info "stop here" {})))
                                    nc/exit! (fn [c] (reset! exited c))]
                        (let [out (with-out-str (try (nc/split ":name" "x" ":projects" "[a]") (catch Exception _ nil)))]
                          [@exited out @moved?]))))]
        (let [[code out moved?] (run [{:ws-id "recover-1" :project :nido :named #{"f1" "f2"} :settled #{}}])]
          (is (= 1 code))
          (is (str/includes? out "recover-1 (nido) owes f1")
              "an open recovery staying would lose a failure it owes that moves")
          (is (not moved?)))
        (let [[code _ moved?] (run [{:ws-id "recover-2" :project :nido :named #{"f1"} :settled #{"f1"}}
                                    {:ws-id "recover-3" :project :a :named #{"f1"} :settled #{}}
                                    {:ws-id "recover-4" :project :nido :named #{"f1"} :settled #{}
                                     :closed {:outcome :done}}])]
          (is (nil? code))
          (is moved? "a settled failure, one moving with its recovery, or a closed recovery parts nothing"))))))

(deftest split-does-not-refuse-for-a-left-behind-project-whose-trigger-on-the-source-is-off
  (let [exited (atom nil)
        moved? (atom false)
        trig   {:a [{:name :t :source {:type :slack-channel :channel "C1" :poll "2m"}}]
                :b [{:name :t :source {:type :slack-channel :channel "C1" :poll "2m"} :enabled? false}]}]
    (with-parent
      (fn [h]
        (with-redefs [clutch/current (constantly [:clutch {:name "m" :home h :machine "/m" :mothership? true}])
                      nido.platform.project/list-projects (constantly {"nido" {} "a" {} "b" {}})
                      nc/services-running (constantly [])
                      sstate/read-registry (constantly {})
                      triggers/load-for-project (fn [p] (get trig p []))
                      nc/with-store-served (fn [& _] (reset! moved? true) (throw (ex-info "stop here" {})))
                      nc/exit! (fn [c] (reset! exited c))]
          (let [out (with-out-str (try (nc/split ":name" "x" ":projects" "[a]") (catch Exception _ nil)))]
            (is (not (str/includes? out "used by b"))
                "a trigger switched off on the shared source starts nothing, so it does not refuse")
            (is @moved? "the split goes past the shared-source check")))))))

(deftest split-refuses-to-take-a-slack-source-a-project-left-behind-uses
  (let [exited (atom nil)
        moved? (atom false)
        srcs   {:a [{:type :slack-channel :channel "C1"}]
                :b [{:type :slack-channel :channel "C1"}]
                :c [{:type :slack-channel :channel "C9"}]}]
    (with-parent
      (fn [h]
        (with-redefs [clutch/current (constantly [:clutch {:name "m" :home h :machine "/m" :mothership? true}])
                      nido.platform.project/list-projects (constantly {"nido" {} "a" {} "b" {} "c" {}})
                      nc/services-running (constantly [])
                      sstate/read-registry (constantly {})
                      intake/sources-for (fn [ps & _] (vec (mapcat srcs ps)))
                      sf/keep-settled! (fn [_] (reset! moved? true))
                      nc/exit! (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/split ":name" "x" ":projects" "[a]"))]
            (is (= 1 @exited))
            (is (str/includes? out "used by b"))
            (is (str/includes? out "add b to :projects"))
            (is (not (str/includes? out "c (")) "a project on another source is not named")
            (is (not @moved?) "it refuses before anything is kept or moved")))))))

;; A recovery run's turn: the core gives its process NIDO_CORE_WORK beside NIDO_CORE_JOB.
(def ^:private recovery-turn {"NIDO_CORE_WORK" "run:nido/rec-1" "NIDO_CORE_JOB" "t-1"})

(defn- phonehome!
  "Run nido:phonehome with `args` in a process whose turn environment is `env`, every send landing
   in a legacy home under `home`. Answers {:out :exited :phoned :inbox} — the exit code, what
   phone-home! was handed, and the messages the inbox holds."
  [home env & args]
  (let [exited (atom nil) phoned (atom [])]
    (with-redefs [nc/turn-env                                (constantly env)
                  nc/exit!                                   (fn [c] (reset! exited c) (throw (ex-info "exited" {})))
                  clutch/current                             (constantly [:legacy home])
                  sf/running-release                         (constantly "20261203-abc123")
                  nido.coordinator.lane.restore/phone-home!  (fn [& as] (swap! phoned conj (vec as))
                                                               {:id "defect-1" :failures [:f] :release "r"})]
      (let [out (with-out-str (try (apply nc/phonehome-cmd args)
                                   (catch clojure.lang.ExceptionInfo e
                                     (when-not (= "exited" (ex-message e)) (throw e)))))
            dir (fs/path home "phonehome" "inbox")]
        {:out out :exited @exited :phoned @phoned
         :inbox (if (fs/exists? dir) (mapv #(edn/read-string (slurp (str %))) (fs/glob dir "*.edn")) [])}))))

(deftest phonehome-sends-a-defect-for-the-calling-turns-run-alone
  ;; A :run option would let a person's shell or another run's turn send a defect for a recovery it
  ;; is not; the verb takes none, and phone-home! finds its run from the calling turn.
  (with-parent
    (fn [h]
      (let [{:keys [out exited phoned]} (phonehome! h recovery-turn ":kind" "defect" ":body" "b" ":run" "rec-1")]
        (is (= 1 exited))
        (is (str/includes? out ":run is not taken"))
        (is (empty? phoned) "nothing is sent for a named run"))
      (let [{:keys [out exited phoned inbox]} (phonehome! h recovery-turn ":kind" "defect" ":body" "b")]
        (is (nil? exited))
        (is (= [["b"]] phoned) "phone-home! is handed the body alone")
        (is (empty? inbox) "the verb itself hands nothing to send!")
        (is (str/includes? out "phoned home · defect-1"))))))

(deftest phonehome-refuses-asked-in-a-recovery-runs-turn
  ;; A turn's agent cannot pass its own report off as a person's.
  (with-parent
    (fn [h]
      (let [{:keys [out exited phoned inbox]}
            (phonehome! h recovery-turn ":kind" "defect" ":asked" "please report it" ":body" "b")]
        (is (= 1 exited))
        (is (str/includes? out ":asked is not taken"))
        (is (empty? phoned))
        (is (empty? inbox))))))

(deftest phonehome-refuses-a-defect-from-a-turn-that-runs-no-run
  ;; A conductor's or a unit's turn: NIDO_CORE_WS and NIDO_CORE_JOB, no NIDO_CORE_WORK.
  (with-parent
    (fn [h]
      (doseq [env [{"NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_JOB" "conductor-1"}
                   {"NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_JOB" "u-1" "NIDO_CORE_UNIT" "u"}]]
        (let [{:keys [out exited phoned inbox]} (phonehome! h env ":kind" "defect" ":body" "b")]
          (is (= 1 exited))
          (is (str/includes? out "a turn phones home only a recovery's defect"))
          (is (str/includes? out "Raise the defect to the person") "the refusal names the way out")
          (is (str/includes? out "under :asked, from outside every turn"))
          (is (empty? phoned) "phone-home! is never reached")
          (is (empty? inbox) "nothing is sent"))
        (let [{:keys [out exited phoned inbox]} (phonehome! h env ":kind" "defect" ":asked" "report it" ":body" "b")]
          (is (= 1 exited) ":asked does not make a turn a person")
          (is (str/includes? out "a turn phones home only a recovery's defect")
              "a run-less turn's :defect gets the way-out refusal whether or not :asked is passed")
          (is (str/includes? out "Raise the defect to the person"))
          (is (empty? phoned))
          (is (empty? inbox)))
        (let [{:keys [out exited inbox]} (phonehome! h env ":kind" "chat" ":asked" "report it" ":body" "b")]
          (is (= 1 exited) ":asked stays refused in a run-less turn for every other kind")
          (is (str/includes? out ":asked is not taken"))
          (is (empty? inbox)))))))

(deftest phonehome-sends-a-persons-report-from-no-turn-once
  (with-parent
    (fn [h]
      (let [args [":kind" "defect" ":asked" "report this to the mothership" ":body" "the board shows no runs"]
            {:keys [out exited phoned inbox]} (apply phonehome! h {} args)
            [m] inbox]
        (is (nil? exited))
        (is (empty? phoned) "a person's report records nothing on any run")
        (is (str/includes? out "phoned home · report-"))
        (is (str/includes? out (str "phoned home · " (:id m) " · the person's report, attached to no run"))
            "the success line names the message id and says it is attached to no run")
        (is (= 1 (count inbox)))
        (is (= :defect (:kind m)))
        (is (= "legacy" (:origin m)))
        (is (= #{:id :kind :body :origin :sent-at} (set (keys m))))
        (is (str/starts-with? (:body m) "Reported at the person's request"))
        (is (str/includes? (:body m) "The person asked: \"report this to the mothership\""))
        (is (str/includes? (:body m) "Origin clutch: legacy"))
        (is (str/includes? (:body m) "Release: 20261203-abc123"))
        (is (str/ends-with? (:body m) "the board shows no runs"))
        (is (not (fs/exists? (fs/path h "core"))) "nothing is held or recorded in the clutch")
        (let [again (apply phonehome! h {} args)]
          (is (nil? (:exited again)))
          (is (= inbox (:inbox again)) "the same report sent twice arrives once"))
        (let [other (phonehome! h {} ":kind" "defect" ":asked" "report this to the mothership" ":body" "another thing")]
          (is (= 2 (count (:inbox other))) "a different report is a message of its own"))))))

(deftest phonehome-refuses-a-persons-report-without-words-or-body
  (with-parent
    (fn [h]
      (doseq [args [[":kind" "defect" ":body" "b"]
                    [":kind" "defect" ":asked" "" ":body" "b"]
                    [":kind" "defect" ":asked" "   " ":body" "b"]
                    [":kind" "defect" ":asked" "report it"]
                    [":kind" "defect" ":asked" "report it" ":body" ""]
                    [":kind" "defect" ":asked" "report it" ":body" "  "]]]
        (let [{:keys [out exited phoned inbox]} (apply phonehome! h {} args)]
          (is (= 1 exited) (pr-str args))
          (is (str/includes? out "phonehome REFUSED") (pr-str args))
          (is (empty? phoned))
          (is (empty? inbox) (str "nothing is sent for " (pr-str args))))))))

(deftest split-moves-whole-only-what-is-kept-for-the-moved-projects-alone
  (with-parent
    (fn [parent]
      (let [h  (str parent "/home") x (str parent "/new")
            known ["sessions" "ports" "a" "ab"]]
        ;; shared files a project's name could spell
        (put-file! h "state" "sessions.edn" "{}")
        (put-file! h "state" "ports.edn" "{}")
        ;; runtimes and session files, keyed <project>--<key>
        (put-file! h "state" "sessions--s1" "session.edn" "{}")
        (put-file! h "state" "a--s1" "session.edn" "{}")
        (put-file! h "state" "ab--s1" "session.edn" "{}")
        (put-file! h "links" "a--s1.edn" "{}")
        (put-file! h "links" "ab--s1.edn" "{}")
        (#'nc/move-whole! h x known ["sessions" "ports" "a"] {} #{})
        (is (fs/exists? (fs/path h "state" "sessions.edn")) "the session registry stays")
        (is (fs/exists? (fs/path h "state" "ports.edn")) "the port ledger stays")
        (is (fs/exists? (fs/path x "state" "sessions--s1")) "a moved project's runtime moves")
        (is (fs/exists? (fs/path x "state" "a--s1")))
        (is (fs/exists? (fs/path x "links" "a--s1.edn")))
        (is (fs/exists? (fs/path h "state" "ab--s1")) "ab's runtime is not a's")
        (is (fs/exists? (fs/path h "links" "ab--s1.edn")) "nor its links")))))

(deftest adopt-refuses-while-an-unregistered-projects-runtime-runs
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        ;; a failed start's JVM, of a project removed since: no registry entry, no registered owner
        (put-file! m "state" "gone--s1" "repl.pid" (str (.pid (java.lang.ProcessHandle/current))))
        ;; and a cluster it left running
        (fs/create-dirs (fs/path m "state" "gone--s2" "pg-data"))
        (with-redefs [nc/machine                   (constantly m)
                      clutch/current               (constantly [:legacy m])
                      core/nido-home               (constantly m)
                      triggers/load-for-project    (constantly [])
                      sstate/read-registry         (constantly {})
                      pg/detect-running-postmaster (fn [d] {:status (if (str/includes? (str d) "gone--s2") :running :stopped)})
                      sup/with-service             (constantly {:ok? true})
                      nc/services-running          (constantly [])
                      nc/exit!                     (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt))]
            (is (= 1 @exited))
            (is (str/includes? out "state/gone--s1"))
            (is (str/includes? out "state/gone--s2")))
          (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
          (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))))))

(deftest adopt-refuses-while-a-preview-recorded-in-edn-runs
  ;; a dashboard preview records itself as previews/<inst>.edn {:pid :port}, not as a pid file
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (put-file! m "previews" "nido--s1.edn" (pr-str {:pid (.pid (java.lang.ProcessHandle/current)) :port 9123}))
        (with-redefs [nc/machine                   (constantly m)
                      clutch/current               (constantly [:legacy m])
                      core/nido-home               (constantly m)
                      triggers/load-for-project    (constantly [])
                      sstate/read-registry         (constantly {})
                      sup/with-service             (constantly {:ok? true})
                      nc/services-running          (constantly [])
                      nc/exit!                     (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt))]
            (is (= 1 @exited))
            (is (str/includes? out "processes run out of previews")))
          (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
          (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))))))

(deftest split-refuses-on-an-inherited-name-before-moving-anything
  (with-parent
    (fn [h]
      (let [exited (atom nil)]
        (put-file! h "projects.edn" (pr-str {"nido" {:directory h} "a" {:directory h} "images" {:directory h}}))
        (put-file! h "state" "a--s1" "x" "1")
        (with-redefs [clutch/current          (constantly [:clutch {:name "m" :home h :machine "/m" :mothership? true}])
                      nc/services-running     (constantly [])
                      sstate/read-registry    (constantly {})
                      nc/exit!                (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/split ":name" "x" ":projects" "[a]"))]
            (is (= 1 @exited))
            (is (str/includes? out "images") out))
          (is (fs/exists? (fs/path h "state" "a--s1")) "nothing moved")
          (is (not (fs/exists? (clutch/home-of "/m" "x"))) "no clutch made"))))))

(deftest adopt-removes-a-checkout-of-a-repository-no-project-registers
  (with-parent
    (fn [parent]
      (let [m    (str parent "/.nido")
            src  (str (fs/create-dirs (fs/path parent "gone")))
            gsrc (str (fs/create-dirs (fs/path parent "gone-git")))
            sh   (fn [dir & args] (apply babashka.process/shell {:dir dir :out :string :err :string} args))
            tree (str (fs/path m "runs" "review-1" "tree"))
            gwt  (str (fs/path m "run-checkouts" "x" "r1"))
            exited (atom nil)]
        ;; a review's reading tree of a project removed since, and a run's git worktree of another
        (sh src "jj" "git" "init" "--colocate")
        (spit (str (fs/path src "f.txt")) "x\n")
        (sh src "jj" "commit" "-m" "base")
        (fs/create-dirs (fs/parent tree))
        (sh src "jj" "workspace" "add" "--name" "review-1" tree)
        (sh gsrc "git" "init" "-q")
        (spit (str (fs/path gsrc "f.txt")) "x\n")
        (sh gsrc "git" "add" ".")
        (sh gsrc "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qm" "base")
        (fs/create-dirs (fs/parent gwt))
        (sh gsrc "git" "worktree" "add" "-q" "--detach" gwt)
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      sup/with-service          (constantly {:ok? true})
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (nc/adopt ":install" "false")
          (is (nil? @exited))
          (is (not (str/includes? (:out (sh src "jj" "workspace" "list")) "review-1"))
              "the reading tree is forgotten by the repository that records it")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "runs" "review-1" "tree")))
              "and not moved with the home")
          (is (not (str/includes? (:out (sh gsrc "git" "worktree" "list")) "r1"))
              "the git worktree is pruned from its repository")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "run-checkouts" "x" "r1")))))))))

(defn- ended-pid
  "The pid of a process that has run and exited."
  []
  (let [p (.start (ProcessBuilder. ^java.util.List ["true"]))]
    (.waitFor p)
    (.pid p)))

(def ^:private any-port
  "Bound, it is a free port the system picks at that moment, so no other program can take it first."
  0)

(deftest export-then-import-carries-a-clutch-to-another-machine
  (with-parent
    (fn [parent]
      (let [src-m   (str parent "/devbox/.nido")
            src-u   (str parent "/devbox")
            mother  (clutch/register! {:name "mothership" :band [8800 12799]} src-m)
            brian   (clutch/register! {:name "brian" :band [12800 16799]} src-m)
            h       (:home mother)
            src-dir (str src-u "/Code/nido")
            dst-u   (str parent "/laptop")
            dst-m   (str dst-u "/.nido")
            dst-dir (str (fs/create-dirs (fs/path dst-u "Code" "nido")))
            out     (str parent "/export")
            children (atom [])
            installs (atom [])
            removed  (atom [])]
        (fs/create-dirs src-dir)
        (put-file! h "projects.edn" (pr-str {"nido" {:directory src-dir :landing :push-main}}))
        (put-file! h "projects" "nido" "ws.edn" (pr-str {:worktree (str src-u "/Code/nido-worktrees/s1")
                                                          :log (str h "/runs/r1/log") :other (str (:home brian) "/x")
                                                          :legacy (str src-m "/runs/r0")}))
        (put-file! h "runs" "r1" "report.json" (str "{\"target\":{\"cwd\":\"" src-dir "\"}}"))
        (put-file! h "core" "images" "ab" (str "binary " src-dir))
        (put-file! h "sessions" "nido" "s1" "CLAUDE.md" "pinned to the source")
        (put-file! h "core" "releases" "r" "x" "a release")
        (put-file! h "core" "readings" "groups-1.db" "derived")
        (put-file! h "core" "derivation.edn" "{:state :running}")
        ;; A turn's pid record whose process has ended: a fixed pid such as 123 is whatever the host
        ;; runs under it, and export rightly refuses a home a live process runs out of.
        (put-file! h "core" "turns" "t" "pid" (str (ended-pid)))
        (put-file! h "desk" "desk.edn" "{:person :elsewhere}")
        (put-file! h "secrets" "nido-notion" "tok")
        (put-file! h "run-checkouts" "w" ".git" "gitdir: /elsewhere")
        (put-file! h "run-checkouts" "w" "f" "checked out")
        (with-redefs [clutch/current           (constantly [:clutch mother])
                      nc/dashboard-port        (constantly any-port)
                      nc/services-running      (constantly [])
                      nc/running-sessions      (constantly [])
                      ;; never the host's own service manager
                      sup/with-service         (fn [role verb]
                                                 (swap! removed conj [role (= verb sup/uninstall!)
                                                                      (fs/exists? (fs/path out "secrets" "nido-notion"))
                                                                      (fs/exists? (fs/path out "manifest.edn"))])
                                                 {:ok? true})
                      secrets/read-secret      {"nido-notion" "tok"}
                      nc/exit!                 (fn [c] (throw (ex-info "exited" {:code c})))]
          (nc/export-cmd ":to" out))
        (is (= (for [r [:core :intake :dashboard :read]] [r true true false]) @removed)
            "the clutch's services are uninstalled here once the copy is whole, before an import would take it")
        (is (fs/exists? (fs/path out "manifest.edn")))
        (testing "export leaves the machine-local behind and the home as it was"
          (is (fs/exists? (fs/path out "home" "runs" "r1" "report.json")))
          (doseq [gone [["sessions"] ["core" "releases"] ["core" "readings"] ["core" "derivation.edn"] ["core" "turns" "t" "pid"] ["desk"] ["secrets"] ["run-checkouts" "w"]]]
            (is (not (fs/exists? (apply fs/path out "home" gone))) (str gone)))
          (is (= "tok" (slurp (str (fs/path out "secrets" "nido-notion")))))
          (is (fs/exists? (fs/path h "sessions" "nido" "s1" "CLAUDE.md")) "the source home is untouched")
          (is (= {:directory src-dir :worktrees (str src-u "/Code/nido-worktrees")}
                 (get-in (edn-at out "manifest.edn") [:projects "nido"]))))
        (with-redefs [nc/machine            (constantly dst-m)
                      clutch/current        (constantly [:legacy dst-m])
                      nc/run-child!         (fn [c form in] (swap! children conj [(:name c) form in]) "")
                      nc/install-services!  (fn [c dir] (swap! installs conj [(:name c) dir]))
                      nc/exit!              (fn [c] (throw (ex-info "exited" {:code c})))
                      clutch/machine-dir    (constantly dst-m)]
          (binding [*out* (java.io.StringWriter.)]
            (with-redefs [nc/rebased-dir (fn [_ d] (str/replace d src-u dst-u))]
              (nc/import-cmd ":from" out ":remote-host" "devbox"))))
        (let [home (str dst-m "/homes/mothership")
              ws   (edn-at home "projects" "nido" "ws.edn")]
          (is (= {"nido" {:directory dst-dir :landing :push-main}} (edn-at home "projects.edn")))
          (is (= (str dst-u "/Code/nido-worktrees/s1") (:worktree ws)))
          (is (= (str home "/runs/r1/log") (:log ws)))
          (is (= (str home "/runs/r0") (:legacy ws)) "a legacy path, as the source's rehomer read it")
          (is (= (str (:home brian) "/x") (:other ws)) "another clutch's path is kept as written")
          (is (str/includes? (slurp (str (fs/path home "runs" "r1" "report.json"))) dst-dir))
          (is (= (str "binary " src-dir) (slurp (str (fs/path home "core" "images" "ab")))) "an image store is never rewritten")
          (let [reg (edn-at dst-m "clutches.edn")]
            (is (= "mothership" (:mothership reg)))
            (is (= [{:host "devbox" :machine src-m}] (:remotes reg))))
          (is (= [["mothership" dst-dir]] @installs))
          (is (= {"nido-notion" "tok"} (edn/read-string (nth (first @children) 2))))
          (is (not (fs/exists? (fs/path out "secrets"))) "the exported credentials are gone once stored"))))))

(deftest an-export-ends-ok-only-with-the-services-stopped-and-uninstalled
  (with-parent
    (fn [parent]
      (let [m   (str parent "/.nido")
            c   (clutch/register! {:name "mothership" :band [8800 12799]} m)
            run (fn [out {:keys [running uninstall rsync port] :or {port any-port}}]
                  (let [verbs (atom []) checks (atom running) code (atom nil)
                        text (with-out-str
                               (with-redefs [clutch/current      (constantly [:clutch c])
                                             nc/dashboard-port   (constantly port)
                                             nc/services-running (fn [] (let [r (first @checks)] (swap! checks rest) (or r [])))
                                             nc/running-sessions (constantly [])
                                             secrets/read-secret (constantly nil)
                                             nc/rsync!           (or rsync @#'nc/rsync!)
                                             ;; never the host's own service manager
                                             sup/with-service    (fn [role verb] (swap! verbs conj role) (uninstall role verb))
                                             nc/exit!            #(reset! code %)]
                                 (nc/export-cmd ":to" out)))]
                    {:text text :code @code :verbs @verbs}))
            ok  (constantly {:ok? true})]
        (put-file! (:home c) "projects.edn" "{}")
        (testing "a service that cannot be uninstalled fails the export, naming it"
          (let [{:keys [text code]} (run (str parent "/a") {:uninstall (fn [r _] (if (= :intake r) {:ok? false :err "busy"} {:ok? true}))})]
            (is (= 1 code))
            (is (re-find #"uninstalling mothership's services here failed — intake: busy" text))
            (is (not (fs/exists? (fs/path parent "a" "manifest.edn")))
                "and leaves no copy an import takes, while the source may still start")
            (is (not (str/includes? text "export ok")))))
        (testing "a service that started during the copy fails it, and none is uninstalled"
          (let [{:keys [text code verbs]} (run (str parent "/b") {:running [[] [:core]] :uninstall ok})]
            (is (= 1 code))
            (is (re-find #"started while it was copied: core" text))
            (is (empty? verbs))))
        (testing "a service that ran and stopped again during the copy fails it, named by what it wrote"
          (doseq [[role file] [["core" ["core" "core.db"]] ["intake" ["coordinator" "status.edn"]]
                               ["dashboard" ["core" "dashboard.log"]]]]
            (let [{:keys [text code verbs]}
                  (run (str parent "/ran-" role)
                       {:uninstall ok :rsync (fn [& _] (apply put-file! (:home c) (conj file (str "written by " role))))})]
              (is (= 1 code))
              (is (str/includes? text (str "started while it was copied: " role " ")))
              (is (empty? verbs)))))
        (testing "no dashboard can bind its port while the home is copied"
          ;; A program that asks for this very port may still take it before the export binds it, or
          ;; once it is given back: only those two are tried again, on another port. An export that
          ;; never gives its port back does so on every one.
          (let [held (fn [n]
                       (let [port  (ports/quiet-port)
                             bound (atom nil)
                             r     (run (str parent "/held-" n)
                                        {:uninstall ok :port port
                                         :rsync (fn [_ to _]
                                                  (fs/create-dirs to)
                                                  (reset! bound (not (process/port-free? port))))})]
                         (assoc r :bound @bound
                                :taken? (str/includes? (:text r) (str "port " port " cannot be held"))
                                :given-back? (process/port-free? port))))
                tries (take 5 (map held (iterate inc 0))) ; unchunked: one try unless it was disturbed
                {:keys [code bound given-back?]} (or (first (filter #(and (not (:taken? %)) (:given-back? %)) tries))
                                                     (last tries))]
            (is (nil? code))
            (is (true? bound))
            (is given-back? "and it is given back")))
        (testing "a port something else holds refuses the export before anything is copied"
          (with-open [holder (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))]
            (let [port   (.getLocalPort holder)
                  copied (atom false)
                  {:keys [text code verbs]} (run (str parent "/taken") {:uninstall ok :port port
                                                                        :rsync (fn [& _] (reset! copied true))})]
              (is (= 1 code))
              (is (str/includes? text (str "port " port " cannot be held")))
              (is (false? @copied))
              (is (empty? verbs)))))
        (testing "a service found running once the units are gone fails it"
          (let [{:keys [text code verbs]} (run (str parent "/late") {:running [[] [] [:intake]] :uninstall ok})]
            (is (= 1 code))
            (is (seq verbs))
            (is (re-find #"copied: intake" text))
            (is (not (str/includes? text "export ok")))
            (is (not (fs/exists? (fs/path parent "late" "manifest.edn"))))))
        (testing "a copy that failed leaves the services installed"
          (let [{:keys [code verbs]} (run (str parent "/c") {:uninstall ok
                                                             :rsync (fn [& _] (throw (ex-info "disk full" {:refused :clutch})))})]
            (is (= 1 code))
            (is (empty? verbs))))))))

(deftest import-refuses-a-machine-holding-a-home-not-yet-adopted
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") out (str parent "/export")]
        (put-file! m "projects.edn" "{}")
        (put-file! out "manifest.edn" (pr-str {:clutch "mothership" :band [8800 12799] :projects {} :source {}}))
        (fs/create-dirs (fs/path out "home"))
        (with-redefs [nc/machine (constantly m)
                      clutch/current (constantly [:legacy m])
                      nc/exit! (fn [c] (throw (ex-info "exited" {:code c})))]
          (is (re-find #"holds a home not yet adopted"
                       (with-out-str (try (nc/import-cmd ":from" out) (catch Exception _ nil))))))))))

(deftest the-store-reader-s-start-is-confirmed-by-the-store-not-a-stopped-core
  (with-parent
    (fn [home]
      (fs/create-dirs (fs/path home "core"))
      (spit (str (fs/path home "core" "core.db")) "")
      ;; what the core writes once its store holds the operator, read in-process: no process is
      ;; started to confirm the Owner [owned-before-it-exists]
      (spit (str (fs/path home "core" "operator.edn")) (pr-str {:id "operator:clutch" :at 42}))
      (let [seen (atom nil)]
        (with-redefs [nido.platform.launch/operator-enclosure
                      (fn [] {:id "e" :owner {:kind :operator :id "operator:clutch"} :class :operator})
                      nido.platform.launch/start-owned!
                      (fn [enc & _]
                        (reset! seen (#'nido.platform.launch/recorder-answer :owner (:owner enc)))
                        {:started false :because "not started in this test"})]
          ;; no core client answers: the home's core is stopped
          (binding [nido.platform.launch/*recorder* nil]
            (is (thrown? clojure.lang.ExceptionInfo (#'nc/with-store-served home (constantly :read))))))
        (is (= {:recorded :committed :position 0 :committed-at 42} @seen)
            "its Owner is confirmed by the store's own record of the operator"))
      (testing "and refused where the store records none"
        (fs/delete (fs/path home "core" "operator.edn"))
        (is (= :refused (:recorded ((:owner (#'nc/store-recorder home)) {:kind :operator :id "operator:clutch"}))))))))
