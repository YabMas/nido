(ns nido.libraries.murmur.parse-test
  "The parse service: bounded by bytes in memory, least recently read evicted; a parse kept on disk
   is read back, not parsed again, under the same parser's hash and never under another's; reads are
   counted under the relation the engine repairs, an undeclared one apart."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.parse :as parse]
            [nido.libraries.murmur.trace :as trace]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- tmp [] (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/parse.db"))

(deftest memory-is-bounded-by-bytes
  (let [svc (parse/service 2000)
        calls (atom 0)
        p (fn [d] (parse/parsed svc :k d #(do (swap! calls inc) {:d d :body (apply str (repeat 300 "x"))})))]
    (doseq [d (range 10)] (p d))
    (is (<= (:charged-bytes (parse/metrics svc)) 2000))
    (is (pos? (:evictions (parse/metrics svc))))
    (testing "a hit is never parsed again; an evicted entry is"
      (p 9) (is (= 10 @calls))
      (p 0) (is (= 11 @calls)))))

(deftest a-parse-on-disk-is-read-back-under-its-parser-alone
  (let [path (tmp)
        calls (atom 0)
        mk (fn [parser] (parse/service 100000 {:disk path :parser parser}))
        p (fn [svc] (parse/parsed svc :k "d1" #(do (swap! calls inc) {:v 1})))]
    (let [a (mk "p1")] (p a) (parse/close-service! a))
    (testing "a restarted service reads it back from disk"
      (let [b (mk "p1")]
        (is (= {:v 1} (p b)))
        (is (= 1 @calls))
        (is (= 1 (:disk-hits (parse/metrics b))))
        (parse/close-service! b)))
    (testing "a changed parser never reads the old parse"
      (let [c (mk "p2")]
        (p c)
        (is (= 2 @calls))
        (parse/close-service! c)))
    (testing "emptying memory keeps the disk"
      (let [d (mk "p1")]
        (p d) (parse/empty! d) (p d)
        (is (= 2 @calls))
        (parse/close-service! d)))))

(deftest a-parse-is-kept-on-disk-or-refused
  (let [path (tmp)
        calls (atom 0)
        p (fn [svc d v] (parse/parsed svc :k d #(do (swap! calls inc) v)))]
    (testing "a parse is one value, held alike, parsed or read back"
      (let [a (parse/service 100000 {:disk path})
            parsed (p a "d1" {:xs (map inc [1 2]) :by (sorted-map :b 1 :a 2)})]
        (parse/empty! a)
        (let [back (p a "d1" nil)]
          (is (= parsed back))
          (is (= (type (:by parsed)) (type (:by back))))
          (is (= 1 @calls)))
        (testing "one that does not read back is refused, never kept in memory alone"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not read back" (p a "d2" {:f inc})))
          (is (= 1 (:entries (parse/metrics a)))))
        (parse/close-service! a)))))

(deftest reads-are-counted-under-the-relation-repaired
  (let [svc (parse/declare-readers! (parse/service 100000) [:a])]
    (binding [engine/*repairing* :a] (parse/parsed svc :k "x" (constantly 1)))
    (binding [engine/*repairing* :b] (parse/parsed svc :k "y" (constantly 2)))
    (parse/parsed svc :k "z" (constantly 3))
    (let [m (parse/metrics svc)]
      (is (= {:b 1} (:undeclared m)))
      (is (= 1 (get-in m [:by-rel :a :misses])))
      (is (= {:misses 1} (:outside-repair m))))))

(def ^:dynamic *svc* nil)
(defn parsed-rows [{:keys [g]} {:keys [n]}]
  [{:g g :total (reduce + (map #(parse/parsed *svc* :k (:d %) (constantly 1)) (vals n)))}])

(deftest every-computation-of-a-group-counts-its-reads-under-its-relation
  (let [v (:ok (vocab/vocabulary {:base {:n {:key [:g :i] :attrs {:g :string :i :int :d :string}}}
                                  :derived {:parsed {:group [:g] :key [:g] :fn `parsed-rows
                                                     :reads {:n {:rel :n :bounded 10}}}}}))
        lg (log/in-memory v)
        counted (fn [f]
                  (binding [*svc* (parse/service 100000)]
                    (f)
                    (let [m (parse/metrics *svc*)]
                      (is (= {} (:outside-repair m)))
                      (is (pos? (reduce + (vals (dissoc (get-in m [:by-rel :parsed]) :bytes)))))
                      (is (pos? (get-in m [:undeclared :parsed] 0)) "an undeclared reader is seen"))))
        eager (engine/engine {:log lg :vocab v})]
    (log/append! lg [{:op :assert :rel :n :key ["a" 1] :row {:d "x"}}])
    (testing "a step" (counted #(is (:ok (engine/step! eager)))))
    (testing "an explanation" (counted #(trace/explain eager :parsed ["a"])))
    (testing "a lazy read"
      (let [e (engine/engine {:log lg :vocab v :policies {:parsed {:policy :lazy}}})]
        (binding [*svc* (parse/service 1000)] (engine/step! e))
        (counted #(is (= 1 (count (:ok (engine/read-rel e :parsed))))))
        (testing "and the relation filled whole, once maintained"
          (counted #(engine/engine {:log lg :vocab v :state (:state (engine/value e))})))))))
