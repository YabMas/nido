(ns nido.coordinator.reading.footing-test
  "A design's standing read over its footing alone is its standing over the whole ledger, on ledgers
   generated to hold every citation `of-design` follows, the odd ones included; and an entry reaches
   the footing of no design but those it bears on."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.standing :as reading]
   [nido.coordinator.report.model :as model]))

;; ── generated ledgers ────────────────────────────────────────────────────────

(defn- model [& elements]
  {:elements (vec (for [e elements] {:id e :sort :module}))
   :claims   (vec (for [e elements] {:id (str "c-" e) :about [e] :statement (str e " holds")
                                     :falsified-by "it does not" :evidence {:by :round}}))})

(defn a-ledger
  "`n` entries drawn from `rng`, each {:row index-row :entry parsed}, :entry nil for one that does
   not read. A citation names an earlier entry of the kind it is of, or now and then any seq at
   all: a later one, itself, one of another kind or none the ledger holds."
  [^java.util.Random rng n odd]
  (let [chance (fn [p] (< (.nextDouble rng) p))
        pick   (fn [xs] (when (seq xs) (nth xs (.nextInt rng (count xs)))))]
    (reduce
     (fn [es i]
       (let [of     (fn [kind] (keep #(when (= kind (:kind (:row %))) (:seq (:row %))) es))
             cite   (fn [kind] (if (chance odd) (inc (.nextInt rng (+ n 3)))
                                   (let [ss (vec (of kind))] (if (chance 0.5) (peek ss) (pick ss)))))
             ref    (fn [m k v] (cond-> m v (assoc k {:seq v})))
             kind   (pick [:design :design :design :design-approved :design-verdict :design-cleared
                           :baseline :baseline :baseline :intent :intent :retraction :retraction
                           :merged :generation :baseline-review :note])
             kind   (if (and (= :generation kind) (chance 0.7)) :design kind)
             elements (filter (fn [_] (chance 0.6)) ["a" "b" "c"])
             entry  (case kind
                      ;; it names elements and states no claim, so what its survey says of them
                      ;; are its premises; one it restated would be none
                      :design          (cond-> (-> {:model (assoc (apply model elements) :claims [])}
                                                   (ref :baseline (cite :baseline)) (ref :intent (cite :intent)))
                                         (chance 0.2) (assoc :envisioned true))
                      :baseline        (cond-> (-> {:model (apply model elements)} (ref :intent (cite :intent)))
                                         (chance 0.7) (ref :supersedes (cite :baseline)))
                      :intent          (cond-> {} (chance 0.7) (ref :supersedes (cite :intent)))
                      :design-approved (ref {} :design (cite :design))
                      :design-verdict  {:design-seq (cite :design) :verdict (pick [:invalidated :approved])}
                      :design-cleared  (cond-> (ref {} :design (cite :design))
                                         (chance 0.8) (assoc :premises {:baseline {:seq (cite :baseline)}
                                                                        :confirmed (filterv (fn [_] (chance 0.6)) ["c-a" "c-b" "c-c"])
                                                                        :out-of-reach (filterv (fn [_] (chance 0.2)) ["c-a" "c-b"])}))
                      ;; a retraction always names something: its contract requires a target
                      :retraction      (ref {} :retracts (or (cite (pick [:design :baseline :intent :baseline-review])) 1))
                      {})
             row    (cond-> {:seq i :kind kind :at (str "t" i)}
                      (= :retraction kind) (assoc :retracts (get-in entry [:retracts :seq])))
             read?  (not (chance (/ odd 8)))]
         (conj es {:row row :entry (when read? (assoc entry :seq i :at (:at row)))})))
     [] (range 1 (inc n)))))

(defn whole
  "The ledger of `es` as `of-design`'s caller hands it."
  [es]
  (let [by-kind (group-by (comp :kind :row) es)]
    (ledger/handed :brian "ws-1" (mapv :row es)
                   (into {} (map (fn [k] [k (into [] (keep :entry) (by-kind k))]))
                         (conj (:of-design reading/weighs) :design)))))

(defn- marks-of [es]
  (for [{:keys [row entry]} es :when (contains? reading/footed-kinds (:kind row))]
    (reading/mark row entry)))

(defn- keyed
  "Per design of the span, the marks its footing names, as a relation keyed by it gathers them."
  [es]
  (let [marks  (marks-of es)
        chains (fn [kind] (into {} (map (juxt :chain :marks)) (reading/chains (filter #(= kind (:kind %)) marks))))
        surveys (chains :baseline) goals (chains :intent)]
    (into {} (for [{:keys [design-seq rows premise-chain goal-chain base-goal-chain]}
                   (reading/footings (filter reading/places? marks))]
               [design-seq (concat rows (surveys premise-chain) (goals goal-chain) (goals base-goal-chain)
                                   (filter #(= design-seq (:about %)) marks))]))))

(defn- standings
  "[the span's standings over the whole ledger, over each design's footing], by design."
  [es]
  (let [l      (whole es)
        entry  (into {} (map (juxt (comp :seq :row) :entry)) es)
        span   (filter #(= :design (:kind %)) (ledger/current-span (:entries l)))]
    [(into {} (for [{d :seq} span :let [design (entry d)] :when design] [d (reading/of-design l design)]))
     (into {} (for [[d marks] (keyed es)]
                [d (let [design (entry d) premise (get-in design [:baseline :seq])
                           survey (some #(when (and (= premise (:seq (:row %))) (= :baseline (:kind (:row %)))) (:entry %)) es)]
                       (reading/of-design-on :brian "ws-1" d marks (model/premises survey design) (comp entry :seq)))]))]))

(deftest a-footing-is-all-a-designs-standing-reads
  (let [reasons (atom {}) resting (atom #{})]
    (doseq [odd [0.0 0.08] seed (range 150)
            :let [es (a-ledger (java.util.Random. (+ seed (long (* 1000000 odd)))) 28 odd)]
            n (range 1 (inc (count es)))
            :let [[full footed] (standings (subvec es 0 n))]]
      (doseq [s (vals full)] (swap! reasons update (get-in s [:blocked :reason] (if (:cleared? s) :cleared :open)) (fnil inc 0)))
      (doseq [s (vals full) :let [{:keys [derived unconfirmed]} (:premises s)] :when (seq derived)]
        (swap! resting conj (if (seq unconfirmed) :owed :confirmed)))
      (when (not= full footed)
        (is (= full footed) (str "seed " seed " odd " odd " at " n))))
    (testing "the ledgers reach every answer of-design gives"
      (is (= #{:cleared :open :goal-retracted :design-retracted :design-invalidated :goal-superseded
               :premise-goal-superseded :no-premise :premise-retracted :premise-superseded
               :premise-predates-merge :unreadable-ledger}
             (set (keys @reasons)))
          (pr-str @reasons))
      (is (= #{:owed :confirmed} @resting) "designs rest on premises, confirmed and not"))))

;; ── what an entry reaches ────────────────────────────────────────────────────

(def ^:private two-arcs
  "Two goals, a survey and a design on each, and a second design on the first."
  (let [e (fn [n kind m] {:row {:seq n :kind kind :at (str "t" n)} :entry (assoc m :seq n :at (str "t" n))})]
    [(e 1 :intent {}) (e 2 :baseline {:intent {:seq 1}})
     (e 3 :intent {}) (e 4 :baseline {:intent {:seq 3}})
     (e 5 :design {:baseline {:seq 2} :intent {:seq 1}})
     (e 6 :design {:baseline {:seq 2} :intent {:seq 1}})
     (e 7 :design {:baseline {:seq 4} :intent {:seq 3}})]))

(defn- reached
  "The designs of `two-arcs` whose marks move when an entry of `kind` is appended."
  [kind entry]
  (let [row    (cond-> {:seq 8 :kind kind :at "t8"}
                 (= :retraction kind) (assoc :retracts (get-in entry [:retracts :seq])))
        before (keyed two-arcs)
        after  (keyed (conj two-arcs {:row row :entry (some-> entry (assoc :seq 8 :at "t8"))}))]
    (set (for [d [5 6 7] :when (not= (before d) (after d))] d))))

(deftest an-entry-reaches-only-the-designs-it-bears-on
  (is (= #{5} (reached :design-approved {:design {:seq 5}})))
  (is (= #{5} (reached :design-verdict {:design-seq 5 :verdict :invalidated})))
  (is (= #{5} (reached :design-cleared {:design {:seq 5}})))
  (is (= #{5} (reached :retraction {:retracts {:seq 5}})))
  (is (= #{5 6} (reached :retraction {:retracts {:seq 2}})) "both designs rest on the first survey")
  (is (= #{7} (reached :retraction {:retracts {:seq 3}})))
  (is (= #{5 6} (reached :baseline {:supersedes {:seq 2} :intent {:seq 1}})))
  (is (= #{7} (reached :intent {:supersedes {:seq 3}})))
  (is (= #{} (reached :baseline {:intent {:seq 1}})) "a survey of its own chain")
  (is (= #{} (reached :merged {})) "a landing after them")
  (is (= #{} (reached :design {:baseline {:seq 2} :intent {:seq 1}})) "another design")
  (is (= #{} (reached :baseline-review {})))
  (is (= #{5 6 7} (reached :retraction nil)) "an entry that does not read"))
