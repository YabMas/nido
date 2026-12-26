(ns nido.ui.explorer-frame-test
  "What a frame on fukan's explorer is answered with, over a real server standing in for one."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.design.explorer :as explorer]
   [nido.ui.explorer-frame :as frame]
   [nido.ui.person-key :as person-key]
   [org.httpkit.server :as http-kit]))

(defn- ask [address path again]
  (let [used (atom 0)]
    (with-redefs [explorer/address (constantly address)
                  explorer/used!   (fn [_] (swap! used inc) nil)]
      (assoc (frame/answer {} {:path path :query-string "nest=child" :what "x" :again! #(swap! again inc)})
             :used @used))))

(deftest a-served-request-is-forwarded-and-counts-as-use
  (let [seen (atom [])
        stop (http-kit/run-server (fn [r] (swap! seen conj [(:uri r) (:query-string r)])
                                    {:status 200 :headers {"content-type" "text/html"}
                                     :body "<html><head><title>e</title></head><body>$1</body></html>"})
                                  {:port 0 :ip "127.0.0.1"})
        at   {:status :serving :host "127.0.0.1" :port (:local-port (meta stop))}
        again (atom 0)]
    (try
      (let [page (ask at "" again) api (ask at "api/drawing" again)]
        (is (= [["/" "nest=child"] ["/api/drawing" "nest=child"]] @seen))
        (is (= [200 1] ((juxt :status :used) page)))
        (is (str/includes? (:body page) "<head><script>") "the page recovers from an explorer that ends")
        (is (str/includes? (:body page) "<body>$1</body>"))
        (is (not (str/includes? (:body api) "<script>")) "every other answer is the explorer's own"))
      (finally (stop :timeout 100)))
    (testing "gone a moment ago, its end not yet known: asked again, never an error"
      (let [r (ask at "" again)]
        (is (= 503 (:status r)))
        (is (str/includes? (:body r) "http-equiv=\"refresh\""))
        (is (zero? @again))))))

(deftest a-redirect-is-not-followed-in-the-explorers-stead
  (let [seen (atom [])
        stop (http-kit/run-server (fn [r] (swap! seen conj (:uri r)) {:status 302 :headers {"location" "/board"} :body ""})
                                  {:port 0 :ip "127.0.0.1"})]
    (try
      (is (= 302 (:status (ask {:status :serving :host "127.0.0.1" :port (:local-port (meta stop))} "x" (atom 0)))))
      (is (= ["/x"] @seen))
      (finally (stop :timeout 100)))))

(deftest one-that-is-not-serving-is-answered-by-where-it-is
  (let [again (atom 0)]
    (is (= [503 1] ((juxt :status :used) (ask {:status :starting} "" again))) "one waited for stays asked for")
    (is (zero? @again))
    (is (= 503 (:status (ask {:status :ended :why :idle} "api/node" again))))
    (is (= 1 @again) "an ended one is started again")
    (let [r (ask {:status :failed :error "no canvas"} "" again)]
      (is (= 502 (:status r)))
      (is (str/includes? (:body r) "no canvas"))
      (is (= 1 @again)))))

(deftest a-frame-of-the-explorer-has-no-origin-of-the-dashboards
  ;; decision 22: whatever it answers, notices included, reads no key and is read by its own page
  (doseq [address [{:status :starting} {:status :failed :error "x"} {:status :serving :host "127.0.0.1" :port 1}]
          :let [{:keys [headers]} (ask address "" (atom 0))]]
    (is (re-find #"^sandbox .*allow-scripts" (get headers "Content-Security-Policy")))
    (is (not (re-find #"allow-same-origin" (get headers "Content-Security-Policy"))))
    (is (= "null" (get headers "Access-Control-Allow-Origin")))))

(deftest an-answer-too-large-to-hold-is-said-and-not-asked-for-again
  (let [stop (http-kit/run-server (fn [_] {:status 200 :body (apply str (repeat 5000 "x"))}) {:port 0 :ip "127.0.0.1"})]
    (try
      (with-redefs [person-key/whole-limit 1000]
        (let [r (ask {:status :serving :host "127.0.0.1" :port (:local-port (meta stop))} "" (atom 0))]
          (is (= 502 (:status r)))
          (is (str/includes? (:body r) "answered more than"))
          (is (not (str/includes? (:body r) "http-equiv")))))
      (finally (stop :timeout 100)))))
