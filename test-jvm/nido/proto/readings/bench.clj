(ns nido.proto.readings.bench
  "The readings bench (R1–R4): Murmur stepped over a read-only copy of a clutch's log, its
   derived readings compared with today's functions over the same copy.

   R4 adds, to `run`: step cost and allocation by tenth of history, the replay of one workstream
   and its loops (`replay-cost`), standing's span-wide repairs (`standing-span-wide`), `:variant
   jobs-split` (Jobs as rows of their own, `rv/jobs-split`, checked by the exhaustive touches check
   over every Job) and `:renewals simulated` (`simulated-renewals`). `measure` runs the engine alone
   (`nido.proto.readings.measure`) and `holds` the start-failure holds (`nido.proto.readings.holds`).

   `run :home <copy> [:at <pos> …] [:out <file>]`
   1. Step 1 — the engine over nido's vocabulary with every stream derived (`rv/every-stream`), to
      the head: wall time, per-position cost, heap after GC, whether its snapshot is representable, and
      its :ws-state accumulator against `nido.core.store/state` for every stream.
   2. Step 2 — the R1 slice (`nido.proto.readings.vocab`) read through the discard rule, the R2
      readings (`nido.proto.readings.deep`: standing per design, `pipeline/of` and `status`, the
      board row) and the R3 readings across groups (`nido.proto.readings.across`: the recipe
      binding, drain ↔ slice, loop progress, main → open units, the review lease, project gates),
      with the facts the log does not hold posted into it — control's renewals at the head
      (`renewal-posts`) — and the bench standing in for control:
      once the log's clock passes a held claim's due-at, it posts the lapse. Stepped one position
      at a time with the cost of each relation's repairs; compared at each sampled position, at the
      head, and wherever a reading the samples never saw derive anything first derived a value
      (`exercised`), with today's readings over the whole store (`nido.proto.readings.oracle`), every
      disagreement classified (`classify`). At each sampled position every aspect of every stream's
      state is extracted again and compared with what the engine holds (`touches-sound`) — and after
      every step each aspect the step's facts did not name — and at the head the claims the engine
      holds against control's leases, by workstream and loop (`lease-at-head`; control's until is
      posted as a renewal, so the due-at itself is not checked). Every input a group function read
      that its declaration does not name is listed (:engine-undeclared) and fails the run, but for
      a known exception (`group/known-exception`, named in the row); so is every cross-stream
      read the oracle's functions made, with the relation that declares it, listed.
   Writes every number and every disagreement as EDN to :out (default <copy>/../<name>-r3.edn),
   readable by its owner alone, with what `failures` counts under :failures; a run with any exits 1.
   A reading neither side ever derives a value for is reported as :not-exercised, not failed. The
   shims see core requests and `replica/observed` reads only; a reading that reads a file directly
   is not seen, and both sides read the copy's home. A copy whose log is empty is refused, and a refusal exits 2; a run that breaks
   exits 3.

   `repl [port] [:home <copy>]` serves a socket REPL on the bench's classpath, for development,
   held apart from every live home as `run` is: every core request is answered in the process, and
   the home it reads is the copy named — or, until `(use-home! <copy>)` names one, none.

   Never run against a live home: a home inside ~/.nido, the machine directory or a registered
   clutch's home is refused (`oracle/refuse-live-home!`), the copy is opened read-only, every core
   request is answered in this process (`client/use-local!`), and the home the readings read is
   the copy (`nido.platform.core/nido-root`, the seam tests redirect)."
  (:require [clojure.core.server :as server]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [nido.coordinator.record.entry]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.fold :as fold]
            [nido.core.store :as store]
            [nido.core.path :as path]
            [nido.core.vocab :as cv]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.store :as mstore]
            [nido.libraries.murmur.vocab :as mv]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.coordinator.record.workstream :as ws]
            [nido.proto.readings.across :as across]
            [nido.libraries.murmur.parse :as blobcache]
            [nido.proto.readings.deep :as deep]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.oracle :as oracle]
            [nido.proto.readings.vocab :as rv])
  (:import (java.lang.management ManagementFactory)))

;; ── measuring ────────────────────────────────────────────────────────────────

(defn heap-mb
  "Heap in use after three full collections, in MB."
  []
  (let [r (Runtime/getRuntime)]
    (dotimes [_ 3] (System/gc) (Thread/sleep 100))
    (quot (- (.totalMemory r) (.freeMemory r)) 1048576)))

(def ^:private thread-mx (ManagementFactory/getThreadMXBean))

(defn- allocated
  "Bytes this thread has allocated so far."
  ^long []
  (.getThreadAllocatedBytes ^com.sun.management.ThreadMXBean thread-mx (.getId (Thread/currentThread))))

(defn- pct
  "The `p`th percentile of the numbers `xs`, or nil when there are none."
  [xs p]
  (when (seq xs)
    (let [v (vec (sort xs))]
      (nth v (min (dec (count v)) (int (Math/floor (* p (count v)))))))))

(defn- dist
  "p50, p99, max and count of `xs` (ns), in ms."
  [xs]
  (let [ms #(some-> % (/ 1e6) (* 1000) Math/round (/ 1000.0))]
    {:n (count xs) :p50 (ms (pct xs 0.5)) :p99 (ms (pct xs 0.99)) :max (ms (when (seq xs) (apply max xs)))
     :total-ms (ms (reduce + 0 xs))}))

;; ── the copy ─────────────────────────────────────────────────────────────────

(defn- checked [decl]
  (let [r (mv/vocabulary decl)]
    (or (:ok r) (throw (ex-info (str "the vocabulary is refused: " (pr-str r)) r)))))

(defn open-log
  "The copy's log, read-only, with its reads capped at the position `cap` holds, and the ws of
   the newest transaction read kept in `last-ws`. `posts` (an atom of position → changes) holds
   changes to base relations the bench declares and the log does not hold — the recipe bindings,
   control's renewals, the stand-in's lapses — each read as part of the transaction at its
   position. `stamp` (an atom of a function of a transaction's changes, or nil) rewrites each
   transaction's changes as it is read: R4's jobs split stamps the facts that move Jobs unnamed. `clock` keeps the newest commit time a transaction read names (its :tx-meta's :at),
   and `last-tx` the changes of the newest one read."
  ([home vocab cap last-ws] (open-log home vocab cap last-ws (atom {}) (atom nil) (atom [])))
  ([home vocab cap last-ws posts clock last-tx] (open-log home vocab cap last-ws posts clock last-tx (atom nil)))
  ([home vocab cap last-ws posts clock last-tx stamp]
  (let [blobs (blob/directory (str home "/core/blobs") {:root home})
        lg (mlog/open (str home "/core/murmur.db") vocab {:read-only true :blobs blobs})
        read (get-in lg [:storage :read])
        capped (fn [from limit]
                 (let [c @cap
                       n (- c from)]
                   (if (pos? n)
                     (let [ps @posts
                           st @stamp
                           txs (mapv #(cond-> (if-let [extra (get ps (:pos %))] (update % :changes into extra) %)
                                        st (update :changes st))
                                     (read from (if limit (min limit n) n)))]
                       (when-let [tx (peek txs)]
                         (reset! last-ws (some #(get-in % [:row :ws]) (:changes tx)))
                         (reset! last-tx (:changes tx))
                         (when-let [at (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) (:changes tx))]
                           (reset! clock at)))
                       txs)
                     [])))]
    {:log (assoc-in lg [:storage :read] capped) :blobs blobs :raw lg})))

(defn- scan-log
  "Every transaction of the copy's log up to `head`, handed to `f` in order — read once, raw."
  [home head f]
  (let [lg (mlog/open (str home "/core/murmur.db") (checked cv/declaration) {:read-only true})
        read (get-in lg [:storage :read])]
    (try
      (loop [from 0]
        (when (< from head)
          (let [txs (read from (min 4096 (- head from)))]
            (run! f txs)
            (when (seq txs) (recur (:pos (peek txs)))))))
      (finally (mlog/close! lg)))))

(defn bindings-in-log
  "How many recipe bindings the copy's log holds (the writer's `:recipe-bound` facts), by how each
   came to be bound: {:opened n :activated n :backfill n}. A copy taken before the writer recorded
   them holds none: every workstream is then bound to nothing, unplaceable on both sides alike."
  [home head]
  (let [out (volatile! {})]
    (scan-log home head
              (fn [{:keys [changes]}]
                (doseq [{:keys [rel row]} changes :when (= :recipe-bound rel)]
                  (vswap! out update (:by row) (fnil inc 0)))))
    @out))

(defn renewal-posts
  "Control's leases at the copy's head (`store/leases`, read from its control.db) as :lease-renewal
   changes posted into the head transaction: the log holds no renewal, and control keeps only the
   newest lease of each workstream, so the renewals are known at the head alone."
  [leases head]
  {head (vec (map-indexed (fn [i [ws {:keys [loop until]}]]
                            {:op :assert :rel :lease-renewal :key [ws head (+ 1000000 i)]
                             :row {:ws ws :tx head :i (+ 1000000 i) :f :lease-renewal :loop loop :until until}})
                          (sort-by key leases)))})

(defn- home-fetch
  "How the store of the copy at `home` reads a blob's value (`store/fetcher`): whole, its paths
   resolved under `home` — so an entry parses here exactly when it parses there. The fetch names
   its home (metadata :home), which the parse caches key by (`rv/parsed`). Taken after `use-home!`,
   which sets the copy's rehomer."
  [home blobs]
  (with-meta (@#'store/fetcher {:blobs blobs :home home :rehome (clutch/rehomer)}) {:home home}))

(defn- last-pos
  "The position of the copy's newest transaction. Refuses a copy whose log holds none: there is
   nothing to step, and nothing to compare."
  [home]
  (let [lg (mlog/open (str home "/core/murmur.db") (checked cv/declaration) {:read-only true})
        pos (try ((get-in lg [:storage :last])) (finally (mlog/close! lg)))]
    (or (when (pos? (or pos 0)) pos)
        (throw (ex-info (str "refusing to bench " home ": its log holds no transaction, so there is "
                             "nothing to step or compare")
                        {:refused :empty-log :home home})))))

;; ── stepping ─────────────────────────────────────────────────────────────────

(def ^:private repair-var #'nido.libraries.murmur.engine/repair)

(defn- step-to!
  "Step `e` one position at a time up to `target`, recording into `acc` each position's wall ns,
   allocated bytes, ws, and each relation's repair ns, and calling `after` (when given) with each
   position stepped to, outside the timing. Answers acc; throws on a failed step."
  ([e cap last-ws target acc] (step-to! e cap last-ws target acc nil))
  ([e cap last-ws target acc after]
  (let [orig @repair-var
        per (volatile! {})
        per-n (volatile! {})]
    (with-redefs-fn {repair-var (fn [vocab state pos rel plan gkey ops]
                                  (let [t (System/nanoTime)
                                        r (orig vocab state pos rel plan gkey ops)]
                                    (vswap! per update rel (fnil + 0) (- (System/nanoTime) t))
                                    (vswap! per-n update rel (fnil inc 0))
                                    r))}
      (fn []
        (loop [acc acc]
          (let [pos (get-in (engine/value e) [:state :pos])]
            (if (>= pos target)
              acc
              (do (reset! cap (inc pos))
                  (vreset! per {})
                  (vreset! per-n {})
                  (let [a0 (allocated) t0 (System/nanoTime)
                        r (engine/step! e)
                        t (- (System/nanoTime) t0) a (- (allocated) a0)]
                    (when-let [f (:failed r)]
                      (throw (ex-info (str "the engine failed at " (:pos f) ": " (:why f)) {:failure f})))
                    (when after (after (inc pos)))
                    (recur (-> acc
                               (update :step-ns conj t)
                               (update :alloc conj a)
                               (update :ws conj @last-ws)
                               (update :rel-ns conj @per)
                               (update :rel-n conj @per-n)))))))))))))

(def ^:private empty-acc {:step-ns [] :alloc [] :ws [] :rel-ns [] :rel-n []})

(defn- rel-dists [acc rels]
  (into {} (for [rel rels]
             [rel (dist (keep #(get % rel) (:rel-ns acc)))])))

(defn- representable
  "Per derived relation: how many groups of the persisted state do not read back as held."
  [e]
  (let [rb? @#'mstore/reads-back? pr* @#'mstore/printed
        p (engine/persisted (:state (engine/value e)))]
    (into {} (for [[rel groups] (:rels p)]
               [rel {:groups (count groups)
                     :unrepresentable (count (remove (fn [[_ v]] (rb? v (pr* v))) groups))}]))))

;; ── step 1: the engine over nido's vocabulary as declared ────────────────────

(defn- leaf-diffs [a b path]
  (cond
    (= a b) nil
    (and (map? a) (map? b) (not (record? a)))
    (mapcat (fn [k] (leaf-diffs (get a k ::absent) (get b k ::absent) (conj path k)))
            (distinct (concat (keys a) (keys b))))
    (and (sequential? a) (sequential? b) (= (count a) (count b)))
    (mapcat (fn [i x y] (leaf-diffs x y (conj path i))) (range) a b)
    :else [[path a b]]))

(defn- resolved
  "The engine's value `a`, which it holds as the log keeps it, read as the store reads it under
   `home`: a string through the vocabulary's path resolver (`path/path-under`), then every
   {:home-relative …} and rehomed path through `clutch/resolve-home-refs` — the store's `readable`."
  [home rehome a]
  (clutch/resolve-home-refs home (if (string? a) (path/path-under {:home home} a) a) rehome))

(defn- path-diff?
  "Whether a leaf disagreement is only a path the store resolved under the copy's home and the
   engine holds as the log keeps it: the engine's value, resolved as the store resolves it, is the
   store's. Anything else is a real disagreement."
  [home rehome [_ a b]]
  (and (or (string? a) (map? a)) (= b (resolved home rehome a))))

(def ^:private control-only-streams
  "Streams the store builds from control.db and the log holds nothing of."
  #{"core:sources"})

(defn- control-only?
  "Whether stream `k`'s disagreement `ds` (leaf diffs, engine against store) is only what control.db
   adds: `k` is a control-only stream, the engine holds no state for it, and the store's state is
   the empty state but for the `:running-sources` control keeps. Anything else is a real
   disagreement."
  [k ds]
  (boolean (and (control-only-streams k)
                (= 1 (count ds))
                (let [[path a b] (first ds)]
                  (and (= [] path) (nil? a) (map? b)
                       (= d/empty-state (dissoc b :running-sources)))))))

(defn- generic-path [path] (mapv #(if (or (string? %) (number? %)) '_ %) path))

(defn step-1
  "The engine over nido's vocabulary, every stream derived (`rv/every-stream`), on the copy at `home`, to the head, against the
   store's states."
  [home head]
  (let [vocab (checked rv/every-stream)
        cap (atom 0) last-ws (atom nil)
        {:keys [log blobs]} (open-log home vocab cap last-ws)
        _ (println "step 1: heap before" (heap-mb) "MB")
        e (engine/engine {:log log :vocab vocab :policies {}})
        t0 (System/nanoTime)
        acc (binding [fold/*fetch* (home-fetch home blobs)] (step-to! e cap last-ws head empty-acc))
        wall (/ (- (System/nanoTime) t0) 1e6)
        heap (heap-mb)
        _ (println "step 1: stepped" (count (:step-ns acc)) "positions in" (Math/round wall) "ms; heap" heap "MB")
        rep (representable e)
        _ (println "step 1: representable" rep)
        v (engine/value e)
        s (oracle/open-at (str home "/core/core.db") nil)
        cmp (try
              (vec (for [k (store/workstreams s)
                         :let [es (fold/state (engine/fold-accumulator v :ws-state [k]))
                               ss (store/state s k)]]
                     (if (= es ss) [k :agree] [k :disagree (vec (leaf-diffs es ss []))])))
              (finally (store/close s)))
        dis (filter #(= :disagree (second %)) cmp)
        rehome (clutch/rehomer)
        path? #(path-diff? home rehome %)
        classes (frequencies (for [[_ _ ds] dis d ds] [(generic-path (first d)) (if (path? d) :path :other)]))
        other (vec (for [[k _ ds] dis :let [o (remove path? ds)] :when (seq o)]
                     (cond-> {:ws k :diffs (vec (take 5 (map (fn [[p a b]] [p (pr-str a) (pr-str b)]) o)))}
                       (control-only? k ds) (assoc :class :control-only))))]
    (println "step 1:" (frequencies (map second cmp)) "streams; non-path disagreements" (count other))
    {:wall-ms wall
     :positions (count (:step-ns acc))
     :heap-mb heap
     :step (dist (:step-ns acc))
     :alloc-per-step {:p50 (pct (:alloc acc) 0.5) :p99 (pct (:alloc acc) 0.99)}
     :rels (rel-dists acc [:fact :ws-state])
     :groups (into {} (map (fn [[r gs]] [r (count gs)])) (get-in v [:state :rels]))
     :representable rep
     :agreement (frequencies (map second cmp))
     :disagreement-classes classes
     :non-path other}))

;; ── step 2: the R1 slice ─────────────────────────────────────────────────────

(defn- by-ws [rows] (into {} (map (fn [[_ r]] [(:ws r) r])) rows))

(defn- read-ok-where [e rel where]
  (let [r (engine/read-rel e rel where)]
    (or (:ok r) (throw (ex-info (str "reading " rel " failed") r)))))

(defn- read-ok [e rel] (read-ok-where e rel {}))

(def r1-readings [:activation :pause-seq :closure :open-asks :owed-blocker :owed-blocker-ops
                  :unspent-grants :ledger])

(def ^:private r2-readings #{:standing :pipeline-of :pipeline-status :board-row})

(def r3-readings
  "The readings R3 compares, each a workstream's: its binding, its drain and its position on a
   drain or as a slice, its drain's mode, whether a slice of it is open, whether it stands landed,
   its claim's loop progress, the
   rebases its units owe, the review claim it holds, and its Needs you card (as its board row holds
   it, and as the keyed union of the ask's card and its needs' card)."
  [:binding :slice-of :slice-position :drain-position :drain-mode :open-slice :landed :claim-progress
   :rebases-owed :claim-held :gate :gate-ops])

(def ^:private consumer-readings
  "The readings a consumer receives as they are: a path difference in one is what it would read."
  (into r2-readings r3-readings))

(defn engine-readings
  "Every workstream's readings as the engine derives them at its position, by key: the R1 readings
   through the discard rule (`rv/discard-rels`), the R2 readings (`deep/relations`) and the R3 ones
   (`across`), which read it themselves or through a join with `:ws-live`. With `raw? true`, the R1
   readings as their own relations derive them, before the discard rule.
   A workstream bound to nothing reads nil, as `ws/recipe-binding` does."
  ([e] (engine-readings e false))
  ([e raw?]
   (let [rd (fn [rel] (read-ok e (if raw? rel (get rv/discard-rels rel rel))))
         status (by-ws (rd :ws-status))
         asks (by-ws (rd :open-asks))
         owed (by-ws (rd :owed-blocker))
         owed-ops (by-ws (rd :owed-blocker-ops))
         grants (by-ws (rd :unspent-grants))
         index (group-by :ws (vals (rd :ledger-index)))
         r23 (when-not raw?
               {:standing (group-by :ws (vals (rd :standing)))
                :pipeline (by-ws (rd :pipeline))
                :board (by-ws (rd :board-row))
                :live (set (map :ws (vals (rd :ws-live))))
                :binding (by-ws (rd :binding-live))
                :slice-of (by-ws (rd :slice-of))
                :slice-pos (by-ws (rd :slice-position))
                :drain-pos (by-ws (rd :drain-position))
                :drain-mode (by-ws (rd :drain-mode))
                :open-slice (by-ws (rd :open-slice))
                :landed (by-ws (rd :landed))
                :progress (by-ws (rd :claim-progress))
                :rebases (group-by :ws (vals (rd :rebases-owed)))
                :held (by-ws (rd :claim-held-live))
                :gate (by-ws (rd :gate))
                :gate-ops (by-ws (rd :gate-ops))})
         ;; every stream any relation read holds a row for, so a dead stream holding only an ask,
         ;; a standing or a board row is counted too
         wss (into (sorted-set) (concat (keys status) (keys asks) (keys owed) (keys owed-ops)
                                        (keys grants) (keys index)
                                        (mapcat keys (vals (dissoc r23 :live)))
                                        (:live r23)))]
     (into {} (for [k wss
                    :let [s (get status k)
                          {:keys [standing pipeline board live binding slice-of slice-pos drain-pos
                                  drain-mode open-slice landed progress rebases held gate gate-ops]} r23]]
                [k (cond-> {:activation (:activation s)
                            :pause-seq (:pause-seq s)
                            :closure (:closure s)
                            :open-asks (:asks (get asks k))
                            :owed-blocker (:seq (get owed k))
                            :owed-blocker-ops (:seq (get owed-ops k))
                            :unspent-grants (:grants (get grants k))
                            :ledger (->> (get index k) (sort-by :seq) (mapv #(dissoc % :ws)) not-empty)}
                     (not raw?)
                     (assoc :standing (->> (get standing k) (sort-by :design-seq) (mapv #(select-keys % [:design-seq :standing])) not-empty)
                            :pipeline-of (get-in pipeline [k :status :position])
                            :pipeline-status (get-in pipeline [k :status])
                            :board-row (get-in board [k :entry])
                            :binding (when (contains? live k)
                                       (some-> (get binding k) (select-keys [:qa :landing])))
                            :slice-of (get-in slice-of [k :drain])
                            :slice-position (get-in slice-pos [k :position])
                            :drain-position (get-in drain-pos [k :position])
                            :drain-mode (when (get drain-pos k) (some-> (get drain-mode k) (dissoc :ws)))
                            :open-slice (when (get open-slice k) true)
                            :landed (when (get landed k) true)
                            :claim-progress (get-in progress [k :progress])
                            :rebases-owed (->> (get rebases k) (sort-by :unit)
                                               (mapv #(select-keys % [:unit :project :onto :by])) not-empty)
                            :claim-held (some-> (get held k) (select-keys [:loop]))
                            :gate (get-in gate [k :gate])
                            :gate-ops (get-in gate-ops [k :gate])))])))))

(def ^:private compared
  "Each engine reading and the oracle reading it is compared with."
  (merge {:activation :activation :pause-seq :pause-seq :closure :closure :open-asks :open-asks
          :owed-blocker :owed-blocker :owed-blocker-ops :owed-blocker :unspent-grants :unspent-grants
          :ledger :ledger
          :standing :standing :pipeline-of :pipeline-of :pipeline-status :pipeline-status :board-row :board-row}
         (zipmap r3-readings r3-readings)
         ;; both card relations against today's one card
         {:gate-ops :gate}))

(defn- shape-class
  "Why a disagreement of `reading` on workstream `k` follows from the shape R3 models in place of
   today's, or nil: `ctx` what the oracle read of the store beside the readings, `ectx` what the
   engine holds beside them (the stand-in's lapses, each project's main).
   - :rebases-owed, :cold-closed — a closed workstream's units are cold, today's reading reads them;
   - :rebases-owed, :main-not-noted-here — the broadcast reads the project's newest main, today's the
     one noted on this workstream (intake notes a main only on workstreams with an open unit, so one
     not noted since reads an older one, or none): only when today's `d/rebases-owed` over the
     workstream's own units, with its noted mains replaced by the projects' newest, answers exactly
     what the engine does — the main is the only difference;
   - :claim-held, :renewed-in-control — the stand-in lapsed a lease the log holds as taken and
     control renewed: the log holds no renewal;
   - :claim-held, :lapse-timing — only with simulated renewals (R4 item 10a): the stand-in and the
     log both lapse the same lease [ws loop until], at different positions."
  [reading k a b ctx ectx]
  (case reading
    :rebases-owed (let [projects (distinct (map :project (concat a b)))]
                    (cond
                      (and (:closed? ctx) (nil? a) (some? b)) {:class :cold-closed}
                      (and (some #(not= (get-in ctx [:mains % :commit]) (get-in ectx [:mains % :commit])) projects)
                           (= a (->> (d/rebases-owed {:units (:units ctx) :queued-landing (:queued-landing ctx)
                                                      :mains (update-vals (:mains ectx) #(select-keys % [:commit]))})
                                     (sort-by :unit) vec not-empty)))
                      {:class :main-not-noted-here}))
    :claim-held (cond
                  ;; without renewals in the log: control renewed what the stand-in lapsed. Under
                  ;; simulated renewals the renewals are facts, so this explanation does not apply
                  (and (not (:simulated-renewals ectx)) (nil? a) (some? b)
                       (contains? (:lapsed ectx) [k (:loop b) (get-in ctx [:review-claim :lease-until])]))
                  {:class :renewed-in-control}
                  ;; simulated renewals (R4): the same lease — [ws loop until] — lapsed by both, at
                  ;; different positions: the stand-in lapsed it already and the log later (engine
                  ;; nil), or the log lapsed it already and the engine still holds exactly that lease
                  (and (:simulated-renewals ectx)
                       ;; exactly one side holds a claim, and it is that one lease
                       (cond
                         ;; the oracle's claim is renewed over time, so its lease-until at this
                         ;; position is an earlier renewal's: it is the lapsed lease's claim when
                         ;; both sides lapsed one lease [k loop u] of its loop that it has not run past
                         (and (nil? a) (some? b))
                         (let [until (get-in ctx [:review-claim :lease-until])]
                           (boolean
                            (and (int? until)
                                 (some (fn [[w l u :as lease]]
                                         (and (= w k) (= l (:loop b)) (int? u) (<= until u)
                                              (contains? (:log-lapsed ectx) lease)))
                                       (:lapsed ectx)))))
                         (and (some? a) (nil? b))
                         (let [h (get (:held ectx) k)]
                           (and h (= (:loop a) (:loop h)) (contains? (:log-lapsed ectx) [k (:loop h) (:until h)])))
                         :else false))
                  {:class :lapse-timing}
                  :else nil)
    nil))

(defn- classify
  "Why engine reading `a` and oracle reading `b` of `reading` on workstream `k` disagree:
   {:class :path-only} when every leaf that differs is itself a path (a string or home-ref map) the
   store resolved under the copy's home and the engine holds as the log keeps it (`path-diff?`);
   a class of the shape R3 models (`shape-class`); else {:class :unexplained}, with the leaves. An
   oracle reading that threw is {:class :oracle-threw} — never a path or a shape class — and fails
   the run."
  [home rehome ectx reading k a b ctx]
  (if (or (= ::oracle/threw a) (= ::oracle/threw b))
    {:class :oracle-threw}
  (let [ds (leaf-diffs a b [])
        path? #(path-diff? home rehome %)
        other (remove path? ds)]
    (cond
      (and (seq ds) (empty? other)) {:class :path-only :leaves (count ds)}
      :else (or (shape-class reading k a b ctx ectx)
                {:class :unexplained
                 :leaves (vec (take 6 (map (fn [[p x y]] [p (pr-str x) (pr-str y)]) other)))})))))

(defn compare-readings
  "Engine readings `er` against oracle readings `or*` (ws → {:readings … :context …}): per reading,
   how many workstreams agree, how many of those agree on a value that is not nil, how many the
   oracle holds a value for, and every one that does not agree, classified (`classify*`, of the
   reading, the workstream, both values and the oracle's context). A reading that agrees on no
   value that is not nil has compared nothing here: :compared-nothing. Only `only` readings, when
   given."
  ([er or*] (compare-readings er or* (fn [& _] {:class :unexplained}) nil))
  ([er or* classify* only]
   (into (sorted-map)
         (for [[mine theirs] compared
               :when (or (nil? only) (contains? only mine))]
           (let [rows (for [[k {:keys [readings context]}] or*
                            :let [a (get-in er [k mine]) b (get readings theirs)]]
                        [k (= a b) a b context])
                 agree-non-nil (count (filter (fn [[_ ok a]] (and ok (some? a))) rows))
                 dis (vec (for [[k ok a b ctx] rows :when (not ok)]
                            (merge {:ws k} (classify* mine k a b ctx))))]
             [mine (cond-> {:agree (count (filter second rows))
                            :agree-non-nil agree-non-nil
                            :oracle-non-nil (count (filter (fn [[_ _ _ b]] (some? b)) rows))
                            :disagree dis
                            :classes (frequencies (map :class dis))}
                     (zero? agree-non-nil) (assoc :compared-nothing true))])))))

(defn exercised
  "How each reading was exercised over every position the run compared at (the samples, the head
   and the extra positions): :sampled when it agreed on a value that is not nil at a sample; {:extra
   p} when only at an extra position; {:never-agreed …} — a failure — when it was derived by either
   side somewhere (the engine at a stop, `first-derived`, or the oracle at a position it compared)
   and never agreed on a value that is not nil, whatever classes explain its disagreements; and
   :not-exercised when neither side derived a value at any position the run looked at — reported,
   not failed. The engine is looked at only at its stops (samples and checkpoints), not between."
  [{:keys [oracle extra first-derived]}]
  (into (sorted-map)
        (for [r (keys compared)]
          (let [cmps (fn [os] (keep #(get-in (val %) [:comparison r]) os))
                agreed-at (fn [os] (some (fn [[p o]] (when (pos? (get-in o [:comparison r :agree-non-nil] 0)) p)) os))
                oracle-nn (some #(pos? (:oracle-non-nil % 0)) (concat (cmps oracle) (cmps extra)))]
            [r (cond
                 (agreed-at oracle) :sampled
                 (agreed-at extra) {:extra (agreed-at extra)}
                 (or (get first-derived r) oracle-nn)
                 {:never-agreed {:engine-first-derived (get first-derived r) :oracle-non-nil (boolean oracle-nn)}}
                 :else :not-exercised)]))))

(def ^:private circular-classes
  "Classes whose match says nothing independent of the engine: :renewed-in-control is matched
   against the stand-in's own lapses, which fire at the engine's own due-at."
  #{:renewed-in-control})

(def ^:private by-construction
  "Readings whose agreement holds by how the bench builds both sides, not by evidence: the binding
   holds the copy's registry as it stands now, and so does today's reading (the log holds no
   registry history)."
  #{:binding})

(defn evidence
  "What each reading's comparison is evidence of, beside `exercised`: :by-construction (agreement
   true by how the bench builds both sides); :unvalidated (a disagreement explained only by a
   circular class, or — for :claim-held — a stand-in none of whose lapses matched a lapse the log
   records, so the lapse it decides is never confirmed); :evidence (agreed on a non-nil value at a
   compared position, nothing circular); :not-exercised; :failed (`exercised` says never agreed).
   Non-failing but for :failed; it says which readings are evidence."
  [{:keys [oracle extra exercised stand-in] :as step}]
  (into (sorted-map)
        (for [[r x] exercised]
          (let [classes (into #{} (for [[_ o] (concat oracle extra) d (get-in o [:comparison r :disagree])] (:class d)))]
            [r (cond
                 (and (map? x) (:never-agreed x)) :failed
                 (by-construction r) :by-construction
                 ;; simulated renewals run to the until the log's own lapse names: the claim the
                 ;; engine holds and lapses is the log's by construction
                 (and (= :claim-held r) (get-in step [:renewals :simulated])) :by-construction
                 (some circular-classes classes) :unvalidated
                 (and (= :claim-held r) (zero? (:matching-log stand-in 0))) :unvalidated
                 (= :not-exercised x) :not-exercised
                 :else :evidence)]))))

(defn failures
  "Everything the run counts as failed: step 1 comparing no workstream's state, or any stream's
   state otherwise than the store beyond paths (:non-path; core:sources, which the store builds
   from control.db alone, is explained as :control-only only while the engine holds no state for
   it and the store's is the empty state but for its :running-sources); every path-only
   disagreement in an R2 or R3 reading (what a consumer of it receives); a copy with no workstream
   to compare at any position; a reading either side derived a value for somewhere the run looked
   that never agreed on a value that is not nil (`exercised`'s :never-agreed) — a reading neither
   side derived anything for at any position the run looked at is reported as :not-exercised, never
   failed; every reading today's functions threw on at any position the oracle read
   (:oracle-threw); every read an engine group made that no relation declares, but a known
   exception (:undeclared); every disagreement at any
   position read that no class explains (:unexplained); every reading the engine derives, through
   the discard rule, for a workstream today's functions read as none (:derived-for-gone); every
   aspect of a stream's state the engine holds otherwise than extracting it again gives (:touches,
   R3's narrowed touches unsound) — at each sample over every stream, and after EVERY step over each
   aspect the step's facts did not name; and every held claim the engine and control disagree on at
   the head (:lease) — which checks only the claim and its loop: the bench posts control's lease as
   a renewal, so its until is adopted, never checked."
  [{:keys [step-1 step-2]}]
  (let [all-oracles (concat (:oracle step-2) (:extra step-2))]
    (-> (if (and step-1 (empty? (:agreement step-1))) [{:step 1 :compared-nothing true}] [])
        ;; a read the engine's groups made that no relation declares, but a known exception
        (into (for [{:keys [rel read count]} (:engine-undeclared step-2) :when (not (:exception read))]
                {:undeclared read :rel rel :count count}))
        ;; a stream's state the engine folds otherwise than the store, beyond resolving paths
        (into (for [{:keys [ws class]} (:non-path step-1) :when (not= :control-only class)]
                {:step 1 :ws ws :non-path true}))
        ;; a path difference in an R2 or R3 reading is what a consumer of it receives
        (into (for [[p {:keys [comparison]}] all-oracles
                    [r {:keys [disagree]}] comparison
                    :when (consumer-readings r)
                    :let [n (count (filter #(= :path-only (:class %)) disagree))]
                    :when (pos? n)]
                {:reading r :at p :path-only n}))
        (into (when (and step-2 (every? #(zero? (:workstreams %)) (vals (:oracle step-2))))
                [{:step 2 :compared-nothing true :why "no workstream to compare at any position"}]))
        (into (for [[r x] (:exercised step-2) :when (and (map? x) (:never-agreed x))]
                {:reading r :never-agreed (:never-agreed x)}))
        (into (for [[p {:keys [comparison]}] all-oracles
                    [r {:keys [disagree]}] comparison
                    :let [n (count (filter #(#{:unexplained :oracle-threw} (:class %)) disagree))]
                    :when (pos? n)]
                {:reading r :at p :unexplained n}))
        ;; any reading today's function threw on, wherever the oracle read it
        (into (for [[p {:keys [threw]}] all-oracles
                    :when (seq threw)]
                {:oracle-threw p :workstreams (count threw) :examples (vec (take 3 threw))}))
        ;; a reading the engine derives, through the discard rule, for a workstream today's
        ;; functions read as none
        (into (for [[p {:keys [discarded]}] (:oracle step-2)
                    [r n] (get-in discarded [:through-rule :with-reading])
                    :when (pos? n)]
                {:reading r :at p :derived-for-gone n}))
        (into (for [[p {:keys [mismatched]}] (:touches-sound step-2)
                    :when (seq mismatched)]
                {:touches p :mismatched mismatched}))
        (into (when (seq (get-in step-2 [:touches-every-position :mismatched]))
                [{:touches :every-position :mismatched (get-in step-2 [:touches-every-position :mismatched])}]))
        (into (when (seq (get-in step-2 [:lease-at-head :unexplained]))
                [{:lease :head :unexplained (get-in step-2 [:lease-at-head :unexplained])}])))))

(defn- discarded-with-readings
  "Workstreams today's functions read as none (discarded, or without identity) for which the
   engine derives a reading anyway, by reading: in `er`, readings through the discard rule (which
   must find none), and in `raw`, the R1 relations' own (what the rule removed)."
  [er raw live-keys]
  (let [count-in (fn [m rs]
                   (let [dead (remove (set live-keys) (keys m))]
                     {:workstreams (count dead)
                      :with-reading (into {} (for [r rs] [r (count (filter #(some? (get-in m [% r])) dead))]))}))]
    {:through-rule (count-in er (-> r1-readings (into r2-readings) (into r3-readings)))
     :before-rule (count-in raw r1-readings)}))

(defn- flat-with-history
  "The repair cost of `rels` on the steps of one stream — the one whose steps repaired them most
   often, or `ws` — by tenth of its history: does a step cost more as the stream's history grows?"
  ([acc rels] (flat-with-history acc rels nil))
  ([acc rels ws]
  (let [cost (fn [per] (reduce + 0 (keep #(get per %) rels)))
        steps (map vector (:ws acc) (:rel-ns acc))
        counts (frequencies (keep (fn [[w per]] (when (pos? (cost per)) w)) steps))
        [top n] (if ws [ws (get counts ws 0)] (first (sort-by (comp - val) counts)))
        mine (vec (keep (fn [[w per]] (let [c (cost per)] (when (and (= w top) (pos? c)) c))) steps))
        tenth (max 1 (quot (count mine) 10))]
    {:ws top :steps n
     :by-tenth (vec (for [[i part] (map-indexed vector (partition-all tenth mine))]
                      (assoc (dist part) :tenth i)))})))

(def ^:private discard-rels
  "The discard rule's relations — `:ws-live`, its tier `:ws-gone`, each R1 reading through it —
   and the three aspect selects the R2 readings read (`:ws-record`, `:ws-core`, `:ws-sessions`)."
  (into [:ws-record :ws-core :ws-sessions :ws-live :ws-gone] (vals rv/discard-rels)))

(def ^:private slice-rels
  "The R1 slice's own relations, as R1 measured them."
  (vec (remove (into #{:open-asks} discard-rels) rv/relations)))

(def ^:private r2-rels deep/relations)

(def ^:private r3-rels across/relations)

(defn- step-cost
  "The summed repair cost of `rels` on each position that repaired any of them."
  [acc rels]
  (dist (remove zero? (map (fn [per] (reduce + 0 (keep #(get per %) rels))) (:rel-ns acc)))))

(defn- heap-held-by!
  "How much heap the groups and indexes of each family of `families` ([[name [rel …]] …]) hold:
   the heap given back as the engine's state drops each family in turn — cumulatively, never
   restored, so the engine `e` is spent after this and nothing may read it. Shared structure — a
   row a relation not yet dropped holds too — is given back only with the last holder, so each
   figure is a floor for its family."
  [e families]
  (let [db (:db e)]
    (loop [[[fam rels] & more] families before (heap-mb) out {}]
      (if-not fam
        out
        (let [rs (set rels)]
          (swap! db update :state
                 (fn [st] (-> st
                              (update :rels #(apply dissoc % rels))
                              (update :idx #(into {} (remove (fn [[[r _] _]] (rs r))) %)))))
          (let [after (heap-mb)]
            (recur more after (assoc out fam (- before after)))))))))

(defn- cache-stats
  "What the one parse cache holds: entries (both generations), their printed size, how many did
   not parse, and its hits and misses — computed here so no caller keeps a reference to its
   contents."
  []
  (let [{:keys [young old]} @rv/parse-cache
        c (concat young old)]
    {:entries (count c) :cap-per-generation rv/parse-cap
     :printed-chars (reduce + 0 (map (fn [[_ v]] (count (pr-str v))) c))
     :unparsed (count (filter #(= ::rv/unparsed (val %)) c))
     :stats @rv/stats}))

(def ^:private entry-caches
  "Today's caches of entry texts and parses (`nido.coordinator.record.entry`), keyed by home,
   stream and seq, which R2's group functions filled as today's readers do, and R3's do not."
  [@#'nido.coordinator.record.entry/texts @#'nido.coordinator.record.entry/parsed-cache])

(defn- entry-cache-counts []
  (let [[t p] (mapv #(let [{:keys [young old]} @%] (+ (count young) (count old))) entry-caches)]
    {:texts t :parsed p}))

(defn empty-entry-caches! [] (run! #(reset! % {}) entry-caches))

(defn- printed-chars
  "The printed size of every row `rel` holds, in characters."
  [e rel]
  (reduce + 0 (map (comp count pr-str) (vals (read-ok e rel)))))

(def ^:private declared-reads
  "The cross-stream reads today's functions make that the reading and the request's operation tell
   apart, and the relation R3 declares in the place of each."
  {[:binding :observed] :binding [:pipeline-of :observed] :binding [:pipeline-status :observed] :binding
   [:board-row :observed] :binding
   [:slice-position :state] :slice-position [:slice-position :entries] :slice-position
   [:slice-position :stamp] :slice-position [:pipeline-of :state] :slice-position
   [:pipeline-of :entries] :slice-position [:pipeline-status :state] :slice-position
   [:pipeline-status :entries] :slice-position [:drain-position :state] :drain-position
   [:drain-position :entries] :drain-position [:drain-position :stamp] :drain-position
   [:landed :state] :landed})

(defn- declared-as
  "The relation R3 declares in the place of the cross-stream read `read` (`group/generic`) that
   `reading` makes — read by the engine, never asked of the core — or nil when it declares none. A
   loop's read is the claim's progress only where its newest :progress record is what is asked for,
   and another workstream's a drain's open slice only inside that question (`deep/askers`); a known
   exception is declared by nothing."
  [reading {:keys [op ws asked-by exception]}]
  (cond
    exception                                nil
    (and (= [:newest-record :progress] asked-by)
         (= "loop:…" ws))                    :claim-progress
    (and (= :open-slice asked-by)
         (= "<another workstream>" ws))      :open-slice
    :else                                    (declared-reads [reading op])))

(defn- oracle-undeclared
  "Every cross-stream read the oracle recorded over workstreams' readings `o`, by reading and the
   read (`group/generic`), with how many workstreams made it, and the relation R3 declares in its
   place where it declares one (`declared-as`)."
  [o]
  (vec (sort-by pr-str
                (for [[[reading what] n] (frequencies (for [[_ {:keys [undeclared]}] o
                                                            u (distinct (map #(cond-> % (vector? (:what %)) (update :what (comp vec (partial take 2))))
                                                                             undeclared))]
                                                        [(:reading u) (group/generic (dissoc u :reading))]))]
                  (let [rel (declared-as reading what)]
                    (cond-> {:reading reading :read what :workstreams n} rel (assoc :declared-as rel)))))))

(def ^:private r3-shape
  "How `:ws-state` is cut into aspects in R3's shape: what a fact touches, how an aspect is
   extracted, and every aspect of a stream (held aspects included)."
  {:touches rv/ws-touches :extract rv/ws-extract :aspects-of (fn [_ _] rv/aspects)})

(def ^:private jobs-split-shape
  "R4 item 10c: the Jobs split out of `:core`, each its own aspect [:job id] — every Job the
   stream's state holds, and every one the engine holds a row for."
  {:touches rv/ws-touches-split :extract rv/ws-extract-split
   :aspects-of (fn [acc held-aspects]
                 (distinct (concat rv/aspects
                                   (map (fn [id] [:job id]) (keys (:jobs (when acc (@#'rv/completed acc)))))
                                   (filter vector? held-aspects))))})

(defn touches-sound
  "Whether the engine's held `:ws-state` rows are what extracting every aspect of every stream
   again gives: R3 narrowed the aspects a fact touches by its family (`rv/ws-touches`), and a fact
   that moved an aspect it does not name would leave that aspect stale. Answers {:streams n :rows n
   :mismatched {aspect n} :examples […]}; a Job's aspect is counted under :job."
  ([e] (touches-sound e r3-shape))
  ([e {:keys [extract aspects-of]}]
  (let [v (engine/value e)
        held (into {} (map (fn [r] [[(:ws r) (:aspect r)] r])) (vals (read-ok e :ws-state)))
        held-by-ws (group-by first (keys held))
        streams (map first (keys (get-in v [:state :rels :ws-state])))
        _ (reset! @#'rv/completed-cache [nil nil])
        out (reduce (fn [out ws]
                      (let [acc (engine/fold-accumulator v :ws-state [ws])]
                        (reduce (fn [out a]
                                  (let [fresh (extract acc [ws a])
                                        h (get held [ws a])]
                                    (if (= (some-> fresh mlog/admitted) h)
                                      (update out :rows inc)
                                      (-> out (update-in [:mismatched (if (vector? a) :job a)] (fnil inc 0))
                                          (update :examples #(cond-> % (< (count %) 5) (conj [ws a])))))))
                                out (aspects-of acc (map second (get held-by-ws ws))))))
                    {:streams 0 :rows 0 :mismatched {} :examples []}
                    streams)]
    (reset! @#'rv/completed-cache [nil nil])
    (assoc out :streams (count streams)))))

(defn- lease-at-head
  "Each review claim held at the copy's head, as the engine holds it (`:claim-due`) against control's
   leases (`store/leases`), by workstream and loop: agreeing, and every one that does not,
   unexplained. NOT a check of the due-at: control's lease is posted into the head as a renewal, so
   the engine adopts its until; the log holds no renewal, so nothing else gives it. Checking the
   due-at independently needs renewals as facts in the log (R4)."
  [e leases]
  (let [due (by-ws (read-ok e :claim-due))
        ks (into (sorted-set) (concat (keys due) (keys leases)))
        rows (for [k ks
                   :let [a (some-> (get due k) (select-keys [:loop]))
                         b (some-> (get leases k) (select-keys [:loop]))]]
               [k (= a b) a b])]
    {:agree (count (filter second rows))
     :agree-non-nil (count (filter (fn [[_ ok a]] (and ok a)) rows))
     :unexplained (vec (for [[k ok a b] rows :when (not ok)] {:ws k :engine a :control b}))}))

(defn- non-nil-readings
  "Of engine readings `er`, the readings some workstream of `live` holds a value for."
  [er live]
  (into #{} (for [k live [r v] (get er k) :when (some? v)] r)))


;; ── R4: step cost by tenth of history, the replay workstream, standing's span-wide entries ─────

(defn- mb [b] (when b (/ (Math/round (/ b 10485.76)) 100.0)))

(defn by-tenth-of-history
  "Every step's cost and allocation by tenth of the log's positions: does a step cost more, or
   allocate more, as the log grows?"
  [acc]
  (let [n (count (:step-ns acc)) t (max 1 (long (Math/ceil (/ n 10.0))))]
    (vec (map-indexed (fn [i [ns al]]
                        {:tenth i :step (dist ns) :alloc-mb {:p50 (mb (pct al 0.5)) :p99 (mb (pct al 0.99))}})
                      (map vector (partition-all t (:step-ns acc)) (partition-all t (:alloc acc)))))))

(defn loops-of
  "The loop streams that held workstream `ws`'s review claim (`loop:<project>/<loop>`), by its
   :review-claim :taken facts."
  [home head ws]
  (let [project (first (str/split ws #"/" 2))
        out (volatile! #{})]
    (scan-log home head (fn [{:keys [changes]}]
                          (doseq [{:keys [rel row]} changes
                                  :when (and (= :review-claim rel) (= ws (:ws row)) (= :taken (:op row)))]
                            (vswap! out conj (str "loop:" project "/" (get-in row [:claim :loop]))))))
    @out))

(defn replay-cost
  "The steps of workstream `ws` and of the loops that held its review (`loops`), in log order, by
   tenth: the whole step's cost and allocation — the per-event cost at the end against the start
   (§8's replay criterion, on what this log holds of it)."
  [acc ws loops]
  (let [mine (set (cons ws loops))
        steps (keep (fn [[w ns al]] (when (contains? mine w) [ns al])) (map vector (:ws acc) (:step-ns acc) (:alloc acc)))
        own (count (filter #(= ws %) (:ws acc)))
        n (count steps) t (max 1 (long (Math/ceil (/ n 10.0))))]
    {:ws ws :loops (count loops) :steps n :own-steps own :loop-steps (- n own)
     :by-tenth (vec (map-indexed (fn [i part]
                                   {:tenth i :step (dist (map first part))
                                    :alloc-mb {:p50 (mb (pct (map second part) 0.5)) :p99 (mb (pct (map second part) 0.99))}})
                                 (partition-all t steps)))}))

(def replay-workstream
  "The workstream the step-cost criteria are read on: brian's with the most designs."
  "brian/ws-20261018-90ecac")

(defn standing-span-wide
  "R4 item 10d: on workstream `ws`, the steps that repaired its standing, split by how many design
   groups each repaired — one (an entry bearing on one design) or more (a re-survey, a restated
   goal or a retraction, which reaches every design on its chain) — by tenth of those steps: how many, the groups repaired, and the
   standing repair cost."
  [acc ws]
  (let [steps (keep (fn [[w per per-n]] (when (and (= w ws) (get per-n :standing)) [(get per-n :standing) (get per :standing)]))
                    (map vector (:ws acc) (:rel-ns acc) (:rel-n acc)))
        n (count steps) t (max 1 (long (Math/ceil (/ n 10.0))))]
    {:ws ws :steps n
     :by-tenth (vec (map-indexed
                     (fn [i part]
                       (let [wide (filter #(< 1 (first %)) part) one (filter #(= 1 (first %)) part)]
                         {:tenth i
                          :one {:n (count one) :cost (dist (map second one))}
                          :wide {:n (count wide) :groups-max (when (seq wide) (apply max (map first wide)))
                                 :groups-mean (when (seq wide) (/ (Math/round (* 10.0 (/ (reduce + (map first wide)) (count wide)))) 10.0))
                                 :cost (dist (map second wide))}}))
                     (partition-all t steps)))}))

(defn- engine-context
  "What the classes read of the engine beside the readings (`shape-class`): the stand-in's lapses
   as [ws loop until], each project's newest main, and —
   with simulated renewals — the claims the log lapses, as [ws loop]."
  ([e lapses] (engine-context e lapses nil))
  ([e lapses log-lapsed]
  (cond-> {:lapsed (into #{} (map (juxt :ws :loop :until)) lapses)
           :mains (into {} (map (fn [r] [(:project r) r])) (vals (read-ok e :project-main)))}
    log-lapsed (assoc :simulated-renewals true :log-lapsed log-lapsed
                      :held (into {} (map (fn [r] [(:ws r) (select-keys r [:loop :until])])) (vals (read-ok e :claim-held-live)))))))

(defn- log-lapses
  "Every lapse the copy's log records (:review-claim :lapsed), [ws loop lease-until] → the position
   it is at and that transaction's commit time (nil before the log's clock starts)."
  [home head]
  (let [out (volatile! {})]
    (scan-log home head (fn [{:keys [pos changes]}]
                          (let [at (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) changes)]
                            (doseq [{:keys [rel row]} changes
                                    :when (and (= :review-claim rel) (= :lapsed (:op row)))]
                              (vswap! out assoc [(:ws row) (get-in row [:claim :loop]) (get-in row [:claim :lease-until])]
                                      {:pos pos :at at})))))
    @out))

(def ^:private lease-ms
  "A review claim's lease, as its holder takes and renews it (`nido.coordinator.record.activity/*lease-ms*`)."
  120000)

(def ^:private renew-ms
  "How often a holder renews (`nido.coordinator.record.activity/*renew-ms*`)."
  30000)

(defn simulated-renewals
  "R4 item 10a — SIMULATED, not measured: the renewals a review claim's holder sends, as the facts
   the recommended design would log (`:lease-renewal`), posted into the copy's log. The log holds
   no renewal (control keeps them, and the migration dropped them), so they are generated from the
   holder's documented cadence: one every `renew-ms` from the take (whose time is its lease-until
   less `lease-ms`), each until its send time plus `lease-ms` — up to the claim's release, or, for a
   claim the log lapsed, up to the last renewal that lapse names (its lease-until less `lease-ms`,
   sent exactly then), to the next take of the workstream's claim where the log holds a take over a
   claim it never released or lapsed, or to the head for a claim still held. Each is posted at the first
   transaction whose commit time reaches its send time, after the take; one that falls on no
   such transaction before the claim ends is dropped. A claim taken before the log's clock starts
   (no :tx-meta :at) gets the renewals that fall after it starts.
   What this shows: whether, with renewals as facts, the stand-in lapses what control lapsed and
   only that — the lapse timing compared with the log's own lapses (`log-lapses`). What it cannot
   show: the real renewal stream (a holder that paused, a renewal the core did not answer)."
  [home head]
  (let [times (volatile! [])
        held (volatile! {})
        claims (volatile! [])]
    (scan-log home head
              (fn [{:keys [pos changes]}]
                (let [at (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) changes)]
                  (when at (vswap! times conj [pos at]))
                  (doseq [{:keys [rel row]} changes :when (= :review-claim rel)
                          :let [ws (:ws row)]]
                    (case (:op row)
                      :taken (do
                               ;; a take over a claim the log never released or lapsed (it holds such
                               ;; takes): the earlier claim's holder renewed it until this take
                               (when-let [c (get @held ws)]
                                 (vswap! claims conj (assoc c :end :superseded :end-pos pos)))
                               (vswap! held assoc ws {:ws ws :loop (get-in row [:claim :loop])
                                                      :until (get-in row [:claim :lease-until]) :pos pos}))
                      :released (when-let [c (get @held ws)]
                                  (vswap! claims conj (assoc c :end :released :end-pos pos))
                                  (vswap! held dissoc ws))
                      :lapsed (when-let [c (get @held ws)]
                                (vswap! claims conj (assoc c :end :lapsed :end-pos pos
                                                           :last-send (some-> (get-in row [:claim :lease-until]) (- lease-ms))
                                                           :exact-last true))
                                (vswap! held dissoc ws))
                      nil)))))
    (let [times @times
          head-at (second (peek times))
          ;; most claim transactions carry no commit time (2,281 of 3,251 on the mothership), so a
          ;; claim released or superseded is renewed up to the time of the first timed transaction
          ;; at or after its end — an upper bound; a renewal falling past its end is not posted
          time-from (fn [p] (some (fn [[q at]] (when (>= q p) at)) times))
          claims (mapv #(cond-> % (and (#{:released :superseded} (:end %)) (nil? (:last-send %)))
                          (assoc :last-send (or (time-from (:end-pos %)) head-at)))
                       (into @claims (map #(assoc % :end :held :end-pos head :last-send head-at)) (vals @held)))
          ;; the first timed transaction after `after-pos` whose time reaches `t`, by binary search
          ;; over the timed positions (commit times rise with the position)
          idx-at (fn [t] (loop [lo 0 hi (count times)]
                           (if (< lo hi)
                             (let [m (quot (+ lo hi) 2)] (if (< (second (nth times m)) t) (recur (inc m) hi) (recur lo m)))
                             lo)))
          ;; the first timed position after `p`, by binary search (positions rise too)
          idx-after (fn [p] (loop [lo 0 hi (count times)]
                              (if (< lo hi)
                                (let [m (quot (+ lo hi) 2)] (if (<= (first (nth times m)) p) (recur (inc m) hi) (recur lo m)))
                                lo)))
          ;; both orders rise together, so the first timed transaction past `after-pos` whose time
          ;; reaches `t` is at the larger of the two indices; it is posted only if within the claim
          pos-for (fn [t after-pos end-pos]
                    (let [j (max (idx-at t) (idx-after after-pos))]
                      (when (< j (count times))
                        (let [p (first (nth times j))] (when (<= p end-pos) p)))))
          i (volatile! 0)
          out (volatile! {})
          dropped (volatile! 0)
          unplaced (volatile! 0)]
      (doseq [{:keys [ws loop until pos end-pos last-send exact-last]} claims
              :when (or (and (int? until) (int? last-send)) (do (vswap! unplaced inc) false))
              :let [take-at (- until lease-ms)
                    sends (cond-> (vec (take-while #(<= % last-send) (iterate #(+ % renew-ms) (+ take-at renew-ms))))
                            (and exact-last (> last-send take-at)) (conj last-send))]
              t (distinct sends)]
        (if-let [p (pos-for t pos end-pos)]
          (let [n (+ 2000000 (vswap! i inc))]
            (vswap! out update p (fnil conj [])
                    {:op :assert :rel :lease-renewal :key [ws p n]
                     :row {:ws ws :tx p :i n :f :lease-renewal :loop loop :until (+ t lease-ms)}}))
          (vswap! dropped inc)))
      {:posts @out :renewals @i :dropped @dropped :claims-without-times @unplaced
       :claims (frequencies (map :end claims))})))

(defn- oracle-at
  "Today's readings of every workstream of the copy at `home`, at position `p` (the whole log at
   the head), with its gates, compared with engine readings `er` (only `only` readings, when
   given): {:open-ms :oracle-ms :workstreams :comparison :undeclared :threw :context-of …}."
  [home head p er classify* only]
  (let [t (System/nanoTime)
        s (oracle/open-at (str home "/core/core.db") (when (not= p head) p))
        opened (/ (- (System/nanoTime) t) 1e6)]
    (try
      (let [answer (oracle/whole-answer s)
            live (oracle/workstream-keys s)
            gates (oracle/project-gates s answer)
            o (into (sorted-map)
                    (map (fn [k] [k (-> (oracle/readings s answer k)
                                        (assoc-in [:readings :gate] (get gates k)))]))
                    live)
            cmp (compare-readings er o classify* only)]
        {:open-ms opened
         :oracle-ms (/ (- (System/nanoTime) t) 1e6)
         :workstreams (count live)
         :gates (count gates)
         :gates-of-no-workstream (count (remove (set live) (keys gates)))
         :comparison cmp
         :undeclared (oracle-undeclared o)
         :threw (into {} (for [[k {:keys [threw]}] o :when (seq threw)] [k threw]))
         :live live})
      (finally (store/close s)))))

(defn- summary-line [cmp]
  (into {} (map (fn [[r {:keys [agree agree-non-nil disagree classes compared-nothing]}]]
                  [r (cond-> [agree agree-non-nil (count disagree)]
                       (seq classes) (conj classes)
                       compared-nothing (conj :COMPARED-NOTHING))]))
        cmp))

(defn step-2
  "The R1 slice, the discard rule, the R2 readings as R3 reshaped them and the R3 readings across
   groups, stepped over the copy at `home` to the head with the recipe bindings and control's
   renewals posted and the control stand-in posting lapses, compared with today's readings at each
   position of `at`, at the head, and at a checkpoint where a reading the samples never saw derive
   anything first derived a value."
  ([home head at] (step-2 home head at {}))
  ([home head at {:keys [variant renewals]}]
  (let [split? (= "jobs-split" variant)
        simulated? (= "simulated" renewals)
        shape (if split? jobs-split-shape r3-shape)
        vocab (checked (cond-> across/declaration split? rv/jobs-split))
        cap (atom 0) last-ws (atom nil) clock (atom nil) last-tx (atom []) stamp (atom nil) eref (atom nil)
        bound (bindings-in-log home head)
        leases (let [s (oracle/open-at (str home "/core/core.db") nil)]
                 (try (store/leases s) (finally (store/close s))))
        sim (when simulated? (simulated-renewals home head))
        _ (when sim (println "step 2: SIMULATED renewals" (dissoc sim :posts)))
        posts (atom (merge-with into (renewal-posts leases head) (:posts sim)))
        logged-lapses (log-lapses home head)
        log-lapsed (when simulated? (set (keys logged-lapses)))
        _ (reset! rv/stamped {})
        _ (when split?
            (reset! stamp (fn [changes]
                            ;; the bench's own work, read inside the engine's step: timed apart, so
                            ;; it can be taken off the step's cost
                            (let [t (System/nanoTime)
                                  r (rv/stamp-moved-jobs #(engine/fold-accumulator (engine/value @eref) :ws-state [%]) changes)]
                              (swap! rv/stamped update ::stamp-ns (fnil + 0) (- (System/nanoTime) t))
                              r))))
        {:keys [log blobs]} (open-log home vocab cap last-ws posts clock last-tx stamp)
        fetch (home-fetch home blobs)
        undeclared (atom {})
        _ (reset! rv/parse-cache {}) _ (reset! rv/stats {:hits 0 :misses 0})
        _ (empty-entry-caches!)
        _ (println "step 2: heap before" (heap-mb) "MB; bindings in the log" (pr-str bound)
                   "; control leases" (count leases))
        e (engine/engine {:log log :vocab vocab :policies {}})
        _ (reset! eref e)
        targets (vec (distinct (concat (sort at) [head])))
        checkpoints (let [n 24] (vec (distinct (filter pos? (for [i (range 1 n)] (* i (quot head n)))))))
        ;; the control stand-in: once the log's clock passes a held claim's due-at, a lapse of that
        ;; lease is posted into the next transaction
        lapses (atom []) posted-lapses (atom #{}) next-due (atom nil) clock-from (atom nil)
        stand-in (fn [pos]
                   (when (< pos head)
                     (when-let [now @clock]
                       (when-not @clock-from (reset! clock-from pos))
                       (when (or (some #{:review-claim :lease-renewal :lapse-posted} (map :rel @last-tx))
                                 (and @next-due (> now @next-due)))
                         (let [rows (vals (read-ok e :claim-held))]
                           (doseq [{:keys [ws loop until due-at]} rows
                                   :when (and (< due-at now) (not (@posted-lapses [ws loop until])))]
                             (swap! posted-lapses conj [ws loop until])
                             (swap! lapses conj {:ws ws :loop loop :until until :at now :pos (inc pos)})
                             (swap! posts update (inc pos) (fnil conj [])
                                    {:op :assert :rel :lapse-posted :key [ws loop until]
                                     :row {:ws ws :loop loop :until until :at now}}))
                           (reset! next-due (some->> rows (remove #(< (:due-at %) now)) (map :due-at) seq (apply min))))))))
        ;; THE EXHAUSTIVE TOUCHES CHECK: after every step, each aspect of each stream the transaction
        ;; changed that none of its facts named (`rv/ws-touches`) is extracted again from the stream's
        ;; accumulator and compared with the row the engine holds — which, untouched, is the row from
        ;; before the transaction: a fact that moved an aspect it does not name is caught where it is
        ;; folded, before a later fact refreshes the row.
        untouched (atom {:checked 0 :mismatched {} :examples []})
        verified-jobs (atom {})
        check-untouched (fn [pos]
                          (let [by-ws (group-by #(get-in % [:row :ws])
                                                (filter #(contains? cv/families (:rel %)) @last-tx))]
                            (doseq [[ws cs] by-ws
                                    :let [named (into #{} (comp (mapcat #((:touches shape) (assoc (:row %) :f (:rel %))))
                                                                (map second))
                                                      cs)
                                          acc (engine/fold-accumulator (engine/value e) :ws-state [ws])
                                          held (into {} (map (fn [r] [(:aspect r) r])) (vals (read-ok-where e :ws-state {:ws ws})))
                                          skipped (remove named ((:aspects-of shape) acc (keys held)))]
                                    :when (seq skipped)]
                              (do
                                (doseq [a skipped
                                        :let [;; a Job's row is a function of the Job's value alone: one whose
                                              ;; value and held row are the very ones a check found equal before
                                              ;; is equal still, and is not extracted again (`verified-jobs`)
                                              job (when (vector? a) (get-in (@#'rv/completed acc) [:jobs (second a)]))
                                              h (get held a)
                                              [vj vh] (when (vector? a) (get @verified-jobs [ws a]))
                                              same? (and job (identical? job vj) (identical? h vh))
                                              fresh (when-not same? (some-> ((:extract shape) acc [ws a]) mlog/admitted))]]
                                  (if (or same? (= fresh h))
                                    (do (swap! untouched update (if same? :unchanged-jobs :checked) (fnil inc 0))
                                        (when (and job (not same?)) (swap! verified-jobs assoc [ws a] [job h])))
                                    (swap! untouched #(-> %
                                                          (update-in [:mismatched [(if (vector? a) :job a) (vec (sort (distinct (map :rel cs))))]] (fnil inc 0))
                                                          (update :examples (fn [x] (cond-> x (< (count x) 10)
                                                                                         (conj {:pos pos :ws ws :aspect a
                                                                                                :facts (mapv (juxt :rel (comp :kind :row)) cs)}))))))))))))
        after (fn [pos] (stand-in pos) (check-untouched pos))
        t0 (System/nanoTime)
        seen (atom {})
        stops (vec (sort (distinct (concat targets checkpoints))))
        [acc samples]
        (binding [fold/*fetch* fetch rv/*fetch* fetch group/*undeclared* undeclared group/*at* #(deref cap)]
          (reduce (fn [[acc samples] p]
                    (let [acc (step-to! e cap last-ws p acc after)
                          sample? (some #{p} targets)
                          need (remove (set (keys @seen)) (keys compared))
                          er (when (or sample? (seq need)) (engine-readings e))]
                      ;; a checkpoint: the first position each reading derives a value at
                      (when er
                        (let [live (set (map :ws (vals (read-ok e :ws-live))))
                              nn (non-nil-readings er live)]
                          (when-let [fresh (seq (filter nn need))]
                            ;; the engine's context there, for classifying an extra oracle read there
                            (let [ectx (engine-context e @lapses log-lapsed)]
                              (doseq [r fresh]
                                (swap! seen assoc r {:pos p :ectx ectx
                                                     :values (into {} (for [k live :let [v (get-in er [k r])] :when (some? v)] [k {r v}]))}))))))
                      (println "step 2: at" p (str "(" (Math/round (/ (- (System/nanoTime) t0) 1e6)) " ms)") (if sample? "sample" "checkpoint"))
                      [acc (cond-> samples
                             sample? (assoc p {:er er :raw (engine-readings e true)
                                               :touches (touches-sound e shape)
                                               :ectx (engine-context e @lapses log-lapsed)}))]))
                  [empty-acc {}] stops))
        wall (/ (- (System/nanoTime) t0) 1e6)
        lease-head (binding [fold/*fetch* fetch rv/*fetch* fetch] (lease-at-head e (into {} (map (fn [[k l]] [k l])) leases)))
        ;; the stream fold's one-entry cache of a completed state holds the last accumulator
        _ (reset! @#'rv/completed-cache [nil nil])
        heap (heap-mb)
        cache-stats (cache-stats)
        entry-cached (entry-cache-counts)
        heap-no-cache (do (reset! rv/parse-cache {}) (heap-mb))
        heap-no-entry-caches (do (empty-entry-caches!) (heap-mb))
        rep (representable e)
        v (engine/value e)
        sizes (frequencies (map :ws (vals (get-in v [:state :base :ledger-entry]))))
        standing-sizes (frequencies (map :ws (vals (read-ok e :standing))))
        printed (into {} (for [r (concat r2-rels [:binding :slice-position :drain-position :claim-progress
                                                   :rebases-owed :claim-held :gate :gate-ops])]
                           [r (printed-chars e r)]))
        _ (println "step 2: stepped in" (Math/round wall) "ms; heap" heap "MB, without the parse cache" heap-no-cache
                   "MB, without today's entry caches too" heap-no-entry-caches "MB")
        rehome (clutch/rehomer)
        oracles (into (sorted-map)
                      (for [p targets]
                        (let [{:keys [er raw ectx]} (get samples p)
                              classify* #(classify home rehome ectx %1 %2 %3 %4 %5)
                              o (oracle-at home head p er classify* nil)]
                          (println "oracle at" p ":" (:workstreams o) "workstreams," (:gates o)
                                   "gates; [agree agree-non-nil disagree classes]" (summary-line (:comparison o)))
                          [p (-> o
                                 (assoc :discarded (discarded-with-readings er raw (:live o)))
                                 (dissoc :live))])))
        ;; a reading no sample agreed on a value of, read again where the engine first derived one
        unseen (into #{} (filter (fn [r] (every? #(zero? (get-in % [:comparison r :agree-non-nil] 0)) (vals oracles))))
                     (keys compared))
        extra (into (sorted-map)
                    (for [[p rs] (group-by #(get-in @seen [% :pos]) (filter #(get @seen %) unseen))
                          :when (not (contains? oracles p))]
                      (let [er (apply merge-with merge (map #(get-in @seen [% :values]) rs))
                            ectx (get-in @seen [(first rs) :ectx])
                            classify* #(classify home rehome ectx %1 %2 %3 %4 %5)
                            o (oracle-at home head p er classify* (set rs))]
                        (println "extra oracle at" p "for" rs ":" (summary-line (:comparison o)))
                        [p (dissoc o :live)])))
        groups (into {} (map (fn [[r gs]] [r (count gs)])) (get-in v [:state :rels]))
        standing-entries-rows (count (read-ok e :standing-entries))
        ;; the workstream whose standing was repaired on the most steps: on a copy whose largest
        ;; standing workstream was imported in one step, that one says nothing about growth
        standing-steps (frequencies (keep (fn [[w n]] (when (get n :standing) w))
                                          (map vector (:ws acc) (:rel-n acc))))
        ;; a copy whose standing never repaired has no workstream to replay
        standing-ws (when (seq standing-steps) (key (apply max-key val standing-steps)))
        replay-ws (if (contains? sizes replay-workstream) replay-workstream standing-ws)
        r4 {:by-tenth-of-history (by-tenth-of-history acc)
            :replay (if replay-ws (replay-cost acc replay-ws (loops-of home head replay-ws)) :not-exercised)
            :standing-span-wide (if standing-ws (standing-span-wide acc standing-ws) :not-exercised)
            :standing-span-wide-replay (if replay-ws (standing-span-wide acc replay-ws) :not-exercised)}
        ;; the live workstreams the log binds to no recipe at the head
        unbound (let [b (set (map :ws (vals (read-ok e :binding-live))))]
                  (count (remove b (map :ws (vals (read-ok e :ws-live))))))
        ;; last: it spends the engine
        held (heap-held-by! e [[:r3 r3-rels] [:r2 r2-rels] [:discard-rule discard-rels] [:r1 slice-rels]])
        _ (println "step 2: heap held by" held)
        result {:wall-ms wall
                :positions (count (:step-ns acc))
                :heap-mb heap
                :heap-mb-without-parse-cache heap-no-cache
                :heap-mb-without-entry-caches heap-no-entry-caches
                :heap-mb-held-by held
                :entry-caches entry-cached
                :parse-cache cache-stats
                :bindings (assoc bound :unbound-live-at-head unbound)
                :control-leases (count leases)
                :variant (or variant "r3")
                :jobs-stamped-unnamed (when split? @rv/stamped)
                :renewals (if sim (assoc (dissoc sim :posts) :simulated true) {:simulated false})
                :stand-in (let [mine (into {} (map (fn [l] [[(:ws l) (:loop l) (:until l)] l])) @lapses)
                                matched (filter #(contains? logged-lapses %) (keys mine))
                                ;; how much later the stand-in lapsed than control did, by commit time and position
                                deltas (for [k matched
                                             :let [{lat :at lpos :pos} (get logged-lapses k)
                                                   {sat :at spos :pos} (get mine k)]]
                                         {:ms (when (and lat sat) (- sat lat)) :positions (- spos lpos)})]
                            {:clock-from @clock-from
                             :lapses-posted (count @lapses)
                             :log-lapses (count logged-lapses)
                             :log-lapses-after-clock (count (filter #(some-> (:at %) pos?) (vals logged-lapses)))
                             :matching-log (count matched)
                             :log-only (count (remove (set (keys mine)) (keys logged-lapses)))
                             :stand-in-only (count (remove logged-lapses (keys mine)))
                             :lapse-delta-ms (dist (map #(* 1000000 %) (keep :ms deltas)))
                             :lapse-delta-positions (frequencies (map :positions deltas))
                             ;; how long after the lease it names each logged lapse was committed:
                             ;; control's lateness by the log's own clock (nil where its transaction
                             ;; carries no commit time)
                             :control-lapse-after-until-ms (vec (sort-by str (for [[[w l u] {:keys [at pos]}] logged-lapses]
                                                                               {:ws w :pos pos :until u :lapse-at at
                                                                                :after-until-ms (when at (- at u))})))
                             :stand-in-lapses (vec (for [k matched :let [{:keys [at pos]} (get mine k)]]
                                                     {:ws (first k) :pos pos :at at :until (nth k 2)
                                                      :after-until-ms (when at (- at (nth k 2)))}))
                             :examples (vec (take 5 @lapses))})
                :lease-at-head lease-head
                :touches-sound (into (sorted-map) (for [[p {:keys [touches]}] samples] [p touches]))
                :touches-every-position @untouched
                :step (dist (:step-ns acc))
                :alloc-per-step {:p50 (pct (:alloc acc) 0.5) :p99 (pct (:alloc acc) 0.99)}
                :rels (rel-dists acc (concat [:fact :ws-state :ws-jobs :ws-core-part] slice-rels discard-rels r2-rels r3-rels))
                :slice-step (step-cost acc slice-rels)
                :discard-step (step-cost acc discard-rels)
                :r2-step (into {:all (step-cost acc r2-rels)} (for [r r2-rels] [r (step-cost acc [r])]))
                :r3-step (into {:all (step-cost acc r3-rels)}
                               (for [[fam rs] across/families] [fam (step-cost acc rs)]))
                :flat-with-history (flat-with-history acc slice-rels)
                :r2-flat-with-history (into {:all (flat-with-history acc r2-rels)}
                                            (for [r r2-rels] [r (flat-with-history acc [r])]))
                ;; the same, on the workstream whose ledger grew over the most steps: does a reading
                ;; over a whole ledger cost more as that ledger grows?
                :r2-flat-on-growing-ledger (let [w (:ws (flat-with-history acc [:ledger-index]))]
                                             (into {} (for [r (into r2-rels [:slice-position :drain-position])]
                                                        [r (flat-with-history acc [r] w)])))
                :r3-flat-with-history (into {} (for [[fam rs] across/families] [fam (flat-with-history acc rs)]))
                :standing-entries-rows standing-entries-rows
                :r4 r4
                :groups groups
                :printed-chars printed
                :ledger-per-ws (when (seq sizes)
                                 {:max (apply max (vals sizes)) :p99 (pct (vals sizes) 0.99) :p50 (pct (vals sizes) 0.5)
                                  :ws (key (apply max-key val sizes))})
                :standing-per-ws (when (seq standing-sizes)
                                   {:max (apply max (vals standing-sizes)) :ws (key (apply max-key val standing-sizes))})
                :engine-undeclared (vec (sort-by pr-str (for [[[rel what] {:keys [ws] :as e}] @undeclared]
                                                           (-> e (dissoc :ws) (assoc :rel rel :read what :workstreams (count ws))))))
                :representable rep
                :oracle oracles
                :extra extra
                :first-derived (into (sorted-map) (map (fn [[r {:keys [pos]}]] [r pos])) @seen)}]
    (let [result (assoc result :exercised (exercised result))]
      (assoc result :evidence (evidence result))))))

;; ── entry point ──────────────────────────────────────────────────────────────

(defn- parse-args
  "`[:home h :at p … :out f :variant v :renewals r …]` as {:home h :at [p …] :out f :variant v …}."
  [args]
  (loop [[a & more] args opts {:at []}]
    (cond
      (nil? a) opts
      (= ":home" a) (recur (rest more) (assoc opts :home (first more)))
      (= ":out" a) (recur (rest more) (assoc opts :out (first more)))
      (#{":variant" ":renewals" ":budget-mb" ":only" ":tail" ":mode" ":idle-days" ":sweep" ":seeds" ":n" ":window" ":speed" ":hard-mb" ":soft-mb" ":inflate-at"} a) (recur (rest more) (assoc opts (keyword (subs a 1)) (first more)))
      (= ":at" a) (let [[ps rest*] (split-with #(re-matches #"\d+" %) more)]
                    (recur rest* (update opts :at into (map parse-long ps))))
      :else (throw (ex-info (str "unknown argument " a) {:args args})))))

(defn- use-copy-rehomer!
  "Read every path the copy's log names under the home it was copied from (its copy.edn's
   :source-home — a remote clutch's, say) as the same path under the copy's home, as the store
   reads a path under a home a clutch was carried from (`clutch/rehoming`): both the store the
   oracle opens and the bench's path classes read through it. A copy without copy.edn (taken
   before R3) is read as before."
  [home]
  (let [f (java.io.File. (str home "/copy.edn"))]
    (when (.exists f)
      (let [{:keys [source-home]} (edn/read-string (slurp f))
            orig clutch/rehoming]
        (when (and (string? source-home) (not= source-home home))
          (alter-var-root #'clutch/rehoming
                          (constantly
                           (fn []
                             (let [{:keys [rehome origins]} (orig)]
                               {:origins (vec (sort (distinct (conj origins source-home))))
                                :rehome
                                (fn [text]
                                  (cond
                                    (= text source-home) home
                                    (and (string? text) (str/starts-with? text (str source-home "/")))
                                    (str home (subs text (count source-home)))
                                    :else (rehome text)))})))))))))

(defn use-home!
  "Point this process at the copy `home` and answers its canonical path: refuses a home inside a
   live one (`oracle/refuse-live-home!`) before anything reads it, answers every core request in
   this process (`client/use-local!`), and redirects the home the readings read
   (`core/nido-root`) to the copy."
  [home]
  (let [home (str (.getCanonicalFile (java.io.File. ^String home)))]
    (oracle/refuse-live-home! home)
    (client/use-local!)
    (alter-var-root #'core/nido-root (constantly (constantly home)))
    ;; the clutch's home too: the registry the R2 readings read is the copy's projects.edn
    (alter-var-root #'core/nido-home (constantly (constantly home)))
    (use-copy-rehomer! home)
    home))

(defn- no-home!
  "Hold a process the bench gave no home yet apart from every live one: every core request is
   answered in this process, and reading the home throws until `use-home!` names a copy."
  []
  (client/use-local!)
  (let [none (fn [& _]
               (throw (ex-info "the bench REPL reads no home until (use-home! <copy>) names one"
                               {:refused :no-home})))]
    (alter-var-root #'core/nido-root (constantly none))
    (alter-var-root #'core/nido-home (constantly none))))

(defn- group-by-status
  "Readings by their evidence status, each status's readings sorted."
  [ev]
  (into (sorted-map) (for [[st rs] (group-by val ev)] [st (vec (sort (map key rs)))])))

(defn- spit-private!
  "Write `s` to the file `out`, readable by its owner alone: created with mode 600, or set to it
   when it exists. Refuses a symlink, which could name a file another user chose."
  [out s]
  (let [p (.toPath (java.io.File. ^String out))
        perms (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------")]
    (when (java.nio.file.Files/isSymbolicLink p)
      (throw (ex-info (str "refusing to write the results to " out ": it is a symlink")
                      {:refused :symlink :out out})))
    (if (java.nio.file.Files/exists p (make-array java.nio.file.LinkOption 0))
      (java.nio.file.Files/setPosixFilePermissions p perms)
      (java.nio.file.Files/createFile
       p (into-array java.nio.file.attribute.FileAttribute
                     [(java.nio.file.attribute.PosixFilePermissions/asFileAttribute perms)])))
    (spit out s)))

(defn run
  "Both steps over the copy at `home`; answers and writes the results, readable by their owner
   alone, with what failed under :failures. Refuses a home inside a live one (`use-home!`) before
   reading it, and a copy whose log is empty. A sampled position past the head is read at the head."
  [{:keys [home at out] :as opts}]
  (let [home (use-home! home)
        head (last-pos home)
        at (if (seq at) (vec (distinct (map #(min % head) at))) (vec (distinct (map #(* % (quot head 6)) (range 1 6)))))
        out (or out (str home "-r4.edn"))
        _ (println "bench over" home "head" head "sampled at" at "variant" (:variant opts "r3") "renewals" (:renewals opts "none"))
        r1 (step-1 home head)
        r2 (step-2 home head at (select-keys opts [:variant :renewals]))
        results {:home home :head head :at at :step-1 r1 :step-2 r2
                 :heap-delta-mb (- (:heap-mb r2) (:heap-mb r1))}
        results (assoc results :failures (failures results))]
    (println "evidence:" (pr-str (group-by-status (get-in results [:step-2 :evidence]))))
    (println "failures:" (if (seq (:failures results)) (pr-str (:failures results)) "none"))
    (spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint results))))
    (println "results written to" out)
    results))

(defn -main [& args]
  (try
    (case (first args)
      "run"  (let [r (run (parse-args (rest args)))]
               (shutdown-agents)
               (System/exit (if (seq (:failures r)) 1 0)))
      "measure" (let [r ((requiring-resolve 'nido.proto.readings.measure/run) (parse-args (rest args)))]
                  (shutdown-agents)
                  (System/exit (if (seq (:failures r)) 1 0)))
      "l2b" (let [r ((requiring-resolve 'nido.proto.readings.l2b/run) (parse-args (rest args)))]
              (shutdown-agents)
              (System/exit (if (pos? (:unexplained r 0)) 1 0)))
      "l2a" (let [r ((requiring-resolve 'nido.proto.readings.l2a/run) (parse-args (rest args)))]
              (shutdown-agents)
              (System/exit (if (pos? (:unexplained r 0)) 1 0)))
      "props" (let [{:keys [seeds n out]} (parse-args (rest args))
                    r ((requiring-resolve 'nido.proto.readings.bounded-props/run)
                       (cond-> {} seeds (assoc :seeds (parse-long seeds)) n (assoc :n (parse-long n))))]
                (pprint/pprint r)
                (when out (spit-private! out (with-out-str (pprint/pprint r))))
                (shutdown-agents)
                (System/exit (if (:ok r) 0 1)))
      "standing-props" (let [{:keys [seeds n out]} (parse-args (rest args))
                             r ((requiring-resolve 'nido.proto.readings.standing-props/run)
                                (cond-> {} seeds (assoc :seeds (parse-long seeds)) n (assoc :n (parse-long n))))]
                         (pprint/pprint r)
                         (when out (spit-private! out (with-out-str (pprint/pprint r))))
                         (shutdown-agents)
                         (System/exit (if (:ok r) 0 1)))
      "close-props" (let [{:keys [seeds n out]} (parse-args (rest args))
                          r ((requiring-resolve 'nido.proto.readings.close-props/run)
                             (cond-> {} seeds (assoc :seeds (parse-long seeds)) n (assoc :n (parse-long n))))]
                      (pprint/pprint r)
                      (when out (spit-private! out (with-out-str (pprint/pprint r))))
                      (shutdown-agents)
                      (System/exit (if (:ok r) 0 1)))
      "clear-props" (let [{:keys [seeds n out]} (parse-args (rest args))
                          r ((requiring-resolve 'nido.proto.readings.clear-props/run)
                             (cond-> {} seeds (assoc :seeds (parse-long seeds)) n (assoc :n (parse-long n))))]
                      (pprint/pprint r)
                      (when out (spit-private! out (with-out-str (pprint/pprint r))))
                      (shutdown-agents)
                      (System/exit (if (:ok r) 0 1)))
      "slice-props" (let [{:keys [seeds n out]} (parse-args (rest args))
                          r ((requiring-resolve 'nido.proto.readings.slice-props/run)
                             (cond-> {} seeds (assoc :seeds (parse-long seeds)) n (assoc :n (parse-long n))))]
                      (pprint/pprint r)
                      (when out (spit-private! out (with-out-str (pprint/pprint r))))
                      (shutdown-agents)
                      (System/exit (if (:ok r) 0 1)))
      "holds" (let [{:keys [home out]} (parse-args (rest args))
                    home (use-home! home)
                    scenario (requiring-resolve 'nido.proto.readings.holds/scenario)
                    on-copy (requiring-resolve 'nido.proto.readings.holds/on-copy)
                    t (System/nanoTime)
                    r {:simulated (vec (for [seed [1 2 3 4 5]] (scenario seed 2000)))
                       :on-copy (on-copy home)}
                    r (assoc r :ms (Math/round (/ (- (System/nanoTime) t) 1e6)))]
                (pprint/pprint (update r :simulated (partial mapv #(dissoc % :disagree))))
                (spit-private! (or out (str home "-r4-holds.edn"))
                               (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint r))))
                (shutdown-agents)
                (System/exit (if (and (every? (comp zero? :disagreements) (:simulated r)) (get-in r [:on-copy :agree])) 0 1)))
      "serving" (let [{:keys [home out]} (parse-args (rest args))
                      home (use-home! home)
                      r ((requiring-resolve 'nido.proto.readings.serving/on-copy) home)]
                  (pprint/pprint r)
                  (when out (spit-private! out (with-out-str (pprint/pprint r))))
                  (shutdown-agents)
                  (System/exit (if (:ok r) 0 1)))
      "repl" (let [port (some->> (second args) (re-matches #"\d+") parse-long)
                   {:keys [home]} (parse-args (drop (if port 2 1) args))]
               ;; Held apart before the first form is read: in-process core, the copy or no home.
               (if home (println "repl over" (use-home! home)) (no-home!))
               (server/start-server {:name "bench" :port (or port 5599)
                                     :accept 'clojure.core.server/repl})
               (println "repl up") (flush)
               @(promise))
      (do (println "usage: run :home <copy> [:at <pos> …] [:out <file>] [:variant jobs-split] [:renewals simulated]")
          (println "       measure :home <copy> [:budget-mb n] [:tail n] [:variant no-tiers] [:only items] [:out <file>]")
          (println "       l2a :home <copy> [:mode memory|check] [:idle-days 7] [:sweep 1000] [:budget-mb 64] [:out <file>]")
          (println "       props [:seeds 20] [:n 400] [:out <file>]")
          (println "       standing-props [:seeds 150] [:n 40] [:out <file>]")
          (println "       close-props [:seeds 8] [:n 40] [:out <file>]")
          (println "       clear-props [:seeds 8] [:n 40] [:out <file>]")
          (println "       slice-props [:seeds 6] [:n 30] [:out <file>]")
          (println "       serving :home <copy> [:out <file>]")
          (println "       repl [port] [:home <copy>]")
          (System/exit 2)))
    (catch clojure.lang.ExceptionInfo e
      (if (:refused (ex-data e))
        (do (binding [*out* *err*] (println (ex-message e)))
            (shutdown-agents)
            (System/exit 2))
        (throw e)))
    (catch Throwable e
      ;; Neither a refusal (2) nor failures found (1): the run itself broke.
      (binding [*out* *err*] (println "the bench broke:" (ex-message e)) (.printStackTrace e))
      (shutdown-agents)
      (System/exit 3))))
