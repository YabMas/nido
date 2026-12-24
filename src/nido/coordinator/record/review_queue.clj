(ns nido.coordinator.record.review-queue
  "The review-queue grooming records: the plan a `/review-queue` run proposes, the
   decision a person made on each of its items, and what the apply run did with
   each one.

   All three live in the PLAN run's artifacts dir, keyed by the plan's own item
   numbers. The plan run writes the plan; the dashboard writes the decisions; the
   apply run — a separate Run, fired once a person is done deciding — writes the
   results there too, so one directory is the whole history of one grooming.

   The item number is the identity. It is what a person approved, and the apply
   run is held to it: it carries out exactly the items whose decision reads
   `:approved`, and nothing it drafts afresh."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.io :as io]))

(def plan-trigger
  "The trigger whose runs draft a plan."
  :review-queue)

(def apply-trigger
  "The trigger whose runs carry out a plan's approved items."
  :review-queue-apply)

(defn- nightly-key-prefix [project] (str "review-queue-nightly-" (name project) "-"))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :string]}
  nightly-key
  "The queue key the nightly source fires `project`'s plan run for `day` under: that envelope's
   identity, which the run it starts records as its payload's :fired-by."
  [project day]
  (str (nightly-key-prefix project) day))

(defn ^{:malli/schema [:=> [:cat :project/id :map] :boolean]}
  nightly-run?
  "Whether the nightly source fired plan run `run` of `project`: the envelope the run records as
   having fired it is one of `nightly-key`'s. Read off nothing the fire's own payload says, so a
   grooming a person fired is never one, whatever they fired it with."
  [project run]
  (str/starts-with? (str (get-in run [:payload :fired-by])) (nightly-key-prefix project)))

(defn- artifact [run-id file]
  (str (fs/path (cstate/run-artifacts-dir run-id) file)))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  plan-path [run-id] (artifact run-id "review-queue-plan.edn"))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  decisions-path [run-id] (artifact run-id "review-queue-decisions.edn"))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  results-path [run-id] (artifact run-id "review-queue-results.edn"))

(defn- read-quietly
  "The EDN at `path`, or nil when it is absent or unreadable. A plan an agent is
   still writing, or wrote badly, must read as no plan rather than take the page
   down."
  [path]
  (try (io/read-edn path) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :RunId] [:maybe :map]]}
  read-plan
  "The plan run `run-id` drafted: `{:tickets [..] :items [..] :flags [..]}`, or nil
   while it has drafted none. See the /review-queue skill for its shape."
  [run-id]
  (let [p (read-quietly (plan-path run-id))]
    (when (and (map? p) (vector? (:items p))) p)))

(defn ^{:malli/schema [:=> [:cat :RunId] :map]}
  read-decisions
  "`{:decisions {n :approved|:skipped} :applying {:at iso :by :person|:nightly :fired-at iso}}`
   — :applying present once someone asked for the plan to be carried out, after which no
   decision may change; :by who decided, absent on a plan frozen before it was kept; :fired-at
   once its apply trigger was queued."
  [run-id]
  (let [d (read-quietly (decisions-path run-id))]
    (if (map? d) d {:decisions {}})))

(defn ^{:malli/schema [:=> [:cat :RunId] :map]}
  read-results
  "`{n {:outcome :applied|:skipped|:failed :note str}}`, written by the apply run
   item by item — so a partial map is an apply still in progress, or one that
   stopped."
  [run-id]
  (let [r (read-quietly (results-path run-id))]
    (if (map? r) r {})))

