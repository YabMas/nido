(ns nido.core.domain
  "The rules a workstream and its units of work change by, and a run by: what each may be, which
   commands a state admits, and what each yields.

   A workstream is the arc that composes units of work. A unit is one goal and its argument in one
   project. Agent work runs as turns, either for a unit or, with no unit, for the workstream's
   conductor. A turn that asks holds a pending call until a resolution is recorded for it. An
   operator ask is what the conductor puts to the person, and it is bound to one or more pending
   calls. Resolving a call does not restart the turn: it becomes :resolved, and resuming it is a
   command of its own, recorded before the resumption is attempted and admitted only once nothing
   else runs where it would. For a conductor turn that matters: the person may answer while
   another conductor turn runs, and the conductor still runs one turn at a time.

   Two pure functions carry everything:
     `decide` takes a state and a command to {:events [...]} or {:refused {:reason kw ...}}
     `evolve` folds one event into a state

   Every event records an input nido cannot recompute, such as a person's command, a turn's outcome
   or a conductor's decision. A consequence the fold can derive is never itself an event: holding a
   unit is one :unit-held event, and the fold cancels its turn and withdraws its asks. So a state is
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

   A run is the other kind of stream: one fire of a trigger, with no ledger, conductor, inbox, chat
   or operator ask. `:start-run` opens it with exactly one unit, named by the run's id, whose first
   turn is the trigger's and whose session is provisioned with the trigger's profile. Only that
   unit's mechanics are admitted on it — provisioning, its first turn, that turn's outcome. Its
   turn ending, or its session failing to come up, finishes the unit, and the run is over: its
   session is destroyed and nothing on it runs again. A run has nobody to ask, so an :asked
   outcome reported for its turn is recorded as a failure.

   A journal is the third: records only, kept across runs — no unit, turn, ask or identity.
   `:open-journal` makes an empty stream one. A record is any map with a keyword `:kind`, which
   is all the core reads of it: what each kind holds is its writer's to check. Records are
   appended, never changed, on a journal and on a run while its unit is open — what that run did —
   each naming the record seq its author read, so two authors racing are ordered and the later
   refused.

   A loop is the fourth: one review loop's run — a diff review, a baseline or a design round —
   keyed by its run id. `:open-loop` makes an empty stream one, naming the loop's workstream, kind
   and target; every event the loop emits is appended to it as a record, and `:end-loop` closes it
   with the loop's terminal status, after which it admits nothing. A loop run before loops were
   streams is brought in whole by `:import-loop`, opened, filled and ended in one command; only
   an import may name no workstream, since a loop that ran without one cannot be given one now.

   A workstream's review claim is part of its state: {:run-id :kind :target :lease-until}, the
   loop that holds the workstream's review. It holds while its lease is unexpired against the time
   the writer stamps on the command reading it, so a dead loop's claim lapses without anyone
   releasing it, and a claim that held when the core stopped resumes, at its start, with the lease
   it had left (`:resume-review-claim`), so it survives the core's own restarts. Opening a generation of the design
   is decided against the same state, and refused while a claim holds.

   Pure: no clock, no ids minted, no I/O. Ids and times arrive in commands."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]))

;; ── the state ────────────────────────────────────────────────────────────────

(def empty-state
  "A stream before its first event: a workstream until `:start-run` makes it a run."
  {:units         {}    ; unit-id -> {:id :project :goal :status #{:open :merged :retracted :finished}
                        ;             :held? bool :unknowns #{key} :landing? bool :session session
                        ;             :landing-refused-under n :landing-refusals [{:seq :step}]}
                        ; :landing-refused-under: the occurrence of the :merge grant held when a
                        ; :landing step refused or ejected was appended while the unit was open
                        ; (`landing-refused-under`); :landing-refusals: every such step, by its
                        ; ledger seq, so a reader can hear each once
                        ; session: {:status #{:none :ready :failed :stopped :destroyed :refused}
                        ;           :cwd str|nil :attempt {:id :want}|nil :detail}
                        ; :refused: its destroy was refused because its working copy is not the
                        ; session's own to remove; terminal, never attempted again
   :turns         {}    ; turn-id -> {:id :unit (nil = conductor) :status :spec :run
                        ;             :call :resolution :resolved-call :ended-by :detail :stuck :exited
                        ;             :ended-under-merge?}
                        ; :stuck {:run :reason}: the runner ended that run and saw it alive past its grace
                        ; :exited run: the latest run whose exit is recorded (every recorded outcome sets it)
                        ; :ended-under-merge? marks a unit turn that ended other than completed
                        ; while the workstream held the :merge grant and its unit had not merged —
                        ; a failed landing, which no later state can recompute (`under-merge`);
                        ; :merge-occurrence beside it names the grant held then.
                        ; :spec {:executor kw? :instructions str ...} is what the executor runs;
                        ; :run counts the turn's runs, 1 at start and one more per resumption, so
                        ; an outcome names the run it is for and a stale one is refused.
   :operator-asks {}    ; ask-id  -> {:id :binds #{turn-id} :concerns unit-id|nil :status :content}
   :landing-order #{}   ; #{[before after]}: `after` lands only once `before` has merged
   :inbox         {}    ; item-id -> what the conductor has yet to hear: a unit turn's outcome or
                        ; ask, a merge, a release, an unknown. A conductor turn hears items by
                        ; naming them when it starts, which takes them out; one that fails or is
                        ; cancelled puts them back, because it did not dispose of them.
   :inbox-seq     0     ; how many items the inbox has ever held, which numbers the next one
   :conductor-failures 0 ; conductor turns failed or cancelled since one last completed or asked,
                        ; not counting a run the host refused resources to (`exhausted?`)
   :conductor-exhaustions 0 ; conductor turns the host refused resources to, since one last
                        ; completed or asked; each defers the next wake (`:conductor-retry-at`)
   :conductor-retry-at nil ; epoch ms before which the conductor is not woken again, or nil
   :conductor-stopped? false ; a stop ask is open on the conductor; nothing wakes it until answered
   :grants        {}    ; grant kind -> {:by str :occurrence n}: what the person granted and has not
                        ; yet spent; :occurrence numbers the giving, so a spend can name the one it read
   :grant-seq     0     ; how many grants have ever been given, which numbers the next one
   ;; :notices     #{}  ; every notice id posted to the workstream, kept for its life, so a notice
                        ; is posted once (`:post-notice`). Absent until the first notice, so a
                        ; state that never had one reads as it did before notices were a kind.
;; :mains       {}   ; project -> {:commit :observed-at}: the newest main of the project noted on
                        ; the workstream (`:note-main-moved`), newest by :observed-at (epoch ms).
                        ; Absent until the first note, so a state that never had one reads as it did.
                        ; A unit carries :base, the commit it was last brought onto — or the main
                        ; its project had noted when it opened — and :rebase-failed, the commit its
                        ; last failed rebase was tried against; both absent until known.
   :chat          []    ; [{:id :from #{:person :conductor} :text :turn :images}] in the order posted;
                        ; :images, on a person's message that carried any, are their digests: the
                        ; bytes and media type are kept by digest outside the events (`nido.core.images`)
   :closed?       false
   :identity      nil   ; what the workstream is: {:project :external-refs :created-at :intake?
                        ; :facets? :title?}; nil until it is created or imported
   :ledger        []})  ; the work records' index rows, in seq order: {:seq :kind :at :ext ...}.
                        ; An entry's content is in its :entry-appended event, never in the state,
                        ; so every feed message about a workstream stays the size of its index.
                        ; A run's state also carries :run, its identity {:id :project :trigger :goal
                        ; :profile :payload :fired-at}: absent on a workstream, so a workstream's
                        ; state reads as it did before runs were a kind.
                        ; A journal's carries :journal {:project :name}, and it, a run's and a
                        ; loop's carry :record-count and :record-newest {kind seq}: each kind's
                        ; newest record. The records themselves are kept by (stream, seq) beside
                        ; the state, never in it.
                        ; A loop's carries :loop {:run-id :project :ws :kind :target :started-at
                        ; :imported?} and, once ended, :loop-end {:status :at :rounds}.
                        ; A workstream's :review-claim {:run-id :kind :target :lease-until} is the
                        ; loop that last took its review claim; it holds only while unexpired.
                        ; A workstream's :watches {id watch} are its open watches, each
                        ; {:id :on :why :by :set-at :lapses-at} (`parse-condition`), numbered by
                        ; :watch-seq, how many it has ever been set; absent until the first is set.
                        ; The `sources-stream`'s state is {:running-sources #{id}} beside
                        ; empty-state's keys, and admits nothing but `:record-running-sources`.

(def person-input-kinds
  "The inbox items that carry a person's input. A wake for an inbox holding one is never capped."
  #{:chat :ask-answered :blocker-answered :woken})

(def max-message-images
  "How many images one chat message may carry."
  4)

(def active-statuses
  "A turn in one of these statuses is active, so it counts against its unit. Only :running counts
   against the conductor's one turn at a time."
  #{:running :asked :resolved})

(defn- conductor-turn? [turn] (nil? (:unit turn)))

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :keyword]]} session-want
  "What unit `unit`'s session should be in `state`: :up, :stopped or :destroyed."
  [state unit]
  (cond
    (or (:closed? state) (:discarded? state)) :destroyed
    (= :open (:status unit))    :up
    ;; A run is over once its unit is: nothing will run in its session again.
    (:run state)                :destroyed
    :else                       :stopped))

(def ^:private reached
  "The session status each want is reached at."
  {:up :ready :stopped :stopped :destroyed :destroyed})

