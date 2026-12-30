(ns nido.metrology.throughput
  "The host's throughput, a day at a time: how much work it finished, how long that work waited
   and ran, what the kernel killed, what started without admission, and how pressed the host was.

   A reading beside admission, never consulted by it: nothing that admits, orders or ends work
   reads this namespace. Best-effort: a figure its records cannot give is :unknown, never an error
   and never a guess.

   HIDES how a day's allocations are reconstructed from metrology's unit appearances and vanishings
   and admission's append-only log; how kernel kills are told apart from each unit's memory.events
   counters; how unadmitted processes are counted; and which outcomes it can and cannot tell.

   An allocation, before admission gives every start a cgroup of its own, is an admission whose
   unit — the scope its holder ran in — is a job's scope no other admission (outside the ones
   nested in it) names: that scope's life is the start's. Its end is the scope's vanishing, as the
   :fast passes saw it (to within one pass), and its outcome is read off its counters:

     a kill the scope's own memory.events counted   killed, at its own cap when the scope's own
                                                    limit was hit (`oom`), else outside it
     no kill counted, and its slice counted none     ended
       between the scope's last reading and its end
     anything else — a scope never read, a kill in   :unknown
       its slice that may have been its own, a
       start that shares its scope

   since a scope the kernel kills whole is collected before a pass can read it, and its kill is
   then only in its slice's counter."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.metrology.series :as series]
   [nido.metrology.store :as store]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.process :as proc]))

(def ^:private hour-ms 3600000)
(def ^:private day-ms (* 24 hour-ms))

(def ^:private reach-ms
  "How far past the day's edges the records are read: an allocation admitted the day before is
   still live in this one, and one admitted late in this one ends in the next. No start nido makes
   runs longer than a day."
  day-ms)

(def ^:private jobs-slice "nido-jobs.slice")

