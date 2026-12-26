(ns nido.core.relocate-test
  "A core store carried to another machine (`nido.core.store/relocate!`): every path the log and
   control name under a moved directory names the new one, and a relocated key is still written in
   the log's canonical serialization, so it is the one key it names."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [nido.core.store :as store]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.client :as mclient])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-relocate-" (make-array FileAttribute 0))))

(def ^:private lower {:builder-fn rs/as-unqualified-lower-maps})

(deftest relocate-rewrites-the-log-and-control-canonically
  (let [dir (temp-dir)
        old "/Users/p/Code/brian-worktrees"
        moves {old "/nido/code/brian-worktrees" "/Users/p/Code/brian" "/nido/code/brian"}
        ;; a set whose order changes once its paths move: "/U…" sorts after "/A…", "/n…" after both
        k1 (mclient/canonical [#{(str old "/s1") "/Alpha/x"} "ws-1"])
        r1 (mclient/canonical {:worktree (str old "/s1") :note "under /Users/p/Code/brianx stays"})
        r2 (mclient/canonical {:untouched "/elsewhere"})]
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/murmur.db")})]
      (jdbc/execute! c ["CREATE TABLE murmur_change (pos INTEGER NOT NULL, idx INTEGER NOT NULL, rel TEXT NOT NULL, k TEXT NOT NULL, op TEXT NOT NULL, row TEXT, PRIMARY KEY (pos, idx))"])
      (jdbc/execute! c ["INSERT INTO murmur_change VALUES (1, 0, ':session', ?, 'assert', ?)" k1 r1])
      (jdbc/execute! c ["INSERT INTO murmur_change VALUES (2, 0, ':other', '[\"o\"]', 'assert', ?)" r2]))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/control.db")})]
      (jdbc/execute! c ["CREATE TABLE accounting (ws TEXT NOT NULL, ref TEXT NOT NULL, ended_at INTEGER NOT NULL, row TEXT NOT NULL)"])
      (jdbc/execute! c ["INSERT INTO accounting VALUES ('ws-1', 'j', 1, ?)" (pr-str {:dir "/Users/p/Code/brian/src"})]))
    (is (= {"murmur.db" {"murmur_change" 1} "control.db" {"accounting" 1}} (store/relocate! dir moves)))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/murmur.db")})]
      (let [[a b] (jdbc/execute! c ["SELECT k, row FROM murmur_change ORDER BY pos"] lower)]
        (testing "the key names the new path, in canonical form"
          (is (= [#{"/nido/code/brian-worktrees/s1" "/Alpha/x"} "ws-1"] (edn/read-string (:k a))))
          (is (= (:k a) (mclient/canonical (edn/read-string (:k a))))))
        (testing "a path inside prose under a longer name is not a move's"
          (is (= {:worktree "/nido/code/brian-worktrees/s1" :note "under /Users/p/Code/brianx stays"}
                 (edn/read-string (:row a)))))
        (is (= r2 (:row b)) "a change naming no moved path is kept byte for byte")))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/control.db")})]
      (is (= {:dir "/nido/code/brian/src"}
             (edn/read-string (:row (first (jdbc/execute! c ["SELECT row FROM accounting"] lower)))))))
    (is (= {} (store/relocate! (temp-dir) moves)) "a home with no store relocates nothing")
    (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file dir))))))

(deftest a-blob-written-before-the-move-reads-relocated
  ;; A Job's spec is a blob, kept as written: its :cwd names the old machine's worktree until the
  ;; store reads it through the moves its imports composed beside the log.
  (let [dir (temp-dir)]
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/murmur.db")})]
      (jdbc/execute! c ["CREATE TABLE murmur_change (pos INTEGER NOT NULL, idx INTEGER NOT NULL, rel TEXT NOT NULL, k TEXT NOT NULL, op TEXT NOT NULL, row TEXT, PRIMARY KEY (pos, idx))"]))
    (store/relocate! dir {"/Users/p/Code/brian-worktrees" "/mid/brian-worktrees"})
    (store/relocate! dir {"/mid" "/nido/code"})
    (testing "a second import's moves compose with the first's"
      (is (= {"/Users/p/Code/brian-worktrees" "/nido/code/brian-worktrees" "/mid" "/nido/code"}
             (edn/read-string (slurp (str dir "/relocated.edn"))))))
    (let [blobs (blob/directory (str dir "/blobs") {:root dir})
          dig   (blob/put! blobs (vocab/blob-bytes {:spec {:cwd "/Users/p/Code/brian-worktrees/s1"
                                                           :argv ["bb" "--config" "/Users/p/Code/brian-worktrees/s1/bb.edn"]
                                                           :n 3}}))
          fetch (#'store/fetcher {:blobs blobs :home dir :rehome identity :relocation (store/relocation dir)})]
      (is (= {:spec {:cwd "/nido/code/brian-worktrees/s1"
                     :argv ["bb" "--config" "/nido/code/brian-worktrees/s1/bb.edn"] :n 3}}
             (fetch dig)))
      (is (nil? (store/relocation (temp-dir))) "a store no import moved reads its blobs as written"))
    (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file dir))))))

(deftest a-row-that-names-a-moved-directory-only-as-a-url-writes-it-is-found
  (let [dir (temp-dir)]
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/control.db")})]
      (jdbc/execute! c ["CREATE TABLE accounting (row TEXT NOT NULL)"])
      (jdbc/execute! c ["INSERT INTO accounting VALUES (?)" (pr-str {:remote "file:///Users/p/my%20app"})]))
    (is (= {"control.db" {"accounting" 1}} (store/relocate! dir {"/Users/p/my app" "/nido/code/my app"})))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str dir "/control.db")})]
      (is (= {:remote "file:///nido/code/my%20app"}
             (edn/read-string (:row (first (jdbc/execute! c ["SELECT row FROM accounting"] lower)))))))
    (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file dir))))))
