(ns nido.core.follower-test
  "A follower against a socket that says what a test has it say: when it goes on from what it holds,
   when it has the whole sent again, and what it says of itself meanwhile."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.follower :as follower]
            [nido.core.policy :as policy]
            [nido.libraries.murmur.client :as murmur])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(defn- eventually [f]
  (let [until (+ (System/currentTimeMillis) 20000)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) until) (Thread/sleep 10) (recur))))))

(defn- whole [pos rows] {:type :snapshot :pos pos :rows rows :digest (murmur/digest rows)})

(defn- held [x] (dissoc (follower/held x) :wrong))

(def ^:private a {:k "a" :n 1})
(def ^:private b {:k "b" :n 2})

(defn- with-said
  "Call `(f {:asked :follower :say! :told})` with a follower of a socket whose n-th connection is answered
   the n-th of `answers`, what `:follow` answers but for :next: `say!` a message on the newest."
  [answers f]
  (let [sock (str "/tmp/nido-follow-" (System/nanoTime) ".sock")
        asked (atom []) queue (atom nil) told (atom 0)
        srv (api/serve! {:socket sock
                         :open-session
                         (fn []
                           {:close (fn [])
                            :follow (fn [rel where from]
                                      (let [n (count (swap! asked conj [rel where from]))
                                            q (reset! queue (LinkedBlockingQueue.))
                                            {:keys [ok] :as answer} (nth answers (dec n) (last answers))]
                                        (doseq [m (:first ok)] (.put q m))
                                        (if ok
                                          {:ok (assoc (dissoc ok :first) :close (fn [])
                                                      :next #(.poll ^LinkedBlockingQueue q (long %) TimeUnit/MILLISECONDS))}
                                          answer)))})})]
    (with-redefs [follower/retry-ms 20
                  policy/table (assoc-in policy/table [:follower :whole-again] {:base-ms 20 :max-ms 60 :max-doublings 6})]
      (let [x (follower/follow! {:socket (constantly sock) :rel :r :where {:k "a"} :on-change #(swap! told inc)})]
        (try (f {:asked asked :follower x :told told :say! #(.put ^LinkedBlockingQueue @queue %)})
             (finally (follower/stop! x) (api/close! srv)))))))

(deftest it-holds-the-whole-and-then-each-change
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a})]}}]
    (fn [{:keys [asked follower say! told]}]
      (is (eventually #(= {:pos 3 :rows {["a"] a} :current? true :why nil} (held follower))))
      (is (= [[:r {:k "a"} nil]] @asked))
      (say! {:type :delta :pos 4 :delta {["b"] {:op :added :after b}}})
      (say! {:type :digest :pos 4 :digest (murmur/digest {["a"] a ["b"] b})})
      (is (eventually #(= {["a"] a ["b"] b} (:rows (held follower)))))
      (let [n @told]
        (say! {:type :progress :pos 5})
        (is (eventually #(= 5 (:pos (held follower)))))
        (is (= n @told) "a position alone is no change")
        (is (= 1 (count @asked)))))))

(deftest one-cut-off-goes-on-from-what-it-holds
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :cut-off :resume-from 9}]}}
              {:ok {:life "1" :resumed? true}}]
    (fn [{:keys [asked follower say!]}]
      (is (eventually #(= 2 (count @asked))))
      (is (= {:life "1" :pos 3} (last (second @asked))) "its own position, not the one it was cut off at")
      (say! {:type :delta :pos 4 :delta {["a"] {:op :changed :change [a b]}}})
      (is (eventually #(= {:pos 4 :rows {["a"] b} :current? true :why nil} (held follower)))))))

(deftest rows-that-are-not-the-core-s-are-sent-again
  (doseq [[what bad] {"a digest they do not give" {:type :digest :pos 3 :digest "another"}
                      "a message that does not read" {:type :delta :pos 4}}]
    (testing what
      (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) bad]}}
                  {:ok {:life "1" :resumed? false :first [(whole 3 {["b"] b})]}}]
        (fn [{:keys [asked follower]}]
          (is (eventually #(= {:pos 3 :rows {["b"] b} :current? true :why nil} (held follower))))
          (is (= [false true] (map (comp some? :wrong last) @asked)) "the whole is asked for, and the core told why")
          (is (= 1 (:n (:wrong (follower/held follower)))) "and it is said here too"))))))

(deftest what-it-held-stands-while-the-core-cannot-tell-it-more
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :cut-off :resume-from 3}]}}
              {:failed {:rel :r :rule :unavailable :why "no engine runs"}}]
    (fn [{:keys [asked follower]}]
      (is (eventually #(= {:pos 3 :rows {["a"] a} :current? false :why "no engine runs"} (held follower))))
      (is (eventually #(< 3 (count @asked))) "and it asks again"))))

(deftest rows-wrong-again-and-again-are-sent-again-ever-more-slowly
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :digest :pos 3 :digest "another"}]}}]
    (fn [{:keys [asked follower]}]
      (let [from (System/currentTimeMillis)]
        (is (eventually #(<= 8 (count @asked))))
        ;; 20 and 40 ms, then 60 before each
        (is (<= 300 (- (System/currentTimeMillis) from)) "none sooner than the bound says")
        (is (<= 7 (:n (:wrong (follower/held follower)))))))))
