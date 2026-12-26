(ns nido.ui.person-key-test
  "The addresses the dashboard shows a guest page at."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.runtime :as runtime]
            [nido.ui.person-key :as person-key]))

(defn- asked [uri] (person-key/guest-asked {:request-method :get :uri uri :headers {}}))

(deftest a-guest-address-stands-for-one-app
  (with-redefs [runtime/ui-key (constantly "k1")]
    (let [at     (person-key/guest-address "/presentation/app/brian/_catalog")
          token  (second (str/split (subs at 1) #"/"))]
      (is (= "/presentation/app/brian/_catalog" (:uri (asked at))))
      (is (person-key/guest? (asked at)))
      (is (person-key/guest? (asked (str "/_guest/" token "/presentation/app/brian/other/x"))) "the page's relative requests stay under it")
      (testing "and for nothing else"
        (doseq [path ["/presentation/app/nido/x" "/structure/explorer/brian/x" "/ops/halt" "/" "/presentation/app/brian"
                      "/presentation/app/brianx/y"]]
          (let [uri (str "/_guest/" token path)]
            (is (= uri (:uri (asked uri))) path)
            (is (not (person-key/guest? (asked uri))) path)))
        (is (= "/_catalog/chat/send" (person-key/guest-address "/_catalog/chat/send")) "an own page has no other address"))
      (testing "the catalog's preview is a guest, and the catalog around it none"
        (is (= "/_catalog/preview/_wire/datastar.js"
               (:uri (asked (str/replace (person-key/guest-address "/_catalog/preview/_catalog?embed=1") "_catalog?embed=1" "_wire/datastar.js")))))
        (doseq [path ["/_catalog?embed=1" "/_catalog/nowhere/x" "/_catalog/preview" "/_catalog/previews/x" "/_wire/datastar.js"]]
          (is (= path (person-key/guest-address path)))))
      (testing "it outlives the dashboard that gave it, as the key does, and tells nothing of the key"
        (is (= at (person-key/guest-address "/presentation/app/brian/_catalog")))
        (is (not (str/includes? at "k1")))
        (with-redefs [runtime/ui-key (constantly "k2")]
          (is (not (person-key/guest? (asked at))) "another key's address is no guest's"))))))

(deftest a-request-cannot-mark-itself-a-guests
  (is (not (person-key/guest? (person-key/guest-asked {:request-method :post :uri "/ops/halt" ::person-key/guest? true})))))

(deftest a-redirect-of-a-guests-app-stays-under-the-guests-address
  (let [mount "/presentation/app/brian"
        to    (fn [req location]
                (let [r (person-key/passed-on req {:status 302 :asked "http://app:1/q/r?m=2" :headers {"location" location}})]
                  (or (get-in r [:headers "Location"]) (:status r))))
        plain {:uri (str mount "/q/r")}
        guest (person-key/guest-asked {:uri (person-key/guest-address (str mount "/q/r"))})
        at    (str/replace (person-key/guest-address (str mount "/")) #"/$" "")]
    (doseq [[location place] {"x?y=1" "/q/x?y=1" "/a//b/" "/a//b/" "a//b/" "/q/a//b/" "/a%2Fb/" "/a%2Fb/" "//app:1//z/" "//z/" "/a/.." "/" "./" "/q/"
                              "/a/b" "/a/b" "http://app:1/z" "/z"
                              "../../../../ops/halt" "/ops/halt" "/%2e%2e/%2E./ops" "/ops" "/a//../../..//ops" "//ops"
                              ;; as a browser reads them: the page that was asked, at a query of its own
                              "?tab=2" "/q/r?tab=2" "" "/q/r?m=2" "#b" "/q/r?m=2#b" "?" "/q/r?"
                              "/a?x=%2e%2e%2f" "/a?x=%2e%2e%2f" "HTTP://APP:1/x" "/x" "/a b|c?d e" "/a%20b%7Cc?d e"}]
      (is (= (str mount place) (to plain location)) location)
      (is (= (str at place) (to guest location)) location))
    (doseq [location ["http://127.0.0.1:8800/" "http://app:2/z" "https://app:1/z" "//evil/x" "/\\evil" "javascript:1" "///evil/x" "http:/x" "http:x"]]
      (is (= 502 (to guest location)) location))
    (is (= 200 (:status (person-key/passed-on guest {:status 200 :asked "http://app:1/" :body "x"}))))
    (is (nil? (person-key/passed-on guest nil)))))

(deftest a-guest-page-asks-posts-and-frames-under-its-own-address-alone
  (let [policy (fn [req] (get-in (person-key/passed-on req {:status 200 :body "x"}) [:headers "Content-Security-Policy"]))
        at     (person-key/guest-address "/presentation/app/brian/")
        under  (fn [uri host] (policy (person-key/guest-asked {:uri uri :headers {"host" host}})))
        only   (fn [own] (str "sandbox allow-scripts allow-forms allow-popups; connect-src " own "; form-action " own "; frame-src " own))]
    (is (= (only (str "http://localhost:8800" at)) (under (str at "_catalog/x") "localhost:8800")) "written out, since a page of no origin has no 'self'")
    (is (= (only "http://127.0.0.1:8800/structure/explorer/nido/") (policy {:uri "/structure/explorer/nido/x" :headers {"host" "127.0.0.1:8800"}})))
    (doseq [host [nil "a b" "x; script-src *"]]
      (is (= (only "'none'") (under (str at "x") host)) "where its address cannot be told, nowhere"))
    (is (= (only "'none'") (policy {:uri "/presentation/app/a;b/x" :headers {"host" "localhost"}})))))

(defn- in [n] (java.io.ByteArrayInputStream. (byte-array n)))

(deftest a-guests-answer-is-held-up-to-a-limit
  (with-redefs [person-key/whole-limit 1000 person-key/whole-ms 300]
    (is (= 1000 (alength ^bytes (person-key/whole (in 1000)))))
    (let [thrown (fn [body] (try (person-key/whole body) nil (catch Exception e e)))
          e      (thrown (in 1001))]
      (is (person-key/withheld? e))
      (is (re-find #"answered more than" (ex-message e)))
      (testing "one that goes on without end is let go"
        (let [out (java.io.PipedOutputStream.) e (thrown (java.io.PipedInputStream. out))]
          (is (person-key/withheld? e))
          (is (re-find #"for more than" (ex-message e)))))
      (is (not (person-key/withheld? (ex-info "else" {})))))))