(declare active-turns)

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} sessions-owed
  "Every unit of `state` whose session is not what it should be and has no attempt pending, with
   the want: [{:unit :want}]. A failed bring-up is not owed again until it is retried: the
   conductor hears the failure and decides. A refused destroy is owed nothing ever again: the
   refusal is deterministic, and retrying it would only refuse again."
  [state]
  (for [u (sort-by :id (vals (:units state)))
        :let [want (session-want state u)
              {:keys [status attempt]} (:session u)]
        :when (and (nil? attempt)
                   (not= :refused status)
                   (not= (reached want) status)
                   ;; a session is never taken down under a turn still active in it
                   (or (= :up want) (empty? (active-turns state (:id u))))
                   (not (and (= :up want) (= :failed status)))
                   ;; nothing to stop or destroy where nothing was ever brought up
                   (not (and (not= :up want) (= :none status)))
                   (not (and (= :stopped want) (= :destroyed status))))]
    {:unit (:id u) :want want}))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} attempts-pending
  "Every provisioning attempt recorded and not yet resolved: [{:unit :attempt :want :project}], with
   :cwd once the session has one and :profile when the unit names the session profile to make it
   with."
  [state]
  (for [u (sort-by :id (vals (:units state)))
        :let [a (get-in u [:session :attempt])]
        :when a]
    (cond-> {:unit (:id u) :attempt (:id a) :want (:want a) :project (:project u)
             :cwd (get-in u [:session :cwd])}
      (:profile u) (assoc :profile (:profile u)))))

