(ns tasks.nido-session
  "Bb task entry points for the bundled session lifecycle. Every command
   requires `:project <name>` (the project registered via `nido:project:add`)
   and takes a single positional <session-name> (= git branch = worktree leaf).
   Kwargs and the positional may appear in any order.

   Surface:
     up       create worktree (if missing) + bring the session's container and its
              project's services up — idempotent
     down     stop the session's container, leave worktree + state on disk
     reset    stop, release the session's copies of its project's services, up
     destroy  remove the container, release its copies, remove the worktree
     shell    where a shell in the session's container is (the host's `nido shell`)
     status   per-session state
     list     project-wide overview
     revive   bring back the sessions a host boot took down, and reopen their conversations
     containers  the clutch's containers and their state, asked of the core

   Examples:
     bb nido:session:up      :project brian feat-auth
     bb nido:session:up      :project brian feat-auth :base develop
     bb nido:session:up      :project brian fix-bug   :branch existing-branch
     bb nido:session:up      :project brian feat-auth :yes true   # skip the budget question
     bb nido:session:down    :project brian feat-auth
     bb nido:session:shell   :project brian feat-auth
     bb nido:session:reset   :project brian feat-auth
     bb nido:session:destroy :project brian feat-auth :delete-branch? true
     bb nido:session:status  :project brian feat-auth
     bb nido:session:list    :project brian"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn]
   [clojure.string :as str]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.record.session-events :as session-events]
   [nido.coordinator.work :as work]
   [nido.core.client :as client]
   [nido.platform.enclosure.container :as container]
   [nido.platform.core :as core]
   [nido.platform.clutch :as clutch]
   [nido.metrology.store :as store]
   [nido.platform.launch :as launch]
   [nido.platform.process :as process]
   [nido.platform.project :as project]
   [nido.platform.task-args :as task-args]
   [nido.session.casualties :as casualties]
   [nido.session.engine :as engine]
   [nido.session.fleet :as fleet]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.revive :as revive]
   [nido.session.container :as csession]
   [nido.session.state :as state]))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  exit!
  "Redefable wrapper around System/exit, so tests can capture the exit code without killing the
   test JVM — the exit-test convention tasks.nido-ticket and tasks.nido-transcribe follow."
  [code]
  (System/exit code))

(defn- require-project [opts]
  (or (some-> (:project opts) name)
      (throw (ex-info "Missing :project <name>"
                      {:hint "Pass :project <project-name> — the name used in `bb nido:project:add`."}))))

(defn- require-session-name [positionals]
  (case (count positionals)
    0 (throw (ex-info "Missing session name (positional)"
                      {:hint "Usage: bb nido:session:<cmd> :project <project> <session>"}))
    1 (str (first positionals))
    (throw (ex-info "Too many positional args; expected one session name"
                    {:positionals positionals}))))

(defn- require-no-positional [positionals]
  (when (seq positionals)
    (throw (ex-info "Unexpected positional args; this command takes only kwargs"
                    {:positionals positionals}))))


;; ── fleet budget pre-flight ─────────────────────────────────────────────────
;;
;; A session costs ~1.5 GB at its floor and 3–4 GB in use, and nothing in nido
;; ever gave that number back to the person deciding to start another one. The
;; fleet that prompted this reached 18 live sessions and took the machine out
;; of memory. This is the one moment the cost is actionable — before the boot,
;; not after — so the whole feature is a question asked here and nowhere else.
;;
;; Deliberately only on this path. `lifecycle/up!` is also reached by the TUI,
;; by `enter :auto-up`, and by the coordinator spawning a Run; those are
;; resumes and headless work, and a prompt in front of the daemon would hang
;; the merge lane. The check is further gated on an interactive terminal, so a
;; scripted `bb nido:session:up` behaves exactly as it always did.

(defn- pct [part whole]
  (if (and part whole (pos? whole)) (str " (" (Math/round (* 100.0 (/ part whole))) "%)") ""))

