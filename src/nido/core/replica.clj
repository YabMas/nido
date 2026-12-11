(ns nido.core.replica
  "This process's copy of what the core holds: each stream's committed state beside its stamp — the
   position of the commit that last moved it — and, for a reader that asked for them, the content
   of each stream's newest entry of some kinds. One copy per core (`client/core-identity`), whoever in the
   process reads it.

   ONE RULE says when the copy answers without asking the core. A state held at stamp s answers a
   reader unless this process has since written that stream — a command on it answered at a
   position above s (`client/wrote`) — and either
   - the feed is followed (`follow!`) and caught up on its connection, so every commit reaches the
     copy as it lands; or
   - the reader is inside a view (`within`) that has already asked the core for that stream's stamp,
     or for its project's.
   Otherwise the stream's stamp is asked — one small request — and its state read again only when
   the stamp moved. A reader under the append lock asks always (`:fresh? true`).

   A value a reader derives from every stream under a key prefix (`derived`) is held the same way,
   beside the newest stamp under that prefix: asked once in a view, else asked each time, and
   derived again only when it moved.

   Nothing is held for a time and nothing is dropped by hand: a process reads its own writes
   because it wrote them, and everyone else's once the feed or a stamp says they landed. Entries
   are never rewritten, so contents kept by seq never go stale."
  (:require [nido.core.api :as api]
            [nido.core.client :as client]))

;; ── the copy ─────────────────────────────────────────────────────────────────

(defonce ^{:private true
           :doc "{core-identity {:streams {key {:stamp s :state st}} :contents {key {seq content}}
                       :derived {prefix {:stamp s :value v}}}}."}
  copies
  (atom {}))

(declare ^:private view-streams ^:private keep-in-view! ^:private wrote-under?)

(defn- held
  "Stream `k` as the copy holds it: inside a view that froze the copy, as the view holds it."
  [k]
  (if-let [vs (view-streams)]
    (get vs k)
    (get-in @copies [(client/core-identity) :streams k])))

(defn- keep!
  "Hold `st` as stream `k`'s state at `stamp`, unless a newer one is held already — or whatever is
   held, given `:replace? true`: a feed's catch-up, which says what the core holds now even where
   its positions began again."
  ([core k stamp st] (keep! core k stamp st {}))
  ([core k stamp st {:keys [replace?]}]
   (swap! copies update-in [core :streams k]
          (fn [e] (if (and e (not replace?) (> (:stamp e) stamp)) e {:stamp stamp :state st})))
   (keep-in-view! core k stamp st)))

(defn- project-of
  "The project a stream key names: what precedes its first slash, or nil — as the store reads it."
  [^String k]
  (let [i (.indexOf k "/")] (when (pos? i) (subs k 0 i))))

(defn- mine-since?
  "Whether this process wrote stream `k` after held entry `e` was committed."
  [k e]
  (> (client/wrote k) (:stamp e)))

;; ── following the feed ───────────────────────────────────────────────────────

