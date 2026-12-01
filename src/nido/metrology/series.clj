(ns nido.metrology.series
  "The math over a series: window statistics, rates and spikes. Pure functions of values, which
   every reader of the store shares — the show task and any later read model compute the same
   numbers through here.

   HIDES the percentile interpolation, how a counter reset is read, and the robust spike
   threshold.")

(defn- percentile
  "The `q` quantile (0..1) of `sorted` (ascending, non-empty), interpolated linearly between the
   closest ranks: rank q·(n−1), as most tools compute it (numpy's default, R's type 7)."
  [sorted q]
  (let [n (count sorted)
        r (* q (dec n))
        lo (long (Math/floor r))
        hi (min (dec n) (inc lo))
        f (- r lo)]
    (+ (double (nth sorted lo)) (* f (- (double (nth sorted hi)) (double (nth sorted lo)))))))

(defn- bucket? [v] (and (map? v) (contains? v :count) (contains? v :sum)))

(defn ^{:malli/schema [:=> [:cat [:sequential :any]] :map]}
  window-stats
  "p50, p95, max, mean and last over a window's `values`, and how many there were: {:n :p50 :p95
   :max :mean :last :over}. `values` are numbers — raw points' values, :over :points — or a coarse tier's
   bucket aggregates ({:min :max :sum :count :last}), :over :buckets: then p50 and p95 are of the
   bucket means, max is the largest bucket maximum, the mean the buckets' sums over their counts —
   exact, as if every point were held — and last the newest bucket's last, never a figure read as
   if raw. A raw point may also be given whole ({:t :v}). Where any point or bucket
   is :partial (a figure missing what it could not see), so are the stats: :partial true. An
   empty window answers {:n 0 :over …} and nothing else."
  [values]
  (let [values (vec values)
        buckets? (boolean (some bucket? values))
        over (if buckets? :buckets :points)
        v #(if (map? %) (:v %) %)]
    (if (empty? values)
      {:n 0 :over over}
      (let [central (if buckets?
                      (mapv #(/ (double (:sum %)) (max 1 (:count %))) values)
                      (mapv (comp double v) values))
            sorted (vec (sort central))]
        (cond-> {:n    (count values)
                 :over over
                 :p50  (percentile sorted 0.5)
                 :p95  (percentile sorted 0.95)
                 :max  (if buckets? (double (apply max (map :max values))) (peek sorted))
                 :mean (if buckets?
                         (/ (reduce + (map #(double (:sum %)) values))
                            (max 1 (reduce + (map :count values))))
                         (/ (reduce + central) (count central)))
                 :last (double (if buckets? (:last (peek values)) (v (peek values))))}
          (some #(and (map? %) (:partial %)) values) (assoc :partial true))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :any]] [:vector :any]]}
  rates
  "Per-second rates of a counter `series` — {:t <epoch ms> :v <cumulative count>}, in time order —
   one {:t :rate} per point after the first, at that point's :t, :partial true where either point
   it is taken over is. A value below its predecessor is
   a reset (a restarted process, a recreated cgroup): the counter began again from 0, so that
   interval's rate is the new value over the interval, never negative. Points sharing a :t yield
   none."
  [series]
  (vec (for [[a b] (partition 2 1 series)
             :let [dt (/ (- (double (:t b)) (double (:t a))) 1000.0)]
             :when (pos? dt)]
         (cond-> {:t (:t b)
                  :rate (/ (if (< (double (:v b)) (double (:v a)))
                             (double (:v b))
                             (- (double (:v b)) (double (:v a))))
                           dt)}
           (or (:partial a) (:partial b)) (assoc :partial true)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :any]] :map]}
  increase
  "How much a counter grew over `series`, in time order: points ({:t :v}) or a coarse tier's
   buckets ({:t :last …}, each read at its last value). The sum of each step's rise, a value
   below its predecessor read as a reset from 0 as `rates` reads it, so the answer is never
   negative and is the sum of `rates` times their intervals; steps sharing a :t add nothing.
   {:increase x :n n}, :partial true where any point or bucket is; {:increase nil :n 0} over no
   points — the sum of no rises is no figure — and 0 over one."
  [series]
  (let [pts (vec series)
        v #(double (if (contains? % :last) (:last %) (:v %)))]
    (cond-> {:n (count pts)
             :increase (when (seq pts)
                         (reduce + 0.0 (for [[a b] (partition 2 1 pts)
                                             :when (> (:t b) (:t a))]
                                         (if (< (v b) (v a)) (v b) (- (v b) (v a))))))}
      (some :partial pts) (assoc :partial true))))

(defn- median [xs] (percentile (vec (sort (map double xs))) 0.5))

(defn- threshold
  "The distance from `m`, the median of `xs`, past which a value is a spike: 3 × 1.4826 × the
   median absolute deviation (a consistent estimate of σ for normal data); where that is 0 — more
   than half the window equal — 3 × 1.2533 × the mean absolute deviation from the median; where
   both are 0, 0, so any value other than the window's common one is a spike."
  [xs m]
  (let [devs (map #(Math/abs (- (double %) m)) xs)
        mad (median devs)]
    (if (pos? mad)
      (* 3 1.4826 mad)
      (let [meanad (/ (reduce + devs) (count xs))]
        (if (pos? meanad) (* 3 1.2533 meanad) 0.0)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :any] :int] [:vector :any]]}
  spikes
  "The points of `series` ({:t :v}, in time order) that are spikes against the `window` points
   before them: each point with a full trailing window whose distance from that window's median
   exceeds the robust threshold — 3 × 1.4826 × MAD, else 3 × 1.2533 × the mean absolute deviation
   from the median, and where both are 0 any value differing from the window's common one. Each
   flagged point is answered with :median and :threshold beside its own keys."
  [series window]
  (let [pts (vec series)]
    (vec (for [i (range window (count pts))
               :let [xs (map :v (subvec pts (- i window) i))
                     m (median xs)
                     th (threshold xs m)
                     p (nth pts i)
                     d (Math/abs (- (double (:v p)) m))]
               :when (if (zero? th) (not= m (double (:v p))) (> d th))]
           (assoc p :median m :threshold th)))))