(defn- idle-str [{:keys [idle-ms]}]
  (if (nil? idle-ms)
    "no agent yet"
    (let [h (quot idle-ms 3600000)]
      (if (>= h 48) (str "idle " (quot h 24) "d") (str "idle " h "h")))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  budget-report
  "The lines shown before a session boots. Pure — takes the facts, returns
   strings — so the wording is testable without a fleet or a terminal."
  [rows {:keys [sessions fleet in-use machine typical] :as totals} project session]
  (let [cands (fleet/candidates rows)]
    (concat
     [(str "Fleet budget: " sessions " live session" (when (not= 1 sessions) "s")
           " holding " (process/human-bytes fleet)
           " · machine " (process/human-bytes in-use) " / " (process/human-bytes machine)
           (pct in-use machine))
      (str "  " project "/" session " would be session #" (inc sessions)
           (when typical (str ", ~" (process/human-bytes typical) " more"))
           " → " (process/human-bytes (+ (or in-use 0) (or typical 0)))
           (pct (+ (or in-use 0) (or typical 0)) machine))]
     (when (seq cands)
       ;; Aligned on the longest name: the list is read to compare sizes, and
       ;; ragged columns make two-decimal gigabytes hard to compare at a glance.
       (let [names (mapv #(str (:project %) "/" (:session %)) cands)
             w     (apply max (map count names))]
         (cons "  Nothing is driving these — down one to make room:"
               (map (fn [c nm]
                      (format (str "    %-" w "s  %8s  %s")
                              nm (process/human-bytes (:bytes c)) (idle-str c)))
                    cands names))))
     (cond
       ;; A reading that failed yields no candidate either, and is not said to be a busy fleet.
       (not (fleet/signals-ok? rows))
       [(str "  Which " (when (seq cands) "other ") "sessions are idle could not be told: not every reading of"
             " their agents' conversations and their memory answered.")]
       ;; Saying this out loud matters: the instinct is that some session must be
       ;; idle, and usually none is. Concurrency is the constraint, not neglect.
       (and (empty? cands) (seq rows))
       ["  No idle sessions — every one of them has been touched within the last day."]))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  interactive?
  "Whether a human is on the other end. Public because it and `confirm?` are the
   only two IO seams in the pre-flight — a test redefines them and exercises the
   real decision and the real wording."
  []
  (some? (System/console)))

(defn ^{:malli/schema [:=> [:cat] :any]}
  confirm?
  "Ask, defaulting to no. Any answer but an explicit yes leaves the fleet alone."
  []
  (print "  Continue? [y/N] ")
  (flush)
  (contains? #{"y" "yes"} (some-> (read-line) str/trim str/lower-case)))

(defn- fleet-usage
  "What each container of the runtime holds now, {container-name bytes}, as the collector last
   recorded it (`:unit/mem-bytes` in the last two minutes of Metrology's store), or nil where the
   store could not be read."
  []
  (try (store/newest-values (str (fs/path (core/nido-home) "metrology")) :unit/mem-bytes
                            (System/currentTimeMillis) 120000)
       (catch Exception _ nil)))

(defn- budget-ok?
  "True when the session should boot. Prints the fleet report first, and asks
   before booting one that is projected to cross the budget.

   Probes nothing unless a human is actually there to answer: every programmatic
   `up` — a test, a script, a resume, a verb the core runs for the cli — would
   otherwise pay for a report nobody reads. A non-interactive caller behaves exactly as it did
   before this existed.

   Returns true for a session that is already live (`up` is idempotent and
   routinely re-run just to refresh session-home artifacts — that costs no
   memory, so it earns no question), and true whenever the probes come back
   unreadable, because a measurement that failed must not block work."
  [project session opts]
  (if (or (:yes opts) (not (interactive?)))
    true
    (try
      (let [rows   (fleet/snapshot (fleet-usage))
            live?  (some #(and (= project (:project %)) (= session (:session %))) rows)
            totals (fleet/totals rows project)]
        (cond
          live? true

          (not (fleet/over-budget? totals))
          (do (println (first (budget-report rows totals project session))) true)

          :else
          (do (println)
              (run! println (budget-report rows totals project session))
              (confirm?))))
      (catch Exception e
        (println (str "  (fleet budget unavailable: " (ex-message e) ")"))
        true))))


(declare on-its-workstream)

(defn- up*
  "Bring `session` up and print where it lives. Returns {:home}, or nil when the person declined
   at the budget question."
  [project session opts]
  (if-not (budget-ok? project session opts)
    ;; Declining is an ordinary outcome, not a failure — it prints one line
    ;; and stops, rather than throwing a task error at someone who said no.
    (do (println "Aborted — no session started.") nil)
    (let [{:keys [warning]} (lifecycle/up! session opts)
          home (state/session-home-dir project session)]
      (println)
      (println (str "Session ready: " project "/" session))
      (when (false? (:wait opts))
        (println (str "  services are starting in the background — "
                      "bb nido:session:status :project " project " " session)))
      (println (str "  nido shell :project " project " " session))
      (when warning (println (str "  warning: " warning)))
      {:home home})))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  up
  "Bring the named session up. Creates the worktree (if missing) and the
   session home, prints how to reach it (`nido shell <session>`, where the person
   starts their preferred agent — claude, codex, …), and leaves its container coming
   up in the background. `:wait true` returns only once they are up. Idempotent —
   running on a live session refreshes the session-home artifacts but doesn't
   restart services. Kwargs like :base, :branch, :session-profile flow into `up!`.

   The session is a person's own and no workstream's: it records nothing as work. A workstream's
   session is the core's to provision, so `:ws-id` is refused with the activation that does it.
   A session a workstream already holds comes up on that workstream's runtime — the core's
   Session it is on — as every other starting verb brings it.

   Reports what the live fleet already costs before starting anything, and asks
   first when this session is projected to push the machine past the budget.
   `:yes true` skips the question."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        project (require-project opts)
        session (require-session-name pos)]
    (when-let [ws-id (:ws-id opts)]
      (println (str "Refused — a workstream's session is the core's to provision: bb nido:activate :project "
                    project " :ws " ws-id))
      (exit! 1))
    (up* project session (on-its-workstream project session (update opts :wait #(if (nil? %) false %))))
    nil))

;; ── revive: bring back what died with the host ──────────────────────────────

(defn- session-name-of
  "The session name a casualty's worktree is registered under — its path relative to its
   project's worktrees dir — or nil when the project is gone or the worktree is not under it."
  [{:keys [project worktree]}]
  (try
    (when-let [dir (:directory (get (project/list-projects) project))]
      (let [rel (str (fs/relativize (lifecycle/worktrees-dir project dir) worktree))]
        (when-not (or (str/blank? rel) (str/starts-with? rel "..")) rel)))
    (catch Exception _ nil)))

(defn- conflicts-of
  "Whether the worktree's working copy holds unresolved conflicts — :none, :conflicted, or
   :unknown when the VCS would not answer. Read-only: jj is asked without snapshotting the
   working copy, so even this probe writes nothing."
  [worktree]
  (try
    (cond
      (fs/exists? (fs/path worktree ".jj"))
      (let [{:keys [exit out]} (launch/sh! {:timeout-ms 120000 :dir worktree}
                                           "jj" "--ignore-working-copy" "log" "--no-graph"
                                           "-r" "@ & conflicts()" "-T" "change_id")]
        (cond (not (zero? exit)) :unknown (str/blank? out) :none :else :conflicted))

      (fs/exists? (fs/path worktree ".git"))
      (let [{:keys [exit out]} (launch/sh! {:timeout-ms 120000 :dir worktree}
                                           "git" "diff" "--name-only" "--diff-filter=U")]
        (cond (not (zero? exit)) :unknown (str/blank? out) :none :else :conflicted))

      :else :unknown)
    (catch Exception _ :unknown)))

(defn- within? [path dir]
  (let [p (str (fs/normalize path)) d (str (fs/normalize dir))]
    (or (= p d) (str/starts-with? p (str d "/")))))

(defn- last-event-ms
  "When `conversation`'s last recorded event was recorded, whether or not that event carried a
   cwd — the time of its last cwd-carrying event when its log cannot be read."
  [{:keys [id last-at-ms]}]
  (let [times (try (keep #(try (.toEpochMilli (java.time.Instant/parse (str (:at %))))
                               (catch Exception _ nil))
                         (:events (session-events/events-since id nil)))
                   (catch Exception _ nil))]
    (if (seq times) (apply max times) last-at-ms)))

(defn- newest-conversation
  "The conversation whose last recorded event is newest among those whose recorded cwd is the
   session's home itself or lies within its worktree."
  [conversations {:keys [project worktree]} session]
  (let [home (when session (str (fs/normalize (state/session-home-dir project session))))]
    (->> conversations
         (filter #(or (within? (:cwd %) worktree)
                      (and home (= home (str (fs/normalize (:cwd %)))))))
         (map #(assoc % :last-at-ms (last-event-ms %)))
         (sort-by :last-at-ms >)
         first)))

(defn- machine-facts
  "Physical RAM and committed memory, each nil when unreadable, and each project's typical session
   cost in the live fleet."
  []
  (let [rows (try (fleet/snapshot (fleet-usage)) (catch Exception _ []))]
    {:physical  (fleet/machine-bytes)
     :committed (fleet/in-use-bytes)
     :typical   (into {} (for [p (distinct (keep :project rows))]
                           [p (:typical (fleet/totals rows p))]))}))

(defn- plan-line [{:keys [row facts why estimated-bytes]} session running]
  (let [{:keys [casualty conversation]} facts
        who  (str (:project casualty) "/" (or session (:instance-id casualty)))
        conv (cond (nil? conversation)            "no conversation recorded"
                   (running (:id conversation))   (str "conversation " (:id conversation) " already running")
                   :else                          (str "conversation " (:id conversation)))]
    (str "  " (format "%-18s" (name row)) who
         (case row
           :revive            (str "  ~" (process/human-bytes estimated-bytes) " · " conv)
           :conversation-only (str "  services stay down — "
                                   (if (= :conflicted why) "worktree has unresolved conflicts"
                                       "jj could not say whether the worktree is conflicted")
                                   " · " conv)
           :resumable         (str "  left down — "
                                   (if (= :memory-unknown why) "the memory budget could not be read"
                                       "over the memory budget")
                                   "; bring it back with :only " (or session (:instance-id casualty)))
           :gone              "  worktree is gone"))))

(defn ^{:malli/schema [:=> [:cat :boolean :map] :string]}
  resume-command
  "The command that reopens conversation `:id` of runtime `:instance-id` of `:project`'s Session
   `:session` where it ran (`:cwd`), typed into a person's terminal: nido's `work` verb against this
   clutch, which records the conversation on the Session and starts it inside the Session's chat
   Enclosure, as every start of a Session's chat is [session-enclosure] [session-row]. In nido's
   runtime (`runtime?`) the conversation lives in the session's container, so the command is the
   host's `nido shell` into it running a login shell, whose `nido work` asks the core for the
   Claude account in use now (resources/runtime/nido-shellrc) — never the token the container was
   started with, which a reboot gap may have spent. Pure."
  [runtime? {:keys [project session instance-id id cwd]}]
  (if runtime?
    ;; a word that needs no quoting is typed as it is, so the line reads as a person would type it
    (let [q (fn [w] (let [w (str w)] (if (re-matches #"[A-Za-z0-9_:/.=@%+,-]+" w) w (process/quoted w))))]
      (str/join " " (cons "nido" (map q ["shell" ":project" (name project) (str session) "--" "bash" "-lc"
                                         (str "cd " (q cwd) " && nido work :resume " (q id)
                                              " :project " (q (name project)) " :instance-id " (q instance-id))]))))
    (str (clutch/shell-env (clutch/child-env))
         (str/join " " (map process/quoted ["bb" "--config" (str (fs/path (core/nido-source-dir) "bb.edn"))
                                            "nido:work" ":resume" id ":project" (name project)
                                            ":instance-id" instance-id])))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:maybe :int]] :map]}
  running-conversations
  "The conversations of `convs` (`session-events/conversations`) taken up again since their session
   was lost at `lost-ms` — their transcript written since — keyed by id: in nido's runtime each
   runs in a container of its own, which no process listing from here sees, but every container
   writes its transcript to the one claude volume. `lost-ms` is the casualty's own instant, its
   `:lost-at`: its own container's stop where one was held (a dockerd restart stops each at its own
   instant), else its record's :began-at (the host boot, or the export that carried it here) —
   never the kernel's boot, which neither a dockerd restart nor a cutover moves.
   Empty where that instant is unknown, so every conversation is offered. Pure."
  [convs lost-ms]
  (if-not lost-ms
    {}
    (into {} (for [c convs :when (and (:id c) (int? (:last-at-ms c)) (> (:last-at-ms c) lost-ms))]
               [(:id c) c]))))

(defn- lost-ms
  "When casualty `c` was lost (its :lost-at), in epoch ms, or nil where unreadable."
  [c]
  (try (some-> (:lost-at c) java.time.Instant/parse .toEpochMilli)
       (catch Exception _ nil)))

(defn- word
  "`w` as a person types it at a prompt: as it is where it needs no quoting, else quoted."
  [w]
  (let [w (str w)] (if (re-matches #"[A-Za-z0-9_:/.=@%+,-]+" w) w (process/quoted w))))

(defn- reopen!
  "Open `conversation` of runtime `instance-id` of `project`'s Session where it ran: in nido's
   runtime, a tab the person's desk opens in the session's container at its recorded cwd, the
   command printed too; else a typed command in a Warp tab at that cwd, or — outside Warp — the
   command and its directory printed for a person to run. A conversation already running is left where it is and said to be."
  [project instance-id session conversation running]
  (cond
    (nil? conversation)
    (println (str "    " session ": no conversation recorded — nothing to reopen"))

    (running (:id conversation))
    (println (str "    " session ": conversation taken up again since the session was lost, in "
                  (:cwd (running (:id conversation))) " — left where it runs"))

    (container/runtime?)
    ;; its conversation is in the session's container: the person's desk opens a tab there
    ;; (`nido shell` into it, at its cwd), running `nido work` in a login shell — which asks the
    ;; core for the account in use now (r4-sessions I5). The command is printed too, for a person
    ;; whose desk is not running.
    (do (lifecycle/spawn-tab! session {:project (name project) :dir (:cwd conversation)
                                       :command (str/join " " (map word ["nido" "work" ":resume" (:id conversation)
                                                                         ":project" (name project)
                                                                         ":instance-id" instance-id]))})
        (println (str "    " session ": asked the desk for a tab — without a desk running, type: "
                      (resume-command true {:project project :session session :instance-id instance-id
                                            :id (:id conversation) :cwd (:cwd conversation)}))))

    (lifecycle/warp?)
    (do (lifecycle/spawn-tab! session {:project (name project) :dir (:cwd conversation)
                                       :command (resume-command false {:project project :instance-id instance-id
                                                                       :id (:id conversation)})})
        (println (str "    " session ": reopened in a new tab")))

    :else
    (println (str "    " session ": cd " (:cwd conversation) " && "
                  (resume-command false {:project project :instance-id instance-id :id (:id conversation)})))))

(defn- revived-services?
  "Bring the services of `session` of `project` up on its workstream's runtime. False when the
   start failed, having said why, that the services are down, and what tries them again."
  [project session]
  (println (str "  ↑ " project "/" session))
  (try (when-let [w (:warning (lifecycle/up! session (on-its-workstream project session {:project project})))]
         (println (str "    " session ": warning: " w)))
       true
       (catch Exception e
         (println (str "    " session ": services are down — could not be brought up: " (ex-message e)
                       " — `nido session:revive` tries them again"))
         false)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  revive
  "Bring back the workstreams that died with the host: plan from those owed a revive — open, and
   holding a session a person works in — bring the admitted ones up in order on that session, and
   reopen its latest conversation where it ran — on a host also when its services could not be
   started; in nido's runtime the conversation runs in the session's container, so there it waits for
   them, and one whose services a conflicted worktree keeps down is told how to be brought up. Services that stay down are said to be, and the next revive tries them again. A workstream only Runs worked, and a conductor, are
   the daemon's, never revived here. A dry run prints the plan and changes nothing.

     bb nido:session:revive                       # newest first, under the memory budget
     bb nido:session:revive :dry-run true         # the plan, nothing started
     bb nido:session:revive :only [quiz rag-x]    # just these sessions (name or instance id)
     bb nido:session:revive :all true             # every one, whatever the budget
     bb nido:session:revive :dismiss [quiz]       # never offer these again"
  [& args]
  (let [[pos opts] (task-args/split-args args)
        _          (require-no-positional pos)
        names      (fn [k] (some->> (get opts k) (#(if (sequential? %) % [%])) (map str) set))
        {:keys [casualties unreadable]} (work/owed-revivals)
        named      (mapv (fn [c] [c (or (:session c) (session-name-of c))]) casualties)
        pick       (fn [wanted] (filterv (fn [[c s]] (or (wanted s) (wanted (:instance-id c)))) named))]
    (doseq [f unreadable] (println (str "  ! casualty record could not be read: " f)))
    (cond
      (empty? casualties)
      (println "Nothing to revive — no workstream a person works in that died with the host is still down.")

      ;; A dry run changes nothing, a dismissal included: it falls through to the plan
      ;; [dry-run-changes-nothing].
      (and (names :dismiss) (not (:dry-run opts)))
      (let [hit (pick (names :dismiss))]
        (if (and (seq hit) (casualties/settle! (mapv first hit)))
          (println (str "Dismissed " (str/join ", " (map #(or (second %) (:instance-id (first %))) hit))))
          (do (println "Nothing dismissed — no unsettled casualty by those names.") (exit! 1))))

      :else
      (let [convs   (session-events/conversations)
            ;; per casualty: what counts as taken up again is read against when that session
            ;; was lost, never the kernel's boot (r6-sessions I1)
            ;; and by the time that made it the newest: that of its last event, whatever it carried
            running (fn [{:keys [casualty conversation]}]
                      (running-conversations (when conversation [conversation]) (lost-ms casualty)))
            ;; by the casualty: two sessions of one workstream share an instance
            session (into {} named)
            only    (when-let [w (names :only)] (set (map first (pick w))))
            facts   (mapv (fn [[c s]]
                            (let [present? (fs/directory? (:worktree c))]
                              {:casualty     c
                               :worktree     (if present? :present :gone)
                               :conflicts    (if present? (conflicts-of (:worktree c)) :unknown)
                               :conversation (newest-conversation convs c s)}))
                          named)
            rows    (revive/plan {:facts facts :machine (machine-facts) :only only
                                  :all? (boolean (:all opts))})
            sname   #(get session (get-in % [:facts :casualty]))]
        (println (str "Revive plan — " (count rows) " workstream" (when (not= 1 (count rows)) "s")
                      " that died with the host:"))
        (doseq [r rows] (println (plan-line r (sname r) (running (:facts r)))))
        (when-not (:dry-run opts)
          (println)
          (doseq [{:keys [row facts] :as r} rows
                  :when (#{:revive :conversation-only} row)
                  :let [s (sname r)]]
            (if-not s
              (println (str "    " (get-in facts [:casualty :instance-id])
                            ": no session name for its worktree — left down"))
              (let [{:keys [project instance-id]} (:casualty facts)
                    started? (or (= :conversation-only row) (revived-services? project s))
                    ;; in the runtime a conversation runs in the session's container, which this row leaves down
                    opens?   (and started? (not (and (= :conversation-only row) (container/runtime?))))]
                (try
                  ;; The reopened conversation is the Session's chat again: the command reopening it
                  ;; records it on the Session and starts it in the Session's chat Enclosure. On a
                  ;; host it needs none of the services, so a start that failed does not keep it
                  ;; closed; in the runtime it runs in the session's container, which such a start
                  ;; leaves down.
                  (cond
                    (and (not started?) (container/runtime?))
                    (println (str "    " s ": its conversation opens once the session is up"))

                    (and started? (not opens?) (not ((running facts) (:id (:conversation facts)))))
                    (println (str "    " s ": left down, and its conversation runs in its container — bring it up with "
                                  "`nido session:up :project " project " " s "`"
                                  (when-let [{:keys [id cwd]} (:conversation facts)]
                                    (str ", then type: " (resume-command true {:project project :session s :instance-id instance-id
                                                                               :id id :cwd cwd})))))

                    :else
                    (reopen! project instance-id s (:conversation facts) (running facts)))
                  ;; Left unsettled, the casualty is offered again, and the next revive retries the
                  ;; services while it finds the conversation running.
                  (when opens? (casualties/settle! [(:casualty facts)]))
                  (catch Exception e
                    (println (str "    " s ": conversation could not be reopened — "
                                  (ex-message e)))))))))))
    nil))

(defn- goal-instruction
  "The first instruction of a session started on a goal: the brief verbatim, after what the brief
   cannot say for itself — that the workstream runs nido's recipe, so the goal is recorded as its
   intent, then surveyed and designed, before any code. The workstream then states what it is for
   and what it commits to, to everyone who reads it later, and the core holds the turn's code
   until a design is cleared."
  [brief]
  (str "This workstream was started for the goal below, runs nido's recipe, and nothing is "
       "recorded on it yet. Write what the recipe owes before any code, in order (the /design "
       "skill has each form): first record the goal as the workstream's :intent, with a "
       "falsifiable :done-when — if the goal cannot carry one, halt on a :blocker saying what is "
       "missing instead of inventing it; then the :design, envisioned against what "
       "`bb nido:design:affirm` shows the project's design already says about the change's scope, "
       "and converged until `bb nido:review:design` clears it. "
       "Only then build the goal.\n\n"
       brief))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  start
  "Start work on a goal: a workstream minted for it and handed to the core, whose unit's session —
   named `<session>` — the core provisions and whose first turn is the brief. Run from anywhere:
   it adopts no session, the one it runs in included. How an exploration becomes nido's work is
   this, with its findings written into the brief.

     bb nido:workstream:start :project <p> <session> (:brief-file <path> | :brief \"…\")

   The turn is first told to write what the recipe owes — the brief's goal as the workstream's
   :intent, then its baseline and design — before any code, then given the brief verbatim. Prints the workstream's id. Exits 1, before anything is written, when a session
   of that name already exists — a start that joined it would hand its brief to a working copy
   it did not make."
  [& args]
  (let [[pos opts] (task-args/split-args args #{:brief-file :brief})
        project    (require-project opts)
        session    (require-session-name pos)
        p          (keyword project)
        brief      (cond (:brief-file opts) (slurp (:brief-file opts))
                         (:brief opts)      (str (:brief opts))
                         :else (throw (ex-info "Missing :brief-file <path> or :brief <text>" {})))]
    (when (str/blank? brief)
      (throw (ex-info "The brief is empty" {})))
    (when (or (cws/of-session p session)
              (fs/exists? (:wt-path (lifecycle/session-coords session {:project project}))))
      (println (str "Refused — a session named " session " already exists."))
      (exit! 1))
    (let [ws-id (work/start-goal! p session (goal-instruction brief))]
      (println (str "Started workstream " ws-id " — the core provisions " project "/" session
                    " and runs the brief as its first turn."))
      ws-id)))

(defn- on-its-workstream
  "`opts` naming, as the runtime key, the open workstream a unit of which has `session`
   (`cws/of-session`) — so a verb that starts its services brings it up on that workstream's
   runtime even while it is down. Unchanged for a person's own session, or when the caller named
   a key."
  [project session opts]
  (if-let [ws-id (and (not (:runtime-key opts))
                      (cws/of-session (keyword project) session))]
    (assoc opts :runtime-key ws-id)
    opts))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  down
  "Stop the named session. Worktree and on-disk state are preserved."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        _project (require-project opts)
        session (require-session-name pos)]
    (lifecycle/down! session opts)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  reset
  "Recovery: stop the session's container, release its copy of each of its project's services,
   then bring it up with fresh copies — after a service's data was refreshed, or when a session's
   database has wedged into a bad state."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        project (require-project opts)
        session (require-session-name pos)]
    (lifecycle/reset! session (on-its-workstream project session opts))))

(defn- known-workstream
  "The open workstream that has `session`, or nil when none does or it cannot be read — which is
   said, and is no reason to keep a session that is to go."
  [project session]
  (try (cws/of-session (keyword project) session)
       (catch Exception e
         (println (str "warning: which workstream " session " was for could not be read ("
                       (ex-message e) ") — work it leaves is kept without the workstream's name"))
         nil)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  destroy
  "Bring the named session down and remove its worktree.
   Pass :delete-branch? true to also drop the git branch.
   Uncommitted work in a jj workspace is kept in a commit of its own, which the output says how to
   get back. The commit names the workstream that has the session, when the core can say which.
   A plain git worktree holding uncommitted work is refused; :force true removes it all the same.
   A worktree that cannot be removed keeps the rest of the session: the refusal says how to go on.
   Refused, forced or not, where the core did not commit the session's down."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        project (require-project opts)
        session (require-session-name pos)]
    (lifecycle/destroy! session (if-let [ws (and (not (:workstream opts)) (known-workstream project session))]
                                  (assoc opts :workstream ws)
                                  opts))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  status
  "Print status for the named session."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        _project (require-project opts)
        session (require-session-name pos)]
    (lifecycle/status session opts)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-sessions
  "List every session for a project."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        _project (require-project opts)]
    (require-no-positional pos)
    (lifecycle/list-all opts)))

;; ── nido's runtime: a verb container's verb ─────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  exec
  "bb nido:session:exec <verb> <session> <opts-edn> — what a verb container runs
   (`nido.platform.runtime/start-session-verb!`): session verb `verb` of `session` with `opts`,
   here, where the runtime is reached; its answer printed on one line after
   `lifecycle/result-mark`, or its failure — message and data — after `lifecycle/error-mark`, exiting
   1. An up, a restart or a reset enters host admission as a session start — under the session's
   lock, once the session is addressable (`lifecycle/*admit*`), so a destroy asked while it is
   queued waits behind it; a down, a destroy or a service verb waits for nothing here — a refresh
   asks for itself before it builds a missing session image. `provision` is the core's verb for a unit's session
   (`tasks.nido-session-provision`), its args the opts' :args, printing its own result."
  [verb session opts-edn]
  (let [opts (clojure.edn/read-string opts-edn)
        nm   (when-not (= "-" session) session)]
    (try
      (let [r (binding [lifecycle/*admit*
                        (when (#{"up" "reset" "restart"} verb)
                          (delay ((requiring-resolve 'nido.platform.admission/enter!)
                                  :session-start {:owner {:kind :verb :id (str "nido:session:" verb)}
                                                  :on-wait #(println (str "nido admission: waiting to bring " session " up — " %))})))]
                (case verb
                "up"        (lifecycle/up! nm opts)
                "down"      (lifecycle/down! nm opts)
                "restart"   (lifecycle/restart! nm opts)
                "reset"     (lifecycle/reset! nm opts)
                "destroy"   (lifecycle/destroy! nm opts)
                "service"   (lifecycle/service! (keyword (name (:service-verb opts))) nm opts)
                "provision" (apply (requiring-resolve 'tasks.nido-session-provision/provision) (:args opts))))]
        (println (str lifecycle/result-mark (pr-str (lifecycle/plain-data r))))
        (flush)
        (exit! 0))
      (catch Throwable t
        (println (str lifecycle/error-mark
                      (pr-str {:message (or (ex-message t) (str t))
                               :data (lifecycle/plain-data (ex-data t))})))
        (flush)
        (exit! 1)))))

;; ── nido's runtime: a session's shell, a project's services ─────────────────

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  shell
  "bb nido:session:shell :project <p> <session> — in nido's runtime, print where a shell in the
   session's container is: its container, its worktree and the user it runs as, tab-separated on
   one line. The host's `nido shell` reads it and runs `docker exec -it` with the person's own
   runtime CLI; nothing here reaches the runtime."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        project (require-project opts)
        session (require-session-name pos)]
    (when-not (container/runtime?)
      (binding [*out* *err*] (println "nido:session:shell names a session's container in nido's runtime"))
      (exit! 1))
    (let [{:keys [wt-path]} (lifecycle/session-coords session {:project project})
          clutch (or (not-empty (System/getenv "NIDO_CLUTCH")) "legacy")]
      ;; another's container is none to open a shell in
      (csession/refuse-a-taken-name! {:clutch clutch :project project :session session}
                                     (engine/read-session-edn project) (vals (state/read-registry)))
      (println (str (csession/container-name clutch project session) "\t" wt-path "\t"
                    (or (container/own-user) "")))
      nil)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  claude-token
  "bb nido:session:claude-token — in a container of nido's runtime, print the Claude token an
   agent started now runs under (`nido.session.container/claude-token`), for the shell's `claude`
   wrapper to export (nido-shellrc). Refuses a terminal on stdout: a token is captured, never
   shown."
  [& _]
  (if (System/console)
    (do (binding [*out* *err*]
          (println "nido:session:claude-token prints a token for a shell to capture, never to a terminal"))
        (exit! 2))
    (if-let [t (csession/claude-token)]
      (do (print t) (flush))
      (exit! 1))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  containers
  "bb nido:session:containers [:project <p> [<session>]] — the clutch's containers, asked of the
   core (`nido.platform.runtime/containers`), one line each: name, state, status, its nido.*
   labels. Narrowed to a project's sessions and services, and with a session to that session's
   container, its project's services and the verb containers working on it. Reachable from any
   container of the clutch — a recovery's Job included — where `docker ps` is not."
  [& args]
  (let [[pos opts] (task-args/split-args args)
        a (client/runtime! :containers (cond-> {}
                                         (:project opts) (assoc :project (name (:project opts)))
                                         (first pos)     (assoc :session (str (first pos)))))]
    (if-let [cs (:containers a)]
      (doseq [{:keys [name state status labels]} cs]
        (println (str/join "  " [name state (str "(" status ")")
                                 (str/join " " (map (fn [[k v]] (str k "=" v)) labels))])))
      (do (binding [*out* *err*]
            (println (str "nido:session:containers: " (or (:refused a) (:cause a) (:why a) (pr-str a)))))
          (exit! 1)))))

(defn- service-verb [verb args]
  (let [[pos opts] (task-args/split-args args)
        _project (require-project opts)
        svc (some-> (first pos) str)]
    (when (and (not= :up verb) (nil? svc))
      (binding [*out* *err*] (println (str "name the service: nido:service:" (name verb) " :project <p> <service>")))
      (exit! 1))
    (try (prn (lifecycle/service! verb svc opts))
         (catch clojure.lang.ExceptionInfo e
           (binding [*out* *err*] (println (ex-message e)))
           (exit! 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  service-advance
  "bb nido:service:advance :project <p> <service> — replace a project service's container with one
   on the image its declaration names now, keeping its data (`lifecycle/service!`)."
  [& args]
  (service-verb :advance args))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  service-refresh
  "bb nido:service:refresh :project <p> <service> — renew a project service's data by its
   declaration's `:refresh` steps, each run in a container of its own (`lifecycle/service!`)."
  [& args]
  (service-verb :refresh args))
