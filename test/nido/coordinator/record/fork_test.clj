(ns nido.coordinator.record.fork-test
  "A fork writes a child and nothing else: the parent reads exactly as it did, and the child starts
   from a baseline derived from the parent's, never surveyed."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.fork :as fork]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report.model :as model]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private a-baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "order totalling" :bounded-by "money on an order" :shape "one summing path"
   :model {:elements [{:id "agg" :sort :module :hides "the summing order" :interface "an order's total"}
                      {:id "total" :sort :operation}]
           :claims [{:id "c1" :about ["agg"] :statement "the aggregate is the only summing path"
                     :falsified-by "a second path that sums lines" :evidence {:by :round}}
                    {:id "c2" :about ["total"] :statement "a total is rounded once"
                     :falsified-by "a total rounded twice" :evidence {:by :round}}]}
   :health [{:id "h-fixed" :axis :design :observation "totals are stored twice" :evidence ["src/a.clj:1"]}
            {:id "h-kept" :axis :implementation :observation "a slow query" :evidence ["src/a.clj:9"]}]
   :read ["src/a.clj"]
   :surveyed-at "abc1234def"})

(defn- a-design [baseline-seq]
  {:format :design :strata [] :summary "s" :shape "sh" :effort :S
   :standing {:relation :conforms}
   :baseline {:seq baseline-seq :relation :within}
   :intent {:seq 1}
   :model {:elements [{:id "agg" :sort :module}
                      {:id "writer" :sort :module :hides "where a total is stored" :interface "store a total"}]
           :claims [{:id "c1" :about ["agg"] :statement "the aggregate sums each line once"
                     :falsified-by "a line summed twice" :evidence {:by :round}}
                    {:id "c3" :about ["writer"] :statement "a total is stored once"
                     :falsified-by "two stored totals" :evidence {:by :round}}]
           :removed {:claims ["c2"]}}
   :routes [{:health-id "h-fixed" :to :fix-here}
            {:health-id "h-kept" :to :constrains :why "nothing here reads the query"}]})

(defn- clear!
  "A proceeding decision round on the design at `d` of workstream `id`, and the clearance it
   earns, written at the position it compares. Returns the clearance's seq."
  [id d]
  (ws/append-decision! :brian id
                    (pr-str {:format :design-decision :recommend :proceed :design-seq d
                             :reason "r" :asks "worth it?"
                             :checks [{:check :relation-honest :status :held :note "n"}]}))
  (let [at (count (:entries (ws/read-ws :brian id)))]
    (ws/append-entry-at! :brian id at {:kind :design-cleared}
                         (pr-str {:format :design-cleared :design {:seq d}}))
    (inc at)))

(defn- parent
  "A parent whose design stands: intent 1, baseline 2 found sufficient at 3, design 4, a proceeding
   decision at 5 and the clearance at 6. Returns its id; `clear?` false leaves the design uncleared."
  ([] (parent true))
  ([clear?]
   (let [id  (:id (ws/create! :brian {:external-refs []}))
         add #(if (= :design-decision %1) (ws/append-decision! :brian id (pr-str %2)) (ws/append-entry! :brian id {:kind %1} (pr-str %2)))]
     (add :intent {:format :intent :goal "one summing path" :done-when ["totals agree"]})
     (add :baseline a-baseline)
     (add :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "holds"})
     (add :design (a-design 2))
     (when clear? (clear! id 4))
     id)))

(defn- parent-on-disk
  "Everything a reader of `id` could see: the record, and every entry's content by seq."
  [id]
  (let [w (ws/read-ws :brian id)]
    {:record  w
     :entries (into (sorted-map) (map (fn [e] [(:seq e) (ws/entry-text w (:seq e))]))
                    (:entries w))}))

(def ^:private goal {:goal "store totals once" :done-when ["one stored total per order"]})

(deftest a-fork-writes-its-child-and-leaves-the-parent-as-it-was
  (with-tmp
    (fn [_]
      (let [p      (parent)
            before (parent-on-disk p)
            child  (fork/fork! :brian p goal)
            ids    (:id child)]
        (testing "the parent's ledger and record are identical before and after"
          (is (= before (parent-on-disk p))))
        (testing "the child is another workstream, holding its goal, its lineage and a derived baseline"
          (is (not= p ids))
          (is (= [:intent :fork :baseline] (mapv :kind (:entries child))))
          (is (= {:parent p :baseline-seq 2 :design-seq 4} (fork/lineage child))))
        (let [derived (ws/latest-entry :brian ids :baseline)
              {pb :baseline pd :design} (fork/parent-records :brian (fork/lineage child))]
          (testing "its model is the parent design laid over the parent baseline"
            (is (= (model/overlay (:model pb) (:model pd)) (:model derived)))
            (is (= (model/strata-of (:model derived)) (:strata derived))
                "and it names the strata that model lists, as a baseline written now does")
            (is (= ["c1" "c3"] (mapv :id (get-in derived [:model :claims])))))
          (testing "it cites the :fork entry and its own goal, never the parent's"
            (is (= {:seq 2} (:fork derived)))
            (is (= {:seq 1} (:intent derived))))
          (testing "what the parent design committed to fixing is not the child's to inherit"
            (is (= ["h-kept"] (mapv :id (:health derived)))))
          (testing "it names no surveyed revision: no commit holds a design laid over a survey"
            (is (= "abc1234def" (:surveyed-at pb)))
            (is (not (contains? derived :surveyed-at)))))))))

