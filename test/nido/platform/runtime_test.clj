(ns nido.platform.runtime-test
  "A clutch as containers: what each of its containers is started with, and how an upgrade keeps
   or puts back what ran."
  (:require [babashka.fs :as fs]
            [babashka.process]
            [cheshire.core :as json]
            [clojure.edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.chat :as chat]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure.container :as container]
            [nido.session.container :as session-container]
            [nido.core.policy :as policy]
            [nido.core.release :as release]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]
            [nido.platform.vcs-guard :as vcs-guard]))

(def ^:private settings
  {:clutch "b" :image "nido:one" :user "501:20" :port 8810 :zone "Asia/Tokyo"
   :volumes {:machine "nido-machine" :code "nido-b-code" :claude "nido-claude" :cache "nido-cache"
             :ctl "nido-b-ctl" :secrets "nido-b-secrets"}})

(def ^:private ids
  "What the fake runtime holds each release tag as: its content id."
  {"nido:one" (str "sha256:" (apply str (repeat 64 "1")))
   "nido:two" (str "sha256:" (apply str (repeat 64 "2")))
   "nido:dash" (str "sha256:" (apply str (repeat 64 "3")))})

(defn- pinned [tag] (get ids tag))

(defn- pairs [argv flag]
  (keep (fn [[a b]] (when (= a flag) b)) (partition 2 1 argv)))

