(ns nido.libraries.murmur.residency-test
  "Residency: an engine that evicts keys to its per-group store and faults them back in derives,
   at every position, what a plain engine derives over the log restricted to the keys read —
   INCREMENTAL = RECOMPUTE = BATCH under random eviction, the end-fact and idle tiers' sweeps,
   fault-in on write, during a step and on a keyed read, a key that starts being read (named by a
   claim, or admitted by name), and a cold start from the store at a random cut.

   The vocabulary exercises every path: a per-key ordered fold over a pass-through union; a fold
   over a base relation read only as operations; a group function over kept base rows; a select and
   a join across keys — a workstream's claim names a loop, so a loop is read only once a claim names
   it, and the join, keyed by the loop but read by the workstream, may not be evicted (pinned); a
   project fold no key owns, and one keeping its rows; and a broadcast under a tier, whose group may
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

(def compared [:fact :note :st :ev-count :notes :claims :loop-sum :claim-progress :proj-main :top-commits :closed-tier :rebase :board])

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

(defn- run-seed [seed n]
  (let [txs (generate seed n)
        dir (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)))
        lg (log/open (str dir "/log.db") resident)
        _ (doseq [cs txs] (log/append! lg cs))
        cap (atom 0)
        capped (assoc-in lg [:storage :read]
                         (let [rd (get-in lg [:storage :read])]
                           (fn [from limit] (let [m (- @cap from)] (if (pos? m) (rd from (if limit (min limit m) m)) [])))))
        g (groups/open-store (str dir "/store.db"))
        e (atom (:ok (store/cold-start {:log capped :vocab resident :store g})))
        r (java.util.Random. (+ 7919 seed))
        bad (atom [])
        acts (atom {})]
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
                         (reset! e (:ok (store/cold-start {:log capped :vocab resident :store g}))))
            :else nil))
        (when (or (zero? (mod pos 20)) (= pos n))
          (let [ref (reference txs pos (read-at txs pos n))]
            (doseq [rel compared
                    :let [got (:ok (engine/read-rel @e rel {}))]
                    :when (not= got (get ref rel))]
              (swap! bad conj {:pos pos :rel rel
                               :only-got (vec (take 2 (remove (set (get ref rel)) got)))
                               :only-ref (vec (take 2 (remove (set got) (get ref rel))))})))))
      {:seed seed :bad @bad :acts @acts
       :evicted (count (:evicted (:state (engine/value @e)))) :pinned (:pinned (:state (engine/value @e)) 0)}
      (finally (groups/close-store! g) (log/close! lg)))))

(deftest a-resident-engine-derives-what-a-plain-one-does-over-the-keys-read
  (let [rs (vec (for [s (range 1 13)] (run-seed s 240)))
        acts (apply merge-with + (map :acts rs))]
    (testing "every act was taken"
      (is (every? #(pos? (get acts % 0)) [:evict :sweep :keyed-read :restart]) (pr-str acts))
      (is (some (comp pos? :pinned) rs) "some group was pinned"))
    (doseq [{:keys [seed bad]} rs]
      (is (empty? bad) (str "seed " seed ": " (pr-str (take 3 bad)))))))
