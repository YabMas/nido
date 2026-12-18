(ns nido.proto.readings.bounded
  "L2a: the engine's memory bounded by live work, proven on copies — bench code only. The library
   is unchanged: each mechanism is a host around the one Murmur engine, reading and rewriting the
   engine's state value between positions, and each is named as the library form it stands for.

   Its first step, a select upstream of the union, is `nido.proto.readings.fact-select`. The host
   (`host`), for every other step:

   - F9, derive only what is read. Which streams are held is a predicate over base rows alone —
     the stream id's kind (`stream-kind`) — never over a derived relation. A fact of a stream the
     predicate does not admit is dropped as the host reads its transaction, so its base rows, its
     union rows and its fold are never held; the stream is listed in the directory as :unread. A
     base relation no derived relation reads is never held at all (`:tx-meta`). A stream that
     starts being read — admitted later (`admit!`), or named by a slice a step or a keyed read
     reads — is materialised by LAZY RECOMPUTE: its facts up to the engine's position are read from
     the log and applied as one transaction at that position, so the engine repairs whatever they
     reach, as a batch would.
   - F5, the pass-through union (`pass-through`). `:fact` becomes a base relation the host fills
     with each admitted fact, and the rows of every base relation whose every reader is a fold that
     keeps no rows (`consumed-only`) are dropped after the step that carried them: such a fold
     takes a row as an operation once and never reads its slice again. No group per fact, and no
     row kept past its step. SIMULATED at the host: the library form is a union kept as no groups.
   - F6, the cold tier. A stream whose end fact has landed (a workstream closed or discarded, a
     loop ended — `ended?`), or that has had no fact for `:idle-ms` of the log's clock, is EVICTED at
     the next flush: every group attributed to it (a group key naming it) of a relation that may be
     evicted (`evictable?`) — every reader slices it by its stream attributes, or is a fold keeping no rows —
     and whose broadcast reads name it or its tier reads it cold, is written to the per-group store
     (`nido.proto.readings.groupstore`) and dropped with its rows in every index; so are the base
     rows the engine keeps of it and the positions its slices moved at. The stream's id stays in
     the RESIDENT DIRECTORY as :evicted — absence means unknown, never empty. A group that may not
     be evicted stays resident (pinned).
   - Fault-in, on write and on read. Before a step, every stream its facts name that is not
     resident is faulted in; during it, a slice read or a group repaired that names a stream not
     resident fails the step (`:fault-in`, the engine left where it was), the stream is faulted in
     and the step runs again. A keyed read faults in the stream its key names; a whole read merges
     the stored outputs of evicted groups (`read-rows`).

   Every stream is resident, evicted or unread, and the bench reads which from the directory, so
   eviction is decided by facts and by the log's clock alone."
  (:require [clojure.string :as str]
            [nido.core.vocab :as cv]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.proto.readings.fact-select :as fs]
            [nido.proto.readings.groupstore :as gs]))

;; ── F9: which streams are read, from base rows alone ─────────────────────────

