(ns nido.core.follower
  "A part of what the core derives, held here as the core has it: the rows of one derived relation
   whose attributes equal a slice's, first the whole, then each change as it is made.

   HIDES the connection and how the rows stay the core's: a digest the core sends that these rows do
   not give, or a message that does not read, has the whole sent again, after a wait that grows to a
   bound while it goes on happening, and the core is told, whose status counts it; where the whole
   itself keeps arriving as other rows than were sent, the last is kept, said to be wrong and changed
   as the core tells, until a digest agrees with it, and no other is asked for; a connection that
   ended, or was cut off for falling behind, is made again, going on from the position held where the
   core still can. Meanwhile the rows stand as last held, and are said not to be current.

   Loads under bb, as the dashboard and the terminal do."
  (:require [nido.core.api :as api]
            [nido.core.policy :as policy]
            [nido.libraries.murmur.client :as murmur]))

(def ^:private retry-ms "How long after a connection that could not be made, or ended, the next is tried." 1000)

(def ^:private nothing {:pos 0 :rows {}})

(defn- hold!
  "Take `m` into what is held, and tell `on-change` where the rows, or how they stand, changed by it."
  [{:keys [state on-change]} m]
  (let [current? #(= :current (:state (:standing %)))
        [was now] (swap-vals! state (fn [s] (let [now (merge s m)]
                                              (cond-> now
                                                (and (current? s) (not (current? now)))
                                                (assoc :at (or (:since (:standing now)) (System/currentTimeMillis)))))))]
    (when (and on-change (not (and (identical? (:rows was) (:rows now)) (= (:standing was) (:standing now)))))
      (try (on-change) (catch Exception _ nil)))))

(defn- wrong!
  "Say that the rows held are wrong for `why`, the core to be told on the next connection, which is
   asked for the whole; answers how often in a row that was."
  [{:keys [state] :as f} why]
  (let [now (System/currentTimeMillis)
        {:keys [n at]} (:wrong @state)
        n (if (and at (< (- now at) (policy/of [:follower :forget-ms]))) (inc n) 1)]
    (hold! f {:life nil :standing {:state :wrong :why why} :wrong {:n n :at now :why why} :untold why})
    n))

(defn- whole-again!
  "Have the whole sent on the next connection, the rows held being wrong for `why`; answers how long to
   wait before it."
  [f why]
  (policy/backoff-ms (policy/of [:follower :whole-again]) (wrong! f why)))

(defn- unequal!
  "Take in what message `m` made of the view where the whole last sent was not, as read, what was sent:
   `ok`, or nil where a digest still does not agree. It is wrong until one does, at or past what the
   core said it was behind, or a whole arrives as sent."
  [{:keys [state] :as f} m ok]
  (when ok
    (hold! f (cond-> ok
               (and (= :digest (:type m)) (<= (or (:until @state) 0) (:pos ok)))
               (assoc :unequal? false :standing {:state :current} :until nil)))))

