(ns nido.coordinator.lane.github-merge
  "Coordinator housekeeping: poll a project's GitHub repo for merged PRs and
   react (close the matching workstream, append its terminal :merged ledger
   event, nudge its Notion ticket) — and, for a workstream the core says is
   landing, record its PR's merge-queue steps as :landing entries. No agent
   session is spawned — this is a direct state mutation, parallel to reclaim.

   Correlation is by the workstream's :github external-ref, stamped at
   PR-creation time by the prepare-draft-pr skill, AND by the branch the PR
   merged into — a ref match alone is not a landing (see `landed-on?`).
   Best-effort throughout."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.source.state :as sstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.github.client :as gh]
   [nido.github.react :as react]
   [nido.notion.client :as notion]))

(defn- warn [msg]
  (binding [*err* *err*]
    (.println ^java.io.PrintWriter *err* (str "WARN: " msg))))

(defn- state-key [project] (str "github-" (name project)))

;; Half-open breaker: once tripped, suppress polling for this long, then allow
;; one probe poll — success clears it, failure re-arms the cooldown. Auth
;; failures need a human to re-auth `gh`, so this backs off (30m) instead of
;; hammering gh + warning every 5m poll, and self-heals once the token is fixed.
;; Mirrors the :notion-view source's breaker (nido.coordinator.source.notion).
(def ^:private breaker-cooldown-s (* 30 60))

(defn- cooldown-elapsed?
  "True if a tripped breaker is due for a half-open probe. Permissive when no
   :breaker-opened-at is recorded (legacy/hand-edited state) so the poller never
   stays dark forever."
  [state]
  (if-let [opened (:breaker-opened-at state)]
    (try
      (>= (.toSeconds (java.time.Duration/between
                        (java.time.Instant/parse opened)
                        (java.time.Instant/parse (clock/now-iso))))
          breaker-cooldown-s)
      (catch Exception _ true))
    true))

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

(defn- ref-page-id
  "The page-id to write a merge reaction to: the ref's stored :page-id, else the
   id carried in its :url.

   The URL fallback is load-bearing rather than belt-and-braces. A ref is stamped
   with a :page-id only when the spawning event's payload carried one, and the
   older spawn paths emitted just the BR-####; seven of brian's workstreams hold
   a :notion ref with a :url and no :page-id. Reading (:page-id ref) as the whole
   answer classified those as having no Notion ticket at all."
  [ref]
  (or (:page-id ref) (notion/extract-page-id (:url ref))))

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
   opens the next phase. Keyed on the PR, so a re-run completes an interrupted
   append and never writes two.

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
      (ws/append-entry-once! project ws-id {:kind :merged}
                             (pr-str (cond-> {:format    :merged
                                              :pr        id
                                              :url       url
                                              :title     title
                                              :merged-at merged-at}
                                       d (assoc :design {:seq d})))
                             #(= id (:pr %))))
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
   coordination lives: {:open? (fn [project ws-id]) :merged! (fn [project ws-id])} — whether the
   core still holds the workstream open, and telling it the merge."
  [project on-merge base repo {:keys [number] :as pr} core]
  (let [id (pr-id repo number)
        w  (find-ws-by-github-id project id)]
    (cond
      (nil? w)      (warn (str "github-merge: merged PR " id " has no workstream; skipping"))
      ;; Idempotent: a workstream already settled is left alone — settled as the core holds it.
      (if core (not ((:open? core) project (:id w))) (ws/closure w)) nil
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
                  d       (merge-design project w id (:url pr))
                  ;; A phase that is not the plan's last closes between phases,
                  ;; naming its plan, and delivers no ticket: the nudge is for the
                  ;; landing that ends the plan.
                  outcome (phase/landing-outcome (landing-design project w d) (:entries w))]
              (record-merge! project (:id w) id pr d)
              (ws/close! project (:id w) outcome (when (= :between-phases outcome) d))
              (when core ((:merged! core) project (:id w)))
              (if-let [page-id (when (= :done outcome) (ref-page-id ref))]
                (nudge-notion! page-id on-merge)
                ;; No :notion ref at all (a GitHub-issue or Slack workstream)
                ;; means there is no ticket to nudge, and silence is right. A ref
                ;; we could not resolve is a gap: the workstream is now closed
                ;; while its ticket sits at its pre-merge status, and nobody is
                ;; told which of the two happened.
                (when (and ref (= :done outcome))
                  (warn (str "github-merge: workstream " (:id w) " carries a :notion ref ("
                             (:id ref) ") with no resolvable page-id — closed on " id
                             ", but the ticket was NOT nudged."))))))))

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

