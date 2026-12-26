(ns nido.test.relations
  "The relations nido derives, stepped over a log written here one command at a time, beside the same
   readings asked of the states whole: what every relation holds after each commit is what the reading
   says of the workstreams' states and ledgers as plain values, which this namespace asks and no
   relation's function does."
  (:require
   [clojure.edn :as edn]
   [clojure.set :as set]
   [clojure.string :as str]
   [nido.coordinator.reading.board :as board]
   [nido.coordinator.reading.card :as card]
   [nido.coordinator.reading.drain :as drain]
   [nido.coordinator.reading.entry :as entry]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.phase :as phase]
   [nido.coordinator.reading.pipeline :as pipeline]
   [nido.coordinator.reading.recovery :as recovery]
   [nido.coordinator.reading.schedule :as schedule]
   [nido.coordinator.reading.standing :as standing]
   [nido.coordinator.report :as report]
   [nido.core.answers :as answers]
   [nido.core.aspects :as aspects]
   [nido.core.derived :as derived]
   [nido.core.domain :as d]
   [nido.core.facts :as facts]
   [nido.core.fold :as fold]
   [nido.core.landing :as landing]
   [nido.core.vocab :as vocab]
   [nido.libraries.murmur.blob :as blob]
   [nido.libraries.murmur.engine :as engine]
   [nido.libraries.murmur.groups :as groups]
   [nido.libraries.murmur.log :as log]
   [nido.libraries.murmur.parse :as parse]
   [nido.libraries.murmur.store :as store]
   [nido.libraries.murmur.vocab :as mvocab]
   [nido.platform.clutch :as clutch])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(def home "The home the logs written here are under." "/home/n")

(def ^:private checked
  (delay (let [{:keys [ok] :as r} (mvocab/vocabulary vocab/declaration)]
           (or ok (throw (ex-info "the vocabulary is refused" r))))))

(defn- in-store
  "Call `(f e)` with an engine over `lg` that keeps what it lets go in a store of its own."
  [lg f]
  (let [dir (str (Files/createTempDirectory "relations" (make-array FileAttribute 0)))
        g   (groups/open-store (str dir "/groups.db"))]
    (try (f (:ok (store/cold-start {:log lg :vocab @checked :store g :policies {}})))
         (finally (groups/close-store! g)))))

