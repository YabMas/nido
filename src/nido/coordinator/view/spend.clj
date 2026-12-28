(ns nido.coordinator.view.spend
  "Where nido's work spent tokens and wall clock: the one read model over the core's
   AccountingRows, read through record-accounting, by the dashboard's Spend page and by
   `bb nido:spend:show` alike [accounting-is-the-read].

   HIDES how rows are grouped by workstream, Recipe stage, JobType, review role and owner, and what
   counts as repeated or wasted spend. Every figure is a row's or a sum of rows'; no owner, role or
   stage is joined from a conversation, a ledger or a unit name.

   `gather` is where untrusted shape becomes trusted: it reads the rows and answers a SpendInput.
   `model` is a pure function of that input, and `owner-of` of one row fact alone."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.accounting :as accounting]))

;; ── figures ──────────────────────────────────────────────────────────────────

(def ^:private token-kinds [:input :output :cache-read :cache-write])

(def ^:private any-model
  "The model an unavailable token figure names: it stands for every model, having none to be
   broken down by."
  "*")

(defn- add-tokens [a b] (merge-with #(merge-with + %1 %2) a b))

(defn- row-tokens
  "What row fact `f` spent, by model and kind, as record-accounting sums a row."
  [f]
  (:tokens (accounting/figures [f])))

(defn- spend-tokens
  "Tokens by model and kind (`{model {kind n}}`) as SpendTokens — `{[kind model] n}` — or, when
   `blocked` says why the rows could not be read, every kind unavailable saying so: an unread
   source is never a count of none."
  [blocked by-model]
  (if blocked
    (into {} (map (fn [k] [[k any-model] {:unavailable blocked}])) token-kinds)
    (into {} (for [[m ks] by-model, [k n] ks :when (some #{k} token-kinds)] [[k m] n]))))

(defn- sum-tokens [blocked fs] (spend-tokens blocked (reduce add-tokens {} (map row-tokens fs))))

(defn- ms [blocked fs k]
  (if blocked {:unavailable blocked} (reduce + 0 (map #(long (or (get-in % [:row k]) 0)) fs))))

(defn- wall-clock
  "What row facts `fs` spent in time: running, held, queued and, within the queue, starved."
  [blocked fs]
  {:running (ms blocked fs :running-ms) :held (ms blocked fs :held-ms)
   :queued (ms blocked fs :queue-ms) :starved (ms blocked fs :starved-ms)})

(defn- day-of [ms] (str (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) java.time.ZoneOffset/UTC))))

;; ── owner ────────────────────────────────────────────────────────────────────

(def ^:private review-roles #{:review-judge :review-amender :review-warden :review-fixer})

(def ^:private work-roles (conj review-roles :conductor :seat :person))

(defn- row-id
  "The Job a row is of, or the Session for a Session's row."
  [row]
  (or (:job row) (:session row) (:operator row)))

(defn- unit-of-work-id
  "The UnitOfWork a row's owner chain names, without the `work:<project>/` its stream key carries."
  [row]
  (some #(when (= :unit-of-work (:kind %)) (str/replace-first (:id %) #"^work:[^/]*/" ""))
        (:owners row)))

(defn ^{:malli/schema [:=> [:cat :RowFact] :SpendOwner]}
  owner-of
  "Whose row fact `fact` is, read off it alone: an operator day's row the clutch's operator; a
   Session's row the person's, of the workstream record-accounting reads off it; a Job a review
   loop opened the review role it names; a Job of a UnitOfWork no workstream owns, opened by a
   trigger's fire, that run's; a workstream's Dispose Job its conductor's and its :agent Job a
   seat's. Any other is :unattributed, saying why — a person's Session no workstream owns, a review
   loop's Job outside any workstream, a JobType that is none of a workstream's roles."
  [{:keys [row] :as fact}]
  (let [type (:type row)
        k    (accounting/workstream-of fact)
        [p w] (when k (str/split k #"/" 2))
        rv   (:review row)
        un   (fn [why] {:role :unattributed :why why})]
    (cond
      (= :operator type)
      (if-let [c (or (:operator row) (some #(when (= :operator (:kind %)) (:id %)) (:owners row)))]
        {:role :operator :clutch c}
        (un "an operator row that names no clutch"))

      (= :session type)
      (if k
        {:role :person :project p :ws w :session (str (:session row))}
        (un (str "Session " (:session row) " is no workstream's: its row names none")))

      rv
      (cond (not (review-roles (:role rv)))
            (un (str "a review loop's Job in role " (pr-str (:role rv)) ", which is none nido knows"))
            (nil? k)
            (un (str "review loop " (:loop rv) "'s Job " (:job row) " names no workstream"))
            :else
            {:role (:role rv) :project p :ws w :loop (str (:loop rv)) :job (str (:job row))})

      (nil? k)
      (let [uow (unit-of-work-id row)
            pr  (accounting/project-of fact)]
        (if (and uow pr (string? (:trigger row)))
          {:role :run :project pr :unit-of-work uow :trigger (:trigger row)}
          (un (str "a " (some-> type name) " Job no workstream, trigger run or operator owns"))))

      (= :dispose type) {:role :conductor :project p :ws w :job (str (:job row))}
      (= :agent type)   {:role :seat :project p :ws w :job (str (:job row))}
      :else (un (str "a " (some-> type name) " Job of " k " is none of a workstream's roles")))))

;; ── waste ────────────────────────────────────────────────────────────────────

(defn- waste-why
  "Why row fact `f` is repeated or wasted spend — the first reason that holds — or nil."
  [{:keys [row loop-status]}]
  (let [rv (:review row)]
    (cond
      (= :stand-in (:attempt rv))           :stand-in
      (= :relaunch (:attempt rv))           :relaunch
      (and rv (= :timed-out loop-status))   :timed-out-loop
      (and rv (> (long (or (:round rv) 1)) 1)) :later-round
      (#{:failed :aborted} (:outcome row))  :failed-job
      (= :cancelled (:outcome row))         :cancelled-job)))

;; ── the Jobs' sums and flow ──────────────────────────────────────────────────

(defn- pct
  "The `q`th quantile (nearest rank) of `xs`, or 0 for none."
  [q xs]
  (let [v (vec (sort xs))]
    (if (empty? v) 0 (nth v (dec (max 1 (long (Math/ceil (* q (count v))))))))))

(defn- flow-snapshot
  "The flow of the Jobs that ended in [from, to), dated by `to`: per JobType how many ended, at
   what rate a day, how many did not succeed, and its queue wait and running time at the median
   and the 95th percentile — the figures a look-back compares against."
  [facts from to]
  (let [days (max (/ (- to from) 86400000.0) (/ 1 1440.0))]
    {:from from :to to
     :types (vec (for [[t fs] (sort-by (comp str key) (group-by #(get-in % [:row :type])
                                                                (filter #(get-in % [:row :job]) facts)))
                       :let [rs (map :row fs)]]
                   {:type t :ended (count rs)
                    :per-day (/ (Math/round (* 100.0 (/ (count rs) days))) 100.0)
                    :not-succeeded (count (remove #(= :succeeded (:outcome %)) rs))
                    :queue-p50 (pct 0.5 (map :queue-ms rs)) :queue-p95 (pct 0.95 (map :queue-ms rs))
                    :running-p50 (pct 0.5 (map :running-ms rs)) :running-p95 (pct 0.95 (map :running-ms rs))}))}))

(defn- job-figures
  "What the rows of the window sum to per workstream, Recipe stage, JobType and nearest owner, with
   the window's flow snapshot."
  [facts from to]
  (let [by (fn [f] (into (sorted-map) (map (fn [[k fs]] [k (accounting/figures fs)]))
                         (dissoc (group-by f facts) nil)))]
    {:by-workstream (by accounting/workstream-of)
     :by-stage      (by #(or (get-in % [:row :stage]) :unstaged))
     :by-type       (by #(get-in % [:row :type]))
     :by-owner      (by accounting/owner-of)
     :flow          (flow-snapshot facts from to)}))

;; ── model ────────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :SpendInput] :SpendModel]}
  model
  "The SpendModel of `input`, a SpendInput as `gather` answers it. Every row is counted once, under
   its owner (`owner-of`): a workstream's conductor, seat, review and person rows in its figures,
   broken down by stage, role, Job and conversation; a trigger run's in a row of its own under its
   project; the operator's in the clutch-wide total; an unattributed row's in the unattributed
   total alone. A workstream's wall clock and waste are read from every row of it, an unattributed
   one's among them, since a test suite's running time is its workstream's whoever ran it; its
   waste names an unattributed row's Job and time with no tokens, which the unattributed total
   holds. A project's day holds its workstreams' and its runs' rows that ended that day (UTC). When
   the rows could not be read no workstream is listed, every figure is unavailable, saying why, and
   :jobs is absent. A Session's row whose transcripts did not all read is counted at what it carries
   and listed in :unreadable with why. Reads no source."
  [{:keys [window rows compare unreadable]}]
  (let [{:keys [from to]} window
        blocked (when (seq unreadable)
                  (str/join "; " (map #(str (:source %) ": " (:why %)) unreadable)))
        facts   (if blocked [] (vec rows))
        owned   (mapv #(assoc % ::owner (owner-of %) ::ws (accounting/workstream-of %)) facts)
        role    (comp :role ::owner)
        attributed? #(not= :unattributed (role %))
        toks    (fn [fs] (sum-tokens blocked fs))
        tok-by  (fn [f fs] (into {} (map (fn [[k xs]] [k (toks xs)])) (dissoc (group-by f fs) nil)))
        waste   (fn [fs] (vec (for [f fs :let [why (waste-why f)] :when why]
                                {:why why :job (str (row-id (:row f))) :tokens (toks (filter attributed? [f]))
                                 :running-ms (ms blocked [f] :running-ms)})))
        by-ws   (group-by ::ws (filter ::ws owned))
        ws-rows (vec (for [[k fs] (sort-by key by-ws)
                           :let [[p w] (str/split k #"/" 2)
                                 mine (filter #(and (attributed? %) (work-roles (role %))) fs)]]
                       {:project p :ws w
                        :tokens (toks mine)
                        :by-stage (tok-by #(or (get-in % [:row :stage]) :unattributed) mine)
                        :by-role (tok-by role mine)
                        :by-job (tok-by #(some-> (row-id (:row %)) str) mine)
                        :by-conversation (into {} (map (fn [[c t]] [c (spend-tokens blocked t)]))
                                               (reduce (fn [acc f] (merge-with add-tokens acc (get-in f [:row :conversations])))
                                                       {} mine))
                        :wall-clock (wall-clock blocked fs)
                        :waste (waste fs)}))
        convs   (vec (for [[[c o] ts] (sort-by (comp str first key)
                                               (reduce (fn [acc f]
                                                         (reduce-kv (fn [a c t] (update a [c (::owner f)] add-tokens t))
                                                                    acc (get-in f [:row :conversations])))
                                                       {} owned))]
                       {:conversation c :owner o :tokens (spend-tokens blocked ts)}))
        runs    (vec (for [[[p u t] fs] (sort-by key (group-by (fn [f] (let [o (::owner f)] [(:project o) (:unit-of-work o) (:trigger o)]))
                                                               (filter #(= :run (role %)) owned)))]
                       {:project p :unit-of-work u :trigger t :tokens (toks fs)}))
        day-project (fn [f] (or (:project (::owner f)) (when (::ws f) (accounting/project-of f))))
        days    (vec (for [[[p d] fs] (sort-by key (group-by (juxt day-project (comp day-of :ended-at))
                                                             (filter day-project owned)))]
                       {:project p :day d
                        :tokens (toks (filter attributed? fs))
                        :running-ms (ms blocked fs :running-ms)}))
        side    (fn [subject fs mine]
                  {:subject subject :tokens (toks mine) :wall-clock (wall-clock blocked fs)
                   :waste-tokens (toks (filter waste-why mine))})
        ws-side (fn [id]
                  (let [k? #(if (str/includes? id "/") (= id %) (= id (second (str/split % #"/" 2))))
                        k  (some #(when (k? %) %) (sort (keys by-ws)))
                        fs (get by-ws k [])]
                    (side {:ws id} fs (filter #(and (attributed? %) (work-roles (role %))) fs))))
        range-side (fn [{a :from b :to :as sp}]
                     (let [fs (filter #(and (<= a (:ended-at %)) (< (:ended-at %) b)) owned)]
                       (side sp fs fs)))]
    (cond-> {:window window
             :conversations convs
             :workstreams ws-rows
             :runs runs
             :operator {:tokens (toks (filter #(= :operator (role %)) owned))}
             :unattributed {:tokens (toks (remove attributed? owned))}
             :days days
             :unreadable (into (vec unreadable)
                               (for [{:keys [row]} facts :when (:unread row)]
                                 {:source (str "accounting row " (row-id row)) :why (:unread row)}))}
      (not blocked)          (assoc :jobs (job-figures facts from to))
      (:workstreams compare) (assoc :compare {:sides (mapv ws-side (:workstreams compare))})
      (:ranges compare)      (assoc :compare {:sides (mapv range-side (:ranges compare))}))))

;; ── gather: where untrusted shape becomes the model's input ─────────────────

(defn ^{:malli/schema [:=> [:cat :string :int [:map [:from {:optional true} :int] [:to {:optional true} :int]
                                             [:project {:optional true} :string] [:ws {:optional true} :string]
                                             [:compare {:optional true} :map]]]
                       :SpendInput]}
  gather
  "The AccountingRows that ended in a window, read through record-accounting at `now`, as a
   SpendInput. `root` names the home and is read for nothing else: every row is the core's. `opts`:
   :from/:to (default the last day); :project to keep the rows that project's stream keys name;
   :ws — `<project>/<id>`, or an id with :project or alone — to keep one workstream's; :compare.
   Rows that could not be read, and each row that did not parse whatever the filter, are listed in
   :unreadable with why, never read as none."
  [_root now {:keys [from to project ws compare]}]
  (let [to    (or to now)
        from  (or from (- to 86400000))
        r     (try (accounting/rows from to)
                   (catch Exception e {:unreadable (or (ex-message e) (str (class e)))}))
        keep? (fn [f]
                (let [k     (accounting/workstream-of f)
                      [p w] (when k (str/split k #"/" 2))]
                  (cond
                    ws      (and k (if (str/includes? ws "/")
                                     (= ws k)
                                     (and (= ws w) (or (nil? project) (= project p)))))
                    project (= project (accounting/project-of f))
                    :else   true)))]
    (cond-> {:window {:from from :to to}
             :rows (if (:unreadable r) [] (filterv keep? (:rows r)))
             :unreadable (if-let [why (:unreadable r)]
                           [{:source "accounting" :why why}]
                           (vec (:malformed r)))}
      compare (assoc :compare compare))))
