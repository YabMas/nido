(ns nido.core.release-tag-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.core.release :as release]))

(defn- tree! []
  (let [d (str (fs/create-temp-dir {:prefix "release-src"}))]
    (spit (str (fs/path d "deps.edn")) "{}")
    d))

(deftest a-release-built-with-a-tag-answers-it
  (let [rel (release/record-release-facts! (tree!) "release/2026-12-16-1")]
    (is (= "release/2026-12-16-1" (release/release-tag rel)))))

(deftest a-release-built-without-a-tag-answers-nil
  (testing "no tag"
    (is (nil? (release/release-tag (release/record-release-facts! (tree!))))))
  (testing "a blank tag"
    (is (nil? (release/release-tag (release/record-release-facts! (tree!) " ")))))
  (testing "a tag recorded before is not left behind by a build with none"
    (let [d (tree!)]
      (release/record-release-facts! d "release/2026-12-16-1")
      (is (nil? (release/release-tag (release/record-release-facts! d nil)))))))

(deftest a-release-records-only-a-release-tag
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"release/<yyyy-mm-dd>-<n>"
                        (release/record-release-facts! (tree!) "v1.0"))))
