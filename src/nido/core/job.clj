(ns nido.core.job
  "The Job's rules, pure (the factory design, ws-20261205-0d3cbd): which transitions of the one
   JobState machine are legal and what each requires, whether a Job's Requests fit what the
   catalogue has free, which of its resources are exclusive, which Job clock has run out, a
   JobType's memory and CPU Requests from its measured rows, and the one AccountingRow a terminal Job, a
   downed Session or an operator day yields.

   Every Job type moves through the same machine. :pending is opened and not yet considered;
   :starved waits on capacity; :running holds its execution resources; :held waits on the person
   with its execution resources released and its environment kept; :succeeded, :failed, :aborted
   (a budget, deadline or heartbeat ran out) and :cancelled are terminal and never left.

   Events are maps with an :event and the commit time :at of the event that carries them:
     :starved          — considered, and a Request did not fit
     :admitted         — every Request fit; opens an Admission
     :attempt-started  — :attempt, an Attempt value
     :attempt-ended    — :n, :outcome (the launcher's Outcome), :report (what its executor
                         reported: {:status :completed :output …}, {:status :asked},
                         {:status :exhausted} — the host refused it resources — or
                         {:status :failed}) and, optionally, :exit — how its process's end was
                         observed where no launcher awaited it ({:code n}, or {:unrecorded true}
                         for one gone with no exit written), as the reaper reads a service's
     :held / :resumed  — the person's wait, begun and ended (resumed Jobs are Pending again)
     :unadmitted       — an admission the machine's gate no longer covers, before its Attempt's
                         record committed: that Attempt withdrawn, never begun, and the Job Starved
                         again, its admission closed — the budget counts it, and none of the wait
                         after — and marked :given-back, so it is asked for under the same key
     :expired          — :clock, a Job clock `expired` answered, which aborts it; or :never-fits,
                         the machine's gate refusing a request the host could never cover, which
                         fails a Job that waits
     :cancelled        — its owner ended, or a person cancelled it
   An :attempt-ended event is where a launch Outcome becomes a JobState: exited 0 with a completed
   report and an output moves the Job to :succeeded; an asked report Holds it; an exhausted report
   makes it Pending again, its admission closed, to wait for its next Attempt; a clock Outcome
   aborts it; an on-request Outcome cancels it; every other end fails it.

   HIDES the transition table, the fit computation, the measured Request and how an AccountingRow
   is folded from Attempts and an Enclosure's measurements."
  (:require [clojure.string :as str]))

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
  "`job`'s Attempt numbered `n` marked ended at `at` as `ended`, with its exit where one was seen
   and the detail its outcome carried, where it carried one."
  [job n at ended exit detail]
  (update job :attempts
          (fn [as] (mapv (fn [a] (if (= n (:n a))
                                   (cond-> (assoc a :ended-at at :ended ended)
                                     exit (assoc :exit exit)
                                     (map? detail) (assoc :detail detail))
                                   a))
                         as))))

(defn- close-wait
  "`job` with the wait it is in, if any — Held on the person, or Pending and Starved again after a
   Hold — closed at `at` into :waited, milliseconds by kind."
  [job at]
  (if-let [{:keys [kind since]} (:wait job)]
    (-> job (update-in [:waited kind] (fnil + 0) (max 0 (- at since))) (dissoc :wait))
    job))

(defn- open-wait
  "`job` waiting from `at` as `kind` (:held or :queued), any wait it was in closed there."
  [job kind at]
  (-> job (close-wait at) (assoc :wait {:kind kind :since at})))

