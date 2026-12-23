(ns nido.coordinator.record.establish
  "An Establish workstream's records, all on its own ledger: its :establish birth naming the
   candidate pattern it stress-tests, each :establish-proposed outcome its session proposes —
   invalidated with the counterexample, or established with the pattern as it now stands, the edge
   cases it covers, what it leverages and a census counter a drain may start from — each
   :establish-rejected naming the proposal it declines and the person's reason, and the one
   :establish-concluded by which the person confirms a proposal.

   READ, NEVER STORED. A workstream is an Establish workstream because its ledger holds an
   :establish birth entry; its outcome is the proposal its :establish-concluded cites, and it has
   none until then. What the records say is `nido.coordinator.reading.establish`'s, over the ledger
   fetched here.

   Every kind here is appended only through this namespace (`workstream/appending-establish!`
   refuses anything else, and the generic appends refuse these kinds), under the workstream's
   append lock, each append refusing a workstream that is no Establish one and checking what it
   cites. Each kind's shape is the record vocabulary's (`report/event-schemas`); the appends take
   values their caller has already parsed, and answer `{:seq n}` or a named refusal
   `{:refused k :why s}` — never a throw for a refusal. Whether the commits an established proposal
   names are held on main is the lane's to check, not this one's: the conclusion's append calls its
   caller's decision under the lock, so the lane decides, and acts on the core, on the ledger the
   append is made to."
  (:require
   [nido.coordinator.reading.establish :as reading]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.record.workstream :as ws]))

;; ── reading ─────────────────────────────────────────────────────────────────

(defn- rows-of [w kind]
  (filter #(= kind (:kind %)) (:entries w)))

(defn- entries-in
  "Every entry of `kind` on `w`, oldest first, read and stamped with :seq/:at."
  [w kind]
  (into [] (keep #(ws/entry-at-seq (:project w) (:id w) (:seq %))) (rows-of w kind)))

(defn- ledger-of
  "`w`'s ledger, its entries read as `entries-in` reads them, for the pure reading."
  [w]
  (ledger/read-by (:project w) (:id w) (:entries w) #(ws/entry-at-seq (:project w) (:id w) %)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  establish?
  "Whether `w` is an Establish workstream: its ledger holds an :establish birth entry."
  [w]
  (reading/establish? (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :EstablishBirth]]}
  birth
  "The :establish birth entry, or nil."
  [w]
  (some-> (first (entries-in w :establish)) (select-keys [:format :candidate :by])))

(defn- concluded-seq
  "The proposal seq the :establish-concluded cites, or nil while none is concluded."
  [w]
  (:proposal (first (entries-in w :establish-concluded))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  proposals
  "Every :establish-proposed entry, oldest first, each with how it stands in `:standing`: :pending,
   :rejected — its `:rejection` the person's reason — or :concluded (`reading/proposals`)."
  [w]
  (reading/proposals (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  pending-proposal
  "The proposal awaiting the person — the newest :establish-proposed that no rejection or
   conclusion cites, while none is concluded — or nil (`reading/pending-proposal`)."
  [w]
  (reading/pending-proposal (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  conclusion
  "The concluded outcome — the proposal the :establish-concluded cites, stamped with its own :seq
   and the conclusion's as `:concluded` — or nil while none is concluded (`reading/conclusion`)."
  [w]
  (reading/conclusion (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  establish-position
  "Where an Establish workstream stands on its outcome — :established, :invalidated,
   :establish-proposed or :closed-unconcluded — or nil while it is open and still stress-testing, and
   for a workstream that is no Establish one (`reading/establish-position`)."
  [w]
  (reading/establish-position (ledger-of w)))

;; ── appending ───────────────────────────────────────────────────────────────

(defn- refused [k why] {:refused k :why why})

(defn- in-establish
  "Answer `f` of `{:w :append!}` under the workstream's append lock, or the :not-establish refusal
   for a workstream that is no Establish one."
  [project ws-id f]
  (ws/appending-establish!
   project ws-id
   (fn [{:keys [w] :as ctx}]
     (if (establish? w)
       (f ctx)
       (refused :not-establish (str ws-id " is not an Establish workstream"))))))

(defn- pending-is
  "nil when `proposal-seq` is the proposal awaiting the person on `w`, else its refusal."
  [w proposal-seq]
  (cond
    (concluded-seq w)
    (refused :concluded (str (:id w) " is concluded already"))
    (not= proposal-seq (:seq (pending-proposal w)))
    (refused :not-pending (str "Proposal " proposal-seq " is not the one awaiting the person on " (:id w)))))

(defn ^{:malli/schema [:=> [:cat :project/id [:string {:min 1}]] :workstream/id]}
  start-establish!
  "Mint an Establish workstream: its :establish birth naming the candidate pattern. Answers the
   new workstream's id."
  [project candidate]
  (let [w (ws/create! project {:external-refs []})]
    (ws/appending-establish! project (:id w)
                             (fn [{:keys [append!]}]
                               (append! {:format :establish :candidate candidate :by :person})))
    (:id w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :EstablishOutcome] :EstablishAppended]}
  propose-outcome!
  "The session's :establish-proposed. Refused once an outcome is concluded, or while another
   proposal is pending."
  [project ws-id proposal]
  (in-establish project ws-id
                (fn [{:keys [w append!]}]
                  (cond
                    (concluded-seq w)    (refused :concluded (str ws-id " is concluded already"))
                    (pending-proposal w) (refused :pending (str "Proposal " (:seq (pending-proposal w))
                                                                " still awaits the person"))
                    :else {:seq (append! {:format :establish-proposed :proposal proposal :by :session})}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:int {:min 1}] [:string {:min 1}]]
                       :EstablishAppended]}
  reject-proposal!
  "The person's :establish-rejected of the pending proposal, with their reason."
  [project ws-id proposal-seq reason]
  (in-establish project ws-id
                (fn [{:keys [w append!]}]
                  (or (pending-is w proposal-seq)
                      {:seq (append! {:format :establish-rejected :proposal proposal-seq
                                      :reason reason :by :person})}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:int {:min 1}] [:? :any]] :map]}
  conclude!
  "The person's :establish-concluded confirming the pending proposal — an EstablishAppended. Given
   `decide`, a function of the workstream and the pending proposal, it is called under the append
   lock once the proposal is found pending, so no rejection or other conclusion lands between its
   reading and the append: nil lets the conclusion be appended, and anything else is answered
   instead, nothing appended."
  ([project ws-id proposal-seq] (conclude! project ws-id proposal-seq (constantly nil)))
  ([project ws-id proposal-seq decide]
   (in-establish project ws-id
                 (fn [{:keys [w append!]}]
                   (or (pending-is w proposal-seq)
                       (decide w (pending-proposal w))
                       {:seq (append! {:format :establish-concluded :proposal proposal-seq :by :person})})))))
