(ns nido.libraries.ui.wire
  "The Datastar wire: the runtime a page loads, and the server-sent events a stream sends it.

   HIDES which bundle — which pinned version, kept in this library with its hash and its licence,
   so no page loads a script of another origin — and how an event is spelled. Named
   once because a block's data- attributes are written against one version's semantics: two
   chromes naming two bundles would be two runtimes, and a tag that floats would change how every
   block behaves without any of them changing."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(def bundle-path
  "The path of the origin a page's `script` is loaded from, which its server answers with `bundle`."
  "/_wire/datastar.js")

(def ^:private bundle-text
  (delay (slurp (io/resource "nido/libraries/ui/vendor/datastar.js"))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  bundle
  "The response to a request of `bundle-path`: Datastar's script. Readable by any origin it is answered
   to: a page in a sandboxed frame has none of its own, and a browser asks a module's leave of whoever
   serves it. Whom it is answered to is the server's to say."
  []
  {:status 200
   :headers {"Content-Type" "text/javascript; charset=utf-8" "Cache-Control" "no-cache"
             "Access-Control-Allow-Origin" "*"}
   :body @bundle-text})

(defn- script-hash [text]
  (str "'sha256-"
       (.encodeToString (java.util.Base64/getEncoder)
                        (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))
       "'"))

(defn ^{:malli/schema [:=> [:cat [:sequential :any]] :string]}
  script-policy
  "The Content-Security-Policy of a page whose inline scripts are `scripts`, script elements as
   hiccup: it runs those, by their hashes, and what its own origin serves, and nothing else.
   'unsafe-eval' is Datastar's, which compiles the expressions of the data- attributes as it reads
   them. Pure."
  [scripts]
  (str/join " " (concat ["script-src 'self' 'unsafe-eval'"]
                        (map #(script-hash (str (last %))) scripts))))

(def inert-headers
  "What an answer that is no page carries: a browser that opens it by itself runs nothing of it, loads
   nothing for it, gives it no origin, and takes it for the type it is said to be."
  {"Content-Security-Policy" "sandbox; default-src 'none'"
   "X-Content-Type-Options"  "nosniff"})

(defn ^{:malli/schema [:=> [:cat [:? :string]] :any]}
  script
  "The script element a page loads Datastar with, as hiccup for its <head>: from the root of its
   origin, or from under `base`, \"\" being beside the page itself, for one that may be served under a
   prefix."
  ([] (script "/"))
  ([base] [:script {:type "module" :src (str base (subs bundle-path 1))}]))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] :string]}
  patch-elements-event
  "One event patching `html` into the page. `opts` may carry `:selector` and `:mode` — \"outer\",
   the runtime's default, morphs the elements with the same ids; \"append\" adds them as the last
   children of `:selector`. Multi-line markup becomes one data line per line, as the protocol
   requires."
  ([html] (patch-elements-event html {}))
  ([html {:keys [selector mode]}]
   (str "event: datastar-patch-elements\n"
        (when mode (str "data: mode " mode "\n"))
        (when selector (str "data: selector " selector "\n"))
        (apply str (map #(str "data: elements " % "\n") (str/split-lines html)))
        "\n")))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] :string]}
  patch-signals-event
  "One event merging `json` — an object of signal names to values, as JSON text — into page
   state. `opts` may carry `:only-if-missing?`, which sets only the signals the page lacks."
  ([json] (patch-signals-event json {}))
  ([json {:keys [only-if-missing?]}]
   (str "event: datastar-patch-signals\n"
        (when only-if-missing? "data: onlyIfMissing true\n")
        "data: signals " json "\n\n")))
