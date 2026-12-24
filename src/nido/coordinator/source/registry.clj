(ns nido.coordinator.source.registry
  "Plugin registry for event sources, and the push contract they meet.

   A plugin registers {:type :schema :events :start!}; the intake host looks it up by :type and
   calls (start! source-config deliver!) once per distinct source-config, which answers {:stop!}.
   From then on WHEN the instance delivers is its own decision: the host never calls into it to
   make it observe anything. deliver! is `emit-broadcast!`, the one place an event is checked and
   admitted. An adapter whose platform cannot push to the daemon composes `poller`, which owns
   the cadence, the persisted state and the half-open breaker once for every poller."
  (:require
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.state :as sst])
  (:import (java.security MessageDigest)))

(defonce ^:private !registry (atom {}))

(def Instant
  "A time an event carries that its consumers order or settle by: text that reads as an instant. A
   plugin's :events types such a field with it, so deliver! refuses one that does not read and no
   consumer meets it."
  [:and :string
   [:fn {:error/message "should be an instant, such as 2026-01-31T09:00:00Z"}
    (fn [t] (try (some? (java.time.Instant/parse t)) (catch Exception _ false)))]])

(defn ^{:malli/schema [:=> [:cat [:map [:type :keyword] [:schema :any] [:events :any] [:start! :any]
                                     [:clutch-wide? {:optional true} :boolean]]] :any]}
  register-source!
  "Register a source plugin {:type :schema :events :start!}: its config schema; its :events — the
   malli schema of the payloads it delivers, a union tagged by the payload's :kind with one
   variant per change it reports, each with its required fields (its slice of the Event union
   deliver! parses against); and start!, taking a source-config and deliver! and answering
   {:stop!}. A plugin registered :clutch-wide? true is one source for the whole clutch — started
   once, whatever project files the triggers on it — so its configs carry no :project, and
   deliver! admits its events without one. Idempotent (a re-registration replaces the previous entry — useful for REPL
   development). The :events schema is compiled here, so a malformed one is refused at
   registration rather than at the first delivery."
  [{:keys [type schema events start!] :as src}]
  (assert (keyword? type)        "source :type must be a keyword")
  (assert (some? schema)         "source :schema is required")
  (assert (some? events)         "source :events is required")
  (assert (fn? start!)           "source :start! must be a function")
  (swap! !registry assoc type (-> (select-keys src [:schema :events :start! :clutch-wide?])
                                  (assoc :events-valid? (m/validator events))))
  type)

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :map]]}
  lookup [type] (get @!registry type))

