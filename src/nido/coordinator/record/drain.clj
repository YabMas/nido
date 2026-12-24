(ns nido.coordinator.record.drain
  "A drain's records: its charter, its claim, recipe versions, census readings, slice plans — each
   a BATCH of instance ids — and roster, misfits, clearances, returns, moves of instances between batches,
   its mode and nido's landing requests under it, the graduation of its computed generics to laws (D9),
   and its exit observation — all on the drain's ledger — and each slice's birth and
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
   [nido.coordinator.reading.standing :as reading]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.status-file :as status-file]
   [nido.coordinator.record.workstream :as ws]))

;; ── reading ─────────────────────────────────────────────────────────────────

(defn- rows-of [w kind]
  (filter #(= kind (:kind %)) (:entries w)))

(defn- entries-in
  "Every entry of `kind` on `w`, oldest first, stamped with :seq/:at. Read off the record in hand:
   a drain's brief folds its ledger some hundred times for each slice, and reading the workstream
   again for every entry took it past the time the core gives a brief."
  [w kind]
  (entry/parsed-of w kind))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  drain?
  "Whether `w` is a drain: its ledger holds a :drain birth entry (`reading/drain?`)."
  [w]
  (reading/drain? w))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  slice?
  "Whether `w` is a slice: its ledger holds a :slice birth entry (`reading/slice?`)."
  [w]
  (reading/slice? w))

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
  "The drain's slices, from its own :slice-started entries: `{:ws-id :plan :started-at :seq}`, :seq
   the entry's own."
  [w]
  (mapv (fn [s] {:ws-id (:ws-id s) :plan (:plan s) :started-at (:at s) :seq (:seq s)}) (starts w)))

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

