(ns nido.libraries.dock.frame
  "A docking frame for a server-rendered Clojure + Datastar page: dockview's client-side layout
   around panel contents the server renders and patches by id.

   HIDES dockview — which version, how it is loaded, and every call made to it — and how the
   browser keeps a page's arrangement, together with the attributes the markup and the script
   agree on.

   The layout is the browser's. The server draws a `<dock-frame>` holding each panel's content as
   a child carrying `panel`'s attributes; the script hands those elements to dockview, which lays
   them out, lets a person split, resize, tab, maximise and drag them, and keeps the arrangement
   in the browser's localStorage, one per page, restoring it on load and following another tab's
   change to it. The server keeps no layout and reads none.

   A panel's content element is the node the server patches by id, wherever the frame has put it:
   dockview moves it, never copies it, and every panel stays in the document, an inactive tab's
   included. Nothing of the frame's own markup is patched, so a patch never resets the
   arrangement. A panel is present or absent by its `data-dock-present` attribute, which the
   server's patch sets; an absent panel's place is hidden and comes back where it was.

   A host panel can hold one embed slot (`slot`): a place inside its content, outside every element
   the server patches, that embeds the panels it accepts and takes them back from a drag.

   Requires nothing outside clojure.java.io and clojure.string."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- json-str [s]
  (str "\"" (-> (str s) (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\""))

(defn- json
  "`v` — maps, sequentials, keywords, strings — as JSON text."
  [v]
  (cond
    (map? v)        (str "{" (str/join "," (for [[k x] v] (str (json-str (name k)) ":" (json x)))) "}")
    (sequential? v) (str "[" (str/join "," (map json v)) "]")
    (keyword? v)    (json-str (name v))
    :else           (json-str v)))

(defn ^{:malli/schema [:=> [:cat :keyword :string :boolean] :map]}
  panel
  "The attributes that make an element panel `kind` of the frame, titled `title`, and present
   while `present?`. The element is a child of the frame, or the content of a host's slot; it is
   the node the server patches, so a patch carrying these attributes is what shows or hides it."
  [kind title present?]
  {:data-dock-panel   (name kind)
   :data-dock-title   (str title)
   :data-dock-present (if present? "true" "false")})

(defn ^{:malli/schema [:=> [:cat :keyword [:sequential :keyword]] :any]}
  slot
  "Host panel `host`'s embed slot, embedding the panel kinds in `accepts`. It must sit inside the
   host's content and outside every element the server patches: the frame moves an embedded
   panel's element into it, and a patch of an element around it would take that element away."
  [host accepts]
  [:div {:data-dock-slot    (name host)
         :data-dock-accepts (str/join " " (map name accepts))
         :class             "dock-slot"}])

(def layer
  "The cascade layer the frame's stylesheets sit in. Unlayered, they would beat every rule a host
   writes in a layer of its own whatever its specificity; in this one they lose to the host's
   layers once the host declares this one first, so a host skins the frame from its own sheet.
   dockview's bundle injects its own stylesheet; the frame's script moves it into this layer."
  "dock")

(def page-signal
  "The path of the signal `frame` puts its page's name in, which `page-of` reads: a request that
   sends chosen signals only must choose this one too, or it seems to come from no frame."
  "dock.page")

(defn ^{:malli/schema [:=> [:cat [:map [:page :string] [:assets :string] [:default :map]] [:* :any]] :any]}
  frame
  "A frame for page `page` around `contents`, each an element carrying `panel`'s attributes, its
   assets loaded from under `assets` (a path a host serves `asset` at). `default` arranges the
   page until a person arranges it: `:groups`, a vector of panel-kind vectors laid out left to
   right, each one group of tabs; `:embeds`, host kind to the kinds embedded in its slot. A kind
   with content but no place in it is added as a tab of the first group."
  [{:keys [page default assets]} & contents]
  (list
   [:link {:rel "stylesheet" :href (str assets "/dock.css")}]
   [:script {:defer true :src (str assets "/dockview.js")}]
   [:script {:defer true :src (str assets "/dock.js")}]
   (into [:dock-frame {:data-dock-page    (name page)
                       :data-dock-layer   layer
                       :data-dock-default (json default)
                       "data-signals:dock" (str "{page: " (json-str (name page)) "}")}]
         contents)))

(def ^:private assets
  {"dockview.js"  ["nido/libraries/dock/vendor/dockview.min.js" "text/javascript"]
   "dock.js"      ["nido/libraries/dock/dock.js" "text/javascript"]
   "dock.css"     ["nido/libraries/dock/dock.css" "text/css"]})

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map [:content-type :string] [:body :string]]]]}
  asset
  "The asset named `asset-name` — the last segment of a path under the `:assets` a frame names —
   as `{:content-type t :body s}`, or nil for a name the frame does not load. A stylesheet comes
   wrapped in `layer`."
  [asset-name]
  (when-let [[path type] (get assets asset-name)]
    (when-let [r (io/resource path)]
      (let [body (slurp r)]
        {:content-type type
         :body         (if (= "text/css" type) (str "@layer " layer " {\n" body "\n}\n") body)}))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  page-of
  "The page whose frame a request came from, read off the request's Datastar `signals` with keyword
   keys; nil when no frame is on the page. Only which page a request came from is read: the frame
   carries nothing of the arrangement."
  [signals]
  (let [p (when (map? signals) (get-in signals [:dock :page]))]
    (when (and (string? p) (not (str/blank? p))) p)))
