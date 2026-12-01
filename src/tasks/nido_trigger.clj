(ns tasks.nido-trigger
  "Bb task entry points for firing manual triggers, listing trigger
   configs, and deciding the fires a breaker held back.

   Conventions: kwargs are `:keyword value`. For trigger:fire, the trigger
   name is a positional; payload fields are kwargs minus the reserved
   :project key."
  (:require
   [nido.coordinator.control :as control]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.triggers :as triggers]
   [nido.platform.task-args :as task-args]))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  fire
  "bb nido:trigger:fire :project <p> <trigger-name> :url <v> :ticket-id <v> ..."
  [& args]
  (let [[positionals opts] (task-args/split-args args)
        project-kw         (some-> (:project opts) str keyword)
        t-name             (some-> (first positionals) str keyword)
        payload            (dissoc opts :project)]
    (when-not project-kw (println "Missing :project") (System/exit 2))
    (when-not t-name     (println "Missing trigger name") (System/exit 2))
    (let [ts (triggers/load-for-project project-kw)]
      (when-not (triggers/find-by-name ts t-name)
        (println "No trigger" t-name "for project" project-kw) (System/exit 3))
      (cstate/ensure-dirs!)
      (let [path (queue/enqueue!
                   {:target  {:project project-kw :trigger t-name}
                    :payload payload})]
        (println "queued" path)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-triggers
  "bb nido:trigger:list :project <p>"
  [& args]
  (let [[_ opts]   (task-args/split-args args)
        project-kw (some-> (:project opts) str keyword)]
    (when-not project-kw (println "Missing :project") (System/exit 2))
    (let [ts (triggers/load-for-project project-kw)]
      (if (empty? ts)
        (println "No triggers for project" project-kw)
        (doseq [t ts]
          (println (format "%-30s source=%s skill=%s%s"
                           (name (:name t))
                           (name (-> t :source :type))
                           (name (:skill t))
                           (if (:dry-run? t) " (dry-run)" ""))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  enable
  "bb nido:trigger:enable :project <p> <trigger-name>"
  [& args]
  (let [[positionals opts] (task-args/split-args args)
        project-kw         (some-> (:project opts) str keyword)
        t-name             (some-> (first positionals) str keyword)]
    (when-not project-kw (println "Missing :project") (System/exit 2))
    (when-not t-name     (println "Missing trigger name") (System/exit 2))
    (breakers/enable! project-kw t-name)
    (println "Trigger enabled:" (name project-kw) "/" (name t-name))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  disable
  "bb nido:trigger:disable :project <p> <trigger-name> [:note <str>]"
  [& args]
  (let [[positionals opts] (task-args/split-args args)
        project-kw         (some-> (:project opts) str keyword)
        t-name             (some-> (first positionals) str keyword)
        note               (some-> (:note opts) str)]
    (when-not project-kw (println "Missing :project") (System/exit 2))
    (when-not t-name     (println "Missing trigger name") (System/exit 2))
    (breakers/disable-by-user! project-kw t-name (or note ""))
    (println "Trigger disabled:" (name project-kw) "/" (name t-name)
             (if note (str "(note: " note ")") ""))))

;; ── held fires ───────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  held
  "bb nido:trigger:held — every fire a breaker held back that awaits a person's decision, with its
   project and trigger, the item's ref, its identity, when it was held, its state and whether its
   trigger's breaker is open."
  [& _args]
  (let [rs (control/held-fires)]
    (if (empty? rs)
      (println "No held fires await a decision.")
      (doseq [{:keys [project trigger ref identity held-at state breaker-open?]} rs]
        (println (format "%s/%s  %s  %s  held %s  %s  breaker %s"
                         (name project) (name trigger) (or ref "-") identity held-at
                         (if (= :firing state) "firing (released by the intake host's next pass)" "held")
                         (if breaker-open? "OPEN" "closed")))))))

(defn- decide [decide! verb args]
  (let [[positionals opts] (task-args/split-args args)
        project-kw         (some-> (:project opts) str keyword)
        t-name             (some-> (first positionals) str keyword)
        identity           (some-> (:identity opts) str)]
    (when-not project-kw (println "Missing :project") (System/exit 2))
    (when-not t-name     (println "Missing trigger name") (System/exit 2))
    (when-not identity   (println "Missing :identity") (System/exit 2))
    (let [r (decide! project-kw t-name identity)]
      (if-let [why (:refused r)]
        (do (println (str verb " refused: " why)) (System/exit 1))
        (println (str verb ":") (name project-kw) "/" (name t-name) identity "→" (name (:state r)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  held-fire
  "bb nido:trigger:held:fire :project <p> <trigger-name> :identity <id> — a person's Fire on one
   held fire: the intake host releases it on its next pass. Refused, saying why and exiting 1, on
   a record not :held, while the trigger's breaker is open, or for a trigger no longer configured."
  [& args]
  (decide control/fire-held! "Fire" args))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  held-discard
  "bb nido:trigger:held:discard :project <p> <trigger-name> :identity <id> — a person's Discard on
   one held fire: it is never dispatched. Refused, saying why and exiting 1, on a record not :held."
  [& args]
  (decide control/discard-held! "Discard" args))