(deftest a-design-that-does-not-stand-is-not-forked
  (with-tmp
    (fn [_]
      (let [p        (parent false)
            existing (count (ws/list-ids :brian))
            e        (try (fork/fork! :brian p goal) nil
                          (catch clojure.lang.ExceptionInfo e e))]
        (is (= :fork (:refused (ex-data e))))
        (is (str/includes? (ex-message e) "does not stand"))
        (is (= existing (count (ws/list-ids :brian))) "and a refused fork leaves no workstream behind")))))

(deftest a-design-from-before-the-shared-model-is-refused-by-entry
  (with-tmp
    (fn [_]
      (let [p (parent)]
        (with-redefs [standing/governing-design (fn [_ _] {:seq 9 :format :design :baseline {:seq 2}
                                                       :invariants ["a total is rounded once"]})
                      standing/of-design (fn [& _] {:buildable? true :cleared? true})]
          (let [e (try (fork/fork! :brian p goal) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :fork (:refused (ex-data e))))
            (is (str/includes? (ex-message e) "entry 9"))
            (is (str/includes? (ex-message e) "before the shared model"))))))))

(deftest a-record-from-before-role-membership-is-refused-by-entry
  (with-tmp
    (fn [_]
      (let [p        (parent)
            unplayed {:id "payer" :sort :role}
            refusal  (fn [] (try (fork/fork! :brian p goal) nil
                                 (catch clojure.lang.ExceptionInfo e e)))]
        (testing "a baseline role with no players, even where the design supplies them"
          (with-redefs [ws/entry-at-seq    (fn [_ _ _] (update-in a-baseline [:model :elements] conj unplayed))
                        standing/governing-design (fn [_ _] (-> (a-design 2)
                                                           (assoc :seq 4)
                                                           (update-in [:model :elements] conj
                                                                      (assoc unplayed :plays ["agg"]))))
                        standing/of-design (fn [& _] {:buildable? true :cleared? true})]
            (let [e (refusal)]
              (is (= :fork (:refused (ex-data e))))
              (is (= 2 (:seq (ex-data e))))
              (is (str/includes? (ex-message e) "baseline at entry 2"))
              (is (str/includes? (ex-message e) "before a role named its players")))))
        (testing "a design role with no players"
          (with-redefs [standing/governing-design (fn [_ _] (-> (a-design 2)
                                                           (assoc :seq 9)
                                                           (update-in [:model :elements] conj unplayed)))
                        standing/of-design (fn [& _] {:buildable? true :cleared? true})]
            (let [e (refusal)]
              (is (= :fork (:refused (ex-data e))))
              (is (str/includes? (ex-message e) "design at entry 9"))
              (is (str/includes? (ex-message e) "before a role named its players")))))))))

(deftest a-design-adding-a-module-it-does-not-describe-is-refused-by-entry
  ;; A design may name a module bare only where its baseline describes it. Watched on nido's own
  ;; ledger: a design naming five new modules bare left every fork of it refused anonymously.
  (with-tmp
    (fn [_]
      (let [p (parent)]
        (with-redefs [standing/governing-design (fn [_ _] (-> (a-design 2)
                                                         (assoc :seq 9)
                                                         (update-in [:model :elements] conj
                                                                    {:id "ledger" :sort :module})))
                      standing/of-design (fn [& _] {:buildable? true :cleared? true})]
          (let [e (try (fork/fork! :brian p goal) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :fork (:refused (ex-data e))))
            (is (= ["ledger"] (:modules (ex-data e))))
            (is (str/includes? (ex-message e) "entry 9"))
            (is (str/includes? (ex-message e) "adds ledger without saying what each hides"))))))))

(deftest a-design-adding-a-stratum-it-does-not-describe-is-refused-by-entry
  (with-tmp
    (fn [_]
      (let [p (parent)]
        (with-redefs [standing/governing-design (fn [_ _] (-> (a-design 2)
                                                         (assoc :seq 9)
                                                         (update-in [:model :elements] conj
                                                                    {:id "ledger" :sort :stratum})))
                      standing/of-design (fn [& _] {:buildable? true :cleared? true})]
          (let [e (try (fork/fork! :brian p goal) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :fork (:refused (ex-data e))))
            (is (= ["ledger"] (:strata (ex-data e))))
            (is (str/includes? (ex-message e) "provides"))))))))

