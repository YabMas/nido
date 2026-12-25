(ns nido.ui.held-test
  "A request is answered from the value held; its renewal runs beside it, one at a time, and one that
   fails or never ends costs the value nothing but its age."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.ui.held :as held]
            [nido.ui.held-fixture :as fixture]))

(use-fixtures :each fixture/with-nothing-held)

(defn- reading
  ([read] (reading read 60000))
  ([read bound-ms] {:every-ms 1000 :bound-ms bound-ms :read read}))

(deftest a-request-is-answered-while-its-reading-is-held-up
  (let [release (promise)
        r       (reading (fn [_] @release))]
    (is (= [nil {:at nil}] (held/newest :k r)) "nothing yet, and nothing waited for")
    (deliver release :first)
    (fixture/settled! :k)
    (let [[value taken] (held/newest :k r)]
      (is (= :first value))
      (is (int? (:at taken)))
      (is (false? (:old? taken)))
      (is (not (contains? taken :failed))))))

(deftest a-stale-value-answers-at-once-and-starts-one-renewal
  (let [starts  (atom [])
        release (promise)]
    (held/newest :k (reading (constantly :old)))
    (fixture/settled! :k)
    (fixture/aged! :k 5000)
    (let [r (reading (fn [prior] (swap! starts conj prior) @release :new))]
      (let [answers (mapv deref (mapv (fn [_] (future (held/newest :k r))) (range 8)))]
        (is (every? #(= :old (first %)) answers))
        (is (every? #(:old? (second %)) answers) "past twice its interval, it says it is old"))
      (deliver release true)
      (fixture/settled! :k)
      (is (= [:old] @starts) "one renewal for all of them, handed the value held")
      (is (= :new (first (held/newest :k r))))
      (is (= [:old] @starts) "and none inside the interval"))))

(deftest a-failed-renewal-keeps-the-value-and-its-time
  (let [calls (atom 0)
        fails (reading (fn [_] (swap! calls inc) (throw (ex-info "no disk" {}))))]
    (held/newest :k (reading (constantly :kept)))
    (fixture/settled! :k)
    (fixture/aged! :k 1500)
    (let [at (:at (second (held/newest :k fails)))]
      (fixture/settled! :k)
      (is (= [:kept {:at at :old? false :failed "no disk"}]
             (update (held/newest :k fails) 1 dissoc :began))
          "the failure is told though the value is not old")
      (is (= 1 @calls) "a failure is not tried again inside the interval")
      (fixture/aged! :k 1500)
      (held/newest :k fails)
      (fixture/settled! :k)
      (is (= 2 @calls) "the next request after it does")
      (testing "a renewal that succeeds clears it"
        (fixture/aged! :k 1500)
        (held/newest :k (reading (constantly :anew)))
        (fixture/settled! :k)
        (let [[value taken] (held/newest :k (reading (constantly :anew)))]
          (is (= :anew value))
          (is (not (contains? taken :failed))))))))

(deftest a-renewal-that-never-ends-fails-at-its-bound
  (let [never (promise)
        late  (promise)]
    (held/newest :k (reading (constantly :kept)))
    (fixture/settled! :k)
    (fixture/aged! :k 1500)
    (held/newest :k (reading (fn [_] (deref never) (deliver late true) :late) 20))
    (fixture/settled! :k)
    (let [[value taken] (held/newest :k (reading (constantly :unused)))]
      (is (= :kept value))
      (is (re-find #"no answer within" (:failed taken))))
    (fixture/aged! :k 1500)
    (held/newest :k (reading (constantly :after)))
    (fixture/settled! :k)
    (is (= :after (first (held/newest :k (reading (constantly :unused))))) "the reading is renewed again")
    (deliver never true)
    @late
    (Thread/sleep 50)
    (is (= :after (first (held/newest :k (reading (constantly :unused))))) "what the given-up one answers is dropped")))
