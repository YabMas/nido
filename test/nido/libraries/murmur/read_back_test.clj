(ns nido.libraries.murmur.read-back-test
  "`client/read-back` answers what writing a value and reading it again answers: held to that round
   trip itself, `round-trip`, over generated values under babashka here, and over many more on the
   JVM by `nido.libraries.murmur.read-back-jvm-test`."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.libraries.murmur.client :as client]))

(defrecord Point [x y])

(defn round-trip
  "The value `x`'s canonical serialization reads back as, or nil where that is not faithful: what
   `client/read-back` must answer, however it comes by it."
  [x]
  (try
    (let [s (client/canonical x)
          y (edn/read-string s)]
      (when (and (= x y) (= s (client/canonical y))) y))
    (catch Exception _ nil)))

(defn shape
  "All a reader of `v` can tell of it: its class and metadata, and at every depth those of its
   members in the order it hands them, each leaf with what it prints as."
  [v]
  (cond
    (map? v)  [(class v) (meta v) (mapv (fn [e] [(shape (key e)) (shape (val e))]) v)]
    (coll? v) [(class v) (meta v) (mapv shape v)]
    :else     [(class v) (pr-str v) (if v :truthy :falsey)]))

(defn agrees?
  "Whether `client/read-back` answers for `x` what the round trip does. Equal to it, too, wherever two
   round trips of `x` are equal to each other: read twice, a set or map keyed by a NaN is not."
  [x]
  (let [want (round-trip x)
        got  (try [:ok (client/read-back x)] (catch Throwable t [:threw t]))]
    (and (= :ok (first got))
         (or (= want (second got)) (not= want (round-trip x)))
         (= (shape want) (shape (second got)))
         (= (client/canonical want) (client/canonical (second got))))))

(defn proven? [x]
  (not (identical? @#'client/unproven (try (#'client/direct x) (catch Exception _ @#'client/unproven)))))

;; ---------------------------------------------------------------------------------------------
;; Values

(def ^:private odd-text
  (gen/one-of [gen/string gen/string-ascii
               (gen/fmap str/join (gen/vector (gen/elements ["a" "Z" "1" "-" "." "/" ":" " " "\n" "\"" "\\" "," ";" "#" "#_" "'" "%" "&"
                                                             "$" "[" "]" "{" "}" "(" ")" "@" "~" "`" "^" "|" "=" "é" "\u0000" "\ud800"
                                                             "\uffff" "nil" "true" "<" ">" "!" "?" "*" "+" "_"])
                                             0 6))]))

(def ^:private plain-keyword
  (gen/elements [:a :b :aB :a-b :a.b :a? :a! :a1 :a/b :a/a-b :x.y/z :nil :true :a* :a+ :a< :a= :a_b :Aa :BB]))

(def ^:private plain-leaf
  (gen/frequency [[4 plain-keyword] [3 gen/large-integer] [2 gen/small-integer] [2 gen/string] [1 gen/boolean] [1 (gen/return nil)]
                  [1 (gen/such-that (complement zero?) (gen/double* {:NaN? false :infinite? false}))]
                  ;; two strings of one hash, whose map holds them in the order they came
                  [1 (gen/elements ["Aa" "BB" "a" "a b" "a\"" "" "1"])]]))

(def ^:private odd-leaf
  (gen/one-of
   [gen/double
    (gen/fmap keyword odd-text) (gen/fmap #(apply keyword %) (gen/tuple odd-text odd-text))
    (gen/fmap #(keyword nil %) odd-text)
    (gen/fmap symbol odd-text) (gen/fmap #(apply symbol %) (gen/tuple odd-text odd-text))
    odd-text gen/char gen/ratio gen/uuid
    (gen/fmap bigint gen/small-integer) (gen/fmap biginteger gen/small-integer) (gen/fmap bigdec gen/small-integer)
    (gen/fmap #(.floatValue ^Double %) gen/double) (gen/fmap int gen/small-integer) (gen/fmap short gen/small-integer) (gen/fmap byte (gen/choose -9 9))
    (gen/elements [0.0 -0.0 (float 0.5) (float 1.1) ##NaN ##Inf ##-Inf 1.0M 1.00M 1e300 4.9e-324 Long/MAX_VALUE Long/MIN_VALUE
                   9223372036854775808N 1N 'a 'nil 'true 'a/b (with-meta 'a {:m 1}) (symbol "") (keyword "")
                   #inst "2026-01-02" #"re" inc (Object.) (->Point 1 2) (->Point {:a 1} [1]) (java.util.ArrayList. [1])
                   (Boolean. "false") (Boolean. "true")])]))


(defn- backwards [a b] (try (compare b a) (catch Exception _ (compare (str (hash b)) (str (hash a))))))

(defn- made
  "`f` of `g`'s values, or an empty vector where it throws: a sorted collection does, looking for a
   member it cannot compare with its own."
  [f g]
  (gen/fmap #(try (f %) (catch Exception _ [])) g))

(defn- built
  "Collections of `g`'s values: Clojure's own as they are usually built, and — `odd?` — every other
   way of holding the same members."
  [g odd?]
  (let [pairs (gen/one-of [(gen/vector (gen/tuple g g) 0 4) (gen/vector (gen/tuple g g) 7 11)])
        items (gen/vector g 0 5)]
    (gen/one-of
     (cond-> [(made #(into {} %) pairs)
              (made #(apply hash-map (mapcat identity %)) pairs)
              ;; its members in the order given, whatever their number
              (made #(apply array-map (mapcat identity %)) pairs)
              items
              (made set items)
              (made #(into #{} %) (gen/vector g 7 20))]
       odd? (into [(made #(apply list %) items) (made #(map identity %) items) (made seq items)
                   (made #(subvec (into [0] %) 1) items) (made #(into clojure.lang.PersistentQueue/EMPTY %) items)
                   (made #(first {(first %) (second %)}) (gen/tuple g g))
                   (made #(into (sorted-map) %) pairs) (made #(into (sorted-map-by backwards) %) pairs)
                   (made #(into (sorted-set) %) items) (made #(into (sorted-set-by backwards) %) items)
                   (made #(with-meta (into {} %) {:m 1}) pairs) (made #(with-meta % {:type :spoof}) items)
                   (made #(with-meta (set %) {:m 1}) items)
                   (made (fn [[x y]] (->Point x y)) (gen/tuple g g))])))))

(def plain "Values built as most rows are." (gen/recursive-gen #(built % false) plain-leaf))
(def odd "Values of every kind at every depth." (gen/recursive-gen #(built % true) (gen/one-of [plain-leaf odd-leaf])))
(def spoiled
  "Plain values holding one odd one, as a map's key, a map's value, or a member."
  (gen/let [p plain o odd how (gen/elements [:key :val :in-vector :in-set :deep])]
    (case how :key (assoc {:a p} o 1) :val {:a p :b o} :in-vector [p o] :in-set (hash-set p [o]) :deep {:a [{:b #{{o p}}}]})))

(defn check
  "`agrees?` over `n` values of each generator; the first that disagrees, shrunk, and how many of
   each were answered without the round trip."
  [n]
  (into {} (for [[k g] {:plain plain :odd odd :spoiled spoiled}]
             (let [quick (atom 0)
                   r (tc/quick-check n (prop/for-all [x g] (when (proven? x) (swap! quick inc)) (agrees? x))
                                   :max-size 40)]
               [k {:pass? (:pass? r) :quick @quick :n n :smallest (try (some-> (get-in r [:shrunk :smallest]) pr-str) (catch Exception e (ex-message e)))
                   :seed (:seed r)}]))))

(defn holds [n]
  (let [r (check n)]
    (doseq [[k v] r] (is (true? (:pass? v)) (str k " " (pr-str v))))
    (testing "both ways of answering were drawn"
      (is (= n (get-in r [:plain :quick])) "a plain value needs no round trip")
      (is (< 0 (get-in r [:odd :quick]) n))
      (is (< (get-in r [:spoiled :quick]) n)))
    r))

(deftest reading-back-answers-what-the-round-trip-does
  (holds 300))

(deftest a-value-no-two-readings-of-which-are-equal-still-agrees
  (let [x (sorted-set-by backwards {##NaN :a})]
    (is (some? (round-trip x)) "the round trip keeps it")
    (is (not= (round-trip x) (round-trip x)))
    (is (agrees? x)))
  (testing "and what read-back answers wrongly still does not"
    (doseq [[x wrong] [[(sorted-set-by backwards {##NaN :a}) #{{##NaN :b}}] [{:a 1} {:a 2}] [[1] '(1)]]]
      (with-redefs [client/read-back (constantly wrong)] (is (not (agrees? x)) (pr-str x))))))

(deftest the-values-the-text-does-not-keep
  (doseq [x [(->Point 1 2) {:a [(->Point 1 2)]} ##NaN [##NaN] {##NaN 1} #{##NaN} (keyword "a b") {(keyword "a b") 1}
             (keyword nil "a/b") (keyword "" "a") (keyword "1 2") (symbol "nil") [(symbol "#_") 1] inc]]
    (is (nil? (round-trip x)))
    (is (nil? (client/read-back x))))
  (testing "a seq that throws when it is read"
    (doseq [in [identity vector #(hash-map :a %) #(vector 1 {:b (list %)})]]
      (is (nil? (client/read-back (in (lazy-seq (throw (ex-info "unreadable" {})))))))))
  (testing "what it keeps comes back plain"
    (doseq [[x y] [[(float 0.5) 0.5] [{(float 0.5) 1} {0.5 1}] [-0.0 0.0] [#{[-0.0]} #{[0.0]}] [[(Boolean. "false")] [false]] [1N 1] [#{(int 3)} #{3}] [{[1N] (int 2)} {[1] 2}]
                   [(sorted-map 2 1 1 2) {1 2 2 1}] [(with-meta {:a (with-meta [1] {:m 1})} {:m 1}) {:a [1]}]
                   [(list 1 2) [1 2]] [(apply array-map (range 40)) (into {} (map vec) (partition 2 (range 40)))]]]
      (is (= (shape y) (shape (client/read-back x))) (pr-str x))
      (is (agrees? x) (pr-str x)))))
