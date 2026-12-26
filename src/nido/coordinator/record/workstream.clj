(ns nido.coordinator.record.workstream
  "The workstream: the source-agnostic spine. Owns the append-only log and the
   descriptive workflow stage. Engagement state is NOT stored here — it is a
   projection over this workstream's session records (see nido.coordinator.record.session).
   See spec docs/superpowers/specs/2026-06-05-workstream-session-model-design.md.

   STORED IN THE CORE. A workstream's identity and its ledger are core state, written only as
   core commands (`nido.core.client`) and read back from the core: the identity and the index
   rows from the workstream's committed state, an entry's content by its seq. An append names
   the seq the ledger stood at when its checks were made, and the core refuses it once anything
   was appended since, so no entry is numbered twice or written over. The per-workstream append
   lock still serialises nido's own processes, because several callers decide from one reading
   and append more than once before letting go (`appending!`, `holding-ledger`)."
  (:require
   [nido.platform.project :as project]
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [malli.core :as m]
   [nido.coordinator.reading.drain :as reading-drain]
   [nido.coordinator.reading.goals :as goals]
   [nido.coordinator.reading.ledger :as ledger]
   [nido.coordinator.reading.phase :as reading-phase]
   [nido.coordinator.reading.pipeline :as pipeline-reading]
   [nido.coordinator.reading.standing :as standing-reading]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.generation :as generation]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.report :as report]
   [nido.coordinator.report.model :as report-model]
   [nido.coordinator.record.session :as session]
   [nido.coordinator.record.state :as cstate]
   [nido.core.answers :as answers]
   [nido.core.client :as client]
   [nido.core.replica :as replica]
   [nido.core.images :as images]
   [nido.platform.core :as core]
   [nido.platform.io :as io]))

(def ExternalRef
  [:map {:closed true}
   [:adapter keyword?]
   [:id      string?]
   [:page-id {:optional true} [:maybe string?]]
   [:url     {:optional true} [:maybe string?]]
   [:title   {:optional true} [:maybe string?]]])

(def IntakePayload
  "What a queue-mode intake stores so promote can rebuild the triage fire."
  [:map {:closed true}
   [:trigger keyword?]
   [:payload [:map-of keyword? any?]]])

(def Workstream
  [:map {:closed true}
   [:id            string?]
   [:project       keyword?]
   [:external-refs [:vector ExternalRef]]
   [:created-at    string?]
   [:entries       [:vector [:map-of keyword? any?]]]
   [:intake        {:optional true} [:maybe IntakePayload]]
   ;; The key of the arrival that made it — a trigger's fire or pen of one envelope (`fire-key`) —
   ;; by which that arrival, dispatched again, finds it rather than making a second.
   [:fired-by      {:optional true} string?]
   [:facets        {:optional true} [:map-of keyword? any?]]
   ;; The board's display name for the work, generated rather than authored.
   ;; :basis is the text it was generated FROM, so a reader can tell a title
   ;; that still describes the work from one whose source has since moved.
   [:title         {:optional true} [:map {:closed true}
                                     [:text  string?]
                                     [:basis string?]]]])

(defn ^{:malli/schema [:=> [:cat :Workstream] :Workstream]}
  validate [w]
  (if (m/validate Workstream w)
    w
    (throw (ex-info "Invalid Workstream record"
                    {:errors (m/explain Workstream w) :workstream w}))))

(defn ^{:malli/schema [:=> [:cat] :workstream/id]}
  mint-id
  "ws-YYYYMMDD-<rand6>. Date from clock/now-iso (ISO-8601, first 10 chars =
   YYYY-MM-DD); dashes stripped so the id is a single token."
  []
  (let [date (-> (clock/now-iso) (subs 0 10) (str/replace "-" ""))
        suf  (subs (str (java.util.UUID/randomUUID)) 0 6)]
    (str "ws-" date "-" suf)))

(def status-kinds
  "Entry kinds that record a decision about a workstream's status rather than the work
   (`ledger/status-kinds`)."
  ledger/status-kinds)

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :map]]}
  newest-record
  "The index row of the newest entry that records the work rather than its status, or nil
   (`ledger/newest-record`)."
  [w]
  (ledger/newest-record w))

(def ^:dynamic ^:private *under-lock*
  "True while this thread holds a workstream's append lock: every read under it is asked of the
   core, never taken from a sweep's snapshot, so a decision made under the lock is made from the
   ledger the append will join."
  false)

(defn- core-state
  "Workstream `ws-id`'s committed state in the core, through this process's copy of it
   (`replica/state`): asked of the core under the append lock, so a decision made there is made
   from the ledger the append will join."
  [project ws-id]
  (replica/state (client/ws-key project ws-id) {:fresh? *under-lock*}))

(defn- record-of
  "The workstream record a committed core `state` holds for `ws-id`, or nil when it holds none — a
   discarded one is none, unless `discarded?` asks for those too."
  ([ws-id state] (record-of ws-id state false))
  ([ws-id state discarded?]
   (when-let [i (when (or discarded? (not (:discarded? state))) (:identity state))]
     (-> i (assoc :id ws-id :entries (vec (:ledger state)))))))

(defn ^{:malli/schema [:=> [:cat :workstream/id :map] [:maybe :Workstream]]}
  record-of-state
  "The workstream record committed core `state` holds for `ws-id` — what `read-ws` answers for
   it — or nil when it holds none. For a reader handed states by the core in bulk."
  [ws-id state]
  (record-of ws-id state))

(defn ^{:malli/schema [:=> [:cat [:? [:maybe [:map-of :string :string]]]] [:maybe [:tuple :keyword :string]]]}
  turn-ws
  "The workstream the core turn this process runs in works on, as [project ws-id], or nil outside
   every turn — the core names it \"<project>/<ws-id>\" in NIDO_CORE_WS, and every process a turn
   starts inherits it. `env` is the environment to read (default the process's). The one way a
   process finds its own workstream: a working copy names none, since the core provisions a
   unit's session without one."
  ([] (turn-ws nil))
  ([env]
   (when-let [k (if env (get env "NIDO_CORE_WS") (System/getenv "NIDO_CORE_WS"))]
     (let [i (.indexOf ^String k "/")]
       (when (pos? i) [(keyword (subs k 0 i)) (subs k (inc i))])))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :Workstream]]}
  read-ws
  "The workstream `ws-id` of `project` as the core holds it — its identity and its ledger's index
   rows — or nil when the core holds no such workstream."
  [project ws-id]
  (record-of ws-id (core-state project ws-id)))

;; ── the recipe a workstream runs ──────────────────────────────────────────────

(defn- registry-binding
  "The recipe `project`'s registry entry declares now, as a workstream is bound to it: :qa as
   `project/qa` reads it, :landing as `project/landing` does — a refusal of either kept as its
   answer, so a misspelt declaration binds as the refusal it reads as."
  [project]
  {:qa (project/qa project) :landing (project/landing project)})

(def ^{:malli/schema :string} unbound-why
  "Why a workstream bound to no recipe is neither placed nor landed
   (`pipeline-reading/unbound-why`)."
  pipeline-reading/unbound-why)

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe [:map [:qa :any] [:landing :any]]]]}
  recipe-binding
  "The recipe workstream `ws-id` runs, {:qa :landing}, each as its project's registry declared it
   when the workstream was bound — as it opened, at its newest activation, or by the backfill —
   read from the core, so an edit to the registry moves no workstream already bound. Nil for one
   bound to nothing, which no reader may take for a declaration (`unbound-why`)."
  [project ws-id]
  (some-> (:binding (core-state project ws-id)) (select-keys [:qa :landing])))

(declare read-project closure ledger-of)

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  asked-in-core?
  "Whether the core holds a question on workstream `ws-id` the person has not answered. A conductor's
   question is the core's alone, so no ledger entry and no position names it."
  [project ws-id]
  (boolean (seq (answers/questions (core-state project ws-id)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:vector :UnitSession]]}
  sessions
  "The sessions of workstream `ws-id`: one per unit the core holds for it, in unit order, whatever
   became of the unit. `:status` is where the core's provisioning has its session — `:ready` is up
   — and `:open?` whether its unit is. Empty for a workstream the core holds none of. A session
   no unit has, a person's own, is no workstream's."
  [project ws-id]
  (if-let [st (core-state project ws-id)]
    (if (:discarded? st) [] (answers/unit-sessions st))
    []))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:vector :WorkstreamUnit]]}
  units
  "The units the core holds for workstream `ws-id`, in unit order, whatever became of each: the
   trigger whose fire opened it (absent for one a person or the conductor opened), whether it is
   open, whether it merged, and whether a landing is granted on it — :landing? the landing begun,
   which stays true until it merges, a landing that failed included; :granted? the core holding
   the workstream's :merge grant while the unit is unmerged, with :grant-by its giver and
   :grant-occurrence the occurrence the core numbered that giving with. While
   granted, :landing-failed? says whether that landing failed since the grant was last given: a
   turn of the unit, or a :landing step — refused, or interrupted until the person was asked — the
   core marked with the occurrence of the grant held now; never read off the ledger's steps here.
   :turn-running? whether a turn of the unit is active. A change in the landing queue has failed
   only while the person is asked whether to try it again. Empty for a workstream the core holds none of."
  [project ws-id]
  (let [st (core-state project ws-id)]
    (if (or (nil? st) (:discarded? st)) [] (answers/units st))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :map]]}
  session-places
  "Where each session of every workstream of `project` the core holds ran: {:ws :session :cwd
   :home} — the unit's worktree as the core holds it, and the session home nido writes for it
   under this home's sessions/ — whether the unit is open or not, so spend a session ran while
   its workstream was open is still its own after it closed. Read in one request."
  [project]
  (let [homes (str (fs/path (core/nido-home) "sessions" (name project)))]
    (vec (for [[id st] (read-project project {})
               {:keys [name cwd]} (answers/unit-sessions st)
               :when name]
           {:ws id :session name :cwd cwd :home (str (fs/path homes name))}))))

