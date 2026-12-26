(ns nido.core.buffer
  "A workstream's conductor, as the core runs it: every outcome and ask of its units reaches it,
   and only it decides what runs next.

   Two halves. The RULES decide what needs no judgement, from committed state alone:
     - a conductor job that asked has its ask raised to the person, bound to its own call: a
       conductor never answers a conductor's ask
     - a resolved job is resumed as soon as the domain admits it (a conductor job once no
       other conductor job runs)
     - while the inbox holds anything and no conductor job runs or waits to resume, a conductor
       job is started that hears all of it — at once when the inbox holds a person's input, and
       otherwise only while fewer than `:wake-cap` conductor jobs hearing no person's input run
       across every workstream, in the order the wakes became owed
     - once the last `:max-failures` conductor jobs failed, a stop ask is raised to the person;
       nothing wakes that conductor until the person answers it, a person's input included
     - a conductor job the host refused resources to (`d/exhausted?`) is no failure: it stays
       open, admitted to its next Attempt only after a doubling backoff, and raises nothing
     - a unit whose session is not what it should be gets a provisioning attempt recorded, which
       core-provision then makes — but a destroy, which the reaper records and makes
     - a watch whose condition the core decides — over its workstream's state, another
       workstream's or the time — is fired once it holds, and any watch once it lapses; between
       commits the rules wait no longer than the next moment one can come to fire
     - the steps of the landing queue that are owed (`nido.core.landing/owed`) are each opened as
       a command Job, on every commit and once the earliest landing backoff ends
   Each rule's command is keyed, so the same state seen twice issues nothing twice, and each is
   checked against the domain before it is sent, so a rule never commits a refusal.

   The JUDGEMENT is the conductor job's: an agent with the conductor tools (this namespace's
   -main), which act only through core-api: answer or return a unit's call, raise an operator ask
   (decision-ready, binding the calls it consolidates), withdraw one whose premise moved, open a
   unit the person granted, start a unit's job, settle an unknown. One reaches the ledger: when
   the person's word sends a landing back for rework, send_back records it by running nido's
   send-back verb, which commits it through the core with the asks it supersedes. Anything only
   the person can decide it asks through the ask tool, and the first rule raises that.

   Asleep, nothing here runs: the rules run per commit, and a conductor job per wake. Loads under
   bb as well, because the tools run under bb."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io]
            [nido.core.ask-tool :as ask-tool]
            [clojure.string :as str]
            [nido.core.api :as api]
            [nido.core.domain :as d]
            [nido.core.job :as job]
            [nido.core.landing :as landing]
            [nido.core.policy :as policy]
            [nido.core.rebase :as rebase]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]))

;; ── the rules ────────────────────────────────────────────────────────────────

