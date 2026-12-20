(ns nido.libraries.murmur.store-test
  "The per-group store, cold start and blue/green rebuild (snapshots-and-blue-green,
   materialization-declared-apart, definitions-hashed-from-declarations)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.nio.file Files)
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

(defn- store-at [dir] (groups/open-store (str dir "/store.db")))

(deftest cold-start-from-the-store
  (let [dir (tmp-dir)
        lg (log/open (str dir "/log.db") checked)
        g (store-at dir)]
    (doseq [t (take 3 txs)] (log/append! lg t))
    (let [{e :ok} (store/cold-start {:log lg :vocab checked :store g})]
      (is (= 3 (engine/flush! e))))
    (doseq [t (drop 3 txs)] (log/append! lg t))
    (testing "the store is a SQLite table of groups, beside the log, never in it"
      (is (pos? (:groups (groups/size g)))))
    (testing "a cold start reads it back and folds only the log after it"
      (let [seen (atom [])
            {e :ok from :from} (store/cold-start {:log (recording-reads lg seen) :vocab checked :store g})]
        (is (= 3 from))
        (is (every? #(<= 2 %) @seen) "nothing before the store's cut is read again")
        (is (= (batch-of lg checked) (all-rows e checked)))))
    (testing "under another derived declaration the cut is kept: what is unchanged is read back, the redefined relation is rebuilt over it"
      (let [v2 (:ok (vocab/vocabulary (assoc-in fns/decl [:derived :summary :fn] `fns/summary-v2)))
            {e :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})]
        (is (= 3 from))
        (is (every? #(= 2 (:v %)) (vals (:ok (engine/read-rel e :summary)))))
        (is (= (batch-of lg v2) (all-rows e v2)))
        (testing "and the next flush replaces what the store held under the old one"
          (engine/flush! e)
          (let [stored (groups/reduce-entries g (fn [acc {:keys [rel defkey]}] (cond-> acc (= :summary rel) (conj defkey))) #{})
                {e3 :ok from3 :from} (store/cold-start {:log lg :vocab v2 :store g})]
            (is (= #{(get-in v2 [:hashes :summary])} stored))
            (is (= (count (log/read-from lg 0)) from3) "read back whole, nothing rebuilt")
            (is (= (batch-of lg v2) (all-rows e3 v2)))))))
    (testing "nor one written under another base declaration"
      (let [g2 (store-at (tmp-dir))]
        (let [{e :ok} (store/cold-start {:log lg :vocab checked :store g2})] (engine/flush! e))
        (let [v3 (:ok (vocab/vocabulary (assoc-in fns/decl [:base :main :attrs :note] :string)))
              {e :ok from :from} (store/cold-start {:log lg :vocab v3 :store g2})]
          (is (= 0 from))
          (is (= (batch-of lg v3) (all-rows e v3))))))
    (log/close! lg)))

(deftest the-store-reads-back-equal-to-what-was-written
  (let [v (:ok (vocab/vocabulary {:base {:m {:key [:k] :attrs {:k :string :x :number}}}
                                  :derived {:n {:group-by {:from :m :by [:k] :agg {:c :count}}}}}))
        lg (log/in-memory v)
        g (store-at (tmp-dir))]
    (log/append! lg [{:op :assert :rel :m :key ["a"] :row {:x (float 1.1)}}
                     {:op :assert :rel :m :key ["b"] :row {:x 1.25M}}])
    (let [{e :ok} (store/cold-start {:log lg :vocab v :store g})]
      (is (= 1 (engine/flush! e))))
    (let [{e :ok from :from} (store/cold-start {:log lg :vocab v :store g})]
      (is (= 1 from))
      (is (= {["a"] {:k "a" :x (float 1.1)} ["b"] {:k "b" :x 1.25M}} (:ok (engine/read-rel e :m)))))))

(deftest a-state-that-would-not-read-back-is-never-stored
  (let [v (:ok (vocab/vocabulary {:base {:e {:key [:s :n] :attrs {:s :string :n :int} :append-only true}}
                                  :derived {:r {:group [:s] :key [:s] :reads {:e {:rel :e}}
                                                :fold {:init nil :add `fns/rec-add :extract `fns/rec-extract}}}}))
        lg (log/in-memory v)
        g (store-at (tmp-dir))]
    (log/append! lg [{:op :assert :rel :e :key ["a" 1] :row {}}])
    (let [{e :ok} (store/cold-start {:log lg :vocab v :store g})]
      (is (= {["a"] {:s "a"}} (:ok (engine/read-rel e :r))))
      (testing "a fold accumulator holding a record is refused before anything is written"
        (let [ex (try (engine/flush! e) nil (catch clojure.lang.ExceptionInfo x x))]
          (is (= :unrepresentable (:murmur/rule (ex-data ex))))
          (is (= [:r] (:murmur/rels (ex-data ex))))
          (is (zero? (:groups (groups/size g)))))))))

(defn- fold-vocab [add extract]
  (:ok (vocab/vocabulary {:base {:e {:key [:s :n] :attrs {:s :string :n :int} :append-only true}}
                          :derived {:r {:group [:s] :key [:s] :reads {:e {:rel :e}}
                                        :fold {:init nil :add add :extract extract}}}})))

(deftest the-store-refuses-what-reading-back-would-change-the-type-of
  ;; `=` sees none of these: each accumulator reads back equal to the one written, and behaves
  ;; otherwise. Keeping any of them would restore an engine that is not the one running.
  (doseq [[what add extract] [["a sorted map, read back as a plain one" `fns/sorted-add `fns/sorted-extract]
                              ["a seq built by cons, read back as a list" `fns/listed-add `fns/listed-extract]
                              ["a Float, read back as a double" `fns/float-add `fns/float-extract]
                              ["metadata, which is not written" `fns/meta-add `fns/meta-extract]]]
    (testing what
      (let [v (fold-vocab add extract)
            lg (log/in-memory v)
            g (store-at (tmp-dir))]
        (log/append! lg [{:op :assert :rel :e :key ["a" 1] :row {}}])
        (let [{e :ok} (store/cold-start {:log lg :vocab v :store g})]
          (is (= :unrepresentable (:murmur/rule (ex-data (try (engine/flush! e) nil (catch clojure.lang.ExceptionInfo x x))))))
          (is (zero? (:groups (groups/size g)))))))))

(deftest a-cold-start-steps-as-the-engine-that-wrote-the-store
  (testing "a sorted-map accumulator: refused, so the cold start folds the log, and steps as the running engine does"
    (let [v (fold-vocab `fns/sorted-add `fns/sorted-extract)
          lg (log/in-memory v)
          g (store-at (tmp-dir))]
      (log/append! lg [{:op :assert :rel :e :key ["a" 1] :row {}}])
      (let [{e :ok} (store/cold-start {:log lg :vocab v :store g})]
        (is (thrown? clojure.lang.ExceptionInfo (engine/flush! e))))
      (log/append! lg [{:op :assert :rel :e :key ["a" 2] :row {}}])
      (let [{e :ok from :from} (store/cold-start {:log lg :vocab v :store g})]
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

(deftest a-store-and-a-log-never-share-a-database
  (let [dir (tmp-dir)]
    (log/close! (log/open (str dir "/log.db") checked))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds a Murmur log" (groups/open-store (str dir "/log.db"))))
    (groups/close-store! (store-at dir))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"per-group store" (log/open (str dir "/store.db") checked)))))

(deftest a-policy-changed-between-starts-computes-what-it-now-maintains
  (let [lg (log/in-memory checked) g (store-at (tmp-dir))]
    (doseq [t txs] (log/append! lg t))
    (engine/flush! (:ok (store/cold-start {:log lg :vocab checked :policies {:summary {:policy :none}} :store g})))
    (is (= (batch-of lg checked) (all-rows (:ok (store/cold-start {:log lg :vocab checked :store g})) checked)))))

(deftest a-changed-declaration-of-a-relation-with-no-stored-group-is-seen
  (let [closed (:ok (vocab/vocabulary {:base (:base fns/decl) :derived {:r {:select {:from :unit :where `fns/closed?}}}}))
        live (:ok (vocab/vocabulary {:base (:base fns/decl) :derived {:r {:select {:from :unit :where `fns/live?}}}}))
        lg (log/in-memory closed) g (store-at (tmp-dir))]
    (log/append! lg [{:op :assert :rel :unit :key ["a"] :row {:closed false}}])
    (engine/flush! (:ok (store/cold-start {:log lg :vocab closed :store g})))
    (is (= {["a"] {:s "a" :closed false}}
           (:ok (engine/read-rel (:ok (store/cold-start {:log lg :vocab live :store g})) :r))))))

(deftest a-group-keeps-where-its-output-last-changed-across-a-restart
  (let [lg (log/in-memory checked) g (store-at (tmp-dir))
        changed-at #(get-in @(:db %) [:state :rels :standing ["a"] :trace :changed-at])]
    (log/append! lg [{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed false}}
                     {:op :assert :rel :ask :key ["a" 1] :row {:open true :v 5}}])
    (let [e (:ok (store/cold-start {:log lg :vocab checked :store g}))]
      (is (= 1 (changed-at e)))
      (engine/flush! e))
    (let [e (:ok (store/cold-start {:log lg :vocab checked :store g}))]
      (log/append! lg [{:op :assert :rel :ask :key ["a" 1] :row {:open true :v 6}}])
      (engine/step! e)
      (is (= 1 (changed-at e))))))

(deftest a-store-cut-past-the-logs-end-is-never-read-back
  (let [g (store-at (tmp-dir)) lg (log/in-memory checked) shorter (log/in-memory checked)]
    (log/append! lg (first txs))
    (is (= 1 (engine/flush! (:ok (store/cold-start {:log lg :vocab checked :store g})))))
    (let [{e :ok from :from} (store/cold-start {:log shorter :vocab checked :store g})]
      (is (= 0 from))
      (is (= (batch-of shorter checked) (all-rows e checked)) "no row of the log the store was cut from")
      (log/append! shorter [{:op :assert :rel :unit :key ["z"] :row {:project "p" :closed false}}])
      (is (:ok (engine/step! e)))
      (is (= #{["z"]} (set (keys (:ok (engine/read-rel e :unit))))) "the next transaction is not skipped")
      (is (= (batch-of shorter checked) (all-rows e checked))))))

(deftest a-lazy-relations-group-count-holds-in-the-store-and-across-a-cold-start
  (let [lg (log/in-memory checked) g (store-at (tmp-dir))
        policies (fn [n] {:summary {:policy :lazy :evict {:max-groups n}}})
        start (fn [n] (:ok (store/cold-start {:log lg :vocab checked :policies (policies n) :store g})))
        stored #(set (map :gkey (groups/of-rel g :summary)))
        held #(set (keys (get-in (engine/value %) [:state :rels :summary])))
        read-and-flush! (fn [e k] (engine/read-rel e :summary {:s k}) (engine/flush! e))]
    (doseq [t txs] (log/append! lg t))
    (testing "a group evicted from memory leaves the store at the next flush"
      (let [e (start 1)]
        (read-and-flush! e "a")
        (is (= #{["a"]} (stored)))
        (read-and-flush! e "b")
        (is (= #{["b"]} (held e) (stored)))
        (is (= #{["b"]} (held (start 1))))))
    (testing "a store holding more than the policies now allow is cut down to them"
      (let [e (start 2)]
        (read-and-flush! e "a")
        (is (= #{["a"] ["b"]} (stored))))
      (let [e (start 1)]
        (is (= 1 (count (held e))))
        (engine/flush! e)
        (is (= (held e) (stored)))))))

(deftest a-state-handed-to-an-engine-over-a-store-is-written-whole-at-its-first-flush
  (let [lg (log/in-memory checked)]
    (doseq [t txs] (log/append! lg t))
    (let [held (engine/engine {:log lg :vocab checked :policies {}})
          _ (engine/batch! held)
          g (store-at (tmp-dir))
          e (engine/engine {:log lg :vocab checked :policies {} :state (:state (engine/value held)) :store g})]
      (engine/flush! e)
      (is (= (all-rows held checked) (all-rows (:ok (store/cold-start {:log lg :vocab checked :store g})) checked))))))

(deftest a-state-handed-to-an-engine-replaces-what-its-store-held
  (let [lg (log/in-memory checked) other (log/in-memory checked) g (store-at (tmp-dir))]
    (doseq [t txs] (log/append! lg t))
    (log/append! other [{:op :assert :rel :unit :key ["z"] :row {:project "z" :closed false}}])
    (engine/flush! (:ok (store/cold-start {:log other :vocab checked :store g})))
    (let [held (engine/engine {:log lg :vocab checked})
          _ (engine/batch! held)
          e (engine/engine {:log lg :vocab checked :state (:state (engine/value held)) :store g})]
      (engine/flush! e)
      (let [{r :ok from :from} (store/cold-start {:log lg :vocab checked :store g})]
        (is (= (count txs) from))
        (is (= (all-rows held checked) (all-rows r checked)) "no group of the log the store was cut from")))))

(deftest a-state-from-another-engine-adopted-over-a-store-is-written-whole-at-its-next-flush
  (doseq [other [nil (store-at (tmp-dir))]]
    (testing (if other "one keeping a store of its own, flushed to it" "one keeping no store")
      (let [lg (log/in-memory checked) g (store-at (tmp-dir))
            e (:ok (store/cold-start {:log lg :vocab checked :store g}))]
        (doseq [t txs] (log/append! lg t))
        (engine/step! e)
        (engine/flush! e)
        (groups/clear! g)
        (let [held (engine/engine (cond-> {:log lg :vocab checked} other (assoc :store other)))]
          (engine/batch! held)
          (when other (engine/flush! held))
          (is (= {:ok 5} (engine/adopt! e {:state (:state (engine/value held))})))
          (engine/flush! e)
          (let [{r :ok from :from} (store/cold-start {:log lg :vocab checked :store g})]
            (is (= 5 from))
            (is (= (all-rows held checked) (all-rows r checked)))))))))

(deftest a-lazy-relations-group-count-holds-in-the-store-across-an-adoption
  (let [lg (log/in-memory checked) g (store-at (tmp-dir))
        policies {:summary {:policy :lazy :evict {:max-groups 1}}}
        e (:ok (store/cold-start {:log lg :vocab checked :policies policies :store g}))
        read-and-flush! (fn [k] (engine/read-rel e :summary {:s k}) (engine/flush! e))]
    (doseq [t txs] (log/append! lg t))
    (engine/step! e)
    (read-and-flush! "a")
    (let [before (:state (engine/value e))]
      (read-and-flush! "b")
      (is (= {:ok 5} (engine/adopt! e {:state before})))
      (engine/flush! e)
      (is (= #{["a"]} (set (map :gkey (groups/of-rel g :summary))))))))

(deftest what-left-before-an-adoption-and-was-not-flushed-leaves-the-store-with-it
  (let [v (:ok (vocab/vocabulary {:base (:base fns/decl) :derived {:r {:select {:from :unit :where `fns/live?}}}}))
        lg (log/in-memory v) g (store-at (tmp-dir))
        e (:ok (store/cold-start {:log lg :vocab v :store g}))]
    (log/append! lg [{:op :assert :rel :unit :key ["a"] :row {:project "p" :closed false}}])
    (engine/step! e)
    (engine/flush! e)
    (log/append! lg [{:op :retract :rel :unit :key ["a"]}])
    (engine/step! e)
    (let [held (engine/engine {:log lg :vocab v})]
      (engine/batch! held)
      (is (= {:ok 2} (engine/adopt! e {:state (:state (engine/value held))}))))
    (engine/flush! e)
    (let [{r :ok from :from} (store/cold-start {:log lg :vocab v :store g})]
      (is (= 2 from))
      (is (= (batch-of lg v) (all-rows r v)))
      (is (= {} (:ok (engine/read-rel r :unit)))))))

(deftest a-cold-start-after-a-namespace-s-code-moves-recomputes-only-what-names-it
  (let [coded (fn [ckey] (:ok (vocab/vocabulary {:base (:base fns/decl)
                                                  :code {'nido.libraries.murmur.fns "f1" 'clojure.core ckey}
                                                  :derived {:closed {:select {:from :unit :where `fns/closed?}}
                                                            :maps {:select {:from :unit :where `clojure.core/map?}}}})))
        v1 (coded "c1") v2 (coded "c2")
        lg (log/in-memory v1) g (store-at (tmp-dir))
        defkeys #(groups/reduce-entries g (fn [m {:keys [rel defkey]}] (if (#{:closed :maps} rel) (update m rel (fnil conj #{}) defkey) m)) {})]
    (doseq [t txs] (log/append! lg t))
    (engine/flush! (:ok (store/cold-start {:log lg :vocab v1 :store g})))
    (let [before (defkeys)
          e (:ok (store/cold-start {:log lg :vocab v2 :store g}))]
      (engine/flush! e)
      (is (= (all-rows e v2) (all-rows (:ok (store/cold-start {:log lg :vocab v2 :store (store-at (tmp-dir))})) v2)))
      (is (= (:closed before) (:closed (defkeys))) "what names no moved namespace keeps its key")
      (is (= #{(get-in v2 [:hashes :maps])} (:maps (defkeys))) "what names one is keyed anew"))))

(defn open-unit
  "A unit's row, refusing one that is closed."
  [{:keys [s]} {:keys [u]}]
  (if (some :closed (vals u)) (throw (ex-info "closed" {})) [{:s s :open true}]))

(deftest a-step-that-runs-a-restart-s-rebuild-catches-up-one-position-at-a-time
  (let [v (fn [version & {:as more}]
            (:ok (vocab/vocabulary (merge {:base (:base fns/decl)
                                           :derived {:r {:group [:s] :key [:s] :fn `open-unit :version version
                                                         :reads {:u {:rel :unit :bounded 1}}}
                                                     :same {:select {:from :unit :where `fns/live?}}}}
                                          more))))
        unit (fn [closed project] [{:op :assert :rel :unit :key ["a"] :row {:closed closed :project project}}])
        pos #(get-in (engine/value %) [:state :pos])]
    (doseq [[what more] {"without an admission" {} "under one" {:admission {:attr :s :admits `string?}}}
            :let [[v1 v2] [(v 1 more) (v 2 more)]
                  restarted (fn [& after]
                              (let [lg (log/in-memory v1) g (store-at (tmp-dir))]
                                (log/append! lg (unit false "p"))
                                (engine/flush! (:ok (store/cold-start {:log lg :vocab v1 :store g})))
                                (doseq [t after] (log/append! lg t))
                                (let [{e :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})]
                                  (is (= 1 from))
                                  (is (= #{:r} (get-in (engine/value e) [:state :pending :rels])))
                                  e)))]]
      (testing what
        (let [e (restarted (unit false "q") (unit false "r"))
              {:keys [ok]} (engine/step! e)
              change (fn [a b] {["a"] [{:s "a" :closed false :project a} {:s "a" :closed false :project b}]})]
          (is (= [2 3] (map :pos ok)))
          (is (= [(change "p" "q") (change "q" "r")]
                 (map #(update-vals (get-in % [:deltas :same]) :change) ok))
              "each with the changes of its own transaction"))
        (testing "a position that fails is not mended by a later one"
          (let [e (restarted (unit true "p") (unit false "p"))
                r (engine/step! e)]
            (is (= [2 :threw] ((juxt :pos :rule) (:failed r))))
            (is (= [] (:applied r)))
            (is (= 1 (pos e)))
            (is (= {["a"] {:s "a" :open true}} (:ok (engine/read-rel e :r))))))))))

(defn units-of [{:keys [project]} {:keys [u]}] [{:project project :n (count u)}])

(deftest a-batch-whose-pending-rebuild-fails-applies-nothing
  (let [v (fn [n] (:ok (vocab/vocabulary {:base (:base fns/decl)
                                          :derived {:units-of {:group [:project] :key [:project] :fn `units-of
                                                               :reads {:u {:rel :unit :by [:project] :on [:project] :bounded n}}}}})))
        unit (fn [s] {:op :assert :rel :unit :key [s] :row {:closed false :project "p"}})
        lg (log/in-memory (v 9)) g (store-at (tmp-dir))]
    (log/append! lg [(unit "a") (unit "b")])
    (engine/flush! (:ok (store/cold-start {:log lg :vocab (v 9) :store g})))
    (log/append! lg [(unit "c")])
    (let [e (:ok (store/cold-start {:log lg :vocab (v 1) :store g}))
          r (engine/batch! e)]
      (is (= [1 :bound-exceeded] ((juxt :pos :rule) (:failed r))))
      (is (= [] (:applied r)))
      (is (= 1 (get-in (engine/value e) [:state :pos])))
      (is (contains? (get-in (engine/value e) [:state :pending :rels]) :units-of) "the rebuild is still owed"))))
