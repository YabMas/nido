(ns nido.core.aspects
  "A workstream's state cut into the parts its readings read, each a row of its own, so a fact that
   moves one part reaches the readings of that part alone.

   HIDES which facts can move what a reading reads, what of a state any reading reads, and where in it
   a path is kept.

   The stream fold (`nido.core.fold`) gives a stream its rows (`extract`): its :head, which every fact
   moves; a workstream (`live?`) its :view — all that any reading reads of its state, each path as the
   log keeps it; a Session its :up, the members of it that are up; a run that finished its :run. `aspects` makes the parts of the view, its paths
   resolved through `*resolve*`: the one place a path of a stream's state is resolved for a reading.

   Pure over what is bound to `*resolve*`."
  (:require [clojure.string :as str]
            [nido.core.answers :as answers]
            [nido.core.domain :as d]
            [nido.core.fold :as fold]
            [nido.core.streams :as streams]))

(def ^:dynamic *resolve*
  "A value the log keeps, every path in it as it is under this home. Bound by whoever steps or reads
   the relations; unbound, a view refuses to be cut."
  (fn [_] (throw (ex-info "a stream's paths were read with nothing bound to resolve them" {}))))

;; ── what a fact moves ────────────────────────────────────────────────────────

(def ^:private unread-families
  "The families whose facts move nothing a view holds: `d/evolve` folds them into nothing it holds (a
   record, a loop's end, a session going down, a chat's enclosure or conversation, a member, an
   operator's day, an upgrade the landings owe), or, for a ledger entry of any kind but
   `read-entry-kinds`, into the ledger alone, which no view holds."
  #{:record :loop-ended :session-down :chat-enclosure :chat-conversation :session-member
    :operator-day :ledger-entry :landing-upgrade})

(def ^:private read-entry-kinds
  "The kinds of ledger entry whose folding moves more than the ledger: a rebase and a failed one, and a
   landing's step, move units; a close, a reopening and a phase's gate move what the workstream was
   closed for."
  #{:rebased :rebase-failed :landing :closed :reopened :phase-gate})

(def ^:private up-families
  "The families whose facts move which members of a Session are up: who is one, its services' Jobs and
   its downs."
  #{:session-member :session-down :job :job-step :attempt})

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :any]]} touches
  "The stream fold's :touches: the rows of its stream the fact `r` can move, by its stream's kind and
   its family (`:f`)."
  [{:keys [ws f kind]}]
  (cond-> [[ws :head]]
    (case (streams/kind ws)
      :workstream (or (not (unread-families f)) (and (= :ledger-entry f) (read-entry-kinds kind)))
      false)
    (conj [ws :view])
    (and (= :session (streams/kind ws)) (up-families f))
    (conj [ws :up])
    (and (= :unit-of-work (streams/kind ws)) (not= :record f))
    (conj [ws :run])))

;; ── the view ─────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]} live?
  "Whether state `st` reads as a workstream: it holds an identity and was not discarded. Any other
   stream reads as none, and no reading answers for it."
  [st]
  (boolean (and (:identity st) (not (:discarded? st)))))

(def ^{:malli/schema [:vector :keyword]} view-keys
  "What the readings read of a workstream's state beside its Jobs. Its ledger is none of it: the
   entries are relations of their own."
  [:identity :units :grants :closed? :closed-as :operator-asks :inbox :conductor-stopped? :watches
   :review-claim :mains :claim-on-main :queued-landing])

(defn- viewed-job
  "Job `j` as a reading reads it: of its spec, which is most of what a state weighs, only whether it is
   a rebase, whether the core makes it, and whether it runs a command; of its launch, only which
   Attempt was."
  [j]
  (cond-> (select-keys j [:id :unit :owner :status :attempt :exited :machine :stuck :started
                          :ended-under-merge? :merge-occurrence])
    (:launch j)                               (assoc :launch (select-keys (:launch j) [:attempt]))
    (get-in j [:spec :rebase-onto])           (assoc :spec (select-keys (:spec j) [:rebase-onto :executor :job-type]))
    (= :command (get-in j [:spec :executor])) (assoc-in [:spec :executor] :command)))

