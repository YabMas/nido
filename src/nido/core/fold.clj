(ns nido.core.fold
  "A stream's state, folded from the facts the log holds of it. HIDES how a fact becomes the
   change it makes to a stream's state.

   The fold is `nido.core.domain/evolve` over facts: each row of a family is the event-shaped map
   it records, applied in the order the log holds them ([tx i]), with every item it puts in the
   conductor's inbox named by the row (`\"#<tx>.<i>[.<k>] <kind>[ <job>]\"` — a Job's items by
   their Job, since one fact can end several at once; any other item by its ordinal among the
   row's). What a transaction's facts imply and the log does not hold is re-derived at the
   transaction's end, by `step`'s own rules: a Job opened or resumed requesting nothing is
   admitted in its own transaction, a client Job whose Owner ended is cancelled in it, and every
   Job it settled is settled (`domain/settle-events`).

   The accumulator holds the state, its last transaction's facts and the state before them, so
   those rules can be applied when the transaction is known whole: by the next transaction's first
   row, or by reading the state (`state`). A value the log keeps as a blob and the state holds — a
   Job's spec, an ask's content, an answer — is read whole as its row is folded, from the blob
   store the host binds (`*fetch*`), so the state is the one `evolve` folds from the events and
   every reader of it reads it as it always has. A ledger entry's content and a record's body are
   never held, and all `evolve` reads of them is a typed attribute of their row: those are not
   read."
  (:require [nido.core.domain :as domain]))

(def ^:dynamic *fetch*
  "How the fold reads a blob: a function of a digest answering the value it holds. The host binds
   it to its blob store around every step of the engine; unbound, a fold that meets a blob refuses."
  (fn [d] (throw (ex-info "the stream fold read a blob with no blob store bound" {:digest d}))))

;; ── a row as the event it records ────────────────────────────────────────────

