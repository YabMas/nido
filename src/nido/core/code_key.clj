(ns nido.core.code-key
  "Code keys: what moves when the code behind a reading changes.

   HIDES how a namespace's edges are read off its source, how its closure is followed, and what a
   key is a hash of.

   A namespace's edges are the namespaces of the tree it requires, every one a literal symbol names
   to a `require` or a resolve, and every one a symbol anywhere in its code names, quoted or not, read
   off its tokens alone so no reading of the forms around it can lose one —
   `(requiring-resolve 'nido.core.store/resume-leases!)` reaches nido.core.store as surely as a
   require does, however the call is named, rebound or aliased (an alias names a namespace the ns
   form requires, an edge already), and a quoted prefix list, `(nido [b])`, names each namespace in it. The rule over-counts, never misses a literal: quoted data that
   is never resolved is an edge too, and so may be a form the reader would discard or a vector read
   as a prefix list — each can only move a key needlessly. What a line comment or a string holds is
   no code. A source is read as each runtime a release runs under reads it, the JVM and Babashka, and
   its edges are those of both; an ns form counts wherever it stands in the file, its `ns` qualified
   or not. A resolve of a symbol computed at run time is an
   edge no reading of the source can follow; refusing one in a reading's closure is the install
   check's (F10), not this namespace's. Its closure is itself and everything its edges reach,
   transitively, among the namespaces of the tree.

   A namespace's code key is the SHA-256 of the dependency pins and the source text of every
   namespace in its closure. The pins are every dependency map `deps.edn` and `bb.edn` declare
   (:deps and an alias's :extra-deps, :override-deps, :default-deps and :replace-deps), each where
   it is declared, and the source of each library they reach by :local/root, wherever it lies:
   a change of a pinned library moves every key, one of a namespace moves the key of every
   namespace whose closure holds it, and a change of source no closure holds moves none. Keys
   over-invalidate, never under-invalidate: a changed body moves every key whose closure holds its
   namespace, whatever the change reaches, and quoted data adds edges.

   Murmur's vocabulary takes the keys as :code (`nido.libraries.murmur.vocab`); a release records
   them at install (`nido.core.release/install-release!`), for whoever checks a vocabulary out of
   that release."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.security MessageDigest)))

(defn- sha256 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- libspec-names
  "The namespaces one libspec names, as `require` reads it: a symbol, a vector naming one and then
   its options, or a prefix list — a list, or a vector whose second item is no option."
  [spec]
  (cond
    (symbol? spec) [spec]
    (and (vector? spec) (or (= 1 (count spec)) (keyword? (second spec))))
    (filter symbol? (take 1 spec))
    (sequential? spec) (let [[prefix & more] spec]
                         (when (symbol? prefix)
                           (for [m more
                                 :let [n (if (sequential? m) (first m) m)]
                                 :when (symbol? n)]
                             (symbol (str prefix "." n)))))
    :else nil))

(def ^:private token
  "One token of Clojure source, its whitespace and line ends the reader's own: whitespace is what
   `Character/isWhitespace` says, and a comment ends at a carriage return as at a newline. The
   repetitions are possessive, so a long string costs no stack."
  (re-pattern (str "(?s)[\\p{javaWhitespace},]++"                       ; whitespace
                   "|;[^\\n\\r]*+|#![^\\n\\r]*+"                        ; a comment
                   "|#?\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\""            ; a string or a regex
                   "|\\\\(?:[A-Za-z0-9]++|.)"                           ; a character
                   "|#_|#'|#\\?@|#\\?|#\\^|##|#=|#:[^\\p{javaWhitespace},;\"()\\[\\]{}`~@^\\\\]*+|#" ; a dispatch
                   "|~@|[`'~@^]|[()\\[\\]{}]"                           ; a prefix, a delimiter
                   "|[^\\p{javaWhitespace},;\"()\\[\\]{}`~@^\\\\]++")))                 ; a symbol, keyword or number

(defn- tokens
  "The tokens of `text` that are neither whitespace nor comment, each [string start]."
  [^String text]
  (let [m (re-matcher token text)]
    (loop [ts (transient [])]
      (if (.find m)
        (let [t (.group m)]
          (recur (if (re-find #"^(?:[\p{javaWhitespace},;]|#!)" t) ts (conj! ts [t (.start m)]))))
        (persistent! ts)))))

(def ^:private kinds {"(" :list "[" :vector "{" :map})

(def ^:private runtimes
  "The reader features of each runtime a release's source is loaded by: the JVM's, and Babashka's."
  [#{":clj"} #{":bb" ":clj"}])

(declare read-node)

(defn- read-nodes
  "The nodes from token `i` up to the delimiter closing them, and the index after it, as a runtime
   of `features` reads them."
  [features ts i]
  (loop [i i nodes []]
    (let [[t] (get ts i)]
      (cond
        (or (nil? t) (#{")" "]" "}"} t)) [nodes (inc i)]
        (= "#_" t) (recur (second (read-node features ts (inc i))) nodes)
        (= "#?@" t) (let [[n j] (read-node features ts i)] (recur j (into nodes (:nodes n))))
        :else (let [[n j] (read-node features ts i)] (recur j (if (= :none (:kind n)) nodes (conj nodes n))))))))

(defn- branch
  "The node a reader conditional's `nodes` read as under `features`, or nil."
  [features nodes]
  (some (fn [[k v]] (when (or (= ":default" (:text k)) (contains? features (:text k))) v)) (partition 2 nodes)))

(defn- read-node
  "The node at token `i` and the index after it: {:kind :start :end}, with the :text of an :atom and
   the :nodes of anything holding others; metadata is the :meta of the node it is on. A form is read as data, never evaluated, and needs no
   alias or tag its source uses to be known here."
  [features ts i]
  (let [[t start] (get ts i)
        end-of (fn [j] (let [[t s] (get ts (dec j))] (if t (+ s (count t)) start)))
        ;; a prefix is on the next form there is, past a conditional that reads as none
        next-form (fn [j] (let [[x k] (read-node features ts j)]
                            (if (and (= :none (:kind x)) (< k (count ts))) (recur k) [x k])))
        prefixed (fn [kind n]
                   (let [[nodes j] (reduce (fn [[nodes j] _] (let [[x j] (next-form j)] [(conj nodes x) j]))
                                           [[] (inc i)] (range n))]
                     [{:kind kind :start start :end (end-of j) :nodes nodes} j]))]
    (cond
      (nil? t) [{:kind :none} (inc i)]
      (kinds t) (let [[nodes j] (read-nodes features ts (inc i))]
                  [{:kind (kinds t) :start start :end (end-of j) :nodes nodes} j])
      (= "#_" t) (read-node features ts (second (read-node features ts (inc i))))
      (= "'" t) (prefixed :quote 1)
      (= "`" t) (prefixed :syntax-quote 1)
      (#{"^" "#^"} t) (let [[{[m on] :nodes} j] (prefixed :other 2)]
                        [(assoc on :start start :meta (cons m (:meta on))) j])
      (= "#" t) (if (kinds (first (get ts (inc i))))
                  (read-node features ts (inc i))                  ; #(…) and #{…}
                  (prefixed :other 2))                    ; a tag, and what it is on
      (#{"#?" "#?@"} t) (let [[{:keys [nodes]} j] (read-node features ts (inc i))]
                          [(or (branch features nodes) {:kind :none}) j])
      (#{"~" "~@" "@" "#'" "##" "#="} t) (prefixed :other 1)
      (str/starts-with? t "#:") (let [[n j] (read-node features ts (inc i))] [(assoc n :start start) j])
      :else [{:kind :atom :text t :start start :end (+ start (count t))} (inc i)])))

(defn- readings
  "The top-level nodes of `text` as each runtime reads it; one reading when it holds no conditional."
  [text]
  (let [ts (tokens text)]
    (for [features (if (str/includes? text "#?") runtimes (take 1 runtimes))]
      (first (read-nodes features ts 0)))))

(defn- quoted
  "The node `node` quotes — under a quote, a syntax quote or (quote …) — or nil."
  [{:keys [kind nodes]}]
  (cond (#{:quote :syntax-quote} kind) (first nodes)
        (and (= :list kind) (= "quote" (:text (first nodes)))) (second nodes)))

(defn- literal
  "`node` as the data its literal symbols make it, `q?` when it is under a quote: symbols quoted
   there or on their own, keywords, lists and vectors; nil for whatever else it holds."
  [q? {:keys [kind text nodes] :as node}]
  (if-let [x (quoted node)]
    (literal true x)
    (case kind
      :atom (cond (str/starts-with? text ":") (keyword (subs text 1))
                  q? (let [x (try (edn/read-string text) (catch Exception _ nil))] (when (symbol? x) x)))
      :list (map #(literal q? %) nodes)
      :vector (mapv #(literal q? %) nodes)
      :other (when (= 1 (count nodes)) (literal q? (first nodes))) ; ~'x in a syntax quote
      nil)))

(defn- ns-form
  "The ns form `node` is, as data, or nil: a list headed by `ns`, qualified or not."
  [{:keys [kind nodes] :as node}]
  (when (and (= :list kind) (= :atom (:kind (first nodes))) (re-find #"^(?:[^:]+/)?ns$" (:text (first nodes))))
    (literal true node)))

(defn- required
  "The namespaces the require and use clauses of the ns form `form` name; a clause is a list or a
   vector, as `ns` takes either."
  [form]
  (mapcat (fn [clause]
            (when (and (sequential? clause) (ident? (first clause)) (#{"require" "use"} (name (first clause))))
              (mapcat libspec-names (rest clause))))
          (drop 2 form)))

(defn- declared
  "The namespaces the ns forms at the top level of `text`, or in a `do` there, declare."
  [text]
  (letfn [(walk [{:keys [kind nodes] :as node}]
            (if (and (= :list kind) (#{"do" "clojure.core/do"} (:text (first nodes))))
              (mapcat walk (rest nodes))
              (let [n (second (ns-form node))] (when (simple-symbol? n) [n]))))]
    (distinct (mapcat walk (apply concat (readings text))))))

(defn- named
  "Every namespace the code of `text` names: those an ns form anywhere in it requires, and those its
   quoted symbols name — a symbol's namespace when it is
   qualified, itself when not, and, for a list or vector of them, each namespace it names read as a
   prefix list. What call, or none, is handed them is not asked: a literal symbol is the only way a
   require or a resolve can be followed, so this holds every one, whether the call is renamed,
   rebound or aliased, at the cost of counting quoted data too."
  [text]
  (letfn [(walk [q? {:keys [kind nodes meta] :as node}]
            (let [q? (or q? (some? (quoted node)))]
              (concat (case kind
                        :atom (when-let [x (when q? (literal q? node))]
                                (when (symbol? x) [(if (namespace x) (symbol (namespace x)) x)]))
                        (:list :vector) (when (some->> (first nodes) (literal q?) symbol?)
                                          (libspec-names (literal q? node)))
                        nil)
                      (some-> (ns-form node) required)
                      (mapcat #(walk q? %) meta)
                      (mapcat #(walk q? %) nodes))))]
    (mapcat #(walk false %) (apply concat (readings text)))))

(defn- token-names
  "Every namespace a symbol token of the code of `text` names, quoted or not — its namespace when it
   is qualified, itself when not — read off the tokens alone, so no reading of the forms around it
   can lose one."
  [text]
  (for [[t] (tokens text)
        :when (re-find #"^[^\":\\#0-9+\-.'`~@^()\[\]{}]|^[+\-](?![0-9])|^\." t)
        :let [i (str/index-of t "/")]]
    (symbol (if (and i (pos? i)) (subs t 0 i) t))))

(defn ^{:malli/schema [:=> [:cat [:map-of :symbol :string]] [:map-of :symbol :map]]}
  graph
  "Each namespace of `sources` (namespace to source text) with its edges among them (`:edges`)."
  [sources]
  (let [known (set (keys sources))]
    (into {}
          (for [[n text] sources]
            [n {:edges (into (sorted-set)
                             (filter #(and (contains? known %) (not= n %)))
                             (concat (named text) (token-names text)))}]))))

(defn ^{:malli/schema [:=> [:cat [:map-of :symbol :map] :symbol] [:set :symbol]]}
  closure
  "Namespace `n` and every namespace its edges in `g` reach, transitively."
  [g n]
  (loop [seen (sorted-set) todo [n]]
    (if-let [[x & more] (seq todo)]
      (if (contains? seen x)
        (recur seen more)
        (recur (conj seen x) (into (vec more) (get-in g [x :edges]))))
      seen)))

(defn ^{:malli/schema [:=> [:cat [:map-of :symbol :string] :string] [:map-of :symbol :string]]}
  code-keys
  "Every namespace of `sources` to its code key under the pins `pins` (what `pins` answers): the
   SHA-256 of the pins and of the source of each namespace in its closure."
  [sources pins]
  (let [g (graph sources)
        text-hash (update-vals sources sha256)]
    (into (sorted-map)
          (for [n (keys sources)]
            [n (sha256 (str pins "\n" (str/join "\n" (for [m (closure g n)] (str m " " (text-hash m))))))]))))

(defn- source-files [dir]
  (when (.isDirectory (io/file dir))
    (sort-by str (filter #(let [p (str %)] (and (.isFile ^java.io.File %) (re-find #"\.(?:clj[cs]?|bb)$" p)))
                         (file-seq (io/file dir))))))

(defn ^{:malli/schema [:=> [:cat :string [:* :string]] [:map-of :symbol :string]]}
  sources
  "Every namespace under `root`'s directories `dirs` (src/ when none is named) to its source text,
   named by the ns forms it holds; the texts of a namespace several files declare are joined."
  [root & dirs]
  (reduce (fn [m [n text]] (update m n #(if % (str % "\n" text) text)))
          {}
          (for [d (or (seq dirs) ["src"])
                f (source-files (str root "/" d))
                :let [text (slurp f)]
                n (declared text)]
            [n text])))

(defn- dependency-maps
  "Every dependency map of a deps.edn's or bb.edn's text, each [path map], the path the text of the
   map keys it is declared under. Only the dependency maps are read as edn, so a form edn
   refuses elsewhere in the file (`#(…)` in a task) costs no pin, and one inside a dependency map
   throws rather than leave it unpinned."
  [text]
  (letfn [(text-of [{:keys [start end]}] (subs text start end))
          (walk [path {:keys [kind nodes]}]
            (when (= :map kind)
              (mapcat (fn [[k v]]
                        (let [path (conj path (text-of k))]
                          (if (and (#{":deps" ":extra-deps" ":override-deps" ":default-deps" ":replace-deps"} (peek path))
                                   (= :map (:kind v)))
                            [[path (edn/read-string {:default tagged-literal} (text-of v))]]
                            (walk path v))))
                      (partition 2 nodes))))]
    (walk [] (ffirst (read-nodes (peek runtimes) (tokens text) 0)))))

(defn- maps-of [dir file]
  (let [f (io/file dir file)] (when (.isFile f) (dependency-maps (slurp f)))))

(defn- canonical
  "The edn value `x` with each map and set in it as its entries in a fixed order, so equal values
   print alike however they were written."
  [x]
  (cond (map? x) [:map (sort-by pr-str (for [[k v] x] [(canonical k) (canonical v)]))]
        (set? x) [:set (sort-by pr-str (map canonical x))]
        (vector? x) (mapv canonical x)
        (seq? x) (map canonical x)
        :else x))

(defn- library-hash
  "The SHA-256 of the library at `dir`: what its deps.edn says — the coordinates it pins its own
   dependencies to, in whatever order — and its source files, each named from `dir`; or its one file when it is a jar."
  [^java.io.File dir]
  (if (.isFile dir)
    (sha256 (slurp dir :encoding "ISO-8859-1"))
    (sha256 (str/join "\n" (concat
                             (let [d (io/file dir "deps.edn")] (when (.isFile d) [(str "deps.edn " (sha256 (pr-str (canonical (edn/read-string {:default tagged-literal} (slurp d))))))]))
                             (for [f (source-files (str dir))]
                               (str (subs (str f) (count (str dir))) " " (sha256 (slurp f)))))))))

(defn- local-libraries
  "Every library the dependency maps `maps` of `dir` reach by :local/root, through one another's
   deps.edn too: each library, named by its path from `dir` (its canonical path when it lies
   outside), to its hash — whichever way it was reached, so the pins do not move with the order a
   map is written in."
  [dir maps]
  (loop [todo (for [[_ m] maps [_ coord] m] [[] dir coord]) seen #{} found {}]
    (if-let [[[via from coord] & more] (seq todo)]
      (let [r (:local/root coord)
            lib (when r (if (.isAbsolute (io/file r)) (io/file r) (io/file from r)))
            id (when lib (.getCanonicalPath ^java.io.File lib))]
        (if (or (nil? lib) (seen id))
          (recur more seen found)
          (recur (concat more (for [[_ m] (maps-of lib "deps.edn") [_ c] m]
                                [(conj via r) lib c]))
                 (conj seen id)
                 (assoc found (let [base (str (.getCanonicalPath (io/file dir)) "/")]
                                (if (str/starts-with? id base) (subs id (count base)) id))
                        (library-hash lib)))))
      found)))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  pins
  "What a checkout or release at `root` pins its dependencies to: each dependency map of its
   deps.edn and bb.edn under the place that declares it, sorted, and the SHA-256 of the source of
   each library they reach by :local/root, inside `root` or out of it."
  [root]
  (let [maps (for [file ["deps.edn" "bb.edn"] [path m] (maps-of root file)] [(into [file] path) m])
        by-text #(sort-by (comp pr-str first) %)]
    (pr-str {:maps (vec (by-text (for [[path m] maps]
                                   [path (canonical m)])))
             :locals (vec (by-text (local-libraries root maps)))})))

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :symbol :string]]}
  of-tree
  "Every namespace of the checkout or release at `root` to its code key: those under src/ and
   resources/, and those of the libraries it carries under libraries/."
  [root]
  (code-keys (sources root "libraries" "resources" "src") (pins root)))
