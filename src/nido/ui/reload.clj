(ns nido.ui.reload
  "Reload Surface namespaces inside the running dashboard, from the checkout it loaded them from.

   A landing that changed only the Surface band names the namespaces it changed, and this
   re-evaluates them in place, so the dashboard serves the landed code without a restart that
   would drop every connection and chat stream it holds.

   HIDES four decisions. Which namespaces are swept in: every loaded Surface namespace that
   transitively requires a named one, because a Surface namespace may hold a value computed from
   another's definitions (the registry's assembled stylesheet is the case); a named namespace the
   dashboard never loaded is left out, since it holds no copy of it. The order: each after the
   namespaces it requires, read from the ns forms on disk, one reload at a time. Which vars are
   unmapped first: a top-level defonce the landing added, changed or removed, because re-evaluating
   one keeps the old value; every other defonce keeps its value, which is what keeps the chat
   registries alive across a reload. And the shape a Surface source keeps (`shape-doubt`) so that
   what loading it defines can be read off its text: one leading ns form, then plain definitions.

   The reload trusts that shape for what loading defines. It does not look at what a definition's
   body or initializer calls, so what such a call does at load time is outside what it promises.
   Only names cross into it, never code, and it requires with :reload nothing outside Surface. A
   reload that throws stops there and says which namespace and why: babashka has already dropped
   that namespace, state and all, so nothing is put back — the caller restarts the process."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as e]
            [nido.design.footprint :as footprint]))

(defn- checkout
  "The checkout the dashboard loaded this namespace from: the directory holding the src/ its
   source sits under, so canvas/ is read beside the code that runs. nil when it is not a file."
  []
  (some-> (io/resource "nido/ui/reload.clj") io/file .getParentFile .getParentFile .getParentFile
          .getParentFile str))

(defn- surface-prefixes
  "The Surface band's prefixes, as the declaration in canvas/ beside the running code gives them
   (`footprint/surface-prefixes`), or nil when they cannot be read."
  []
  (try (some-> (checkout) footprint/surface-prefixes)
       (catch Exception _ nil)))

