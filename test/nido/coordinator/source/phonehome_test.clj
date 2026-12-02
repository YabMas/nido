(ns nido.coordinator.source.phonehome-test
  (:require
   [clojure.test :refer [deftest is]]
   [nido.coordinator.source.phonehome :as src]
   [nido.platform.phonehome :as phonehome]))

(deftest each-pending-message-is-emitted-then-acknowledged-with-its-kind-as-a-string
  (let [log (atom [])]
    (with-redefs [phonehome/pending (constantly [{:id "1" :kind :defect :body {:cause "c"} :origin "brian" :sent-at "t"}
                                                 {:id "2" :kind :daily-report :body "[]" :origin "brian" :sent-at "t"}])
                  phonehome/ack!    (fn [id] (swap! log conj [:ack id]))]
      (let [state (src/poll-once! {:type :phonehome} #(swap! log conj [:emit %]))
            emitted (keep (fn [[k v]] (when (= :emit k) v)) @log)]
        (is (= ["defect" "daily-report"] (map :kind emitted)) "the built-in triggers filter on it")
        (is (= "{:cause \"c\"}" (:body (first emitted))) "a body that is not text travels as EDN")
        (is (= [:emit :ack :emit :ack] (map first @log)) "each is acknowledged only after its emit")
        (is (= ["1" "2"] (:received state)))))))

(deftest a-crash-between-emit-and-acknowledge-emits-again
  (let [emitted (atom [])
        acked   (atom #{})
        msgs    [{:id "1" :kind :defect :body "b" :origin "brian" :sent-at "t"}]]
    (with-redefs [phonehome/pending (fn [] (remove #(@acked (:id %)) msgs))
                  phonehome/ack!    (fn [_] (throw (ex-info "crash" {})))]
      (is (thrown? clojure.lang.ExceptionInfo (src/poll-once! {:type :phonehome} #(swap! emitted conj %)))))
    (with-redefs [phonehome/pending (fn [] (remove #(@acked (:id %)) msgs))
                  phonehome/ack!    (fn [id] (swap! acked conj id))]
      (src/poll-once! {:type :phonehome} #(swap! emitted conj %))
      (is (= ["1" "1"] (map :id @emitted)) "the message is not lost; the second emit carries the same id")
      (is (= #{"1"} @acked)))))
