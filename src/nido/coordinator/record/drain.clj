(ns nido.coordinator.record.drain
  "A drain's records: its charter, recipe versions, census readings, slice plans and roster,
   misfits, clearances, residue items and their dispositions, its mode and nido's landing requests
   under it, and its exit observation — all on the drain's ledger — and each slice's birth and
   rebase entries naming its drain and recipe version. One reading joins more than the drain's
   ledger: whether a slice's landing is under way (`landing-grants`), read off the slice's units as
   record-workstream gives them from the core.

   READ, NEVER STORED. A workstream is a drain because its ledger holds a :drain birth entry, a
   slice because its ledger holds a :slice one. The recipe version is the seq of the :recipe entry.
   The roster is on the DRAIN's ledger, so a drain lists its slices from its own records.

   Every kind here is appended only through this namespace (`workstream/appending-drain!` refuses
   anything else, and the generic appends refuse these kinds). Each append checks what it cites
   under the drain's append lock, so what it decided from cannot move before it writes. WHO may ask
   for an append — the coordinator, a slice, the person — is the lane's to check, not this one's."
  (:require
   [clojure.string :as str]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.status-file :as status-file]
   [nido.coordinator.record.workstream :as ws]))

;; ── reading ─────────────────────────────────────────────────────────────────

(defn- rows-of [w kind]
  (filter #(= kind (:kind %)) (:entries w)))

(defn- entries-in
  "Every entry of `kind` on `w`, oldest first, read and stamped with :seq/:at."
  [w kind]
  (into [] (keep #(ws/entry-at-seq (:project w) (:id w) (:seq %))) (rows-of w kind)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  drain?
  "Whether `w` is a drain: its ledger holds a :drain birth entry."
  [w]
  (boolean (seq (rows-of w :drain))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  slice?
  "Whether `w` is a slice: its ledger holds a :slice birth entry."
  [w]
  (boolean (seq (rows-of w :slice))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  charter
  "The drain's :drain birth entry, or nil for a workstream that is no drain."
  [w]
  (first (entries-in w :drain)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  slice-birth
  "The slice's :slice birth entry — its drain, starting recipe version and plan — or nil."
  [w]
  (first (entries-in w :slice)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  drain-of
  "The ws-id of the drain a slice belongs to, or nil for a workstream that is no slice."
  [w]
  (:drain (slice-birth w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  slice-version
  "The recipe version a slice runs under: the newest of its birth's and its :slice-rebased
   entries' recipe seqs. nil for a workstream that is no slice."
  [w]
  (when-let [birth (slice-birth w)]
    (or (:recipe (last (entries-in w :slice-rebased))) (:recipe birth))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  recipe
  "The drain's current recipe — its newest :recipe entry, stamped with :seq — or nil."
  [w]
  (last (entries-in w :recipe)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  version
  "The drain's recipe version: the seq of its newest :recipe entry, or nil while it has none."
  [w]
  (:seq (recipe w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  recipes
  "Every :recipe entry, oldest first — each version of the drain's recipe, with the proposal it
   approved."
  [w]
  (entries-in w :recipe))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  proposals
  "Every recipe proposal, oldest first, each marked with how it stands in `:standing`: :approved (a
   :recipe cites it), :rejected (a :recipe-rejected cites it — its `:rejection` the person's
   reason), :pending (newer than the current recipe and neither), or :passed-over (older than the
   current recipe and neither). `:approved?` says whether a :recipe cites it."
  [w]
  (let [approved (into #{} (map :proposal) (entries-in w :recipe))
        rejected (into {} (map (juxt :proposal :reason)) (entries-in w :recipe-rejected))
        v        (or (version w) 0)]
    (mapv (fn [p]
            (let [n (:seq p)]
              (cond
                (contains? approved n) (assoc p :approved? true :standing :approved)
                (contains? rejected n) (assoc p :approved? false :standing :rejected :rejection (rejected n))
                (> n v)                (assoc p :approved? false :standing :pending)
                :else                  (assoc p :approved? false :standing :passed-over))))
          (entries-in w :recipe-proposed))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  pending-proposals
  "The proposals no approval or rejection has taken — newer than the current recipe, none approved
   since."
  [w]
  (filterv #(= :pending (:standing %)) (proposals w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  censuses
  "Every census reading, oldest first."
  [w]
  (entries-in w :census))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  newest-census
  "The newest census reading citing the current recipe, or nil."
  [w]
  (when-let [v (version w)]
    (last (filter #(= v (:recipe %)) (censuses w)))))

(defn- starts
  "Every :slice-started on the drain, oldest first."
  [w]
  (entries-in w :slice-started))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  plans
  "Every slice plan on the drain, oldest first, each marked with how it stands: `:started` (a
   start cites it, `:slice` naming the workstream), `:withdrawn`, `:replaced` (a newer plan
   replaces it), or `:open`."
  [w]
  (let [started   (into {} (map (juxt :plan :ws-id)) (starts w))
        withdrawn (into #{} (map :plan) (entries-in w :slice-withdrawn))
        all       (entries-in w :slice-planned)
        replaced  (into #{} (keep :replaces) all)]
    (mapv (fn [p]
            (let [n (:seq p)]
              (cond
                (contains? started n) (assoc p :state :started :slice (started n))
                (contains? withdrawn n) (assoc p :state :withdrawn)
                (contains? replaced n) (assoc p :state :replaced)
                :else (assoc p :state :open))))
          all)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  refused-plans
  "The seqs of the plans whose start lane-drain refused (:start-refused): what a start of them would
   rest on cannot be read or merged. A newer plan replacing one is a new seq, and starts afresh."
  [w]
  (into #{} (map :plan) (entries-in w :start-refused)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  open-plans
  "The plans no start has consumed and none has withdrawn or replaced."
  [w]
  (filterv #(= :open (:state %)) (plans w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  slices
  "The drain's slices, from its own :slice-started entries: `{:ws-id :plan :started-at}`."
  [w]
  (mapv (fn [s] {:ws-id (:ws-id s) :plan (:plan s) :started-at (:at s)}) (starts w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  misfits
  "Every misfit, oldest first, each with the `:answer` that answered it, or none."
  [w]
  (let [answers (into {} (map (juxt :misfit :answer)) (entries-in w :misfit-answered))]
    (mapv #(cond-> % (answers (:seq %)) (assoc :answer (answers (:seq %)))) (entries-in w :misfit))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  open-misfits
  "The misfits no :misfit-answered names."
  [w]
  (filterv (complement :answer) (misfits w)))

(defn- clearances
  "Every :slice-cleared on the drain, oldest first."
  [w]
  (entries-in w :slice-cleared))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  cleared?
  "Whether the coordinator has cleared the slice `slice-ws-id`."
  [w slice-ws-id]
  (boolean (some #(= slice-ws-id (:slice %)) (clearances w))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  residue
  "The drain's residue items, oldest first, each with its newest `:disposition` and the `:slice`
   whose clearance or misfit left it (nil when neither names one)."
  [w]
  (let [dispositions (reduce (fn [m d] (assoc m (:residue d) (:disposition d)))
                             {} (entries-in w :residue-disposed))
        cleared      (into {} (map (juxt :seq :slice)) (entries-in w :slice-cleared))
        raised       (into {} (map (juxt :seq :slice)) (misfits w))
        answered     (into {} (map (juxt :seq #(raised (:misfit %)))) (entries-in w :misfit-answered))]
    (mapv #(assoc % :disposition (dispositions (:seq %))
                    :slice (or (cleared (:from %)) (answered (:from %))))
          (entries-in w :residue))))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :any]}
  sites-held
  "The sites of `plan` that slice `slice-ws-id` of drain `w` still answers for: the plan's sites,
   in its order, less every site its drain's coordinator took off that slice as residue — carved
   from its misfit or named at its clearance, whatever the disposition. A residue item takes a site
   off only when it names it exactly; one naming a part of it leaves the site held. The one reading
   of a slice's scope: its brief and its review's yardstick both read it, so a carved site stops
   being asked of the slice everywhere at once."
  [w slice-ws-id plan]
  (let [left (into #{} (keep #(when (= slice-ws-id (:slice %)) (:site %))) (residue w))]
    (filterv (complement left) (:sites plan))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  exit-observed
  "The :exit-observed entry that stands for the drain's current opening — the newest, when it is
   newer than every :closed and :reopened on the drain — or nil. One observed before the drain was
   last closed or reopened observes an exit a close no longer stands on."
  [w]
  (let [o (last (rows-of w :exit-observed))
        since (or (:seq (last (filter #(#{:closed :reopened} (:kind %)) (:entries w)))) 0)]
    (when (and o (> (:seq o) since))
      (ws/entry-at-seq (:project w) (:id w) (:seq o)))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  open-escalations
  "The drain's open escalations: its :blocker entries, oldest first, that no :blocker-answered
   names."
  [w]
  (let [answered (into #{} (map :blocker-seq) (entries-in w :blocker-answered))]
    (filterv #(not (answered (:seq %))) (entries-in w :blocker))))

(declare claim-approval pending-claim)

(defn ^{:malli/schema [:=> [:cat :any] :keyword]}
  drain-standing
  "Where drain `w` stands beneath its pending proposals — read off its records alone. The claim
   comes first: :claim-proposed while a claim its Design stage envisioned waits on the person's
   approval (`pending-claim`, a newer claim included), :claim-owed while no claim was ever approved
   — then :drain-chartered with no recipe version, else :awaiting-census with no census under it,
   :drain-exhausted at zero, :draining above. The one reading of it: drain-position answers it whenever no proposal is
   pending, and view-drains marks the drain's phase step by it."
  [w]
  (let [census (newest-census w)]
    (cond
      (pending-claim w)           :claim-proposed
      (nil? (claim-approval w))   :claim-owed
      (nil? (version w))          :drain-chartered
      (nil? census)               :awaiting-census
      (zero? (:remaining census)) :drain-exhausted
      :else                       :draining)))

(declare autonomous? landing-grants landing-requests landing-request-cap uncovered-residue)

(defn- exit-holds?
  "Whether drain `w`'s exit holds: its newest census reads zero and every residue item is covered
   by a slice that stands landed (`ws/stands-landed?`)."
  [project w]
  (let [c (newest-census w)]
    (boolean (and c (zero? (:remaining c))
                  (empty? (uncovered-residue w #(ws/stands-landed? project %)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :keyword]}
  drain-position
  "Where drain `w` stands on the drain recipe — its claim first, :claim-proposed or :claim-owed
   (`drain-standing`) whatever recipe proposal is pending, then :recipe-proposed while one is,
   otherwise its drain-standing, except that an exhausted drain the person made autonomous is
   :drain-closing, nido's to close rather than the person's, while its exit holds — every residue
   item covered by a landed slice. An exhausted autonomous drain whose exit does not hold stays
   :drain-exhausted, the person's to close as a supervised drain's is: nido cannot close it. Read
   off its records and its slices'. The one reading of it: lane-pipeline places a drain by it and
   view-drains shows it."
  [project w]
  (let [standing (drain-standing w)]
    (cond
      (#{:claim-proposed :claim-owed} standing)                                standing
      (seq (pending-proposals w))                                              :recipe-proposed
      (and (= :drain-exhausted standing) (autonomous? w) (exit-holds? project w)) :drain-closing
      :else                                                                    standing)))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :keyword]}
  slice-position
  "Where slice `w` stands on the slice recipe — :slice-landing while its landing is under way
   (`landing-grants`: a :merge grant held whose landing has not failed), whoever gave it and
   whatever the drain's mode, which is no person's move; else, once its drain cleared it,
   :slice-autonomous while the drain is autonomous, nido has requested its landing fewer than
   `landing-request-cap` times and `ws/slice-unlandable` admits it — nido's move — and
   :slice-cleared otherwise — the person's, as on a supervised drain; else
   :slice-reviewed once its newest review under the recipe version it runs under passed
   (`ws/slice-review-passed?`), else :slice-implemented once its current generation records its
   implementation completed, else :implementing once it records a layer, else :slice-started —
   read off its records and its drain's alone. A slice owes no intent, baseline or design: its
   plan on the drain and its recipe version are its yardstick. The one reading of it:
   lane-pipeline places a slice by it and view-drains shows it."
  [project w]
  (let [drain-w (some->> (drain-of w) (ws/read-ws project))
        span    (generation/current-span (:entries w))]
    (cond
      (and drain-w (:under-way? (landing-grants project drain-w (:id w)))) :slice-landing
      (and drain-w (cleared? drain-w (:id w)))
      (if (and (autonomous? drain-w)
               (< (count (landing-requests drain-w (:id w))) landing-request-cap)
               (nil? (ws/slice-unlandable project w)))
        :slice-autonomous
        :slice-cleared)
      (ws/slice-review-passed? w)                                 :slice-reviewed
      (some #(= :implementation-completed (:kind %)) span)        :slice-implemented
      (some #(= :layer-completed (:kind %)) (:entries w))         :implementing
      :else                                                       :slice-started)))

;; ── the mode, and nido's landings under it ──────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  autonomy
  "Drain `w`'s mode, read off its ledger alone. Autonomy is granted on the drain's CLAIM — what it
   establishes, approved as design (`claim-approval`) — not on a recipe version: a recipe is the
   method, every version of it the person signs off, and a signed-off recipe change keeps the drain
   autonomous (D15). So `{:mode :autonomous :version v :claim c}` while the newest of its
   :autonomy-granted and :autonomy-revoked entries is a grant citing claim c, c is the drain's
   current claim approval and v its recipe version; otherwise `{:mode :supervised}`, with
   `:lapsed-from` the claim approval a newest grant cites when a newer claim was approved since —
   or the recipe version a grant from before claims cites, which lapsed when the drain's claim was
   first approved. A drain with neither entry is supervised, so every drain starts supervised."
  [w]
  (let [newest (last (filter #(#{:autonomy-granted :autonomy-revoked} (:kind %)) (:entries w)))
        grant  (when (= :autonomy-granted (:kind newest))
                 (ws/entry-at-seq (:project w) (:id w) (:seq newest)))
        c      (:seq (claim-approval w))]
    (cond
      (nil? grant)                                {:mode :supervised}
      (and c (= c (:claim grant)) (version w))    {:mode :autonomous :version (version w) :claim c}
      :else                                       {:mode :supervised
                                                   :lapsed-from (or (:claim grant) (:recipe grant))})))

(defn- autonomous?
  "Whether drain `w` is autonomous now (`autonomy`)."
  [w]
  (= :autonomous (:mode (autonomy w))))

(defn- landing-requests
  "nido's :landing-granted entries on drain `w` for slice `slice-ws-id`, oldest first."
  [w slice-ws-id]
  (filterv #(= slice-ws-id (:slice %)) (entries-in w :landing-granted)))

(def landing-request-cap
  "How many times nido requests one slice's landing: past it, landing the slice is the person's."
  3)

(defn ^{:malli/schema [:=> [:cat :project/id :any :any] :any]}
  landing-grants
  "Slice `slice-ws-id`'s landing as drain `w` and the slice say it: `:requests`, every
   :landing-granted on the drain for it, oldest first; and from the slice's units as
   record-workstream's `units` gives them from the core — `:granted?` a unit of it holds the
   :merge grant, `:grant-by` who gave it, `:occurrence` the occurrence the core numbered that
   giving with, `:failed?` that grant's landing failed since it was given
   on any unit of it — the grant is the workstream's, so a failed turn of any of its units fails
   it — `:under-way?` granted and not failed, `:turn-running?` a turn of a unit of it is active.
   The ledger's landing steps are never read here: the core marked them."
  [project w slice-ws-id]
  (let [us      (ws/units project slice-ws-id)
        granted (filter :granted? us)
        failed? (boolean (some :landing-failed? granted))]
    {:requests      (landing-requests w slice-ws-id)
     :granted?      (boolean (seq granted))
     :grant-by      (:grant-by (first granted))
     :occurrence    (:grant-occurrence (first granted))
     :failed?       failed?
     :under-way?    (boolean (and (seq granted) (not failed?)))
     :turn-running? (boolean (some :turn-running? us))}))

;; ── appending ───────────────────────────────────────────────────────────────

(defn- refuse! [message data]
  (throw (ex-info message (assoc data :refused :drain))))

(defn- must-drain! [w]
  (when-not (drain? w)
    (refuse! (str (:id w) " is not a drain") {:ws-id (:id w)})))

(defn- in-drain!
  "Answer `f` of `{:w :append!}` under the drain's append lock, refusing a workstream that is no
   drain."
  [project ws-id f]
  (ws/appending-drain! project ws-id
                       (fn [{:keys [w] :as ctx}] (must-drain! w) (f ctx))))

(defn- entry-kind-at [w n]
  (:kind (first (filter #(= n (:seq %)) (:entries w)))))

(defn- must-cite! [w n kind what]
  (when-not (= kind (entry-kind-at w n))
    (refuse! (str what " " n " is not a " kind " on " (:id w)) {:ws-id (:id w) :seq n :kind kind})))

(defn- valid!
  "Throw what the append would throw for `payload`'s shape, writing nothing. A verb that writes
   more than one entry asks it of every entry before its first append, so a refusal leaves none
   of them behind."
  [payload]
  (report/validate-event (:format payload) payload)
  nil)

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  start-drain!
  "Mint a drain workstream: its :drain birth, naming what established the pattern
   (`{:ws-id …}` or `{:commit …}`) and the exit criterion. Whether the named workstream or commit
   exists is the caller's to check. Answers the new workstream's id."
  [project {:keys [established-by exit external-refs]}]
  (let [birth {:format :drain :established-by established-by :exit exit :by :person}
        _     (valid! birth)
        w     (ws/create! project {:external-refs external-refs})]
    (ws/appending-drain! project (:id w) (fn [{:keys [append!]}] (append! birth)))
    (:id w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  claim-approval
  "The drain's newest :claim-approved — the claim it establishes, approved as design — stamped with
   :seq, or nil while none is."
  [w]
  (last (entries-in w :claim-approved)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  pending-claim
  "The drain's CLAIM waiting on the person: its newest :design entry, stamped with :seq, written
   after its newest claim approval (or with none), that establishes something (`:establishes`) —
   the claim the drain's Design stage envisioned. nil when there is none."
  [w]
  (let [after (or (:seq (claim-approval w)) 0)]
    (last (for [{n :seq} (filter #(and (= :design (:kind %)) (> (:seq %) after)) (:entries w))
                :let [d (ws/entry-at-seq (:project w) (:id w) n)]
                :when (seq (:establishes d))]
            d))))

(defn- stated-generics
  "The generics the :design entry `d` states: its own delta's, in a design nido holds, or — in a
   canvas — nil, its generics being canvas edits the approval cites by commit."
  [d]
  (seq (remove (comp nil? val) (get-in d [:design :generics]))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  approve-claim!
  "The person's approval of the drain's CLAIM as design (`ClaimApproved`): the :design entry at
   seq `design` on the drain is what the drain establishes. `{:design n :held true}` — a design nido
   holds — folds that entry's `:design` delta into the project's held design now, before any recipe
   or code (D8), and stands each holder its generics name (`rf/stand!`), in the same act — the
   Pattern stays wanted after the drain exits (D9) — and refuses an entry whose delta states no
   generic. `{:design n :commit sha}` — a canvas project — records the canvas-only commit that
   landed the claim, which the lane has checked; it stands nothing, the claim on main's canvas
   keeping it wanted by itself. Refuses a closed drain, a seq that is no :design entry of it, and an approval with
   neither or both of `:held` and `:commit`. Answers the :claim-approved seq."
  [project ws-id {:keys [design held commit]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when (ws/closure w) (refuse! (str ws-id " is closed") {:ws-id ws-id}))
               (when-not (= :design (entry-kind-at w design))
                 (refuse! (str "Entry " design " is not a :design on " ws-id) {:ws-id ws-id :design design}))
               (when (= (boolean held) (boolean commit))
                 (refuse! "A claim is approved as folded into a held design or as a landed canvas commit, one of them"
                          {:ws-id ws-id}))
               (let [d       (ws/entry-at-seq project ws-id design)
                     entry   (cond-> {:format :claim-approved :design design :by :person}
                               held   (assoc :held true)
                               commit (assoc :commit (str commit)))]
                 (valid! entry)
                 (when held
                   (when-not (stated-generics d)
                     (refuse! (str "Design " design " states no generic: there is no claim to establish")
                              {:ws-id ws-id :design design}))
                   (rf/fold-design! project (:design d))
                   (doseq [holder (sort (distinct (keep (comp :owner val) (stated-generics d))))]
                     (rf/stand! project holder)))
                 (append! entry)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  propose-recipe!
  "The coordinator's :recipe-proposed, citing the claim it is a method for: the drain's newest claim
   approval. The claim comes first (D6) — a recipe is worked out from what the drain establishes
   and from how far each bound element is from holding it — so a drain whose claim is not approved
   is refused. Answers its seq."
  [project ws-id {:keys [reason recipe]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [c (claim-approval w)]
                 (when-not c
                   (refuse! (str ws-id "'s claim is not approved: a recipe is the method for an approved claim, worked out after it")
                            {:ws-id ws-id}))
                 (append! {:format :recipe-proposed :reason reason :recipe recipe :claim (:seq c)
                           :by :coordinator})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  approve-recipe!
  "The person's approval of a pending proposal: a :recipe carrying its recipe, whose seq is the new
   version. Refuses a proposal already approved or older than the current recipe. Answers the seq."
  [project ws-id proposal-seq]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (must-cite! w proposal-seq :recipe-proposed "Proposal")
               (let [p (first (filter #(= proposal-seq (:seq %)) (pending-proposals w)))]
                 (when-not p
                   (refuse! (str "Proposal " proposal-seq " is approved already or older than the current recipe")
                            {:ws-id ws-id :proposal proposal-seq}))
                 (append! {:format :recipe :proposal proposal-seq :recipe (:recipe p) :by :person})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  reject-proposal!
  "The person's rejection of a pending proposal, with their reason: a :recipe-rejected citing it.
   Refuses a proposal that is not pending. Answers the seq."
  [project ws-id proposal-seq reason]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (must-cite! w proposal-seq :recipe-proposed "Proposal")
               (when-not (some #(= proposal-seq (:seq %)) (pending-proposals w))
                 (refuse! (str "Proposal " proposal-seq " is not pending — approved, rejected or older than the current recipe")
                          {:ws-id ws-id :proposal proposal-seq}))
               (append! {:format :recipe-rejected :proposal proposal-seq
                         :reason (str reason) :by :person}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  record-census!
  "nido's census reading under the recipe it cites, which must be the current one, carrying the
   reading's exempt list exactly when the reading has one. Answers its seq."
  [project ws-id {:keys [recipe remaining groups exempt] :as reading}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (and recipe (= recipe (version w)))
                 (refuse! (str "A census cites the current recipe (" (version w) "), not " recipe)
                          {:ws-id ws-id :recipe recipe}))
               (append! (cond-> {:format :census :recipe recipe :remaining remaining
                                 :groups (vec groups) :by :nido}
                          (contains? reading :exempt) (assoc :exempt (vec exempt)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  plan-slice!
  "The coordinator's :slice-planned. Refuses one planned from any census but the newest citing the
   current recipe, resting on anything but a plan of this drain, or replacing a plan that is not
   open. Answers its seq."
  [project ws-id {:keys [sites rests-on start census replaces note]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [newest (newest-census w)]
                 (when-not (and newest (= census (:seq newest)))
                   (refuse! (str "A plan is made from the newest census of the current recipe ("
                                 (:seq newest) "), not " census)
                            {:ws-id ws-id :census census}))
                 (doseq [r rests-on] (must-cite! w r :slice-planned "Rested-on plan"))
                 (when replaces
                   (when-not (some #(= replaces (:seq %)) (open-plans w))
                     (refuse! (str "Plan " replaces " is not open, so it cannot be replaced")
                              {:ws-id ws-id :replaces replaces})))
                 (append! (cond-> {:format :slice-planned :sites (vec sites) :rests-on (vec rests-on)
                                   :start (or start :after-landing) :census census :by :coordinator}
                            replaces (assoc :replaces replaces)
                            note     (assoc :note note)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  withdraw-plan!
  "The coordinator withdrawing an open plan. Answers the entry's seq."
  [project ws-id plan-seq why]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (some #(= plan-seq (:seq %)) (open-plans w))
                 (refuse! (str "Plan " plan-seq " is not open") {:ws-id ws-id :plan plan-seq}))
               (append! {:format :slice-withdrawn :plan plan-seq :why why :by :coordinator}))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  startable
  "Why a slice may not start from `plan-seq` on drain `w` now — a string — or nil when it may:
   the drain must hold a recipe and a census citing it, and the plan must be open."
  [w plan-seq]
  (cond
    (nil? (version w))        "the drain has no recipe"
    (nil? (newest-census w))  "the drain has no census under its current recipe"
    (not (some #(= plan-seq (:seq %)) (open-plans w)))
    (str "plan " plan-seq " is not open")))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  start-slice!
  "Start a slice from an open plan: refuse, naming what is missing, before anything is made when
   the drain has no recipe, no census under it, or the plan is not open; otherwise mint the slice
   workstream with its :slice birth and append the drain's :slice-started citing the plan.
   Answers the slice's ws-id."
  [project ws-id plan-seq by]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-let [why (startable w plan-seq)]
                 (refuse! (str "No slice starts: " why) {:ws-id ws-id :plan plan-seq}))
               (let [birth   {:format :slice :drain ws-id :recipe (version w) :plan plan-seq}
                     started #(hash-map :format :slice-started :plan plan-seq :ws-id % :by by)]
                 ;; The slice's id is not minted yet; the drain's own id stands in for it in the
                 ;; shape check, which asks only that it be one.
                 (valid! birth)
                 (valid! (started ws-id))
                 (let [slice (ws/create! project {})]
                   (ws/appending-drain! project (:id slice) (fn [{sa! :append!}] (sa! birth)))
                   (append! (started (:id slice)))
                   (:id slice))))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  rebase-slice!
  "Move a slice to its drain's current recipe: a :slice-rebased citing it, when the slice runs an
   older one. Answers the version the slice now runs under."
  [project slice-ws-id]
  (ws/appending-drain! project slice-ws-id
                       (fn [{:keys [w append!]}]
                         (let [drain (some->> (drain-of w) (ws/read-ws project))
                               v     (some-> drain version)]
                           (when-not v
                             (refuse! (str slice-ws-id " is no slice of a drain with a recipe") {:ws-id slice-ws-id}))
                           (when (< (slice-version w) v)
                             (append! {:format :slice-rebased :recipe v :by :nido}))
                           v))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any :any] :any]}
  refuse-start!
  "lane-drain's :start-refused of plan `plan-seq`, refused for `cause` (:base-failed), once per
   plan. Answers its seq, or nil when the plan's start was refused already."
  [project ws-id plan-seq cause detail]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (must-cite! w plan-seq :slice-planned "Plan")
               (when-not (contains? (refused-plans w) plan-seq)
                 (append! {:format :start-refused :plan plan-seq :cause cause :detail (str detail) :by :nido})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  grant-autonomy!
  "The person's grant of autonomy: an :autonomy-granted citing the drain's claim approval — what it
   establishes — and, for the reader, the recipe version it runs. Refuses a drain whose claim is
   not approved, one with no recipe version, a closed drain, and one already autonomous — a drain
   whose autonomy lapsed with a newer claim is granted it anew. Answers the seq."
  [project ws-id]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [v (version w)
                     c (:seq (claim-approval w))]
                 (cond
                   (nil? c)        (refuse! (str ws-id "'s claim is not approved: there is nothing to trust yet") {:ws-id ws-id})
                   (nil? v)        (refuse! (str ws-id " has no recipe version to trust yet") {:ws-id ws-id})
                   (ws/closure w)  (refuse! (str ws-id " is closed") {:ws-id ws-id})
                   (autonomous? w) (refuse! (str ws-id " is autonomous already") {:ws-id ws-id}))
                 (append! {:format :autonomy-granted :claim c :recipe v :by :person})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  revoke-autonomy!
  "The person's return of the drain to supervised: an :autonomy-revoked. Refuses unless the newest
   of the drain's :autonomy-granted and :autonomy-revoked entries is a grant — a lapsed one
   included, which the revocation then settles. Answers the seq."
  [project ws-id]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (= :autonomy-granted
                            (:kind (last (filter #(#{:autonomy-granted :autonomy-revoked} (:kind %))
                                                 (:entries w)))))
                 (refuse! (str ws-id " was granted no autonomy to revoke") {:ws-id ws-id}))
               (append! {:format :autonomy-revoked :by :person}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  grant-landing!
  "nido's :landing-granted of a slice of an autonomous drain, naming the slice and nido — the key
   nido's :merge grant on the slice is then given under. Refuses a slice that is no slice of the
   drain, a drain that is not autonomous, and a slice whose :landing-granted entries, counted under
   the drain's append lock, already number `landing-request-cap`. A renewal names, as `:renews`,
   the occurrence of the failed grant it is to spend, so a pass cut off before that spend knows it
   is still owed. Answers the seq."
  [project ws-id {:keys [slice renews]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (some #(= slice (:ws-id %)) (slices w))
                 (refuse! (str slice " is no slice of " ws-id) {:ws-id ws-id :slice slice}))
               (when-not (autonomous? w)
                 (refuse! (str ws-id " is not autonomous: landing " slice " is the person's")
                          {:ws-id ws-id :slice slice}))
               (when (<= landing-request-cap (count (landing-requests w slice)))
                 (refuse! (str "nido requested " slice "'s landing " landing-request-cap
                               " times already: it is the person's to land")
                          {:ws-id ws-id :slice slice}))
               (append! (cond-> {:format :landing-granted :slice slice :by :nido}
                          renews (assoc :renews renews))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  record-misfit!
  "A slice's :misfit on its drain. Answers its seq."
  [project ws-id {:keys [slice site note]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (some #(= slice (:ws-id %)) (slices w))
                 (refuse! (str slice " is no slice of " ws-id) {:ws-id ws-id :slice slice}))
               (append! {:format :misfit :slice slice :site site :note note :by :slice}))))

(defn- residue-source
  "The slice whose clearance or misfit left the residue item cited from `from`, or nil."
  [w from]
  (let [e (first (filter #(= from (:seq %)) (entries-in w :slice-cleared)))
        a (when-not e (first (filter #(= from (:seq %)) (entries-in w :misfit-answered))))]
    (or (:slice e)
        (when a (:slice (first (filter #(= (:misfit a) (:seq %)) (misfits w))))))))

(defn- covers?
  "Whether `plan` covers residue at `site` left by the slice `source`: it names the site, and it is
   not the plan of the slice that left it. The one reading of coverage — a follow-up is accepted,
   and a residue item read covered, by it alone."
  [plan site source]
  (boolean (and (some #{site} (:sites plan))
                (or (nil? source) (not= source (:slice plan))))))

(defn- must-follow-up! [w plan-seq site source]
  (must-cite! w plan-seq :slice-planned "Follow-up plan")
  (when-not (covers? (first (filter #(= plan-seq (:seq %)) (plans w))) site source)
    (refuse! (str "Plan " plan-seq " does not cover residue at " site
                  " — a follow-up names the site, and is not the plan of the slice that left it")
             {:ws-id (:id w) :plan plan-seq :site site :slice source})))

(defn- check-residue!
  "Refuse a residue item and its first disposition before anything is appended: the follow-up plan
   it cites, which must cover the site against `source`, the slice leaving the item, and the shape
   of both entries. The seqs they will cite are not taken yet, so the first stands in for them in the shape
   check."
  [w site disposition source]
  (when (= :follow-up (:to disposition))
    (must-follow-up! w (:plan disposition) site source))
  (valid! {:format :residue :site site :from 1 :by :coordinator})
  (valid! {:format :residue-disposed :residue 1 :disposition disposition :by :coordinator}))

(defn- append-residue!
  "Append a residue item and its first disposition, answering the item's seq. The caller has
   asked `check-residue!` of both first."
  [append! site from disposition]
  (let [n (append! {:format :residue :site site :from from :by :coordinator})]
    (append! {:format :residue-disposed :residue n :disposition disposition :by :coordinator})
    n))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  answer-misfit!
  "The coordinator's answer to an open misfit. `answer` is `{:as :proposed :proposal n}`,
   `{:as :carved :site s :disposition d}` — whose residue item is appended with its disposition in
   the same step — or `{:as :escalated :asks s}`. Answers the :misfit-answered seq."
  [project ws-id misfit-seq answer]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (some #(= misfit-seq (:seq %)) (open-misfits w))
                 (refuse! (str "Misfit " misfit-seq " is not open") {:ws-id ws-id :misfit misfit-seq}))
               (when (= :proposed (:as answer))
                 (must-cite! w (:proposal answer) :recipe-proposed "Proposal"))
               (when (and (= :carved (:as answer)) (nil? (:disposition answer)))
                 (refuse! "A carved site is disposed of as it is carved" {:ws-id ws-id}))
               (let [answered {:format :misfit-answered :misfit misfit-seq
                               :answer (dissoc answer :disposition) :by :coordinator}]
                 (valid! answered)
                 (when (= :carved (:as answer))
                   (check-residue! w (:site answer) (:disposition answer)
                                   (:slice (first (filter #(= misfit-seq (:seq %)) (misfits w))))))
                 (let [n (append! answered)]
                   (when (= :carved (:as answer))
                     (append-residue! append! (:site answer) n (:disposition answer)))
                   n)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  clear-slice!
  "The coordinator clearing a slice of this drain for landing, naming the residue it leaves —
   `[{:site s :disposition d} …]` — each appended as a residue item with its disposition in the
   same step. Answers the :slice-cleared seq."
  [project ws-id slice-ws-id residue-items]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (some #(= slice-ws-id (:ws-id %)) (slices w))
                 (refuse! (str slice-ws-id " is no slice of " ws-id) {:ws-id ws-id :slice slice-ws-id}))
               (let [cleared {:format :slice-cleared :slice slice-ws-id
                              :residue (mapv :site residue-items) :by :coordinator}]
                 (valid! cleared)
                 (doseq [{:keys [site disposition]} residue-items]
                   (check-residue! w site disposition slice-ws-id))
                 (let [n (append! cleared)]
                   (doseq [{:keys [site disposition]} residue-items]
                     (append-residue! append! site n disposition))
                   n)))))

(defn- covering-plans
  "The plans that cover residue item `item`: those whose plan covers its site (`covers?`: names it,
   and is not the plan of the slice that left it) — the follow-up plan its newest disposition cites,
   or, disposed :closing, any plan made after the item was left, so none planned without knowing of
   it covers it. The one reading of which plans cover an item: what a redisposition is refused over
   and what the drain's closure reads as covered both derive from it."
  [w item]
  (let [source (residue-source w (:from item))
        p      (get-in item [:disposition :plan])]
    (filter #(and (covers? % (:site item) source)
                  (if p (= p (:seq %)) (> (:seq %) (:from item))))
            (plans w))))

(defn- plan-covering
  "The started plan covering a residue item (`covering-plans`) whose slice is not closed without
   landing, or nil — a slice given up on covers no site."
  [project w item]
  (first (filter #(and (= :started (:state %))
                       (let [sw (ws/read-ws project (:slice %))]
                         (not (and sw (ws/closure sw) (not (ws/stands-landed? project (:slice %)))))))
                 (covering-plans w item))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  dispose-residue!
  "The coordinator disposing again of a residue item no started plan covers yet. Answers the seq."
  [project ws-id residue-seq disposition]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [item (first (filter #(= residue-seq (:seq %)) (residue w)))]
                 (when-not item
                   (refuse! (str residue-seq " is no residue item of " ws-id) {:ws-id ws-id}))
                 (when (plan-covering project w item)
                   (refuse! (str "Residue " residue-seq " is covered by a started plan already") {:ws-id ws-id}))
                 (when (= :follow-up (:to disposition))
                   (must-follow-up! w (:plan disposition) (:site item) (residue-source w (:from item))))
                 (append! {:format :residue-disposed :residue residue-seq :disposition disposition
                           :by :coordinator})))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  uncovered-residue
  "The residue items no landed slice covers. `landed?` answers whether a slice workstream has
   landed — the lane's reading, not this namespace's. A landed slice covers an item only when its
   plan is one of `covering-plans`."
  [w landed?]
  (filterv (fn [item]
             (not (some #(and (:slice %) (landed? (:slice %))) (covering-plans w item))))
           (residue w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any [:enum :person :nido]] :any]}
  observe-exit!
  "The exit criterion observed against the newest census, which must read zero, with every residue
   item covered by a landed slice, `by` the person — or by :nido closing an autonomous drain, whose
   mode it then checks under the same lock. Answers the :exit-observed seq."
  [project ws-id landed? by]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [c (last (censuses w))]
                 (when-not (and c (zero? (:remaining c)))
                   (refuse! (str "The drain's newest census reads " (:remaining c) " remaining, not zero")
                            {:ws-id ws-id}))
                 (when-let [left (seq (uncovered-residue w landed?))]
                   (refuse! (str "Residue not yet covered by a landed slice: "
                                 (str/join ", " (map :site left)))
                            {:ws-id ws-id}))
                 (when (and (= :nido by) (not= :autonomous (:mode (autonomy w))))
                   (refuse! (str ws-id " is not autonomous: its close is the person's") {:ws-id ws-id}))
                 (append! {:format :exit-observed :exit (:exit (charter w)) :census (:seq c) :by by})))))

(defn ^{:malli/schema [:=> [:cat :any :any] :keyword]}
  landing-outcome
  "How slice landing Run `run` ended, read from its slice's own records — never from the merge
   lane's ticket ledger, which a slice has none of: :done once the slice stands landed
   (`ws/stands-landed?`), whatever else the turn reported, or once /drive-home reported its phase
   :complete; :awaiting-review — a failed landing — otherwise, and for a turn that could not start
   or ran past its budget (`result`'s :spawn-error, :timed-out?). The one reading of a landing
   Run's outcome: its settling, a restart's reconciling of it, and the failed-landing wake read it."
  [run result]
  (cond
    (ws/stands-landed? (:project run) (:workstream-id run))     :done
    (or (:spawn-error result) (:timed-out? result))             :awaiting-review
    (= :complete (:phase (status-file/read-status (:id run))))  :done
    :else                                                       :awaiting-review))