(defn- rebuttal-text
  "What the :rebuttal `s` of a :disputed answer says. It names a rebuttal in a fabric ledger, or is
   the coordinator's own words, or words citing one: an id alone reads as that record's text, and
   words citing ids are followed by the text of each. `texts` is `{rebuttal-id text}`; an id it
   does not hold stays as written."
  [texts s]
  (or (texts (str/trim s))
      (str/join "\n    " (cons s (for [id (distinct (map #(str/replace % #"[.:]+$" "") (re-seq #"[^\s,;()`'\"]+" s)))
                                      :let [t (texts id)] :when t]
                                  (str id " reads: " t))))))

(defn ^{:malli/schema [:=> [:cat :any :any] [:map-of :string :string]]}
  rulings
  "What the coordinator ruled on the instances slice `slice-ws-id` met misfits at, `{instance
   text}`: what the :rebuttal of the newest answer to a misfit of that slice at the instance says
   (`rebuttal-text`, over the drain's, the slice's and the project's fabric ledgers), where that
   answer disputes it (`:disputed`). A later answer of another kind ends it; a misfit still open
   answers nothing."
  [w slice-ws-id]
  (let [texts (delay (into {} (keep (fn [{:keys [id aim text]}] (when (and aim text) [id text])))
                           (concat (rf/read-project-records (:project w))
                                   (rf/read-records (:project w) slice-ws-id)
                                   (rf/read-records (:project w) (:id w)))))]
    (into {} (keep (fn [[instance {:keys [as rebuttal]}]]
                     (when (= :disputed as) [instance (rebuttal-text @texts rebuttal)])))
          ;; In the order the answers were given: misfits may be answered in another order than they
          ;; were met.
          (let [instance-of (into {} (comp (filter #(= slice-ws-id (:slice %))) (map (juxt :seq :instance)))
                                  (entries-in w :misfit))]
            (reduce (fn [m {:keys [misfit answer]}]
                      (if-let [instance (instance-of misfit)] (assoc m instance answer) m))
                    {} (entries-in w :misfit-answered))))))

(defn- clearances
  "Every :slice-cleared on the drain, oldest first."
  [w]
  (entries-in w :slice-cleared))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  standing-returns
  "The coordinator's returns of slice `slice-ws-id` that still stand — each :slice-returned of it
   newer than its newest clearance — oldest first."
  [w slice-ws-id]
  (let [mine    (fn [es] (filter #(= slice-ws-id (:slice %)) es))
        cleared (or (:seq (last (mine (clearances w)))) 0)]
    (filterv #(> (:seq %) cleared) (mine (entries-in w :slice-returned)))))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  cleared?
  "Whether the slice `slice-ws-id` stands cleared: the coordinator cleared it, and has not returned
   it since."
  [w slice-ws-id]
  (boolean (and (some #(= slice-ws-id (:slice %)) (clearances w))
                (empty? (standing-returns w slice-ws-id)))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  moves
  "Every move of an instance the coordinator recorded, oldest first: `{:instance :from :to}`, :from
   the plan it took the instance off (absent for one it moved from no batch), :to a plan, :closing
   or :out. A move never unbinds an instance: it stays due in the drain's reading until it holds."
  [w]
  (entries-in w :moved))

(defn ^{:malli/schema [:=> [:cat :any :any] [:vector :string]]}
  batch-held
  "The instances plan `plan`'s batch holds now: its instances, in its order, less those whose
   newest move touching this plan took them off it (`:from` its seq), wherever it sent them — a
   later move back onto it (`:to {:plan seq}`) holds it again. A move off another batch, or naming
   another instance, takes nothing off. The one reading of a slice's scope: its brief, its review's
   must-hold and its readiness read it."
  [w plan]
  (let [n    (:seq plan)
        last (reduce (fn [m mv]
                       (cond
                         (= {:plan n} (:to mv)) (assoc m (:instance mv) :on)
                         (= n (:from mv))       (assoc m (:instance mv) :off)
                         :else                  m))
                     {} (moves w))]
    (filterv #(not= :off (last %)) (:instances plan))))

(defn ^{:malli/schema [:=> [:cat :any] [:map-of :string :any]]}
  moved-to
  "Each moved instance's newest destination — a plan's seq ({:plan n}), :closing or :out."
  [w]
  (reduce (fn [m mv] (assoc m (:instance mv) (:to mv))) {} (moves w)))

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

(declare claim-approval pending-claim graduation-owed graduation-claim)

(defn ^{:malli/schema [:=> [:cat :any] :keyword]}
  drain-standing
  "Where drain `w` stands beneath its pending proposals — read off its records alone. The claim
   comes first: :claim-proposed while a claim its Design stage envisioned waits on the person's
   approval (`pending-claim`, a newer claim included), :claim-owed while no claim was ever approved
   — then :drain-chartered with no recipe version, else :awaiting-census with no census under it,
   :drain-exhausted at zero with no instance unbound (`exit-holds?`), :draining otherwise. The one reading of it: drain-position answers it whenever no proposal is
   pending, and view-drains marks the drain's phase step by it."
  [w]
  (let [census (newest-census w)]
    (cond
      (pending-claim w)           :claim-proposed
      (nil? (claim-approval w))   :claim-owed
      (nil? (version w))          :drain-chartered
      (nil? census)               :awaiting-census
      (and (zero? (:remaining census)) (empty? (:unbound census))) :drain-exhausted
      :else                       :draining)))

(declare autonomous? landing-grants landing-requests landing-request-cap)

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  exit-holds?
  "Whether drain `w`'s exit holds: its newest census under the current recipe reads zero — every
   instance of its claim live in the reading of main, or exempt, an instance moved out of every
   batch or to the closing batch included — and names no instance UNBOUND: one that left its role
   while holding, which says the role's description is unstable, so the claim no longer says what
   was drained until the role is restated or the instance disputed. The one reading of a drain's
   exit: its close, nido's close of an autonomous drain and its placement read it."
  [w]
  (let [c (newest-census w)]
    (boolean (and c (zero? (:remaining c)) (empty? (:unbound c))))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :keyword]}
  drain-position
  "Where drain `w` stands on the drain recipe — its claim first, :claim-proposed or :claim-owed
   (`drain-standing`) whatever recipe proposal is pending, then :recipe-proposed while one is,
   otherwise its drain-standing, except that an exhausted drain the person made autonomous is
   :drain-closing, nido's to close rather than the person's, while its exit holds (`exit-holds?`)
   and it owes no graduation (`graduation-owed`) — one that owes one stays :drain-exhausted, since
   nido's drain pass does not close it until the graduation is recorded. Read
   off its records and its slices'. The one reading of it: lane-pipeline places a drain by it and
   view-drains shows it."
  [project w]
  (let [standing (drain-standing w)]
    (cond
      (#{:claim-proposed :claim-owed} standing)                                standing
      (seq (pending-proposals w))                                              :recipe-proposed
      ;; nido's drain pass closes it only once it owes no graduation (D9): one owing it stays
      ;; :drain-exhausted, the person's, rather than waiting on a pass that will not move it
      (and (= :drain-exhausted standing) (autonomous? w) (exit-holds? w)
           (empty? (graduation-owed w)))                                        :drain-closing
      :else                                                                    standing)))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :keyword]}
  slice-position
  "Where slice `w` stands on the slice recipe — :slice-landing while its landing is under way
   (`landing-grants`: a :merge grant held whose landing has not failed), whoever gave it and
   whatever the drain's mode, which is no person's move; else, once its drain cleared it,
   :slice-autonomous while the drain is autonomous, nido has requested its landing fewer than
   `landing-request-cap` times and `ws/slice-unlandable` admits it — nido's move — and
   :slice-cleared otherwise — the person's, as on a supervised drain; else
   :slice-reviewed once its newest review of its batch passed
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
   (`{:ws-id …}` or `{:commit …}`) and, when given, an exit label — the exit itself is derived:
   every instance of the claim live or exempt. Whether the named workstream or commit exists is the
   caller's to check. Answers the new workstream's id."
  [project {:keys [established-by exit external-refs]}]
  (let [birth (cond-> {:format :drain :established-by established-by :by :person}
                (not (str/blank? (str exit))) (assoc :exit exit))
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

(defn ^{:malli/schema [:=> [:cat [:sequential :string] [:maybe :string] :int] :boolean]}
  approves-claim?
  "Whether `answer`, the person's answer to an ask of `questions`, approves the claim at :design seq
   `n`: the whole of it is `Approve claim #n`, or it answers those questions one by one, each on its
   numbered line with any comment indented under it, and that is the choice of one. Words of the
   person's own that only quote it approve nothing."
  [questions answer n]
  (let [approval (str "(?i:approve claim #" n ")\\.?\\s*")
        ;; a question's line up to its choice, that choice, and the comment under it
        rows     (map-indexed (fn [i q] (str (java.util.regex.Pattern/quote (str (inc i) ". " (str/trim q) " — "))
                                             "([^\n]*)(?:\n   [^\n]*)*"))
                              questions)
        choices  (rest (re-matches (re-pattern (str (str/join "\n" rows) "()")) (str answer)))]
    (boolean (some #(re-matches (re-pattern approval) %) (cons (str/triml (str answer)) choices)))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  claim-design
  "The :design entry the drain's newest claim approval cites — what the drain establishes — or nil
   while no claim is approved."
  [w]
  (when-let [c (claim-approval w)]
    (ws/entry-at-seq (:project w) (:id w) (:design c))))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :string]]}
  claim-holders
  "The holders the drain's approved claim establishes — the elements its :design names in
   `:establishes` — sorted; none while no claim is approved."
  [w]
  (vec (sort (map str (keys (:establishes (claim-design w)))))))

