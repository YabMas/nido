(ns nido.libraries.dock.demo-test
  "The demo runs without nido: it loads Datastar and the frame, lays out more than one group,
   patches a panel's content by its own id and its presence by the server's answer."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [nido.libraries.dock.demo :as demo]))

(use-fixtures :each (fn [t] (demo/reset-state!) (t) (demo/reset-state!)))

(deftest the-page-loads-datastar-and-the-frame
  (let [{:keys [status body]} (demo/handler {:request-method :get :uri "/"})]
    (is (= 200 status))
    (is (str/includes? body "datastar.js"))
    (is (str/includes? body "/dock/dockview.js"))
    (is (str/includes? body "<dock-frame"))
    (is (str/includes? body "[[&quot;editor&quot;],[&quot;preview&quot;,&quot;log&quot;]]") "a default of more than one group")))

(deftest the-demo-serves-the-frame's-assets
  (let [{:keys [status headers body]} (demo/handler {:request-method :get :uri "/dock/dock.js"})]
    (is (= 200 status))
    (is (= "text/javascript" (get headers "Content-Type")))
    (is (str/includes? body "dock-frame")))
  (is (= 404 (:status (demo/handler {:request-method :get :uri "/dock/nope.js"})))))

(deftest a-panel's-content-is-patched-by-its-own-id
  (let [{:keys [body]} (demo/handler {:request-method :get :uri "/clock"})]
    (is (str/includes? body "datastar-patch-elements"))
    (is (str/includes? body "id=\"clock\""))
    (is (not (str/includes? body "dock-frame")) "the frame is never patched")))

(deftest the-server-patches-a-panel's-presence
  (let [off (:body (demo/handler {:request-method :post :uri "/toggle"}))
        on  (:body (demo/handler {:request-method :post :uri "/toggle"}))]
    (is (str/includes? off "data-dock-present=\"false\""))
    (is (str/includes? on "data-dock-present=\"true\""))
    (is (str/includes? off "id=\"log\""))))
