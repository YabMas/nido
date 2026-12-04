(ns nido.coordinator.view.spend
  "Where nido's work spent tokens and wall clock: the one read model over Metrology's agent
   series and nido's records of turns, loops, sessions and ledgers, read by the dashboard's Spend
   page and by `bb nido:spend:show` alike.

   HIDES how a conversation is joined to its owner — a core turn's recorded conversation, a loop
   launch's record, a person's session by the directory it ran in, a subagent through its parent —
   how a stage is read off a workstream's ledger, the order of precedence that splits wall clock,
   which tier a window is read from, and what counts as repeated or wasted spend.

   `gather` is where untrusted shape becomes trusted: it reads the store and the records and
   answers a SpendInput. `model` is a pure function of that input, and `owner-of` of one
   conversation and the facts gather read. Every token figure comes from the store's agent series
   alone; a launch's own usage report is never read, so a call is counted once."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.session-events :as session-events]
   [nido.coordinator.record.turns :as rturns]
   [nido.coordinator.record.workstream :as ws]
   [nido.metrology.sample :as sample]
   [nido.metrology.store :as store]
   [nido.platform.clutch :as clutch]
   [nido.platform.project :as project]))

;; ── figures ──────────────────────────────────────────────────────────────────

(def token-kinds [:input :output :cache-read :cache-write])

(def ^:private any-model
  "The model a token count names when it stands for every model — an unavailable figure, which
   has no model to be broken down by."
  "*")

(defn- iso [ms] (str (java.time.Instant/ofEpochMilli ms)))

(defn- series-state
  "How the store's agent series stand over [from, to): :none before they began (or when they never
   did), :partial when they began inside it, :whole when they cover it — with why, for the first two."
  [since from to]
  (cond
    (nil? since)    [:none "no :agents pass has run on this machine; the agent series have not begun"]
    (<= to since)   [:none (str "the agent series began at " (iso since) ", after this span")]
    (< from since)  [:partial (str "the agent series began at " (iso since)
                                   "; spend before it is in no figure")]
    :else           [:whole nil]))

(defn- figure
  "`x` — a number, or a SpendFigure already saying what its records lack — as a SpendFigure under
   series state `st`: unavailable when either says so, partial saying every reason when either is."
  [[state why] x]
  (cond
    (and (map? x) (:unavailable x)) x
    (= :none state)                 {:unavailable why}
    (map? x)                        (cond-> x (= :partial state) (update :partial str "; " why))
    (= :partial state)              {:value x :partial why}
    :else                           x))

(defn- unavailable-tokens [why]
  (into {} (map (fn [k] [[k any-model] {:unavailable why}])) token-kinds))

(defn- tokens-figures
  "Raw token counts `{[kind model] n}` as SpendTokens under `st` — or, when `blocked` names a
   source that could not be read, every kind unavailable saying so."
  [st counts & [blocked]]
  (cond
    blocked             (unavailable-tokens blocked)
    (= :none (first st)) (unavailable-tokens (second st))
    :else               (into {} (map (fn [[k n]] [k (figure st n)])) counts)))

(defn- add-counts [a b] (merge-with + a b))

;; ── spend events: each pass's increase of a conversation's counters ─────────

(defn- baseline
  "The counters a conversation's first point in the window is measured from: its last point
   before the window where the store holds one; else nothing — zero — when its first message is
   later than the store's first :agents pass `since`, so a conversation that began after the series
   did is placed whole at the pass that first read it, however that pass's point is stamped; else
   its first point itself — its counters at the first pass that read it — for a conversation
   already under way before the first :agents pass, whose earlier spend is in no window."
  [{:keys [before first-message-at points]} since]
  (let [p0 (first points)]
    (cond
      before                     before
      (nil? p0)                  nil
      (and since first-message-at (> first-message-at since)) {:tokens {} :busy-ms 0}
      :else                      p0)))

(defn- increase [a b] (max 0 (- (or b 0) (or a 0))))

(defn- changes-of
  "Conversation `c`'s changes, one per point in the window: each token counter's signed change
   since the point before it, and the increase of its busy time."
  [c since]
  (let [base (baseline c since)]
    (->> (map vector (cons base (:points c)) (:points c))
         (keep (fn [[prev cur]]
                 (when prev
                   (let [ks (distinct (concat (keys (:tokens prev)) (keys (:tokens cur))))]
                     {:unit (:unit c) :at (:at cur)
                      :family [(:provider c) (or (:parent c) (:conversation c))]
                      :tokens (into {} (map (fn [k] [k (- (get-in cur [:tokens k] 0) (get-in prev [:tokens k] 0))])) ks)
                      :busy-ms (increase (:busy-ms prev) (:busy-ms cur))}))))
         vec)))

(defn- allocate
  "Deal `g` out over `xs` — [key n] with n positive — in their order, each taking what it rose by
   until `g` is spent: {key share}, the shares summing to the lesser of `g` and the rises."
  [g xs]
  (second (reduce (fn [[left out] [k n]]
                    (let [c (min n left)]
                      [(- left c) (cond-> out (pos? c) (assoc k c))]))
                  [(max 0 g) {}] xs)))

