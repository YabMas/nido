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

(defn- requires
  "The namespaces `text`'s ns form requires."
  [text]
  (let [ns-form (first (filter #(and (seq? %) (= 'ns (first %))) (forms text)))]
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

(defn- head-doubt
  "Why the top-level call `f` in loaded namespace `n` may define a once-form its text does not show,
   or nil: its head is a macro from outside clojure.core, which may expand to one, or a symbol `n`
   does not resolve, which the landing may have made one."
  [n f]
  (let [h (when (seq? f) (first f))]
    (when (and (symbol? h) (not (special-symbol? h)))
      (let [v (try (ns-resolve (the-ns n) h) (catch Throwable _ nil))
            m (some-> v meta)]
        (cond
          (nil? v) (str "its top-level " h " resolves to nothing loaded, so it may be a macro the landing added")
          (and (var? v) (:macro m) (not= 'clojure.core (some-> (:ns m) ns-name)))
          (str "its top-level " h " is a macro from " (ns-name (:ns m)) ", which may define a defonce or defmulti")
          :else nil)))))

(defn- once-forms
  "{:forms {var-symbol [key …]}} for the defonce and defmulti forms of `text`, the source of loaded
   namespace `n` — one key per such form naming the symbol, in source order, its own text — or
   {:unsure \"…\"} when the text cannot show them all.

   Only a plain one counts: a top-level form, or one inside top-level `do`s, whose head is defonce
   or defmulti (bare or clojure.core-qualified), naming a symbol, its body holding no other. Any
   other mention of either — inside a `let`, a `when`, a body, under another qualifier — and any
   top-level call of a macro from outside clojure.core or of a head `n` does not resolve, is a
   once-form the reload cannot tell changed or not, so the reload is refused rather than risk
   serving its old value. Quoted data defines nothing. Keys are text, not the value read from it,
   since a read creates a fresh regex or gensym each time and those compare unequal."
  [n text]
  (reduce (fn [acc f]
            (let [h (when (seq? f) (first f))]
              (cond
                (and ('#{defonce defmulti clojure.core/defonce clojure.core/defmulti} h)
                     (symbol? (second f)) (not (mentions-once? (nnext f))))
                (update-in acc [:forms (second f)] (fnil conj []) (source-span text f))

                (mentions-once? f)
                (reduced {:unsure (str "it holds a defonce or defmulti that is not a plain top-level form"
                                       (when (symbol? h) (str ", in its top-level " h)))})

                :else (if-let [why (head-doubt n f)] (reduced {:unsure why}) acc))))
          {:forms {}}
          (top-forms (forms text))))

(defonce ^:private loaded-forms
  ;; ns -> the once-forms its loaded code was evaluated from: every Surface namespace loaded when
  ;; `remember-loaded!` ran, and each one a reload loaded for the first time. A namespace absent
  ;; here was loaded by neither, so what its once-forms were is unknown and each is unmapped.
  (atom {}))

(defonce ^:private reload-lock (Object.))

(defn- loaded-surface []
  (set (filter surface? (map ns-name (all-ns)))))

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
  "Unmap the once-forms `now` (`once-forms`) of `n` that changed, then re-evaluate it. nil, or why it failed. A Surface
   namespace its reload loads for the first time is remembered as it loaded, whether or not the
   reload of `n` completed."
  [n now]
  (let [was    (get @loaded-forms n ::unknown)
        before (conj (loaded-surface) n)]
    (doseq [[sym src] now
            :when (or (= ::unknown was) (not= src (get was sym)))]
      (ns-unmap n sym))
    (try
      (require n :reload)
      (swap! loaded-forms assoc n now)
      nil
      (catch Throwable t
        (swap! loaded-forms dissoc n)
        (or (ex-message t) (str (class t))))
      (finally (remember-new! before)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :symbol]] :map]}
  reload!
  "Reload the Surface namespaces `names` and every loaded Surface namespace that transitively
   requires one of them, each after the ones it reaches, one reload at a time — the requires read
   from the sources the classpath holds now, through Surface namespaces not loaded yet too, so a
   dependency the landing introduced orders the reload as the loaded ones do. A named namespace
   that is not loaded is not loaded by it: whatever later requires it reads it from disk.

   {:reloaded [ns …]} once every one was re-evaluated, or {:failed ns :why \"…\" :reloaded [ns …]}
   at the first that was not. Refused before any reload: a name outside `nido.ui.` among them, and
   a namespace in the sweep whose defonce and defmulti forms its text cannot show (`once-forms`) —
   the caller then restarts the process, which is always correct."
  [names]
  (locking reload-lock
    (if-let [bad (first (remove surface? names))]
      {:failed bad :why "not a Surface namespace — only nido.ui.* reloads" :reloaded []}
      (let [loaded (loaded-surface)
            text   (memoize source-of)
            texts  (into {} (keep (fn [n] (when-let [t (text n)] [n t]))) loaded)
            graph  (memoize (fn [n] (if-let [t (text n)] (set (filter surface? (requires t))) #{})))
            plan   (sweep (map symbol names) loaded graph)
            onces  (into {} (for [n plan :let [t (get texts n)] :when t] [n (once-forms n t)]))]
        (if-let [n (some #(when (nil? (get texts %)) %) plan)]
          {:failed n :why "its source is not on the classpath" :reloaded []}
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
