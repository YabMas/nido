(ns nido.coordinator.view.drains
  "Each open drain as its surfaces show it: what it is for, where it stands, what is in flight,
   what it owes the person and who owes its next move. Pure read model — NO WRITES.

   HIDES how a drain's records, its slices' ledgers, the core's units, the census source's last
   poll and what runs (handed in, never read) are combined: each slice's board column, the
   progress figures and their base, each site's status and the tally of them, the decisions owed
   the person and the next move. It reads positions through record-drain, never deriving one
   itself, and reads no core, pipeline or activity.

   Its interface is one value per open drain: :project, :ws-id, :charter, :closed?, :position,
   :steps (the drain's phase steps: {:current step}), :version, :recipe, :recipes (every version,
   its reason and its diff against the one before), :proposals (each with how it stands, a pending
   one with its diff against the current recipe), :census (newest, with :groups and :exempt),
   :readings (every reading, each :seq :at :remaining :recipe :exempt — its exempt-site count, nil
   where it reported none), :start, :progress (:remaining :start :drained :rise :in-flight
   :untouched :exempt — :not-reported where the newest reading reported none — :since-previous
   :since-start :rose?), :poll (the source's last read), :next-start (the plan the source would
   start now, or nil), :marks (landings and recipe changes, by time), :plans, :slices (each :ws-id
   :plan :sites :rests-on :position :column :landing? :landed-at :pr :review :version :unlandable
   :cleared? :residue :misfits :doing :checks), :sites (each :site :area :n :status :by, and :why where its
   status is :exempt), :tally (sites per status, and :total), :misfits (every one, open or
   answered), :residue (each with its slice and whether it is open), :escalations, :needs (the
   decisions owed the person, each a Need), :next (:owner :why :slices), :entries (the drain's
   ledger, oldest first), :mode (record-drain's `autonomy`: :mode, and :version or :lapsed-from)."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.coordinator.source.drain :as source-drain]))

(def Observed
  "What runs on a drain and on each of its slices, keyed by ws-id: for each, the Activity
   view-activity's of answered over that workstream's observation in the work plane, trusted as
   given. A workstream absent from it has nothing running."
  [:map-of :string [:map [:engagement :keyword]]])

(def Need
  "One decision a drain owes the person, tagged by :kind, each kind carrying what deciding it
   needs: an escalation its workstream and every question it asks, each with its context,
   recommendation and full options; a proposal its seq, reason, lines
   added and removed per recipe field, and its diff; a landing its slice, checks, sites, PR (nil
   where the slice's ledger records none) and the residue its clearance leaves; a close the
   census at zero and the uncovered residue; a lapsed autonomy the version it lapsed from and the
   current one."
  [:multi {:dispatch :kind}
   [:escalation [:map [:kind [:= :escalation]] [:ws-id :string] [:questions [:vector :map]]]]
   [:proposal   [:map [:kind [:= :proposal]] [:seq :int] [:reason :any] [:counts :any] [:diff :any]]]
   [:land       [:map [:kind [:= :land]] [:ws-id :string] [:checks :map] [:sites :any]
                 [:pr [:maybe :string]] [:residue :any]]]
   [:close      [:map [:kind [:= :close]] [:census :any] [:residue :any]]]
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

(defn- landed-at
  "When slice ledger `sw` recorded its landing — its first :merged, else its close done — or nil."
  [sw]
  (or (:at (first (filter #(= :merged (:kind %)) (:entries sw))))
      (let [c (ws/closure sw)] (when (= :done (:outcome c)) (:at c)))))

(defn- pr-of
  "The PR slice ledger `sw` records: its newest :pr-opened's url, else a :github ref's, or nil."
  [project sw]
  (or (some->> (filter #(= :pr-opened (:kind %)) (:entries sw)) last :seq
               (ws/entry-at-seq project (:id sw)) :url not-empty)
      (some #(when (= :github (:adapter %)) (not-empty (:url %))) (:external-refs sw))))

(defn- review-of
  "Slice ledger `sw`'s newest review under recipe version `v` — {:status :findings-remaining
   :remaining-parked :passed?} — or nil when none cites it."
  [project sw v]
  (when-let [r (->> (filter #(= :review (:kind %)) (:entries sw))
                    (keep #(ws/entry-at-seq project (:id sw) (:seq %)))
                    (filter #(= v (get-in % [:recipe :seq])))
                    last)]
    {:status             (:status r)
     :findings-remaining (:findings-remaining r 0)
     :remaining-parked   (:remaining-parked r 0)
     :passed?            (boolean (#{:clean :converged} (:status r)))}))

(defn- column
  "A slice's board column from its slice-position, whether its landing is under way
   (record-drain's `landing-grants`), and whether it stands landed or closed: the first that holds
   of :landed, :closed (closed without landing), :landing, :awaiting-land (cleared — the person's
   or nido's to land), :ready-to-clear (reviewed), :in-review (implemented), :building."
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

(defn- slice-of
  "Slice `s` of drain `w` as the page shows it."
  [project w plans-by-seq observed {:keys [ws-id plan] :as s}]
  (let [sw       (ws/read-ws project ws-id)
        landed?  (source-drain/landed? project ws-id)
        closed?  (boolean (and sw (not landed?) (ws/closure sw)))
        landing? (:under-way? (drain/landing-grants project w ws-id))
        position (when sw (drain/slice-position project sw))
        version  (when sw (drain/slice-version sw))
        p        (plans-by-seq plan)
        left     (filterv #(= ws-id (:slice %)) (drain/residue w))]
    (merge s
           {:sites      (vec (:sites p))
            :rests-on   (vec (:rests-on p))
            :position   position
            :column     (column {:landed? landed? :closed? closed? :landing? landing? :position position})
            :landing?   landing?
            :landed-at  (when sw (landed-at sw))
            :pr         (when sw (pr-of project sw))
            :version    version
            :review     (when sw (review-of project sw version))
            :unlandable (when (and sw (not landed?) (not closed?)) (ws/slice-unlandable project sw))
            :cleared?   (drain/cleared? w ws-id)
            :residue    (mapv #(select-keys % [:seq :site :disposition]) left)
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

;; ── progress and sites ──────────────────────────────────────────────────────

(defn- area
  "A site's area: the first two dot-separated segments of its name, for display only."
  [site]
  (str/join "." (take 2 (str/split (str site) #"\."))))

(defn- counts-of
  "The newest reading's count per site: its groups, by name."
  [census]
  (into {} (map (juxt :group :n)) (:groups census)))

(defn- progress
  "The drain's progress under its current recipe from `readings` (oldest first, current recipe
   only), the newest reading `census`, and the sites `in-flight-sites` and `planned-sites`: start
   is the first reading, and covered sums each site a slice in flight or an open plan names once."
  [census readings in-flight-sites planned-sites]
  (when census
    (let [start     (:remaining (first readings))
          remaining (:remaining census)
          prev      (:remaining (last (butlast readings)))
          n         (counts-of census)
          sum       #(reduce + 0 (map (fn [s] (get n s 0)) %))
          covered   (sum (distinct (concat in-flight-sites planned-sites)))]
      {:remaining      remaining
       :start          start
       :drained        (max 0 (- start remaining))
       :rise           (max 0 (- remaining start))
       :in-flight      (sum (distinct in-flight-sites))
       :untouched      (max 0 (- remaining covered))
       :exempt         (if (contains? census :exempt) (count (:exempt census)) :not-reported)
       :since-previous (when prev (- remaining prev))
       :since-start    (- remaining start)
       :rose?          (boolean (and prev (> remaining prev)))})))

(def ^:private statuses
  "Every site status, in the order a site takes the first that holds."
  [:exempt :residue :in-slice :landed :planned :untouched])

(defn- sites
  "Every site the drain knows — the newest reading's groups, its exempt list, every plan's sites
   and every residue item's — each once, with its count in the newest reading, its area, the first
   status that holds, and what names it. An exemption is read only off the newest reading, residue
   only off the residue records no landed slice covers; a closed slice covers no site."
  [census plans slices residue uncovered]
  (let [n         (counts-of census)
        exempt    (into {} (map (juxt :site :why)) (:exempt census))
        open      (filter #(= :open (:state %)) plans)
        in-flight (filter in-flight? slices)
        landed    (filter #(= :landed (:column %)) slices)
        has       (fn [xs site] (filter #(some #{site} (:sites %)) xs))
        resid     (set (map :site uncovered))
        all       (distinct (concat (map :group (:groups census)) (map :site (:exempt census))
                                    (mapcat :sites plans) (map :site residue)))]
    (vec
     (for [site all
           :let [status (cond
                          (contains? exempt site)    :exempt
                          (resid site)               :residue
                          (seq (has in-flight site)) :in-slice
                          (seq (has landed site))    :landed
                          (seq (has open site))      :planned
                          :else                      :untouched)]]
       (cond-> {:site   site
                :area   (area site)
                :n      (get n site 0)
                :status status
                :by     {:plans   (mapv :seq (has plans site))
                         :slices  (mapv :ws-id (remove #(= :closed (:column %)) (has slices site)))
                         :residue (mapv :seq (filter #(= site (:site %)) residue))}}
         (= :exempt status) (assoc :why (exempt site)))))))

(defn- tally
  "The sites counted by status, each once, with :total — and :exempt :not-reported while the
   newest reading reports no exempt list."
  [census site-list]
  (let [f (frequencies (map :status site-list))]
    (cond-> (assoc (into {} (map (fn [s] [s (get f s 0)])) statuses) :total (count site-list))
      (not (contains? census :exempt)) (assoc :exempt :not-reported))))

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
  "Slice `s`'s Land card: its checks (`slice-checks`), its sites, PR and the residue its clearance
   leaves."
  [s]
  {:kind    :land
   :ws-id   (:ws-id s)
   :checks  (:checks s)
   :sites   (:sites s)
   :pr      (:pr s)
   :residue (vec (:residue s))})

(defn- gates-of
  "The ready gates of recipe version `v` on drain ledger `w`."
  [project w v]
  (when v (vec (get-in (ws/entry-at-seq project (:id w) v) [:recipe :ready-gates]))))

(defn- needs
  "The decisions drain `w` owes the person: its open escalations, its pending proposals, each
   cleared slice slice-unlandable admits that record-drain places as the person's move
   (:slice-cleared — never one whose landing is under way, nor one nido lands on an autonomous
   drain), its close while its position is :drain-exhausted — never while a proposal is pending,
   which places it at :recipe-proposed, nor on an autonomous drain whose exit holds, which nido
   closes at :drain-closing — and, on a
   drain whose autonomy lapsed with a newer recipe, the offer to run autonomously under the
   current version. None once the drain is closed: a closed drain owes no decision."
  [project w escs pending slices uncovered]
  (if (ws/closure w)
   []
   (vec (concat
        (for [e escs] (merge {:kind :escalation} e))
        (for [p pending]
          {:kind :proposal :seq (:seq p) :reason (:reason p) :at (:at p)
           :counts (diff-counts (:diff p)) :diff (:diff p)})
        (for [s slices :when (and (= :slice-cleared (:position s)) (= :awaiting-land (:column s))
                                  (nil? (:unlandable s)))]
          (land-need s))
        (when (= :drain-exhausted (drain/drain-position project w))
          [{:kind :close :census (select-keys (drain/newest-census w) [:seq :remaining :at])
            :residue (mapv #(select-keys % [:seq :site :disposition]) uncovered)}])
        (when-let [lapsed (:lapsed-from (drain/autonomy w))]
          [{:kind :autonomy :lapsed-from lapsed :claim (:seq (drain/claim-approval w))}])))))

(defn- next-move
  "Who owes the drain's next move, read from the value alone: the owner of the first row that
   holds — (1) the person while :needs holds an item; (2) the coordinator while its conductor
   works, it is chartered, a misfit is open, a slice is ready to clear or the last poll of its
   census failed; nido while it is an autonomous drain at :drain-closing, or a slice of it is at
   :slice-autonomous; (3) the slices in flight; (4) nido awaiting the first census under the recipe;
   (5) nido awaiting the start of the plan the source would start; (6) else the coordinator."
  [{:keys [ws-id needs position slices misfits poll next-start readings version observed]}]
  (let [conductor (get observed ws-id)
        flying    (filter in-flight? slices)
        ready     (filter #(= :ready-to-clear (:column %)) slices)]
    (cond
      (seq needs)
      {:owner :person :why (str (count needs) " decision" (when (< 1 (count needs)) "s") " owed you")}

      (or (= :active (:engagement conductor)) (:doing conductor))
      {:owner :coordinator :why "the coordinator is working"}
      (= :claim-owed position)
      {:owner :coordinator :why "the coordinator envisions the drain's claim"}
      (= :claim-proposed position)
      {:owner :person :why "the drain's claim awaits your approval as design"}
      (= :drain-chartered position)
      {:owner :coordinator :why "the coordinator proposes a recipe"}
      (seq (remove :answer misfits))
      {:owner :coordinator :why "the coordinator answers an open misfit"}
      (seq ready)
      {:owner :coordinator :why (str "the coordinator clears " (str/join ", " (map :ws-id ready)))}
      (:failed (:outcome poll))
      {:owner :coordinator :why (str "the last census could not be read ("
                                     (name (:failed (:outcome poll))) ")")}

      (= :drain-closing position)
      {:owner :nido :why "nido closes the drain once every residue item is covered by a landed slice"}

      (seq (filter #(= :slice-autonomous (:position %)) slices))
      {:owner :nido :why (str "nido lands "
                              (str/join ", " (map :ws-id (filter #(= :slice-autonomous (:position %)) slices))))}

      (seq flying)
      {:owner :slice :why (str (count flying) " slice" (when (< 1 (count flying)) "s") " in flight")
       :slices (mapv #(select-keys % [:ws-id :column :doing]) flying)}

      (not-any? #(= version (:recipe %)) readings)
      {:owner :nido :why "nido takes the first census under the recipe"}

      next-start
      {:owner :nido :why (str "nido starts a slice from plan #" (:seq next-start))}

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
  [project drain-id observed]
  (let [w (ws/read-ws project drain-id)]
    (when (and w (drain/drain? w))
      (let [version   (drain/version w)
            recipe    (:recipe (drain/recipe w))
            plans     (drain/plans w)
            by-seq    (into {} (map (juxt :seq identity)) plans)
            slices    (mapv #(let [s (slice-of project w by-seq observed %)]
                                   (assoc s :checks (slice-checks s (gates-of project w (:version s)))))
                                (drain/slices w))
            census    (drain/newest-census w)
            all       (drain/censuses w)
            current   (filterv #(= version (:recipe %)) all)
            residue   (drain/residue w)
            uncovered (drain/uncovered-residue w #(source-drain/landed? project %))
            recipes   (recipes-of w)
            proposals (mapv (fn [p]
                              (cond-> (select-keys p [:seq :reason :at :recipe :standing :rejection])
                                (= :pending (:standing p)) (assoc :diff (recipe-diff recipe (:recipe p)))))
                            (drain/proposals w))
            escs      (escalations project w slices)
            site-list (sites census plans slices residue uncovered)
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
                       :census      (some-> census (select-keys [:seq :remaining :groups :exempt :at]))
                       :readings    (mapv (fn [c] {:seq (:seq c) :at (:at c) :remaining (:remaining c)
                                                   :recipe (:recipe c)
                                                   :exempt (when (contains? c :exempt) (count (:exempt c)))})
                                          all)
                       :start       (some-> (first current) (select-keys [:seq :at :remaining]))
                       :progress    (progress census current
                                              (mapcat :sites (filter in-flight? slices))
                                              (mapcat :sites (filter #(= :open (:state %)) plans)))
                       :poll        (source-drain/last-poll project drain-id)
                       :next-start  (some-> (source-drain/next-start project w nil)
                                            (select-keys [:seq :sites :rests-on :start]))
                       :marks       (vec (sort-by :at
                                                  (concat
                                                   (for [r recipes] {:kind :recipe :at (:at r) :seq (:seq r)})
                                                   (for [s slices :when (:landed-at s)]
                                                     {:kind :landing :at (:landed-at s) :ws-id (:ws-id s)}))))
                       :plans       (mapv #(select-keys % [:seq :sites :rests-on :start :state :slice :note]) plans)
                       :slices      slices
                       :sites       site-list
                       :tally       (tally census site-list)
                       :misfits     (mapv #(select-keys % [:seq :slice :site :note :answer]) (drain/misfits w))
                       :residue     (let [open (set (map :seq uncovered))]
                                      (mapv #(assoc (select-keys % [:seq :site :disposition :slice])
                                                    :open? (contains? open (:seq %)))
                                            residue))
                       :escalations escs
                       :needs       (needs project w escs (filter #(= :pending (:standing %)) proposals)
                                           slices uncovered)
                       :observed    observed
                       :entries     (entries project w)}]
        (assoc value :next (next-move value))))))

(defn ^{:malli/schema [:function [:=> [:cat :project/id :workstream/id] :any]
                       [:=> [:cat :project/id :workstream/id :Observed] :any]]}
  drain
  "Drain `drain-id` of `project` as its page shows it, with `observed` — what runs on the drain
   and on each of its slices, keyed by ws-id — as the work plane read it; nil when it is no drain."
  ([project drain-id] (drain project drain-id {}))
  ([project drain-id observed] (drain* project drain-id (or observed {}))))

(defn ^{:malli/schema [:function [:=> [:cat :project/id] :any] [:=> [:cat :project/id :Observed] :any]]}
  drains
  "Every open drain of `project`, as `drain` reads it, with `observed`."
  ([project] (drains project {}))
  ([project observed]
   (into [] (keep #(drain project % observed)) (source-drain/open-drains project))))
