(ns tasks.nido-metrology-cmd
  "`bb nido:metrology:show` — what Metrology has measured, for a person.

     bb nido:metrology:show                                   every unit the store holds, its last values
     bb nido:metrology:show :unit host :metric :host/load1    one series: last value, p50/p95/max over the window
     bb nido:metrology:show :unit <u> :metric <m> :window 6h  … over another window (s, m, h or d)
     bb nido:metrology:show :unit <u> :metric :jvm/threads :label 4242   one labelled series (a JVM's pid,
                                                              a database's name); without :label, each in turn

   Every number is computed by nido.metrology.series, the functions any later reader uses; a
   window older than the raw tier keeps is read from a coarser tier, and says which.

   Ends in -cmd because its path, nido:metrology, would otherwise pair with the nido.metrology
   namespaces."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.metrology.series :as series]
   [nido.metrology.store :as store]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.platform.task-args :as task-args]))

(defn- window-ms [w]
  (if-let [[_ n u] (re-matches #"(\d+)([smhd])" (str w))]
    (* (parse-long n) ({"s" 1000 "m" 60000 "h" 3600000 "d" 86400000} u))
    (throw (ex-info (str "A window is a number and s, m, h or d — not " (pr-str w)) {:window w}))))

(defn- fmt [metric v]
  (cond (nil? v) "—"
        (str/ends-with? (name metric) "-bytes") (proc/human-bytes (long v))
        (and (number? v) (not (integer? v))) (format "%.3f" (double v))
        :else (str v)))

(def ^:private headline
  "The metrics the listing shows a unit by, in order, where the unit has them."
  [:host/load1 :host/mem-available-bytes :host/swap-used-bytes :host/io-controller
   :disk/free-bytes :unit/mem-bytes :unit/pids :jvm/heap-used-bytes :jvm/live-count
   :pg/connections :dir/size-bytes])

(defn- ago [ms]
  (cond (< ms 120000) (str (quot ms 1000) "s ago")
        (< ms 7200000) (str (quot ms 60000) "m ago")
        :else (str (quot ms 3600000) "h ago")))

(defn- list-units
  "Every unit the store holds in any tier, with the newest value of each headline metric it has —
   whichever pass wrote it, a directory's hourly one included — and how old its newest point is."
  [root now]
  (let [latest (store/latest root now)]
    (if (empty? latest)
      (println "The store at" root "holds no points — is the intake host running?")
      (doseq [[u by-metric] (sort-by key latest)]
        (let [one (fn [m label {:keys [v tier partial]}]
                    (str (name m) (when label (str "[" label "]")) " " (fmt m v)
                         (when-not (= :raw tier) (str " (" (name tier) " last)"))
                         (when partial " (partial)")))
              shown (for [m headline
                          [label pt] (sort-by (comp str key) (get by-metric m))]
                      (one m label pt))
              newest (apply max (for [by-label (vals by-metric) pt (vals by-label)] (:t pt)))]
          (println (str u (when (seq shown) (str "  " (str/join "  " shown))) "  · " (ago (- now newest)))))))))

(defn- show-series [root unit metric label window now]
  (let [w (store/read-window root unit metric (- now (window-ms window)) now label)
        pts (:points w)
        raw? (= :raw (:tier w))
        stats (series/window-stats pts)]
    (println (str unit " " metric (when label (str " [" label "]")) " over " window " · tier " (name (:tier w))
                  (when-not raw? " (bucket aggregates: p50/p95 of bucket means, max of bucket maxima)")))
    (if (zero? (:n stats))
      ;; A metric whose pass runs less often than the window is long (a directory's, hourly) still
      ;; has a last value: the newest any tier retains.
      (if-let [{:keys [t v tier partial]} (get-in (store/latest root now) [unit metric label])]
        (println "  no points in this window · last " (fmt metric v)
                 (str "(" (ago (- now t)) (when-not (= :raw tier) (str ", " (name tier) " tier")) ")")
                 (if partial "· partial" ""))
        (println "  no points in this window"))
      (do (println "  last " (fmt metric (:last stats)))
          (println "  p50  " (fmt metric (:p50 stats)))
          (println "  p95  " (fmt metric (:p95 stats)))
          (println "  max  " (fmt metric (:max stats)))
          (println "  n    " (:n stats) (name (:over stats)))
          (when (:partial stats)
            (println "  partial — summed over the unit's live members only: what exited members did is not in it"))))))

(defn- show-metric
  "The series of `unit`'s `metric`: the one `label` names, else each label the store retains for it
   in turn — a JVM's pid, a database's name — or the one unlabelled series."
  [root unit metric label window now]
  (let [labels (if label [label] (sort-by str (keys (get-in (store/latest root now) [unit metric]))))]
    (doseq [l (or (seq labels) [nil])]
      (show-series root unit metric l window now))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show-cmd
  "bb nido:metrology:show [:unit <u>] [:metric <m>] [:label <l>] [:window 1h] — the units and
   their last values, or a metric's series — one label's, else each in turn — with last value,
   p50, p95 and max over the window and its tier."
  [& args]
  (let [[_ {:keys [unit metric label window root] :or {window "1h"}}] (task-args/split-args args #{:unit :root :label})
        ;; the store the intake host's collector keeps (nido.coordinator.daemon.collector)
        root (or root (str (fs/path (core/nido-home) "metrology")))
        now (System/currentTimeMillis)]
    (if (and unit metric)
      (show-metric root (str unit) (keyword (str/replace (str metric) #"^:" "")) (some-> label str) (str window) now)
      (list-units root now))))