(defn- receive!
  "Read connection `conn` until it ends; answers how long to wait before the next one."
  [{:keys [state] :as f} conn]
  (let [{:keys [following resumed? error why standing] :as said} (api/next-message conn)
        unanswered! #(do (hold! f {:standing {:state :unanswered}}) retry-ms)]
    (cond
      (nil? said) (unanswered!)
      ;; an engine that serves none counted the rows found wrong all the same, and is not told again;
      ;; where there was none to count them (:unavailable, with no :standing) the next is told
      (nil? following) (do (hold! f {:untold (when (and (= :unavailable error) (nil? standing)) (:untold @state)) :standing (or standing {:state :refused :why (or why (str error))})}) retry-ms)
      :else
      (do
        ;; the rows held are of the life that answers only where it goes on from them; else that life is
        ;; taken with its whole, so a connection that ends before it has the whole asked for again
        (hold! f (cond-> {:life (when resumed? following) :untold nil :until nil :unequal? false} resumed? (assoc :standing {:state :current})))
        (loop []
          (let [{:keys [behind] :as m} (api/next-message conn)]
            (cond
              (nil? m) (unanswered!)
              behind   (do (when (< (:pos @state) (:pos behind))
                             (hold! f (cond-> {:until (:pos behind)}
                                        (not (:unequal? @state)) (assoc :standing {:state :behind :since (:since behind)}))))
                           (recur))
              :else
              (let [{:keys [ok resync malformed view]} (murmur/apply-message (select-keys @state [:pos :rows :digest]) m)
                    why "the rows held were not the core's"]
                (cond
                  (and (:unequal? @state) (not= :snapshot (:type m)) (or ok (= :digest-mismatch resync))) (do (unequal! f m (or ok view)) (recur))
                  ok                     (do (hold! f (cond-> ok (= :snapshot (:type m)) (assoc :life following :wholes 0 :unequal? false)
                                                              (<= (or (:until @state) 0) (:pos ok))
                                                              (assoc :standing {:state :current} :until nil)))
                                             (recur))
                  ;; from here on the core tells it of no change, however soon it is asked again
                  (= :cut-off resync)    (do (hold! f {:standing {:state :unanswered}}) 0)
                  (= :digest-mismatch resync)
                  (let [n (wrong! f why)
                        ;; only a whole answers a :view; rows wrong for another reason are none of these
                        wholes (when view (:wholes (swap! state update :wholes inc)))]
                    (if (and view (<= (policy/of [:follower :whole-tries]) wholes))
                      (do (hold! f (assoc view :unequal? true)) (recur))
                      (policy/backoff-ms (policy/of [:follower :whole-again]) n)))
                  :else                  (whole-again! f malformed))))))))))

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
           :state (atom (assoc nothing :life nil :standing {:state :starting} :at nil :until nil :wrong nil :untold nil :unequal? false
                                         ;; wholes in a row that did not arrive as sent
                                         :wholes 0))
           :conn (atom nil) :stopped? (atom false)}]
    (doto (Thread.
           (fn []
             (loop []
               (let [wait (try (follow-once! f)
                               (catch java.io.IOException _ (hold! f {:standing {:state :unanswered}}) retry-ms)
                               (catch Exception e (whole-again! f (or (ex-message e) (str (class e))))))]
                 (when-not @(:stopped? f)
                   (when (pos? wait) (Thread/sleep (long wait)))
                   (recur))))))
      (.setDaemon true)
      (.setName (str "nido-follow-" (name rel)))
      (.start))
    f))

(defn ^{:malli/schema [:=> [:cat :map] [:map [:pos :int] [:rows :map] [:standing [:map [:state :keyword]]] [:at [:maybe :int]] [:wrong [:maybe :map]]]]} held
  "What the follower `f` holds: the :rows by key as they were at position :pos of the core's log, and how
   they stand, {:state …}:
     :current     the core tells of each change to them
     :starting    nothing was answered yet
     :behind      the core has yet to work into them what was committed :since that time
     :making      it has none, and is making them from its log: :done percent
     :failed      it could not make them, or keep them in memory, for :why, at :at, and tries again
     :unanswered  the core does not answer, or ended the connection and has yet to answer the next
     :wrong       they were found not to be the core's, for :why, and are asked for again, or, where the
                  whole keeps arriving as other rows than were sent, are what arrived last
     :refused     the core serves no such rows, for :why.
   Where they are not current, :at is when they last were, nil where they never were. :wrong says that rows held were found not to be the core's, and the whole was asked for again: how
   often in a row (:n), when last (:at) and :why; nil where none were."
  [f]
  (let [{:keys [standing] :as s} @(:state f)]
    (cond-> (select-keys s [:pos :rows :standing :at :wrong])
      (= :current (:state standing)) (assoc :at nil))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop following. What was held stays."
  [f]
  (reset! (:stopped? f) true)
  (some-> @(:conn f) api/disconnect)
  nil)
