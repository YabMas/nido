(ns nido.coordinator.reading.standing-test
  "Each standing reading, asked over a ledger built here from the core's index rows and each entry's
   own text, answers what the work plane's reader of the same name answers for that workstream."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.standing :as reading]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.history :as history]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.platform.core :as core]
   [nido.test.old-records :as old-records]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (f))
         (finally (fs/delete-tree tmp)))))

(def ^:private every-kind (into #{:design} (mapcat val) reading/weighs))

(defn- handed
  "The ledger of `id`, its rows cut to `rows`: every kind any reading weighs, each entry parsed from
   its text and left out when it does not read."
  ([id] (handed id (some-> (ws/read-ws :brian id) :entries vec)))
  ([id rows]
   (let [w (ws/read-ws :brian id)
         read-row (fn [{:keys [kind seq at]}]
                    (try (some-> (entry/text w seq) edn/read-string
                                 (->> (report/parse-event kind)) (assoc :seq seq :at at))
                         (catch Throwable _ nil)))
         by-kind (group-by :kind (:entries w))]
     (ledger/handed :brian id rows
                    (into {} (map (fn [k] [k (into [] (keep read-row) (by-kind k))])) every-kind)))))

(defmacro ^:private said
  "What `body` answers, or the message and data it throws."
  [& body]
  `(try [:answers (do ~@body)]
        (catch clojure.lang.ExceptionInfo e# [:throws (ex-message e#) (ex-data e#)])))

(defn- agree!
  "Every reading over the ledger of `id` equals its wrapper's answer. Returns the names compared
   with something other than nil or an empty answer."
  [id]
  (let [w      (ws/read-ws :brian id)
        l      (handed id)
        seen   (atom #{})
        same!  (fn [nm wrapper pure]
                 (is (= wrapper pure) (str nm " over " (mapv :kind (:entries w))))
                 (when-not (contains? #{[:answers nil] [:answers #{}] [:answers 0] [:answers false]} pure)
                   (swap! seen conj nm)))]
    (doseq [d (ledger/of-kind l :design)]
      (same! :of-design (said (standing/of-design :brian id d)) (said (reading/of-design l d)))
      (same! :proceeding-decision (said (standing/proceeding-decision :brian id (:seq d)))
             (said (reading/proceeding-decision l (:seq d)))))
    (doseq [b (ledger/of-kind l :baseline)]
      (same! :of-baseline (said (standing/of-baseline :brian id b)) (said (reading/of-baseline l b)))
      (same! :survey-predates-merge
             (said (standing/survey-predates-merge :brian id w (ledger/of-kind l :baseline) b))
             (said (reading/survey-predates-merge l b))))
    (doseq [i (ledger/of-kind l :intent)]
      (same! :of-intent (said (standing/of-intent :brian id i)) (said (reading/of-intent l i))))
    (doseq [s [:in-progress :shipping]]
      (same! :ever-chose? (said (standing/ever-chose? :brian id s)) (said (reading/ever-chose? l s))))
    (same! :open-findings (said (standing/open-findings :brian id)) (said (reading/open-findings l)))
    (same! :newest-findings (said (standing/newest-findings :brian id w)) (said (reading/newest-findings l)))
    (same! :newest-choice (said (ws/newest-choice w)) (said (reading/newest-choice l)))
    (same! :chosen-stage (said (standing/chosen-stage :brian id w)) (said (reading/chosen-stage l)))
    (same! :restored-at (said (standing/restored-at :brian id w)) (said (reading/restored-at l)))
    (same! :verdict (said (standing/verdict :brian id w)) (said (reading/verdict l)))
    (same! :person-started-at (said (standing/person-started-at w)) (said (reading/person-started-at l)))
    (same! :newest-build (said (standing/newest-build w)) (said (reading/newest-build l)))
    @seen))

(def ^:private a-baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "order totalling" :bounded-by "money on an order" :shape "one summing path"
   :model {:elements [{:id "agg" :sort :module :hides "the summing order" :interface "an order's total"}]
           :claims [{:id "c1" :about ["agg"] :statement "the aggregate is the only summing path"
                     :falsified-by "a second path that sums lines"
                     :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
   :read ["src/a.clj"]})

(def ^:private a-design
  {:format :design :strata [] :summary "s" :shape "sh"
   :model {:elements [{:id "agg" :sort :module}]
           :claims [{:id "one-summing-path" :about ["agg"] :statement "one summing path"
                     :falsified-by "a second path that sums lines" :evidence {:by :round}}]}
   :standing {:relation :conforms} :baseline {:seq 2 :relation :within} :intent {:seq 1} :effort :S})

(defn- written!
  "Plant the entries of `history` ([kind record] pairs) one at a time, comparing every reading after
   each. Returns [id the names some step answered with something]."
  [history]
  (let [id (:id (ws/create! :brian {:external-refs []}))]
    [id (reduce (fn [seen [kind record]]
                  (history/append-past-the-refusal! :brian id kind record)
                  (into seen (agree! id)))
                #{} history)]))

(def ^:private an-arc
  "A workstream's life from its goal to a settled findings round and a second goal, seqs 1 up."
  [[:intent {:format :intent :goal "g" :done-when ["d"]}]
   [:baseline a-baseline]
   [:baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "ok"}]
   [:design a-design]
   [:design-decision {:format :design-decision :recommend :proceed :design-seq 4 :reason "r"
                      :checks [{:check :relation-honest :status :held :note "n"}] :asks "worth it?"}]
   [:design-cleared {:format :design-cleared :design {:seq 4}}]
   [:design-approved {:format :design-approved :design {:seq 4} :at-seq 6}]
   [:stage-set {:format :stage-set :stage :in-progress :by :person}]
   [:layer-completed {:format :layer-completed :design {:seq 4} :layer 1 :of 1}]
   [:qa-plan {:format :qa-plan :design {:seq 4} :surface :none :reason "a background job only"}]
   [:design-verdict {:format :design-verdict :verdict :invalidated :round 1 :design-seq 4
                     :reason "a second path sums lines"
                     :invariants-broken [{:invariant "one summing path" :finding "it does not"}]
                     :needs "redesign"}]
   [:merged {:format :merged :commit "abc" :url "u" :title "t"}]
   [:closed {:format :closed :outcome :dismissed :by :person}]
   [:reopened {:format :reopened :stage :in-progress :by :person}]
   [:findings {:format :findings :round 1 :items [{:id "f1" :summary "a" :severity :tweak}
                                                  {:id "f2" :summary "b" :severity :tweak}]}]
   [:findings-resolved {:format :findings-resolved :round 1 :items ["f1"] :by "PR #1"}]
   [:baseline (assoc a-baseline :supersedes {:seq 2 :why "restated"})]
   [:intent {:format :intent :goal "g2" :done-when ["d"] :supersedes {:seq 1 :why "moved"}}]
   [:retraction {:format :retraction :retracts {:seq 2} :because "untrue" :evidence ["src/a.clj:1"]}]
   [:triage-accepted {:format :triage-accepted :report-seq 1}]
   [:generation {:format :generation :recut {:seq 1} :words "w" :ids ["agg"] :base-rev "abc"}]])

(deftest every-reading-answers-as-its-wrapper-does-at-each-step-of-a-workstream
  (with-tmp
    (fn []
      (let [[id seen] (written! an-arc)]
        (is (= (count an-arc) (count (:entries (ws/read-ws :brian id)))))
        (is (= (conj (set (keys reading/weighs)) :newest-build) seen)
            "and each of them had something to say at some step, so none agreed only on nothing")))))

(deftest a-reading-over-an-entry-that-does-not-read-fails-as-its-wrapper-does
  (with-tmp
    (fn []
      (doseq [kind [:retraction :design-verdict :baseline :intent :findings :findings-resolved
                    :design-decision :stage-set :closed :reopened]]
        (testing (name kind)
          (let [[id _] (written! (butlast an-arc))
                n      (some #(when (= kind (:kind %)) (:seq %)) (:entries (ws/read-ws :brian id)))]
            (history/rewrite! :brian id n (str "{:format " kind " :this-will-not"))
            (agree! id)))))))

(deftest a-workstream-that-is-not-there-reads-the-same-both-ways
  (with-tmp
    (fn []
      (let [l (handed "ws-none")
            d (assoc a-design :seq 4)]
        (is (= (said (standing/of-design :brian "ws-none" d)) (said (reading/of-design l d))))
        (is (= (said (standing/open-findings :brian "ws-none")) (said (reading/open-findings l))))
        (is (= (said (standing/ever-chose? :brian "ws-none" :in-progress))
               (said (reading/ever-chose? l :in-progress))))))))

(deftest a-kind-nobody-handed-over-is-refused-by-name
  (let [l (ledger/handed :brian "ws" [{:kind :intent :seq 1}] {})]
    (is (= {:reason :kind-not-handed :kind :intent}
           (select-keys (try (ledger/of-kind l :intent) (catch clojure.lang.ExceptionInfo e (ex-data e)))
                        [:reason :kind])))
    (is (thrown? clojure.lang.ExceptionInfo (reading/of-intent l {:seq 1})))))

;; ── the newest decision naming a design ──────────────────────────────────────

(defn- decisions
  "`n` rows drawn from `rng`, most of them decision rounds naming one of designs 1 to 3 — each
   {:row :entry}, :entry nil for one that does not read."
  [^java.util.Random rng n]
  (vec (for [i (range 1 (inc n))
             :let [kind (if (< (.nextDouble rng) 0.7) :design-decision :design)
                   entry (cond-> {:seq i :at (str "t" i)}
                           (= :design-decision kind)
                           (assoc :design-seq (inc (.nextInt rng 3))
                                  :recommend (if (.nextBoolean rng) :proceed :revise) :checks [] :findings []))]]
         {:row {:seq i :kind kind :at (str "t" i)} :entry (when (< (.nextDouble rng) 0.75) entry)})))

(deftest the-newest-decision-is-found-reading-no-older-one
  (let [met (atom #{})]
    (doseq [seed (range 400)
            :let [rng   (java.util.Random. seed)
                  es    (decisions rng (.nextInt rng 14))
                  entry (into {} (map (juxt (comp :seq :row) :entry)) es)
                  ;; the rows in any order: a ledger is read by seq
                  rows  (vec (shuffle (map :row es)))
                  ds    (filter #(= :design-decision (:kind (:row %))) es)]
            design [1 2 3 4]]
      (let [naming (filter #(= design (:design-seq (:entry %))) ds)
            ;; the reading as it was: every round read, the last that names the design judged
            newest (:entry (last naming))
            want   (when (some-> newest report/proceeds?) newest)
            asked  (atom [])
            l      (ledger/read-by :brian "ws-1" rows (fn [n] (swap! asked conj n) (entry n)))
            by-kind (ledger/handed :brian "ws-1" rows {:design-decision (into [] (keep :entry) ds)})
            needed (->> (map (comp :seq :row) ds) reverse
                        (take-while #(>= % (:seq newest 0))))]
        (is (= want (reading/proceeding-decision l design)) (str "seed " seed " design " design))
        (is (= needed @asked) (str "seed " seed " design " design ": what was read"))
        (is (= want (reading/proceeding-decision by-kind design)) (str "seed " seed " design " design ", by kind"))
        (swap! met into (cond-> #{(cond want :proceeds newest :sent-back :else :none-names-it)}
                          (next naming) (conj :several-name-it)
                          (some nil? (map entry needed)) (conj :a-newer-one-does-not-read)
                          (< (count needed) (count ds)) (conj :older-left-unread)))))
    (is (= #{:proceeds :sent-back :none-names-it :several-name-it :a-newer-one-does-not-read :older-left-unread} @met)
        "the ledgers reach every case")))
