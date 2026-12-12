(ns nido.proto.readings.bench
  "The readings bench (R1): Murmur stepped over a read-only copy of a clutch's log, its derived
   readings compared with today's functions over the same copy.

   `run :home <copy> [:at <pos> …] [:out <file>]`
   1. Step 1 — the engine over nido's vocabulary as declared (`nido.core.vocab/declaration`), to the
      head: wall time, per-position cost, heap after GC, whether its snapshot is representable, and
      its :ws-state accumulator against `nido.core.store/state` for every stream.
   2. Step 2 — the R1 slice (`nido.proto.readings.vocab`), stepped one position at a time with
      the cost of each relation's repairs, compared at each sampled position and the head with
      today's readings (`nido.proto.readings.oracle`).
   Writes every number and every disagreement as EDN to :out (default <copy>/../<name>-r1.edn),
   readable by its owner alone, with every reading that compared nothing at every sampled position
   — and step 1 when it compared no workstream — under :failures; a run with any exits 1. A copy
   whose log is empty is refused, and a refusal exits 2.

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
            [nido.core.client :as client]
            [nido.core.fold :as fold]
            [nido.core.store :as store]
            [nido.core.vocab :as cv]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.store :as mstore]
            [nido.libraries.murmur.vocab :as mv]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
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