(defn ^{:malli/schema [:=> [:cat :project/id :session/name] [:maybe :workstream/id]]}
  of-session
  "The open workstream of `project` one of whose units has the session named `session-name`, or
   nil when none does — a person's own session included. Open as the core says and with no
   closure on its ledger, read in one request: a closed workstream's sessions are torn down, and
   no verb works on one through them."
  [project session-name]
  (->> (read-project project {:open? true})
       (some (fn [[id st]] (when (and (some #(= session-name (:name %)) (answers/unit-sessions st))
                                      (not (closure (record-of id st))))
                             id)))))

;; ── write keys ───────────────────────────────────────────────────────────────
;;
;; A Lane consumer is run by the intake host under a write key — its name and the event id it
;; applies — bound here beside the host's applied store. While one is bound, every core command a
;; workstream write or a core-settlement function issues is keyed from the write key, the
;; workstream and the write (its kind and what it acts on, counted in order among writes of that
;; kind to that one target), so a dispatch of the same event again is answered by the core with
;; what it recorded instead of committing twice. See [applied-once-per-identity].

(defn- deciding
  "Answer `f`, which decides whether to append, or what to act on: an entry it reads whose content
   could not be read is refused (`entry/*deciding*`)."
  [f]
  (binding [entry/*deciding* true] (f)))

(def ^:dynamic ^:private *write*
  "The bound write: {:write-key :store :counts (atom {})}, or nil outside one."
  nil)

(defn- digest [s]
  (let [md (java.security.MessageDigest/getInstance "SHA-1")]
    (apply str (map #(format "%02x" %) (.digest md (.getBytes (str s) "UTF-8"))))))

(defn ^{:malli/schema [:=> [:cat :string :map fn?] :any]}
  with-write-key
  "Run `f` with `write-key` bound beside `store`, the intake host's applied store for it — a map
   of functions: :refusals (fn [cmd-key] count), :refused! (fn [cmd-key]), :choice (fn [target
   kind] ids-or-nil) and :choose! (fn [target kind ids]), :marked? (fn [mark]) and :mark! (fn
   [mark]). Every core command issued in `f` — by a workstream write, or by the work plane's
   core-settlement — is keyed from the write key, the workstream and the write (`command-key`),
   and a create in it mints its id from that key."
  [write-key store f]
  (binding [*write* {:write-key write-key :store store :counts (atom {})}]
    (f)))

(defn ^{:malli/schema [:=> [:cat :any :any :any [:? [:maybe :string]]] [:maybe :map]]}
  command-key
  "The key of the next core command of `kind` on `target` of workstream `ws-key`: under a bound
   write key {:key :base} — :base made of the write key, the workstream, the kind, the target and
   its place among this dispatch's writes of that kind to that target, and :key that base
   extended by how often a dispatch threw its refusal, when it ever did; outside one, `default`
   as {:key default} (nil when no default)."
  ([ws-key kind target] (command-key ws-key kind target nil))
  ([ws-key kind target default]
   (if-let [{:keys [write-key store counts]} *write*]
     (let [slot [ws-key kind target]
           n    (get (swap! counts update slot (fnil inc -1)) slot)
           base (str "w/" (subs (digest write-key) 0 20) "/" ws-key "/" (name kind) "/" target "/" n)
           c    (or ((:refusals store) base) 0)]
       {:key (if (pos? c) (str base "/r" c) base) :base base})
     (when default {:key default}))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :any]}
  refused!
  "Count, in the bound applied store, a refusal the caller is about to throw for the command keyed
   `k` (`command-key`'s answer), so the next dispatch issues that one command afresh under its key
   extended by the count. Outside a bound write key it does nothing."
  [k]
  (when-let [{:keys [store]} *write*]
    (when-let [base (:base k)] ((:refused! store) base))))

(defn ^{:malli/schema [:=> [:cat :string :keyword fn?] [:sequential :string]]}
  chosen-targets
  "The units or asks of `target` (a workstream id, or another write's own name) a command `kind` acts on: under
   a bound write key holding a choice for that target and kind, exactly the recorded ones, whatever
   is open now; under one holding none, those `choose` answers, recorded in the applied store
   before any is acted on; outside a bound key, those `choose` answers. An entry `choose` reads
   whose content could not be read is refused by name (`entry/*deciding*`): what is chosen is kept,
   and would be acted on once the entry reads again."
  [target kind choose]
  (let [choose #(deciding (fn [] (vec (choose))))]
    (if-let [{:keys [store]} *write*]
      (or ((:choice store) (str target) kind)
          (let [ids (choose)]
            ((:choose! store) (str target) kind ids)
            ids))
      (choose))))

(defn ^{:malli/schema [:=> [:cat :string :keyword] [:maybe [:sequential :string]]]}
  chosen
  "What the bound write key already chose for `target` and `kind` (`chosen-targets`), or nil —
   none chosen yet, or no write key bound. What tells a dispatch of an event again that its own
   interrupted dispatch already began acting on `target`, so it completes that work rather than
   reading the state its own writes changed as a reason to stop."
  [target kind]
  (when-let [{:keys [store]} *write*]
    ((:choice store) (str target) kind)))

(defn ^{:malli/schema [:=> [:cat :string fn?] :any]}
  outbound-once!
  "Make write `f` — an outbound one (a Notion nudge or page write), or a best-effort ledger write
   attempted only once (a landing's :merged) — at most once under the bound write key:
   marked as `mark` in the applied store before its call, and not made once marked — so a crash
   between the mark and the call loses that best-effort write. Outside a bound key it is made."
  [mark f]
  (if-let [{:keys [store]} *write*]
    (when-not ((:marked? store) mark)
      ((:mark! store) mark)
      (f))
    (f)))

(defn- keyed-id
  "Under a bound write key, the id the next create of `project` mints: dated by its first minting —
   recorded as a choice, so a create issued again later mints the same id — and suffixed from the
   write key and its place among this dispatch's creates. Nil outside one."
  [project]
  (when *write*
    (let [{:keys [base]} (command-key (str project) :create-workstream (str project))
          date (first (chosen-targets (str "mint/" base) :date
                                      #(vector (-> (clock/now-iso) (subs 0 10) (str/replace "-" "")))))]
      (str "ws-" date "-" (subs (digest base) 0 6)))))

(defn- create-command!
  "Send `command` on workstream `ws-id` under `key` — or, under a bound write key, the key
   `command-key` makes of it — and throw unless the core admits it, counting the refusal it throws."
  [project ws-id key command]
  (let [k  (client/ws-key project ws-id)
        ck (command-key k (:command command) ws-id key)
        o  (client/command! k (:key ck) command)]
    (when (client/unavailable? o) (client/value! o :events))
    (when-not (contains? o :events)
      ;; Only a refusal is an answer to count: an {:error} — a timeout among them — recorded
      ;; nothing under the key yet, so the same key is asked again.
      (when (contains? o :refused) (refused! ck))
      (throw (ex-info (str "The core refused " (name (:command command)) " on " ws-id ": "
                           (pr-str (or (:refused o) (:error o))))
                      {:ws-id ws-id :command (:command command) :outcome o})))
    o))

(defn- revise!
  "Revise the identity of workstream `ws-id` with `changes` (a nil value removes the key), and
   return the record. Throws if the workstream is absent."
  [project ws-id changes what]
  (when-not (read-ws project ws-id)
    (throw (ex-info (str "Cannot " what " on absent workstream") {:project project :ws-id ws-id})))
  (create-command! project ws-id (str "identity/" (client/ws-key project ws-id) "/" (random-uuid))
                   {:command :revise-identity :changes changes})
  (validate (read-ws project ws-id)))

(defn- check-stage!
  "Throw unless `stage` is in the closed vocabulary (session/storable-stages).
   The vocabulary has two tiers and only this check spans both, so it is the one
   place a stage the rest of nido cannot act on gets refused. Without it a stage
   outside the set would be recorded and then ignored: the workstream would simply
   stop appearing where you put it."
  [stage where]
  (when-not (contains? session/storable-stages stage)
    (throw (ex-info (str "Unknown workstream stage " (pr-str stage)
                         " — nothing projects it, so the workstream would go missing")
                    {:stage    stage
                     :where    where
                     :storable (vec (sort session/storable-stages))
                     :hint     (str "Board stages: " (vec (sort session/lifecycle-stages))
                                    ". Ticket statuses (:planning/:implementing/…) are a "
                                    "different vocabulary — :implementing is :in-progress here.")}))))

(declare append-entry!)

(defn ^{:malli/schema [:=> [:cat :project/id :map] :Workstream]}
  create!
  "Mint an id and persist a fresh workstream. `base` may carry :external-refs (default []),
   :intake {:trigger <kw> :payload <map>} (default absent), :fired-by <the key of the arrival
   that made it> (default absent) and :facets <map> (default absent).
   Where it is placed, chosen to be or settled is what its ledger comes to record.

   `:activated? true` births it with nido's recipe running — its first entry an :activated by
   :nido. Every workstream nido starts runs the recipe, so every birth path passes it but the
   one-off a person starts by hand (`scratch`), which is born plain; without it the ledger starts
   empty."
  [project {:keys [external-refs intake facets activated? fired-by]}]
  (let [w (validate (cond-> {:id            (or (keyed-id project) (mint-id))
                             :project       project
                             :external-refs (vec (or external-refs []))
                             :created-at    (clock/now-iso)
                             :entries       []}
                      intake       (assoc :intake intake)
                      fired-by     (assoc :fired-by fired-by)
                      (seq facets) (assoc :facets facets)))]
    (create-command! project (:id w) (str "create/" (client/ws-key project (:id w)))
                     {:command :create-workstream :identity (dissoc w :id :entries)
                      :binding (registry-binding project)})
    ;; The directory its sessions, Runs and locks are kept in. Which workstreams exist is the
    ;; core's to say (`list-ids`), not this directory's.
    (fs/create-dirs (cstate/workstream-dir project (:id w)))
    (if activated?
      (do (append-entry! project (:id w) {:kind :activated} (pr-str {:format :activated :by :nido}))
          (read-ws project (:id w)))
      w)))

(declare record-status! closure newest-choice ledger-of locked)

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword [:? [:enum :person :nido :backfill]]] :Workstream]}
  advance-stage!
  "Choose `new-stage` for a workstream: append a :stage-set entry naming it. `by` is who decided
   it — a person, or nido itself (the default). No-op when the newest choice already names
   `new-stage` (`newest-choice`) — except that a person's choice is recorded even then: it is a
   decision, and one made after work moved past the earlier choice puts the work back. Their
   :in-progress is a start, and is not recorded again while one still holds
   (`standing-reading/chosen-stage`): decided here, on what the append reads, whatever the caller
   read. A choice it is compared with that could not be read is refused by name. Throws if
   the workstream is absent, or if `new-stage` is outside session/storable-stages — checked ahead
   of the no-op, so re-choosing a foreign stage is refused rather than quietly accepted. Returns
   the record."
  ([project ws-id new-stage] (advance-stage! project ws-id new-stage :nido))
  ([project ws-id new-stage by]
   (check-stage! new-stage :advance-stage!)
   (when-not (read-ws project ws-id)
     (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
   (record-status! project ws-id
                   (fn [w]
                     (let [said (cond
                                  (not= :person by)          (:stage (newest-choice w))
                                  (= :in-progress new-stage) (standing-reading/chosen-stage (ledger-of w)))]
                       (when (not= new-stage said)
                         {:format :stage-set :stage new-stage :by by}))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :Workstream]}
  set-facets!
  "Overwrite a workstream's :facets map. Throws if the workstream is absent.
   Returns the updated record. An empty map removes the key."
  [project ws-id facets]
  (revise! project ws-id {:facets (not-empty facets)} "set facets"))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string :string] :Workstream]}
  set-title!
  "Overwrite a workstream's generated :title with `text`, generated from `basis`.
   Throws if the workstream is absent. Returns the updated record."
  [project ws-id text basis]
  (revise! project ws-id {:title {:text text :basis basis}} "set title"))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Workstream]}
  clear-title!
  "Remove a workstream's generated :title. Throws if the workstream is absent.
   Returns the updated record."
  [project ws-id]
  (revise! project ws-id {:title nil} "clear title"))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] :Workstream]}
  close!
  "Settle a workstream: append a :closed entry naming `outcome`. What each outcome means to its
   readers:

     :done, :dropped  finished, or given up on.
     :dismissed       the nido-side veto (work/dismiss!) — a ticket nobody should triage again,
                      and the board's Dismissed band.
     :vetoed          the retired improvement sweep's: a claim stopped by a decline it did not
                      earn. Kept for the closes it wrote.
     :orphaned        the retired improvement sweep's too: the Run working a claim ended without
                      closing it, and the coordinator closed it. Kept for the closes it wrote.
     :between-phases  a landing of a phase that is not the plan's last — closed, because nothing
                      is in flight until a person has watched the running system; not :done,
                      because the plan is not. `open-phase!` is its way forward.

   `design-seq`, given with :between-phases, names the design whose plan the landing paused: it
   governs the workstream until its gate opens (`generation/current-design`). `by`, when given, is who settled
   it. Every call appends, so a workstream closed twice holds two closes and the newer outcome
   stands (`closure`). Returns the record."
  ([project ws-id outcome] (close! project ws-id outcome nil))
  ([project ws-id outcome design-seq] (close! project ws-id outcome design-seq nil))
  ([project ws-id outcome design-seq by]
   (when-not (read-ws project ws-id)
     (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
   (record-status! project ws-id
                   (fn [_] (cond-> {:format :closed :outcome outcome}
                             design-seq (assoc :design {:seq design-seq})
                             by         (assoc :by by))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword [:=> [:cat :Workstream] :any]] :boolean]}
  close-when!
  "Settle a workstream with `outcome`, as `close!` does, when `decide` — a function of the
   workstream read under its append lock — answers truthy, and answer whether it closed. The
   reading, the decision and the close are one step, so what `decide` does on that reading — a core
   command, say — is taken on a ledger no other append moves until the close is written. `decide`
   must not append: the lock is not reentrant."
  [project ws-id outcome decide]
  (let [closed? (volatile! false)]
    (record-status! project ws-id
                    (fn [w] (when (decide w)
                              (vreset! closed? true)
                              {:format :closed :outcome outcome})))
    @closed?))

(defn- core-act!
  "Send the person's `command` on `ws-id` to the core and answer nil once it stands: admitted, or
   refused for a reason in `already`, which says it stood before. Any other refusal, or a command
   the core gave no answer, throws {:reason :core-refused :because <why>}."
  [project ws-id command already]
  (let [k (client/ws-key project ws-id)
        o (client/command! k (str "person/" k "/" (random-uuid)) command {:input? true})]
    (when-not (or (contains? o :events) (already (get-in o [:refused :reason])))
      (let [why (str (or (some-> (get-in o [:refused :reason]) name) (:error o) "refused"))]
        (throw (ex-info (str "The core refused to " (name (:command command)) " " ws-id ": " why)
                        {:reason :core-refused :because why :ws-id ws-id}))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Workstream]}
  dismiss!
  "Take a workstream off the radar for a person: close it in the core — which stops every turn still
   running on it, retracts its open units, withdraws what it asked and gives its sessions up — and,
   once the core has, settle it :dismissed on its ledger. A core that refuses throws
   {:reason :core-refused} and the ledger is left as it was. Both happen under the ledger's append
   lock. One already dismissed on its ledger is still closed in a core that holds it open, and gets
   no second entry. Returns the record."
  [project ws-id]
  (record-status! project ws-id
                  (fn [w]
                    ;; read before the core acts, so a close that cannot be read leaves both as they were
                    (let [dismissed? (= :dismissed (:outcome (closure w)))]
                      (core-act! project ws-id {:command :close-workstream :stop? true :outcome :dismissed} #{:workstream-closed})
                      (when-not dismissed?
                        {:format :closed :outcome :dismissed :by :person})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:=> [:cat :map :keyword] :any]] [:maybe [:vector :map]]]}
  carry-close!
  "Close workstream `ws-id` in the core as its ledger already holds it closed, and answer the
   operator asks that close withdrew, nil where this call closed nothing: only while the core holds
   it open and `over?` — a function of its core state and the outcome the ledger names — says
   nothing on it has still to finish, which the core decides again on the state the close commits
   on: a job started meanwhile runs on, and a later call closes it. What is left open on it
   ends with it. Some closes are written by the workstream's own turn, which the core cannot close
   under without ending it, and some by a process that stopped before it told the core. Decided
   under the ledger's append lock, so neither a restore nor a reopening is taken for such a close."
  [project ws-id over?]
  (locked project ws-id
    (fn []
      (let [{:keys [outcome]} (some-> (read-ws project ws-id) closure)
            st (core-state project ws-id)
            k  (client/ws-key project ws-id)]
        (when (and outcome (not (:closed? st)) (not (:discarded? st)) (over? st outcome))
          ;; A key of its own each time: a refusal is kept under the key it answered, and one over a
          ;; job since ended would answer every later call.
          (when-let [events (:events (client/command! k (str "carry-close/" k "/" (random-uuid))
                                                      {:command :close-workstream :stop? true :when-finished? true
                                                       :outcome outcome}))]
            (vec (for [e events :when (= :operator-ask-withdrawn (:event e))]
                   (get-in st [:operator-asks (:ask e)] {:id (:ask e)})))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Workstream]}
  restore!
  "Undo a dismissal for a person: reopen the workstream in the core, where that wakes nobody, and,
   once the core has, on its ledger at :triaging. A core that refuses throws
   {:reason :core-refused} and the ledger is left as it was. Returns the record."
  [project ws-id]
  (record-status! project ws-id
                  (fn [w]
                    ;; read before the core acts, so an entry that cannot be read leaves both as they were
                    (let [restored? (and (nil? (closure w)) (= :triaging (:stage (newest-choice w))))]
                      (core-act! project ws-id {:command :reopen-workstream} #{:workstream-not-closed})
                      (when-not restored?
                        {:format :reopened :stage :triaging :by :person})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] :Workstream]}
  reopen!
  "Un-settle a workstream at `stage`: append a :reopened entry naming it — the close it follows
   no longer stands (`closure`), and `stage` is the stage chosen for it (`newest-choice`). No-op
   when it is already open with `stage` the newest choice. Throws if the workstream is absent.
   Returns the record."
  ([project ws-id stage] (reopen! project ws-id stage nil))
  ([project ws-id stage by]
   (when-not (read-ws project ws-id)
     (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
   (record-status! project ws-id
                   (fn [w] (when-not (and (nil? (closure w)) (= stage (:stage (newest-choice w))))
                             (cond-> {:format :reopened :stage stage} by (assoc :by by)))))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe [:enum :activated :deactivated]]]}
  activation
  "The kind of the newest :activated or :deactivated entry in `w`'s ledger — whether a person's
   last word on nido's recipe was to run it or to stop it — or nil when neither was ever said
   (`standing-reading/activation`)."
  [w]
  (standing-reading/activation (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string] [:? :any] [:? :string]] :Workstream]}
  activate!
  "Append the person's :activated entry — the grant that nido's recipe runs on the workstream —
   naming `session` when it was given from one. Appends nothing while the recipe already runs; a
   deactivated workstream is activated again. Throws if the workstream is absent or closed, as read
   under the append lock. Given `then`, a function of the record, it runs under that lock once the
   grant stands, so a core command it issues follows from a ledger no close has moved since. Given
   `unit`, the entry names it as the unit this activation opens. Returns the record."
  ([project ws-id session] (activate! project ws-id session nil nil))
  ([project ws-id session then] (activate! project ws-id session then nil))
  ([project ws-id session then unit]
   (record-status! project ws-id
                   (fn [w]
                     (when (closure w)
                       (throw (ex-info (str "Workstream " ws-id " is closed: there is nothing to activate")
                                       {:reason :closed :ws-id ws-id})))
                     (when-not (= :activated (activation w))
                       (cond-> {:format :activated :by :person}
                         session (assoc :session session)
                         unit    (assoc :unit unit))))
                   then)))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  pause
  "The person's standing pause on `w`: its newest :paused entry's index row when no :resumed came
   after it, else nil (`standing-reading/pause`)."
  [w]
  (standing-reading/pause (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string] [:? :any]] :Workstream]}
  pause!
  "Append the person's :paused entry, with `note` saying why when given. Appends nothing while a
   pause already stands. Throws if the workstream is absent or closed, as read under the append
   lock. Given `then`, a function of the record, it runs under that lock once the pause stands, so
   a core command it issues follows from a ledger no resume has moved since. Returns the record."
  ([project ws-id note] (pause! project ws-id note nil))
  ([project ws-id note then]
   (record-status! project ws-id
                   (fn [w]
                     (when (closure w)
                       (throw (ex-info (str "Workstream " ws-id " is closed: there is nothing to pause")
                                       {:reason :closed :ws-id ws-id})))
                     (when-not (pause w)
                       (cond-> {:format :paused :by :person}
                         (not (str/blank? note)) (assoc :note note))))
                   then)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:? :any]] :Workstream]}
  resume!
  "Append the person's :resumed entry, lifting the standing pause. Appends nothing when none
   stands. Throws if the workstream is absent. Given `then`, a function of the record, it runs
   under the append lock once the pause is lifted, so a core command it issues follows from a
   ledger no pause has moved since. Returns the record."
  ([project ws-id] (resume! project ws-id nil))
  ([project ws-id then]
   (record-status! project ws-id
                   (fn [w] (when (pause w) {:format :resumed :by :person}))
                   then)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:maybe :string] [:? :any]] :Workstream]}
  deactivate!
  "Append the person's :deactivated entry — nido's recipe stops running on the workstream: no
   conductor, nothing owed, and its designs no longer gate its landing. Appends nothing unless the
   recipe runs. Throws if the workstream is absent. Given `then`, a function of the record, it runs
   under the append lock once the recipe is off, so a core command it issues follows from a ledger
   no activation has moved since. Returns the record."
  ([project ws-id session] (deactivate! project ws-id session nil))
  ([project ws-id session then]
   (record-status! project ws-id
                   (fn [w] (when (= :activated (activation w))
                             (cond-> {:format :deactivated :by :person} session (assoc :session session))))
                   then)))

(defn ^{:malli/schema [:=> [:cat :any :int] [:maybe :string]]}
  entry-text
  "The content of the entry at `seq-n` on the workstream record `w`, as it was written, or nil —
   `nido.coordinator.record.entry/text`."
  [w seq-n]
  (entry/text w seq-n))

(defn- read-entry-at
  "Parse the entry at `seq-n` on the workstream record `w`, through the READ
   contract, stamped with :seq/:at — or nil when absent or unparseable. Degrades
   to nil for the same reason latest-entry does: a reader following a citation
   has to be able to find nothing without the caller crashing."
  [w seq-n]
  (entry/parsed w seq-n))

(defn- ledger-of
  "The ledger of record `w`, its entries read as `read-entry-at` reads them, for a pure reading."
  [w]
  (ledger/read-by (:project w) (:id w) (:entries w) #(read-entry-at w %)))

(defn- span-of
  "The index rows of `kind` in the current generation's span of `w`, in ledger order — the one
   place the ledger's own checks and readings take designs and their decisions from. A retired
   generation's are neither the design a check is about nor evidence for or against it."
  [w kind]
  (filter #(= kind (:kind %)) (generation/current-span (:entries w))))

(def ^:private closure-kinds
  "The kinds whose newest says whether a workstream stands settled (`closure`)."
  standing-reading/closure-kinds)

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  closure
  "How the ledger says the workstream `w` stands settled: the newest :closed entry, unless a
   :reopened or a :phase-gate came after it — then nil. One that cannot be read is still closed,
   `{:seq n :unreadable? true}` (`standing-reading/closure`). Nil for a workstream that does not
   exist."
  [w]
  (standing-reading/closure (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  newest-choice
  "The newest stage choice on `w` — its :stage-set or :reopened — as `{:seq n :stage s}`, or nil
   when none was made. Read by its :seq: one whose payload no longer reads chooses nothing
   (:stage nil), rather than an older choice it replaced."
  [w]
  (standing-reading/newest-choice
   (ledger/handed (:project w) (:id w) (:entries w)
                  (into {} (map (juxt identity #(entry/parsed-of w %)))
                        (standing-reading/weighs :newest-choice)))))

(defn- check-design-intent!
  "A :design record's :intent names what the task is for. The schema sees one record and
   cannot resolve it, so the check belongs here — the one place that holds both the record
   and the ledger it is joining.

   The citation accepts ONE kind. A triage report is not a goal: it
   proposes candidate directions — `report/Direction` calls each one a branch a
   human picks BETWEEN — so one report stands for several possible units, and
   reading it as one unit's goal collapses a fan-out into a scalar. It belongs to
   the workstream, which is what holds the units a triage gives rise to.

   Anything else is refused too, so a design can never cite a review, a blocker or
   a baseline as the thing it is for."
  [w kind payload]
  (when (= :design kind)
    (when-let [n (get-in (edn/read-string payload) [:intent :seq])]
      (let [e (->> (:entries w) (filter #(= n (:seq %))) first)]
        (when-not (= :intent (:kind e))
          (throw (ex-info (str "Design cites intent entry " n
                               ", which is not an :intent entry on this "
                               "workstream")
                          {:seq n
                           :kind (:kind e)
                           :citable (->> (:entries w)
                                         (filter #(= :intent (:kind %)))
                                         (mapv (juxt :seq :kind)))})))))))

(defn- cites!
  "`record`'s citation at `path` names an entry of one of `kinds`, or nothing.

   The rule `check-design-intent!` already applies to a design's :intent,
   factored out because `standing` walks four more edges and each
   one has to be resolvable for the same reason: a :seq pointing at nothing
   reads downstream exactly like one pointing at a real record, so a retracted
   premise reached through a dangling edge would answer `no retraction found`
   rather than `this edge is broken`.

   Only the edges standing follows. The sequence references it never reads —
   :blocker-seq among them — are left exactly as they are: validating every
   number in the ledger is a different change, and one this design turned down."
  [w record path kinds what]
  (when-let [n (get-in record path)]
    (let [e (->> (:entries w) (filter #(= n (:seq %))) first)]
      (when-not (contains? kinds (:kind e))
        (throw (ex-info (str what " cites entry " n ", which is "
                             (if e (str "a " (:kind e)) "not on this workstream")
                             " — expected " (str/join " or " (sort (map str kinds))))
                        {:seq n :kind (:kind e)
                         :citable (->> (:entries w)
                                       (filter #(contains? kinds (:kind %)))
                                       (mapv (juxt :seq :kind)))}))))))

(def ^:private retractable-kinds
  "The kinds a :retraction may name: those a later record's :supersedes can name."
  #{:baseline :design :intent})

(defn- check-standing-citations!
  "Every edge `standing` walks resolves to an entry of the kind it expects.

   A :retraction's target and a :design-cleared's design are
   kinds of their own; a design's and a baseline's :supersedes were both
   writable and neither was ever checked — that pair is why this exists at all,
   :supersedes being the one citation in the ledger nothing had an opinion
   about. A baseline's :intent is the fifth, and it accepts what a design's
   does: an :intent entry and nothing else. A derived baseline's :fork is the
   sixth, and names the :fork entry on its own ledger.

   A :retraction reaches exactly the kinds a :supersedes can name, because a
   later record superseding the retracted one is the only thing that answers a
   retraction. A kind nothing supersedes — a :triage — could be retracted but
   never answered, and the workstream would be held at the retraction for good."
  [w kind payload]
  (when (#{:retraction :design-cleared :design :baseline :intent} kind)
    (let [r (edn/read-string payload)]
      (case kind
        :retraction      (let [n  (get-in r [:retracts :seq])
                               ek (->> (:entries w) (filter #(= n (:seq %))) first :kind)]
                           (when (and ek (not (contains? retractable-kinds ek)))
                             (throw (ex-info (str "Retraction cites entry " n ", a " ek
                                                  ", which nothing can supersede — so a"
                                                  " retraction of it could never be answered."
                                                  " Retractable: "
                                                  (str/join " or " (sort (map str retractable-kinds))))
                                             {:seq n :kind ek})))
                           (cites! w r [:retracts :seq] retractable-kinds "Retraction"))
        :design          (cites! w r [:supersedes :seq] #{:design}
                                 "Design :supersedes")
        :baseline        (do (cites! w r [:supersedes :seq] #{:baseline}
                                     "Baseline :supersedes")
                             (cites! w r [:intent :seq] #{:intent}
                                     "Baseline :intent")
                             (cites! w r [:fork :seq] #{:fork}
                                     "Baseline :fork"))
        :intent          (cites! w r [:supersedes :seq] #{:intent}
                                 "Intent :supersedes")
        :design-cleared  (cites! w r [:design :seq] #{:design} "Clearance")))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] [:maybe :map]]}
  inherited-delta
  "The design delta a forked unit's own design is laid over: the delta of the design its :fork
   cites — that design's own `:design`, over the delta its workstream inherited in turn. nil for a
   unit that was not forked, and for one forked from a design written before the Design stage
   envisioned designs, which holds no delta to inherit: its child re-envisions."
  [project w]
  (when-let [row (->> (:entries w) (filter #(= :fork (:kind %))) first)]
    (let [{{:keys [ws-id design]} :parent} (read-entry-at w (:seq row))
          parent (read-ws project ws-id)
          d      (some->> (:seq design) (read-entry-at parent))]
      (when (:envisioned d)
        (not-empty (rf/compose (inherited-delta project parent) (:design d)))))))

(defn- check-fork-citation!
  "A :fork names a parent that is another workstream, whose ledger holds a :design at the seq it
   cites — and a workstream is forked once.

   The only citation in the ledger that crosses workstreams, so the only one resolved against
   another ledger. It names an immutable entry, which is why resolving it once, here, is enough:
   nothing appended to the parent afterwards changes what the entry at that number is. Once,
   because a unit has one origin, and a second :fork would leave its lineage two answers to give.
   The design may be of any era: a child envisions its own, laid over the cited design's delta
   when that design has one (`inherited-delta`)."
  [project w kind payload]
  (when (= :fork kind)
    (let [{{:keys [ws-id design]} :parent} (edn/read-string payload)
          parent  (read-ws project ws-id)
          kind-at (fn [n] (->> (:entries parent) (filter #(= n (:seq %))) first :kind))]
      (cond
        (= ws-id (:id w))
        (throw (ex-info (str "A fork's parent is another workstream, and " ws-id " is this one")
                        {:ws-id ws-id}))

        (nil? parent)
        (throw (ex-info (str "Fork names parent workstream " ws-id ", which does not exist")
                        {:ws-id ws-id}))

        (not= :design (kind-at (:seq design)))
        (throw (ex-info (str "Fork cites design entry " (:seq design) " on " ws-id ", which is "
                             (if-let [k (kind-at (:seq design))] (str "a " k) "not on it")
                             " — expected a :design")
                        {:ws-id ws-id :seq (:seq design) :kind (kind-at (:seq design))}))

        (some #(= :fork (:kind %)) (:entries w))
        (throw (ex-info (str "Workstream " (:id w) " is already a fork — a unit has one origin")
                        {:ws-id (:id w)}))))))

(defn- check-merge-citation!
  "A design carrying :merges is the combination it says it is. The child it names is a fork of this
   workstream, forked within its current generation; it supersedes this workstream's current
   design and cites that design's intent; both it and the child's design are envisioned; and its
   `:design` delta is the three-way combination (`fabric/combine`), by name, of the delta the child
   was forked from, this workstream's current delta and the child's — appended only while no
   conflict stands.

   Held here as well as by the merge verb, so that a merge appending nothing else is true of the
   ledger rather than of one path to it."
  [project w kind payload]
  (when (= :design kind)
    (let [r (edn/read-string payload)]
      (when-let [{child-ws :ws-id {n :seq} :design} (:merges r)]
        (let [refuse  (fn [msg] (throw (ex-info msg {:merges (:merges r)})))
              child   (or (read-ws project child-ws)
                          (refuse (str "The merged design names child workstream " child-ws
                                       ", which does not exist")))
              forked  (some->> (:entries child) (filter #(= :fork (:kind %))) first :seq
                               (read-entry-at child))
              _       (when-not (= (:id w) (get-in forked [:parent :ws-id]))
                        (refuse (str child-ws " is no fork of " (:id w)
                                     ", so it is no child to merge here")))
              fseq    (get-in forked [:parent :design :seq])
              base-g  (generation/generation-of (:entries w) fseq)
              _       (when-not (= base-g (generation/current (:entries w)))
                        (refuse (str child-ws " was forked from the design at entry " fseq
                                     ", of generation " base-g " — it cannot merge into generation "
                                     (generation/current (:entries w)) " of " (:id w))))
              pd      (some->> (generation/current-design w) (read-entry-at w))
              cd      (read-entry-at child n)
              _       (doseq [[d what] [[pd (str "this workstream's current design" (some->> (:seq pd) (str ", entry ")))]
                                        [cd (str "the child's design, entry " n " on " child-ws)]]]
                        (when-not (:envisioned d)
                          (refuse (str "A merged design combines envisioned designs, and " what
                                       " is not one — envision it again (/design) first"))))
              inh     (inherited-delta project w)
              fd      (read-entry-at w fseq)
              base    (rf/compose inh (when (:envisioned fd) (:design fd)))
              {:keys [delta conflicts]} (rf/combine base
                                                    (rf/compose inh (:design pd))
                                                    (rf/compose base (:design cd)))]
          (cond
            (not= (get-in r [:supersedes :seq]) (:seq pd))
            (refuse (str "A merged design supersedes this workstream's current design, entry " (:seq pd)))

            (not= (get-in r [:intent :seq]) (get-in pd [:intent :seq]))
            (refuse (str "A merged design cites the intent the design it supersedes cites, entry "
                         (get-in pd [:intent :seq])))

            (seq conflicts)
            (refuse (str "A merged design is appended only while no conflict stands: "
                         (str/join "; " (for [{:keys [kind names]} conflicts]
                                          (str (name kind) " " (str/join " · " names))))))

            (not= delta (rf/compose inh (:design r)))
            (refuse (str "The merged design's :design is not the combination, by name, of the delta"
                         " the child was forked from, this workstream's current design and the"
                         " child's design"))))))))

(defn- superseded-goals
  "Every :intent :seq that a later :intent says it replaces.

   Read off the INDEX-resolved entries rather than a walk, because one hop is
   all this question needs: a chain is built one append at a time and every link
   was refused unless its target was live, so a superseded tip can only be
   reached by a citation written before the replacement existed — and that
   citation is exactly what the sequence guard in `standing` unseats on the read."
  [w]
  (into #{} (keep #(get-in (read-entry-at w (:seq %)) [:supersedes :seq]))
        (filter #(= :intent (:kind %)) (:entries w))))


(defn- goals-reached
  "Every goal `record`, of `kind`, rests on over `w`'s entries (`goals/goals-reached`)."
  [w kind record]
  (goals/goals-reached (ledger-of w) kind record))

(defn- live-goals
  "Every :intent :seq no later intent replaces, oldest first — the goals a new intent may
   supersede."
  [w]
  (let [dead (superseded-goals w)]
    (into [] (comp (filter #(= :intent (:kind %))) (map :seq) (remove dead)) (:entries w))))


(defn- live-tip
  "The live goal of the chain `goal-seq` is on (`goals/live-tip`)."
  [w goal-seq]
  (goals/live-tip (ledger-of w) goal-seq))

(declare goal-amendment)

(defn- check-goal-is-live!
  "Nothing a record stands on stands on a goal something has replaced.

   The other half of the amendment rule, and it closes the direction the
   sequence guard cannot. `standing` unseats records that ALREADY EXIST when a
   goal moves, by noticing a replacement appended after them; it says nothing
   about a record written AFTERWARDS. Append the amendment first and a design or
   a survey may still name the goal it replaced — every citation resolves, every
   kind is right, nothing postdates it, so nothing unseats it and it stands on a
   goal nobody holds.

   That is an authoring error rather than a propagation failure, so it is
   refused where authoring errors are refused. The refusal names every record
   still standing on the replaced goal, not only the one refused, and carries
   `goal-amendment`'s reading under :amendment, from which the arc says the
   whole chain owed. Its ex-data's `:reason :goal-superseded` is standing's word
   for the same fact, so a writer that cannot stop to re-author — a review round
   whose goal moved while it read — can tell this refusal from the rest. An
   :intent's own :supersedes is held to the same rule for a different reason: an
   amendment naming an already-replaced tip forks the chain and leaves the walk
   two answers to take.

   However many citations away, which is why this walks `goals-reached` rather
   than reading the record's own goal: a design naming the live goal over a
   baseline scoped for the replaced one, or a review of that baseline, stands on
   the replaced goal exactly as much. A baseline that is itself superseded is not
   refused here — that is a reading `standing` reports, not an authoring error.

   Refused over the WHOLE ledger rather than its recent end, which this rule can
   afford to claim because no intent on any ledger is superseded today — the
   field arrives with this change, so every supersession that will ever exist is
   appended under it."
  [w kind payload]
  (when (or (= :intent kind) (contains? goals/rests-on kind))
    (let [r     (edn/read-string payload)
          goals (if (= :intent kind)
                  (keep identity [(get-in r [:supersedes :seq])])
                  (goals-reached w kind r))]
      (when (seq goals)
        (let [dead (superseded-goals w)]
          (when-let [n (some dead goals)]
            (let [owed (when-not (= :intent kind) (goal-amendment w n))]
              (throw (ex-info (str (str/capitalize (name kind)) " stands on the goal at entry "
                                   n ", which a later intent has replaced"
                                   (if (= :intent kind)
                                     (str " — an amendment naming an already-replaced goal forks the chain;"
                                          " the live goal is entry " (live-tip w n))
                                     (when-let [{:keys [goal baseline baseline-stale? design design-stale?]} owed]
                                       (when (or baseline-stale? design-stale?)
                                         (str "; amending it to entry " goal " still owes a replacement for "
                                              (str/join " and "
                                                        (cond-> []
                                                          baseline-stale? (conj (str "the baseline at entry " baseline))
                                                          design-stale?   (conj (str "the design at entry " design)))))))))
                              (cond-> {:reason :goal-superseded :seq n :kind kind
                                       :superseded (vec (sort dead))}
                                owed (assoc :amendment owed)))))))))))

(defn- check-intent-says-its-goal!
  "An :intent joining a workstream that already states a goal says how it stands to it: it
   :supersedes a live goal, amending it, or is :independent, opening a second unit.

   Only the author knows which, and the ledger cannot tell them apart afterwards — a bare second
   intent roots a unit of its own, and an author who meant an amendment finds out only when the
   next design reaches both roots and is refused, on a different record, while the intent that
   caused it stands. So the question is asked at the one append that can answer it, and the
   refusal names the goal a :supersedes most likely meant: the newest one nothing replaces.
   A retracted goal is still live here, because only a :supersedes answers its retraction.

   The first intent on a workstream carries neither, since there is nothing to stand to, and is
   refused carrying either."
  [w kind payload]
  (when (= :intent kind)
    (let [r     (edn/read-string payload)
          goals (live-goals w)]
      (cond
        (and (empty? goals) (or (:supersedes r) (:independent r)))
        (throw (ex-info (str "This is the workstream's first intent, so there is no goal for it to"
                             " amend (:supersedes) or to stand beside (:independent true) — drop both")
                        {:supersedes  (get-in r [:supersedes :seq])
                         :independent (:independent r)}))

        (and (:supersedes r) (:independent r))
        (throw (ex-info (str "An intent either amends a goal (:supersedes) or opens a unit of its"
                             " own (:independent true), never both")
                        {:supersedes (get-in r [:supersedes :seq])}))

        (and (seq goals) (not (:supersedes r)) (not (:independent r)))
        (let [n (last goals)]
          (throw (ex-info (str "This intent names no goal it replaces, and entry " n
                               " already states this workstream's goal"
                               (when (next goals)
                                 (str " (the live goals are entries " (str/join ", " goals) ")"))
                               ". To amend that goal, add :supersedes {:seq " n " :why \"…\"}."
                               " To open a second unit of work, add :independent true — or fork"
                               " the unit (bb nido:workstream:fork) so it has a workstream of its own")
                          {:live-goals goals :meant n})))))))

(def ^:private trail-kinds
  "The records that say something HAPPENED, each of which names the design it
   happened under. The same four `reentry/trail-kinds` attributes, and the two
   lists have to stay in step: a kind that gains a monotone clause there and no
   citation here is a kind attributed by append order for ever."
  #{:implementation-completed :review :pr-opened :merged})

(defn- check-trail-attribution!
  "A trail record names the design it was made under, whenever there is one to
   name.

   CONDITIONAL ON THE LEDGER, which is why it is here and not in the schema: a
   workstream that holds no design has nothing for the record to cite, and work
   done before any design exists cannot be attributed to one. Calling that a
   violation would be inventing a generation to blame — the same refusal
   `reentry/generation` already makes by answering nil.

   Where a design DOES exist the citation is required, because the alternative is
   what the ledger did before: `:implementation-completed`, `:review`,
   `:pr-opened` and `:merged` cited nothing, so append order was the whole of the
   evidence. That is a fact about how the ledger was written rather than about
   what the records say, and it cannot survive a workstream holding more than one
   unit — `:merged` least of all, since `reopen!` clears `:closed` for the next
   landing and every earlier one stays in the ledger for ever.

   Except on a workstream a person deactivated: work done after the recipe was taken off was
   made under no design, so it cites none — a citation it does supply must still resolve."
  [w kind payload]
  (when (contains? trail-kinds kind)
    (let [designs (span-of w :design)
          r       (edn/read-string payload)]
      (when (and (seq designs) (nil? (get-in r [:design :seq]))
                 (not= :deactivated (activation w)))
        (throw (ex-info (str "A " (name kind) " must name the design it was made"
                             " under — this workstream holds " (count designs)
                             ", so append order is not evidence")
                        {:kind kind :designs (mapv :seq designs)})))
      ;; Only the REQUIREMENT is conditional on a design existing. A citation
      ;; that is supplied must resolve whatever the ledger holds, or a record on
      ;; a design-less ledger carries an invented :under that `trail-standing`
      ;; later reads as current.
      (cites! w r [:design :seq] #{:design}
              (str (str/capitalize (name kind)) " :design")))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :int]] [:set :string]]}
  design-claim-ids
  "The claim ids of the design at `design-seq` on `w`, as its effective model holds them — the
   design laid over the baseline it cites, what it declares broken taken out
   (`report-model/effective`), an envisioned design's delta over what `w` inherited where it was
   forked (`inherited-delta`): a child builds part of what its parent designed. The one set a
   trail record's :claims may name from. Empty when `design-seq` is nil, names no design, or the
   design's model holds no claims."
  [w design-seq]
  (let [design (when (and w design-seq) (read-entry-at w design-seq))
        design (cond-> design
                 (:envisioned design)
                 (update :design #(rf/compose (inherited-delta (:project w) w) %)))]
    (if-not (= :design (:format design))
      #{}
      (let [baseline (some->> (get-in design [:baseline :seq]) (read-entry-at w))
            laid     (fn [r] (assoc (or (report-model/model r) {})
                                        :elements (report-model/elements r)
                                        :claims (report-model/claims r)))]
        (into #{} (keep :id)
              (:claims (report-model/effective (laid baseline) (laid design)
                                               (report/broken-ids design))))))))

(def ^:private claims-kinds
  "The records that may name the claims of the design they cite they bear on, each read here
   for every place on it a :claims can sit."
  #{:layer-completed :implementation-completed :qa-plan})

(defn- named-claims
  "Every claim id record `r` of `kind` names — on itself or its steps."
  [kind r]
  (case kind
    (:layer-completed
     :implementation-completed)     (:claims r)
    :qa-plan                        (mapcat :claims (:steps r))
    nil))

(defn- check-trail-claims!
  "A trail record names only claims of the design it cites: every id in its :claims, its rows'
   and its steps', is a claim id of that design's effective model (`design-claim-ids`). A record
   citing no design — a slice's QA plan cites a recipe — may name none.

   An :implementation-completed names none of its own: its :claims is derived from its layers and
   stamped by the ledger (`stamp-implementation-claims`), so one supplied is refused."
  [w kind payload]
  (when (contains? claims-kinds kind)
    (let [r (edn/read-string payload)]
      (when (and (= :implementation-completed kind) (contains? r :claims))
        (throw (ex-info (str "An implementation-completed's :claims is derived from the :claims of its"
                             " design's layers and stamped by the ledger — supply none")
                        {:kind kind :claims (:claims r)})))
      (when-let [named (seq (distinct (named-claims kind r)))]
        (let [n       (get-in r [:design :seq])
              allowed (design-claim-ids w n)
              unknown (vec (remove allowed named))]
          (when (seq unknown)
            (throw (ex-info (str "A " (name kind) " names claims "
                                 (str/join ", " unknown)
                                 (if n
                                   (str ", which are not claims of the design it cites, entry " n
                                        (when (seq allowed)
                                          (str " — its claims are " (str/join ", " (sort allowed)))))
                                   " — it cites no design, so it may name none"))
                            {:kind kind :design n :unknown unknown}))))))))

(defn- stamp-implementation-claims
  "`payload`, an :implementation-completed, carrying the union of the :claims of the
   :layer-completed entries on `w` citing the same design — when there is at least one and every
   one of them names some. Any other payload, and one whose layers do not all name claims, is
   returned as it is."
  [w kind payload]
  (if-not (= :implementation-completed kind)
    payload
    (let [r      (edn/read-string payload)
          n      (get-in r [:design :seq])
          layers (when n
                   (into [] (comp (keep #(read-entry-at w (:seq %)))
                                  (filter #(= n (get-in % [:design :seq]))))
                         (span-of w :layer-completed)))]
      (if (and (seq layers) (every? (comp seq :claims) layers))
        (second (report/entry-payload kind (pr-str (assoc r :claims (vec (distinct (mapcat :claims layers)))))))
        payload))))


(defn- roots-of
  "Every root `record`, of `kind`, reaches over `w`'s entries (`goals/roots-of`)."
  [w record kind]
  (goals/roots-of (ledger-of w) record kind))

(defn- roots-at
  "Every root the entry at `seq-n` of `w` reaches (`goals/roots-at`)."
  [w seq-n]
  (goals/roots-at (ledger-of w) seq-n))

(defn- check-one-root!
  "A record reaches no more goals than one of its citations already does.

   That is what makes the closure a partition. A design may cite one intent while
   the baseline beneath it was scoped for an unrelated other: every citation
   resolves, every kind is right, and the record joins two units. Nothing else
   can see that, because every other check reads one citation at a time. The one
   record the rule does not ask is an :intent citing nothing, which opens a unit
   rather than joining any.

   INHERITING IS NOT JOINING, and the rule is phrased to admit it. A record
   reaching NONE — a decision on a design from before `:intent` was required —
   and one reaching SEVERAL — anything citing a design that served one goal
   while superseding a design under another, which is how a goal amendment was
   written before an intent could cite what it replaces — reach exactly what
   they cite. Refusing either strands that design mid-arc, unable to receive its
   own decision, review or supersession, and the only record that would unstick
   it is one misstating what the work stands on. Both are in the workstream's
   PRE-CONTRACT REGION, where `unit-of` addresses no unit.

   Neither can be MADE through this boundary, which is what keeps the region a
   boundary rather than a leak: a baseline and a design must cite a goal, and a
   record reaching none or several is admitted only citing one that already
   does, so every such record descends from one written before the contract. A
   kind outside the table — a note, a blocker, a landing — reaches nothing on
   its own account and is never asked, because it belongs to the workstream
   rather than to a unit that could be in doubt."
  [w kind payload]
  (when (contains? goals/stands-on kind)
    (let [record (edn/read-string payload)
          cited  (keep #(get-in record %) (goals/stands-on kind))
          roots  (roots-of w record kind)]
      (when (and (seq cited) (not-any? #(= roots (roots-at w %)) cited))
        (throw (ex-info (str "This " (name kind) " reaches " (count roots)
                             " goals — " (str/join ", " (sort roots))
                             " — more than any record it cites, so it belongs"
                             " to no single unit of work")
                        {:kind kind :roots (vec (sort roots))}))))))

(defn- check-seam-phase-ref!
  "A seam that says a phase closes it names that phase by its :claim. Malli sees
   the seam and the phase list in the same record but cannot express \"this string
   appears in that vector\", so the check lands beside the other cross-record one.

   It also does the work of a rule the schema deliberately does not encode: on a
   record with NO phase plan there is nothing for the claim to match, so a seam
   promising a phase will close it is refused rather than left standing as a
   commitment no plan schedules. That is the whole difference between a seam and
   a defect — the defect is the one nobody wrote down — and a seam pointing at a
   phase that does not exist reads downstream exactly like one pointing at a real
   phase, which is the same failure mode as a dangling :baseline :seq."
  [kind payload]
  (when (= :design kind)
    (let [r      (edn/read-string payload)
          claims (set (map :claim (:phases r)))
          orphan (->> (:seams r)
                      (filter #(= :phase (:closed-by %)))
                      (remove #(contains? claims (:phase %))))]
      (when (seq orphan)
        (throw (ex-info (str "Seam names a closing phase that is not in :phases: "
                             (str/join "; " (map :phase orphan)))
                        {:orphan-seams (mapv :what orphan)
                         :named        (mapv :phase orphan)
                         :phases       (vec claims)}))))))

(defn- check-clearance-owed!
  "A clearance is admitted only on the evidence that makes it one: the latest
   decision naming its design lets it proceed.

   Asked of entries this lock can see and never of `standing`, which reads this
   namespace. The third part — nothing blocked the design when it was cleared —
   IS standing's answer, read by the writer at a position it hands
   `append-entry-at!` — never stores — and that compare is what keeps the
   reading true at the write. That is why `append-entry!`
   refuses the kind outright: every reader that admits a design on a clearance
   naming it trusts this record, so one written with no round behind it is work
   nobody judged.

   Fails closed on a decision of the current generation nobody can parse, since the one unread may
   be the latest and may not proceed; a retired generation's decide nothing here."
  [w kind payload]
  (when (= :design-cleared kind)
    (let [n         (get-in (edn/read-string payload) [:design :seq])
          design    (read-entry-at w n)
          decisions (mapv #(read-entry-at w (:seq %)) (span-of w :design-decision))
          decision  (->> decisions (filter #(= n (:design-seq %))) last)
          refuse!   (fn [why] (throw (ex-info (str "Clearance names the design at entry "
                                                   n ", " why)
                                              {:design n :decision (:seq decision)})))]
      (cond
        (or (nil? design) (some nil? decisions))
        (refuse! "and an entry it rests on cannot be read")

        ;; An envisioned design is cleared by the fabric reading, and its clearance says which
        ;; (`nido.review.envision`): no decision round judges it.
        (:envisioned design)
        (when-not (:fabric (edn/read-string payload))
          (refuse! "which is envisioned, without the fabric reading that cleared it"))

        (nil? decision)
        (refuse! "which no decision round has judged")

        (not (report/proceeds? decision))
        (refuse! (str "whose latest decision recommends " (name (:recommend decision))
                      " and does not proceed"))))))

(defn- check-implementation-approved!
  "Refuse an implementation record on a workstream whose live design nothing
   cleared.

   A `:design-cleared` is a round having found the design implementable. A
   `:design-approved` — a person's grant, which ledgers from before every design
   was cleared by its round still hold — satisfies this floor too. A design
   carrying neither has had nothing say it may be built.

   ONLY when the workstream HAS a design, and that guard is the whole of the
   rule's aim. Measured across the live ledgers: of the 18 implementation
   records ever written, 7 are on workstreams carrying no design at all —
   scratch work and quick fixes, where the design arc was never in play and
   refusing enforces nothing. A rule without the guard would have refused 13 of
   the 18 and been switched off in a week, which is the failure `standing`
   documents for its own supersession rule. With it, the same rule refuses 6
   records across 4 workstreams, and every one of them is the thing FU-65
   names: a workstream that designed, never got the design granted, and
   recorded an implementation anyway.

   All four of those closed :done and three carry a :merged entry, which is
   what makes this worth a refusal rather than a reading. The projection
   already reports the gap — `lane.reentry` clamps such a workstream back to
   its design — but a clamp only decides what the position SAYS. Nothing
   consults it before the next entry, so the arc ran on past it four times and
   shipped.

   The LIVE design is the latest one, so a design superseded after it was
   cleared needs clearing again — which is the case worth catching rather than
   an awkward edge. Redesigning is how a rejected commitment gets replaced, and
   a clearance that carried over to whatever replaced it would admit the one
   thing no round judged.

   This is a NECESSARY condition and not `standing`, which can refuse for four
   further reasons and which the pipeline already asks before it will say a
   workstream is owed an implementation at all. It cannot be asked here:
   `standing` reads this namespace, so asking it back would be a cycle. What
   this adds is the floor underneath that — the pipeline governs what nido
   TELLS a session to do, and a person who implements anyway can still be
   refused the record that would carry the arc past the round that never cleared it."
  [w kind payload]
  (when (= :implementation-completed kind)
    ;; The design the record CITES, not the ledger's newest. Since a trail record
    ;; names what it was made under, the two come apart exactly where it matters:
    ;; work completed under a cleared D1 while an unjudged D2 sits above it is a
    ;; fact about D1, so asking D2's clearance would refuse the truth and admit
    ;; the lie. Falls back to the newest for a record citing none, which can only
    ;; be a workstream holding no design at all.
    (when-let [design (let [n (or (get-in (edn/read-string payload) [:design :seq])
                                  (generation/current-design w))]
                        (->> (span-of w :design) (filter #(= n (:seq %))) first))]
      (let [named   (fn [k] (->> (span-of w k)
                                 (keep #(get-in (read-entry-at w (:seq %)) [:design :seq]))
                                 set))
            granted (named :design-approved)
            cleared (named :design-cleared)]
        (when-not (or (contains? granted (:seq design))
                      (contains? cleared (:seq design)))
          (throw (ex-info (str "Nothing clears the live design (entry "
                               (:seq design) ") on " (:id w)
                               " — its decision round must proceed on it,"
                               " or it must be superseded")
                          {:design    (:seq design)
                           :granted   (vec (sort granted))
                           :cleared   (vec (sort cleared))
                           :ws-id     (:id w)})))))))

(defn- refuse-unguarded-clearance!
  "A `:design-cleared` goes through `append-entry-at!` and nowhere else.

   A clearance is an answer read at a position, and only the guarded writer can
   say that position has not moved since. Admitted here it would be a clearance
   compared against nothing — and the implementation floor above trusts one."
  [kind]
  (when (= :design-cleared kind)
    (throw (ex-info "A :design-cleared is appended only through append-entry-at!"
                    {:kind kind}))))

(def ^:private stamped-kinds
  "Kinds whose writer the appending verb stamps from where it runs: the talk of the seats and the
   conductor, a re-cut proposal, and the conductor's decision on a hand-back. Appended only
   through `append-stamped!` or `appending!`, which the verb that stamps them calls."
  #{:tension :accord :withdrawal :recut :conduct-decision})

(defn- refuse-unguarded-gate!
  "A `:phase-gate` goes through `open-phase!`, a `:sent-back` through `append-sent-back!`, and a
   stamped kind through `append-stamped!` — none through a generic append.

   A gate opens the next phase, and whether it may is a question about the workstream that only
   the writer asking it under the lock can answer. Admitted through a generic append it
   would move the plan with no one asking. A stamped kind's writer is stamped by the verb that
   appends it; a generic append would take it on the writer's word."
  [kind]
  (case kind
    :phase-gate (throw (ex-info "A :phase-gate is appended only through open-phase!" {:kind kind}))
    :sent-back (throw (ex-info "A :sent-back is appended only through append-sent-back!, which the send-back verb calls"
                               {:kind kind}))
    :agent-launch (throw (ex-info "An :agent-launch is a review loop's record, kept on its stream by nido.coordinator.agent/launch!"
                                  {:kind kind}))
    (cond
      (contains? stamped-kinds kind)
      (throw (ex-info (str "A " kind " is appended only through append-stamped! or appending!, its writer stamped"
                           " by the verb that calls it")
                      {:kind kind}))
      (contains? report/drain-kinds kind)
      (throw (ex-info (str "A " kind " is a drain's record, appended only through nido.coordinator.record.drain")
                      {:kind kind}))
      (contains? report/establish-kinds kind)
      (throw (ex-info (str "A " kind " is an Establish workstream's record, appended only through"
                           " nido.coordinator.record.establish")
                      {:kind kind})))))

(defn- refuse-design-between-phases!
  "No :design joins a workstream closed :between-phases. Its plan is paused under the
   design its close names, and a design written while it waits would put one gate on
   the board and open another; a newer design takes over after the gate opens."
  [w kind]
  (when (and (= :design kind) (= :between-phases (:outcome (closure w))))
    (throw (ex-info (str (:id w) " is waiting between phases — open the next phase before"
                         " writing a design over it")
                    {:ws-id (:id w) :kind kind}))))

(defn- check-clearance-earned!
  "A `:design-cleared` records a round that ran, over a design on the ledger, at
   the position it was compared at.

   The decision is on the ledger under the lock, so it is asked rather than
   trusted to the writer: a `:design-decision` naming the design that
   `report/proceeds?`. The shared predicate rather than the recorded
   `:recommend`, because this is one more reader of the one clearance answer:
   testing the recommendation refused an advisory-only round that the clearance
   writer had accepted, leaving a design with nothing that could clear it. Not
   `standing` — it
   reads this namespace, and
   re-deriving it under the lock is the alternative the design turned down.
   The stale refusal is what answers for standing: any append after the
   writer's reading moves the position, so nothing can land in between.

   The POSITION is not among them, and the record carries none. It is
   `append-entry-at!`'s own argument, compared under this same lock, so a
   clearance's place in the ledger IS the snapshot it was written against — a
   field restating it could only ever agree or be wrong.

   Without it a clearance was admitted on its kind alone, and an append supplied
   the decision no round had reached."
  [w kind payload at]
  (when (= :design-cleared kind)
    (let [r        (edn/read-string payload)
          n        (get-in r [:design :seq])
          proceeds (->> (span-of w :design-decision)
                        (map #(read-entry-at w (:seq %)))
                        (some #(and (= n (:design-seq %))
                                    (report/proceeds? %))))
          design   (read-entry-at w n)]
      (cond
        ;; An envisioned design is cleared by the fabric reading its clearance carries
        ;; (`check-clearance-owed!`), never by a decision round.
        (:envisioned design)
        nil

        (not proceeds)
        (throw (ex-info (str "Clearance names the design at entry " n
                             ", and no :design-decision on " (:id w)
                             " recommends proceeding on it — a clearance records"
                             " a round, and none reached it")
                        {:design n :ws-id (:id w)}))

        (nil? design)
        (throw (ex-info (str "Clearance names the design at entry " n
                             ", which cannot be read")
                        {:design n :ws-id (:id w)}))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :Path]}
  append-lock-path
  "The lock that serialises appends to one workstream — `cstate/append-lock-path`."
  [project ws-id]
  (cstate/append-lock-path project ws-id))

(defn- locked
  "Answer `f` holding workstream `ws-id`'s append lock, every read under it asked of the core. What
   is read under it decides whether to append, so an entry whose content could not be read is
   refused there by name (`entry/*deciding*`) — for every writer, none of them asking for it."
  [project ws-id f]
  (io/with-file-lock (append-lock-path project ws-id)
    (fn [] (binding [*under-lock* true] (deciding f)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :int]}
  latest-seq
  "The seq of the newest entry on workstream `ws-id`'s ledger as the core holds it now, or 0."
  [project ws-id]
  (or (:seq (peek (vec (:entries (binding [*under-lock* true] (read-ws project ws-id)))))) 0))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  ledger-stamp
  "A value that moves whenever workstream `ws-id`'s ledger or identity does: its newest seq and
   its identity. For a cache keyed on what changed, so it is not itself a read of the record."
  [project ws-id]
  (when-let [w (record-of ws-id (core-state project ws-id))]
    [(:seq (peek (:entries w))) (hash (dissoc w :entries))]))

(defn ^{:malli/schema [:=> [:cat :Workstream :int] [:maybe :int]]}
  unit-of
  "The unit the entry at `seq-n` belongs to, addressed by its root goal's :seq —
   an :intent — or nil when it belongs to the workstream rather than to any
   unit.

   RESOLVED, never stored. The citations already connect a record to the goal it
   descends from, so a field beside them would be a second answer to a question
   the graph settles — and the one that drifts. It is the same refusal `place`,
   `reentry` and `standing` all make about their own readings, for the same
   reason.

   Total over the ledger: every entry answers, and the two honest answers are a
   :seq and nil. Four routes reach nil and they need no rules of their own,
   because none of the four is owed to a unit: a kind that stands on nothing —
   a note, a blocker, a review analysis; a landing, which NAMES the design whose
   work it carries and stands on none of it; a record inheriting rootlessness
   from a design written before the intent citation was required; and a record
   reaching several goals, which `check-one-root!` admits only where it inherits
   them from a record written before an intent could cite what it replaces.
   Each is reported as the workstream's rather than assigned to whichever unit
   happens to surround it, because putting a record in a unit its author never
   placed it in is the error this walk exists to refuse."
  [w seq-n]
  (let [roots (roots-at w seq-n)]
    (when (= 1 (count roots))
      (first roots))))

(defn ^{:malli/schema [:=> [:cat :Workstream :int] [:maybe :map]]}
  goal-amendment
  "How far the amendment of the goal at `goal-seq` has got, or nil when there is none to read:
   `{:goal <the live goal> :replaces <the goal it supersedes>
     :baseline <seq>? :baseline-stale? <bool> :design <seq>? :design-stale? <bool>}`
   (`goals/amendment`)."
  [w goal-seq]
  (goals/amendment (ledger-of w) goal-seq))

(defn ^{:malli/schema [:=> [:cat :Workstream] :boolean]}
  holds-design?
  "Does the current generation of `w` hold a :design at all? — the span `check-trail-attribution!`
   requires a citation over, so a writer skips exactly where the append would refuse.

   A PRESENCE CHECK, and never a citation source. Every trail record records
   work and cites the design that work named: a PR the one its publisher names,
   a merge the PR's own records, a review the design its rounds judged against.
   When nothing names one, the writer skips the record and says so rather than
   filing it under the newest design — append order is not evidence of which
   design work was done under. What those writers need is only whether a
   citation was owed at all, which is this.

   A boolean on purpose: an answer that cannot be read as `which design` is one
   no writer can fall back to for a citation.

   Off the INDEX, so it parses nothing."
  [w]
  (boolean (seq (span-of w :design))))

(defn- index-row
  "The index row for an entry, short of its :seq, which the core numbers it with: what `entry`
   carried, plus the ledger's own stamps, plus the design it names.

   `:under` MIRRORS the record's `:design :seq` onto the index, and is the one
   field here that comes out of the payload. It is a citation the author wrote,
   copied the way `:kind` already is — not a conclusion, which is what the index
   may never hold. It is mirrored because `reentry/trail-standing` reads the
   index and parses nothing, deliberately: that is what keeps the re-entry clamp
   affordable on a board computing a position per rendered row, and an
   attribution only readable by parsing every trail entry would have cost exactly
   that. Absent on rows written before the citation existed, where
   `reentry/generation` is still the answer."
  [entry payload ext]
  (let [gate?    (= :phase-gate (:kind entry))
        retract? (= :retraction (:kind entry))
        body     (when (or gate? retract? (contains? trail-kinds (:kind entry))) (edn/read-string payload))
        under    (get-in body [:design :seq])]
    (cond-> (assoc entry :at (clock/now-iso) :ext ext)
      under (assoc :under under)
      ;; A gate's phase is mirrored for the same reason: `record.phase/progress`
      ;; reads the index it is handed and parses nothing.
      gate? (assoc :opens (:opens body))
      (and gate? (:phase body)) (assoc :phase (:phase body))
      ;; And a retraction's target, which `record.generation` reads to tell a retraction that
      ;; belongs to no generation — of a baseline or an intent — from one that does.
      retract? (assoc :retracts (get-in body [:retracts :seq])))))

;; ── Generations ──────────────────────────────────────────────────────────────

(def ^:private citing-keys
  "The keys under which a record of any kind names an entry of a ledger by its bare number, beside
   every key ending in `-seq`."
  #{:seq :reasks :carried-from :between-phases :blocker :answer :settled-by :applied-in})

(def ^:private kind-citing-keys
  "The further keys under which a record of one kind names entries of its own ledger by bare
   number — one, or a vector of them. Kept by kind because the same words elsewhere name something
   else: a slice's :recipe and :plan, and a QA plan's or a review's :batch :plan, are entries of the
   drain's ledger, and an improvement's :claim is a place in its plan."
  {:recipe-proposed     #{:claim}
   :recipe-rejected     #{:proposal}
   :recipe              #{:proposal}
   :census              #{:recipe}
   :slice-planned       #{:rests-on :census :replaces}
   :slice-withdrawn     #{:plan}
   :slice-started       #{:plan}
   :start-refused       #{:plan}
   :misfit-answered     #{:misfit :design :move :proposal}
   :moved               #{:from :plan}
   :residue             #{:from}
   :residue-disposed    #{:residue :plan}
   :exit-observed       #{:census}
   :claim-approved      #{:design}
   :autonomy-granted    #{:claim :recipe}
   :establish-rejected  #{:proposal}
   :establish-concluded #{:proposal}})

(defn- cited-seqs
  "Every entry of the ledger of workstream `ws-id` its `record` of `kind` cites: each number under
   one of `citing-keys`, a key ending in `-seq`, or one of the kind's own `kind-citing-keys`. A
   citation naming another ledger — one carrying another workstream's `:ws-id`, a fork's `:parent`,
   a merge's `:merges` — is not one of this ledger's and is left out; one carrying this
   workstream's own is. The `:ws-id` of a :slice-started names the slice that started, not the
   ledger its plan is on."
  [ws-id kind record]
  (let [own    (get kind-citing-keys kind #{})
        cites? (fn [k] (or (citing-keys k) (own k) (str/ends-with? (name k) "-seq")))]
    (letfn [(walk [x]
              (cond
                (map? x)  (when (= ws-id (:ws-id x ws-id))
                            (mapcat (fn [[k v]]
                                      (cond (#{:parent :merges} k)          nil
                                            (and (int? v) (cites? k))       [v]
                                            (and (sequential? v) (own k))   (filter int? v)
                                            :else                           (walk v)))
                                    x))
                (coll? x) (mapcat walk x)))]
      (distinct (walk (cond-> record (= :slice-started kind) (dissoc :ws-id)))))))

(defn- check-generation-citations!
  "A record cites, beyond what belongs to no generation, only entries of its own generation — but
   for two crossings: a record cites the `:generation` that opened its own, which is of its own
   already; and the first design of a generation supersedes the design that governed the one before
   it.

   Asked only of a ledger a generation has been opened on: on any other every entry is the first
   generation's, and the walk would find nothing to refuse."
  [w kind payload]
  (when (and (generation/opened-by (:entries w)) (contains? report/event-schemas kind))
    (let [entries (:entries w)
          record  (edn/read-string payload)
          cur     (generation/current entries)
          opened  (generation/opened-by entries)
          first?  (empty? (span-of w :design))
          allowed (cond-> #{}
                    (and (= :design kind) first?)
                    (into (keep identity [(generation/closed-design w (:seq opened))])))]
      (doseq [n (cited-seqs (:id w) kind record)
              :let [g (generation/generation-of entries n)]
              :when (and g (not= g cur) (not (allowed n)))]
        (throw (ex-info (str "A " (name kind) " of generation " cur " cites entry " n
                             ", of generation " g " — a record cites only its own generation's"
                             " entries, besides what belongs to none")
                        {:kind kind :seq n :generation g :own cur}))))))

(defn- check-generation-ids!
  "A design is held to the generation-defining ids its generation fixed: those the `:generation`
   opening it carries, or in a first generation those of the first design marking any element to
   be cleared or approved. Before any is fixed nothing is held."
  [w kind payload]
  (when (= :design kind)
    (when-let [fixed (generation/fixed-ids w)]
      (let [marked (generation/defining-ids (edn/read-string payload))]
        (when-not (= fixed marked)
          (throw (ex-info (str "This generation fixed its generation-defining ids as "
                               (str/join ", " (sort fixed)) ", and the design marks "
                               (if (seq marked) (str/join ", " (sort marked)) "none")
                               " — a generation keeps the ids it fixed")
                          {:fixed (vec (sort fixed)) :marked (vec (sort marked))})))))))

(defn- check-first-design-supersedes!
  "The first design of a re-cut generation supersedes the design that governed the generation it
   closes — which is how that design's claims, rejected alternatives and grants carry forward
   without a new intent or baseline."
  [w kind payload]
  (when (= :design kind)
    (when-let [opened (generation/opened-by (:entries w))]
      (when (empty? (span-of w :design))
        (when-let [closed (generation/closed-design w (:seq opened))]
          (let [n (get-in (edn/read-string payload) [:supersedes :seq])]
            (when-not (= closed n)
              (throw (ex-info (str "The first design of generation "
                                   (generation/current (:entries w)) " supersedes the design that"
                                   " governed the generation before it, entry " closed
                                   (when n (str " — not entry " n)))
                              {:closed closed :supersedes n})))))))))

(defn- check-stamped-citations!
  "An accord and a withdrawal name a tension, and a re-cut the tensions it was raised from."
  [w kind payload]
  (when (#{:accord :withdrawal :recut} kind)
    (let [r (edn/read-string payload)]
      (case kind
        (:accord :withdrawal) (cites! w r [:tension :seq] #{:tension} (str/capitalize (name kind)))
        :recut (doseq [i (range (count (:tensions r)))]
                 (cites! w r [:tensions i :seq] #{:tension} "Re-cut"))))))

(defn- check-drain-closed-done!
  "A drain is closed done only on its observed exit: a :closed :done joins a drain's ledger only
   when an :exit-observed stands newer than every :closed and :reopened on it — which lane-drain's
   close appends just before it. Any other close of a drain to :done, a generic close among them,
   is refused (:exit-not-observed)."
  [w kind payload]
  (when (and (= :closed kind)
             (some #(= :drain (:kind %)) (:entries w))
             (= :done (:outcome (edn/read-string payload))))
    (let [newest (fn [ks] (or (:seq (last (filter #(ks (:kind %)) (:entries w)))) 0))]
      (when-not (> (newest #{:exit-observed}) (newest #{:closed :reopened}))
        (throw (ex-info (str (:id w) " is a drain: it is closed done only by its close, on its observed exit")
                        {:reason :exit-not-observed :ws-id (:id w)}))))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  phase-opened-at
  "When the phase `w` is in was opened, or nil in its first, or with no phases
   (`reading.phase/opened-at`)."
  [w]
  (reading-phase/opened-at (:entries w)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  between-phases?
  "Whether `w` is closed between phases (`reading.drain/between-phases?`)."
  [w]
  (reading-drain/between-phases? (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  stands-landed?
  "Whether workstream `ws-id` of `project` stands landed, its last phase included
   (`reading.drain/landed?`). The one landed reading of a slice — the append's check and
   source-drain's `landed?` read it."
  [project ws-id]
  (some-> (read-ws project ws-id) ledger-of reading-drain/landed?))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  reopened?
  "Whether `w` is open because it was reopened, and has not landed since
   (`reading.drain/reopened?`)."
  [w]
  (reading-drain/reopened? (ledger-of w)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :boolean]}
  shut?
  "Whether workstream `ws-id` of `project` is closed, by the core or on its ledger (`closure`). A
   Done or a Drop closes it in the core alone, and a pass that has still to write that on the ledger
   may have failed to, so a reader deciding what a drain starts asks both."
  [project ws-id]
  (boolean (or (:closed? (core-state project ws-id))
               (some-> (read-ws project ws-id) closure))))

(defn ^{:malli/schema [:=> [:cat :project/id :any] [:maybe :map]]}
  said-by-drain
  "What the drain of slice `w` of `project` says of it, each a delay (`reading.drain/said-of`), or nil
   when `w` is no slice or its drain cannot be read. Read here, because this stratum sits below the
   drain's own records."
  [project w]
  (let [{:keys [drain plan]} (reading-drain/slice-birth (entry/ledger-of (:project w) (:id w) w))]
    (when-let [d (some->> drain (read-ws project))]
      (reading-drain/said-of (entry/ledger-of project (:id d) d) (:id w) (phase-opened-at w) plan #(stands-landed? project %)))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  slice-review-passed?
  "Whether slice `w`'s NEWEST :review of its batch passed, against the batch as it holds it now
   (`reading.drain/slice-review-passed?`). The one reading of a slice's readiness: the pipeline's
   position, lane-drain's landing and every landing's record read it."
  [w]
  (reading-drain/slice-review-passed? (entry/ledger-of (:project w) (:id w) w) (some-> (:batch (said-by-drain (:project w) w)) deref)))

(defn ^{:malli/schema [:=> [:cat :project/id :any] :any]}
  slice-unlandable
  "Why slice `w` of `project` may not land yet for what it rests on or its review of its batch, with
   :message, or nil when neither holds it (`reading.drain/slice-unlandable`). The append of its landing
   reads it alone; whatever gives or runs a landing reads it through lane-pipeline's `slice-held`,
   which asks that everything else settled too."
  [project w]
  (reading-drain/slice-unlandable (entry/ledger-of (:project w) (:id w) w) (said-by-drain project w)))

(defn- check-slice-landing!
  "A drain's slice is landed only when `slice-unlandable` answers nil: a :merged, or a :closed
   :done, joins a slice's ledger only then — whichever path records the landing, `nido:land:record`
   and a generic close among them."
  [project w kind payload]
  (when (or (= :merged kind)
            (and (= :closed kind) (= :done (:outcome (edn/read-string payload)))))
    (when-let [why (slice-unlandable project w)]
      (throw (ex-info (:message why) (-> why (dissoc :message) (assoc :ws-id (:id w))))))))

(defn- check-qa-cast!
  "A walk of plan `n`, `plan`, casts every role a step of it is performed as, once each, and no
   role it does not declare: a step walked as nobody, or a role played by an account the plan never
   asked for, is not the walk the plan describes. A plan from before roles declares none and is
   walked by no cast."
  [n plan walk]
  (let [declared (set (keep :id (:roles plan)))
        used     (distinct (keep :role (:steps plan)))
        cast     (mapv :role (:cast walk))
        twice    (keep (fn [[r c]] (when (> c 1) r)) (frequencies cast))
        uncast   (remove (set cast) used)
        extra    (distinct (remove declared cast))]
    (when (or (seq uncast) (seq twice) (seq extra))
      (throw (ex-info (str "A QA walk casts every role a step of plan " n " is performed as, once each, "
                           "in :cast [{:role :account}]"
                           (when (seq uncast) (str "; not cast: " (str/join ", " uncast)))
                           (when (seq twice) (str "; cast twice: " (str/join ", " twice)))
                           (when (seq extra) (str "; not a role of the plan: " (str/join ", " extra)))
                           (when (seq uncast)
                             (str " — a role no account in its declared state can play is asked of the "
                                  "person, and the walk is not recorded")))
                      {:seq n :uncast (vec uncast) :twice (vec twice) :extra (vec extra)})))))

(defn- check-qa-plan-yardstick!
  "A QA plan cites exactly the yardstick the QA reading will count it by, and nothing else: on a
   drain slice its batch, {:batch {:plan P}} — the plan on its drain it was started from, whose
   instances it makes live — and on any other workstream a :design on its own ledger,
   {:design {:seq N}}. An accepted plan the reading never counts would be a trap, so each refusal
   names the citation this workstream's plan must carry."
  [project w r]
  (let [cited (select-keys r [:design :recipe :batch])
        birth (some->> (first (filter #(= :slice (:kind %)) (:entries w))) :seq (read-entry-at w))]
    (when-not (= 1 (count cited))
      (throw (ex-info (str "A QA plan cites exactly one yardstick"
                           (if birth
                             " — on this slice, its batch, as {:batch {:plan P}}"
                             " — here, the design it plans, as {:design {:seq N}}"))
                      {:cited cited})))
    (if birth
      (let [p    (:plan birth)
            want (str "{:batch {:plan " p "}}, the batch slice " (:id w) " was started from")]
        (when-not (= p (get-in r [:batch :plan]))
          (throw (ex-info (str "A QA plan on a slice cites its batch, as " want
                               (cond
                                 (:design r) " — a slice holds no design of its own, so a plan citing one is never counted"
                                 (:recipe r) " — a recipe version is method, not what the slice makes live"
                                 :else       (str " — not plan " (get-in r [:batch :plan]))))
                          {:cited cited :required {:batch {:plan p}}}))))
      (do (when-not (:design r)
            (throw (ex-info (str "A QA plan here cites the design it plans, as {:design {:seq N}} — "
                                 "only a drain slice's plan cites its batch")
                            {:cited cited :required :design})))
          (cites! w r [:design :seq] #{:design} "QA plan :design")))))

(defn- check-qa-citations!
  "A QA plan cites its yardstick (`check-qa-plan-yardstick!`), and a QA walk the :qa-plan it walks — a :product plan,
   with exactly one result for every step id of it. A plan with no product surface has no steps to
   walk, and a walk missing a step, or naming one twice or one the plan lacks, did not walk the
   plan it cites; nor did one that does not cast the plan's roles (`check-qa-cast!`). Whether a
   walk's screenshots are kept is the writing verb's to check: their bytes
   are no ledger's."
  [project w kind payload]
  (when (#{:qa-plan :qa-walk} kind)
    (let [r (edn/read-string payload)]
      (case kind
        :qa-plan (check-qa-plan-yardstick! project w r)
        :qa-walk (let [n    (get-in r [:plan :seq])
                       _    (cites! w r [:plan :seq] #{:qa-plan} "QA walk :plan")
                       plan (read-entry-at w n)]
                   (when-not plan
                     (throw (ex-info (str "QA walk cites plan " n ", which cannot be read") {:seq n})))
                   (when-not (= :product (:surface plan))
                     (throw (ex-info (str "QA walk cites plan " n ", whose surface is "
                                          (pr-str (:surface plan)) " — only a :product plan is walked")
                                     {:seq n :surface (:surface plan)})))
                   (let [want  (mapv :id (:steps plan))
                         got   (mapv :step (:results r))
                         twice (keep (fn [[s c]] (when (> c 1) s)) (frequencies got))
                         miss  (remove (set got) want)
                         extra (remove (set want) got)]
                     (when (or (seq twice) (seq miss) (seq extra))
                       (throw (ex-info (str "A QA walk gives exactly one result for every step of plan " n
                                            (when (seq miss) (str "; missing: " (str/join ", " miss)))
                                            (when (seq twice) (str "; given twice: " (str/join ", " twice)))
                                            (when (seq extra) (str "; not in the plan: " (str/join ", " extra))))
                                       {:seq n :missing (vec miss) :twice (vec twice) :extra (vec extra)})))
                     (check-qa-cast! n plan r)))))))

(defn- check-append!
  "Every refusal an append makes of `payload` joining `w`, in the order `append-entry!` asks them.
   Shared by the two writes that give an entry its index row — a new entry, and one an interrupted
   append left on disk — so neither indexes an entry past a check the other would have made."
  [project w kind payload]
  (refuse-unguarded-clearance! kind)
  (refuse-design-between-phases! w kind)
  (check-design-intent! w kind payload)
  (check-standing-citations! w kind payload)
  (check-qa-citations! project w kind payload)
  (check-fork-citation! project w kind payload)
  (check-merge-citation! project w kind payload)
  (check-intent-says-its-goal! w kind payload)
  (check-goal-is-live! w kind payload)
  (check-trail-attribution! w kind payload)
  (check-trail-claims! w kind payload)
  (check-one-root! w kind payload)
  (check-seam-phase-ref! kind payload)
  (check-implementation-approved! w kind payload)
  (check-generation-citations! w kind payload)
  (check-generation-ids! w kind payload)
  (check-first-design-supersedes! w kind payload)
  (check-stamped-citations! w kind payload)
  (check-drain-closed-done! w kind payload)
  (check-slice-landing! project w kind payload))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map :string] :nil]}
  check-entry
  "Throw exactly what `append-entry!` would throw for `content` joining this ledger now, and write
   nothing. Nil when the append would be taken.

   Against the ledger as it is read, under no lock, so it answers for this moment only: an append
   landing between the check and the write can still change the answer. It is for an author
   checking a record before handing it over, never a guard in place of the append's own."
  [project ws-id entry content]
  (refuse-unguarded-gate! (:kind entry))
  (let [w (or (read-ws project ws-id)
              (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
        [_ payload] (report/entry-payload (:kind entry) content)]
    (check-append! project w (:kind entry) payload)
    nil))

(defn- person-entry?
  "Whether an entry of `kind` holding `payload` is one a person's act on coordination leaves: one
   whose payload says it is by the person, whatever its kind — a close, a reopen, a drain's recipe
   or claim they approve, an Establish outcome they conclude, a :recut stamped as written by them
   (`report/Writer`) — or one of the kinds only their act
   leaves though its payload need not say so: their activation, deactivation or pause, their answer
   to a blocker, the findings round they file, the phase's gate they assert, the triage they accept,
   and the :landing :renewed of their Land at a refused landing. A kind an agent appends too, whose
   payload does not say who did, is theirs when its writer says so (`append-entry!`'s :person?).
   Its append is sent as their input, ahead of the background's."
  [kind payload]
  (let [says (fn [k v] (= v (k (try (edn/read-string payload) (catch Exception _ nil)))))]
    (or (contains? #{:activated :deactivated :paused :resumed :blocker-answered
                      :findings :phase-gate :triage-accepted} kind)
        (and (= :landing kind) (says :step :renewed))
        (says :by :person)
        (says :by {:as :person}))))

(defn- commit-entry!
  "Commit the entry `row` with `payload` to workstream `ws-id`, appended after the ledger `w` was
   read as, and answer the seq the core committed it at. The core refuses it as stale when anything was appended since
   `w` was read — which the append lock should make impossible — and that refusal is thrown, so
   no entry is ever numbered from a ledger it was not checked against. `how` is merged into the
   command: an append made under a review claim names its holder, which the core decides against
   the claim it holds. Its :person? is no part of the command: it says the append is a person's
   act, sent as their input."
  [project ws-id w row payload {:keys [person?] :as how}]
  (let [after (or (:seq (peek (vec (:entries w)))) 0)
        k     (client/ws-key project ws-id)
        ck    (command-key k (:kind row) ws-id (str "append/" k "/" (random-uuid)))
        cmd   (merge (cond-> {:command :append-entry :after after :row row :content payload}
                       ;; an activation binds the recipe again, as the registry declares it now
                       (= :activated (:kind row)) (assoc :binding (registry-binding project)))
                     (dissoc how :person?))
        o     (if (or person? (person-entry? (:kind row) payload))
                (client/command! k (:key ck) cmd {:input? true})
                (client/command! k (:key ck) cmd))]
    (when (client/unavailable? o) (client/value! o :events))
    (if (contains? o :events)
      (:seq (:row (first (:events o))))
      (do (when (contains? o :refused) (refused! ck))
          (throw (ex-info (str "The core refused the " (name (:kind row)) " append on " ws-id ": "
                               (pr-str (or (:refused o) (:error o))))
                          {:ws-id ws-id :kind (:kind row) :outcome o}))))))

(def ^:private compared
  "For a kind appended only where the ledger does not already say the same: `:with`, the kinds whose
   entries say whether it does; `:since`, the seq on `w` after which they count, where not all do;
   and `:same`, what two entries that say the same agree in. A blocker is answered once, a verdict
   accepted once until a dismissal of it is restored, and a census's exit observed once per opening
   of its drain."
  {:blocker-answered {:with #{:blocker-answered} :same :blocker-seq}
   :triage-accepted  {:with  (standing-reading/weighs :verdict)
                      :since #(standing-reading/restored-at (ledger-of %))
                      :same  :triage-seq}
   :exit-observed    {:with  #{:exit-observed}
                      :since #(reduce max 0 (keep (fn [e] (when (#{:closed :reopened} (:kind e)) (:seq e))) (:entries %)))
                      :same  :census}})

(defn- said-already
  "The entry of `w` that says what one of `kind` holding `payload` would, or nil — refused, naming
   the entry, where the content of one it is compared with could not be read. Compared here, on what
   this append reads, because its caller may have decided from a read that left out an entry it could
   not read, though it reads now."
  [w kind payload]
  (when-let [{:keys [with since same] :or {since (constantly 0)}} (compared kind)]
    (let [w' (if (= #{kind} with)
               (let [n (since w)] (update w :entries (partial filterv #(> (:seq %) n))))
               w)
          _  (run! #(entry/every-of w' %) with)
          n  (since w)
          k  (same (edn/read-string payload))]
      (some #(when (and (> (:seq %) n) (= k (same %))) %) (entry/every-of w' kind)))))

(defn- append-said!
  "Answer for the append of `row` with `payload`, which entry `e` of `w` says already. Made again
   under the bound write key it was committed under — its process died after the commit, or the
   answer was lost — it is answered the seq it was committed at, so what follows from it is done:
   asked of the core as the entry after which `e` stands, which the core answers by the key where
   it committed it and refuses as stale where it did not. Any other is refused, naming `e`."
  [project ws-id w {:keys [kind] :as row} payload how {:keys [seq]}]
  (or (when *write*
        (try (commit-entry! project ws-id (update w :entries (partial filterv #(< (:seq %) seq))) row payload how)
             (catch clojure.lang.ExceptionInfo e
               (when-not (= :stale (get-in (ex-data e) [:outcome :refused :reason])) (throw e)))))
      (throw (ex-info (str "Entry " seq " of " (:id w) ", a " kind ", already says what is to be recorded;"
                           " nothing was appended")
                      {:reason :entry-already-said :project (:project w) :ws-id (:id w) :seq seq :kind kind}))))

(defn- append-locked!
  "The append, for a caller already holding the append lock over `w`: make every check, then
   commit the entry to the core after the ledger `w` was read as. Returns the entry's seq.
   An entry implies no change to the record beside its index row: whatever it decides, the ledger
   is where it is read from. One of a `compared` kind is appended only where the ledger does not say
   the same (`said-already`), whatever its caller read; made again under its write key it is answered
   as it was the first time (`append-said!`)."
  ([project ws-id w entry content] (append-locked! project ws-id w entry content nil))
  ([project ws-id w entry content how]
   (binding [entry/*deciding* false]
     (let [[ext payload] (report/entry-payload (:kind entry) content)]
       (if-let [e (said-already w (:kind entry) payload)]
         (append-said! project ws-id w (index-row entry payload ext) payload how e)
         (let [_       (check-append! project w (:kind entry) payload)
               payload (stamp-implementation-claims w (:kind entry) payload)]
           (commit-entry! project ws-id w (index-row entry payload ext) payload how)))))))

(defn- record-status!
  "Append the status entry `entry-of` makes of the record, or nothing when it answers nil because
   there is nothing to record. Under the append lock, so the decision and its entry are one step:
   two closes, or a close and a reopen, cannot both decide from the same reading. Given `after`, a
   function of the record as it then stands, it runs under the same lock once the entry is written
   (or found unneeded) — so what it does, a core command, say, follows from the record no other
   append has moved since. `after` must not append: the lock is not reentrant."
  ([project ws-id entry-of] (record-status! project ws-id entry-of nil))
  ([project ws-id entry-of after]
   (locked project ws-id
     (fn []
       (let [w  (or (read-ws project ws-id)
                    (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
             w' (if-let [r (entry-of w)]
                  (do (append-locked! project ws-id w {:kind (:format r)} (pr-str r))
                      (read-ws project ws-id))
                  w)]
         (when after (binding [entry/*deciding* false] (after w')))
         w')))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map :string] :int]}
  append-entry!
  "Append an immutable entry to the workstream's ledger in the core, after the checks every
   append runs. `entry` = {:kind <kw> :session <str>? :amended-by <run-id>? :person? <bool>?}, kept
   as the entry's index row; :amended-by is for a review loop's amender alone (`amended-seqs`), and
   :person?, which the row leaves out, says a person's act is what appends it. Returns the
   seq the core committed the entry at — the one answer to which entry this append wrote, since
   the ledger's newest entry, reread once the lock is released, may be another writer's.

   The core numbers the entry, one past the seq this append read, and refuses it when the
   ledger has moved since — so two authors can never both be given the same :seq, the identity
   every citation in the ledger is keyed on. The checks read the ledger and other workstreams,
   so the read and the checks run under the workstream's lock, which keeps nido's own writers
   from deciding against a ledger that another of them is about to move.

   A :design-cleared is refused here: it records a reading of the ledger at a
   position, so it is written only through `append-entry-at!`."
  [project ws-id entry content]
  (when (= :design-cleared (:kind entry))
    (throw (ex-info "A :design-cleared is written at a position — through append-entry-at!"
                    {:kind (:kind entry) :ws-id ws-id})))
  (refuse-unguarded-gate! (:kind entry))
  (locked project ws-id
    (fn []
      (append-locked! project ws-id
                      (or (read-ws project ws-id)
                          (throw (ex-info "Workstream not found"
                                          {:project project :ws-id ws-id})))
                      (dissoc entry :person?) content (select-keys entry [:person?])))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :string :map :string] [:or :int :map]]}
  append-entry-holding-claim!
  "Append as `append-entry!` does, only while the review run `run-id` holds the workstream's review
   claim: the core decides the claim and the write in one step (`:append-entry` with `:holding`),
   so no other review can take the claim between the check and the write. Returns the seq the
   core committed it at, or {:refused :claim-not-held :holder <the loop holding it, or nil>}
   having written nothing.

   The claim is the fence, not the run's own clock: a run paused past its lease, whose claim the
   core lapsed and another run took meanwhile, is refused here — so a newer review's entry can
   never be followed by an older one's."
  [project ws-id run-id entry content]
  (refuse-unguarded-gate! (:kind entry))
  (locked project ws-id
    (fn []
      (try
        (append-locked! project ws-id
                        (or (read-ws project ws-id)
                            (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
                        entry content {:holding run-id})
        (catch clojure.lang.ExceptionInfo e
          (let [refused (:refused (:outcome (ex-data e)))]
            (if (= :claim-not-held (:reason refused))
              {:refused :claim-not-held :holder (:loop (:holder refused))}
              (throw e))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int :map :string] [:or :int :map]]}
  append-entry-at!
  "Append only if `expected-seq` is still the ledger's latest entry. Returns the
   seq the core committed it at on success, or {:refused :stale :latest <seq>} without writing.

   The compare and the write are ONE operation because they share the append
   lock — which is the whole point, and the reason this is a ledger operation
   rather than something a caller assembles. A caller that reads the latest seq,
   compares it, and then calls `append-entry!` has a window between the two: two
   clicks answering the same question can both read the same latest, both find
   it current, and both append. Serialising the writes does not help, because
   what is being protected is not the file — it is the claim that this answer
   was given to THIS question.

   `expected-seq` is the position a human was looking at when they answered, so
   it is a fact about a past reading that nothing here can reconstruct; it has
   to be carried in. nil is refused rather than treated as `don't care`, so a
   caller that forgets to thread the position fails closed instead of appending
   a decision to whatever the ledger happens to hold now.

   `entry` may carry :person?, as `append-entry!`'s does."
  [project ws-id expected-seq entry content]
  (refuse-unguarded-gate! (:kind entry))
  (locked project ws-id
    (fn []
      (let [w      (or (read-ws project ws-id)
                       (throw (ex-info "Workstream not found"
                                       {:project project :ws-id ws-id})))
            latest (count (:entries w))]
        (if (or (nil? expected-seq) (not= expected-seq latest))
          {:refused :stale :latest latest}
          ;; Re-entering append-entry! would deadlock on the lock this holds, so
          ;; the checks are made inline before the same commit.
          (binding [entry/*deciding* false]
           (let [[ext payload] (report/entry-payload (:kind entry) content)
                _     (refuse-design-between-phases! w (:kind entry))
                _     (check-design-intent! w (:kind entry) payload)
                _     (check-standing-citations! w (:kind entry) payload)
                _     (check-qa-citations! project w (:kind entry) payload)
                _     (check-fork-citation! project w (:kind entry) payload)
                _     (check-merge-citation! project w (:kind entry) payload)
                _     (check-clearance-owed! w (:kind entry) payload)
                _     (check-intent-says-its-goal! w (:kind entry) payload)
                _     (check-goal-is-live! w (:kind entry) payload)
                _     (check-trail-attribution! w (:kind entry) payload)
                _     (check-trail-claims! w (:kind entry) payload)
                _     (check-one-root! w (:kind entry) payload)
                _     (check-seam-phase-ref! (:kind entry) payload)
                _     (check-implementation-approved! w (:kind entry) payload)
                _     (check-generation-citations! w (:kind entry) payload)
                _     (check-generation-ids! w (:kind entry) payload)
                _     (check-first-design-supersedes! w (:kind entry) payload)
                _     (check-clearance-earned! w (:kind entry) payload latest)
                payload (stamp-implementation-claims w (:kind entry) payload)
                row   (index-row (dissoc entry :person?) payload ext)]
            (commit-entry! project ws-id w row payload (select-keys entry [:person?])))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map :string :any] :map]}
  append-entry-once!
  "Append an entry of `entry`'s kind only when no entry of that kind is already the one `same?`
   identifies. Returns `{:appended seq}` for a new entry, or `{:existing seq}` when one already
   matches, so a retry never writes a second copy.

   `same?` is the caller's identity for the record: a predicate over an entry parsed through the
   read contract, so only a kind whose entries are EDN can ever match. Asked under the append
   lock. Throws, appending nothing, where the content of an entry of that kind could not be read
   (`nido.coordinator.record.entry/every-of`)."
  [project ws-id entry content same?]
  (refuse-unguarded-gate! (:kind entry))
  (locked project ws-id
    (fn []
      (let [w       (or (read-ws project ws-id)
                        (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
            kind    (:kind entry)
            indexed (first (filter same? (entry/every-of w kind)))]
        (if indexed
          {:existing (:seq indexed)}
          {:appended (append-locked! project ws-id w entry content)})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int :map :map] [:or :int :map]]}
  append-sent-back!
  "Append `sent-back` — a `:sent-back` payload — only if `expected-seq` is still the ledger's
   latest entry, and in the same core commit withdraw the operator asks `:asks` names, with
   `:reason`, and spend the :merge grant the core holds when it is the `:merge-occurrence` named.
   The kind's one writer, which the send-back verb alone calls: every generic append refuses it.

   `expected-seq` is the ledger the verb read the position at; the verb, not this, judged that
   position a landing one, so a ledger that moved since is refused rather than re-read. Returns the
   seq the core committed the entry at, {:refused :stale :latest <seq>} when the ledger moved, or
   the core's own refusal as {:refused <reason map>} — in which case nothing was written."
  [project ws-id expected-seq sent-back {:keys [asks reason merge-occurrence]}]
  (when-not (= :sent-back (:format sent-back))
    (throw (ex-info "append-sent-back! takes a :sent-back" {:ws-id ws-id})))
  (locked project ws-id
    (fn []
      (let [w      (or (read-ws project ws-id)
                       (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
            latest (count (:entries w))]
        (if (not= expected-seq latest)
          {:refused :stale :latest latest}
          (let [[ext payload] (report/entry-payload :sent-back (pr-str sent-back))
                _     (binding [entry/*deciding* false] (check-append! project w :sent-back payload))
                after (or (:seq (peek (vec (:entries w)))) 0)
                k     (client/ws-key project ws-id)
                ck    (command-key k :sent-back ws-id (str "send-back/" k "/" (random-uuid)))
                o     (client/command! k (:key ck)
                                       {:command          :send-back
                                        :after            after
                                        :row              (index-row {:kind :sent-back} payload ext)
                                        :content          payload
                                        :asks             (vec asks)
                                        :reason           reason
                                        :merge-occurrence merge-occurrence}
                                       {:input? true})]
                    (when (client/unavailable? o) (client/value! o :events))
            (cond
              (contains? o :events) (:seq (:row (first (:events o))))
              (:refused o)          {:refused (:refused o)}
              :else (throw (ex-info (str "The core did not take the send-back on " ws-id ": "
                                         (pr-str (:error o)))
                                    {:ws-id ws-id :outcome o})))))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] [:or :int :map]]}
  append-landing-refused!
  "Append `refused` — a :landing :refused payload, its :words the words the refusal was answered
   in — under the workstream's append lock. The core's :merge grant is left held: a refusal spends
   nothing, so the person's Land stands while nido clears the refusal and lands again. Answers
   the seq the core committed, or {:refused <why>} having written nothing — a payload that is no
   :landing :refused, a workstream that is not there, or an append the checks or the core refused."
  [project ws-id refused]
  (if-not (and (= :landing (:format refused)) (= :refused (:step refused)))
    {:refused :not-a-refusal}
    (try
      (locked project ws-id
        (fn []
          (if-let [w (read-ws project ws-id)]
            (append-locked! project ws-id w {:kind :landing} (pr-str refused))
            {:refused :no-such-workstream})))
      (catch clojure.lang.ExceptionInfo e
        {:refused (ex-message e)}))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map] :Workstream]}
  open-phase!
  "Append `gate` — a `:phase-gate` payload — which reopens the workstream (`closure` stops at a
   gate), the next phase's implementation owed. The kind's one writer.

   Under the append lock, and every precondition read there, because each is a
   fact about the ledger an append could change: the workstream is closed
   :between-phases, `gate`'s `:evidence` is not blank, it cites the design that
   close names, and `record.phase/progress` over that design and these rows
   names `:opens` — and `:phase`, where the gate carries one — as the next phase.
   Whether the landing's :merged was written is
   not asked: the close is the landing's record for the gate, and each landing
   path attempts its :merged before it closes, so none can follow the gate.

   Throws ex-info naming the precondition that failed; writes nothing then.
   Returns the record."
  [project ws-id gate]
  (locked project ws-id
    (fn []
      (let [w      (or (read-ws project ws-id)
                       (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
            closed (closure w)
            n      (get-in closed [:design :seq])
            design (when n (read-entry-at w n))
            p      (when (= :design (:format design)) (phase/progress design (:entries w)))
            refuse (fn [why data]
                     (throw (ex-info (str "Cannot open a phase on " ws-id ": " why)
                                     (merge {:ws-id ws-id} data))))]
        (cond
          (not= :between-phases (:outcome closed))
          (refuse "it is not settled between phases" {:closed closed})

          (str/blank? (:evidence gate))
          (refuse "the gate carries no evidence" {})

          (nil? p)
          (refuse (str "its close names no phased design on this ledger"
                       (when n (str " (entry " n ")")))
                  {:design n})

          (not= n (get-in gate [:design :seq]))
          (refuse (str "the gate cites entry " (get-in gate [:design :seq])
                       ", and the plan waiting on it is the design at entry " n)
                  {:design n :cites (get-in gate [:design :seq])})

          (not= (:opens gate) (:claim (:next p)))
          (refuse (str "it opens \"" (:opens gate) "\", and the next phase of the plan is "
                       (if-let [c (:claim (:next p))] (str "\"" c "\"") "none"))
                  {:opens (:opens gate) :next (:claim (:next p))})

          (and (:phase gate) (not= (:phase gate) (inc (:current p))))
          (refuse (str "it opens phase " (:phase gate) ", and the next phase of the plan is "
                       (inc (:current p)))
                  {:phase (:phase gate) :next (inc (:current p))}))
        (append-locked! project ws-id w {:kind :phase-gate} (pr-str gate))
        (read-ws project ws-id)))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:or :map [:=> [:cat :Workstream] :map]]] :int]}
  append-stamped!
  "Append a `:tension`, `:accord`, `:withdrawal`, `:recut` or `:conduct-decision` whose `:by` the caller stamped from
   where it runs. The ledger cannot tell where that was; the one caller is the verb that can, and
   the generic appends refuse these kinds so nothing else takes a writer on its word — `appending!`
   alone takes them on the same terms. Every other check an append makes holds. `payload` is the entry, or a function of the workstream read under
   the append lock answering it — so a writer stamped from that read is stamped against the same
   ledger the entry joins, which nothing can be appended between. Returns the seq the core
   committed it at."
  [project ws-id payload]
  (locked project ws-id
    (fn []
      (let [w       (or (read-ws project ws-id)
                        (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
            payload (if (map? payload) payload (payload w))
            kind    (:format payload)]
        (when-not (contains? stamped-kinds kind)
          (throw (ex-info (str "append-stamped! takes " (str/join ", " (sort stamped-kinds))
                               ", not " kind)
                          {:kind kind})))
        (append-locked! project ws-id w {:kind kind} (pr-str payload))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:=> [:cat :map] :any]] :any]}
  appending!
  "Answer `f` of `{:w :check! :append!}` under the workstream's append lock — `w` the workstream
   read under it; `(check! entry content)` throwing exactly what appending it now would throw and
   writing nothing; `(append! entry content)` appending it against the ledger as the last append
   left it, as `append-entry!` does — or, for a stamped kind, as `append-stamped!` does, its writer
   stamped by the caller — answering the absolute path. So the caller checks every entry it means
   to write before it writes any, writes several, and acts on each once it is taken, as one step
   that no other append and no design approval falls between. Neither takes the lock
   again: `f` must append through `append!` alone. An entry `f` reads whose content could not be
   read is refused, not read as absent (`entry/*deciding*`)."
  [project ws-id f]
  (locked project ws-id
    (fn []
      (let [read   #(or (read-ws project ws-id)
                        (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
            guard! (fn [{:keys [kind]}]
                     (when (= :design-cleared kind)
                       (throw (ex-info "A :design-cleared is written at a position — through append-entry-at!"
                                       {:kind kind :ws-id ws-id})))
                     (when-not (contains? stamped-kinds kind) (refuse-unguarded-gate! kind)))]
        (f {:w       (read)
            :check!  (fn [entry content]
                       (guard! entry)
                       (let [[_ payload] (report/entry-payload (:kind entry) content)]
                         (binding [entry/*deciding* false] (check-append! project (read) (:kind entry) payload))
                         nil))
            :append! (fn [entry content]
                       (guard! entry)
                       (append-locked! project ws-id (read) entry content))})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:=> [:cat :map] :any]] :any]}
  appending-drain!
  "Answer `f` of `{:w :append!}` under the workstream's append lock, as `appending!` does, for a
   drain's records: `(append! payload)` appends one entry whose kind is a drain's, against the
   ledger as the last append left it, every check an append makes holding, and answers its seq.
   The one way a drain kind is written — called by `nido.coordinator.record.drain` alone, which
   checks what its kinds cite before it appends, under this same lock. It also takes a :blocker,
   the question a drain's escalated misfit raises, so the two are appended under one lock."
  [project ws-id f]
  (locked project ws-id
    (fn []
      (let [read #(or (read-ws project ws-id)
                      (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))]
        (f {:w       (read)
            :append! (fn [payload]
                       (let [kind (:format payload)]
                         (when-not (or (contains? report/drain-kinds kind) (= :blocker kind))
                           (throw (ex-info (str "appending-drain! takes a drain's kinds and a :blocker, not " kind)
                                           {:kind kind})))
                         (append-locked! project ws-id (read) {:kind kind} (pr-str payload))))})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:=> [:cat :map] :any]] :any]}
  appending-establish!
  "Answer `f` of `{:w :append!}` under the workstream's append lock, as `appending-drain!` does, for
   an Establish workstream's records: `(append! payload)` appends one entry whose kind is an
   Establish one, against the ledger as the last append left it, and answers its seq. The one way an
   Establish kind is written — called by `nido.coordinator.record.establish` alone, which checks what
   its kinds cite before it appends, under this same lock."
  [project ws-id f]
  (locked project ws-id
    (fn []
      (let [read #(or (read-ws project ws-id)
                      (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))]
        (f {:w       (read)
            :append! (fn [payload]
                       (let [kind (:format payload)]
                         (when-not (contains? report/establish-kinds kind)
                           (throw (ex-info (str "appending-establish! takes an Establish workstream's kinds, not " kind)
                                           {:kind kind})))
                         (append-locked! project ws-id (read) {:kind kind} (pr-str payload))))})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id [:=> [:cat :Workstream] :any]] :any]}
  holding-ledger
  "Answer `f` of the workstream read under its append lock — the lock every append holds —
   so what `f` decides from that read stays true until it returns. An entry `f` reads whose content
   could not be read is refused (`locked`). `f` must not append: the lock is not reentrant."
  [project ws-id f]
  (locked project ws-id
    (fn []
      (f (or (read-ws project ws-id)
             (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] [:maybe :LedgerEntry]]}
  latest-entry
  "The most recent typed entry of `kind` on this workstream — parsed, validated,
   and stamped with its :seq and :at — or nil. Degrades to nil on a missing,
   unreadable, or schema-failing payload: a reader asking for the design record
   must be able to find none without the caller crashing.

   Validates through report/parse-event, NOT validate-event: an entry is immutable,
   so the question is whether it was valid when written, not whether it would be
   accepted today. Because the failure here is swallowed, getting that backwards
   does not raise — it just makes old records stop existing."
  [project ws-id kind]
  (when-let [w (read-ws project ws-id)]
    (when-let [e (->> (:entries w)
                      (filter #(= kind (:kind %)))
                      (sort-by :seq)
                      last)]
      (read-entry-at w (:seq e)))))

(defn ^{:malli/schema [:=> [:cat :LedgerEntry] :map]}
  unstamp
  "Strip what `latest-entry` and `entry-at-seq` ADD on the way out.

   :seq and :at are the reader's, not the author's — an entry does not carry
   them on disk, and the write schemas are closed, so a record that has been read
   cannot be written back without this. That matters the moment anything amends a
   record it was shown: a faithful amender returns every field it was given, and
   the ledger refuses the result.

   Removing them is not discarding an author's work. Nothing may author them, so
   there is nothing here to lose."
  [entry]
  (dissoc entry :seq :at))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] [:sequential :LedgerEntry]]}
  entries-of
  "Every typed entry of `kind` on this workstream, oldest first, each parsed
   through the READ contract and stamped with :seq/:at. Entries that no longer
   parse, or hold no content, are dropped, on the same degrade-to-nil contract
   latest-entry has — so a reader counting them against the index sees each as missing.

   `latest-entry` answers `the current one`, which is what almost every reader
   wants. This answers `was one ever written about THIS record` — the question a
   precondition asks, where the newest entry of a kind need not be the one about
   the record in hand. A workstream can hold several baselines and several reviews
   of them, and the review that matters is the one naming the baseline you are
   standing on."
  [project ws-id kind]
  (if-let [w (read-ws project ws-id)]
    (entry/parsed-of w kind)
    []))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :keyword] [:sequential :LedgerEntry]]}
  every-entry-of
  "`entries-of` for a writer that appends only what is not there yet: throws where the content of an
   entry of `kind` could not be read (`nido.coordinator.record.entry/every-of`)."
  [project ws-id kind]
  (if-let [w (read-ws project ws-id)]
    (entry/every-of w kind)
    []))

(defn ^{:malli/schema [:=> [:cat :string :any [:sequential :string]] [:sequential :any]]}
  try-each!
  "`(f id)` for each of `ids` — workstreams, or what a workstream is brought to be for — in order,
   every one tried whatever another throws: what each answered. Where any threw it throws once all
   were tried, saying `what`, the ids not done and what each one threw, those failures suppressed
   into it — so one stops none beside it, and what they were done for is not taken for done."
  [what f ids]
  (let [tried  (mapv (fn [id] (try [id (f id) nil] (catch Throwable t [id nil t]))) ids)
        failed (filterv peek tried)]
    (when (seq failed)
      (let [e (ex-info (str what " on " (pr-str (mapv first failed)) ": "
                            (str/join "; " (map (fn [[_ _ t]] (or (ex-message t) (str (class t)))) failed)))
                       {:ids (mapv first failed)})]
        (doseq [[_ _ t] failed] (.addSuppressed e t))
        (throw e)))
    (mapv second tried)))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:sequential [:map [:kind :keyword] [:seq :int]]]]}
  unspent-grants
  "The grants a person gave the sessions of workstream `ws-id` that are still unspent, oldest
   first, each as its act (:kind) and the :seq of the entry that gave it
   (`standing-reading/unspent-grants`)."
  [project ws-id]
  (standing-reading/unspent-grants (ledger-of (read-ws project ws-id))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :int] [:maybe :LedgerEntry]]}
  entry-at-seq
  "The typed entry at `seq-n` on this workstream, parsed through the READ contract
   and stamped with :seq/:at — or nil. Same degrade-to-nil contract as
   latest-entry: a reader following a citation must be able to find nothing
   without the caller crashing.

   Exists because a design record cites its baseline by :seq, and 'the latest
   baseline' is not the same thing — a workstream may baseline twice, and the
   design was judged against one of them specifically."
  [project ws-id seq-n]
  (when-let [w (read-ws project ws-id)]
    (read-entry-at w seq-n)))

(defn ^{:malli/schema [:=> [:cat :Workstream] [:maybe :string]]}
  newest-goal
  "The :goal of the newest :intent entry on the record `w`, or nil when it states
   none or that entry cannot be parsed."
  [w]
  (some->> (:entries w) (filter #(= :intent (:kind %))) last :seq
           (read-entry-at w) :goal not-empty))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:set :int]]}
  amended-seqs
  "The :seqs of the entries a review loop's amender wrote, read off the index rows `append-entry!`
   stamped `:amended-by <run-id>`. Empty for an absent workstream.

   On the INDEX, never the payload: an amender is handed a record and returns one, so a stamp in
   the payload is one it could copy forward or drop, and a person copying a record forward would
   inherit it. Nobody authors an index row. An entry written before the stamp existed is not in
   this set whoever wrote it."
  [project ws-id]
  (into #{} (keep #(when (:amended-by %) (:seq %))) (:entries (read-ws project ws-id))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :workstream/id]]}
  list-ids
  "The ids of every workstream of `project` the core holds, in id order; [] if none. Read in one
   request through this process's copy of the core; a sweep that reads each of them after runs in
   `over-project`, so it asks nothing more."
  [project]
  (let [prefix (client/ws-key project "")]
    (->> (:states (replica/project project []))
         (keep (fn [[k st]] (when (record-of k st) (subs k (count prefix)))))
         sort
         vec)))

(defn- read-project
  "Every workstream of `project` the core holds, through this process's copy of the core
   (`replica/project`) with the content of each one's newest closure entry: [[ws-id state] …] in id
   order, the discarded left out unless `opts` says `:discarded? true`. Each closure entry is primed
   (`entry/prime!`), so `closure` asks the core nothing more for it. `opts` may ask for the open
   ones only (`:open? true`, closed and discarded as the core's summary says)."
  [project opts]
  (let [{:keys [states contents]} (replica/project project closure-kinds)
        sts     (cond->> states
                  (:open? opts) (into {} (remove (fn [[_ st]] (or (:closed? st) (:discarded? st))))))
        prefix  (client/ws-key project "")
        pairs   (into [] (keep (fn [[k st]] (when (record-of k st (:discarded? opts)) [(subs k (count prefix)) st])))
                      (sort-by key sts))]
    (doseq [[k c] contents
            :when (contains? sts k)
            :let [id (subs k (count prefix))]]
      (entry/prime! {:project project :id id} c))
    pairs))

(defn ^{:malli/schema [:=> [:cat :project/id [:? :map]] [:vector :Workstream]]}
  project-records
  "Every workstream record of `project` the core holds — what `read-ws` answers for each — in id
   order, read in one request. `{:open? true}` keeps those the core's summary says are neither
   closed nor discarded; `{:discarded? true}` adds the discarded ones, which `read-ws` answers nil
   for, for a reader of what was recorded in the past. Every `closure` read is fetched with it; a
   pass that reads each record again runs in `over-project`."
  ([project] (project-records project {}))
  ([project opts]
   (mapv (fn [[id st]] (record-of id st (:discarded? opts))) (read-project project opts))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:map-of [:tuple :workstream/id :string] :int]]}
  landings-paid
  "When an upgrade paid for the landing each workstream of `project` queued last, discarded ones
   included: {[ws-id commit] ms}. One no upgrade has paid for is in none, nor is a landing by hand or
   one its workstream landed again after, whose time the core's state keeps no longer."
  [project]
  (into {} (keep (fn [[id {:keys [joined-push joined-paid-at]}]]
                   (when (and joined-push joined-paid-at) [[id joined-push] joined-paid-at])))
        (read-project project {:discarded? true})))

(defn- core-rebase?
  "Whether Job `t` is the core's own rebase of a unit, which its JobType says, and no turn."
  [t]
  (= :core-rebase (get-in t [:spec :job-type])))

(defn- turns-of
  "The turns committed core `state` holds — the core's own rebases are none — in id order: each its id, its unit (nil for the
   conductor's) and its status — :running, :asked, or the outcome it ended with."
  [state]
  (->> (remove core-rebase? (vals (:jobs state)))
       (sort-by :id)
       (mapv (fn [{:keys [id unit status]}] {:id id :unit unit :status status}))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector [:map [:record :Workstream]
                                                         [:sessions [:vector :UnitSession]]
                                                         [:turns [:vector :map]]]]]}
  project-work
  "Every workstream of `project` the core holds, in id order, read in one request as
   `project-records` reads them: each its record, its units' sessions (`sessions`) and its turns
   — each turn's id, unit (nil for the conductor's) and status, as the core holds it."
  [project]
  (into [] (keep (fn [[id st]]
                   (when-let [r (record-of id st)]
                     {:record r :sessions (answers/unit-sessions st) :turns (turns-of st)})))
        (read-project project {})))

(defn ^{:malli/schema [:=> [:cat :project/id fn?] :any]}
  over-project
  "Call `(f records)` with every workstream record of `project` (`project-records`), inside a view
   of this process's copy of the core (`replica/within`): every `read-ws` of one of them in `f`'s
   extent — however deep, and on any thread conveying the binding — answers from that one read,
   outside the append lock, which asks the core as ever; what this process writes meanwhile is read
   back. Nested, the enclosing view goes on."
  [project f]
  (replica/within #(f (project-records project))))

(defn- lists-pr?
  "Whether implementation record `e` lists the PR of ref `id`/`url` among its :artifacts."
  [e {:keys [id url]}]
  (boolean (some #(and (= :pr (:kind %))
                       (or (and id (= (str/lower-case id) (some-> (:ref %) str/lower-case)))
                           (and url (= url (:url %)))))
                 (:artifacts e))))

(defn- published-design
  "The design the work a PR publishes was done under, as {:design seq}: what the
   publisher names, else what the newest implementation record listing this PR
   among its :artifacts names. nil when neither does.

   {:unread why} when the records leave it unknown: one whose content could not
   be read may be the newest listing the PR, and no readable one settles the
   design in its place. An unread record older than the one that answers, or
   made under the same design as it, leaves nothing unknown.

   NEVER the newest design. A PR publishes work already done, and a design
   appended while it was being done is one the work was never made under — citing
   the newest would record D1's work as published under D2, and the merge poller
   copies this citation onto the landing."
  [w ref design]
  (if design
    {:design design}
    (loop [rows   (reverse (filter #(and (:under %) (= :implementation-completed (:kind %))) (:entries w)))
           unread []]
      (if-let [{:keys [under] :as row} (first rows)]
        (let [[e why] (try [(deciding #(read-entry-at w (:seq row))) nil]
                           (catch clojure.lang.ExceptionInfo x
                             (when-not (= :entry-unread (:reason (ex-data x))) (throw x))
                             [nil (ex-message x)]))]
          (cond
            why                (recur (rest rows) (conj unread {:under under :why why}))
            (lists-pr? e ref)  (if-let [other (first (remove #(= under (:under %)) unread))]
                                 {:unread (:why other)}
                                 {:design under})
            :else              (recur (rest rows) unread)))
        (when-let [u (first unread)] {:unread (:why u)})))))

(defn- marked-under?
  "Whether a :pr-opened written since the newest :merged already cites design `d`
   (nil — no design — matching only a mark that cites none). Off the index's
   `:under`, so it parses nothing. A legacy mark written before the citation was
   mirrored carries no `:under`, and so reads as citing no design."
  [w d]
  (let [es      (:entries w)
        landed  (or (some->> es (filter #(= :merged (:kind %))) seq (map :seq) (reduce max)) 0)]
    (boolean (some #(and (= :pr-opened (:kind %)) (> (:seq %) landed) (= d (:under %))) es))))

(defn- record-pr-opened!
  "Append the :pr-opened event for a freshly-stamped :github ref, unless the
   shipment of the design it publishes is already OUTSTANDING — a :pr-opened
   citing that same design with no :merged after it. Stacks stamp one ref per
   layer and ship once per design, so the FIRST layer's ref is that shipment's
   mark on the timeline and the rest are silent — the per-layer detail already
   lives in the refs themselves and in :implementation-completed's :artifacts.

   Per DESIGN, because that is the unit the trail reads: `reentry/trail-standing`
   counts only marks citing the current design. A workstream that redesigns and
   rebuilds while an earlier design's PR is still open is on a new shipment, and
   suppressing its mark would leave it owing publication for ever.

   Outstanding rather than \"carries one at all\", because `reopen!` keeps the
   entries: a workstream that landed and came back is on its NEXT shipment, and
   suppressing that one discards the citation the publisher handed us. Nothing
   else holds it — `github-merge/merge-design` reads the shipment's :pr-opened
   when no record of the new PR names a design yet — so the later landing would
   be skipped for naming none, after the workstream had already closed on it.

   The one-per-design guarantee is over add-ref! calls made one after another:
   a :pr-opened appended by hand, or two publishers stamping at once, can repeat
   a design's mark, which repeats a fact and breaks nothing the trail reads.

   Skipped (loudly) without a :url and :title, which PrOpened requires, and on a
   ledger holding a design when nothing names the one the work was done under —
   the append would refuse it, and a guessed citation is the thing it refuses.
   Nothing names one, too, where the record that may do so could not be read and
   no other settles it (`published-design`); the warning then names that entry.
   The ref is already written by then: correlation is what the merge poller
   needs, and it must never be lost to a malformed event."
  [project w {:keys [url title] :as ref} {:keys [summary design]}]
  (let [{d :design unread :unread} (published-design w ref design)
        skip (cond
               (or (str/blank? url) (str/blank? title))
               "carries no :url/:title"
               (and (nil? d) (holds-design? w))
               (if unread
                 (str "names no :design, and which one it was made under is not known: " unread)
                 "names no :design, and no implementation record listing it does"))]
    (cond
      skip
      (binding [*err* *err*]
        (.println ^java.io.PrintWriter *err*
                  (str "WARN: github ref on " (:id w) " " skip
                       "; skipping the :pr-opened ledger event")))

      (marked-under? w d) nil

      :else
      (append-entry! project (:id w) {:kind :pr-opened}
                     (pr-str (cond-> {:format :pr-opened :url url :title title}
                               (not (str/blank? summary)) (assoc :summary summary)
                               d (assoc :design {:seq d})))))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id :map [:? [:maybe :map]]] :Workstream]}
  add-ref!
  "Append an external ref, deduped on (adapter, id). Returns updated record.

   A :github ref carries a second obligation: it is the PR, so stamping it also
   files the :pr-opened event (see record-pr-opened!). The two used to be separate
   steps in the prepare-draft-pr skill, and they diverged exactly as you would
   expect — the ref is load-bearing (the merge poller correlates on it) so it
   always landed, while the ledger event, being merely informative, was dropped on
   more than half the PRs. One fact, one call, nothing left to remember. `opts`
   may carry the two parts of the event nido cannot synthesize: a :summary, and
   the :design seq the published work was done under."
  ([project ws-id ref] (add-ref! project ws-id ref nil))
  ([project ws-id ref opts]
   (let [w (or (read-ws project ws-id)
               (throw (ex-info "Workstream not found" {:project project :ws-id ws-id})))
         dup? (some #(and (= (:adapter %) (:adapter ref)) (= (:id %) (:id ref)))
                    (:external-refs w))]
     (if dup?
       w
       (let [w' (revise! project ws-id {:external-refs (conj (vec (:external-refs w)) ref)} "add a ref")]
         (when (= :github (:adapter ref))
           (record-pr-opened! project w' ref opts))
         w')))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] :any]}
  delete!
  "Discard a workstream — an orphan minted by a failed spawn — so no reader finds it again, and
   then remove its directory and everything in it (its sessions and Runs). Idempotent — no-op if
   absent. The core keeps what was recorded of it. An open unit or a turn still running on it
   stops the discard — a merged or retracted unit does not: the core refuses, the refusal is
   thrown, and nothing is removed."
  [project ws-id]
  (when (read-ws project ws-id)
    (create-command! project ws-id (str "discard/" (client/ws-key project ws-id))
                     {:command :discard-workstream}))
  (let [d (cstate/workstream-dir project ws-id)]
    (when (fs/exists? d) (fs/delete-tree d))))

(defn ^{:malli/schema [:=> [:cat :project/id :keyword :string] [:maybe :Workstream]]}
  find-by-ref
  "Scan a project's workstreams for one carrying an external ref matching
   (adapter, external-id). Returns the workstream record or nil."
  [project adapter external-id]
  (->> (project-records project)
       (some (fn [w]
               (when (some #(and (= adapter (:adapter %)) (= external-id (:id %)))
                           (:external-refs w))
                 w)))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:maybe :Workstream]]}
  find-by-ref-id
  "The workstream carrying any external-ref whose :id = `external-id` (adapter-
   agnostic — Notion BR-#### or Slack id), or nil. Used to route a ref-keyed
   ledger append/read to its workstream. O(workstreams)."
  [project external-id]
  (->> (project-records project)
       (some (fn [w] (when (some #(= external-id (:id %)) (:external-refs w)) w)))))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :map]]}
  own-pr
  "The :github ref of workstream `w` naming pull request `pr`, or nil: what nido knows as the
   workstream's own PR. `pr` is `owner/repo#n`, compared without regard to case as GitHub compares
   slugs, or a bare `n`, which names a PR only when exactly one of the refs has that number — a
   number two repositories share names neither."
  [w pr]
  (let [refs (filter #(= :github (:adapter %)) (:external-refs w))
        pr   (str/trim (str pr))]
    (if (re-matches #"\d+" pr)
      (let [hits (filter #(= pr (second (re-find #"#(\d+)$" (str (:id %))))) refs)]
        (when (= 1 (count hits)) (first hits)))
      (some #(when (= (str/lower-case pr) (str/lower-case (str (:id %)))) %) refs))))

(defn- find-committed-by-ref-id
  "`find-by-ref-id`, asked of the core whatever this process's copy of it says: a copy that follows
   the feed, or a view of it, may not hold yet what another process has just committed."
  [project external-id]
  (let [prefix (client/ws-key project "")]
    (->> (client/value! (client/project-states project {}) :states)
         (sort-by key)
         (some (fn [[k st]]
                 (when-let [w (record-of (subs k (count prefix)) st)]
                   (when (some #(= external-id (:id %)) (:external-refs w)) w)))))))

(defn- mint-lock-path
  "The lock one project's mints by ref queue on, beside its workstreams: whichever workstream a
   mint would make has no directory, and so no lock, of its own yet."
  [project]
  (str (cstate/workstreams-dir project) ".mint.lock"))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:? :map]] :Workstream]}
  find-or-mint-by-ref!
  "The workstream carrying `external-id` as a ref, minting a minimal one when none does — the
   spine every ticket-keyed write shares, so intake-triage and pickup-drive land on one
   workstream. It is minted with `ref` — an external ref whose :id is `external-id` — or, given
   none, with the id alone, its adapter inferred: a `slack-` id is a Slack message, anything else
   a Notion ticket.

   The look that finds none and the mint are one step under the project's mint lock, and that
   look asks the core, so of two callers racing on one id, in this process or two, one mints and
   the other answers what it minted."
  ([project external-id]
   (find-or-mint-by-ref! project external-id
                         {:adapter (if (str/starts-with? external-id "slack-") :slack-message :notion)
                          :id      external-id}))
  ([project external-id ref]
   (or (find-by-ref-id project external-id)
       (io/with-file-lock (mint-lock-path project)
         (fn []
           (or (find-committed-by-ref-id project external-id)
               (create! project {:external-refs [ref] :activated? true})))))))

(defn ^{:malli/schema [:=> [:cat :project/id :string :map :string] [:maybe :int]]}
  append-to-ref!
  "Append a ledger entry to the workstream carrying `external-id`, found or minted by
   `find-or-mint-by-ref!`. Returns the seq the core committed it at."
  [project external-id entry content]
  (append-entry! project (:id (find-or-mint-by-ref! project external-id)) entry content))

;; ── QA screenshots: a walk's evidence, kept outside the ledger by digest ─────────────────────

(defn- qa-screenshot-root
  "Where a QA walk's screenshots are kept, by digest: the nido home's `qa/screenshots/`, outside
   the ledger, so a walk names its evidence and stays the size of its words. Named here alone —
   every keeper and reader of a screenshot goes through `keep-screenshot!` and `screenshot`."
  []
  (str (core/nido-home) "/qa/screenshots"))

(defn ^{:malli/schema [:=> [:cat [:map [:mime :string] [:digest :string] [:data :string]]]
                       [:or :string [:map [:refused :keyword] [:digest :any]]]]}
  keep-screenshot!
  "Keep a QA screenshot — {:mime :digest :data}, `:data` its bytes in base64 — and answer the
   digest a :qa-walk result names it by, or core-images' refusal when its bytes do not hash to
   `:digest`. Keeping one twice keeps it once."
  [shot]
  (images/put! (qa-screenshot-root) shot))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  screenshot
  "The QA screenshot kept by `digest`, as {:mime :data :digest} with `:data` in base64, or nil
   when none is kept by it."
  [digest]
  (when (string? digest) (images/fetch (qa-screenshot-root) digest)))

;; ── binding the workstreams opened before bindings ───────────────────────────

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :workstream/id]]}
  unbound
  "The workstreams of `project` the core holds and has bound to no recipe, closed ones included,
   in id order."
  [project]
  (let [prefix (client/ws-key project "")]
    (into [] (keep (fn [[k st]] (when (and (str/starts-with? k prefix) (record-of k st) (not (:binding st)))
                                  (subs k (count prefix)))))
          (sort-by key (:states (replica/project project []))))))

(defn ^{:malli/schema [:=> [:cat :project/id] [:map [:bound :int] [:refused :int]]]}
  backfill-bindings!
  "Bind every workstream of `project` the core has bound to no recipe (`unbound`) — closed ones
   too, so one reopened is never unbound — to the recipe the registry declares now, each recorded
   as a backfill (`:bind-recipe`). One the core already bound keeps its binding; running it again
   binds nothing. Answers how many it bound and how many the core refused."
  [project]
  (let [b (registry-binding project)]
    (reduce (fn [acc ws-id]
              (let [k (client/ws-key project ws-id)
                    o (client/command! k (str "bind-recipe/" k) {:command :bind-recipe :binding b})]
                (when (client/unavailable? o) (client/value! o :events))
                (if (contains? o :events) (update acc :bound inc) (update acc :refused inc))))
            {:bound 0 :refused 0}
            (unbound project))))
