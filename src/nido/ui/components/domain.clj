(ns nido.ui.components.domain
  "A project's Lexicon vocabulary as fukan reads it from the code: one function, `readings`, over
   the value fukan's `domain` verb prints.

   HIDES how a vocabulary is laid out. Each vocabulary is a section: its name, what it draws on,
   how much of it the code speaks as a meter, and a table of its shapes — entities first, then
   value shapes — each with what it refers to, what holds it, how much of it is spoken and the
   words nobody speaks; a shape opens onto its attributes, each with its kind, what it refers to,
   how many signatures take it, give it and views select it, and whether it is spoken, directly or
   through the attribute that embeds it. Then, across vocabularies and only where the code says
   anything: where the words are written (the context map), how far they travel (the footprint),
   which namespaces speak which vocabulary, the translators between them, and the unread claims.

   Every figure is fukan's, as printed; nothing here judges a reading or reads anything else."
  (:require [clojure.string :as str]
            [nido.ui.components.control :as c]))

(defn- plural [n word] (str n " " word (when-not (= 1 n) "s")))

(defn- spoken-words
  "A coverage row's spoken figures as words: `14 of 21 attributes spoken · 2 through embedding`."
  [{:keys [spoken total through]}]
  (str spoken " of " (plural total "attribute") " spoken"
       (when (and through (pos? through)) (str " · " through " through embedding"))))

(defn- spoken-mark
  "Whether one attribute is spoken, in words: by name, through what embeds it, or not at all."
  [{:keys [spoken? through]}]
  (cond (and spoken? (seq through)) [:span.domain-through (str "through " (str/join ", " through))]
        spoken?                     [:span.domain-spoken "spoken"]
        :else                       [:span.domain-unspoken "unspoken"]))

(defn- attribute-row [[attr {:keys [kind refers-to takes gives views] :as row}]]
  [:tr
   [:td.mono attr]
   [:td kind]
   [:td (or refers-to "")]
   [:td.domain-num (str takes " · " gives " · " views)]
   [:td (spoken-mark row)]])

(defn- shape-row
  "One shape: its name opening onto its attributes, its sort, what it refers to and what holds it,
   its spoken figures and its unspoken words."
  [parts [shape {shape-sort :sort :keys [attributes] :as cov}]]
  (let [refs     (->> (vals attributes) (keep :refers-to) distinct sort)
        holders  (sort (keep (fn [[container member]] (when (= member shape) container)) parts))
        unspoken (sort (keep (fn [[a r]] (when-not (:spoken? r) a)) attributes))]
    [:tr
     [:td
      [:details.domain-shape
       [:summary [:span.mono shape]]
       [:table.domain-attrs
        [:thead [:tr [:th "attribute"] [:th "kind"] [:th "refers to"]
                 [:th.domain-num {:title "signatures that take it · that give it · views that select it"}
                  "take · give · view"]
                 [:th "spoken"]]]
        [:tbody (map attribute-row (sort-by key attributes))]]]]
     [:td (if (= :value shape-sort) "value" "entity")]
     [:td (if (seq refs) (str/join ", " refs) [:span.meta "—"])
      (when (seq holders) [:div.meta (str "held by " (str/join ", " holders))])]
     [:td (c/meter {:value (if (pos? (:total cov)) (/ (:spoken cov) (:total cov)) 1)
                    :class "domain-meter" :aria-label (str shape " spoken")})
      [:div.meta (str (:spoken cov) "/" (:total cov)
                      (when (pos? (or (:through cov) 0)) (str " · " (:through cov) " embedded")))]]
     [:td (cond (empty? unspoken)          [:span.meta "none"]
                (zero? (:spoken cov 0))   [:span.domain-unspoken "all of it"]
                :else                     [:span.mono.domain-unspoken (str/join " " unspoken)])]]))

(defn- vocabulary-section
  [{:keys [domain-map]} [vname {:keys [draws-on]}] cov]
  (let [shapes (sort-by (fn [[n {:keys [sort]}]] [(if (= :value sort) 1 0) n]) (:shapes cov))]
    [:section.domain-vocab
     [:h2.domain-vocab-h vname
      (when (seq draws-on) [:span.meta (str " draws on " (str/join ", " draws-on))])]
     [:div.domain-cover
      (c/meter {:value (if (pos? (:total cov 0)) (/ (:spoken cov) (:total cov)) 1)
                :class "domain-meter" :aria-label (str vname " spoken")})
      [:span.meta (str (plural (count shapes) "shape") " · " (spoken-words cov))]]
     (when (zero? (:spoken cov 0))
       [:p.meta "No signature or view in the code speaks a word of it yet."])
     [:table.domain-shapes
      [:thead [:tr [:th "shape"] [:th "sort"] [:th "refers to"] [:th "spoken"] [:th "unspoken words"]]]
      [:tbody (map #(shape-row (:parts domain-map) %) shapes)]]]))

(defn- pairs-section
  "A reading of `[namespace thing]` pairs as a table of each namespace and what it names, under
   `heading` and `note` — nothing when the code says nothing."
  [heading note pairs]
  (when (seq pairs)
    [:section.domain-reading
     [:h3.domain-reading-h heading]
     [:p.meta note]
     [:table.domain-pairs
      [:tbody (for [[ns-name xs] (sort-by key (group-by first pairs))]
                [:tr [:td.mono ns-name] [:td (str/join ", " (sort (map second xs)))]])]]]))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  readings
  "A project's vocabulary as fukan reads it from the code — `r` is what fukan's `domain` verb
   printed: each vocabulary with its shapes, their attributes and how much of each the code speaks,
   then where the words are written and how far they travel, which namespaces speak which
   vocabulary, the translators between them and the unread claims, each only where there is
   something to show."
  [{:keys [vocabularies coverage context-map footprint languages translators unread-claims] :as r}]
  (list
   (for [v (sort-by key vocabularies)]
     (vocabulary-section r v (get coverage (key v))))
   (pairs-section "Where the words are written"
                  "The namespaces declaring views, and the entities those views read."
                  context-map)
   (pairs-section "How far they travel"
                  "The namespaces holding a function that reaches each entity — through a view, itself or what it calls."
                  footprint)
   (pairs-section "Who speaks which vocabulary"
                  "The namespaces whose signatures speak each vocabulary. One speaking two is where domains meet."
                  languages)
   (pairs-section "Translators"
                  "The functions whose signature speaks more than one vocabulary."
                  (for [{:keys [ns fn vocabularies]} translators]
                    [(str ns "/" fn) (str/join " + " (sort vocabularies))]))
   (pairs-section "Unread claims"
                  "Functions whose signature gives an attribute of an entity nothing they read or take says how they know."
                  (for [[ns-name f entity] unread-claims] [(str ns-name "/" f) entity]))))