(defn- to-terminal [job state at]
  (-> job
      (assoc :state state)
      (update :admissions close-admission at)
      (close-wait at)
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
              (= :exhausted (:status report)) :pending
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
                   (cond-> (assoc job :state :starved)
                     (= :held state) (open-wait :queued at))
                   {:refused :not-waiting})
        :admitted (if (#{:pending :starved :held} state)
                    (-> job (assoc :state :running) (close-wait at) (update :admissions conj {:from at}))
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
                                 job  (end-attempt job n at to exit (:detail e))]
                             (case to
                               :succeeded (-> job (to-terminal :succeeded at) (assoc :output (:output report)))
                               :held (-> job (assoc :state :held) (update :admissions close-admission at)
                                         (open-wait :held at))
                               :pending (-> job (assoc :state :pending) (update :admissions close-admission at)
                                            (open-wait :queued at))
                               (to-terminal job to at)))))
        :held (if (#{:running :pending :starved} state)
                (-> job (assoc :state :held) (update :admissions close-admission at) (open-wait :held at))
                {:refused :not-holdable})
        ;; Its Attempt never began: withdrawn. The admission is closed — the time it was held
        ;; counts, as every admitted interval does — and marked given back, so the gate is asked
        ;; again under the key it was asked by, keeping the Job's place in line.
        :unadmitted (let [a   (peek (:attempts job))
                          adm (peek (:admissions job))]
                      (if (and (= :running state) a (not (contains? a :ended-at))
                               adm (not (contains? adm :to)))
                        (-> job (assoc :state :starved) (update :attempts pop)
                            (update :admissions close-admission at)
                            (update :admissions #(conj (pop %) (assoc (peek %) :given-back true)))
                            (open-wait :queued at))
                        {:refused :not-admitted}))
        :resumed (if (= :held state) (-> job (assoc :state :pending) (open-wait :queued at)) {:refused :not-held})
        :expired (cond
                   (#{:schedule-to-start :budget} (:clock e)) (to-terminal job :aborted at)
                   (not= :never-fits (:clock e))              {:refused :unknown-clock}
                   (#{:pending :starved} state)               (to-terminal job :failed at)
                   :else                                      {:refused :not-waiting})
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
  "The time `job` waited Held on the person, from each Hold's commit to the commit that resumed or
   ended it — its last wait closed at its terminal commit."
  [job]
  (get-in job [:waited :held] 0))

(defn- first-start
  "When `job`'s first wait ended: its first Admission — so its queue, held and running time
   partition the span from its opening to its end — else, for a Job folded from before Jobs were
   admitted, its first Attempt's start."
  [job]
  (or (some-> (first (:admissions job)) :from) (some-> (first (:attempts job)) :started-at)))

(defn- add-tokens [a b] (merge-with #(merge-with + %1 %2) a b))

(def ^:private cumulative-usage
  "The usage figures that count consumption — CPU time and I/O bytes — which separate Enclosures
   add to; every other figure (a peak, a resident size, a rate) is a level, of which the largest
   stands."
  #{:cpu-usec :io-rbytes :io-wbytes})

(defn- merge-usage
  "Two Enclosure usage readings — of separate Attempts — as one: a cumulative figure summed, every
   other the larger value, partial where either was."
  [a b]
  (into (merge a b)
        (for [[k x] a :let [y (get b k)] :when y]
          [k {:value   (let [u (:value x) v (:value y)]
                         (if (and (int? u) (int? v))
                           (if (cumulative-usage k) (+ u v) (max u v))
                           (or u v)))
              :partial (boolean (or (:partial x) (:partial y)))}])))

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
   (`row-tokens` sums them); usage sums what each Attempt's Enclosure consumed (CPU time, I/O)
   and keeps the largest level any measured (peak memory); :enclosures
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
             :queue-ms      (+ (max 0 (- (or start (:ended-at measured) (:opened-at job)) (:opened-at job)))
                               ;; Pending and Starved again after a Hold, before its next admission
                               (get-in job [:waited :queued] 0))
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

(def ^:private exclusives
  "The catalogue's exclusive resources, by family: clutch-scope, capacity one, the one unit held by
   the Job it was granted to [exclusive-not-capacity]. A family names one resource, or one per scope
   as `<family>/<scope>` — a recovery per cause. Nothing opened now requests improvement-sweep: it
   is named by the limits of units opened while a nido defect's repair took it."
  #{"improvement-sweep" "recovery" "merge-lane"})

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :Resource]]}
  exclusive
  "The Resource `resource` names when it is one of the catalogue's exclusives — {:name :scope
   :clutch :capacity 1 :held-by :job}, released when the Job holding it is Held or terminal — else
   nil, a resource whose capacity is declared elsewhere."
  [resource]
  (when (string? resource)
    (when (exclusives (first (str/split resource #"/" 2)))
      {:name resource :scope :clutch :capacity 1 :held-by :job})))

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

(def ^:private cpu-static
  "The centicores (100 is one core) a Job of each JobType requests before its rows measure more:
   about what one of its Attempts keeps busy, read off the rows measured by 2026-12-25 — a fukan
   check's JVM about two cores over its run, a test suite's shards four or more (a suite that knows
   its shard count declares its own), an agent that edits and builds two, and half a core for a Job
   that does little but wait on its model: a judge, an agent call, a dispose turn, a board title.
   Any other JobType one."
  {:fukan-check 200 :test-suite 400 :agent 200 :review-fixer 200
   :agent-call 50 :review-judge 50 :dispose 50 :board-title 50})

(def ^:private cpu-default 100)

(def ^:private cpu-unmeasured
  "The JobTypes that request their static figure whatever their rows measured. An agent's Attempt,
   a model call and a review loop spend most of their run waiting on a model, and each holds its
   reservation for the whole run, so a peak reached while it built would reserve those cores
   through every wait. The gate already admits on the host's measured load, which covers such a
   burst while it happens, and what one starts as a Job of its own — a test suite, a fukan check —
   holds a lease of its own.
   A fukan check reads its sources in several runs side by side, a burst of up to ten cores in a
   run that keeps about two busy: reserving that burst throughout would leave room for one check
   on a machine that runs four."
  #{:agent :review-fixer :agent-call :review-judge :dispose :board-title :review :fukan-check})

(defn ^{:malli/schema [:=> [:cat [:or :keyword :string] [:sequential :map]] :Request]}
  cpu-request
  "JobType `job-type`'s CPU Request, in centicores, given its AccountingRows of the last fourteen
   days: its static figure (`cpu-static`), raised to the 95th-percentile (nearest rank) of the
   `:usage :cpu-pct` its rows measured once five rows measured one — never lowered by them. Every
   such reading is partial, the peak of a decaying average sampled now and then over a membership
   reconstructed, so it is a lower bound on what the Job used: it may raise the request, never
   take it below the static figure. A JobType in `cpu-unmeasured` is never raised."
  [job-type rows]
  (let [static (get cpu-static (keyword job-type) cpu-default)
        peaks  (->> (if (cpu-unmeasured (keyword job-type)) [] rows)
                    (keep #(let [v (get-in % [:usage :cpu-pct :value])] (when (int? v) v)))
                    sort vec)]
    {:resource "cpu"
     :amount (if (>= (count peaks) min-measured)
               (max static (nth peaks (dec (long (Math/ceil (* 0.95 (count peaks)))))))
               static)}))

(defn ^{:malli/schema [:=> [:cat :string [:vector :Owner] :map] :AccountingRow]}
  session-row
  "The one AccountingRow of a Session's Enclosure, folded when a down of the Session is committed:
   what its chat was metered at — `measured`'s :conversations (tokens by model and kind, per
   conversation the chat ran), why some of them did not read (:unread) and :usage — and how long it
   was up (:up-ms). Each of its services is a Job with a row of its own."
  [session owners measured]
  (cond-> {:session       session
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
           :usage         (or (:usage measured) {})}
    (:unread measured) (assoc :unread (:unread measured))))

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

(defn ^{:malli/schema [:=> [:cat :string :string :map] :boolean]}
  stray-meter?
  "Whether `command`, sent on stream `stream` under `key`, reports an Attempt's end with a meter
   under another key than that Attempt's own, outcome/<stream>/<job>/<attempt>. A core takes no
   such command: a key is decided once, so an Attempt whose meter comes under one key alone is
   metered once, even where its Job has left the stream and nothing is held to compare with."
  [stream key {:keys [command job attempt measured]}]
  (and (= :record-outcome command)
       (some? measured)
       (not= key (str "outcome/" stream "/" job "/" attempt))))

(defn ^{:malli/schema [:=> [:cat :AccountingRow :map] :AccountingRow]}
  metered-row
  "AccountingRow `row` amended by a meter that arrived after it was folded (`amendment`, a
   :job-metered event's :conversations and :usage): its tokens added under each conversation, its
   usage merged as an Attempt's is (`merge-usage`: consumption summed, levels the larger)."
  [row {:keys [conversations usage]}]
  (-> row
      (update :conversations #(merge-with add-tokens (or % {}) (or conversations {})))
      (update :usage #(merge-usage (or % {}) (or usage {})))))
