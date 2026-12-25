(ns nido.ui.held
  "The newest value of each reading a page shows, held between requests and renewed beside them: a
   request is answered at once from the value held, whatever its age, and one that finds it older
   than the reading's interval starts one renewal in the background.

   HIDES the held values, the one renewal a reading may have running, and the bound on it. A
   renewal that throws, or does not end within the reading's bound, has failed: the value held
   keeps its own time, the failure is told beside it until a renewal succeeds, and the next request
   after the interval tries again. Only a request starts a renewal, so a page nobody has open
   costs nothing.")

(defonce ^:private readings
  ;; {key {:value v :at stamp :asked stamp :failed why :renewing token}} — :at when the renewal that
  ;; read the value began, :asked when the newest renewal did.
  (atom {}))

(defn- stamp
  "Now, on both clocks."
  []
  {:ms (System/currentTimeMillis) :ns (System/nanoTime)})

(defn- age-ms
  "Milliseconds from stamp `then` to `now`, by whichever clock says more: the wall clock may be set
   back, and the monotonic one stands still while the host sleeps."
  [then now]
  (max (- (:ms now) (:ms then)) (quot (- (:ns now) (:ns then)) 1000000)))

(defn- why-of [^Throwable t] (or (ex-message t) (.getName (class t))))

(defn- outcome
  "What `read` of `prior` came to: {:value v}, or {:failed why} where it threw or did not end within
   `bound-ms`. One given up on is let go and not interrupted: an interrupt would leave the process
   it waits for running, while left alone its own deadline ends both. What it answers then is
   dropped."
  [read prior bound-ms]
  (let [work (future (try {:value (read prior)} (catch Throwable t {:failed (why-of t)})))]
    (deref work bound-ms {:failed (str "no answer within " (quot bound-ms 1000) " s")})))

(defn- settle
  "`held` once the renewal `token`, begun at `begun`, came to `result`; as it is when that renewal is
   no longer the one it waits for."
  [held token begun {:keys [failed] :as result}]
  (cond
    (not (identical? token (:renewing held))) held
    failed (-> held (dissoc :renewing) (assoc :failed failed))
    :else  (-> held (dissoc :renewing :failed) (assoc :value (:value result) :at begun))))

(defn- renew!
  "Run the renewal `token` of reading `k` in the background and settle it, whatever becomes of it."
  [k token begun prior {:keys [read bound-ms]}]
  (let [settle! #(swap! readings update k settle token begun %)]
    (try (future (settle! (try (outcome read prior bound-ms)
                               (catch Throwable t {:failed (why-of t)}))))
         (catch Throwable t (settle! {:failed (why-of t)})))
    nil))

(defn ^{:malli/schema [:=> [:cat :any :map] [:tuple :any :Taken]]}
  newest
  "The value held of reading `k` and when it was taken, as [value Taken] — nil before its first —
   started renewing in the background when its newest renewal began `:every-ms` ago or longer and
   none runs. `:read`, handed the value held, answers the new one or throws; it has `:bound-ms`.
   The value is `:old?` once it was taken more than twice `:every-ms` ago. `:began` is when its
   renewal began on this process's monotonic clock (`System/nanoTime`), which orders it against an
   act of this process whatever the wall clock was set to meanwhile."
  [k {:keys [every-ms] :as reading}]
  (let [now   (stamp)
        token (Object.)
        due?  (fn [{:keys [renewing asked]}]
                (and (nil? renewing) (or (nil? asked) (>= (age-ms asked now) every-ms))))
        after (get (swap! readings update k #(if (due? %) (assoc % :renewing token :asked now) %)) k)
        {:keys [value at failed renewing]} after]
    (when (identical? token renewing)
      (renew! k token now value reading))
    [value (cond-> {:at (:ms at)}
             at     (assoc :began (:ns at) :old? (> (age-ms at now) (* 2 every-ms)))
             failed (assoc :failed failed))]))
