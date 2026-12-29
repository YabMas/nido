(ns nido.core.domain
  "The rules a workstream and its units of work change by, and a UnitOfWork with no workstream by: what each may be, which
   commands a state admits, and what each yields.

   A workstream is the arc that composes units of work. A unit is one goal and its argument in one
   project. Agent work runs as jobs, either for a unit or, with no unit, for the workstream's
   conductor. A job that asks holds a pending call until a resolution is recorded for it. An
   operator ask is what the conductor puts to the person, and it is bound to one or more pending
   calls. Resolving a call does not restart the job: it becomes :resolved, and resuming it is a
   command of its own, recorded before the resumption is attempted and admitted only once nothing
   else runs where it would. For a conductor job that matters: the person may answer while
   another conductor job runs, and the conductor still runs one job at a time.

   Two pure functions carry everything:
     `decide` takes a state and a command to {:events [...]} or {:refused {:reason kw ...}}
     `evolve` folds one event into a state

   Every event records an input nido cannot recompute, such as a person's command, a job's outcome
   or a conductor's decision. A consequence the fold can derive is never itself an event: holding a
   unit is one :unit-held event, and the fold cancels its job and withdraws its asks. So a state is
   always `(reduce evolve empty-state events)`, and that equality is what core-store's rebuild
   checks.

   `violations` states the invariants as data, and an empty result means the state is legal. No
   command `decide` accepts yields a state with violations; the tests check this over generated
   command sequences, and core-store's constraints restate the same rules at the table level.

   A unit's session is part of its state. What the session should be is derived, never an event:
   up while the unit is open, stopped once it merged or its goal was retracted (its working copy
   kept on disk), destroyed once the workstream closed. What it is changes only by a recorded
   provisioning attempt and that attempt's recorded outcome, so a provisioner killed between the
   two leaves an attempt pending that a start finds and makes again. A session recorded ready that
   is known to be down — the host it ran on booted since — is recorded lost: it reads as never
   brought up, its worktree kept, so what it should be is owed again.

   A UnitOfWork with no workstream is the other kind of stream: one fire of a trigger, with no
   ledger, conductor, inbox, chat or operator ask. `:start-unit-of-work` opens it with exactly one
   unit, named by the UnitOfWork's id, whose first
   job is the trigger's and whose session is provisioned with the trigger's profile. Only that
   unit's mechanics are admitted on it — provisioning, its first job, that job's outcome. Its
   job ending, or its session failing to come up, finishes the unit, and the UnitOfWork is over:
   its session is destroyed and nothing on it runs again. It has nobody to ask, so an :asked
   outcome reported for its job is recorded as a failure.

   A journal is the third: records only, kept across units of work — no unit, job, ask or identity.
   `:open-journal` makes an empty stream one. A record is any map with a keyword `:kind`, which
   is all the core reads of it: what each kind holds is its writer's to check. Records are
   appended, never changed, on a journal and on a UnitOfWork while its unit is open — what that UnitOfWork did —
   each naming the record seq its author read, so two authors racing are ordered and the later
   refused.

   A loop is the fourth: one review loop — a diff review, a baseline or a design round — keyed
   by its id. `:open-loop` makes an empty stream one, naming the loop's workstream, kind
   and target; every event the loop emits is appended to it as a record, and `:end-loop` closes it
   with the loop's terminal status, after which it admits nothing. A loop that ran before loops were
   streams is brought in whole by `:import-loop`, opened, filled and ended in one command; only
   an import may name no workstream, since a loop that ran without one cannot be given one now.

   A workstream's review claim is part of its state: {:loop :kind :target :lease-until}, the
   loop that holds the workstream's review, with the lease it was taken with. It holds until it is
   released or lapses: its lease — renewed by its holder — is control's, which ends a dead loop's
   claim with `:lapse-review-claim` once the lease has passed, stamped by the writer with the lease
   control holds then.

   Pure: no clock, no ids minted, no I/O. Ids and times arrive in commands."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [nido.core.job :as job]
            [nido.core.landing :as landing]
            [nido.core.policy :as policy]
            [nido.core.rebase :as rebase]
            [nido.core.streams :as streams]))

;; ── the state ────────────────────────────────────────────────────────────────

(def empty-state
  "A stream before its first event: a workstream until `:start-unit-of-work` makes it a UnitOfWork."
  {:units         {}    ; unit-id -> {:id :project :goal :status #{:open :merged :retracted :finished}
                        ;             :held? bool :unknowns #{key} :landing? bool :session session
                        ;             :landing-refused-under n :landing-refusals [{:seq :step (:at)}] :landing-added {pr at}
                        ;             :landing-asked-under n}
                        ; :opened: its ordinal among the workstream's units, by opening
                        ; :landing-refused-under: the occurrence of the :merge grant held when a
                        ; :landing step refused or ejected was appended while the unit was open
                        ; (`landing-refused-under`); :landing-refusals: every such step, by its
                        ; ledger seq, so a reader can hear each once, and GitHub's time for it
                        ; when the entry gives one (:at); :landing-added: {pr at}, GitHub's time of
                        ; the newest recorded add of each PR to the merge queue
                        ; (`landing-added`), before which a removal fails nothing. A :submitted or :queued step under
                        ; that grant takes the first off and keeps the second (`landing-on-its-way`);
                        ; :landing-asked-under: the occurrence held when its landing steps were
                        ; interrupted so often that the person was asked
                        ; session: {:status #{:none :ready :failed :stopped :destroyed :refused}
                        ;           :cwd str|nil :attempt {:id :want}|nil :detail :why-kept? :name?}
                        ; :name: the session the provisioner last ran an :up under — what a start
                        ; that failed is kept under; absent on a unit no :up named one for
                        ; :refused: its destroy was refused because its working copy is not the
                        ; session's own to remove; terminal, never attempted again
                        ; :why-kept: a refused destroy's reason as a page says it, beside the whole
                        ; message in :detail; absent on one recorded before it was carried
   :jobs         {}    ; job-id -> {:id :unit (nil = conductor) :status :spec :attempt
                        ;             :call :resolution :resolved-call :ended-by :detail :stuck :exited
                        ;             :asked-before :ended-under-merge?}
                        ; :stuck {:attempt :reason}: the runner ended that Attempt and saw it alive past its grace
                        ; :exited n: the latest Attempt whose exit is recorded (every recorded outcome sets it)
                        ; :asked-before n: the ordinal the next job to start had when it last asked, so
                        ; a job started since that ask is one whose :started is n or more
                        ; :ended-under-merge? marks a unit job that ended other than completed
                        ; while the workstream held the :merge grant and its unit had not merged —
                        ; a failed landing, which no later state can recompute (`under-merge`);
                        ; :merge-occurrence beside it names the grant held then, until a :submitted
                        ; or :queued step under that grant takes it off (`landing-on-its-way`).
                        ; :machine is the Job as core-job holds it — {:state :opened-at :admissions
                        ; :attempts :requests :timeouts} — moved by core-job's one machine: opened
                        ; :pending, admitted (`:admit-job`), :starved while a Request does not fit
                        ; (`:starve-job`), :held while it asks, :aborted when its :budget ran out
                        ; (`:expire-job`). A job opened before Jobs were admitted has none, and
                        ; reads as admitted.
                        ; :place is the place in line a unit's job took over from the job before
                        ; it, which an ask cancelled before it was ever admitted (`arrival`).
                        ; :spec {:executor kw? :instructions str ...} is what the executor runs;
                        ; :attempt counts the job's Attempts, 1 at start and one more per resumption,
                        ; so an outcome names the Attempt it is for and a stale one is refused.
                        ; A settled Job (`job-settled?`) holds no executor payload, and a settled
                        ; client Job is held only among the stream's newest
                        ; `settled-client-jobs-held` (`:jobs-settled`).
   ;; :job-seq     n    ; how many Jobs the stream has ever opened, which numbers the next one's
                        ; :started. Absent until the first.
   ;; :presence    {}   ; on a Session's stream alone: member name -> {:up? :why :since :at}, whether it
                        ; is up as last committed (`session-members-up`), and :since which registration.
                        ; A member with none has not been seen up; one that left has none.
   ;; :settled-clients [] ; the settled client Jobs held, oldest to settle first. Absent until the first.
   :operator-asks {}    ; ask-id  -> {:id :binds #{job-id} :concerns unit-id|nil :status :content}
   :landing-order #{}   ; #{[before after]}: `after` lands only once `before` has merged
   :inbox         {}    ; item-id -> what the conductor has yet to hear: a unit job's outcome or
                        ; ask, a merge, a release, an unknown. A conductor job hears items by
                        ; naming them when it starts, which takes them out; one that fails or is
                        ; cancelled puts them back, because it did not dispose of them.
   :inbox-seq     0     ; how many items the inbox has ever held, which numbers the next one
   :conductor-failures 0 ; conductor jobs failed since one last completed or asked,
                        ; not counting an Attempt the host refused resources to (`exhausted?`)
   :conductor-exhaustions 0 ; conductor jobs the host refused resources to, since one last
                        ; completed or asked; each defers the next wake (`:conductor-retry-at`)
   :conductor-retry-at nil ; epoch ms before which the conductor is not woken again, or nil
   :conductor-stopped? false ; a stop ask is open on the conductor; nothing wakes it until answered
   :grants        {}    ; grant kind -> {:by str :occurrence n}: what the person granted and has not
                        ; yet spent; :occurrence numbers the giving, so a spend can name the one it read
   :grant-seq     0     ; how many grants have ever been given, which numbers the next one
   ;; :land-at ms       ; when the Land that queued its newest change was given
   ;; :queued-landing {} ; the workstream's one change in the landing queue, a QueuedLanding
                        ; (`nido.core.landing`): absent while none is queued
   ;; :unpaid-landings [] ; the landings no core upgrade has put the services onto yet, each
                        ; {:commit :at :place :dashboard-only :failed? :tries :tried-at :retry-at :words},
                        ; :place the log position its push was admitted at; :tries how many tries of
                        ; the upgrade in a row started none while it was owed, the last at :tried-at
                        ; for the reason :words, the next no earlier than :retry-at. Absent until the first.
   ;; :pushes      {}   ; commit -> the log position its push was admitted at, until main is known
                        ; to hold the commit or to have refused it. Absent until the first.
   ;; :hand-pushes {}   ; of those, the ones a person's landing made, commit -> {:at :flaky
                        ; :dashboard-only?}: no queued change's next attempt reads main for them, so
                        ; `nido.core.reconcile/pay-upgrade!` has main read for one left unanswered
   ;; :joined-push  commit ; the queued change's admitted push that already joined :unpaid-landings,
                        ; so ending its landing later — perhaps after an upgrade paid for it — does
                        ; not owe it again. Absent until the first.
   ;; :joined-at   ms   ; when it did, and
   ;; :joined-paid-at ms ; when an upgrade paid for it, absent while none has: what its landing's entry,
                        ; however much later written, times main taking it and that upgrade by
   ;; :notices     #{}  ; every notice id posted to the workstream, kept for its life, so a notice
                        ; is posted once (`:post-notice`). Absent until the first notice, so a
                        ; state that never had one reads as it did before notices were a kind.
   ;; :claim-on-main {}  ; what main holds of the claim the newest :design looked for states
                        ; (`:note-claim-on-main`): {:design seq :standing :commits :generics :main
                        ; :why :looked-at}. Absent until the first note.
   ;; :mains       {}   ; project -> {:commit :observed-at}: the newest main of the project noted on
                        ; the workstream (`:note-main-moved`), newest by :observed-at (epoch ms).
                        ; Absent until the first note, so a state that never had one reads as it did.
                        ; A unit carries :base, the commit it was last brought onto — or the main
                        ; its project had noted when it opened; :rebase, what the core's tries of
                        ; its rebase left (`nido.core.rebase`); :rebase-failed, the commit an
                        ; agent's last failed rebase was tried against; and :moved {:from}, the base
                        ; its last agent Job knew, until the next one is told it moved. Each is
                        ; absent until there is one.
   :chat          []    ; [{:id :from #{:person :conductor} :text :job :images}] in the order posted;
                        ; :images, on a person's message that carried any, are their digests: the
                        ; bytes and media type are kept by digest outside the events (`nido.core.images`)
   :closed?       false
   :identity      nil   ; what the workstream is: {:project :external-refs :created-at :intake?
                        ; :facets? :title?}; nil until it is created or imported
   ;; :binding     nil  ; the recipe the workstream runs, {:qa :landing :by}: what its project's
                        ; registry declared when it opened or was last activated, or when it was
                        ; backfilled (:by :opened | :activated | :backfill). Absent until bound,
                        ; so a state from before bindings reads as it did.
   :ledger        []})  ; the work records' index rows, in seq order: {:seq :kind :at :ext ...},
                        ; a :landing's also with its :pr and :event-at, GitHub's time of its step, when it has one.
                        ; An entry's content is in its :entry-appended event, never in the state,
                        ; so every feed message about a workstream stays the size of its index.
                        ; A UnitOfWork's state also carries :unit-of-work, its identity {:id :project
                        ; :trigger :goal :profile :payload :fired-at}: absent on a workstream.
                        ; A journal's carries :journal {:project :name}, and it, a UnitOfWork's and a
                        ; loop's carry :record-count and :record-newest {kind seq}: each kind's
                        ; newest record. The records themselves are kept by (stream, seq) beside
                        ; the state, never in it.
                        ; A loop's carries :loop {:id :project :ws :kind :target :started-at
                        ; :imported?} and, once ended, :loop-end {:status :at :rounds}.
                        ; A workstream's :review-claim {:loop :kind :target :lease-until} is the
                        ; loop that holds its review claim, with the lease it was taken with;
                        ; absent once released or lapsed.
                        ; A workstream's :watches {id watch} are its open watches, each
                        ; {:id :on :why :by :set-at :lapses-at} (`parse-condition`), numbered by
                        ; :watch-seq, how many it has ever been set; absent until the first is set.
                        ; The `sources-stream`'s state is {:running-sources #{id}} beside
                        ; empty-state's keys, and admits nothing but `:record-running-sources`.
                        ; The `release-stream`'s is {:running-release name} beside them, and
                        ; admits nothing but `:record-running-release`.
                        ; The `triggers-stream`'s is {:project-triggers {project [trigger]}}
                        ; beside them, and admits nothing but `:record-triggers`.

(def person-input-kinds
  "The inbox items that carry a person's input. A wake for an inbox holding one is never capped."
  #{:chat :ask-answered :blocker-answered :woken})

(def max-message-images
  "How many images one chat message may carry."
  4)

(def active-statuses
  "A job in one of these statuses is active, so it counts against its unit. Only :running counts
   against the conductor's one job at a time."
  #{:running :asked :resolved})

(defn- client-job?
  "Whether `job` was opened by a process outside the core (`:open-job`): owned by its Owner, its
   Attempt started and awaited by its opener, heard by no conductor and no unit."
  [job]
  (some? (:owner job)))

(defn- conductor-job? [job] (and (nil? (:unit job)) (not (client-job? job))))

(def ^{:malli/schema :keyword} command-executor
  "The keyword a Job's spec names the command executor by: it runs the spec's `:argv` in its
   `:cwd`, no agent, so the Job needs no session to run in."
  :command)

(defn- command-spec?
  "Whether `spec` names the command executor."
  [spec]
  (= command-executor (:executor spec)))

(def ^{:malli/schema :keyword} core-rebase
  "The JobType of the Job the core rebases a unit with: a command Job of the unit, opened only where
   `core-rebases-due` names it. It is no turn of the unit's — nobody asked for it, no conductor
   hears it end, and a hold or an ask leaves it running."
  :core-rebase)

(defn- core-rebase-spec? [spec] (and (command-spec? spec) (= core-rebase (:job-type spec))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} core-rebase?
  "Whether `job` is the core's rebase of a unit (`core-rebase`), and so no turn of the unit's. A
   settled one is still read as one: its spec keeps its executor and JobType."
  [job]
  (boolean (and (some? (:unit job)) (core-rebase-spec? (:spec job)))))

(defn- command-unit?
  "Whether UnitOfWork `state`'s unit `unit` was opened with a first Job on the command executor."
  [state unit]
  (boolean (and (:unit-of-work state) (command-spec? (get-in unit [:first-job :spec])))))

(declare active-jobs)

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :keyword]]} session-want
  "What unit `unit`'s session should be in `state`: :up, :stopped or :destroyed — or nil for a
   UnitOfWork whose first Job runs on the command executor, which owes no session. A unit that is
   over may still have a job waiting on an answer, which resumes it in its session: between phases,
   or once the next phase has reopened the workstream. So a session is wanted up until that job
   ends, except where the workstream is discarded or closed for good."
  [state unit]
  (cond
    (command-unit? state unit)  nil
    (or (:discarded? state)
        (and (:closed? state) (not= :between-phases (:closed-as state)))) :destroyed
    (seq (active-jobs state (:id unit))) :up
    (:closed? state)            :destroyed
    (= :open (:status unit))    :up
    ;; A UnitOfWork is over once its unit is: nothing will run in its session again.
    (:unit-of-work state)                :destroyed
    :else                       :stopped))

(def ^:private reached
  "The session status each want is reached at."
  {:up :ready :stopped :stopped :destroyed :destroyed})

(declare session-jobs)

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} sessions-owed
  "Every unit of `state` whose session is not what it should be, with the want: [{:unit :want}],
   with :project, :cwd once the session has one, and :profile when the unit names the session
   profile to make it with. Whether an attempt at it is already being made is control's, not
   the log's. A failed bring-up is not owed again until it is retried: the conductor hears the
   failure and decides. A refused destroy is owed nothing ever again: the refusal is
   deterministic, and retrying it would only refuse again. A want control gave up on is owed
   nothing more until the want changes."
  [state]
  (for [u (sort-by :id (vals (:units state)))
        :let [want (session-want state u)
              {:keys [status gave-up]} (:session u)]
        :when (and (some? want)
                   (not= :refused status)
                   (not= want gave-up)
                   (not= (reached want) status)
                   ;; a session is never taken down under a job still active in it
                   (or (= :up want) (empty? (session-jobs state (:id u))))
                   (not (and (= :up want) (= :failed status)))
                   ;; nothing to stop or destroy where nothing was ever brought up
                   (not (and (not= :up want) (= :none status)))
                   (not (and (= :stopped want) (= :destroyed status))))]
    (cond-> {:unit (:id u) :want want :project (:project u) :cwd (get-in u [:session :cwd])}
      (:profile u) (assoc :profile (:profile u)))))

(defn- session-jobs
  "The active jobs that work in `unit-id`'s session, the core's rebase among them — or the
   conductor's when `unit-id` is nil."
  [state unit-id]
  (filter #(and (= unit-id (:unit %)) (not (client-job? %)) (active-statuses (:status %)))
          (vals (:jobs state))))

