(ns nido.core.latency
  "How long one repeated act took lately: a histogram any thread adds to without a lock, read as its
   middle, its 99th percentile and its longest.

   HIDES how a duration is counted: eight buckets to each doubling, so a percentile is at most an
   eighth above the time it stands for. Two halves take turns: `turn!` empties the older one and
   counts into it from then on, so a summary covers what was added since the turn before the last."
  (:import (java.util.concurrent.atomic AtomicInteger AtomicLong)))

(def ^:private buckets (* 8 64))

(defn- bucket
  "The bucket of `ns` nanoseconds: its power of two, and the three bits after its first. What took
   years counts as one bucket."
  ^long [^long ns]
  (let [ns (min (bit-shift-left 1 61) (max 8 ns))
        e (- 63 (Long/numberOfLeadingZeros ns))]
    (+ (* 8 e) (bit-and 7 (unsigned-bit-shift-right ns (- e 3))))))

(defn- upper-ns
  "The longest duration bucket `b` counts."
  ^long [^long b]
  (let [e (quot b 8)]
    (dec (bit-shift-left (+ 9 (rem b 8)) (- e 3)))))

(defn ^{:malli/schema [:=> [:cat] :map]} window
  "An empty histogram."
  []
  {:halves (vec (repeatedly 2 (fn [] (vec (repeatedly buckets #(AtomicLong. 0)))))) :now (AtomicInteger. 0)})

(defn ^{:malli/schema [:=> [:cat :map :int] :nil]} add!
  "Count one act that took `ns` nanoseconds. Takes no lock and does no I/O."
  [{:keys [halves now]} ns]
  (.incrementAndGet ^AtomicLong (nth (nth halves (.get ^AtomicInteger now)) (bucket (long ns))))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :nil]} turn!
  "Forget the older half and count into it from here on. One thread turns a window; an act another
   adds as it turns may be forgotten with it."
  [{:keys [halves now]}]
  (let [other (- 1 (.get ^AtomicInteger now))]
    (doseq [c (nth halves other)] (.set ^AtomicLong c 0))
    (.set ^AtomicInteger now (int other)))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:map [:n :int] [:p50-ms :double] [:p99-ms :double] [:max-ms :double]]]]} summary
  "How many acts the window holds, and in milliseconds what half and 99 in 100 of them took at most,
   and the longest; nil when it holds none."
  [{:keys [halves]}]
  (let [counts (apply mapv (fn [& cs] (reduce + (map #(.get ^AtomicLong %) cs))) halves)
        n (reduce + counts)
        ms #(/ (Math/round (/ (upper-ns %) 1e4)) 100.0)
        at (fn [q] (let [rank (max 1 (long (Math/ceil (* q n))))]
                     (loop [b 0 seen 0]
                       (let [seen (+ seen (nth counts b))]
                         (if (>= seen rank) (ms b) (recur (inc b) seen))))))]
    (when (pos? n) {:n n :p50-ms (at 0.5) :p99-ms (at 0.99) :max-ms (at 1.0)})))