(defn call-in-world
  "Call `(f w)` with a new world: an engine over an empty log, under the admission and the residency the
   core declares, bound to read as the core's derivation binds it."
  [f]
  (let [blobs (blob/memory)
        dir   (str (Files/createTempDirectory "relations" (make-array FileAttribute 0)))
        lg    (log/open (str dir "/log.db") @checked {:blobs blobs})
        svc   (parse/declare-readers! (parse/service 50000000) derived/entry-readers)
        fetch #(vocab/blob-value (blob/fetch blobs %))
        paths #(clutch/resolve-home-refs home %)]
    (binding [fold/*fetch* fetch
              aspects/*resolve* paths
              entry/*read* (fn [kind digest read-as] (parse/parsed svc kind digest #(read-as (paths (fetch digest)))))]
      (try
        (in-store lg #(f {:log lg :blobs blobs :parses svc :engine %
                          :states (atom {}) :contents (atom {}) :records (atom {}) :told (atom nil) :ctx (atom {}) :n (atom 0)}))
        (finally (log/close! lg))))))

(defn let-go!
  "Let stream `k` leave the engine's memory, where it is held there."
  [{e :engine} k]
  (let [{:keys [dir evicted]} (:state (engine/value e))]
    (when (and (contains? dir k) (not (contains? evicted k))) (engine/evict! e [k]))))

;; ── writing ──────────────────────────────────────────────────────────────────

(defn append
  "The command appending `entry` to a ledger, its kind its :format, or :review for a review's; written
   at `at` where it is given."
  [entry & [at]]
  {:at at :command :append-entry :entry entry :kind (if (= :fabric-review (:format entry)) :review (:format entry))})

(defn- as-sent [before {:keys [command entry at] :as c}]
  (if (and (= :append-entry command) entry)
    {:command :append-entry :after (d/latest-seq before) :content (if (string? entry) entry (pr-str entry))
     :row (cond-> {:kind (:kind c) :at (or at "2026-01-01T00:00:00Z") :ext (if (string? entry) "md" "edn")}
            (= :retraction (:format entry)) (assoc :retracts (get-in entry [:retracts :seq]))
            (= :generation (:format entry)) (assoc :recut (:recut entry)))}
    c))

(defn commit?
  "Decide `command` for stream `k`, commit what it wrote and step the engine over it. Answers whether it
   was admitted."
  [{:keys [log blobs states contents records told ctx n] e :engine} k command]
  (let [before (get @states k d/empty-state)
        tx     (inc @n)
        c      (as-sent before command)
        [state events refused] (d/step before (assoc c :now (* 1000 tx) :stream k))]
    (when-not (or refused (empty? events))
      (let [{ctx' :ctx rows :rows} (facts/translate @ctx k tx events #(blob/put! blobs (vocab/blob-bytes %)))
            r (do (log/append! log
                               (into [{:op :assert :rel :tx-meta :key [(str "c" tx)]
                                       :row {:cmd (str "c" tx) :tx tx :ws k :at (* 1000 tx)}}]
                                     (map-indexed (fn [i [rel row]]
                                                    {:op :assert :rel rel :key [k tx i]
                                                     :row (assoc row :ws k :tx tx :i i :f rel)}))
                                     rows))
                  (engine/step! e))]
        (when (:failed r) (throw (ex-info (str "a step failed: " (:failed r)) r)))
        (reset! ctx ctx') (reset! n tx) (reset! told (:ok r))
        (swap! states assoc k state)
        ;; one command may write more than one entry, so each is kept at its own seq
        (doseq [{:keys [event row content]} events :when (= :entry-appended event)]
          (swap! contents assoc [k (:seq row)] content))
        (doseq [{:keys [event record seq]} events :when (= :record-appended event)]
          (swap! records update k (fnil conj []) (assoc record :seq seq)))))
    (not refused)))

(defn commit!
  "`commit?` of each of `commands` for stream `k`, throwing at one the core refuses."
  [w k & commands]
  (doseq [c commands]
    (when-not (commit? w k c)
      (throw (ex-info (str "a command was refused: " (pr-str c)
                           (nth (d/step (get @(:states w) k d/empty-state)
                                        (assoc (as-sent (get @(:states w) k d/empty-state) c) :now 1 :stream k)) 2))
                      {:command c})))))

(defn rows
  "The rows the engine holds of relation `rel` whose attributes equal `where`."
  ([w rel] (rows w rel {}))
  ([w rel where] (vals (:ok (engine/read-rel (:engine w) rel where)))))

(defn told
  "What a subscriber of relation `rel` was told by the last commit: its delta, nil when nothing of it moved."
  [w rel]
  (some-> (get-in (last @(:told w)) [:deltas rel]) not-empty))

(defn state "The state of stream `k`." [w k] (get @(:states w) k))
(defn undeclared "The reads of an entry by a relation not declared to read one." [w] (:undeclared (parse/metrics (:parses w))))

;; ── the same, asked of the states whole ──────────────────────────────────────

(defn- live [w k] (let [st (state w k)] (when (and (:identity st) (not (:discarded? st))) st)))
(defn- split [k] (let [[p id] (str/split k #"/" 2)] [(keyword p) id]))

(defn ledger-of
  "Stream `k`'s ledger, each entry parsed from what was written; nil where it is no workstream."
  [{:keys [contents] :as w} k]
  (when-let [st (live w k)]
    (let [[project id] (split k)
          text #(some->> (get @contents [k %]) (clutch/resolve-home-refs home))
          read (fn [n]
                 (let [{:keys [kind at]} (some #(when (= n (:seq %)) %) (:ledger st))]
                   (try (some-> (report/parse-event kind (edn/read-string (text n))) (assoc :seq n :at at))
                        (catch Exception _ nil))))]
      (ledger/with-text (ledger/read-by project id (vec (:ledger st)) read) text))))

(defn- landed? [w k]
  (when-let [l (ledger-of w k)]
    (drain/landed? l)))

(defn slice-position
  "Where slice `k` stands, or nil when it is none."
  [w k]
  (when-let [l (ledger-of w k)]
    (when-let [{of-drain :drain plan :plan} (drain/slice-birth l)]
      (let [[project id] (split k)
            there #(str (name project) "/" %)]
        (drain/slice-position l {:units (answers/units (state w k))
                                 :drain (when-let [dl (ledger-of w (there of-drain))]
                                          (drain/said-of dl id (phase/opened-at (:entries l)) plan #(landed? w (there %))))})))))

(defn drain-placement
  "What places drain `k`, or nil when it is none."
  [w k]
  (when-let [l (ledger-of w k)] (when (standing/drain? l) (drain/drain-placement l))))

(defn standings
  "How each design of the current generation of `k` stands, by its seq."
  [w k]
  (when-let [l (ledger-of w k)]
    (into {} (for [{:keys [kind seq]} (ledger/current-span (:entries l)) :when (= :design kind)
                   :let [design (ledger/entry-at l :design seq)] :when design]
               [seq (standing/of-design l design)]))))

(defn- sessions [w k] (answers/unit-sessions (clutch/resolve-home-refs home (state w k))))

(defn- throws-or [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (if (= :unreadable-ledger (:reason (ex-data e))) :unreadable (throw e)))))

(defn status
  "The pipeline's status of `k`, :unreadable where its ledger cannot say, nil where it is no workstream."
  [w k]
  (when-let [l (ledger-of w k)]
    (throws-or #(pipeline/status l {:binding         (some-> (:binding (state w k)) (select-keys [:qa :landing]))
                                    :standings       (standings w k)
                                    :recipe-position (or (drain-placement w k)
                                                         (some->> (slice-position w k) (hash-map :position)))
                                    :sessions        (mapv :name (sessions w k))}))))

(defn open-slices
  "The slices drain `k` started that nothing closed."
  [w k]
  (when-let [l (ledger-of w k)]
    (for [{id :ws-id} (ledger/of-kind l :slice-started)
          :let [s (str (name (first (split k))) "/" id)
                c (some-> (ledger-of w s) standing/closure)]
          :when (and (or (nil? c) (= :between-phases (:outcome c))) (not (:closed? (state w s))))]
      s)))

(defn- progress [w project loop-id]
  (->> (get @(:records w) (str "loop:" (name project) "/" loop-id)) (filter #(= :progress (:kind %))) last :progress))

;; what the clutch's other streams say

(defn- streams-of
  "Each stream whose key starts with `prefix`, as [project the-rest state]."
  [w prefix]
  (for [[k st] @(:states w) :when (str/starts-with? k prefix)
        :let [[p id] (str/split (subs k (count prefix)) #"/" 2)]]
    [p id st]))

(defn- records-of [w k] (keep entry/record-read (get @(:records w) k)))

(defn- runs [w]
  (for [[p id st] (streams-of w "work:") :let [s (d/summary st)]]
    (assoc s :project p :id id :run (:unit-of-work s) :records (vec (records-of w (str "work:" p "/" id))))))

(defn- archived [w]
  (for [[p nm _] (streams-of w "journal:") :when (str/starts-with? nm "archive/")
        :let [rs (records-of w (str "journal:" p "/" nm)) {:keys [holder ref]} (:from (first rs))] :when holder]
    {:id holder :project p :status :done :run {:payload ref :fired-at (:at (first rs))} :records (vec rs)}))

(defn held-start?
  "Whether session `session` of `project` has a failed start held on a nido defect."
  [w project session]
  (let [journal (for [[p nm _] (streams-of w "journal:") :when (= "recovery" nm)
                      r (records-of w (str "journal:" p "/recovery"))] r)
        kind    (fn [k] (filter #(= k (:kind %)) journal))]
    (recovery/held-start?
     {:recoveries (recovery/recoveries {:runs (concat (archived w) (runs w)) :kept (kind :recovery-kept)
                                        :dismissed (into {} (map (juxt :recovery identity)) (kind :recovery-dismissed))})
      :failures   (kind :start-failure)
      :release    (:running-release (state w d/release-stream))}
     project session)))

(defn live-sessions
  "Every session that is up, as [project name]."
  [w]
  (into #{} (for [[p _ st] (streams-of w "session:") n (d/session-members-up st)] [p n])))

(defn- workstreams [w] (filter #(and (re-matches #"[^:/]+/.*" %) (live w %)) (keys @(:states w))))

(defn- queued
  "The change `k` has in the landing queue, with its place in the clutch's one queue."
  [w k]
  (when-let [q (:queued-landing (state w k))]
    (let [order (landing/queue (into {} (map (juxt identity #(state w %))) (workstreams w)))]
      (assoc q :position (inc (.indexOf ^java.util.List (mapv :ws order) k)) :of (count order)))))

(defn- redness [w project]
  (schedule/red project (get (:project-triggers (state w d/triggers-stream)) project)
                (filter #(= project (:project %)) (runs w))))

(defn red
  "The red scheduled triggers of `project`, nil where its trigger set is not known."
  [w project]
  (:red (redness w project)))

(defn- projects "Every project a workstream, a run or a trigger set is of." [w]
  (into (set (keys (:project-triggers (state w d/triggers-stream))))
        (concat (map #(first (str/split % #"/")) (workstreams w)) (map :project (runs w)))))

(defn- inputs
  "What the board's reading takes of workstream `k`, nil where it is no workstream."
  [w k]
  (when-let [l (ledger-of w k)]
    (let [[project id] (split k)
          st     (state w k)
          claim  (:review-claim st)]
      {:project project :record (assoc (:identity st) :id id :entries (vec (:ledger st))) :ledger l
       :sessions (sessions w k)
       :core (answers/of st) :core-settled (delay (answers/settled st))
       :status (delay (let [s (status w k)]
                        (if (= :unreadable s) (throw (ex-info "unreadable" {:reason :unreadable-ledger})) s)))
       :standing-of #(standing/of-design l %)
       ;; the newest thing noted of that very design, else nobody looked
       :claim-landing (fn [design]
                        (let [{:keys [design-seq] :as n} (set/rename-keys (:claim-on-main st) {:design :design-seq})]
                          (cond (nil? n) {:standing :not-looked}
                                (not= design design-seq) {:standing :not-looked}
                                :else (dissoc n :design-seq :looked-at))))
       :open-slice? (delay (boolean (and (standing/drain? l) (seq (open-slices w k)))))
       :claim (when claim
                (let [p (progress w project (:loop claim))]
                  (cond-> (assoc (dissoc claim :loop) :run-id (:loop claim)) p (assoc :progress p))))
       :queued (queued w k)
       :held-start? (boolean (some->> (:failed-start (answers/of (clutch/resolve-home-refs home st)))
                                      answers/unit-session-name (held-start? w (name project))))})))

(defn board-row
  "The board row of `k` with what goes beside it, :unreadable where its ledger cannot say."
  [w k]
  (when-let [in (inputs w k)]
    (throws-or #(let [{:keys [settled? finished?] :as e} (board/entry in)]
                  (assoc (select-keys e [:row :settled? :gate :wind])
                         :sessions (into #{} (map :name) (:sessions in)) :at-rest? (or settled? finished?))))))

(defn- card-of
  "The card `k` puts on Needs you: its row's, or its ask's where its ledger cannot be read."
  [w k]
  (let [r (board-row w k)] (if (= :unreadable r) (board/unread-gate (inputs w k)) (:gate r))))

(defn winding-down
  "The winding-down row of `k`, or nil."
  [w k]
  (let [row (board-row w k)]
    (when-let [wind (and (map? row) (:wind row))]
      (board/still-live wind (into #{} (keep (fn [[p n]] (when (= p (:project wind)) n))) (live-sessions w))))))

(defn gates
  "Every project's cards: its workstreams' and its red triggers'."
  [w]
  (into {} (for [p (into #{} (map #(first (str/split % #"/"))) (workstreams w))
                 :let [ks (filter #(= p (first (str/split % #"/"))) (workstreams w))
                       gs (concat (for [k ks :let [g (card-of w k)] :when g]
                                    ;; an ask's card stands at the gate, whatever stage its row is at
                                    (cond-> g (:core-ask g) (assoc :stage :awaiting-gate)))
                                  (map card/red-schedule-gate (red w p)))] :when (seq gs)]
             [p (set gs)])))

(defn rebases-owed
  "The rebases every open workstream's units owe onto the newest main anyone was told of."
  [w]
  (let [mains (reduce (fn [m [p main]] (if (> (:observed-at main) (get-in m [p :observed-at] -1)) (assoc m p main) m))
                      {} (mapcat (comp :mains val) @(:states w)))]
    (into #{} (for [k (keys @(:states w)) :let [st (live w k)] :when (and st (not (:closed? st)))
                    o (d/rebases-owed (assoc st :mains mains))]
                (assoc o :ws k)))))

;; ── the two beside each other ────────────────────────────────────────────────

(defn- one [w rel k] (first (rows w rel {:ws k})))
(defn- or-unreadable [row k] (if (:unreadable row) :unreadable (get row k)))

(def ^:private of-each
  "Of each workstream, by relation: what the engine holds, and what its state says."
  {:ledger-index  [(fn [w k] (mapv #(dissoc % :ws :content-digest) (sort-by :seq (rows w :ledger-index {:ws k}))))
                   (fn [w k] (vec (:ledger (state w k))))]
   :ws-closure    [#(:closure (one %1 :ws-closure %2)) #(some-> (ledger-of %1 %2) standing/closure)]
   :binding       [#(some-> (one %1 :binding %2) (select-keys [:qa :landing]))
                   #(some-> (:binding (state %1 %2)) (select-keys [:qa :landing]))]
   :standing      [(fn [w k] (into {} (map (juxt :design-seq :standing)) (rows w :standing {:ws k})))
                   #(or (standings %1 %2) {})]
   :slice-position [#(:position (one %1 :slice-position %2)) slice-position]
   :drain-position [#(some-> (one %1 :drain-position %2) (dissoc :ws)) drain-placement]
   :open-slice    [#(set (map :roster-slice (rows %1 :open-slice {:ws %2}))) #(set (open-slices %1 %2))]
   :pipeline      [#(or-unreadable (one %1 :pipeline %2) :status) status]
   :board-row     [#(or-unreadable (one %1 :board-row %2) :entry) board-row]
   :board         [#(or-unreadable (one %1 :board %2) :entry)
                   #(let [r (board-row %1 %2)] (when-not (= :done (get-in r [:row :stage])) r))]
   :winding-down  [#(:wind (one %1 :winding-down %2)) winding-down]})

(defn- started-sessions [w]
  (into #{} (for [[p nm _] (streams-of w "journal:") :when (= "recovery" nm)
                  r (records-of w (str "journal:" p "/recovery")) :when (and (= :start-failure (:kind r)) (:session r))]
              [(:project r) (:session r)])))

(def ^:private of-all
  "Of the whole clutch, by relation: what the engine holds, and what the states say."
  {:rebases-owed  [#(set (rows % :rebases-owed)) rebases-owed]
   :live-session  [#(into #{} (map (juxt :project :name)) (rows % :live-session)) live-sessions]
   :held-start    [#(into #{} (map (juxt :project :session)) (rows % :held-start))
                   (fn [w] (into #{} (filter (fn [[p s]] (held-start? w p s))) (started-sessions w)))]
   :red-schedule  [(fn [w] (into {} (map (fn [[p rs]] [p (mapv :red (sort-by :nth rs))])) (group-by :project (rows w :red-schedule))))
                   (fn [w] (into {} (for [p (keys (:project-triggers (state w d/triggers-stream))) :let [r (seq (red w p))] :when r] [p (vec r)])))]
   ;; a project whose trigger set nobody recorded: not known to have none red, its other cards standing
   :red-unknown   [(fn [w] (apply disj (projects w) (map :project (rows w :triggers))))
                   (fn [w] (into #{} (filter #(:unknown (redness w %))) (projects w)))]
   :project-gate  [(fn [w] (into {} (map (fn [[p rs]] [p (set (map :gate rs))])) (group-by :project (rows w :project-gate)))) gates]
   :gate-tally    [(fn [w] (into {} (map (juxt (juxt :project :kind) :n)) (rows w :gate-tally)))
                   (fn [w] (into {} (for [[p gs] (gates w) [k xs] (group-by card/needs-kind gs)] [[p k] (count xs)])))]})

(defn differences
  "Every relation that says of some workstream, or of the clutch, another thing than the states do, those
   of `rels` where given."
  ([w] (differences w (concat (keys of-each) (keys of-all))))
  ([w rels]
   (vec (concat
         (for [[rel [held said]] (select-keys of-each rels)
               k (filter #(re-matches #"[^:/]+/.*" %) (keys @(:states w)))
               :let [a (held w k) b (said w k)] :when (not= a b)]
           {:rel rel :ws k :held a :said b})
         (for [[rel [held said]] (select-keys of-all rels)
               :let [a (held w) b (said w)] :when (not= a b)]
           {:rel rel :held a :said b})))))

;; ── histories ────────────────────────────────────────────────────────────────

(defn pick "One of `xs`, drawn by `rng`; nil of none." [^java.util.Random rng xs]
  (when (seq xs) (nth (vec xs) (.nextInt rng (count xs)))))

(defn a-walk
  "Commit `n` commands to `w`, each made by `(make rng w)`, which answers [stream command], drawn from
   `seed`; one the core refuses writes nothing. After each, `(check i)`; every few, a stream has left
   memory before it."
  [w seed n make check]
  (let [rng (java.util.Random. seed)]
    (dotimes [i n]
      (when (zero? (.nextInt rng 4)) (let-go! w (pick rng (sort (keys @(:states w))))))
      (let [[k c] (make rng w)]
        (when (and c (commit? w k c)) (check i))))))

(defn seqs "The seqs of stream `k`'s entries of `kinds`." [w k & kinds]
  (keep #(when ((set kinds) (:kind %)) (:seq %)) (:ledger (state w k))))

(defn born "The command that makes stream `project`'s workstream, bound to `binding`." [project binding]
  {:command :create-workstream :identity {:project (keyword project) :created-at "2026-01-01T00:00:00Z"} :binding binding})

(def baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "order totalling" :bounded-by "money on an order" :shape "one summing path"
   :model {:elements [{:id "agg" :sort :module :hides "the summing order" :interface "an order's total"}]
           :claims [{:id "c1" :about ["agg"] :statement "the aggregate is the only summing path"
                     :falsified-by "a second path that sums lines"
                     :evidence {:by :round} :read-at ["src/a.clj:1"]}]}
   :read ["src/a.clj"]})

(def design
  {:format :design :strata [] :summary "s" :shape "sh"
   :model {:elements [{:id "agg" :sort :module}]
           :claims [{:id "one-summing-path" :about ["agg"] :statement "one summing path"
                     :falsified-by "a second path that sums lines" :evidence {:by :round}}]}
   :standing {:relation :conforms} :baseline {:seq 2 :relation :within} :intent {:seq 1} :effort :S})

(defn review [status about]
  (merge {:format :fabric-review :status status :base "main" :rounds 1 :at-stake [] :live []
          :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0} about))

(defn- maybe-superseding [rng entry olds]
  (if-let [o (when (< (.nextInt ^java.util.Random rng 3) 2) (pick rng olds))]
    (assoc entry :supersedes {:seq o :why "moved"})
    entry))

(defn a-landing-step
  "A step of a landing as nido or GitHub's merge queue tells it: refused, asked again, handed over, and
   its PR added to the queue or removed from it. GitHub's times are drawn apart from the order the steps
   are written in, so an add or a removal may be recorded after a later one, or tell the same second."
  [rng]
  (let [pr (pick rng ["o/r#1" "o/r#1" "o/r#1" "o/r#2"])
        at (pick rng (range 10))
        by-github (fn [step] {:format :landing :step step :pr pr :event-id (str "e" (pick rng (range 1000)))
                              :event-at (str "2026-01-01T00:0" at ":00Z")})]
    (case (int (pick rng (range 8)))
      0       {:format :landing :step :refused :words "it conflicts"}
      1       {:format :landing :step :renewed}
      2       {:format :landing :step :submitted :pr pr :via :queue}
      (3 4)   (by-github :queued)
      (5 6 7) (cond-> (by-github :ejected) (even? at) (assoc :reason "failed_checks")))))

(defn a-choice
  "Where a person puts the work: the status of its ticket in Notion, or a stage chosen for it."
  [rng]
  (append (if (pos? (pick rng (range 3)))
            {:format :notion-status :page-id "p" :status (pick rng ["Done" "Done" "Review" "In progress" nil]) :by :poller}
            {:format :stage-set :stage (pick rng [:in-progress :done]) :by :person})))

(defn an-entry
  "A command appending to stream `k` an entry the stages of a workstream write, citing entries it holds."
  [rng w k]
  (let [at    (fn [& kinds] (pick rng (apply seqs w k kinds)))
        d     (at :design)
        entry (case (int (pick rng (range 22)))
                0  (maybe-superseding rng {:format :intent :goal "g" :done-when ["d"]} (seqs w k :intent))
                (1 2) (when-let [i (at :intent)]
                        (maybe-superseding rng (assoc baseline :intent {:seq i}) (seqs w k :baseline)))
                (3 4) (when-let [b (at :baseline)]
                        {:format :baseline-review :verdict (pick rng [:sufficient :sufficient :insufficient])
                         :baseline-seq b :reason "ok"})
                (5 6 7) (when-let [b (at :baseline)]
                          (maybe-superseding rng (assoc design :intent {:seq (at :intent)} :baseline {:seq b :relation :within})
                                             (seqs w k :design)))
                8  (when d {:format :design-decision :recommend :proceed :design-seq d :reason "r"
                            :checks [{:check :relation-honest :status :held :note "n"}] :asks "worth it?"})
                9  (when d {:format :design-cleared :design {:seq d}})
                10 (when d {:format :design-verdict :verdict :invalidated :round 1 :design-seq d :reason "it sums"
                            :invariants-broken [{:invariant "one summing path" :finding "it does not"}] :needs "redesign"})
                11 (when-let [n (at :baseline :intent :design)]
                     {:format :retraction :retracts {:seq n} :because "untrue" :evidence ["src/a.clj:1"]})
                12 (when-let [i (at :intent)]
                     {:format :generation :recut {:seq i} :words "w" :ids ["agg"] :base-rev "abc"})
                13 (when d {:format :implementation-completed :summary "s" :artifacts [] :design {:seq d}})
                14 (when d (review (pick rng [:converged :converged :agent]) {:design {:seq d}}))
                15 (when d {:format :pr-opened :url "https://x/1" :title "t" :design {:seq d}})
                16 {:format :blocker :summary "s" :needs "n?" :after "It resumes once you answer."}
                17 (when-let [b (at :blocker)] {:format :blocker-answered :blocker-seq b :summary "go"})
                18 (a-landing-step rng)
                19 {:format :closed :outcome (pick rng [:done :dismissed :between-phases]) :by :nido}
                20 {:format :reopened :stage :in-progress :by :person}
                21 (pick rng [{:format :activated :by :person} {:format :paused :by :person}
                              {:format :merged :pr "o/r#1" :url "u" :title "t"}]))]
    [k (some-> entry append)]))
