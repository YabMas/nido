(ns nido.libraries.murmur.client
  "The portable subscription client: applies the messages of a Murmur subscription to a
   subscriber's view, under the JVM and babashka alike.

   HIDES how a message is applied to a view and the one canonical serialization a set of rows is
   digested by — the server computes its digest with this namespace's `digest`, so the two cannot
   disagree about bytes. Plain maps only: no records, protocols, deftypes or Java collections, and
   nothing babashka does not bundle.

   A view is `{:pos p :rows {row-key row}}`; a fresh subscriber starts from `{:pos 0 :rows {}}`.")

(def View
  "A subscriber's view of a derived relation: the position it reflects and its rows by row key."
  [:map {:closed true} [:pos :int] [:rows [:map-of :any :map]]])

(def DeltaEntry
  "What one row key's row did in a step: :added with the row after, :removed with the row
   before, :changed with the [before after] pair."
  [:multi {:dispatch :op}
   [:added [:map {:closed true} [:op [:= :added]] [:after :map]]]
   [:removed [:map {:closed true} [:op [:= :removed]] [:before :map]]]
   [:changed [:map {:closed true} [:op [:= :changed]] [:change [:tuple :map :map]]]]])

(def Message
  "One subscription message, tagged by :type."
  [:multi {:dispatch :type}
   [:snapshot [:map {:closed true} [:type [:= :snapshot]] [:pos :int] [:rows [:map-of :any :map]]]]
   [:delta [:map {:closed true} [:type [:= :delta]] [:pos :int] [:delta [:map-of :any DeltaEntry]]]]
   [:progress [:map {:closed true} [:type [:= :progress]] [:pos :int]]]
   [:digest [:map {:closed true} [:type [:= :digest]] [:pos :int] [:digest :string]]]
   [:cut-off [:map {:closed true} [:type [:= :cut-off]] [:resume-from :int]]]])

(def ApplyResult
  "What applying a message answers: the updated view, a resync and where from, or why the
   message is malformed."
  [:or [:map {:closed true} [:ok View]]
   [:map {:closed true} [:resync [:= :digest-mismatch]] [:from [:= :now]]]
   [:map {:closed true} [:resync [:= :cut-off]] [:from :int]]
   [:map {:closed true} [:malformed :string]]])

;; ---------------------------------------------------------------------------------------------
;; Canonical serialization

(declare canonical)

(defn- sorted-parts [xs]
  (sort (map canonical xs)))

(defn- canonical-number
  "A number in the one form every number `=` to it takes: Clojure's `=` compares numbers within
   their category by value — every integer type alike (1, 1N, a BigInteger), every float and
   double by its double value (0.0 and -0.0 alike), every BigDecimal by its value whatever its
   scale (1.0M and 1.00M alike) — and never across categories, so each category keeps a form of
   its own."
  [x]
  (cond
    (integer? x) (str x)
    (decimal? x) (str (.toPlainString (.stripTrailingZeros ^java.math.BigDecimal x)) "M")
    (float? x)   (let [d (double x)] (pr-str (if (zero? d) 0.0 d)))
    :else        (pr-str x)))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  canonical
  "The one serialization a value is digested by, and its identity wherever it is kept as a
   string: two values `=` to each other serialize equal whatever order their maps and sets were
   built in and whatever types their numbers are — a map's entries and a set's members in the
   order of their own serializations, every number as `canonical-number` writes it, every other
   scalar as `pr-str` prints it."
  [x]
  (cond
    (map? x)        (str "{" (apply str (interpose ","
                                                 (sort (map (fn [[k v]] (str (canonical k) " " (canonical v))) x))))
                         "}")
    (set? x)        (str "#{" (apply str (interpose "," (sorted-parts x))) "}")
    (sequential? x) (str "[" (apply str (interpose "," (map canonical x))) "]")
    (number? x)     (canonical-number x)
    :else           (pr-str x)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  representable?
  "Whether `canonical` writes `x` faithfully: as EDN that reads back `=` to it, and the same as
   every value `=` to it. Plain maps, sets and sequential collections of such values, nil,
   booleans, strings, keywords, symbols, characters, UUIDs, a java.util.Date, and integers,
   ratios, decimals and floats — nothing else: not a record, which `canonical` would write as the
   plain map it is not `=` to, nor any other type it has no form of its own for."
  [x]
  (cond
    (or (nil? x) (boolean? x) (string? x) (keyword? x) (symbol? x) (char? x) (uuid? x)) true
    (number? x)     (or (integer? x) (ratio? x) (decimal? x) (float? x))
    #?@(:clj [(= java.util.Date (type x)) true])
    (record? x)     false
    (map? x)        (every? (fn [[k v]] (and (representable? k) (representable? v))) x)
    (or (set? x) (sequential? x)) (every? representable? x)
    :else false))

(defn- hex [bs]
  (apply str (map #(let [s (Integer/toHexString (bit-and (int %) 0xff))]
                     (if (= 1 (count s)) (str "0" s) s))
                  bs)))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  digest
  "The SHA-256 of a set of rows — row key to row — in the canonical serialization, as lowercase hex."
  [rows]
  #?(:clj (hex (.digest (java.security.MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String (canonical rows) "UTF-8")))))

