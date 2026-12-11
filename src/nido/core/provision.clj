(ns nido.core.provision
  "Bringing a unit's session up, stopping it and destroying it, as the core records it. A destroy
   is made by the reaper, through `remover`, once nothing of the session's Owner runs.

   The rules record a provisioning attempt; this carries out each one it is handed and reports the
   outcome as a keyed command. The session itself is the session verb's: a bounded call of
   `bb nido:session:provision`, which works through session-lifecycle alone and carries the
   session into no conductor, seat or agent. The verb is idempotent, so an attempt a kill left
   unresolved is simply made again by the daemon that starts next.

   What a unit's session is called: its unit's id, when it has no working directory yet or the
   one it was recorded ready at ends in that id — so a slash-namespaced unit is destroyed under
   the name whose worktree-path that is — else that directory's last segment, so a session the
   cut-over adopted keeps its own name.

   A destroy the verb refuses because the directory is not the session's own to remove is
   recorded :refused, never :failed: the refusal is deterministic, so it is not attempted again.

   Asleep, nothing here runs: it acts only on the commits it is handed, one attempt at a time per
   unit, on a virtual thread each."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]))

(def ^:private default-timeout-ms
  "How long one call of the session verb may take before the attempt is recorded failed. A cold
   bring-up clones a database and boots a JVM."
  (policy/of [:provision :verb-timeout-ms]))

(defn ^{:malli/schema [:=> [:cat :map] :string]} session-name
  "The session attempt `a` ({:unit :cwd}) works on."
  [{:keys [unit cwd]}]
  (if (or (nil? cwd) (= cwd unit) (str/ends-with? cwd (str "/" unit)))
    unit
    (or (some-> cwd io/file .getName not-empty) unit)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :string]]} verb-argv
  "The argv of the session verb for attempt `a` ({:unit :want :project :cwd :profile :ws}). A
   workstream's session is brought up on the workstream's runtime, `:ws` being the core's name
   for it; a UnitOfWork with no workstream comes up on its own."
  [{:keys [bb-bin nido-dir]} {:keys [want project cwd profile ws] :as a}]
  (let [prefix (str project "/")
        ws-id  (when (and (= :up want) (string? ws) (str/starts-with? ws prefix))
                 (not-empty (subs ws (count prefix))))]
    (cond-> [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn") "nido:session:provision"
             ":project" (str project) ":want" (name want) (session-name a)]
      cwd     (into [":path" cwd])
      profile (into [":profile" (name profile)])
      ws-id   (into [":runtime-key" ws-id]))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]} parse-result
  "The verb's result: the last line of its output that reads as an EDN map, or nil."
  [out]
  (some (fn [line] (try (let [x (edn/read-string line)] (when (map? x) x)) (catch Exception _ nil)))
        (reverse (str/split-lines (or out "")))))

(defn- run-verb!
  "Run `argv`, bounded by `timeout-ms`: {:exit :out}, exit nil when it timed out."
  [argv timeout-ms]
  (let [r (launch/call! argv {:timeout-ms timeout-ms :err :out :env (clutch/child-env)})]
    (cond (:timed-out r)   {:exit nil :out ""}
          (:not-started r) (throw (ex-info (str "could not start " (first argv) ": " (:message r)) r))
          :else            (select-keys r [:exit :out]))))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]} outcome-command
  "The keyed command recording attempt `a`'s outcome, from the verb's run `r` ({:exit :out})."
  [{:keys [ws unit attempt want]} {:keys [exit out]}]
  (let [res (parse-result out)
        ok? (and (= 0 exit) (not (:error res)))
        refused? (and (not ok?) (= :destroyed want) (= :not-owned (:refused res)))]
    {:key (str "provision/" ws "/" unit "/" attempt)
     :ws ws
     :command (cond-> {:command :record-provision-outcome :unit unit :attempt attempt
                       :outcome (cond ok? :done refused? :refused :else :failed)}
                (and ok? (= :up want)) (assoc :cwd (:cwd res))
                ;; The dirs the verb says a held Job may still edit, carried as it gave them.
                (and ok? (= :up want) (seq (:writable res))) (assoc :writable (vec (:writable res)))
                ;; The Session it came up on, as the verb names it.
                (and ok? (= :up want) (string? (:session res))) (assoc :session (:session res))
                (not ok?) (assoc :detail (str/trim (str (or (:error res)
                                                            (if exit (str "exit " exit) "timed out"))
                                                        (when-not (:error res)
                                                          (str ": " (last (str/split-lines (str out)))))))))}))

