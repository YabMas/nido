(ns nido.coordinator.view.drains
  "Each open drain as its surfaces show it: what it is for, where it stands, what is in flight,
   what it owes the person and who owes its next move. Pure read model — NO WRITES.

   HIDES how a drain's records, its slices' ledgers, the core's units, the census source's last
   poll and what runs (handed in, never read) are combined: each slice's board column, the
   progress figures and their base, each instance's status and the tally of them, the decisions
   owed the person and the next move. It reads positions through record-drain, never deriving one
   itself, and reads no core, pipeline or activity.

   Its interface is one value per open drain: :project, :ws-id, :charter, :closed?, :position,
   :steps (the drain's phase steps: {:current step}), :version, :recipe, :recipes (every version,
   its reason and its diff against the one before), :proposals (each with how it stands, a pending
   one with its diff against the current recipe), :census (newest: :bound :remaining :due :exempt
   :generics, and :laws — the fabric laws main's reading breaks or could not decide — when any), :readings (every reading, each :seq :at :remaining :recipe :exempt — its exempt
   count, nil where it reported none), :start, :progress (:remaining :start :drained :rise
   :in-flight :untouched :exempt (a count, or :not-reported) :since-previous :since-start :rose?), :poll (the source's last
   read), :next-start (the plan the source would start now, or nil), :marks (landings and recipe
   changes, by time), :plans, :slices (each :ws-id :plan :instances — its batch as it holds it —
   :rests-on :position :column :landing? :landed-at :pr :review :version :unlandable :lands :cleared?
   :moved-off :misfits :doing :checks), :instances (each :instance :generic :element :status :by,
   and :why where its status is :exempt), :tally (instances per status, and :total), :misfits
   (every one, open or answered), :residue (the due instances no started batch holds, each with
   where it was moved), :moved-out (those moved out of every batch and still due), :escalations,
   :claim (the claim waiting on the person, a claim Need, whether or not it can be approved yet),
   :needs (the decisions owed the person, each a Need), :next (:owner :why :slices), :entries
   (the drain's ledger, oldest first), :mode (record-drain's `autonomy`)."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.source.drain :as source-drain]))

(def Observed
  "What runs on a drain and on each of its slices, keyed by ws-id: for each, the Activity
   view-activity's of answered over that workstream's observation in the work plane, trusted as
   given — and :lands, who lands it where the pipeline places it to land with nothing unsettled: the
   person or nido; :waits, where the pipeline places it while something on it has not settled; and
   :close-held, why a drain may not close though its exit holds. A workstream absent from it has nothing running and is nobody's to land."
  [:map-of :string [:map [:engagement :keyword] [:lands {:optional true} [:enum :person :nido]]
                       [:waits {:optional true} [:map [:at :keyword] [:stage [:maybe :keyword]] [:by :keyword]]]
                       [:close-held {:optional true} [:maybe :string]]]])

(def Landings
  "Where each drain's waiting claim stands for approving, keyed by ws-id: what lane-drain's
   claim-landing answered in the work plane, trusted as given. A drain absent from it reads as one
   whose claim could not be looked for."
  [:map-of :string [:map [:standing :keyword]]])

(def Need
  "One decision a drain owes the person, tagged by :kind, each kind carrying what deciding it
   needs: a claim its :design seq, the reason its :design gives, where it stands for approving, its
   own words where they are known, and the commits on main that can have landed it; an escalation its workstream and every question it asks, each with its context,
   recommendation and full options; a proposal its seq, reason, lines
   added and removed per recipe field, and its diff; a landing its slice, checks, batch, PR (nil
   where the slice's ledger records none) and the instances moved off its batch; a close the
   census at zero; a lapsed autonomy the claim it lapsed from and the current one."
  [:multi {:dispatch :kind}
   [:claim      [:map [:kind [:= :claim]] [:seq :int] [:at :any] [:summary :any] [:standing :keyword]
                 [:generics [:vector :map]] [:commits [:vector :string]]]]
   [:escalation [:map [:kind [:= :escalation]] [:ws-id :string] [:questions [:vector :map]]]]
   [:proposal   [:map [:kind [:= :proposal]] [:seq :int] [:reason :any] [:counts :any] [:diff :any]]]
   [:land       [:map [:kind [:= :land]] [:ws-id :string] [:checks :map] [:instances :any]
                 [:pr [:maybe :string]] [:moved-off :any]]]
   [:close      [:map [:kind [:= :close]] [:census :any]]]
   [:autonomy   [:map [:kind [:= :autonomy]] [:lapsed-from :int] [:claim [:maybe :int]]]]])

;; ── a recipe, line by line, against another ────────────────────────────────

(def ^:private recipe-field-order
  "The fields of a recipe in the order a person reads them; any other field follows, by name."
  [:steps :ready-gates :standing-orders :plan-template :counter])

(defn- field-lines
  "A recipe field's value as the physical lines it is read in: each list item, each text and each
   map entry's `key: value` split at its own newlines, so a multiline step or command diffs line
   by line rather than as one line."
  [v]
  (let [physical #(vec (mapcat str/split-lines %))]
    (cond
      (nil? v)        []
      (sequential? v) (physical (map str v))
      (map? v)        (physical (map (fn [[k x]] (str (name k) ": " x)) (sort-by key v)))
      (string? v)     (str/split-lines v)
      :else           [(pr-str v)])))

(defn- line-diff
  "The ordered line diff of `old` to `new`, as [mark line] pairs in reading order, mark :same,
   :add or :del — the longest common subsequence held, every other line added or removed, so a
   reorder reads as a removal and an addition rather than as no change."
  [old new]
  (let [a (vec old) b (vec new) n (count a) m (count b)
        lcs (reduce (fn [t [i j]]
                      (assoc-in t [i j] (if (= (a i) (b j))
                                          (inc (get-in t [(inc i) (inc j)] 0))
                                          (max (get-in t [(inc i) j] 0) (get-in t [i (inc j)] 0)))))
                    {}
                    (for [i (range (dec n) -1 -1) j (range (dec m) -1 -1)] [i j]))
        at  #(get-in lcs [%1 %2] 0)]
    (loop [i 0 j 0 out []]
      (cond
        (and (< i n) (< j m) (= (a i) (b j))) (recur (inc i) (inc j) (conj out [:same (a i)]))
        (and (< j m) (or (= i n) (>= (at i (inc j)) (at (inc i) j)))) (recur i (inc j) (conj out [:add (b j)]))
        (< i n) (recur (inc i) j (conj out [:del (a i)]))
        :else out))))

(defn- recipe-diff
  "Every field of `proposed`, and any `current` holds that it drops, each as [field lines] — its
   ordered line diff against the same field of `current`, every line added when there is none."
  [current proposed]
  (let [ks (distinct (concat (filter #(or (contains? proposed %) (contains? current %)) recipe-field-order)
                             (sort (remove (set recipe-field-order) (concat (keys proposed) (keys current))))))]
    (vec (for [k ks] [k (line-diff (field-lines (get current k)) (field-lines (get proposed k)))]))))

(defn- diff-counts
  "Lines added and removed per field of `diff`: {field {:add n :del m}}."
  [diff]
  (into {} (for [[k lines] diff]
             [k {:add (count (filter #(= :add (first %)) lines))
                 :del (count (filter #(= :del (first %)) lines))}])))

;; ── slices ─────────────────────────────────────────────────────────────────

(defn- pr-of
  "The PR slice ledger `sw` records: its newest :pr-opened's url, else a :github ref's, or nil."
  [project sw]
  (or (some->> (filter #(= :pr-opened (:kind %)) (:entries sw)) last :seq
               (ws/entry-at-seq project (:id sw)) :url not-empty)
      (some #(when (= :github (:adapter %)) (not-empty (:url %))) (:external-refs sw))))

(defn- review-of
  "Slice ledger `sw`'s newest review of its batch — {:status :findings-remaining
   :remaining-parked :passed?} — or nil when none cites one; :passed? as `ws/slice-review-passed?`
   reads it."
  [project sw]
  (when-let [r (->> (filter #(= :review (:kind %)) (:entries sw))
                    (keep #(ws/entry-at-seq project (:id sw) (:seq %)))
                    (filter :batch)
                    last)]
    {:status             (:status r)
     :findings-remaining (:findings-remaining r 0)
     :remaining-parked   (:remaining-parked r 0)
     :passed?            (boolean (ws/slice-review-passed? sw))}))

(defn- column
  "A slice's board column from its slice-position, whether its landing is under way
   (record-drain's `landing-grants`), and whether it stands landed or closed: the first that holds
   of :landed, :closed (closed without landing), :landing, :awaiting-land (cleared — the person's
   or nido's to land), :ready-to-clear (reviewed), :in-review (implemented), :building — where one
   closed between phases stands too, its work going on."
  [{:keys [landed? closed? landing? position]}]
  (cond
    landed?  :landed
    closed?  :closed
    landing? :landing
    :else    (case position
               :slice-cleared     :awaiting-land
               :slice-autonomous  :awaiting-land
               :slice-landing     :landing
               :slice-reviewed    :ready-to-clear
               :slice-implemented :in-review
               :building)))

(defn- in-flight?
  "Whether slice `s` is in flight: its column is neither :landed nor :closed."
  [s]
  (not (#{:landed :closed} (:column s))))

(defn- between-phases?
  "Whether slice `s` landed a phase and waits for its next to open: still in flight, and nobody but
   the person who asserts its gate can move it."
  [s]
  (= :between-phases (:reason (:unlandable s))))

(defn- slice-of
  "Slice `s` of drain `w` as the page shows it."
  [project w plans-by-seq observed {:keys [ws-id plan] :as s}]
  (let [sw       (ws/read-ws project ws-id)
        landed?  (source-drain/landed? project ws-id)
        between? (boolean (and sw (ws/between-phases? sw)))
        closed?  (boolean (and sw (not landed?) (not between?) (ws/closure sw)))
        landing? (:under-way? (drain/landing-grants project w ws-id))
        ;; between phases what it was cleared and reviewed for has landed, so it stands at none
        position (when (and sw (not between?)) (drain/slice-position project sw))
        version  (when sw (drain/slice-version sw))
        p        (plans-by-seq plan)
        held     (if p (drain/batch-held w p) [])
        unlandable (cond
                     between?                             {:reason  :between-phases
                                                           :message (str ws-id " landed a phase and waits for its next to open")}
                     (and sw (not landed?) (not closed?)) (ws/slice-unlandable project sw))]
    (merge s
           {:instances  held
            :rests-on   (vec (:rests-on p))
            :position   position
            :column     (column {:landed? landed? :closed? closed? :landing? landing? :position position})
            :landing?   landing?
            :landed-at  (when landed? (source-drain/landed-at sw))
            :pr         (when sw (pr-of project sw))
            :version    version
            :review     (when sw (review-of project sw))
            :unlandable unlandable
            :lands      (:lands (get observed ws-id))
            ;; The pipeline places a cleared slice at :slice-cleared though what it rests on or its
            ;; batch's review still holds it, so what holds it is said beside that position; and one
            ;; nido lands waits on nobody but nido.
            :waits      (or (:waits (get observed ws-id))
                            (when (and unlandable (= :slice-cleared position))
                              {:at position :stage nil :by :agent :why (:message unlandable)})
                            (when (= :slice-autonomous position)
                              {:at position :stage nil :by :nido :why "nido lands it"}))
            :cleared?   (drain/cleared? w ws-id)
            :moved-off  (vec (remove (set held) (:instances p)))
            :misfits    (count (filter #(and (= ws-id (:slice %)) (not (:answer %))) (drain/misfits w)))
            :doing      (get observed ws-id)})))

;; ── escalations ─────────────────────────────────────────────────────────────

(defn- open-blockers [project ws-id]
  (let [answered (set (map :blocker-seq (ws/entries-of project ws-id :blocker-answered)))]
    (vec (remove #(answered (:seq %)) (ws/entries-of project ws-id :blocker)))))

(defn- escalation
  "An open escalation as the drain shows it: the workstream it is answered on, its seq, and every
   question it asks (`report/blocker-questions`), each with its context, recommendation and full
   options."
  [ws-id b]
  {:ws-id     ws-id
   :seq       (:seq b)
   :questions (report/blocker-questions b)})

(defn- escalations
  "The drain's open escalations (read through record-drain) and those its slices not closed raise
   on their own ledgers (a failed reseat, say), each tagged :slice with the workstream it is
   answered on."
  [project w slices]
  (into (mapv #(escalation (:id w) %) (drain/open-escalations w))
        (for [{:keys [ws-id]} slices
              :when (nil? (some-> (ws/read-ws project ws-id) ws/closure))
              b (open-blockers project ws-id)]
          (assoc (escalation ws-id b) :slice ws-id))))

;; ── progress and instances ──────────────────────────────────────────────────

(defn- progress
  "The drain's progress under its current recipe from `readings` (oldest first, current recipe
   only), the newest reading `census`, and the instances `in-flight` and `planned` batches hold:
   start is the first reading, and covered counts each due instance a slice in flight or an open
   plan holds, once; exempt is :not-reported where the reading carries no exempt list."
  [census readings in-flight planned]
  (when census
    (let [start     (:remaining (first readings))
          remaining (:remaining census)
          prev      (:remaining (last (butlast readings)))
          due       (set (:due census))
          covered   (count (filter due (distinct (concat in-flight planned))))]
      {:remaining      remaining
       :start          start
       :drained        (max 0 (- start remaining))
       :rise           (max 0 (- remaining start))
       :in-flight      (count (filter due (distinct in-flight)))
       :untouched      (max 0 (- remaining covered))
       :exempt         (if (contains? census :exempt) (count (:exempt census)) :not-reported)
       :since-previous (when prev (- remaining prev))
       :since-start    (- remaining start)
       :rose?          (boolean (and prev (> remaining prev)))})))

(def ^:private statuses
  "Every instance status, in the order an instance takes the first that holds."
  [:exempt :live :in-slice :planned :unbatched])

(defn- instances
  "Every instance the drain knows — the newest reading `census`'s due and exempt ones and every one of
   `planned`, what each plan was written over, wherever a move sent it since — each once, with its generic and element, the first status that holds, and what names it: :exempt
   (the design does not ask the claim of it), :live (the reading no longer reads it due), :in-slice (a slice
   in flight holds it), :planned (an open plan names it), else :unbatched — residue, wherever a move
   sent it. A closed slice holds no instance."
  [census plans planned slices moved]
  (let [due       (set (:due census))
        exempt    (into {} (map (juxt #(or (:instance %) (:site %)) :why)) (:exempt census))
        open      (filter #(= :open (:state %)) plans)
        in-flight (filter in-flight? slices)
        held-by   (fn [xs i] (filter #(some #{i} (:instances %)) xs))
        all       (distinct (concat (:due census) (keys exempt) planned))]
    (vec
     (for [i all
           :let [[g e] (str/split (str i) #"@" 2)
                 status (cond
                          (contains? exempt i)          :exempt
                          (not (due i))                 :live
                          (seq (held-by in-flight i))   :in-slice
                          (seq (held-by open i))        :planned
                          :else                         :unbatched)]]
       (cond-> {:instance i
                :generic  g
                :element  e
                :status   status
                :by       {:plans  (mapv :seq (held-by plans i))
                           :slices (mapv :ws-id (remove #(= :closed (:column %)) (held-by slices i)))}}
         (moved i)           (assoc :moved (moved i))
         (= :exempt status) (assoc :why (exempt i)))))))

(defn- tally
  "The instances counted by status, each once, with :total."
  [instance-list]
  (let [f (frequencies (map :status instance-list))]
    (assoc (into {} (map (fn [s] [s (get f s 0)])) statuses) :total (count instance-list))))

;; ── decisions and the next move ─────────────────────────────────────────────

(defn- slice-checks
  "The three checks land! makes on slice `s` — every rested-on plan landed, its newest review
   under its recipe version, the coordinator's clearance — and the recipe's ready `gates`, which
   that review judges together. What the page shows beside every Land it offers on `s`."
  [s gates]
  {:rests-landed? (nil? (:unlandable s))
   :review        (:review s)
   :cleared?      (:cleared? s)
   :gates         (vec gates)})

(defn- land-need
  "Slice `s`'s Land card: its checks (`slice-checks`), its batch, PR and the instances moved off
   its batch."
  [s]
  {:kind      :land
   :ws-id     (:ws-id s)
   :checks    (:checks s)
   :instances (:instances s)
   :pr        (:pr s)
   :moved-off (vec (:moved-off s))})

(defn- gates-of
  "The ready gates of recipe version `v` on drain ledger `w`."
  [project w v]
  (when v (vec (get-in (ws/entry-at-seq project (:id w) v) [:recipe :ready-gates]))))

(defn- waiting-claim
  "The claim of drain `w` waiting on the person (record-drain's `pending-claim`) as a claim Need,
   standing as `landing` says — :unread where nothing was handed in — or nil: none waits, or the
   drain is closed."
  [w landing]
  (when-let [d (when-not (ws/closure w) (drain/pending-claim w))]
    {:kind     :claim
     :seq      (:seq d)
     :at       (:at d)
     :summary  (:summary d)
     :standing (:standing landing :unread)
     :generics (vec (:generics landing))
     :commits  (vec (:commits landing))}))

(defn- claim-owed?
  "Whether the waiting `claim` is the person's to decide now: stated in the held design, or on main
   — by several commits too, which they tell apart. One main does not hold yet is not."
  [claim]
  (contains? #{:held :landed :several} (:standing claim)))

(defn- needs
  "The decisions drain `w` owes the person: its waiting `claim` while it is theirs to decide
   (`claim-owed?`), its open escalations, its pending proposals, each
   cleared slice slice-unlandable admits that the pipeline places as the person's to land (:lands
   — never one whose QA is owed or failed, that has open findings or a question unanswered, whose
   landing is under way, or that nido lands on an autonomous drain), its close while its position is
   :drain-exhausted and neither a question nor findings stand open on it (`observed`'s :close-held) — never while a proposal is pending,
   which places it at :recipe-proposed, nor on an autonomous drain whose exit holds, which nido
   closes at :drain-closing — and, on a
   drain whose autonomy lapsed with a newer recipe, the offer to run autonomously under the
   current version. None once the drain is closed: a closed drain owes no decision."
  [project w claim escs pending slices observed]
  (if (ws/closure w)
   []
   (vec (concat
        (when (claim-owed? claim) [claim])
        (for [e escs] (merge {:kind :escalation} e))
        (for [p pending]
          {:kind :proposal :seq (:seq p) :reason (:reason p) :at (:at p)
           :counts (diff-counts (:diff p)) :diff (:diff p)})
        (for [s slices :when (and (= :slice-cleared (:position s)) (= :awaiting-land (:column s))
                                  (nil? (:unlandable s)) (= :person (:lands s)))]
          (land-need s))
        (when (and (= :drain-exhausted (drain/drain-position project w))
                   (nil? (:close-held (get observed (:id w)))))
          [{:kind :close :census (select-keys (drain/newest-census w) [:seq :remaining :at])}])
        (when-let [lapsed (:lapsed-from (drain/autonomy w))]
          [{:kind :autonomy :lapsed-from lapsed :claim (:seq (drain/claim-approval w))}])))))

(defn- next-move
  "Who owes the drain's next move, read from the value alone: nobody once the drain is closed, else
   the owner of the first row that holds — (1) the person while :needs holds an item; (2) what stands before any slice's own
   progress: the coordinator while its conductor works, the person while the core holds a question on the drain
   (its :waits at :blocked — one its ledger records is in :needs), wherever the drain stands, the
   coordinator while it owes a claim or a recipe, a misfit is
   open, the newest reading holds an unbound instance, a slice is ready to clear, its waiting claim
   is not on main or the last poll of its census failed, and nido while main could not be read for
   that claim, while it closes the drain or lands a slice in flight; where the exit holds and
   findings keep the drain from closing (:close-held), the coordinator, whose they are to settle; (3) the slices in flight, but
   those between phases; (4) nido awaiting the first census
   under the recipe; (5) nido awaiting the start of the plan the source would start; (6) the
   coordinator, naming the instances moved out of every batch and still due when there are any;
   (7) the person, while a slice is between phases and no due instance is left to plan, for the gate
   that opens its next; (8) else the coordinator."
  [{:keys [ws-id closed? needs claim position slices misfits poll next-start readings version observed moved-out census residue]}]
  (let [conductor (get observed ws-id)
        flying    (filter #(and (in-flight? %) (not (between-phases? %))) slices)
        paused    (filter between-phases? slices)
        ready     (filter #(= :ready-to-clear (:column %)) slices)
        nidos     (filter #(= :nido (:lands %)) flying)]
    (cond
      closed?
      {:owner :nobody :why "the drain is closed"}

      (seq needs)
      {:owner :person :why (str (count needs) " decision" (when (< 1 (count needs)) "s") " owed you")}

      (or (= :active (:engagement conductor)) (:doing conductor))
      {:owner :coordinator :why "the coordinator is working"}
      (= :blocked (:at (:waits conductor)))
      {:owner :person :why "a question on the drain waits for your answer"}
      (= :claim-owed position)
      {:owner :coordinator :why "the coordinator envisions the drain's claim"}
      (= :claim-proposed position)
      (if (= :unread (:standing claim))
        {:owner :nido :why "nido could not read main, where the drain's claim lands"}
        {:owner :coordinator :why "the drain's claim is not on main yet"})
      (= :drain-chartered position)
      {:owner :coordinator :why "the coordinator proposes a recipe"}
      (seq (remove :answer misfits))
      {:owner :coordinator :why "the coordinator answers an open misfit"}
      (seq (:unbound census))
      {:owner :coordinator
       :why (str "unbound — left the claim's role while holding: " (str/join ", " (:unbound census))
                 "; the drain cannot exit until the coordinator restates the role or disputes them")}
      (seq ready)
      {:owner :coordinator :why (str "the coordinator clears " (str/join ", " (map :ws-id ready)))}
      (:failed (:outcome poll))
      {:owner :coordinator :why (str "the last census could not be read ("
                                     (name (:failed (:outcome poll))) ")")}

      (and (#{:drain-exhausted :drain-closing} position) (:close-held conductor))
      {:owner :coordinator :why (:close-held conductor)}

      (= :drain-closing position)
      {:owner :nido :why "nido closes the drain: every instance of its claim is live or exempt"}

      (seq nidos)
      {:owner :nido :why (str "nido lands " (str/join ", " (map :ws-id nidos)))}

      (seq flying)
      {:owner :slice :why (str (count flying) " slice" (when (< 1 (count flying)) "s") " in flight")
       :slices (mapv #(select-keys % [:ws-id :column :doing]) flying)}

      (not-any? #(= version (:recipe %)) readings)
      {:owner :nido :why "nido takes the first census under the recipe"}

      next-start
      {:owner :nido :why (str "nido starts a slice from plan #" (:seq next-start))}

      (seq moved-out)
      {:owner :coordinator
       :why (str "moved out of every batch and still due: " (str/join ", " moved-out)
                 " — the drain cannot exit while they are; the coordinator plans them, or the claim stops asking it of them")}

      (and (seq paused) (empty? residue))
      {:owner :person :why (str "the next phase of " (str/join ", " (map :ws-id paused)) " waits for you to assert its gate")}

      :else
      {:owner :coordinator :why "no plan would start: the coordinator plans the next slice"})))

;; ── the ledger in order ─────────────────────────────────────────────────────

(defn- entries
  "Every entry on the drain's ledger in the order it was appended: when, who wrote it, its kind,
   and what it says."
  [project w]
  (vec (for [{n :seq :keys [kind at]} (:entries w)
             :let [e (ws/entry-at-seq project (:id w) n)]]
         {:seq n :at at :kind kind :by (:by e)
          :summary (or (try (report/report-title e) (catch Throwable _ nil))
                       (:summary e) (:title e))})))

;; ── the value ───────────────────────────────────────────────────────────────

(defn- step
  "The drain's phase step: :closed once its ledger is closed, otherwise by drain-standing."
  [w]
  (if (ws/closure w)
    :closed
    (case (drain/drain-standing w)
      :claim-owed      :claim
      :claim-proposed  :claim
      :drain-chartered :chartered
      :awaiting-census :recipe-approved
      :draining        :draining
      :drain-exhausted :exhausted)))

(defn- recipes-of
  "Every version of the drain's recipe, oldest first, each with the reason of the proposal it
   approved and its line diff against the version before."
  [w]
  (let [rs     (drain/recipes w)
        reason (into {} (map (juxt :seq :reason)) (drain/proposals w))]
    (vec (map-indexed
          (fn [i r]
            {:seq (:seq r) :at (:at r) :proposal (:proposal r) :reason (reason (:proposal r))
             :recipe (:recipe r)
             :diff (recipe-diff (when (pos? i) (:recipe (nth rs (dec i)))) (:recipe r))})
          rs))))

(defn- drain*
  [project drain-id observed landing]
  (let [w (ws/read-ws project drain-id)]
    (when (and w (drain/drain? w))
      (let [version   (drain/version w)
            recipe    (:recipe (drain/recipe w))
            plans     (mapv #(assoc % :instances (drain/batch-held w %)) (drain/plans w))
            planned   (mapcat :instances (drain/plans w))
            by-seq    (into {} (map (juxt :seq identity)) plans)
            slices    (mapv #(let [s (slice-of project w by-seq observed %)]
                                   (assoc s :checks (slice-checks s (gates-of project w (:version s)))))
                                (drain/slices w))
            census    (drain/newest-census w)
            all       (drain/censuses w)
            current   (filterv #(= version (:recipe %)) all)
            moved     (drain/moved-to w)
            recipes   (recipes-of w)
            proposals (mapv (fn [p]
                              (cond-> (select-keys p [:seq :reason :at :recipe :standing :rejection])
                                (= :pending (:standing p)) (assoc :diff (recipe-diff recipe (:recipe p)))))
                            (drain/proposals w))
            claim     (waiting-claim w landing)
            escs      (escalations project w slices)
            ;; the newest reading under any recipe: a recipe approved since is method, and until it
            ;; is read under, the last reading still says what is due
            newest    (last all)
            inst-list (instances newest plans planned slices moved)
            value     {:project     (name project)
                       :ws-id       drain-id
                       :charter     (select-keys (drain/charter w) [:exit :established-by :at])
                       :closed?     (some? (ws/closure w))
                       :mode        (drain/autonomy w)
                       :position    (drain/drain-position project w)
                       :steps       {:current (step w)}
                       :version     version
                       :recipe      recipe
                       :recipes     recipes
                       :proposals   proposals
                       :census      (some-> census (select-keys [:seq :remaining :bound :due :generics :groups :exempt :unbound :absent :laws :at]))
                       :readings    (mapv (fn [c] {:seq (:seq c) :at (:at c) :remaining (:remaining c)
                                                   :recipe (:recipe c)
                                                   :exempt (when (contains? c :exempt) (count (:exempt c)))})
                                          all)
                       :start       (some-> (first current) (select-keys [:seq :at :remaining]))
                       :progress    (progress census current
                                              (mapcat :instances (filter in-flight? slices))
                                              (mapcat :instances (filter #(= :open (:state %)) plans)))
                       :poll        (source-drain/last-poll project drain-id)
                       :next-start  (some-> (source-drain/next-start project w nil)
                                            (select-keys [:seq :instances :rests-on :start]))
                       :marks       (vec (sort-by :at
                                                  (concat
                                                   (for [r recipes] {:kind :recipe :at (:at r) :seq (:seq r)})
                                                   (for [s slices :when (:landed-at s)]
                                                     {:kind :landing :at (:landed-at s) :ws-id (:ws-id s)}))))
                       :plans       (mapv #(select-keys % [:seq :instances :rests-on :start :state :slice :note]) plans)
                       :slices      slices
                       :instances   inst-list
                       :tally       (tally inst-list)
                       :misfits     (mapv #(select-keys % [:seq :slice :instance :note :answer]) (drain/misfits w))
                       :residue     (mapv #(cond-> {:instance %} (moved %) (assoc :moved (moved %)))
                                          (drain/unbatched project w newest))
                       :moved-out   (drain/moved-out-due w)
                       :escalations escs
                       :claim       claim
                       :needs       (needs project w claim escs (filter #(= :pending (:standing %)) proposals)
                                           slices observed)
                       :observed    observed
                       :entries     (entries project w)}]
        (assoc value :next (next-move value))))))

(defn ^{:malli/schema [:function [:=> [:cat :project/id :workstream/id] :any]
                       [:=> [:cat :project/id :workstream/id :Observed] :any]
                       [:=> [:cat :project/id :workstream/id :Observed :Landings] :any]]}
  drain
  "Drain `drain-id` of `project` as its page shows it, with `observed` — what runs on the drain
   and on each of its slices, keyed by ws-id — and `landings` — where its waiting claim stands — as
   the work plane read them; nil when it is no drain."
  ([project drain-id] (drain project drain-id {}))
  ([project drain-id observed] (drain project drain-id observed {}))
  ([project drain-id observed landings]
   (drain* project drain-id (or observed {}) (get landings drain-id))))

(defn ^{:malli/schema [:function [:=> [:cat :project/id] :any] [:=> [:cat :project/id :Observed] :any]
                       [:=> [:cat :project/id :Observed :Landings] :any]]}
  drains
  "Every open drain of `project`, as `drain` reads it, with `observed` and `landings`."
  ([project] (drains project {}))
  ([project observed] (drains project observed {}))
  ([project observed landings]
   (into [] (keep #(drain project % observed landings)) (source-drain/open-drains project))))