(defn- events-of
  "The events row `r` of family `f` records, in order; `fetch` reads a blob by digest. None for a
   family this release does not know."
  [f r fetch]
  (let [g (fn [d] (when (some? d) (fetch d)))
        ev (fn [k m] (into {:event k} (remove (comp nil? val)) m))]
    (case f
      :stream-opened
      (case (:kind r)
        :workstream   [(ev :workstream-created {:identity (:identity r) :imported (:imported r)})]
        :unit-of-work [(ev :unit-of-work-started
                           {:unit-of-work (cond-> (:opening r) (:payload r) (assoc :payload (g (:payload r))))
                            :spec (g (:spec r))})]
        :journal      [(ev :journal-opened {:journal (:opening r)})]
        :loop         [(ev :loop-opened {:loop (:opening r)})]
        :session      [(ev :session-opened {:session (:opening r)})]
        :operator     [(ev :operator-opened {:operator (:opening r)})])
      :ws-identity  [(ev :identity-revised {:changes {(:attr r) (:value r)}})]
      :ws-lifecycle [(ev (case (:how r) :closed :workstream-closed :reopened :workstream-reopened
                               :discarded :workstream-discarded) {:outcome (:outcome r)})]
      :conductor-input
      (case (:how r)
        :handed-over      [(ev :handed-over {:summary (:summary r)})]
        :arrived          [(ev :arrival-recorded {:arrival (:arrival r) :summary (:summary r)})]
        :woken            [(ev :conductor-woken {:by (:by r)})]
        :blocker-answered [(ev :blocker-answer-heard {:seq (:seq r)})])
      :ledger-entry
      (let [row (merge (:row r) (into {} (remove (comp nil? val)) (select-keys r [:seq :kind :at :ext])))
            ;; a rebase is kept as its entry, the unit and main it names lifted onto the row
            rebase (case (:kind r)
                     :rebased       [(ev :rebase-recorded {:unit (:unit r) :onto (:onto r)})]
                     :rebase-failed [(ev :rebase-failure-recorded {:unit (:unit r) :onto (:onto r)})]
                     nil)]
        (conj (vec rebase)
         (ev :entry-appended
             {:row row
              ;; all evolve reads of an entry's content is a landing step's outcome, which its row
              ;; carries, and a close's, which only its content does
              :content (case (:kind r)
                         :landing (pr-str {:step (:step r)})
                         :closed  (g (:content r))
                         nil)})))
      ;; all evolve reads of a record is its kind, which its row carries
      :record       [(ev :record-appended {:record {:kind (:kind r)} :seq (:seq r)})]
      :loop-ended   [(ev :loop-ended (select-keys r [:status :at :rounds]))]
      :unit         [(ev :unit-opened {:unit (:unit r) :project (:project r) :goal (:goal r)
                                       :trigger (:trigger r) :first-job (g (:first-job r))
                                       :limits (:limits r) :background? (:background r)
                                       :session-cwd (:adopted-cwd r)})]
      :unit-end     [(ev (case (:how r) :retracted :unit-goal-retracted :merged :unit-merged
                               :finished :unit-finished) {:unit (:unit r)})]
      :unit-hold    [(case (:op r)
                       :held     (ev :unit-held {:unit (:unit r) :at (:at r)})
                       :released (ev :unit-released {:unit (:unit r)}))]
      :unknown      [(case (:op r)
                       :recorded (ev :unknown-recorded {:unit (:unit r) :key (:key r)})
                       :settled  (ev :unknown-settled {:unit (:unit r) :key (:key r) :how (:how r)}))]
      :landing      [(case (:op r)
                       :order-set (ev :landing-order-set {:pairs (:pairs r)})
                       :begun     (ev :landing-begun {:unit (:unit r)}))]
      :landing-queue
      (let [u {:unit (:unit r)}]
        (case (:op r)
          :land-given    [(ev :land-placed {:position (:place r)})]
          :queued        [(ev :landing-queued (cond-> (assoc u :place (:place r)) (:at r) (assoc :at (:at r))))]
          :requeued      [(ev :landing-requeued u)]
          :started       [(ev :landing-step-started (assoc u :step (:step r)))]
          :prepared      [(ev :landing-prepared (assoc u :onto (:onto r) :tip (:tip r)))]
          :prepare-again [(ev :landing-prepares-again (assoc u :words (:words r)))]
          :push-admitted [(ev :push-admitted (assoc u :commit (:commit r) :by-hand? (:by-hand r)
                                                       :place (:place r) :at (:at r)
                                                       :flaky (:flaky (:carries r))
                                                       :dashboard-only? (:dashboard-only? (:carries r))))]
          :push-refused  [(ev :push-refused (assoc u :commit (:commit r) :by-hand? (:by-hand r)))]
          :ended         [(ev :landing-ended (assoc u :outcome (:outcome r) :at (:at r)))]
          :ask-raised    [(ev :landing-ask-raised (assoc u :ask (:ask r) :content (g (:content r))))]
          :withdrawn     [(ev :landing-withdrawn (assoc u :at (:at r)))]
          ;; a step a newer release recorded, which this one does not know
          []))
      :landing-upgrade
      (case (:op r)
        :owed   [(ev :main-landed-on {:commit (:commit r) :at (:at r) :dashboard-only? (:dashboard-only r)})]
        :paid   [(ev :upgrade-answered {:commits (:commits r) :paid? true :at (:at r)})]
        :failed [(ev :upgrade-answered {:commits (:commits r) :paid? false :words (:words r) :at (:at r)})]
        :widened [(ev :upgrade-widened {:commits (:commits r)})]
        :put-off [(ev :upgrade-put-off {:commits (:commits r) :tries (:tries r) :retry-at (:retry-at r)
                                        :words (:words r) :at (:at r)})]
        [])
      ;; The attempt an outcome closes lives in control; the outcome says what it wanted.
      :session-outcome
      [(ev :provision-recorded {:unit (:unit r) :want (:want r) :attempt (:attempt r) :outcome (:outcome r)
                                :cwd (:cwd r) :writable (:writable r) :session (:session r)
                                :detail (:detail r) :why-kept (:why-kept r) :unit-ready? (:ready r)})]
      :session-mark [(case (:op r)
                       :runtime (ev :session-runtime-recorded {:unit (:unit r) :session (:session r)})
                       :lost    (ev :session-lost {:unit (:unit r)})
                       :retried (ev :provision-retried {:unit (:unit r)})
                       :retried-failed (ev :provision-retried {:unit (:unit r) :keeps-failed? true})
                       :gave-up (ev :provision-gave-up {:unit (:unit r)}))]
      :main-noted   [(ev :main-moved-noted (select-keys r [:project :commit :observed-at :holding]))]
      :claim-on-main [(ev :claim-on-main-noted (-> (select-keys r [:design :standing :commits :main :why :looked-at])
                                                   (assoc :generics (g (:generics r)))))]
      :job
      (case (:origin r)
        :started [(ev :job-started {:job (:job r) :unit (:unit r) :spec (g (:spec r)) :hears (:hears r)
                                    :requests (:requests r) :timeouts (:timeouts r) :at (:at r)
                                    :position (:opened-pos r)})]
        :opened  [(ev :job-opened {:job (:job r) :spec (g (:spec r)) :owner (:owner r) :type (:type r)
                                   :review (:review r) :launcher (:launcher r) :requests (:requests r)
                                   :timeouts (:timeouts r) :at (:at r)
                                   :position (:opened-pos r)})])
      :job-step
      (let [j {:job (:job r) :at (:at r)}]
        [(case (:op r)
           :admitted  (ev :job-admitted j)
           :starved   (ev :job-starved j)
           :unadmitted (ev :job-unadmitted j)
           :asked     (ev :job-asked (assoc j :call (:call r)))
           :resumed   (ev :job-resumed j)
           :expired   (ev :job-expired (cond-> (assoc j :clock (:clock r)) (:detail r) (assoc :why (:detail r))))
           :exhausted (ev :job-exhausted (assoc j :detail (:detail r)))
           :ended     (ev :job-ended (assoc j :outcome (:outcome r) :detail (:detail r)
                                            :actions-unknown? (:actions-unknown r) :launched (:launched r)
                                            :output (g (:output r)) :exit (:exit r))))])
      :attempt
      (let [a {:job (:job r) :attempt (:attempt r)}]
        [(case (:op r)
           :recorded (ev :attempt-recorded (merge a (select-keys r [:at :enclosure :bound :executor-state])))
           :stuck    (ev :attempt-stuck (assoc a :reason (:reason r)))
           :exited   (ev :attempt-exited (assoc a :output (g (:output r))))
           :metered  (ev :attempt-metered (merge a (select-keys r [:at :conversation :tokens :usage]))))])
      :call-resolution
      [(case (:how r)
         :answered (ev :call-answered {:job (:job r) :answer (g (:body r))})
         :returned (ev :call-returned {:job (:job r) :instructions (g (:body r))}))]
      :operator-ask
      [(case (:op r)
         :raised      (ev :operator-ask-raised {:ask (:ask r) :binds (:binds r) :concerns (:concerns r)
                                                :content (g (:content r)) :at (:at r)})
         :stop-raised (ev :conductor-stop-raised {:ask (:ask r) :content (g (:content r))})
         :answered    (ev :operator-ask-answered {:ask (:ask r) :answer (g (:answer r)) :by (:by r)})
         :withdrawn   (ev :operator-ask-withdrawn {:ask (:ask r) :reason (:reason r) :by (:by r)}))]
      :grant        [(case (:op r)
                       ;; a Land recorded before its place was (:land-given) was given at its
                       ;; row's own transaction
                       :given (ev :grant-given (cond-> {:grant (:grant r) :by (:by r)}
                                                 (= :merge (:grant r)) (assoc :position (:tx r))))
                       :spent (ev :grant-spent {:grant (:grant r)}))]
      :chat         [(case (:from r)
                       :person    (ev :chat-posted {:message (:message r) :text (:text r) :images (:images r)})
                       :conductor (ev :chat-replied {:message (:message r) :text (:text r) :job (:job r)}))]
      :notice       [(ev :notice-posted {:notice (:notice r) :text (:text r)})]
      :review-claim [(case (:op r)
                       :taken    (ev :review-claim-taken {:claim (:claim r)})
                       :released (ev :review-claim-released {})
                       :lapsed   (ev :review-claim-lapsed {:loop (get-in r [:claim :loop])
                                                           :lease-until (get-in r [:claim :lease-until])}))]
      :watch        [(case (:op r)
                       :set       (ev :watch-set {:watch (:spec r) :replaces (:replaces r)})
                       :withdrawn (ev :watch-withdrawn {:watch (:watch r)})
                       :fired     (ev :watch-fired {:watch (:watch r) :how (:how r) :observed (:observed r)}))]
      :session-down      [(ev :session-down {:at (:at r)})]
      :chat-enclosure    [(ev :chat-enclosure-opened {:enclosure (:enclosure r) :at (:at r) :moved (:moved r)})]
      :chat-conversation [(ev :chat-conversation-recorded {:conversation (:conversation r) :at (:at r)})]
      :session-member    [(case (:op r)
                            :joined (ev :session-member-joined {:name (:name r) :member (:member r) :at (:at r)})
                            :left   (ev :session-member-left {:name (:name r) :at (:at r)}))]
      :session-presence  [(ev (case (:op r) :came-up :session-came-up :went-down :session-went-down)
                              (select-keys r [:name :why :since :at]))]
      :operator-day      [(ev :operator-day-accounted {:day (:day r) :at (:at r) :row (:row r)})]
      :recipe-bound      [(ev :recipe-bound {:qa (:qa r) :landing (:landing r) :by (:by r)})]
      :running-release   [(ev :running-release-recorded {:release (:release r)})]
      :triggers-loaded   [(ev :triggers-recorded {:project (:project r) :triggers (:triggers r)})]
      :session-name      [(ev :session-named {:unit (:unit r) :name (:name r)})]
      ;; A family a newer release recorded: what it says, this release does not know, and folds
      ;; to nothing — so a release rolled back to, or a store carried to a machine running an
      ;; older one, still opens a log a newer release wrote to.
      [])))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} row-events
  "The events row `r` (a row of `:fact`, its family in :f) records, its blobs read through
   `*fetch*`: what a repeat of the command whose facts it is is answered with. An entry is named by
   its row alone, its content left to be read by its seq [commands-are-keyed]."
  [r]
  (mapv #(cond-> % (= :entry-appended (:event %)) (dissoc :content)) (events-of (:f r) r *fetch*)))

;; ── applying them ────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :int :int :int [:maybe :string] :string] :string]} item-id
  "The id an item of kind `kind` heard from row `i` of transaction `tx` is named by: by its Job
   when it has one, else by `k`, its ordinal among the row's items without one."
  [tx i k job kind]
  (str "#" tx "." i (when (and (nil? job) (pos? k)) (str "." k)) " " kind (when job (str " " job))))

