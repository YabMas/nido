(ns sim.harness
  "A workstream played end to end on the fabric, with the fabric DECIDING (the cutover): every step
   rebuilds the model — canvas, code, facts, ledger — reads liveness, and derives each gate's answer
   from it. A judge is a script; everything else is the fabric's."
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.set :as set]
            [clojure.string :as str]
            [fukan.canvas.ingestion.canvas-source :as canvas-source]
            [fukan.cozo.query :as cq]
            [fukan.fabric.liveness :as liveness]
            [fukan.infra.model]))

;; ── state ────────────────────────────────────────────────────────────────────

(defonce st (atom nil))

(defn- root [& ps] (str (apply io/file (:root @st) ps)))
(defn- tick! [] (java.util.Date. (* 60000 (:clock (swap! st update :clock inc)))))
(defn- rid! [prefix] (str prefix "-" (:n (swap! st update :n inc))))

(defn- spit! [path s] (io/make-parents path) (spit path s))

(defn- canvas-ns [] (symbol (str "canvas.sim." (:scenario @st))))
(defn cid "A canvas claim's identity." [nm] (str (canvas-ns) "/" nm))

;; ── building and reading ─────────────────────────────────────────────────────

(defn- reload-canvas! []
  (doseq [n (canvas-source/canvas-namespaces)]
    (when (find-ns n) (remove-ns n))
    (require n :reload)))

(defn- write-ledger! []
  (spit! (root "ledger.edn") (str/join "\n" (map pr-str (:records @st)))))

