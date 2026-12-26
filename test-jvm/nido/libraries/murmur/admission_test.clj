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
            [nido.libraries.murmur.trace :as trace]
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

(defn- rows-of [e] (into {} (for [rel compared] [rel (:ok (engine/read-rel e rel {}))])))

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

(defn- batched
  "Every compared relation from an admitting engine that folded the first `p`+1 transactions by
   `batch!`, the reads of `g` made of it afterwards."
  [g txs p]
  (let [lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting :policies {}})]
    (doseq [cs (take (inc p) txs)] (log/append! lg cs))
    (engine/batch! e)
    (doseq [[_ x] (take (inc p) g) :when x] (engine/read-rel e :target-sum {:s x}))
    (rows-of e)))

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
                           got (rows-of e)
                           batch (batched g txs p)]
                       (or (= ref got batch)
                           (do (println "differs at" p "\n ref" ref "\n got" got "\n batched" batch) false))))))
            (range (count txs)))))

(deftest an-admitting-engine-derives-what-a-plain-one-does-over-the-keys-read
  (let [r (tc/quick-check 150 (prop/for-all [g log-gen] (agrees-at-every-position? g)) :seed 20261218)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :seed :fail])))))

(deftest a-batch-reads-the-key-a-fact-in-the-middle-of-it-named
  (let [ev (fn [s n v] {:op :assert :rel :ev :key [s n] :row {:s s :n n :v v}})
        claim (fn [s n target] {:op :assert :rel :claim :key [s n] :row {:s s :n n :target target}})
        after (fn [fold!]
                (let [lg (log/in-memory admitting) e (engine/engine {:log lg :vocab admitting})]
                  (doseq [t [[(ev "x1" 1 5)] [(claim "w1" 2 "x1")] [(claim "w1" 3 "x2")]]] (log/append! lg t))
                  (is (:ok (fold! e)))
                  (rows-of e)))]
    (is (contains? (:st (after engine/step!)) ["x1"]))
    (is (= (after engine/step!) (after engine/batch!)))))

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