(defn- breaking [breaks]
  (-> (a-design 2)
      (assoc :seq 9)
      (assoc :baseline {:seq 2 :relation :revisit :breaks breaks :note "rounding leaves the total"})))

(deftest a-claim-the-design-declares-broken-leaves-the-child-baseline
  ;; Watched on brian: a :revisit design listed claims under :breaks that its model neither
  ;; restated nor removed, and the child's derived baseline asserted every one — falsified on them
  ;; by its first review.
  (with-tmp
    (fn [_]
      (let [p       (parent)
            amend!  (fn [design]
                      (ws/append-entry! :brian p {:kind :design}
                                        (pr-str (-> design (dissoc :seq)
                                                    (assoc :supersedes {:seq 4 :why "it breaks c1"})))))
            derived (fn [] (with-redefs [standing/of-design (fn [& _] {:buildable? true :cleared? true})]
                             (let [child (fork/fork! :brian p goal)]
                               (mapv :id (get-in (ws/latest-entry :brian (:id child) :baseline)
                                                 [:model :claims])))))]
        (amend! (breaking ["c1 — summing moves" "c2"]))
        (is (= ["c1" "c3"] (derived))
            "c2 is removed either way; c1, which the design states, stands as the design states it")
        (amend! (-> (breaking ["c1"]) (update-in [:model :claims] (comp vec rest))))
        (is (= ["c3"] (derived)) "c1, declared broken and left unsaid, is not carried")))))

(deftest a-design-leaving-an-element-it-breaks-as-it-was-is-refused-before-the-child-exists
  ;; The ledger now refuses such a design; one written before it is still on disk, which is what
  ;; the redef stands for.
  (with-tmp
    (fn [_]
      (let [p      (parent)
            before (set (ws/list-ids :brian))]
        (with-redefs [standing/governing-design (fn [_ _] (breaking ["c2" "total — rounding moves" "agg"]))
                      standing/of-design (fn [& _] {:buildable? true :cleared? true})]
          (let [e (try (fork/fork! :brian p goal) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :fork (:refused (ex-data e))))
            (is (= ["total" "agg"] (:unrestated (ex-data e)))
                "total is unsaid and agg named by id alone; c2 is a claim, and is taken out")
            (is (str/includes? (ex-message e) "entry 9"))
            (is (= before (set (ws/list-ids :brian))) "refused before any child was minted")))))))

(deftest a-child-record-the-ledger-would-refuse-says-why
  (with-tmp
    (fn [_]
      (let [p (parent)]
        (with-redefs [ws/entry-at-seq    (fn [_ _ _] (dissoc a-baseline :read))
                      standing/of-design (fn [& _] {:buildable? true :cleared? true})]
          (let [e (try (fork/fork! :brian p goal) nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (= :fork (:refused (ex-data e))))
            (is (str/includes? (ex-message e) "would not be accepted"))
            (is (str/includes? (ex-message e) ":read")
                "the refusal names what the ledger would refuse, not only that it would")))))))

(deftest the-ledger-holds-a-fork-to-one-origin-on-another-workstream
  (with-tmp
    (fn [_]
      (let [p     (parent)
            child (:id (fork/fork! :brian p goal))
            fork  (fn [ws-id parent-ws b d]
                    (try (ws/append-entry! :brian ws-id {:kind :fork}
                                           (pr-str {:format :fork
                                                    :parent {:ws-id parent-ws :baseline {:seq b}
                                                             :design {:seq d}}}))
                         nil
                         (catch clojure.lang.ExceptionInfo e (ex-message e))))
            fresh (:id (ws/create! :brian {:external-refs []}))]
        (is (str/includes? (fork child p 2 4) "already a fork") "a unit has one origin")
        (is (str/includes? (fork fresh fresh 2 4) "is this one") "a fork's parent is another workstream")
        (is (str/includes? (fork fresh p 3 4) "expected a :baseline") "the cited baseline is one")
        (is (str/includes? (fork fresh "ws-nowhere" 2 4) "does not exist"))
        (with-redefs [model/predates #(when (= :design (:format %)) :role-players)]
          (let [refusal (fork fresh p 2 4)]
            (is (str/includes? refusal "design at entry 4"))
            (is (str/includes? refusal "before a role named its players")
                "a cited record no child's model can be derived from is refused by entry")))
        (is (nil? (fork fresh p 2 4)) "and a fork naming a real baseline and design is accepted")))))
