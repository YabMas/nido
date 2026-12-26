(ns nido.core.follower-test
  "A follower against a socket that says what a test has it say: when it goes on from what it holds,
   when it has the whole sent again, and what it says of itself meanwhile."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.follower :as follower]
            [nido.core.policy :as policy]
            [nido.libraries.murmur.client :as murmur])
  (:import (java.net StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio ByteBuffer)
           (java.nio.channels Channels ServerSocketChannel)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(defn- eventually [f]
  (let [until (+ (System/currentTimeMillis) 20000)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) until) (Thread/sleep 10) (recur))))))

(defn- whole [pos rows] {:type :snapshot :pos pos :rows rows :digest (murmur/digest rows)})

(defn- held [x] (dissoc (follower/held x) :wrong :at))

(def ^:private current {:state :current})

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
      (is (eventually #(= {:pos 3 :rows {["a"] a} :standing current} (held follower))))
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
      (is (eventually #(= {:pos 4 :rows {["a"] b} :standing current} (held follower)))))))

(deftest one-cut-off-is-not-current-until-it-is-answered-again
  (let [answer (promise) follow api/follow n (atom 0)]
    (with-redefs [api/follow (fn [& args] (when (= 2 (swap! n inc)) (deref answer 20000 nil)) (apply follow args))]
      (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :cut-off :resume-from 3}]}}
                  {:ok {:life "1" :resumed? true}}]
        (fn [{:keys [follower]}]
          (is (eventually #(= 2 @n)))
          (is (= {:pos 3 :rows {["a"] a} :standing {:state :unanswered}} (held follower)))
          (is (int? (:at (follower/held follower))) "and since when")
          (deliver answer true)
          (is (eventually #(= current (:standing (held follower))))))))))

(defn- with-ended
  "Call `(f follower asked)` with a follower of a socket whose n-th connection is sent the n-th of
   `texts` and is then ended, as a core that is killed ends it, or, the last, kept."
  [texts f]
  (let [sock (str "/tmp/nido-ended-" (System/nanoTime) ".sock")
        asked (atom []) kept (atom nil)
        srv (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
              (.bind (UnixDomainSocketAddress/of ^String sock)))]
    (future
      (doseq [[i text] (map-indexed vector texts)]
        (let [ch (.accept srv)]
          (swap! asked conj (:from (edn/read-string (.readLine (io/reader (Channels/newInputStream ch))))))
          (let [out (ByteBuffer/wrap (.getBytes ^String text "UTF-8"))]
            (while (.hasRemaining out) (.write ch out)))
          (if (= (inc i) (count texts)) (reset! kept ch) (.close ch)))))
    (with-redefs [follower/retry-ms 20]
      (let [x (follower/follow! {:socket (constantly sock) :rel :r :where {} :on-change (constantly nil)})]
        (try (f x asked)
             (finally (follower/stop! x) (some-> @kept .close) (.close srv) (io/delete-file sock true)))))))

(deftest a-connection-that-ends-within-a-message-says-nothing-of-the-rows
  (let [line  #(str (pr-str %) "\n")
        large (whole 3 (into {} (for [n (range 2000)] [[n] {:k n :says "a row — of many"}])))
        cut   #(subs % 0 (quot (count %) 2))
        life  (line {:following "1" :resumed? false})]
    (testing "within the first whole"
      (with-ended [(str life (cut (line large))) (str life (line large))]
        (fn [x asked]
          (is (eventually #(= current (:standing (held x)))))
          (is (= (select-keys large [:pos :rows]) (select-keys (held x) [:pos :rows])))
          (is (nil? (:wrong (follower/held x))) "no rows were found wrong")
          (is (every? (comp nil? :wrong) @asked) "and the core is told of none"))))
    (testing "within a later one, and within the answer, with rows held"
      (with-ended [(str life (line (whole 3 {["a"] a})) (cut (line large))) (cut life) (line {:following "1" :resumed? true})]
        (fn [x asked]
          (is (eventually #(and (= 3 (count @asked)) (= current (:standing (held x))))))
          (is (= {:pos 3 :rows {["a"] a} :standing current} (held x)))
          (is (nil? (:wrong (follower/held x))))
          (is (= [{:life "1" :pos 3} {:life "1" :pos 3}] (rest @asked)) "it goes on from what it holds"))))))

(deftest a-connection-that-ends-before-the-whole-it-promised-has-the-whole-asked-for-again
  (let [line     #(str (pr-str %) "\n")
        held-one (str (line {:following "1" :resumed? false}) (line (whole 3 {["a"] a})))
        promised (line {:following "2" :resumed? false})
        new      (line (whole 3 {["b"] b}))]
    (doseq [[what first-text] {"rows of another life" held-one
                               "rows found wrong"     (str held-one (line {:type :digest :pos 3 :digest "another"}))}
            [where ended]     {"before the whole" promised
                               "within the whole" (str promised (subs new 0 (quot (count new) 2)))}]
      (testing (str what ", ended " where)
        (with-ended [first-text ended (str promised new)]
          (fn [x asked]
            (is (eventually #(= {:pos 3 :rows {["b"] b} :standing current} (held x))))
            (is (= 3 (count @asked)))
            (is (nil? (last @asked)) "it goes on from nothing, and says once that rows were wrong")))))))

(deftest rows-that-are-not-the-core-s-are-sent-again
  (doseq [[what bad] {"a digest they do not give" {:type :digest :pos 3 :digest "another"}
                      "a message that does not read" {:type :delta :pos 4}}]
    (testing what
      (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) bad]}}
                  {:ok {:life "1" :resumed? false :first [(whole 3 {["b"] b})]}}]
        (fn [{:keys [asked follower]}]
          (is (eventually #(= {:pos 3 :rows {["b"] b} :standing current} (held follower))))
          (is (= [false true] (map (comp some? :wrong last) @asked)) "the whole is asked for, and the core told why")
          (is (= 1 (:n (:wrong (follower/held follower)))) "and it is said here too"))))))

(deftest rows-found-wrong-once-are-told-the-core-once
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :digest :pos 3 :digest "another"}]}}
              {:failed {:rel :r :rule :unavailable :why "no engine runs"}}
              {:failed {:rel :r :rule :unavailable :why "no engine runs" :standing {:state :starting}}}
              {:failed {:rel :r :rule :unavailable :why "no engine runs" :standing {:state :starting}}}
              {:ok {:life "2" :resumed? false :first [(whole 3 {["b"] b})]}}]
    (fn [{:keys [asked follower]}]
      (is (eventually #(= {:pos 3 :rows {["b"] b} :standing current} (held follower))))
      (is (= [false true true false false] (map (comp some? :wrong last) @asked))
          "again where no engine was there to count it, and not once one has, though it refuses")
      (is (= 1 (:n (:wrong (follower/held follower))))))))

(deftest what-it-held-stands-while-the-core-cannot-tell-it-more
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :cut-off :resume-from 3}]}}
              {:failed {:rel :r :rule :unavailable :why "no engine runs" :standing {:state :making :done 40}}}]
    (fn [{:keys [asked follower]}]
      (is (eventually #(= {:pos 3 :rows {["a"] a} :standing {:state :making :done 40}} (held follower))))
      (is (eventually #(< 3 (count @asked))) "and it asks again"))))

(deftest rows-wrong-again-and-again-are-sent-again-ever-more-slowly
  (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :digest :pos 3 :digest "another"}]}}]
    (fn [{:keys [asked follower]}]
      (let [from (System/currentTimeMillis)]
        (is (eventually #(<= 8 (count @asked))))
        ;; 20 and 40 ms, then 60 before each
        (is (<= 300 (- (System/currentTimeMillis) from)) "none sooner than the bound says")
        (is (<= 7 (:n (:wrong (follower/held follower)))))))))

(deftest a-row-that-does-not-arrive-as-sent-is-asked-for-so-often-and-said-to-be-wrong
  ;; it prints as a number that reads back as another row
  (let [odd {:k "o" :n (symbol "1N")} arrived {:k "o" :n 1N}
        rows {["a"] a ["o"] odd}
        tries (policy/of [:follower :whole-tries])
        wrong? #(= :wrong (:state (:standing (held %))))]
    (is (not= (murmur/digest {["o"] odd}) (murmur/digest {["o"] arrived})) "what makes the case")
    (with-said [{:ok {:life "1" :resumed? false :first [(whole 3 rows)]}}]
      (fn [{:keys [asked follower say! told]}]
        (is (eventually #(= {["a"] a ["o"] arrived} (:rows (held follower)))) "the last one is held")
        (is (= {:state :wrong :why "the rows held were not the core's"} (:standing (held follower))) "as wrong, and why")
        (is (= tries (count @asked)))
        (say! {:type :delta :pos 4 :delta {["b"] {:op :added :after b}}})
        (say! {:type :digest :pos 4 :digest (murmur/digest (assoc rows ["b"] b))})
        (say! {:type :progress :pos 5})
        (is (eventually #(= 5 (:pos (held follower)))))
        (is (= {["a"] a ["b"] b ["o"] arrived} (:rows (held follower))) "changed as the core tells")
        (is (wrong? follower))
        (is (= tries (count @asked)) "no other is asked for")
        (is (= tries (:n (:wrong (follower/held follower)))))
        (testing "until a digest of the core's agrees"
          (say! {:type :delta :pos 6 :delta {["o"] {:op :removed :before odd}}})
          (is (eventually #(= 6 (:pos (held follower)))))
          (is (wrong? follower) "which a change alone does not say")
          (let [n @told]
            (say! {:type :digest :pos 6 :digest (murmur/digest {["a"] a ["b"] b})})
            (is (eventually #(= {:pos 6 :rows {["a"] a ["b"] b} :standing current} (held follower))))
            (is (= (inc n) @told)))
          (is (= tries (count @asked))))))))

(deftest only-wholes-that-did-not-arrive-as-sent-count-toward-asking-for-no-other
  (let [tries (policy/of [:follower :whole-tries])
        odd   {:ok {:life "1" :resumed? false :first [(whole 3 {["o"] {:k "o" :n (symbol "1N")}})]}}
        other {:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :digest :pos 3 :digest "another"}]}}
        good  {:ok {:life "1" :resumed? false :first [(whole 3 {["b"] b})]}}]
    (testing "rows a digest found wrong are none of them"
      (with-said [other other odd]
        (fn [{:keys [asked follower]}]
          (is (eventually #(= {["o"] {:k "o" :n 1N}} (:rows (held follower)))))
          (is (= (+ 2 tries) (count @asked))))))
    (testing "however many, one whole that did not arrive as sent has another asked for"
      (with-said (conj (vec (repeat tries other)) odd good)
        (fn [{:keys [asked follower]}]
          (is (eventually #(= {:pos 3 :rows {["b"] b} :standing current} (held follower))))
          (is (= (+ 2 tries) (count @asked))))))
    (testing "and one that did arrive starts the count again"
      (with-said (-> (vec (repeat (dec tries) odd)) (conj other) (into (repeat (dec tries) odd)) (conj good))
        (fn [{:keys [asked follower]}]
          (is (eventually #(= {:pos 3 :rows {["b"] b} :standing current} (held follower))))
          (is (= (* 2 tries) (count @asked))))))))

(deftest a-whole-sent-to-one-that-holds-wrong-rows-replaces-them
  (let [odd (fn [pos k] (whole pos {[k] {:k k :n (symbol "1N")}}))]
    (with-said [{:ok {:life "1" :resumed? false :first [(odd 3 "o")]}}]
      (fn [{:keys [asked follower say!]}]
        (is (eventually #(= {["o"] {:k "o" :n 1N}} (:rows (held follower)))))
        (let [n (count @asked)]
          (say! (odd 4 "p"))
          (is (eventually #(= {["p"] {:k "p" :n 1N}} (:rows (held follower)))))
          (is (= :wrong (:state (:standing (held follower)))))
          (say! (whole 5 {["b"] b}))
          (is (eventually #(= {:pos 5 :rows {["b"] b} :standing current} (held follower)))
              "one that arrives as sent has a digest that agrees")
          (is (= n (count @asked))))))))

(deftest it-tells-apart-why-its-rows-are-not-current
  (let [unserved (fn [m] {:failed (merge {:rel :r :rule :unavailable :why "no engine runs"} m)})
        first-whole {:ok {:life "1" :resumed? false :first [(whole 3 {["a"] a}) {:type :cut-off :resume-from 3}]}}]
    (testing "what the core says of it, or that it serves no such rows"
      (doseq [[answer standing] [[(unserved {:standing {:state :failed :why "it broke" :at 5}}) {:state :failed :why "it broke" :at 5}]
                                 [(unserved {}) {:state :refused :why "no engine runs"}]]]
        (with-said [first-whole answer]
          (fn [{:keys [follower]}]
            (is (eventually #(= standing (:standing (held follower)))))
            (is (int? (:at (follower/held follower))) "and when they last were")))))
    (testing "a core that does not answer"
      (with-redefs [follower/retry-ms 20]
        (let [x (follower/follow! {:socket (constantly "/tmp/nido-nobody.sock") :rel :r :where {}})]
          (try (is (eventually #(= {:pos 0 :rows {} :standing {:state :unanswered} :at nil :wrong nil} (follower/held x))) "never current: no time")
               (finally (follower/stop! x))))))))

(deftest rows-behind-a-commit-are-not-current-until-it-is-in-them
  (let [late (atom nil)]
    (with-redefs [api/look-ms 10]
      (with-said [{:ok {:life "1" :resumed? false :overdue #(deref late) :first [(whole 3 {["a"] a})]}}]
        (fn [{:keys [follower say! told]}]
          (is (eventually #(= current (:standing (held follower)))))
          (reset! late {:state :behind :since 1000 :pos 6})
          (is (eventually #(= {:state :behind :since 1000} (:standing (held follower)))) "told of it though nothing changes")
          (is (= 1000 (:at (follower/held follower))))
          (let [n @told]
            (reset! late nil)
            (say! {:type :progress :pos 5})
            (is (eventually #(= 5 (:pos (held follower)))))
            (is (= [{:state :behind :since 1000} n] [(:standing (held follower)) @told]) "a step on the way")
            (say! {:type :progress :pos 6})
            (is (eventually #(= current (:standing (held follower)))))
            (is (nil? (:at (follower/held follower))))
            (is (= (inc n) @told))))))))
