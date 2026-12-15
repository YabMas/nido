(ns nido.libraries.dock.demo
  "The library's demo page, served from libraries/dock/ alone: `bb demo` (or `clojure -M:demo`).

   A host in miniature, keeping no layout: the browser arranges the page and keeps it. Four panel
   kinds — an editor whose slot embeds the notes, a preview, and a log whose clock the server
   patches by its own id every two seconds, wherever the log has been put. A button takes the log
   away and brings it back by patching its presence, which hides and restores its place without
   the arrangement changing."
  (:require [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.libraries.dock.frame :as frame]
            [org.httpkit.server :as http]))

(def ^:private datastar
  "https://cdn.jsdelivr.net/gh/starfederation/datastar@v1.0.1/bundles/datastar.js")

(defonce ^:private log-present? (atom true))

(defn reset-state!
  "Back to every panel present."
  []
  (reset! log-present? true))

(defn- clock [] [:div {:id "clock" :class "demo-clock"} (str (java.time.LocalTime/now))])

(defn- log-panel []
  [:div (merge {:id "log" :class "demo-pad" "data-on-interval__duration.2s" "@get('/clock')"}
               (frame/panel :log "Log" @log-present?))
   [:p "Patched by its own id, wherever it sits:"] (clock)])

(defn- page []
  (str "<!doctype html>"
       (h/html
        [:html {:lang "en"}
         [:head
          [:meta {:charset "utf-8"}]
          [:title "nido.libraries.dock — demo"]
          [:script {:type "module" :src datastar}]
          [:style "html, body { margin:0; height:100%; font-family:system-ui, sans-serif; }
body { display:flex; flex-direction:column; }
header { padding:8px 12px; border-bottom:1px solid #ccc; }
dock-frame { flex:1 1 0; }
.demo-pad { padding:8px 12px; }"]]
         [:body
          [:header [:button {"data-on:click" "@post('/toggle')"} "Take the log away / bring it back"]]
          (frame/frame
           {:page    "demo"
            :assets  "/dock"
            :default {:groups [[:editor] [:preview :log]] :embeds {:editor [:notes]}}}
           [:div (merge {:class "demo-pad"} (frame/panel :editor "Editor" true))
            [:p "The editor panel. Its slot below embeds the notes; drag the notes' handle out to dock them, and drop the notes' tab on the slot to embed them again."]
            (frame/slot :editor [:notes])]
           [:div (merge {:id "notes" :class "demo-pad"} (frame/panel :notes "Notes" true))
            [:p "Notes — embedded or docked, the same content."]]
           [:div (merge {:id "preview" :class "demo-pad"} (frame/panel :preview "Preview" true))
            [:p "Drag a sash to resize; drag a tab onto a group's edge or centre to dock it; double-click a tab to maximise."]]
           (log-panel))]])))

(defn- patch [html]
  {:status  200
   :headers {"Content-Type" "text/event-stream" "Cache-Control" "no-cache"}
   :body    (str "event: datastar-patch-elements\n"
                 (apply str (map #(str "data: elements " % "\n") (str/split-lines html)))
                 "\n")})

(defn handler
  "The demo's whole server."
  [{:keys [request-method uri]}]
  (cond
    (= [:get "/"] [request-method uri])
    {:status 200 :headers {"Content-Type" "text/html; charset=utf-8"} :body (page)}

    (= [:get "/clock"] [request-method uri])
    (patch (str (h/html (clock))))

    (= [:post "/toggle"] [request-method uri])
    (do (swap! log-present? not) (patch (str (h/html (log-panel)))))

    (and (= :get request-method) (str/starts-with? uri "/dock/"))
    (if-let [{:keys [content-type body]} (frame/asset (subs uri (count "/dock/")))]
      {:status 200 :headers {"Content-Type" content-type} :body body}
      {:status 404 :body "not found"})

    :else {:status 404 :body "not found"}))

(defn -main [& args]
  (let [opts (apply hash-map (map #(if (str/starts-with? % ":") (keyword (subs % 1)) %) args))
        port (or (some-> (:port opts) str parse-long) 8790)]
    (http/run-server #'handler {:ip "127.0.0.1" :port port})
    (println (str "nido.libraries.dock demo on http://localhost:" port))
    @(promise)))
