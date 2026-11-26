(ns nido.coordinator.source.drain
  "The :drain source: polls a project's open drains, takes their census readings, and fires at
   most one thing per drain per poll.

   THE COUNTER'S OUTPUT IS TRUSTED HERE AND NOWHERE ELSE. A recipe's counter is a shell command
   run in the project's main checkout; what it prints is parsed once, by `read-counter`, into a
   `Reading` — {:remaining n :groups [{:group s :n k} …]} and, only where the counter reports
   them, :exempt [{:site s :why w} …], the sites it takes out of scope — and a reading that is not
   exactly that is a failure naming its cause — :counter-failed (it exited non-zero or could not run), :unreadable
   (it printed no EDN) or :invalid (EDN of another shape). A failure appends no :census.

   A reading is appended only when it differs from the drain's newest one under the same recipe,
   so a drain nobody has touched does not grow a census entry every poll; a new recipe always
   gets its first reading.

   It PLANS NOTHING. The coordinator plans; this source schedules what was planned: the oldest open
   plan whose rested-on slices stand as its plan asks (started, for :on-top; landed, for
   :after-landing), while fewer of the drain's slices are in flight than the source's cap. Or,
   when the census reading failed, that failure. Each fire is a broadcast like every source's,
   {:adapter :drain :id … :project :drain :what :start-slice|:census-failed …}, consumed by
   lane-drain; repeating a fire starts nothing twice, because a consumed plan starts no slice."
  (:require
   [babashka.process :as process]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.platform.project :as project]))

(def adapter
  "The external-ref adapter a drain's fires carry."
  :drain)

(def ^:private default-cap
  "How many of a drain's slices may be in flight — started and not landed — when the source config
   names no :max-in-flight."
  2)

(def ^:private counter-timeout-ms
  "How long a recipe's counter may run before its reading is a :counter-failed."
  (* 10 60 1000))

;; ── reading a counter ───────────────────────────────────────────────────────

(def Reading
  "One census reading as a counter's output is trusted: the count remaining, the counted groups,
   and — only where the counter reports them — the sites it exempts, each with why. A site is
   either counted or exempt, never both, and each exempt site is named once. A reading with no
   :exempt has reported no exemptions, which no reader takes for zero; an empty :exempt reports
   that none are exempt."
  [:map
   [:remaining nat-int?]
   [:groups [:vector [:map [:group [:string {:min 1}]] [:n nat-int?]]]]
   [:exempt {:optional true} [:vector [:map [:site [:string {:min 1}]] [:why [:string {:min 1}]]]]]])

