(ns nido.coordinator.record.standing
  "Whether a record still holds, answered for a workstream the core holds.

   What standing IS — what unseats a design, a baseline or a goal, what clears one, what a findings
   round owes, where a choice of stage still holds, what a workstream's QA reads as — is derived by
   `nido.coordinator.reading.standing`, a pure reading of a ledger it is handed. Here that ledger
   is fetched: the workstream's index rows and the entries of the kinds the reading names
   (`reading/weighs`), each parsed through the read contract. Nothing is decided here and nothing is
   stored, so a reader through the core's derivation and one through here are told the same.

   Which design governs is read here too, the one reading every reader of it takes."
  (:require
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.standing :as reading]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.workstream :as ws]))

(defn- ledger-of
  "The ledger of record `w` (nil when there is no such workstream) as `reading` weighs it."
  [project ws-id w reading]
  (ledger/handed project ws-id (when w (vec (:entries w)))
                 (into {} (map (juxt identity #(entry/parsed-of w %))) (reading/weighs reading))))

(defn- whole-ledger-of
  "`ledger-of`, its parsed entries read off the workstream's whole ledger as the core holds it now
   rather than off `w`'s rows — for a caller holding a cut of the ledger, a record read before its
   last append, or no record at all, where the reading asks nothing of the rows."
  [project ws-id w reading]
  (ledger/handed project ws-id (when w (vec (:entries w)))
                 (into {} (map (juxt identity #(ws/entries-of project ws-id %))) (reading/weighs reading))))

(defn- read-ledger-of
  "The ledger of record `w`, each entry read as the reading asks for it."
  [project ws-id w]
  (ledger/read-by project ws-id (vec (:entries w)) #(entry/parsed w %)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any [:sequential :map] :map]
                       [:maybe [:map [:merged :int] [:surveyed :int]]]]}
  survey-predates-merge
  "Whether `baseline` describes the area as it stood before this workstream's own change landed, as
   {:merged m :surveyed n}, or nil (`reading/survey-predates-merge`): `m` the newest :merged on `w`,
   `n` the link of `baseline`'s :supersedes chain appended before it. `bls` is the workstream's
   parsed baselines, a link outside them read off the ledger."
  [project ws-id w bls baseline]
  (reading/survey-predates-merge
   (update-in (ledger-of project ws-id w :survey-predates-merge) [:parsed :baseline] into bls)
   baseline))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :Standing]}
  of-design
  "Whether `design` — a stamped :design record — stands, and what stops it: :decidable?,
   :buildable?, :cleared?, :decided?, the :premises it rests on and, when something stops it,
   :blocked (`reading/of-design`)."
  [project ws-id design]
  (reading/of-design (ledger-of project ws-id (ws/read-ws project ws-id) :of-design) design))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  governing-design
  "The design that governs the workstream, stamped as `ws/entry-at-seq` gives it — the one
   `generation/current-design` names over the current span — or nil when the span holds none.
   Every reader of the governing design takes it from here, from `governing` or, over a ledger it is
   handed, from `reading/governing-design`, never from the newest :design entry, which a paused
   plan or a re-cut makes a different answer."
  [project ws-id]
  (when-let [w (ws/read-ws project ws-id)]
    (reading/governing-design (read-ledger-of project ws-id w))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe [:map [:design :map] [:standing :Standing]]]]}
  governing
  "The governing design with its standing, or nil when none governs."
  [project ws-id]
  (when-let [d (governing-design project ws-id)]
    {:design d :standing (of-design project ws-id d)}))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int] [:maybe :map]]}
  proceeding-decision
  "The newest decision round naming design `design-seq`, stamped, when it lets the design proceed
   (`proceeding?`); nil when it does not or no round named it."
  [project ws-id design-seq]
  (reading/proceeding-decision (whole-ledger-of project ws-id nil :proceeding-decision) design-seq))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int] :boolean]}
  proceeding?
  "Whether the newest decision round naming design `design-seq` lets it proceed — a :proceed,
   or a sendback over the advisory check alone. The NEWEST, not any: a design told to proceed
   and later sent back against code that moved is sent back. False when no round named it."
  [project ws-id design-seq]
  (some? (proceeding-decision project ws-id design-seq)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :map]}
  of-baseline
  "Whether `baseline` — a stamped :baseline record — still stands, and whether a review found it
   sufficient: :verified?, :sufficient? and, when its goal moved or a retraction names it, :blocked
   (`reading/of-baseline`)."
  [project ws-id baseline]
  (reading/of-baseline (ledger-of project ws-id (ws/read-ws project ws-id) :of-baseline) baseline))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :map]}
  of-intent
  "Whether `intent` — a stamped :intent record — is still a goal work may rest on: {:live? true}
   unless a retraction names it, and then :blocked says so (`reading/of-intent`)."
  [project ws-id intent]
  (reading/of-intent (ledger-of project ws-id (ws/read-ws project ws-id) :of-intent) intent))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:set :string]]}
  open-findings
  "The ids of the newest findings round's items that no later :findings-resolved for that round
   names (`reading/open-findings`). Throws, :reason :unreadable-ledger, when a findings or resolution
   entry the index claims cannot be read."
  [project ws-id]
  (reading/open-findings (ledger-of project ws-id (ws/read-ws project ws-id) :open-findings)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] [:maybe :keyword]]}
  chosen-stage
  "The board stage a person or nido chose for the workstream, while that choice still says where
   the work is, else nil (`reading/chosen-stage`)."
  [project ws-id w]
  (reading/chosen-stage (ledger-of project ws-id w :chosen-stage)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] :boolean]}
  ever-chose?
  "Whether a person or nido ever chose `stage` for the workstream — a :stage-set or :reopened
   naming it, whatever came after. Where a choice still holds is `chosen-stage`; this is whether
   it was ever made, which is what tells work that was started once from work never started."
  [project ws-id stage]
  (reading/ever-chose? (ledger-of project ws-id (ws/read-ws project ws-id) :ever-chose?) stage))

