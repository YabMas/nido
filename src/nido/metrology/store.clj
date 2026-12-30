(ns nido.metrology.store
  "Keep points and unit lifecycle events on local disk, at a raw resolution and at coarser tiers.

   HIDES the on-disk layout, the segment files and their rotation, how a tier's buckets are
   aggregated, and when an expired segment is removed. Nothing is rewritten: a pass's points are
   appended once, and a tier bucket is appended once it has closed — its minute two minutes past
   and no pass that began in it still being read — one aggregate per series and bucket
   (min, max, sum, count, last, first and first-t) — a series being a unit, a metric and, where the point carries
   one, its label (a JVM's pid, a database's name). Retention removes whole segments, each tier keeping its
   own span: raw 48 hours, 1 minute 14 days, 1 hour 400 days — and a segment the next tier has
   not yet aggregated past it, until it has.

   Layout under the root, every segment named by the epoch ms its span begins at:
     raw/<5-minute start>.tsv  t unit metric v partial label  — every point appended
     1m/<hour start>.tsv       bucket unit metric min max sum count last partial label
     1h/<day start>.tsv        the same, per hour, folded from the 1m tier
     fast/<day start>.edn      {:at :covered} of each :fast pass
     events/<day start>.tsv    at unit appeared|vanished
   Text a person can read with less and grep.

   It stores what the samplers read and knows nothing of work: a unit is a name. Which clutch's
   store holds the machine's agent conversations — `agents-clutch?`, `agent-store-root` — is
   answered here too, so the collector writing them and a reader of them agree on it."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.presence :as presence]
   [nido.platform.sealed :as sealed]))

(def ^:private minute 60000)
(def ^:private hour (* 60 minute))
(def ^:private day (* 24 hour))

(def tiers
  "Each tier: its bucket width, the span one segment file holds, and how long it is kept."
  {:raw {:bucket nil    :segment (* 5 minute) :keep (* 48 hour)}
   :1m  {:bucket minute :segment hour         :keep (* 14 day)}
   :1h  {:bucket hour   :segment day          :keep (* 400 day)}})

(def ^:private side-logs
  {:fast   {:segment day :keep (* 14 day)}
   :events {:segment day :keep (* 400 day)}})

(def ^:private grace
  "How long after a minute closes before its bucket is aggregated: a pass is stamped when it
   starts and appended when it ends, so a slow one lands after the minute it began in."
  (* 2 minute))

(defn- floor-to [t w] (* w (quot t w)))

(defn- dir [root k] (str (fs/path root (name k))))

(defn- seg-path [root k span t ext] (str (fs/path (dir root k) (str (floor-to t span) ext))))

(def ^:private write-lock (Object.))

(defn- append-lines! [path lines]
  (when (seq lines)
    (fs/create-dirs (fs/parent path))
    (with-open [w (java.io.FileWriter. ^String path true)]
      (doseq [l lines] (.write w ^String l) (.write w "\n")))))

