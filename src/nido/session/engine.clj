(ns nido.session.engine
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.platform.admission :as admission]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.platform.process :as proc]
   [nido.session.agent-guidance :as agent-guidance]
   [nido.session.checkout :as checkout]
   [nido.session.cold-starts :as cold-starts]
   [nido.session.context :as ctx]
   [nido.session.launcher :as launcher]
   [nido.session.run-link :as run-link]
   [nido.session.service :as service]
   [nido.session.service-job :as service-job]
   [nido.session.shared-pg :as shared-pg]
   ;; Load service implementations (must be loaded before state for the
   ;; defmethods to register; state itself has no transitive deps on them).
   ;; `eval` is additionally aliased: the idempotent up path calls its app
   ;; toggle directly (see `reconcile-app!`).
   nido.session.services.config-file
   [nido.session.services.eval :as eval-svc]
   [nido.session.services.postgresql :as pg]
   nido.session.services.process
   [nido.session.test-pg :as test-pg]
   [nido.session.state :as state]))

;; ---------------------------------------------------------------------------
;; Setup step dispatch
;; ---------------------------------------------------------------------------

(defn- git-common-project-root [project-dir]
  (let [result (launch/sh! {:timeout-ms 120000}
                      "git" "-C" project-dir "rev-parse" "--git-common-dir")]
    (when (zero? (:exit result))
      ;; --git-common-dir returns a relative path when discovery walks up
      ;; the tree (e.g. when a jj workspace lives below a colocated repo);
      ;; canonicalize against project-dir so callers always get an absolute
      ;; source root.
      (some-> (:out result)
              str/trim
              (->> (fs/path project-dir))
              fs/canonicalize
              fs/parent
              str))))

(defn- jj-source-root
  "When `project-dir` is a jj workspace (no `.git`, just `.jj/`), its
   `.jj/repo` is a small text file containing a relative path to the
   source's `.jj/repo/` directory. Resolve that pointer and return the
   source dir (parent of the source's `.jj/`)."
  [project-dir]
  (let [pointer (fs/path project-dir ".jj" "repo")]
    (when (fs/regular-file? pointer)
      (let [rel (str/trim (slurp (str pointer)))
            target (fs/canonicalize (fs/path (fs/parent pointer) rel))]
        (some-> target fs/parent fs/parent str)))))

(defn- source-project-root
  "Resolve the source project root for a worktree at `project-dir`. jj
   workspaces (no `.git`, just a `.jj/repo` pointer file) take precedence
   so we don't accidentally walk up past the workspace via git's discovery
   behavior. Falls back to `git rev-parse --git-common-dir` for plain git
   worktrees."
  [project-dir]
  (or (jj-source-root project-dir)
      (git-common-project-root project-dir)))

(defn- local-root-paths [project-dir]
  (let [deps-path (str (fs/path project-dir "deps.edn"))]
    (if-not (fs/exists? deps-path)
      []
      (let [deps-edn (edn/read-string (slurp deps-path))]
        (->> (:deps deps-edn)
             vals
             (keep :local/root)
             distinct)))))

(defn- path-present?
  "True if the path exists (file or directory) OR if it's a symlink — even
   one whose target no longer resolves. fs/exists? alone follows links and
   reports false for dangling symlinks, which then trips `ln -s`."
  [path]
  (or (fs/exists? path)
      (fs/sym-link? path)))

(defn- link-path! [source-path target-path]
  (when-let [parent (fs/parent target-path)]
    (fs/create-dirs parent))
  (let [result (launch/sh! {:timeout-ms 30000}
                      "ln" "-s" source-path target-path)]
    (when-not (zero? (:exit result))
      (throw (ex-info "Failed to create symlink"
                      {:source source-path
                       :target target-path
                       :error (:err result)})))))

(defn- ensure-local-root-deps! [project-dir]
  (let [src-root (source-project-root project-dir)
        local-roots (local-root-paths project-dir)
        linked (atom [])
        missing (atom [])]
    (doseq [local-root local-roots
            :let [target-path (str (fs/normalize (fs/path project-dir local-root)))]
            :when (not (path-present? target-path))]
      (if src-root
        (let [source-path (str (fs/normalize (fs/path src-root local-root)))]
          (if (fs/exists? source-path)
            (do
              (link-path! source-path target-path)
              (swap! linked conj {:source source-path :target target-path}))
            (swap! missing conj {:local-root local-root
                                 :source source-path
                                 :target target-path})))
        (swap! missing conj {:local-root local-root :source nil :target target-path})))
    (when (seq @linked)
      (core/log-step "Linked local deps for this worktree:")
      (doseq [{:keys [source target]} @linked]
        (println "  " target "->" source)))
    (when (seq @missing)
      (throw (ex-info "Missing local/root dependencies for this worktree"
                      {:missing @missing
                       :hint "Ensure sibling repos exist near your git common project root."})))))

(defn- ensure-shared-link! [project-dir source-project-root rel-path]
  (when source-project-root
    (let [source-path (str (fs/path source-project-root rel-path))
          target-path (str (fs/path project-dir rel-path))]
      (when (and (fs/exists? source-path)
                 (not (path-present? target-path)))
        (link-path! source-path target-path)
        (core/log-step (str "Linked " rel-path " -> " source-path))))))

(defmulti ^{:malli/schema [:=> [:cat :map :Path] :any]}
  run-setup-step!
  "Run a one-shot setup step. Dispatches on (:type step)."
  (fn [step _project-dir] (:type step)))

(defmethod run-setup-step! :worktree-links
  [step project-dir]
  (let [{:keys [shared-paths local-deps]} step
        source-root (source-project-root project-dir)]
    (when (= local-deps :deps-edn)
      (core/log-step "Ensuring local/root dependencies...")
      (ensure-local-root-deps! project-dir))
    (doseq [p shared-paths]
      (ensure-shared-link! project-dir source-root p))))

(def ^:private setup-step-ms
  "The deadline of a project's :shell setup step (an install, a build)."
  1800000)

(defmethod run-setup-step! :shell
  [step project-dir]
  (let [{:keys [command skip-if-exists]} step]
    (if (and skip-if-exists (fs/exists? (str (fs/path project-dir skip-if-exists))))
      (core/log-step (str "Skipping shell step: " skip-if-exists " already exists"))
      (do
        (core/log-step (str "Running: " command))
        (let [result (launch/sh! {:timeout-ms setup-step-ms :dir project-dir
                                  :clear-env? true :env (proc/project-shell-env nil)}
                            "bash" "-lc" command)]
          (when-not (zero? (:exit result))
            (core/log-step (str "WARNING: shell step failed: " (:err result)))))))))

(defmethod run-setup-step! :default
  [step _project-dir]
  (core/log-step (str "WARNING: Unknown setup step type: " (:type step))))

;; ---------------------------------------------------------------------------
;; Session lifecycle
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :project/id] :Path]}
  session-edn-path [project-name]
  (str (fs/path (core/nido-home) "projects" project-name "session.edn")))

(defn ^{:malli/schema [:=> [:cat :project/id] [:maybe :map]]}
  read-session-edn
  "Soft read: the project's session.edn, or nil when it has no session.edn.
   For read-only callers that can still answer from defaults — a project can be
   registered in projects.edn but never configured, and enumerating it must not
   throw. Use `load-session-edn` wherever the config is genuinely required
   (anything that boots or mutates a session)."
  [project-name]
  (let [path (session-edn-path project-name)]
    (when (fs/exists? path)
      (io/read-edn path))))

(defn ^{:malli/schema [:=> [:cat :project/id] :map]}
  load-session-edn [project-name]
  (let [path (session-edn-path project-name)]
    (when-not (fs/exists? path)
      (throw (ex-info (str "No session.edn found for project '" project-name "'")
                      {:path path
                       :hint "Create a session.edn in ~/.nido/projects/<name>/session.edn"})))
    (io/read-edn path)))

(defn ^{:malli/schema [:=> [:cat :Path] :project/id]}
  resolve-project-name
  "Resolve a project-dir to its registered project name, falling back to the
   leaf path component."
  [project-dir]
  (let [projects (config/read-projects)]
    (or (some (fn [[name entry]]
                (when (= (str (fs/normalize (fs/path (:directory entry))))
                         (str (fs/normalize (fs/path project-dir))))
                  name))
              projects)
        (some (fn [[name entry]]
                (let [src-root (source-project-root project-dir)
                      reg-dir (str (fs/normalize (fs/path (:directory entry))))]
                  (when (and src-root
                             (= (str (fs/normalize (fs/path src-root)))
                                reg-dir))
                    name)))
              projects)
        (str (fs/file-name (fs/path project-dir))))))

(defn- main-checkout?
  "True when project-dir is the registered project's canonical directory
   (i.e. not a worktree)."
  [project-dir project-name]
  (let [projects (config/read-projects)
        reg-dir (some-> (get projects project-name) :directory)]
    (and reg-dir
         (= (str (fs/normalize (fs/path project-dir)))
            (str (fs/normalize (fs/path reg-dir)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :session/instance-id]}
  instance-id-for-key
  "The instance id of `project-name`'s runtime keyed by `runtime-key`: `<project>--<key>`, spelled by
   `state/keyed-id`, which keeps distinct keys distinct. The key is the caller's, taken
   whole — nothing here derives one from a path."
  [project-name runtime-key]
  (state/keyed-id project-name runtime-key))

(defn- registry-entry
  "The registry's entry for the session whose worktree is `project-dir`, or nil."
  [project-dir]
  (let [registry (state/read-registry)]
    (or (get registry (str project-dir))
        (get registry (str (fs/normalize (fs/path project-dir)))))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :session/instance-id]]}
  resolve-instance-id
  "The instance id of the runtime the session in `project-dir` is on: the one the registry
   recorded when it came up, else the project name for the project's own checkout, else nil — a
   worktree with no session up has no runtime, and none is guessed from its path."
  [project-dir]
  (or (:instance-id (registry-entry project-dir))
      (let [project-name (resolve-project-name project-dir)]
        (when (main-checkout? project-dir project-name)
          project-name))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :string]]}
  runtime-key-of
  "The runtime key the session in `project-dir` came up under, or nil when none is up there."
  [project-dir]
  (:runtime-key (registry-entry project-dir)))

(defn ^{:malli/schema [:=> [:cat :Path :project/id [:maybe :string]] :session/instance-id]}
  runtime-instance-id
  "The instance id a session in `project-dir` comes up on for `runtime-key`: the project name for
   the project's own checkout, else the key's. Throws when a worktree is given no key."
  [project-dir project-name runtime-key]
  (cond
    (main-checkout? project-dir project-name) project-name
    runtime-key (instance-id-for-key project-name runtime-key)
    :else (throw (ex-info (str "No runtime key for " project-dir)
                          {:reason :no-runtime-key :project-dir project-dir}))))

(defn- print-session-summary [_session-data ctx]
  (println "nido session:")
  (println "  project:" (get-in ctx [:session :project-dir]))
  (println "  project-name:" (get-in ctx [:session :project-name]))
  (println "  instance-id:" (get-in ctx [:session :instance-id]))
  (when-let [url (get-in ctx [:app :url])]
    (println "  url:" url))
  (when-let [p (get-in ctx [:app :port])]
    (println "  app port:" p))
  (when-let [p (get-in ctx [:repl :port])]
    (println "  nrepl port:" p))
  (when-let [p (get-in ctx [:pg :port])]
    (println "  pg port:" p))
  (println "  state file:" (state/session-state-file
                            (get-in ctx [:session :instance-id]))))

