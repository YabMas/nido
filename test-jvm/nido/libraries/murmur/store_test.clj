(ns nido.libraries.murmur.store-test
  "Snapshots, cold start and blue/green rebuild (snapshots-and-blue-green,
   materialization-declared-apart, definitions-hashed-from-declarations)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def checked (:ok (vocab/vocabulary fns/decl)))

(defn- tmp-dir [] (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0))))

(def txs
  [[{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed false}}
    {:op :assert :rel :main :key ["p"] :row {:rev 1}}]
   [{:op :assert :rel :ask :key ["a" 1] :row {:open true :v 2}}
    {:op :assert :rel :unit :key ["b"] :row {:project "p" :closed true}}]
   [{:op :assert :rel :ask :key ["b" 1] :row {:open true :v 5}}]
   [{:op :assert :rel :main :key ["p"] :row {:rev 2}}]
   [{:op :retract :rel :ask :key ["a" 1]}]])

(defn- all-rows [e v] (into {} (for [rel (:order v)] [rel (:ok (engine/read-rel e rel))])))

(defn- recording-reads
  "The log with every read's starting position recorded in `seen`."
  [lg seen]
  (update-in lg [:storage :read] (fn [read] (fn [from limit] (swap! seen conj from) (read from limit)))))

(defn- batch-of [lg v]
  (let [e (engine/engine {:log lg :vocab v})] (engine/batch! e) (all-rows e v)))