(defn stream-kind
  "The kind of stream `ws` is, read off its id: :workstream (`<project>/ws-…`), :loop, :journal,
   :session, :work (a unit of work), :operator, :core, or :other."
  [ws]
  (cond
    (not (string? ws)) :other
    (str/starts-with? ws "loop:") :loop
    (str/starts-with? ws "journal:") :journal
    (str/starts-with? ws "session:") :session
    (str/starts-with? ws "work:") :work
    (str/starts-with? ws "operator:") :operator
    (str/starts-with? ws "core:") :core
    (re-find #"^[^:/]+/ws-" ws) :workstream
    :else :other))

(def read-kinds
  "The kinds of stream the declared readings read (r5 §3.2): every workstream, loop, journal and
   session stream. Nothing reads the operator stream, the core's release stream or a unit of
   work's stream: their facts are dropped as read."
  #{:workstream :loop :journal :session})

;; ── F6: end facts ────────────────────────────────────────────────────────────

(defn end-fact
  "What base row `row` of family `f` says of its stream's lifecycle: :end (a workstream closed or
   discarded, a loop ended), :reopen (a workstream reopened), or nil."
  [f row]
  (case f
    :ws-lifecycle (case (:how row) (:closed :discarded) :end :reopened :reopen nil)
    :loop-ended :end
    nil))

;; ── the declaration as the host runs it ──────────────────────────────────────

(defn fact-attrs
  "`:fact`'s attributes as a base relation: every one of `families`' (family → attributes), each
   read as :any — the host fills it with rows the log checked against their family already."
  [families]
  (merge (into {} (for [[_ attrs] families [a _] attrs] [a :any]))
         {:ws :string :tx :int :i :int :f :keyword}))

(defn pass-through
  "Declaration `decl` with `:fact` — the union of `families` (by default the core's) — a base
   relation (F5): no group per fact. The host fills it."
  ([decl] (pass-through decl cv/families))
  ([decl families]
   (-> decl
       (update :derived #(apply dissoc % :fact (map fs/read-rel (keys families))))
       (assoc-in [:base :fact] {:key [:ws :tx :i] :attrs (fact-attrs families) :append-only true}))))

(defn- readers-of
  "Every read of `rel` in the checked vocabulary: [reader-rel read-name read]."
  [vocab rel]
  (for [[r p] (:plans vocab) [n rd] (:reads p) :when (= rel (:rel rd))] [r n rd]))

(defn- non-row-fold?
  "Whether `rel` is a fold that keeps none of its rows: it takes each as an operation, once."
  [vocab rel]
  (let [p (get-in vocab [:plans rel])]
    (and (= :fold (:kind p)) (not (get-in p [:fold :needs-rows])))))

(defn consumed-only
  "The base relations whose every reader is a fold keeping no rows: their rows are dropped after
   the step that carried them."
  [vocab]
  (set (for [rel (:base vocab)
             :let [rs (readers-of vocab rel)]
             :when (and (seq rs) (every? (fn [[r]] (non-row-fold? vocab r)) rs))]
         rel)))

(defn held-base
  "The base relations some derived relation reads: rows of any other are never held."
  [vocab]
  (set (for [rel (:base vocab) :when (seq (readers-of vocab rel))] rel)))

(defn evictable?
  "THE READERS RULE: whether a group of `rel` whose stream attributes — the group attributes whose
   values are stream ids — are `sattrs` may be evicted: every read of `rel` slices by every one of
   them (so a read of its rows names its streams, and can fault them in), or is a fold that keeps no
   rows (it takes them only as operations, never reads its slice again). A base relation's stream
   attribute is :ws."
  [vocab rel sattrs]
  (every? (fn [[r _ {:keys [by]}]]
            (or (non-row-fold? vocab r) (every? (set by) sattrs)))
          (readers-of vocab rel)))

(defn evictable
  "The relations whose groups may be evicted when their stream attribute is :ws (or, where the
   group holds no :ws, every group attribute) — a report of `evictable?`."
  [vocab]
  (set (for [rel (concat (:base vocab) (keys (:plans vocab)))
             :let [group (if (contains? (:base vocab) rel) [:ws] (get-in vocab [:plans rel :group]))
                   sattrs (if (some #{:ws} group) [:ws] group)]
             :when (evictable? vocab rel sattrs)]
         rel)))

;; ── engine internals the host reads (private vars; the library is unchanged) ──

(def ^:private slice-var #'engine/slice)
(def ^:private repair-var #'engine/repair)
(def ^:private advance @#'engine/advance)
(def ^:private update-hot @#'engine/update-hot)
(def ^:private cold? @#'engine/cold?)
(def ^:private rows-held @#'engine/rows-held)

;; ── the host ─────────────────────────────────────────────────────────────────

(declare rewrite)

(defn host
  "A bounded host around engine-to-be over the log `raw-log` (a Murmur log whose :storage :read
   answers the copy's transactions), under the checked vocabulary `vocab` (declared with
   `pass-through`). Options: :store (a `groupstore`), :kinds (the stream kinds read, `read-kinds`),
   :idle-ms (the idle tier; nil for none), :evict? (whether the tiers evict at all), :snapshot?
   (whether every flush writes every dirty group, for a restart from the store — the guard's),
   :db-path (the log's database, which a lazy recompute reads a stream's facts from), :families
   (the facts `:fact` unions, family → attributes; the core's) and :end-fact (`end-fact`).
   The host's log is `raw-log` with every transaction rewritten as the host reads it (`rewrite`)."
  [{:keys [raw-log vocab store kinds idle-ms evict? snapshot? db-path families] end-rule :end-fact
    :or {kinds read-kinds evict? true}}]
  (let [h {:vocab vocab :store store :kinds kinds :idle-ms idle-ms :evict? evict? :snapshot? snapshot?
           :db-path db-path
           :families (set (keys (or families cv/families)))
           :end-fact (or end-rule end-fact)
           :held (held-base vocab)
           :consumed (consumed-only vocab)
           :evictable? (memoize (fn [rel sattrs] (evictable? vocab rel sattrs)))
           :dir (atom {})
           ;; the ids of every stream not resident: what the fault-in check reads
           :away (atom #{})
           :admitted (atom #{})
           ;; ids a slice read named before any fact of theirs: admitted when their facts come
           :named (atom #{})
           :until (atom 0)
           ;; set by `drop-all!`, cleared by `restart!`: derivation holds nothing, reads are refused
           :halted (atom false)
           :clock (atom {:at nil :first-at nil})
           :last-tx (atom nil)
           :dirty (atom #{})
           :flushed (atom 0)
           :recomputed-since-flush (atom #{})
           :faults (atom [])
           :stats (atom {:fault-in-write 0 :fault-in-read 0 :fault-in-step 0 :recomputed 0 :evicted 0
                         :evict-sweeps 0 :pinned 0 :retries 0 :dropped-facts 0})}
        ;; the engine reads one transaction a step: those past :until are withheld, so a step
        ;; never drains past the one the host faulted in for
        log (assoc-in raw-log [:storage :read]
                      (fn [from limit]
                        (into [] (comp (filter #(<= (:pos %) @(:until h)))
                                       (map (fn [tx] (let [t (rewrite h tx)]
                                                       (reset! (:last-tx h) t)
                                                       t))))
                              ((get-in raw-log [:storage :read]) from limit))))
        e (engine/engine {:log log :vocab vocab :policies {}})]
    (assoc h :engine e :log log :raw-log raw-log)))

(defn admitted?
  "Whether the host derives stream `ws`: its kind is read, it was admitted by name, or a slice read
   named it before it held any fact."
  [h ws]
  (or (contains? (:kinds h) (stream-kind ws)) (contains? @(:admitted h) ws) (contains? @(:named h) ws)))

(defn rewrite
  "Transaction `tx` as the host's engine reads it: a fact of a stream not admitted dropped (F9);
   each admitted fact also a row of `:fact` (F5); a row of a base relation nothing reads dropped.
   The log's clock is read off its :tx-meta."
  [h {:keys [pos changes] :as tx}]
  (let [held (:held h)
        out (reduce (fn [acc {:keys [rel row] :as c}]
                      (let [ws (:ws row)]
                        (cond
                          (= :tx-meta rel) (cond-> acc (held rel) (conj c))
                          (not (admitted? h ws)) (do (swap! (:stats h) update :dropped-facts inc) acc)
                          :else (cond-> acc
                                  (held rel) (conj c)
                                  (and (contains? (:families h) rel) (held :fact))
                                  (conj {:op :assert :rel :fact :key (:key c) :row row})))))
                    [] changes)]
    (assoc tx :changes out :raw changes)))

(defn- tx-at [changes] (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) changes))

(defn- streams-of [changes] (into #{} (keep #(get-in % [:row :ws])) changes))

;; ── fault-in detection ───────────────────────────────────────────────────────

(def ^:dynamic *host* nil)

(defn- away-in [away vals]
  (some #(when (and (string? %) (contains? away %)) %) vals))

(defn- fault! [s]
  (swap! (:faults *host*) conj s)
  (throw (ex-info (str "fault in " s) {:murmur/rule :fault-in})))

(defn- name-new!
  "Note as named the ids among `vals` that name no stream the host knows and are of no kind it
   reads; answers those it newly noted."
  [h vals]
  (let [dir @(:dir h)
        new (filter #(and (string? %) (not (contains? dir %)) (not (contains? (:kinds h) (stream-kind %)))
                          (not (contains? @(:named h) %)))
                    vals)]
    (when (seq new) (swap! (:named h) into new))
    new))

(defn- note-named!
  "Note the ids among `vals` that name no stream the host knows and are of no kind it reads: should
   one turn out a stream, the read that named it admits it (`admitted?`). The step that names one
   first is run again (`fault!`), since its own transaction may hold that stream's first facts,
   which were dropped as it was read."
  [h vals]
  (when-let [v (first (name-new! h vals))] (fault! v)))

(defn- checking-slice [orig]
  ;; the engine's slice takes [vocab state rel by vals] since L2b's admission; vals come last
  (fn [& args]
    (when-let [h *host*]
      (let [vals (last args)]
        (when-let [s (away-in @(:away h) vals)] (fault! s))
        (note-named! h vals)))
    (apply orig args)))

(defn- checking-repair [orig]
  (fn [vocab state pos rel plan gkey ops]
    (when-let [h *host*]
      (when-let [s (away-in @(:away h) gkey)] (fault! s))
      (swap! (:dirty h) conj [rel gkey]))
    (orig vocab state pos rel plan gkey ops)))

(defmacro with-checks
  "Run `body` with the engine's slice reads and repairs checked against host `h`'s directory."
  [h & body]
  `(let [os# @slice-var or# @repair-var]
     (with-redefs-fn {slice-var (checking-slice os#) repair-var (checking-repair or#)}
       (fn [] (binding [*host* ~h] ~@body)))))

;; ── rewriting the engine's state ─────────────────────────────────────────────

(defn- swap-state! [h f]
  (let [e (:engine h)]
    (locking (:lock e) (swap! (:db e) update :state f))))

(defn- index-rows
  "State `st` with `rows` (row key → row) of `rel` added to (`add?`) or removed from every index of
   it, no slice marked as moved."
  [vocab st rel rows add?]
  (reduce (fn [st [_ by :as spec]]
            (reduce-kv (fn [st k row]
                         (let [v (mapv row by)]
                           (if add?
                             (assoc-in st [:idx spec v k] row)
                             (let [st (update-in st [:idx spec v] dissoc k)]
                               (if (empty? (get-in st [:idx spec v])) (update-in st [:idx spec] dissoc v) st)))))
                       st rows))
          st (filter #(= rel (first %)) (:index-specs vocab))))

(defn- prune-consumed
  "State `st` without the rows of `changes` of the consumed-only base relations (F5)."
  [h st changes]
  (let [vocab (:vocab h)
        by-rel (group-by :rel (filter #(and (= :assert (:op %)) (contains? (:consumed h) (:rel %))) changes))]
    (reduce-kv (fn [st rel cs]
                 (let [ks (map #(mlog/admitted (:key %)) cs)
                       rows (into {} (keep (fn [k] (when-let [r (get-in st [:base rel k])] [k r]))) ks)]
                   (-> (index-rows vocab st rel rows false)
                       (update-in [:base rel] #(apply dissoc % (keys rows))))))
               st by-rel)))

;; ── the directory ────────────────────────────────────────────────────────────

(defn- note-tx!
  "The directory after transaction `tx` applied: each stream its admitted facts name, its newest
   position and clock, and whether its newest end fact ends it; each stream it dropped, unread."
  [h {:keys [pos changes raw]}]
  (let [at (tx-at raw)
        unread (into #{} (keep (fn [{:keys [rel row]}]
                                 (let [ws (:ws row)]
                                   (when (and ws (not= :tx-meta rel) (not (admitted? h ws))
                                              (not (contains? @(:dir h) ws)))
                                     ws))))
                     raw)]
    (when (seq unread) (swap! (:away h) into unread))
    (when at (swap! (:clock h) (fn [c] (cond-> (assoc c :at at) (nil? (:first-at c)) (assoc :first-at at)))))
    (swap! (:dir h)
           (fn [dir]
             (let [dir (reduce (fn [dir {:keys [rel row]}]
                                 (let [ws (:ws row)]
                                   (if (or (nil? ws) (= :tx-meta rel) (admitted? h ws))
                                     dir
                                     (update dir ws #(or % {:st :unread})))))
                               dir raw)]
               (reduce (fn [dir {:keys [rel row]}]
                         (if-let [ws (and (contains? (:families h) rel) (:ws row))]
                           (let [end ((:end-fact h) rel row)]
                             (update dir ws (fn [d] (cond-> (assoc (or d {:st :resident}) :last-pos pos)
                                                      at (assoc :last-at at)
                                                      (= :end end) (assoc :ended? true)
                                                      (= :reopen end) (dissoc :ended?)))))
                           dir))
                       dir (filter #(not= :tx-meta (:rel %)) raw)))))))

(defn directory-stats
  "How many streams the directory lists in each state, and of which kind."
  [h]
  (let [d @(:dir h)]
    {:streams (count d)
     :by-state (frequencies (map :st (vals d)))
     :by-kind-state (frequencies (map (fn [[ws {:keys [st]}]] [(stream-kind ws) st]) d))
     :ended-resident (count (filter (fn [[_ d]] (and (= :resident (:st d)) (:ended? d))) d))}))

(defn- stored-group
  "Group `g` as the store keeps it: a fold's sorted rows (:ms, a sorted map EDN would give back
   plain) kept as the vector of its entries."
  [g]
  (if-let [ms (:ms g)] (-> g (dissoc :ms) (assoc :ms-entries (vec ms))) g))

(defn- held-group
  "A stored group as the engine holds it: its sorted rows made a sorted map again."
  [g]
  (if-let [es (:ms-entries g)] (-> g (dissoc :ms-entries) (assoc :ms (into (sorted-map) es))) g))

;; ── evicting ─────────────────────────────────────────────────────────────────

(defn- streams-in [dir gkey] (filter #(and (string? %) (contains? dir %)) gkey))

(defn- broadcast-ok?
  "Whether group `gkey` of `plan` may go cold with the streams `victims`: every broadcast read it
   holds slices at values naming one of them, or its tier reads it cold (it is handed no broadcast)."
  [vocab st plan gkey victims]
  (let [gm (zipmap (:group plan) gkey)]
    (every? (fn [[_ {:keys [broadcast on]}]]
              (or (not broadcast)
                  (some victims (mapv gm on))
                  (cold? vocab st plan gkey)))
            (:reads plan))))

(defn- moved-of [st victims]
  (reduce-kv (fn [acc [_ _ vals :as k] p]
               (if-let [s (some victims vals)] (assoc-in acc [s k] p) acc))
             {} (:moved st)))

(declare flush!)

(defn evict!
  "Evict the resident streams `victims` (a set): every group attributed to one of them of an
   evictable relation whose broadcasts allow it, the base rows kept of them and the positions their
   slices moved at — written to the store, one transaction, then dropped from the engine. Groups
   that may not go are pinned (written, and kept). A host whose store is a snapshot flushes first,
   so the store stays one cut, at the eviction's position. Answers how many groups went and how many were pinned."
  [h victims]
  (if (empty? victims)
    {:groups 0 :pinned 0}
    (let [_ (when (:snapshot? h) (flush! h))
          vocab (:vocab h) e (:engine h) store (:store h) ev? (:evictable? h)
          dir @(:dir h)
          res (atom nil)]
      (locking (:lock e)
        (let [st (:state @(:db e))
              picked (for [[rel gs] (:rels st)
                           [gkey g] gs
                           :let [ss (seq (filter victims (streams-in dir gkey)))]
                           :when ss]
                       [rel gkey g (first ss)])
              {go true pin false} (group-by (fn [[rel gkey]]
                                              (let [group (get-in vocab [:plans rel :group])
                                                    sattrs (set (keep-indexed (fn [i v] (when (and (string? v) (contains? dir v)) (nth group i))) gkey))]
                                                (boolean (and (ev? rel sattrs)
                                                              (broadcast-ok? vocab st (get-in vocab [:plans rel]) gkey victims)))))
                                            picked)
              ;; every kept base row of the victims is written; those of a relation the readers
              ;; rule lets go are dropped, the rest stay (pinned)
              kept-base (for [rel (:held h) :when (not (contains? (:consumed h) rel))
                              [k row] (get-in st [:base rel]) :when (contains? victims (:ws row))]
                          [rel k row])
              base (filter (fn [[rel]] (ev? rel #{:ws})) kept-base)
              moved (moved-of st victims)
              entries (concat
                       ;; a pinned group is written too, and stays: a restart from the store reads it
                       (for [[rel gkey g s] (concat go pin)]
                         {:rel rel :gkey gkey :defkey (get-in vocab [:hashes rel]) :stream s :state (stored-group g)})
                       (for [[[rel ws] rows] (group-by (fn [[rel _ row]] [rel (:ws row)]) kept-base)]
                         {:rel rel :gkey [ws :murmur/base] :defkey "" :stream ws
                          :state (into {} (map (fn [[_ k row]] [k row])) rows)})
                       (for [[s m] moved]
                         {:rel :murmur/moved :gkey [s] :defkey "" :stream s :state m}))
              _ (doseq [s victims] (gs/delete-stream! store s))
              _ (gs/put! store entries)
              st (reduce (fn [st [rel gkey g]]
                           (let [plan (get-in vocab [:plans rel])]
                             (-> (index-rows vocab st rel (:out g) false)
                                 (update-in [:rels rel] dissoc gkey)
                                 (update-hot rel plan gkey false))))
                         st go)
              st (reduce (fn [st [rel k row]]
                           (-> (index-rows vocab st rel {k row} false)
                               (update-in [:base rel] dissoc k)))
                         st base)
              st (update st :moved #(reduce (fn [m [_ ks]] (apply dissoc m (keys ks))) % moved))]
          (swap! (:db e) assoc :state st)
          (reset! res {:groups (count go) :pinned (count pin)})))
      (swap! (:dir h) (fn [d] (reduce #(assoc-in %1 [%2 :st] :evicted) d victims)))
      (swap! (:away h) into victims)
      (swap! (:dirty h) (fn [d] (into #{} (remove (fn [[_ gkey]] (some victims gkey))) d)))
      (swap! (:stats h) #(-> % (update :evicted + (count victims)) (update :pinned + (:pinned @res))))
      @res)))

;; ── faulting in ──────────────────────────────────────────────────────────────

(declare recompute! fault-in!)

(defn- restore!
  "Put stream `s`'s stored state back into the engine: its base rows and moved positions, then its
   groups in the vocabulary's order, each with its rows in every index; then the hot sets and the
   sorted rows of the folds that keep them. A group stored under another definition key, or one the
   engine holds already (pinned), is not restored; any of the first sends the stream to be
   recomputed from the log instead."
  [h s]
  (let [vocab (:vocab h) e (:engine h)
        entries (gs/of-stream (:store h) s)
        stale? (some (fn [{:keys [rel defkey]}]
                       (and (contains? (:plans vocab) rel) (not= defkey (get-in vocab [:hashes rel]))))
                     entries)]
    (if stale?
      (recompute! h s)
      (let [order (into {} (map-indexed (fn [i r] [r i])) (:order vocab))
            {base true groups false} (group-by #(boolean (or (= :murmur/moved (:rel %)) (contains? (:base vocab) (:rel %)))) entries)]
        (swap-state! h
                     (fn [st]
                       (let [st (reduce (fn [st {:keys [rel state]}]
                                          (if (= :murmur/moved rel)
                                            (update st :moved #(merge-with max state %))
                                            (-> (index-rows vocab st rel state true)
                                                (update-in [:base rel] merge state))))
                                        st base)
                             todo (->> groups
                                       (remove #(get-in st [:rels (:rel %) (:gkey %)]))
                                       (sort-by #(order (:rel %))))
                             todo (map #(update % :state held-group) todo)
                             st (reduce (fn [st {:keys [rel gkey state]}]
                                          (index-rows vocab (assoc-in st [:rels rel gkey] state) rel (:out state) true))
                                        st todo)]
                         (reduce (fn [st {:keys [rel gkey]}]
                                   (let [plan (get-in vocab [:plans rel])
                                         st (update-hot st rel plan gkey (not (cold? vocab st plan gkey)))]
                                     ;; a fold's sorted rows come back from the store; one
                                     ;; stored without them is given its slice's
                                     (if (and (get-in plan [:fold :needs-rows]) (nil? (get-in st [:rels rel gkey :ms])))
                                       (assoc-in st [:rels rel gkey :ms] (rows-held vocab st rel gkey))
                                       st)))
                                 st todo))))
        (swap! (:dir h) assoc-in [s :st] :resident)
        (swap! (:away h) disj s)))))

(defn- stream-facts
  "Every fact of stream `s` the log holds up to position `pos`, as changes, in log order, read
   from the log's database by key."
  [h s pos]
  (with-open [conn (java.sql.DriverManager/getConnection (str "jdbc:sqlite:" (:db-path h))
                                                         (doto (java.util.Properties.) (.setProperty "open_mode" "1")))]
    (with-open [st (.prepareStatement conn (str "SELECT pos, rel, k, row FROM murmur_change"
                                                " WHERE k >= ? AND k < ? AND pos <= ? AND op = 'assert'"
                                                " ORDER BY pos, idx"))]
      (let [prefix (str "[" (pr-str s) ",")]
        (.setString st 1 prefix)
        (.setString st 2 (str prefix "￿"))
        (.setLong st 3 pos)
        (with-open [rs (.executeQuery st)]
          (loop [acc []]
            (if (.next rs)
              (let [rel (keyword (.getString rs 2))]
                (recur (if (= :tx-meta rel)
                         acc
                         (conj acc {:op :assert :rel rel :key (clojure.edn/read-string (.getString rs 3))
                                    :row (clojure.edn/read-string (.getString rs 4))}))))
              acc)))))))

(defn- apply-now!
  "Apply `changes` to the engine as one transaction at its own position — the lazy recompute — with
   faults in detected and served, as a step's."
  [h changes]
  (let [e (:engine h)]
    (loop [n 0]
      (let [v @(:db e)
            r (try (with-checks h (advance (:vocab v) (:policies v) (:state v) (get-in v [:state :pos]) changes))
                   (catch clojure.lang.ExceptionInfo x
                     (if (= :fault-in (:murmur/rule (ex-data x))) ::fault (throw x))))]
        (if (= ::fault r)
          (let [ss (distinct @(:faults h))]
            (reset! (:faults h) [])
            (doseq [s ss] (fault-in! h s :step))
            (recur (inc n)))
          (do (locking (:lock e) (swap! (:db e) assoc :state (prune-consumed h (first r) changes)))
              (first r)))))))

(defn recompute!
  "LAZY RECOMPUTE of stream `s` (F9): its facts up to the engine's position read from the log and
   applied as one transaction at that position, so every relation they reach is repaired as a batch
   would leave it. Its stored state, if any, is discarded first."
  [h s]
  (let [pos (get-in @(:db (:engine h)) [:state :pos])
        facts (stream-facts h s pos)
        changes (:changes (rewrite h {:pos pos :changes facts}))]
    (gs/delete-stream! (:store h) s)
    (swap! (:dir h) assoc-in [s :st] :resident)
    (swap! (:recomputed-since-flush h) conj s)
    (swap! (:away h) disj s)
    (apply-now! h changes)
    (swap! (:stats h) update :recomputed inc)))

(defn fault-in!
  "Make stream `s` resident: restore it from the store when evicted, recompute it from the log when
   unread (and admitted); `why` is :write, :read or :step, counted."
  [h s why]
  (when @(:halted h)
    (throw (ex-info (str "derivation is halted; " s " is not faulted in") {:stream s :halted true})))
  (when (contains? @(:away h) s)
    (swap! (:stats h) update (keyword (str "fault-in-" (name why))) inc)
    (case (get-in @(:dir h) [s :st])
      :evicted (restore! h s)
      ;; a reading's read names it: that read is what admits it
      :unread (do (swap! (:admitted h) conj s)
                  (recompute! h s))
      nil)))

(defn admit!
  "Start reading stream `s` (a reading newly declares its key): it is recomputed from the log."
  [h s]
  (swap! (:admitted h) conj s)
  (when (= :unread (get-in @(:dir h) [s :st]))
    (swap! (:away h) conj s)
    (fault-in! h s :read)))

;; ── stepping ─────────────────────────────────────────────────────────────────

(defn- peek-tx
  "The next transaction the log holds after position `pos`, as the log holds it, or nil — read past
   the gate, and noted nowhere."
  [h pos]
  (first ((get-in (:raw-log h) [:storage :read]) pos 1)))

(defn step!
  "Step the host one position: fault in on write every stream the next transaction names that is
   not resident; step the engine over that transaction alone (the log withholds any after it),
   faulting in and stepping again whatever a step reads that is not; then drop the consumed-only
   rows and note the transaction in the directory. Answers the step result, or nil at the head."
  [h]
  (when @(:halted h)
    (throw (ex-info "derivation is halted by the heap guard: restart it first" {:halted true})))
  (let [e (:engine h)
        pos (get-in @(:db e) [:state :pos])]
    (when-let [tx (peek-tx h pos)]
      (doseq [s (streams-of (remove #(= :tx-meta (:rel %)) (:changes tx)))
              :when (and (contains? @(:away h) s) (admitted? h s))]
        (fault-in! h s :write))
      (reset! (:until h) (:pos tx))
      (loop [n 0]
        (reset! (:faults h) [])
        (let [r (with-checks h (engine/step! e))]
          (if-let [f (:failed r)]
            (if (= :fault-in (:rule f))
              (let [ss (distinct @(:faults h))
                    away @(:away h)
                    named @(:named h)]
                (swap! (:stats h) update :retries inc)
                ;; each retry must make some stream available, or note a newly named one: a retry
                ;; that changes nothing would fail the same way for ever
                (when (and (seq ss) (not-any? #(or (contains? away %) (contains? named %)) ss))
                  (throw (ex-info "faulting in does not settle" {:faults ss})))
                (doseq [s ss] (fault-in! h s :step))
                (recur (inc n)))
              (throw (ex-info (str "the engine failed at " (:pos f) ": " (:why f)) {:failure f})))
            (let [t @(:last-tx h)]
              (swap-state! h #(prune-consumed h % (:changes t)))
              (note-tx! h t)
              r)))))))

(defn evict-due!
  "The streams the tiers end now, evicted: every resident stream whose end fact has landed, and,
   with an idle tier, every one with no fact for `:idle-ms` of the log's clock (a stream whose last
   fact predates the clock is idle since the clock began)."
  [h]
  (when (:evict? h)
    (let [{:keys [at first-at]} @(:clock h)
          idle-ms (:idle-ms h)
          due (for [[ws {:keys [st ended? last-at]}] @(:dir h)
                    :when (= :resident st)
                    :let [why (cond ended? :ended
                                    (and idle-ms at (< (+ (or last-at first-at at) idle-ms) at)) :idle)]
                    :when why]
                [ws why])]
      (swap! (:stats h) #(merge-with + (update % :evict-sweeps inc)
                                     (frequencies (map (fn [[_ why]] (keyword (str "evicted-" (name why)))) due))))
      (evict! h (set (map first due))))))

;; ── the snapshot flush ───────────────────────────────────────────────────────

(defn flush!
  "Write every group a step repaired since the last flush (or delete it, where it is gone), and the
   kept base rows of every stream such a step named, to the store — the cut a restart reads."
  [h]
  (let [vocab (:vocab h) st (:state @(:db (:engine h))) dir @(:dir h)
        dirty @(:dirty h)
        stream-of (fn [gkey] (some #(when (and (string? %) (contains? dir %)) %) gkey))
        {live true gone false} (group-by (fn [[rel gkey]] (boolean (get-in st [:rels rel gkey]))) dirty)
        streams (set (keep (fn [[_ gkey]] (stream-of gkey)) dirty))
        base (for [rel (:held h) :when (not (contains? (:consumed h) rel))
                   [ws rows] (group-by (comp :ws val) (get-in st [:base rel]))
                   :when (contains? streams ws)]
               {:rel rel :gkey [ws :murmur/base] :defkey "" :stream ws :state (into {} rows)})]
    (gs/delete! (:store h) gone)
    (gs/put! (:store h) (concat (for [[rel gkey] live]
                                  {:rel rel :gkey gkey :defkey (get-in vocab [:hashes rel]) :stream (stream-of gkey)
                                   :state (stored-group (get-in st [:rels rel gkey]))})
                                base))
    (reset! (:dirty h) #{})
    (reset! (:flushed h) (get-in st [:pos]))
    (reset! (:recomputed-since-flush h) #{})
    (count dirty)))

;; ── halting and restarting ───────────────────────────────────────────────────

(defn drop-all!
  "Drop everything derivation holds of the engine — its state; the host's caller drops the parse
   service's entries — the directory keeping every stream, now evicted (or unread)."
  [h]
  (let [e (:engine h)]
    (reset! (:halted h) true)
    (locking (:lock e)
      (swap! (:db e) assoc :state {:pos -1}))
    (swap! (:dir h) (fn [d] (into {} (map (fn [[s v]] [s (if (= :resident (:st v)) (assoc v :st :evicted) v)])) d)))
    (reset! (:away h) (set (keys @(:dir h))))
    (reset! (:dirty h) #{})))

(defn- eager-at-restart?
  "Whether a stored group must be resident from a restart on, not faulted in with its stream: no
   stream owns it, or it is one eviction pins — of a relation some reader does not slice by its
   streams, or holding a broadcast read, which a group not resident would miss; or the kept base
   rows of a relation eviction pins. A fold keeping its rows brings them from the store."
  [h {:keys [rel gkey stream]}]
  (let [vocab (:vocab h) plan (get-in vocab [:plans rel]) dir @(:dir h)]
    (if (contains? (:base vocab) rel)
      ;; a stream's kept base rows, of a relation eviction pins
      (not ((:evictable? h) rel #{:ws}))
    (and plan
         (or (nil? stream)
             (some :broadcast (vals (:reads plan)))
             (not ((:evictable? h) rel (set (keep-indexed (fn [i v] (when (and (string? v) (contains? dir v)) (nth (:group plan) i))) gkey)))))))))

(defn restart!
  "A new engine at the position `pos` of the last flush: every group that must be resident
   (`eager-at-restart?`) read from the store, every other left there to be faulted in with its
   stream. A stream recomputed from the log since the flush at `pos` has nothing in the store as of
   `pos`: it is unread again, recomputed when next read."
  [h pos]
  (let [vocab (:vocab h) e (:engine h)
        late @(:recomputed-since-flush h)
        _ (swap! (:dir h) (fn [d] (reduce #(assoc-in %1 [%2 :st] :unread) d late)))
        _ (reset! (:recomputed-since-flush h) #{})
        ;; one row at a time, each state parsed only when it is kept: the store is the whole
        ;; engine, and reading it whole would cost a heap the guard just gave back
        eager (gs/reduce-entries (:store h)
                                 (fn [acc e] (if (eager-at-restart? h e)
                                               (conj acc (assoc e :state (held-group (clojure.edn/read-string (:state-text e)))))
                                               acc))
                                 [])
        maintained (set (:order vocab))
        {eager-base true eager-groups false} (group-by #(contains? (:base vocab) (:rel %)) eager)
        st {:pos pos :moved {}
            :base (reduce (fn [m {:keys [rel stream state]}]
                            (if (contains? late stream) m (update m rel merge state)))
                          {} eager-base)
            :rels (reduce (fn [m {:keys [rel gkey stream state]}]
                            (if (contains? late stream) m (assoc-in m [rel gkey] state)))
                          {} eager-groups)
            :maintained maintained}
        fresh (engine/engine {:log (:log h) :vocab vocab :policies {} :state st})
        ;; the engine rebuilds a fold's sorted rows from its slice, which holds only what is
        ;; resident: the stored rows are put back over them
        kept-ms (for [{:keys [rel gkey stream state]} eager-groups :when (:ms state) :when (not (contains? late stream))]
                  [rel gkey (:ms state)])]
    (locking (:lock e)
      (reset! (:db e) (update @(:db fresh) :state
                              (fn [s] (reduce (fn [s [rel gkey ms]] (assoc-in s [:rels rel gkey :ms] ms)) s kept-ms)))))
    (reset! (:halted h) false)))

;; ── reading through the host ─────────────────────────────────────────────────

(defn read-rows
  "The rows of `rel` whose attributes equal `where`, as the engine would hold them were nothing
   evicted: a keyed read (one that names the group) faults in the streams its group key names; any
   other read is the resident rows with the stored output of every evicted group of `rel` beside
   them. Answers {:ok rows} or the engine's failure — :unavailable while the guard holds derivation
   halted, when nothing is read and nothing faulted in."
  [h rel where]
  (if @(:halted h)
    {:failed {:pos -1 :rel rel :rule :unavailable :why "derivation is halted by the heap guard"}}
  (let [vocab (:vocab h)
        plan (get-in vocab [:plans rel])
        group (if plan (:group plan) [:ws])
        covered (when (every? #(contains? where %) group) (mapv where group))
        away @(:away h)]
    (if covered
      ;; a keyed read names its streams: one not yet known is admitted when its facts come
      (do (name-new! h covered)
          (doseq [s covered :when (and (string? s) (contains? away s))] (fault-in! h s :read))
          (engine/read-rel (:engine h) rel where))
      (let [r (engine/read-rel (:engine h) rel where)]
        (if (:failed r)
          r
          (let [held (get-in @(:db (:engine h)) [:state :rels rel])
                stored (for [{:keys [gkey stream state]} (gs/of-rel (:store h) rel)
                             :when (contains? away stream)
                             :when (not (contains? held gkey))
                             [k row] (if plan (:out state) state)
                             :when (every? (fn [[a v]] (= v (get row a))) where)]
                         [k row])]
            {:ok (into (:ok r) stored)})))))))
