(ns tasks.nido-release-test
  (:require [clojure.test :refer [deftest is]]
            [tasks.nido-release :as release]))

(deftest the-first-tag-of-a-day-counts-one
  (is (= "release/2026-12-16-1" (release/next-tag "2026-12-16" [])))
  (is (= "release/2026-12-16-1" (release/next-tag "2026-12-16" ["release/2026-12-15-4"]))))

(deftest the-next-tag-counts-past-the-largest-of-its-day
  (is (= "release/2026-12-16-11"
         (release/next-tag "2026-12-16" ["release/2026-12-16-2" "release/2026-12-16-10"
                                         "release/2026-12-17-30" "v1.0" "release/2026-12-16-x"])))
  (let [existing ["release/2026-12-16-1" "release/2026-12-16-3"]]
    (is (not (some #{(release/next-tag "2026-12-16" existing)} existing)))))