(defn- folded
  "`state` with `events` folded in, the items they hear named by row `i` of transaction `tx`;
   `k` counts the row's items no Job names, across every event of the row."
  [state tx i k events]
  (binding [domain/*item-name* (fn [{:keys [kind job]}]
                                 (let [n (if job 0 (dec (vswap! k inc)))]
                                   (item-id tx i n job (name kind))))]
    (reduce domain/evolve state events)))

(defn- admitted-with
  "The admission event `e`'s Job earns in its own transaction, by `step`'s rule: opened under the
   writer's clock requesting nothing, or resumed with a machine that requests nothing."
  [state e]
  (let [t (get-in state [:jobs (:job e)])]
    (when (and (:at e)
               (case (:event e)
                 (:job-started :job-opened) (empty? (:requests e))
                 :job-resumed (and (:machine t) (empty? (get-in t [:machine :requests])))
                 false))
      {:event :job-admitted :job (:job e) :at (:at e)})))

(defn- ended
  "State `state` after transaction `tx`'s `events`, from `before`, with every client Job whose
   Owner they ended cancelled — as `step` cancels them, in the transaction that ended the Owner —
   the cascade's items named by the transaction's last row, counted on from `k`: [state cascade]."
  [state before events tx last-i k]
  (let [cascade (domain/owner-ended-events before events)]
    [(folded state tx last-i (volatile! k) cascade) cascade]))

(defn- settled
  "State `after` with every Job its transaction settled from `before`, settled, as `step` settles
   them (`domain/settle-events`) — after its AccountingRows are folded off the Jobs as they ended:
   [state events]."
  [before after]
  (let [evs (domain/settle-events before after)]
    [(reduce domain/evolve after evs) evs]))

(defn- finished
  "The accumulator's last transaction completed by what its facts imply (`ended`, `settled`)."
  [{:keys [state before events tx last-i] :as acc}]
  (if (and tx (seq events))
    (let [[after] (ended state before events tx last-i (:k acc 0))]
      (assoc acc :state (first (settled before after)) :events [] :before nil))
    acc))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]} apply-row
  "Accumulator `acc` with row `r` (a row of `nido.core.vocab`'s `:fact`, its family in :f) folded
   in, its blobs read through `*fetch*`."
  [acc r]
  (let [acc (cond-> (or acc {}) (and (:tx acc) (not= (:tx r) (:tx acc))) finished)
        acc (if (= (:tx r) (:tx acc)) acc (assoc acc :tx (:tx r) :before (:state acc domain/empty-state) :events []))
        ;; the items a row hears are counted across its events, and the cascade at the
        ;; transaction's end is named by its last row and counted on from it
        k (volatile! 0)
        [state evs] (reduce (fn [[s evs] e]
                              (let [s (folded s (:tx r) (:i r) k [e])
                                    adm (admitted-with s e)]
                                (if adm
                                  [(folded s (:tx r) (:i r) k [adm]) (conj evs e adm)]
                                  [s (conj evs e)])))
                            [(:state acc domain/empty-state) (:events acc)]
                            (events-of (:f r) r *fetch*))]
    (cond-> (assoc acc :state state :events evs :last-i (:i r) :k @k)
      ;; what a Session's down was measured at, which its AccountingRow is folded from
      (= :session-down (:f r)) (assoc :measured (:measured r)))))

(defn ^{:malli/schema [:=> [:cat :map :string [:maybe :int]] :map]} finish
  "Accumulator `acc` of stream `ws` with its last transaction completed as `state` completes it,
   and what that transaction amounts to: {:acc :events :accounted} — every event its facts fold
   to, the cancellations they imply included, in order, and the AccountingRows `step`'s rule
   folds from them (`domain/accounting-events`) as of `now`, when the transaction committed. An
   accumulator whose last transaction is complete already amounts to nothing more."
  [acc ws now]
  (let [{:keys [state before events tx last-i]} acc]
    (if (and tx (seq events))
      (let [[after cascade] (ended state before events tx last-i (:k acc 0))
            evs (into events cascade)
            accounted (vec (domain/accounting-events before after evs {:stream ws :now now :measured (:measured acc)}))
            [after settling] (settled before after)]
        {:acc (assoc acc :state after :events [] :before nil :measured nil)
         :events (into evs settling)
         :accounted accounted})
      {:acc acc :events [] :accounted []})))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]} state
  "The stream's state an accumulator holds, its last transaction completed."
  [acc]
  (when acc (:state (finished acc))))

;; ── as Murmur's fold ─────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :map] :map]} add
  "`ws-state`'s :add: a fact folded in."
  [acc r]
  (apply-row acc r))

(defn ^{:malli/schema [:=> [:cat :map] :any]} order
  "`ws-state`'s :order: a fact's place in the stream's history."
  [r]
  [(:tx r) (:i r)])

(defn ^{:malli/schema [:=> [:cat :any :any] [:maybe :map]]} head
  "`ws-state`'s :extract: the stream's head — what a subscriber to every stream reads of one,
   small whatever the state holds."
  [acc [ws]]
  ;; read before the transaction's cascade, which changes no count the head gives
  (let [s (:state acc)]
    {:ws ws
     :tx (:tx acc)
     :closed (boolean (:closed? s))
     :discarded (boolean (:discarded? s))
     :units (count (:units s))
     :jobs (count (:jobs s))
     :inbox (count (:inbox s))}))
