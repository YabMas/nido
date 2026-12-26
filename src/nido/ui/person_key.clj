(ns nido.ui.person-key
  "What a page is handed, which is all that says what it reaches. There are two kinds of page.

   The dashboard's OWN pages are nido's code. They are of the dashboard's origin and hold the key the
   person was handed (`nido ui:open`): they read nido, and act on it with the key. The key is kept in
   the page's local storage, which a browser gives to one origin alone — scheme, host name and port —
   and sent as the x-nido-key header of every request of the page's own to that origin that is not a
   read. No cookie carries it: a browser sends a cookie to every port of its host name, so whatever
   else is published on localhost would be handed it.

   A GUEST is a page of a project's or a session's code, which the dashboard only shows: fukan's
   explorer, a session's app, the catalog's preview. It is handed one address (`guest-address`) and
   reaches the one app that address stands for (`guest-asked`, `guest?`), never nido. What shares the
   dashboard's origin could read the key, so a guest is answered `as-guest`: the browser holds it as a
   page of no origin.

   A page handed neither, another site's, reaches nothing. A guest page asks as one would, and its
   address is all that tells the two apart: it can hand that address on, and whoever has it reaches
   that one app until the dashboard's key changes.

   HIDES the storage's name, the script, the headers, and how a guest's address is made and read."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.platform.runtime :as runtime]))

(def ^:private script-text
  "Keep a key the address bar brings to /_enter, and send the one kept with each request this page
   makes of its own origin that is not a read. Before Datastar's own script, which takes
   window.fetch as it finds it at each request."
  "(function(){
  var name = 'nido-dashboard-key', send = window.fetch;
  function held(){ try { return localStorage.getItem(name); } catch (e) { return null; } }
  window.fetch = function(input, init){
    var asked = input instanceof Request ? input : null;
    var method = String((init && init.method) || (asked && asked.method) || 'GET').toUpperCase();
    var to = new URL(asked ? asked.url : String(input), location.href), key = held();
    if (key && method !== 'GET' && method !== 'HEAD' && to.origin === location.origin) {
      init = Object.assign({}, init);
      var hs = new Headers(init.headers || (asked ? asked.headers : undefined));
      hs.set('x-nido-key', key);
      init.headers = hs;
    }
    return send.call(window, input, init);
  };
  if (location.pathname === '/_enter') {
    var k = new URLSearchParams(location.search).get('key');
    try { localStorage.setItem(name, k); location.replace('/'); }
    catch (e) { document.body.textContent = 'nido: this browser keeps no storage for this page, so it cannot hold the key.'; }
  }
})();")

(defn ^{:malli/schema [:=> [:cat] :any]}
  script
  "The script element a page of the dashboard sends the key with, as hiccup for its <head>, before
   any that makes requests."
  []
  [:script (h/raw script-text)])

(defn ^{:malli/schema [:=> [:cat] :string]}
  enter-page
  "The page /_enter answers the right key with: it keeps the key and goes to the board, replacing its
   own entry in the browser's history. The key is read of the address, and is not in the page."
  []
  (str "<!DOCTYPE html>\n"
       (h/html [:html {:lang "en"}
                [:head [:meta {:charset "utf-8"}] [:title "nido"]]
                [:body [:p "Handing this browser the dashboard's key…"] (script)]])))

(def ^:private guest-sandbox "sandbox allow-scripts allow-forms allow-popups")

(def ^:private guest-headers
  {"Content-Security-Policy" guest-sandbox
   ;; to its own origin, now none, a guest's requests are another origin's: `null`
   "Access-Control-Allow-Origin" "null"
   ;; what it loads or links to elsewhere is not told its address (`guest-address`)
   "Referrer-Policy" "no-referrer"
   "Vary" "Origin"})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]}
  as-guest
  "Response `resp`, a guest's app's or what stands in for it, held by the browser as a page of no
   origin: it reads none of the dashboard's storage, and may still run its scripts and read what it is
   served beside. nil for nil. Pure."
  [resp]
  (when resp (update resp :headers merge guest-headers)))

