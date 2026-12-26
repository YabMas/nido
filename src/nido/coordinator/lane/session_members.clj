(ns nido.coordinator.lane.session-members
  "Which sessions each runtime carries, kept in the core: the registry's membership — nido's own
   decision of which session, in which worktree, runs on which runtime, under which ports and URL —
   recorded on the runtime's Session stream as its members, so a surface reads it from the core
   and is told when it moves [session-members].

   The registry is written by whatever process starts or stops a session, in the session band,
   which reaches no core. This process, which watches the registry, records it: each pass it reads
   the registry and records on each Session what differs from what it last saw the core hold — a
   member joined, changed or left. An entry registered before this host boot is not a member: a
   reboot stopped it, with no word to the registry; in nido's runtime a session whose container the
   runtime stopped (a daemon restart) is held for its revive the same way. A boot placeholder is not one either, until its
   services listen. Whether a member's ports answer now is never recorded: that is an observation,
   not nido's decision."
  (:require
   [clojure.string :as str]
   [nido.coordinator.agent :as agent]
   [nido.core.client :as client]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.session.casualties :as casualties]
   [nido.session.state :as sstate]))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  wanted
  "The members registry `registry` (worktree → entry) says each Session carries:
   {session-key {session-name member}}, each member nido's record of a session it brought up in
   this host boot and whose services listen — or which runs none."
  [registry]
  (reduce-kv
   (fn [acc worktree e]
     (let [phase (sstate/entry-phase e)
           project (:project-name e)
           instance (:instance-id e)
           name (:session-name e)]
       (if (and (#{:serving :lite} phase) project instance (not (str/blank? (str name)))
                (not (sstate/registered-before-boot? e)))
         (assoc-in acc [(client/session-key project instance) (str name)]
                   (cond-> {:worktree (str worktree) :lite? (= :lite phase)}
                     (:runtime-key e)              (assoc :runtime-key (str (:runtime-key e)))
                     (pos-int? (:app-port e))      (assoc :app-port (:app-port e))
                     (pos-int? (:nrepl-port e))    (assoc :nrepl-port (:nrepl-port e))
                     (:url e)                      (assoc :url (str (:url e)))
                     (:created-at e)               (assoc :registered-at (str (:created-at e)))))
         acc)))
   {} registry))

