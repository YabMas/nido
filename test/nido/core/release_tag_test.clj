(ns nido.core.release-tag-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.core.release :as release]))

(defn- from! []
  (let [d (str (fs/create-temp-dir {:prefix "release-from"}))]
    (spit (str (fs/path d "deps.edn")) "{}")
    d))

(deftest a-release-installed-with-a-tag-answers-it
  (let [ps  (release/paths (str (fs/create-temp-dir {:prefix "release-home"})))
        rel (release/install-release! ps (from!) "r1" "abc123" "release/2026-12-16-1")]
    (is (= "release/2026-12-16-1" (release/release-tag rel)))
    (is (= "abc123" (release/release-base rel)))))

(deftest a-release-installed-without-a-tag-answers-nil
  (let [ps (release/paths (str (fs/create-temp-dir {:prefix "release-home"})))]
    (testing "a base and no tag"
      (is (nil? (release/release-tag (release/install-release! ps (from!) "r1" "abc123")))))
    (testing "neither"
      (is (nil? (release/release-tag (release/install-release! ps (from!) "r2")))))
    (testing "a blank tag"
      (is (nil? (release/release-tag (release/install-release! ps (from!) "r3" "abc123" " ")))))))
