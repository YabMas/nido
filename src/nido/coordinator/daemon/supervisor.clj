(ns nido.coordinator.daemon.supervisor
  "Which service manager keeps a service alive — launchd on macOS, systemd --user on Linux.
   Its callers ask for an outcome on one of the current clutch's services, by role, and never name
   the manager: nothing outside this namespace and the launchctl and systemd adapters it composes
   names launchctl or systemctl. The unit and label a role is known by are the current clutch's,
   named by platform-clutch's service-name, so a verb run for one clutch acts on its units alone.

   Every verb answers {:ok? :exit :err :manager :did}, :did naming in the manager's own words
   what was run, so a caller can report a failure without knowing which manager it came from."
  (:require
   [clojure.string :as str]
   [nido.coordinator.daemon.launchctl :as lc]
   [nido.coordinator.daemon.systemd :as sd]
   [nido.platform.clutch :as clutch]))

(def ^:private roles
  "The roles a clutch's supervised services play."
  #{:core :read :intake :dashboard})

(defn ^{:malli/schema [:=> [:cat :keyword fn?] :any]}
  with-service
  "Call `f` with every verb here acting on the current clutch's service of role `k` (:core :read :intake
   :dashboard), its unit and label named by platform-clutch."
  [k f]
  (when-not (roles k) (throw (ex-info (str "no such service " k) {:service k})))
  (let [{:keys [label unit]} (clutch/service-name k)]
    (binding [lc/*label* label sd/*unit* unit] (f))))

(defn ^{:malli/schema [:=> [:cat] [:enum :launchd :systemd]]}
  manager
  "The service manager on this host. Wrapped so tests can pick one."
  []
  (if (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac")
    :launchd
    :systemd))

(defn- outcome [did {:keys [exit err]}]
  {:ok? (zero? exit) :exit exit :err (str err) :manager (manager) :did did})

(def ^:private done {:exit 0 :err ""})

(defn ^{:malli/schema [:=> [:cat] :map]}
  status
  "{:manager :installed? :running?}: which manager this host has, whether the daemon's service
   is installed with it, and whether the manager has it loaded and running."
  []
  (case (manager)
    :launchd (let [installed? (lc/installed?)]
               {:manager :launchd :installed? installed?
                :running? (boolean (and installed? (lc/loaded?)))})
    :systemd (let [installed? (sd/installed?)]
               {:manager :systemd :installed? installed?
                :running? (boolean (and installed? (sd/active?)))})))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  definition
  "The service's installed definition as the manager keeps it — its systemd unit file or its
   LaunchAgent plist — or nil when none is installed. What an upgrade reads before installing the
   service anew, so a rollback can give it back as it was."
  []
  (case (manager)
    :launchd (when (lc/installed?) (slurp (lc/plist-path)))
    :systemd (when (sd/installed?) (slurp (sd/unit-path)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  path-env-of
  "The PATH a definition `definition` answered gives its service, or nil when it sets none or
   there is no definition."
  [text]
  (when text
    (case (manager)
      :launchd (lc/plist-path-env text)
      :systemd (sd/path-env-of text))))

(declare uninstall!)

(defn- bootstrap-once-more!
  "A launchd bootstrap, tried a second time when the first fails — after a bootout when the label
   is still loaded, since a bootstrap of a label launchd has not yet let go of fails with error 5.
   A service whose bootstrap failed is not loaded and nothing starts it again, so a refused
   upgrade's rollback that lost this race left the intake host and the dashboard down."
  []
  (let [r (lc/bootstrap!)]
    (if (zero? (:exit r))
      r
      (do (when (lc/loaded?) (lc/bootout!))
          (lc/bootstrap!)))))

(defn- install-rendered!
  "Install the definition `text` — a rendered unit or plist — and start it, replacing one
   already installed."
  [text]
  (case (manager)
    :launchd (do (when (lc/loaded?) (lc/bootout!))
                 (lc/write-plist! text)
                 (outcome "launchctl bootstrap" (bootstrap-once-more!)))
    :systemd (do (sd/write-unit! text)
                 (let [r (sd/daemon-reload!)]
                   (if (zero? (:exit r))
                     (outcome "systemctl --user enable + restart" (sd/enable!))
                     (outcome "systemctl --user daemon-reload" r))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :map]}
  put-definition!
  "Install `text`, a definition `definition` answered, as it was, and start it; given nil — the
   service had none — remove the service, as uninstall! does."
  [text]
  (if (nil? text) (uninstall!) (install-rendered! text)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :map]}
  write-definition!
  "Install `text`, a definition `definition` answered, as it was, without starting it: the service
   is left stopped, to run at its next start, boot or login; given nil — the service had none —
   remove the service, as uninstall! does. What a refused upgrade gives back to a service it does
   not start again."
  [text]
  (if (nil? text)
    (uninstall!)
    (case (manager)
      :launchd (let [r (if (lc/loaded?) (lc/bootout!) done)]
                 (if (zero? (:exit r))
                   (do (lc/write-plist! text) (outcome "launchctl bootout" r))
                   (outcome "launchctl bootout" r)))
      :systemd (do (sd/write-unit! text)
                   (outcome "systemctl --user daemon-reload" (sd/daemon-reload!))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  install!
  "Install the service from `spec` — {:bb-path :nido-dir :log-path :path-env}, and
   optionally :argv (what it runs, by default `bb nido:coordinator:run`) and :description — and
   start it, replacing a service already installed so the new definition takes effect. From then
   on the manager starts it again after it exits and at every boot or login."
  [spec]
  (install-rendered! (case (manager)
                       :launchd (lc/render-plist spec)
                       :systemd (sd/render-unit spec))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  uninstall!
  "Stop the service and remove it. No-op when absent. Answers the manager's failure, and leaves
   the definition in place, when the service could not be stopped: a caller moving what the
   service reads must not read success while it still runs."
  []
  (case (manager)
    :launchd (let [r (if (lc/loaded?) (lc/bootout!) done)]
               (if (zero? (:exit r))
                 (do (lc/remove-plist!) (outcome "launchctl bootout" r))
                 (outcome "launchctl bootout" r)))
    :systemd (if (sd/installed?)
               (let [r (sd/disable!)]
                 (if-not (zero? (:exit r))
                   (outcome "systemctl --user disable --now" r)
                   (do (sd/remove-unit!)
                       (outcome "systemctl --user daemon-reload" (sd/daemon-reload!)))))
               (outcome "nothing installed" done))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  start!
  "Start the installed service without installing it again."
  []
  (case (manager)
    :launchd (outcome "launchctl bootstrap" (lc/bootstrap!))
    :systemd (outcome "systemctl --user start" (sd/start!))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  stop!
  "Stop the service, leaving it installed: it does not come back until started, or at the next
   boot or login."
  []
  (case (manager)
    :launchd (outcome "launchctl bootout" (lc/bootout!))
    :systemd (outcome "systemctl --user stop" (sd/stop!))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  restart!
  "Restart the service now: a fresh daemon in place of the running one, or started when none
   is running."
  []
  (case (manager)
    :launchd (if (lc/loaded?)
               (outcome "launchctl kickstart -k" (lc/kickstart!))
               (outcome "launchctl bootstrap" (lc/bootstrap!)))
    :systemd (outcome "systemctl --user restart" (sd/restart!))))
