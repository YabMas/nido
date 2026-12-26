(ns nido.coordinator.daemon.collector
  "Measure the machine, and the agent conversations on it, on a schedule and keep what it reads:
   the loop the intake host runs beside its own, which feeds Metrology's store.

   HIDES the cadence of each pass — :fast (host and units) every 15 seconds, :jvm and :agents every
   60, :dirs every hour, a downsample after each :fast — that the :agents pass,
   whose logs are the machine's and not a clutch's, runs only in the clutch `store/agents-clutch?`
   names, each pass reading the conversations changed since the one before it (since the newest
   `agent-pass` point the store holds, after a restart) and those whose read failed, which the store
   keeps beside it — and that each kind runs on a
   thread of its own, so a pass that throws or overruns costs only its own sample: a pass due while
   the previous one of its kind still runs is skipped, and no other kind waits on it. Nothing here
   reads the halt flag or the intake tick; a halt stops intake, never measurement.

   Beside the passes, :census counts, every minute, what runs around the host's admission gate —
   in every clutch of nido's runtime, whose containers each hold a service's own processes, and else
   in the one clutch that reads the machine's agent conversations, whose host's processes are every
   clutch's (`admission/census!`) [bypass-is-closed-unadmitted-reading] — and :operator-days accounts the
   operator chat: every hour, each of the seven UTC
   days before today whose operator row the core does not hold yet is read off the transcripts of
   this clutch's operator directory — the conversations its chats recorded, and no other — and
   committed as that day's row [operator-row] — one keyed
   command a day, so a day read twice keeps one row."
  (:require
   [babashka.fs :as fs]
   [nido.coordinator.record.operator-day :as operator-day]
   [nido.metrology.sample :as sample]
   [nido.metrology.store :as store]
   [nido.platform.admission :as admission]
   [nido.platform.enclosure.container :as container]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]))

(def cadence
  "How often each pass kind is due, in ms."
  {:fast 15000 :jvm 60000 :dirs 3600000 :agents 60000 :operator-days 3600000 :census admission/census-every-ms})

(def ^:private operator-lookback-days
  "How many finished UTC days back an :operator-days pass accounts: a clutch down for longer
   leaves the days before that unaccounted."
  7)

(defn- day-start-ms [^java.time.LocalDate d]
  (.toEpochMilli (.toInstant (.atStartOfDay d java.time.ZoneOffset/UTC))))

(defn ^{:malli/schema [:=> [:cat :int] :any]}
  account-operator-days!
  "Account, as of `now`, each of the `operator-lookback-days` finished UTC days whose operator row
   the core does not hold: what each conversation the operator's chats recorded spent that day in
   this clutch's operator directory. Answers the days committed, or {:failed why} when the core could not say which it
   holds."
  [now]
  (let [held (operator-day/accounted)]
    (if-let [why (:unreadable held)]
      {:failed why}
      (let [[tag c] (clutch/current)
            name    (if (= :clutch tag) (str (:name c)) "legacy")
            dir     (str (fs/path (core/nido-home) "operator"))
            today   (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli now) java.time.ZoneOffset/UTC))
            days    (for [i (range operator-lookback-days 0 -1)] (.minusDays today (long i)))]
        {:accounted
         (vec (for [d days
                    :let [day (str d)]
                    :when (not (contains? (:days held) day))
                    ;; only the conversations the operator's chats recorded: a Job run in the
                    ;; operator directory, finished or not, is counted on its own row alone
                    ;; [tokens-only-from-the-store]
                    :let [convs (select-keys
                                 (sample/dir-conversations (str (fs/path (fs/home) ".claude" "projects")) [dir]
                                                           (day-start-ms d) (day-start-ms (.plusDays d 1)))
                                 (:conversations held))
                          o (operator-day/account! name day convs)]
                    :when (seq (:events o))]
                day))}))))

