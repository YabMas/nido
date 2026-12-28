(ns nido.ui.chat-change
  "A chat's unlanded change as the dashboard holds it: the protocol by which an editing chat's
   change is shown, published or thrown away, kept per session so every chat that edits a worktree
   of its own — the catalog's design chat, each UI-specialist side chat — runs the same one.

   HIDES, per session: the worktree lock that orders a send's acceptance, a close, a seal, a
   rejoin and a preview's refresh, and which thread holds it, so a guard on that thread runs inside
   the hold rather than waiting on itself; the sealed revision a publish holds from its seal until the worktree is back on main;
   that a rejoin found the lock held and is owed to whoever releases it; and which conflicted paths
   were last said in the conversation. Across sessions: that a publish runs, so publishes run one at
   a time and no two of them set and push main at once. And when things follow: a turn's end
   rejoins and refreshes the session's preview; a publish's or a revert's end refreshes it unless a
   turn runs (the turn's own end will); and every move of the change redraws the bar. How a
   landing's printed lines become the bar's step is here too, and how the session's newest kept
   output is read, at each read of the bar, into how its last landing run went — every refusal
   block a verb printed read whole (`read-outcome`); when a publish's note is owed because its
   publisher ended before its landing did; and how that outcome is worded for the conversation's
   agent (`outcome-refs`).

   A caller names its session in a desk — `{:project :session :chat :on-change :on-preview :open?}`: the
   conversation (`:chat`, a `nido.session.chat` chat) notes go to and whose turn is read as running,
   what to call whenever the change or how its publish went moved (`:on-change`, no arguments —
   redraw the bar), and what to call once a refresh of the preview ended, however it did (`:on-preview`, optional), and
   whether the caller still acts on the session (`:open?`, no arguments, optional — open without
   it), asked under the worktree lock, so nothing is accepted, sealed or thrown away there once a
   close decided under it was taken. The page around the bar is the caller's own.

   The lock is a semaphore, not a monitor: a Publish takes it on one thread and its landing
   releases it from another, as soon as the landing verb has loaded its code from the sealed tree.
   State lives in this process: a dashboard restart forgets a sealed revision, after which the bar
   shows one pending change until the next rejoin, and a Publish that started no landing. How the
   last landing run went is not state here: it is read from the output the run kept."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.boot.jobs :as jobs]
            [nido.coordinator.control :as control]
            [nido.coordinator.control.release :as control-release]
            [nido.platform.enclosure.container :as container]
            [nido.session.change :as change]
            [nido.session.chat :as chat]
            [nido.session.preview :as preview]))

(defn- k-of [{:keys [project session]}] [(name project) session])

(defonce ^:private locks
  ;; [project session] -> the worktree's Semaphore.
  (atom {}))

(defonce ^:private publishing
  ;; [project session] -> what the change bar says beside the change: {:running? :step :sealed},
  ;; {:sealed} once a landing pushed, {:refused} for a Publish that started no landing,
  ;; {:reverted? true} or {} — see nido.ui.components.chat/change-bar. How a landing run went is
  ;; not held here: `bar` reads it from the session's newest kept output.
  ;; :sealed is the revision a publish fixed, held from its seal until the worktree is back on main.
  (atom {}))

(defonce ^:private noted-conflicts
  ;; [project session] -> the conflicted paths last said in the conversation, so a rejoin checked
  ;; again on every stream opening says them once.
  (atom {}))

(defonce ^:private rejoin-deferred
  ;; [project session] -> a rejoin that found the worktree lock held, owed to whoever releases it.
  (atom {}))