(defn- record-step!
  "Append one queue step of a landing — once per GitHub event id."
  [project ws-id step]
  (ws/append-entry-once! project ws-id {:kind :landing} (pr-str step)
                         #(= (:event-id step) (:event-id %))))

(defn- merge-removal?
  "Whether a merge-queue removal is the PR's own merge leaving the queue, by the reason GitHub gives."
  [{:keys [reason]}]
  (= "merged" (some-> reason str/lower-case)))

(defn- record-queue-steps!
  "The landing steps GitHub's merge-queue timeline shows for the PR workstream `w`'s current
   landing submitted on `repo` (`landing-pr`): :queued for each add, :ejected for each removal
   whose reason is not the PR's merge — whether or not this read found it merged, since an
   ejection followed by a merge before the next poll is still an ejection."
  [project repo w]
  (when-let [n (landing-pr project repo w)]
    (let [id  (pr-id repo n)
          res (gh/merge-queue-timeline repo n)]
      (if (:error res)
        (warn (str "github-merge: merge-queue timeline of " id " unread — " (:error res) " " (:detail res)))
        (doseq [{:keys [type] :as e} (:events res)
                :when (or (= :added type) (not (merge-removal? e)))]
          (try
            (record-step! project (:id w)
                          (cond-> {:format   :landing
                                   :step     (if (= :added type) :queued :ejected)
                                   :pr       id
                                   :event-id (:id e)
                                   :event-at (:at e)}
                            (and (= :removed type) (:reason e)) (assoc :reason (:reason e))))
            (catch Throwable t
              (warn (str "github-merge: landing step of " id " unrecorded on " (:id w) " — " (.getMessage t))))))))))

(defn- observe-landings!
  "Record the merge-queue steps of every open workstream the core reports, at this poll, as
   landing — holding the person's :merge grant — for the PR its current landing submitted.
   `landing?` is that reading, `(fn [project ws-id])`; nothing is read without it. Writes nothing outside the ledger."
  [project repo landing?]
  (when landing?
    (doseq [w (ws/project-records project {:open? true})
            :when (and (not (ws/closure w))
                       (try (landing? project (:id w)) (catch Throwable _ false)))]
      (record-queue-steps! project repo w))))

(defn ^{:malli/schema [:=> [:cat :ProjectName :map] :any]}
  poll-and-react!
  "One poll for a project. Lists merged PRs, dedups against the snapshot
   (first poll seeds + reacts to nothing), reacts to genuinely-new merges that
   landed on the config's :base (default \"main\"), persists the new snapshot.

   The snapshot holds every merged PR the poll saw, INCLUDING the ones that
   landed somewhere other than :base. They are seen rather than reacted to, so
   a stack-internal merge is warned about exactly once instead of once per poll
   for as long as it stays in the repo's last fifty merges.

   Half-open breaker: an :auth failure (or ≥3 consecutive failures) opens it.
   While open the poll is SKIPPED — no `gh` call, no warning — until
   breaker-cooldown-s has elapsed since :breaker-opened-at, then exactly one
   probe runs: success clears the breaker, failure re-arms the cooldown. So a
   broken `gh` auth backs off to one retry per cooldown instead of warning every
   poll, and self-heals once the token is fixed.

   `core` is what `react-to-merge!` reads closure from and tells the merge to, and its
   `:landing?` which workstreams are landing, whose PRs' merge-queue steps the poll records
   (`observe-landings!`) — none, without it."
  [project {:keys [repo on-merge base]} & [core]]
  (let [k     (state-key project)
        prior (sstate/read-state k)]
    (when-not (and (= :open (:breaker prior)) (not (cooldown-elapsed? prior)))
      (let [res (gh/list-merged-prs repo)]
        (if (:error res)
          (let [auth? (= :auth (:error res))
                fails (inc (or (:consecutive-failures prior) 0))
                ;; open on auth, on crossing the threshold, or re-arm a failed
                ;; half-open probe (breaker was already open).
                open? (or auth? (>= fails 3) (= :open (:breaker prior)))]
            (sstate/write-state! k (merge (or prior {:type :github-merge :project project :reacted #{}})
                                          (cond-> {:consecutive-failures fails
                                                   :breaker (if open? :open (:breaker prior))}
                                            open? (assoc :breaker-opened-at (clock/now-iso)))))
            (warn (str "github-merge: gh poll failed for " project " — " (:error res))))
          (let [ids    (into #{} (map #(pr-id repo (:number %))) (:prs res))
                first? (nil? prior)
                seen   (or (:reacted prior) #{})]
            ;; Before the merges: a removal read now beside the merge it was is answered by the
            ;; same read's merged flag, and the merge then spends the grant this reads.
            (observe-landings! project repo (:landing? core))
            (when-not first?
              (doseq [pr (:prs res)
                      :when (not (contains? seen (pr-id repo (:number pr))))]
                (react-to-merge! project on-merge (or base default-landing-base) repo pr core)))
            ;; success clears the breaker (fresh map drops :breaker-opened-at).
            (sstate/write-state! k {:type :github-merge :project project
                                    :reacted ids :consecutive-failures 0 :breaker nil})))))
    nil))