(defn- conductor-jobs [state]
  (filter #(and (nil? (:unit %)) (nil? (:owner %))) (vals (:jobs state))))

(defn- call-bound? [state job-id]
  (some #(contains? (:binds %) job-id) (d/awaiting-person state)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} person-input?
  "Whether `state`'s inbox holds a person's input."
  [state]
  (boolean (some #(d/person-input-kinds (:kind %)) (vals (:inbox state)))))

(defn ^{:malli/schema [:=> [:cat :map :int] :boolean]} wake-owed?
  "Whether `state` owes its conductor a wake: its inbox holds an item not quieted by a
   dismissal that was undone, it is not closed, no conductor job runs or waits to resume, and it is not stopped."
  [state max-failures]
  (boolean (and (some (complement :quiet?) (vals (:inbox state)))
                (not (:closed? state))
                (not (:conductor-stopped? state))
                (< (:conductor-failures state 0) max-failures)
                (not-any? #(#{:running :resolved} (:status %)) (conductor-jobs state)))))

(defn ^{:malli/schema [:=> [:cat :map] :int]} background-running
  "How many of `state`'s conductor jobs run hearing no person's input."
  [state]
  (count (filter #(and (= :running (:status %))
                       (not-any? (fn [i] (d/person-input-kinds (:kind i))) (vals (:hears %))))
                 (conductor-jobs state))))

(defn- wake
  "The keyed start of the conductor job `state` is owed. Its spec is nil when `spec-fn` gives none
   — a drain whose coordinator brief could not be read — and such a wake is WITHHELD: marked
   `:withheld?`, never sent, so nothing is committed under its key and a later pass decides it again."
  [{:keys [spec-fn]} ws state pos]
  (let [job (str "conductor-" pos)
        items (vals (:inbox state))
        spec  (spec-fn ws job state (sort-by :id items))]
    (cond-> {:key (str "buffer/wake/" job)
             :command {:command :start-job :job job :unit nil
                       :hears (vec (sort (map :id items)))
                       :spec spec}}
      (nil? spec) (assoc :withheld? true))))

(defn- stop-content [n]
  {:question "This workstream's conductor has stopped. Wake it again?"
   :explored (str "Its last " n " conductor jobs failed, so nothing wakes it; "
                  "what it had yet to hear is still in its inbox.")
   :options [{:option "Wake it" :consequence "Its next job hears the whole inbox."}]
   :recommendation "Read why the jobs failed first, then answer to wake it."})

(defn- overtaken?
  "Whether a conductor job of `state` started after conductor job `t` last asked: the workstream has
   gone on without what `t` asked. One that started while `t` waited on an earlier question of its
   own overtook nothing `t` asks once resumed. A call is raised in the commit after it is asked,
   before the next wake, so only one the core once failed to raise reads so."
  [state t]
  (boolean (some #(>= (:started % 0) (:asked-before t (inc (:started t 0)))) (conductor-jobs state))))

(defn- calls-for-the-person
  "The jobs whose own call the rules put to the person: a conductor's that no later one overtook —
   and, closed between phases, every job's, a unit's and an overtaken one's too, no conductor being
   woken there to dispose of it or to ask again. None on a workstream closed for good or discarded,
   where nobody answers."
  [state]
  (let [unraised (fn [jobs] (filter #(and (= :asked (:status %)) (not (call-bound? state (:id %))))
                                    (sort-by :id jobs)))]
    (cond
      (:discarded? state)                    nil
      (not (:closed? state))                 (remove #(overtaken? state %) (unraised (conductor-jobs state)))
      (= :between-phases (:closed-as state)) (unraised (vals (:jobs state))))))

(defn- candidates
  "The commands the rules would issue for `state`, in order, before admission is checked. The
   wake is among them only when `:wakes?` is not false."
  [{:keys [max-failures wakes?] :as opts} ws state pos]
  (concat
   (for [t (calls-for-the-person state)
         :let [call (:call t)]]
     {:key (str "buffer/raise/" (:id t) "/" (:id call))
      :command {:command :raise-operator-ask
                :ask (str "ask " (:id t) " " (:id call))
                :binds [(:id t)]
                :concerns nil
                :content (select-keys call ask-tool/content-keys)}})
   (for [t (sort-by :id (filter #(= :resolved (:status %)) (vals (:jobs state))))]
     {:key (str "buffer/resume/" (:id t) "/" (:attempt t) "/" pos)
      :command {:command :resume-job :job (:id t)}})
   (when (and (>= (:conductor-failures state 0) max-failures) (not (:conductor-stopped? state)))
     [{:key (str "buffer/stop/" pos)
       :command {:command :raise-conductor-stop :ask (str "conductor stopped " pos)
                 :content (stop-content max-failures)}}])
   ;; A trigger's unit starts on its instructions once its session is up; admission refuses
   ;; it while anything else holds the unit, and the next commit offers it again, as a command
   ;; of its own: a refusal the writer keeps answers only the state it was offered over.
   (for [{:keys [unit job spec]} (d/first-jobs-owed state)]
     {:key (str "buffer/first/" ws "/" unit "/" pos)
      :command {:command :start-job :job job :unit unit :spec spec}})
   (when (and (not (false? wakes?)) (wake-owed? state max-failures))
     (remove :withheld? [(wake opts ws state pos)]))))

(defn- ^{:malli/schema [:=> [:cat :map :int] :boolean]} backing-off?
  "Whether `state`'s conductor waits out a backoff at `now` (epoch ms): its last jobs were refused
   resources by the host, and its retry time has not come."
  [state now]
  (boolean (some-> (:conductor-retry-at state) (> now))))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :map] [:sequential :string]] [:sequential :map]]} wakes
  "The conductor wakes to issue across every workstream: `states` is {ws {:state :pos}} as last
   committed, `owed-order` the workstreams in the order their wakes became owed. A wake for an
   inbox holding a person's input is issued at once; the rest only while fewer than `:wake-cap`
   conductor jobs hearing no person's input run, in `owed-order`. A workstream backing off at
   `:now` (`backing-off?`) is woken by neither, a person's input included: the host refused the
   last run resources, and a person's message does not give them back. A wake whose spec could not
   be made is answered `:withheld?`, for the caller to leave unsent and decide again; it takes no
   place under the cap, which passes to the next workstream in `owed-order`."
  [{:keys [max-failures wake-cap now] :or {wake-cap (policy/of [:conductor :wake-cap])} :as opts} states owed-order]
  (let [owed (filter #(and (wake-owed? (:state (states %)) max-failures)
                           (not (and now (backing-off? (:state (states %)) now))))
                     owed-order)
        {person true other false} (group-by #(person-input? (:state (states %))) owed)
        running (reduce + (map (comp background-running :state) (vals states)))
        wake-of (fn [ws] (let [{:keys [state pos]} (states ws)] (assoc (wake opts ws state pos) :ws ws)))]
    (concat (map wake-of person)
            (loop [[ws & more :as left] other, room (max 0 (- wake-cap running)), out []]
              (if (or (empty? left) (zero? room))
                out
                (let [w (wake-of ws)]
                  (recur more (if (:withheld? w) room (dec room)) (conj out w))))))))

(defn ^{:malli/schema [:=> [:cat :map :string :map :int] [:sequential :map]]} decisions
  "The keyed commands the rules issue for workstream `ws` at committed `state` (position `pos`),
   each one admitted by the domain against the state the ones before it leave."
  [opts ws state pos]
  (loop [state state, [c & more] (candidates opts ws state pos), out []]
    (if-not c
      out
      (let [[s _ refused] (d/step state (:command c))]
        (if refused
          (recur state more out)
          (recur s more (conj out (assoc c :ws ws))))))))

(defn- checked
  "`envelope` when the domain admits its command against `state` at `now`, else nil — a rule never
   commits a refusal."
  [state now envelope]
  (let [[_ _ refused] (d/step state (assoc (:command envelope) :now now))]
    (when-not refused envelope)))

;; ── the core's own rebases ───────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :map]] [:sequential :map]]} rebases
  "The keyed commands opening the core's own rebases over `states` ({ws {:state :pos}}, as last
   committed): for each unit `d/core-rebases-due` names at `:now`, one Job on the command executor
   running `(rebase-argv ws unit onto)` — nido's rebase step, as the caller says it — onto the
   newest noted main of the unit's project [core-opens-the-rebase-due]. Each is keyed and named by
   the position it was decided at: a try that ended moved it, so the next is another Job. None
   without a `:rebase-argv`."
  [{:keys [rebase-argv now]} states]
  (when rebase-argv
    (for [[ws {:keys [state pos]}] (sort-by key states)
          {:keys [unit onto]} (d/core-rebases-due state now)
          :let [job (str unit " rebase " pos)
                envelope (checked state now
                                  {:ws ws :key (str "buffer/rebase/" ws "/" job)
                                   :command {:command :start-job :job job :unit unit
                                             :spec {:executor d/command-executor :job-type d/core-rebase
                                                    :argv (vec (rebase-argv ws unit onto)) :rebase-onto onto
                                                    :cwd (get-in state [:units unit :session :cwd])}}})]
          :when envelope]
      envelope)))

(defn- next-rebase-in
  "Milliseconds from `now` until the next wait after a try of a rebase ends (`rebase/next-due`), or
   nil when none is waited for."
  [states now]
  (some-> (rebase/next-due (update-vals states :state) now) (- now) inc))

;; ── the landing queue ────────────────────────────────────────────────────────

(defn- plain
  "{ws state} of `states` ({ws {:state :pos}})."
  [states]
  (update-vals states :state))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :map]] [:sequential :map]]} landings
  "The commands the landing queue owes over `states` ({ws {:state :pos}}) at `:now`: for each step
   `landing/owed` answers, the opening of one Job on the command executor, running the argv
   `:landing-argv` (fn [ws unit step]) names — a verb of the release the core runs, never of the
   worktree it lands. Each is admitted by the domain against the state it was read from, and keyed
   by that state's position, so the same state seen twice opens it once. `:upgrade-ready?`
   (fn [commit]) says whether the release of a landed commit has what it goes on from (default: it
   has). Without `:landing-argv` nothing is landed here."
  [{:keys [now landing-argv upgrade-ready?] :or {upgrade-ready? (constantly true)}} states]
  (when landing-argv
    (for [{:keys [ws unit step]} (landing/owed (plain states) now upgrade-ready?)
          :let [{:keys [state pos]} (states ws)
                job (str (name step) " landing " unit " " pos)
                c   (checked state now
                             {:ws ws :key (str "buffer/landing/" ws "/" job)
                              :command {:command :start-job :job job :unit unit :landing step
                                        :spec {:executor :command
                                               :job-type (case step :prepare :landing-prepare :land :landing)
                                               :argv (vec (landing-argv ws unit step))
                                               :cwd (get-in state [:units unit :session :cwd])
                                               :deadline-ms (policy/of [:landing (case step :prepare :prepare-budget-ms
                                                                                       :land :budget-ms)])}}})]
          :when c]
      c)))

(defn- next-landing-in
  "Milliseconds from `now` until the next landing backoff among `states` ends, which no commit
   announces, or nil when none is pending."
  [states now]
  (some-> (landing/next-due (plain states) now) (- now) inc))

;; ── the dispatcher ───────────────────────────────────────────────────────────
;;
;; Every Job opens Pending under its Owner, and the dispatcher alone moves it on: admitted once
;; every Request it makes fits what the catalogue has free, Starved — kept waiting, never turned
;; away — while one does not, and Aborted once a clock core-job keeps has run out. The catalogue's
;; clutch-scope resources are counted here, over every stream as last committed: a resource's
;; capacity is what the limits of the unit a Job works for declare — a trigger's :max-in-flight
;; for its fires' units — and what is held of it is the Jobs
;; holding it, a Job holding its Requests while it is admitted and running, never while Held.
;; The catalogue's exclusives (`job/exclusive`) have a capacity of one each and are counted here
;; too, held as any other Request: by a Job while it is admitted and running, never by a stream
;; between its Jobs [exclusive-not-capacity]. A Job is admitted on all of its Requests at once or on none
;; [whole-request-admission].
;; Waiting Jobs are considered oldest-opened first, so a trigger's waiting fires are admitted in
;; the order they arrived as units of its resource free, none fired again. A Job that requests
;; nothing is admitted in the commit that opens it (`nido.core.domain`), so it never waits here.

(defn- capacity
  "The capacity of `resource` that Job `t` of `state` is admitted against: one, for an exclusive
   of the catalogue, else what the limits of the unit it works for declare, or nil."
  [state t resource]
  (if (job/exclusive resource)
    1
    (get-in state [:units (:unit t) :limits :capacity])))

(defn- unit-resource
  "The clutch-scope resource unit `u` of `state` declares in its limits — a trigger's in-flight
   resource — or nil."
  [state u]
  (when u (get-in state [:units u :limits :resource])))

(defn- unit-holds?
  "Whether open unit `u` of `state` holds a unit of its limits' resource now
   [max-in-flight-at-dispatch]: from its first Job's admission until it ends, except while its
   latest Job is Held — or resumed from Held and not yet admitted again (its last Attempt ended
   it Held), when it takes the unit again as that Job is admitted. A latest Job waiting for any
   other reason — never admitted yet, refused resources for an Attempt, or an admission given
   back before its Attempt began — was never Held, so the unit keeps its unit through the wait. A
   Job with no :machine reads as admitted."
  [state u]
  (let [unit (get-in state [:units u])
        js   (filter #(and (= u (:unit %)) (not (d/core-rebase? %))) (vals (:jobs state)))
        latest (last (sort-by :started js))
        admitted? #(or (nil? (:machine %)) (seq (get-in % [:machine :admissions])))
        resumed-from-held? (fn [t]
                             (let [{:keys [admissions attempts]} (:machine t)]
                               (and (not (:given-back (peek admissions)))
                                    (= :held (:ended (peek attempts))))))]
    (boolean
     (and (= :open (:status unit))
          latest
          (some admitted? js)
          (case (get-in latest [:machine :state])
            :held               false
            (:pending :starved) (not (resumed-from-held? latest))
            true)))))

(defn- held-of
  "{resource amount} held across `states` ({ws {:state}}): one unit of its resource for every
   unit that holds one (`unit-holds?`), and every other Request of an admitted, running Job."
  [states]
  (let [by-job (for [{:keys [state]} (vals states) t (vals (:jobs state))
                     :when (= :running (get-in t [:machine :state]))
                     :let [own (unit-resource state (:unit t))]
                     r (get-in t [:machine :requests])
                     :when (not= own (:resource r))]
                 r)
        by-unit (for [{:keys [state]} (vals states) u (keys (:units state))
                      :let [res (unit-resource state u)]
                      :when (and res (unit-holds? state u))]
                  {:resource res :amount 1})]
    (reduce (fn [a {:keys [resource amount]}] (update a resource (fnil + 0) amount))
            {} (concat by-job by-unit))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} machine-scope?
  "Whether Request `r` is of a machine-scope resource — the memory and the CPU every agent Job
   requests — held through Platform's cross-process gate, because several clutches share a
   machine, rather than counted here."
  [r]
  (contains? #{"memory" "cpu"} (:resource r)))

(defn- machine-start
  "What Job `t` of stream `state` asks of the machine's gate as one start, deciding its memory and
   its CPU at once [whole-request-admission]: {:kind :type :class}, :class the admission class its
   committed state stamps it with (`d/admission-class`), :arrival its place in line
   (`d/arrival`) — the arrival the gate orders it by, as `dispatch-order` does [order-is-class-then-arrival] — with :cpu — the centicores it requests —
   and :declared? where its opener declared them, so the machine port takes them as they are rather
   than raising them to what its JobType measured, and :cap-bytes, the memory cap of the Enclosure
   its opener starts it in, where its memory Request names one — what the gate requests for a kind
   it holds no measurement of [request-is-the-kinds-peak] — and :request-bytes, the memory its
   opener declared it takes, in place of any measurement. Nil for a Job with no machine-scope
   Request."
  [state t]
  (let [rs  (filter machine-scope? (get-in t [:machine :requests]))
        mem (some #(when (= "memory" (:resource %)) %) rs)
        cpu (some #(when (= "cpu" (:resource %)) %) rs)]
    (when (seq rs)
      (cond-> {:kind (:kind mem :agent-run) :type (d/job-type t) :class (d/admission-class state t)}
        (int? (d/arrival t))     (assoc :arrival (d/arrival t))
        (pos-int? (:amount cpu)) (assoc :cpu (:amount cpu))
        (:declared? cpu)         (assoc :declared? true)
        (pos-int? (:cap-bytes mem)) (assoc :cap-bytes (:cap-bytes mem))
        (and (:declared? mem) (pos-int? (:amount mem))) (assoc :request-bytes (:amount mem))))))

(defn- lease-key
  "The key the machine port holds Job `t` of stream `ws`'s machine-scope Requests under: one per
   admission, so a Job Held and admitted again takes its memory again. An admission it gave back
   (:given-back) is not counted: the Job is asked for again under the key it was asked by, where
   the gate keeps its place [order-is-class-then-arrival]."
  [ws t]
  (str ws "/" (:id t) "/" (count (remove :given-back (get-in t [:machine :admissions])))))

(defn- given-back
  "How many admissions Job `t` gave back: each makes its next admission a command of its own."
  [t]
  (count (filter :given-back (get-in t [:machine :admissions]))))

(declare parent-lease-key)

(defn- machine-held
  "{lease-key {:kind :type :class :cpu :declared? :cap-bytes :request-bytes :parent :enclosure}} — the start every admitted, running
   Job of `states` holds on the machine's gate now (`machine-start`), with the lease key of the
   Job owning it (`parent-lease-key`), where one does, and the Enclosure its Attempt's record names
   once committed, whose members the lease covers. What the machine port keeps leased — taking
   again one it does not hold, a Job admitted by a core before this one — and every other lease it
   holds it releases."
  [states]
  (into {}
        (for [[ws {:keys [state]}] states
              t (vals (:jobs state))
              :when (= :running (get-in t [:machine :state]))
              :let [start (machine-start state t)]
              :when start
              :let [parent (parent-lease-key states ws t)]]
          [(lease-key ws t) (cond-> start
                              parent                  (assoc :parent parent)
                              (d/attempt-recorded? t) (assoc :enclosure (get-in t [:launch :enclosure])))])))

(defn- parent-lease-key
  "The lease key of the machine-scope Request the Job owning `t` holds now — the allocation `t` was
   opened from inside, which `t`'s own lease nests in [nested-work-runs-on-its-allocation] — or nil
   for a Job no admitted, running Job owns. Nesting follows the owning Job, never the thread or
   process that takes the lease."
  [states ws t]
  (let [owner (or (get-in t [:machine :owner]) (:owner t))]
    (when (= :job (:kind owner))
      (when-let [p (get-in states [ws :state :jobs (:id owner)])]
        (when (and (= :running (get-in p [:machine :state]))
                   (some machine-scope? (get-in p [:machine :requests])))
          (lease-key ws p))))))

(defn- memory-waiting?
  "Whether a Job of `states` waits with a machine-scope Request: what frees the machine's memory
   or cores — another clutch's lease ending, a host's pressure or load easing — commits nothing
   here, so the dispatcher asks again on a timer while one waits."
  [states]
  (some (fn [{:keys [state]}]
          (some #(and (#{:pending :starved} (get-in % [:machine :state]))
                      (some machine-scope? (get-in % [:machine :requests])))
                (vals (:jobs state))))
        (vals states)))

(def ^:private admission-rank
  "Each admission class's place in the gate's order, first admitted first
   [order-is-class-then-arrival]."
  {:person 0 :unit 1 :background 2})

(defn- dispatch-order
  "The waiting — Pending or Starved — Jobs of `states` ({ws {:state :pos}}) as [ws t], in the order
   the dispatcher considers them, the gate's [order-is-class-then-arrival]: nested in the lease of
   the Job owning it before not nested, then by admission class (`d/admission-class`) — :person,
   :unit, :background — then oldest-opened first. The one order `dispatch` asks in and `queues`
   numbers."
  [states]
  (sort-by (fn [[ws t]]
             (let [state (:state (states ws))]
               [(if (parent-lease-key states ws t) 0 1)
                (get admission-rank (d/admission-class state t) (count admission-rank))
                (d/arrival t)
                ;; between Jobs opened together, by the lease key the gate breaks the tie by
                (lease-key ws (update-in t [:machine :admissions] conj {}))]))
           (for [[ws {:keys [state]}] states
                 t (vals (:jobs state))
                 :when (#{:pending :starved} (get-in t [:machine :state]))]
             [ws t])))

(defn- barred?
  "Whether waiting Job `t` of stream `ws` is one the dispatcher asks nothing for yet at `now`: a
   conductor's waiting out its backoff, a unit's whose unit has unknowns still to settle, or a
   unit's the domain refuses to admit — one its unit's rebase comes before."
  [states now [ws t]]
  (let [state (:state (states ws))]
    (boolean (or (and (nil? (:unit t)) (nil? (:owner t)) (backing-off? state now))
                 (and (:unit t)
                      (or (seq (get-in state [:units (:unit t) :unknowns]))
                          (nil? (checked state now {:command {:command :admit-job :job (:id t)}}))))))))

(defn- next-in-lane
  "The waiting Job of `waiting` ([ws t] …) the merge lane goes to next, as [ws job-id], or nil: the
   one opened first, whatever its class, so landings are admitted in the order they were opened
   [lane-admits-in-arrival-order]: by the position of the commit that opened it, which tells apart
   two opened in one millisecond. A Job opened before Jobs carried that position is older than
   every one that does, and those are ordered by their clock."
  [waiting]
  (->> waiting
       (filter (fn [[_ t]] (some #(= "merge-lane" (:resource %)) (get-in t [:machine :requests]))))
       (sort-by (fn [[ws t]] (let [pos (get-in t [:machine :opened-pos])]
                               [(if pos 1 0) (or pos 0) (get-in t [:machine :opened-at] 0) (lease-key ws t)])))
       first
       ((fn [[ws t]] (when t [ws (:id t)])))))

(def ^:private memory-retry-ms
  "How soon the dispatcher asks the machine's gate again while a Job waits on its memory or CPU."
  (policy/of [:machine :gate-retry-ms]))

(defn- dispatch
  "The admissions, starvations and expiries to issue at `now` over `states` ({ws {:state :pos}}):
   each waiting Job, in the gate's order [order-is-class-then-arrival] — nested in a lease before
   not nested, then by admission class (:person, :unit, :background), then oldest-opened first —
   admitted when every Request fits what is free once those admitted before it are counted — its
   machine-scope ones when `hold!` (fn [lease-key start]), `start` its `machine-start` with
   :parent, the lease key of the Job owning it where one holds a lease, takes them from the
   machine's gate at once as one start — else Starved (once per wait), or, where `hold!` answers
   {:never-fits why}, ended with that, or, where it answers {:shut-out? true}, Starved holding back none; each Job whose :budget or
   schedule-to-start has run out, expired.

   Once the gate has refused a Job requesting CPU in a pass, no Job after it in that order requesting
   CPU that is not nested in a lease is asked of it in that pass, so a large request is never
   overtaken by a stream of smaller ones [cpu-admission]; a nested one is still asked, since its
   parent waits on it. Such a Job fits at last, as what runs ends: the gate clamps a request for CPU
   to its capacity and admits one whatever it reads while nothing reserves CPU. One the gate says
   only what is up keeps out — sessions, whose memory no end frees — would hold the rest until a
   person stopped one, so the pass goes on past it, each Job after it asked as if it were not there.

   A Job requesting the merge lane is Starved while one opened before it waits for the lane too
   (`next-in-lane`), whatever either's class.

   A unit's Job its unit's rebase comes before (`d/step` refuses its admission) is passed over too:
   it takes no lease and is not Starved, and the commit that ends the rebase has it considered again.

   A Job that `ended?` (fn [ws job]) says has ended since `states` was read is passed over: no lease
   is taken for it and no command issued. What it requests is counted all the same, since it may
   have been admitted first and its unit hold that still; the next pass, over the state
   it ended in, counts what is really held.

   An admission and an expiry are keyed by the position of the stream state they were decided on.
   The writer decides over what is committed by then and keeps a refusal under its key, so one
   refused for what a commit not yet read did is repeated only until the stream moves, and is then
   a new command. Issued twice, the second is refused: a Job admitted no longer waits, and one
   expired has ended."
  [states now hold! & [ended?]]
  (let [;; A barred Job waits unadmitted, holding no lease.
        waiting (remove #(barred? states now %) (dispatch-order states))
        lane    (next-in-lane waiting)]
    (concat
     (loop [[[ws t] & more] waiting, held (held-of states), out [], cpu-refused? false]
       (if-not t
         out
         (let [{:keys [state pos]} (states ws)
               all   (get-in t [:machine :requests])
               start (machine-start state t)
               parent (parent-lease-key states ws t)
               ;; Behind a Job ahead of it the gate refused CPU to, a Job not nested asks nothing of it.
               behind? (and cpu-refused? (:cpu start) (nil? parent))
               ;; A unit already holding its resource takes no second unit of it for its next Job.
               kept  (when (unit-holds? state (:unit t)) #{(unit-resource state (:unit t))})
               reqs  (vec (remove #(or (machine-scope? %) (contains? kept (:resource %))) all))
               free  (into {} (for [{:keys [resource]} reqs
                                    :let [cap (capacity state t resource)]
                                    :when cap]
                                [resource (- cap (get held resource 0))]))
               ;; an admission given back is asked for again as a new command, never answered by
               ;; the one that admitted it before
               settled (or (get-in state [:units (:unit t) :unknowns-settled]) 0)
               ;; …and so is one a unit's unknown refused, once the unit's unknowns settled
               k     (cond-> (str (:id t) "/" (:attempt t))
                       (pos? (given-back t)) (str "/g" (given-back t))
                       (pos? settled)        (str "/u" settled))]
           ;; The machine's memory and CPU are asked last, once every count fits, so no lease is
           ;; taken for a Job that would starve on a count anyway.
           (let [count-in #(reduce (fn [h {:keys [resource amount]}] (update h resource (fnil + 0) amount)) % reqs)
                 over?    (boolean (and ended? (ended? ws (:id t))))
                 in-turn? (or (not-any? #(= "merge-lane" (:resource %)) reqs) (= lane [ws (:id t)]))
                 counted? (and in-turn? (job/fits? reqs free))
                 leased?  (and (not over?) counted? (not behind?)
                               (or (nil? start)
                                   (hold! (lease-key ws (update-in t [:machine :admissions] conj {}))
                                          (cond-> start parent (assoc :parent parent)))))
                 never    (:never-fits leased?)
                 ;; Kept out by sessions alone: it waits, and those behind it are still asked for.
                 shut-out? (:shut-out? leased?)]
             (cond
               over?
               (recur more (count-in held) out cpu-refused?)

               ;; The host could never cover what it requests: it ends, saying so, and holds back none.
               never
               (recur more held
                      (conj out (checked state now {:ws ws :key (str "dispatch/never-fits/" ws "/" k "@" pos)
                                                    :command {:command :expire-job :job (:id t) :clock :never-fits :why never}}))
                      cpu-refused?)

               (and leased? (not shut-out?))
               (recur more
                      (count-in held)
                      (conj out (checked state now {:ws ws :key (str "dispatch/admit/" ws "/" k "@" pos)
                                                    :command {:command :admit-job :job (:id t)}}))
                      cpu-refused?)
               :else
               (recur more held
                      (conj out (when (= :pending (get-in t [:machine :state]))
                                  (checked state now {:ws ws :key (str "dispatch/starve/" ws "/" k)
                                                      :command {:command :starve-job :job (:id t)}})))
                      (or cpu-refused? (boolean (and counted? (:cpu start) (not behind?) (not shut-out?))))))))))
     (for [[ws {:keys [state pos]}] states
           t (vals (:jobs state))
           :let [clock (some-> (:machine t) (job/expired now))]
           :when clock]
       (checked state now {:ws ws :key (str "dispatch/expire/" ws "/" (:id t) "/" (name clock) "@" pos)
                           :command {:command :expire-job :job (:id t) :clock clock}})))))

;; ── the queues, as the dispatcher counts them ───────────────────────────────

(defn- queue-job
  "Job `t` of stream `ws` as a queue names it: its stream, id, JobType and unit."
  [ws t]
  (cond-> {:ws ws :job (:id t) :type (d/job-type t)}
    (:unit t) (assoc :unit (:unit t))))

(defn- capacities
  "{resource capacity} over `states`: one for each of the catalogue's exclusives named in a Request,
   and what the limits of each unit declare for its resource. Memory and CPU have none here — the
   machine's gate decides them."
  [states]
  (merge
   (into {} (for [{:keys [state]} (vals states)
                  u (vals (:units state))
                  :let [{:keys [resource capacity]} (:limits u)]
                  :when (and resource capacity)]
              [resource capacity]))
   (into {} (for [{:keys [state]} (vals states)
                  t (vals (:jobs state))
                  r (get-in t [:machine :requests])
                  :when (job/exclusive (:resource r))]
              [(:resource r) 1]))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:vector :map]]}
  queues
  "The catalogue as the dispatcher counts it over `states` ({ws {:state :pos}}, as last committed)
   at `now` (epoch ms): one entry per resource a Job holds or waits on, by resource name —
   {:resource :capacity :held :holders :waiting}, plus :machine-scope? for memory and CPU, whose
   capacity and count are the machine's gate's and so absent here; a holder or waiter of CPU
   carries the :amount its Job requests, in centicores, before the machine port raises it to what
   its JobType measured.

   :holders are what `held-of` counts: a running Job's Requests (:by :job, :since its admission),
   a unit holding its limits' resource (:by :unit, through its latest Job). :waiting are the Pending and Starved Jobs in the order
   the dispatcher considers them (`dispatch-order`: nested first, then by admission class, then
   oldest-opened first) — each under every resource it still needs (one its unit already
   holds is not), with its :position in that one order across the catalogue — a Job the dispatcher
   asks nothing for yet (`barred?`) after every one it asks for — its admission :class,
   its :since (opened at), and :backing-off? for a conductor Job waiting out a refusal, which the
   dispatcher skips until its retry time."
  [states now]
  (let [held  (held-of states)
        caps  (capacities states)
        add   (fn [m [res k x]] (update-in m [res k] (fnil conj []) x))
        holds (concat
               (for [[ws {:keys [state]}] states
                     t (vals (:jobs state))
                     :when (= :running (get-in t [:machine :state]))
                     :let [own (unit-resource state (:unit t))]
                     r (get-in t [:machine :requests])
                     :when (not= own (:resource r))]
                 [(:resource r) :holders
                  (cond-> (assoc (queue-job ws t) :by :job
                                 :since (:from (peek (get-in t [:machine :admissions]))))
                    (= "cpu" (:resource r)) (assoc :amount (:amount r)))])
               (for [[ws {:keys [state]}] states
                     u (keys (:units state))
                     :let [res (unit-resource state u)]
                     :when (and res (unit-holds? state u))
                     :let [t (last (sort-by :started (filter #(and (= u (:unit %)) (not (d/core-rebase? %)))
                                                             (vals (:jobs state)))))]]
                 [res :holders (assoc (queue-job ws t) :by :unit)]))
        ;; What the dispatcher asks for nothing of yet comes after all it asks for.
        order (sort-by #(barred? states now %) (dispatch-order states))
        waits (for [[i [ws t]] (map-indexed vector order)
                    :let [state (:state (states ws))
                          kept  (when (unit-holds? state (:unit t)) #{(unit-resource state (:unit t))})]
                    r (get-in t [:machine :requests])
                    :when (not (contains? kept (:resource r)))]
                [(:resource r) :waiting
                 (cond-> (assoc (queue-job ws t) :position (inc i)
                                :class (d/admission-class state t)
                                :state (get-in t [:machine :state])
                                :since (get-in t [:machine :opened-at]))
                   (and (nil? (:unit t)) (nil? (:owner t)) (backing-off? state now))
                   (assoc :backing-off? true)
                   (= "cpu" (:resource r)) (assoc :amount (:amount r)))])
        by-res (reduce add {} (concat holds waits))]
    (vec (for [res (sort (keys by-res))
               :let [{:keys [holders waiting]} (by-res res)
                     machine? (machine-scope? {:resource res})]]
           (cond-> {:resource res
                    :holders  (vec holders)
                    :waiting  (vec (sort-by :position waiting))}
             machine?                  (assoc :machine-scope? true)
             (not machine?)            (assoc :held (get held res 0))
             (and (not machine?) (caps res)) (assoc :capacity (caps res)))))))

(defn- next-expiry-in
  "Milliseconds from `now` until the earliest running Job's :budget runs out, or nil when none
   counts one down — no commit announces a budget running out."
  [states now]
  (some->> (for [{:keys [state]} (vals states)
                 t (vals (:jobs state))
                 :let [m (:machine t) budget (get-in m [:timeouts :budget])
                       open (some-> (peek (:admissions m)) (as-> a (when-not (contains? a :to) a)))]
                 :when (and budget open)]
             (- budget (reduce + 0 (map (fn [{:keys [from to]}] (- (or to now) from)) (:admissions m)))))
           seq
           (apply min)
           (max 0)
           (+ 1)))

;; ── firing watches ───────────────────────────────────────────────────────────

(defn- watch-due-at
  "The moment the time decided `fired` ({:how …}) of `watch` on `state`, read in `read-state` (the
   state its condition is decided over), or nil when a commit, not the time, made it fire: a
   lapse's moment or a :time condition's. A review claim is freed by a commit."
  [watch fired _read-state _now]
  (let [on (:on watch)]
    (cond
      (= :lapsed (:how fired)) (:lapses-at watch)
      (= :time (:kind on)) (:at on))))

(defn- watch-fire
  "The keyed :fire-watch for open `watch` of workstream `ws` (committed `state` at `pos`) at `now`,
   or nil when it does not fire. `states` is {ws {:state :pos}} as last committed: a condition
   naming another workstream is decided over that workstream's state there, and the fire attests
   what was read. The key names the observation the attempt was made over — the workstream, the
   watch, fired or lapsed, the committed position of each workstream read, and the moment the time
   decided — so a refusal committed under one attempt never answers a later one."
  [states ws state pos watch now]
  (let [on    (:on watch)
        ;; Only a condition the core decides names another workstream (an :event names a source).
        other (when (:ws on)
                ;; a moment is the same moment whichever workstream names it
                (or (get states (:ws on)) (when (= :time (:kind on)) {:state {} :pos 0})))
        ;; Decided over that workstream's state as over its own: the same condition without :ws,
        ;; read there, short of any lapse — the lapse is this watch's, decided below.
        seen  (when other
                (:observed (d/watch-fires (:state other)
                                          (-> watch (update :on dissoc :ws) (assoc :lapses-at Long/MAX_VALUE))
                                          now)))
        fired (if seen
                {:how :fired :observer :core :observed {:ws (:ws on) :pos (:pos other) :saw seen}}
                (d/watch-fires state watch now))]
    (when fired
      (let [due (watch-due-at watch fired (if other (:state other) state) now)]
        {:key (str "buffer/watch/" ws "/" (:id watch) "/" (name (:how fired)) "/" pos
                   (when other (str "/" (:ws on) "@" (:pos other)))
                   (when due (str "/" due)))
         :ws ws
         :command (cond-> {:command :fire-watch :watch (:id watch) :how (:how fired)}
                    (:observer fired) (assoc :observer (:observer fired) :observed (:observed fired)))}))))

(defn- fires-due
  "The keyed :fire-watch commands for every open watch among `states` ({ws {:state :pos}}, as last
   committed) that fires at epoch ms `now` — over its own workstream's state and the time, or over
   another workstream's state the buffer holds — each one the domain admits at `now`."
  [states now]
  (for [[ws {:keys [state pos]}] (sort-by key states)
        :when (and (seq (:watches state)) (not (:closed? state)))
        w (sort-by :id (vals (:watches state)))
        :let [f (watch-fire states ws state pos w now)]
        :when (and f (nil? (nth (d/step state (assoc (:command f) :now now)) 2)))]
    f))

(defn- watched-elsewhere
  "{ws {:state :pos}} for every workstream an open watch among `states` names that `states` does not
   hold — a start hands the rules no closed workstream nothing is owed for — as `read-ws` ((fn [ws])
   -> {:state :pos}, or nil for one no commit made) reads it, nil kept as its answer too. One already
   in `known`, what the last pass answered, is not read again: a commit since would have put it in
   `states`. One whose read throws is logged and left out, to be read again on the next pass: it holds
   back no other workstream's watch, and those naming it still lapse."
  [read-ws known states]
  (into {} (keep (fn [ws]
                   (if-let [answered (find known ws)]
                     answered
                     (try [ws (read-ws ws)]
                          (catch Throwable e
                            (binding [*out* *err*] (println "nido.core.buffer: reading" ws "for a watch:" (.getMessage e))))))))
        (distinct (for [{:keys [state]} (vals states)
                        :when (not (:closed? state))
                        w (vals (:watches state))
                        :let [ws (get-in w [:on :ws])]
                        :when (and ws (not (contains? states ws)))]
                    ws))))

(defn- next-watch-in
  "Milliseconds from `now` until the earliest moment a watch among `states` ({ws {:state :pos}})
   can come to fire with no commit to announce it (`d/watch-next-due`), or nil when none can."
  [states now]
  (some-> (d/watch-next-due (into {} (map (fn [[ws {:keys [state]}]] [ws state])) states) now)
          (- now)
          inc))

;; ── the conductor's brief ────────────────────────────────────────────────────

(defn- indent-answer
  "The person's answer, every line of it indented under the brief line it belongs to, so a
   several-line answer still reads as that one item."
  [answer]
  (str/join "\n" (map #(str "    " %) (str/split-lines answer))))

(defn- describe-observed
  "What a fired watch's condition `on` was seen as, in words, from what its firer `observed`."
  [on observed]
  (let [where (if-let [w (or (:ws on) (:ws observed))] (str " on " w) "")
        saw   (or (:saw observed) observed)]
    (case (:kind on)
      :review-claim-free (str "the review claim" where " is free"
                              ;; a watch fired before claims lapsed by a fact saw a lease end
                              (when (= :lapsed (:review-claim saw))
                                (str " (run " (:loop saw) "'s lease ended without a release)")))
      :session (str "unit " (:unit on) "'s session" where " is " (name (:status on)))
      :entry (str "a " (name (:entry-kind on)) " entry" where " was appended"
                  (when-let [n (:entry saw)] (str " at seq " n)))
      :time "the moment it waited for came"
      :event (str "source " (:source on) " delivered an event it accepts"
                  (when-let [e (:event-id observed)] (str " (" e ")"))
                  (when-let [p (:payload observed)] (str ": " (pr-str p))))
      (pr-str observed))))

(defn- landing-owes-pr?
  "Whether the landing the workstream is bound to is a pull request's and its ledger records none
   opened: pr:land refuses it until one is. False with no binding to say how it lands."
  [state]
  (and (contains? #{:pr-auto :pr-squash} (get-in state [:binding :landing]))
       (not-any? #(= :pr-opened (:kind %)) (:ledger state))))

(def ^:private pr-first
  "What every direction to land adds where the landing owes a pull request (`landing-owes-pr?`)."
  (str " The workstream records no pull request, and a landing without one is refused: "
       "have the unit open it with /prepare-draft-pr first, then land."))

(defn- landing-pushes?
  "Whether the landing the workstream is bound to lands a pull request its ledger records opened:
   GitHub merges what that PR holds, so the change's finished commit must be on it."
  [state]
  (and (contains? #{:pr-auto :pr-squash} (get-in state [:binding :landing]))
       (not (landing-owes-pr? state))))

(def ^:private push-first
  "What a direction to land an opened pull request adds (`landing-pushes?`): nido's own rebase moves
   the working copy and pushes nothing, and a push to a queued PR throws it out of the queue."
  (str " Instruct it to do this in that same job, before it runs pr:land: compare the PR's head on GitHub with the "
       "working copy's finished commit, which nido's rebase onto a moved main may have rewritten; where the PR "
       "lacks it, ask GitHub whether the PR is in the merge queue (the pull request's isInMergeQueue, by "
       "`gh api graphql`), and only when it is not, push that commit to the PR's branch. "
       "Never push to a PR in the merge queue, nor while that cannot be read, and never split the push and pr:land over two jobs."))

(defn- landing-step
  "What a direction to run pr:land adds about the landing's pull request, whichever position the
   direction is given at: to open the one it owes first, or to push the one opened already. nil for
   a landing that is no pull request's."
  [pr-owed? pushes?]
  (cond pr-owed? pr-first
        pushes?  push-first))

(defn- quoted
  "`words` indented under the line that quotes them, verbatim."
  [words]
  (str/join "\n" (map #(str "      " %) (str/split-lines (str words)))))

(defn- turn-under-way
  "The active job of `unit` its owed rebase waits for, or nil. Neither the core's own rebase nor
   the unit's first job, which waits for this very rebase, is one."
  [state unit]
  (first (filter #(and (= unit (:unit %)) (d/active-statuses (:status %))
                       (not (d/core-rebase? %))
                       (not (and (= (str unit " first") (:id %)) (d/never-admitted? %))))
                 (vals (:jobs state)))))

(defn- left-alone
  "The units directed nothing now [rebase-waits-for-the-units-turn]: those owing an agent's rebase
   while a job of theirs is active. {:units ids :all? whether no other unit is open}, or nil when
   there is none."
  [state]
  (when-let [ids (seq (for [{:keys [unit by]} (d/rebases-owed state)
                            :when (and (= :agent by) (turn-under-way state unit))]
                        unit))]
    {:units (vec ids)
     :all?  (every? (set ids) (map :id (filter #(= :open (:status %)) (vals (:units state)))))}))

(defn- except-left-alone
  "What a line that directs units adds while `left` (`left-alone`) names some: none of it is theirs
   now. Empty when `left` is nil."
  [{:keys [units]}]
  (if (seq units)
    (str " None of this is directed to " (str/join " or " (map #(str "unit " %) units))
         " now: a job of it is active and its rebase comes next (said under Rebase), so where the work is that "
         "unit's, wait to hear that job end.")
    ""))

(defn- waits-for-left-alone
  "What stands in place of a direction when every open unit is in `left` (`left-alone`)."
  [{:keys [units]}]
  (str "It is not to be directed now: "
       (str/join "; " (map #(str "unit " % " has a job active and owes a rebase after it") units))
       " (said under Rebase). Wait to hear that job end."))

(defn- describe-item
  "One line of what a conductor job has not yet heard. `refused?` says the landing stands
   refused now (`owed` at :landing-refused): a Land pressed then directs nothing of its own, since
   whether a unit lands is the refusal direction's alone (`refusal-direction`). Nor does one whose
   change `queued?` says is nido's to land or the person's to answer about (`queued-lines`).
   `pr-owed?` says the landing owes a pull request first (`landing-owes-pr?`), `pushes?` that it
   lands one already opened (`landing-pushes?`). `left` names the units directed nothing now
   (`left-alone`). `waits` says, in words, why the landing waits though it is granted
   (`landing-waits`): its grant stands, and directs nothing until that settles."
  [{:keys [kind unit job attempt outcome actions-unknown? key] :as item} refused? queued? pr-owed? pushes? left waits]
  (case kind
    :job-ended    (str "unit " unit ": job " job " ended " (name outcome)
                        (when actions-unknown? (str " — what it did is UNKNOWN; settle it (settle_unknown, key \""
                                                   (d/attempt-unknown-key job attempt)
                                                   "\") before anything else runs on this unit")))
    :job-asked    (str "unit " unit ": job " job " ASKED — dispose of its call exactly once")
    :unit-merged   (str "unit " unit " merged")
    :landing-needs-work (str "unit " unit ": its change left the landing queue's path to main ("
                             (some-> (:cause item) name) ") and needs work, in these words:\n" (quoted (:words item))
                             "\n      What to direct is said under Recipe below")
    :landing-granted (str (if (= "nido" (:by item))
                            "nido granted the landing: the workstream is a slice its drain's coordinator cleared, on a drain the person made autonomous, and its landing is granted"
                            "the person pressed Land: the workstream's landing is granted")
                          (cond
                            queued?
                            (str ", and its change is in the landing queue since. Direct no unit to land: "
                                 "where the change stands is said under Recipe below")
                            refused?
                            (str ", and the landing stands refused. "
                                 "Whether a unit is directed to land is said under Recipe below, and only there: do what it says, "
                                 "and where it says to direct no unit, direct none, save a unit's rebase onto a moved main said under Rebase")
                            waits
                            (str ", and the grant stands, but " waits ". Direct no unit to land: "
                                 "what it owes first is said under Recipe below, and you are told there when to land; "
                                 "a unit's rebase onto a moved main said under Rebase is directed all the same. "
                                 "Never ask the person to press Land again")
                            (:all? left)
                            (str ". " (waits-for-left-alone left) " Never ask the person to press Land again")
                            :else
                            (str ". "
                                 "Direct it now, without asking anything: start_unit_job on the open unit whose working copy holds the change, "
                                 "instructing it to run `" d/nido-cli " workstream:pr:land` in that working copy — "
                                 "it lands by the procedure the project declares — and to report what it printed."
                                 (landing-step pr-owed? pushes?)
                                 (except-left-alone left))))
    :unit-released (str "unit " unit " was released by the person after a hold")
    :unit-ready    (str "unit " unit ": its session is up"
                        (if (some #{unit} (:units left))
                          ", and a job of it is active: direct nothing there now, as said under Rebase"
                          (str " and nothing has been directed there yet — "
                               "start its work with start_unit_job, from what the workstream holds")))
    :unknown       (str "unit " unit ": unknown recorded — " key)
    :session-failed (str "unit " unit ": its session could not be brought " (if (= :up (:want item)) "up" (name (:want item)))
                         " — " (:detail item) " (retry_session once the cause is fixed)")
    :chat          (str "the person said (chat " (:message item) "): " (:text item)
                        (when-let [n (seq (:images item))]
                          (str " — with " (count n) " image" (when (next n) "s")
                               " attached to this prompt, in order: " (str/join ", " n)))
                        " — answer with reply_chat")
    :ask-answered  (str "the person " (name (:how item)) " operator ask " (:ask item)
                        (when (contains? item :answer)
                          (str ", answering:\n" (indent-answer (str (:answer item))))))
    :blocker-answered (str "the person answered a blocker: their answer is the workstream's ledger entry at seq "
                           (:seq item) " — read that entry and act on it; what it decides is the person's word")
    :woken         (str "the person woke this workstream: it sat stalled, with nothing running, scheduled or owed "
                        "that would move it — read where it stands and direct its next move")
    :hand-over     (str "this workstream was handed over to you from the old coordinator: " (:summary item))
    :arrival       (str "work arrived and waits for the person to promote or dismiss it: " (:summary item))
    :notice        (str "nido observed (notice " (:notice item) ", not the person's word; it owes no reply): " (:text item))
    :watch-fired   (str "your watch " (:watch item) " — waiting until " (:why item) " — "
                        (if (= :lapsed (:how item))
                          "LAPSED before it happened: look at where it stands, and set another watch if you still wait on it"
                          (str "fired: " (describe-observed (:on item) (:observed item))
                               ". Act on it now")))
    :rebase-handed-over
    (str "nido could not bring unit " (:unit item) " onto " (:onto item) ", the commit " (:project item)
         "'s main moved to: "
         (when (seq (:paths item)) (str "the rebase conflicts in " (str/join ", " (:paths item)) ", and "))
         (cond (:words item)         (str (if (seq (:paths item)) "nido's tries" "it") " kept failing — " (:words item))
               (seq (:paths item))   "was put back")
         ". An agent makes the rebase now (nido's word, not the person's; it owes "
         "no reply) — said under Rebase below")
    (pr-str kind)))

(defn- activation
  "The kind of the newest :activated or :deactivated entry in `state`'s ledger index, or nil."
  [state]
  (:kind (last (filter #(#{:activated :deactivated} (:kind %)) (:ledger state)))))

(defn- recipe-running? [state]
  (= :activated (activation state)))

(defn- slice-recipe?
  "Whether `state` is a drain slice's its drain's recipe runs on: its ledger index holds a :slice
   birth, and its newest activation is not a :deactivated. A slice owes no :activated entry — its
   drain's recipe runs on it from its start — and one a person gave it changes no recipe: the
   pipeline places it by its drain's all the same."
  [state]
  (boolean (and (some #(= :slice (:kind %)) (:ledger state))
                (not= :deactivated (activation state)))))

(defn- design-held?
  "Whether the standard recipe runs on `state` with its design not cleared, so what it owes is a
   design first. Never a slice its drain's recipe runs on, which owes none."
  [state]
  (boolean (and (recipe-running? state) (not (slice-recipe? state)) (d/code-held state))))

(defn- slice-landing-waits?
  "Whether a landing granted on `state` directs nothing now: it is a slice its drain's recipe runs on,
   and the pipeline (`owed`) does not place it at its landing — its QA is owed or failed, findings or a
   question are open on it, that landing failed, or where it stands could not be read."
  [state owed]
  (and (slice-recipe? state) (not= :slice-landing (:at owed))))

(defn- question-open?
  "Whether a question on `state` waits for the person's answer and holds its landing: an open operator
   ask but those nido raises of itself, on a workstream nido's recipe runs on. The core alone holds
   it, so `owed` names it nowhere, and the landing verb refuses while it is open."
  [state]
  (boolean (and (or (recipe-running? state) (slice-recipe? state))
                (some #(not (d/unbound-ask-kinds (:kind %))) (d/awaiting-person state)))))

(defn- landing-waits
  "Why a landing granted on `state` directs nothing now, in words, or nil: a question is open on it
   (`question-open?`), its review left assumptions the person has still to answer (`owed`'s
   :review-asks), it is a slice not at its landing (`slice-landing-waits?`), or its ticket is
   settled in Notion while its own records (`owed`, from `under-the-grant`) leave something owed first."
  [state owed]
  (cond
    (question-open? state)             "a question on it waits for the person's answer"
    (seq (:review-asks owed))          "what its implementation review left the person waits for their answer"
    (slice-landing-waits? state owed)  "the slice is not placed at its landing now"
    (and (:notion-settled? owed)
         (not (#{:release-candidate :land-granted :slice-landing} (:at owed))))
    "something on it has not settled"))

(defn- owed-wanted?
  "Whether a conductor job on `state` is told what the recipe owes, read off the pipeline: the
   recipe runs and the design is cleared — before clearance `code-held` already says it, from the
   index alone — or it is a drain's slice, whose recipe runs from its start and holds no design
   (`slice-recipe?`), or its ledger records a landing, which can have been refused whether or not the
   recipe runs: a refused landing is placed off the ledger alone (`recipe-lines`)."
  [state]
  (boolean (or (and (recipe-running? state) (not (d/code-held state)))
               (slice-recipe? state)
               (some #(= :landing (:kind %)) (:ledger state)))))

(def ^:private nido-verb d/nido-cli)

(def ^:private nothing-left-but-landing
  "The positions that leave a workstream nothing to settle before its landing. :landing-refused is
   told by its refusal."
  #{:release-candidate :land-granted :landing-refused
    :slice-reviewed :slice-cleared :slice-autonomous :slice-landing})

(defn- asks-the-person
  "How the assumptions the review left the person (`review-asks`) reach them, the one wording every
   position that holds them uses: each put in an ask, an acceptance recorded only on their word, and
   the review run only after they answered. While a question is open (`question?`) nothing is started
   before its answer, and while every open unit is in `left` (`left-alone`) nothing before its job ends."
  [review-asks question? left]
  (str "The review ended with nothing left but assumptions only the person can accept: " (str/join ", " review-asks) ". "
       (when question?
         (str "A question is open on this workstream: start nothing until you hear the answer, save a unit's rebase onto "
              "a moved main said under Rebase. Where that question does not put these assumptions to them, they are put "
              "to them next. "))
       (when (:all? left) (str (waits-for-left-alone left) " Then go on. "))
       "Ask the person first: have the unit holding the change put each to them in an ask that quotes what the "
       "assumption says, not its id alone, with an option to accept it and one to reject it, saying the change is "
       "then made so it no longer rests on it. The unit records an acceptance only on their word, with `" nido-verb
       " design:accept :claim <id>`, and only once they answered runs `" nido-verb
       " review:loop` in its working copy and reports the status it ends at. Run before they answered, "
       "the review would end the same. Nothing is landed until it passes."))

(defn- settle-the-review
  "What the unit holding the change is directed to where its implementation review left something to
   settle (:review-owed), the one wording every direction of it uses. A drain's slice (`slice?`)
   holds no design, so what its recipe does not cover is a misfit."
  [slice?]
  (str "settle what its :review names — "
       (if slice?
         (str "recording what its drain's recipe does not cover as a misfit (`" nido-verb " drain:misfit`), "
              "which the drain's coordinator answers, and writing no design of its own")
         (str "add each missing claim to the design, account for or privatize each "
              "public function, amend or argue each disputed claim"))
       " — then to run `" nido-verb " review:loop` again. "))

(defn- owed-under-the-queue
  "What is owed on `state` before the landing the queue is making of it can go through, or nil when
   nothing is: the stage `owed` places it at, and the person's answer to an open question. What the
   review left the person is put to them all the same (`asks-the-person`), since only they can settle
   it and asking repairs nothing. The rest is named and directed to nobody yet — what a review left owed
   with the direction to give once the change is handed back (`settle-the-review`): the queue lands the revision it fixed, so a repair made beside it would not be
   in it, while an unsettled change is handed back at the landing check, which wakes the conductor."
  [state {:keys [at stage person review-asks]}]
  (let [runs? (or (recipe-running? state) (slice-recipe? state))
        asks  (when runs? (seq review-asks))
        stage (cond
                asks (str "the person's answer to what the implementation review left them, then that review — at " (name at))
                (and stage runs? (not (nothing-left-but-landing at)))
                (str (name stage) " — at " (name at) (when person ", the person's to do")))
        owed  (remove nil? [stage (when (question-open? state) "the person's answer to the question open on it")])]
    (when (seq owed)
      (str "Owed now: " (str/join ", and " owed) "; then its landing, under the grant that still stands. "
           "The landing is not let through before that has settled: the queue hands the change back when it comes to it, "
           "and you are told there what to direct. Have no unit repair it before then, since the queue would land the "
           "change without the repair."
           (when (and runs? (= :review-owed at))
             (str " Once it is handed back, direct the unit holding the change to "
                  (settle-the-review (slice-recipe? state)) "Direct no landing before that review passes."))
           (when asks
             (str " What the review left the person is no repair, and is put to them now, whatever the landing waits on. "
                  (asks-the-person asks (question-open? state) (left-alone state))))))))

(defn- queued-lines
  "What the conductor is told of a change nido is landing itself — queued at a step before it needs
   work, or waiting on the person's answer about its interruptions — or nil when none is. It takes
   the place of every line directing a landing: the queue moves the change on, and a second
   direction for it would race that [queued-change-directed-to-no-landing]. Where the workstream still
   stands at :landing-refused (`owed`) — an earlier attempt's refusal, the change queued again since —
   the refusal is quoted, and nothing says that nothing is owed. Nor does it where something is owed
   before the landing (`owed-under-the-queue`), which is named, or its ticket is settled in Notion."
  [state owed]
  (when-let [{:keys [unit step]} (:queued-landing state)]
    (let [refused (when (= :landing-refused (:at owed))
                    (str "\n  An earlier landing of it was refused, in these words:\n"
                         (quoted (get-in owed [:refusal :words]))))
          first-owed (owed-under-the-queue state owed)]
      (cond
        (landing/underway step)
        (str "  Landing: the person pressed Land, and nido is landing unit " unit "'s change itself — it is in the "
             "landing queue (" (name step) "). " (cond
               first-owed                          first-owed
               (or refused (:notion-settled? owed)) "Owed: its landing, which is nido's to make."
               :else                               "Owed: nothing of you.")
             " Direct that unit to land, rebase, check or push "
             "nothing, and start no job of it for the landing; you are told when the change needs work or has merged."
             refused)
        (= :asks-person step)
        (str "  Landing: unit " unit "'s landing was interrupted too often, and the person is asked whether to try it "
             "again. Nothing was found wrong with the change: direct nothing for it until they answer, save a unit's "
             "rebase onto a moved main said under Rebase, which is directed all the same."
             (when first-owed (str " " first-owed)) refused)))))

(defn- core-rebased
  "The open units whose rebase the core owes, which nobody is directed to make
   [core-owed-rebase-directs-nobody]: {:units ids :all? whether every open unit that `left`
   (`left-alone`) does not name is one, :seq the ledger's newest entry}, or nil when there is none."
  [state left]
  (when-let [ids (seq (keep #(when (= :core (:by %)) (:unit %)) (d/rebases-owed state)))]
    {:units (vec ids)
     :all?  (every? (into (set ids) (:units left))
                    (map :id (filter #(= :open (:status %)) (vals (:units state)))))
     :seq   (d/latest-seq state)}))

(defn- except-core-rebased
  "What the refusal direction adds while `core` (`core-rebased`) names units: their rebase is
   nido's, and a refusal only that rebase clears is waited for with a watch, since a rebase the core
   makes wakes nobody."
  [{:keys [units] after :seq}]
  (when (seq units)
    (str " nido itself brings " (str/join " and " (map #(str "unit " %) units)) " onto the moved main: never direct "
         "a rebase there, whatever the refusal's words say, and tell that unit to make none. Where only that rebase "
         "can clear the refusal, direct nothing there yet: set a watch {kind: entry, entry_kind: rebased, after: "
         after "} and end your job. You also hear it if nido cannot make the rebase. While "
         "somebody is in the unit's session it waits, and only the person is told.")))

(defn- refusal-direction
  "What the conductor is told at :landing-refused, from `owed`'s :refusal (its :words, :in-a-row
   and :row) and whether the core holds the person's :merge grant (`granted?`). The refusal's words
   are quoted verbatim, and the workstream is never called a release candidate nor owed nothing.
   With the grant held and the pipeline owing :clear-refusal (fewer than three in a row) a unit is
   directed to rebase, resolve, re-check and land again, asking the person only when it can name
   what clearing the refusal would break, or for the acceptance of an assumption the refusal names. With no grant held and the implementation review not
   passed, the review is owed before Land is offered, and a unit is directed to it. Otherwise the
   move is the person's, and no unit is directed. `pr-owed?` says the landing owes a pull request
   first (`landing-owes-pr?`), `left` names the units directed nothing now (`left-alone`), and
   `core` those whose rebase is the core's (`core-rebased`): the rebase is no step of what they are
   directed to. While a question waits for the person (`question?`) the clearing waits for their answer,
   since no landing is let through before it. Before any of these, what the review of the change left
   the person (`review-asks`) is put to them: neither that review nor a landing goes through until
   they answered, so the clearing is told once it passed."
  [{:keys [stage refusal review-asks]} granted? pr-owed? left core question?]
  (let [{:keys [words in-a-row row]} refusal
        n (or in-a-row 0)]
    (cond
      (seq review-asks)
      (str "  Owed now: the person's answer to what the implementation review left them — at landing-refused. "
           (if granted?
             (str "The landing the person granted with Land was refused (" n " in a row), in these words:\n")
             "The landing was refused, and no Land of the person's is held for it, in these words:\n")
           (quoted words) "\n  " (asks-the-person review-asks question? left)
           " What the refusal names is cleared after that review, and is said here then."
           (when granted? " Their Land still stands: never ask them to press Land again.")
           (when-not (:all? left) (except-left-alone left)))

      (and granted? (= :clear-refusal stage))
      (str "  Owed now: clear the refused landing — at landing-refused. The landing the person granted with Land was "
           "refused (" n " in a row; at three the person is asked), in these words:\n" (quoted words) "\n"
           "  Their Land still stands: never ask them whether to land, and it is not offered to them again. "
           (if (:all? left)
             (waits-for-left-alone left)
             (str "Direct, without asking the person, the unit whose working copy holds the change to: "
                  (if (:all? core)
                    "clear what the refusal names, short of a rebase — for a PR, push its branch, never while the PR is in the merge queue —; "
                    (str "fetch and rebase onto "
                         "main@origin (`jj git fetch`, then `jj rebase -b @ -d main@origin`) — for a PR, rebase its branch onto its "
                         "base and push it, never while the PR is in the merge queue —; resolve the conflicts; "))
                  "run `" nido-verb " test` and `" nido-verb " land:check` (for a PR project, "
                  "the project's own checks); then run `" nido-verb " workstream:pr:land` again in that working copy, in the same job, "
                  "and report what it printed. The unit asks the person through the core instead of landing only when it "
                  "can name, by id, the intent's done-when condition or the design claim that clearing the refusal would "
                  "break — naming it in the ask — or when the refusal names an assumption the person has not accepted: "
                  "it puts that assumption to them in an ask that quotes what the assumption says, not its id alone, with an "
                  "option to accept it, saying the landing is then made again, and one to reject it, saying the design is "
                  "then changed so it no longer rests on it and is reviewed again. It records an acceptance only on their word. "
                  "Anything else it clears itself."
                  (when pr-owed? pr-first)
                  (when question?
                    (str " But a question on the workstream waits for the person's answer, and no landing is let through "
                         "before it: start that job only once you hear the answer."))
                  (except-core-rebased core)
                  (except-left-alone left))))

      (and (not granted?) (false? (:review-passed? refusal)))
      (str "  Owed now: the implementation review — at landing-refused. The landing was refused, and no Land of the "
           "person's is held for it, in these words:\n" (quoted words) "\n"
           "  Its implementation review has not passed, and Land is offered only once it has. "
           (if (:all? left)
             (waits-for-left-alone left)
             (str "Direct the unit holding the change to run `" nido-verb " review:loop` in its working copy and "
                  "to report the status it ends at." (except-left-alone left)))
           " Direct no landing.")

      :else
      (str "  Owed: the person — at landing-refused, and it is the person's to decide. "
           (if granted?
             (str "The landing the person granted was refused " n " times in a row, in these words:\n"
                  (str/join "\n" (map #(quoted (:words %)) row)) "\n"
                  "  They are asked to try again or send it back; their Land still stands.")
             (str "The landing was refused, and no Land of the person's is held for it, in these words:\n"
                  (quoted words) "\n  Landing it again is theirs, with Land."))
           " Direct no unit, save a unit's rebase onto a moved main said under Rebase, which is not this landing's."))))

(def ^:private slice-landing-failed
  "What a slice's conductor is told beside whose its next landing is, while a grant whose landing
   failed is still held."
  (str " A landing of it failed under the grant still held: where a refusal named something to clear, direct the unit "
       "to clear that, and no landing."))

(defn- owed-direction
  "What the conductor is told the recipe owes now, from `owed` — `bb nido:owed`'s answer
   ({:at :stage :mode :person :held-by :project :ws-id}), and :slice? on a drain's slice, whose QA
   plan cites its batch and whose records hold no design, and there :needs-work? once the landing queue
   sent its change back with its grant still held. The stage is the pipeline's; only the
   wording of how a unit does it is said here. A refused landing is never told here: `recipe-lines` tells it, whatever the recipe's
   state (`refusal-direction`). `granted?` says the core holds the person's :merge grant, which the
   pipeline cannot see: under it a candidate or a published change is the unit's to land, told in
   every brief until a merge spends the grant, so a landing cut off before it merged or was refused
   is directed again — after the implementation review at :published, which says that review has not
   passed over the change as it stands. `pr-owed?` says the landing owes a pull request first (`landing-owes-pr?`),
   `pushes?` that it lands one already opened (`landing-pushes?`).
   `left` names the units directed nothing now (`left-alone`): with no other unit open, what is owed
   is named and directed to nobody. `question?` says a question waits for the person's answer
   (`question-open?`): no landing is directed until it is answered. `review-asks` names the assumptions
   the review left the person: they are put to the person before that review is run again."
  [{:keys [at stage mode person held-by project ws-id slice? needs-work? question? review-asks]} granted? pr-owed? pushes? left]
  (let [at   (some-> at name)
        landing? (boolean (and granted? (#{"release-candidate" "published" "land-granted"} at)))
        review-first? (and landing? (= "published" at))
        the-landing   (str (when review-first? "the implementation review, then ") "the landing the person granted with Land")
        directs? (boolean (and stage (or landing? (not (or person (= :release mode))))))
        held (when held-by (str " A run holds the workstream (" held-by "): something is already advancing it; "
                                "direct nothing that would race it. To act once it lets go, set a watch {kind: review-claim-free} and end your job."))]
    (str
     (cond
       (nil? stage)
       (str "  Owed: nothing — at " at ", and this arc is over.")

       ;; Before a question, a landing a grant holds, and any other: run again first, the review ends the same.
       (and (seq review-asks) (#{:review-slice :review-implementation} stage))
       (str "  Owed now: the person's answer to what the implementation review left them — at " at ". "
            (asks-the-person review-asks question? left)
            (when granted? " The landing's grant still stands: never ask them to press Land again."))

       (and question? directs? (or landing? (= :land stage)))
       (str "  Owed now: the person's answer to the question open on this workstream, then "
            (if landing? the-landing "its landing") " — at " at ". No landing is let through while a question waits: "
            "direct no unit to land until you hear the answer, save a unit's rebase onto a moved main said under Rebase, "
            "which is directed all the same; what is owed then is said here again."
            (when granted? " The landing's grant still stands: never ask them to press Land again."))

       (and directs? (:all? left))
       (str "  Owed now: " (if landing? the-landing (name stage))
            " — at " at ". " (waits-for-left-alone left)
            (when landing? " Their Land still stands: never ask them to press Land again."))

       landing?
       (str "  Owed now: " the-landing " — at " at ". "
            (when review-first?
              (str "The review has not passed over the change as it stands, and no landing is let through until it has: "
                   "have the unit below run `" nido-verb " review:loop` first, in the same job, and land only where that "
                   "ends clear — else land nothing and report the status it ended at. "))
            "Their Land still stands and no "
            "landing has merged under it: never ask them to press Land again. Unless a job of that unit is "
            "active — then wait to hear it end — or it owes a rebase said under Rebase, which goes first, direct the "
            "unit whose working copy holds the change, without asking, to run `" nido-verb
            " workstream:pr:land` in that working copy and to report what it printed. An earlier attempt may "
            "have been cut off: tell the unit to check first whether main already holds the change."
            (landing-step pr-owed? pushes?))

       (= "slice-landing" at)
       (str "  Owed now: the landing granted on this slice — at " at ", and the grant still stands. Unless a job of its unit "
            "is active, or its change was handed over to land already — then wait to hear how that ends — direct the unit "
            "whose working copy holds the change to run `" nido-verb " workstream:pr:land` in that working copy and to "
            "report what it printed."
            (when needs-work?
              " Its last attempt was refused: where the refusal named something to clear, direct the unit to clear that first.")
            (landing-step pr-owed? pushes?))

       (= "slice-autonomous" at)
       (str "  Owed: its landing — at " at ": nothing else is left, and it is nido's to grant. Direct no unit to land "
            "until you hear it granted." (when granted? slice-landing-failed))

       person
       (str "  Owed: " (name person) " — at " at ", and it is the person's to do. Direct no unit to do it; "
            "a unit's rebase onto a moved main said under Rebase is still directed."
            (when (and granted? (#{"slice-cleared" "slice-reviewed"} at))
              (if (:all? left)
                (str " A landing of it failed under the grant still held. " (waits-for-left-alone left))
                (str slice-landing-failed (except-left-alone left)))))

       (= :release mode)
       (str "  Owed: nothing — at " at ": the workstream is a release candidate, and the person lands it with Land.")

       ;; Its drain's recipe is told it by the unit's brief, which nothing here adds to: a slice holds
       ;; no design to build or cite.
       (and slice? (= :implement stage))
       (str "  Owed now: the batch its brief names — at " at ". What the unit does and records for it is its brief's to say.")

       (= :implement stage)
       (str "  Owed now: implement — at " at ". Direct the unit whose working copy holds the change to build what "
            "the cleared design says and to RECORD it as it goes, in that working copy (the unit writes these "
            "records; you do not): each finished layer a :layer-completed, and once the whole design is built and "
            "its tests pass an :implementation-completed citing the design the :design-cleared names "
            "({:design {:seq N}}, with :design-delta), each with `" nido-verb " workstream:entry:add :project "
            (some-> project name) " :ws-id " ws-id " :kind <kind> :file <edn>`. Building without recording leaves "
            "implement owed, however much is built; the implementation review is owed next.")

       (= :review-implementation stage)
       (str "  Owed now: the implementation review — at " at ". Direct the unit holding the change to run `"
            nido-verb " review:loop` in its working copy and to report the status it ends at. The review judges "
            "on the fabric every design claim the change put at stake, fixes what the judge finds broken, and records "
            "the :review; it exits 2 naming what the unit owes the design — a claim the design is missing, a public "
            "function nothing in the design accounts for, a claim the fixer disputes — which the unit adds to the "
            "design (canvas/ or its :design delta) before running it again, and 3 naming assumptions only the person "
            "can accept. Once it is clear, the workstream is a release candidate "
            "if its QA passes or does not apply; where its project declares QA, the QA plan and its walk come first.")

       (= :plan-qa stage)
       (str "  Owed now: the QA plan — at " at ". The implementation review converged, and no QA plan with steps "
            "is recorded for " (if slice? "the slice's batch" "the governing design") ". Direct the unit holding the change to record one with `" nido-verb
            " workstream:entry:add :project " (some-> project name) " :ws-id " ws-id " :kind :qa-plan :file <edn>`: "
            "a :qa-plan citing "
            (if slice?
              "the slice's batch ({:batch {:plan P}}, P the plan on the drain its brief names)"
              "the design ({:design {:seq N}})")
            ", in the sections of nido's QA brief, /opt/nido/src/docs/reference/qa-brief.md (nido's own source, in every container of its runtime) — "
            ":surface :product with :roles ({:id :kind :needs} — the plan's id for each role, the project's name for it, "
            "and the state its account must be in) and :steps ({:id :role :action :expected :claims}, :role naming the "
            "declared role the step is performed as, :claims the ids of the design's claims the step exercises"
            ;; The ledger refuses a claim named by a plan that cites no design.
            (when slice? " — a step that exercises none leaves :claims out, and so does every step here: a slice's plan cites its batch and no design")
            "), "
            "or :surface :none with the :reason nothing a user sees "
            "changes. Declare every role the plan's steps are performed as, with the state each needs, and give "
            "every step its role; name roles as the project's docs/reference/qa-roles.md (in its worktree) does, "
            "where the project has one. Every step, and everything its Before you start asks for, must be something the walk can do "
            "in the session's own running web app. No Student App runs against a session's local backend, so no step "
            "or precondition may need the Student App: a check that would is left out of the plan. Naming a visual "
            "the web app draws after the Student App is not needing it. It is no release candidate yet.")

       (= :walk-qa stage)
       (str "  Owed now: the QA walk — at " at ". Direct the unit holding the change to walk the QA plan `" nido-verb
            " workstream:show` prints, step by step, through agent-browser against its session's running app "
            "(the app port its briefing names). Before walking, it casts every role the plan declares: for each, an "
            "account in the session's own app and database that is in the role's declared state — using the "
            "accounts and setup helpers the project's docs/reference/qa-roles.md (in its worktree) names, where it "
            "has one. When a role cannot be cast with an account in its declared state, it records no walk and "
            "asks the person, naming the role and the state it needs; it never plays a role with another account, "
            "and never walks a step as an account other than the one cast for its role. Then it keeps a screenshot of every step "
            "with `" nido-verb " workstream:screenshot:add :file <path>`, and records one :qa-walk citing the plan "
            "({:plan {:seq N}}) with its :cast — one {:role :account} for every role, naming the account that played "
            "it — and, for every step id, a :pass, :fail or :blocked result and its screenshot digests. "
            "A step that needs the Student App is not walked and recorded :blocked: the unit first records a newer "
            ":qa-plan citing the same " (if slice? "batch" "design") " without that step, and walks that plan. "
            "It is no release candidate until a walk passes; direct no landing.")

       (= :address-qa stage)
       (str "  Owed now: what the QA walk found — at " at ". A step failed. Direct the unit holding the change to fix it "
            "and record the build (:layer-completed or :implementation-completed); the implementation review and a "
            "new walk are owed after. It is no release candidate; direct no landing.")

       (= :review-slice stage)
       (str "  Owed now: the implementation review of the slice's batch — at " at ". Direct the unit holding the change to run `"
            nido-verb " review:loop` in its working copy and to report the status it ends at. It may not land, "
            "nor is its QA walked, until that review passes.")

       ;; One stage, two positions, two directions: what each owes is settled by a different record.
       (and (= :address-findings stage) (= "review-owed" at))
       (str "  Owed now: what the implementation review left owed — at " at ". Direct the unit holding the change to "
            (settle-the-review slice?)
            "It is no release candidate; direct no landing.")

       (= :address-findings stage)
       (str "  Owed now: the findings left open — at " at ". Direct the unit holding the change to fix each open "
            ":findings item and, for the items fixed, to record their resolution — a :findings-resolved naming the "
            "round, the item ids and what resolved them ({:format :findings-resolved :round N :items [..] :by \"..\"}), "
            "with `" nido-verb " workstream:entry:add :project " (some-> project name) " :ws-id " ws-id
            " :kind :findings-resolved :file <edn>`. The workstream stays held until every item of the round is "
            "resolved; the implementation review is owed after.")

       (= :publish-draft-pr stage)
       (str "  Owed now: the draft PR — at " at ". Direct the unit holding the change to open it with "
            "/prepare-draft-pr, which records the :pr-opened.")

       :else
       (str "  Owed now: " (name stage) " (" (name mode) ") — at " at ". Direct a unit to do it; `" nido-verb
            " owed` in its working copy names it."
            (when (= :land stage) (landing-step pr-owed? pushes?))))
     (when (and directs? (not (:all? left))) (except-left-alone left))
     held)))

(defn- recipe-lines
  "Where nido's recipe stands on the workstream, as the conductor is told it. `owed` is what
   `bb nido:owed` answered for it, or nil when it was not asked or could not be read. A refused
   landing (`owed` at :landing-refused) is told whatever the recipe's or the design's state, since
   it is placed off the ledger alone. Where the recipe runs with its design not cleared, the
   refusal is told beside the recipe's lines and waits on the design clearing. Anywhere else its
   direction takes the place of every line but the first, which says where the recipe stands."
  [state owed]
  (let [l        (:ledger state)
        queued   (queued-lines state owed)
        refused? (= :landing-refused (:at owed))
        left     (left-alone state)
        kinds    (set (map :kind l))
        recorded (filter kinds [:intent :design :design-cleared])
        lines    (cond
          (slice-recipe? state)
          [(if (d/code-held state)
             ;; the core's hold reads the :activated entry alone, and a slice has no design to clear it
             (str "Recipe: its drain's, running on this slice. It owes no design, but a person's activation of it "
                  "holds its code: every unit job runs read-only on the code, save the declaration dirs its session names "
                  "and a unit's owed rebase onto a moved main (said under Rebase). Where what is owed below needs code "
                  "changed, tell the person that this hold stops it.")
             "Recipe: its drain's, running on this slice; unit jobs may change code, to make its batch hold.")
           (cond
             queued (str queued)
             owed
             (owed-direction (assoc owed :slice? true :needs-work? (= :needs-work (get-in state [:queued-landing :step]))
                                    :question? (question-open? state))
                             (contains? (:grants state) :merge) (landing-owes-pr? state)
                             (landing-pushes? state) left)
             :else
             "  What the recipe owes could not be read now: direct no landing until it can.")]

          (not (recipe-running? state))
          ["Recipe: not running on this workstream; unit jobs may change code."]

          (design-held? state)
          [(str "Recipe: running, and the design is NOT cleared"
                (if (seq recorded) (str " (recorded: " (str/join ", " (map name recorded)) ")") " (nothing recorded yet)")
                ". Until it is, every unit job runs read-only on the code, save the declaration dirs its session names and a unit's owed rebase onto a moved main (said under Rebase) — do not direct a unit to build.")
           (str "  Direct units through what the recipe owes, in order: the intent (a unit writes it down from what the person asked, needing no approval; one an agent wrote and the person has not approved a unit may replace, saying why; replacing any other, or adding a second, is the person's: ask them for an :intent grant), the design (/design: envisioned against what the project's design already says about the change's scope, and converged by `bb nido:review:design` until it clears)."
                (except-left-alone left))
           "  A product question is a design question: put it to the person while designing, never after building."]

          :else
          ["Recipe: running, and the design is cleared: unit jobs may change code, to build what the cleared design says."
           (cond
             queued (str queued)
             owed
             (owed-direction (assoc owed :question? (question-open? state)) (contains? (:grants state) :merge) (landing-owes-pr? state) (landing-pushes? state) left)
             :else
             (str "  What the recipe owes could not be read now. In order it owes: implement, recorded by the unit as "
                  ":layer-completed entries and an :implementation-completed citing the cleared design; then the "
                  "implementation review, `" nido-verb " review:loop` in the unit's working copy, which records "
                  "the :review; then, where the project declares QA, the QA plan and a walk of it that passes. `" nido-verb
                  " owed` in a unit's working copy says which is owed now."))
           (str "  Every stage advances only by its record: direct each unit through the one owed, and on its outcome through the next."
                (except-left-alone left))])]
    (cond
      ;; whatever the recipe says, the queue has the change: an earlier refusal it was requeued past
      ;; is quoted and not worked again — save where the design reopened under it, told below
      (and queued (not (and refused? (design-held? state))))
      (if (some #{queued} lines) lines (conj (vec lines) queued))
      (not refused?) lines
      ;; The design reopened under a refused landing: every unit job is read-only on the code, so
      ;; the refusal waits on the design clearing and no unit is directed to clear or land it.
      (design-held? state)
      (conj (cond-> (vec lines) queued (conj queued))
            (str "  The landing was refused, in these words:\n" (quoted (get-in owed [:refusal :words])) "\n"
                 "  The refusal is worked only once the design clears: direct no unit to rebase, resolve or land it "
                 "until then, whatever the person's Land and however many refusals stand in a row — save a unit's "
                 "rebase onto a moved main said under Rebase, which is not this refusal's and is directed all the same."))
      :else [(first lines) (refusal-direction owed (contains? (:grants state) :merge) (landing-owes-pr? state)
                                                left (core-rebased state left) (question-open? state))])))

(defn- rebase-instructions
  "What the job started as a unit's rebase onto `project`'s main `onto` is told
   [rebase-turn-contract]: rebase with nido's verb, resolve every conflict itself, check only that
   what it resolved still loads, record the rebase — and, when it cannot finish, abandon it and record the failure with its
   reason, so it is not tried onto the same commit again — asking the person only when it can name
   the done-when condition or design claim the move breaks."
  [project onto]
  (str "Rebase this working copy onto " onto ", the commit " project "'s main moved to. "
       "1. Run `" d/rebase-verb "` here: it rebases the arc onto the commit the workstream owes and prints the conflicted paths. "
       "2. Resolve every conflict yourself, keeping what the arc means on top of what the new main says. "
       "3. Check only that each file whose conflict you resolved still loads or compiles; run nothing else. "
       "4. Record the rebase with `" d/rebase-verb " :record true`. "
       "If it cannot finish — a conflict you cannot resolve, or a rebase the verb cannot make — abandon it and "
       "record the failure with `"
       d/rebase-verb " :abandon true :reason \"<why>\"` before you end: the working copy returns to what it "
       "was, and the rebase is not tried onto this commit again. "
       "Ask the person through the core (mcp__nido__ask) instead — after `" d/rebase-verb " :abandon true` — "
       "only when you can name, by id, the intent's done-when condition or the design claim that the conflicts "
       "or the new main break, naming it in the ask; anything else you settle yourself."))

(defn- rebase-lines
  "What the conductor is told of the rebases its units owe [conductor-directs-the-rebase]: for
   each unit whose rebase an agent owes (`d/rebases-owed`), the commit, why the core could not make
   it, and either to start its next job as the rebase, before any other direction to it, or — while
   a job of it is active — to direct nothing to it and wait for that job to end. A rebase the core
   owes is nobody's to direct [core-owed-rebase-directs-nobody]. Nothing when no agent owes one."
  [state]
  (when-let [owed (seq (filter #(= :agent (:by %)) (d/rebases-owed state)))]
    (concat
     ["" "Rebase:"]
     (for [{:keys [unit project onto]} owed
           :let [{:keys [paths words]} (get-in state [:units unit :rebase :handed-over])
                 why    (str (when (seq paths) (str " It conflicts in " (str/join ", " paths) "."))
                             (when words (str " nido's own tries kept failing: " words ".")))
                 active (turn-under-way state unit)]]
       (if active
         (str "- unit " unit " owes a rebase onto " onto ", " project "'s new main." why " A job of it is "
              (name (:status active)) " (" (:id active) "): direct nothing to that unit now and wait to hear "
              "that job end; the rebase is its next job then. Never cancel the job for it.")
         (str "- unit " unit " owes a rebase onto " onto ", " project "'s new main." why " Start its next job as that "
              "rebase now, before any other direction to that unit and without asking the person: "
              "start_unit_job with rebase: true and these instructions:\n"
              (quoted (rebase-instructions project onto)))))
     ["  A rebase is never the person's to approve: never ask them whether to rebase."])))

(def ^:private chat-rule
  "- The person's chat messages reach you as they decided, often passed on by the workstream's chat agent, which answers their questions itself; each is the person's word. Answer every chat message the person sent with reply_chat. What you settle in chat takes effect only through the same tools.")

(def ^:private ask-cancels-rule
  "What an ask does to the jobs of the units it concerns, so no card says a job it cancels waits."
  "- An ask cancels the running or queued job of every unit it concerns, in the commit that raises it, and none starts until it is settled. Never write in an ask that such a job is queued, waiting or will run next: say what you will start once it is answered. A job cancelled while it was still queued leaves its place in line to that unit's next job. Never ask the person to free a resource a job waits on: nido frees it when the job holding it ends.")

(def ^:private design-run-rule
  "The review loop alone decides what a design run puts to the person, and puts it on the one
   blocker the run appends at its stop; a unit's ask over that question is the loop's, never this
   job's to answer or rephrase."
  "- A design review run's question reaches the person only on the blocker that run appends when it stops. An ask a unit raises over a design run's question is returned with return_call naming that blocker's entry, never answered by you and never raised to the person.")

(def ^:private watch-rule
  "- A job that ends waiting on anything — a review run to let go of the workstream, a unit's session to come up, an entry, a moment, an event — ends by setting a watch on it with the watch tool, never by saying it will check again: nothing else wakes you, and nido wakes you when it happens or the watch lapses. Withdraw a watch you no longer wait on with unwatch.")

(defn- watch-lines
  "What the conductor is told of its workstream's review claim and its open watches: where a run
   holds the claim, to watch it free rather than look again later; and each watch still open."
  [state]
  (let [claim   (:review-claim state)
        watches (sort-by :id (vals (:watches state)))]
    (concat
     (when claim
       [(str "A review run (" (:loop claim) ", " (name (:kind claim)) ") holds this workstream's review claim. "
             "To act once it lets go, set a watch {kind: review-claim-free} and end your job — do not plan to look again later.")])
     (when (seq watches)
       (cons "Open watches:"
             (for [w watches]
               (str "- " (:id w) " (set by " (name (:by w)) "): until " (:why w) " — " (pr-str (:on w))))))
     (when (or claim (seq watches)) [""]))))

(def ^:private settle-unknown-rule
  "How a conductor settles a unit's unknown. Said beside the units that have one, so every
   conductor is told it, a drain's too, exactly while there is one to settle."
  (str "A unit with an unknown runs nothing until you settle it (settle_unknown, under its key) by observing what happened. "
       "A restart of nido's core cuts every running job off and leaves one, so most say nothing about the work itself. "
       "Look before you settle: the job tool says how it ended, and the unit's worktree, where one is named beside it, holds "
       "what it changed — reading there, its log included, is not acting. Settle it saying what you found and how, then start the "
       "unit's next job from there, telling it what was already done. Ask the person, by an ask of your own (mcp__nido__ask), only "
       "when an effect outside the worktree may have happened, nothing you can read tells whether it did, and doing it twice would matter."))

(defn- under-the-grant
  "`owed` as a conductor is told it: while the core holds a landing granted on a workstream whose ticket
   a person settled in Notion, what its own records leave owed (:beneath), since the landing waits on
   that and not on the ticket."
  [state {:keys [beneath] :as owed}]
  (if (and beneath (contains? (:grants state) :merge))
    (merge (dissoc owed :beneath) beneath {:notion-settled? true})
    owed))

(defn- since-and-now
  "What a conductor job has not yet heard, and the workstream now: its units and its recipe."
  [state items owed]
  (concat
   ["Since you last heard:"]
   (let [refused? (= :landing-refused (:at owed))
         queued?  (some? (queued-lines state nil))
         pr-owed? (landing-owes-pr? state)
         pushes?  (landing-pushes? state)
         left     (left-alone state)
         waits    (landing-waits state owed)]
     (map #(str "- " (describe-item % refused? queued? pr-owed? pushes? left waits)) items))
   [""
    "Units:"]
   (for [u (sort-by :id (vals (:units state)))]
     (str "- " (:id u) " [" (name (:status u)) (when (:held? u) ", HELD")
          ", session " (name (get-in u [:session :status] :none)) "] in " (:project u) ": " (:goal u)
          (when-let [ks (seq (sort (:unknowns u)))]
            (str " — UNKNOWN, to settle: " (str/join ", " (map pr-str ks))
                 (when-let [d (get-in u [:session :cwd])] (str "; its worktree is " d))))))
   (when (some (comp seq :unknowns) (vals (:units state)))
     ["" (str settle-unknown-rule (except-left-alone (left-alone state)))])
   (rebase-lines state)
   [""]
   (recipe-lines state owed)
   (when (:notion-settled? owed)
     [(str "  Its ticket is settled in Notion, so the board lists it as done and shows the person nothing it owes them. "
           "Where the move above is theirs, ask them.")])))

(defn ^{:malli/schema [:=> [:cat :string :map [:sequential :map] [:? [:maybe :map]]] :string]} brief
  "What a conductor job is told: its role, what it has not yet heard, and the workstream now.
   `owed` is what `bb nido:owed` answered for the workstream (see `owed-wanted?`), else nil."
  [ws state items & [owed]]
  (str/join
   "\n"
   (concat
    [(str "You are the conductor of nido workstream " ws ". You decide what runs next on its units of work.")
     "Act ONLY through the nido conductor tools (mcp__nido-conductor__*); read the workstream with the state tool."
     ""
     "Rules:"
     "- Every ask a unit's job raised is disposed of exactly once: answer_call, return_call (send it to explore further), or raise_operator_ask (bind its call; you may consolidate asks of several units), written to the asking rules below."
     "- Answer a unit yourself only when the answer follows from the goal and what is recorded. Anything that is the person's to decide goes to them."
     "- For a decision of your own that only the person can make (a new unit, a change of goal, a trade-off), ask with mcp__nido__ask as the ONLY tool call in its job. A new unit is proposed that way and opened only once granted."
     (str "- How an ask is written and read, for every ask you raise or make:\n\n" (ask-tool/briefing) "\n")
     ask-cancels-rule
     design-run-rule
     "- Never ask the person whether to land. Once the implementation review converges and its QA passes or does not apply, a workstream becomes a release candidate, which the person lands with its Land button; you hear it when they do."
     "- While the workstream is a release candidate, a published draft, a granted Land or a refused landing, you decide whether the person's word sends the work back for rework. When it does, record that with send_back BEFORE you direct any unit to the rework, naming in `asks` every open operator ask about landing or about the candidate it sends back, and none about a decision the rework leaves standing. A word that only asks a question, or says to land, sends nothing back. The rework uses up a Land the person gave before it, and a merge grant written in the same message does not count for after it. When their message gives one, tell them with reply_chat that they press Land again once nido offers it after the rework, and never that the grant stands. send_back is the one record you write; units write every other."
     (str "- Start a unit's next job with start_unit_job when its goal needs more work; it runs in the unit's own session. Stop when there is nothing left to decide."
          (except-left-alone (left-alone state)))
     watch-rule
     chat-rule
     ""]
    (watch-lines state)
    (since-and-now state items (under-the-grant state owed)))))

(defn- drain?
  "Whether `state` is a drain's: its ledger index holds a :drain birth entry."
  [state]
  (boolean (some #(= :drain (:kind %)) (:ledger state))))

(defn- drain-brief
  "What a conductor job on a drain is told: the drain's `coordinator` brief, as nido's verb printed
   it, in place of the generic role and the Rules for conducting units; then the generic Rules on
   asking the person and on the person's chat, and what it has not yet heard and the workstream now
   as `brief` gives them."
  [coordinator state items & [owed]]
  (str/join
   "\n"
   (concat
    [(str/trim coordinator)
     ""
     "Rules:"
     "- For a decision only the person can make, ask with mcp__nido__ask as the ONLY tool call in its job."
     (str "- How an ask is written and read, for every ask you make:\n\n" (ask-tool/briefing) "\n")
     design-run-rule
     watch-rule
     chat-rule
     ""]
    (watch-lines state)
    (since-and-now state items (under-the-grant state owed)))))

;; ── the conductor tools ──────────────────────────────────────────────────────

(defn- watch-condition
  "A watch condition as a tool's JSON carries it, with its snake_case keys (`entry_kind`) named as
   the core's condition names them. Only the keys are renamed: the core parses the rest when the
   watch is set."
  [condition]
  (if (map? condition)
    (into {} (map (fn [[k v]] [(keyword (str/replace (name k) "_" "-")) v])) condition)
    condition))

(def ^:private tools
  "Each tool: its input schema, and the command its arguments become. A description that is a fn is
   read when the tools are listed, so it carries the asking briefing as it is on disk then."
  {"state"                 {:description (str "The workstream's committed state, as EDN: each job without the prompt, command line and MCP servers it ran "
                                               "(a unit's :first-job keeps its brief); of the jobs that ended, those your inbox names and the newest "
                                               d/conductor-recent-jobs " of each unit, of the client jobs (review judges, services) and of your own — "
                                               ":earlier-jobs counts the rest, by unit id, :clients, or nil for yours. "
                                               "Read one of them whole with the job tool.")
                            :properties {} :required []}
   "job"                   {:description "One job of the workstream as EDN, by id — its status, outcome and final summary, without the prompt it ran."
                            :properties {:job {:type "string"}} :required ["job"]}
   "answer_call"           {:description "Answer a unit job's pending call; the job resumes with the answer."
                            :properties {:job {:type "string"} :answer {:type "string"}} :required ["job" "answer"]
                            :command (fn [{:keys [job answer]}] {:command :answer-call :job job :answer answer})}
   "return_call"           {:description "Send a unit job's ask back for further exploration, with instructions."
                            :properties {:job {:type "string"} :instructions {:type "string"}} :required ["job" "instructions"]
                            :command (fn [{:keys [job instructions]}] {:command :return-call :job job :instructions instructions})}
   "raise_operator_ask"    {:description #(str "Put a decision to the person, bound to the pending calls of the unit jobs it answers.\n\n"
                                                (ask-tool/briefing))
                            :properties (assoc ask-tool/properties
                                               :binds {:type "array" :items {:type "string"}} :concerns {:type "string"})
                            :required ["binds" "question" "explored"]
                            :command (fn [{:keys [binds concerns] :as args}]
                                       {:command :raise-operator-ask :ask (str "ask " (random-uuid)) :binds binds
                                        :concerns (not-empty concerns)
                                        :content (ask-tool/content args)})}
   "withdraw_operator_ask" {:description "Withdraw an operator ask whose premise changed; its calls are refused with the reason."
                            :properties {:ask {:type "string"} :reason {:type "string"}} :required ["ask" "reason"]
                            :command (fn [{:keys [ask reason]}] {:command :withdraw-operator-ask :ask ask :reason reason})}
   "open_unit"             {:description "Open a unit of work the person granted: one goal in one project."
                            :properties {:unit {:type "string"} :project {:type "string"} :goal {:type "string"}}
                            :required ["unit" "project" "goal"]
                            :command (fn [{:keys [unit project goal]}] {:command :open-unit :unit unit :project project :goal goal})}
   "start_unit_job"       {:description "Start a unit's next job: an agent working in the unit's session on `instructions`. While the recipe holds the workstream's design uncleared, the job runs read-only on the code, save the declaration dirs its session names — and save the job started with `rebase: true` on a unit that owes a rebase onto a moved main, which may resolve that rebase's conflicts."
                            :properties {:unit {:type "string"} :instructions {:type "string"}
                                         :executor {:type "string"} :rebase {:type "boolean"}}
                            :required ["unit" "instructions"]
                            :command (fn [{:keys [unit instructions executor rebase]}]
                                       {:command :start-job :unit unit :rebase? (true? rebase)
                                        :job (str unit "-" (subs (str (random-uuid)) 0 8))
                                        ;; No executor unless the conductor named one: the
                                        ;; runner's default runs the rest.
                                        :spec (cond-> {:instructions instructions}
                                                (not-empty executor) (assoc :executor (keyword executor)))})}
   "retry_session"         {:description "Bring a unit's failed session up again, once its cause is fixed."
                            :properties {:unit {:type "string"}} :required ["unit"]
                            :command (fn [{:keys [unit]}] {:command :retry-provision :unit unit})}
   "reply_chat"            {:description "Reply to the person in the workstream's chat."
                            :properties {:text {:type "string"}} :required ["text"]
                            :command (fn [{:keys [text]} job]
                                       {:command :reply-chat :message (str "reply " (random-uuid)) :text text :job job})}
   "send_back"             {:description (str "Record that the person's word sent the workstream back for rework from a landing — a release "
                                               "candidate, a published draft, a granted Land or a refused landing. Appends its :sent-back, and in the same commit "
                                               "withdraws the open operator asks named in `asks` (those the rework makes moot) and spends the "
                                               "person's Land, so the workstream is work underway again. Refused, changing nothing, at any other "
                                               "position, when a named ask is not open, or when nido's open question about an interrupted "
                                               "landing is not among `asks` — the refusal names it. `words` are the person's.")
                            :properties {:words {:type "string"} :asks {:type "array" :items {:type "string"}}}
                            :required ["words"]
                            :verb true}
   "watch"                 {:description (str "Wait for something without ending on 'I'll check again': nido wakes you when `condition` holds, "
                                               "or when the watch lapses (`lapse_minutes`, default 24h, at most 7 days). `why` says what you wait for, "
                                               "in words you will read when it fires. `condition` is one of: "
                                               "{kind: review-claim-free} — the review claim on this workstream is released, or lapses once its holder stops renewing it; "
                                               "{kind: session, unit, status} — a unit's session reaches a status (ready, failed, stopped, …); "
                                               "{kind: entry, entry_kind, after} — a ledger entry of that kind is appended after seq `after`; "
                                               "{kind: time, at} — a moment, epoch ms; "
                                               "any of these with `ws` (\"<project>/<ws-id>\") to watch another workstream; "
                                               "{kind: event, source, filter} — an event from a source nido already runs, named by its id, whose payload matches `filter` "
                                               "(`" nido-verb " workstream:watch :sources true` lists the ids; a refusal names them too). "
                                               "At most eight watches are open at once; a new readiness watch on a unit's session replaces the open one.")
                            :properties {:condition {:type "object"} :why {:type "string"} :lapse_minutes {:type "number"}}
                            :required ["condition" "why"]
                            :command (fn [{:keys [condition why lapse_minutes]}]
                                       (cond-> {:command :set-watch :on (watch-condition condition) :why why :by :conductor}
                                         (number? lapse_minutes) (assoc :lapse-ms (long (* 60000 lapse_minutes)))))}
   "unwatch"               {:description "Withdraw an open watch you no longer wait on. It wakes nobody."
                            :properties {:watch {:type "string"}} :required ["watch"]
                            :command (fn [{:keys [watch]}] {:command :withdraw-watch :watch watch})}
   "settle_unknown"        {:description "Settle an unknown on a unit, saying how you established what happened."
                            :properties {:unit {:type "string"} :key {:type "string"} :how {:type "string"}}
                            :required ["unit" "key" "how"]
                            :command (fn [{:keys [unit key how]}] {:command :settle-unknown :unit unit :key key :how how})}})

(defn ^{:malli/schema [:=> [:cat :map :string :map] [:vector :string]]} send-back-argv
  "The argv send_back runs: nido's send-back verb, in the checkout `nido-dir`, for core workstream
   `ws` (\"<project>/<ws-id>\"), with the person's `words` and the `asks` it withdraws."
  [{:keys [bb-bin nido-dir]} ws {:keys [words asks]}]
  (let [[project ws-id] (str/split ws #"/" 2)]
    [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn") "nido:workstream:send-back"
     ":project" project ":ws-id" ws-id ":words" (str words) ":asks" (pr-str (vec (map str asks)))]))

(defn- run-argv
  "Run `argv` to its end, or for at most `timeout-ms`; answers {:exit n :out str}, the two streams
   together, or {:exit nil :out …} when it did not end in time."
  [argv timeout-ms]
  (let [r (launch/call! argv {:timeout-ms timeout-ms :err :out :env (clutch/child-env)})]
    (cond (:timed-out r)   {:exit nil :out "did not finish in time"}
          (:not-started r) {:exit nil :out (str "could not start: " (:message r))}
          :else            (select-keys r [:exit :out]))))

(defn- send-back!
  "Run send_back with `args` on `ws` through nido's verb (`send-back-argv`), and answer what the
   agent reads back. The one conductor tool that reaches the ledger, which the core may not
   require: it runs the verb as the owed reader runs `nido:owed`."
  [{:keys [nido-dir] :as opts} ws args]
  (if-not nido-dir
    "send_back is unavailable: this conductor was not given nido's checkout to run the verb in"
    (let [{:keys [exit out]} (run-argv (send-back-argv opts ws args) 120000)]
      (str (if (= 0 exit) "ok: " "refused: ") (str/trim (str out))))))

(defn ^{:malli/schema [:=> [:cat :string :map :map] :any]} read-back
  "What read tool `tool` (state or job) answers its conductor from read answer `r`: the
   workstream as its conductor reads it (`d/conductor-view`), or the one job `args` names, served
   whole; an answer with no state is read back as it is."
  [tool args r]
  (cond
    (not (contains? r :state)) r
    (= "job" tool) (let [j (str (:job args))]
                     (or (get-in (d/served (:state r)) [:jobs j])
                         {:error :job-not-held :job j
                          :why (str "the workstream holds no Job " j ": a settled client Job is "
                                    "retired once " d/settled-client-jobs-held " newer ones settle, "
                                    "and this one may have been — its AccountingRow is its record")}))
    :else (d/conductor-view (:state r))))

(defn ^{:malli/schema [:=> [:cat :any :string :string :string :map [:? :map]] :string]} call-tool
  "Run conductor tool `tool` with `args` for conductor job `job` of `ws`, through `conn` (an
   `nido.core.api` connection to the core). `opts` {:nido-dir :bb-bin} is where send_back runs
   nido's verb; its :socket, the core's, names the read socket beside it, which `state` reads.
   Answers what the agent reads back."
  [conn ws job tool args & [opts]]
  (let [{:keys [command]} (get tools tool)]
    (cond
      ;; read from the read socket, once it holds everything committed when the tool was called;
      ;; an answer with no state — behind, or nothing serving — is read back as it is
      (#{"state" "job"} tool) (pr-str (let [p (:position (api/request conn {:op :position}))
                                     rc (try (api/connect (api/read-socket-of (:socket opts))) (catch Exception _ nil))
                                     r (if-not rc
                                         (or (api/request conn {:op :state :ws ws}) {:error :no-reply})
                                         (try (or (api/request rc (cond-> {:op :state :ws ws} (int? p) (assoc :at-least p)))
                                                  {:error :no-reply})
                                              (finally (api/disconnect rc))))]
                                 (read-back tool args r)))
      (= "send_back" tool) (send-back! opts ws args)
      command (pr-str (api/request conn {:op :command :ws ws
                                         :key (str "conductor/" job "/" (random-uuid))
                                         :command (if (= "reply_chat" tool) (command args job) (command args))}))
      :else (str "no such tool: " tool))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :map]]} respond
  "The MCP response to `msg`, the conductor tools for the job `ctx` {:socket :ws :job} names."
  [{:keys [socket ws job] :as ctx} {:keys [id method params]}]
  (let [ok #(hash-map :jsonrpc "2.0" :id id :result %)]
    (case method
      "initialize" (ok {:protocolVersion (get params :protocolVersion "2025-06-18")
                        :capabilities {:tools {}} :serverInfo {:name "nido-conductor" :version "1"}})
      "tools/list" (ok {:tools (for [[n {:keys [description properties required]}] (sort tools)]
                                 {:name n :description (if (fn? description) (description) description)
                                  :inputSchema {:type "object" :properties properties :required required}})})
      "tools/call" (let [conn (api/connect socket)]
                     (try
                       (ok {:content [{:type "text"
                                       :text (call-tool conn ws job (:name params) (:arguments params)
                                                        (select-keys ctx [:nido-dir :bb-bin :socket]))}]})
                       (finally (api/disconnect conn))))
      (when id (ok {})))))

(defn- src-dir
  "The source root this namespace was loaded from, which the tools run from."
  []
  (some-> (clojure.java.io/resource "nido/core/buffer.clj") clojure.java.io/file
          .getParentFile .getParentFile .getParentFile str))

(defn ^{:malli/schema [:=> [:cat :map] :map]} mcp-server
  "The conductor tools as an MCP server entry an executor can hand its agent. :src defaults to the
   source root this namespace loaded from, :bb-bin to `bb`. :nido-dir is the nido checkout whose
   bb.edn holds the send-back verb send_back runs; without it send_back answers it is unavailable."
  [{:keys [bb-bin src socket ws job nido-dir]}]
  {:command (or bb-bin "bb")
   :args (cond-> ["--classpath" (or src (src-dir)) "-m" "nido.core.buffer" "tools" socket ws job]
           nido-dir (conj nido-dir (or bb-bin "bb")))})

(defn ^:export -main
  "`tools <socket> <ws> <job> [<nido-dir> <bb-bin>]`: serve the conductor tools over stdio, send_back
   running nido's verb in `nido-dir` with `bb-bin`.
   `tool <socket> <ws> <job> <name> <json-args>`: run one, printing what an agent would read."
  [& [cmd socket ws job tool args]]
  (case cmd
    "tools" (doseq [line (line-seq (java.io.BufferedReader. *in*))
                    :when (seq (str/trim line))]
              (when-let [r (respond {:socket socket :ws ws :job job :nido-dir tool :bb-bin args}
                                    (json/read-str line :key-fn keyword))]
                (println (json/write-str r))
                (flush)))
    "tool"  (let [conn (api/connect socket)]
              (try (println (call-tool conn ws job tool (json/read-str (or args "{}") :key-fn keyword) {:socket socket}))
                   (finally (api/disconnect conn))))))

(defn ^{:malli/schema [:=> [:cat :map] fn?]} owed-reader
  "(fn [ws]) -> what `bb nido:owed` answers for core workstream `ws` (\"<project>/<ws-id>\"), or nil
   when it fails, prints no map or takes longer than `:timeout-ms`. The pipeline that places a
   workstream is not the core's to require, so it is asked through nido's own verb, as the session
   verb is (`nido.core.provision`)."
  [{:keys [bb-bin nido-dir timeout-ms] :or {timeout-ms 30000}}]
  (fn [ws]
    (try
      (let [[project ws-id] (str/split ws #"/" 2)
            r (launch/call! [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn") "nido:owed"
                             ":project" project ":ws-id" ws-id ":edn" "true"]
                            {:timeout-ms timeout-ms :env (clutch/child-env)})]
        (when (contains? r :exit)
          (some (fn [line] (try (let [x (edn/read-string line)] (when (map? x) x)) (catch Exception _ nil)))
                (reverse (str/split-lines (:out r))))))
      (catch Exception _ nil))))

(defn ^{:malli/schema [:=> [:cat :map] fn?]} drain-brief-reader
  "(fn [ws]) -> the coordinator brief `bb nido:drain:brief` prints for core workstream `ws`
   (\"<project>/<ws-id>\"), or nil when it exits non-zero, prints nothing or takes longer than
   `:timeout-ms`. The brief is lane-drain's, which the core may not require, so it is asked of nido's
   own verb in the checkout, as `owed-reader` asks what the recipe owes.

   A nil withholds the drain's wake, so why there is none is logged — once per workstream until
   the reason changes or a brief is read again, since a withheld wake asks again on every retry."
  [{:keys [bb-bin nido-dir timeout-ms] :or {timeout-ms 30000}}]
  (let [said (atom {})]
    (fn [ws]
      (let [[b why]
            (try
              (let [[project ws-id] (str/split ws #"/" 2)
                    r (launch/call! [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn") "nido:drain:brief"
                                     ":project" project ":drain" ws-id]
                                    {:timeout-ms timeout-ms :env (clutch/child-env)})
                    b (str/trim (str (:out r)))]
                (cond
                  (and (= 0 (:exit r)) (seq b)) [b nil]
                  (:timed-out r)   [nil (str "it did not end within " timeout-ms " ms")]
                  (:not-started r) [nil (str "it could not be started: " (:message r))]
                  :else            [nil (str "it exited " (:exit r) ": "
                                             (or (not-empty (str/trim (str (:err r)))) "nothing printed"))]))
              (catch Exception e [nil (or (ex-message e) (str e))]))
            [before _] (swap-vals! said (fn [m] (if why (assoc m ws why) (dissoc m ws))))]
        (when (and why (not= why (get before ws)))
          (binding [*out* *err*]
            (println "nido.core.buffer:" ws "is not woken — its coordinator brief could not be read:" why)))
        b))))

(defn ^{:malli/schema [:=> [:cat :map] fn?]} conductor-spec-fn
  "The spec of a conductor job as the daemon runs it: the brief, on `executor` when one is named
   and otherwise on the runner's default, in the
   workstream's own directory (`(ws-dir ws)`), with the conductor tools speaking to `socket`, and
   the digests of the images the chat messages it hears carry as `:images`, each once in order,
   which the executor puts in its prompt. `owed`, (fn [ws]) -> `bb nido:owed`'s answer or nil, is
   asked only where the brief says what the recipe owes (`owed-wanted?`). `drain-brief`, (fn [ws]) ->
   the drain's coordinator brief or nil, is asked only for a drain (`drain?`), whose job is told
   `drain-brief` in place of `brief`; when it gives none the spec is nil, and the wake is withheld.
   `nido-dir` is the checkout send_back runs nido's send-back verb in (`mcp-server`)."
  [{:keys [executor model socket src bb-bin ws-dir owed nido-dir] read-brief :drain-brief}]
  (fn [ws job state items]
    (let [images (vec (distinct (mapcat :images (filter #(= :chat (:kind %)) items))))
          owed   (when (and owed (owed-wanted? state)) (owed ws))
          coord  (when (and read-brief (drain? state)) (read-brief ws))]
      (when (or (not (drain? state)) (seq coord))
        (cond-> {:instructions (if (drain? state) (drain-brief coord state items owed) (brief ws state items owed))
                 :cwd (ws-dir ws)
                 :mcp-servers {"nido-conductor" (mcp-server {:bb-bin bb-bin :src src :socket socket :ws ws :job job
                                                             :nido-dir nido-dir})}}
          executor (assoc :executor executor)
          (seq images) (assoc :images images)
          model (assoc :model model))))))

;; ── running the rules ────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:maybe :int]]} next-retry-in
  "Milliseconds from `now` until the earliest backoff among `states` ({ws {:state :pos}}) ends, or
   nil when none is pending."
  [states now]
  (some->> (vals states)
           (keep #(get-in % [:state :conductor-retry-at]))
           (filter #(> % now))
           seq
           (apply min)
           (+ (- now) 1)))

(defn- pending-batches
  "Every batch queue `q` holds now after `x`, the one just taken (nil when the wait for it ran
   out), as {:batches :stop?}: the batches in the order they were published, up to the stop where
   one is among them. The machine's gate is asked once for them all, over the newest states they
   leave, however many commits the pass before fell behind."
  [^java.util.concurrent.LinkedBlockingQueue q x]
  (let [batches (java.util.ArrayList.)]
    (when (some? x) (.add batches x))
    (.drainTo q batches)
    (let [[before stop] (split-with #(not= ::stop %) batches)]
      {:batches (vec before) :stop? (boolean (seq stop))})))

(defn- ended-since?
  "Whether Job `job` of stream `ws` has ended — its machine terminal, or the Job gone — in the
   newest state queue `q` holds for that stream, false where it holds none: what a pass reads
   before it asks the machine's gate for a Job, since an ask takes long enough for the Job to end
   meanwhile and a lease taken for an ended Job holds cores nothing uses."
  [^java.util.concurrent.LinkedBlockingQueue q ws job]
  (let [newest (->> (iterator-seq (.iterator q))
                    (remove #(= ::stop %))
                    (into [] (comp cat (filter #(= ws (:ws %)))))
                    (sort-by :pos)
                    last)]
    (boolean (and newest
                  (contains? #{nil :succeeded :failed :aborted :cancelled}
                             (get-in newest [:state :jobs job :machine :state]))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start the rules over committed changes. Options:
     :submit        (fn [envelope]) a command to the writer
     :spec-fn       (fn [ws job state items]) -> the spec of a conductor job hearing `items`
     :max-failures  consecutive conductor failures that raise the stop ask
     :wake-cap      conductor jobs hearing no person's input that may run at once
     :withheld-retry-ms  how soon wakes are decided again after one was withheld
                    (each defaulting to the policy's [:conductor …])
     :landing-argv  (fn [ws unit step]) -> the argv of a landing step's Job (`landings`)
     :upgrade-ready? (fn [commit]) -> whether the release of a landed commit has what it goes on from
                    (`landings`)
     :rebase-argv   (fn [ws unit onto]) -> the command line of nido's rebase step, which brings `unit`
                    onto commit `onto` (`rebases`); absent, the core makes no rebase
     :read-ws       (fn [ws]) -> {:state :pos}, workstream `ws` as committed, or nil where no commit made
                    it: how a watch naming a workstream these rules were never handed is decided;
                    absent, none is read
     :machine       the machine port, for machine-scope Requests: {:hold! (fn [lease-key
                    {:kind :type :class :cpu :declared? :parent}]) -> whether the machine's gate
                    leased that start at once — or {:never-fits why} where the host could never
                    cover it, or {:shut-out? true} where only what sessions hold keeps it out, so
                    the starts behind it are asked for too — in its admission class, nested in the :parent's
                    lease where one is named, :sync!
                    (fn [{lease-key {:kind :type :class :cpu :declared? :parent :enclosure}}]) keep
                    exactly those leases, taking any it does not hold, covering each one's
                    Enclosure members}; absent, a machine-scope Request always fits
   Feed it committed changes [{:ws :pos :state} ...] with `changed!`, each batch of the writer's in
   one message holding its every commit, marked as the writer marks them: landing steps and
   the core's rebases are looked for after each commit another :followed?, so one owed only between
   two commits is opened too, while watches and wakes are read once, over what the whole message
   leaves. A start hands it, in
   one message, every workstream not closed, and every closed one that holds a job not ended, whose
   sessions are still to be destroyed or whose landings no upgrade has paid."
  [{:keys [submit spec-fn max-failures wake-cap withheld-retry-ms machine landing-argv upgrade-ready? rebase-argv read-ws]
    :or {read-ws           (constantly nil)
         upgrade-ready? (constantly true)
         max-failures      (policy/of [:conductor :max-failures])
         wake-cap          (policy/of [:conductor :wake-cap])
         withheld-retry-ms (policy/of [:conductor :withheld-retry-ms])}}]
  (let [q (java.util.concurrent.LinkedBlockingQueue.)
        opts {:spec-fn spec-fn :max-failures max-failures :wake-cap wake-cap}
        states (atom {})          ; ws -> {:state :pos}, as last committed
        elsewhere (atom {})       ; the same, of those a watch names that no commit handed over
        owed-order (atom [])      ; workstreams owing a wake, in the order they became owed
        log! (fn [ws e] (binding [*out* *err*] (println "nido.core.buffer:" ws (.getMessage ^Throwable e))))
        ;; Every landing step owed now; one a later commit of the backlog ends is refused by the writer.
        open-landings! (fn [now]
                         (doseq [envelope (try (doall (landings {:now now :landing-argv landing-argv :upgrade-ready? upgrade-ready?} @states))
                                               (catch Throwable e (log! "landings" e) nil))]
                           (submit envelope)))
        ;; Every rebase the core owes now [rebase-rules-run-on-every-commit]; one a later commit of
        ;; the backlog ends is refused by the writer.
        open-rebases! (fn [now]
                        (doseq [envelope (try (doall (rebases {:rebase-argv rebase-argv :now now} @states))
                                              (catch Throwable e (log! "rebases" e) nil))]
                          (submit envelope)))
        t (doto (Thread. ^Runnable
                         (fn []
                           (loop [decided (System/currentTimeMillis) withheld? false]
                             ;; A backoff ends with no commit to say so, so wait no longer than the
                             ;; earliest one, and then decide the wakes again over the same states.
                             ;; `decided` is the time the last wakes were decided at: a backoff still
                             ;; pending then is waited for even when it has ended since. A wake
                             ;; withheld then is decided again no later than `withheld-retry-ms` on.
                             (let [x (if-let [ms (some->> [(next-retry-in @states decided)
                                                          ;; a watch's lapse, a :time condition or a
                                                          ;; lease's end, which no commit announces
                                                          (next-watch-in @states decided)
                                                          ;; a landing's backoff
                                                          (next-landing-in @states decided)
                                                          ;; a Job's budget running out
                                                          (next-expiry-in @states decided)
                                                          ;; the wait after a try of a rebase
                                                          (next-rebase-in @states decided)
                                                          ;; memory or cores another clutch or the host frees
                                                          (when (memory-waiting? @states) memory-retry-ms)
                                                          (when withheld? withheld-retry-ms)]
                                                         (remove nil?) seq (apply min))]
                                       (.poll q (long (- ms (- (System/currentTimeMillis) decided)))
                                              java.util.concurrent.TimeUnit/MILLISECONDS)
                                       (.take q))
                                   {:keys [batches stop?]} (pending-batches q x)
                                   ;; One observation time for this pass: the watches that fire, the
                                   ;; wakes, and — carried as `decided` — the next moment waited for,
                                   ;; so a deadline crossed during the pass is still due on the next.
                                   now (System/currentTimeMillis)]
                               (when-not (and stop? (empty? batches))
                                 (doseq [changes (or (seq batches) [[]])]
                                   (doseq [{:keys [ws state pos superseded? followed?]} changes
                                           ;; Never replaced by an older snapshot: a start's seed
                                           ;; read before a publish it is handed after.
                                           :when (not (some-> (@states ws) :pos (> pos)))]
                                     (swap! states assoc ws {:state state :pos pos})
                                     ;; A commit another of its batch followed decides nothing of its
                                     ;; own: the state that stands does.
                                     (doseq [envelope (try (when-not superseded?
                                                             (decisions (assoc opts :wakes? false) ws state pos))
                                                           (catch Throwable e (log! ws e) nil))]
                                       (submit envelope))
                                     (when followed?
                                       (open-rebases! now)
                                       (open-landings! now)))
                                   ;; The wakes owed, in the order they became owed: each batch
                                   ;; is one pass of the rules, so the workstreams it leaves owing
                                   ;; that owed nothing before join the order after every earlier
                                   ;; one, those of the same pass by workstream name.
                                   (let [owing (set (filter #(wake-owed? (:state (@states %)) max-failures) (keys @states)))]
                                     (swap! owed-order #(into (vec (filter owing %)) (remove (set %) (sort owing)))))
                                   ;; Every watch that fires now, over the states each batch
                                   ;; leaves, the one that set it too, so one set while its
                                   ;; condition still holds at the batch's end fires at once, one
                                   ;; whose condition a later batch ends still fires, and what
                                   ;; came and went within one batch fires nothing.
                                   (doseq [envelope (try (fires-due (merge (swap! elsewhere (fn [known] (watched-elsewhere read-ws known @states)))
                                                                           @states)
                                                                    now)
                                                         (catch Throwable e (log! "watches" e) nil))]
                                     (submit envelope))
                                   ;; Before the dispatcher, which passes over a unit's Job its
                                   ;; rebase comes before.
                                   (open-rebases! now)
                                   (open-landings! now))
                                 ;; The dispatcher: admit, starve and expire over every stream.
                                 ;; The machine's leases follow the Jobs as committed first:
                                 ;; what a Hold or an end released frees memory for this pass.
                                 (try (some-> (:sync! machine) (as-> f (f (machine-held @states))))
                                      (catch Throwable e (log! "machine leases" e)))
                                 (doseq [envelope (try (remove nil? (dispatch @states now (or (:hold! machine) (constantly true))
                                                                                #(ended-since? q %1 %2)))
                                                       (catch Throwable e (log! "dispatch" e) nil))]
                                   (submit envelope))
                                 (let [ws (try (wakes (assoc opts :now now) @states @owed-order)
                                               (catch Throwable e (log! "wakes" e) nil))]
                                   (doseq [envelope (remove :withheld? ws)]
                                     (submit envelope))
                                   (when-not stop?
                                     (recur now (boolean (some :withheld? ws)))))))))
                         "nido-buffer")
            (.setDaemon true) (.start))]
    {:queue q :thread t}))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} changed!
  "Hand the rules what one batch committed, as one message. Never blocks."
  [buffer changes]
  (.put ^java.util.concurrent.LinkedBlockingQueue (:queue buffer) (vec changes))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop applying the rules."
  [buffer]
  (.put ^java.util.concurrent.LinkedBlockingQueue (:queue buffer) ::stop)
  nil)
