(ns nido.coordinator.view.workstreams
  "Pure data layer for the TUI workstreams surface: reads a project's
   workstreams + their coordinator-sessions and formats display rows; where a
   row sits and what it is doing come from status (`nido.coordinator.work`). No charm dependencies — the TUI's update/view
   functions consume this. Replaces runs-view + tickets-view as the
   coordination overview."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.naming :as naming]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.workstream :as workstream]))

;; What a workstream is called and where it came from is read by `nido.coordinator.reading.naming`.

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  notion-ref
  "The workstream's :notion external-ref map, or nil (`reading.naming/notion-ref`)."
  [ws]
  (naming/notion-ref ws))

(def ^:private slack-ref
  "The workstream's :slack-message external-ref map, or nil (`reading.naming/slack-ref`)."
  naming/slack-ref)

(def ^:private github-ref
  "The workstream's :github-issue external-ref map, or nil (`reading.naming/github-ref`)."
  naming/github-ref)

(defn ^{:malli/schema [:=> [:cat :Workstream] [:vector :map]]}
  ref-links
  "The workstream's followable external refs, display-ordered (`reading.naming/ref-links`)."
  [ws]
  (naming/ref-links ws))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  ledger-ref
  "The external-ref whose :id keys the per-ticket ledger (`reading.naming/ledger-ref`)."
  [ws]
  (naming/ledger-ref ws))

(defn ^{:malli/schema [:=> [:cat :Workstream] :keyword]}
  ws-source
  "Source bucket of a workstream, classified from its record (`reading.naming/ws-source`)."
  [ws]
  (naming/ws-source ws))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] :string]}
  label
  "Display label for a workstream, resolved by fallback (`reading.naming/label`)."
  [ws sessions]
  (naming/label ws sessions))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] :string]}
  tag
  "The identifier a person searches for to find this workstream (`reading.naming/tag`)."
  [ws sessions]
  (naming/tag ws sessions))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] [:maybe :string]]}
  last-activity
  "Latest ISO-8601 timestamp across the workstream's creation and its ledger entries
   (`reading.naming/last-activity`)."
  [ws]
  (naming/last-activity ws))

