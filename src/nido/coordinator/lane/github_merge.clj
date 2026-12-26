(ns nido.coordinator.lane.github-merge
  "The consumer of a project's pull-request-merged events, which the :github source adapter
   delivers: react to each (close the matching workstream, append its terminal :merged ledger
   event, nudge its Notion ticket). No agent session is spawned — this is a direct state mutation,
   parallel to reclaim. It reads GitHub on no timer; its outbound Notion nudge is its own.

   Correlation is by the workstream's :github external-ref, stamped at
   PR-creation time by the prepare-draft-pr skill, AND by the branch the PR
   merged into — a ref match alone is not a landing (see `landed-on?`).
   Best-effort throughout."
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.lane.notion-sync :as notion-sync]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.workstream :as ws]
   [nido.github.react :as react]
   [nido.notion.client :as notion]))

(defn- warn [msg]
  (binding [*err* *err*]
    (.println ^java.io.PrintWriter *err* (str "WARN: " msg))))

(defn- pr-id [repo number] (str repo "#" number))

(def ^:private ball-holder-key
  "The people-property the reaction clears. A page whose database does not define
   it is not a project ticket — see `nudge-notion!`."
  (keyword "Ball Holder"))

(defn- nudge-notion!
  "Best-effort Notion reaction for a merged PR's ticket. `page-id` is resolved
   and checked by the CALLER — this guarded on it itself until 2026-09-01, which
   is how a workstream whose ref carried no page-id got a close, no ticket write,
   and no word about either.

   Every property is written in ONE update, so one property the page's database
   does not define fails the whole call. A workstream may carry a :notion ref to
   a page in a database that is not the project's ticket board — nido's own
   cross-project follow-up DB issues FU-# ids through this same adapter — and
   such a page has no Ball Holder at all. Writing it anyway turned the reaction
   into a rejected request whose only trace was the warn below, so a follow-up
   read as nudged and had not been. Skip what the page cannot hold: `props` may
   end up empty, and an empty `props` writes nothing, which is the right answer
   for a page there is nothing to say to."
  [page-id {:keys [notion-status remove-ball-holder]}]
  (try
    (if-let [token (notion/keychain-token)]
      (let [page  (when remove-ball-holder (notion/retrieve-page page-id token))
            props (cond-> {}
                    notion-status (assoc "Status" {:status {:name notion-status}})
                    (and remove-ball-holder page (not (:error page))
                         (contains? (:properties page) ball-holder-key))
                    (assoc "Ball Holder"
                           (react/people-without
                             (get (:properties page) ball-holder-key)
                             remove-ball-holder)))]
        (when (seq props)
          (let [res (notion/update-page-properties! page-id props token)]
            (when (:error res)
              (warn (str "github-merge: Notion write failed for " page-id " — " (pr-str res)))))))
      (warn (str "github-merge: no Notion token; skipping Notion nudge for " page-id)))
    (catch Throwable t
      (warn (str "github-merge: Notion nudge threw for " page-id " — " (.getMessage t))))))

(defn- find-ws-by-github-id
  "Workstream carrying a :github ref matching `id` case-insensitively. GitHub
   owner/repo slugs are case-insensitive, but find-by-ref compares exactly — so
   a slug cased differently in the stamped ref vs github.edn :repo would never
   correlate. Normalize both sides here."
  [project id]
  (let [target (str/lower-case id)]
    (->> (ws/project-records project)
         (some (fn [w]
                 (when (some #(and (= :github (:adapter %))
                                   (= target (some-> (:id %) str/lower-case)))
                             (:external-refs w))
                   w))))))

