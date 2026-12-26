(ns nido.libraries.murmur.client
  "The portable subscription client: applies the messages of a Murmur subscription to a
   subscriber's view, under the JVM and babashka alike.

   HIDES how a message is applied to a view and the one canonical serialization a set of rows is
   digested by — the server computes its digest with this namespace's `digest`, so the two cannot
   disagree about bytes. Plain maps only: no records, protocols, deftypes or Java collections, and
   nothing babashka does not bundle.

   A view is `{:pos p :rows {row-key row} :digest d}`, `d` its rows' digest, kept as they change; a
   fresh subscriber starts from `{:pos 0 :rows {}}`."
  (:require [clojure.edn :as edn]))

(def View
  "A subscriber's view of a derived relation: the position it reflects, its rows by row key and
   their digest, which it lacks until a snapshot brought it one."
  [:map {:closed true} [:pos :int] [:rows [:map-of :any :map]] [:digest {:optional true} :string]])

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
   [:snapshot [:map {:closed true} [:type [:= :snapshot]] [:pos :int] [:rows [:map-of :any :map]] [:digest :string]]]
   [:delta [:map {:closed true} [:type [:= :delta]] [:pos :int] [:delta [:map-of :any DeltaEntry]]]]
   [:progress [:map {:closed true} [:type [:= :progress]] [:pos :int]]]
   [:digest [:map {:closed true} [:type [:= :digest]] [:pos :int] [:digest :string]]]
   [:cut-off [:map {:closed true} [:type [:= :cut-off]] [:resume-from :int]]]])