(defn- machine-name? [s]
  (boolean (some->> s (re-find #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}"))))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] [:maybe :string]]}
  title-basis
  "The text a generated title summarises, or nil when there is nothing better
   than an id: the newest intent's goal — what the work is FOR, once anyone has
   said — else the source's own title (Notion page, Slack message, GitHub issue),
   else the newest ledger entry's :title, else a session name a person chose.

   A session name carrying a UUID is a machine's (review-analysis-design-loop-<uuid>):
   it names a run, not the work, and a title generated from it is invented.

   A ticket id is never part of it. The board shows the id beside the title, so
   a title that repeated it would say it twice."
  [ws sessions]
  (or (workstream/newest-goal ws)
      (some (comp not-empty :title) [(notion-ref ws) (slack-ref ws) (github-ref ws)])
      (not-empty (some-> ws workstream/newest-record :title))
      (some (comp not-empty :name) (remove #(machine-name? (:name %)) sessions))))

(defn- standing-design
  "The design whose plan governs the workstream (`standing/governing-design` — the one
   its gate opens under) when it stands — something let it be built (`:buildable?`) — or nil. Only a
   phased one is asked, so an unphased row pays no standing read: it has no progress
   whether or not its design stands."
  [project ws-id]
  (when-let [d (standing/governing-design project ws-id)]
    (when (and (seq (:phases d))
               (:buildable? (standing/of-design project ws-id d)))
      d)))

(defn ^{:malli/schema [:=> [:cat :project/id :Workstream] :WorkstreamRow]}
  workstream-row
  "One display row for a workstream: what it is and where it came from — label, links, source,
   priorities, activity, open findings. Where it sits on the board, whether it needs a person and
   what is underway are status's to answer, and the board adds them (`work/list-workstreams`)."
  [project ws]
  (let [sessions (workstream/sessions project (:id ws))]
    {:ws-id           (:id ws)
     :project         project
     :br-id           (:id (ledger-ref ws))
     ;; promote-id stays Notion-or-GitHub. A Slack inbox workstream IS promotable,
     ;; but its promote decisions (:triaging etc.) are reported br-independently,
     ;; so it needs no promote-id.
     :promote-id      (or (:id (notion-ref ws))
                          (some #(when (= :github-issue (:adapter %)) (:id %)) (:external-refs ws)))
     :label           (label ws sessions)
     :tag             (tag ws sessions)
     :links           (ref-links ws)
     :source          (ws-source ws)
     :priority        0
     :session-count   (count sessions)
     :last-activity   (last-activity ws)
     :facets          (:facets ws)
     ;; Standing's answer, read off the ledger — the one placement asks. Asked only of a ledger
     ;; holding a findings round that is not settled: nearly none are, a board reads thousands
     ;; of rows, and only the board draws the count, never on a settled row — while a settled
     ;; review's findings are the costliest ledgers to read.
     :open-findings   (if (and (some #(= :findings (:kind %)) (:entries ws))
                               (let [c (workstream/closure ws)]
                                 (or (nil? c) (= :between-phases (:outcome c)))))
                        (count (standing/open-findings project (:id ws)))
                        0)}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  phase-progress
  "Where workstream `ws-id` is in its standing design's phase plan, nil for an
   unphased one, one whose design no longer stands, or no workstream at all.

   Not part of `workstream-row`: it reads the design's standing, the costliest
   thing a row asks, and every row paid it — ~1000 rows per board refresh, nearly
   all of them in :done, which nothing draws."
  [project ws-id]
  (when-let [ws (workstream/read-ws project ws-id)]
    (phase/progress (standing-design project ws-id) (:entries ws))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :WorkstreamRow]]}
  workstream-rows
  "All display rows for a project: one per workstream."
  [project]
  (mapv #(workstream-row project %) (workstream/project-records project)))

(defn- by-newest
  "Newest-activity first. ISO strings sort lexically = chronologically; a nil
   :last-activity sorts last."
  [rows]
  (vec (sort-by :last-activity #(compare %2 %1) rows)))

(defn- by-severity
  "Highest priority (severity) first; ties broken by longest-waiting (oldest
   activity at top), so the queue reads by who has waited longest rather than by
   most-recently-touched."
  [rows]
  (vec (sort-by (juxt (comp - (fnil :priority 0)) #(or (:last-activity %) "")) rows)))

(def triage-in-flight-engagements
  "Engagement states that occupy a triage slot: waiting at the gate for you, or
   actively running. Everything else in the triage stage is queued backlog waiting
   for a free slot."
  #{:parked-at-gate :active})

(defn- triage-split
  "Split the triage band into the in-flight slots (parked/active — capped at the
   trigger's :max-in-flight) and the queued backlog (waiting for a slot). Both
   ordered highest-severity-first. The two are surfaced under separate headers so
   the in-flight count reflects the max-5 model instead of summing the backlog."
  [rows]
  (let [in-flight? #(contains? triage-in-flight-engagements (:engagement %))]
    {:in-flight (by-severity (filter in-flight? rows))
     :queued    (by-severity (remove in-flight? rows))}))

(defn ^{:malli/schema [:=> [:cat [:vector :WorkstreamRow]] :map]}
  grouped-by-stage
  "Partition rows by lifecycle stage for the two-surface board — Intake
   (:triage/:incoming/:dismissed) and Active (:in-progress/:shipping). :done and
   :ready are omitted: :done is done; :ready (triaged, awaiting pickup) is the
   backlog, which lives in Notion, not on the nido board.

   :dismissed needs no special-casing here — work/to-spine has already stamped
   the stage, so a plain group-by collects the band for every origin.

   Every band but :triage is newest-activity first and nothing else: a row
   waiting on a person does not rise above fresher work. :needs-you is shown
   on the row and is what the gate inbox lists, so sorting on it too would let
   a long-parked row outrank work started minutes ago."
  [rows]
  (let [by (group-by :stage rows)]
    {:incoming    (by-newest (:incoming by []))
     :awaiting-gate (by-newest (:awaiting-gate by []))
     :in-progress (by-newest (:in-progress by []))
     :shipping    (by-newest (:shipping by []))
     :triage      (triage-split (:triage by []))
     :dismissed   (by-newest (:dismissed by []))}))

(def ^:private live-engagements
  "Engagement states where a session is present/working/awaiting you — the
   'active' band of the Scratch view. :idle and :settled fall to the idle band."
  #{:active :parked-at-gate :queued})

(defn ^{:malli/schema [:=> [:cat [:vector :WorkstreamRow]] :map]}
  grouped-by-engagement
  "Group scratch rows by liveness for the Scratch view (no lifecycle stage).
   {:active [...] :idle [...]}, each newest-activity first."
  [rows]
  (let [live? #(contains? live-engagements (:engagement %))]
    {:active (by-newest (filter live? rows))
     :idle   (by-newest (remove live? rows))}))

(def ^:private title-max 52)

(defn- truncate [s n]
  (if (> (count s) n) (str (subs s 0 n) "…") s))

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  engagement-substatus
  "Short per-item liveness tag shown next to the label inside a stage row."
  [eng]
  (case eng
    :parked-at-gate "parked"
    :active         "running"
    :queued         "queued"
    :stalled        "stalled"
    :idle           "idle"
    :settled        "done"
    "—"))

(defn ^{:malli/schema [:=> [:cat :WorkstreamRow] :string]}
  format-row
  "Display string for a stage-grouped row: `⏸ <label>   <substatus>` (the marker is two spaces
   when the row does not need you, whatever the category it is needed in)."
  [{:keys [label needs-you engagement]}]
  (format "%s%s   %s"
          (if needs-you "⏸ " "  ")
          (truncate (str label) title-max)
          (engagement-substatus engagement)))

(def ^:private claim-labels
  "What a held claim is CALLED. Phrased as what someone is doing rather than as
   the activity's name, because the reader of a board is asking what is happening
   and not which subsystem is running."
  {:diff-review    "reviewing the diff"
   :baseline-round "checking the baseline"
   :design-round   "deciding the design"})

(def ^:private claim-nouns
  "What a round of each claim kind is called in a progress line."
  {:diff-review    "review"
   :baseline-round "baseline"
   :design-round   "design"})

(def ^:private phase-labels
  "A running phase, as what the round is doing in it."
  {:reading "reading the fabric"
   :judge   "judging"
   :fix     "fixing"})

(defn- progress-label
  "`review round 2 · fixing · 3 items` — the round, the phase running in it, and how many items
   the round's reading routed to someone. The phase is left out between phases, the count before
   the round has routed anything."
  [kind {:keys [round phase findings]}]
  (str/join " · "
            (keep identity
                  [(str (get claim-nouns kind (some-> kind name)) " round " round)
                   (when phase (get phase-labels phase (name phase)))
                   (when findings (str findings " item" (when (not= 1 findings) "s")))])))

(def ^:private core-activity-labels
  "What the core doing each `activity` is called: as what is happening, not which part runs."
  {:working  "agent working"
   :waiting-memory "waiting for memory"
   :deciding "conductor deciding"
   :starting "starting session"})

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]}
  doing-label
  "One short phrase for what a workstream is doing, or nil when nothing is.

   Display only, and pure — the same string for every surface, which is what
   stops the board and the pane describing one workstream two ways. It renders
   the KIND rather than a generic `busy` on purpose: an absent label then reads
   as `none of the things that can say so are running` rather than as `nothing is
   running`, which is the honest reading while only the review loops take a claim.

   A claim carrying `:progress` (the newest :progress record its review's loop stream holds,
   `nido.review.implementation/review!`'s) reads as where its round has got —
   `review round 2 · fixing · 3 items` — and one without falls back to the kind's name.

   An unrecognised kind prints its own name rather than vanishing — a claim
   written by a newer nido should degrade to something a person can act on."
  [{:keys [source kind phase progress activity rebase?]}]
  (case source
    :core    (if (and rebase? (= :working activity))
               "rebasing onto main"
               (get core-activity-labels activity (some-> activity name)))
    :claim   (if progress
               (progress-label kind progress)
               (or (claim-labels kind) (some-> kind name)))
    ;; A merge waiting its turn (`nido.coordinator.view.activity/merge-queued`): underway, not live.
    :merge   (str "merging" (when phase (str " · " (name phase))))
    nil))

(defn ^{:malli/schema [:=> [:cat :any :map] :string]}
  promote-result-message
  "Status-line string for a `promote/promote-workstream!` decision on `br`.
   `br` is the Notion BR-#### id, GitHub issue ref (e.g. \"o/r#42\"), or nil
   for a scratch/slack/ref-less workstream. Inbox→triage decisions
   (:triaging / :skip-not-inbox / :skip-no-trigger) are reported regardless of
   `br`; `:promote` confirms the start; every other refusal reads as why it
   wasn't started."
  [br decision]
  (case decision
    :triaging        "started triage"
    :skip-not-inbox  "already picked up — not in the queue anymore"
    :skip-no-trigger "can't start triage — its trigger is gone from triggers.edn"
    (if (nil? br)
      "nothing to promote on this workstream"
      (case decision
        :promote             (str "started " br " → in progress")
        :ticket-unreadable   (str "couldn't read " br " to put it on the ledger — try again")
        :name-held           (str br "'s session name belongs to another workstream")
        :skip-active         (str br " already promoted")
        :skip-completed      (str br " was skipped in triage — nothing to promote")
        :skip-no-record      (str br " has no triage record yet")
        :skip-untriaged      (str br " isn't triaged yet — not ready to pick up")
        :skip-not-promotable (str "nothing to promote on " br)
        (str "refused " br " — " (name decision))))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  format-session-row
  "Display string for a session row: `<name>  ·  <phase|human>  ·  <weight>  ·  <substrate>`."
  [{:keys [name phase weight substrate]}]
  (format "%s  ·  %s  ·  %s  ·  %s"
          name
          (if phase (clojure.core/name phase) "human")
          (clojure.core/name (or weight :?))
          (clojure.core/name (or substrate :?))))
