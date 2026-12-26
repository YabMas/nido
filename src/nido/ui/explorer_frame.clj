(ns nido.ui.explorer-frame
  "What a page's frame is answered with where fukan's explorer draws in it: the explorer's own
   answer, forwarded, or a notice standing in for it. The Structure and Domain slices each hold
   explorers of their own and answer their frames through here.

   An explorer ends while a page is open on it — after idling, for a start that needed its room,
   or with the dashboard that started it — so a frame recovers by itself: a request to an ended
   one starts it again and is answered 503 with a notice that asks again until it serves. The
   explorer's page keeps its view in its address, so what it was drawing comes back.

   Every answer here is `person-key/as-guest`: what the explorer serves is written by the fukan a
   project names and drawn from its canvas, so it runs as a page of no origin."
  (:require [babashka.http-client :as http]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.design.explorer :as explorer]
            [nido.ui.person-key :as person-key]
            [nido.ui.registry :as registry]))

(def ^:private refresh-s
  "How often a frame waiting for its explorer asks again, in seconds."
  "1")

(defn ^{:malli/schema [:=> [:cat :any :boolean] :map]}
  notice
  "A page standing in for the explorer while it cannot answer, in the dashboard's own stylesheet so
   the frame reads as part of the page around it; `text` is a string or markup, `refresh?` asks the browser to try again shortly."
  [text refresh?]
  {:status  (if refresh? 503 502)
   :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"}
   :body    (str (h/html [:html
                          [:head [:meta {:charset "utf-8"}]
                           (when refresh? [:meta {:http-equiv "refresh" :content refresh-s}])
                           [:style (h/raw (registry/assembled-stylesheet))]]
                          [:body.notice-page
                           [:p.meta.notice-text text]]]))})

(def ^:private client
  "Follows no redirect: where an explorer sends its page on is the browser's to ask."
  (delay (http/client (assoc http/default-client-opts :follow-redirects :never))))

(def ^:private recovery
  "What the forwarded page carries besides its own: a request of its answered 503 — its explorer has
   ended and is starting again — loads the frame again at the address it has, which shows the
   notice until the explorer serves, instead of failing in the page."
  (str "<script>(()=>{const ask=window.fetch;window.fetch=async(...a)=>{const r=await ask(...a);"
       "if(r.status===503){location.reload();return new Promise(()=>{});}return r;};})()</script>"))

(defn- recovering
  "The explorer's page `body` with `recovery` ahead of its own scripts."
  [body]
  (str/replace-first (str body) "<head>" (java.util.regex.Matcher/quoteReplacement (str "<head>" recovery))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] [:map [:path :string] [:query-string [:maybe :string]] [:what :string] [:again! fn?]]]
                       :map]}
  answer
  "What the explorer `handle` names answers for `:path` and `:query-string`, which counts as its
   being used (`explorer/used!`), a redirect as it came, with the URL asked as `:asked`; or a notice while it starts or does not answer, asking again, and
   the reason once it failed. An ended one is started again through `:again!`. `:what` names what
   it draws."
  [handle {:keys [path query-string what again!]}]
  (person-key/as-guest
   (let [{:keys [status host port error]} (explorer/address handle)]
     (case status
       :serving
       (do (explorer/used! handle)
           (try
             (let [asked (str "http://" host ":" port "/" path
                              (when (seq query-string) (str "?" query-string)))
                   resp  (http/get asked {:client @client :throw false :as :stream})
                   body  (String. ^bytes (person-key/whole (:body resp)) "UTF-8")]
               {:status  (:status resp)
                :asked   asked
                :headers (select-keys (:headers resp) ["content-type" "cache-control" "location"])
                :body    (cond-> body (= "" path) recovering)})
             (catch Exception e
               (if (person-key/withheld? e)
                 (notice (str "fukan's explorer did not answer for " what ". " (ex-message e)) false)
                 ;; Ending, or gone a moment ago: the next ask finds which.
                 (notice (str "Asking fukan's explorer for " what " again…") true)))))
       :starting (do (explorer/used! handle)
                     (notice (str "Starting fukan's explorer over " what "…") true))
       :ended    (do (again!) (notice (str "Starting fukan's explorer over " what " again…") true))
       (notice (str "fukan's explorer did not start:\n\n" error) false)))))
