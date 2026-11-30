(ns nido.design.footprint
  "What an arc touches, read against the bands the project declares: whether it changes only the
   Surface band, and so may land without restarting anything but be reloaded in place.

   The classification is read off the declaration and the code at the landed tip, never off a
   label: the Surface band's prefixes from the `(Band Surface …)` form in canvas/, and the
   namespace graph from every ns form under src/, test/ and test-jvm/. Anything it cannot read
   answers not Surface-only — the full landing is the safe one.

   HIDES how a changed path is attributed. A source file belongs to the namespace its ns form
   names. A test-tree file belongs to the scoped set only when it is the source of a test namespace
   whose requires reach a Surface source namespace. A resource, and any other test-tree file — a
   fixture, a helper namespace — is never Surface-only: who reads it cannot be told from the ns
   forms, and a read attributed from the forms' text cannot be shown complete."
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

(def ^:private runtime-features
  "The reader features each runtime that loads these sources reads them with: bb, then the JVM.
   A reader conditional yields one branch per read, so a namespace's requires are those of every
   runtime's read together."
  [#{:bb :clj} #{:clj}])

(defn- declarations
  "Every form of `forms`, at any depth outside quoted data, that declares or enters a namespace: a
   form headed ns, bare or clojure.core-qualified — a nested one too, since loading evaluates it
   wherever it sits, and a local of that name is no reason to skip it — and any symbol naming
   in-ns."
  [forms]
  (letfn [(walk [f]
            (cond
              (and (seq? f) (= 'quote (first f))) nil
              (and (seq? f) ('#{ns clojure.core/ns} (first f))) (cons f (mapcat walk (rest f)))
              (and (symbol? f) (= "in-ns" (name f))) [f]
              (coll? f) (mapcat walk f)
              :else nil))]
    (mapcat walk forms)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:vector :any]]]}
  declared-ns
  "The one ns form `text` declares, as each runtime that loads it reads it — bb first, then the JVM
   — or nil when no runtime reads one. Throws when the text cannot be read, when the runtimes read
   it as different namespaces, and when a runtime's read holds any declaration besides that one ns
   form — a second ns form, however nested or
   whatever it names, or an in-ns — whose requires the one form does not show. The single reading
   of a source's namespace and requires: the classification's graph and the dashboard's reload
   both take theirs from it."
  [text]
  (let [reads (for [features runtime-features
                    :let [opts (e/normalize-opts (assoc parse-opts :features features))
                          ds   (declarations (e/parse-string-all text opts))]
                    :when (seq ds)]
                (if (and (= 1 (count ds)) (seq? (first ds)))
                  (first ds)
                  (throw (ex-info "it declares or enters a namespace more than once, or by in-ns, so what it requires cannot be read"
                                  {}))))]
    (when (seq (distinct (map second reads)))
      (when (next (distinct (map second reads)))
        (throw (ex-info (str "its runtimes read it as different namespaces, " (str/join " and " (distinct (map second reads))))
                        {})))
      (vec reads))))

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

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  surface-prefixes
  "The namespace prefixes the declaration in `tree`'s canvas/ gives the Surface band — the one
   reading of them, for the classification and the dashboard's reload alike. Throws when the
   declaration names no Surface band with a prefix."
  [tree]
  (or (not-empty (get (band-prefixes tree) "Surface"))
      (throw (ex-info "the declaration in canvas/ names no Surface band with a prefix" {}))))

(def ^{:malli/schema [:vector :string]} source-exts
  "The extensions a namespace's source may carry on the bb or the JVM classpath, in the order bb
   resolves a namespace to its file."
  ["bb" "clj" "cljc"])

(defn- index
  "Every file under `tree`'s roots: rel-path -> {:ns :root :kind :test? :requires}. A file with a
   namespace-source extension is read for its ns form, and throws when it holds none; a file with
   another extension is kept with no :ns."
  [tree]
  (into {}
        (for [[root kind] roots
              :when (fs/exists? (fs/path tree root))
              f (fs/glob (fs/path tree root) "**")
              :when (fs/regular-file? f)
              :let [rel  (str (fs/relativize tree f))
                    text (when (some #{(fs/extension f)} source-exts) (slurp (str f)))
                    nsfs (when text
                           (or (try (declared-ns text)
                                    (catch Exception ex
                                      (throw (ex-info (str rel ": " (ex-message ex)) {:path rel}))))
                               (throw (ex-info (str rel " is a namespace source with no ns form, so what it requires cannot be read")
                                               {:path rel}))))]]
          [rel (cond-> {:root root :kind kind
                        :test? (and (= :test kind) (str/ends-with? rel "_test.clj"))}
                 nsfs (assoc :ns (second (first nsfs)) :requires (apply set/union (map requires-of nsfs))))])))

(defn- under? [prefixes n] (boolean (some #(str/starts-with? (str n) %) prefixes)))

(defn- closure
  "Every namespace `n` reaches through `graph`'s requires, `n` excluded unless a cycle returns."
  [graph n]
  (loop [seen #{} todo (vec (graph n))]
    (if-let [[x & more] (seq todo)]
      (if (seen x) (recur seen (vec more)) (recur (conj seen x) (into (vec more) (graph x))))
      seen)))

(defn- reading
  "What the classification reads at `tree`: the Surface and Tasks prefixes, the namespace index
   and its graph, and the scoped test set. Throws when any of it cannot be read."
  [tree]
  (let [surface  (surface-prefixes tree)
        tasks    (get (band-prefixes tree) "Tasks")
        idx      (index tree)
        ;; Every source of a namespace counts — a .bb beside a .clj loads on one runtime and the
        ;; other on the other — so its entry joins them all: their requires, kinds and test-ness.
        by-ns    (reduce (fn [acc [rel m]]
                           (update acc (:ns m)
                                   (fn [prev]
                                     {:rels     (conj (:rels prev #{}) rel)
                                      :kinds    (conj (:kinds prev #{}) (:kind m))
                                      :test?    (boolean (or (:test? prev) (:test? m)))
                                      :requires (set/union (:requires prev #{}) (:requires m))})))
                         {} (filter (comp :ns val) idx))
        graph    (memoize (fn [n] (get-in by-ns [n :requires] #{})))
        reach    (memoize (fn [n] (closure graph n)))
        surface? (fn [n] (under? surface n))
        src-surface? (fn [n] (and (surface? n) (contains? (get-in by-ns [n :kinds]) :src)))
        reaches-surface? (fn [n] (boolean (some src-surface? (reach n))))
        scoped   (into (sorted-set) (for [[n m] by-ns :when (and (:test? m) (reaches-surface? n))] n))]
    {:surface surface :tasks (or tasks []) :idx idx :by-ns by-ns :reach reach
     :surface? surface? :src-surface? src-surface? :reaches-surface? reaches-surface? :scoped scoped}))

(defn- attribute
  "How one changed path stands: {:ok true :seeds #{…}} or {:why \"…\"}."
  [{:keys [idx src-surface? scoped]} tree path]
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
      {:why (str path " is a resource, and a changed resource is never Surface-only")}

      (= :test (roots root))
      (cond
        (and (:ns m) (scoped (:ns m))) {:ok true :seeds #{}}
        (and (:ns m) (:test? m))       {:why (str path " is a test that reaches no Surface namespace")}
        :else {:why (str path " is a test-tree file that is no test reaching Surface, and only such a test is Surface-only")})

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

   Surface-only exactly when every path is a Surface source file or the source of a test namespace
   whose requires reach Surface — never a resource or any other test-tree file — and no source
   namespace outside Surface and Tasks requires its way to Surface. The seeds are the Surface
   namespaces whose source the arc changes. The tests are `reaching-tests`."
  [tree paths]
  (try
    (let [{:keys [by-ns reach src-surface? surface? tasks scoped] :as rd} (reading tree)
          leak (first (sort (for [[n m] by-ns
                                  :when (and (contains? (:kinds m) :src) (not (surface? n)) (not (under? tasks n))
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
