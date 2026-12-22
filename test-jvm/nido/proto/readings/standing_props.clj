(ns nido.proto.readings.standing-props
  "Standing's relations (`nido.proto.readings.deep`) stepped through the engine over generated
   ledgers, against `of-design` over each whole ledger: after every transaction every standing row
   is the full recompute's, for every workstream, and the entries that bear on one design repaired
   no other's. A relation keyed without something `of-design` reads leaves a stale row here.

   The ledgers are the reading's own test's (`nido.coordinator.reading.footing-test/a-ledger`):
   every citation it follows, and on some seeds citations of a later entry, of the entry itself, of
   another kind or of nothing, and entries that do not read."
  (:require [nido.coordinator.reading.footing-test :as generated]
            [nido.coordinator.reading.ledger :as ledger]
            [nido.coordinator.reading.standing :as reading]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.deep :as deep]
            [nido.proto.readings.vocab :as rv]))

(def ^:private repaired "The groups of `:standing` derived since it was last emptied." (atom []))

(defn counted-standing-row [gk reads]
  (swap! repaired conj (:design-seq gk))
  (deep/standing-row gk reads))

(def ^:private relations
  [:standing-entries :standing-marks :footing-marks :baseline-marks :intent-marks :baseline-chains
   :goal-chains :design-footing :premised-designs :premises-cold :design-premises :standing-cold :standing])

(def declaration
  {:base {:ledger-index {:key [:ws :seq]
                         :attrs {:ws :string :seq :int :kind :keyword :at :string
                                 :retracts [:maybe :int] :content-digest :string}}
          :ws-live {:key [:ws] :attrs {:ws :string}}}
   :derived (assoc-in (select-keys deep/slice relations) [:standing :fn] `counted-standing-row)})

(def ^:private wss ["p/ws-1" "p/ws-2" "q/ws-1"])

(defn- ledgers
  "A ledger of `n` entries per workstream, a citation or an entry odd with probability `odd`."
  [^java.util.Random rng n odd]
  (into {} (for [ws wss] [ws (generated/a-ledger rng n odd)])))

(defn- appended [ws {:keys [row]}]
  {:op :assert :rel :ledger-index :key [ws (:seq row)]
   :row (merge {:retracts nil} row {:ws ws :content-digest (str ws "#" (:seq row))})})

(defn- recomputed
  "Every design's standing over the whole ledger, by [ws design-seq]."
  [taken]
  (into {} (for [[ws es] taken
                 :let [l (generated/whole es)
                       entry (into {} (map (juxt (comp :seq :row) :entry)) es)]
                 {d :seq kind :kind} (ledger/current-span (:entries l))
                 :let [design (when (= :design kind) (entry d))]
                 :when design]
             [[ws d] (let [[project id] (deep/split-key ws)]
                       (reading/of-design (assoc l :project project :id id) design))])))

(defn- held [e]
  (let [rows (vals (:ok (engine/read-rel e :standing {})))
        by-design (into {} (map (juxt (juxt :ws :design-seq) :standing)) rows)]
    (when (not= (count rows) (count by-design))
      (throw (ex-info "one design holds two standings" {:rows (map #(dissoc % :standing) rows)})))
    by-design))

(defn- reach
  "The most designs a transaction of the one entry `entry` may repair, or nil where the ledger
   itself decides: an approval, a verdict or a clearance its own design, a merge none."
  [{:keys [row entry]}]
  (case (:kind row)
    (:design-approved :design-verdict :design-cleared) (when entry 1)
    (:merged :baseline-review :note) 0
    nil))

(defn run-seed
  "Step one engine over seed `seed`'s ledgers, one to three entries a transaction, comparing after
   each; a workstream now and then stops and starts reading as one."
  [seed n odd]
  (let [rng (java.util.Random. seed)
        all (ledgers rng n odd)
        content (into {} (for [[ws es] all {:keys [row entry]} es]
                           [[(:kind row) (str ws "#" (:seq row))] (dissoc entry :seq :at)]))
        content (into {} (filter (comp seq val)) content)
        checked (mv/vocabulary declaration)
        vocab (or (:ok checked) (throw (ex-info "refused" checked)))
        lg (mlog/in-memory vocab)
        e (engine/engine {:log lg :vocab vocab :policies {}})
        step! (fn [changes]
                (mlog/append! lg (vec changes))
                (reset! repaired [])
                (let [r (engine/step! e)] (when (:failed r) (throw (ex-info "the step failed" {:failed (:failed r)}))))
                @repaired)
        live-row (fn [op ws] (cond-> {:op op :rel :ws-live :key [ws]} (= :assert op) (assoc :row {:ws ws})))]
    (with-redefs [rv/parsed (fn [kind digest]
                              ;; an entry whose record is empty still reads
                              (let [[ws n] (.split ^String digest "#")
                                    {:keys [entry]} (nth (all ws) (dec (parse-long n)))]
                                (when entry (or (content [kind digest]) {}))))]
      (step! (map #(live-row :assert %) wss))
      (loop [taken (zipmap wss (repeat [])) off #{} steps 0 repairs 0 failed []]
        (let [open (filter #(< (count (taken %)) n) wss)]
          (if (or (empty? open) (< 3 (count failed)))
            {:seed seed :odd odd :steps steps :repairs repairs :failed failed}
            (let [ws (nth open (.nextInt rng (count open)))
                  flip? (zero? (.nextInt rng 25))
                  k (min (- n (count (taken ws))) (nth [1 1 1 2 3] (.nextInt rng 5)))
                  es (subvec (all ws) (count (taken ws)) (+ k (count (taken ws))))
                  off' (cond-> off flip? ((if (off ws) disj conj) ws))
                  groups (step! (cond-> (mapv #(appended ws %) es)
                                  flip? (conj (live-row (if (off ws) :assert :retract) ws))))
                  taken (update taken ws into es)
                  full (recomputed (apply dissoc taken off'))
                  now (held e)
                  most (when (and (= 1 k) (not flip?)) (reach (first es)))
                  why (cond (not= full now) {:stale (vec (filter #(not= (full %) (now %)) (distinct (concat (keys full) (keys now)))))}
                            (and most (< most (count groups))) {:reached groups})]
              (recur taken off' (inc steps) (+ repairs (count groups))
                     (cond-> failed why (conj (assoc why :ws ws :entries (mapv :row es))))))))))))

(defn run
  "Seeds 1..`seeds` of `n` entries a workstream, a third of them holding no odd citation, a third
   some and a third many."
  [{:keys [seeds n] :or {seeds 150 n 40}}]
  (let [rs (vec (for [s (range 1 (inc seeds))] (run-seed s n (nth [0.0 0.08 0.3] (mod s 3)))))
        bad (filterv (comp seq :failed) rs)]
    {:ok (empty? bad) :seeds seeds :n n
     :steps (reduce + (map :steps rs)) :repairs (reduce + (map :repairs rs))
     :failed-seeds (count bad) :failed (vec (take 5 bad))}))
