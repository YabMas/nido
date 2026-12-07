(ns nido.coordinator.view.spend
  "Where nido's work spent tokens and wall clock: the one read model over Metrology's agent
   series and nido's records of turns, loops, sessions and ledgers, read by the dashboard's Spend
   page and by `bb nido:spend:show` alike.

   HIDES how a conversation is joined to its owner — a core turn's recorded conversation, a loop
   launch's record, a person's session by the directory it ran in, the operator by the directory
   its agent series names, a subagent through its parent —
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
   [nido.coordinator.record.accounting :as accounting]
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
  "The model a token count names when it stands for every model — an unavailable figure, or a
   partial one with nothing counted, which has no model to be broken down by."
  "*")

(defn- iso [ms] (str (java.time.Instant/ofEpochMilli ms)))

(defn- turn-ws
  "The workstream id a TurnFact's stream names, or nil for a trigger run's turn."
  [t]
  (let [s (:stream t)] (when (= :ws (:kind s)) (:ws s))))

(defn- turn-run
  "A trigger run's turn's stream — {:kind :run :run :trigger} — or nil for a workstream's."
  [t]
  (let [s (:stream t)] (when (= :run (:kind s)) s)))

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

(defn- tail-state
  "How a bucketed tier's span, which holds no pass after `held-to` that a finer tier holds before
   the window's end, covers [from, to): as `series-state` answers — :none wholly after it, :partial
   reaching past it, :whole otherwise or with no `held-to`."
  [held-to tier from to]
  (let [why (fn [] (str "the " (name tier) " tier holds no pass after " (iso held-to)
                        " that the store has read since; spend placed after it is in no figure"))]
    (cond
      (or (nil? held-to) (<= to held-to)) [:whole nil]
      (<= held-to from)                   [:none (why)]
      :else                               [:partial (why)])))

(defn- coverage
  "Series state `a` and `b` as one: :none when either is, saying why; else :partial saying every
   reason either has; else :whole."
  [[sa wa :as a] [sb wb :as b]]
  (cond
    (= :none sa)                         a
    (= :none sb)                         b
    (or (= :partial sa) (= :partial sb)) [:partial (str/join "; " (remove nil? [wa wb]))]
    :else                                [:whole nil]))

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

(defn- partial-for
  "Figure `f` made partial for `why` as well: an unavailable one stays as it is."
  [f why]
  (cond (and (map? f) (:unavailable f)) f
        (map? f)                        (update f :partial str "; " why)
        :else                           {:value f :partial why}))

(def ^:private relabelled
  "Why a figure holding spend of a pass that moved counted spend between labels is partial."
  "it holds spend of a pass at which counted spend moved between models or units, so its split by model and unit is approximate; the conversation family's total is exact")

(defn- unavailable-tokens [why]
  (into {} (map (fn [k] [[k any-model] {:unavailable why}])) token-kinds))

(defn- tokens-figures
  "Raw token counts `{[kind model] n}` as SpendTokens under `st` — or, when `blocked` names a
   source that could not be read, every kind unavailable saying so; and under a partial `st` with
   no count, every kind partial at none counted, so a span the series only partly covers never
   reads as having spent nothing."
  [st counts & [blocked]]
  (cond
    blocked             (unavailable-tokens blocked)
    (= :none (first st)) (unavailable-tokens (second st))
    (and (= :partial (first st)) (empty? counts))
    (into {} (map (fn [k] [[k any-model] (figure st 0)])) token-kinds)
    :else               (into {} (map (fn [[k n]] [k (figure st n)])) counts)))

(defn- add-counts [a b] (merge-with + a b))

;; ── spend events: each pass's increase of a conversation's counters ─────────

