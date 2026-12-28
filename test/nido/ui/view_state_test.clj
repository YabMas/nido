(ns nido.ui.view-state-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.platform.project :as project]
            [nido.ui.view-state :as vs]))

(deftest parse-defaults
  (let [v (vs/parse {:uri "/workstreams" :query-string nil})]
    (is (= :workstreams (:surface v)))
    (is (nil? (:scope v)) "no focus said — the server supplies one")
    (is (nil? (:selection v)))
    (is (nil? (:entry v)) "no ledger entry opens itself")
    (is (nil? (:rounds v)) "and no review round is unfolded")
    (is (not (contains? v :source)) "no source filter — the board shows every origin")
    (is (not (contains? v :facets)) "no facet filter")))

(deftest parse-surface-from-path
  (is (= :needs (:surface (vs/parse {:uri "/" :query-string nil}))))
  (is (= :workstreams (:surface (vs/parse {:uri "/workstreams" :query-string nil}))))
  (is (= :structure (:surface (vs/parse {:uri "/structure" :query-string nil}))))
  (is (= :development (:surface (vs/parse {:uri "/development" :query-string nil})))))

(deftest parse-focus-order
  (let [cookie {"cookie" "a=1; nido-focus=brian"}]
    (is (= "nido" (:scope (vs/parse {:uri "/" :query-string "scope=nido" :headers cookie})))
        "an explicit ?scope= wins")
    (is (= "nido" (:scope (vs/parse {:uri "/workstreams" :query-string "sel=nido%3Aws-1" :headers cookie})))
        "then the selected workstream's project")
    (is (= "brian" (:scope (vs/parse {:uri "/" :query-string nil :headers cookie})))
        "then the remembered focus")
    (is (= "brian" (:scope (vs/parse {:uri "/" :query-string "scope=all" :headers cookie})))
        "a legacy ?scope=all says nothing")))

(deftest parse-scope-and-selection
  (let [v (vs/parse {:uri "/workstreams" :query-string "scope=brian&sel=brian%3Aws-1&entry=3"})]
    (is (= "brian" (:scope v)))
    (is (= {:project "brian" :ws-id "ws-1"} (:selection v)))
    (is (= 3 (:entry v)))))

(deftest what-is-no-name-names-nothing
  (doseq [bad ["x') || marker(1) || ('" "a b" "a\"b" "$x" "@x" "../x" "a%b" ".." "-a" "é"]
          :let [e (java.net.URLEncoder/encode bad "UTF-8")]]
    (is (project/add-refusal bad) (str "no project is registered under " bad))
    (is (nil? (:selection (vs/parse {:uri "/" :query-string (str "sel=nido%3A" e)}))) bad)
    (is (nil? (:selection (vs/parse {:uri "/" :query-string (str "sel=" e "%3Aws-1")}))) bad)
    (is (nil? (:selection (vs/parse {:uri (str "/workstreams/nido/" (str/replace e "+" "%20"))}))) bad)
    (is (nil? (:scope (vs/parse {:uri "/" :query-string (str "scope=" e)}))) bad)
    (is (nil? (:scope (vs/parse {:uri "/" :headers {"cookie" (str "nido-focus=" e)}}))) bad))
  (is (= {:project "brian.next_2" :ws-id "ws-20261226-0714e8"}
         (:selection (vs/parse {:uri "/" :query-string "sel=brian.next_2%3Aws-20261226-0714e8"})))))

(deftest parse-reading-position-in-the-pane
  (let [v (vs/parse {:uri "/workstreams" :query-string "entry=3&rounds=1,3"})]
    (is (= 3 (:entry v)) "the ledger entry the viewer has open")
    (is (= #{1 3} (:rounds v)) "the review rounds unfolded inside it")))

(deftest parse-tolerates-a-mangled-rounds-param
  ;; A reading position is not an argument — a bad one costs a fold, not the page.
  (is (= #{2} (:rounds (vs/parse {:uri "/workstreams" :query-string "rounds=2,x,"}))))
  (is (nil? (:rounds (vs/parse {:uri "/workstreams" :query-string "rounds=nope"})))))

(deftest parse-ignores-a-legacy-filter-bookmark
  ;; An old ?source=/facet bookmark must parse cleanly and filter nothing.
  (let [v (vs/parse {:uri "/workstreams" :query-string "source=scratch&app-domain=Teacher"})]
    (is (nil? (:scope v)))
    (is (not (contains? v :source)))
    (is (not (contains? v :facets)))))

(deftest parse-ignores-a-legacy-tab-bookmark
  ;; The board has no tabs; an old ?tab=intake / ?tab=active link still opens it.
  (let [v (vs/parse {:uri "/workstreams" :query-string "tab=intake&scope=brian"})]
    (is (= "brian" (:scope v)))
    (is (not (contains? v :tab)))))

(deftest a-deep-link-parses-to-the-workstream-it-shows
  (let [v (vs/parse {:uri "/workstreams/brian/ws-1" :query-string "entry=4"})]
    (is (= :workstreams (:surface v)))
    (is (= {:project "brian" :ws-id "ws-1"} (:selection v)))
    (is (= "brian" (:scope v)) "the deep link's project is the focus, as ?sel='s is")
    (is (= 4 (:entry v))))
  (is (= {:project "brian" :ws-id "ws-1"}
         (:selection (vs/parse {:uri "/workstreams/brian/ws-1" :query-string "sel=nido%3Aws-2"})))
      "the path wins over ?sel=: it is the page")
  (is (nil? (:selection (vs/parse {:uri "/workstreams/brian" :query-string nil}))))
  (is (nil? (:selection (vs/parse {:uri "/workstreams/brian/ws-1/extra" :query-string nil})))))
