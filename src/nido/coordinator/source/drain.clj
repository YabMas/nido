(ns nido.coordinator.source.drain
  "The :drain source: polls a project's open drains, takes their census readings, and fires at
   most one thing per drain per poll.

   THE CENSUS IS THE DRAIN'S READING. The reader this source is registered with (`register!`'s
   `:read`) takes the fabric's liveness reading of the project's main for the drain's approved
   claim and answers it as record-drain's `census-of` — the claim's instances bound, due and exempt
   — or a failure naming its cause, :reading-failed (the reading did not complete), which appends
   no :census and is fired. A drain whose claim is not approved has nothing to read: it is skipped
   quietly — no census, no failure — since its position, :claim-owed, already tells its coordinator
   to establish one. No recipe's
   counter is run: the census is no longer a counter's.

   A reading costs the project's whole main, so a poll takes one only when it could change what the
   drain does (`reading-owed?`), and otherwise starts slices from the census it has.

   A reading is appended only when it differs from the drain's newest one under the same recipe,
   so a drain nobody has touched does not grow a census entry every poll; a new recipe always
   gets its first reading.

   It PLANS NOTHING. The coordinator plans; this source schedules what was planned: the oldest open
   plan whose rested-on slices stand as its plan asks (started, for :on-top; landed, for
   :after-landing), while fewer of the drain's slices are in flight than the source's cap — the
   oldest `plan-holds` reads with no hold, the reading that says of every other what holds it. Or,
   when the census reading failed, that failure. Each fire is a broadcast like every source's,
   {:kind start-slice|census-failed :adapter :drain :id … :project :drain …} (`events`), consumed by
   lane-drain; repeating a fire starts nothing twice, because a consumed plan starts no slice."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]))

(def adapter
  "The external-ref adapter a drain's fires carry."
  :drain)

(def ^:private default-cap
  "How many of a drain's slices may take a slot at once (`slotted`) when the source config names no
   :max-in-flight."
  5)

(def ^:private reading-stands-ms
  "How long a reading stands when nothing else asks for a new one: how far behind main a drain's
   count may fall while its planned slices run."
  (* 60 60 1000))