(defonce ^:private process-secret
  ;; what guest addresses are made from where no control volume holds a key: a page left open across
  ;; a restart of such a dashboard is loaded again
  (delay (str (random-uuid) (random-uuid))))

(defn- guest-token
  "What stands for the guest app at `prefix` in an address: made from the clutch's dashboard key, so a
   page left open outlives the dashboard that wrote it, and telling nothing of the key; of the one
   app, so a guest learns no other's."
  [prefix]
  (let [secret (or (runtime/ui-key) @process-secret)
        mac    (doto (javax.crypto.Mac/getInstance "HmacSHA256")
                 (.init (javax.crypto.spec.SecretKeySpec. (.getBytes (str secret) "UTF-8") "HmacSHA256")))]
    (subs (apply str (map #(format "%02x" %) (.doFinal mac (.getBytes (str "guest " prefix) "UTF-8")))) 0 40)))

(defn- guest-app
  "The prefix under which the dashboard passes `path` on to a guest's app: one project's explorer or
   session app, or the catalog's preview. nil for any other path, which is the dashboard's own."
  [path]
  (second (re-find #"^(/(?:structure/explorer|domain/explorer|presentation/app)/[^/?]+|/_catalog/preview)/" (str path))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  guest-address
  "The address an own page shows `path` at. Under a guest's app it is one written in own pages alone,
   which the guest's relative requests stay under; an own page's path is its own address. The guest
   knows it, and so does a program that can ask the dashboard for the page it is written in, a
   session's or a Job's container among them."
  [path]
  (if-let [prefix (guest-app path)] (str "/_guest/" (guest-token prefix) path) path))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  guest-asked
  "Request `req` as the one its guest address stands for, marked a guest's (`guest?`); as it is where
   its address is none this dashboard gave."
  [{:keys [uri] :as req}]
  (let [[_ token path] (re-matches #"/_guest/([0-9a-f]{40})(/.*)" (str uri))
        prefix         (guest-app path)]
    (if (and prefix
             (java.security.MessageDigest/isEqual (.getBytes ^String token "UTF-8")
                                                  (.getBytes ^String (guest-token prefix) "UTF-8")))
      (assoc req :uri path ::guest? true)
      (dissoc req ::guest?))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  guest?
  "Whether request `req` came under a guest's address (`guest-asked`). Pure."
  [req]
  (boolean (::guest? req)))

(defn- guest-policy
  "The policy of what the guest's app that request `req` asked answers: a page of no origin, which asks,
   posts and frames under its own address alone. Written out, since `'self'` is nothing to a page of no
   origin. A browser holds it to this; each server a page could ask refuses it as well
   (`nido.ui.server/foreign-refusal`, `nido.ui.session-route`)."
  [{:keys [uri headers] :as req}]
  (let [host (re-matches #"[A-Za-z0-9._\[\]:-]+" (str (get headers "host")))
        ;; none of what ends a source or a directive of the policy
        app  (some->> (guest-app uri) (re-matches #"[A-Za-z0-9._~%/-]+") (#(str % "/")))
        own  (if (and host app) (str "http://" host (if (guest? req) (guest-address app) app)) "'none'")]
    (str guest-sandbox "; connect-src " own "; form-action " own "; frame-src " own)))

(def ^:private whole-limit
  "The most bytes of a guest's app's answer the dashboard holds."
  (* 32 1024 1024))

(def ^:private whole-ms
  "How long a guest's app has to deliver the body of an answer."
  30000)

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  whole
  "The bytes stream `in` delivers, the body a guest's app answered with, read whole; closed after. Throws,
   saying why, where they are more than `whole-limit` or take longer than `whole-ms` (`withheld?`)."
  [^java.io.InputStream in]
  (let [body (promise)
        no   (fn [why] (throw (ex-info (str "It answered " why ", which the dashboard does not pass on.") {::withheld true})))]
    (Thread/startVirtualThread
     #(deliver body (try (.readNBytes in (inc whole-limit)) (catch Throwable e e))))
    (try
      (let [b (deref body whole-ms ::late)]
        (cond (= ::late b)                (no (str "for more than " (quot whole-ms 1000) " seconds"))
              (instance? Throwable b)     (throw b)
              (< whole-limit (alength ^bytes b)) (no (str "more than " (quot whole-limit (* 1024 1024)) " MB"))
              :else                       b))
      (finally (try (.close in) (catch Exception _ nil))))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  withheld?
  "Whether `e` is what `whole` throws of an answer it does not hold. Pure."
  [e]
  (boolean (::withheld (ex-data e))))

(defn- without-dots
  "Absolute `path` with its . and .. segments resolved as a browser resolves them, never above the root;
   every other segment is kept, an empty one among them, since those are the app's to read."
  [path]
  (let [segs (rest (str/split path #"/" -1))
        kept (reduce (fn [kept s] (case s "." kept ".." (if (seq kept) (pop kept) kept) (conj kept s))) [] segs)]
    (str "/" (str/join "/" (cond-> kept (#{"." ".."} (last segs)) (conj ""))))))

(defn- place-in-app
  "Where in the app that was asked at the URL `asked` its redirect to `location` leads, as the app's own
   path, query and fragment, read as a browser reads it; nil where it leads out of the app, or nowhere
   that can be read. Dots are resolved here, encoded ones too, since a browser resolves both and would
   climb out of the guest's address; the rest of the path stays as the app wrote it."
  [asked location]
  (try
    (let [[_ path query fragment] (re-matches #"(?s)([^?#]*)(\?[^#]*)?(#.*)?" (str/trim (str location)))
          at    (java.net.URI. asked)
          here  (.getRawPath at)
          there (when (seq path)
                  (java.net.URI. (-> path (str/replace #"(?i)%2e" ".") (str/replace " " "%20") (str/replace "|" "%7C"))))
          to    (some-> there .getRawPath)
          same? (fn [a b] (= (str/lower-case a) (str/lower-case b)))]
      (cond
        ;; the page that was asked, at another query or the same
        (nil? there) (str here (or query (some->> (.getRawQuery at) (str "?"))) fragment)
        ;; one that names a host, or tries to
        (or (.getScheme there) (str/starts-with? path "//"))
        (when (and (same? (.getScheme at) (or (.getScheme there) (.getScheme at)))
                   (same? (.getRawAuthority at) (.getRawAuthority there)))
          (str (without-dots (if (seq to) to "/")) query fragment))
        (str/starts-with? path "/") (str (without-dots to) query fragment)
        :else (str (without-dots (str (subs here 0 (inc (str/last-index-of here "/"))) to)) query fragment)))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] [:maybe :map]]}
  passed-on
  "What a guest's app answered to request `req`, as a guest's (`as-guest`), which asks and posts under its
   own address alone (`guest-policy`). A redirect is never followed
   for it, which would be the dashboard asking in the guest's stead: one that stays in the app that was
   asked, at the URL `:asked`, is written under the address `req` came under, and any other is a 502
   saying so. nil for nil. Pure but for the key a guest's address is made from."
  [{:keys [uri] :as req} {:keys [status headers asked] :as resp}]
  (when resp
    (let [location (or (get headers "location") (get headers "Location"))
          place    (when (and asked location) (place-in-app asked location))
          mounted  (str (guest-app uri) place)]
      (cond-> (as-guest
       (cond
         (not (and asked (#{301 302 303 307 308} status))) (dissoc resp :asked)
         place {:status status :headers {"Location" (if (guest? req) (guest-address mounted) mounted)} :body ""}
         :else {:status 502 :headers {"Content-Type" "text/plain; charset=utf-8"}
                :body "nido: this page's app sent it on to an address outside the app, which the dashboard does not follow.\n"}))
        true (assoc-in [:headers "Content-Security-Policy"] (guest-policy req))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  preflight
  "The answer to request `req` where it is the question a browser asks before a guest's POST
   (OPTIONS), or nil for any other. Pure."
  [{:keys [request-method] :as req}]
  (when (and (= :options request-method) (guest? req))
    (as-guest {:status 204 :headers {"Access-Control-Allow-Methods" "GET, POST"
                                     "Access-Control-Allow-Headers" "content-type, datastar-request"}})))
