(ns nido.coordinator.view.landings
  "How a project's landings went over a window, read from its workstreams' typed :landing and
   :merged entries and the core's AccountingRows. Writes nothing.

   An attempt is one :landing entry saying how a preparation or a landing ended, with what each part
   of it took (`nido.core.landing`'s LandingOutcome :ms) — or, where nothing timed it, before the
   queue or on a project that lands through pull requests, a refused or ejected :landing entry, or
   the :merged entry of a landing no :landing entry names. One without times counts among the
   attempts and adds no minutes.

   Minutes everywhere, the unit the `baseline` was measured in."
  (:require [nido.coordinator.record.accounting :as accounting]
            [nido.coordinator.record.entry :as entry]
            [nido.coordinator.record.workstream :as cws]))

(defn- at-ms [entry] (try (.toEpochMilli (java.time.Instant/parse (str (:at entry)))) (catch Exception _ nil)))

(defn- minutes [ms] (/ (Math/round (/ (double ms) 6000.0)) 10.0))

(defn- attempts-of
  "The attempts among one workstream's `landings` (:landing entries) and `merges` (:merged ones),
   all recorded in one window: a :merged counts as an attempt unless a :landed entry of that window
   names its commit, so no entry outside the window decides what the window holds."
  [landings merges]
  (let [landed (into #{} (comp (filter #(= :landed (:step %))) (map :commit)) landings)]
    (concat (filter #(or (:ms %) (#{:refused :ejected} (:step %))) landings)
            (for [m merges :when (not (contains? landed (:commit m)))]
              (assoc m :step :landed)))))

(defn- attempts
  "Every landing attempt recorded on a workstream of `project` in [from, to), oldest first, each the
   entry with its :ws and :at-ms. A workstream discarded since keeps what it recorded."
  [project from to]
  (let [within? (fn [e] (when-let [t (at-ms e)] (and (<= from t) (< t to))))]
    (->> (for [w (cws/project-records project {:discarded? true})
               :when (some #(and (#{:landing :merged} (:kind %)) (within? %)) (:entries w))
               e (attempts-of (filter within? (entry/parsed-of w :landing))
                              (filter within? (entry/parsed-of w :merged)))]
           (assoc e :ws (:id w) :at-ms (at-ms e)))
         (sort-by :at-ms)
         vec)))

(defn- result
  "Which row of the figures an attempt counts under — the ones the baseline states."
  [{:keys [step cause]}]
  (case step
    :landed        :pushed
    :refused       (case cause
                     (:check-refused :claim-refuted :claim-unjudged) :check-refused
                     :tests-red :red
                     :conflict  :conflict
                     :other)
    :prepare-again :prepared-again
    :interrupted   :interrupted
    :other))

(defn- quantile
  "The value at share `q` of `xs`, by nearest rank, or nil of none."
  [q xs]
  (when (seq xs)
    (nth (vec (sort xs)) (max 0 (dec (long (Math/ceil (* q (count xs)))))))))

(defn- median
  "The middle value of non-empty `xs`, or the mean of the two middle ones when their count is even."
  [xs]
  (let [v (vec (sort xs))
        n (count v)]
    (/ (+ (nth v (quot (dec n) 2)) (nth v (quot n 2))) 2)))

(defn- spread [mss]
  (when (seq mss) {:median (minutes (median mss)) :p90 (minutes (quantile 0.9 mss))}))

(def ^:private parts
  "What a pushed landing's minutes are split into, each from the parts an attempt times."
  {:whole-run   [:prepare :lane]
   :checks      [:checks :judging :recheck]
   :suite       [:suite :rerun]
   :after-suite [:after-suite :record]
   :slot-wait   [:slot]
   :preparation [:prepare]
   :in-the-lane [:lane]
   :since-land  [:since-land]})

(defn- part-ms
  "What `part` took of an attempt's `ms`, or nil when it timed none of it."
  [ms part]
  (when-let [vs (seq (keep ms (parts part)))] (reduce + vs)))

;; the JobTypes `nido.core.domain/type-exclusives` has request the merge lane
(def ^:private lane-types #{:landing :core-upgrade :landing-settle})

(defn- lane-rows
  "How long the merge lane was held in [from, to) by each JobType that takes it, off the core's
   AccountingRows — a Job holds the lane while it is admitted, its row's :running-ms: {:landing ms
   :core-upgrade ms :landing-settle ms}, with :held each landing Job's own, by [its stream's key, its id] — a Job's id
   is unique within its stream alone — and :upgrades every upgrade
   that went through in the window, oldest first, each {:ended-at :ms}; no row from outside it is read;
   or {:unreadable why}. A run that only settled an unanswered push by hand is a :landing-settle
   Job, so it is among the minutes and never among the upgrades."
  [project from to]
  (let [r (accounting/rows from to)]
    (if (:unreadable r)
      r
      (reduce (fn [m {:keys [row ended-at] :as fact}]
                (let [held (long (or (:running-ms row) 0))]
                  (cond-> m
                    (lane-types (:type row)) (update (:type row) + held)
                    (and (= :landing (:type row)) (:job row)) (assoc-in [:held [(:ws fact) (:job row)]] held)
                    (and (= :core-upgrade (:type row)) (= :succeeded (:outcome row)))
                    (update :upgrades conj {:ended-at ended-at :ms held}))))
              (assoc (zipmap lane-types (repeat 0)) :held {} :upgrades [])
              (sort-by :ended-at (:rows r))))))

(defn- its-upgrade
  "The one of `upgrades` that put the services onto pushed landing `e`, or nil. An upgrade pays for
   every landing owed as it runs, and upgrades run one at a time. The entry may be written long after
   main took the push, by a later attempt: where it says an upgrade had paid by then (:since-paid),
   that is the one under way at that moment; else it is the first to end after the entry, less one
   that was already running as main took the push (:since-taken), which had read what is owed."
  [upgrades {:keys [at-ms] {:keys [since-taken since-paid]} :ms}]
  (let [started  #(- (:ended-at %) (:ms %))
        ended-by (fn [t] (filter #(>= (:ended-at %) t) upgrades))]
    (if since-paid
      (let [paid (- at-ms since-paid)]
        (first (filter #(<= (started %) paid) (ended-by paid))))
      (first (cond->> (ended-by at-ms)
               since-taken (filter #(>= (started %) (- at-ms since-taken))))))))

(defn- after-suite-ms
  "What followed the suite of pushed landing `e` — its push, its recording and the upgrade that put
   the services onto it (`its-upgrade`) — as the baseline measured it, the waits between them left
   out; or nil when nothing timed it or no upgrade onto it went through in the window."
  [upgrades {:keys [ms] :as e}]
  (let [own     (part-ms ms :after-suite)
        upgrade (its-upgrade upgrades e)]
    (when (and own upgrade) (+ own (:ms upgrade)))))

(defn ^{:malli/schema [:=> [:cat :project/id :int :int] :map]}
  figures
  "How `project`'s landings went in [from, to), epoch milliseconds:
     :attempts      how many ended, by result
     :causes        why those that did not land did not, by cause
     :lane-minutes  the merge-lane minutes held for each result, for :upgrade, and for :settle, the
                    runs that only read main for a push by hand nobody answered for; and
                    :conflict-and-interrupted, those two together, as the baseline measured them
     :lane-share    the share of the window the lane was held, when the core's rows could be read
     :lane-lost     the share of the lane's landing minutes that went to attempts that did not land
     :pushed        {:median :p90} minutes of a pushed landing, by part. :after-suite is its push,
                    its recording and the upgrade onto it, as the baseline's is, over the landings
                    whose upgrade went through in the window; an upgrade paid for several at once counts for each
     :flaky         how many landings went through on a test's rerun"
  [project from to]
  (let [es      (attempts project from to)
        by      (group-by result es)
        rows    (lane-rows project from to)
        ;; An attempt of the lane held it for what its landing Job's AccountingRow says it was
        ;; admitted — a Job that ended saying nothing included, its :interrupted entry naming the Job;
        ;; one whose Job no row names, for what it timed: the landing records what main took before
        ;; its Job lets go of the lane.
        held-of (fn [e] (or (get-in rows [:held [(str (name project) "/" (:ws e)) (:job e)]])
                            (reduce + 0 (keep (:ms e) [:lane :record]))))
        lane-of (fn [es] (reduce + 0 (map held-of (filter #(= :land (:during %)) es))))
        lane    (update-vals by lane-of)
        lost    (reduce + 0 (vals (dissoc lane :pushed)))
        total   (+ lost (:pushed lane 0))
        pushed  (filter :ms (:pushed by))]
    (cond-> {:attempts     (update-vals by count)
             :causes       (frequencies (keep :cause es))
             :lane-minutes (cond-> (assoc (update-vals lane minutes)
                                          :conflict-and-interrupted
                                          (minutes (+ (:conflict lane 0) (:interrupted lane 0))))
                             (not (:unreadable rows)) (assoc :upgrade (minutes (:core-upgrade rows))
                                                             :settle  (minutes (:landing-settle rows))))
             :lane-lost    (when (pos? total) (/ (Math/round (* 100.0 (/ lost total))) 100.0))
             :pushed       (into {} (for [part (keys parts)
                                          :let [s (spread (keep (if (= :after-suite part)
                                                          #(after-suite-ms (:upgrades rows) %)
                                                          #(part-ms (:ms %) part))
                                                        pushed))]
                                          :when s]
                                      [part s]))
             :flaky        (count (filter (comp seq :flaky) (:pushed by)))}
      (and (not (:unreadable rows)) (< from to))
      (assoc :lane-share (/ (Math/round (* 100.0 (/ (reduce + (map rows lane-types)) (double (- to from)))))
                            100.0)))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  baseline
  "The figures of the landings before the queue, about 2026-12-10 to 2026-12-20, as entry 4 of
   ws-20261220-a21f2d's ledger states them, in `figures`' own shape. :conflict's lane minutes are
   the two rows the entry gives together, conflicts and interruptions."
  []
  {:attempts     {:pushed 48 :check-refused 52 :red 35 :conflict 3 :interrupted 9}
   :lane-minutes {:pushed 673.0 :check-refused 650.0 :red 321.0 :conflict-and-interrupted 90.0}
   :lane-lost    0.61
   :pushed       {:whole-run   {:median 11.3 :p90 24.5}
                  :checks      {:median 3.5 :p90 11.6}
                  :suite       {:median 5.3 :p90 8.4}
                  :after-suite {:median 4.0 :p90 7.7}}})

(defn ^{:malli/schema [:=> [:cat :project/id :int] [:vector :map]]}
  flaky
  "The tests that passed only when run again on `project`'s landings since `since` (epoch ms), the
   most recently seen first: {:test \"ns/test\" :landings [{:ws :commit :at} …]}, newest landing
   first."
  [project since]
  (->> (for [e (attempts project since Long/MAX_VALUE)
             {:keys [ns test]} (:flaky e)]
         [(str ns "/" test) (select-keys e [:ws :commit :at])])
       (group-by first)
       (map (fn [[t ls]] {:test t :landings (vec (reverse (map second ls)))}))
       (sort-by (comp str :at first :landings) #(compare %2 %1))
       vec))
