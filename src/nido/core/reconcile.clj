(ns nido.core.reconcile
  "What nido knows about things it does not own, and how it asks.

   An observation is a fact with when it was made and how long it holds. Read past that, or read
   from an observation whose observing failed, it is unknown: never absent, never empty, never
   the last value seen.

   The reaper (`reap!`) ends by owner: a Job whose Launcher is gone, and the Enclosure of a Job that
   has ended. It reaches processes only through the Enclosure port and platform-launch, whose
   bounded call is every command it makes.

   A reconciler converges on events and resyncs at most once a `:resync-ms` (default a minute),
   so a fact an event delivers is never polled for. Idle, its thread blocks."
  (:require [nido.core.domain :as d]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch])
  (:import [java.lang ProcessHandle]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

;; ── observations ─────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :int :int] :map]} observed
  "An observation of `value`, made at `at` (epoch ms), holding for `holds-ms`."
  [value at holds-ms]
  {::value value ::at at ::holds-ms holds-ms})

(defn ^{:malli/schema [:=> [:cat :int :any] :map]} failed
  "An observation whose observing failed at `at`, saying `why`. It reads as unknown."
  [at why]
  {::failed why ::at at ::holds-ms 0})

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :int] :any]} fact
  "What observation `o` says at `now`: its value while it holds, else `::unknown`. No observation
   at all is unknown too."
  [o now]
  (if (and o (not (::failed o)) (< now (+ (::at o) (::holds-ms o))))
    (::value o)
    ::unknown))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} unknown?
  "Whether `x`, a `fact`, is unknown."
  [x]
  (= ::unknown x))

;; ── the reaper ───────────────────────────────────────────────────────────────

(def ^:private host-name
  (delay (or (System/getenv "HOSTNAME")
             (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ nil))
             "localhost")))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :boolean]]} launcher-alive?
  "Whether Launcher `l` ({:host :pid :process-started}) still runs: on this host, its pid live and
   started when it recorded; nil for a Launcher on another host, which this host cannot tell."
  [{:keys [host pid process-started]}]
  (when (= host @host-name)
    (boolean
     (when-let [h (.orElse (ProcessHandle/of pid) nil)]
       (and (.isAlive ^ProcessHandle h)
            (let [st (some-> (.. ^ProcessHandle h info startInstant (orElse nil)) .toEpochMilli)]
              (or (nil? st) (zero? (long (or process-started 0)))
                  (< (Math/abs (- (long st) (long process-started))) 2000))))))))