(def ApplyResult
  "What applying a message answers: the updated view, a resync and where from, or why the
   message is malformed."
  [:or [:map {:closed true} [:ok View]]
   [:map {:closed true} [:resync [:= :digest-mismatch]] [:from [:= :now]] [:view {:optional true} View]]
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
   every value `=` to it. Decided by the round trip itself — `x`'s canonical form read back as
   EDN must be `=` to `x` and write the same canonical form again — never by a list of types, so
   whatever `=` and the reader disagree on is refused: a record (read back as the plain map it is
   not `=` to), a symbol or keyword that prints as something else (`(symbol \"nil\")`, a keyword
   holding a space), a NaN (`=` to nothing), a value printed as no EDN at all, a collection whose
   printed order is not its canonical one."
  [x]
  (try
    (let [s (canonical x)
          y (edn/read-string s)]
      (and (= x y) (= s (canonical y))))
    (catch #?(:clj Exception :cljs :default) _ false)))

;; Reading a value back without its text. `direct` answers only for what it can prove: every type it
;; names is one whose every value the reader gives back equal and alone under its `=`, held in the
;; very class the reader builds. Anything else, at any depth, is `unproven`, and the whole value
;; takes the round trip.

(def ^:private unproven #?(:clj (Object.) :cljs #js {}))

#?(:clj (def ^:private vector-class (class [])))
#?(:clj (def ^:private small-map-class (class (array-map))))
#?(:clj (def ^:private map-class (class (hash-map 1 1))))
#?(:clj (def ^:private set-class (class (hash-set))))

#?(:clj
   (defn- plain-name?
     "Whether `s` is an ASCII letter followed by letters, digits and - _ . ? ! * + < > =: a
      keyword's name or namespace the reader reads as itself, whatever it stands beside. Each of
      these characters sorts after a space."
     [^String s]
     (let [n (.length s)]
       (and (pos? n)
            (loop [i 0]
              (if (= i n)
                true
                (let [c (int (.charAt s i))]
                  (if (or (<= 97 c 122) (<= 65 c 90)
                          (and (pos? i)
                               (or (<= 48 c 57)
                                   (case c (45 95 46 63 33 42 43 60 62 61) true false))))
                    (recur (inc i))
                    false))))))))

#?(:clj
   (defn- text-of
     "The canonical serialization of `x`, which `direct` answered."
     ^String [x]
     (if (keyword? x) (str x) (canonical x))))

#?(:clj (def ^:private by-text (fn [a b] (.compareTo ^String (nth a 0) ^String (nth b 0)))))

#?(:clj
   (defn- direct
     "`x` as its canonical serialization reads back, made without writing it, or `unproven`. Maps and
      sets are built in the order of their members' text, as the reader builds them, so they iterate
      alike too: no member's text begins another's but where a character after a space follows, so a
      map's entries sort as their keys' text does."
     [x]
     (let [c (class x)]
       (cond
         (nil? x)                   nil
         (identical? c String)      x
         (keyword? x)               (if (and (plain-name? (name x)) (or (nil? (namespace x)) (plain-name? (namespace x))))
                                      x
                                      unproven)
         (identical? c Long)        x
         (identical? c Integer)     (long x)
         (or (identical? x true) (identical? x false)) x
         ;; a zero may be the -0.0 written 0.0
         (identical? c Double)      (let [d (double x)]
                                      (if (or (zero? d) (Double/isNaN d) (Double/isInfinite d)) unproven x))
         (or (identical? c small-map-class) (identical? c map-class))
         (let [entries (reduce-kv (fn [acc k v]
                                    (let [k (direct k)
                                          v (if (identical? unproven k) k (direct v))]
                                      (if (identical? unproven v)
                                        (reduced v)
                                        (conj! acc [(text-of k) k v]))))
                                  (transient []) x)]
           (if (identical? unproven entries)
             entries
             (persistent! (reduce (fn [m e] (assoc! m (nth e 1) (nth e 2)))
                                  (transient {}) (sort by-text (persistent! entries))))))
         (identical? c vector-class)
         (let [ys (reduce (fn [acc v]
                            (let [v (direct v)] (if (identical? unproven v) (reduced v) (conj! acc v))))
                          (transient []) x)]
           (if (identical? unproven ys) ys (persistent! ys)))
         (identical? c set-class)
         (let [members (reduce (fn [acc v]
                                 (let [v (direct v)]
                                   (if (identical? unproven v) (reduced v) (conj! acc [(text-of v) v]))))
                               (transient []) x)]
           (if (identical? unproven members)
             members
             (persistent! (reduce (fn [s m] (conj! s (nth m 1)))
                                  (transient #{}) (sort by-text (persistent! members))))))
         :else                      unproven))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  read-back
  "`x` as its canonical serialization reads back, or nil when that serialization does not write it
   faithfully (`representable?`). The round trip decides it, and is taken for every value but one
   built whole of what is known to come back equal: strings, longs, ints (as longs), booleans, nil,
   plainly named keywords, finite doubles but zero, and Clojure's own vectors, maps and sets of them."
  [x]
  (try
    (let [y #?(:clj (direct x) :cljs unproven)]
      (if (identical? unproven y)
        (let [s (canonical x)
              y (edn/read-string s)]
          (when (and (= x y) (= s (canonical y))) y))
        y))
    (catch #?(:clj Exception :cljs :default) _ nil)))

(defn- row-number
  "The SHA-256 of row `row` under its key `k`, in the canonical serialization, as a number."
  [k row]
  #?(:clj (BigInteger. 1 (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                  (.getBytes ^String (canonical [k row]) "UTF-8")))))

(def ^:private modulus #?(:clj (.shiftLeft BigInteger/ONE 256)))

(defn- of-number [n]
  #?(:clj (let [s (.toString (.mod ^BigInteger n modulus) 16)]
            (str (apply str (repeat (- 64 (count s)) "0")) s))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  digest
  "The digest of a set of rows, row key to row: the sum of their SHA-256s, each of a row under its key,
   as 64 hex digits. A sum, so a change of the rows moves it by the rows that changed alone
   (`digest-moved`)."
  [rows]
  #?(:clj (of-number (reduce-kv (fn [^BigInteger n k row] (.add n (row-number k row))) BigInteger/ZERO rows))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential [:tuple :any :map]] [:sequential [:tuple :any :map]]] :string]}
  digest-moved
  "The digest of the rows `d` is of once those of `gone` left them and those of `came` arrived, each a
   row with its key."
  [d gone came]
  #?(:clj (let [plus  (fn [^BigInteger n [k row]] (.add n (row-number k row)))
                minus (fn [^BigInteger n [k row]] (.subtract n (row-number k row)))]
            (of-number (reduce minus (reduce plus (BigInteger. ^String d 16) came) gone)))))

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
        :snapshot (cond (not= ks #{:type :pos :rows :digest}) "a :snapshot carries exactly :type, :pos, :rows and :digest"
                        (not (int-at? msg :pos)) "a :snapshot's :pos is an integer"
                        (not (and (map? (:rows msg)) (every? map? (vals (:rows msg)))))
                        "a :snapshot's :rows map row keys to rows"
                        (not (string? (:digest msg))) "a :snapshot's :digest is a string")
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

(defn- moved-digest
  "The digest of `rows` once `delta` is applied, by the rows held and not by those it says were there:
   so a change this view never took leaves it apart from the server's from then on."
  [{:keys [rows digest]} delta]
  (when digest
    (digest-moved digest
                  (keep (fn [[k _]] (find rows k)) delta)
                  (keep (fn [[k {:keys [op after change]}]]
                          (case op :added [k after] :changed [k (second change)] :removed nil))
                        delta))))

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
   position; the digest a snapshot or a :digest message carries is checked against the view's own,
   answering a resync from :now when they disagree, a snapshot's with the :view its rows make; a cut-off
   answers a resync from its resume position."
  [view msg]
  (if-let [why (message-problem msg)]
    {:malformed why}
    (case (:type msg)
      ;; its digest is of the rows as sent, which what was read of them need not equal
      :snapshot (let [d (digest (:rows msg))
                      view {:pos (:pos msg) :rows (:rows msg) :digest d}]
                  (if (= d (:digest msg)) {:ok view} {:resync :digest-mismatch :from :now :view view}))
      :delta    (if (<= (:pos msg) (:pos view))
                  {:ok view}
                  {:ok (let [d (moved-digest view (:delta msg))]
                         (cond-> {:pos (:pos msg) :rows (apply-entries (:rows view) (:delta msg))}
                           d (assoc :digest d)))})
      :progress {:ok (update view :pos max (:pos msg))}
      :digest   (if (= (:digest msg) (or (:digest view) (digest (:rows view))))
                  {:ok view}
                  {:resync :digest-mismatch :from :now})
      :cut-off  {:resync :cut-off :from (:resume-from msg)})))
