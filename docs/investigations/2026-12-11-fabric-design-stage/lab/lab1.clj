;; LAB 1 — trace granularity. One module with a public API, private helpers, schemas; a design
;; declaring the module and its operations; claims reading them. Ten edits, each from the base;
;; for each tracing POLICY, which claims a change re-asks, against what a careful reviewer wants.
(require 'fukan.common.typing.malli 'fukan.infra.model '[fukan.fabric.liveness :as l] '[fukan.cozo.query :as cq]
         '[clojure.java.io :as io] '[clojure.set :as set] '[clojure.string :as str])

(def base-store "(ns sim.store
  \"The run store.\")

(defn- keep? [r] (some? (:id r)))
(defn- normalize [r] (assoc r :status (or (:status r) :new)))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]}
  runs
  \"Every run the store keeps.\"
  [db]
  (filter keep? (:runs db)))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  add
  \"Add a run.\"
  [db r]
  (update db :runs conj (normalize r)))

(defn size [db] (count (:runs db)))
")
(def base-board "(ns sim.board)\n(defn render [runs] (map :id runs))\n")

(defn design [ops]
  (vec (concat
        [{:sort :fukan.common.vocab.grouping/Grouping :id "design:store" :doc "The run store." :slots {:child (mapv #(str "design:store." %) ops)}}
         {:sort :fukan.common.vocab.grouping/Grouping :id "design:board" :doc "The board."}]
        (for [o ops] {:sort :fukan.common.vocab.grouping/Grouping :id (str "design:store." o) :doc (str "The " o " operation.")}))))

;; claim → [aspect, design elements it reads]
(def claims {"runs-shape" [:contract ["design:store.runs"]]
             "runs-ids"   [:behaviour ["design:store.runs"]]
             "add-new"    [:behaviour ["design:store.add"]]
             "store-api"  [:contract ["design:store"]]
             "board-ids"  [:behaviour ["design:board"]]})
;; design element → the code that realizes it
(def realized {"design:store" "sim.store" "design:board" "sim.board"
               "design:store.runs" "sim.store/runs" "design:store.add" "sim.store/add" "design:store.size" "sim.store/size"
               "design:store.clear" "sim.store/clear"})

(defn write! [{:keys [store board ops]}]
  (io/make-parents "src/sim/x")
  (spit "src/sim/store.clj" store) (spit "src/sim/board.clj" board)
  (spit "design.facts.edn" (pr-str (design ops))) (spit "ledger.edn" ""))

(defn build [] (l/build {:spec-dirs ["canvas"] :src "src" :ledger ["ledger.edn"] :facts {"design" ["design.facts.edn"]}}))

(defn graph [db]
  {:digest (into {} (cq/q '[:find ?i ?d :where [?n :entity/id ?i] [?n :digest/self ?d]] db))
   :private (into {} (cq/q '[:find ?i ?p :where [?n :entity/id ?i] [?n :val/private ?p]] db))
   :rels (cq/q '[:find ?fi ?k ?ti :where [?r :rel/from ?f] [?r :rel/to ?t] [?r :rel/kind ?k] [?f :entity/id ?fi] [?t :entity/id ?ti]] db)})

(defn out [g from kind] (set (for [[f k t] (:rels g) :when (and (= f from) (= k kind))] t)))
(defn ns-fns [g n] (out g n "child"))
(defn public [g ids] (set (remove #(get (:private g) %) ids)))
(defn closure [g fns]
  (loop [seen (set fns) todo (vec fns)]
    (if-let [f (peek todo)]
      (let [nxt (remove seen (filter #(get (:private g) %) (out g f "calls")))]
        (recur (into seen nxt) (into (pop todo) nxt)))
      seen)))

(defn code-of [g el]
  (let [c (realized el)] (if (str/includes? c "/") #{c} (public g (ns-fns g c)))))

(def policies
  {:module   (fn [g [_ els]] (into (set els) (mapcat #(let [n (first (str/split (realized %) #"/"))] (cons n (ns-fns g n))) els)))
   :api      (fn [g [_ els]] (into (set els) (mapcat #(code-of g %) els)))
   :closure  (fn [g [_ els]] (into (set els) (closure g (mapcat #(code-of g %) els))))
   ;; contract claims read the design and the signatures; behaviour claims read the closure
   :split    (fn [g [aspect els]]
               (if (= aspect :contract)
                 (into (set els) (mapcat (fn [el] (let [fs (code-of g el)] (if (str/includes? (realized el) "/") (mapcat #(out g % "signature") fs) []))) els))
                 (into (set els) (closure g (mapcat #(code-of g %) els)))))})

(def base {:store base-store :board base-board :ops ["runs" "add" "size"]})
(def edits
  [["e1 private keep? changes what runs returns" {:store (str/replace base-store "(some? (:id r))" "(some? (:ws r))")} #{"runs-ids"}]
   ["e2 private normalize changes add's default" {:store (str/replace base-store ":new)))" ":queued)))")} #{"add-new"}]
   ["e3 size's body changes (no claim on it)" {:store (str/replace base-store "(count (:runs db))" "(bounded-count 100 (:runs db))")} #{}]
   ["e4 runs refactored, same behaviour" {:store (str/replace base-store "(filter keep? (:runs db))" "(filter keep? (get db :runs))")} #{}]
   ["e5 runs' signature changes" {:store (-> base-store (str/replace "[:sequential :map]]}" "[:vector :map]]}") (str/replace "(filter keep? (:runs db))" "(filterv keep? (:runs db))"))} #{"runs-shape" "runs-ids"}]
   ["e6 a new public op, designed" {:store (str base-store "(defn clear [db] (assoc db :runs []))\n") :ops ["runs" "add" "size" "clear"]} #{"store-api"}]
   ["e7 a new public op, code only" {:store (str base-store "(defn clear [db] (assoc db :runs []))\n")} #{"store-api"}]
   ["e8 runs' docstring reworded" {:store (str/replace base-store "Every run the store keeps." "All runs the store holds.")} #{}]
   ["e9 a comment and blank lines" {:store (str/replace base-store "(defn size" ";; size is cheap\n\n\n(defn size")} #{}]
   ["e10 the board changes" {:board "(ns sim.board)\n(defn render [runs] (keep :id runs))\n"} #{"board-ids"}]])

(write! base)
(def g0 (graph (build)))
(def traces (into {} (for [[p f] policies] [p (into {} (for [[c spec] claims] [c (into {} (for [i (f g0 spec)] [i (get-in g0 [:digest i])]))]))])))

(def results
  (vec (for [[label change ideal] edits]
         (do (write! (merge base change))
             (let [g (graph (build))]
               {:edit label :ideal ideal
                :by (into {} (for [p (keys policies)]
                               [p (set (for [[c tr] (get traces p) :when (some (fn [[i d]] (not= d (get-in g [:digest i]))) tr)] c))]))})))))

(println "\nre-asked per edit (✓ = what a reviewer wants; +x wasted, -x missed)")
(doseq [{:keys [edit ideal by]} results]
  (println (format "%-46s ideal %s" edit (vec (sort ideal))))
  (doseq [p [:module :api :closure :split]
          :let [got (by p) waste (set/difference got ideal) miss (set/difference ideal got)]]
    (println (format "   %-8s %s%s" (name p) (if (and (empty? waste) (empty? miss)) "✓" "")
                     (str (when (seq waste) (str " +" (vec (sort waste)))) (when (seq miss) (str " -" (vec (sort miss)))))))))
(println "\ntotals (wasted re-asks / missed re-asks over 10 edits)")
(doseq [p [:module :api :closure :split]]
  (println (format "   %-8s wasted %2d  missed %2d" (name p)
                   (reduce + (map #(count (set/difference ((:by %) p) (:ideal %))) results))
                   (reduce + (map #(count (set/difference (:ideal %) ((:by %) p))) results)))))