(defn- lock-of ^java.util.concurrent.Semaphore [desk]
  (let [k (k-of desk)]
    (get (swap! locks update k #(or % (java.util.concurrent.Semaphore. 1))) k)))

(defonce ^:private holders
  ;; [project session] -> the thread that took the worktree lock, until it is released — from
  ;; whichever thread releases it.
  (atom {}))

(defn- acquire!
  "Take the session's worktree lock, waiting for it, as the current thread's."
  [desk]
  (.acquire (lock-of desk))
  (swap! holders assoc (k-of desk) (Thread/currentThread)))

(defn- try-acquire!
  "Take the session's worktree lock as the current thread's if it is free; true when taken."
  [desk]
  (when (.tryAcquire (lock-of desk))
    (swap! holders assoc (k-of desk) (Thread/currentThread))
    true))

(defn- holding?
  "Whether the current thread took the session's worktree lock and has not released it."
  [desk]
  (identical? (Thread/currentThread) (get @holders (k-of desk))))

(defn- state-of [desk] (get @publishing (k-of desk) {}))
(defn- set-state! [desk v] (swap! publishing assoc (k-of desk) v))

(defn- settle!
  "Say `v` beside the session's change unless a publish of it is reserved or runs — decided in the
   one swap that writes it, so no publish claimed meanwhile is erased. True when it was said."
  [desk v]
  (let [k (k-of desk)
        [before] (swap-vals! publishing (fn [m] (if (get-in m [k :running?]) m (assoc m k v))))]
    (not (get-in before [k :running?]))))

(defn- open?
  "Whether the desk's caller still acts on its session: what its `:open?` says, open without one."
  [{f :open?}]
  (if f (boolean (f)) true))

(defn- busy? [{c :chat}] (boolean (:busy? (chat/transcript c))))

(defn- changed! [{:keys [on-change]}] (when on-change (on-change)))

(declare rejoin! say-owed! watch!)

(defn- release-worktree!
  "Release the session's worktree lock, then make a rejoin that found it held."
  [desk]
  (swap! holders dissoc (k-of desk))
  (.release (lock-of desk))
  (let [k (k-of desk)
        [before] (swap-vals! rejoin-deferred assoc k false)]
    (when (get before k) (rejoin! desk))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]}
  guard
  "Run `f` holding the session's worktree lock, waiting for it: what a send's acceptance, a UI
   chat's close and a preview's start or refresh run inside, so none falls between a seal and its
   landing or inside a rejoin.
   Nil, `f` not run, when the desk's `:open?` says its caller no longer acts on the session. A
   thread that already holds the lock — a guard, a rejoin or a seal on it — runs `f` inside that
   hold rather than waiting on itself."
  [desk f]
  (if (holding? desk)
    (when (open? desk) (f))
    (do (acquire! desk)
        (try (when (open? desk) (f)) (finally (release-worktree! desk))))))

(defn- onto-main!
  "Holding the worktree lock, with no turn running: bring the worktree onto origin's main if it is
   not already there, forget the sealed revision once it is, and say in the conversation which
   paths a rebase left conflicted — once for each set of them. A worktree that cannot be read is
   left as it is, and one whose session's destroy has begun is not touched."
  [{:keys [project session] c :chat :as desk}]
  (when-let [paths (try (preview/unless-destroyed project session #(change/onto-main! project session))
                        (catch Exception _ nil))]
    (swap! publishing update (k-of desk) dissoc :sealed)
    (when (and (seq paths) (not= paths (get @noted-conflicts (k-of desk))))
      (chat/note! c (str "Bringing the newer edits onto main left conflicts in "
                         (str/join ", " paths) "; resolve them before publishing.")))
    (swap! noted-conflicts assoc (k-of desk) (not-empty paths))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  rejoin!
  "Bring the session's worktree onto main when neither a turn nor a publish runs. When something
   holds the worktree now — a send, a close, a seal or a rejoin — it is made when that releases
   the lock. Never waits for the lock, so a caller already holding it cannot deadlock on it."
  [desk]
  (watch! desk)
  (let [k (k-of desk)]
    ;; Owed before the attempt: a holder releasing between a failed attempt and the mark would miss it.
    (swap! rejoin-deferred assoc k true)
    (when (try-acquire! desk)
      (swap! rejoin-deferred assoc k false)
      (try (when-not (or (busy? desk) (:running? (state-of desk)))
             (onto-main! desk)
             (say-owed! desk))
           (finally (release-worktree! desk))))))

(defn- start-preview!
  "`start` the session's preview, under the worktree lock and only while the caller still acts on the
   session, so no preview is started after a close decided under it. One that waits for memory is said in
   the conversation, and so is one that fails, prefixed by `why`."
  [{c :chat :as desk} start why]
  (guard desk #(try (start)
                    (catch Exception e
                      (if (preview/waiting? e)
                        (chat/note! c "The preview waits for memory. It is shown here once other work has ended.")
                        (chat/note-error! c (str why (ex-message e))))))))

(defn- refresh-preview!
  "Bring the session's preview to what its worktree holds now (`start-preview!`), and tell the caller
   however that went: what it showed before is gone."
  [{:keys [project session on-preview] :as desk} why]
  (start-preview! desk #(preview/refresh! project session) why)
  (when on-preview (on-preview)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  ensure-preview!
  "Start the session's preview (`start-preview!`) where it is only stopped and no turn runs: a turn's end
   starts it anyway, and one that failed fails again until a turn changed its code. Nothing where the
   worktree lock is held: another start holds it, or a rejoin that a turn's end makes before its own
   start, and a frame that shows none asks again."
  [{:keys [project session] :as desk}]
  (when (try-acquire! desk)
    (try (when (and (not (busy? desk)) (= :stopped (:status (preview/standing project session))))
           (start-preview! desk #(preview/ensure! project session) "The preview did not start: "))
         (finally (release-worktree! desk))))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  after-turn!
  "After a turn on the session: bring the worktree onto main if a landing left it behind, refresh
   the session's preview with what the agent changed, and tell the caller the change and the
   preview moved. When the rebase leaves conflicts or the preview will not start, the conversation
   says why, under the turn: the edit is in the worktree but not on screen, and a person must not
   read the old preview as the new code. Of a session that has ended nothing is moved or started."
  [desk]
  (rejoin! desk)
  (refresh-preview! desk "The preview was not refreshed: ")
  (changed! desk))

(defn- after-change!
  "Bring the preview to what the worktree holds now, and say so in the bar. While a turn runs only
   the bar: the turn's own end refreshes the preview."
  [desk]
  (when-not (busy? desk)
    (refresh-preview! desk "The preview was not refreshed: "))
  (changed! desk))

(def ^:private step-line #"^land · (.+)$")
(def ^:private pushed-line #"^land pushed · ([0-9a-f]+)$")
(def ^:private failed-line #"^land · .*FAILED · (.+)$")
(def ^:private refusal-line
  ;; A recording that wrote only part of what a landing is due says INCOMPLETE, headline, detail and
  ;; way-out as a refusal does.
  #"^\S+ (?:REFUSED|INCOMPLETE) · ")
(def ^:private interrupted-line #"^\S+ INTERRUPTED · ")
(def ^:private verdict-line #"^\S+ (?:ok|REFUSED|INCOMPLETE) · ")
(def ^:private exit-line
  ;; The line session-change's publish! appends once the landing exited — its own, never the
  ;; landing's: `publish exited · <code>`.
  #"^publish exited · (-?\d+)$")

(def ^:private core-end-line
  ;; The line before an exit line the landing did not write (`change/record-job-end!`): how its Job
  ;; ended, as the core committed it.
  #"^(the landing's Job (?:ended|did not run|was not followed).*)$")

(defn- trim-blank-end [lines]
  (vec (reverse (drop-while str/blank? (reverse lines)))))

(defn- read-outcome
  "How a landing went, read from the lines of its output: `{:blocks :exit :pushed :failed
   :interrupted}`. Every refusal block in the order printed — a block opened by a line
   `<verb> REFUSED · …` or `<verb> INCOMPLETE · …`, for any verb, holding every line after it up to the next verdict (one of
   those, or `<verb> ok · …`), step (`land · …`), push (`land pushed · …`) or the output's end,
   less blank lines at its end, each a vector of its lines; `:interrupted`, the first line
   `<verb> INTERRUPTED · …` printed where no block is open — why a landing that refused nothing
   stopped, which opens no block and is a line like any other within one; `:exit`, the code the landing's own
   session recorded once it exited, absent while none is; `:pushed`, the commit origin's main
   took, absent when none; `:failed`, what failed after the push, absent when nothing did;
   `:core-end`, how the landing's Job ended where the landing recorded no end of its own, its exit
   then being no landing's; and `:unknown? true` where those words say that it may have pushed and
   no push is recorded, so nobody knows whether it published."
  [lines]
  (let [close   (fn [acc] (if-let [b (:open acc)]
                            (-> acc (update :blocks conj (trim-blank-end b)) (dissoc :open))
                            acc))
        unknown (fn [{:keys [core-end pushed] :as acc}]
                  (cond-> acc
                    (and core-end (not pushed) (str/includes? core-end "may have pushed")) (assoc :unknown? true)))]
    (->
     (reduce (fn [acc line]
               (let [exit (some-> (re-find exit-line line) second parse-long)]
                 (cond
                   (:exit acc)                  acc
                   exit                         (assoc (close acc) :exit exit)
                   (re-find core-end-line line) (assoc (close acc) :core-end (second (re-find core-end-line line)))
                   (re-find refusal-line line)  (assoc (close acc) :open [line])
                   (and (nil? (:open acc)) (re-find interrupted-line line))
                   (cond-> acc (nil? (:interrupted acc)) (assoc :interrupted line))
                   (or (re-find verdict-line line) (re-find step-line line) (re-find pushed-line line))
                   (cond-> (close acc)
                     (re-find pushed-line line) (assoc :pushed (second (re-find pushed-line line)))
                     (re-find failed-line line) (assoc :failed (second (re-find failed-line line))))
                   (:open acc)                  (update acc :open conj line)
                   :else                        acc)))
             {:blocks []}
             lines)
        close
        unknown)))

(defonce ^:private read-outputs
  ;; path -> [[size modified] outcome]: the last reading of each kept output, so a bar drawn again
  ;; over an output that has not changed does not read it again.
  (atom {}))

(defn- outcome-of
  "How the landing run whose output is kept at `log` went (`read-outcome`), with `:log`; nil when
   the file cannot be read."
  [log]
  (try (let [f   (fs/file log)
             sig [(.length f) (.lastModified f)]
             [seen o] (get @read-outputs log)]
         (if (= seen sig)
           o
           (let [o (assoc (read-outcome (str/split-lines (slurp f))) :log log)]
             (swap! read-outputs assoc log [sig o])
             o)))
       (catch Exception _ nil)))

(defn- latest-outcome
  "How the session's last landing run went, read now from its newest kept output; nil for none."
  [{:keys [project session]}]
  (some-> (try (change/latest-output project session) (catch Exception _ nil)) outcome-of))

(defn- with-upgrade
  "Outcome `o` with, as :upgrade, what did not complete of putting the services onto what it landed
   (`control-release/landing-upgrade`): the core makes that upgrade after the landing has ended, so
   it is read apart from the landing's output, at each read."
  [{:keys [pushed exit] :as o}]
  (let [up (when (and pushed exit) (control-release/landing-upgrade pushed))]
    (cond-> o up (assoc :upgrade up))))

(defn- blocks-text [blocks] (str/join "\n\n" (map #(str/join "\n" %) blocks)))

(defn- outcome-text
  "A landing run's outcome in words, its kept output named last: the note a publish ends with, and
   what the conversation's agent is told."
  [{:keys [blocks exit pushed failed interrupted log core-end unknown?]}]
  (let [kept    (str "The landing's full output is kept at " log ".")
        printed (cond (seq blocks) (str "\n\n" (blocks-text blocks))
                      interrupted  (str "\n\n" interrupted))]
    (cond
      unknown?
      (str "Whether this landing published is not known: " core-end "." printed "\n\n" kept
           " Every edit, the ones made since Publish included, is still in the worktree.")

      (and core-end (not pushed))
      (str "Not published: " core-end "." printed "\n\n" kept " Nothing was pushed, and every edit, the ones made "
           "since Publish included, is still in the worktree.")

      (and pushed (= 0 exit))
      (str "Published to main as " pushed ". The services are put onto it apart from the landing; "
           "one that does not complete is said above the conversation. " kept)

      pushed
      (str "Published to main as " pushed ". What followed the push did not complete"
           (when failed (str ": " failed)) " (" (or core-end (str "bb nido:land exited " exit)) ")."
           (when (seq blocks) (str "\n\n" (blocks-text blocks)))
           "\n\n" kept)

      exit
      (str "Not published"
           (if (seq blocks)
             (str ":\n\n" (blocks-text blocks))
             (str ": bb nido:land exited " exit "." (when interrupted (str "\n\n" interrupted))))
           "\n\n" kept " Nothing was pushed, and every edit, the ones made since Publish included, "
           "is still in the worktree.")

      :else
      (str "The landing has recorded no end yet: it is still running, or it ended without "
           "recording one. " kept))))

(defn- said?
  "Whether the conversation already holds a note naming the kept output `log`."
  [{c :chat} log]
  (boolean (some #(and (= :note (:kind %)) (str/includes? (str (:text %)) log))
                 (:items (chat/transcript c)))))

(defonce ^:private told
  ;; [project session] -> the kept output whose outcome this process saw said
  (atom {}))

(defn- say-outcome!
  "Put the landing run's outcome `o` into the conversation, unless a note naming its kept output is
   already there."
  [{c :chat :as desk} o]
  (when-not (said? desk (:log o))
    (chat/note! c (outcome-text o)))
  (swap! told assoc (k-of desk) (:log o)))

(defn- settle-ended!
  "Where the session's last landing run recorded no end and the Job it ran as has ended, as the core
   says, record that end in its kept output (`change/record-job-end!`): a landing the core ended
   records none, and the dashboard that published it, which would have, may be gone. Not while a
   publish of it runs here, whose own that is."
  [desk]
  (when-not (:running? (state-of desk))
    (when-let [{:keys [log exit]} (latest-outcome desk)]
      (when-not exit
        (when-let [end (some-> (change/landing-job log) jobs/ended)]
          (change/record-job-end! log end))))))

(defn- say-owed!
  "Holding the worktree lock with no turn and no publish running: say the outcome of the session's
   last landing run once its output records an end, when no note names it — a publish whose
   publisher, the dashboard, ended before its landing did."
  [desk]
  (settle-ended! desk)
  (when-let [o (latest-outcome desk)]
    (when (:exit o) (say-outcome! desk o))))

(defonce ^:private watched
  ;; [project session] -> the desk this dashboard serves it with, while its chat is open here
  (atom {}))

(def ^:private watch-ms
  "How often a live dashboard looks for a landing that ended since it last looked."
  5000)

(defn- owed-now?
  "Whether `desk`'s last landing run has recorded an end this process has not seen said, and no
   publish of it runs here."
  [desk]
  (settle-ended! desk)
  (let [o (latest-outcome desk)]
    (boolean (and (:exit o) (not= (:log o) (get @told (k-of desk)))
                  (not (:running? (state-of desk)))))))

(defonce ^:private telling
  ;; [project session] -> true while a tell of its landing's end runs on a task of its own
  (atom #{}))

(defonce ^:private tell-pool
  (delay (java.util.concurrent.Executors/newCachedThreadPool
          (reify java.util.concurrent.ThreadFactory
            (newThread [_ r] (doto (Thread. ^Runnable r "nido-landing-tell") (.setDaemon true)))))))

(def ^:private ^:dynamic *run-tell*
  "How a watch pass runs the tell of one desk: on a task of its own, so a rejoin that waits on jj
   (bringing the worktree onto main) holds up neither the watch nor any other chat's tell."
  (fn [f] (.submit ^java.util.concurrent.ExecutorService @tell-pool ^Runnable f)))

(defn- watch-pass!
  "One look over the desks this dashboard serves: a chat closed here is dropped; one whose last
   landing ended unsaid, and is not being told already, is handed to a task of its own that rejoins
   it — which says it once nothing holds the worktree (`say-owed!`) — and redraws its bar. The look
   itself reads each desk's newest kept output, and of one with no end what the core says of its Job:
   no jj runs on the watch's thread."
  []
  (doseq [[k desk] @watched]
    (try (cond
           (not (open? desk)) (swap! watched dissoc k)
           (and (owed-now? desk) (not (@telling k)))
           (do (swap! telling conj k)
               (*run-tell* (fn [] (try (rejoin! desk) (changed! desk)
                                       (catch Throwable _ nil)
                                       (finally (swap! telling disj k)))))))
         (catch Throwable _ nil))))

(defonce ^:private watcher
  (delay
    (doto (java.util.concurrent.Executors/newSingleThreadScheduledExecutor
           (reify java.util.concurrent.ThreadFactory
             (newThread [_ r] (doto (Thread. ^Runnable r "nido-landing-watch") (.setDaemon true)))))
      (.scheduleWithFixedDelay ^Runnable #(watch-pass!) watch-ms watch-ms
                               java.util.concurrent.TimeUnit/MILLISECONDS))))

(defn- watch!
  "Keep `desk` under this dashboard's watch while its chat is open here, so a landing that ends —
   by its own exit line, or as a Job the core ended (`settle-ended!`) — is
   told to the conversation within `watch-ms`, not only when the chat is next opened."
  [desk]
  (swap! watched assoc (k-of desk) desk)
  (force watcher)
  nil)

(def ^:private landing-budget
  "The budget of a published landing's Job, as a landing run from a terminal gets."
  "6h")

(defn- landing-job
  "What a publish hands session-change in nido's runtime to run its landing as a :publish Job:
   a container of its own the core owns, so the landing outlives this dashboard, whose
   container its upgrade replaces after the push [published-landing-outlives-its-dashboard]. Its
   stdout and stderr go to a directory of this process's own, which the landing never writes:
   the Job appends its output to the publish's kept file itself. It holds no merge lane, which the
   :landing Job the landing opens for its gate takes: one held by both would wait for itself. nil outside the runtime."
  []
  (when (container/runtime?)
    {:job! (fn [argv {:keys [dir on-open]}]
             (let [tmp (str (fs/create-temp-dir {:prefix "nido-publish-"}))
                   r   ((jobs/background-runner :publish)
                        argv {:dir dir :budget landing-budget :on-open on-open
                              :out-file (str (fs/path tmp "out")) :err-file (str (fs/path tmp "err"))})]
               (future (try (deref (:answer r)) (catch Throwable _ nil)
                            (finally (try (fs/delete-tree tmp) (catch Exception _ nil)))))
               r))}))

(defn- land!
  "Land the sealed revision `sealed` — the worktree lock held, and released here as soon as the
   landing verb prints its first `land · ` line, by which it has loaded its code from the sealed
   tree. The bar follows its steps; how it ended is read from its kept output (`read-outcome`), and
   the conversation is told so, the kept output named. A push origin's main took is a landing,
   whatever went wrong after it, and anything before it is a refusal that leaves every edit where
   it was. A publish whose output could not be kept starts no landing, and says so."
  [{:keys [project session] c :chat :as desk} sealed]
  (let [released (atom false)
        release! #(when (compare-and-set! released false true) (release-worktree! desk))
        result   (try (apply change/publish! project session sealed
                                       (fn [line]
                                         (when-let [[_ st] (re-find step-line line)]
                                           (release!)
                                           (swap! publishing update (k-of desk) assoc :step st)
                                           (changed! desk)))
                                       ;; in the runtime, the :publish Job's runner; elsewhere none
                                       (some-> (landing-job) vector))
                      (catch Exception e {:error (or (ex-message e) (str e))})
                      (finally (release!)))]
    (if-let [err (:error result)]
      (let [why (str "the publish could not start: " err)]
        (set-state! desk {:refused why})
        (chat/note! c (str "Not published: " why ". Nothing was pushed, and every edit is still in the "
                           "worktree.")))
      (let [o (update (or (outcome-of (:log result)) {:blocks [] :log (:log result)})
                      :exit #(or % (:exit result)))]
        (say-outcome! desk o)
        (set-state! desk (if (:pushed o) {:sealed sealed} {}))))
    (rejoin! desk)
    (after-change! desk)))

(defn- claim-publish!
  "Mark the session's publish as running, unless a publish of any session already runs; true when
   it was marked. One swap over every session, so two Publishes cannot both see none running."
  [desk]
  (let [k (k-of desk)
        [before] (swap-vals! publishing
                             (fn [m] (if (some :running? (vals m))
                                       m
                                       (update m k assoc :running? true))))]
    (not (some :running? (vals before)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :any]}
  publish!
  "Publish the change the bar showed as `rev`: under the worktree lock, unless a turn on the
   session runs, bring the worktree onto main if a landing left it behind, then seal `rev` and land
   it through the landing verb, refreshing the preview once it ends unless a turn runs. Refused —
   nil, nothing sealed — while a turn on the session runs, and while a publish of any session runs,
   which the bar and the conversation then say, keeping the change for a Publish once it has ended. A change that
   is no longer `rev` by then — the agent changed it, or the rejoin moved it — is not sealed, and
   the bar is redrawn to show what it is now. Every Publish that starts no landing says why in the
   bar, and in the conversation unless the chat has closed. True when it started."
  [desk rev]
  (when rev
    (cond
      (busy? desk)
      (let [why "a turn of this chat runs; publish once it has ended — nothing here was touched"]
        (when (settle! desk {:refused why})
          (chat/note! (:chat desk) (str "Not published: " why "."))
          (changed! desk))
        nil)

      (not (claim-publish! desk))
      (let [why (str "another chat's change is being published; publish this one once that has "
                     "ended — nothing here was touched")]
        (when (settle! desk {:refused why})
          (chat/note! (:chat desk) (str "Not published: " why "."))
          (changed! desk))
        nil)

      :else
      (do
        (future
          (acquire! desk)
          (let [{:keys [project session] c :chat} desk
                unsealed (atom nil)
                ;; Every way this starts no landing says why, in the bar and — while the chat is
                ;; still open to read it — in the conversation.
                sealed (try (cond
                              (not (open? desk))
                              (do (reset! unsealed "the chat was closed before its change was sealed")
                                  nil)
                              (busy? desk)
                              (do (reset! unsealed (str "a turn started before the change was sealed; "
                                                        "nothing was pushed"))
                                  (chat/note! c (str "Not published: " @unsealed "."))
                                  nil)
                              :else
                              (do (onto-main! desk)
                                  (or (change/seal! project session rev)
                                      (do (reset! unsealed
                                                  (str "the change could not be sealed: it is no longer "
                                                       "the one Publish was pressed on, it does not sit on "
                                                       "main, or it holds conflicts or nothing to land; "
                                                       "nothing was pushed, and every edit is still in "
                                                       "the worktree"))
                                          (chat/note! c (str "Not published: " @unsealed "."))
                                          nil))))
                            (catch Exception e
                              (reset! unsealed (str "the change could not be sealed: " (ex-message e)))
                              (chat/note-error! c (str "Not published: " @unsealed "."))
                              nil))]
            (if sealed
              (do (set-state! desk {:running? true :sealed sealed})
                  (changed! desk)
                  (land! desk sealed))
              (do (swap! publishing update (k-of desk)
                         #(cond-> {:refused @unsealed} (:sealed %) (assoc :sealed (:sealed %))))
                  (release-worktree! desk)
                  (changed! desk)))))
        true))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  revert!
  "Throw the session's unlanded change away, unless a turn or a publish of it runs, then refresh
   the session's preview unless a turn runs. True when it was thrown away."
  [{:keys [project session] c :chat :as desk}]
  (when (guard desk
               #(when-not (or (busy? desk) (:running? (state-of desk)))
                  (try (change/revert! project session)
                       (settle! desk {:reverted? true})
                       (chat/note! c "The person threw away every unlanded edit; the worktree is on main.")
                       (catch Exception e
                         (settle! desk {:refused (str "the edits could not be thrown away: " (ex-message e))})))
                  true))
    (after-change! desk)
    true))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  outcome-refs
  "How the session's last landing run went, read now from its newest kept output and worded as the
   reference a send carries to the conversation's agent — the output's path, whether the run has
   recorded an end and its exit code, or how its Job ended where the landing recorded none, the
   commit of any push, that nobody knows whether it pushed where nobody does (`:unknown?`,
   `read-outcome`), and every refusal block; empty when the session keeps no output."
  [desk]
  (if-let [{:keys [exit pushed blocks log upgrade core-end unknown?]} (some-> (latest-outcome desk) with-upgrade)]
    [{:label  (str "publish · the last landing run of this chat's change "
                   (cond (and pushed (= 0 exit)) (str "landed " pushed)
                         (and pushed core-end)   (str "landed " pushed ", then recorded no exit")
                         pushed                  (str "landed " pushed ", then exited " exit)
                         unknown?                "ended, and whether it published is not known"
                         core-end                (str "did not land: " core-end)
                         exit                    (str "was refused, exit " exit)
                         :else                   "has recorded no end"))
      ;; Every refusal block, whether or not it pushed: the note and the bar leave a landed
      ;; exit-zero run's out, the agent is told what the output holds.
      :detail (str "How the last landing run of this chat's change went, read from its kept output "
                   "when this message was sent.\n"
                   "Output: " log "\n"
                   (cond core-end (str "Ended: " core-end)
                         exit     (str "Ended: exit " exit)
                         :else    "Ended: not yet — no exit is recorded") "\n"
                   (cond pushed   (str "Pushed: " pushed " is on origin's main")
                         unknown? "Pushed: not known — read origin's main before landing this change again"
                         exit     "Pushed: nothing"
                         :else    "Pushed: none recorded yet") "\n"
                   (if (seq blocks)
                     (str "Refused or left incomplete, as printed:\n\n" (blocks-text blocks))
                     "Refusals: none printed")
                   (when upgrade
                     (str "\nThe services were not put onto it: " (:words upgrade)
                          "\nThat upgrade's output: " (:log upgrade))))}]
    []))

(defn ^{:malli/schema [:=> [:cat :map]
                       [:map [:publishing [:map [:outcome {:optional true}
                                                 [:map [:log :string] [:exit {:optional true} :int]
                                                  [:pushed {:optional true} :string]
                                                  [:upgrade {:optional true}
                                                   [:map {:closed true} [:words :string] [:log :string]]]
                                                  [:blocks [:vector [:vector :string]]]]]]]]]}
  bar
  "What the session's change bar renders — `{:change :publishing}`, see
   `nido.ui.components.chat/change-bar`: its unlanded change (only what the worktree holds above a
   sealed revision while one is held), how its last publish went, the change a held seal lands,
   and the latest landing as Control reports it at this read — asked each time, because the
   daemon restarting onto a landing is what erases this process's state, and the record is what
   survives it. A worktree that cannot be read — there is none yet, or jj refuses — shows no
   change and says why under `:unreadable`."
  [{:keys [project session] :as desk}]
  (watch! desk)
  (let [{:keys [sealed] :as p} (state-of desk)
        [change unreadable] (try [(change/pending project session sealed) nil]
                                 (catch Exception e [nil (or (ex-message e) (str e))]))]
    (cond-> {:change     change
             :publishing (cond-> (assoc (dissoc p :sealed) :restart (control/latest-landing))
                           ;; Read from the kept output at every read, so a dashboard that
                           ;; restarted since the landing ran shows it as the one that ran it did.
                           true (into (when-let [o (latest-outcome desk)] {:outcome (with-upgrade o)}))
                           ;; As long as the sealed revision is held — after it lands too, until
                           ;; the worktree rejoins.
                           sealed (assoc :landing (try (change/landing project session sealed)
                                                       (catch Exception _ nil))))}
      unreadable (assoc :unreadable unreadable))))
