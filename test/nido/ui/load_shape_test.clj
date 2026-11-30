(ns nido.ui.load-shape-test
  "The Surface band's load shape, held where the code is written: every Surface source keeps the
   one shape the in-place reload relies on (`reload/shape-doubt`), and the namespaces that render
   through hiccup2 reload in place. This namespace requires nido.ui.reload, so it reaches Surface
   and every landing's gate runs it, a Surface-only one included."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.design.footprint :as footprint]
            [nido.ui.reload :as reload]
            [nido.ui.server]))

(defn- surface-sources
  "[ns path] for every source under src/ in a namespace the declaration gives the Surface band."
  []
  (let [prefixes (footprint/surface-prefixes ".")]
    (for [f (sort (map str (fs/glob "src" "**.{clj,cljc,bb}")))
          :let [n (-> f (str/replace #"^src/" "") (str/replace #"\.(clj|cljc|bb)$" "")
                      (str/replace "/" ".") (str/replace "_" "-") symbol)]
          :when (some #(str/starts-with? (str n) %) prefixes)]
      [n f])))

(deftest every-surface-source-keeps-the-load-shape
  (let [srcs (surface-sources)]
    (is (< 20 (count srcs)) "the Surface sources were found")
    (doseq [[n f] srcs]
      (is (nil? (reload/shape-doubt n (slurp f))) (str f)))))

(deftest the-shape-refuses-what-it-does-not-model
  (let [doubt #(reload/shape-doubt 'nido.ui.x (str "(ns nido.ui.x" %1 ")\n" %2))]
    (is (nil? (doubt " (:require [clojure.string :as str] [nido.ui.y]) (:import [java.io File])"
                     "(def a 1)\n(defn- b [] (str/join [a]))\n(declare c)\n(defonce d (atom {}))\n")))
    (doseq [[label ns-tail body]
            [["a reader conditional" "" "(def a #?(:bb 1 :clj 2))\n"]
             ["a second ns form" "" "(ns nido.ui.z)\n"]
             ["another namespace's name" " " ""]
             ["a :refer-clojure clause" " (:refer-clojure :exclude [str])" ""]
             ["a :use clause" " (:use [clojure.set])" ""]
             ["a :refer on a libspec" " (:require [clojure.set :refer [union]])" ""]
             ["a :reload flag" " (:require [clojure.set] :reload)" ""]
             ["a top-level call" "" "(swap! registry assoc :a 1)\n"]
             ["a top-level do" "" "(do (def a 1))\n"]
             ["a macro definition" "" "(defmacro m [] nil)\n"]
             ["a defmulti" "" "(defmulti f identity)\n"]
             ["a qualified definer" "" "(clojure.core/def a 1)\n"]
             ["a nested defonce" "" "(defn f [] (defonce a 1))\n"]
             ["a defonce named in quoted data" "" "(def example '(defonce a 1))\n"]
             ["a definition named like a definer" "" "(defn defn [] nil)\n"]
             ["a declare naming defmulti" "" "(declare defmulti)\n"]
             ["a require alias named defonce" " (:require [clojure.set :as defonce])" ""]]]
      (testing label
        (let [text (if (= label "another namespace's name")
                     "(ns nido.ui.other)\n(def a 1)\n"
                     (str "(ns nido.ui.x" ns-tail ")\n" body))]
          (is (string? (reload/shape-doubt 'nido.ui.x text)) label))))
    (testing "a source whose first form is not its ns form"
      (is (string? (reload/shape-doubt 'nido.ui.x "(def a 1)\n(ns nido.ui.x)\n"))))))

(deftest the-hiccup-rendering-namespaces-reload-in-place
  (testing "views, structure, presentation, chat-host and catalog — each renders through hiccup2's
            html — pass the reload's preflight and are re-evaluated, confirmed"
    (let [hiccup '[nido.ui.views nido.ui.structure nido.ui.presentation nido.ui.chat-host nido.ui.catalog]]
      (doseq [n hiccup] (require n))
      (reload/remember-loaded!)
      (let [r (reload/reload! hiccup)]
        (is (vector? (:reloaded r)) (pr-str r))
        (is (every? (set (:reloaded r)) hiccup) (pr-str r))))))