(defn- sha1-hex [^String s]
  (let [md (MessageDigest/getInstance "SHA-1")
        bs (.digest md (.getBytes s "UTF-8"))]
    (str/join (map #(format "%02x" %) bs))))

(defn ^{:malli/schema [:=> [:cat :SourceConfig] :string]}
  config-hash
  "Stable 12-hex-char hash of a source-config map, :type stripped before hashing. An event's
   admission key and an instance's `state-key` each add the type beside it."
  [source-config]
  (let [stripped  (dissoc source-config :type)
        canonical (pr-str (into (sorted-map) stripped))]
    (subs (sha1-hex canonical) 0 12)))

(defn ^{:malli/schema [:=> [:cat :SourceConfig] :string]}
  state-key
  "The key one source-instance keeps its state under — cursor, breaker, health: its type and its
   `config-hash`. The type is part of it because `config-hash` leaves it out, and two source
   types configured alike (a project and a poll) are two instances with a state each."
  [source-config]
  (str (name (:type source-config)) "-" (config-hash source-config)))

(defn ^{:malli/schema [:=> [:cat :SourceConfig] :string]}
  adopt-state!
  "The instance's `state-key`, its state first carried over from the untyped key an earlier
   release kept it under when the typed key holds none and the untyped one is this type's — so a
   cursor survives the upgrade. Called once as an instance starts."
  [source-config]
  (let [k      (state-key source-config)
        legacy (config-hash source-config)]
    (when (nil? (sst/read-state k))
      (when-let [old (sst/read-state legacy)]
        (when (= (:type old) (:type source-config))
          (sst/write-state! k old)
          (sst/delete-state! legacy))))
    k))

(defn- event-problem
  "Why `event` is not an event the queue may trust, or nil when it is one: a registered :type, a
   :source-config map carrying its :type and — unless its plugin is clutch-wide — its :project, a non-blank string :event-id, and a
   :payload its plugin's :events union accepts. This is the one parse an event gets: nothing
   after deliver! checks one again."
  [event]
  (let [plugin (when (map? event) (some-> (:type event) (#(when (keyword? %) (lookup %)))))]
    (cond
      (not (map? event))                                    :not-a-map
      (nil? plugin)                                         :unregistered-type
      (not (and (map? (:source-config event))
                (keyword? (get-in event [:source-config :type]))
                (or (:clutch-wide? plugin)
                    (some? (get-in event [:source-config :project]))))) :no-source-config
      (not (and (string? (:event-id event)) (not (str/blank? (:event-id event))))) :no-event-id
      (not (map? (:payload event)))                         :no-payload
      (not ((:events-valid? plugin) (:payload event)))
      {:payload (me/humanize (m/explain (:events plugin) (:payload event)))})))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  admission-key
  "The key the queue admits `event` under: its source type, its source-config's hash and a hash of
   its event id — so each (source-config, event id) is taken once, and instances of different
   configs observing one change each take their own."
  [{:keys [type source-config event-id]}]
  (str "b-" (name type) "-" (config-hash source-config) "-" (subs (sha1-hex event-id) 0 24)))

(defn ^{:malli/schema [:=> [:cat :map] [:enum :delivered :duplicate :rejected :failed]]}
  emit-broadcast!
  "Deliver one event — the function every source adapter is handed, and the only place an event
   is parsed. This is where an adapter's event becomes trusted: it is checked against the event
   shape ({:type :source-config :event-id :payload}) and its payload against the :events union its
   plugin registered (`event-problem`), then admitted once per (source-config, event id). What it
   admits is read by everything after it as parsed. Answers, without throwing:
     :delivered — written durably to the queue;
     :duplicate — its identity was already taken, and nothing was written;
     :rejected  — malformed, and kept in the queue's quarantine for a person to read;
     :failed    — nothing durable was written; the adapter neither acks nor advances past it."
  [event]
  (try
    (if-let [problem (event-problem event)]
      (try (queue/quarantine! event problem) :rejected
           (catch Exception _ :failed))
      (queue/admit! (admission-key event)
                    {:id        (:event-id event)
                     :broadcast (select-keys event [:type :source-config :payload])}))
    (catch Throwable _ :failed)))

;; ── the poller helper ────────────────────────────────────────────────────────
;;
;; A platform with no push that can reach the daemon is polled — by the adapter, never by the
;; host. Every such adapter composes this helper, which owns the three things each used to copy:
;; the cadence (a thread of its own), the state it persists between passes (the adapter's cursor
;; among it) and the half-open breaker.

(def ^:private failure-threshold 3)
(def ^:private default-cooldown-s (* 5 60))
(def ^:private transient-errors #{:network :rate-limit})

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :int]]}
  duration-ms
  "A duration like \"30s\", \"5m\" or \"2h\" in milliseconds, or nil."
  [s]
  (when-let [[_ n u] (re-matches #"(\d+)\s*([smh])" (str s))]
    (* (parse-long n) (case u "s" 1000 "m" 60000 "h" 3600000))))

(defn- seconds-since [iso]
  (when iso
    (try (.toSeconds (java.time.Duration/between (java.time.Instant/parse iso)
                                                 (java.time.Instant/parse (clock/now-iso))))
         (catch Exception _ nil))))

(defn- cooldown-elapsed?
  "Whether a tripped breaker is due its half-open probe — permissive when no opening is recorded,
   so a source never stays dark forever."
  [state cooldown-s]
  (if-let [since (seconds-since (:breaker-opened-at state))]
    (>= since cooldown-s)
    true))

(defn- settle
  "The state a pass leaves, from the `prior` state, what the pass answered and the breaker rules:
   success closes the breaker and clears the counters; a transient error (connectivity, a rate
   limit) never trips it, re-arming the cooldown of one already open; an auth refusal opens it at
   once; any other error opens it at the threshold, or re-arms one already open."
  [prior {:keys [result state]} now]
  (let [base (merge prior state {:last-polled-at now :last-poll-result result})
        err  (when (map? result) (:error result))]
    (cond
      (= :ok result)
      (-> base (assoc :consecutive-failures 0 :network-failures 0) (dissoc :breaker :breaker-opened-at))

      (transient-errors err)
      (cond-> (update base :network-failures (fnil inc 0))
        (= :open (:breaker prior)) (assoc :breaker-opened-at now))

      (= :auth err)
      (-> base (update :consecutive-failures (fnil inc 0)) (assoc :breaker :open :breaker-opened-at now))

      :else
      (let [n (inc (or (:consecutive-failures prior) 0))]
        (cond-> (assoc base :consecutive-failures n)
          (or (= :open (:breaker prior)) (>= n failure-threshold))
          (assoc :breaker :open :breaker-opened-at now))))))

(def ^:private ^:dynamic *pass*
  "The pass running on this thread: {:key the state-key, :state an atom of the state as persisted,
   :advanced an atom of every advance the pass applied, in order}."
  nil)

(defn- apply-advance
  "`state` with each step of `advance` applied: `[path value]` puts value at path, `[path]`
   removes what path names."
  [state advance]
  (reduce (fn [s [path & vs]]
            (cond
              (seq vs)     (assoc-in s path (first vs))
              (next path)  (update-in s (butlast path) dissoc (last path))
              :else        (dissoc s (first path))))
          state advance))

(defn- checkpoint!
  "Persist the running pass's state as `f` changes it — now, not when the pass ends. Outside a
   pass (a test calling a pass directly) there is nothing to persist."
  [f]
  (when-let [{:keys [key state]} *pass*]
    (sst/write-state! key (swap! state f))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  advance!
  "Persist `advance` ([[path value] or [path] …]) into the running pass's state at once — for a
   cursor that must be durable before anything later in the pass can happen. Every path it names
   is the helper's from then on, for the rest of the pass: the state the pass answers cannot move
   it (`poll-pass!`); a later advance! can. It is the pass's once applied, before the write that
   persists it, so a write that throws has still moved what the pass settles."
  [advance]
  (when-let [{:keys [advanced]} *pass*] (swap! advanced conj advance))
  (checkpoint! #(apply-advance % advance)))

(defn ^{:malli/schema [:=> [:cat :any :map :any] [:enum :delivered :duplicate :rejected :failed]]}
  deliver-advancing!
  "Deliver `event` with `deliver` and advance the pass's persisted state by `advance` (as
   `advance!`) once the answer is other than :failed — so the state an adapter compares the next
   observation with is never behind an event the queue holds. The event and its advance are
   persisted as :pending before it is delivered: a stop between the delivery and the advance
   leaves them for the next pass, which delivers the event again before anything else (`poll-pass!`)
   — answered :duplicate when the first delivery was durable — and advances by it. The paths it
   advances are the helper's for the rest of the pass, as `advance!`'s are."
  [deliver event advance]
  (checkpoint! #(assoc % :pending {:event event :advance advance}))
  (let [answer (deliver event)]
    (if (= :failed answer)
      (checkpoint! #(dissoc % :pending))
      (do (when-let [{:keys [advanced]} *pass*] (swap! advanced conj advance))
          (checkpoint! #(-> % (dissoc :pending) (apply-advance advance)))))
    answer))

(defonce ^:private pass-locks
  ;; One lock per state-key, held for a whole pass: a stopped instance's pass still in flight and
  ;; its replacement's never run at once on the state they share.
  (atom {}))

(defn- pass-lock [state-key]
  (get (swap! pass-locks update state-key #(or % (Object.))) state-key))

(defn- poll-pass-locked!
  "`poll-pass!`'s pass, run while it holds the state-key's lock."
  [source-config state-key pass {:keys [cooldown-s deliver stopped?]
                                 :or   {cooldown-s default-cooldown-s stopped? (constantly false)}}]
  (let [prior  (or (sst/read-state state-key) {})
        typed  #(assoc % :type (:type source-config) :source-config source-config)
        ;; an error of a pass its instance's stop cut short says nothing of the platform
        settle #(if (and (:error (:result %2)) (stopped?)) (merge %1 (:state %2)) (settle %1 %2 (clock/now-iso)))]
    (when-not (or (stopped?)
                  (and (= :open (:breaker prior)) (not (cooldown-elapsed? prior cooldown-s))))
      (let [{:keys [event advance] :as pending} (:pending prior)
            answer (when pending (deliver event))]
        (if (= :failed answer)
          (let [next (settle (typed prior) {:result {:error :deliver-failed}})]
            (sst/write-state! state-key next)
            next)
          (let [state    (atom (cond-> prior pending (-> (dissoc :pending) (apply-advance advance))))
                advanced (atom [])]
            (when pending (sst/write-state! state-key @state))
            (let [r    (binding [*pass* {:key state-key :state state :advanced advanced}]
                         (try (pass @state)
                              (catch Throwable t {:result {:error :threw :detail (ex-message t)}})))
                  kept (reduce apply-advance (merge @state (:state r)) @advanced)
                  next (settle (typed kept) (dissoc r :state))]
              (sst/write-state! state-key next)
              next)))))))

(defn ^{:malli/schema [:=> [:cat :map :string :any [:? :map]] :any]}
  poll-pass!
  "One pass of a poller: read the state kept under `state-key`, skip while its breaker is open and
   cooling down, else first settle the :pending a stopped pass left (`deliver-advancing!`): it is
   delivered again through :deliver in `opts` and advanced by once deliver! answers other than
   :failed. While that answer is :failed the :pending is kept and the adapter's pass does not run —
   its state would be compared with a baseline behind an event the queue may hold — and the pass
   is a :deliver-failed error. Otherwise call `pass` with the state and persist what it answers
   through the breaker rules (`settle`). `pass` answers {:result :ok | {:error <kw> …}, :state <map
   to merge>} over the state as the pass persisted it meanwhile (`advance!`,
   `deliver-advancing!`); it advances its cursor only past what deliver! answered other than
   :failed for. Every path the pass advanced through those two is the helper's: the advances are
   applied again, in order, over the merge, so a value the adapter answers under such a path —
   a fallback rebuilt from the state the pass started from among them — never moves it back.
   A pass that throws is an error like any other, and keeps what it persisted before it threw, a
   :pending among it. One pass at a time runs on a state-key, from its read to its write: a pass
   that starts while another holds the key — a replacement instance's, while the stopped one's is
   still in flight — waits for it, and reads what it wrote. Once :stopped? in `opts` answers true
   no pass starts, and an error of the pass under way counts toward no breaker. Answers the state
   written, or nil when skipped."
  [source-config state-key pass & [opts]]
  (locking (pass-lock state-key)
    (poll-pass-locked! source-config state-key pass opts)))

(def ^:private stop-limit-ms
  "How long a stop waits for a pass under way: a wedged one must not wedge the host."
  60000)

(defn ^{:malli/schema [:=> [:cat :map :any [:? [:maybe :int]]] :boolean]}
  await-worker!
  "Wait until `worker`, the thread of a stopped instance of `source-config`, has ended — for at
   most a minute, or `limit-ms`. One still running then is said on stderr. Answers whether it has
   ended; true at once for a worker stopping itself."
  [source-config worker & [limit-ms]]
  (let [^Thread worker worker
        limit (or limit-ms stop-limit-ms)]
    (or (= worker (Thread/currentThread))
        (do (.join worker (long limit))
            (not (.isAlive worker)))
        (do (binding [*out* *err*]
              (println "nido source:" (name (:type source-config)) "pass still running"
                       (str limit "ms") "after its instance was stopped"))
            false))))

(defn ^{:malli/schema [:=> [:cat :map :any [:? :map]] :map]}
  poller
  "An instance handle for a polling adapter: a thread of its own runs `pass` (as `poll-pass!`
   does) at once and then every :poll of `source-config` (`default-poll` when unset, or :poll-ms
   in `opts`), until :stop!. The handle is {:stop! :poll-now!}: the host calls only :stop!; a
   test drives :poll-now!, and passes :manual? true to start no thread. :stop! starts no further
   pass, interrupts the one under way and returns once it has ended, or after a minute (:stop-ms
   in `opts`) with it still running (`await-worker!`): the pass of an instance started in its
   place on the same state-key then waits for it (`poll-pass!`).
   `opts` may carry :state-key (default the instance's `state-key`), :cooldown-s, :default-poll,
   and :deliver — the instance's deliver!, which an adapter that delivers through
   `deliver-advancing!` must pass."
  [source-config pass {:keys [state-key poll-ms default-poll manual? stop-ms] :as opts}]
  (let [k        (or state-key (adopt-state! source-config))
        every-ms (or poll-ms (duration-ms (:poll source-config)) (duration-ms default-poll) 300000)
        stopped? (atom false)
        once     #(poll-pass! source-config k pass (merge {:stopped? (fn [] @stopped?)} opts))
        worker   (when-not manual?
                   (doto (Thread.
                          ^Runnable
                          (fn []
                            (loop []
                              (when-not @stopped?
                                (try (once)
                                     (catch Throwable t
                                       (binding [*out* *err*]
                                         (println "nido source:" (name (:type source-config))
                                                  "pass threw —" (ex-message t)))))
                                (when-not @stopped?
                                  (try (Thread/sleep (long every-ms))
                                       (catch InterruptedException _ nil))
                                  (recur)))))
                          (str "nido-source-" (name (:type source-config)) "-" k))
                     (.setDaemon true)
                     (.start)))]
    {:poll-now! once
     :stop!     (fn []
                  (reset! stopped? true)
                  (when worker
                    (.interrupt ^Thread worker)
                    (await-worker! source-config worker stop-ms)))}))
