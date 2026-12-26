(ns nido.core.follower
  "A part of what the core derives, held here as the core has it: the rows of one derived relation
   whose attributes equal a slice's, first the whole, then each change as it is made.

   HIDES the connection and how the rows stay the core's: a digest the core sends that these rows do
   not give, or a message that does not read, has the whole sent again, after a wait that grows to a
   bound while it goes on happening, and the core is told, whose status counts it; a connection that
   ended, or was cut off for falling behind, is made again, going on from the position held where the
   core still can. Meanwhile the rows stand as last held, and are said not to be current.

   Loads under bb, as the dashboard and the terminal do."
  (:require [nido.core.api :as api]
            [nido.core.policy :as policy]
            [nido.libraries.murmur.client :as murmur]))

(def ^:private retry-ms "How long after a connection that could not be made, or ended, the next is tried." 1000)

(def ^:private nothing {:pos 0 :rows {}})

(defn- hold!
  "Take `m` into what is held, and tell `on-change` where the rows, or whether and why not they are
   current, changed by it."
  [{:keys [state on-change]} m]
  (let [[was now] (swap-vals! state merge m)]
    (when (and on-change (not (and (identical? (:rows was) (:rows now))
                                   (= (select-keys was [:current? :why]) (select-keys now [:current? :why])))))
      (try (on-change) (catch Exception _ nil)))))

(defn- whole-again!
  "Have the whole sent on the next connection, the rows held being wrong for `why`; answers how long to
   wait before it."
  [{:keys [state] :as f} why]
  (let [now (System/currentTimeMillis)
        {:keys [n at]} (:wrong @state)
        n (if (and at (< (- now at) (policy/of [:follower :forget-ms]))) (inc n) 1)]
    (hold! f {:life nil :current? false :why why :wrong {:n n :at now :why why} :untold why})
    (policy/backoff-ms (policy/of [:follower :whole-again]) n)))

(defn- receive!
  "Read connection `conn` until it ends; answers how long to wait before the next one."
  [{:keys [state] :as f} conn]
  (let [{:keys [following resumed? error why] :as said} (api/next-message conn)]
    (cond
      (nil? said) retry-ms
      (nil? following) (do (hold! f {:current? false :why (or why (str error))}) retry-ms)
      :else
      (do
        (hold! f (cond-> {:life following :untold nil} resumed? (assoc :current? true :why nil)))
        (loop []
          (if-let [m (api/next-message conn)]
            (let [{:keys [ok resync malformed]} (murmur/apply-message (select-keys @state [:pos :rows :digest]) m)]
              (cond
                ok                     (do (hold! f (assoc ok :current? true :why nil)) (recur))
                (= :cut-off resync)    0
                (= :digest-mismatch resync) (whole-again! f "the rows held were not the core's")
                :else                  (whole-again! f malformed)))
            retry-ms))))))

(defn- follow-once!
  "One connection, from its making to its end; answers how long to wait before the next."
  [{:keys [socket rel where state conn stopped?] :as f}]
  (let [c (api/connect (socket))]
    (reset! conn c)
    (try
      (if @stopped?
        0
        (let [{:keys [life pos untold]} @state]
          (api/follow c rel where (cond life {:life life :pos pos} untold {:wrong untold}))
          (receive! f c)))
      (finally (reset! conn nil) (api/disconnect c)))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} follow!
  "Follow the slice `:where` of the derived relation `:rel` on a thread of its own, answering at once.
   `:socket`, (fn []), names the core's read socket; `:on-change`, (fn []), is called on that thread
   whenever what `held` answers changed but for its position, and must return at once. End it with
   `stop!`."
  [{:keys [socket rel where on-change]}]
  (let [f {:socket socket :rel rel :where where :on-change on-change
           :state (atom (assoc nothing :life nil :current? false :why nil :wrong nil :untold nil))
           :conn (atom nil) :stopped? (atom false)}]
    (doto (Thread.
           (fn []
             (loop []
               (let [wait (try (follow-once! f)
                               (catch java.io.IOException _ retry-ms)
                               (catch Exception e (whole-again! f (or (ex-message e) (str (class e))))))]
                 (when-not @(:stopped? f)
                   (when (pos? wait)
                     (hold! f {:current? false})
                     (Thread/sleep (long wait)))
                   (recur))))))
      (.setDaemon true)
      (.setName (str "nido-follow-" (name rel)))
      (.start))
    f))

(defn ^{:malli/schema [:=> [:cat :map] [:map [:pos :int] [:rows :map] [:current? :boolean] [:why [:maybe :string]] [:wrong [:maybe :map]]]]} held
  "What the follower `f` holds: the :rows by key as they were at position :pos of the core's log, and
   whether they are :current? — the core tells of each change to them — or, where it says so, :why not.
   :wrong says that rows held were found not to be the core's, and the whole was asked for again: how
   often in a row (:n), when last (:at) and :why; nil where none were."
  [f]
  (select-keys @(:state f) [:pos :rows :current? :why :wrong]))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop following. What was held stays."
  [f]
  (reset! (:stopped? f) true)
  (some-> @(:conn f) api/disconnect)
  nil)