(deftest an-admission-during-a-step-is-applied-at-the-step-s-position
  (let [v (:ok (vocab/vocabulary
                {:base {:ev {:key [:s :n] :attrs {:s :string :n :int :g :string :v :int} :append-only true}
                        :claim {:key [:s :n] :attrs {:s :string :n :int :target :string} :append-only true}}
                 :derived {:by-g {:group-by {:from :ev :by [:g] :agg {:sum [:sum :v]}}}
                           :by-s {:group-by {:from :ev :by [:s] :agg {:sum [:sum :v]}}}
                           :progress {:join {:left :claim :right :by-s :on [[:target :s]] :bounded {:left 64}}
                                      :key [:s :n :target]}}
                 :admission {:attr :s :admits `admits?}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v})
        post (fn [s n g v] {:op :assert :rel :ev :key [s n] :row {:g g :v v}})
        changed-at #(get-in (engine/value e) [:state :rels :by-g [%] :trace :changed-at])]
    (log/append! lg [(post "w1" 1 "back" 10) (post "w1" 2 "moved" 1) (post "w1" 3 "still" 1)
                     (post "x1" 1 "back" 5) (post "x1" 2 "moved" 5)])
    (engine/step! e)
    (is (= [1 1 1] (map changed-at ["back" "moved" "still"])))
    (log/append! lg [{:op :assert :rel :claim :key ["w1" 4] :row {:target "x1"}} (post "w1" 5 "back" -5)])
    (let [{[{:keys [pos deltas]}] :ok} (engine/step! e)]
      (is (= 2 pos (get-in (engine/value e) [:state :pos])))
      (testing "a group the admission moves and the transaction moves back emits nothing"
        (is (= #{["moved"]} (set (keys (:by-g deltas)))))
        (is (= 10 (get-in (engine/read-rel e :by-g {:g "back"}) [:ok ["back"] :sum]))))
      (testing "both applications are at the transaction's position, and cut off there"
        (is (= [2 2 1] (map changed-at ["back" "moved" "still"])))))))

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
                      (dissoc view :digest))))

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

(deftest a-snapshot-an-admission-owes-is-built-under-the-bound-and-once
  (let [lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting})
        srv (serve/server e {:max-builds 1})
        tx! (fn [& cs] (log/append! lg (vec cs)) (assert (:ok (serve/publish! srv))))
        builds ^java.util.concurrent.Semaphore (:builds srv)
        reads (atom [])
        read engine/read-value]
    (tx! (ev "x2" 1 6) (ev "w2" 2 1))
    (let [subs (vec (repeatedly 2 #(serve/subscribe! srv :st {})))
          v0 (mapv #(view-of {:pos 0 :rows {}} %) subs)]
      (engine/read-rel e :st {:s "x2"})
      (let [at-1 (:ok (engine/read-rel e :st {}))]
        (with-redefs [engine/read-value (fn [& args]
                                          (swap! reads conj (.availablePermits builds))
                                          (apply read args))]
          (.acquire builds)
          (log/append! lg [(ev "w2" 3 1)])
          (let [published (future (serve/publish! srv))]
            (is (= ::waiting (deref published 300 ::waiting)) "it waits for the one build slot")
            (is (empty? @reads) "and reads nothing meanwhile")
            (is (= 2 (get-in (engine/value e) [:state :pos])) "the step it took is not held up")
            (.release builds)
            (is (:ok (deref published 60000 nil)))))
        (is (= [0] @reads) "one build for the two, holding the slot")
        (doseq [[view sub] (map vector v0 subs)
                :let [snap (serve/take! sub 0)]]
          (is (= {:type :snapshot :pos 1 :rows at-1 :digest (client/digest at-1)} snap))
          (is (= {:pos 2 :rows (:ok (engine/read-rel e :st {}))}
                 (view-of (:ok (client/apply-message view snap)) sub))))))))

(defn count-ns [{:keys [id]} {:keys [a]}] [{:id id :n (count a)}])

(deftest a-key-s-history-holds-every-key-it-begins-whatever-follows
  (let [decl {:base {:a {:key [:id :k] :attrs {:id :string :k :any}}}
              :derived {:c {:group [:id] :key [:id] :fn `count-ns :reads {:a {:rel :a :bounded 10}}}}}
        v (:ok (vocab/vocabulary (assoc decl :admission {:attr :id :admits `admits?})))
        ks [(symbol "\ud83d\ude00") (symbol "\uffff") 1 "\ud83d\ude00" 'z [] nil]]
    (doseq [lg [(log/in-memory v) (log/open (str (tmp) "/log.db") v)]
            :let [e (engine/engine {:log lg :vocab v})]]
      (is (:ok (log/append! lg (into [{:op :assert :rel :a :key ["xy" 1] :row {}}]
                                     (for [k ks] {:op :assert :rel :a :key ["x" k] :row {}})))))
      (engine/step! e)
      (is (= {["x"] {:id "x" :n (count ks)}} (:ok (engine/read-rel e :c {:id "x"}))))
      (is (= (set (for [k ks] ["x" k])) (set (keys (:ok (engine/read-rel e :a {}))))))
      (log/close! lg))))

(deftest a-resume-of-a-slice-naming-an-unread-key-reads-it
  (doseq [from [1 2]]
    (testing (str "from " from)
      (let [lg (log/in-memory admitting)
            e (engine/engine {:log lg :vocab admitting})
            srv (serve/server e {})
            tx! (fn [& cs] (log/append! lg (vec cs)) (assert (:ok (serve/publish! srv))))
            now (fn [] {:pos (get-in (engine/value e) [:state :pos])
                        :rows (into {} (filter #(= "x1" (:s (val %)))) (:ok (engine/read-rel e :st {})))})]
        (tx! (ev "x1" 1 5))
        (tx! (ev "x1" 2 6))
        (let [sub (serve/subscribe! srv :st {:where {:s "x1"} :from from})
              view (view-of {:pos from :rows {}} sub)]
          (is (contains? (:admitted (:state (engine/value e))) "x1"))
          (is (= 11 (get-in view [:rows ["x1"] :sum])) "its history reaches the view")
          (is (= (now) view))
          (tx! (ev "x1" 3 1))
          (let [view (view-of view sub)]
            (is (= 12 (get-in view [:rows ["x1"] :sum])) "and so does what follows")
            (is (= (now) view))))))))

(deftest subscribing-to-a-relation-not-maintained-admits-the-keys-it-reads
  (doseq [policy [:none :lazy]]
    (testing policy
      (let [lg (log/in-memory admitting)
            e (engine/engine {:log lg :vocab admitting :policies {:progress {:policy policy}}})
            srv (serve/server e {:digest-every 1})
            tx! (fn [& cs] (log/append! lg (vec cs)) (assert (:ok (serve/publish! srv))))
            now (fn [] {:pos (get-in (engine/value e) [:state :pos]) :rows (:ok (engine/read-rel e :progress {}))})]
        ;; w1's target x1 names x2 in turn
        (tx! (ev "x2" 1 6) (ev "x1" 2 5))
        (tx! (claim "x1" 3 "x2"))
        (tx! (claim "w1" 4 "x1"))
        (let [sub (serve/subscribe! srv :progress {})
              view (view-of {:pos 0 :rows {}} sub)]
          (is (= #{["w1" "x1"] ["x1" "x2"]} (set (keys (:rows view)))))
          (is (= (now) view))
          (is (= #{"x1" "x2"} (:admitted (:state (engine/value e)))))
          (tx! (ev "x2" 5 1))
          (is (= (now) (view-of view sub)) "and is served on"))))))

(deftest subscribing-to-a-relation-not-maintained-while-keys-are-evicted-brings-them-back
  (let [lg (log/in-memory admitting)
        g (groups/open-store (str (tmp) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab admitting :store g :policies {:progress {:policy :none}}}))
        srv (serve/server e {})]
    (try
      (log/append! lg [(claim "w1" 1 "w2") (ev "w2" 2 6)])
      (serve/publish! srv)
      (engine/evict! e ["w1"])
      (is (= #{"w1"} (:evicted (:state (engine/value e)))))
      (is (= {:pos 1 :rows {["w1" "w2"] {:s "w1" :target "w2" :total 6}}}
             (update-in (view-of {:pos 0 :rows {}} (serve/subscribe! srv :progress {}))
                        [:rows ["w1" "w2"]] select-keys [:s :target :total])))
      (finally (groups/close-store! g)))))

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

(deftest a-cold-start-reads-the-keys-an-unprocessed-tail-names-as-steps-do
  (let [with-residency (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits?} :residency {})))]
    (testing "a target a later claim replaces, over an empty store and over a cut"
      (doseq [cut (range 4)]
        (let [lg (log/in-memory with-residency)
              g (groups/open-store (str (tmp) "/store.db"))
              e (:ok (store/cold-start {:log lg :vocab with-residency :store g}))
              twin (engine/engine {:log lg :vocab with-residency})]
          (try
            (doseq [[i tx] (map-indexed vector [[(ev "x1" 1 5)] [(claim "w1" 2 "x1")] [(claim "w1" 3 "x2")]])]
              (when (= i cut) (engine/flush! e))
              (log/append! lg tx)
              (when (< i cut) (engine/step! e)))
            (engine/step! twin)
            (let [cold (:ok (store/cold-start {:log lg :vocab with-residency :store g}))]
              (is (contains? (:st (rows-of twin)) ["x1"]))
              (is (= (rows-of twin) (rows-of cold)))
              (log/append! lg [(ev "x1" 4 1) (ev "x2" 5 1)])
              (run! engine/step! [twin cold])
              (is (= (rows-of twin) (rows-of cold))))
            (finally (groups/close-store! g))))))
    (testing "a key a read named is read from the position it was named at, neither before nor after"
      (doseq [cut? [false true] halt? [false true]]
        (let [lg (log/in-memory with-residency)
              g (groups/open-store (str (tmp) "/store.db"))
              e (:ok (store/cold-start {:log lg :vocab with-residency :store g}))
              twin (engine/engine {:log lg :vocab with-residency})
              tx! (fn [es & cs] (log/append! lg (vec cs)) (run! engine/step! es))]
          (try
            (when cut? (engine/flush! e))
            (tx! [e twin] (ev "x2" 1 1) (ev "x3" 2 2) (ev "x4" 3 3))
            (tx! [e twin] (claim "x1" 4 "x2"))
            (tx! [e twin] (claim "x1" 5 "x3"))
            (run! #(engine/admit! % ["x1"]) [e twin])
            ;; named again while halted, it was still named before
            (when halt? (engine/halt! e))
            (tx! [twin] (claim "x1" 6 "x4"))
            (tx! [twin] (claim "x1" 7 "x3"))
            (when halt? (engine/admit! e ["x1"]))
            (let [cold (:ok (store/cold-start {:log lg :vocab with-residency :store g}))]
              (is (= #{["x1"] ["x3"] ["x4"]} (set (keys (:st (rows-of twin))))))
              (is (= (rows-of twin) (rows-of cold))))
            (finally (groups/close-store! g))))))))

;; ── a start past a step that failed ─────────────────────────────────────────
;; [incremental-equals-recompute] A start steps on past a step that failed without the relations it
;; broke, so the keys the others name at each position are read as by an engine that never met the
;; failing facts, `twin`, stepping the same log without them. :both fails while its inputs :p and :q
;; hold one key, :pair while :c and :d do; nothing else reads them, so neither names a key.

(def ^:private with-sides
  (let [side {:key [:s :n] :attrs {:s :string :n :int :v :int}}]
    (:ok (vocab/vocabulary
          (-> decl
              (update :base assoc :p side :q side :c side :d side)
              (assoc-in [:derived :both] {:union [:p :q] :key [:s :n]})
              (assoc-in [:derived :pair] {:union [:c :d] :key [:s :n]})
              (assoc :admission {:attr :s :admits `admits?} :residency {}))))))

(defn- side-put [rel] {:op :assert :rel rel :key ["w1" 9] :row {:s "w1" :n 9 :v 1}})
(defn- side-drop [rel] {:op :retract :rel rel :key ["w1" 9]})

(defn- started-past
  "What a start over the transactions `txs` answers, and the twin over `told`, those without the
   failing facts: `(f start twin store log)`."
  [txs told f]
  (let [lg (log/in-memory with-sides)
        tlg (log/in-memory with-sides)
        g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (run! #(log/append! lg %) txs)
      (run! #(log/append! tlg %) told)
      (let [twin (engine/engine {:log tlg :vocab with-sides})]
        (engine/step! twin)
        (f (store/cold-start {:log lg :vocab with-sides :store g}) twin g lg))
      (finally (groups/close-store! g)))))

(deftest a-start-past-a-step-that-failed-reads-every-key-stepping-would
  (let [facts [(ev "x1" 1 5) (ev "x2" 2 6) (ev "x3" 3 7)]
        one [(claim "w1" 4 "x1")] two [(claim "w1" 5 "x2")] three [(claim "w1" 6 "x3")]
        bad [(side-put :p) (side-put :q)]]
    (doseq [[what txs told]
            [["a key a claim named between the failure and its mend"
              [facts bad one two [(side-drop :q)]] [facts one two]]
             ["a key the step that failed names itself"
              [facts (into bad one) two [(side-drop :q)]] [facts one two]]
             ["a key named after the mend, and replaced before the log's end"
              [facts bad [(side-drop :q)] one two] [facts one two]]
             ["two relations failing at different positions, their stretches overlapping"
              [facts [(side-put :p) (side-put :q)] one [(side-put :c) (side-put :d)] two
               [(side-drop :q)] three [(side-drop :d)]]
              [facts one two three]]]]
      (testing what
        (started-past txs told
          (fn [{start :ok :as r} twin g lg]
            (is (some? start) (pr-str r))
            (when start
              (is (= (count txs) (get-in (engine/value start) [:state :pos])))
              (is (contains? (:st (rows-of twin)) ["x1"]))
              (is (= (rows-of twin) (rows-of start)) "every relation read whole")
              (testing "and a checkpoint past the failure keeps them for the starts after it"
                (engine/flush! start)
                (is (= (rows-of twin)
                       (rows-of (:ok (store/cold-start {:log lg :vocab with-sides :store g}))))))))))))
  (testing "a failure nothing mends fails the start, named at the step that met it"
    (started-past [[(ev "x1" 1 5)] [(side-put :p) (side-put :q)] [(claim "w1" 4 "x1")]] []
      (fn [r _ _ _]
        (is (= [:both :duplicate-key 2] ((juxt :rel :rule :pos) (:failed r))) (pr-str r)))))
  (testing "and still at that step where a later one moved the group without mending it"
    (started-past [[(ev "x1" 1 5)] [(side-put :p) (side-put :q)] [(assoc-in (side-put :q) [:row :v] 2)]] []
      (fn [r _ _ _]
        (is (= [:both :duplicate-key 2] ((juxt :rel :rule :pos) (:failed r))) (pr-str r)))))
  (testing "but one mended and met again is named at the step that brought it back"
    (started-past [[(side-put :p) (side-put :q)] [(side-drop :q)] [(side-put :q)] [(ev "x1" 1 5)]] []
      (fn [r _ _ _]
        (is (= [:both :duplicate-key 3] ((juxt :rel :rule :pos) (:failed r))) (pr-str r))))))

;; A mended union hands its readers what every input moved at a key, whichever inputs moved.

(def ^:private with-sums
  (:ok (vocab/vocabulary
        (-> decl
            (update :base merge (zipmap [:p :q] (repeat {:key [:s :n] :attrs {:s :string :n :int :v :int}})))
            (assoc-in [:derived :both] {:union [:p :q] :key [:s :n]})
            (assoc-in [:derived :sums] {:group-by {:from :both :by [:s] :agg {:total [:sum :v]}}})
            (assoc :admission {:attr :s :admits `admits?} :residency {})))))

(deftest a-mended-union-hands-its-readers-every-input-s-move
  (let [put (fn [rel v] {:op :assert :rel rel :key ["w1" 9] :row {:s "w1" :n 9 :v v}})]
    (doseq [[what txs total]
            [["the second input leaves" [[(put :p 3) (put :q 4)] [(side-drop :q)]] 3]
             ["the first input leaves" [[(put :p 3) (put :q 4)] [(side-drop :p)]] 4]
             ["the row held before moves to the other input"
              [[(put :p 3)] [(put :q 4)] [(side-drop :p)]] 4]
             ["both move in the step that mends it"
              [[(put :p 3)] [(put :q 4)] [(side-drop :p) (put :q 5)]] 5]
             ["the row held before stays"
              [[(put :p 3)] [(put :q 4)] [(side-drop :q)]] 3]]]
      (testing what
        (let [lg (log/in-memory with-sums)
              g (groups/open-store (str (tmp) "/store.db"))]
          (try
            (run! #(log/append! lg %) txs)
            (let [{start :ok :as r} (store/cold-start {:log lg :vocab with-sums :store g})]
              (is (some? start) (pr-str r))
              (when start
                (is (= {["w1"] {:s "w1" :total total}} (:ok (engine/read-rel start :sums {}))))))
            (finally (groups/close-store! g))))))))

;; Admitting a key is met as a step is: rows its history holds may fail a relation, and a later fact
;; mend them. :both holds one key twice for x1 from the first transaction, unseen until x1 is read.

(defn named-sum [{:keys [s]} {:keys [sums]}] (for [r (vals sums)] {:s s :sum (:total r)}))
(defn one-p [{:keys [s]} {:keys [p]}] [{:s s :n (count p)}])

(def ^:private with-named
  (:ok (vocab/vocabulary
        (-> decl
            (update :base merge (zipmap [:p :q :c] (repeat {:key [:s :n] :attrs {:s :string :n :int :v :int}})))
            (update :derived assoc
                    :both {:union [:p :q] :key [:s :n]}
                    :sums {:group-by {:from :both :by [:s] :agg {:total [:sum :v]}}}
                    :named-sum {:group [:s] :key [:s] :fn `named-sum :reads {:sums {:rel :sums :bounded 1}}}
                    ;; :few fails while a stream has two :c rows; :few-named reads it, and names a key
                    ;; whose rows fail :both, which it reads too, or by :few-target, which it does not
                    :few {:group [:s] :key [:s] :fn `one-p :reads {:p {:rel :c :bounded 1}}}
                    :few-claim {:join {:left :claim-target :right :few :on [[:s :s]] :bounded {:left 64}} :key [:s]}
                    :few-sum {:join {:left :few-claim :right :named-sum :on [[:target :s]] :bounded {:left 64}} :key [:s :target]}
                    :few-target {:join {:left :few-claim :right :target-sum :on [[:target :s]] :bounded {:left 64}}
                                 :key [:s :target]})
            (assoc :admission {:attr :s :admits `admits?} :residency {})))))

(defn- row-put [rel s n v] {:op :assert :rel rel :key [s n] :row {:s s :n n :v v}})
(defn- row-drop [rel s n] {:op :retract :rel rel :key [s n]})

(deftest a-start-past-a-failure-met-admitting-a-key-goes-on-to-what-mends-it
  (let [dup [(row-put :p "x1" 9 3) (row-put :q "x1" 9 4)]
        few [(row-put :c "w1" 1 1) (row-put :c "w1" 2 1)]
        rels (into compared [:both :sums :named-sum :few :few-claim :few-sum :few-target])
        started (fn [txs f]
                  (let [lg (log/in-memory with-named) g (groups/open-store (str (tmp) "/store.db"))]
                    (try (run! #(log/append! lg %) txs)
                         (f (store/cold-start {:log lg :vocab with-named :store g}))
                         (finally (groups/close-store! g)))))
        rows (fn [e] (into {} (for [rel rels] [rel (:ok (engine/read-rel e rel {}))])))
        mend [(row-drop :q "x1" 9)]]
    (doseq [[what txs told]
            [["named by a relation mended, as its rows still fail another"
              [(conj dup (ev "x1" 5 2)) (conj few (claim "w1" 4 "x1")) [(row-drop :c "w1" 2)] mend]
              [[(row-put :p "x1" 9 3) (ev "x1" 5 2)] [(row-put :c "w1" 1 1) (claim "w1" 4 "x1")]]]
             ["named by a step, no other relation having failed"
              [(conj dup (ev "x1" 5 2)) [(row-put :c "w1" 1 1) (claim "w1" 4 "x1")] [(ev "w2" 6 1)] mend]
              [[(row-put :p "x1" 9 3) (ev "x1" 5 2)] [(row-put :c "w1" 1 1) (claim "w1" 4 "x1")] [(ev "w2" 6 1)]]]
             ["both rows gone at the end"
              [(conj dup (ev "x1" 5 2)) (conj few (claim "w1" 4 "x1")) [(row-drop :c "w1" 2)] (conj mend (row-drop :p "x1" 9))]
              [[(ev "x1" 5 2)] [(row-put :c "w1" 1 1) (claim "w1" 4 "x1")]]]]]
      (testing what
        (started txs
          (fn [{start :ok :as r}]
            (is (some? start) (pr-str r))
            (when start
              (started told
                (fn [{twin :ok}]
                  (is (contains? (:st (rows twin)) ["x1"]))
                  (is (= (rows twin) (rows start))))))))))
    (testing "one nothing mends is named at the step that met it, however many follow"
      (started [dup [(row-put :c "w1" 1 1) (claim "w1" 4 "x1")] [(ev "w2" 6 1)] [(ev "w2" 7 1)]]
        (fn [r] (is (= [:both :duplicate-key 2] ((juxt :rel :rule :pos) (:failed r))) (pr-str r)))))))

(deftest a-start-past-a-failure-met-admitting-a-key-a-read-had-named-goes-on
  ;; a key a read named where the definition then held, its rows over the bound the one now declares
  (let [v (fn [bound] (:ok (vocab/vocabulary
                            (-> decl
                                (assoc-in [:base :p] {:key [:s :n] :attrs {:s :string :n :int :v :int}})
                                (assoc-in [:derived :few] {:group [:s] :key [:s] :fn `one-p :reads {:p {:rel :p :bounded bound}}})
                                (assoc :admission {:attr :s :admits `admits?} :residency {})))))
        wide (v 3) narrow (v 1)]
    (doseq [[what key evict? cut?] [["named, folded whole" "x1" false false]
                                    ["named, and away at the cut" "x1" true true]
                                    ["away at the cut under the wider bound" "w1" true true]]
            tail [[[(row-drop :p key 2)]]
                  [[(ev "w2" 7 1)] [(ev key 8 1)] [(row-drop :p key 1) (row-put :p key 3 1)] [(row-drop :p key 2)]]]]
      (testing (str what ", " (count tail) " after")
        (let [lg (log/in-memory wide) g (groups/open-store (str (tmp) "/store.db"))]
          (try
            (log/append! lg [(row-put :p key 1 1) (row-put :p key 2 1) (ev key 1 5)])
            (let [e (:ok (store/cold-start {:log lg :vocab wide :store g}))]
              (engine/admit! e [key])
              (when cut? (engine/flush! e))
              (when evict? (engine/evict! e [key]) (engine/flush! e)))
            (run! #(log/append! lg %) tail)
            (let [{e :ok :as r} (store/cold-start {:log lg :vocab narrow :store g})
                  failed (when e (engine/settle! e))]
              (is (some? e) (pr-str r))
              (is (nil? failed) (pr-str failed))
              (when (and e (nil? failed))
                (is (= {[key] {:s key :n 1}} (:ok (engine/read-rel e :few {:s key}))))
                (is (= (count tail) (dec (get-in (engine/value e) [:state :pos]))))))
            (finally (groups/close-store! g))))))))

;; As the review found it: only the relation a later fact mends names x1, whose rows fail another.
(defn target-of [{:keys [s]} {:keys [c]}] (for [r (vals c)] {:s s :target (:target r)}))

(def ^:private named-by-the-mended
  (:ok (vocab/vocabulary
        {:base {:p {:key [:s :n] :attrs {:s :string :n :int :v :int}}
                :q {:key [:s :n] :attrs {:s :string :n :int :v :int}}
                :c {:key [:s :n] :attrs {:s :string :n :int :target :string}}}
         :derived {:both {:union [:p :q] :key [:s :n]}
                   :p-sum {:group-by {:from :p :by [:s] :agg {:total [:sum :v]}}}
                   :one {:group [:s] :key [:s] :fn `target-of :reads {:c {:rel :c :bounded 1}}}
                   :one-sum {:join {:left :one :right :p-sum :on [[:target :s]] :bounded {:left 64}} :key [:s :target]}}
         :admission {:attr :s :admits `admits?} :residency {}})))

(deftest a-start-goes-on-past-the-rows-of-a-key-only-a-mended-relation-names
  (let [named (fn [n] {:op :assert :rel :c :key ["w1" n] :row {:s "w1" :n n :target "x1"}})
        lg (log/in-memory named-by-the-mended) g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (run! #(log/append! lg %)
            [[(row-put :p "x1" 9 3) (row-put :q "x1" 9 4) (named 1) (named 2)]
             [(row-drop :c "w1" 2)]
             [(row-drop :q "x1" 9)]])
      (let [{e :ok :as r} (store/cold-start {:log lg :vocab named-by-the-mended :store g})]
        (is (some? e) (pr-str r))
        (when e
          (is (= {["x1" 9] {:s "x1" :n 9 :v 3}} (:ok (engine/read-rel e :both {}))))
          (is (= {["w1" "x1"] {:s "w1" :target "x1" :total 3}} (:ok (engine/read-rel e :one-sum {}))))))
      (finally (groups/close-store! g)))))

;; A broadcast's row names a key away while the relation reading it is out.
(defn lit [{:keys [s k]} {:keys [p sig]}] (for [_ (vals p)] {:s s :k k :sigs (count sig)}))
(defn dark [_ _] [])

(def ^:private with-broadcast
  (let [own (fn [rel] {:rel rel :by [:s :k] :on [:s :k] :bounded 1})]
    (:ok (vocab/vocabulary
          (-> decl
              (update :base assoc
                      :lamp {:key [:s :n] :attrs {:s :string :n :int :k :string}}
                      :sig {:key [:g] :attrs {:g :int :s :string}})
              (update :derived assoc
                      :dark {:group [:s :k] :key [:s :k] :fn `dark :reads {:c {:rel :claim :by [:s :target] :on [:s :k] :bounded 9}}}
                      :lit {:group [:s :k] :key [:s :k] :fn `lit :tier :dark
                            :reads {:p (own :lamp) :sig {:rel :sig :by [:s] :on [:s] :broadcast true :bounded 9}}})
              (assoc :admission {:attr :s :admits `admits?} :residency {}))))))

(deftest a-broadcast-naming-a-key-away-reaches-it-while-its-reader-is-out
  (let [lamp (fn [s n] {:op :assert :rel :lamp :key [s n] :row {:s s :n n :k "a"}})
        lg (log/in-memory with-broadcast) g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (log/append! lg [(lamp "w1" 1) (lamp "w2" 1)])
      (let [e (:ok (store/cold-start {:log lg :vocab with-broadcast :store g}))]
        (engine/flush! e)
        (engine/evict! e ["w1"])
        (engine/flush! e))
      (run! #(log/append! lg %)
            [[(lamp "w2" 2)] [{:op :assert :rel :sig :key [1] :row {:g 1 :s "w1"}}] [(row-drop :lamp "w2" 2)]])
      (let [{e :ok :as r} (store/cold-start {:log lg :vocab with-broadcast :store g})]
        (is (some? e) (pr-str r))
        (when e
          (is (= {["w1" "a"] {:s "w1" :k "a" :sigs 1} ["w2" "a"] {:s "w2" :k "a" :sigs 0}}
                 (:ok (engine/read-rel e :lit {}))))))
      (finally (groups/close-store! g)))))

;; Random stretches: :both and :pair fail while two inputs hold one key, :few — which :over reads,
;; so it goes and comes back with it — while a slice of :p is over its bound. :sums reads :both.

(defn few [{:keys [s]} {:keys [p]}] [{:s s :total (reduce + (map :v (vals p)))}])
(defn over [{:keys [s]} {:keys [few]}] (for [r (vals few)] {:s s :twice (* 2 (:total r))}))

(def ^:private with-dependents
  (let [side {:key [:s :n] :attrs {:s :string :n :int :v :int}}]
    (:ok (vocab/vocabulary
          (-> decl
              (update :base assoc :p side :q side :c side :d side)
              (update :derived assoc
                      :both {:union [:p :q] :key [:s :n]}
                      :pair {:union [:c :d] :key [:s :n]}
                      :sums {:group-by {:from :both :by [:s] :agg {:total [:sum :v]}}}
                      :few  {:group [:s] :key [:s] :fn `few :reads {:p {:rel :p :bounded 1}}}
                      :over {:group [:s] :key [:s] :fn `over :reads {:few {:rel :few :bounded 1}}})
              (assoc :admission {:attr :s :admits `admits?} :residency {}))))))

(def ^:private side-gen
  (gen/tuple (gen/elements [:p :q :c :d]) (gen/elements ["w1" "w2" "x1" "x2"]) (gen/elements [1 2]) gen/boolean))

(def ^:private stretch-gen
  (gen/vector (gen/tuple (gen/vector fact-gen 0 2) (gen/vector side-gen 0 2)) 1 18))

(defn- a-start-reads-as-the-twin? [g cut]
  ;; `cut` is where a running engine stopped and flushed: the start goes on from its checkpoint
  (let [facts (txs-of (map (fn [[fs _]] [fs nil]) g))
        sides (mapv (fn [[_ ss]] (vals (into {} (for [[rel s n put?] ss]
                                                  [[rel s n] (if put?
                                                               {:op :assert :rel rel :key [s n] :row {:s s :n n :v (if (= :q rel) (+ 10 n) n)}}
                                                               {:op :retract :rel rel :key [s n]})]))) ) g)
        ;; the sides end as they stand save the failing ones, dropped in the last transaction
        ends  (for [s ["w1" "w2" "x1" "x2"] [rel n] [[:q 1] [:q 2] [:d 1] [:d 2] [:p 2]]] {:op :retract :rel rel :key [s n]})
        lg (log/in-memory with-dependents) tlg (log/in-memory with-dependents)
        rels (into compared [:both :pair :sums :few :over])
        rows (fn [e] (into {} (for [rel rels] [rel (:ok (engine/read-rel e rel {}))])))
        g* (groups/open-store (str (tmp) "/store.db"))]
    (try
      (let [e (:ok (store/cold-start {:log lg :vocab with-dependents :store g*}))]
        (doseq [[i f s] (map vector (range) facts sides)]
          (log/append! lg (into (vec f) s))
          ;; a running engine stops at the first step that fails, and is flushed where it stands
          (when (< i cut) (engine/step! e)))
        (engine/flush! e))
      (log/append! lg (vec ends))
      (run! #(log/append! tlg %) facts)
      (log/append! tlg (vec (remove (fn [{:keys [rel key]}] (some #(= [rel key] [(:rel %) (:key %)]) ends))
                                    (vals (into {} (map (juxt (juxt :rel :key) identity)) (apply concat sides))))))
      (let [twin (engine/engine {:log tlg :vocab with-dependents})
            stepped (engine/step! twin)
            start (store/cold-start {:log lg :vocab with-dependents :store g*})]
        (or (and (:ok stepped) (:ok start) (= (rows twin) (rows (:ok start))))
            (do (println "differs" (:failed start) (:failed stepped) "\n twin " (rows twin)
                         "\n start" (some-> (:ok start) rows)) false)))
      (finally (groups/close-store! g*)))))

(deftest a-start-past-any-stretch-of-failures-reads-as-one-that-met-none
  (let [r (tc/quick-check 300 (prop/for-all [g stretch-gen cut (gen/choose 0 18)] (a-start-reads-as-the-twin? g cut))
                          :seed 20261222)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :seed :fail])))))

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

(deftest a-store-cut-under-a-wider-admission-keeps-no-row-of-a-key-the-new-one-rejects
  (let [all (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits-all?})))
        lg (log/in-memory all)
        g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (log/append! lg [(ev "x1" 1 5) (ev "w1" 2 1)])
      (let [e (:ok (store/cold-start {:log lg :vocab all :store g}))]
        (engine/flush! e)
        (is (= #{["x1"] ["w1"]} (set (keys (:st (rows-of e)))))))
      (let [{e :ok from :from} (store/cold-start {:log lg :vocab admitting :store g})]
        (is (= 0 from))
        (is (= (reference [[(ev "x1" 1 5) (ev "w1" 2 1)]] 0 #{"w1"}) (rows-of e)))
        (is (= #{["w1" 2]} (set (keys (get-in (engine/value e) [:state :base :ev]))))))
      (finally (groups/close-store! g)))))

(deftest a-running-engine-is-not-moved-onto-another-admission
  (let [all (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits-all?})))]
    (doseq [[from to] [[admitting all] [all admitting] [plain admitting] [admitting plain]]]
      (let [lg (log/in-memory from)
            e (engine/engine {:log lg :vocab from})]
        (log/append! lg [(ev "x1" 1 5) (ev "w1" 2 1)])
        (engine/step! e)
        (let [before (rows-of e)]
          (is (= :admission-redefined (get-in (store/rebuild! e to) [:failed :rule])))
          (is (= before (rows-of e))))))))

(deftest a-rebuild-whose-new-definition-reads-an-unread-key-admits-it
  (let [old (:ok (vocab/vocabulary (-> decl
                                       (assoc-in [:derived :progress] {:select {:from :claim-target :where `claiming?}})
                                       (assoc :admission {:attr :s :admits `admits?} :residency {}))))
        new (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits?} :residency {})))
        txs [[(ev "x1" 1 5) (ev "x2" 2 3)] [(claim "w1" 3 "x1") (ev "w2" 4 1)]]]
    (is (and old new))
    (doseq [[why evicted] {"every read key resident" [] "keys evicted" ["w1" "w2"]}]
      (testing why
        (let [lg (log/in-memory old)
              g (groups/open-store (str (tmp) "/store.db"))
              e (:ok (store/cold-start {:log lg :vocab old :store g}))]
          (try
            (doseq [tx txs] (log/append! lg tx))
            (is (:ok (engine/step! e)))
            (is (contains? (:unread (:state (engine/value e))) "x1") "the old definition reads no target")
            (engine/evict! e evicted)
            (is (= {:ok {:rebuilt [:progress]}} (store/rebuild! e new)))
            (is (= (reference txs 1 #{"w1" "w2" "x1"}) (rows-of e)))
            (is (contains? (:unread (:state (engine/value e))) "x2") "a key nothing reads stays unread")
            (testing "and the engine steps on under it"
              (let [txs (conj txs [(ev "x1" 5 2) (claim "w2" 6 "x2")])]
                (log/append! lg (peek txs))
                (is (:ok (engine/step! e)))
                (is (= (reference txs 2 #{"w1" "w2" "x1" "x2"}) (rows-of e)))))
            (finally (groups/close-store! g))))))))

(deftest a-keyed-read-a-step-overtakes-still-admits-its-key
  (let [lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting})]
    (log/append! lg [(ev "x1" 1 5)])
    (engine/step! e)
    (let [held (engine/value e)]
      (log/append! lg [(ev "x1" 2 2)])
      (engine/step! e)
      (is (= {["x1"] {:s "x1" :total 5}} (:ok (engine/read-value e held :target-sum {:s "x1"}))) "at the value's position")
      (is (= {["x1"] {:s "x1" :total 7}} (:ok (engine/read-rel e :target-sum {}))) "and read by the engine from here on"))))

(deftest a-lazy-group-read-before-an-admission-is-computed-again-after-it
  (let [v (:ok (vocab/vocabulary {:base {:item {:key [:s :n] :attrs {:s :string :n :int :p :string}}}
                                  :derived {:per-p {:group-by {:from :item :by [:p] :agg {:n :count}}}}
                                  :admission {:attr :s :admits `admits?}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v :policies {:per-p {:policy :lazy}}})]
    (log/append! lg [{:op :assert :rel :item :key ["w1" 1] :row {:p "a"}}
                     {:op :assert :rel :item :key ["x1" 2] :row {:p "a"}}])
    (engine/step! e)
    (is (= {["a"] {:p "a" :n 1}} (:ok (engine/read-rel e :per-p {}))))
    (engine/admit! e ["x1"])
    (is (= {["a"] {:p "a" :n 2}} (:ok (engine/read-rel e :per-p {}))))))

(deftest a-relation-not-maintained-is-computed-from-the-evicted-keys-rows-too
  (let [v (:ok (vocab/vocabulary {:base {:item {:key [:s :n] :attrs {:s :string :n :int :p :string} :append-only true}}
                                  :derived {:per-p {:group-by {:from :item :by [:p] :agg {:n :count}}}
                                            :per-s {:group-by {:from :item :by [:s] :agg {:n :count}}}}
                                  :admission {:attr :s :admits `admits?}}))
        item (fn [s n] {:op :assert :rel :item :key [s n] :row {:p "a"}})
        reads [[:per-s {}] [:per-s {:s "w1"}] [:per-s {:n 1}] [:per-p {}] [:per-p {:p "a"}]]]
    (doseq [policy [:lazy :none] [rel where] reads before? [true false] restart? [false true]]
      (testing (pr-str policy rel where before? restart?)
        (let [lg (log/in-memory v)
              g (groups/open-store (str (tmp) "/store.db"))
              start #(:ok (store/cold-start {:log lg :vocab v :store g :policies {:per-p {:policy policy} :per-s {:policy policy}}}))
              read (fn [e] (:ok (engine/read-rel e rel where)))
              e (start)
              plain (engine/engine {:log lg :vocab v :policies {}})]
          (log/append! lg [(item "w1" 1) (item "w2" 1)])
          (engine/step! e) (engine/step! plain)
          (when before? (is (= (read plain) (read e))))
          (engine/evict! e ["w1"])
          (engine/flush! e)
          (let [e (if restart? (start) e)]
            (is (= #{"w1"} (:evicted (:state (engine/value e)))))
            (is (= (read plain) (read e)))
            (log/append! lg [(item "w1" 2)])
            (engine/step! e) (engine/step! plain)
            (is (= (read plain) (read e))))
          (groups/close-store! g))))))

(defn seen-add [acc row] (conj acc (:n row)))
(defn seen-extract [acc [g]] (when acc {:g g :seen acc}))

(deftest history-admitted-late-reaches-an-ordered-fold-as-the-restricted-log-would
  (let [v (:ok (vocab/vocabulary {:base {:post {:key [:s :n] :attrs {:s :string :n :int :g :string} :append-only true}}
                                  :derived {:seen {:group [:g] :key [:g] :reads {:p {:rel :post :by [:g] :on [:g]}}
                                                   :fold {:init [] :add `seen-add :extract `seen-extract :order `by-n}}}
                                  :admission {:attr :s :admits `admits?}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v :policies {}})]
    (log/append! lg [{:op :assert :rel :post :key ["x1" 1] :row {:g "a"}}])
    (log/append! lg [{:op :assert :rel :post :key ["w1" 2] :row {:g "a"}}])
    (engine/step! e)
    (is (= {["a"] {:g "a" :seen [2]}} (:ok (engine/read-rel e :seen {}))))
    (engine/admit! e ["x1"])
    (is (= {["a"] {:g "a" :seen [1 2]}} (:ok (engine/read-rel e :seen {}))))))

(defn numbered-add [acc row] (assoc acc (:n row) (inc (count acc))))
(defn numbered-touches [row] [[(:g row) (:n row)]])
(defn numbered-extract [acc [g n]] (when-let [at (get acc n)] {:g g :n n :at at}))

(deftest history-admitted-late-moves-an-ordered-fold-s-rows-it-does-not-touch
  (let [v (:ok (vocab/vocabulary {:base {:post {:key [:s :n] :attrs {:s :string :n :int :g :string} :append-only true}}
                                  :derived {:numbered {:group [:g] :key [:g :n] :reads {:p {:rel :post :by [:g] :on [:g]}}
                                                       :fold {:init {} :add `numbered-add :touches `numbered-touches
                                                              :extract `numbered-extract :order `by-n}}}
                                  :admission {:attr :s :admits `admits?}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v :policies {}})]
    (doseq [[s n] [["x1" 1] ["w1" 2]]]
      (log/append! lg [{:op :assert :rel :post :key [s n] :row {:g "a"}}]))
    (engine/step! e)
    (is (= {["a" 2] {:g "a" :n 2 :at 1}} (:ok (engine/read-rel e :numbered {}))))
    (engine/admit! e ["x1"])
    (is (= {["a" 1] {:g "a" :n 1 :at 1} ["a" 2] {:g "a" :n 2 :at 2}} (:ok (engine/read-rel e :numbered {})))
        "the group is recomputed, so the later row's own number moves too")))

(defn- post [s n] {:op :assert :rel :post :key [s n] :row {:g "a"}})

(deftest history-admitted-late-is-folded-with-the-rows-of-evicted-keys
  (let [v (:ok (vocab/vocabulary {:base {:post {:key [:s :n] :attrs {:s :string :n :int :g :string} :append-only true}}
                                  :derived {:by-s {:group-by {:from :post :by [:s] :agg {:n :count}}}
                                            :seen {:group [:g] :key [:g] :reads {:p {:rel :post :by [:g] :on [:g]}}
                                                   :fold {:init [] :add `seen-add :extract `seen-extract :order `by-n}}}
                                  :admission {:attr :s :admits `admits?} :residency {}}))
        lg (log/in-memory v)
        g (groups/open-store (str (tmp) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab v :store g}))
        seen #(get-in (engine/read-rel e :seen {}) [:ok ["a"] :seen])
        evicted #(:evicted (:state (engine/value e)))]
    (try
      (doseq [c [(post "x1" 1) (post "w1" 2) (post "x2" 3) (post "w2" 4)]] (log/append! lg [c]))
      (engine/step! e)
      (engine/evict! e ["w1"])
      (is (= [2 4] (seen)))
      (testing "a derived row of it is explained by every row it holds, the evicted key's too"
        (is (= #{["w1" 2] ["w2" 4]} (set (keys (get-in (trace/explain e :seen ["a"]) [:ok :p]))))))
      (engine/admit! e ["x1"])
      (is (= [1 2 4] (seen)))
      (is (= #{"w1"} (evicted)) "the evicted key stays away")
      (testing "at a value the store has moved on from"
        (let [held (engine/value e)]
          (log/append! lg [(post "w1" 5)])
          (engine/step! e)
          (engine/evict! e ["w1" "x1"])
          (is (= {["x2"] {:s "x2" :n 1}} (:ok (engine/read-value e held :by-s {:s "x2"}))))
          (is (= [1 2 3 4 5] (seen)))
          (is (= [1 2 4] (get-in (engine/read-value e held :seen {}) [:ok ["a"] :seen])))))
      (finally (groups/close-store! g)))))

(deftest a-base-relation-read-from-now-on-has-its-history-read
  (let [base {:a {:key [:s :n] :attrs {:s :string :n :int} :append-only true}
              :b {:key [:s :n] :attrs {:s :string :n :int}}
              :z {:key [:n] :attrs {:n :int :g :string}}}
        count-of (fn [rel] {:group-by {:from rel :by [:s] :agg {:count :count}}})
        voc (fn [derived] (:ok (vocab/vocabulary {:base base :derived derived
                                                  :admission {:attr :s :admits `admits?} :residency {}})))
        v1 (voc {:c (count-of :a)})
        v2 (voc {:c (count-of :b)})
        v3 (voc {:c (count-of :b) :zs {:group-by {:from :z :by [:g] :agg {:count :count}}}})
        as (fn [rel s n] {:op :assert :rel rel :key [s n] :row {}})
        txs [[(as :a "w1" 1) (as :b "w1" 1) (as :b "w2" 1) (as :b "x1" 1) (as :b "x2" 1)]
             [{:op :retract :rel :b :key ["w2" 1]} (as :b "w1" 2) {:op :assert :rel :z :key [7] :row {:g "g"}}]]
        answers (fn [e v] (into {} (for [rel (concat [:a :b :z] (:order v))] [rel (:ok (engine/read-rel e rel {}))])))]
    (is (and v1 v2 v3))
    (doseq [v [v2 v3]
            [why move!] {"a running engine" (fn [_ _ e] (is (= (set (:order v)) (set (:rebuilt (:ok (store/rebuild! e v)))))) e)
                         "a running engine, keys evicted" (fn [_ _ e]
                                                           (engine/evict! e ["w1" "x1"])
                                                           (is (:ok (store/rebuild! e v))) e)
                         "a cold start" (fn [lg g e]
                                          (engine/flush! e)
                                          (:ok (store/cold-start {:log lg :vocab v :store g})))
                         "a rebuild, then a cold start" (fn [lg g e]
                                                          (engine/flush! e)
                                                          (store/rebuild! e v)
                                                          (engine/flush! e)
                                                          (:ok (store/cold-start {:log lg :vocab v :store g})))}]
      (testing why
        (let [lg (log/in-memory v1)
              [g g2] (repeatedly 2 #(groups/open-store (str (tmp) "/store.db")))
              e (:ok (store/cold-start {:log lg :vocab v1 :store g}))]
          (try
            (doseq [tx txs] (log/append! lg tx))
            (engine/step! e)
            (engine/admit! e ["x1"])
            (let [e (move! lg g e)
                  fresh (:ok (store/cold-start {:log lg :vocab v :store g2}))]
              (engine/admit! fresh ["x1"])
              (is (= {["w1"] {:s "w1" :count 2} ["x1"] {:s "x1" :count 1}} (:c (answers e v))))
              (is (= (answers fresh v) (answers e v)))
              (is (= {} (:a (answers e v))) "what nothing reads any more is not held")
              (testing "a key read later, and a fact after, are as in an engine started under it"
                (log/append! lg [(as :b "w3" 1) (as :b "w1" 3)])
                (run! engine/step! [e fresh])
                (run! #(engine/admit! % ["x2"]) [e fresh])
                (is (= 1 (get-in (answers e v) [:c ["x2"] :count])))
                (is (= (answers fresh v) (answers e v)))))
            (finally (groups/close-store! g) (groups/close-store! g2))))))))

(deftest a-lazy-read-of-a-value-from-before-an-admission-keeps-nothing
  (let [v (:ok (vocab/vocabulary {:base {:item {:key [:s :n] :attrs {:s :string :n :int :p :string}}}
                                  :derived {:per-p {:group-by {:from :item :by [:p] :agg {:n :count}}}}
                                  :admission {:attr :s :admits `admits?}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v :policies {:per-p {:policy :lazy}}})]
    (log/append! lg [{:op :assert :rel :item :key ["w1" 1] :row {:p "a"}}
                     {:op :assert :rel :item :key ["x1" 2] :row {:p "a"}}])
    (engine/step! e)
    (let [before (engine/value e)]
      (engine/admit! e ["x1"])
      (is (= {["a"] {:p "a" :n 1}} (:ok (engine/read-value e before :per-p {}))))
      (is (= {["a"] {:p "a" :n 2}} (:ok (engine/read-rel e :per-p {})))))))

(deftest a-halted-engine-answers-no-read-of-a-value-taken-before-the-halt
  (let [lg (log/in-memory admitting)
        e (engine/engine {:log lg :vocab admitting :policies {}})]
    (log/append! lg [(ev "w1" 1 1)])
    (engine/step! e)
    (let [before (engine/value e)]
      (engine/halt! e)
      (is (= :unavailable (get-in (engine/read-value e before :st {}) [:failed :rule]))))))

(deftest an-out-of-order-row-is-tried-once-however-long-the-log-after-it
  ;; an ordered fold's input is append-only, so nothing later mends it: trying it again at every
  ;; position that reaches its group would cost the square of the log after it
  (let [lg (log/in-memory with-dependents) tried (atom 0) repaired @#'engine/repaired-whole
        g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (run! #(log/append! lg [%]) [(ev "w1" 100 5) (ev "w1" 1 5)])
      (dotimes [i 200] (log/append! lg [(ev "w1" (+ 200 i) 1)]))
      (with-redefs [engine/repaired-whole (fn [& a] (swap! tried inc) (apply repaired a))]
        (is (= {:rel :st :rule :out-of-order :pos 2}
               (select-keys (:failed (store/cold-start {:log lg :vocab with-dependents :store g})) [:rel :rule :pos]))))
      (is (<= @tried 1))
      (finally (groups/close-store! g)))))

;; An ordered fold whose groups span keys: its :add refuses a 13 before the group's sum reached 5, so
;; a row ordered before the 13 mends it.
(defn tally-add [acc {:keys [v]}]
  (if (and (= 13 v) (< acc 5)) (throw (ex-info "13 too early" {})) (+ acc v)))
(defn tally-extract [acc [k]] {:k k :sum acc})

(def ^:private with-tally
  (:ok (vocab/vocabulary
        (-> decl
            (assoc-in [:base :mark] {:key [:s :n] :attrs {:s :string :n :int :k :string :v :int} :append-only true})
            (assoc-in [:derived :tally] {:group [:k] :key [:k] :reads {:m {:rel :mark}}
                                         :fold {:init 0 :add `tally-add :extract `tally-extract :order `by-n}})
            (assoc :admission {:attr :s :admits `admits?} :residency {})))))

(defn- mark [s n v] {:op :assert :rel :mark :key [s n] :row {:s s :n n :k "a" :v v}})

(deftest a-key-admitted-while-an-ordered-fold-is-out-brings-it-its-older-rows
  (let [lg (log/in-memory with-tally) g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (run! #(log/append! lg %)
            [[(ev "x1" 1 5) (mark "x1" 5 1)] [(mark "w1" 10 1)] [(mark "w1" 30 13)]
             [(claim "w1" 31 "x1")] [(mark "w1" 20 9)]])
      (let [r (store/cold-start {:log lg :vocab with-tally :store g})]
        (is (:ok r) (pr-str r))
        (when-let [e (:ok r)]
          (is (= {["a"] {:k "a" :sum 24}} (:ok (engine/read-rel e :tally {}))))))
      (finally (groups/close-store! g)))))

(deftest a-row-an-ordered-fold-refuses-is-tried-again-only-for-one-ordered-before-it
  (let [lg (log/in-memory with-tally) tried (atom 0) repaired @#'engine/repaired-whole
        g (groups/open-store (str (tmp) "/store.db"))]
    (try
      (run! #(log/append! lg [%]) [(mark "w1" 10 1) (mark "w1" 30 13)])
      (dotimes [i 200] (log/append! lg [(mark "w1" (+ 100 i) 1)]))
      (log/append! lg [(mark "w1" 20 9)])
      (with-redefs [engine/repaired-whole (fn [& a] (swap! tried inc) (apply repaired a))]
        (is (= {["a"] {:k "a" :sum 223}}
               (:ok (engine/read-rel (:ok (store/cold-start {:log lg :vocab with-tally :store g})) :tally {})))))
      (is (= 2 @tried) "once when it failed, once when an earlier row came")
      (finally (groups/close-store! g)))))

;; Random stretches over folds whose groups span streams: every row before the last transaction is
;; worth nothing, so a 13 refuses its group from where it lands until that transaction mends it, and
;; the x streams a claim names meanwhile bring the group rows older than its newest.
(def ^:private span-gen
  (gen/vector (gen/tuple (gen/vector fact-gen 0 2)
                         (gen/vector (gen/tuple (gen/one-of [w-gen x-gen]) (gen/elements ["a" "b"])
                                                (gen/frequency [[4 (gen/return 0)] [1 (gen/return 13)]]))
                                     0 3))
              1 18))

(defn- spanning-start-reads-as-the-twin? [g cut]
  (let [facts (txs-of (map (fn [[fs _]] [fs nil]) g))
        marks (map-indexed (fn [p [_ ms]]
                             (map-indexed (fn [i [s k v]]
                                            (let [n (+ (* 10 p) i (if (= 13 v) 1000 0))]
                                              {:op :assert :rel :mark :key [s n] :row {:s s :n n :k k :v v}}))
                                          ms))
                           g)
        refused? #(= 13 (:v (:row %)))
        ends (for [k ["a" "b"]] {:op :assert :rel :mark :key [(str "w-" k) 900] :row {:s (str "w-" k) :n 900 :k k :v 5}})
        lg (log/in-memory with-tally) tlg (log/in-memory with-tally)
        rows (fn [e] (into {} (for [rel (conj compared :tally)] [rel (:ok (engine/read-rel e rel {}))])))
        store (groups/open-store (str (tmp) "/store.db"))]
    (try
      ;; `cut` is where a running engine stopped and flushed: the start goes on from its checkpoint,
      ;; the streams read by then away in the store
      (let [e (:ok (store/cold-start {:log lg :vocab with-tally :store store}))]
        (doseq [[i f ms] (map vector (range) facts marks)]
          (log/append! lg (into (vec f) ms))
          (when (< i cut) (engine/step! e)))
        (engine/flush! e))
      (log/append! lg (vec ends))
      (doseq [[f ms] (map vector facts marks)] (log/append! tlg (into (vec f) (remove refused?) ms)))
      (log/append! tlg (into (vec ends) (comp cat (filter refused?)) marks))
      (let [twin (engine/engine {:log tlg :vocab with-tally})
            stepped (engine/step! twin)
            start (store/cold-start {:log lg :vocab with-tally :store store})]
        (or (and (:ok stepped) (:ok start) (= (rows twin) (rows (:ok start))))
            (do (println "differs" (:failed start) (:failed stepped) "\n twin " (rows twin)
                         "\n start" (some-> (:ok start) rows))
                false)))
      (finally (groups/close-store! store)))))

(deftest a-start-past-failures-of-a-fold-that-spans-streams-reads-as-one-that-met-none
  (let [r (tc/quick-check 300 (prop/for-all [g span-gen cut (gen/choose 0 18)] (spanning-start-reads-as-the-twin? g cut))
                          :seed 20261222)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :seed :fail])))))

;; ── traces and explanation [traces-are-group-level] ──────────────────────────

(deftest a-pass-through-union-is-explained-by-its-inputs-rows
  (let [attrs {:id :string :v :int}
        decl {:base {:a {:key [:id] :attrs attrs} :b {:key [:id] :attrs attrs}}
              :derived {:u {:union [:a :b] :key [:id]}}}
        put (fn [rel id v] {:op :assert :rel rel :key [id] :row {:v v}})]
    (doseq [[what decl] {"no other reader indexing its inputs" decl
                         "another reader indexing one"
                         (assoc-in decl [:derived :n] {:group-by {:from :a :by [:id] :agg {:n :count}}})}]
      (testing what
        (let [v (:ok (vocab/vocabulary decl))
              lg (log/in-memory v)
              e (engine/engine {:log lg :vocab v :policies {}})
              explained #(let [r (trace/explain e :u [%])]
                           (if (:ok r) (into #{} (mapcat val) (:ok r)) r))]
          (log/append! lg [(put :a "x" 1) (put :b "y" 2)])
          (engine/step! e)
          (is (some? (get-in v [:plans :u :pass-through])))
          (is (= #{[["x"] {:id "x" :v 1}]} (explained "x")))
          (is (= #{[["y"] {:id "y" :v 2}]} (explained "y")))
          (is (= {:absent ["z"]} (explained "z")))
          (log/append! lg [{:op :retract :rel :a :key ["x"]} (put :b "x" 3)])
          (engine/step! e)
          (is (= #{[["x"] {:id "x" :v 3}]} (explained "x")) "at the input that holds it now")))))
  (testing "one of an evicted key, which explaining brings back"
    (let [v (:ok (vocab/vocabulary (assoc decl :admission {:attr :s :admits `admits?} :residency {})))
          lg (log/in-memory v)
          g (groups/open-store (str (tmp) "/store.db"))
          e (:ok (store/cold-start {:log lg :vocab v :store g}))]
      (try
        (log/append! lg [{:op :assert :rel :ev :key ["w1" 1] :row {:v 4}}])
        (engine/step! e)
        (let [before (trace/explain e :fact ["w1" 1])]
          (is (= #{[["w1" 1] {:s "w1" :n 1 :v 4}]} (into #{} (mapcat val) (:ok before))))
          (engine/evict! e ["w1"])
          (is (= before (trace/explain e :fact ["w1" 1]))))
        (finally (groups/close-store! g))))))

(deftest a-restored-group-keeps-of-its-trace-where-its-output-last-changed
  (let [v (:ok (vocab/vocabulary {:base {:p {:key [:id] :attrs {:id :string :g :string}}}
                                  :derived {:by-g {:group-by {:from :p :by [:g] :agg {:n :count}}}}}))
        lg (log/in-memory v)
        g (groups/open-store (str (tmp) "/store.db"))
        start #(:ok (store/cold-start {:log lg :vocab v :store g}))
        put (fn [id grp] (log/append! lg [{:op :assert :rel :p :key [id] :row {:g grp}}]))
        traced (fn [e grp] (get-in (engine/value e) [:state :rels :by-g [grp] :trace]))
        n (fn [e grp] (get-in (engine/read-rel e :by-g {}) [:ok [grp] :n]))]
    (try
      (put "1" "x")
      (put "2" "y")
      (let [e (start)
            held (mapv #(traced e %) ["x" "y"])]
        (is (= #{:reads :def :changed-at :verified-at} (set (keys (first held)))))
        (engine/flush! e)
        (let [e (start)]
          (is (= (mapv #(select-keys % [:changed-at]) held) (mapv #(traced e %) ["x" "y"])))
          (put "3" "x")
          (engine/step! e)
          (is (= [2 1] [(n e "x") (n e "y")]) "a step repairs a restored group by what moved, not by its trace")
          (is (= #{:reads :def :changed-at :verified-at} (set (keys (traced e "x")))) "and traces it whole again")
          (is (= (select-keys (second held) [:changed-at]) (traced e "y")) "the other's is as it was restored")))
      (finally (groups/close-store! g)))))

(deftest a-group-back-from-eviction-is-stale-until-it-is-computed-again
  (let [v (:ok (vocab/vocabulary {:base {:ev {:key [:s :n] :attrs {:s :string :n :int}}}
                                  :derived {:by-s {:group-by {:from :ev :by [:s] :agg {:c :count}}}}
                                  :admission {:attr :s :admits `admits?} :residency {}}))
        lg (log/in-memory v)
        g (groups/open-store (str (tmp) "/store.db"))
        put (fn [n] (log/append! lg [{:op :assert :rel :ev :key ["w1" n] :row {}}]))
        whole #{:reads :def :changed-at :verified-at}]
    (try
      (let [e (:ok (store/cold-start {:log lg :vocab v :store g}))
            traced #(get-in (engine/value e) [:state :rels :by-s ["w1"] :trace])
            stale? #(trace/stale? (traced) (get-in (engine/value e) [:state :moved]) (get-in v [:hashes :by-s]))]
        (put 1)
        (engine/step! e)
        (let [held (traced)]
          (is (= whole (set (keys held))))
          (is (not (stale?)))
          (engine/evict! e ["w1"])
          (is (nil? (traced)) "its group left with its key")
          (is (= {["w1"] {:s "w1" :c 1}} (:ok (engine/read-rel e :by-s {:s "w1"}))) "its rows are current")
          (is (= (select-keys held [:changed-at]) (traced)))
          (is (stale?)))
        (put 2)
        (engine/step! e)
        (is (= whole (set (keys (traced)))) "a step traces it whole again")
        (is (not (stale?))))
      (finally (groups/close-store! g)))))