(def ^:private reading-shape?
  (every-pred map?
              #(nat-int? (:remaining %))
              #(sequential? (:groups % []))
              #(every? (fn [g] (and (map? g) (string? (:group g)) (nat-int? (:n g)))) (:groups % []))))

(defn- non-blank? [x] (and (string? x) (not (str/blank? x))))

(defn- exempt-shape?
  "Whether reading `v`'s :exempt, when it has one, is a list of {:site :why} with both non-empty,
   each site named once and none of them counted in its groups."
  [v]
  (or (not (contains? v :exempt))
      (let [ex (:exempt v)]
        (and (sequential? ex)
             (every? #(and (map? %) (non-blank? (:site %)) (non-blank? (:why %))) ex)
             (apply distinct? nil (map :site ex))
             (not-any? (set (map :group (:groups v []))) (map :site ex))))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  read-counter
  "A counter's printed `out` as a Reading — {:remaining n :groups [...]} and, only where the
   counter printed one, :exempt [{:site s :why w} ...] — or {:failed cause} with cause :unreadable
   (not EDN) or :invalid (EDN that is not a Reading: an exempt entry without its site or why, a
   site exempt twice, or a site both exempt and counted). `:groups` may be left out and reads as
   []; an absent :exempt stays absent, never read as an empty list."
  [out]
  (let [v (try (edn/read-string (str out)) (catch Exception _ ::unreadable))]
    (cond
      (= ::unreadable v)   {:failed :unreadable}
      (and (reading-shape? v) (exempt-shape? v))
      (cond-> {:remaining (:remaining v) :groups (vec (:groups v []))}
        (contains? v :exempt) (assoc :exempt (mapv #(select-keys % [:site :why]) (:exempt v))))
      :else                {:failed :invalid})))

(defn- main-checkout
  "The directory the project's main checkout lives in, or nil."
  [project]
  (get-in (project/list-projects) [(name project) :directory]))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  run-counter
  "Run `command` in `dir` under bash and read what it printed: a reading, or {:failed cause} with
   :counter-failed when it could not run, exited non-zero or ran past the timeout."
  [dir command]
  (try
    (let [proc (process/process ["bash" "-lc" command] {:dir dir :out :string :err :string})
          done (deref proc counter-timeout-ms ::timeout)]
      (cond
        (= ::timeout done)         (do (process/destroy-tree proc) {:failed :counter-failed :detail "timed out"})
        (not (zero? (:exit done))) {:failed :counter-failed :detail (str "exit " (:exit done))}
        :else                      (read-counter (:out done))))
    (catch Exception e
      {:failed :counter-failed :detail (ex-message e)})))

(defn- landed-at
  "When slice workstream `slice-ws-id` landed — its first :merged, else its close done — or nil."
  [project slice-ws-id]
  (let [w (ws/read-ws project slice-ws-id)
        c (ws/closure w)]
    (some-> (or (:at (first (filter #(= :merged (:kind %)) (:entries w))))
                (when (= :done (:outcome c)) (:at c)))
            java.time.Instant/parse)))

(defn- landed-since?
  "Whether a slice of drain `w` landed at or after `census` was taken: the reading after it is a
   new observation, even one that reads the same."
  [project w census]
  (let [taken (java.time.Instant/parse (:at census))]
    (boolean (some #(when-let [at (landed-at project (:ws-id %))] (not (.isBefore at taken)))
                   (drain/slices w)))))

(defn ^{:malli/schema [:function [:=> [:cat :ProjectName :WorkstreamId] :any] [:=> [:cat :ProjectName :WorkstreamId :any] :any]]}
  take-census!
  "Run drain `ws-id`'s current recipe's counter against the project's main checkout and append the
   reading, citing the recipe — unless it reads the same as the newest under that recipe (its
   :remaining, :groups and :exempt, whether present included) and no slice of the drain has landed
   since that one was taken (`landed-since?`). `run`
   (default `run-counter`) is the injection seam a test substitutes. Answers {:census seq} for an
   appended reading, {:unchanged seq} for a repeated one, {:failed cause} for a failed one, and
   {:failed :no-recipe} for a drain with none."
  ([project ws-id] (take-census! project ws-id run-counter))
  ([project ws-id run]
   (let [w (ws/read-ws project ws-id)
         v (drain/version w)]
     (if-not v
       {:failed :no-recipe}
       (let [reading (run (main-checkout project) (get-in (drain/recipe w) [:recipe :counter :command]))
             newest  (drain/newest-census w)]
         (cond
           (:failed reading) reading
           (and newest (= (select-keys newest [:remaining :groups :exempt]) reading)
                (not (landed-since? project w newest)))
           {:unchanged (:seq newest)}
           :else {:census (drain/record-census! project ws-id (assoc reading :recipe v))}))))))

;; ── what a poll fires ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :ProjectName :any] :any]}
  landed?
  "Whether slice workstream `slice-ws-id` has landed: its ledger records a :merged, or it was
   closed done (`ws/stands-landed?`). What the source's scheduling, lane-drain's closing and the
   drains page read as landed."
  [project slice-ws-id]
  (boolean (ws/stands-landed? project slice-ws-id)))

(defn- in-flight
  "The drain's slices started and not landed, nor closed some other way."
  [project w]
  (filterv #(let [sw (ws/read-ws project (:ws-id %))]
              (and sw (not (landed? project (:ws-id %))) (nil? (ws/closure sw))))
           (drain/slices w)))

(defn- rests-satisfied?
  "Whether every plan `plan` rests on stands as its :start asks: started and not closed without
   landing, for :on-top; started and landed, for :after-landing."
  [project by-seq plan]
  (every? (fn [r]
            (when-let [slice (:slice (by-seq r))]
              (or (landed? project slice)
                  (and (= :on-top (:start plan))
                       (nil? (some-> (ws/read-ws project slice) ws/closure))))))
          (:rests-on plan)))

(defn- drain-states
  "Every drain source instance's last persisted poll, as `start-instance!` wrote it."
  []
  (into [] (keep #(when (str/starts-with? % "drain-")
                    (let [st (sst/read-state %)] (when (= :drain (:type st)) st))))
        (sst/list-state-hashes)))

(defn- configured-cap
  "The :max-in-flight of the drain source that polls drain `ws-id` of `project`, as its newest
   persisted poll carries its config; `default-cap` where it names none, or no source has polled
   the drain yet."
  [project ws-id]
  (or (->> (drain-states)
           (filter #(and (= (name project) (some-> % :source-config :project name))
                         (some (fn [r] (= ws-id (:drain r))) (:drains %))))
           (sort-by :last-polled-at)
           last :source-config :max-in-flight)
      default-cap))

(defn ^{:malli/schema [:=> [:cat :ProjectName :any :any] :any]}
  next-start
  "The open plan of drain `w` a slice should start from now, or nil: the oldest whose rested-on
   plans stand as it asks — started for :on-top, landed for :after-landing, so a plan resting on a
   withdrawn plan or on a slice closed without landing is never started — and whose start
   lane-drain has not refused (`drain/refused-plans` — a replacing plan is a new one), while fewer
   than `cap` of the drain's slices are in flight and the drain could start one at all
   (`drain/startable`). What the source starts, and what the drains surfaces say it would start.
   `cap` nil is the cap of the source that polls the drain (`configured-cap`)."
  [project w cap]
  (let [by-seq  (into {} (map (juxt :seq identity)) (drain/plans w))
        refused (drain/refused-plans w)]
    (when (< (count (in-flight project w)) (or cap (configured-cap project (:id w))))
      (first (filter #(and (nil? (drain/startable w (:seq %)))
                           (not (refused (:seq %)))
                           (rests-satisfied? project by-seq %))
                     (drain/open-plans w))))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :any]}
  open-drains
  "The ids of `project`'s drains that are not closed."
  [project]
  (into [] (comp (filter #(and (drain/drain? %) (nil? (ws/closure %)))) (map :id))
        (ws/project-records project {:open? true})))

(defn- fire-for
  "What one poll fires for drain `ws-id` given its census result `taken`: the census failure, when
   the reading failed; else the start of `next-start`'s plan; else nil."
  [project ws-id taken cap]
  (let [w (ws/read-ws project ws-id)]
    (cond
      (and (:failed taken) (not= :no-recipe (:failed taken)))
      {:adapter adapter :id (str ws-id "/census-failed/" (or (some-> (drain/newest-census w) :seq) 0))
       :project (name project) :drain ws-id :what :census-failed
       :cause (:failed taken) :detail (str (:detail taken))}

      :else
      (when-let [p (next-start project w cap)]
        {:adapter adapter :id (str ws-id "/start/" (:seq p))
         :project (name project) :drain ws-id :what :start-slice :plan (:seq p)}))))

(defn ^{:malli/schema [:function [:=> [:cat :any :any] :any] [:=> [:cat :any :any :any] :any]]}
  poll-once!
  "One poll over the project's open drains: take each one's census, fire at most one thing for
   it, and answer the state to persist. A drain whose poll throws is logged and skipped."
  ([source-config emit-fn] (poll-once! source-config emit-fn run-counter))
  ([source-config emit-fn run]
   (let [project (:project source-config)
         cap     (or (:max-in-flight source-config) default-cap)
         results (vec (for [d (open-drains project)]
                        (try
                          (let [taken (take-census! project d run)
                                fire  (fire-for project d taken cap)]
                            (when fire (emit-fn fire))
                            {:drain d :census taken :fired (:id fire)})
                          (catch Throwable t
                            (binding [*out* *err*]
                              (println (str "nido drain source: polling " d " failed — " (ex-message t))))
                            {:drain d :error (ex-message t)}))))]
     {:type             :drain
      :source-config    source-config
      :last-polled-at   (clock/now-iso)
      :last-poll-result :ok
      :drains           results})))

(defn- instance-key
  "The key a drain source instance keeps its running poll and its state file under: its type and
   its config-hash, since `config-hash` leaves :type out and another source type with the same
   project and poll would otherwise share the drain source's state file."
  [source-config]
  (str "drain-" (sources/config-hash source-config)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :any]}
  last-poll
  "When the source last read drain `ws-id`'s census and what that reading came to — {:at
   :outcome}, the outcome {:census seq}, {:unchanged seq} or {:failed cause} — read from the
   source instance's state; nil before any poll of it. A poll of the drain that threw reads as
   {:failed :poll-failed :detail message}."
  [project ws-id]
  (->> (drain-states)
       (filter #(= (name project) (some-> % :source-config :project name)))
       (keep (fn [st]
               (when-let [r (first (filter #(= ws-id (:drain %)) (:drains st)))]
                 {:at      (:last-polled-at st)
                  :outcome (if (:error r)
                             {:failed :poll-failed :detail (:error r)}
                             (:census r))})))
       (sort-by :at)
       last))

(defonce ^:private !running
  ;; instance-key → the future of that source's poll in progress. Kept by key, not per instance,
  ;; so an instance stopped and started again under the same config never overlaps its own poll.
  (atom {}))

(defn- start-instance!
  "A drain source instance. Its `:poll!` never blocks the daemon's tick on a counter: it starts
   the poll on a future of its own and returns, and while that poll is still running a `:poll!`
   starts nothing — so a slow counter delays only its own drains' next reading. `run` (default
   `run-counter`) is the seam a test substitutes."
  ([source-config emit-fn] (start-instance! source-config emit-fn run-counter))
  ([source-config emit-fn run]
   (let [hash (instance-key source-config)
         emit (fn [p] (emit-fn {:type :drain :source-config source-config :event-id (:id p) :payload p}))]
     {:poll! (fn []
               (when-not (some-> (get @!running hash) realized? not)
                 (swap! !running assoc hash
                        (future
                          (try
                            (sst/write-state! hash (poll-once! source-config emit run))
                            (catch Throwable t
                              (binding [*out* *err*]
                                (println (str "nido drain source: poll of " (name (:project source-config))
                                              " failed — " (ex-message t)))))))))
               nil)
      :stop! (fn [] nil)})))

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:type   :drain
    :schema [:map
             [:type          [:= :drain]]
             [:project       keyword?]
             [:poll          {:optional true} string?]
             [:max-in-flight {:optional true} pos-int?]]
    :events [:map [:adapter [:= adapter]] [:id string?] [:what [:enum :start-slice :census-failed]]]
    :start! start-instance!}))
