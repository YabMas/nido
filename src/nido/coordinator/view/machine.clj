(ns nido.coordinator.view.machine
  "The machine as nido's work used it: what each session, run, review loop, JVM and database held
   and spent, rolled up per workstream, lane and stage; the cost of each landed change; waste and
   saturation — one model a person (the dashboard's Machine page) and an agent
   (`bb nido:machine:show`) both read.

   `gather` reads the facts for one window — Metrology's series through `read-span` and its
   lifecycle `events`, nido's records through Record, and what it is handed: the fleet's rows,
   which View may not read, and the admission gate's status — and parses them; `model` derives
   everything else from them, purely; `owner-of` reads a unit's owner from its name alone.

   Every figure is a Figure: a number where its source measured it whole, `{:value n :partial
   why}` where it missed part, `{:unavailable why}` where there is no source. No missing source is
   ever written as 0.

   HIDES how a unit name becomes an owner and a lane, how series are joined to the records, which
   tier each read uses and how a history is stitched from three of them, the interval within which
   an event coincides with a spike, and what makes a figure partial or unavailable."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.record.accounting :as accounting]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as workstream]
   [nido.metrology.series :as series]
   [nido.metrology.store :as store]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.process :as process]
   [nido.platform.project :as project]))

(def ^:private minute 60000)
(def ^:private hour (* 60 minute))
(def ^:private day (* 24 hour))

(def ^:private fast-ms
  "The collector's :fast cadence: a unit's lifecycle is known to this grain, and a lifetime
   figure whose series ends more than two of these before its unit vanished missed the end."
  15000)

(def windows
  "Each window: how far back it reaches, and the tier it is read from — raw points for the hour,
   hour buckets for the day and the week, which a page can afford to read every minute."
  {:1h  {:span hour        :tier :raw}
   :24h {:span day         :tier :1h}
   :7d  {:span (* 7 day)   :tier :1h}})

(def ^:private history-raw
  "How far back the history reads raw points at least — further where the 1-minute tier has not
   aggregated that far (`read-history`); before it, 1-minute buckets for `history-1m` more, and
   hour buckets for the rest of the store's retention."
  (* 10 minute))

(def ^:private history-1m (* 2 hour))

(def ^:private spike-window
  "How many points before a point its spike threshold is read against."
  20)

