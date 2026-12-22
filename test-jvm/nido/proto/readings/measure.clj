(ns nido.proto.readings.measure
  "R4: the measurements §8 of relational-lib-design.md judges the prototype by, taken on the
   engine ALONE — R3's declaration (`nido.proto.readings.across`) stepped over a copy with the
   bench's posts (each workstream's recipe binding, control's leases at the head), but no oracle,
   no touches check, no stand-in and no per-reading bookkeeping held while the heap is read.

   `measure :home <copy> [:budget-mb n] [:tail n] [:variant no-tiers|jobs-split] [:only items] [:out f]`
   1. Steps the engine to head − tail·5, writes a snapshot (A); to head − tail, writes another (B),
      with each step's cost and allocation by tenth of history, the steps that repaired standing
      apart, and the repair cost of the relations the jobs split moves — the parsed blobs read
      through the host's byte-bounded parse service (`nido.libraries.murmur.parse`) at :budget-mb.
      A snapshot is written as `murmur.store/snapshot!` writes one, its print, read-back check and
      write timed apart.
   2. THE READ STAMPEDE (at head − tail): a subscription server (`murmur.serve`) and 28 subscribers
      to the board rows released at once; how many snapshot builds ran and their CPU; then each of
      the tail's positions published with 28 subscribers for its first half and 1 for its second,
      the server's CPU per step beside the engine's own and the digests it computed (timed on the
      publishing thread); every subscriber applies what it is sent through the portable client and
      its view is checked against the engine's rows. Subscriber 0's messages are written, readable
      by their owner alone, for the babashka check (`nido.proto.readings.bb-client`).
   3. A snapshot at the head (C). EXPLAIN on the largest standing group and on its workstream's
      board row, five times each.
   4. MEMORY at the head: heap after GC with the parse service full and emptied; the service's
      metrics and its charge against the heap it held; the groups each tier reads as cold.
   5. REBUILD PER LANDING: `:pipeline` redefined and rebuilt blue/green on the running engine, first
      with the parse service emptied (a core restarted onto the landing), then warm (as the first
      rebuild left it); then `:board-row` redefined where nothing reads it, :lazy.
   6. COLD START from snapshots A, B and C and with none (the whole log as one batch), the parse
      service emptied before each, reading the snapshot, making the engine and the batch timed apart;
      each checked against the stepped engine's board and standing digests; then, from a copy of C,
      restarts after a landing that redefined `:pipeline` and one that redefined `:ws-state`, and
      under the latter the first read of a cold workstream whose stored groups are under the old key.
   7. On the engine the full rebuild made, the heap each part holds, dropped in turn (`parts`).
   The snapshots are removed at the end, whatever happened. Anything `failures` counts exits 1.
   `:variant no-tiers` points every tier at one that holds no row; `:variant jobs-split` steps R4's
   Jobs split (`rv/jobs-split`), its stamping timed apart. `:only` names the items to run besides
   stepping (stampede, explain, memory, rebuild, cold, parts; `steps` for none).

   Never against a live home: as the bench (`nido.proto.readings.bench/use-home!`)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [nido.core.fold :as fold]
            [nido.core.store :as store]
            [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.serve :as serve]
            [nido.libraries.murmur.store :as mstore]
            [nido.libraries.murmur.trace :as trace]
            [nido.proto.readings.across :as across]
            [nido.proto.readings.bench :as bench]
            [nido.libraries.murmur.parse :as blobcache]
            [nido.proto.readings.fact-select :as fact-select]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.oracle :as oracle]
            [nido.proto.readings.vocab :as rv])
  (:import (java.lang.management ManagementFactory)
           (java.util.concurrent CountDownLatch)))

