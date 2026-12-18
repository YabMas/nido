(ns nido.libraries.murmur.admission-test
  "Admission: an engine whose vocabulary admits only some keys of its admission attribute derives
   exactly what an engine without one derives over the log restricted to the keys read — those the
   predicate admits, those a read has named since (a claim's target, read by a join keyed by it),
   and those a keyed read has asked for — however late each key starts being read, with its history
   recomputed from the log. Checked at every position against a plain engine batched over the
   restricted prefix, the set of keys read worked out from the log alone."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.serve :as serve]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn admits? [s] (str/starts-with? s "w"))
(defn by-n [row] (:n row))
(defn st-add [acc row]
  (let [acc (or acc {:sum 0})]
    (if (:target row) (assoc acc :target (:target row)) (update acc :sum + (:v row)))))
(defn st-extract [acc [s]] (when acc (assoc acc :s s)))
(defn claiming? [row] (some? (:target row)))
(defn target-sum [{:keys [s]} {:keys [st]}] (for [r (vals st)] {:s s :total (:sum r)}))

(def decl
  {:base {:ev {:key [:s :n] :attrs {:s :string :n :int :v :int} :append-only true}
          :claim {:key [:s :n] :attrs {:s :string :n :int :target :string} :append-only true}
          :tick {:key [:t] :attrs {:t :int} :append-only true}}
   :derived {:fact {:union [:claim :ev] :key [:s :n]}
             :st {:group [:s] :key [:s] :reads {:f {:rel :fact}}
                  :fold {:init nil :add `st-add :extract `st-extract :order `by-n}}
             :claim-target {:select {:from :st :where `claiming?}}
             :target-sum {:group [:s] :key [:s] :fn `target-sum :reads {:st {:rel :st :bounded 1}}}
             :progress {:join {:left :claim-target :right :target-sum :on [[:target :s]] :bounded {:left 64}}
                        :key [:s :target]}}})

(def admitting (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits?}))))
(def plain (:ok (vocab/vocabulary decl)))

(def compared [:fact :st :claim-target :target-sum :progress])

;; ── the log ──────────────────────────────────────────────────────────────────

(def ^:private w-gen (gen/elements ["w1" "w2" "w3"]))
(def ^:private x-gen (gen/elements ["x1" "x2" "x3" "x4"]))

(def ^:private fact-gen
  (gen/one-of [(gen/let [s (gen/one-of [w-gen x-gen]) v (gen/choose 0 9)] [:ev s {:v v}])
               (gen/let [s w-gen t x-gen] [:claim s {:target t}])]))

(def ^:private log-gen
  ;; each transaction: its facts, and maybe a keyed read of an x key after it
  (gen/vector (gen/tuple (gen/vector fact-gen 1 3) (gen/frequency [[5 (gen/return nil)] [1 x-gen]])) 1 25))

(defn- txs-of
  "The generated transactions as changes, each fact's :n unique across the log."
  [g]
  (vec (map-indexed (fn [p [facts _]]
                      (into [{:op :assert :rel :tick :key [p] :row {}}]
                            (map-indexed (fn [i [rel s row]]
                                           (let [n (+ (* 10 p) i)]
                                             {:op :assert :rel rel :key [s n] :row (assoc row :s s :n n)})))
                            facts))
                    g)))

;; ── the keys read, from the log alone ────────────────────────────────────────

(defn- read-keys
  "The keys read once transaction `p` (0-based) is applied: the w keys; every target a
   transaction's newest claim of a stream named — the join reads the target's sum by it; every key
   read by key after a transaction up to `p`."
  [g txs p]
  (into #{"w1" "w2" "w3"}
        (concat (for [q (range (inc p))
                      [_ cs] (group-by #(get-in % [:row :s]) (filter #(= :claim (:rel %)) (nth txs q)))]
                  (:target (:row (last (sort-by #(get-in % [:row :n]) cs)))))
                (keep (fn [q] (second (nth g q))) (range (inc p))))))

(defn- reference
  "Every compared relation from a plain engine batched over the first `p`+1 transactions, each
   holding only the facts of keys in `ks`."
  [txs p ks]
  (let [lg (log/in-memory plain)]
    (doseq [q (range (inc p))]
      (log/append! lg (filterv #(or (= :tick (:rel %)) (contains? ks (get-in % [:row :s]))) (nth txs q))))
    (let [e (engine/engine {:log lg :vocab plain :policies {}})]
      (engine/batch! e)
      (into {} (for [rel compared] [rel (:ok (engine/read-rel e rel {}))])))))

(defn- agrees-at-every-position? [g]
  (let [txs (txs-of g)
        lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting :policies {}})]
    (every? (fn [p]
              (log/append! lg (nth txs p))
              (let [r (engine/step! e)]
                (when-let [x (second (nth g p))] (engine/read-rel e :target-sum {:s x}))
                (and (not (:failed r))
                     (let [ref (reference txs p (read-keys g txs p))
                           got (into {} (for [rel compared] [rel (:ok (engine/read-rel e rel {}))]))]
                       (or (= ref got)
                           (do (println "differs at" p "\n ref" ref "\n got" got) false))))))
            (range (count txs)))))

(deftest an-admitting-engine-derives-what-a-plain-one-does-over-the-keys-read
  (let [r (tc/quick-check 150 (prop/for-all [g log-gen] (agrees-at-every-position? g)) :seed 20261218)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :seed :fail])))))

(deftest unread-keys-hold-no-rows
  (let [lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting :policies {}})
        tx! (fn [& cs] (log/append! lg (vec cs)) (engine/step! e))
        ev (fn [s n v] {:op :assert :rel :ev :key [s n] :row {:s s :n n :v v}})]
    (tx! (ev "w1" 1 2) (ev "x1" 2 5) {:op :assert :rel :tick :key [1] :row {}})
    (testing "an unread key's base rows, union rows and fold are not held; it is listed as unread"
      (let [st (:state (engine/value e))]
        (is (= #{["w1" 1]} (set (keys (get-in st [:base :ev])))))
        (is (= #{["w1"]} (set (keys (get-in st [:rels :st])))))
        (is (contains? (:unread st) "x1"))))
    (testing "a keyed read admits it: its history is recomputed from the log"
      (is (= {["x1"] {:s "x1" :total 5}} (:ok (engine/read-rel e :target-sum {:s "x1"}))))
      (is (contains? (:admitted (:state (engine/value e))) "x1")))
    (testing "a key named before its first fact is read from its first fact on"
      (engine/read-rel e :target-sum {:s "x2"})
      (tx! (ev "x2" 3 7))
      (is (= {["x2"] {:s "x2" :total 7}} (:ok (engine/read-rel e :target-sum {:s "x2"})))))
    (testing "a base relation nothing reads holds no row under an admission"
      (is (empty? (get-in (engine/value e) [:state :base :tick]))))))

(defn- ev [s n v] {:op :assert :rel :ev :key [s n] :row {:s s :n n :v v}})
(defn- claim [s n target] {:op :assert :rel :claim :key [s n] :row {:s s :n n :target target}})
(defn- rows-of [e] (into {} (for [rel compared] [rel (:ok (engine/read-rel e rel {}))])))
(defn- tmp [] (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0))))

(deftest admitting-a-key-that-names-another-keeps-both-histories
  (let [txs [[(ev "x2" 1 4)] [(ev "x1" 2 3)] [(claim "x1" 3 "x2")] [(ev "w1" 4 1)]]
        world (fn [] (let [lg (log/in-memory admitting) e (engine/engine {:log lg :vocab admitting})]
                       (doseq [t txs] (log/append! lg t))
                       (engine/step! e)
                       [lg e]))]
    (testing "by a keyed read"
      (let [[_ e] (world)]
        (is (= {["x1"] {:s "x1" :total 3}} (:ok (engine/read-rel e :target-sum {:s "x1"}))))
        (is (= (reference txs 3 #{"w1" "x1" "x2"}) (rows-of e)))))
    (testing "by a step"
      (let [[lg e] (world) txs (conj txs [(claim "w1" 5 "x1")])]
        (log/append! lg (peek txs))
        (is (:ok (engine/step! e)))
        (is (= (reference txs 4 #{"w1" "x1" "x2"}) (rows-of e)))))))

(deftest a-key-of-the-admission-attribute-alone-has-its-history-read
  (let [d {:base {:unit {:key [:s] :attrs {:s :string :v :int}}
                  :ev {:key [:s :n] :attrs {:s :string :n :int}}}
           :derived {:by-v {:group-by {:from :unit :by [:s :v] :agg {:n :count}}}
                     :evs {:group-by {:from :ev :by [:s] :agg {:n :count}}}}
           :admission {:attr :s :admits `admits?}}
        v (:ok (vocab/vocabulary d))]
    (doseq [lg [(log/in-memory v) (log/open (str (tmp) "/log.db") v)]]
      (let [e (engine/engine {:log lg :vocab v})]
        (log/append! lg [{:op :assert :rel :unit :key ["x1"] :row {:v 1}} {:op :assert :rel :unit :key ["x10"] :row {:v 9}}])
        (log/append! lg [{:op :assert :rel :unit :key ["x1"] :row {:v 2}} {:op :assert :rel :ev :key ["x1" 1] :row {}}])
        (engine/step! e)
        (is (= {["x1" 2] {:s "x1" :v 2 :n 1}} (:ok (engine/read-rel e :by-v {:s "x1"}))))
        (is (= {["x1"] {:s "x1" :n 1}} (:ok (engine/read-rel e :evs {:s "x1"}))))
        (log/close! lg)))))

(defn- view-of [view sub]
  (loop [view view] (if-let [m (serve/take! sub 0)]
                      (let [r (client/apply-message view m)] (assert (:ok r) (pr-str r m)) (recur (:ok r)))
                      view)))

(deftest a-subscriber-is-told-of-the-rows-an-admission-adds
  (let [lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting})
        srv (serve/server e {:digest-every 1})
        tx! (fn [& cs] (log/append! lg (vec cs)) (let [r (serve/publish! srv)] (assert (:ok r)) r))
        now (fn [where] {:pos (get-in (engine/value e) [:state :pos]) :rows (:ok (engine/read-rel e :st where))})]
    (tx! (ev "x1" 1 5) (ev "x2" 2 6) (ev "w2" 3 1))
    (let [all (serve/subscribe! srv :st {}) one (serve/subscribe! srv :st {:where {:s "w2"}})
          v0 (view-of {:pos 0 :rows {}} all) o0 (view-of {:pos 0 :rows {}} one)]
      (testing "during a step: in that step's delta"
        (let [r (tx! (claim "w1" 4 "x1"))]
          (is (= #{["w1"] ["x1"]} (set (keys (get-in (peek (:ok r)) [:deltas :st])))))
          (is (contains? (get-in (peek (:ok r)) [:deltas :target-sum]) ["x1"]))))
      (let [v1 (view-of v0 all)]
        (is (= (now {}) v1))
        (testing "outside one: a fresh snapshot at the position, for the slices it changed alone"
          (engine/read-rel e :st {:s "x2"})
          (serve/publish! srv)
          (is (= (now {}) (view-of v1 all)))
          (is (= [:progress :digest] (map :type (take-while some? (repeatedly #(serve/take! one 0)))))))
        (testing "and a view at that position is not resumed without them"
          (let [again (serve/subscribe! srv :st {:from 2})]
            (is (= (now {}) (view-of v1 again)))))
        (testing "a step after it is served on"
          (tx! (ev "x2" 5 1))
          (is (= (now {}) (view-of (now {}) all)))
          (is (= (now {:s "w2"}) (view-of (assoc o0 :pos 2) one))))))))

(deftest an-admission-outlives-a-halt-and-a-cold-start
  (let [lg (log/in-memory admitting)
        g (groups/open-store (str (tmp) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab admitting :store g}))]
    (try
      (log/append! lg [(ev "x1" 1 5) (ev "x2" 2 6) (ev "x3" 3 6) (ev "w1" 4 1)])
      (engine/step! e)
      (engine/flush! e)
      (engine/admit! e ["x1"])
      ;; two claims, one step each: the first target is read though no row names it any more
      (log/append! lg [(claim "w1" 5 "x2")])
      (engine/step! e)
      (log/append! lg [(claim "w1" 6 "x3")])
      (engine/step! e)
      (let [before (rows-of e)]
        (is (= #{["x1"] ["x2"] ["x3"] ["w1"]} (set (keys (:st before)))))
        (is (= before (rows-of (:ok (store/cold-start {:log lg :vocab admitting :store g})))))
        (engine/halt! e)
        (testing "a halted engine folds no batch, writes no cut and adopts nothing"
          (log/append! lg [{:op :assert :rel :tick :key [1] :row {}}])
          (is (= :unavailable (get-in (engine/batch! e) [:failed :rule])))
          (is (= 3 (get-in (engine/value e) [:state :pos])))
          (is (empty? (get-in (engine/value e) [:state :base])))
          (is (= 1 (engine/flush! e)))
          (is (= :unavailable (get-in (engine/adopt! e {:state {:pos 3}}) [:failed :rule]))))
        (testing "a restart is at the position it halted at, and steps what was posted since"
          (is (= {:ok 3} (engine/restart! e)))
          (is (= [4] (map :pos (:ok (engine/step! e))))))
        (is (= before (rows-of e))))
      (finally (groups/close-store! g)))))

(defn admits-all? [_] true)

(deftest a-store-cut-under-another-admission-is-folded-again
  (let [all (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits-all?})))
        lg (log/in-memory admitting)
        g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (log/append! lg [(ev "x1" 1 5) (ev "w1" 2 1)])
      (let [e (:ok (store/cold-start {:log lg :vocab admitting :store g}))]
        (engine/flush! e)
        (is (= #{["w1"]} (set (keys (:st (rows-of e)))))))
      (testing "the keys the wider admission derives have their history, as a fold of the log gives"
        (let [wide (:ok (store/cold-start {:log lg :vocab all :store g}))]
          (is (= #{["x1"] ["w1"]} (set (keys (:st (rows-of wide))))))
          (let [g2 (groups/open-store (str (tmp) "/store.db"))]
            (try (is (= (rows-of (:ok (store/cold-start {:log lg :vocab all :store g2}))) (rows-of wide)))
                 (finally (groups/close-store! g2))))))
      (finally (groups/close-store! g)))))
