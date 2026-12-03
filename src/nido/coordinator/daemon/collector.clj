(ns nido.coordinator.daemon.collector
  "Measure the machine, and the agent conversations on it, on a schedule and keep what it reads:
   the loop the intake host runs beside its own, which feeds Metrology's store.

   HIDES the cadence of each pass — :fast (host and units) every 15 seconds, :jvm and :agents every
   60, :pg every 5 minutes, :dirs every hour, a downsample after each :fast — that the :agents pass,
   whose logs are the machine's and not a clutch's, runs only in the clutch `store/agents-clutch?`
   names, each pass reading the conversations changed since the one before it (since the newest
   `agent-pass` point the store holds, after a restart) — and that each kind runs on a
   thread of its own, so a pass that throws or overruns costs only its own sample: a pass due while
   the previous one of its kind still runs is skipped, and no other kind waits on it. Nothing here
   reads the halt flag or the intake tick; a halt stops intake, never measurement."
  (:require
   [babashka.fs :as fs]
   [nido.metrology.sample :as sample]
   [nido.metrology.store :as store]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]))

(def cadence
  "How often each pass kind is due, in ms."
  {:fast 15000 :jvm 60000 :pg 300000 :dirs 3600000 :agents 60000})

(defn- store-root
  "Where the store lives under the nido home — ~/.nido/metrology, which `bb nido:metrology:show`
   reads by default too."
  []
  (str (fs/path (core/nido-home) "metrology")))

(defn- warn [& xs] (binding [*out* *err*] (apply println "nido collector:" xs) (flush)))

(defn ^{:malli/schema [:=> [:cat :keyword :int :map] :any]}
  collect!
  "Run one pass of kind `pass` at `now`: sample it and append the pass — its kind, time, coverage
   and points — to the store at `(:root opts)`, downsampling after a :fast one; or, for a pass
   `sample!` answers failed, append nothing. While it reads, the store holds the minute of `now`
   open (`store/holding-open`), so a slow pass's points land before their bucket is aggregated; a
   pass still reading past `store/hold-deadline` appends nothing and is answered failed. Answers
   what `sample!` answered, or that failure. `opts` is handed to `sample!` too (its :db-user-by-home)."
  [pass now opts]
  (let [root (or (:root opts) (store-root))
        r (store/holding-open root now #(sample/sample! pass opts))]
    (when (and (= :fast pass) (not (:failed r))) (store/downsample! root now))
    r))

(defn- next-due
  "The first slot of `every` after `due` that is not already past at `end`: slots a slow pass ran
   through are skipped, never run late."
  [due every end]
  (+ due (* every (inc (quot (max 0 (- end due)) every)))))

(defn- last-agents-pass
  "The time of the newest :agents pass the store at `root` holds — its `agent-pass` point — or nil."
  [root]
  (some-> (store/latest root (System/currentTimeMillis)) (get "agent-pass") :agent/pass (get nil) :t))

(defn- pass-loop
  "Run `kind` every `every` ms from now while `running` holds. An :agents pass is handed, as
   :since-ms, the time of the last one that was kept — `since` — and moves it on to its own."
  [kind every opts running since]
  (loop [due (System/currentTimeMillis)]
    (when @running
      (let [wait (- due (System/currentTimeMillis))]
        (when (pos? wait)
          (try (Thread/sleep wait) (catch InterruptedException _ nil))))
      (when @running
        (try
          (let [r (collect! kind (System/currentTimeMillis)
                            (cond-> opts (= :agents kind) (assoc :since-ms @since)))]
            (when (and (= :agents kind) (not (:failed r))) (reset! since (:at r)))
            (when (:failed r) (warn (name kind) "pass failed —" (:why r))))
          (catch Throwable t (warn (name kind) "pass threw —" (ex-message t))))
        (recur (next-due due every (System/currentTimeMillis)))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  start!
  "Start the collector: one daemon thread per pass kind, each running `collect!` at its cadence
   (`(:cadence opts)` overrides it) from now — the :agents pass only where `store/agents-clutch?`
   says this clutch reads the machine's agent conversations (`(:agents? opts)` overrides it). A
   pass still running when its next is due makes that one skipped, never queued; a pass that
   throws or fails is warned of and appends nothing. Answers a function that stops every thread."
  [opts]
  (let [running (atom true)
        agents? (if (contains? opts :agents?)
                  (:agents? opts)
                  (try (store/agents-clutch? (clutch/clutches) (clutch/current)) (catch Exception _ false)))
        since (atom (when agents?
                      (try (last-agents-pass (or (:root opts) (store-root))) (catch Exception _ nil))))
        kinds (cond-> (merge cadence (:cadence opts)) (not agents?) (dissoc :agents))
        threads (vec (for [[kind every] kinds]
                       (doto (Thread. ^Runnable (fn [] (pass-loop kind every opts running since))
                                      (str "nido-collector-" (name kind)))
                         (.setDaemon true)
                         (.start))))]
    (fn stop! []
      (reset! running false)
      (doseq [^Thread t threads] (.interrupt t)))))
