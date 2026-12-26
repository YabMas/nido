(ns nido.ui.person-key-test
  "The addresses the dashboard frames a page of no origin at."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.runtime :as runtime]
            [nido.ui.person-key :as person-key]))

(defn- asked [uri] (person-key/unframed {:request-method :get :uri uri :headers {}}))

(deftest a-frames-address-stands-for-one-explorer-or-app
  (with-redefs [runtime/ui-key (constantly "k1")]
    (let [at     (person-key/frame-address "/presentation/app/brian/_catalog")
          token  (second (str/split (subs at 1) #"/"))]
      (is (= "/presentation/app/brian/_catalog" (:uri (asked at))))
      (is (person-key/of-a-frame? (asked at)))
      (is (person-key/of-a-frame? (asked (str "/_framed/" token "/presentation/app/brian/other/x"))) "the page's relative requests stay under it")
      (testing "and for nothing else"
        (doseq [path ["/presentation/app/nido/x" "/structure/explorer/brian/x" "/ops/halt" "/" "/presentation/app/brian"
                      "/presentation/app/brianx/y"]]
          (let [uri (str "/_framed/" token path)]
            (is (= uri (:uri (asked uri))) path)
            (is (not (person-key/of-a-frame? (asked uri))) path)))
        (is (= "/_catalog/chat/send" (person-key/frame-address "/_catalog/chat/send")) "a page nobody frames has no other address"))
      (testing "it outlives the dashboard that gave it, as the key does, and tells nothing of the key"
        (is (= at (person-key/frame-address "/presentation/app/brian/_catalog")))
        (is (not (str/includes? at "k1")))
        (with-redefs [runtime/ui-key (constantly "k2")]
          (is (not (person-key/of-a-frame? (asked at))) "another key's address is no frame's"))))))

(deftest a-request-cannot-mark-itself-a-frames
  (is (not (person-key/of-a-frame? (person-key/unframed {:request-method :post :uri "/ops/halt" ::person-key/framed? true})))))