(defn- baseline
  "The counters a conversation's first point in the window is measured from: its last point
   before the window where the store holds one; else nothing — zero — when its first message is
   later than the store's first :agents pass `since`, so a conversation that began after the series
   did is placed whole at the pass that first read it, however that pass's point is stamped; else
   nothing as well when its family was read at an earlier pass (`family-read-at`, the earliest time
   any of the family's series was read), since a label first read then — a model newly named, a
   unit a late .meta.json renamed, a subagent claiming a message its parent counted — holds spend
   the family already counted or spent since, which `family-events` deals out against the family's
   totals; else its first point itself — its counters at the first pass that read it — for a
   conversation already under way before the first :agents pass, whose earlier spend is in no
   window."
  [{:keys [before first-message-at points family-read-at]} since]
  (let [p0 (first points)]
    (cond
      before                     before
      (nil? p0)                  nil
      (and since first-message-at (> first-message-at since)) {:tokens {} :busy-ms 0}
      (and family-read-at (< family-read-at (:at p0)))        {:tokens {} :busy-ms 0}
      :else                      p0)))

(defn- increase [a b] (max 0 (- (or b 0) (or a 0))))

(defn- changes-of
  "Conversation `c`'s changes, one per point in the window but a :reading-only one: each token counter's signed change
   since the point before it, the increase of its busy time, and :from, the time of the point it
   is measured from (nil for a baseline that is no point)."
  [c since]
  (let [base (baseline c since)
        ;; a reading-only point — a bucket's first reading, only ever a unit's first point — is
        ;; measured from where it is the baseline itself, and no spend is placed at it
        pts  (remove :reading-only (:points c))]
    (->> (map vector (cons base pts) pts)
         (keep (fn [[prev cur]]
                 (when prev
                   (let [ks (distinct (concat (keys (:tokens prev)) (keys (:tokens cur))))]
                     {:unit (:unit c) :at (:at cur) :from (:at prev)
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

(defn- own-rises
  "`g`, what a family spent of one kind, dealt out over `nets` — [key d], each of its counters'
   change: what its counters rose by beyond `g` moved into them from counters that fell or no
   longer read, and is taken from them before any is read as spent, the largest rise first, since
   a relabel carries a counter's whole standing while what a pass newly spends is a pass's worth.
   What remains of each rise is that counter's own new spend: {key n}, n positive, summing to the
   lesser of `g` and the rises."
  [g nets]
  (let [rises (sort-by (fn [[k d]] [(- d) (str k)]) (filter (comp pos? second) nets))
        taken (allocate (- (reduce + 0 (map second rises)) g) rises)]
    (into {} (keep (fn [[k d]] (let [n (- d (get taken k 0))] (when (pos? n) [k n])))) rises)))

(defn- family-events
  "One conversation family's changes at one pass — the conversation's and its subagents', and its
   totals' where it has them — as spend events. What the family spent is the rise of its totals,
   per kind over every unit and model, and of their busy time: a message whose unit, agent type
   or model changed between passes moves within the totals and adds nothing, wherever its old
   counter was left. That rise is dealt out over the units and models by what each counter rose
   by of its own, once what moved into it from a counter that fell is taken out (`own-rises`), so
   no event says more than its counter rose by and new spend keeps the model it was spent on. A
   family with no totals spends what its counters rose by, less what they fell by.

   That dealing out is a reading, not a record: where counted spend moved between labels at this
   pass — a counter fell, or the counters of a kind rose by more than the family spent of it, one
   no longer read having handed what it held to another — no counters-only rule can tell which
   label the new spend was on. Every event of such a pass is :moved, and the figures holding it
   say their split by model and unit is approximate; the family's total stays exact."
  [changes total-changes]
  (let [nets (reduce (fn [m ch]
                       (reduce (fn [m [k d]] (update m [(:unit ch) k] (fnil + 0) d))
                               (update m [(:unit ch) :busy] (fnil + 0) (:busy-ms ch))
                               (:tokens ch)))
                     (sorted-map-by (fn [a b] (compare (str a) (str b))))
                     changes)
        of (fn [pick] (filter (fn [[[_ k] _]] (pick k)) nets))
        total (fn [kind] (reduce + 0 (keep #(get-in % [:tokens [kind "*"]]) total-changes)))
        g-tok (fn [kind] (if (seq total-changes)
                           (total kind)
                           (reduce + 0 (keep (fn [[[_ k] d]] (when (and (vector? k) (= kind (first k))) d)) nets))))
        g-busy (if (seq total-changes)
                 (reduce + 0 (map :busy-ms total-changes))
                 (reduce + 0 (keep (fn [[[_ k] d]] (when (= :busy k) d)) nets)))
        shares (merge (into {} (mapcat (fn [kind] (own-rises (g-tok kind) (of #(and (vector? %) (= kind (first %)))))))
                            token-kinds)
                      (own-rises g-busy (of #{:busy})))
        rose (fn [xs] (reduce + 0 (keep (fn [[_ d]] (when (pos? d) d)) xs)))
        moved? (or (some (fn [[_ d]] (neg? d)) nets)
                   (some (fn [kind] (> (rose (of #(and (vector? %) (= kind (first %))))) (g-tok kind))) token-kinds)
                   (> (rose (of #{:busy})) g-busy))
        at (:at (first changes))
        from (some->> changes (keep :from) seq (apply min))]
    (for [unit (distinct (map :unit changes))
          :let [tk (into {} (keep (fn [[[u k] n]] (when (and (= u unit) (vector? k)) [k n]))) shares)
                busy (get shares [unit :busy] 0)]
          :when (or (seq tk) (pos? busy))]
      (cond-> {:unit unit :at at :from from :tokens tk :busy-ms busy}
        moved? (assoc :moved true)))))

(defn- spend-events
  "Every conversation's spend events — {:unit :at :from :tokens :busy-ms [:moved]} — one per point in the
   window that spent anything, its family's spend at that pass dealt out (`family-events`), :from
   when the point it rose from was read, where it was."
  [conversations since]
  (let [family (fn [c] [(:provider c) (or (:parent c) (:conversation c))])
        first-at (update-vals (group-by family conversations)
                              (fn [cs] (some->> cs (keep :first-message-at) seq (apply min))))
        ;; When each family was first read: the earliest point any of its series holds, before the
        ;; window or in it, its totals' included.
        read-at (update-vals (group-by family conversations)
                             (fn [cs] (some->> cs
                                               (mapcat (fn [c] (concat [(:before c) (first (:points c))
                                                                        (get-in c [:totals :before])
                                                                        (first (get-in c [:totals :points]))])))
                                               (keep :at) seq (apply min))))
        totals (for [c conversations :when (:totals c)
                     ch (changes-of {:before (get-in c [:totals :before]) :points (get-in c [:totals :points])
                                     :first-message-at (first-at (family c)) :unit (:unit c)
                                     :provider (:provider c) :conversation (:conversation c)}
                                    since)]
                 ch)
        totals-at (group-by (juxt :family :at) totals)]
    (->> (mapcat #(changes-of (assoc % :family-read-at (read-at (family %))) since) conversations)
         (group-by (juxt :family :at))
         (mapcat (fn [[k chs]] (family-events chs (get totals-at k))))
         (sort-by (juxt :unit :at))
         vec)))

;; ── owners ───────────────────────────────────────────────────────────────────

(defn- under?
  "Whether directory `cwd` is `d` or below it."
  [cwd d]
  (boolean (and d cwd (or (= cwd d) (str/starts-with? cwd (str d "/"))))))

(defn- ws-of-key [k] (let [[p w] (str/split (str k) #"/" 2)] [p w]))

(defn ^{:malli/schema [:=> [:cat :map :map] :SpendOwner]}
  owner-of
  "Whose conversation `conversation` (an AgentSeries) is, from `facts` — {:turns :launches :loops
   :sessions :clutches :parents} keyed by conversation id (loops by loop id; :clutches as the
   SpendInput carries them; :parents the owners already decided, by conversation id). In this
   order: the core turn that recorded it, as :conductor for a workstream's turn with no unit,
   :seat for one with a unit, and :run for a trigger run's turn; the loop launch that recorded it, as the role its record names; the session in whose
   home or worktree it ran, as :person; the clutch whose operator directory holds the directory
   its agent series names, as :operator; for a subagent, its parent's owner — as :specialist
   when the parent's is a workstream's, as it stands when it is a run's, the operator's or none. Every other conversation is :unattributed, saying why."
  [{:keys [kind conversation parent agent-type dir] :as _conversation}
   {:keys [turns launches loops sessions clutches parents unreadable]}]
  (let [ws-owner? (fn [o] (contains? o :ws))]
    (if (= :subagent kind)
      (let [po (get parents parent)]
        (cond
          (nil? po)     {:role :unattributed :why (str "its parent conversation " parent " was not read")}
          (ws-owner? po) {:role :specialist :project (:project po) :ws (:ws po)
                          :parent parent :agent-type agent-type}
          :else         po))
      (if-let [t (get turns conversation)]
        (if-let [r (turn-run t)]
          {:role :run :project (:project t) :run (:run r) :trigger (:trigger r) :turn (:turn t)}
          {:role (if (:unit t) :seat :conductor) :project (:project t) :ws (turn-ws t) :turn (:turn t)})
        (if-let [l (get launches conversation)]
          (let [lp (get loops (:loop l))]
            (if lp
              {:role (:role l) :project (:project lp) :ws (:ws lp) :loop (:loop l) :launch (:launch l)}
              {:role :unattributed :why (str "its launch's loop " (:loop l) " was not read")}))
          (let [s  (get sessions conversation)
                o  (:owner s)
                op (when dir (some (fn [{:keys [name operator-dir]}] (when (under? dir operator-dir) name))
                                   clutches))]
            (cond
              (= :session (:kind o)) {:role :person :project (:project o) :ws (:ws o) :session (:session o)}
              op                     {:role :operator :clutch op}
              s                      {:role :unattributed
                                      :why (str "it ran in " (:cwd s) ", no workstream's session or operator directory")}
              :else                  {:role :unattributed
                                      :why (if (seq unreadable)
                                             (str "no record names it; unreadable: " (str/join ", " (map :source unreadable)))
                                             "no core turn, loop launch, session or operator directory records it")})))))))

(defn- owners
  "Every conversation's owner by unit, subagents after the conversations they belong to."
  [{:keys [conversations turns launches loops sessions clutches unreadable]}]
  (let [by-conv (fn [xs] (into {} (keep (fn [x] (when-let [c (:conversation x)] [c x]))) xs))
        facts {:turns (by-conv turns) :launches (by-conv launches)
               :loops (into {} (map (juxt :loop identity)) loops)
               :sessions (by-conv sessions) :clutches clutches :unreadable unreadable}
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
   (for [t turns :when (and (turn-ws t) (= k (str (:project t) "/" (turn-ws t))))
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

(defn- labelled-slots
  "Span [from, to) cut at grain `g`'s boundaries, each slot [s e label] labelled :working where any
   of `busy-at` falls, else :waiting where a span of `waits` meets it, else :neither: a
   workstream's one split, which its row, its days and the ranges read (`split-of-labelled`)."
  [from to g busy-at waits]
  (mapv (fn [[s e :as slot]]
          [s e (cond
                 (some #(in? slot %) busy-at) :working
                 (some #(meets? slot %) waits) :waiting
                 :else :neither)])
        (slots from to g)))

(defn- union
  "Intervals [[s e] …] merged where they overlap or touch, in order."
  [ivs]
  (reduce (fn [acc [s e]]
            (let [[ps pe] (peek acc)]
              (if (and pe (<= s pe)) (conj (pop acc) [ps (max pe e)]) (conj acc [s e]))))
          [] (sort ivs)))

(defn- clip
  "Intervals `ivs` cut to [a, b), the empty ones dropped."
  [ivs a b]
  (keep (fn [[s e]] (let [s (max s a) e (min e b)] (when (< s e) [s e]))) ivs))

(defn- measure [ivs] (reduce + 0 (map (fn [[s e]] (- e s)) (union ivs))))

(defn- split-of-labelled
  "Span [from, to) split by `labelled` — slots [s e label] of any number of workstreams' splits —
   into working where any of them is working, else waiting where any is waiting, else neither:
   outside every workstream's slots too. The three sum to the span."
  [from to labelled]
  (let [of  (fn [ls] (clip (keep (fn [[s e l]] (when (ls l) [s e])) labelled) from to))
        w   (measure (of #{:working}))
        ww  (measure (of #{:working :waiting}))
        span (max 0 (- to from))]
    {:span span :working w :waiting (- ww w) :neither (- span ww)}))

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
  "The core's and the loops' records, whose loss leaves a turn's or a launch's owner unknown. A
   ledger is not among them, nor a person's session's log (:sessions): one that could not be read
   costs only the figures that read it."
  #{"projects" "turns" "loops" "launches"})

(defn- source-kinds
  "Which of the sources a figure reads an :unreadable entry is of: :store, :clutches, :records,
   :sessions, a workstream's ledger [:ledger <project/ws>], a workstream's turn runs [:runs
   <project/ws>] — a run file that does not read, or runs whose times are missing — and, for a run
   file that does not read, its turn's [:run-file <project/ws/turn>]; or :other."
  [{:keys [source why]}]
  (let [[head tail] (str/split source #": |:| " 2)]
    (cond
      (= "store" head)        #{:store}
      (= "clutches" head)     #{:clutches}
      (record-sources head)   #{:records}
      (= "sessions" head)     #{:sessions}
      (= "ledgers" head)      #{[:ledger tail]}
      (= "runs" head)         (cond-> #{[:runs (some->> (str/split (str tail) #"/") (take 2) (str/join "/"))]}
                                (not (re-find #"^\d+ of its runs record no launch time" (str why)))
                                (conj [:run-file tail]))
      :else                   #{:other})))

(defn- blocked-by
  "Why a figure that reads `sources` — any of :store, :clutches, :records, :sessions, a workstream's [:ledger k] or
   [:runs k], a turn's [:run-file k], and [:ledger :any] or [:runs :any] for every workstream's —
   cannot be told: each of them listed in `unreadable`, or nil when every one was read. The one
   place a figure's availability is derived from what it reads."
  [unreadable sources]
  (let [reads? (fn [k] (or (contains? sources k)
                           (and (vector? k) (contains? sources [(first k) :any]))))
        bad    (filter #(some reads? (source-kinds %)) unreadable)]
    (when (seq bad)
      (str "could not read " (str/join "; " (map #(str (:source %) " (" (:why %) ")") bad))))))

(defn- end-of-ws
  "When workstream ledger `marks` first landed or closed — its first :merged or :closed, so a
   workstream reopened after is measured to that first end — or nil while it never has. A
   :landing entry is a step of a landing (submitted, refused, queued, ejected), not one that
   landed: a :merged records that."
  [marks]
  (some->> marks (filter #(#{:merged :closed} (:kind %))) seq (map :at) (apply min)))

(defn- waste-items
  "The repeated or wasted spend nido's records name, whatever workstream it is of: every launch of
   a round after its loop's first, of a loop that timed out, every relaunch and stand-in, every
   failed or cancelled turn of a workstream — each listed once, under the first reason that holds, with the
   workstream key it is of, its loop for a launch, the conversation whose tokens it spent, and
   :reads, the sources its wall clock is read from (`blocked-by`). Its wall clock is cut to the
   window, as its tokens are: a launch's or a run's part inside [from, to) alone."
  [{:keys [launches loops turns unreadable window]}]
  (let [{:keys [from to]} window
        inside   (fn [s e] (max 0 (- (min e to) (max s from))))
        untimed  (into {} (keep (fn [{:keys [source why]}]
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
         :reads #{:records}
         :wall-ms (if (:ended-at l)
                    (inside (:started-at l) (:ended-at l))
                    {:unavailable "the launch has not ended"})})
      (for [t turns :when (and (turn-ws t) (#{:failed :cancelled} (:status t)))]
        {:why (if (= :failed (:status t)) :failed-turn :cancelled-turn)
         :ref (:turn t) :key (str (:project t) "/" (turn-ws t)) :conversation (:conversation t)
         :reads #{:records [:run-file (str (:project t) "/" (turn-ws t) "/" (:turn t))]}
         :wall-ms (let [rs    (:runs t)
                        lost  (get untimed (str (:project t) "/" (turn-ws t) "/" (:turn t)) 0)
                        all   (+ (count rs) lost)
                        ended (filter :last-write-at rs)
                        n     (reduce + 0 (map #(inside (:launched-at %) (:last-write-at %)) ended))]
                    (cond
                      (zero? all)                {:unavailable "the turn records no run"}
                      (empty? ended)             {:unavailable "none of its runs records both a launch and a last write"}
                      (< (count ended) all)      {:value n :partial (str (- all (count ended)) " of its "
                                                                         all " runs record no launch or last write")}
                      :else                      n))})))))

(defn- share-out
  "`n` dealt into `k` whole shares, in order, summing to `n`: the remainder one each to the first."
  [n k]
  (let [q (quot n k) r (rem n k)] (mapv #(+ q (if (< % r) 1 0)) (range k))))

(defn- side
  "One side of a comparison: `subject` with its tokens, wall clock and waste tokens."
  [subject tokens wall waste-tokens]
  {:subject subject :tokens tokens :wall-clock wall :waste-tokens waste-tokens})

(defn- pct
  "The `q`th quantile (nearest rank) of `xs`, or 0 for none."
  [q xs]
  (let [v (vec (sort xs))]
    (if (empty? v) 0 (nth v (dec (max 1 (long (Math/ceil (* q (count v))))))))))

(defn- flow-snapshot
  "The flow of the Jobs that ended in [from, to), dated by `to`: per JobType how many ended, at
   what rate a day, how many did not succeed, and its queue wait and running time at the median
   and the 95th percentile — the figures a look-back compares against."
  [facts from to]
  (let [days (max (/ (- to from) 86400000.0) (/ 1 1440.0))]
    {:from from :to to
     :types (vec (for [[t fs] (sort-by (comp str key) (group-by #(get-in % [:row :type]) facts))
                       :let [rs (map :row fs)]]
                   {:type t :ended (count rs)
                    :per-day (/ (Math/round (* 100.0 (/ (count rs) days))) 100.0)
                    :not-succeeded (count (remove #(= :succeeded (:outcome %)) rs))
                    :queue-p50 (pct 0.5 (map :queue-ms rs)) :queue-p95 (pct 0.95 (map :queue-ms rs))
                    :running-p50 (pct 0.5 (map :running-ms rs)) :running-p95 (pct 0.95 (map :running-ms rs))}))}))

(defn- job-figures
  "What the AccountingRows read for the window sum to, per workstream, Recipe stage, JobType and
   nearest owner, with the window's flow snapshot [accounting-is-the-read]."
  [facts from to]
  (let [by (fn [f] (into (sorted-map) (map (fn [[k fs]] [k (accounting/figures fs)]))
                         (dissoc (group-by f facts) nil)))]
    {:by-workstream (by accounting/workstream-of)
     :by-stage      (by #(or (get-in % [:row :stage]) :unstaged))
     :by-type       (by #(get-in % [:row :type]))
     :by-owner      (by accounting/owner-of)
     :flow          (flow-snapshot facts from to)}))

(defn ^{:malli/schema [:=> [:cat :SpendInput] :SpendModel]}
  model
  "The SpendModel of `input`, a SpendInput as `gather` answers it: tokens by kind and model per
   conversation, turn, role, stage and workstream, with the clutch-wide operator total and the
   unattributed total; each workstream's wall clock split into agent working, waiting on a person
   and neither; its repeated or wasted spend; daily totals per project; a comparison when one was
   asked for; when the agent series began; and what could not be read. Reads no source."
  [{:keys [window since conversations turns loops launches sessions ledgers compare unreadable]
    :as input}]
  (let [{:keys [from to tier held-to]} window
        ;; How the store's series cover a span: from the first :agents pass, and on a bucketed
        ;; tier only up to the passes it has aggregated.
        cover     (fn [a b] (coverage (series-state since a b) (tail-state held-to tier a b)))
        st        (cover from to)
        g         (grain tier)
        ;; Every figure's availability is derived here from the sources it reads, and its
        ;; coverage from the series state of its span.
        blocked   (fn [sources] (blocked-by unreadable sources))
        fig       (fn [st sources x] (if-let [b (blocked sources)] {:unavailable b} (figure st x)))
        toks      (fn [st sources counts] (tokens-figures st counts (blocked sources)))
        ;; Whose a conversation is: the store's series, and the turns, loops and sessions that
        ;; name it.
        owned     #{:store :records :sessions}
        owner     (owners input)
        ws-key    (fn [o] (when (:ws o) (str (:project o) "/" (:ws o))))
        loops-by  (into {} (map (juxt :loop identity)) loops)
        ;; The loop whose launch an owner's spend was spent in: a loop launch's own, or for a
        ;; specialist the loop of the parent's launch it was spent within — so its spend keeps
        ;; that loop's stage, as the launch's own does.
        loop-of   (fn [o] (or (:loop o) (:loop (:within o))))
        ;; A conversation several launches or turns ran in — a fixer resumed round after round, a
        ;; conductor turn after turn — has each spend event placed with the record of it that
        ;; started latest before the event: its own share, never the conversation's whole spend.
        conv-of   (into {} (keep (fn [c] (when (= :conversation (:kind c)) [(:unit c) (:conversation c)])))
                        conversations)
        ;; A specialist subagent's parent conversation, by the subagent's unit: its spend is placed
        ;; within the parent's launch or turn that ran when it was spent, so that launch's or turn's
        ;; repeated or wasted spend holds what the subagents it started spent too.
        parent-of (into {} (keep (fn [c] (when (and (= :subagent (:kind c))
                                                    (= :specialist (:role (owner (:unit c)))))
                                           [(:unit c) (:parent c)])))
                        conversations)
        unit-of   (into {} (keep (fn [c] (when (= :conversation (:kind c)) [(:conversation c) (:unit c)])))
                        conversations)
        subs-of   (reduce-kv (fn [m u p] (update m p (fnil conj []) u)) {} parent-of)
        starts    (fn [xs start-of] (->> xs
                                         (keep (fn [x] (when-let [s (and (:conversation x) (start-of x))] [s x])))
                                         (group-by (comp :conversation second))
                                         (into {} (map (fn [[c ss]] [c (sort-by first ss)])))))
        launch-starts (starts launches :started-at)
        turn-starts   (starts turns #(some->> (:runs %) seq (map :launched-at) (apply min)))
        record-at (fn [ss at] (second (last (filter #(< (first %) at) ss))))
        ;; The records that ran in (a, b): the one started latest at or before a, unless it had
        ;; ended by then, and every one started inside it.
        sharing   (fn [ss end-of a b]
                    (let [held (last (filter #(<= (first %) a) ss))
                          held (when (and held (let [e (end-of (second held))] (or (nil? e) (> e a)))) held)]
                      (mapv second (concat (when held [held]) (filter #(< a (first %) b) ss)))))
        turn-end  (fn [t] (let [rs (:runs t)]
                            (when (and (seq rs) (every? :last-write-at rs)) (apply max (map :last-write-at rs)))))
        as-launch (fn [o l] (if-let [lp (some-> l :loop loops-by)]
                              (assoc o :role (:role l) :project (:project lp) :ws (:ws lp)
                                     :loop (:loop l) :launch (:launch l))
                              o))
        as-turn   (fn [o t] (if-let [r (turn-run t)]
                              {:role :run :project (:project t) :run (:run r) :trigger (:trigger r) :turn (:turn t)}
                              (assoc o :role (if (:unit t) :seat :conductor) :project (:project t)
                                     :ws (turn-ws t) :turn (:turn t))))
        ;; Each spend event placed with its owner: with the launch or turn of its conversation
        ;; that started latest before it — or, on the hourly tier, where the bucket's spend is
        ;; placed at its last pass and several of them ran since the pass before, dealt out to
        ;; each of them in an even share, each share marked :split so a figure holding some but
        ;; not all of them says it is approximate to the hour.
        place     (fn [e]
                    (let [o  (owner (:unit e))
                          pc (parent-of (:unit e))
                          po (when pc (owner (unit-of pc)))
                          r  (or po o)
                          c  (or pc (conv-of (:unit e)))
                          [ss end-of as] (cond (:launch r) [(launch-starts c) :ended-at as-launch]
                                               (:turn r)   [(turn-starts c) turn-end as-turn])
                          ;; A subagent stays the specialist it is, and only notes the parent's
                          ;; launch or turn it was spent within.
                          as (if po
                               (fn [o x] (assoc o :within (select-keys (as po x) [:project :ws :loop :launch :turn])))
                               as)
                          xs (when (and ss (= :1h tier))
                               (sharing ss end-of (or (:from e) (* g (quot (:at e) g))) (:at e)))]
                      (if (> (count xs) 1)
                        (let [k  (count xs)
                              tk (update-vals (:tokens e) #(share-out % k))]
                          (map-indexed (fn [i x] (assoc e :owner (as o x) :tokens (update-vals tk #(nth % i))
                                                        :split [[(:unit e) (:at e)] k]))
                                       xs))
                        [(assoc e :owner (if-let [x (and ss (record-at ss (:at e)))] (as o x) o))])))
        evs       (spend-events conversations since)
        pevs      (vec (mapcat place evs))
        by-unit   (group-by :unit evs)
        pby-unit  (group-by :unit pevs)
        stage-of  (fn [e]
                    (let [o (:owner e) k (ws-key o)]
                      (cond
                        (nil? k)  :unattributed
                        (loop-of o) (loop-stage (:kind (loops-by (loop-of o))) :review)
                        :else     (stage-at (get ledgers k) (:at e)))))
        ;; On the hourly tier an event's spend is placed at its bucket's last pass: a stage change
        ;; since the pass before leaves which stage it was spent in approximate to the hour.
        stage-moved? (fn [e]
                       (let [o (:owner e) m (get ledgers (ws-key o))]
                         (and (= :1h tier) m (not (loop-of o))
                              (not= (stage-at m (or (:from e) (* g (quot (:at e) g)))) (stage-at m (:at e))))))
        approx    (fn [xs stages?]
                    (let [held (frequencies (keep :split xs))]
                      (some->> [(cond
                                  (some (fn [[[_ k] n]] (< n k)) held)
                                  "it holds a share of an hour's spend dealt evenly between the launches or turns that ran in it; approximate to the hour"
                                  (and stages? (some stage-moved? xs))
                                  "it holds an hour's spend in which the workstream's stage changed; approximate to the hour")
                                (when (some :moved xs) relabelled)]
                               (remove nil?) seq (str/join "; "))))
        ;; A figure over placed events: its tokens as the store holds them, read through the
        ;; sources it names, and partial where it splits one bucket's spend.
        ptoks     (fn [st sources xs & [stages?]]
                    (let [t   (toks st sources (sum-tokens xs))
                          why (approx xs stages?)]
                      (if why (update-vals t #(partial-for % why)) t)))
        wastes    (waste-items input)
        ;; A waste item's spend is the events placed with that launch or turn alone, and those of
        ;; the subagents its conversation started that were spent within it.
        waste-evs (fn [w] (let [of-w? (fn [o] (and o (if (:loop w)
                                                       (and (= (:loop w) (:loop o)) (= (:ref w) (:launch o)))
                                                       (and (= (:ref w) (:turn o)) (= (:key w) (ws-key o))))))]
                            (concat (filter #(of-w? (:owner %)) (get pby-unit (unit-of (:conversation w))))
                                    (filter #(of-w? (:within (:owner %)))
                                            (mapcat pby-unit (subs-of (:conversation w)))))))
        ;; A waste item's tokens are told by whose its conversation is, and a turn's by its
        ;; workstream's runs' times too, which place a conversation's spend among its turns.
        waste-reads (fn [w] (cond-> owned (not (:loop w)) (conj [:runs (:key w)])))
        waste-row (fn [w] (-> (select-keys w [:why :ref])
                              (assoc :wall-ms (fig st (:reads w) (:wall-ms w)))
                              (assoc :tokens (ptoks st (waste-reads w) (waste-evs w)))))
        ;; A conversation's own row reads the store alone, and says a relabel left its share of
        ;; its family's spend approximate as every other figure holding that spend does.
        conv-rows (vec (for [c conversations
                             :let [es (by-unit (:unit c))
                                   moved (when (some :moved es) relabelled)]]
                         {:unit (:unit c) :owner (owner (:unit c))
                          :started-at (:first-message-at c)
                          :busy-ms (cond-> (fig st #{:store} (reduce + 0 (map :busy-ms es)))
                                     moved (partial-for moved))
                          :tokens (ptoks st #{:store} es)}))
        ws-keys   (->> (concat (keep #(ws-key (owner (:unit %))) conversations) (keys ledgers))
                       distinct sort)
        ws-evs    (memoize (fn [k] (filterv #(= k (ws-key (:owner %))) pevs)))
        busy-at   (fn [es] (keep #(when (pos? (:busy-ms %)) (:at %)) es))
        ;; A workstream's lifetime in the window: from its first ledger entry to its first landing
        ;; or closing, or the window's end.
        life      (fn [k] (let [marks (get ledgers k)
                                start (some->> marks seq (map :at) (apply min))]
                            (when start [(max from start) (min to (or (end-of-ws marks) to))])))
        ;; A workstream's one split, slot by slot inside its lifetime: what its row sums, and what
        ;; a day's or a range's working, waiting and neither are read from.
        ws-labels (memoize (fn [k] (when-let [[s0 s1] (life k)]
                                     (when (< s0 s1)
                                       (labelled-slots s0 s1 g (busy-at (ws-evs k))
                                                       (waiting-spans k (get ledgers k) (:turns input) sessions))))))
        ws-working (fn [k] (keep (fn [[s e l]] (when (= :working l) [s e])) (ws-labels k)))
        ws-row    (fn [k]
                    (let [[p w] (ws-of-key k)
                          es    (ws-evs k)
                          marks (get ledgers k)
                          [s0 s1] (or (life k) [nil to])
                          split (if (and s0 (< s0 s1))
                                  (split-of-labelled s0 s1 (ws-labels k))
                                  {:span 0 :working 0 :waiting 0 :neither 0})
                          grp   (fn [f stages? & [srcs]]
                                  (into {} (keep (fn [[x xs]] (when x [x (ptoks st (or srcs owned) xs stages?)])))
                                        (group-by f es)))]
                      {:project p :ws w
                       :tokens (ptoks st owned es)
                       :by-stage (if marks
                                   (grp stage-of true)
                                   (let [{looped true other false} (group-by #(some? (loop-of (:owner %))) es)]
                                     (cond-> (into {} (map (fn [[s xs]] [s (ptoks st owned xs)])) (group-by stage-of looped))
                                       (seq other) (assoc :unattributed
                                                          (unavailable-tokens "its ledger could not be read, so the stage of its spend outside review loops is unknown")))))
                       :by-role (into {} (filter (fn [[r]] (work-roles r))) (grp #(:role (:owner %)) false))
                       ;; Which turn of a conversation spent what is told by its runs' launch
                       ;; and last-write times, so a turn's figure reads the workstream's runs.
                       :by-turn (grp #(:turn (:owner %)) false (conj owned [:runs k]))
                       :by-conversation (grp :unit false)
                       :wall-clock (wall-clock-figures (if s0 (cover s0 (max s1 (inc s0))) st) split
                                                       (or (blocked (conj owned [:ledger k] [:runs k]))
                                                           (when-not (seq marks) "its ledger was not read")))
                       :waste (mapv waste-row (filter #(= k (:key %)) wastes))}))
        ws-rows   (mapv ws-row ws-keys)
        of-role   (fn [pred] (filter #(pred (:owner %)) pevs))
        ;; A project's day holds its workstreams' spend and its trigger runs'.
        days      (vec (for [[[p d] es] (sort-by key (group-by (fn [e] [(:project (:owner e)) (day-of (:at e))])
                                                              (of-role #(or (:ws %) (= :run (:role %))))))
                             :let [d0 (.toEpochMilli (.toInstant (.atStartOfDay (java.time.LocalDate/parse d) java.time.ZoneOffset/UTC)))
                                   a  (max from d0)
                                   b  (min to (+ d0 86400000))
                                   dst (cover a b)
                                   ;; Its working time: the union of its workstreams' working, each
                                   ;; clipped to its lifetime as its own row's is, within the day.
                                   kp (distinct (keep #(ws-key (:owner %)) es))
                                   unread (seq (remove #(seq (get ledgers %)) kp))]]
                         {:project p :day d
                          :tokens (ptoks dst owned es)
                          :working-ms (let [srcs (into owned (map (fn [k] [:ledger k])) kp)]
                                        (if-let [b* (blocked srcs)]
                                          {:unavailable b*}
                                          (if unread
                                            {:unavailable (str "the ledger of " (str/join ", " unread) " was not read")}
                                            (figure dst (measure (clip (mapcat ws-working kp) a b))))))}))
        waste-tokens (fn [ws] (ptoks st (into owned (mapcat waste-reads ws)) (distinct (mapcat waste-evs ws))))
        ;; A side names a workstream as project/ws, or by its id alone — the first project's that
        ;; holds it, so one id two projects share is told apart by project/ws or gather's :project.
        ws-side   (fn [id]
                    (let [k? #(if (str/includes? id "/") (= id %) (= id (second (ws-of-key %))))
                          r (some #(when (k? (str (:project %) "/" (:ws %))) %) ws-rows)
                          k (some #(when (k? %) %) ws-keys)]
                      (side {:ws id}
                            (or (:tokens r) (ptoks st owned []))
                            (or (:wall-clock r)
                                (wall-clock-figures st {:span 0 :working 0 :waiting 0 :neither 0}
                                                    "its ledger was not read"))
                            (waste-tokens (filter #(= k (:key %)) wastes)))))
        range-side (fn [{a :from b :to :as sp}]
                     (let [rst   (cover a b)
                           in?   #(and (<= a (:at %)) (< (:at %) b))
                           ;; Every moment from the workstreams' own splits, each inside its
                           ;; lifetime, as a day's working is.
                           split (split-of-labelled a b (mapcat ws-labels (keys ledgers)))
                           wasted (set (mapcat waste-evs wastes))]
                       (side sp
                             (ptoks rst #{:store} (filter in? evs))
                             (wall-clock-figures rst split (blocked (conj owned [:ledger :any] [:runs :any])))
                             (ptoks rst (into owned (mapcat waste-reads wastes)) (filter #(and (in? %) (wasted %)) pevs)))))]
    (cond-> {:window window
             :since since
             :conversations conv-rows
             :workstreams ws-rows
             ;; The operator's conversations are told by the directory their agent series name and
             ;; the machine's clutches: no other record's loss touches this total.
             ;; A trigger's run: its project's and no workstream's, a row of its own.
             :runs (vec (for [[[p r tr] xs] (sort-by key (group-by (fn [e] (let [o (:owner e)] [(:project o) (:run o) (:trigger o)]))
                                                                  (of-role #(= :run (:role %)))))]
                          {:project p :run r :trigger tr :tokens (ptoks st owned xs)}))
             :operator {:tokens (ptoks st #{:store :clutches} (of-role #(= :operator (:role %))))}
             :unattributed {:tokens (ptoks st (conj owned :clutches) (of-role #(= :unattributed (:role %))))}
             :days days
             :unreadable (vec unreadable)}
      (contains? input :rows)  (assoc :jobs (job-figures (:rows input) from to))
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
   first — a counter a pass did not carry kept at its last value. A point is placed at its pass's
   own time: a bucket's :t, the time it floors to, is a key `at-of` turns into its last pass's
   time, and a time already read as a pass's own (a bucket's :first-t) is never turned again."
  [bf sr key-of busy at-of]
  (let [counter-m? (fn [m label] (or (key-of m label) (= busy m)))
        state  (fn [acc [[_ metric label] p]]
                 (if-let [k (key-of metric label)]
                   (assoc-in acc [:tokens k] (value-of p))
                   (if (= busy metric) (assoc acc :busy-ms (value-of p)) acc)))
        bf     (filter (fn [[[_ m l]]] (counter-m? m l)) bf)
        before* (when (seq bf)
                  (-> (reduce state {:tokens {} :busy-ms 0} bf)
                      (assoc :at (at-of (apply max (map (comp :t val) bf))))
                      (update :busy-ms long)))
        at-t   (->> (for [[[_ m l :as k] ps] sr :when (counter-m? m l), p ps] [(:t p) [k p]])
                    (group-by first) (sort-by key))
        pt     (fn [at acc] {:at at :tokens (update-vals (:tokens acc) long) :busy-ms (long (:busy-ms acc 0))})
        start  (or (some-> before* (dissoc :at)) {:tokens {} :busy-ms 0})
        ;; A bucket's :last is its counters at its last pass. The unit's first pass in its
        ;; first bucket is the earliest :first-t of its counters there; the counters read
        ;; at that pass, each at its :first, are kept as a :reading-only point, and a
        ;; counter first read at a later pass is not in it — so the spend between that
        ;; pass and the bucket's last is never taken for spend before the series, and is
        ;; placed, with the rest of the bucket's, at its last pass: no spend is placed at
        ;; a reading-only point (`changes-of`).
        [t0 kps0] (first at-t)
        firsts  (filter (fn [[_ [_ p]]] (:first-t p)) kps0)
        pass0   (some->> firsts (map (fn [[_ [_ p]]] (:first-t p))) seq (apply min))
        initial (when pass0
                  (assoc (pt pass0 (reduce state start (keep (fn [[_ [k p]]] (when (= pass0 (:first-t p)) [k {:v (:first p)}]))
                                                   firsts)))
                         :reading-only true))]
    {:before (some-> before* (update :tokens update-vals long))
     :points (into (if initial [initial] [])
                   (map (fn [[t acc]] (pt (at-of t) acc)))
                   (rest (reductions (fn [[_ cur] [t kps]] [t (reduce state cur (map second kps))])
                                     [nil start] at-t)))}))

(defn- pass-at
  "The time of the pass an `agent-pass` point marks — the value the pass wrote, its own time, never
   the point's :t, which a bucket floors: a raw point's value, or of a bucket's passes the first
   (`:min`) or the last (`:max`) as `end` says."
  [p end]
  (long (if (contains? p :v) (:v p) (get p end))))

(defn- cut-to
  "Counters `cs` ({:before :points}, each point at its pass's own time) cut to [from, to): a point
   placed before `from` is the last before the window — the latest such, over the store's own
   :before — and one placed at or after `to` is no point of it. A bucket is selected by the hour or
   minute it floors to; its readings are placed by when they were read, so a window that begins or
   ends inside a bucket takes exactly the readings whose passes fall in it. A :reading-only point
   is never the last before the window: one read before its end stays among the points, where no
   spend is placed at it and its next point's spend, placed in the window, is measured from it
   only as the baseline (`changes-of`)."
  [{:keys [before points]} from to]
  {:before (or (last (filter #(and (< (:at %) from) (not (:reading-only %))) points)) before)
   :points (filterv #(and (or (:reading-only %) (<= from (:at %))) (< (:at %) to)) points)})

(defn- align-to-totals
  "AgentSeries `rows`, each still holding its unit's uncut counters under ::own and, for a
   conversation, its uncut totals under :totals, with each unit's points kept only at the passes
   its family's totals hold a point at — where the family has totals — and both then cut to
   [`from`, `to`) (`cut-to`): the unit's as :before and :points, the totals' as :totals."
  [from to rows]
  (let [family (fn [r] [(:provider r) (or (:parent r) (:conversation r))])
        grid   (into {} (keep (fn [r] (when-let [t (:totals r)]
                                        [(family r) (set (keep :at (cons (:before t) (:points t))))])))
                     rows)]
    (vec (for [r rows
               :let [g   (grid (family r))
                     own (cond-> (::own r) g (update :points (partial filterv #(g (:at %)))))
                     cut (cut-to own from to)]]
           (cond-> (-> r (dissoc ::own) (assoc :before (:before cut) :points (:points cut)))
             (:totals r) (update :totals cut-to from to))))))

(defn- agent-series
  "Every agent conversation `span` (a `store/read-span` answer) holds a point of, as AgentSeries:
   its unit read back by `sample/agent-unit`, its last counters before the window, and its
   cumulative counters at each pass in the window — a counter a pass did not carry kept at its
   last value, so a model that pass left out is never read as reset — and, for a conversation, its
   totals over all of its units and models alike, under :totals with every model as \"*\". Every
   reading is placed at its pass's own time and cut to [`from`, `to`) by it (`cut-to`).

   A family's spend at a pass is the rise of its totals there, so each of its units is read only
   at the passes its totals hold a point at: a bucket keeps a counter's first reading only for the
   pass its unit was first read at, and a unit first read after its family — renamed by a late
   .meta.json, newly holding a message — would otherwise have a point at a pass where the totals
   have none, its whole standing read as that pass's spend. Its next point is at its bucket's last
   pass, where the totals have one."
  [{:keys [series before]} from to]
  (let [;; A bucket's :t is the hour or minute it floors to; the pass marker's bucket of the same :t
        ;; holds its last pass's own time, which is where its spend is placed.
        pk      ["agent-pass" :agent/pass nil]
        last-at (into {} (map (fn [p] [(:t p) (pass-at p :max)]))
                      (concat (get series pk) (some-> (get before pk) vector)))
        at-of   (fn [t] (get last-at t t))
        by-unit (group-by (fn [[[u]]] u) (concat series (map (fn [[k p]] [k [p]]) before)))
        units   (keep (fn [u] (when-let [id (sample/agent-unit u)] [u id])) (keys by-unit))]
    (align-to-totals
     from to
     (for [[u id] (sort-by first units)
           :let [mine   (fn [m] (filter (fn [[[uu]]] (= u uu)) m))
                 bf     (mine before)
                 sr     (mine series)
                 own    (counters bf sr (fn [m label] (when-let [k (token-metric m)] [k (str label)])) :agent/busy-ms at-of)
                 totals (counters bf sr (fn [m _] (when-let [k (total-metric m)] [k "*"])) :agent/conversation-busy-ms at-of)
                 first-msg (some->> (concat (mine series) (map (fn [[k p]] [k [p]]) bf))
                                    (filter (fn [[[_ m]]] (= :agent/first-message-ms m)))
                                    (mapcat (fn [[_ ps]] (map value-of (if (map? ps) [ps] ps))))
                                    seq (apply min) long)
                 ;; The directory its log records it ran in: the label of its first-message point.
                 dir (some (fn [[[_ m l]]] (when (and (= :agent/first-message-ms m) (string? l)) l))
                           (sort-by (fn [[[_ _ l]]] (str l)) (concat sr bf)))]]
       (merge {:unit u :provider (:provider id)
               :first-message-at first-msg
               ::own own}
              (if (:parent id)
                {:kind :subagent :conversation (:conversation id) :parent (:parent id)
                 :agent-type (:agent-type id) :agent-id (:agent-id id)}
                (cond-> {:kind :conversation :conversation (:conversation id) :dir dir}
                  (or (:before totals) (seq (:points totals))) (assoc :totals totals))))))))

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
  "The :agents passes `span` holds in [from, to), and the last before it, each at its own time —
   of a bucket, its first pass's and its last's, the two it keeps — and selected by that time, not
   by the hour or minute its bucket floors to."
  [{:keys [series before]} from to]
  (let [k   ["agent-pass" :agent/pass nil]
        all (sort (distinct (concat (mapcat #(vector (pass-at % :min) (pass-at % :max)) (get series k))
                                    (some-> (get before k) (pass-at :max) vector))))]
    (vec (concat (some-> (last (filter #(< % from) all)) vector)
                 (filter #(and (<= from %) (< % to)) all)))))

(defn- parsed!
  "`span` (a `store/read-span` answer) as it is, or a throw naming the first row it hands on whole
   that does not parse — a time that is not an integer, or a value that is not a number: the store
   passes such a row on for its reader to list, and a reader of spend reads its series whole or
   says it could not, never a part of them as if it were all."
  [root span]
  (let [whole? (fn [x] (and (int? (:t x))
                            (if (contains? x :count)
                              (every? #(number? (get x %)) [:min :max :sum :count :last])
                              (number? (:v x)))))]
    (doseq [[k xs] (:series span)
            x xs
            :when (not (whole? x))]
      (throw (ex-info (str "store " root " holds a row that does not parse: " (pr-str k) " " (pr-str x))
                      {:root root :series k :row x})))
    span))

(defn- read-agent-span
  "The agent series over [from, to) at `root`, read from the tier `store/read-span` takes for the
   window; from a bucketed tier, every bucket that overlaps it — the one holding `from` and the one
   holding `to` included — so `cut-to` can place each reading by its pass's own time. Throws on a
   row that does not parse (`parsed!`)."
  [root from to]
  (let [s (store/read-span root from to {:unit-prefix "agent"})
        g (grain (:tier s))]
    (parsed! root
             (if (= :raw (:tier s))
               s
               (store/read-span root (* g (quot from g)) (* g (quot (+ to g -1) g)) {:tier (:tier s) :unit-prefix "agent"})))))

(defn- held-to
  "Where `span`, read from a bucketed tier, stops holding the passes the store has read: the end of
   its newest pass bucket, when a finer tier holds a pass between that end and `to` — one the tier
   has not aggregated yet — else nil. A stretch no pass ran in is held whole: nothing was read in
   it to be missing."
  [root span from to]
  (when-not (= :raw (:tier span))
    (let [k   ["agent-pass" :agent/pass nil]
          end (or (some->> (get-in span [:series k]) seq (map :t) (apply max) (+ (grain (:tier span))))
                  from)]
      (when (and (< end to)
                 (some (fn [tier]
                         (some #(let [t (pass-at % :max)] (and (<= end t) (< t to)))
                               (get-in (store/read-span root end to {:tier tier :unit-prefix "agent-pass"})
                                       [:series k])))
                       (if (= :1h (:tier span)) [:1m :raw] [:raw])))
        end))))

(defn- attempt
  "Run `f`, answering [value nil], or [nil {:source source :why …}] when it throws."
  [source f]
  (try [(f) nil]
       (catch Throwable t [nil {:source source :why (or (ex-message t) (.getSimpleName (class t)))}])))

(defn- turn-fact
  "A core turn — its :stream a workstream's or a trigger run's — as a TurnFact, with ::untimed — how many of its runs record no launch time and so
   are no run of it — and ::unread — the files of its directory that did not read — for gather to
   list before the fact leaves it."
  [{:keys [project stream turn unit status conversation runs unreadable]}]
  {:project (str project) :stream stream :turn turn :unit unit :conversation conversation :status status
   :runs (vec (for [{:keys [launched-ms last-write-ms asked?]} runs :when launched-ms]
                {:launched-at launched-ms :last-write-at last-write-ms :asked? (boolean asked?)}))
   ::untimed (count (remove :launched-ms runs))
   ::unread (vec unreadable)})

(defn- place-owner
  "Whose directory `cwd` is: the session of a workstream's unit whose worktree or home holds it,
   or neither."
  [cwd places]
  (or (some (fn [{:keys [project ws session cwd* home]}]
              (when (or (under? cwd cwd*) (under? cwd home))
                {:kind :session :project project :ws ws :session session}))
            (sort-by #(- (count (str (:cwd* %)))) places))
      {:kind :none}))

(defn- machine-clutches
  "The machine's clutches, each by its name and operator directory: every clutch its registry
   lists, or, on a machine with none, the legacy home `root` as \"legacy\"."
  [root]
  (let [cs (clutch/clutches)]
    (if (seq cs)
      (mapv (fn [{:keys [name home]}] {:name (str name) :operator-dir (str (fs/path home "operator"))}) cs)
      [{:name "legacy" :operator-dir (str (fs/path root "operator"))}])))

(defn- session-facts
  "Every conversation a person's session recorded, with whose its directory is and when it was
   prompted and when it stopped, as {:sessions :unreadable}: every session's log is read, however
   long ago it was last written, since a session stopped long ago and not prompted again still
   waits on its person now; a session log with a line that does not parse or a time that does not
   read is listed unreadable."
  [places]
  (let [;; What a log fails to read is told of every log, before the directory filter drops one:
        ;; a log whose lines naming its directory do not parse has no directory, and is unreadable
        ;; all the same.
        logs        (for [{:keys [id cwd events unparsed untimed-cwd? unread]} (session-events/conversation-logs)
                          :let [untimed (count (filter #(and (#{:prompt :stop} (:event %)) (nil? (ms-of (:at %)))) events))]]
                      {:conversation id :cwd cwd :events events
                       :why (seq (concat (when unread [(str "it does not read: " unread)])
                                         (when (pos? (or unparsed 0)) [(str unparsed " of its lines do not parse")])
                                         (when untimed-cwd? ["the time of its last event naming its directory does not read"])
                                         (when (pos? untimed) [(str untimed " of its prompts and stops carry no time that reads")])))})
        untimed     (filter :why logs)
        hooked      (for [{:keys [conversation cwd events]} logs
                          :when cwd
                          :let [at (fn [k] (vec (sort (keep #(when (= k (:event %)) (ms-of (:at %))) events))))]]
                      {:conversation conversation :cwd (str cwd)
                       :owner (place-owner (str cwd) places)
                       :prompts (at :prompt) :stops (at :stop)})]
    {:sessions (vec hooked)
     :unreadable (vec (map (fn [{:keys [conversation why]}]
                             {:source (str "sessions: " conversation) :why (str/join "; " why)})
                           untimed))}))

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
   :agent-launch records, session-event conversations, ledgers — and the machine's clutches by
   name and operator directory, from the clutch registry. `opts`: :from/:to
   (default the last day), :project and :ws to keep one project's, or one (project,
   workstream)'s, records and the conversations they name, :compare. A source that could not be read or parsed is listed in :unreadable with
   its source and why, never read as empty."
  [root now {:keys [from to project ws compare] :as opts}]
  (let [to    (or to now)
        from  (or from (- to 86400000))
        ;; Which clutch's store holds the series is read off the clutch registry, which can fail
        ;; to read like any source.
        [sroot e-root] (attempt "store" #(str (store/agent-store-root)))
        [span e-store] (if sroot (attempt (str "store " sroot) #(read-agent-span sroot from to)) [nil nil])
        ;; Parsing what the store held is reading it too: a row that read but does not parse into
        ;; a series is the store's to name.
        [[convs passes] e-parse] (if span
                                   (attempt (str "store " sroot) #(vector (agent-series span from to) (pass-times span from to)))
                                   [[[] []] nil])
        convs (or convs [])
        [since e-since] (if span (attempt (str "store " sroot) #(first-pass sroot now)) [nil nil])
        ;; A bucketed tier lags the passes it aggregates: what it does not hold yet is told.
        [held e-held]   (if span (attempt (str "store " sroot) #(held-to sroot span from to)) [nil nil])
        ;; What the :agents passes could not read leaves spend out of the store: a log file whose
        ;; read failed — its conversation's spend missing, or kept as it last read — or, while the
        ;; passes fail outright, everything spent since the first of them, which a window ending
        ;; before it does not hold.
        [unread-rec e-logs] (if sroot (attempt (str "store " sroot) #(store/agents-unread sroot)) [nil nil])
        ;; The conversations with spend placed in the window: a point before it alone is no spend
        ;; of it, and admits no record into it.
        conv-ids (set (keep #(when (some (complement :reading-only) (:points %)) (:conversation %)) convs))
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
        [sess-data e-sess] (attempt "sessions" #(session-facts (or places [])))
        [clutches e-clutches] (attempt "clutches" #(machine-clutches root))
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
        ;; A turn or session of a live workstream is kept for the waits it holds even when its
        ;; conversation spent nothing the store holds.
        turns   (filterv #(and (ws-ok? (:project %) (turn-ws %))
                               (or (conv-ids (:conversation %))
                                   (and (#{:failed :cancelled} (:status %)) (ran-in? %))
                                   (and (live (ws-key (:project %) (turn-ws %))) (asked-in? %))))
                         (or turns []))
        ;; A turn whose directory holds a file that does not read is told of whatever it spent:
        ;; its conversation, unread, names whose tokens are whose — a record of every owner — and
        ;; a run's launch or outcome, unread, is that workstream's runs.
        ;; A run's turn is the run's only one and holds no wait, so of its directory only the
        ;; conversation it names is told: whose that conversation's tokens are.
        unread  (for [t (or all-turns [])
                      :when (ws-ok? (:project t) (turn-ws t))
                      {:keys [file why]} (::unread t)
                      ;; the directory itself unread hides its conversation as well as its runs
                      :let [conv? (#{"claude-session-id" "."} file)]
                      :when (or (turn-ws t) conv?)]
                  {:source (str (if conv? "turns: " "runs: ")
                                (:project t) "/" (or (turn-ws t) (str "work:" (:run (turn-run t)))) "/" (:turn t))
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
        ws-keys (distinct (concat (keep #(when (turn-ws %) (ws-key (:project %) (turn-ws %))) turns)
                                  (map #(ws-key (:project %) (:ws %)) loops)
                                  (keep session-ws sessions)))
        ledgers (concat listed-ledgers (map read-ledger (remove live ws-keys)))
        ;; A turn's runs that record no launch time are told of for every turn of a workstream the
        ;; model gives a row — one whose span meets the window, or one a record admitted — read
        ;; from every turn, before admission: a turn whose runs all lack one meets no window by
        ;; them, and would leave with its warning.
        in-scope (into live ws-keys)
        untimed (keep #(when (and (pos? (::untimed %)) (turn-ws %) (ws-ok? (:project %) (turn-ws %))
                                  (in-scope (ws-key (:project %) (turn-ws %))))
                         {:source (str "runs: " (:project %) "/" (turn-ws %) "/" (:turn %))
                          :why (str (::untimed %) " of its runs record no launch time")})
                      (or all-turns []))
        ;; The Jobs and Session downs that ended in the window, as the core accounted them:
        ;; kept to one project or workstream when asked.
        [acct e-acct] (attempt "accounting" #(let [r (accounting/rows from to)]
                                                (if-let [why (:unreadable r)] (throw (ex-info why {})) (:rows r))))
        acct    (filterv (fn [f] (let [k (accounting/workstream-of f)
                                       [p w] (when k (str/split k #"/" 2))]
                                   (or (and (nil? project) (nil? ws))
                                       (and k (ws-ok? p w)))))
                         (or acct []))
        tier    (or (:tier span) :raw)]
    (cond-> {:window (cond-> {:from from :to to :tier tier} held (assoc :held-to held))
             :since since
             :passes (or passes [])
             :conversations convs
             :clutches (or clutches [])
             :turns turns :loops loops :launches launches :sessions sessions
             :ledgers (into {} (keep (fn [[k [v _]]] (when v [k v]))) ledgers)
             :rows acct
             :unreadable (vec (concat (remove nil? [e-root e-store e-parse e-since e-held e-logs e-proj e-turns e-places e-sess e-clutches e-loops e-list e-acct])
                                      unreadable
                                      (for [p (sort (:paths unread-rec))]
                                        {:source (str "store: " p)
                                         :why "the :agents pass could not read it whole, so its conversation's spend is incomplete or stale"})
                                      (when-let [{:keys [at why]} (:failed unread-rec)]
                                        (when (> to at)
                                          [{:source "store: :agents pass"
                                            :why (str "it has failed since " (iso at) ", so spend since then is not in the store: " why)}]))
                                      untimed
                                      unread
                                      (:unreadable sess-data)
                                      (keep (fn [[_ [_ e]]] e) ledgers)))}
      compare (assoc :compare compare))))