(defonce ^{:private true
           :doc "The feed this process follows: {:core :following? :connected? :current? :pos}.
  :current? once the connection's catch-up is applied whole, for as long as it stands."}
  feed
  (atom {:following? false :connected? false :current? false :pos 0}))

(defn- live?
  "Whether every commit reaches the copy as it lands: the feed of this process's core is followed,
   connected and caught up."
  []
  (let [f @feed] (boolean (and (:current? f) (= (:core f) (client/core-identity))))))

(defonce ^{:private true
           :doc "What `on-commit!` named, by id: each called with the stream key of every commit the
  feed delivers live, and with nil when a catch-up ends — anything may have moved meanwhile."}
  commit-listeners
  (atom {}))

(defn ^{:malli/schema [:=> [:cat :any [:maybe ifn?]] :any]} on-commit!
  "Call `(f k)` with the stream key `k` of every commit the followed feed delivers as it lands,
   `(f [:outside kind])` when outside inputs of `kind` changed (`outside-changed!`), and `(f nil)`
   once each catch-up has been applied — after a reconnect, when anything may have moved.
   Under `id`, replacing what was named under it; nil `f` removes it. Called on the feed's thread,
   after the copy holds the commit: `f` must return at once, and what it throws is dropped."
  [id f]
  (if f (swap! commit-listeners assoc id f) (swap! commit-listeners dissoc id))
  id)

(defn- tell-commit! [k]
  (doseq [f (vals @commit-listeners)] (try (f k) (catch Exception _ nil))))

(defn ^{:malli/schema [:=> [:cat :keyword] :any]} outside-changed!
  "Tell what `on-commit!` named that outside inputs of `kind` may read otherwise now — as
   `[:outside kind]`, beside the stream keys of commits — so a reader that read one learns of it
   without asking. Called by what changes them, in the process that holds them."
  [kind]
  (tell-commit! [:outside kind])
  nil)

(defn ^{:malli/schema [:=> [:cat :map [:set :any]] :boolean]} touches?
  "Whether what `ks` names can have moved what a `traced` call read: each a stream key committed —
   touching a stream it read, the project of one it read whole, or a prefix it derived over — or
   `[:outside kind]` (`outside-changed!`), touching every outside input of that kind it read. A read
   that never answered (`::unread`) is touched by anything. The core's identity nothing here moves:
   `moved?` answers for it."
  [reads ks]
  (let [streams (into #{} (filter string?) ks)
        kinds   (into #{} (keep #(when (vector? %) (second %))) ks)
        ps      (into #{} (keep project-of) streams)]
    (boolean
     (some (fn [[k v]]
             (cond
               (= ::unread v)          (boolean (seq ks))
               (string? k)             (contains? streams k)
               (= :project (first k))  (contains? ps (second k))
               (= :prefix (first k))   (let [^String x (second k)] (some #(.startsWith ^String % x) streams))
               (= :outside (first k))  (contains? kinds (first (second k)))
               :else                   false))
           reads))))

(defn ^{:malli/schema [:=> [:cat :map :map :boolean] :boolean]} receive!
  "Apply feed message `m` to the copy of core `core`, given whether this connection's catch-up is
   over, and call what it owes: once the catch-up ends `:on-caught-up`; after it `:on-message` with
   each live message. Answers whether the connection is caught up after `m`.

   A catch-up is applied whole before anything is called: refreshing a surface per message of a
   few thousand took the follower minutes behind."
  [m {:keys [core on-message on-caught-up]} caught-up?]
  (cond
    (:caught-up m)
    (do (swap! feed assoc :current? true)
        (when on-caught-up (try (on-caught-up) (catch Exception _ nil)))
        (tell-commit! nil)
        true)

    :else
    (do (when (and (string? (:ws m)) (int? (:pos m)))
          (keep! core (:ws m) (:pos m) (:state m) {:replace? (not caught-up?)})
          (swap! feed update :pos max (:pos m)))
        (when (and caught-up? on-message) (try (on-message m) (catch Exception _ nil)))
        (when (and caught-up? (string? (:ws m))) (tell-commit! (:ws m)))
        caught-up?)))

(defn ^{:malli/schema [:=> [:cat [:? :map]] :nil]} follow!
  "Follow the core's feed into the copy on a background thread, from the last position held,
   reconnecting whenever the connection ends or is cut off. Idempotent; nothing for an in-process
   core, which has no feed. Options: `:socket` (fn []) naming the socket to subscribe on (default the
   read socket); `:on-message` and `:on-caught-up` (`receive!`)."
  ([] (follow! {}))
  ([{:keys [socket] :or {socket client/read-socket} :as opts}]
   (when-not (or (client/local?) (:following? (first (swap-vals! feed assoc :following? true))))
     (let [core (client/core-identity)
           opts (assoc opts :core core)]
       (swap! feed assoc :core core)
       (doto (Thread.
              (fn []
                (loop []
                  (try
                    (let [c (api/connect (socket))]
                      (swap! feed assoc :connected? true)
                      (try
                        (api/subscribe c (:pos @feed))
                        (loop [caught-up? false]
                          (when-let [m (api/next-message c)]
                            (when-not (:cut-off m)
                              (recur (receive! m opts caught-up?)))))
                        (finally (api/disconnect c))))
                    (catch Exception _ nil))
                  (swap! feed assoc :connected? false :current? false)
                  (Thread/sleep 1000)
                  (recur))))
         (.setDaemon true)
         (.setName "nido-core-feed")
         (.start))))
   nil))

;; ── views ────────────────────────────────────────────────────────────────────

(def ^:dynamic ^:private *view*
  "Inside `within`, an atom of what this extent has asked the core about: {:keys #{key} :projects
   #{project} :values {prefix derived}}, and — when the feed was live as it began — :core and
   :streams, the copy as it stood then. Nil outside one."
  nil)

(defn- view-streams
  "The streams a view froze, or nil outside a view that froze none."
  []
  (when-let [v *view*]
    (let [{:keys [core streams]} @v]
      (when (and streams (= core (client/core-identity))) streams))))

(defn- keep-in-view!
  "What this extent read past the moment its view froze — a stream it wrote, or one the copy did not
   hold — answers again for the rest of the view, as everything else does."
  [core k stamp st]
  (when-let [v *view*]
    (when (and (:streams @v) (= core (:core @v)))
      (swap! v #(-> %
                    (update-in [:streams k] (fn [e] (if (and e (> (:stamp e) stamp)) e {:stamp stamp :state st})))
                    (update :past (fnil conj #{}) k))))))

(defn- one-moment?
  "Whether project `p`'s streams, as this extent reads them, are one moment: outside a frozen view
   always; inside one, unless it read a stream of `p` past the moment it froze or this process
   wrote one of them after it — then no one stamp says what they are."
  [p]
  (if-let [v (and (view-streams) *view*)]
    (let [{:keys [past streams]} @v
          frozen-newest (some->> streams (keep (fn [[k e]] (when (and (= p (project-of k)) (not (contains? past k))) (:stamp e)))) seq (reduce max))]
      (not (or (some #(= p (project-of %)) past)
               (wrote-under? (str p "/") frozen-newest))))
    true))

(defn ^{:malli/schema [:=> [:cat fn?] :any]} within
  "Call `(f)` inside a view: one moment of the core for its whole extent — however deep, on any
   thread conveying the binding. Where the feed is live as it begins, the view freezes the copy as
   it stands, and every stream answers as it stood then while commits the feed delivers meanwhile
   wait for the next view: what a render or a refresh reads is one moment, never a commit seen by
   half of it. Otherwise a stream (or a project) whose stamp was asked in its extent answers from
   the copy for the rest of it. Either way a stream this process writes meanwhile is read again —
   its own writes stand over the moment. Nested, the enclosing view goes on."
  [f]
  (if *view*
    (f)
    (let [core (client/core-identity)]
      (binding [*view* (atom (cond-> {:keys #{} :projects #{} :values {}}
                               (live?) (assoc :core core
                                              :streams (get-in @copies [core :streams] {}))))]
        (f)))))

(defn- frozen?
  "Whether reads answer from a copy without asking: the view froze one, or — outside a view — the
   feed is live."
  []
  (if *view* (some? (view-streams)) (live?)))

(defn- asked? [k]
  (when-let [v *view*]
    (let [{:keys [keys projects]} @v]
      (boolean (or (contains? keys k) (contains? projects (project-of k)))))))

(defn- asked! [kind x] (when-let [v *view*] (swap! v update kind conj x)))

;; ── reads ────────────────────────────────────────────────────────────────────

(def ^:dynamic ^:private *trace*
  "Atom of what a `traced` call has read — {key stamp} for each stream through the copy, a
   project's key under [:project p], a prefix's under [:prefix p], and what it read outside the
   core under [:outside k] as the value read (`observed`) — or nil outside one. A trace is plain
   data, so it is kept wherever what it stamps is."
  nil)

(defn- traced!
  "Note in the trace that `k` was read at `stamp`. The FIRST read of a key stands: a later read of
   it in the same call may see a commit the earlier one did not, and a trace that took the later
   stamp would say the whole value was derived from it. `::unread` — a read asked and not yet
   answered — is replaced by its answer, and stands when none comes (a read that threw), which
   `moved?` reads as moved."
  [k stamp]
  (when-let [t *trace*]
    (swap! t (fn [m] (if (or (not (contains? m k)) (= ::unread (get m k))) (assoc m k stamp) m)))))

(defonce ^{:private true
           :doc "Each outside input's reader, by its kind (`outside!`)."}
  outside-readers
  (atom {}))

(defn- read-outside
  "`(read)`, the outside input `k`: inside a view, read once and answered as first read for the
   rest of it, as its streams are."
  [k read]
  (if-let [v *view*]
    (let [held (get-in @v [:outside k] ::none)]
      (if (= ::none held)
        (let [x (read)] (swap! v assoc-in [:outside k] x) x)
        held))
    (read)))

(defn ^{:malli/schema [:=> [:cat :keyword fn?] :keyword]} outside!
  "Name `read` as the reader of the outside inputs of `kind`: `(observed [kind & args])` is
   `(apply read args)`. Registered where its namespace loads, so any process holding a trace that
   names it can read it again."
  [kind read]
  (swap! outside-readers assoc kind read)
  kind)

(defn ^{:malli/schema [:=> [:cat [:vector :any]] :any]} observed
  "An input from outside the core — a file, the project registry — `[kind & args]`, read by the
   reader `outside!` named for its kind, for a `traced` call: the trace keeps the value, and
   `moved?` reads it again and compares. Throws on a kind no reader was named for."
  [[kind & args :as k]]
  (let [read (or (get @outside-readers kind)
                 (throw (ex-info "no reader is named for this outside input" {:kind kind})))
        _    (traced! [:outside k] ::unread)
        v    (read-outside k #(apply read args))]
    (traced! [:outside k] v)
    v))

(defn ^{:malli/schema [:=> [:cat [:vector :any] :any] :any]} saw!
  "Note in the trace that a `traced` call was handed `v` as the outside input `[kind & args]`,
   rather than reading it there: `moved?` reads it again by its kind's reader and compares. For a
   value a caller read once for many calls. Answers `v`; throws on a kind no reader was named for."
  [[kind :as k] v]
  (when-not (get @outside-readers kind)
    (throw (ex-info "no reader is named for this outside input" {:kind kind})))
  (traced! [:outside k] v)
  v)

(defn ^{:malli/schema [:=> [:cat :any fn?] :any]} once
  "`(f)`, read once per view under `k` and answered as first read for the rest of it; outside a
   view, read each time. Traces nothing: for an outside input many readers share, such as a
   project's page facts, read by each one's reader."
  [k f]
  (read-outside [::once k] f))

(defn ^{:malli/schema [:=> [:cat fn?] [:tuple :any :map]]} traced
  "[(f) reads]: what `f` answered, and what it read through the copy to answer it — every stream's
   key with the stamp it was read at (nil for one the core holds none of), every project read
   whole as [:project p] and every derived prefix as [:prefix p], with theirs, each as first read;
   [:core] names the core it read. A value computed from what the copy holds is the same while none
   of those stamps moves. Nested, the inner call reads into its own and the outer one too, which
   keeps what it read first."
  [f]
  (let [outer *trace*
        t     (atom {[:core] (client/core-identity)})
        v     (try (binding [*trace* t] (f))
                   ;; what was read before f threw is still read: the outer trace keeps it
                   (finally (when outer (swap! outer #(merge-with (fn [mine _] mine) % @t)))))]
    [v @t]))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] [:maybe :map]]} state
  "Stream `k`'s committed state as the core holds it, or nil when it holds no such stream — from the
   copy by the rule (see the namespace doc), else asked: its stamp, then its state only when that
   moved. `{:fresh? true}` asks whatever the copy holds. Throws when the core does not answer."
  ([k] (state k {}))
  ([k {:keys [fresh?]}]
   (let [e (held k)]
     (if (and e (not fresh?) (not (mine-since? k e)) (or (frozen?) (asked? k)))
       (do (traced! k (:stamp e)) (:state e))
       (let [core  (client/core-identity)
             _     (traced! k ::unread)
             stamp (client/value! (client/stamp k) :stamp)]
         (asked! :keys k)
         ;; the stamp stands in the trace only once the value it stamps is in hand
         (let [v (cond
                   (nil? stamp)                     nil
                   (and e (= stamp (:stamp e)))     (:state e)
                   :else
                   ;; read after its stamp, so at least as new as it: kept under the stamp, and read
                   ;; again once the stamp moves past it
                   (let [st (client/value! (client/state k) :state)]
                     (keep! core k stamp st)
                     st))]
           (traced! k stamp)
           v))))))

(def ^:private refetch-whole-at
  "More streams of a project to read than this and one bulk request beats one request each."
  100)

(defn- newest-row [st kinds]
  (when (seq kinds) (last (filter #(kinds (:kind %)) (:ledger st)))))

(defn- streams-of [core p]
  (into {} (filter #(= p (project-of (key %))))
        (or (view-streams) (get-in @copies [core :streams]))))

(defn- keep-contents!
  "Hold `got` ({key {seq content}}) as each stream's newest contents read."
  [core got]
  (swap! copies update-in [core :contents] merge got))

(defn- sync!
  "Bring the copy of project `p`'s streams to the core's stamps — one stamps request, then only the
   streams whose stamp moved (one bulk read past `refetch-whole-at`) — and forget the streams it no
   longer holds."
  [core p kinds]
  (let [r      (client/stamps p)
        _      (when (contains? r :error)
                 (throw (ex-info (str "the core could not read " p "'s stamps: " (pr-str (:error r)))
                                 {:core :error :error (:error r)})))
        stamps (client/value! r :stamps)
        have   (streams-of core p)
        stale  (into [] (remove #(= (get stamps %) (:stamp (get have %)))) (keys stamps))]
    (cond
      (empty? stale) nil
      (> (count stale) refetch-whole-at)
      ;; one bulk read, with the newest contents asked for, never two
      (let [reply (client/project-states p (cond-> {} (seq kinds) (assoc :newest-of (vec kinds))))]
        (doseq [[k st] (client/value! reply :states)
                :when (contains? stamps k)]
          (keep! core k (get stamps k) st))
        (keep-contents! core (select-keys (:contents reply) (keys stamps))))
      :else
      (doseq [k stale] (keep! core k (get stamps k) (client/value! (client/state k) :state))))
    (when-let [gone (seq (remove #(contains? stamps %) (keys have)))]
      (swap! copies (fn [c] (-> c
                                (update-in [core :streams] #(apply dissoc % gone))
                                (update-in [core :contents] #(apply dissoc % gone))))))
    (asked! :projects p)))

(defn- with-contents
  "{:states :contents} of project `p`'s streams as the copy holds them, each with the content of its
   newest entry of a kind in `kinds`, fetched where the copy holds none yet."
  [core p kinds]
  (let [sts     (into {} (map (fn [[k e]] [k (:state e)])) (streams-of core p))
        want    (into {} (keep (fn [[k st]] (when-let [row (newest-row st kinds)] [k (:seq row)]))) sts)
        missing (into [] (remove (fn [[k n]] (contains? (get-in @copies [core :contents k]) n))) want)]
    (cond
      (empty? missing) nil
      (> (count missing) refetch-whole-at)
      (let [got (client/value! (client/project-states p {:newest-of (vec kinds)}) :contents)]
        (keep-contents! core (select-keys got (keys want))))
      :else
      (doseq [[k n] missing]
        (when-let [c (not-empty (client/value! (client/entry-contents k [n]) :entries))]
          (swap! copies assoc-in [core :contents k] c))))
    {:states   sts
     :contents (into {} (keep (fn [[k n]] (when-let [t (get-in @copies [core :contents k n])] [k {n t}])))
                     want)}))

(defn- newest-held [core p] (some->> (vals (streams-of core p)) (keep :stamp) seq (reduce max)))

(defn ^{:malli/schema [:=> [:cat :any [:sequential :keyword]] :map]} project
  "{:states {key state} :contents {key {seq content}}} for every stream of `project` as the core
   holds it — from the copy by the rule (see the namespace doc), else brought to the core's stamps
   first — with, for each, the content of its newest entry of a kind in `newest-of`. Throws when the
   core does not answer."
  [project newest-of]
  (let [p    (name project)
        core (client/core-identity)]
    (traced! [:project p] ::unread)
    (if (or (frozen?) (when-let [v *view*] (contains? (:projects @v) p)))
      ;; what this process wrote since the copy took it is asked again — a stream it created
      ;; that the copy holds nothing of yet among them
      (let [held (streams-of core p)]
        (doseq [[k pos] (client/writes)
                :when (= p (project-of k))
                :let  [e (get held k)]
                :when (or (nil? e) (> pos (:stamp e)))]
          (state k)))
      (sync! core p (set newest-of)))
    ;; the stamp is taken before the read, so it is never newer than what is answered, and
    ;; stands only once the read succeeded
    (let [n (newest-held core p)
          v (with-contents core p (set newest-of))]
      ;; a project read across two moments has no stamp of its own: it stays unread, moved
      (when (one-moment? p) (traced! [:project p] n))
      v)))

;; ── values derived from a prefix ─────────────────────────────────────────────

(defn- wrote-under?
  "Whether this process wrote a stream under `prefix` after `stamp`."
  [prefix stamp]
  (some (fn [[k pos]] (and (.startsWith ^String k prefix) (> pos (or stamp 0)))) (client/writes)))

(defn ^{:malli/schema [:=> [:cat :string fn?] :any]} derived
  "`(f)`: a value derived from every stream whose key starts with `prefix` — f reads them of the
   core itself (`client`), never through this copy, which may stand at an older moment than the
   stamp it is held beside — held beside the newest stamp under that prefix. Inside a view, the value it first
   answered there answers again for the rest of it — one moment, as its streams are — unless this
   process wrote under the prefix since. Otherwise the stamp is asked, and f called again only when
   it moved; a newer value is never replaced by an older one. The stamp is asked before f reads,
   so a commit that lands while f runs is derived again on the next ask. Throws when the core is
   unreachable or f throws; nothing f did not answer is kept."
  [prefix f]
  (let [core   (client/core-identity)
        pinned (some-> *view* deref :values (find prefix) val)]
    (if (and pinned (not (wrote-under? prefix (:stamp pinned))))
      (do (traced! [:prefix prefix] (:stamp pinned)) (:value pinned))
      (let [_  (traced! [:prefix prefix] ::unread)
            ;; asked of the core even inside a frozen view: f reads the core itself, at least as
            ;; new as this stamp — this process's own writes included
            st (client/value! (client/prefix-stamp prefix) :stamp)
            e  (get-in @copies [core :derived prefix])
            e  (if (and e (= st (:stamp e)))
                 e
                 (let [v (f)]
                   (-> (swap! copies update-in [core :derived prefix]
                              (fn [held] (if (and held (> (or (:stamp held) -1) (or st -1))) held {:stamp st :value v})))
                       (get-in [core :derived prefix]))))]
        (when-let [v *view*] (swap! v assoc-in [:values prefix] e))
        (traced! [:prefix prefix] (:stamp e))
        (:value e)))))

;; ── whether what a trace read has moved ──────────────────────────────────────

(defn- stamp-now
  "Where stream `k` stands now, by the copy's rule: the held stamp where the copy may answer
   without asking, else the stamp asked."
  [k]
  (let [e (held k)]
    (if (and e (not (mine-since? k e)) (or (frozen?) (asked? k)))
      (:stamp e)
      (let [st (client/value! (client/stamp k) :stamp)] (asked! :keys k) st))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} moved?
  "Whether anything a `traced` call read has moved since: a stream's stamp, a project's newest, a
   prefix's, or an outside input that reads otherwise now — or that this process has never read,
   and so cannot read again (a trace kept by another). A value computed from those reads is what
   computing it again would answer while this is false. Throws when the core does not answer."
  [reads]
  (let [core (client/core-identity)]
    (boolean
     (some (fn [[k v]]
             (cond
               (= ::unread v)          true
               (= [:core] k)           (not= v core)
               (string? k)             (not= v (stamp-now k))
               (= :project (first k))  (let [p (second k)]
                                         (not= v (if (or (frozen?) (some-> *view* deref :projects (contains? p)))
                                                   (newest-held core p)
                                                   (client/value! (client/prefix-stamp (str p "/")) :stamp))))
               (= :prefix (first k))   (not= v (client/value! (client/prefix-stamp (second k)) :stamp))
               (= :outside (first k))  (let [[kind & args] (second k)]
                                         (if-let [read (get @outside-readers kind)]
                                           (not= v (read-outside (second k) #(apply read args)))
                                           true))))
           reads))))