(def ^:private job-owner-kinds
  "The owners a scope was placed for in the jobs slice before every Job ran in an Enclosure: a
   core run, a headless agent, a fukan reading — read only from history metrology still holds."
  #{:run :agent :fukan})

(defn- job-scope?
  "Whether `unit` is a :job Enclosure — a Job's container, its class read back from its id by the
   Enclosure port — or a job scope an older release placed, read from its name."
  [unit]
  (boolean (and unit (or (= :job (enclosure/class-of (str unit)))
                         (proc/run-scope? unit)
                         (job-owner-kinds (:kind (proc/scope-owner unit)))))))


(defn- value
  "A point's or bucket's value: a raw point's :v, a bucket's :last."
  [x]
  (if (contains? x :count) (:last x) (:v x)))

(defn- increase
  "How much a counter's `points` (time order) rose: the sum of each step up, a step down read as a
   reset from zero. nil for no points."
  [points]
  (when (seq points)
    (reduce + 0 (for [[a b] (partition 2 1 points)
                      :let [va (double (value a)) vb (double (value b))]]
                  (if (< vb va) vb (- vb va))))))

(defn- quantiles [xs]
  (if (empty? xs)
    :unknown
    (let [s (series/window-stats xs)] {:p50 (:p50 s) :p95 (:p95 s) :n (:n s)})))

(defn- readings
  "Counter `points` with each bucket as the two readings it says it had, its first and its last, so a
   rise inside one — an hour, where that is the finest tier the store holds — is seen."
  [points]
  (mapcat (fn [x] (if (contains? x :first) [{:t (:t x) :v (:first x)} {:t (:t x) :v (:last x)}] [x])) points))

(defn- from-reading
  "Of `points`, in time order, those at `t` and after it, led by the newest before it where none is at it."
  [points t]
  (let [[b a] (split-with #(< (:t %) t) points)]
    (if (= t (:t (first a))) a (concat (take-last 1 b) a))))

(defn- outcome
  "What became of an allocation: {:outcome … :end ms}, its end where its scope was seen to vanish."
  [{:keys [unit at]} {:keys [lifecycle series now]}]
  (let [{:keys [appeared vanished]} (get lifecycle unit)
        vanish (first (filter #(>= % at) vanished))
        own    (fn [m] (get series [unit m nil]))
        kills  (own :unit/oom-kills)
        limit  (own :unit/oom-events)
        slice  (get series [jobs-slice :unit/oom-kills nil])]
    (cond
      (and (empty? appeared) (empty? vanished))
      {:outcome :unknown :why :never-read}

      ;; Still in the newest pass, unless longer than any start runs: then the collector stopped
      ;; watching it, and its end was never seen.
      (nil? vanish)
      (if (< (- now at) reach-ms) {:outcome :running} {:outcome :unknown :why :no-end-seen})

      (empty? kills)
      {:outcome :unknown :why :no-counters :end vanish}

      (pos? (double (value (last kills))))
      {:outcome (if (and (seq limit) (pos? (double (value (last limit)))))
                  :killed-at-cap
                  :killed-outside-cap)
       :end vanish}

      :else
      (let [last-read (:t (last kills))
            moved     (increase (filter #(<= (:t %) vanish) (from-reading (readings slice) last-read)))]
        (cond
          (empty? slice)  {:outcome :unknown :why :no-slice-counter :end vanish}
          (pos? (or moved 0)) {:outcome :unknown :why :slice-killed :end vanish}
          :else           {:outcome :ended :end vanish})))))

(defn- lifecycle
  "unit → {:appeared [ms…] :vanished [ms…]}, from the store's events."
  [events]
  (reduce (fn [m {:keys [at unit event]}]
            (update-in m [unit (if (= :appeared event) :appeared :vanished)] (fnil conj []) at))
          {} (sort-by :at events)))

(defn- owned-units
  "The units exactly one admission that is not nested names: those admissions are allocations."
  [admissions]
  (->> admissions
       (remove :nested?)
       (keep :unit)
       frequencies
       (keep (fn [[u n]] (when (= 1 n) u)))
       set))

(defn- overlap [a b from to] (max 0 (- (min b to) (max a from))))

(defn- little-of
  "Little's law over `allocs`, those whose span is known, for the day [from, to) read at `now`:
   mean allocations live inside the day (L), completions inside it per hour (λ) and the mean run of
   those completions (W), so L = λW can be checked; :unknown where no span is known."
  [allocs from to now]
  (let [spans (keep (fn [{:keys [at end outcome]}]
                      (cond end [at end]
                            (= :running outcome) [at now]))
                    allocs)
        done  (filter #(and (:end %) (<= from (:end %)) (< (:end %) to)) allocs)
        secs  (/ (- to from) 1000.0)]
    (if (empty? spans)
      :unknown
      (let [l      (/ (reduce + (map (fn [[a b]] (overlap a b from to)) spans)) (- to from) 1.0)
            lambda (/ (count done) secs)
            w      (when (seq done) (/ (reduce + (map #(/ (- (:end %) (:at %)) 1000.0) done)) (count done)))]
        {:allocations (count spans) :completed (count done)
         :l l :lambda-per-hour (* 3600 lambda) :w-s (or w :unknown)
         :lambda-w (if w (* lambda w) :unknown)}))))

(def ^:private services
  "nido's services, each of which starts processes of its own."
  [:core :intake :dashboard])

(defn- service-unit?
  "Whether `unit` is one of nido's services: the container of a service of one of `clutches`, named
   exactly, or the systemd unit an older release ran it as."
  [clutches unit]
  (or (contains? (set (for [c clutches, s services] (str "nido-" c "-" (name s)))) (str unit))
      (boolean (re-matches #"nido-.*\.service" (str unit)))))

(def ^:private stale-ms
  "How far from a census of anything a service's own nearest census may lie before the service went
   unlooked at: censuses are a minute apart, and an upgrade replaces a service in less."
  600000)

(defn- looked-at?
  "Whether the census `line` looked at `service` of `clutch`: one that names neither saw every
   process of its host."
  [line clutch service]
  (and (or (nil? (:clutch line)) (= clutch (:clutch line)))
       (or (nil? (:services line)) (some #{service} (:services line)))))

(defn- process-of
  "The key a census line's process is counted once under: its pid and start, in its container."
  [line p]
  [(:host line) (:pid p) (:started p)])

(defn- around-the-gate
  "What ran around the gate, from the day's `censuses`, for each service of each of `clutches` and
   of any other clutch a census names. A service's processes are `:unknown` where no census looked
   at it, or where one looked at anything over `stale-ms` from every one that looked at it — `:seen`
   is what was counted all the same; `:started-by-services` is their sum, `:unknown` while any is."
  [censuses clutches]
  (let [names (or (seq (distinct (concat clutches (keep :clutch censuses)))) ["legacy"])
        ats   (map :at censuses)
        rows  (vec (for [c names, s services
                         :let [mine   (filter #(looked-at? % c s) censuses)
                               at     (into (sorted-set) (map :at) mine)
                               near?  (fn [t] (some-> (first (subseq at >= (- t stale-ms))) (<= (+ t stale-ms))))
                               seen   (count (distinct (for [l mine, p (:started-by-services l) :when (= s (:service p))]
                                                         (process-of l p))))]]
                     {:clutch c :service s :censuses (count mine) :seen seen
                      :count (if (and (seq mine) (every? near? ats)) seen :unknown)}))
        jobs  (filter :jobs-slice censuses)
        ;; each process under the kind its first census named
        kinds (->> (for [l censuses, p (:started-by-services l)] [(process-of l p) (:kind p)])
                   (reduce (fn [m [k kind]] (if (contains? m k) m (assoc m k kind))) {})
                   vals frequencies (into (sorted-map)))]
    {:jobs-slice (if (empty? jobs)
                   :unknown
                   (->> (for [l jobs, j (:jobs-slice l)] (or (:enclosure j) (process-of l j))) distinct count))
     :started-by-services (if (some #(= :unknown (:count %)) rows)
                            :unknown
                            ;; a host's one census counts a process under one service of it, not of
                            ;; each clutch
                            (count (distinct (for [l censuses, p (:started-by-services l)] (process-of l p)))))
     :started-by-services-kinds kinds
     :services rows
     :censuses (count censuses)}))

(defn- reading
  "The reading of [from, to) from its records: `:admissions` (admission's log, from a day before
   `from`), `:events` (metrology's unit lifecycle, from a day before `from` to `now`), `:series`
   ({[unit metric label] points} of :unit/oom-kills, :unit/oom-events, :host/psi-memory-some-us
   and :host/psi-cpu-some-us over the same span), `:censuses` (admission's census lines in
   [from, to)), `:clutches` (the names of the machine's clutches) and `now`. A start that draws on a
   pool, a container's reservation, is no allocation and is left out: its unit is the one of the
   script that asked for it. Pure."
  [{:keys [from to now admissions events series censuses clutches]}]
  (let [admissions (remove :pool admissions)
        life     (lifecycle events)
        owned    (owned-units admissions)
        ctx      {:lifecycle life :series series :now now}
        allocs   (vec (for [a admissions
                            :when (and (not (:nested? a)) (contains? owned (:unit a)) (job-scope? (:unit a)))]
                        (merge a (outcome a ctx))))
        by-id    (into {} (map (juxt :id identity)) allocs)
        today    (filterv #(and (<= from (:at %)) (< (:at %) to)) admissions)
        rows     (for [[[kind class] as] (sort-by (comp str key) (group-by (juxt :kind #(or (:class %) :unknown)) today))
                       :let [os     (map #(or (by-id (:id %)) {:outcome :unknown :why :shares-its-unit}) as)
                             n      (fn [o] (count (filter #(= o (:outcome %)) os)))
                             runs   (keep #(when-let [e (:end %)] (/ (- e (:at %)) 1000.0)) os)]]
                   {:kind kind :class class
                    :admitted (count as)
                    :ended (n :ended) :killed-at-cap (n :killed-at-cap)
                    :killed-outside-cap (n :killed-outside-cap)
                    :running (n :running) :unknown (n :unknown)
                    :wait-s (quantiles (keep #(when (:arrival %) (/ (- (:at %) (:arrival %)) 1000.0)) as))
                    :run-s (quantiles runs)})
        ;; Little's law over every allocation whose span is known — the machine as a whole — and
        ;; per kind and class, each group of them, whenever it was admitted: one admitted the day
        ;; before that runs or ends in this one is counted under its own kind and class
        little   (little-of allocs from to now)
        by-kind  (vec (for [[[kind class] as] (sort-by (comp str key)
                                                       (group-by (juxt :kind #(or (:class %) :unknown)) allocs))
                            :let [l (little-of as from to now)]
                            :when (and (map? l)
                                       (or (pos? (:l l)) (pos? (:completed l))))]
                        {:kind kind :class class :little l}))
        named    (set (keep :unit admissions))
        appeared (for [[u {:keys [appeared]}] life
                       :when (and (job-scope? u) (some #(and (<= from %) (< % to)) appeared))]
                   u)
        stray    (sort (remove named appeared))
        svc-kill (into (sorted-map)
                       (for [[[u m l] pts] series
                             :when (and (= :unit/oom-kills m) (nil? l) (service-unit? clutches u))
                             :let [in (filter #(and (<= from (:t %)) (< (:t %) to)) pts)]
                             :when (seq in)]
                         [u (long (increase (readings in)))]))
        psi      (fn [m]
                   (let [pts (filter #(and (<= from (:t %)) (< (:t %) to)) (get series ["host" m nil]))
                         span (when (>= (count pts) 2) (- (:t (last pts)) (:t (first pts))))]
                     (if (and span (pos? span))
                       {:pct (* 100.0 (/ (increase pts) (* 1000.0 span)))
                        :covered-h (/ span (double hour-ms))}
                       :unknown)))]
    {:from from :to to
     :by (vec rows)
     :little little
     :little-by by-kind
     ;; A process is its pid and start time in its container: one that execs another program or
     ;; retitles itself between censuses is still one process, counted once over the day.
     :unadmitted (assoc (around-the-gate censuses clutches) :jobs-slice-units (vec stray))
     :service-oom-kills (if (empty? svc-kill) :unknown svc-kill)
     :pressure {:memory-some (psi :host/psi-memory-some-us)
                :cpu-some (psi :host/psi-cpu-some-us)}}))

(def ^:private read-metrics
  #{:unit/oom-kills :unit/oom-events :host/psi-memory-some-us :host/psi-cpu-some-us})

(defn- day-bounds
  "[from to) of the local calendar day `d` (yyyy-MM-dd) on this host."
  [d]
  (let [zone (java.time.ZoneId/systemDefault)
        date (java.time.LocalDate/parse (str d))
        ms   #(.toEpochMilli (.toInstant (.atStartOfDay ^java.time.LocalDate % zone)))]
    [(ms date) (ms (.plusDays date 1))]))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  day
  "The reading for local calendar day `d` (yyyy-MM-dd), as a map; :unknown wherever a record is
   missing. Reads this clutch's metrology store and the host's admission log."
  [d]
  (let [[from to] (day-bounds d)
        now       (System/currentTimeMillis)
        root      (str (fs/path (core/nido-home) "metrology"))
        lo        (- from reach-ms)
        hi        (min now (+ to reach-ms))
        r         (reading {:from from :to to :now now
                            :admissions (admission/admissions lo to)
                            :censuses (admission/censuses from to)
                            :clutches (try (mapv :name (clutch/clutches)) (catch Exception _ []))
                            :events (if (fs/directory? root) (store/events root lo hi) [])
                            :series (if (fs/directory? root) (:series (store/read-series root read-metrics lo hi)) {})})]
    (assoc r :day (str d) :zone (str (java.time.ZoneId/systemDefault)))))
