(ns nido.session.template
  "Per-project Postgres template cluster. Lives at
   ~/.nido/templates/<project-name>/pg-data/ and acts as the source for copy-on-write
   clones when a session starts with :clone-from-template on its :postgresql
   service.

   Lifecycle:
     init     — initdb a fresh template, start, apply baseline/extensions,
                stop cleanly. Idempotent on PGDATA existence.
     refresh  — start template, run project-declared :refresh-steps
                (e.g. fetch & restore a staging dump), stop cleanly.
     rollback — restore the pre-refresh snapshot a killed refresh left.
     status   — report whether the template exists, its port, last-refresh.
     destroy  — stop if running and remove PGDATA + metadata.

   A template must always be left stopped when no nido operation is actively
   using it — cloning a running cluster would give the clone a stale
   postmaster.pid and refuse to start."
  (:require
   [babashka.fs :as fs]
   [nido.session.commands :as commands]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.session.engine :as engine]
   [nido.session.services.postgresql :as pg]
   [nido.session.state :as state]))

(defn- load-template-config
  "Extract the :templates :pg config from a project's session.edn."
  [session-edn]
  (or (get-in session-edn [:templates :pg])
      (throw (ex-info "No :templates :pg config in session.edn"
                      {:hint (str "Declare template config under "
                                  ":templates :pg in ~/.nido/projects/<name>/session.edn")}))))

(defn- resolve-project-dir
  "Look up the project's canonical source directory from the project registry."
  [project-name]
  (or (get-in (config/read-projects) [project-name :directory])
      (throw (ex-info (str "Project not registered: " project-name)
                      {:hint "Run `bb nido:project:add <name> <directory>` first."
                       :project-name project-name}))))