(defn- open-log
  "The copy's log, read-only, with its reads capped at the position `cap` holds, and the ws of
   the newest transaction read kept in `last-ws`."
  [home vocab cap last-ws]
  (let [blobs (blob/directory (str home "/core/blobs") {:root home})
        lg (mlog/open (str home "/core/murmur.db") vocab {:read-only true :blobs blobs})
        read (get-in lg [:storage :read])
        capped (fn [from limit]
                 (let [c @cap
                       n (- c from)]
                   (if (pos? n)
                     (let [txs (read from (if limit (min limit n) n))]
                       (when-let [tx (peek txs)]
                         (reset! last-ws (some #(get-in % [:row :ws]) (:changes tx))))
                       txs)
                     [])))]
    {:log (assoc-in lg [:storage :read] capped) :blobs blobs :raw lg}))

(defn- raw-fetch
  "A blob's value as the log keeps it — no path resolved."
  [blobs]
  (fn [d] (cv/blob-value (or (blob/fetch blobs d) (throw (ex-info "a blob the log names is not held" {:digest d}))))))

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
   allocated bytes, ws, and each relation's repair ns. Answers acc; throws on a failed step."
  [e cap last-ws target acc]
  (let [orig @repair-var
        per (volatile! {})]
    (with-redefs-fn {repair-var (fn [vocab state pos rel plan gkey ops]
                                  (let [t (System/nanoTime)
                                        r (orig vocab state pos rel plan gkey ops)]
                                    (vswap! per update rel (fnil + 0) (- (System/nanoTime) t))
                                    r))}
      (fn []
        (loop [acc acc]
          (let [pos (get-in (engine/value e) [:state :pos])]
            (if (>= pos target)
              acc
              (do (reset! cap (inc pos))
                  (vreset! per {})
                  (let [a0 (allocated) t0 (System/nanoTime)
                        r (engine/step! e)
                        t (- (System/nanoTime) t0) a (- (allocated) a0)]
                    (when-let [f (:failed r)]
                      (throw (ex-info (str "the engine failed at " (:pos f) ": " (:why f)) {:failure f})))
                    (recur (-> acc
                               (update :step-ns conj t)
                               (update :alloc conj a)
                               (update :ws conj @last-ws)
                               (update :rel-ns conj @per))))))))))))

(def ^:private empty-acc {:step-ns [] :alloc [] :ws [] :rel-ns []})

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
   `home`: a string through the vocabulary's path resolver (`cv/path-under`), then every
   {:home-relative …} and rehomed path through `clutch/resolve-home-refs` — the store's `readable`."
  [home rehome a]
  (clutch/resolve-home-refs home (if (string? a) (cv/path-under {:home home} a) a) rehome))

(defn- path-diff?
  "Whether a leaf disagreement is only a path the store resolved under the copy's home and the
   engine holds as the log keeps it: the engine's value, resolved as the store resolves it, is the
   store's. Anything else is a real disagreement."
  [home rehome [_ a b]]
  (and (or (string? a) (map? a)) (= b (resolved home rehome a))))

(defn- generic-path [path] (mapv #(if (or (string? %) (number? %)) '_ %) path))

(defn step-1
  "The engine over nido's declared vocabulary on the copy at `home`, to the head, against the
   store's states."
  [home head]
  (let [vocab (checked cv/declaration)
        cap (atom 0) last-ws (atom nil)
        {:keys [log blobs]} (open-log home vocab cap last-ws)
        _ (println "step 1: heap before" (heap-mb) "MB")
        e (engine/engine {:log log :vocab vocab :policies {}})
        t0 (System/nanoTime)
        acc (binding [fold/*fetch* (raw-fetch blobs)] (step-to! e cap last-ws head empty-acc))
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
                     {:ws k :diffs (vec (take 5 (map (fn [[p a b]] [p (pr-str a) (pr-str b)]) o)))}))]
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

(defn engine-readings
  "Every workstream's R1 readings as the engine derives them at its position, by key."
  [e]
  (let [rd (fn [rel] (let [r (engine/read-rel e rel {})]
                       (or (:ok r) (throw (ex-info (str "reading " rel " failed") r)))))
        status (by-ws (rd :ws-status))
        asks (by-ws (rd :open-asks))
        owed (by-ws (rd :owed-blocker))
        owed-ops (by-ws (rd :owed-blocker-ops))
        grants (by-ws (rd :unspent-grants))
        index (group-by :ws (vals (rd :ledger-index)))
        wss (into (sorted-set) (concat (keys status) (keys index)))]
    (into {} (for [k wss
                   :let [s (get status k)]]
               [k {:activation (:activation s)
                   :pause-seq (:pause-seq s)
                   :closure (:closure s)
                   :open-asks (:asks (get asks k))
                   :owed-blocker (:seq (get owed k))
                   :owed-blocker-ops (:seq (get owed-ops k))
                   :unspent-grants (:grants (get grants k))
                   :ledger (->> (get index k) (sort-by :seq) (mapv #(dissoc % :ws :content-digest)) not-empty)}]))))

(def ^:private compared
  "Each engine reading and the oracle reading it is compared with."
  {:activation :activation :pause-seq :pause-seq :closure :closure :open-asks :open-asks
   :owed-blocker :owed-blocker :owed-blocker-ops :owed-blocker :unspent-grants :unspent-grants
   :ledger :ledger})

(defn compare-readings
  "Engine readings `er` against oracle readings `or*` (ws → {:readings …}): per reading, how many
   workstreams agree, how many of those agree on a value that is not nil, and every one that does
   not agree. A reading that agrees on no value that is not nil — every workstream agreeing only by
   both being nil, or no workstream to compare at all — has compared nothing, so it is marked
   :compared-nothing."
  [er or*]
  (into (sorted-map)
        (for [[mine theirs] compared]
          (let [rows (for [[k {:keys [readings]}] or*
                           :let [a (get-in er [k mine]) b (get readings theirs)]]
                       [k (= a b) a b])
                agree-non-nil (count (filter (fn [[_ ok a]] (and ok (some? a))) rows))]
            [mine (cond-> {:agree (count (filter second rows))
                           :agree-non-nil agree-non-nil
                           :disagree (vec (for [[k ok a b] rows :when (not ok)] {:ws k :engine a :oracle b}))}
                    (zero? agree-non-nil) (assoc :compared-nothing true))]))))

(defn failures
  "Everything the run counts as failed: step 1 comparing no workstream's state, and every reading
   that compared nothing at every sampled position (`compare-readings`'s :compared-nothing at
   each) — so a copy with no workstream to compare fails rather than passing on no evidence. A
   reading nil everywhere early in the log — no open ask yet — is not a failure while a later
   position agrees on something it derives. Disagreements are reported in the results, not
   counted here."
  [{:keys [step-1 step-2]}]
  (let [by-reading (group-by first (for [[_ {:keys [comparison]}] (:oracle step-2)
                                         [r {:keys [compared-nothing]}] comparison]
                                     [r compared-nothing]))]
    (into (if (and step-1 (empty? (:agreement step-1))) [{:step 1 :compared-nothing true}] [])
          (for [[r flags] (sort-by key by-reading)
                :when (every? (comp true? second) flags)]
            {:reading r :compared-nothing true}))))

(defn- discarded-with-readings
  "Workstreams today's functions read as none (discarded, or without identity) for which the
   engine derives a reading anyway, by reading."
  [er live-keys]
  (let [dead (remove (set live-keys) (keys er))]
    {:workstreams (count dead)
     :with-reading (into {} (for [r [:activation :pause-seq :closure :open-asks :owed-blocker :unspent-grants]]
                              [r (count (filter #(some? (get-in er [% r])) dead))]))}))

(defn- flat-with-history
  "The slice's repair cost on the steps of the stream whose ledger took the most steps — those the
   slice repaired — by tenth of its history: does a step cost more as the stream's history grows?"
  [acc rels]
  (let [cost (fn [per] (reduce + 0 (keep #(get per %) rels)))
        steps (map vector (:ws acc) (:rel-ns acc))
        [top n] (first (sort-by (comp - val) (frequencies (keep (fn [[w per]] (when (pos? (cost per)) w)) steps))))
        mine (vec (keep (fn [[w per]] (let [c (cost per)] (when (and (= w top) (pos? c)) c))) steps))
        tenth (max 1 (quot (count mine) 10))]
    {:ws top :steps n
     :by-tenth (vec (for [[i part] (map-indexed vector (partition-all tenth mine))]
                      (assoc (dist part) :tenth i)))}))

(def ^:private slice-rels (vec (remove #{:open-asks} rv/relations)))

(defn step-2
  "The R1 slice stepped over the copy at `home` to the head, compared with today's readings at
   each position of `at` and at the head."
  [home head at]
  (let [vocab (checked rv/declaration)
        cap (atom 0) last-ws (atom nil)
        {:keys [log blobs]} (open-log home vocab cap last-ws)
        fetch (raw-fetch blobs)
        _ (reset! rv/parse-cache {}) _ (reset! rv/stats {:hits 0 :misses 0})
        _ (println "step 2: heap before" (heap-mb) "MB")
        e (engine/engine {:log log :vocab vocab :policies {}})
        targets (vec (distinct (concat (sort at) [head])))
        t0 (System/nanoTime)
        [acc samples]
        (binding [fold/*fetch* fetch rv/*fetch* fetch]
          (reduce (fn [[acc samples] p]
                    (let [acc (step-to! e cap last-ws p acc)]
                      (println "step 2: at" p (str "(" (Math/round (/ (- (System/nanoTime) t0) 1e6)) " ms)"))
                      [acc (assoc samples p (engine-readings e))]))
                  [empty-acc {}] targets))
        wall (/ (- (System/nanoTime) t0) 1e6)
        heap (heap-mb)
        cache @rv/parse-cache
        cache-chars (reduce + 0 (map (fn [[_ v]] (count (pr-str v))) cache))
        _ (reset! rv/parse-cache {})
        heap-no-cache (heap-mb)
        _ (reset! rv/parse-cache cache)
        rep (representable e)
        v (engine/value e)
        sizes (frequencies (map :ws (vals (get-in v [:state :base :ledger-entry]))))
        _ (println "step 2: stepped in" (Math/round wall) "ms; heap" heap "MB, without the parse cache" heap-no-cache)
        oracles (into (sorted-map)
                      (for [p targets]
                        (let [t (System/nanoTime)
                              s (oracle/open-at (str home "/core/core.db") (when (not= p head) p))
                              opened (/ (- (System/nanoTime) t) 1e6)]
                          (try
                            (let [live (oracle/workstream-keys s)
                                  o (into (sorted-map) (map (fn [k] [k (oracle/readings s k)])) live)
                                  er (get samples p)
                                  cmp (compare-readings er o)]
                              (println "oracle at" p ":" (count live) "workstreams; [agree agree-non-nil disagree]"
                                       (into {} (map (fn [[r {:keys [agree agree-non-nil disagree compared-nothing]}]]
                                                       [r (cond-> [agree agree-non-nil (count disagree)]
                                                            compared-nothing (conj :COMPARED-NOTHING))]))
                                             cmp))
                              [p {:open-ms opened
                                  :oracle-ms (/ (- (System/nanoTime) t) 1e6)
                                  :workstreams (count live)
                                  :comparison cmp
                                  :undeclared (into {} (for [[k {:keys [undeclared]}] o :when (seq undeclared)] [k undeclared]))
                                  :threw (into {} (for [[k {:keys [threw]}] o :when (seq threw)] [k threw]))
                                  :discarded (discarded-with-readings er live)}])
                            (finally (store/close s))))))]
    {:wall-ms wall
     :positions (count (:step-ns acc))
     :heap-mb heap
     :heap-mb-without-parse-cache heap-no-cache
     :parse-cache {:entries (count cache) :printed-chars cache-chars
                   :unparsed (count (filter #(= ::rv/unparsed (val %)) cache))
                   :stats @rv/stats}
     :step (dist (:step-ns acc))
     :alloc-per-step {:p50 (pct (:alloc acc) 0.5) :p99 (pct (:alloc acc) 0.99)}
     :rels (rel-dists acc (into [:fact :ws-state] slice-rels))
     :slice-step (dist (remove zero? (map (fn [per] (reduce + 0 (keep #(get per %) slice-rels))) (:rel-ns acc))))
     :flat-with-history (flat-with-history acc slice-rels)
     :groups (into {} (map (fn [[r gs]] [r (count gs)])) (get-in v [:state :rels]))
     :ledger-per-ws (when (seq sizes)
                      {:max (apply max (vals sizes)) :p99 (pct (vals sizes) 0.99) :p50 (pct (vals sizes) 0.5)
                       :ws (key (apply max-key val sizes))})
     :representable rep
     :oracle oracles}))

;; ── entry point ──────────────────────────────────────────────────────────────

(defn- parse-args
  "`[:home h :at p … :out f]` as {:home h :at [p …] :out f}."
  [args]
  (loop [[a & more] args opts {:at []}]
    (cond
      (nil? a) opts
      (= ":home" a) (recur (rest more) (assoc opts :home (first more)))
      (= ":out" a) (recur (rest more) (assoc opts :out (first more)))
      (= ":at" a) (let [[ps rest*] (split-with #(re-matches #"\d+" %) more)]
                    (recur rest* (update opts :at into (map parse-long ps))))
      :else (throw (ex-info (str "unknown argument " a) {:args args})))))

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
    home))

(defn- no-home!
  "Hold a process the bench gave no home yet apart from every live one: every core request is
   answered in this process, and reading the home throws until `use-home!` names a copy."
  []
  (client/use-local!)
  (alter-var-root #'core/nido-root
                  (constantly (fn [& _]
                                (throw (ex-info "the bench REPL reads no home until (use-home! <copy>) names one"
                                                {:refused :no-home}))))))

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
  [{:keys [home at out]}]
  (let [home (use-home! home)
        head (last-pos home)
        at (if (seq at) (vec (distinct (map #(min % head) at))) (vec (distinct (map #(* % (quot head 6)) (range 1 6)))))
        out (or out (str home "-r1.edn"))
        _ (println "bench over" home "head" head "sampled at" at)
        r1 (step-1 home head)
        r2 (step-2 home head at)
        results {:home home :head head :at at :step-1 r1 :step-2 r2}
        results (assoc results :failures (failures results))]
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
      "repl" (let [port (some->> (second args) (re-matches #"\d+") parse-long)
                   {:keys [home]} (parse-args (drop (if port 2 1) args))]
               ;; Held apart before the first form is read: in-process core, the copy or no home.
               (if home (println "repl over" (use-home! home)) (no-home!))
               (server/start-server {:name "bench" :port (or port 5599)
                                     :accept 'clojure.core.server/repl})
               (println "repl up") (flush)
               @(promise))
      (do (println "usage: run :home <copy> [:at <pos> …] [:out <file>] | repl [port] [:home <copy>]")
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
