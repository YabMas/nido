(ns nido.core.landing
  "The landing queue's rules: how a queued change moves from step to step, in what order changes
   stand, which steps are owed now, and when the upgrade the landings owe is due. Pure.

   HIDES the table of steps, what each outcome does to a place in the queue, how a second
   interruption differs from a first, and how long an upgrade may wait for the queue to empty.

   A change is queued by its Land and keeps that Land's place to the end. It is prepared outside the
   merge lane — several at once — and landed inside it, one at a time:

     :waiting → :preparing → :ready → :landing → :pushing → its unit merges, and it is gone
                                                          ↘ :needs-work   the conductor's, until queued again
                                                          ↘ :asks-person  interrupted too often, or for good

   Every attempt at a step ends in a LandingOutcome, and `transition` reads its :outcome and :cause
   alone. `nido.core.domain` folds the queue — one change per workstream, under :queued-landing —
   and refuses what these rules refuse; `nido.core.buffer` opens the Jobs they owe."
  (:require [clojure.string :as str]
            [nido.core.policy :as policy]))

(def ^{:malli/schema [:vector :any]} LandingOutcome
  "How one landing attempt ended. :landed names the commit main took and the tests that passed only
   when rerun; :needs-work says by :cause what only a change to the work can settle; :interrupted
   says by :cause that the attempt ended with no answer about the change — :never-fits that its Job
   asks more than the machine will ever have, which no further try changes. :ms is what each part of
   the attempt took."
  [:multi {:dispatch :outcome}
   [:landed [:map {:closed true}
             [:outcome [:= :landed]] [:commit :string]
             [:flaky [:vector [:map {:closed true} [:ns :string] [:test :string]]]]
             [:ms [:map-of :keyword :int]]]]
   [:needs-work [:map {:closed true}
                 [:outcome [:= :needs-work]]
                 [:cause [:enum :conflict :check-refused :claim-refuted :claim-unjudged :tests-red
                          :nothing-to-land :gate-failed]]
                 [:words [:string {:min 1}]]
                 [:ms [:map-of :keyword :int]]]]
   [:interrupted [:map {:closed true}
                  [:outcome [:= :interrupted]]
                  [:cause [:enum :core-unreachable :timed-out :cancelled :unreadable :not-started :never-fits :died]]
                  [:words :string]
                  [:ms [:map-of :keyword :int]]]]])

(def ^{:malli/schema [:vector :any]} QueuedLanding
  "One change in the queue: its unit, its place — the log position of the Land that queued it — and
   the step it is at. :onto is the main it was prepared against; :tip the arc's tip it read, which
   every later preparation copies again until the change needs work;
   :interrupted counts its interruptions in a row; :retry-at is when a backoff ends; :words is why
   it last left a step unfinished; :pushing is the commit an admitted, unanswered push names."
  [:map {:closed true}
   [:unit :string] [:place :int]
   [:step [:enum :waiting :preparing :ready :landing :pushing :needs-work :asks-person]]
   [:onto {:optional true} :string] [:tip {:optional true} :string]
   [:interrupted :int] [:retry-at {:optional true} :int]
   [:words {:optional true} :string] [:pushing {:optional true} :string]])

(def ^{:malli/schema [:vector :any]} UpgradeOwed
  "An upgrade the services owe, for all the unpaid landings or for the older of them: the newest commit
   it pays for, when the oldest landed, whether the dashboard alone is owed and, once a try started no
   upgrade, how many in a row did not, when the next one is due and why the last one did not start."
  [:map {:closed true} [:commit :string] [:since :int] [:dashboard-only :boolean]
   [:tries {:optional true} :int] [:retry-at {:optional true} :int] [:words {:optional true} [:maybe :string]]])

