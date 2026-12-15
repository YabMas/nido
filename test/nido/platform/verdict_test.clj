(ns nido.platform.verdict-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.clutch :as clutch]
            [nido.platform.verdict :as verdict]))

(def ^:private commit "0123456789abcdef0123456789abcdef01234567")

(defn- v [verdict & {:as more}]
  (merge {:commit commit :at 1 :verdict verdict :suite {:exit 0 :wall-ms 10} :design {:exit 0}
          :failing [] :green-base nil}
         more))

(defn- in-home [f]
  (let [home (str (fs/create-temp-dir {:prefix "verdict-home"}))]
    (with-redefs [clutch/current (constantly [:legacy home])]
      (f home))))

(deftest a-recorded-verdict-is-answered-whole
  (in-home
   (fn [_]
     (is (nil? (verdict/verdict-of commit)) "none is kept yet")
     (verdict/record! (v :green))
     (is (= (v :green) (verdict/verdict-of commit))))))

(deftest a-later-verdict-replaces-the-earlier
  (in-home
   (fn [home]
     (verdict/record! (v :green))
     (verdict/record! (v :red :at 2 :suite {:exit 1 :wall-ms 5}
                         :failing [{:ns "a.b-test" :test "t" :first-failing commit}]))
     (is (= :red (:verdict (verdict/verdict-of commit))))
     (is (= 1 (count (fs/list-dir (fs/path home "verdicts")))) "one file per commit, no temp left"))))

(deftest a-prefix-or-a-bad-value-names-nothing
  (in-home
   (fn [home]
     (verdict/record! (v :green))
     (is (nil? (verdict/verdict-of (subs commit 0 12))) "a prefix names nothing")
     (testing "a value that is not a Verdict is refused, and nothing is kept"
       (is (thrown? Exception (verdict/record! (assoc (v :green) :verdict :maybe))))
       (is (thrown? Exception (verdict/record! (assoc (v :green) :commit "abc")))))
     (testing "what is kept but does not read as a Verdict is answered as none"
       (spit (str (fs/path home "verdicts" (str commit ".edn"))) "{:commit \"x\"")
       (is (nil? (verdict/verdict-of commit)))))))
