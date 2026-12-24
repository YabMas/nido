(ns nido.proto.readings.bounded-props
  "L2a's property checks of the bounded host (`nido.proto.readings.bounded`), on generated logs:
   INCREMENTAL = RECOMPUTE = BATCH, under random eviction, fault-in on read and on write, the idle
   tier's expiry and a group that starts being read.

   A small vocabulary of its own exercises every path the host takes: a per-stream ordered fold
   over the pass-through `:fact`; a fold over a base relation read only as operations (its rows
   dropped after each step); a group function over a base relation whose rows are kept (and so
   evicted and restored); a select and a join across streams — a workstream's claim names a loop,
   so a loop is read only once some claim names it, and the join, keyed by the loop but read by the
   workstream, may not be evicted (pinned); a project-wide fold no stream owns, and one that keeps
   its rows (whose input, sliced by project, is pinned); and a broadcast
   under a tier, whose group may go cold only when its tier reads it so.

   Each seed generates a log, steps the host over it with random acts between steps — evicting a
   random set of resident streams, sweeping the tiers (an idle tier of 12 h of the log's clock),
   reading one group by key (fault-in on read), admitting the operator stream by name (a predicate
   newly admitting a key, a stream read by key before its first fact), and on every other seed, whose store is written as a snapshot every 10
   positions, halting and restarting from the store (the guard's drop) — and at every 20th position compares every relation, read through the
   host as if nothing were evicted, with a plain engine batched over the log's prefix restricted to
   the streams it must read by then — read off the log alone, never the host: the kinds read, the
   operator stream once admitted, and every loop a claim has named (before its first fact or
   after). At the end it also steps a plain engine over the same
   restricted log and compares it with the batch. A seed passes when every comparison agrees and
   every path was taken at least once over the seeds (`run`)."
  (:require [clojure.string :as str]
            [nido.core.streams :as streams]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.bounded :as b]
            [nido.proto.readings.groupstore :as gs]))

;; ── the vocabulary ───────────────────────────────────────────────────────────

(def ^:private stream-key {:ws :string :tx :int :i :int :f :keyword})

(def families
  {:ev {:kind :keyword :n :int}
   :claim {:loop :string}
   :life {:how :keyword}
   :loop-ended {:status :keyword}
   :main {:project :string :commit :int}
   :note {:text :string}})

(defn project-of [ws]
  (second (re-find #"^(?:[a-z]+:)?([a-z]+)" ws)))

(defn tx-order [row] [(:tx row) (:i row)])

(defn st-add [acc row]
  (let [acc (or acc {:count 0 :sum 0})]
    (case (:f row)
      :ev (-> acc (update :count inc) (update :sum + (:n row)) (assoc :last (:kind row)))
      :claim (assoc acc :loop (:loop row))
      :life (assoc acc :closed (= :closed (:how row)))
      :loop-ended (assoc acc :ended true)
      :note (update acc :notes (fnil inc 0))
      :main (update acc :mains (fnil inc 0))
      acc)))

(defn st-extract [acc [ws]] (when acc (assoc acc :ws ws :project (project-of ws))))

(defn count-add [acc row] (+ acc (:n row)))
(defn count-extract [acc [ws]] {:ws ws :total acc})

(defn notes-row [{:keys [ws]} {:keys [n]}]
  [{:ws ws :notes (vec (sort (map :text (vals n))))}])

(defn claiming? [row] (some? (:loop row)))

(defn loop-sum [{:keys [ws]} {:keys [s]}]
  (for [r (vals s)] {:ws ws :total (:sum r) :ended (boolean (:ended r))}))

(defn main-add [acc row] (max (or acc 0) (:commit row)))
(defn main-extract [acc [p]] {:project p :commit acc})

(defn top-add
  "A project's three newest main commits by position, from the rows the fold keeps (:needs-rows)."
  [_ _ ms]
  (vec (take 3 (map :commit (reverse (vals ms))))))

(defn top-extract [acc [p]] (when (seq acc) {:project p :top acc}))

(defn main-log
  "Every main commit of a project, by position: a group function over the kept base rows."
  [{:keys [project]} {:keys [m]}]
  [{:project project :commits (mapv :commit (sort-by tx-order (vals m)))}])

(defn closed-row [{:keys [ws project]} {:keys [s]}]
  (for [r (vals s) :when (:closed r)] {:ws ws :project project}))

(defn rebase-row [{:keys [ws project]} {:keys [s main]}]
  (for [r (vals s) :when (not (:closed r))]
    {:ws ws :project project :behind (- (or (:commit (first (vals main))) 0) (:sum r))}))

(defn board-row [{:keys [ws]} {:keys [s p n]}]
  (when-let [r (first (vals s))]
    [{:ws ws :count (:count r) :progress (vec (sort (map #(or (:total %) -1) (vals p))))
      :notes (count (:notes (first (vals n))))}]))

(def declaration
  {:base (assoc (update-vals families (fn [a] {:key [:ws :tx :i] :attrs (merge stream-key a) :append-only true}))
                :tx-meta {:key [:cmd] :attrs {:cmd :string :tx :int :ws :string :at [:maybe :int]} :append-only true})
   :derived
   {:fact {:union (vec (sort (keys families))) :key [:ws :tx :i]}
    :st {:group [:ws] :key [:ws] :reads {:f {:rel :fact}}
         :fold {:init nil :add `st-add :extract `st-extract :order `tx-order}}
    :ev-count {:group [:ws] :key [:ws] :reads {:e {:rel :ev}}
               :fold {:init 0 :add `count-add :extract `count-extract}}
    :notes {:group [:ws] :key [:ws] :fn `notes-row :reads {:n {:rel :note :bounded 1000}}}
    :claims {:select {:from :st :where `claiming?}}
    :loop-sum {:group [:ws] :key [:ws] :fn `loop-sum :reads {:s {:rel :st :bounded 1}}}
    :claim-progress {:join {:left :claims :right :loop-sum :on [[:loop :ws]] :bounded {:left 64}}
                     :key [:ws :loop]}
    :proj-main {:group [:project] :key [:project] :reads {:m {:rel :main :by [:project] :on [:project]}}
                :fold {:init nil :add `main-add :extract `main-extract}}
    :top-commits {:group [:project] :key [:project] :reads {:m {:rel :main :by [:project] :on [:project]}}
                  :fold {:init [] :add `top-add :retract `top-add :extract `top-extract :needs-rows true
                         :order `tx-order}}
    :main-log {:group [:project] :key [:project] :fn `main-log
               :reads {:m {:rel :main :by [:project] :on [:project] :bounded 100000}}}
    :closed-tier {:group [:ws :project] :key [:ws :project] :fn `closed-row
                  :reads {:s {:rel :st :by [:ws :project] :on [:ws :project] :bounded 1}}}
    :rebase {:group [:ws :project] :key [:ws :project] :fn `rebase-row :tier :closed-tier
             :reads {:s {:rel :st :by [:ws :project] :on [:ws :project] :bounded 1}
                     :main {:rel :proj-main :by [:project] :on [:project] :broadcast true :bounded 1}}}
    :board {:group [:ws] :key [:ws] :fn `board-row
            :reads {:s {:rel :st :bounded 1} :p {:rel :claim-progress :bounded 64} :n {:rel :notes :bounded 1}}}}})

(defn- kind-read?
  "This vocabulary's own admission: workstreams and journals."
  [ws]
  (contains? #{:workstream :journal} (streams/kind ws)))

(defn end-fact [f row]
  (case f
    :life (case (:how row) :closed :end :reopened :reopen nil)
    :loop-ended :end
    nil))

(def compared
  "The derived relations compared: every one but the union the host replaces."
  [:st :ev-count :notes :claims :loop-sum :claim-progress :proj-main :top-commits :main-log :closed-tier :rebase :board])

;; ── generating a log ─────────────────────────────────────────────────────────

(def ^:private wss (vec (concat (for [i (range 8)] (str "p/ws-" i)) (for [i (range 4)] (str "q/ws-" i)))))
(def ^:private loops (vec (for [p ["p" "q"] i (range 3)] (str "loop:" p "/l" i))))
(def ^:private journals ["journal:p" "journal:q"])
(def ^:private operator "operator:clutch")
(def ^:private late "operator:late")

(defn- gen-fact [^java.util.Random r]
  (let [pick (fn [v] (nth v (.nextInt r (count v))))
        x (.nextInt r 100)]
    (cond
      (< x 45) [(pick (conj (into wss loops) operator)) :ev {:kind (pick [:a :b :c]) :n (.nextInt r 10)}]
      (< x 55) [(pick wss) :claim {:loop (pick loops)}]
      (< x 63) [(pick wss) :life {:how (pick [:closed :closed :reopened])}]
      (< x 68) [(pick loops) :loop-ended {:status :done}]
      (< x 78) [(pick journals) :main {:project (pick ["p" "q"]) :commit (.nextInt r 1000)}]
      :else [(pick (into wss loops)) :note {:text (str "t" (.nextInt r 50))}])))

(defn generate
  "`n` transactions of 1–3 facts each, with a clock moving 0–3 h a transaction: [pos changes]."
  [seed n]
  (let [r (java.util.Random. seed)]
    (loop [pos 1 at 1000000000000 out []]
      (if (> pos n)
        out
        (let [facts (cond-> (vec (repeatedly (inc (.nextInt r 3)) #(gen-fact r)))
                      ;; a stream read by key before its first fact, which comes later
                      (and (> pos (quot n 4)) (< (.nextInt r 10) 2))
                      (conj [late :ev {:kind :a :n (.nextInt r 10)}]))
              at (+ at (* 60000 (.nextInt r 180)))
              changes (into [{:op :assert :rel :tx-meta :key [(str "c" pos)]
                              :row {:cmd (str "c" pos) :tx pos :ws (ffirst facts) :at at}}]
                            (map-indexed (fn [i [ws f row]]
                                           {:op :assert :rel f :key [ws pos i]
                                            :row (merge row {:ws ws :tx pos :i i :f f})}))
                            facts)]
          (recur (inc pos) at (conj out [pos changes])))))))

;; ── the reference ────────────────────────────────────────────────────────────

(defn- restricted
  "The transactions `txs` up to `pos` with only the facts of streams `read?` admits."
  [txs pos read?]
  (for [[p cs] txs :when (<= p pos)]
    [p (filterv #(or (= :tx-meta (:rel %)) (read? (get-in % [:row :ws]))) cs)]))

(defn- mem-log [vocab txs]
  (let [lg (mlog/in-memory vocab)]
    (doseq [[_ cs] txs] (mlog/append! lg cs))
    lg))

(defn- all-rows [e rel] (:ok (engine/read-rel e rel {})))

(defn- reference
  "Every compared relation's rows from a plain engine over `txs` up to `pos`, restricted, made as one
   batch, or stepped when `stepped?`."
  [vocab txs pos read? stepped?]
  (let [e (engine/engine {:log (mem-log vocab (restricted txs pos read?)) :vocab vocab :policies {}})
        r (if stepped? (engine/step! e) (engine/batch! e))]
    (when (:failed r) (throw (ex-info "the reference failed" {:failed (:failed r)})))
    (into {} (for [rel compared] [rel (all-rows e rel)]))))

;; ── one seed ─────────────────────────────────────────────────────────────────

(defn- checked [decl]
  (let [r (mv/vocabulary decl)] (or (:ok r) (throw (ex-info "refused" r)))))

(defn run-seed
  "Step the host over seed `seed`'s log of `n` transactions with random acts, comparing at every
   20th position and at the end. Answers the disagreements and what the host did."
  [seed n dir]
  (let [txs (generate seed n)
        plain (checked declaration)
        vocab (checked (b/pass-through declaration families))
        db (str dir "/log-" seed ".db")
        _ (doseq [s ["" "-wal" "-shm"]] (.delete (java.io.File. (str db s))))
        wlog (mlog/open db plain)
        _ (doseq [[_ cs] txs] (let [r (mlog/append! wlog cs)] (when (:failed r) (throw (ex-info "append" r)))))
        _ (mlog/close! wlog)
        rlog (mlog/open db plain {:read-only true})
        cap (atom 0)
        raw (assoc-in rlog [:storage :read]
                      (let [rd (get-in rlog [:storage :read])]
                        (fn [from limit] (let [m (- @cap from)] (if (pos? m) (rd from (if limit (min limit m) m)) [])))))
        store (gs/open (str dir "/store-" seed ".db"))
        snapshot? (even? seed)
        h (b/host {:raw-log raw :vocab vocab :store store :read? kind-read? :snapshot? snapshot?
                   :idle-ms (* 12 3600000) :db-path db :families families :end-fact end-fact})
        r (java.util.Random. (+ 7919 seed))
        disagreements (atom [])
        compared-at (atom [])
        acts (atom {})
        ;; what the host must read, from the log alone: the kinds it reads, the operator stream
        ;; once admitted, and every loop some read workstream's claim has named by then
        read-at (fn [pos]
                  (let [named (set (for [[p cs] txs :when (<= p pos) c cs
                                         :when (= :claim (:rel c))]
                                     (get-in c [:row :loop])))
                        op? (>= pos (quot n 2))]
                    (fn [ws] (or (kind-read? ws)
                                 (= late ws)
                                 (contains? named ws)
                                 (and op? (= operator ws))))))
        compare! (fn [pos]
                   (let [ref (reference plain txs pos (read-at pos) false)]
                     (swap! compared-at conj pos)
                     (doseq [rel compared
                             :let [got (b/read-rows h rel {})]]
                       (cond
                         (:failed got) (swap! disagreements conj {:pos pos :rel rel :failed (:failed got)})
                         (not= (:ok got) (get ref rel))
                         (swap! disagreements conj {:pos pos :rel rel
                                                    :only-host (vec (take 3 (remove (set (get ref rel)) (:ok got))))
                                                    :only-ref (vec (take 3 (remove (set (:ok got)) (get ref rel))))})))))]
    (try
      (doseq [[pos _] txs]
        ;; the whole log readable: the host must still step exactly one transaction
        (reset! cap n)
        (when (= 1 pos)
          ;; a keyed read of a stream before its first fact: it is read from then on
          (b/read-rows h :st {:ws late}))
        (b/step! h)
        (when (not= pos (get-in @(:db (:engine h)) [:state :pos]))
          (swap! disagreements conj {:pos pos :stepped-to (get-in @(:db (:engine h)) [:state :pos])}))
        (let [x (.nextInt r 100)
              resident (vec (sort (for [[ws {:keys [st]}] @(:dir h) :when (= :resident st)] ws)))]
          (cond
            (and (< x 12) (seq resident))
            (do (swap! acts update :evict-random (fnil inc 0))
                (b/evict! h (set (repeatedly (inc (.nextInt r 3)) #(nth resident (.nextInt r (count resident)))))))
            (< x 20) (do (swap! acts update :sweep (fnil inc 0)) (b/evict-due! h))
            ;; halted and restarted from the store at the last flush, then caught up
            (and snapshot? (< x 33) (>= x 30) (pos? @(:flushed h)))
            (do (swap! acts update :restart (fnil inc 0))
                (b/drop-all! h)
                ;; halted: a read is refused, and faults nothing in
                (let [r (b/read-rows h :board {:ws (first wss)})]
                  (when-not (= :unavailable (get-in r [:failed :rule]))
                    (swap! disagreements conj {:pos pos :read-while-halted r})))
                (b/restart! h @(:flushed h))
                (while (< (get-in @(:db (:engine h)) [:state :pos]) pos) (b/step! h)))
            (< x 30) (let [ws (nth wss (.nextInt r (count wss)))
                           rel (nth [:st :board :notes :loop-sum :ev-count] (.nextInt r 5))]
                       (swap! acts update :keyed-read (fnil inc 0))
                       (b/read-rows h rel {:ws ws}))
            :else nil))
        (when (= pos (quot n 2))
          (swap! acts update :admit (fnil inc 0))
          (b/admit! h operator))
        (when (and snapshot? (zero? (mod pos 10)))
          (b/flush! h))
        (when (zero? (mod pos 20)) (compare! pos)))
      (compare! n)
      ;; incremental = batch on the plain engine too
      (let [inc-ref (reference plain txs n (read-at n) true)
            batch-ref (reference plain txs n (read-at n) false)]
        (when (not= inc-ref batch-ref)
          (swap! disagreements conj {:pos n :plain :stepped-differs-from-batch})))
      {:seed seed :n n :disagreements @disagreements :compared (count @compared-at)
       :acts @acts :stats (merge @(:stats h) (select-keys @acts [:restart])) :directory (b/directory-stats h) :store @(:stats store)}
      (finally
        (mlog/close! rlog)
        (gs/close! store)))))

(defn run
  "Seeds 1..`seeds` of `n` transactions each. Fails (answers :ok false) on any disagreement, or
   when some path — eviction, fault-in on write, on read and during a step, a recompute, a pin, an
   idle or end-fact eviction — was never taken over the seeds."
  [{:keys [seeds n dir] :or {seeds 20 n 400 dir "/tmp/mr0/l2a-props"}}]
  (.mkdirs (java.io.File. ^String dir))
  (let [rs (vec (for [s (range 1 (inc seeds))] (run-seed s n dir)))
        total (apply merge-with + (map :stats rs))
        paths [:evicted :evicted-ended :evicted-idle :fault-in-write :fault-in-read :fault-in-step :recomputed :pinned :restart]
        untaken (vec (filter #(zero? (get total % 0)) paths))
        bad (vec (filter (comp seq :disagreements) rs))]
    {:ok (and (empty? bad) (empty? untaken))
     :seeds seeds :n n
     :comparisons (reduce + (map :compared rs))
     :totals total
     :untaken untaken
     :failed (mapv #(select-keys % [:seed :disagreements]) bad)}))
