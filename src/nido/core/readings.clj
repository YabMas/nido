(ns nido.core.readings
  "The install check of the readings a release declares (L2b F10): a reading's code reaches no I/O
   namespace and looks up no code by a symbol computed at run time.

   HIDES how the declaration is found in a release, how a reading's closure is followed, and how a
   refusal names what it found.

   A release declares its readings in resources/nido/readings.edn: each reading by the namespaces
   of the functions it names (its roots), the I/O namespaces (by name and by prefix), and the
   resolves exempted, each naming the function it stands in and why it is sound. A reading is
   refused when its closure (`nido.core.code-key`, which over-counts and never misses) holds an I/O
   namespace — named with the path its edges take there — or a call that loads or looks up code by
   a symbol other than a literal one (`code-key/unfollowed`, which refuses what it cannot read as
   literal), outside an exempted function; or when a root names no namespace of the release. A
   release that declares no readings is never refused."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.core.code-key :as code-key]))

(def ^:private declaration-file "resources/nido/readings.edn")

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  declaration
  "The readings declaration of the tree at `root`, or nil when it declares none."
  [root]
  (let [f (io/file root declaration-file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(defn- io? [{:keys [prefixes namespaces]} n]
  (or (contains? (set namespaces) n) (some #(str/starts-with? (str n) %) prefixes)))

(defn- path-to
  "The namespaces the edges of `g` take from `from` to `to`, shortest first found."
  [g from to]
  (loop [q [[from]] seen #{from}]
    (when-let [[p & more] (seq q)]
      (let [x (peek p)]
        (if (= x to)
          p
          (let [nx (remove seen (get-in g [x :edges]))]
            (recur (into (vec more) (map #(conj p %) nx)) (into seen nx))))))))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :symbol :string]] [:sequential :map]]}
  refusals
  "What the declaration `decl` refuses of the namespaces `sources` (namespace to source text): one
   map per finding, naming the :reading and the :rule — :unknown-root, :io-edge (with the :path to
   it) or :unfollowed-resolve (with the :ns, the :name of the call, the definition it stands :in and
   its :at)."
  [decl sources]
  (let [g (code-key/graph sources)
        exempt (set (map :in (:resolve-exempt decl)))]
    (vec
     (for [[reading {:keys [roots]}] (sort-by key (:readings decl))
           finding (let [missing (remove #(contains? sources %) roots)
                         closure (into (sorted-set) (mapcat #(code-key/closure g %)) (remove (set missing) roots))]
                     (concat
                      (for [r missing] {:rule :unknown-root :root r})
                      (for [n closure :when (io? (:io decl) n)]
                        {:rule :io-edge :ns n
                         :path (some #(path-to g % n) roots)})
                      (for [n closure
                            u (code-key/unfollowed (get sources n))
                            :when (not (and (:in u) (contains? exempt (symbol (str n) (str (:in u))))))]
                        (assoc u :rule :unfollowed-resolve :ns n))))]
       (assoc finding :reading reading)))))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  check
  "The install check of the tree at `root`: `{:ok readings}` — the readings it declares, none when
   it declares none — or `{:refused findings}` (`refusals`)."
  [root]
  (if-let [decl (declaration root)]
    (let [found (refusals decl (code-key/sources root "libraries" "resources" "src"))]
      (if (seq found) {:refused found} {:ok (vec (sort (keys (:readings decl))))}))
    {:ok []}))