(defn- active-turns
  "The active turns of `unit-id`, or of the conductor when `unit-id` is nil."
  [state unit-id]
  (filter #(and (= unit-id (:unit %)) (active-statuses (:status %))) (vals (:turns state))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :keyword]]} code-held
  "Why a unit's turn may not change code on this workstream, or nil when it may: nido's recipe
   runs on it — the newer of its :activated and :deactivated entries is an :activated — and no
   design stands cleared, :design-not-cleared. A design stands cleared when a :design-cleared or
   :design-approved is newer than the newest :design and the newest :retraction. Read off the
   ledger's index, so the arc is judged in the one place every turn starts through."
  [state]
  (let [l      (:ledger state)
        newest (fn [kinds] (or (:seq (last (filter #(kinds (:kind %)) l))) 0))
        act    (last (filter #(#{:activated :deactivated} (:kind %)) l))]
    (when (= :activated (:kind act))
      (let [d (newest #{:design})
            c (newest #{:design-cleared :design-approved})]
        (when-not (and (pos? d) (> c d) (> c (newest #{:retraction})))
          :design-not-cleared)))))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} rebases-owed
  "The open units that owe a rebase onto their project's newest noted main, as [{:unit :project
   :onto}] by unit id: those whose project has a noted main their base differs from — a unit with
   no base included — and whose last failed rebase was not tried against it. One attempt per main
   commit: a failure recorded against the noted main discharges it until main moves again."
  [state]
  (vec (for [u (sort-by :id (vals (:units state)))
             :let [onto (get-in state [:mains (:project u) :commit])]
             :when (and onto (= :open (:status u))
                        (not= onto (:base u))
                        (not= onto (:rebase-failed u)))]
         {:unit (:id u) :project (:project u) :onto onto})))

(defn- owes-rebase? [state unit-id]
  (some #(= unit-id (:unit %)) (rebases-owed state)))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} first-turns-owed
  "The first turns owed: [{:unit :turn :spec}] for each open unit opened with a first turn — a
   trigger's instructions — whose session is ready, that no turn of it but one started as its
   rebase has started yet, and that owes no rebase: the first turn waits for the rebase, so it
   never runs on the main the unit is being moved off [first-turn-waits-for-the-rebase]."
  [state]
  (for [u (sort-by :id (vals (:units state)))
        :when (and (= :open (:status u)) (:first-turn u)
                   (= :ready (get-in u [:session :status]))
                   (not-any? #(and (= (:id u) (:unit %)) (not (get-in % [:spec :rebase-onto])))
                             (vals (:turns state)))
                   (not (owes-rebase? state (:id u))))]
    {:unit (:id u) :turn (str (:id u) " first") :spec (get-in u [:first-turn :spec])}))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} awaiting-person
  "The asks awaiting the person: exactly the open operator asks. A unit's call is never among
   them except through an open operator ask that binds it, so this is all a surface may show as
   needing the person."
  [state]
  (filter #(= :open (:status %)) (vals (:operator-asks state))))

(def machine-ask-kinds
  "The operator-ask kinds the machine raises about itself — a failure no decision was waiting on.
   The person answering one is what recovers it, but nothing in it asks them to decide anything:
   a surface shows it as an error, apart from what a person is asked."
  #{:conductor-stopped})

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} machine-ask?
  "Whether operator ask `a` is a machine-side failure (`machine-ask-kinds`), not a question."
  [a]
  (contains? machine-ask-kinds (:kind a)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} run-awaited?
  "Whether the core still awaits the end of turn `t`'s current run: the turn runs or was cancelled
   — a store that cancels a running turn leaves its run's process to end — and no exit of that run
   is recorded (`:exited`, which every recorded outcome of a run sets). An asked, resolved or
   finished turn recorded its run's exit. These are the runs a stuck report concerns, and the ones
   a starting daemon takes back."
  [t]
  (boolean (and (#{:running :cancelled} (:status t)) (not= (:run t) (:exited t)))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} stuck?
  "Whether turn `t`'s current run is stuck: the runner ended it and reported it alive past its
   kill grace (`:stuck`), and its exit is not recorded (`run-awaited?`). Derived from those two
   facts alone, so it reads the same whatever the turn's status or the workstream's closure."
  [t]
  (boolean (and (run-awaited? t) (= (:run t) (get-in t [:stuck :run])))))

(defn- waiting-memory?
  "Whether turn `t`'s current run is waiting for memory: launched, and not yet admitted by the
   host's memory gate (`:record-waiting`), so its agent has not started."
  [t]
  (boolean (and (:waiting-memory t) (= (:run t) (:waiting-memory t)) (run-awaited? t))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} stuck-run
  "The workstream's stuck run (`stuck?`) as {:turn :run :reason}, with the :unit when it has one,
   or nil. The one reading every surface's stuck mark comes from, through `activity`."
  [state]
  (when-let [t (first (filter stuck? (sort-by :id (vals (:turns state)))))]
    (cond-> {:turn (:id t) :run (:run t) :reason (get-in t [:stuck :reason])}
      (:unit t) (assoc :unit (:unit t)))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} activity
  "What the core is doing on a workstream whose state is `state`, as a surface reads it, or nil
   when it does nothing and is owed nothing: {:kind k}, with the :turn and :unit it concerns when
   there is one. Each kind outranks the ones after it:
     :asking    an operator ask awaits the person (`awaiting-person`): the next move is theirs.
                :failed? true when one of them is a machine failure (`machine-ask?`), whose move
                is a recovery, not an answer; :failure-only? as well when every one is, so
                nothing is asked of them
     :stuck     a turn's run was ended — it gave its final answer, passed its deadline or was
                cancelled — and its process lives on regardless (`stuck?`): nothing it does is
                read until it exits, so it is neither working nor deciding
     :waiting-memory
                a unit's turn, or the conductor's, has been launched and waits for the host's
                memory gate to admit it (`:record-waiting`): nothing of its agent runs yet
     :working   a unit's turn runs, or resumes with its call answered
     :deciding  the conductor runs or resumes, a unit's turn waits on the conductor's answer to
                its call, or the conductor is owed a wake: its inbox holds items
     :starting  an open unit's session is being brought up, or its first turn is owed
   Between a turn ending and the next starting, the core is owed a move it has not made yet;
   these kinds name that move, so a surface never reads a handover as nothing happening. A
   failed bring-up is not :starting: the conductor hears the failure, which is :deciding while
   it is owed. A closed workstream does nothing, except that a stuck run on it is still :stuck:
   closing ends no process, and only its recorded exit clears the reading. An ask outranks a stuck
   run, which it then carries as :stuck {:turn :unit}: a run cancelled because an ask about its
   unit opened is stuck still, and reads so beside the ask. :stuck and :failed? are set
   independently — a reader of :asking must accept either, both or neither."
  [state]
  (let [ts    (sort-by :id (vals (:turns state)))
        turn  (fn [pred] (first (filter pred ts)))
        of    (fn [k t] (cond-> {:kind k :turn (:id t)} (:unit t) (assoc :unit (:unit t))))
        units (filter #(= :open (:status %)) (sort-by :id (vals (:units state))))
        stuck (some-> (stuck-run state) (select-keys [:turn :unit]) (assoc :kind :stuck))]
    (if (or (:closed? state) (:discarded? state))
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

        (turn #(and (:unit %) (#{:running :resolved} (:status %))))
        (let [t (turn #(and (:unit %) (#{:running :resolved} (:status %))))]
          (of (if (waiting-memory? t) :waiting-memory :working) t))

        (turn #(and (conductor-turn? %) (#{:running :resolved} (:status %))))
        (let [t (turn #(and (conductor-turn? %) (#{:running :resolved} (:status %))))]
          (of (if (waiting-memory? t) :waiting-memory :deciding) t))

        (turn #(and (:unit %) (= :asked (:status %))))
        (of :deciding (turn #(and (:unit %) (= :asked (:status %)))))

        (seq (:inbox state))
        {:kind :deciding}

        (some #(not (#{:ready :failed} (get-in % [:session :status]))) units)
        {:kind :starting :unit (:id (first (filter #(not (#{:ready :failed} (get-in % [:session :status]))) units)))}

        (seq (first-turns-owed state))
        {:kind :starting :unit (:unit (first (first-turns-owed state)))}))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :keyword]]} run-status
  "Where run `state` stands: :starting until its turn starts, :running while it runs, then :done,
   :failed or :cancelled as its turn ended — :failed too when its session never came up. Nil on a
   workstream."
  [state]
  (when-let [{:keys [id]} (:run state)]
    (let [u (get-in state [:units id])
          t (first (vals (:turns state)))]
      (cond
        (= :open (:status u)) (if t :running :starting)
        t                     (case (:status t) :completed :done :cancelled :cancelled :failed)
        :else                 :failed))))

(defn- binding-ask
  "The open operator ask that binds `turn-id`'s pending call, or nil."
  [state turn-id]
  (first (filter #(contains? (:binds %) turn-id) (awaiting-person state))))

(defn- concerned-units
  "The units operator ask `ask` holds still: the unit it names, or every unit of the workstream
   when it names none, and the units whose calls it binds."
  [state ask]
  (if (= :conductor-stopped (:kind ask))
    #{}
    (into (if-let [u (:concerns ask)] #{u} (set (keys (:units state))))
          (keep #(get-in state [:turns % :unit]) (:binds ask)))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  concerns-open-ask?
  "Whether an open operator ask holds unit `unit-id` still: one naming it, one naming no unit —
   which holds the whole workstream — or one binding a call of its turns. The one reading of it,
   for the core's own refusals and for whoever asks whether a unit waits on the person."
  [state unit-id]
  (some #(contains? (concerned-units state %) unit-id) (awaiting-person state)))

;; ── the fold ─────────────────────────────────────────────────────────────────

(defn- resolve-call
  "The turn `turn-id` with its pending call resolved by `resolution`, waiting to be resumed. Only an
   asked turn changes, so a turn already cancelled by a takeover stays cancelled."
  [state turn-id resolution]
  (if (= :asked (get-in state [:turns turn-id :status]))
    (update-in state [:turns turn-id] #(-> % (assoc :status :resolved :resolution resolution
                                                    :resolved-call (get-in % [:call :id]))
                                           (dissoc :call)))
    state))

(defn- hear-later
  "`item` put in the conductor's inbox, under an id no other item of the workstream has had."
  [state item]
  (let [n (inc (:inbox-seq state 0))
        id (str "#" n " " (name (:kind item)))]
    (-> state
        (assoc :inbox-seq n)
        (assoc-in [:inbox id] (assoc item :id id)))))

(defn- turn-ended-item [{:keys [id unit run]} outcome actions-unknown?]
  (cond-> {:kind :turn-ended :unit unit :turn id :run run :outcome outcome}
    actions-unknown? (assoc :actions-unknown? true)))

(defn- under-merge
  "`state` with unit turn `turn-id`, which is ending as `outcome`, marked :ended-under-merge? when it
   ends other than completed while the workstream holds the :merge grant and its unit has not
   merged: a failed landing. Marked by the fold that ends it, because the grant records no time and
   leaves :grants once spent or the unit merges, so no later state can tell. The mark carries the
   occurrence of the grant held then (:merge-occurrence), so a reader can tell a failure of the
   grant held now from one of a grant since spent and given again."
  [state turn-id outcome]
  (let [{:keys [unit]} (get-in state [:turns turn-id])]
    (cond-> state
      (and unit
           (not= :completed outcome)
           (contains? (:grants state) :merge)
           (not= :merged (get-in state [:units unit :status])))
      (update-in [:turns turn-id] assoc
                 :ended-under-merge? true
                 :merge-occurrence (get-in state [:grants :merge :occurrence])))))

(defn- failed-landing-step
  "The step ledger entry `row` with `content` records when it is a landing step that failed — a
   :landing entry whose content reads `:step :refused`, or `:step :ejected` (its PR pulled from the
   merge queue without merging) — else nil. Content that does not read is no failure."
  [row content]
  (when (and (= :landing (:kind row)) (string? content))
    (#{:refused :ejected} (:step (try (edn/read-string content) (catch Exception _ nil))))))

(defn- landing-refused-under
  "`state` with every open unit marked :landing-refused-under the occurrence of the :merge grant
   held, and the step added to its :landing-refusals, when ledger entry `row` records a landing step
   refused or ejected while the grant is held: the other half of a failed landing, marked by the
   fold that appends it for the reason `under-merge` gives."
  [state row content]
  (let [held (get-in state [:grants :merge :occurrence])
        step (failed-landing-step row content)]
    (if (and held step)
      (reduce (fn [s [id u]]
                (cond-> s
                  (= :open (:status u))
                  (-> (assoc-in [:units id :landing-refused-under] held)
                      (update-in [:units id :landing-refusals] (fnil conj [])
                                 {:seq (:seq row) :step step}))))
              state (:units state))
      state)))

(defn- close-ask
  "Close operator ask `ask-id` as `status`, and resolve every call it binds with `resolution`."
  [state ask-id status resolution]
  (let [ask (get-in state [:operator-asks ask-id])]
    (reduce #(resolve-call %1 %2 resolution)
            (assoc-in state [:operator-asks ask-id :status] status)
            (:binds ask))))

(defmulti ^{:malli/schema [:=> [:cat :map :map] :map]} evolve
  "Fold one event into a state. Total over the event kinds `decide` yields; an event decide
   would have refused is never in a ledger, so evolve does not re-check it."
  (fn [_state event] (:event event)))

(defmethod evolve :unit-opened [state {:keys [unit project goal session-cwd trigger first-turn]}]
  ;; :session-cwd is no longer admitted; a unit folded from an event that adopted one keeps it.
  (let [noted (get-in state [:mains project :commit])]
    (assoc-in state [:units unit] (cond-> {:id unit :project project :goal goal :status :open
                                           :held? false :unknowns #{} :landing? false
                                           :session (if session-cwd
                                                      {:status :ready :cwd session-cwd}
                                                      {:status :none})}
                                    trigger     (assoc :trigger trigger)
                                    first-turn  (assoc :first-turn first-turn)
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
        (assoc :record-count (count rs))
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

(defmethod evolve :loop-ended [state {:keys [status at rounds]}]
  (assoc state :loop-end (cond-> {:status status} at (assoc :at at) rounds (assoc :rounds rounds))))

(defmethod evolve :review-claim-taken [state {:keys [claim]}]
  (assoc state :review-claim claim))

(defmethod evolve :review-claim-renewed [state {:keys [lease-until]}]
  (assoc-in state [:review-claim :lease-until] lease-until))

(defmethod evolve :review-claim-released [state _]
  (dissoc state :review-claim))

(defmethod evolve :run-started [state {:keys [run spec]}]
  (-> state
      (assoc :run run)
      (evolve {:event :unit-opened :unit (:id run) :project (:project run) :goal (:goal run)
               :trigger (:trigger run) :first-turn {:spec spec}})
      (cond-> (:profile run) (assoc-in [:units (:id run) :profile] (:profile run)))))

(defmethod evolve :unit-finished [state {:keys [unit]}]
  ;; Its turn's outcome is heard by no conductor: a finished run owes nobody a decision, and an
  ;; item left in the inbox would wake one the moment the workstream reopened.
  (-> state
      (assoc-in [:units unit :status] :finished)
      (update :inbox #(into {} (remove (fn [[_ item]] (= unit (:unit item)))) %))))

(defmethod evolve :provision-attempted [state {:keys [unit attempt want]}]
  (assoc-in state [:units unit :session :attempt] {:id attempt :want want}))

(defmethod evolve :provision-recorded [state {:keys [unit outcome cwd writable detail unit-ready?]}]
  (let [want (get-in state [:units unit :session :attempt :want])
        status (case outcome :failed :failed :refused :refused (reached want))]
    (cond-> (update-in state [:units unit :session]
                       #(cond-> (-> % (dissoc :attempt :detail) (assoc :status status))
                          ;; Only an :up that came up sets it; a ledger whose other outcomes
                          ;; carried one folds without it.
                          (and cwd (= :done outcome) (= :up want)) (assoc :cwd cwd)
                          ;; The dirs a held turn may still edit, as the :up gave them: opaque
                          ;; paths, replaced whole by every :up so a session brought up again
                          ;; holds what that :up said and nothing an earlier one did.
                          (and (= :done outcome) (= :up want)) (as-> s (if (seq writable)
                                                                         (assoc s :writable (vec writable))
                                                                         (dissoc s :writable)))
                          detail (assoc :detail detail)))
      ;; A run has no conductor to hear a failure; one whose session never came up is over.
      (and (:run state) (= :failed outcome) (= :up want)) (assoc-in [:units unit :status] :finished)
      (and (not (:run state)) (= :failed outcome)) (hear-later {:kind :session-failed :unit unit :want want :detail detail})
      (and (not (:run state)) unit-ready?)         (hear-later {:kind :unit-ready :unit unit}))))

(defmethod evolve :session-lost [state {:keys [unit]}]
  ;; Its worktree is kept: bringing the session up again is bringing up the same one.
  (update-in state [:units unit :session] #(-> % (assoc :status :none) (dissoc :detail))))

(defmethod evolve :provision-retried [state {:keys [unit]}]
  (update-in state [:units unit :session] #(-> % (assoc :status :none) (dissoc :detail))))

(defmethod evolve :unit-goal-retracted [state {:keys [unit]}]
  (assoc-in state [:units unit :status] :retracted))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} exhausted?
  "Whether a turn's ending `detail` says the host refused its run resources — a process or thread
   it could not start. Such a run says nothing about the turn's work, so it is retried later rather
   than counted as the conductor failing."
  [detail]
  (= :resource-exhausted (:reason detail)))

(defn ^{:malli/schema [:=> [:cat :int] :int]} exhaustion-backoff-ms
  "How long the conductor waits before its next wake after its `n`th consecutive exhausted turn:
   30s doubling, at most 15 minutes. The host's limit is shared, so waking at once only adds to
   what exhausted it."
  [n]
  (min (* 15 60 1000) (* 30 1000 (bit-shift-left 1 (min 10 (max 0 (dec n)))))))

(defn- conductor-settled [state]
  (assoc state :conductor-failures 0 :conductor-exhaustions 0 :conductor-retry-at nil))

(defn- conductor-exhausted [state detail]
  (let [n (inc (:conductor-exhaustions state 0))]
    (assoc state :conductor-exhaustions n
           :conductor-retry-at (some-> (:at detail) (+ (exhaustion-backoff-ms n))))))

(defmethod evolve :turn-started [state {:keys [turn unit spec hears]}]
  (let [heard (select-keys (:inbox state) hears)]
    (-> state
        (assoc-in [:turns turn] (cond-> {:id turn :unit unit :status :running :spec spec :run 1
                                         ;; Its place among the workstream's turns, by start —
                                         ;; what tells a unit's latest turn; turns are never removed.
                                         :started (count (:turns state))}
                                  (nil? unit) (assoc :hears heard)))
        (update :inbox #(apply dissoc % hears)))))

(defmethod evolve :turn-asked [state {:keys [turn call]}]
  (let [{:keys [unit run]} (get-in state [:turns turn])]
    (cond-> (update-in state [:turns turn] assoc :status :asked :call call :exited run)
      unit       (hear-later {:kind :turn-asked :unit unit :turn turn :run run})
      (nil? unit) conductor-settled)))

(defmethod evolve :turn-resumed [state {:keys [turn]}]
  (update-in state [:turns turn] #(-> % (assoc :status :running) (update :run inc))))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]} run-unknown-key
  "The unknown a turn's run leaves on its unit when what the run did cannot be known."
  [turn run]
  (str "turn " turn " run " run))

(defmethod evolve :turn-ended [state {:keys [turn outcome detail actions-unknown?]}]
  (let [{:keys [unit run hears] :as t} (get-in state [:turns turn])
        disposed? (= :completed outcome)]
    (cond-> (-> state
                (update-in [:turns turn] #(cond-> (assoc % :status outcome :exited run)
                                            detail (assoc :detail detail)))
                (under-merge turn outcome))
      (and actions-unknown? unit)
      (update-in [:units unit :unknowns] conj (run-unknown-key turn run))

      (and unit (:run state)) (assoc-in [:units unit :status] :finished)

      (and unit (not (:run state))) (hear-later (turn-ended-item t outcome actions-unknown?))

      (and (nil? unit) disposed?)       conductor-settled
      (and (nil? unit) (not disposed?)) (update :inbox merge hears)
      (and (nil? unit) (not disposed?) (exhausted? detail))       (conductor-exhausted detail)
      (and (nil? unit) (not disposed?) (not (exhausted? detail))) (update :conductor-failures inc))))

(defmethod evolve :turn-stuck [state {:keys [turn run reason]}]
  (assoc-in state [:turns turn :stuck] {:run run :reason reason}))

(defmethod evolve :turn-waiting [state {:keys [turn run waiting?]}]
  (if waiting?
    (assoc-in state [:turns turn :waiting-memory] run)
    (update-in state [:turns turn] dissoc :waiting-memory)))

(defmethod evolve :turn-exited [state {:keys [turn run]}]
  ;; A store-cancelled turn's run ended: its exit is recorded, and it stays cancelled.
  (assoc-in state [:turns turn :exited] run))

(defmethod evolve :call-answered [state {:keys [turn answer]}]
  (resolve-call state turn {:answered answer}))

(defmethod evolve :call-returned [state {:keys [turn instructions]}]
  (resolve-call state turn {:returned instructions}))

(defmethod evolve :operator-ask-raised [state {:keys [ask binds concerns content]}]
  ;; An ask is a halt for what it concerns: in the same commit, every running turn of a unit it
  ;; holds still is cancelled, and the conductor hears so. Asked and resolved turns already halt.
  (let [state (assoc-in state [:operator-asks ask] {:id ask :binds (set binds) :concerns concerns
                                                    :status :open :content content})
        held  (concerned-units state (get-in state [:operator-asks ask]))
        running (filter #(and (contains? held (:unit %)) (= :running (:status %))) (vals (:turns state)))]
    (reduce (fn [s t] (-> s
                          (update-in [:turns (:id t)] assoc :status :cancelled :ended-by :concerned-ask)
                          (under-merge (:id t) :cancelled)
                          (hear-later (turn-ended-item t :cancelled false))))
            state running)))

(defn- person-closed-ask
  "After the person closed operator ask `ask-id`: a stop ask lifts the conductor's stop; any other
   is heard by the conductor as the person's input — with `answer`, the value they answered it
   with, when they answered it. The value is carried for the conductor to read; nothing here reads
   its content."
  [state ask-id how answer]
  (if (= :conductor-stopped (get-in state [:operator-asks ask-id :kind]))
    (conductor-settled (assoc state :conductor-stopped? false))
    (hear-later state (cond-> {:kind :ask-answered :ask ask-id :how how}
                        (some? answer) (assoc :answer answer)))))

(defmethod evolve :operator-ask-answered [state {:keys [ask answer by]}]
  (cond-> (close-ask state ask :answered {:answered answer})
    (= :person by) (person-closed-ask ask :answered answer)))

(defmethod evolve :operator-ask-withdrawn [state {:keys [ask reason by]}]
  (cond-> (close-ask state ask :withdrawn {:refused reason})
    (= :person by) (person-closed-ask ask :withdrawn nil)))

(defmethod evolve :conductor-stop-raised [state {:keys [ask content]}]
  (-> state
      (assoc :conductor-stopped? true)
      (assoc-in [:operator-asks ask] {:id ask :kind :conductor-stopped :binds #{} :concerns nil
                                      :status :open :content content})))

(defmethod evolve :grant-given [state {:keys [grant by]}]
  ;; A landing granted is the conductor's to direct: nothing else tells a unit to land. Each giving
  ;; is numbered, so a send-back can spend the one it read held and no grant given since.
  (cond-> (let [n (inc (:grant-seq state 0))]
            (-> state
                (assoc :grant-seq n)
                (assoc-in [:grants grant] {:by by :occurrence n})))
    (= :merge grant) (hear-later {:kind :landing-granted :by by})))

(defmethod evolve :grant-spent [state {:keys [grant]}]
  (update state :grants dissoc grant))

(defmethod evolve :chat-posted [state {:keys [message text images]}]
  ;; :images only when the message carried any, so a message recorded before images folds as it did.
  (-> state
      (update :chat (fnil conj []) (cond-> {:id message :from :person :text text}
                                     (seq images) (assoc :images (vec images))))
      (hear-later (cond-> {:kind :chat :message message :text text}
                    (seq images) (assoc :images (vec images))))))

(defmethod evolve :chat-replied [state {:keys [message text turn]}]
  (update state :chat (fnil conj []) {:id message :from :conductor :text text :turn turn}))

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

(defmethod evolve :unit-held [state {:keys [unit]}]
  ;; The hold's one commit: the unit is held, its active turn is cancelled by takeover, a pending
  ;; call is closed as taken over, and every open operator ask binding one of its calls is
  ;; withdrawn, which resolves that ask's sibling calls with a refusal.
  (let [unit-turns (set (map :id (active-turns state unit)))
        withdrawn  (filter #(seq (set/intersection unit-turns (:binds %))) (awaiting-person state))
        state      (reduce #(close-ask %1 (:id %2) :withdrawn {:refused :taken-over}) state withdrawn)]
    (reduce (fn [s t] (-> s
                          (update-in [:turns t] #(-> % (assoc :status :cancelled :ended-by :takeover)
                                                     (dissoc :call)))
                          (under-merge t :cancelled)
                          (hear-later (turn-ended-item (get-in s [:turns t]) :cancelled false))))
            (assoc-in state [:units unit :held?] true)
            unit-turns)))

(defmethod evolve :unit-released [state {:keys [unit]}]
  (-> state
      (assoc-in [:units unit :held?] false)
      (hear-later {:kind :unit-released :unit unit})))

(defmethod evolve :unknown-recorded [state {:keys [unit key]}]
  (-> state
      (update-in [:units unit :unknowns] conj key)
      (hear-later {:kind :unknown :unit unit :key key})))

(defmethod evolve :unknown-settled [state {:keys [unit key]}]
  (update-in state [:units unit :unknowns] disj key))

(defmethod evolve :landing-order-set [state {:keys [pairs]}]
  (assoc state :landing-order (set pairs)))

(defmethod evolve :landing-begun [state {:keys [unit]}]
  (assoc-in state [:units unit :landing?] true))

(defmethod evolve :unit-merged [state {:keys [unit]}]
  (-> state
      (update-in [:units unit] assoc :status :merged :landing? false)
      (update :grants dissoc :merge)
      (hear-later {:kind :unit-merged :unit unit})))

(defmethod evolve :main-moved-noted [state {:keys [project commit observed-at holding]}]
  (let [changed? (not= commit (get-in state [:mains project :commit]))
        s (reduce (fn [s u] (if (= project (get-in s [:units u :project]))
                              (assoc-in s [:units u :base] commit)
                              s))
                  (assoc-in state [:mains project] {:commit commit :observed-at observed-at})
                  holding)]
    (if-not changed?
      s
      ;; One unheard :main-moved item per project, naming the newest main: an older one is moot.
      (let [s (update s :inbox #(into {} (remove (fn [[_ i]] (and (= :main-moved (:kind i))
                                                                   (= project (:project i)))))
                                      %))]
        (cond-> s
          (some #(= project (:project %)) (rebases-owed s))
          (hear-later {:kind :main-moved :project project :commit commit}))))))

(defmethod evolve :rebase-recorded [state {:keys [unit onto]}]
  (assoc-in state [:units unit :base] onto))

(defmethod evolve :rebase-failure-recorded [state {:keys [unit onto]}]
  (assoc-in state [:units unit :rebase-failed] onto))

(defmethod evolve :workstream-created [state {:keys [identity]}]
  (assoc state :identity identity))

(defmethod evolve :identity-revised [state {:keys [changes]}]
  (update state :identity
          #(reduce-kv (fn [i k v] (if (nil? v) (dissoc i k) (assoc i k v))) % changes)))

(defmethod evolve :workstream-discarded [state _]
  (assoc state :discarded? true))

(defmethod evolve :entry-appended [state {:keys [row content]}]
  (-> state
      (update :ledger (fnil conj []) row)
      (landing-refused-under row content)))

;; A blocker answer's wake is its own event, so an :entry-appended recorded before it existed
;; folds as it always did: only new decisions yield one.
(defmethod evolve :blocker-answer-heard [state {:keys [seq]}]
  (hear-later state {:kind :blocker-answered :seq seq}))

(defmethod evolve :conductor-woken [state {:keys [by]}]
  (hear-later state {:kind :woken :by by}))

(defmethod evolve :workstream-closed [state _]
  ;; Its watches end with it, delivered to nobody: a closed workstream's conductor is woken by nothing.
  (-> state (assoc :closed? true) (dissoc :watches)))

(defmethod evolve :workstream-reopened [state _]
  (assoc state :closed? false))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :map]} fold
  "The state `events` fold to, from the empty workstream."
  [events]
  (reduce evolve empty-state events))

;; ── deciding ─────────────────────────────────────────────────────────────────

(declare recorded? latest-seq)

(defn- refuse [reason & {:as data}] {:refused (merge {:reason reason} data)})
(defn- accept [& events] {:events (vec events)})

(defn- unit-blocker
  "Why no turn may start on `unit-id` now, or nil when one may. The first that applies wins, in
   the order a person reading the refusal would want them."
  [state unit-id]
  (let [unit (get-in state [:units unit-id])]
    (cond
      (nil? unit)                          :no-such-unit
      (not= :open (:status unit))          :unit-not-open
      (:held? unit)                        :unit-held
      (seq (:unknowns unit))               :unit-has-unknowns
      (seq (active-turns state unit-id))   :unit-has-active-turn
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

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:sequential :string]]} ask-problems
  "The question-form problems of an ask's `content` — its headline `question` and each entry of its
   `questions` — each an instruction naming its field: one line of at most `question-max`
   characters ending in '?'. Empty when every question is well formed."
  [content]
  (vec (concat
        (when-let [p (question-problem (:question content))]
          [(str "`question` " p)])
        (keep-indexed (fn [i e]
                        (when-let [p (question-problem (when (map? e) (:question e)))]
                          (str "`questions` entry " (inc i) " (its `question`) " p)))
                      (:questions content)))))

(defn- decision-problems
  "Why `content` does not put a decision to the person, each an instruction naming its field:
   the question-form problems (`ask-problems`), the context its answer depends on missing, or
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
   names none, leaving it to the runner's default. An executor is an opaque keyword here."
  [{:keys [executor instructions]}]
  (and (string? instructions) (or (nil? executor) (keyword? executor))))

(defmethod decide :open-unit [state {:keys [unit project goal session-cwd trigger first-turn]}]
  (cond
    ;; A unit's session is the core's to provision: its cwd is set only by an :up outcome. One
    ;; opened over a working copy the core did not make is one its destroy could not tell apart.
    (some? session-cwd)                    (refuse :session-cwd-not-accepted)
    (:closed? state)                       (refuse :workstream-closed)
    (contains? (:units state) unit)        (refuse :unit-exists :unit unit)
    (or (nil? project) (nil? goal))        (refuse :unit-needs-project-and-goal)
    (and first-turn (not (spec-admitted? (:spec first-turn))))
    (refuse :turn-needs-instructions)
    :else (accept (cond-> {:event :unit-opened :unit unit :project project :goal goal}
                    trigger     (assoc :trigger trigger)
                    first-turn  (assoc :first-turn first-turn)))))

(defmethod decide :start-run [state {:keys [run spec]}]
  (let [{:keys [id project goal]} run]
    (cond
      (not= empty-state state)                (refuse :stream-not-empty)
      (not (and (string? id) (string? project) (string? goal)))
      (refuse :run-needs-id-project-and-goal)
      (not (spec-admitted? spec))
      (refuse :turn-needs-instructions)
      :else (accept {:event :run-started
                     :run (select-keys run [:id :project :trigger :goal :profile :payload :fired-at])
                     :spec spec}))))

(defmethod decide :open-journal [state {:keys [journal]}]
  (cond
    (not= empty-state state)                                    (refuse :stream-not-empty)
    (not (and (string? (:project journal)) (string? (:name journal)))) (refuse :journal-needs-project-and-name)
    :else (accept {:event :journal-opened :journal journal})))

(defmethod decide :append-record [state {:keys [record after]}]
  (let [n (record-count state)]
    (cond
      (not (or (:journal state) (:run state) (:loop state))) (refuse :records-are-a-journals-or-a-runs)
      (and (:run state) (not= :open (get-in state [:units (:id (:run state)) :status])))
      (refuse :run-is-over)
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
    (not (string? (:run-id lp)))                      :loop-needs-a-run-id
    (not (string? (:project lp)))                     :loop-needs-a-project
    (not (loop-kinds (:kind lp)))                     :loop-needs-a-kind
    (and ws? (not (string? (:ws lp))))                :loop-needs-a-workstream
    (and (some? (:ws lp)) (not (string? (:ws lp))))   :loop-workstream-is-a-string))

(defmethod decide :open-loop [state {:keys [loop]}]
  (cond
    (not= empty-state state) (refuse :stream-not-empty)
    (loop-malformed loop true) (refuse (loop-malformed loop true))
    :else (accept {:event :loop-opened
                   :loop (select-keys loop [:run-id :project :ws :kind :target :started-at :pid])})))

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
                    :loop (assoc (select-keys loop [:run-id :project :ws :kind :target :started-at])
                                 :imported? true)}]
                  (map-indexed (fn [i r] {:event :record-appended :record r :seq (inc i)}) records)
                  [(cond-> {:event :loop-ended :status status}
                     at (assoc :at at) rounds (assoc :rounds rounds))]))))

(defn ^{:malli/schema [:=> [:cat :map :int] [:maybe :map]]} review-claim
  "The review claim that holds on workstream `state` at epoch ms `now`: its :review-claim while
   the lease is unexpired, else nil."
  [state now]
  (when-let [c (:review-claim state)]
    (when (> (:lease-until c) now) c)))

(defn- claim-command-malformed [{:keys [run-id now lease-ms]} lease?]
  (cond
    (not (string? run-id))                      :claim-needs-a-run-id
    (not (int? now))                            :claim-needs-the-time
    (and lease? (not (pos-int? lease-ms)))      :claim-needs-a-lease))

(defmethod decide :take-review-claim [state {:keys [run-id kind target now lease-ms] :as cmd}]
  (let [held (when (int? now) (review-claim state now))]
    (cond
      (not (recorded? state))                    (refuse :no-such-workstream)
      (claim-command-malformed cmd true)         (refuse (claim-command-malformed cmd true))
      (not (loop-kinds kind))                    (refuse :claim-needs-a-kind)
      ;; A taker that already holds it is answered as granted again: a reply lost on the way and
      ;; asked for under a new key must not read as a refusal by itself.
      (and held (= run-id (:run-id held)))
      (accept {:event :review-claim-renewed :lease-until (+ now lease-ms)})
      held (refuse :claim-held :holder held :same-work? (and (= kind (:kind held))
                                                             (= target (:target held))))
      :else (accept {:event :review-claim-taken
                     :claim {:run-id run-id :kind kind :target target
                             :lease-until (+ now lease-ms)}}))))

;; The holder the state still names is granted its renewal even after its lease ran out: nobody
;; took the claim meanwhile, and a holder whose host slept through its lease is alive. A dead
;; holder never renews, so the lease still frees the workstream from it.
(defmethod decide :renew-review-claim [state {:keys [run-id now lease-ms] :as cmd}]
  (cond
    (claim-command-malformed cmd true)           (refuse (claim-command-malformed cmd true))
    (not= run-id (get-in state [:review-claim :run-id]))
    (refuse :claim-not-held :holder (review-claim state now))
    :else (accept {:event :review-claim-renewed :lease-until (+ now lease-ms)})))

;; The core cannot hear a renewal while it is stopped, so a stop would otherwise end every claim
;; whose lease ran out before the core served again, holder alive or not. Its start resumes each
;; claim that held at the stop with the lease it had left then, before anything else can be decided.
(defmethod decide :resume-review-claim [state {:keys [stopped-at now]}]
  (let [c (:review-claim state)]
    (cond
      (not (and (int? stopped-at) (int? now)))   (refuse :claim-needs-the-time)
      (not (and c (> (:lease-until c) stopped-at))) (refuse :claim-not-held-at-stop)
      :else (accept {:event :review-claim-renewed
                     :lease-until (+ now (- (:lease-until c) stopped-at))}))))

(defmethod decide :release-review-claim [state {:keys [run-id]}]
  (cond
    (not (string? run-id))                              (refuse :claim-needs-a-run-id)
    (not= run-id (get-in state [:review-claim :run-id])) (refuse :claim-not-held)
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
  "How many watches one workstream may hold open at once."
  8)

(def ^{:malli/schema :int} default-lapse-ms
  "How long after it is set a watch lapses when its setter names no lapse."
  (* 24 60 60 1000))

(def ^{:malli/schema :int} max-lapse-ms
  "The longest a watch may wait before it lapses."
  (* 7 24 60 60 1000))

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

(defn- readiness?
  "Whether `on` waits for a unit's session of the watching workstream to be ready."
  [on]
  (and (= :session (:kind on)) (= :ready (:status on)) (nil? (:ws on))))

(defn- open-readiness
  "The open watch on `state` waiting for unit `unit`'s session to be ready, or nil."
  [state unit]
  (first (filter #(and (readiness? (:on %)) (= unit (get-in % [:on :unit]))) (vals (:watches state)))))

(defn- condition-observed
  "What workstream `state` shows of core-decided condition `on` at epoch ms `now` when it holds —
   a map saying what was seen — else nil. `on`'s :ws is not read: `state` is the workstream it is
   decided over."
  [state on now]
  (case (:kind on)
    :review-claim-free (when-not (review-claim state now)
                         (if-let [c (:review-claim state)]
                           {:review-claim :lapsed :run-id (:run-id c) :lease-until (:lease-until c)}
                           {:review-claim :free}))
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
   ({ws state}) can come to fire with no commit to say so — its lapse, a :time condition's moment,
   the end of the review claim's lease a :review-claim-free waits on, read in the state of the
   workstream it names (its own when it names none) — or nil."
  [states now]
  (some->> (for [[_ st] states
                 w (vals (:watches st))
                 :let [on (:on w)]
                 t (concat [(:lapses-at w)]
                           (when (= :time (:kind on)) [(:at on)])
                           (when (= :review-claim-free (:kind on))
                             [(get-in (if (:ws on) (get states (:ws on)) st) [:review-claim :lease-until])]))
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
        taken  (when (and parsed (readiness? parsed)) (open-readiness state (:unit parsed)))]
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
      (= :lapsed how)
      (if (>= now (:lapses-at w))
        (accept {:event :watch-fired :watch watch :how :lapsed})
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
      :else (accept {:event :watch-fired :watch watch :how :fired :observed observed}))))

(defmethod decide :record-running-sources [state {:keys [sources]}]
  (cond
    (not (or (contains? state :running-sources) (= state empty-state)))
    (refuse :not-the-sources-stream)
    (not (and (sequential? sources) (every? #(and (string? %) (not (str/blank? %))) sources)))
    (refuse :sources-need-ids)
    :else (accept {:event :running-sources-recorded :sources (vec (sort (distinct sources)))})))

(defmethod decide :record-provision-attempt [state {:keys [unit attempt want]}]
  (cond
    (nil? (get-in state [:units unit]))  (refuse :no-such-unit :unit unit)
    (not (some #(and (= unit (:unit %)) (= want (:want %))) (sessions-owed state)))
    (refuse :session-not-owed :unit unit :want want)
    :else (accept {:event :provision-attempted :unit unit :attempt attempt :want want})))

(defmethod decide :record-provision-outcome [state {:keys [unit attempt outcome cwd writable detail]}]
  (let [a (get-in state [:units unit :session :attempt])]
    (cond
      (not= attempt (:id a))                    (refuse :no-such-attempt :unit unit :attempt attempt)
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
      :else (accept (cond-> {:event :provision-recorded :unit unit :attempt attempt :outcome outcome}
                      cwd    (assoc :cwd cwd)
                      (seq writable) (assoc :writable (vec writable))
                      detail (assoc :detail detail)
                      ;; A unit that comes up with no first turn and none run yet has nothing to
                      ;; start it but the conductor, which wakes only on its inbox. Decided here and
                      ;; carried on the event, so a ledger recorded before the rule folds as it did.
                      (and (= :done outcome) (= :up (:want a))
                           (not (get-in state [:units unit :first-turn]))
                           (not-any? #(= unit (:unit %)) (vals (:turns state))))
                      (assoc :unit-ready? true))))))

(defmethod decide :record-session-lost [state {:keys [unit]}]
  (cond
    (not= :ready (get-in state [:units unit :session :status])) (refuse :session-not-ready :unit unit)
    ;; A turn running is running in it: its end is reported first, and the session is lost after.
    (some #(= :running (:status %)) (active-turns state unit))  (refuse :turn-running :unit unit)
    :else (accept {:event :session-lost :unit unit})))

(defmethod decide :retry-provision [state {:keys [unit now]}]
  (let [open (open-readiness state unit)]
    (cond
      (not= :failed (get-in state [:units unit :session :status])) (refuse :session-not-failed :unit unit)
      (not (int? now))                                             (refuse :watch-needs-the-time)
      ;; One readiness wait per unit's session, whoever set it: an open one is the wake, and the
      ;; retry sets none of its own beside it.
      open (accept {:event :provision-retried :unit unit})
      (>= (count (:watches state)) max-watches) (refuse :too-many-watches :max max-watches)
      :else (accept {:event :provision-retried :unit unit}
                    {:event :watch-set :watch (core-readiness-watch unit now)}))))

(defmethod decide :retract-unit-goal [state {:keys [unit]}]
  (cond
    (not= :open (get-in state [:units unit :status])) (refuse :unit-not-open :unit unit)
    (seq (active-turns state unit))                   (refuse :unit-has-active-turn :unit unit)
    :else (accept {:event :unit-goal-retracted :unit unit})))

(def ^{:malli/schema :string} rebase-verb
  "nido's seat verb a unit rebases onto its workstream's noted main with, as a turn runs it."
  "bb --config ~/Code/nido/bb.edn nido:workstream:rebase")

(def ^:private read-only-preamble
  (str "nido's recipe runs on this workstream and its design is not cleared, so this turn may not "
       "change code: its file-editing tools are refused in its working copy, and it must not change files there any other way. Explore, "
       "and write what the recipe owes — the baseline, the design (/design) — through nido's verbs; "
       "a product question is a design question, to ask now rather than after building. "
       "nido's rebase verb (`" rebase-verb "`) is allowed: a unit owing a rebase onto a moved main "
       "is rebased by a turn started as that rebase, which may resolve the conflicts it leaves."))

(def ^:private held-rebase-preamble
  (str "nido's recipe runs on this workstream and its design is not cleared, but this turn is the unit's "
       "owed rebase onto its project's moved main: it may run nido's rebase verb (`" rebase-verb "`) and "
       "resolve the conflicts the rebase leaves, in whichever paths the arc touches — resolving reconciles "
       "what is already written with the new main and authors no new design. It changes nothing else: "
       "no building, no new design."))

(defn- writable-preamble
  "What a held turn is told of the dirs it may still edit: the declaration is the design's own half,
   so writing it is the recipe's work and not a change to code."
  [writable]
  (str "The one exception is the project's declared design: you may edit files under "
       (str/join ", " writable)
       " — the design's own half, which /design has you change — and must keep it loading."))

(defmethod decide :start-turn [state {:keys [turn unit spec hears rebase?]}]
  (cond
    (:closed? state)                       (refuse :workstream-closed)
    (contains? (:turns state) turn)        (refuse :turn-exists :turn turn)
    (not (spec-admitted? spec))
    (refuse :turn-needs-instructions)
    (nil? unit)
    (cond
      (some #(= :running (:status %)) (active-turns state nil)) (refuse :conductor-turn-running)
      (not-every? (:inbox state) hears) (refuse :not-in-inbox :items (vec (remove (:inbox state) hears)))
      :else (accept {:event :turn-started :turn turn :unit nil :spec spec :hears (vec (distinct hears))}))
    (seq hears)                            (refuse :only-the-conductor-hears)
    :else
    (if-let [why (or (unit-blocker state unit)
                     (when-not (= :ready (get-in state [:units unit :session :status])) :session-not-ready))]
      (refuse why :unit unit)
      ;; A unit turn works in its unit's session, whatever the command said — and changes no code
      ;; while the recipe holds it (`code-held`), whatever the command said either.
      ;; ...save the turn the command marks as the rebase of a unit owing one: resolving the
      ;; rebase's conflicts reconciles what is written with the new main and authors no design.
      ;; That held rebase turn is the only one a :read-only? the command gave is dropped from;
      ;; every other turn keeps it [code-held-admits-the-rebase].
      (let [writable (seq (get-in state [:units unit :session :writable]))
            rebase   (when rebase? (first (filter #(= unit (:unit %)) (rebases-owed state))))
            held     (code-held state)]
        (accept {:event :turn-started :turn turn :unit unit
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
                         (assoc :writable (vec writable)))})))))

(defmethod decide :record-outcome [state {:keys [turn run outcome call detail actions-unknown?]}]
  (let [t (get-in state [:turns turn])]
    (cond
      (nil? t)                             (refuse :no-such-turn :turn turn)
      ;; A store-cancelled turn's run that has exited is recorded as exited, which clears a stuck
      ;; report and refuses a later one, whichever arrives first; its outcome is discarded, so the
      ;; turn stays cancelled.
      (and (not= :running (:status t)) (run-awaited? t) (or (nil? run) (= run (:run t))))
      (accept {:event :turn-exited :turn turn :run (:run t)})
      ;; A report from a turn a takeover cancelled, or any turn no longer running, is discarded.
      (not= :running (:status t))          (refuse :turn-not-running :turn turn :status (:status t))
      ;; So is one from an earlier run of a turn since resumed. A report that names no run is
      ;; taken as the current run's.
      (and run (not= run (:run t)))        (refuse :stale-run :turn turn :run run :current (:run t))
      ;; A run has nobody to ask: its turn is offered no ask tool, and one that asks anyway failed.
      (and (:run state) (= outcome :asked))
      (accept {:event :turn-ended :turn turn :outcome :failed :detail {:reason :asked-in-a-run}})
      (and (= outcome :asked) (not (:id call)))
      (refuse :ask-needs-a-call)
      ;; An ask whose question breaks the form never reaches the person: the turn that wrote it
      ;; failed, with what was wrong, for its conductor to hear.
      (and (= outcome :asked) (seq (ask-problems call)))
      (accept {:event :turn-ended :turn turn :outcome :failed
               :detail {:reason :ask-malformed :problems (ask-problems call)}})
      (= outcome :asked)
      (accept {:event :turn-asked :turn turn :call call})
      (#{:completed :failed :cancelled} outcome)
      (let [ended (cond-> {:event :turn-ended :turn turn :outcome outcome}
                    detail           (assoc :detail detail)
                    actions-unknown? (assoc :actions-unknown? true))]
        (accept ended))
      :else                                (refuse :unknown-outcome :outcome outcome))))

(defmethod decide :record-stuck [state {:keys [turn run reason]}]
  (let [t (get-in state [:turns turn])]
    (cond
      (nil? t)                       (refuse :no-such-turn :turn turn)
      ;; A run the store cancelled is ended by the runner after its turn reads cancelled.
      (not (run-awaited? t))
      (refuse :turn-not-running :turn turn :status (:status t))
      (and run (not= run (:run t)))  (refuse :stale-run :turn turn :run run :current (:run t))
      (stuck? t)                     (refuse :already-stuck :turn turn :run (:run t))
      :else (accept {:event :turn-stuck :turn turn :run (:run t) :reason reason}))))

(defmethod decide :record-waiting [state {:keys [turn run waiting?]}]
  (let [t (get-in state [:turns turn])]
    (cond
      (nil? t)                      (refuse :no-such-turn :turn turn)
      (not (run-awaited? t))        (refuse :turn-not-running :turn turn :status (:status t))
      (and run (not= run (:run t))) (refuse :stale-run :turn turn :run run :current (:run t))
      :else (accept {:event :turn-waiting :turn turn :run (:run t) :waiting? (boolean waiting?)}))))

(defmethod decide :resume-turn [state {:keys [turn]}]
  (let [t (get-in state [:turns turn])]
    (cond
      (not= :resolved (:status t))  (refuse :turn-not-resolved :turn turn)
      (conductor-turn? t)
      (if (some #(= :running (:status %)) (active-turns state nil))
        (refuse :conductor-turn-running)
        (accept {:event :turn-resumed :turn turn}))
      (get-in state [:units (:unit t) :held?])        (refuse :unit-held :unit (:unit t))
      (concerns-open-ask? state (:unit t))            (refuse :unit-has-open-operator-ask :unit (:unit t))
      (seq (get-in state [:units (:unit t) :unknowns])) (refuse :unit-has-unknowns :unit (:unit t))
      :else (accept {:event :turn-resumed :turn turn}))))

(defn- unit-call-for-buffer
  "The refusal that keeps the conductor from disposing of `turn-id`'s call itself, or nil."
  [state turn-id]
  (let [t (get-in state [:turns turn-id])]
    (cond
      (not= :asked (:status t))  (refuse :turn-not-asked :turn turn-id)
      (conductor-turn? t)        (refuse :conductor-ask-goes-to-the-person :turn turn-id)
      (binding-ask state turn-id) (refuse :call-bound-by-operator-ask :turn turn-id))))

(defmethod decide :answer-call [state {:keys [turn answer]}]
  (or (unit-call-for-buffer state turn)
      (accept {:event :call-answered :turn turn :answer answer})))

(defmethod decide :return-call [state {:keys [turn instructions]}]
  (or (unit-call-for-buffer state turn)
      (accept {:event :call-returned :turn turn :instructions instructions})))

(defmethod decide :raise-operator-ask [state {:keys [ask binds concerns content]}]
  (let [turns (map #(get-in state [:turns %]) binds)]
    (cond
      (contains? (:operator-asks state) ask)        (refuse :ask-exists :ask ask)
      (empty? binds)                                (refuse :ask-binds-no-call)
      (not (every? #(= :asked (:status %)) turns))  (refuse :binds-a-turn-not-asked)
      (some #(binding-ask state %) binds)           (refuse :call-already-bound)
      (and (some conductor-turn? turns) (> (count binds) 1))
      (refuse :conductor-ask-binds-only-its-own-call)
      (and concerns (not= :open (get-in state [:units concerns :status])))
      (refuse :concerns-no-open-unit :unit concerns)
      (seq (decision-problems content))
      (refuse :ask-not-decision-ready :problems (decision-problems content))
      :else (accept {:event :operator-ask-raised :ask ask :binds (vec binds)
                     :concerns concerns :content content}))))

(defmethod decide :answer-operator-ask [state {:keys [ask answer by]}]
  (if (= :open (get-in state [:operator-asks ask :status]))
    (accept (cond-> {:event :operator-ask-answered :ask ask :answer answer}
              (= :person by) (assoc :by :person)))
    (refuse :ask-not-open :ask ask)))

(defmethod decide :withdraw-operator-ask [state {:keys [ask reason by]}]
  (cond
    (not= :open (get-in state [:operator-asks ask :status])) (refuse :ask-not-open :ask ask)
    (nil? reason)                                            (refuse :withdrawal-needs-a-reason)
    :else (accept (cond-> {:event :operator-ask-withdrawn :ask ask :reason reason}
                    (= :person by) (assoc :by :person)))))

(defmethod decide :raise-conductor-stop [state {:keys [ask content]}]
  (cond
    (:conductor-stopped? state)               (refuse :conductor-already-stopped)
    (contains? (:operator-asks state) ask)    (refuse :ask-exists :ask ask)
    (seq (decision-problems content))
    (refuse :ask-not-decision-ready :problems (decision-problems content))
    :else (accept {:event :conductor-stop-raised :ask ask :content content})))

(defmethod decide :give-grant [state {:keys [grant by]}]
  (cond
    (not (keyword? grant))                 (refuse :grant-needs-a-kind)
    (contains? (:grants state) grant)      (refuse :already-granted :grant grant)
    :else (accept {:event :grant-given :grant grant :by by})))

(defmethod decide :spend-grant [state {:keys [grant]}]
  (if (contains? (:grants state) grant)
    (accept {:event :grant-spent :grant grant})
    (refuse :not-granted :grant grant)))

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

(defmethod decide :reply-chat [state {:keys [message text turn]}]
  (cond
    (some #(= message (:id %)) (:chat state)) (refuse :message-exists :message message)
    (not (string? text))                      (refuse :chat-needs-text)
    (not= :running (get-in state [:turns turn :status])) (refuse :turn-not-running :turn turn)
    (some? (get-in state [:turns turn :unit]))           (refuse :only-the-conductor-replies)
    :else (accept {:event :chat-replied :message message :text text :turn turn})))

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
;; newer one — and never by the commit, which only decides whether the conductor is told.
(defmethod decide :note-main-moved [state {:keys [project commit observed-at holding]}]
  (let [noted (get-in state [:mains project])]
    (cond
      (:closed? state)                          (refuse :workstream-closed)
      (not (and (string? project) (string? commit) (not (str/blank? commit))))
      (refuse :note-needs-project-and-commit)
      (not (int? observed-at))                  (refuse :note-needs-observed-at)
      (and noted (<= observed-at (:observed-at noted)))
      (refuse :not-newer-than-noted :noted noted)
      :else (accept {:event :main-moved-noted :project project :commit commit :observed-at observed-at
                     :holding (vec (distinct holding))}))))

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

(defmethod decide :hold-unit [state {:keys [unit]}]
  (let [u (get-in state [:units unit])]
    (cond
      (nil? u)      (refuse :no-such-unit :unit unit)
      (:held? u)    (refuse :unit-held :unit unit)
      :else (accept {:event :unit-held :unit unit}))))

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

(defmethod decide :set-landing-order [state {:keys [pairs]}]
  (let [units (set (keys (:units state)))]
    (cond
      (not (every? #(and (units (first %)) (units (second %))) pairs)) (refuse :order-names-no-such-unit)
      (order-cycle? pairs)                                            (refuse :order-has-a-cycle)
      ;; A merge is a fact and is never refused, but a landing in progress must not be put after a
      ;; unit that has not merged.
      (some (fn [[before after]] (and (get-in state [:units after :landing?])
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
;; order was not followed; only beginning a landing is gated on the order.
(defmethod decide :record-merge [state {:keys [unit]}]
  (if (= :open (get-in state [:units unit :status]))
    (accept {:event :unit-merged :unit unit})
    (refuse :unit-not-open :unit unit)))

(defmethod decide :close-workstream [state _]
  (let [open (for [u (vals (:units state)) :when (= :open (:status u))] (:id u))]
    (cond
      (:closed? state) (refuse :workstream-closed)
      (seq open)       (refuse :units-not-landed :units (vec (sort open)))
      :else (accept {:event :workstream-closed}))))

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
  "Every unit of `state` whose session's destroy was refused, as [{:unit :cwd :detail}] by unit id:
   the working copy kept, and why. Read whatever the stream's standing — a refusal is terminal, so
   it is found on closed and discarded workstreams above all."
  [state]
  (vec (for [u (sort-by :id (vals (:units state)))
             :when (= :refused (get-in u [:session :status]))]
         {:unit (:id u) :cwd (get-in u [:session :cwd]) :detail (get-in u [:session :detail])})))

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
      :asking?       (boolean (and (seq asks) (not closed?)))
      :running?      (boolean (some #(= :running (:status %)) (vals (:turns state))))
      :held?         (boolean (and (seq open-us) (every? :held? open-us)))}
      (seq refused) (assoc :refused-sessions refused)
      (:review-claim state) (assoc :review-claim (:review-claim state)))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} summary
  "What a reader of many workstreams needs of one, read off its state alone: its project, title,
   refs, facets and birth, whether it is closed, where its ledger stands, whether a turn runs or a
   person holds its units, and the ids of the asks awaiting the person. `:asking?` is whether a
   person owes it a move now — an open ask on a workstream that is not closed.
   `:refused-sessions` (`refused-sessions`) is there only when some unit's destroy was refused, so a
   summary kept before the key existed still reads equal to its state's.

   A run's summary is its identity under :run, its `run-status`, the detail its turn or session
   ended with, and :closed? once it is over; it never asks. A journal's is its identity under
   :journal and how many records it holds. The records themselves are neither's: they are kept by
   (stream, seq) beside the state.

   A reading, never an event: core-store keeps it beside the state it is read from, in the same
   transaction, and rebuilds it with the state."
  [state]
  (if-let [run (:run state)]
    (let [u (get-in state [:units (:id run)])
          t (first (vals (:turns state)))]
      (cond-> {:project (:project run)
               :run     run
               :status  (run-status state)
               :detail  (or (:detail t) (get-in u [:session :detail]))
               :closed? (not= :open (:status u))
               :asking? false}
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

(defmethod decide :create-workstream [state {:keys [identity]}]
  (cond
    (or (:identity state) (:discarded? state)) (refuse :workstream-exists)
    (not (keyword? (:project identity)))   (refuse :identity-needs-a-project)
    (not (string? (:created-at identity))) (refuse :identity-needs-a-creation-time)
    :else (accept {:event :workstream-created :identity identity})))

(defn- recorded? [state] (and (:identity state) (not (:discarded? state))))

;; A workstream minted for work that never started — a spawn that failed — is discarded rather
;; than kept as an empty record every reader would find. What it recorded stays in its events.
(defmethod decide :discard-workstream [state _]
  (cond
    (not (recorded? state))                                         (refuse :no-such-workstream)
    ;; An open unit or an active turn holds it; a merged or retracted unit and an ended turn do not.
    (or (some #(= :open (:status %)) (vals (:units state)))
        (some #(active-statuses (:status %)) (vals (:turns state)))) (refuse :work-in-flight)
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
(defn- decide-append [state {:keys [after row content]}]
  (let [latest (latest-seq state)]
    (cond
      (not (recorded? state))            (refuse :no-such-workstream)
      (not= after latest)                (refuse :stale :latest latest)
      (entry-malformed row content)      (refuse (entry-malformed row content))
      :else (let [n (inc latest)]
              (apply accept
                     (cond-> [{:event :entry-appended
                               :row (assoc (dissoc row :file) :seq n)
                               :content content}]
                       ;; The person answered a blocker: their answer is the conductor's to hear,
                       ;; whichever surface recorded it and whether or not a session is live.
                       (= :blocker-answered (:kind row))
                       (conj {:event :blocker-answer-heard :seq n})))))))

;; The person's word sent the workstream back for rework: its :sent-back entry, the operator asks
;; that word made moot and the :merge grant it read held are one commit, so no reader ever sees the
;; record without its withdrawals, or the withdrawals without the record. Refused whole — nothing
;; changes — when the ledger moved since the sender read it, or a named ask is not open or is a
;; machine failure, which no word sends back. A :merge grant held under any other occurrence than
;; the one named was given after the sender read the core, and stands.
(defmethod decide :send-back [state {:keys [after row content asks reason merge-occurrence]}]
  (let [latest (latest-seq state)
        named  (map #(get-in state [:operator-asks %]) asks)
        held   (get-in state [:grants :merge])]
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
      :else (apply accept
                   (concat
                    [{:event :entry-appended
                      :row (assoc (dissoc row :file) :seq (inc latest))
                      :content content}]
                    (for [a (distinct asks)]
                      {:event :operator-ask-withdrawn :ask a :reason reason})
                    (when (and held merge-occurrence (= merge-occurrence (:occurrence held)))
                      [{:event :grant-spent :grant :merge}]))))))

;; The person wakes a conductor that nothing else will: a stalled workstream's Wake. A stopped
;; conductor is woken through its stop ask, and one whose turn runs or resumes needs no waking.
(defmethod decide :wake-conductor [state {:keys [by]}]
  (cond
    (not (recorded? state))     (refuse :no-such-workstream)
    (:closed? state)            (refuse :workstream-closed)
    (:conductor-stopped? state) (refuse :conductor-stopped)
    (some #(and (conductor-turn? %) (#{:running :resolved} (:status %))) (vals (:turns state)))
    (refuse :conductor-turn-active)
    :else (accept {:event :conductor-woken :by (or by :person)})))

(defmethod decide :append-entry [state {:keys [row] :as command}]
  (if (= :generation (:kind row))
    (refuse :a-generation-opens-by-its-own-command)
    (decide-append state command)))

;; A review reading a generation that closes under it judges the wrong record, so the generation
;; is opened against the same state the claim is held in, at the time the opener stamps on it —
;; and it ends a claim whose lease ran out, which its holder could otherwise renew on waking.
(defmethod decide :open-generation [state {:keys [row now] :as command}]
  (cond
    (not= :generation (:kind row)) (refuse :open-generation-appends-a-generation)
    (not (int? now))               (refuse :open-generation-needs-the-time)
    (review-claim state now)       (refuse :review-claim-held :holder (review-claim state now))
    :else (let [o (decide-append state command)]
            (cond-> o
              (and (:events o) (:review-claim state))
              (update :events conj {:event :review-claim-released})))))

(def run-commands
  "The commands a run admits: its one unit's mechanics, and the records of what it did. Every
   other command is a workstream's."
  #{:record-provision-attempt :record-provision-outcome :record-session-lost :start-turn
    :record-outcome :append-record})

(def loop-commands
  "The commands a loop admits: the records of what it emits, and its end."
  #{:append-record :end-loop})

(defn- not-on-a-run
  "Why `command` is refused on run state `state`, or nil when a run admits it."
  [state {:keys [command unit]}]
  (cond
    (not (run-commands command))                       {:reason :not-a-run-command :command command}
    (and (= :start-turn command) (nil? unit))          {:reason :a-run-has-no-conductor}))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]} step
  "Decide `command` against `state`: [new-state events] when admitted, [state nil refusal] when not."
  [state command]
  (let [why (cond
              (:run state)     (not-on-a-run state command)
              (contains? state :running-sources)
              (when (not= :record-running-sources (:command command))
                {:reason :not-a-workstream :command (:command command)})
              (:journal state) (when (not= :append-record (:command command))
                                 {:reason :not-a-journal-command :command (:command command)})
              (:loop state)    (when-not (loop-commands (:command command))
                                 {:reason :not-a-loop-command :command (:command command)})
              ;; A workstream admits no loop's commands, nor a loop's its: each kind its own.
              (and (#{:end-loop} (:command command)) (not (:loop state)))
              {:reason :not-a-loop :command (:command command)})
        {:keys [events refused]} (if why {:refused why} (decide state command))]
    (if refused
      [state nil refused]
      [(reduce evolve state events) events nil])))

;; ── the invariants, as data ──────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} violations
  "Every invariant `state` breaks, as data; empty when the state is legal. These are the rules the
   design states of every committed state (asks-equal-asked-turns, operator-ask-lives-with-its-call,
   workstream-composes-units, attach-is-a-hold, conductor-hears-every-outcome), in the one form both the tests and core-store's
   constraints are checked against."
  [state]
  (let [turns (vals (:turns state))
        open  (awaiting-person state)]
    (concat
     (for [t turns :when (not= (= :asked (:status t)) (some? (:call t)))]
       {:violation :ask-without-asked-turn :turn (:id t)})
     (for [[u ts] (group-by :unit (filter #(active-statuses (:status %)) turns))
           :when (and u (> (count ts) 1))]
       {:violation :unit-has-two-active-turns :unit u})
     (when (> (count (filter #(and (conductor-turn? %) (= :running (:status %))) turns)) 1)
       [{:violation :conductor-runs-two-turns}])
     (for [a open, t (:binds a) :when (not= :asked (get-in state [:turns t :status]))]
       {:violation :open-ask-binds-resolved-call :ask (:id a) :turn t})
     (for [a open :when (and (empty? (:binds a)) (not= :conductor-stopped (:kind a)))]
       {:violation :open-ask-binds-nothing :ask (:id a)})
     (for [t turns
           :when (and (:unit t) (= :running (:status t)))
           :let [s (get-in state [:units (:unit t) :session])]
           :when (or (not= :ready (:status s)) (not= (:cwd s) (get-in t [:spec :cwd])))]
       {:violation :unit-turn-outside-its-session :turn (:id t)})
     (for [[t as] (group-by identity (mapcat :binds open)) :when (> (count as) 1)]
       {:violation :call-bound-twice :turn t})
     (for [u (vals (:units state)), t (active-turns state (:id u)) :when (:held? u)]
       {:violation :held-unit-has-active-turn :unit (:id u) :turn (:id t)})
     (for [u (vals (:units state))
           :when (:landing? u)
           before (unmerged-predecessors state (:id u))]
       {:violation :landed-before-predecessor :unit (:id u) :waits-on before})
     (when (and (:closed? state) (some #(= :open (:status %)) (vals (:units state))))
       [{:violation :closed-with-open-unit}])
     (for [a open, u (concerned-units state a), t (active-turns state u)
           :when (= :running (:status t))]
       {:violation :ask-concerns-a-running-unit :ask (:id a) :unit u :turn (:id t)})
     (for [t turns
           :when (and (conductor-turn? t) (active-statuses (:status t)))
           id (keys (:hears t))
           :when (contains? (:inbox state) id)]
       {:violation :heard-twice :item id :turn (:id t)})
     (when (and (:closed? state) (seq (:watches state)))
       [{:violation :closed-with-open-watch}])
     (when (> (count (:watches state)) max-watches)
       [{:violation :too-many-watches :count (count (:watches state))}])
     (for [[u ws] (group-by #(get-in % [:on :unit]) (filter #(readiness? (:on %)) (vals (:watches state))))
           :when (> (count ws) 1)]
       {:violation :two-readiness-watches :unit u})
     (for [w (vals (:watches state))
           :when (not (and (int? (:lapses-at w)) (int? (:set-at w))
                           (<= (- (:lapses-at w) (:set-at w)) max-lapse-ms)))]
       {:violation :watch-lapse-out-of-bounds :watch (:id w)})
     (for [[p items] (group-by :project (filter #(= :main-moved (:kind %)) (vals (:inbox state))))
           :when (> (count items) 1)]
       {:violation :main-moved-twice :project p}))))
