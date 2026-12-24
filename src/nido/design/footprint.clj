(ns nido.design.footprint
  "What an arc touches, read against the bands the project declares: whether it changes only the
   Surface band, and so may land by moving the dashboard alone onto a release of its own, with no
   core upgrade.

   The classification is read off the declaration and the code at the landed tip, never off a
   label: the Surface band's prefixes from the `(Band Surface …)` form in canvas/, and the
   namespace graph from every ns form under src/, test/ and test-jvm/. Anything it cannot read
   answers not Surface-only — the full landing is the safe one.

   HIDES how a changed path is attributed. A source file belongs to the namespace its ns form
   names. A test-tree file belongs to the scoped set only when it is the source of a test namespace
   whose requires reach a Surface source namespace. A resource, and any other test-tree file — a
   fixture, a helper namespace — is never Surface-only: who reads it cannot be told from the ns
   forms, and a read attributed from the forms' text cannot be shown complete. A canvas/ file is
   attributed by the Modules its forms declare: Surface-only when every one pairs, by name, with a
   Surface source namespace and it declares nothing else but the Kinds they hold — no claim either,
   at top level or inside an element's form."
  (:require [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.walk :as walk]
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
   of a source's namespace and requires: the classification's graph takes its from it."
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
              form (try (e/parse-string-all (slurp (str f)) parse-opts)
                        (catch Exception ex
                          (throw (ex-info (str (fs/relativize tree f) ": " (ex-message ex)) {}))))
              :when (and (seq? form) (= 'Band (first form)))
              :let [opts (first (filter map? form))]
              :when (seq (:prefix opts))]
          [(name (second form)) (vec (:prefix opts))])))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  surface-prefixes
  "The namespace prefixes the declaration in `tree`'s canvas/ gives the Surface band — the one
   reading of them, for the classification. Throws when the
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

(defn- pairs-with?
  "Whether the namespace `n` realizes a canvas Module named `module-name`, as the declaration
   pairs them: the module's name is a dotted suffix of the namespace's, - and . alike."
  [module-name n]
  (let [norm #(str/replace (str %) "-" ".")
        m    (norm module-name)
        ns   (norm n)]
    (or (= ns m) (str/ends-with? ns (str "." m)))))

(defn- head
  "The unqualified name a form is headed by, as a symbol — a canvas file may refer a structure or
   reach it through an alias, `c/Claim` — or nil."
  [form]
  (when (and (seq? form) (symbol? (first form))) (symbol (name (first form)))))

(defn- renames
  "{local-name original-name} for every name the ns form `nsf` refers under another, by a
   libspec's :rename."
  [nsf]
  (into {}
        (for [spec  (tree-seq coll? seq nsf)
              :when (sequential? spec)
              [k m] (partition 2 1 spec)
              :when (and (= :rename k) (map? m))
              [original local] m]
          [local original])))

(defn- under-original-names
  "`decls` with every form headed by a name `nsf` renames headed by the original name instead, at
   any depth, so a form is known by the structure it declares and not by what the file calls it."
  [nsf decls]
  (let [original (renames nsf)]
    (walk/postwalk (fn [f]
                     (if (and (seq? f) (contains? original (first f)))
                       (cons (original (first f)) (rest f))
                       f))
                   decls)))

(defn- module-forms
  "Every Module form in `form`, itself included, at any depth."
  [form]
  (filter #(= 'Module (head %))
          (tree-seq coll? seq form)))

(def ^:private statement-heads
  "The forms that declare a claim: nido's Claim and the fabric's statement types."
  '#{Claim Guarantee Rely Assumption Requirement Decision Generic})

(defn- statement-forms
  "Every claim form in `form` at any depth — one written inside an element's form is that
   element's clause (fukan's clauses on elements), and a claim is judged, whoever its owner."
  [form]
  (filter (comp statement-heads head)
          (tree-seq coll? seq form)))

