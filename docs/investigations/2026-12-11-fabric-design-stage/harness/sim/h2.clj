(ns sim.h2
  "The design stage on the fabric, v2. One PROJECT (code, a design store, one shared ledger) and any
   number of WORKSTREAMS on it, each with its own intent. The design store is data, rendered where
   the project keeps its design: `canvas/` (a project on fukan) or a facts file nido holds (a project
   that is not). The algorithm never asks which: it reads the model.

   A workstream's design stage is one loop — RE-ENVISION:
     1. affirm   the workstream names its scope (code namespaces); the fabric says which are covered
                 by a declared design element. Uncovered → the designer establishes them.
     2. envision the designer edits the design (elements, claims, justifications) and links it to the
                 workstream's Done-when parts.
     3. converge the fabric says what is due; each item goes to who can settle it (judge, person,
                 designer); repeat until nothing is.
   Traces: a judged claim reads design elements; its trace is those elements plus the public
   functions realizing them and the private functions they call (lab 1's `split`)."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.set :as set]
            [clojure.string :as str]
            [fukan.canvas.core.structure :as structure]
            [fukan.canvas.ingestion.canvas-source :as canvas-source]
            [fukan.cozo.query :as cq]
            [fukan.fabric.liveness :as liveness]
            [fukan.common.typing.malli]
            [fukan.infra.model]))

(defonce st (atom nil))
(defn- root [& ps] (str (apply io/file (:root @st) ps)))
(defn- spit! [path s] (io/make-parents path) (spit path s))
(defn- tick! [] (java.util.Date. (* 60000 (:clock (swap! st update :clock inc)))))
(defn- rid! [p] (str p "-" (:n (swap! st update :n inc))))

;; ── identities: where the design lives decides an element's id, nothing else ──

