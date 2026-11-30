(ns nido.coordinator.daemon.collector
  "Measure the machine on a schedule and keep what it reads: the loop the intake host runs beside
   its own, which feeds Metrology's store.

   HIDES the cadence of each pass — :fast (host and units) every 15 seconds, :jvm every 60, :pg
   every 5 minutes, :dirs every hour, a downsample after each :fast — and that each kind runs on a
   thread of its own, so a pass that throws or overruns costs only its own sample: a pass due while
   the previous one of its kind still runs is skipped, and no other kind waits on it. Nothing here
   reads the halt flag or the intake tick; a halt stops intake, never measurement."
  (:require
   [babashka.fs :as fs]
   [nido.metrology.sample :as sample]
   [nido.metrology.store :as store]
   [nido.platform.core :as core]))

(def cadence
  "How often each pass kind is due, in ms."
  {:fast 15000 :jvm 60000 :pg 300000 :dirs 3600000})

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

(defn- pass-loop
  "Run `kind` every `every` ms from now while `running` holds."
  [kind every opts running]
  (loop [due (System/currentTimeMillis)]
    (when @running
      (let [wait (- due (System/currentTimeMillis))]
        (when (pos? wait)
          (try (Thread/sleep wait) (catch InterruptedException _ nil))))
      (when @running
        (try
          (let [r (collect! kind (System/currentTimeMillis) opts)]
            (when (:failed r) (warn (name kind) "pass failed —" (:why r))))
          (catch Throwable t (warn (name kind) "pass threw —" (ex-message t))))
        (recur (next-due due every (System/currentTimeMillis)))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  start!
  "Start the collector: one daemon thread per pass kind, each running `collect!` at its cadence
   (`(:cadence opts)` overrides it) from now. A pass still running when its next is due makes that
   one skipped, never queued; a pass that throws or fails is warned of and appends nothing.
   Answers a function that stops every thread."
  [opts]
  (let [running (atom true)
        threads (vec (for [[kind every] (merge cadence (:cadence opts))]
                       (doto (Thread. ^Runnable (fn [] (pass-loop kind every opts running))
                                      (str "nido-collector-" (name kind)))
                         (.setDaemon true)
                         (.start))))]
    (fn stop! []
      (reset! running false)
      (doseq [^Thread t threads] (.interrupt t)))))
