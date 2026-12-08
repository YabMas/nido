(ns nido.libraries.murmur.replay-test
  "The replay harness (replay-is-read-only)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.replay :as replay]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)
           (java.sql DriverManager)))

(def checked (:ok (vocab/vocabulary fns/decl)))

(defn- foreign-store []
  (let [path (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/foreign.db")]
    (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))
                st (.createStatement c)]
      (.execute st "CREATE TABLE events (seq INTEGER PRIMARY KEY, stream TEXT, kind TEXT)")
      (doseq [[i s k] [[1 "a" "note"] [2 "a" "ask"] [3 "b" "note"] [4 "a" "note"]]]
        (.execute st (format "INSERT INTO events VALUES (%d, '%s', '%s')" i s k))))
    path))

(defn- sha [path]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") (Files/readAllBytes (.toPath (File. ^String path)))))))

(defn- translate [{:keys [seq stream kind]}]
  [[{:op :assert :rel :entry :key [stream seq] :row {:kind (keyword kind)}}]])

(deftest replay-steps-an-engine-over-a-store-it-cannot-write
  (let [path (foreign-store)
        before (sha path)
        r (replay/replay {:store path :query "SELECT seq, stream, kind FROM events ORDER BY seq"
                          :translate translate :vocab checked})]
    (is (= [1 2 3 4] (map :pos (:costs (:ok r)))))
    (is (every? #(and (nat-int? (:nanos %)) (nat-int? (:repaired %))) (:costs (:ok r))))
    (is (= {["a"] {:s "a" :count 3} ["b"] {:s "b" :count 1}}
           (:ok (engine/read-rel (:engine (:ok r)) :entry-count))))
    (testing "the store is byte for byte what it was"
      (is (= before (sha path)))
      (is (not (.exists (File. (str path "-wal"))))))
    (testing "a write through the harness's own read-only open mode is refused by SQLite"
      (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path)
                                                 (doto (java.util.Properties.) (.setProperty "open_mode" "1")))]
        (is (thrown? java.sql.SQLException (.execute (.createStatement c) "INSERT INTO events VALUES (9, 'z', 'note')")))))
    (testing "a path holding no database is not created"
      (let [missing (str path ".missing")]
        (is (:unopened (replay/replay {:store missing :query "SELECT 1" :translate translate :vocab checked})))
        (is (not (.exists (File. missing))))))
    (testing "a translator that throws is a failure, beside the costs of the steps before it"
      (let [r (replay/replay {:store path :query "SELECT seq, stream, kind FROM events ORDER BY seq"
                              :translate #(if (= 3 (:seq %)) (throw (ex-info "no" {})) (translate %))
                              :vocab checked})]
        (is (= :translate (:rule (:failed r))))
        (is (= [1 2] (map :pos (:costs r))))))))
