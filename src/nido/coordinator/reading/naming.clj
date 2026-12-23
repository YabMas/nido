(ns nido.coordinator.reading.naming
  "What a workstream is called and where it came from, read off its record: its label, the tag a
   person searches for, its followable links, its source and when it last moved. Pure over the record
   and the sessions the caller hands in."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.standing :as standing]))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  notion-ref
  "The workstream's :notion external-ref map, or nil."
  [ws]
  (some #(when (= :notion (:adapter %)) %) (:external-refs ws)))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  slack-ref
  "The workstream's :slack-message external-ref map, or nil."
  [ws]
  (some #(when (= :slack-message (:adapter %)) %) (:external-refs ws)))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  github-ref
  "The workstream's :github-issue external-ref map, or nil."
  [ws]
  (some #(when (= :github-issue (:adapter %)) %) (:external-refs ws)))

(def ^:private ref-adapter-order
  "Display order for external-ref adapters in the UI's links row. An adapter not
   listed here sorts last, in stored order."
  [:notion :github-issue :github :slack-message])

(def ^:private ref-adapter-labels
  "Human key each adapter renders under. Unlisted adapters fall back to their name."
  {:notion        "notion"
   :github-issue  "GitHub issue"
   :github        "PR"
   :slack-message "slack"})

(defn- ref-url
  "Followable URL for one external ref, or nil. A :notion ref persisted before
   :url was carried on the ref falls back to a URL built from its :page-id."
  [{:keys [adapter url page-id]}]
  (or (not-empty url)
      (when (and (= :notion adapter) (not-empty page-id))
        (str "https://www.notion.so/" (str/replace page-id "-" "")))))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:vector :map]]}
  ref-links
  "The workstream's followable external refs, display-ordered:
   [{:adapter :label :id :title :url} …]. A ref with no resolvable URL is dropped
   — there is nothing to follow. Pure and nil-safe; never returns nil."
  [ws]
  (let [rank      (into {} (map-indexed (fn [i a] [a i])) ref-adapter-order)
        last-rank (count ref-adapter-order)]
    (->> (:external-refs ws)
         (keep (fn [{:keys [adapter id title] :as ref}]
                 (when-let [url (ref-url ref)]
                   {:adapter adapter
                    :label   (get ref-adapter-labels adapter (name adapter))
                    :id      id
                    :title   (not-empty title)
                    :url     url})))
         ;; sort-by is stable, so same-rank refs keep their stored order
         (sort-by #(get rank (:adapter %) last-rank))
         vec)))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  ledger-ref
  "The external-ref whose :id keys the per-ticket ledger (`bb nido:ticket:*` :br):
   the :notion ref (BR-####) or the :slack-message ref (slack-<channel>-<ts>).
   Either is the key the triage skill writes its record under."
  [ws]
  (or (notion-ref ws) (slack-ref ws)))

(defn ^{:malli/schema [:=> [:cat :Workstream] :keyword]}
  ws-source
  "Source bucket of a workstream, classified from its record: :scratch when its
   ledger holds the birth entry of a one-off (scratch/birth!); :github when it
   carries a :github-issue ref (Phase 3); :slack when it carries a :slack-message
   ref; :drain and :slice when its ledger holds a drain's
   or a slice's birth entry — work nido coordinates, shown on its own page. Else :notion — the
   default/coordinator bucket, so a ref-less coordinator workstream is never
   dropped from every view."
  [ws]
  (cond
    (standing/drain? ws)                                          :drain
    (standing/slice? ws)                                          :slice
    (standing/born-scratch? ws)                                   :scratch
    (some #(= :github-issue (:adapter %)) (:external-refs ws))   :github
    (some #(= :slack-message (:adapter %)) (:external-refs ws))  :slack
    :else                                                         :notion))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] :string]}
  label
  "Display label for a workstream, resolved by fallback:
   1. the generated :title (see nido.coordinator.lane.titles) — one voice for every
      row, whatever its source; it may lag its basis until the next sweep
   2. the source's own title — Notion page, Slack message text, GitHub issue
      (the slack-<channel>-<ts> id is too noisy to show)
   3. the newest ledger entry recording the work's :title (when present and non-blank) — a
      close or a stage move is not what the work is
   4. a ticket id — Notion BR-####, GitHub repo#number
   5. a session name (`workstream/sessions`) — the name reads far better than the raw ws-id
   6. raw ws-id.
   A ticket id is never prefixed: the row carries it as :br-id."
  [ws sessions]
  (let [nref        (notion-ref ws)
        sref        (slack-ref ws)
        gref        (github-ref ws)
        entry-title (not-empty (some-> ws ledger/newest-record :title))
        sname       (some (comp not-empty :name) sessions)]
    (or (not-empty (get-in ws [:title :text]))
        (some (comp not-empty :title) [nref sref gref])
        entry-title
        (:id nref)
        (:id gref)
        sname
        (:id ws))))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] :string]}
  tag
  "The identifier a person searches for to find this workstream, shown under its
   generated title. The label is regenerated whenever its basis moves, so it is a
   poor thing to look for; this never changes for the life of the workstream:
     1. the ticket id — Notion BR-####, GitHub repo#number — what a ticket-driven
        workstream is known by everywhere else
     2. the session (= worktree) name of its first unit — what `cd`, the tab and
        `nido session:*` all go by. A later unit joins without renaming the work.
     3. the ws-id, which every workstream has.
   A Slack ref's slack-<channel>-<ts> id is skipped: nobody searches for it."
  [ws sessions]
  (or (:id (notion-ref ws))
      (:id (github-ref ws))
      (some (comp not-empty :name) sessions)
      (:id ws)))

(defn- timestamps [ws]
  (cons (:created-at ws) (map :at (:entries ws))))

(defn ^{:malli/schema [:=> [:cat :Workstream :any] [:maybe :string]]}
  last-activity
  "Latest ISO-8601 timestamp across the workstream's creation and its ledger entries. ISO strings
   sort lexically = chronologically. nil when nothing is present."
  [ws]
  ;; The greatest, found in one pass: sorting every row's timestamps was a fifth of a board read.
  (reduce (fn [a b] (if (or (nil? a) (and b (pos? (compare b a)))) b a))
          nil (timestamps ws)))
