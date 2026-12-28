(ns nido.core.facts
  "How a command's events become the facts the log keeps. HIDES the translation of an event into
   rows of `nido.core.vocab`'s families, and the rulings on what is not written.

   Each event becomes the rows of `nido.core.vocab`'s families, under the schema rulings of
   2026-12-10:
   - a fact derivable from other facts is not written: the conductor hearing a blocker answer, a
     Job's AccountingRow and its amendments, a Job admitted in the same command that opened or
     resumed it, a client Job cancelled because its owner ended, a unit-ready mark;
   - what control keeps is not written: provision attempts, review-claim renewals, waiting
     marks, the intake host's running sources;
   - a provision outcome that changes nothing but the inbox — the same failure again, while the
     conductor has yet to hear the first — is not written: the first is, and every outcome that
     changes the session or puts an item the inbox does not hold;
   - a rebase is its ledger entry, whose :unit and :onto are lifted out of its body, as a landing
     entry's :step is;
   - a Session's accounting is folded into its down;
   - an id the old fold numbered is written into its row: a watch's id, a grant's occurrence, a
     legacy record's seq; an inbox item's id is named by the row it was heard from,
     \"#<tx>.<i>[.<k>] <kind>[ <job>]\", and every Job's :hears is rewritten to those ids (an id no
     row names — never minted, or minted by an event not written — is dropped from it, as the old
     fold ignored hearing an item its inbox did not hold);
   - bodies, specs and other large values go to blobs; a path the core reads becomes a :path.

   One code path for history and for every new command: the migration translates `core.db`'s
   events through `translate`, and the store translates each command the writer commits."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.core.domain :as domain]
            [nido.core.vocab :as vocab]
            [nido.platform.clutch :as clutch]))

;; ── values ───────────────────────────────────────────────────────────────────

(def ^:dynamic *home*
  "The home the translated store belongs to, and the rehomer its old absolute paths are read
   through — nil keeps every path as written."
  nil)

(defn- outcome-want
  "The want provision outcome `e` answered, given the stream's state `s` before it: the event's
   own, or — history committed while the attempt it closed lived in the state — that attempt's."
  [s e]
  (or (:want e) (get-in s [:units (:unit e) :session :attempt :want])))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]} kept
  "A path a :path attribute keeps, from the value the old store wrote. A path written before the
   store named its home's files home-relatively is read as the store reads it — rebased when it
   lies under a home this clutch's records came from — and is kept home-relative when it then
   lies under the home."
  [v]
  (let [p (vocab/kept-path v)]
    (if-let [{:keys [home rehome]} (when (and p (str/starts-with? p "/")) *home*)]
      (vocab/kept-path (clutch/home-refs home (rehome p)))
      p)))

(defn ^{:malli/schema [:=> [:cat :map] :map]} prune
  "Row `m` without its nil attributes: an absent attribute and a nil one read alike."
  [m]
  (into {} (remove (comp nil? val)) m))

(defn- body-map
  "The EDN map an entry's `content` holds, or nil when it holds none."
  [content]
  (when (and (string? content) (str/starts-with? (str/triml content) "{"))
    (let [v (try (edn/read-string content) (catch Exception _ nil))]
      (when (map? v) v))))

;; ── one event's rows ─────────────────────────────────────────────────────────

