(ns nido.core.feed
  "The change feed: what each commit changed, delivered to subscribers in commit order, keyed by
   commit position.

   A message is {:ws :pos :state :awaiting}: a workstream's state at its commit as a reader is
   served it (`nido.core.domain/served`), and the
   asks awaiting the person in it (`nido.core.domain/awaiting-person`). A message replaces what
   its subscriber held for that workstream, so a surface renders committed state and derives
   nothing.

   Each subscriber has a bounded buffer of its own. Publishing never blocks the writer: a
   subscriber whose buffer is full is cut off, and its next take answers {:cut-off true
   :resume-from pos}. It then subscribes again from the last position it rendered, and is sent
   each workstream changed since then, at its latest commit, before anything live.

   The catch-up ends with one {:caught-up true :pos pos}: from there on the subscriber holds
   every workstream as committed, and what follows is live. A reader that renders needs to
   know that, since a workstream the catch-up has not reached yet reads as one the core never
   heard of."
  (:require [nido.core.buffer :as buffer]
            [nido.core.domain :as d]
            [nido.core.store :as store])
  (:import [java.util.concurrent ArrayBlockingQueue TimeUnit]))

(defn ^{:malli/schema [:=> [:cat] :map]} create
  "A feed with no subscribers."
  []
  {:subs (atom #{})})

(defn- message [{:keys [ws pos state]}]
  {:ws ws :pos pos :state (d/served state) :awaiting (vec (d/awaiting-person state))})

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} publish!
  "Offer `changes` [{:ws :pos :state} ...], in commit order, to every subscriber. Never blocks;
   cuts off a subscriber that has no room for them. Called by the writer after a durable commit."
  [feed changes]
  (doseq [{:keys [^ArrayBlockingQueue queue cut?] :as sub} @(:subs feed)]
    (when-not (every? #(.offer queue (message %)) changes)
      (reset! cut? true)
      (swap! (:subs feed) disj sub)))
  nil)

(defn ^{:malli/schema [:=> [:cat :map :map :int :map] :map]} subscribe!
  "Subscribe to `feed` from position `from` (0 for everything). `reader` is a store handle the
   subscription reads its catch-up from: each workstream changed after `from`, at its latest
   commit; one past the last commit is read as 0. Options: :buffer, the messages it may hold before it is cut off (default 1024)."
  [feed reader from {:keys [buffer] :or {buffer 1024}}]
  (let [;; a position past everything the store holds was given by another numbering — a store
        ;; before positions were its log's transactions — and is caught up from the start
        from (if (> from (store/position reader)) 0 from)
        sub {:queue (ArrayBlockingQueue. (int (max 1 buffer))) :cut? (atom false)}]
    ;; Registered before the catch-up is read, so nothing committed in between is missed; a live
    ;; message the catch-up already covered is dropped by `take!`.
    (swap! (:subs feed) conj sub)
    (assoc sub
           :feed feed
           :catch-up (atom (mapv message (store/changed-since reader from)))
           :caught-up? (atom false)
           :sent (atom {})
           :last-pos (atom from))))

(defn- deliver-message [{:keys [sent last-pos]} m]
  (swap! sent assoc (:ws m) (:pos m))
  (reset! last-pos (max @last-pos (:pos m)))
  m)

(defn ^{:malli/schema [:=> [:cat :map :int] [:maybe :map]]} take!
  "The subscription's next message, waiting up to `timeout-ms`; nil when none arrived in time.
   The last of the catch-up is followed by {:caught-up true :pos pos}, once. Once the subscriber
   has been cut off and has taken everything buffered before that, answers
   {:cut-off true :resume-from pos}, pos being the last position it was given."
  [{:keys [^ArrayBlockingQueue queue cut? catch-up caught-up? sent last-pos] :as sub} timeout-ms]
  (cond
    (seq @catch-up)
    (let [m (first @catch-up)] (swap! catch-up subvec 1) (deliver-message sub m))

    (and caught-up? (compare-and-set! caught-up? false true))
    {:caught-up true :pos @last-pos}

    :else
    (loop []
      (if-let [m (if @cut? (.poll queue) (.poll queue timeout-ms TimeUnit/MILLISECONDS))]
        (if (<= (:pos m) (get @sent (:ws m) -1))
          (recur)
          (deliver-message sub m))
        (when @cut? {:cut-off true :resume-from @last-pos})))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} unsubscribe!
  "Stop delivering to `sub`."
  [sub]
  (swap! (:subs (:feed sub)) #(into #{} (remove (fn [s] (identical? (:queue s) (:queue sub)))) %))
  nil)

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map [:? :map]] :map]} session
  "A read session for one api connection: committed state read from `reader`, a store handle, and
   subscriptions to `feed` that catch up through it. Each read is answered from one snapshot of the
   store — the value it last published, taken once — so no read mixes two commits. See
   `nido.core.api` for its shape. Closing the session closes the handle only when `:owned? true` —
   a handle opened for it alone."
  [feed reader & [{:keys [owned?]}]]
  (let [snap #(assoc reader :db (atom @(:db reader)))]
    ;; every state leaves as a reader is served it (`d/served`)
    {:state       #(d/served (store/state (snap) %))
     :states      #(update-vals (store/states (snap) %) d/served)
     :summaries   #(store/summaries (snap) %)
     :stamps      #(store/stamps (snap) %)
     :stamp       #(store/stamp (snap) %)
     :prefix-stamp #(store/prefix-stamp (snap) %)
     :asking      #(update-vals (store/asking (snap) %) d/served)
     :project-states #(update (store/project-states (snap) %1 %2) :states update-vals d/served)
     :entries     #(store/entry-contents (snap) %1 %2)
     :records     #(store/records (snap) %1 %2)
     :prefix-records #(store/prefix-records (snap) %1 %2)
     :workstreams #(store/workstreams (snap))
     :accounting  #(store/accounting (snap) %1 %2 %3)
     :enclosures  #(store/enclosures (snap) %1 %2)
     :queues      #(buffer/queues (store/live-states (snap)) (System/currentTimeMillis))
     :subscribe   (fn [from]
                    ;; the live handle: the catch-up is read once the subscriber is registered,
                    ;; from one deref then, so nothing committed in between is missed
                    (let [sub (subscribe! feed reader from {})]
                      {:next  #(take! sub %)
                       :close #(unsubscribe! sub)}))
     :close       #(when owned? (store/close reader))}))
