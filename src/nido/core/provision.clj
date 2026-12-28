(ns nido.core.provision
  "Bringing a unit's session up, stopping it and destroying it, as the core records it. A destroy
   is made by the reaper, through `remover`, once nothing of the session's Owner runs.

   What a unit's session should be is the log's (`sessions-owed`); the attempts at it are
   control's: which are being made (`:in-flight`, shared with the reaper) and what failed since
   the want last held (kept in control by `:attempt`/`:attempt!`). Each attempt's outcome is
   posted as a keyed command only when it adds something (`settle`): a success, a first failure,
   a changed reason, or the give-up at the policy's cap. A failed stop or destroy is made again
   after the policy's backoff with nothing written meanwhile. The session itself is the session verb's: a bounded call of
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
            [clojure.string :as str]
            [nido.core.answers :as answers]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]))

(def ^:private default-timeout-ms
  "How long one call of the session verb may take before the attempt is recorded failed. A cold
   bring-up clones a database and boots a JVM."
  (policy/of [:provision :verb-timeout-ms]))

(defn ^{:malli/schema [:=> [:cat :map] :string]} session-name
  "The session attempt `a` ({:unit :cwd}) works on."
  [a]
  (answers/session-name a))

(defn ^{:malli/schema [:=> [:cat :map] :string]} unit-session-name
  "The session unit `u` (a unit of the core's state) works on: the name the provisioner ran its
   newest :up under, as the core recorded it — what a start that failed is kept under — or, for a
   unit no :up named one for, the name `session-name` gives its unit and cwd."
  [u]
  (answers/unit-session-name u))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :string]]} verb-argv
  "The argv of the session verb for attempt `a` ({:unit :want :project :cwd :profile :ws}). A
   workstream's session is brought up on the workstream's runtime, `:ws` being the core's name
   for it, and a stop names that runtime too, for a session the registry holds no entry of any more;
   a UnitOfWork with no workstream comes up on its own. A start names the unit it is for
   (`:for-unit`, `:for-ws`), so a start that fails is kept as the unit's, not a person's; a destroy
   names the workstream alone, which work the session leaves uncommitted is kept under."
  [{:keys [bb-bin nido-dir]} {:keys [want project cwd profile ws unit] :as a}]
  (let [prefix (str project "/")
        ws-id  (when (and (#{:up :stopped} want) (string? ws) (str/starts-with? ws prefix))
                 (not-empty (subs ws (count prefix))))]
    (cond-> [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn") "nido:session:provision"
             ":project" (str project) ":want" (name want) (session-name a)]
      cwd     (into [":path" cwd])
      profile (into [":profile" (name profile)])
      (and (= :up want) unit (string? ws)) (into [":for-ws" ws ":for-unit" (str unit)])
      (and (= :destroyed want) (string? ws)) (into [":for-ws" ws])
      ws-id   (into [":runtime-key" ws-id]))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]} parse-result
  "The verb's result: the last line of its output that reads as an EDN map, or nil."
  [out]
  (some (fn [line] (try (let [x (edn/read-string line)] (when (map? x) x)) (catch Exception _ nil)))
        (reverse (str/split-lines (or out "")))))

(defn- run-in-verb-container!
  "Run the session verb `argv` names (`bb --config … nido:session:provision <args>`) in a verb
   container of the clutch's (`nido.platform.runtime/start-session-verb!`), bounded by `timeout-ms`:
   detached from this core, so a core upgrade meanwhile leaves the bring-up to finish — the attempt
   the next core makes waits on the session's lock for it and finds it done. {:exit :out}, exit nil
   when it was not seen to end in time: it is then ended, so none hangs on holding the session's lock
   against every attempt after it. One the runtime did not end is named in the output, and runs on."
  [argv timeout-ms]
  (let [args (vec (drop 4 argv))
        ;; `verb-argv`'s session, which stands after its project and its want, before any option
        a (runtime/start-session-verb! launch/call! {:verb "provision" :session (str (nth args 4 nil))
                                                     :opts {:args args}})]
    (when-not (:started a)
      (throw (ex-info (str "could not start the session verb: " (:refused a)) a)))
    (let [r (runtime/await-verb! a #(runtime/session-verb-state launch/call! %)
                                 {:unreached-ms (min timeout-ms (* 10 60 1000))
                                  :deadline-ms (+ (System/currentTimeMillis) timeout-ms)})]
      (if (some? (:exit r))
        {:exit (:exit r) :out (str (:out r))}
        (let [end (try (runtime/end-verb! launch/call! (:started a))
                       (catch Exception e {:ended false :why (or (ex-message e) (str e))}))]
          {:exit nil :out (str (:out r)
                               (when-not (:ended end)
                                 (str "\nverb " (:started a) " may still run: " (:why end))))})))))

