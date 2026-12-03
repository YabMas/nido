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
  "Number `n` as a SpendFigure under series state `st`."
  [[state why] n]
  (case state
    :whole   n
    :partial {:value n :partial why}
    :none    {:unavailable why}))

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

(defn- pass-before
  "The newest pass time in `passes` earlier than `t`, or nil."
  [passes t]
  (some->> passes (filter #(< % t)) seq (apply max)))

(defn- baseline
  "The counters a conversation's first point in the window is measured from: its last point
   before the window where the store holds one; else nothing — zero — when its first message is
   later than the pass before its first point, so a conversation that began and ended between two
   passes is placed whole at the later; else its first point itself, for a conversation already
   under way before the first :agents pass, whose earlier spend is in no window."
  [{:keys [before first-message-at points]} passes]
  (let [p0 (first points)]
    (cond
      before                     before
      (nil? p0)                  nil
      :else
      (let [prev (pass-before passes (:at p0))]
        (if (and prev first-message-at (> first-message-at prev))
          {:tokens {} :busy-ms 0}
          p0)))))

(defn- increase [a b] (max 0 (- (or b 0) (or a 0))))

(defn- events-of
  "Conversation `c`'s spend events — {:unit :at :tokens :busy-ms} — one per point in the window,
   each the increase of its counters since the point before it."
  [c passes]
  (let [base (baseline c passes)]
    (->> (map vector (cons base (:points c)) (:points c))
         (keep (fn [[prev cur]]
                 (when prev
                   (let [ks (distinct (concat (keys (:tokens prev)) (keys (:tokens cur))))
                         tk (into {} (keep (fn [k] (let [d (increase (get-in prev [:tokens k]) (get-in cur [:tokens k]))]
                                                     (when (pos? d) [k d]))))
                                  ks)
                         busy (increase (:busy-ms prev) (:busy-ms cur))]
                     (when (or (seq tk) (pos? busy))
                       {:unit (:unit c) :at (:at cur) :tokens tk :busy-ms busy})))))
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
   (for [s sessions :when (= k (some-> (:owner s) ((fn [o] (when (= :session (:kind o)) (str (:project o) "/" (:ws o)))))))
         stop (:stops s)
         :let [nxt (first (filter #(> % stop) (sort (:prompts s))))]]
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
   that could not be read costs its own workstream's stages and wall clock, said there."
  #{"projects" "turns" "loops" "launches" "sessions"})

(defn- blocked-by
  "Why figures that join records cannot be told — the record sources that could not be read — or
   nil when every one was."
  [unreadable]
  (let [bad (filter #(record-sources (first (str/split (:source %) #"[: ]" 2))) unreadable)]
    (when (seq bad)
      (str "could not read " (str/join "; " (map #(str (:source %) " (" (:why %) ")") bad))))))

(defn- store-blocked [unreadable]
  (some #(when (str/starts-with? (:source %) "store") (str "could not read " (:source %) " (" (:why %) ")"))
        unreadable))

(defn- end-of-ws
  "When workstream ledger `marks` landed or closed, or nil while it is open."
  [marks]
  (some->> marks (filter #(#{:merged :closed} (:kind %))) seq (map :at) (apply max)))

(defn- waste-items
  "The repeated or wasted spend nido's records name, whatever workstream it is of: every launch of
   a round after its loop's first, of a loop that timed out, every relaunch and stand-in, every
   failed or cancelled turn — each listed once, under the first reason that holds, with the
   workstream key it is of and the conversation whose tokens it spent."
  [{:keys [launches loops turns]}]
  (let [loops-by (into {} (map (juxt :loop identity)) loops)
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
        {:why why :ref (:launch l) :key (str (:project lp) "/" (:ws lp)) :conversation (:conversation l)
         :wall-ms (if (:ended-at l)
                    (- (:ended-at l) (:started-at l))
                    {:unavailable "the launch has not ended"})})
      (for [t turns :when (#{:failed :cancelled} (:status t))]
        {:why (if (= :failed (:status t)) :failed-turn :cancelled-turn)
         :ref (:turn t) :key (str (:project t) "/" (:ws t)) :conversation (:conversation t)
         :wall-ms (reduce + 0 (keep (fn [r] (when (:last-write-at r) (- (:last-write-at r) (:launched-at r))))
                                    (:runs t)))})))))

(defn- side
  "One side of a comparison: `subject` with its tokens, wall clock and waste tokens."
  [subject tokens wall waste-tokens]
  {:subject subject :tokens tokens :wall-clock wall :waste-tokens waste-tokens})

(defn- slot-count
  "How many grain-`g` slots hold an event of `evs` whose busy time rose."
  [evs g]
  (count (distinct (keep #(when (pos? (:busy-ms %)) (quot (:at %) g)) evs))))

(defn ^{:malli/schema [:=> [:cat :SpendInput] :SpendModel]}
  model
  "The SpendModel of `input`, a SpendInput as `gather` answers it: tokens by kind and model per
   conversation, turn, role, stage and workstream, with the clutch-wide operator total and the
   unattributed total; each workstream's wall clock split into agent working, waiting on a person
   and neither; its repeated or wasted spend; daily totals per project; a comparison when one was
   asked for; when the agent series began; and what could not be read. Reads no source."
  [{:keys [window since passes conversations turns loops sessions ledgers compare unreadable]
    :as input}]
  (let [{:keys [from to tier]} window
        st        (series-state since from to)
        g         (grain tier)
        sblock    (store-blocked unreadable)
        rblock    (blocked-by unreadable)
        owner     (owners input)
        owner-at  (fn [e] (owner (:unit e)))
        evs       (vec (mapcat #(events-of % passes) conversations))
        by-unit   (group-by :unit evs)
        unit-of   (into {} (map (juxt :conversation :unit)) conversations)
        ws-key    (fn [o] (when (:ws o) (str (:project o) "/" (:ws o))))
        loops-by  (into {} (map (juxt :loop identity)) loops)
        stage-of  (fn [e]
                    (let [o (owner-at e) k (ws-key o)]
                      (cond
                        (nil? k)  :unattributed
                        (:loop o) (loop-stage (:kind (loops-by (:loop o))) :review)
                        :else     (stage-at (get ledgers k) (:at e)))))
        ;; A conversation's own tokens are the store's alone; a figure that also needs the
        ;; records to say whose they are is unavailable when those could not be read.
        tf        (fn [counts] (tokens-figures st counts sblock))
        tfw       (fn [counts] (tokens-figures st counts (or sblock rblock)))
        wastes    (waste-items input)
        waste-row (fn [w] (-> (select-keys w [:why :ref :wall-ms])
                              (assoc :tokens (tfw (sum-tokens (get by-unit (unit-of (:conversation w))))))))
        conv-rows (vec (for [c conversations
                             :let [es (by-unit (:unit c))]]
                         {:unit (:unit c) :owner (owner (:unit c))
                          :started-at (:first-message-at c)
                          :busy-ms (if sblock
                                     {:unavailable sblock}
                                     (figure st (reduce + 0 (map :busy-ms es))))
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
                                                       (or sblock rblock
                                                           (when-not (seq marks) "its ledger was not read")))
                       :waste (mapv waste-row (filter #(= k (:key %)) wastes))}))
        ws-rows   (mapv ws-row ws-keys)
        of-role   (fn [pred] (filter #(pred (owner-at %)) evs))
        days      (vec (for [[[p d] es] (sort-by key (group-by (fn [e] [(:project (owner-at e)) (day-of (:at e))])
                                                              (of-role :ws)))
                             :let [d0 (.toEpochMilli (.toInstant (.atStartOfDay (java.time.LocalDate/parse d) java.time.ZoneOffset/UTC)))
                                   dst (series-state since (max from d0) (min to (+ d0 86400000)))]]
                         {:project p :day d :tokens (tfw (sum-tokens es))
                          :working-ms (if (or sblock rblock)
                                        {:unavailable (or sblock rblock)}
                                        (figure dst (* g (slot-count es g))))}))
        waste-tokens (fn [ws]
                       (tfw (sum-tokens (mapcat #(get by-unit (unit-of (:conversation %))) ws))))
        ws-side   (fn [id]
                    (let [r (some #(when (= id (:ws %)) %) ws-rows)
                          k (some #(when (= id (second (ws-of-key %))) %) ws-keys)]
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
                           wasted (set (keep #(unit-of (:conversation %)) wastes))]
                       (side sp
                             (tokens-figures rst (sum-tokens es) sblock)
                             (wall-clock-figures rst split (or sblock rblock))
                             (tokens-figures rst (sum-tokens (filter #(wasted (:unit %)) es)) (or sblock rblock)))))]
    (cond-> {:window window
             :since since
             :conversations conv-rows
             :workstreams ws-rows
             :operator {:tokens (tf (sum-tokens (of-role #(= :operator (:role %)))))}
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

(defn- agent-series
  "Every agent conversation `span` (a `store/read-span` answer) holds a point of, as AgentSeries:
   its unit read back by `sample/agent-unit`, its last counters before the window, and its
   cumulative counters at each pass in the window — a counter a pass did not carry kept at its
   last value, so a model that pass left out is never read as reset."
  [{:keys [series before]}]
  (let [by-unit (group-by (fn [[[u]]] u) (concat series (map (fn [[k p]] [k [p]]) before)))
        units   (keep (fn [u] (when-let [id (sample/agent-unit u)] [u id])) (keys by-unit))]
    (vec
     (for [[u id] (sort-by first units)
           :let [mine   (fn [m] (filter (fn [[[uu]]] (= u uu)) m))
                 bf     (mine before)
                 sr     (mine series)
                 state  (fn [acc [[_ metric label] p]]
                          (cond
                            (token-metric metric) (assoc-in acc [:tokens [(token-metric metric) (str label)]] (value-of p))
                            (= :agent/busy-ms metric) (assoc acc :busy-ms (value-of p))
                            :else acc))
                 before* (when (seq (filter (fn [[[_ m]]] (or (token-metric m) (= :agent/busy-ms m))) bf))
                           (-> (reduce state {:tokens {} :busy-ms 0} bf)
                               (assoc :at (apply max (map (comp :t val) bf)))
                               (update :busy-ms long)))
                 at-t   (->> (for [[k ps] sr, p ps] [(:t p) [k p]])
                             (group-by first) (sort-by key))
                 points (second
                         (reduce (fn [[cur out] [t kps]]
                                   (let [nxt (reduce state cur (map second kps))]
                                     (if (some (fn [[_ [[_ m]]]] (or (token-metric m) (= :agent/busy-ms m))) kps)
                                       [nxt (conj out {:at t :tokens (update-vals (:tokens nxt) long)
                                                       :busy-ms (long (:busy-ms nxt 0))})]
                                       [nxt out])))
                                 [(or (some-> before* (dissoc :at)) {:tokens {} :busy-ms 0}) []]
                                 at-t))
                 first-msg (some->> (concat (mine series) (map (fn [[k p]] [k [p]]) bf))
                                    (filter (fn [[[_ m]]] (= :agent/first-message-ms m)))
                                    (mapcat (fn [[_ ps]] (map value-of (if (map? ps) [ps] ps))))
                                    seq (apply min) long)]]
       (merge {:unit u :provider (:provider id)
               :first-message-at first-msg
               :before (some-> before* (update :tokens update-vals long))
               :points points}
              (if (:parent id)
                {:kind :subagent :conversation (:conversation id) :parent (:parent id)
                 :agent-type (:agent-type id) :agent-id (:agent-id id)}
                {:kind :conversation :conversation (:conversation id)}))))))

(defn- first-pass
  "When the store at `root` first ran an :agents pass — its oldest `agent-pass` point in any tier
   — or nil when it never has. Each tier is read over its own retention, coarsest first: the
   oldest pass the store still holds is in the coarsest tier that has aggregated it."
  [root now]
  (some->> [[:1h 400] [:1m 14] [:raw 2]]
       (keep (fn [[tier days]]
               (some->> (get-in (store/read-span root (- now (* days 86400000)) (inc now)
                                                 {:tier tier :unit-prefix "agent-pass"})
                                [:series ["agent-pass" :agent/pass nil]])
                        seq (map :t) (apply min))))
       seq
       (apply min)))

(defn- pass-times
  "The :agents passes `span` holds in the window, and the last before it."
  [{:keys [series before]}]
  (let [k ["agent-pass" :agent/pass nil]]
    (vec (sort (concat (map :t (get series k)) (some-> (get before k) :t vector))))))

(defn- attempt
  "Run `f`, answering [value nil], or [nil {:source source :why …}] when it throws."
  [source f]
  (try [(f) nil]
       (catch Throwable t [nil {:source source :why (or (ex-message t) (.getSimpleName (class t)))}])))

(defn- turn-fact [{:keys [project ws turn unit status conversation runs]}]
  {:project (str project) :ws ws :turn turn :unit unit :conversation conversation :status status
   :runs (vec (for [{:keys [launched-ms last-write-ms asked?]} runs :when launched-ms]
                {:launched-at launched-ms :last-write-at last-write-ms :asked? (boolean asked?)}))})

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

(defn- session-facts
  "Every conversation a person's session or a dashboard chat recorded, with whose its directory
   is and, for a session, when it was prompted and when it stopped."
  [root since-ms places]
  (let [clutch-name (or (try (:name (clutch/current)) (catch Throwable _ nil)) "legacy")
        op-dir      (str (fs/path root "operator"))
        hooked      (for [{:keys [id cwd]} (session-events/conversations since-ms)
                          :let [evs (:events (session-events/events-since id nil))
                                at  (fn [k] (vec (sort (keep #(when (= k (:event %)) (ms-of (:at %))) evs))))]]
                      {:conversation id :cwd (str cwd)
                       :owner (place-owner (str cwd) places op-dir clutch-name)
                       :prompts (at :prompt) :stops (at :stop)})
        seen        (set (map :conversation hooked))
        chats       (for [{:keys [id cwd]} (session-events/chat-conversations)
                          :when (not (seen id))]
                      {:conversation id :cwd (str cwd)
                       :owner (place-owner (str cwd) places op-dir clutch-name)
                       :prompts [] :stops []})]
    (vec (concat hooked chats))))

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
    (vec (for [{:keys [seq kind at]} rows
               :let [t (ms-of at)] :when t]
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
  "The review loops of `projects` that ran within [from, to) — of workstream `ws` alone when
   given — as LoopFacts, and their :agent-launch records as LaunchFacts; a loop whose records
   could not be read is listed unreadable, its launches missing."
  [projects ws from to]
  (let [loops (for [p projects
                    [run-id sm] (records/loops (keyword p))
                    :let [{:keys [kind started-at] ws-key :ws} (:loop sm)
                          [_ w] (str/split (str ws-key) #"/" 2)
                          started (ms-of started-at)
                          ended (ms-of (:ended-at sm))]
                    :when (and (loop-kind kind) w started (< started to) (or (nil? ended) (>= ended from))
                               (or (nil? ws) (= ws w)))]
                {:project p :ws w :loop run-id :kind (loop-kind kind) :started-at started
                 :ended-at ended :status (loop-status (:status sm))})
        read  (for [l loops]
                (attempt (str "launches: " (:loop l))
                         #(->> (records/loop-records (records/loop-key (keyword (:project l)) (:loop l))
                                                    {:kinds [:agent-launch]})
                               (filter (fn [r] (= :agent-launch (:kind r))))
                               (mapv (fn [r] {:loop (:loop l) :launch (str (:launch r))
                                              :conversation (:conversation r)
                                              :stage (or (:stage r) :unknown) :round (or (:round r) 1)
                                              :attempt (:attempt r) :role (:role r)
                                              :started-at (:started-at r) :ended-at (:ended-at r)
                                              :outcome (or (:outcome r) :unknown)})))))]
    {:loops (vec loops)
     :launches (vec (mapcat first read))
     :unreadable (vec (keep second read))}))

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
   (default the last day), :project/:ws to keep one workstream's records and the conversations
   they name, :compare. A source that could not be read or parsed is listed in :unreadable with
   its source and why, never read as empty."
  [root now {:keys [from to ws compare] :as opts}]
  (let [to    (or to now)
        from  (or from (- to 86400000))
        sroot (str (store/agent-store-root))
        [span e-store] (attempt (str "store " sroot) #(store/read-span sroot from to {:unit-prefix "agent"}))
        convs (if span (agent-series span) [])
        conv-ids (set (map :conversation convs))
        [projects e-proj] (attempt "projects" #(sort (map name (keys (project/list-projects)))))
        [turns e-turns] (attempt "turns" #(mapv turn-fact (rturns/turns ws)))
        [places e-places] (attempt "sessions: units"
                                   #(vec (for [p projects
                                               pl (ws/session-places (keyword p))]
                                           {:project p :ws (:ws pl) :session (:session pl)
                                            :cwd* (:cwd pl) :home (:home pl)})))
        [sessions e-sess] (attempt "sessions" #(session-facts root (- from 86400000) (or places [])))
        [loop-data e-loops] (attempt "loops" #(loop-facts projects ws from to))
        {:keys [loops launches unreadable]} loop-data
        ;; Keep the records of the conversations in the window, and of one workstream when asked.
        ws-ok?  (fn [w] (or (nil? ws) (= ws w)))
        ran-in? (fn [t] (some #(< from (or (:last-write-at %) (:launched-at %)) ) (:runs t)))
        turns   (filterv #(and (ws-ok? (:ws %))
                               (or (conv-ids (:conversation %))
                                   (and (#{:failed :cancelled} (:status %)) (ran-in? %))))
                         (or turns []))
        sessions (filterv #(and (conv-ids (:conversation %))
                                (or (nil? ws) (= ws (get-in % [:owner :ws]))))
                          (or sessions []))
        loops   (filterv #(ws-ok? (:ws %)) (or loops []))
        loop-ids (set (map :loop loops))
        launches (filterv #(loop-ids (:loop %)) (or launches []))
        named   (set (concat (keep :conversation turns) (keep :conversation launches) (map :conversation sessions)))
        convs   (if ws
                  (filterv #(or (named (:conversation %)) (named (:parent %))) convs)
                  convs)
        ws-keys (distinct (concat (map #(str (:project %) "/" (:ws %)) turns)
                                  (map #(str (:project %) "/" (:ws %)) loops)
                                  (keep #(when (= :session (get-in % [:owner :kind]))
                                           (str (get-in % [:owner :project]) "/" (get-in % [:owner :ws])))
                                        sessions)))
        ledgers (for [k ws-keys :let [[p w] (str/split k #"/" 2)]]
                  [k (attempt (str "ledgers: " k) #(ledger-marks p w))])
        tier    (or (:tier span) :raw)]
    (cond-> {:window {:from from :to to :tier tier}
             :since (when span (first-pass sroot now))
             :passes (if span (pass-times span) [])
             :conversations convs
             :turns turns :loops loops :launches launches :sessions sessions
             :ledgers (into {} (keep (fn [[k [v _]]] (when v [k v]))) ledgers)
             :unreadable (vec (concat (remove nil? [e-store e-proj e-turns e-places e-sess e-loops])
                                      unreadable
                                      (keep (fn [[_ [_ e]]] e) ledgers)))}
      compare (assoc :compare compare))))