(defn- census-laws
  "What a census keeps of a reading's fabric laws (`:laws`): `{:laws {:broken n :undecided m :rows
   [{:structure :law :key? :offenders count} | {:structure :law :key? :undecided how}]}}`, names
   as strings so a reading and its record compare equal — or nil when every law held."
  [rows]
  (when (seq rows)
    {:laws {:broken    (count (remove :undecided rows))
            :undecided (count (filter :undecided rows))
            :rows      (vec (for [r rows]
                              (cond-> {:structure (let [x (:structure r)] (if (keyword? x) (subs (str x) 1) (str x))) :law (str (:law r))}
                                (some? (:key r)) (assoc :key (let [k (:key r)] (if (keyword? k) (name k) (str k))))
                                (:undecided r)   (assoc :undecided (keyword (name (:undecided r))))
                                (not (:undecided r)) (assoc :offenders (count (:offenders r))))))}}))

(defn ^{:malli/schema [:function [:=> [:cat :map [:sequential :string]] :map]
                       [:=> [:cat :map [:sequential :string] [:maybe :int]] :map]]}
  census-of
  "Drain reading `reading` — the fabric's liveness reading of main — as a census over `holders`:
   the drain's generics are those `reading` lists whose holder is one of them (whether the claim
   is held by nido or declared in a canvas), its instances the claim rows of those generics.
   `:bound` counts them; one due, or unread, is `:due`, and `:remaining` counts those, whatever was
   raised against it: a rebuttal a due row names says the claim does not hold there, which is what
   the drain is to repair. An instance the reading reads `:moot` is exempt (D7), each with why: the
   design does not ask the claim of it, as when a rebuttal at demand disputes that it should. `:unbound`
   names the instances of those generics the reading flags as having left their role while
   holding — counted in no other figure — of the CURRENT claim only: an instance counts only when
   its held verdict (`:held-at`) is known and newer than `approved-at`, the instant (ms) of the
   drain's newest claim approval (nil: none approved, so any held verdict is newer). One last held
   before it, or held at no known instant, was retired with the claim the person changed (D15:
   every change to a generic's or a role's text, or a description, is a claim approval), not
   unbound by a fix. One whose element the reading says is gone from the model (`:element`
   `:absent`) lost its player to a deletion or a rename, not to a fix: it is named under `:absent`
   instead, present only when there is one — but only when the reading says it was taken over the
   project's whole code (`:whole-code?`), since from part of it an element read nowhere may be
   elsewhere. `:generics` carries each
   generic's statement, for the briefs that list instances. `:laws`, only when the reading breaks
   or could not decide some fabric law (`census-laws`), is main's whole model's — for a design nido
   holds, the only law check there is — and a reading, never a figure the drain's exit reads.
   `:computed` names the generics a rule answers rather than a judge — the reading's generic row
   says `:source \"computed\"`, or an instance row of it says `:computed` — present only when
   there is one: on a canvas drain each owes a graduation to a law at the drain's exit (D9,
   `graduation-owed`)."
  ([reading holders] (census-of reading holders nil))
  ([reading holders approved-at]
  (merge
  (let [hs   (set holders)
        gens (filter #(hs (str (:holder %))) (:generics reading))
        gid  (set (map (comp str :generic) gens))
        inst (filter #(and (= :claim (:kind %)) (gid (str (:instance-of %)))) (:nodes reading))
        due? #(#{:due :unread} (:status %))
        ex   (filter #(= :moot (:status %)) inst)
        due  (sort (map (comp str :node) (filter due? inst)))
        computed (into (sorted-set)
                       (concat (keep #(when (= "computed" (some-> (:source %) name)) (str (:generic %))) gens)
                               (keep #(when (:computed %) (str (:instance-of %))) inst)))
        left (for [u (get-in reading [:flags :unbound])
                   :when (and (gid (str (:generic u)))
                              (some? (:held-at u))
                              (or (nil? approved-at)
                                  (> (long (:held-at u)) (long approved-at))))]
               u)
        gone? #(and (true? (:whole-code? reading)) (= :absent (:element %)))
        named #(vec (sort (map (comp str :instance) %)))]
    (cond->
    {:bound     (count inst)
     :remaining (count due)
     :due       (vec due)
     :exempt    (vec (sort-by :instance (for [r ex] {:instance (str (:node r))
                                                     :why "the design does not ask the claim of it"})))
     :unbound   (named (remove gone? left))
     :generics  (into (sorted-map) (for [g gens] [(str (:generic g)) (str (:doc g))]))}
      (some gone? left) (assoc :absent (named (filter gone? left)))
      (seq computed)    (assoc :computed (vec computed))))
    (census-laws (:laws reading)))))

(defn ^{:malli/schema [:function
                       [:=> [:cat :any] [:vector :string]]
                       [:=> [:cat :any :int] [:vector :string]]]}
  newly-unbound
  "The instances drain `w`'s newest census reads unbound that an earlier one did not — what its
   coordinator is woken for, once. The earlier one is the census before it, or the one at seq
   `since`: the last whose unbound instances the coordinator was told of. No census at `since`
   leaves every unbound instance new."
  ([w]
   (newly-unbound w (or (:seq (last (butlast (censuses w)))) 0)))
  ([w since]
   (let [cs   (censuses w)
         told (some #(when (= since (:seq %)) %) cs)]
     (filterv (complement (set (:unbound told))) (:unbound (last cs))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe [:sequential :any]]]}
  stated-generics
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
   keeping it wanted by itself. Refuses a closed drain, a seq that is no :design entry of it or not
   the claim that waits on the person (`pending-claim`), and an approval with neither or both of
   `:held` and `:commit`. Answers the :claim-approved seq."
  [project ws-id {:keys [design held commit]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when (ws/closure w) (refuse! (str ws-id " is closed") {:ws-id ws-id}))
               (when-not (= :design (entry-kind-at w design))
                 (refuse! (str "Entry " design " is not a :design on " ws-id) {:ws-id ws-id :design design}))
               (when-not (= design (:seq (pending-claim w)))
                 (refuse! (str "Design " design " is not the claim that waits on the person on " ws-id
                               (if-let [p (pending-claim w)] (str ": that is design " (:seq p)) ", where none waits"))
                          {:ws-id ws-id :design design}))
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
  "nido's census reading (`census-of`) under the recipe it cites, which must be the current one.
   Answers its seq."
  [project ws-id {:keys [recipe remaining bound due exempt generics unbound absent laws computed]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (and recipe (= recipe (version w)))
                 (refuse! (str "A census cites the current recipe (" (version w) "), not " recipe)
                          {:ws-id ws-id :recipe recipe}))
               (append! (cond-> {:format :census :recipe recipe :remaining remaining
                         :bound (or bound (+ remaining (count exempt))) :due (vec due)
                         :exempt (vec exempt) :generics (into {} generics) :by :nido}
                         (seq unbound) (assoc :unbound (vec unbound))
                         (seq absent) (assoc :absent (vec absent))
                         (seq (:rows laws)) (assoc :laws laws)
                         (seq computed) (assoc :computed (vec computed)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  plan-slice!
  "The coordinator's :slice-planned: a BATCH of the drain's due instances — or, `:graduation true`,
   the drain's GRADUATION (D9), given no instance, refused unless the drain owes one
   (`graduation-owed`), whose batch is the graduation claim of each generic owed
   (`graduation-claim`): what its review must find holding. Refuses an empty batch otherwise, and one planned from
   any census but the newest citing the current recipe, naming an instance that census does not
   read due — the reading no longer produces it, it holds already, or it is exempt — resting on
   anything but a plan of this drain, or replacing a plan that is not open. Answers its seq."
  [project ws-id {:keys [instances rests-on start census replaces note graduation]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [newest (newest-census w)]
                 (when graduation
                   (when (seq instances)
                     (refuse! "A graduation plan holds no instance: it replaces computed generics with laws"
                              {:ws-id ws-id :instances (vec instances)}))
                   (when (empty? (graduation-owed w))
                     (refuse! (str ws-id " owes no graduation to plan") {:ws-id ws-id})))
                 (when (and (not graduation) (empty? instances))
                   (refuse! "A batch names at least one due instance" {:ws-id ws-id}))
                 (when-not (and newest (= census (:seq newest)))
                   (refuse! (str "A plan is made from the newest census of the current recipe ("
                                 (:seq newest) "), not " census)
                            {:ws-id ws-id :census census}))
                 (when-let [unknown (seq (remove (set (:due newest)) instances))]
                   (refuse! (str "Census " census " reads no due instance " (str/join ", " unknown)
                                 ": a batch is planned over the drain's due instances")
                            {:ws-id ws-id :instances (vec unknown)}))
                 (doseq [r rests-on] (must-cite! w r :slice-planned "Rested-on plan"))
                 (when replaces
                   (when-not (some #(= replaces (:seq %)) (open-plans w))
                     (refuse! (str "Plan " replaces " is not open, so it cannot be replaced")
                              {:ws-id ws-id :replaces replaces})))
                 (append! (cond-> {:format :slice-planned :rests-on (vec rests-on)
                                   :start (or start :after-landing) :census census :by :coordinator}
                            (seq instances) (assoc :instances (vec instances))
                            ;; its batch: the graduation claim of each generic owed, which the
                            ;; slice's review holds its tip to, as it does any batch's instances
                            graduation (assoc :graduation true
                                              :instances (mapv graduation-claim (graduation-owed w)))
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
                 (refuse! (str "No slice starts: " why)
                          ;; an open plan lacks only a recipe or a census, and may start once it has them
                          {:ws-id ws-id :plan plan-seq
                           :owed? (boolean (some #(= plan-seq (:seq %)) (open-plans w)))}))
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
   drain, a drain that is not autonomous, a slice that does not stand cleared (`cleared?`), and a
   slice whose :landing-granted entries, counted under the drain's append lock, already number `landing-request-cap`. A renewal names, as `:renews`,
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
               (when-not (cleared? w slice)
                 (refuse! (str slice " does not stand cleared by the drain's coordinator")
                          {:ws-id ws-id :slice slice}))
               (when (<= landing-request-cap (count (landing-requests w slice)))
                 (refuse! (str "nido requested " slice "'s landing " landing-request-cap
                               " times already: it is the person's to land")
                          {:ws-id ws-id :slice slice}))
               (append! (cond-> {:format :landing-granted :slice slice :by :nido}
                          renews (assoc :renews renews))))))

(defn- plan-of
  "The plan on `w` at `plan-seq`, as `plans` marks it, or nil."
  [w plan-seq]
  (first (filter #(= plan-seq (:seq %)) (plans w))))

(defn- slice-plan
  "The plan slice `slice-ws-id` of `w` was started from, or nil."
  [w slice-ws-id]
  (some->> (slices w) (filter #(= slice-ws-id (:ws-id %))) first :plan (plan-of w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  record-misfit!
  "A slice's :misfit on its drain: an instance of its batch the recipe does not establish as it
   stands. Refuses a slice of another drain, and an instance its batch does not hold. Answers its
   seq."
  [project ws-id {:keys [slice instance note]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [plan (slice-plan w slice)]
                 (when-not plan
                   (refuse! (str slice " is no slice of " ws-id) {:ws-id ws-id :slice slice}))
                 (when-not (some #{instance} (batch-held w plan))
                   (refuse! (str slice "'s batch holds no instance " instance) {:ws-id ws-id :instance instance}))
                 (append! {:format :misfit :slice slice :instance instance :note note :by :slice})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  move-instance!
  "The coordinator moving an instance between batches: `{:instance id :from plan-seq :to dest}`,
   dest a plan (`{:plan n}`, which names the instance), `:closing` — the drain's closing batch, any
   plan made after — or `:out` of every batch. A move never unbinds: the instance stays due in the
   drain's reading, so a drain whose moved-out instance is due cannot exit. Refuses a :from whose
   batch does not hold the instance, a move from no batch of an instance the newest census does
   not read due, and a destination plan that does not name it, or is the plan it leaves. Answers
   its seq."
  [project ws-id {:keys [instance from to]}]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (if from
                 (let [plan (plan-of w from)]
                   (when-not (and plan (some #{instance} (batch-held w plan)))
                     (refuse! (str "Plan " from "'s batch holds no instance " instance)
                              {:ws-id ws-id :instance instance :from from})))
                 (when-not (some #{instance} (:due (newest-census w)))
                   (refuse! (str "The newest census reads no due instance " instance)
                            {:ws-id ws-id :instance instance})))
               (when (map? to)
                 (let [dest (plan-of w (:plan to))]
                   (when-not (and dest (some #{instance} (:instances dest)) (not= from (:plan to)))
                     (refuse! (str "Plan " (:plan to) " is no other plan naming " instance)
                              {:ws-id ws-id :instance instance :to to}))))
               (append! (cond-> {:format :moved :instance instance :to to :by :coordinator}
                          from (assoc :from from))))))

(defn- misfit-blocker
  "The :blocker an escalated misfit `m` raises on its drain: the coordinator's question `asks`,
   in the context of the misfit's slice, instance and note."
  [m asks]
  {:format  :blocker
   :needs   asks
   :summary (str "Slice " (:slice m) " met " (if (:instance m) (str "instance " (:instance m)) (str "site " (:site m)))
                 " of its batch, which the drain's recipe does not establish as it stands (misfit #"
                 (:seq m) "): " (:note m))
   :after   (str "Your answer wakes the drain's coordinator, which acts on it for misfit #" (:seq m)
                 " — changing the claim or recipe, disputing the instance or moving it off its batch."
                 " Until then the escalation stays open.")})

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  answer-misfit!
  "The coordinator's answer to an open misfit, by D7: `{:as :design-change :design n}` — the
   claim changed, citing the drain's newer :design entry; `{:as :disputed :rebuttal why}` — what
   disputes the misfit, which takes nothing off the census: the instance stays due while the reading
   reads it so; `{:as :moved :move n}` —
   the :moved entry that took the misfit's instance off its batch, which stays due; or
   `{:as :escalated :asks s}` — the person's to answer: it first appends, under the same lock, a
   :blocker on the drain asking s about the misfit (`misfit-blocker`), which the answer cites as
   :blocker, so the escalation stays among `open-escalations` until a :blocker-answered names it.
   Refuses a :design that is no :design entry of the drain, a :move that is no :moved naming the
   misfit's instance, and the legacy :proposed and :carved answers older ledgers hold; a refused
   answer appends nothing. Answers the :misfit-answered seq."
  [project ws-id misfit-seq answer]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (let [m (first (filter #(= misfit-seq (:seq %)) (open-misfits w)))]
                 (when-not m
                   (refuse! (str "Misfit " misfit-seq " is not open") {:ws-id ws-id :misfit misfit-seq}))
                 (case (:as answer)
                   ;; Read from older ledgers only: no answer is written in them now.
                   (:proposed :carved)
                   (refuse! (str "A misfit is answered by D7 — :design-change, :disputed, :moved or :escalated — not "
                                 (:as answer))
                            {:ws-id ws-id :misfit misfit-seq :as (:as answer)})
                   :design-change (must-cite! w (:design answer) :design "Design")
                   :moved (when-not (some #(and (= (:move answer) (:seq %)) (= (:instance m) (:instance %)))
                                          (moves w))
                            (refuse! (str "Entry " (:move answer) " is no move of " (:instance m))
                                     {:ws-id ws-id :move (:move answer)}))
                   nil)
                 (let [answered {:format :misfit-answered :misfit misfit-seq :answer answer :by :coordinator}]
                   (if (= :escalated (:as answer))
                     (let [blocker (misfit-blocker m (:asks answer))]
                       ;; Both shapes are asked before the first append, so a refusal leaves neither.
                       (valid! blocker)
                       (valid! (assoc answered :blocker 1))
                       (append! (assoc answered :blocker (append! blocker))))
                     (append! answered)))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any] :any]}
  clear-slice!
  "The coordinator clearing a slice of this drain for landing. An instance it leaves behind is
   moved off its batch (`move-instance!`), never named here. Answers the :slice-cleared seq."
  [project ws-id slice-ws-id]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when-not (some #(= slice-ws-id (:ws-id %)) (slices w))
                 (refuse! (str slice-ws-id " is no slice of " ws-id) {:ws-id ws-id :slice slice-ws-id}))
               (append! {:format :slice-cleared :slice slice-ws-id :by :coordinator}))))

(defn ^{:malli/schema [:=> [:cat :project/id :any :any] [:maybe :string]]}
  unreturnable
  "Why slice `slice-ws-id` of drain `w` may not be returned to its conductor now, or nil when it
   may: the drain is closed, it is no slice of the drain, it has landed — its ledger says so, or the
   core holds a unit of it merged — it is closed, or its landing is under way (`landing-grants`),
   which words asking for more work could make push while its PR is in the merge queue. Closed is
   `ws/shut?`: a Done or a Drop closes a workstream in the core before its ledger says so."
  [project w slice-ws-id]
  (cond
    (ws/shut? project (:id w))
    (str (:id w) " is closed")
    (not (some #(= slice-ws-id (:ws-id %)) (slices w)))
    (str slice-ws-id " is no slice of " (:id w))
    (or (ws/stands-landed? project slice-ws-id) (some :merged? (ws/units project slice-ws-id)))
    (str slice-ws-id " has landed")
    (ws/shut? project slice-ws-id)
    (str slice-ws-id " is closed")
    (:under-way? (landing-grants project w slice-ws-id))
    (str slice-ws-id "'s landing is under way: it may be in the merge queue, and more work on it now "
         "could push over its landing. Return it if the landing fails")))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :any :any] :any]}
  return-slice!
  "The coordinator returning a slice of this drain to its own conductor with `note`, what it still
   owes. Refuses a blank note and whatever `unreturnable` names, read under the drain's append
   lock. A clearance given before it stands no more (`cleared?`). Answers the :slice-returned seq."
  [project ws-id slice-ws-id note]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when (str/blank? (str note))
                 (refuse! "A return says what the slice still owes" {:ws-id ws-id :slice slice-ws-id}))
               (when-let [why (unreturnable project w slice-ws-id)]
                 (refuse! why {:ws-id ws-id :slice slice-ws-id}))
               (append! {:format :slice-returned :slice slice-ws-id :note (str/trim (str note))
                         :by :coordinator}))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] [:vector :string]]}
  unbatched
  "The due instances of drain `w`'s newest census no started batch holds — its residue, derived:
   a new match among them — less those a slice closed without landing held, which a batch given up
   on holds no more."
  [project w]
  (let [held (into #{} (mapcat #(batch-held w %))
                   (filter #(and (= :started (:state %))
                                 (let [sw (ws/read-ws project (:slice %))]
                                   (not (and sw (ws/closure sw) (not (ws/stands-landed? project (:slice %)))))))
                           (plans w)))]
    (filterv (complement held) (:due (newest-census w)))))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :string]]}
  moved-out-due
  "The instances moved out of every batch (`:out`) that the newest census still reads due: why a
   drain whose batches all landed has not exited."
  [w]
  (let [to (moved-to w)]
    (filterv #(= :out (to %)) (:due (newest-census w)))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  graduation-claim
  "The id of the claim a graduation commit states beside the law that replaces computed generic
   `g` — `<g>-graduated`, in the generic's namespace: that the law enforces of every element in the
   generic's role what the generic's instances did. A graduation plan's batch is these claims
   (`plan-slice!`), so the slice's review holds its tip to each (:must-hold): it is the review that
   judges the law's meaning, which no reading of the commit's text decides."
  [g]
  (str g "-graduated"))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  graduation
  "The :graduated entry recording drain `w`'s graduation under its current claim — the newest one
   written after its newest claim approval — stamped with :seq, or nil."
  [w]
  (let [after (or (:seq (claim-approval w)) 0)]
    (last (filter #(> (:seq %) after) (entries-in w :graduated)))))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :string]]}
  graduation-owed
  "The computed generics drain `w`'s exit owes a GRADUATION for (D9), sorted: every generic a census
   taken since its newest claim approval read computed (`census-of`'s `:computed`) — read across
   those censuses, not the newest alone, since the graduation removes the generic from the reading
   it replaces with a law. Only a canvas drain — its claim approved by the canvas commit that landed
   it — owes one: a design nido holds carries no rules, so its guard stays judged. A :graduated
   since that approval settles the generics it names and no other: one a later census first reads
   computed is owed a graduation of its own."
  [w]
  (let [a     (claim-approval w)
        since (fn [es] (filter #(> (:seq %) (:seq a)) es))]
    (if (nil? (:commit a))
      []
      (vec (sort (reduce disj
                         (into #{} (mapcat :computed) (since (censuses w)))
                         (mapcat :generics (since (entries-in w :graduated)))))))))

(defn ^{:malli/schema [:function
                       [:=> [:cat :project/id :workstream/id :string] :any]
                       [:=> [:cat :project/id :workstream/id :string [:maybe [:sequential :string]]] :any]]}
  record-graduation!
  "The coordinator's :graduated: `commit`, the canvas-only commit on main naming the drain that
   replaced each computed generic it owes a graduation for with a law — which the lane has checked —
   and the generics it graduated. `checked`, when given, is the set of generics the lane checked the
   commit replaces: only those of them still owed are recorded, so a generic a census first read
   computed after the check stays owed. Refuses a closed drain and one that owes no graduation the
   commit was checked for. Answers its seq."
  ([project ws-id commit] (record-graduation! project ws-id commit nil))
  ([project ws-id commit checked]
  (in-drain! project ws-id
             (fn [{:keys [w append!]}]
               (when (ws/closure w) (refuse! (str ws-id " is closed") {:ws-id ws-id}))
               (let [owed (cond->> (graduation-owed w)
                            (some? checked) (filterv (set checked)))]
                 (when (empty? owed)
                   (refuse! (str ws-id " owes no graduation: no computed generic of a canvas claim waits on one")
                            {:ws-id ws-id}))
                 (append! {:format :graduated :commit (str commit) :generics owed :by :coordinator}))))))

(defn ^{:malli/schema [:function
                       [:=> [:cat :project/id :workstream/id [:enum :person :nido]] :any]
                       [:=> [:cat :project/id :workstream/id [:enum :person :nido] [:maybe :string]] :any]
                       [:=> [:cat :project/id :workstream/id [:enum :person :nido] [:maybe :string]
                             [:maybe [:sequential :string]]] :any]]}
  observe-exit!
  "The exit observed against the newest census under the current recipe, which must read zero —
   every instance of the claim live on main, or exempt (`exit-holds?`) — `by` the person, or by
   :nido closing an autonomous drain, whose mode it then checks under the same lock. A drain that
   owes a graduation (`graduation-owed`) is refused (:graduation-owed) unless `graduated` names the
   commit that made it — the person's, which the lane has checked — and a `graduated` given where
   none is owed is refused. The observation names the graduation commit, given or recorded — each of
   them, comma-separated, where the claim's generics graduated in more than one. `checked`, when
   given, is the set of generics the lane checked `graduated` replaces: a generic owed now that is
   not among them — one a census first read computed after the check — is refused (:graduation-owed)
   as owed. Answers the :exit-observed seq."
  ([project ws-id by] (observe-exit! project ws-id by nil))
  ([project ws-id by graduated] (observe-exit! project ws-id by graduated nil))
  ([project ws-id by graduated checked]
   (in-drain! project ws-id
              (fn [{:keys [w append!]}]
                (let [c    (newest-census w)
                      owed (graduation-owed w)
                      after   (or (:seq (claim-approval w)) 0)
                      commits (distinct (cond-> (mapv :commit (filter #(> (:seq %) after) (entries-in w :graduated)))
                                          graduated (conj (str graduated))))]
                  (when-not (exit-holds? w)
                    (refuse! (str "The drain's newest census reads " (if c (:remaining c) "nothing")
                                  " remaining, not zero"
                                  (when-let [due (seq (:due c))] (str ": " (str/join ", " due) " still due")))
                             {:ws-id ws-id}))
                  (when (and (= :nido by) (not= :autonomous (:mode (autonomy w))))
                    (refuse! (str ws-id " is not autonomous: its close is the person's") {:ws-id ws-id}))
                  (when-let [unchecked (and graduated (some? checked)
                                            (seq (remove (set checked) owed)))]
                    (refuse! (str ws-id "'s exit owes a graduation " graduated " was not checked for: "
                                  (str/join ", " unchecked)
                                  " computed since — each becomes a law by a canvas-only commit on main naming the drain (D9)")
                             {:ws-id ws-id :reason :graduation-owed :generics (vec unchecked)}))
                  (when (and (seq owed) (nil? graduated))
                    (refuse! (str ws-id "'s exit owes a graduation: " (str/join ", " owed)
                                  " computed — each becomes a law by a canvas-only commit on main naming the drain"
                                  " (D9), given to the close as :graduated <commit> or recorded by the coordinator")
                             {:ws-id ws-id :reason :graduation-owed :generics owed}))
                  (when (and graduated (empty? owed))
                    (refuse! (str ws-id " owes no graduation, so none is given to its close") {:ws-id ws-id}))
                  (append! (cond-> {:format :exit-observed :census (:seq c) :by by}
                             (:exit (charter w)) (assoc :exit (:exit (charter w)))
                             (seq commits) (assoc :graduated (str/join ", " commits)))))))))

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