(def ^:private causes
  "Each ended outcome's causes, as LandingOutcome names them."
  {:needs-work  #{:conflict :check-refused :claim-refuted :claim-unjudged :tests-red :nothing-to-land :gate-failed}
   :interrupted #{:core-unreachable :timed-out :cancelled :unreadable :not-started :never-fits :died}})

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} outcome?
  "Whether `o` is a LandingOutcome. Read by hand, so the core needs no schema library to refuse a
   malformed one. A :needs-work outcome says what it needs: one with blank words is none."
  [{:keys [outcome commit flaky cause words ms] :as o}]
  (boolean
   (and (map? o) (map? ms) (every? keyword? (keys ms)) (every? int? (vals ms))
        (case outcome
          :landed (and (string? commit) (vector? flaky)
                       (every? #(and (string? (:ns %)) (string? (:test %)) (= 2 (count %))) flaky)
                       (= #{:outcome :commit :flaky :ms} (set (keys o))))
          (:needs-work :interrupted) (and (contains? (causes outcome) cause) (string? words)
                                          (or (= :interrupted outcome) (not (str/blank? words)))
                                          (= #{:outcome :cause :words :ms} (set (keys o))))
          false))))

(def ^{:malli/schema [:set :keyword]} underway
  "The steps before :needs-work: the queue moves the change on by itself, so nobody is directed to
   land or rebase it and nothing about its unit wakes the conductor."
  #{:waiting :preparing :ready :landing :pushing})

(defn- moved
  "`q` at `step`, with the keys `ks` a step no longer holds dropped."
  [q step & ks]
  (assoc (apply dissoc q ks) :step step))

(defn- interrupted
  "`q` after one more interruption by `cause` at `at`: waiting out a delay that doubles with each in
   a row, or the person's once the cap is reached — at once where the machine can never run it. A push the attempt began and nobody answered
   stays named in :pushing, so the next attempt reads main for it before anything else."
  [q {:keys [cause words]} at]
  (let [n (inc (:interrupted q))
        ;; :tip stays: the next attempt prepares the revision this landing started with
        q (assoc (moved q :waiting :onto :retry-at) :interrupted n :words words)]
    (if (or (= :never-fits cause) (>= n (policy/of [:landing :max-interruptions])))
      (assoc q :step :asks-person)
      (assoc q :retry-at (+ (or at 0) (policy/backoff-ms (policy/of [:landing :backoff]) n))))))

(defn ^{:malli/schema [:=> [:cat :QueuedLanding :map] [:or :QueuedLanding [:map [:refused :keyword]]]]}
  transition
  "Queued change `q` moved by `event` to its next step, or {:refused why}. Events:
     {:event :started :step :prepare|:land :now ms}
                                              a Job of that step is opened at :now, refused while
                                              the change waits out an interruption's delay. Without
                                              :now it is one already admitted, being folded
     {:event :prepared :onto :tip}            it is ready, checked on that main
     {:event :prepare-again :words}           main or a review moved under it and the check no longer clears
     {:event :push-admitted :commit}          its push began
     {:event :push-refused}                   origin's main does not hold the commit that push named
     {:event :ended :outcome LandingOutcome :at ms}
     {:event :stopped :words}                 its unit needs somebody before it can go on
     {:event :requeued}                       the work was done, or the person said try again
   Its place never changes."
  [{:keys [step retry-at] :as q} {:keys [event outcome at now onto tip words commit] :as e}]
  (let [no {:refused :landing-step-does-not-follow}]
    (case event
      :started       (case [step (:step e)]
                       [:waiting :prepare] (if (and now retry-at (< now retry-at))
                                             {:refused :landing-backing-off :until retry-at}
                                             (moved q :preparing :retry-at))
                       [:ready :land]      (moved q :landing)
                       no)
      :prepared      (if (= :preparing step) (assoc (moved q :ready :retry-at) :onto onto :tip tip) no)
      ;; no interruption: the count stands, and nothing is waited for
      ;; the arc's tip stays, so preparing again copies the very revision this landing started with
      :prepare-again (if (= :landing step)
                       (assoc (moved q :waiting :onto :retry-at) :words words)
                       no)
      :push-admitted (if (and (= :landing step) (string? commit)) (assoc (moved q :pushing) :pushing commit) no)
      ;; the push is answered: a change still in the lane is landing again, one between attempts stays
      :push-refused  (cond (nil? (:pushing q)) no
                           (= :pushing step)   (moved q :landing :pushing)
                           :else               (dissoc q :pushing))
      :ended         (if-not (#{:preparing :landing :pushing} step)
                       no
                       (case (:outcome outcome)
                         ;; main holds it: its unit merges with this outcome, which takes it out
                         :landed      (assoc (moved q :pushing :words :retry-at) :pushing (:commit outcome))
                         :needs-work  (assoc (moved q :needs-work :onto :tip :retry-at :pushing)
                                             :words (:words outcome) :interrupted 0)
                         :interrupted (interrupted q outcome at)
                         no))
      ;; not once a push may have begun: whether it landed is read before anything else is asked
      :stopped       (if (and (underway step) (nil? (:pushing q)))
                       (assoc (moved q :needs-work :onto :tip :retry-at) :words words)
                       no)
      :requeued      (if (#{:needs-work :asks-person} step)
                       (assoc (moved q :waiting :retry-at) :interrupted 0)
                       no)
      no)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map]] [:vector :map]]} queue
  "Every queued change over `states` ({ws state}), each with its :ws, earliest Land first."
  [states]
  (->> (for [[ws st] states :let [q (:queued-landing st)] :when q] (assoc q :ws ws))
       (sort-by (juxt :place :ws))
       vec))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} queued
  "`:queued-change`: a workstream's change in the landing queue, as where it stands is worked out of it."
  [{k :ws} {:keys [core]}]
  (when-let [q (get-in (first (vals core)) [:core :state :queued-landing])]
    [{:ws k :queue :landing :place (:place q)}]))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} positions
  "`:landing-order`: each queued change's 1-based :position in the clutch's one queue (`queue`), and how
   many it holds (:of)."
  [{q :queue} {:keys [changes]}]
  (let [order (queue (into {} (map (fn [c] [(:ws c) {:queued-landing (select-keys c [:place])}])) (vals changes)))]
    (map-indexed (fn [i c] {:queue q :ws (:ws c) :position (inc i) :of (count order)}) order)))

(def ^:private over #{:succeeded :failed :aborted :cancelled})

(defn- active?
  "Whether Job `t` has yet to end."
  [t]
  (if-let [m (:machine t)]
    (not (over (:state m)))
    (contains? #{:running :asked :resolved} (:status t))))

(defn ^{:malli/schema [:=> [:cat :map :map] :boolean]} waits-for-the-landing?
  "Whether Job `t` of workstream state `st` is a unit's turn that waits for the landing of its
   unit's change to end: it never began, and the queue is moving the change on while the unit's base
   is not its project's newest noted main — which only the landing, or its handing the change back,
   makes it. No step of the landing waits for it: each would wait for the other for good."
  [st {:keys [unit spec machine]}]
  (let [q     (:queued-landing st)
        u     (get-in st [:units unit])
        noted (get-in st [:mains (:project u) :commit])]
    (boolean (and u machine (empty? (:admissions machine)) (not= :command (:executor spec))
                  (= unit (:unit q)) (underway (:step q))
                  noted (not= noted (:base u))))))

(defn- in-lane?
  "Whether Job `t` of workstream state `st` waits for or holds the merge lane. A turn that waits for
   the landing of its unit's change does neither, whatever it requests: the dispatcher asks nothing
   for it until that landing ends, so a landing it kept from the lane would never start."
  [st t]
  (and (active? t) (not (waits-for-the-landing? st t))
       (some #(= "merge-lane" (:resource %)) (get-in t [:machine :requests]))))

(defn- startable?
  "Whether a step of `unit` may start on `st`: the unit is open, its session is there to land
   from, and nobody holds it — no Job of it unfinished save a turn that waits for this very landing, no takeover, nothing unknown about what its last Job did, and no open question to the
   person that concerns it."
  [st unit]
  (let [u    (get-in st [:units unit])
        jobs (filter #(= unit (:unit %)) (vals (:jobs st)))
        ids  (set (map :id jobs))]
    (and (= :open (:status u)) (not (:held? u)) (empty? (:unknowns u)) (not (:closed? st))
         (= :ready (get-in u [:session :status]))
         (not-any? #(and (active? %) (not (waits-for-the-landing? st %))) jobs)
         (not-any? (fn [a] (and (= :open (:status a)) (nil? (:kind a))
                                (or (nil? (:concerns a)) (= unit (:concerns a)) (some ids (:binds a)))))
                   (vals (:operator-asks st))))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} moves-on?
  "Whether the queue moves the change of workstream state `st` on by itself: a Job of its step runs,
   or it waits its turn and its unit may start the next one. False for a change nothing can start,
   and where none is queued — so a wait nobody will end is never read as one."
  [st]
  (let [{:keys [unit step]} (:queued-landing st)]
    (boolean (or (#{:preparing :landing :pushing} step)
                 (and (#{:waiting :ready} step) (startable? st unit))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :UpgradeOwed] :map] :UpgradeOwed]} join-upgrade
  "The upgrade owed once the landing `landed` ({:commit :at :dashboard-only}), pushed after every one
   `owed` stands for, has reached main too: onto its commit, waiting since the oldest, the dashboard's alone only while every landing
   it stands for is. The tries that never started an upgrade are the owed upgrade's, not a landing's:
   the count, the wait and the last reason of those it stands for stay as they are when another joins.
   One an upgrade already failed for (:failed?) brings none of its own, so what is owed after it
   counts from nothing."
  [owed {:keys [commit at dashboard-only failed? tries retry-at words]}]
  (let [wait  (max (:retry-at owed 0) (if failed? 0 (or retry-at 0)))
        later (cond-> (if (and tries (not failed?) (> tries (:tries owed 0)))
                        {:tries tries :words words}
                        (select-keys owed [:tries :words]))
                (pos? wait) (assoc :retry-at wait))]
    (merge {:commit         commit
            :since          (if owed (min (:since owed) at) at)
            :dashboard-only (boolean (and dashboard-only (or (nil? owed) (:dashboard-only owed))))}
           later)))

(defn ^{:malli/schema [:=> [:cat :int] :int]} after-another
  "When an upgrade owed that found another one under way at `now` is looked at again: soon, and
   without that counting as a try, since the other has its own end and may itself pay it."
  [now]
  (+ now (:base-ms (policy/of [:landing :backoff]))))

(defn ^{:malli/schema [:=> [:cat [:maybe :UpgradeOwed] :int] :map]} put-off
  "What one more try that started no upgrade makes of `owed` at `now`: {:tries n :retry-at ms}, the
   wait growing as an interrupted landing's does, or {:tries n :over? true} once that many in a row
   are as many as a landing is given."
  [owed now]
  (let [n (inc (:tries owed 0))]
    (if (>= n (policy/of [:landing :max-interruptions]))
      {:tries n :over? true}
      {:tries n :retry-at (+ now (policy/backoff-ms (policy/of [:landing :backoff]) n))})))


(defn- unpaid
  "Every landing over `states` no upgrade has paid, in the order their pushes were admitted."
  [states]
  (sort-by (juxt #(:place % 0) :at) (mapcat :unpaid-landings (vals states))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map]] [:maybe :UpgradeOwed]]} upgrade-missing
  "What the clutch's services are without: every landing over `states` no upgrade has paid, those one
   failed for included, joined as `upgrade-owed` joins them — so a release that holds what this names
   holds each of them, and the dashboard's alone never answers for a landing that needed all."
  [states]
  (reduce join-upgrade nil (unpaid states)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map]] [:maybe :UpgradeOwed]]} upgrade-owed
  "The upgrade the clutch's services owe: every landing over `states` no upgrade has paid yet
   (:unpaid-landings, each {:commit :at :place :dashboard-only :failed? :tries :retry-at :words}), joined in the order their
   pushes were admitted (:place) — one at a time under the merge lane, so the order main took them in,
   which when each was recorded (:at) is not: a push cut off is recorded by a later attempt.
   Nil when none is owed — and while an upgrade onto the one pushed last failed, since trying that
   commit again would fail again: only a landing pushed after it makes one owed, never an older one
   recorded late [failed-upgrade-waits-for-a-new-landing]."
  [states]
  (let [ls (unpaid states)]
    (when (and (seq ls) (not (:failed? (last ls))))
      (reduce join-upgrade nil ls))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :string] [:set :string]]} stands-for
  "The commits of the landings an upgrade onto `commit` pays: its own and every unpaid one main took
   before it."
  [states commit]
  (let [[before [it]] (split-with #(not= commit (:commit %)) (unpaid states))]
    (if it (into #{commit} (map :commit) before) #{})))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] fn?] [:maybe :UpgradeOwed]]} upgrade-ready
  "The part of the upgrade owed over `states` that can go live now, or nil: all of it where it is the
   dashboard's alone, which goes on from nothing; else the landings up to the last one whose
   release has what it goes on from (`ready?`, of a commit), unless an upgrade onto that one failed."
  [states ready?]
  (when-let [all (upgrade-owed states)]
    (if (:dashboard-only all)
      all
      (let [ls (reverse (drop-while #(not (ready? (:commit %))) (reverse (unpaid states))))]
        (when (and (seq ls) (not (:failed? (last ls)))) (reduce join-upgrade nil ls))))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int fn?] [:maybe :UpgradeOwed]]}
  upgrade-due
  "The upgrade due over `states` at `now`, or nil: the dashboard's move at once; a full one only onto a
   commit whose release has what it goes on from (`ready?`) — the newest landed once no queued change
   is preparing, ready, landing or pushing, and once the oldest landing has waited the bound, whatever
   the queue holds, the newest that has it. None while it waits for its next try, so landings go on
   meanwhile."
  [states now ready?]
  (when-let [can (upgrade-ready states ready?)]
    (when (and (<= (:retry-at can 0) now)
               (or (:dashboard-only can)
                   (>= (- now (:since can)) (policy/of [:landing :upgrade-after-ms]))
                   (and (= (:commit can) (:commit (upgrade-owed states)))
                        (not-any? #(#{:preparing :ready :landing :pushing} (:step %)) (queue states)))))
      can)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int fn?] [:maybe :UpgradeOwed]]} preparation-due
  "The upgrade owed over `states` whose release still has nothing to go on from, to be made at `now`, or
   nil: none is while another upgrade is due or it waits for its next try, and the dashboard's move
   needs none."
  [states now ready?]
  (let [all (upgrade-owed states)]
    (when (and all (<= (:retry-at all 0) now) (not (:dashboard-only all)) (not (ready? (:commit all))) (nil? (upgrade-due states now ready?)))
      all)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int fn?] [:vector :map]]} owed
  "The steps to start at `now` over `states` ({ws state}), each {:ws :unit :step}: a :prepare for
   every waiting change whose backoff has passed, in Land order, up to the preparation bound; and
   one :land, the earliest ready change, while nothing waits for or holds the merge lane and no
   upgrade is due (`ready?` as `upgrade-due` asks it)."
  [states now ready?]
  (let [q     (queue states)
        may?  (fn [{:keys [ws unit]}] (startable? (states ws) unit))
        step  (fn [s {:keys [ws unit]}] {:ws ws :unit unit :step s})
        room  (- (policy/of [:landing :max-preparing]) (count (filter #(= :preparing (:step %)) q)))
        ready (first (filter #(and (= :ready (:step %)) (may? %)) q))
        lane-taken? (fn [st] (some (partial in-lane? st) (vals (:jobs st))))
        ;; read only where a change is ready for it: it looks at every Job of the clutch
        lane-free? #(and (nil? (upgrade-due states now ready?))
                         (not-any? lane-taken? (vals states)))]
    (into (mapv #(step :prepare %)
                (take (max 0 room)
                      (filter #(and (= :waiting (:step %)) (<= (:retry-at % 0) now) (may? %)) q)))
          (when (and ready (lane-free?)) [(step :land ready)]))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:maybe :int]]} next-due
  "The epoch ms after `now` of the next moment a step comes due with no commit to say so — a landing
   backoff ending, or the owed upgrade's wait — or nil."
  [states now]
  (some->> (queue states) (filter #(= :waiting (:step %))) (keep :retry-at)
           (cons (:retry-at (upgrade-owed states) 0)) (filter #(> % now)) seq (apply min)))
