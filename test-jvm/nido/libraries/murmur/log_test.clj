(ns nido.libraries.murmur.log-test
  "The log and blobs (log-is-the-only-essential-state), and netting a transaction by key
   (changes-net-by-key)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.vocab :as vocab]
            [nido.libraries.murmur.zset :as zset])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.sql DriverManager SQLException)))

(def checked (:ok (vocab/vocabulary (assoc-in fns/decl [:base :doc] {:key [:id] :attrs {:id :int :body :blob}}))))

(defn- tmp-dir [] (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0))))

(defn- failure [r] (select-keys (:failed r) [:pos :rel :rule]))

(defn- appends-and-refuses [lg blobs]
  (is (= {:ok 1} (log/append! lg [{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed false}}])))
  (is (= {:ok 2} (log/append! lg [{:op :assert :rel :entry :key ["a" 1] :row {:kind :note}}])))
  (testing "a change that does not parse appends nothing and names itself"
    (is (= {:pos 3 :rel :nope :rule :unknown-relation} (failure (log/append! lg [{:op :assert :rel :nope :key [1] :row {}}]))))
    (is (= {:pos 3 :rel :unit :rule :attr-type} (failure (log/append! lg [{:op :assert :rel :unit :key ["b"] :row {:closed "no"}}]))))
    (is (= {:pos 3 :rel :unit :rule :unknown-attr} (failure (log/append! lg [{:op :assert :rel :unit :key ["b"] :row {:x 1}}]))))
    (is (= {:pos 3 :rel :unit :rule :key-arity} (failure (log/append! lg [{:op :assert :rel :unit :key ["b" 2] :row {}}]))))
    (is (= {:pos 3 :rel :unit :rule :key-mismatch} (failure (log/append! lg [{:op :assert :rel :unit :key ["b"] :row {:s "c"}}]))))
    (is (= {:pos 3 :rel :entry :rule :append-only} (failure (log/append! lg [{:op :retract :rel :entry :key ["a" 1]}]))))
    (is (= {:pos 3 :rel :entry :rule :append-only} (failure (log/append! lg [{:op :assert :rel :entry :key ["a" 1] :row {}}]))))
    (is (= {:pos 3 :rel :entry :rule :append-only}
           (failure (log/append! lg [{:op :assert :rel :entry :key ["a" 2] :row {}}
                                     {:op :assert :rel :entry :key ["a" 2] :row {}}])))
        "twice within one transaction")
    (is (= {:pos 3 :rel :doc :rule :blob-missing}
           (failure (log/append! lg [{:op :assert :rel :doc :key [1] :row {:body (apply str (repeat 64 "0"))}}]))))
    (is (= 2 (count (log/read-from lg 0)))))
  (testing "a blob's digest is appended once its bytes are held"
    (let [d (blob/put! blobs (.getBytes "a large body" "UTF-8"))]
      (is (= {:ok 3} (log/append! lg [{:op :assert :rel :doc :key [1] :row {:body d}}])))
      (is (= "a large body" (String. ^bytes (blob/fetch blobs d) "UTF-8")))
      (is (= d (blob/put! blobs (.getBytes "a large body" "UTF-8"))) "storing the same bytes again is a no-op")))
  (testing "rows read back whole, keys inside them"
    (is (= [{:pos 1 :changes [{:op :assert :rel :unit :key ["a"] :row {:s "a" :project "p" :closed false}}]}]
           (log/read-from lg 0 {:limit 1})))
    (is (= [2 3] (map :pos (log/read-from lg 1))))))

(deftest a-falsey-change-appends-nothing
  (doseq [bad [nil false]]
    (let [lg (log/in-memory checked)]
      (is (= :shape (:rule (:failed (log/append! lg [{:op :assert :rel :unit :key ["a"] :row {:project "p"}}
                                                    bad
                                                    {:op :assert :rel :unit :key ["b"] :row {:project "p"}}])))))
      (is (= [] (log/read-from lg 0))))))

(deftest equal-map-keys-are-one-key-in-sqlite
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :map :x :int} :append-only true}}}))
        lg (log/open (str (tmp-dir) "/log.db") v)
        k1 (into (array-map) (map (fn [i] [(keyword (str "a" i)) i]) (range 5)))
        k2 (into (array-map) (map (fn [i] [(keyword (str "a" i)) i]) (reverse (range 5))))]
    (is (= k1 k2))
    (is (not= (pr-str k1) (pr-str k2)))
    (is (= {:ok 1} (log/append! lg [{:op :assert :rel :m :key [k1] :row {:x 1}}])))
    (is (= :append-only (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [k2] :row {:x 2}}])))))
    (is (= [k1] (:key (first (:changes (first (log/read-from lg 0)))))))
    (log/close! lg)))

