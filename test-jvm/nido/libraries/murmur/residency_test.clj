(ns nido.libraries.murmur.residency-test
  "Residency: an engine that evicts keys to its per-group store and faults them back in derives,
   at every position, what a plain engine derives over the log restricted to the keys read —
   INCREMENTAL = RECOMPUTE = BATCH under random eviction, the end-fact and idle tiers' sweeps,
   fault-in on write, during a step and on a keyed read, a key that starts being read (named by a
   claim, or admitted by name), and a cold start from the store at a random cut.

   The vocabulary exercises every path: a per-key ordered fold over a pass-through union; a fold
   over a base relation read only as operations; a group function over kept base rows; a select and
   a join across keys — a workstream's claim names a loop, so a loop is read only once a claim names
   it, and the join, keyed by the loop but read by the workstream, is owned by no key and stays resident; a
   project fold no key owns, and one keeping its rows; an ordered fold across keys, keeping none; and a broadcast under a tier, whose group may
   go cold only when its tier reads it so."
  (:require [clojure.string :as str]
            [clojure.data] [clojure.test :refer [deftest is testing]]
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

(def ^:private stream-key {:ws :string :tx :int :i :int :f :keyword})

(def families
  {:ev {:kind :keyword :n :int}
   :claim {:loop :string}
   :life {:how :keyword}
   :loop-ended {:status :keyword}
   :main {:project :string :commit :int}
   :note {:text :string}})

(defn project-of [ws] (second (re-find #"^(?:[a-z]+:)?([a-z]+)" ws)))
(defn tx-order [row] [(:tx row) (:i row)])
(defn st-add [acc row]
  (let [acc (or acc {:count 0 :sum 0})]
    (case (:f row)
      :ev (-> acc (update :count inc) (update :sum + (:n row)) (assoc :last (:kind row)))
      :claim (assoc acc :loop (:loop row))
      :life (assoc acc :closed (= :closed (:how row)))
      :loop-ended (assoc acc :ended true)
      :note (update acc :notes (fnil inc 0))
      :main (update acc :mains (fnil inc 0))
      acc)))
(defn st-extract [acc [ws]] (when acc (assoc acc :ws ws :project (project-of ws))))
(defn count-add [acc row] (+ acc (:n row)))
(defn count-extract [acc [ws]] {:ws ws :total acc})
(defn notes-row [{:keys [ws]} {:keys [n]}] [{:ws ws :notes (vec (sort (map :text (vals n))))}])
(defn claiming? [row] (some? (:loop row)))
(defn loop-sum [{:keys [ws]} {:keys [s]}] (for [r (vals s)] {:ws ws :total (:sum r) :ended (boolean (:ended r))}))
(defn main-add [acc row] (max (or acc 0) (:commit row)))
(defn main-extract [acc [p]] {:project p :commit acc})
(defn top-add [_ _ ms] (vec (take 3 (map :commit (reverse (vals ms))))))
(defn top-extract [acc [p]] (when (seq acc) {:project p :top acc}))
(defn fact-order [row] [(:tx row) (:i row) (:ws row)])
(defn seen-add [acc row] (conj acc [(:tx row) (:i row)]))
(defn seen-extract [acc [f]] {:f f :seen acc})
(defn closed-row [{:keys [ws project]} {:keys [s]}] (for [r (vals s) :when (:closed r)] {:ws ws :project project}))
(defn rebase-row [{:keys [ws project]} {:keys [s main]}]
  (for [r (vals s) :when (not (:closed r))]
    {:ws ws :project project :behind (- (or (:commit (first (vals main))) 0) (:sum r))}))
(defn board-row [{:keys [ws]} {:keys [s p n]}]
  (when-let [r (first (vals s))]
    [{:ws ws :count (:count r) :progress (vec (sort (map #(or (:total %) -1) (vals p))))
      :notes (count (:notes (first (vals n))))}]))

(defn read-kind? [ws] (or (str/includes? ws "/ws-") (str/starts-with? ws "journal:")))
(defn ends [f row]
  (case f
    :life (case (:how row) :closed :end :reopened :reopen nil)
    :loop-ended :end
    nil))
(defn clock [changes] (some #(when (= :meta (:rel %)) (get-in % [:row :at])) changes))

(def decl
  {:base (assoc (update-vals families (fn [a] {:key [:ws :tx :i] :attrs (merge stream-key a) :append-only true}))
                :meta {:key [:c] :attrs {:c :int :at :int} :append-only true})
   :derived
   {:fact {:union (vec (sort (keys families))) :key [:ws :tx :i]}
    :st {:group [:ws] :key [:ws] :reads {:f {:rel :fact}}
         :fold {:init nil :add `st-add :extract `st-extract :order `tx-order}}
    :ev-count {:group [:ws] :key [:ws] :reads {:e {:rel :ev}} :fold {:init 0 :add `count-add :extract `count-extract}}
    :notes {:group [:ws] :key [:ws] :fn `notes-row :reads {:n {:rel :note :bounded 1000}}}
    :claims {:select {:from :st :where `claiming?}}
    :loop-sum {:group [:ws] :key [:ws] :fn `loop-sum :reads {:s {:rel :st :bounded 1}}}
    :claim-progress {:join {:left :claims :right :loop-sum :on [[:loop :ws]] :bounded {:left 64}} :key [:ws :loop]}
    :proj-main {:group [:project] :key [:project] :reads {:m {:rel :main :by [:project] :on [:project]}}
                :fold {:init nil :add `main-add :extract `main-extract}}
    :top-commits {:group [:project] :key [:project] :reads {:m {:rel :main :by [:project] :on [:project]}}
                  :fold {:init [] :add `top-add :retract `top-add :extract `top-extract :needs-rows true :order `tx-order}}
    ;; an ordered fold across keys, keeping no rows: a key read late reaches it behind what it was handed
    :seen {:group [:f] :key [:f] :reads {:x {:rel :fact :by [:f] :on [:f]}}
           :fold {:init [] :add `seen-add :extract `seen-extract :order `fact-order}}
    :closed-tier {:group [:ws :project] :key [:ws :project] :fn `closed-row
                  :reads {:s {:rel :st :by [:ws :project] :on [:ws :project] :bounded 1}}}
    :rebase {:group [:ws :project] :key [:ws :project] :fn `rebase-row :tier :closed-tier
             :reads {:s {:rel :st :by [:ws :project] :on [:ws :project] :bounded 1}
                     :main {:rel :proj-main :by [:project] :on [:project] :broadcast true :bounded 1}}}
    :board {:group [:ws] :key [:ws] :fn `board-row
            :reads {:s {:rel :st :bounded 1} :p {:rel :claim-progress :bounded 64} :n {:rel :notes :bounded 1}}}}})

(def resident (:ok (vocab/vocabulary (assoc decl :admission {:attr :ws :admits `read-kind?}
                                            :residency {:ends `ends :clock `clock :idle-ms (* 12 3600000)}))))
(def plain (:ok (vocab/vocabulary decl)))

(def compared [:fact :note :st :ev-count :notes :claims :loop-sum :claim-progress :proj-main :top-commits :seen :closed-tier :rebase :board])

;; ── the log ──────────────────────────────────────────────────────────────────

(def ^:private wss (vec (concat (for [i (range 6)] (str "p/ws-" i)) (for [i (range 3)] (str "q/ws-" i)))))
(def ^:private loops (vec (for [p ["p" "q"] i (range 3)] (str "loop:" p "/l" i))))
(def ^:private journals ["journal:p" "journal:q"])
(def ^:private operator "operator:clutch")
(def ^:private late "operator:late")

(defn- gen-fact [^java.util.Random r]
  (let [pick (fn [v] (nth v (.nextInt r (count v)))) x (.nextInt r 100)]
    (cond
      (< x 45) [(pick (conj (into wss loops) operator)) :ev {:kind (pick [:a :b :c]) :n (.nextInt r 10)}]
      (< x 55) [(pick wss) :claim {:loop (pick loops)}]
      (< x 63) [(pick wss) :life {:how (pick [:closed :closed :reopened])}]
      (< x 68) [(pick loops) :loop-ended {:status :done}]
      (< x 78) [(pick journals) :main {:project (pick ["p" "q"]) :commit (.nextInt r 1000)}]
      :else [(pick (into wss loops)) :note {:text (str "t" (.nextInt r 50))}])))

(defn- generate [seed n]
  (let [r (java.util.Random. seed)]
    (loop [pos 1 at 1000000000000 out []]
      (if (> pos n)
        out
        (let [facts (cond-> (vec (repeatedly (inc (.nextInt r 3)) #(gen-fact r)))
                      (and (> pos (quot n 4)) (< (.nextInt r 10) 2)) (conj [late :ev {:kind :a :n (.nextInt r 10)}]))
              at (+ at (* 60000 (.nextInt r 180)))]
          (recur (inc pos) at
                 (conj out (into [{:op :assert :rel :meta :key [pos] :row {:at at}}]
                                 (map-indexed (fn [i [ws f row]]
                                                {:op :assert :rel f :key [ws pos i] :row (merge row {:ws ws :tx pos :i i :f f})}))
                                 facts))))))))

;; ── the reference, from the log alone ────────────────────────────────────────

(defn- read-at
  "The keys read once position `pos` is applied: the kinds read; every loop some stream's newest
   claim named at a whole position by then — a claim another in the same transaction replaced named
   nothing a read saw; the operator stream once admitted by name (at n/2); the late stream, read by
   key from the first position on."
  [txs pos n]
  (let [named (second (reduce (fn [[newest named] cs]
                                (let [newest (reduce (fn [m c] (if (= :claim (:rel c)) (assoc m (get-in c [:row :ws]) (get-in c [:row :loop])) m))
                                                     newest cs)]
                                  [newest (into named (vals newest))]))
                              [{} #{}] (take pos txs)))]
    (fn [ws] (or (read-kind? ws) (contains? named ws) (= late ws) (and (>= pos (quot n 2)) (= operator ws))))))

(defn- reference [txs pos read?]
  (let [lg (log/in-memory plain)]
    (doseq [cs (take pos txs)] (log/append! lg (filterv #(or (= :meta (:rel %)) (read? (get-in % [:row :ws]))) cs)))
    (let [e (engine/engine {:log lg :vocab plain :policies {}})]
      (engine/batch! e)
      (into {} (for [rel compared] [rel (:ok (engine/read-rel e rel {}))])))))

;; ── one seed ─────────────────────────────────────────────────────────────────

(def ^:private policy-sets
  "Materializations a start picks from: a relation nothing reads :lazy or :none, and — :st — a :lazy
   one other relations read, maintained all the same."
  [{}
   {:board {:policy :lazy :evict {:max-groups 2}} :ev-count {:policy :none} :rebase {:policy :lazy} :st {:policy :lazy}}
   {:board {:policy :none} :ev-count {:policy :lazy :evict {:max-groups 1}} :seen {:policy :lazy} :top-commits {:policy :lazy}}])

(declare bumped)

(defn- run-seed
  "One seed's run, every start under a materialization `policies-of` picks with the run's random,
   and the declaration `vocab-of` picks — `resident` unless it is given."
  ([seed n policies-of] (run-seed seed n policies-of (constantly nil)))
  ([seed n policies-of vocab-of]
  (let [txs (generate seed n)
        dir (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)))
        lg (log/open (str dir "/log.db") resident)
        _ (doseq [cs txs] (log/append! lg cs))
        cap (atom 0)
        capped (assoc-in lg [:storage :read]
                         (let [rd (get-in lg [:storage :read])]
                           (fn [from limit] (let [m (- @cap from)] (if (pos? m) (rd from (if limit (min limit m) m)) [])))))
        g (groups/open-store (str dir "/store.db"))
        r (java.util.Random. (+ 7919 seed))
        start (fn [] (:ok (store/cold-start {:log capped :vocab (or (vocab-of r) resident) :store g :policies (policies-of r)})))
        e (atom (start))
        bad (atom [])
        acts (atom {})
        pinned (atom nil)]
    (try
      (doseq [pos (range 1 (inc n))]
        (reset! cap pos)
        (let [s (engine/step! @e)]
          (when (:failed s) (swap! bad conj {:pos pos :failed (:failed s)})))
        (when (= 1 pos) (engine/read-rel @e :st {:ws late}))
        (when (= pos (quot n 2)) (engine/admit! @e [operator]))
        (let [x (.nextInt r 100)
              st (:state (engine/value @e))
              residents (vec (sort (remove (or (:evicted st) #{}) (keys (:dir st)))))]
          (cond
            (and (< x 12) (seq residents))
            (do (swap! acts update :evict (fnil inc 0))
                (engine/evict! @e (repeatedly (inc (.nextInt r 3)) #(nth residents (.nextInt r (count residents))))))
            (< x 20) (do (swap! acts update :sweep (fnil inc 0)) (engine/sweep! @e))
            (< x 30) (do (swap! acts update :keyed-read (fnil inc 0))
                         (engine/read-rel @e (nth [:st :board :notes :loop-sum :ev-count] (.nextInt r 5))
                                          {:ws (nth wss (.nextInt r (count wss)))}))
            (< x 34) (do (swap! acts update :restart (fnil inc 0))
                         (engine/flush! @e)
                         (reset! e (start)))
            :else nil))
        (when (or (zero? (mod pos 20)) (= pos n))
          (let [ref (reference txs pos (read-at txs pos n))]
            (doseq [rel compared
                    :let [got (:ok (engine/read-rel @e rel {}))]
                    :when (not= got (get ref rel))]
              (swap! bad conj {:pos pos :rel rel
                               :only-got (vec (take 2 (remove (set (get ref rel)) got)))
                               :only-ref (vec (take 2 (remove (set got) (get ref rel))))}))
            ;; a value held since the last look still answers its own position
            (when-let [[v then at] @pinned]
              (doseq [rel compared
                      :let [got (:ok (engine/read-value @e v rel {}))]
                      :when (not= got (get then rel))]
                (swap! bad conj {:pos pos :pinned-at at :rel rel})))
            (reset! pinned [(engine/value @e) ref pos]))))
      {:seed seed :bad @bad :acts @acts
       :evicted (count (:evicted (:state (engine/value @e)))) :pinned (:pinned (:state (engine/value @e)) 0)}
      (finally (groups/close-store! g) (log/close! lg))))))

(deftest a-resident-engine-derives-what-a-plain-one-does-over-the-keys-read
  (let [rs (vec (for [s (range 1 13)] (run-seed s 240 (constantly {}))))
        acts (apply merge-with + (map :acts rs))]
    (testing "every act was taken"
      (is (every? #(pos? (get acts % 0)) [:evict :sweep :keyed-read :restart]) (pr-str acts))
      (is (some (comp pos? :pinned) rs) "some group was pinned"))
    (doseq [{:keys [seed bad]} rs]
      (is (empty? bad) (str "seed " seed ": " (pr-str (take 3 bad)))))))

(deftest so-does-one-whose-relations-are-lazy-or-computed-on-read
  (doseq [s (range 30 38)
          :let [{:keys [bad]} (run-seed s 240 (fn [^java.util.Random r] (nth policy-sets (.nextInt r (count policy-sets)))))]]
    (is (empty? bad) (str "seed " s ": " (pr-str (take 3 bad))))))

(defn ten-times [acc [ws]] {:ws ws :total (* 10 acc)})
(defn fact-texts [{:keys [ws]} {:keys [f]}] [{:ws ws :texts (vec (sort (keep :text (vals f))))}])

(defn- residency [d]
  (:ok (vocab/vocabulary (assoc d :admission {:attr :ws :admits `read-kind?}
                                  :residency {:ends `ends :clock `clock :idle-ms (* 12 3600000)}))))
(defn- rows-of [e] (into {} (for [rel compared] [rel (:ok (engine/read-rel e rel {}))])))

(deftest keys-stored-under-another-definition-are-recomputed-from-the-log
  (let [d2 (assoc-in decl [:derived :ev-count :fold :extract] `ten-times)
        v2 (residency d2)
        txs (generate 5 120)
        lg (log/in-memory resident)
        evict-all! (fn [e] (engine/evict! e (vec (keys (:dir (:state (engine/value e)))))))
        mk (fn [] (let [g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))]
                    [g (:ok (store/cold-start {:log lg :vocab resident :store g}))]))]
    (doseq [cs txs] (log/append! lg cs))
    (let [[g e] (mk) expect (update (rows-of e) :ev-count update-vals #(update % :total * 10))]
      (evict-all! e)
      (testing "a cold start over them keeps the cut; a whole read answers the new definition"
        (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})]
          (is (= 120 from))
          (is (= expect (rows-of e2)))))
      (testing "so does a keyed read, one key at a time, and what no key owns counts nothing twice"
        (let [e2 (:ok (store/cold-start {:log lg :vocab v2 :store g}))
              [ws] (ffirst (:ev-count expect))]
          (is (= {[ws] (get-in expect [:ev-count [ws]])} (:ok (engine/read-rel e2 :ev-count {:ws ws}))))
          (is (not (contains? (:evicted (:state (engine/value e2))) ws)))
          (testing "what is stale stays so across another flush and start"
            (engine/flush! e2)
            (let [e3 (:ok (store/cold-start {:log lg :vocab v2 :store g}))]
              (is (= expect (rows-of e3)))
              (evict-all! e3)
              (is (= expect (rows-of e3)) "and evicted again, they are restored")))))
      (groups/close-store! g))
    (testing "a running engine rebuilt while keys are evicted answers the new definition of every key"
      (let [[g e] (mk) expect (update (rows-of e) :ev-count update-vals #(update % :total * 10))]
        (evict-all! e)
        (is (= {:ok {:rebuilt [:ev-count]}} (store/rebuild! e v2)))
        (is (= expect (rows-of e)))
        (evict-all! e)
        (is (= expect (rows-of e)))
        (groups/close-store! g)))))

(deftest a-union-s-rows-leave-and-return-with-their-key
  (let [v (residency (assoc-in decl [:derived :texts] {:group [:ws] :key [:ws] :fn `fact-texts
                                                       :reads {:f {:rel :fact :by [:ws] :on [:ws] :bounded 1000}}}))
        lg (log/in-memory v)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab v :store g}))
        note (fn [pos text] [{:op :assert :rel :note :key ["p/ws-1" pos 0] :row {:ws "p/ws-1" :tx pos :i 0 :f :note :text text}}])]
    (log/append! lg (note 1 "a"))
    (engine/step! e)
    (engine/evict! e ["p/ws-1"])
    (is (empty? (get-in (engine/value e) [:state :idx [:fact [:ws]]])) "the union's slice leaves memory")
    (let [e (:ok (store/cold-start {:log lg :vocab v :store g}))]
      (log/append! lg (note 2 "b"))
      (engine/step! e)
      (is (= {["p/ws-1"] {:ws "p/ws-1" :texts ["a" "b"]}} (:ok (engine/read-rel e :texts {})))))
    (groups/close-store! g)))

(deftest an-evicted-group-s-accumulator-is-read-as-if-it-never-left
  (let [lg (log/in-memory resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab resident :store g}))
        ws "p/ws-1"
        ev (fn [pos n] [{:op :assert :rel :ev :key [ws pos 0] :row {:ws ws :tx pos :i 0 :f :ev :kind :a :n n}}])
        evicted? #(contains? (get-in (engine/value e) [:state :evicted]) ws)]
    (try
      (log/append! lg (ev 1 5))
      (engine/step! e)
      (is (= 5 (engine/fold-accumulator (engine/value e) :ev-count [ws])))
      (engine/evict! e [ws])
      (let [held (engine/value e)]
        (is (evicted?))
        (is (= 5 (engine/fold-accumulator held :ev-count [ws])))
        (is (not (evicted?)) "the read made the key resident")
        (log/append! lg (ev 2 3))
        (engine/step! e)
        (engine/evict! e [ws])
        (testing "a value from before the store moved on answers its own position"
          (is (= 5 (engine/fold-accumulator held :ev-count [ws]))))
        (testing "after a cold start"
          (engine/evict! e [ws])
          (let [e2 (:ok (store/cold-start {:log lg :vocab resident :store g}))]
            (is (= 8 (engine/fold-accumulator (engine/value e2) :ev-count [ws])))))
        (testing "a halted engine refuses it, and does not answer that there is none"
          (engine/halt! e)
          (is (= :unavailable (try (engine/fold-accumulator held :ev-count [ws])
                                   (catch clojure.lang.ExceptionInfo x (get-in (ex-data x) [:failure :rule])))))
          (is (:ok (engine/restart! e)))
          (is (= 8 (engine/fold-accumulator (engine/value e) :ev-count [ws])))))
      (finally (groups/close-store! g) (log/close! lg)))))

(deftest a-key-s-last-base-row-retracted-leaves-the-store
  (let [v (:ok (vocab/vocabulary {:base {:n {:key [:ws :i] :attrs {:ws :string :i :int}}}
                                  :derived {:c {:group-by {:from :n :by [:ws] :agg {:n :count}}}}
                                  :admission {:attr :ws :admits `read-kind?} :residency {}}))
        lg (log/in-memory v)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab v :store g}))]
    (log/append! lg [{:op :assert :rel :n :key ["p/ws-1" 1] :row {}}])
    (engine/step! e) (engine/flush! e)
    (log/append! lg [{:op :retract :rel :n :key ["p/ws-1" 1]}])
    (engine/step! e) (engine/flush! e)
    (let [e2 (:ok (store/cold-start {:log lg :vocab v :store g}))]
      (is (= {} (:ok (engine/read-rel e2 :n {}))))
      (is (= {} (:ok (engine/read-rel e2 :c {:ws "p/ws-1"}))))
      (is (= {} (:ok (engine/read-rel e2 :n {})))))
    (groups/close-store! g)))

(defn- temp-store [] (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db")))
(defn- fact [ws pos f row] {:op :assert :rel f :key [ws pos 0] :row (merge row {:ws ws :tx pos :i 0 :f f})})
(defn behind-sum [{:keys [project]} {:keys [r]}] [{:project project :n (count r)}])
(defn rebase-all [{:keys [ws project]} {:keys [s main]}]
  (for [r (vals s)] {:ws ws :project project :behind (- (or (:commit (first (vals main))) -1) (:sum r))}))

(deftest a-key-recomputed-under-a-changed-union-fails-where-two-inputs-hold-one-row-key
  (let [v (fn [inputs]
            (:ok (vocab/vocabulary
                  {:base (into {} (for [b [:a :b]] [b {:key [:ws :i] :attrs {:ws :string :i :int :n :int} :append-only true}]))
                   :derived {:u {:union inputs :key [:ws :i]}
                             :u-count {:group [:ws] :key [:ws] :reads {:e {:rel :u}}
                                       :fold {:init 0 :add `count-add :extract `count-extract}}
                             :b-count {:group [:ws] :key [:ws] :reads {:e {:rel :b}}
                                       :fold {:init 0 :add `count-add :extract `count-extract}}}
                   :admission {:attr :ws :admits `some?} :residency {:ends `ends :clock `clock}})))
        before (v [:a])
        after (v [:a :b])
        lg (log/in-memory before)
        g (temp-store)
        put (fn [rel ws i n] {:op :assert :rel rel :key [ws i] :row {:n n}})
        _ (log/append! lg [(put :a "x" 1 1) (put :b "x" 1 2) (put :a "y" 1 3) (put :b "y" 2 4)])
        e (engine/engine {:log lg :vocab before :policies {} :store g})]
    (is (:ok (engine/batch! e)))
    (engine/flush! e)
    (let [failure {:rel :u :rule :duplicate-key}
          kind #(select-keys (:failed %) [:rel :rule])
          start #(:ok (engine/from-store {:log lg :vocab after :policies {} :store g}))]
      (is (= failure (kind (engine/batch! (engine/engine {:log lg :vocab after :policies {}})))) "the log folded anew")
      (doseq [[rel where] [[:u {:ws "x"}] [:u-count {:ws "x"}] [:u {}]]]
        (is (= failure (kind (engine/read-rel (start) rel where))) (pr-str rel where)))
      (testing "a key whose inputs hold distinct row keys is recomputed"
        (is (= {["y" 1] {:ws "y" :i 1 :n 3} ["y" 2] {:ws "y" :i 2 :n 4}}
               (:ok (engine/read-rel (start) :u {:ws "y"}))))))))

(deftest a-cold-group-stays-cold-across-a-restart
  (doseq [[why d] {"its tier leaves with it" decl
                   "pinned by a reader that does not slice by its owner, its tier away"
                   (-> decl
                       (assoc-in [:derived :rebase :fn] `rebase-all)
                       (assoc-in [:derived :by-project]
                                 {:group [:project] :key [:project] :fn `behind-sum
                                  :reads {:r {:rel :rebase :by [:project] :on [:project] :bounded 100}}}))}]
    (testing why
      (let [v (residency d) lg (log/in-memory v) g (temp-store)
            e (:ok (store/cold-start {:log lg :vocab v :store g}))
            step! (fn [e changes] (log/append! lg changes) (let [r (engine/step! e)] (is (:ok r)) r))
            evicted (fn [e] (:evicted (:state (engine/value e))))]
        (step! e [(fact "p/ws-1" 1 :ev {:kind :a :n 1}) (fact "p/ws-2" 1 :ev {:kind :a :n 2})])
        (step! e [(fact "p/ws-1" 2 :life {:how :closed}) (fact "journal:p" 2 :main {:project "p" :commit 10})])
        (engine/evict! e ["p/ws-1"])
        (let [before (:ok (engine/read-rel e :rebase {}))]
          (step! e [(fact "journal:p" 3 :main {:project "p" :commit 20})])
          (is (contains? (evicted e) "p/ws-1") "before a restart")
          (engine/flush! e)
          (let [e (:ok (store/cold-start {:log lg :vocab v :store g}))]
            (step! e [(fact "journal:p" 4 :main {:project "p" :commit 30})])
            (is (contains? (evicted e) "p/ws-1") "the broadcast's change faults no cold key in")
            (let [after (:ok (engine/read-rel e :rebase {}))]
              (is (= (get before ["p/ws-1" "p"]) (get after ["p/ws-1" "p"])) "nor changes it")
              (is (= 28 (:behind (get after ["p/ws-2" "p"]))) "a hot group is repaired"))
            (testing "a fact of its own wakes it to the broadcast's value now"
              (step! e [(fact "p/ws-1" 5 :life {:how :reopened})])
              (is (= 29 (:behind (get (:ok (engine/read-rel e :rebase {})) ["p/ws-1" "p"])))))))
        (groups/close-store! g)))))

(def ^:private counted
  (delay (:ok (vocab/vocabulary {:base {:n {:key [:ws :i] :attrs {:ws :string :i :int :project :string}}}
                                 :derived {:per-project {:group-by {:from :n :by [:project] :agg {:n :count}}}
                                           :per-ws {:group-by {:from :n :by [:ws] :agg {:n :count}}}}
                                 :admission {:attr :ws :admits `string?} :residency {}}))))
(defn- n-row [ws i project] {:op :assert :rel :n :key [ws i] :row {:project project}})

(deftest a-group-is-owned-by-the-admission-attribute-not-by-an-equal-value
  (let [v @counted lg (log/in-memory v) g (temp-store)
        e (:ok (store/cold-start {:log lg :vocab v :store g}))]
    (log/append! lg [(n-row "a" 1 "a")])
    (engine/step! e)
    (engine/evict! e ["a"])
    (log/append! lg [(n-row "b" 1 "a")])
    (engine/step! e)
    (is (= [2] (map :n (vals (:ok (engine/read-rel e :per-project {:project "a"}))))))
    (is (contains? (:evicted (:state (engine/value e))) "a") "the project's group needed no key back")
    (groups/close-store! g)))

(deftest a-key-named-by-an-equal-value-is-the-key-held
  (let [v (:ok (vocab/vocabulary {:base {:n {:key [:id :i] :attrs {:id :int :i :int}}}
                                  :derived {:c {:group-by {:from :n :by [:id] :agg {:n :count}}}}
                                  :admission {:attr :id :admits `int?} :residency {}}))]
    (doseq [[evicted admitted] [[1 1N] [1N 1] [1N 1N]]]
      (testing (pr-str evicted admitted)
        (let [lg (log/in-memory v) g (temp-store)
              e (:ok (store/cold-start {:log lg :vocab v :store g}))
              rows (fn [] [(:ok (engine/read-rel e :n {})) (:ok (engine/read-rel e :c {}))
                           (:ok (engine/read-rel e :c {:id 1}))])]
          (log/append! lg [{:op :assert :rel :n :key [1 1] :row {}} {:op :assert :rel :n :key [1 2] :row {}}])
          (engine/step! e)
          (let [expect (rows)]
            (is (= 2 (count (first expect))))
            (is (= 1 (:evicted (engine/evict! e [evicted]))))
            (is (= 0 (:evicted (engine/evict! e [admitted]))) "one key, evicted already")
            (engine/admit! e [admitted])
            (is (empty? (:evicted (:state (engine/value e)))))
            (is (= expect (rows))))
          (groups/close-store! g))))))

(defn any-key? [_] true)

(deftest nil-and-false-are-keys-like-any-other
  (let [v (:ok (vocab/vocabulary {:base {:n {:key [:id :i] :attrs {:id :any :i :int}}
                                         :m {:key [:p] :attrs {:p :string :v :int}}}
                                  :derived {:c {:group-by {:from :n :by [:id] :agg {:n :count}}}
                                            :ms {:group-by {:from :m :by [:p] :agg {:n :count}}}}
                                  :admission {:attr :id :admits `any-key?} :residency {}}))
        row (fn [id i] {:op :assert :rel :n :key [id i] :row {}})]
    (doseq [k [nil false]]
      (testing (pr-str k)
        (let [lg (log/in-memory v) g (temp-store)
              e (:ok (store/cold-start {:log lg :vocab v :store g}))
              whole (fn [e] (mapv #(:ok (engine/read-rel e % {})) [:n :c :m :ms]))
              keyed (fn [e] (:ok (engine/read-rel e :c {:id k})))
              evicted #(:evicted (:state (engine/value %)))]
          (log/append! lg [(row k 1) (row "a" 1) {:op :assert :rel :m :key ["p"] :row {:v 1}}])
          (engine/step! e)
          (let [expect (whole e)]
            (is (contains? (engine/charges e) k))
            (is (= 1 (:evicted (engine/evict! e [k]))))
            (is (= expect (whole e)) "a whole read answers its rows from the store")
            (is (= {[k] {:id k :n 1}} (keyed e)) "a keyed read restores it")
            (is (empty? (evicted e)))
            (is (= expect (whole e)))
            (engine/evict! e [k])
            (let [e (:ok (store/cold-start {:log lg :vocab v :store g}))]
              (is (contains? (evicted e) k))
              (is (= expect (whole e)) "and so after a cold start"))
            (log/append! lg [(row k 2)])
            (is (:ok (engine/step! e)))
            (is (not (contains? (evicted e) k)) "a fact landing in it restores it")
            (is (= {[k] {:id k :n 2}} (keyed e))))
          (groups/close-store! g))))))

(deftest a-held-value-answers-its-own-position-when-the-store-moves-on
  (let [v @counted lg (log/in-memory v) g (temp-store)
        e (:ok (store/cold-start {:log lg :vocab v :store g}))
        rows (fn [e held rel where] (:ok (engine/read-value e held rel where)))
        all (fn [e held] (for [[rel where] [[:per-ws {}] [:per-ws {:ws "a"}] [:per-project {}] [:n {}]]] (rows e held rel where)))]
    (log/append! lg [(n-row "a" 1 "p") (n-row "b" 1 "p")])
    (engine/step! e)
    (let [expect (doall (all e (engine/value e)))]
      (engine/evict! e ["a"])
      (let [held (engine/value e)]
        (is (= expect (all e held)))
        (log/append! lg [(n-row "a" 2 "p") (n-row "b" 2 "p")])
        (engine/step! e)
        (testing "the key back in memory, the store written over, and the key evicted again"
          (is (= expect (all e held)))
          (engine/flush! e)
          (is (= expect (all e held)))
          (engine/evict! e ["a"])
          (is (= expect (all e held))))
        (testing "a state built from it is adopted at the position now"
          (is (= {:ok 2} (engine/adopt! e {:state (:state held)})))
          (is (= [2 2] (map :n (vals (:ok (engine/read-rel e :per-ws {})))))))
        (testing "a halted engine refuses what the store alone could answer"
          (engine/halt! e)
          (is (= :unavailable (get-in (engine/read-value e held :per-ws {}) [:failed :rule]))))))
    (groups/close-store! g)))

(deftest a-lazy-relations-group-count-holds-under-a-residency
  (let [v @counted lg (log/in-memory v) g (temp-store)
        start (fn [policies] (:ok (store/cold-start {:log lg :vocab v :store g :policies policies})))
        lazy {:per-ws {:policy :lazy :evict {:max-groups 1}}}
        held #(set (keys (get-in (engine/value %) [:state :rels :per-ws])))
        stored #(set (map :gkey (groups/of-rel g :per-ws)))
        all {["a"] {:ws "a" :n 1} ["b"] {:ws "b" :n 1}}]
    (log/append! lg [(n-row "a" 1 "p") (n-row "b" 1 "p")])
    (let [e (start lazy)]
      (is (= #{} (held e)) "filled on first read")
      (engine/read-rel e :per-ws {:ws "a"})
      (engine/flush! e)
      (is (= #{["a"]} (held e) (stored))))
    (testing "across a cold start, which leaves the group's key away"
      (let [e (start lazy)]
        (engine/read-rel e :per-ws {:ws "b"})
        (engine/flush! e)
        (is (= #{["b"]} (held e) (stored)))
        (testing "and a whole read of evicted keys is computed, never empty"
          (engine/evict! e ["a" "b"])
          (is (= all (:ok (engine/read-rel e :per-ws {}))))
          (is (= 1 (count (held e))))
          (engine/flush! e))))
    (testing "maintained from the next start on, every key's group is there"
      (let [e (start {})]
        (is (some? e))
        (is (= all (:ok (engine/read-rel e :per-ws {}))))))
    (groups/close-store! g)))

(defn- at-tx [pos at & facts] (into [{:op :assert :rel :meta :key [pos] :row {:at at}}] facts))
(defn- directory [e] (select-keys (:state (engine/value e)) [:dir :clock]))

(deftest a-batch-notes-each-transaction-s-clock-and-keys-as-steps-do
  (let [hour 3600000
        lg (log/in-memory resident)
        start (fn [] (let [g (temp-store)] [g (:ok (store/cold-start {:log lg :vocab resident :store g}))]))
        [g stepped] (start)]
    (doseq [tx [(at-tx 1 hour (fact "p/ws-1" 1 :ev {:kind :a :n 1}) (fact operator 1 :ev {:kind :a :n 1}))
                (at-tx 2 (* 2 hour) (fact "p/ws-2" 2 :life {:how :closed}))
                (at-tx 3 (* 20 hour) (fact "p/ws-3" 3 :ev {:kind :a :n 1}))]]
      (log/append! lg tx))
    (engine/step! stepped)
    (let [[g2 batched] (start)]
      (is (= {:ended ["p/ws-2"] :idle ["p/ws-1"]} (engine/due stepped) (engine/due batched)))
      (is (= (directory stepped) (directory batched)))
      (testing "a key read late is idle since its own last fact, and the clock does not go back"
        (engine/admit! batched [operator])
        (is (= {:last-pos 1 :last-at hour} (get-in (directory batched) [:dir operator])))
        (is (= (:clock (directory stepped)) (:clock (directory batched))))
        (is (= #{"p/ws-1" operator} (set (:idle (engine/sweep! batched))))))
      (groups/close-store! g2))
    (groups/close-store! g)))

(deftest the-directory-is-the-same-stepped-batched-or-read-late
  (doseq [seed (range 20 26)]
    (let [lg (log/in-memory resident)
          [g1 g2 g3] (repeatedly 3 temp-store)
          start (fn [g] (:ok (store/cold-start {:log lg :vocab resident :store g})))
          [early late-read] [(start g1) (start g2)]
          others (conj loops operator late)]
      (engine/admit! early others)
      (doseq [cs (generate seed 100)] (log/append! lg cs))
      (engine/step! early)
      (engine/step! late-read)
      (engine/admit! late-read others)
      (let [batched (start g3)]
        (engine/admit! batched others)
        (is (= (directory early) (directory late-read)) (str "seed " seed))
        (is (= (directory early) (directory batched)) (str "seed " seed)))
      (run! groups/close-store! [g1 g2 g3]))))

(deftest a-state-with-keys-evicted-is-whole-in-another-engine
  (let [lg (log/in-memory resident) g (temp-store) g2 (temp-store)
        rows #(into {} (for [rel compared] [rel (:ok (engine/read-rel % rel {}))]))]
    (doseq [cs (generate 11 40)] (log/append! lg cs))
    (let [e (:ok (store/cold-start {:log lg :vocab resident :store g}))
          expect (rows e)]
      (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
      (let [st (:state (engine/value e))]
        (is (seq (:evicted st)))
        (testing "over a store of its own, which never held the keys' groups"
          (let [e2 (engine/engine {:log lg :vocab resident :state st :store g2})]
            (is (= expect (rows e2)))
            (engine/flush! e2)
            (let [{e3 :ok from :from} (store/cold-start {:log lg :vocab resident :store g2})]
              (is (= 40 from))
              (is (= expect (rows e3))))))
        (testing "and over none"
          (is (= expect (rows (engine/engine {:log lg :vocab resident :state st})))))))
    (groups/close-store! g) (groups/close-store! g2)))

(deftest a-state-with-keys-evicted-computes-no-relation-across-keys-without-them
  (let [lg (log/in-memory resident) g (temp-store) g2 (temp-store)
        without (zipmap [:seen :board :ev-count] (repeat {:policy :none}))
        rows (fn [e rel] (:ok (engine/read-rel e rel {})))]
    (doseq [cs (generate 11 40)] (log/append! lg cs))
    (let [e (:ok (store/cold-start {:log lg :vocab resident :store g :policies without}))
          full (:ok (store/cold-start {:log lg :vocab resident :store (temp-store)}))
          _ (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
          st (:state (engine/value e))
          in-another (fn [policies store] (engine/engine (cond-> {:log lg :vocab resident :state st :policies policies} store (assoc :store store))))]
      (is (seq (:evicted st)))
      (doseq [store [g2 nil]]
        (testing (if store "over a store that never held them" "over none")
          (doseq [rel [:seen :board]]
            (is (= :evicted-keys (try (rows (in-another (dissoc without rel) store) rel) :computed
                                      (catch clojure.lang.ExceptionInfo x (:rule (:failure (ex-data x))))))
                (str rel ", which reads across keys, is refused, never made without them")))
          (is (= (rows full :ev-count) (rows (in-another (dissoc without :ev-count) store) :ev-count))
              "one reading its own key alone is computed as each comes back"))))
    (groups/close-store! g) (groups/close-store! g2)))

(deftest a-fact-in-a-transaction-telling-no-clock-is-as-old-as-the-log-s-clock-there
  (let [hour 3600000
        lg (log/in-memory resident)
        start (fn [] (let [g (temp-store)] [g (:ok (store/cold-start {:log lg :vocab resident :store g}))]))
        [g stepped] (start)]
    (doseq [tx [[(fact "p/ws-0" 1 :ev {:kind :a :n 1})]
                (at-tx 2 hour (fact "p/ws-1" 2 :ev {:kind :a :n 1}))
                (at-tx 3 (* 100 hour))
                (at-tx 4 (* 101 hour))
                [(fact "p/ws-2" 5 :ev {:kind :a :n 1}) (fact operator 5 :ev {:kind :a :n 1})]]]
      (log/append! lg tx))
    (engine/step! stepped)
    (let [[g2 batched] (start)]
      (is (= {:ended [] :idle ["p/ws-0" "p/ws-1"]}
             (update (engine/due stepped) :idle (comp vec sort))
             (update (engine/due batched) :idle (comp vec sort))))
      (is (= (* 101 hour) (get-in (directory stepped) [:dir "p/ws-2" :last-at])))
      (testing "a key read late alike"
        (engine/admit! batched [operator])
        (is (= {:last-pos 5 :last-at (* 101 hour)} (get-in (directory batched) [:dir operator]))))
      (groups/close-store! g2))
    (groups/close-store! g)))

(defn says [_ row] (:says row))

(deftest an-end-fact-ends-its-key-only-while-it-stands
  (let [v (:ok (vocab/vocabulary
                {:base {:m {:key [:ws :i] :attrs {:ws :string :i :int :says :keyword}}
                        :a {:key [:ws :i] :attrs {:ws :string :i :int :says :keyword} :append-only true}}
                 :derived {:cm {:group-by {:from :m :by [:ws] :agg {:n :count}}}
                           :ca {:group-by {:from :a :by [:ws] :agg {:n :count}}}}
                 :admission {:attr :ws :admits `read-kind?} :residency {:ends `says}}))
        m (fn [i s] {:op :assert :rel :m :key ["p/ws-1" i] :row {:says s}})
        a (fn [i s] (assoc (m i s) :rel :a))
        gone (fn [i] {:op :retract :rel :m :key ["p/ws-1" i]})
        late-name "operator:late"
        as-late (fn [c] (update c :key assoc 0 late-name))]
    (doseq [[why ended? txs]
            [["retracted" false [[(m 1 :end)] [(gone 1)]]]
             ["retracted in its own transaction" false [[(m 1 :end) (gone 1)]]]
             ["asserted again as no end fact" false [[(m 1 :end)] [(m 1 :other)]]]
             ["a reopening retracted leaves the end before it" true [[(m 1 :end)] [(m 2 :reopen)] [(gone 2)]]]
             ["an end retracted leaves the reopening before it" false [[(m 1 :end)] [(m 2 :reopen)] [(m 3 :end)] [(gone 3)]]]
             ["an older one retracted changes nothing" true [[(m 1 :reopen)] [(m 2 :end)] [(gone 1)]]]
             ["leaving an append-only one" true [[(a 1 :reopen)] [(a 2 :end)] [(m 1 :reopen)] [(gone 1)]]]
             ["order within a transaction" true [[(m 1 :reopen) (a 1 :end)]]]
             ["order within a transaction, the other way" false [[(a 1 :end) (m 1 :reopen)]]]
             ["one that stands beside one retracted later" false [[(m 1 :reopen) (m 2 :end)] [(gone 2)]]]]
            evict? [false true]
            sqlite? [false true]]
      (testing (pr-str why evict? sqlite?)
        (let [lg (if sqlite?
                   (log/open (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/log.db") v)
                   (log/in-memory v))
              [g g2] (repeatedly 2 temp-store)
              start (fn [g] (:ok (store/cold-start {:log lg :vocab v :store g})))
              e (start g)
              entry (fn [e k] (get-in (directory e) [:dir k]))]
          (doseq [tx txs]
            (is (:ok (log/append! lg (into (vec tx) (map as-late) tx))))
            (is (:ok (engine/step! e)))
            ;; evicted, its end facts are kept across the cut and noted again as a fact lands
            (when evict? (engine/evict! e ["p/ws-1"])))
          (engine/flush! e)
          (is (= (entry e "p/ws-1") (entry (start g) "p/ws-1")) "from the store")
          (engine/admit! e ["p/ws-1" late-name])
          (is (= ended? (boolean (:ended? (entry e "p/ws-1")))))
          (is (= ended? (boolean (:ended? (entry e late-name)))) "read late")
          (let [batched (start g2)]
            (is (= (entry e "p/ws-1") (entry batched "p/ws-1")) "batched")
            (engine/admit! batched [late-name])
            (is (= (entry e late-name) (entry batched late-name)))
            (is (= (if ended? #{"p/ws-1" late-name} #{}) (set (:ended (engine/sweep! batched))))))
          (run! groups/close-store! [g g2])
          (log/close! lg))))))

(defn never-ends [_ _] nil)
(defn half-clock [changes] (some-> (clock changes) (quot 2)))

(deftest the-directory-is-the-residency-s-declared-now
  (let [vocab-with (fn [r] (:ok (vocab/vocabulary (cond-> (assoc decl :admission {:attr :ws :admits `read-kind?})
                                                    r (assoc :residency r)))))
        before [{} {:ends `never-ends :clock `clock} {:ends `ends :clock `half-clock} nil]
        hour 3600000
        lg (log/in-memory resident)]
    (doseq [tx [(at-tx 1 hour (fact "p/ws-1" 1 :ev {:kind :a :n 1}) (fact operator 1 :life {:how :closed}))
                (at-tx 2 (* 2 hour) (fact "p/ws-2" 2 :life {:how :closed}))
                (at-tx 3 (* 20 hour) (fact "p/ws-3" 3 :ev {:kind :a :n 1}))]]
      (log/append! lg tx))
    (let [g0 (temp-store)
          fresh (:ok (store/cold-start {:log lg :vocab resident :store g0}))]
      (engine/admit! fresh [operator])
      (doseq [old before how [:cold-start :rebuild] evicted? [true false]]
        (testing (pr-str old how evicted?)
          (let [g (temp-store)
                e (:ok (store/cold-start {:log lg :vocab (vocab-with old) :store g}))
                _ (engine/admit! e [operator])
                _ (when evicted? (engine/evict! e ["p/ws-1"]))
                _ (engine/flush! e)
                e (case how
                    :cold-start (:ok (store/cold-start {:log lg :vocab resident :store g}))
                    :rebuild (do (is (= {:ok {:rebuilt []}} (store/rebuild! e resident))) e))]
            (is (= (directory fresh) (directory e)))
            (engine/read-rel e :st {:ws "p/ws-1"})
            (is (= (update-vals (engine/due fresh) set) (update-vals (engine/due e) set)))
            (engine/sweep! e)
            (is (= #{"p/ws-1" "p/ws-2" operator} (:evicted (:state (engine/value e)))))
            (is (= (rows-of fresh) (rows-of e)))
            (groups/close-store! g))))
      (testing "another :idle-ms moves no directory, and keeps the cut"
        (engine/flush! fresh)
        (let [{e :ok from :from} (store/cold-start {:log lg :store g0
                                                    :vocab (vocab-with {:ends `ends :clock `clock :idle-ms (* 30 hour)})})]
          (is (= 3 from))
          (engine/admit! e ["p/ws-1" "p/ws-2" "p/ws-3" operator])
          (is (= #{"p/ws-2" operator} (set (:ended (engine/due e)))))
          (is (empty? (:idle (engine/due e))))))
      (groups/close-store! g0))))

(defn both-counts [{:keys [ws]} {:keys [a b]}] [{:ws ws :a (count a) :b (count b)}])

(deftest a-key-recomputed-keeps-the-group-another-key-s-row-sustains
  (let [v (:ok (vocab/vocabulary
                {:base {:a {:key [:ws :i] :attrs {:ws :string :i :int}}
                        :b {:key [:ws :i] :attrs {:ws :string :i :int :target :string}}}
                 :derived {:r {:group [:ws] :key [:ws] :fn `both-counts
                               :reads {:a {:rel :a :bounded 10}
                                       :b {:rel :b :by [:target] :on [:ws] :bounded 10}}}}
                 :admission {:attr :ws :admits `string?} :residency {}}))
        lg (log/in-memory v) g (temp-store)
        e (:ok (store/cold-start {:log lg :vocab v :store g}))
        expect {["x"] {:ws "x" :a 0 :b 1}}
        step! (fn [& cs] (log/append! lg (vec cs)) (is (:ok (engine/step! e))))]
    (step! {:op :assert :rel :a :key ["x" 1] :row {}})
    (step! {:op :retract :rel :a :key ["x" 1]} {:op :assert :rel :b :key ["y" 1] :row {:target "x"}})
    (engine/evict! e ["x"])
    (let [held (engine/value e)]
      (is (= expect (:ok (engine/read-rel e :r {:ws "x"}))) "restored to the engine")
      (doseq [where [{:ws "x"} {}]]
        (is (= expect (:ok (engine/read-value e held :r where))) (str "recomputed for the value held, " where))))
    (groups/close-store! g)))


(defn- bumped [rel v] (residency (assoc-in decl [:derived rel :version] v)))

(deftest a-restart-after-a-redefinition-keeps-the-cut-and-rebuilds-what-moved
  (let [txs (generate 5 120)
        lg (log/in-memory resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))]
    (doseq [cs txs] (log/append! lg cs))
    (let [e (:ok (store/cold-start {:log lg :vocab resident :store g}))
          expect (rows-of e)]
      (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
      (engine/flush! e)
      (doseq [[label v] [["a relation that must stay resident (:board)" (bumped :board 2)]
                         ["one whose groups leave with their owner (:st, :stale per key)" (bumped :st 2)]
                         ["one read by others that must stay resident (:proj-main)" (bumped :proj-main 2)]]]
        (testing label
          (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab v :store g})]
            (is (= 120 from) "the cut is kept, the log is not folded again")
            (is (= expect (rows-of e2)) "every view equals the stepped engine's")
            (engine/flush! e2)
            (let [{e3 :ok from3 :from} (store/cold-start {:log lg :vocab v :store g})]
              (is (= 120 from3))
              (is (= expect (rows-of e3)) "and so does the next restart, from what the flush wrote"))))))))

(deftest restarts-under-redefinitions-answer-as-an-engine-that-never-restarted
  (let [vs [nil (bumped :board 2) (bumped :st 2) (bumped :proj-main 2) (bumped :claims 3)]]
    (doseq [s (range 40 52)
            :let [{:keys [bad acts]} (run-seed s 240 (constantly {}) (fn [^java.util.Random r] (nth vs (.nextInt r (count vs)))))]]
      (is (pos? (:restart acts 0)))
      (is (empty? bad) (str "seed " s ": " (pr-str (take 3 bad)))))))

(defn- store-in-tmp [] (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db")))

;; ── a fold in batches ────────────────────────────────────────────────────────
;; A host folds a long log a bounded number of positions at a time, and may be killed between any
;; two batches: what it held since its last flush is gone, and the next start goes on from the cut
;; without catching up (`:to 0`).

(def ^:private idle-sooner
  "`resident` under another :residency: a store cut under one is of no use to the other, and is cleared."
  (:ok (vocab/vocabulary (assoc decl :admission {:attr :ws :admits `read-kind?}
                                :residency {:ends `ends :clock `clock :idle-ms (* 6 3600000)}))))

(defn- in-batches
  "The log of `seed` folded in batches of random size, flushed, swept, evicted and killed at random
   between them, each start under one of `vocabs`, until the end is reached under `resident`: the
   engine, what it did, and the keys reads named with the position each was named at."
  [seed lg n vocabs]
  (let [r (java.util.Random. (+ 104729 seed))
        g (store-in-tmp)
        start (fn [v] (store/cold-start {:log lg :vocab v :store g :to 0}))
        did (atom {})
        named (atom {})
        note! (fn [k] (swap! did update k (fnil inc 0)))]
    (loop [v resident e (:ok (start resident))]
      (let [before (:pos (:state (engine/value e)))
            limit (inc (.nextInt r 23))
            {:keys [ok failed]} (engine/step! e {:limit limit})
            pos (:pos (:state (engine/value e)))]
        (when failed (throw (ex-info "a batch failed" failed)))
        (assert (= (range (inc before) (inc pos)) (map :pos ok)) "each position is answered once, in order")
        (assert (= pos (min n (+ before limit))) "a batch is as long as it was asked to be")
        (assert (every? (fn [[k at]] (or (< pos at) (contains? (:admitted (:state (engine/value e))) k))) @named)
                "a key a read named is read from the position it was named at on, whatever was killed since")
        ;; a read names a key once: what it named outlives the kill
        (doseq [[k at] {late 1 operator (quot n 2)} :when (and (>= pos at) (not (contains? @named k)))]
          (swap! named assoc k pos)
          (engine/admit! e [k]))
        (let [x (.nextInt r 100)]
          (when (< x 40) (note! :flush) (engine/flush! e))
          (when (< 30 x 50) (note! :sweep) (engine/sweep! e))
          (when (< 45 x 60)
            (note! :evict)
            (engine/evict! e (vec (take 3 (shuffle (keys (:dir (:state (engine/value e)))))))))
          (cond
            (and (= pos n) (= v resident)) {:engine e :store g :did @did :named @named}
            (or (= pos n) (< 70 x))
            (let [v (if (= pos n) resident (nth vocabs (.nextInt r (count vocabs))))
                  {e2 :ok from :from failed :failed} (start v)]
              (when failed (throw (ex-info "a start failed" failed)))
              (note! :kill)
              (when (< from pos) (note! :lost))
              (when (some #(< from %) (vals @named)) (note! :named-ahead))
              (assert (= from (:pos (:state (engine/value e2)))) "a start to 0 catches nothing up")
              (recur v e2))
            :else (recur v e)))))))

(defn- in-one-run
  "The log folded by one engine that never stopped, each key named at the position `named` gives."
  [lg n named]
  (let [e (engine/engine {:log lg :vocab resident :store (store-in-tmp)})
        at (group-by val named)]
    (doseq [pos (range 1 (inc n))]
      (engine/step! e {:limit 1})
      (when-let [ks (seq (map key (get at pos)))] (engine/admit! e (vec ks))))
    e))

(defn- batches-differ
  "What a fold of `seed`'s log in batches under `vocabs` ends with that one run does not, and what it did."
  [seed n vocabs]
  (let [lg (log/in-memory resident)
        _ (doseq [cs (generate seed n)] (log/append! lg cs))
        {e :engine :keys [did named] g :store} (in-batches seed lg n vocabs)
        one (in-one-run lg n named)
        kept (fn [e] (select-keys (:state (engine/value e)) [:pos :dir :admitted :clock]))
        differ (fn [a b] (vec (for [k (keys a) :when (not= (get a k) (get b k))] k)))
        ended (into (differ (rows-of one) (rows-of e)) (differ (kept one) (kept e)))]
    ;; and steps on as it does: from what it holds, and from what a flush of it left
    (engine/flush! e)
    (let [again (:ok (store/cold-start {:log lg :vocab resident :store g :to 0}))]
      (doseq [cs (drop n (generate seed (+ n 20)))] (log/append! lg cs))
      (run! engine/step! [one e])
      (run! (fn [_] (engine/step! again {:limit 5})) (range 4))
      {:did did :differ (-> ended (into (differ (rows-of one) (rows-of e))) (into (differ (rows-of one) (rows-of again))))})))

(deftest a-fold-in-batches-killed-anywhere-and-resumed-ends-as-one-run
  (doseq [[label vocabs seeds] [["under one declaration" [resident] (range 60 72)]
                                ["restarted under moved relations" [resident (bumped :board 2) (bumped :st 2) (bumped :proj-main 2)] (range 72 84)]
                                ["its store cleared by another residency" [resident idle-sooner] (range 84 96)]]]
    (testing label
      (let [rs (vec (for [s seeds] (assoc (batches-differ s 240 vocabs) :seed s)))
            did (apply merge-with + (map :did rs))]
        (is (every? #(pos? (get did % 0)) [:flush :sweep :evict :kill :lost :named-ahead]) (pr-str did))
        (doseq [{:keys [seed differ]} rs]
          (is (= [] differ) (str "seed " seed)))))))

(deftest a-bounded-step-emits-what-an-unbounded-one-does
  (doseq [seed (range 96 100)]
    (let [lg (log/in-memory resident)
          _ (doseq [cs (generate seed 120)] (log/append! lg cs))
          whole (:ok (engine/step! (engine/engine {:log lg :vocab resident :store (store-in-tmp)})))
          e (engine/engine {:log lg :vocab resident :store (store-in-tmp)})]
      (is (= {:ok []} (engine/step! e {:limit 0})))
      (is (= whole (vec (mapcat :ok (take-while (comp seq :ok) (repeatedly #(engine/step! e {:limit 7}))))))))))

(defn board-row-v2 [g reads] (map #(assoc % :v2 true) (board-row g reads)))

(deftest a-running-rebuild-and-a-restart-rebuild-of-one-redefinition-agree
  (doseq [[label d2] [["a relation that must stay resident" (assoc-in decl [:derived :board :fn] `board-row-v2)]
                      ["one whose groups leave with their owner" (assoc-in decl [:derived :ev-count :fold :extract] `ten-times)]]]
    (testing label
      (let [v2 (residency d2)
            lg (log/in-memory resident)
            g1 (store-in-tmp) g2 (store-in-tmp)]
        (doseq [cs (generate 9 120)] (log/append! lg cs))
        (let [running (:ok (store/cold-start {:log lg :vocab resident :store g1}))
              _ (engine/evict! running (vec (keys (:dir (:state (engine/value running))))))
              r (store/rebuild! running v2)
              restarting (:ok (store/cold-start {:log lg :vocab resident :store g2}))
              _ (engine/evict! restarting (vec (keys (:dir (:state (engine/value restarting))))))
              _ (engine/flush! restarting)
              {restarted :ok from :from} (store/cold-start {:log lg :vocab v2 :store g2})]
          (is (:ok r))
          (is (= 120 from))
          (is (= (rows-of running) (rows-of restarted)))
          (is (= (rows-of (:ok (store/cold-start {:log lg :vocab v2 :store (store-in-tmp)}))) (rows-of restarted))
              "and both are what a fresh engine under the new definition answers"))))))

(deftest a-restart-serves-before-it-rebuilds-and-never-answers-from-the-old-definition
  (let [v2 (residency (assoc-in decl [:derived :board :fn] `board-row-v2))
        lg (log/in-memory resident)
        g (store-in-tmp)]
    (doseq [cs (generate 9 120)] (log/append! lg cs))
    (let [e (:ok (store/cold-start {:log lg :vocab resident :store g}))
          before (rows-of e)]
      (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
      (engine/flush! e)
      (testing "the engine answers as soon as the cut is restored, the moved relation pending"
        (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})]
          (is (= 120 from))
          (is (contains? (get-in (engine/value e2) [:state :pending :rels]) :board))
          (is (= (:st before) (:ok (engine/read-rel e2 :st {}))) "an unchanged relation answers at the cut")
          (is (contains? (get-in (engine/value e2) [:state :pending :rels]) :board) "and runs nothing pending")
          (let [rows (:ok (engine/read-rel e2 :board {}))]
            (is (seq rows))
            (is (every? :v2 (vals rows)) "a read of the moved relation answers from its new definition only"))
          (is (nil? (get-in (engine/value e2) [:state :pending])) "the read ran the pending work")))
      (testing "a step runs the pending work first"
        (let [{e3 :ok} (store/cold-start {:log lg :vocab v2 :store (doto (store-in-tmp) (as-> s (engine/flush! (:ok (store/cold-start {:log lg :vocab resident :store s})))))})]
          (engine/step! e3)
          (is (nil? (get-in (engine/value e3) [:state :pending])))))
      (testing "a halt drops it, and a restart takes the same path again"
        (let [g4 (store-in-tmp)
              _ (engine/flush! (:ok (store/cold-start {:log lg :vocab resident :store g4})))
              {e4 :ok} (store/cold-start {:log lg :vocab v2 :store g4})]
          (engine/halt! e4)
          (is (nil? (get-in (engine/value e4) [:state :pending])))
          (engine/restart! e4)
          (is (every? :v2 (vals (:ok (engine/read-rel e4 :board {}))))))))))

(defn- restarted-pending
  "An engine restarted under the vocabulary `v` from the cut an engine under `resident` flushed over
   the log `lg`, its rebuild still pending, and its store."
  [lg v]
  (let [g (store-in-tmp)]
    (engine/flush! (:ok (store/cold-start {:log lg :vocab resident :store g})))
    {:store g :engine (:ok (store/cold-start {:log lg :vocab v :store g}))}))

(deftest pending-work-runs-before-a-flush-a-rebuild-and-any-read-of-what-moved
  (let [board-v2 (assoc-in decl [:derived :board :fn] `board-row-v2)
        v2 (residency board-v2)
        lg (log/in-memory resident)
        pending #(get-in (engine/value %) [:state :pending :rels])
        board #(:ok (engine/read-rel % :board {}))
        v2-board? #(and (seq %) (every? :v2 (vals %)))]
    (doseq [cs (generate 9 120)] (log/append! lg cs))
    (testing "a flush runs it first, and writes what it computed"
      (let [{e :engine g :store} (restarted-pending lg v2)]
        (is (contains? (pending e) :board))
        (is (= 120 (engine/flush! e)))
        (is (nil? (pending e)))
        (let [{again :ok} (store/cold-start {:log lg :vocab v2 :store g})]
          (is (nil? (pending again)) "the store holds the new definition's groups")
          (is (v2-board? (board again))))))
    (testing "a rebuild runs it first, then moves what it was asked to"
      (let [{e :engine} (restarted-pending lg v2)
            v3 (residency (assoc-in board-v2 [:derived :ev-count :fold :extract] `ten-times))]
        (is (contains? (pending e) :board))
        (is (= [:ev-count] (get-in (store/rebuild! e v3) [:ok :rebuilt])))
        (is (nil? (pending e)))
        (is (v2-board? (board e)) "the relation the rebuild did not move was computed by the pending work")
        (is (= (rows-of (:ok (store/cold-start {:log lg :vocab v3 :store (store-in-tmp)}))) (rows-of e)))))
    (testing "the pending work catches up over the log after the cut, an unchanged relation answering at the cut until then"
      (let [txs (generate 9 120)
            lg (log/in-memory resident)
            g (store-in-tmp)
            _ (doseq [cs (take 80 txs)] (log/append! lg cs))
            old (:ok (store/cold-start {:log lg :vocab resident :store g}))
            at-cut (:ok (engine/read-rel old :st {}))
            _ (engine/flush! old)
            _ (doseq [cs (drop 80 txs)] (log/append! lg cs))
            {e :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})
            fresh (:ok (store/cold-start {:log lg :vocab v2 :store (store-in-tmp)}))]
        (is (= 80 from))
        (is (= at-cut (:ok (engine/read-rel e :st {}))))
        (is (contains? (pending e) :board))
        (is (= (board fresh) (board e)) "the read that ran it answers past the cut")
        (is (nil? (pending e)))
        (is (= 120 (get-in (engine/value e) [:state :pos])))
        (is (not= at-cut (:ok (engine/read-rel e :st {}))))
        (is (= (rows-of fresh) (rows-of e)))))
    (testing "a read of a moved relation waits for whoever holds the lock to run it"
      (let [{e :engine} (restarted-pending lg v2)
            read (locking (:lock e)
                   (let [read (future (board e))]
                     (is (= ::waiting (deref read 200 ::waiting)))
                     (is (nil? (engine/settle! e)))
                     read))]
        (is (v2-board? (deref read 60000 nil)))))
    (testing "and for the catch-up after the rebuild, whether or not keys are away"
      ;; without a residency no key leaves, and no read takes the lock for the store's sake
      (doseq [[away? before v2] [[true resident v2]
                                 (into [false] (map #(:ok (vocab/vocabulary (assoc % :admission {:attr :ws :admits `read-kind?}))))
                                       [decl board-v2])]]
        (let [txs (generate 9 120) lg (log/in-memory before) g (store-in-tmp)
              _ (doseq [cs (take 80 txs)] (log/append! lg cs))
              _ (engine/flush! (:ok (store/cold-start {:log lg :vocab before :store g})))
              _ (doseq [cs (drop 80 txs)] (log/append! lg cs))
              reached (promise) go (promise)
              ;; the log is read up to position 90, and from there only once told to go on
              gated (update-in lg [:storage :read]
                               (fn [rd] (fn [from limit]
                                          (when (= 90 from) (deliver reached true) (deref go 60000 nil))
                                          (rd from (if (< from 90) (min (or limit 10) (- 90 from)) limit)))))
              e (:ok (store/cold-start {:log gated :vocab v2 :store g}))
              settling (future (engine/settle! e))]
          (is (true? (deref reached 60000 nil)) "the catch-up is under way")
          (is (nil? (pending e)) "the rebuild has run")
          (let [held (engine/value e)
                reads [(future (board e))
                       (future (:ok (engine/read-value e held :board {})))]]
            (is (= 90 (get-in held [:state :pos])) "past the cut, short of the log's end")
            (is (= away? (boolean (seq (get-in held [:state :evicted])))))
            (when-not away?
              (is (seq (:ok (deref (future (engine/read-rel e :st {})) 60000 nil))) "an unchanged relation answers"))
            (is (= [::waiting ::waiting] (mapv #(deref % 200 ::waiting) reads)))
            (deliver go true)
            (is (nil? (deref settling 60000 ::waiting)))
            (let [[now then] (mapv #(deref % 60000 nil) reads)
                  fresh (fn [n] (let [lg (log/in-memory v2)]
                                  (doseq [cs (take n txs)] (log/append! lg cs))
                                  (board (:ok (store/cold-start {:log lg :vocab v2 :store (store-in-tmp)})))))]
              (is (= (fresh 120) now) "a read answers where the catch-up ended")
              (is (= (fresh 90) then) "and one of a value held meanwhile at that value's position"))
            (is (not (contains? (:state (engine/value e)) :catching-up)))))))
    (testing "a moved fold's accumulator is read after the rebuild, not as a group holding no row"
      (doseq [[rel gkey] [[:proj-main ["p"]] [:ev-count ["p/ws-1"]]]]
        (let [{e :engine} (restarted-pending lg (bumped rel 2))
              fresh (:ok (store/cold-start {:log lg :vocab resident :store (store-in-tmp)}))
              expect (engine/fold-accumulator (engine/value fresh) rel gkey)]
          (is (contains? (pending e) rel))
          (is (some? expect))
          (is (= expect (engine/fold-accumulator (engine/value e) rel gkey)) (str rel))
          (is (nil? (pending e))))))
    (testing "a row of a moved relation is explained from the new definition's inputs"
      (let [{e :engine} (restarted-pending lg (bumped :st 2))
            fresh (:ok (store/cold-start {:log lg :vocab (bumped :st 2) :store (store-in-tmp)}))]
        (is (contains? (pending e) :board))
        (is (= (trace/explain fresh :board ["p/ws-1"]) (trace/explain e :board ["p/ws-1"])))))))

(deftest a-cold-group-rebuilt-while-its-key-is-away-is-handed-no-broadcast
  (doseq [moved [:rebase :closed-tier]
          [how start] {"a restart" (fn [lg v g e] (engine/flush! e) (:ok (store/cold-start {:log lg :vocab v :store g})))
                       "a running rebuild" (fn [_ v _ e] (is (:ok (store/rebuild! e v))) e)}]
    (testing (pr-str moved how)
      (let [with-all #(residency (cond-> (assoc-in decl [:derived :rebase :fn] `rebase-all)
                                   % (assoc-in [:derived moved :version] 2)))
            lg (log/in-memory (with-all false))
            g (temp-store)
            e (:ok (store/cold-start {:log lg :vocab (with-all false) :store g}))
            behind (fn [e ws] (:behind (get (:ok (engine/read-rel e :rebase {})) [ws "p"])))]
        (log/append! lg [(fact "p/ws-1" 1 :life {:how :closed}) (fact "p/ws-1" 2 :ev {:kind :a :n 0})
                         (fact "p/ws-2" 1 :ev {:kind :a :n 0}) (fact "journal:p" 1 :main {:project "p" :commit 7})])
        (engine/step! e)
        (is (= [-1 7] [(behind e "p/ws-1") (behind e "p/ws-2")]))
        (engine/evict! e ["p/ws-1"])
        (let [e (start lg (with-all true) g e)]
          (is (= [-1 7] [(behind e "p/ws-1") (behind e "p/ws-2")]) "rebuilt, no fact having changed")
          (is (contains? (:evicted (:state (engine/value e))) "p/ws-1"))
          (when-let [trace (get-in (engine/value e) [:state :rels :rebase ["p/ws-1" "p"] :trace :reads])]
            (is (not-any? #(= :proj-main (first %)) (keys trace)) "its trace records no broadcast"))
          (log/append! lg [(fact "journal:p" 2 :main {:project "p" :commit 9})])
          (engine/step! e)
          (is (= [-1 9] [(behind e "p/ws-1") (behind e "p/ws-2")]))
          (engine/flush! e)
          (log/append! lg [(fact "journal:p" 3 :main {:project "p" :commit 11})])
          (engine/step! e)
          (is (= [-1 11] [(behind e "p/ws-1") (behind e "p/ws-2")]) "nor once flushed")
          (log/append! lg [(fact "p/ws-1" 4 :life {:how :reopened})])
          (engine/step! e)
          (is (= 11 (behind e "p/ws-1")) "its own fact wakes it"))
        (groups/close-store! g)))))

(defn- behind-the-log
  "An engine restarted under `v` from a cut at position 80 over a log of 120, its rebuild pending."
  [v]
  (let [txs (generate 9 120) lg (log/in-memory resident) g (store-in-tmp)]
    (doseq [cs (take 80 txs)] (log/append! lg cs))
    (engine/flush! (:ok (store/cold-start {:log lg :vocab resident :store g})))
    (doseq [cs (drop 80 txs)] (log/append! lg cs))
    {:log lg :engine (:ok (store/cold-start {:log lg :vocab v :store g}))}))

(deftest a-value-held-while-the-rebuild-was-pending-answers-its-own-position
  (let [v2 (residency (assoc-in decl [:derived :board :fn] `board-row-v2))
        at-80 (let [lg (log/in-memory v2)]
                (doseq [cs (take 80 (generate 9 120))] (log/append! lg cs))
                (:ok (store/cold-start {:log lg :vocab v2 :store (store-in-tmp)})))
        {e :engine} (behind-the-log v2)
        held (engine/value e)
        expect (:ok (engine/read-rel at-80 :board {}))]
    (is (= 80 (get-in held [:state :pos])))
    (is (= expect (:ok (engine/read-value e held :board {}))) "the read that runs the rebuild")
    (is (= 120 (get-in (engine/value e) [:state :pos])))
    (is (= expect (:ok (engine/read-value e held :board {}))) "and one after it")
    (is (not= expect (:ok (engine/read-rel e :board {}))))
    (testing "a moved fold's accumulator too"
      (let [{e :engine} (behind-the-log (bumped :proj-main 2))
            held (engine/value e)]
        (is (= (engine/fold-accumulator (engine/value at-80) :proj-main ["p"])
               (engine/fold-accumulator held :proj-main ["p"])))))
    (testing "one whose rebuild a halt dropped is refused once the engine is past it"
      (let [{e :engine} (behind-the-log v2)
            held (engine/value e)]
        (engine/halt! e)
        (is (= :unavailable (get-in (engine/read-value e held :board {}) [:failed :rule])))
        (engine/restart! e)
        (engine/step! e)
        (is (= :unavailable (get-in (engine/read-value e held :board {}) [:failed :rule])))))))

(deftest a-subscriber-from-before-the-catch-up-sees-every-position-after-it
  (let [drain (fn [sub] (loop [acc []] (if-let [m (serve/take! sub 0)] (recur (conj acc m)) acc)))
        seen #(dissoc % :digest)
        view (fn [v msgs] (reduce (fn [v m] (let [r (client/apply-message v m)] (or (:ok r) (reduced r)))) v msgs))
        v2 (residency (assoc-in decl [:derived :board :fn] `board-row-v2))]
    (doseq [[how settle-by] {"the publish itself" (fn [_])
                             "a read of what moved" (fn [e] (engine/read-rel e :board {}))}]
      (testing (str "caught up by " how)
        (let [{e :engine lg :log} (behind-the-log v2)
              s (serve/server e {:digest-every 1000})
              sub (serve/subscribe! s :st {})
              at-cut (view {:pos 0 :rows {}} (drain sub))]
          (is (= 80 (:pos at-cut)))
          (settle-by e)
          (log/append! lg [(fact "p/ws-1" 121 :ev {:kind :a :n 3})])
          (serve/publish! s)
          (is (= {:pos 121 :rows (:ok (engine/read-rel e :st {}))} (seen (view at-cut (drain sub))))))))
    (testing "and one of a moved relation starts at the position its rows are of"
      (let [{e :engine lg :log} (behind-the-log v2)
            s (serve/server e {:digest-every 1})
            sub (serve/subscribe! s :board {})]
        (log/append! lg [(fact "p/ws-1" 121 :ev {:kind :a :n 3})])
        (serve/publish! s)
        (is (= {:pos 121 :rows (:ok (engine/read-rel e :board {}))} (seen (view {:pos 0 :rows {}} (drain sub)))))))))

(defn picks-none [_] false)
(defn picks-all [_] true)

(deftest a-select-that-now-admits-rows-it-refused-answers-them-after-a-restart
  (let [with (fn [pred] (residency (assoc-in decl [:derived :picked] {:select {:from :st :where pred}})))
        before (with `picks-none) after (with `picks-all)
        lg (log/in-memory before)
        g (store-in-tmp)]
    (doseq [cs (generate 9 120)] (log/append! lg cs))
    (let [e (:ok (store/cold-start {:log lg :vocab before :store g}))]
      (is (empty? (:ok (engine/read-rel e :picked {}))))
      (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
      (engine/flush! e))
    (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab after :store g})
          fresh (:ok (store/cold-start {:log lg :vocab after :store (store-in-tmp)}))
          [ws] (ffirst (:ok (engine/read-rel fresh :picked {})))]
      (is (= 120 from))
      (is (seq (:ok (engine/read-rel fresh :picked {}))))
      (is (= (:ok (engine/read-rel fresh :picked {:ws ws})) (:ok (engine/read-rel e2 :picked {:ws ws}))) "a keyed read")
      (is (= (:ok (engine/read-rel fresh :picked {})) (:ok (engine/read-rel e2 :picked {}))) "and a whole one"))))

(defn over-all [{:keys [f]} {:keys [x]}] [{:f f :n (count x) :sum (reduce + (map :total (vals x)))}])
(defn facts-of [{:keys [f]} {:keys [x]}] [{:f f :n (count x)}])
(defn tagged-old [acc [ws]] {:ws ws :f :all :total (inc acc)})
(defn tagged-none [_ _] nil)
(defn tagged-new [acc [ws]] {:ws ws :f :all :total acc})
(defn sum-total [acc row] (+ acc (:total row)))
(defn sum-less [acc row] (- acc (:total row)))
(defn sum-extract [acc [f]] {:f f :sum acc})

(deftest a-relation-added-over-one-a-key-away-holds-stale-reads-that-key-s-rows
  (let [derived (fn [pred & {:as more}]
                  (update decl :derived merge
                          {:tagged {:group [:ws] :key [:ws] :reads {:e {:rel :ev}}
                                    :fold {:init 0 :add `count-add :extract pred}}}
                          more))
        fold {:group [:f] :key [:f] :reads {:x {:rel :tagged :by [:f] :on [:f]}}
              :fold {:init 0 :add `sum-total :retract `sum-less :extract `sum-extract}}
        whole {:group [:f] :key [:f] :fn `over-all :reads {:x {:rel :tagged :by [:f] :on [:f] :bounded 1000}}}
        whole-base {:group [:f] :key [:f] :fn `facts-of :reads {:x {:rel :fact :by [:f] :on [:f] :bounded 1000}}}
        v1s {"groups of the old definition" `tagged-old "no group at all" `tagged-none
             "nothing stale" `tagged-new}
        ;; what a policy names is declared all along: before it moved it read no :tagged row
        elsewhere {:group [:f] :key [:f] :reads {:x {:rel :ev :by [:f] :on [:f]}}
                   :fold {:init 0 :add `count-add :extract `sum-extract}}
        move {"a running rebuild" (fn [_ _ e v _] (is (:ok (store/rebuild! e v))) e)
              "a restart" (fn [lg g e v policies]
                            (engine/flush! e)
                            (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab v :store g :policies policies})]
                              (is (= 60 from) "the cut is kept")
                              e2))}]
    (doseq [[was v1] v1s
            [how to] move
            [what plan] {"a fold keeping no rows" fold "a function of the whole slice" whole "one over base rows" whole-base}
            policies [{} {:over {:policy :lazy}} {:over {:policy :none}}]
            where [{} {:f :all} {:f :ev}]]
      (testing (pr-str was how what policies where)
        (let [before (fn [pred] (residency (if (seq policies) (derived pred :over elsewhere) (derived pred))))
              [v1 v2] [(before v1) (before `tagged-new)]
              v3 (residency (derived `tagged-new :over plan))
              _ (is (every? some? [v1 v2 v3]) "every declaration is admitted")
              lg (log/in-memory v1)
              g (store-in-tmp)
              _ (doseq [cs (generate 9 60)] (log/append! lg cs))
              e (:ok (store/cold-start {:log lg :vocab v1 :store g :policies policies}))
              _ (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
              e (to lg g e v2 policies)
              _ (engine/settle! e)
              _ (is (= (= was "nothing stale") (empty? (:stale (:state (engine/value e))))))
              away (:evicted (:state (engine/value e)))
              e (to lg g e v3 policies)
              _ (is (nil? (engine/settle! e)))
              _ (is (seq away))
              _ (is (= away (:evicted (:state (engine/value e)))) "the rebuild makes no key away resident, a :stale one neither")
              fresh (:ok (store/cold-start {:log lg :vocab v3 :store (store-in-tmp) :policies policies}))
              same (fn [why]
                     (is (= (:ok (engine/read-rel fresh :over where)) (:ok (engine/read-rel e :over where))) why)
                     (is (nil? (:failed (engine/read-rel fresh :tagged {}))))
                     (is (= (:ok (engine/read-rel fresh :tagged {})) (:ok (engine/read-rel e :tagged {}))) why))]
          (is (seq (:ok (engine/read-rel fresh :over {}))))
          (same "as moved")
          (log/append! lg [(fact "p/ws-1" 61 :ev {:kind :a :n 3})])
          (engine/step! e) (engine/step! fresh)
          (same "and stepped"))))))

(deftest a-running-rebuild-reads-keys-away-as-the-engine-it-was-built-from-left-them
  (let [by-ws {:tagged {:group [:ws] :key [:ws] :reads {:e {:rel :ev}}
                        :fold {:init 0 :add `count-add :extract `tagged-new}}}
        v1 (residency (update decl :derived merge by-ws))
        v2 (residency (update decl :derived merge by-ws
                              {:over {:group [:f] :key [:f] :reads {:x {:rel :tagged :by [:f] :on [:f]}}
                                      :fold {:init 0 :add `sum-total :retract `sum-less :extract `sum-extract}}}))
        rebuilt engine/rebuilt]
    (doseq [[how evict-again?] {"evicted again" true "left resident" false}]
      (testing (str "a key away stepped while the rebuild runs, and " how)
        (let [lg (log/in-memory v1)
              g (store-in-tmp)
              e (:ok (store/cold-start {:log lg :vocab v1 :store g}))
              meanwhile (atom (fn []
                                (log/append! lg [(fact "p/ws-1" 3 :ev {:kind :a :n 2})])
                                (engine/step! e)
                                (when evict-again? (engine/evict! e ["p/ws-1"]))))]
          (log/append! lg [(fact "p/ws-1" 1 :ev {:kind :a :n 7})])
          (log/append! lg [(fact "p/ws-2" 2 :ev {:kind :a :n 1})])
          (engine/step! e)
          (engine/evict! e ["p/ws-1"])
          (with-redefs [engine/rebuilt (fn [& args]
                                         (when-let [f (first (reset-vals! meanwhile nil))] (f))
                                         (apply rebuilt args))]
            (is (:ok (store/rebuild! e v2))))
          (let [same (fn [e why]
                       (let [fresh (:ok (store/cold-start {:log lg :vocab v2 :store (store-in-tmp)}))]
                         (doseq [rel [:over :tagged]]
                           (is (= (:ok (engine/read-rel fresh rel {})) (:ok (engine/read-rel e rel {}))) (str rel " " why)))))]
            (is (= 10 (:sum (get (:ok (engine/read-rel e :over {})) [:all]))))
            (same e "as swapped in")
            (log/append! lg [(fact "p/ws-1" 4 :ev {:kind :a :n 5})])
            (engine/step! e)
            (same e "and stepped")
            (engine/flush! e)
            (same (:ok (store/cold-start {:log lg :vocab v2 :store g})) "and restarted")))))))

(deftest an-engine-rebuilt-restarted-and-evicted-at-random-answers-as-a-fresh-one
  (let [with (fn [d pred & [more]] (update d :derived merge {:picked {:select {:from :st :where pred}}} more))
        less (update decl :derived dissoc :notes :board)
        ;; nothing reads :note: a move to any other of these newly reads it
        noteless (update-in less [:derived :fact :union] #(vec (remove #{:note} %)))
        picked-sum {:n-by-f {:group [:f] :key [:f] :reads {:x {:rel :fact :by [:f] :on [:f]}}
                             :fold {:init [] :add `seen-add :extract `seen-extract :order `fact-order}}
                    :texts {:group [:ws] :key [:ws] :fn `fact-texts :reads {:f {:rel :fact :bounded 1000}}}
                    :by-project {:group [:project] :key [:project] :fn `behind-sum
                                 :reads {:r {:rel :picked :by [:project] :on [:project] :bounded 1000}}}}
        vs (mapv residency [(with decl `picks-none) (with decl `picks-all) (with decl `claiming?)
                            (with decl `picks-all picked-sum) (with decl `claiming? picked-sum)
                            (with less `picks-none) (with less `claiming? picked-sum)
                            (with noteless `picks-none) (with noteless `claiming? picked-sum)
                            (assoc-in (with decl `picks-all picked-sum) [:derived :st :version] 2)
                            (assoc-in (with decl `picks-all) [:derived :claims :version] 2)
                            (assoc-in (with decl `picks-none) [:derived :ev-count :version] 2)
                            (assoc-in (with decl `picks-none picked-sum) [:derived :rebase :version] 2)])]
    (is (every? some? vs))
    (doseq [seed (range 24)]
      (let [r (java.util.Random. seed)
            pick (fn [xs] (nth xs (.nextInt r (count xs))))
            ;; what a read names is the history's, not the log's: no key is read by name here
            txs (generate seed 60)
            lg (log/in-memory resident)
            g (store-in-tmp)
            vocab (atom (pick vs))
            e (atom (:ok (store/cold-start {:log lg :vocab @vocab :store g})))
            trail (atom [])
            evicted #(set (:evicted (:state (engine/value @e))))
            stays-away (fn [move]
                         (let [away (evicted)]
                           (move)
                           (is (nil? (engine/settle! @e)))
                           (is (empty? (remove (evicted) away)) (str "a key away came back: " (pr-str seed @trail)))))
            start (fn [v]
                    (engine/flush! @e)
                    (stays-away #(do (reset! vocab v) (reset! e (:ok (store/cold-start {:log lg :vocab v :store g}))))))]
        (doseq [[i cs] (map-indexed vector txs)]
          (log/append! lg cs)
          (engine/step! @e)
          (let [x (.nextInt r 10)
                residents (vec (sort (remove (or (:evicted (:state (engine/value @e))) #{}) (keys (:dir (:state (engine/value @e)))))))]
            (cond
              (and (< x 4) (seq residents)) (do (swap! trail conj [i :evict]) (engine/evict! @e (repeatedly 4 #(pick residents))))
              (= x 4) (do (swap! trail conj [i :sweep]) (engine/sweep! @e))
              (= x 5) (let [v (pick vs)] (swap! trail conj [i :restart (.indexOf ^java.util.List vs v)]) (start v))
              (= x 6) (let [v (pick vs)]
                        (swap! trail conj [i :rebuild (.indexOf ^java.util.List vs v)])
                        (stays-away #(is (:ok (store/rebuild! @e v)))) (reset! vocab v))
              (= x 7) (do (swap! trail conj [i :restart]) (start @vocab))))
          (when (zero? (mod (inc i) 10))
            (let [fresh (:ok (store/cold-start {:log lg :vocab @vocab :store (store-in-tmp)}))
                  diff (for [rel (:order @vocab)
                             :when (not= (:ok (engine/read-rel fresh rel {})) (:ok (engine/read-rel @e rel {})))]
                         rel)]
              (is (empty? diff) (pr-str seed i @trail)))))))))

(defn claimed-loop
  "A claimed loop with its event count; throws where the loop's row is missing."
  [{:keys [loop]} {:keys [l]}]
  [{:loop loop :count (+ 0 (:count (first (vals l))))}])

(deftest a-rebuild-naming-a-key-not-read-yet-derives-nothing-from-its-missing-rows
  (let [less (update decl :derived dissoc :claim-progress :board)
        v1 (residency less)
        v2 (residency (assoc-in less [:derived :claimed-loop]
                                {:group [:loop] :key [:loop] :fn `claimed-loop
                                 :reads {:c {:rel :claims :by [:loop] :on [:loop] :bounded 64}
                                         :l {:rel :st :by [:ws] :on [:loop] :bounded 1}}}))
        move {"a running rebuild" (fn [_ _ e] (is (:ok (store/rebuild! e v2))) e)
              "a restart" (fn [lg g e]
                            (engine/flush! e)
                            (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})]
                              (is (= 3 from))
                              (is (nil? (engine/settle! e2)))
                              e2))}]
    (is (every? some? [v1 v2]))
    (doseq [[how to] move]
      (testing how
        (let [lg (log/in-memory v1)
              g (store-in-tmp)]
          (log/append! lg [(fact "loop:p/l0" 1 :ev {:kind :a :n 7})])
          (log/append! lg [(fact "p/ws-1" 2 :claim {:loop "loop:p/l0"})])
          (log/append! lg [(fact "p/ws-2" 3 :ev {:kind :a :n 1})])
          (let [e (:ok (store/cold-start {:log lg :vocab v1 :store g}))
                _ (is (contains? (:unread (:state (engine/value e))) "loop:p/l0"))
                _ (engine/evict! e ["p/ws-2"])
                e (to lg g e)
                fresh (:ok (store/cold-start {:log lg :vocab v2 :store (store-in-tmp)}))]
            (is (= {:loop "loop:p/l0" :count 1} (get (:ok (engine/read-rel fresh :claimed-loop)) ["loop:p/l0"])))
            (is (= (:ok (engine/read-rel fresh :claimed-loop)) (:ok (engine/read-rel e :claimed-loop))))
            (is (= (:ok (engine/read-rel fresh :st)) (:ok (engine/read-rel e :st))))))))))

(deftest a-restart-whose-rebuild-fails-writes-nothing-over-the-cut
  (let [;; of a relation no key owns, so the restart computes it over the key away
        bounded (fn [n] (residency (assoc-in decl [:derived :facts-by]
                                             {:group [:f] :key [:f] :fn `facts-of
                                              :reads {:x {:rel :fact :by [:f] :on [:f] :bounded n}}})))
        [loose tight] (map bounded [1000 1])
        lg (log/in-memory loose)
        g (store-in-tmp)]
    (doseq [pos [1 2]] (log/append! lg [(fact "p/ws-1" pos :note {:text (str "t" pos)})]))
    (let [e (:ok (store/cold-start {:log lg :vocab loose :store g}))
          expect (rows-of e)
          _ (engine/flush! e)
          cut (groups/meta-of g)
          {e2 :ok from :from} (store/cold-start {:log lg :vocab tight :store g})]
      (is (= 2 from))
      (doseq [[verb f] {"flush!" engine/flush! "sweep!" engine/sweep! "evict!" #(engine/evict! % ["p/ws-1"])}]
        (is (= :bound-exceeded (try (f e2) nil (catch clojure.lang.ExceptionInfo x (get-in (ex-data x) [:failure :rule])))) verb))
      (is (= cut (groups/meta-of g)) "the store still holds the old definition's cut")
      (let [{e3 :ok from :from} (store/cold-start {:log lg :vocab loose :store g})]
        (is (= 2 from) "which the next restart keeps")
        (is (= expect (rows-of e3)))))))

(deftest a-value-held-across-a-rebuild-answers-what-it-held-once-the-store-is-written-over
  (doseq [[what rel] {"one whose groups leave with their owner" :ev-count "one that must stay resident" :proj-main
                      "one others read" :st}]
    (testing what
      (let [lg (log/in-memory resident)
            g (store-in-tmp)
            _ (doseq [cs (generate 9 60)] (log/append! lg cs))
            e (:ok (store/cold-start {:log lg :vocab resident :store g}))
            _ (engine/evict! e (vec (keys (:dir (:state (engine/value e))))))
            held (engine/value e)
            answers (fn [] (into {} (for [r compared] [r (:ok (engine/read-value e held r {}))])))
            expect (answers)]
        (is (seq (get expect rel)))
        (is (:ok (store/rebuild! e (bumped rel 2))))
        (is (= expect (answers)) "swapped in")
        (engine/flush! e)
        (is (= expect (answers)) "and flushed")
        (is (= expect (rows-of e)) "as the engine answers now")))))

(defn tagged-count [{:keys [ws]} {:keys [e]}] [{:ws ws :f :all :total (count e)}])
(defn kind-extract [acc [k]] {:kind k :total acc})

(deftest a-bound-counts-the-rows-of-keys-away
  (testing "in a rebuild of a per-owner function a relation no key owns reads"
    (let [with (fn [n & {:as more}]
                 (residency (update decl :derived merge
                                    {:tagged {:group [:ws] :key [:ws] :fn `tagged-count
                                              :reads {:e {:rel :ev :bounded n}}}}
                                    more)))
          over {:group [:f] :key [:f] :reads {:x {:rel :tagged :by [:f] :on [:f]}}
                :fold {:init 0 :add `sum-total :retract `sum-less :extract `sum-extract}}
          v1 (with 100) v2 (with 1 :over over)
          started (fn []
                    (let [lg (log/in-memory v1) g (store-in-tmp)]
                      (doseq [pos [1 2]] (log/append! lg [(fact "p/ws-1" pos :ev {:kind :a :n 1})]))
                      (let [e (:ok (store/cold-start {:log lg :vocab v1 :store g}))]
                        (engine/evict! e ["p/ws-1"])
                        {:log lg :store g :engine e})))]
      (is (= :bound-exceeded (get-in (store/rebuild! (:engine (started)) v2) [:failed :rule])))
      (let [{lg :log g :store} (started)
            {e :ok from :from} (store/cold-start {:log lg :vocab v2 :store g})]
        (is (= 2 from))
        (is (= :bound-exceeded (:rule (engine/settle! e)))))))
  (testing "in a step of a fold that keeps no rows"
    (let [v (residency (assoc-in decl [:derived :total]
                                 {:group [:kind] :key [:kind] :reads {:e {:rel :ev :by [:kind] :on [:kind] :bounded 2}}
                                  :fold {:init 0 :add `count-add :extract `kind-extract}}))]
      (is (some? v))
      (doseq [evict? [false true]]
        (let [lg (log/in-memory v)
              e (:ok (store/cold-start {:log lg :vocab v :store (store-in-tmp)}))]
          (doseq [pos [1 2]] (log/append! lg [(fact (str "p/ws-" pos) pos :ev {:kind :a :n 1})]))
          (engine/step! e)
          (when evict? (engine/evict! e ["p/ws-1" "p/ws-2"]))
          (log/append! lg [(fact "p/ws-3" 3 :ev {:kind :a :n 1})])
          (is (= [3 :total :bound-exceeded] ((juxt :pos :rel :rule) (:failed (engine/step! e)))) (str "evicted " evict?)))))))

(defn row-count [{:keys [g]} {:keys [x]}] [{:g g :n (count x)}])

(deftest base-rows-first-read-while-their-key-is-away-are-in-the-cut
  (let [attrs {:ws :string :i :int :g :string}
        keyed {:key [:ws :i] :attrs attrs}
        v (fn [derived]
            (:ok (vocab/vocabulary {:base {:a keyed :b keyed}
                                    :derived (merge {:per-ws {:group-by {:from :a :by [:ws] :agg {:n :count}}}} derived)
                                    :admission {:attr :ws :admits `string?} :residency {}})))
        across (fn [rel] {:group [:g] :key [:g] :fn `row-count :reads {:x {:rel rel :by [:g] :on [:g] :bounded 100}}})
        selected (fn [from pred] {:select {:from from :where pred}})
        none-of (fn [rel] (v {:n (selected rel `picks-none) :over (across :n)}))
        b-per-ws {:b-per-ws {:group-by {:from :b :by [:ws] :agg {:n :count}}}}
        put (fn [rel ws i] {:op :assert :rel rel :key [ws i] :row {:g "g"}})
        compare-all (fn [lg vocab e why]
                      (let [fresh (:ok (store/cold-start {:log lg :vocab vocab :store (temp-store)}))]
                        (doseq [rel (cons :b (:order vocab)) where [{} {:ws "x"}]
                                :when (or (empty? where) (#{:b :n :per-ws :b-per-ws} rel))]
                          (is (= (:ok (engine/read-rel fresh rel where)) (:ok (engine/read-rel e rel where)))
                              (str why ": " rel " " where)))))]
    (doseq [[what before after] [["a select rejecting every row" (none-of :a) (none-of :b)]
                                 ["a reader that keeps the rows resident"
                                  (v {}) (v {:over (across :b)})]
                                 ["rows the store holds from an earlier reading"
                                  (v b-per-ws) (v {:n (selected :b `picks-none) :over (across :n)})]]
            then [:restart :fault-in :read]]
      (testing (str what ", " then)
        (is (and before after) "both are admitted")
        (let [lg (log/in-memory before) g (temp-store)
              e (:ok (store/cold-start {:log lg :vocab before :store g}))
              step! (fn [& cs] (log/append! lg (vec cs)) (is (:ok (engine/step! e))))]
          (step! (put :a "x" 1) (put :b "x" 1) (put :b "x" 2))
          (step! (put :a "y" 1))
          (engine/evict! e ["x"])
          (when (str/starts-with? what "rows the store")
            ;; :b goes unread while a fact of it is retracted, its key away again
            (is (:ok (store/rebuild! e (v {}))))
            (engine/flush! e)
            (step! {:op :retract :rel :b :key ["x" 1]})
            (engine/evict! e ["x"]))
          (is (:ok (store/rebuild! e after)))
          (is (contains? (:evicted (:state (engine/value e))) "x") "the key stays away")
          (case then
            :restart (do (engine/flush! e)
                         (when-not (str/starts-with? what "a reader")
                           (is (empty? (filter #(= "x" (first %)) (keys (get-in (engine/value e) [:state :base :b]))))
                               "its rows leave memory again"))
                         (let [{e2 :ok from :from} (store/cold-start {:log lg :vocab after :store g})]
                           (is (pos? from) "the cut is kept")
                           (compare-all lg after e2 "restarted")))
            :fault-in (do (step! (put :a "x" 5)) (compare-all lg after e "faulted in"))
            :read (compare-all lg after e "read before a flush"))
          (groups/close-store! g))))))

(defn per-ws-g [{:keys [ws g]} {:keys [x]}] [{:ws ws :g g :n (count x)}])

(deftest a-restart-newly-reading-a-base-relation-keeps-the-cut-and-the-keys-away
  (let [attrs {:ws :string :i :int :g :string}
        keyed {:key [:ws :i] :attrs attrs}
        v (fn [derived]
            (:ok (vocab/vocabulary {:base {:a keyed :b keyed :c keyed :shared {:key [:i] :attrs {:i :int :g :string}}}
                                    :derived (merge {:per-ws {:group-by {:from :a :by [:ws] :agg {:n :count}}}} derived)
                                    :admission {:attr :ws :admits `string?} :residency {}})))
        across (fn [rel] {:over {:group [:g] :key [:g] :fn `row-count :reads {:x {:rel rel :by [:g] :on [:g] :bounded 100}}}})
        b-per-ws {:b-per-ws {:group-by {:from :b :by [:ws] :agg {:n :count}}}}
        put (fn [rel ws i] {:op :assert :rel rel :key [ws i] :row {:g "g"}})
        evicted #(:evicted (:state (engine/value %)))
        ;; an engine under `before`, cut with x and y away, and what restarts it under a vocabulary
        cut (fn [before policies]
              (let [lg (log/in-memory before) g (temp-store)
                    e (:ok (store/cold-start {:log lg :vocab before :store g :policies policies}))]
                (log/append! lg [(put :a "x" 1) (put :b "x" 1) (put :b "x" 2) (put :a "y" 1) (put :b "only-b" 1)
                                 {:op :assert :rel :shared :key [1] :row {:g "g"}}])
                (is (:ok (engine/step! e)))
                (engine/evict! e ["x" "y"])
                {:log lg :store g :start (fn [vocab] (store/cold-start {:log lg :vocab vocab :store g :policies policies}))}))
        compare-all (fn [{lg :log} vocab policies e why]
                      (let [fresh (:ok (store/cold-start {:log lg :vocab vocab :store (temp-store) :policies policies}))]
                        (doseq [rel (concat (filter #(seq (get-in vocab [:readers %])) [:b :shared]) (:order vocab))]
                          (is (= (:ok (engine/read-rel fresh rel {})) (:ok (engine/read-rel e rel {}))) (str why ": " rel)))))]
    (doseq [[what before after] [["one that stays resident" (v {}) (v (across :b))]
                                 ["one whose groups leave with their owner" (v {}) (v b-per-ws)]
                                 ["both" (v {}) (v (merge b-per-ws (across :b)))]
                                 ["one that read another before" (v (across :a)) (v (across :b))]]]
      (testing (str "a key-owned base relation, read by " what)
        (let [{:keys [log store start] :as c} (cut before {})
              {e :ok from :from} (start after)]
          (is (= 1 from) "the cut is kept")
          (is (nil? (engine/settle! e)))
          (is (= #{"x" "y"} (evicted e)) "the rebuild makes no key away resident")
          (engine/flush! e)
          (is (= #{"x" "y"} (evicted e)))
          (is (empty? (filter #(contains? (evicted e) (first %))
                              (when (not-any? #{:over} (:order after)) (keys (get-in (engine/value e) [:state :base :b])))))
              "rows read for keys away leave memory with the flush")
          (let [{again :ok from :from} (start after)]
            (is (= 1 from))
            (is (nil? (get-in (engine/value again) [:state :pending])))
            (compare-all c after {} again "at a later restart"))
          (compare-all c after {} e "restarted")
          (log/append! log [(put :b "x" 3) (put :b "y" 1)])
          (is (:ok (engine/step! e)))
          (compare-all c after {} e "and stepped")
          (groups/close-store! store))))
    (doseq [[policy from'] {:lazy 1 :none 1 :eager 0}]
      (testing (str "a base relation no key owns, read by a relation " policy)
        (let [policies {:over {:policy policy}} before (v (across :a)) after (v (across :shared))
              {:keys [store start] :as c} (cut before policies)
              {e :ok from :from} (start after)]
          (is (= from' from) "only one that must stay resident folds the log again")
          (compare-all c after policies e "restarted")
          (engine/flush! e)
          (let [{again :ok from :from} (start after)]
            (is (= 1 from))
            (compare-all c after policies again "at a later restart"))
          (groups/close-store! store))))
    (doseq [policy [:lazy :none]]
      (testing (str "a base relation no key owns, read by a relation " policy " beside a moved one that stays resident")
        (let [pinned (fn [version] {:pinned (assoc (:over (across :a)) :version version)})
              policies {:over {:policy policy}}
              before (v (pinned 1)) after (v (merge (pinned 2) (across :shared)))
              {:keys [store] :as c} (cut before {})
              start (fn [vocab] (store/cold-start {:log (:log c) :vocab vocab :store store :policies policies}))
              {e :ok from :from} (start after)]
          (is (= 1 from) "the resident one does not read it, so the cut is kept")
          (is (nil? (engine/settle! e)))
          (is (= #{"x" "y"} (evicted e)))
          (compare-all c after policies e "restarted")
          (groups/close-store! store))))
    (doseq [[what reader] {"across keys" (across :b)
                           "by key, and pinned by a reader across keys"
                           {:by-ws-g {:group [:ws :g] :key [:ws :g] :fn `per-ws-g
                                      :reads {:x {:rel :b :by [:ws :g] :on [:ws :g] :bounded 100}}}
                            :over {:group [:g] :key [:g] :fn `row-count
                                   :reads {:x {:rel :by-ws-g :by [:g] :on [:g] :bounded 100}}}}
                           "through a union"
                           (merge {:either {:union [:b :c] :key [:ws :i]}} (across :either))}
            how [:restart :rebuild]]
      (testing (str "a key-owned base relation newly read " what ", by a " (name how) ", while the keys away are :stale")
        (let [moved (assoc-in {:per-ws {:group-by {:from :a :by [:ws] :agg {:n :count}}}} [:per-ws :version] 2)
              before (v moved) after (v (merge moved reader))
              _ (is (and before after) "both are admitted")
              {:keys [log store start] :as c} (cut (v {}) {})
              {e :ok} (start before)
              _ (is (nil? (engine/settle! e)))
              _ (engine/flush! e)
              _ (is (= #{"x" "y"} (:stale (:state (engine/value e)))))
              e (case how
                  :restart (let [{e :ok from :from} (start after)] (is (= 1 from) "the cut is kept") e)
                  :rebuild (do (is (:ok (store/rebuild! e after))) e))]
          (is (nil? (engine/settle! e)))
          (is (= #{"x" "y"} (evicted e)) "the rebuild makes no key away resident")
          (engine/flush! e)
          (let [{again :ok from :from} (start after)]
            (is (= 1 from))
            (is (= #{"x" "y" "only-b"} (evicted again)) "every key is away, none brought back")
            (compare-all c after {} again "at a later restart"))
          (log/append! log [(put :b "x" 3) {:op :retract :rel :b :key ["only-b" 1]}])
          (is (:ok (engine/step! e)))
          (compare-all c after {} e "and stepped")
          (groups/close-store! store))))
    (doseq [how [:restart :rebuild]]
      (testing (str "a key away in a state adopted from another engine, its base rows then read across keys by a " (name how))
        (let [before (v b-per-ws) after (v (merge b-per-ws (across :b)))
              {:keys [log store start] :as c} (cut before {})
              {from-e :ok} (start before)
              other (temp-store)
              e (engine/engine {:log log :vocab before :policies {} :store other})]
          (is (:ok (engine/adopt! e {:state (:state (engine/value from-e))})))
          (is (contains? (:stale (:state (engine/value e))) "x") "this engine's store never held the key")
          (let [away (evicted e)
                e (case how
                    :restart (do (engine/flush! e)
                                 (let [{e :ok from :from} (store/cold-start {:log log :vocab after :store other})]
                                   (is (= 1 from) "the cut is kept")
                                   e))
                    :rebuild (do (is (:ok (store/rebuild! e after))) e))]
            (is (nil? (engine/settle! e)))
            (is (every? (evicted e) away) "the rebuild makes no key away resident")
            (compare-all c after {} e "rebuilt"))
          (groups/close-store! store)
          (groups/close-store! other))))
    (doseq [policy [:lazy :none]
            [what before] {"across keys" (across :a)
                           "a base relation no key owns" (across :shared)
                           "by key, its new reader across keys"
                           {:over {:group [:ws :g] :key [:ws :g] :fn `per-ws-g
                                   :reads {:x {:rel :a :by [:ws :g] :on [:ws :g] :bounded 100}}}}}]
      (testing (str "a relation " policy " reading " what ", unmoved, that a reader new here has maintained")
        (let [policies {:over {:policy policy}}
              after (v (merge before {:top {:group [:g] :key [:g] :fn `row-count
                                            :reads {:x {:rel :over :by [:g] :on [:g] :bounded 100}}}}))
              _ (is (some? after) "it is admitted")
              {:keys [log store start] :as c} (cut (v before) policies)
              {e :ok from :from} (start after)]
          (is (= 1 from) "no moved relation newly reads a base relation, so the cut is kept")
          (is (nil? (engine/settle! e)))
          (is (= #{"x" "y"} (evicted e)) "the rebuild makes no key away resident")
          (compare-all c after policies e "restarted")
          (engine/flush! e)
          (let [{again :ok from :from} (start after)]
            (is (= 1 from))
            (compare-all c after policies again "at a later restart"))
          (log/append! log [(put :a "x" 7) (put :a "y" 2)])
          (is (:ok (engine/step! e)))
          (compare-all c after policies e "and stepped")
          (groups/close-store! store))))
    (testing "a key-owned base relation newly read as a policy starts maintaining another relation"
      (let [after (v (across :b))
            {:keys [log store] :as c} (cut (v {}) {:per-ws {:policy :lazy}})
            {e :ok from :from} (store/cold-start {:log log :vocab after :store store})]
        (is (= 1 from) "the cut is kept")
        (is (nil? (engine/settle! e)))
        (is (= #{"x" "y"} (evicted e)) "the rebuild makes no key away resident")
        (compare-all c after {} e "restarted")
        (engine/flush! e)
        (let [{again :ok from :from} (store/cold-start {:log log :vocab after :store store})]
          (is (= 1 from))
          (compare-all c after {} again "at a later restart"))
        (log/append! log [(put :a "x" 7) (put :b "y" 1)])
        (is (:ok (engine/step! e)))
        (compare-all c after {} e "and stepped")
        (groups/close-store! store)))))