(defn ^{:malli/schema [:=> [:cat :map] fn?]} remover
  "The reaper's removal port over the session verb: (fn [attempt]) that destroys the unit's session
   attempt `{:ws :unit :attempt :want :project :cwd}` names — its worktree, session home and
   database clone, through session-lifecycle's destroy — and answers the keyed command recording
   its outcome. The verb is idempotent: a session already gone is destroyed again as done. Takes
   `start`'s options."
  [{:keys [timeout-ms run-verb] :or {timeout-ms default-timeout-ms run-verb run-verb!} :as opts}]
  (fn [a]
    (let [a (assoc a :want :destroyed)
          r (try (run-verb (verb-argv opts a) timeout-ms)
                 (catch Throwable t {:exit nil :out (str (.getMessage t))}))]
      (outcome-command a r))))

(defn ^{:malli/schema [:=> [:cat :map] fn?]} stopper
  "The reaper's stopping port over the session verb: (fn [attempt]) that brings the unit's session
   attempt `{:ws :unit :project :cwd}` names down — its Session's down committed, its services
   stopped, through session-lifecycle's down — before the reaper removes it, so every Enclosure
   its Session holds is ended first [owner-ends-state-ends]. Answers {:stopped :session}: whether
   the verb did, and the core's name for the Session it names for the unit's session, or nil.
   Takes `start`'s options."
  [{:keys [timeout-ms run-verb] :or {timeout-ms default-timeout-ms run-verb run-verb!} :as opts}]
  (fn [a]
    (let [r   (try (run-verb (verb-argv opts (assoc a :want :stopped)) timeout-ms)
                   (catch Throwable t {:exit nil :out (str (.getMessage t))}))
          res (parse-result (:out r))]
      {:stopped (boolean (and (= 0 (:exit r)) (not (:error res))))
       :session (when (string? (:session res)) (:session res))})))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start the provisioner. Options:
     :submit      (fn [envelope]) a command to the writer
     :nido-dir    the nido checkout whose bb.edn holds the session verb
     :bb-bin      bb's path (default `bb`)
     :timeout-ms  one call's bound (default the policy's [:provision :verb-timeout-ms])
     :run-verb    (fn [argv timeout-ms]) -> {:exit :out}; a test's stand-in for the verb
   Feed it committed changes [{:ws :state} ...] with `changed!`; a start hands it every
   workstream not closed the same way, which is how an attempt a kill left is made again. It
   makes every attempt but a destroy, which the reaper makes through `remover` once nothing of
   the session's Owner runs [owner-ends-state-ends]."
  [{:keys [submit timeout-ms run-verb] :or {timeout-ms default-timeout-ms run-verb run-verb!} :as opts}]
  (let [in-flight (atom #{})
        seen      (atom {})]          ; ws -> the newest position acted on
    {:changed (fn [changes]
                (doseq [{:keys [ws state pos]} changes
                        ;; Never acting on a snapshot older than one it already acted on.
                        :when (not (and pos (some-> (get @seen ws) (> pos))))
                        :let [_ (when pos (swap! seen update ws (fnil max pos) pos))]
                        a (d/attempts-pending state)
                        :let [k [ws (:unit a) (:attempt a)]]
                        :when (and (not= :destroyed (:want a)) (not (contains? @in-flight k)))]
                  (swap! in-flight conj k)
                  (Thread/startVirtualThread
                   (fn []
                     (try
                       (let [r (try (run-verb (verb-argv opts (assoc a :ws ws)) timeout-ms)
                                    (catch Throwable t {:exit nil :out (str (.getMessage t))}))]
                         ;; Waited for, so a commit landing meanwhile still finds it in flight.
                         (deref (submit (outcome-command (assoc a :ws ws) r)) 60000 nil))
                       (finally (swap! in-flight disj k)))))))}))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} changed!
  "Hand the provisioner a commit's changes. Never blocks."
  [provisioner changes]
  ((:changed provisioner) changes)
  nil)
