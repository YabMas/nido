(ns nido.libraries.murmur.client-test
  "client-is-portable: the subscription client runs under babashka, as this suite does, over the
   messages a JVM engine served — `client_fixture.edn`, which the JVM suite's serve test holds
   equal to what the engine serves now — and reaches the server's view and digest."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.client :as client]))

(def fixture (edn/read-string (slurp (io/resource "nido/libraries/murmur/client_fixture.edn"))))

(defn- apply-all [view msgs]
  (reduce (fn [v m] (let [r (client/apply-message v m)] (if (:ok r) (:ok r) (reduced r)))) view msgs))

(deftest applying-a-jvm-subscription-reaches-the-servers-view
  (is (some? (System/getProperty "babashka.version")) "this suite runs under babashka")
  (let [view (apply-all {:pos 0 :rows {}} (:messages fixture))]
    (is (= (:view fixture) view))
    (is (= (:digest fixture) (client/digest (:rows view))) "the digest the server computed")))

(deftest messages-the-client-refuses-or-resyncs-on
  (let [v {:pos 3 :rows {["a"] {:s "a"}}}]
    (is (:malformed (client/apply-message v {:type :delta :pos 4})))
    (is (:malformed (client/apply-message v {:type :delta :pos 4 :delta {["a"] {:op :added}}})))
    (is (:malformed (client/apply-message v {:type :nope})))
    (is (= {:resync :cut-off :from 2} (client/apply-message v {:type :cut-off :resume-from 2})))
    (is (= {:resync :digest-mismatch :from :now} (client/apply-message v {:type :digest :pos 3 :digest "x"})))
    (is (= {:ok v} (client/apply-message v {:type :delta :pos 3 :delta {["a"] {:op :removed :before {:s "a"}}}}))
        "a delta the view already reflects changes nothing")
    (testing "the digest is independent of the order a map was built in"
      (is (= (client/digest {[1] {:a 1 :b 2} [2] {:c #{3 1 2}}})
             (client/digest (into {} (reverse [[[2] {:c #{2 3 1}}] [[1] {:b 2 :a 1}]]))))))
    (testing "numbers equal as values serialize alike, and unequal ones apart"
      (doseq [[a b] [[1 1N] [1 (biginteger 1)] [1.0M 1.00M] [0.0 -0.0] [{[1] {:n 2}} {[1N] {:n 2N}}]]]
        (is (= a b))
        (is (= (client/canonical a) (client/canonical b)) (str (pr-str a) " and " (pr-str b))))
      (doseq [[a b] [[1 1.0] [1 1M] [1.0 1M] [(float 1.1) 1.1] [1 "1"]]]
        (is (not= a b))
        (is (not= (client/canonical a) (client/canonical b)) (str (pr-str a) " and " (pr-str b)))))))

(deftest representable-is-the-round-trip
  (testing "values whose canonical EDN reads back = to them, and writes the same again"
    (doseq [x [nil true "s" :k :ns/k 'sym \a 1 1N 3/4 1.25M 1.5 ##Inf #uuid "00000000-0000-0000-0000-000000000001"
               {:a [1 #{2 "x"}] "b" {:c nil}} '(1 2)]]
      (is (client/representable? x) (pr-str x))))
  (testing "values the round trip does not give back, whatever their type"
    (doseq [x [(symbol "nil") (symbol "true") (keyword "a b") (symbol "a b") ##NaN {:n ##NaN} [(keyword "x y")]]]
      (is (not (client/representable? x)) (pr-str x)))))