(defn- notion-ref [w]
  (some #(when (= :notion (:adapter %)) %) (:external-refs w)))

(defn- names-pr?
  "True when the trail record `r` is about the PR `id` at `url`: a :pr-opened for
   that URL, or an implementation listing the PR among its :artifacts. The id is
   compared case-insensitively, for the reason `find-ws-by-github-id` gives."
  [r id url]
  (or (and url (= url (:url r)))
      (some #(and (= :pr (:kind %))
                  (or (= (str/lower-case id) (some-> (:ref %) str/lower-case))
                      (and url (= url (:url %)))))
            (:artifacts r))))

(defn- merge-design
  "The design the merged PR was made under: what the newest record of its own
   work names — the :pr-opened for it, or an implementation listing it — else
   what the workstream's :pr-opened names, while no landing has followed it.

   The second is a stack's case, and the common one. A stack ships once, so its
   :pr-opened is filed for the BOTTOM layer's PR, while `/land` collapses the
   stack into its TOP PR and merges that — which nothing names until the
   implementation record lists it, often after this poll. The :pr-opened is the
   shipment's mark, so what it names is what the shipment was made under; once a
   :merged follows it, that shipment has landed and this is another.

   NOT the newest design, which is what the poll would see. It observes a landing
   minutes or days after the PR was opened, and a design appended in between is
   one the PR was never made under: citing it would record work done under D1 as
   shipping D2, which `reentry/trail-standing` then reads as D2 shipped.

   nil when nothing names a design for this shipment, and never the newest in its
   place: that is append order, which is exactly the attribution the citation
   exists to refuse. `record-merge!` says so rather than guessing."
  [project w id url]
  (let [shipment (->> (:entries w) (filter #(#{:pr-opened :merged} (:kind %))) last)]
    (or (->> (:entries w)
             (filter #(and (:under %) (#{:pr-opened :implementation-completed} (:kind %))))
             (filter #(names-pr? (ws/entry-at-seq project (:id w) (:seq %)) id url))
             last
             :under)
        (when (= :pr-opened (:kind shipment)) (:under shipment)))))

(defn- record-merge!
  "Append the landing's :merged to the workstream's ledger — once, BEFORE the close,
   and best-effort: a failure is warned about and swallowed, because nothing waits
   on the record. The close is the landing's record for the gate, and appending
   first is what keeps every :merged a landing writes ahead of the :phase-gate that
   opens the next phase. It is attempted once under the write key (`outbound-once!`):
   a dispatch of the same event again never writes two, nor retries one that failed.

   `d` is the design the merge is attributed to (`merge-design`). Skipped (loudly)
   on a ledger holding a design when nothing names the one the PR was made under —
   `record-pr-opened!`'s rule, for its reason: the append would refuse the record,
   and a citation guessed from append order is the thing it refuses."
  [project ws-id id {:keys [url title merged-at]} d]
  (try
    (if (and (nil? d) (ws/holds-design? (ws/read-ws project ws-id)))
      (warn (str "github-merge: merged PR " id " on " ws-id " names no :design —"
                 " neither its own records nor the shipment's :pr-opened cite one, and"
                 " append order is not evidence; skipping the :merged ledger event"))
      ;; Attempted once, under the write key: marked before the append, so a dispatch again
      ;; after a failed one — whose landing it re-enters past the close, maybe past a next
      ;; phase's :phase-gate — never makes it.
      (ws/outbound-once!
       (str "merged/" ws-id "/" id)
       #(ws/append-entry! project ws-id {:kind :merged}
                          (pr-str (cond-> {:format    :merged
                                           :pr        id
                                           :url       url
                                           :title     title
                                           :merged-at merged-at}
                                    d (assoc :design {:seq d}))))))
    (catch Throwable t
      (warn (str "github-merge: ledger append failed for " ws-id " (" id ") — " (.getMessage t)
                 "; the close still happens, and the landing goes unrecorded")))))

(defn- landing-design
  "The design whose plan decides how this merge closes the workstream: `d`, the
   :seq `merge-design` attributes the PR to, or nil when nothing does.

   Never the newest design. One appended after the PR opened is not the plan this
   landing is a phase of, and reading it would close the workstream under a phase
   the landing never belonged to — or :done, skipping the gate its own phase owes.

   Nor is the design's standing asked again here. It stood when the work was
   cleared to be built; a record appended since the PR opened can unseat it, and
   a design with no plan closes :done — so re-asking would let a later verdict
   deliver the ticket on a landing that is only the plan's first phase."
  [project w d]
  (some->> d (ws/entry-at-seq project (:id w))))

(def ^:private default-landing-base
  "The branch a merge must land on before it counts as shipped, when github.edn
   names none."
  "main")

(defn- landed-on?
  "True when `pr` merged into `base` — the ONLY merge that ships anything.

   Reads a positive signal, so it must block on absence: a `:base` we did not
   get back (an older `gh` without --json baseRefName, a stubbed poll) answers
   false and withholds the close. The alternative — treating a missing base as
   \"probably the default branch\" — disarms the guard on exactly the input it
   exists to catch, and the cost of the two directions is not symmetric. A
   withheld close leaves a shipped workstream sitting on the board, visible and
   one poll from correcting itself. A wrongful close is silent, terminal, and
   takes the ticket off every surface a human looks at."
  [pr base]
  (= base (:base pr)))

(defn- react-to-merge!
  "Correlate one merged PR to a workstream and react. Returns nil. `core`, when given, is where
   coordination lives: {:open? (fn [project ws-id]) :merged! (fn [project ws-id outcome])} — whether the
   core still holds the workstream open, and telling it the merge."
  [project on-merge base repo {:keys [number] :as pr} core]
  (let [id (pr-id repo number)
        w  (find-ws-by-github-id project id)]
    (cond
      (nil? w)      (warn (str "github-merge: merged PR " id " has no workstream; skipping"))
      ;; A workstream nothing holds open any more is not one this merge settles — unless this
      ;; event's own interrupted dispatch closed it (its outcome chosen under this write key):
      ;; then what it left undone, the Notion nudge among it, is completed below.
      (and (nil? (ws/chosen (:id w) :landing-outcome))
           (if core (not ((:open? core) project (:id w))) (ws/closure w))) nil
      ;; A stack merges its layers into each other while it is being restacked,
      ;; and every one of those is a genuine `merged` PR carrying a ref this
      ;; workstream stamped. Only the merge into `base` shipped anything. Warn
      ;; rather than pass over it quietly: the workstream stays open, which is
      ;; correct but indistinguishable from nothing having happened, and it was
      ;; a silent close on exactly this input that stranded BR-5559 for a week.
      (not (landed-on? pr base))
      (warn (str "github-merge: PR " id " merged into "
                 (or (:base pr) "<no base reported>") ", not " base
                 " — leaving workstream " (:id w) " open. A stack-internal merge"
                 " lands nothing on " base "."))
      :else (let [ref     (notion-ref w)
                  ;; A phase that is not the plan's last closes between phases,
                  ;; naming its plan, and delivers no ticket: the nudge is for the
                  ;; landing that ends the plan.
                  ;; Chosen once, the outcome with the design it is attributed to: a dispatch of
                  ;; this event again closes as this one decided, not as a ledger moved on since
                  ;; would decide — a next phase opened, or this dispatch's own :merged, which
                  ;; ends the shipment `merge-design` reads its :pr-opened fallback from.
                  [o ds]  (ws/chosen-targets
                           (:id w) :landing-outcome
                           #(let [d (merge-design project w id (:url pr))]
                              [(name (phase/landing-outcome (landing-design project w d) (:entries w)))
                               (pr-str d)]))
                  outcome (keyword o)
                  d       (some-> ds edn/read-string)]
              (record-merge! project (:id w) id pr d)
              ;; The core hears the merge before the ledger closes: a :between-phases close is
              ;; what lets `open-phase!` open the next phase's unit, so the units this merge
              ;; settles are chosen — and recorded under the write key — while none can be.
              (when core ((:merged! core) project (:id w) outcome))
              (ws/close! project (:id w) outcome (when (= :between-phases outcome) d))
              (if-let [page-id (when (= :done outcome) (notion-sync/ref-page-id ref))]
                (ws/outbound-once! (str "nudge/" page-id) #(nudge-notion! page-id on-merge))
                ;; No :notion ref at all (a GitHub-issue or Slack workstream)
                ;; means there is no ticket to nudge, and silence is right. A ref
                ;; we could not resolve is a gap: the workstream is now closed
                ;; while its ticket sits at its pre-merge status, and nobody is
                ;; told which of the two happened.
                (when (and ref (= :done outcome))
                  (warn (str "github-merge: workstream " (:id w) " carries a :notion ref ("
                             (:id ref) ") with no resolvable page-id — closed on " id
                             ", but the ticket was NOT nudged."))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :map :map [:? [:maybe :map]]] :any]}
  on-merged!
  "Consume one pull-request-merged event of `project` — `pr` its payload {:repo :number :url
   :title :merged-at :base}, `cfg` the project's github.edn — reacting to a merge that landed on
   the config's :base (default \"main\"): close its workstream, record the :merged, nudge its
   Notion ticket. A merge onto another branch is warned about and leaves the workstream open.

   It keeps no rule of its own against a repeat: the same event dispatched again is answered by
   the intake host's guard and the write key its writes are keyed by, and a pull request merges
   once. `core` is {:open? :merged!}, what `react-to-merge!` reads closure from and tells the
   merge to."
  [project {:keys [on-merge base] :as _cfg} pr & [core]]
  (react-to-merge! project on-merge (or base default-landing-base) (:repo pr) pr core)
  nil)

;; ── a landing's merge-queue steps ────────────────────────────────────────────

(defn- landing-pr
  "The number of the pull request on `repo` that workstream `w`'s current landing submitted: the PR
   its newest :landing :submitted names, when that entry was written after the workstream's newest
   :phase-gate and :reopened — an earlier landing's PR is never read again. nil when the current
   landing has submitted none, or one on another repo."
  [project repo w]
  (let [newest (fn [k] (->> (:entries w) (filter #(= k (:kind %))) (map :seq) (reduce max 0)))
        cut    (max (newest :phase-gate) (newest :reopened))
        sub    (->> (ws/entries-of project (:id w) :landing)
                    (filter #(and (= :submitted (:step %)) (> (:seq %) cut)))
                    last)
        prefix (str (str/lower-case repo) "#")
        id     (some-> (:pr sub) str/lower-case)]
    (when (and id (str/starts-with? id prefix))
      (parse-long (subs id (count prefix))))))

(defn ^{:malli/schema [:=> [:cat :project/id :string :any] [:sequential :int]]}
  landing-prs
  "The pull requests on `repo` whose merge queue the :github source reads for `project`: for every
   open workstream `landing?` reports, at this reading, as landing — holding the person's :merge
   grant — the PR its current landing submitted (`landing-pr`). `landing?` is
   `(fn [project ws-id])`; nothing is read without it."
  [project repo landing?]
  (if-not landing?
    []
    (->> (ws/project-records project {:open? true})
         (filter #(try (landing? project (:id %)) (catch Throwable _ false)))
         (keep #(landing-pr project repo %))
         distinct
         vec)))

(defn- merge-removal?
  "Whether a merge-queue removal is the PR's own merge leaving the queue, by the reason GitHub gives."
  [{:keys [reason]}]
  (= "merged" (some-> reason str/lower-case)))

(defn- submitted?
  "Whether one of workstream `w`'s landings submitted pull request `number` on `repo`: a
   :landing :submitted naming it, whatever phase or reopening has come since. Throws, naming the
   entry, where one of its :landing entries could not be read."
  [project repo number w]
  (let [id (str/lower-case (str repo "#" number))]
    (some #(and (= :submitted (:step %)) (= id (some-> (:pr %) str/lower-case)))
          (ws/every-entry-of project (:id w) :landing))))

(defn- landing-of
  "The workstreams one of whose landings submitted pull request `number` on `repo`, by id: the open
   ones, else — a merge having closed it before its queue steps were consumed — any. A step consumed
   after the workstream opened its next phase, or was reopened, still finds it. One whose landings
   could not be read is among them, its value what reading them threw: whether it submitted the PR
   is not known. The others' value is nil."
  [project repo number]
  (let [of   (fn [records]
               (into {} (keep (fn [w]
                                (try (when (submitted? project repo number w) [(:id w) nil])
                                     (catch Throwable t [(:id w) t]))))
                     records))
        open (of (ws/project-records project {:open? true}))]
    (if (some nil? (vals open))
      open
      (of (ws/project-records project)))))

(defn ^{:malli/schema [:=> [:cat :project/id :map [:? [:maybe :map]]] :any]}
  on-queue-step!
  "Consume one merge-queue-step event of `project` — `step` its payload {:repo :pr :number :step
   \"added\"|\"removed\" :queue-event :at (:reason)} — recording it on the workstream one of whose
   landings submitted that PR (`landing-of`): :queued for an add, :ejected for a removal whose reason
   is not the PR's merge — whether or not the PR has merged since, since an ejection followed by a
   merge is still an ejection. At most once per GitHub event id. Throws, once every other workstream
   has its step, where one's landings could not be read: the event is not consumed.

   An ejection is a refused landing that no unit turn's end reports, so on a workstream whose core
   holds the person's :merge grant — `core`'s :granted?, (fn [project ws-id]) — it also posts the
   workstream's conductor a notice keyed by GitHub's event id, through `core`'s :notice!,
   (fn [project ws-id key text]), which the core keeps once per key. With no `core`, the ledger
   alone is written."
  ([project step] (on-queue-step! project step nil))
  ([project {:keys [repo pr number step queue-event at reason] :as e} {:keys [granted? notice!]}]
   (when-not (and (= "removed" step) (merge-removal? e))
     (let [landings (landing-of project repo number)]
       (ws/try-each!
        (str pr "'s merge-queue step not recorded")
        (fn [ws-id]
          (some-> (landings ws-id) throw)
          (ws/append-entry-once! project ws-id {:kind :landing}
                                 (pr-str (cond-> {:format   :landing
                                                  :step     (if (= "added" step) :queued :ejected)
                                                  :pr       pr
                                                  :event-id queue-event
                                                  :event-at at}
                                           (and (= "removed" step) reason) (assoc :reason reason)))
                                 #(= queue-event (:event-id %)))
          (when (and (= "removed" step) granted? notice! (granted? project ws-id))
            (notice! project ws-id (str "landing-ejected/" queue-event)
                     (str "The merge queue removed " pr " without merging it"
                          (if (str/blank? (str reason)) "" (str " (GitHub: " reason ")"))
                          ". The person's Land stands: the landing is refused, and the recipe says how "
                          "to clear it and land again."))))
        (vec (keys landings)))))
   nil))
