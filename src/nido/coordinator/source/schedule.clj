(ns nido.coordinator.source.schedule
  "The :schedule source: nido's clock as an intake source. A trigger's cadence becomes one event
   per instant that comes due, so a scheduled trigger is halted, observed, braked and owned as
   every other trigger is. It knows instants and nothing of what a fire runs: it reads no part of a
   trigger beyond its :source config.

   A cadence is daily at a local time ({:at \"HH:mm\"}), weekly on days at a local time ({:on
   [:mon …] :at \"HH:mm\"}), each read in :zone or the daemon's system zone, or every interval from
   the Unix epoch ({:every \"6h\"}).

   Each poll settles the instants after the persisted cursor and at or before the poll's own time
   under the source's missed-fire policy (:missed): :catch-up, the default, fires the latest of
   them once when the poll is no later than :max-late after it (default 24h) and records every
   other as missed; :skip fires only one the poll observes within one poll interval of it. The
   cursor is the newest instant settled — fired or recorded missed — and moves past a fired
   instant only through `sources/deliver-advancing!`, once deliver! made it durable: a restart
   neither fires an instant twice nor loses one the policy fires. An instance with no cursor yet
   starts it at the time of its first poll and fires nothing.

   An event's identity is its instant as an ISO-8601 UTC string — a function of the cadence alone,
   so every observer of one instant names one event."
  (:require
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst])
  (:import
   (java.time DayOfWeek Instant LocalDate LocalTime ZoneId ZonedDateTime)
   (java.time.temporal ChronoUnit)))

(def ^:private default-poll
  "How often an instance polls when its config names no :poll."
  "1m")

(def ^:private default-max-late
  "How late after the latest passed instant a :catch-up poll may still fire it, when the config
   names no :max-late."
  "24h")

(def ^:private kept-missed
  "How many of the instants recorded missed since the last fire the persisted state keeps."
  20)

(def weekdays
  "The day keywords a weekly cadence's :on names, as java.time reads them."
  {:mon DayOfWeek/MONDAY :tue DayOfWeek/TUESDAY :wed DayOfWeek/WEDNESDAY :thu DayOfWeek/THURSDAY
   :fri DayOfWeek/FRIDAY :sat DayOfWeek/SATURDAY :sun DayOfWeek/SUNDAY})

(defn- zone [{z :zone}]
  (if z (ZoneId/of z) (ZoneId/systemDefault)))

(defn- iso
  "`i` as the identity an instant is named by: ISO-8601 UTC, to the second."
  [^Instant i]
  (str (.truncatedTo i ChronoUnit/SECONDS)))

(defn- daily-instants
  "The instants a daily or weekly cadence names after `after` and at or before `until`: its local
   :at on each day — each :on day only, when it names days — in its zone."
  [{:keys [at on] :as source-config} ^Instant after ^Instant until]
  (let [z     (zone source-config)
        t     (LocalTime/parse at)
        days  (when (seq on) (set (keep weekdays on)))
        first (.toLocalDate (ZonedDateTime/ofInstant after z))
        last  (.toLocalDate (ZonedDateTime/ofInstant until z))]
    (into []
          (comp (take-while #(not (.isAfter ^LocalDate % last)))
                (filter #(or (nil? days) (contains? days (.getDayOfWeek ^LocalDate %))))
                (map #(.toInstant (ZonedDateTime/of ^LocalDate % t z)))
                (filter #(and (.isAfter ^Instant % after) (not (.isAfter ^Instant % until)))))
          (iterate #(.plusDays ^LocalDate % 1) first))))

(defn- interval-instants
  "The instants an interval cadence names after `after` and at or before `until`: every multiple
   of its :every after the Unix epoch."
  [{:keys [every]} ^Instant after ^Instant until]
  (let [d  (long (sources/duration-ms every))
        ;; instants after the epoch only, so `quot` is the floor
        k0 (inc (quot (.toEpochMilli after) d))
        k1 (quot (.toEpochMilli until) d)]
    (mapv #(Instant/ofEpochMilli (* % d)) (range k0 (inc k1)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string] :string] [:vector :string]]}
  instants-between
  "The instants `source-config`'s cadence names after instant `after` and at or before instant
   `until`, oldest first, as ISO-8601 UTC strings. Nil `after` names no lower bound the cadence
   could be enumerated from, so it answers none."
  [source-config after until]
  (if (nil? after)
    []
    (let [a (Instant/parse after)
          u (Instant/parse until)]
      (if (.isAfter a u)
        []
        (mapv iso (if (:every source-config)
                    (interval-instants source-config a u)
                    (daily-instants source-config a u)))))))

(defn ^{:malli/schema [:=> [:cat :map :string] :string]}
  next-instant
  "The first instant `source-config`'s cadence names after instant `after`."
  [source-config after]
  (let [a       (Instant/parse after)
        ;; An interval names one instant in every window of its own length; a weekly cadence, the
        ;; sparsest of the others, one in every eight days.
        horizon (if-let [every (:every source-config)]
                  (.plusMillis a (long (sources/duration-ms every)))
                  (.plus a 8 ChronoUnit/DAYS))]
    (or (first (instants-between source-config after (str horizon)))
        (throw (ex-info "the cadence names no instant" {:source-config source-config
                                                        :after after
                                                        :until (str horizon)})))))

(defn- policy
  "The missed-fire policy `source-config` declares: :catch-up when it declares none."
  [source-config]
  (or (:missed source-config) :catch-up))

(defn- late-ms [instant now]
  (- (.toEpochMilli (Instant/parse now)) (.toEpochMilli (Instant/parse instant))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string] :string]
                       [:map [:fire [:maybe :string]] [:missed [:vector :string]]]]}
  settle
  "What one poll at instant `now` does with the instants that passed since `cursor` — those after it
   and at or before `now` — under `source-config`'s missed-fire policy: {:fire the one instant to
   fire, or nil; :missed every other passed instant, oldest first}. Under :catch-up only the latest
   passed instant fires, and only when `now` is no later than :max-late after it; under :skip a
   passed instant fires only when `now` is no later than one poll interval after it. Every passed
   instant that does not fire is missed."
  [source-config cursor now]
  (let [passed (instants-between source-config cursor now)
        latest (peek passed)
        limit  (case (policy source-config)
                 :skip     (or (sources/duration-ms (:poll source-config)) (sources/duration-ms default-poll))
                 :catch-up (sources/duration-ms (or (:max-late source-config) default-max-late)))
        fire   (when (and latest (<= (late-ms latest now) limit)) latest)]
    {:fire   fire
     :missed (if fire (pop passed) passed)}))

(defn- keep-missed [prior missed]
  (vec (take-last kept-missed (into (vec prior) missed))))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  poll-once!
  "One poll at the clock's now: read the cursor from the state the previous poll persisted under
   the instance's state key, settle the passed instants under the policy, deliver the instant to
   fire — an event identified by that instant, its payload's :id and :instant — and answer the
   state to persist: :cursor, the newest instant settled; :missed, the instants recorded missed
   since the last fire; :last-fired, the last delivered instant; :next, the next instant due; and
   :policy. The cursor moves past a fired instant only through `sources/deliver-advancing!`, once
   deliver! answered other than :failed; one that answered :failed leaves the cursor where it was
   and answers :deliver-failed with the instant, so the next poll settles it again. With no cursor
   yet the cursor starts at now and nothing fires."
  [source-config deliver]
  (let [now    (iso (Instant/parse (clock/now-iso)))
        prior  (or (sst/read-state (sources/state-key source-config)) {})
        cursor (:cursor prior)
        base   {:policy (policy source-config)}]
    (if (nil? cursor)
      (assoc base :cursor now :missed [] :next (next-instant source-config now))
      (let [{:keys [fire missed]} (settle source-config cursor now)
            newest (or fire (peek missed))]
        (cond
          fire
          (let [event  {:kind "scheduled" :id fire :project (name (:project source-config)) :instant fire}
                answer (sources/deliver-advancing!
                        deliver
                        {:type :schedule :source-config source-config :event-id fire :payload event}
                        [[[:cursor] fire] [[:last-fired] fire] [[:missed] []]])]
            (if (= :failed answer)
              (assoc base :deliver-failed fire :next fire)
              (assoc base :next (next-instant source-config fire))))

          newest
          (assoc base :cursor newest :missed (keep-missed (:missed prior) missed)
                 :next (next-instant source-config newest))

          :else
          (assoc base :next (next-instant source-config cursor)))))))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one configured instance on its `deliver` function: a thread of its own runs `poll-once!`
   — as a pass of `sources/poll-pass!` — when it starts and then once for every :poll (default 1m)
   after that start: each pass is due at a whole number of intervals from it, so a pass's own
   length never pushes the next one back, and one due while another still ran follows it at once.
   No interval goes without its poll-once!: the source reads only the clock, so its breaker records
   failed deliveries but holds no pass back, and a delivery a stopped pass left pending that fails
   again is let go and its instant, still after the cursor, settled by the poll itself. `opts` are
   the poller's — :manual? true starts no thread, leaving each pass to :poll-now!; :poll-ms
   overrides the interval.

   Stopped, the instance runs nothing more and delivers nothing more: its deliver! answers :failed
   from then on, so its cursor stays where it was and the instance started after it (intake
   resumed) settles that instant again; a pass cut short that way is no failure of the source and
   counts toward no breaker, and persists none of what it settled. :stop! returns only once a pass
   in flight has ended (bounded by a minute, so a wedged one cannot wedge the host): from its
   return, no poll-once! of this instance is running. The check and the delivery are one step
   under the instance's gate, and :stop! takes that gate: a delivery already under way finishes
   before :stop! returns, and none starts after it."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver opts]
   (let [stopped? (atom false)
         gate     (Object.)
         sleeper  (Object.)
         deliver' (fn [event] (locking gate (if @stopped? :failed (deliver event))))
         polled?  (atom false)
         k        (or (:state-key opts) (sources/adopt-state! source-config))
         handle   (sources/poller source-config
                                  (fn [_prior]
                                    (if @stopped?
                                      {:result :ok :state {}}
                                      (let [_ (reset! polled? true)
                                            s (poll-once! source-config deliver')]
                                        (cond
                                          ;; stopped mid-pass: what it settled is the next instance's to settle
                                          @stopped?                 {:result :ok :state {}}
                                          (not (:deliver-failed s)) {:result :ok :state s}
                                          :else {:result {:error :deliver-failed :instant (:deliver-failed s)}
                                                 :state (dissoc s :deliver-failed)}))))
                                  (merge {:default-poll default-poll} opts {:deliver deliver' :manual? true :state-key k
                                                                     ;; no cooldown: an open breaker skips no pass
                                                                     :cooldown-s Long/MIN_VALUE}))
         poll-now! (fn []
                     (reset! polled? false)
                     (let [st ((:poll-now! handle))]
                       (if (or @polled? @stopped?)
                         st
                         ;; The pending delivery failed again, so the pass never polled. The cursor
                         ;; still sits before its instant: poll-once! settles it from there.
                         (do (sst/write-state! k (dissoc st :pending))
                             ((:poll-now! handle))))))
         every-ms (or (:poll-ms opts) (sources/duration-ms (:poll source-config))
                      (sources/duration-ms default-poll))
         worker   (when-not (:manual? opts)
                    (doto (Thread.
                           ^Runnable
                           (fn []
                             ;; monotonic, so a clock set back or forward moves no pass
                             (let [t0 (System/nanoTime)]
                               (loop [n 1]
                                 (when-not @stopped?
                                   (try (poll-now!)
                                        (catch Throwable t
                                          (binding [*out* *err*]
                                            (println "nido source: schedule pass threw —" (ex-message t)))))
                                   (locking sleeper
                                     (loop []
                                       (let [wait (- (* n every-ms) (quot (- (System/nanoTime) t0) 1000000))]
                                         (when (and (not @stopped?) (pos? wait))
                                           (try (.wait sleeper (long wait))
                                                (catch InterruptedException _ nil))
                                           (recur)))))
                                   (recur (inc n))))))
                           (str "nido-source-schedule-" (sources/state-key source-config)))
                      (.setDaemon true)
                      (.start)))]
     {:poll-now! poll-now!
      :stop!     (fn []
                   (locking gate (reset! stopped? true))
                   (locking sleeper (.notifyAll sleeper))
                   (when (and worker (not= worker (Thread/currentThread)))
                     (.join ^Thread worker 60000)))})))

(def ^:private hh-mm #"^([01]\d|2[0-3]):[0-5]\d$")

(defn- cadence-problem
  "Why `source-config` declares no cadence a :schedule source can fire on, or nil when it declares
   one: daily at :at, weekly on :on days at :at, or every :every interval — exactly one shape."
  [{:keys [at on every zone]}]
  (cond
    (and every (or at on))                    "declares both :every and :at/:on"
    every (when-not (some-> (sources/duration-ms every) pos?) (str ":every " (pr-str every) " is no duration like \"6h\""))
    (nil? at)                                 "declares no :at or :every"
    (not (re-matches hh-mm (str at)))         (str ":at " (pr-str at) " is no HH:mm time")
    (and (some? on) (or (empty? on) (not (every? weekdays on)))) (str ":on " (pr-str on) " names no weekdays")
    (and zone (not (try (ZoneId/of zone) (catch Exception _ nil)))) (str ":zone " (pr-str zone) " is no zone")))

(def config-schema
  "A :schedule source's config: its cadence, its missed-fire policy and how often it polls."
  [:and
   [:map
    [:type     [:= :schedule]]
    [:project  {:optional true} keyword?]
    [:at       {:optional true} string?]
    [:on       {:optional true} [:vector keyword?]]
    [:every    {:optional true} string?]
    [:zone     {:optional true} string?]
    [:missed   {:optional true} [:enum :catch-up :skip]]
    [:max-late {:optional true} string?]
    [:poll     {:optional true} string?]]
   [:fn {:error/message "a :schedule source declares one cadence"} #(nil? (cadence-problem %))]])

(def events
  "What this source delivers: one event per instant that came due."
  [:or [:map [:kind [:= "scheduled"]] [:id :string] [:project :string] [:instant :string]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register!
  "Register this plugin with the source registry, at load time."
  []
  (sources/register-source!
   {:type   :schedule
    :schema config-schema
    :events events
    :start! start-instance!}))