(deftest every-role-is-named-hostnamed-restarted-and-labelled-with-its-settings
  (doseq [role runtime/roles
          :let [argv (runtime/role-argv settings role)
                n    (get (runtime/names "b") role)]]
    (testing (name role)
      (is (= ["docker" "run" "-d" "--init"] (take 4 argv)))
      (is (= [n] (pairs argv "--name")))
      (is (= [n] (pairs argv "--hostname")) "a stable hostname: the core it restarts takes its Jobs back")
      (is (= ["unless-stopped"] (pairs argv "--restart")))
      (is (= ["501:20"] (pairs argv "-u")))
      (is (= {:clutch "b" :user "501:20" :port 8810 :volumes (:volumes settings) :image "nido:one" :release "one"
              :zone "Asia/Tokyo"}
             (runtime/settings-of {"Config" {"Image" "nido:one"
                                             "Labels" (into {} (map #(str/split % #"=" 2)) (pairs argv "--label"))}}))
          "an upgrade reads back what it was brought up with")
      (is (some #{"NIDO_RELEASE=one"} (pairs argv "-e")))
      (is (some #{"NIDO_CONTAINER_IMAGE=nido:one"} (pairs argv "-e")))
      (is (some #(str/starts-with? % "type=volume,src=nido-machine,dst=/nido/machine") (pairs argv "--mount")))
      (is (some #{"type=volume,src=nido-b-ctl,dst=/nido/ctl"} (pairs argv "--mount"))
          "the control socket's volume: only the clutch's own containers mount it")
      (is (some #{"type=volume,src=nido-b-secrets,dst=/nido/secrets"} (pairs argv "--mount")))
      (is (some #{"NIDO_CTL_SOCKET=/nido/ctl/ctl.sock"} (pairs argv "-e")))
      (is (some #{"NIDO_SECRETS=/nido/secrets"} (pairs argv "-e"))))))

(deftest only-the-core-and-intake-reach-the-gate-and-only-the-dashboard-is-published
  (let [nets #(set (pairs (runtime/role-argv settings %) "--network"))
        env  #(set (pairs (runtime/role-argv settings %) "-e"))]
    (is (= #{"nido-b-api" "nido-b"} (nets :core) (nets :intake)))
    (is (= #{"nido-b"} (nets :dashboard) (nets :cli)))
    (is (contains? (env :core) "DOCKER_HOST=tcp://nido-b-gate:2375"))
    (is (not-any? #(str/starts-with? % "DOCKER_HOST") (env :cli)))
    (is (= ["127.0.0.1:8810:8800"] (pairs (runtime/role-argv settings :dashboard) "-p"))
        "on the host's loopback alone")
    (is (empty? (mapcat #(pairs (runtime/role-argv settings %) "-p") [:core :intake :cli])))
    (let [g (runtime/gate-argv settings)]
      (is (= ["nido-b-api"] (pairs g "--network")))
      (is (= ["/var/run/docker.sock:/var/run/docker.sock"] (pairs g "-v")))
      (is (empty? (pairs g "--label")) "nothing that passes through it can act on it")
      (is (= ["/sys/fs/cgroup"] (pairs g ":binds")) "the one bind mount it passes: the cgroup tree")
      (is (= ["nido-b-ctl"] (pairs g ":ctl-volume")) "the volumes only the core and the upgrader mount")
      (is (= ["nido-b-secrets"] (pairs g ":secrets-volume")))
      (let [h (runtime/gate-argv (assoc settings :history {"home" "/h/old" "claude" "/h/.claude/projects"}))]
        (is (= ["/sys/fs/cgroup"] (pairs h ":binds")) "history is no bind every caller may make")
        (is (= ["/h/.claude/projects,/h/old"] (pairs h ":history")) "each root, exactly, by name"))
      (is (= ["nido-b-code,nido-b-ctl,nido-b-secrets,nido-cache,nido-claude,nido-machine"] (pairs g ":volumes"))
          "the named volumes it passes as the clutch's: the machine-wide ones among them"))
    (let [g (runtime/ci-gate-argv settings)]
      (is (= ["nido-b-ci-gate"] (pairs g "--name")))
      (is (= ["nido-b-ci"] (pairs g "--network")) "on the CI network alone: no container of the clutch's reaches it")
      (is (= ["ci"] (pairs g ":mode")))
      (is (= ["nido-b-code"] (pairs g ":code-volume")))
      (is (empty? (pairs g "--label"))))))

(deftest every-container-of-the-clutch-reads-the-runtimes-cgroup-tree-and-only-read-only
  ;; review3 #7: admission runs in whichever container a verb runs in, and judges the runtime's
  ;; pressure only where it reads the runtime's tree, not its own container's
  (let [bind "type=bind,src=/sys/fs/cgroup,dst=/nido/host-cgroup,readonly"
        has? #(some #{bind} (pairs % "--mount"))]
    (doseq [r runtime/roles]
      (is (has? (runtime/role-argv settings r)) (str r)))
    (is (has? (runtime/upgrader-argv settings {:id "u1" :dir "/opt/nido/src"})) "the upgrader")
    (is (has? (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "s1" :opts {}})) "a verb container")))

(deftest what-holds-the-clutchs-credentials-says-so-and-nothing-else-does
  ;; `vcs-guard/holds-secrets?` reads NIDO_SECRETS: where it is set, no program a repository names runs
  (let [marked? #(boolean (some #{"NIDO_SECRETS=/nido/secrets"} (pairs % "-e")))
        mounts? #(boolean (some (fn [m] (str/includes? m "src=nido-b-secrets,")) (pairs % "--mount")))]
    (doseq [[what argv] (concat (for [r runtime/roles] [r (runtime/role-argv settings r)])
                                [[:setup (#'runtime/setup-argv settings)]
                                 [:upgrader (runtime/upgrader-argv settings {:id "u1"})]
                                 [:maker (runtime/upgrader-argv settings {:id "u1" :make true})]])]
      (is (mounts? argv) (str what))
      (is (marked? argv) (str what)))
    (doseq [[what argv] [[:verb (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "s1" :opts {}})]
                         [:data (#'runtime/data-argv settings "u1" ["true"] 1000)]
                         [:job (container/run-argv {:id "nido-ctr-0123456789abcdef" :caps {} :user "501:20" :clutch "b"
                                                    :volumes (:volumes settings) :image "nido:one"}
                                                   ["true"] {:dir "/nido/code/p" :env {"NIDO_SECRETS" "/nido/secrets"}})]
                         [:session (session-container/run-argv {:clutch "b" :project "p" :session "s" :worktree "/nido/code/w" :user "501:20"
                                                                :volumes (:volumes settings) :image "i" :env {} :script "true"})]]]
      (is (not (mounts? argv)) (str what))
      (is (not-any? #(str/includes? % "NIDO_SECRETS") (pairs argv "-e")) (str what)))))

(deftest a-jvm-started-from-a-read-only-image-names-no-alias
  ;; its classpath is computed when the image is built, for deps.edn as it stands
  ;; (resources/runtime/release.Dockerfile): an alias would be another, written where nothing can be
  (doseq [[what argv] {:core (runtime/role-argv settings :core) :setup (#'runtime/setup-argv settings)}]
    (is (some #{"--read-only"} argv) (str what))
    (is (= "-M" (first (remove #(str/starts-with? % "-J") (rest (drop-while (complement #{"clojure"}) argv))))) (str what))))

(defn- fake-runtime
  "A runtime holding the clutch's role containers on image `image`, as a bounded call: it answers
   inspect, image inspect, stop, rename, rm, start and run, and records every argv it was handed."
  [image]
  (let [ctrs (atom (into {} (for [r runtime/roles
                                  :let [argv (runtime/role-argv (assoc settings :image image) r)]]
                              [(get (runtime/names "b") r)
                               {:image image :running true
                                :labels (into {} (map #(str/split % #"=" 2)) (pairs argv "--label"))}])))
        log  (atom [])
        call (fn [argv _]
               (swap! log conj argv)
               (let [[_ verb & more] argv]
                 (case verb
                   "inspect" (if-let [c (get @ctrs (last argv))]
                               {:exit 0 :out (json/generate-string [{"Config" {"Image" (:image c) "Labels" (:labels c) "User" (:user c)}
                                                                     "Image" (:image c)
                                                                     "State" {"Running" (:running c)}}])}
                               {:exit 1 :err "Error: No such container"})
                   "logs"    {:exit 0 :out (get-in @ctrs [(last argv) :said] "")}
                   "image"   (let [img (last argv)
                                       id  (or (get ids img) (some (fn [[_ i]] (when (or (= img i) (= img (str "nido-pin:" (subs i 7)))) i)) ids))]
                                   (cond (= "tag" (nth argv 2 nil)) {:exit 0}
                                         id {:exit 0 :out (str id "\n")}
                                         :else {:exit 1 :err "Error: No such image"}))
                   "stop"    (do (swap! ctrs assoc-in [(last argv) :running] false) {:exit 0})
                   "rename"  (let [[from to] (take-last 2 argv)]
                               (swap! ctrs #(-> % (assoc to (get % from)) (dissoc from))) {:exit 0})
                   "exec"    {:exit (if (get-in @ctrs [(some (set (keys @ctrs)) argv) :running]) 0 1)}
                   "rm"      (do (swap! ctrs dissoc (last argv)) {:exit 0})
                   "start"   (do (swap! ctrs assoc-in [(last argv) :running] true) {:exit 0})
                   "run"     (cond
                               (some #{"key"} argv)
                               (:key-answer (meta @ctrs) {:exit 0 :out "ssh-ed25519 AAAA nido-b-signing\n"})
                               ;; what a release says its core folds: the same of each, unless a test says
                               (some #{"cat"} argv)
                               {:exit 0 :out (pr-str (merge {:nido.core.store/format {:writes 1 :reads 1} :sources '{a "1"} :pins "p"}
                                                             (get (:folds (meta @ctrs)) (nth argv (- (count argv) 2)) {:job-step [:ended]})))}
                               :else
                               (let [n (first (pairs argv "--name"))
                                   img (first (drop-while #(not (re-find #"^(nido:|sha256:)" %)) (drop 2 argv)))]
                               (swap! ctrs assoc n {:image img :running true
                                                    ;; a gate says it serves as it starts, unless
                                                    ;; its release cannot (`:mute` images)
                                                    :said (when-not (contains? (:mute (meta @ctrs)) img)
                                                            (if (= "nido-b-signer" n) "nido signer: serving SHA256:x" "nido gate: clutch on 2375"))
                                                    :labels (into {} (map #(str/split % #"=" 2)) (pairs argv "--label"))})
                               {:exit 0}))
                   {:exit 0})))]
    {:ctrs ctrs :log log :call call}))

(def ^:private core-labels
  "The labels a core of the clutch carries, which say what it was brought up with."
  (into {} (map #(str/split % #"=" 2)) (pairs (runtime/role-argv settings :core) "--label")))

(def ^:dynamic *aside* nil)

(defmacro ^:private with-aside [& body]
  `(let [d# (str (fs/create-temp-dir {:prefix "aside"}))]
     (try (with-redefs [runtime/aside-file (constantly (str d# "/aside.edn"))]
            (binding [*aside* (str d# "/aside.edn")] ~@body))
          (finally (fs/delete-tree d#)))))

(defn- upgrade [call serves?]
  (runtime/upgrade! call {:clutch "b" :image "nido:two" :serving? (fn [tag _] (serves? tag))
                          :others-serve (constantly nil) :log (fn [_])}))

(defn- recover
  "Recover the clutch whose core, intake and dashboard all serve again."
  [call]
  (runtime/recover! call {:clutch "b" :serving? (constantly true) :others-serve (constantly nil)}))

(deftest an-upgrade-keeps-the-new-release-only-once-it-serves
  (with-aside
  (testing "it serves: every role runs the new image under its own name, none set aside"
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
          r (upgrade call #{"two"})]
      (is (= "two" (:live r)) (pr-str r))
      (is (= "replaced" (:cli r)))
      (is (= #{"nido-b-core" "nido-b-intake" "nido-b-dashboard" "nido-b-cli"} (set (keys @ctrs))))
      (is (every? #(= (pinned "nido:two") (:image %)) (vals @ctrs)) "by its content id, never the tag")
      (is (every? #(= "two" (get-in % [:labels "nido.release"])) (vals @ctrs)) "named by its release")
      (is (not-any? #(some #{"nido-ctr-0123456789abcdef"} %) @log) "a Job's container is never touched")))
  (testing "the new core does not serve: it is removed and the old one is back under its name"
    (let [{:keys [ctrs call]} (fake-runtime "nido:one")
          r (upgrade call #{"one"})]
      (is (= {:restored "one"} (select-keys r [:restored])) (pr-str r))
      (is (str/includes? (:why r) "did not serve"))
      (is (= #{"nido-b-core" "nido-b-intake" "nido-b-dashboard" "nido-b-cli"} (set (keys @ctrs))))
      (is (every? #(and (= "nido:one" (:image %)) (:running %)) (vals @ctrs)))))
  (testing "the image is not there: refused before anything is stopped"
    (let [{:keys [call log]} (fake-runtime "nido:one")
          call' (fn [argv o] (if (and (= "image" (second argv)) (= "nido:two" (last argv))) {:exit 1 :err "no such image"} (call argv o)))
          r (upgrade call' #{"two"})]
      (is (:refused r))
      (is (not-any? #(= "stop" (second %)) @log))))
  (is (not (fs/exists? *aside*)) "nothing is left recorded set aside once a verdict is in")))

(deftest a-cli-that-is-neither-replaced-nor-put-back-is-not-said-to-be-kept
  (with-aside
    (let [run (fn [broken]
                (let [{:keys [call]} (fake-runtime "nido:one")]
                  (upgrade (fn [argv o] (if (broken argv) {:exit 1 :err "disk full"} (call argv o))) #{"two"})))
          run?    #(and (= "run" (second %)) (some #{"nido-b-cli"} %))
          rename? #(= ["rename" "nido-b-cli-prev" "nido-b-cli"] (vec (take-last 3 %)))]
      (is (re-find #"^the previous cli was kept" (:cli (run run?))))
      (is (re-find #"could not be put back" (:cli (run (some-fn run? rename?))))))))

(deftest an-upgrade-cut-off-is-put-back-by-whoever-finds-it
  (with-aside
    (testing "cut off after the core was set aside and before the new one ran"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
        ;; what a kill of the upgrader between its rename and its run leaves
        (swap! ctrs #(-> % (dissoc "nido-b-core") (assoc "nido-b-core-prev" {:image "nido:one" :running false :labels {}})))
        (spit *aside* (pr-str {:old "nido:one" :new "nido:two" :roles [:core]}))
        (is (= [true true] ((juxt :again? #(boolean (re-find #"cut off .* put back now" (str (:refused %))))) (upgrade call #{"one"})))
            "no upgrade starts over one cut off: the upgrader puts it back instead")
        (is (= {:image "nido:one" :running true} (select-keys (get @ctrs "nido-b-core") [:image :running])))
        (is (not (contains? @ctrs "nido-b-core-prev")))
        (is (not (fs/exists? *aside*)))
        (is (= {:none true} (recover call)))))
    (testing "cut off after the stop and before the rename: the old container is started again"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
        (swap! ctrs assoc-in ["nido-b-intake" :running] false)
        (spit *aside* (pr-str {:old "nido:one" :new "nido:two" :roles [:intake]}))
        (is (= {:recovered [:intake]} (recover call)))
        (is (= {:image "nido:one" :running true} (select-keys (get @ctrs "nido-b-intake") [:image :running])))))))

;; r2-core B4: every point an upgrade can be cut off at, put back as the release before it ran
(deftest an-upgrade-cut-off-at-any-point-leaves-the-release-before-it-serving
  (with-aside
    (testing "recorded set aside, before the stop: the container under its name is kept, never removed"
      (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
        (spit *aside* (pr-str {:old "nido:one" :new (pinned "nido:two") :roles [:core]}))
        (is (= {:recovered [:core]} (recover call)))
        (is (= {:image "nido:one" :running true} (select-keys (get @ctrs "nido-b-core") [:image :running])))
        (is (not-any? #(= ["docker" "rm" "-f" "nido-b-core"] %) @log) "no -prev, so nothing under the name is removed")
        (is (not (fs/exists? *aside*)))))
    (testing "the new release ran under the name: it is removed and the kept one is back"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
        (swap! ctrs #(-> % (assoc "nido-b-core-prev" (assoc (get % "nido-b-core") :running false))
                         (assoc-in ["nido-b-core" :image] (pinned "nido:two"))))
        (spit *aside* (pr-str {:old "nido:one" :new (pinned "nido:two") :roles [:core]}))
        (is (= {:recovered [:core]} (recover call)))
        (is (= {:image "nido:one" :running true} (select-keys (get @ctrs "nido-b-core") [:image :running])))
        (is (not (contains? @ctrs "nido-b-core-prev")))))
    (testing "cut while intake was replaced: intake and the core already replaced are both put back"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
        (swap! ctrs #(-> % (assoc "nido-b-core-prev" (assoc (get % "nido-b-core") :running false))
                         (assoc-in ["nido-b-core" :image] (pinned "nido:two"))
                         (assoc "nido-b-intake-prev" (assoc (get % "nido-b-intake") :running false))
                         (dissoc "nido-b-intake")))
        (spit *aside* (pr-str {:old "nido:one" :new (pinned "nido:two") :roles [:core :intake]}))
        (is (= {:recovered [:core :intake]} (recover call)))
        (is (every? #(and (= "nido:one" (:image %)) (:running %)) (vals @ctrs)))
        (is (= #{"nido-b-core" "nido-b-intake" "nido-b-dashboard" "nido-b-cli"} (set (keys @ctrs))))))
    (testing "a role gone altogether — neither it nor a -prev — is started again on the old release"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
        (swap! ctrs dissoc "nido-b-dashboard")
        (spit *aside* (pr-str {:old (pinned "nido:one") :old-release "one" :new (pinned "nido:two") :roles [:dashboard]}))
        (is (= {:recovered [:dashboard]} (recover call)))
        (is (= (pinned "nido:one") (get-in @ctrs ["nido-b-dashboard" :image])))
        (is (= "one" (get-in @ctrs ["nido-b-dashboard" :labels "nido.release"])))))
    (testing "a dashboard a dashboard-only move left on its own release, gone altogether, comes back on
              that release — the record names what each role ran (core N4, round 6)"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
        (swap! ctrs dissoc "nido-b-dashboard")
        (spit *aside* (pr-str {:old (pinned "nido:one") :old-release "one" :new (pinned "nido:two") :roles [:dashboard]
                               :by-role {:dashboard {:old (pinned "nido:dash") :old-release "dash"}}}))
        (is (= {:recovered [:dashboard]} (recover call)))
        (is (= (pinned "nido:dash") (get-in @ctrs ["nido-b-dashboard" :image])))
        (is (= "dash" (get-in @ctrs ["nido-b-dashboard" :labels "nido.release"])))))
    (testing "decided and cut before the kept one was removed: the record is settled, so the new release
              stays and the stale -prev is removed rather than put back"
      (let [{:keys [ctrs call]} (fake-runtime "nido:two")]
        (swap! ctrs assoc "nido-b-core-prev" {:image "nido:one" :running false :labels {}})
        (is (= {:none true} (recover call)))
        (is (= "nido:two" (get-in @ctrs ["nido-b-core" :image])) "the release that serves is never removed")
        (is (not (contains? @ctrs "nido-b-core-prev")))
        (is (:live (runtime/upgrade! call {:clutch "b" :image "nido:one" :serving? (fn [_ _] true)
                                           :others-serve (constantly nil) :log (fn [_])}))
            "and it no longer refuses the next upgrade")))
    (testing "a decided upgrade settles its record before it removes what it kept"
      (let [{:keys [call]} (fake-runtime "nido:one")
            order (atom [])
            call' (fn [argv o]
                    (when (and (= "rm" (second argv)) (str/ends-with? (str (last argv)) "-prev"))
                      (swap! order conj [:rm (last argv) (some-> (runtime/aside-file) fs/exists?)
                                         (some-> (runtime/aside-file) (#(when (fs/exists? %) (slurp %))))]))
                    (call argv o))]
        (upgrade call' #{"two"})
        (is (seq @order))
        (doseq [[_ n _ text] @order]
          (let [role (keyword (second (re-find #"nido-b-(\w+)-prev" n)))]
            (is (not (some-> text read-string :roles set (contains? role)))
                (str n " is removed only once its role is no longer recorded set aside"))))))))

(deftest what-a-core-may-write-that-another-cannot-read-is-named
  (let [fmt {:nido.core.store/format {:writes 2 :reads 3}}
        of  (fn [old new] (runtime/unfoldable (merge fmt old) (merge fmt new)))]
    (is (nil? (of {:job-step [:ended :asked]} {:job-step [:ended]})) "fewer")
    (is (nil? (of {:job-step [:ended]} {:job-step [:ended] :new-family [:x]})) "a family unknown folds to nothing")
    (is (= "job-step brand-new, ws-lifecycle parked"
           (of {:job-step [:ended] :ws-lifecycle []} {:ws-lifecycle [:parked] :job-step [:brand-new :ended]}))))
  (is (string? (runtime/unfoldable nil {:job-step []})))
  (is (string? (runtime/unfoldable {:job-step []} nil)))
  (is (string? (runtime/unfoldable {:job-step []} {:job-step []})) "a store format neither says is not read as the same one"))

(deftest a-core-is-not-put-back-over-a-store-it-may-not-open
  (let [run (fn [folds {:keys [serves others]}]
              (with-aside
                (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
                      said (atom [])
                      _ (swap! ctrs vary-meta assoc :folds folds)
                      r (runtime/upgrade! call {:clutch "b" :image "nido:two" :id "u1" :serving? (fn [t _] (serves t))
                                                :others-serve others :log #(swap! said conj %)})]
                  {:r r :ctrs @ctrs :said (str/join "\n" @said) :aside (fs/exists? *aside*) :log @log
                   :releases (some-> (when (fs/exists? (runtime/releases-file)) (slurp (runtime/releases-file))) read-string)})))
        newer {"nido:one" {:job-step [:ended]} (pinned "nido:two") {:job-step [:ended :brand-new]}}
        images (fn [ctrs] (update-vals ctrs :image))]
    (testing "nothing new: intake that does not serve takes the core back with it, and all serve again"
      (let [n (atom 0)
            {:keys [r ctrs]} (run {} {:serves (constantly true) :others (fn [_] (when (= 1 (swap! n inc)) "intake did not serve"))})]
        (is (= "one" (:restored r)))
        (is (= 2 @n) "asked again of the release put back")
        (is (every? #{"nido:one"} (vals (images ctrs))))))
    (testing "put back, and intake or the dashboard does not serve there either: that is not restored"
      (doseq [others [(constantly "intake did not serve") (fn [_] (throw (ex-info "no status file" {})))]]
        (let [{:keys [r ctrs said aside]} (run {} {:serves (constantly true) :others others})]
          (is (= "one" (:unrestored r)))
          (is (not (contains? r :restored)))
          (is (re-find #"the core serves one again, but .*(intake did not serve|no status file)" (:why r)) (pr-str r))
          (is (str/includes? (:why r) "run nido core:upgrade again") "and what to do")
          (is (not (str/includes? (:why r) "\n")) "one line, as the verdict is")
          (is (str/includes? said "waiting for the core, intake and the dashboard to serve"))
          (is (every? #{"nido:one"} (vals (images ctrs))) "every container is back all the same")
          (is (not aside)))))
    (testing "the core put back does not serve: the others are not waited for, and that is said"
      (let [asked (atom 0)
            {:keys [r]} (run {} {:serves (constantly false) :others (fn [_] (swap! asked inc) nil)})]
        (is (= "one" (:unrestored r)))
        (is (= 0 @asked))
        (is (str/includes? (:why r) "intake and the dashboard were not asked"))))
    (testing "a new value, and the core served: it stays, the others go back"
      (let [n (atom 0)
            {:keys [r ctrs said aside releases]} (run newer {:serves (constantly true)
                                                             :others (fn [_] (when (= 1 (swap! n inc)) "intake did not serve"))})]
        (is (str/includes? said "job-step brand-new") "said before anything is stopped")
        (is (= {:mixed "two" :others "one"} (select-keys r [:mixed :others])) (pr-str r))
        (is (str/includes? (:why r) "intake did not serve"))
        (is (= {"nido-b-core" (pinned "nido:two") "nido-b-intake" "nido:one" "nido-b-dashboard" "nido:one" "nido-b-cli" "nido:one"}
               (images ctrs)) "no container is left set aside")
        (is (every? :running (vals ctrs)))
        (is (not aside))
        (is (= (pinned "nido:two") (:current releases)))
        (is (= "one" (:dashboard-release releases)) "a bring-up starts the dashboard on the release it is on")))
    (testing "a store format the release that runs does not read: refused before anything is stopped"
      (let [k :nido.core.store/format
            {:keys [r ctrs]} (run {"nido:one" {:job-step [:ended] k {:writes 2 :reads 3}}
                                   (pinned "nido:two") {:job-step [:ended] k {:writes 4 :reads 4}}}
                                  {:serves (constantly true) :others (constantly nil)})]
        (is (re-find #"it writes store format 4, the running release reads none past 3" (:refused r)))
        (is (every? #{"nido:one"} (vals (images ctrs))))))
    (testing "a new value, and the core never served: as ever, all of it goes back"
      (let [{:keys [r ctrs]} (run newer {:serves #{"one"} :others (constantly nil)})]
        (is (= "one" (:restored r)))
        (is (every? #{"nido:one"} (vals (images ctrs))))))
    (testing "a new value and all serve: upgraded"
      (is (= "two" (:live (:r (run newer {:serves (constantly true) :others (constantly nil)}))))))
    (testing "cut off after the core served: the record names it no more, so a recovery leaves it"
      (with-aside
        (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
          (swap! ctrs vary-meta assoc :folds newer)
          (is (thrown? Error (runtime/upgrade! call {:clutch "b" :image "nido:two" :serving? (constantly true)
                                                     :others-serve (fn [_] (throw (Error. "killed"))) :log (fn [_])})))
          (is (= [:intake :dashboard] (:recovered (recover call))))
          (is (= (pinned "nido:two") (get-in @ctrs ["nido-b-core" :image]))))))))

(deftest a-release-is-kept-only-once-it-goes-on-from-its-readings
  (let [run (fn [why & {:keys [stands? from folds others] :or {stands? true others (constantly nil)}}]
              (with-aside
                (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
                      forgot (atom 0) asked (atom [])
                      _ (swap! ctrs vary-meta assoc :folds folds)
                      r (runtime/upgrade! call (cond-> {:clutch "b" :image "nido:two" :serving? (constantly true)
                                                        :others-serve others :log (fn [_])
                                                        :readings {:stands? (constantly stands?)
                                                                   :why (fn [tag]
                                                                          (swap! asked conj [tag (get-in @ctrs ["nido-b-intake" :image])])
                                                                          why)
                                                                   :forget! #(swap! forgot inc)}}
                                                 from (assoc :from from)))]
                  {:r r :forgot @forgot :asked @asked :images (set (map :image (vals @ctrs)))
                   :stopped? (boolean (some #(= "stop" (second %)) @log))})))]
    (testing "one that goes on from it is kept, asked before intake or the dashboard is replaced"
      (let [{:keys [r forgot asked images]} (run nil)]
        (is (= "two" (:live r)) (pr-str r))
        (is (= [["two" "nido:one"]] asked))
        (is (= [0 #{(pinned "nido:two")}] [forgot images]))))
    (testing "one that does not is put back with why, and its store stands as ready no longer"
      ;; the release put back is asked nothing of its own data: it is started again though that is gone
      (doseq [why ["release two had to make the board's data again" "release two could not open the board's data: it broke"
                   "release two did not say within 180 s whether it has the board's data"]]
        (is (= {:r {:restored "one" :why why} :forgot 1 :images #{"nido:one"}} (select-keys (run why) [:r :forgot :images])))))
    (testing "where the previous core may not be put back over what this one wrote, it goes on without"
      (let [{:keys [r forgot]} (run "release two had to make the board's data again"
                                    :folds {"nido:one" {:job-step [:ended]} (pinned "nido:two") {:job-step [:ended :brand-new]}})]
        (is (= ["two" 0] [(:live r) forgot]) (pr-str r))))
    (testing "nothing is stopped where it does not stand, or another upgrade moved the core since it was made"
      (doseq [[opts re unprepared?] [[[:stands? false] #"does not stand" true]
                                     [[:from "nido:zero"] #"another upgrade moved the services" nil]]]
        (let [{:keys [r stopped? images]} (apply run nil opts)]
          (is (re-find re (:refused r)))
          (is (= [true unprepared? false #{"nido:one"}] [(:again? r) (:unprepared? r) stopped? images])))))
    (is (= "two" (:live (:r (run nil :from "nido:one")))))))

;; [an-upgrade-that-waited-takes-no-service-back]: it looked at the core alone, so a dashboard a
;; Surface-only landing had moved while its data was made went back onto older code
(deftest an-upgrade-that-waited-takes-the-dashboard-back-no-more-than-the-core
  (let [run (fn [before! opts & [deaf]]
              (with-aside
                (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
                      _ (before! {:ctrs ctrs :call call})
                      _ (reset! log [])
                      was @ctrs
                      r (runtime/upgrade! (if deaf (deaf call) call)
                                          (merge {:clutch "b" :image "nido:dash" :serving? (constantly true)
                                                  :others-serve (constantly nil) :log (fn [_])} opts))]
                  {:r r :same? (= was @ctrs)
                   :stopped? (boolean (some #(#{"stop" "rename" "rm"} (second %)) @log))})))
        move!  (fn [{:keys [call]}]
                 (is (:live (runtime/upgrade-dashboard! call {:clutch "b" :image "nido:two" :dashboard-serves (constantly nil) :log (fn [_])}))))
        still  (fn [_])
        one    {:from "nido:one" :from-dashboard "nido:one"}
        two    (assoc one :from-dashboard (pinned "nido:two"))
        refused (fn [who] {:again? true :refused (str "another upgrade moved the services meanwhile (" who "); run it again")})]
    (testing "the dashboard moved alone meanwhile: nothing is stopped, and it says which moved"
      (is (= {:r (refused "the dashboard") :same? true :stopped? false} (run move! one))))
    (testing "so does one put back onto the core's meanwhile, and a core, or both, that moved"
      (is (= {:r (refused "the dashboard") :same? true :stopped? false} (run still two)))
      (is (= (refused "the core") (:r (run still (assoc one :from "nido:zero")))))
      (is (= (refused "the core and the dashboard") (:r (run move! (assoc one :from "nido:zero"))))))
    (testing "run again, it notes what the dashboard runs now, and goes on"
      (is (= "dash" (:live (:r (run move! two)))))
      (is (= "dash" (:live (:r (run still one))))))
    (testing "told of the core alone, or of neither, it asks nothing of the dashboard"
      (is (= "dash" (:live (:r (run move! {:from "nido:one"})))))
      (is (= "dash" (:live (:r (run move! {}))))))
    (testing "a dashboard that is stopped, gone or not read holds no upgrade back for ever"
      (let [stop! (fn [{:keys [ctrs]}] (swap! ctrs assoc-in ["nido-b-dashboard" :running] false))
            unread (fn [call] (let [asked (atom 0)]
                                (fn [argv o]
                                  (if (and (= ["inspect" "nido-b-dashboard"] [(second argv) (last argv)]) (= 1 (swap! asked inc)))
                                    {:exit 1 :err "Cannot connect to the Docker daemon"}
                                    (call argv o)))))]
        (is (= "dash" (:live (:r (run stop! one)))))
        (is (= "dash" (:live (:r (run still one unread)))))
        (is (= "dash" (:live (:r (run move! two unread)))) "what was recorded of its move stands in")
        (is (= (refused "the dashboard") (:r (run move! one unread)))))
      (with-aside
        (let [{:keys [ctrs call]} (fake-runtime "nido:one")
              noted #(runtime/dashboard-image call "b" "nido:one")]
          (is (= "nido:one" (noted)))
          (move! {:call call})
          (is (= (pinned "nido:two") (noted)))
          (swap! ctrs dissoc "nido-b-dashboard")
          (is (= (pinned "nido:two") (noted)) "gone, it is the one a bring-up starts it on"))))))

(deftest an-upgrade-cut-off-once-its-core-stays-is-told-as-it-is
  ;; r11-core 5: the recovery said "restored one" over a core on two, or, cut off before intake was
  ;; recorded, found no record and gave no verdict
  (let [newer {"nido:one" {:job-step [:ended]} (pinned "nido:two") {:job-step [:ended :brand-new]}}
        cut   (fn [killed-at]
                (with-aside
                  (let [{:keys [ctrs call]} (fake-runtime "nido:one")
                        said  (atom nil)
                        dead? (atom false)
                        call' (fn [argv o] (when (killed-at argv) (reset! dead? true) (throw (Error. "killed"))) (call argv o))]
                    (swap! ctrs vary-meta assoc :folds newer)
                    (is (thrown? Error (runtime/upgrade! call' {:clutch "b" :image "nido:two" :id "u1" :serving? (constantly true)
                                                                :others-serve (constantly nil) :log (fn [_])})))
                    (is @dead?)
                    (is (fs/exists? *aside*) "the record outlives the core's settling")
                    (with-redefs-fn {#'runtime/say-cut-off! (fn [id old kept ended] (reset! said (merge {:id id :old old :kept kept} ended)))}
                      #(recover call))
                    {:said @said :aside (fs/exists? *aside*) :images (update-vals @ctrs :image)
                     :releases (read-string (slurp (runtime/releases-file)))})))]
    (doseq [[what at] {"before intake was recorded" #(= ["rm" "-f" "nido-b-core-prev"] (rest %))
                       "while intake was replaced"  #(= ["rename" "nido-b-intake" "nido-b-intake-prev"] (rest %))}]
      (testing what
        (let [{:keys [said aside images releases]} (cut at)]
          (is (= {:id "u1" :old "one" :kept "two" :failed nil :unserved nil} said) "it is told that the core stays on two")
          (is (not aside))
          (is (= (pinned "nido:two") (images "nido-b-core")))
          (is (= #{"nido:one"} (set (vals (dissoc images "nido-b-core" "nido-b-core-prev")))))
          (is (= [(pinned "nido:two") "nido:one"] ((juxt :current :previous) releases)))
          (is (= "one" (:dashboard-release releases))))))
    (is (re-find #"MIXED.*core stays on two.*the cli, where your next verb runs, are on one"
                 (runtime/mixed-line {:mixed "two" :others "one" :why "w"})))))

;; Codex, upgrades 1: the core put back over a log the new release's core had written to refused it, and
;; the clutch was left with none
(defn- put-back-over
  "What `go` comes to, called with a fake runtime's call and checks where a core serves as `serves?` says of
   its release and of how often that one was asked, with `folds` for what each release says it folds: with
   the containers, the record, the verdict given and every release asked."
  [folds serves? {:keys [record ctrs-now others] :or {ctrs-now identity others (constantly nil)}} go]
  (with-aside
    (let [{:keys [ctrs call]} (fake-runtime "nido:one")
          asked (atom []) told (atom nil)]
      (swap! ctrs #(vary-meta (ctrs-now %) assoc :folds folds))
      (when record (spit *aside* (pr-str record)))
      (with-redefs-fn {#'runtime/say-cut-off! (fn [_ old kept ended] (reset! told (assoc ended :old old :kept kept)))}
        #(let [r (go call {:clutch "b" :others-serve others :log (fn [_])
                           :serving? (fn [t _] (swap! asked conj t) (serves? t (count (filter #{t} @asked))))})]
           {:r r :asked @asked :told @told :aside (fs/exists? *aside*) :running (every? :running (vals @ctrs))
            :images (update-vals @ctrs :image)
            :releases (when (fs/exists? (runtime/releases-file)) (read-string (slurp (runtime/releases-file))))})))))

(def ^:private writes-more
  {"nido:one" {:job-step [:ended]} (pinned "nido:two") {:job-step [:ended :brand-new]}})

(def ^:private core-on-two
  {"nido-b-core" (pinned "nido:two") "nido-b-intake" "nido:one" "nido-b-dashboard" "nido:one" "nido-b-cli" "nido:one"})

(def ^:private all-on-one (update-vals core-on-two (constantly "nido:one")))

(defn- cut-off-at-its-core
  "The containers as an upgrade leaves them that is killed while its new core starts."
  [ctrs]
  (-> ctrs (assoc "nido-b-core-prev" (assoc (get ctrs "nido-b-core") :running false))
      (assoc-in ["nido-b-core" :image] (pinned "nido:two"))))

(def ^:private cut-at-the-core
  {:record {:id "u1" :old "nido:one" :old-release "one" :new (pinned "nido:two") :new-release "two" :roles [:core]}
   :ctrs-now cut-off-at-its-core})

(deftest a-core-put-back-that-does-not-serve-gives-way-to-the-new-one
  (testing "by the upgrade itself: its core came to serve too late, and had written meanwhile"
    (let [{:keys [r asked aside images releases running]}
          (put-back-over writes-more (fn [t n] (and (= "two" t) (= 2 n))) {}
                         #(runtime/upgrade! %1 (assoc %2 :image "nido:two" :id "u1")))]
      (is (= {:mixed "two" :others "one"} (select-keys r [:mixed :others])) (pr-str r))
      (is (re-find #"two did not serve within.*the core one did not serve again" (:why r)))
      (is (= ["two" "one" "two"] asked))
      (is (= [core-on-two true false] [images running aside]) "one core, none set aside, nothing recorded")
      (is (= [(pinned "nido:two") "nido:one" "one"] ((juxt :current :previous :dashboard-release) releases)))))
  (testing "by the recovery of one cut off"
    (let [{:keys [r asked told aside images running]}
          (put-back-over writes-more (fn [t n] (and (= "two" t) (= 2 n))) cut-at-the-core runtime/recover!)]
      (is (= {:recovered [] :core "two"} r))
      (is (= ["two" "one" "two"] asked))
      (is (= {:old "one" :kept "two" :failed nil :unserved nil} (dissoc told :went-on)))
      (is (re-find #"the core one did not serve again" (:went-on told)))
      (is (= [core-on-two true false] [images running aside]))))
  (testing "and intake or the dashboard, asked once a core serves, is still said not to"
    (let [{:keys [r]} (put-back-over writes-more (fn [t n] (and (= "two" t) (< 1 n)))
                                     (assoc cut-at-the-core :others (constantly "intake wrote no heartbeat")) runtime/recover!)]
      (is (re-find #"intake wrote no heartbeat" (str (:unserved r)))))))

(deftest neither-core-serving-is-the-end-of-it-and-the-person-is-told-what-to-run
  (doseq [[what folds images-then] [["the new one stays where the old may not read the log" writes-more core-on-two]
                                    ["the old one where it reads all the new one writes" {} all-on-one]]
          [how opts go tries] [["the upgrade" {} #(runtime/upgrade! %1 (assoc %2 :image "nido:two" :id "u1")) ["two" "one" "two"]]
                               ["a recovery" cut-at-the-core runtime/recover! ["one" "two"]]]]
    (testing (str how ": " what)
      ;; where the old one may not read the log, a recovery asks the new one first
      (let [{:keys [r asked aside images running]} (put-back-over folds (constantly false) opts go)
            why (str (or (:unserved r) (:why r)))]
        (is (= (if (and (= how "a recovery") (seq folds)) (cons "two" tries) tries) asked) "one try each way")
        (is (not-any? #(contains? r %) [:restored :mixed :live]))
        (is (= [images-then true false] [images running aside]) "and nothing left recorded to be tried over again")
        (is (re-find #"the core one did not serve again.*two.* did not serve either" why) why)
        (is (str/includes? why "docker restart nido-b-core") "what to run, which needs no core that serves")
        (is (not (str/includes? why "then run nido core:upgrade again")) "which no core would answer")))))

(deftest a-new-core-nobody-could-ask-in-its-turn-stays-recorded
  ;; [a-core-put-back-stays-recorded-until-it-serves]: an answer that could not be had settled the record
  (doseq [[what folds] {"the old one may not read the log" writes-more "nothing says so" {}}
          [how opts go nth-of-two] [["the upgrade" {} #(runtime/upgrade! %1 (assoc %2 :image "nido:two" :id "u1")) 2]
                                    ["a recovery" cut-at-the-core runtime/recover! (if (seq folds) 2 1)]]]
    (testing (str how "; " what)
      (let [seen (atom nil)
            {:keys [r aside images running]}
            (put-back-over folds (fn [t n] (cond (= "one" t) false
                                                 (= n nth-of-two) (throw (ex-info "no answer" {}))
                                                 :else (< nth-of-two n)))
                           opts
                           (fn [call checks]
                             (reset! seen [(go call checks) (fs/exists? *aside*)])
                             (runtime/recover! call checks)))
            [first-r recorded?] @seen]
        (is (re-find #"could not be read: no answer.*stays recorded" (str (or (:unserved first-r) (:why first-r)))) (pr-str first-r))
        (is (true? recorded?) "what the next recovery needs")
        (is (= "two" (:core r)) (pr-str r))
        (is (= [core-on-two true false] [images running aside]))))))

(deftest a-new-core-that-does-not-start-leaves-the-old-one-in-its-place
  (let [{:keys [r images aside running]}
        (put-back-over writes-more (constantly false) cut-at-the-core
                       (fn [call checks]
                         (runtime/recover! (fn [argv o] (if (and (= ["run" "-d"] (take 2 (rest argv))) (some #{"nido-b-core"} argv))
                                                          {:exit 125 :err "daemon: no"} (call argv o)))
                                           checks)))]
    (is (re-find #"two.* could not be started.*daemon: no.*the next recovery tries it again" (str (:unserved r))) (pr-str r))
    (is (= [all-on-one true true] [images running aside]))))

(deftest a-new-core-that-could-not-be-started-is-tried-again-by-the-next-recovery
  ;; Codex: the record went with the refused start, so once Docker was well nothing recovered
  (let [first-refused (fn [call] (let [n (atom 0)]
                                   (fn [argv o] (if (and (= ["run" "-d"] (take 2 (rest argv))) (some #{"nido-b-core"} argv) (= (swap! n inc) 1))
                                                  {:exit 125 :err "daemon: no space left on device"} (call argv o)))))
        two-serves    (fn [t n] (and (= "two" t) (< 1 n)))]
    (testing "after a recovery"
      (let [{:keys [r aside images running]}
            (put-back-over writes-more two-serves cut-at-the-core
                           (fn [call checks]
                             (let [call (first-refused call)]
                               (is (:unserved (runtime/recover! call checks)))
                               (is (fs/exists? *aside*))
                               (runtime/recover! call checks))))]
        (is (= {:recovered [] :core "two"} r))
        (is (= [core-on-two true false] [images running aside]))))
    (testing "where the old one reads all the new one writes, nothing is left to try"
      (let [{:keys [r aside images]}
            (put-back-over {} (constantly false) cut-at-the-core (fn [call checks] (runtime/recover! (first-refused call) checks)))]
        (is (:unserved r))
        (is (not (str/includes? (:unserved r) "tries it again")))
        (is (= [all-on-one false] [images aside]))))
    (testing "and where no container could be read for how to start one"
      (let [{:keys [r aside]}
            (put-back-over writes-more (constantly false) cut-at-the-core
                           (fn [call checks] (with-redefs [runtime/settings-of (constantly nil)] (runtime/recover! call checks))))]
        (is (re-find #"no container of the clutch says how to start two" (str (:unserved r))))
        (is aside)))))

(deftest a-recovery-killed-as-the-new-core-takes-over-again-is-finished-by-the-next
  (doseq [[what killed-at] {"before it ran"            #(and (= ["run" "-d"] (take 2 (rest %))) (some #{"nido-b-core"} %))
                            "before the old one went"  #(= ["rm" "-f" "nido-b-core-prev"] (rest %))}]
    (testing what
      (let [{:keys [r told aside images running releases]}
            (put-back-over writes-more (fn [t n] (and (= "two" t) (< 1 n))) cut-at-the-core
                           (fn [call checks]
                             (is (thrown? Error (runtime/recover! (fn [argv o] (if (killed-at argv) (throw (Error. "killed")) (call argv o))) checks)))
                             (is (fs/exists? *aside*) "recorded, so the next one finds it")
                             (runtime/recover! call checks)))]
        (is (= [] (:recovered r)))
        (is (= "two" (:kept told)))
        (is (= [core-on-two true false] [images running aside]))
        (is (= (pinned "nido:two") (:current releases)))))))

(deftest a-core-put-back-stays-recorded-until-it-serves-or-gave-way
  ;; rb-gate, U1: the record went before the wait, so whoever was killed in it left a core that cannot read
  ;; the log, for good: the next recovery found nothing
  (let [killed-in-ones-wait (fn [checks] (assoc checks :serving? (fn [t ms] (if (= "one" t) (throw (Error. "killed")) ((:serving? checks) t ms)))))
        record #(select-keys (clojure.edn/read-string (slurp *aside*)) [:id :old :new :new-release :roles])
        whole  {:id "u1" :old "nido:one" :new (pinned "nido:two") :new-release "two" :roles [:core]}]
    (doseq [[what folds] {"the old one may not read the log" writes-more "nothing says so" {}}
            [how opts go served-from] [["the upgrade" {} #(runtime/upgrade! %1 (assoc %2 :image "nido:two" :id "u1")) 2]
                                       ["a recovery" cut-at-the-core runtime/recover! (if (seq folds) 2 1)]]]
      (testing (str how ", then its recovery, killed as they wait; " what)
        (let [{:keys [r aside images running]}
              (put-back-over folds (fn [t n] (and (= "two" t) (<= served-from n))) opts
                             (fn [call checks]
                               (is (thrown? Error (go call (killed-in-ones-wait checks))))
                               (is (= whole (record)))
                               (is (thrown? Error (runtime/recover! call (killed-in-ones-wait checks))))
                               (is (= whole (record)) "the same upgrade's, so its recoveries are counted on")
                               (runtime/recover! call checks)))]
          (is (= {:recovered [] :core "two"} r))
          (is (= [core-on-two true false] [images running aside])))))
    (testing "killed there every time, it is tried no more than its five times"
      (with-aside
        (let [{:keys [ctrs call]} (fake-runtime "nido:one") tries (atom 0) now (atom 0)]
          (swap! ctrs #(vary-meta (cut-off-at-its-core %) assoc :folds writes-more))
          (spit *aside* (pr-str (:record cut-at-the-core)))
          (with-redefs [runtime/now-ms (fn [] (swap! now + 300000))
                        runtime/upgrading? (constantly false)
                        runtime/start-upgrader! (fn [& _]
                                                  (swap! tries inc)
                                                  (is (thrown? Error (runtime/recover! call (killed-in-ones-wait {:clutch "b" :others-serve (constantly nil) :serving? (constantly false)}))))
                                                  {:started "x"})]
            (binding [*err* (java.io.StringWriter.)] (dotimes [_ 12] (runtime/recover-if-cut-off! call))))
          (is (= 5 @tries))
          (is (some? (runtime/recovery-given-up))))))
    (testing "a bring-up that puts it back has not seen it serve either"
      (with-aside
        (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
          (swap! ctrs #(-> % (assoc "nido-b-core-prev" (assoc (get % "nido-b-core") :running false)) (dissoc "nido-b-core")))
          (spit *aside* (pr-str (:record cut-at-the-core)))
          (is (some #(= {:name "nido-b-core" :did :put-back} %) (runtime/up! call (runtime/pinned-settings call settings))))
          (is (= [:core] (:roles (record)))))))))

(deftest a-new-core-that-serves-is-not-taken-down-for-one-that-may-not-read-its-log
  (testing "it stays at once, and what was set aside with it is put back"
    (let [{:keys [r asked aside images running told releases]}
          (put-back-over writes-more (constantly true)
                         {:record (update (:record cut-at-the-core) :roles conj :intake)
                          :ctrs-now #(-> (cut-off-at-its-core %) (assoc "nido-b-intake-prev" (assoc (get % "nido-b-intake") :running false))
                                         (assoc-in ["nido-b-intake" :image] (pinned "nido:two")))}
                         runtime/recover!)]
      (is (= {:recovered [:intake] :core "two"} r))
      (is (= #{"two"} (set asked)) "the old one is not tried")
      (is (= {:old "one" :kept "two" :failed nil :unserved nil} told))
      (is (= [core-on-two true false] [images running aside]))
      (is (= (pinned "nido:two") (:current releases)))))
  (testing "where the old one reads all it writes, the old one is put back"
    (let [{:keys [r asked images]} (put-back-over {} (constantly true) cut-at-the-core runtime/recover!)]
      (is (= [{:recovered [:core]} ["one"] all-on-one] [r asked images])))))

(deftest an-upgrade-that-could-not-put-one-container-back-tries-the-others
  (with-aside
    (let [{:keys [ctrs call]} (fake-runtime "nido:one")
          call' (fn [argv o] (if (= ["rename" "nido-b-intake-prev" "nido-b-intake"] (vec (rest argv)))
                               {:exit 1 :err "daemon: no"} (call argv o)))
          r (runtime/upgrade! call' {:clutch "b" :image "nido:two" :serving? (constantly true)
                                     :others-serve (constantly "the dashboard did not answer") :log (fn [_])})]
      (is (= "one" (:unrestored r)))
      (is (str/includes? (:why r) "putting back intake"))
      (is (= ["nido:one" "nido:one"] (map #(get-in @ctrs [% :image]) ["nido-b-core" "nido-b-dashboard"])))
      (is (= [:core :intake] (:roles (clojure.edn/read-string (slurp *aside*))))
          "what is still to be put back stays recorded, and the core, which nobody has seen serve"))))

(deftest a-put-back-that-threw-is-no-word-on-whether-the-previous-release-serves
  (let [run (fn [{:keys [role fails after? unread? others folds]}]
              (with-aside
                (let [{:keys [ctrs call]} (fake-runtime "nido:one")
                      n (str "nido-b-" (name role)) asked (atom 0) threw? (atom false)
                      _ (swap! ctrs vary-meta assoc :folds folds)
                      call' (fn [argv o]
                              (let [verb (second argv)]
                                (cond
                                  (and unread? @threw? (= "inspect" verb)) {:exit 1 :err "cannot connect"}
                                  (and (= [fails n] [verb (last argv)]) (not @threw?))
                                  (do (when after? (call argv o)) (reset! threw? true) {:exit 1 :err "lost connection"})
                                  (= "inspect" verb)
                                  (update (call argv o) :out
                                          #(some-> % (str/replace-first "{" (str "{\"Id\":" (pr-str (get-in @ctrs [(last argv) :image])) ","))))
                                  :else (call argv o))))
                      r (runtime/upgrade! call' {:clutch "b" :image "nido:two" :serving? (constantly true) :log (fn [_])
                                                 :others-serve (fn [_] (if (= 1 (swap! asked inc)) "no answer" others))})]
                  {:r r :asked @asked :images (update-vals @ctrs :image)
                   :aside (when (fs/exists? *aside*) (:roles (clojure.edn/read-string (slurp *aside*))))})))
        lost {:fails "start" :after? true}]
    (testing "started, the answer lost, and all serve: restored, the fault said, nothing left recorded"
      (doseq [role [:core :intake :dashboard]]
        (let [{:keys [r asked images aside]} (run (assoc lost :role role))]
          (is (= "one" (:restored r)) (pr-str r))
          (is (str/includes? (str (:why r)) (str "putting back " (name role) ": ")))
          (is (= [2 nil] [asked aside]))
          (is (every? #{"nido:one"} (vals images))))))
    (testing "asked, and it does not serve: that is why, and it stays recorded"
      (let [{:keys [r asked aside]} (run (assoc lost :role :intake :others "intake is silent"))]
        (is (= "one" (:unrestored r)))
        (is (str/includes? (:why r) "the core serves one again, but intake is silent"))
        (is (= [2 [:intake]] [asked aside]))))
    (testing "not back, or nobody could look: nothing is asked, since the new one could answer"
      (doseq [[more said] {{} "intake does not serve: it is not back under its name"
                           {:unread? true} "intake could not be asked: whether it is back could not be read"}]
        (let [{:keys [r asked aside]} (run (merge {:role :intake :fails "rm"} more))]
          (is (= "one" (:unrestored r)))
          (is (str/includes? (:why r) said) (:why r))
          (is (= 1 asked))
          (is (some #{:intake} aside)))))
    (testing "where the core stays, the same of the two put back"
      (let [newer {"nido:one" {:job-step [:ended]} (pinned "nido:two") {:job-step [:ended :brand-new]}}]
        (let [{:keys [r asked aside]} (run (assoc lost :role :intake :folds newer))]
          (is (= {:mixed "two" :others "one"} (select-keys r [:mixed :others])))
          (is (str/includes? (:why r) "putting back intake: "))
          (is (not (str/includes? (:why r) "and on one again")) "neither is named as not serving")
          (is (= [2 nil] [asked aside])))
        (let [{:keys [r asked aside]} (run {:role :intake :fails "rm" :folds newer})]
          (is (str/includes? (:why r) "and on one again, intake does not serve: it is not back"))
          (is (= [1 [:intake]] [asked aside])))))))

(deftest a-recovery-says-restored-only-once-all-three-serve
  (let [verdict (fn [record checks]
                  (with-aside
                    (let [{:keys [ctrs call]} (fake-runtime "nido:one")
                          told (atom nil)]
                      (when (some #{:core} (:roles record))
                        (swap! ctrs #(-> % (assoc "nido-b-core-prev" (assoc (get % "nido-b-core") :running false)) (dissoc "nido-b-core"))))
                      (spit *aside* (pr-str record))
                      (with-redefs-fn {#'runtime/say-cut-off! (fn [_ old kept ended] (reset! told (assoc ended :old old :kept kept)))}
                        #(assoc (runtime/recover! call (merge {:clutch "b"} checks)) :told @told :aside (fs/exists? *aside*))))))
        cut {:id "u1" :old "nido:one" :old-release "one" :new "nido:two" :roles [:core]}]
    (testing "all three serve"
      (let [r (verdict cut {:serving? #(do %2 (= "one" %1)) :others-serve (constantly nil)})]
        (is (= {:old "one" :kept nil :failed nil :unserved nil} (:told r)))
        (is (not (contains? r :unserved)))))
    (testing "one does not, or nobody could ask"
      (doseq [[checks re] {{:serving? (constantly false) :others-serve (constantly nil)} #"the core one did not serve again"
                           {:serving? (constantly true) :others-serve (constantly "intake wrote no heartbeat")} #"serves one again, but intake wrote no heartbeat"
                           {} #"was not asked"}]
        (let [r (verdict cut checks)]
          (is (= [:core] (:recovered r)) "its containers are back all the same")
          (is (re-find re (str (:unserved r))))
          (is (re-find re (str (:unserved (:told r)))))
          (is (= (nil? (:serving? checks)) (:aside r)) "one nobody could ask stays recorded, for another recovery"))))
    (testing "the dashboard alone was moved: the core is asked for as the release it runs, not the dashboard's"
      (is (not (contains? (verdict (assoc cut :roles [:dashboard] :old "nido:dash" :old-release "dash")
                                   {:serving? #(do %2 (= "one" %1)) :others-serve (constantly nil)})
                          :unserved))))))

(deftest a-cut-off-upgrades-verdict-is-one-its-readers-know
  (let [said #'runtime/cut-off-line]
    (is (= "core upgrade REFUSED — it was cut off — restored one" (said "one" nil nil)))
    (is (= "core upgrade FAILED — it was cut off, and intake is silent — previous one not restored"
           (said "one" nil {:unserved "intake is silent"})))
    (is (= "core upgrade FAILED — it was cut off, and no; the core stays on two — previous one not restored"
           (said "one" "two" {:failed "no"})))
    (is (re-find #"^core upgrade MIXED — it was cut off once its core had served; and intake is silent — the core stays on two"
                 (said "one" "two" {:unserved "intake is silent"})))))

(deftest a-core-that-does-not-serve-is-said-with-the-end-of-its-log
  (with-aside
    (let [{:keys [call]} (fake-runtime "nido:one")
          call' (fn [argv o] (if (= ["logs" "nido-b-core"] [(second argv) (last argv)])
                               {:exit 0 :out "nido core: the store refused: No matching clause: :brand-new\n"} (call argv o)))
          r (runtime/upgrade! call' {:clutch "b" :image "nido:two" :serving? (constantly false) :others-serve (constantly nil) :log (fn [_])})]
      (is (= "one" (:unrestored r)))
      (is (= 3 (count (re-seq #"No matching clause: :brand-new" (:why r)))) "the new one's, the previous one's, and the new one's again"))))

(deftest a-bring-up-starts-nothing-from-an-image-a-tag-names
  (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
    (reset! ctrs {})
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"never from \"nido:one\"" (runtime/up! call settings)))
    (is (thrown? clojure.lang.ExceptionInfo (runtime/ensure-signer! call settings)))
    (is (= [] @log) "nothing was asked of the runtime")
    (is (= {:image (pinned "nido:one") :release "one"} (select-keys (runtime/pinned-settings call settings) [:image :release])))
    (is (= "r1" (:release (runtime/pinned-settings call (assoc settings :image (pinned "nido:one") :release "r1")))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no image nido:none" (runtime/pinned-settings call (assoc settings :image "nido:none"))))))

(deftest no-clutch-is-made-beside-one-whose-name-extends-its-own-or-is-extended-by-it
  ;; a container of the shorter one could make or mount a volume named as the longer one's, before that
  ;; one is there and until a gate has read of it
  (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
        s     (runtime/pinned-settings call settings)
        nets  (atom [])
        call' (fn [argv o] (let [res (call argv o)]
                             (if (= ["network" "ls"] (take 2 (rest argv)))
                               (if-let [ns @nets] {:exit 0 :out (str/join "\n" (map #(str/join "\t" %) ns))} {:exit 1 :err "no answer"})
                               res)))
        refused (fn [f held]
                  (reset! ctrs {}) (reset! nets held) (reset! log [])
                  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))
        made  #(filter (fn [[_ a b]] (or (#{"run" "start"} a) (= "create" b))) @log)]
    (doseq [[what f] {"a bring-up" #(runtime/up! call' s)
                      "an import's first step" #(runtime/settled-zone call' s)
                      "its signing key" #(runtime/ensure-signer! call' s)}]
      (testing what
        (doseq [[held other] {[["nido-b-c" "b-c"]] "b-c", [["nido-b-c-api" "b-c"] ["nido-z" "z"]] "b-c"}]
          (is (str/includes? (str (refused f held)) (str "clutch b cannot stand beside clutch " other)))
          (is (empty? (made)) "nothing was made"))
        (testing "nor where the runtime does not say which clutches it has"
          (is (string? (refused f nil)))
          (is (empty? (made))))
        (testing "a pair that stands is told so, and what runs is left"
          (is (re-find #"Both are on this runtime already" (str (refused f [["nido-b" "b"] ["nido-b-c" "b-c"]]))))
          (is (not-any? #(#{"rm" "stop"} (second %)) @log)))
        (testing "its own networks, a clutch of another name, and a network that only carries a label stop nothing"
          (is (nil? (refused f [["nido-b" "b"] ["nido-b-api" "b"] ["nido-bc" "bc"] ["theirs" "b-c"]]))))))
    (testing "the longer one beside the shorter"
      (is (str/includes? (str (refused #(runtime/up! call' (assoc s :clutch "b-c")) [["nido-b" "b"]]))
                         "clutch b-c cannot stand beside clutch b:"))
      (is (empty? (made))))))

(deftest intake-leaves-the-core-to-an-upgrade-that-runs
  (with-aside
    (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
      (spit *aside* (pr-str {:old "nido:one" :roles [:core]}))
      (swap! ctrs #(-> % (assoc "nido-b-core-prev" (assoc (get % "nido-b-core") :running false)) (dissoc "nido-b-core")
                       (assoc "nido-b-upgrade" {:image "nido:one" :running true :labels {}})))
      (is (nil? (runtime/restore-cut-off-core! call "b")))
      (is (not (contains? @ctrs "nido-b-core"))))))

(def ^:private not-gone
  "Answers that say of a container neither that it is there nor that it is gone."
  {"refused"  {:exit 1 :err "Error response from daemon: nido gate: container x is not one the gate acts on"}
   "not read" {:exit 1 :err "Error response from daemon: nido gate: container x could not be read, so nothing was done to it: the runtime answered 500"}
   "unanswered" {:exit -1 :timed-out true :err ""}})

(deftest an-inspect-takes-for-gone-only-what-the-runtime-says-it-does-not-hold
  (doseq [err ["Error: No such container: x" "Error response from daemon: No such container: x" "Error: No such object: x"]]
    (is (nil? (runtime/inspect (fn [_ _] {:exit 1 :err err}) "x")) err))
  (doseq [[what res] not-gone]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inspecting x" (runtime/inspect (fn [_ _] res) "x")) what)))

(defn- deaf-to
  "`call`, but that every argv `about?` picks is answered `res`."
  [call about? res]
  (fn [argv o] (if (about? (vec argv)) res (call argv o))))

(defn- inspects? [n] (fn [argv] (= ["inspect" n] [(second argv) (last argv)])))

(def ^:private unread
  "What an image inspect answers where it says neither what the image is nor that there is none."
  {"not read" {:exit 1 :err "Error response from daemon: nido gate: the image could not be read"}
   "no daemon" {:exit 1 :err "Cannot connect to the Docker daemon"}
   "unanswered" {:exit -1 :timed-out true :err ""}})

(deftest a-recorded-image-is-none-only-where-the-runtime-says-it-holds-none
  (let [recs (str (fs/create-temp-dir)) id (pinned "nido:one")]
    (try
      (binding [runtime/*image-records* recs]
        (is (nil? (runtime/recorded-image (fn [& _] (throw (ex-info "asked" {}))) "nido-ref:x")) "none recorded: nothing is asked")
        (runtime/record-image! "nido-ref:x" id)
        (is (= id (runtime/recorded-image (fn [_ _] {:exit 0 :out id}) "nido-ref:x")))
        (doseq [err ["Error: No such image: x" "Error response from daemon: No such image: x"]]
          (is (nil? (runtime/recorded-image (fn [_ _] {:exit 1 :err err}) "nido-ref:x")) err))
        (doseq [[what res] unread]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read" (runtime/recorded-image (fn [_ _] res) "nido-ref:x")) what))
        (is (= id (runtime/recorded-image (fn [_ _] {:exit 0 :out id}) "nido-ref:x")) "and the record stands"))
      (finally (fs/delete-tree recs)))))

(deftest an-upgrade-recovers-one-cut-off-before-it-looks-for-anything-of-its-own
  ;; [upgrade-refuses-before-it-stops]: an unreadable core refused it, with the cut-off one left as it was
  (doseq [[what res] not-gone]
    (with-aside
      (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
            asked (atom 0)
            once  (fn [argv o] (if (and (= ["inspect" "nido-b-core"] [(second argv) (last argv)]) (= 1 (swap! asked inc))) res (call argv o)))
            left  #(do (swap! ctrs cut-off-at-its-core) (spit *aside* (pr-str (:record cut-at-the-core))))]
        (left)
        (let [r (upgrade once #{"one" "two"})]
          (is (re-find #"earlier upgrade was cut off" (str (:refused r))) (str what ": " (pr-str r)))
          (is (not-any? #(= ["image" "nido:two"] [(second %) (last %)]) @log) "it does not look for its own image"))
        (testing "and with the core read, but its image gone"
          (left)
          (let [r (upgrade call #{"one" "two"})]
            (is (re-find #"put back now" (str (:refused r))))
            (is (true? (:put-back? r)) "which stopped and started containers")))
        (is (not (fs/exists? *aside*)))))))

(deftest a-bring-up-that-cannot-read-what-it-goes-by-makes-and-starts-nothing
  (doseq [[what res] not-gone
          n ["nido-b-upgrade" "nido-b-core"]]
    (with-aside
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")
            pin  (runtime/pinned-settings call settings)
            _    (swap! ctrs dissoc "nido-b-intake")
            was  @ctrs]
        (is (thrown? clojure.lang.ExceptionInfo (runtime/up! (deaf-to call (inspects? n) res) pin)) (str n " " what))
        (is (= was @ctrs) (str n " " what))))))

(deftest a-down-that-cannot-list-the-containers-removes-nothing
  (let [asked (atom [])]
    (is (thrown? clojure.lang.ExceptionInfo
                 (runtime/down! (fn [argv _] (swap! asked conj (second argv))
                                  (if (= "ps" (second argv)) {:exit 1 :err "Cannot connect to the Docker daemon"} {:exit 0 :out ""}))
                                settings true)))
    (is (= ["ps"] @asked))))

(deftest a-dashboards-recorded-release-stands-until-the-runtime-says-its-image-is-gone
  (with-aside
    (let [{:keys [call]} (fake-runtime "nido:one")
          two   {:image (pinned "nido:two") :release "two"}
          image (fn [argv] (= ["image" (:image two)] [(second argv) (last argv)]))]
      (spit (runtime/releases-file) (pr-str {:dashboard (:image two) :dashboard-release "two"}))
      (doseq [[what res] unread]
        (is (= two (runtime/dashboard-release (deaf-to call image res))) what))
      (is (nil? (runtime/dashboard-release (deaf-to call image {:exit 1 :err "Error: No such image: x"})))))))

(deftest an-upgrade-or-a-put-back-that-cannot-read-a-container-changes-nothing
  (doseq [[what res] not-gone]
    (with-aside
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")
            was   @ctrs
            deaf  (fn [n] (fn [argv o] (if (= ["inspect" n] [(second argv) (last argv)]) res (call argv o))))
            r     (upgrade (deaf "nido-b-core") (constantly true))]
        (is (re-find #"the running core could not be read" (str (:refused r))) (str what ": " (pr-str r)))
        (is (= was @ctrs) what)
        (testing "a -prev that cannot be read is not taken for none: what was set aside is put back"
          (let [r (upgrade (deaf "nido-b-core-prev") (constantly true))]
            (is (not (:live r)) (str what ": " (pr-str r)))
            (is (every? #(= "nido:one" (:image %)) (vals @ctrs)) what)))
        (testing "intake renames nothing over a core it could not read"
          (reset! ctrs (assoc was "nido-b-core-prev" (assoc (get was "nido-b-core") :running false)))
          (spit *aside* (pr-str {:old "nido:one" :roles [:core]}))
          (is (thrown? clojure.lang.ExceptionInfo (runtime/restore-cut-off-core! (deaf "nido-b-core") "b")) what)
          (is (contains? @ctrs "nido-b-core-prev") what))))))

(deftest an-upgrader-ends-by-itself-before-anyone-stops-waiting-for-it
  (let [argv  (runtime/upgrader-argv settings {:id "u1"})
        [t k grace secs next] (drop-while #(not= "timeout" %) argv)]
    (is (= ["timeout" "-k" "30" "bb"] [t k grace next]) "from its start, by itself: no living core is needed")
    (is (= runtime/upgrade-limit-ms (* 1000 (parse-long secs))))
    (is (= (into argv [":recover" "true"]) (runtime/upgrader-argv settings {:id "u1" :recover true}))
        "a recovery's the same but for its last two words, which say it is one")
    (is (<= (* 5 60 1000) (- runtime/upgrade-wait-ms runtime/upgrade-limit-ms)))
    (is (< runtime/upgrade-wait-ms (policy/of [:landing :upgrade-budget-ms])) "the landing's own Job outlives its wait")))

(deftest what-an-upgrade-goes-onto-is-made-in-containers-of-their-own
  (let [history {:volume "h" :dst "/x"}
        mounts  #(pairs % "--mount")
        maker   (runtime/upgrader-argv settings {:id "u1" :image "sha256:n" :from "sha256:o" :make true})
        data    (runtime/data-argv (assoc settings :image "sha256:n") "u1" ["clojure" "-M" "x"] 60000)]
    (testing "the maker: under a name that is no upgrade's, ended by itself, past the build and both tries"
      (is (= ["nido-b-make-u1"] (pairs maker "--name")))
      (is (some #{"nido.role=make"} (pairs maker "--label")))
      (is (= ["timeout" "-k" "30" (str (quot runtime/make-limit-ms 1000)) "bb"] (take 5 (drop-while #(not= "timeout" %) maker))))
      (is (<= (+ (* 60 60 1000) (release/readings-ms)) runtime/make-limit-ms))
      (is (< runtime/make-limit-ms runtime/make-wait-ms (:prepare runtime/landing-run-ms))))
    (testing "its data's: the new image itself, the home where the core has it, and nothing else of the clutch's"
      (is (= ["nido-b-data-u1"] (pairs data "--name")))
      (is (some #{"nido.role=data"} (pairs data "--label")))
      (is (= ["none"] (pairs data "--network")))
      (is (= 1 (count (mounts data))) "the machine volume alone")
      (is (= (first (filter #(str/includes? % "dst=/nido/machine") (mounts maker))) (first (mounts data))) "at the path every role has it at")
      (is (not-any? #(re-find #"DOCKER_HOST|TOKEN|SIGN" %) (pairs data "-e")) "no gate, no credential, no signer")
      (is (= [(str runtime/data-memory)] (pairs data "--memory")) "capped at what it asks the machine for")
      (is (= ["nido-jobs.slice"] (pairs data "--cgroup-parent")))
      (is (= ["sha256:n" "timeout" "-k" "30" "60" "clojure" "-M" "x"] (take-last 8 data))))))

(deftest what-a-request-makes-first
  (let [did (atom nil)]
    (with-redefs [runtime/start-maker!    (fn [_ _] (reset! did :maker) {:started "m"})
                  runtime/start-upgrader! (fn [_ _] (reset! did :upgrader) {:started "u"})]
      (doseq [[arg what] [[{:id "u"} :maker] [{:id "u" :image "sha256:x"} :maker] [{:id "u" :without-data true} :upgrader]
                          [{:id "u" :only "dashboard"} :upgrader] [{:id "u" :recover true} :upgrader]]]
        (runtime/start-upgrade! nil arg)
        (is (= what @did) (pr-str arg))))))

(defn- looking
  "`recover-if-cut-off!` as a core looks at `now`, the upgrader running where `running?`, each recovery
   started recorded in `started`."
  [now started & {:keys [running? refused unanswered]}]
  (with-redefs [runtime/now-ms         (constantly now)
                runtime/upgrading?     (constantly (boolean running?))
                runtime/start-upgrader! (fn [_ o] (if (or refused unanswered) (cond-> {:refused "busy"} unanswered (assoc :unanswered true)) (do (swap! started conj o) {:started "x"})))]
    (binding [*err* (java.io.StringWriter.)]
      (runtime/recover-if-cut-off! (fn [& _] {:exit 0})))))

(def ^:private five-min 300000)

(deftest a-core-recovers-only-an-upgrade-that-was-cut-off
  (with-aside
    (let [started (atom [])]
      (testing "nothing set aside: a first bring-up"
        (is (nil? (looking 0 started))))
      (spit *aside* (pr-str {:id "u1" :old "nido:one" :new "nido:two" :roles [:core]}))
      (testing "an upgrade that runs, between its swap and its new core serving too"
        (is (nil? (looking 0 started :running? true))))
      (testing "an upgrade that settled its record and went, between the two readings"
        (let [aside @#'runtime/read-aside reads (atom 0)]
          (with-redefs [runtime/read-aside (fn [] (when (= 1 (swap! reads inc)) (aside)))]
            (is (nil? (looking 0 started))))))
      (is (= [] @started))
      (is (= {:started "x"} (looking 0 started)) "set aside, and nothing runs")
      (is (:recover (first @started))))))

(deftest a-recovery-that-fails-is-not-started-for-ever
  (with-aside
    (let [started (atom []) record {:id "u1" :old "nido:one" :new "nido:two" :roles [:core :intake]}]
      (spit *aside* (pr-str record))
      (testing "a core that ends and starts over looks at every start, and starts one in five minutes at most"
        (doseq [t (range 0 five-min 10000)] (looking t started))
        (is (= 1 (count @started))))
      (testing "one that did not start is none"
        (is (:refused (looking five-min started :refused true)))
        (looking (inc five-min) started)
        (is (= 2 (count @started))))
      (testing "one the runtime did not answer for may have started: it counts, and the next waits"
        (looking (* 3 five-min) started :unanswered true)
        (is (nil? (looking (inc (* 3 five-min)) started)))
        (is (= 2 (count @started)))
        (is (= 3 (:tries (read-string (slurp (#'runtime/recoveries-file)))))))
      (is (nil? (runtime/recovery-given-up)))
      (doseq [n (range 4 20)] (looking (* n five-min) started))
      (is (= 4 (count @started)) "five with the one nobody answered for")
      (let [{:keys [id words]} (runtime/recovery-given-up)]
        (is (= "u1" id))
        (is (re-find #"core, intake set aside, and 5 recoveries failed: " words)))
      (testing "another upgrade's is counted anew, and one put back is told no more"
        (spit *aside* (pr-str (assoc record :id "u2")))
        (is (nil? (runtime/recovery-given-up)))
        (looking (* 30 five-min) started)
        (is (= 5 (count @started)))
        (fs/delete *aside*)
        (is (nil? (runtime/recovery-given-up)))))))

(defn- given-up-words
  "What the core says as it gives up the upgrade that set `roles` aside, `docker inspect` answering `res`."
  [roles res]
  (with-aside
    (spit *aside* (pr-str {:id "u1" :old "nido:one" :new "nido:two" :roles roles}))
    (let [said (java.io.StringWriter.) asked (atom []) now (atom 0)]
      (with-redefs [runtime/now-ms (fn [] (swap! now + five-min))
                    runtime/upgrading? (constantly false)
                    runtime/start-upgrader! (constantly {:started "x"})]
        (binding [*err* said]
          (dotimes [_ 6] (runtime/recover-if-cut-off! (fn [argv _] (swap! asked conj argv) res)))))
      {:said (last (str/split-lines (str said))) :asked @asked})))

(deftest giving-up-names-the-cores-removal-only-where-the-old-core-stands
  (let [core (:core (runtime/names (str (System/getenv "NIDO_CLUTCH"))))
        rm   (str "docker rm -f " core)
        there {:exit 0 :out (json/generate-string [{"State" {"Running" false}}])}]
    (let [{:keys [said asked]} (given-up-words [:core :intake] there)]
      (is (str/includes? said "given up after 5"))
      (is (str/includes? said rm))
      (is (= [(str core "-prev")] (map last asked)) "the old core's container is what was looked for"))
    (doseq [[what roles res] [["the old core is gone" [:core] {:exit 1 :err "Error: No such container: x"}]
                              ["only others were set aside" [:intake :dashboard] there]
                              ["docker does not answer" [:core] {:timed-out true}]
                              ["the gate refuses the reading" [:core] {:exit 1 :err "permission denied"}]]
            :let [{:keys [said]} (given-up-words roles res)]]
      (is (str/includes? said "given up after 5") what)
      (is (not (str/includes? said "docker rm")) what)
      (is (str/includes? said "nido:runtime:up") what)
      (is (str/includes? said (str "docker restart " core " where it runs")) "bringing the clutch up leaves a running core as it is")
      (is (str/includes? said (str "do not remove " core)) what))
    (is (str/includes? (:said (given-up-words [:core] {:timed-out true})) "could not be read") "it does not say the old core is gone")))

(deftest an-upgrade-that-ended-well-left-no-record-before-it-went
  ;; its new core looks as it starts, and every five minutes: what it finds must not undo the upgrade
  (with-aside
    (let [{:keys [call]} (fake-runtime "nido:one")
          left (atom [])
          spy  (fn [argv o]
                 (when (and (= "rm" (second argv)) (str/ends-with? (str (last argv)) "-prev"))
                   (swap! left conj (seq (:roles (#'runtime/read-aside)))))
                 (call argv o))]
      (is (= "two" (:live (upgrade spy #{"two"}))))
      (is (seq @left) "the containers it set aside are removed")
      (is (every? nil? @left) "each once the record names none")
      (is (not (fs/exists? *aside*))))))

(deftest a-retag-of-the-release-changes-nothing-an-upgrade-started
  ;; decision 2: every container is run from the content id, read once
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
      (upgrade call #{"two"})
      (is (every? #(= (pinned "nido:two") (:image %)) (vals @ctrs)))
      (is (not-any? #(and (= "run" (second %)) (some #{"nido:two"} %)) @log) "no container is run by its tag"))))

(deftest a-token-less-asker-on-the-cores-socket-is-answered-nothing
  (let [calls (atom [])
        call  (fn [argv _] (swap! calls conj argv) {:exit 0 :out "" :err ""})]
    (with-redefs [container/asker-of (fn [_ t] (when (= "good" t) {:name "nido-ctr-0123456789abcdef"}))]
      (is (:refused (runtime/answer call {:verb :run :arg {}} {:privileged? false})))
      (is (:refused (runtime/answer call {:verb :run :arg {} :token "forged"} {:privileged? false})))
      (is (:refused (runtime/answer call {:verb :upgrade :arg {:id "x"} :token "good"} {:privileged? false}))
          "an upgrade is the control socket's alone, whoever asks on the core's")
      (is (empty? @calls) "a refusal runs nothing"))))

(deftest an-upgrade-request-names-a-plain-id-and-an-image-by-its-content
  ;; decision 5: a tag is resolved on the person's side, never in the clutch, where a build moves it
  (let [id (str "sha256:" (apply str (repeat 64 "a")))]
    (is (nil? (runtime/upgrade-refusal {:id "20261219-010101-abcdef"})))
    (is (nil? (runtime/upgrade-refusal {:id "x" :image id})))
    (is (nil? (runtime/upgrade-refusal {:id "x" :commit "abc123"})))
    (is (re-find #"resolve the tag" (str (runtime/upgrade-refusal {:id "x" :image "nido:abc123"}))))
    (is (runtime/upgrade-refusal {:id "../../etc/x"}) "an id names files under the home")
    (is (runtime/upgrade-refusal {:id "x" :image "alpine:latest"}))
    (is (runtime/upgrade-refusal {:id "x" :commit "a b"}))))

(deftest a-token-of-an-ended-container-is-no-asker
  ;; r4-core 10: only a running container is answered on core.sock
  (let [argv (atom nil)]
    (container/asker-of (fn [a _] (reset! argv a) {:exit 0 :out ""}) (apply str (repeat 64 "a")))
    (is (= ["docker" "ps"] (take 2 @argv)))
    (is (not (some #{"-a" "--all"} @argv)))
    (is (some #{"status=running"} @argv))))

(deftest a-builds-step-is-nobody-whatever-its-dockerfile-labels-it
  ;; round 12 decision 1: the classic builder runs a step in a container labelled as the Dockerfile says
  (let [token (apply str (repeat 64 "a"))
        cols  ["nido.clutch" "nido.role" "nido.session" "nido.enclosure"]
        rows  (fn [& rs] (fn [argv _]
                           (if (= "ps" (second argv))
                             {:exit 0 :out (str/join "\n" (for [[n ls] rs] (str/join "\t" (cons n (map #(get ls % "") cols)))))}
                             {:exit 0 :out (json/generate-string (second (first rs)))})))
        chat  {"nido.clutch" "b" "nido.role" "chat" "nido.chat.role" "operator"}
        mine  ["nido-b-chat-0123456789abcdef" chat]
        destroy {:verb :session :token token :arg {:verb "destroy" :session "feat" :opts {:project "brian"}}}]
    (with-redefs [container/clutch-name (constantly "b")
                  runtime/start-session-verb! (fn [_ _] {:started "x"})]
      (is (= {:started "x"} (runtime/answer (rows mine) destroy {:privileged? false})) "the operator's own chat")
      (doseq [[who labels] {"a chat" chat
                            "a session" {"nido.clutch" "b" "nido.role" "session" "nido.session" "brian/feat"}
                            "a turn's Job" {"nido.clutch" "b" "nido.enclosure" "nido-ctr-0123456789abcdef"}}
              n ["adoring_turing" "ci-x"]]
        (is (nil? (container/asker-of (rows [n labels]) token)) (str n " as " who))
        (is (:refused (runtime/answer (rows [n labels]) destroy {:privileged? false}))))
      (is (nil? (container/asker-of (rows ["nido-b-brian-pg" {"nido.clutch" "b" "nido.role" "service" "nido.service" "brian/pg"}]) token))
          "a project's service, though named as one, asks for nothing")
      (is (= (first mine) (container/asker-of (rows ["adoring_turing" chat] mine) token))
          "a step that carries the token of a container nido named takes nothing from it")
      (is (nil? (container/asker-of (rows mine ["nido-b-chat-fedcba9876543210" chat]) token)) "a token two of nido's carry names neither"))
    (testing "a label set to nothing says nothing"
      (is (= {"nido.role" "session"} (container/labels-of (fn [& _] {:exit 0 :out "{\"nido.role\":\"session\",\"nido.core.NIDO_CORE_WS\":\"\"}"}) "x")))
      (is (= {} (container/scoped-env {"nido.core.NIDO_CORE_WS" ""} {"NIDO_CORE_JOB" "j"})) "nor makes an asker a turn's"))))

(deftest bring-up-puts-back-a-role-an-upgrade-left-set-aside
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
      (swap! ctrs #(-> % (dissoc "nido-b-dashboard")
                       (assoc "nido-b-dashboard-prev" {:image "nido:one" :running false :labels {}})))
      (let [did (runtime/up! call (runtime/pinned-settings call settings))]
        (is (some #(= {:name "nido-b-dashboard" :did :put-back} %) did) (pr-str did))
        (is (contains? @ctrs "nido-b-dashboard"))
        (is (not-any? #(and (= "rm" (second %)) (some #{"nido-b-dashboard-prev"} %)) @log))))))

(deftest bring-up-leaves-a-role-an-upgrade-running-has-stopped-to-it
  ;; round 4 (seen in verify-clutch on the Mac): an upgrade stops a role before it sets it aside;
  ;; a bring-up in that moment started it again, and the upgrade's new one then found the port held
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
      (swap! ctrs #(-> % (assoc-in ["nido-b-dashboard" :running] false)
                       (assoc "nido-b-upgrade" {:image "nido:two" :running true :labels {}})))
      (let [did (runtime/up! call (runtime/pinned-settings call settings))]
        (is (some #(= {:name "nido-b-dashboard" :did :upgrading} %) did) (pr-str did))
        (is (not-any? #(and (= "start" (second %)) (some #{"nido-b-dashboard"} %)) @log) "not started again")))))

;; ── session verbs, run detached (decision 7) ─────────────────────────────────

(deftest a-session-verb-runs-detached-capped-with-the-gate-and-no-secret
  (let [argv (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "feat/x" :opts {:wait false}})
        mounts (pairs argv "--mount")]
    (is (= ["docker" "run" "-d" "--init"] (take 4 argv)))
    (is (not (some #{"--rm"} argv)) "kept once it ends, so its exit outlives whoever asked")
    (is (= ["nido-b-verb-0123456789ab"] (pairs argv "--name")))
    (is (some #{"nido.role=verb"} (pairs argv "--label")))
    (is (= 2 (count (pairs argv "--network"))) "the gate's network and the clutch's")
    (is (some #(str/starts-with? % "DOCKER_HOST=") (pairs argv "-e")))
    (is (some #{"NIDO_VERB=0123456789ab"} (pairs argv "-e")))
    (is (= #{"CLAUDE_CODE_OAUTH_TOKEN" "NIDO_GITHUB_TOKEN" "NOTION_TOKEN"}
           (set (filter #{"CLAUDE_CODE_OAUTH_TOKEN" "NIDO_GITHUB_TOKEN" "NOTION_TOKEN"} (pairs argv "-e"))))
        "credentials by name, their values never in the argv")
    (is (= (into #{"CLAUDE_CODE_OAUTH_TOKEN" "NIDO_GITHUB_TOKEN" "GH_TOKEN" "NOTION_TOKEN"} vcs-guard/identity-vars)
           (set (remove #(str/includes? % "=") (pairs argv "-e"))))
        "and of what the process starting it inherited nothing else: every other variable is the clutch's settings, by value")
    (is (not-any? #(re-find #"secrets|dst=/nido/ctl(,|$)" %) mounts) "it mounts neither the secrets nor ctl.sock")
    (is (some #{"type=volume,src=nido-b-ctl,dst=/nido/ctl/images,volume-subpath=images"} mounts)
        "but the control volume's images/, where it records the session images it builds")
    (is (= ["nido-jobs.slice"] (pairs argv "--cgroup-parent")))
    (is (= ["up" "feat/x" "{:wait false}"] (take-last 3 argv)) "its request as arguments, never shell text")
    (is (str/includes? (nth argv (- (count argv) 5)) "nido:session:exec"))))

(deftest the-upgrade-the-landings-owe-runs-in-a-container-the-core-alone-starts
  (let [argv (runtime/verb-argv settings "0123456789ab" {:verb "land-upgrade" :session "abc123" :opts {:run :settle}})]
    (doseq [[run more] {:prepare [":prepare" "true"] :upgrade []}]
      (let [a (runtime/verb-argv settings "0123456789ab" {:verb "land-upgrade" :session "abc123" :opts {:run run}})]
        (is (= more (vec (drop 1 (drop-while #(not= "sh" %) (take-last 3 a))))))))
    (is (= [":settle" "true"] (take-last 2 argv)))
    (testing "each run ends at a time of its own: a making's, an upgrade's, and one that only reads main at neither's"
      (let [{:keys [upgrade prepare settle]} runtime/landing-run-ms]
        (is (< runtime/upgrade-wait-ms upgrade))
        (is (< runtime/make-wait-ms prepare))
        (is (< settle runtime/upgrade-wait-ms) "a reading of main is not given an upgrade's time")
        (is (< settle runtime/make-wait-ms))))
    (is (str/includes? (nth argv (- (count argv) 4)) "nido:land:upgrade"))
    (is (some #{"-d"} argv) "detached, so it outlives the core it upgrades")
    (is (not (some #{"--rm"} argv)) "and its end can be read by the core that follows"))
  (testing "no container may ask for it"
    (is (runtime/verb-refusal {:verb "land-upgrade" :session "abc123" :opts {:run :upgrade}}))
    (is (:refused (runtime/start-session-verb! (fn [& _] (throw (ex-info "nothing is started" {})))
                                               {:verb "land-upgrade" :session "abc123" :opts {:run :upgrade}})))))

(deftest only-a-session-verb-of-plain-data-is-run
  (is (nil? (runtime/verb-refusal {:verb "up" :session "s" :opts {}})))
  (is (nil? (runtime/verb-refusal {:verb "provision" :session "s" :opts {:args ["a"]}})))
  (is (runtime/verb-refusal {:verb "rm" :session "s" :opts {}}))
  (is (runtime/verb-refusal {:verb "up" :session "a\nb" :opts {}}))
  (is (runtime/verb-refusal {:verb "up" :session "s" :opts {:f (fn [])}})))

(deftest a-verb-is-ended-only-as-the-runtime-says
  (let [ran (atom nil)
        end (fn [r id] (reset! ran nil) (runtime/end-verb! (fn [argv & _] (reset! ran argv) r) id))]
    (is (= {:ended true} (end {:exit 0 :out ""} "0123456789ab")))
    (is (= ["rm" "-f"] (subvec (vec @ran) 1 3)))
    (is (re-find #"-verb-0123456789ab$" (last @ran)))
    (is (false? (:ended (end {:exit 1 :err "no answer"} "0123456789ab"))))
    (is (false? (:ended (end {:exit 0} "core"))))
    (is (nil? @ran) "no id of a verb: nothing is asked")))

(deftest a-verb-is-awaited-through-an-upgrade-and-its-output-handed-on
  (let [dir (str (fs/create-temp-dir))
        lines (atom [])
        reads (atom [{:running true} {:unavailable true} {:unavailable true} {:exit 0}])]
    (try
      (spit (str dir "/out") "one\ntwo\n")
      (let [r (runtime/await-verb! {:started "0123456789ab" :dir dir}
                                   (fn [_] (let [x (first @reads)] (swap! reads #(or (next %) %)) x))
                                   {:on-line #(swap! lines conj %) :poll-ms 1})]
        (is (= 0 (:exit r)) "a core not answering meanwhile — an upgrade — is waited through")
        (is (= ["one" "two"] @lines)))
      (is (nil? (:exit (runtime/await-verb! {:started "0123456789ab" :dir dir} (constantly {:unavailable true})
                                            {:poll-ms 1 :unreached-ms 20}))) "given up on, never a pass")
      (is (re-find #"deadline" (:why (runtime/await-verb! {:started "0123456789ab" :dir dir} (constantly {:running true})
                                                          {:poll-ms 1 :deadline-ms (+ (System/currentTimeMillis) 20)}))))
      (finally (fs/delete-tree dir)))))

(deftest the-new-intake-is-judged-by-heartbeats-after-the-old-one-stopped
  (with-aside
    (let [{:keys [call]} (fake-runtime "nido:one")
          stopped (atom nil) since (atom nil)
          call' (fn [argv o] (when (= ["docker" "stop" "-t" "30" "nido-b-intake"] argv)
                               (Thread/sleep 5) (reset! stopped (System/currentTimeMillis)))
                  (call argv o))]
      (runtime/upgrade! call' {:clutch "b" :image "nido:two" :serving? (fn [_ _] true)
                               :others-serve (fn [s] (reset! since s) nil) :log (fn [_])})
      (is (and @stopped @since (>= @since @stopped))
          "a heartbeat the old intake wrote before its stop never passes for the new one's"))))

;; ── one machine volume, the cutover (decisions 5 and 6) ──────────────────────

(deftest every-role-holds-the-runtimes-machine-volume-and-names-its-home-there
  (doseq [role runtime/roles
          :let [argv (runtime/role-argv settings role)]]
    (is (some #(str/includes? % "src=nido-machine,dst=/nido/machine") (pairs argv "--mount")) (name role))
    (is (some #{"NIDO_HOME=/nido/machine/homes/b"} (pairs argv "-e")) (name role))
    (is (some #{"NIDO_MACHINE=/nido/machine"} (pairs argv "-e")) (name role)))
  (is (= "/nido/machine/homes/b" (runtime/home-path "b"))))

(deftest an-import-runs-in-a-container-of-the-clutch-with-its-secrets-and-the-export
  (let [argv (runtime/import-argv settings "/x/export" [":name" "b"])]
    (is (some #(= "type=bind,src=/x/export,dst=/nido/import" %) (pairs argv "--mount")))
    (is (some #(str/includes? % "src=nido-b-secrets") (pairs argv "--mount")) "it stores the clutch's credentials")
    (is (= ["nido:clutch:import" ":from" "/nido/import" ":name" "b"] (take-last 5 argv)))
    (is (not-any? #(str/starts-with? % "NIDO_HOME=") (pairs argv "-e")) "the import makes the home; none is named before it"))
  (let [argv (runtime/copy-in-argv settings "/Users/p/Code/nido" "nido")]
    (is (some #(= "type=bind,src=/Users/p/Code/nido,dst=/nido/from,readonly" %) (pairs argv "--mount")))
    (is (str/includes? (last argv) "rsync -a /nido/from/ '/nido/code/nido/'"))
    (is (str/includes? (last argv) "[ $r = 24 ]") "a lock that vanished mid-copy (a running jj's) is no failure")))

(deftest taking-a-clutch-down-with-its-volumes-leaves-every-volume-the-runtime-shares
  (let [calls (atom [])
        call  (fn [argv _] (swap! calls conj argv) {:exit 0 :out ""})]
    (runtime/down! call settings true)
    (let [rm (set (keep #(when (= ["volume" "rm"] (subvec (vec %) 1 3)) (last %)) @calls))]
      (is (= #{"nido-b-code" "nido-b-ctl" "nido-b-secrets" "nido-b-signer" "nido-b-signer-key"} rm)
          "nido-machine, nido-claude and nido-cache are every clutch's")
      (is (some #(some (fn [a] (str/starts-with? (str a) "d=/v/machine/homes/b; s=/v/machine/.imports/b; for i in 1 2 3; do rm -rf \"$d\" \"$s\"")) %) @calls)
          "its home leaves the machine volume, and what a failed import streamed of one, tried again where a writer raced it"))))

(deftest a-clutch-taken-down-says-its-key-is-gone-though-nobody-said-it-was-there
  (let [said (fn [res] (some #(when (= "nido-b-signer-key" (:name %)) (:why %))
                             (runtime/down! (fn [argv _] (if (= ["volume" "inspect"] (subvec (vec argv) 1 3)) res {:exit 0 :out ""})) settings true)))]
    (is (string? (said {:exit 0})))
    (is (string? (said {:timed-out true})) "not read is not that there was none")
    (is (nil? (said {:exit 1 :err "Error response from daemon: get nido-b-signer-key: no such volume"})))))

(def ^:private carried
  "What `down!`'s reading of a home's projects prints: two of clutch b's, one with no project service."
  (str "\u001ebrian\n{:services [{:name :pg :scope :project :data \"/var/lib/postgresql\"}\n"
       "             {:name :document-service :scope :project}\n"
       "             {:name :repl :scope :session :data \"/x\"}]}\n"
       "\u001ebabel\n{:services [{:name \"repl\" :scope :session}]}\n"))

(defn- down-with
  "Every call `down!` made with volumes, the reading of the home's declarations answering `read`, and
   `volume rm` of a name in `held` refused: [answer calls]."
  [read held]
  (let [calls (atom [])
        call  (fn [argv _]
                (swap! calls conj argv)
                (cond (some #{"nido.role=home-read"} argv) read
                      (and (= "volume" (second argv)) (held (last argv))) {:exit 1 :err "volume is in use"}
                      :else {:exit 0 :out ""}))]
    [(runtime/down! call settings true) @calls]))

(defn- removed-home? [calls] (boolean (some #(some #{"nido.role=home-remove"} %) calls)))

(deftest taking-a-clutch-down-with-its-volumes-removes-its-declared-services-data-by-exact-name
  ;; r9 cutover I4: `nido-b-brian-pg-data` was left, and nothing said so
  (testing "each declared :data volume, before the home that names it; none is looked for by prefix"
    (let [[did calls] (down-with {:exit 0 :out carried} #{})
          rm (filter #(= ["volume" "rm"] (subvec (vec %) 1 3)) calls)]
      (is (= #{"nido-b-brian-pg-data" "nido-b-code" "nido-b-ctl" "nido-b-secrets" "nido-b-signer" "nido-b-signer-key"} (set (map last rm))))
      (is (some #(and (= "nido-b-signer-key" (:name %)) (str/includes? (str (:why %)) "signing key is gone")) did) "and it says the key went")
      (is (some #{{:name "nido-b-brian-pg-data" :did :removed}} did))
      (is (< (.lastIndexOf ^java.util.List (mapv #(vec (take 2 (rest %))) calls) ["rm" "-f"])
             (.indexOf ^java.util.List (mapv #(vec (take 2 (rest %))) calls) ["volume" "rm"]))
          "every container is gone before a volume it holds is asked for")
      (is (not-any? #(some (fn [a] (str/starts-with? (str a) "name=")) %) calls)
          "clutch b-two's volumes start nido-b- too: never listed by a name's start")
      (is (< (.indexOf ^java.util.List calls (first (filter #(= "nido-b-brian-pg-data" (last %)) rm)))
             (.indexOf ^java.util.List calls (first (filter #(some #{"nido.role=home-remove"} %) calls)))))))
  (testing "one still in use is left and named, and the home that names it with it, so a run again finishes"
    (let [[did calls] (down-with {:exit 0 :out carried} #{"nido-b-brian-pg-data"})]
      (is (= #{"nido-b-brian-pg-data" "homes/b"} (set (map :name (filter #(= :left (:did %)) did)))))
      (is (not (removed-home? calls)))))
  (testing "declarations that cannot be read are no reason to drop the home that holds them"
    (doseq [read [{:exit 125 :err "no such image"} {:exit 0 :out "\u001ebrian\n{:services [\n"}]]
      (let [[did calls] (down-with read #{})]
        (is (= ["homes/b"] (map :name (filter #(= :left (:did %)) did))))
        (is (not (removed-home? calls))))))
  (testing "without its volumes, nothing but containers is touched"
    (let [calls (atom [])]
      (runtime/down! (fn [a _] (swap! calls conj a) {:exit 0 :out ""}) settings false)
      (is (= #{"ps" "rm"} (set (map second @calls)))))))

(deftest a-clutch-brought-up-registers-a-band-a-test-run-fits-in
  ;; review round 1 fix: a band of the one published port left `bb nido:test` in the runtime no
  ;; band to give its children (six of 40 ports for five shards and the JVM suite)
  (let [[lo hi] (runtime/band-of 18899)]
    (is (= 18899 lo) "its published port first")
    (is (<= (* 6 40) (- hi lo)) "and room above it for a test run's children")))

(deftest the-census-image-is-named-by-its-dockerfile-and-the-release
  (let [t (runtime/census-image-tag "FROM ${BASE}" "nido:r1")]
    (is (re-matches #"nido-census:[0-9a-f]{12}" t))
    (is (not= t (runtime/census-image-tag "FROM ${BASE}" "nido:r2")) "another release, another image")
    (is (not= t (runtime/census-image-tag "FROM ${BASE}\nRUN x" "nido:r1")) "another Dockerfile, another image")))

(deftest the-census-image-is-built-once-from-the-release-through-the-gate
  ;; review3 #8: never in the release; built FROM it on demand, one build however often it is asked.
  ;; round 4: FROM the release's content id by the classic builder, and answered by the id the
  ;; build reported, recorded on the control volume — no tag, which a BuildKit build can move
  (let [df     (str (fs/create-temp-file {:suffix ".Dockerfile"}))
        recs   (str (fs/create-temp-dir))
        calls  (atom [])
        go     (promise)
        sha    (str "sha256:" (apply str (repeat 64 "a")))
        built  (str "sha256:" (apply str (repeat 64 "b")))
        call   (fn [argv opts]
                 (swap! calls conj [(vec argv) opts])
                 (case (second argv)
                   "image"  (if (#{"nido:r1" sha built} (last argv))
                              {:exit 0 :out (str (if (= built (last argv)) built sha) "\n") :err ""}
                              {:exit 1 :out "" :err "no such image"})
                   "build"  (do @go {:exit 0 :out (str built "\n") :err ""})
                   {:exit 0 :out "" :err ""}))]
    (try
      (spit df "ARG BASE\nFROM ${BASE}\n")
      (binding [runtime/*image-records* recs]
        (with-redefs-fn {#'runtime/census-dockerfile (constantly df)
                         #'runtime/release-image     (constantly "nido:r1")}
          (fn []
            (let [tag (runtime/census-image-tag (slurp df) (str "nido:r1@" sha))]
              (is (= {:building tag} (runtime/census-image! call)))
              (is (= {:building tag} (runtime/census-image! call)) "asked again while it builds: no second build")
              (deliver go true)
              (loop [n 0] (when (and (< n 200) (:building (runtime/census-image! call))) (Thread/sleep 10) (recur (inc n))))
              (is (= {:image (runtime/anchor-of built)} (runtime/census-image! call))
                  "answered by the id its build reported, by the anchor that spells it")
              (is (= built (runtime/recorded-image call tag)) "recorded on the control volume")
              (let [builds (filter #(= "build" (second (first %))) @calls)
                    [argv opts] (first builds)]
                (is (= 1 (count builds)))
                (is (some #{(str "BASE=" sha)} argv) "FROM the release's content id")
                (is (= "0" (get-in opts [:env "DOCKER_BUILDKIT"])) "by the classic builder, which the gate reads whole")
                (is (not-any? #{"buildx"} argv)))
              (is (some #(= ["docker" "image" "tag" built (runtime/anchor-of built)] (first %)) @calls)
                  "anchored, so never pruned as dangling")))))
      (testing "an image that could not be read, the release's or the one built, is refused, never built again"
        (binding [runtime/*image-records* recs]
          (with-redefs-fn {#'runtime/census-dockerfile (constantly df) #'runtime/release-image (constantly "nido:r1")}
            #(doseq [[what res] unread img ["nido:r1" built]]
               (reset! calls [])
               (is (str/includes? (str (:refused (runtime/census-image! (deaf-to call (fn [a] (= img (last a))) res)))) "could not be read") (str what " " img))
               (is (not-any? (fn [[a]] (= "build" (second a))) @calls))))))
      (with-redefs-fn {#'runtime/release-image (constantly nil)}
        #(is (:refused (runtime/census-image! call)) "a core naming no release builds nothing"))
      (with-redefs [runtime/census-image! (fn [_] {:image "nido-census:0123456789ab"})
                    container/asker-of    (fn [_ t] (when (= "good" t) {:name "nido-ctr-0123456789abcdef"}))]
        (is (= {:image "nido-census:0123456789ab"} (runtime/answer call {:verb :census-image :token "good"} {:privileged? false})))
        (is (:refused (runtime/answer call {:verb :census-image} {:privileged? false})) "a token-less asker is answered nothing"))
      (finally (fs/delete-if-exists df) (fs/delete-tree recs)))))

;; ── what a container may ask on core.sock (r2-core I1, decisions 6 and 13) ──────

(deftest a-session-verb-on-the-cores-socket-reaches-only-the-askers-own-sessions
  (let [ws-sessions {"ws-a" #{"brian/impl-1" "brian/impl-2"}}
        req (fn [verb s] {:verb verb :session s :opts {:project "brian"}})
        why #(runtime/session-scope-refusal %1 ws-sessions %2)]
    (is (nil? (why {"nido.session" "brian/feat"} (req "destroy" "feat"))) "a session's container, its own session")
    (is (why {"nido.session" "brian/feat"} (req "destroy" "other")) "never another's")
    (is (why {"nido.session" "brian/feat"} (req "reset" "feat2")))
    (is (nil? (why {"nido.core.NIDO_CORE_WS" "ws-a"} (req "down" "impl-2"))) "a turn, its workstream's sessions")
    (is (why {"nido.core.NIDO_CORE_WS" "ws-b"} (req "down" "impl-2")))
    (is (nil? (why nil (req "up" "anything"))) "a bring-up destroys nothing, whoever asks")
    (is (re-find #"control socket" (why nil (req "destroy" "anything"))) "labels unread: no scope, the cli named")
    (is (nil? (why {"nido.core.NIDO_CORE_WORK" "ws-a"} (req "destroy" "impl-1"))) "a UnitOfWork's turn alike")
    (is (why {"nido.session" "brian/feat"} {:verb "destroy" :session "feat" :opts {:project "fukan"}})
        "the same session name in another project is another's")))

(deftest nothing-labelled-the-clutchs-outlives-its-down
  ;; a chat's agent's container and a preview's Job carry the label alone, not a name `down!` knows
  (let [held (atom {"id-chat" "nido.clutch=c" "id-preview" "nido.clutch=c" "id-other" "nido.clutch=d"})
        named {"id-chat" "nido-c-chat-0123456789abcdef" "id-preview" "nido-ctr-0123456789abcdef" "id-other" "nido-d-core"}
        call (fn [[_ verb & more :as argv] _]
               (case verb
                 "ps" {:exit 0 :out (str/join "\n" (for [[id l] @held :when (some #{(str "label=" l)} argv)] (str id "\t" (named id))))}
                 "rm" (do (swap! held dissoc (last more)) {:exit 0 :out ""})
                 {:exit 0 :out ""}))]
    (runtime/down! call {:clutch "c" :volumes {} :image "i"} false)
    (is (= ["id-other"] (keys @held)))
    (is (some #{"nido.clutch=c"} (chat/run-argv {:cli "docker" :clutch "c" :volumes {} :image "i" :source "/s"}
                                                {:chat "x" :role :operator :dir "/d"})))))

(deftest a-build-step-that-says-it-is-the-clutchs-outlives-its-down
  ;; codex re-check 6: a step of another clutch's classic build carries its Dockerfile's labels, any it
  ;; likes, under a name the runtime makes up
  (let [removed (atom [])
        rows {"id-core" "nido-c-core" "id-prev" "nido-c-core-prev" "id-verb" "nido-c-verb-0123456789ab" "id-init" (runtime/short-name "c" "volume-init")
              "id-job" "nido-ctr-0123456789abcdef" "id-session" "nido-c-brian-s1" "id-step" "admiring_turing" "id-theirs" "nido-d-core"}
        call (fn [[_ verb & more :as argv] _]
               (when (= "rm" verb) (swap! removed conj (last more)))
               {:exit 0 :out (if (and (= "ps" verb) (some #{"label=nido.clutch=c"} argv))
                               (str/join "\n" (for [[id n] rows] (if (some #(str/includes? (str %) "Names") argv) (str id "\t" n) id))) "")})
        did (runtime/down! call {:clutch "c" :volumes {} :image "i"} false)]
    (is (= #{"id-core" "id-prev" "id-verb" "id-init" "id-job" "id-session"} (set (filter #(str/starts-with? % "id-") @removed))))
    (is (= {"admiring_turing" :kept "nido-d-core" :kept} (into {} (keep #(when (= :kept (:did %)) [(:name %) (:did %)])) did)) "and it says so")))

(defn- with-ci
  "A runtime's CLI over `held`, an atom of {:containers|:networks|:volumes {name {:owner :clutch}}}: a
   volume or network a container is on cannot be removed. `deaf`, a predicate of an argv, is not answered."
  [held deaf]
  (fn [[_ a b & more :as argv] _]
    (let [kind (case a "ps" :containers "rm" :containers "network" :networks "volume" :volumes nil)
          ls   (fn [] (let [fs (set (keep (fn [[x y]] (when (= "--filter" x) y)) (partition 2 1 argv)))]
                        {:exit 0 :out (str/join "\n" (for [[n {:keys [owner clutch]}] (get @held kind)
                                                           :when (if (some #(str/starts-with? % "label=nido-ci.owner") fs)
                                                                   owner (contains? fs (str "label=nido.clutch=" clutch)))]
                                                       (cond (some #(str/includes? (str %) "nido-ci.owner\"") argv) (str n "\t" owner)
                                                             (= :containers kind) (str n "\tnido-c-" n)
                                                             :else n)))}))]
      (cond (deaf argv) {:exit 1 :err "Cannot connect to the Docker daemon"}
            (or (= "ps" a) (= "ls" b)) (ls)
            (= "rm" a) (do (swap! held update :containers dissoc (last more)) {:exit 0 :out ""})
            (= "rm" b) (if (when-let [o (:owner (get-in @held [kind (last more)]))] (some #(= o (:owner %)) (vals (:containers @held))))
                         {:exit 1 :err "in use"}
                         (do (swap! held update kind dissoc (last more)) {:exit 0 :out ""}))
            :else {:exit 0 :out ""}))))

(deftest what-a-clutchs-ci-made-goes-down-with-it
  ;; codex finding 3: a detached ci-* container carries no nido.clutch, and its CI Job is gone first
  (let [ci  (fn [c] {:owner (str c ":/nido/code/w1")})
        all {:containers {"core" {:clutch "c"} "ci-db" (ci "c") "ci-theirs" (ci "c-two") "ci-odd" {:owner "c"}}
             :networks {"ci-net" (ci "c") "ci-net-theirs" (ci "c-two")}
             :volumes {"ci-data" (ci "c") "ci-data-theirs" (ci "c-two")}}
        down (fn [volumes? deaf] (let [held (atom all)]
                                   [(try (runtime/down! (with-ci held deaf) {:clutch "c" :volumes {} :image "i"} volumes?)
                                         (catch clojure.lang.ExceptionInfo e e))
                                    (update-vals @held (comp set keys))]))]
    (testing "its containers always, and with the volumes its networks and volumes; another clutch's stay"
      (is (= #{"ci-theirs" "ci-odd"} (:containers (second (down false (constantly false))))))
      (is (= #{"ci-net" "ci-net-theirs"} (:networks (second (down false (constantly false))))))
      (is (= #{"ci-data" "ci-data-theirs"} (:volumes (second (down false (constantly false)))))))
    (let [[_ left] (down true (constantly false))]
      (is (= [#{"ci-theirs" "ci-odd"} #{"ci-data-theirs"}] ((juxt :containers :volumes) left)) "a volume in use by none of them goes")
      (is (= #{"ci-net-theirs"} (:networks left))))
    (testing "unread is not none: nothing is removed"
      (doseq [[what deaf] {"containers" #(and (= "ps" (second %)) (some #{"label=nido-ci.owner"} %))
                           "networks" #(= ["network" "ls"] (subvec (vec %) 1 3))
                           "volumes" #(= ["volume" "ls"] (subvec (vec %) 1 3))}]
        (let [[r left] (down true deaf)]
          (is (instance? clojure.lang.ExceptionInfo r) what)
          (is (= (update-vals all (comp set keys)) left) what))))))

(deftest the-operators-chat-alone-runs-session-verbs-on-any-session
  (let [why (fn [labels verb] (runtime/session-scope-refusal labels (constantly #{}) {:verb verb :session "feat" :opts {:project "brian"}}))
        operator {"nido.clutch" "c" "nido.role" "chat" "nido.chat.role" "operator"}]
    (doseq [v ["down" "reset" "destroy" "restart" "up"]] (is (nil? (why operator v)) v))
    (testing "what else runs in the clutch does not, whatever it calls itself"
      (doseq [[who labels] {"a Job the operator opened" {"nido.clutch" "c" "nido.core.NIDO_CORE_WS" "operator:c"}
                            "a session" {"nido.role" "session" "nido.session" "brian/other"}
                            "a UI chat" {"nido.role" "chat" "nido.chat.role" "ui" "nido.session" "nido/c-1"}
                            "an explorer" {"nido.role" "chat" "nido.chat.role" "explorer"}
                            "one with the chat role's label alone" {"nido.chat.role" "operator"}
                            "one unread" nil}]
        (is (why labels "destroy") who)))
    (is (runtime/session-scope-refusal operator (constantly #{}) {:verb "destroy" :session "feat" :opts {}}) "a session of no project is none")))

(deftest a-chats-agent-and-the-clutchs-own-moves-are-the-control-sockets
  (let [labels {"nido.role" "chat" "nido.chat.role" "operator"}]
    (with-redefs [container/asker-of (constantly "nido-c-chat-x")
                  container/labels-of (constantly labels)]
      (doseq [verb [:chat :upgrade :prune-images]]
        (is (re-find #"control socket" (str (:refused (runtime/answer (fn [& _] (throw (ex-info "asked of the runtime" {})))
                                                                      {:verb verb :arg {:chat "x" :role :operator} :token "t"}
                                                                      {:privileged? false}))))
            (str verb " is refused the operator's chat too"))))))

(deftest a-recoverys-turn-acts-on-the-sessions-it-names-and-their-probes-alone
  ;; r3-sessions I1: the core grants a recovery's turn the sessions its UnitOfWork names
  ;; (`nido.core.release/ws-sessions`); a probe `<one of them>-probe-<n>` is its own too
  (let [ws-sessions {"uow-r" #{"brian/recover-1" "brian/feat-a"}}
        labels {"nido.core.NIDO_CORE_WORK" "uow-r"}
        why #(runtime/session-scope-refusal labels ws-sessions {:verb %1 :session %2 :opts {:project %3}})]
    (is (nil? (why "reset" "feat-a" "brian")) "a failed session it names")
    (is (nil? (why "destroy" "feat-a-probe-2" "brian")) "its probe")
    (is (nil? (why "destroy" "feat-a-probe-x9" "brian")))
    (is (why "destroy" "feat-b" "brian") "a session it does not name")
    (is (why "destroy" "feat-a-probe-" "brian") "a probe names its number")
    (is (why "destroy" "feat-a-probe-1/../x" "brian"))
    (is (why "destroy" "feat-a-probe-1" "fukan") "a probe is of the named session's project")
    (is (why "destroy" "feat-a-other" "brian"))
    (is (nil? (why "up" "anything" "brian")) "an up, as for anyone")
    (is (nil? (runtime/session-scope-refusal (assoc labels "nido.core.NIDO_CORE_WS" "operator:clutch") ws-sessions
                                             {:verb "reset" :session "feat-a" :opts {:project "brian"}}))
        "a Job labelled with its opener's workstream too: the UnitOfWork's sessions are still its own")))

(deftest the-clutchs-containers-are-listed-and-narrowed-to-a-project-and-session
  (let [line (fn [n state labels] (str "{\"Names\":\"" n "\",\"State\":\"" state "\",\"Status\":\"x\",\"Image\":\"i\",\"Labels\":\"" labels "\"}"))
        out (str/join "\n" [(line "nido-c-brian-feat-a" "exited" "nido.clutch=c,nido.session=brian/feat-a,other=1")
                             (line "nido-c-brian-feat-b" "running" "nido.clutch=c,nido.session=brian/feat-b")
                             (line "nido-c-brian-pg" "running" "nido.clutch=c,nido.service=brian/pg")
                             (line "nido-c-fukan-x" "running" "nido.clutch=c,nido.session=fukan/x")
                             (line "nido-c-verb-1" "running" "nido.clutch=c,nido.verb=up feat-a")
                             (line "nido-c-core" "running" "nido.clutch=c")
                             "not json"])
        names #(mapv :name %)]
    (is (= 6 (count (runtime/container-rows out nil nil))))
    (is (= {"nido.clutch" "c" "nido.session" "brian/feat-a"} (:labels (first (runtime/container-rows out "brian" "feat-a"))))
        "only nido.* labels")
    (is (= ["nido-c-brian-feat-a" "nido-c-brian-feat-b" "nido-c-brian-pg"] (names (runtime/container-rows out "brian" nil))))
    (is (= ["nido-c-brian-feat-a" "nido-c-brian-pg" "nido-c-verb-1"] (names (runtime/container-rows out "brian" "feat-a")))
        "the session's own, its project's services and the verbs working on it")))

(deftest a-cross-session-verb-asked-on-the-cores-socket-runs-nothing
  (let [calls (atom [])
        call (fn [argv _] (swap! calls conj argv)
               (if (and (= "inspect" (second argv)) (some #{"{{json .Config.Labels}}"} argv))
                 {:exit 0 :out "{\"nido.session\":\"brian/feat\"}\n"}
                 {:exit 0 :out "" :err ""}))]
    (with-redefs [container/asker-of (fn [_ t] (when (= "good" t) "nido-brian-feat-session"))]
      (let [r (runtime/answer call {:verb :session :token "good" :arg {:verb "destroy" :session "other" :opts {:project "brian"}}}
                              {:privileged? false})]
        (is (:refused r))
        (is (not-any? #(= "run" (second %)) @calls) "no verb container is started")))))

(deftest a-landing-asked-of-the-core-names-a-commit-and-whether-it-is-surface-only
  (is (nil? (runtime/landing-refusal {:commit "0123abcd" :surface-only? true})))
  (is (nil? (runtime/landing-refusal {:commit "0123abcd"})))
  (is (runtime/landing-refusal {:commit "main; rm -rf /"}))
  (is (runtime/landing-refusal {:commit "0123abcd" :surface-only? "yes"}))
  (let [started (atom nil)]
    (with-redefs [runtime/start-upgrader! (fn [_ o] (reset! started o) {:started "nido-b-upgrade"})]
      (let [r (runtime/start-landing! (fn [& _] {:exit 1}) {:commit "0123abcd" :surface-only? true :dir "/etc"}
                                      [:clutch {:name "m" :mothership? true}])]
        (is (:started r))
        (is (not (contains? @started :dir)) "no directory, the asker's or a checkout's: the upgrader builds nido's main")
        (is (= {:landed "0123abcd" :only "dashboard"} (select-keys @started [:landed :surface :only]))
            "whether the dashboard may move alone is the upgrader's own reading, never the asker's word"))))
  (is (= [":only" "dashboard"] (take-last 2 (runtime/upgrader-argv settings {:id "u1" :only "dashboard"})))))

(deftest only-the-mothership-lands
  ;; core I1 (round 6): a token holder on a clutch that follows release tags cannot put it onto main
  (let [started (atom nil)]
    (with-redefs [runtime/start-upgrader! (fn [_ o] (reset! started o) {:started "nido-b-upgrade"})]
      (doseq [cur [[:clutch {:name "brian" :mothership? false}] [:refused {:why "none"}]]]
        (reset! started nil)
        (let [r (runtime/start-landing! (fn [& _] {:exit 1}) {:commit "0123abcd"} cur)]
          (is (re-find #"only the mothership lands" (str (:refused r))) (pr-str cur))
          (is (nil? @started) "nothing is started")))
      (doseq [cur [[:clutch {:name "m" :mothership? true}] [:legacy "/h"]]]
        (is (:started (runtime/start-landing! (fn [& _] {:exit 1}) {:commit "0123abcd" :surface-only? true} cur)) (pr-str cur))))))

(deftest an-upgrade-is-under-way-only-while-its-container-runs
  ;; a record of one that died says nothing: only the runtime does
  (let [call (fn [status] (fn [[_ verb] _]
                            (if (and (= "inspect" verb) status)
                              {:exit 0 :out (json/generate-string [{:State {:Running (= "running" status) :Status status}}])}
                              {:exit 1 :err "No such object"})))]
    (is (true? (runtime/upgrading? (call "running"))))
    (is (false? (runtime/upgrading? (call "exited"))) "one that died and is still listed")
    (is (false? (runtime/upgrading? (call nil))))))

(deftest a-landing-is-served-by-a-release-that-holds-it
  (let [asked (atom [])
        call  (fn [holds?] (fn [argv _] (swap! asked conj (vec (take-last 2 argv)))
                             {:exit (if (holds? (last argv)) 0 1)}))]
    (with-redefs [runtime/dashboard-release (constantly nil)]
      (is (true? (runtime/landing-served? (call #{"0123456789ab"}) "c1" false "0123456789ab")))
      (is (= ["c1" "0123456789ab"] (last @asked)))
      (is (false? (runtime/landing-served? (call #{}) "c1" false "0123456789ab")))
      (is (false? (runtime/landing-served? (call (constantly true)) "c1" false "dev")) "a release that names no commit holds nothing"))
    (with-redefs [runtime/dashboard-release (constantly {:image "sha256:x" :release "ddddddddddd1"})]
      (is (true? (runtime/landing-served? (call #{"ddddddddddd1"}) "c1" true "0123456789ab")) "the dashboard's alone")
      (is (false? (runtime/landing-served? (call #{"ddddddddddd1"}) "c1" false "0123456789ab"))))))

(deftest what-git-did-not-answer-is-not-that-a-service-is-older
  ;; a service whose base could not be read was taken for one behind the landing, and so taken back
  (let [c    "aaaaaaaaaaaa"
        call (fn [ancestor has] (fn [argv _] (if (some #{"--is-ancestor"} argv) ancestor
                                                 (if (has (first (str/split (last argv) #"\^"))) {:exit 0 :out "x"} {:exit 1 :out ""}))))
        read (fn [rel call] (with-redefs [runtime/dashboard-release (constantly nil)]
                              [(runtime/landing-served? call c false rel) (some? (runtime/landing-unread call c false rel))]))
        d    "0123456789ab"]
    (is (= [true false]  (read d (call {:exit 0} #{}))))
    (is (= [false false] (read d (call {:exit 1} #{}))) "git says it does not")
    (is (= [false false] (read d (call {:exit 128} #{d}))) "a landing the store does not have yet is held by none it has")
    (is (= [false true]  (read d (call {:exit 128} #{c}))) "a base it does not have")
    (is (= [false true]  (read d (call {:timed-out true} #{d c}))))
    (is (= [false true]  (read "dev" (call {:exit 0} #{}))) "a release that names no commit")
    (is (re-find #"release dev holds the landing.*`bb nido:core:upgrade`" (with-redefs [runtime/dashboard-release (constantly nil)]
                                                                            (runtime/landing-unread (call {:exit 0} #{}) c false "dev")))
        "the person is told which release, and what settles it")
    (with-redefs [runtime/dashboard-release (constantly {:image "i" :release "bbbbbbbbbbbb"})]
      (is (nil? (runtime/landing-onto (call {:timed-out true} #{c}) c true)) "nor is it known then what the landing goes onto"))
    (testing "what main holds"
      (let [main (fn [r-main r-rev in] (runtime/origin-reading
                                        (fn [argv _] (cond (some #{"--is-ancestor"} argv) in
                                                           (re-find #"refs/heads/main" (last argv)) r-main :else r-rev)) c))
            ok {:exit 0 :out "f"}]
        (is (= {:commit "f"} (main ok ok {:exit 0})))
        (is (= {:none true} (main ok ok {:exit 1})))
        (is (= {:none true} (main ok {:exit 1 :out ""} nil)))
        (doseq [r [(main {:exit 1 :out ""} ok {:exit 0}) (main ok {:timed-out true} nil) (main ok ok {:exit 128})]]
          (is (string? (:unread r))))))))

(deftest a-prepare-only-making-has-an-id-of-its-own
  (let [ids (atom [])]
    (with-redefs [runtime/landing-served? (constantly false)
                  runtime/start-maker!    (fn [_ o] (swap! ids conj (:id o)) {:started "m"})
                  runtime/start-upgrader! (fn [_ o] (swap! ids conj (:id o)) {:started "u"})]
      (doseq [a [{:prepare? true} {:surface-only? true}]]
        (runtime/start-landing! (constantly {:exit 1}) (assoc a :commit "0123abcd") [:legacy "/h"])))
    (is (re-matches #"prep-[0-9a-f]{12}" (first @ids)) "so nobody lists it as an upgrade")
    (is (re-matches #"land-[0-9a-f]{12}" (second @ids)))))

(defn- listed-runtime
  "A runtime over containers `ctrs` ({name {:id :running?}}), recording in `did` what ends or starts one;
   `down` a set of the verbs it answers nothing to."
  [ctrs did & [down]]
  (fn [[_ verb & more] _]
    (cond
      (contains? (set down) verb) {:exit 1 :err "Cannot connect to the Docker daemon"}
      (= "ps" verb)      {:exit 0 :out (str/join "\n" (for [[n {:keys [id]}] ctrs] (str id " " n)))}
      (= "inspect" verb) (if-let [c (get ctrs (last more))]
                           {:exit 0 :out (json/generate-string [{:Id (:id c) :State {:Running (:running? c) :Status "x"}}])}
                           {:exit 1 :err "Error: No such container"})
      :else (do (swap! did conj (into [verb] more)) {:exit 0 :out ""}))))

(deftest a-maker-runs-or-not-as-the-runtime-says
  (with-aside
    (let [n    (str "nido-" (System/getenv "NIDO_CLUTCH") "-make-u1")
          says (fn [ctrs & [down]] (runtime/maker-running (listed-runtime ctrs (atom []) down) "u1"))]
      (is (= {:running true} (says {n {:id "a" :running? true}})))
      (is (= {:running false} (says {n {:id "a" :running? false}})))
      (is (= {:running false} (says {})))
      (is (:refused (says {} ["inspect"])) "no answer is not that it is gone")
      (is (:refused (runtime/maker-running (listed-runtime {} (atom [])) "u1; rm"))))))

(deftest a-new-making-ends-what-a-killed-maker-left
  (with-aside
    (let [clear (fn [ctrs & [down]] (let [did (atom [])] [(#'runtime/end-orphaned-makings! (listed-runtime ctrs did down) "b") @did]))
          data  {"nido-b-data-u1" {:id "d1" :running? true} "nido-b-data-u2" {:id "d2" :running? true}
                 "nido-b-make-u2" {:id "m2" :running? true} "nido-b-core" {:id "c" :running? true}}]
      (with-redefs [runtime/maker-running (fn [call id] (if-let [c (try (runtime/inspect call (str "nido-b-make-" id)) (catch Exception _ :unread))]
                                                          (if (= :unread c) {:refused "unread"} {:running (get-in c ["State" "Running"])})
                                                          {:running false}))]
        (is (= [nil [["rm" "-f" "d1"]]] (clear data)) "by its id; one whose maker runs goes on")
        (is (= [nil []] (clear {})))
        (testing "what is not known starts nothing and ends nothing"
          (doseq [down [["ps"] ["inspect"]]]
            (let [[why did] (clear data down)] (is (string? why)) (is (= [] did))))))
      (testing "before a making starts, which does not where that could not be done"
        (doseq [[left answer runs] [[nil {:started "nido-b-make-u9"} 1] ["it runs yet" {:refused "it runs yet"} 0]]]
          (let [ran (atom 0) asked (atom [])]
            (with-redefs [runtime/own-settings (constantly {:clutch "b"})
                          runtime/running-settings (constantly {:clutch "b"})
                          runtime/inspect (constantly nil)
                          runtime/upgrader-argv (constantly ["make"])
                          runtime/end-orphaned-makings! (fn [_ clutch] (swap! asked conj [clutch @ran]) left)]
              (is (= answer (runtime/start-maker! (fn [& _] (swap! ran inc) {:exit 0}) {:id "u9"})))
              (is (= [["b" 0]] @asked))
              (is (= runs @ran)))))))))

(deftest what-runs-in-a-release-s-container-is-run-again-after-one-cut-off
  (let [run (fn [ctrs answer]
              (let [did (atom []) call (listed-runtime ctrs did)]
                [(runtime/run-data! (fn [argv o] (if (= "run" (second argv)) (do (swap! did conj ["run"]) answer) (call argv o)))
                                    (assoc settings :clutch "b") "import" ["x"] {:timeout-ms 1000}) @did]))
        left {"nido-b-data-import" {:id "d" :running? true}}
        rm   ["rm" "-f" "nido-b-data-import"]]
    (is (= [{:exit 0} [rm ["run"]]] (run left {:exit 0})) "one of its name is out of the way first")
    (is (= [{:exit 3} [["run"]]] (run {} {:exit 3})))
    (is (= [["run"] rm] (second (run {} {:timed-out true}))) "one past its time is ended")
    (is (:not-started (first (run {} {:exit 125 :err "Conflict. The name is in use"}))) "one the runtime did not make never ran")))

(deftest a-landing-goes-onto-its-own-commit-or-the-one-the-dashboard-is-past-it-on
  (let [holds (fn [& pairs] (fn [argv _] (cond (some #{"--is-ancestor"} argv) {:exit (if (some #{(vec (take-last 2 argv))} pairs) 0 1)}
                                               (some #{"rev-parse"} argv) {:exit 0 :out (str/replace (last argv) "^{commit}" "")}
                                               :else {:exit 1 :out ""})))
        onto  (fn [dash call & [dash-only? core]]
                (with-redefs [runtime/dashboard-release (constantly (when dash {:image "i" :release dash}))]
                  (runtime/landing-onto call "aaaaaaaaaaaa" (boolean dash-only?) (or core "000000000000"))))]
    (is (= "aaaaaaaaaaaa" (onto nil (holds))))
    (is (= "bbbbbbbbbbbb" (onto "bbbbbbbbbbbb" (holds ["aaaaaaaaaaaa" "bbbbbbbbbbbb"] ["bbbbbbbbbbbb" "refs/heads/main"]))) "not taken back")
    (is (nil? (onto "bbbbbbbbbbbb" (holds ["aaaaaaaaaaaa" "bbbbbbbbbbbb"]))) "nor onto a commit nido's main does not hold")
    (is (= "aaaaaaaaaaaa" (onto "bbbbbbbbbbbb" (holds))) "an older one is")
    (testing "a core past it, whose upgrade left the dashboard behind, is not taken back either"
      (let [core "cccccccccccc" past (holds ["aaaaaaaaaaaa" core] [core "refs/heads/main"])]
        (is (= core (onto "bbbbbbbbbbbb" past false core)))
        (is (= "aaaaaaaaaaaa" (onto "bbbbbbbbbbbb" past true core)) "the dashboard alone goes onto its landing")))
    (testing "of two past it, the one further on"
      (let [call (holds ["aaaaaaaaaaaa" "bbbbbbbbbbbb"] ["aaaaaaaaaaaa" "cccccccccccc"] ["bbbbbbbbbbbb" "cccccccccccc"]
                        ["bbbbbbbbbbbb" "refs/heads/main"] ["cccccccccccc" "refs/heads/main"])]
        (is (= "cccccccccccc" (onto "bbbbbbbbbbbb" call false "cccccccccccc") (onto "cccccccccccc" call false "bbbbbbbbbbbb")))))))

(deftest a-landing-s-upgrade-goes-onto-the-image-its-data-was-made-by
  (let [c "0123abcd" image (str "sha256:" (apply str (repeat 64 "a")))
        run (fn [arg prepared & {:keys [served? onto image? unread] :or {served? false onto c image? true}}]
              (let [did (atom nil)]
                (with-redefs [runtime/landing-served?  (constantly served?)
                              runtime/landing-unread   (constantly unread)
                              runtime/landing-onto     (constantly onto)
                              runtime/image-id         (fn [_ i] (when image? i))
                              runtime/start-maker!     (fn [_ o] (reset! did [:maker (dissoc o :id)]) {:started "m"})
                              runtime/start-upgrader!  (fn [_ o] (reset! did [:upgrader (dissoc o :id)]) {:started "u"})]
                  [(dissoc (runtime/start-landing! (constantly {:exit 0}) (assoc arg :commit c) [:legacy "/h"] (constantly prepared)) :id) @did])))
        made {:groups "g" :onto c :image image :release "r"}
        none {:refused "the board's data for it does not stand" :unprepared? true}]
    (is (= [{:started "m"} [:maker {:prepare true :landed c}]] (run {:prepare? true} nil)))
    (is (= [{:started "u"} [:upgrader {:image image :release "r" :readings "g" :landed c}]] (run {} made)))
    (is (= [none nil] (run {} nil)) "nothing is built or moved without it")
    (is (= [none nil] (run {} made :onto "ffffffff")) "nor onto another commit than it was made of")
    (is (= [none nil] (run {} made :image? false)) "nor where its image is gone")
    (is (= [none nil] (run {} (assoc made :image "nido:two"))) "nor onto what a tag names")
    (is (= [{:started "u"} [:upgrader {:only "dashboard" :landed c}]] (run {:surface-only? true} nil)) "the dashboard goes on from nothing")
    (testing "nothing is moved while it is not known whether a service would be taken back"
      (is (= [{:refused "unread"} nil] (run {} made :unread "unread")))
      (is (= [{:refused "whether what serves runs a release past the landing could not be read"} nil] (run {} made :onto nil)))
      (is (= [{:started "m"} [:maker {:prepare true :landed c}]] (run {:prepare? true} nil :unread "unread"))
          "one that fetches main first asks it itself, once it has"))
    (doseq [arg [{} {:prepare? true} {:surface-only? true}]]
      (is (= [{:already c} nil] (run arg made :served? true)) "what serves holds it already"))))

(deftest an-upgrade-request-names-the-whole-clutch-or-the-dashboard-alone
  (is (nil? (runtime/upgrade-refusal {:id "u1" :only "dashboard"})))
  (is (nil? (runtime/upgrade-refusal {:id "u1" :only :dashboard})))
  (is (runtime/upgrade-refusal {:id "u1" :only "core"})))

;; carried from main e408cf53: a Surface-only landing moves the dashboard alone
(defn- move-dashboard
  "`serves?` true: the new dashboard serves; false: it does not, and the one put back does."
  [call serves?]
  (let [asked (atom 0)]
    (runtime/upgrade-dashboard! call {:clutch "b" :image "nido:two"
                                      :dashboard-serves (fn [_] (when (and (not serves?) (= 1 (swap! asked inc))) "no answer"))
                                      :log (fn [_])})))

(deftest the-dashboard-alone-moves-onto-a-release-only-once-it-serves
  (with-aside
    (testing "it serves: the dashboard runs the new release by its content; nothing else is touched"
      (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
            r (move-dashboard call true)]
        (is (= {:live "two" :only :dashboard :core "one"} r) (pr-str r))
        (is (= (pinned "nido:two") (get-in @ctrs ["nido-b-dashboard" :image])))
        (is (= "two" (get-in @ctrs ["nido-b-dashboard" :labels "nido.release"])))
        (is (every? #(= "nido:one" (get-in @ctrs [% :image])) ["nido-b-core" "nido-b-intake" "nido-b-cli"]))
        (is (not-any? #(and (#{"stop" "rm" "rename" "run"} (second %))
                            (some #{"nido-b-core" "nido-b-intake" "nido-b-cli"} %)) @log)
            "the core, intake and the cli are never stopped")
        (is (not (contains? @ctrs "nido-b-dashboard-prev")))
        (is (not (fs/exists? *aside*)))
        (is (= {:image (pinned "nido:two") :release "two"} (runtime/dashboard-release call))
            "recorded: a bring-up starts a missing dashboard on it")))
    (testing "a release that is another tree outside the dashboard than the core's: refused, nothing stopped"
      (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
            _ (swap! ctrs vary-meta assoc :folds {"nido:one" {:sources '{a "1" b "1" c "1"}} (pinned "nido:two") {:sources '{a "1" b "2" c "2"}}})
            r (move-dashboard call true)]
        (is (= {:wider? true :refused "release two differs from the running core (one) outside the dashboard: b and 1 more. Upgrade all three with nido core:upgrade"} r))
        (is (not-any? #(= "stop" (second %)) @log))))
    (testing "it does not serve: the dashboard it ran is back, running"
      (let [{:keys [ctrs call]} (fake-runtime "nido:one")
            r (move-dashboard call false)]
        (is (= "one" (:restored r)) (pr-str r))
        (is (= {:image "nido:one" :running true} (select-keys (get @ctrs "nido-b-dashboard") [:image :running])))
        (is (not (fs/exists? *aside*)))))
    (testing "nor does the one put back: where the dashboard serves nowhere, that is what is said"
      (let [{:keys [call]} (fake-runtime "nido:one")
            r (runtime/upgrade-dashboard! call {:clutch "b" :image "nido:two" :log (fn [_])
                                                :dashboard-serves (constantly "gives no answer")})]
        (is (= "one" (:unrestored r)) (pr-str r))
        (is (not (contains? r :restored)))
        (is (str/includes? (:why r) "the previous dashboard gives no answer") (pr-str r))
        (fs/delete-if-exists *aside*)))
    (testing "nor can the one put back be asked: that is answered too, never thrown"
      (let [{:keys [call]} (fake-runtime "nido:one") asked (atom 0)
            r (runtime/upgrade-dashboard! call {:clutch "b" :image "nido:two" :log (fn [_])
                                                :dashboard-serves (fn [_] (if (= 1 (swap! asked inc)) "no answer" (throw (ex-info "no name" {}))))})]
        (is (= "one" (:unrestored r)) (pr-str r))
        (is (re-find #"the previous dashboard could not be asked: .*no name" (:why r)))
        (fs/delete-if-exists *aside*)))
    (testing "a put-back that threw is no word on whether the previous one serves: that is asked"
      (doseq [[what {:keys [fails after? serves unread?]} answer said]
              [["started, the answer lost" {:fails "start" :after? true} :restored #"putting back the dashboard: "]
               ["started, the answer lost, and it does not serve" {:fails "start" :after? true :serves "gives no answer"}
                :unrestored #"the previous dashboard gives no answer"]
               ["the new one could not be removed, and answers now" {:fails "rm"} :unrestored #"the previous dashboard does not serve: it is not back"]
               ["what holds the name could not be read" {:fails "rm" :unread? true} :unrestored #"the previous dashboard could not be asked: .*it is back"]]]
        (testing what
          (let [{:keys [ctrs call]} (fake-runtime "nido:one") asked (atom 0) threw? (atom false)
                call' (fn [argv o]
                        (let [verb (second argv) prev? (contains? @ctrs "nido-b-dashboard-prev")]
                          (cond
                            (and unread? @threw? (= "inspect" verb)) {:exit 1 :err "cannot connect"}
                            (and (= fails verb) (= "nido-b-dashboard" (last argv)) (or prev? (= "start" verb)))
                            (do (when after? (call argv o)) (reset! threw? true) {:exit 1 :err "lost connection"})
                            (= "inspect" verb)
                            (update (call argv o) :out
                                    #(some-> % (str/replace-first "{" (str "{\"Id\":" (pr-str (get-in @ctrs [(last argv) :image])) ","))))
                            :else (call argv o))))
                r (runtime/upgrade-dashboard! call' {:clutch "b" :image "nido:two" :log (fn [_])
                                                     :dashboard-serves (fn [_] (if (= 1 (swap! asked inc)) "no answer" serves))})]
            (is (= "one" (get r answer)) (pr-str r))
            (is (= 1 (count (select-keys r [:restored :unrestored]))))
            (is (re-find said (str (:why r))) (pr-str r))
            (is (= (= :unrestored answer) (fs/exists? *aside*)) "set aside until it is seen to serve again")
            (fs/delete-if-exists *aside*)))))
    (testing "an upgrade cut off is put back before a move: nothing is stopped"
      (let [{:keys [call log]} (fake-runtime "nido:one")]
        (spit *aside* (pr-str {:old "nido:one" :new "nido:two" :roles [:core]}))
        (is (:again? (move-dashboard call true)) "and it may be tried again")
        (is (not-any? #(= "stop" (second %)) @log))
        (fs/delete *aside*)))))

(deftest a-dashboard-move-cut-off-is-put-back-by-the-same-recovery
  (with-aside
    (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
      ;; what a kill of the upgrader between the dashboard's set-aside and its new start leaves
      (swap! ctrs #(-> % (dissoc "nido-b-dashboard")
                       (assoc "nido-b-dashboard-prev" {:image "nido:one" :running false :labels {}})))
      (spit *aside* (pr-str {:old "nido:one" :new (pinned "nido:two") :roles [:dashboard]}))
      (is (= {:recovered [:dashboard]} (recover call)))
      (is (= {:image "nido:one" :running true} (select-keys (get @ctrs "nido-b-dashboard") [:image :running])))
      (is (not (fs/exists? *aside*))))))

(deftest a-clutch-runs-in-the-zone-it-was-brought-up-in
  (testing "every container that acts for the clutch is given it"
    (doseq [[what argv] (merge (into {} (map (fn [r] [r (runtime/role-argv settings r)])) runtime/roles)
                               {:upgrader (runtime/upgrader-argv settings {:id "u1"})
                                :verb (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "s1" :opts {}})})]
      (is (= ["TZ=Asia/Tokyo"] (filter #(str/starts-with? % "TZ=") (pairs argv "-e"))) (str what))
      (is (some #{"nido.zone=Asia/Tokyo"} (pairs argv "--label")) (str what))))
  (with-aside
    (let [up (fn [f zone]
               (runtime/up! (:call f) (cond-> (dissoc (runtime/pinned-settings (:call f) settings) :zone)
                                        zone (assoc :zone zone))))
          bare #(let [f (fake-runtime "nido:one")] (swap! (:ctrs f) (fn [m] (with-meta {} (meta m)))) (reset! (:log f) []) f)
          tz-of (fn [f n] (some (fn [a] (when (and (= "run" (second a)) (some #{n} (pairs a "--name")))
                                          (some #(second (re-matches #"TZ=(.*)" %)) (pairs a "-e"))))
                                @(:log f)))]
      (testing "a first bring-up that names none, or no zone, makes nothing and names the way to say it"
        (doseq [z [nil "" "Europe/Nowhere" "+02:00" "../../etc/passwd"] :let [f (bare)
                                                            e (try (up f z) nil (catch clojure.lang.ExceptionInfo e e))]]
          (is (= :zone (:refused (ex-data e))) (pr-str z))
          (is (str/includes? (str (some-> e ex-message)) "readlink /etc/localtime") (pr-str z))
          (is (empty? (remove #(#{"inspect" "image"} (second %)) @(:log f))) (pr-str z))))
      (testing "one that names it starts every role in it"
        (let [f (bare)]
          (up f "Europe/Paris")
          (doseq [r runtime/roles] (is (= "Europe/Paris" (tz-of f (get (runtime/names "b") r))) (str r)))))
      (testing "a later one reads it off the containers, and does not apply another, which it says"
        (doseq [[zone kept?] [[nil false] ["Asia/Tokyo" false] ["Europe/Paris" true]]]
          (let [f (fake-runtime "nido:one")]
            (swap! (:ctrs f) #(-> % (assoc-in ["nido-b-core" :labels]
                                              (into {} (map (fn [l] (str/split l #"=" 2)))
                                                    (pairs (runtime/role-argv settings :core) "--label")))
                                  (dissoc "nido-b-cli")))
            (let [did (up f zone)]
              (is (= "Asia/Tokyo" (tz-of f "nido-b-cli")) (pr-str zone))
              (is (= kept? (= :zone-kept (:did (last did)))) (pr-str did))
              (when kept? (is (every? #(str/includes? (:why (last did)) %) ["Asia/Tokyo" "Europe/Paris" "nido:runtime:down"]))))))))))

(deftest bring-up-starts-a-missing-dashboard-on-its-own-release
  (with-aside
    (let [{:keys [ctrs call]} (fake-runtime "nido:one")]
      (spit (runtime/releases-file) (pr-str {:dashboard (pinned "nido:two") :dashboard-release "two"}))
      (swap! ctrs dissoc "nido-b-dashboard")
      (let [did (runtime/up! call (runtime/pinned-settings call settings))]
        (is (some #(= {:name "nido-b-dashboard" :did :started} %) did) (pr-str did))
        (is (= (pinned "nido:two") (get-in @ctrs ["nido-b-dashboard" :image])))))))

;; ── housekeeping (r2-core I8, decision 15) ───────────────────────────────────

(deftest pruning-keeps-what-any-clutch-records-and-never-forces
  (let [id #(str "sha256:" (apply str (repeat 64 %)))
        machine (str (fs/create-temp-dir {:prefix "machine"}))
        prune (fn [{:keys [other running lists base homeless]}]
                (with-aside
                  (let [rm (atom [])
                        call (fn [argv _]
                               (case (second argv)
                                 "images" {:exit 0 :out (cond (some #{"reference=nido"} argv)
                                                              (str "nido:cur " (id "1") "\nnido:prev " (id "2") "\nnido:old " (id "3")
                                                                   "\nnido:held " (id "4") "\nnido:theirs " (id "6") "\nnido:<none> " (id "5") "\n")
                                                              (some #{"reference=nido-runtime"} argv)
                                                              (str "nido-runtime:0123456789ab " (id "a") "\nnido-runtime:ba9876543210 " (id "b")
                                                                   "\nnido-runtime:b-0123456789ab " (id "c") "\nnido-runtime:latest " (id "d") "\n")
                                                              :else (str lists))}
                                 "ps"    {:exit 0 :out (if (some #{(str "ancestor=" (id "4"))} argv) "abc\n" "")}
                                 "image" (if (= "inspect" (nth argv 2))
                                           {:exit 0 :out (str (if (str/includes? (nth argv 4) "nido.base") (get base (last argv) (id "a")) (last argv)) "\n")}
                                           (do (swap! rm conj (vec argv)) {:exit 0}))
                                 {:exit 0}))]
                    (spit (runtime/releases-file) (pr-str {:current (id "1") :previous (id "2")}))
                    (when other (fs/create-dirs (fs/path machine "core")) (spit (str (fs/path machine "core/releases.edn")) (pr-str other)))
                    (when-not other (fs/delete-if-exists (fs/path machine "core/releases.edn")))
                    (with-redefs [clutch/clutches (constantly (when-not (= :alone running)
                                                                (cond-> [{:name "other" :home machine}]
                                                                  homeless (conj {:name "x" :band [12800 16799] :home (str machine "/homes/x")}))))]
                      (assoc (runtime/prune-images! call) :asked @rm)))))]
    (try
      (let [r (prune {:other {:current (id "6")}})]
        (is (= #{"nido:old" "nido-runtime:ba9876543210" "nido-runtime:b-0123456789ab"} (set (:removed r)))
            "a release no clutch records, the runtime image none of the kept was built on, and what a cut-off build left")
        (is (= #{"nido:cur" "nido:prev" "nido:held" "nido:theirs" "nido-runtime:0123456789ab"} (set (:kept r)))
            "one any container was created from, and the one another clutch goes back to, are kept")
        (is (not-any? #(some #{"nido:held" "nido:cur" "nido:prev" "nido:theirs" "nido-runtime:latest"} %) (:asked r)) "and never even asked to go")
        (is (not-any? #(some #{"-f" "--force"} %) (:asked r))))
      (let [r (prune {:other nil})]
        (is (= [] (:removed r) (:asked r)))
        (is (str/includes? (:why r) "clutch other") "another clutch's record that cannot be read keeps everything"))
      (is (str/includes? (str (:why (prune {:other {:current (id "6")} :homeless true}))) "clutch x")
          "one whose home cannot be looked for, the directory it lay in not there, keeps everything")
      (fs/create-dirs (fs/path machine "homes"))
      (testing "a clutch the registry lists with no home keeps nothing, and stops nothing"
        (is (some #{"nido:old"} (:removed (prune {:other {:current (id "6")} :homeless true}))))
        (is (str/includes? (str (:why (prune {:other nil :homeless true}))) "clutch other") "one whose home is there still does")
        (fs/create-dirs (fs/path machine "homes" "x"))
        (is (str/includes? (str (:why (prune {:other {:current (id "6")} :homeless true}))) "clutch x")))
      (is (= ["nido:old"] (:removed (prune {:other {:current (id "6")} :base {(id "2") ""}})))
          "a kept release that does not say what it was built on keeps every runtime image")
      (is (str/includes? (str (:why (prune {:other {:current "nido:gone"}}))) "the release nido:gone names no image")
          "a release named by a tag nothing resolves keeps everything")
      (finally (fs/delete-tree machine)))))

(deftest the-sweep-removes-ended-verbs-even-without-an-exit-and-old-leftovers
  (let [home (str (fs/create-temp-dir {:prefix "sweep"}))
        day  (* 24 3600 1000)
        old  (- (System/currentTimeMillis) (* 40 day))
        mk   (fn [p age] (let [f (java.io.File. (str home "/" p))] (.mkdirs (.getParentFile f)) (spit f "x") (.setLastModified f age)
                           (.setLastModified (.getParentFile f) age)))
        fmt  (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss Z")
        at   #(.format (java.time.ZonedDateTime/ofInstant (java.time.Instant/ofEpochMilli %) (java.time.ZoneId/of "UTC")) fmt)
        removed (atom [])
        call (fn [argv _]
               (cond
                 (some #{"label=nido.role=chat"} argv) {:exit 0 :out ""}
                 (and (= "ps" (second argv)) (some #{"status=exited"} argv))
                 {:exit 0 :out (str "nido-b-verb-aaaaaaaaaaaa|" (at old) " UTC\n"
                                    "nido-b-verb-bbbbbbbbbbbb|" (at (System/currentTimeMillis)) " UTC\n")}
                 (= "ps" (second argv)) {:exit 0 :out "nido-b-verb-cccccccccccc\n"}
                 (= "rm" (second argv)) (do (swap! removed conj (last argv)) {:exit 0})
                 :else {:exit 0}))]
    (try
      (mk "runtime/verbs/aaaaaaaaaaaa/out" old)
      (mk "runtime/verbs/cccccccccccc/out" old)
      (mk "runtime/build/b1/Dockerfile" old)
      (mk "core/upgrades/u1.log" old)
      (mk "core/upgrades/aside.edn" old)
      (mk "core/upgrades/u2.log" (System/currentTimeMillis))
      (let [r (runtime/sweep! call home)]
        (is (= ["nido-b-verb-aaaaaaaaaaaa"] @removed)
            "an ended verb a day old goes, whether or not it wrote its exit (OOM-killed); a newer one stays")
        (is (= 1 (:containers r))))
      (is (not (fs/exists? (str home "/runtime/verbs/aaaaaaaaaaaa"))))
      (is (fs/exists? (str home "/runtime/verbs/cccccccccccc")) "a verb's directory a container still holds stays")
      (runtime/sweep! (fn [argv o] (if (= "ps" (second argv)) {:exit 1 :err "Cannot connect to the Docker daemon"} (call argv o))) home)
      (is (fs/exists? (str home "/runtime/verbs/cccccccccccc")) "nor where the containers could not be listed")
      (is (not (fs/exists? (str home "/runtime/build/b1"))))
      (is (not (fs/exists? (str home "/core/upgrades/u1.log"))))
      (is (fs/exists? (str home "/core/upgrades/u2.log")))
      (is (fs/exists? (str home "/core/upgrades/aside.edn")) "an upgrade's record is never swept")
      (finally (fs/delete-tree home)))))

(defn- with-gates
  "The fake runtime of `image` with the clutch's gate, CI gate and signer running on it, as the bootstrap
   starts them."
  [image]
  (let [rt (fake-runtime image)]
    (doseq [argv [(runtime/gate-argv (assoc settings :image image)) (runtime/ci-gate-argv (assoc settings :image image))
                  (runtime/signer-argv (assoc settings :image image))]]
      ((:call rt) argv {}))
    rt))

(deftest the-host-replaces-the-gates-and-a-gate-is-never-down
  ;; decision 1: what `nido:runtime:gates:replace` runs, from the runtime's host
  (let [new (pinned "nido:two")]
    (testing "both replaced onto the image the core runs: renamed aside while serving, the new one run
              under the name, the old one stopped only once the new one says it serves"
      (let [{:keys [ctrs call log]} (with-gates "nido:one")
            _ (swap! ctrs update "nido-b-core" assoc :image new)
            _ (reset! log [])
            r (runtime/replace-gates! call "b" new)]
        (is (= {:ci-gate :replaced :gate :replaced :signer :replaced} r))
        (is (= new (get-in @ctrs ["nido-b-gate" :image]) (get-in @ctrs ["nido-b-ci-gate" :image]) (get-in @ctrs ["nido-b-signer" :image])))
        (is (not-any? #(str/ends-with? % "-prev") (keys @ctrs)) "nothing kept aside once they serve")
        (let [steps (mapv #(vec (take 2 %)) (filter #(some #{"nido-b-gate" "nido-b-gate-prev"} %) @log))
              at #(.indexOf ^java.util.List steps %)]
          (is (< (at ["docker" "rename"]) (at ["docker" "run"]) (at ["docker" "stop"]))
              (str "renamed aside, the new one run, only then the old one stopped: " steps)))
        (is (= {:ci-gate :current :gate :current :signer :current} (runtime/replace-gates! call "b" new)) "and again: nothing to do")))
    (testing "a gate that does not serve is removed and the one before renamed back, never stopped"
      (with-redefs-fn {#'runtime/gate-serve-ms 300}
        (fn [] (let [{:keys [ctrs call log]} (with-gates "nido:one")
               _ (swap! ctrs vary-meta assoc :mute #{new})
               r (runtime/replace-gates! call "b" new)]
           (is (str/starts-with? (str (:gate r)) "kept: it did not serve") (pr-str r))
           (is (= "nido:one" (get-in @ctrs ["nido-b-gate" :image]) (get-in @ctrs ["nido-b-ci-gate" :image])))
           (is (every? #(get-in @ctrs [% :running]) ["nido-b-gate" "nido-b-ci-gate"]))
           (is (not-any? #(and (= "stop" (second %)) (some #{"nido-b-gate-prev" "nido-b-gate"} %)) @log)
               "the gate that served was never stopped")))))
    (testing "a new gate that cannot be read is asked again, and one never read is not taken to serve"
      (with-redefs-fn {#'runtime/gate-serve-ms 300}
        (fn []
          (doseq [[what res] not-gone]
            (let [{:keys [ctrs call]} (with-gates "nido:one")
                  ran?  #(= new (get-in @ctrs ["nido-b-gate" :image]))
                  r     (runtime/replace-gates! (deaf-to call #(and (ran?) ((inspects? "nido-b-gate") %)) res) "b" new)]
              (is (str/starts-with? (str (:gate r)) "kept: it did not serve") (str what ": " (pr-str r)))
              (is (= "nido:one" (get-in @ctrs ["nido-b-gate" :image])) what)
              (is (nil? (get @ctrs "nido-b-gate-prev")) what))))))
    (testing "a -prev a cut-off replacement left, with no gate under the name: put back first"
      (let [{:keys [ctrs call]} (with-gates "nido:one")]
        (swap! ctrs #(-> % (assoc "nido-b-gate-prev" (get % "nido-b-gate")) (dissoc "nido-b-gate")))
        (is (= :replaced (:gate (runtime/replace-gates! call "b" new))))
        (is (= new (get-in @ctrs ["nido-b-gate" :image])))
        (is (nil? (get @ctrs "nido-b-gate-prev")))))))

(deftest the-signing-key-is-mounted-by-the-signer-alone-and-its-socket-by-all-that-commit
  ;; decision 18
  (let [mounts #(set (pairs % "--mount"))
        key?   (fn [argv] (some #(str/includes? % "src=nido-b-signer-key") (mounts argv)))
        socket "type=volume,src=nido-b-signer,dst=/nido/signer,readonly"
        s      (runtime/signer-argv settings)
        others (merge (into {} (map (fn [r] [r (runtime/role-argv settings r)])) runtime/roles)
                      {:upgrader (runtime/upgrader-argv settings {:id "u1"}) :import (runtime/import-argv settings "/x" [])
                       :verb (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "s1" :opts {}})})]
    (is (= #{"type=volume,src=nido-b-signer-key,dst=/nido/signer-key,readonly" "type=volume,src=nido-b-signer,dst=/nido/signer"} (mounts s)))
    (is (= ["none"] (pairs s "--network")))
    (is (= ["ALL"] (pairs s "--cap-drop")))
    (is (empty? (pairs s "--label")) "nothing that passes a gate acts on it")
    (is (= ["none"] (pairs (runtime/signer-key-argv settings false) "--network")) "nor has what makes the key a network")
    (doseq [[what argv] others]
      (is (contains? (mounts argv) socket) (str what))
      (is (not (key? argv)) (str what))
      (is (some #{"JJ_CONFIG=/etc/nido/jj-signing.toml"} (pairs argv "-e")) (str what))
      (is (some #{"GIT_CONFIG_KEY_0=commit.gpgSign"} (pairs argv "-e")) (str what)))
    (doseq [g [(runtime/gate-argv settings) (runtime/ci-gate-argv settings)]]
      (is (not-any? #(str/includes? (str %) "signer") g) "a gate commits nothing"))))

(deftest bring-up-starts-the-signer-before-anything-that-commits
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
          ;; but for what makes the volumes ready and registers the clutch, removed once they end
          ran #(remove (fn [n] (re-find #"-(volume-init|keep-check|register)-" (str n)))
                       (keep (fn [a] (when (= "run" (second a)) (first (pairs a "--name")))) @log))]
      (swap! ctrs (fn [m] (with-meta {} (meta m))))
      (let [did (runtime/up! call (runtime/pinned-settings call settings))]
        (is (= ["nido-b-signer" "nido-b-gate" "nido-b-ci-gate"] (take 3 (keep identity (ran)))))
        (is (= {:name "nido-b-signer" :did :started :public "ssh-ed25519 AAAA nido-b-signing" :made? false} (first did))))
      (testing "again: left as it is; stopped, started again"
        (is (= :running (:did (first (runtime/up! call (runtime/pinned-settings call settings))))))
        (swap! ctrs assoc-in ["nido-b-signer" :running] false)
        (is (= :restarted (:did (first (runtime/up! call (runtime/pinned-settings call settings)))))))
      (testing "a key that is lost is never replaced unsaid, and nothing is started"
        (swap! ctrs (fn [m] (with-meta {} (assoc (meta m) :key-answer {:exit 7 :out "" :err "its key volume holds no key"}))))
        (let [e (try (runtime/up! call (runtime/pinned-settings call settings)) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (true? (:lost? (ex-data e))))
          (is (str/includes? (ex-message e) ":new true"))
          (is (not-any? @ctrs (cons "nido-b-signer" (map (runtime/names "b") runtime/roles)))))))))

(deftest a-signing-key-is-never-given-to-another-user-than-its-signers
  (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
        s (runtime/pinned-settings call settings)]
    (swap! ctrs assoc "nido-b-signer" {:image "nido:one" :running true :user "501:20"})
    (reset! log [])
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"runs as 501:20" (runtime/ensure-signer! call (assoc s :user "502:20"))))
    (is (not-any? #(some #{"run" "start" "volume"} %) @log) "nothing was made or started")
    (is (= :running (:did (runtime/ensure-signer! call (assoc s :user "501:20")))) "its own user's asks as before")))

(deftest a-signer-that-does-not-sign-stops-the-bring-up-by-name
  (with-redefs-fn {#'runtime/signer-serve-ms 50}
    (fn []
      (let [{:keys [call]} (fake-runtime "nido:one")
            e (try (runtime/ensure-signer! (fn [a o] (if (= "exec" (second a)) {:exit 1} (call a o))) (runtime/pinned-settings call settings)) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (str/includes? (str (some-> e ex-message)) "nido-b-signer does not sign"))))))

(deftest an-upgrade-never-touches-the-gates
  ;; r4-core 1, decision 1: a gate's code never comes from inside the clutch
  (with-aside
    (let [{:keys [ctrs call log]} (with-gates "nido:one")
          before (select-keys @ctrs ["nido-b-gate" "nido-b-ci-gate"])
          _ (reset! log [])
          r (runtime/upgrade! call {:clutch "b" :image "nido:two" :serving? (fn [tag _] (= "two" tag))
                                    :others-serve (constantly nil) :log (fn [_])})]
      (is (= "two" (:live r)))
      (is (not (contains? r :gates)))
      (is (= before (select-keys @ctrs ["nido-b-gate" "nido-b-ci-gate"])) "both gates as they were")
      (is (not-any? #(some #{"nido-b-gate" "nido-b-ci-gate" "nido-b-gate-prev" "nido-b-ci-gate-prev"} %) @log)
          "no command names a gate"))))

(deftest intake-puts-back-only-a-core-an-upgrade-left-set-aside
  ;; decision 2: intake starts no upgrader; where no core runs it renames the core back and starts it
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
      (spit *aside* (pr-str {:old "nido:one" :roles [:core :intake]}))
      (swap! ctrs #(-> % (assoc "nido-b-core-prev" (assoc (get % "nido-b-core") :running false)) (dissoc "nido-b-core")))
      (reset! log [])
      (is (= :restored (runtime/restore-cut-off-core! call "b")))
      (is (get-in @ctrs ["nido-b-core" :running]))
      (is (= [:core :intake] (:roles (clojure.edn/read-string (slurp *aside*)))) "the core, once it serves, recovers the rest and says how it ended")
      (is (not-any? #(and (some #{"nido-b-upgrade"} %) (not= "inspect" (second %))) @log) "no upgrader started")
      (is (nil? (runtime/restore-cut-off-core! call "b")) "a core under its name: nothing to do"))))

(deftest intake-starts-a-core-an-upgrade-stopped-and-never-renamed
  ;; Codex, upgrades 2: killed between its stop and its rename, an upgrade left the core stopped under its own
  ;; name with no -prev, and every look of intake's passed it by
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
          look (fn [] (reset! log []) (runtime/restore-cut-off-core! call "b"))
          stopped! #(swap! ctrs assoc-in ["nido-b-core" :running] false)]
      (stopped!)
      (testing "one no upgrade recorded was stopped by the person: it is left"
        (is (nil? (look)))
        (spit *aside* (pr-str {:old "nido:one" :roles [:dashboard]}))
        (is (nil? (look)))
        (is (not (get-in @ctrs ["nido-b-core" :running]))))
      (spit *aside* (pr-str {:old "nido:one" :roles [:core]}))
      (testing "an upgrade that runs is about to rename it"
        (swap! ctrs assoc "nido-b-upgrade" {:image "nido:one" :running true})
        (is (nil? (look)))
        (is (not (get-in @ctrs ["nido-b-core" :running])))
        (swap! ctrs dissoc "nido-b-upgrade"))
      (is (= :restored (look)))
      (is (get-in @ctrs ["nido-b-core" :running]))
      (is (= [["start" "nido-b-core"]] (map rest (remove #(= "inspect" (second %)) @log))) "started, and nothing else")
      (is (fs/exists? *aside*) "the core, once it serves, settles the record")
      (is (nil? (look)) "a core that runs is left"))))

(deftest a-start-of-an-upgrade-removes-only-the-ended-upgrader-it-looked-at
  ;; Codex, upgrades 3: of two starts that both saw the same ended upgrader, the later removed by name the
  ;; one the earlier had just started
  (let [n     "nido-b-upgrade"
        held  (atom {:id "old" :running false})
        made  (atom 0)
        between (atom nil)
        call  (fn [argv _]
                (let [[_ verb & more] argv
                      c @held
                      mine? (and c (some #{(last more)} [n (:id c)]))]
                  (case verb
                    "inspect" (cond (= "nido-b-core" (last more))
                                    {:exit 0 :out (json/generate-string [{"Id" "core" "Config" {"Image" "nido:one" "Labels" core-labels}
                                                                          "State" {"Running" true}}])}
                                    mine? {:exit 0 :out (json/generate-string [{"Id" (:id c) "State" {"Running" (:running c)}}])}
                                    :else {:exit 1 :err "Error: No such container"})
                    "rm"      (do (when-let [f @between] (reset! between nil) (f))
                                  (let [c @held mine? (and c (some #{(last more)} [n (:id c)]))]
                                    (cond (not mine?) {:exit 1 :err "Error: No such container"}
                                          (and (:running c) (not (some #{"-f"} more))) {:exit 1 :err "container is running"}
                                          :else (do (reset! held nil) {:exit 0}))))
                    "run"     (if @held
                                {:exit 125 :err (str "Conflict. The container name \"/" n "\" is already in use")}
                                (do (reset! held {:id (str "new-" (swap! made inc)) :running true}) {:exit 0}))
                    {:exit 0})))]
    (with-redefs-fn {#'runtime/own-settings (constantly {:clutch "b" :image "nido:one" :release "one"})}
      (fn []
        (let [first-start (atom nil)]
          (reset! between #(reset! first-start (runtime/start-upgrader! call {:id "a"})))
          (let [second-start (runtime/start-upgrader! call {:id "b"})]
            (is (= {:started n} @first-start))
            (is (= {:id "new-1" :running true} @held) "the upgrade that runs goes on")
            (is (:running second-start) (pr-str second-start))
            (is (re-find #"an upgrade of clutch b runs" (str (:refused second-start))))))
        (testing "one that had not run yet as it was looked at, and runs by its removal"
          (reset! held {:id "c" :running false})
          (reset! between #(swap! held assoc :running true))
          (is (:running (runtime/start-upgrader! call {:id "d"})))
          (is (= "c" (:id @held))))
        (testing "one that ended gives way"
          (reset! held {:id "old" :running false})
          (is (= {:started n} (runtime/start-upgrader! call {:id "e"}))))
        (testing "one that runs is what a second is told of, the core's container read or not"
          (is (:running (runtime/start-upgrader! (fn [argv o] (if (= "nido-b-upgrade" (last argv)) (call argv o) {:exit 1 :err "No such container"}))
                                                 {:id "f"}))))))))

(deftest a-store-that-could-not-be-deleted-is-not-forgotten-in-silence
  (let [home (str (fs/create-temp-dir {:prefix "forget"})) ps (release/paths home)
        dir  (fs/create-dirs (fs/path (:core ps) "readings-next"))]
    (try (release/forget-readings! ps "g1")
         (doseq [n ["g1.db" "g1.db.whole" "g2.db" "prepared.edn"]] (spit (str (fs/path dir n)) "x"))
         (release/forget-readings! ps "g1")
         (is (= ["g2.db"] (map fs/file-name (fs/list-dir dir))))
         (fs/create-dirs (fs/path dir "g1.db" "held"))
         (is (thrown? Exception (release/forget-readings! ps "g1")))
         (finally (fs/delete-tree home)))))

(deftest a-start-nobody-answered-is-not-one-that-did-not-start
  (let [n    "nido-b-upgrade"
        ask  (fn [res now]
               (with-redefs-fn {#'runtime/own-settings (constantly {:clutch "b" :image "nido:one" :release "one"})}
                 (fn []
                   (let [ran (atom false)]
                     (runtime/start-upgrader!
                      (fn [[_ verb & more] _]
                        (cond (= "run" verb) (do (reset! ran true) res)
                              (= "nido-b-core" (last more)) {:exit 0 :out (json/generate-string [{"Id" "core" "Config" {"Image" "nido:one" "Labels" core-labels}
                                                                                                  "State" {"Running" true}}])}
                              (and @ran now (= n (last more))) {:exit 0 :out (json/generate-string [{"Id" "x" "Config" {"Cmd" ["bb" ":id" now]} "State" {"Running" true}}])}
                              :else {:exit 1 :err "Error: No such container"}))
                      {:id "u7"})))))]
    (is (= {:started n} (ask {:timed-out true} "u7")) "its own runs: it started")
    (is (:running (ask {:timed-out true} "u8")) "another's")
    (doseq [res [{:timed-out true} {:exit 1 :err "error during connect: EOF"}
                 {:exit 125 :err "docker: Error response from daemon: nido gate: the runtime did not answer in time"}]]
      (is (:unanswered (ask res nil)) (pr-str res)))
    (doseq [res [{:not-started true :message "no docker"} {:exit 125 :err "docker: Error response from daemon: no space left on device"}
                 {:exit 125 :err "docker: Error response from daemon: nido gate: refused"}]]
      (is (= [true nil] ((juxt #(string? (:refused %)) :unanswered) (ask res nil))) (pr-str res)))))

(deftest nothing-on-a-gates-network-opens-a-raw-socket
  ;; a gate knows its caller by its address, which raw sockets could answer for in another's place
  (doseq [argv (concat (map #(runtime/role-argv settings %) runtime/roles)
                       [(runtime/gate-argv settings) (runtime/ci-gate-argv settings) (runtime/upgrader-argv settings {:id "u1"})
                        (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "s1" :opts {}})])]
    (is (some #{"NET_RAW"} (pairs argv "--cap-drop")) (pr-str (take 8 argv)))))

(deftest a-container-that-holds-the-clutchs-credentials-loads-jars-from-its-image-alone
  ;; r3-core 4 / decision 12: ~/.m2 of the cache volume, which every Job and session writes, is
  ;; never mounted where the secrets, the control socket or the gate are
  (let [m2? (fn [argv] (some #(str/includes? % "dst=/nido/user/.m2") (pairs argv "--mount")))]
    (doseq [r runtime/roles] (is (not (m2? (runtime/role-argv settings r))) (str r)))
    (is (not (m2? (runtime/upgrader-argv settings {:id "u1"}))) "the upgrader")
    (is (not (m2? (runtime/verb-argv settings "0123456789ab" {:verb "up" :session "s1" :opts {}}))) "a verb container")
    (is (not (m2? (runtime/import-argv settings "/tmp/x" []))) "an import")))

(deftest a-clutch-whose-history-is-gone-from-the-host-says-which-path-and-why
  ;; round 4 (decision 8): history is bound at every start, so a moved ~/.claude stops the clutch
  (let [err "docker: Error response from daemon: invalid mount config for type \"bind\": bind source path does not exist: /Users/p/.claude"]
    (is (re-find #"/Users/p/\.claude is gone.*history" (runtime/missing-history err)))
    (is (nil? (runtime/missing-history "exit 125 something else")))))

(deftest two-fetches-into-the-origin-store-take-turns
  ;; r5-core 8: the dashboard's standing fetch and an upgrader's, in two containers, share the store
  (let [d (str (java.nio.file.Files/createTempDirectory "nido-store" (make-array java.nio.file.attribute.FileAttribute 0)))
        log (atom [])
        locked @#'runtime/with-store-lock
        run (fn [k] (future (locked (fn [] (swap! log conj [:in k]) (Thread/sleep 300) (swap! log conj [:out k])))))]
    (with-redefs [runtime/origin-store (str d "/origin.git")]
      (let [a (run :a) b (run :b)] @a @b))
    (is (= 4 (count @log)))
    (is (every? (fn [[[i x] [o y]]] (and (= :in i) (= :out o) (= x y))) (partition 2 @log))
        (str "each fetch ends before the other begins: " @log))))

(deftest bring-up-starts-a-gate-that-died-while-an-upgrade-runs
  ;; r5-core 7: the gates are never the upgrade's, and the upgrade needs the gate to go on
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
      (swap! ctrs #(-> % (assoc "nido-b-gate" {:image "nido:one" :running false :labels {}}
                                "nido-b-ci-gate" {:image "nido:one" :running true :labels {}})
                       (assoc "nido-b-upgrade" {:image "nido:two" :running true :labels {}})))
      (let [did (runtime/up! call (runtime/pinned-settings call settings))]
        (is (some #(= {:name "nido-b-gate" :did :restarted} %) did) (pr-str did))
        (is (some #(and (= "start" (second %)) (some #{"nido-b-gate"} %)) @log) "started again")))))

(deftest an-import-reads-every-repository-it-copied-and-names-those-it-cannot
  ;; decision 52 of round 10: one jj command per copied repository, one git command where git is alone
  (let [root (str (fs/create-temp-dir {:prefix "nido-copied-"}))
        run  (fn [& argv] (let [r (apply babashka.process/shell {:out :string :err :string :continue true :dir root} argv)]
                            (assert (zero? (:exit r)) (str argv (:err r)))))
        argv (runtime/read-copied-argv settings ["whole" "whole-worktrees" "torn" "plain" "cut" "none"])
        sh   (str/replace (last (drop-last 7 argv)) "/nido/code" root)
        read! (fn [& ds] (apply babashka.process/shell {:out :string :err :string :continue true}
                                "sh" "-c" sh "sh" (map #(str root "/" %) ds)))]
    (try
      (is (= "/nido/code/whole" (nth argv (- (count argv) 6))))
      (doseq [d ["whole" "torn"]]
        (run "jj" "git" "init" "--quiet" d)
        (run "jj" "-R" d "describe" "--quiet" "-m" "one"))
      (fs/create-dirs (fs/path root "whole-worktrees"))
      (run "jj" "-R" "whole" "workspace" "add" "--quiet" "whole-worktrees/s")
      (doseq [d ["plain" "cut"]]
        (run "git" "init" "-q" d)
        (run "git" "-C" d "-c" "user.name=x" "-c" "user.email=x@x" "-c" "commit.gpgsign=false" "commit" "-q" "--allow-empty" "-m" "one"))
      (let [{:keys [exit out]} (read! "whole" "whole-worktrees" "plain")]
        (is (= 0 exit) out)
        (is (str/includes? out "2 copied repositories read") "a workspace's store is its repository's: not read apart"))
      (testing "a read that found no repository at all is no answer"
        (doseq [ds [["none"] ["whole-worktrees"]]]
          (let [{:keys [exit out]} (apply read! ds)]
            (is (= 1 exit) ds)
            (is (str/includes? out "NOT READ · no repository"))
            (is (not (str/includes? out "repositories read")))))
        (is (= 0 (:exit (read! "whole" "none"))) "a directory without one, beside one with"))
      (testing "a name with a space is one name"
        (run "git" "clone" "-q" "plain" "my app")
        (run "git" "clone" "-q" "plain" "whole-worktrees/a b")
        (let [{:keys [exit out]} (read! "my app" "whole-worktrees")]
          (is (= 0 exit) out)
          (is (str/includes? out "2 copied repositories read"))))
      ;; what a copy taken mid-write leaves: an operation head whose operation never came across, and
      ;; a ref whose commit did not
      (doseq [f (fs/list-dir (fs/path root "torn/.jj/repo/op_store/operations"))] (fs/delete f))
      (doseq [f (fs/glob (fs/path root "cut/.git/objects") "??/*")] (.setWritable (fs/file f) true) (fs/delete f))
      (let [{:keys [exit out]} (read! "whole" "torn" "plain" "cut")]
        (is (= 1 exit))
        (is (= #{(str root "/torn") (str root "/cut")}
               (set (map second (re-seq #"NOT READ · ([^:]+): \S" out))))
            out))
      (finally (fs/delete-tree root {:force true})))))

(deftest an-import-waits-for-its-core-to-serve-and-answers-what-it-logged-where-it-does-not
  (let [asked (atom 0)
        call  (fn [serves-at log]
                (fn [argv _]
                  (case (second argv)
                    "inspect" {:exit 0 :out "2026-12-25T10:00:00.123456789Z\n"}
                    "exec" {:exit 0 :out (str "running:  r1 3\nserving:  " (if (>= (swap! asked inc) serves-at) "yes" "NO") "\n")}
                    "logs" {:exit 0 :out "" :err log})))]
    (is (= {:serves? true} (runtime/await-core (call 3 "folding") settings {:wait-ms 5000 :poll-ms 5})))
    (reset! asked 0)
    (is (= {:serves? false :log "folding"} (runtime/await-core (call 1000000 "folding\n") settings {:wait-ms 50 :poll-ms 5})))
    (reset! asked 0)
    (is (= {:serves? false :log "the store refused: x\nthis core serves nothing and is not started again"}
           (runtime/await-core (call 1000000 "the store refused: x\nthis core serves nothing and is not started again\n")
                               settings {:wait-ms 600000 :poll-ms 5}))
        "a store that refused is answered at once")
    (is (= 1 @asked))
    (testing "what it said before its container last started is not what it says now"
      (reset! asked 0)
      (let [c (call 3 "") refused "this core serves nothing and is not started again\n"]
        (is (= {:serves? true}
               (runtime/await-core (fn [argv o]
                                     (cond (not= "logs" (second argv)) (c argv o)
                                           (some #{"2026-12-25T10:00:00.123456789Z"} argv) {:exit 0 :out "" :err "starting\n"}
                                           :else {:exit 0 :out "" :err refused}))
                                   settings {:wait-ms 5000 :poll-ms 5})))))))

(deftest what-holds-the-credentials-runs-from-files-nothing-can-write
  ;; the release image's source, jars and tools carry a write bit for every user, the clutch's too
  (doseq [[what argv] (concat (map (juxt identity #(runtime/role-argv settings %)) runtime/roles)
                              [[:upgrader (runtime/upgrader-argv settings {:id "u1"})] [:maker (runtime/upgrader-argv settings {:id "u1" :make true})]])]
    (is (some #{"--read-only"} argv) (str what))
    (is (some #{"/tmp:mode=1777,exec"} (pairs argv "--tmpfs")) (str what))
    (is (< (.indexOf ^java.util.List argv "--read-only") (.indexOf ^java.util.List argv (:image settings))) (str what))))

(deftest a-clutch-that-cannot-ask-for-a-credential-is-not-brought-up
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
          keep? #(some #{"nido.role=keep-check"} %)
          asked (fn [r] (fn [argv & more] (if (keep? argv) (do (swap! log conj (vec argv)) r) (apply call argv more))))]
      (swap! ctrs (fn [m] (with-meta {} (meta m))))
      (let [e (try (runtime/up! (asked {:exit 5 :out "" :err "nido-keep: started with no-new-privileges"})
                                (runtime/pinned-settings call settings))
                   nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= :no-credentials (:refused (ex-data e))))
        (is (str/includes? (ex-message e) "no-new-privileges"))
        (is (not-any? @ctrs (cons "nido-b-signer" (map (runtime/names "b") runtime/roles))) "nothing is started"))
      (let [argv (first (filter keep? @log))]
        (is (= ["type=volume,src=nido-b-secrets,dst=/nido/secrets"] (pairs argv "--mount")))
        (is (= [(:user settings)] (pairs argv "-u")) "as the clutch's own user")
        (is (str/ends-with? (last argv) "> /dev/null") "it prints no key"))
      (is (= :keeper (try (runtime/up! call (assoc (runtime/pinned-settings call settings) :user "970:970"))
                          nil (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))
          "nor one that runs as the credentials' own user")
      (testing "nor as root, which no owner keeps out, however it is written"
        (doseq [u ["0:0" "0" "00:20" "root" "root:root" "" "970:0" "0970:20"]]
          (reset! log [])
          (is (= :keeper (try (runtime/prepare! call (assoc settings :user u)) nil
                              (catch clojure.lang.ExceptionInfo e (:refused (ex-data e))))) u)
          (is (= [] @log) "and nothing was made"))))))

(deftest the-credentials-are-made-their-keepers-with-the-dashboards-key-among-them
  (let [d (str (fs/create-temp-dir)) script (last (#'runtime/volume-init-argv settings))
        ;; the part about the secrets, on a directory of this test's, whose owner stays this user
        part (-> (subs script (str/index-of script "{ [ -s /v/secrets/ui-key") (str/index-of script " && mkdir -p /v/code/.ci-tmp"))
                 (str/replace "/v/secrets" (str d "/s")) (str/replace #"chown -R 970:970 (\S+)" "touch $1/.chowned"))
        run! #(launch/call! ["sh" "-c" part] {:timeout-ms 20000})
        key  #(slurp (str d "/s/ui-key"))]
    (try
      (is (not (str/includes? script "/v/ctl/ui-key")))
      (fs/create-dirs (str d "/s"))
      (spit (str d "/s/nido-github") "t")
      (is (= 0 (:exit (run!))))
      (is (re-matches #"[0-9a-f]{64}" (key)))
      (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions (str d "/s")))))
      (is (fs/exists? (str d "/s/.chowned")))
      (is (not-any? #(re-find #"[^-]" (subs (fs/posix->str (fs/posix-file-permissions (str d "/s/" %))) 3)) ["ui-key" "nido-github"]))
      (let [k (key)] (is (= 0 (:exit (run!)))) (is (= k (key)) "made once"))
      (finally (fs/delete-tree d)))))

(deftest intake-starts-the-old-core-where-the-new-one-was-made-and-cannot-start
  ;; rb-gate, C1: killed between the new core's failed start and the put-back, every look tried that start again
  (with-aside
    (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
          cannot (fn [argv o] (if (= ["start" "nido-b-core"] (rest argv))
                                (do (swap! log conj argv) {:exit 1 :err "daemon: no such entrypoint"}) (call argv o)))
          look   (fn [f] (reset! log []) (runtime/restore-cut-off-core! f "b"))
          did    #(map rest (remove (fn [a] (= "inspect" (second a))) @log))]
      (swap! ctrs #(-> (cut-off-at-its-core %) (assoc-in ["nido-b-core" :running] false)))
      (spit *aside* (pr-str (:record cut-at-the-core)))
      (is (= :restored (look cannot)))
      (is (= [["start" "nido-b-core"] ["start" "nido-b-core-prev"]] (did)) "nothing the gate refuses intake: no removal")
      (is (get-in @ctrs ["nido-b-core-prev" :running]))
      (is (fs/exists? *aside*))
      (testing "the next look leaves it to the recovery the old core starts, which gives it its name"
        (is (nil? (look cannot)))
        (is (= [] (did)))
        (is (= {:recovered [:core]} (recover call)))
        (is (= ["nido:one" true] ((juxt :image :running) (get @ctrs "nido-b-core"))))
        (is (not (contains? @ctrs "nido-b-core-prev")))
        (is (not (fs/exists? *aside*)))))))

(deftest no-second-core-is-started-beside-one-that-runs-as-prev
  ;; rb-gate, N1: intake had the old core run as -prev, and a bring-up started the new one beside it
  (let [cores (fn [ctrs] (set (filter #(get-in ctrs [% :running]) ["nido-b-core" "nido-b-core-prev"])))
        cut!  (fn [ctrs] (swap! ctrs #(-> (cut-off-at-its-core %) (assoc-in ["nido-b-core" :running] false)))
                (spit *aside* (pr-str (:record cut-at-the-core))))]
    (testing "a bring-up takes the one intake started for the clutch's core"
      (with-aside
        (let [{:keys [ctrs call log]} (fake-runtime "nido:one")
              cannot (fn [argv o] (if (= ["start" "nido-b-core"] (rest argv)) {:exit 1 :err "Error response from daemon: no such entrypoint"} (call argv o)))]
          (cut! ctrs)
          (is (= :restored (runtime/restore-cut-off-core! cannot "b")))
          (is (some #{{:name "nido-b-core-prev" :did :running}} (runtime/up! call (runtime/pinned-settings call settings))))
          (is (= #{"nido-b-core-prev"} (cores @ctrs)))
          (is (not-any? #(some #{"nido-b-core-setup"} %) @log) "nor its store set up, which would be refused beside it")
          (is (= {:recovered [:core]} (recover call)) "and its recovery still gives it its name")
          (is (= #{"nido-b-core"} (cores @ctrs))))))
    (doseq [[what res] {"its deadline went by"  {:exit -1 :timed-out true :err ""}
                        "the connection was lost" {:exit 1 :err "error during connect: EOF"}
                        "the gate lost it" {:exit 1 :err "Error response from daemon: nido gate: the runtime did not answer"}}]
      (testing (str "intake starts no other after a start that may still come through: " what)
        (with-aside
          (let [{:keys [ctrs call]} (fake-runtime "nido:one")
                unanswered (fn [argv o] (if (= ["start" "nido-b-core"] (rest argv)) res (call argv o)))]
            (cut! ctrs)
            (is (thrown? clojure.lang.ExceptionInfo (runtime/restore-cut-off-core! unanswered "b")))
            (is (= #{} (cores @ctrs)))
            (swap! ctrs assoc-in ["nido-b-core" :running] true)
            (is (nil? (runtime/restore-cut-off-core! call "b")))
            (is (= #{"nido-b-core"} (cores @ctrs)))))))))

(deftest a-core-of-neither-release-is-left-alone
  ;; rb-gate, N2: brought up by a person after the recoveries failed, it was replaced by the release that failed
  (let [three  (str "sha256:" (apply str (repeat 64 "3")))
        images (assoc all-on-one "nido-b-core" three)
        on-three (fn [ctrs] (assoc ctrs "nido-b-core" (assoc (get ctrs "nido-b-core") :image three :labels (assoc core-labels "nido.release" "three"))))
        opts   {:record (:record cut-at-the-core) :ctrs-now on-three}]
    (doseq [[what folds] {"the old one may not read the log" writes-more "nothing says so" {}}]
      (testing (str "a recovery; " what)
        (let [{:keys [r asked told aside running] now :images} (put-back-over folds (constantly false) opts runtime/recover!)]
          (is (= {:none true :core "three"} r))
          (is (= [[] images true false] [asked now running aside]))
          (is (= {:old "one" :kept "three" :neither true} told)))))
    (testing "with intake set aside too, which is put back, and the verdict says what the core runs"
      (let [{:keys [r told aside] now :images}
            (put-back-over writes-more (fn [t _] (= "three" t))
                           {:record (assoc (:record cut-at-the-core) :roles [:core :intake])
                            :ctrs-now #(-> (on-three %) (assoc "nido-b-intake-prev" (assoc (get % "nido-b-intake") :running false))
                                           (assoc-in ["nido-b-intake" :image] (pinned "nido:two")))}
                           runtime/recover!)]
        (is (= {:recovered [:intake] :core "three"} r))
        (is (= [images false] [now aside]))
        (is (re-find #"since brought up on three . the core stays on three" (#'runtime/cut-off-line "one" (:kept told) told)))))
    (testing "the recovery an upgrade runs first"
      (let [{:keys [r aside] now :images}
            (put-back-over writes-more (constantly false) opts #(runtime/upgrade! %1 (assoc %2 :image "nido:two" :id "u2")))]
        (is (re-find #"its core, which stays on three" (str (:refused r))) (pr-str r))
        (is (= [images false] [now aside]))))
    (testing "intake's look, with the core running or stopped by the person"
      (doseq [running? [true false]]
        (with-aside
          (let [{:keys [ctrs call log]} (fake-runtime "nido:one")]
            (swap! ctrs #(assoc-in (on-three %) ["nido-b-core" :running] running?))
            (spit *aside* (pr-str (:record cut-at-the-core)))
            (is (nil? (runtime/restore-cut-off-core! call "b")))
            (is (= running? (get-in @ctrs ["nido-b-core" :running])))
            (is (not-any? #(#{"start" "rename" "rm" "stop"} (second %)) @log))
            (is (not (fs/exists? *aside*)))))))
    (testing "a dashboard moved alone names no core, so the core is no stranger to it"
      (let [{:keys [r]} (put-back-over {} (constantly true) {:record {:id "d" :old (pinned "nido:dash") :new (pinned "nido:two") :roles [:dashboard]}
                                                            :ctrs-now on-three} runtime/recover!)]
        (is (= {:recovered [:dashboard]} r))))))

(deftest a-recovery-that-cannot-read-the-core-touches-nothing
  (doseq [[what res] not-gone]
    (let [log (atom [])
          {:keys [r aside] now :images}
          (put-back-over writes-more (constantly true) cut-at-the-core
                         (fn [call checks]
                           (try (runtime/recover! (fn [argv o] (swap! log conj argv) (if ((inspects? "nido-b-core") argv) res (call argv o))) checks)
                                (catch clojure.lang.ExceptionInfo e e))))]
      (is (instance? Exception r) what)
      (is (= (pinned "nido:two") (get now "nido-b-core")))
      (is aside "recorded, for the next look")
      (is (not-any? #(#{"start" "rename" "rm" "stop"} (second %)) @log)))))

(deftest a-recovery-killed-before-intake-and-the-dashboard-answered-is-done-again
  ;; rb-gate, nit 2: the record went once the core served, and the upgrade never got its verdict
  (let [{:keys [r told aside]}
        (put-back-over {} (constantly true) cut-at-the-core
                       (fn [call checks]
                         (is (thrown? Error (runtime/recover! call (assoc checks :others-serve (fn [_] (throw (Error. "killed")))))))
                         (is (fs/exists? *aside*))
                         (runtime/recover! call checks)))]
    (is (= {:recovered [:core]} r))
    (is (= {:old "one" :kept nil :failed nil :unserved nil} told))
    (is (not aside))))

(deftest a-session-verb-whose-credentials-cannot-be-read-is-refused-and-starts-nothing
  (with-redefs-fn {#'runtime/own-settings (constantly {:clutch "b" :image "i" :release "r"})
                   #'runtime/settings-of (constantly {})
                   #'runtime/inspect (constantly {})
                   #'runtime/sweep-verbs! (constantly nil)
                   #'runtime/verb-dir (constantly (str (fs/create-temp-dir {:prefix "verb"})))
                   #'container/session-credentials (fn [] (throw (ex-info "claude-accounts.edn, is there but" {})))}
    #(binding [runtime/*image-records* (str (fs/create-temp-dir {:prefix "records"}))]
       (is (re-find #"claude-accounts.edn, is there but"
                    (str (:refused (runtime/start-session-verb! (fn [& _] (throw (ex-info "nothing is started" {})))
                                                                {:verb "up" :session "s" :opts {}}))))))))
