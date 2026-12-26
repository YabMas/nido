(ns nido.libraries.murmur.parse-drill
  "The other process of `parse-test`, on the same file of parses: `parse` parses the blobs 0 to n - 1
   and prints how many it had to parse; `hold` takes the file's one write lock, says so, and keeps it
   until its input ends or it is killed."
  (:require [nido.libraries.murmur.parse :as parse])
  (:import (java.sql DriverManager)))

(defn parse-of [i] {:blob i :body (apply str (repeat 200 (char (+ 97 (mod i 26)))))})

(defn parse-all!
  "Parse the blobs 0 to `n` - 1 through a service on `path`: {:values :parsed}, what each answered and
   how many were not kept yet."
  [path n]
  (let [svc (parse/service 1000 {:disk path}) parsed (atom 0)]
    (try {:values (mapv (fn [i] (parse/parsed svc :k (str i) #(do (swap! parsed inc) (parse-of i)))) (range n))
          :parsed @parsed}
         (finally (parse/close-service! svc)))))

(defn -main [how path n]
  (case how
    "parse" (do (println "ready") (flush) (read-line)
                (let [n (parse-long n) {:keys [values parsed]} (parse-all! path n)]
                  (println (if (= values (mapv parse-of (range n))) "right" "wrong") parsed)))
    "hold"  (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path)) st (.createStatement c)]
              (.execute st "BEGIN IMMEDIATE")
              (println "holding")
              (flush)
              (read-line)
              (.execute st "ROLLBACK")))
  (flush)
  (System/exit 0))
