(ns nido.coordinator.source.registry-test
  (:require
   [clojure.test :refer [deftest is]]
   [nido.coordinator.source.registry :as sources]))

(defn- reset-registry! [] (reset! (var-get #'nido.coordinator.source.registry/!registry) {}))

(deftest register-and-lookup-round-trip
  (reset-registry!)
  (sources/register-source! {:type    :test-src
                             :schema  [:map [:foo string?]]
                             :events  [:map [:bar string?]]
                             :start!  (fn [_ _] {:stop! (fn [])})})
  (let [src (sources/lookup :test-src)]
    (is (= [:map [:foo string?]] (:schema src)))
    (is (= [:map [:bar string?]] (:events src)))
    (is (fn? (:start! src)))))

(deftest lookup-nil-for-unknown
  (reset-registry!)
  (is (nil? (sources/lookup :no-such-source))))

(deftest config-hash-is-deterministic
  (is (= (sources/config-hash {:database "abc" :view "v" :poll "5m"})
         (sources/config-hash {:poll "5m" :view "v" :database "abc"}))))

(deftest config-hash-strips-type
  (is (= (sources/config-hash {:database "abc" :poll "5m"})
         (sources/config-hash {:type :notion-view :database "abc" :poll "5m"}))))

(deftest config-hash-differs-for-different-configs
  (is (not= (sources/config-hash {:database "a"})
            (sources/config-hash {:database "b"}))))

(deftest config-hash-is-12-hex-chars
  (is (re-matches #"[0-9a-f]{12}" (sources/config-hash {:database "abc"}))))

(deftest two-source-types-configured-alike-keep-a-state-each
  ;; A :github and a :notion-pages instance of one project polling alike: GitHub's auth refusal
  ;; opens GitHub's breaker only, and each keeps its own state.
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [gh {:type :github :project :brian :poll "5m"}
              np {:type :notion-pages :project :brian :poll "5m"}
              p1 (sources/poller gh (fn [_] {:result {:error :auth} :state {:merged-cursor "c"}}) {:manual? true})
              p2 (sources/poller np (fn [_] {:result :ok :state {:pages {"P" {}}}}) {:manual? true})]
          ((:poll-now! p1))
          ((:poll-now! p2))
          (let [gs (nido.coordinator.source.state/read-state (sources/state-key gh))
                ns (nido.coordinator.source.state/read-state (sources/state-key np))]
            (is (= :open (:breaker gs)))
            (is (nil? (:breaker ns)) "the Notion pages poller's breaker is not GitHub's")
            (is (= "c" (:merged-cursor gs)))
            (is (nil? (:merged-cursor ns)) "nor its cursor"))))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest a-state-kept-under-the-untyped-key-is-carried-over
  (let [tmp (babashka.fs/create-temp-dir)]
    (try
      (with-redefs [nido.platform.core/nido-root (constantly (str tmp))]
        (nido.coordinator.record.state/ensure-dirs!)
        (let [sc {:type :slack-channel :project :brian :channel "C1"}]
          (nido.coordinator.source.state/write-state! (sources/config-hash sc) {:type :slack-channel :last-seen-ts "1.0"})
          (is (= (sources/state-key sc) (sources/adopt-state! sc)))
          (is (= "1.0" (:last-seen-ts (nido.coordinator.source.state/read-state (sources/state-key sc)))))))
      (finally (babashka.fs/delete-tree tmp)))))