(defn- store-root
  "Where the store lives under the nido home — ~/.nido/metrology, which `bb nido:metrology:show`
   reads by default too."
  []
  (str (fs/path (core/nido-home) "metrology")))

(defn- warn [& xs] (binding [*out* *err*] (apply println "nido collector:" xs) (flush)))

(defn- kept-record
  "What the store at `root` keeps of what its :agents passes could not read — {:paths :failed} —
   or nil where that is not known: no record, or one that does not read."
  [root]
  (try (store/agents-unread root) (catch Exception _ nil)))

(defn- kept-unread
  "The agent log files whose read had failed as of the newest :agents pass the store at `root`
   holds, or nil where that is not known."
  [root]
  (:paths (kept-record root)))

(defn- keep-unread!
  "Write `paths` as the store at `root`'s unread agent log files, whole or not at all, with
   `failed` — the outright failure the passes are in, or nil once one is kept."
  [root paths failed]
  (store/keep-agents-unread! root {:paths (set paths) :failed failed}))

(defn- keep-failed!
  "Keep in the store at `root` that the :agents pass `r` failed outright: why, since the first
   failure of the run it belongs to, beside every file whose read had failed by then — so a
   reader of the store tells the spend it holds from the spend it never read."
  [root opts r]
  (let [k (kept-record root)]
    (keep-unread! root (into (set (:paths k)) (:unread opts))
                  {:at (or (get-in k [:failed :at]) (:at r)) :why (str (:why r))})))

(defn ^{:malli/schema [:=> [:cat :keyword :int :map] :any]}
  collect!
  "Run one pass of kind `pass` at `now`: sample it and append the pass — its kind, time, coverage
   and points — to the store at `(:root opts)`, downsampling after a :fast one; or, for a pass
   `sample!` answers failed, append nothing. While it reads, the store holds the minute of `now`
   open (`store/holding-open`), so a slow pass's points land before their bucket is aggregated; a
   pass still reading past `store/hold-deadline` appends nothing and is answered failed. Answers
   what `sample!` answered, or that failure. `opts` is handed to `sample!` too (for an :agents pass its
   :since-ms and :unread). An :agents pass's :unread — the log files
   whose read still fails — is kept in the store before the pass is appended, together with
   `(:unread opts)`, and alone once it is: whenever the store holds a pass, it holds every file whose
   read had failed by then, so no restart reads past one. A pass whose :unread cannot be kept is
   answered failed and appends nothing. An :agents pass answered failed, however it failed, is
   kept in the store too — since when the passes have failed and why — until a pass is kept."
  [pass now opts]
  (let [root (or (:root opts) (store-root))
        agents? (= :agents pass)
        r (try (store/holding-open root now
                                   #(let [r (sample/sample! pass opts)]
                                      (if (and agents? (not (:failed r)))
                                        (try (keep-unread! root (into (set (:unread opts)) (:unread r))
                                                           (:failed (kept-record root)))
                                             r
                                             (catch Exception e
                                               {:failed pass :at (:at r)
                                                :why (str "could not keep its unread files: " (ex-message e))}))
                                        r)))
               (catch Throwable e
                 {:failed pass :at now :why (str (.getSimpleName (class e)) ": " (ex-message e))}))]
    (if (:failed r)
      (when agents?
        (try (keep-failed! root opts r) (catch Exception e (warn "agents pass failure not kept —" (ex-message e)))))
      (when agents?
        ;; a pass kept clears the failure; a failure here leaves the union written above: files
        ;; read again, never one skipped
        (try (keep-unread! root (:unread r) nil) (catch Exception e (warn "agents unread not narrowed —" (ex-message e))))))
    (when (and (= :fast pass) (not (:failed r))) (store/downsample! root now))
    r))

(defn- next-due
  "The first slot of `every` after `due` that is not already past at `end`: slots a slow pass ran
   through are skipped, never run late."
  [due every end]
  (+ due (* every (inc (quot (max 0 (- end due)) every)))))

