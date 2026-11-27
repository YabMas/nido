(ns nido.design.footprint
  "What an arc touches, read against the bands the project declares: whether it changes only the
   Surface band, and so may land without restarting anything but be reloaded in place.

   The classification is read off the declaration and the code at the landed tip, never off a
   label: the Surface band's prefixes from the `(Band Surface …)` form in canvas/, and the
   namespace graph from every ns form under src/, test/ and test-jvm/. Anything it cannot read
   answers not Surface-only — the full landing is the safe one.

   HIDES how a changed path is attributed. A source file belongs to the namespace its ns form
   names. A resource or a test-tree file that is no namespace's source is attributed to the
   namespaces that NAME it: their text holds its path — under its source root or the repo — or a
   string that is exactly one of its directories, below the root. A test-tree namespace that is no
   test is attributed to the namespaces that reach it, by their requires or by naming it. A
   namespace that reads such a file through a path its forms do not resolve to a literal — a
   parameter, a computed name, a whole classpath root — may read it, so it counts against the
   file as a namer would; it never counts as the namer a resource needs."
  (:require [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]
            [edamame.core :as e]))

(def ^:private roots
  "Where namespaces live, and whether they are tests."
  {"src" :src "test" :test "test-jvm" :test})

(def ^:private parse-opts
  {:all true :read-cond :allow :features #{:bb :clj}
   :auto-resolve (fn [a] (if (= :current a) 'user a))
   :readers (fn [_] identity)})

(defn- ns-form
  "The ns form `text` opens with, or nil when its first form is no ns form. Throws when that form
   cannot be read."
  [text]
  (let [f (e/parse-next (e/reader text) (e/normalize-opts parse-opts))]
    (when (and (seq? f) (= 'ns (first f))) f)))

(defn- libspec-names [spec]
  (cond
    (symbol? spec) [spec]
    (and (sequential? spec) (symbol? (first spec)))
    (let [[head & more] spec]
      (if (or (empty? more) (keyword? (first more)))
        [head]
        (for [s more n (libspec-names s)] (symbol (str head "." n)))))
    :else []))

(defn- requires-of [form]
  (set (for [clause (drop 2 form)
             :when (and (seq? clause) (#{:require :use} (first clause)))
             spec (rest clause)
             n (libspec-names spec)]
         n)))

(defn- band-prefixes
  "{band-name [prefix …]} for every `(Band …)` form under `tree`'s canvas/."
  [tree]
  (into {}
        (for [f (fs/glob (fs/path tree "canvas") "**.clj")
              form (e/parse-string-all (slurp (str f)) parse-opts)
              :when (and (seq? form) (= 'Band (first form)))
              :let [opts (first (filter map? form))]
              :when (seq (:prefix opts))]
          [(name (second form)) (vec (:prefix opts))])))

(defn- index
  "Every namespace file under `tree`'s roots: rel-path -> {:ns :root :kind :test? :requires :text}.
   A .clj file with no ns form is kept, with no :ns."
  [tree]
  (into {}
        (for [[root kind] roots
              :when (fs/exists? (fs/path tree root))
              f (fs/glob (fs/path tree root) "**.clj")
              :let [rel  (str (fs/relativize tree f))
                    text (slurp (str f))
                    form (ns-form text)]]
          [rel (cond-> {:root root :kind kind :text text
                        :test? (and (= :test kind) (str/ends-with? rel "_test.clj"))}
                 form (assoc :ns (second form) :requires (requires-of form)))])))

(defn- under? [prefixes n] (boolean (some #(str/starts-with? (str n) %) prefixes)))

(defn- closure
  "Every namespace `n` reaches through `graph`'s requires, `n` excluded unless a cycle returns."
  [graph n]
  (loop [seen #{} todo (vec (graph n))]
    (if-let [[x & more] (seq todo)]
      (if (seen x) (recur seen (vec more)) (recur (conj seen x) (into (vec more) (graph x))))
      seen)))

(defn- names?
  "Whether `text` names the file at `rel` (under its root `root`): it holds its path, or names one
   of its directories as a directory a path is built from — under the root's name
   (`\"resources/asking\"`, or `\"resources\" \"asking\"` as path segments, the directory as
   one string or one per level); a directory below a top-level one, exactly, or as its segments
   given to a call building or reading a path (`(io/file dir \"app\" \"sub\")`); a top-level
   one ending in `/` as an argument of such a call (`(str \"project-briefings/\" …)`), or with
   or without its `/` as the argument of a `resource` call (`(io/resource \"app\")`); or any
   one leading, under the root's name or not, a pattern a glob is given
   (`(fs/glob root \"app/**.edn\")`). A bare one-word string — `\"nido\"`, `\"nido/\"` as a
   key prefix, `(fs/path home \"nido\" …)` — is a word as often as a directory, so outside those
   calls it names nothing."
  [text root rel]
  (let [in-root (str (fs/relativize root rel))
        dirs    (->> (iterate fs/parent (fs/parent in-root))
                     (take-while some?)
                     (map str)
                     (remove str/blank?))
        q       (fn [x] (java.util.regex.Pattern/quote x))
        ;; a call's arguments before the string, an argument that is itself a call included
        args    "[^()]*?(?:\\([^()]*\\)[^()]*?)*?"
        ;; a directory written as one string, or as its segments given one per argument
        ;; (`(?:a/b|a" "b)`)
        segs    (fn [d] (str "(?:" (q d) "|" (str/join "\"\\s+\"" (map q (str/split d #"/"))) ")"))]
    (or (str/includes? text in-root)
        (some (fn [d]
                (or (str/includes? text (str "\"" root "/" d "\""))
                    (str/includes? text (str "\"" root "/" d "/\""))
                    (re-find (re-pattern (str "\"" (q root) "\"\\s+\"" (segs d) "/?\"")) text)
                    (re-find (re-pattern (str "\\((?:[\\w.-]+/)?glob\\s+" args "\"(?:" (q root) "/)?" (q d)
                                              "/[^\"]*\\*"))
                             text)
                    (when (str/includes? d "/")
                      (or (str/includes? text (str "\"" d "\""))
                          (str/includes? text (str "\"" d "/\""))))
                    (re-find (re-pattern (str "\\((?:[\\w.-]+/)?resource\\s+" args "\"" (q d) "/?\"")) text)
                    (re-find (re-pattern (str "\\((?:[\\w.-]+/)?(?:resource|file|path|str|glob)\\s+" args "\""
                                              (if (str/includes? d "/") (str (segs d) "/?") (str (q d) "/"))
                                              "\""))
                             text)))
              dirs))))

(def ^:private classpath-roots
  "The trees on the classpath beside src/, which an `io/resource` call reads from."
  #{"resources" "test" "test-jvm"})

(defn- call-named?
  "Whether `form` is a call of a function named `names` holds, under any alias."
  [names form]
  (and (seq? form) (symbol? (first form)) (contains? names (name (first form)))))

(defn- bound-literals
  "{sym string} for each `def` whose value is a string literal, and each `let` binding to one, in
   `forms`."
  [forms]
  (into {}
        (for [f (tree-seq coll? seq forms)
              pair (cond
                     (and (call-named? #{"def"} f) (symbol? (second f)) (string? (last f)) (> (count f) 2))
                     [[(second f) (last f)]]
                     (and (call-named? #{"let" "loop" "binding" "when-let" "if-let"} f) (vector? (second f)))
                     (for [[k v] (partition 2 (second f)) :when (and (symbol? k) (string? v))] [k v])
                     :else nil)]
          pair)))

(defn- reads-unresolved
  "What `text` reads through a path it does not write as a literal, so its target cannot be told
   from its text: {:roots #{root …} :names [{:name s :prefix? bool} …]}, read from its forms. A
   `resource` call reads under every classpath root (`:roots`) unless its argument is a literal —
   which `names?` sees — a `str` led by one, a prefix of what it reads, or a symbol bound to one
   (`bound-literals`); those two are kept in `:names`. A path call reads under every file of a
   classpath root it names last, or before an argument that is not a literal
   (`(io/file \"resources\" d)`, `(fs/path dir \"resources\")`). A text that does not read as
   forms reads under every classpath root."
  [text]
  (if-let [forms (try (e/parse-string-all text parse-opts) (catch Exception _ nil))]
    (let [bound (bound-literals forms)
          calls (filter seq? (tree-seq coll? seq forms))
          res   (for [f calls :when (call-named? #{"resource"} f)
                      :let [arg (second f)]
                      :when (not (string? arg))]
                  (cond
                    (and (call-named? #{"str"} arg) (string? (second arg))) {:name (second arg) :prefix? true}
                    (and (symbol? arg) (bound arg)) {:name (bound arg)}
                    :else {:all true}))
          fs-root (for [f calls :when (call-named? #{"file" "path" "glob" "list-dir" "file-seq" "resource"} f)
                        [a b] (partition 2 1 [nil] (rest f))
                        :when (and (string? a) (contains? classpath-roots (str/replace a #"/$" ""))
                                   (not (string? b)))]
                    (str/replace a #"/$" ""))]
      {:roots (into (set fs-root) (when (some :all res) classpath-roots))
       :names (vec (remove :all res))})
    {:roots classpath-roots :names []}))

(def ^:private reads-unresolved* (memoize reads-unresolved))

(defn- reaches?
  "Whether `text` may read the file at `rel`, under root `root`, through a path it does not write
   as a literal (`reads-unresolved`): under a root it reads unresolved, or by a name it resolves
   that is the file's path, one of its directories, or — a `str` prefix — a start of its path."
  [text root rel]
  (let [{:keys [roots names]} (reads-unresolved* text)
        in-root (str (fs/relativize root rel))]
    (boolean
     (or (contains? roots root)
         (some (fn [{:keys [name prefix?]}]
                 (let [n (str/replace name #"/$" "")]
                   (if prefix?
                     (str/starts-with? in-root name)
                     (or (= n in-root) (str/starts-with? in-root (str n "/"))))))
               names)))))

(defn- reading
  "What the classification reads at `tree`: the Surface and Tasks prefixes, the namespace index
   and its graph, and the scoped test set. Throws when any of it cannot be read."
  [tree]
  (let [bands    (band-prefixes tree)
        surface  (get bands "Surface")
        tasks    (get bands "Tasks")
        _        (when-not (seq surface)
                   (throw (ex-info "the declaration in canvas/ names no Surface band with a prefix" {})))
        idx      (index tree)
        by-ns    (into {} (for [[rel m] idx :when (:ns m)] [(:ns m) (assoc m :rel rel)]))
        graph    (memoize (fn [n] (get-in by-ns [n :requires] #{})))
        reach    (memoize (fn [n] (closure graph n)))
        surface? (fn [n] (under? surface n))
        src-surface? (fn [n] (and (surface? n) (= :src (get-in by-ns [n :kind]))))
        reaches-surface? (fn [n] (boolean (some src-surface? (reach n))))
        scoped   (into (sorted-set) (for [[n m] by-ns :when (and (:test? m) (reaches-surface? n))] n))]
    {:surface surface :tasks (or tasks []) :idx idx :by-ns by-ns :reach reach
     :surface? surface? :src-surface? src-surface? :reaches-surface? reaches-surface? :scoped scoped}))

(defn- namers
  "The namespaces whose text names the file at `rel` under `root`."
  [{:keys [by-ns]} root rel]
  (set (for [[n m] by-ns :when (names? (:text m) root rel)] n)))

(defn- reachers
  "The namespaces whose text may read the file at `rel` under `root` through a path it does not
   write as a literal (`reaches?`). They establish no reader, so they only ever count against."
  [{:keys [by-ns]} root rel]
  (set (for [[n m] by-ns :when (reaches? (:text m) root rel)] n)))

(defn- attribute
  "How one changed path stands: {:ok true :seeds #{…}} or {:why \"…\"}."
  [{:keys [idx by-ns reach surface? src-surface? scoped] :as rd} tree path]
  (let [m    (get idx path)
        root (first (str/split path #"/"))]
    (cond
      (not (fs/exists? (fs/path tree path)))
      {:why (str path " is not in the landed tree")}

      (and m (= :src (:kind m)))
      (if (and (:ns m) (src-surface? (:ns m)))
        {:ok true :seeds #{(:ns m)}}
        {:why (str path " is the source of " (or (:ns m) "no namespace") ", outside Surface")})

      (= "resources" root)
      (let [ns-set   (namers rd "resources" path)
            readers  (set (filter src-surface? ns-set))
            outside  (remove surface? ns-set)
            unknown  (remove surface? (reachers rd "resources" path))]
        (cond
          (empty? readers) {:why (str path " is a resource no Surface source namespace names")}
          (seq outside)    {:why (str path " is named outside Surface, by " (first (sort outside)))}
          (seq unknown)    {:why (str path " may be read outside Surface, by " (first (sort unknown))
                                  ", through a path its text does not resolve")}
          :else            {:ok true :seeds readers}))

      (= :test (roots root))
      (let [own     (:ns m)
            reached (when own (set (for [n (keys by-ns) :when (contains? (reach n) own)] n)))
            ns-set  (disj (into (namers rd root path) reached) own)
            outside (remove scoped ns-set)
            unknown (remove scoped (disj (reachers rd root path) own))]
        (cond
          (and own (scoped own)) {:ok true :seeds #{}}
          (and own (:test? m))   {:why (str path " is a test that reaches no Surface namespace")}
          (empty? (filter scoped ns-set))
          {:why (str path " is reached by no test that reaches Surface")}
          (seq outside)
          {:why (str path " is reached by " (first (sort outside)) ", which is no test that reaches Surface")}
          (seq unknown)
          {:why (str path " may be read by " (first (sort unknown))
                     ", which is no test that reaches Surface, through a path its text does not resolve")}
          :else {:ok true :seeds #{}}))

      :else
      {:why (str path " is in no band")})))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :symbol]]}
  reaching-tests
  "The test namespaces at `tree`, in the bb and the JVM suite alike, whose transitive requires
   reach a Surface source namespace. Throws when the tree cannot be read."
  [tree]
  (vec (:scoped (reading tree))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] :map]}
  footprint
  "The footprint of an arc changing `paths` (relative to `tree`) at `tree`: {:surface-only? true
   :seeds [ns …] :tests [ns …]}, or {:surface-only? false :why \"…\"}.

   Surface-only exactly when every path is a Surface source file, a resource some Surface source
   namespace names and no namespace outside Surface names, or a test-tree file only tests that
   reach Surface reach — and no source namespace outside Surface and Tasks requires its way to
   Surface. The seeds are the Surface namespaces a reload starts from: those whose source the arc
   changes and those naming a resource it changes. The tests are `reaching-tests`."
  [tree paths]
  (try
    (let [{:keys [by-ns reach src-surface? surface? tasks scoped] :as rd} (reading tree)
          leak (first (sort (for [[n m] by-ns
                                  :when (and (= :src (:kind m)) (not (surface? n)) (not (under? tasks n))
                                             (some src-surface? (reach n)))]
                              n)))]
      (cond
        (empty? paths) {:surface-only? false :why "the arc changes no path"}
        leak {:surface-only? false :why (str leak " is outside Surface and Tasks, and requires its way to Surface")}
        :else
        (let [rs  (map #(attribute rd tree %) paths)
              bad (first (keep :why rs))]
          (if bad
            {:surface-only? false :why bad}
            {:surface-only? true
             :seeds (vec (sort (apply set/union (map :seeds rs))))
             :tests (vec scoped)}))))
    (catch Exception ex
      {:surface-only? false :why (str "the classification could not read the tree: " (ex-message ex))})))
