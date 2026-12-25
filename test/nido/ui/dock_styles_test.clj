(ns nido.ui.dock-styles-test
  "nido's skin for the dock reaches a page through its one assembled stylesheet, as token reads
   mapped onto the dockview theme's variables; the library's own stylesheets are served apart."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.libraries.dock.frame :as frame]
            [nido.ui.registry :as registry]
            [nido.ui.views :as views]))

(deftest the-dock-theme-reads-nido-s-tokens
  (let [css (registry/assembled-stylesheet)]
    (is (str/starts-with? css "@layer dock, tokens,")
        "the frame's own stylesheets sit beneath every layer of nido's, so nido's skin wins")
    (is (str/includes? css "dock-frame .dockview-theme-light"))
    (is (str/includes? css "--dv-group-view-background-color:var(--bg)"))
    (is (str/includes? css "--dv-scrollbar-background-color:var(--border-strong)")
        "the bar under tabs that do not all fit, which the library draws black")))

(deftest the-label-of-a-dragged-group-takes-the-theme-s-size
  (let [js (:body (frame/asset "dock.js"))]
    (is (str/includes? js "createGroupDragGhostComponent")
        "in place of the library's own, which states 11px")
    (is (str/includes? js "read('--dv-tabs-and-actions-container-font-size')"))))

(deftest a-page-without-a-frame-loads-no-dock-asset
  (let [page (str (views/shell {:title "t" :scope "nido" :projects []} [:p "x"]))]
    (is (not (str/includes? page "/_dock/")))
    (is (= 1 (count (re-seq #"<style>" page))) "still the one stylesheet")))

(deftest the-frame-s-stylesheets-are-served-in-its-layer
  (is (str/starts-with? (:body (frame/asset "dock.css")) (str "@layer " frame/layer " {")))
  (is (not (str/starts-with? (:body (frame/asset "dock.js")) "@layer"))))
