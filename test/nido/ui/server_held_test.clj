(ns nido.ui.server-held-test
  "The ops panel's decisions on a fire a breaker held back: Fire and Discard reach the control
   facade with the identity decoded, and a refusal is said on the panel the click came from."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.control :as control]
   [nido.session.fleet :as fleet]
   [nido.ui.server :as server]))

(defn- post [uri]
  (server/handle-request {:request-method :post :uri uri
                          :body (java.io.ByteArrayInputStream. (.getBytes "" "UTF-8"))}))

(deftest fire-and-discard-reach-the-held-record-by-its-identity
  (let [called (atom [])]
    (with-redefs [control/fire-held!    (fn [p t i] (swap! called conj [:fire p t i]) {:state :firing})
                  control/discard-held! (fn [p t i] (swap! called conj [:discard p t i]) {:state :discarded})
                  control/held-fires    (fn [] [])
                  fleet/snapshot        (fn [& _] [])]
      (let [resp (post "/ops/held/brian/watch/o%2Fr%237%40E1/fire")]
        (is (= 200 (:status resp)))
        (is (str/includes? (:body resp) "ops-panel")))
      (post "/ops/held/brian/watch/page-2%40E1/discard")
      (is (= [[:fire :brian :watch "o/r#7@E1"] [:discard :brian :watch "page-2@E1"]] @called)))))

(deftest a-refused-decision-is-said-on-the-panel
  (with-redefs [control/fire-held! (fn [_ _ _] {:refused "the breaker of brian/watch is open — clear or resume it first"})
                control/held-fires (fn [] [])
                fleet/snapshot     (fn [& _] [])]
    (is (str/includes? (:body (post "/ops/held/brian/watch/E1/fire")) "clear or resume it first"))))
