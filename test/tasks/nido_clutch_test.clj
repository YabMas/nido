(ns tasks.nido-clutch-test
  "adopt and split against machine directories made in the temp dir — never ~/.nido. Every seam
   that would reach the host (children, the JVM store move, the Keychain, the port ledger,
   jj workspaces, the shared session registry) is redefined."
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.halt]
   [nido.coordinator.lane.rebase :as rebase]
   [nido.session.failure]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.source.start-failures :as sf]
   [nido.boot.intake :as intake]
   [nido.core.images]
   [nido.core.release :as release]
   [nido.metrology.sample]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]
   [nido.platform.enclosure.container]
   [nido.platform.process :as process]
   [nido.platform.runtime]
   [nido.platform.secrets :as secrets]
   [nido.session.change :as change]
   [nido.session.launcher :as launcher]
   [nido.session.state :as sstate]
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
    (try (f (str (fs/canonicalize d))) (finally (fs/delete-tree d)))))

(defn- put-file! [& parts]
  (let [content (last parts) f (apply fs/path (butlast parts))]
    (fs/create-dirs (fs/parent f))
    (spit (str f) content)))

(defn- edn-at [& parts] (edn/read-string (slurp (str (apply fs/path parts)))))

(defn- stream-home!
  "What the runtime's import does with an export at `out` (`nc/home-in-argv`'s two rsyncs, run
   here without a container): stream the home its manifest names into `staging`, with the export's
   filter, then the Attempt logs it carries all the same. Answers `staging`."
  [out staging]
  (let [from (:from-home (edn-at out "manifest.edn"))]
    (fs/create-dirs staging)
    (doseq [argv [["rsync" "-a" (str "--exclude-from=" out "/home-filter.txt") (str from "/") (str staging "/")]
                  ["rsync" "-a" (str "--files-from=" out "/home-recent-logs.txt") (str from "/") (str staging "/")]]]
      (let [exit (.waitFor (.start (.redirectErrorStream (ProcessBuilder. ^java.util.List argv) true)))]
        (assert (#{0 24} exit) (str argv " exited " exit))))
    staging))

(deftest adopt-moves-the-legacy-home-into-the-mothership
  (with-parent
    (fn [parent]
      (let [m        (str parent "/.nido")
            src      (str (fs/create-dirs (fs/path parent "src")))
            children (atom [])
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
                      nc/services-running          (constantly [])
                      launcher/remove-artifacts!   (fn [p sn] (swap! homes conj [p sn]))
                      nc/remove-checkout!          (fn [_ i _] (swap! removed conj i) nil)
                      nc/run-child!                (fn [c form _] (swap! children conj [c form]) (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                     (fn [c] (reset! exited c))]
          (testing "the home moves whole, and adopt names the containers that serve it"
            (is (str/includes? (with-out-str (nc/adopt)) "bb nido:runtime:up :clutch mothership"))
            (is (nil? @exited))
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
            (is (empty? @children) "the waiting analyses move with the home; no child refires them, and no credential is moved"))
          (testing "adopting again is refused"
            (nc/adopt)
            (is (= 1 @exited))))))))

(deftest adopt-refuses-while-a-service-runs
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") exited (atom nil) removed (atom 0)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      nc/services-running       (constantly [:core])
                      nc/remove-checkout!       (fn [& _] (swap! removed inc) nil)
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt))]
            (is (= 1 @exited))
            (is (str/includes? out "services still run on the legacy home: core")))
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
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      ;; as the real one: the directory is deleted whether the forget fails or not
                      nc/remove-checkout!       (fn [_ i _]
                                                  (swap! forgets conj i)
                                                  (when @failing?
                                                    (throw (ex-info "forgetting nido--s's checkout workspace failed: jj: workspace forget failed" {:refused true}))))
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt))]
            (is (= 1 @exited))
            (is (str/includes? out "workspace forget failed"))
            (is (not (fs/exists? (clutch/clutches-file m))) "nothing registered")
            (is (fs/exists? (fs/path m "projects.edn")) "nothing moved"))
          (testing "adopting again makes the forget its checkout's directory no longer shows"
            (reset! failing? false) (reset! exited nil)
            (nc/adopt)
            (is (nil? @exited))
            (is (= ["nido--s" "nido--s"] @forgets))))))))