(def ^:private failed-turn-statuses
  "A turn the core holds as one of these did work nobody kept."
  #{:failed :cancelled})

(def ^:private failed-loop-statuses
  "A review loop ended with one of these did not finish its work: interrupted by its own stop,
   failed, or settled after its process died (orphaned, then abandoned)."
  #{:interrupted :failed :orphaned :abandoned})

(def ^:private run-lanes
  "The lanes whose scopes are work running now: the concurrency saturation counts."
  #{:workstream-turn :trigger-run :review-loop})

;; ── figures ──────────────────────────────────────────────────────────────────

(defn- partial-fig [v why] {:value v :partial why})
(defn- unavailable [why] {:unavailable why})

(defn- figure-value
  "The number a Figure carries — measured or partial — or nil where it is unavailable."
  [f]
  (cond (number? f) f
        (map? f) (:value f)))

(defn- figure-why [f] (when (map? f) (or (:partial f) (:unavailable f))))

(defn- fold-figs
  "Fold the numbers of `figs` with `op`: unavailable with `none-why` where none has one; partial
   where any is partial, or where some have none — saying how many."
  [op figs none-why]
  (let [figs (vec figs)
        have (filterv (comp some? figure-value) figs)
        whys (distinct (keep #(when (and (map? %) (contains? % :value)) (:partial %)) have))
        missing (- (count figs) (count have))]
    (cond
      (empty? have) (unavailable none-why)
      (or (seq whys) (pos? missing))
      (partial-fig (reduce op (map figure-value have))
                   (str/join "; " (cond-> (vec whys)
                                    (pos? missing) (conj (str missing " of " (count figs)
                                                              " units hold no reading of it")))))
      :else (reduce op (map figure-value have)))))

(defn- sum-figs [figs none-why] (fold-figs + figs none-why))
(defn- max-figs [figs none-why] (fold-figs max figs none-why))

(defn- iso [ms] (when ms (str (java.time.Instant/ofEpochMilli ms))))

(defn- iso->ms [s]
  (when (string? s)
    (try (.toEpochMilli (java.time.Instant/parse s)) (catch Exception _ nil))))

(defn- minutes-words [ms] (let [m (quot ms minute)] (if (< m 120) (str m " min") (str (quot m 60) " h"))))

;; ── owners ───────────────────────────────────────────────────────────────────

(def ^:private nido-services
  {"nido-core.service" "core" "nido-intake.service" "intake" "nido-dashboard.service" "dashboard"})

(defn- unattributed [why] {:lane :unattributed :why why})

(defn- split-once
  "`s` split at the first `sep` into two non-blank halves, or nil."
  [s sep]
  (when-let [i (str/index-of s sep)]
    (let [a (subs s 0 i) b (subs s (+ i (count sep)))]
      (when (and (seq a) (seq b)) [a b]))))

(defn- instance-parts
  "A runtime's instance id read as [project runtime-key] — the key nil for a project's own
   checkout, whose instance id is the bare project name."
  [instance]
  (or (split-once instance "--") [instance nil]))

(defn- run-owner [[stream turn run]]
  (let [n (some-> run parse-long)]
    (cond
      (or (nil? n) (str/blank? turn))
      (unattributed "a run scope whose name holds no turn and run")

      ;; a scope named before the factory vocabulary carries the key's old prefix
      (or (str/starts-with? stream "work:") (str/starts-with? stream "run:"))
      (if-let [[p id] (split-once (subs stream (inc (str/index-of stream ":"))) "/")]
        {:lane :trigger-run :project p :trigger-run id :turn turn :run n}
        (unattributed (str "a run scope whose stream key " (pr-str stream) " names no trigger run")))

      :else
      (if-let [[p ws] (when-not (str/includes? stream ":") (split-once stream "/"))]
        (if (str/includes? ws "/")
          (unattributed (str "a run scope whose stream key " (pr-str stream) " names no workstream"))
          {:lane :workstream-turn :project p :ws-id ws :turn turn :run n})
        (unattributed (str "a run scope whose stream key " (pr-str stream)
                           " names neither a workstream nor a trigger run"))))))

(defn- agent-owner
  "A review loop's agent by the runs/<run-id>/ directory of the nido home its log is under: the
   legacy home's ~/.nido/runs/<run-id>/, or a clutch's ~/.nido/homes/<clutch>/runs/<run-id>/ —
   every clutch's home lives inside the machine directory."
  [x]
  (if-let [[_ id] (re-find #"/\.nido/(?:homes/[^/]+/)?runs/([^/]+)/" (str x))]
    {:lane :review-loop :loop id}
    (if (and (seq x) (not (str/includes? x "/")))
      {:lane :review-loop :loop x}
      (unattributed "an agent scope whose log path names no runs/<run-id>/ directory of a nido home"))))

(defn ^{:malli/schema [:=> [:cat :string] :Owner]}
  owner-of
  "Whose unit `unit` is, from its name alone: `nido.platform.process/scope-owner`'s answer read
   into a lane and the keys that join it to nido's records — a run scope by its stream key
   (<project>/<ws-id> a workstream's turn, run:<project>/<run-id> a trigger run's), an agent
   scope by the loop run id its log path's runs/<run-id>/ directory names under a nido home
   (or the run id it was named by), a service scope by its runtime's instance id <project>--<runtime key> (a bare
   project name: that project's own checkout), a Postgres scope by its home and cluster, a fukan
   scope by its verb and worktree. nido's own three services are read by their exact names.
   Anything else — a name nido did not build, one built before owners were named, one shortened
   to fit systemd's limit — is :unattributed, saying why; never guessed."
  [unit]
  (if-let [svc (nido-services unit)]
    {:lane :nido-service :service svc}
    (if-let [{:keys [class owner truncated]} (enclosure/owner-of unit)]
      (cond-> {:lane :enclosure :class class :owner-kind (:kind owner) :owner-id (:id owner)}
        truncated (assoc :truncated true))
    (if (re-matches #"nido-enc-[a-z]+-[0-9a-f]{16}" (str unit))
      (unattributed "a macOS Enclosure: its id is a nonce and names no owner; its Job's AccountingRow says whose it was")
    (let [o (process/scope-owner unit)
          parts (:parts o)
          n (count parts)]
      (cond
        (nil? o) (unattributed "its name carries no owner: a unit nido did not name, or one placed before scopes were named for their owners")
        (:shortened o) (unattributed "its name was shortened to fit systemd's limit; its owner is only in the scope's Description")
        :else
        (case (:kind o)
          :run     (if (= 3 n) (run-owner parts) (unattributed "a run scope whose name holds no turn and run"))
          :agent   (if (= 1 n) (agent-owner (first parts)) (unattributed "an agent scope whose name holds more than its run"))
          :service (if (= 2 n)
                     (let [[p k] (instance-parts (first parts))]
                       (cond-> {:lane :runtime-service :project p :service (second parts)}
                         k (assoc :runtime-key k)))
                     (unattributed "a service scope whose name holds no instance and service"))
          :pg      (if (= 2 n)
                     {:lane :database :home (first parts) :cluster (second parts)}
                     (unattributed "a Postgres scope whose name holds no home and cluster"))
          :fukan   (if (= 2 n)
                     {:lane :fukan-check :verb (first parts) :worktree (second parts)}
                     (unattributed "a fukan scope whose name holds no verb and worktree"))
          (unattributed (str "a scope of kind " (name (:kind o)) ", which no lane reads")))))))))

(defn- runtime-of
  "The [project runtime-key] a service or database owner belongs to — the key nil for a project's
   own checkout — or nil for an owner of no runtime (a shared or template cluster among them)."
  [{:keys [lane project runtime-key home cluster]}]
  (case lane
    :runtime-service [project runtime-key]
    :database (when (= "state" home) (instance-parts cluster))
    nil))

(defn- instance-of
  "The instance id of the runtime a service owner belongs to."
  [{:keys [project runtime-key]}]
  (if runtime-key (str project "--" runtime-key) project))

;; ── gather ───────────────────────────────────────────────────────────────────

(defn- number-ok? [x] (and (number? x) (not (and (double? x) (Double/isNaN x)))))

(defn- malformed [source why] {:source source :why why})

(defn- point-flaw
  "Why stored point or bucket `p` is not a SeriesPoint — nil where it is one: a time that is an
   integer, every value the model reads a number, a bucket folding at least one reading, and a
   partial mark that is true or absent."
  [p bucket?]
  (cond
    (not (int? (:t p))) "its time is not an integer"
    (not (contains? #{nil true false} (:partial p))) "its partial mark is not true or false"
    bucket? (cond (not (every? number-ok? (map p [:min :max :sum :last]))) "a bucket whose min, max, sum or last is not a number"
                  (not (pos-int? (:count p))) "a bucket whose count of readings is not a positive integer")
    :else (when-not (number-ok? (:v p)) "its value is not a number")))

(defn- parse-points
  "A store read's series as SeriesPoints: each bucket carrying its tier's width; a point or bucket
   that is not one left out, and listed in `bad` with its series and why."
  [series tier bad]
  (let [width (get-in store/tiers [tier :bucket])]
    (into {}
          (keep (fn [[[u m l :as k] pts]]
                  (let [ps (into []
                                 (keep (fn [p]
                                         (if-let [why (if (and (string? u) (keyword? m) (or (nil? l) (string? l)))
                                                        (point-flaw p width)
                                                        "its row names no unit or metric")]
                                           (do (swap! bad conj (malformed (str "store " (name tier) " " u " " m (when l (str " " l))
                                                                               " at " (:t p))
                                                                          why))
                                               nil)
                                           (cond-> (if width
                                                     (assoc (select-keys p [:t :min :max :sum :count :last]) :width width)
                                                     (select-keys p [:t :v]))
                                             (true? (:partial p)) (assoc :partial true)))))
                                 pts)]
                    (when (seq ps) [k ps]))))
          series)))

(defn- read-history
  "Every series over the store's whole retention: hour buckets up to the hour that began two
   hours and ten minutes ago, 1-minute buckets from there to ten minutes ago, raw points since —
   the coarser tier wherever a finer one also holds the span, for what a read costs — each
   series' parts in time order. Each boundary is drawn no later than the coarser tier has
   aggregated through, read from its newest bucket's end: an open pass holds a minute's bucket
   back (`store/hold-deadline`), and the span it has not yet aggregated is read from the finer tier."
  [root now bad]
  (let [b2 (* minute (quot (- now history-raw) minute))
        b1 (* hour (quot (- b2 history-1m) hour))
        start (- now (get-in store/tiers [:1h :keep]))
        read (fn [from to tier] (:series (store/read-span root from to {:tier tier})))
        through (fn [series floor width]
                  (reduce max floor (for [[_ ps] series p ps :when (int? (:t p))] (+ (:t p) width))))
        s1h (read start b1 :1h)
        w1h (min b1 (through s1h start hour))
        s1m (read w1h b2 :1m)
        w1m (min b2 (through s1m w1h minute))]
    (merge-with into
                (parse-points s1h :1h bad)
                (parse-points s1m :1m bad)
                (parse-points (read w1m (inc now) :raw) :raw bad))))

(def ^:private fast-metric-namespaces
  "The metric namespaces only a :fast pass writes (`nido.metrology.sample`): the host's, its disks'
   and each unit's. A :jvm, :pg or :dirs pass writes its own — the :jvm pass's live-count among
   them, though it is filed under the unit \"host\" — so a series is a fast pass's by its metric,
   never by its unit."
  #{"host" "disk" "unit"})

(defn- fast-pass-spans
  "Where the fast passes `history` holds were read, each as [earliest latest]: a raw point's at
   its time, exactly; a bucket's somewhere from its start to its end — the grain the history holds
   it at, never a pass time. Every series whose metric only a :fast pass writes."
  [history]
  (for [[[_ m] pts] history :when (fast-metric-namespaces (namespace m)), p pts]
    [(:t p) (if (contains? p :width) (+ (:t p) (:width p)) (:t p))]))

(defn- fast-pass-times
  "The earliest each fast pass `history` holds can have been read at — so the newest of them is a
   time some pass is known to have been read by, never past it."
  [history]
  (map first (fast-pass-spans history)))

(defn- store-coverage
  "When the store's first fast pass was read, as {:store-from :store-begun-by}: no earlier than
   the one, and by the other — equal where a raw point or a lifecycle event (each stamped with its
   pass's time) gives it exactly, a bucket's width apart where only a bucket holds it. Both nil
   where the store holds no fast pass."
  [history events]
  (let [spans (concat (fast-pass-spans history) (map (fn [{:keys [at]}] [at at]) events))]
    (if (seq spans)
      {:store-from (apply min (map first spans)) :store-begun-by (apply min (map second spans))}
      {:store-from nil :store-begun-by nil})))

(defn- parse-events
  "The store's lifecycle events as MachineInput's: one with no integer time, no unit or another
   kind of event left out and listed in `bad`, with why."
  [evs bad]
  (into [] (keep (fn [{:keys [at unit event]}]
                   (if (and (int? at) (string? unit) (#{:appeared :vanished} event))
                     {:at at :unit unit :event event}
                     (do (swap! bad conj (malformed (str "store event " (or unit "?") " at " at)
                                                    "an event with no integer time, no unit, or neither appeared nor vanished"))
                         nil))))
        evs))

(defn- ws-facts
  "One workstream of `project` as WorkFacts holds it, from what Record's `project-work` answered
   for it, or nil with a malformed entry added to `bad`. Its stage is what the records choose:
   :done once closed, else the stage a person or nido chose while it still holds, else
   :in-progress."
  [project {:keys [record sessions turns]} bad]
  (let [ws-id (:id record)
        src (str project "/" ws-id)]
    (if-not (string? ws-id)
      (do (swap! bad conj (malformed (str project "/?") "a workstream record with no id")) nil)
      (let [entries (sort-by :seq (:entries record))
            merged-rows (filter #(= :merged (:kind %)) entries)
            parsed (workstream/entries-of (keyword project) ws-id :merged)
            by-seq (into {} (map (juxt :seq identity)) parsed)
            landings (into []
                           (keep (fn [{:keys [seq at]}]
                                   (let [e (by-seq seq)
                                         t (or (iso->ms (:merged-at e)) (iso->ms (:at e)) (iso->ms at))]
                                     (cond
                                       (nil? e) (do (swap! bad conj (malformed (str src " entry " seq) "a :merged entry that does not read")) nil)
                                       (nil? t) (do (swap! bad conj (malformed (str src " entry " seq) "a :merged entry with no time")) nil)
                                       (not (string? (or (:pr e) (:commit e))))
                                       (do (swap! bad conj (malformed (str src " entry " seq) "a :merged entry naming neither its pull request nor its commit")) nil)
                                       (not (or (nil? (:title e)) (string? (:title e))))
                                       (do (swap! bad conj (malformed (str src " entry " seq) "a :merged entry whose title is not text")) nil)
                                       :else {:at t :landed-as (or (:pr e) (:commit e)) :title (:title e)}))))
                           merged-rows)
            stage (if (workstream/closure record)
                    :done
                    (or (standing/chosen-stage (keyword project) ws-id record) :in-progress))]
        {:project project :ws-id ws-id :stage stage
         :title (let [t (:title record) t (if (map? t) (:text t) t)]
                  (if (or (nil? t) (string? t))
                    t
                    (do (swap! bad conj (malformed src "a workstream title that is not text; read as none")) nil)))
         :first-at (or (some-> (first entries) :at iso->ms) (iso->ms (:created-at record)))
         :sessions (into [] (keep (fn [{:keys [name cwd]}]
                                    (if (and (string? name) (or (nil? cwd) (string? cwd)))
                                      {:name name :cwd cwd}
                                      (do (swap! bad conj (malformed (str src " session " (or name "?"))
                                                                     "a session with no name, or a path that is not text"))
                                          nil))))
                         sessions)
         :turns (into [] (keep (fn [{:keys [id unit status]}]
                                 (if (and (string? id) (keyword? status) (or (nil? unit) (string? unit)))
                                   {:id id :unit unit :status status}
                                   (do (swap! bad conj (malformed (str src " turn " (or id "?"))
                                                                  "a turn with no id or status, or a unit that is not text"))
                                       nil))))
                      turns)
         :landings (vec (sort-by :at landings))}))))

(defn- loop-facts [project run-id {:keys [loop status]} bad]
  (cond
    (not (keyword? status))
    (do (swap! bad conj (malformed (str "loop " project "/" run-id) "a loop summary with no status")) nil)
    (not (or (nil? (:ws loop)) (string? (:ws loop))))
    (do (swap! bad conj (malformed (str "loop " project "/" run-id) "a loop whose workstream is not text")) nil)
    :else
    {:run-id run-id :project project
     :ws-id (some-> (:ws loop) (split-once "/") second)
     :kind (if (keyword? (:kind loop)) (:kind loop) :unknown)
     :status status}))

(defn- run-facts [project {:keys [id run status turns]} bad]
  (if-not (and (string? id) (keyword? status))
    (do (swap! bad conj (malformed (str "run " project "/" id) "a run summary with no id or status")) nil)
    {:id id :project project :trigger (str (or (:trigger run) "?")) :status status
     :fired-at (iso->ms (:fired-at run))
     :turns (into [] (keep (fn [t]
                             (if (and (string? (:id t)) (keyword? (:status t)))
                               {:id (:id t) :status (:status t)}
                               (do (swap! bad conj (malformed (str "run " project "/" id " turn " (or (:id t) "?"))
                                                              "a turn with no id or status"))
                                   nil))))
                  turns)}))

(defn- read-records
  "nido's work records for every registered project, read through Record and parsed into
   WorkFacts — or {:unreadable why} when the core or a record could not be read."
  []
  (try
    (let [projects (sort (map (comp name key) (project/list-projects)))
          bad (atom [])
          wss (into [] (mapcat (fn [p] (keep #(ws-facts p % bad) (workstream/project-work (keyword p))))) projects)
          loops (into [] (mapcat (fn [p] (keep (fn [[id sm]] (loop-facts p id sm bad)) (records/loops p)))) projects)
          runs (into [] (mapcat (fn [p] (keep #(run-facts p % bad) (records/run-work p)))) projects)]
      {:workstreams wss :loops loops :runs runs :malformed @bad})
    (catch Exception e
      {:unreadable (str "nido's records could not be read: " (or (ex-message e) (.getName (class e))))})))

(defn- parse-fleet
  "The fleet's handed snapshot as FleetRows, each row that does not parse listed as malformed;
   nil when the fleet could not be read."
  [fleet]
  (when fleet
    (let [ok? (fn [{:keys [instance-id project session runtime-bytes idle-ms]}]
                (and (string? instance-id) (some? project) (some? session)
                     (or (nil? runtime-bytes) (number? runtime-bytes)) (or (nil? idle-ms) (int? idle-ms))))
          rows (:rows fleet)]
      {:readable? (boolean (:readable? fleet))
       :rows (into [] (comp (filter ok?)
                            (map (fn [r] {:instance-id (:instance-id r) :project (str (:project r))
                                          :session (str (:session r)) :runtime-bytes (:runtime-bytes r)
                                          :idle-ms (:idle-ms r) :candidate? (boolean (:candidate? r))})))
                   rows)
       :malformed (into [] (comp (remove ok?)
                                 (map #(malformed (str "fleet row " (or (:instance-id %) "?"))
                                                  "a fleet row without its instance, project, session or a numeric memory")))
                        rows)})))

(defn ^{:malli/schema [:=> [:cat :string :int :MachineWindow
                            [:map [:fleet [:maybe [:map [:readable? :boolean] [:rows [:vector :map]]]]]
                             [:gate [:maybe :GateStatus]]]]
                       :MachineInput]}
  gather
  "Read what one window's model needs, and parse it: the window's series from its tier and every
   series' history over the store's retention, both through `read-span`; the lifecycle events
   over the retention; nido's records through Record — or why they could not be read — and what
   it is handed in `context`: the fleet's snapshot (`:fleet`, {:readable? :rows}, nil when it
   could not be read), which View may not read itself, and the gate's status (`:gate`). Writes
   nothing. {:unreadable why} when the store cannot be read — never a throw."
  [root now window {:keys [fleet gate]}]
  (if-not (fs/directory? root)
    {:unreadable (str "the Metrology store at " root " holds nothing yet: its collector has not written there")}
    (try
      (let [{:keys [span tier]} (windows window)
            w (store/read-span root (- now span) (inc now) {:tier tier})
            bad (atom [])
            events (parse-events (store/events root 0 (inc now)) bad)
            series (parse-points (:series w) (:tier w) bad)
            history (read-history root now bad)]
        (merge
         {:now now :window window :tier (:tier w)
          :series series
          :history history
          :malformed (vec (distinct @bad))
          :events events
          :records (read-records)
          :rows (let [r (try (accounting/rows (- now span) (inc now))
                             (catch Exception e {:unreadable (ex-message e)}))]
                  (if (:unreadable r) {:unreadable (str "the core's AccountingRows: " (:unreadable r))} (:rows r)))
          :fleet (parse-fleet fleet)
          :gate gate}
         (store-coverage history events)))
      (catch Exception e
        {:unreadable (str "the Metrology store at " root " could not be read: "
                          (or (ex-message e) (.getName (class e))))}))))

;; ── series helpers ───────────────────────────────────────────────────────────

(defn- bucket? [p] (contains? p :width))
(defn- pv
  "A point's value: a raw point's or derived trend point's :v, a stored bucket's :last."
  [p] (if (contains? p :v) (:v p) (:last p)))
(defn- p-end [p] (if (bucket? p) (+ (:t p) (:width p)) (:t p)))

(def ^:private rate-grain-why
  (str "a bucket keeps its last reading but not when it was taken, so the time between this reading "
       "and the one before it is not retained"))

(defn- counter-rates
  "Per-second rates of a counter series at each point after the first ({:t :v [:width] [:why]}),
   a fall read as a reset — `series/rates`' rule, also over buckets read at their last. Each value
   is taken as measured at its end — a raw point at its time, a bucket's last at its end — so a
   stitched series never divides by the distance between a bucket's start and a reading. The time
   between two readings is known where both are raw, or both are buckets of one width, the later
   starting where the earlier ends; anywhere else — a tier handing over, a gap between buckets —
   the rate is partial, saying so."
  [pts]
  (vec (for [[a b] (partition 2 1 pts)
             :let [dt (/ (- (double (p-end b)) (double (p-end a))) 1000.0)
                   known? (if (bucket? a)
                            (and (bucket? b) (= (:width a) (:width b)) (= (:t b) (p-end a)))
                            (not (bucket? b)))]
             :when (pos? dt)]
         (cond-> {:t (:t b) :v (/ (if (< (pv b) (pv a)) (double (pv b)) (- (double (pv b)) (double (pv a)))) dt)}
           (bucket? b) (assoc :width (:width b))
           (or (:partial a) (:partial b) (not known?)) (assoc :partial true)
           (not known?) (assoc :why rate-grain-why)))))

(defn- gauge-points
  "A gauge's series as trend points: a raw value, or a bucket's mean."
  [pts]
  (mapv (fn [p] (if (bucket? p)
                  (cond-> {:t (:t p) :v (/ (double (:sum p)) (max 1 (:count p))) :width (:width p)}
                    (:partial p) (assoc :partial true))
                  p))
        pts))

(defn- gauge-last
  "A gauge's series as its readings: a raw value, or a bucket's last — what a newest value reads."
  [pts]
  (mapv (fn [p] (if (bucket? p)
                  (cond-> {:t (:t p) :v (pv p) :width (:width p)} (:partial p) (assoc :partial true))
                  p))
        pts))

(defn- point-whys
  "Why the partial points among `ps` missed part of what they count, each reason once."
  [ps]
  (vec (distinct (for [p ps :when (:partial p)] (or (:why p) "a reading missed part of what it counts")))))

(defn- combine
  "Points of several series joined at the times every one of them holds, through `f` of their
   values in order."
  [f seqs]
  (let [idx (mapv #(into {} (map (juxt :t identity)) %) seqs)
        ts (sort (reduce (fn [s m] (filter #(contains? m %) s)) (keys (first idx)) (rest idx)))]
    (vec (for [t ts
               :let [ps (map #(get % t) idx)
                     v (apply f (map :v ps))]
               :when (number-ok? v)]
           (cond-> {:t t :v v}
             (:width (first ps)) (assoc :width (:width (first ps)))
             (some :partial ps) (assoc :partial true :why (str/join "; " (point-whys ps))))))))

(defn- summed
  "The series `derive` makes of each of the source series `srcs`, summed at each time any of them
   holds. Which constituents a sum expects is read from the sources, never from what was derived
   from them: a source is expected at every time from its first reading to its last, so one whose
   derived series holds nothing there — a single reading has no rate — is missing, not 0, and a
   sum missing one is partial, saying how many."
  [derive srcs]
  (let [srcs (keep #(when (seq %) (vec %)) srcs)
        spans (map #(vector (:t (first %)) (:t (peek %))) srcs)
        seqs (map derive srcs)]
    (->> (apply concat seqs)
         (group-by :t)
         (sort-by key)
         (mapv (fn [[t ps]]
                 (let [expected (count (filter (fn [[a b]] (<= a t b)) spans))
                       missing (- expected (count ps))
                       whys (cond-> (point-whys ps)
                              (pos? missing) (conj (str missing " of " expected " have no reading at this time")))]
                   (cond-> {:t t :v (reduce + (map :v ps))}
                     (:width (first ps)) (assoc :width (:width (first ps)))
                     (or (some :partial ps) (pos? missing)) (assoc :partial true)
                     (seq whys) (assoc :why (str/join "; " whys)))))))))

;; ── the host ─────────────────────────────────────────────────────────────────

(defn- host-s [series m] (get series ["host" m nil] []))

(defn- physical-disks
  "The block devices whose I/O is summed: every one but device-mapper volumes, whose I/O the
   physical device beneath them already counts."
  [series metric]
  (for [[[unit m label] pts] series
        :when (and (= m metric) (nil? label) (not (str/starts-with? unit "dm-")))]
    pts))

(defn- host-trends-of
  "Each host trend over `series` (a tier's points), keyed by metric: the CPU busy fraction from
   its counters, load per core, PSI as a fraction of time, memory available and total, swap used,
   disk read and write rates summed over physical devices, and free space per mount (keyed
   [:disk-free mount]). Values are derived from points the series hold, a gauge's through `gauge`
   — `gauge-points` for a trend over a window, `gauge-last` for the newest values; a trend with
   none is empty."
  [series cores gauge]
  (let [cpu (fn [m] (counter-rates (host-s series m)))
        busy (combine (fn [u s i w] (let [tot (+ u s i (or w 0))] (when (pos? tot) (/ (+ u s) tot))))
                      [(cpu :host/cpu-user-seconds) (cpu :host/cpu-system-seconds)
                       (cpu :host/cpu-idle-seconds) (cpu :host/cpu-iowait-seconds)])
        per-core (fn [m] (if cores
                           (mapv #(update % :v / cores) (gauge (host-s series m)))
                           []))
        psi (fn [m] (mapv #(update % :v / 1e6) (counter-rates (host-s series m))))
        mounts (for [[[unit m label] pts] series :when (and (= m :disk/free-bytes) (nil? label))]
                 [[:disk-free unit] (gauge pts)])]
    (into {:cpu-busy busy
           :load1-per-core (per-core :host/load1)
           :load5-per-core (per-core :host/load5)
           :load15-per-core (per-core :host/load15)
           :psi-cpu-some (psi :host/psi-cpu-some-us)
           :psi-memory-some (psi :host/psi-memory-some-us)
           :psi-memory-full (psi :host/psi-memory-full-us)
           :psi-io-some (psi :host/psi-io-some-us)
           :psi-io-full (psi :host/psi-io-full-us)
           :mem-available (gauge (host-s series :host/mem-available-bytes))
           :mem-total (gauge (host-s series :host/mem-total-bytes))
           :swap-used (gauge (host-s series :host/swap-used-bytes))
           :disk-read (summed counter-rates (physical-disks series :disk/read-bytes))
           :disk-write (summed counter-rates (physical-disks series :disk/write-bytes))}
          mounts)))

(defn- cores-from
  "How many cores the host has, read from its CPU counters: the CPU-seconds all states accrued
   over the newest raw stretch after its latest reset, per second of it. nil with fewer than two
   readings there."
  [history]
  (let [pts (fn [m] (filterv (complement bucket?) (host-s history m)))
        tot (combine + (map pts [:host/cpu-user-seconds :host/cpu-system-seconds
                                 :host/cpu-idle-seconds :host/cpu-iowait-seconds]))]
    (when (>= (count tot) 2)
      (let [;; The stretch after the newest reset — a fall in the total, as a reboot leaves —
            ;; since a difference across it is no measure of anything.
            reset (last (keep-indexed (fn [i [x y]] (when (< (:v y) (:v x)) (inc i))) (partition 2 1 tot)))
            tot (if reset (subvec tot reset) tot)
            a (first tot) b (peek tot)
            dt (/ (- (:t b) (:t a)) 1000.0)]
        (when (pos? dt)
          (let [n (Math/round (/ (- (:v b) (:v a)) dt))]
            (when (pos? n) n)))))))

(def ^:private trend-why
  {:cpu-busy "no two CPU readings to take a rate over"
   :load1-per-core "no load reading, or the cores could not be derived from the CPU counters"
   :load5-per-core "no load reading, or the cores could not be derived from the CPU counters"
   :load15-per-core "no load reading, or the cores could not be derived from the CPU counters"})

(defn- unaggregated-why
  "Why a figure over a window read from hour buckets is partial: the minutes since its newest
   bucket ended are not yet aggregated into one. nil where nothing is missing."
  [tier now newest-end]
  (when (and (= :1h tier) newest-end (> now newest-end))
    (str "the last " (minutes-words (- now newest-end)) " are not yet aggregated into hour buckets")))

(defn- now-figure
  "The newest value of a trend as a Figure, partial where it is older than two minutes or its
   point is partial; unavailable with `why` where it has none."
  [pts now why]
  (if-let [p (peek pts)]
    (let [stale (when (> (- now (p-end p)) (* 2 minute))
                  (str "the newest reading is from " (iso (:t p))))
          whys (cond-> [] stale (conj stale) (:partial p) (conj (or (:why p) "the reading missed part of what it counts")))]
      (if (seq whys) (partial-fig (pv p) (str/join "; " whys)) (pv p)))
    (unavailable why)))

(def ^:private rate-trends
  "The host trends that are a rate taken over a counter. An hour bucket of a counter keeps the
   hour's growth, never the highest rate any one pass saw, so over hour buckets their max is not
   retained."
  #{:cpu-busy :psi-cpu-some :psi-memory-some :psi-memory-full :psi-io-some :psi-io-full
    :disk-read :disk-write})

(def ^:private rate-max-why
  "hour buckets keep each hour's average rate, not the highest rate any reading saw, so the window's maximum is not retained")

(defn- stats-figures
  "p50, p95 and max of a window's trend as Figures, from `series/window-stats` over `values` —
   the trend's values, or a gauge's own buckets, so a max is the largest bucket maximum:
   unavailable with no reading, and the max unavailable where `max-why` says it is not retained;
   partial, saying why, where a reading is or the window outruns its newest hour bucket."
  [pts values tier now max-why]
  (let [st (series/window-stats values)
        whys (concat (point-whys pts)
                     (remove nil? [(unaggregated-why tier now (some->> (seq pts) (map p-end) (apply max)))]))
        f (fn [k] (cond (zero? (:n st)) (unavailable "no reading in this window")
                        (seq whys) (partial-fig (k st) (str/join "; " whys))
                        :else (k st)))]
    {:p50 (f :p50) :p95 (f :p95)
     :max (if (and max-why (pos? (:n st))) (unavailable max-why) (f :max))}))

(defn- spikes-of
  "The points of a trend `series/spikes` flags against its trailing `spike-window` points, each
   with every appeared or vanished event inside its own span — after the previous point up to it
   for a raw point, from its start through its width for a bucket — and the event's owner."
  [pts events]
  (let [prev (into {} (map (fn [[a b]] [(:t b) (:t a)])) (partition 2 1 pts))]
    (vec (for [s (series/spikes pts spike-window)
               :let [[lo hi] (if (:width s) [(dec (:t s)) (+ (:t s) (:width s) -1)] [(prev (:t s) (dec (:t s))) (:t s)])]]
           {:t (:t s) :v (:v s)
            :events (vec (for [e events :when (and (> (:at e) lo) (<= (:at e) hi))]
                           (assoc e :owner (owner-of (:unit e)))))}))))

(def ^:private per-core-sources
  "The host trends that are a gauge's values per core, by the series they are read from."
  {:load1-per-core :host/load1 :load5-per-core :host/load5 :load15-per-core :host/load15})

(def ^:private gauge-sources
  "The host trends that are a gauge's own values, by the series they are read from."
  {:mem-available :host/mem-available-bytes :mem-total :host/mem-total-bytes
   :swap-used :host/swap-used-bytes})

(defn- host-model [{:keys [now tier series history events]}]
  (let [cores (cores-from history)
        now-trends (host-trends-of history cores gauge-last)
        win-trends (host-trends-of series cores gauge-points)
        ;; A gauge over buckets is summarised from the buckets themselves, not their means.
        stat-values (fn [k pts]
                      (let [src (cond (vector? k) [(second k) :disk/free-bytes nil]
                                      (gauge-sources k) ["host" (gauge-sources k) nil]
                                      (and cores (per-core-sources k)) ["host" (per-core-sources k) nil])
                            per-core (fn [b] (-> b (update :min / cores) (update :max / cores)
                                                 (update :sum / cores) (update :last / cores)))]
                        (cond (not (and src (= :1h tier))) (map :v pts)
                              (per-core-sources k) (map per-core (get series src []))
                              :else (get series src []))))]
    {:cores (or cores (unavailable "the CPU counters hold fewer than two raw readings since their latest reset to derive them from"))
     :now (into {} (for [[k pts] now-trends :when (keyword? k)]
                     [k (now-figure pts now (trend-why k (str "no " (name k) " reading")))]))
     :mounts (vec (for [[k pts] now-trends :when (vector? k)
                        :let [unit (second k)]]
                    {:unit unit
                     :free (now-figure pts now "no free-space reading")
                     :size (now-figure (gauge-last (get history [unit :disk/size-bytes nil] [])) now
                                       "no size reading")}))
     :trends (vec (for [k (sort-by str (keys win-trends))
                        :let [pts (get win-trends k)]]
                    (merge {:metric (if (vector? k) (first k) k)
                            :points (mapv #(select-keys % [:t :v]) pts)
                            :spikes (spikes-of pts events)}
                           (when (vector? k) {:unit (second k)})
                           (stats-figures pts (stat-values k pts) tier now
                                         (when (and (= :1h tier) (rate-trends k)) rate-max-why)))))}))

;; ── units ────────────────────────────────────────────────────────────────────

(defn- cgroup-unit? [u] (or (str/ends-with? u ".scope") (str/ends-with? u ".service")))

(defn- lifecycles
  "Each unit's newest appearance and vanishing, whether it is live — its newest event an
   appearance — and every life its events record, as :lives [[from to] …] in time order: from an
   appearance to the vanishing after it, from nil (before the store's events) where a vanishing
   comes first, to nil where it is live still. A name can be used by more than one scope in turn."
  [events]
  (-> (reduce (fn [m {:keys [at unit event]}]
                (update m unit (fn [l]
                                 (let [l (or l {:lives []})
                                       l (-> l (assoc event at) (assoc :live? (= :appeared event)))]
                                   (case event
                                     :appeared (if (contains? l :open) l (assoc l :open at))
                                     :vanished (-> l (update :lives conj [(:open l) at]) (dissoc :open)))))))
              {} (sort-by :at events))
      (update-vals (fn [l] (-> (cond-> l (contains? l :open) (update :lives conj [(:open l) nil]))
                               (dissoc :open))))))

(def ^:private late-reading-ms
  "How long after the one before it a raw reading may come and still cover back to it: a pass read
   a little late leaves no gap, while one a whole pass missed does."
  (* 3/2 fast-ms))

(defn- live-spans
  "The stretches of [lo, hi] a unit with lives `lives` (`lifecycles`) was live in, in time order,
   and a unit with no recorded life live through all of it. A life open at its end is live to
   `hi`, except where `hi` lies so soon after `newest-pass` that the next pass was not yet due
   (`late-reading-ms`), where it is live until that pass: what no pass could have read yet is
   never unread, while a tail a missed or paused pass left unread is."
  [lives lo hi newest-pass]
  (let [open-end (if (and newest-pass (<= (- hi newest-pass) late-reading-ms)) (min hi newest-pass) hi)
        end (fn [b] (min hi (or b open-end)))]
    (vec (keep (fn [[a b]] (let [a (max lo (or a lo)) b (end b)] (when (< a b) [a b])))
               (if (seq lives) lives [[nil nil]])))))

(defn- lifetime-why
  "Why a lifetime figure read from `p`, a unit's newest point or bucket of a counter, is partial:
   it ends more than two fast intervals before the unit vanished."
  [p vanished]
  (when (and p vanished (> (- vanished (p-end p)) (* 2 fast-ms)))
    (str "its newest reading ends " (minutes-words (- vanished (p-end p)))
         " before it vanished; what it did after is not counted")))

(defn- lifetime
  "A lifetime figure: the newest value a unit's counter or peak series holds, put through `g`."
  [pts vanished g why-none & [extra-why]]
  (if-let [p (peek pts)]
    (let [whys (remove nil? [(lifetime-why p vanished) (when (:partial p) extra-why)])]
      (if (seq whys) (partial-fig (g (pv p)) (str/join "; " whys)) (g (pv p))))
    (unavailable why-none)))

(def ^:private io-partial-why
  (str "read from its live members' /proc/<pid>/io — the io controller is not delegated, "
       "so what exited members did is not counted"))

(def ^:private member-why
  "Metrology samples memory, CPU and I/O per unit, not per JVM or database; its unit's row carries them")

(defn- span-split
  "[before in]: `in` the points or buckets of `pts` measured in (from, to] — a raw reading at its
   time, a bucket over its width, so the bucket each end falls in is counted whole while a raw
   reading taken after `to` never is — and `before` the one before the first of them, or nil.
   What memory a reading's interval covers past an end is `mem-coverage`'s, which clips it."
  [pts from to]
  (let [i (first (keep-indexed (fn [i p] (when (> (p-end p) from) i)) pts))
        in (when i (vec (take-while #(<= (:t %) to) (drop i pts))))]
    (if (seq in) [(when (pos? i) (nth pts (dec i))) in] [nil []])))

(defn- span-points
  "A counter's points or buckets covering part of [from, to], with the one before the first of
   them, so the growth into the first is counted. Never a gauge's: its reading before the span is
   not use within it."
  [pts from to]
  (let [[before in] (span-split pts from to)]
    (if before (into [before] in) in)))

(defn- covered-intervals
  "What memory series `pts` measured, as disjoint intervals in time order, each
   [start end memory-time covered-time bucket?]. A raw reading stands for the fast interval it ends, or
   back to the reading before it where that came at most `late-reading-ms` before it; a bucket
   for its width, holding its readings' memory-time and as many fast intervals as it folds
   readings — a bucket a late pass left a reading short and the next one a reading over still sum
   to their time. `pts` may be stitched from several tiers, so each interval is cut to begin where
   the one before it ended, its memory-time and covered time cut in the same proportion — no span
   is counted twice where one tier hands over to the next."
  [pts]
  (loop [[p & more] (sort-by #(if (bucket? %) (:t %) (- (:t %) fast-ms)) pts), prev nil, out []]
    (if-not p
      out
      (let [[a b] (if (bucket? p)
                    [(:t p) (p-end p)]
                    [(if (and prev (< prev (:t p)) (<= (- (:t p) prev) late-reading-ms)) prev (- (:t p) fast-ms)) (:t p)])
            a' (if prev (max a prev) a)]
        (if (<= b a')
          (recur more prev out)
          (let [f (/ (- b a') (double (- b a)))
                [mt ct] (if (bucket? p)
                          [(* fast-ms (:sum p)) (* fast-ms (:count p))]
                          [(* (:v p) (- b a)) (- b a)])]
            (recur more (max b (or prev b)) (conj out [a' b (* f mt) (* f ct) (bucket? p)]))))))))

(defn- seconds-words [ms] (if (< ms 120000) (str (Math/round (/ ms 1000.0)) " s") (minutes-words ms)))

(defn- shortfall-why
  "Why a figure over a span is partial, or nil: wherever any of the time its unit was live in the
   span is known to have gone unread — `missing` ms of `live`, beyond a millisecond's rounding — no
   `what` measured it, and it is never given as zero use. What a reading or bucket covers is said
   by `covered-intervals`, which absorbs a pass read a little late, so no tolerance is needed here."
  [missing live what]
  (when (> missing 1)
    (str "no " what " covers " (seconds-words missing) " of the " (seconds-words live)
         " it was live in this span")))

(defn- mem-coverage
  "What memory series `pts` measured while the unit was live inside [lo, hi] — the `live-spans` of
   its `lives`: {:mt memory-time :ct covered-time :why}, from `covered-intervals`, so no time is
   counted twice. A raw reading's interval is an assumption — the fast interval it ends, or back to
   the reading before it — so it is clipped to the live-and-in-span stretch of its OWN life, the
   one its time falls in: reaching back before the unit appeared, into a gap, or into an earlier
   life of a recreated scope, it neither adds memory that life never held nor covers its unread
   time; a reading no life holds covers nothing. A
   bucket holds only readings taken while the unit was live, so it is clipped to [lo, hi] alone
   (a no-op where the span is widened to the buckets its ends fall in) and never again to a life.
   :why from `shortfall-why`, the stretches' length against what covered them."
  [pts lo hi lives newest-pass]
  (let [spans (live-spans lives lo hi newest-pass)
        lives (if (seq lives) lives [[nil nil]])
        overlap (fn [a b a0 b0] (max 0 (- (min b b0) (max a a0))))
        ;; A raw interval ends at its reading's time: its own life is the one holding that time.
        own-span (fn [t] (some (fn [[a e :as life]]
                                 (when (and (or (nil? a) (<= a t)) (or (nil? e) (<= t e)))
                                   (or (first (live-spans [life] lo hi newest-pass)) [t t])))
                               lives))
        inside (fn [a b bucket?] (if bucket?
                                   (overlap a b lo hi)
                                   (if-let [[a0 b0] (own-span b)] (overlap a b a0 b0) 0)))
        [mt ct] (reduce (fn [[mt ct] [a b m c bucket?]]
                          (let [f (/ (inside a b bucket?) (double (- b a)))] [(+ mt (* f m)) (+ ct (* f c))]))
                        [0.0 0.0] (covered-intervals pts))
        live (reduce + 0 (for [[a b] spans] (- b a)))]
    {:mt mt :ct ct :why (shortfall-why (- live ct) live "memory reading")}))

(defn- mem-mean
  "The mean memory `pts` held over [lo, hi], as a Figure: what `mem-coverage` measured inside
   [lo, hi] over hi − lo, so what is summed and what it is divided by are one span. A unit absent
   for part of it counts nothing there, and the means of several units over one span sum to the
   mean of their total; partial where it was live and unread."
  [pts lo hi lives newest-pass]
  (let [{:keys [mt why]} (mem-coverage pts lo hi lives newest-pass)
        mean (/ mt (double (max 1 (- hi lo))))]
    (if why (partial-fig mean why) mean)))

(defn- life-increase
  "One life's share of a counter's growth over [from, to]: `pts` its readings, `[a b]` the life.
   The span is [from, to] widened to the whole of the bucket each end falls in, where the span's
   first or last reading is a bucket, since that bucket is counted whole; every decision here — its
   creation, its live time — reads that one widened span. Created in it — `a` in [lo, hi) — its
   counter counts from 0 at its creation, which came
   before its first reading even where both were recorded at one time, so every reading from
   `lo` on is counted from a 0 placed before them; otherwise from its reading before the span.
   A raw reading taken after `to` is never counted (`span-split`). Where it holds no reading in
   the span, no :increase and the whole of its live stretch in the span as :missing, so its
   unread time is still counted against what the other lives measured; nil where it was never
   live in the span."
  [pts [a b] from to newest-pass]
  (let [split (span-split pts from to)
        ;; The span the growth is counted over: [from, to] widened to the whole of the bucket each
        ;; end falls in, which is counted whole — so a creation inside either bucket is in it.
        lo (if-let [p (first (second split))] (if (bucket? p) (min from (:t p)) from) from)
        hi (if-let [p (peek (second split))] (if (bucket? p) (max to (p-end p)) to) to)
        created? (and a (<= lo a) (< a hi))
        [before in] (if created? [nil (second (span-split pts (dec lo) to))] split)]
    (if-not (seq in)
      (when-let [[lf lt] (first (live-spans [[a b]] lo hi newest-pass))]
        {:missing (- lt lf) :live (- lt lf)})
      (let [[lf lt] (or (first (live-spans [[a b]] lo hi newest-pass)) [lo lo])
            ps (cond created? (into [{:t (min a (dec (:t (first in)))) :v 0}] in)
                     before (into [before] in)
                     :else in)
            {:keys [increase partial]} (series/increase ps)
            head (if (or before created?) 0 (max 0 (- (p-end (first in)) lf)))
            tail (max 0 (- lt (p-end (peek in))))]
        {:increase increase :partial partial :missing (+ head tail) :live (- lt lf)}))))

(defn- counter-increase
  "A counter's growth over [from, to] from its points or buckets `pts`: {:increase :partial :why},
   nil where none is read in the span. Each of the unit's `lives` is counted on its own
   (`life-increase`) from the readings taken in it and summed — a recorded recreation restarts
   the counter from 0 whether or not its first value falls below the last life's — and a unit
   with no recorded life is one life throughout. A bucket overlapping two lives is counted in
   neither; the older life's stretch it held reads as unread. :why from `shortfall-why` where a life's live
   stretch in the span reaches before its first reading (a bucket is read at its end) with
   nothing before it, or past its last, or where a life live in the span holds no reading in it."
  [pts from to lives newest-pass]
  (let [lives (if (seq lives) lives [[nil nil]])
        overlaps? (fn [[a b] p] (and (or (nil? a) (< a (p-end p))) (or (nil? b) (> b (:t p)))))
        ;; A raw reading is its life's by its time. A bucket is a life's only where no other
        ;; life overlaps it: one straddling a recreation keeps the newer life's last value, so
        ;; read as either life's it would count the newer one's growth twice or the older's wrong.
        mine? (fn [life p] (if (bucket? p)
                             (and (overlaps? life p) (= 1 (count (filter #(overlaps? % p) lives))))
                             (let [[a b] life] (and (or (nil? a) (>= (:t p) a)) (or (nil? b) (<= (:t p) b))))))
        in-life (fn [life] (filterv #(mine? life %) pts))
        parts (keep #(life-increase (in-life %) % from to newest-pass) lives)]
    (when (some :increase parts)
      {:increase (reduce + (keep :increase parts))
       :partial (boolean (some :partial parts))
       :why (shortfall-why (reduce + (map :missing parts)) (reduce + (map :live parts)) "reading of its counter")})))

(defn- window-increase
  "A counter's increase over the window [from, to] from its points as a Figure, through `g`."
  [pts g tier now partial-why from to lives newest-pass]
  (if-let [{:keys [increase partial why]} (counter-increase pts from to lives newest-pass)]
    (let [whys (remove nil? [(when partial partial-why) why
                             (unaggregated-why tier now (some->> (seq pts) (map p-end) (apply max)))])]
      (if (seq whys) (partial-fig (g increase) (str/join "; " whys)) (g increase)))
    (unavailable "no reading in this window")))

(defn- current-life-start
  "Where a live unit's current life began, when an earlier life of the same scope name came before
   it: a reading taken before then — or a bucket starting before it, which may hold the earlier
   life's — is not a value it holds now. nil where it is not running or has only one life."
  [lives live?]
  (when (and live? (> (count lives) 1)) (first (peek lives))))

(defn- in-current-life [pts cur-a] (if cur-a (filterv #(>= (:t %) cur-a) pts) pts))

(defn- since-why [cur-a what] (str what " was not read since it appeared again at " (iso cur-a)))

(defn- unit-figures [unit {:keys [history series events-of tier now window-from window-bounds newest-pass]}]
  (let [h (fn [m] (get history [unit m nil] []))
        w (fn [m] (get series [unit m nil] []))
        {:keys [appeared vanished live? lives]} (events-of unit)
        ;; A reading shows the unit live at its own time: a first recorded life that begins after
        ;; a reading began no later than that reading — the events do not reach back as far as
        ;; the readings do. A bucket shows it only where the whole bucket ends by the recorded
        ;; appearance: its start bounds where its readings lie, not when the unit was created, so
        ;; one merely holding the appearance leaves the recorded boundary where it is.
        a0 (ffirst lives)
        earliest (some->> (for [read [h w]
                                m [:unit/mem-bytes :unit/mem-peak-bytes :unit/cpu-usec :unit/io-read-bytes :unit/io-write-bytes]
                                :let [p (first (read m))]
                                :when (and p a0 (if (bucket? p) (<= (p-end p) a0) (< (:t p) a0)))]
                            (:t p))
                          seq (apply min))
        lives (if-let [[a b] (first lives)]
                (if (and a earliest (< earliest a)) (assoc lives 0 [earliest b]) lives)
                lives)
        live? (if (some? live?) live?
                  (boolean (some-> (peek (h :unit/mem-bytes)) p-end (> (- now (* 2 fast-ms))))))
        vanished (when-not live? vanished)
        mem (h :unit/mem-bytes)
        ;; Its memory now is read only from its current life: a recreated scope's readings from
        ;; an earlier life, or a bucket reaching back into one, are not what it holds now.
        cur-a (current-life-start lives live?)
        cur-mem (in-current-life mem cur-a)
        win-mem (w :unit/mem-bytes)
        owner (owner-of unit)]
    (cond-> {:unit unit :owner owner :live? live? :appeared appeared :vanished vanished :lives lives
             :mem-now (cond (not live?) (unavailable (str "not running" (when vanished (str " — it vanished at " (iso vanished)))))
                            (empty? mem) (unavailable "memory.current was never read")
                            (empty? cur-mem) (unavailable (since-why cur-a "memory.current"))
                            :else (now-figure cur-mem now "memory.current was never read"))
             :mem-peak (lifetime (h :unit/mem-peak-bytes) vanished identity "memory.peak was never read for it")
             :cpu-seconds (lifetime (h :unit/cpu-usec) vanished #(/ % 1e6) "cpu.stat was never read for it")
             :cpu-seconds-window (window-increase (w :unit/cpu-usec) #(/ % 1e6) tier now nil window-from (second window-bounds) lives newest-pass)
             :io-read (lifetime (h :unit/io-read-bytes) vanished identity "its I/O was never read" io-partial-why)
             :io-write (lifetime (h :unit/io-write-bytes) vanished identity "its I/O was never read" io-partial-why)
             :io-read-window (window-increase (w :unit/io-read-bytes) identity tier now io-partial-why window-from (second window-bounds) lives newest-pass)
             :io-write-window (window-increase (w :unit/io-write-bytes) identity tier now io-partial-why window-from (second window-bounds) lives newest-pass)
             :mem-mean-window (if (empty? win-mem)
                                (unavailable "no memory reading in this window")
                                (let [[lo hi] window-bounds
                                      m (mem-mean win-mem lo hi lives newest-pass)
                                      whys (remove nil? [(figure-why m)
                                                         (unaggregated-why tier now (some->> (seq win-mem) (map p-end) (apply max)))])]
                                  (if (seq whys)
                                    (partial-fig (figure-value m) (str/join "; " whys))
                                    m)))}
      (= :database (:lane owner))
      (assoc :connections (lifetime (in-current-life (h :pg/connections) cur-a) nil identity
                                    (if (and cur-a (seq (h :pg/connections))) (since-why cur-a "its connections") "its connections were never read"))
             :max-connections (lifetime (in-current-life (h :pg/max-connections) cur-a) nil identity
                                        (if (and cur-a (seq (h :pg/max-connections))) (since-why cur-a "its connection limit") "its connection limit was never read"))))))

(def ^:private jvm-metrics
  {:heap-used :jvm/heap-used-bytes :heap-capacity :jvm/heap-capacity-bytes
   :gc-seconds :jvm/gc-seconds :threads :jvm/threads :metaspace-used :jvm/metaspace-used-bytes})

(def ^:private db-metrics {:size :pg/db-size-bytes})

(defn- labelled-rows
  "One row per member running now — a JVM by its pid, a database by its name — each with the
   newest value of its own series for every metric in `metrics` (unavailable where its series
   holds none, or none since its unit appeared again — `current-life-start`), and its memory, CPU
   and I/O unavailable: those are its unit's. A member is running where its unit is in
   `live-units` and the newest pass that read any member of that unit read it too: a member of a
   stopped scope — a restarted service's old one included, which carries another scope name — or
   one that exited while its scope runs on has no row, since its last values are not current."
  [history metrics events-of live-units]
  (let [ms (set (vals metrics))
        newest (fn [ks] (some->> (seq (keep #(some-> (peek (get history %)) p-end) ks)) (apply max)))
        keys-of (group-by (fn [[u _ l]] [u l])
                          (for [[u m l :as k] (keys history) :when (and l (ms m) (live-units u))] k))
        member-at (update-vals keys-of newest)
        unit-at (reduce-kv (fn [acc [u _] at] (cond-> acc at (update u (fnil max at) at))) {} member-at)
        members (sort (for [[[u _ :as ul] at] member-at :when (and at (= at (unit-at u)))] ul))]
    (vec (for [[u l] members
               :let [{:keys [live? lives]} (events-of u)
                     cur-a (current-life-start lives live?)]]
           {:unit u :owner (owner-of u) :label l
            :figures (merge
                      (into {} (for [[k m] metrics
                                     :let [all (get history [u m l] [])]]
                                 [k (if-let [p (peek (in-current-life all cur-a))]
                                      (if (:partial p) (partial-fig (pv p) "the reading missed part of what it counts") (pv p))
                                      (unavailable (if (and cur-a (seq all))
                                                     (since-why cur-a (str "its " (subs (str m) 1)))
                                                     (str "no " (subs (str m) 1) " reading for this member"))))]))
                      (zipmap [:mem-now :mem-peak :cpu-seconds :io-read :io-write]
                              (repeat (unavailable member-why))))}))))

;; ── joins and rollups ────────────────────────────────────────────────────────

(defn- indexes [{:keys [workstreams loops runs]}]
  {:ws (into {} (map (juxt (juxt :project :ws-id) identity)) workstreams)
   :session (into {} (for [{:keys [project ws-id sessions]} workstreams, {:keys [name]} sessions]
                       [[project name] [project ws-id]]))
   :cwd (into {} (for [{:keys [project ws-id sessions]} workstreams, {:keys [cwd]} sessions :when cwd]
                   [(str (fs/normalize cwd)) [project ws-id]]))
   :loop (into {} (for [{:keys [run-id project ws-id]} loops :when ws-id] [run-id [project ws-id]]))
   :loop-status (into {} (map (juxt :run-id :status)) loops)
   :ws-turn (into {} (for [{:keys [project ws-id turns]} workstreams, {:keys [id status]} turns]
                       [[project ws-id id] status]))
   :run (into {} (map (juxt (juxt :project :id) identity)) runs)
   :run-turn (into {} (for [{:keys [project id turns]} runs, t turns] [[project id (:id t)] (:status t)]))})

(defn- ws-of
  "The workstream [project ws-id] an owner's unit is joined to, or nil."
  [owner idx]
  (case (:lane owner)
    :workstream-turn [(:project owner) (:ws-id owner)]
    (:runtime-service :database)
    (when-let [[p k] (runtime-of owner)]
      (when k (or (get-in idx [:session [p k]])
                  (when (get-in idx [:ws [p k]]) [p k]))))
    :review-loop (get-in idx [:loop (:loop owner)])
    :fukan-check (get-in idx [:cwd (str (fs/normalize (:worktree owner)))])
    ;; a Job's Enclosure is named for its launch key, <stream key>/<job>: a workstream's stream
    ;; key is <project>/<ws-id>
    :enclosure (when (and (= :job (:owner-kind owner)) (not (:truncated owner)))
                 (when-let [[_ p w] (re-matches #"([^/:]+)/(ws-[^/]+)/.+" (str (:owner-id owner)))]
                   [p w]))
    nil))

(defn- rollup [k ufs]
  {:key k
   :units (count ufs)
   :mem-now (sum-figs (map :mem-now (filter :live? ufs)) "none of its units is running")
   :largest-unit-peak (max-figs (map :mem-peak ufs) "no unit's memory.peak was read")
   :cpu-seconds (sum-figs (map :cpu-seconds ufs) "no unit's CPU was read")
   :io-read (sum-figs (map :io-read ufs) "no unit's I/O was read")
   :io-write (sum-figs (map :io-write ufs) "no unit's I/O was read")
   :mean-mem (sum-figs (map :mem-mean-window ufs) "no unit held memory in this window")})

(defn- began-words
  "When the store began, as exactly as `store-coverage` knows it."
  [store-from store-begun-by]
  (if (= store-from store-begun-by)
    (str "at " (iso store-from))
    (str "between " (iso store-from) " and " (iso store-begun-by))))

(defn- landed-rows [{:keys [history store-from store-begun-by newest-pass]} wss units-of]
  (let [series-of (group-by first (keys history))]
  (vec
   (for [{:keys [project ws-id title landings first-at]} wss
         [prev {:keys [at landed-as] :as l}] (map vector (cons nil landings) landings)
         :let [from (if prev (:at prev) (or first-at at))
               to at
               ufs (units-of [project ws-id])
               within (fn [u m] (span-points (get history [u m nil] []) from to))
               inside (fn [u m] (second (span-split (get history [u m nil] []) from to)))
               ;; What a span's memory coverage may read: every bucket starting by the landing
               ;; (whole), and no raw reading taken after it — one would cover time back into the span.
               by-landing (fn [u m] (filterv #(<= (:t %) to) (get history [u m nil] [])))
               begun? (and store-begun-by (< from store-begun-by))
               base {:project project :ws-id ws-id :title title :landed-as landed-as
                     :landing-title (:title l) :at at :from from :units (count ufs)
                     :disk (unavailable "directories are measured whole, not by owner")}]]
     (cond
       (nil? store-from)
       (merge base (zipmap [:cpu-seconds :io-read :io-write :largest-unit-peak :mean-mem]
                           (repeat (unavailable "the store holds no fast pass yet"))))

       (< to store-from)
       (merge base (zipmap [:cpu-seconds :io-read :io-write :largest-unit-peak :mean-mem]
                           (repeat (unavailable (str "it landed before the store began " (began-words store-from store-begun-by))))))

       :else
       (let [why (cond (< to store-begun-by)
                       (str "the store began " (began-words store-from store-begun-by)
                            ", and this span may end before its first pass; what it holds of the span is counted")
                       begun?
                       (str "the store began " (began-words store-from store-begun-by)
                            ", after this span began; use before it is not counted"))
             mark (fn [f] (if (and why (some? (figure-value f)))
                            (let [v (figure-value f) w (figure-why f)]
                              (partial-fig v (if w (str why "; " w) why)))
                            f))
             ;; A unit present in the span — any series of it holds a reading there, or its
             ;; lifecycle has it live through part of it — is a contributor even where a figure's
             ;; own series has no reading, so the total says it misses it.
             ran? (fn [{:keys [unit lives]}]
                    (or (some #(seq (second (span-split (get history %) from to))) (series-of unit))
                        (and (seq lives) (seq (live-spans lives from to newest-pass)))))
             incs (fn [m g none]
                    (sum-figs (keep (fn [{:keys [unit] :as uf}]
                                      (let [{:keys [increase partial why]}
                                            (counter-increase (get history [unit m nil] []) from to (:lives uf) newest-pass)
                                            whys (remove nil? [(when partial io-partial-why) why])]
                                        (cond increase (if (seq whys) (partial-fig (g increase) (str/join "; " whys)) (g increase))
                                              (ran? uf) (unavailable "no two readings of its counter in this span"))))
                                    ufs)
                              none))
             mems (keep (fn [{:keys [unit]}] (seq (inside unit :unit/mem-bytes))) ufs)
             grain (some #(some bucket? %) (concat mems (for [{:keys [unit]} ufs
                                                               m [:unit/cpu-usec :unit/io-read-bytes :unit/io-write-bytes]]
                                                           (within unit m))))
             ;; The span the memory readings counted: [from, to] widened to the whole of each bucket
             ;; an end falls in, the same for every unit so their means still sum.
             mem-buckets (filter bucket? (apply concat mems))
             lo (reduce min from (map :t mem-buckets))
             hi (reduce max to (map p-end mem-buckets))
             none "no unit of this workstream holds a reading in this span"]
         (cond-> (merge base
                        {:cpu-seconds (mark (incs :unit/cpu-usec #(/ % 1e6) none))
                         :io-read (mark (incs :unit/io-read-bytes identity none))
                         :io-write (mark (incs :unit/io-write-bytes identity none))
                         :largest-unit-peak (mark (max-figs (keep (fn [{:keys [unit] :as uf}]
                                                                (if-let [ps (seq (inside unit :unit/mem-bytes))]
                                                                  (let [peak (apply max (map #(if (bucket? %) (:max %) (:v %)) ps))
                                                                        {:keys [why]} (mem-coverage (by-landing unit :unit/mem-bytes)
                                                                                                    lo hi (:lives uf) newest-pass)]
                                                                    (if why (partial-fig peak why) peak))
                                                                  (when (ran? uf) (unavailable "no memory reading in this span"))))
                                                              ufs)
                                                        none))
                         :mean-mem (mark (sum-figs (keep (fn [{:keys [unit] :as uf}]
                                                           (if (seq (inside unit :unit/mem-bytes))
                                                             (mem-mean (by-landing unit :unit/mem-bytes) lo hi (:lives uf) newest-pass)
                                                             (when (ran? uf) (unavailable "no memory reading in this span"))))
                                                         ufs)
                                                   none))})
           grain (assoc :grain "read from buckets: use in the bucket each end of the span falls in is counted whole"))))))))

;; ── waste and saturation ─────────────────────────────────────────────────────

(defn- idle-section [fleet live-services]
  (cond
    (nil? fleet) {:unreadable "the fleet could not be read"}
    (not (:readable? fleet)) {:unreadable "not every activity probe answered, so nothing is offered as idle"}
    :else
    {:rows (vec (for [{:keys [instance-id project session runtime-bytes idle-ms candidate?]} (:rows fleet)
                      :when candidate?
                      :let [scopes (get live-services instance-id [])]]
                  {:instance-id instance-id :project project :session session :idle-ms idle-ms
                   :units (mapv :unit scopes)
                   :mem (sum-figs (map :mem-now scopes) "no live service scope of this runtime is in the store")
                   :repl-rss (if (number? runtime-bytes) runtime-bytes (unavailable "the fleet could not read its repl's RSS"))}))}))

(defn- live-sessions [fleet live-services]
  (if (nil? fleet)
    {:unreadable "the fleet could not be read"}
    {:rows (vec (for [{:keys [instance-id project session]} (:rows fleet)]
                  {:instance-id instance-id :project project :session session
                   :scopes (mapv #(select-keys % [:unit :mem-now]) (get live-services instance-id []))}))}))

(defn- failed-rows [ufs idx]
  (vec (for [{:keys [owner] :as uf} ufs
             :let [status (case (:lane owner)
                            :workstream-turn (get-in idx [:ws-turn [(:project owner) (:ws-id owner) (:turn owner)]])
                            :trigger-run (get-in idx [:run-turn [(:project owner) (:trigger-run owner) (:turn owner)]])
                            :review-loop (get-in idx [:loop-status (:loop owner)])
                            nil)
                   failed? (if (= :review-loop (:lane owner))
                             (failed-loop-statuses status)
                             (failed-turn-statuses status))]
             :when failed?]
         {:unit (:unit uf) :owner owner :status status
          :why (if (= :review-loop (:lane owner))
                 (str "its review loop ended " (name status))
                 (str "its turn " (name status)))
          :cpu-seconds (:cpu-seconds uf)})))

(defn- concurrency
  "The live run and agent scopes at each fast pass, as a step function of the lifecycle events —
   which change only at a fast pass, so the count at every pass is the count at the step before
   it: [time count] at the start of the window's coverage — the window's start, or the time the
   store's first pass is known to have been read by (`store-coverage`) where that is later — at each event that changes the count, and at the newest fast
   pass the history or the events hold. A scope that appeared before the window counts from its start. Empty
   where the store holds no pass in the window."
  [events store-begun-by newest-pass window-from run-unit?]
  (let [start (when store-begun-by (max window-from store-begun-by))]
    (if (or (nil? start) (nil? newest-pass) (< newest-pass start))
      []
      (let [step (fn [live {:keys [unit event]}]
                   (if (run-unit? unit) (if (= :appeared event) (conj live unit) (disj live unit)) live))
            es (sort-by :at events)
            [before in] (split-with #(<= (:at %) start) es)
            live0 (reduce step #{} before)
            out (loop [es (take-while #(<= (:at %) newest-pass) in) live live0 out [[start (count live0)]]]
                  (if-let [{:keys [at]} (first es)]
                    (let [[now later] (split-with #(= at (:at %)) es)
                          live' (reduce step live now)]
                      (recur later live' (if (= live live') out (conj out [at (count live')]))))
                    out))]
        (if (= newest-pass (first (peek out)))
          out
          (conj out [newest-pass (second (peek out))]))))))

(defn- trigger-waits [runs events window-from store-from store-begun-by]
  ;; A run has a scope per turn run — a resumed turn starts another — so each run's scopes are
  ;; read in order, each by its own events: the run began at its first scope's appearance and
  ;; ended at its last one's vanishing, once none is live.
  (let [scopes (reduce (fn [m {:keys [at unit event]}]
                         (let [o (owner-of unit)]
                           (if (= :trigger-run (:lane o))
                             (update-in m [[(:project o) (:trigger-run o)] unit]
                                        (fn [x] (cond-> (assoc (or x {}) :live? (= :appeared event) :last at)
                                                  (and (= :appeared event) (nil? (:appeared x))) (assoc :appeared at)
                                                  (= :vanished event) (assoc :vanished at))))
                             m)))
                       {} (sort-by :at events))
        run-span (fn [k]
                   (let [ss (vals (get scopes k))
                         live? (boolean (some :live? ss))]
                     {:appeared (some->> (seq (keep :appeared ss)) (apply min))
                      :vanished (when-not live? (some->> (seq (keep :vanished ss)) (apply max)))
                      :live? live?
                      :last (some->> (seq (map :last ss)) (apply max))}))]
    ;; A run fired before the window is in it where one of its scopes appeared or vanished in
    ;; it, or one is running still.
    {:rows (vec (for [{:keys [project id trigger fired-at status]} (sort-by :fired-at runs)
                      :let [{:keys [appeared vanished live? last]} (run-span [project id])]
                      :when (and fired-at
                                 (or (>= fired-at window-from)
                                     (and last (>= last window-from))
                                     live?))]
                  {:project project :id id :trigger trigger :status status :fired-at fired-at
                   :wait (cond appeared (/ (- appeared fired-at) 1000.0)
                               (nil? store-from) (unavailable "the store holds no fast pass yet")
                               (< fired-at store-from)
                               (unavailable (str "it fired before the store began " (began-words store-from store-begun-by)))
                               (< fired-at store-begun-by)
                               (unavailable (str "it fired as the store began, " (began-words store-from store-begun-by)
                                                 ": its scope may have appeared before the store's first pass"))
                               :else (unavailable "no scope of this run is in the store: it ran without one, or is still waiting"))
                   :run-time (cond (and appeared vanished (> vanished appeared)) (/ (- vanished appeared) 1000.0)
                                   live? (unavailable "its scope is still running")
                                   appeared (unavailable "its scope vanished as it appeared")
                                   :else (unavailable "no scope of this run is in the store"))}))}))

;; ── the model ────────────────────────────────────────────────────────────────

(defn- job-sections
  "What the Jobs and Session downs that ended in the window used, from their AccountingRows: per
   Pipeline — each JobType's — and per nearest owner, each row {:key :figures}; or why the rows
   could not be read [accounting-is-the-read]."
  [rows]
  (cond
    (nil? rows)        {:by-pipeline {:rows []} :by-owner {:rows []}}
    (:unreadable rows) {:by-pipeline rows :by-owner rows}
    :else
    (let [section (fn [f] {:rows (vec (for [[k fs] (sort-by (comp str key) (group-by f rows))]
                                        {:key k :figures (accounting/figures fs)}))})]
      {:by-pipeline (section #(get-in % [:row :type]))
       :by-owner    (section accounting/owner-of)})))

(defn ^{:malli/schema [:=> [:cat :MachineInput] :MachineModel]}
  model
  "The machine model of one window — a pure function of what `gather` read. The host now and over
   the window, with spikes and the lifecycle events beside them; every unit with its owner and
   figures, top consumers first; each running JVM and database by label; rollups per workstream, lane and
   stage; each landed change's cost; the idle-resident sessions and spend on failed or redone
   work; saturation; what could not be parsed; and the unattributed total. A section that needs
   nido's records is {:unreadable why} when they could not be read; the whole model is, when the
   store could not."
  [{:keys [now window tier store-from store-begun-by history series events records fleet gate] :as input}]
  (if (:unreadable input)
    {:unreadable (:unreadable input)}
    (let [records-ok? (not (:unreadable records))
          rec-unreadable {:unreadable (:unreadable records)}
          idx (if records-ok? (indexes records) {})
          lcs (lifecycles events)
          newest-pass (some->> (seq (concat (fast-pass-times history) (map :at events))) (apply max))
          ctx {:history history :series series :tier tier :now now :events-of #(get lcs % {})
               ;; The span the window's memory readings counted: the window itself over raw points;
               ;; over buckets, the buckets it holds — none starts before the window, and the newest
               ;; ends before its end — the same for every unit so their means still sum.
               :window-from (- now (get-in windows [window :span]))
               ;; Time after the newest fast pass no pass has read yet: never unread live time.
               :newest-pass newest-pass
               :window-bounds (let [bs (filter bucket? (apply concat (vals series)))]
                                (if (seq bs)
                                  [(reduce min (map :t bs)) (reduce max (map p-end bs))]
                                  [(- now (get-in windows [window :span])) now]))}
          ;; Every unit the store knows existed: any series of it, or a lifecycle event — a pass
          ;; that found a scope and could not read it records its appearance and no series.
          units (sort (distinct (filter cgroup-unit? (concat (map first (keys history))
                                                             (map first (keys series))
                                                             (keys lcs)))))
          ufs (mapv (fn [u] (let [uf (unit-figures u ctx)]
                              (assoc uf :workstream (when records-ok? (ws-of (:owner uf) idx)))))
                    units)
          by-ws (group-by :workstream (filter :workstream ufs))
          live-units (into #{} (comp (filter :live?) (map :unit)) ufs)
          live-services (group-by #(instance-of (:owner %))
                                  (filter #(and (:live? %) (= :runtime-service (:lane (:owner %)))) ufs))
          window-from (- now (get-in windows [window :span]))
          host (host-model input)
          unattributed-ufs (filter #(= :unattributed (:lane (:owner %))) ufs)]
      {:at now :window window :tier tier :store-from store-from :store-begun-by store-begun-by
       :host host
       :owners (vec (sort-by (juxt #(- (or (figure-value (:mem-now %)) -1))
                                   #(- (or (figure-value (:cpu-seconds-window %)) 0)))
                             ufs))
       :jvms (labelled-rows history jvm-metrics (:events-of ctx) live-units)
       :databases (labelled-rows history db-metrics (:events-of ctx) live-units)
       :rollups {:workstreams (if records-ok?
                                {:rows (vec (sort-by #(- (or (figure-value (:cpu-seconds %)) 0))
                                                     (for [[k us] by-ws
                                                           :let [ws (get-in idx [:ws k])]]
                                                       (assoc (rollup k us) :title (:title ws) :stage (:stage ws)))))}
                                rec-unreadable)
                 :lanes (vec (sort-by (comp str :key) (for [[lane us] (group-by (comp :lane :owner) ufs)] (rollup lane us))))
                 :stages (if records-ok?
                           {:rows (vec (sort-by (comp str :key)
                                                (for [[stage us] (group-by #(get-in idx [:ws (:workstream %) :stage] :unknown)
                                                                           (filter :workstream ufs))]
                                                  (rollup stage us))))}
                           rec-unreadable)}
       :landed (if records-ok?
                 {:rows (vec (sort-by #(- (:at %)) (landed-rows (assoc input :newest-pass newest-pass) (:workstreams records) #(get by-ws % []))))}
                 rec-unreadable)
       :live-sessions (live-sessions fleet live-services)
       :waste (let [failed (when records-ok? (failed-rows ufs idx))]
                {:idle (idle-section fleet live-services)
                 :failed-or-redone (if records-ok? {:rows failed} rec-unreadable)
                 :failed-or-redone-cpu (if records-ok?
                                         (if (seq failed)
                                           (sum-figs (map :cpu-seconds failed) "no failed scope's CPU was read")
                                           0)
                                         (unavailable (:unreadable records)))})
       :saturation {:cpu-busy (get-in host [:now :cpu-busy])
                    :load-per-core (get-in host [:now :load1-per-core])
                    :psi (select-keys (:now host) [:psi-cpu-some :psi-memory-some :psi-memory-full
                                                   :psi-io-some :psi-io-full])
                    :concurrency (concurrency events store-begun-by
                                              newest-pass
                                              window-from #(contains? run-lanes (:lane (owner-of %))))
                    :trigger-waits (if records-ok? (trigger-waits (:runs records) events window-from store-from store-begun-by) rec-unreadable)
                    :turn-queue-wait (unavailable "no turn records when it was asked for: the core stamps when a run starts, not when its turn was queued")
                    :admission-wait (unavailable "the memory admission gate keeps no history of who waited, or for how long")
                    :slot-occupancy (unavailable "nido declares no host-wide cap on concurrent runs, so there are no slots to occupy")}
       :malformed (vec (concat (:malformed input) (when records-ok? (:malformed records)) (:malformed fleet)))
       :gate gate
       :jobs (job-sections (:rows input))
       :unattributed {:units (count unattributed-ufs)
                      :mem-now (if (seq unattributed-ufs)
                                 (sum-figs (map :mem-now (filter :live? unattributed-ufs)) "no unattributed unit is running")
                                 (unavailable "no unit is unattributed"))
                      :cpu-seconds (if (seq unattributed-ufs)
                                     (sum-figs (map :cpu-seconds unattributed-ufs) "no unattributed unit's CPU was read")
                                     (unavailable "no unit is unattributed"))}})))
