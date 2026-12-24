(ns nido.ui.server-machine-test
  "The Machine page is answered from the newest model computed, off the request path."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures]]
   [nido.ui.held-fixture :as fixture]
   [nido.ui.server :as server]))

(use-fixtures :each fixture/with-nothing-held)

(deftest a-windows-model-is-computed-off-the-request-path-at-most-once-a-minute
  (let [computed (atom [])
        release (promise)
        ask #(first (#'server/machine-model %))]
    (with-redefs [server/compute-machine (fn [w] (swap! computed conj w) @release
                                           {:unreadable (str "fixture " (name w))})]
      (is (nil? (ask :24h)) "nothing yet: the request is not held while the model is computed")
      (is (nil? (ask :24h)) "asked again while it is computed: no second computation")
      (deliver release true)
      (fixture/settled! [:machine :24h])
      (is (= {:unreadable "fixture 24h"} (ask :24h)) "the newest model, once computed")
      (is (= {:unreadable "fixture 24h"} (ask :24h)))
      (is (= [:24h] @computed) "one computation for the window within the minute")
      (fixture/aged! [:machine :24h] 61000)
      (is (= {:unreadable "fixture 24h"} (ask :24h)) "a stale model still answers while a newer one is computed")
      (fixture/settled! [:machine :24h])
      (is (= [:24h :24h] @computed) "and a newer one is asked for once it is a minute old"))))

(deftest the-window-is-read-from-the-url
  (is (= :24h (#'server/machine-window {:query-string "window=24h"})))
  (is (= :7d (#'server/machine-window {:query-string "x=1&window=7d"})))
  (is (= :1h (#'server/machine-window {:query-string "window=never"})))
  (is (= :1h (#'server/machine-window {}))))

(deftest the-page-renders-from-the-held-model
  (fixture/hold! [:machine :7d] {:unreadable "held model"})
  (with-redefs [server/compute-machine (fn [_] (throw (ex-info "the request path computed a model" {})))]
    (let [resp (server/handle-request {:request-method :get :uri "/operations/machine" :query-string "window=7d"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (str (:body resp)) "held model")))))
