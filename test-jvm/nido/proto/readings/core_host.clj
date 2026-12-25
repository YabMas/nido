(ns nido.proto.readings.core-host
  "Layer 11 on a copy: the core's own derivation (`nido.core.derivation`) under the core's
   production flags, over a copy of a clutch's home it may write to.

   `fold :home <copy>`    deletes what the copy keeps of its readings, starts the derivation and
                          times it from start to caught up — the whole log folded under
                          nido's vocabulary — then starts it again over what it kept, and once
                          more after a stop part of the way through a whole fold. With `:compare true`
                          every admitted stream's state is compared with the store's, resolved as the
                          store reads it (the store's states and the engine then share the heap, so
                          its figures are not the fold's); `:whole-only true` stops after the first;
                          `:flush` folds with another :flush-positions than the policy's, and `:batch`
                          with another :batch: `:batch 1` steps one transaction at a time, as the core
                          does when each commit is an update of its own, and says how long the updates of
                          each tenth of the history took. The restart is timed with the parses it kept,
                          and once more without them.
   `commits :home <copy>` commits the copy's last `:window` transactions again (3000), through the
                          core's writer and store, each `:speed` times faster than recorded (30) and
                          no wait longer than `:max-gap` ms (500). `:arm` is `without`, no derivation;
                          `with`, one caught up before the window begins; or `folding`, one folding the
                          whole log meanwhile; or `paired`, blocks of `:block` commits (100) by turns
                          with one that follows and one not told, so both see the same load; `:swap true` gives
                          each arm the other's commits, some being longer whoever follows. With `:at-load`
                          it gets ready, then waits until the machine's load is that, for at most
                          `:wait-min` minutes (60). Reported: how long each commit took and how long its
                          sender waited for the answer.

   `reads :home <copy>`   what a reader of the core sees meanwhile: a process of its own
                          (`nido.proto.readings.core-reads`) asks the core's read socket what the board
                          and Needs you ask of it, while commits are replayed as above. Phases of
                          `:phase-s` seconds (45): following and not, in the order with, without,
                          without, with, `:rounds` times (2); then none, a whole fold, a whole fold,
                          none, `:folds` times (2). Reported per arm: each kind of read, how long a
                          commit takes to reach a subscriber, and the commits.
   `rebuild :home <copy>` a start after an edit of the namespaces in `:edit` (nido.core.domain,
                          comma-separated), the log folded again over the parses kept, the core's own store open
                          in the same process: how long, and the heap at its highest.

   Each says the load as it started and as it ended. `commits` and `reads` cut the copy's log at the
   window's start, so a copy serves one run."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [nido.core.code-key :as code-key]
            [nido.core.derivation :as derivation]
            [nido.core.fold :as fold]
            [nido.core.policy :as policy]
            [nido.core.read :as read]
            [nido.core.store :as store]
            [nido.core.streams :as streams]
            [nido.core.vocab :as vocab]
            [nido.core.writer :as writer]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.guard :as guard]
            [nido.libraries.murmur.parse :as parse]
            [nido.libraries.murmur.vocab :as mvocab]
            [nido.platform.clutch :as clutch]
            [nido.proto.readings.bench :as bench])
  (:import (java.lang.management ManagementFactory)
           (java.sql DriverManager)))

