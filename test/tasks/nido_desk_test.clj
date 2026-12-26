(ns tasks.nido-desk-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [tasks.nido-desk :as nido-desk]))

(deftest a-desk-launch-agent-runs-babashka-itself-never-a-version-managers-shim
  (fs/with-temp-dir [d {}]
    (let [real    (fs/path d "cellar" "bb")
          manager (fs/path d "bin" "mise")
          shim    (fs/path d "shims" "bb")
          link    (fs/path d "bin" "bb")]
      (run! #(fs/create-dirs (fs/parent %)) [real manager shim])
      (spit (str real) "") (spit (str manager) "")
      (fs/create-sym-link shim manager)
      (fs/create-sym-link link real)
      (testing "a shim first on PATH is passed over for the bb after it"
        (is (= (str link) (nido-desk/real-bb [(str shim) (str link)]))))
      (testing "babashka itself first is taken as it is named"
        (is (= (str real) (nido-desk/real-bb [(str real) (str shim)]))))
      (testing "only a shim on PATH: none"
        (is (nil? (nido-desk/real-bb [(str shim)])))))))
