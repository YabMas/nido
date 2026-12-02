(ns nido.ui.server-machine-test
  "The Machine page is answered from the newest model computed, and a window's model is computed
   at most once a minute, off the request path."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.ui.server :as server]))

(deftest a-windows-model-is-computed-off-the-request-path-at-most-once-a-minute
  (let [computed (atom [])
        release (promise)
        models @#'server/machine-models
        ask #(#'server/machine-model %)]
    (reset! models {})
    (with-redefs [server/compute-machine (fn [w] (swap! computed conj w) @release
                                           {:unreadable (str "fixture " (name w))})]
      (is (nil? (ask :24h)) "nothing yet: the request is not held while the model is computed")
      (is (nil? (ask :24h)) "asked again while it is computed: no second computation")
      (deliver release true)
      (loop [n 0] (when (and (< n 200) (nil? (get-in @models [:24h :model]))) (Thread/sleep 10) (recur (inc n))))
      (is (= {:unreadable "fixture 24h"} (ask :24h)) "the newest model, once computed")
      (is (= {:unreadable "fixture 24h"} (ask :24h)))
      (is (= [:24h] @computed) "one computation for the window within the minute")
      (swap! models assoc-in [:24h :at] (- (System/currentTimeMillis) 61000))
      (is (= {:unreadable "fixture 24h"} (ask :24h)) "a stale model still answers while a newer one is computed")
      (loop [n 0] (when (and (< n 200) (< (count @computed) 2)) (Thread/sleep 10) (recur (inc n))))
      (is (= [:24h :24h] @computed) "and a newer one is asked for once it is a minute old"))
    (reset! models {})))

(deftest the-window-is-read-from-the-url
  (is (= :24h (#'server/machine-window {:query-string "window=24h"})))
  (is (= :7d (#'server/machine-window {:query-string "x=1&window=7d"})))
  (is (= :1h (#'server/machine-window {:query-string "window=never"})))
  (is (= :1h (#'server/machine-window {}))))

(deftest the-page-renders-from-the-held-model
  (let [models @#'server/machine-models]
    (reset! models {:7d {:model {:unreadable "held model"} :at (System/currentTimeMillis)}})
    (with-redefs [server/compute-machine (fn [_] (throw (ex-info "the request path computed a model" {})))]
      (let [resp (server/handle-request {:request-method :get :uri "/operations/machine" :query-string "window=7d"})]
        (is (= 200 (:status resp)))
        (is (str/includes? (str (:body resp)) "held model"))))
    (reset! models {})))