(defn- structure-forms
  "Every form in `form`, at any depth, that declares the structure Modules sit in — a Band, a
   Stratum or a Fulfilment — which no Surface module's form may carry."
  [form]
  (filter (comp '#{Band Stratum Fulfilment} head)
          (tree-seq coll? seq form)))

(defn- canvas-attribution
  "How a changed canvas/ file stands, read from its forms at `tree`: {:ok true} when it
   declares at least one Module, holds after its ns form only Module forms and Kind forms some
   Module form in it holds as :child, no claim, Band, Stratum or Fulfilment at any depth, and every Module form, at any depth,
   pairs with exactly one
   src namespace and that namespace is a Surface one; else {:why \"…\"} naming the path. Its
   path below canvas/ plays no part."
  [{:keys [by-ns src-surface?]} tree path]
  (let [no    (fn [why] {:why (str path " is a canvas file that " why ", and only one declaring only Surface modules is Surface-only")})
        forms (when (str/ends-with? path ".clj")
                (try (e/parse-string-all (slurp (str (fs/path tree path))) parse-opts)
                     (catch Exception _ ::unreadable)))]
    (cond
      (nil? forms)             (no "is not a .clj declaration")
      (= ::unreadable forms)   (no "cannot be read")
      (not (and (seq? (first forms)) (= 'ns (ffirst forms))))
      (no "does not open with an ns form")
      :else
      (let [decls   (under-original-names (first forms) (rest forms))
            others  (remove (comp '#{Module Kind} head) decls)
            modules (mapcat module-forms decls)
            held    (set (for [m modules
                               opts (filter map? m)
                               c (:child opts)]
                           c))
            looses  (for [d decls
                          :when (and (= 'Kind (head d)) (not (held (second d))))]
                      d)
            srcs    (for [[n m] by-ns :when (contains? (:kinds m) :src)] n)
            unpaired (first (for [m modules
                                  :let [ns (filter #(pairs-with? (second m) %) srcs)]
                                  :when (not= 1 (count ns))]
                              [(second m) (count ns)]))
            outside (first (for [m modules
                                 :let [n (first (filter #(pairs-with? (second m) %) srcs))]
                                 :when (not (src-surface? n))]
                             [(second m) n]))
            clause  (first (mapcat statement-forms decls))
            structure (first (mapcat structure-forms decls))]
        (cond
          (seq others) (let [other (first others)]
                         (no (str "holds a top-level " (if (seq? other) (str "(" (first other) " …) form") "form other than a Module or a Kind"))))
          clause   (no (str "declares the claim " (second clause) " in an element's form"))
          structure (no (str "declares the " (head structure) " " (second structure) " in an element's form"))
          (empty? modules) (no "declares no Module")
          (seq looses) (no (str "declares the Kind " (second (first looses)) " no Module in it holds"))
          unpaired (no (str "declares the Module " (first unpaired) ", which pairs with "
                            (if (zero? (second unpaired)) "no src namespace" (str (second unpaired) " src namespaces"))))
          outside  (no (str "declares the Module " (first outside) ", realized by " (second outside) " outside Surface"))
          :else    {:ok true})))))

(defn- attribute
  "How one changed path stands: {:ok true} or {:why \"…\"}."
  [{:keys [idx src-surface? scoped] :as rd} tree path]
  (let [m    (get idx path)
        root (first (str/split path #"/"))]
    (cond
      (not (fs/exists? (fs/path tree path)))
      {:why (str path " is not in the landed tree")}

      (and m (= :src (:kind m)))
      (if (and (:ns m) (src-surface? (:ns m)))
        {:ok true}
        {:why (str path " is the source of " (or (:ns m) "no namespace") ", outside Surface")})

      (= "resources" root)
      {:why (str path " is a resource, and a changed resource is never Surface-only")}

      (= :test (roots root))
      (cond
        (and (:ns m) (:test? m) (scoped (:ns m))) {:ok true}
        (and (:ns m) (:test? m))       {:why (str path " is a test that reaches no Surface namespace")}
        :else {:why (str path " is a test-tree file that is no test reaching Surface, and only such a test is Surface-only")})

      (= "canvas" root)
      (canvas-attribution rd tree path)

      :else
      {:why (str path " is in no band")})))

(defn ^{:malli/schema [:=> [:cat :map] [:or [:enum :all :skip-fukan] [:vector :symbol]]]}
  landing-tests
  "The tests a landing whose arc has `footprint` (`footprint`) runs: the named namespaces, :all, or
   :skip-fukan — all but those that start a real fukan, only where the gate found the arc touches
   nothing they exercise (:fukan? false); the nightly suite runs those.
   The one place that chooses, so another rule replaces this one and nothing else: whatever it
   answers, the gate runs it, and reruns what failed by the run's own report."
  [{:keys [surface-only? tests fukan?]}]
  (cond surface-only?   (vec tests)
        (false? fukan?) :skip-fukan
        :else           :all))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :symbol]]}
  reaching-tests
  "The test namespaces at `tree`, in the bb and the JVM suite alike, whose transitive requires
   reach a Surface source namespace. Throws when the tree cannot be read."
  [tree]
  (vec (:scoped (reading tree))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] :map]}
  footprint
  "The footprint of an arc changing `paths` (relative to `tree`) at `tree`: {:surface-only? true
   :tests [ns …]}, or {:surface-only? false :why \"…\"}.

   Surface-only exactly when every path is a Surface source file, the source of a test namespace
   whose requires reach Surface, or a canvas/ file declaring only Surface modules — never a resource
   or any other test-tree file — and no source
   namespace outside Surface and Tasks requires its way to Surface. The tests are
   `reaching-tests`."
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
             :tests (vec scoped)}))))
    (catch Exception ex
      {:surface-only? false :why (str "the classification could not read the tree: " (ex-message ex))})))
