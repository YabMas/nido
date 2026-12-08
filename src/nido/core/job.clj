(ns nido.core.job
  "The Job's rules, pure (the factory design, ws-20261205-0d3cbd): which transitions of the one
   JobState machine are legal and what each requires, whether a Job's Requests fit what the
   catalogue has free, which Job clock has run out, a JobType's memory Request from its measured
   rows, and the one AccountingRow a terminal Job, a downed Session or an operator day yields.

   Every Job type moves through the same machine. :pending is opened and not yet considered;
   :starved waits on capacity; :running holds its execution resources; :held waits on the person
   with its execution resources released and its environment kept; :succeeded, :failed, :aborted
   (a budget, deadline or heartbeat ran out) and :cancelled are terminal and never left.

   Events are maps with an :event and the commit time :at of the event that carries them:
     :starved          — considered, and a Request did not fit
     :admitted         — every Request fit; opens an Admission
     :attempt-started  — :attempt, an Attempt value
     :attempt-ended    — :n, :outcome (the launcher's Outcome), :report (what its executor
                         reported: {:status :completed :output …}, {:status :asked} or
                         {:status :failed}) and, optionally, :exit — how its process's end was
                         observed where no launcher awaited it ({:code n}, or {:unrecorded true}
                         for one gone with no exit written), as the reaper reads a service's
     :held / :resumed  — the person's wait, begun and ended (resumed Jobs are Pending again)
     :expired          — :clock, a Job clock `expired` answered
     :cancelled        — its owner ended, or a person cancelled it
   An :attempt-ended event is where a launch Outcome becomes a JobState: exited 0 with a completed
   report and an output moves the Job to :succeeded; an asked report Holds it; a clock Outcome
   aborts it; an on-request Outcome cancels it; every other end fails it.

   HIDES the transition table, the fit computation, the measured Request and how an AccountingRow
   is folded from Attempts and an Enclosure's measurements.")

(def ^:private terminal #{:succeeded :failed :aborted :cancelled})

(defn- close-admission
  "`admissions` with its open interval, if any, closed at `at`."
  [admissions at]
  (if-let [a (peek admissions)]
    (if (contains? a :to) admissions (conj (pop admissions) (assoc a :to at)))
    admissions))

(defn- open-admission? [admissions]
  (boolean (some-> (peek admissions) (contains? :to) not)))

(defn- end-attempt
  "`job`'s Attempt numbered `n` marked ended at `at` as `ended`, with its exit where one was seen."
  [job n at ended exit]
  (update job :attempts
          (fn [as] (mapv (fn [a] (if (= n (:n a))
                                   (cond-> (assoc a :ended-at at :ended ended)
                                     exit (assoc :exit exit))
                                   a))
                         as))))

(defn- to-terminal [job state at]
  (-> job
      (assoc :state state)
      (update :admissions close-admission at)
      (cond-> (not= :succeeded state) (dissoc :output))))

(defn- outcome-state
  "The JobState a launch Outcome moves a running Job to, with what its executor reported."
  [{:keys [ended exit]} report]
  (case ended
    :clock :aborted
    :on-request :cancelled
    :exited (cond
              (and (zero? exit) (= :completed (:status report)) (contains? report :output)) :succeeded
              (= :asked (:status report)) :held
              :else :failed)
    :failed))

(defn ^{:malli/schema [:=> [:cat :Job :map] [:or :Job [:map [:refused :keyword]]]]}
  transition
  "A Job moved by an event to its next state, or a refusal naming why the move is illegal."
  [job {:keys [event at] :as e}]
  (let [state (:state job)]
    (cond
      (terminal state) {:refused :terminal}
      (not (int? at))  {:refused :no-commit-time}
      :else
      (case event
        :starved (if (#{:pending :starved :held} state)
                   (assoc job :state :starved)
                   {:refused :not-waiting})
        :admitted (if (#{:pending :starved :held} state)
                    (-> job (assoc :state :running) (update :admissions conj {:from at}))
                    {:refused :not-waiting})
        :attempt-started (let [a (:attempt e)]
                           (cond
                             (not= :running state) {:refused :not-admitted}
                             (some #(not (contains? % :ended-at)) (:attempts job)) {:refused :attempt-live}
                             (not= (:n a) (inc (count (:attempts job)))) {:refused :attempt-out-of-order}
                             :else (update job :attempts conj a)))
        :attempt-ended (let [{:keys [n outcome report]} e
                             live (some #(when (and (= n (:n %)) (not (contains? % :ended-at))) %) (:attempts job))]
                         (if-not live
                           {:refused :no-live-attempt}
                           (let [to   (outcome-state outcome report)
                                 exit (or (:exit e)
                                          (when (= :exited (:ended outcome))
                                            {:code (:exit outcome)}))
                                 job  (end-attempt job n at to exit)]
                             (case to
                               :succeeded (-> job (to-terminal :succeeded at) (assoc :output (:output report)))
                               :held (-> job (assoc :state :held) (update :admissions close-admission at))
                               (to-terminal job to at)))))
        :held (if (#{:running :pending :starved} state)
                (-> job (assoc :state :held) (update :admissions close-admission at))
                {:refused :not-holdable})
        :resumed (if (= :held state) (assoc job :state :pending) {:refused :not-held})
        :expired (if (#{:schedule-to-start :budget} (:clock e))
                   (to-terminal job :aborted at)
                   {:refused :unknown-clock})
        :cancelled (to-terminal job :cancelled at)
        {:refused :unknown-event}))))

(defn ^{:malli/schema [:=> [:cat [:vector :Request] [:map-of :string :int]] :boolean]}
  fits?
  "Whether every Request of a Job fits what the catalogue has free now, all at once. A Request for
   a resource the catalogue does not hold does not fit: nothing is admitted on an absent count."
  [requests free]
  (every? (fn [{:keys [resource amount]}]
            (when-let [f (get free resource)] (<= amount f)))
          requests))

(defn- admitted-ms
  "The milliseconds `job` has held its admissions, an open one counted to `now`."
  [job now]
  (reduce + 0 (map (fn [{:keys [from to]}] (- (or to now) from)) (:admissions job))))

(defn ^{:malli/schema [:=> [:cat :Job :int] [:maybe [:enum :schedule-to-start :budget]]]}
  expired
  "The Job clock a Job has run out at time `now`, or nil: schedule-to-start, counted from its
   :opened-at, while it has never been admitted; :budget, once its Admissions — an open one
   counted to `now` — sum to it. Nil for a terminal Job and for one whose Timeouts are
   ServiceLifetime. An Attempt's own clocks are the launcher's watch."
  [job now]
  (let [{:keys [budget schedule-to-start until]} (:timeouts job)]
    (cond
      (terminal (:state job)) nil
      until nil
      (and schedule-to-start (empty? (:admissions job))
           (>= (- now (:opened-at job)) schedule-to-start)) :schedule-to-start
      (and budget (seq (:admissions job)) (>= (admitted-ms job now) budget)) :budget)))

(defn- held-ms
  "The gaps between `job`'s admissions: time it waited Held, or Pending and Starved again after a
   Hold, once it had first been admitted."
  [job]
  (reduce + 0 (map (fn [[a b]] (max 0 (- (:from b) (:to a)))) (partition 2 1 (:admissions job)))))

(defn- first-start [job]
  (or (some-> (first (:attempts job)) :started-at) (some-> (first (:admissions job)) :from)))

(defn- add-tokens [a b] (merge-with #(merge-with + %1 %2) a b))

(defn- merge-usage
  "Two Enclosure usage readings as one: each figure the larger value, partial where either was."
  [a b]
  (merge-with (fn [x y]
                {:value   (let [u (:value x) v (:value y)] (if (and (int? u) (int? v)) (max u v) (or u v)))
                 :partial (boolean (or (:partial x) (:partial y)))})
              a b))

(defn ^{:malli/schema [:=> [:cat :string :map] :string]}
  conversation-key
  "The key Attempt `meter` of Job `job` is counted under on a row's :conversations: the
   conversation its executor recorded, else `<job>/<n>` — an Attempt that named none is still
   counted once, under its own name."
  [job {:keys [attempt conversation]}]
  (if (and (string? conversation) (seq conversation)) conversation (str job "/" attempt)))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :map]] :map]}
  conversations
  "The tokens of Attempt meters `meters` of Job `job`, by the conversation each was counted under
   (`conversation-key`) — an Attempt that continued a conversation adds to its count."
  [job meters]
  (reduce (fn [acc m] (update acc (conversation-key job m) #(add-tokens (or % {}) (or (:tokens m) {}))))
          {} meters))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  row-tokens
  "What an AccountingRow spent, by model and kind: its conversations' tokens summed, with the
   :tokens a row folded before rows named their conversations carried (none on any other)."
  [row]
  (reduce add-tokens (or (:tokens row) {}) (vals (:conversations row))))

(defn ^{:malli/schema [:=> [:cat :Job :map] :AccountingRow]}
  accounting-row
  "The one AccountingRow of a terminal Job. `measured` carries what the core and the Enclosure
   measured beside the Job's own record: :owners (its owner chain, else its Owner alone),
   :starved-ms, :ended-at (when a Job that never ran ended, for its queue wait), :meters — one
   {:attempt :conversation :tokens :usage} per Attempt whose end was metered, tokens by model and
   kind and each usage figure {:value :partial} as the driver sampled it — and, where they apply,
   :trigger (the trigger whose fire opened the UnitOfWork the Job served) and :review (the loop,
   round, role and attempt of a Job a review loop opened). Tokens are kept per conversation alone
   (`row-tokens` sums them); usage is the largest any Attempt's Enclosure measured; :enclosures
   names the Enclosure each Attempt was recorded in, the unit Metrology measured it under."
  [job measured]
  (when-not (terminal (:state job))
    (throw (ex-info "Only a terminal Job yields an AccountingRow" {:job (:id job) :state (:state job)})))
  (let [start  (first-start job)
        meters (:meters measured)]
    (cond-> {:job           (:id job)
             :type          (:type job)
             :owners        (vec (or (:owners measured) [(:owner job)]))
             :outcome       (:state job)
             :requests      (vec (:requests job))
             :queue-ms      (max 0 (- (or start (:ended-at measured) (:opened-at job)) (:opened-at job)))
             :starved-ms    (or (:starved-ms measured) 0)
             :held-ms       (held-ms job)
             :running-ms    (admitted-ms job (or (:ended-at measured) 0))
             :attempts      (count (:attempts job))
             :conversations (conversations (:id job) meters)
             :enclosures    (vec (distinct (keep :enclosure (:attempts job))))
             :usage         (reduce merge-usage {} (keep :usage meters))}
      (:stage job)        (assoc :stage (:stage job))
      (:trigger measured) (assoc :trigger (:trigger measured))
      (:review measured)  (assoc :review (:review measured)))))

(def ^:private min-measured 5)

(defn ^{:malli/schema [:=> [:cat :JobType [:vector :AccountingRow]] :Request]}
  measured-request
  "A JobType's memory Request, given its AccountingRows of the last fourteen days, which the
   dispatcher reads from committed state: the 95th-percentile measured peak (nearest rank) once
   five rows measured one, else the static cost table's figure its default Requests carry (0
   where they carry none)."
  [job-type rows]
  (let [peaks (->> rows
                   (keep #(let [{:keys [value partial]} (get-in % [:usage :mem-peak])]
                            (when (and (int? value) (not partial)) value)))
                   sort vec)
        static (or (some #(when (= "memory" (:resource %)) (:amount %)) (:requests job-type)) 0)]
    {:resource "memory"
     :amount (if (>= (count peaks) min-measured)
               (nth peaks (dec (long (Math/ceil (* 0.95 (count peaks))))))
               static)}))

(defn ^{:malli/schema [:=> [:cat :string [:vector :Owner] :map] :AccountingRow]}
  session-row
  "The one AccountingRow of a Session's Enclosure, folded when a down of the Session is committed:
   what its chat was metered at — `measured`'s :conversations (tokens by model and kind, per
   conversation the chat ran) and :usage — and how long it was up (:up-ms). Each of its services
   is a Job with a row of its own."
  [session owners measured]
  {:session       session
   :type          :session
   :owners        (vec owners)
   :outcome       :succeeded
   :requests      []
   :queue-ms      0
   :starved-ms    0
   :held-ms       0
   :running-ms    (or (:up-ms measured) 0)
   :attempts      0
   :conversations (or (:conversations measured) {})
   :usage         (or (:usage measured) {})})

(defn ^{:malli/schema [:=> [:cat :string :string :map] :AccountingRow]}
  operator-row
  "The one AccountingRow of clutch `clutch`'s operator Enclosure for `day` (YYYY-MM-DD, UTC): the
   conversations a person ran in it that day, each with what it spent that day (`measured`'s
   :conversations)."
  [clutch day measured]
  {:operator      clutch
   :day           day
   :type          :operator
   :owners        [{:kind :operator :id clutch}]
   :conversations (or (:conversations measured) {})
   :usage         {}})

(defn ^{:malli/schema [:=> [:cat :AccountingRow :map] :AccountingRow]}
  metered-row
  "AccountingRow `row` amended by a meter that arrived after it was folded (`amendment`, a
   :job-metered event's :conversations and :usage): its tokens added under each conversation, its
   usage the larger of the two."
  [row {:keys [conversations usage]}]
  (-> row
      (update :conversations #(merge-with add-tokens (or % {}) (or conversations {})))
      (update :usage #(merge-usage (or % {}) (or usage {})))))