(deftest adopt-removes-every-checkout-a-repository-records-under-the-home
  (with-parent
    (fn [parent]
      (let [m    (str parent "/.nido")
            src  (str (fs/create-dirs (fs/path parent "src")))
            sh   (fn [& args] (apply babashka.process/shell {:dir src :out :string :err :string} args))
            tree (str (fs/path m "runs" "baseline-loop-1" "tree"))
            orphan (str (fs/path m "runs" "baseline-loop-2" "tree"))
            left   (str (fs/path m "state" "gone--s" "checkout"))
            other  (str (fs/create-dirs (fs/path parent "other")))
            osh    (fn [& args] (apply babashka.process/shell {:dir other :out :string :err :string} args))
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
        ;; a runtime's checkout of a project registered no more
        (osh "jj" "git" "init" "--colocate")
        (fs/create-dirs (fs/parent left))
        (osh "jj" "workspace" "add" "--name" "nido-s" left)
        (put-file! m "projects.edn" (pr-str {"nido" {:directory src}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (nc/adopt)
          (is (nil? @exited))
          (is (not (str/includes? (:out (sh "jj" "workspace" "list")) "baseline-loop-1"))
              "a review's reading tree is forgotten by the repository that records it")
          (is (not (str/includes? (:out (osh "jj" "workspace" "list")) "nido-s"))
              "one of a project since unregistered is forgotten by its repository too")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "state" "gone--s" "checkout"))))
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
        ;; which clutch it acts for is resolved as it is, never stubbed: once the list exists this
        ;; process, started before the new home was, acts for none
        (with-redefs-fn {#'clutch/env     (constantly {:machine m :cwd parent})
                         #'release/set-up! (fn [_ _ env] (swap! children conj env))
                         #'nc/run-child!  (fn [c form _] (swap! children conj [c form]) "")
                         #'nc/exit!       (fn [c] (throw (ex-info "exited" {:code c})))}
          #(is (str/includes? (with-out-str (nc/adopt)) "adopt ok")))
        (testing "every step of it acts for the new clutch"
          (is (= {"NIDO_HOME" (str m "/homes/mothership") "NIDO_MACHINE" m} (first @children)) "set up acting for the new clutch")
          (is (fs/directory? (str parent "/.nido/homes/mothership")))
          (is (= "mothership" (:mothership (edn-at m "clutches.edn"))))
          (is (str/includes? (second (second @children)) "nido.platform.project/add!")
              "the nido project is registered by a child acting for the new home"))))))

(deftest a-setup-verb-records-its-operator-before-any-call
  ;; [operator-enclosure]: adopt reads what it is refused on first, then opens the store of the home
  ;; its calls are confirmed against and records the operator (`release/set-up!`), so its children
  ;; run with that Owner durable — never through a bypass of the recorder port —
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
                      nc/exit!        (fn [c] (throw (ex-info "exited" {:code c})))]
          (is (str/includes? (with-out-str (nc/adopt)) "a fresh mothership")
              "a fresh machine is adopted as one, never read as a legacy home")
          (is (= [:set-up home true] (first @seen)) "the new home is set up once it exists, before any call")
          (is (= [[:child false]] (rest @seen))
              "and its child asks the recorder port as any other")
          (is (not (fs/exists? (str m "/core"))) "the machine directory holds no store"))
        (testing "a setup that fails refuses the verb before any call"
          (fs/delete-tree m)
          (let [seen (atom [])]
            (with-redefs [nc/machine      (constantly m)
                          clutch/current  (constantly [:legacy m])
                          release/set-up! (fn [_ _ _] (throw (ex-info "setting up failed" {})))
                          nc/run-child!   (fn [_ _ _] (swap! seen conj :child) "")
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
      (let [m (str parent "/.nido") exited (atom nil)]
        (put-file! m "projects.edn" (pr-str {"nido" {:directory parent}}))
        (with-redefs [nc/machine                (constantly m)
                      clutch/current            (constantly [:legacy m])
                      core/nido-home            (constantly m)
                      triggers/load-for-project (constantly [])
                      sstate/read-registry      (constantly {})
                      nc/services-running       (constantly [])
                      nc/exit!                  (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt ":band" "[9000 8999]"))]
            (is (= 1 @exited))
            (is (str/includes? out "a band is"))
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
          (let [out (with-out-str (nc/adopt))]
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
        (doseq [d [["projects" "a" "session.edn"] ["sessions" "a" "x"]
                   ["chats" "a" "x"] ["state" "a--s1" "worktree.edn"] ["state" "nido--s" "worktree.edn"]
                   ["links" "a--s1.edn"] ["runs" "a-123" "x"]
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
        (with-redefs [;; this boot's start as the runtime's kernel gives it (/proc), whatever host runs it
                      sstate/boot-began (delay (.minusSeconds (java.time.Instant/now) 3600))
                      core/nido-home             (fn [] @home)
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
                      nc/services-running        (constantly [])
                      nc/remove-checkout!        (constantly nil)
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
          (nc/split ":name" "x" ":projects" "[a]")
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
              (is (= #{"a--s1"} (set @ported))))
            (testing "whole files and directories move; the source keeps the rest"
              (doseq [d [["projects" "a"] ["sessions" "a"] ["chats" "a"]
                         ["state" "a--s1"] ["links" "a--s1.edn"] ["runs" "a-123"]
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
        (with-redefs [nc/machine                   (constantly m)
                      clutch/current               (constantly [:legacy m])
                      core/nido-home               (constantly m)
                      triggers/load-for-project    (constantly [])
                      sstate/read-registry         (constantly {})
                      nc/services-running          (constantly [])
                      nc/exit!                     (fn [c] (reset! exited c))]
          (let [out (with-out-str (nc/adopt))]
            (is (= 1 @exited))
            (is (str/includes? out "state/gone--s1")))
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
                      nc/services-running       (constantly [])
                      launcher/remove-artifacts! (constantly nil)
                      nc/run-child!             (constantly (pr-str [:moved {:moved [] :failed {}}]))
                      nc/exit!                  (fn [c] (reset! exited c))]
          (nc/adopt)
          (is (nil? @exited))
          (is (not (str/includes? (:out (sh src "jj" "workspace" "list")) "review-1"))
              "the reading tree is forgotten by the repository that records it")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "runs" "review-1" "tree")))
              "and not moved with the home")
          (is (= ["gone-git"] (keep #(when-let [[_ d] (re-find #"^worktree (.*)" %)] (fs/file-name d))
                                    (str/split-lines (:out (sh gsrc "git" "worktree" "list" "--porcelain")))))
              "the git worktree is pruned from its repository")
          (is (not (fs/exists? (fs/path parent ".nido" "homes" "mothership" "run-checkouts" "x" "r1")))))))))

(defn- ended-pid
  "The pid of a process that has run and exited."
  []
  (let [p (.start (ProcessBuilder. ^java.util.List ["true"]))]
    (.waitFor p)
    (.pid p)))

(defn- rebase-name
  "The file name session-change keeps the last rebase of the working copy at `path` under."
  [path]
  (str (fs/file-name (#'change/rebase-record-path "p" path))))

(deftest a-rebase-record-is-renamed-for-where-its-working-copy-lies-here
  (with-parent
    (fn [parent]
      (let [home (str (fs/create-dirs (fs/path parent "home")))
            from (str (fs/create-dirs (fs/path parent "there" "p-worktrees")))
            to   (str (fs/create-dirs (fs/path parent "here" "p-worktrees")))
            wt   #(str (fs/create-dirs (fs/path % "s1")))
            kept (fn [d] (with-redefs [core/nido-root (constantly home)]
                           [(#'change/rebase-record-path "p" d) (#'rebase/marker-path "p" d)]))]
        (doseq [[f v] (map vector (kept (wt from)) [{:before "arc"} {:onto "main" :token "t"}])]
          (put-file! f (pr-str v)))
        (doseq [f (kept (str (fs/create-dirs (fs/path from "gone"))))] (put-file! f "{}"))
        (wt to)
        (is (= 2 (#'nc/rekey-rebases! home {from to} [from])) "a worktree that did not come keeps its record as it was")
        (is (= [{:before "arc"} {:onto "main" :token "t"}] (map #(edn-at %) (kept (wt to))))
            "both are where the session's own readers look for them")
        (is (not-any? fs/exists? (kept (wt from))))
        (is (every? fs/exists? (kept (str from "/gone"))))
        (is (= 0 (#'nc/rekey-rebases! home {from to} [from])) "a second pass finds nothing to rename")))))

(deftest a-rebase-record-of-a-session-whose-name-holds-a-slash-is-renamed-too
  (with-parent
    (fn [parent]
      (let [home (str (fs/create-dirs (fs/path parent "home")))
            from (str (fs/create-dirs (fs/path parent "there" "p-worktrees")))
            to   (str (fs/create-dirs (fs/path parent "here" "p-worktrees")))
            kept (fn [d] (with-redefs [core/nido-root (constantly home)]
                           [(#'change/rebase-record-path "p" d) (#'rebase/marker-path "p" d)]))]
        (doseq [d [from to]] (fs/create-dirs (fs/path d "feat" "x" ".jj")))
        (doseq [f (kept (str from "/feat/x"))] (put-file! f (pr-str {:before "arc"})))
        (is (= 2 (#'nc/rekey-rebases! home {(str (fs/parent from)) (str (fs/parent to))} [from])))
        (is (= [{:before "arc"} {:before "arc"}] (map #(edn-at %) (kept (str to "/feat/x")))))))))

(defn- key-pair!
  "A throwaway OpenSSH key pair at `f`."
  [f]
  (let [r (babashka.process/sh "ssh-keygen" "-q" "-t" "ed25519" "-N" "" "-C" "throwaway" "-f" f)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "ssh-keygen: " (:err r)) {})))))

(defn- public-of
  "The public half `ssh-keygen -y` reads out of private key `text`, or what it said."
  [text]
  (let [d (str (fs/create-temp-dir)) f (str d "/k")]
    (try (fs/create-file f {:posix-file-permissions (fs/str->posix "rw-------")})
         (spit f text)
         (let [r (babashka.process/sh "ssh-keygen" "-y" "-P" "" "-f" f)] (if (zero? (:exit r)) (:out r) [:unread (:err r)]))
         (finally (fs/delete-tree d)))))

(deftest a-credential-is-carried-as-it-is-and-an-ssh-one-ends-its-last-line
  (is (= " a\n\n" (nc/whole-credential "nido-notion" " a\n\n")))
  (is (= "k\n" (nc/whole-credential "nido-ssh-key" "k\n")))
  (with-parent
    (fn [parent]
      (key-pair! (str parent "/k"))
      (let [k (slurp (str parent "/k"))]
        (is (= (slurp (str parent "/k.pub")) (public-of (nc/whole-credential "nido-ssh-key" (str/trim k))))
            "one an earlier release kept trimmed is readable again")
        (testing "and stored as it came"
          (with-redefs [nido.platform.claude-accounts/add! (fn [& _] {:added "x"})]
            (let [stored (atom {})]
              (with-redefs [secrets/store-secret! (fn [svc v] (swap! stored assoc svc v) {:exit 0 :err ""})]
                (with-out-str (with-in-str (pr-str {"nido-ssh-key" k "nido-slack" "t"}) (#'nc/store-secrets-child!))))
              (is (= {"nido-ssh-key" k "nido-slack" "t"} @stored)))))))))

(deftest the-source-s-user-home-is-told-never-the-container-s-own
  (is (nil? (nc/user-home-refusal "/Users/p" true)))
  (is (nil? (nc/user-home-refusal nil false)) "on the machine itself, its own is the source's")
  (is (re-find #":user-home <dir>" (nc/user-home-refusal nil true)))
  (is (re-find #"absolute" (nc/user-home-refusal "~" true)))
  (with-parent
    (fn [parent]
      (let [m (str parent "/.nido") c (clutch/register! {:name "b" :band [8800 8899]} m)
            export (fn [out & args]
                     (with-redefs [clutch/current (constantly [:clutch c]) clutch/machine-dir (constantly m)
                                   nc/services-running (constantly []) nc/running-sessions (constantly [])
                                   secrets/read-secret (constantly nil)
                                   nc/exit! (fn [x] (throw (ex-info "exited" {:code x})))]
                       (with-out-str (apply nc/export-cmd ":to" (str parent out) args)))
                     (:source (edn-at (str parent out) "manifest.edn")))]
        (put-file! (:home c) "projects.edn" "{}")
        (is (= "/Users/p" (:user-home (export "/x1" ":user-home" "/Users/p/"))))
        (testing "a home first copied over from another machine names that machine's directories"
          (is (= {:user-home "/home/p" :machine "/home/p/.nido" :home "/home/p/.nido/homes/b"}
                 (select-keys (export "/x2" ":user-home" "/home/p" ":source-machine" "/home/p/.nido") [:user-home :machine :home]))))))))

(deftest what-copies-a-directory-is-what-relocates-its-paths
  (let [man  (fn [ps] {:projects ps :source {:home "/h/.nido/homes/m" :machine "/h/.nido" :user-home "/h"}})
        nido {"nido" {:directory "/h/Code/nido" :worktrees "/h/Code/nido-worktrees"}}
        plan (fn [ps code & [declared]] (nc/code-plan (man ps) code (or declared {})))
        why  (fn [& args] (str/join "\n" (:refused (apply plan args))))]
    (is (= {:copies [{:name "nido" :dir "/h/Code/nido" :to "nido"} {:name "nido-worktrees" :dir "/h/Code/nido-worktrees" :to "nido-worktrees"}]
            :copied {"/h/Code/nido" "/nido/code/nido" "/h/Code/nido-worktrees" "/nido/code/nido-worktrees"}}
           (plan nido {"nido" "/h/Code/nido/" "nido-worktrees" "/h/Code/nido-worktrees"})))
    (testing "a directory that lay elsewhere than its name says is relocated to where it was copied"
      (let [ps {"p" {:directory "/h/Code/p" :worktrees "/wt/of-p" :worktrees-dir "/wt/of-p"}}
            {:keys [copied refused]} (plan ps {"p" "/h/Code/p" "p-worktrees" "/wt/of-p"})
            r (clutch/relocator (#'nc/moves-for (man ps) "/nido/machine/homes/m" {"p" "/nido/code/p"} copied))]
        (is (nil? refused))
        (is (= "/nido/code/p-worktrees/s1/x" (r "/wt/of-p/s1/x")))))
    (testing "one no project names is relocated too, and a clone taken in a checkout's place carries both names"
      (let [{:keys [copied]} (plan nido {"nido" "/scratch/nido" "fukan" "/h/Code/fukan"})
            r (clutch/relocator (#'nc/moves-for (man nido) "/nido/machine/homes/m" {"nido" "/nido/code/nido"} copied))]
        (is (= ["/nido/code/fukan/a" "/nido/code/nido/b" "/nido/code/nido/b"] (map r ["/h/Code/fukan/a" "/scratch/nido/b" "/h/Code/nido/b"])))))
    (testing "two checkouts of one name are refused by name, never renamed apart"
      (let [ps {"a" {:directory "/h/one/app"} "b" {:directory "/h/two/app"}}]
        (is (re-find #"a \(/h/one/app\) and b \(/h/two/app\) would both be copied to /nido/code/app" (why ps {"a" "/h/one/app" "b" "/h/two/app"})))
        (is (re-find #"projects a \(/h/one/app\) and b \(/h/two/app\) have one name" (why ps {"a" "/h/one/app"})) "though only one is named")))
    (is (re-find #"nido \(/x\) and other \(/y\)" (why {"other" {:directory "/h/nido"}} {"nido" "/x" "other" "/y"})) "a directory no project names, too")
    (is (re-find #"names /h/Code/nido twice, as nido and spare" (why nido {"nido" "/h/Code/nido" "spare" "/h/Code/nido"})))
    (is (re-find #"no checkout of project nido \(/h/Code/nido\)" (why nido {"nido-worktrees" "/h/Code/nido-worktrees"})))
    (is (re-find #"not an absolute directory" (why nido {"nido" "Code/nido"})))
    (testing "a directory whose recorded paths would point elsewhere than its copy"
      (is (re-find #"copies the checkout of project a, /h/b, to /nido/code/a, and the clutch would look for it at /nido/code/b"
                   (why {"a" {:directory "/h/b"} "b" {:directory "/h/a"}} {"b" "/h/b" "a" "/h/a"})))
      (is (re-find #"worktrees of project nido, /h/Code/nido-worktrees, would lie at /nido/code/wt, .* look for them at /nido/code/nido-worktrees"
                   (why nido {"nido" "/h/Code/nido" "wt" "/h/Code/nido-worktrees"})))
      (is (re-find #"look for them at /nido/code/nido/.worktrees"
                   (why nido {"nido" "/h/Code/nido" "nido-worktrees" "/h/Code/nido-worktrees"} {"nido" ".worktrees"}))
          "the declared session.edn's word counts, which replaces the carried one")
      (is (re-find #"look for them at /nido/user/wt"
                   (why {"p" {:directory "/h/p" :worktrees "/h/wt" :worktrees-dir "~/wt"}} {"p" "/h/p" "p-worktrees" "/h/wt"}))
          "one written from the person's home lies nowhere the import copies to")
      (is (:copies (plan {"p" {:directory "/h/p" :worktrees "/h/p/.worktrees" :worktrees-dir ".worktrees"}} {"p" "/h/p"} {"p" ".worktrees"}))))
    (testing "worktrees nothing copied accounts for are refused by name, never passed over"
      (let [ps  {"p" {:directory "/src/p" :worktrees "/work/wip" :worktrees-dir "/work/wip"}}
            all (fn [ps code & [ss]] (nc/code-plan (assoc (man ps) :session-dirs ss) code {}))]
        (is (re-find #"no copy of the worktrees of project p, /work/wip, a directory of its own.*\{\"/work/wip\" <directory>\}"
                     (why ps {"p" "/target/p" "wip" "/target/wip"})))
        (let [{:keys [copies copied refused]} (all ps {"p" "/target/p" "/work/wip/" "/target/wip"} ["/work/wip/s1"])
              r (clutch/relocator (#'nc/moves-for (man ps) "/nido/machine/homes/m" {"p" "/nido/code/p"} copied))]
          (is (nil? refused))
          (is (= [["/target/p" "p"] ["/target/wip" "wip"]] (map (juxt :dir :to) copies)) "named by the path it had at the source")
          (is (= ["/nido/code/wip/s1" "/nido/code/p/a"] (map r ["/work/wip/s1" "/src/p/a"]))))
        (is (re-find #"nido-worktrees, where the clutch has 1 session"
                     (str/join (:refused (all nido {"nido" "/t/nido"} ["/h/Code/nido-worktrees/s1" "/h/Code/nido"])))) "the default place, once a session lay there")
        (let [{:keys [copied]} (all nido {"nido" "/t/nido" "nido-worktrees" "/t/wts"} ["/h/Code/nido-worktrees/s1"])]
          (is (= "/nido/code/nido-worktrees" (get copied "/h/Code/nido-worktrees")) "on another machine, by its project's name"))))
    (testing "the default place with no copy and no session there is said, and the import goes on"
      (let [uncopied (fn [code & ss] (:uncopied (nc/code-plan (assoc (man nido) :session-dirs ss) code {})))]
        (is (:copies (plan nido {"nido" "/h/Code/nido"})))
        (is (re-find #"^no copy of the worktrees of project nido, /h/Code/nido-worktrees; the export records no session there"
                     (str (first (uncopied {"nido" "/h/Code/nido"} "/h/Code/nido" "/h/Code/nido-worktrees2/s1")))))
        (is (nil? (uncopied {"nido" "/h/Code/nido" "nido-worktrees" "/h/Code/nido-worktrees"})) "nothing is said of one that is copied")
        (is (nil? (uncopied {"nido" "/h/Code/nido"} "/h/Code/nido-worktrees/s1")) "one a session lay in is refused, above")
        (is (nil? (:uncopied (nc/code-plan (man {"p" {:directory "/h/p" :worktrees "/h/p/.worktrees" :worktrees-dir ".worktrees"}})
                                           {"p" "/h/p"} {})))
            "nor of one inside a checkout that is")))))

(deftest a-clutch-already-there-is-refused-before-anything-is-made
  (let [says (fn [run & [inspect]]
               (fn [argv _] (if (= "volume" (second argv)) (or inspect {:exit 0 :out "[]"}) run)))
        vols {:machine "nido-machine" :code "nido-b-code"}
        hold (fn [call] (nc/volumes-hold call "i" vols "b"))]
    (is (= {:home? true :code? false :began "t1"} (hold (says {:exit 0 :out "home some\ncode none\nbegan t1\nread\n"}))))
    (is (= {:home? false :code? false :began nil} (hold (says {:exit 0 :out "home none\ncode none\nbegan \nread\n"}))))
    (is (= {:home? false :code? false :began nil}
           (hold (says (fn [& _] (throw (ex-info "mounted" {}))) {:exit 1 :err "Error: no such volume: x"})))
        "volumes that are gone hold nothing, and are never mounted, which would make them")
    (doseq [r [{:exit 0 :out ""} {:exit 0 :out "home some\n"} {:exit 125 :err "No such image"} {:timed-out true :message "timed out"}
               {:exit 0 :out "home none\ncode \nbegan \nread\n"}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not read what the volumes of b hold" (hold (says r))) (pr-str r)))
    (is (thrown? clojure.lang.ExceptionInfo (hold (says nil {:exit 1 :err "Cannot connect to the Docker daemon"})))))
  (is (nil? (nc/held-refusal "t1" {:home? false :code? false :began nil} "b")))
  (is (nil? (nc/held-refusal "t1" {:home? false :code? true :began "t1"} "b")) "what its own interrupted run copied")
  (is (re-find #"code this import did not put there" (nc/held-refusal "t1" {:home? false :code? true :began nil} "b")))
  (is (re-find #"code this import did not put there" (nc/held-refusal "t2" {:home? false :code? true :began "t1"} "b")) "another export's")
  (is (re-find #"no import moved in" (nc/held-refusal "t1" {:home? true :code? false :began nil} "b")))
  (is (re-find #"while it moved the home" (nc/held-refusal "t1" {:home? true :code? true :began "t1"} "b"))))

(deftest what-the-volumes-hold-is-read-by-the-shell-as-it-is-written
  ;; the probe's own shell, on this host's directories
  (with-parent
    (fn [parent]
      (let [argv (atom nil)
            _    (try (nc/volumes-hold (fn [a _] (when (= "run" (second a)) (reset! argv a)) {:exit 0 :out ""}) "i" {:machine "m" :code "c"} "b")
                      (catch clojure.lang.ExceptionInfo _ nil))
            sh   (-> (last @argv) (str/replace "/nido/machine" (str parent "/m")) (str/replace "/nido/code" (str parent "/c")))
            read #(str/split-lines (:out (babashka.process/sh "sh" "-c" sh)))]
        (is (= ["home none" "code none" "began " "read"] (read)))
        (fs/create-dirs (fs/path parent "m" "homes" "b"))
        (put-file! parent "c" ".ci-tmp" "x" "")
        (is (= ["home none" "code none" "began " "read"] (read)) "what the runtime makes ready is nothing")
        (put-file! parent "m" "homes" "b" ".hidden" "")
        (put-file! parent "c" "app" "f" "")
        (put-file! parent "m" ".imports" "b" "began" "t1")
        (is (= ["home some" "code some" "began t1" "read"] (read)))))))

(deftest the-import-s-check-refuses-what-the-import-would-and-changes-nothing
  (with-parent
    (fn [parent]
      (let [m (str parent "/machine") out (str parent "/export") decl (str parent "/decl")
            check (fn [man & args]
                    (put-file! out "manifest.edn" (pr-str (merge {:clutch "b" :band [8800 8899] :exported-at "t" :source {} :projects {}} man)))
                    (with-redefs [nc/machine (constantly m) clutch/machine-dir (constantly m)
                                  clutch/current (constantly [:legacy m])
                                  nc/exit! (fn [c] (throw (ex-info "exited" {:code c})))]
                      (with-out-str (try (apply nc/import-cmd ":from" out ":claim" "c1" ":home" (str parent "/none") ":check" "true" args)
                                         (catch clojure.lang.ExceptionInfo e (when-not (:code (ex-data e)) (throw e)))))))]
        (fs/create-dirs m)
        (clutch/register! {:name "z" :band [12800 16799]} m)
        (let [before (slurp (str m "/clutches.edn"))
              ps {:projects {"p" {:directory "/x/p" :retired-kinds [:postgresql]}}}]
          (is (str/includes? (check {:projects {"p" {:directory "/x/p"}}}) "import check ok") "its checkout and its home are still to come")
          (is (re-find #"p \(:postgresql\)" (check ps)) "by what the export says of the session.edn it carries")
          (put-file! decl "p" "session.edn" "{:services []}")
          (is (str/includes? (check ps ":declarations" decl) "import check ok"))
          (is (re-find #"REFUSED" (check {:band [12800 16799]})) "a band another clutch holds")
          (is (= before (slurp (str m "/clutches.edn"))))
          (is (= ["clutches.edn"] (map fs/file-name (fs/list-dir m))) "nothing of it was made"))))))

(deftest export-then-import-carries-a-clutch-to-another-machine
  (with-parent
    (fn [parent]
      (let [src-m   (str parent "/devbox/.nido")
            src-u   (str parent "/devbox")
            mother  (clutch/register! {:name "mothership" :band [8800 12799]} src-m)
            brian   (clutch/register! {:name "brian" :band [12800 16799]} src-m)
            _       (clutch/register! {:name "x" :band [16800 20799]} src-m)
            _       (fs/create-dirs (:home brian))
            h       (:home mother)
            src-dir (str src-u "/Code/nido")
            dst-u   (str parent "/laptop")
            dst-m   (str dst-u "/.nido")
            dst-dir (str (fs/create-dirs (fs/path dst-u "Code" "nido")))
            out     (str parent "/export")
            children (atom []) registry (atom nil)]
        (fs/create-dirs src-dir)
        ;; q's worktrees lie inside its checkout
        (put-file! h "projects.edn" (pr-str {"nido" {:directory src-dir :landing :push-main} "q" {:directory (str src-u "/Code/q")}}))
        (put-file! h "projects" "q" "session.edn" (pr-str {:worktrees-dir ".worktrees" :services []}))
        (doseq [u [src-u dst-u] :let [q (str (fs/create-dirs (fs/path u "Code" "q" ".worktrees" "feat")))]]
          (fs/create-sym-link (fs/path q "lite") (str src-u "/Code/q"))
          (babashka.process/sh ["git" "init" "-q" (str u "/Code/q")]))
        (put-file! h "projects" "nido" "ws.edn" (pr-str {:worktree (str src-u "/Code/nido-worktrees/s1")
                                                          :log (str h "/runs/r1/log") :other (str (:home brian) "/x")
                                                          :legacy (str src-m "/runs/r0")}))
        (put-file! h "runs" "r1" "report.json" (str "{\"target\":{\"cwd\":\"" src-dir "\"}}"))
        (put-file! h "core" "images" "ab" (str "binary " src-dir))
        (put-file! h "sessions" "nido" "s1" "CLAUDE.md" "pinned to the source")
        ;; A turn's pid record whose process has ended: a fixed pid such as 123 is whatever the host
        ;; runs under it, and export rightly refuses a home a live process runs out of.
        (put-file! h "core" "turns" "t" "pid" (str (ended-pid)))
        (put-file! h "desk" "desk.edn" "{:person :elsewhere}")
        (put-file! h "secrets" "nido-notion" "tok")
        ;; an ssh key as OpenSSH writes it, one kept without its last newline, and a config whose
        ;; first line is indented: each is what it is, byte for byte
        (key-pair! (str parent "/k"))
        (put-file! h "secrets" "nido-ssh-key" (slurp (str parent "/k")))
        (put-file! h "secrets" "nido-ssh-config" "  Host devbox\n  User p\n\n")
        (put-file! h "run-checkouts" "w" ".git" "gitdir: /elsewhere")
        (put-file! h "run-checkouts" "w" "f" "checked out")
        ;; history: an Attempt that ended long ago keeps its logs on the host, one that ended lately
        ;; is carried whole; a run's logs stay, its records go
        (put-file! h "launch" "jobs" "old" "attempt-1" "out" "old output")
        (put-file! h "launch" "jobs" "old" "attempt-1" "err" "old errors")
        (put-file! h "launch" "jobs" "old" "attempt-1" "exit" "0")
        (fs/set-last-modified-time (fs/path h "launch" "jobs" "old" "attempt-1" "exit")
                                   (java.time.Instant/parse "2026-01-01T00:00:00Z"))
        (put-file! h "launch" "jobs" "new" "attempt-1" "out" "new output")
        (put-file! h "launch" "jobs" "new" "attempt-1" "exit" "0")
        (put-file! h "launch" "jobs" "new" "attempt-1" "lock" "")
        (put-file! h "runs" "r1" "round-1.log" "a run's log")
        (put-file! h "snapshots" "core.db.bak" "old store")
        ;; what a queued landing holds and which landings were recorded are carried; its judge's
        ;; directory, the host's upgrade and settle runs, and what a core folds again are not
        (put-file! h "landings" "prepared" "ws-1__u1.tip.edn" (pr-str {:job "j" :tip "abc" :asked 1}))
        (put-file! h "landings" "prepared" "ws-1__u1.pushed.edn" (pr-str {:pushing "abc" :flaky ["t"]}))
        (put-file! h "landings" "recorded" "ws-1__abc" "")
        (put-file! h "landings" "judged" "u" "prompt.md" "asked")
        (put-file! h "core" "landing-upgrades" "abc" "pid" (str (ended-pid)))
        (put-file! h "core" "landing-upgrades" "abc" "log" "a host's upgrade")
        (put-file! h "core" "landing-settles" "abc" "log" "a host's settle")
        (put-file! h "core" "readings" "groups-1.db" "derived")
        (put-file! h "core" "readings-next" "groups-2.db" "made for a release that never ran")
        (put-file! h "core" "readings-next" "prepared.edn" "{}")
        (put-file! h "core" "landing-prepares" "1-abc.edn" "{}")
        (put-file! h "core" "derivation.edn" "{}")
        (put-file! h "chat-runtimes.edn" "{}")
        ;; the way back from a session's last rebase, named by the worktree's path there
        (put-file! h "rebases" "nido" (rebase-name (str src-u "/Code/nido-worktrees/s1")) (pr-str {:before "arc"}))
        (fs/create-dirs (fs/path dst-u "Code" "nido-worktrees" "s1"))
        ;; a :lite session's worktree: a link to the checkout, copied as it was
        (fs/create-sym-link (fs/path dst-u "Code" "nido-worktrees" "lite") src-dir)
        ;; a worktree's own link, which its repository may track
        (put-file! (fs/path dst-u "Code" "nido-worktrees" "s1") ".git" "gitdir: /elsewhere")
        (fs/create-sym-link (fs/path dst-u "Code" "nido-worktrees" "s1" "kin") src-dir)
        ;; an hour the hour tier holds (from 0), and the one after it that it does not yet
        (put-file! h "metrology" "1h" "0.tsv" "0\tu\tunit/pids\t1\t1\t1\t1\t1\t0\t\t1\t0\n")
        (put-file! h "metrology" "1m" "0.tsv" "3540000\tu\tunit/pids\t1\t1\t1\t1\t1\t0\t\t1\t0\n")
        (put-file! h "metrology" "1m" "3600000.tsv" "3600000\tu\tunit/pids\t1\t1\t1\t1\t1\t0\t\t1\t3600000\n")
        (put-file! h "metrology" "raw" "3300000.tsv" "3500000\tu\tunit/pids\t1\t0\t\n")
        (put-file! h "metrology" "raw" "3600000.tsv" (str "3700000\t" src-dir "\tdir/bytes\t1\t0\t\n"))
        (put-file! h "metrology" "fast" "0.edn" "{:at 1 :covered #{}}")
        (put-file! h "metrology" "fast" "86400000.edn" "{:at 86400001 :covered #{}}")
        (put-file! h "metrology" "events" "0.tsv" "1\tu\tappeared\n")
        (put-file! h "metrology" "agents-unread.edn" "{:paths #{}}")
        (put-file! h "state" "sessions.edn" (pr-str {(str src-u "/Code/nido-worktrees/s1")
                                                     {:project-name "nido" :session-name "s1" :instance-id "nido--s1"
                                                      :project-dir (str src-u "/Code/nido-worktrees/s1")
                                                      :created-at "2026-12-01T00:00:00Z"}
                                                     (str src-u "/Code/nido-worktrees/lite")
                                                     {:project-name "nido" :session-name "lite" :instance-id "nido--lite"
                                                      :project-dir (str src-u "/Code/nido-worktrees/lite")
                                                      :created-at "2026-12-01T00:00:00Z"}
                                                     (str src-u "/Code/q/.worktrees/feat/lite")
                                                     {:project-name "q" :session-name "feat/lite" :instance-id "q--feat-lite"
                                                      :project-dir (str src-u "/Code/q/.worktrees/feat/lite")
                                                      :created-at "2026-12-01T00:00:00Z"}}))
        (with-redefs [clutch/current           (constantly [:clutch mother])
                      clutch/machine-dir       (constantly src-m)
                      nc/services-running      (constantly [])
                      nc/running-sessions      (constantly [])
                      secrets/read-secret      {"nido-notion" "tok"}
                      nc/exit!                 (fn [c] (throw (ex-info "exited" {:code c})))]
          (let [said (with-out-str (nc/export-cmd ":to" out))]
            (is (str/includes? said "clutch x is not carried into the runtime") "one listed with no home is named")
            (is (str/includes? said "export · 3 file(s) of measurements finer than an hour (0.0 GiB) stay in"))
            (is (not (str/includes? said "clutch brian")))))
        (testing "export writes no copy of the home: the import streams it from where it lies"
          (is (not (fs/exists? (fs/path out "home"))))
          (is (= h (:from-home (edn-at out "manifest.edn"))))
          (is (< (count (str/split-lines (slurp (str (fs/path out "home-filter.txt"))))) 40)
              "pid, lock and socket files by pattern, not one line each"))
        (stream-home! out (str parent "/runtime-machine/.imports/mothership/home"))
        (testing "export leaves the machine-local behind and the clutch as it was"
          (let [st (str parent "/runtime-machine/.imports/mothership/home")]
            (is (fs/exists? (fs/path st "runs" "r1" "report.json")))
            (doseq [gone [["sessions"] ["core" "turns" "t" "pid"] ["desk"] ["secrets"] ["run-checkouts" "w"]]]
              (is (not (fs/exists? (apply fs/path st gone))) (str gone)))
            (doseq [gone [["landings" "judged"] ["core" "landing-upgrades"] ["core" "landing-settles"]
                          ["core" "readings"] ["core" "readings-next"] ["core" "landing-prepares"] ["core" "derivation.edn"] ["chat-runtimes.edn"]]]
              (is (not (fs/exists? (apply fs/path st gone))) (str gone)))
            (doseq [kept [["landings" "prepared" "ws-1__u1.tip.edn"] ["landings" "prepared" "ws-1__u1.pushed.edn"]
                          ["landings" "recorded" "ws-1__abc"]]]
              (is (fs/exists? (apply fs/path st kept)) (str kept)))
            (testing "the history stays on the host; an Attempt's record and a recent one's logs go"
              (doseq [left [["launch" "jobs" "old" "attempt-1" "out"] ["launch" "jobs" "old" "attempt-1" "err"]
                            ["runs" "r1" "round-1.log"] ["snapshots"] ["launch" "jobs" "new" "attempt-1" "lock"]]]
                (is (not (fs/exists? (apply fs/path st left))) (str left)))
              (doseq [carried [["launch" "jobs" "old" "attempt-1" "exit"] ["launch" "jobs" "new" "attempt-1" "out"]]]
                (is (fs/exists? (apply fs/path st carried)) (str carried))))
            (is (not (fs/exists? (fs/path st "state"))) "the home's state/ is not")
            (is (= #{"1h/0.tsv" "1m/3600000.tsv" "raw/3600000.tsv" "fast/86400000.edn" "events/0.tsv" "agents-unread.edn"}
                   (set (for [f (fs/glob (fs/path st "metrology") "**") :when (fs/regular-file? f)]
                          (str (fs/relativize (fs/path st "metrology") f)))))
                "of the measurements, the hourly ones and what they do not hold yet")
            (is (= 9 (count (filter fs/regular-file? (fs/glob (fs/path h "metrology") "**")))) "none is deleted")
            (is (= 3 (get-in (edn-at out "manifest.edn") [:measurements-left :files])))
            (is (= (nc/copy-bytes h (nc/stream-filter (nc/export-exclusions h)))
                   (- (:home-bytes (edn-at out "manifest.edn"))
                      (reduce + (map #(fs/size (fs/path h %)) (nc/carried-logs h (- (System/currentTimeMillis) 86400000))))))
                "the preflight's count is the export's"))
          (is (= "tok" (slurp (str (fs/path out "secrets" "nido-notion")))))
          (is (= (slurp (str parent "/k")) (slurp (str (fs/path out "secrets" "nido-ssh-key")))) "byte for byte")
          (is (fs/exists? (fs/path out "sessions.edn")) "the sessions registry is carried beside the home")
          (is (fs/exists? (fs/path h "sessions" "nido" "s1" "CLAUDE.md")) "the source home is untouched")
          (is (= {:directory src-dir :worktrees (str src-u "/Code/nido-worktrees")}
                 (get-in (edn-at out "manifest.edn") [:projects "nido"]))))
        (with-redefs [nc/machine            (constantly dst-m)
                      clutch/current        (constantly [:legacy dst-m])
                      nc/run-child!         (fn [c form in] (swap! children conj [(:name c) form in]) "")
                      nc/exit!              (fn [c] (throw (ex-info "exited" {:code c})))
                      nc/tracked            (let [ask @#'nc/tracked] (fn [wc f] (reset! registry (launch/*projects*)) (ask wc f)))
                      clutch/machine-dir    (constantly dst-m)]
          (let [said (with-out-str
                       (with-redefs [nc/rebased-dir (fn [_ d] (str/replace d src-u dst-u))]
                         (nc/import-cmd ":from" out ":claim" "c1" ":home" (str parent "/runtime-machine/.imports/mothership/home")
                                        ":remote-host" "devbox")))]
            (is (str/includes? said "bb nido:runtime:up :clutch mothership") "import names the containers that serve the clutch")
            (is (= dst-dir (get-in @registry ["nido" :directory])) "a working copy is asked beside the registry that came with the home, relocated")
            (is (re-find #"1 link\(s\) inside \S+/Code/nido-worktrees/s1 left as they are, .*: kin" said))))
        (let [home (str dst-m "/homes/mothership")
              ws   (edn-at home "projects" "nido" "ws.edn")]
          (is (= {"nido" {:directory dst-dir :landing :push-main} "q" {:directory (str dst-u "/Code/q")}} (edn-at home "projects.edn")))
          (is (= (str dst-u "/Code/nido-worktrees/s1") (:worktree ws)))
          (is (= (str home "/runs/r1/log") (:log ws)))
          (is (= {:before "arc"} (edn-at home "rebases" "nido" (rebase-name (str (fs/canonicalize (:worktree ws))))))
              "a session's way back from its last rebase is found under its worktree's path here")
          (is (= (str home "/runs/r0") (:legacy ws)) "a legacy path, as the source's rehomer read it")
          (is (= (str (:home brian) "/x") (:other ws)) "another clutch's path is kept as written")
          (is (str/includes? (slurp (str (fs/path home "runs" "r1" "report.json"))) dst-dir))
          (is (str/includes? (slurp (str (fs/path home "metrology" "raw" "3600000.tsv"))) src-dir)
              "a measured series keeps the names it was measured under: never read whole to be relocated")
          (is (= (str "binary " src-dir) (slurp (str (fs/path home "core" "images" "ab")))) "an image store is never rewritten")
          (let [reg (edn-at dst-m "clutches.edn")]
            (is (= "mothership" (:mothership reg)))
            (is (= [{:host "devbox" :machine src-m}] (:remotes reg))))
          (let [creds (edn/read-string (nth (first @children) 2))]
            (is (= {"nido-notion" "tok" "nido-ssh-config" "  Host devbox\n  User p\n\n"} (dissoc creds "nido-ssh-key")))
            (is (= (public-of (slurp (str parent "/k"))) (public-of (get creds "nido-ssh-key")))
                "OpenSSH reads the key that arrived"))
          (is (= ["store-secrets-child!" "cutover-child!"]
                 (mapv #(re-find #"store-secrets-child!|cutover-child!" (second %)) @children))
              "its credentials are stored first, then what it carried settled and intake halted — nothing of it has started")
          (is (not (fs/exists? (fs/path out "secrets"))) "the exported credentials are gone once stored")
          (is (not (fs/exists? (fs/path parent "runtime-machine" ".imports" "mothership"))) "the staging directory is gone")
          (testing "the old machine's sessions are casualties of the move, their worktrees relocated"
            (let [[f & more] (fs/glob (fs/path home "casualties") "cutover-*.edn")
                  rec (edn/read-string (slurp (str f)))]
              (is (nil? more))
              (fs/delete-tree src-u {:force true})   ; the source is another machine's
              (is (= ["nido--lite" "nido--s1" "q--feat-lite"]
                     (with-redefs [core/nido-home (constantly home)]
                       (sort (map :instance-id (:casualties ((requiring-resolve 'nido.session.casualties/unsettled)))))))
                  "revive offers each, the :lite ones too, their links leading to the checkout here, one inside it as well")
              (is (= [{:instance-id "nido--s1"
                       :entry {:project-name "nido" :session-name "s1" :instance-id "nido--s1"
                               :project-dir (str dst-u "/Code/nido-worktrees/s1")
                               :created-at "2026-12-01T00:00:00Z"}}]
                     (filterv #(= "nido--s1" (:instance-id %)) (:casualties rec))))
              (is (str/starts-with? (get-in rec [:boot :id]) "cutover-"))
              (is (= (get-in rec [:boot :began-at]) (:exported-at (edn-at out "manifest.edn")))))))))))

(deftest a-clutch-listed-with-no-home-holds-no-band-of-the-runtimes
  ;; round 13, 14: the Mac's registry lists `x` at brian's band, a leftover with no home
  (with-parent
    (fn [parent]
      (let [mac (str parent "/mac/.nido") rt (str parent "/machine")]
        (fs/create-dirs (fs/path mac "homes" "mothership"))
        (spit (str mac "/clutches.edn")
              (pr-str {:mothership "mothership" :sources {}
                       :clutches [{:name "mothership" :band [8800 12799]} {:name "x" :band [12800 16799]}]}))
        (let [lines (with-redefs [clutch/machine-dir (constantly mac)] (vec (#'nc/homeless-lines (clutch/clutches))))]
          (is (= 1 (count lines)))
          (is (str/includes? (first lines) "[12800 16799]")))
        ;; the import registers the one clutch it carries, in the runtime's own registry
        (clutch/register! {:name "mothership" :band [8800 12799]} rt)
        (is (= ["mothership"] (map :name (#'clutch/clutches-in rt))))
        (is (nil? (clutch/check-registration! {:name "brian" :band [12800 16799]} rt)))))))

(deftest an-export-of-a-host-home-in-the-runtime-waits-for-the-host-s-retire
  (let [h (str (fs/create-temp-dir))]
    (try
      (with-redefs [nc/runtime? (constantly true)]
        (is (re-find #"retire-host" (str (nc/host-export-refusal h))) "a host's home, nothing retired: refused")
        (spit (str (fs/path h "retired-host.edn")) "{}")
        (is (nil? (nc/host-export-refusal h)) "retired on its host: admitted"))
      (with-redefs [nc/runtime? (constantly false)]
        (fs/delete (fs/path h "retired-host.edn"))
        (is (nil? (nc/host-export-refusal h)) "on a host, the export's own checks see its processes"))
      (finally (fs/delete-tree h)))))

(deftest a-transcript-directory-follows-the-directory-its-session-ran-in
  (let [moves {"/Users/y/Code/nido" "/nido/code/nido"
               "/Users/y/Code/nido-worktrees" "/nido/code/nido-worktrees"
               "/Users/y/.nido/homes/mothership" "/nido/machine/homes/mothership"}]
    (is (= "-nido-code-nido-worktrees-s1" (nc/transcript-dir-name moves "-Users-y-Code-nido-worktrees-s1"))
        "the longest move wins")
    (is (= "-nido-code-nido" (nc/transcript-dir-name moves "-Users-y-Code-nido")))
    (is (= "-Users-y-Code-nidox" (nc/transcript-dir-name moves "-Users-y-Code-nidox"))
        "a name that merely begins with a move's is not that move's")
    (is (= "-nido-machine-homes-mothership-sessions-nido-x"
           (nc/transcript-dir-name moves "-Users-y--nido-homes-mothership-sessions-nido-x"))))
  (testing "renamed on the claude volume, merged into a directory already there"
    (let [d (str (fs/create-temp-dir))]
      (try
        (put-file! d "-Users-y-Code-nido" "a.jsonl" "a")
        (put-file! d "-nido-code-nido" "b.jsonl" "b")
        (put-file! d "-Elsewhere" "c.jsonl" "c")
        (is (= {:moved 1 :set-aside 0} (#'nc/relocate-transcripts! d {"/Users/y/Code/nido" "/nido/code/nido"})))
        (is (= #{"-nido-code-nido" "-Elsewhere"} (set (map (comp str fs/file-name) (fs/list-dir d)))))
        (is (= #{"a.jsonl" "b.jsonl"} (set (map (comp str fs/file-name) (fs/list-dir (fs/path d "-nido-code-nido"))))))
        (finally (fs/delete-tree d))))))

(deftest a-later-try-keeps-the-transcript-written-last-and-sets-the-other-aside
  ;; r9 cutover I1: the first try's copy and the host's, which went on after the way back, share a name
  (let [u   (str (fs/create-temp-dir))
        d   (str (fs/path u ".claude" "projects"))
        old "-Users-y-Code-nido"
        new "-nido-code-nido"
        put (fn [dir f s ms]
              (put-file! d dir f s)
              (fs/set-last-modified-time (fs/path d dir f) (java.nio.file.attribute.FileTime/fromMillis ms)))
        at  (fn [& ps] (slurp (str (apply fs/path u ".claude" ps))))
        names (fn [p] (set (map (comp str fs/file-name) (fs/list-dir (apply fs/path u ".claude" p)))))
        moves {"/Users/y/Code/nido" "/nido/code/nido"}]
    (try
      (put new "x.jsonl" "first try" 1000)
      (put old "x.jsonl" "first try / host ran on" 2000)
      (put new "y.jsonl" "first try / runtime ran on" 3000)
      (put old "y.jsonl" "first try" 1000)
      (put new "same.jsonl" "same" 1000)
      (put old "same.jsonl" "same" 1000)
      (put new "x/subagents/agent-1.jsonl" "one" 1000)
      (put old "x/subagents/agent-1.jsonl" "one, longer" 1000)
      (put old "x/subagents/agent-2.jsonl" "two" 1000)
      (is (= {:moved 1 :set-aside 3} (#'nc/relocate-transcripts! d moves)))
      (is (= #{new} (names ["projects"])) "nothing else under projects/, where conversations are looked for")
      (is (= "first try / host ran on" (at "projects" new "x.jsonl")) "the host's went on: revive resumes that")
      (is (= "first try / runtime ran on" (at "projects" new "y.jsonl")) "the runtime's went on: kept")
      (is (= "one, longer" (at "projects" new "x" "subagents" "agent-1.jsonl")) "modified at one instant: the longer")
      (is (= "two" (at "projects" new "x" "subagents" "agent-2.jsonl")))
      (is (= #{"x.jsonl" "y.jsonl" "same.jsonl" "x"} (names ["projects" new])))
      (is (= "first try" (at "projects-set-aside" new "x.jsonl")) "the other is kept, never deleted")
      (is (= "first try" (at "projects-set-aside" new "y.jsonl")))
      (is (= "one" (at "projects-set-aside" new "x" "subagents" "agent-1.jsonl")))
      (is (= #{"x.jsonl" "y.jsonl" "x"} (names ["projects-set-aside" new])) "a byte-identical copy is no clash")
      (testing "a third try sets aside beside what the second did"
        (put old "x.jsonl" "a third" 9000)
        (is (= {:moved 1 :set-aside 1} (#'nc/relocate-transcripts! d moves)))
        (is (= "a third" (at "projects" new "x.jsonl")))
        (is (= "first try" (at "projects-set-aside" new "x.jsonl")))
        (is (= "first try / host ran on" (at "projects-set-aside" new "x.jsonl.2"))))
      (testing "neither revive's fleet nor Spend reads one set aside"
        (is (= #{"x" "y" "same"} (set (keys (#'nido.metrology.sample/claude-conversations d))))
            "every conversation Spend counts is one under projects/")
        (is (= #{(str (fs/path d new "x.jsonl"))}
               (set (map str (get-in (#'nido.metrology.sample/claude-conversations d) ["x" :main]))))))
      (testing "nor are they rewritten with the agent files"
        (spit (str (fs/path u ".claude" "projects-set-aside" new "x.jsonl")) "in /Users/y/Code/nido")
        (#'nc/relocate-agent-files! u moves)
        (is (= "in /Users/y/Code/nido" (at "projects-set-aside" new "x.jsonl"))))
      (finally (fs/delete-tree u)))))

(deftest an-export-refuses-a-credential-that-is-a-link-before-it-writes-anything
  ;; [secrets-one-door] [credentials-per-clutch]: what it leads to may be another clutch's
  (with-parent
    (fn [parent]
      (let [m   (str parent "/.nido")
            c   (clutch/register! {:name "mothership" :band [8800 12799]} m)
            dir (fs/path (:home c) "secrets")
            out (str parent "/out")
            run (fn []
                  (let [code (atom nil)
                        text (with-out-str
                               (with-redefs [clutch/current      (constantly [:clutch c])
                                             clutch/machine-dir  (constantly m)
                                             nc/services-running (constantly [])
                                             nc/running-sessions (constantly [])
                                             secrets/read-secret (constantly nil)
                                             nc/exit!            #(reset! code %)]
                                 (nc/export-cmd ":to" out)))]
                    [@code text]))
            refused (fn [link what]
                      (let [[code text] (run)]
                        (is (= 1 code) text)
                        (is (str/includes? text (str link " is a link")) text)
                        (is (str/includes? text (str "put the " what " itself there")) text)
                        (is (not (fs/exists? out)) "nothing is written")))]
        (put-file! (:home c) "projects.edn" "{}")
        (put-file! parent "other" "secrets" "nido-notion" "another's")
        (fs/create-sym-link dir (fs/path parent "other" "secrets"))
        (refused dir "directory")
        (fs/delete dir)
        (put-file! dir "nido-slack" "own")
        (doseq [to ["other/secrets/nido-notion" "nowhere"]]
          (fs/create-sym-link (fs/path dir "nido-notion") (fs/path parent to))
          (refused (fs/path dir "nido-notion") "file")
          (fs/delete (fs/path dir "nido-notion")))
        (let [[code text] (run)]
          (is (nil? code) text)
          (is (= ["nido-slack"] (map #(str (fs/file-name %)) (fs/list-dir (fs/path out "secrets"))))))))))

(deftest an-export-ends-ok-only-where-no-service-ran-while-it-was-made
  (with-parent
    (fn [parent]
      (let [m   (str parent "/.nido")
            c   (clutch/register! {:name "mothership" :band [8800 12799]} m)
            ;; `running`: what each look at the services finds; `during`: what happens meanwhile
            run (fn [out {:keys [running during naming]}]
                  (let [checks (atom running) code (atom nil)
                        text (with-out-str
                               (with-redefs [clutch/current      (constantly [:clutch c])
                                             clutch/machine-dir  (constantly m)
                                             nc/services-running (fn [] (let [r (first @checks)] (swap! checks rest) (or r [])))
                                             nc/running-sessions (constantly [])
                                             nc/carried-logs     (fn [& _] (when during (during)) [])
                                             nc/hostname         (fn [] (when naming (naming)) "h")
                                             secrets/read-secret (constantly nil)
                                             nc/exit!            #(reset! code %)]
                                 (nc/export-cmd ":to" out)))]
                    {:text text :code @code :manifest? (fs/exists? (fs/path out "manifest.edn"))}))]
        (put-file! (:home c) "projects.edn" "{}")
        (testing "none ran"
          (let [{:keys [text code manifest?]} (run (str parent "/ok") {})]
            (is (nil? code))
            (is (str/includes? text "export ok"))
            (is manifest?)))
        (testing "one that started meanwhile fails it, and leaves no export an import takes"
          (let [{:keys [text code manifest?]} (run (str parent "/b") {:running [[] [:core]]})]
            (is (= 1 code))
            (is (str/includes? text "ran while it was exported: core "))
            (is (not (str/includes? text "export ok")))
            (is (not manifest?))))
        (testing "one that ran and stopped again meanwhile fails it, named by what it wrote"
          (doseq [[role file] [["core" ["core" "control.db"]] ["intake" ["coordinator" "status.edn"]]
                               ["dashboard" ["core" "dashboard.log"]]]]
            (let [{:keys [text code manifest?]}
                  (run (str parent "/ran-" role) {:during #(apply put-file! (:home c) (conj file (str "written by " role)))})]
              (is (= 1 code))
              (is (str/includes? text (str "ran while it was exported: " role " ")))
              (is (not manifest?)))))
        (testing "one that ran while the manifest itself was made too"
          (let [{:keys [text code manifest?]} (run (str parent "/late") {:naming #(put-file! (:home c) "core" "control.db" "late")})]
            (is (= 1 code))
            (is (str/includes? text "ran while it was exported: core "))
            (is (not manifest?))))))))

(deftest an-import-runtime-import-did-not-start-is-refused-before-anything-is-changed
  ;; [one-writer-across-cutover]: that verb's claim and its reading of the old home are the protection
  (with-parent
    (fn [parent]
      (let [m (str parent "/machine") out (str parent "/export")]
        (fs/create-dirs m)
        (put-file! out "manifest.edn" (pr-str {:clutch "b" :band [8800 8899] :projects {} :source {}}))
        (put-file! out "home" "projects.edn" "{}")
        (with-redefs [nc/machine (constantly m) clutch/machine-dir (constantly m) clutch/current (constantly [:legacy m])
                      nc/run-child! (fn [_ _ _] "")
                      nc/exit! (fn [c] (throw (ex-info "exited" {:code c})))]
          (doseq [args [[] [":claim" ""] [":check" "true"]]
                  :let [said (with-out-str (try (apply nc/import-cmd ":from" out args) (catch Exception _ nil)))]]
            (is (re-find #"import REFUSED · this is a step of bb nido:runtime:import" said) (pr-str args))
            (is (= [] (map str (fs/list-dir m))))
            (is (fs/exists? (fs/path out "home" "projects.edn")))))))))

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
                       (with-out-str (try (nc/import-cmd ":from" out ":claim" "c1") (catch Exception _ nil))))))))))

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

(deftest a-clutch-on-its-murmur-log-is-exported-and-imported-and-keeps-its-remote-mothership
  (with-parent
    (fn [parent]
      (let [src-m  (str parent "/devbox/.nido")
            remote {:host "mac" :home "/nido/machine/homes/mothership"}
            _      (fs/create-dirs src-m)
            _      (spit (str src-m "/clutches.edn")
                         (pr-str {:mothership remote :clutches [{:name "brian" :band [12800 16799]}]}))
            brian  (first (#'clutch/clutches-in src-m))
            h      (:home brian)
            src-dir (str parent "/devbox/Code/brian")
            dst-m  (str parent "/runtime/machine")
            dst-dir (str (fs/create-dirs (fs/path parent "runtime" "code" "brian")))
            out    (str parent "/export")
            relocated (atom nil)]
        (fs/create-dirs src-dir)
        (put-file! h "projects.edn" (pr-str {"brian" {:directory src-dir}}))
        (put-file! h "core" "murmur.db" "log")
        (put-file! h "core" "core.db" "migrated from")
        (put-file! h "core" "migrate.edn" "{:finished? true}")
        (put-file! h "core" "releases" "abc" "bb.edn" "{}")
        (put-file! h "state" "brian--s1" "pg-data" "PG_VERSION" "17")
        (put-file! h "templates" "brian" "pg-data" "PG_VERSION" "17")
        (with-redefs [clutch/current      (constantly [:clutch brian])
                      clutch/mothership   (constantly [:remote remote])
                      nc/services-running (constantly [])
                      nc/running-sessions (constantly [])
                      secrets/read-secret (constantly nil)
                      nc/exit!            (fn [c] (throw (ex-info "exited" {:code c})))]
          (is (str/includes? (with-out-str (nc/export-cmd ":to" out)) "export ok")
              "a clutch whose core runs on its log is exported, not refused"))
        (stream-home! out (str parent "/st/.imports/brian/home"))
        (testing "the log goes, the store it was migrated from and what the runtime retired stay behind"
          (is (fs/exists? (fs/path parent "st/.imports/brian/home" "core" "murmur.db")))
          (is (fs/exists? (fs/path parent "st/.imports/brian/home" "core" "migrate.edn")))
          (doseq [gone [["core" "core.db"] ["core" "releases"] ["state"] ["templates"]]]
            (is (not (fs/exists? (apply fs/path parent "st/.imports/brian/home" gone))) (str gone)))
          (is (= remote (:remote-mothership (edn-at out "manifest.edn")))))
        (with-redefs [nc/machine          (constantly dst-m)
                      clutch/current      (constantly [:legacy dst-m])
                      clutch/machine-dir  (constantly dst-m)
                      nc/run-child!       (fn [_ _ _] "")
                      nc/relocate-log!    (fn [home moves] (reset! relocated [home moves]) {})
                      nc/exit!            (fn [c] (throw (ex-info "exited" {:code c})))]
          ;; nido's runtime made the home ready and empty before the import moves it in
          (fs/create-dirs (fs/path dst-m "homes" "brian"))
          (is (str/includes? (with-out-str (nc/import-cmd ":from" out ":claim" "c1" ":home" (str parent "/st/.imports/brian/home")
                                                          ":projects" (pr-str {"brian" dst-dir})))
                             "import ok")))
        (let [home (str dst-m "/homes/brian")
              reg  (edn-at dst-m "clutches.edn")]
          (is (fs/exists? (fs/path home "core" "murmur.db")) "the home is moved into the empty one")
          (is (= home (first @relocated)) "the log's rows are relocated")
          (is (= dst-dir (get (second @relocated) src-dir)))
          (is (= remote (:mothership reg)) "the first clutch imported keeps phoning its remote mothership")
          (is (not (:mothership? (first (#'clutch/clutches-in dst-m))))))))))

(deftest an-import-phones-the-mothership-it-is-told-or-is-refused-before-anything-moves
  (let [asked {:host "mac" :home "/nido/machine/homes/mothership"}
        other {:host "elsewhere" :home "/h/mothership"}
        ;; the import of a clutch exported beside a mothership of its own machine, unless `man` says more
        run   (fn [man registry & args]
                (with-parent
                  (fn [parent]
                    (let [m (str (fs/create-dirs (fs/path parent "machine"))) out (str parent "/export")]
                      (put-file! out "manifest.edn" (pr-str (merge {:clutch "b" :band [12800 16799] :mothership? false
                                                                    :projects {} :source {:user-home "/u" :machine "/u/m" :home "/u/m/homes/b"}} man)))
                      (put-file! out "home" "projects.edn" "{}")
                      (when registry (put-file! m "clutches.edn" (pr-str registry)))
                      (with-redefs [nc/machine (constantly m) clutch/machine-dir (constantly m) clutch/current (constantly [:legacy m])
                                    nc/run-child! (fn [_ _ _] "")
                                    nc/exit! (fn [c] (throw (ex-info "exited" {:code c})))]
                        (let [said (with-out-str (try (apply nc/import-cmd ":from" out ":claim" "c1" args)
                                                      (catch clojure.lang.ExceptionInfo e (when-not (:code (ex-data e)) (throw e)))))]
                          {:said said :moved? (not (fs/exists? (fs/path out "home" "projects.edn")))
                           :mothership (when (fs/exists? (fs/path m "clutches.edn")) (:mothership (edn-at m "clutches.edn")))}))))))
        here  {:mothership "m" :clutches [{:name "m" :band [8800 12799]}]}
        there {:mothership asked :clutches [{:name "m" :band [8800 12799]}]}]
    (testing "told one, whether or not its export names one, it is the one phoned"
      (doseq [[man registry] [[{} nil] [{:remote-mothership other} nil] [{} there]]]
        (let [r (run man registry ":mothership" (pr-str asked))]
          (is (str/includes? (:said r) "import ok") (:said r))
          (is (= asked (:mothership r))))))
    (testing "one that cannot be is refused, by the check too, and nothing is moved"
      (doseq [[why man registry to] [[#"already has a mothership" {} here asked]
                                     [#"already has a mothership" {} there other]
                                     [#"was the mothership where it came from" {:mothership? true} nil asked]
                                     [#":mothership is \{:host" {} nil {:host "mac"}]
                                     [#":mothership is \{:host" {} nil {:host "mac" :home "homes/m"}]]
              check [[] [":check" "true"]]]
        (let [r (apply run man registry ":mothership" (pr-str to) check)]
          (is (re-find why (:said r)) (:said r))
          (is (str/includes? (:said r) "import REFUSED"))
          (is (not (:moved? r)))
          (is (= (:mothership registry) (:mothership r))))))
    (testing "told none, it becomes the machine's by coming first, and the check says so while it can be stopped"
      (let [note #"b was no mothership where it came from and becomes this machine's"]
        (is (re-find note (:said (run {} nil ":check" "true"))))
        (is (= "b" (:mothership (run {} nil))))
        (doseq [[man registry] [[{:mothership? true} nil] [{:remote-mothership other} nil] [{} here]]]
          (is (not (re-find note (:said (run man registry ":check" "true"))))))))))

(deftest an-import-relocates-the-core-s-store-through-the-release-which-holds-its-lock
  ;; [one-process-writes-the-store]
  (let [ran (atom nil)]
    (with-redefs [nido.platform.launch/sh! (fn [_ & argv] (reset! ran argv) {:exit 0 :out "{\"murmur.db\" {\"murmur_change\" 2}}\n"})]
      (is (= {"murmur.db" {"murmur_change" 2}} (#'nc/relocate-log! "/h" {"/a" "/b"}))))
    (is (str/includes? (last @ran) "((clojure.core/resolve (quote nido.core.release/relocate-store!)) \"/h\" {\"/a\" \"/b\"})"))))

(deftest a-runtime-import-copies-a-checkout-where-the-import-looks-for-it
  (let [nm #'tasks.nido-clutch/code-volume-name
        man {:projects {"conversion-service" {:directory "/home/u/Code/document-service"}
                        "brian" {:directory "/home/u/Code/brian"}}}]
    (testing "a project named apart from its checkout goes under the checkout's name"
      (is (= "document-service" (nm man "conversion-service"))))
    (is (= "brian" (nm man "brian")))
    (testing "a project the export names no directory for goes under its own name"
      (is (= "lexicon" (nm man "lexicon"))))))

(deftest the-fukan-readings-log-moves-with-the-clutch-merged-day-by-day
  ;; machine-level, not the home's: an export carries it beside the home and an import merges it
  ;; into the machine directory it arrives on, a line never twice
  (let [root (str (fs/create-temp-dir {:prefix "nido-readings-"}))
        src  (fs/path root "src-machine") dst (fs/path root "dst-machine") out (fs/path root "export")]
    (try
      (fs/create-dirs (fs/path src "fukan-gate" "readings"))
      (spit (str (fs/path src "fukan-gate" "readings" "2026-12-18.edn")) "{:at 1}\n{:at 2}\n")
      (spit (str (fs/path src "fukan-gate" "readings" "2026-12-19.edn")) "{:at 3}\n")
      (fs/create-dirs (fs/path dst "fukan-gate" "readings"))
      (spit (str (fs/path dst "fukan-gate" "readings" "2026-12-19.edn")) "{:at 9}\n{:at 3}\n")
      (is (= 2 (#'tasks.nido-clutch/export-readings! (str src) (str out))))
      (is (= 2 (#'tasks.nido-clutch/import-readings! (str out) (str dst))))
      (is (= "{:at 1}\n{:at 2}\n" (slurp (str (fs/path dst "fukan-gate" "readings" "2026-12-18.edn")))))
      (is (= "{:at 9}\n{:at 3}\n" (slurp (str (fs/path dst "fukan-gate" "readings" "2026-12-19.edn"))))
          "a day both machines logged keeps each line once")
      (is (= 0 (#'tasks.nido-clutch/export-readings! (str (fs/path root "none")) (str (fs/path root "e2")))))
      (finally (fs/delete-tree root)))))

(deftest a-cutover-s-child-settles-every-carried-failure-and-starts-intake-halted
  (let [settled (atom nil) halted (atom nil)]
    (with-redefs [nido.session.failure/ids (constantly ["f-1" "f-2"])
                  sf/keep-settled!          (fn [ids] (reset! settled ids))
                  nido.coordinator.daemon.halt/halt! (fn [m] (reset! halted m))]
      (with-out-str (#'nc/cutover-child!)))
    (is (= #{"f-1" "f-2"} @settled) "a failure of the old machine owes no recovery here")
    (is (= :cutover (:reason @halted)) "nothing fires toward Notion, Slack or GitHub until the person resumes")))

(deftest the-runtime-s-declarations-replace-a-project-s-session-files-and-refuse-a-retired-kind
  (with-parent
    (fn [parent]
      (let [home (str parent "/home") decl (str parent "/cutover/brian")
            carried {"brian" [:postgresql] "babel" [:process]}]
        (put-file! home "projects.edn" (pr-str {"brian" {:directory "/nido/code/brian" :qa :browser :mcp-servers {:old {}}}
                                                "babel" {:directory "/nido/code/babel"}}))
        (put-file! home "projects" "brian" "session.edn" (pr-str {:services [{:type :postgresql}]}))
        (put-file! home "projects" "babel" "session.edn" (pr-str {:services [{:type :process}]}))
        (put-file! decl "brian" "session.edn" (pr-str {:services [{:name :pg :scope :project}]}))
        (put-file! decl "brian" "session.Dockerfile" "FROM x")
        (put-file! decl "fukan" "session.edn" "{}")
        (put-file! decl "projects-entries.edn" (pr-str {"brian" {:test-command {:project-command :ci} :mcp-servers {:new {}}}}))
        (is (= ["babel (:process)"]
               (re-seq #"babel \(:process\)" (nc/declarations-refusal carried decl ["brian" "babel"])))
            "a project the declarations leave on a retired kind is named; one they replace is not")
        (is (nil? (nc/declarations-refusal carried decl ["brian"])))
        (is (re-find #"brian \(:postgresql\)" (nc/declarations-refusal carried nil ["brian"]))
            "with no declarations, the carried session.edn is what is read")
        (is (= [["brian"] ["fukan"] ["brian"]] (#'nc/install-declarations! home decl)))
        (is (= {:services [{:name :pg :scope :project}]} (edn-at home "projects" "brian" "session.edn")))
        (is (= "FROM x" (slurp (str (fs/path home "projects" "brian" "session.Dockerfile")))))
        (is (= {:directory "/nido/code/brian" :qa :browser :test-command {:project-command :ci} :mcp-servers {:new {}}}
               (get (edn-at home "projects.edn") "brian"))
            "an entry's keys are merged over the carried entry, each given whole")))))

(deftest an-export-waits-out-a-retired-intake-s-heartbeat-and-never-one-written-after-the-retire
  (let [w nc/heartbeat-wait-ms fresh 120000]
    (is (= 0 (w nil 1000 5000)) "no heartbeat: nothing to wait for")
    (is (= 0 (w 1000 nil 5000)) "no retire recorded: refused by the export's own checks, never waited")
    (is (= (- (+ 1000 fresh 1000) 5000) (w 1000 2000 5000)) "written before the retire: waited out")
    (is (= 0 (w 1000 2000 (+ 1000 fresh 2000))) "stale already")
    (is (= 0 (w 9000 2000 10000)) "written after the retire: an intake still running, not waited for")))

(deftest an-attempt-s-logs-stay-on-the-host-only-when-it-ended-before-the-cutoff
  (is (nc/attempt-logs-left? 100 200))
  (is (not (nc/attempt-logs-left? 300 200)) "ended lately: carried, its outcome may still be read from them")
  (is (not (nc/attempt-logs-left? nil 200)) "wrote no exit: carried"))

(deftest a-home-streams-with-patterns-not-a-line-per-pid-file
  (let [f (nc/stream-filter ["sessions" "core/core.db" "launch/jobs/a/attempt-1/pid" "x/y.lock" "core/core.sock"])]
    (is (= ["/sessions" "/core/core.db"] (take 2 f)))
    (is (not-any? #{"/launch/jobs/a/attempt-1/pid" "/x/y.lock" "/core/core.sock"} f))
    (is (every? (set f) ["pid" "*.pid" "*.lock" "*.sock"]))
    (is (every? (set f) nc/history-patterns))))

(deftest a-home-a-service-ran-in-since-its-export-is-not-streamed
  ;; the container's own check, run here on this host's directories; where its stat is not GNU's, as
  ;; on a Mac, one that answers the check's format as GNU's does stands in for it
  (with-parent
    (fn [parent]
      (let [h      (str (fs/create-dirs (fs/path parent "home")))
            bin    (str (fs/create-dirs (fs/path parent "bin")))
            _      (when-not (zero? (:exit (babashka.process/sh "stat" "-c" "%n" "/")))
                     (put-file! bin "stat"
                                (str "#!/usr/bin/env python3\nimport os, sys\n"
                                     "if sys.argv[1:3] != ['-c', '%n %s %Y']: sys.exit('stand-in stat: ' + repr(sys.argv))\n"
                                     "for f in sys.argv[3:]:\n"
                                     "    if os.path.lexists(f):\n"
                                     "        s = os.lstat(f); print(f, s.st_size, s.st_mtime_ns // 10**9)\n"))
                     (fs/set-posix-file-permissions (fs/path bin "stat") "rwxr-xr-x"))
            script (-> (last (nc/home-in-argv {:clutch "b" :image "i" :user "1:1" :volumes {:machine "v"}} h parent 1))
                       (str/split #"rm -rf" 2) first
                       (str/replace "/nido/from-home" h) (str/replace "/nido/export" parent))
            check  #(:exit (babashka.process/sh {:extra-env {"PATH" (str bin ":" (System/getenv "PATH"))}}
                                                 "sh" "-c" (str script "true")))]
        (put-file! h "core" "murmur.db" "log")
        (put-file! h "coordinator" "status.edn" "{}")
        (spit (str (fs/path parent "home-traces.txt")) (apply str (map #(str % "\n") (#'nc/trace-lines h))))
        (is (seq (slurp (str (fs/path parent "home-traces.txt")))) "there is something to compare")
        (is (= 0 (check)) "as the export found it")
        (put-file! h "core" "murmur.db" "log, and more")
        (is (= 4 (check)) "the core wrote since")
        (put-file! h "core" "murmur.db" "log")
        (fs/set-last-modified-time (fs/path h "core" "murmur.db") (java.nio.file.attribute.FileTime/fromMillis 1000))
        (is (= 4 (check)) "written at another time, though as long")))))

(deftest the-runtime-s-import-streams-the-home-and-refuses-short-before-writing
  (let [argv (nc/home-in-argv {:clutch "brian" :image "nido:x" :user "501:20"
                               :volumes {:machine "nido-machine"}}
                              "/home/u/.nido/homes/brian" "/home/u/x" 1000)
        sh   (last argv)]
    (is (some #{"type=bind,src=/home/u/.nido/homes/brian,dst=/nido/from-home,readonly"} argv) "the old home, read-only")
    (is (some #{"type=bind,src=/home/u/x,dst=/nido/export,readonly"} argv))
    (is (= 2 (count (re-seq #"cmp -s - /nido/export/home-traces.txt" sh))) "a service that ran since the export is looked for")
    (is (< (str/index-of sh "home-traces.txt") (str/index-of sh "rsync") (str/last-index-of sh "rsync")
           (str/last-index-of sh "home-traces.txt"))
        "before the home is copied and once it is")
    (is (str/includes? sh "--exclude-from=/nido/export/home-filter.txt"))
    (is (str/includes? sh "--files-from=/nido/export/home-recent-logs.txt"))
    (is (< (str/index-of sh "exit 3") (str/index-of sh "rsync")) "the free-space refusal comes before anything is written")
    (is (< (str/index-of sh (str "rm -rf '" (nc/import-staging "brian") "'")) (str/index-of sh "df -Pk"))
        "a failed stream's leavings are removed before the free space is read, never counted as used")
    (is (str/includes? sh (nc/import-staging "brian")))))

(deftest a-cutover-s-history-is-exactly-the-old-home-s-log-trees-never-the-agent-directories
  (is (= {"jobs" "/Users/p/.nido/homes/m/launch/jobs" "runs" "/Users/p/.nido/homes/m/runs"}
         (nc/history-of {:from-home "/Users/p/.nido/homes/m"})))
  (is (= {"jobs" "/Users/p/.nido/homes/m/launch/jobs"}
         (nc/history-of {:from-home "/Users/p/.nido/homes/m" :history-trees ["jobs"]}))
      "only the trees the export found")
  (is (nil? (nc/history-of {:from-home "/h" :history-trees []})))
  (is (nil? (nc/history-of {})) "an export of an earlier release carries its home: no history"))

(deftest rsync-s-total-is-read-as-gnu-rsync-and-the-mac-s-openrsync-write-it
  (is (= 3000003 (nc/rsync-total-bytes "Number of files: 12\nTotal file size: 3,000,003 bytes\nTotal transferred file size: 3,000,003 bytes\n")) "GNU rsync")
  (is (= 3000003 (nc/rsync-total-bytes "Number of files: 12\nTotal file size: 3000003 B\nTotal transferred file size: 3000003 B\n")) "openrsync (macOS)")
  (is (nil? (nc/rsync-total-bytes "")))
  (is (nil? (nc/rsync-total-bytes nil))))

(deftest only-what-a-resume-and-the-person-s-setup-need-of-the-agent-directories-is-carried
  (let [sh (last (nc/agent-dirs-in-argv {:image "nido:x" :user "1:1" :volumes {:claude "nido-claude"}} :claude "/Users/p/.claude"))]
    (is (str/includes? sh "--exclude=/.credentials.json"))
    (is (str/includes? sh "--include='/projects/***'"))
    (is (str/includes? sh "--include='/CLAUDE.md'"))
    (is (str/includes? sh "'/Users/p/.claude/' /v/claude/ ") "the copy itself")
    (is (str/includes? sh "--exclude='/*'") "the rest — jobs, caches, history — stays on the host")
    (is (< (str/index-of sh "--include='/projects") (str/index-of sh "--exclude='/*'")) "includes before the catch-all")))

(deftest a-resumed-import-reads-the-home-the-machine-volume-holds-not-the-export
  ;; r8 cutover decision 6: after the way back takes the clutch out with `:volumes true`, an old
  ;; export still records its home as moved in; the import asks the machine volume, which holds none
  (let [argv (atom nil)
        held (fn [argv* _] (when (= "run" (second argv*)) (reset! argv argv*))
               {:exit 0 :out "{:exported-at \"2026-12-22T10:00:00Z\" :at \"x\"}\n"})
        gone (fn [a _] (if (= "run" (second a))
                         {:exit 1 :out "" :err "cat: /v/machine/homes/b/import-moved.edn: No such file or directory"}
                         {:exit 0 :out "[]"}))]
    (is (= "2026-12-22T10:00:00Z" (nc/volume-moved-at held "nido:r" "nido-machine" "b")))
    (is (some #{"type=volume,src=nido-machine,dst=/v/machine,readonly"} @argv) "the machine volume, read only")
    (is (= "/v/machine/homes/b/import-moved.edn" (last @argv)) "the clutch's own home's marker")
    (is (nil? (nc/volume-moved-at gone "nido:r" "nido-machine" "b")) "no home there: nothing to resume")
    (is (nil? (nc/volume-moved-at (fn [_ _] {:exit 1 :out "[]" :err "Error response from daemon: get nido-machine: no such volume"})
                                  "nido:r" "nido-machine" "b")) "no such volume")
    (testing "what could not be read says nothing of what the volume holds: it throws, never nil (r9 cutover N3)"
      (doseq [[why run] {"a marker that does not read" {:exit 0 :out "not edn {"}
                         "a container that did not start" {:exit 125 :out "" :err "docker: Error response from daemon: No such image: nido:r"}
                         "a daemon that is gone" {:exit 1 :out "" :err "failed to connect to the docker API at unix:///var/run/docker.sock: connect: no such file or directory"}
                         "one that timed out" {:timed-out true :message "timed out"}}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not read what machine volume nido-machine holds of b"
                              (nc/volume-moved-at (fn [a _] (if (= "run" (second a)) run {:exit 0 :out "[]"}))
                                                  "nido:r" "nido-machine" "b"))
            why))
      (is (thrown? clojure.lang.ExceptionInfo
                   (nc/volume-moved-at (fn [_ _] {:exit 1 :err "Cannot connect to the Docker daemon"}) "nido:r" "nido-machine" "b"))
          "a volume inspect that failed for another reason than its absence"))
    (let [calls (atom [])]
      (is (nil? (nc/volume-moved-at (fn [a _] (swap! calls conj a) {:exit 1 :out "" :err "no such volume"})
                                    "nido:r" "nido-machine" "b"))
          "a machine volume that is gone holds no home")
      (is (= [["docker" "volume" "inspect" "nido-machine"]] @calls) "and it is never mounted, which would make it again"))))

(deftest an-import-never-overwrites-a-clutch-another-export-moved-in
  (let [t "2026-12-22T10:00:00Z"]
    (is (= :fresh (nc/import-standing t false nil)))
    (is (= :resume (nc/import-standing t true t)))
    (is (= :resume (nc/import-standing t false t)) "the volume's word, whether or not the export could be marked")
    (is (= :stale (nc/import-standing t true nil)) "taken out by the way back: never resumed")
    (is (= :held (nc/import-standing t false "2026-12-20T10:00:00Z"))
        "a later try's fresh export, the first try's clutch still there")))

(deftest what-an-import-reads-of-the-manifest-an-export-writes
  ;; the writer and the readers are apart, on two machines and maybe two releases: a key one reads
  ;; and the other does not write is an import that silently goes without it
  (let [src     (slurp "src/tasks/nido_clutch.clj")
        read-of (fn [s] (into #{} (map (comp keyword second))
                              (concat (re-seq #"\(:([a-z][a-z?-]*) man\)" s) (re-seq #"\(get-in man \[:([a-z?-]+)" s))))
        written (->> (subs src (str/index-of src "(spit (str (fs/path to \"manifest.edn"))
                     (#(subs % 0 (str/index-of % "(println \"export ")))
                     (re-seq #"(?m)^\s*\{?:([a-z][a-z?-]*)\s")
                     (into #{} (map (comp keyword second))))
        reads   (into (read-of src) (read-of (slurp "src/tasks/nido_retire.clj")))]
    (is (< 10 (count reads)) "the readers are found")
    (is (contains? written :exported-at))
    (is (empty? (remove written reads)))))

(deftest a-runtime-import-ends-well-only-once-its-core-serves-and-only-with-repositories-it-can-read
  (with-parent
    (fn [parent]
      (let [man0 {:clutch "b" :exported-at "t" :band [8810 8899] :projects {"p" {:directory "/h/Code/p"}}}
            _    (put-file! parent "manifest.edn" (pr-str man0))
            run (fn [answer & {:keys [hold code more] :or {hold {:home? false :code? false :began nil} code "{p \"/h/Code/p\"}"}}]
                  (let [exited (atom []) calls (atom []) out (java.io.StringWriter.) err (java.io.StringWriter.)
                        id (str "sha256:" (apply str (repeat 64 "1")))]
                    (try
                      (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                                    nc/exit! (fn [c] (swap! exited conj c) (throw (ex-info "exited" {:exit c})))
                                    nc/volume-moved-at (constantly nil)
                                    nc/volumes-hold (constantly hold)
                                    nc/core-serves-ms 30
                                    nido.platform.runtime/pinned-settings (fn [_ _] {:image id :release "r"})
                                    nido.platform.runtime/bootstrap-image (constantly id)
                                    nido.platform.runtime/prepare! (fn [& _])
                                    nido.platform.runtime/ensure-signer! (constantly {:name "nido-b-signer" :public "k"})
                                    nido.platform.runtime/up! (fn [& _] (swap! calls conj :up) [{:name "nido-b-core" :did :started}])
                                    nido.platform.launch/call! (fn [argv _] (swap! calls conj (vec argv)) (answer (vec argv)))]
                        (binding [*out* out *err* err]
                          (apply nc/runtime-import-cmd ":from" parent ":user" "1:1" ":zone" "Europe/Paris" ":code" code more)))
                      (catch clojure.lang.ExceptionInfo e (when-not (:exit (ex-data e)) (throw e))))
                    {:exited @exited :calls @calls :out (str out) :err (str err)}))
            made? (fn [argv] (some #{"prepare"} (take-last 1 argv)))
            says (fn [serving argv] (if (and (vector? argv) (made? argv))
                                     {:exit 0 :out "{:prepared :made, :groups \"g.db\"}\n"}
                                     (case (second argv)
                                      "exec" {:exit 0 :out (str "serving:  " serving "\n")}
                                      "create" {:exit 0 :out "claim1\n"}
                                      ;; whether this import's own container runs; when the core started; asked for a container whole, the clutch has none yet
                                      "inspect" (cond
                                                  (some #{"{{.State.Running}} {{.Id}} {{.Name}}"} argv)
                                                  {:exit 0 :out "true me1 /import\n"}
                                                  (some #{"-f"} argv)
                                                  {:exit 0 :out "2026-12-25T10:00:00Z\n"}
                                                  :else {:exit 1 :err (str "Error: No such container: " (last argv) "\n")})
                                      "logs" {:exit 0 :out "" :err "the store refused: from a later release\n"}
                                      {:exit 0 :out ""})))]
        (let [{:keys [exited out err]} (run #(says "NO" %))]
          (is (= [1] exited))
          (is (not (str/includes? out "import ok")) "it never says the clutch serves")
          (is (str/includes? err "the store refused: from a later release") "the core's last lines are named")
          (is (re-find #"take the way back" err) "and what to do next"))
        (let [{:keys [exited out]} (run #(says "yes" %))]
          (is (= [] exited))
          (is (str/includes? out "runtime:import ok · b serves")))
        (testing "worktrees it was given no copy of are named before anything is copied, and it goes on"
          (put-file! parent "manifest.edn" (pr-str (assoc-in man0 [:projects "p" :worktrees] "/h/Code/p-worktrees")))
          (let [{:keys [exited out]} (run #(says "yes" %))
                at #(str/index-of out %)]
            (is (= [] exited))
            (is (at "no copy of the worktrees of project p, /h/Code/p-worktrees; the export records no session there"))
            (is (< (or (at "no copy of the worktrees") 1e9) (at "copying /h/Code/p"))))
          (put-file! parent "sessions.edn" (pr-str {"s1" {:project-dir "/h/Code/p-worktrees/s1"}}))
          (let [{:keys [exited out err]} (run #(says "yes" %))]
            (is (= [1] exited) "one a session lay in is refused")
            (is (re-find #"p-worktrees, where the clutch has 1 session" err))
            (is (not (str/includes? out "copying"))))
          (fs/delete (fs/path parent "sessions.edn"))
          (put-file! parent "manifest.edn" (pr-str man0)))
        (testing "the board's data is made by the release that will run, over the home at its core's path, before any core serves"
          (let [{:keys [calls out]} (run #(says "yes" %))
                [before after] (split-with (complement #{:up}) calls)
                [argv :as made] (filter #(and (vector? %) (made? %)) before)]
            (is (= 1 (count made)))
            (is (not-any? #(and (vector? %) (made? %)) after))
            (is (some #{(str "sha256:" (apply str (repeat 64 "1")))} argv))
            (is (some #(str/starts-with? (str %) "NIDO_HOME=/nido/machine/") argv))
            (is (some #(str/includes? (str %) " nido:clutch:import") (map #(str/join " " %) (take-while #(not= argv %) (filter vector? calls))))
                "after the import relocated it")
            (is (str/includes? out "the board's data is made"))))
        (testing "one that cannot be made stops no cutover: the core makes it, and that is said"
          (let [{:keys [exited out]} (run #(if (made? %) {:exit 1 :out "no such relation\n" :err ""} (says "yes" %)))]
            (is (= [] exited))
            (is (str/includes? out "NOTE the board's data could not be made (no such relation)"))
            (is (str/includes? out "runtime:import ok · b serves"))))
        (testing "one import of a clutch at a time: taken before anything is asked, let go however it ends"
          (doseq [r [(run #(says "yes" %)) (run #(says "NO" %)) (run #(says "yes" %) :hold {:home? true :code? false :began nil})]
                  :let [cs (filterv vector? (:calls r)) at (fn [p] (first (keep-indexed (fn [i c] (when (p c) i)) cs)))]]
            (is (= 1 (count (filter #(= "create" (second %)) cs))))
            (is (< (at #(= "create" (second %))) (or (at #(= "run" (second %))) 999)))
            (is (some #{["docker" "rm" "claim1"]} cs)))
          (let [{:keys [exited calls err]} (run #(if (= "create" (second %)) {:exit 1 :err "Cannot connect"} (says "yes" %)))]
            (is (= [1] exited))
            (is (str/includes? err "nothing was changed"))
            (is (not-any? #(= "run" (second %)) (filter vector? calls)))))
        (testing "a conversation that could not be read stops it before the home is moved in, saying so"
          (let [run* (fn [exit] (with-redefs [nc/agent-dirs-in-argv (constantly ["docker" "AGENTS"])
                                              nc/code-plan (constantly {:copies [] :copied {}})]
                                  (let [claude (str parent "/.claude")]
                                    (run #(if (= "AGENTS" (second %)) {:exit exit} (says "yes" %)) :more [":claude" claude]))))
                {:keys [exited calls err]} (run* 23)]
            (is (= [1] exited))
            (is (re-find #"NOT COPIED above could not be read" err))
            (is (not-any? #(and (vector? %) (str/includes? (str/join " " %) "nido:clutch:import") (not (some #{":check"} %))) calls))
            (is (= [] (:exited (run* 0))))))
        (testing "whatever can refuse it is asked before a byte is copied"
          (let [ran? (fn [calls s] (some (fn [c] (and (vector? c) (str/includes? (str/join " " c) s))) calls))
                copied? #(ran? % "rsync -a /nido/from/")
                refused (fn [marker] (run #(if (and (vector? %) (str/includes? (str/join " " %) marker)) {:exit 1} (says "yes" %))))]
            (doseq [[what r] {"another's home"   (run #(says "yes" %) :hold {:home? true :code? false :began nil})
                              "another's code"   (run #(says "yes" %) :hold {:home? false :code? true :began "other"})
                              "two of one name"  (run #(says "yes" %) :code "{p \"/h/Code/p\" q \"/h/Code/p\"}")}]
              (is (= [1] (:exited r)) what)
              (is (not-any? #(= "run" (second %)) (filter vector? (:calls r))) what))
            (doseq [marker [":check true" "/nido/sources/0"]]
              (let [r (refused marker)]
                (is (ran? (:calls r) marker) marker)
                (is (= [1] (:exited r)) marker)
                (is (not (copied? (:calls r))) marker)))
            (let [{:keys [exited calls]} (run #(says "yes" %) :hold {:home? false :code? true :began "t"})]
              (is (= [] exited) "its own interrupted run copies again")
              (is (copied? calls))
              (is (ran? calls "type=bind,src=/h/Code/p,dst=/nido/sources/0,readonly") "each source is looked for")
              (is (ran? calls ":copied {\"/h/Code/p\" \"/nido/code/p\"}") "what was copied where is what relocates")
              (is (= [true true] (for [c calls :when (and (vector? c) (some #{"nido:clutch:import"} c))]
                                   (str/includes? (str/join " " c) ":claim claim1")))
                  "its check and the import are handed the claim it took"))))
        (testing "a container an interrupted import left holds no name against the next"
          (let [left (fn [clutch-label up]
                       (run #(if (and (vector? %) (= "inspect" (second %)) (re-find #"-(data|core)-import$" (str (last %))))
                               {:exit 0 :out (str up " " clutch-label "\n")} (says "yes" %))))
                rms  (fn [r] (set (keep #(when (and (vector? %) (= ["rm" "-f"] (subvec % 1 (min 3 (count %))))) (last %)) (:calls r))))]
            (is (= #{"nido-b-core-import" "nido-b-data-import"} (rms (left "b" "false"))))
            (is (= #{} (rms (left "other" "false"))) "one that is not this clutch's is left")
            (let [r (left "b" "true")]
              (is (= [1] (:exited r)) "an import that still runs is not run beside")
              (is (= #{} (rms r)))
              (is (str/includes? (:err r) "still runs")))))
        (testing "a copied repository that does not read stops it before anything of the clutch runs"
          (let [{:keys [exited calls err]} (run #(if (some (fn [a] (str/includes? (str a) "NOT READ")) %) {:exit 1} (says "yes" %)))]
            (is (= [1] exited))
            (is (str/includes? err "Stop what writes it"))
            (is (not-any? #{:up} calls))))
        (testing "and so does a read, or a copy, that its deadline ended: it answers no exit"
          (doseq [[marker said] [["NOT READ" "Take out what this run made"] ["rsync -a /nido/from/" "it was ended at its deadline"]]]
            (let [{:keys [exited calls err]} (run #(if (some (fn [a] (str/includes? (str a) marker)) %) {:timed-out true} (says "yes" %)))]
              (is (= [1] exited) marker)
              (is (str/includes? err said))
              (is (str/includes? err "deadline"))
              (is (not-any? #{:up} calls)))))))))

(deftest a-clutch-taken-to-another-machine-is-exported-there-as-its-source-s
  ;; docs/reference/cutover.md's step 6, as written, with the source a directory of this machine
  (with-parent
    (fn [parent]
      (let [u    (str parent "/src/home/p") sm (str u "/.nido") h (str sm "/homes/mothership")
            t    (str (fs/create-dirs (fs/path parent "target"))) m (str t "/nido-cutover-mothership-from")
            text (slurp "docs/reference/cutover.md")
            from (str/index-of text "# cutover 6 · another machine")
            block (-> (subs text from (str/index-of text "   ```" from)) (str/replace "\"$S:" "\""))]
        (clutch/register! {:name "mothership" :band [8800 12799]} sm)
        (put-file! h "projects.edn" (pr-str {"nido" {:directory (str u "/Code/nido")}}))
        (put-file! h "projects" "nido" "ws.edn" (pr-str {:worktree (str u "/Code/nido-worktrees/s1") :log (str h "/runs/r1")}))
        (put-file! h "state" "sessions.edn" "{}")
        (put-file! h "state" "nido--s1" "pg-data" "x" "1")
        (put-file! h "retired-host.edn" "{:at \"t\"}")
        (put-file! u ".claude" "settings.json" "{}")
        (put-file! u ".claude" ".credentials.json" "secret")
        (put-file! u ".claude.json" "{}")
        (let [r (babashka.process/sh {:extra-env {"HOME" t}} "sh" "-euc" (str "c=mothership; S=src; SU=" u "\n" block))]
          (is (= 0 (:exit r)) (str (:out r) (:err r)))
          (is (str/includes? (:out r) "{:at \"t\"}")))
        (is (not (fs/exists? (fs/path m "homes" "mothership" "state" "nido--s1"))) "no cluster of the source's comes over")
        (is (not (fs/exists? (fs/path m "person" ".claude" ".credentials.json"))))
        (let [c (first (#'clutch/clutches-in m))]
          (is (= (str m "/homes/mothership") (:home c)) "the registry that came over names it")
          (with-redefs [clutch/current (constantly [:clutch c]) clutch/machine-dir (constantly m)
                        nc/services-running (constantly []) nc/running-sessions (constantly [])
                        secrets/read-secret (constantly nil)
                        nc/exit! (fn [x] (throw (ex-info "exited" {:code x})))]
            (is (str/includes? (with-out-str (nc/export-cmd ":to" (str parent "/x") ":user-home" u ":source-machine" sm)) "export ok"))))
        (let [man (edn-at parent "x" "manifest.edn")
              {:keys [copied refused]} (nc/code-plan man {"nido" (str t "/Code/nido") "nido-worktrees" (str t "/Code/nido-worktrees")} {})
              r (clutch/relocator (#'nc/moves-for man "/nido/machine/homes/mothership" {"nido" "/nido/code/nido"} copied))]
          (is (nil? refused))
          (is (= {:user-home u :machine sm :home h} (select-keys (:source man) [:user-home :machine :home])))
          (is (= (str m "/homes/mothership") (:from-home man)) "streamed from where it lies on the target")
          (is (= {:worktree "/nido/code/nido-worktrees/s1" :log "/nido/machine/homes/mothership/runs/r1"}
                 (edn/read-string (r (slurp (str m "/homes/mothership/projects/nido/ws.edn")))))))))))

(deftest one-import-of-a-clutch-holds-it-at-a-time
  ;; over a runtime that keeps containers by name, as Docker does
  (let [boxes (atom {})   ; id → {:name :up :labels}
        n     (atom 0)
        find* (fn [x] (first (filter (fn [[id b]] (or (= x id) (= x (:name b)))) @boxes)))
        add!  (fn [name up & [labels]] (let [id (str "c" (swap! n inc))] (swap! boxes assoc id {:name name :up up :labels labels}) id))
        call  (fn [argv _]
                (case (second argv)
                  "create" (let [name (nth argv (inc (.indexOf ^java.util.List argv "--name")))]
                             (if (find* name)
                               {:exit 1 :err (str "Conflict. The container name \"/" name "\" is already in use by container")}
                               {:exit 0 :out (str (add! name false (into {} (for [[k v] (partition 2 1 argv) :when (= "--label" k)] (str/split v #"=" 2)))) "\n")}))
                  "inspect" (if-let [[id b] (find* (last argv))]
                              {:exit 0 :out (if (some #(str/includes? (str %) "nido.import.holder") argv)
                                              (str id " " (get-in b [:labels "nido.import.holder"]) " " (get-in b [:labels "nido.import.by"]) "\n")
                                              (str (:up b) " " id " /" (:name b) "\n"))}
                              {:exit 1 :err "Error: No such container: x"})
                  "rm" (do (swap! boxes dissoc (first (find* (last argv)))) {:exit 0})
                  "ps" {:exit 0 :out (str/join "\n" (for [[_ b] @boxes :when (:up b)] (str (get-in b [:labels "nido.role"]) " " (:name b))))}))
        a (add! "quiet_a" true) b (add! "loud_b" true)
        take! (fn [holder from] (nc/claim-import! call "i" "x" from holder))
        got   (take! a "/exp/a")]
    (is (:id got))
    (is (re-find #"another import of x runs, in the container quiet_a, of the export /exp/a" (:refused (take! b "/exp/b"))) "its holder is named")
    (is (find* (:id got)) "and keeps it")
    (swap! boxes dissoc a)
    (let [mine (take! b "/exp/b")]
      (is (:id mine) "one cut off is taken over")
      (is (= ["nido-x-importing"] (keep #(when (get-in % [:labels "nido.import.holder"]) (:name %)) (vals @boxes))))
      (swap! boxes dissoc (:id mine)))
    (let [left (add! "left_copying" true {"nido.role" "copy-in"})]
      (is (re-find #"cut off left left_copying running" (:refused (take! b "/exp/b"))) "what it left still writes")
      (is (nil? (find* "nido-x-importing")))
      (swap! boxes dissoc left))
    (is (re-find #"which container this import runs in" (:refused (take! "nowhere" "/exp/b"))))
    (is (re-find #"nothing was changed" (:refused (nc/claim-import! (fn [argv o] (if (= "create" (second argv)) {:exit 1 :err "Cannot connect"} (call argv o)))
                                                                    "i" "x" "/e" b))))))

(deftest what-names-a-moved-directory-in-a-checkout-follows-it-however-deep
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent))
            src (str parent "/src") to (str parent "/code")
            sh! (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null"}} "sh" "-ec" s)]
                          (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))]
        (sh! "mkdir -p src/p-worktrees/feat/a/b/c 'src/my app'; git init -q src/p; cd src/p; git -c user.name=x -c user.email=x@x commit -q --allow-empty -m one
              git worktree add -q ../p-worktrees/feat/a/b/c/s1 -b s1; git remote add up \"file://$PWD\"; git remote add app \"file://${PWD%/p}/my%20app\"
              echo \"$PWD/.git/objects\" > ../alt; git clone -q -s . ../borrows
              ln -s \"$PWD\" ../p-worktrees/lite; ln -s ../../../src/p/x ../p-worktrees/feat/kin; ln -s ../p ../p-worktrees/near; ln -s /elsewhere/p ../p-worktrees/off
              ln -s \"$PWD,old/f\" ../p-worktrees/comma
              mkdir ../../code; cp -Rp ../p ../../code/p; cp -Rp ../p-worktrees ../../code/wt; cp -Rp ../borrows ../../code/borrows; mv ../../src ../../gone")
        (let [moves {(str src "/p") (str to "/p") (str src "/p-worktrees") (str to "/wt")
                     (str src "/borrows") (str to "/borrows") (str src "/my app") (str to "/my app")}
              link  #(str (fs/read-link (fs/path to "wt" %)))
              did   (#'nc/relocate-checkouts! moves)]
          (is (= (str to "/p") (link "lite")))
          (is (= (str to "/p/x") (str (.normalize (fs/path to "wt" "feat" (link "feat/kin"))))) "a relative one, from where it lies now")
          (is (= ["../p" "/elsewhere/p" (str src "/p,old/f")] (map link ["near" "off" "comma"])) "what holds still, or names another, is left")
          (is (= 2 (:links did)))
          (is (= "s1" (sh! (str "git -C '" to "/wt/feat/a/b/c/s1' branch --show-current"))) "a worktree six deep finds its repository")
          (is (= "one" (sh! (str "git -C '" to "/borrows' log -1 --format=%s"))) "so does a clone its borrowed objects")
          (is (= [(str "file://" to "/p") (str "file://" to "/my%20app")]
                 [(sh! (str "git -C '" to "/p' remote get-url up")) (sh! (str "git -C '" to "/p' remote get-url app"))]))
          (is (= {:files 0 :links 0 :kept {}} (#'nc/relocate-checkouts! moves)) "once"))))))

(deftest every-file-by-which-a-repository-names-another-directory-follows
  ;; gitrepository-layout(5)'s and jj's store's, each on its own: what one of them still named would
  ;; go on leaning on the source
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) to (str parent "/code") path "/src/p/x"
            bare!  (fn [d] (put-file! to d "HEAD" "ref: refs/heads/main\n") (fs/create-dirs (fs/path to d "objects" "info")))
            of-git (fn [d] (for [f ["config" "config.worktree" "objects/info/alternates" "objects/info/http-alternates" "remotes/o" "branches/o"]] (str d "/" f)))
            of-wt  (fn [d] (for [f ["commondir" "gitdir" "config.worktree"]] (str d "/" f)))
            gits   ["p/.git" "p/.git/modules/lib/a" "p/.git/worktrees/w/modules/lib/a" "p/.jj/repo/store/git" "bare.git" "named/.bare"]
            follow (concat ["p/lib/a/.git" "w/.git" "w/.jj/repo" "p/.jj/workspace-config.toml" "p/.jj/repo/config.toml" "p/.jj/repo/store/git_target"]
                           (mapcat of-git gits)
                           (mapcat #(of-wt (str % "/worktrees/w")) gits))
            ;; the person's programs, what a configuration includes, where something once came from; and what a repository may track
            left   ["p/.git/hooks/post-commit" "p/.git/more" "p/.git/logs/HEAD" "p/.git/FETCH_HEAD" "p/config" "p/commondir"]
            tracked ["p/test/bare.git/config" "p/test/bare.git/worktrees/w/commondir" "p/test/f/.jj/repo" "p/test/f/.jj/workspace-config.toml"]
            text   (fn [f p] (cond (re-find #"/\.git$" f) (str "gitdir: " p "\n")
                                   (re-find #"/config(\.worktree)?$" f) (str "[core]\n" (when-not (= "p/.git/config" f) (str "\tworktree = " p "\n")) "\thooksPath = \"" p "\"\n[includeIf \"gitdir:" p "/\"]\n\tpath = " p "\n[remote \"o\"]\n\turl = file://" p "\n")
                                   :else (str p "\n")))]
        (doseq [d (conj gits "p/test/bare.git")]
          (bare! d)
          (put-file! to d "worktrees" "w" "HEAD" "x"))
        (put-file! to "named" ".git" "gitdir: ./.bare\n")
        (doseq [d ["p" "w"]] (put-file! to d ".jj" "working_copy" "tree_state" ""))
        (put-file! to "p/test/f/.jj/working_copy/tree_state" "")
        (doseq [f (concat follow left tracked)] (put-file! to f (text f path)))
        ;; p's own git, which answers what it tracks
        (fs/create-dirs (fs/path to "p" ".git" "refs"))
        (doseq [f (cons "p/test/f/.jj/working_copy/tree_state" tracked)]
          (let [r (babashka.process/sh {:dir (str to "/p")} "git" "update-index" "--add" "--cacheinfo" (str "100644,e69de29bb2d1d6434b8b29ae775ad8c2e48c5391," (subs f 2)))]
            (is (= 0 (:exit r)) (:err r))))
        (#'nc/relocate-checkouts! (into {} (for [d ["p" "w" "bare.git" "named"]] [(str "/src/" d) (str to "/" d)])))
        (doseq [f follow] (is (= (text f (str to "/p/x")) (slurp (str to "/" f))) f))
        (doseq [f (concat left tracked)] (is (= (text f path) (slurp (str to "/" f))) (str f " is left")))))))

(deftest what-a-repository-names-another-directory-by-is-read-as-git-and-jj-read-it
  ;; q comes to lie apart from p, under another name; nothing of /src/else is carried
  (with-parent
    (fn [parent]
      (let [to    (str (fs/canonicalize parent) "/code")
            byte* (fn [s] (.getBytes ^String s "ISO-8859-1"))
            raw   (fn [s] (String. (.getBytes ^String s "UTF-8") "ISO-8859-1"))
            P (str to "/p") Q (str to "/far/w") A (str to "/my app") E (str to "/é")
            conf  (fn [v] (str "[remote \"o\"]\n\turl = " v "\n"))
            cases (concat
                   ;; [file, what it says, what it then says]
                   (for [[v v'] [["/src/p/../q" Q] ["/src/p/../q/" (str Q "/")] ["/src/p/./x//y" (str P "/x/y")] ["/src//p" P] ["/src/p/" (str P "/")]
                                 ["/src/p/../else" "/src/p/../else"] ["/src/else/../p" P] ["/src/my app/../q" Q] ["/src/p/../my app/x" (str A "/x")]
                                 ["\"/src/p/../my app\"" (str "\"" A "\"")] ["file:///src/p/../q" (str "file://" Q)] ["file://localhost/src/p" (str "file://localhost" P)]
                                 ["file:///src/p/../my%20app" (str "file://" (str/replace A " " "%20"))] ["file:///src/my%20app" (str "file://" (str/replace A " " "%20"))]
                                 ["/src/é/x" (str E "/x")] ["/src/p-old" "/src/p-old"] ["/src/p\r" (str P "\r")] ["/src/p/../q\r" (str Q "\r")]
                                 ["/src/p/../q # kept" (str Q " # kept")] ["../q" "../q"] ["~/src/p" "~/src/p"]
                                 ["!sh -c 'cd /src/p/../q && /src/p/run'" (str "!sh -c 'cd " Q " && " P "/run'")]
                                 ["/src/my app/../q # see https://h/x" (str Q " # see https://h/x")]
                                 ["gcrypt::/src/p" (str "gcrypt::" P)]
                                 ;; an address on another machine
                                 ["host:/src/p" "host:/src/p"] ["me@host.net:/src/p/../q" "me@host.net:/src/p/../q"] ["[::1]:/src/p" "[::1]:/src/p"]
                                 ["ssh://host/src/p" "ssh://host/src/p"] ["https://host/src/p" "https://host/src/p"] ["\"host:/src/p\"" "\"host:/src/p\""]]]
                     ["p/.git/config" (conf v) (conf v')])
                   [["p/.git/config" "[credential]\n\thelper = /src/p/bin/x --at https://h/src/p --in /src/p/../q\n"
                     (str "[credential]\n\thelper = " P "/bin/x --at https://h/src/p --in " Q "\n")]
                    ["p/.git/config" "[url \"host:/src/p\"]\n\tinsteadOf = /src/p\n[includeIf \"gitdir:/src/p/../q/\"]\n\tpath = /src/q/inc\n[includeIf \"gitdir/i:/src/p/\"]\n\tpath=/src/p/inc"
                     (str "[url \"host:/src/p\"]\n\tinsteadOf = " P "\n[includeIf \"gitdir:" Q "/\"]\n\tpath = " Q "/inc\n[includeIf \"gitdir/i:" P "/\"]\n\tpath=" P "/inc")]
                    ["p/.git/remotes/o" "URL: /src/p/../q\nURL:/src/p\nURL: host:/src/p\nPull: refs/heads/main" (str "URL: " Q "\nURL:" P "\nURL: host:/src/p\nPull: refs/heads/main")]
                    ["p/.git/branches/o" "/src/p#main\n" (str P "#main\n")] ["p/.git/branches/o" "/src/p/../q" Q] ["p/.git/branches/o" "host:/src/p#main" "host:/src/p#main"]
                    ["p/.git/objects/info/alternates" "# /src/p\n/src/p/../q/.git/objects\n\"/src/my app/.git/objects\"\n/src/else/objects\n../../../q/.git/objects\n../../x"
                     (str "# /src/p\n" Q "/.git/objects\n\"" A "/.git/objects\"\n/src/else/objects\n../../../far/w/.git/objects\n../../x")]
                    ["p/.jj/repo/config.toml" "a = [\"/src/p\", \"host:/src/p\", '/src/p/../q']\n" (str "a = [\"" P "\", \"host:/src/p\", '" Q "']\n")]
                    ;; bytes that are no UTF-8 are kept, and what is named beside them follows
                    ["p/.git/config" (str "# caf" (char 0xe9) "\n" (conf "/src/p/../q") (raw (conf "/src/é"))) (str "# caf" (char 0xe9) "\n" (conf Q) (raw (conf E))) :bytes]
                    ["w/.git" (str "gitdir: /src/p/" (char 0xe9) "\n") (str "gitdir: " P "/" (char 0xe9) "\n") :bytes]]
                   (for [[v v'] [["/src/p/.git/worktrees/w" (str P "/.git/worktrees/w")] ["/src/p/../q/.git" (str Q "/.git")] ["../q/.git" "../far/w/.git"] ["../p/.git" "../p/.git"]
                                 ["/src/p/.git/" (str P "/.git/")] ["/src/my app/.git" (str A "/.git")] ["/src/p, old/.git" "/src/p, old/.git"] ["/src/p old" "/src/p old"]
                                 ["/src/else/../p/.git" (str P "/.git")] ["/src/else/.git" "/src/else/.git"] ["./.bare" "./.bare"]]
                         end   ["\n" "" "\r\n"]
                         [f pre] [["w/.git" "gitdir: "] ["w/gitdir" ""]] :when (or (seq pre) (str/starts-with? v "/"))]
                     (let [f (if (seq pre) f "p/.git/worktrees/w/gitdir")] [f (str pre v end) (str pre v' end)]))
                   [["w/.git" "/src/p/.git\n" "/src/p/.git\n"]])]
        (doseq [d ["far" "my app" "é" "w"]] (fs/create-dirs (fs/path to d)))
        (put-file! to "p/.git/worktrees/w/HEAD" "x")
        (put-file! to "p/.git/worktrees/w/commondir" "../..\n")
        (put-file! to "p/.jj/working_copy/tree_state" "")
        (fs/create-dirs (fs/path to "far" "w"))
        (doseq [[f before after how] cases
                :let [p (fs/path to f) enc (if how byte* #(.getBytes ^String % "UTF-8"))
                      moves {"/src/p" P "/src/q" Q "/src/my app" A "/src/é" E "/src/w" (str to "/w")}]]
          (fs/create-dirs (fs/parent p))
          (fs/write-bytes p (enc before))
          (dotimes [n 2]
            (#'nc/relocate-checkouts! moves)
            (is (= (String. ^bytes (enc after) "ISO-8859-1") (String. ^bytes (fs/read-all-bytes p) "ISO-8859-1")) (str f " said " (pr-str before) (when (= 1 n) ", moved twice"))))
          (fs/delete p))))))

(deftest a-repository-finds-its-parts-in-whatever-order-they-are-come-upon
  ;; in p, a working copy: a bare repository p does not track, named by a worktree's .git file; one that
  ;; shares its objects; one more that shares that one's; and one p tracks. Each by a name before and
  ;; after each other's, and once more with the borrower in another carried directory
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent))
            sh! (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null"}} "sh" "-ec" s)]
                          (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))]
        (sh! "git init -q seed; git -C seed -c user.name=x -c user.email=x@x commit -q --allow-empty -m one")
        (doseq [[[bare wt lend more track] apart?] (for [o [["a" "b" "c" "d" "e"] ["e" "d" "c" "b" "a"]] apart? [false true]] [o apart?])
                :let [n (str bare wt lend more track (when apart? "-apart")) src (str parent "/" n "/src") to (str parent "/" n "/to")
                      more* (if apart? (str "../o/" more) more)]]
          (sh! (str "mkdir -p " n "/src/p " n "/src/o " n "/to; cd " n "/src/p; git init -q .
                git clone -q --bare ../../../seed " track "; cd " track "; git config remote.origin.url '" src "/p/up'; cd ..; git add -Af .; git -c user.name=x -c user.email=x@x commit -qm t
                git clone -q --bare ../../../seed " bare "; git -C " bare " config remote.origin.url '" src "/p/up'; git -C " bare " worktree add -q '" src "/p/" wt "' -b w
                git clone -q --bare -s '" src "/p/" bare "' " lend "; git -C " lend " config remote.origin.url '" src "/p/up'
                git clone -q --bare -s '" src "/p/" lend "' " more* "; git -C " more* " config remote.origin.url '" src "/p/up'
                cd ../..; cp -Rp src/p to/p2; cp -Rp src/o to/o2; mv src gone"))
          (let [moves {(str src "/p") (str to "/p2") (str src "/o") (str to "/o2")}
                at    (fn [x] (if (and apart? (= x more)) (str to "/o2/" x) (str to "/p2/" x)))
                url   (fn [x] (sh! (str "git --git-dir='" (at x) "' config remote.origin.url")))
                did   (#'nc/relocate-checkouts! moves)]
            (is (= (repeat 3 (str to "/p2/up")) (map url [bare lend more])) n)
            (is (= (str src "/p/up") (url track)) (str n ": what p tracks is as it was"))
            (is (= [(str to "/p2/" track "/config")] (map first (:left did))) (str n ": and named"))
            (is (= "" (sh! (str "git -C '" to "/p2' status --porcelain -uno"))) n)
            (is (= ["w" "one" "one"] [(sh! (str "git -C '" (at wt) "' branch --show-current")) (sh! (str "git --git-dir='" (at more) "' log -1 --format=%s w"))
                                      (sh! (str "git -C '" (at bare) "' log -1 --format=%s w"))]) n)
            (is (= {:files 0 :links 0} (select-keys (#'nc/relocate-checkouts! moves) [:files :links])) (str n ": once"))))))))

(deftest every-layout-git-makes-of-a-repository-works-where-its-parts-come-to-lie-apart
  ;; as git makes them: judged by git, and by nothing that names the old place any more
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) src (str parent "/src") to (str parent "/code")
            sh! (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null"}} "sh" "-ec" s)]
                          (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))]
        (sh! (str "S='" src "'; c() { git -c user.name=x -c user.email=x@x -c protocol.file.allow=always \"$@\"; }; mkdir -p src/sep src/wts code real; ln -s ../real code/via
              git init -q src/lib; c -C src/lib commit -q --allow-empty -m lib; git init -q src/p; cd src/p; c commit -q --allow-empty -m p
              c submodule --quiet add ../lib sub; c commit -qm sub; git worktree add -q \"$S/wts/abs\" -b abs; c -C ../wts/abs submodule --quiet update --init
              git init -q --separate-git-dir=\"$S/sep/d\" ../wts/sep; c -C ../wts/sep commit -q --allow-empty -m sep
              git init -q --separate-git-dir=\"$S/p/hid\" ../wts/hid; c -C ../wts/hid commit -q --allow-empty -m hid; echo /hid >> .git/info/exclude
              mkdir ../wts/link; ln -s \"$S/lib/.git\" ../wts/link/.git
              cd ../..; cp -Rp src/p code/p; cp -Rp src/lib code/far; cp -Rp src/wts real/w; cp -Rp src/sep code/s; mv src gone"))
        ;; the worktrees lie one deeper than they did, and by way of a link
        (let [did (#'nc/relocate-checkouts! {(str src "/p") (str to "/p") (str src "/lib") (str to "/far") (str src "/wts") (str to "/via/w") (str src "/sep") (str to "/s")})]
          (is (= {} (:kept did)))
          (is (nil? (:left did)))
          (is (= ["sub" "lib" "lib" "sub" "lib" "sep" "hid" "lib"]
                 (map #(sh! (str "git -C '" to "/" % "' log -1 --format=%s")) ["p" "p/sub" "far" "via/w/abs" "via/w/abs/sub" "via/w/sep" "via/w/hid" "via/w/link"])))
          (is (= ["" ""] (map #(sh! (str "git -C '" to "/" % "' status --porcelain")) ["p" "via/w/abs"])))
          (is (= [] (for [f (concat (fs/glob to "**" {:hidden true}) (fs/glob (str parent "/real") "**" {:hidden true}))
                          :when (if (fs/sym-link? f)
                                  (str/includes? (str (fs/read-link f)) src)
                                  (and (fs/regular-file? f) (not= ".gitmodules" (fs/file-name f)) (not (re-find #"/(logs|objects)/" (str f)))
                                       (str/includes? (slurp (str f)) src)))]
                      (str f)))))))))

(deftest a-repository-kept-in-the-home-is-read-as-git-reads-it-too
  (with-parent
    (fn [parent]
      (let [home (str (fs/canonicalize parent) "/home") moves {"/src/home" home "/src/p" "/code/p"}
            conf (str home "/work/r/.git/config")]
        (put-file! conf "[remote \"o\"]\n\turl = host:/src/p\n\tpushurl = /src/p\n")
        (put-file! home "work" "note" "in /src/p")
        (is (= 1 (#'nc/relocate-files! home moves)))
        (is (= 1 (:files (#'nc/relocate-checkouts! moves))))
        (is (= "[remote \"o\"]\n\turl = host:/src/p\n\tpushurl = /code/p\n" (slurp conf)))))))

(deftest what-cannot-be-written-is-given-leave-and-what-cannot-be-read-is-named
  (with-parent
    (fn [parent]
      (let [to (str (fs/canonicalize parent) "/code") moves {"/src/p" (str to "/p") "/src/w" (str to "/w")}
            mode (fn [f] (fs/posix->str (fs/posix-file-permissions (fs/path to f))))]
        (put-file! to "p" ".git" "HEAD" "x")
        (put-file! to "w" "ro" ".git" "gitdir: /src/p/.git\n")
        (fs/create-dirs (fs/path to "w" "links"))
        (fs/create-sym-link (fs/path to "w" "links" "lite") "/src/p")
        (put-file! to "w" "shut" "x" "")
        (doseq [[f m] [["w/ro/.git" "r--r--r--"] ["w/ro" "r-xr-xr-x"] ["w/links" "r-xr-xr-x"] ["w/shut" "---------"]]] (fs/set-posix-file-permissions (fs/path to f) m))
        (try
          (let [did (#'nc/relocate-checkouts! moves)]
            (is (= {:files 1 :links 1} (select-keys did [:files :links])))
            (is (= (str "gitdir: " to "/p/.git\n") (slurp (str to "/w/ro/.git"))))
            (is (= (str to "/p") (str (fs/read-link (fs/path to "w" "links" "lite")))))
            (is (= ["r--r--r--" "r-xr-xr-x" "r-xr-xr-x"] (map mode ["w/ro/.git" "w/ro" "w/links"])) "as they were")
            (when-not (= "root" (System/getProperty "user.name"))
              (is (= [(str to "/w/shut")] (map first (:left did))))))
          (finally (doseq [f ["w/ro" "w/links" "w/shut"]] (fs/set-posix-file-permissions (fs/path to f) "rwxr-xr-x"))))))))

(deftest a-store-finds-its-workspaces-and-a-bare-repository-its-worktrees-where-they-came-to-lie
  ;; as git and jj write them, carried to where they no longer lie beside each other as they did
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) src (str parent "/src") to (str parent "/code")
            sh! (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null"
                                                                              "XDG_CONFIG_HOME" (str parent "/xdg")
                                                                              "JJ_CONFIG" "/dev/null" "JJ_USER" "x" "JJ_EMAIL" "x@x"}} "sh" "-ec" s)]
                          (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))
            far (apply str (repeat 150 "f"))]
        (sh! (str "mkdir -p src/deep code; cd src; git init -q s; git -C s -c user.name=x -c user.email=x@x commit -q --allow-empty -m one
              git clone -q --bare s bare.git; git -C bare.git worktree add -q ../deep/bw -b bw
              mkdir named; git clone -q --bare s named/.bare; echo 'gitdir: ./.bare' > named/.git; git -C named worktree add -q ../deep/nw -b nw
              jj --quiet git init j; cd j; jj --quiet workspace add ../deep/é; jj --quiet workspace add ../deep/" far "; cd ../..
              cp -Rp src/bare.git src/named src/j code; cp -Rp src/deep wts; mv src gone"))
        (let [moves (into {(str src "/deep") (str parent "/wts")} (for [d ["bare.git" "named" "j"]] [(str src "/" d) (str to "/" d)]))]
          (#'nc/relocate-checkouts! moves)
          (doseq [[r w] [["bare.git" "bw"] ["named" "nw"]]]
            (is (str/includes? (sh! (str "git -C code/" r " worktree list --porcelain")) (str "worktree " parent "/wts/" w "\n")) r)
            (is (= w (sh! (str "git -C wts/" w " branch --show-current")))))
          (doseq [w ["é" far]]
            (is (= (str parent "/wts/" w) (sh! (str "cd code/j; jj --ignore-working-copy workspace root --name " w)))))
          (is (= {:files 0 :links 0 :kept {}} (#'nc/relocate-checkouts! moves)) "once")
          (put-file! to "j" ".jj" "repo" "workspace_store" "index" "no index")
          (is (= [(str to "/j/.jj/repo/workspace_store/index")] (map first (:left (#'nc/relocate-checkouts! moves)))) "one that does not read is left, and named"))))))

(deftest a-relative-link-is-read-from-where-it-lay-at-the-source
  ;; carried by way of a transfer directory, whose path is among the moves too and may be the longer
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) by "/transfer/of/alice"
            man    {:projects {"p" {:directory "/src/p" :worktrees "/work/wip" :worktrees-dir "/work/wip"}}}
            {:keys [copied lay refused]} (nc/code-plan man {"p" (str by "/p") "/work/wip" (str by "/wip") "/old/kit" (str by "/kit")} {})
            here   #(str/replace % "/nido/code" parent)]
        (is (nil? refused))
        (is (= {"/nido/code/p" "/src/p" "/nido/code/wip" "/work/wip" "/nido/code/kit" "/old/kit"} lay))
        (doseq [d ["p" "wip" "kit"]] (fs/create-dirs (fs/path parent d)))
        (fs/create-sym-link (fs/path parent "wip" "lite") "../../src/p")
        (fs/create-sym-link (fs/path parent "kit" "p") "../../src/p/a")
        (is (= 2 (:links (#'nc/relocate-checkouts! (update-vals copied here) {:lay (update-keys (or lay {}) here)}))))
        (is (= ["../p" "../p/a"] (map #(str (fs/read-link (fs/path parent %))) ["wip/lite" "kit/p"])))
        (is (nil? (:lay (nc/code-plan man {"p" "/src/p" "p-worktrees" "/work/wip"} {}))) "copied from where it lay")))))

(deftest a-sessions-link-inside-a-working-copy-follows-where-nothing-tracks-it
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) src (str parent "/src") to (str parent "/code")
            sh! (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null"
                                                                              "JJ_CONFIG" "/dev/null" "JJ_USER" "x" "JJ_EMAIL" "x@x"}} "sh" "-ec" s)]
                          (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))]
        ;; g is git's alone, j is jj's alone, b holds a .git that answers nothing; each tracks one link in .worktrees
        (sh! "mkdir -p src code; cd src; for r in g j b; do mkdir -p $r/.worktrees/feat/deep; cd $r; echo /.worktrees/ > .gitignore
                for l in lite feat/s feat/other tracked; do ln -s \"$PWD\" .worktrees/$l; done; ln -s \"$PWD\" kin; cd ..; done
              for r in g b; do git init -q $r; cd $r; git add -A .; git add -f .worktrees/tracked; git -c user.name=x -c user.email=x@x commit -qm one; cd ..; done
              cd j; jj --quiet git init --no-colocate .; jj --quiet file track --include-ignored .worktrees/tracked; jj --quiet commit -m one; cd ..
              echo broken > b/.git/HEAD; cd ..; cp -Rp src/g src/j src/b code; mv src gone")
        (let [moves (into {} (for [r ["g" "j" "b"]] [(str src "/" r) (str to "/" r)]))
              did   (#'nc/relocate-checkouts! moves {:sessions (for [r ["g" "j" "b"]] (str src "/" r "/.worktrees/feat/s"))
                                                     :worktrees (for [r ["g" "j" "b"]] (str src "/" r "/.worktrees"))})
              left  (fn [r] (set (map #(str (fs/relativize (str to "/" r) %)) (get-in did [:kept (str to "/" r)]))))]
          (is (= #{"kin" ".worktrees/tracked" ".worktrees/feat/other"} (left "g") (left "j"))
              "a session's place, or an entry of the worktrees directory, follows; one tracked, or neither, stays")
          (is (= #{"kin" ".worktrees/tracked" ".worktrees/feat/other" ".worktrees/lite" ".worktrees/feat/s"} (left "b")) "nobody says whether these are tracked")
          (is (= 4 (:links did)))
          (doseq [r ["g" "j"] l ["lite" "feat/s"]]
            (is (= (str to "/" r) (str (fs/read-link (fs/path to r ".worktrees" l))))))
          (is (= ["" ""] [(sh! "git -C code/g status --porcelain") (sh! "cd code/j && jj diff --summary")])))))))

(deftest what-a-repository-tracks-is-left-as-it-is
  ;; a link or a file the repository tracks, rewritten, would be a change of the session's
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent))
            src (str parent "/src") to (str parent "/code") wt (str parent "/wts")
            sh! (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null"
                                                                              "JJ_CONFIG" "/dev/null" "JJ_USER" "x" "JJ_EMAIL" "x@x"}} "sh" "-ec" s)]
                          (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))]
        ;; p is jj's and git's; q is git's alone, and tracks what looks like a jj workspace, which jj would refuse
        (sh! "mkdir -p src/brian/.claude/agents src/p-worktrees code; echo b > src/brian/.claude/agents/b.md; cd src; B=$PWD/brian
              commit() { git add -Af .; git -c user.name=x -c user.email=x@x commit -qm one; }
              for r in p q; do git init -q $r; cd $r; mkdir -p .claude/agents test; echo r > README; ln -s README own
                ln -s \"$B/.claude/agents/b.md\" .claude/agents/b.md; ln -s \"$B\" kin; echo \"gitdir: $B/.git\" | tee gitdir > repo
                printf '[remote \"o\"]\\n\\turl = %s\\n' \"$B\" | tee config config.toml > test/config; cd ..; done
              cd q; mkdir -p test/f/.jj test/g/.jj/repo/store/git; printf %s \"$B/.jj/repo\" > test/f/.jj/repo
              printf %s \"$B/.git\" > test/g/.jj/repo/store/git_target; cp config test/g/.jj/repo/store/git/config
              commit; git worktree add -q ../p-worktrees/g1 -b g1
              cd ../p; commit; jj --quiet git init --colocate .; jj --quiet workspace add --name j1 --no-colocate ../p-worktrees/j1; ln -s \"$PWD\" ../p-worktrees/lite
              cd ../..; cp -Rp src/p src/q src/brian code; cp -Rp src/p-worktrees wts; mv src gone")
        (let [moves {(str src "/p") (str to "/p") (str src "/q") (str to "/q") (str src "/p-worktrees") wt (str src "/brian") (str to "/brian")}
              did   (#'nc/relocate-checkouts! moves)]
          (is (= {(str to "/p") 2 (str to "/q") 2 (str wt "/g1") 2 (str wt "/j1") 2} (update-vals (:kept did) count)) "each repository's links that no longer lead anywhere are named")
          (is (= [1 (str to "/p")] [(:links did) (str (fs/read-link (fs/path wt "lite")))]) "a session's link to its checkout, in no working copy, follows")
          (is (= ["" "" ""] (map #(sh! (str "git -C '" % "' status --porcelain")) [(str to "/p") (str to "/q") (str wt "/g1")])))
          (is (= ["" ""] (map #(sh! (str "cd '" % "' && jj diff --summary 2>&1")) [(str to "/p") (str wt "/j1")]))
              "a workspace elsewhere than beside its repository finds it, and holds no change")
          (is (= {:files 0 :links 0 :kept (:kept did)} (#'nc/relocate-checkouts! moves)) "once"))))))

(deftest in-the-import-s-container-what-nobody-says-is-untracked-is-left-and-named
  ;; as `import-argv` runs it: guarded, beside the credentials, on a machine that registers no project yet
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) src (str parent "/src") to (str parent "/code") wt (str parent "/wts")
            env    {"GIT_CONFIG_GLOBAL" "/dev/null" "GIT_CONFIG_SYSTEM" "/dev/null" "JJ_CONFIG" "/dev/null" "JJ_USER" "x" "JJ_EMAIL" "x@x"}
            sh!    (fn [s] (let [r (babashka.process/sh {:dir parent :extra-env env} "sh" "-ec" s)]
                             (is (= 0 (:exit r)) (:err r)) (str/trim (:out r))))
            moves  {(str src "/p") (str to "/p") (str src "/p-worktrees") wt (str src "/kin") (str to "/kin")}
            tracks ["-a.git" "q.git" "b.git" "m.git" "test/f.git" "z.git"]
            wcs    [(str to "/p") (str wt "/g1") (str wt "/j1")]
            run!   (fn [projects]
                     (fs/delete-tree to) (fs/delete-tree wt)
                     (sh! "mkdir code; cp -Rp gone/p code/p; cp -Rp gone/kin code/kin; cp -Rp gone/p-worktrees wts")
                     (let [form `(do (require '~'tasks.nido-clutch '~'nido.platform.secrets)
                                     ;; nido-keep is the image's own
                                     (with-redefs [nido.platform.secrets/read-secret (constantly nil)]
                                       (prn (#'nc/relocate-checkouts! ~moves {:worktrees [~(str src "/p-worktrees/g1/wip") ~(str src "/p-worktrees/j1/wip") ~(str src "/p/wip")]
                                                                              :projects (constantly ~projects)}))))
                           r (babashka.process/sh {:dir (str (core/nido-source-dir))
                                                   :extra-env (merge env {"NIDO_RUNTIME" "1" "NIDO_SECRETS" "/nido/secrets" "NIDO_HOME" (str (fs/create-dirs (fs/path parent "machine")))})}
                                                  "bb" "--config" "bb.edn" "-e" (pr-str form))]
                       (is (= 0 (:exit r)) (:err r))
                       (edn/read-string (last (str/split-lines (:out r))))))
            url    (fn [f] (second (re-find #"url = (.*)" (slurp (str f "/config")))))
            works? (fn [] (is (= ["" "" ""] [(sh! (str "git -C '" to "/p' status --porcelain")) (sh! (str "git -C '" wt "/g1' status --porcelain"))
                                             (sh! (str "cd '" wt "/j1' && jj diff --summary 2>&1"))])
                              "each working copy finds its repository, and holds no change"))]
        (sh! (str "mkdir -p src/kin src/p-worktrees; cd src; git init -q p; cd p; printf 'own.git\nwip\n' > .gitignore
              bare() { mkdir -p $1/objects $1/refs; echo k | tee $1/objects/k > $1/refs/k; echo 'ref: refs/heads/main' > $1/HEAD; printf '[remote \"o\"]\n\turl = %s\n' '" src "/kin' > $1/config; }
              for b in ./-a.git q.git b.git m.git test/f.git z.git; do bare $b; done
              git add -A .; git -c user.name=x -c user.email=x@x commit -qm one; git worktree add -q ../p-worktrees/g1 -b g1
              jj --quiet git init --colocate .; jj --quiet workspace add --name j1 --no-colocate ../p-worktrees/j1
              for w in ../p ../p-worktrees/g1 ../p-worktrees/j1; do (cd $w; bare own.git; mkdir wip; ln -s '" src "/kin' wip/s); done; cd ../..; mv src gone"))
        (testing "a registered project's worktrees and workspaces answer"
          (let [did (run! {"p" {:directory (str to "/p")}})]
            (is (= (set (for [w wcs t tracks] [(str w "/" t "/config") (str "tracked by " w)])) (set (:left did))) "what is tracked is left and named")
            (doseq [w wcs]
              (is (= #{(str src "/kin")} (set (map #(url (str w "/" %)) tracks))))
              (is (= [(str to "/kin") (str to "/kin")] [(url (str w "/own.git")) (str (fs/read-link (fs/path w "wip" "s")))]) (str w ": what is not, follows")))
            (is (= {} (:kept did)))
            (works?)))
        (testing "where nobody answers for a working copy, only what it is found by itself is rewritten in it"
          (let [did (run! {}) far (rest wcs)]
            (is (= (set (concat (for [t tracks] [(str to "/p/" t "/config") (str "tracked by " to "/p")])
                                (for [w far t (cons "own.git" tracks)] [(str w "/" t "/config") (str "in " w ", which did not say whether it tracks it")])))
                   (set (:left did))))
            (is (= (into {} (for [w far] [w [(str w "/wip/s")]])) (:kept did)))
            (doseq [w far t (cons "own.git" tracks)] (is (= (str src "/kin") (url (str w "/" t)))))
            (works?)))))))

(deftest a-pointer-that-cannot-be-written-is-whole-and-ends-the-import
  (doseq [[what cut] {"a file" {#'fs/write-bytes (let [write fs/write-bytes]
                                                   (fn [f bs & _] (write f (byte-array (take 5 bs))) (throw (java.io.IOException. "No space left on device"))))}
                      "a link" {#'fs/create-sym-link (fn [& _] (throw (java.io.IOException. "No space left on device")))}}]
    (with-parent
      (fn [parent]
        (let [parent (str (fs/canonicalize parent)) to (str parent "/code") m (str (fs/create-dirs (fs/path parent "machine"))) out (str parent "/export")
              [f holds] (case what "a file" [(str to "/w/s1/.git") #(slurp %)] "a link" [(str to "/w/lite") #(str (fs/read-link %))])
              was  (case what "a file" "gitdir: /src/p/.git/worktrees/s1\n" "a link" "/src/p")]
          (fs/create-dirs (fs/path to "p")) (fs/create-dirs (fs/parent f))
          (if (= what "a file") (spit f was) (fs/create-sym-link f was))
          (put-file! out "manifest.edn" (pr-str {:clutch "b" :band [12800 16799] :source {:user-home "/u" :machine "/u/m" :home "/u/m/homes/b"}
                                                 :projects {"p" {:directory "/src/p" :worktrees "/src/w"}}}))
          (put-file! out "home" "projects.edn" (pr-str {"p" {:directory "/src/p"}}))
          (with-redefs [nc/machine (constantly m) clutch/machine-dir (constantly m) clutch/current (constantly [:legacy m])
                        nc/run-child! (fn [_ _ _] "")
                        nc/exit! (fn [c] (throw (ex-info "exited" {:code c})))]
            (let [said (with-out-str
                         (with-redefs-fn cut
                           #(try (nc/import-cmd ":from" out ":claim" "c1" ":projects" (pr-str {"p" (str to "/p")}) ":copied" (pr-str {"/src/w" (str to "/w")}))
                                 (catch clojure.lang.ExceptionInfo e (when-not (:code (ex-data e)) (throw e))))))]
              (is (str/includes? said (str "import REFUSED · " f " could not be written")) (str what ": " said))
              (is (str/includes? said "No space left on device"))
              (is (= was (holds f)) (str what " is what it was"))
              (is (= [(str f)] (map str (fs/list-dir (fs/parent f) (fn [_] true)))) "and nothing is left beside it")
              (is (not (fs/exists? (fs/path m "homes" "b" "import-moved.edn"))) "not marked done")
              (is (not (fs/exists? (fs/path m "clutches.edn"))) "nor registered"))))))))

(deftest nothing-outside-what-the-import-copied-is-written
  (with-parent
    (fn [parent]
      (let [parent (str (fs/canonicalize parent)) to (str parent "/code") out (str parent "/out") moves {"/src/p" (str to "/p") "/src/r" (str to "/r")}
            objects "/src/p/.git/objects\n" conf "[core]\n\thooksPath = /src/p/hooks\n"
            link! (fn [f t] (fs/create-dirs (fs/parent f)) (fs/create-sym-link f t) (str f))]
        (doseq [r ["a" "b" "c" "h"]] (put-file! to "r" r ".git" "HEAD" "ref: refs/heads/main\n") (fs/create-dirs (fs/path to "r" r ".git" "objects")))
        (fs/create-dirs (fs/path to "p"))
        (put-file! out "alternates" objects) (put-file! out "info" "alternates" objects) (put-file! out "config" conf) (put-file! out "hard" conf)
        (let [a (link! (fs/path to "r/a/.git/objects/info/alternates") (str out "/alternates"))
              _ (link! (fs/path to "r/b/.git/objects/info") (str out "/info"))
              c (link! (fs/path to "r/c/.git/config") (str out "/config"))
              h (fs/path to "r/h/.git/config")
              _ (fs/create-link h (fs/path out "hard"))
              _ (fs/set-posix-file-permissions h "rw-r-----")
              did (#'nc/relocate-checkouts! moves)]
          (is (= [objects objects conf conf] (map #(slurp (str out "/" %)) ["alternates" "info/alternates" "config" "hard"])))
          (is (= #{a c} (set (map first (:left did)))) "a repository's file that is a link is named, where what it leads to names what was moved")
          (is (= (str/replace conf "/src/p" (str to "/p")) (slurp (str h))))
          (is (= "rw-r-----" (fs/posix->str (fs/posix-file-permissions h)))))))))

(deftest a-conversation-rsync-could-not-read-is-named-and-no-success
  ;; the copy's own shell, over an rsync that says what GNU rsync 3 says
  (with-parent
    (fn [parent]
      (let [sh  (-> (last (nc/agent-dirs-in-argv {:clutch "b" :image "i" :user "1:1" :volumes {:claude "c"}} :claude "/h/.claude"))
                    (str/replace "/v/claude" (str parent "/v")))
            run (fn [exit & said]
                  (put-file! parent "bin" "rsync" (str "#!/bin/sh\ncat >&2 <<'X'\n" (str/join "\n" said) "\nX\nexit " exit "\n"))
                  (fs/set-posix-file-permissions (fs/path parent "bin" "rsync") "rwxr-xr-x")
                  (select-keys (babashka.process/sh {:extra-env {"PATH" (str parent "/bin:" (System/getenv "PATH"))}} "sh" "-c" sh) [:exit :err]))
            end "rsync error: some files/attrs were not transferred (see previous errors) (code 23) at main.c(1338) [sender=3.2.7]"
            dangling "symlink has no referent: \"/h/.claude/skills/gone\""
            unread "rsync: [sender] send_files failed to open \"/h/.claude/projects/p/c.jsonl\": Permission denied (13)"]
        (is (= [0 0 0] (map :exit [(run 0) (run 24 "file has vanished: \"/h/x\"") (run 23 dangling end)])) "a link to nothing, and a file that went, are no loss")
        (let [{:keys [exit err]} (run 23 dangling unread end)]
          (is (= 23 exit))
          (is (= [(str "NOT COPIED · " unread)] (filter #(str/starts-with? % "NOT COPIED") (str/split-lines err)))))
        (is (= 12 (:exit (run 12 "rsync error: error in rsync protocol data stream"))))))))

(deftest the-import-says-what-measurements-stay-behind
  (is (nil? (nc/measurements-line {:from-home "/h"})))
  (is (str/starts-with? (nc/measurements-line {:from-home "/h" :measurements-left {:files 900 :bytes 57982058496}})
                        "900 file(s) of measurements finer than an hour (54.0 GiB) stay in /h/metrology: ")))
