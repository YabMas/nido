(ns nido.ui.reload
  "Reload Surface namespaces inside the running dashboard, from the checkout it loaded them from.

   A landing that changed only the Surface band names the namespaces it changed, and this
   re-evaluates them in place, so the dashboard serves the landed code without a restart that
   would drop every connection and chat stream it holds.

   HIDES three decisions. Which namespaces are swept in: every loaded Surface namespace that
   transitively requires a named one, because a Surface namespace may hold a value computed from
   another's definitions (the registry's assembled stylesheet is the case). The order: each after
   the namespaces it requires, read from the ns forms on disk, one reload at a time. And which forms
   are unmapped first: a var whose defonce or defmulti form changed since it was loaded, because
   re-evaluating either form keeps the old value; every other defonce keeps its value, which is what
   keeps the chat registries alive across a reload. Only a plain top-level form is compared; a
   namespace holding one any other way refuses the whole reload, so the caller restarts instead.

   Only names cross into it, never code, and it re-evaluates nothing outside `nido.ui.`. A reload
   that throws stops there and says which namespace and why: babashka has already dropped that
   namespace, state and all, so nothing is put back — the caller restarts the process."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as e]
            [nido.design.footprint :as footprint]))

(def ^:private surface-prefix "nido.ui.")

(defn- surface? [ns-sym] (str/starts-with? (str ns-sym) surface-prefix))