(deftest equal-numeric-keys-are-one-key-in-sqlite
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :any :x :int :y :any} :append-only true}}}))]
    (doseq [[a b] [[1 1N] [1 (biginteger 1)] [1.0M 1.00M] [0.0 -0.0] [{:n 2} {:n 2N}]]]
      (testing (str (pr-str a) " and " (pr-str b) ", equal as values, are one key in SQLite as in memory")
        (is (= a b))
        (doseq [lg [(log/open (str (tmp-dir) "/log.db") v) (log/in-memory v)]]
          (is (= {:ok 1} (log/append! lg [{:op :assert :rel :m :key [a] :row {:x 1}}])))
          (is (= :append-only (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [b] :row {:x 2}}])))))
          (log/close! lg))))
    (testing "numbers unequal as values stay two keys"
      (let [lg (log/open (str (tmp-dir) "/log.db") v)]
        (is (= {:ok 1} (log/append! lg [{:op :assert :rel :m :key [1] :row {:x 1}}])))
        (is (= {:ok 2} (log/append! lg [{:op :assert :rel :m :key [1.0] :row {:x 1}}])))
        (is (= {:ok 3} (log/append! lg [{:op :assert :rel :m :key [1M] :row {:x 1}}])))
        (is (= {:ok 4} (log/append! lg [{:op :assert :rel :m :key [1/2] :row {:x 1}}])))
        (log/close! lg)))
    (testing "a key and row read back equal to those written"
      (let [lg (log/open (str (tmp-dir) "/log.db") v)
            k {:d 1.25M :n 1N}]
        (is (= {:ok 1} (log/append! lg [{:op :assert :rel :m :key [k] :row {:x (int 3) :y {:f (float 1.1)}}}])))
        (is (= [{:op :assert :rel :m :key [k] :row {:k k :x 3 :y {:f (float 1.1)}}}] (:changes (first (log/read-from lg 0)))))
        (log/close! lg)))
    (testing "a key holding a NaN or a Float, which have no one identity, is refused"
      (let [lg (log/in-memory v)]
        (doseq [k [##NaN (float 1.5) {:f [(float 1.5)]}]]
          (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [k] :row {:x 1}}]))))))))))

(defrecord K [a])
(defrecord Y [y])

