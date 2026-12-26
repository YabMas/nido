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
     (if-let [m (sstate/member worktree e)]
       (assoc-in acc [(client/session-key (:project-name e) (:instance-id e)) (str (:session-name e))] m)
       acc))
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
           {:op :left :session k :name n :registered-at (:registered-at (get ms n))}))))

(defonce ^{:private true
           :doc "What this process last saw the core hold, or nil to read it again."}
  last-held
  (atom nil))

(def ^:private reread-ms
  "How long this process goes by what it last read of the core: a verb records its own session's
   coming up there too, which nothing here sees, and one it brought up and stopped between two
   passes leaves only by being read."
  60000)

(defonce ^{:private true :doc "When `last-held` was last read of the core, in epoch ms."} read-at (atom 0))

(defonce ^{:private true
           :doc "Changes the core refused for good, each as {:op :session :name :member}: said once,
                 not sent again by this process, so one bad entry costs nothing each pass."}
  refused
  (atom #{}))

(defonce ^{:private true
           :doc "Changes the core refused because it holds a newer registration, each by how often: one
                 is so for as long as the entry stands where the clock was set back before it was made."}
  newer
  (atom {}))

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
   answer the changes recorded. Reads the core only when this process has not for `reread-ms`, or was
   answered, of a change for the first time, that a newer registration is held there than it knew —
   refused so again, that is said once, and made again only when the core is next read; otherwise compares with what it
   holds there, with every change it recorded applied. A change the core refuses as already so (the same member recorded, a member already gone) counts as recorded;
   one it did not answer is made again on the next pass; one it refused otherwise is said once and
   not made again by this process."
  []
  ;; the boot's casualties are kept whether or not the core answers yet
  (try (hold-casualties! (sstate/read-registry))
       (catch Exception e (binding [*out* *err*] (println "nido session-members: casualties not held —" (ex-message e)))))
  (try (hold-stopped! (sstate/read-registry))
       (catch Exception e (binding [*out* *err*] (println "nido session-members: stopped sessions not held —" (ex-message e)))))
  (if-let [[h read?] (try (let [t (System/currentTimeMillis)]
                            (or (when-let [h (and (< (- t @read-at) reread-ms) @last-held)] [h false])
                                (let [h (reset! last-held (held))] (reset! read-at t) [h true])))
                          ;; the core is away (a release swapping): looked at again on the next pass
                          (catch Exception e (when-not (= :unreachable (:core (ex-data e))) (throw e))))]
    (let [registry (sstate/read-registry)
          todo     (remove #(or (@refused %) (and (not read?) (@newer %))) (changes h (wanted registry)))
          results  (mapv (fn [{:keys [op session name member registered-at] :as c}]
                          (let [[project instance] (project-and-instance session)
                                o (if (= :joined op)
                                    (agent/record-session-member! {:session session :project project
                                                                   :instance-id instance :name name :member member})
                                    (agent/record-session-member-left! {:session session :name name :registered-at registered-at}))]
                            [c (cond
                                 (= :recorded (:answer o))                                 :done
                                 ;; already so: the core holds what this would record
                                 (#{:member-recorded :not-a-member} (:reason o))           :done
                                 (= :unreachable (:answer o))                              :later
                                 (= :newer-registration (:reason o))                       :reread
                                 ;; a core from before members: the next release it runs may take it
                                 (= :not-a-session-command (:reason o))                    :later
                                 :else                                                     (:reason o))]))
                        todo)]
      (doseq [[c why] results :when (not (#{:done :later :reread} why))]
        (swap! refused conj c)
        (binding [*out* *err*]
          (println "nido session-members: the core refused" (name (:op c)) (:name c) "on" (:session c) "—" why)))
      (doseq [[c why] results :when (= :reread why)]
        (when (= 2 (get (swap! newer update c (fnil inc 0)) c))
          (binding [*out* *err*]
            (println "nido session-members: the core refused" (name (:op c)) (:name c) "on" (:session c) "— :newer-registration:"
                     "it holds one registered later than" (str (or (:registered-at c) (:registered-at (:member c))) ",")
                     "as after a clock set back. Asked again each time the core is read; stopping the session and bringing it up ends it"))))
      ;; what is held now: what was, with every change the core holds applied — one still to make
      ;; is in the next pass's difference again
      (reset! last-held (when-not (some (fn [[c why]] (and (= :reread why) (= 1 (@newer c)))) results)
                          (reduce applied h (keep (fn [[c why]] (when (= :done why) c)) results))))
      (into [] (keep (fn [[c why]] (when (= :done why) c))) results))
    []))