(deftest cold-start-from-a-snapshot
  (let [dir (tmp-dir)
        lg (log/open (str dir "/log.db") checked)
        snaps (str dir "/snapshots")]
    (doseq [t (take 3 txs)] (log/append! lg t))
    (let [{e :ok} (store/cold-start {:log lg :vocab checked :snapshots snaps})]
      (is (= 3 (store/snapshot! e))))
    (doseq [t (drop 3 txs)] (log/append! lg t))
    (testing "the snapshot is plain EDN in a directory of its own"
      (is (= ["snapshot-00000000000000000003.edn"] (vec (.list (File. snaps))))))
    (testing "a cold start loads it and folds only the log after it"
      (let [seen (atom [])
            {e :ok from :from} (store/cold-start {:log (recording-reads lg seen) :vocab checked :snapshots snaps})]
        (is (= 3 from))
        (is (every? #(<= 2 %) @seen) "nothing before the snapshot's position is read again")
        (is (= (batch-of lg checked) (all-rows e checked)))))
    (testing "a snapshot written under another derived declaration is never loaded"
      (let [v2 (:ok (vocab/vocabulary (assoc-in fns/decl [:derived :summary :fn] `fns/summary-v2)))
            {e :ok from :from} (store/cold-start {:log lg :vocab v2 :snapshots snaps})]
        (is (= 0 from))
        (is (every? #(= 2 (:v %)) (vals (:ok (engine/read-rel e :summary)))))
        (is (= (batch-of lg v2) (all-rows e v2)))))
    (testing "a snapshot written under another base declaration is never loaded"
      (let [v3 (:ok (vocab/vocabulary (assoc-in fns/decl [:base :main :attrs :note] :string)))
            {e :ok from :from} (store/cold-start {:log lg :vocab v3 :snapshots snaps})]
        (is (= 0 from))
        (is (= (batch-of lg v3) (all-rows e v3)))))
    (log/close! lg)))

(deftest a-snapshot-reads-back-equal-to-what-was-written
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :string :x :number}}}}))
        lg (log/in-memory v)
        snaps (str (tmp-dir) "/snapshots")]
    (log/append! lg [{:op :assert :rel :m :key ["a"] :row {:x (float 1.1)}}
                     {:op :assert :rel :m :key ["b"] :row {:x 1.25M}}])
    (let [{e :ok} (store/cold-start {:log lg :vocab v :snapshots snaps})]
      (is (= 1 (store/snapshot! e))))
    (let [{e :ok from :from} (store/cold-start {:log lg :vocab v :snapshots snaps})]
      (is (= 1 from))
      (is (= {["a"] {:k "a" :x (float 1.1)} ["b"] {:k "b" :x 1.25M}} (:ok (engine/read-rel e :m)))))))

(deftest a-state-that-would-not-read-back-is-never-snapshotted
  (let [v (:ok (vocab/vocabulary {:base {:e {:key [:s :n] :attrs {:s :string :n :int} :append-only true}}
                                  :derived {:r {:group [:s] :key [:s] :reads {:e {:rel :e}}
                                                :fold {:init nil :add `fns/rec-add :extract `fns/rec-extract}}}}))
        lg (log/in-memory v)
        snaps (str (tmp-dir) "/snapshots")]
    (log/append! lg [{:op :assert :rel :e :key ["a" 1] :row {}}])
    (let [{e :ok} (store/cold-start {:log lg :vocab v :snapshots snaps})]
      (is (= {["a"] {:s "a"}} (:ok (engine/read-rel e :r))))
      (testing "a fold accumulator holding a record is refused before anything is written"
        (let [ex (try (store/snapshot! e) nil (catch clojure.lang.ExceptionInfo x x))]
          (is (= :unrepresentable (:murmur/rule (ex-data ex))))
          (is (= [:r] (:murmur/rels (ex-data ex))))
          (is (empty? (filter #(.endsWith ^String % ".edn") (vec (.list (File. snaps)))))))))))

(defn- fold-vocab [add extract]
  (:ok (vocab/vocabulary {:base {:e {:key [:s :n] :attrs {:s :string :n :int} :append-only true}}
                          :derived {:r {:group [:s] :key [:s] :reads {:e {:rel :e}}
                                        :fold {:init nil :add add :extract extract}}}})))

(deftest a-snapshot-is-refused-where-reading-it-back-changes-a-type
  ;; `=` sees none of these: each accumulator reads back equal to the one written, and behaves
  ;; otherwise. A snapshot of any of them would restore an engine that is not the one running.
  (doseq [[what add extract] [["a sorted map, read back as a plain one" `fns/sorted-add `fns/sorted-extract]
                              ["a seq built by cons, read back as a list" `fns/listed-add `fns/listed-extract]
                              ["a Float, read back as a double" `fns/float-add `fns/float-extract]
                              ["metadata, which is not written" `fns/meta-add `fns/meta-extract]]]
    (testing what
      (let [v (fold-vocab add extract)
            lg (log/in-memory v)
            snaps (str (tmp-dir) "/snapshots")]
        (log/append! lg [{:op :assert :rel :e :key ["a" 1] :row {}}])
        (let [{e :ok} (store/cold-start {:log lg :vocab v :snapshots snaps})
              ex (try (store/snapshot! e) nil (catch clojure.lang.ExceptionInfo x x))]
          (is (= :unrepresentable (:murmur/rule (ex-data ex))))
          (is (= [:r] (:murmur/rels (ex-data ex))))
          (is (empty? (filter #(.endsWith ^String % ".edn") (vec (.list (File. snaps)))))))))))

(deftest a-cold-start-steps-as-the-engine-that-wrote-its-snapshot
  (testing "a sorted-map accumulator: refused, so the cold start replays, and steps as the running engine does"
    (let [v (fold-vocab `fns/sorted-add `fns/sorted-extract)
          lg (log/in-memory v)
          snaps (str (tmp-dir) "/snapshots")]
      (log/append! lg [{:op :assert :rel :e :key ["a" 1] :row {}}])
      (let [{e :ok} (store/cold-start {:log lg :vocab v :snapshots snaps})]
        (is (thrown? clojure.lang.ExceptionInfo (store/snapshot! e))))
      (log/append! lg [{:op :assert :rel :e :key ["a" 2] :row {}}])
      (let [{e :ok from :from} (store/cold-start {:log lg :vocab v :snapshots snaps})]
        (is (= 0 from))
        (log/append! lg [{:op :assert :rel :e :key ["a" 3] :row {}}])
        (is (:ok (engine/step! e)))
        (is (= {["a"] {:s "a" :largest 3}} (:ok (engine/read-rel e :r))))))))

(deftest blue-green-rebuild
  (let [lg (log/in-memory checked)
        e (engine/engine {:log lg :vocab checked})]
    (doseq [t (take 3 txs)] (log/append! lg t))
    (engine/step! e)
    (let [v2 (:ok (vocab/vocabulary (assoc-in fns/decl [:derived :summary :fn] `fns/summary-v2)))
          before @(:db e)
          {built :ok} (engine/rebuilt v2 {} (:state before) (:hashes checked))]
      (testing "the new relation is built beside the old one, which keeps serving"
        (is (every? #(nil? (:v %)) (vals (:ok (engine/read-rel e :summary)))))
        (is (identical? (get-in before [:state :rels :standing ["a"]]) (get-in built [:rels :standing ["a"]]))
            "a relation whose hash did not move is kept, not rebuilt"))
      (doseq [t (drop 3 txs)] (log/append! lg t))
      (engine/step! e)
      (testing "and is caught up over what the engine applied meanwhile before the swap"
        (is (= {:ok 5} (engine/adopt! e {:vocab v2 :state built})))
        (is (every? #(= 2 (:v %)) (vals (:ok (engine/read-rel e :summary)))))
        (is (= (batch-of lg v2) (all-rows e v2))))))
  (testing "store/rebuild! names what it rebuilt"
    (let [lg (log/in-memory checked)
          e (engine/engine {:log lg :vocab checked})
          v2 (:ok (vocab/vocabulary (assoc-in fns/decl [:derived :standing :version] 2)))]
      (doseq [t txs] (log/append! lg t))
      (engine/step! e)
      (is (= {:ok {:rebuilt [:standing :summary]}} (store/rebuild! e v2)))
      (is (= (batch-of lg v2) (all-rows e v2))))))
