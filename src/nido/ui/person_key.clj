(ns nido.ui.person-key
  "The browser's half of the clutch's dashboard key: how a page of the dashboard holds the key the
   person was handed (`nido ui:open`) and sends it with what acts.

   The key is kept in the page's local storage, which a browser gives to one origin alone — scheme,
   host name and port — and sent as the x-nido-key header of every request of the page's own to that
   origin that is not a read. No cookie carries it: a browser sends a cookie to every port of its
   host name, so whatever else is published on localhost would be handed it.

   What shares the dashboard's origin could read that storage, so a page some session's code wrote, or
   fukan's explorer, is never given the origin: the dashboard forwards it with `framed`, which has the browser hold it as
   an origin of its own, and `framed-post?` names the requests such a page may still make, which act
   on nothing of the dashboard's.

   A page of no origin asks for everything — its scripts, its data, itself again — as another site's
   page would, and the dashboard refuses those. So a page of the dashboard frames one at
   `frame-address`, which another site cannot guess and which reaches that one page's own prefix
   alone, and `of-a-frame?` tells what is asked under it. The framed page knows its own address and
   may hand it on: whoever has it reaches that one explorer, app or scene page until the dashboard's key changes.

   HIDES the storage's name, the script, the headers, and how a frame's address is made and read."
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

(def ^:private framed-headers
  {"Content-Security-Policy" "sandbox allow-scripts allow-forms allow-popups"
   ;; to its own origin, now none, a framed page's requests are another origin's: `null`
   "Access-Control-Allow-Origin" "null"
   ;; what it loads or links to elsewhere is not told the address it is framed at (`frame-address`)
   "Referrer-Policy" "no-referrer"
   "Vary" "Origin"})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]}
  framed
  "Response `resp`, which a session's code or fukan's explorer wrote and the dashboard forwards, held
   by the browser as a page of no origin: it reads none of the dashboard's storage and acts with no key, and may still run
   its scripts and read what it is served beside. nil for nil. Pure."
  [resp]
  (when resp (update resp :headers merge framed-headers)))

(defonce ^:private process-secret
  ;; what frame addresses are made from where no control volume holds a key: a page left open across
  ;; a restart of such a dashboard is loaded again
  (delay (str (random-uuid) (random-uuid))))

(defn- frame-token
  "What stands for the framed `prefix` in an address: made from the clutch's dashboard key, so a page
   left open outlives the dashboard that wrote it, and telling nothing of the key; of the one prefix,
   so a framed page learns no other's."
  [prefix]
  (let [secret (or (runtime/ui-key) @process-secret)
        mac    (doto (javax.crypto.Mac/getInstance "HmacSHA256")
                 (.init (javax.crypto.spec.SecretKeySpec. (.getBytes (str secret) "UTF-8") "HmacSHA256")))]
    (subs (apply str (map #(format "%02x" %) (.doFinal mac (.getBytes (str "frame " prefix) "UTF-8")))) 0 40)))

(defn- frame-prefix
  "The part of `path` that names the one page framed there: the explorer or one project's app it is
   forwarded to, or the catalog's scene page with what its controls post to. nil where it names none."
  [path]
  (or (second (re-find #"^(/(?:structure/explorer|domain/explorer|presentation/app)/[^/?]+)/" (str path)))
      (when (re-find #"^/_catalog(/nowhere(/|$)|\?|$)" (str path)) "/_catalog")))

(defn- scene-request?
  "Whether request `req` is one the catalog's scene page makes: the page itself, or a post of its
   controls. The catalog around it, its chat and the chat's routes are none."
  [{:keys [request-method uri query-string]}]
  (boolean (if (#{:get :head} request-method)
             (and (= "/_catalog" uri) (some #{"embed=1"} (str/split (str query-string) #"&")))
             (and (#{:post :options} request-method) (re-find #"^/_catalog/nowhere(/|$)" (str uri))))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  frame-address
  "The address a page of the dashboard frames `path` at: for an explorer's, a session app's or the
   catalog's scene page, one written in the dashboard's own pages alone, under which the framed page's
   relative requests stay; any other path itself. The page framed there knows it, and so does a
   program that can ask the dashboard for the page it is written in, a session's or a Job's container
   among them."
  [path]
  (if-let [prefix (frame-prefix path)] (str "/_framed/" (frame-token prefix) path) path))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  unframed
  "Request `req` as one for the address its frame's stands for (`frame-address`), marked so; as it is
   where its address is no frame's, or not one this dashboard gave."
  [{:keys [uri] :as req}]
  (let [[_ token path] (re-matches #"/_framed/([0-9a-f]{40})(/.*)" (str uri))
        prefix         (frame-prefix path)]
    (if (and prefix
             (java.security.MessageDigest/isEqual (.getBytes ^String token "UTF-8")
                                                  (.getBytes ^String (frame-token prefix) "UTF-8"))
             (or (not= "/_catalog" prefix) (scene-request? (assoc req :uri path))))
      (assoc req :uri path ::framed? true)
      (dissoc req ::framed?))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  of-a-frame?
  "Whether request `req` (`unframed`) may be answered to a page of no origin: it came under a frame's
   address, or it reads Datastar's script, the release's own file, which every scene page loads by its
   plain address and any site can load. Pure."
  [{:keys [request-method uri] :as req}]
  (boolean (or (::framed? req)
               (and (#{:get :head} request-method) (= "/_wire/datastar.js" uri)))))

(defn- framed-path? [uri]
  (boolean (re-find #"^/(presentation/app|_catalog/nowhere)(/|$)" (str uri))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  framed-post?
  "Whether request `req` is a POST a framed page makes, which needs no key: to a session's app, forwarded
   under /presentation/app/ — which answers anyone who reaches it, under a host name of its own too — or
   of a catalog scene, to /_catalog/nowhere, which acts on nothing of the dashboard's. While the
   catalog's design chat has started that chat's preview answers it, which runs the change's own
   code. Another site's page is refused both before this is asked (`of-a-frame?`). Pure."
  [{:keys [request-method uri]}]
  (and (= :post request-method) (framed-path? uri)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  preflight
  "The answer to request `req` where it is the question a browser asks before a framed page's POST
   (OPTIONS), or nil for any other. Pure."
  [{:keys [request-method uri]}]
  (when (and (= :options request-method) (framed-path? uri))
    (framed {:status 204 :headers {"Access-Control-Allow-Methods" "GET, POST"
                                   "Access-Control-Allow-Headers" "content-type, datastar-request"}})))