(def cns 'canvas.sim.design)
(defn eid "The id of design node `nm`." [nm]
  (if (= :canvas (:home @st)) (str cns "/" nm) (str "design:" nm)))
(defn wid "The id of workstream `ws`'s node `nm`." [ws nm] (str ws ":" nm))
(defn goal [ws] (wid ws "goal"))
(defn dw [ws i] (wid ws (str "done-when-" i)))
(defn part [ws i] (wid ws (str "part-" i)))
(defn link [ws el i] (wid ws (str "realizes-" el "-" i)))
(defn ob [ws el i] (str (link ws el i) "⊗" (dw ws i)))

;; ── rendering the design store ───────────────────────────────────────────────

(defn- sym-list [xs] (str "[" (str/join " " xs) "]"))

(defn- render-canvas [{:keys [elements claims justifications]}]
  (str "(ns " cns "\n  (:require [fukan.common.vocab.grouping :refer [Grouping]]\n"
       "            [fukan.fabric.level :refer [Level]]\n            [fukan.fabric.claim :refer [Claim]]\n"
       "            [fukan.fabric.justification :refer [Justification]]))\n\n"
       (str/join (for [[nm {:keys [doc]}] (sort-by key elements)
                       :when (empty? (get-in elements [nm :children]))]
                   (str "(Grouping " nm " " (pr-str doc) ")\n")))
       (str/join (for [[nm {:keys [doc children]}] (sort-by key elements) :when (seq children)]
                   (str "(Grouping " nm " " (pr-str doc) " {:child " (sym-list children) "})\n")))
       "(Level intent \"What it is for.\" {:produced-on \"intent\"})\n"
       "(Level design \"How it is built.\" {:above intent :member " (sym-list (sort (keys elements))) "})\n"
       "(Level impl \"The code.\" {:above design :produced-on \"code\"})\n"
       (str/join (for [[nm {:keys [doc owner reads kind source]}] (sort-by key claims)]
                   (str "(Claim " nm " " (pr-str doc) " {:owner " owner " :reads " (sym-list reads)
                        " :kind " (pr-str (or kind "guarantee")) " :source " (pr-str (or source "judged")) "})\n")))
       (str/join (for [[nm {:keys [owner target premises]}] (sort-by key justifications)]
                   (str "(Justification " nm " \"Because.\" {:owner " owner " :target " target
                        " :premises " (sym-list premises) " :form \"composition\"})\n")))))

(defn- render-facts [{:keys [elements claims justifications]}]
  (vec (concat
        [{:sort :fukan.fabric.level/Level :id "design:level-intent" :doc "What it is for." :slots {:produced-on "intent"}}
         {:sort :fukan.fabric.level/Level :id "design:level-design" :doc "How it is built."
          :slots {:above "design:level-intent" :member (mapv eid (sort (keys elements)))}}
         {:sort :fukan.fabric.level/Level :id "design:level-impl" :doc "The code."
          :slots {:above "design:level-design" :produced-on "code"}}]
        (for [[nm {:keys [doc children]}] (sort-by key elements)]
          (cond-> {:sort :fukan.common.vocab.grouping/Grouping :id (eid nm) :doc doc}
            (seq children) (assoc :slots {:child (mapv eid children)})))
        (for [[nm {:keys [doc owner reads kind source]}] (sort-by key claims)]
          {:sort :fukan.fabric.claim/Claim :id (eid nm) :doc doc
           :slots {:owner (eid owner) :reads (mapv eid reads) :kind (or kind "guarantee") :source (or source "judged")}})
        (for [[nm {:keys [owner target premises]}] (sort-by key justifications)]
          {:sort :fukan.fabric.justification/Justification :id (eid nm) :doc "Because."
           :slots {:owner (eid owner) :target (eid target) :premises (mapv eid premises) :form "composition"}}))))

(defn- realization-facts
  "Code realizing the design: a link from each namespace or function to the element it builds."
  [{:keys [elements]}]
  (vec (for [[nm {:keys [code]}] (sort-by key elements) :when code]
         {:sort :fukan.fabric.realizes/Realizes :id (str "realization:" nm) :slots {:lower code :upper (eid nm)}})))

(defn- ws-facts
  "Workstream `ws`'s intent and its design links. The goal contains one element per Done-when part,
   each owning that part's claim. An element serving a part (`serves` {el [i…]}) realizes the PART
   formally, so the part's claim reaches it as an obligation and nothing else does; a fulfilment
   justification per obligation in `argue` ({[el i] [claim…]}) says which design claims meet it."
  [ws {:keys [goal-doc done-when serves argue]}]
  (let [parts (vec (map-indexed (fn [i t] [(inc i) t]) done-when))]
    {:intent (vec (concat
                   [{:sort :fukan.common.vocab.grouping/Grouping :id (goal ws) :doc goal-doc
                     :slots {:child (mapv #(part ws (first %)) parts)}}]
                   (for [[i t] parts] {:sort :fukan.common.vocab.grouping/Grouping :id (part ws i) :doc t})
                   (for [[i t] parts]
                     {:sort :fukan.fabric.claim/Claim :id (dw ws i) :doc t
                      :slots {:owner (part ws i) :reads [(part ws i)] :kind "guarantee" :source "judged"}})))
     :workstream (vec (concat
                       (for [[el is] (sort-by key serves), i (sort is)]
                         {:sort :fukan.fabric.realizes/Realizes :id (link ws el i)
                          :slots {:lower (eid el) :upper (part ws i) :formal true}})
                       (for [[[el i] _] (sort-by key argue)]
                         {:sort :fukan.fabric.realizes/Obligation :id (str "obligation:" (ob ws el i))
                          :slots {:link (link ws el i) :claim (dw ws i)}})
                       (for [[[el i] premises] (sort-by key argue)]
                         {:sort :fukan.fabric.justification/Justification :id (wid ws (str "fulfils-" el "-" i))
                          :doc "Why the element meets the part."
                          :slots {:owner (eid el) :target (str "obligation:" (ob ws el i)) :premises (mapv eid premises)
                                  :form "fulfilment"}})))}))

;; ── building ─────────────────────────────────────────────────────────────────

(defn- write-all! [ws]
  (let [d (:design @st)]
    (if (= :canvas (:home @st))
      (spit! (root "canvas" "sim" "design.clj") (render-canvas d))
      (spit! (root "nido" "design.facts.edn") (pr-str (render-facts d))))
    (spit! (root "nido" "realization.facts.edn") (pr-str (realization-facts d)))
    (when ws
      (let [{:keys [intent workstream]} (ws-facts ws (get-in @st [:ws ws]))]
        (spit! (root "nido" ws "intent.facts.edn") (pr-str intent))
        (spit! (root "nido" ws "workstream.facts.edn") (pr-str workstream))))
    (spit! (root "nido" "ledger.edn") (str/join "\n" (map pr-str (:records @st))))))

(defn- reload-canvas! []
  (when (find-ns cns) (remove-ns cns))
  (when (= :canvas (:home @st))
    (binding [canvas-source/*spec-dirs* ["canvas"]] (require cns :reload))))

(defn build!
  "The model as workstream `ws` sees it (its intent and links; the project's design and ledger)."
  [ws]
  (write-all! ws)
  (reload-canvas!)
  (let [t0 (System/nanoTime)
        facts (cond-> {"realization" [(root "nido" "realization.facts.edn")]}
                (not= :canvas (:home @st)) (assoc "design" [(root "nido" "design.facts.edn")])
                ws (assoc "intent" [(root "nido" ws "intent.facts.edn")] "workstream" [(root "nido" ws "workstream.facts.edn")]))
        db (liveness/build {:spec-dirs ["canvas"] :src (root "src") :ledger [(root "nido" "ledger.edn")] :facts facts})
        report (liveness/report db {:code? true})]
    (swap! st assoc :db db :report report :ws-now ws)
    (swap! st update :build-ms (fnil conj []) (/ (- (System/nanoTime) t0) 1e6))
    db))

(defn- q [query & args] (apply cq/q query (:db @st) args))
(defn digest [i] (ffirst (q '[:find ?d :in $ ?i :where [?n :entity/id ?i] [?n :digest/self ?d]] i)))

;; ── traces (lab 1's split policy) ────────────────────────────────────────────

(defn- graph []
  {:private (into {} (q '[:find ?i ?p :where [?n :entity/id ?i] [?n :val/private ?p]]))
   :rels (q '[:find ?fi ?k ?ti :where [?r :rel/from ?f] [?r :rel/to ?t] [?r :rel/kind ?k] [?f :entity/id ?fi] [?t :entity/id ?ti]])})

(defn- out [g from kind] (set (for [[f k t] (:rels g) :when (and (= f from) (= k kind))] t)))

(defn- code-of [g el]
  (when-let [c (get-in @st [:design :elements el :code])]
    (if (str/includes? c "/") #{c} (set (remove #(get (:private g) %) (out g c "child"))))))

(defn- closure [g fns]
  (loop [seen (set fns) todo (vec fns)]
    (if-let [f (peek todo)]
      (let [nxt (remove seen (filter #(get (:private g) %) (out g f "calls")))]
        (recur (into seen nxt) (into (pop todo) nxt)))
      seen)))

(defn- footprint [claim]
  (let [g (graph) {:keys [reads]} (get-in @st [:design :claims claim])
        els (mapcat (fn [r] (cons r (get-in @st [:design :elements r :children]))) reads)]
    (distinct (concat [(eid claim)] (map eid els) (closure g (mapcat #(code-of g %) els))))))

(defn- trace-now [ids] (vec (for [i ids :let [d (digest i)] :when d] [i d])))
(defn- current? [trace] (every? (fn [[i d]] (= d (digest i))) trace))

;; ── reading the fabric: who must act ─────────────────────────────────────────

(defn- add! [r] (swap! st update :records conj r) r)
(defn- count! [k n] (when (pos? n) (swap! st update-in [:cost (:ws-now @st) k] (fnil + 0) n)))

(defn- rows [] (:nodes (:report @st)))
(defn- by-node [] (into {} (map (juxt :node identity)) (rows)))
(defn- nm-of [i] (cond (str/starts-with? i "design:") (subs i 7)
                       (str/includes? i "/") (last (str/split i #"/"))
                       :else i))

(defn- justification-ids
  "Every justification the model holds, as {id {:target id :premises [ids]}}."
  []
  (let [d (:design @st)
        ws (:ws-now @st)]
    (merge (into {} (for [[nm {:keys [target premises]}] (:justifications d)]
                      [(eid nm) {:target (eid target) :premises (mapv eid premises)}]))
           (when ws
             (into {} (for [[[el i] premises] (get-in @st [:ws ws :argue])]
                        [(wid ws (str "fulfils-" el "-" i)) {:target (ob ws el i) :premises (mapv eid premises)
                                                              :trace-extra [(link ws el i) (dw ws i)]}]))))))

(defn- just-current? [j]
  (some #(and (= (:subject %) j) (= :truth (:aspect %)) (current? (:trace %))) (:records @st)))

(defn- open-rebuttals
  "Rebuttals aimed at `x` that no later failing evidence on them and no acceptance cleared."
  [x]
  (let [recs (:records @st)]
    (for [{:keys [id aim at]} recs
          :when (and (= aim x) (some? (:against (first (filter #(= id (:id %)) recs)))))
          :when (not-any? #(or (and (= (:subject %) id) (= :fails (:verdict %)) (pos? (compare (:at %) at)))
                               (= (:of %) id))
                          recs)]
      id)))

(defn gates*
  "Who must act, read off liveness alone."
  []
  (let [n        (by-node)
        st-of    #(get-in n [% :status])
        because  (fn [x] (set (map :because (get-in n [x :why]))))
        root?    #(get-in n [% :root-cause])
        open-on  (fn [x] (mapcat :by (filter #(= :rebutted (:because %)) (get-in n [x :why]))))
        d        (:design @st)
        claims   (for [[nm c] (:claims d)] (assoc c :id (eid nm) :name nm))
        guar     (filter #(not= "assumption" (:kind %)) claims)
        assum    (filter #(= "assumption" (:kind %)) claims)
        justs    (justification-ids)
        justified (set (map :target (vals justs)))
        unformed (set (map :claim (get-in @st [:report :flags :unformed])))
        ;; the design stage asks only for what serves this workstream's Done-when parts
        serves   (set (map first (cq/q '[:find ?i :in $ % :where (fabric-serves ?g) [?g :entity/id ?i]]
                                       (:db @st) (structure/vocab-rules))))
        wanted?  #(and (#{:live :due} (st-of %)) (serves %))
        obs      (filter #(= :obligation (:kind %)) (rows))
        judge-truth (for [{:keys [id source]} guar
                          :when (and (= :due (st-of id)) (serves id) (root? id) (not= "computed" source)
                                     (not ((because id) :compound))
                                     (not (and (justified id) (empty? (open-on id)) (not ((because id) :failed)))))]
                      id)
        judge-form (for [{:keys [id]} claims :when (and (wanted? id) (unformed id))] id)
        judge-just (for [[j {:keys [target]}] justs
                         :when (and (or (wanted? target) (some #(and (= (:node %) target) (#{:live :due} (:status %))) obs))
                                    (not (just-current? j)))]
                     j)
        ob-unargued (for [{:keys [node status]} obs :when (and (= :due status) (not (justified node)))] node)
        person   (for [{:keys [id]} assum :when (and (= :due (st-of id)) (serves id) (or ((because id) :unaccepted) ((because id) :rebutted)))] id)
        designer (concat (for [{:keys [id source]} claims
                               :when (and (wanted? id) (or ((because id) :compound) ((because id) :unanswered)
                                                           (and (= "computed" source) (= :due (st-of id)))))]
                           id)
                         ob-unargued
                         (for [j (keys justs) :when (and (seq (open-rebuttals j)) (just-current? j))] j)
                         ;; a Done-when part nothing serves: the designer places it
                         (let [ws (:ws-now @st) served (set (mapcat val (get-in @st [:ws ws :serves])))]
                           (when ws (for [i (range 1 (inc (count (get-in @st [:ws ws :done-when])))) :when (not (served i))]
                                      (part ws i)))))]
    {:judge-truth (vec (sort judge-truth)) :judge-form (vec (sort judge-form)) :judge-just (vec (sort judge-just))
     :person (vec (sort person)) :designer (vec (sort designer))
     :due (vec (sort (for [{:keys [id]} claims :when (= :due (st-of id))] id)))
     :serves (vec (sort (filter serves (map :id claims))))
     :obligations (into (sorted-map) (for [{:keys [node status]} obs] [node status]))
     :moot (vec (sort (for [{:keys [id]} claims :when (= :moot (st-of id))] id)))
     :cleared? (and (empty? designer)
                    (every? #(or (not= :due (st-of (:id %))) (not (serves (:id %)))) guar)
                    (every? #(not= :due (:status %)) obs)
                    (not-any? #((because (:id %)) :rebutted) assum))
     :intent (into (sorted-map) (for [{:keys [node status kind]} (rows)
                                      :when (and (not= kind :obligation) (str/includes? node ":done-when-"))]
                                  [node status]))
     :flags (select-keys (get-in @st [:report :flags]) [:unresolved :orphans :irrelevant :unassigned])}))

(defn gates []
  (let [g (gates*) s #(mapv nm-of %)]
    (-> g (update :judge-truth s) (update :judge-form s) (update :judge-just s) (update :person s)
        (update :designer s) (update :due s) (update :moot s) (update :serves s)
        (assoc :judge (vec (sort (distinct (map nm-of (concat (:judge-truth g) (:judge-form g) (:judge-just g))))))))))

;; ── affirm: which of the scope the design already covers ─────────────────────

(defn coverage
  "For each namespace in `scope`, the design element a realization link says it builds, or nil."
  [scope]
  (let [links (into {} (cq/q '[:find ?lo ?up :in $ % :where [?l :entity/id ?li] [(clojure.string/starts-with? ?li "realization:")]
                               (fabric-realizes-ends ?l ?x ?y) [?x :entity/id ?lo] [?y :entity/id ?up]]
                             (:db @st) (structure/vocab-rules)))]
    (into (sorted-map) (for [n scope] [n (get links n)]))))

;; ── actors ───────────────────────────────────────────────────────────────────

(defn design!
  "The designer's edit to the project's design: merge `elements`, `claims`, `justifications` (maps by
   name; a nil value removes)."
  [{:keys [elements claims justifications]}]
  (count! :designer-edits 1)
  (letfn [(m [a b] (reduce (fn [acc [k v]] (if (nil? v) (dissoc acc k) (assoc acc k v))) (or a {}) b))]
    (swap! st update :design #(-> % (update :elements m elements) (update :claims m claims)
                                  (update :justifications m justifications)))))

(defn intent!
  "Open or change workstream `ws`: its goal, Done-when parts, scope (namespaces), which element
   serves which parts (`serves` {el [i…]}), and the argument for each (`argue` {[el i] [claim…]})."
  [ws m] (swap! st update-in [:ws ws] merge m))

(defn code! [path src] (spit! (root "src" path) src))

(defn round!
  "The judge answers what is routed to it, scripted by `verdicts` (name → :holds/:fails; default
   :holds) and `compound` (names whose form fails). A confirmed claim clears its open findings."
  [ws & {:keys [verdicts compound] :or {verdicts {} compound #{}}}]
  (build! ws)
  (let [g (gates*) at (tick!) justs (justification-ids)
        n (by-node)
        open-on (fn [x] (mapcat :by (filter #(= :rebutted (:because %)) (get-in n [x :why]))))]
    (count! :judge-truth (count (:judge-truth g))) (count! :judge-form (count (:judge-form g)))
    (count! :judge-just (count (:judge-just g)))
    (doseq [c (:judge-form g)]
      (add! {:id (rid! "ev") :subject c :aspect :form :verdict (if (compound (nm-of c)) :fails :holds) :by "judge" :at at :trace (trace-now [c])}))
    (doseq [c (:judge-truth g) :let [v (get verdicts (nm-of c) :holds)]]
      (add! {:id (rid! "ev") :subject c :aspect :truth :verdict v :by "judge" :at at :trace (trace-now (footprint (nm-of c)))})
      (if (= :fails v)
        (add! {:id (rid! "rb") :aim c :against :truth :by "judge" :at at :text (str (nm-of c) " does not hold")})
        (doseq [r (open-on c)]
          (add! {:id (rid! "ev") :subject r :aspect :truth :verdict :fails :by "judge" :at at :trace (trace-now [r])}))))
    (doseq [j (:judge-just g) :let [{:keys [target premises trace-extra]} (justs j) v (get verdicts (nm-of j) :holds)]]
      (add! {:id (rid! "ev") :subject j :aspect :truth :verdict v :by "judge" :at at
             :trace (trace-now (concat [j] (when-not trace-extra [target]) trace-extra premises))})
      (if (= :fails v)
        (add! {:id (rid! "rb") :aim j :against :truth :by "judge" :at at :text (str (nm-of j) " does not hold")})
        (doseq [r (open-rebuttals j)]
          (add! {:id (rid! "ev") :subject r :aspect :truth :verdict :fails :by "judge" :at at :trace (trace-now [r])}))))
    (swap! st assoc :last-asked (mapv nm-of (distinct (concat (:judge-truth g) (:judge-form g) (:judge-just g)))))))

(defn person! [ws & {:keys [accept] :or {accept #{}}}]
  (build! ws)
  (let [g (gates*) at (tick!) n (by-node)]
    (count! :person (count (:person g)))
    (doseq [c (:person g) :when (accept (nm-of c))]
      (add! {:id (rid! "ac") :of c :read (digest c) :by "person" :at at})
      (doseq [r (mapcat :by (filter #(= :rebutted (:because %)) (get-in n [c :why])))]
        (add! {:id (rid! "ac") :of r :read (digest r) :by "person" :at at})))))

(defn qa! [ws]
  (build! ws)
  (let [at (tick!) parts (count (get-in @st [:ws ws :done-when]))]
    (doseq [i (range 1 (inc parts)) :let [c (dw ws i)]]
      (add! {:id (rid! "ev") :subject c :aspect :form :verdict :holds :by "qa" :at at :trace (trace-now [c])})
      (add! {:id (rid! "ev") :subject c :aspect :truth :verdict :holds :by "qa" :at at :trace (trace-now [c (goal ws)])}))))

;; ── a run ────────────────────────────────────────────────────────────────────

(defn start! [scenario dir home]
  (reset! st {:scenario scenario :root dir :home home :clock 0 :n 0 :records [] :design {} :ws {}})
  (spit! (root "src" "sim" "placeholder.clj") "(ns sim.placeholder)\n"))

(defn step!
  "Rebuild as `ws` sees it, compare the gates with `expect` (gate → value or predicate)."
  [ws label expect]
  (build! ws)
  (let [g (gates)
        misses (into {} (for [[k v] expect :let [a (get g k)] :when (not (if (fn? v) (v a) (= v a)))]
                          [k {:expected (if (fn? v) :pred v) :actual a}]))
        row {:ws ws :step label :asked (:last-asked @st) :gates g :ok (empty? misses) :misses misses}]
    (swap! st update :rows (fnil conj []) row)
    (swap! st dissoc :last-asked)
    row))

(defn report! [out]
  (let [rows (:rows @st)]
    (spit out (with-out-str (pp/pprint (select-keys @st [:scenario :home :cost :rows :records :design :build-ms]))))
    (println (str "== " (:scenario @st) " [" (name (:home @st)) "]: " (count (filter :ok rows)) "/" (count rows)
                  " steps as expected · asks " (:cost @st)
                  " · build ms median " (let [b (sort (:build-ms @st))] (long (nth b (quot (count b) 2))))))
    (doseq [{:keys [ws step ok misses gates asked]} rows]
      (println (str (if ok "  ok   " "  MISS ") "[" ws "] " step))
      (println (str "         asked " asked " · next: judge " (:judge gates) " person " (:person gates)
                    " designer " (:designer gates) " · cleared " (:cleared? gates)
                    (when (seq (:obligations gates)) (str " · obligations " (vals (:obligations gates))))
                    " · intent " (vals (:intent gates))))
      (when (some seq (vals (:flags gates))) (println (str "         flags " (into {} (filter (comp seq val) (:flags gates))))))
      (doseq [[k m] misses] (println (str "         ✗ " k " expected " (:expected m) " got " (:actual m)))))))