(deftest a-value-canonical-would-not-keep-is-refused
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :map :y :any}}}}))]
    (is (not= (->K 1) {:a 1}))
    (doseq [lg [(log/open (str (tmp-dir) "/log.db") v) (log/in-memory v)]]
      (testing "a record key, which is not = to the plain map canonical writes it as"
        (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [(->K 1)] :row {}}]))))))
      (testing "a record nested in a row under :any, and a value canonical has no form for"
        (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [{:a 1}] :row {:y [{:r (->K 1)}]}}])))))
        (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [{:a 1}] :row {:y (java.time.Instant/now)}}]))))))
      (testing "a symbol or keyword that prints as another value, which would collapse two keys into one"
        (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [{:a (symbol "nil")}] :row {}}])))))
        (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [{:a 1}] :row {:y (keyword "a b")}}]))))))
      (testing "a row that is itself a record of plain values"
        (is (= :shape (:rule (:failed (log/append! lg [{:op :assert :rel :m :key [{:a 1}] :row (->Y 2)}])))))
        (is (empty? (log/read-from lg 0)) "and nothing was appended"))
      (is (= {:ok 1} (log/append! lg [{:op :assert :rel :m :key [{:a 1}] :row {:y [1 #{"x"} {:z nil}]}}])))
      (testing "a row is kept as its canonical form reads back: what either log gives back is the same value"
        (is (= {:ok 2} (log/append! lg [{:op :assert :rel :m :key [{:a 2}] :row {:y (sorted-set 3 1)}}])))
        (is (= #{1 3} (get-in (first (log/read-from lg 1)) [:changes 0 :row :y])))
        (is (not (sorted? (get-in (first (log/read-from lg 1)) [:changes 0 :row :y])))))
      (log/close! lg))))

(deftest a-blob-is-written-whole-whatever-a-write-takes
  (let [out (java.io.ByteArrayOutputStream.)
        ;; A channel that takes at most three bytes a write, as a FileChannel may.
        ch (reify java.nio.channels.WritableByteChannel
             (write [_ buf]
               (let [n (min 3 (.remaining buf)) bs (byte-array n)]
                 (.get buf bs) (.write out bs) n))
             (isOpen [_] true)
             (close [_]))
        bs (.getBytes "a body longer than one write" "UTF-8")]
    (#'blob/write-fully! ch (java.nio.ByteBuffer/wrap bs))
    (is (= (seq bs) (seq (.toByteArray out))))))

(deftest the-memory-log
  (let [blobs (blob/memory)]
    (appends-and-refuses (log/in-memory checked {:blobs blobs}) blobs)))

(deftest the-sqlite-log
  (let [dir (tmp-dir)
        path (str dir "/log.db")
        blobs (blob/directory (str dir "/blobs"))
        lg (log/open path checked {:blobs blobs})]
    (appends-and-refuses lg blobs)
    (log/close! lg)
    (testing "the log survives reopening, and a read-only handle reads it and appends nothing"
      (let [ro (log/open path checked {:read-only true :blobs blobs})]
        (is (= [1 2 3] (map :pos (log/read-from ro 0))))
        (is (= :read-only (:rule (:failed (log/append! ro [{:op :retract :rel :unit :key ["a"]}])))))
        (log/close! ro)))
    (testing "the log's database holds the log, blobs its rows name, and nothing derived from them"
      (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))
                  rs (.executeQuery (.createStatement c) "SELECT name FROM sqlite_master WHERE type = 'table'")]
        (is (= #{"murmur_tx" "murmur_change" "murmur_blob"}
               (loop [acc #{}] (if (.next rs) (recur (conj acc (.getString rs 1))) acc))))))
    (testing "a blob store keeps bytes as files named by their digest"
      (is (.isDirectory (File. (str dir "/blobs")))))))

(deftest a-log-is-read-by-many-threads-and-closed-under-them
  (let [path (str (tmp-dir) "/log.db") lg (log/open path checked)
        n 200]
    (doseq [i (range n)] (log/append! lg [{:op :assert :rel :entry :key ["a" i] :row {:kind :note}}]))
    (log/close! lg)
    (let [lg (log/open path checked {:read-only true})
          reads (promise)
          until-closed (fn [read] (future (loop [i 0]
                                            (let [r (try (read) (catch SQLException _ ::closed))]
                                              (when (= 20 i) (deliver reads true))
                                              (if (= ::closed r) :closed (if (= n r) (recur (inc i)) r))))))
          asking (doall (concat (repeatedly 28 #(until-closed (get-in lg [:storage :last])))
                                (repeatedly 2 #(until-closed (fn [] (count (log/read-from lg 0)))))))]
      (is (deref reads 20000 false))
      (Thread/sleep 100)
      (log/close! lg)
      (is (= #{:closed} (set (map #(deref % 20000 :none) asking)))
          "each read answers whole, and one after the close is SQLite's own refusal"))))

(deftest a-path-attribute-holds-a-string
  (let [v (:ok (vocab/vocabulary {:base {:spec {:key [:id] :attrs {:id :int :cwd :path}}}}))
        lg (log/in-memory v)]
    (is (= {:ok 1} (log/append! lg [{:op :assert :rel :spec :key [1] :row {:cwd "work/a"}}])))
    (is (= :attr-type (:rule (:failed (log/append! lg [{:op :assert :rel :spec :key [2] :row {:cwd :work}}])))))))

(deftest a-blob-store-forces-its-ancestors-up-to-its-root
  (let [dir (tmp-dir)
        forced (atom [])
        path (str dir "/home/core/blobs")]
    (with-redefs [blob/force-dir! (fn [^File d] (swap! forced conj (.getPath (.getAbsoluteFile d))))]
      (blob/directory path {:root (str dir "/home")})
      (testing "the store's parent up to the root are forced, and nothing above the root"
        (is (= 2 (count @forced)))
        (is (.endsWith ^String (first @forced) "/home/core"))
        (is (.endsWith ^String (second @forced) "/home")))
      (reset! forced [])
      (testing "root and path are compared as the directories they name, through a link"
        (Files/createSymbolicLink (.toPath (File. (str dir "/link"))) (.toPath (File. (str dir "/home")))
                                  (make-array FileAttribute 0))
        (blob/directory path {:root (str dir "/link")})
        (is (= 2 (count @forced)))
        (is (every? #(.endsWith ^String % "/home") (take-last 1 @forced))))
      (testing "a root that is not an ancestor of the store is refused, and nothing is made"
        (is (thrown? clojure.lang.ExceptionInfo (blob/directory path {:root (str dir "/other")})))
        (.mkdirs (File. (str dir "/sibling")))
        (is (thrown? clojure.lang.ExceptionInfo (blob/directory (str dir "/fresh/blobs") {:root (str dir "/sibling")})))
        (is (not (.exists (File. (str dir "/fresh"))))))
      (reset! forced [])
      (blob/directory (str dir "/other/blobs"))
      (testing "with no root, every ancestor up to the filesystem's root"
        (is (= "/" (last @forced)))
        (is (.endsWith ^String (first @forced) "/other"))))))

(deftest a-bulk-load-forces-nothing-until-it-is-done
  (let [dir (tmp-dir)
        forced (atom 0)]
    (with-redefs [blob/force-dir! (fn [_] (swap! forced inc))]
      (let [bs (blob/directory (str dir "/home/core/blobs") {:root (str dir "/home") :bulk true})
            n @forced
            d (blob/put! bs (.getBytes "a body" "UTF-8"))]
        (is (= n @forced) "a put in a bulk store forces no directory")
        (is (= "a body" (String. ^bytes (blob/fetch bs d) "UTF-8")))
        (blob/sync! bs)
        (is (= (+ n 2) @forced) "sync! forces the shard and the store that the put wrote into")
        (blob/sync! bs)
        (is (= (+ n 2) @forced) "and nothing again once it has")
        (let [lg (log/open (str dir "/home/core/log.db") checked {:blobs bs :bulk true})]
          (is (= {:ok 1} (log/append! lg [{:op :assert :rel :doc :key [1] :row {:body d}}])))
          (log/close! lg))
        (let [lg (log/open (str dir "/home/core/log.db") checked {:read-only true :blobs bs})]
          (is (= [1] (map :pos (log/read-from lg 0))) "what a bulk log wrote is there once it is closed")
          (log/close! lg))))))

(defn- in-table!
  "Commit the text `s` as a blob of the log's database at `path`, as a writer would; its digest."
  [path s]
  (let [bs (.getBytes ^String s "UTF-8")
        d (blob/put! (blob/memory) bs)]
    (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))
                st (.prepareStatement c "INSERT INTO murmur_blob (digest, bytes) VALUES (?, ?)")]
      (.setString st 1 d) (.setBytes st 2 bs) (.executeUpdate st))
    d))

(defn- text [lg d] (some-> ^bytes (blob/fetch (:blobs lg) d) (String. "UTF-8")))

(deftest a-blob-the-log-s-database-keeps-is-found-as-one-in-the-folder-is
  (let [dir (tmp-dir) path (str dir "/log.db")
        folder (blob/directory (str dir "/blobs"))
        lg (log/open path checked {:blobs folder})
        ro (log/open path checked {:blobs folder :read-only true})
        filed (blob/put! (:blobs lg) (.getBytes "in the folder" "UTF-8"))
        kept (in-table! path "in the database")
        none (in-table! path "")
        absent (apply str (repeat 64 "0"))]
    (testing "by the log's writer and by one that only reads, from any thread"
      (doseq [l [lg ro]]
        (is (= ["in the folder" "in the database" "" nil] (map #(text l %) [filed kept none absent])))
        (is (= #{"in the folder" "in the database"} (set (map deref (for [i (range 40)] (future (text l (if (even? i) filed kept))))))))))
    (testing "and nothing that is not a digest is"
      (is (= [nil nil] [(blob/fetch (:blobs lg) nil) (blob/fetch (:blobs lg) "../log.db")])))
    (testing "a put goes to the folder"
      (is (= "in the folder" (String. ^bytes (blob/fetch folder filed) "UTF-8")))
      (is (nil? (blob/fetch folder kept))))
    (testing "a row naming either is accepted, and one naming neither refused"
      (is (= {:ok 1} (log/append! lg [{:op :assert :rel :doc :key [1] :row {:body filed}}
                                      {:op :assert :rel :doc :key [2] :row {:body kept}}])))
      (is (= :blob-missing (:rule (:failed (log/append! lg [{:op :assert :rel :doc :key [3] :row {:body absent}}]))))))
    (testing "without waiting for a transaction another connection holds open"
      (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))]
        (.setAutoCommit c false)
        (.executeUpdate (.createStatement c) "DELETE FROM murmur_blob")
        (is (= "in the database" (deref (future (text lg kept)) 2000 :waited)))
        (.rollback c)))
    (log/close! ro)
    (log/close! lg)))

(deftest a-log-whose-writer-made-no-table-for-blobs-reads-from-the-folder
  (let [dir (tmp-dir) path (str dir "/log.db")
        folder (blob/directory (str dir "/blobs"))
        d (blob/put! folder (.getBytes "a body" "UTF-8"))
        exec (fn [sql] (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))]
                         (.executeUpdate (.createStatement c) sql)))]
    (log/close! (log/open path checked {:blobs folder}))
    (exec "DROP TABLE murmur_blob")
    (let [ro (log/open path checked {:blobs folder :read-only true})]
      (is (= "a body" (text ro d)))
      (testing "and finds one there once a later writer has made it"
        (log/close! (log/open path checked {:blobs folder}))
        (is (= "kept" (text ro (in-table! path "kept")))))
      (log/close! ro))))

(deftest a-log-of-a-newer-format-is-refused-untouched
  (let [dir (tmp-dir) path (str dir "/log.db")
        exec (fn [sql] (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))]
                         (.executeUpdate (.createStatement c) sql)))
        asked (fn [sql] (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" path))
                                    rs (.executeQuery (.createStatement c) sql)]
                          (loop [acc []] (if (.next rs) (recur (conj acc (.getString rs 1))) acc))))
        rows [{:op :assert :rel :unit :key ["a"] :row {:closed false}}]]
    (let [lg (log/open path checked)]
      (is (= {:ok 1} (log/append! lg rows)))
      (log/close! lg))
    (is (= ["0"] (asked "PRAGMA user_version")) "opening a log and appending to it leave its format as it was")
    (testing "the format that keeps blobs beside their rows is read"
      (exec "PRAGMA user_version = 1")
      (doseq [opts [{} {:read-only true}]]
        (let [lg (log/open path checked opts)]
          (is (= [1] (map :pos (log/read-from lg 0))))
          (log/close! lg)))
      (is (= ["1"] (asked "PRAGMA user_version"))))
    (testing "a later one is not, by a writer or a reader, and nothing is made in its database"
      (exec "DROP TABLE murmur_blob")
      (exec "PRAGMA user_version = 2")
      (doseq [opts [{} {:read-only true}]
              :let [e (try (log/open path checked opts) nil (catch clojure.lang.ExceptionInfo e e))]]
        (is (= {:murmur/rule :newer-format :format 2 :reads 1} (ex-data e)))
        (is (re-find #"format 2, written by a newer release; this release reads formats up to 1\. Start the release that wrote it, or a newer one"
                     (str (ex-message e)))))
      (is (= ["murmur_change" "murmur_tx"] (asked "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name"))))))

(deftest netting-a-transaction-by-key
  (let [before {:unit {["a"] {:s "a" :closed false}}}
        net #(zset/net checked before %)
        a {:op :assert :rel :unit :key ["a"] :row {:s "a" :closed true}}
        a0 {:op :assert :rel :unit :key ["a"] :row {:s "a" :closed false}}
        b {:op :assert :rel :unit :key ["b"] :row {:s "b"}}
        rb {:op :retract :rel :unit :key ["b"]}
        ra {:op :retract :rel :unit :key ["a"]}]
    (is (= {:unit {["a"] {:op :changed :change [{:s "a" :closed false} {:s "a" :closed true}]}}} (net [a]))
        "a changed value at a key is one [before after] entry")
    (is (= {} (net [b rb])) "an assert then a retract of a key that held nothing leaves no entry")
    (is (= {} (net [ra a0])) "a retract then an assert of the row the key held leaves no entry")
    (is (= {:unit {["a"] {:op :removed :before {:s "a" :closed false}}}} (net [a0 ra]))
        "an assert then a retract of a key that already held that row removes it")
    (is (= {:unit {["b"] {:op :added :after {:s "b"}}}} (net [b])))
    (is (= {} (net [a a0])) "a key whose changes end where it started has no entry")
    (testing "diff and apply-delta invert each other"
      (let [old {[1] {:x 1} [2] {:x 2}} new {[2] {:x 3} [3] {:x 4}}]
        (is (= new (zset/apply-delta old (zset/diff old new))))))))