(def ^:private lat-summary @(requiring-resolve 'nido.proto.readings.guard/lat-summary))

(defn- load-now []
  (let [f (io/file "/proc/loadavg")]
    (if (.isFile f) (str/join " " (take 3 (str/split (String. (java.nio.file.Files/readAllBytes (.toPath f))) #" ")))
        (str (.getSystemLoadAverage (java.lang.management.ManagementFactory/getOperatingSystemMXBean))))))

(defn- gc-ms []
  (reduce + (map #(.getCollectionTime ^java.lang.management.GarbageCollectorMXBean %)
                 (java.lang.management.ManagementFactory/getGarbageCollectorMXBeans))))

(defn- start! [home commits]
  (derivation/start {:home home :commits commits
                     :code (let [root (System/getProperty "user.dir")] #(code-key/of-tree root))}))

(defn- drop-readings!
  "Delete what the copy at `home` keeps of its readings, or of them the files whose name starts with
   `only`."
  [home & [only]]
  (doseq [^java.io.File f (.listFiles (io/file home "core" "readings"))
          :when (str/starts-with? (.getName f) (or only ""))]
    (io/delete-file f))
  (io/delete-file (io/file home "core" "derivation.edn") true))

(defn- await-until [f]
  (loop [] (or (f) (do (Thread/sleep 20) (recur)))))

(defn- caught-up
  "The derivation `x`'s seconds to the log's end, once it is there."
  [x]
  (await-until #(let [s @(:status x)]
                  (when (= :failed (:state s)) (throw (ex-info "the derivation failed" s)))
                  (:caught-up-s s))))

(defn- undeclared
  "The reads of an entry the derivation `x` made in a relation not declared to read one, by relation."
  [x]
  (some-> @(:life x) :parses parse/metrics :undeclared))

(defn- figures [x]
  (merge (select-keys @(:status x) [:from :position :caught-up-s :resident :evicted :halts])
         {:undeclared (undeclared x)
          :heap-after-collection-mb (do (System/gc) (guard/after-collection-mb))}))

(defn- by-tenth
  "The updates `steps`, each [position ns], by the tenth of the history to `head` they fall in: how many,
   how many of them took over 100 ms, and how long they took."
  [steps head]
  (vec (for [[t xs] (sort-by key (group-by (fn [[pos _]] (min 9 (quot (* 10 (dec pos)) head))) steps))
             :let [ns (sort (map second xs)) n (count ns)
                   ms #(/ (Math/round (/ (double %) 1e5)) 10.0)
                   at #(ms (nth ns (min (dec n) (long (* % n)))))]]
         {:tenth (inc t) :n n :over-100-ms (count (filter #(< 100e6 %) ns)) :p50 (at 0.5) :p99 (at 0.99) :max (ms (last ns))})))

(defn- compared
  "Every admitted stream the derivation `x` does not hold as the store under `home` serves it."
  [home x]
  (let [s (store/open-reader (str home "/core/core.db"))
        rehome (clutch/rehomer)
        e (:engine @(:life x))
        leaves @#'bench/leaf-diffs
        resolved @#'bench/resolved
        blobs (blob/directory (str home "/core/blobs") {:root home})]
    (try
      ;; a state an edit left to be computed is computed here, on the reading thread
      (binding [fold/*fetch* #(vocab/blob-value (blob/fetch blobs %))]
        (let [heads (:ok (derivation/read-rel x :ws-state {:part :head}))
              wss (filter streams/read? (store/workstreams s))
              held (fn [ws] (fold/state (engine/fold-accumulator (engine/value e) :ws-state [ws])))
              bad (for [ws wss
                        :let [ds (remove (fn [[_ a b]] (= b (resolved home rehome a)))
                                         (leaves (held ws) (store/state s ws) []))]
                        :when (seq ds)]
                    [ws (mapv first (take 3 ds))])]
          {:streams (count wss) :held (count heads) :disagree (count bad) :first (vec (take 5 bad))
           :not-admitted-held (count (remove (fn [[k _]] (streams/read? k)) (keys heads)))}))
      (finally (store/close s)))))

(defn- timed!
  "Count into the answered atom the seconds each named act of the engine takes from here on."
  [vars]
  (let [spent (atom {})]
    (doseq [v vars :let [f @v]]
      (alter-var-root v (constantly (fn [& args]
                                      (let [t (System/nanoTime)]
                                        (try (apply f args)
                                             (finally (swap! spent update (:name (meta v)) (fnil + 0.0) (/ (- (System/nanoTime) t) 1e9)))))))))
    spent))

(defn- sizes
  "What the copy at `home` keeps of its readings on disk, in MB, by file."
  [home]
  (into (sorted-map) (map (fn [^java.io.File f] [(.getName f) (quot (.length f) 1048576)])) (.listFiles (io/file home "core" "readings"))))

(defn- highest
  "Call `f`; answers {:value :s :gc-ms :used-mb :after-collection-mb}, the heap at its highest while it
   ran: all of it in use, read every few ms, and what the collections in between left."
  [f]
  (let [rt (Runtime/getRuntime) used (atom 0) after (atom 0) done (atom false)
        beans (ManagementFactory/getGarbageCollectorMXBeans)
        look! (fn []
                (swap! used max (- (.totalMemory rt) (.freeMemory rt)))
                (doseq [^com.sun.management.GarbageCollectorMXBean b beans :let [i (.getLastGcInfo b)]
                        :when (and i (pos? (.getId i)))]
                  (swap! after max (reduce + (map #(.getUsed ^java.lang.management.MemoryUsage (val %))
                                                  (filter #(str/starts-with? (key %) "G1") (.getMemoryUsageAfterGc i)))))))
        _ (dotimes [_ 2] (System/gc))
        t (doto (Thread. ^Runnable #(while (not @done) (look!) (Thread/sleep 3))) (.setDaemon true) (.start))
        gc0 (gc-ms) t0 (System/nanoTime)
        v (try (f) (finally (reset! done true) (.join t)))
        s (/ (- (System/nanoTime) t0) 1e9)]
    {:value v :s s :gc-ms (- (gc-ms) gc0) :used-mb (quot @used 1048576) :after-collection-mb (quot @after 1048576)}))

(defn fold-run [{:keys [home compare flush batch whole-only]}]
  (when flush (alter-var-root #'policy/table assoc-in [:derivation :flush-positions] (parse-long flush)))
  (when batch (alter-var-root #'policy/table assoc-in [:derivation :batch] (parse-long batch)))
  (let [begun (load-now)
        spent (timed! [#'engine/step! #'engine/flush! #'engine/sweep! #'guard/soften!])
        steps (atom [])
        ;; each update: the position it reached, and how long it took
        _ (when (= "1" batch)
            (let [step! engine/step!]
              (alter-var-root #'engine/step!
                              (constantly (fn [e & more]
                                            (let [t (System/nanoTime) r (apply step! e more) ns (- (System/nanoTime) t)]
                                              (when (pos? (count (:ok r)))
                                                (swap! steps conj [(get-in (engine/value e) [:state :pos]) ns]))
                                              r))))))
        go! (fn []
              (let [gc0 (gc-ms)
                    {x :value :as h} (highest #(let [x (start! home nil)] (caught-up x) x))]
                [x (assoc (figures x) :gc-ms (- (gc-ms) gc0) :highest (select-keys h [:used-mb :after-collection-mb]))]))
        _ (drop-readings! home)
        [x whole] (go!)
        whole (assoc whole :spent-s @spent :store-mb (sizes home))
        whole (cond-> whole (seq @steps) (assoc :by-tenth (by-tenth @steps (:position whole))))
        same (when compare (compared home x))]
    (derivation/stop! x)
    (if whole-only
      {:load [begun (load-now)] :whole whole :compared same}
      (let [again! (fn [] (let [[x f] (go!)] (derivation/stop! x) f))
            kept (again!)
            ;; the log folded again over the parses a start kept, as after a landing that moves relations:
            ;; before they are dropped, as a restart without them parses again only what it steps
            _ (drop-readings! home "groups")
            refolded (again!)
            _ (drop-readings! home "parses")
            cold (again!)
            _ (drop-readings! home)
            x (start! home nil)
            part (await-until #(let [p (:flushed @(:status x) 0)] (when (< (quot (:position whole) 2) p) p)))
            _ (derivation/stop! x)
            resumed (assoc (again!) :killed-after part)]
        {:load [begun (load-now)] :whole whole :restart kept :restart-without-parses cold
         :folded-again-over-its-parses refolded :killed-and-resumed resumed :compared same}))))

(defn- cut!
  "Drop every transaction of the log under `home` after `pos`."
  [home pos]
  (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" home "/core/murmur.db"))]
    ;; a transaction left without its changes would name no stream
    (doseq [table ["murmur_change" "murmur_tx"]]
      (with-open [st (.prepareStatement c (str "DELETE FROM " table " WHERE pos > ?"))]
        (.setLong st 1 (long pos))
        (.executeUpdate st)))))

(defn commits-run [{:keys [home arm window speed max-gap block at-load wait-min swap]}]
  (let [window (parse-long (or window "3000")) speed (parse-double (or speed "30")) max-gap (parse-double (or max-gap "500"))
        block (parse-long (or block "100"))
        db (str home "/core/core.db")
        head (@#'bench/last-pos home)
        txs (store/history db "" (fn [acc h] (let [acc (conj acc h)] (if (< window (count acc)) (subvec acc 1) acc))) [])
        _ (cut! home (- head window))
        _ (drop-readings! home)
        s (store/open db)
        x (atom nil)
        told? (atom true)
        in (atom nil)
        took (atom {}) waited (atom {})
        commit! store/commit!
        _ (alter-var-root #'store/commit!
                          (constantly (fn [s b] (let [t (System/nanoTime) r (commit! s b)]
                                                  (swap! took update @in conj (- (System/nanoTime) t)) r))))
        w (writer/start s {:publish (fn [cs] (when @told? (some-> @x (derivation/changed! cs))))
                           ;; the outcome of each command is the one its transaction recorded
                           :decide (fn [_ c] [(:state c) (:events c) nil])})
        at-end! (fn [] (derivation/changed! @x [{:pos (store/position s)}])
                  (await-until #(= (store/position s) (:position @(:status @x)))))]
    (when (not= "without" arm) (reset! x (start! home (:commit-times w))))
    (when (#{"with" "paired"} arm) (caught-up @x))
    (System/gc)
    ;; ready, it waits for the machine's own work to bring the load
    (when at-load
      (let [until (+ (System/currentTimeMillis) (* 60000 (parse-long (or wait-min "60"))))]
        (while (and (< (parse-double (first (str/split (load-now) #" "))) (parse-double at-load))
                    (< (System/currentTimeMillis) until))
          (Thread/sleep 5000))))
    (let [loads (atom [(load-now)]) gc0 (gc-ms) t0 (System/currentTimeMillis)
          refused (atom [])]
      (loop [[tx & more] txs prev-at nil n 0]
        (when tx
          (when (zero? (mod n block))
            (swap! loads conj (load-now))
            (if (= "paired" arm)
              ;; blocks in the order with, without, without, with: a load that drifts weighs on both
              (let [with? (contains? (if swap #{1 2} #{0 3}) (mod (quot n block) 4))]
                (when with? (at-end!))
                (reset! told? with?)
                (reset! in (if with? :with :without)))
              (reset! in (keyword arm))))
          (when (= "folding" arm) (reset! in (if (:caught-up-s @(:status @x)) :caught-up :folding)))
          (let [gap (if (and prev-at (:at tx)) (max 0 (- (:at tx) prev-at)) 1000)]
            (Thread/sleep (long (min max-gap (/ gap speed))))
            (let [t (System/nanoTime)
                  o @(writer/submit! w {:key (str "bench/" n) :ws (:ws tx)
                                        :command {:command :again :events (:events tx) :state (:state tx)}})]
              (swap! waited update @in conj (- (System/nanoTime) t))
              (when-not (:position o) (swap! refused conj n))
              (recur more (or (:at tx) prev-at) (inc n))))))
      (let [ones (map #(parse-double (first (str/split % #" "))) (conj @loads (load-now)))
            r {:arm arm :window window :wall-s (quot (- (System/currentTimeMillis) t0) 1000) :gc-ms (- (gc-ms) gc0)
               :load {:start (first ones) :end (last ones) :min (reduce min ones) :max (reduce max ones)
                      :mean (/ (Math/round (* 10.0 (/ (reduce + ones) (count ones)))) 10.0)}
               :commit (update-vals @took lat-summary) :answer (update-vals @waited lat-summary)
               :not-committed (count @refused)}
            r (if-let [x @x]
                (do (when (= "folding" arm) (caught-up x))
                    (at-end!)
                    (assoc r :derivation (assoc (figures x) :failure (:failure @(:status x)))))
                r)]
        (some-> @x derivation/stop!)
        (writer/stop! w)
        (store/close s)
        r))))

;; ── what a reader sees ───────────────────────────────────────────────────────

(defn- reader!
  "Start the reading process against `socket`, for `project`: it appends to `out` until killed."
  [socket project out]
  (.start (doto (ProcessBuilder. ^java.util.List
                                 [(str (System/getProperty "java.home") "/bin/java") "--enable-native-access=ALL-UNNAMED" "-Xmx2g"
                                  "-cp" (System/getProperty "java.class.path")
                                  "clojure.main" "-m" "nido.proto.readings.core-reads" socket project (str out)])
            (.redirectErrorStream true)
            (.redirectOutput (io/file (str out ".err"))))))

(defn- read-samples [out]
  (with-open [r (io/reader out)]
    (into [] (keep (fn [l] (let [[k at v] (str/split l #" ")]
                             (when v [(keyword k) (parse-long at) (parse-long v)]))))
          (line-seq r))))

(defn reads-run [{:keys [home window speed max-gap phase-s rounds folds at-load wait-min project]}]
  (let [window (parse-long (or window "8000")) speed (parse-double (or speed "12")) max-gap (parse-double (or max-gap "500"))
        phase-ms (* 1000 (parse-long (or phase-s "45")))
        db (str home "/core/core.db")
        head (@#'bench/last-pos home)
        txs (atom (store/history db "" (fn [acc h] (let [acc (conj acc h)] (if (< window (count acc)) (subvec acc 1) acc))) []))
        _ (cut! home (- head window))
        _ (drop-readings! home)
        s (store/open db)
        ;; the socket's path is capped near 104 bytes
        sock (str "/tmp/nido-bench-read-" (.pid (java.lang.ProcessHandle/current)) ".sock")
        rd (read/serve! {:store s :socket sock})
        x (atom nil) told? (atom true) in (atom nil)
        commits (atom []) answered (atom {})
        commit! store/commit!
        _ (alter-var-root #'store/commit!
                          (constantly (fn [s b] (let [t (System/nanoTime) r (commit! s b)]
                                                  (swap! commits conj [@in (- (System/nanoTime) t)]) r))))
        w (writer/start s {:publish (fn [cs]
                                      (let [at (System/currentTimeMillis)]
                                        (swap! answered into (map (fn [c] [(:pos c) at])) cs))
                                      ((:publish rd) cs)
                                      (when @told? (some-> @x (derivation/changed! cs))))
                           :decide (fn [_ c] [(:state c) (:events c) nil])})
        out (io/file home "reads.out")
        p (reader! sock (or project "brian") out)
        loads (atom []) phases (atom []) n (atom 0) prev-at (atom nil)
        one! (fn []
               (let [tx (or (peek @txs) (throw (ex-info "the window is used up" {:n @n})))
                     gap (if (and @prev-at (:at tx)) (max 0 (- (:at tx) @prev-at)) 1000)]
                 (Thread/sleep (long (min max-gap (/ gap speed))))
                 @(writer/submit! w {:key (str "bench/" @n) :ws (:ws tx)
                                     :command {:command :again :events (:events tx) :state (:state tx)}})
                 (swap! txs pop) (swap! n inc) (reset! prev-at (or (:at tx) @prev-at))))
        phase! (fn [arm over?]
                 (reset! in arm)
                 (let [t0 (System/currentTimeMillis) l0 (load-now) gc0 (gc-ms)]
                   (while (not (over? t0)) (one!))
                   (swap! phases conj {:arm arm :from t0 :to (System/currentTimeMillis) :load [l0 (load-now)] :gc-ms (- (gc-ms) gc0)
                                       :heap-after-collection-mb (guard/after-collection-mb)})))
        timed (fn [t0] (<= (+ t0 phase-ms) (System/currentTimeMillis)))
        at-end! (fn [] (derivation/changed! @x [{:pos (store/position s)}])
                  (await-until #(= (store/position s) (:position @(:status @x)))))]
    (swap! txs #(vec (rseq %)))
    (try
      (reset! x (start! home (:commit-times w)))
      (caught-up @x)
      (System/gc)
      (await-until #(if-not (.isAlive p)
                      (throw (ex-info "the reading process ended" {:said (slurp (str out ".err"))}))
                      (< 20 (count (when (.isFile out) (read-samples out))))))
      (when at-load
        (let [until (+ (System/currentTimeMillis) (* 60000 (parse-long (or wait-min "60"))))]
          (while (and (< (parse-double (first (str/split (load-now) #" "))) (parse-double at-load))
                      (< (System/currentTimeMillis) until))
            (Thread/sleep 5000))))
      (dotimes [_ (parse-long (or rounds "2"))]
        (doseq [arm [:following :not-following :not-following :following]]
          (when (= :following arm) (at-end!))
          (reset! told? (= :following arm))
          (phase! arm timed)))
      (derivation/stop! @x) (reset! x nil) (reset! told? true)
      (dotimes [_ (parse-long (or folds "2"))]
        (doseq [arm [:none :folding :folding :none]]
          (if (= :none arm)
            (phase! arm timed)
            (do (drop-readings! home)
                (reset! x (start! home (:commit-times w)))
                (phase! arm (fn [_] (let [st @(:status @x)]
                                      (when (= :failed (:state st)) (throw (ex-info "the derivation failed" st)))
                                      (:caught-up-s st))))
                (swap! phases (fn [ps] (conj (pop ps) (merge (peek ps) (select-keys @(:status @x) [:caught-up-s :halts])))))
                (derivation/stop! @x) (reset! x nil)))))
      (finally (.destroyForcibly p) (.waitFor p)))
    (let [samples (read-samples out)
          arm-at (fn [from to] (some #(when (<= (:from %) from to (:to %)) (:arm %)) @phases))
          ms->ns #(* 1000000 (long %))
          per-arm (reduce (fn [m [k at v]]
                            (if (= :feed k)
                              ;; at is the position, v when it arrived
                              (if-let [sent (get @answered at)]
                                (if-let [arm (arm-at sent v)] (update-in m [k arm] (fnil conj []) (ms->ns (- v sent))) m)
                                m)
                              (if-let [arm (arm-at at (+ at (quot v 1000000)))] (update-in m [k arm] (fnil conj []) v) m)))
                          {} samples)]
      ((:close rd)) (writer/stop! w) (store/close s)
      {:commits @n :errors (let [e (slurp (str out ".err"))] (subs e 0 (min 2000 (count e))))
       :window-left (count @txs)
       :phases (mapv #(-> % (assoc :s (quot (- (:to %) (:from %)) 1000)) (dissoc :from :to)) @phases)
       :reads (update-vals per-arm #(update-vals % lat-summary))
       :commit (update-vals (group-by first @commits) #(lat-summary (mapv second %)))})))

;; ── a start after an edit ────────────────────────────────────────────────────

(defn- live-mb [] (dotimes [_ 3] (System/gc)) (let [rt (Runtime/getRuntime)] (quot (- (.totalMemory rt) (.freeMemory rt)) 1048576)))

(defn rebuild-run [{:keys [home edit compare]}]
  (let [begun (load-now)
        root (System/getProperty "user.dir")
        sources (code-key/sources root "libraries" "resources" "src")
        keyed #(code-key/code-keys % (code-key/pins root))
        code (keyed sources)
        ;; as the release that carries the edit keys it: what requires the namespace moves with it
        edited (keyed (reduce (fn [m n] (update m (symbol n) #(str (or % (throw (ex-info "no such namespace" {:ns n}))) "\n(def edited 1)\n")))
                              sources (str/split (or edit "nido.core.domain") #",")))
        hashes #(:hashes (:ok (mvocab/vocabulary (assoc vocab/declaration :code %))))
        moved (let [a (hashes code) b (hashes edited)] (vec (sort (remove #(= (a %) (b %)) (keys b)))))
        ;; the streams away whose state is to be computed again when it is next asked for
        stale #(count (:stale (:state (engine/value (:engine @(:life %))))))
        go! (fn [code] (let [x (derivation/start {:home home :code (constantly code)})] (caught-up x) x))
        _ (drop-readings! home)
        bare (live-mb)
        s (store/open (str home "/core/core.db"))
        with-store (live-mb)
        x (go! code)
        whole (figures x)
        _ (derivation/stop! x)
        again (highest #(go! code))
        again-stale (stale (:value again))
        read-again (when compare (highest #(compared home (:value again))))
        _ (derivation/stop! (:value again))
        r (highest #(go! edited))
        x (:value r)
        after (assoc (figures x) :stale (stale x))
        read (when compare (highest #(compared home x)))]
    (derivation/stop! x)
    (store/close s)
    {:max-heap-mb (quot (.maxMemory (Runtime/getRuntime)) 1048576) :load [begun (load-now)]
     :edited {:keys (count (filter (fn [[k v]] (not= v (get code k))) edited)) :relations moved}
     :live-mb {:before-the-store bare :with-the-store with-store} :fold whole
     :unchanged-start (assoc (dissoc again :value) :stale again-stale :every-state-read read-again) :start-after-the-edit (assoc (dissoc r :value) :figures after)
     :every-state-read read}))

(defn -main [verb & args]
  (let [{:keys [home] :as opts} (into {} (for [[k v] (partition 2 args)] [(keyword (subs k 1)) v]))
        opts (assoc opts :home (bench/use-home! home))]
    (when-not (.isFile (io/file (:home opts) "scratch-copy"))
      (println "refusing to write to" (:home opts) "- it is not marked as a scratch copy (a file named scratch-copy)")
      (System/exit 2))
    (pprint/pprint (case verb "fold" (fold-run opts) "commits" (commits-run opts)
                     "reads" (reads-run opts) "rebuild" (rebuild-run opts)))
    (shutdown-agents)
    (System/exit 0)))