(defn- pick-template-port
  "The port the template cluster of `project-name` listens on while it runs: platform-process picks
   it in the clutch's band — from the port session.edn declares, else 5499 — and holds it in the
   port ledger for the template until `release-template-port!`."
  [project-name declared]
  (binding [proc/*port-owner* (str "template-pg:" (name project-name))]
    (proc/find-available-port (or declared 5499) 200 {:probe :listen})))

(defn- release-template-port! [project-name]
  (proc/release-ports! (str "template-pg:" (name project-name))))

(defn- template-context
  "Build the template substitution context used by refresh-steps commands."
  [project-name project-dir template-cfg pg-port data-dir bin-dir]
  {:project {:name project-name :dir project-dir}
   :template {:pg (merge {:port pg-port
                          :data-dir data-dir
                          :bin-dir bin-dir}
                         (select-keys template-cfg
                                      [:db-name :db-user :schema]))}})

(defn- ensure-stopped!
  "Ensure the template cluster at data-dir is stopped. No-op if not running."
  [data-dir]
  (when (and (fs/exists? data-dir)
             (not (pg/template-stopped? data-dir)))
    (pg/pg-ctl-stop! data-dir)))

(defn- update-meta!
  "Merge fields into the template metadata file."
  [project-name patch]
  (let [existing (or (state/read-template-meta project-name) {})]
    (state/write-template-meta! project-name (merge existing patch))))

(defn- restore-snapshot!
  "Replace the template at `data-dir` with its pre-refresh snapshot, consuming
   the snapshot."
  [data-dir]
  (ensure-stopped! data-dir)                  ; can't swap a running cluster's dir
  (fs/delete-tree data-dir)
  (fs/move (state/refresh-snapshot-dir data-dir) data-dir))

(defn- with-template-rollback
  "Protect the template from a failed refresh. Clone (copy-on-write) the (stopped) template
   at `data-dir` to its refresh snapshot, run `thunk`, and on success discard
   the snapshot. On ANY throw, restore `data-dir` from the snapshot and
   rethrow — so a failed fetch or a half-completed restore can never leave the
   template destroyed.

   A killed refresh throws nothing and leaves its snapshot behind. That
   snapshot is the known-good template, so it is restored before anything
   else, never discarded: replacing it with a snapshot of the half-refreshed
   `data-dir` would lose the last good copy.

   The protective snapshot is taken BEFORE `thunk` runs anything destructive,
   so if it can't be made (an uninitialized or running template),
   `clone-pgdata!` throws here and `thunk` never runs — the template is left
   untouched. The caller must have already stopped the cluster (cloning a
   running cluster is refused)."
  [data-dir thunk]
  (let [backup-dir (state/refresh-snapshot-dir data-dir)]
    (when (fs/exists? backup-dir)
      (core/log-step (str "An earlier refresh was interrupted — restoring the "
                          "pre-refresh template at " data-dir " first"))
      (restore-snapshot! data-dir))
    (pg/clone-pgdata! data-dir backup-dir)
    (try
      (let [result (thunk)]
        (fs/delete-tree backup-dir)
        result)
      (catch Throwable t
        (core/log-step
         (str "Refresh failed — restoring template from pre-refresh snapshot at " data-dir))
        (restore-snapshot! data-dir)
        (throw t)))))

(defn- dir-bytes
  "Total size in bytes of the regular files under `dir`."
  [dir]
  (transduce (comp (filter #(.isFile ^java.io.File %))
                   (map #(.length ^java.io.File %)))
             + 0 (file-seq (fs/file dir))))

(defn- free-bytes
  "Bytes available to this user on the volume holding `dir`."
  [dir]
  (.getUsableSpace (fs/file dir)))

(def ^:private refresh-headroom
  "Slack on top of the template's current size, for WAL and for a restore
   that comes out somewhat larger than the last one."
  1.1)

(defn- ensure-room-for-refresh!
  "Refuse a refresh the volume cannot hold, before anything slow or
   destructive runs.

   A refresh needs about a whole template's worth of FREE space, not the
   difference between old and new: the pre-refresh snapshot is a copy-on-write clone
   that keeps every block of the old template alive until the refresh ends,
   so dropping the old database frees nothing and the restore writes every
   block anew. Space a refresh step itself uses (a fetched dump, say) is not
   counted — nido cannot know it."
  [data-dir]
  (let [need (long (* refresh-headroom (dir-bytes data-dir)))
        have (free-bytes data-dir)
        gb   #(format "%.1f GB" (/ (double %) 1e9))]
    (when (< have need)
      (throw (ex-info (str "Not enough free disk space to refresh the template: "
                           "needs about " (gb need) ", " (gb have) " free")
                      {:data-dir data-dir :need-bytes need :free-bytes have
                       :hint (str "Free at least " (gb (- need have))
                                  " on the volume holding " data-dir
                                  ". The restore writes a full new copy while "
                                  "the old template is kept as the rollback "
                                  "snapshot.")})))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  rollback!
  "Restore the template a killed refresh left half-built from its pre-refresh
   snapshot. No-op when there is no snapshot. Refuses while the template is
   running, because a live refresh also has a snapshot and rolling it back
   would destroy that refresh's work mid-flight."
  [project-name]
  (let [data-dir (state/template-pg-data-dir project-name)]
    (cond
      (not (fs/exists? (state/refresh-snapshot-dir data-dir)))
      (core/log-step (str "No interrupted refresh for " project-name " — nothing to roll back."))

      (not (pg/template-stopped? data-dir))
      (throw (ex-info "Template is running — a refresh may be in progress; refusing to roll back"
                      {:project-name project-name :data-dir data-dir
                       :hint (str "If no refresh is running, stop it with "
                                  "`bb nido:template:pg:stop :project " project-name "` first.")}))

      :else
      (do (restore-snapshot! data-dir)
          (core/log-step (str "Template restored from its pre-refresh snapshot at " data-dir))))))

;; ---------------------------------------------------------------------------
;; init
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :ProjectName [:* :any]] :any]}
  init!
  "Create a fresh template cluster from scratch: initdb, start, apply
   extensions/schema, stop. Idempotent: if the template already exists, does
   nothing unless :force is set."
  [project-name & {:keys [force?] :or {force? false}}]
  (let [session-edn (engine/load-session-edn project-name)
        template-cfg (load-template-config session-edn)
        {:keys [db-name db-user schema extensions]
         :or {db-user "user" db-name "postgres"}} template-cfg
        data-dir (state/template-pg-data-dir project-name)
        log-path (state/template-log-file project-name)
        bin-dir (pg/find-pg-bin-dir)
        already-initialized? (fs/exists? (str (fs/path data-dir "PG_VERSION")))]
    (cond
      (and already-initialized? (not force?))
      (do (core/log-step (str "Template already initialized for " project-name
                              " — use :force? true to rebuild."))
          nil)

      :else
      (do
        (when already-initialized?
          (core/log-step "Rebuilding template (force)...")
          (ensure-stopped! data-dir)
          (fs/delete-tree data-dir))
        (fs/create-dirs (state/project-template-dir project-name))
        (pg/initdb! bin-dir data-dir db-user nil)
        (let [port (pick-template-port project-name (:port template-cfg))]
        ;; the start is inside the try: a start that throws still stops what it started and
        ;; gives the port back to the ledger
        (try
          ;; No lock is held here, so the start waits for its admission in place.
          (pg/with-start-admission data-dir #(pg/pg-ctl-start! bin-dir data-dir port log-path))
          (pg/wait-for-tcp! port)
          (let [project-dir (resolve-project-dir project-name)]
            ;; Create application DB and apply schema/extensions via the same
            ;; helper the session pg service uses. No baseline here — template
            ;; refresh is the mechanism for loading real data.
            (pg/setup-fresh-database! {:bin-dir bin-dir :pg-port port
                                         :db-user db-user :db-name db-name
                                         :schema schema :extensions extensions
                                         :baseline nil
                                         :project-dir project-dir}))
          (finally
            (try (pg/pg-ctl-stop! data-dir)
                 (finally (release-template-port! project-name)))))
        (update-meta! project-name
                      {:project-name project-name
                       :data-dir data-dir
                       :port port
                       :initialized-at (core/now-iso)}))
        (core/log-step (str "Template initialized at " data-dir))))))

;; ---------------------------------------------------------------------------
;; refresh
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  refresh!
  "Start the template cluster and run project-declared :refresh-steps against
   it (e.g. :db/get-dump then :db/restore). Stops the cluster cleanly at the
   end so the result is ready to clone."
  [project-name]
  (let [session-edn (engine/load-session-edn project-name)
        template-cfg (load-template-config session-edn)
        project-commands (:project-commands session-edn)
        {:keys [refresh-steps db-name db-user schema extensions]
         :or {db-user "user" db-name "postgres"}} template-cfg
        data-dir (state/template-pg-data-dir project-name)
        log-path (state/template-log-file project-name)
        bin-dir (pg/find-pg-bin-dir)
        project-dir (resolve-project-dir project-name)]
    (when-not (fs/exists? (str (fs/path data-dir "PG_VERSION")))
      (throw (ex-info "Template not initialized. Run `bb nido:template:pg:init` first."
                      {:project-name project-name})))
    (when-not (seq refresh-steps)
      (throw (ex-info "No :refresh-steps declared in :templates :pg"
                      {:project-name project-name})))
    (ensure-stopped! data-dir)
    (ensure-room-for-refresh! data-dir)
    ;; Snapshot the known-good template before the destructive dropdb!. If any
    ;; step throws (a failed staging fetch, a half-completed restore), the
    ;; snapshot is rolled back over data-dir so the template is never left
    ;; destroyed. Only on a clean run do we discard the snapshot and stamp meta.
    (with-template-rollback data-dir
      (fn []
        (let [port (pick-template-port project-name (:port template-cfg))]
        ;; the start is inside the try: a start that throws still stops what it started and
        ;; gives the port back to the ledger
        (try
          ;; No lock is held here, so the start waits for its admission in place.
          (pg/with-start-admission data-dir #(pg/pg-ctl-start! bin-dir data-dir port log-path))
          (pg/wait-for-tcp! port)
          ;; pg_restore --clean cannot CASCADE; FKs from a previous refresh block
          ;; per-object DROPs. Reset the DB to init-clean state so every refresh
          ;; starts from a known empty target.
          (pg/dropdb! bin-dir port db-user db-name)
          (pg/setup-fresh-database! {:bin-dir bin-dir :pg-port port
                                     :db-user db-user :db-name db-name
                                     :schema schema :extensions extensions
                                     :baseline nil
                                     :project-dir project-dir})
          (let [ctx (template-context project-name project-dir template-cfg port data-dir bin-dir)]
            (doseq [step refresh-steps]
              (commands/run-command! project-commands step ctx)))
          (finally
            (try (pg/pg-ctl-stop! data-dir)
                 (finally (release-template-port! project-name))))))))
    (update-meta! project-name {:last-refresh-at (core/now-iso)})
    (core/log-step (str "Template refreshed for " project-name))))

;; ---------------------------------------------------------------------------
;; status / destroy
;; ---------------------------------------------------------------------------

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  status
  "Print template status for a project."
  [project-name]
  (let [data-dir (state/template-pg-data-dir project-name)
        meta (state/read-template-meta project-name)
        initialized? (fs/exists? (str (fs/path data-dir "PG_VERSION")))
        running? (and initialized? (not (pg/template-stopped? data-dir)))]
    (println "nido template:")
    (println "  project:" project-name)
    (println "  data-dir:" data-dir)
    (println "  initialized?:" initialized?)
    (println "  running?:" running?)
    (when (fs/exists? (state/refresh-snapshot-dir data-dir))
      (println "  unfinished refresh?:" true
               "— sessions refuse to clone it; `bb nido:template:pg:rollback` restores it"))
    (when meta
      (when-let [port (:port meta)] (println "  port:" port))
      (when-let [t (:initialized-at meta)] (println "  initialized-at:" t))
      (when-let [t (:last-refresh-at meta)] (println "  last-refresh-at:" t)))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  stop!
  "Stop the template cluster if running. No-op when not initialized or already
   stopped. Handles a stale postmaster.pid (e.g. left over from an aborted
   refresh) via pg-ctl-stop!'s kill fallback."
  [project-name]
  (let [data-dir (state/template-pg-data-dir project-name)]
    (cond
      (not (fs/exists? (str (fs/path data-dir "PG_VERSION"))))
      (core/log-step (str "Template not initialized for " project-name " — nothing to stop."))

      (pg/template-stopped? data-dir)
      (core/log-step (str "Template already stopped at " data-dir))

      :else
      (do (pg/pg-ctl-stop! data-dir)
          (core/log-step (str "Template stopped at " data-dir))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  destroy!
  "Stop (if running) and delete the template cluster entirely."
  [project-name]
  (let [data-dir (state/template-pg-data-dir project-name)]
    (ensure-stopped! data-dir)
    (when (fs/exists? data-dir)
      (fs/delete-tree data-dir)
      (core/log-step (str "Deleted template PGDATA at " data-dir)))
    (fs/delete-if-exists (state/template-meta-file project-name))))