(defn- segments
  "Segment files of `k` under `root` as [[start path] …], oldest first: none only where its
   directory is known not to exist (`presence/directory?`), and a throw where that cannot be told."
  [root k]
  (let [d (dir root k)]
    (if (presence/directory? d)
      (->> (fs/list-dir d)
           (keep (fn [p] (when-let [s (some->> (fs/file-name p) str (re-matches #"(\d+)\.\w+") second parse-long)]
                           [s (str p)])))
           (sort-by first)
           vec)
      [])))

(defn- overlapping
  "Segments of `k` whose span (each `span` long) meets [from, to)."
  [root k span from to]
  (filter (fn [[s _]] (and (< s to) (> (+ s span) from))) (segments root k)))

(defn- ->num
  "A column as a number, or nil where it is absent or not one — never a throw: a reader of the
   store parses what it is handed (`nido.coordinator.view.machine/gather`), so a row is kept with
   what it holds rather than dropped here."
  [s]
  (when (string? s) (if (re-find #"[.eE]|NaN|Inf" s) (parse-double s) (parse-long s))))

(defn- ->long [s] (when (string? s) (parse-long s)))

(defn- in-span?
  "Whether a row stamped `t` falls in [from, to): never where `t` is not an integer. With
   `untimed?`, a row whose time is not an integer is kept too, for a reader that parses rows
   itself to leave out and list — no comparison is made on it here."
  ([t from to] (and (int? t) (<= from t) (< t to)))
  ([t from to untimed?] (or (and untimed? (not (int? t))) (in-span? t from to))))

(def ^:private parsed
  "The last few parsed segment files, keyed by path, size and mtime: a file only grows, so a reader
   re-parses only one that moved. Bounded — the collector runs for weeks."
  (atom {}))

(def ^:private parsed-max 12)

(defn- read-lines [path parse]
  (let [f (java.io.File. ^String path)
        k [path (.length f) (.lastModified f)]]
    (or (get @parsed k)
        (let [v (if (.exists f)
                  (with-open [r (io/reader f)]
                    (into [] (keep #(try (parse %) (catch Exception _ nil))) (line-seq r)))
                  [])]
          (swap! parsed (fn [m] (let [m (into {} (remove (fn [[[p]]] (= p path))) m)]
                                  (assoc (if (>= (count m) parsed-max) {} m) k v))))
          v))))

(defn- unit-lines
  "The rows of the segment at `path` whose unit begins with `prefix`, parsed with `parse`: every
   other row is passed over before it is parsed, so a reader of a few series does not pay for the
   machine's. Not kept in the parse cache — the rows a prefix keeps are a reader's, not the file's.
   A kept row that does not parse throws, naming the segment and the row: a reader of a few series
   reads them whole or says it could not, never a part of them as if it were all."
  [path parse prefix]
  (let [f (java.io.File. ^String path)
        pre (str prefix)]
    (if (presence/present? f)
      (with-open [r (io/reader f)]
        (into [] (keep (fn [^String l]
                         (let [i (.indexOf l "\t")]
                           (when (and (pos? i) (.startsWith l pre (inc i)))
                             (try (parse l)
                                  (catch Exception e
                                    (throw (ex-info (str "segment " path " holds a row that does not parse: "
                                                         (pr-str l))
                                                    {:path path :row l} e))))))))
              (line-seq r)))
      [])))

;; ── raw points ───────────────────────────────────────────────────────────────

(defn- metric-str [m] (subs (str m) 1))

;; Every text field of a row — a unit, a metric, a label — is written escaped, so a tab, newline or
;; backslash in it (a directory's path, a database's name) reads back as itself and never splits
;; the row. A label column is empty for none and `=` then the label for one, so the empty label is
;; kept apart from no label.

(def ^:private escapes {"\\" "\\\\" "\t" "\\t" "\n" "\\n" "\r" "\\r"})

(defn- esc [s] (str/replace (str s) #"[\\\t\n\r]" escapes))

(defn- unesc [s] (when (string? s) (str/replace s #"\\(.)" (fn [[_ c]] (case c "t" "\t" "n" "\n" "r" "\r" c)))))

(defn- label-col [label] (if (some? label) (str "=" (esc label)) ""))

(defn- with-label
  "`x` with label `label` — none where it is nil."
  [x label]
  (cond-> x (some? label) (assoc :label label)))

(defn- col-label
  "The label a row's label column names: nil where it is empty or absent."
  [s]
  (when (and s (str/starts-with? s "=")) (unesc (subs s 1))))

(defn- point-line [{:keys [t unit metric v partial label]}]
  (str/join "\t" [t (esc unit) (esc (metric-str metric)) v (if partial 1 0) (label-col label)]))

(defn- parse-point [line]
  (let [[t unit metric v partial label] (str/split line #"\t")]
    (cond-> (with-label {:t (->long t) :unit (unesc unit) :metric (some-> (unesc metric) keyword) :v (->num v)}
              (col-label label))
      (= "1" partial) (assoc :partial true))))

(defn- raw-points
  "The raw points in [from, to); with `untimed?`, those whose time is not an integer as well; with
   `prefix`, only those whose unit begins with it, the others passed over unparsed."
  ([root from to] (raw-points root from to false nil))
  ([root from to untimed?] (raw-points root from to untimed? nil))
  ([root from to untimed? prefix]
   (for [[_ p] (overlapping root :raw (get-in tiers [:raw :segment]) from to)
         pt (if prefix (unit-lines p parse-point prefix) (read-lines p parse-point))
         :when (in-span? (:t pt) from to untimed?)]
     pt)))

;; ── buckets ──────────────────────────────────────────────────────────────────

(defn- bucket-line [{:keys [t unit metric min max sum count last partial label first first-t]}]
  (str/join "\t" [t (esc unit) (esc (metric-str metric)) min max sum count last (if partial 1 0) (label-col label)
                  first first-t]))

(defn- parse-bucket
  "A bucket row. A row written before buckets kept their first reading has no :first or :first-t."
  [line]
  (let [[t unit metric mn mx sum n last partial label first first-t] (str/split line #"\t")]
    (cond-> (with-label {:t (->long t) :unit (unesc unit) :metric (some-> (unesc metric) keyword)
                         :min (->num mn) :max (->num mx) :sum (->num sum) :count (->long n) :last (->num last)}
              (col-label label))
      (= "1" partial) (assoc :partial true)
      (and (seq first) (seq first-t)) (assoc :first (->num first) :first-t (parse-long first-t)))))

(defn- tier-buckets
  "`tier`'s buckets starting in [from, to); with `untimed?`, those whose start is not an integer
   as well; with `prefix`, only those whose unit begins with it, the others passed over unparsed."
  ([root tier from to] (tier-buckets root tier from to false nil))
  ([root tier from to untimed?] (tier-buckets root tier from to untimed? nil))
  ([root tier from to untimed? prefix]
   (for [[_ p] (overlapping root tier (get-in tiers [tier :segment]) from to)
         b (if prefix (unit-lines p parse-bucket prefix) (read-lines p parse-bucket))
         :when (in-span? (:t b) from to untimed?)]
     b)))

(defn- aggregate
  "One bucket per series — unit, metric and label — of `width` from `xs`, each either a point ({:t :v}) or a finer
   bucket ({:t :min :max :sum :count :last :first :first-t}), in time order — :partial true where
   any of what it folds is, so a partial reading stays marked at every tier — with its first
   reading, :first, and the time of the point it was read from, :first-t, so a reader knows a
   series' value at a given pass and whether it had one then, which :min does not say."
  [xs width]
  (->> xs
       (group-by (juxt #(floor-to (:t %) width) :unit :metric :label))
       (map (fn [[[t unit metric label] ys]]
              (let [ys (sort-by :t ys)
                    b? (contains? (first ys) :count)]
                (cond-> (with-label {:t t :unit unit :metric metric
                         :min (apply min (map (if b? :min :v) ys))
                         :max (apply max (map (if b? :max :v) ys))
                         :sum (reduce + (map (if b? :sum :v) ys))
                         :count (reduce + (map (if b? :count (constantly 1)) ys))
                         :last ((if b? :last :v) (last ys))}
                                    label)
                  (some :partial ys) (assoc :partial true)
                  (or (not b?) (contains? (first ys) :first-t))
                  (assoc :first ((if b? :first :v) (first ys)) :first-t ((if b? :first-t :t) (first ys)))))))
       (sort-by (juxt :t :unit #(metric-str (:metric %)) #(str (:label %))))))

(defn- whole-row?
  "Whether row `x` names its series and holds a number for every value — what the store's own
   uses (`aggregate`, `latest`, `read-window`) need. A row that is not stays where it was written, never folded
   upward; `read-span` and `events` hand it on for their reader to list."
  [x]
  (and (string? (:unit x)) (keyword? (:metric x))
       (if (contains? x :count)
         (and (int? (:count x)) (every? number? (map x [:min :max :sum :last])))
         (number? (:v x)))))

(def ^:private watermarks
  "The newest bucket each tier has written, per root, once read: {[root tier] bucket-start}."
  (atom {}))

(defn- newest-start
  "The latest bucket start a row of the segment at `path` holds, or nil: each row's first column
   alone, so asking costs no parse of a segment that holds a machine's hour."
  [path]
  (with-open [r (io/reader path)]
    (reduce (fn [m ^String l]
              (let [i (.indexOf l "\t")
                    t (when (pos? i) (parse-long (subs l 0 i)))]
                (if (and t (or (nil? m) (> t m))) t m)))
            nil (line-seq r))))

(defn- written-through
  "The start of the newest bucket tier `tier` holds under `root`, or nil."
  [root tier]
  (let [k [root tier]]
    (if (contains? @watermarks k)
      (get @watermarks k)
      (let [w (some-> (segments root tier) peek second newest-start)]
        (swap! watermarks assoc k w)
        w))))

(def ^:private catch-up
  "The most of its source one run of a tier reads, so a store left without a downsample for a day
   catches up over several runs rather than reading it all at once."
  {:1m hour :1h day})

(defn- downsample-tier!
  "Append every `tier` bucket that closed by `until` and is not yet written, aggregated from
   `source` (raw points or the finer tier's buckets), at most `catch-up` of it per run."
  [root tier until]
  (let [width (get-in tiers [tier :bucket])
        span (get-in tiers [tier :segment])
        source (if (= tier :1m) :raw :1m)
        earliest (some-> (segments root source) first first)
        from (if-let [w (written-through root tier)] (+ w width) (some-> earliest (floor-to width)))
        to (when from (min (floor-to until width) (+ from (catch-up tier))))]
    (when (and from (< from to))
      (let [xs (if (= source :raw) (raw-points root from to) (tier-buckets root :1m from to))
            bs (aggregate (filter whole-row? xs) width)]
        (doseq [[seg group] (group-by #(floor-to (:t %) span) bs)]
          (append-lines! (seg-path root tier span seg ".tsv") (map bucket-line group)))
        (swap! watermarks assoc [root tier] (- to width))))))

(def ^:private feeds
  "The coarser tier each tier's segments are aggregated into."
  {:raw :1m :1m :1h})

(defn- folded-to
  "The time up to which every bucket of tier `k` under `root` is written in the tier it feeds, or
   Long/MIN_VALUE where that tier holds none."
  [root k]
  (let [down (feeds k)]
    (if-let [w (written-through root down)] (+ w (get-in tiers [down :bucket])) Long/MIN_VALUE)))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  left-by-a-move
  "The files of the store at `root`, relative to it, a move of the store to another machine leaves
   where they are: every segment finer than the hour tier's whose buckets are all written in the
   tier it feeds — the rule retention removes one by (`expire!`), without the wait — and every
   record of :fast passes but the newest segment's, which holds the pass the next one is compared
   with, so a unit that ended with the move is recorded vanished. What no coarser tier holds yet,
   the hour tier, the lifecycle events and `agents-unread` go with the store, so a store moved
   without these folds on where it left off, and no series loses an hour."
  [root]
  (let [rel #(str (fs/relativize root %))]
    (vec (concat (for [k (keys feeds)
                       :let [span (get-in tiers [k :segment]) to (folded-to root k)]
                       [s p] (segments root k) :when (<= (+ s span) to)]
                   (rel p))
                 (map (comp rel second) (butlast (segments root :fast)))))))

(defn- expire!
  "Remove every whole segment of `k` whose span ended `keep` or more before `now` — and, for a tier
   that feeds a coarser one, only once every bucket of its span has been written there: a segment
   the coarser tier's catch-up has not yet reached is kept past its retention until it has, so no
   point leaves the store unaggregated."
  [root k span keep now]
  (let [cut (- now keep)
        cut (if (feeds k) (min cut (folded-to root k)) cut)]
    (doseq [[s p] (segments root k) :when (<= (+ s span) cut)]
      (fs/delete-if-exists p))))

(def ^:private last-fast
  "The coverage of the newest :fast pass each root holds, once read: {root #{unit}}."
  (atom {}))

(def ^:private open-passes
  "The start of every pass still being read, per root: {root {token at}}. A minute a pass began in
   is not closed while it runs, up to `hold-deadline`, since its points are stamped with its start."
  (atom {}))

(def hold-deadline
  "How long after it starts a pass may hold its minutes open. A pass still being read past it —
   a tool that hangs — loses its hold, so the tiers go on closing, and appends nothing."
  (* 15 minute))

(declare append!)

(defn ^{:malli/schema [:=> [:cat :string :int fn?] :map]}
  holding-open
  "Read one pass that starts at `at` with `read-pass` and append what it answers, the minute of
   `at` and every later one held open meanwhile: no downsample closes a bucket the pass's points can
   still land in. A pass `read-pass` answers failed appends nothing. One still being read
   `hold-deadline` after it began, `at`, has lost its hold: a downsample may have closed its
   minutes, so it appends nothing and is answered failed, whether or not one has run since.
   Answers the pass appended, or {:failed kind :at :why}."
  [root at read-pass]
  (let [token (Object.)
        began (System/nanoTime)]
    (swap! open-passes assoc-in [root token] at)
    (try
      (let [r (read-pass)]
        (locking write-lock
          (cond (:failed r) r
                (and (contains? (get @open-passes root) token)
                     (<= (quot (- (System/nanoTime) began) 1000000) hold-deadline)) (do (append! root r) r)
                :else {:failed (:kind r) :at (:at r)
                       :why (str "still being read " (quot hold-deadline minute)
                                 " minutes after it began; its minutes have closed")})))
      (finally (swap! open-passes update root dissoc token)))))

(defn ^{:malli/schema [:=> [:cat :string :int] :any]}
  downsample!
  "Append every tier bucket that has closed since the last run — a 1-minute bucket from the raw
   points once its minute is two minutes past and no pass that began in it or before is still being
   read (`holding-open`) within `hold-deadline`, whose hold it drops, an hour bucket from the
   1-minute ones once its hour is written there — and remove the segments each tier's retention has
   passed that the next tier has aggregated (`expire!`)."
  [root now]
  (locking write-lock
    (let [held (get @open-passes root)
          expired (keep (fn [[token at]] (when (> (- now at) hold-deadline) token)) held)]
      (swap! open-passes update root #(apply dissoc % expired))
      (downsample-tier! root :1m (reduce min (- now grace) (vals (apply dissoc held expired)))))
    (when-let [w1m (written-through root :1m)]
      (downsample-tier! root :1h (+ w1m minute)))
    (doseq [[k {:keys [segment keep]}] (concat tiers side-logs)]
      (expire! root k segment keep now))
    ;; what the store no longer holds is compared with no later pass
    (when (empty? (segments root :fast)) (swap! last-fast dissoc root))))

;; ── passes and lifecycle ─────────────────────────────────────────────────────

(defn- newest-fast-covered
  "What the newest :fast pass the store holds covered — across collector restarts, read back from
   the fast log — or nil when it holds none."
  [root]
  (if (contains? @last-fast root)
    (get @last-fast root)
    (let [c (some->> (segments root :fast) rseq
                     (some (fn [[_ p]] (some-> (read-lines p edn/read-string) peek :covered))))]
      (swap! last-fast assoc root c)
      c)))

(defn ^{:malli/schema [:=> [:cat :string [:map [:kind [:enum :fast :jvm :dirs :agents]] [:at :int] [:covered [:set :string]] [:points [:vector :Point]]]] :any]}
  append!
  "Append one pass — {:kind :at :covered :points}: its kind (:fast, :jvm, :dirs or :agents), its time,
   what it covered and the points it read. For a :fast pass the unit lifecycle is derived here,
   against the newest :fast pass the store holds: each unit it covers that one did not is recorded
   appeared, each that one covered and it does not vanished, at this pass's :at — every unit, for
   the first :fast pass the store ever holds. Other passes record no lifecycle. Throws, appending
   nothing, on a pass without its kind, time or coverage."
  [root {:keys [kind at covered points] :as pass}]
  (when-not (and (#{:fast :jvm :dirs :agents} kind) (int? at) (set? covered))
    (throw (ex-info "A pass carries its kind, time and coverage" {:pass (dissoc pass :points)})))
  (locking write-lock
    (doseq [[seg ps] (group-by #(floor-to (:t %) (get-in tiers [:raw :segment])) points)]
      (append-lines! (seg-path root :raw (get-in tiers [:raw :segment]) seg ".tsv") (map point-line ps)))
    (when (= :fast kind)
      (let [before (or (newest-fast-covered root) #{})
            appeared (sort (remove before covered))
            vanished (sort (remove covered before))
            span (get-in side-logs [:events :segment])]
        (append-lines! (seg-path root :events span at ".tsv")
                       (concat (map #(str at "\t" (esc %) "\tappeared") appeared)
                               (map #(str at "\t" (esc %) "\tvanished") vanished)))
        (append-lines! (seg-path root :fast (get-in side-logs [:fast :segment]) at ".edn")
                       [(pr-str {:at at :covered (into (sorted-set) covered)})])
        (swap! last-fast assoc root covered)))
    nil))

(defn ^{:malli/schema [:=> [:cat :string :int :int] [:vector :map]]}
  events
  "Unit lifecycle events in [from, to): {:at :unit :event :appeared|:vanished}, oldest first — and,
   in each segment overlapping it, one whose time is not an integer, with whatever it holds, for
   the reader to leave out and list."
  [root from to]
  (vec (for [[_ p] (overlapping root :events (get-in side-logs [:events :segment]) from to)
             e (read-lines p (fn [l] (let [[at unit ev] (str/split l #"\t")]
                                       {:at (->long at) :unit (unesc unit) :event (some-> ev keyword)})))
             :when (in-span? (:at e) from to true)]
         e)))

;; ── reading ──────────────────────────────────────────────────────────────────

(def ^:private by-fineness [:raw :1m :1h])

(defn- held-from
  "From when tier `tier` of the store at `root` holds what was measured: the start of its oldest segment
   on disk, nil where it has none. Segments go whole and oldest first, by retention (`expire!`) or left
   behind by a move (`left-by-a-move`), so from there on a tier holds all it was ever given."
  [root tier]
  (ffirst (segments root tier)))

(defn- holds-any?
  "Whether coarse tier `tier` holds a bucket starting in [from, to). Its rows are in time order, so of a
   segment only what lies before the first at `from` or later is read."
  [root tier from to]
  (boolean
   (some (fn [[_ p]]
           ;; the collector may have removed it since it was listed
           (when (presence/present? p)
             (with-open [r (io/reader p)]
               (some->> (line-seq r)
                        (some (fn [^String l] (let [i (.indexOf l "\t")
                                                    t (when (pos? i) (parse-long (subs l 0 i)))]
                                                (when (and t (<= from t)) t))))
                        (> to)))))
         ;; one that starts in the window answers by its first row
         (sort-by (fn [[start]] (< start from)) (overlapping root tier (get-in tiers [tier :segment]) from to)))))

(defn- tier-for
  "The tier [from, to) is read from: the finest that holds its beginning (`held-from`), or that begins
   later where no coarser one holds a bucket of the window from before then. Retention is not asked:
   it says when a segment may go, not what is there."
  [root from to]
  (some (fn [t]
          (let [held (held-from root t)]
            (when (or (and held (<= held from))
                      (not-any? (fn [c]
                                  (let [until (if held (min to (floor-to held (get-in tiers [c :bucket]))) to)]
                                    (and (< from until) (holds-any? root c from until))))
                                (rest (drop-while #(not= t %) by-fineness))))
              t)))
        by-fineness))

(defn ^{:malli/schema [:=> [:cat :string :string :keyword :int :int [:? [:maybe :string]]] :map]}
  read-window
  "One series — `unit`'s `metric` with `label`, none when it is nil — over [from, to), from the
   finest tier that holds the window's beginning (`tier-for`), saying which: {:tier :raw :points [{:t :v}…]} or
   {:tier :1m|:1h :points [{:t :min :max :sum :count :last :first :first-t}…]} — bucket aggregates, never presented
   as raw points. A labelled series is never folded into another: each JVM, each database, is read
   on its own."
  ([root unit metric from to] (read-window root unit metric from to nil))
  ([root unit metric from to label]
   (let [tier (tier-for root from to)
         this? #(and (= unit (:unit %)) (= metric (:metric %)) (= label (:label %)) (whole-row? %))
         pts (if (= :raw tier)
               (->> (raw-points root from to) (filter this?) (map #(select-keys % [:t :v :partial])))
               (->> (tier-buckets root tier from to) (filter this?) (map #(dissoc % :unit :metric :label))))]
     (cond-> {:tier tier :unit unit :metric metric :from from :to to :points (vec (sort-by :t pts))}
       label (assoc :label label)))))

(defn ^{:malli/schema [:=> [:cat :string [:set :keyword] :int :int] :map]}
  read-series
  "Every series of the `metrics` over [from, to), whatever its unit and label, read in one pass of
   the finest tier that holds the window's beginning, as `read-window` reads one:
   {:tier :series {[unit metric label] [point-or-bucket …]}}, each series in time order — for a
   reader that wants a metric of every unit and would otherwise read the window once per unit."
  [root metrics from to]
  (let [tier (tier-for root from to)
        xs (filter #(metrics (:metric %))
                   (if (= :raw tier) (raw-points root from to) (tier-buckets root tier from to)))]
    {:tier tier
     :series (->> xs
                  (group-by (juxt :unit :metric :label))
                  (into {} (map (fn [[k ys]] [k (vec (sort-by :t (map #(dissoc % :unit :metric :label) ys)))]))))}))

(defn ^{:malli/schema [:=> [:cat :string :keyword :int :int] [:map-of :string number?]]}
  newest-values
  "Each unit's newest raw value of unlabelled `metric` in the `window-ms` before `now`, as
   {unit v} — what a unit holds now, for a reader that wants no older figure: a unit with no point
   in the window is not in it."
  [root metric now window-ms]
  (->> (raw-points root (- now window-ms) (inc now))
       (filter #(and (= metric (:metric %)) (nil? (:label %)) (whole-row? %)))
       (sort-by :t)
       (reduce (fn [m {:keys [unit v]}] (assoc m unit v)) {})))

(defn ^{:malli/schema [:=> [:cat :string :int :int] [:vector :string]]}
  units
  "The units the store holds points of in [from, to), from the tier `read-window` would read it
   from."
  [root from to]
  (let [tier (tier-for root from to)
        xs (if (= :raw tier) (raw-points root from to) (tier-buckets root tier from to))]
    (vec (sort (distinct (keep :unit xs))))))

(defn ^{:malli/schema [:=> [:cat :string :int] [:map-of :string [:map-of :keyword [:map-of [:maybe :string] :map]]]]}
  latest
  "The newest value the store retains of each series, from whichever tier still holds it:
   {unit {metric {label {:t :v :tier [:partial true]}}}}, the label nil for a metric whose points
   carry none — a raw point where the raw tier holds the metric,
   else the newest 1-minute bucket, else the newest hour bucket, a bucket's :t its start and :v its
   last. Every unit any tier retains is in it, whatever pass kind wrote it and however long ago.
   Each coarse tier is read only over the span the finer one does not hold (`held-from`), with an
   overlap of one of its segments."
  [root now]
  (let [newest (fn [m {:keys [unit metric label t] :as x}]
                 (let [k [unit metric label]
                       o (get-in m k)]
                   (if (or (nil? o) (>= t (:t o))) (assoc-in m k (dissoc x :unit :metric :label)) m)))
        [r m h] (map #(held-from root %) by-fineness)
        end (inc now)
        ;; up to where the finer tier holds, or all of it
        upto (fn [finer tier] (if finer (min end (+ finer (get-in tiers [tier :segment]))) end))
        bucket-pt (fn [tier b] (cond-> {:unit (:unit b) :metric (:metric b) :label (:label b) :t (:t b) :v (:last b) :tier tier}
                                 (:partial b) (assoc :partial true)))
        raw (reduce newest {} (map #(assoc % :tier :raw) (filter whole-row? (when r (raw-points root r end)))))
        m1 (reduce newest {} (map #(bucket-pt :1m %)
                                  (filter whole-row? (when m (tier-buckets root :1m m (upto r :1m))))))
        h1 (reduce newest {} (map #(bucket-pt :1h %)
                                  (filter whole-row? (when h (tier-buckets root :1h h (upto m :1h))))))]
    (merge-with (partial merge-with merge) h1 m1 raw)))

(defn- shaped
  "A raw point or a bucket as a series of its tier holds it: without its unit, metric and label."
  [x]
  (dissoc x :unit :metric :label))

(defn- tier-xs
  "Every point (`:raw`) or bucket of `tier` in [from, to) — with `untimed?`, those whose time is
   not an integer as well; of the units beginning with `prefix` alone, when one is given."
  [root tier from to untimed? prefix]
  (if (= :raw tier) (raw-points root from to untimed? prefix) (tier-buckets root tier from to untimed? prefix)))

(defn- last-before
  "For every series any tier holds a point or bucket of before `from`, its newest — the latest
   :t, a finer tier's on a tie — with :tier on it. Each tier is read from where it holds anything
   (`held-from`), a coarser one only the buckets that begin before the finer one does: past there the
   finer holds every point, and says of each whether it lies before `from`, which a bucket that
   `from` falls in does not."
  [root from prefix]
  (let [order by-fineness
        rank (zipmap order (range))
        start (into {} (map (fn [t] [t (held-from root t)])) order)
        upto (fn [tier] (if-let [finer (some start (reverse (take-while #(not= tier %) order)))]
                          (min from finer)
                          from))
        newer? (fn [a b] (or (> (:t a) (:t b)) (and (= (:t a) (:t b)) (< (rank (:tier a)) (rank (:tier b))))))]
    (reduce (fn [m tier]
              (let [lo (start tier) hi (upto tier)]
                (if (and lo (< lo hi))
                  (reduce (fn [m x]
                            (let [k [(:unit x) (:metric x) (:label x)]
                                  x (assoc (shaped x) :tier tier)
                                  o (get m k)]
                              (if (or (nil? o) (newer? x o)) (assoc m k x) m)))
                          m (filter whole-row? (tier-xs root tier lo hi false prefix)))
                  m)))
            {} order)))

(defn ^{:malli/schema [:=> [:cat :string :int :int [:? [:maybe [:map [:tier {:optional true} [:enum :raw :1m :1h]]]]]]
                       [:map [:tier [:enum :raw :1m :1h]] [:series :map] [:before :map]]]}
  read-span
  "Every series over [from, to) from one tier — the finest that holds `from` (`tier-for`), unless
   `(:tier opts)` asks for another — each of its segments read once for all series:
   {:tier t :series {[unit metric label] [point-or-bucket …]} :before {[unit metric label] x}}.
   A series' points are raw {:t :v [:partial]} or bucket aggregates {:t :min :max :sum :count :last
   :first :first-t [:partial]}, oldest first, a bucket's :t its start. Rows are handed on as the
   segment holds them: a field that is absent or not a number is nil, and a row whose time is not
   an integer is kept, ahead of the others in its series, for the reader to parse. :before holds,
   for every series any tier holds a point of before
   `from`, its newest one before it — a raw point or a bucket, as its tier holds it, saying which
   in :tier — so a reader of a cumulative series knows where the window starts from.
   `(:unit-prefix opts)` keeps only the series whose unit begins with it, and the rows of every
   other unit are passed over unparsed. Like every read of the store it names no owner: a series
   is a unit name, a metric and a label."
  ([root from to] (read-span root from to nil))
  ([root from to opts]
   (let [tier (or (:tier opts) (tier-for root from to))
         series (reduce (fn [m x] (update m [(:unit x) (:metric x) (:label x)] (fnil conj []) (shaped x)))
                        {} (tier-xs root tier from to true (:unit-prefix opts)))]
     {:tier tier
      :series (update-vals series #(vec (sort-by :t %)))
      :before (last-before root from (:unit-prefix opts))})))

;; ── which store holds the agent conversations ────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:tuple :keyword :any]] :boolean]}
  agents-clutch?
  "Whether the clutch a process acts for — `current`, as `nido.platform.clutch/current` answers
   it — is the one that reads the machine's agent conversations: the first clutch `clutches`, the
   machine's clutch registry in its order, lists; or, on a machine with no registry, the legacy
   home. The conversation logs are the machine's, not a clutch's, so exactly one store holds them."
  [clutches [tag v]]
  (if (empty? clutches)
    (= :legacy tag)
    (and (= :clutch tag) (= (:name (first clutches)) (:name v)))))

(defn ^{:malli/schema [:function [:=> [:cat] :string]
                       [:=> [:cat [:sequential :map] :string] :string]]}
  agent-store-root
  "The root of the store that holds the agent conversations' series, whichever clutch asks: the
   metrology directory of the first clutch the registry lists, or, with no registry, of the
   legacy home. Given `clutches` (each with its :home) and the legacy `home`, answers from them."
  ([] (agent-store-root (clutch/clutches) (core/nido-home)))
  ([clutches home]
   (str (fs/path (or (:home (first clutches)) home) "metrology"))))

(defn- agents-unread-file
  "Where the store at `root` keeps what its :agents passes could not read."
  [root]
  (str (fs/path root "agents-unread.edn")))

(defn ^{:malli/schema [:=> [:cat :string [:map [:paths [:set :string]] [:failed {:optional true} [:maybe [:map [:at :int] [:why :string]]]]]] :any]}
  keep-agents-unread!
  "Write `record` as what the store at `root`'s :agents passes could not read, whole or not at
   all: :paths, the log files whose read had failed as of the newest pass the store holds, and
   :failed, while the passes fail outright, when the first of them failed and why the newest did."
  [root {:keys [paths failed]}]
  (fs/create-dirs root)
  (sealed/write-new! (agents-unread-file root)
                     (pr-str (cond-> {:paths (into (sorted-set) paths)} failed (assoc :failed failed)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map [:paths [:set :string]] [:failed {:optional true} [:maybe [:map [:at :int] [:why :string]]]]]]]}
  agents-unread
  "What the store at `root`'s :agents passes could not read — {:paths :failed} — or nil where it
   keeps no record of it. Throws where that record does not read, so a reader never takes an
   unread record for passes that read everything."
  [root]
  (let [f (agents-unread-file root)]
    (when (presence/present? f)
      (let [x (edn/read-string (slurp f))]
        (if (and (map? x) (set? (:paths x)) (every? string? (:paths x))
                 (or (nil? (:failed x)) (and (int? (get-in x [:failed :at])) (string? (get-in x [:failed :why])))))
          x
          (throw (ex-info (str f " holds no record of what the :agents passes could not read") {:file f})))))))