(defn- family-events
  "One conversation family's changes at one pass — the conversation's and its subagents', and its
   totals' where it has them — as spend events. What the family spent is the rise of its totals,
   per kind over every unit and model, and of their busy time: a message whose unit, agent type
   or model changed between passes moves within the totals and adds nothing, wherever its old
   counter was left. That rise is dealt out over the units and models whose counters rose, so no
   event says more than its counter rose by. A family with no totals spends what its counters
   rose by, less what they fell by."
  [changes total-changes]
  (let [nets (reduce (fn [m ch]
                       (reduce (fn [m [k d]] (update m [(:unit ch) k] (fnil + 0) d))
                               (update m [(:unit ch) :busy] (fnil + 0) (:busy-ms ch))
                               (:tokens ch)))
                     (sorted-map-by (fn [a b] (compare (str a) (str b))))
                     changes)
        rises (fn [pick] (filter (fn [[[_ k] d]] (and (pick k) (pos? d))) nets))
        total (fn [kind] (reduce + 0 (keep #(get-in % [:tokens [kind "*"]]) total-changes)))
        g-tok (fn [kind] (if (seq total-changes)
                           (total kind)
                           (reduce + 0 (keep (fn [[[_ k] d]] (when (and (vector? k) (= kind (first k))) d)) nets))))
        g-busy (if (seq total-changes)
                 (reduce + 0 (map :busy-ms total-changes))
                 (reduce + 0 (keep (fn [[[_ k] d]] (when (= :busy k) d)) nets)))
        shares (merge (into {} (mapcat (fn [kind] (allocate (g-tok kind) (rises #(and (vector? %) (= kind (first %)))))))
                            token-kinds)
                      (allocate g-busy (rises #{:busy})))
        at (:at (first changes))]
    (for [unit (distinct (map :unit changes))
          :let [tk (into {} (keep (fn [[[u k] n]] (when (and (= u unit) (vector? k)) [k n]))) shares)
                busy (get shares [unit :busy] 0)]
          :when (or (seq tk) (pos? busy))]
      {:unit unit :at at :tokens tk :busy-ms busy})))

(defn- spend-events
  "Every conversation's spend events — {:unit :at :tokens :busy-ms} — one per point in the window
   that spent anything, its family's spend at that pass dealt out (`family-events`)."
  [conversations since]
  (let [family (fn [c] [(:provider c) (or (:parent c) (:conversation c))])
        first-at (update-vals (group-by family conversations)
                              (fn [cs] (some->> cs (keep :first-message-at) seq (apply min))))
        totals (for [c conversations :when (:totals c)
                     ch (changes-of {:before (get-in c [:totals :before]) :points (get-in c [:totals :points])
                                     :first-message-at (first-at (family c)) :unit (:unit c)
                                     :provider (:provider c) :conversation (:conversation c)}
                                    since)]
                 ch)
        totals-at (group-by (juxt :family :at) totals)]
    (->> (mapcat #(changes-of % since) conversations)
         (group-by (juxt :family :at))
         (mapcat (fn [[k chs]] (family-events chs (get totals-at k))))
         (sort-by (juxt :unit :at))
         vec)))

;; ── owners ───────────────────────────────────────────────────────────────────

(defn- ws-of-key [k] (let [[p w] (str/split (str k) #"/" 2)] [p w]))

(defn ^{:malli/schema [:=> [:cat :map :map] :SpendOwner]}
  owner-of
  "Whose conversation `conversation` (an AgentSeries) is, from `facts` — {:turns :launches :loops
   :sessions :parents} keyed by conversation id (loops by loop id; :parents the owners already
   decided, by conversation id). In this order: the core turn that recorded it, as :conductor for
   a turn with no unit and :seat otherwise; the loop launch that recorded it, as the role its
   record names; the session in whose home or worktree it ran, as :person, or the clutch whose
   operator directory it ran in, as :operator; for a subagent, its parent's owner — as :specialist
   when the parent's is a workstream's. Every other conversation is :unattributed, saying why."
  [{:keys [kind conversation parent agent-type] :as _conversation}
   {:keys [turns launches loops sessions parents unreadable]}]
  (let [ws-owner? (fn [o] (contains? o :ws))]
    (if (= :subagent kind)
      (let [po (get parents parent)]
        (cond
          (nil? po)     {:role :unattributed :why (str "its parent conversation " parent " was not read")}
          (ws-owner? po) {:role :specialist :project (:project po) :ws (:ws po)
                          :parent parent :agent-type agent-type}
          :else         po))
      (if-let [t (get turns conversation)]
        {:role (if (:unit t) :seat :conductor) :project (:project t) :ws (:ws t) :turn (:turn t)}
        (if-let [l (get launches conversation)]
          (let [lp (get loops (:loop l))]
            (if lp
              {:role (:role l) :project (:project lp) :ws (:ws lp) :loop (:loop l) :launch (:launch l)}
              {:role :unattributed :why (str "its launch's loop " (:loop l) " was not read")}))
          (if-let [s (get sessions conversation)]
            (let [o (:owner s)]
              (case (:kind o)
                :session  {:role :person :project (:project o) :ws (:ws o) :session (:session o)}
                :operator {:role :operator :clutch (:clutch o)}
                {:role :unattributed :why (str "it ran in " (:cwd s) ", no workstream's session or operator directory")}))
            {:role :unattributed
             :why (if (seq unreadable)
                    (str "no record names it; unreadable: " (str/join ", " (map :source unreadable)))
                    "no core turn, loop launch, session or operator chat records it")}))))))

(defn- owners
  "Every conversation's owner by unit, subagents after the conversations they belong to."
  [{:keys [conversations turns launches loops sessions unreadable]}]
  (let [by-conv (fn [xs] (into {} (keep (fn [x] (when-let [c (:conversation x)] [c x]))) xs))
        facts {:turns (by-conv turns) :launches (by-conv launches)
               :loops (into {} (map (juxt :loop identity)) loops)
               :sessions (by-conv sessions) :unreadable unreadable}
        {subs true tops false} (group-by #(= :subagent (:kind %)) conversations)
        top-owners (into {} (map (fn [c] [(:unit c) (owner-of c facts)])) tops)
        parents (into {} (map (fn [c] [(:conversation c) (top-owners (:unit c))])) tops)]
    (into top-owners
          (map (fn [c] [(:unit c) (owner-of c (assoc facts :parents parents))]))
          subs)))

;; ── stages ───────────────────────────────────────────────────────────────────

(def ^:private stage-of-kind
  "The stage each ledger kind that moves a workstream between stages puts it in. A kind not here
   moves it nowhere: the stage stays what the newest such entry before it says."
  {:baseline :survey :baseline-review :survey
   :design :design :design-decision :design :design-verdict :design
   :design-cleared :build :design-approved :build :layer-completed :build
   :implementation-plan :build :implementation-completed :build
   :review :review :findings :review :findings-resolved :review
   :qa-plan :qa :qa-walk :qa
   :landing :landing :merged :landing :pr-opened :landing :ship-submitted :landing})

(def ^:private loop-stage {:baseline :survey :design :design :diff :review})

(defn- stage-at
  "The stage `marks` (a ledger, oldest first) was in at `t`."
  [marks t]
  (or (->> marks (filter #(<= (:at %) t)) (keep #(stage-of-kind (:kind %))) last)
      :intent))

;; ── wall clock ───────────────────────────────────────────────────────────────

(def ^:private grain {:raw 60000 :1m 60000 :1h 3600000})

(def ^:private admission-unavailable
  {:unavailable "nido keeps no record of when a wait for memory ended"})

(defn- slots
  "[from, to) cut at the grain's boundaries: [[s e] …], the first and last possibly shorter, so
   their widths sum to the span."
  [from to g]
  (when (< from to)
    (loop [s from acc []]
      (if (>= s to)
        acc
        (let [e (min to (* g (inc (quot s g))))]
          (recur e (conj acc [s e])))))))

(defn- in? [[s e] t] (and (<= s t) (< t e)))

(defn- meets? [[s e] [a b]] (and (< a e) (> (or b Long/MAX_VALUE) s)))

(defn- waiting-spans
  "When workstream `k` waited on a person: each unanswered blocker, each run that ended asking
   until its turn's next run launched, each person's session from a stop to its next prompt."
  [k marks turns sessions]
  (concat
   (for [m marks :when (= :blocker (:kind m))] [(:at m) (:answered-at m)])
   (for [t turns :when (= k (str (:project t) "/" (:ws t)))
         [r nxt] (map vector (:runs t) (concat (rest (:runs t)) [nil]))
         :when (and (:asked? r) (:last-write-at r))]
     [(:last-write-at r) (:launched-at nxt)])
   ;; A stop waits until its SESSION is prompted again, in whichever of its conversations.
   (for [[_ ss] (group-by #(select-keys (:owner %) [:project :ws :session])
                          (filter #(let [o (:owner %)]
                                     (and (= :session (:kind o)) (= k (str (:project o) "/" (:ws o)))))
                                  sessions))
         :let [prompts (sort (mapcat :prompts ss))]
         stop (mapcat :stops ss)
         :let [nxt (first (filter #(> % stop) prompts))]]
     [stop nxt])))

(defn- split-wall-clock
  "Span [from, to) split, slot by slot at grain `g`, into working where any of `busy-at` falls,
   else waiting where a span of `waits` meets it, else neither."
  [from to g busy-at waits]
  (reduce (fn [acc [s e :as slot]]
            (let [w (- e s)]
              (cond
                (some #(in? slot %) busy-at) (update acc :working + w)
                (some #(meets? slot %) waits) (update acc :waiting + w)
                :else (update acc :neither + w))))
          {:span (max 0 (- to from)) :working 0 :waiting 0 :neither 0}
          (slots from to g)))

(defn- wall-clock-figures [st split blocked]
  (let [f (fn [n] (if blocked {:unavailable blocked} (figure st n)))]
    {:span (f (:span split)) :working (f (:working split)) :waiting (f (:waiting split))
     :neither (f (:neither split)) :admission admission-unavailable}))

;; ── the model ────────────────────────────────────────────────────────────────

(def ^:private work-roles
  #{:conductor :seat :review-judge :review-amender :review-warden :review-fixer :specialist :person})

(defn- sum-tokens [evs] (reduce add-counts {} (map :tokens evs)))

(defn- day-of [ms] (str (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) java.time.ZoneOffset/UTC))))

(def ^:private record-sources
  "The records whose loss leaves any conversation's owner unknown. A ledger is not among them: one
   that could not be read costs only the figures that read it."
  #{"projects" "turns" "loops" "launches" "sessions"})

(defn- source-kind
  "Which of the sources a figure reads an :unreadable entry's source is: :store, :records, a
   workstream's ledger [:ledger <project/ws>], a workstream's turn runs whose times are missing
   [:runs <project/ws>], or :other."
  [source]
  (let [[head tail] (str/split source #": |:| " 2)]
    (cond
      (= "store" head)        :store
      (record-sources head)   :records
      (= "ledgers" head)      [:ledger tail]
      (= "runs" head)         [:runs (some->> (str/split (str tail) #"/") (take 2) (str/join "/"))]
      :else                   :other)))

(defn- blocked-by
  "Why a figure that reads `sources` — any of :store, :records, a workstream's [:ledger k] or
   [:runs k], and [:ledger :any] or [:runs :any] for every workstream's — cannot be told: each of
   them listed in `unreadable`, or nil when every one was read. The one place a figure's
   availability is derived from what it reads."
  [unreadable sources]
  (let [reads? (fn [k] (or (contains? sources k)
                           (and (vector? k) (contains? sources [(first k) :any]))))
        bad    (filter #(reads? (source-kind (:source %))) unreadable)]
    (when (seq bad)
      (str "could not read " (str/join "; " (map #(str (:source %) " (" (:why %) ")") bad))))))

(defn- end-of-ws
  "When workstream ledger `marks` landed or closed, or nil while it is open."
  [marks]
  (some->> marks (filter #(#{:merged :closed} (:kind %))) seq (map :at) (apply max)))

(defn- waste-items
  "The repeated or wasted spend nido's records name, whatever workstream it is of: every launch of
   a round after its loop's first, of a loop that timed out, every relaunch and stand-in, every
   failed or cancelled turn — each listed once, under the first reason that holds, with the
   workstream key it is of, its loop for a launch, and the conversation whose tokens it spent."
  [{:keys [launches loops turns unreadable]}]
  (let [untimed  (into {} (keep (fn [{:keys [source why]}]
                                  (when-let [[_ k] (re-matches #"runs: (.+)" source)]
                                    (when-let [[_ n] (re-find #"^(\d+) " why)] [k (parse-long n)]))))
                       unreadable)
        loops-by (into {} (map (juxt :loop identity)) loops)
        first-round (into {} (map (fn [[l ls]] [l (apply min (map :round ls))]))
                          (group-by :loop launches))]
    (vec
     (concat
      (for [l launches
            :let [lp (loops-by (:loop l))
                  why (cond (= :stand-in (:attempt l)) :stand-in
                            (= :relaunch (:attempt l)) :relaunch
                            (= :timed-out (:status lp)) :timed-out-loop
                            (> (:round l) (first-round (:loop l))) :later-round)]
            :when (and lp why)]
        {:why why :ref (:launch l) :loop (:loop l) :key (str (:project lp) "/" (:ws lp)) :conversation (:conversation l)
         :wall-ms (if (:ended-at l)
                    (- (:ended-at l) (:started-at l))
                    {:unavailable "the launch has not ended"})})
      (for [t turns :when (#{:failed :cancelled} (:status t))]
        {:why (if (= :failed (:status t)) :failed-turn :cancelled-turn)
         :ref (:turn t) :key (str (:project t) "/" (:ws t)) :conversation (:conversation t)
         :wall-ms (let [rs    (:runs t)
                        lost  (get untimed (str (:project t) "/" (:ws t) "/" (:turn t)) 0)
                        all   (+ (count rs) lost)
                        ended (filter :last-write-at rs)
                        n     (reduce + 0 (map #(- (:last-write-at %) (:launched-at %)) ended))]
                    (cond
                      (zero? all)                {:unavailable "the turn records no run"}
                      (empty? ended)             {:unavailable "none of its runs records both a launch and a last write"}
                      (< (count ended) all)      {:value n :partial (str (- all (count ended)) " of its "
                                                                         all " runs record no launch or last write")}
                      :else                      n))})))))

(defn- side
  "One side of a comparison: `subject` with its tokens, wall clock and waste tokens."
  [subject tokens wall waste-tokens]
  {:subject subject :tokens tokens :wall-clock wall :waste-tokens waste-tokens})

(defn ^{:malli/schema [:=> [:cat :SpendInput] :SpendModel]}
  model
  "The SpendModel of `input`, a SpendInput as `gather` answers it: tokens by kind and model per
   conversation, turn, role, stage and workstream, with the clutch-wide operator total and the
   unattributed total; each workstream's wall clock split into agent working, waiting on a person
   and neither; its repeated or wasted spend; daily totals per project; a comparison when one was
   asked for; when the agent series began; and what could not be read. Reads no source."
  [{:keys [window since conversations turns loops launches sessions ledgers compare unreadable]
    :as input}]
  (let [{:keys [from to tier]} window
        st        (series-state since from to)
        g         (grain tier)
        ;; Every figure's availability is derived here from the sources it reads, and its
        ;; coverage from the series state of its span.
        blocked   (fn [sources] (blocked-by unreadable sources))
        fig       (fn [st sources x] (if-let [b (blocked sources)] {:unavailable b} (figure st x)))
        toks      (fn [st sources counts] (tokens-figures st counts (blocked sources)))
        owned     #{:store :records}
        owner     (owners input)
        ws-key    (fn [o] (when (:ws o) (str (:project o) "/" (:ws o))))
        loops-by  (into {} (map (juxt :loop identity)) loops)
        ;; A conversation several launches or turns ran in — a fixer resumed round after round, a
        ;; conductor turn after turn — has each spend event placed with the record of it that
        ;; started latest before the event: its own share, never the conversation's whole spend.
        conv-of   (into {} (keep (fn [c] (when (= :conversation (:kind c)) [(:unit c) (:conversation c)])))
                        conversations)
        starts    (fn [xs start-of] (->> xs
                                         (keep (fn [x] (when-let [s (and (:conversation x) (start-of x))] [s x])))
                                         (group-by (comp :conversation second))
                                         (into {} (map (fn [[c ss]] [c (sort-by first ss)])))))
        launch-starts (starts launches :started-at)
        turn-starts   (starts turns #(some->> (:runs %) seq (map :launched-at) (apply min)))
        record-at (fn [ss at] (second (last (filter #(< (first %) at) ss))))
        owner-at  (memoize
                   (fn [e]
                     (let [o (owner (:unit e)) c (conv-of (:unit e))]
                       (cond
                         (:launch o) (let [l  (record-at (launch-starts c) (:at e))
                                           lp (some-> l :loop loops-by)]
                                       (if lp
                                         (assoc o :role (:role l) :project (:project lp) :ws (:ws lp)
                                                  :loop (:loop l) :launch (:launch l))
                                         o))
                         (:turn o)   (if-let [t (record-at (turn-starts c) (:at e))]
                                       (assoc o :role (if (:unit t) :seat :conductor) :project (:project t)
                                                :ws (:ws t) :turn (:turn t))
                                       o)
                         :else       o))))
        evs       (spend-events conversations since)
        by-unit   (group-by :unit evs)
        unit-of   (into {} (map (juxt :conversation :unit)) conversations)
        stage-of  (fn [e]
                    (let [o (owner-at e) k (ws-key o)]
                      (cond
                        (nil? k)  :unattributed
                        (:loop o) (loop-stage (:kind (loops-by (:loop o))) :review)
                        :else     (stage-at (get ledgers k) (:at e)))))
        ;; A conversation's own tokens are the store's alone; a figure that also needs the
        ;; records to say whose they are reads those too.
        tf        (fn [counts] (toks st #{:store} counts))
        tfw       (fn [counts] (toks st owned counts))
        wastes    (waste-items input)
        ;; A waste item's spend is the events placed with that launch or turn alone.
        waste-evs (fn [w] (filter (fn [e] (let [o (owner-at e)]
                                            (if (:loop w)
                                              (and (= (:loop w) (:loop o)) (= (:ref w) (:launch o)))
                                              (and (= (:ref w) (:turn o)) (= (:key w) (ws-key o))))))
                                  (get by-unit (unit-of (:conversation w)))))
        waste-row (fn [w] (-> (select-keys w [:why :ref])
                              (assoc :wall-ms (fig st #{:records} (:wall-ms w)))
                              (assoc :tokens (tfw (sum-tokens (waste-evs w))))))
        conv-rows (vec (for [c conversations
                             :let [es (by-unit (:unit c))]]
                         {:unit (:unit c) :owner (owner (:unit c))
                          :started-at (:first-message-at c)
                          :busy-ms (fig st #{:store} (reduce + 0 (map :busy-ms es)))
                          :tokens (tf (sum-tokens es))}))
        ws-keys   (->> (concat (keep #(ws-key (owner (:unit %))) conversations) (keys ledgers))
                       distinct sort)
        ws-row    (fn [k]
                    (let [[p w] (ws-of-key k)
                          es    (filter #(= k (ws-key (owner-at %))) evs)
                          marks (get ledgers k)
                          start (some->> marks seq (map :at) (apply min))
                          s0    (when start (max from start))
                          s1    (min to (or (end-of-ws marks) to))
                          split (if (and s0 (< s0 s1))
                                  (split-wall-clock s0 s1 g (keep #(when (pos? (:busy-ms %)) (:at %)) es)
                                                    (waiting-spans k marks (:turns input) sessions))
                                  {:span 0 :working 0 :waiting 0 :neither 0})]
                      {:project p :ws w
                       :tokens (tfw (sum-tokens es))
                       :by-stage (if marks
                                   (into {} (map (fn [[s xs]] [s (tfw (sum-tokens xs))])) (group-by stage-of es))
                                   (let [{looped true other false} (group-by #(some? (:loop (owner-at %))) es)]
                                     (cond-> (into {} (map (fn [[s xs]] [s (tfw (sum-tokens xs))])) (group-by stage-of looped))
                                       (seq other) (assoc :unattributed
                                                          (unavailable-tokens "its ledger could not be read, so the stage of its spend outside review loops is unknown")))))
                       :by-role (into {} (keep (fn [[r xs]] (when (work-roles r) [r (tfw (sum-tokens xs))])))
                                      (group-by #(:role (owner-at %)) es))
                       :by-turn (into {} (keep (fn [[t xs]] (when t [t (tfw (sum-tokens xs))])))
                                      (group-by #(:turn (owner-at %)) es))
                       :by-conversation (into {} (map (fn [[u xs]] [u (tfw (sum-tokens xs))])) (group-by :unit es))
                       :wall-clock (wall-clock-figures (if s0 (series-state since s0 (max s1 (inc s0))) st) split
                                                       (or (blocked (conj owned [:ledger k] [:runs k]))
                                                           (when-not (seq marks) "its ledger was not read")))
                       :waste (mapv waste-row (filter #(= k (:key %)) wastes))}))
        ws-rows   (mapv ws-row ws-keys)
        of-role   (fn [pred] (filter #(pred (owner-at %)) evs))
        days      (vec (for [[[p d] es] (sort-by key (group-by (fn [e] [(:project (owner-at e)) (day-of (:at e))])
                                                              (of-role :ws)))
                             :let [d0 (.toEpochMilli (.toInstant (.atStartOfDay (java.time.LocalDate/parse d) java.time.ZoneOffset/UTC)))
                                   a  (max from d0)
                                   b  (min to (+ d0 86400000))
                                   dst (series-state since a b)]]
                         {:project p :day d
                          :tokens (toks dst owned (sum-tokens es))
                          :working-ms (fig dst owned (:working (split-wall-clock a b g (keep #(when (pos? (:busy-ms %)) (:at %)) es) [])))}))
        waste-tokens (fn [ws] (tfw (sum-tokens (distinct (mapcat waste-evs ws)))))
        ;; A side names a workstream as project/ws, or by its id alone — the first project's that
        ;; holds it, so one id two projects share is told apart by project/ws or gather's :project.
        ws-side   (fn [id]
                    (let [k? #(if (str/includes? id "/") (= id %) (= id (second (ws-of-key %))))
                          r (some #(when (k? (str (:project %) "/" (:ws %))) %) ws-rows)
                          k (some #(when (k? %) %) ws-keys)]
                      (side {:ws id}
                            (or (:tokens r) (tfw {}))
                            (or (:wall-clock r)
                                (wall-clock-figures st {:span 0 :working 0 :waiting 0 :neither 0}
                                                    "its ledger was not read"))
                            (waste-tokens (filter #(= k (:key %)) wastes)))))
        range-side (fn [{a :from b :to :as sp}]
                     (let [rst   (series-state since a b)
                           in?   #(and (<= a (:at %)) (< (:at %) b))
                           es    (filter in? evs)
                           waits (mapcat (fn [k] (waiting-spans k (get ledgers k) (:turns input) sessions))
                                         (keys ledgers))
                           split (split-wall-clock a b g (keep #(when (pos? (:busy-ms %)) (:at %)) es) waits)
                           wasted (set (mapcat waste-evs wastes))]
                       (side sp
                             (toks rst #{:store} (sum-tokens es))
                             (wall-clock-figures rst split (blocked (conj owned [:ledger :any] [:runs :any])))
                             (toks rst owned (sum-tokens (filter wasted es))))))]
    (cond-> {:window window
             :since since
             :conversations conv-rows
             :workstreams ws-rows
             :operator {:tokens (tfw (sum-tokens (of-role #(= :operator (:role %)))))}
             :unattributed {:tokens (tfw (sum-tokens (of-role #(= :unattributed (:role %)))))}
             :days days
             :unreadable (vec unreadable)}
      (:workstreams compare) (assoc :compare {:sides (mapv ws-side (:workstreams compare))})
      (:ranges compare)      (assoc :compare {:sides (mapv range-side (:ranges compare))}))))

;; ── gather: where untrusted shape becomes the model's input ─────────────────

(def ^:private token-metric
  {:agent/input-tokens :input :agent/output-tokens :output
   :agent/cache-read-tokens :cache-read :agent/cache-write-tokens :cache-write})

(defn- value-of
  "A raw point's value, or a bucket's last — a counter's value at the end of its bucket."
  [p]
  (if (contains? p :last) (:last p) (:v p)))

(defn- ms-of [iso-str] (try (.toEpochMilli (java.time.Instant/parse (str iso-str))) (catch Exception _ nil)))

(def ^:private total-metric
  {:agent/conversation-input-tokens :input :agent/conversation-output-tokens :output
   :agent/conversation-cache-read-tokens :cache-read :agent/conversation-cache-write-tokens :cache-write})

(defn- counters
  "One unit's counters as `key-of` ([metric label] → a token key, or nil) and `busy` name them:
   its last before the window, {:at :tokens :busy-ms}, and one point per pass in the window, oldest
   first — a counter a pass did not carry kept at its last value."
  [bf sr key-of busy]
  (let [counter-m? (fn [m label] (or (key-of m label) (= busy m)))
        state  (fn [acc [[_ metric label] p]]
                 (if-let [k (key-of metric label)]
                   (assoc-in acc [:tokens k] (value-of p))
                   (if (= busy metric) (assoc acc :busy-ms (value-of p)) acc)))
        bf     (filter (fn [[[_ m l]]] (counter-m? m l)) bf)
        before* (when (seq bf)
                  (-> (reduce state {:tokens {} :busy-ms 0} bf)
                      (assoc :at (apply max (map (comp :t val) bf)))
                      (update :busy-ms long)))
        at-t   (->> (for [[[_ m l :as k] ps] sr :when (counter-m? m l), p ps] [(:t p) [k p]])
                    (group-by first) (sort-by key))
        pt     (fn [t acc] {:at t :tokens (update-vals (:tokens acc) long) :busy-ms (long (:busy-ms acc 0))})
        start  (or (some-> before* (dissoc :at)) {:tokens {} :busy-ms 0})
        ;; A bucket's :last is its counters at its last pass. The unit's first pass in its
        ;; first bucket is the earliest :first-t of its counters there; the counters read
        ;; at that pass, each at its :first, are kept as a point of their own, and a
        ;; counter first read at a later pass is not in it — so the spend between that
        ;; pass and the bucket's last is never taken for spend before the series.
        [t0 kps0] (first at-t)
        firsts  (filter (fn [[_ [_ p]]] (:first-t p)) kps0)
        pass0   (some->> firsts (map (fn [[_ [_ p]]] (:first-t p))) seq (apply min))
        initial (when pass0
                  (pt t0 (reduce state start (keep (fn [[_ [k p]]] (when (= pass0 (:first-t p)) [k {:v (:first p)}]))
                                                   firsts))))]
    {:before (some-> before* (update :tokens update-vals long))
     :points (into (if initial [initial] [])
                   (map (fn [[t acc]] (pt t acc)))
                   (rest (reductions (fn [[_ cur] [t kps]] [t (reduce state cur (map second kps))])
                                     [nil start] at-t)))}))

(defn- agent-series
  "Every agent conversation `span` (a `store/read-span` answer) holds a point of, as AgentSeries:
   its unit read back by `sample/agent-unit`, its last counters before the window, and its
   cumulative counters at each pass in the window — a counter a pass did not carry kept at its
   last value, so a model that pass left out is never read as reset — and, for a conversation, its
   totals over all of its units and models alike, under :totals with every model as \"*\"."
  [{:keys [series before]}]
  (let [by-unit (group-by (fn [[[u]]] u) (concat series (map (fn [[k p]] [k [p]]) before)))
        units   (keep (fn [u] (when-let [id (sample/agent-unit u)] [u id])) (keys by-unit))]
    (vec
     (for [[u id] (sort-by first units)
           :let [mine   (fn [m] (filter (fn [[[uu]]] (= u uu)) m))
                 bf     (mine before)
                 sr     (mine series)
                 own    (counters bf sr (fn [m label] (when-let [k (token-metric m)] [k (str label)])) :agent/busy-ms)
                 totals (counters bf sr (fn [m _] (when-let [k (total-metric m)] [k "*"])) :agent/conversation-busy-ms)
                 first-msg (some->> (concat (mine series) (map (fn [[k p]] [k [p]]) bf))
                                    (filter (fn [[[_ m]]] (= :agent/first-message-ms m)))
                                    (mapcat (fn [[_ ps]] (map value-of (if (map? ps) [ps] ps))))
                                    seq (apply min) long)]]
       (merge {:unit u :provider (:provider id)
               :first-message-at first-msg
               :before (:before own)
               :points (:points own)}
              (if (:parent id)
                {:kind :subagent :conversation (:conversation id) :parent (:parent id)
                 :agent-type (:agent-type id) :agent-id (:agent-id id)}
                (cond-> {:kind :conversation :conversation (:conversation id)}
                  (or (:before totals) (seq (:points totals))) (assoc :totals totals))))))))

(defn- pass-at
  "The time of the pass an `agent-pass` point marks — the value the pass wrote, its own time, never
   the point's :t, which a bucket floors: a raw point's value, or of a bucket's passes the first
   (`:min`) or the last (`:max`) as `end` says."
  [p end]
  (long (if (contains? p :v) (:v p) (get p end))))

(defn- first-pass
  "When the store at `root` first ran an :agents pass — its oldest `agent-pass` point's own time
   in any tier — or nil when it never has. Each tier is read over its own retention, coarsest
   first: the oldest pass the store still holds is in the coarsest tier that has aggregated it."
  [root now]
  (some->> [[:1h 400] [:1m 14] [:raw 2]]
       (keep (fn [[tier days]]
               (some->> (get-in (store/read-span root (- now (* days 86400000)) (inc now)
                                                 {:tier tier :unit-prefix "agent-pass"})
                                [:series ["agent-pass" :agent/pass nil]])
                        seq (map #(pass-at % :min)) (apply min))))
       seq
       (apply min)))

(defn- pass-times
  "The :agents passes `span` holds in the window, and the last before it, each at its own time —
   of a bucket, its last pass's."
  [{:keys [series before]}]
  (let [k ["agent-pass" :agent/pass nil]]
    (vec (sort (concat (map #(pass-at % :max) (get series k))
                       (some-> (get before k) (pass-at :max) vector))))))

(defn- attempt
  "Run `f`, answering [value nil], or [nil {:source source :why …}] when it throws."
  [source f]
  (try [(f) nil]
       (catch Throwable t [nil {:source source :why (or (ex-message t) (.getSimpleName (class t)))}])))

(defn- turn-fact
  "A core turn as a TurnFact, with ::untimed — how many of its runs record no launch time and so
   are no run of it — and ::unread — the files of its directory that did not read — for gather to
   list before the fact leaves it."
  [{:keys [project ws turn unit status conversation runs unreadable]}]
  {:project (str project) :ws ws :turn turn :unit unit :conversation conversation :status status
   :runs (vec (for [{:keys [launched-ms last-write-ms asked?]} runs :when launched-ms]
                {:launched-at launched-ms :last-write-at last-write-ms :asked? (boolean asked?)}))
   ::untimed (count (remove :launched-ms runs))
   ::unread (vec unreadable)})

(defn- place-owner
  "Whose directory `cwd` is: the session of a workstream's unit whose worktree or home holds it,
   the clutch's operator directory, or neither."
  [cwd places operator-dir clutch-name]
  (let [under? (fn [d] (and d cwd (or (= cwd d) (str/starts-with? cwd (str d "/")))))]
    (or (some (fn [{:keys [project ws session cwd* home]}]
                (when (or (under? cwd*) (under? home))
                  {:kind :session :project project :ws ws :session session}))
              (sort-by #(- (count (str (:cwd* %)))) places))
        (when (under? operator-dir) {:kind :operator :clutch clutch-name})
        {:kind :none})))

(defn- clutch-name
  "The name of the clutch this process acts for, from `clutch/current`'s tagged answer: a
   registered clutch's own name, \"legacy\" on a machine with no clutch registry. Throws when no
   clutch resolves, so the operator's conversations are never given a clutch that is not theirs."
  []
  (let [[tag v] (clutch/current)]
    (case tag
      :clutch (:name v)
      :legacy "legacy"
      (throw (ex-info (str "no clutch resolved: " (:why v)) {:refused v})))))

(defn- session-facts
  "Every conversation a person's session or a dashboard chat recorded, with whose its directory
   is and, for a session, when it was prompted and when it stopped, as {:sessions :unreadable}:
   every session's log is read, however long ago it was last written, since a session stopped
   long ago and not prompted again still waits on its person now; a chat whose record does not
   read, or a session log with a line that does not parse or a time that does not read, is listed
   unreadable."
  [root places]
  (let [clutch-name (clutch-name)
        op-dir      (str (fs/path root "operator"))
        ;; What a log fails to read is told of every log, before the directory filter drops one:
        ;; a log whose lines naming its directory do not parse has no directory, and is unreadable
        ;; all the same.
        logs        (for [{:keys [id cwd events unparsed untimed-cwd?]} (session-events/conversation-logs)
                          :let [untimed (count (filter #(and (#{:prompt :stop} (:event %)) (nil? (ms-of (:at %)))) events))]]
                      {:conversation id :cwd cwd :events events
                       :why (seq (concat (when (pos? (or unparsed 0)) [(str unparsed " of its lines do not parse")])
                                         (when untimed-cwd? ["the time of its last event naming its directory does not read"])
                                         (when (pos? untimed) [(str untimed " of its prompts and stops carry no time that reads")])))})
        untimed     (filter :why logs)
        hooked      (for [{:keys [conversation cwd events]} logs
                          :when cwd
                          :let [at (fn [k] (vec (sort (keep #(when (= k (:event %)) (ms-of (:at %))) events))))]]
                      {:conversation conversation :cwd (str cwd)
                       :owner (place-owner (str cwd) places op-dir clutch-name)
                       :prompts (at :prompt) :stops (at :stop)})
        seen        (set (map :conversation hooked))
        {bad true good false} (group-by #(contains? % :unreadable) (session-events/chat-conversations))
        chats       (for [{:keys [id cwd]} good
                          :when (not (seen id))]
                      {:conversation id :cwd (str cwd)
                       :owner (place-owner (str cwd) places op-dir clutch-name)
                       :prompts [] :stops []})]
    {:sessions (vec (concat hooked chats))
     :unreadable (vec (concat
                       (map (fn [{:keys [unreadable why]}] {:source (str "sessions: chat " unreadable) :why why}) bad)
                       (map (fn [{:keys [conversation why]}]
                              {:source (str "sessions: " conversation) :why (str/join "; " why)})
                            untimed)))}))

(defn- ledger-marks
  "Workstream `ws-id` of `project`'s ledger as LedgerMarks, each blocker with when it was
   answered."
  [project ws-id]
  (let [w       (ws/read-ws (keyword project) ws-id)
        rows    (:entries w)
        answers (into {} (keep (fn [{:keys [seq kind at]}]
                                 (when (= :blocker-answered kind)
                                   (when-let [b (some-> (ws/entry-text w seq) edn/read-string :blocker-seq)]
                                     [b (ms-of at)]))))
                      rows)]
    (when-not w (throw (ex-info (str "no workstream " project "/" ws-id) {})))
    (when-let [bad (seq (remove #(ms-of (:at %)) rows))]
      (throw (ex-info (str "entries " (str/join ", " (map :seq bad)) " carry no time that reads") {})))
    (vec (for [{:keys [seq kind at]} rows
               :let [t (ms-of at)]]
           (cond-> {:seq seq :kind kind :at t}
             (= :blocker kind) (assoc :answered-at (get answers seq)))))))

(def ^:private loop-kind {:baseline-round :baseline :design-round :design :diff-review :diff})

(defn- loop-status
  "A loop's end as the model tells it apart: cleared, asked, timed out, stopped, or another end;
   nil while it runs."
  [status]
  (cond
    (or (nil? status) (= :running status)) nil
    (#{:cleared :sufficient :clean} status) :cleared
    (#{:asked :escalated} status)           :asked
    (= :timed-out status)                   :timed-out
    (#{:abandoned :interrupted} status)     :stopped
    :else                                   :other))

(defn- loop-facts
  "The review loops of `projects` — of workstream `ws` of `project` alone when given — that ran
   within [from, to), or whose :agent-launch records name a conversation of `conv-ids` whenever
   the loop ran, since a launch's spend is placed at the :agents pass after it, which can fall
   after its loop ended. Answers them as LoopFacts and their records as LaunchFacts; a loop whose
   records could not be read, or whose start or end does not parse, is listed unreadable, its
   launches missing."
  [projects project ws from to conv-ids]
  (let [rows  (for [p projects
                    :when (or (nil? project) (= project p))
                    [run-id sm] (records/loops (keyword p))
                    :let [{:keys [kind started-at] ws-key :ws} (:loop sm)
                          [_ w] (str/split (str ws-key) #"/" 2)]
                    :when (and (loop-kind kind) (or (nil? ws) (= ws w)))]
                (let [started (ms-of started-at)]
                  (if (and w started (or (nil? (:ended-at sm)) (ms-of (:ended-at sm))))
                    {:project p :ws w :loop run-id :kind (loop-kind kind) :started-at started
                     :ended-at (ms-of (:ended-at sm)) :status (loop-status (:status sm))}
                    {:unreadable {:source (str "loops: " p "/" run-id)
                                  :why (str "its workstream " (pr-str ws-key) ", start " (pr-str started-at)
                                            " or end " (pr-str (:ended-at sm)) " does not read")}})))
        loops (filter #(and (:loop %) (< (:started-at %) to)) rows)
        read  (for [l loops]
                [l (attempt (str "launches: " (:loop l))
                            #(->> (records/loop-records (records/loop-key (keyword (:project l)) (:loop l))
                                                       {:kinds [:agent-launch]})
                                  (filter (fn [r] (= :agent-launch (:kind r))))
                                  (mapv (fn [r] {:loop (:loop l) :launch (str (:launch r))
                                                 :conversation (:conversation r)
                                                 :stage (or (:stage r) :unknown) :round (or (:round r) 1)
                                                 :attempt (:attempt r) :role (:role r)
                                                 :started-at (:started-at r) :ended-at (:ended-at r)
                                                 :outcome (or (:outcome r) :unknown)}))))])
        kept  (filter (fn [[l [ls e]]]
                        (or e
                            (let [ended (:ended-at l)] (or (nil? ended) (>= ended from)))
                            (some #(conv-ids (:conversation %)) ls)))
                      read)]
    {:loops (mapv first kept)
     :launches (vec (mapcat (comp first second) kept))
     :unreadable (vec (concat (keep :unreadable rows) (keep (comp second second) kept)))}))

(defn ^{:malli/schema [:=> [:cat :string :int [:map [:from {:optional true} :int] [:to {:optional true} :int]
                                             [:project {:optional true} :string] [:ws {:optional true} :string]
                                             [:compare {:optional true} :map]]]
                       :SpendInput]}
  gather
  "Read what the spend model of a window needs, parsed, from the home at `root` at `now`: the
   agent series through `store/read-span`, each with its last point before the window, from the
   store of the clutch that runs the machine's :agents pass (`store/agent-store-root`, whichever
   clutch this is), and this clutch's records through Record — core turns, review loops and their
   :agent-launch records, session-event and chat conversations, ledgers. `opts`: :from/:to
   (default the last day), :project and :ws to keep one project's, or one (project,
   workstream)'s, records and the conversations they name, :compare. A source that could not be read or parsed is listed in :unreadable with
   its source and why, never read as empty."
  [root now {:keys [from to project ws compare] :as opts}]
  (let [to    (or to now)
        from  (or from (- to 86400000))
        sroot (str (store/agent-store-root))
        [span e-store] (attempt (str "store " sroot) #(store/read-span sroot from to {:unit-prefix "agent"}))
        convs (if span (agent-series span) [])
        [since e-since] (if span (attempt (str "store " sroot) #(first-pass sroot now)) [nil nil])
        ;; The conversations with spend placed in the window: a point before it alone is no spend
        ;; of it, and admits no record into it.
        conv-ids (set (keep #(when (seq (:points %)) (:conversation %)) convs))
        [projects e-proj] (attempt "projects" #(cond->> (sort (map name (keys (project/list-projects))))
                                                 project (filter #{project})))
        ;; A workstream is (project, workstream): a filter keeps a record only when both match.
        ws-ok?  (fn [p w] (and (or (nil? project) (= project p)) (or (nil? ws) (= ws w))))
        [turns e-turns] (attempt "turns" #(mapv turn-fact (rturns/turns ws)))
        [places e-places] (attempt "sessions: units"
                                   #(vec (for [p projects
                                               pl (ws/session-places (keyword p))]
                                           {:project p :ws (:ws pl) :session (:session pl)
                                            :cwd* (:cwd pl) :home (:home pl)})))
        [sess-data e-sess] (attempt "sessions" #(session-facts root (or places [])))
        sessions (:sessions sess-data)
        [loop-data e-loops] (attempt "loops" #(loop-facts projects project ws from to conv-ids))
        {:keys [loops launches unreadable]} loop-data
        ;; Keep the records of the conversations in the window, and of one project or workstream
        ;; when asked.
        ;; Every workstream whose span meets the window has a row, whether or not anything was
        ;; spent for it there: its ledger is read whatever activity the window holds.
        [listed e-list] (attempt "ledgers: listing"
                                 #(vec (for [p projects, w (ws/list-ids (keyword p)) :when (ws-ok? p w)]
                                         (str p "/" w))))
        read-ledger (fn [k] (let [[p w] (str/split k #"/" 2)]
                              [k (attempt (str "ledgers: " k) #(ledger-marks p w))]))
        listed-ledgers (for [k listed
                             :let [[_ [marks e] :as r] (read-ledger k)
                                   start (some->> marks seq (map :at) (apply min))
                                   end   (end-of-ws marks)]
                             :when (or e (and start (< start to) (or (nil? end) (>= end from))))]
                         r)
        live    (set (map first listed-ledgers))
        ws-key  (fn [p w] (str p "/" w))
        ;; A wait on an asked run meets the window when it began before the window's end and its
        ;; turn's next run had not launched by the window's start.
        asked-in? (fn [t] (some (fn [[r nxt]] (and (:asked? r) (:last-write-at r) (< (:last-write-at r) to)
                                                   (or (nil? nxt) (< from (:launched-at nxt)))))
                                (map vector (:runs t) (concat (rest (:runs t)) [nil]))))
        ;; A run meets the window when it launched before its end and last wrote after its start.
        all-turns turns
        ran-in? (fn [t] (some #(and (< (:launched-at %) to) (< from (or (:last-write-at %) (:launched-at %))))
                              (:runs t)))
        ;; A turn's runs that record no launch time are told of for every turn of a workstream in
        ;; scope, before admission: a turn whose runs all lack one meets no window by them, and
        ;; would leave with its warning.
        untimed (keep #(when (and (pos? (::untimed %)) (ws-ok? (:project %) (:ws %))
                                  (or (conv-ids (:conversation %)) (live (ws-key (:project %) (:ws %)))))
                         {:source (str "runs: " (:project %) "/" (:ws %) "/" (:turn %))
                          :why (str (::untimed %) " of its runs record no launch time")})
                      (or turns []))
        ;; A turn or session of a live workstream is kept for the waits it holds even when its
        ;; conversation spent nothing the store holds.
        turns   (filterv #(and (ws-ok? (:project %) (:ws %))
                               (or (conv-ids (:conversation %))
                                   (and (#{:failed :cancelled} (:status %)) (ran-in? %))
                                   (and (live (ws-key (:project %) (:ws %))) (asked-in? %))))
                         (or turns []))
        ;; A turn whose directory holds a file that does not read is told of whatever it spent:
        ;; its conversation, unread, names whose tokens are whose — a record of every owner — and
        ;; a run's launch or outcome, unread, is that workstream's runs.
        unread  (for [t (or all-turns [])
                      :when (ws-ok? (:project t) (:ws t))
                      {:keys [file why]} (::unread t)]
                  {:source (str (if (= "claude-session-id" file) "turns: " "runs: ")
                                (:project t) "/" (:ws t) "/" (:turn t))
                   :why (str file " does not read: " why)})
        turns   (mapv #(dissoc % ::untimed ::unread) turns)
        session-ws (fn [s] (when (= :session (get-in s [:owner :kind]))
                             (ws-key (get-in s [:owner :project]) (get-in s [:owner :ws]))))
        sessions (filterv #(and (or (conv-ids (:conversation %)) (live (session-ws %)))
                                (or (and (nil? ws) (nil? project))
                                    (and (= :session (get-in % [:owner :kind]))
                                         (ws-ok? (get-in % [:owner :project]) (get-in % [:owner :ws])))))
                          (or sessions []))
        loops   (filterv #(ws-ok? (:project %) (:ws %)) (or loops []))
        loop-ids (set (map :loop loops))
        launches (filterv #(loop-ids (:loop %)) (or launches []))
        named   (set (concat (keep :conversation turns) (keep :conversation launches) (map :conversation sessions)))
        convs   (if (or ws project)
                  (filterv #(or (named (:conversation %)) (named (:parent %))) convs)
                  convs)
        ws-keys (distinct (concat (map #(ws-key (:project %) (:ws %)) turns)
                                  (map #(ws-key (:project %) (:ws %)) loops)
                                  (keep session-ws sessions)))
        ledgers (concat listed-ledgers (map read-ledger (remove live ws-keys)))
        tier    (or (:tier span) :raw)]
    (cond-> {:window {:from from :to to :tier tier}
             :since since
             :passes (if span (pass-times span) [])
             :conversations convs
             :turns turns :loops loops :launches launches :sessions sessions
             :ledgers (into {} (keep (fn [[k [v _]]] (when v [k v]))) ledgers)
             :unreadable (vec (concat (remove nil? [e-store e-since e-proj e-turns e-places e-sess e-loops e-list])
                                      unreadable
                                      untimed
                                      unread
                                      (:unreadable sess-data)
                                      (keep (fn [[_ [_ e]]] e) ledgers)))}
      compare (assoc :compare compare))))