(def ^:private ended-statuses
  "A Job's statuses once it has ended: nothing of it runs and nothing resumes it."
  #{:completed :failed :cancelled})

(defn- launcher-gone
  "The commands ending every Job of `states` whose current Attempt is recorded as bound to a
   Launcher `alive?` answers is gone, whose end the core still awaits: its Attempt failed, keyed as
   its executor would have reported it, so whichever lands first is the one."
  [states alive?]
  (for [[ws st] states
        t (vals (:jobs st))
        :let [{:keys [bound attempt]} (:launch t)]
        :when (and (d/attempt-awaited? t) (d/attempt-recorded? t) (:launcher bound)
                   (false? (alive? (:launcher bound))))]
    {:key (str "outcome/" ws "/" (:id t) "/" attempt) :ws ws
     :command {:command :record-outcome :job (:id t) :attempt attempt :outcome :failed
               :detail {:reason :launcher-gone}}}))

(defn- enclosure-owners
  "{enclosure-id job} for every Enclosure an Attempt's record in `states` names — the Job, its
   Owner, as committed."
  [states]
  (into {}
        (for [[_ st] states
              t (vals (:jobs st))
              id (distinct (concat (keep :enclosure (get-in t [:machine :attempts]))
                                   (some-> (get-in t [:launch :enclosure]) vector)))]
          [id t])))

(defn- owner-ended?
  "Whether Job `t`, an Enclosure's Owner, has ended: terminal, and no end of an Attempt of it still
   awaited."
  [t]
  (and (contains? ended-statuses (:status t)) (not (d/attempt-awaited? t))))

(defn- until-answered
  "Call `f` until `answered?` holds of what it answers, waiting `retry-ms` between calls, while
   `stop?` does not hold; its answer, or nil when stopped first."
  [f answered? retry-ms stop?]
  (loop []
    (let [r (f)]
      (cond (answered? r) r
            (stop?)       nil
            :else         (do (Thread/sleep (long retry-ms)) (recur))))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} reap!
  "One reaper pass over committed state. Options:
     :states    (fn []) -> {stream-key state}, as last committed
     :submit    (fn [envelope]) a command to the writer
     :alive?    (fn [launcher]) -> true, false, or nil where it cannot tell (`launcher-alive?`)
     :live      (fn []) -> the Enclosure port's `live` reading (default, through platform-launch's
                bounded call)
     :end!      (fn [enclosure-id]) -> the port's Ended (default likewise)
     :retry-ms  how long to wait before making again a reading or an end not answered (default 2s)
     :stop?     (fn []) -> whether the reaper is stopping, which alone cuts a pass short
   It ends every Job whose current Attempt is bound to a Launcher that no longer runs, failed, and
   every live Enclosure an Attempt's record names whose Job has ended, through the driver. A
   reading answered Unavailable, or an end not confirmed, is made again within the pass, never read
   as an empty Enclosure or an ended one, and the pass returns only once each has answered. An
   Enclosure no record of this store names is another's — another clutch's on this machine — and
   left alone."
  [{:keys [states submit alive? live end! retry-ms stop?]
    :or {alive? launcher-alive? retry-ms 2000 stop? (constantly false)}}]
  (let [live  (or live #(enclosure/live launch/call!))
        end!  (or end! #(enclosure/end! launch/call! %))
        sts   (states)]
    ;; Each answered before the Enclosures are read: a Job ended here is ended before anything
    ;; that runs after the pass reads it.
    (doseq [p (mapv submit (launcher-gone sts alive?))]
      (when (instance? clojure.lang.IDeref p) (deref p 60000 nil)))
    (when-let [reading (until-answered live #(not (:unavailable %)) retry-ms stop?)]
      ;; Read again, after the reading: what this pass failed has ended, and a Job that started
      ;; while the Enclosures were read is named by its record.
      (let [owners (enclosure-owners (states))]
        (doseq [id (sort (:live reading))
                :let [t (get owners id)]
                :when (and t (owner-ended? t))]
          (until-answered #(end! id) #(true? (:ended %)) retry-ms stop?))))
    nil))

;; ── reconcilers ──────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start a reconciler: `:converge` (fn [events]) is called on its thread with the events that
   arrived since the last call, or with [] on a resync when none did for `:resync-ms`."
  [{:keys [converge resync-ms name] :or {resync-ms 60000 name "nido-reconcile"}}]
  (let [q (LinkedBlockingQueue.)
        t (doto (Thread. ^Runnable
                         (fn []
                           (loop []
                             (let [first-e (.poll q (long (max resync-ms 60000)) TimeUnit/MILLISECONDS)]
                               (when-not (= ::stop first-e)
                                 (let [more (java.util.ArrayList.)]
                                   (.drainTo q more)
                                   (let [evs (cond-> [] first-e (conj first-e) true (into more))
                                         stop? (some #{::stop} evs)]
                                     (try (converge (vec (remove #{::stop} evs)))
                                          (catch Throwable e
                                            (binding [*out* *err*] (println name "-" (.getMessage e)))))
                                     (when-not stop? (recur))))))))
                         name)
            (.setDaemon true) (.start))]
    {:queue q :thread t}))

(defn ^{:malli/schema [:=> [:cat :map :any] :nil]} event!
  "Deliver an event to reconciler `r`."
  [r e]
  (.put ^LinkedBlockingQueue (:queue r) e)
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop reconciler `r` once it has converged on what it holds."
  [r]
  (.put ^LinkedBlockingQueue (:queue r) ::stop)
  (.join ^Thread (:thread r))
  nil)