(defn- surface? [prefixes ns-sym] (boolean (some #(str/starts-with? (str ns-sym) %) prefixes)))

(defn- source-of
  "The source text the classpath holds for `ns-sym` now, or nil: the first file it resolves to, by
   the source extensions the footprint classifies."
  [ns-sym]
  (let [base (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))]
    (some-> (some #(io/resource (str base "." %)) footprint/source-exts) slurp)))

(def ^:private parse-opts
  {:all true :read-cond :preserve
   :auto-resolve (fn [a] (if (= :current a) 'user a))})

(defn- forms [text] (e/parse-string-all text parse-opts))

(def ^:private definers
  "The names of the heads a Surface source's forms after its ns form may have, written bare —
   clojure.core's, since its ns form can neither exclude nor refer over them. Names, not symbols,
   so this source holds no symbol named defonce outside a definition's head."
  #{"def" "defn" "defn-" "declare" "defonce"})

(defn- definer
  "The name of the definer the bare symbol `x` is, or nil."
  [x]
  (when (and (symbol? x) (nil? (namespace x))) (definers (name x))))

(defn- once-name? [x] (and (symbol? x) (contains? #{"defonce" "defmulti"} (name x))))

(defn- mentions-once?
  "Whether `f` holds a symbol named defonce or defmulti, under any qualifier, anywhere."
  [f]
  (boolean (some once-name? (tree-seq coll? seq [f]))))

(defn- libspec-doubt
  "Why the :require libspec `spec` breaks the shape, or nil: it must name a namespace, alone or
   with :as."
  [spec]
  (when-not (or (symbol? spec)
                (and (vector? spec) (symbol? (first spec))
                     (or (= 1 (count spec))
                         (and (= 3 (count spec)) (= :as (second spec)) (symbol? (nth spec 2))))))
    (str "its ns form requires " (pr-str spec) ", which is not a namespace alone or with :as")))

(defn- ns-doubt
  "Why the ns form `f` of a source that should declare `n` breaks the shape, or nil."
  [n f]
  (let [[_ nm & more] f
        clauses (drop-while #(or (string? %) (map? %)) more)]
    (cond
      (not= n nm)
      (str "it declares namespace " nm ", which is not " n)
      (mentions-once? f)
      "its ns form names defonce or defmulti"
      :else
      (some (fn [c]
              (cond
                (not (seq? c)) (str "its ns form holds " (pr-str c) ", which is not a clause")
                (= :import (first c)) nil
                (= :require (first c)) (some libspec-doubt (rest c))
                :else (str "its ns form holds a " (pr-str (first c))
                           " clause; only :require and :import are allowed")))
            clauses))))

(defn- definition-doubt
  "Why the top-level form `f`, after the ns form, breaks the shape, or nil."
  [f]
  (let [h (when (seq? f) (definer (first f)))]
    (cond
      (nil? h)
      (str "it holds a top-level " (if (seq? f) (str "(" (pr-str (first f)) " …)") (pr-str f))
           ", where only " (str/join ", " (sort definers)) " forms are allowed")
      (= "declare" h)
      (when-let [s (first (remove #(and (symbol? %) (not (definers (name %))) (not (once-name? %))) (rest f)))]
        (str "its declare names " (pr-str s) ", which is not a symbol free of the definer names"))
      (not (symbol? (second f)))
      (str "its " h " names " (pr-str (second f)) ", which is not a symbol")
      (definers (name (second f)))
      (str "it defines " (second f) ", the name of a definer")
      (mentions-once? (if (= "defonce" h) (nnext f) (rest f)))
      (str "its " h " " (second f) " holds a defonce or defmulti inside it"))))

(defn ^{:malli/schema [:=> [:cat :symbol :string] [:maybe :string]]}
  shape-doubt
  "Why `text`, the source of Surface namespace `n`, breaks the shape a reload relies on, or nil.

   The shape: no reader conditional anywhere; exactly one ns form, its first top-level form, as
   every runtime reads it (`footprint/declared-ns`), naming `n`, whose only clauses are :require —
   each libspec a namespace alone or with :as — and :import; after it only top-level def, defn,
   defn-, declare and defonce forms headed by that bare symbol, each naming a symbol that is none of
   those five, and no symbol named defonce or defmulti anywhere but at the head of such a defonce.
   It says nothing about what a definition calls. The one predicate the suite runs over every
   Surface source and the reload over every namespace it evaluates."
  [n text]
  (try
    (let [fs (forms text)]
      (if (some reader-conditional? (tree-seq coll? seq fs))
        "it holds a reader conditional, so its runtimes may read it differently"
        (let [[lead & more] fs
              declared (footprint/declared-ns text)]
          (cond
            (not (and (seq? lead) (= 'ns (first lead))))
            "its first top-level form is not an ns form"
            (not= [lead] (vec (distinct declared)))
            "its runtimes read its ns form differently, or it declares a namespace more than once"
            :else (or (ns-doubt n lead) (some definition-doubt more))))))
    (catch Exception ex
      (str "it cannot be read: " (ex-message ex)))))

(defn- requires
  "The namespaces the ns form of `text` requires. Called only on a source that keeps the shape."
  [text]
  (let [[_ _ & more] (first (forms text))]
    (set (for [c more
               :when (and (seq? c) (= :require (first c)))
               spec (rest c)]
           (if (symbol? spec) spec (first spec))))))

(defn- source-span
  "The text of `text` the parsed form `f` was read from, by its location metadata."
  [text f]
  (let [{:keys [row col end-row end-col]} (meta f)
        start (loop [i 0 r 1] (if (< r row) (recur (inc (str/index-of text "\n" i)) (inc r)) i))
        end   (loop [i start r row] (if (< r end-row) (recur (inc (str/index-of text "\n" i)) (inc r)) i))]
    (subs text (+ start (dec col)) (+ end (dec end-col)))))

(defn- once-forms
  "{var-symbol [text …]} for the top-level defonce forms of `text`, a source that keeps the shape,
   in source order. Compared as text, not as the value read from it, since a read creates a fresh
   regex or gensym each time and those compare unequal."
  [text]
  (reduce (fn [acc f]
            (if (and (seq? f) (= "defonce" (definer (first f))))
              (update acc (second f) (fnil conj []) (source-span text f))
              acc))
          {}
          (rest (forms text))))

(defonce ^:private loaded-forms
  ;; ns -> the defonce forms its loaded code was evaluated from: every Surface namespace loaded
  ;; when `remember-loaded!` ran whose source kept the shape, and each one a reload loaded for the
  ;; first time. A namespace absent here — its source missing or out of shape, or dropped by a
  ;; reload of it that failed — has defonces the reload cannot tell changed or not, so a reload
  ;; that would re-evaluate it is refused.
  (atom {}))

(defonce ^:private reload-lock (Object.))

(defn- loaded-lib?
  "Whether the loader holds `n` as loaded — so a plain require of it evaluates nothing. A namespace
   existing is not that: one made by create-ns, in-ns or an :as-alias was never loaded from source."
  [n]
  (contains? (loaded-libs) n))

(defn- test-source?
  "Whether the source the classpath holds for `ns-sym` lies under the checkout's test trees — a
   test namespace, which is not a Surface source whatever its name, and which the dashboard never
   loads."
  [ns-sym]
  (let [root (checkout)
        base (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))
        url  (some #(io/resource (str base "." %)) footprint/source-exts)
        path (when (and root url (= "file" (.getProtocol url))) (str (.getCanonicalFile (io/file url))))]
    (boolean (and path (some #(str/starts-with? path (str (.getCanonicalFile (io/file root %)) "/"))
                             ["test" "test-jvm"])))))

(defn- loaded-surface
  "Every Surface source namespace the loader loaded and that exists now — test namespaces aside."
  [prefixes]
  (set (filter #(and (surface? prefixes %) (find-ns %) (not (test-source? %))) (loaded-libs))))

(defn- remember!
  "Remember the defonce forms of each of `nses` whose source keeps the shape."
  [nses]
  (doseq [n nses
          :let [t (source-of n)]
          :when (and t (nil? (shape-doubt n t)))]
    (swap! loaded-forms assoc n (once-forms t))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  remember-loaded!
  "Remember the defonce forms of every loaded Surface namespace, as their source holds them now.
   Called once the dashboard has loaded its code, so a later reload can tell a form a landing
   changed from one it left alone."
  []
  (reset! loaded-forms {})
  (remember! (loaded-surface (surface-prefixes))))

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
  "`seeds` the dashboard has loaded, with every loaded Surface namespace that transitively requires
   one, in reload order. `graph` is the requires the sources on the classpath hold now, of every
   Surface namespace, loaded or not: a path through a namespace the landing introduced is a path
   too, so a dependent reached only through it is swept in, and each is reloaded after what it
   reaches."
  [seeds loaded graph]
  (let [reach  (memoize (fn [n] (closure graph n)))
        roots  (set (filter loaded seeds))
        closed (into roots (filter #(some roots (reach %))) loaded)]
    (order closed reach)))

(defn- first-loads
  "Every namespace re-evaluating `plan` will load for the first time — not loaded now
   (`loaded-lib?`), reached from a namespace of `plan` through the requires of the landed sources —
   in name order, or {:refused ns :why} for one the reload cannot load: a namespace outside
   Surface, one with no source, one out of shape."
  [prefixes plan text]
  (loop [todo (vec (mapcat #(requires (text %)) plan)) seen #{}]
    (if-let [[x & more] (seq todo)]
      (cond
        (or (seen x) (loaded-lib? x)) (recur (vec more) seen)
        (not (surface? prefixes x))
        {:refused x :why "the reload would load it for the first time, and it is outside Surface"}
        (nil? (text x))
        {:refused x :why "the reload would load it, and its source is not on the classpath"}
        (shape-doubt x (text x))
        {:refused x :why (str "the reload would load it, and " (shape-doubt x (text x)))}
        :else (recur (into (vec more) (requires (text x))) (conj seen x)))
      (vec (sort seen)))))

(defn- reload-one!
  "Unmap each defonce of `n` the landing added, changed or removed — its remembered loaded forms
   against `now` — then re-evaluate it, and remember what any Surface namespace it first loaded was
   evaluated from. nil, or why it failed."
  [prefixes n now]
  (let [was    (get @loaded-forms n)
        before (conj (loaded-surface prefixes) n)]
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
      (finally (remember! (remove before (loaded-surface prefixes)))))))

(defn- preflight
  "{:refused ns :why} for the first reason re-evaluating `plan` may not start, or nil. Every
   namespace in it already keeps the shape: `graph` refused the reload on any that does not."
  [prefixes plan text]
  (or (when (some #{'nido.ui.reload} plan)
        {:refused 'nido.ui.reload
         :why "the reload would re-evaluate itself, replacing the records and the steps it is running on"})
      (some #(when-not (contains? @loaded-forms %)
               {:refused % :why "what its loaded defonce forms were is not recorded, so which changed cannot be told"})
            plan)
      (let [fresh (first-loads prefixes plan text)] (when (map? fresh) fresh))))

(defn ^{:malli/schema [:=> [:cat [:sequential :symbol]] :map]}
  reload!
  "Reload the Surface namespaces `names` the dashboard has loaded and every loaded Surface
   namespace that transitively requires one of them, each after the ones it reaches, one reload at
   a time — the requires read from the sources the classpath holds now, through Surface namespaces
   not loaded yet too. A named namespace the dashboard never loaded is left out: it holds no copy of
   it, and whatever later requires it reads it from disk.

   One of three answers, of which only the first confirms the reload:
   {:reloaded [ns …]} once every one was re-evaluated;
   {:refused ns :why \"…\"} when it would not start, before anything was re-evaluated — a name
   outside Surface, the Surface prefixes unreadable, a Surface source the sweep reads that is
   missing or out of shape (`shape-doubt`), this namespace itself — whose defonces and functions
   the reload runs on while it re-evaluates the rest — a namespace it would re-evaluate whose loaded
   defonce forms are not recorded, or a first load outside Surface;
   {:failed ns :why \"…\" :reloaded [ns …]} at the first that threw — the caller then restarts the
   process, which is always correct."
  [names]
  (locking reload-lock
    (let [prefixes (surface-prefixes)]
      (cond
        (empty? prefixes)
        {:refused nil :why "the Surface band's prefixes cannot be read from the declaration in canvas/"}

        (some #(not (surface? prefixes %)) names)
        {:refused (first (remove #(surface? prefixes %) names))
         :why "not a Surface namespace — only Surface namespaces reload"}

        :else
        (let [loaded (loaded-surface prefixes)
              text   (memoize source-of)
              ;; a Surface source the sweep reads must keep the shape, or its requires — and so
              ;; which loaded namespaces depend on a changed one — cannot be read off it
              graph  (memoize
                      (fn [n]
                        (let [t (text n)
                              why (if t (shape-doubt n t) "its source is not on the classpath")]
                          (when why (throw (ex-info why {::refused n})))
                          (set (filter #(surface? prefixes %) (requires t))))))
              plan   (try (sweep (map symbol names) loaded graph)
                          (catch clojure.lang.ExceptionInfo ex
                            (if-let [n (::refused (ex-data ex))]
                              {:refused n :why (ex-message ex)}
                              (throw ex))))]
          (if (map? plan)
            plan
            (or (preflight prefixes plan text)
                (loop [[n & more] plan done []]
                  (if (nil? n)
                    {:reloaded done}
                    (if-let [why (reload-one! prefixes n (once-forms (text n)))]
                      {:failed n :why why :reloaded done}
                      (recur more (conj done n))))))))))))
