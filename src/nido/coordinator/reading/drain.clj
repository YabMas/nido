(ns nido.coordinator.reading.drain
  "Where a drain and its slices stand on their recipes, read off the ledgers they are handed: a
   drain's claim, recipe, censuses, mode, clearances, moves and landing requests; and a slice's
   review, whether it may land, and its position.

   A drain's position is its own ledger's alone. A slice's joins its ledger with what its drain says
   of it (`said-of`) and its units, both handed in, so a caller holding those as something other than
   a drain's ledger hands the same facts. A slice whose own ledger closed it for good reads neither:
   nothing its drain does afterwards moves it.

   record-drain and record-workstream answer the work plane's readers from here."
  (:require
   [clojure.string :as str]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.phase :as phase]
   [nido.coordinator.reading.standing :as standing]))

(defn- newest-read
  "The newest entry of `kind` that reads, or nil."
  [ledger kind]
  (ledger/newest-where ledger kind some?))

;; ── the drain's records ──────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  slice-birth
  "The slice's :slice birth entry — its drain, starting recipe version and plan — or nil."
  [ledger]
  (first (ledger/of-kind ledger :slice)))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  recipe
  "The drain's current recipe — its newest :recipe entry, stamped with :seq — or nil."
  [ledger]
  (newest-read ledger :recipe))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  version
  "The drain's recipe version: the seq of its newest :recipe entry, or nil while it has none."
  [ledger]
  (:seq (recipe ledger)))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  proposals
  "Every recipe proposal, oldest first, each marked with how it stands in `:standing`: :approved (a
   :recipe cites it), :rejected (a :recipe-rejected cites it — its `:rejection` the person's
   reason), :pending (newer than the current recipe and neither), or :passed-over (older than the
   current recipe and neither). `:approved?` says whether a :recipe cites it."
  [ledger]
  (let [approved (into #{} (map :proposal) (ledger/of-kind ledger :recipe))
        rejected (into {} (map (juxt :proposal :reason)) (ledger/of-kind ledger :recipe-rejected))
        v        (or (version ledger) 0)]
    (mapv (fn [p]
            (let [n (:seq p)]
              (cond
                (contains? approved n) (assoc p :approved? true :standing :approved)
                (contains? rejected n) (assoc p :approved? false :standing :rejected :rejection (rejected n))
                (> n v)                (assoc p :approved? false :standing :pending)
                :else                  (assoc p :approved? false :standing :passed-over))))
          (ledger/of-kind ledger :recipe-proposed))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  pending-proposals
  "The proposals no approval or rejection has taken — newer than the current recipe, none approved
   since."
  [ledger]
  (filterv #(= :pending (:standing %)) (proposals ledger)))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  newest-census
  "The newest census reading citing the current recipe, or nil."
  [ledger]
  (when-let [v (version ledger)]
    (ledger/newest-where ledger :census #(= v (:recipe %)))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  claim-approval
  "The drain's newest :claim-approved — the claim it establishes, approved as design — stamped with
   :seq, or nil while none is."
  [ledger]
  (newest-read ledger :claim-approved))

(defn ^{:malli/schema [:=> [:cat :Ledger] :any]}
  pending-claim
  "The drain's CLAIM waiting on the person: its newest :design entry, stamped with :seq, written
   after its newest claim approval (or with none), that establishes something (`:establishes`) —
   the claim the drain's Design stage envisioned. nil when there is none."
  [ledger]
  (let [after (or (:seq (claim-approval ledger)) 0)]
    (when (some #(and (= :design (:kind %)) (> (:seq %) after)) (:entries ledger))
      (ledger/newest-where ledger :design #(and (> (:seq %) after) (seq (:establishes %)))))))

(defn- of-slice
  "What `ledger`, a drain's, holds of `kind` about slice `slice-id` for the phase that slice is in,
   opened at `opened` (`phase/opened-at`, nil in its first), oldest first: a clearance, a return or a
   landing request is of the landing it was made for, and says nothing of the next phase's."
  [ledger kind slice-id opened]
  (filterv #(and (= slice-id (:slice %)) (phase/made-since? opened %)) (ledger/of-kind ledger kind)))

(defn ^{:malli/schema [:=> [:cat :Ledger :any [:maybe :string]] :any]}
  standing-returns
  "The coordinator's returns of slice `slice-id`, in the phase opened at `opened`, that still stand —
   each :slice-returned of it newer than its newest clearance — oldest first."
  [ledger slice-id opened]
  (let [cleared (or (:seq (last (of-slice ledger :slice-cleared slice-id opened))) 0)]
    (filterv #(> (:seq %) cleared) (of-slice ledger :slice-returned slice-id opened))))

(defn ^{:malli/schema [:=> [:cat :Ledger :any [:maybe :string]] :any]}
  cleared?
  "Whether the slice `slice-id` stands cleared: the coordinator cleared it, in the phase it is in,
   opened at `opened`, and has not returned it since."
  [ledger slice-id opened]
  (boolean (and (seq (of-slice ledger :slice-cleared slice-id opened))
                (empty? (standing-returns ledger slice-id opened)))))

(defn ^{:malli/schema [:=> [:cat :Ledger :any [:maybe :string]] :any]}
  landing-requests
  "nido's :landing-granted entries on the drain for slice `slice-id`'s landing of the phase it is in,
   opened at `opened`, oldest first."
  [ledger slice-id opened]
  (of-slice ledger :landing-granted slice-id opened))

(def landing-request-cap
  "How many times nido requests one slice's landing, in each phase it lands in: past it, landing the slice is the person's."
  3)

(defn ^{:malli/schema [:=> [:cat :any :any] [:vector :string]]}
  batch-held
  "The instances plan `plan`'s batch holds now, after the drain's `moves`, oldest first: its
   instances, in its order, less those whose newest move touching this plan took them off it
   (`:from` its seq), wherever it sent them — a later move back onto it (`:to {:plan seq}`) holds it
   again. A move off another batch, or naming another instance, takes nothing off. The one reading of
   a slice's scope: its brief, its review's must-hold and its readiness read it."
  [plan moves]
  (let [n    (:seq plan)
        last (reduce (fn [m mv]
                       (cond
                         (= {:plan n} (:to mv)) (assoc m (:instance mv) :on)
                         (= n (:from mv))       (assoc m (:instance mv) :off)
                         :else                  m))
                     {} moves)]
    (filterv #(not= :off (last %)) (:instances plan))))

;; ── where the drain stands ───────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :Ledger] :keyword]}
  drain-standing
  "Where the drain stands beneath its pending proposals — read off its records alone. The claim
   comes first: :claim-proposed while a claim its Design stage envisioned waits on the person's
   approval (`pending-claim`, a newer claim included), :claim-owed while no claim was ever approved
   — then :drain-chartered with no recipe version, else :awaiting-census with no census under it,
   :drain-exhausted at zero with no instance unbound (`exit-holds?`), :draining otherwise. The one
   reading of it: `drain-position` answers it whenever no proposal is pending, and view-drains marks
   the drain's phase step by it."
  [ledger]
  (let [census (newest-census ledger)]
    (cond
      (pending-claim ledger)         :claim-proposed
      (nil? (claim-approval ledger)) :claim-owed
      (nil? (version ledger))        :drain-chartered
      (nil? census)                  :awaiting-census
      (and (zero? (:remaining census)) (empty? (:unbound census))) :drain-exhausted
      :else                          :draining)))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  exit-holds?
  "Whether the drain's exit holds: its newest census under the current recipe reads zero — every
   instance of its claim live in the reading of main, or exempt, an instance moved out of every
   batch or to the closing batch included — and names no instance UNBOUND: one that left its role
   while holding, which says the role's description is unstable, so the claim no longer says what
   was drained until the role is restated or the instance disputed. The one reading of a drain's
   exit: its close, nido's close of an autonomous drain and its placement read it."
  [ledger]
  (let [c (newest-census ledger)]
    (boolean (and c (zero? (:remaining c)) (empty? (:unbound c))))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :map]}
  autonomy
  "The drain's mode, read off its ledger alone. Autonomy is granted on the drain's CLAIM — what it
   establishes, approved as design (`claim-approval`) — not on a recipe version: a recipe is the
   method, every version of it the person signs off, and a signed-off recipe change keeps the drain
   autonomous (D15). So `{:mode :autonomous :version v :claim c}` while the newest of its
   :autonomy-granted and :autonomy-revoked entries is a grant citing claim c, c is the drain's
   current claim approval and v its recipe version; otherwise `{:mode :supervised}`, with
   `:lapsed-from` the claim approval a newest grant cites when a newer claim was approved since —
   or the recipe version a grant from before claims cites, which lapsed when the drain's claim was
   first approved. A drain with neither entry is supervised, so every drain starts supervised."
  [ledger]
  (let [newest (last (filter #(#{:autonomy-granted :autonomy-revoked} (:kind %)) (:entries ledger)))
        grant  (when (= :autonomy-granted (:kind newest))
                 (ledger/entry-at ledger :autonomy-granted (:seq newest)))
        c      (:seq (claim-approval ledger))
        v      (version ledger)]
    (cond
      (nil? grant)                    {:mode :supervised}
      (and c (= c (:claim grant)) v)  {:mode :autonomous :version v :claim c}
      :else                           {:mode :supervised
                                       :lapsed-from (or (:claim grant) (:recipe grant))})))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  autonomous?
  "Whether the drain is autonomous now (`autonomy`)."
  [ledger]
  (= :autonomous (:mode (autonomy ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:vector :string]]}
  graduation-owed
  "The computed generics the drain's exit owes a GRADUATION for (D9), sorted: every generic a census
   taken since its newest claim approval read computed (`:computed`) — read across those censuses,
   not the newest alone, since the graduation removes the generic from the reading it replaces with
   a law. Only a canvas drain — its claim approved by the canvas commit that landed it — owes one: a
   design nido holds carries no rules, so its guard stays judged. A :graduated since that approval
   settles the generics it names and no other: one a later census first reads computed is owed a
   graduation of its own."
  [ledger]
  (let [a     (claim-approval ledger)
        since (fn [es] (filter #(> (:seq %) (:seq a)) es))]
    (if (nil? (:commit a))
      []
      (vec (sort (reduce disj
                         (into #{} (mapcat :computed) (since (ledger/of-kind ledger :census)))
                         (mapcat :generics (since (ledger/of-kind ledger :graduated)))))))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :keyword]}
  drain-position
  "Where the drain stands on the drain recipe — its claim first, :claim-proposed or :claim-owed
   (`drain-standing`) whatever recipe proposal is pending, then :recipe-proposed while one is,
   otherwise its drain-standing, except that an exhausted drain the person made autonomous is
   :drain-closing, nido's to close rather than the person's, while its exit holds (`exit-holds?`)
   and it owes no graduation (`graduation-owed`) — one that owes one stays :drain-exhausted, since
   nido's drain pass does not close it until the graduation is recorded."
  [ledger]
  (let [standing (drain-standing ledger)]
    (cond
      (#{:claim-proposed :claim-owed} standing)                    standing
      (seq (pending-proposals ledger))                             :recipe-proposed
      (and (= :drain-exhausted standing) (autonomous? ledger)
           (exit-holds? ledger) (empty? (graduation-owed ledger))) :drain-closing
      :else                                                        standing)))

(defn ^{:malli/schema [:=> [:cat :Ledger] :map]}
  drain-placement
  "What places the drain on its recipe, as `reading.pipeline/of` is handed it: its :position, and the
   seqs of the records a person may owe a move over — the :proposal pending approval, the :claim
   awaiting it, the newest :census under the current recipe."
  [ledger]
  {:position (drain-position ledger)
   :proposal (:seq (last (pending-proposals ledger)))
   :claim    (:seq (pending-claim ledger))
   :census   (:seq (newest-census ledger))})

;; ── whether a slice has landed ───────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  between-phases?
  "Whether the workstream is closed between phases: one landed and the next waits on its gate."
  [ledger]
  (= :between-phases (:outcome (standing/closure ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  landed?
  "Whether the workstream stands landed, all of it: it is closed done, or its ledger holds a :merged
   of the phase it is in and its governing design plans none after that. The merge of a phase that is
   not the plan's last leaves it unlanded, between phases and through the next. One reopened after it
   landed stands landed still (`reopened?` tells it)."
  [ledger]
  (let [entries (:entries ledger)]
    (boolean (or (= :done (:outcome (standing/closure ledger)))
                 (and (some #(and (= :merged (:kind %)) (phase/since-opened? entries %)) entries)
                      (not (between-phases? ledger))
                      (= :done (phase/landing-outcome (standing/governing-design ledger) entries)))))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  reopened?
  "Whether the workstream is open because it was reopened: it is closed no more, and no :merged came
   after its newest :reopened. A phase opened by its gate is the plan going on, not a reopening."
  [ledger]
  (let [newest (fn [k] (:seq (last (filter #(= k (:kind %)) (:entries ledger))) 0))]
    (and (nil? (standing/closure ledger))
         (> (newest :reopened) (newest :merged)))))

;; ── a slice, beside what its drain says of it ────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :any] [:vector :any]]}
  rests-unlanded
  "The plans `plan` rests on (`:rests-on`) that `landed-plan?` does not say were started as a slice
   that stands landed."
  [plan landed-plan?]
  (vec (remove landed-plan? (:rests-on plan))))

(defn ^{:malli/schema [:=> [:cat :Ledger :any [:maybe :string] :any :any] :map]}
  said-of
  "What a drain's `ledger` says of its slice `slice-id`, in the phase opened at `opened` and started
   from plan `plan-seq`, each a delay:
   :cleared? it stands cleared, :autonomous? the drain is, :requests how many times nido requested
   its landing, :batch the instances its plan's batch holds now, nil when that plan cannot be read,
   and :unlanded the plans its plan rests on that no slice standing landed was started from.
   `landed?` answers whether the workstream of an id stands landed."
  [ledger slice-id opened plan-seq landed?]
  (let [plan    (delay (when plan-seq (ledger/cited ledger plan-seq)))
        started (delay (into {} (map (juxt :plan :ws-id)) (ledger/of-kind ledger :slice-started)))]
    {:cleared?    (delay (cleared? ledger slice-id opened))
     :autonomous? (delay (autonomous? ledger))
     :requests    (delay (count (landing-requests ledger slice-id opened)))
     :batch       (delay (some-> @plan (batch-held (ledger/of-kind ledger :moved))))
     :unlanded    (delay (rests-unlanded @plan #(some-> (@started %) landed?)))}))

(defn ^{:malli/schema [:=> [:cat :Ledger :any] :boolean]}
  slice-review-passed?
  "Whether the slice's NEWEST :review of its batch (`{:batch {:plan p :instances [...]}}`) passed:
   its status :clean or :converged, and the instances it held the slice to cover every instance of
   `batch`, what the batch holds now, nil when its drain or plan cannot be read. A move off the batch
   leaves a pass standing; a move onto it adds an instance no review held the slice to, so it is
   reviewed again; a newer recipe version is method under the same claim, and moves nothing. A review
   of an earlier phase says nothing of the one the slice is in. A newer review that ended unresolved withdraws an older pass; one that cites no batch judged the slice
   against nothing. False for a workstream that is no slice."
  [ledger batch]
  (let [r (when (slice-birth ledger) (ledger/newest-where ledger :review #(and (:batch %) (phase/since-opened? (:entries ledger) %))))]
    (boolean (and r batch
                  (#{:clean :converged} (:status r))
                  (every? (set (get-in r [:batch :instances])) batch)))))

(defn ^{:malli/schema [:=> [:cat :Ledger :any] :any]}
  slice-unlandable
  "Why the slice may not land yet, or nil when it may (nil for a workstream that is no slice):
   {:reason :rests-unlanded :rests-on [plan …]} while a plan its plan rests on was not started as a
   slice that stands landed, else {:reason :not-ready} until `slice-review-passed?` — each with
   :message. `drain` is what its drain says of it (`said-of`), nil when that cannot be read; its
   :batch and :unlanded alone are asked."
  [ledger {:keys [batch unlanded]}]
  (when (slice-birth ledger)
    (let [id (:id ledger)]
      (if-let [rests (seq (force unlanded))]
        {:reason :rests-unlanded :rests-on (vec rests)
         :message (str id " rests on plans not yet landed: " (str/join ", " rests))}
        (let [held (force batch)]
          (when-not (slice-review-passed? ledger held)
            {:reason :not-ready
             :message (str id " has not passed a review of its batch as it holds it now"
                           (when held (str " (" (str/join ", " held) ")")))}))))))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  landing-under-way?
  "Whether a slice whose `units` these are has a landing under way: one holds the :merge grant, and
   no unit holding it has that grant's landing failed — the grant is the workstream's, so a failed
   turn of any of its units fails it."
  [units]
  (let [granted (filter :granted? units)]
    (boolean (and (seq granted) (not-any? :landing-failed? granted)))))

(defn ^{:malli/schema [:=> [:cat :Ledger] :boolean]}
  slice-closed?
  "Whether the slice's own ledger closed it for good: closed, and not :between-phases, which its
   drain still counts open. One opened again is not closed."
  [ledger]
  (let [closed (standing/closure ledger)]
    (boolean (and closed (not= :between-phases (:outcome closed))))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :keyword]}
  slice-position
  "Where the slice stands on the slice recipe. `held` is what its ledger does not say, each a value
   or a delay: :units, its units as record-workstream's `units` answers them, and :drain, what its
   drain says of it (`said-of`), nil when the drain cannot be read.

   :slice-closed once its own ledger closed it for good (`slice-closed?`), which asks neither;
   :slice-landing while its landing is under way (`landing-under-way?`), whoever gave the grant and
   whatever the drain's mode, which is no person's move; else, once its drain cleared it,
   :slice-autonomous while the drain is autonomous, nido has requested its landing fewer than
   `landing-request-cap` times and `slice-unlandable` admits it — nido's move — and :slice-cleared
   otherwise — the person's, as on a supervised drain; else :slice-reviewed once its newest review of
   its batch passed (`slice-review-passed?`), else :slice-implemented once its current generation
   records its implementation completed, else :implementing once it records a layer, else
   :slice-started — each in the phase the slice is in, an earlier one's records placing nothing. A
   slice owes no intent, baseline or design: its plan on the drain and its recipe
   version are its yardstick."
  [ledger {:keys [units drain]}]
  (if (slice-closed? ledger)
    :slice-closed
    (let [{:keys [cleared? autonomous? requests batch] :as drain} (force drain)]
      (cond
        (and drain (landing-under-way? (force units))) :slice-landing
        (and drain (force cleared?))
        (if (and (force autonomous?)
                 (< (force requests) landing-request-cap)
                 (nil? (slice-unlandable ledger drain)))
          :slice-autonomous
          :slice-cleared)
        (slice-review-passed? ledger (force batch)) :slice-reviewed
        (some #(and (= :implementation-completed (:kind %)) (phase/since-opened? (:entries ledger) %))
              (ledger/current-span (:entries ledger)))
        :slice-implemented
        (some #(and (= :layer-completed (:kind %)) (phase/since-opened? (:entries ledger) %)) (:entries ledger))
        :implementing
        :else :slice-started))))

(defn ^{:malli/schema [:=> [:cat :Ledger :map] :map]}
  slice-placement
  "What places the slice on its recipe, as `reading.pipeline/of` is handed it: its :position
   (`slice-position`, over the same `held`), and beside it :review-passed?, whether its newest review
   of its batch passed against the batch as its drain holds it now (`slice-review-passed?`). That is
   absent where the batch cannot be read, and for a slice its own ledger closed, which asks nothing of
   its drain."
  [ledger {:keys [drain] :as held}]
  (let [at    (slice-position ledger held)
        batch (when-not (= :slice-closed at) (some-> (:batch (force drain)) force))]
    (cond-> {:position at}
      batch (assoc :review-passed? (slice-review-passed? ledger batch)))))