(defn- resolve-jvm-config
  "Merge nido-controlled JVM knobs from session-edn :defaults :jvm with
   per-invocation opts. Flat CLI-friendly keys (:jvm-heap-max,
   :jvm-aliases, :jvm-extra-opts) are supported alongside a nested :jvm
   map in opts. Returns a map enriched with :aliases-joined and
   :extra-opts-joined so service-def templates can reference them
   directly."
  [defaults opts]
  (let [base (or (:jvm defaults) {})
        flat (cond-> {}
               (:jvm-heap-max opts)   (assoc :heap-max (:jvm-heap-max opts))
               (:jvm-aliases opts)    (assoc :aliases (:jvm-aliases opts))
               (:jvm-extra-opts opts) (assoc :extra-opts (:jvm-extra-opts opts)))]
    (ctx/prepare-jvm (merge base flat (:jvm opts)))))

(defn- on-demand-repls
  "The names of the :process services in `services` that declare their JVM `:on-demand`."
  [services]
  (into #{} (comp (filter #(and (= :process (:type %)) (:on-demand %))) (map :name)) services))

(defn- allocate-port [seed [low high]]
  (proc/find-available-port (proc/deterministic-port seed low high) (- high low) {:range [low high]}))

(defn- pre-allocate-ports
  "Pre-allocate ports for services that need their port known by other
   services BEFORE they run (e.g. the :eval service's app port is
   referenced from the :config-file template, which runs first). Seeds
   `(keyword svc-name)` → {:port N :bind-port N} into the context: `:port` is the session's
   app port, `:bind-port` the port the app itself binds, which a config file tells it.

   For a JVM declared `:on-demand` the front holds the session's ports, so they are allocated
   here too, before anything starts: the :process service's nREPL port, and for each :eval
   service on it a second port, the one the app binds behind the front. The JVM's own nREPL
   listens on a filesystem socket and has no port at all. An eval service on an on-demand JVM
   is also named under its :process service's `:front-apps`, which is how the front learns
   which app port it holds. The :process service is marked `:on-demand`, so a service started
   before it knows that this runtime comes up with no JVM."
  [services project-dir]
  (binding [proc/*picked-ports* (or proc/*picked-ports* (atom #{}))]
    (let [on-demand (on-demand-repls services)]
      (reduce (fn [acc svc-def]
                (cond
                  (and (= :eval (:type svc-def)) (:name svc-def))
                  (let [rng  (or (:port-range svc-def) [3100 5100])
                        port (allocate-port project-dir rng)
                        repl (some-> (:repl-service svc-def) keyword)]
                    (if (contains? on-demand repl)
                      (let [bind (proc/find-available-port (inc port) (- (second rng) (first rng)) {:range rng})]
                        (-> acc
                            (assoc (keyword (:name svc-def)) {:port port :bind-port bind})
                            (update-in [repl :front-apps] (fnil conj [])
                                       {:service (:name svc-def) :port port :bind-port bind})))
                      (assoc acc (keyword (:name svc-def)) {:port port :bind-port port})))

                  (contains? on-demand (:name svc-def))
                  (update acc (keyword (:name svc-def)) assoc
                          :on-demand true
                          :port (allocate-port (str project-dir "#" (name (:name svc-def)))
                                               (or (get-in svc-def [:on-demand :port-range]) [5100 5500])))

                  ;; A REPL the project's own command starts, which announces its port in a file:
                  ;; it is given one platform-process picked, as {{<service>.port}}, so its server
                  ;; listens in the clutch's band rather than wherever its library chooses.
                  (and (= :process (:type svc-def)) (:port-file svc-def) (:name svc-def))
                  (assoc-in acc [(keyword (:name svc-def)) :port]
                            (allocate-port (str project-dir "#" (name (:name svc-def)))
                                           (or (:port-range svc-def) [7600 8800])))

                  :else acc))
              {} services))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  filter-services
  "Filter a session.edn :services list by an allowlist. Allowlist is
   either :all (return everything) or a vector of allowed :type values."
  [services allowlist]
  (cond
    (= :all allowlist) (vec services)
    (vector? allowlist) (filterv #(contains? (set allowlist) (:type %)) services)
    :else (throw (ex-info "Invalid services allowlist" {:allowlist allowlist}))))

;; ---------------------------------------------------------------------------
;; Profile persistence — written at session-up so cleanup can read the
;; resolved profile without re-resolving from config (robust against
;; registry edits between up and destroy).
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :project/id :string :any] :any]}
  write-profile-for-session!
  "Persist the resolved profile the session `session-name` was brought up with, under its own key
   rather than the runtime it is on, so cleanup paths can read it back without re-resolving —
   while it is down too."
  [project-name session-name profile]
  (io/write-edn! (state/session-profile-path project-name session-name) profile))

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:maybe :any]]}
  read-profile-for-session
  "Return the resolved profile the session `session-name` was brought up with. nil if absent
   (e.g. legacy sessions predating this feature)."
  [project-name session-name]
  (state/read-session-profile project-name session-name))

(defn- record-profile!
  "Persist `profile` as the session `session-name`'s when it has none recorded. A profile describes
   how the session's working copy was made, so a start, a join or a briefing records it once and
   never replaces it: only the act that creates the working copy writes over one
   (`write-profile-for-session!`, from the worktree's creation)."
  [project-name session-name profile]
  (try (when (and session-name profile
                  (nil? (read-profile-for-session project-name session-name)))
         (write-profile-for-session! project-name session-name profile))
       (catch Exception e
         (core/log-step (str "warning: failed to write profile snapshot: " (ex-message e))))))

(defn- apply-pg-mode-override
  "If this session has a persisted PG mode override, apply it to the
   :postgresql service-def's :mode. Other services pass through untouched."
  [services instance-id]
  (if-let [ov (:mode (state/read-pg-mode-override instance-id))]
    (mapv (fn [svc] (if (= :postgresql (:type svc)) (assoc svc :mode ov) svc))
          services)
    services))

(defn- start-failure-report
  "The message logged when a service fails to start and the session rolls back.
   A :process service attaches the tail of its own log to the exception, and
   that is where the real cause lives — a classpath error, a port already
   bound. Append it instead of printing the bare ex-message and leaving the
   operator to go find ~/.nido/state/<instance>/logs/<service>.log by hand."
  [e started-count]
  (let [{:keys [log-tail log-path]} (ex-data e)
        headline (str "Session start failed: " (ex-message e)
                      " — rolling back " started-count " started service(s)")]
    (if (str/blank? log-tail)
      headline
      (str headline
           "\n  last output from the failed service:\n"
           (->> (str/split-lines (str/trim log-tail))
                (map (fn [line] (str "    " line)))
                (str/join "\n"))
           (when log-path (str "\n  full log: " log-path))))))

(defn- register!
  "Record in the registry that the session `session-name` in `project-dir` is on `runtime`, under
   `runtime-key`. One entry per worktree: sessions sharing a runtime each have their own, carrying
   the runtime's ports."
  [project-dir session-name runtime-key runtime]
  (let [ctx (:context runtime)]
    (state/update-registry-entry!
     (str project-dir)
     (fn [_]
       (cond-> {:project-dir  (str project-dir)
                :project-name (:project-name runtime)
                :instance-id  (:instance-id runtime)
                :runtime-key  runtime-key
                :session-name session-name
                :url          (get-in ctx [:app :url])
                :app-port     (get-in ctx [:app :port])
                :nrepl-port   (get-in ctx [:repl :port])
                ;; Read inside the registry's lock from the record as it is now, not from
                ;; `runtime`: an on-demand front writes the JVM's pid into the record, then the
                ;; registry, from outside this runtime's lock, and an older pid written here after it
                ;; would charge the fleet for a JVM that has stopped.
                :repl-pid     (if-let [s (state/read-session (:instance-id runtime))]
                                (get-in s [:context :repl :pid])
                                (get-in ctx [:repl :pid]))
                :created-at   (core/now-iso)}
         (get-in ctx [:pg :port]) (assoc :pg-port (get-in ctx [:pg :port])))))))

(declare rebrief!)

(defn- runtime-services
  "The services a runtime provides: every one any of its members' profiles asks for — the
   starting session's `profile` and the recorded profiles of `others` (worktree to session name).
   A member with no recorded profile asks for all, as a start with none does."
  [project-name profile others]
  (let [asks (map :services (cons profile (map #(read-profile-for-session project-name %)
                                               (vals others))))]
    (if (some #(or (nil? %) (= :all %)) asks)
      :all
      (vec (distinct (apply concat asks))))))

(defn- runtime-service-defs
  "The service definitions runtime `instance-id` runs: those any of its members asks for — the
   session starting or joining it, with `profile`, and `others` (worktree to session name). The
   one reading of what a runtime provides, for a start and a join alike."
  [project-name session-edn instance-id profile others]
  (apply-pg-mode-override
   (filter-services (:services session-edn) (runtime-services project-name profile others))
   instance-id))

(defn- roll-back!
  "Stop what a start that failed had started, `started` ([{:resolved-def :state} …] in start order),
   last first; a stop that throws is reported and the others are still made."
  [started]
  (doseq [{:keys [resolved-def state]} (reverse started)]
    (let [svc-name (:name resolved-def)]
      (try
        (core/log-step (str "Rolling back " (name svc-name) "..."))
        (service/stop-service! resolved-def state)
        (catch Exception e
          (println (str "warning: rollback of " (name svc-name) " threw: " (ex-message e))))))))

(defn- start-each!
  "Bring `services` up in order over `ctx`, on a runtime running nothing. Returns
   {:ctx :service-defs :service-states :started}, the definitions and states written together so
   whatever stops the runtime later stops what this call started, and :started what `roll-back!`
   takes, for a caller that fails before it keeps them. When one throws, what it started is
   stopped, in reverse, and the throw goes on: nothing is persisted on the way, so nothing else
   would undo it."
  [ctx services opts]
  ;; `started` accumulates {:resolved-def ... :state ...} in start order so we can roll
  ;; back (stop in reverse) if any later service throws. Without this, a mid-init failure
  ;; would leave PG/JVM/etc. orphaned because session state isn't persisted until after.
  (let [started (atom [])]
    (try
      (->
       (reduce
       (fn [acc svc-def]
         (let [svc-name     (:name svc-def)
               resolved-def (ctx/substitute (:ctx acc) svc-def)
               {:keys [state context]} (service/start-service! resolved-def (:ctx acc) opts)]
           (swap! started conj {:resolved-def resolved-def :state state})
           (-> acc
               (update :ctx ctx/merge-context (keyword svc-name) context)
               (update :service-defs conj svc-def)
               (assoc-in [:service-states svc-name] state))))
       {:ctx ctx :service-defs [] :service-states {}}
       services)
       (assoc :started @started))
      ;; A failed start rolls back what it started, whatever was thrown: an Error leaves what it
      ;; started running as surely as an Exception does.
      (catch Throwable e
        (core/log-step (start-failure-report e (count @started)))
        (roll-back! @started)
        (throw e)))))

(defn- chat-dirs
  "The directories a person's agent chat of runtime `session` runs in — each member's worktree and
   session home — which its Session's AccountingRow meters at a down [session-row]."
  [session]
  (vec (distinct (for [[dir nm] (state/members session)
                       d (cond-> [dir] (and nm (:project-name session))
                               (conj (state/session-home-dir (:project-name session) nm)))
                       :when d]
                   (str d)))))

(defn- session-chat-dirs
  "The directories the chat of the session `session-name` in `project-dir` runs in."
  [project-name project-dir session-name]
  (cond-> [(str project-dir)]
    (and project-name session-name) (conj (str (state/session-home-dir project-name session-name)))))

(defn- carry-chat!
  "Record the chat the session in `project-dir` ran on runtime `from` on `to`'s Session, which it
   moves to. After a down that left it to `to` (`stays?` false), what it could not record is said,
   never thrown: that down committed all the record needs, and the core's reaper makes it from there. Where `from` stays up for others, its record on `to` is all that keeps the chat when
   `from` goes down later, so this throws, before the session has left, unless it was recorded.
   Answers the Enclosures it runs in."
  [project-name from to project-dir session-name stays?]
  (let [a (service-job/carry-chat! project-name from to
                                   (session-chat-dirs project-name project-dir session-name))]
    (when-not (contains? #{nil :recorded} (:answer a))
      (when stays?
        (throw (ex-info (str "The session's chat was not recorded on " to ", so the session stays on "
                             from ": " (or (some-> (:reason a) name) (:cause a) (pr-str a)))
                        {:reason :chat-not-carried :from from :to to :answer a})))
      (println (str "warning: the session's chat was not recorded on " to ", which the core"
                    " does itself once it runs: " (or (some-> (:reason a) name) (:cause a) (pr-str a)))))
    (:chats a)))

(defn- no-session?
  "Whether down answer `down` shows the runtime's Session holds no Job: no job port is bound, which
   every service Job's start needs; no project names it; or the core holds no such Session."
  [down]
  (or (#{:no-port :no-session} (:answer down))
      (and (= :core-refused (:answer down)) (= :not-a-session (:reason down)))))

(defn- not-committed
  "What is thrown for a down of runtime `instance-id` the core did not commit: `why` that matters."
  [instance-id down why]
  (ex-info (str "Runtime " instance-id "'s down was not committed, so " why ": "
                (or (some-> (:reason down) name) (:cause down) (name (:answer down))))
           {:reason :down-not-committed :instance-id instance-id :down down}))

(defn- uncommitted?
  "Whether down answer `down` left a chat of the runtime's Session as it was, unnamed: it was not
   committed, and does not show there is no such Session."
  [down]
  (not (or (= :committed (:answer down)) (no-session? down))))

(def ^:private ^:dynamic *start-follows?*
  "Whether the stop being made is a move's or a restart's, which a start follows: what becomes of
   the Session's chat has to be known before anything stops, and a chat that runs on keeps the
   session home it runs in, whether or not that start comes up."
  false)

(defn- kept-chat
  "What a restart whose down answered `down` hands the start that follows of the chat it kept: the
   Enclosures it runs in."
  [down]
  (if-let [chats (seq (:chats down))] {:chats chats} {}))

(defn- let-go-of-ports!
  "Release the ports held for runtime `instance-id`, which has stopped, but for those a chat that
   runs on may still name, held for it instead: the chat in the Enclosures `chats`."
  [instance-id chats]
  (when (seq chats) (proc/keep-ports-for-chat! instance-id chats #{}))
  (proc/release-ports! instance-id))

(defn- end-moved-chat!
  "End the chat the session in `project-dir`, on no runtime, was left running by a move whose
   start failed: a down is committed on the Session it was left to (`state/chat-runtime`), unless
   that runtime runs, for other sessions. The ports still held under that runtime's own name, which
   a restart that could not name its chat kept for it, are let go of with it: the failed start left
   no registry entry a later stop would find them by. Throws, that Session still noted, where the
   down is not committed, so the next stop finds the chat still. Answers the down, if it made one."
  [project-dir]
  (when-let [{:keys [runtime session]} (state/chat-runtime project-dir)]
    (let [down (when-not (state/read-session runtime)
                 (let [project (resolve-project-name project-dir)]
                   (service-job/commit-down! project runtime (session-chat-dirs project project-dir session))))]
      (when-not (or (nil? down) (= :committed (:answer down)) (no-session? down))
        (throw (not-committed runtime down "the session's chat, left running there, was not ended")))
      (when down (let-go-of-ports! runtime (:held down)))
      (state/forget-chat-runtime! project-dir)
      down)))

(defn- runs-service-job?
  "Whether runtime `session` (instance `instance-id`) may run a service Job of its Session: a saved
   service state names one, or a service of `defs` left the pid file its start writes before any
   state is saved — its own, or its on-demand front's — the durable record of a start that may have
   opened its Job and been killed before saving it [service-jobs]."
  [session instance-id defs]
  (or (boolean (some :job (vals (:service-states session))))
      (boolean (some #(or (fs/exists? (state/pid-file instance-id (:name %)))
                          (fs/exists? (state/pid-file instance-id (str (name (:name %)) "-front"))))
                     defs))))

(defn- naming-its-pid-file
  "`saved-state` of service `svc-def`, naming the pid file its instance keeps for it where it was
   saved before a :process service's state named one: the pid saved there may be the one the file
   names, which is stopped only through the file's ownership check [down-reaches-the-record]."
  [svc-def instance-id saved-state]
  (cond-> saved-state
    (and instance-id (= :process (:type svc-def)) (not (:pid-file saved-state)))
    (assoc :pid-file (state/pid-file instance-id (:name svc-def)))))

(defn- stop-services!
  "Stop every service runtime `session` (instance `instance-id`) runs, in reverse start order. A
   service it declares but saved no state for is stopped from its own record, since a later start
   that did not complete may have left its process there. A service it saved state for is stopped
   from its record too, since that state may be an earlier start's, written before the record the
   later start left named this runtime (a shared-cluster claim). So is every service the project
   declares now that the runtime's saved state does not: a restart under more services than it
   ran (a join) that did not complete left its record and no state. Last, the runtime's claim on
   a shared cluster is released by its id, whatever the definitions name: a claim is the
   runtime's, and a start that took one may have been killed before any record of the service
   that took it was kept.

   Before anything is stopped, a down of the runtime's Session is committed
   [service-launch-unawaited]: the reaper then ends each of its service Jobs, with its Enclosure,
   and records it succeeded rather than failed. A runtime that may run a service Job
   (`runs-service-job?`) stops nothing when the down is not committed, unless the answer shows its
   Session holds none (`no-session?`) — this throws, naming why, as does any stop that keeps a chat
   and any stop a start follows (`*start-follows?*`): neither can say what became of a chat the core
   did not answer for. Another stop of one that runs none commits it where the core takes it and
   stops either way. Saved and unsaved services alike are stopped in reverse of the order
   the project declares them in — the order they start in — so a service that holds what a later
   one runs on (a claim the JVM's connections draw on) is stopped after it; one no longer
   declared keeps its place after the saved service before it. A stop that throws is reported
   and the other stops are still made.

   `chat` says what becomes of the Session's chat (`service-job/commit-down!`), and a stop that
   keeps one keeps the runtime's ports held for it: under the runtime's own name for a restart,
   which comes up on them again, and for the chat when it leaves. A stop that ends the Session's
   chat holds them too for a chat of it another Session holds still. Answers what the down did, nil
   where it had none to commit."
  ([session instance-id] (stop-services! session instance-id nil))
  ([session instance-id chat]
  (let [saved    (or (:service-defs session) [])
        declared (try (:services (read-session-edn (:project-name session)))
                      (catch Exception e
                        (println (str "warning: cannot read " (:project-name session)
                                      "'s session.edn: " (ex-message e)))
                        nil))
        unsaved  (remove (comp (set (map :name saved)) :name) declared)
        position (zipmap (map :name declared) (range))
        ;; Start order: declared position; an undeclared saved service right after its predecessor.
        ordered  (->> (concat saved unsaved)
                      (reduce (fn [[acc prev] d]
                                (let [p (get position (:name d) prev)]
                                  [(conj acc [p d]) p]))
                              [[] -1])
                      first
                      (sort-by first)
                      (map second))
        down (when instance-id
               (service-job/commit-down! (:project-name session) instance-id (chat-dirs session) chat))
        ;; The chats that run on: those a move or a restart keeps, or those of sessions that left
        ;; while others kept the runtime up, held now where they went.
        runs-on (if chat (:chats down) (:held down))]
    (when (and instance-id
               (not= :committed (:answer down))
               (not (no-session? down))
               ;; what a start follows must know what became of the chat: one it cannot name would
               ;; lose its home and its ports, or run on over another database with nothing said
               (or chat *start-follows?* (runs-service-job? session instance-id ordered)))
      (throw (not-committed instance-id down "none of its services is stopped")))
    (doseq [svc-def (reverse ordered)]
      (let [svc-name    (:name svc-def)
            saved-state (get (:service-states session) svc-name)
            warn        (fn [e] (println (str "warning: error stopping " (name svc-name) ": "
                                              (ex-message e))))]
        (when saved-state
          (try (core/log-step (str "Stopping " (name svc-name) "..."))
               (service/stop-service! svc-def (naming-its-pid-file svc-def instance-id saved-state))
               (catch Exception e (warn e))))
        (try (service/stop-recorded! svc-def instance-id)
             (catch Exception e (warn e)))))
    (when instance-id
      (try (shared-pg/release-claims-of! instance-id)
           (catch Exception e
             (println (str "warning: error releasing " instance-id "'s shared-cluster claim: "
                           (ex-message e)))))
      ;; A down not committed ended no chat, and named none: the ports stay the runtime's, since a
      ;; chat that may run on may still name them.
      (try (when-not (or (and (= :kept chat) (seq runs-on))
                         (uncommitted? down))
             (let-go-of-ports! instance-id runs-on))
           (catch Exception e
             (println (str "warning: error releasing " instance-id "'s ports: " (ex-message e))))))
    down)))

(defn- checkout?
  "Does a runtime carrying `dirs` (its members' worktrees) run out of a checkout of its own? Only
   when every member is a jj workspace: a git worktree's uncommitted changes are no commit a merge
   can read, so a runtime with one runs out of a member's worktree, as it always did."
  [dirs]
  (and (seq dirs) (every? checkout/jj-workspace? dirs)))

(defn- code-members
  "The members of `members` (worktree to session name) whose working copies the runtime serves:
   those whose profile asks for a service — `profiles` (worktree to profile) for a session whose
   profile is not recorded yet, else the one recorded for it, and none recorded asks for all. A
   member asking for none, as a conductor does, reads no code from the runtime, so its working copy
   is never merged into the checkout: one on another base conflicts there and keeps every other
   member's edits out of the JVM."
  ([project-name members] (code-members project-name members {}))
  ([project-name members profiles]
   (into {}
         (filter (fn [[dir n]]
                   (let [p (if (contains? profiles dir)
                             (get profiles dir)
                             (when n (read-profile-for-session project-name n)))]
                     (or (nil? p) (= :all (:services p)) (seq (:services p))))))
         members)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  owes-checkout?
  "Does live runtime record `runtime` run out of a member's worktree though every member is a jj
   workspace — one started before runtimes of jj workspaces ran out of a checkout of their own? It
   is moved onto one by restarting it, every member kept."
  [runtime]
  (boolean (and runtime (not (:checkout runtime))
                (checkout? (keys (code-members (:project-name runtime) (state/members runtime)))))))

(defn- shared-defs?
  "Do service definitions `defs` — override-applied, as a start runs them — put the runtime on
   the project's shared cluster?"
  [defs]
  (boolean (some #(and (= :postgresql (:type %)) (= :shared (pg/resolve-pg-mode %))) defs)))

(defn- shared-runtime?
  "Is live runtime record `runtime` on the project's shared cluster — by the mode its running
   :postgresql service recorded when it started?"
  [runtime]
  (boolean (some (fn [{:keys [type name]}]
                   (and (= :postgresql type)
                        (= :shared (get-in runtime [:service-states name :mode]))))
                 (:service-defs runtime))))

(defn- database-of
  "Which database runtime `instance-id` gives its sessions under service definitions `defs`:
   :shared, the project's shared cluster (`shared?`); its own id, for a cluster of its own; nil
   for none."
  [instance-id defs shared?]
  (when (some #(= :postgresql (:type %)) defs)
    (if shared? :shared (str instance-id))))

(defn- runtime-database
  "`database-of` live runtime record `runtime`."
  [runtime]
  (database-of (:instance-id runtime) (:service-defs runtime) (shared-runtime? runtime)))

(defn- outlives?
  "Whether a chat whose runtime gave it database `was` may run on when it is given `now`
   (`database-of`): not when the database it holds the address of is another than the one its
   session now has, or goes with the runtime — it would keep working on the old one. The shared
   cluster stays where it is whichever runtime stops."
  [was now]
  (or (nil? was) (= was now) (and (= :shared was) (nil? now))))

(def ^:private ^:dynamic *restart-stop*
  "What the stop a restart was handed does with the chat, while `restart-session!` runs it:
   {:project-dir :chat :down}, `:chat` what `stop-session!` takes for the session there and `:down`
   an atom given the down it committed once the runtime's services are stopped, so a stop that
   throws later still says which chat it kept. The stop is the caller's and names no chat, so without this its
   down would end one that runs on."
  nil)

(defn- restart-stop-of
  "`*restart-stop*`, where it is a restart of the session in `project-dir`; else nil."
  [project-dir]
  (when (= (str project-dir) (:project-dir *restart-stop*)) *restart-stop*))

(def ^:private chat-ended-note
  "What a verb that ended a running chat for its database says."
  ;; One that ran on would keep working on the old database.
  (str "The chat was stopped, because this session now uses a different database. Resume it to"
       " continue; it then gets the new addresses."))

(def ^:private chat-left-note
  "What a move to another database says of the session's chat where it could not stop it: other
   sessions run on the runtime it left, and their chats in the same Enclosure."
  (str "This session's chat is still running and still uses the old database, because other"
       " sessions use the runtime it left. Stop the chat and resume it; it then gets the new"
       " addresses."))

(def ^:private chat-held-note
  "What a verb that changed a runtime's database says of a chat it could not stop: a session that
   moved away has its own in the same Enclosure still."
  (str "A chat on this runtime is still running and still uses the old database, because stopping"
       " it would also stop the chat of a session that moved to another runtime. Stop the chat and"
       " resume it; it then gets the new addresses."))

(defn- say-what-became!
  "Say what became of the chats run in `dirs` whose runtime's database changed, by the `down` that
   ended them: stopped, save in an Enclosure another Session holds still (`:held`), which nothing
   ends while it does — there one that runs, or may, runs on, on the old database."
  [dirs {:keys [chats held]}]
  (when (seq (remove (set held) chats)) (println chat-ended-note))
  (when (and (seq held) (service-job/chat-may-run-in? (vec held) dirs)) (println chat-held-note)))

(defn- admission
  "What a checkout refresh of a runtime of project `project-name` serving `members` (worktree to
   session name) admits: for one on the shared cluster (`shared?`), no merged tree holding a
   migration main lacks or holds otherwise, refused with `shared-pg/migration-refusal` naming
   `session`, the session whose verb asked; for any other, everything. Main is `main`, the commit
   pinned when the tree was first examined (`pinned-main`), else the commit main@origin names
   when the tree is compared."
  ([project-name shared? members session] (admission project-name shared? members session nil))
  ([project-name shared? members session main]
  (if-not shared?
    (fn [_ _])
    (fn [repo rev]
      (when-let [paths (seq (shared-pg/offending-migrations repo rev main))]
        (throw (shared-pg/migration-refusal
                {:project project-name :session session
                 :sessions (vec (remove nil? (vals members))) :paths (vec paths)})))))))

(defn- pinned-main
  "The main a candidate examined for `members` (`code-members`) is admitted against, from its
   examination to the write: main@origin's commit now. Pinned, so a fetch moving main while
   services stop cannot refuse, after the stop, a tree admitted before it — the checkout then
   holds main's migrations as admitted, and the next start, join or sync compares it afresh.
   Nil unless some admission of the candidate compares (`shared?`): a runtime off the shared
   cluster never reads main."
  [members shared?]
  (when shared? (shared-pg/main-commit (first (keys members)))))

(defn- migration-refusal? [e]
  (= :migration-on-shared-db (:refused (ex-data e))))

(defn- runtime-dir
  "Where runtime `instance-id`, serving `members` (worktree to session name; `code-members`), runs out of: its own
   checkout, brought up to date with them, when `checkout?` holds; else `fallback`, a member's
   worktree. Throws, changing nothing, when the members' working copies conflict, or when `admit!`
   (`admission`) refuses their merge. `candidate`, when given, is the tree `checkout/examine!`
   admitted for these members, written instead of a new merge."
  ([instance-id members session-edn fallback admit!]
   (runtime-dir instance-id members session-edn fallback admit! nil))
  ([instance-id members session-edn fallback admit! candidate]
   (if (checkout? (keys members))
     (checkout/refresh! instance-id members
                        (fn [dir] (doseq [step (:setup session-edn)] (run-setup-step! step dir)))
                        admit! candidate)
     fallback)))

(defn- sync-checkout!
  "Bring runtime `runtime`'s checkout up to date with `members` (`code-members`), when it runs out of one. A
   conflict, or a working copy that cannot be snapshotted, is reported and the checkout kept as it
   was: a member coming up or going down is not refused for what another member's working copy
   holds. A merge holding a migration the shared cluster would not accept (`admission`) is
   refused to `session`, a member joining, and only reported when `session` is nil, a member
   leaving. `candidate`, when given, is the tree `checkout/examine!` admitted for `members`
   against main commit `main` (`pinned-main`), written instead of a new merge."
  ([runtime members session] (sync-checkout! runtime members session nil nil))
  ([runtime members session candidate main]
   (when (and (:checkout runtime) (checkout? (keys members)))
     (try (checkout/refresh! (:instance-id runtime) members (fn [_])
                             (admission (:project-name runtime) (shared-runtime? runtime)
                                        members session main)
                             candidate)
          (catch clojure.lang.ExceptionInfo e
            (cond
              (and (migration-refusal? e) session) (throw e)
              (or (migration-refusal? e)
                  (#{:checkout-conflict :checkout-unsnapshottable} (:reason (ex-data e))))
              (core/log-step (str "warning: " (ex-message e)))
              :else (throw e)))))))

(defn- start-services!
  "Start runtime `instance-id` cold for the session in `project-dir`, under the union of what it
   and `others` ask for. `others` are the sessions staying on the runtime — those still on it when
   it died, or every member when a join restarts it — worktree to session name; they stay its
   members and are re-registered and re-briefed with the ports it comes up on. `fallback-dir` is
   the worktree the runtime runs out of when it has no checkout of its own (`runtime-dir`).
   `prepared`, when given, is the checkout a caller already brought up to date with these very
   members and admitted for these services before stopping what ran: it is run out of as it is,
   so no merge is made — nor refused — once the old services are gone. Otherwise a
   `(:candidate opts)` — the tree `checkout/examine!` admitted for these members before anything
   stopped, against main commit `(:main opts)` — is what the checkout is written from, rather
   than a new merge. `(:chats opts)`, on a restart its chat outlives, is the Enclosures that chat
   runs in: the runtime comes up on the ports it had, and those it does not take again, all of
   them where it fails to start, are held for the chat (`proc/keep-ports-for-chat!`)."
  ([project-dir project-name instance-id session-edn opts others fallback-dir]
   (start-services! project-dir project-name instance-id session-edn opts others fallback-dir nil))
  ([project-dir project-name instance-id session-edn opts others fallback-dir prepared]
   (core/log-step (str "Starting session " instance-id " (" project-dir ")"))
   ;; One set of picked ports for the whole start: the front's, pre-allocated, are not bound
   ;; until the JVM's :process service starts, after services that pick their own (Postgres).
   ;; Each pick is also published to the ledger every pick reads, held for this runtime for as
   ;; long as it exists — its front ports and its app's inner port among them, which no listener
   ;; holds while its JVM is cold. A start that throws before its record is written gives its
   ;; ports back; one that throws after is up, and keeps them until it is stopped.
   (binding [proc/*picked-ports* (atom #{})
             proc/*port-owner*   instance-id]
    (let [written? (volatile! false)
          started  (volatile! nil)]
    (try
    (let [session-name (:session-name opts)
          all      (assoc others (str project-dir) session-name)
          code     (code-members project-name all {(str project-dir) (:profile opts)})
          services (runtime-service-defs project-name session-edn instance-id (:profile opts) others)
          ;; Refreshed before any service starts, so a refused merge starts neither Postgres nor
          ;; the JVM.
          run-dir  (or prepared
                       (runtime-dir instance-id code session-edn fallback-dir
                                    (admission project-name (shared-defs? services) code session-name
                                               (:main opts))
                                    (:candidate opts)))
          pre-allocated (pre-allocate-ports services run-dir)
          jvm-cfg (resolve-jvm-config (:defaults session-edn) opts)
          init-ctx (merge pre-allocated
                          {:session (cond-> {:project-dir run-dir
                                             :project-name project-name
                                             :instance-id instance-id
                                             :runtime-key (:runtime-key opts)
                                             :jvm jvm-cfg}
                                      session-name (assoc :name session-name)
                                      (checkout? (keys code)) (assoc :git-dir (checkout/git-dir run-dir)))})
          ;; A worktree with no entry yet is given the boot placeholder a background start
          ;; writes, naming this process, before any service starts: a start killed part-way
          ;; leaves no session state, and its stop finds the runtime — and what a service took
          ;; on its behalf, a shared-cluster claim among them — only through this entry.
          placeholder? (not (get (state/read-registry) (str project-dir)))
          _ (when placeholder?
              (state/upsert-registry! (str project-dir)
                                      {:project-dir  (str project-dir)
                                       :project-name project-name
                                       :instance-id  instance-id
                                       :runtime-key  (:runtime-key opts)
                                       :session-name session-name
                                       :boot-pid     (.pid (java.lang.ProcessHandle/current))
                                       :created-at   (core/now-iso)}))
          ;; No session state is persisted unless every service starts. One that throws has
          ;; rolled back what it started, so the placeholder written for it goes too.
          result (try (start-each! init-ctx services opts)
                      (catch Throwable e
                        (when (and placeholder? (instance? Exception e))
                          (state/remove-from-registry! (str project-dir)))
                        (throw e)))
          _ (vreset! started (:started result))
          final-ctx (:ctx result)
          session-data (cond-> {:project-dir run-dir
                                :project-name project-name
                                :instance-id instance-id
                                :runtime-key (:runtime-key opts)
                                :members all
                                :service-defs (:service-defs result)
                                :service-states (:service-states result)
                                :context final-ctx
                                :created-at (core/now-iso)}
                         session-name              (assoc :name session-name)
                         (checkout? (keys code))   (assoc :checkout run-dir))]
      (state/write-session! instance-id session-data)
      (vreset! written? true)
      (when-let [chats (seq (:chats opts))]
        (proc/keep-ports-for-chat! instance-id chats @proc/*picked-ports*))
      ;; The profile is recorded before the briefing, which reads it to choose the full or lite one.
      (rebrief! project-dir session-name (:runtime-key opts) session-data session-edn
                (select-keys opts [:run-dir :profile]))
      (doseq [[dir member] others]
        (rebrief! dir member (:runtime-key opts) session-data session-edn))
      (print-session-summary session-data final-ctx)
      session-data)
    (catch Throwable e
      ;; With no record written nothing else would stop what it started.
      (when-not @written?
        (some-> @started roll-back!)
        (when-let [chats (seq (:chats opts))]
          (proc/keep-ports-for-chat! instance-id chats #{}))
        (proc/release-ports! instance-id))
      (throw e)))))))

(defn- session-alive?
  "Is any of this session's PROCESSES still running? Deliberately narrow: it
   decides only whether re-provisioning would duplicate a live process. The
   :eval service owns no process at all (it is mount state inside the repl
   JVM), so it is invisible here by construction — `reconcile-app!` covers it."
  [session]
  (let [svc-states (:service-states session)]
    (some (fn [[_ s]]
            (when-let [pid (:pid s)]
              (proc/process-alive? pid)))
          svc-states)))

(def ^:private exiting-grace-ms
  "How long, on the awake clock, `await-exiting!` waits for a deaf process to go. A JVM's
   shutdown hooks — closing pools, stopping mount state — take seconds; a minute is far past any
   exit nido has seen and short enough that a wedged one is reported while someone is waiting."
  60000)

(defn- deaf-pids
  "The pids of `session`'s processes that are alive but no longer listening on the port they
   recorded. A recorded port is only ever written once the process was listening on it, so a
   process in this state stopped listening: it is exiting, or wedged. A process with no recorded
   port is never deaf — nothing says it ever listened."
  [session]
  (vec (for [[_ {:keys [pid port]}] (:service-states session)
             :when (and pid (pos-int? port)
                        (proc/process-alive? pid)
                        (not (proc/tcp-open? port)))]
         pid)))

(defn- await-exiting!
  "Wait until no process of runtime `instance-id` is deaf (`deaf-pids`), so the caller decides
   between joining and starting on what will be true rather than on a JVM in its shutdown hooks:
   its pid outlives its nREPL port by seconds, and joining it fails at the app start on a port
   that is already closed. Throws :process-wedged naming the pids when they are still alive and
   deaf after `exiting-grace-ms` — stopping a runtime other sessions may be on is not up's call.
   Returns nil; the caller re-reads the runtime's record, which the exit may have rewritten."
  [instance-id]
  (let [deadline (+ (proc/awake-ms) exiting-grace-ms)]
    (loop [logged? false]
      (when-let [pids (some-> (state/read-session instance-id) deaf-pids not-empty)]
        (when (> (proc/awake-ms) deadline)
          (throw (ex-info (str "Runtime " instance-id " has a process that stopped listening and"
                               " did not exit within " (quot exiting-grace-ms 1000) "s (pid "
                               (str/join ", " pids) ") — stop it, then bring the session up.")
                          {:reason :process-wedged :instance-id instance-id :pids pids})))
        (when-not logged?
          (core/log-step (str "Waiting for " instance-id "'s exiting process (pid "
                              (str/join ", " pids) ") to stop before starting...")))
        (Thread/sleep 250)
        (recur true)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  reconcile-app!
  "Re-start any :eval service of an already-running session whose app is no
   longer listening.

   Without this, a session whose app died inside a living JVM — a failed
   auto-reload, a stray `development/stop` — was unrecoverable: `session-alive?`
   saw the repl pid and short-circuited, so the start-form was never evaluated
   by `up` nor by the dashboard's retry, which then blamed a timeout that had
   not happened.

   Only the apps not listening at its one probe are handed to `start-app!`, so the
   healthy case is a no-op. Exceptions propagate, matching `start-service! :eval`
   on a fresh boot, so the caller reports the real cause. A service with no saved
   state was never started for this session (a profile that excludes the app), so
   it is skipped rather than provisioned here.

   When an app is down, a :shared runtime's cluster is advanced to main@origin before
   any of them is started (`pg/ready-shared-for-app!`), so the start form's Flyway finds a migration main
   re-versioned re-keyed rather than pending; an advance that throws propagates before
   any start form is evaluated."
  [existing]
  (let [apps (for [svc-def (:service-defs existing)
                   :when   (= :eval (:type svc-def))
                   :let    [saved-state (get (:service-states existing) (:name svc-def))]
                   ;; An app on an on-demand JVM that does not run is the front's to start, with
                   ;; the JVM; one whose JVM runs is recovered here like any other. The caller
                   ;; holds the runtime's lock, which the front's start and stop take too, so the
                   ;; JVM cannot come or go between this check and the start.
                   :when   (and saved-state
                                (or (not (:on-demand? saved-state))
                                    (eval-svc/jvm-answers? saved-state)))]
               [svc-def saved-state])]
    ;; The apps down are selected once, and only those are handed to `start-app!`, after the
    ;; advance: an app that stops after this probe is left for a later reconciliation, never
    ;; started without the advance. The port the app itself binds, as `start-app!` reads it: an
    ;; on-demand JVM's front holds :app-port whether or not the app runs.
    (when-let [down (seq (remove (fn [[_ s]] (proc/tcp-open? (or (:bind-port s) (:app-port s)))) apps))]
      (pg/ready-shared-for-app! existing)
      (doseq [[svc-def saved-state] down]
        (eval-svc/start-app! svc-def saved-state (:context existing))))))

(defn- app-down?
  "Would `reconcile-app!` start an app of `existing` — has it an :eval service it started whose
   app is not listening?"
  [existing]
  (some (fn [svc-def]
          (when-let [saved (and (= :eval (:type svc-def))
                                (get (:service-states existing) (:name svc-def)))]
            ;; An on-demand JVM that does not run is the front's to start, as in `reconcile-app!`.
            (and (or (not (:on-demand? saved)) (eval-svc/jvm-answers? saved))
                 (not (proc/tcp-open? (:app-port saved))))))
        (:service-defs existing)))

(defn ^{:malli/schema [:=> [:cat :Path [:maybe :session/instance-id]] [:sequential :string]]}
  sessions-backed-by
  "The sessions, other than the one in `project-dir`, on a runtime other than `except` that runs
   out of `project-dir`: the worktree of the session that started it, which its JVM, classpath and
   generated config live in whether or not that session is still on it. Removing that worktree
   would pull the runtime out from under them, and starting another runtime there would overwrite
   its files."
  [project-dir except]
  (let [dir (str (fs/normalize (fs/absolutize project-dir)))]
    (into []
          (comp (keep #(state/read-session (str (fs/file-name %))))
                (remove #(= except (:instance-id %)))
                (filter #(= dir (str (fs/normalize (fs/absolutize (str (:project-dir %)))))))
                (mapcat #(vals (dissoc (state/members %) (str project-dir) dir))))
          (when (fs/exists? (state/state-dir)) (fs/list-dir (state/state-dir))))))

(defn ^{:malli/schema [:=> [:cat :keyword [:maybe :string] :Path [:maybe :session/instance-id]] :nil]}
  refuse-backing-worktree!
  "Refuse `verb` on the worktree `project-dir` of the session `name` — removing it, or provisioning
   a runtime other than `except` in it — while another session is on a runtime that runs out of
   it: that runtime's JVM, classpath and generated config live there, and it stops only when none
   of its sessions is up. The one guard every path that removes a worktree or places a runtime's
   files in one goes through."
  [verb name project-dir except]
  (let [others (sessions-backed-by project-dir except)]
    (when (seq others)
      (throw (ex-info (str "Refusing " (clojure.core/name verb) " of " name " — its worktree "
                           project-dir " backs the runtime " (str/join ", " others) " are on"
                           "; bring those down first.")
                      {:reason :runtime-backed :verb verb :session name :with (vec others)})))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :Path :session/instance-id] :nil]}
  refuse-start-in-backing-worktree!
  "Refuse bringing the session `name` in `project-dir` up on runtime `instance-id` when that
   would start the runtime there — it is not up with another session on it, so this session
   cannot just join it — while the worktree backs another runtime other sessions are on. Every
   verb that stops or detaches a session before starting it asks this first, under its locks,
   so a refused start leaves the session where it was."
  [name project-dir instance-id]
  (let [existing (state/read-session instance-id)]
    (when-not (and existing (session-alive? existing)
                   (seq (dissoc (state/members existing) (str project-dir))))
      (refuse-backing-worktree! :start name project-dir instance-id))))

(defn ^{:malli/schema [:=> [:cat :session/instance-id] [:sequential :string]]}
  sessions-on
  "The names of the sessions on runtime `instance-id`; empty when it is not up."
  [instance-id]
  (vec (vals (some-> (state/read-session instance-id) state/members))))

(declare stop-session!)

(defn- home-run-dir
  "The Run directory the session `session-name`'s home is linked to, or nil."
  [project-name session-name]
  (when session-name
    (run-link/run-dir (state/session-home-dir project-name session-name))))

(defn- render-member!
  "Render runtime `runtime`'s config files into the worktree `project-dir` of its member
   `session-name`, when the runtime runs out of somewhere else, and record what they replaced under
   the runtime's :member-states so `unrender-member!` restores it. Each test database the runtime
   runs is the member's own in what is rendered there (`test-pg/member-context`): sessions sharing
   a runtime share its app and dev database, never a test database. Nothing for the worktree the
   runtime runs out of, whose files its own services rendered."
  [project-dir session-name runtime]
  (when (and session-name (not= (str project-dir) (str (:project-dir runtime))))
    (let [defs  (:service-defs runtime)
          own   (state/session-key (:project-name runtime) session-name)
          ctx   (reduce (fn [c d]
                          (if (= :test-pg (:type d))
                            (assoc c (keyword (:name d)) (test-pg/member-context (ctx/substitute c d) c own))
                            c))
                        (-> (:context runtime)
                            (assoc-in [:session :name] session-name)
                            (assoc-in [:session :project-dir] (str project-dir)))
                        defs)
          files (into {}
                      (for [d defs :when (= :config-file (:type d))]
                        [(:name d) (:state (service/start-service! (ctx/substitute ctx d) ctx {}))]))]
      (when (seq files)
        (let [instance-id (:instance-id runtime)]
          (state/update-session! instance-id #(assoc-in (or % runtime)
                                                        [:member-states (str project-dir)] files)))))))

(defn- unrender-member!
  "Restore what `render-member!` replaced in the worktree `project-dir`. A file that cannot be
   restored is reported and the rest still are. Returns `runtime` without the record of them."
  [project-dir runtime]
  (doseq [[svc-name saved] (get-in runtime [:member-states (str project-dir)])
          :let [d (some #(when (= svc-name (:name %)) %) (:service-defs runtime))]
          :when d]
    (try (service/stop-service! d saved)
         (catch Exception e
           (println (str "warning: error restoring " (name svc-name) " in " project-dir ": "
                         (ex-message e))))))
  (update runtime :member-states dissoc (str project-dir)))

(defn- rebrief!
  "Register the session `session-name` in `project-dir` as on `runtime` and brief it with the
   runtime's REPL, app and database, keeping the Run its home is linked to, and render the
   runtime's config files into its worktree when the runtime runs out of another
   (`render-member!`). A `profile` given is recorded as the session's own before the briefing,
   which reads it, when it has none."
  ([project-dir session-name runtime-key runtime session-edn]
   (rebrief! project-dir session-name runtime-key runtime session-edn
             {:run-dir (home-run-dir (:project-name runtime) session-name)}))
  ([project-dir session-name runtime-key runtime session-edn {:keys [run-dir profile]}]
   (let [ctx (-> (:context runtime)
                 (assoc-in [:session :name] session-name)
                 (assoc-in [:session :project-dir] (str project-dir)))]
     (register! project-dir session-name runtime-key runtime)
     (record-profile! (:project-name runtime) session-name profile)
     (try (render-member! project-dir session-name runtime)
          (catch Exception e
            (core/log-step (str "warning: rendering " session-name "'s config files: " (ex-message e)))))
     (try (launcher/write-artifacts! ctx session-edn run-dir)
          (catch Exception e
            (core/log-step (str "warning: refresh launcher artifacts: " (ex-message e))))))))

(defn- still-on
  "The sessions other than the one in `project-dir` that runtime `existing` records as members
   and the registry still places on it — worktree to session name."
  [project-dir existing]
  (into {}
        (filter (fn [[dir _]]
                  (= (:instance-id existing) (:instance-id (registry-entry dir)))))
        (some-> existing state/members (dissoc (str project-dir)))))

(defn- destination
  "What runtime `instance-id` of `project-name` would serve were the session in `project-dir`
   to come up on it now — joining `existing` when `join?`, else starting it cold for the members
   still on it: :others the members staying on it, :code the members whose code it serves
   (`code-members`), :defs its service definitions, :missing those a join must restart it for,
   and :refuses? whether its checkout refresh refuses a migration main@origin lacks — by the
   running runtime's recorded mode for a join that restarts nothing, else by `:defs`."
  [project-dir project-name instance-id session-edn opts existing join?]
  (let [others   (cond join?    (dissoc (state/members existing) (str project-dir))
                       existing (still-on project-dir existing)
                       :else    {})
        all      (assoc others (str project-dir) (:session-name opts))
        code     (code-members project-name all {(str project-dir) (:profile opts)})
        defs     (runtime-service-defs project-name session-edn instance-id (:profile opts) others)
        missing  (when join? (remove #(contains? (:service-states existing) (:name %)) defs))
        restart? (or (not join?) (seq missing) (not (:checkout existing)))]
    {:others others :code code :defs defs :missing missing
     :refuses? (if restart? (shared-defs? defs) (shared-runtime? existing))}))

(defn- with-session-lease
  "Run `f`, the start of a session's services, admitted as a :session-start
   (`admission/with-lease`): on the allocation of the verb that entered admission as it started,
   or the lease the lifecycle verb took before its locks — else a lease of its own, held for the
   start and released however it ends, never waited for under a lock. A postmaster its services
   start runs on it too."
  [session-name f]
  (admission/with-lease
   :session-start
   {:on-wait #(core/log-step (str "Waiting for memory to start " session-name "'s services: " %))}
   f))

(defn- join!
  "Put the session `session-name` in `project-dir` on the live runtime `existing`. When the
   runtime already runs everything the joiner asks for, nothing is provisioned: it is recorded as a
   member, registered with the runtime's ports and briefed — its own session home, told the
   runtime's REPL, app and database — and the runtime's checkout, if it has one, takes in its
   working copy. When it asks for a service the runtime lacks, the whole runtime is restarted cold
   under the union of every member's profile and its own, out of the same place, and every member
   is re-briefed with what it came up on; Claude sessions and working copies are not touched. A
   runtime is never grown, nor rolled back, service by service. A runtime that `owes-checkout?` is
   restarted the same way, onto a checkout of its own."
  [project-dir session-name existing session-edn opts]
  (let [{:keys [others code defs missing]}
        (destination project-dir (:project-name existing) (:instance-id existing) session-edn
                     opts existing true)
        moving? (and (not (:checkout existing)) (checkout? (keys code)))]
    (if (or (seq missing) moving?)
      (do
        ;; A conflict between the working copies, or a migration the shared cluster would not
        ;; take, refuses the join before anything is stopped. The checkout written here is still
        ;; served by the running runtime, so its mode admits too: a migration only it refuses is
        ;; not written now, and comes in with the restart once the shared runtime has stopped —
        ;; where the restart, admitting everything, can refuse no migration. A checkout written
        ;; here is the one the restart runs out of, so what was admitted is what is served. Both
        ;; are written from one candidate, admitted for the restart before anything stops, so
        ;; nothing a member snapshots meanwhile is merged — or refused — after the stop.
        (let [target-shared? (shared-defs? defs)
              main      (when (checkout? (keys code))
                          (if (:candidate opts)
                            (:main opts)
                            (pinned-main code (or target-shared?
                                                  (and (:checkout existing)
                                                       (shared-runtime? existing))))))
              candidate (when (checkout? (keys code))
                          (or (:candidate opts)
                              (checkout/examine! (:instance-id existing) code
                                                 (admission (:project-name existing) target-shared?
                                                            code session-name main))))
              opts      (assoc opts :candidate candidate :main main)
              prepared
              (when candidate
                (try (runtime-dir (:instance-id existing) code session-edn nil
                                  (admission (:project-name existing)
                                             (or target-shared?
                                                 (and (:checkout existing) (shared-runtime? existing)))
                                             code session-name main)
                                  candidate)
                     (catch clojure.lang.ExceptionInfo e
                       (when (or target-shared? (not (migration-refusal? e))) (throw e))
                       nil)))]
        (core/log-step (str "Restarting " (:instance-id existing) " for " session-name
                            (if (seq missing)
                              (str ", which asks for " (str/join ", " (map (comp name :name) missing)))
                              ", onto a checkout of its own")))
        ;; Admitted before the stop: a restart that could not start would leave the runtime down.
        (with-session-lease session-name
          #(let [keep? (outlives? (runtime-database existing)
                                  (database-of (:instance-id existing) defs target-shared?))
                 down  (binding [*start-follows?* true]
                         (stop-services! existing (:instance-id existing) (when keep? :kept)))]
             (when-not keep? (say-what-became! (chat-dirs existing) down))
             (start-services! project-dir (:project-name existing) (:instance-id existing) session-edn
                              (cond-> opts keep? (merge (kept-chat down)))
                              others (:project-dir existing) prepared)))
        nil))
      (let [join    #(assoc % :members (assoc (state/members %) (str project-dir) session-name))
            runtime (join existing)]
        (println "Joining running session" (:instance-id runtime))
        ;; Brought up to date before the joiner is recorded: a merge refused for a migration
        ;; leaves the runtime without it.
        (sync-checkout! runtime code session-name (:candidate opts) (:main opts))
        ;; The membership is added to the record as it is now, not to `existing`: an on-demand
        ;; front writes the JVM's pid into it meanwhile, from outside this runtime's lock.
        (let [runtime (state/update-session! (:instance-id runtime) #(join (or % existing)))]
          (rebrief! project-dir session-name (:runtime-key opts) runtime session-edn
                    (select-keys opts [:run-dir :profile]))
          ;; Starting an app that stopped is a start of the session's services, so it is admitted;
          ;; a runtime whose apps all listen starts nothing and takes no lease. `start-app!` takes
          ;; its admission at the start it decides on, so an app that stops after this probe is
          ;; still started only admitted.
          (if (app-down? runtime)
            (with-session-lease session-name #(reconcile-app! runtime))
            (reconcile-app! runtime)))
        nil))))

(defn- keeps-database?
  "Whether a chat run on runtime `on` may run on once its session comes up on runtime `instance-id`
   — `existing`, joined when `join?` — as `destination` answered `dest` (`outlives?`)."
  [on instance-id existing join? dest]
  (outlives? (some-> (state/read-session on) runtime-database)
             (if (and join? (empty? (:missing dest)))
               (runtime-database existing)
               (database-of instance-id (:defs dest) (shared-defs? (:defs dest))))))

(defn- leave-for!
  "Take the session `session-name` in `project-dir` off runtime `on` for runtime `instance-id`, with
   `stop!` — given what becomes of its chat, as `stop-session!` takes it, and answering the down it
   committed — and say what became of a chat its new database (`keep?` false) parts it from."
  [project-dir project-name on instance-id session-name keep? stop!]
  (let [;; Others keep the runtime up, so no down can end this session's chat and spare theirs.
        stays?   (seq (dissoc (some-> (state/read-session on) state/members) (str project-dir)))
        runs-on? (or keep? stays?)
        ;; Kept before the stop: once the session is off its runtime, nothing else names the one a
        ;; down must reach to end its chat, should the start that follows fail.
        _        (when runs-on?
                   (state/note-chat-runtime! project-dir instance-id session-name))
        carry!   #(carry-chat! project-name on instance-id project-dir session-name stays?)
        ;; With no down to leave the chat to the other runtime, it is recorded there first.
        carried  (when stays? (carry!))
        down     (binding [*start-follows?* true] (stop! (when runs-on? {:to instance-id})))
        chats    (cond stays? carried
                       keep?  (carry!)
                       :else  (:chats down))]
    (cond
      (or keep? (empty? chats)) nil
      (not stays?)              (say-what-became! (session-chat-dirs project-name project-dir session-name) down)
      (service-job/chat-may-run-in?
       chats (session-chat-dirs project-name project-dir session-name))
      (println chat-left-note))))

(defn ^{:malli/schema [:=> [:cat :Path :map] :any]}
  start-session!
  "Bring the session in `project-dir` up on the runtime `(:runtime-key opts)` names, using the
   project's session.edn. A runtime is keyed by that key whole — nido passes a workstream's id, so
   every session of a workstream shares one JVM, app and database. When no key is passed the
   session stays on the runtime it is on; a worktree with neither is refused. The project's own
   checkout is always its own runtime.

   Joins the runtime when it is live, starts its services when it is not; a runtime whose process
   has stopped listening is waited out first (`await-exiting!`). A session on another
   runtime leaves that one first, so it is never on two.
   opts: {:runtime-key string, :session-name string, :profile <resolved-profile-map>,
          :jvm-heap-max string, :jvm-aliases [kw], :jvm-extra-opts [str], :run-dir path}
   A move's destination is admitted before the session leaves its runtime, and every refresh
   that follows writes that admitted tree, carried as `:candidate` in opts with the main commit
   it was admitted against as `:main` (`pinned-main`). A chat the session runs is left running by
   the move, on the Session of the runtime it moves to, unless the move gives it another database
   (`outlives?`): then it ends, and the move says so — or, where other sessions stay on the runtime
   it left, whose chats run in the same Enclosure, runs on, and the move says that."
  [project-dir {:keys [profile] :as opts}]
  (let [opts         (assoc opts
                            :profile (or profile {:services :all
                                                  :worktree {:strategy :git-worktree}})
                            :runtime-key (or (:runtime-key opts) (runtime-key-of project-dir)))
        project-name (resolve-project-name project-dir)
        instance-id  (runtime-instance-id project-dir project-name (:runtime-key opts))
        session-edn  (load-session-edn project-name)
        on           (resolve-instance-id project-dir)
        ;; Read before leaving another runtime, which removes the session home and its run link.
        opts         (assoc opts :run-dir (or (:run-dir opts)
                                              (home-run-dir project-name (:session-name opts))))
        _            (await-exiting! instance-id)
        existing     (state/read-session instance-id)
        join?        (and existing (session-alive? existing))]
    ;; Refuse before leaving anything.
    (refuse-start-in-backing-worktree! (:session-name opts) project-dir instance-id)
    ;; A move is admitted by its destination before the session leaves the runtime it runs on,
    ;; and the candidate admitted is what the destination is then written from: nothing is
    ;; merged, nor refused, once the source's services have stopped.
    (let [moves? (and on (not= on instance-id))
          dest   (when moves? (destination project-dir project-name instance-id
                                           session-edn opts existing join?))
          opts (if moves?
                 (let [{:keys [code refuses?]} dest]
                   (cond-> opts
                     (checkout? (keys code))
                     (as-> o (let [main (pinned-main code refuses?)]
                               (assoc o :main main
                                      :candidate (checkout/examine! instance-id code
                                                                    (admission project-name refuses? code
                                                                               (:session-name opts)
                                                                               main)))))))
                 opts)]
      (when moves?
        (core/log-step (str "Leaving runtime " on " for " instance-id))
        (leave-for! project-dir project-name on instance-id (:session-name opts)
                    (keeps-database? on instance-id existing join? dest)
                    #(stop-session! project-dir %)))
      ;; A chat a failed move left on some other runtime is reached by no later down of this one.
      (when-not (contains? #{nil instance-id} (:runtime (state/chat-runtime project-dir)))
        (end-moved-chat! project-dir))
      ;; Setup prepares this session's own working copy, whether its runtime is started or joined.
      (doseq [step (:setup session-edn)]
        (run-setup-step! step project-dir))
      ;; The session briefing is now injected at launch (--append-system-prompt),
      ;; so the worktree stays pure project code: remove any prior nido-managed
      ;; CLAUDE.md instead of writing one. (Session-home dissolution, step 2.)
      (try (agent-guidance/remove! project-dir)
           (catch Exception e
             (core/log-step (str "warning: failed to remove agent CLAUDE.md: "
                                 (ex-message e)))))
      (if join?
        (join! project-dir (:session-name opts) existing session-edn opts)
        (with-session-lease (:session-name opts)
          #(start-services! project-dir project-name instance-id session-edn opts
                            (if existing (still-on project-dir existing) {}) project-dir))))))

(defn- restart-stop!
  "Run `stop!`, a restart's stop of the session in `project-dir`, on runtime `on` and coming up on
   `instance-id`, with its down saying what becomes of the chat: that it runs on where `keep?`, on
   the runtime it moves to where that is another. Answers what the start is handed of a chat that
   runs on through a restart of its own runtime (`kept-chat`), whose ports it keeps for it. Where
   this throws once the runtime is stopped, no start follows to come up on those ports, so they are
   held for that chat (`proc/keep-ports-for-chat!`)."
  [project-dir project-name on instance-id session-name keep? stop!]
  (let [committed (atom nil)
        stop (fn [chat]
               (binding [*start-follows?* true
                         *restart-stop* {:project-dir (str project-dir) :chat chat :down committed}]
                 (stop!))
               @committed)]
    (cond
      (nil? on) (do (stop nil) nil)
      (not= on instance-id)
      (do (leave-for! project-dir project-name on instance-id session-name keep? stop) nil)
      :else
      (try
        (let [data     (state/pg-data-dir instance-id)
              own?     (and (= instance-id (some-> (state/read-session on) runtime-database))
                            (fs/exists? data))
              ;; As a move's: what a later down ends the chat by, should the start fail.
              _        (when keep? (state/note-chat-runtime! project-dir instance-id session-name))
              down     (stop (when keep? :kept))
              chats    (:chats down)
              dropped? (and keep? own? (not (fs/exists? data)))
              ;; ending the chat also lets go of the ports held for it
              held     (:held (if dropped? (end-moved-chat! project-dir) down))]
          (when (or dropped? (not keep?))
            (say-what-became! (session-chat-dirs project-name project-dir session-name)
                              {:chats chats :held held}))
          (when (and keep? (not dropped?)) (kept-chat down)))
        (catch Throwable e
          (when-let [chats (and keep? (seq (:chats @committed)))]
            (proc/keep-ports-for-chat! instance-id chats #{}))
          (throw e))))))

(defn ^{:malli/schema [:=> [:cat :Path :map :any [:maybe :any]] :any]}
  restart-session!
  "Stop the session in `project-dir` and bring it up again on runtime `(:runtime-key opts)`, as
   `start-session!` does, with `stop!` doing the stop and whatever must happen between the two —
   dropping a database, changing its pg mode. The start is admitted FIRST: the tree the runtime
   would be brought up from once the session has stopped — joining the members still on it, else
   started cold — is examined (`checkout/examine!`) before `stop!` runs, and is what the start
   then writes. So a conflict or a migration the runtime would refuse refuses the restart with
   the session still running and nothing deleted, as does a down the core does not commit;
   `refused!`, when given, is called first, to undo what the caller changed before asking. Read the pg
   mode the start will have before
   calling: it is what admits.

   A chat the session runs is left running by the down `stop!` commits, which says so, unless the
   start gives it another database (`keeps-database?`): then it ends, and the restart says so. A
   `stop!` that dropped the runtime's own cluster, which nothing tells beforehand, has the chat
   ended by a down of its own before the start."
  [project-dir opts stop! refused!]
  (let [opts         (assoc opts :profile (or (:profile opts) {:services :all
                                                                :worktree {:strategy :git-worktree}}))
        project-name (resolve-project-name project-dir)
        instance-id  (runtime-instance-id project-dir project-name (:runtime-key opts))
        session-edn  (load-session-edn project-name)
        existing     (state/read-session instance-id)
        join?        (boolean (and existing (session-alive? existing)
                                   (seq (still-on project-dir existing))))
        {:keys [code refuses?] :as dest} (destination project-dir project-name instance-id session-edn
                                                      opts existing join?)
        [main candidate]
        (when (checkout? (keys code))
          (try (let [main (pinned-main code refuses?)]
                 [main (checkout/examine! instance-id code
                                          (admission project-name refuses? code
                                                     (:session-name opts) main))])
               (catch Throwable e
                 (when refused! (refused!))
                 (throw e))))]
    (let [on    (resolve-instance-id project-dir)
          {:keys [chats] :as kept}
          (try (restart-stop! project-dir project-name on instance-id (:session-name opts)
                              (boolean (when on (keeps-database? on instance-id existing join? dest)))
                              stop!)
               (catch clojure.lang.ExceptionInfo e
                 ;; refused before anything stopped: what the caller changed before asking is undone
                 (when (and refused! (= :down-not-committed (:reason (ex-data e))) (state/read-session on))
                   (refused!))
                 (throw e)))
          ;; none, unless the stop failed to clear it
          left  (state/read-session instance-id)]
      (try
        (start-session! project-dir (cond-> opts
                                      candidate (assoc :candidate candidate :main main)
                                      kept      (merge kept)))
        (catch Throwable e
          ;; A start that failed before it reached its services left the ports the chat knows held
          ;; for a runtime that is not up.
          (when (and (seq chats) (= left (state/read-session instance-id)))
            (proc/keep-ports-for-chat! instance-id chats #{}))
          (throw e))))))

;; ---------------------------------------------------------------------------
;; Legacy session detection
;; ---------------------------------------------------------------------------

(defn- read-legacy-session [project-dir]
  (let [legacy-path (str (fs/path project-dir ".codex" "session.edn"))]
    (io/read-edn legacy-path)))

(defn- restarts-for-others?
  "Whether the departure of the session in `project-dir` from runtime `session` restarts it for
   the sessions still on it: none of them asks for a service, and it runs some."
  [project-dir session]
  (let [others (dissoc (state/members session) (str project-dir))]
    (boolean (and (seq others) (seq (:service-defs session))
                  (= [] (runtime-services (:project-name session) {:services []} others))))))

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  departure-restarts?
  "Whether taking the session in `project-dir` off its runtime, as it stands now, restarts the
   runtime for the sessions still on it — a start, which a stop that leads to one is admitted for
   before it takes its locks."
  [project-dir]
  (let [session (some-> (resolve-instance-id project-dir) state/read-session)]
    (boolean (and session (restarts-for-others? project-dir session)))))

(defn- stop-for-others!
  "Stop runtime `session`'s services for the sessions `others` a departure leaves on it, who ask
   for none, saying what became of its chats where they do not outlive the restart. Answers what
   the start that follows needs: {:session-edn :profile :keep? :down}. Throws, with nothing
   stopped, where the down is not committed."
  [session instance-id others chat]
  (let [[dir member] (first others)
        session-edn  (load-session-edn (:project-name session))
        _            (core/log-step (str "Stopping " instance-id "'s services: "
                                         (str/join ", " (vals others)) " ask for none"))
        profile      (read-profile-for-session (:project-name session) member)
        defs         (runtime-service-defs (:project-name session) session-edn instance-id profile
                                           (dissoc others dir))
        keep?        (or (= :kept chat)
                         (outlives? (runtime-database session)
                                    (database-of instance-id defs (shared-defs? defs))))
        down         (binding [*start-follows?* true]
                       (stop-services! session instance-id (when keep? :kept)))]
    ;; the leaver's own among them, unless it runs on where the leaver goes
    (when-not keep?
      (say-what-became! (chat-dirs (cond-> session chat (assoc :members others))) down))
    {:session-edn session-edn :profile profile :keep? keep? :down down}))

(defn- leave!
  "Take the session in `project-dir` off runtime `session`, which other sessions are still on:
   drop its membership, its registry entry and its session home, restore the config files
   rendered into its worktree, and take its working copy out of the runtime's checkout. Its
   services keep running for the others — unless none of them asks for a service, as a conductor
   does not: then the runtime is restarted cold under what they ask for, which is nothing, so the
   last member that wanted a JVM takes it down with it. Their chats outlive that restart unless
   their database goes with it (`outlives?`) — and not for the session's own restart (`chat`
   :kept), which brings that database back. A move or a restart (`*start-follows?*`) keeps the
   session home: the session's own chat, which no down of a runtime that stays up ends, runs in it."
  [project-dir session chat]
  (let [instance-id (:instance-id session)
        session-name (get (state/members session) (str project-dir))
        others       (dissoc (state/members session) (str project-dir))
        restart?     (restarts-for-others? project-dir session)]
    ;; A departure that restarts the runtime for the others starts it, and briefs them: admitted
    ;; before its first step — on the lease its verb took before its locks, since it is a
    ;; departure that restarts (`departure-restarts?`).
    ((if restart? #(with-session-lease (val (first others)) %) #(%))
     (fn []
       ;; First, so a departure refused for a down not committed changes nothing, and the session is
       ;; on its runtime still, to leave it again.
       (let [stopped (when restart? (stop-for-others! session instance-id others chat))]
         (try
           (unrender-member! project-dir session)
           ;; Taken off the record as it is now, not `session`: an on-demand front writes the JVM's pid
           ;; into it meanwhile, from outside this runtime's lock.
           (state/update-session! instance-id
                                  #(-> (or % session)
                                       (update :member-states dissoc (str project-dir))
                                       (as-> r (assoc r :members (dissoc (state/members r) (str project-dir))))))
           (state/remove-from-registry! (str project-dir))
           (sync-checkout! session (code-members (:project-name session) others) nil)
           (when (and session-name (not chat) (not *start-follows?*))
             (try (launcher/remove-artifacts! (:project-name session) session-name)
                  (catch Exception e
                    (core/log-step (str "warning: failed to remove launcher artifacts: "
                                        (ex-message e))))))
           (catch Throwable e
             ;; The start below is not reached, to hold for the chats that run on the ports they know.
             (when-let [chats (and (:keep? stopped) (seq (:chats (:down stopped))))]
               (proc/keep-ports-for-chat! instance-id chats #{}))
             (throw e)))
         (if restart?
           (let [[dir member] (first others)
                 {:keys [session-edn profile keep? down]} stopped
                 restarted (start-services! dir (:project-name session) instance-id session-edn
                                            (cond-> {:session-name member
                                                     :profile      profile
                                                     :runtime-key  (:runtime-key session)}
                                              keep? (merge (kept-chat down)))
                                            (dissoc others dir) dir)]
             ;; Serving no member's code, it runs out of no checkout; nothing else would remove it.
             (when (and (:checkout session) (not (:checkout restarted)))
               (checkout/remove! instance-id dir)))
           (println "Left session" instance-id "— still running for" (str/join ", " (vals others)))))))))

(defn ^{:malli/schema [:=> [:cat :Path [:? :any]] :any]}
  stop-session!
  "Take the session in `project-dir` off its runtime, stopping the runtime's services when no
   other session is on it. A session its chat outlived the runtime of, by a move whose start then
   failed, has that chat ended. `chat`, given by a move the chat outlives, is what
   `stop-services!` takes; the session home the chat runs in is then left to the start that
   follows. With none given, a restart's stop does with the chat what the restart decided
   (`*restart-stop*`) and any other ends it. Answers the down it committed, if it stopped the
   runtime."
  ([project-dir]
   (stop-session! project-dir (:chat (restart-stop-of project-dir))))
  ([project-dir chat]
  (let [instance-id (resolve-instance-id project-dir)
        session (or (some-> instance-id state/read-session)
                    ;; Legacy fallback
                    (when-let [legacy (read-legacy-session project-dir)]
                      (core/log-step "Found legacy session format, converting...")
                      legacy))]
    (cond
      (not session)
      ;; A start that never completed wrote no session.edn, yet a service it
      ;; reached may have left a detached process on its own record.
      (do (when-not chat (end-moved-chat! project-dir))
          (stop-services! {:project-name (resolve-project-name project-dir)} instance-id)
          ;; Nor did it replace the placeholder that said it was coming up.
          (when (= :booting (state/entry-phase (get (state/read-registry) project-dir)))
            (state/remove-from-registry! project-dir))
          (println "No session to stop for" project-dir))

      (seq (dissoc (state/members session) (str project-dir)))
      (do (leave! project-dir session chat)
          (when-not chat (state/forget-chat-runtime! project-dir))
          nil)

      :else
      (do
        (core/log-step (str "Stopping session " instance-id))
        (let [down (stop-services! session instance-id chat)]
        (some-> (restart-stop-of project-dir) :down (reset! down))
        ;; Only now: a stop refused for a down not committed leaves the services running on them.
        (doseq [dir (keys (:member-states session))]
          (unrender-member! dir session))
        ;; A chat no down ended runs on, with nothing else left to find it by: the next stop ends it.
        (cond (and down (uncommitted? down))
              (state/note-chat-runtime! project-dir instance-id
                                        (get (state/members session) (str project-dir) (:name session)))
              (not chat) (state/forget-chat-runtime! project-dir))
        (when (:checkout session)
          (checkout/remove! instance-id (str project-dir)))
        ;; Clean up state
        (when instance-id (state/delete-session! instance-id))
        (state/remove-from-registry! (str project-dir))
        ;; Clean up legacy session file if it exists
        (let [legacy-file (str (fs/path project-dir ".codex" "session.edn"))]
          (fs/delete-if-exists legacy-file))
        ;; Clean up .nrepl-port — in the worktree the runtime ran out of too, which is not this
        ;; one when the last session off a shared runtime is not the one that started it.
        (doseq [dir (distinct [(str project-dir) (str (or (:project-dir session) project-dir))])]
          (fs/delete-if-exists (str (fs/path dir ".nrepl-port"))))
        ;; Remove nido-managed CLAUDE.md
        (try (agent-guidance/remove! project-dir)
             (catch Exception e
               (core/log-step (str "warning: failed to remove agent CLAUDE.md: "
                                   (ex-message e)))))
        ;; A chat that runs on runs in its session home, which the start that follows writes again.
        ;; So does one its end does not reach, since another Session holds its Enclosure still.
        (when-not (and *start-follows?* (seq (if chat (:chats down) (:held down))))
          (try (launcher/remove-artifacts! (:project-name session)
                                           (get (state/members session) (str project-dir) (:name session)))
               (catch Exception e
                 (core/log-step (str "warning: failed to remove launcher artifacts: "
                                     (ex-message e))))))
        (println "Stopped session" instance-id)
        down))))))

(defn ^{:malli/schema [:function [:=> [:cat :Path] [:maybe :Path]]
                       [:=> [:cat :Path [:maybe :session/instance-id]] [:maybe :Path]]]}
  sync-runtime!
  "Bring the checkout of the runtime the session in `project-dir` is on up to date with every
   member's working copy, snapshotting each, so what they changed — code or not — is what the
   runtime's JVM and app read. Returns the checkout's directory; nil when the runtime runs out of a
   member's worktree, where there is nothing to bring up to date. Throws when no session is up in
   `project-dir`, and, changing nothing, when the members' working copies conflict or, on the
   shared cluster, hold a migration main@origin does not (`admission`).

   Membership is read here, so a caller runs this holding the lock of runtime `instance-id` — the
   one `resolve-instance-id` gave it before taking that lock — as every join and departure does:
   a membership read before a departure would put the departed member's files back. Throws, as
   when no session is up, when `project-dir` is no longer on that runtime."
  ([project-dir] (sync-runtime! project-dir (resolve-instance-id project-dir)))
  ([project-dir instance-id]
   (let [runtime (some-> instance-id state/read-session)]
     (when-not (and runtime (= instance-id (resolve-instance-id project-dir)))
       (throw (ex-info (str "No session is up in " project-dir) {:reason :no-session})))
     (let [code (code-members (:project-name runtime) (state/members runtime))]
       (when (and (:checkout runtime) (seq code))
         (checkout/refresh! (:instance-id runtime) code (fn [_])
                            (admission (:project-name runtime) (shared-runtime? runtime) code
                                       (get (state/members runtime) (str project-dir)))))))))

(defn- print-failed-wake!
  "Print when and why the newest on-demand JVM start of runtime `instance-id` failed, as the
   project's cold-start log records it; nothing when it did not fail or none was made. Newest by
   the instant it was requested: a record whose append failed lands after later starts' records."
  [project-name instance-id]
  (let [{:keys [outcome ended-at cause]}
        (->> (cold-starts/starts (str project-name) nil)
             (filter #(= instance-id (:instance-id %)))
             (sort-by #(java.time.Instant/parse (:requested-at %)))
             last)]
    (when (= :failed outcome)
      (println "  last JVM start: failed at" ended-at)
      (println "    cause:" cause))))

(defn ^{:malli/schema [:=> [:cat :Path] :any]}
  session-status
  "Show status for a project session: each service's, and, when the newest start of its on-demand
   JVM failed, when and why."
  [project-dir]
  (let [project-name (resolve-project-name project-dir)
        instance-id (resolve-instance-id project-dir)
        session (or (some-> instance-id state/read-session)
                    (read-legacy-session project-dir))]
    (if-not session
      (println "No session found for" project-dir)
      (let [service-defs (or (:service-defs session) [])
            service-states (or (:service-states session) {})]
        (println "nido session:")
        (println "  project:" project-dir)
        (println "  project-name:" project-name)
        (println "  instance-id:" instance-id)
        (doseq [svc-def service-defs]
          (let [svc-name (:name svc-def)
                saved-state (get service-states svc-name)]
            (when saved-state
              (let [status (try
                             (service/service-status svc-def saved-state)
                             (catch Exception e
                               {:alive? false :error (ex-message e)}))]
                (println (str "  " (name svc-name) ":"))
                (doseq [[k v] (sort-by key status)]
                  (println (str "    " (name k) ": " v)))))))
        (print-failed-wake! (or (:project-name session) project-name) instance-id)
        (println "  state file:" (state/session-state-file instance-id))))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  list-sessions
  "List all sessions tracked by the nido registry."
  []
  (let [registry (state/read-registry)]
    (if (seq registry)
      (doseq [[project-dir entry] (sort-by key registry)]
        (let [repl-pid (:repl-pid entry)
              app-port (:app-port entry)
              pg-port (:pg-port entry)]
          (println "-")
          (println "  project:" project-dir)
          (when-let [name (:project-name entry)]
            (println "  name:" name))
          (println "  url:" (:url entry))
          (println "  app port:" app-port)
          (println "  nrepl port:" (:nrepl-port entry))
          (println "  repl pid:" repl-pid)
          (println "  repl alive:" (and (pos-int? repl-pid) (proc/process-alive? repl-pid)))
          (println "  app listening:" (and (pos-int? app-port) (proc/tcp-open? app-port)))
          (when pg-port
            (println "  pg port:" pg-port)
            (println "  pg listening:" (proc/tcp-open? pg-port)))))
      (println "No sessions tracked."))))