(def verdict-kinds
  "The reports a person accepts or dismisses (`reading/verdict-kinds`)."
  reading/verdict-kinds)

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :int]}
  restored-at
  "The :seq of the newest :reopened that undid a dismissal, or 0 (`reading/restored-at`)."
  [project ws-id w]
  (reading/restored-at (ledger-of project ws-id w :restored-at)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] [:maybe :map]]}
  verdict
  "The newest verdict report on the workstream as `{:seq n :kind k :accepted? bool}`,
   `{:accepted? true}` for a ticket accepted as reported, or nil (`reading/verdict`)."
  [project ws-id w]
  (reading/verdict (whole-ledger-of project ws-id w :verdict)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  born-scratch?
  "Whether the workstream was born a one-off: its ledger holds the :scratch entry birth appends.
   A ref-less workstream without one — a described intent waiting for its agent — was not."
  [w]
  (boolean (some #(= :scratch (:kind %)) (:entries w))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  activated?
  "Whether nido's recipe runs on the workstream: the newer of its :activated and :deactivated
   entries is an :activated one. Until one is written, and again after a person deactivates it, a
   workstream is a plain one — nothing drives it and nothing is owed on it."
  [w]
  (= :activated (ws/activation w)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  paused?
  "Whether a person's pause stands on the workstream: a :paused entry with no :resumed after it."
  [w]
  (some? (ws/pause w)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  deactivated?
  "Whether a person took nido's recipe off the workstream: the newer of its :activated and
   :deactivated entries is a :deactivated one. Distinct from never activated — a deactivated
   workstream may hold designs the recipe wrote, and they no longer govern its landing."
  [w]
  (= :deactivated (ws/activation w)))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  person-started-at
  "When a person last started the workstream `w`, as the ISO instant its ledger stamped, or nil
   when no person ever did (`reading/person-started-at`)."
  [w]
  (reading/person-started-at (ledger-of (:project w) (:id w) w :person-started-at)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] [:maybe :map]]}
  newest-findings
  "The newest findings round filed on the workstream, as written, or nil when none was. Throws,
   :reason :unreadable-ledger, when the index claims a round that cannot be read."
  [project ws-id w]
  (reading/newest-findings (whole-ledger-of project ws-id w :newest-findings)))

;; ── QA: the plan the change is walked against, and what its walks say ───────────────────────

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  newest-build
  "The index row of the newest record of the change being built on `w`, or nil when nothing was
   built (`reading/newest-build`)."
  [w]
  (reading/newest-build (ledger/handed (:project w) (:id w) (:entries w) {})))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] [:maybe :map]]}
  qa-yardstick
  "What workstream `ws-id`'s QA plans cite and its QA reading counts them by, given its whole
   ledger `w`: for a drain slice its batch, {:batch {:plan p}} — the plan it was started from — so
   a newer recipe version, method under the same claim, withdraws nothing; for every other
   workstream its governing design, {:design {:seq n}}; nil when it has neither. A slice's yardstick
   is never a :design, and nothing is written on its ledger to make one: `governing-design` still
   reads its own ledger alone."
  [project ws-id w]
  (reading/qa-yardstick (read-ledger-of project ws-id w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any [:maybe :map] :any] :map]}
  qa*
  "The QA reading of workstream `ws-id`, given its current span `w`, its QA yardstick `yardstick`
   (`qa-yardstick`, or nil) and whether its project declares :qa — `declared?`, which the caller
   reads off the registry: {:state s :plan <seq> :surface :product|:none :walks [<seq> …]
   :earlier [<seq> …]}, as `reading/qa*` derives it."
  [project ws-id w yardstick declared?]
  (reading/qa* (whole-ledger-of project ws-id w :qa*) yardstick declared?))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :map]}
  qa
  "The QA reading of workstream `ws-id` as `qa*` answers it, reading the workstream's current
   span and QA yardstick itself; `declared?` is whether its project declares :qa."
  [project ws-id declared?]
  (let [whole (ws/read-ws project ws-id)
        w     (some-> whole (update :entries generation/current-span))]
    (qa* project ws-id (or w {:entries []}) (when whole (qa-yardstick project ws-id whole)) declared?)))