(def ^:private dist @#'bench/dist)
(def ^:private pct @#'bench/pct)
(def ^:private checked @#'bench/checked)
(def ^:private read-ok @#'bench/read-ok)
(def ^:private read-ok-where @#'bench/read-ok-where)

(def ^:private thread-mx (ManagementFactory/getThreadMXBean))

(defn- cpu-ns
  "CPU this thread has used, in ns."
  ^long []
  (.getCurrentThreadCpuTime thread-mx))

(defn- ms [ns] (when ns (/ (Math/round (/ ns 1e4)) 100.0)))

(defn- load-avg []
  (.getSystemLoadAverage (ManagementFactory/getOperatingSystemMXBean)))

(defn- timed
  "[result wall-ms] of `(f)`."
  [f]
  (let [t (System/nanoTime) r (f)] [r (ms (- (System/nanoTime) t))]))

;; ── the declaration and the engine ───────────────────────────────────────────

(defn- without-tiers
  "`decl` with every tier reading nothing as cold, so every group of a tiered relation stays hot.
   The engine refuses a :broadcast read with no :tier (:broadcast-needs-tier), so a tier is not
   dropped but pointed at one that holds no row: `:standing`'s is one already (`deep/never-cold`);
   `:rebases-owed`'s closed-workstream tier is replaced by `:units-never-cold`."
  [decl]
  (-> decl
      (assoc-in [:derived :units-never-cold]
                {:group [:ws :project] :key [:ws :project] :fn 'nido.proto.readings.deep/never-cold
                 :reads {:units {:rel :open-unit :by [:ws :project] :bounded 256}}})
      (assoc-in [:derived :rebases-owed :tier] :units-never-cold)))

(def blob-readers
  "The relations whose derivations read parsed blobs, as the engine would be told (r3 item 7):
   every R1 fold that parses an entry, the standing and placement group functions, the board row,
   the drain and slice relations, and the selects whose predicate parses an entry. The parse
   service counts any read by a relation not listed as :undeclared."
  #{:ws-status :owed-blocker :blocker-answers :unspent-grants
    :standing-marks :design-premises :standing :pipeline :board-row
    :slice-of :cleared :landing-request :roster :slice-plan :batch-move :drain-mode :slice-position :drain-position})

(defn- posts-for
  "Every change the bench posts into the copy's log (control's leases at the head), position →
   changes."
  [home head]
  (let [leases (let [s (oracle/open-at (str home "/core/core.db") nil)]
                 (try (store/leases s) (finally (store/close s))))]
    (bench/renewal-posts leases head)))

(defn- open-capped
  "The copy's log under `vocab`, capped at the position the atom `cap` holds, with `posts`, and its
   transactions rewritten by the function the atom `stamp` holds (the jobs split's stamping)."
  ([home vocab posts] (open-capped home vocab posts (atom nil)))
  ([home vocab posts stamp]
   (let [cap (atom 0) last-ws (atom nil)
         {:keys [log blobs]} (bench/open-log home vocab cap last-ws (atom posts) (atom nil) (atom []) stamp)]
     {:log log :cap cap :last-ws last-ws :fetch (@#'bench/home-fetch home blobs)})))

(defn- spit-private!
  "Write the file `out` readable by its owner alone (`bench/spit-private!`'s rule), by `write` on a
   writer."
  [out write]
  (@#'bench/spit-private! out "")
  (with-open [w (io/writer out)] (write w)))

(defmacro ^:private with-fetch [fetch & body]
  `(binding [fold/*fetch* ~fetch rv/*fetch* ~fetch group/*undeclared* nil]
     ~@body))

(defn- digest-of [e rel] (client/digest (read-ok e rel)))

;; ── 2. the read stampede ─────────────────────────────────────────────────────

(defn- subscriber!
  "A subscriber thread on `server` to `rel`, released by `go`: it subscribes, then applies every
   message to its view through the portable client until `stop?` and its queue is drained.
   Answers {:thread :result (a promise)}; `record` (an atom or nil) keeps every message it took."
  [server rel ^CountDownLatch go stop? record]
  (let [result (promise)
        subp (promise)
        t (Thread.
           ^Runnable
           (fn []
             (try
               (.await go)
               (let [c0 (cpu-ns)
                     sub (serve/subscribe! server rel {:where {}})
                     sub-cpu (- (cpu-ns) c0)
                     _ (deliver subp sub)]
                 (loop [view {:pos 0 :rows {}} n 0 digests 0 resyncs []]
                   (let [m (serve/take! sub 50)]
                     (cond
                       (and (nil? m) @stop?)
                       (deliver result {:view view :messages n :digests-checked digests :resyncs resyncs
                                        :subscribe-cpu-ms (ms sub-cpu) :cpu-ms (ms (- (cpu-ns) c0))})
                       (nil? m) (recur view n digests resyncs)
                       :else
                       (do (when record (swap! record conj m))
                           (let [r (client/apply-message view m)]
                             (cond
                               (:ok r) (recur (:ok r) (inc n) (cond-> digests (= :digest (:type m)) inc) resyncs)
                               :else (recur view (inc n) digests (conj resyncs r)))))))))
               ;; deliver the subscription too, so nothing waits on one that never came
               (catch Throwable t (deliver subp nil) (deliver result {:threw (str t)})))))]
    (.setDaemon t true)
    (.start t)
    {:thread t :result result :sub subp}))

(defn stampede
  "28 subscribers to `:board-row` released at once on a server over `e` (at its position), then
   the positions up to `target` published one at a time — with all 28 subscribed for the first
   half and one for the second. Answers what the server built and spent, per step, and whether
   every subscriber's view ends as the engine's rows. Subscriber 0's messages go to `msgs-out`."
  [e {:keys [cap]} target msgs-out]
  (let [n 28
        builds (atom []) build-var #'serve/rows-at orig @build-var
        steps (atom []) step-var #'engine/step! orig-step @step-var
        ;; the digests the server computes while publishing, on the publishing thread alone (the
        ;; subscribers' threads digest their own views as they check them)
        publisher (Thread/currentThread)
        digests (atom []) digest-var #'client/digest orig-digest @digest-var
        server (serve/server e {:retain 4096})
        go (CountDownLatch. 1)
        stop? (atom false)
        record (atom [])
        subs (vec (for [i (range n)] (subscriber! server :board-row go stop? (when (zero? i) record))))
        from (get-in (engine/value e) [:state :pos])
        half (+ from (quot (- target from) 2))]
    (with-redefs-fn {build-var (fn [& args]
                                 (let [c (cpu-ns) t (System/nanoTime)
                                       r (apply orig args)]
                                   (swap! builds conj {:cpu (- (cpu-ns) c) :wall (- (System/nanoTime) t)
                                                       :thread (.getName (Thread/currentThread))})
                                   r))
                     step-var (fn [eng]
                                (let [c (cpu-ns) r (orig-step eng)]
                                  (swap! steps conj (- (cpu-ns) c))
                                  r))
                     digest-var (fn [rows]
                                  (if (identical? publisher (Thread/currentThread))
                                    (let [c (cpu-ns) r (orig-digest rows)]
                                      (swap! digests conj (- (cpu-ns) c))
                                      r)
                                    (orig-digest rows)))}
      (fn []
        (.countDown go)
        ;; every subscriber holds its snapshot before anything is published
        (doseq [s subs] (deref (:sub s) 600000 nil))
        (let [snapshot-builds @builds
              _ (reset! builds [])
              per (atom [])
              ;; the board at the half; with no tail to publish (from = target) the half is `from`
              half-digest (atom (digest-of e :board-row))
              publish-failed (atom [])]
          (loop [p from]
            ;; a publish that failed leaves the engine where it was: stop there
            (when (and (< p target) (empty? @publish-failed))
              (when (= p half)
                ;; the second half: subscriber 0 alone stays
                (reset! half-digest (digest-of e :board-row))
                (doseq [s (rest subs)] (some->> @(:sub s) (serve/unsubscribe! server))))
              (reset! cap (inc p))
              (reset! steps [])
              (reset! digests [])
              (let [c (cpu-ns) t (System/nanoTime)
                    pr (serve/publish! server)
                    _ (when (:failed pr) (swap! publish-failed conj {:pos (inc p) :failed (:failed pr)}))
                    total (- (cpu-ns) c)
                    eng (reduce + 0 @steps)
                    dg (reduce + 0 @digests)]
                (swap! per conj {:pos (inc p) :subs (count @(:subs server)) :publish-cpu total :step-cpu eng
                                 :fanout-cpu (- total eng) :digest-cpu dg :digests (count @digests)
                                 :fanout-without-digests (- total eng dg)
                                 :wall (- (System/nanoTime) t)}))
              (recur (inc p))))
          (reset! stop? true)
          (let [results (mapv #(deref (:result %) 600000 {:timeout true}) subs)
                final (read-ok e :board-row)
                final-digest (client/digest final)
                kept (first results)
                by-subs (group-by :subs @per)
                side (fn [rows] {:steps (count rows)
                                 :publish-cpu (dist (map :publish-cpu rows))
                                 :step-cpu (dist (map :step-cpu rows))
                                 :fanout-cpu (dist (map :fanout-cpu rows))
                                 :digest-cpu (dist (map :digest-cpu rows))
                                 :digests (reduce + 0 (map :digests rows))
                                 :fanout-without-digests (dist (map :fanout-without-digests rows))})]
            (spit-private! msgs-out
                           (fn [w]
                             (binding [*out* w *print-length* nil *print-level* nil]
                               (prn {:final-digest final-digest :pos (get-in (engine/value e) [:state :pos])
                                     :messages (count @record)})
                               (doseq [m @record] (prn m)))))
            {:subscribers n :from from :to target :half half
             :publish-failed @publish-failed
             :reached (get-in (engine/value e) [:state :pos])
             :reached-target (= target (get-in (engine/value e) [:state :pos]))
             :snapshot-builds {:count (count snapshot-builds)
                               :cpu-ms (ms (reduce + 0 (map :cpu snapshot-builds)))
                               :wall-ms (dist (map :wall snapshot-builds))
                               :board-rows (count final)}
             :publish {:with-28 (side (get by-subs n []))
                       :with-1 (side (filter #(= 1 (:subs %)) @per))
                       ;; the digests the server computed while publishing, each a full read of the slice
                       :rows-at-during-publish {:count (count @builds)
                                                :cpu-ms (ms (reduce + 0 (map :cpu @builds)))}}
             ;; subscriber 0 ends at the head; the others were unsubscribed at the half
             ;; a view is its rows AND its position: rows that match at a lagging position are not ok
             :subscriber-0-ok (let [v (:view (first results))]
                                (and (= final-digest (some-> v :rows client/digest))
                                     (= (get-in (engine/value e) [:state :pos]) (:pos v))))
             :others-ok-at-half (count (filter #(and (= @half-digest (some-> (:view %) :rows client/digest))
                                                     (= half (get-in % [:view :pos])))
                                               (rest results)))
             :resyncs (frequencies (mapcat #(map (fn [r] (or (:resync r) :malformed)) (:resyncs %)) results))
             :threw (vec (keep :threw results))
             :client-cpu-ms (dist (map #(* 1e6 (or (:cpu-ms %) 0)) results))
             :subscriber-0 {:messages (:messages kept) :digests-checked (:digests-checked kept)}
             :messages-file msgs-out
             :final-digest final-digest}))))))

;; ── 3. explain ───────────────────────────────────────────────────────────────

(defn explain-largest
  "Explain on the standing group whose derivation reads the most rows (the marks about its design
   and those of its footing and its chains), and on its workstream's board row: five runs each."
  [e]
  (let [cites (frequencies (map (juxt :ws :about) (vals (read-ok e :standing-marks))))
        chained (fn [rel] (into {} (map (fn [r] [[(:ws r) (:chain r)] (count (:marks r))])) (vals (read-ok e rel))))
        surveys (chained :baseline-chains) goals (chained :goal-chains)
        footing (read-ok e :design-footing)
        placed (fn [[w _ p g b :as gk]]
                 (+ (count (:rows (get footing gk))) (get surveys [w p] 0) (get goals [w g] 0) (get goals [w b] 0)))
        groups (keys (read-ok e :standing))
        [ws d :as gk] (when (seq groups)
                        (apply max-key (fn [[w ds :as gk]] (+ (get cites [w ds] 0) (placed gk))) groups))
        run (fn [rel k]
              (vec (for [_ (range 5)]
                     (let [[r t] (timed #(trace/explain e rel k))]
                       {:ms t :ok (boolean (:ok r)) :slices (some-> (:ok r) count)
                        :rows-read (some->> (:ok r) vals (map count) (reduce +))
                        :failed (:failed r)}))))]
    (if-not gk
      {:not-exercised "no standing group on this copy"}
    {:standing {:key gk :cites (get cites [ws d] 0) :footing (placed gk)
                :designs (count (filter #(= ws (first %)) groups))
                :runs (run :standing gk)}
     :board-row {:key [ws] :runs (run :board-row [ws])}})))

;; ── 4. memory ────────────────────────────────────────────────────────────────

(defn- tiers
  "Per tiered relation: its groups, those its tier reads as cold, and the hot index entries."
  [e]
  (let [{:keys [vocab state]} (engine/value e)]
    (into {} (for [[rel plan] (:plans vocab) :when (:tier plan)]
               (let [gs (keys (get-in state [:rels rel]))
                     cold (filter #(@#'engine/cold? vocab state plan %) gs)]
                 [rel {:tier (:tier plan) :groups (count gs) :cold (count cold)
                       :hot-entries (reduce + 0 (for [[[r _] m] (:hot state) :when (= r rel)] (reduce + 0 (map count (vals m)))))}])))))

(defn memory
  "Heap at the engine's position with the parse service full and emptied, the service's metrics,
   its charge against the heap it held, and the tiers."
  [e svc]
  ;; what a step repaired since the last write is held until written: written first, so the heap
  ;; is the engine's own
  (when (:store e) (engine/flush! e))
  (let [full (bench/heap-mb)
        m (blobcache/metrics svc)
        _ (blobcache/empty! svc)
        empty (bench/heap-mb)]
    {:heap-mb full :heap-mb-without-parse-service empty
     :parse-service (assoc m :heap-held-mb (- full empty)
                           :charged-mb (/ (Math/round (/ (:charged-bytes m) 10485.76)) 100.0)
                           :charge-over-heap (when (pos? (- full empty))
                                               (/ (Math/round (* 100.0 (/ (/ (:charged-bytes m) 1048576.0) (- full empty)))) 100.0)))
     :tiers (tiers e)
     :groups (fact-select/group-counts e)
     :hot-index-entries (reduce + 0 (for [[_ m] (:hot (:state (engine/value e)))] (reduce + 0 (map count (vals m)))))}))

;; ── 5. rebuild per landing ───────────────────────────────────────────────────

(defn- bump [decl rel version] (assoc-in decl [:derived rel :version] version))

(defn- downstream
  "Every derived relation of `vocab` that reads `rel`, transitively."
  [vocab rel]
  (loop [seen #{} todo [rel]]
    (if-let [r (first todo)]
      (let [rs (remove seen (get-in vocab [:readers r]))]
        (recur (into seen rs) (into (rest todo) rs)))
      seen)))

(defn rebuild-per-landing
  "`:pipeline` redefined and rebuilt blue/green on the running engine (hot, eager), twice: first
   with the parse service emptied — a core restarted onto the landing, its parses gone — then with
   it as that rebuild left it — the running core, whose service holds what the pipeline reads. Then
   `:board-row` redefined where nothing reads it, :lazy — the rebuild and the reads after it. Each
   with the parses it made."
  [e decl fetch svc]
  (let [;; a redefinition that only moves the :version computes the same rows: each rebuild is
        ;; checked against the rows before it
        before-rows {:pipeline (digest-of e :pipeline) :board-row (digest-of e :board-row)}
        same-rows (fn [] {:pipeline (= (:pipeline before-rows) (digest-of e :pipeline))
                          :board-row (= (:board-row before-rows) (digest-of e :board-row))})
        rebuild (fn [version cold?]
                  (when cold? (blobcache/empty! svc))
                  (let [v0 (engine/value e)
                        vocab1 (checked (bump decl :pipeline version))
                        changed (vec (filter #(not= (get-in v0 [:vocab :hashes %]) (get-in vocab1 [:hashes %])) (:order vocab1)))
                        before (blobcache/counts svc)
                        [r t] (with-fetch fetch (timed #(mstore/rebuild! e vocab1)))]
                    {:cache (if cold? :emptied :warm) :ms t :hashes-moved changed
                     :rebuilt (get-in r [:ok :rebuilt]) :failed (:failed r) :parse (blobcache/since svc before)
                     :rows-unchanged (when-not (:failed r) (with-fetch fetch (same-rows)))}))
        cold (rebuild 2 true)
        warm (rebuild 3 false)
        residency? (get-in (engine/value e) [:vocab :residency])
        gates [:gate-ops :gate-needs-left :gate :gate-ask :gate-needs]
        decl2 (-> (bump decl :pipeline 3) (bump :board-row 2) (update :derived #(apply dissoc % gates)))
        vocab2 (checked decl2)
        policies {:board-row {:policy :lazy}}
        v1 (engine/value e)
        [r2 t2] (if residency?
                  ;; a residency refuses a lazy policy: its eviction is how memory is bounded
                  [{:not-applicable "a :residency refuses a :lazy policy"} 0]
                  (with-fetch fetch
                    (timed #(let [r (engine/rebuilt vocab2 policies (:state v1) (get-in v1 [:vocab :hashes]))]
                              (if (:failed r) r (engine/adopt! e {:vocab vocab2 :policies policies :state (:ok r) :expect v1}))))))
        ;; the workstream with the most ledger entries; a log with none has no row to read alone
        ws (some->> (seq (frequencies (map :ws (vals (read-ok e :ledger-index))))) (apply max-key val) key)
        before (blobcache/counts svc)
        [one t-one] (when ws (with-fetch fetch (timed #(engine/read-rel e :board-row {:ws ws}))))
        [all t-all] (with-fetch fetch (timed #(engine/read-rel e :board-row {})))
        [_ t-again] (with-fetch fetch (timed #(engine/read-rel e :board-row {})))]
    {:hot-eager {:redefined :pipeline :cache-emptied cold :cache-warm warm}
     :cold-lazy (if residency? {:not-applicable "a :residency refuses a :lazy policy"}
                {:redefined :board-row :readers-dropped gates :adopt-ms t2 :failed (:failed r2)
                 :first-read-one (if ws
                                   {:ws ws :ms t-one :rows (count (:ok one)) :failed (:failed one)}
                                   {:not-exercised "no ledger entry on this copy"})
                 :first-read-all {:ms t-all :rows (count (:ok all)) :failed (:failed all)
                                  :rows-unchanged (when (:ok all) (= (:board-row before-rows) (client/digest (:ok all))))}
                 :read-all-again {:ms t-again}
                 :parse (blobcache/since svc before)})
     :cannot-be-lazy (str ":pipeline is read by :board-row, so the engine maintains it whatever its policy "
                          "(`maintained-set`): a landing that changes it rebuilds it eagerly")
     :pipeline-downstream (vec (sort (downstream (checked decl) :pipeline)))}))

;; ── 6. cold start ────────────────────────────────────────────────────────────

(defn- private-dirs!
  "Make `dir` and every directory under `root` above it, each readable by its owner alone (the
   snapshots hold a copy's whole state); `root` itself is made too."
  [root dir]
  (let [perms (java.nio.file.attribute.PosixFilePermissions/fromString "rwx------")]
    (doseq [d (take-while some? (iterate #(.getParentFile ^java.io.File %) (io/file dir)))
            :while (.startsWith (.toPath ^java.io.File d) (.toPath (io/file root)))]
      (.mkdirs ^java.io.File d)
      (java.nio.file.Files/setPosixFilePermissions (.toPath ^java.io.File d) perms))))

(defn- snapshot-to!
  "Write the engine's derived state to its per-group store (`engine/flush!`: what a step repaired
   since the last write, each state checked to read back as held) and copy the store as of that cut
   into `dir` (`groups/copy-to!`), for a cold start to read, timing each part:
   {:pos :bytes :flush-ms :copy-ms :ms}."
  [e dir]
  (private-dirs! (.getParent (io/file dir)) dir)
  (let [f (io/file dir "store.db")
        [r t-flush] (timed #(try (engine/flush! e) (catch clojure.lang.ExceptionInfo x {:failed (ex-message x)})))
        [_ t-copy] (timed #(when-not (:failed r) (groups/copy-to! (:store e) (str f))))]
    (cond-> {:pos (get-in (engine/value e) [:state :pos]) :bytes (when (.exists f) (.length f))
             :flush-ms t-flush :copy-ms t-copy :ms (+ t-flush t-copy)}
      (:failed r) (assoc :failed (:failed r)))))

(defn cold-start
  "A cold start over the copy's log to `head`, as `murmur.store/cold-start` makes one — from the
   store copied into `dir` (nil: an empty one, the whole log folded as one batch) — with the parse
   service emptied first (a restarted core holds no parse). Timed whole: reading back what must be
   resident, making the engine and the batch over the tail. Checked against the stepped engine's
   board-row and standing digests — and every other relation `digests` names. Answers
   [result engine fetch], the fetch the engine's log reads blobs through."
  [home vocab posts head dir digests svc split? & [settle?]]
  (blobcache/empty! svc)
  (reset! @#'rv/completed-cache [nil nil])
  (let [stamp (atom nil)
        {:keys [log cap fetch]} (open-capped home vocab posts stamp)
        _ (reset! cap head)
        h0 (bench/heap-mb)
        before (blobcache/counts svc)
        path (if dir (str (io/file dir "store.db")) (str home "-r4-empty-store-" (System/currentTimeMillis) ".db"))
        g (groups/open-store path)
        [r t] (with-fetch fetch (timed #(mstore/cold-start {:log log :vocab vocab :policies {} :store g})))
        e (:ok r)
        ;; R5 item 5: the engine serves as soon as the cut is restored (t); the moved relations are
        ;; rebuilt by whoever takes its lock next — the derivation thread's next step, or a read of
        ;; one, which waits that long (`engine/settle!`)
        [settle-f t-wait] (if (and settle? e) (with-fetch fetch (timed #(engine/settle! e))) [nil 0])
        ;; the first read of a cold workstream whose stored groups are under the old key (:stale),
        ;; before the digest checks below read every relation whole and bring every such key back
        first-cold (when (and settle? e)
                     (let [st (:state (engine/value e))
                           ws (first (sort (filter #(and (string? %) (re-find #"/ws-" %) (contains? (or (:stale st) #{}) %))
                                                   (or (:evicted st) #{}))))]
                       (if ws
                         (let [[x t] (with-fetch fetch (timed #(engine/read-rel e :ws-state {:ws ws})))]
                           {:ws ws :ms t :rows (count (:ok x)) :failed (:failed x)})
                         {:not-exercised "no workstream away and :stale after the rebuild"})))
        ok (some? e)
        agrees (when ok (with-fetch fetch (into (sorted-map) (for [[rel d] digests] [rel (= d (digest-of e rel))]))))]
    (when-not dir (doseq [x ["" "-wal" "-shm"]] (.delete (io/file (str path x)))))
    [{:from (:from r 0) :tail (- head (:from r 0)) :ms t
      :serve-ms t :settled-ms (+ t t-wait) :read-wait-ms t-wait :settle-failed settle-f :first-cold-read first-cold
      :failed (:failed r)
      :resident-after (when ok (let [st (:state (engine/value e))] (count (remove (or (:evicted st) #{}) (keys (:dir st))))))
      :parse (blobcache/since svc before)
      :heap-mb (when ok (- (bench/heap-mb) h0))
      :agrees agrees
      :board-row-agrees (when ok (:board-row agrees))
      :standing-agrees (when ok (:standing agrees))}
     e
     fetch]))

(defn restarts-redefined
  "Restarts after a landing that redefines a relation: from a copy of the head's store (`dir`), a
   cold start under the declaration with `:pipeline`, then `:ws-state`, redefined (its :version
   moved — the code is the same, so its rows must be too), each checked against the stepped
   engine's digests. Each reports when the engine served (:serve-ms), when the rebuilt relations
   answered (:settled-ms) and how long a read of one waited (:read-wait-ms), and the first read of a
   workstream away whose stored groups are under the old key, recomputed as it faults in
   (`cold-start`)."
  [home decl posts head dir digests svc split?]
  (vec
   (for [rel [:pipeline :ws-state]]
     (let [d (str dir "-" (name rel))
           _ (private-dirs! (.getParent (io/file d)) d)
           _ (io/copy (io/file dir "store.db") (io/file d "store.db"))
           vocab (fact-select/checked (bump decl rel 9))
           [r ce] (cold-start home vocab posts head d digests svc split? true)]
       (when ce (reset! (:db ce) nil))
       (doseq [f (reverse (file-seq (io/file d)))] (.delete ^java.io.File f))
       (assoc r :redefined rel :load (load-avg))))))

;; ── 7. what each part of the state holds ─────────────────────────────────────

(defn- stream-class
  "What the stream a group belongs to is, for `parts`: a live workstream, a workstream that does
   not read as live (closed or discarded), a loop (whose progress a live workstream's claim may
   read, `across/claim-progress`), another stream (a journal, a unit of work, a session), or no
   stream (a group keyed otherwise — a project's)."
  [live gk]
  (let [s (first gk)]
    (cond
      (not (string? s)) :no-stream
      (contains? live s) :live
      (str/starts-with? s "loop:") :loop
      (and (str/includes? s "/") (not (str/includes? s ":"))) :ws-not-live
      :else :other-stream)))

(defn parts
  "The heap each part of engine `e`'s state holds, dropped in turn (spends `e`): the parse service;
   the groups of workstreams that do not read as live (closed or discarded) — what no live reading
   reads; the groups of loops (a live claim's progress reads its loop's); of other streams; the
   live derived groups; the indexes and hot sets; then the base relations. Each is a floor (shared
   structure goes with its last holder)."
  [e]
  (let [db (:db e)
        live (set (map :ws (vals (read-ok e :ws-live))))
        claimed (set (map :loop (vals (read-ok e :claim-loop))))
        st (:state @db)
        by-class (group-by (fn [[_ gk]] (stream-class live gk))
                           (for [[rel gs] (:rels st) gk (keys gs)] [rel gk]))
        printed (fn [gs] (quot (reduce + 0 (map (fn [[rel gk]] (count (pr-str (engine/persisted {:rels {rel {gk (get-in st [:rels rel gk])}}})))) gs)) 1048576))
        info (into {} (for [[c gs] by-class] [c {:groups (count gs) :printed-mb (printed gs)}]))
        loops-read (count (filter #(contains? claimed (first (second %))) (:loop by-class)))
        drop! (fn [gs] (swap! db update :state (fn [s] (reduce (fn [s [rel gk]] (update-in s [:rels rel] dissoc gk)) s gs))))
        p0 (bench/heap-mb)
        _ (some-> @rv/parse-service blobcache/empty!)
        b0 (bench/heap-mb)
        _ (drop! (:ws-not-live by-class)) b1 (bench/heap-mb)
        _ (drop! (:loop by-class)) b2 (bench/heap-mb)
        _ (drop! (:other-stream by-class)) b3 (bench/heap-mb)
        _ (swap! db update :state assoc :rels {}) b4 (bench/heap-mb)
        _ (swap! db update :state assoc :idx {} :hot {} :moved {}) b5 (bench/heap-mb)
        _ (swap! db update :state assoc :base {}) b6 (bench/heap-mb)]
    {:heap-mb p0
     :parse-service-mb (- p0 b0)
     :ws-not-live (assoc (:ws-not-live info) :mb (- b0 b1) :evictable true)
     :loops (assoc (:loop info) :mb (- b1 b2) :groups-of-claimed-loops loops-read
                   :note "a live claim reads its loop's progress: not evictable wholesale")
     :other-streams (assoc (:other-stream info) :mb (- b2 b3))
     :live-and-unkeyed-derived (assoc (merge-with + (dissoc (:live info) :printed-mb) (dissoc (:no-stream info) :printed-mb))
                                      :mb (- b3 b4))
     :indexes-hot-moved-mb (- b4 b5)
     :base-mb (- b5 b6)
     :left-mb b6}))

;; ── the run ──────────────────────────────────────────────────────────────────

(defn- by-tenth [acc] (bench/by-tenth-of-history acc))

(defn standing-touching-by-tenth
  "The whole-step cost of the steps that repaired some standing group, by tenth of the log's
   positions: p50, p99 and max — the subset whose cost grows with a workstream's designs."
  [acc]
  (let [n (count (:step-ns acc)) t (max 1 (long (Math/ceil (/ n 10.0))))]
    (vec (map-indexed (fn [i part]
                        (let [st (keep (fn [[ns per-n]] (when (get per-n :standing) ns)) part)]
                          {:tenth i :all (dist (map first part)) :standing-touching (dist st)}))
                      (partition-all t (map vector (:step-ns acc) (:rel-n acc)))))))

(def ^:private split-rels [:ws-state :ws-core :ws-core-part :ws-jobs :board-row :pipeline :standing])

(defn failures
  "What the measurement counts as failed: a snapshot that did not read back, a cold start or a
   full rebuild whose board or standing differs from the stepped engine's or that failed; a
   subscriber whose view is not the engine's, a resync, a throw; an explain that did not answer;
   a rebuild that failed; a parse read by a relation not declared as a blob reader."
  [r]
  (let [cs (concat (get-in r [:cold-start :from-snapshots]) (get-in r [:cold-start :redefined])
                   (some-> (get-in r [:cold-start :full-rebuild]) vector))
        st (:stampede r)]
    (cond-> []
      (some :failed (keep r [:snapshot-a :snapshot-b :snapshot-c])) (conj {:snapshot :failed})
      (some #(or (:failed %) (some false? (vals (:agrees %)))) cs)
      (conj {:cold-start (vec (filter #(or (:failed %) (some false? (vals (:agrees %)))) cs))})
      (and st (seq (:publish-failed st))) (conj {:stampede {:publish-failed (:publish-failed st)}})
      (and st (not (:reached-target st))) (conj {:stampede :target-not-reached})
      (and st (not (:subscriber-0-ok st))) (conj {:stampede :subscriber-0-view})
      (and st (< (:others-ok-at-half st 0) (dec (:subscribers st)))) (conj {:stampede :others-at-half})
      (and st (seq (:resyncs st))) (conj {:stampede {:resyncs (:resyncs st)}})
      (and st (seq (:threw st))) (conj {:stampede {:threw (:threw st)}})
      (some #(not (:ok %)) (mapcat :runs (vals (:explain r)))) (conj {:explain :not-ok})
      (some :failed [(get-in r [:rebuild :hot-eager :cache-emptied]) (get-in r [:rebuild :hot-eager :cache-warm])
                     (get-in r [:rebuild :cold-lazy]) (get-in r [:rebuild :cold-lazy :first-read-one])
                     (get-in r [:rebuild :cold-lazy :first-read-all])])
      (conj {:rebuild :failed})
      ;; a :version bump computes the same rows: a rebuild that changes them is wrong
      (some #(some false? (vals %)) (keep :rows-unchanged [(get-in r [:rebuild :hot-eager :cache-emptied])
                                                           (get-in r [:rebuild :hot-eager :cache-warm])]))
      (conj {:rebuild :rows-changed})
      (false? (get-in r [:rebuild :cold-lazy :first-read-all :rows-unchanged])) (conj {:rebuild :lazy-rows-changed})
      (seq (get-in r [:memory :parse-service :undeclared])) (conj {:parse :undeclared-reads}))))

(defn run
  [{:keys [home out budget-mb tail variant only]}]
  (let [home (bench/use-home! home)
        head (@#'bench/last-pos home)
        count-arg (fn [k v dflt least]
                    (let [n (if (some? v) (parse-long (str v)) dflt)]
                      (when-not (and (int? n) (>= n least))
                        (throw (ex-info (str k " must be a whole number of at least " least ", not " (pr-str v))
                                        {:refused :bad-argument k v})))
                      n))
        tail (count-arg :tail tail 1000 0)
        budget (* 1048576 (count-arg :budget-mb budget-mb 1024 1))
        only (if only (disj (set (map keyword (str/split only #","))) :steps) #{:stampede :explain :memory :rebuild :cold :parts})
        split? (= "jobs-split" variant)
        decl (cond-> across/declaration
               (= "no-tiers" variant) without-tiers
               split? rv/jobs-split
               (= "fact-select" variant) fact-select/fact-select
               (= "l2b" variant) ((constantly @(requiring-resolve 'nido.proto.readings.l2b/declaration))))
        vocab (fact-select/checked decl)
        posts (posts-for home head)
        ;; under L2b the parse service keeps every parse on disk too (F3): a parse evicted from
        ;; memory, or emptied by a restart, is read back rather than parsed again
        svc (blobcache/declare-readers! (blobcache/service budget (when (= "l2b" variant)
                                                                     {:disk (str home "-r4-parse-" (System/currentTimeMillis) ".db")}))
                                        blob-readers)
        _ (reset! rv/parse-service svc)
        _ (bench/empty-entry-caches!)
        _ (reset! rv/stamped {})
        stamp (atom nil) eref (atom nil)
        {:keys [log cap last-ws fetch] :as lg} (open-capped home vocab posts stamp)
        dir (str home "-r4-snapshots-" (System/currentTimeMillis))
        out (or out (str home "-r4-measure.edn"))
        msgs-out (str (str/replace out #"\.edn$" "") "-messages.edn")
        _ (println "measure over" home "head" head "tail" tail "budget" (quot budget 1048576) "MB variant" (or variant "r3")
                   "only" (sort only) "load" (load-avg))
        _ (private-dirs! (.getParent (io/file dir)) dir)
        live (groups/open-store (str dir "/live.db"))
        e (engine/engine {:log log :vocab vocab :policies {} :store live})
        _ (reset! eref e)
        _ (when split?
            (reset! stamp (fn [changes]
                            (let [t (System/nanoTime)
                                  r (rv/stamp-moved-jobs #(engine/fold-accumulator (engine/value @eref) :ws-state [%]) changes)]
                              (swap! rv/stamped update :stamp-ns (fnil + 0) (- (System/nanoTime) t))
                              r))))
        stop-a (max 1 (- head (* 5 tail))) stop-b (max 1 (- head tail))
        acc (atom @#'bench/empty-acc)
        t0 (System/nanoTime)
        res (atom {:home home :head head :tail tail :variant (or variant "r3") :budget-mb (quot budget 1048576)
                   :load-start (load-avg)})
        ;; under a residency the engine is swept every 1,000 positions, outside the timing
        sweep (when (:residency vocab) (fn [p] (when (zero? (mod p 1000)) (engine/sweep! e))))
        step! (fn [target] (with-fetch fetch (swap! acc #(@#'bench/step-to! e cap last-ws target % sweep))))]
    (try
      (step! stop-a)
      (swap! res assoc :snapshot-a (when (:cold only) (snapshot-to! e (str dir "/a"))))
      (step! stop-b)
      (swap! res assoc :snapshot-b (when (:cold only) (snapshot-to! e (str dir "/b"))))
      (when-not (:stampede only) (step! head))
      (let [a @acc]
        ;; stepping alone: the snapshots written between the stops are timed apart
        (swap! res assoc :stepping {:wall-ms (- (ms (- (System/nanoTime) t0))
                                                (reduce + 0 (keep #(get-in @res [% :ms]) [:snapshot-a :snapshot-b])))
                                    :positions (count (:step-ns a))
                                    ;; with the stampede on, the last `tail` positions are stepped by
                                    ;; its publishing (timed there), so these summaries end short of head
                                    :through (if (:stampede only) stop-b head)
                                    :excluded-to-head (when (:stampede only) (- head stop-b))
                                    :step (dist (:step-ns a))
                                    :alloc-mb {:p50 (@#'bench/mb (pct (:alloc a) 0.5)) :p99 (@#'bench/mb (pct (:alloc a) 0.99))}
                                    :by-tenth (by-tenth a)
                                    :standing-touching-by-tenth (standing-touching-by-tenth a)
                                    :standing-span-wide-replay (bench/standing-span-wide a bench/replay-workstream)
                                    :rels (@#'bench/rel-dists a split-rels)
                                    :jobs-stamped-unnamed (when split? (update @rv/stamped :stamp-ns #(some-> % (/ 1e6) Math/round)))
                                    ;; under the jobs split the bench's stamping (`stamp-moved-jobs`,
                                    ;; standing in for the writer) runs inside each timed step: :step,
                                    ;; :alloc-mb and :by-tenth then include it, and are not the engine's alone
                                    :step-includes-bench-stamping (boolean split?)
                                    :load (load-avg)}))
      (reset! acc nil)
      (println "stepped" (dissoc (:stepping @res) :by-tenth :standing-touching-by-tenth :standing-span-wide-replay))
      (when (:stampede only)
        (swap! res assoc :stampede (assoc (with-fetch fetch (stampede e lg head msgs-out)) :load (load-avg)))
        (println "stampede" (:stampede @res)))
      (swap! res assoc :snapshot-c (when (:cold only) (snapshot-to! e (str dir "/c"))))
      (let [digests (cond-> {:board-row (digest-of e :board-row) :standing (digest-of e :standing)
                             :ws-state (digest-of e :ws-state) :ws-core (digest-of e :ws-core)}
                      split? (assoc :ws-jobs (digest-of e :ws-jobs)))]
        (when (:explain only)
          (swap! res assoc :explain (with-fetch fetch (explain-largest e)))
          (println "explain" (:explain @res)))
        (when (:memory only)
          (swap! res assoc :memory (assoc (memory e svc) :load (load-avg)))
          (println "memory" (:memory @res)))
        (when (:rebuild only)
          (swap! res assoc :rebuild (assoc (rebuild-per-landing e decl fetch svc) :load (load-avg)))
          (println "rebuild" (:rebuild @res)))
        ;; the stepped engine is not read again
        (reset! (:db e) nil)
        (let [cold (when (:cold only)
                     (vec (for [[label d] [[:snapshot-c (str dir "/c")] [:snapshot-b (str dir "/b")] [:snapshot-a (str dir "/a")]]]
                            (let [[r ce] (cold-start home vocab posts head d digests svc split?)]
                              (when ce (reset! (:db ce) nil))
                              (println "cold start" label r)
                              (assoc r :from-snapshot label :load (load-avg))))))
              redefined (when (:cold only)
                          (let [rs (restarts-redefined home decl posts head (str dir "/c") digests svc split?)]
                            (println "restarts redefined" rs)
                            rs))
              [full fe] (when (or (:cold only) (:parts only))
                          (cold-start home vocab posts head nil digests svc split?))]
          (swap! res assoc :cold-start (cond-> {:from-snapshots cold :redefined redefined}
                                          full (assoc :full-rebuild (assoc full :from-snapshot :none :load (load-avg)))))
          (println "full rebuild" full)
          (when (and fe (:parts only))
            (swap! res assoc :parts (parts fe))
            (println "parts" (:parts @res)))))
      (finally
        ;; the snapshots and the parse service's disk are the bench's scratch: removed whatever happened
        (blobcache/close-service! svc)
        (when-let [p (:disk-path svc)] (doseq [x ["" "-wal" "-shm"]] (.delete (io/file (str p x)))))
        (let [d (io/file dir)]
          (when (.exists d)
            (doseq [f (reverse (file-seq d))] (.delete ^java.io.File f))))))
    (swap! res assoc :load-end (load-avg) :wall-ms (ms (- (System/nanoTime) t0)))
    (swap! res #(assoc % :failures (failures %)))
    (println "failures:" (if (seq (:failures @res)) (pr-str (:failures @res)) "none"))
    (@#'bench/spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint @res))))
    (println "results written to" out)
    @res))