(defn- build! []
  (write-ledger!)
  (binding [canvas-source/*spec-dirs* ["canvas"]]
    (reload-canvas!))
  (let [db (liveness/build {:spec-dirs ["canvas"] :src (root "src") :ledger [(root "ledger.edn")]
                            :facts (into {} (for [[plane _] (:facts @st)] [plane [(root (str plane ".facts.edn"))]]))})]
    (swap! st assoc :db db :report (liveness/report db {:code? true}))
    db))

(defn digest [i]
  (ffirst (cq/q '[:find ?d :in $ ?i :where [?n :entity/id ?i] [?n :digest/self ?d]] (:db @st) i)))

(defn- code-ids
  "Every code node whose identity starts with `prefix`."
  [prefix]
  (sort (map first (cq/q '[:find ?i :in $ ?p :where [?n :entity/id ?i] [?n :val/plane "code"]
                           [(clojure.string/starts-with? ?i ?p)]]
                         (:db @st) prefix))))

(defn- footprint
  "What a judge of claim `c` is shown: the claim, the elements it reads, and the code of each."
  [c]
  (let [reads (get-in @st [:reads c])]
    (distinct (concat [c] reads (mapcat #(code-ids (str (get-in @st [:code-of %] "\u0000") "/")) reads)))))

(defn- trace-now [ids] (vec (for [i ids :let [d (digest i)] :when d] [i d])))

(defn- status [] (into {} (map (juxt :node identity)) (:nodes (:report @st))))


;; ── the gates, as the fabric answers them ────────────────────────────────────
;;
;; The cutover PROTOCOL — who is asked what, read off liveness alone:
;;   judge     a guarantee wanted, not moot, due as a ROOT CAUSE (not waiting on a premise, not
;;             compound) — for truth; any claim unformed — for form; a declared justification with
;;             no current evidence — for truth; every open finding against a claim it is asked.
;;   person    an assumption due for want of acceptance; an open finding against an assumption.
;;   designer  a compound claim (split it); a computed claim no rule answers.
;; The NAIVE answer (due or unformed → the judge) is kept beside it, to show what the routing saves.

(declare short)

(defn- nm-of [c] (last (str/split (str c) #"/")))

(defn- just-stale?
  "A declared justification with no evidence whose trace is current."
  [j]
  (let [evs (filter #(and (= (:subject %) j) (= :truth (:aspect %))) (:records @st))]
    (not-any? (fn [{:keys [trace]}] (every? (fn [[i d]] (= d (digest i))) trace)) evs)))

(defn- gates* []
  (let [s        (status)
        design   (map cid (:design @st))
        assum    (map cid (:assumptions @st))
        computed (set (map cid (:computed @st)))
        justified (set (map (comp cid :target) (vals (:justifications @st))))
        unformed (set (map :claim (get-in @st [:report :flags :unformed])))
        st-of    #(get-in s [% :status])
        because  (fn [c] (set (map :because (get-in s [c :why]))))
        root?    #(get-in s [% :root-cause])
        rebuts   (fn [c] (get-in s [c :why] []))
        open-on  (fn [c] (mapcat :by (filter #(= :rebutted (:because %)) (rebuts c))))
        live-set (remove #(= :moot (st-of %)) (concat design assum))
        judge-truth (vec (sort (for [c design
                                     :when (and (= :due (st-of c)) (root? c) (not (computed c))
                                                (not ((because c) :compound))
                                                (not (and (justified c) (empty? (open-on c)) (not ((because c) :failed)))))]
                                 c)))
        judge-form  (vec (sort (filter unformed live-set)))
        judge-just  (vec (sort (for [[jn {:keys [target]}] (:justifications @st)
                                     :let [j (cid jn)]
                                     :when (and (not= :moot (st-of (cid target))) (just-stale? j))]
                                 j)))
        person      (vec (sort (for [c assum :when (and (= :due (st-of c)) (or ((because c) :unaccepted) ((because c) :rebutted)))] c)))
        designer    (vec (sort (for [c live-set :when (or ((because c) :compound) ((because c) :unanswered)
                                                      (and (computed c) (= :due (st-of c))))] c)))]
    {:naive    (vec (sort (filter #(or (= :due (st-of %)) (unformed %)) (concat design assum))))
     :judge    (vec (sort (distinct (concat judge-truth judge-form judge-just))))
     :judge-truth judge-truth :judge-form judge-form :judge-just judge-just
     :findings (vec (sort (mapcat open-on judge-truth)))
     :person   person
     :designer designer
     :settled  (vec (sort (filter #(and (= :live (st-of %)) (not (unformed %))) design)))
     :cleared? (and (every? #(#{:live :moot} (st-of %)) design) (not-any? #((because %) :rebutted) assum))
     :moot     (vec (sort (filter #(= :moot (st-of %)) (concat design assum))))
     :stale-trail (vec (for [{:keys [name trace]} (:trail @st)
                             :when (some (fn [[i d]] (not= d (digest i))) trace)]
                         name))
     :intent   (into (sorted-map) (for [c (:intent-claims @st)] [c (st-of c)]))
     :why      (into (sorted-map) (for [c (concat design assum) :when (not= :live (st-of c))]
                                    [(nm-of c) [(st-of c) (vec (because c)) (when (root? c) :root) (when (unformed c) :unformed)]]))}))

(defn gates
  "The gates with claims by name."
  []
  (reduce #(update %1 %2 short) (gates*) [:naive :judge :judge-truth :judge-form :judge-just :person :designer :settled :moot]))

;; ── events ───────────────────────────────────────────────────────────────────

(defn canvas!
  "Declare the design: `body` is the canvas file's forms after the ns; `design` and `assumptions`
   the claim names the workstream's design states; `computed` those a rule answers; `justifications`
   name → {:target :premises}; `reads` each claim's elements; `code-of` the code namespace each
   element is built in."
  [{:keys [body design assumptions computed justifications reads code-of]}]
  (spit! (root "canvas" "sim" (str (str/replace (:scenario @st) "-" "_") ".clj"))
         (str "(ns " (canvas-ns) "\n  (:require [fukan.common.vocab.grouping :refer [Grouping]]\n"
              "            [fukan.fabric.level :refer [Level]]\n"
              "            [fukan.fabric.claim :refer [Claim]]\n"
              "            [fukan.fabric.justification :refer [Justification]]\n"
              "            [fukan.canvas.core.structure :refer [defrelation]]))\n\n" body))
  (swap! st merge {:design design :assumptions (or assumptions []) :computed (or computed [])
                   :justifications (or justifications {})
                   :reads (into {} (for [[c rs] reads] [(cid c) (mapv cid rs)]))
                   :code-of (into {} (for [[e n] code-of] [(cid e) n]))}))

(defn code! [path src] (spit! (root "src" path) src))

(defn intent!
  "The workstream's intent as facts — a goal on the intent plane and a guarantee per Done-when part —
   and each design element named in `realizing` realizing it, on the workstream plane."
  [{:keys [goal done-when realizing]}]
  (let [g "intent:ws"
        dws (vec (map-indexed (fn [i t] {:sort :fukan.fabric.claim/Claim :id (str "intent:ws:done-when:" (inc i)) :doc t
                                         :slots {:owner g :reads [g] :kind "guarantee" :source "judged"}})
                              done-when))]
    (spit! (root "intent.facts.edn")
           (pr-str (into [{:sort :fukan.common.vocab.grouping/Grouping :id g :doc goal}] dws)))
    (spit! (root "workstream.facts.edn")
           (pr-str (vec (for [e realizing] {:sort :fukan.fabric.realizes/Realizes :id (str "realizes:" e)
                                            :slots {:lower (cid e) :upper g}}))))
    (swap! st assoc :facts {"intent" true "workstream" true} :intent-claims (mapv :id dws))))

(defn- add! [r] (swap! st update :records conj r) r)

(defn- count! [k n] (swap! st update-in [:cost k] (fnil + 0) n))

(defn round!
  "A judge round. `:policy :naive` asks the judge everything due or unformed (truth and form);
   `:protocol` (the default) asks it what the cutover routes to it. `verdicts` scripts a truth
   answer by claim name (default :holds); a :fails writes a finding. Each open finding against a
   claim asked is answered: a claim that now holds clears it (failing evidence on the finding)."
  [& {:keys [verdicts compound policy] :or {verdicts {} compound #{} policy (keyword (or (System/getenv "SIM_POLICY") "protocol"))}}]
  (build!)
  (let [g (gates*)
        [truth form just] (if (= policy :naive) [(:naive g) (:naive g) []] [(:judge-truth g) (:judge-form g) (:judge-just g)])
        at (tick!)]
    (count! :judge-truth (count truth)) (count! :judge-form (count form)) (count! :judge-just (count just))
    (count! :findings (count (:findings g)))
    (doseq [c form]
      (add! {:id (rid! "ev") :subject c :aspect :form :verdict (if (compound (nm-of c)) :fails :holds) :by "judge" :at at :trace (trace-now [c])}))
    (doseq [c truth :let [v (get verdicts (nm-of c) :holds)]]
      (add! {:id (rid! "ev") :subject c :aspect :truth :verdict v :by "judge" :at at :trace (trace-now (footprint c))})
      (if (= :fails v)
        (let [rb (add! {:id (rid! "rb") :aim c :against :truth :by "judge" :at at :text (str (nm-of c) " does not hold")})]
          (swap! st update :open-rebuttals assoc (nm-of c) (:id rb)))
        (when (not= policy :naive)
          (doseq [r (get (into {} (for [[k v] (status)] [k (mapcat :by (filter #(= :rebutted (:because %)) (:why v)))])) c)]
            (add! {:id (rid! "ev") :subject r :aspect :truth :verdict :fails :by "judge" :at at :trace (trace-now [r])})))))
    (doseq [j just :let [{:keys [target premises]} (get-in @st [:justifications (nm-of j)])]]
      (add! {:id (rid! "ev") :subject j :aspect :truth :verdict (get verdicts (nm-of j) :holds) :by "judge" :at at
             :trace (trace-now (into [j (cid target)] (map cid premises)))}))
    (swap! st assoc :last-asked (short (distinct (concat truth form just))))))

(defn person!
  "The person answers what the protocol routes to them: accepts each assumption in `accept`."
  [& {:keys [accept] :or {accept #{}}}]
  (build!)
  (let [g (gates*) at (tick!)]
    (count! :person (count (:person g)))
    (doseq [c (:person g) :when (accept (nm-of c))]
      (add! {:id (rid! "ac") :of c :read (digest c) :by "person" :at at})
      ;; accepting an assumption with a standing finding accepts the finding as residual risk
      (doseq [r (mapcat :by (filter #(= :rebutted (:because %)) (get-in (status) [c :why])))]
        (add! {:id (rid! "ac") :of r :read (digest r) :by "person" :at at})))))

(defn rebut!
  "A finding against an assumption or a claim outside a round."
  [nm & {:keys [by] :or {by "judge"}}]
  (let [rb (add! {:id (rid! "rb") :aim (cid nm) :against :truth :by by :at (tick!) :text (str nm " is false")})]
    (swap! st update :open-rebuttals assoc nm (:id rb))))

(defn overturn!
  "A later judgement that the finding against `nm` does not stand: failing evidence on its rebuttal."
  [nm]
  (build!)
  (let [rb (get-in @st [:open-rebuttals nm])]
    (add! {:id (rid! "ev") :subject rb :aspect :truth :verdict :fails :by "judge" :at (tick!) :trace (trace-now [rb])})))

(defn accept!
  "A person accepts node `i` (a claim or a rebuttal) as it reads now."
  [i]
  (build!)
  (add! {:id (rid! "ac") :of i :read (digest i) :by "person" :at (tick!)}))

(defn layer!
  "A trail record: a layer built toward claims `cs`, traced at what its builder read."
  [nm cs]
  (build!)
  (swap! st update :trail conj {:name nm :trace (trace-now (distinct (mapcat (comp footprint cid) cs)))}))

(defn qa!
  "The landing's QA walks the Done-when: evidence on each intent claim, traced at the goal."
  [& {:keys [verdicts] :or {verdicts {}}}]
  (build!)
  (let [at (tick!)]
    (doseq [[i c] (map-indexed vector (:intent-claims @st))]
      (add! {:id (rid! "ev") :subject c :aspect :form :verdict :holds :by "qa" :at at :trace (trace-now [c])})
      (add! {:id (rid! "ev") :subject c :aspect :truth :verdict (get verdicts (inc i) :holds) :by "qa" :at at
             :trace (trace-now [c "intent:ws"])}))))

;; ── a scenario ───────────────────────────────────────────────────────────────

(defn start! [scenario dir]
  (reset! st {:scenario scenario :root dir :clock 0 :n 0 :records [] :trail [] :open-rebuttals {}})
  (spit! (root "src" "sim" "placeholder.clj") "(ns sim.placeholder)\n"))

(defn step!
  "Record a step: rebuild, read the gates, compare with `expect` (a map of gate → value; a fn is a
   predicate). Returns the step's row."
  [label expect]
  (build!)
  (let [g (gates)
        misses (into {} (for [[k v] expect
                              :let [actual (get g k)]
                              :when (not (if (fn? v) (v actual) (= v actual)))]
                          [k {:expected (if (fn? v) :pred v) :actual actual}]))
        row {:step label :asked-last-round (:last-asked @st) :gates (dissoc g :why) :why (:why g)
             :ok (empty? misses) :misses misses}]
    (swap! st update :rows (fnil conj []) row)
    (swap! st dissoc :last-asked)
    row))

(defn short [ids] (mapv #(last (str/split (str %) #"/")) ids))

(defn report! [out]
  (let [rows (:rows @st)]
    (spit out (with-out-str (pp/pprint {:scenario (:scenario @st) :cost (:cost @st) :rows rows :records (:records @st)})))
    (println (str "== " (:scenario @st) ": " (count (filter :ok rows)) "/" (count rows) " steps as expected · judge asks " (:cost @st)))
    (doseq [{:keys [step ok misses gates why asked-last-round]} rows]
      (println (str (if ok "  ok   " "  MISS ") step))
      (println (str "         asked " asked-last-round " · next: judge " (:judge gates) " person " (:person gates)
                    " designer " (:designer gates) " (naive " (:naive gates) ")"
                    " · cleared " (:cleared? gates) (when (seq (:stale-trail gates)) (str " · stale-trail " (:stale-trail gates)))
                    " · intent " (vals (:intent gates))))
      (when (seq why) (println (str "         not live: " why)))
      (doseq [[k m] misses] (println (str "         ✗ " k " expected " (:expected m) " got " (:actual m)))))))