(defn- opened-at
  "Where Job `j` falls among its stream's: the ordinal it was given when it opened, and for one opened
   before Jobs carried any, the number its id ends in."
  [j]
  [(or (:started j) 0) (or (some-> (re-find #"(\d+)$" (str (:id j))) second parse-long) 0)])

(defn- stop-of
  "The conductor turns among `jobs` that say why the conductor stopped: every one that failed or was
   cancelled since one last did neither, with how it ended, and that one."
  [jobs]
  (let [stopped? #(#{:failed :cancelled} (:status %))
        [run before] (->> jobs
                          (filter #(and (nil? (:unit %)) (nil? (:owner %))))
                          (sort-by opened-at)
                          reverse
                          (split-with stopped?))]
    (concat (map viewed-job (take 1 before))
            (map #(merge (viewed-job %) (select-keys % [:detail :ended-by])) run))))

(defn- viewed-jobs
  "The Jobs of `st` any reading's question about Jobs is answered by, by id, bounded by its units, what
   runs and the conductor's last stop and not by its history: every Job not ended, or whose Attempt's end
   is awaited; every one that ended under the :merge grant held now; the conductor's stop (`stop-of`);
   and of each unit its newest Job, its newest turn, and its newest that is no rebase."
  [st]
  (let [jobs   (vals (:jobs st))
        grant  (get-in st [:grants :merge :occurrence])
        newest (fn [js] (when (seq js) (apply max-key #(or (:started %) 0) (sort-by :id js))))
        kept   (concat
                (filter #(or (not (d/job-ended-statuses (:status %))) (d/attempt-awaited? %)) jobs)
                (filter #(and grant (:ended-under-merge? %) (= grant (:merge-occurrence %))) jobs)
                (for [[_ js] (group-by :unit (filter :unit jobs))
                      j [(newest js) (newest (remove d/core-rebase? js))
                         (newest (remove #(get-in % [:spec :rebase-onto]) js))]
                      :when j]
                  j))]
    (into {} (map (juxt :id identity)) (concat (map viewed-job kept) (stop-of jobs)))))

(defn- view
  "All that any reading reads of `st`, or nil while it is no workstream. Of its operator asks, which a
   state keeps once answered or withdrawn, those open."
  [st]
  (when (live? st)
    (cond-> (select-keys st view-keys)
      (:operator-asks st) (assoc :operator-asks (into {} (map (juxt :id identity)) (d/awaiting-person st)))
      (seq (:jobs st))    (assoc :jobs (viewed-jobs st)))))

(defn- project-of
  "The project of stream `k`, of a kind whose names start `<kind>:<project>/`."
  [k]
  (subs k (inc (str/index-of k ":")) (str/index-of k "/")))

(defn- finished-run
  "The run whose stream `k` is at `st`, once it finished: its status, what fired it and when, and of what
   it was started with and what it reported, its subject, its instant and its summary."
  [k st]
  (let [{:keys [status output] uow :unit-of-work} (d/summary st)]
    (when (#{:done :failed :cancelled} status)
      {:ws k :part :run :project (project-of k)
       :run (cond-> {:id (subs k (inc (str/index-of k "/"))) :status status
                     :run (assoc (select-keys uow [:trigger :fired-at])
                                 :payload (select-keys (:payload uow) [:subject :instant]))}
              (map? output) (assoc :output (select-keys output [:subject :summary])))})))

(defn- up
  "The names of the members of the Session whose stream `k` is at `st` that are up
   (`d/session-members-up`), with its project; nil while none is. One that never opened a Job, brought up
   before its services ran as Jobs, cannot say, and its serving members read as down."
  [k st]
  (when-let [names (seq (sort (d/session-members-up st)))]
    {:ws k :part :up :project (project-of k) :up (vec names)}))

(defn ^{:malli/schema [:=> [:cat :any :any] [:maybe :map]]} extract
  "The stream fold's :extract: the row of a stream at `part`, :head (`fold/head`), :view, :up or
   :run."
  [acc [ws part :as k]]
  (case part
    :head (assoc (fold/head acc k) :part :head)
    :view (when-let [v (view (fold/state acc))] {:ws ws :part :view :view v})
    :up   (up ws (fold/state acc))
    :run  (let [st (fold/state acc)] (when (:unit-of-work st) (finished-run ws st)))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} view?
  "Whether `row`, a row of the stream fold, is a workstream's view."
  [row]
  (= :view (:part row)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} closed-head?
  "Whether `row`, a row of the stream fold, is the head of a stream the core holds closed."
  [row]
  (boolean (and (= :head (:part row)) (:closed row))))

;; ── the sessions up ──────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} up?
  "Whether `row`, a row of the stream fold, is a Session's members up."
  [row]
  (= :up (:part row)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} members-up
  "`:session-up`: each member of a Session that is up, by its project and its name."
  [{:keys [ws]} {:keys [session]}]
  (for [{:keys [project up]} (vals session), n up] {:ws ws :project project :name n}))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} live-session
  "`:live-session`: that a session of a project is up, whichever of its Sessions holds it."
  [{:keys [project name]} {:keys [up]}]
  (when (seq up) [{:project project :name name}]))

;; ── the runs that finished ───────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} run?
  "Whether `row`, a row of the stream fold, is a run that finished."
  [row]
  (= :run (:part row)))

;; ── its aspects ──────────────────────────────────────────────────────────────

(defn- marked
  "Path `p` of a :path attribute, which the log keeps relative to the home it is under, in the form a
   path inside a value is kept in, which says it is one."
  [p]
  (cond (or (nil? p) (str/starts-with? p "/")) p
        (= "." p) {:home-relative ""}
        :else {:home-relative p}))

(defn- readable
  "View `v` with every path in it resolved: those a unit's session was recorded with, which are kept as
   plain strings, and every one that says itself it is one."
  [v]
  (*resolve* (update v :units update-vals
                     (fn [{:keys [session] :as u}]
                       (cond-> u
                         (:cwd session)      (update-in [:session :cwd] marked)
                         (:writable session) (update-in [:session :writable] #(mapv marked %)))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} aspects
  "The group function that cuts a workstream's view, a row of the stream fold, into its aspects, one
   row each; none for a stream that is no workstream, or for any other part of one:
     :live      that it is one
     :record    its :identity
     :sessions  its units' :sessions (`answers/unit-sessions`)
     :units     its :units as what is granted on them (`answers/units`)
     :core      what the core answers of it as it stands (:core, `answers/of`) and as it stands once its
                close reached the core (:settled), and the session whose failed start its card is about"
  [gkey {:keys [view]}]
  (when-let [v (some-> (first (filter view? (vals view))) :view readable)]
    (let [st (dissoc v :identity)]
      (map #(merge % gkey)
           [{:aspect :live}
            {:aspect :record :identity (:identity v)}
            {:aspect :sessions :sessions (answers/unit-sessions st)}
            {:aspect :units :units (answers/units st)}
            (let [core (answers/of st)]
              {:aspect :core :core core :settled (answers/settled st)
               :failed-session (some-> (:failed-start core) answers/unit-session-name)})]))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} live-aspect? "Whether `row` is the :live aspect." [row] (= :live (:aspect row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} record-aspect? "Whether `row` is the :record aspect." [row] (= :record (:aspect row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} sessions-aspect? "Whether `row` is the :sessions aspect." [row] (= :sessions (:aspect row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} units-aspect? "Whether `row` is the :units aspect." [row] (= :units (:aspect row)))
(defn ^{:malli/schema [:=> [:cat :map] :boolean]} core-aspect? "Whether `row` is the :core aspect." [row] (= :core (:aspect row)))