(defn- event-rows
  "The rows event `e` of a stream is written as, each [relation row] (key attributes left to the
   caller), given the stream's state `s` before it and `s'` after; `put` stores a blob's value and
   answers its digest. Nil for an event written as nothing."
  [s s' e put]
  (let [k (:event e)
        b (fn [v] (when (some? v) (put v)))]
    (case k
      ;; streams
      :workstream-created [[:stream-opened {:kind :workstream :identity (:identity e) :imported (:imported e)}]]
      :unit-of-work-started
      (let [uow (:unit-of-work e)]
        [[:stream-opened {:kind :unit-of-work :opening (dissoc uow :payload)
                          :payload (b (:payload uow)) :spec (b (:spec e))}]])
      :journal-opened  [[:stream-opened {:kind :journal :opening (:journal e)}]]
      :loop-opened     [[:stream-opened {:kind :loop :opening (:loop e)}]]
      :session-opened  [[:stream-opened {:kind :session :opening (:session e)}]]
      :operator-opened [[:stream-opened {:kind :operator :opening (:operator e)}]]
      :running-sources-recorded nil

      ;; the workstream
      :identity-revised (vec (for [[a v] (sort-by (comp str key) (:changes e))]
                               [:ws-identity {:attr a :value v}]))
      :workstream-closed    [[:ws-lifecycle {:how :closed :outcome (:outcome e)}]]
      :workstream-reopened  [[:ws-lifecycle {:how :reopened}]]
      :workstream-discarded [[:ws-lifecycle {:how :discarded}]]
      :recipe-bound [[:recipe-bound {:qa (:qa e) :landing (:landing e) :by (:by e)}]]
      :running-release-recorded [[:running-release {:release (:release e)}]]
      :triggers-recorded [[:triggers-loaded {:project (:project e) :triggers (:triggers e)}]]
      :handed-over      [[:conductor-input {:how :handed-over :summary (:summary e)}]]
      :arrival-recorded [[:conductor-input {:how :arrived :arrival (:arrival e) :summary (:summary e)}]]
      :conductor-woken  [[:conductor-input {:how :woken :by (:by e)}]]

      ;; the ledger and records
      :entry-appended
      (let [{:keys [row content]} e
            m (when (#{:landing :rebased :rebase-failed} (:kind row)) (body-map content))]
        [[:ledger-entry {:seq (:seq row) :kind (:kind row) :at (:at row) :ext (:ext row)
                         :row (dissoc row :seq :kind :at :ext) :content (put content)
                         :step (when (= :landing (:kind row)) (let [st (:step m)] (when (keyword? st) st)))
                         :unit (when (#{:rebased :rebase-failed} (:kind row)) (:unit m))
                         :onto (when (#{:rebased :rebase-failed} (:kind row)) (:onto m))}]])
      ;; Kept: before 2026-11-27 an answered blocker was never heard, so the entry alone does
      ;; not say whether it woke the conductor.
      :blocker-answer-heard [[:conductor-input {:how :blocker-answered :seq (:seq e)}]]
      :rebase-recorded nil
      :rebase-failure-recorded nil
      :record-appended [[:record {:seq (:record-count s') :kind (get-in e [:record :kind])
                                  :body (put (:record e))}]]
      :loop-ended      [[:loop-ended {:status (:status e) :at (:at e) :rounds (:rounds e)}]]

      ;; units
      :unit-opened
      [[:unit {:unit (:unit e) :project (:project e) :goal (:goal e) :trigger (:trigger e)
               :first-job (b (:first-job e)) :limits (:limits e) :background (:background? e)
               :adopted-cwd (kept (:session-cwd e))}]]
      :unit-goal-retracted [[:unit-end {:unit (:unit e) :how :retracted}]]
      :unit-merged         [[:unit-end {:unit (:unit e) :how :merged}]]
      :unit-finished       [[:unit-end {:unit (:unit e) :how :finished}]]
      :unit-held           [[:unit-hold {:unit (:unit e) :op :held :at (:at e)}]]
      :unit-released       [[:unit-hold {:unit (:unit e) :op :released}]]
      :unknown-recorded    [[:unknown {:unit (:unit e) :key (:key e) :op :recorded}]]
      :unknown-settled     [[:unknown {:unit (:unit e) :key (:key e) :op :settled :how (:how e)}]]
      :landing-order-set   [[:landing {:op :order-set :pairs (:pairs e)}]]
      :landing-begun       [[:landing {:op :begun :unit (:unit e)}]]

      ;; the landing queue: families of their own, which a release before it folds to nothing
      :landing-queued         [[:landing-queue {:op :queued :unit (:unit e) :place (:place e) :at (:at e)}]]
      :landing-requeued       [[:landing-queue {:op :requeued :unit (:unit e)}]]
      :landing-step-started   [[:landing-queue {:op :started :unit (:unit e) :step (:step e)}]]
      :landing-prepared       [[:landing-queue {:op :prepared :unit (:unit e) :onto (:onto e) :tip (:tip e)}]]
      :landing-prepares-again [[:landing-queue {:op :prepare-again :unit (:unit e) :words (:words e)}]]
      :push-admitted          [[:landing-queue {:op :push-admitted :unit (:unit e) :commit (:commit e)
                                                :by-hand (:by-hand? e) :place (:place e) :at (:at e)
                                                :carries (when (:by-hand? e)
                                                           {:flaky (vec (:flaky e))
                                                            :dashboard-only? (boolean (:dashboard-only? e))})}]]
      :push-refused           [[:landing-queue {:op :push-refused :unit (:unit e) :commit (:commit e)
                                                :by-hand (:by-hand? e)}]]
      :landing-ended          [[:landing-queue {:op :ended :unit (:unit e) :outcome (:outcome e) :at (:at e)}]]
      :landing-ask-raised     [[:landing-queue {:op :ask-raised :unit (:unit e) :ask (:ask e)
                                                :content (b (:content e))}]]
      :landing-withdrawn      [[:landing-queue {:op :withdrawn :unit (:unit e) :at (:at e)}]]
      :main-landed-on         [[:landing-upgrade {:op :owed :commit (:commit e) :at (:at e)
                                                  :dashboard-only (boolean (:dashboard-only? e))}]]
      :upgrade-answered       [[:landing-upgrade {:op (if (:paid? e) :paid :failed) :commits (vec (:commits e))
                                                  :words (:words e) :at (:at e)}]]
      :upgrade-widened        [[:landing-upgrade {:op :widened :commits (vec (:commits e))}]]
      :upgrade-put-off        [[:landing-upgrade {:op :put-off :commits (vec (:commits e)) :tries (:tries e)
                                                  :retry-at (:retry-at e) :words (:words e) :at (:at e)}]]

      ;; a unit's session
      :provision-attempted nil
      :provision-recorded
      [[:session-outcome {:unit (:unit e) :want (outcome-want s e)
                          :outcome (:outcome e) :cwd (kept (:cwd e))
                          :writable (some->> (:writable e) (mapv kept))
                          :session (:session e) :detail (:detail e) :why-kept (:why-kept e)
                          :attempt (:attempt e)
                          ;; decided when it was committed, so an outcome from before the rule
                          ;; folds as it did
                          :ready (when (:unit-ready? e) true)}]]
      :session-named [[:session-name {:unit (:unit e) :name (:name e)}]]
      :session-runtime-recorded [[:session-mark {:unit (:unit e) :op :runtime :session (:session e)}]]
      :session-lost             [[:session-mark {:unit (:unit e) :op :lost}]]
      :provision-retried        [[:session-mark {:unit (:unit e) :op (if (:keeps-failed? e) :retried-failed :retried)}]]
      :provision-gave-up        [[:session-mark {:unit (:unit e) :op :gave-up}]]
      :main-moved-noted [[:main-noted {:project (:project e) :commit (:commit e)
                                       :observed-at (:observed-at e) :holding (vec (:holding e))}]]
      :claim-on-main-noted [[:claim-on-main {:design (:design e) :standing (:standing e)
                                             :commits (vec (:commits e)) :generics (b (:generics e))
                                             :main (:main e) :why (:why e) :looked-at (:looked-at e)}]]

      ;; jobs
      :job-started
      (let [spec (:spec e)]
        [[:job {:job (:job e) :origin :started :unit (:unit e) :spec (b spec)
                :spec-cwd (kept (:cwd spec)) :rebase-onto (:rebase-onto spec)
                :job-type (:job-type spec) :executor (:executor spec) :hears (:hears e)
                :requests (:requests e) :timeouts (:timeouts e) :at (:at e)
                ;; the position the commit opening it took, where the writer stamped one
                :opened-pos (:position e)}]])
      :job-opened
      (let [spec (:spec e)]
        [[:job {:job (:job e) :origin :opened :spec (b spec) :spec-cwd (kept (:cwd spec))
                :job-type (:job-type spec) :executor (:executor spec) :owner (:owner e)
                :type (:type e) :review (:review e) :launcher (:launcher e)
                :requests (:requests e) :timeouts (:timeouts e) :at (:at e)
                ;; the position the commit opening it took, where the writer stamped one
                :opened-pos (:position e)}]])
      :job-admitted  [[:job-step {:job (:job e) :op :admitted :at (:at e)}]]
      :job-starved   [[:job-step {:job (:job e) :op :starved :at (:at e)}]]
      :job-unadmitted [[:job-step {:job (:job e) :op :unadmitted :at (:at e)}]]
      :job-asked     [[:job-step {:job (:job e) :op :asked :at (:at e) :call (:call e)}]]
      :job-resumed   [[:job-step {:job (:job e) :op :resumed :at (:at e)}]]
      :job-expired   [[:job-step {:job (:job e) :op :expired :at (:at e) :clock (:clock e) :detail (:why e)}]]
      :job-exhausted [[:job-step {:job (:job e) :op :exhausted :at (:at e) :detail (:detail e)}]]
      :job-ended
      [[:job-step {:job (:job e) :op :ended :at (:at e) :outcome (:outcome e) :detail (:detail e)
                   :actions-unknown (:actions-unknown? e) :launched (:launched e)
                   :output (b (:output e)) :exit (:exit e)}]]
      :job-accounted nil
      :job-metered nil
      ;; derived at the transaction's end from the Jobs it settled (`domain/settle-events`)
      :jobs-settled nil

      ;; attempts
      :attempt-recorded [[:attempt {:job (:job e) :attempt (:attempt e) :op :recorded :at (:at e)
                                    :enclosure (:enclosure e) :bound (:bound e)
                                    :executor-state (:executor-state e)}]]
      :attempt-stuck    [[:attempt {:job (:job e) :attempt (:attempt e) :op :stuck :reason (:reason e)}]]
      :attempt-exited   [[:attempt {:job (:job e) :attempt (:attempt e) :op :exited :output (b (:output e))}]]
      :attempt-metered  [[:attempt {:job (:job e) :attempt (:attempt e) :op :metered :at (:at e)
                                    :conversation (:conversation e) :tokens (:tokens e)
                                    :usage (:usage e)}]]
      :attempt-waiting nil

      ;; calls and asks
      :call-answered  [[:call-resolution {:job (:job e) :how :answered :body (put (:answer e))}]]
      :call-returned  [[:call-resolution {:job (:job e) :how :returned :body (put (:instructions e))}]]
      :operator-ask-raised
      [[:operator-ask {:ask (:ask e) :op :raised :binds (some-> (:binds e) vec) :concerns (:concerns e)
                       :content (b (:content e)) :at (:at e)}]]
      :conductor-stop-raised [[:operator-ask {:ask (:ask e) :op :stop-raised :content (b (:content e))}]]
      :operator-ask-answered [[:operator-ask {:ask (:ask e) :op :answered :answer (b (:answer e)) :by (:by e)}]]
      :operator-ask-withdrawn [[:operator-ask {:ask (:ask e) :op :withdrawn :reason (:reason e) :by (:by e)}]]

      ;; grants, chat, notices
      :grant-given (cond-> [[:grant {:grant (:grant e) :op :given :by (:by e)
                                     :occurrence (get-in s' [:grants (:grant e) :occurrence])}]]
                     ;; the place a Land gives its change, said even where it was stamped with none
                     (= :merge (:grant e)) (conj [:landing-queue {:op :land-given :place (:position e)}]))
      :grant-spent [[:grant {:grant (:grant e) :op :spent
                             :occurrence (get-in s [:grants (:grant e) :occurrence])}]]
      :chat-posted  [[:chat {:message (:message e) :from :person :text (:text e)
                             :images (some-> (:images e) vec)}]]
      :chat-replied [[:chat {:message (:message e) :from :conductor :text (:text e) :job (:job e)}]]
      :notice-posted [[:notice {:notice (:notice e) :text (:text e)}]]

      ;; review claim and watches
      :review-claim-taken    [[:review-claim {:op :taken :claim (:claim e)}]]
      :review-claim-released [[:review-claim {:op :released}]]
      :review-claim-lapsed   [[:review-claim {:op :lapsed :claim {:loop (:loop e) :lease-until (:lease-until e)}}]]
      :review-claim-renewed  nil
      :provision-attempts-kept nil
      :watch-set       [[:watch {:watch (str "w" (:watch-seq s')) :op :set :spec (:watch e)
                                 :replaces (:replaces e)}]]
      :watch-withdrawn [[:watch {:watch (:watch e) :op :withdrawn}]]
      :watch-fired     [[:watch {:watch (:watch e) :op :fired :how (:how e) :observed (:observed e)}]]

      ;; Session and operator streams
      :session-down [[:session-down {:at (:at e)}]]
      :session-accounted nil
      :chat-enclosure-opened [[:chat-enclosure {:enclosure (:enclosure e) :at (:at e)}]]
      :chat-conversation-recorded [[:chat-conversation {:conversation (:conversation e) :at (:at e)}]]
      :session-member-joined [[:session-member {:op :joined :name (:name e) :member (:member e) :at (:at e)}]]
      :session-member-left   [[:session-member {:op :left :name (:name e) :member nil :at (:at e)}]]
      :session-came-up   [[:session-presence {:op :came-up :name (:name e) :why (:why e) :since (:since e) :at (:at e)}]]
      :session-went-down [[:session-presence {:op :went-down :name (:name e) :why (:why e) :since (:since e) :at (:at e)}]]
      :operator-day-accounted [[:operator-day {:day (:day e) :at (:at e) :row (:row e)}]]

      (throw (ex-info (str "no translation for event kind " k) {:event k})))))

;; ── one command's transaction ────────────────────────────────────────────────

(defn- without-inbox
  "State `s` as a provision outcome is compared by: its inbox, and the attempt an outcome closes,
   set aside."
  [s]
  (-> s (dissoc :inbox :inbox-seq)
      (update :units (fn [us] (update-vals (or us {}) #(update % :session dissoc :attempt))))))

;; what `step` derives at a transaction's end after the cascade: its AccountingRows, and the
;; settling of the Jobs it settled
(def ^:private accounting-kinds #{:job-accounted :job-metered :session-accounted :jobs-settled})

(defn- cascade
  "The events of a command that `step` added to what `decide` answered by cancelling the client
   Jobs whose Owner it ended (`domain/owner-ended-events`), given the stream's state `s0` before
   the command: the longest end of its events, short of the accounting, that is that cascade of
   the rest. Empty when no end of them is — a command committed before the cascade existed."
  [s0 events]
  (let [es (vec (remove #(accounting-kinds (:event %)) events))
        ;; only an end of owner-ended cancellations can be one
        from (- (count es) (count (take-while #(and (= :job-ended (:event %)) (= {:reason :owner-ended} (:detail %)))
                                              (rseq es))))]
    (or (some (fn [p] (let [tail (subvec es p)]
                        (when (= tail (vec (domain/owner-ended-events s0 (subvec es 0 p))))
                          (set tail))))
              ;; the longest such end: within a cascade, its own end is the cascade of what is before
              ;; it too
              (range from (count es)))
        #{})))

(defn- items-of [inbox] (frequencies (map #(dissoc % :id) (vals inbox))))

(defn- derived-here?
  "Whether event `e`, the `i`th of its command's `events`, is a fact derivable from the others —
   and so not written — given the stream's state `s` before it and `s'` after, the command's
   cascade `cascaded` (`cascade`) and the want the unit's last written outcome answered."
  [events i e s s' cascaded last-want]
  (or (contains? cascaded e)
      (case (:event e)
        ;; admitted by the command that opened or resumed it: nothing was requested
        :job-admitted (boolean (some #(and (#{:job-started :job-opened :job-resumed} (:event %))
                                           (= (:job %) (:job e)))
                                     (take i events)))
        ;; the same outcome again, for the same want, while the conductor has yet to hear the
        ;; first: it changed nothing but put a second copy of an unheard item in the inbox
        :provision-recorded (and (= (without-inbox s) (without-inbox s'))
                                 (= last-want (outcome-want s e))
                                 (let [had (items-of (:inbox s))]
                                   (every? had (keys (items-of (apply dissoc (:inbox s') (keys (:inbox s))))))))
        false)))

(defn- rebase-merged!
  "Refuse a rebase event of `events` that no ledger entry of the same command records, since a
   rebase is written as its entry alone."
  [events]
  (doseq [r events :when (#{:rebase-recorded :rebase-failure-recorded} (:event r))]
    (let [kind ({:rebase-recorded :rebased :rebase-failure-recorded :rebase-failed} (:event r))]
      (when-not (some #(and (= :entry-appended (:event %)) (= kind (get-in % [:row :kind]))
                            (let [m (body-map (:content %))] (and (= (:unit r) (:unit m)) (= (:onto r) (:onto m)))))
                      events)
        (throw (ex-info "a rebase with no entry of its command recording it" {:event r}))))))

(def ^:private item-kinds
  "Every kind of item the old fold put in an inbox (`nido.core.domain/hear-later`)."
  ["arrival" "ask-answered" "blocker-answered" "chat" "hand-over" "job-asked" "job-ended"
   "landing-granted" "landing-needs-work" "main-moved" "notice" "rebase-handed-over" "session-failed" "unit-merged" "unit-ready"
   "unit-released" "unknown" "watch-fired" "woken"])

(defn- minted-ids
  "The ids of the items folding one event put in the inbox, from state `s` before it to `s'`
   after, in the order the fold numbered them: looked up by number, never by walking the inbox,
   which an unheard loop of failures grows to tens of thousands of items."
  [s s']
  (let [inbox (:inbox s')]
    (vec
     (for [n (range (inc (:inbox-seq s 0)) (inc (:inbox-seq s' 0)))]
       (or (some #(get inbox (str "#" n " " %)) item-kinds)
           (throw (ex-info "an inbox item of a kind the translation does not know" {:seq n})))))))

(defn- new-id
  "The id the item `item` (old id `old`) minted by row `i` of transaction `tx` is heard by: named
   by its row and kind, and — since one row can end several Jobs at once, in an order the old fold
   chose — by its Job; an item no Job tells apart from another of its row by `k`, its ordinal
   among those."
  [tx i k {:keys [job]} old]
  (str "#" tx "." i (when (pos? k) (str "." k)) (subs old (str/index-of old " ")) (when job (str " " job))))

(defn ^{:malli/schema [:=> [:cat :map :string :int [:sequential :map] :any] :map]}
  translate
  "The transaction command `events` of stream `ws` is written as at position `tx`, and the
   translation's context after it: {:ctx :rows [[relation row] …] :dropped {kind n}}. `ctx` holds
   each stream's folded state (:states), its old inbox ids' new ones (:ids), the want each unit's
   last written outcome answered (:wants), and, where the state already names its items as their
   rows do, `:known`, a predicate of an id the stream's items are named by already; `put` stores a
   blob's value and answers its digest."
  [ctx ws tx events put]
  (rebase-merged! events)
  (let [known (:known ctx)
        accounted (some #(when (= :session-accounted (:event %)) (:row %)) events)
        cascaded (cascade (get-in ctx [:states ws] domain/empty-state) events)]
    (loop [es (map-indexed vector events)
           s (get-in ctx [:states ws] domain/empty-state)
           ids (get-in ctx [:ids ws] {})
           wants (get-in ctx [:wants ws] {})
           rows [] minted-at {} dropped {}]
      (if-let [[i e] (first es)]
        (let [s' (domain/evolve s e)
              derived? (derived-here? events i e s s' cascaded (get wants (:unit e)))
              ;; a Job hears the items by the names their rows give them
              hears (when (= :job-started (:event e)) (:hears e))
              named (fn [h] (or (get ids h) (when (and known (known h)) h)))
              e-row (cond-> e hears (assoc :hears (vec (keep named hears))))
              unnamed (when (sequential? hears)
                        (frequencies (map #(keyword "hears-unnamed" (if-let [i (str/index-of (str %) " ")] (subs % (inc i)) "unknown"))
                                         (remove named hears))))
              out (when-not derived? (event-rows s s' e-row put))
              out (if (and accounted (= :session-down (:event e)))
                    (mapv (fn [[r row]] [r (assoc row :measured (cond-> (select-keys accounted [:conversations :usage :unread])
                                                                     (:running-ms accounted) (assoc :up-ms (:running-ms accounted))))])
                          out)
                    out)
              base (count rows)
              rows' (into rows (map (fn [[r row]] [r (prune row)])) out)
              ;; items this event put in the inbox, each named by the row it was heard from: its
              ;; own first row, or the last row written before it for a fact not written
              minted (minted-ids s s')
              src (cond (seq out) base (pos? (count rows)) (dec (count rows)))
              [ids minted-at] (reduce (fn [[ids at] {old :id :as item}]
                                        (cond (nil? src) [ids at]
                                              (:job item) [(assoc ids old (new-id tx src 0 item old)) at]
                                              :else (let [k (get at src 0)]
                                                      [(assoc ids old (new-id tx src k item old)) (assoc at src (inc k))])))
                                      [ids minted-at] minted)]
          (recur (rest es) s' ids
                 ;; the want each unit's last written outcome answered
                 (cond-> wants (and (= :provision-recorded (:event e)) (seq out))
                   (assoc (:unit e) (outcome-want s e)))
                 rows' minted-at
                 (cond-> dropped
                   (empty? out) (update (:event e) (fnil inc 0))
                   ;; ids heard that no row names — the stream never held an item by that id
                   ;; (the old fold ignored hearing it too) or its event was not written — by kind
                   (seq unnamed) (as-> d (merge-with + d unnamed)))))
        {:ctx (-> ctx (assoc-in [:states ws] s) (assoc-in [:ids ws] ids) (assoc-in [:wants ws] wants))
         :rows rows
         :dropped dropped}))))