(defn- run-verb!
  "Run `argv`, bounded by `timeout-ms`: {:exit :out}, exit nil when it timed out. In nido's runtime
   it runs in a verb container (`run-in-verb-container!`), never as this core's child."
  [argv timeout-ms]
  (if (and (container/runtime?) (not (container/delegated?)))
    (run-in-verb-container! argv timeout-ms)
    (let [r (launch/call! argv {:timeout-ms timeout-ms :err :out :env (clutch/child-env)})]
      (cond (:timed-out r)   {:exit nil :out ""}
            (:not-started r) (throw (ex-info (str "could not start " (first argv) ": " (:message r)) r))
            :else            (select-keys r [:exit :out])))))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]} outcome-command
  "The keyed command recording attempt `a`'s outcome at its want, from the verb's run `r`
   ({:exit :out})."
  [{:keys [ws unit attempt want] :as a} {:keys [exit out]}]
  (let [res (parse-result out)
        ok? (and (= 0 exit) (not (:error res)))
        refused? (and (not ok?) (= :destroyed want) (contains? #{:not-owned :uncommitted-work} (:refused res)))]
    {:key (str "provision/" ws "/" unit "/" attempt)
     :ws ws
     :command (cond-> {:command :record-provision-outcome :unit unit :attempt attempt :want want
                       :outcome (cond ok? :done refused? :refused :else :failed)}
                ;; The session the verb was run under, whatever came of it: a start that failed
                ;; is kept under this name.
                (= :up want) (assoc :session-name (session-name a))
                (and ok? (= :up want)) (assoc :cwd (:cwd res))
                ;; The dirs the verb says a held Job may still edit, carried as it gave them.
                (and ok? (= :up want) (seq (:writable res))) (assoc :writable (vec (:writable res)))
                ;; The Session it came up on, as the verb names it.
                (and ok? (= :up want) (string? (:session res))) (assoc :session (:session res))
                ;; Why a refused destroy kept the path, as the verb words it for a page to show.
                (and refused? (string? (:why-kept res))) (assoc :why-kept (:why-kept res))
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

(defn- reason-kind
  "Failure reason `r` as compared for a change: its numbers — a pid, a time, a port — set aside,
   so the same failure again reads the same."
  [r]
  (some-> r str (str/replace #"\d+" "#")))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] :keyword :int] [:tuple [:maybe :map] [:maybe :map]]]}
  settle
  "What to post of attempt outcome `cmd` (an `outcome-command`) at want `want`, given control's
   record `prior` of the unit's failed attempts, at `now`: [command-or-nil record-or-nil], the
   record being what control keeps after it. A success is posted and forgets the failures. A
   failed up is always posted, and kept nothing of: the conductor hears it and retries. A failed
   stop or destroy is posted when it is the first at its want or its reason changed, and at the
   policy's cap as a give-up; otherwise nothing is written, and the next attempt waits out the
   policy's backoff."
  [cmd prior want now]
  (let [{:keys [outcome detail]} (:command cmd)]
    (cond
      (not= :failed outcome) [cmd nil]
      (= :up want)           [cmd nil]
      :else (let [same? (= want (:want prior))
                  n (if same? (inc (:n prior)) 1)
                  gave-up? (>= n (policy/of [:provision :max-attempts]))
                  rec {:want want :n n :reason detail
                       :next-at (+ now (policy/backoff-ms (policy/of [:provision :backoff]) n))}]
              [(when (or (not same?) (not= (reason-kind detail) (reason-kind (:reason prior))) gave-up?)
                 (cond-> cmd gave-up? (assoc-in [:command :gave-up?] true)))
               rec]))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} standing
  "Control's record `prior` of a unit's failures as it still stands: nil once it reached the
   policy's cap — the give-up it posted holds the want off until a retry lifts it, after which
   the attempts start over."
  [prior]
  (when-not (and prior (>= (:n prior) (policy/of [:provision :max-attempts]))) prior))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} answered?
  "Whether the writer's answer to a post says it was decided — committed or refused — rather than
   lost: timed out (nil) or failed in the writer."
  [answer]
  (boolean (and (map? answer) (or (contains? answer :events) (contains? answer :refused)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :keyword :int] :boolean]} backing-off?
  "Whether an attempt at `want` waits, at `now`, on control's record `prior` of failures: one at
   the same want whose backoff has not passed."
  [prior want now]
  (boolean (and prior (= want (:want prior)) (not= :up want) (> (:next-at prior) now))))

(defn ^{:malli/schema [:=> [:cat :map :any] :boolean]} claim!
  "Take attempt key `k` into control's in-flight set; false when an attempt under it is being made."
  [{:keys [in-flight]} k]
  (let [[old] (swap-vals! in-flight conj k)]
    (not (contains? old k))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start the provisioner. Options:
     :submit      (fn [envelope]) a command to the writer
     :control     {:in-flight (atom #{[ws unit]}) :attempt (fn [ws unit]) :attempt! (fn [ws unit rec])}:
                  the attempts being made, shared with the reaper, and control's record of failures
     :nido-dir    the nido checkout whose bb.edn holds the session verb
     :bb-bin      bb's path (default `bb`)
     :timeout-ms  one call's bound (default the policy's [:provision :verb-timeout-ms])
     :run-verb    (fn [argv timeout-ms]) -> {:exit :out}; a test's stand-in for the verb
     :now         (fn []) -> epoch ms
   Feed it committed changes [{:ws :state :pos} ...] with `changed!`; a start hands it every
   workstream not closed the same way, which is how an attempt a kill cut short is made again.
   It makes every attempt but a destroy, which the reaper makes through `remover` once nothing of
   the session's Owner runs [owner-ends-state-ends]."
  [{:keys [submit control timeout-ms run-verb now]
    :or {timeout-ms default-timeout-ms run-verb run-verb! now #(System/currentTimeMillis)} :as opts}]
  (let [control (or control {:in-flight (atom #{}) :attempt (constantly nil) :attempt! (fn [_ _ _])})
        {:keys [in-flight attempt attempt!]} control
        latest (atom {})        ; ws -> {:state :pos}, the newest acted on
        timer (java.util.concurrent.Executors/newSingleThreadScheduledExecutor
               (reify java.util.concurrent.ThreadFactory
                 (newThread [_ r] (doto (Thread. ^Runnable r "nido-provision-backoff") (.setDaemon true)))))
        due (atom {})           ; ws -> when its next evaluation is scheduled
        evaluate! (atom nil)
        schedule! (fn [ws at]
                    (let [[old] (swap-vals! due update ws #(if (and % (<= % at)) % at))]
                      (when-not (some-> (get old ws) (<= at))
                        (.schedule timer ^Runnable (fn [] (swap! due #(if (= at (get % ws)) (dissoc % ws) %))
                                                     (@evaluate! ws))
                                   (long (max 0 (- at (now)))) java.util.concurrent.TimeUnit/MILLISECONDS))))]
    (reset! evaluate!
            (fn [ws]
              (try
                (doseq [a (d/sessions-owed (:state (get @latest ws)))
                        :when (not= :destroyed (:want a))
                        :let [k [ws (:unit a)] t (now) prior (standing (attempt ws (:unit a)))]]
                  (cond
                    (backing-off? prior (:want a) t) (schedule! ws (:next-at prior))
                    ;; Another attempt at this unit — this one's, or the reaper's removal — is being
                    ;; made: looked at again once it is likely over, whatever its outcome commits.
                    (not (claim! control k)) (schedule! ws (+ t (policy/of [:provision :in-flight-recheck-ms])))
                    :else
                    (Thread/startVirtualThread
                     (fn []
                       (try
                         ;; read again once claimed: an attempt that ended meanwhile set its backoff
                         (let [prior (standing (attempt ws (:unit a)))]
                           (when-not (backing-off? prior (:want a) (now))
                             (let [a (assoc a :ws ws :attempt (str (:unit a) " " (name (:want a)) " " t))
                                   r (try (run-verb (verb-argv opts a) timeout-ms)
                                          (catch Throwable e {:exit nil :out (str (.getMessage e))}))
                                   [post rec] (settle (outcome-command a r) prior (:want a) (now))
                                   ;; Waited for, so a commit landing meanwhile still finds it in flight.
                                   answer (when post (deref (submit post) 60000 nil))]
                               ;; What failed is kept once what was to be posted of it was decided: a
                               ;; post lost on its way is made again, as a first, by the next attempt.
                               (when (or (nil? post) (answered? answer))
                                 (attempt! ws (:unit a) rec)
                                 (when (and rec (not (:gave-up? (:command post)))) (schedule! ws (:next-at rec)))))))
                         (catch Throwable e
                           (binding [*out* *err*] (println "nido.core.provision:" ws (.getMessage e))))
                         (finally
                           (swap! in-flight disj k)
                           ;; whatever the want became while it ran is looked at soon after
                           (schedule! ws (+ (now) (policy/of [:provision :in-flight-recheck-ms])))))))))
                (catch Throwable e
                  (binding [*out* *err*] (println "nido.core.provision:" ws (.getMessage e)))))))
    {:changed (fn [changes]
                (doseq [{:keys [ws state pos]} changes
                        ;; Never acting on a snapshot older than one it already acted on, decided
                        ;; with the swap so a newer one stored meanwhile is never overwritten.
                        :let [[old new] (swap-vals! latest (fn [m] (if (and pos (some-> (get-in m [ws :pos]) (> pos)))
                                                                     m
                                                                     (assoc m ws {:state state :pos pos}))))]
                        :when (not (identical? old new))]
                  (@evaluate! ws)))
     :stop (fn [] (.shutdownNow timer))}))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} changed!
  "Hand the provisioner a commit's changes. Never blocks."
  [provisioner changes]
  ((:changed provisioner) changes)
  nil)