(defn- active-jobs
  "The active jobs of `unit-id`, or of the conductor when `unit-id` is nil. The core's rebase of a
   unit is none of them."
  [state unit-id]
  (remove core-rebase? (session-jobs state unit-id)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :keyword]]} code-held
  "Why a unit's job may not change code on this workstream, or nil when it may: nido's recipe
   runs on it — the newer of its :activated and :deactivated entries is an :activated — and no
   design stands cleared, :design-not-cleared. A design stands cleared when a :design-cleared or
   :design-approved is newer than the newest :design and the newest :retraction. Read off the
   ledger's index, so the arc is judged in the one place every job starts through."
  [state]
  (let [l      (:ledger state)
        newest (fn [kinds] (or (:seq (last (filter #(kinds (:kind %)) l))) 0))
        act    (last (filter #(#{:activated :deactivated} (:kind %)) l))]
    (when (= :activated (:kind act))
      (let [d (newest #{:design})
            c (newest #{:design-cleared :design-approved})]
        (when-not (and (pos? d) (> c d) (> c (newest #{:retraction})))
          :design-not-cleared)))))

(defn- landing-queued?
  "Whether unit `unit-id`'s change stands in the landing queue (`:queued-landing`) at a step the
   queue moves on by itself: the landing rebases it, and no other rebase of it is owed."
  [state unit-id]
  (let [{:keys [unit step]} (:queued-landing state)]
    (boolean (and unit-id (= unit-id unit) (landing/underway step)))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} rebases-owed
  "The open units that owe a rebase onto their project's newest noted main, as [{:unit :project
   :onto :by}] by unit id: those whose project has a noted main their base differs from — a unit
   with no base included — whose last failed rebase was not tried against it, and whose change the
   landing queue is not moving. :by is who owes it (`rebase/owed-by`): :core, or :agent once the
   core handed it over [rebase-owed-is-state]."
  [state]
  (vec (for [u (sort-by :id (vals (:units state)))
             :let [main (get-in state [:mains (:project u)])
                   by   (rebase/owed-by u main)]
             :when (and by (= :open (:status u)) (not (landing-queued? state (:id u))))]
         {:unit (:id u) :project (:project u) :onto (:commit main) :by by})))

(defn ^{:malli/schema [:=> [:cat :map :int] [:maybe :map]]} rebase-held-back
  "The rebase the core owes and has tried in vain for longest, as {:unit :since :words}
   (`rebase/held-back`), or nil when none has been for long enough to say at `now`."
  [state now]
  (when-not (:closed? state)
    (->> (for [{:keys [unit project]} (rebases-owed state)
               :let [held (rebase/held-back (get-in state [:units unit]) (get-in state [:mains project]) now)]
               :when held]
           (assoc held :unit unit))
         (sort-by :since)
         first)))

(defn- owes-rebase? [state unit-id]
  (some #(= unit-id (:unit %)) (rebases-owed state)))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} first-jobs-owed
  "The first jobs owed: [{:unit :job :spec}] for each open unit opened with a first job — a
   trigger's instructions — whose session is ready, or which owes none (a UnitOfWork whose first
   job runs on the command executor), that no job of it but one started as its rebase — the core's or an
   agent's — has started yet, and that owes no rebase: the first job waits for the rebase, so it never runs on the main
   the unit is being moved off [first-job-waits-for-the-rebase]."
  [state]
  (for [u (sort-by :id (vals (:units state)))
        :when (and (= :open (:status u)) (:first-job u)
                   (or (command-unit? state u) (= :ready (get-in u [:session :status])))
                   (not-any? #(and (= (:id u) (:unit %)) (not (get-in % [:spec :rebase-onto])))
                             (vals (:jobs state)))
                   (not (owes-rebase? state (:id u))))]
    {:unit (:id u) :job (str (:id u) " first") :spec (get-in u [:first-job :spec])}))

(def ^:private executor-payload
  "What a Job's spec hands its executor to run — the prompt, the command line, the MCP servers. The
   executor reads it in the core; no reader outside the core does, and it is most of what a
   stream's state weighs."
  [:instructions :argv :mcp-servers])

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} served
  "Stream state `st` as a reader outside the core is served it: each Job's spec without the
   executor's payload (`executor-payload`), every other field as the core holds it."
  [st]
  (if (seq (:jobs st))
    (update st :jobs update-vals
            (fn [j] (if (map? (:spec j)) (update j :spec #(apply dissoc % executor-payload)) j)))
    st))

(def ^{:malli/schema [:set :keyword]} job-ended-statuses
  "A Job's statuses once it has ended: nothing of it runs and nothing resumes it."
  #{:completed :failed :cancelled})

(def ^:private ended-job? job-ended-statuses)

(def conductor-recent-jobs
  "How many of each unit's ended Jobs — and of the conductor's own — `conductor-view` keeps: the
   newest, by the order they started."
  3)

(defn- conductor-group
  "Whose a Job is, as `conductor-view` keeps them: its unit's id; :clients for a client Job (one
   that names an :owner — a review judge, a service), which holds no unit either; :rebases for the
   core's rebase of a unit, which would push the unit's own out of view; nil for the conductor's
   own."
  [j]
  (cond (:owner j) :clients (core-rebase? j) :rebases :else (:unit j)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} conductor-view
  "Stream state `st` as its conductor reads it (`served`), its Jobs cut to what the conductor acts
   on: every Job that has not ended, every Job its inbox names — or a running conductor Job hears —
   and the newest `conductor-recent-jobs` ended Jobs of each unit, of the client Jobs, of the
   core's rebases and of the conductor. What the cut leaves out it counts under :earlier-jobs, by
   unit id, :clients, :rebases, or nil for the conductor's own; each is read whole by id."
  [st]
  (let [st     (served st)
        jobs   (vals (:jobs st))
        named  (into (into #{} (keep :job) (vals (:inbox st)))
                     (comp (remove #(ended-job? (:status %))) (mapcat :hears) (keep :job))
                     jobs)
        ended  (filter #(and (ended-job? (:status %)) (not (named (:id %)))) jobs)
        older  (mapcat (fn [[_ js]] (drop conductor-recent-jobs (sort-by #(- (:started % 0)) js)))
                       (group-by conductor-group ended))]
    (if (empty? older)
      st
      (-> st
          (update :jobs #(apply dissoc % (map :id older)))
          (assoc :earlier-jobs (update-vals (group-by conductor-group older) count))))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} awaiting-person
  "The asks awaiting the person: exactly the open operator asks. A unit's call is never among
   them except through an open operator ask that binds it, so this is all a surface may show as
   needing the person."
  [state]
  (filter #(= :open (:status %)) (vals (:operator-asks state))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} asks-the-person?
  "Whether an open ask of `state` is the person's to answer now: on a workstream that is open, or
   closed only between the phases of its plan — where the turn that landed the phase may still run
   and ask. On one closed for good nobody is shown it."
  [state]
  (boolean (and (seq (awaiting-person state))
                (not (:discarded? state))
                (or (not (:closed? state)) (= :between-phases (:closed-as state))))))

(declare attempt-awaited?)

(def ^{:malli/schema [:set :keyword]} unbound-ask-kinds
  "The operator-ask kinds nido raises with no call behind them: the conductor's stop, and a landing
   interrupted too often to be tried again unasked. Neither binds a call nor holds a unit still."
  #{:conductor-stopped :landing-interrupted})

(def machine-ask-kinds
  "The operator-ask kinds the machine raises about itself — a failure no decision was waiting on.
   The person answering one is what recovers it, but nothing in it asks them to decide anything:
   a surface shows it as an error, apart from what a person is asked."
  #{:conductor-stopped})

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} machine-ask?
  "Whether operator ask `a` is a machine-side failure (`machine-ask-kinds`), not a question."
  [a]
  (contains? machine-ask-kinds (:kind a)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :keyword]] :boolean]} finished-for?
  "Whether the workstream of `state` has nothing left on it to finish, were it closed for
   `outcome`: no job runs or is about to resume, and no cancelled one's process is still to end
   (`attempt-awaited?`) — the close takes the session down it works in. Between phases the board still shows the person
   what is asked, so a question to them, or a job whose call has yet to reach them, holds it too;
   on any other close nobody is shown it, and the close withdraws it. That its conductor stopped is
   no question (`machine-ask?`)."
  [state outcome]
  (let [jobs (vals (:jobs state))]
    (and (not-any? #(or (#{:running :resolved} (:status %)) (attempt-awaited? %)) jobs)
         (or (not= :between-phases outcome)
             (and (every? machine-ask? (awaiting-person state))
                  (or (boolean (:conductor-stopped? state)) (not-any? #(= :asked (:status %)) jobs)))))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} attempt-recorded?
  "Whether job `t`'s current Attempt has its record committed (`:record-attempt`): once it has, a
   process of it may have started, so it is never started again."
  [t]
  (= (:attempt t) (get-in t [:launch :attempt])))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} attempt-awaited?
  "Whether the core still awaits the end of job `t`'s current Attempt: the job runs or was
   cancelled — a store that cancels a running job leaves its Attempt's process to end — and no
   exit of that Attempt is recorded (`:exited`, which every recorded outcome of an Attempt sets).
   An asked, resolved or finished job recorded its Attempt's exit, and a job its machine has not
   admitted to this Attempt has not begun it. Nor is one awaited of a job cancelled, whatever
   cancelled it, before its Attempt's record was committed: no process of it was started, and none
   will be, since the record a start waits on is refused a cancelled job. These are the Attempts
   the runner starts, a stuck report concerns, and a starting daemon takes back."
  [t]
  (boolean (and (#{:running :cancelled} (:status t)) (not= (:attempt t) (:exited t))
                (or (= :running (:status t)) (nil? (:machine t)) (attempt-recorded? t))
                ;; admitted: the machine began the Attempt the job is on (none before Jobs were
                ;; admitted) — a job cancelled before it was admitted began none
                (or (nil? (:machine t)) (>= (count (get-in t [:machine :attempts])) (:attempt t))))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} stuck?
  "Whether job `t`'s current Attempt is stuck: the runner ended it and reported it alive past its
   kill grace (`:stuck`), and its exit is not recorded (`attempt-awaited?`). Derived from those two
   facts alone, so it reads the same whatever the job's status or the workstream's closure."
  [t]
  (boolean (and (attempt-awaited? t) (= (:attempt t) (get-in t [:stuck :attempt])))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} stuck-attempt
  "The workstream's stuck Attempt (`stuck?`) as {:job :attempt :reason}, with the :unit when it has one,
   or nil. The one reading every surface's stuck mark comes from, through `activity`."
  [state]
  (when-let [t (first (filter stuck? (sort-by :id (vals (:jobs state)))))]
    (cond-> {:job (:id t) :attempt (:attempt t) :reason (get-in t [:stuck :reason])}
      (:unit t) (assoc :unit (:unit t)))))

(defn- starved?
  "Whether job `t` waits Starved at the machine's gate: nothing of it runs until it is admitted."
  [t]
  (= :starved (get-in t [:machine :state])))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} activity
  "What the core is doing on a workstream whose state is `state`, as a surface reads it, or nil
   when it does nothing and is owed nothing: {:kind k}, with the :job and :unit it concerns when
   there is one. Each kind outranks the ones after it:
     :asking    an operator ask awaits the person (`awaiting-person`): the next move is theirs.
                :failed? true when one of them is a machine failure (`machine-ask?`), whose move
                is a recovery, not an answer; :failure-only? as well when every one is, so
                nothing is asked of them
     :stuck     a job's Attempt was ended — it gave its final answer, passed its deadline or was
                cancelled — and its process lives on regardless (`stuck?`): nothing it does is
                read until it exits, so it is neither working nor deciding
     :working   a unit's job runs, or resumes with its call answered; :rebase? true when it is
                the core's own rebase of the unit, which no agent works on
     :waiting-memory a job waits Starved at the machine's gate — never yet admitted, or its admission
                given back (`:unadmit-job`) — so nothing of it runs, and it is neither working
                nor deciding [waiting-spends-no-wall-clock-turn]
     :deciding  the conductor runs or resumes, a unit's job waits on the conductor's answer to
                its call, or the conductor is owed a wake: its inbox holds items
     :starting  an open unit's session is being brought up, or its first job is owed
   Between a job ending and the next starting, the core is owed a move it has not made yet;
   these kinds name that move, so a surface never reads a handover as nothing happening. A
   failed bring-up is not :starting: the conductor hears the failure, which is :deciding while
   it is owed. A closed workstream does nothing, except that a question asked between its phases is
   :asking (`asks-the-person?`), and a stuck Attempt on it is still :stuck:
   closing ends no process, and only its recorded exit clears the reading. An ask outranks a stuck
   Attempt, which it then carries as :stuck {:job :unit}: an Attempt cancelled because an ask about its
   unit opened is stuck still, and reads so beside the ask. :stuck and :failed? are set
   independently — a reader of :asking must accept either, both or neither."
  [state]
  (let [;; the core's rebase is a Job of its unit like any other [stall-needs-you-as-error], named
        ;; only where no Job of an agent's is
        ts    (sort-by (juxt core-rebase? :id) (vals (:jobs state)))
        job  (fn [pred] (first (filter pred ts)))
        of    (fn [k t] (cond-> {:kind k :job (:id t)}
                          (:unit t)        (assoc :unit (:unit t))
                          (core-rebase? t) (assoc :rebase? true)))
        units (filter #(= :open (:status %)) (sort-by :id (vals (:units state))))
        stuck (some-> (stuck-attempt state) (select-keys [:job :unit]) (assoc :kind :stuck))]
    (if (and (or (:closed? state) (:discarded? state)) (not (asks-the-person? state)))
      stuck
      (cond
        (seq (awaiting-person state))
        (let [asks (awaiting-person state)]
          (cond-> {:kind :asking}
            (some machine-ask? asks)   (assoc :failed? true)
            (every? machine-ask? asks) (assoc :failure-only? true)
            stuck                      (assoc :stuck (dissoc stuck :kind))))

        stuck
        stuck

        (job #(and (:unit %) (#{:running :resolved} (:status %)) (not (starved? %))))
        (let [t (job #(and (:unit %) (#{:running :resolved} (:status %)) (not (starved? %))))]
          (of :working t))

        (job #(and (conductor-job? %) (#{:running :resolved} (:status %)) (not (starved? %))))
        (let [t (job #(and (conductor-job? %) (#{:running :resolved} (:status %)) (not (starved? %))))]
          (of :deciding t))

        (job #(and (or (:unit %) (conductor-job? %)) (#{:running :resolved} (:status %)) (starved? %)))
        (of :waiting-memory (job #(and (or (:unit %) (conductor-job? %)) (#{:running :resolved} (:status %))
                                (starved? %))))

        (job #(and (:unit %) (= :asked (:status %))))
        (of :deciding (job #(and (:unit %) (= :asked (:status %)))))

        (seq (:inbox state))
        {:kind :deciding}

        (some #(not (#{:ready :failed} (get-in % [:session :status]))) units)
        {:kind :starting :unit (:id (first (filter #(not (#{:ready :failed} (get-in % [:session :status]))) units)))}

        (seq (first-jobs-owed state))
        {:kind :starting :unit (:unit (first (first-jobs-owed state)))}))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :keyword]]} unit-of-work-status
  "Where UnitOfWork `state` stands: :starting until its job starts, :running while it runs, then :done,
   :failed or :cancelled as its job ended — :failed too when its session never came up, or its job
   was Aborted. Nil on a workstream."
  [state]
  (when-let [{:keys [id]} (:unit-of-work state)]
    (let [u (get-in state [:units id])
          t (first (remove client-job? (vals (:jobs state))))]
      (cond
        (= :open (:status u)) (if t :running :starting)
        ;; an Aborted Job's status reads :cancelled; its budget ran out, and it failed
        t                     (if (= :aborted (get-in t [:machine :state]))
                                :failed
                                (case (:status t) :completed :done :cancelled :cancelled :failed))
        :else                 :failed))))

(defn- binding-ask
  "The open operator ask that binds `job-id`'s pending call, or nil."
  [state job-id]
  (first (filter #(contains? (:binds %) job-id) (awaiting-person state))))

(defn- concerned-units
  "The units operator ask `ask` holds still: the unit it names, or every unit of the workstream
   when it names none, and the units whose calls it binds."
  [state ask]
  (if (unbound-ask-kinds (:kind ask))
    #{}
    (into (if-let [u (:concerns ask)] #{u} (set (keys (:units state))))
          (keep #(get-in state [:jobs % :unit]) (:binds ask)))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  concerns-open-ask?
  "Whether an open operator ask holds unit `unit-id` still: one naming it, one naming no unit —
   which holds the whole workstream — or one binding a call of its jobs. The one reading of it,
   for the core's own refusals and for whoever asks whether a unit waits on the person."
  [state unit-id]
  (some #(contains? (concerned-units state %) unit-id) (awaiting-person state)))

;; ── the core's own rebases ───────────────────────────────────────────────────

(declare never-admitted?)

(defn- unended-jobs
  "The admitted Jobs of unit `unit-id` that have not ended: active, or cancelled with their Attempt's
   process still awaited."
  [state unit-id]
  (filter #(and (= unit-id (:unit %)) (not (client-job? %)) (not (never-admitted? %))
                (or (active-statuses (:status %)) (attempt-awaited? %)))
          (vals (:jobs state))))

(defn- rebase-bar
  "What keeps the core from rebasing unit `u` now, whoever owes the rebase, or nil: :held,
   :no-session, :unknown, :asking, :turn — an admitted Job of it has not ended — or :turn-ending
   when all that has not ended is cancelled Jobs whose processes are being ended."
  [state u]
  ;; The core's rebase of the unit, waiting to be admitted again (its admission withdrawn before
  ;; its Attempt began, `:job-unadmitted`), runs nothing: it bars no rebase, so the state its
  ;; re-admission commits on still names the unit due [core-rebase-admitted-only-when-due].
  (let [unended (remove #(and (core-rebase? %) (#{:pending :starved} (get-in % [:machine :state])))
                        (unended-jobs state (:id u)))]
    (cond
      (:held? u)                                   :held
      (not= :ready (get-in u [:session :status]))  :no-session
      (seq (:unknowns u))                          :unknown
      (concerns-open-ask? state (:id u))           :asking
      (empty? unended)                             nil
      (every? #(and (= :cancelled (:status %)) (not (stuck? %))) unended) :turn-ending
      :else                                        :turn)))

(defn- core-rebases-owed-now
  "The rebases the core owes and waits out no try of, each with its `:bar` (`rebase-bar`)."
  [state now]
  (when-not (or (:closed? state) (:discarded? state))
    (for [{:keys [unit project] :as owed} (rebases-owed state)
          :let [u (get-in state [:units unit])]
          :when (rebase/due? u (get-in state [:mains project]) now)]
      (assoc owed :bar (rebase-bar state u)))))

(defn ^{:malli/schema [:=> [:cat :map :int] [:sequential :map]]} core-rebases-due
  "The rebases the core may start at `now`, as `rebases-owed` gives them: those it owes itself, no
   wait after an earlier try running (`rebase/due?`), whose unit nothing holds still — not held, its
   session ready, no open ask concerning it, nothing unknown of its last Job, and no admitted Job
   of it unended. A Job that still waits for its first admission bars none: it waits for the
   rebase [waiting-turn-bars-no-core-rebase]."
  [state now]
  (vec (for [{:keys [bar] :as due} (core-rebases-owed-now state now) :when (nil? bar)]
         (dissoc due :bar))))

(defn- first-job?
  "Whether `job-id` is unit `unit-id`'s automatic first Job (`first-jobs-owed`)."
  [state unit-id job-id]
  (boolean (and (get-in state [:units unit-id :first-job]) (= job-id (str unit-id " first")))))

(defn- waiting-first-job
  "The id of unit `unit-id`'s automatic first Job while it waits for its first admission, or nil. It
   waits for the rebase the unit owes, so it does not keep the rebase from starting."
  [state unit-id]
  (let [t (get-in state [:jobs (str unit-id " first")])]
    (when (and t (first-job? state unit-id (:id t)) (active-statuses (:status t)) (never-admitted? t))
      (:id t))))

(def ^:private landing-executor-types
  "The JobTypes of a landing step's Job, by the step it is."
  {:prepare :landing-prepare :land :landing})

(defn- landing-job?
  "Whether Job `t` is a step of a queued landing: a unit's, of a landing JobType."
  [t]
  (boolean (and (:unit t) (some #{(some-> (get-in t [:spec :job-type]) keyword)} (vals landing-executor-types)))))

(defn- admission-bar
  "Why unit Job `t` may not be admitted at `now`, or nil: the unit has another active Job, admitted
   or waiting, save its first Job, which waits for the rebase its agent makes; the core is
   rebasing its unit, or will before anything else starts in it
   [units-turn-waits-for-the-core-rebase]; it was never admitted, and the landing queue is moving
   its unit's change while the unit is not on the newest noted main
   [queued-units-turn-waits-while-behind], which a step of that landing never waits for; or it is
   the unit's first Job, never admitted, and the unit owes a rebase, whoever makes it
   [first-turn-is-not-admitted-while-a-rebase-is-owed]. One already admitted goes on when its call
   is resolved: it bars the rebase until it ends, so neither may wait for the other
   [resumed-first-turn-waits-for-no-rebase]."
  [state {:keys [id unit] :as t} now]
  (when (and unit (not (:unit-of-work state)) (not (client-job? t)) (not (core-rebase? t)))
    (let [others (remove #(= id (:id %)) (unended-jobs state unit))]
      (cond
        (or (some core-rebase? others)
            (some #(and (= unit (:unit %)) (contains? #{nil :turn-ending} (:bar %))) (core-rebases-owed-now state now)))
        :unit-is-rebasing
        (landing/waits-for-the-landing? state t) :queued-unit-is-behind-main
        (and (first-job? state unit id) (never-admitted? t) (owes-rebase? state unit)) :unit-owes-a-rebase
        ;; the Jobs that may stay beside it: a Job admitted beside any other is a second
        ;; (`active-together?`). A landing step goes before every turn that never began, which
        ;; waits for it to end.
        (seq (remove (if (landing-job? t)
                       #(or (= id (:id %)) (never-admitted? %))
                       (comp (set [id (waiting-first-job state unit)]) :id))
                     (session-jobs state unit)))
        :unit-has-active-job))))

;; ── the fold ─────────────────────────────────────────────────────────────────

(defn- resolve-call
  "The job `job-id` with its pending call resolved by `resolution`, waiting to be resumed. Only an
   asked job changes, so a job already cancelled by a takeover stays cancelled."
  [state job-id resolution]
  (if (= :asked (get-in state [:jobs job-id :status]))
    (update-in state [:jobs job-id] #(-> % (assoc :status :resolved :resolution resolution
                                                    :resolved-call (get-in % [:call :id]))
                                           (dissoc :call)))
    state))

(def ^:dynamic *item-name*
  "How an item put in the inbox is named: unbound, by the count of items the stream has had
   (\"#<n> <kind>\"); bound — as the fold over the log's facts binds it — by a function of the item
   naming it by the fact it was heard from."
  nil)

(defn- landing-call-asks
  "The open operator asks binding a call of `unit`'s unfinished landing Job: taking its change out of
   the queue cancels that Job, and closes them with it."
  [state unit]
  (let [ids (set (map :id (filter landing-job? (active-jobs state unit))))]
    (filter #(seq (set/intersection ids (:binds %))) (awaiting-person state))))

(defn- needs-somebody
  "What `item`, about a unit whose change is queued, says needs a person or an agent before the
   change can land, or nil when nothing does: an ask, something unknown, a session that did not come
   up, a job of it that did not complete."
  [{:keys [kind outcome actions-unknown?]}]
  (case kind
    :job-asked      "its agent asked a question"
    :unknown        "what an action on it did is unknown"
    :session-failed "its session did not come up"
    :job-ended      (cond actions-unknown?              "what its last job did is unknown"
                          (#{:failed :aborted} outcome) "its last job did not complete")
    nil))

(defn- put-in-inbox
  "`item` put in the conductor's inbox, under an id no other item of the workstream has had."
  [state item]
  (let [n (inc (:inbox-seq state 0))
        id (if *item-name* (*item-name* item) (str "#" n " " (name (:kind item))))]
    (-> state
        (assoc :inbox-seq n)
        (assoc-in [:inbox id] (assoc item :id id)))))

(declare hand-over-released)

(defn- hear-later
  "`item` put in the conductor's inbox — but nothing about a unit whose change the landing queue is
   moving on by itself, save its merge: there is nothing for the conductor to do with it. What does
   need somebody takes the change out of the queue's hands first, and then is heard."
  [state item]
  (let [why (needs-somebody item)
        q   (:queued-landing state)
        out (when (and why (landing-queued? state (:unit item)))
              (landing/transition q {:event :stopped :words (str "The landing stopped: " why ".")}))]
    (cond
      ;; a landing step's end is read by its outcome, never as a job the conductor started
      (and (= :job-ended (:kind item)) (landing-job? (get-in state [:jobs (:job item)]))) state
      (or (= :unit-merged (:kind item)) (not (landing-queued? state (:unit item)))) (put-in-inbox state item)
      (and out (not (:refused out)))
      (put-in-inbox (hand-over-released (assoc state :queued-landing out) (:unit item)) item)
      :else state)))

(defn- hear-once
  "`item` put in the conductor's inbox unless the inbox holds it already, unheard: the same failure
   again, before the conductor heard the first, is one thing for it to hear. The log writes no
   such outcome (`nido.core.facts`), so a fold of the log and this fold agree."
  [state item]
  (if (some #(= item (dissoc % :id)) (vals (:inbox state)))
    state
    (hear-later state item)))

(defn- job-ended-item [{:keys [id unit attempt]} outcome actions-unknown?]
  (cond-> {:kind :job-ended :unit unit :job id :attempt attempt :outcome outcome}
    actions-unknown? (assoc :actions-unknown? true)))

(defn- under-merge
  "`state` with unit job `job-id`, which is ending as `outcome`, marked :ended-under-merge? when it
   ends other than completed while the workstream holds the :merge grant and its unit has not
   merged: a failed landing. Marked by the fold that ends it, because the grant records no time and
   leaves :grants once spent or the unit merges, so no later state can tell. The mark carries the
   occurrence of the grant held then (:merge-occurrence), so a reader can tell a failure of the
   grant held now from one of a grant since spent and given again."
  [state job-id outcome]
  (let [{:keys [unit]} (get-in state [:jobs job-id])]
    (cond-> state
      (and unit
           (not (core-rebase? (get-in state [:jobs job-id])))
           (not= :completed outcome)
           ;; a landing step's own end is the queue's to read, by its typed outcome
           (not (landing-job? (get-in state [:jobs job-id])))
           (contains? (:grants state) :merge)
           (not= :merged (get-in state [:units unit :status])))
      (update-in [:jobs job-id] assoc
                 :ended-under-merge? true
                 :merge-occurrence (get-in state [:grants :merge :occurrence])))))

(defn- recorded-landing
  "What ledger entry `row` with `content` records when it is a :landing entry whose content reads as
   a map, else nil."
  [row content]
  (when (and (= :landing (:kind row)) (string? content))
    (let [c (try (edn/read-string content) (catch Exception _ nil))]
      (when (map? c) c))))

(defn- failed-landing-step
  "The step ledger entry `row` with `content` records when it is a landing step that failed — a
   :landing entry whose content reads `:step :refused`, or `:step :ejected` (its PR pulled from the
   merge queue without merging) — else nil. Content that does not read is no failure."
  [row content]
  (#{:refused :ejected} (:step (recorded-landing row content))))

(defn- added-before-a-removal?
  "Whether the PR added to the merge queue at `at`, GitHub's time, was removed from it after that, by
   an ejection a unit of `state` holds. The steps are recorded in the order they reach the ledger,
   which can put an add after the removal that ended it; so GitHub's times decide, and the ledger's
   order only between steps of one second. A time nobody recorded counts as such a removal."
  [state at]
  (some (fn [{:keys [step] removed :at}]
          (and (= :ejected step) (or (nil? at) (nil? removed) (neg? (compare at removed)))))
        (mapcat :landing-refusals (vals (:units state)))))

(defn- landing-on-its-way
  "`state` with no failure of the held :merge grant's landing standing, when ledger entry `row`
   records the change handed to GitHub (`:step :submitted`) or its PR added to the merge queue
   (`:step :queued`): what failed under the grant before it was cleared by landing again. The queue
   step counts too, since a removal is read off GitHub some time after it happened — so it can be
   recorded after the landing that answered it was submitted — and a PR moved within the queue is
   removed and added without being submitted. But a step telling of an add that a removal ended
   before it was recorded (`added-before-a-removal?`) clears nothing: the PR is out of the queue.
   The refused steps a unit keeps and the turns marked
   :ended-under-merge? stay, since each still happened; only what names the grant they failed is
   taken off, so a refusal or an ended turn after this one fails the landing as any does."
  [state row content]
  (let [held (get-in state [:grants :merge :occurrence])
        step (:step (recorded-landing row content))]
    (if (and held (or (= :submitted step)
                      (and (= :queued step) (not (added-before-a-removal? state (:event-at row))))))
      (-> state
          (update :units update-vals #(cond-> % (= held (:landing-refused-under %)) (dissoc :landing-refused-under)))
          (update :jobs update-vals #(cond-> % (= held (:merge-occurrence %)) (dissoc :merge-occurrence))))
      state)))

(defn- landing-added
  "`state` with GitHub's time of the add ledger entry `row` records (`:step :queued`) kept on every
   open unit as its PR's :landing-added, unless a later one is held: what a removal recorded after
   the add, but older than it, is told from one that ended it by (`landing-refused-under`)."
  [state row content]
  (let [{at :event-at pr :pr} row]
    (if (and at pr (= :queued (:step (recorded-landing row content))))
      (update state :units update-vals
              #(cond-> %
                 (and (= :open (:status %))
                      (not (some-> (get-in % [:landing-added pr]) (compare at) pos?)))
                 (assoc-in [:landing-added pr] at)))
      state)))

(defn- landing-refused-under
  "`state` with every open unit marked :landing-refused-under the occurrence of the :merge grant
   held, and the step added to its :landing-refusals, when ledger entry `row` records a landing step
   refused or ejected while the grant is held: the other half of a failed landing, marked by the
   fold that appends it for the reason `under-merge` gives. An ejection whose PR GitHub added to
   the queue again after it, by a time the unit holds (:landing-added), is kept among the
   refusals and marks nothing: the PR is in the queue, however late its removal is recorded."
  [state row content]
  (let [held (get-in state [:grants :merge :occurrence])
        step (failed-landing-step row content)
        at   (:event-at row)
        added-since? (fn [u] (and (= :ejected step) at
                                  (some-> (get-in u [:landing-added (:pr row)]) (compare at) pos?)))]
    (if (and held step)
      (reduce (fn [s [id u]]
                (cond-> s
                  (= :open (:status u))
                  (update-in [:units id :landing-refusals] (fnil conj [])
                             (cond-> {:seq (:seq row) :step step} at (assoc :at at)))
                  (and (= :open (:status u)) (not (added-since? u)))
                  (assoc-in [:units id :landing-refused-under] held)))
              state (:units state))
      state)))

(defn- close-ask
  "Close operator ask `ask-id` as `status`, and resolve every call it binds with `resolution`."
  [state ask-id status resolution]
  (let [ask (get-in state [:operator-asks ask-id])]
    (reduce #(resolve-call %1 %2 resolution)
            (assoc-in state [:operator-asks ask-id :status] status)
            (:binds ask))))

;; ── settled Jobs ──────────────────────────────────────────────────────────────

(def ^{:malli/schema :int} settled-client-jobs-held
  "How many settled client Jobs a stream holds, the newest to settle: an older one leaves the
   stream's state, its record kept as its AccountingRow. Only a client Job's opener reads it once
   it has settled — its outcome, which it reads within seconds and otherwise from that row — and
   its conductor's view keeps the newest three; a hundred covers both at the busiest stream's rate
   (operator:clutch, a test suite or check every half minute) while bounding what the writer
   holds, which kept every client Job ever opened."
  100)

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]} job-settled?
  "Whether Job `t` is settled: it has ended and no Attempt of it is awaited, so no fact names it
   again. A settled Job holds only what a reader of a settled Job reads: no executor payload, and
   a client Job only among its stream's newest `settled-client-jobs-held`."
  [t]
  (boolean (and (job-ended-statuses (:status t)) (not (attempt-awaited? t)))))

(defn- retirable?
  "Whether settled Job `t` leaves its stream once newer ones settle: a client Job, whose record is
   its AccountingRow — but not a Session's service Job, whose Enclosure the reaper reads off it
   until its Session is down [owner-ends-state-ends]. So does the core's rebase, whose outcome its
   unit holds and which an occupied session has tried again for as long as it is occupied."
  [t]
  (or (core-rebase? t)
      (and (client-job? t) (not= :session (get-in t [:owner :kind])))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} settle-events
  "The event settling every Job that a transaction folding `before` to `after` settled
   (`job-settled?`), in id order — none when it settled none. Derived at the transaction's end, as
   its AccountingRows are, and written as no fact: what it does follows from the facts alone."
  [before after]
  (let [bj  (:jobs before)
        ids (sort (for [[id t] (:jobs after)
                        :let [b (get bj id)]
                        :when (and (not (identical? t b)) (job-settled? t) (not (job-settled? b)))]
                    id))]
    (if (seq ids) [{:event :jobs-settled :jobs (vec ids)}] [])))

(def ^:private job-step-events
  "The events that move a Job already opened, each naming it by :job: folded where the state holds
   no such Job — one retired since — they change nothing, and never make one."
  #{:job-admitted :job-starved :job-unadmitted :job-expired :job-asked :job-resumed :job-ended :job-exhausted
    :attempt-recorded :attempt-stuck :attempt-exited :attempt-metered})

(defmulti ^{:malli/schema [:=> [:cat :map :map] :map]} evolve
  "Fold one event into a state. Total over the event kinds `decide` yields; an event decide
   would have refused is never in a ledger, so evolve does not re-check it. One that moves a Job
   the state does not hold — a settled client Job retired since — folds to the state unchanged."
  (fn [state event]
    (if (and (job-step-events (:event event)) (not (contains? (:jobs state) (:job event))))
      ::job-not-held
      (:event event))))

(defmethod evolve ::job-not-held [state _] state)

(defmethod evolve :jobs-settled [state {:keys [jobs]}]
  ;; Each sheds its executor payload; each client Job joins its stream's settled ones, the oldest
  ;; past `settled-client-jobs-held` leaving the state.
  (let [state (reduce (fn [s id]
                        (if (map? (get-in s [:jobs id :spec]))
                          (update-in s [:jobs id :spec] #(apply dissoc % executor-payload))
                          s))
                      state jobs)
        held  (into (vec (:settled-clients state))
                    (filter #(some-> (get-in state [:jobs %]) retirable?))
                    jobs)
        over  (- (count held) settled-client-jobs-held)]
    (cond
      (pos? over) (-> state
                      (update :jobs #(apply dissoc % (subvec held 0 over)))
                      ;; copied: a subvec keeps every id of the vector it was cut from
                      (assoc :settled-clients (into [] (subvec held over))))
      (seq held)  (assoc state :settled-clients held)
      :else       state)))

(defmethod evolve :unit-opened [state {:keys [unit project goal session-cwd trigger first-job limits]}]
  ;; :session-cwd is no longer admitted; a unit folded from an event that adopted one keeps it.
  (let [noted (get-in state [:mains project :commit])]
    (assoc-in state [:units unit] (cond-> {:id unit :project project :goal goal :status :open
                                           ;; its ordinal among the stream's units, by opening
                                           :opened (long (count (:units state)))
                                           :held? false :unknowns #{} :landing? false
                                           :session (if session-cwd
                                                      {:status :ready :cwd session-cwd}
                                                      {:status :none})}
                                    trigger     (assoc :trigger trigger)
                                    first-job  (assoc :first-job first-job)
                                    limits     (assoc :limits limits)
                                    ;; opened while its project had a noted main: that main is its
                                    ;; base until it is brought onto another
                                    noted       (assoc :base noted)))))

(defmethod evolve :journal-opened [state {:keys [journal]}]
  (assoc state :journal journal))

(defn ^{:malli/schema [:=> [:cat :map] :int]} record-count
  "How many records stream `state` holds. A state stored before streams counted their records,
   and not yet rebuilt, counts the records it carried."
  [state]
  (or (:record-count state) (count (:records state))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} without-records
  "Stream `state` with the records a state stored before streams counted their records carried
   replaced by what a stream's state keeps now: their count and each kind's newest seq — the
   records numbered from 1 in the order carried, as their events are. `state` as it is when it
   carries none."
  [state]
  (if-let [rs (:records state)]
    (-> (dissoc state :records)
        (assoc :record-count (long (count rs)))
        (assoc :record-newest (into {} (map-indexed (fn [i r] [(:kind r) (inc i)])) rs)))
    state))

(defmethod evolve :record-appended [state {:keys [record seq]}]
  ;; An event committed before records were kept by seq carries none: it is the next.
  (let [n (or seq (inc (record-count state)))]
    (-> state
        (assoc :record-count n)
        (assoc-in [:record-newest (:kind record)] n))))

(defmethod evolve :loop-opened [state {:keys [loop]}]
  (assoc state :loop loop))

(defmethod evolve :session-opened [state {:keys [session]}]
  (assoc state :session-stream session))

(defmethod evolve :operator-opened [state {:keys [operator]}]
  (assoc state :operator-stream operator))

(defmethod evolve :operator-day-accounted [state {:keys [day]}]
  (update state :operator-days (fnil conj #{}) day))

(defmethod evolve :session-down [state {:keys [at]}]
  ;; The Session's latest down, which ends its chat with it. It ends nothing here: the reaper ends
  ;; every service Job opened before it, and its Enclosure [service-launch-unawaited], and each
  ;; chat's; the Session's Owner stays held, so its next bring-up opens Jobs under it again.
  ;; Whoever is still held up goes down with it: a release from before `:session-went-down`
  ;; commits this alone.
  (cond-> (-> state (assoc :down-at at) (dissoc :members-left))
    (:presence state)
    (update :presence (fn [ps] (into {} (map (fn [[n p]]
                                               [n (if (:up? p)
                                                    {:up? false :why :stopped :at at
                                                     :since (get-in state [:members n :registered-at])}
                                                    p)]))
                                     ps)))))

(defmethod evolve :chat-enclosure-opened [state {:keys [enclosure at moved]}]
  ;; Every chat Enclosure the Session opened, kept so the reaper ends each one opened before a
  ;; down it finds committed [reap-converges]. A log from before nido's runtime also holds chats
  ;; that moved between Sessions: one that came (`moved`'s :from) is this Session's until its next
  ;; down, and a record that one left (its :to) opened no Enclosure.
  (cond-> state
    (not (:to moved)) (update :chat-enclosures (fnil conj []) {:enclosure enclosure :at at})))

(defn- instant [s] (try (some-> s str java.time.Instant/parse) (catch Exception _ nil)))

(defn- registered-after?
  "Whether registration time `a` is later than `b`. One that cannot be read is later than none."
  [a b]
  (let [a (instant a) b (instant b)]
    (boolean (and a (or (nil? b) (.isAfter ^java.time.Instant a b))))))

(defn- latest-registration
  "The latest registration of session `name` the Session whose stream state is `state` holds or held:
   its member's, the one last brought up or taken down, and one that left; nil where none is known."
  [state name]
  (reduce #(if (registered-after? %2 %1) %2 %1) nil
          [(get-in state [:members name :registered-at]) (get-in state [:presence name :since]) (get-in state [:registered name])]))

(defmethod evolve :session-member-joined [state {:keys [name member at]}]
  (assoc-in state [:members name] (assoc member :at at)))

(defmethod evolve :session-member-left [state {:keys [name]}]
  ;; Where it worked is kept until the Session's next down, which meters its chat there too: a
  ;; session that leaves others up commits no down of its own [session-row].
  (let [worktree (get-in state [:members name :worktree])]
    (cond-> (update state :members dissoc name)
      ;; and that it was up, or taken down: one that joins under its name again starts afresh, but
      ;; for its latest registration, which none older than it takes back
      (:presence state) (update :presence dissoc name)
      (latest-registration state name) (assoc-in [:registered name] (latest-registration state name))
      worktree (update :members-left (fnil conj #{}) [name worktree]))))

(defmethod evolve :session-came-up [state {:keys [name why since at]}]
  (assoc-in state [:presence name] {:up? true :why why :since since :at at}))

(defmethod evolve :session-went-down [state {:keys [name why since at]}]
  (assoc-in state [:presence name] {:up? false :why why :since since :at at}))

(defn ^{:malli/schema [:=> [:cat :map] [:set :string]]} session-members-up
  "The names of the members of the Session whose stream state is `state` that are up, as the core
   last committed it. What shows a session reads this; what acts on one asks the runtime
   [shown-from-the-log-acted-on-by-the-runtime]."
  [state]
  (into #{} (keep (fn [[n p]] (when (:up? p) n))) (:presence state)))

(defmethod evolve :chat-conversation-recorded [state {:keys [conversation at]}]
  ;; conversation id -> when it was last recorded: a chat records its conversation at each start
  ;; of its agent, so a conversation resumed after a down is recorded after it again.
  (assoc-in state [:chat-conversations conversation] at))

(defmethod evolve :loop-ended [state {:keys [status at rounds]}]
  (assoc state :loop-end (cond-> {:status status} at (assoc :at at) rounds (assoc :rounds rounds))))

(defmethod evolve :review-claim-taken [state {:keys [claim]}]
  (assoc state :review-claim claim))

;; The lease is control's: a renewal changes nothing the log holds.
(defmethod evolve :review-claim-renewed [state _]
  state)

(defmethod evolve :review-claim-lapsed [state _]
  (dissoc state :review-claim))

(defmethod evolve :review-claim-released [state _]
  (dissoc state :review-claim))

(defmethod evolve :unit-of-work-started [state {uow :unit-of-work spec :spec}]
  (-> state
      (assoc :unit-of-work uow)
      (evolve (cond-> {:event :unit-opened :unit (:id uow) :project (:project uow) :goal (:goal uow)
                       :trigger (:trigger uow) :first-job {:spec spec}}
                (:limits uow) (assoc :limits (:limits uow))))
      (cond-> (:profile uow) (assoc-in [:units (:id uow) :profile] (:profile uow)))))

(defmethod evolve :unit-finished [state {:keys [unit]}]
  ;; Its job's outcome is heard by no conductor: a finished UnitOfWork owes nobody a decision, and an
  ;; item left in the inbox would wake one the moment the workstream reopened.
  (-> state
      (assoc-in [:units unit :status] :finished)
      (update :inbox #(into {} (remove (fn [[_ item]] (= unit (:unit item)))) %))))

(defmethod evolve :provision-recorded [state {:keys [unit want outcome cwd writable session detail why-kept unit-ready?]}]
  (let [status (case outcome :failed :failed :refused :refused (reached want))]
    (cond-> (update-in state [:units unit :session]
                       #(cond-> (-> % (dissoc :detail :gave-up) (assoc :status status))
                          ;; Only an :up that came up sets it; a ledger whose other outcomes
                          ;; carried one folds without it.
                          (and cwd (= :done outcome) (= :up want)) (assoc :cwd cwd)
                          ;; The dirs a held job may still edit, as the :up gave them: opaque
                          ;; paths, replaced whole by every :up so a session brought up again
                          ;; holds what that :up said and nothing an earlier one did.
                          (and (= :done outcome) (= :up want)) (as-> s (if (seq writable)
                                                                         (assoc s :writable (vec writable))
                                                                         (dissoc s :writable)))
                          ;; The Session the :up brought it up on, whose Enclosures its removal
                          ;; waits on [owner-ends-state-ends]; replaced by every :up likewise.
                          (and (= :done outcome) (= :up want)) (as-> s (if session
                                                                         (assoc s :runtime session)
                                                                         (dissoc s :runtime)))
                          detail (assoc :detail detail)
                          why-kept (assoc :why-kept why-kept)))
      ;; A UnitOfWork has no conductor to hear a failure; one whose session never came up is over.
      (and (:unit-of-work state) (= :failed outcome) (= :up want)) (assoc-in [:units unit :status] :finished)
      (and (not (:unit-of-work state)) (= :failed outcome)) (hear-once {:kind :session-failed :unit unit :want want :detail detail})
      (and (not (:unit-of-work state)) unit-ready?)         (hear-later {:kind :unit-ready :unit unit}))))

(defmethod evolve :session-named [state {:keys [unit name]}]
  (assoc-in state [:units unit :session :name] name))

(defmethod evolve :session-runtime-recorded [state {:keys [unit session]}]
  ;; The Session a unit's session runs on, as the session verb named it when it brought it down:
  ;; what its removal waits on when no :up recorded it [owner-ends-state-ends].
  (assoc-in state [:units unit :session :runtime] session))

(defmethod evolve :session-lost [state {:keys [unit]}]
  ;; Its worktree is kept: bringing the session up again is bringing up the same one.
  (update-in state [:units unit :session] #(-> % (assoc :status :none) (dissoc :detail))))

(defmethod evolve :provision-gave-up [state {:keys [unit]}]
  ;; control gave up on what the unit's session should be now: owed nothing more until that changes
  (assoc-in state [:units unit :session :gave-up] (session-want state (get-in state [:units unit]))))

(defmethod evolve :provision-retried [state {:keys [unit keeps-failed?]}]
  ;; A retried bring-up is owed again from nothing. A retried stop or destroy lifts control's
  ;; give-up and keeps the session :failed — it was brought up, and is still to be taken down.
  ;; Decided when it was committed, so a retry recorded before the rule folds as it did.
  (if-not keeps-failed?
    (update-in state [:units unit :session] #(-> % (assoc :status :none) (dissoc :detail :gave-up)))
    (update-in state [:units unit :session] dissoc :gave-up)))

(declare move)

(defn- without-obsolete-rebases
  "`state` with every rebase Job of the core's that waits to be admitted, its admission returned
   before an Attempt of it was recorded, and that the core no longer owes, cancelled: a newer main
   was noted, its unit is on that main already, a failure onto it was recorded, its change entered
   the landing queue, or the unit ended. Such
   a Job may never be admitted again, so left waiting it would bar every Job of its unit
   [obsolete-waiting-rebase-bars-nothing], and the end of its session."
  [state]
  (reduce (fn [s id]
            (update-in s [:jobs id] #(-> % (assoc :status :cancelled :ended-by :rebase-not-owed :exited (:attempt %))
                                         (move {:event :cancelled}))))
          state
          (for [t (vals (:jobs state))
                :let [u    (get-in state [:units (:unit t)])
                      main (get-in state [:mains (:project u)])]
                :when (and (core-rebase? t) (= :running (:status t))
                           (#{:pending :starved} (get-in t [:machine :state]))
                           (not (and (= :open (:status u))
                                     (not (landing-queued? state (:id u)))
                                     (= (:commit main) (get-in t [:spec :rebase-onto]))
                                     (= :core (rebase/owed-by u main)))))]
            (:id t))))

(defmethod evolve :unit-goal-retracted [state {:keys [unit]}]
  (without-obsolete-rebases (assoc-in state [:units unit :status] :retracted)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} exhausted?
  "Whether a job's ending `detail` says the host refused its Attempt resources — a process or thread
   it could not start. Such an Attempt says nothing about the job's work, so it is retried later rather
   than counted as the conductor failing."
  [detail]
  (= :resource-exhausted (:reason detail)))

(defn ^{:malli/schema [:=> [:cat :int] :int]} exhaustion-backoff-ms
  "How long the conductor waits before its next wake after its `n`th consecutive exhausted job,
   under the policy's [:conductor :exhaustion-backoff]."
  [n]
  (policy/backoff-ms (policy/of [:conductor :exhaustion-backoff]) n))

(defn- conductor-settled [state]
  (assoc state :conductor-failures 0 :conductor-exhaustions 0 :conductor-retry-at nil))

(defn- conductor-exhausted [state detail]
  (let [n (inc (:conductor-exhaustions state 0))]
    (assoc state :conductor-exhaustions n
           :conductor-retry-at (some-> (:at detail) (+ (exhaustion-backoff-ms n))))))

;; ── a job's machine ──────────────────────────────────────────────────────────

(defn- machine-time
  "The latest time `m` records: what an event committed without one — one cancelling a job as a
   side effect of another command — is taken to be at, so the machine never moves backwards."
  [m]
  (reduce max (or (:opened-at m) 0)
          (concat (keep :from (:admissions m)) (keep :to (:admissions m)) (keep :started-at (:attempts m)))))

(defn- move
  "Job `t`'s machine moved by `e` (a core-job event, :at defaulted to `machine-time`); unchanged
   when it has none, or when core-job refuses the move — decide admits only legal ones."
  [t e]
  (if-let [m (:machine t)]
    (let [r (job/transition m (update e :at #(or % (machine-time m))))]
      (if (:refused r) t (assoc t :machine r)))
    t))

(defn- move-in [state job e] (update-in state [:jobs job] move e))

(declare ended-event*)

(defn- ended-event
  "The core-job event a job's recorded `outcome` is: its Attempt ending exited 0 with a completed
   report, exited non-zero, or the job cancelled."
  [t outcome at & [{:keys [launched output exit detail]}]]
  (cond-> (ended-event* t outcome at launched output)
    exit (assoc :exit exit)
    ;; the detail its outcome carried stays on the Attempt it ended
    ;; [an-exhausted-unit-turn-goes-to-its-conductor]
    (map? detail) (assoc :detail detail)))

(defn- ended-event*
  [t outcome at launched output]
  (case (if (and launched (not= :asked outcome)) :launched outcome)
    ;; A client Job's opener records the launcher's own Outcome and, once it succeeded, its typed
    ;; output: the machine moves by those rather than by the outcome's word alone.
    :launched  {:event :attempt-ended :at at :n (:attempt t) :outcome launched
                :report (if (= :completed outcome)
                          {:status :completed :output output}
                          (cond-> {:status :failed} (some? output) (assoc :output output)))}
    :completed {:event :attempt-ended :at at :n (:attempt t) :outcome {:ended :exited :exit 0}
                :report {:status :completed :output output}}
    :asked     {:event :attempt-ended :at at :n (:attempt t) :outcome {:ended :exited :exit 0}
                :report {:status :asked}}
    :cancelled {:event :cancelled :at at}
    {:event :attempt-ended :at at :n (:attempt t) :outcome {:ended :exited :exit 1}
     :report (cond-> {:status :failed} (some? output) (assoc :output output))}))

(defn- unit-limits
  "What bounds the jobs of `unit`: {:resource :capacity :exclusive :budget-ms}, each optional — a
   trigger's :max-in-flight as the capacity of its in-flight resource, the catalogue's exclusives every job of it requests (`job/exclusive`), a trigger's :limits
   :budget as each job's :budget."
  [state unit]
  (when unit (get-in state [:units unit :limits])))

(def ^{:malli/schema :map} memory-request
  "The machine-scope Request every agent Job makes: one start of the :agent-run kind on the
   machine's memory gate, held while its Attempt runs. Its :amount is the figure the dispatcher
   leases by — 0 here, the gate's own figure for the kind, until a JobType's measured rows give
   one (`nido.core.job/measured-request`)."
  {:resource "memory" :amount 0 :kind :agent-run})

(declare job-type)

(defn- cpu-request-of
  "The machine-scope CPU Request a Job of `type` makes: the centicores its opener declared, marked
   :declared? and taken as it is, else its JobType's static figure (`nido.core.job/cpu-request`),
   which the dispatcher's machine port raises to what its rows measured. Taken with its memory in
   one start on the machine's gate."
  [type declared]
  (if (pos-int? declared)
    {:resource "cpu" :amount declared :declared? true}
    (job/cpu-request type [])))

(def ^:private type-exclusives
  "The catalogue's exclusives a Job of a JobType requests whoever opens it: a landing the
   merge lane, one landing at a time [every-landing-requests-the-merge-lane], and the core
   upgrade the same lane, so it never runs beside a landing [upgrade-holds-the-lane]. The run
   that only settles an unanswered push by hand takes it too, so no such push is on its way while
   main is read for it; its JobType is its own, so its AccountingRow never reads as an upgrade's."
  {:landing ["merge-lane"] :core-upgrade ["merge-lane"] :landing-settle ["merge-lane"]})

(def ^:private type-budgets
  "How long a landing step's Job may run once admitted, by JobType [landing-job-is-bounded]."
  {:landing         (policy/of [:landing :budget-ms])
   :landing-prepare (policy/of [:landing :prepare-budget-ms])})

(defn- job-opening
  "What job `e` of `state` opens with: the machine's memory and its JobType's CPU, one unit of its
   unit's limits' resource and the one unit of each exclusive those limits or its JobType name as
   its Requests, and the limits' :budget-ms as its :budget Timeout. The core's rebase requests nothing, so
   the commit that opens it admits it, and runs no longer than the policy's budget."
  [state {:keys [unit] :as e}]
  (if (core-rebase-spec? (:spec e))
    {:requests [] :timeouts {:budget (policy/of [:rebase :budget-ms])}}
   (let [{:keys [resource exclusive budget-ms]} (unit-limits state unit)
        type       (job-type e)
        landing?   (landing-job? e)
        ;; a landing step takes what its JobType does, whatever its unit's own jobs are limited to
        exclusives (distinct (concat (when-not landing? exclusive) (type-exclusives (keyword type))))
        resource   (when-not landing? resource)
        budget-ms  (if landing? (type-budgets (keyword type)) budget-ms)]
    {:requests (cond-> [memory-request (cpu-request-of type nil)]
                 resource (conj {:resource resource :amount 1})
                 true     (into (map (fn [r] {:resource r :amount 1})) exclusives))
     :timeouts (if budget-ms {:budget budget-ms} {})})))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  never-admitted?
  "Whether job `t` was opened to wait and has never been admitted: no Attempt of it ran, and none
   of its work exists. A job with no :machine reads as admitted."
  [t]
  (boolean (and (:machine t) (empty? (get-in t [:machine :admissions])))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :int]]}
  arrival
  "When job `t` took its place in line (epoch ms): its opening — or, where the job of its unit
   before it was cancelled by an operator ask before it was ever admitted, that job's. Nil for a
   job no clock stamped."
  [t]
  (or (:place t) (get-in t [:machine :opened-at])))

(defn- inherited-place
  "The place in line the next job of `unit` takes over, or nil: the `arrival` of the unit's latest
   job, when an operator ask cancelled it before it was ever admitted. The person's answer may
   change what runs next, so the job is not kept; the wait it had done is."
  [state unit]
  (when unit
    (let [t (last (sort-by :started (filter #(and (= unit (:unit %)) (not (core-rebase? %))) (vals (:jobs state)))))]
      (when (and (= :concerned-ask (:ended-by t)) (never-admitted? t))
        (arrival t)))))

;; A Job's ordinal among its stream's, by start. Counted by :job-seq — absent until a Job opens
;; under it, when the Jobs held are all there ever were — and never by the Jobs held, which
;; settled client Jobs leave.
(defn- job-ordinal [state] (long (:job-seq state (count (:jobs state)))))

(defn- started-next [state] (assoc state :job-seq (inc (job-ordinal state))))

(defmethod evolve :job-started [state {:keys [job unit spec hears at requests timeouts position]}]
  (let [heard (select-keys (:inbox state) hears)
        place (when-not (core-rebase-spec? spec) (inherited-place state unit))]
    (-> state
        (started-next)
        (assoc-in [:jobs job] (cond-> {:id job :unit unit :status :running :spec spec :attempt 1
                                         ;; Its place among the workstream's jobs, by start —
                                         ;; what tells a unit's latest job.
                                         :started (job-ordinal state)}
                                  (nil? unit) (assoc :hears heard)
                                  place       (assoc :place place)
                                  ;; committed under the writer's clock: a Job core-job moves
                                  at          (assoc :machine (cond-> {:id job :state :pending :opened-at at
                                                                       :admissions [] :attempts []
                                                                       :requests (vec requests)
                                                                       :timeouts (or timeouts {})}
                                                                ;; the commit that opened it, in the log's order
                                                                position (assoc :opened-pos position)))))
        (update :inbox #(apply dissoc % hears)))))

(defmethod evolve :job-opened [state {:keys [job type owner spec at requests timeouts review launcher position]}]
  ;; A client Job: no unit and no inbox — its opener starts its Attempt and awaits it.
  (let [t {:id job :unit nil :owner owner :type type :status :running :spec spec
           :attempt 1 :started (job-ordinal state)
           :review review :opener launcher
           :machine (cond-> {:id job :type type :owner owner :state :pending :opened-at at
                             :admissions [] :attempts []
                             :requests (vec requests) :timeouts (or timeouts {})}
                      ;; the commit that opened it, in the log's order
                      position (assoc :opened-pos position))}]
    (assoc-in (started-next state) [:jobs job] t)))

(defn- starved-ended
  "Job `t` with the Starved wait it was in, if any, closed at `at` into its :starved-ms — the time
   its AccountingRow reports it waited on capacity."
  [t at]
  (if-let [since (:starved-since t)]
    (-> t (update :starved-ms (fnil + 0) (max 0 (- (or at since) since))) (dissoc :starved-since))
    t))

(defn- brought-onto
  "`unit` with commit `onto` as its base, and, when that moves it, the base its agent knew kept as
   :moved until its next agent Job is told (`told-of-the-move`) — `from` where no base was known."
  [unit onto from]
  (let [known (or (:base unit) from)]
    ;; a move is kept only from a commit nido knows the base was: its next agent Job is told both
    ;; [moved-base-is-told-to-the-next-turn]; a base first learned moves nothing anybody knew
    (cond-> (-> unit (assoc :base onto) (dissoc :rebase))
      (and known (not= onto known) (not (:moved unit)))
      (assoc :moved {:from known}))))

(defn- moved-note
  "What an agent Job is told of its working copy having moved since the unit's last one. It says
   what the move costs as well as that it happened: an agent told only that nothing was checked
   runs everything again on each move of main, and main can move faster than that ends."
  [{:keys [from]} onto]
  (str "Since this unit's last turn its working copy was rebased onto a newer main: its base was "
       from " and is now " onto ". Files may differ from what "
       "you last read, and nido ran no check or test after the rebase. The move alone "
       "does not undo earlier results: a review, check or test you have a result for still stands "
       "unless what main brought in between changes something it rests on. Look at that "
       "difference first, repeat only what it touches, and wait for nothing else because of it."))

(defn- told-of-the-move
  "`state` with unit Job `job-id`, admitted for the first time, told first that its unit's base moved
   since the unit's last agent Job, where it did [moved-base-is-told-to-the-next-turn]."
  [state job-id]
  (let [{:keys [unit spec] :as t} (get-in state [:jobs job-id])
        {:keys [moved base]} (get-in state [:units unit])]
    (if-not (and moved (never-admitted? t) (not (command-spec? spec)))
      state
      (cond-> (update-in state [:units unit] dissoc :moved)
        (not= base (:from moved))
        (update-in [:jobs job-id :spec :instructions] #(str (moved-note moved base) "\n\n" %))))))

(defmethod evolve :job-admitted [state {:keys [job at]}]
  (let [t (get-in state [:jobs job])]
    (-> state
        (told-of-the-move job)
        ;; A Dispose Job admitted to a later Attempt hears again what it heard: out of the inbox.
        (cond-> (and (conductor-job? t) (seq (get-in t [:machine :attempts])))
          (update :inbox #(apply dissoc % (keys (:hears t)))))
        (update-in [:jobs job] starved-ended at)
        (move-in job {:event :admitted :at at})
        (move-in job {:event :attempt-started :at at
                      :attempt {:n (inc (count (get-in t [:machine :attempts]))) :started-at at}}))))

(defmethod evolve :job-starved [state {:keys [job at]}]
  (cond-> (move-in state job {:event :starved :at at})
    (and at (nil? (get-in state [:jobs job :starved-since])))
    (assoc-in [:jobs job :starved-since] at)))

(defmethod evolve :job-unadmitted [state {:keys [job at]}]
  ;; The machine's gate no longer covered its admission before its Attempt's record committed (a
  ;; core that started again found its lease gone, and the gate could not admit it at once): that
  ;; Attempt, never begun, is withdrawn, and the Job is Starved again — its admission closed, so
  ;; its budget does not run while it waits [waiting-spends-no-wall-clock-turn] — for the
  ;; dispatcher to ask the gate for it again in the gate's order [order-is-class-then-arrival].
  ;; A rebase of the core's no longer owed by then could never be admitted again: it ends here.
  (without-obsolete-rebases
   (cond-> (move-in state job {:event :unadmitted :at at})
     (and at (nil? (get-in state [:jobs job :starved-since])))
     (assoc-in [:jobs job :starved-since] at))))

(declare rebase-tried)

(defn- moot-hand-over?
  "Whether inbox `item` says a rebase was handed over that no agent owes any more: a newer main was
   noted, or the rebase was made or recorded failed."
  [state {:keys [kind unit onto]}]
  (and (= :rebase-handed-over kind)
       (not-any? #(and (= unit (:unit %)) (= onto (:onto %)) (= :agent (:by %))) (rebases-owed state))))

(defn- agent-owes-onto?
  "Whether the rebase of unit `unit` onto `onto` is an agent's by the unit and its noted main alone,
   whatever the landing queue does with its change."
  [state unit onto]
  (let [u    (get-in state [:units unit])
        main (get-in state [:mains (:project u)])]
    (and (= onto (:commit main)) (= :agent (rebase/owed-by u main)))))

(defn- without-moot-hand-overs
  "`state` with every unheard hand-over that is moot out of the inbox [overtaken-handover-is-unheard].
   One moot only while the landing queue moves its unit's change is kept with the unit's tries as
   :withheld, for the conductor to hear if the change leaves the queue with that rebase still owed
   (`hand-over-released`)."
  [state]
  (reduce (fn [s [id {:keys [unit onto] :as i}]]
            (cond-> (update s :inbox dissoc id)
              (and (landing-queued? state unit) (agent-owes-onto? state unit onto))
              (assoc-in [:units unit :rebase :withheld] (dissoc i :id))))
          state
          (filter #(moot-hand-over? state (val %)) (:inbox state))))

(defn- hand-over-released
  "`state` after the landing queue stopped moving unit `unit`'s change, with the hand-over withheld
   meanwhile (`without-moot-hand-overs`) back in the inbox where an agent owes that rebase still.
   A change that needs work wakes the conductor by itself, and what it is told then names the
   rebase, so nothing is put back beside that."
  [state unit]
  (let [item (get-in state [:units unit :rebase :withheld])]
    (if (or (nil? item) (landing-queued? state unit))
      state
      (cond-> (update-in state [:units unit :rebase] dissoc :withheld)
        (not (or (= :needs-work (get-in state [:queued-landing :step])) (moot-hand-over? state item)))
        (put-in-inbox item)))))

(defn- heard-again
  "`state` with what a conductor job heard, `hears`, back in its inbox — save a hand-over that went
   moot meanwhile."
  [state hears]
  (without-moot-hand-overs (update state :inbox merge hears)))

(defmethod evolve :job-expired [state {:keys [job clock why at]}]
  ;; Its budget ran out: the job is cancelled as a store cancel is — the runner ends its Attempt
  ;; on reading it — and its unit hears it ended. An asked Job's pending call goes with it: every
  ;; open operator ask binding it is withdrawn, which resolves that ask's sibling calls with a
  ;; refusal, as a hold's takeover does [buffer-answers-first]. A conductor's Job opens with no
  ;; clock (`job-opening`), so `:expire-job` refuses it; one an older stream gave a clock gives back
  ;; what it heard, as any cancelled one does [conductor-hears-every-outcome].
  (let [t (get-in state [:jobs job])
        unit (when-not (core-rebase? t) (:unit t))
        withdrawn (filter #(contains? (:binds %) job) (awaiting-person state))
        state (reduce #(close-ask %1 (:id %2) :withdrawn {:refused clock}) state withdrawn)]
    (cond-> (-> state
                (update-in [:jobs job] #(-> % (assoc :status :cancelled :ended-by clock
                                                     :detail (cond-> {:reason clock} why (assoc :why why)))
                                            (dissoc :call)
                                            (move {:event :expired :clock clock :at at})))
                (under-merge job :cancelled))
      (core-rebase? t)                       (rebase-tried t {:outcome :failed :onto (get-in t [:spec :rebase-onto])
                                                              :words (if (= :never-fits clock)
                                                                       (str "the machine can never run the rebase: " why)
                                                                       "the rebase ran out of time")} at)
      (and unit (:unit-of-work state))       (assoc-in [:units unit :status] :finished)
      (and unit (not (:unit-of-work state))) (hear-later (job-ended-item t :cancelled false))
      (conductor-job? t)                     (heard-again (:hears t)))))

(defmethod evolve :job-asked [state {:keys [job call at]}]
  (let [{:keys [unit attempt] :as t} (get-in state [:jobs job])]
    (cond-> (-> (update-in state [:jobs job] assoc :status :asked :call call :exited attempt
                               :asked-before (job-ordinal state))
                (move-in job (ended-event t :asked at)))
      unit                                    (hear-later {:kind :job-asked :unit unit :job job :attempt attempt})
      (and (nil? unit) (not (client-job? t))) conductor-settled)))

(defmethod evolve :job-resumed [state {:keys [job at]}]
  (update-in state [:jobs job] #(-> % (assoc :status :running) (update :attempt inc)
                                    (move {:event :resumed :at at}))))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]} attempt-unknown-key
  "The unknown a job's Attempt leaves on its unit when what the Attempt did cannot be known."
  [job attempt]
  (str "job " job " attempt " attempt))

(defn- rebase-outcome
  "What core rebase Job `t` of `state` ended with: the RebaseOutcome `output` is, for the main the
   Job was opened onto, or :failed where it reported none [try-without-an-outcome-is-a-failed-one].
   A :rebased that names no commit it moved from is still one [reported-outcome-is-settled]: the
   step names one wherever it moved the working copy, so it names none only where the copy was on
   that main already."
  [state t output detail]
  (let [onto (get-in t [:spec :rebase-onto])
        {:keys [outcome paths words from]} output]
    (cond
      (and (= onto (:onto output)) (= :rebased outcome))
      (cond-> {:outcome :rebased :onto onto} (string? from) (assoc :from from))
      (and (= onto (:onto output)) (= :conflicted outcome) (sequential? paths))
      {:outcome :conflicted :onto onto :paths (mapv str paths)}
      (and (= onto (:onto output)) (#{:occupied :failed} outcome) (string? words))
      (cond-> {:outcome outcome :onto onto :words words}
        (and (= :failed outcome) (sequential? paths) (seq paths)) (assoc :paths (mapv str paths)))
      :else {:outcome :failed :onto onto
             :words (str "the rebase step ended without saying how it went"
                         (when detail (str ": " (pr-str detail))))})))

(defn- rebase-tried
  "`state` with the core's try `t` of its unit's rebase settled as `outcome` says at `at`
   [reported-outcome-is-settled], and the hand-over it made, where it made one onto the newest
   noted main, put in the conductor's inbox once — or, while the landing queue moves the unit's
   change, kept as :withheld until it leaves the queue (`hand-over-released`)
   [handed-over-is-heard-once]."
  [state {:keys [unit id]} {:keys [onto from] :as outcome} at]
  (let [u        (get-in state [:units unit])
        settled  (rebase/settled u outcome (or at 0))
        u'       (if (= :rebased (:outcome outcome)) (brought-onto u onto from) settled)
        state    (assoc-in state [:units unit] u')
        main     (get-in state [:mains (:project u)])
        over     (get-in u' [:rebase :handed-over])
        state    (without-moot-hand-overs state)]
    (if-not (and over (= onto (:commit main)) (= :open (:status u)))
      state
      (let [item (merge {:kind :rebase-handed-over :unit unit :project (:project u) :onto onto :job id} over)]
        (if (landing-queued? state unit)
          (assoc-in state [:units unit :rebase :withheld] item)
          (put-in-inbox state item))))))

(declare terminal-machine?)

(defn- stopped-by-close?
  "Whether the end `detail` gives of job `t` is a close stopping it while it runs: a store cancel,
   whose Attempt's process has yet to be ended, not the end of an Attempt."
  [t detail]
  (and (= :running (:status t)) (= :workstream-closed (:reason detail))))

(defmethod evolve :job-ended [state {:keys [job outcome detail actions-unknown? at] :as e}]
  (let [{:keys [attempt hears] :as t} (get-in state [:jobs job])
        ;; the core's rebase of a unit is no turn of it: its outcome is settled, and nobody hears it end
        unit (when-not (core-rebase? t) (:unit t))
        disposed? (= :completed outcome)
        stopped?  (stopped-by-close? t detail)]
    (cond-> (-> state
                (update-in [:jobs job] #(cond-> (-> (if stopped?
                                                      ;; its Attempt's exit is still to come, and
                                                      ;; the runner ends its process on reading this
                                                      (assoc % :status outcome :ended-by :workstream-closed)
                                                      (assoc % :status outcome :exited attempt))
                                                    ;; one that asked ends with its call unsettled
                                                    (dissoc :call)
                                                    (cond-> (not stopped?)
                                                      (move (ended-event t outcome at (select-keys e [:launched :output :exit :detail]))))
                                                    ;; one still waiting to be admitted has no
                                                    ;; Attempt to end, so its machine refuses that
                                                    ;; end: it is cancelled, and ends with the job
                                                    ;; [status-agrees-with-machine]
                                                    (as-> t' (cond-> t' (not (terminal-machine? t'))
                                                                     (move {:event :cancelled :at at}))))
                                            detail (assoc :detail detail)
                                            ;; the report its Attempt carried, whatever it ended as
                                            (and (:output e) (command-spec? (:spec t))) (assoc :output (:output e))))
                (under-merge job outcome))
      (core-rebase? t) (rebase-tried t (rebase-outcome state t (:output e) detail) at)

      (and actions-unknown? unit)
      (update-in [:units unit :unknowns] conj (attempt-unknown-key job attempt))

      (and unit (:unit-of-work state)) (assoc-in [:units unit :status] :finished)

      (and unit (not (:unit-of-work state))) (hear-later (job-ended-item t outcome actions-unknown?))

      ;; A client Job is heard by nobody here: its opener awaits it.
      (and (conductor-job? t) disposed?)       conductor-settled
      (and (conductor-job? t) (not disposed?)) (heard-again hears)
      ;; Only a failed turn counts toward its stop: a cancelled one was ended from outside, and
      ;; says nothing about whether the conductor can run [handover-wakes-are-capped].
      (and (conductor-job? t) (= :failed outcome)) (update :conductor-failures inc))))

(defmethod evolve :job-exhausted [state {:keys [job detail at]}]
  ;; A Dispose Job's Attempt the host refused resources to: that Attempt ends and the Job stays
  ;; open, Pending, for its next one — admitted once the backoff it sets is over, and started
  ;; afresh (`:fresh`), since the refused Attempt may have left nothing to resume. What it heard is
  ;; in the inbox again until that admission; it is no conductor failure.
  (let [{:keys [attempt hears] :as t} (get-in state [:jobs job])]
    (-> state
        (update-in [:jobs job] #(-> % (assoc :exited attempt :attempt (inc attempt) :fresh (inc attempt)
                                             :detail detail)
                                    (move {:event :attempt-ended :at at :n attempt
                                           :outcome {:ended :exited :exit 1} :report {:status :exhausted}})))
        (heard-again hears)
        (conductor-exhausted (cond-> detail (nil? (:at detail)) (assoc :at at))))))

(defmethod evolve :attempt-recorded [state {:keys [job attempt enclosure bound executor-state at]}]
  ;; The Attempt's record, committed through the launcher's recorder port before its process
  ;; starts: its Enclosure, what it is bound to, and its committed start, from which its
  ;; start-to-close counts.
  (update-in state [:jobs job]
             (fn [t]
               (cond-> (assoc t :launch (cond-> {:attempt attempt :enclosure enclosure :bound bound :at at}
                                          executor-state (assoc :executor-state executor-state)))
                 (seq (get-in t [:machine :attempts]))
                 (update-in [:machine :attempts (dec (count (get-in t [:machine :attempts])))]
                            #(cond-> (assoc % :enclosure enclosure :bound bound :started-at at)
                               executor-state (assoc :executor-state executor-state)))))))

(defmethod evolve :attempt-stuck [state {:keys [job attempt reason]}]
  (assoc-in state [:jobs job :stuck] {:attempt attempt :reason reason}))

(defmethod evolve :attempt-waiting [state _]
  ;; History only: a waiting mark was the memory gate's, which no longer records one. The old
  ;; store's events still name it, and they change nothing.
  state)

(defmethod evolve :attempt-exited [state {:keys [job attempt output]}]
  ;; A store-cancelled job's Attempt ended: its exit is recorded, and it stays cancelled — with the
  ;; report a command Job's Attempt carried, when it carried one.
  (cond-> (assoc-in state [:jobs job :exited] attempt)
    output (assoc-in [:jobs job :output] output)))

(defmethod evolve :attempt-metered [state {:keys [job attempt conversation tokens usage]}]
  ;; What an Attempt's end was metered at, by Attempt: its row folds every one [one-terminal-row].
  (assoc-in state [:jobs job :meters attempt]
            (cond-> {:attempt attempt :tokens (or tokens {}) :usage (or usage {})}
              conversation (assoc :conversation conversation))))

(defmethod evolve :call-answered [state {:keys [job answer]}]
  (resolve-call state job {:answered answer}))

(defmethod evolve :call-returned [state {:keys [job instructions]}]
  (resolve-call state job {:returned instructions}))

(defmethod evolve :operator-ask-raised [state {:keys [ask binds concerns content at]}]
  ;; An ask is a halt for what it concerns: in the same commit, every running job of a unit it
  ;; holds still is cancelled, and the conductor hears so. Asked and resolved jobs already halt.
  (let [state (assoc-in state [:operator-asks ask] {:id ask :binds (set binds) :concerns concerns
                                                    :status :open :content content})
        held  (concerned-units state (get-in state [:operator-asks ask]))
        ;; the core's rebase under way ends by itself, within its budget, and nobody is told
        running (filter #(and (contains? held (:unit %)) (= :running (:status %)) (not (core-rebase? %)))
                        (vals (:jobs state)))]
    (reduce (fn [s t] (-> s
                          (update-in [:jobs (:id t)] #(-> (assoc % :status :cancelled :ended-by :concerned-ask)
                                                                         (move (cond-> {:event :cancelled} at (assoc :at at)))))
                          (under-merge (:id t) :cancelled)
                          (hear-later (job-ended-item t :cancelled false))))
            state running)))

(def ^{:malli/schema :string} landing-again
  "The answer that has nido try a landing interrupted too often again. Any other takes the change
   out of the queue, for nothing lands on an answer that does not say so."
  "Try the landing again")

(def ^{:malli/schema :string} landing-sent-back
  "The answer that takes a change interrupted too often out of the landing queue."
  "Send the change back")

(defn- chose-landing-again?
  "Whether `answer` to operator ask `ask-id` chose to try an interrupted landing again: the option's
   label alone, or — when the person added a comment — the line the answer renders for the ask's one
   question, `1. <question> — <option>`, followed by that comment."
  [state ask-id answer]
  (let [a (get-in state [:operator-asks ask-id])]
    (and (= :landing-interrupted (:kind a))
         (string? answer)
         (or (= landing-again answer)
             (= (str "1. " (get-in a [:content :question]) " — " landing-again)
                (first (str/split-lines answer)))))))

(defn- person-closed-ask
  "After the person closed operator ask `ask-id`: a stop ask lifts the conductor's stop; any other
   is heard by the conductor as the person's input — with `answer`, the value they answered it
   with, when they answered it. The value is carried for the conductor to read; nothing here reads
   its content."
  [state ask-id how answer]
  (case (if (chose-landing-again? state ask-id answer)
          :landing-again
          (get-in state [:operator-asks ask-id :kind]))
    :conductor-stopped (conductor-settled (assoc state :conductor-stopped? false))
    ;; the queue tries the landing again by itself: the conductor has nothing to do with it
    :landing-again state
    (hear-later state (cond-> {:kind :ask-answered :ask ask-id :how how}
                        (some? answer) (assoc :answer answer)))))

(defmethod evolve :operator-ask-answered [state {:keys [ask answer by]}]
  (cond-> (close-ask state ask :answered {:answered answer})
    (= :person by) (person-closed-ask ask :answered answer)))

(defmethod evolve :operator-ask-withdrawn [state {:keys [ask reason by]}]
  ;; A stop ask gone lifts the stop whoever withdrew it: no other ask would ever lift it.
  (cond-> (close-ask state ask :withdrawn {:refused reason})
    (or (= :person by) (machine-ask? (get-in state [:operator-asks ask])))
    (person-closed-ask ask :withdrawn nil)))

(defmethod evolve :conductor-stop-raised [state {:keys [ask content]}]
  (-> state
      (assoc :conductor-stopped? true)
      (assoc-in [:operator-asks ask] {:id ask :kind :conductor-stopped :binds #{} :concerns nil
                                      :status :open :content content})))

(defmethod evolve :grant-given [state {:keys [grant by position]}]
  ;; A landing granted is the conductor's to direct: nothing else tells a unit to land. Each giving
  ;; is numbered, so a send-back can spend the one it read held and no grant given since, and a Land
  ;; keeps the log position it was given at: the place of the change queued under it, whenever that is.
  (cond-> (let [n (inc (:grant-seq state 0))]
            (-> state
                (assoc :grant-seq n)
                (assoc-in [:grants grant] (cond-> {:by by :occurrence n}
                                                    (and position (= :merge grant)) (assoc :position position)))))
    ;; a Land that queued the change is the queue's to carry out, not the conductor's to direct
    (and (= :merge grant) (nil? (:queued-landing state))) (hear-later {:kind :landing-granted :by by})))

;; ── the landing queue ────────────────────────────────────────────────────────

(defmethod evolve :land-placed [state {:keys [position]}]
  ;; Read back from the log alone (`nido.core.fold`): the position the Land before it was stamped
  ;; with, or that it was stamped with none.
  (cond (nil? (get-in state [:grants :merge])) state
        position (assoc-in state [:grants :merge :position] position)
        :else    (update-in state [:grants :merge] dissoc :position)))

(defn- queue-moves
  "`state` with its queued change moved by `event` (`nido.core.landing/transition`), unchanged where
   the rules refuse it: decide admits no such event."
  [state event]
  (let [out (some-> (:queued-landing state) (landing/transition event))]
    (if (or (nil? out) (:refused out)) state (assoc state :queued-landing out))))

(defmethod evolve :landing-queued [state {:keys [unit place at]}]
  ;; the landing rebases the change: no other rebase of it is directed
  ;; [queued-change-directed-to-no-rebase]
  (without-moot-hand-overs
   (without-obsolete-rebases
    (assoc state :queued-landing {:unit unit :place place :step :waiting :interrupted 0}
                 :land-at at))))

(defmethod evolve :landing-requeued [state _]
  (without-moot-hand-overs (without-obsolete-rebases (queue-moves state {:event :requeued}))))

(defmethod evolve :landing-step-started [state {:keys [step]}]
  (queue-moves state {:event :started :step step}))

(defmethod evolve :landing-prepared [state {:keys [onto tip]}]
  (queue-moves state {:event :prepared :onto onto :tip tip}))

(defmethod evolve :landing-prepares-again [state {:keys [words]}]
  (queue-moves state {:event :prepare-again :words words}))

(defmethod evolve :push-admitted [state {:keys [commit by-hand? place at flaky dashboard-only?]}]
  ;; A hand-started landing's push is no queued change's step: the commit is the admission, and
  ;; what it lands with is kept beside it for whoever learns that main took it.
  (cond-> state
    place          (assoc-in [:pushes commit] place)
    by-hand?       (assoc-in [:hand-pushes commit] {:at (or at 0) :flaky (vec flaky)
                                                    :dashboard-only? (boolean dashboard-only?)})
    (not by-hand?) (-> (dissoc :joined-push :joined-at :joined-paid-at) (queue-moves {:event :push-admitted :commit commit}))))

(defmethod evolve :push-refused [state {:keys [commit by-hand?]}]
  (cond-> (update state :pushes dissoc commit)
    by-hand?       (update :hand-pushes dissoc commit)
    (not by-hand?) (queue-moves {:event :push-refused})))

(defmethod evolve :landing-ended [state {:keys [unit outcome at]}]
  (let [s (hand-over-released (queue-moves state {:event :ended :outcome outcome :at at}) unit)]
    (cond-> s
      (= :needs-work (:outcome outcome))
      (put-in-inbox {:kind :landing-needs-work :unit unit :cause (:cause outcome) :words (:words outcome)}))))

(defmethod evolve :landing-ask-raised [state {:keys [ask unit content]}]
  ;; Marked with the grant held, as a refused step is (`landing-refused-under`): a landing given up
  ;; on until the person answers has failed under that grant.
  (-> state
      (assoc-in [:operator-asks ask] {:id ask :kind :landing-interrupted :binds #{} :concerns unit
                                      :status :open :content content})
      (assoc-in [:units unit :landing-asked-under] (get-in state [:grants :merge :occurrence]))))

(defmethod evolve :landing-withdrawn [state {:keys [unit at]}]
  ;; Out of the queue, and its unfinished landing Job — running, or stopped on a call — cancelled in
  ;; the same commit, any open ask binding that call withdrawn with it, as a hold does: the runner
  ;; ends its process on reading it, as it does for any job the store cancelled.
  (let [ids   (set (map :id (filter landing-job? (active-jobs state unit))))
        s     (reduce #(close-ask %1 (:id %2) :withdrawn {:refused :landing-withdrawn})
                      (hand-over-released (dissoc state :queued-landing) unit) (landing-call-asks state unit))]
    (reduce (fn [s id] (update-in s [:jobs id] #(-> % (assoc :status :cancelled :ended-by :landing-withdrawn)
                                                    (dissoc :call)
                                                    (move (cond-> {:event :cancelled} at (assoc :at at))))))
            s ids)))

(defmethod evolve :main-landed-on [state {:keys [commit at dashboard-only?]}]
  ;; :place, its push's, is its order on main: a push cut off is recorded by a later attempt, which
  ;; may be after a newer landing was.
  (let [place (get-in state [:pushes commit])]
    (-> (cond-> state
          (:hand-pushes state) (update :hand-pushes dissoc commit)
          (= commit (get-in state [:queued-landing :pushing]))
          (-> (assoc :joined-push commit :joined-at at) (dissoc :joined-paid-at)))
        (update :pushes dissoc commit)
        (update :unpaid-landings
                #(conj (vec (remove (comp #{commit} :commit) %))
                       (cond-> {:commit commit :at at :dashboard-only (boolean dashboard-only?)}
                         place (assoc :place place)))))))

(defmethod evolve :upgrade-put-off [state {:keys [commits tries retry-at words at]}]
  (update state :unpaid-landings
          (partial mapv #(cond-> % (some #{(:commit %)} commits)
                                 (-> (assoc :tried-at at :retry-at retry-at)
                                     (cond-> tries (assoc :tries tries :words words)))))))

(defmethod evolve :upgrade-widened [state {:keys [commits]}]
  (update state :unpaid-landings (partial mapv #(cond-> % (some #{(:commit %)} commits) (assoc :dashboard-only false)))))

(defmethod evolve :upgrade-answered [state {:keys [commits paid? words at]}]
  (let [named? (comp (set commits) :commit)]
    (update (cond-> state
              (and paid? at (some #{(:joined-push state)} commits)) (assoc :joined-paid-at at))
            :unpaid-landings
            #(if paid?
               (vec (remove named? %))
               (mapv (fn [l] (cond-> l (named? l) (-> (dissoc :tries :tried-at :retry-at :words)
                                                      (assoc :failed? true)
                                                      (cond-> words (assoc :words words))))) %)))))

(defmethod evolve :grant-spent [state {:keys [grant]}]
  (update state :grants dissoc grant))

(defmethod evolve :chat-posted [state {:keys [message text images]}]
  ;; :images only when the message carried any, so a message recorded before images folds as it did.
  (-> state
      (update :chat (fnil conj []) (cond-> {:id message :from :person :text text}
                                     (seq images) (assoc :images (vec images))))
      (hear-later (cond-> {:kind :chat :message message :text text}
                    (seq images) (assoc :images (vec images))))))

(defmethod evolve :chat-replied [state {:keys [message text job]}]
  (update state :chat (fnil conj []) {:id message :from :conductor :text text :job job}))

(defmethod evolve :notice-posted [state {:keys [notice text]}]
  ;; A notice is nido's, never the person's: kept in :notices for the workstream's life and heard
  ;; as a :notice item, and never put in :chat.
  (-> state
      (update :notices (fnil conj #{}) notice)
      (hear-later {:kind :notice :notice notice :text text})))

(defmethod evolve :handed-over [state {:keys [summary]}]
  (hear-later state {:kind :hand-over :summary summary}))

(defmethod evolve :arrival-recorded [state {:keys [arrival summary]}]
  (hear-later state {:kind :arrival :arrival arrival :summary summary}))

(defmethod evolve :unit-held [state {:keys [unit at]}]
  ;; The hold's one commit: the unit is held, its active job is cancelled by takeover, a pending
  ;; call is closed as taken over, and every open operator ask binding one of its calls is
  ;; withdrawn, which resolves that ask's sibling calls with a refusal.
  (let [unit-jobs (set (map :id (active-jobs state unit)))
        withdrawn  (filter #(seq (set/intersection unit-jobs (:binds %))) (awaiting-person state))
        state      (reduce #(close-ask %1 (:id %2) :withdrawn {:refused :taken-over}) state withdrawn)]
    (reduce (fn [s t] (-> s
                          (update-in [:jobs t] #(-> % (assoc :status :cancelled :ended-by :takeover)
                                                     (dissoc :call) (move (cond-> {:event :cancelled} at (assoc :at at)))))
                          (under-merge t :cancelled)
                          (hear-later (job-ended-item (get-in s [:jobs t]) :cancelled false))))
            (assoc-in state [:units unit :held?] true)
            unit-jobs)))

(defmethod evolve :unit-released [state {:keys [unit]}]
  (-> state
      (assoc-in [:units unit :held?] false)
      ;; a rebase the core owes is due again at once [release-ends-the-wait]
      (update-in [:units unit] #(cond-> % (:rebase %) (update :rebase dissoc :retry-at)))
      (hear-later {:kind :unit-released :unit unit})))

(defmethod evolve :unknown-recorded [state {:keys [unit key]}]
  (-> state
      (update-in [:units unit :unknowns] conj key)
      (hear-later {:kind :unknown :unit unit :key key})))

(defmethod evolve :unknown-settled [state {:keys [unit key]}]
  ;; Counted, so an admission refused while the unknown stood is asked for again under a new key
  ;; once it settles, never answered by that refusal [unknowns-settled-admit-again].
  (-> state
      (update-in [:units unit :unknowns] disj key)
      (update-in [:units unit :unknowns-settled] (fnil inc 0))))

(defmethod evolve :landing-order-set [state {:keys [pairs]}]
  (assoc state :landing-order (set pairs)))

(defmethod evolve :landing-begun [state {:keys [unit]}]
  (assoc-in state [:units unit :landing?] true))

(defmethod evolve :unit-merged [state {:keys [unit]}]
  (-> (cond-> state (= unit (get-in state [:queued-landing :unit])) (dissoc :queued-landing))
      (update-in [:units unit] assoc :status :merged :landing? false)
      (without-obsolete-rebases)
      ;; a Land another unit's change is queued under stays that change's to spend
      (cond-> (contains? #{nil unit} (get-in state [:queued-landing :unit])) (update :grants dissoc :merge))
      ;; its change landed: a hand-over of its rebase nobody heard — one the queue's withdrawal put
      ;; back in this very commit included — is nobody's any more [handed-over-is-heard-once]
      (without-moot-hand-overs)
      (hear-later {:kind :unit-merged :unit unit})))

(defmethod evolve :main-moved-noted [state {:keys [project commit observed-at holding]}]
  ;; Nobody is told [main-move-wakes-no-conductor]: the core makes the rebase, and what it handed
  ;; over onto the main before this one is no longer anybody's.
  (without-moot-hand-overs
   (without-obsolete-rebases
    ;; every unit it names as holding the commit has it as its base, whatever project the unit is
    ;; of: the Lane names only units it found holding it [main-move-note-takes-named-bases]
    (reduce (fn [s u] (if (get-in s [:units u])
                        (update-in s [:units u] brought-onto commit nil)
                        s))
            (assoc-in state [:mains project] {:commit commit :observed-at observed-at})
            holding))))

(defmethod evolve :claim-on-main-noted [state note]
  (assoc state :claim-on-main (select-keys note [:design :standing :commits :generics :main :why :looked-at])))

(defmethod evolve :rebase-recorded [state {:keys [unit onto]}]
  (without-moot-hand-overs
   (without-obsolete-rebases (update-in state [:units unit] brought-onto onto nil))))

(defmethod evolve :rebase-failure-recorded [state {:keys [unit onto]}]
  (without-moot-hand-overs
   (without-obsolete-rebases (assoc-in state [:units unit :rebase-failed] onto))))

(defmethod evolve :workstream-created [state {:keys [identity]}]
  (assoc state :identity identity))

(defmethod evolve :recipe-bound [state {:keys [qa landing by]}]
  (assoc state :binding {:qa qa :landing landing :by by}))

(defmethod evolve :running-release-recorded [state {:keys [release]}]
  (assoc state :running-release release))

(defmethod evolve :triggers-recorded [state {:keys [project triggers]}]
  (assoc-in state [:project-triggers project] triggers))

(defmethod evolve :identity-revised [state {:keys [changes]}]
  (update state :identity
          #(reduce-kv (fn [i k v] (if (nil? v) (dissoc i k) (assoc i k v))) % changes)))

(defmethod evolve :workstream-discarded [state _]
  (assoc state :discarded? true))

(defn- quieted
  "`state` with every inbox item `quiet?` holds of marked `:quiet?`: kept, but no reason by itself to
   wake the conductor, and heard with the next item that is (`nido.core.buffer/wake-owed?`)."
  [state quiet?]
  (cond-> state
    (seq (:inbox state)) (update :inbox update-vals #(cond-> % (quiet? %) (assoc :quiet? true)))))

(defn- closed-as
  "`state` with :closed-as read off ledger entry `row`: the outcome its newest close names, which the
   core's own close may not have said, and none once the ledger reopens. What the conductor had not
   heard at a dismissal is quieted once the entry and the core's close both stand."
  [state row content]
  (case (:kind row)
    :closed (let [outcome (try (:outcome (edn/read-string content)) (catch Exception _ nil))]
              (cond-> (if outcome (assoc state :closed-as outcome) (dissoc state :closed-as))
                (and (= :dismissed outcome) (:closed? state)) (quieted (constantly true))))
    (:reopened :phase-gate) (dissoc state :closed-as)
    state))

(defmethod evolve :entry-appended [state {:keys [row content]}]
  (-> state
      (update :ledger (fnil conj []) row)
      (closed-as row content)
      (landing-on-its-way row content)
      (landing-added row content)
      (landing-refused-under row content)))

;; A blocker answer's wake is its own event, so an :entry-appended recorded before it existed
;; folds as it always did: only new decisions yield one.
(defmethod evolve :blocker-answer-heard [state {:keys [seq]}]
  (hear-later state {:kind :blocker-answered :seq seq}))

(defmethod evolve :conductor-woken [state {:keys [by]}]
  (hear-later state {:kind :woken :by by}))

(defmethod evolve :workstream-closed [state {:keys [outcome]}]
  ;; Its watches end with it, delivered to nobody: a closed workstream's conductor is woken by nothing.
  (let [state (cond-> (-> state (assoc :closed? true) (dissoc :watches))
                outcome (assoc :closed-as outcome))]
    (cond-> state
      (= :dismissed (:closed-as state)) (quieted (constantly true)))))

(defmethod evolve :workstream-reopened [state _]
  ;; Undoing a dismissal wakes nobody by itself: only what the person said since the dismissal is a
  ;; reason to. Any other reopen leaves the inbox as it stands, every item of it owed a hearing.
  (cond-> (-> state (assoc :closed? false) (dissoc :closed-as))
    (= :dismissed (:closed-as state)) (quieted (complement (comp person-input-kinds :kind)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :map]} fold
  "The state `events` fold to, from the empty workstream."
  [events]
  (reduce evolve empty-state events))

;; ── deciding ─────────────────────────────────────────────────────────────────

(declare recorded? latest-seq)

(defn- refuse [reason & {:as data}] {:refused (merge {:reason reason} data)})
(defn- accept [& events] {:events (vec events)})
(defn- accept* [& events] (apply accept (remove nil? events)))

(defn- unit-blocker
  "Why no job may start on `unit-id` now, or nil when one may. The first that applies wins, in
   the order a person reading the refusal would want them. Given `past`, a Job's id, that Job is
   passed over."
  [state unit-id & [past]]
  (let [unit (get-in state [:units unit-id])]
    (cond
      (nil? unit)                          :no-such-unit
      (not= :open (:status unit))          :unit-not-open
      (:held? unit)                        :unit-held
      (seq (:unknowns unit))               :unit-has-unknowns
      (seq (remove #(= past (:id %)) (active-jobs state unit-id))) :unit-has-active-job
      (concerns-open-ask? state unit-id)   :unit-has-open-operator-ask)))

(def ^{:malli/schema :int} question-max
  "The longest a core ask's question may be written: the cap resources/asking/ask.md states, which
   a test holds this and the ledger's own check to."
  240)

(defn- question-problem
  "What is wrong with `q` as one question for the person, as the end of an instruction, or nil."
  [q]
  (let [t (str/trim (str q))]
    (cond
      (str/blank? t)               "is missing — write the question"
      (str/includes? t "\n")       "is more than one line — the question alone, on one line"
      (> (count t) question-max)   (str "is " (count t) " characters, over " question-max
                                        " — the question alone; move its situation and reasoning to the context")
      (not (str/ends-with? t "?")) "does not end in '?' — write it as the question it asks")))

(defn- question-problems
  "The question-form problems of an ask's `content` — its headline `question` and each entry of its
   `questions` — each an instruction naming its field: one line of at most `question-max`
   characters ending in '?'."
  [content]
  (vec (concat
        (when-let [p (question-problem (:question content))]
          [(str "`question` " p)])
        (keep-indexed (fn [i e]
                        (when-let [p (question-problem (when (map? e) (:question e)))]
                          (str "`questions` entry " (inc i) " (its `question`) " p)))
                      (:questions content)))))

(defn- option-problems
  "The options of an ask's `content`, its own and each `questions` entry's, that say no
   `consequence`, each an instruction naming the option and what to add."
  [content]
  (vec (for [[where options] (cons ["`options`" (:options content)]
                                   (map-indexed (fn [i e] [(str "`questions` entry " (inc i) "'s `options`")
                                                           (when (map? e) (:options e))])
                                                (:questions content)))
             [i o] (map-indexed vector options)
             :when (str/blank? (str (when (map? o) (:consequence o))))]
         (str where " entry " (inc i) " has no `consequence` — say what taking it means, and what it costs or forecloses"))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:sequential :string]]} ask-problems
  "What is wrong with the form of an ask's `content`, each an instruction naming its field: a
   question that breaks the question's form (`question-problems`), an option that says no
   consequence (`option-problems`). Empty when the ask is well formed. A recommendation is optional."
  [content]
  (into (question-problems content) (option-problems content)))

(defn- decision-problems
  "Why `content` does not put a decision to the person, each an instruction naming its field:
   the problems in its form (`ask-problems`), the context its answer depends on missing, or
   neither the options of one decision nor several questions. Empty when it does."
  [content]
  (if-not (map? content)
    ["the ask has no content"]
    (cond-> (ask-problems content)
      (str/blank? (str (:explored content)))
      (conj "`explored` is missing — the context the answer depends on")
      (and (empty? (:options content)) (empty? (:questions content)))
      (conj "neither `options` nor `questions` — give the branches of the decision, or one entry per decision"))))

(defmulti ^{:malli/schema [:=> [:cat :map :map] [:or [:map [:events [:vector :map]]] [:map [:refused :map]]]]} decide
  "Decide `command` against the whole workstream `state`: {:events [...]} when it is admitted,
   {:refused {:reason kw ...}} when it is not. A refused command changes nothing."
  (fn [_state command] (:command command)))

(defmethod decide :default [_ command]
  (refuse :unknown-command :command (:command command)))

(defn- spec-admitted?
  "Whether `spec` may be run: it carries instructions, and names its executor as a keyword or
   names none, leaving it to the runner's default — or it names the command executor, with a
   non-empty argv of strings and the directory it runs in. Any other executor is an opaque keyword
   here."
  [{:keys [executor instructions argv cwd] :as spec}]
  (if (command-spec? spec)
    (and (vector? argv) (seq argv) (every? string? argv) (string? cwd) (seq cwd))
    (and (string? instructions) (or (nil? executor) (keyword? executor)))))

(defn- limits-problem
  "Why `limits` cannot bound a unit's jobs, or nil: a :resource names a string resource and comes
   with a positive :capacity, an :exclusive names only the catalogue's exclusives, and a
   :budget-ms is a positive count of milliseconds."
  [{:keys [resource capacity budget-ms exclusive] :as limits}]
  (cond
    (nil? limits)                                     nil
    (not (map? limits))                               :limits-not-a-map
    (and (some? resource) (not (and (string? resource) (pos-int? capacity)))) :limits-resource-needs-a-capacity
    (and (some? capacity) (nil? resource))            :limits-capacity-needs-a-resource
    (and (some? budget-ms) (not (pos-int? budget-ms))) :limits-budget-not-positive
    (and (some? exclusive) (not (and (vector? exclusive) (every? job/exclusive exclusive))))
    :limits-exclusive-not-in-the-catalogue))

(defmethod decide :open-unit [state {:keys [unit project goal trigger first-job limits] :as command}]
  (cond
    ;; A unit's session is the core's to provision: its cwd is set only by an :up outcome. One
    ;; opened over a working copy the core did not make is one its destroy could not tell apart.
    (contains? command :session-cwd)       (refuse :session-cwd-not-accepted)
    (:closed? state)                       (refuse :workstream-closed)
    (contains? (:units state) unit)        (refuse :unit-exists :unit unit)
    (or (nil? project) (nil? goal))        (refuse :unit-needs-project-and-goal)
    (and first-job (not (spec-admitted? (:spec first-job))))
    (refuse :job-needs-instructions)
    ;; a workstream's unit admits a hold, so its first Job is never a command Job
    (and first-job (command-spec? (:spec first-job))) (refuse :command-job-needs-a-unit-of-work)
    (limits-problem limits)                (refuse (limits-problem limits))
    :else (accept (cond-> {:event :unit-opened :unit unit :project project :goal goal}
                    trigger     (assoc :trigger trigger)
                    first-job  (assoc :first-job first-job)
                    limits      (assoc :limits limits)))))

(defmethod decide :start-unit-of-work [state {uow :unit-of-work spec :spec}]
  (let [{:keys [id project goal]} uow]
    (cond
      (not= empty-state state)                (refuse :stream-not-empty)
      (not (and (string? id) (string? project) (string? goal)))
      (refuse :unit-of-work-needs-id-project-and-goal)
      (not (spec-admitted? spec))
      (refuse :job-needs-instructions)
      (limits-problem (:limits uow))          (refuse (limits-problem (:limits uow)))
      :else (accept {:event :unit-of-work-started
                     :unit-of-work (select-keys uow [:id :project :trigger :goal :profile :payload :fired-at :limits])
                     :spec spec}))))

(defmethod decide :open-journal [state {:keys [journal]}]
  (cond
    (not= empty-state state)                                    (refuse :stream-not-empty)
    (not (and (string? (:project journal)) (string? (:name journal)))) (refuse :journal-needs-project-and-name)
    :else (accept {:event :journal-opened :journal journal})))

(defmethod decide :open-session [state {:keys [session]}]
  (cond
    (not= empty-state state) (refuse :stream-not-empty)
    (not (and (string? (:id session)) (string? (:project session)) (string? (:instance-id session))))
    (refuse :session-needs-id-project-and-instance)
    :else (accept {:event :session-opened :session (select-keys session [:id :project :instance-id])})))

(defmethod decide :open-operator [state {:keys [operator now]}]
  (cond
    (not= empty-state state) (refuse :stream-not-empty)
    (not (and (string? (:id operator)) (seq (:id operator)))) (refuse :operator-needs-an-id)
    :else (accept {:event :operator-opened
                   :operator (cond-> (select-keys operator [:id]) now (assoc :at now))})))

(defn- newer-held?
  "Whether a registration of session `name` later than `at` is or was held. A core that stood still
   takes the requests that waited in any order, those their senders gave up on among them, so each
   names its registration, and one about an older one is refused
   [a-late-request-touches-no-newer-registration]. One that names none, as an older release sends
   it, is decided as that release did: nothing is newer than it."
  [state name at]
  (boolean (and at (registered-after? (latest-registration state name) at))))

(defn- came-since?
  "Whether session `name` was registered, or its bring-up recorded, after a stop looked at `looked-at`
   who else is up."
  [state name looked-at]
  (let [{:keys [up? why at]} (get-in state [:presence name])]
    (or (newer-held? state name looked-at)
        (boolean (and up? (= :brought-up why) (some-> (instant looked-at) (.toEpochMilli) (< at)))))))

(defn- chat-opened-since?
  "Whether the Session's chat runs in an Enclosure opened after a stop looked at `looked-at` who else
   is up: another session's, of which no record has come yet."
  [{:keys [chat-enclosures down-at]} looked-at]
  (let [at (:at (peek chat-enclosures))]
    (boolean (and at (> at (or down-at 0)) (some-> (instant looked-at) (.toEpochMilli) (< at))))))

(defn- stays-down
  "Why what is heard of member `m` — a heartbeat at `beat-at`, or that it was brought up, which has
   none — does not bring it up, its presence being `p`, or nil: :beat-before-the-down, and
   :taken-down while it is the registration taken down, where a stop took it down unless it beats so
   long after that the stop cannot have ended it ([:presence :stop-ms]), counted from `floor` where
   that is later, and always where it runs no service, which has no heartbeat to say so."
  [p {:keys [registered-at lite?]} beat-at & [floor]]
  ;; Two cases are accepted as they are. A stop that takes longer than :stop-ms reads up again while
  ;; its container still beats, and down once it ends: it heals by itself. And one that runs no
  ;; service, whose stop was cut off before its registry entry went, reads down while that entry
  ;; stands.
  (when (and p (not (:up? p)))
    (cond
      (and beat-at (<= beat-at (or (:at p) 0)))    :beat-before-the-down
      (registered-after? registered-at (:since p)) nil
      lite?                                        :taken-down
      (and (= :stopped (:why p))
           (not (and beat-at (> (- beat-at (max (:at p) (or floor 0))) (policy/of [:presence :stop-ms])))))
      :taken-down)))

(defn- went-down [state name why since now]
  {:event :session-went-down :name name :why why :at now
   :since (or since (get-in state [:members name :registered-at]))})

(defn- stopped-events
  "What taking session `name`, registered at `registered-at`, down on purpose commits: that it is
   down, though it was already — a stop made again gives the container as long again to end — and
   though no such registration is recorded as a member yet, which may still come while the container
   is being stopped. Nothing where neither names one."
  [state name registered-at now]
  (when (or registered-at (contains? (:members state) name))
    [(went-down state name :stopped registered-at now)]))

(defmethod decide :commit-session-down [state {:keys [now stopped]}]
  ;; Every session it still holds up goes down in this commit, and `stopped`, the one whose stop
  ;; commits it, held up or not: what is heard of it from now on is of a container being stopped.
  ;; Where another came up since the stop looked who else is, at :looked-at, or a chat was opened, that
  ;; chat is not to end: the session stopped goes down alone, as beside any other. Where that chat was
  ;; the stopped session's own after all, its Enclosure stands until the Session's next down.
  (let [{:keys [name registered-at looked-at]} stopped
        others (disj (into (session-members-up state) (keys (:members state))) name)]
    (cond
      (not (:session-stream state)) (refuse :not-a-session)
      (nil? now)                    (refuse :down-needs-a-clock)
      (and stopped (newer-held? state name (or registered-at looked-at))) (refuse :newer-registration :name name)
      :else (apply accept
                   (concat (stopped-events state name registered-at now)
                           (when-not (and stopped (or (chat-opened-since? state looked-at)
                                                      (some #(came-since? state % looked-at) others)))
                             (concat (for [n (sort others) :when (get-in state [:presence n :up?])]
                                       (went-down state n :stopped nil now))
                                     [{:event :session-down :at now}])))))))

(defn ^{:malli/schema [:=> [:cat :map :map] :boolean]} session-command?
  "Whether `command`, decided against stream state `state`, is on a Session's stream: one the state
   holds open, or the one this command opens."
  [state command]
  (boolean (or (:session-stream state) (= :open-session (:command command)))))

(defn ^{:malli/schema [:=> [:cat :map :boolean :int] :map]} next-times
  "The times a core has given, {:any :session} — the latest to any command, and to any on a
   Session's stream — once it gives one more, :any of the answer, at `wall`, the system's time.
   One on a Session's stream (`session?`) is given a time later than that of every one before it on
   any Session's, and none is given a time before the latest given, so a system clock set back
   takes no time back. Any other may be given the same time as the command before it."
  [{:keys [any session]} session? wall]
  (let [now (cond-> (max wall any) session? (max (inc session)))]
    {:any now :session (if session? now session)}))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  session-chat-enclosure
  "The Enclosure the Session whose stream state is `state` runs its chat in now: the one opened
   after its latest down, or nil when none was [session-enclosure]."
  [state]
  (let [down (or (:down-at state) 0)]
    (some (fn [{:keys [enclosure at]}] (when (> at down) enclosure))
          (rseq (or (:chat-enclosures state) [])))))

(defn ^{:malli/schema [:=> [:cat :map] [:set :string]]}
  session-chat-conversations
  "The conversations the Session whose stream state is `state` recorded its chat running since its
   latest down: those its next down's AccountingRow carries [session-row]."
  [state]
  (let [down (or (:down-at state) 0)]
    (into #{} (keep (fn [[id at]] (when (> at down) id))) (:chat-conversations state))))

(defn ^{:malli/schema [:=> [:cat :map] [:set [:tuple :string :string]]]}
  session-carried
  "[name worktree] of every session the Session whose stream state is `state` carried since its latest
   down, those that left it since among them: where its next down's AccountingRow meters its chat
   [session-row]."
  [state]
  (into (or (:members-left state) #{})
        (keep (fn [[nm {:keys [worktree]}]] (when worktree [nm worktree])))
        (:members state)))

(defmethod decide :open-chat-enclosure [state {:keys [enclosure now]}]
  ;; A Session's chat runs in one Enclosure of its own per bring-up, owned by the Session; a second
  ;; opened before its next down is refused, naming the one that stands.
  (let [sid (get-in state [:session-stream :id])]
    (cond
      (not sid)   (refuse :not-a-session)
      (nil? now)  (refuse :chat-enclosure-needs-a-clock)
      (not (and (map? enclosure) (string? (:id enclosure)) (= :session (:class enclosure))
                (= {:kind :session :id sid} (:owner enclosure))))
      (refuse :chat-enclosure-not-the-sessions)
      (session-chat-enclosure state)
      (refuse :chat-enclosure-open :enclosure (session-chat-enclosure state))
      :else (accept {:event :chat-enclosure-opened :enclosure enclosure :at now}))))

(def ^:private member-keys
  "What a Session records of each session it carries: nido's own decisions about it — its
   worktree, the workstream whose runtime it is on, the ports and URL nido gave it, whether it
   runs no services — never whether any of them answers now."
  [:worktree :runtime-key :app-port :nrepl-port :url :lite? :registered-at])

(defmethod decide :record-session-member [state {:keys [name member up? now]}]
  ;; A session nido brought up on this runtime, as its registry holds it [session-members]. It is up
  ;; with this where the bring-up itself says so (`up?`), and where it runs no service, which is up
  ;; while it is a member.
  (cond
    (not (:session-stream state))               (refuse :not-a-session)
    (nil? now)                                  (refuse :member-needs-a-clock)
    (not (and (string? name) (seq name)))       (refuse :member-needs-a-name)
    (not (map? member))                         (refuse :member-needs-a-record)
    (newer-held? state name (:registered-at member)) (refuse :newer-registration :name name)
    :else
    (let [m      (select-keys member member-keys)
          held?  (= m (some-> (get-in state [:members name]) (dissoc :at)))
          p      (get-in state [:presence name])
          comes? (and (or up? (:lite? m)) (not (:up? p)) (not (stays-down p m nil)))]
      (if (and held? (not comes?))
        (refuse :member-recorded :name name)
        (accept* (when-not held? {:event :session-member-joined :name name :member m :at now})
                 (when comes? {:event :session-came-up :name name :why :brought-up :since (:registered-at m) :at now}))))))

(defmethod decide :record-session-member-left [state {:keys [name registered-at now]}]
  ;; Only a newer member stays: one registered again and stopped before it was recorded has left too.
  (cond
    (not (:session-stream state))               (refuse :not-a-session)
    (nil? now)                                  (refuse :member-needs-a-clock)
    (not (contains? (:members state) name))     (refuse :not-a-member :name name)
    (and registered-at (registered-after? (get-in state [:members name :registered-at]) registered-at))
    (refuse :newer-registration :name name)
    :else (accept* (when (get-in state [:presence name :up?]) (went-down state name :left nil now))
                   {:event :session-member-left :name name :at now})))

(defmethod decide :record-session-beat [state {:keys [name beat-at now]}]
  ;; A member's heartbeat, at `beat-at`: it says something only of one not held up.
  (let [m (get-in state [:members name])
        p (get-in state [:presence name])]
    (cond
      (nil? now)           (refuse :presence-needs-a-clock)
      (not (int? beat-at)) (refuse :beat-needs-its-time :name name)
      (nil? m)             (refuse :not-a-member :name name)
      (:up? p)             (refuse :already-up :name name)
      :else (if-let [why (stays-down p m beat-at)]
              (refuse why :name name)
              (accept {:event :session-came-up :name name :why :beat :since (:registered-at m) :at now})))))

(defmethod decide :record-session-silence [state {:keys [name heard-at why now]}]
  ;; A member not heard since `heard-at`, longer than it may be silent, or, `why` :host-booted, one
  ;; no boot of its host left running. It ends no chat and commits no down of the Session.
  (let [p (get-in state [:presence name])]
    (cond
      (nil? now)                 (refuse :presence-needs-a-clock)
      (not (int? heard-at))      (refuse :silence-needs-its-time :name name)
      (not (:up? p))             (refuse :not-up :name name)
      (> (or (:at p) 0) heard-at) (refuse :came-up-since :name name)
      :else (accept (went-down state name (or why :silence) nil now)))))

(defmethod decide :record-session-stopped [state {:keys [name registered-at looked-at now]}]
  ;; One session taken down on purpose while another is up on its runtime, so no down of the Session.
  (cond
    (nil? now)                    (refuse :presence-needs-a-clock)
    (not (:session-stream state)) (refuse :not-a-session)
    (newer-held? state name (or registered-at looked-at)) (refuse :newer-registration :name name)
    :else (if-let [es (seq (stopped-events state name registered-at now))]
            (apply accept es)
            (refuse :not-a-member :name name))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:sequential :map]]} presence-owed
  "The commands that take which members of the Session whose stream state is `state` are up to what
   was heard of them at `:now`: none where nothing changed. `:beats` is {name epoch-ms-or-nil}, the
   last heartbeat of each, one that could not be read left out, of which nothing is said. One held up
   goes down once `:span` ms passed since it was last heard, which is no earlier than `:floor` —
   since when this core has been listening, from which the time a stop has is counted too — nor than
   it was last not read (`:unread`, {name epoch-ms}), nor than its coming up; one not held up comes up
   on a heartbeat within that span, unless `stays-down`. One that runs no service has no heartbeat:
   it is up from its registration until it is taken down, by a stop or a host boot."
  [state {:keys [beats unread now floor span]}]
  (for [[n {:keys [lite?] :as m}] (sort-by key (:members state))
        :when (or lite? (contains? beats n))
        :let [p    (get-in state [:presence n])
              beat (if lite? now (get beats n))
              c    (if (:up? p)
                     (let [heard (max (or beat 0) (or floor 0) (get unread n 0) (or (:at p) 0))]
                       (when (> (- now heard) span)
                         {:command :record-session-silence :name n :heard-at heard}))
                     (when (and beat (< (- now beat) span) (not (stays-down p m beat floor)))
                       {:command :record-session-beat :name n :beat-at beat}))]
        :when c]
    c))

(defmethod decide :record-chat-conversation [state {:keys [conversation now]}]
  ;; A chat's conversation, recorded on the Session or the operator it runs for, which is how its
  ;; tokens are told from a Job's run in the same directory [tokens-only-from-the-store].
  (cond
    (not (or (:session-stream state) (:operator-stream state))) (refuse :not-a-chat-owner)
    (nil? now)                                    (refuse :chat-conversation-needs-a-clock)
    (not (and (string? conversation) (seq conversation))) (refuse :chat-conversation-needs-an-id)
    :else (accept {:event :chat-conversation-recorded :conversation conversation :at now})))

(defmethod decide :append-record [state {:keys [record after]}]
  (let [n (record-count state)]
    (cond
      (not (or (:journal state) (:unit-of-work state) (:loop state))) (refuse :not-a-record-stream)
      (and (:unit-of-work state) (not= :open (get-in state [:units (:id (:unit-of-work state)) :status])))
      (refuse :unit-of-work-is-over)
      (:loop-end state)                            (refuse :loop-is-over)
      (not (and (map? record) (keyword? (:kind record)))) (refuse :record-needs-a-kind)
      (contains? record :seq)                      (refuse :record-names-its-own-seq)
      (not= after n)                               (refuse :stale :seq n)
      :else (accept {:event :record-appended :record record :seq (inc n)}))))

(def loop-kinds
  "The loops a loop stream may be: what a review claim may be taken for."
  #{:diff-review :baseline-round :design-round})

(defn- loop-malformed
  "Why `lp` cannot be a loop's identity, or nil. `ws?` says whether it must name its workstream —
   every loop but an imported one."
  [lp ws?]
  (cond
    (not (map? lp))                                   :loop-needs-an-identity
    (not (string? (:id lp)))                          :loop-needs-an-id
    (not (string? (:project lp)))                     :loop-needs-a-project
    (not (loop-kinds (:kind lp)))                     :loop-needs-a-kind
    (and ws? (not (string? (:ws lp))))                :loop-needs-a-workstream
    (and (some? (:ws lp)) (not (string? (:ws lp))))   :loop-workstream-is-a-string))

(defmethod decide :open-loop [state {:keys [loop]}]
  (cond
    (not= empty-state state) (refuse :stream-not-empty)
    (loop-malformed loop true) (refuse (loop-malformed loop true))
    :else (accept {:event :loop-opened
                   :loop (select-keys loop [:id :project :ws :kind :target :started-at :pid])})))

(defn- day-end-ms
  "The first millisecond after UTC day `day` (YYYY-MM-DD), or nil when `day` is no such day."
  [day]
  (try (-> (java.time.LocalDate/parse (str day)) (.plusDays 1) (.atStartOfDay java.time.ZoneOffset/UTC)
           .toInstant .toEpochMilli)
       (catch Exception _ nil)))

(defmethod decide :account-operator-day [state {:keys [day clutch measured now]}]
  ;; The operator chat is no Job and no Session: what a person ran in its clutch's operator
  ;; Enclosure is accounted one row per UTC day, once that day is over [operator-row].
  (let [end (day-end-ms day)]
    (cond
      (not (:operator-stream state))           (refuse :not-an-operator)
      (nil? end)                               (refuse :operator-day-needs-a-day :day day)
      (not (and (string? clutch) (seq clutch))) (refuse :operator-day-needs-a-clutch)
      (and now (< now end))                    (refuse :operator-day-not-over :day day)
      (contains? (:operator-days state) day)   (refuse :operator-day-accounted :day day)
      :else (accept {:event :operator-day-accounted :day day :at end
                     :row (job/operator-row clutch day (or measured {}))}))))

(defmethod decide :end-loop [state {:keys [status at rounds]}]
  (cond
    (not (:loop state))      (refuse :not-a-loop)
    (:loop-end state)        (refuse :loop-is-over)
    (not (keyword? status))  (refuse :loop-end-needs-a-status)
    (and (some? rounds) (not (nat-int? rounds))) (refuse :loop-rounds-is-a-count)
    :else (accept (cond-> {:event :loop-ended :status status}
                    at (assoc :at at) rounds (assoc :rounds rounds)))))

(defmethod decide :import-loop [state {:keys [loop records status at rounds]}]
  (cond
    (not= empty-state state)   (refuse :stream-not-empty)
    (loop-malformed loop false) (refuse (loop-malformed loop false))
    (not (keyword? status))    (refuse :loop-end-needs-a-status)
    (and (some? rounds) (not (nat-int? rounds))) (refuse :loop-rounds-is-a-count)
    (not (every? #(and (map? %) (keyword? (:kind %)) (not (contains? % :seq))) records))
    (refuse :record-needs-a-kind)
    :else (apply accept
                 (concat
                  [{:event :loop-opened
                    :loop (assoc (select-keys loop [:id :project :ws :kind :target :started-at])
                                 :imported? true)}]
                  (map-indexed (fn [i r] {:event :record-appended :record r :seq (inc i)}) records)
                  [(cond-> {:event :loop-ended :status status}
                     at (assoc :at at) rounds (assoc :rounds rounds))]))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} review-claim
  "The review claim that holds on workstream `state`, or nil: one taken and neither released nor
   lapsed."
  [state]
  (:review-claim state))

(defn- claim-command-malformed [{loop-id :loop :keys [now lease-ms]} lease?]
  (cond
    (not (string? loop-id))                      :claim-needs-a-loop
    (not (int? now))                            :claim-needs-the-time
    (and lease? (not (pos-int? lease-ms)))      :claim-needs-a-lease))

(defmethod decide :take-review-claim [state {loop-id :loop :keys [kind target now lease-ms] :as cmd}]
  (let [held (review-claim state)]
    (cond
      (not (recorded? state))                    (refuse :no-such-workstream)
      (claim-command-malformed cmd true)         (refuse (claim-command-malformed cmd true))
      (not (loop-kinds kind))                    (refuse :claim-needs-a-kind)
      ;; A taker that already holds it is answered as granted again: a reply lost on the way and
      ;; asked for under a new key must not read as a refusal by itself.
      (and held (= loop-id (:loop held)))
      (accept {:event :review-claim-renewed :lease-until (+ now lease-ms)})
      held (refuse :claim-held :holder held :same-work? (and (= kind (:kind held))
                                                             (= target (:target held))))
      :else (accept {:event :review-claim-taken
                     :claim {:loop loop-id :kind kind :target target
                             :lease-until (+ now lease-ms)}}))))

;; The holder the state still names is granted its renewal even after its lease ran out: nobody
;; took the claim meanwhile and it has not lapsed, so its holder is alive after all. A dead holder
;; never renews, so control's lapse still frees the workstream from it. Control lapses nothing in
;; the grace after it starts or wakes, so a holder that slept with it renews first.
(defmethod decide :renew-review-claim [state {loop-id :loop :keys [now lease-ms] :as cmd}]
  (cond
    (claim-command-malformed cmd true)           (refuse (claim-command-malformed cmd true))
    (not= loop-id (get-in state [:review-claim :loop]))
    (refuse :claim-not-held :holder (review-claim state))
    :else (accept {:event :review-claim-renewed :lease-until (+ now lease-ms)})))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:sequential :map]]} claims-resuming
  "The keyed commands giving every lease of `leases` ({ws {:loop :until}}) that was unexpired at
   epoch ms `stopped-at`, when the core last stopped, the time it had left then: its holder's
   renewal for that long, decided at the writer's clock. The core heard no renewal while it was
   stopped. Keyed by the lease and the stop, so one posted twice is decided once."
  [leases stopped-at]
  (for [[ws {:keys [until] loop-id :loop}] (sort-by key leases)
        :when (and (string? loop-id) (int? until) (> until stopped-at))]
    {:key (str "resume-claim/" ws "/" loop-id "/" until "/" stopped-at) :ws ws
     :command {:command :renew-review-claim :loop loop-id :lease-ms (- until stopped-at)}}))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int :int] [:sequential :map]]} claims-lapsing
  "The keyed commands lapsing every lease of `leases` ({ws {:loop :until}}) that passed more than
   `grace` ms before epoch ms `now`. Keyed by the lease, so one posted twice is decided once."
  [leases now grace]
  (for [[ws {:keys [until] loop-id :loop}] (sort-by key leases)
        :when (and (int? until) (< (+ until grace) now))]
    {:key (str "lapse-claim/" ws "/" loop-id "/" until) :ws ws
     :command {:command :lapse-review-claim :loop loop-id :until until}}))

;; Control posts it once the claim's lease has passed; the writer stamps `lease`, the lease control
;; holds when it is decided, so a renewal committed after it was posted refuses it.
(defmethod decide :lapse-review-claim [state {loop-id :loop :keys [until lease now]}]
  (cond
    (not (and (string? loop-id) (int? until) (int? now))) (refuse :lapse-needs-a-loop-and-lease)
    (not= loop-id (get-in state [:review-claim :loop]))    (refuse :claim-not-held)
    (not= {:loop loop-id :until until} lease)               (refuse :lease-renewed :lease lease)
    (> until now)                                           (refuse :lease-not-passed :until until)
    :else (accept {:event :review-claim-lapsed :loop loop-id :lease-until until})))

(defmethod decide :release-review-claim [state {loop-id :loop}]
  (cond
    (not (string? loop-id))                              (refuse :claim-needs-a-loop)
    (not= loop-id (get-in state [:review-claim :loop])) (refuse :claim-not-held)
    :else (accept {:event :review-claim-released})))

;; ── watches ──────────────────────────────────────────────────────────────────
;;
;; A watch is a standing wait a workstream holds: wake its conductor when a condition holds. It is
;; set by `:set-watch` (or by `:retry-provision`, for the core's own readiness wait), and it ends in
;; one of two ways: with delivery, through `:fire-watch` alone, which puts one :watch-fired item in
;; the conductor's inbox; or without, by `:withdraw-watch`, a takeover of the readiness wait on the
;; same unit's session, or the workstream closing. Its condition is parsed once, when it is set,
;; against `watch-kinds`; nothing after that checks its shape again.

(def ^{:malli/schema :int} max-watches
  "How many watches one workstream may hold open at once (policy [:watch :max-open])."
  (policy/of [:watch :max-open]))

(def ^{:malli/schema :int} default-lapse-ms
  "How long after it is set a watch lapses when its setter names no lapse (policy)."
  (policy/of [:watch :default-lapse-ms]))

(def ^{:malli/schema :int} max-lapse-ms
  "The longest a watch may wait before it lapses (policy)."
  (policy/of [:watch :max-lapse-ms]))

(def ^{:malli/schema :string} sources-stream
  "The core's name for its own record of the source instances the intake host runs: a stream
   outside every workstream, holding only `:running-sources`, which the writer stamps onto every
   `:set-watch` as it stamps `:now`. It names no project, so no project's read returns it."
  "core:sources")

(def ^:private session-statuses #{:none :ready :failed :stopped :destroyed :refused})

(defn- kw
  "`v` as a keyword when it is a keyword or a non-blank string naming one, else nil — a condition
   sent over a tool's JSON names its kinds as strings."
  [v]
  (cond (keyword? v) v
        (and (string? v) (not (str/blank? (str/replace v #"^:" "")))) (keyword (str/replace v #"^:" ""))))

(defn- ws-name? [v] (and (string? v) (re-matches #"[^/\s]+/[^/\s]+" v)))

(defn- parse-fields
  "`on` as `kind`'s condition when its keys are exactly `required` plus any of `optional` and each
   value parses by its parser in `parsers`, else nil."
  [on kind required optional parsers]
  (let [ks (set (keys (dissoc on :kind)))]
    (when (and (every? ks required) (every? (into (set required) optional) ks))
      (reduce (fn [acc k]
                (let [v ((parsers k) (get on k))]
                  (if (nil? v) (reduced nil) (assoc acc k v))))
              {:kind kind} ks))))

(defn- filter-operand?
  "Whether `v` is an operand `nido.coordinator.source.filter/accept?` can test a payload value
   against without throwing: a map naming `:contains` must name a string, which it searches for."
  [v]
  (or (not (and (map? v) (contains? v :contains))) (string? (:contains v))))

(def ^:private field-parsers
  {:ws         #(when (ws-name? %) %)
   :unit       #(when (and (string? %) (not (str/blank? %))) %)
   :status     #(session-statuses (kw %))
   :entry-kind kw
   :after      #(when (and (int? %) (>= % 0)) %)
   :at         #(when (int? %) %)
   :source     #(when (and (string? %) (not (str/blank? %))) %)
   :filter     #(when (and (map? %) (every? filter-operand? (vals %))) %)})

(def ^{:malli/schema [:map-of :keyword :map]} watch-kinds
  "The one registry of watch kinds: for each, who decides whether it holds — `:core`, over a
   workstream's state and the time, or an observer above the core that attests it — and how its
   fields parse. A core-decided condition naming another workstream (:ws) is decided over that
   workstream's state by the buffer, which reads it, so the buffer attests it as `:core` — unless
   it is `:over :time`, true by the time alone whichever workstream it names, which the core
   decides at its own clock wherever it is set."
  {:review-claim-free {:decided-by :core   :required []                  :optional [:ws]}
   :session           {:decided-by :core   :required [:unit :status]     :optional [:ws]}
   :entry             {:decided-by :core   :required [:entry-kind :after] :optional [:ws]}
   :time              {:decided-by :core   :required [:at]               :optional [:ws] :over :time}
   :event             {:decided-by :intake :required [:source]           :optional [:filter]}})

(defn- parse-condition
  "Condition `on` as the registry reads it — its kind and fields as keywords and values a watch
   holds — or nil when its kind is not registered or a field does not parse. The one place an
   untrusted condition becomes trusted."
  [on]
  (when (map? on)
    (let [kind (kw (:kind on))]
      (when-let [{:keys [required optional]} (get watch-kinds kind)]
        (cond-> (parse-fields on kind required optional field-parsers)
          (= :event kind) (some-> (update :filter #(or % {}))))))))

(defn- own-state?
  "Whether the core decides `on` over the watching workstream's own state and the time: a
   core-decided kind naming no other workstream, or one decided over the time alone."
  [on]
  (let [{:keys [decided-by over]} (get watch-kinds (:kind on))]
    (and (= :core decided-by) (or (nil? (:ws on)) (= :time over)))))

(defn- observer-of
  "Who attests condition `on` when it is not the watching workstream's own: `:core` (the buffer,
   reading another workstream) for a core-decided kind, else the kind's observer."
  [on]
  (get-in watch-kinds [(:kind on) :decided-by]))

(defn- readiness-of
  "The session condition `on` waits for to be ready — {:unit}, with the :ws of another workstream's —
   or nil when it waits for anything else."
  [on]
  (when (and (= :session (:kind on)) (= :ready (:status on)))
    (select-keys on [:unit :ws])))

(defn- open-readiness
  "The open watch on `state` waiting for `session` ({:unit}, with the :ws of another workstream's) to
   be ready, or nil."
  [state session]
  (first (filter #(= session (readiness-of (:on %))) (vals (:watches state)))))

(defn- condition-observed
  "What workstream `state` shows of core-decided condition `on` at epoch ms `now` when it holds —
   a map saying what was seen — else nil. `on`'s :ws is not read: `state` is the workstream it is
   decided over."
  [state on now]
  (case (:kind on)
    :review-claim-free (when-not (review-claim state) {:review-claim :free})
    :session (let [s (get-in state [:units (:unit on) :session :status] :none)]
               (when (= (:status on) s) {:unit (:unit on) :session s}))
    :entry (when-let [row (first (filter #(and (= (:entry-kind on) (:kind %)) (> (:seq %) (:after on)))
                                         (:ledger state)))]
             {:entry (:seq row) :entry-kind (:kind row)})
    :time (when (>= now (:at on)) {:time (:at on)})
    nil))

(def Watch
  "A standing wait a workstream holds: wake its conductor when `:on` holds, or at `:lapses-at`.
   Numbered by the fold (`:id`), set by `:by` with the words `:why`, its condition parsed by
   `parse-condition` when it was set."
  [:map
   [:id :string]
   [:on [:multi {:dispatch :kind}
         [:review-claim-free [:map [:kind [:= :review-claim-free]] [:ws {:optional true} :string]]]
         [:session [:map [:kind [:= :session]] [:unit :any] [:status :keyword]
                    [:ws {:optional true} :string]]]
         [:entry [:map [:kind [:= :entry]] [:entry-kind :keyword] [:after :int]
                  [:ws {:optional true} :string]]]
         [:time [:map [:kind [:= :time]] [:at :int] [:ws {:optional true} :string]]]
         [:event [:map [:kind [:= :event]] [:source :string] [:filter :map]]]]]
   [:why :string]
   [:by :keyword]
   [:set-at :int]
   [:lapses-at :int]])

(defn ^{:malli/schema [:=> [:cat :map Watch :int] [:maybe :map]]} watch-fires
  "Whether open watch `watch` fires on workstream `state` at epoch ms `now`, and how:
   {:how :fired :observed …} when its condition is one the core decides over that state and the
   time and it holds; else {:how :lapsed} once its lapse has come; else nil — and nil, short of the
   lapse, for a condition only an observer attests or one decided over another workstream's state."
  [state watch now]
  (let [on (:on watch)]
    (if-let [seen (when (own-state? on) (condition-observed state on now))]
      {:how :fired :observed seen}
      (when (>= now (:lapses-at watch)) {:how :lapsed}))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:maybe :int]]} watch-next-due
  "The earliest moment after `now` at which an open watch of any workstream in `states`
   ({ws state}) can come to fire with no commit to say so — its lapse or a :time condition's
   moment — or nil. A review claim ends by a commit, its release or its lapse."
  [states now]
  (some->> (for [[_ st] states
                 w (vals (:watches st))
                 :let [on (:on w)]
                 t (concat [(:lapses-at w)]
                           (when (= :time (:kind on)) [(:at on)]))
                 :when (and (int? t) (> t now))]
             t)
           seq
           (apply min)))

(defmethod evolve :watch-set [state {:keys [watch replaces]}]
  (let [n (inc (:watch-seq state 0))
        id (str "w" n)]
    (-> state
        (assoc :watch-seq n)
        (update :watches #(dissoc (or % {}) replaces))
        (assoc-in [:watches id] (assoc watch :id id)))))

(defmethod evolve :watch-withdrawn [state {:keys [watch]}]
  (update state :watches dissoc watch))

(defmethod evolve :watch-fired [state {:keys [watch how observed]}]
  (let [w (get-in state [:watches watch])]
    (-> state
        (update :watches dissoc watch)
        (hear-later (cond-> {:kind :watch-fired :watch watch :why (:why w) :on (:on w) :how how}
                      observed (assoc :observed observed))))))

(defmethod evolve :running-sources-recorded [state {:keys [sources]}]
  (assoc state :running-sources (set sources)))

(defn- watches-on?
  "Why workstream `state` takes no watch, or nil: it must be a workstream — one recorded or holding
   units — and not closed."
  [state]
  (cond
    (contains? state :running-sources)                  :no-such-workstream
    (not (or (recorded? state) (seq (:units state))))   :no-such-workstream
    (:closed? state)                                    :workstream-closed))

(def ^:private setters
  "Who may send :set-watch. The core sets its own watches only by the commands that open its waits."
  #{:conductor :person :unit})

(defn- core-readiness-watch
  "The watch the core sets on unit `unit`'s session being ready, set at `now`."
  [unit now]
  {:on {:kind :session :unit unit :status :ready}
   :why (str "unit " unit "'s session, retried, comes up")
   :by :core :set-at now :lapses-at (+ now default-lapse-ms)})

(defmethod decide :set-watch [state {:keys [on why by lapse-ms now running-sources watcher]}]
  ;; A condition naming the watching workstream itself (`watcher`, which the writer stamps) is
  ;; decided over its own state, so it is held as one naming none.
  (let [given  (parse-condition on)
        parsed (cond-> given (and (some? watcher) (= watcher (:ws given))) (dissoc :ws))
        lapse  (if (nil? lapse-ms) default-lapse-ms lapse-ms)
        taken  (some->> (readiness-of parsed) (open-readiness state))]
    (cond
      (watches-on? state)                          (refuse (watches-on? state))
      (not (int? now))                             (refuse :watch-needs-the-time)
      (not (setters by))                           (refuse :watch-needs-a-setter :by by)
      (str/blank? (str why))                       (refuse :watch-needs-a-why)
      (nil? parsed)                                (refuse :watch-condition-malformed :on on
                                                           :kinds (vec (sort (keys watch-kinds))))
      (not (pos-int? lapse))                       (refuse :lapse-malformed :lapse-ms lapse-ms)
      (> lapse max-lapse-ms)                       (refuse :lapse-beyond-seven-days :lapse-ms lapse)
      (and (= :session (:kind parsed)) (nil? (:ws parsed))
           (nil? (get-in state [:units (:unit parsed)])))
      (refuse :no-such-unit :unit (:unit parsed))
      (and (= :event (:kind parsed)) (not (contains? (set running-sources) (:source parsed))))
      (refuse :source-not-running :source (:source parsed) :running (vec (sort running-sources)))
      (and (nil? taken) (>= (count (:watches state)) max-watches))
      (refuse :too-many-watches :max max-watches)
      :else (accept (cond-> {:event :watch-set
                             :watch {:on parsed :why (str/trim (str why)) :by by
                                     :set-at now :lapses-at (+ now lapse)}}
                      taken (assoc :replaces (:id taken)))))))

(defmethod decide :withdraw-watch [state {:keys [watch]}]
  (if (contains? (:watches state) watch)
    (accept {:event :watch-withdrawn :watch watch})
    (refuse :no-such-watch :watch watch)))

(defmethod decide :fire-watch [state {:keys [watch how observer observed now]}]
  (let [w (get-in state [:watches watch])
        on (:on w)]
    (cond
      (nil? w)                     (refuse :no-such-watch :watch watch)
      (not (int? now))             (refuse :watch-needs-the-time)
      (not (#{:fired :lapsed} how)) (refuse :fire-needs-a-how :how how)
      ;; A lapse was decided over the state its sender read. Where the condition has come to hold over
      ;; this workstream's own state by now, the watch ends as :fired, saying what was seen.
      (= :lapsed how)
      (if (>= now (:lapses-at w))
        (accept (merge {:event :watch-fired :watch watch} (watch-fires state w now)))
        (refuse :watch-not-lapsed :watch watch :lapses-at (:lapses-at w)))
      ;; Decided over this workstream's own state and the time: the domain decides it again here,
      ;; so a fire attempted over one observation is admitted only when it still holds.
      (own-state? on)
      (if-let [r (when-let [seen (condition-observed state on now)] {:how :fired :observed seen})]
        (accept {:event :watch-fired :watch watch :how :fired :observed (:observed r)})
        (refuse :watch-does-not-hold :watch watch))
      (not= observer (observer-of on)) (refuse :not-its-observer :watch watch :observer observer
                                               :expects (observer-of on))
      (not (map? observed))            (refuse :fire-needs-an-observation :watch watch)
      ;; What only an outside observer attests ends the watch as :fired up to its lapse; from then on
      ;; it ends as :lapsed, whichever of the two commands is decided first [every-watch-lapses].
      (and (not= :core observer) (>= now (:lapses-at w)))
      (accept {:event :watch-fired :watch watch :how :lapsed})
      :else (accept {:event :watch-fired :watch watch :how :fired :observed observed}))))

;; What provision keeps of a unit's failed attempts — the backoff it waits out — is control's, like a
;; lease: the event changes nothing the log holds (`nido.core.facts`), and the store writes the
;; record to control in the transaction that answers it, so it is written by the writer alone.
(defmethod decide :keep-provision-attempts [state {:keys [unit record]}]
  (cond
    (nil? (get-in state [:units unit])) (refuse :no-such-unit :unit unit)
    (not (or (nil? record)
             (and (map? record) (#{:up :stopped :destroyed} (:want record))
                  (pos-int? (:n record)) (int? (:next-at record)))))
    (refuse :attempts-need-a-want-count-and-time :record record)
    :else (accept {:event :provision-attempts-kept :unit unit :record record})))

(defmethod evolve :provision-attempts-kept [state _]
  ;; control's: nothing the core decides from its state reads it
  state)

(defmethod decide :record-running-sources [state {:keys [sources stream]}]
  (cond
    ;; control keeps the running sources of the sources stream alone
    (or (not= sources-stream stream)
        (not (or (contains? state :running-sources) (= state empty-state))))
    (refuse :not-the-sources-stream)
    (not (and (sequential? sources) (every? #(and (string? %) (not (str/blank? %))) sources)))
    (refuse :sources-need-ids)
    :else (accept {:event :running-sources-recorded :sources (vec (sort (distinct sources)))})))

(def ^{:malli/schema :string} release-stream
  "The core's name for its own record of the release it runs: a stream outside every workstream,
   holding only `:running-release`, which the core records each time it starts. It names no
   project, so no project's read returns it."
  streams/release-stream)

(defmethod decide :record-running-release [state {:keys [release stream]}]
  (cond
    (or (not= release-stream stream)
        (not (or (contains? state :running-release) (= state empty-state))))
    (refuse :not-the-release-stream)
    (not (and (string? release) (not (str/blank? release)))) (refuse :release-needs-a-name)
    (= release (:running-release state))                     (refuse :release-unchanged)
    :else (accept {:event :running-release-recorded :release release})))

(def ^{:malli/schema :string} triggers-stream
  "The core's name for every project's triggers as the intake host loaded them: a stream outside
   every workstream, holding only `:project-triggers`, which the intake host records when a set
   changed. It names no project, so no project's read returns it."
  streams/triggers-stream)

(defn- recordable-trigger?
  "Whether `t` is a trigger as `:record-triggers` takes one: its name, whether it is enabled, and
   its cadence where a :schedule fires it."
  [{:keys [name enabled? schedule] :as t}]
  (and (map? t) (string? name) (not (str/blank? name)) (boolean? enabled?)
       (or (nil? schedule) (map? schedule))))

(defmethod decide :record-triggers [state {:keys [triggers stream]}]
  (let [held    (:project-triggers state)
        ;; a project with no triggers is recorded too: that it has none is known
        changed (when (map? triggers)
                  (into (sorted-map) (remove (fn [[p ts]] (= ts (get held p)))) triggers))]
    (cond
      (or (not= triggers-stream stream)
          (not (or (contains? state :project-triggers) (= state empty-state))))
      (refuse :not-the-triggers-stream)
      (not (and (map? triggers)
                (every? (fn [[p ts]] (and (string? p) (not (str/blank? p)) (vector? ts) (every? recordable-trigger? ts)))
                        triggers)))
      (refuse :triggers-need-a-project-and-names)
      (empty? changed) (refuse :triggers-unchanged)
      :else (apply accept (for [[p ts] changed] {:event :triggers-recorded :project p :triggers ts})))))

(defmethod decide :record-provision-outcome [state {:keys [unit attempt want outcome cwd writable session detail why-kept gave-up? session-name]}]
  (let [a {:want want}]
    (cond
      (nil? (get-in state [:units unit]))       (refuse :no-such-unit :unit unit)
      (not (#{:up :stopped :destroyed} want))   (refuse :unknown-want :want want)
      (and gave-up? (not= :failed outcome))     (refuse :only-a-failure-gives-up :outcome outcome)
      (and gave-up? (not= want (session-want state (get-in state [:units unit]))))
      (refuse :gave-up-on-a-past-want :unit unit :want want)
      (not (#{:done :failed :refused} outcome)) (refuse :unknown-outcome :outcome outcome)
      ;; Only a destroy is refused as not the session's own to remove: any other attempt that
      ;; meets the refusal reports it :failed.
      (and (= :refused outcome) (not= :destroyed (:want a)))
      (refuse :refused-is-a-destroys :unit unit :want (:want a))
      (and (= :done outcome) (= :up (:want a)) (not (string? cwd)))
      (refuse :ready-needs-a-cwd)
      ;; A session's cwd is set only by an :up that came up: one carried by any other outcome
      ;; would adopt a path the core never provisioned, or overwrite the path a refusal kept.
      (and (some? cwd) (not (and (= :done outcome) (= :up (:want a)))))
      (refuse :cwd-only-from-an-up :unit unit :want (:want a) :outcome outcome)
      ;; Writable dirs likewise, and only as absolute paths: the core never learns what they are,
      ;; so it holds them to the one shape a guard can test a path against.
      (and (some? writable) (not (and (= :done outcome) (= :up (:want a)))))
      (refuse :writable-only-from-an-up :unit unit :want (:want a) :outcome outcome)
      (and (some? writable) (not (and (sequential? writable)
                                      (every? #(and (string? %) (str/starts-with? % "/")) writable))))
      (refuse :writable-needs-absolute-paths :writable writable)
      ;; The Session an :up came up on, likewise only from an :up that came up.
      (and (some? session) (not (and (= :done outcome) (= :up (:want a)) (string? session))))
      (refuse :session-only-from-an-up :unit unit :want (:want a) :outcome outcome)
      ;; The name the session verb ran an :up under, whatever it came to: what a start that failed
      ;; is kept under.
      (and (some? session-name) (not (and (= :up want) (string? session-name) (not (str/blank? session-name)))))
      (refuse :session-name-only-from-an-up :unit unit :want want)
      :else (accept* (when (and session-name (not= session-name (get-in state [:units unit :session :name])))
                       {:event :session-named :unit unit :name session-name})
                     (cond-> {:event :provision-recorded :unit unit :want want :attempt attempt :outcome outcome}
                      cwd    (assoc :cwd cwd)
                      session (assoc :session session)
                      (seq writable) (assoc :writable (vec writable))
                      detail (assoc :detail detail)
                      (and why-kept (= :refused outcome)) (assoc :why-kept why-kept)
                      ;; A unit that comes up with no first job and none run yet has nothing to
                      ;; start it but the conductor, which wakes only on its inbox. Decided here and
                      ;; carried on the event, so a ledger recorded before the rule folds as it did.
                      ;; Once: while the conductor has yet to hear one, the same outcome again is
                      ;; nothing more to hear, and the log writes no such outcome (`nido.core.facts`).
                      ;; Nor where a watch waits for this session to be ready: it fires on this
                      ;; commit, and one coming up wakes the conductor once [retry-sets-watch].
                      (and (= :done outcome) (= :up (:want a))
                           (not (get-in state [:units unit :first-job]))
                           (not-any? #(and (= unit (:unit %)) (not (core-rebase? %))) (vals (:jobs state)))
                           (not-any? #(= {:kind :unit-ready :unit unit} (dissoc % :id)) (vals (:inbox state)))
                           (nil? (open-readiness state {:unit unit})))
                      (assoc :unit-ready? true))
                    (when gave-up? {:event :provision-gave-up :unit unit})))))

(defmethod decide :record-session-runtime [state {:keys [unit session]}]
  (cond
    (nil? (get-in state [:units unit]))       (refuse :no-such-unit :unit unit)
    (not (and (string? session) (seq session))) (refuse :session-runtime-needs-a-session :unit unit)
    :else (accept {:event :session-runtime-recorded :unit unit :session session})))

(defmethod decide :record-session-lost [state {:keys [unit]}]
  (cond
    (not= :ready (get-in state [:units unit :session :status])) (refuse :session-not-ready :unit unit)
    ;; A job running is running in it: its end is reported first, and the session is lost after.
    (some #(= :running (:status %)) (session-jobs state unit))  (refuse :job-running :unit unit)
    :else (accept {:event :session-lost :unit unit})))

(defmethod decide :retry-provision [state {:keys [unit now]}]
  (let [open (open-readiness state {:unit unit})]
    (cond
      (not= :failed (get-in state [:units unit :session :status])) (refuse :session-not-failed :unit unit)
      (not (int? now))                                             (refuse :watch-needs-the-time)
      ;; One readiness wait per unit's session, whoever set it: an open one is the wake, and the
      ;; retry sets none of its own beside it.
      ;; a stop or destroy retried: no readiness to wait for, and the session stays :failed
      (not= :up (session-want state (get-in state [:units unit])))
      (accept {:event :provision-retried :unit unit :keeps-failed? true})
      ;; Closed between phases, a job waiting on its answer still needs the session, but the closed
      ;; workstream's conductor is woken by nothing, so it holds no watch.
      (or open (:closed? state)) (accept {:event :provision-retried :unit unit})
      (>= (count (:watches state)) max-watches) (refuse :too-many-watches :max max-watches)
      :else (accept {:event :provision-retried :unit unit}
                    {:event :watch-set :watch (core-readiness-watch unit now)}))))

(declare push-unanswered? refuse-push-begun)

(defmethod decide :retract-unit-goal [state {:keys [unit]}]
  (cond
    (not= :open (get-in state [:units unit :status])) (refuse :unit-not-open :unit unit)
    (seq (active-jobs state unit))                   (refuse :unit-has-active-job :unit unit)
    (and (push-unanswered? state) (= unit (get-in state [:queued-landing :unit]))) (refuse-push-begun state)
    :else (accept {:event :unit-goal-retracted :unit unit})))

(def ^{:malli/schema :string} nido-cli
  "How a turn the core runs calls nido: the `nido` command every image of nido's runtime carries —
   `nido <verb> [args]` runs the release the container runs (its /opt/nido/src bb.edn) from the
   working directory, under the home its environment names. A verb follows it without its
   `nido:`. A checkout of nido elsewhere may be stale, or absent, so a lever printed with one would
   run code the clutch does not."
  "nido")

(def ^{:malli/schema :string} rebase-verb
  "nido's seat verb a unit rebases onto its workstream's noted main with, as a job runs it."
  (str nido-cli " workstream:rebase"))

(def ^:private read-only-preamble
  (str "nido's recipe runs on this workstream and its design is not cleared, so this job may not "
       "change code: its file-editing tools are refused in its working copy, and it must not change files there any other way. Explore, "
       "and write what the recipe owes — the design (/design), converged until it clears — through nido's verbs; "
       "a product question is a design question, to ask now rather than after building. "
       "nido's rebase verb (`" rebase-verb "`) is allowed: a unit owing a rebase onto a moved main "
       "is rebased by a job started as that rebase, which may resolve the conflicts it leaves."))

(def ^:private held-rebase-preamble
  (str "nido's recipe runs on this workstream and its design is not cleared, but this job is the unit's "
       "owed rebase onto its project's moved main: it may run nido's rebase verb (`" rebase-verb "`) and "
       "resolve the conflicts the rebase leaves, in whichever paths the arc touches — resolving reconciles "
       "what is already written with the new main and authors no new design. It changes nothing else: "
       "no building, no new design."))

(defn- writable-preamble
  "What a held job is told of the dirs it may still edit: the declaration is the design's own half,
   so writing it is the recipe's work and not a change to code."
  [writable]
  (str "The one exception is the project's declared design: you may edit files under "
       (str/join ", " writable)
       " — the design's own half, which /design has you change — and must keep it loading."))

(defn- opened
  "Job `job`'s opening event `e` stamped at the writer's `now`, with what it requests and how long
   it may run — and, when it requests nothing, the event admitting it in the same commit, since
   nothing can starve it. Unstamped (a command decided without a clock) it opens as a job did
   before Jobs were admitted."
  [state e now position]
  (if-not now
    [e]
    (let [{:keys [requests] :as o} (job-opening state e)]
      (cond-> [(cond-> (merge e o {:at now})
                 ;; the position its commit takes: its place in the order Jobs were opened, which
                 ;; two openings in one millisecond share no clock to tell apart
                 position (assoc :position position))]
        (empty? requests) (conj {:event :job-admitted :job (:job e) :at now})))))

(declare start-landing-step)

(defmethod decide :start-job [state {:keys [job unit spec hears rebase? now job-recorded? landing position]}]
  (cond
    (:closed? state)                       (refuse :workstream-closed)
    (contains? (:jobs state) job)        (refuse :job-exists :job job)
    ;; a Job by this id settled and was retired: its id stays its own (`:job-recorded?`)
    job-recorded?                          (refuse :job-exists :job job)
    (not (spec-admitted? spec))
    (refuse :job-needs-instructions)
    ;; a landing Job is started only as the step its queued change is at
    (or landing (and unit (landing-job? {:unit unit :spec spec})))
    (start-landing-step state {:job job :unit unit :spec spec :step landing :now now :position position})
    ;; Any other command Job runs only in a UnitOfWork, which admits no hold: a cancelled command
    ;; Job's report is kept there, where a held unit's turn reports nothing that is kept
    ;; [workstream-command-job-is-a-landing-step] [held-job-report-is-discarded]. The core's own
    ;; rebase is the exception: a hold leaves it running [hold-leaves-a-running-core-rebase], so no
    ;; hold cancels it. A spec marked as one but naming no unit rebases nothing, and is no exception.
    (and (command-spec? spec) (not (core-rebase? {:unit unit :spec spec})) (not (:unit-of-work state)))
    (refuse :command-job-needs-a-unit-of-work)
    (nil? unit)
    (cond
      (some #(= :running (:status %)) (active-jobs state nil)) (refuse :conductor-job-running)
      (not-every? (:inbox state) hears) (refuse :not-in-inbox :items (vec (remove (:inbox state) hears)))
      :else (apply accept (opened state {:event :job-started :job job :unit nil :spec spec :hears (vec (distinct hears))} now position)))
    (seq hears)                            (refuse :only-the-conductor-hears)
    ;; The core's rebase: judged by what is due in this state alone, never by whoever submitted it,
    ;; and on every stream: no other branch opens one [core-rebase-is-onto-the-newest-main].
    (core-rebase-spec? spec)
    (let [due (when now (first (filter #(= unit (:unit %)) (core-rebases-due state now))))]
      (cond
        (nil? now)                               (refuse :rebase-needs-a-clock)
        (nil? due)                               (refuse :no-rebase-due :unit unit)
        ;; one rebase of the core's per unit: one waiting to be admitted again is still its try
        (some core-rebase? (session-jobs state unit))
        (refuse :unit-is-rebasing :unit unit)
        (not= (:onto due) (:rebase-onto spec))   (refuse :not-the-noted-main :onto (:rebase-onto spec) :noted (:onto due))
        :else (apply accept (opened state {:event :job-started :job job :unit unit
                                           ;; a :read-only? the command gave stands but under code-held,
                                           ;; as on any other job [code-held-admits-the-rebase]
                                           :spec (assoc (select-keys spec (cond-> [:executor :job-type :argv :rebase-onto]
                                                                            (not (code-held state)) (conj :read-only?)))
                                                        :cwd (get-in state [:units unit :session :cwd]))}
                                    now position))))
    ;; A UnitOfWork's command Job runs its argv where its spec says, needing no session: no
    ;; session's cwd replaces its own, and no recipe holds code on a stream with no ledger.
    (and (:unit-of-work state) (command-spec? spec))
    (if-let [why (unit-blocker state unit)]
      (refuse why :unit unit)
      (apply accept (opened state {:event :job-started :job job :unit unit :spec spec} now position)))
    (and (first-job? state unit job) (owes-rebase? state unit))
    (refuse :unit-owes-a-rebase :unit unit)
    :else
    (if-let [why (or (unit-blocker state unit (when (and rebase? (owes-rebase? state unit))
                                                (waiting-first-job state unit)))
                     ;; [unit-job-not-started-without-a-ready-session]; unit-blocker refuses the rest
                     (when-not (= :ready (get-in state [:units unit :session :status])) :session-not-ready))]
      (refuse why :unit unit)
      ;; A unit job works in its unit's session, whatever the command said — and changes no code
      ;; while the recipe holds it (`code-held`), whatever the command said either.
      ;; ...save the job the command marks as the rebase of a unit owing one: resolving the
      ;; rebase's conflicts reconciles what is written with the new main and authors no design.
      ;; That held rebase job is the only one a :read-only? the command gave is dropped from;
      ;; every other job keeps it [code-held-admits-the-rebase].
      (let [writable (seq (get-in state [:units unit :session :writable]))
            rebase   (when rebase? (first (filter #(= unit (:unit %)) (rebases-owed state))))
            held     (code-held state)]
        (apply accept
         (opened state
                {:event :job-started :job job :unit unit
                 :spec (cond-> (-> (assoc spec :cwd (get-in state [:units unit :session :cwd]))
                                   ;; never the command's to widen: the session's :up alone says it
                                   (dissoc :writable :rebase-onto))
                         rebase
                         (assoc :rebase-onto (:onto rebase))
                         (and held rebase)
                         (-> (dissoc :read-only?)
                             (assoc :instructions (str held-rebase-preamble "\n\n" (:instructions spec))))
                         (and held (not rebase))
                         (assoc :read-only? true
                                :instructions (str read-only-preamble
                                                   (when writable (str " " (writable-preamble writable)))
                                                   "\n\n" (:instructions spec)))
                         (and held (not rebase) writable)
                         (assoc :writable (vec writable)))}
                now position))))))

(defn- metered
  "`decision` with the meter of the Attempt its command reports the end of: what `measured` names
   of it, the conversation its executor recorded where the command names none. An Attempt's meter
   is a fact of its end whatever the Job's state, so it is kept on a Job already ended too — one
   its owner's end cancelled, whose Attempt the reaper ended, refuses the outcome and keeps the
   meter — once per Attempt."
  [decision state {:keys [job attempt measured now]}]
  (let [t (get-in state [:jobs job])
        n (or (some #(when (= job (:job %)) (:attempt %)) (:events decision)) attempt (:attempt t))
        conversation (or (:conversation measured) (get-in t [:launch :executor-state :conversation]))
        meter (cond-> {:event :attempt-metered :job job :attempt n
                       :tokens (or (:tokens measured) {}) :usage (or (:usage measured) {})}
                conversation (assoc :conversation (str conversation))
                now          (assoc :at now))]
    (cond
      (not (and (map? measured) (int? n)))     decision
      ;; a Job its stream no longer holds — a settled client Job retired since — has its row: the
      ;; meter amends it. Once per Attempt still, since every report of an Attempt's end is keyed
      ;; by its Attempt, so a second is the first repeated.
      (nil? t)                                 (if attempt (accept meter) decision)
      (:events decision)                       (update decision :events conj meter)
      (and (terminal-machine? t) (nil? (get-in t [:meters n])))
      (accept meter)
      :else                                    decision)))

(declare record-outcome ledger-event)

(defn- rebased-by-the-core
  "`decision` with the one :rebased entry a core rebase Job that ended :rebased appends, saying the
   core made the rebase and nothing was checked after it [core-rebase-recorded-as-unchecked]."
  [decision state {:keys [job now]}]
  (let [t     (get-in state [:jobs job])
        ended (first (filter #(= :job-ended (:event %)) (:events decision)))
        {:keys [outcome onto from]} (when (and ended (core-rebase? t))
                                      (rebase-outcome state t (:output ended) (:detail ended)))
        from  (or (get-in state [:units (:unit t) :base]) from)]
    (cond-> decision
      (= :rebased outcome)
      (update :events conj
              {:event :rebase-recorded :unit (:unit t) :onto onto}
              ;; who made it is on the row too, which the log keeps where it keeps no content
              (-> (ledger-event state (str (java.time.Instant/ofEpochMilli (or now 0)))
                                (cond-> {:format :rebased :unit (:unit t) :onto onto :by :core :checked? false}
                                  from (assoc :from from)))
                  (update :row assoc :unit (:unit t) :by :core))))))

(defmethod decide :record-outcome [state command]
  (-> (record-outcome state command)
      (rebased-by-the-core state command)
      (metered state command)))

(defn- record-outcome [state {:keys [job attempt outcome call detail actions-unknown? launched output exit now]}]
  (let [t (get-in state [:jobs job])]
    (cond
      (nil? t)                             (refuse :no-such-job :job job)
      ;; A store-cancelled job's Attempt that has exited is recorded as exited, which clears a stuck
      ;; report and refuses a later one, whichever arrives first; its outcome is discarded, so the
      ;; job stays cancelled. A command Job's report is kept, unless a takeover cancelled it: nothing
      ;; a held unit's turn reports is [held-job-report-is-discarded].
      (and (not= :running (:status t)) (attempt-awaited? t) (or (nil? attempt) (= attempt (:attempt t))))
      (accept (cond-> {:event :attempt-exited :job job :attempt (:attempt t)}
                (and (command-spec? (:spec t)) (map? output) (not= :takeover (:ended-by t)))
                (assoc :output output)))
      ;; A report from a job a takeover cancelled, or any job no longer running, is discarded.
      (not= :running (:status t))          (refuse :job-not-running :job job :status (:status t))
      ;; So is one from an earlier Attempt of a job since resumed. A report that names no Attempt
      ;; is taken as the current Attempt's.
      (and attempt (not= attempt (:attempt t)))        (refuse :stale-attempt :job job :attempt attempt :current (:attempt t))
      ;; A UnitOfWork has nobody to ask: its job is offered no ask tool, and one that asks anyway failed.
      ;; Nor has a client Job: its opener awaits an answer, not a question.
      (and (client-job? t) (= outcome :asked))
      (refuse :client-job-cannot-ask :job job)
      (and (:unit-of-work state) (= outcome :asked))
      (accept (cond-> {:event :job-ended :job job :outcome :failed :detail {:reason :asked-without-a-workstream}}
                now (assoc :at now)))
      (and (= outcome :asked) (not (:id call)))
      (refuse :ask-needs-a-call)
      ;; An ask whose question breaks the form never reaches the person: the job that wrote it
      ;; failed, with what was wrong, for its conductor to hear.
      (and (= outcome :asked) (seq (ask-problems call)))
      (accept (cond-> {:event :job-ended :job job :outcome :failed
                       :detail {:reason :ask-malformed :problems (ask-problems call)}}
                now (assoc :at now)))
      ;; Nobody answers on a workstream closed for good: a job that asks once it is ends there, what
      ;; it asked kept in its outcome. One closed between phases still has the person's ear.
      (and (= outcome :asked) (:closed? state) (not= :between-phases (:closed-as state)))
      (accept (cond-> {:event :job-ended :job job :outcome :cancelled
                       :detail {:reason :asked-on-a-closed-workstream :asked call}}
                now (assoc :at now)))
      (= outcome :asked)
      (accept (cond-> {:event :job-asked :job job :call call} now (assoc :at now)))
      ;; A Dispose Attempt the host refused resources to ends that Attempt, not its Job: the Job
      ;; waits out the backoff for its next one [an-exhausted-conductor-backs-off].
      (and (= :failed outcome) (conductor-job? t) (exhausted? detail))
      (accept (cond-> {:event :job-exhausted :job job :detail detail} now (assoc :at now)))
      (job-ended-statuses outcome)
      (let [ended (cond-> {:event :job-ended :job job :outcome outcome}
                    now              (assoc :at now)
                    detail           (assoc :detail detail)
                    actions-unknown? (assoc :actions-unknown? true)
                    ;; the launcher's Outcome and the typed output, which only a client Job's
                    ;; opener records: the core's own executor reports the outcome's word alone —
                    ;; but for a clock that ran out, whose Outcome Aborts the Job [one-job-machine]
                    (and launched (or (client-job? t) (= :clock (:ended launched)))) (assoc :launched launched)
                    (and (client-job? t) launched (= :completed outcome)) (assoc :output output)
                    ;; a command Job's report, read off what its command printed, is kept whatever
                    ;; its Attempt ended as: a failed run's report says what it was about
                    (and (command-spec? (:spec t)) (map? output)) (assoc :output output)
                    ;; how a service Job's process was seen to end, which no launcher awaited:
                    ;; {:code n}, or {:unrecorded true} for one gone with no exit written
                    (and (client-job? t) (map? exit)) (assoc :exit exit))]
        (accept ended))
      :else                                (refuse :unknown-outcome :outcome outcome))))

(defmethod decide :record-attempt [state {:keys [job attempt enclosure bound executor-state now]}]
  (let [t (get-in state [:jobs job])]
    (cond
      (nil? t)                              (refuse :no-such-job :job job)
      (nil? now)                            (refuse :record-needs-a-clock)
      (not= :running (:status t))           (refuse :job-not-running :job job :status (:status t))
      (not (attempt-awaited? t))            (refuse :job-not-admitted :job job)
      (not= attempt (:attempt t))           (refuse :stale-attempt :job job :attempt attempt :current (:attempt t))
      (attempt-recorded? t)                 (refuse :attempt-recorded :job job :attempt attempt)
      ;; An unknown recorded on its unit since it was admitted holds it as one would have held its
      ;; admission: nothing on the unit starts until its conductor settles it
      ;; [effects-recorded-before-attempted-conductor-settles].
      (seq (get-in state [:units (:unit t) :unknowns])) (refuse :unit-has-unknowns :unit (:unit t))
      (not (and (string? enclosure) (seq enclosure)))   (refuse :attempt-needs-an-enclosure)
      (not (or (map? (:launcher bound)) (string? (:session bound)))) (refuse :attempt-needs-a-binding)
      :else (accept (cond-> {:event :attempt-recorded :job job :attempt attempt :enclosure enclosure
                             :bound bound :at now}
                      executor-state (assoc :executor-state executor-state))))))

(defmethod decide :record-stuck [state {:keys [job attempt reason]}]
  (let [t (get-in state [:jobs job])]
    (cond
      (nil? t)                       (refuse :no-such-job :job job)
      ;; An Attempt the store cancelled is ended by the runner after its job reads cancelled.
      (not (attempt-awaited? t))
      (refuse :job-not-running :job job :status (:status t))
      (and attempt (not= attempt (:attempt t)))  (refuse :stale-attempt :job job :attempt attempt :current (:attempt t))
      (stuck? t)                     (refuse :already-stuck :job job :attempt (:attempt t))
      :else (accept {:event :attempt-stuck :job job :attempt (:attempt t) :reason reason}))))

(defn- resumed
  "Job `t` resumed at `now`, admitted in the same commit when it requests nothing."
  [t now]
  (cond-> [(cond-> {:event :job-resumed :job (:id t)} now (assoc :at now))]
    (and now (:machine t) (empty? (get-in t [:machine :requests])))
    (conj {:event :job-admitted :job (:id t) :at now})))

(defmethod decide :resume-job [state {:keys [job now]}]
  (let [t (get-in state [:jobs job])]
    (cond
      (not= :resolved (:status t))  (refuse :job-not-resolved :job job)
      (conductor-job? t)
      (if (some #(= :running (:status %)) (active-jobs state nil))
        (refuse :conductor-job-running)
        (apply accept (resumed t now)))
      (get-in state [:units (:unit t) :held?])        (refuse :unit-held :unit (:unit t))
      (concerns-open-ask? state (:unit t))            (refuse :unit-has-open-operator-ask :unit (:unit t))
      (seq (get-in state [:units (:unit t) :unknowns])) (refuse :unit-has-unknowns :unit (:unit t))
      ;; [unit-job-not-started-while-held] [unit-job-not-started-with-unknowns]
      ;; [unit-job-not-started-while-a-question-concerns-it] [unit-job-not-started-without-a-ready-session]
      ;; A unit job works in its unit's session, as `:start-job` requires: a session lost while the
      ;; job waited on its ask (a host boot) is brought up again first, and the resume offered
      ;; again then.
      (not= :ready (get-in state [:units (:unit t) :session :status]))
      (refuse :session-not-ready :unit (:unit t))
      :else (apply accept (resumed t now)))))

(defn- waiting-job
  "Job `job` of `state` while it waits to be admitted, or the refusal saying why it does not."
  [state job]
  (let [t (get-in state [:jobs job])]
    (cond
      (nil? t)                                  [nil (refuse :no-such-job :job job)]
      (nil? (:machine t))                       [nil (refuse :job-not-admissible :job job)]
      (not (#{:pending :starved} (get-in t [:machine :state])))
      [nil (refuse :job-not-waiting :job job :state (get-in t [:machine :state]))]
      :else [t nil])))

(defmethod decide :admit-job [state {:keys [job now]}]
  (let [[_ why] (waiting-job state job)]
    (cond why        why
          (nil? now) (refuse :admission-needs-a-clock)
          (and (conductor-job? (get-in state [:jobs job]))
               (some-> (:conductor-retry-at state) (> now)))
          (refuse :conductor-backing-off :job job :until (:conductor-retry-at state))
          ;; nothing proceeds on a unit until what an earlier run of it did is settled
          ;; [effects-recorded-before-attempted-conductor-settles]
          (seq (get-in state [:units (get-in state [:jobs job :unit]) :unknowns]))
          (refuse :unit-has-unknowns :unit (get-in state [:jobs job :unit]))
          (admission-bar state (get-in state [:jobs job]) now)
          (refuse (admission-bar state (get-in state [:jobs job]) now) :job job)
          ;; the core's rebase is admitted again only while it is still due, onto the main it was
          ;; opened onto, in the state this commits on [core-rebase-admitted-only-when-due]
          (core-rebase? (get-in state [:jobs job]))
          (let [t   (get-in state [:jobs job])
                due (first (filter #(= (:unit t) (:unit %)) (core-rebases-due state now)))]
            (cond (nil? due)                                   (refuse :no-rebase-due :job job :unit (:unit t))
                  (not= (:onto due) (get-in t [:spec :rebase-onto])) (refuse :not-the-noted-main :job job :noted (:onto due))
                  :else (accept {:event :job-admitted :job job :at now})))
          :else      (accept {:event :job-admitted :job job :at now}))))

(defmethod decide :starve-job [state {:keys [job now]}]
  (let [[t why] (waiting-job state job)]
    (cond why                                       why
          (nil? now)                                (refuse :admission-needs-a-clock)
          (= :starved (get-in t [:machine :state])) (refuse :job-already-starved :job job)
          :else (accept {:event :job-starved :job job :at now}))))

(defmethod decide :unadmit-job [state {:keys [job now]}]
  ;; Only an admission whose Attempt has no record: once its record is committed a process of it
  ;; may have started, and its lease is the kernel's to hold [held-is-read-off-the-kernel].
  (let [t (get-in state [:jobs job])]
    (cond
      (nil? t)                                    (refuse :no-such-job :job job)
      (nil? now)                                  (refuse :unadmission-needs-a-clock)
      (nil? (:machine t))                         (refuse :job-not-admissible :job job)
      (not= :running (:status t))                 (refuse :job-not-running :job job :status (:status t))
      (not= :running (get-in t [:machine :state])) (refuse :job-not-admitted :job job
                                                          :state (get-in t [:machine :state]))
      (not (attempt-awaited? t))                  (refuse :job-not-admitted :job job)
      (attempt-recorded? t)                       (refuse :attempt-already-recorded :job job :attempt (:attempt t))
      :else (accept {:event :job-unadmitted :job job :at now}))))

(defmethod decide :expire-job [state {:keys [job clock why now]}]
  (let [t (get-in state [:jobs job])]
    (cond
      (nil? t)                         (refuse :no-such-job :job job)
      (nil? now)                       (refuse :expiry-needs-a-clock)
      (not (#{:running :asked :resolved} (:status t))) (refuse :job-not-running :job job :status (:status t))
      ;; the machine's gate refused what a waiting Job requests, for good
      (= :never-fits clock)
      (if-let [no (second (waiting-job state job))]
        no
        (accept {:event :job-expired :job job :clock clock :why why :at now}))
      (not= clock (some-> (:machine t) (job/expired now))) (refuse :clock-not-run-out :job job :clock clock)
      :else (accept {:event :job-expired :job job :clock clock :at now}))))

(def ^:private owner-kinds
  "The Owners a client Job may be opened under on a stream: a Job of it, or the stream itself — a
   workstream, a UnitOfWork, a Session (`:open-session`), whose service Jobs it owns, or its
   clutch's operator (`:open-operator`), which owns the Jobs a person's verb run in no Job opens."
  #{:job :workstream :unit-of-work :session :operator})

(def ^:private service-lifetime
  "A session service Job's Timeouts: no clock — it runs until its Session goes down or its
   process ends."
  {:until :session-down})

(defn- memory-request-of
  "The machine-scope memory Request a Job makes: `memory-request`, naming `cap` — the memory cap of
   the Enclosure its opener will start it in, in bytes — where its opener named one, which the
   machine's gate requests for a kind it holds no measurement of [request-is-the-kinds-peak]; and
   the bytes `declared`, marked :declared? and taken as they are, where its opener said what it
   takes: a CI Job, whose containers are no Enclosure's."
  [cap declared]
  (cond-> memory-request
    (pos-int? cap)      (assoc :cap-bytes cap)
    (pos-int? declared) (assoc :amount declared :declared? true)))

(defmethod decide :open-job [state {:keys [job type owner spec budget-ms review now stream launcher cpu memory-cap memory job-recorded? position]}]
  (let [parent (when (= :job (:kind owner)) (get-in state [:jobs (:id owner)]))]
    (cond
      (nil? now)                                (refuse :open-needs-a-clock)
      (not (and (string? job) (seq job)))       (refuse :job-needs-an-id)
      (contains? (:jobs state) job)             (refuse :job-exists :job job)
      ;; a Job by this id settled and was retired: its row, and any late report of it, name it by
      ;; this id, so the id is never another's (`:job-recorded?`, the writer's word)
      job-recorded?                             (refuse :job-exists :job job)
      (not (keyword? type))                     (refuse :job-needs-a-type)
      (not (and (owner-kinds (:kind owner)) (string? (:id owner)))) (refuse :owner-not-held :owner owner)
      (and (not= :session (:kind owner)) (not (and (int? budget-ms) (pos? budget-ms))))
      (refuse :job-needs-a-budget)
      (and (= :session (:kind owner)) (some? budget-ms)) (refuse :service-job-has-no-budget)
      (and (= :job (:kind owner)) (nil? parent)) (refuse :no-such-owner :owner owner)
      (and parent (not (active-statuses (:status parent)))) (refuse :owner-ended :owner owner)
      ;; A stream Owner is durable only once its stream is: a workstream its identity committed,
      ;; a UnitOfWork its start — and it is the stream the Job is opened on, never another.
      (and (= :workstream (:kind owner))
           (or (:unit-of-work state) (not (:identity state))
               (and (string? stream) (not= (:id owner) stream))))
      (refuse :owner-not-held :owner owner)
      (and (= :unit-of-work (:kind owner))
           (or (not (:unit-of-work state)) (and (string? stream) (not= (:id owner) stream))))
      (refuse :owner-not-held :owner owner)
      (and (= :session (:kind owner)) (not= (:id owner) (get-in state [:session-stream :id])))
      (refuse :owner-not-held :owner owner)
      (and (:session-stream state) (not= :session (:kind owner))) (refuse :owner-not-held :owner owner)
      (and (= :operator (:kind owner)) (not= (:id owner) (get-in state [:operator-stream :id])))
      (refuse :owner-not-held :owner owner)
      (and (:operator-stream state) (not (#{:operator :job} (:kind owner)))) (refuse :owner-not-held :owner owner)
      (:closed? state)                          (refuse :workstream-closed)
      ;; a workstream's command Job is its queued landing's step alone, which `:start-job` starts
      ;; [workstream-command-job-is-a-landing-step]; what a client opens here it runs itself
      (and (command-spec? spec)
           (not (or (:unit-of-work state) (:session-stream state) (:operator-stream state))))
      (refuse :command-job-needs-a-unit-of-work)
      ;; a service Job requests nothing, so a type that takes an exclusive is never one
      (and (= :session (:kind owner)) (type-exclusives type)) (refuse :service-job-takes-no-exclusive :type type)
      ;; A session service Job: owned by its Session, budgetless, requesting nothing, so admitted
      ;; in the commit that opens it — its program is started where it is handed.
      (= :session (:kind owner))
      (accept {:event :job-opened :job job :type type :owner owner :spec spec :at now
               :requests [] :timeouts service-lifetime}
              {:event :job-admitted :job job :at now})
      :else
      (let [requests (into [(memory-request-of memory-cap memory) (cpu-request-of type cpu)]
                           (map (fn [r] {:resource r :amount 1})) (get type-exclusives type))]
        ;; Its :budget is its own — no clock of its opener's cuts it; a Job owned by another is
        ;; ended when that one ends (`owner-ended-events`).
        (accept (cond-> {:event :job-opened :job job :type type :owner owner :spec spec :at now
                         :requests requests :timeouts {:budget budget-ms}}
                  ;; a review loop's Job names the loop, round, role and attempt it is, as its
                  ;; opener knows them — what its AccountingRow is attributed by
                  (map? review) (assoc :review (select-keys review [:loop :round :role :attempt]))
                  ;; the process that opened it and awaits it, which the reaper reads until an
                  ;; Attempt's record binds a Launcher of its own
                  (map? launcher) (assoc :launcher (select-keys launcher [:host :pid :process-started :start-ticks]))
                  ;; the position its commit takes: its place in the order Jobs were opened
                  position (assoc :position position)))))))

(defn- unit-call-for-buffer
  "The refusal that keeps the conductor from disposing of `job-id`'s call itself, or nil."
  [state job-id]
  (let [t (get-in state [:jobs job-id])]
    (cond
      (not= :asked (:status t))  (refuse :job-not-asked :job job-id)
      (conductor-job? t)        (refuse :conductor-ask-goes-to-the-person :job job-id)
      (binding-ask state job-id) (refuse :call-bound-by-operator-ask :job job-id))))

(defmethod decide :answer-call [state {:keys [job answer]}]
  (or (unit-call-for-buffer state job)
      (accept {:event :call-answered :job job :answer answer})))

(defmethod decide :return-call [state {:keys [job instructions]}]
  (or (unit-call-for-buffer state job)
      (accept {:event :call-returned :job job :instructions instructions})))

(defmethod decide :raise-operator-ask [state {:keys [ask binds concerns content now]}]
  (let [jobs (map #(get-in state [:jobs %]) binds)
        ;; A conductor's own call, and between phases a unit's, is raised by a rule: no conductor
        ;; writes it into a decision, so it is put to the person as it was asked. Its question
        ;; alone is held to its form, and one that offers no options is answered in words.
        problems (if (or (some conductor-job? jobs)
                         (and (:closed? state) (= :between-phases (:closed-as state))))
                   (question-problems content)
                   (decision-problems content))]
    (cond
      (contains? (:operator-asks state) ask)        (refuse :ask-exists :ask ask)
      (empty? binds)                                (refuse :ask-binds-no-call)
      (not (every? #(= :asked (:status %)) jobs))  (refuse :binds-a-job-not-asked)
      (some #(binding-ask state %) binds)           (refuse :call-already-bound)
      (and (some conductor-job? jobs) (> (count binds) 1))
      (refuse :conductor-ask-binds-only-its-own-call)
      (and concerns (not= :open (get-in state [:units concerns :status])))
      (refuse :concerns-no-open-unit :unit concerns)
      (seq problems)
      (refuse :ask-not-decision-ready :problems problems)
      :else (accept (cond-> {:event :operator-ask-raised :ask ask :binds (vec binds)
                             :concerns concerns :content content}
                      now (assoc :at now))))))

(declare push-unanswered? refuse-push-begun withdrawal settled-by-close)

(defn- leaves-the-queue
  "What closing the question of an interrupted landing without asking for it again does: the change
   leaves the queue and the grant it was queued under is spent with it."
  [state now]
  (concat (withdrawal state now)
          (when (contains? (:grants state) :merge) [{:event :grant-spent :grant :merge}])))

(defn- stop-only-the-person-settles
  "The refusal of a command by anyone but the person that would close the stop ask `ask`, or nil:
   closing it lifts the conductor's stop, which only the person's own act does. A close of the
   workstream withdraws it by its own events (`settled-by-close`)."
  [state ask by]
  (when (and (machine-ask? (get-in state [:operator-asks ask])) (not= :person by))
    (refuse :stop-is-the-persons-to-settle :ask ask)))

(defmethod decide :answer-operator-ask [state {:keys [ask answer by now]}]
  (let [a        (get-in state [:operator-asks ask])
        landing? (= :landing-interrupted (:kind a))
        again?   (chose-landing-again? state ask answer)
        answered (cond-> {:event :operator-ask-answered :ask ask :answer answer}
                   (= :person by) (assoc :by :person))]
    (cond
      (not= :open (:status a))                              (refuse :ask-not-open :ask ask)
      (not landing?)                                        (or (stop-only-the-person-settles state ask by)
                                                                (accept answered))
      again?                                                (accept answered {:event :landing-requeued
                                                                              :unit (:concerns a)})
      (push-unanswered? state)                              (refuse-push-begun state)
      :else (apply accept answered (leaves-the-queue state now)))))

(defmethod decide :withdraw-operator-ask [state {:keys [ask reason by now]}]
  (let [a         (get-in state [:operator-asks ask])
        landing?  (= :landing-interrupted (:kind a))
        withdrawn (cond-> {:event :operator-ask-withdrawn :ask ask :reason reason}
                    (= :person by) (assoc :by :person))]
    (cond
      (not= :open (:status a))                    (refuse :ask-not-open :ask ask)
      (nil? reason)                               (refuse :withdrawal-needs-a-reason)
      (not landing?)                              (or (stop-only-the-person-settles state ask by)
                                                      (accept withdrawn))
      (push-unanswered? state)                    (refuse-push-begun state)
      :else (apply accept withdrawn (leaves-the-queue state now)))))

(defmethod decide :raise-conductor-stop [state {:keys [ask content]}]
  (cond
    (:conductor-stopped? state)               (refuse :conductor-already-stopped)
    (contains? (:operator-asks state) ask)    (refuse :ask-exists :ask ask)
    (seq (decision-problems content))
    (refuse :ask-not-decision-ready :problems (decision-problems content))
    :else (accept {:event :conductor-stop-raised :ask ask :content content})))

(defn- pushes-main?
  "Whether the recipe the workstream is bound to lands by pushing main."
  [state]
  (= :push-main (get-in state [:binding :landing])))

(declare unmerged-predecessors ledger-event)

(defn- landing-next
  "The open unit whose change the workstream lands next: one its landing order puts after no
   unmerged unit, the earliest opened among several. Nil when none is open."
  [state]
  (->> (vals (:units state))
       (filter #(and (= :open (:status %)) (empty? (unmerged-predecessors state (:id %)))))
       (sort-by (juxt #(:opened % 0) :id))
       first :id))

(defn- queued-by-land
  "The event a Land that pushes main queues its change by, at log position `position`, or nil where
   there is no such change."
  [state position now]
  (when-let [unit (and (pushes-main? state) (nil? (:queued-landing state)) (landing-next state))]
    (cond-> {:event :landing-queued :unit unit :place (or position 0)} now (assoc :at now))))

(defn- push-unanswered?
  "Whether a push of the queued change was admitted and nobody has said yet what origin answered."
  [state]
  (some? (get-in state [:queued-landing :pushing])))

(defn- refuse-push-begun [state]
  (refuse :push-begun :unit (get-in state [:queued-landing :unit])
          :commit (get-in state [:queued-landing :pushing])))

(defn- withdrawal
  "The event taking the queued change out of the queue at `now`, when one is queued."
  [state now]
  (when-let [q (:queued-landing state)]
    [(cond-> {:event :landing-withdrawn :unit (:unit q)} now (assoc :at now))]))

(defmethod decide :give-grant [state {:keys [grant by position now]}]
  (cond
    (not (keyword? grant))                 (refuse :grant-needs-a-kind)
    (contains? (:grants state) grant)      (refuse :already-granted :grant grant)
    :else (accept* (when (= :merge grant) (queued-by-land state position now))
                   (cond-> {:event :grant-given :grant grant :by by} position (assoc :position position)))))

(defmethod decide :spend-grant [state {:keys [grant by now]}]
  (cond
    (not (contains? (:grants state) grant))              (refuse :not-granted :grant grant)
    ;; One naming its giver spends no other's: what it read may have been replaced since.
    (and by (not= by (get-in state [:grants grant :by])))
    (refuse :granted-by-another :grant grant :by (get-in state [:grants grant :by]))
    (and (= :merge grant) (push-unanswered? state))      (refuse-push-begun state)
    :else (apply accept (concat (when (= :merge grant) (withdrawal state now))
                                [{:event :grant-spent :grant grant}]))))

;; ── deciding the landing queue ───────────────────────────────────────────────

(defn- landing-entry
  "The :entry-appended event keeping how one landing attempt ended, `outcome`, on the ledger, with
   the step it ended at, the time each part of it took and, for a queued change's, the landing Job
   `job` it ran as — what the core's AccountingRow of the time it held the lane names. A landing may
   be recorded by a later attempt than the one that pushed it, so where main is known to have taken a
   queued change's push before this, its :ms says how long before, :since-taken, and, where an
   upgrade has already paid for it, how long before that was, :since-paid."
  [state now unit during job {:keys [outcome commit flaky cause words ms]}]
  (let [queued? (and now (= :landed outcome) (= unit (get-in state [:queued-landing :unit])))
        joined? (and queued? commit (= commit (:joined-push state)))
        taken   (when joined? (:joined-at state))
        paid    (when joined? (:joined-paid-at state))]
    (ledger-event state (str (java.time.Instant/ofEpochMilli (or now 0)))
                  (cond-> {:format :landing
                           :step   (case outcome :landed :landed :needs-work :refused :interrupted :interrupted)
                           :during during
                           :ms (cond-> ms
                                 ;; from the Land that queued it to main holding it, waits and attempts included
                                 (and queued? (:land-at state)) (assoc :since-land (- (or taken now) (:land-at state)))
                                 taken (assoc :since-taken (- now taken))
                                 paid  (assoc :since-paid (- now paid)))}
                    unit   (assoc :unit unit)
                    job    (assoc :job job)
                    commit (assoc :commit commit :flaky flaky)
                    ;; a refusal carries its own words (`landing/outcome?` admits none blank); only an
                    ;; interruption that said nothing is named by its cause
                    cause  (assoc :cause cause :words (if (and (not= :needs-work outcome) (str/blank? words))
                                                        (name cause) words))))))

(defn- landing-question
  "The event asking the person about a change whose landing was interrupted too often, or which the
   machine can never run (`:cause` :never-fits, whose `:words` hold what it asks and what there is):
   once for each time, so a change that comes to it again is asked about again."
  [state unit {:keys [cause words]}]
  (let [never? (= :never-fits cause)
        n (inc (count (filter #(= :landing-interrupted (:kind %)) (vals (:operator-asks state)))))]
    {:event :landing-ask-raised :ask (str "landing interrupted " unit " " n) :unit unit
     :content {:question (if never?
                           "This landing needs more of the machine than it will ever have. Try it again?"
                           "This landing keeps being interrupted. Try it again?")
               :explored (if never?
                           (str "Nothing was found wrong with the change: its landing was not started, and trying again changes nothing until this does. "
                                words)
                           (str "Nothing was found wrong with the change: " (policy/of [:landing :max-interruptions])
                                " attempts in a row ended before they could say whether it lands. The last one: "
                                words))
               :options [{:option landing-again
                          :consequence "It keeps its place in the queue and is tried from the start."}
                         {:option landing-sent-back
                          :consequence "It leaves the queue and your Land is taken back; the conductor hears so."}]
               :recommendation "Try again once what interrupted it is out of the way."}}))

(defn- ending-events
  "The events of the queued change of `unit` ending a step as `outcome` at `now`, in landing Job `job`."
  [state unit job outcome now]
  (let [q     (:queued-landing state)
        after (landing/transition q {:event :ended :outcome outcome :at (or now 0)})]
    (if-let [why (:refused after)]
      [nil why]
      [(cond-> [(landing-entry state now unit (if (= :preparing (:step q)) :prepare :land) job outcome)
                (cond-> {:event :landing-ended :unit unit :outcome outcome} now (assoc :at now))]
         (= :asks-person (:step after)) (conj (landing-question state unit outcome)))
       nil])))

(defn- queued-here
  "Why `unit` has no queued change job `job` may move, or nil: the change must be the workstream's
   queued one, and `job` its active landing Job."
  [state unit job]
  (let [t (get-in state [:jobs job])]
    (cond
      (not= unit (get-in state [:queued-landing :unit]))               (refuse :change-not-queued :unit unit)
      (not (and (= unit (:unit t)) (landing-job? t) (= :running (:status t)))) (refuse :not-its-landing-job :job job))))

(defn- start-landing-step
  "Start `step` of `unit`'s queued change as the command Job `job`, in its unit's session. It runs a
   verb of nido's, never an agent, so no recipe holds it."
  [state {:keys [job unit spec step now position]}]
  (let [q     (:queued-landing state)
        out   (some-> q (landing/transition {:event :started :step step :now now}))
        ;; a turn that waits for this landing to end keeps no step of it from starting
        waits (into #{} (comp (filter #(landing/waits-for-the-landing? state %)) (map :id)) (vals (:jobs state)))
        why   (unit-blocker (update state :jobs #(apply dissoc % waits)) unit)]
    (cond
      (not= unit (:unit q))                                   (refuse :change-not-queued :unit unit)
      (:refused out)                                          {:refused (merge {:reason (:refused out) :step (:step q)} (select-keys out [:until]))}
      (not (and (command-spec? spec)
                (= (landing-executor-types step) (some-> (:job-type spec) keyword)))) (refuse :not-a-landing-step :step step)
      why                                                     (refuse why :unit unit)
      (not= :ready (get-in state [:units unit :session :status])) (refuse :session-not-ready :unit unit)
      :else
      (apply accept {:event :landing-step-started :unit unit :step step}
             (opened state {:event :job-started :job job :unit unit
                            :spec (assoc spec :cwd (get-in state [:units unit :session :cwd]))}
                     now position)))))

(defmethod decide :queue-landing [state {:keys [unit now]}]
  (let [q    (:queued-landing state)
        unit (or unit (:unit q) (landing-next state))]
    (cond
      (:closed? state)                                    (refuse :workstream-closed)
      (not (contains? (:grants state) :merge))            (refuse :not-granted :grant :merge)
      (not (pushes-main? state))                          (refuse :landing-does-not-push-main)
      (not= :open (get-in state [:units unit :status]))   (refuse :unit-not-open :unit unit)
      (and q (not= unit (:unit q)))                       (refuse :another-change-queued :unit (:unit q))
      (and q (not= :needs-work (:step q)))                (refuse :already-queued :step (:step q))
      ;; asked on a requeue too: the order may have changed while the change needed work
      (seq (unmerged-predecessors state unit))
      (refuse :lands-after-unmerged :unit unit :waits-on (vec (sort (unmerged-predecessors state unit))))
      q                                                   (accept {:event :landing-requeued :unit unit})
      ;; its place is its Land's, however long after it the change is queued — never the position
      ;; of the command asking for it
      :else (accept (cond-> {:event :landing-queued :unit unit
                             :place (or (get-in state [:grants :merge :position]) 0)}
                      now (assoc :at now))))))

(defmethod decide :record-landing-prepared [state {:keys [unit job onto tip]}]
  (or (queued-here state unit job)
      (cond
        (not (and (string? onto) (string? tip)))              (refuse :prepared-needs-a-main-and-a-tip)
        (not= :preparing (get-in state [:queued-landing :step])) (refuse :landing-step-does-not-follow)
        :else (accept {:event :landing-prepared :unit unit :onto onto :tip tip}))))

(defmethod decide :prepare-landing-again [state {:keys [unit job words ms now]}]
  (or (queued-here state unit job)
      (if (not= :landing (get-in state [:queued-landing :step]))
        (refuse :landing-step-does-not-follow)
        (accept (ledger-event state (str (java.time.Instant/ofEpochMilli (or now 0)))
                              (cond-> {:format :landing :step :prepare-again :during :land :unit unit
                                       :words (str words) :ms (or ms {})}
                                job (assoc :job job)))
                {:event :landing-prepares-again :unit unit :words (str words)}))))

;; The push begins with this commit: what is admitted here is pushed at once, so whether a change
;; may still be withdrawn is read off one fact.
(defmethod decide :admit-push [state {:keys [unit job commit by-hand? position now flaky dashboard-only?]}]
  (cond
    (not (and (string? commit) (seq commit)))      (refuse :push-needs-a-commit)
    by-hand?                                       (if (push-unanswered? state)
                                                     (refuse-push-begun state)
                                                     (accept (cond-> {:event :push-admitted :commit commit :by-hand? true
                                                                      :at (or now 0) :flaky (vec flaky)
                                                                      :dashboard-only? (boolean dashboard-only?)}
                                                               position (assoc :place position))))
    (not (contains? (:grants state) :merge))       (refuse :not-granted :grant :merge)
    :else (or (queued-here state unit job)
              (if (not= :landing (get-in state [:queued-landing :step]))
                (refuse :landing-step-does-not-follow)
                (accept (cond-> {:event :push-admitted :unit unit :commit commit}
                          position (assoc :place position)))))))

(defmethod decide :record-push-refused [state {:keys [unit job commit by-hand?]}]
  (if by-hand?
    (if (contains? (:hand-pushes state) commit)
      (accept {:event :push-refused :commit commit :by-hand? true})
      (refuse :no-such-push :commit commit))
    (or (queued-here state unit job)
        (if (not= commit (get-in state [:queued-landing :pushing]))
          (refuse :no-such-push :commit commit)
          (accept {:event :push-refused :unit unit :commit commit})))))

(defn- push-joined?
  "Whether the queued change's admitted push has already joined the upgrade owed."
  [state]
  (let [pushing (get-in state [:queued-landing :pushing])]
    (boolean (and pushing (= pushing (:joined-push state))))))

;; Main holds the queued change's push, told before anything about it is recorded: the services owe
;; the upgrade onto it however long recording the landing then takes, or whether it ever succeeds.
(defmethod decide :record-push-taken [state {:keys [unit job commit dashboard-only? now]}]
  (or (queued-here state unit job)
      (cond
        (not (and commit (= commit (get-in state [:queued-landing :pushing])))) (refuse :no-such-push :commit commit)
        (push-joined? state) (refuse :push-already-taken :commit commit)
        :else (accept {:event :main-landed-on :commit commit :at (or now 0)
                       :dashboard-only? (boolean dashboard-only?)}))))

;; One attempt's ending: what it decides, its ledger entry and — for a change that landed — its
;; unit's merge, the grant it was queued under spent and the upgrade owed, unless its push joined that
;; already (`:record-push-taken`), are one commit. Where that
;; closes the workstream it settles what waits on an answer, as any close does.
;; The work record's close, `:close` — the :closed entry's :outcome, and the :design a pause between
;; phases names — is written here and only where this landing leaves no unit open, so a unit opened
;; while the landing was being recorded keeps the ledger open as it keeps the workstream.
(defmethod decide :end-landing [state {:keys [unit job outcome dashboard-only? close now]}]
  (cond
    (not (landing/outcome? outcome)) (refuse :not-a-landing-outcome)
    (not (or (nil? close) (keyword? (:outcome close)))) (refuse :close-outcome-is-a-keyword :outcome (:outcome close))
    :else
    (or (queued-here state unit job)
        (when (and (= :landed (:outcome outcome)) (not= (:commit outcome) (get-in state [:queued-landing :pushing])))
          (refuse :push-not-admitted :commit (:commit outcome)))
        (let [[events why] (ending-events state unit job outcome now)]
          (cond
            why (refuse why)
            (not= :landed (:outcome outcome)) (apply accept events)
            :else
            (let [landed (concat events
                                 (when-not (push-joined? state)
                                   [{:event :main-landed-on :commit (:commit outcome) :at (or now 0)
                                     :dashboard-only? (boolean dashboard-only?)}])
                                 [{:event :unit-merged :unit unit}]
                                 ;; after the merge: a turn that waited for the landing has nothing
                                 ;; left to work on, and its end is no trouble of a queued change
                                 (for [t (sort-by :id (active-jobs state unit)) :when (never-admitted? t)]
                                   (cond-> {:event :job-ended :job (:id t) :outcome :cancelled
                                            :detail {:reason :unit-merged}}
                                     now (assoc :at now))))]
              (apply accept
                     (concat landed
                             ;; nothing else is open on it: the workstream is done
                             (when (not-any? #(and (= :open (:status %)) (not= unit (:id %))) (vals (:units state)))
                               (let [state (reduce evolve state landed)]
                                 (concat (when close
                                           [(ledger-event state (str (java.time.Instant/ofEpochMilli (or now 0)))
                                                          (merge {:format :closed} (select-keys close [:outcome :design])))])
                                         (settled-by-close state now)
                                         [{:event :workstream-closed}])))))))))))

;; A landing a person ran themselves: kept as any attempt is, on the workstream it was for when it
;; had one. What it landed is recorded merged by the verb that recorded it, as it always was.
(defmethod decide :record-hand-landing [state {:keys [unit outcome dashboard-only? during now]}]
  (if-not (landing/outcome? outcome)
    (refuse :not-a-landing-outcome)
    (let [landed? (= :landed (:outcome outcome))
          entry   (when (recorded? state) (landing-entry state now unit (or during :land) nil outcome))]
      (if (or landed? entry)
        (accept* entry
                 (when landed?
                   {:event :main-landed-on :commit (:commit outcome) :at (or now 0)
                    :dashboard-only? (boolean dashboard-only?)}))
        (refuse :nothing-to-record)))))

(defn- put-off-upgrade
  "The answer to a try of the owed upgrade that started none — the `tries`th in a row, `words` why,
   begun at `started-at` where the core saw it end — for the landings of `state` among `commits`: it
   stays owed, its next try after a growing wait, or has failed once it was tried as often as
   `landing/put-off` allows. A try is counted once, whoever tells of it. One that found another
   upgrade under way, or no room on the machine (`behind?`), is no try: the count stays, and it is looked
   at again soon."
  [state {:keys [commits tries words started-at behind? now]}]
  (let [open (filter #(and (some #{(:commit %)} commits) (not (:failed? %))) (:unpaid-landings state))
        new  (remove #(and started-at (:tried-at %) (>= (:tried-at %) started-at)) open)
        now  (or now 0)
        off  (if behind? {:retry-at (landing/after-another now)} (landing/put-off {:tries (dec tries)} now))]
    (cond
      (empty? open) (refuse :no-such-landing-owed)
      (empty? new)  (refuse :upgrade-try-already-counted)
      (:over? off)  (accept {:event :upgrade-answered :commits (mapv :commit open) :paid? false :at now
                             :words (str "it was tried " tries " times in a row and never went through. The last time: "
                                         (or (not-empty words) "no reason was given"))})
      :else         (accept (merge {:event :upgrade-put-off :commits (mapv :commit new) :at now}
                                   (when-not behind? {:words words})
                                   (select-keys off [:tries :retry-at]))))))

;; `wider?`: the dashboard alone may not be moved onto it, so what is owed is the whole clutch's. No try, and
;; no failure: the counts stay.
(defmethod decide :answer-upgrade [state {:keys [commits paid? tries behind? wider? words now] :as command}]
  (let [owed (filterv (set commits) (map :commit (:unpaid-landings state)))]
    (cond
      (empty? owed)                (refuse :no-such-landing-owed)
      (and wider? (not paid?))     (accept {:event :upgrade-widened :commits owed})
      (and (not paid?) (or behind? (pos-int? tries))) (put-off-upgrade state command)
      :else (accept (cond-> {:event :upgrade-answered :commits owed :paid? (boolean paid?)}
                      now (assoc :at now)
                      (and words (not paid?)) (assoc :words words))))))

(defn- attempt-ms
  "What the core itself timed of an attempt whose process reported no ending: how long landing Job
   `t` was admitted, an admission still open counted to `now`, under the part its whole attempt
   goes by — :prepare or :lane, by the step `step` it was at. Empty where it was never admitted."
  [t step now]
  (if-let [admitted (seq (get-in t [:machine :admissions]))]
    {(if (= :preparing step) :prepare :lane)
     (reduce + 0 (for [{:keys [from to]} admitted] (max 0 (- (or to now from) from))))}
    {}))

(defn- landing-events
  "The events a commit owes the landing queue beside its own, `events`, that folded `before` to
   `after`: a landing Job that ended — however it ended — with its process having said nothing
   leaves its change :interrupted; a change whose unit is no longer open leaves the queue, its
   grant spent with it; an attempt cut short by its change leaving the queue, or stopping for
   somebody, is kept on the ledger as interrupted; and a question about a landing nobody needs
   answered any more is taken back. `at` is the time of the commit, for events that carry none."
  [before after events at]
  (let [q       (:queued-landing after)
        now     (or (some :at events) at)
        job-of  (fn [state & [unit]]
                  (first (filter #(and (= (or unit (:unit q)) (:unit %)) (landing-job? %)
                                       (active-statuses (:status %)))
                                 (vals (:jobs state)))))
        was     (when (and q (#{:preparing :landing :pushing} (:step q))) (job-of before))
        ended   (when (and was (not (job-of after))) (get-in after [:jobs (:id was)]))
        gone?   (and q (not= :open (get-in after [:units (:unit q) :status])))
        dropped (cond
                  gone?  (concat (withdrawal after now)
                                 (when (contains? (:grants after) :merge) [{:event :grant-spent :grant :merge}]))
                  ended  (first (ending-events
                                 after (:unit q) (:id ended)
                                 (let [by (:ended-by ended)]
                                   {:outcome :interrupted :ms (attempt-ms ended (:step q) now)
                                    :cause (cond (= :budget by)                     :timed-out
                                                 (= :never-fits by)                 :never-fits
                                                 (= :cancelled (:status ended))     :cancelled
                                                 (not (attempt-recorded? ended))    :not-started
                                                 :else                              :died)
                                    :words (cond (= :budget by)                  "The attempt ran past its time limit."
                                                 (= :never-fits by)              (str "The machine can never run it: " (get-in ended [:detail :why]))
                                                 (= :takeover by)                "A person took the unit over."
                                                 (= :concerned-ask by)           "A question to you about this change stopped the attempt."
                                                 (= :cancelled (:status ended))  "The attempt was cancelled."
                                                 (not (attempt-recorded? ended)) "The attempt could not be started."
                                                 :else                           "The attempt ended without saying how it went.")})
                                 now)))
        s       (reduce evolve after dropped)
        begun   (:queued-landing before)
        attempt (when (#{:preparing :landing :pushing} (:step begun)) (job-of before (:unit begun)))
        left    (:queued-landing s)
        ;; numbered past the command's own entry, which was numbered from `before`
        cut     (when (and attempt
                           (not (#{:preparing :ready :landing :pushing} (:step left)))
                           (not-any? #(and (= :entry-appended (:event %)) (= :landing (get-in % [:row :kind])))
                                     (concat events dropped)))
                  [(landing-entry s now (:unit begun) (if (= :preparing (:step begun)) :prepare :land) (:id attempt)
                                  {:outcome :interrupted :cause :cancelled
                                   :ms (attempt-ms attempt (:step begun) now)
                                   :words (if left
                                            (:words left)
                                            "The change was taken out of the landing queue while the attempt ran.")})])
        moot    (when-not (= :asks-person (get-in s [:queued-landing :step]))
                  (for [a (awaiting-person s) :when (= :landing-interrupted (:kind a))]
                    {:event :operator-ask-withdrawn :ask (:id a) :reason "the landing no longer waits on it"}))]
    (vec (concat dropped cut moot))))

(defn- images-malformed
  "Why `images` cannot be a chat message's images, or nil: at most `max-message-images`, each a
   hex SHA-256 digest — an image is named, never carried."
  [images]
  (cond
    (not (sequential? images))                    :images-not-a-list
    (> (count images) max-message-images)         :too-many-images
    (not (every? #(and (string? %) (re-matches #"[0-9a-f]{64}" %)) images)) :image-malformed))

(defmethod decide :post-chat [state {:keys [message text images] :or {images []}}]
  (cond
    (some #(= message (:id %)) (:chat state)) (refuse :message-exists :message message)
    (not (string? text))                      (refuse :chat-needs-text)
    (images-malformed images)                 (refuse (images-malformed images))
    :else (accept (cond-> {:event :chat-posted :message message :text text}
                    (seq images) (assoc :images (vec images))))))

(defmethod decide :reply-chat [state {:keys [message text job]}]
  (cond
    (some #(= message (:id %)) (:chat state)) (refuse :message-exists :message message)
    (not (string? text))                      (refuse :chat-needs-text)
    (not= :running (get-in state [:jobs job :status])) (refuse :job-not-running :job job)
    (some? (get-in state [:jobs job :unit]))           (refuse :only-the-conductor-replies)
    :else (accept {:event :chat-replied :message message :text text :job job})))

(defmethod decide :post-notice [state {:keys [notice text]}]
  ;; nido telling the conductor of an event it observed: posted once per id, for the workstream's
  ;; life, which is what lets a pass that sees the same event again post nothing.
  (cond
    (:closed? state)                          (refuse :workstream-closed)
    (not (string? notice))                    (refuse :notice-needs-an-id)
    (contains? (:notices state) notice)       (refuse :notice-exists :notice notice)
    (not (string? text))                      (refuse :notice-needs-text)
    :else (accept {:event :notice-posted :notice notice :text text})))

;; nido observed a project's main move on its remote. Admission is ordered by observation time
;; alone — dispatch promises no order, so an older observation arriving late must not replace a
;; newer one — and never by the commit.
(defmethod decide :note-main-moved [state {:keys [project commit observed-at holding]}]
  (let [noted (get-in state [:mains project])]
    (cond
      (:closed? state)                          (refuse :workstream-closed)
      (not (and (string? project) (string? commit) (not (str/blank? commit))))
      (refuse :note-needs-project-and-commit)
      (not (int? observed-at))                  (refuse :note-needs-observed-at)
      (and noted (<= observed-at (:observed-at noted)))
      (refuse :not-newer-than-noted :noted noted)
      ;; it names only units this stream has, so each one it names is given the commit as its base
      ;; [main-move-note-takes-named-bases]
      :else (accept {:event :main-moved-noted :project project :commit commit :observed-at observed-at
                     :holding (vec (distinct (filter #(contains? (:units state) %)
                                                     (when (coll? holding) holding))))}))))

(def ^:private claim-standings
  "How a claim looked for on main can stand: stated in the design nido holds, landed by one commit, by
   one of several, by none, or main unread."
  #{:held :landed :several :missing :unread})

(defn- claim-note?
  "Whether `c` says how a claim stands as `:note-claim-on-main` takes it: a landed one names its commit,
   one of several each of them, no other any; one held or landed is given in its own words, which no
   other is; one landed, once or by several, names the main; and one unread, and no other, says why."
  [{:keys [standing commits generics main why looked-at]}]
  (let [n (when (or (nil? commits) (sequential? commits)) (count commits))]
    (and (claim-standings standing) (int? looked-at) (some? n)
         (every? string? commits) (or (nil? main) (string? main))
         (case standing :landed (= 1 n) :several (< 1 n) (zero? n))
         (= (boolean (#{:held :landed} standing)) (boolean (and (sequential? generics) (seq generics))))
         (or (string? main) (contains? #{:held :missing :unread} standing))
         (= (= :unread standing) (string? why)))))

;; What intake found main to hold of the claim a :design of this workstream states. It is noted only
;; where it says something new, so a main that moves and changes nothing of a waiting claim writes
;; nothing, and the noted :main is the one the answer was first read at.
(defmethod decide :note-claim-on-main [state {:keys [design looked-at] :as c}]
  (let [noted (:claim-on-main state)
        note  (into {} (remove (comp nil? val))
                    (assoc (select-keys c [:design :standing :main :why :looked-at])
                           :commits (vec (:commits c)) :generics (not-empty (vec (:generics c)))))
        said  #(select-keys % [:design :standing :commits :generics])]
    (cond
      (:closed? state)                                      (refuse :workstream-closed)
      (not (claim-note? c))                                 (refuse :not-a-claim-standing)
      (not-any? #(and (= :design (:kind %)) (= design (:seq %))) (:ledger state))
      (refuse :no-such-design :design design)
      (and noted (< design (:design noted)))                (refuse :a-later-design-is-noted :noted noted)
      (and noted (= design (:design noted)) (< looked-at (:looked-at noted)))
      (refuse :not-newer-than-noted :noted noted)
      (and noted (= (said noted) (said note)))              (refuse :claim-stands-as-noted :noted noted)
      :else (accept (assoc note :event :claim-on-main-noted)))))

(defn- rebase-record-refusal
  "Why a rebase outcome for `unit` onto `onto`, appended at `at`, is refused, or nil."
  [state unit onto at]
  (let [u (get-in state [:units unit])]
    (cond
      (not (recorded? state))                 (refuse :no-such-workstream)
      (nil? u)                                (refuse :no-such-unit :unit unit)
      (not (string? at))                      (refuse :record-needs-a-time)
      ;; no noted main has no newest commit to be onto, and a record onto none names nothing
      (nil? (get-in state [:mains (:project u) :commit])) (refuse :no-noted-main :onto onto)
      (not= onto (get-in state [:mains (:project u) :commit]))
      (refuse :not-the-noted-main :onto onto :noted (get-in state [:mains (:project u) :commit])))))

(defn- ledger-event
  "The :entry-appended event putting `body` on the ledger as the next entry, at `at`."
  [state at body]
  {:event :entry-appended
   :row {:kind (:format body) :at at :ext "edn" :seq (inc (latest-seq state))}
   :content (pr-str body)})

(defmethod decide :record-rebase [state {:keys [unit onto at]}]
  (or (rebase-record-refusal state unit onto at)
      (accept {:event :rebase-recorded :unit unit :onto onto}
              (ledger-event state at {:format :rebased :unit unit :onto onto}))))

(defmethod decide :record-rebase-failed [state {:keys [unit onto reason at]}]
  (or (rebase-record-refusal state unit onto at)
      (when (str/blank? (str reason)) (refuse :failure-needs-a-reason))
      (accept {:event :rebase-failure-recorded :unit unit :onto onto}
              (ledger-event state at {:format :rebase-failed :unit unit :onto onto :reason (str reason)}))))

(defmethod decide :hand-over [state {:keys [summary]}]
  (cond
    (:closed? state)        (refuse :workstream-closed)
    (not (string? summary)) (refuse :hand-over-needs-a-summary)
    :else (accept {:event :handed-over :summary summary})))

(defmethod decide :record-arrival [state {:keys [arrival summary]}]
  (cond
    (:closed? state)        (refuse :workstream-closed)
    (nil? arrival)          (refuse :arrival-needs-an-id)
    :else (accept {:event :arrival-recorded :arrival arrival :summary summary})))

(defmethod decide :hold-unit [state {:keys [unit now waiting-only?]}]
  (let [u (get-in state [:units unit])]
    (cond
      ;; a UnitOfWork is no conversation a person takes over [unit-of-work-admits-no-hold]
      (:unit-of-work state) (refuse :not-a-unit-of-work-command :command :hold-unit)
      (nil? u)      (refuse :no-such-unit :unit unit)
      (:held? u)    (refuse :unit-held :unit unit)
      ;; A caller that means to cancel only work that never began says so, and is answered from
      ;; the state this commits on: its own read of the job may be older than the job's admission.
      (and waiting-only? (not-every? never-admitted? (active-jobs state unit)))
      (refuse :unit-has-active-job :unit unit)
      ;; stamped with the commit's time: the takeover it makes closes its Job's admission there
      :else (accept (cond-> {:event :unit-held :unit unit} now (assoc :at now))))))

(defmethod decide :release-unit [state {:keys [unit]}]
  (if (get-in state [:units unit :held?])
    (accept {:event :unit-released :unit unit})
    (refuse :unit-not-held :unit unit)))

(defmethod decide :record-unknown [state {:keys [unit key]}]
  (cond
    (nil? (get-in state [:units unit]))                       (refuse :no-such-unit :unit unit)
    (contains? (get-in state [:units unit :unknowns]) key)    (refuse :already-unknown :unit unit :key key)
    :else (accept {:event :unknown-recorded :unit unit :key key})))

(defmethod decide :settle-unknown [state {:keys [unit key how]}]
  (cond
    (not (contains? (get-in state [:units unit :unknowns]) key)) (refuse :no-such-unknown :unit unit :key key)
    (nil? how)                                                   (refuse :settling-needs-how)
    :else (accept {:event :unknown-settled :unit unit :key key :how how})))

(defn- order-cycle?
  "Whether `pairs`, read as before→after edges, contain a cycle."
  [pairs]
  (let [succ (reduce (fn [m [a b]] (update m a (fnil conj #{}) b)) {} pairs)]
    (letfn [(reach [from seen]
              (reduce (fn [seen n] (if (seen n) seen (reach n (conj seen n)))) seen (succ from)))]
      (some (fn [[a _]] (contains? (reach a #{}) a)) pairs))))

(defn- on-its-way?
  "Whether `unit` is landing: begun by hand, or its change in the landing queue at any step but
   :needs-work, which queueing it again leaves only past the landing order."
  [state unit]
  (let [q (:queued-landing state)]
    (boolean (or (get-in state [:units unit :landing?])
                 (and q (= unit (:unit q)) (not= :needs-work (:step q)))))))

(defmethod decide :set-landing-order [state {:keys [pairs]}]
  (let [units (set (keys (:units state)))]
    (cond
      (not (every? #(and (units (first %)) (units (second %))) pairs)) (refuse :order-names-no-such-unit)
      (order-cycle? pairs)                                            (refuse :order-has-a-cycle)
      ;; A merge is a fact and is never refused, but a landing in progress must not be put after a
      ;; unit that has not merged.
      (some (fn [[before after]] (and (on-its-way? state after)
                                      (not= :merged (get-in state [:units before :status]))))
            pairs)
      (refuse :order-puts-a-landing-after-unmerged)
      :else (accept {:event :landing-order-set :pairs (vec pairs)}))))

(defn- unmerged-predecessors
  "The units `unit-id` is ordered after that have no recorded merge."
  [state unit-id]
  (for [[before after] (:landing-order state)
        :when (and (= after unit-id) (not= :merged (get-in state [:units before :status])))]
    before))

(defmethod decide :begin-landing [state {:keys [unit]}]
  (let [waits (seq (unmerged-predecessors state unit))]
    (cond
      (not= :open (get-in state [:units unit :status])) (refuse :unit-not-open :unit unit)
      waits (refuse :lands-after-unmerged :unit unit :waits-on (vec (sort waits)))
      :else (accept {:event :landing-begun :unit unit}))))

;; A merge is an observed fact about the outside world, so it is recorded even when the landing
;; order was not followed; only beginning a landing is gated on the order. The one it waits for is
;; a push of the unit's queued change nobody has answered: the queue reads main for that commit and
;; records the merge itself, with the upgrade it owes. It leaves the unit's
;; running job running: the merge is recorded from inside the job that ran the landing, which has
;; more to do, and the session is owed taken down once that job ends (`sessions-owed`).
(defmethod decide :record-merge [state {:keys [unit now]}]
  (let [queued? (= unit (get-in state [:queued-landing :unit]))]
    (cond
      (not= :open (get-in state [:units unit :status])) (refuse :unit-not-open :unit unit)
      (and queued? (push-unanswered? state))            (refuse-push-begun state)
      ;; A merge another route made — a person's own landing — leaves nothing for the queue to land:
      ;; an attempt of it still running is cancelled with it, the merge spending the grant.
      :else (apply accept (concat (when queued? (withdrawal state now))
                                  [{:event :unit-merged :unit unit}])))))

(defn- stops-of
  "The events that stop everything still under way on the workstream: every running job of its
   units and of its conductor cancelled, and every open unit's goal retracted. A client Job ends
   with its Owner (`owner-ended-events`)."
  [state now]
  (concat (for [t (sort-by :id (vals (:jobs state)))
                :when (and (= :running (:status t)) (not (client-job? t)))]
            (cond-> {:event :job-ended :job (:id t) :outcome :cancelled :detail {:reason :workstream-closed}}
              now (assoc :at now)))
          (for [u (sort-by :id (vals (:units state))) :when (= :open (:status u))]
            {:event :unit-goal-retracted :unit (:id u)})))

(defn- settled-by-close
  "The events a close settles what waits on an answer with: every job that asked — or whose call was
   settled and that waits to be resumed — cancelled, since nothing resumes it on a closed
   workstream, and every open operator ask withdrawn. The jobs end first, so no withdrawal resolves
   a call for one of them to resume on."
  [state now]
  (concat (for [t (sort-by :id (vals (:jobs state)))
                :when (#{:asked :resolved} (:status t))]
            (cond-> {:event :job-ended :job (:id t) :outcome :cancelled
                     :detail (cond-> {:reason :workstream-closed} (:call t) (assoc :asked (:call t)))}
              now (assoc :at now)))
          (for [a (sort (map :id (awaiting-person state)))]
            {:event :operator-ask-withdrawn :ask a :reason :workstream-closed})))

;; Accepted on a closed workstream too while something on it still waits on the person — one closed
;; before a close settled its asks — and then settles that alone. With `:stop? true`, a person
;; giving the work up, what is still under way is stopped in the same commit instead of refused, on a
;; workstream closed already too: a close between phases leaves its running jobs to finish; with
;; `:settle-only? true` it closes nothing: a workstream still open is refused. `:outcome` is what the
;; close is for, as its ledger entry will name it, from a caller that knows: a question asked before
;; that entry is written is then already the person's when the close is between phases. With
;; `:when-finished? true`, a caller that means to end nothing under way is answered from the state
;; this commits on, its own read being older than a job started since (`finished-for?`).
(defmethod decide :close-workstream [state {:keys [now stop? settle-only? when-finished? outcome]}]
  (let [open    (for [u (vals (:units state)) :when (= :open (:status u))] (:id u))
        settled (concat (settled-by-close state now) (when stop? (stops-of state now)))]
    (cond
      (not (or (nil? outcome) (keyword? outcome))) (refuse :close-outcome-is-a-keyword :outcome outcome)
      (and settle-only? (not (:closed? state))) (refuse :workstream-not-closed)
      (and when-finished? (:closed? state))     (refuse :workstream-closed)
      (and when-finished? (not (finished-for? state outcome))) (refuse :work-to-finish)
      (and (:closed? state) (empty? settled)) (refuse :workstream-closed)
      (and (seq open) (not stop?))            (refuse :units-not-landed :units (vec (sort open)))
      ;; stopping retracts every open unit, the queued change's with them: main may hold it
      (and stop? (push-unanswered? state))    (refuse-push-begun state)
      (:closed? state)                        (apply accept settled)
      :else (apply accept (concat settled [(cond-> {:event :workstream-closed} outcome (assoc :outcome outcome))])))))

(defmethod decide :reopen-workstream [state _]
  (if (:closed? state)
    (accept {:event :workstream-reopened})
    (refuse :workstream-not-closed)))

(defn ^{:malli/schema [:=> [:cat :map] :int]} latest-seq
  "The seq of the newest entry on the workstream's ledger; 0 when it holds none."
  [state]
  (or (:seq (peek (vec (:ledger state)))) 0))

(def ^:private birth-kinds
  "The ledger kinds that say what a workstream was born as: a drain, a slice, a one-off."
  #{:drain :slice :scratch})

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} refused-sessions
  "Every unit of `state` whose session's destroy was refused, as [{:unit :cwd :detail :why-kept?}]
   by unit id: the working copy kept, the refusal's whole message, and the reason a page shows. Read whatever the stream's standing — a refusal is terminal, so
   it is found on closed and discarded workstreams above all."
  [state]
  (vec (for [u (sort-by :id (vals (:units state)))
             :when (= :refused (get-in u [:session :status]))]
         (let [{:keys [cwd detail why-kept]} (:session u)]
           (cond-> {:unit (:id u) :cwd cwd :detail detail}
             why-kept (assoc :why-kept why-kept))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} failed-upgrade
  "Of the landings of `state` whose upgrade failed, the one pushed last — {:commit :place :words},
   :words why — or nil. It reads so until an upgrade a later landing owes pays it."
  [state]
  (some-> (last (sort-by #(:place % 0) (filter :failed? (:unpaid-landings state))))
          (select-keys [:commit :place :words])))

(defn- workstream-summary
  [state]
  (let [{:keys [project title external-refs facets intake created-at]} (:identity state)
        closed? (boolean (:closed? state))
        asks    (vec (sort (map :id (awaiting-person state))))
        last-e  (peek (vec (:ledger state)))
        open-us (filter #(= :open (:status %)) (vals (:units state)))
        refused (refused-sessions state)]
    (cond->
     {:project       (some-> project name)
      :title         (get title :text)
      :external-refs (vec external-refs)
      :facets        facets
      :intake?       (some? intake)
      :created-at    created-at
      :born          (into (sorted-set) (comp (map :kind) (filter birth-kinds)) (:ledger state))
      :closed?       closed?
      :discarded?    (boolean (:discarded? state))
      :last-seq      (or (:seq last-e) 0)
      :last-at       (:at last-e)
      :asks          asks
      :asking?       (asks-the-person? state)
      :running?      (boolean (some #(= :running (:status %)) (vals (:jobs state))))
      :held?         (boolean (and (seq open-us) (every? :held? open-us)))}
      (seq refused) (assoc :refused-sessions refused)
      (failed-upgrade state) (assoc :failed-upgrade (failed-upgrade state))
      (:review-claim state) (assoc :review-claim (:review-claim state)))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} summary
  "What a reader of many workstreams needs of one, read off its state alone: its project, title,
   refs, facets and birth, whether it is closed, where its ledger stands, whether a job runs or a
   person holds its units, and the ids of the asks awaiting the person. `:asking?` is whether a
   person owes it a move now — an open ask on a workstream that is not closed.
   `:failed-upgrade` (`failed-upgrade`) is there only when there is one.
   `:refused-sessions` (`refused-sessions`) is there only when some unit's destroy was refused, so a
   summary kept before the key existed still reads equal to its state's.

   A UnitOfWork's summary is its identity under :unit-of-work, its `unit-of-work-status`, the detail its job or session
   ended with, :closed? once it is over, and :output, the report its job's Attempt carried, when one
   did (a command Job's); it never asks. A journal's is its identity under
   :journal and how many records it holds. The records themselves are neither's: they are kept by
   (stream, seq) beside the state.

   A reading, never an event: core-store keeps it beside the state it is read from, in the same
   transaction, and rebuilds it with the state."
  [state]
  (if-let [uow (:unit-of-work state)]
    (let [u (get-in state [:units (:id uow)])
          t (first (remove client-job? (vals (:jobs state))))]
      (cond-> {:project      (:project uow)
               :unit-of-work uow
               :status  (unit-of-work-status state)
               :detail  (or (:detail t) (get-in u [:session :detail]))
               :closed? (not= :open (:status u))
               :asking? false}
        (:output t) (assoc :output (:output t))
        (seq (refused-sessions state)) (assoc :refused-sessions (refused-sessions state))))
    (cond
      (:journal state)
      (let [j (:journal state)]
        {:project (:project j) :journal j :last-seq (record-count state) :closed? false
         :asking? false})

      (:loop state)
      (cond-> {:project (:project (:loop state)) :loop (:loop state)
               :status (get-in state [:loop-end :status] :running)
               :closed? (some? (:loop-end state)) :asking? false
               :record-count (record-count state)
               :record-newest (:record-newest state {})}
        (get-in state [:loop-end :at]) (assoc :ended-at (get-in state [:loop-end :at]))
        (get-in state [:loop-end :rounds]) (assoc :rounds (get-in state [:loop-end :rounds])))

      :else (workstream-summary state))))

(def revisable-identity
  "The parts of a workstream's identity that change after it is created. Its project and
   creation time never do."
  #{:external-refs :intake :facets :title})

(defn- entry-malformed
  "Why `row` and `content` cannot be an entry, or nil."
  [row content]
  (cond
    (not (keyword? (:kind row)))  :entry-needs-a-kind
    (not (string? (:at row)))     :entry-needs-a-time
    (not (string? (:ext row)))    :entry-needs-an-extension
    (not (string? content))       :entry-needs-content))

(defn- binding-malformed?
  "Whether `binding`, given, is not a recipe binding: a map naming both :qa and :landing."
  [binding]
  (and (some? binding) (not (and (map? binding) (contains? binding :qa) (contains? binding :landing)))))

(defn- bound
  "The event binding the recipe `binding` names, recorded `by` how it came to be bound, or nil
   when no binding was given."
  [binding by]
  (when binding
    {:event :recipe-bound :qa (:qa binding) :landing (:landing binding) :by by}))

;; A workstream is bound to the recipe its project's registry declares as it opens and at each
;; activation — carried by the command, since the registry is outside the core — so an edit to the
;; registry never moves a workstream that is already running.
(defmethod decide :create-workstream [state {:keys [identity binding]}]
  (cond
    (or (:identity state) (:discarded? state)) (refuse :workstream-exists)
    (not (keyword? (:project identity)))   (refuse :identity-needs-a-project)
    (not (string? (:created-at identity))) (refuse :identity-needs-a-creation-time)
    (binding-malformed? binding)           (refuse :binding-needs-qa-and-landing)
    :else (accept* {:event :workstream-created :identity identity} (bound binding :opened))))

(defn- recorded? [state] (and (:identity state) (not (:discarded? state))))

;; A workstream minted for work that never started — a spawn that failed — is discarded rather
;; than kept as an empty record every reader would find. What it recorded stays in its events.
(defmethod decide :discard-workstream [state _]
  (cond
    (not (recorded? state))                                         (refuse :no-such-workstream)
    ;; An open unit or an active job holds it; a merged or retracted unit and an ended job do not.
    (or (some #(= :open (:status %)) (vals (:units state)))
        (some #(active-statuses (:status %)) (vals (:jobs state)))) (refuse :work-in-flight)
    :else (accept {:event :workstream-discarded})))

(defmethod decide :revise-identity [state {:keys [changes]}]
  (cond
    (not (recorded? state))                           (refuse :no-such-workstream)
    (not (map? changes))                              (refuse :revision-needs-changes)
    (seq (remove revisable-identity (keys changes)))
    (refuse :identity-not-revisable :keys (vec (sort (remove revisable-identity (keys changes)))))
    :else (accept {:event :identity-revised :changes changes})))

;; An append names the ledger's newest seq as its author read it. The domain numbers the entry
;; past it, and refuses the append once anything else has been appended since: the author's
;; checks were made against a ledger that is no longer the one the entry would join.
(defn- with-landing-time
  "Index row `row` with GitHub's time of the landing step its entry's `content` records (:event-at),
   and the :pr it is of, when it records a time: the log keeps the row whole and of a landing's content only its step, so
   the fold reads both off the row (`landing-on-its-way`, `landing-added`, `landing-refused-under`)."
  [row content]
  (let [{at :event-at pr :pr} (recorded-landing row content)]
    (cond-> row at (assoc :event-at at) (and at pr) (assoc :pr pr))))

(defn- decide-append [state {:keys [after row content holding binding]}]
  (let [latest (latest-seq state)]
    (cond
      (not (recorded? state))            (refuse :no-such-workstream)
      (binding-malformed? binding)       (refuse :binding-needs-qa-and-landing)
      ;; An append made under a review claim (`:holding`, the loop that holds it) is decided against
      ;; the claim in the same step as the write: a run whose claim lapsed and was taken meanwhile
      ;; is refused here, so a newer review's entry is never followed by an older one's.
      (and (some? holding) (not= holding (get-in state [:review-claim :loop])))
      (refuse :claim-not-held :holder (review-claim state))
      (not= after latest)                (refuse :stale :latest latest)
      (entry-malformed row content)      (refuse (entry-malformed row content))
      :else (let [n (inc latest)]
              (apply accept
                     (cond-> [{:event :entry-appended
                               :row (with-landing-time (assoc (dissoc row :file) :seq n) content)
                               :content content}]
                       ;; The person answered a blocker: their answer is the conductor's to hear,
                       ;; whichever surface recorded it and whether or not a session is live.
                       (= :blocker-answered (:kind row))
                       (conj {:event :blocker-answer-heard :seq n})
                       ;; An activation binds the recipe again, as the registry declares it now.
                       (and binding (= :activated (:kind row)))
                       (conj (bound binding :activated))))))))

;; A workstream opened before bindings were recorded is bound once, to what its project's registry
;; declares when the backfill runs; one already bound keeps its binding.
(defmethod decide :bind-recipe [state {:keys [binding]}]
  (cond
    (not (recorded? state))                           (refuse :no-such-workstream)
    (:binding state)                                  (refuse :already-bound)
    (or (nil? binding) (binding-malformed? binding))  (refuse :binding-needs-qa-and-landing)
    :else (accept (bound binding :backfill))))

;; The person's word sent the workstream back for rework: its :sent-back entry, the operator asks
;; that word made moot and the :merge grant it read held are one commit, so no reader ever sees the
;; record without its withdrawals, or the withdrawals without the record. Refused whole — nothing
;; changes — when the ledger moved since the sender read it, or a named ask is not open or is a
;; machine failure, which no word sends back. A :merge grant held under any other occurrence than
;; the one named was given after the sender read the core, and stands — and where a change is queued
;; under it the whole send-back is refused, since what was sent back would otherwise still land: the
;; sender reads again. Taking the change out of the queue closes the queue's own question about it and
;; any ask binding a call of its unfinished step, so an open one the sender did not name refuses the
;; whole send-back too: no ask is closed that was not named.
(defmethod decide :send-back [state {:keys [after row content asks reason merge-occurrence now]}]
  (let [latest (latest-seq state)
        named  (map #(get-in state [:operator-asks %]) asks)
        held   (get-in state [:grants :merge])
        unnamed (when-let [q (:queued-landing state)]
                  (first (remove (comp (set asks) :id)
                                 (concat (filter #(= :landing-interrupted (:kind %)) (awaiting-person state))
                                         (landing-call-asks state (:unit q))))))]
    (cond
      (not (recorded? state))                    (refuse :no-such-workstream)
      (not= after latest)                        (refuse :stale :latest latest)
      (not= :sent-back (:kind row))              (refuse :send-back-needs-a-sent-back)
      (entry-malformed row content)              (refuse (entry-malformed row content))
      (str/blank? (str reason))                  (refuse :withdrawal-needs-a-reason)
      (some #(not= :open (:status %)) named)
      (refuse :ask-not-open :ask (some #(when (not= :open (get-in state [:operator-asks % :status])) %) asks))
      (some machine-ask? named)
      (refuse :ask-is-a-machine-failure :ask (:id (first (filter machine-ask? named))))
      (push-unanswered? state)
      (refuse-push-begun state)
      (and (:queued-landing state) (not= merge-occurrence (:occurrence held)))
      (refuse :landing-granted-since :occurrence (:occurrence held))
      unnamed
      (refuse :landing-ask-not-named :ask (:id unnamed))
      :else (apply accept
                   (concat
                    [{:event :entry-appended
                      :row (assoc (dissoc row :file) :seq (inc latest))
                      :content content}]
                    ;; the asks first: one binding a call of the queued change's step is closed for the
                    ;; reason the command carries, not by the withdrawal
                    (for [a (distinct asks)]
                      {:event :operator-ask-withdrawn :ask a :reason reason})
                    ;; a change still queued here stands under the grant read held (any other is
                    ;; refused above): sending the workstream back takes it out of the queue
                    (withdrawal state now)
                    (when (and held merge-occurrence (= merge-occurrence (:occurrence held)))
                      [{:event :grant-spent :grant :merge}]))))))

;; The person wakes a conductor that nothing else will: a stalled workstream's Wake. A stopped
;; conductor is woken through its stop ask, and one whose job runs or resumes needs no waking.
(defmethod decide :wake-conductor [state {:keys [by]}]
  (cond
    (not (recorded? state))     (refuse :no-such-workstream)
    (:closed? state)            (refuse :workstream-closed)
    (:conductor-stopped? state) (refuse :conductor-stopped)
    (some #(and (conductor-job? %) (#{:running :resolved} (:status %))) (vals (:jobs state)))
    (refuse :conductor-job-active)
    :else (accept {:event :conductor-woken :by (or by :person)})))

(defmethod decide :append-entry [state {:keys [row] :as command}]
  (cond
    ;; the log keeps a rebase as its entry, so one appended without its command would move the
    ;; unit's base with none of that command's checks [rebase-entry-only-by-its-command]
    (#{:rebased :rebase-failed} (:kind row)) (refuse :a-rebase-is-recorded-by-its-own-command)
    ;; a queued change's landing closes the record in the commit that closes the workstream, so one
    ;; closed before it would say the work ended while its change may still land
    ;; [landing-closes-the-record-with-its-workstream]
    (and (= :closed (:kind row)) (:queued-landing state)) (refuse :a-queued-change-closes-its-record-by-landing)
    :else (decide-append state command)))

(defn- moved-jobs
  "The [id Job] entries of `state` that `other` does not hold as the very same value: every Job the
   events between the two touched, found without looking inside the rest. A stream keeps every Job
   it ever opened, and a commit moves one or two of them."
  [state other]
  (let [theirs (:jobs other)]
    (when-not (identical? (:jobs state) theirs)
      (remove (fn [[id t]] (identical? t (get theirs id))) (:jobs state)))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] [:sequential :map]]} owner-ended-events
  "The events ending every client Job of `state` whose Owner `events` end — a Job active in
   `state` that is no longer active in the state they fold to, however they ended it, or the
   workstream they close — and, in turn, every client Job those own: each cancelled, its reason
   :owner-ended [owner-ends-enclosure-ends]. Its Attempt's exit is recorded with it, so the reaper
   ends its Enclosure, and its opener, which watches it, stops awaiting it."
  [state events]
  (let [at      (some :at events)
        closed? (some #(= :workstream-closed (:event %)) events)
        ;; Read off the state `events` fold to, not off their kinds: a Job any event ends — a hold
        ;; or an ask that cancels running Jobs on the way — is an ended Owner as much as one an
        ;; explicit :job-ended ends.
        after   (reduce evolve state events)
        ended   (into (set (for [{:keys [event job]} events :when (#{:job-ended :job-expired} event)] job))
                      (for [[_ t] (moved-jobs state after)
                            :when (and (active-statuses (:status t))
                                       (not (active-statuses (get-in after [:jobs (:id t) :status]))))]
                        (:id t)))]
    (loop [owners ended, seen ended, acc [], first? true]
      (let [closing? (and first? closed?)
            kids (when (or closing? (seq owners))
                   (sort (for [t (vals (:jobs state))
                               :let [{:keys [kind id]} (:owner t)]
                               :when (and (client-job? t) (active-statuses (:status t)) (not (seen (:id t)))
                                          (or (and (= :job kind) (owners id))
                                              (and closing? (= :workstream kind))))]
                           (:id t))))]
        (if (empty? kids)
          acc
          (recur (set kids) (into seen kids)
                 (into acc (for [k kids]
                             (cond-> {:event :job-ended :job k :outcome :cancelled
                                      :detail {:reason :owner-ended}}
                               at (assoc :at at))))
                 false))))))

;; ── accounting ───────────────────────────────────────────────────────────────

(defn- stream-owner
  "The Owner the stream `state` folds is, named by its key `stream`: a workstream's, a
   UnitOfWork's, a Session's or the operator's — or nil where the command names no stream."
  [state stream]
  (cond
    (:session-stream state)  {:kind :session :id (or stream (get-in state [:session-stream :id]))}
    (not (string? stream))   nil
    (:unit-of-work state)    {:kind :unit-of-work :id stream}
    (:operator-stream state) {:kind :operator :id stream}
    (:identity state)        {:kind :workstream :id stream}))

(defn- owner-chain
  "Job `t`'s owners, nearest first: its own Owner and, for an Owner that is a Job of the same
   stream, that Job's in turn; a unit's job its UnitOfWork; then the stream it is recorded on,
   named once."
  [state t stream-owner]
  (let [own (loop [o (:owner t), acc [], seen #{}]
              (cond
                (nil? o) acc
                (seen o) acc
                (= :job (:kind o)) (recur (get-in state [:jobs (:id o) :owner]) (conj acc o) (conj seen o))
                :else (conj acc o)))
        own (cond-> own
              (and (empty? own) (:unit t) (not (:unit-of-work state)))
              (conj {:kind :unit-of-work :id (:unit t)}))]
    (vec (distinct (cond-> own stream-owner (conj stream-owner))))))

(defn ^{:malli/schema [:=> [:cat :map] [:or :keyword :string]]}
  job-type
  "The JobType a Job is of: a client Job's own; a core Job's its spec names, else the conductor's
   :dispose and a unit's :agent."
  [t]
  (or (:type t) (get-in t [:spec :job-type]) (if (:unit t) :agent :dispose)))

(def admission-classes
  "The admission classes a start is stated in, first admitted first [order-is-class-then-arrival]."
  #{:person :unit :background})

(defn ^{:malli/schema [:=> [:cat :map :map] [:enum :person :unit :background]]}
  admission-class
  "The admission class the dispatcher asks the machine's gate for Job `t` of stream `state` in,
   read from committed state [order-is-class-then-arrival-core-stamps-class]: a Job opened from
   inside another, its owner's; a conductor's hearing a person's input, or a Job the operator owns
   — a person's verb run in no Job — :person, a person waiting on it now; a workstream's
   conductor, unit or client Job, :unit; anything else — a UnitOfWork's (a trigger's fire), a
   loop's, a Session's — :background."
  [state t]
  (loop [t t seen #{}]
    (let [owner (or (get-in t [:machine :owner]) (:owner t))]
      (cond
        (and (= :job (:kind owner)) (not (seen (:id owner))) (get-in state [:jobs (:id owner)]))
        (recur (get-in state [:jobs (:id owner)]) (conj seen (:id owner)))

        (= :operator (:kind owner)) :person
        (and (conductor-job? t)
             (some #(person-input-kinds (:kind %)) (vals (:hears t))))
        :person
        (or (:unit-of-work state) (:session-stream state) (:operator-stream state)
            (not (:identity state)))
        :background
        :else :unit))))

(defn- terminal-machine? [t] (contains? #{:succeeded :failed :aborted :cancelled} (get-in t [:machine :state])))

(declare stream-owner owner-chain job-type)

(def ^:private legacy-terminal
  "The machine state a Job with no machine — one started before Jobs were admitted, upcast from a
   legacy turn [history-folds] — is taken to have ended in, by its :status."
  {:completed :succeeded :failed :failed :cancelled :cancelled})

(defn- job-ended?
  "Whether Job `t` has ended: its machine terminal, or, for a Job with none, its :status."
  [t]
  (if (:machine t) (terminal-machine? t) (contains? legacy-terminal (:status t))))

(defn- legacy-machine
  "Job `t`, a Job with no machine given the terminal one its :status reads as, ended at `now`, so
   it is accounted exactly one row like any other [one-terminal-row]; a Job with one unchanged."
  [t now]
  (if (:machine t)
    t
    (assoc t :machine {:id (:id t) :state (legacy-terminal (:status t)) :opened-at (or now 0)
                       :admissions [] :attempts [] :requests [] :timeouts {}})))

(defn ^{:malli/schema [:=> [:cat :string :map] [:sequential :map]]}
  live-enclosures
  "Every Enclosure an Attempt of a not-yet-ended Job of stream `ws` recorded, read from its
   committed `state`: {:enclosure :ws :job :type :owners}, the owner chain and JobType by the
   rules a Job's AccountingRow is folded by, so a Job reads the same live as ended."
  [ws state]
  (let [owner (stream-owner state ws)]
    (for [[id t] (sort-by key (:jobs state))
          :when (not (terminal-machine? t))
          enc (distinct (concat (keep :enclosure (get-in t [:machine :attempts]))
                                (some-> (get-in t [:launch :enclosure]) vector)))]
      {:enclosure enc :ws ws :job id
       :type (or (get-in t [:machine :type]) (job-type t))
       :owners (owner-chain state t owner)})))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :int]]}
  session-up-since
  "When the Session whose stream state is `state` last came up: the first of its service Jobs
   opened after its previous down; nil when none was. The one reading its row's up time is taken
   from."
  [state]
  (let [prev (or (:down-at state) 0)
        opened (keep #(let [at (get-in % [:machine :opened-at])] (when (and at (> at prev)) at))
                     (vals (:jobs state)))]
    (when (seq opened) (apply min opened))))

(defn- session-up-ms
  "How long a Session was up when a down at `now` is committed against `state`; nil when it never
   came up."
  [state now]
  (when-let [since (session-up-since state)]
    (when now (max 0 (- now since)))))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :map] :map] [:sequential :map]]}
  accounting-events
  "One :job-accounted event for every Job of `after` whose machine `events` moved to a terminal
   state — each Job's one AccountingRow, folded as it terminates [one-terminal-row] — and one
   :session-accounted for a Session's committed down [session-row]. A Job's row folds the meter
   of every Attempt whose end was reported (`:attempt-metered` — its conversation, tokens and
   Enclosure usage); an Attempt metered after its Job's row was folded, as a cancelled Job's
   process that exits later is, amends that row with a :job-metered rather than being lost. A
   UnitOfWork's Job's row names the trigger whose fire opened it, and a review loop's Job its loop,
   round, role and attempt."
  [before after events command]
  (let [now   (or (:now command) (some :at events))
        owner (stream-owner after (:stream command))
        jobs  (for [[id t] (moved-jobs after before)
                    :when (and (job-ended? t) (not (job-ended? (get-in before [:jobs id]))))]
                [id (legacy-machine t now)])]
    (concat
     (for [[id t] (sort-by first jobs)
           :let [t (starved-ended t now)
                 trigger (get-in after [:unit-of-work :trigger])]]
       {:event :job-accounted :job id :at (or now 0)
        :row (job/accounting-row (cond-> (:machine t) (nil? (get-in t [:machine :type])) (assoc :type (job-type t)))
                                 (cond-> {:owners (owner-chain after t owner)
                                          :starved-ms (or (:starved-ms t) 0)
                                          :meters (vec (vals (sort (:meters t))))}
                                   now           (assoc :ended-at now)
                                   trigger       (assoc :trigger (str trigger))
                                   (:review t)   (assoc :review (:review t))))})
     ;; An Attempt metered after its Job's row was folded — the process of a Job its owner's end
     ;; cancelled, which exits later — amends that one row with what it spent.
     (for [{:keys [job attempt] :as e} events
           :when (= :attempt-metered (:event e))
           :let [t (get-in after [:jobs job])]
           :when (or (nil? t) (and (job-ended? t) (job-ended? (get-in before [:jobs job]))))]
       {:event :job-metered :job job :at (or now 0)
        ;; a Job no longer held is metered off the event, as its fold would have kept it
        :conversations (job/conversations job [(if t
                                                  (get-in t [:meters attempt])
                                                  (cond-> (select-keys e [:attempt :tokens :usage])
                                                    (:conversation e) (assoc :conversation (:conversation e))))])
        :usage (or (:usage e) {})})
     (when (and owner (some #(= :session-down (:event %)) events))
       (let [m (:measured command)]
         [{:event :session-accounted :session (:id owner) :at (or now 0)
           :row (job/session-row (:id owner) [owner]
                                 {:conversations (or (:conversations m) {}) :usage (or (:usage m) {})
                                  :unread (:unread m)
                                  :up-ms (or (:up-ms m) (session-up-ms before now) 0)})}])))))

(defmethod evolve :job-accounted [state _]
  ;; The row is the event's: the store keeps it where readers find rows. Nothing the core decides
  ;; reads it back from state.
  state)

(defmethod evolve :session-accounted [state _] state)

(defmethod evolve :job-metered [state _]
  ;; The amendment is the store's to apply to the row it keeps; nothing the core decides reads it.
  state)

(def unit-of-work-commands
  "The commands a UnitOfWork admits: its one unit's mechanics, and the records of what it did. Every
   other command is a workstream's."
  #{:record-provision-outcome :keep-provision-attempts :record-session-lost :record-session-runtime
    :start-job :record-outcome :append-record :admit-job :starve-job :unadmit-job :expire-job
    :record-attempt :record-stuck :open-job})

(def loop-commands
  "The commands a loop admits: the records of what it emits, and its end."
  #{:append-record :end-loop})

(def session-commands
  "The commands a Session's stream admits: its service Jobs opened, their Attempts recorded and
   ended, its chat's Enclosure and conversations recorded, which sessions it carries and which of
   them came up or went down, and its downs — and its opening again,
   which it refuses as already recorded."
  #{:open-session :open-job :record-attempt :record-outcome :commit-session-down
    :open-chat-enclosure :record-chat-conversation :record-session-member :record-session-member-left
    :record-session-beat :record-session-silence :record-session-stopped})

(def operator-commands
  "The commands a clutch's operator stream admits: its opening, the Jobs a person's verb opens
   under it — each admitted, starved or expired by the dispatcher, its Attempt recorded and ended —
   the conversations of the chats run in its Enclosure, and its days' rows."
  #{:open-operator :open-job :admit-job :starve-job :unadmit-job :expire-job :record-attempt :record-stuck
    :record-outcome :account-operator-day :record-chat-conversation
    ;; a landing a person runs for no workstream
    :admit-push :record-push-refused :record-hand-landing :answer-upgrade})

(defn- not-on-a-unit-of-work
  "Why `command` is refused on UnitOfWork state `state`, or nil when it admits it."
  [state {:keys [command unit]}]
  (cond
    (not (unit-of-work-commands command))                       {:reason :not-a-unit-of-work-command :command command}
    (and (= :start-job command) (nil? unit))          {:reason :a-unit-of-work-has-no-conductor}))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]} step
  "Decide `command` against `state`: [new-state events] when admitted, [state nil refusal] when not."
  [state command]
  (let [why (cond
              (:unit-of-work state)     (not-on-a-unit-of-work state command)
              (contains? state :running-sources)
              (when (not= :record-running-sources (:command command))
                {:reason :not-a-workstream :command (:command command)})
              (contains? state :running-release)
              (when (not= :record-running-release (:command command))
                {:reason :not-a-workstream :command (:command command)})
              (contains? state :project-triggers)
              (when (not= :record-triggers (:command command))
                {:reason :not-a-workstream :command (:command command)})
              (:session-stream state)
              (when-not (session-commands (:command command))
                {:reason :not-a-session-command :command (:command command)})
              (:operator-stream state)
              (when-not (operator-commands (:command command))
                {:reason :not-an-operator-command :command (:command command)})
              (:journal state) (when (not= :append-record (:command command))
                                 {:reason :not-a-journal-command :command (:command command)})
              (:loop state)    (when-not (loop-commands (:command command))
                                 {:reason :not-a-loop-command :command (:command command)})
              ;; A workstream admits no loop's commands, nor a loop's its: each kind its own.
              (and (#{:end-loop} (:command command)) (not (:loop state)))
              {:reason :not-a-loop :command (:command command)})
        {:keys [events refused]} (if why {:refused why} (decide state command))
        ;; No command takes a change out of the queue while its admitted push is unanswered: a
        ;; unit that stops being open would drop it (`landing-events`), so that is refused here,
        ;; whatever command does it.
        refused (or refused
                    (when (and (push-unanswered? state)
                               (let [after (reduce evolve state events)
                                     q     (:queued-landing after)]
                                 (and q (not= :open (get-in after [:units (:unit q) :status])))))
                      (:refused (refuse-push-begun state))))]
    (if refused
      [state nil refused]
      ;; what the landing queue owes comes first: the owner-ended cascade is read back off the facts
      ;; as a transaction's end (`nido.core.fold`)
      (let [events  (into (vec events) (landing-events state (reduce evolve state events) events (:now command)))
            events  (into events (owner-ended-events state events))
            folded  (reduce evolve state events)
            ;; the rows are folded off the Jobs as they ended, before any settled one leaves
            counted (into (vec (accounting-events state folded events command))
                          (settle-events state folded))]
        [(reduce evolve folded counted) (into events counted) nil]))))

;; ── the invariants, as data ──────────────────────────────────────────────────

(defn- first-waits-beside-rebase?
  "Whether active Job `waiting` is its unit's first, never admitted, and `rebase` the Job started as
   the rebase the unit owes (`:rebase-onto`), beside which it may wait."
  [state rebase waiting]
  (and (never-admitted? waiting)
       (some? (get-in rebase [:spec :rebase-onto]))
       (first-job? state (:unit waiting) (:id waiting))))

(defn- active-together?
  "Whether `ts`, active Jobs of one unit, may all be active at once: one Job; the unit's first,
   never admitted, beside the rebase its agent makes; or either of these beside the core's rebase
   or a step of the unit's queued landing, while none of them was ever admitted — a newer main can
   be noted while both still wait [waiting-jobs-bar-no-newer-rebase], and a landing goes before a
   turn that never began [landing-goes-before-a-waiting-turn]."
  [state ts]
  (let [core          (first (filter #(or (core-rebase? %) (landing-job? %)) ts))
        [a b & more]  (remove #(identical? core %) ts)]
    (and (or (nil? core) (every? never-admitted? (remove #(identical? core %) ts)))
         (empty? more)
         (or (nil? b) (first-waits-beside-rebase? state a b) (first-waits-beside-rebase? state b a)))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} violations
  "Every invariant `state` breaks, as data; empty when the state is legal. These are the rules the
   design states of every committed state (asks-equal-asked-jobs, operator-ask-lives-with-its-call,
   workstream-composes-units, attach-is-a-hold, conductor-hears-every-outcome), in the one form both the tests and core-store's
   constraints are checked against."
  [state]
  (let [jobs (vals (:jobs state))
        open  (awaiting-person state)]
    (concat
     (for [t jobs :when (not= (= :asked (:status t)) (some? (:call t)))]
       {:violation :ask-without-asked-job :job (:id t)})
     ;; A Job's :status and its machine are moved together by every evolve; a transition core-job
     ;; refused leaves the machine where it was (`move`), and this is where that shows rather than
     ;; the two quietly disagreeing about whether the Job has ended.
     (for [t jobs :when (and (:machine t)
                             (not= (contains? job-ended-statuses (:status t))
                                   (terminal-machine? t)))]
       {:violation :status-disagrees-with-machine :job (:id t)
        :status (:status t) :machine (get-in t [:machine :state])})
     ;; One active Job per unit, save Jobs never admitted that wait beside a rebase of it
     ;; (`active-together?`). Beside no rebase a waiting Job counts like any other, and a Job
     ;; admitted beside the core's rebase is a second [exclusive-not-capacity-store-uniqueness].
     (for [[u ts] (group-by :unit (filter #(active-statuses (:status %)) jobs))
           :when (and u (not (active-together? state ts)))]
       {:violation :unit-has-two-active-jobs :unit u})
     (when (> (count (filter #(and (conductor-job? %) (= :running (:status %))) jobs)) 1)
       [{:violation :conductor-has-two-running-jobs}])
     (for [a open, t (:binds a) :when (not= :asked (get-in state [:jobs t :status]))]
       {:violation :open-ask-binds-resolved-call :ask (:id a) :job t})
     (for [a open :when (and (empty? (:binds a)) (not (unbound-ask-kinds (:kind a))))]
       {:violation :open-ask-binds-nothing :ask (:id a)})
     (for [t jobs
           ;; a UnitOfWork's command Job owes no session: it runs where its spec says
           :when (and (:unit t) (= :running (:status t))
                      (not (and (:unit-of-work state) (command-spec? (:spec t)))))
           :let [s (get-in state [:units (:unit t) :session])]
           :when (or (not= :ready (:status s)) (not= (:cwd s) (get-in t [:spec :cwd])))]
       {:violation :unit-job-outside-its-session :job (:id t)})
     (for [[t as] (group-by identity (mapcat :binds open)) :when (> (count as) 1)]
       {:violation :call-bound-twice :job t})
     (for [u (vals (:units state)), t (active-jobs state (:id u)) :when (:held? u)]
       {:violation :held-unit-has-active-job :unit (:id u) :job (:id t)})
     (for [u (vals (:units state))
           :when (on-its-way? state (:id u))
           before (unmerged-predecessors state (:id u))]
       {:violation :landed-before-predecessor :unit (:id u) :waits-on before})
     (when (and (:closed? state) (some #(= :open (:status %)) (vals (:units state))))
       [{:violation :closed-with-open-unit}])
     (for [a open, u (concerned-units state a), t (active-jobs state u)
           :when (= :running (:status t))]
       {:violation :ask-concerns-a-running-unit :ask (:id a) :unit u :job (:id t)})
     (for [t jobs
           :when (and (conductor-job? t) (active-statuses (:status t)))
           id (keys (:hears t))
           :when (contains? (:inbox state) id)]
       {:violation :heard-twice :item id :job (:id t)})
     (when (and (:closed? state) (seq (:watches state)))
       [{:violation :closed-with-open-watch}])
     (when (> (count (:watches state)) max-watches)
       [{:violation :too-many-watches :count (count (:watches state))}])
     (for [[session n] (frequencies (keep (comp readiness-of :on) (vals (:watches state))))
           :when (> n 1)]
       (assoc session :violation :two-readiness-watches))
     (for [w (vals (:watches state))
           :when (not (and (int? (:lapses-at w)) (int? (:set-at w))
                           (<= (- (:lapses-at w) (:set-at w)) max-lapse-ms)))]
       {:violation :watch-lapse-out-of-bounds :watch (:id w)})
     (for [u (vals (:units state))
           :when (and (some core-rebase? (unended-jobs state (:id u)))
                      (> (count (unended-jobs state (:id u))) 1))]
       {:violation :rebased-under-a-running-job :unit (:id u)})
     (for [[u items] (group-by :unit (filter #(= :rebase-handed-over (:kind %)) (vals (:inbox state))))
           :when (> (count items) 1)]
       {:violation :rebase-handed-over-twice :unit u}))))
