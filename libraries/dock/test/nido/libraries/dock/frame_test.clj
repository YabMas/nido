(ns nido.libraries.dock.frame-test
  "The frame's markup, the assets it loads and the one thing it lets a host read back."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup2.core :as h]
            [nido.libraries.dock.frame :as frame]))

(defn- html [x] (str (h/html x)))

(def ^:private a-frame
  (frame/frame {:page "p" :assets "/dock" :default {:groups [[:a] [:b :c]] :embeds {:a [:d]}}}
               [:div (frame/panel :a "A" true) (frame/slot :a [:d])]
               [:div (merge {:id "b"} (frame/panel :b "B \"quoted\"" false))]))

(deftest a-frame-loads-dockview-and-the-adapter-from-the-host's-path
  (let [s (html a-frame)]
    (doseq [a ["/dock/dock.css" "/dock/dockview.js" "/dock/dock.js"]]
      (is (str/includes? s a) a))
    (is (str/includes? s "<script defer=\"defer\" src=\"/dock/dockview.js\"") "deferred, so the frame's children are parsed when it upgrades")))

(deftest a-frame-holds-its-contents-and-says-its-page-and-default
  (let [s (html a-frame)]
    (is (str/includes? s "data-dock-page=\"p\""))
    (is (str/includes? s "data-dock-default=\"{&quot;groups&quot;:[[&quot;a&quot;],[&quot;b&quot;,&quot;c&quot;]],&quot;embeds&quot;:{&quot;a&quot;:[&quot;d&quot;]}}\""))
    (is (str/includes? s "data-signals:dock=\"{page: &quot;p&quot;}\""))
    (is (str/includes? s "data-dock-panel=\"a\""))
    (is (str/includes? s "id=\"b\""))))

(deftest a-panel-says-its-kind-title-and-presence
  (is (= {:data-dock-panel "ask" :data-dock-title "Ask" :data-dock-present "true"}
         (frame/panel :ask "Ask" true)))
  (is (= "false" (:data-dock-present (frame/panel :ask "Ask" false)))))

(deftest a-slot-names-its-host-and-what-it-embeds
  (is (= [:div {:data-dock-slot "workstream" :data-dock-accepts "ask notes" :class "dock-slot"}]
         (frame/slot :workstream [:ask :notes]))))

(deftest the-frame-serves-exactly-its-four-assets
  (testing "each with its content type"
    (is (= "text/javascript" (:content-type (frame/asset "dockview.js"))))
    (is (str/includes? (:body (frame/asset "dockview.js")) "createDockview"))
    (is (= "text/css" (:content-type (frame/asset "dock.css"))))
    (is (nil? (frame/asset "dockview.css")) "dockview's bundle carries its own stylesheet")
    (is (str/includes? (:body (frame/asset "dock.js")) "customElements.define('dock-frame'"))
    (is (str/includes? (:body (frame/asset "dock.css")) "dock-frame")))
  (testing "and nothing else"
    (is (nil? (frame/asset "../frame.clj")))
    (is (nil? (frame/asset "nido/libraries/dock/dock.js")))))

(deftest a-host-reads-only-which-page-a-request-came-from
  (is (= "workstream" (frame/page-of {:dock {:page "workstream"}})))
  (is (nil? (frame/page-of {})))
  (is (nil? (frame/page-of {:dock {:page ""}})))
  (is (nil? (frame/page-of "not a map"))))