(defn- last-agents-pass
  "The time of the newest :agents pass the store at `root` holds — its `agent-pass` point — or nil.
   Read through the `agent-pass` unit alone: every other unit's rows are passed over unparsed, so
   the lookup costs a scan of the store, never a parse of every point the machine recorded."
  [root]
  (let [now (System/currentTimeMillis)]
    (some-> (store/read-span root now (inc now) {:tier :raw :unit-prefix "agent-pass"})
            :before (get ["agent-pass" :agent/pass nil]) :t)))

(defn- pass-loop
  "Run `kind` every `every` ms from now while `running` holds. An :agents pass is handed, as
   :since-ms, the time of the last one that was kept — `since` — and as :unread the files whose
   read had failed as of it — `unread` — and moves both on to its own."
  [kind every opts running since unread]
  (loop [due (System/currentTimeMillis)]
    (when @running
      (let [wait (- due (System/currentTimeMillis))]
        (when (pos? wait)
          (try (Thread/sleep wait) (catch InterruptedException _ nil))))
      (when @running
        (try
          (let [r (case kind
                    :operator-days (account-operator-days! (System/currentTimeMillis))
                    :census (or (admission/census! (System/currentTimeMillis))
                                {:failed :census :why "the process table could not be read"})
                    (collect! kind (System/currentTimeMillis)
                              (cond-> opts (= :agents kind) (assoc :since-ms @since :unread @unread))))]
            (when (and (= :agents kind) (not (:failed r)))
              (reset! since (:at r))
              (reset! unread (set (:unread r))))
            (when (:failed r) (warn (name kind) "pass failed —" (:why r))))
          (catch Throwable t (warn (name kind) "pass threw —" (ex-message t))))
        (recur (next-due due every (System/currentTimeMillis)))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  start!
  "Start the collector: one daemon thread per pass kind, each running `collect!` at its cadence
   (`(:cadence opts)` overrides it) from now — the :agents pass only where `store/agents-clutch?`
   says this clutch reads the machine's agent conversations (`(:agents? opts)` overrides it), and
   the :census there or in nido's runtime. A
   pass still running when its next is due makes that one skipped, never queued; a pass that
   throws or fails is warned of and appends nothing. Answers a function that stops every thread
   and waits, up to five seconds each, for a pass still running to end — so nothing it writes
   lands after the stop returns."
  [opts]
  (let [running (atom true)
        agents? (if (contains? opts :agents?)
                  (:agents? opts)
                  (try (store/agents-clutch? (clutch/clutches) (clutch/current)) (catch Exception _ false)))
        root (or (:root opts) (store-root))
        since (atom nil)
        unread (atom #{})
        ;; Where the last kept :agents pass left off, read on the :agents thread before its first
        ;; pass, never here: on a store of many units the read takes minutes, and `start!` runs on
        ;; the intake host's own thread, ahead of its first heartbeat. With no record of which files
        ;; had failed their read as of the last pass, every conversation is read whole once, rather
        ;; than one read past.
        resume! (fn []
                  (let [last-pass (try (last-agents-pass root) (catch Exception _ nil))
                        kept (when last-pass (kept-unread root))]
                    (reset! since (when kept last-pass))
                    (reset! unread (or kept #{}))))
        kinds (cond-> (merge cadence (:cadence opts))
                (not agents?) (dissoc :agents)
                (not (or agents? (container/runtime?))) (dissoc :census))
        threads (vec (for [[kind every] kinds]
                       (doto (Thread. ^Runnable (fn []
                                                  (when (= :agents kind) (resume!))
                                                  (pass-loop kind every opts running since unread))
                                      (str "nido-collector-" (name kind)))
                         (.setDaemon true)
                         (.start))))]
    (fn stop! []
      (reset! running false)
      (doseq [^Thread t threads] (.interrupt t))
      (doseq [^Thread t threads] (.join t 5000)))))