(defn ^{:malli/schema [:=> [:cat :RunId :int [:enum :approved :skipped]] :map]}
  decide!
  "Record `verdict` on plan item `n`. Returns `{:decision :recorded}`, or refuses
   without writing: `:no-item` when the plan has no such item, `:locked` once the
   plan is being applied — a decision changed after that would not be the one
   carried out."
  [run-id n verdict]
  (let [path (decisions-path run-id)]
    (io/with-file-lock
      (io/lock-path-for path)
      (fn []
        (let [d (read-decisions run-id)]
          (cond
            (not (some #(= n (:n %)) (:items (read-plan run-id)))) {:decision :no-item}
            (:applying d)                                         {:decision :locked}
            :else (do (io/write-edn! path (assoc-in d [:decisions n] verdict))
                      {:decision :recorded})))))))

(defn ^{:malli/schema [:=> [:cat :RunId] :string]}
  apply-key
  "The queue key a plan's apply is fired under. Whoever fires the apply — the page or the
   nightly source — fires it under this key, which is what queues it once per plan."
  [run-id]
  (str "review-queue-apply-" run-id))

(defn ^{:malli/schema [:=> [:cat :RunId] :map]}
  apply-payload
  "The apply trigger's payload for plan `run-id`. `:id` is unique per plan; `:plan-run` is what
   the apply run is told to carry out, and what apply-run-for finds it by."
  [run-id]
  {:id       (str "apply-" (subs run-id (max 0 (- (count run-id) 8))))
   :plan-run run-id})

(defn ^{:malli/schema [:=> [:cat :RunId [:=> [:cat] :any] [:? [:enum :person :nightly]]] :map]}
  apply!
  "Freeze plan `run-id`'s decisions and call `fire` to queue its apply, all under the plan's
   lock. `by` is who decided — :person (the default) or :nightly — and is kept under
   `:applying :by` with the freeze. A :nightly freeze first approves every item that holds no
   decision, under the same lock, so a decision a person made up to that moment stands; and it
   fires with nothing approved too: a nightly grooming always ends applied, so the log never shows
   one waiting on nobody. Returns `{:decision :begun :approved [n ..]}`, or refuses
   without firing:
   `:undecided` (with `:items`) while any item holds no decision, `:nothing-approved` (neither
   for a :nightly freeze), or
   `:already-applying` once a fire is recorded.

   The fire is recorded only after `fire` returns. A `fire` that throws leaves the plan frozen
   and unfired, and the next call fires it again with the same decisions — so a plan is never
   stranded. A stop between `fire` returning and the record being written leaves a plan that
   looks unfired; the next call fires again, and `fire` must answer that without queueing a
   second envelope — which is why the caller keys it by the plan."
  ([run-id fire] (apply! run-id fire :person))
  ([run-id fire by]
   (let [path (decisions-path run-id)]
     (io/with-file-lock
       (io/lock-path-for path)
       (fn []
         (let [items     (map :n (:items (read-plan run-id)))
               kept      (read-decisions run-id)
               d         (cond-> kept
                           (and (= :nightly by) (not (:applying kept)))
                           (update :decisions #(merge (zipmap items (repeat :approved)) %)))
               ds        (:decisions d)
               undecided (vec (remove #(contains? ds %) items))
               approved  (->> ds (filter (comp #{:approved} val)) (map key) sort vec)]
           (cond
             (get-in d [:applying :fired-at]) {:decision :already-applying}
             (seq undecided)                  {:decision :undecided :items undecided}
             (and (empty? approved) (not= :nightly by)) {:decision :nothing-approved}
             :else
             (let [frozen (if (:applying d) d (assoc d :applying {:at (clock/now-iso) :by by}))]
               (io/write-edn! path frozen)
               (fire)
               (io/write-edn! path (assoc-in frozen [:applying :fired-at] (clock/now-iso)))
               {:decision :begun :approved approved}))))))))

(defn- runs-of
  "The runs of `trigger` for `project` the core holds, newest first, each its identity
   (`nido.core.domain/summary`'s :run — :id :payload :fired-at …) with its :status and :detail.
   Throws when the core cannot be read, so a page says so rather than showing no grooming."
  [project trigger]
  (->> (records/runs project)
       (filter #(= (name trigger) (get-in % [:run :trigger])))
       (map (fn [sm] (assoc (:run sm) :status (:status sm) :detail (:detail sm))))
       (sort-by :fired-at #(compare %2 %1))
       vec))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :map]]}
  plan-runs
  "Every plan run for `project`, newest first."
  [project]
  (runs-of project plan-trigger))

(defn ^{:malli/schema [:=> [:cat :project/id] [:maybe :map]]}
  latest-plan-run
  "The newest plan run for `project`, or nil when it has never been groomed."
  [project]
  (first (plan-runs project)))

(defn ^{:malli/schema [:=> [:cat :project/id] [:map-of :RunId :map]]}
  apply-runs-by-plan
  "The newest apply run fired for each plan run of `project`, keyed by the plan run's id."
  [project]
  (reduce (fn [m r] (let [k (get-in r [:payload :plan-run])]
                      (cond-> m (and k (not (contains? m k))) (assoc k r))))
          {} (runs-of project apply-trigger)))

(defn ^{:malli/schema [:=> [:cat :project/id :RunId] [:maybe :map]]}
  apply-run-for
  "The newest apply run fired for plan run `plan-run-id`, or nil."
  [project plan-run-id]
  (->> (runs-of project apply-trigger)
       (filter #(= plan-run-id (get-in % [:payload :plan-run])))
       first))
