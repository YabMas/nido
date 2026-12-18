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
            [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.store :as store]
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
  "The keys read once position `pos` is applied: the kinds read; every loop a claim has named by
   then; the operator stream once admitted by name (at n/2); the late stream, read by key from the
   first position on."
  [txs pos n]
  (let [named (set (for [cs (take pos txs) c cs :when (= :claim (:rel c))] (get-in c [:row :loop])))]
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

(defn- run-seed
  "One seed's run, every start under a materialization `policies-of` picks with the run's random."
  [seed n policies-of]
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
        start (fn [] (:ok (store/cold-start {:log capped :vocab resident :store g :policies (policies-of r)})))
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
      (finally (groups/close-store! g) (log/close! lg)))))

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