(defn- landing-close?
  "Whether `row`, a :closed row of slice ledger `sw` that `before` precede in its span, is the close
   of a landing: done, or between phases. The close that returns a findings round to its phase's
   gate is between phases too and lands nothing: lane-findings writes it straight after the round's
   last resolution, and only while no PR was opened for a fix."
  [sw before row]
  (let [closure (ws/closure sw)
        close   (if (= (:seq row) (:seq closure))
                  closure
                  (ws/entry-at-seq (:project sw) (:id sw) (:seq row)))]
    (case (:outcome close)
      :done           true
      :between-phases (not (and (= :findings-resolved (:kind (last before)))
                                (not-any? #(= :pr-opened (:kind %)) before)))
      false)))

(defn- span-landing
  "The row of slice ledger `sw` that says when `span` — its rows from one opening of the work to the
   next — last landed, or nil: its newest :merged, else its newest close of a landing."
  [sw span]
  (or (last (filter #(= :merged (:kind %)) span))
      (some (fn [i]
              (let [row (nth span i)]
                (when (and (= :closed (:kind row)) (landing-close? sw (take i span) row))
                  row)))
            (range (dec (count span)) -1 -1))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  landed-at
  "When slice ledger `sw` last put work on main, or nil. A :phase-gate or a :reopened opens a new
   span of work; the newest span that landed answers, by its newest :merged, else by the close its
   landing wrote, done or between phases. A landing whose :merged was never recorded is so read off
   its own close, never off an earlier landing's merge, and still is once the work is opened again."
  [sw]
  (let [spans (reduce (fn [acc row]
                        (if (#{:phase-gate :reopened} (:kind row))
                          (conj acc [row])
                          (conj (pop acc) (conj (peek acc) row))))
                      [[]]
                      (:entries sw))]
    (:at (some #(span-landing sw %) (rseq spans)))))

(defn- landed-since?
  "Whether a slice of drain `w` landed, or one of its phases did, at or after `census` was taken:
   main moved, so the reading after it is a new observation, even one that reads the same."
  [project w census]
  (let [taken (java.time.Instant/parse (:at census))]
    (boolean (some #(when-let [at (some-> (ws/read-ws project (:ws-id %)) landed-at java.time.Instant/parse)]
                      (not (.isBefore ^java.time.Instant at taken)))
                   (drain/slices w)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id fn?] :any]}
  take-census!
  "Read drain `ws-id` on main through `read` — `(read project w)`, answering record-drain's
   `census-of` or {:failed cause} — and append the reading, citing the current recipe, unless it
   reads the same as the newest under that recipe (its :bound, :remaining, :due, :exempt, :unbound, :absent,
   the fabric laws it reads broken or undecided, `:laws`, and :computed), was taken after the
   drain's newest claim approval, and
   no slice of the drain has landed since that one was taken (`landed-since?`). Answers {:census
   seq} for an appended reading, {:unchanged seq} for a repeated one, {:failed cause} for a failed
   one, {:failed :no-recipe} for a drain with none, and {:skipped :no-claim} — read nothing, fire
   nothing — for one whose claim is not approved."
  [project ws-id read]
  (let [w (ws/read-ws project ws-id)
        v (drain/version w)]
    (cond
      (nil? (drain/claim-approval w)) {:skipped :no-claim}
      (nil? v)                        {:failed :no-recipe}
      :else
      (let [reading (read project w)
            newest  (drain/newest-census w)
            ;; a census records :unbound, :absent and :computed only when some instance or generic
            ;; is, and a reading may carry them empty; :laws, only when some fabric law is broken or
            ;; undecided — a law broken or fixed is a reading that moved, and none is none either
            ;; way. A reading that newly reads a generic computed is recorded, since the graduation
            ;; the drain's exit owes (D9) is read off the recorded censuses
            read-as (fn [c] (-> (select-keys c [:bound :remaining :due :exempt :unbound :absent :laws :computed])
                                (update :unbound (fnil vec []))
                                (update :absent (fnil vec []))
                                (update :laws #(when (seq (:rows %)) %))
                                (update :computed (fnil vec []))))]
        (cond
          (= :no-claim (:failed reading)) {:skipped :no-claim}
          (:failed reading) reading
          ;; a census taken before the newest claim approval never answers for the claim it
          ;; approved: the drain's records since that approval — what it owes, a graduation among
          ;; them — are read off censuses taken after it, so the first reading after one is kept
          (and newest (= (read-as newest) (read-as reading))
               (> (long (:seq newest)) (long (:seq (drain/claim-approval w))))
               (not (landed-since? project w newest)))
          {:unchanged (:seq newest)}
          :else {:census (drain/record-census! project ws-id (assoc reading :recipe v))})))))

;; ── what a poll fires ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  landed?
  "Whether slice workstream `slice-ws-id` has landed, its last phase included
   (`ws/stands-landed?`). What the source's scheduling, lane-drain's passes and the drains page read
   as landed."
  [project slice-ws-id]
  (boolean (ws/stands-landed? project slice-ws-id)))

(defn- awaiting-merge?
  "Whether slice `sw` of drain `w` has only its merge ahead of it: the drain cleared it, or its
   landing is under way. One whose granted landing failed is not: there is work to do on it again,
   until its landing is asked for anew."
  [project w sw]
  (and (contains? #{:slice-cleared :slice-autonomous :slice-landing} (drain/slice-position project sw))
       (not (:failed? (drain/landing-grants project w (:id sw))))))

(defn- slotted
  "The drain's slices that take one of its slots: started and not landed, nor closed some other way,
   nor awaiting their merge (`awaiting-merge?`) — nobody builds or reviews such a slice, so it keeps
   no plan from starting. One that comes back from its merge takes a slot again, past the cap where
   the slots are taken: it is held up by nothing, and the drain starts no plan until there is room."
  [project w]
  (filterv #(let [sw (ws/read-ws project (:ws-id %))]
              (and sw
                   (not (landed? project (:ws-id %)))
                   (not (ws/shut? project (:ws-id %)))
                   (not (awaiting-merge? project w sw))))
           (drain/slices w)))

(defn- reopened-unlanded?
  "Whether slice `sw` was reopened and has neither landed again nor been closed done since: open
   again (`ws/reopened?`), or closed some other way with no :merged after its newest :reopened."
  [sw]
  (let [newest  (fn [k] (or (:seq (last (filter #(= k (:kind %)) (:entries sw)))) 0))
        closure (ws/closure sw)]
    (or (ws/reopened? sw)
        (and (some? closure)
             (not= :done (:outcome closure))
             (> (newest :reopened) (newest :merged))))))

(defn ^{:malli/schema [:=> [:cat :project/id :any :any] :any]}
  unmet-rests
  "The seqs of the plans of drain `w` that `plan` rests on whose slice does not stand as its :start
   asks: started and not closed short of landing, for :on-top — one closed between phases waits for
   its next to open; started and landed, its last phase included, for :after-landing. A slice
   reopened since stands as neither until it lands again or is closed done, given up on meanwhile
   or not (`reopened-unlanded?`). A
   rested-on plan never started — withdrawn, replaced or still open — is unmet. What the source holds a plan on, and lane-drain asks again as it carries the start out."
  [project w plan]
  (let [by-seq (into {} (map (juxt :seq identity)) (drain/plans w))]
    (filterv (fn [r]
               (not (when-let [slice (:slice (by-seq r))]
                      (and (not (some-> (ws/read-ws project slice) reopened-unlanded?))
                           (or (landed? project slice)
                               (and (= :on-top (:start plan))
                                    (not (ws/shut? project slice))))))))
             (:rests-on plan))))

(defn- drain-states
  "Every drain source instance's last persisted poll, as `start-instance!` wrote it."
  []
  (into [] (keep #(when (str/starts-with? % "drain-")
                    (let [st (sst/read-state %)] (when (= :drain (:type st)) st))))
        (sst/list-state-hashes)))

(defn- configured-cap
  "The :max-in-flight of the drain source that polls drain `ws-id` of `project`, as its newest
   persisted poll carries its config; `default-cap` where it names none, or no source has polled
   the drain yet."
  [project ws-id]
  (or (->> (drain-states)
           (filter #(and (= (name project) (some-> % :source-config :project name))
                         (some (fn [r] (= ws-id (:drain r))) (:drains %))))
           (sort-by :last-polled-at)
           last :source-config :max-in-flight)
      default-cap))

(defn ^{:malli/schema [:=> [:cat :project/id :any :any] :any]}
  plan-holds
  "What holds each open plan of drain `w` from starting now, keyed by plan seq — every open plan
   and no other. The first that applies of:
     {:hold :refused}                     lane-drain refused its start (`drain/refused-plans`)
     {:hold :unstartable :reason r}       the drain could start no slice: it is closed, by the core or
                                          on its ledger (`ws/shut?`), or as `drain/startable` says
     {:hold :rests :plans [seq …]}        each rested-on plan whose slice does not stand as the
                                          plan's :start asks (`unmet-rests`)
     {:hold :cap :cap n :slices [ws-id …]} at least `n` of the drain's slices take a slot
                                          (`slotted`), every one of them named
   or nil, nothing holds it. `cap` nil is the cap of the source that polls the drain
   (`configured-cap`). The one reading `next-start` and the coordinator brief share, so what is
   reported holding a plan is what the scheduler decides on."
  [project w cap]
  (let [refused (drain/refused-plans w)
        n       (or cap (configured-cap project (:id w)))
        ;; the core closes a drain on its exit before its ledger does, so both are asked
        shut    (delay (when (ws/shut? project (:id w)) "the drain is closed"))
        taken   (delay (mapv :ws-id (slotted project w)))]
    (into {}
          (map (fn [{s :seq :as plan}]
                 [s (if (refused s)
                      {:hold :refused}
                      (if-let [why (or @shut (drain/startable w s))]
                        {:hold :unstartable :reason why}
                        (let [unmet (unmet-rests project w plan)]
                          (cond
                            (seq unmet)            {:hold :rests :plans unmet}
                            (>= (count @taken) n)  {:hold :cap :cap n :slices @taken}))))]))
          (drain/open-plans w))))

(defn ^{:malli/schema [:=> [:cat :project/id :any :any] :any]}
  next-start
  "The open plan of drain `w` a slice should start from now, or nil: the oldest that `plan-holds`
   reads with no hold — whose start lane-drain has not refused (a replacing plan is a new one),
   which the drain could start at all, whose rested-on plans stand as it asks (started for :on-top,
   landed for :after-landing, so a plan resting on a withdrawn plan or on a slice closed without
   landing is never started), while fewer than `cap` of the drain's slices take a slot. What the
   source starts, and what the drains surfaces say it would start. `cap` nil is the cap of the
   source that polls the drain (`configured-cap`)."
  [project w cap]
  (let [holds (plan-holds project w cap)]
    (first (filter #(nil? (holds (:seq %))) (drain/open-plans w)))))

(defn ^{:malli/schema [:=> [:cat :project/id] :any]}
  open-drains
  "The ids of `project`'s drains that are not closed."
  [project]
  (into [] (comp (filter #(and (drain/drain? %) (nil? (ws/closure %)))) (map :id))
        (ws/project-records project {:open? true})))

(defn- instance-key
  "The key a drain source instance keeps its running poll and its state file under: its
   `state-key`, which names its type."
  [source-config]
  (sources/state-key source-config))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  last-poll
  "When the source last read drain `ws-id`'s census and what that reading came to — {:at
   :outcome}, the outcome {:census seq}, {:unchanged seq} or {:failed cause} — read from the
   source instance's state; nil before any reading of it. A poll that read nothing — a drain with
   no approved claim or no recipe among them — moves neither. A reading that threw came to
   {:failed :poll-failed :detail message}."
  [project ws-id]
  (->> (drain-states)
       (filter #(= (name project) (some-> % :source-config :project name)))
       (keep (fn [st]
               (when-let [r (first (filter #(= ws-id (:drain %)) (:drains st)))]
                 (cond
                   ;; persisted as an outcome though nothing was read
                   (or (:skipped (:census r)) (= :no-recipe (:failed (:census r)))) nil
                   ;; `poll-once!` writes :read-at always, nil for a drain never read
                   (contains? r :read-at)
                   (when (:read-at r) {:at (:read-at r) :outcome (:census r)})
                   ;; an entry without the key was written by a poll that read, whenever it ran
                   :else {:at      (:last-polled-at st)
                          :outcome (or (:census r)
                                       {:failed :poll-failed :detail (:error r)})}))))
       (sort-by :at)
       last))

(defn- last-reading
  "The last reading of drain `w`, as `last-poll` answers it; for a drain no source state names, the
   one its newest census records; nil for a drain never read."
  [project w]
  (or (last-poll project (:id w))
      (when-let [c (drain/newest-census w)]
        {:at (:at c) :outcome {:census (:seq c)}})))

(defn- reading-owed?
  "Whether a poll of drain `w` must read main, given `prior`, its `last-reading`. It must while the
   drain has no census of its current recipe taken since its newest claim approval, since no slice
   starts without one; when the last reading failed; when a slice has landed since the last reading
   and fewer than `cap` open plans are ready to start, since the coordinator plans the next from a
   new count and the drain closes on one; and once the last reading is `reading-stands-ms` old.
   Else what a new reading would say is already known: slices land, and more are due."
  [project w cap prior]
  (let [newest  (drain/newest-census w)
        read-at (:at prior)]
    (boolean
     (or (nil? newest)
         (< (long (:seq newest)) (long (or (:seq (drain/claim-approval w)) 0)))
         (:failed (:outcome prior))
         (<= reading-stands-ms
             (- (.toEpochMilli (java.time.Instant/parse (clock/now-iso)))
                (.toEpochMilli (java.time.Instant/parse read-at))))
         (and (landed-since? project w {:at read-at})
              (< (count (filter #(contains? #{nil :cap} (:hold %)) (vals (plan-holds project w cap))))
                 (long cap)))))))

(defn- take-reading!
  "`take-census!` of drain `ws-id`, putting {:at :outcome} in the volatile `reading` only when main
   was read: `read` was called and did not answer :no-claim, which it answers having read nothing.
   A reading that throws is put as {:failed :poll-failed :detail message}, and thrown on."
  [project ws-id read reading]
  (let [at    (clock/now-iso)
        read? (volatile! false)
        read' (fn [project w]
                (vreset! read? true)
                (let [r (read project w)]
                  (vreset! read? (not= :no-claim (:failed r)))
                  r))
        put!  #(when @read? (vreset! reading {:at at :outcome %}))]
    (try
      (let [taken (take-census! project ws-id read')]
        (put! taken)
        taken)
      (catch Throwable t
        (put! {:failed :poll-failed :detail (ex-message t)})
        (throw t)))))

(defn- told
  "The seq of the census drain `ws-id`'s coordinator was last told of the unbound instances of, as
   the source's state keeps it — kept apart from the census itself, which is on the ledger before
   its wake is delivered. Nil when no state says."
  [project ws-id]
  (->> (drain-states)
       (filter #(= (name project) (some-> % :source-config :project name)))
       (keep (fn [st] (:told (first (filter #(= ws-id (:drain %)) (:drains st))))))
       sort last))

(defn- told-through
  "The seq of the newest census that leaves drain `w`'s coordinator nothing untold, given `since`,
   the one it was last told through: the newest of all when no instance is newly unbound since,
   else `since`. With no `since` it is taken as told of the census before the newest."
  [w since]
  (let [cs    (drain/censuses w)
        since (or since (:seq (last (butlast cs))) 0)]
    (if (seq (drain/newly-unbound w since)) since (or (:seq (last cs)) 0))))

(defn- fire-for
  "What one poll fires for drain `w` given its census result `taken`: the census failure, when the
   reading failed; else, when its newest census reads an instance UNBOUND that the one at `since`
   did not (`drain/newly-unbound`), that — its coordinator restates the role or disputes the
   instance; else the start of `next-start`'s plan; else nil. Each is read off the drain's records
   again on every poll, so one whose delivery failed is fired again by the next."
  [project {ws-id :id :as w} taken since cap]
  (let [unbound (drain/newly-unbound w since)]
    (cond
      (and (:failed taken) (not= :no-recipe (:failed taken)))
      {:adapter adapter :id (str ws-id "/census-failed/" (or (some-> (drain/newest-census w) :seq) 0))
       :project (name project) :drain ws-id :kind "census-failed"
       :cause (:failed taken) :detail (str (:detail taken))}

      (seq unbound)
      {:adapter adapter :id (str ws-id "/unbound/" (:seq (last (drain/censuses w))))
       :project (name project) :drain ws-id :kind "instances-unbound"
       :instances unbound}

      :else
      (when-let [p (next-start project w cap)]
        ;; A start answered while the drain was closed keeps its key taken for good: one asked for
        ;; since a reopening is another, or its plan would never start, nor any after it.
        {:adapter adapter :id (str ws-id "/start/" (:seq p)
                                   (when-let [r (last (filter #(= :reopened (:kind %)) (:entries w)))]
                                     (str "/reopened/" (:seq r))))
         :project (name project) :drain ws-id :kind "start-slice" :plan (:seq p)}))))

(defn ^{:malli/schema [:=> [:cat :any :any fn?] :any]}
  poll-once!
  "One poll over the project's open drains: take the census of each one owed a reading
   (`reading-owed?`) through `read`, fire at most one thing for it, and answer the state to persist
   — for each drain what its last reading came to and when that began, kept across the polls that
   read nothing, the fire delivered, and the census its coordinator was last `told` the unbound
   instances of, which moves on only once none is left untold or `emit-fn` answered other than
   :failed for them. A drain whose poll throws is logged and skipped, keeping what its last reading
   came to; a reading that throws is itself one that failed."
  [source-config emit-fn read]
   (let [project (:project source-config)
         cap     (or (:max-in-flight source-config) default-cap)
         results (vec (for [d (open-drains project)]
                        (let [reading (volatile! nil)
                              since   (volatile! nil)
                              entry   (fn [] (let [{:keys [at outcome]} @reading]
                                               (cond-> {:drain d :read-at at}
                                                 outcome (assoc :census outcome)
                                                 @since  (assoc :told @since))))]
                          (try
                            (vreset! reading (last-poll project d))
                            (vreset! since (told project d))
                            (let [w     (ws/read-ws project d)
                                  prior (vreset! reading (last-reading project w))
                                  _     (vswap! since #(told-through w %))
                                  taken (if (reading-owed? project w cap prior)
                                          (take-reading! project d read reading)
                                          {:unchanged (:seq (drain/newest-census w))})
                                  w     (ws/read-ws project d)
                                  fire  (fire-for project w taken @since cap)
                                  sent? (and fire (not= :failed (emit-fn fire)))]
                              (vswap! since #(if (and sent? (= "instances-unbound" (:kind fire)))
                                               (:seq (last (drain/censuses w)))
                                               (told-through w %)))
                              (assoc (entry) :fired (when sent? (:id fire))))
                            (catch Throwable t
                              (binding [*out* *err*]
                                (println (str "nido drain source: polling " d " failed — " (ex-message t))))
                              (assoc (entry) :error (ex-message t)))))))]
     {:type             :drain
      :source-config    source-config
      :last-polled-at   (clock/now-iso)
      :last-poll-result :ok
      :drains           results}))

(defn- start-instance!
  "A drain source instance: a poller of its own (`sources/poller`) takes each open drain's census
   through `read` and fires what it owes, so a slow reading delays only its own drains' next one.
   `opts` are the poller's."
  ([source-config deliver read] (start-instance! source-config deliver read {}))
  ([source-config deliver read opts]
   (let [emit (fn [p] (deliver {:type :drain :source-config source-config :event-id (:id p) :payload p}))]
     (sources/poller source-config
                     (fn [_] {:result :ok :state (poll-once! source-config emit read)})
                     (assoc opts :state-key (instance-key source-config))))))

(def events
  "What this source delivers, tagged by :kind: the start of a planned slice, or a failed census
   reading with its cause (a census with no recipe fires nothing)."
  [:or
   [:map [:kind [:= "start-slice"]] [:adapter [:= adapter]] [:id :string] [:project :string]
    [:drain :string] [:plan :int]]
   [:map [:kind [:= "instances-unbound"]] [:adapter [:= adapter]] [:id :string] [:project :string]
    [:drain :string] [:instances [:vector :string]]]
   [:map [:kind [:= "census-failed"]] [:adapter [:= adapter]] [:id :string] [:project :string]
    ;; :counter-failed, :unreadable and :invalid are a counter's, from before claims: a fire queued
    ;; then is still read back as this variant
    [:drain :string] [:cause [:enum :reading-failed :counter-failed :unreadable :invalid]] [:detail :string]]])

(defn ^{:malli/schema [:=> [:cat [:map [:read fn?]]] :any]}
  register!
  "Register the :drain source, taking each census through `read` — the drain's reading on main,
   which the composition root supplies, since reading the fabric is the review band's."
  [{:keys [read]}]
  (sources/register-source!
   {:type   :drain
    :schema [:map
             [:type          [:= :drain]]
             [:project       keyword?]
             [:poll          {:optional true} string?]
             [:max-in-flight {:optional true} pos-int?]]
    :events events
    :start! (fn [source-config deliver] (start-instance! source-config deliver read))}))