(defn- held
  "The members the core holds on every Session: {session-key {name member}}, each member without
   the instant it was recorded at."
  []
  (let [r (client/states "session:")]
    (when (:error r) (throw (ex-info (str "the core could not read its Sessions: " (pr-str (:error r))) {:error (:error r)})))
    (into {}
          (keep (fn [[k st]]
                  (when-let [ms (not-empty (:members st))]
                    [k (update-vals ms #(dissoc % :at))])))
          (client/value! r :states))))

(defn- project-and-instance
  "The project and instance id Session key `k` names."
  [k]
  (let [[_ p i] (re-matches #"session:([^/]+)/(.+)" k)] [p i]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :map]]}
  changes
  "What to record to take the core from `held` to `wanted` (both {session-key {name member}}):
   [{:op :joined|:left :session :name :member}]."
  [held wanted]
  (into []
        (concat
         (for [[k ms] wanted, [n m] ms :when (not= m (get-in held [k n]))]
           {:op :joined :session k :name n :member m})
         (for [[k ms] held, [n _] ms :when (not (contains? (get wanted k) n))]
           {:op :left :session k :name n}))))

(defonce ^{:private true
           :doc "What this process last saw the core hold, or nil to read it again."}
  last-held
  (atom nil))

(defonce ^{:private true
           :doc "Changes the core refused for good, each as {:op :session :name :member}: said once,
                 not sent again by this process, so one bad entry costs nothing each pass."}
  refused
  (atom #{}))

(defn- applied
  "Held members `h` with change `c` applied."
  [h {:keys [op session name member]}]
  (if (= :joined op)
    (assoc-in h [session name] member)
    (let [h (update h session dissoc name)] (if (empty? (get h session)) (dissoc h session) h))))

(def ^:private held-as
  "What names a registry entry's session in the casualty record: the sessions of one workstream
   share an instance, and each is held by itself."
  (juxt :instance-id :session-name))

(defonce ^{:private true :doc "The sessions (`held-as`) this process has handed the casualty record."}
  offered
  (atom #{}))

(defn- hold-casualties!
  "Hand the boot's casualty record (`casualties/record!`) every entry of `registry` it has not been
   handed by this process: the sessions that died with the host are kept there before a revive is
   offered — the reconciler retires them as members, and nothing else keeps the account of them."
  [registry]
  (let [fresh (remove #(@offered (held-as %)) (vals registry))]
    (when (seq fresh)
      (let [r (casualties/record! fresh)]
        (when-not (= :failed (:outcome r))
          (swap! offered into (map held-as) fresh))))))

(defn- container-states
  "{name {:running bool :finished-at iso}} of the clutch's session containers `names`, read from
   the runtime this process reaches; {} where it reaches none or does not answer."
  [names]
  (if (empty? names)
    {}
    (let [r (launch/call! (into ["docker" "inspect" "--type" "container" "-f"
                                 "{{.Name}}\t{{.State.Running}}\t{{.State.FinishedAt}}"]
                                names)
                          {:timeout-ms 30000})]
      ;; one name gone makes inspect exit 1 with the others still printed
      (into {}
            (keep (fn [l] (let [[n run fin] (str/split l #"\t")]
                            (when (and n fin) [(str/replace n #"^/" "") {:running (= "true" run) :finished-at fin}]))))
            (str/split-lines (str (:out r)))))))

(defonce ^{:private true :doc "The [boot session] pairs this process has handed the stopped record."}
  offered-stopped
  (atom #{}))

(defn- hold-stopped!
  "In nido's runtime, hand the casualty record every session the runtime stopped with no word to
   nido (`casualties/stopped`): a Docker daemon restart stops every session container and leaves
   the host boot as it was, so no reboot's record would name them (r4-sessions I8)."
  [registry]
  (when (container/runtime?)
    (let [es    (filter :container (vals registry))
          pairs (remove (fn [[b e]] (@offered-stopped [(:id b) (held-as e)]))
                        (casualties/stopped es (container-states (mapv (comp str :container) es))
                                            (System/currentTimeMillis)))]
      (when (seq pairs)
        (let [r (casualties/record-stopped! pairs)]
          (when-not (= :failed (:outcome r))
            (swap! offered-stopped into (map (fn [[b e]] [(:id b) (held-as e)])) pairs)))))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  observe!
  "Record in the core whatever the registry's membership says that the core does not hold, and
   answer the changes recorded. Reads the core only when this process has not seen it; otherwise
   compares with what it holds there, with every change it recorded applied. A change the core
   refuses as already so (the same member recorded, a member already gone) counts as recorded;
   one it did not answer is made again on the next pass; one it refused otherwise is said once and
   not made again by this process."
  []
  ;; the boot's casualties are kept whether or not the core answers yet
  (try (hold-casualties! (sstate/read-registry))
       (catch Exception e (binding [*out* *err*] (println "nido session-members: casualties not held —" (ex-message e)))))
  (try (hold-stopped! (sstate/read-registry))
       (catch Exception e (binding [*out* *err*] (println "nido session-members: stopped sessions not held —" (ex-message e)))))
  (if-let [h (try (or @last-held (reset! last-held (held)))
                  ;; the core is away (a release swapping): looked at again on the next pass
                  (catch Exception e (when-not (= :unreachable (:core (ex-data e))) (throw e))))]
    (let [registry (sstate/read-registry)
          todo     (remove @refused (changes h (wanted registry)))
          results  (mapv (fn [{:keys [op session name member] :as c}]
                          (let [[project instance] (project-and-instance session)
                                o (if (= :joined op)
                                    (agent/record-session-member! {:session session :project project
                                                                   :instance-id instance :name name :member member})
                                    (agent/record-session-member-left! {:session session :name name}))]
                            [c (cond
                                 (= :recorded (:answer o))                                 :done
                                 ;; already so: the core holds what this would record
                                 (#{:member-recorded :not-a-member} (:reason o))           :done
                                 (= :unreachable (:answer o))                              :later
                                 ;; a core from before members: the next release it runs may take it
                                 (= :not-a-session-command (:reason o))                    :later
                                 :else                                                     (:reason o))]))
                        todo)]
      (doseq [[c why] results :when (not (#{:done :later} why))]
        (swap! refused conj c)
        (binding [*out* *err*]
          (println "nido session-members: the core refused" (name (:op c)) (:name c) "on" (:session c) "—" why)))
      ;; what is held now: what was, with every change the core holds applied — one still to make
      ;; is in the next pass's difference again
      (reset! last-held (reduce applied h (keep (fn [[c why]] (when (= :done why) c)) results)))
      (into [] (keep (fn [[c why]] (when (= :done why) c))) results))
    []))