;; ---------------------------------------------------------------------------------------------
;; Reading a message

(defn- entry-problem [[k e]]
  (cond
    (not (map? e)) (str "the entry at " (pr-str k) " is not a map")
    :else
    (case (:op e)
      :added   (when-not (and (= #{:op :after} (set (keys e))) (map? (:after e)))
                 (str "the :added entry at " (pr-str k) " does not carry exactly an :after row"))
      :removed (when-not (and (= #{:op :before} (set (keys e))) (map? (:before e)))
                 (str "the :removed entry at " (pr-str k) " does not carry exactly a :before row"))
      :changed (let [c (:change e)]
                 (when-not (and (= #{:op :change} (set (keys e))) (vector? c) (= 2 (count c))
                                (every? map? c))
                   (str "the :changed entry at " (pr-str k) " does not carry a [before after] pair")))
      (str "the entry at " (pr-str k) " has no :op of :added, :removed or :changed"))))

(defn- int-at? [m k] (int? (get m k)))

(defn- message-problem
  "Why `msg` is not a Message, or nil when it is one."
  [msg]
  (if-not (map? msg)
    "a message is a map"
    (let [ks (set (keys msg))]
      (case (:type msg)
        :snapshot (cond (not= ks #{:type :pos :rows}) "a :snapshot carries exactly :type, :pos and :rows"
                        (not (int-at? msg :pos)) "a :snapshot's :pos is an integer"
                        (not (and (map? (:rows msg)) (every? map? (vals (:rows msg)))))
                        "a :snapshot's :rows map row keys to rows")
        :delta    (cond (not= ks #{:type :pos :delta}) "a :delta carries exactly :type, :pos and :delta"
                        (not (int-at? msg :pos)) "a :delta's :pos is an integer"
                        (not (map? (:delta msg))) "a :delta's :delta maps row keys to entries"
                        :else (some entry-problem (:delta msg)))
        :progress (cond (not= ks #{:type :pos}) "a :progress carries exactly :type and :pos"
                        (not (int-at? msg :pos)) "a :progress's :pos is an integer")
        :digest   (cond (not= ks #{:type :pos :digest}) "a :digest carries exactly :type, :pos and :digest"
                        (not (int-at? msg :pos)) "a :digest's :pos is an integer"
                        (not (string? (:digest msg))) "a :digest's :digest is a string")
        :cut-off  (cond (not= ks #{:type :resume-from}) "a :cut-off carries exactly :type and :resume-from"
                        (not (int-at? msg :resume-from)) "a :cut-off's :resume-from is an integer")
        (str "no message has :type " (pr-str (:type msg)))))))

(defn- apply-entries [rows delta]
  (reduce-kv (fn [rows k {:keys [op after change]}]
               (case op
                 :added   (assoc rows k after)
                 :removed (dissoc rows k)
                 :changed (assoc rows k (second change))))
             rows delta))

(defn ^{:malli/schema [:=> [:cat View :any] ApplyResult]}
  apply-message
  "A subscriber's view with one subscription message applied. The message arrives untrusted and is
   read here first: a snapshot replaces the view; a delta newer than the view updates it (one at
   or before the view's position was already applied and changes nothing); progress advances the
   position; a digest is checked against the view's rows, answering a resync from :now when they
   disagree; a cut-off answers a resync from its resume position."
  [view msg]
  (if-let [why (message-problem msg)]
    {:malformed why}
    (case (:type msg)
      :snapshot {:ok {:pos (:pos msg) :rows (:rows msg)}}
      :delta    (if (<= (:pos msg) (:pos view))
                  {:ok view}
                  {:ok {:pos (:pos msg) :rows (apply-entries (:rows view) (:delta msg))}})
      :progress {:ok (update view :pos max (:pos msg))}
      :digest   (if (= (:digest msg) (digest (:rows view)))
                  {:ok view}
                  {:resync :digest-mismatch :from :now})
      :cut-off  {:resync :cut-off :from (:resume-from msg)})))