(defn- source-of
  "The source text the classpath holds for `ns-sym` now, or nil: the first file it resolves to, by
   the source extensions the footprint classifies."
  [ns-sym]
  (let [base (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))]
    (some-> (some #(io/resource (str base "." %)) footprint/source-exts) slurp)))

(def ^:private parse-opts
  {:all true :read-cond :allow :features #{:bb :clj}
   :auto-resolve (fn [a] (if (= :current a) 'user a))})

(defn- forms [text] (e/parse-string-all text parse-opts))

(defn- libspec-names
  "The namespaces one :require libspec names: a symbol, a vector naming one, or a prefix list."
  [spec]
  (cond
    (symbol? spec) [spec]
    (and (sequential? spec) (symbol? (first spec)))
    (let [[head & more] spec]
      (if (or (empty? more) (keyword? (first more)))
        [head]
        (for [s more
              n (libspec-names s)]
          (symbol (str head "." n)))))
    :else []))

(defn- declared
  "The ns form `text` declares as babashka reads it — the dashboard's runtime — by the one reading
   the classification uses (`footprint/declared-ns`). Throws when that reading refuses the text or
   finds no ns form in it."
  [text]
  (or (first (footprint/declared-ns text))
      (throw (ex-info "it declares no namespace" {}))))

(defn- requires
  "The namespaces the ns form `text` declares requires (`declared`), tagged with `n` when the text
   cannot be read that way."
  [n text]
  (let [ns-form (try (declared text)
                     (catch Exception ex
                       (throw (ex-info (ex-message ex) {::unreadable n}))))]
    (set (for [clause (drop 2 ns-form)
               :when (and (seq? clause) (#{:require :use} (first clause)))
               spec (rest clause)
               n (libspec-names spec)]
           n))))

(defn- source-span
  "The text of `text` the parsed form `f` was read from, by its location metadata."
  [text f]
  (let [{:keys [row col end-row end-col]} (meta f)
        start (loop [i 0 r 1] (if (< r row) (recur (inc (str/index-of text "\n" i)) (inc r)) i))
        end   (loop [i start r row] (if (< r end-row) (recur (inc (str/index-of text "\n" i)) (inc r)) i))]
    (subs text (+ start (dec col)) (+ end (dec end-col)))))

(defn- once-name? [x] (and (symbol? x) (contains? #{"defonce" "defmulti"} (name x))))

(defn- mentions-once?
  "Whether `f` holds a symbol named defonce or defmulti, under any qualifier, outside quoted data."
  [f]
  (cond
    (and (seq? f) (= 'quote (first f))) false
    (once-name? f) true
    (coll? f) (boolean (some mentions-once? f))
    :else false))

(defn- top-forms
  "`fs` with each top-level `do` opened, recursively: `do` gives its forms no context."
  [fs]
  (mapcat #(if (and (seq? %) (= 'do (first %))) (top-forms (rest %)) [%]) fs))

(defn- libspec-entries
  "[lib opts] for each namespace one :require or :use libspec names, prefix lists opened."
  [spec]
  (cond
    (symbol? spec) [[spec {}]]
    (and (sequential? spec) (symbol? (first spec)))
    (let [[head & more] spec]
      (if (or (empty? more) (keyword? (first more)))
        [[head (apply hash-map (cond-> (vec more) (odd? (count more)) pop))]]
        (for [s more
              [lib opts] (libspec-entries s)]
          [(symbol (str head "." lib)) opts])))
    :else []))

(defn- definers
  "{sym form} for each top-level def-like form of `text`. A name with more than one definition
   besides a declare maps to ::several: which of them is in force at a call depends on where the
   call sits in evaluation order, so no one form can say what the name is."
  [text]
  (reduce (fn [m [sym f]]
            (let [declare? #(and (seq? %) (= "declare" (name (first %))))]
              (cond
                (not (contains? m sym)) (assoc m sym f)
                (declare? f)            m
                (declare? (m sym))      (assoc m sym f)
                :else                   (assoc m sym ::several))))
          {}
          (for [f (top-forms (forms text))
                :when (and (seq? f) (symbol? (first f)) (symbol? (second f))
                           (str/starts-with? (name (first f)) "def"))]
            [(second f) f])))

(defn- unmodelled!
  "Throws: the ns form holds `what`, which the resolution environment does not model, so what a
   symbol names there cannot be told the way the loader tells it."
  [what]
  (throw (ex-info (str "its ns form holds " what ", which the reload does not model") {})))

(defn- ns-env
  "What `text`'s ns form makes a symbol name, as the loader will read it: {:self ns :aliases {alias
   lib} :refers {sym [lib name]} :all {lib #{excluded …}} :core {sym core-name}} — a lib referred
   whole names whatever it defines except what its :exclude or :rename takes away, and :core is
   what :refer-clojure leaves of clojure.core, its :only, :exclude and :rename applied (all of it
   when the form has none). Every clause and option is applied as the loader applies it; one this
   does not model throws, as does `declared`."
  [text]
  (let [ns-form (declared text)
        clauses (filter seq? (drop 2 ns-form))
        _       (doseq [c clauses
                        :when (not (#{:require :use :refer-clojure :import :gen-class :load} (first c)))]
                  (unmodelled! (str "a " (pr-str (first c)) " clause")))
        rc      (some #(when (= :refer-clojure (first %)) (apply hash-map (rest %))) clauses)
        _       (when-let [k (first (remove #{:exclude :only :rename} (keys rc)))]
                  (unmodelled! (str "the :refer-clojure option " k)))
        core    (let [all  (set (keys (ns-publics 'clojure.core)))
                      kept (cond->> (if (:only rc) (set (:only rc)) all)
                             (:exclude rc) (remove (set (:exclude rc))))
                      base (zipmap kept kept)]
                  (reduce (fn [m [old new]] (cond-> (dissoc m old) (contains? m old) (assoc new old)))
                          base (:rename rc)))]
    (reduce (fn [env [kind lib {:keys [as as-alias refer rename only exclude] :as opts}]]
              (when-let [k (first (remove #{:as :as-alias :refer :rename :only :exclude} (keys opts)))]
                (unmodelled! (str "the libspec option " k " on " lib)))
              (let [refer (cond (= :use kind) (or only :all) only only :else refer)
                    env   (cond-> (assoc-in env [:aliases lib] lib)
                            as       (assoc-in [:aliases as] lib)
                            as-alias (assoc-in [:aliases as-alias] lib))
                    env   (cond
                            (= :all refer)
                            (assoc-in env [:all lib] (into (set exclude) (keys rename)))
                            (or (nil? refer) (sequential? refer))
                            (reduce #(assoc-in %1 [:refers %2] [lib %2])
                                    env (remove (set (concat exclude (keys rename))) refer))
                            :else (unmodelled! (str "the :refer " (pr-str refer) " on " lib)))]
                (reduce (fn [e [old new]]
                          (-> e (update :refers dissoc old) (assoc-in [:refers new] [lib old])))
                        env rename)))
            {:self (second ns-form) :core core :all {}}
            (for [clause clauses
                  :when (#{:require :use} (first clause))
                  spec (rest clause)
                  [lib opts] (libspec-entries spec)]
              [(first clause) lib opts]))))

(defn- landed-resolve
  "[lib sym] for what the symbol `s` names by the landed ns form `env` and landed top-level
   definitions `own` alone, or nil for one that names nothing there — a local, interop or a class."
  [env own s]
  (let [nsp (namespace s)]
    (cond
      nsp                      [(get-in env [:aliases (symbol nsp)] (symbol nsp)) (symbol (name s))]
      (contains? own s)        [(:self env) s]
      (get-in env [:refers s]) (get-in env [:refers s])
      :else
      (if-let [lib (first (for [[lib excluded] (:all env)
                                :when (and (not (excluded s))
                                           (if (surface? lib)
                                             (some-> (source-of lib) definers (contains? s))
                                             (some-> (find-ns lib) ns-publics (contains? s))))]
                            lib))]
        [lib s]
        (if-let [c (get-in env [:core s])]
          ['clojure.core c]
          ;; babashka's expansions of clojure.core macros name core's private vars unqualified;
          ;; a public one absent from `:core` was excluded or renamed, so it names nothing here
          (when (and (contains? (ns-interns 'clojure.core) s)
                     (not (contains? (ns-publics 'clojure.core) s)))
            ['clojure.core s]))))))

(defn- resolve-in
  "[lib sym] for what the symbol `s` names in the namespace whose landed ns form is `env` and whose
   landed top-level definitions are `own`, or nil for one that names nothing there — a local, interop
   or a class. The one place a symbol's identity is decided: a head, a definer, a once-form and a
   value are all judged by it. It is the binding loading meets: a loaded namespace keeps every
   mapping and alias it holds now across its reload, so where what it maps `s` (or `s`'s alias) to
   now is not what the landed source names, it throws rather than answer either. A name the landed
   source defines is answered as defined; what a call before that definition meets is judged by
   `landed-doubt`."
  [env own s]
  (let [b      (landed-resolve env own s)
        loaded (find-ns (:self env))
        nsp    (namespace s)
        split! #(throw (ex-info (str "its " s " names " (pr-str b) " in its landed source but " %
                                     " in the namespace loaded now, which keeps that mapping") {}))]
    (cond
      (or (nil? loaded) (and (nil? nsp) (contains? own s))) b
      nsp
      (let [a (get (ns-aliases loaded) (symbol nsp))]
        (if (and a (not= (ns-name a) (first b))) (split! (str "alias " nsp " of " (ns-name a))) b))
      :else
      (let [v (get (ns-map loaded) s)]
        (if (and (var? v) (not= [(ns-name (:ns (meta v))) (:name (meta v))] b))
          (split! (str (ns-name (:ns (meta v))) "/" (:name (meta v))))
          b)))))

(defn- core-once?
  "Whether the head `h` names clojure.core's defonce or defmulti where it stands."
  [env own h]
  (and (symbol? h) (contains? #{['clojure.core 'defonce] ['clojure.core 'defmulti]} (resolve-in env own h))))

(defn- definition-kind
  "Whether the definition form `form` of `sym` makes a macro, as loading it will: :macro when the
   def its expansion holds for `sym` carries :macro on its name, whichever position of the form
   put it there; :fn when every such def carries none; :unknown for a form whose head does not name
   a clojure.core definer where it stands (`resolve-in` over `env` and `own`), whose expansion
   fails or holds no def of `sym`. A defmacro is :macro by its head, since babashka's expansion of
   it does not carry the mark."
  [env own sym form]
  (let [h        (first form)
        [lib k]  (if (= 'def h) ['clojure.core 'def] (resolve-in env own h))
        kind     (when (= 'clojure.core lib) (name k))]
    (cond
      (not (#{"def" "defn" "defn-" "defmacro" "defonce" "defmulti" "declare"} kind)) :unknown
      (= "defmacro" kind) :macro
      :else
      (let [x    (try (binding [*ns* (the-ns 'clojure.core)]
                        (macroexpand (cons (if (= "def" kind) 'def (symbol "clojure.core" kind)) (rest form))))
                      (catch Throwable _ ::failed))
            defs (when (not= ::failed x)
                   (filter #(and (seq? %) (= 'def (first %)) (= sym (second %)))
                           (tree-seq coll? seq [x])))]
        (cond
          (empty? defs)                               :unknown
          (some #(:macro (meta (second %))) defs)     :macro
          :else                                       :fn)))))

(defn- prior-bindings
  "[lib sym] for every binding of `s` in force in the namespace whose landed ns form is `env`
   before its own landed definition of `s` runs: what the loaded namespace maps it to now —
   interned, referred or clojure.core's — and what the landed ns form maps it to."
  [env s]
  (distinct
   (remove nil?
           [(let [v (some-> (find-ns (:self env)) ns-map (get s))]
              (when (var? v) [(ns-name (:ns (meta v))) (:name (meta v))]))
            (landed-resolve env {} s)])))

(declare judge-var)

(defn- landed-doubt
  "Why `sym`, defined in `defs` (`definers` of the landed source of `lib`, whose ns form is `env`),
   may be a macro the loaded definition does not show, or nil. Every binding a call may meet is
   judged: the landed definition, and each binding in force before it runs (`prior-bindings`) —
   the one a call the reload evaluates before the landed definition meets — so any being a macro
   refuses."
  [lib sym env defs]
  (if-let [form (get defs sym)]
    (if-let [prior (some (fn [[l k]]
                           (let [j (if (= l lib)
                                     (when (some-> (find-ns l) ns-interns (get k) meta :macro) :macro)
                                     (judge-var l k))]
                             (when j (str lib "/" sym " is bound before its landed definition to " l "/" k
                                          (if (string? j) (str ", which cannot be judged: " j) ", a macro")
                                          ", which a call before that definition still meets"))))
                         (prior-bindings env sym))]
      prior
     (cond
      (= ::several form)
      (str lib "/" sym " is defined more than once, so what a call of it names depends on where it sits")
      :else
      (case (definition-kind env defs sym form)
        :fn      nil
        :macro   (str lib "/" sym " is a macro in its landed source, which may define a defonce or defmulti")
        :unknown (str lib "/" sym " is defined by a " (first form) " form, which may make it a macro"))))
    (str lib "/" sym " is defined by no form its landed source shows, so it may be a macro")))

(def ^:private load-safe
  "The clojure.core functions a form the reload evaluates may reference: each one computes on the
   values it is handed and neither evaluates or loads code, reaches a var or a namespace by its
   name, moves evaluation to another namespace, nor changes what a name maps to or a var's
   metadata. The set is fixed rather than derived — it lists what is known safe, so a core function
   not on it, called or passed as a value, refuses the reload whatever it does (refer, ns-unmap,
   intern, alias, eval, require, in-ns, alter-meta! and every one added later). clojure.core's
   macros are not listed: each is expanded and its expansion judged."
  '#{* *err* *ns* *out* + - -locking-impl / < <= = == > >= abs add-watch apply array-map
     assoc assoc-in atom binding-conveyor-fn boolean boolean? butlast char char? chunk
     chunk-append chunk-buffer chunk-cons chunk-first chunk-rest chunked-seq? class class?
     coll? comp compare compare-and-set! complement completing concat conj cons constantly
     contains? count cycle dec dedupe deliver deref disj dissoc distinct distinct? double
     drop drop-last drop-while empty empty? even? every-pred every? ex-cause ex-data ex-info
     ex-message false? ffirst filter filterv find first flatten flush fn? fnext fnil force
     format frequencies future-call gensym get get-in group-by hash hash-map hash-set ident?
     identity ifn? inc instance? int int? integer? interleave interpose into iterate juxt
     keep keep-indexed key keys keyword keyword? last list list* list? long map map-indexed
     map? mapcat mapv max max-key memoize merge merge-with meta min min-key mod name
     namespace nat-int? neg-int? neg? newline next nfirst nil? nnext not not-any? not-empty
     not-every? not= ns-name nth nthnext nthrest number? odd? parse-boolean parse-double
     parse-long parse-uuid partial partition partition-all partition-by peek pop
     pop-thread-bindings pos-int? pos? pr pr-str print print-str println println-str prn
     prn-str promise push-thread-bindings qualified-keyword? quot random-uuid range re-find
     re-groups re-matcher re-matches re-pattern re-seq realized? reduce reduce-kv reduced
     reduced? rem remove remove-watch repeat repeatedly replace reset! rest reverse rseq
     second select-keys seq seq-to-map-for-destructuring sequence seq? sequential? set set?
     simple-keyword? slurp some some-fn some? sort sort-by sorted-map sorted-set
     special-symbol? spit split-at split-with str string? subs subvec swap! swap-vals!
     symbol symbol? take take-last take-nth take-while trampoline transduce tree-seq true?
     unchecked-inc update update-in update-keys update-vals uuid? val vals var? vary-meta
     vec vector vector? volatile! vreset! vswap! with-meta zero? zipmap})

(defn- judge-var
  "How `sym` in `lib` stands as a head, by what will be in force when the reload evaluates it: nil
   for a function, {:macro var} for a macro whose loaded definition is the one in force — clojure.core's,
   or one of a namespace the reload does not re-evaluate — or why it cannot be judged. A Surface
   namespace's definitions are read from the source the classpath holds now, the landed one, since
   the reload may re-evaluate it before the namespace calling it."
  [lib sym]
  (cond
    (surface? lib)
    (if-let [t (source-of lib)]
      (landed-doubt lib sym (ns-env t) (definers t))
      (str lib " has no source on the classpath, so whether " sym " is a macro is unknown"))
    :else
    (let [v (some-> (find-ns lib) ns-interns (get sym))]
      (cond
        (nil? v)            (str lib "/" sym " resolves to nothing loaded, so it may be a macro the landing added")
        (:macro (meta v))   {:macro v}
        :else               nil))))

(defn- in-force-ns
  "The namespace `n` resolves classes and expands macros in: itself once loaded, and clojure.core
   for one the reload has yet to load for the first time, whose own imports are not in force yet."
  [n]
  (or (find-ns n) (the-ns 'clojure.core)))

(defn- symbol-doubt
  "Why the symbol `s`, in any position of a form of `n` and no local there (`locals`), refuses the
   reload, or nil: it names a clojure.core function outside `load-safe`, or names nothing — no definition, refer,
   alias or class — so it may be anything the landing made it. Interop names are left to the forms
   that hold them."
  [n env own locals s]
  (cond
    (or (locals s) (special-symbol? s) (= '& s)) nil
    (let [nm (name s)] (and (nil? (namespace s)) (or (str/starts-with? nm ".") (str/ends-with? nm ".")))) nil
    :else
    (if-let [[lib sym] (resolve-in env own s)]
      (when-let [r (some (fn [[l k]] (when (and (= 'clojure.core l) (not (load-safe k))
                                                (not (some-> (ns-resolve 'clojure.core k) meta :macro)))
                                       k))
                         (cons [lib sym] (when (= lib (:self env)) (prior-bindings env s))))]
        (str "it refers to " r ", a clojure.core function not known to leave code and the names in force alone"))
      (when-not (class? (try (ns-resolve (in-force-ns n) s) (catch Throwable _ nil)))
        (str "it names " s ", which nothing it defines, refers or requires names, so it may be anything the landing made it")))))

(defn- judge-head
  "How the head symbol `h` of a call in namespace `n` stands (`judge-var`), by what it names there
   (`resolve-in` over the landed ns form `env` and top-level definitions `own`). A head that names
   nothing is left to `symbol-doubt`."
  [n env own h]
  (when-not (special-symbol? h)
    (when-let [[lib sym] (resolve-in env own h)]
      (cond
        (= lib (:self env)) (landed-doubt lib sym env own)
        (or (surface? lib) (find-ns lib)) (judge-var lib sym)
        (class? (try (ns-resolve (in-force-ns n) lib) (catch Throwable _ nil))) nil
        :else (str "its " h " names nothing loaded, so it may be a macro the landing added")))))

(defn- bound-syms
  "Every symbol a binding form binds — conservatively, every symbol it holds."
  [x]
  (set (filter symbol? (tree-seq coll? seq [x]))))

(defn- macro-doubt
  "Why loading the top-level form `f` of namespace `n` may define a once-form its text does not
   show, or reach code that does, or nil. The form is judged fully expanded, as loading compiles
   it: every clojure.core macro call in it, at any depth, is expanded by the definition in force,
   and what it expands to judged in turn, with the locals its binding forms introduce (`locals`)
   told apart from what the namespace names. Refused: a defonce or defmulti the expansion holds; a
   call, at any depth, of a macro from outside clojure.core, whose expansion may read what loading
   gives it (&env, &form, the bound namespace and dynamic vars) and so is not reproduced here;
   a symbol in any position, called or as a value, that names a clojure.core function outside `load-safe` or names
   nothing (`symbol-doubt`); a head whose definition the landing may make a macro; and an expansion
   that fails. What a symbol names is decided by `resolve-in` alone."
  [n env own locals f top?]
  (let [walk (fn walk
               ([xs] (walk locals xs))
               ([ls xs] (some #(macro-doubt n env own ls % false) xs)))]
    (cond
      (symbol? f) (symbol-doubt n env own locals f)
      (and (seq? f) (= 'quote (first f))) nil
      (seq? f)
      (let [h (first f)]
        (cond
          (#{'let* 'loop*} h)
          (let [[bv & body] (rest f)]
            (loop [[[b init] & more] (partition 2 bv) ls locals]
              (if (nil? b)
                (walk ls body)
                (or (macro-doubt n env own ls init false) (recur more (into ls (bound-syms b)))))))

          (= 'letfn* h)
          (let [[bv & body] (rest f)
                ls (into locals (take-nth 2 bv))]
            (or (walk ls (take-nth 2 (rest bv))) (walk ls body)))

          (= 'fn* h)
          (let [[nm & more] (rest f)
                ls     (cond-> locals (symbol? nm) (conj nm))
                more   (if (symbol? nm) more (rest f))
                arities (if (vector? (first more)) [more] more)]
            (some (fn [[params & body]] (walk (into ls (bound-syms params)) body)) arities))

          (= 'catch h)
          (let [[_ _ e & body] f] (walk (cond-> locals (symbol? e) (conj e)) body))

          (= 'def h) (walk (nnext f))

          (= 'case* h)
          (let [[_ ge _ _ default imap] f]
            (if (map? imap)
              (or (walk [ge default]) (walk (map #(when (sequential? %) (second %)) (vals imap))))
              (walk (rest f))))

          (= '. h)
          (let [[_ target m & args] f]
            (or (macro-doubt n env own locals target false)
                (walk (if (seq? m) (concat (rest m) args) args))))

          (and (symbol? h) (locals h)) (walk (rest f))

          (core-once? env own h)
          (str "its " h " is a defonce or defmulti that is not a plain top-level form")

          :else
          (let [j (when (symbol? h) (or (symbol-doubt n env own locals h) (judge-head n env own h)))]
            (cond
              (string? j) j
              (and (:macro j) top? (not= 'clojure.core (ns-name (:ns (meta (:macro j))))))
              (str "its top-level " h " is a macro from " (ns-name (:ns (meta (:macro j))))
                   ", which may define a defonce or defmulti")
              ;; only clojure.core's expansions are taken as the loader's: any other macro is code
              ;; that may read what loading hands it and the check cannot — its &env, its &form,
              ;; the namespace and dynamic vars bound around it — so it is never expanded here
              (and (:macro j) (not= 'clojure.core (ns-name (:ns (meta (:macro j))))))
              (str "its " h " is a macro from " (ns-name (:ns (meta (:macro j))))
                   ", whose expansion may depend on what loading gives it, which the check cannot reproduce")
              (:macro j)
              (let [m (meta (:macro j))
                    x (try (binding [*ns* (in-force-ns n)]
                             (macroexpand-1 (cons (symbol (str (ns-name (:ns m))) (str (:name m))) (rest f))))
                           (catch Throwable _ ::failed))]
                (cond
                  (= ::failed x) (str "its " h " is a macro whose expansion failed")
                  (= x f)        (walk (rest f))
                  :else          (macro-doubt n env own locals x top?)))
              (symbol? h) (some #(macro-doubt n env own locals % (and top? (= 'do h))) (rest f))
              :else (walk f)))))
      (map? f) (walk (mapcat identity f))
      (coll? f) (walk f)
      :else nil)))

(defn- ns-doubt
  "Why the ns form `f`, in the source of namespace `n`, refuses the reload, or nil: it declares a
   namespace other than `n`, so what follows it is evaluated there — outside Surface, perhaps —
   and its once-forms are not `n`'s; or it asks a require to reload what it names, or loads a file
   by a :load clause, either of which may re-evaluate a namespace outside Surface. Its requires are
   otherwise the ones the reload already orders. Entering a namespace any other way is refused
   by `load-safe`."
  [n f]
  (cond
    (not= n (second f))
    (str "its source declares namespace " (second f) ", which is not " n)
    (some #{:reload :reload-all} (tree-seq coll? seq f))
    "its ns form requires with :reload, which may re-evaluate a namespace outside Surface"
    (some #(and (seq? %) (= :load (first %))) f)
    "its ns form loads a file by :load, which may evaluate code no form shows"))

(defn- once-forms
  "{:forms {var-symbol [key …]}} for the defonce and defmulti forms of `text`, the source of loaded
   namespace `n` — one key per such form naming the symbol, in source order, its own text — or
   {:unsure \"…\"} when the text cannot show them all.

   Only a plain one counts: a top-level form, or one inside top-level `do`s, whose head names
   clojure.core's defonce or defmulti where it stands (`core-once?`) — bare, qualified or renamed —
   naming a symbol, its body holding no other. Any
   other mention of either — inside a `let`, a `when`, a body, under another qualifier — and any
   top-level call of a macro from outside clojure.core or of a head `n` does not resolve, and any
   call at any depth — a plain one's body included — of a macro that expands to either, or whose
   definition the landing may change, and any reference to code that evaluates or loads code
   (`macro-doubt`), is a once-form the reload cannot tell changed or not, so the reload is refused
   rather than risk serving its old value; so is an ns form that requires with :reload, which may
   re-evaluate a namespace outside Surface. Quoted data defines nothing. Keys are text, not the value read from it, since a read creates a fresh regex or gensym
   each time and those compare unequal."
  [n text]
  (try
   (let [env (ns-env text)
        own (definers text)]
    (reduce (fn [acc f]
              (let [h (when (seq? f) (first f))]
                (cond
                  (and (core-once? env own h)
                       (symbol? (second f)) (not (mentions-once? (nnext f))))
                  (if-let [why (some #(macro-doubt n env own #{} % false) (nnext f))]
                    (reduced {:unsure why})
                    (update-in acc [:forms (second f)] (fnil conj []) (source-span text f)))

                  (= ['clojure.core 'ns] (when (symbol? h) (resolve-in env own h)))
                  (if-let [why (ns-doubt n f)] (reduced {:unsure why}) acc)

                  (mentions-once? f)
                  (reduced {:unsure (str "it holds a defonce or defmulti that is not a plain top-level form"
                                         (when (symbol? h) (str ", in its top-level " h)))})

                  :else (if-let [why (macro-doubt n env own #{} f true)] (reduced {:unsure why}) acc))))
            {:forms {}}
            (top-forms (forms text))))
   (catch Exception ex
     {:unsure (str "its namespace, or one it calls into, cannot be read: " (ex-message ex))})))

(defonce ^:private loaded-forms
  ;; ns -> the once-forms its loaded code was evaluated from: every Surface namespace loaded when
  ;; `remember-loaded!` ran whose once-forms its source showed, and each one a reload loaded for
  ;; the first time whose once-forms its source showed. A namespace absent here — loaded by
  ;; neither, its source missing or its once-forms unsure, or dropped by a reload of it that
  ;; failed — has once-forms the reload cannot tell changed or not, so a reload that would
  ;; re-evaluate it is refused.
  (atom {}))

(defonce ^:private reload-lock (Object.))

(defn- loaded-lib?
  "Whether the loader holds `n` as loaded — so a plain require of it evaluates nothing. A namespace
   existing is not that: one made by create-ns, in-ns or an :as-alias was never loaded from source."
  [n]
  (contains? (loaded-libs) n))

(defn- loaded-surface
  "Every Surface namespace the loader loaded and that exists now."
  []
  (set (filter #(and (surface? %) (find-ns %)) (loaded-libs))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  remember-loaded!
  "Remember the defonce and defmulti forms of every loaded Surface namespace, as their source
   holds them now. Called once the dashboard has loaded its code, so a later reload can tell a
   form a landing changed from one it left alone."
  []
  (reset! loaded-forms
          (into {} (for [n (loaded-surface)
                         :let [t (source-of n)]
                         :when t
                         :let [o (once-forms n t)]
                         :when (:forms o)]
                     [n (:forms o)]))))

(defn- closure
  "Every namespace `n` reaches through `graph`'s requires."
  [graph n]
  (loop [seen #{} todo (vec (graph n))]
    (if-let [[x & more] (seq todo)]
      (if (seen x) (recur seen (vec more)) (recur (conj seen x) (into (vec more) (graph x))))
      seen)))

(defn- order
  "`nses` each after the ones among them it reaches, by `reach` (ns -> every ns it transitively
   requires)."
  [nses reach]
  (loop [todo (set nses) done []]
    (if (empty? todo)
      done
      (let [ready (sort (filter #(empty? (disj (into #{} (filter todo) (reach %)) %)) todo))
            ;; a cycle cannot load at all; take the rest in name order rather than loop
            batch (if (seq ready) ready (sort todo))]
        (recur (reduce disj todo batch) (into done batch))))))

(defn- sweep
  "`seeds` that are loaded, with every loaded Surface namespace that transitively requires one,
   in reload order. `graph` is the requires the sources on the classpath hold now, of every Surface
   namespace, loaded or not: a path through a namespace the landing introduced is a path too, so a
   dependent reached only through it is swept in, and each is reloaded after what it reaches."
  [seeds loaded graph]
  (let [reach  (memoize (fn [n] (closure graph n)))
        roots  (set (filter loaded seeds))
        closed (into roots (filter #(some roots (reach %))) loaded)]
    (order closed reach)))

(defn- first-loads
  "Every namespace re-evaluating `plan` will load for the first time — not loaded now (`loaded-lib?`), reached
   from a namespace of `plan` through the requires of the landed sources (`text`), transitively —
   in name order, or {:failed ns :why} for one the reload cannot check before it loads: a
   namespace outside Surface, one with no source, one whose requires cannot be read."
  [plan text]
  (loop [todo (vec (mapcat #(requires % (text %)) plan)) seen #{}]
    (if-let [[x & more] (seq todo)]
      (cond
        (or (seen x) (loaded-lib? x)) (recur (vec more) seen)
        (not (surface? x))
        {:failed x :why "the reload would load it for the first time, and it is outside Surface"}
        (nil? (text x)) {:failed x :why "the reload would load it, and its source is not on the classpath"}
        :else (recur (into (vec more) (requires x (text x))) (conj seen x)))
      (vec (sort seen)))))

(defn- remember-new!
  "Remember the once-forms of each Surface namespace loaded now and not in `before`: one the reload
   of another loaded for the first time, from the source the classpath holds now."
  [before]
  (doseq [m (remove before (loaded-surface))
          :let [t (source-of m)
                o (when t (once-forms m t))]
          :when (:forms o)]
    (swap! loaded-forms assoc m (:forms o))))

(defn- reload-one!
  "Unmap each once-form of `n` that changed between its remembered loaded ones and `now`
   (`once-forms`) — added, edited or removed — then re-evaluate it. nil, or why it failed. A Surface
   namespace its reload loads for the first time is remembered as it loaded, whether or not the
   reload of `n` completed. A namespace whose loaded once-forms are not remembered is neither
   unmapped nor re-evaluated."
  [n now]
  (let [was    (get @loaded-forms n)
        before (conj (loaded-surface) n)]
    (if (nil? was)
      "what its loaded defonce and defmulti forms were is not known, so which changed cannot be told"
      (do
        ;; a name on either side: one the landing added or changed, and one it removed
        (doseq [sym (distinct (concat (keys was) (keys now)))
                :when (not= (get now sym) (get was sym))]
          (ns-unmap n sym))
        (try
          (require n :reload)
          (swap! loaded-forms assoc n now)
          nil
          (catch Throwable t
            (swap! loaded-forms dissoc n)
            (or (ex-message t) (str (class t))))
          (finally (remember-new! before)))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :symbol]] :map]}
  reload!
  "Reload the Surface namespaces `names` and every loaded Surface namespace that transitively
   requires one of them, each after the ones it reaches, one reload at a time — the requires read
   from the sources the classpath holds now, through Surface namespaces not loaded yet too, so a
   dependency the landing introduced orders the reload as the loaded ones do. A named namespace
   that is not loaded is not loaded by it: whatever later requires it reads it from disk.

   {:reloaded [ns …]} once every one was re-evaluated, or {:failed ns :why \"…\" :reloaded [ns …]}
   at the first that was not. Refused before any reload: a name outside `nido.ui.` among them; a
   namespace the reload would load for the first time that it cannot check (`first-loads`); and a
   namespace it would re-evaluate or first load whose defonce and defmulti forms its text cannot
   show (`once-forms`), or one it would re-evaluate whose loaded ones are not remembered
   (`loaded-forms`) — the caller then restarts the process, which is always correct."
  [names]
  (locking reload-lock
    (if-let [bad (first (remove surface? names))]
      {:failed bad :why "not a Surface namespace — only nido.ui.* reloads" :reloaded []}
      (let [loaded (loaded-surface)
            text   (memoize source-of)
            texts  (into {} (keep (fn [n] (when-let [t (text n)] [n t]))) loaded)
            graph  (memoize (fn [n] (if-let [t (text n)] (set (filter surface? (requires n t))) #{})))
            plan   (try (sweep (map symbol names) loaded graph)
                        (catch clojure.lang.ExceptionInfo ex
                          (if-let [n (::unreadable (ex-data ex))]
                            {:failed n :why (str "what it requires cannot be read: " (ex-message ex)) :reloaded []}
                            (throw ex))))
            fresh  (when (and (not (map? plan)) (every? text plan))
                     (try (first-loads plan text)
                          (catch clojure.lang.ExceptionInfo ex
                            (if-let [n (::unreadable (ex-data ex))]
                              {:failed n :why (str "what it requires cannot be read: " (ex-message ex))}
                              (throw ex)))))
            ;; every namespace the reload evaluates is checked: the ones it re-evaluates and the
            ;; ones it loads for the first time
            onces  (when (vector? fresh)
                     (into {} (for [n (concat plan fresh)] [n (once-forms n (text n))])))]
        (cond
          (map? plan) plan
          (some #(nil? (get texts %)) plan)
          {:failed (some #(when (nil? (get texts %)) %) plan) :why "its source is not on the classpath" :reloaded []}
          (map? fresh) (assoc fresh :reloaded [])
          (some #(not (contains? @loaded-forms %)) plan)
          {:failed (some #(when-not (contains? @loaded-forms %) %) plan)
           :why "what its loaded defonce and defmulti forms were is not known, so which changed cannot be told"
           :reloaded []}
          :else
          (if-let [[n o] (first (filter (comp :unsure val) (sort-by key onces)))]
            ;; refused before any reload, so nothing is left half-reloaded
            {:failed n :why (str "the reload cannot tell its defonce and defmulti forms apart: " (:unsure o))
             :reloaded []}
            (loop [[n & more] plan done []]
              (if (nil? n)
                {:reloaded done}
                (if-let [why (reload-one! n (:forms (get onces n)))]
                  {:failed n :why why :reloaded done}
                  (recur more (conj done n)))))))))))
