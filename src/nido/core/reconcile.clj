(ns nido.core.reconcile
  "What nido knows about things it does not own, and how it asks.

   An observation is acted on only within the pass that made it, and one whose observing failed is
   Unavailable: made again, never read as absent or empty, nor as the last value seen
   [observations-expire].

   The reaper (`reap!`) ends by owner: a Job whose Launcher is gone, the Enclosure of a Job that
   has ended, a Session's service Jobs — each ended with its Enclosure once a down of its
   Session is committed, and failed once its process is gone while the Session is up — and a
   Session's chat Enclosure once a down of its Session is committed — and then removes what an
   ended workstream or UnitOfWork held on disk, its units' sessions, through a removal port the
   composition root supplies. It reaches
   processes only through the Enclosure port and platform-launch, whose bounded call is every
   command it makes.

   A reconciler converges on events and resyncs at most once a `:resync-ms` (default the policy's [:reaper :resync-ms]),
   so a fact an event delivers is never polled for. Idle, its thread blocks."
  (:require [clojure.string]
            [nido.core.domain :as d]
            [nido.core.landing :as landing]
            [nido.core.policy :as policy]
            [nido.core.provision :as provision]
            [nido.core.turn :as turn]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.enclosure.container :as container]
            [nido.platform.heartbeat :as heartbeat]
            [nido.platform.launch :as launch])
  (:import [java.lang ProcessHandle]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

;; ── the reaper ───────────────────────────────────────────────────────────────

(def ^:private host-name
  (delay (or (System/getenv "HOSTNAME")
             (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ nil))
             "localhost")))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :int]]} proc-start-ms
  "When process `pid` started, read from what `/proc/stat`'s btime, `/proc/<pid>/stat`'s
   starttime and CLK_TCK print as `out` (\"<btime> <starttime> <ticks>\"), epoch ms; nil where
   `out` names no such process. Pure."
  [out]
  (let [[b st tck] (keep parse-long (clojure.string/split (clojure.string/trim (str out)) #"\s+"))]
    (when (and b st tck (pos? tck))
      (+ (* 1000 b) (quot (* 1000 st) tck)))))

(defn- pid-running-in?
  "Whether process `pid`, started at `since` (epoch ms), or at tick `ticks` of the kernel's clock where
   that is known, still runs in container `host`, which the runtime
   says runs: asked of the container itself, through the runtime's exec — false where no such
   process is there, or one started again under its pid; nil where the runtime does not answer."
  [host pid since ticks]
  (let [r (launch/call! (container/own-exec
                         :asks (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker") (str host)
                         ["sh" "-c"
                         (str "[ -r /proc/" (long pid) "/stat ] || exit 3; "
                              "echo $(awk '/^btime/{print $2}' /proc/stat)"
                              " $(sed 's/.*) //' /proc/" (long pid) "/stat | cut -d' ' -f20)"
                              " $(getconf CLK_TCK)")] {:timeout-ms 30000})
                        {:timeout-ms 30000})]
    (cond
      (= 3 (:exit r)) false
      (not= 0 (:exit r)) nil
      :else (let [st (proc-start-ms (:out r))]
              (cond (nil? st) nil
                    ticks (= ticks (second (keep parse-long (clojure.string/split (clojure.string/trim (str (:out r))) #"\s+"))))
                    (or (nil? since) (zero? (long since))) true
                    :else (< (Math/abs (- (long st) (long since))) 3000))))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :boolean]]} launcher-alive?
  "Whether Launcher `l` ({:host :pid :process-started :start-ticks}) still runs: on this host, its pid
   live and started when it recorded — told by the kernel's ticks where it recorded them, which a
   step of the wall clock does not move, else by the wall clock; nil for a Launcher on another host,
   which this host cannot tell — but in nido's runtime, where every process of the clutch runs in a container whose hostname names
   it, false where the runtime says that container is gone, stopped or started again since the
   Launcher started (`nido.platform.enclosure.container/host-running?`), and where that container
   runs on, false where its own /proc holds no such process started then (`pid-running-in?`)."
  [{:keys [host pid process-started start-ticks]}]
  (if (not= host @host-name)
    (when (and (container/runtime?) (not (container/delegated?)))
      (let [h (container/host-running? launch/call! (str host) (when-not start-ticks process-started))]
        ;; a container that runs on — a role's, a session's — can hold the Launcher or not: only
        ;; it can tell, so it is asked
        (if (nil? h) (pid-running-in? host pid process-started start-ticks) h)))
    (boolean
     (when-let [h (.orElse (ProcessHandle/of pid) nil)]
       (and (.isAlive ^ProcessHandle h)
            (if-let [now (when start-ticks (launch/start-ticks pid))]
              (= now start-ticks)
              (let [st (some-> (.. ^ProcessHandle h info startInstant (orElse nil)) .toEpochMilli)]
                (or (nil? st) (zero? (long (or process-started 0)))
                    (< (Math/abs (- (long st) (long process-started))) 2000)))))))))

(def ^:private ended-statuses d/job-ended-statuses)

(defn- launch-id
  "The launch id a Job's Attempt is started under — its stream and its Job, as the executor and
   the job-client name every Job they start — which is how its run directory, and what its
   launcher and wrapper kept there, is found again."
  [stream job]
  (str stream "/" job))

(defn- launcher-gone
  "[enclosure-id command kept-usage] for every Job of `states` whose current Attempt is recorded
   as bound to a Launcher `alive?` answers is gone, whose end the core still awaits: the Enclosure
   its Attempt was recorded in; the command failing that Attempt, keyed as its executor would have
   reported it, so whichever lands first is the one, and classified on what `kept` (launch's
   kept-record) reads of its run directory as its executor classifies one it watched end
   [a-refused-run-is-resource-exhausted], its actions unknown, since nothing watched it to its end
   [effects-recorded-before-attempted-unknown-on-recovery] — but for a landing step, which the queue
   tries again; and the usage its launcher kept of it while it lived. A Job whose Attempt `adopt`
   takes back — it ran apart from its Launcher, and this process awaits it now — is none of them."
  [states alive? kept now adopt]
  (for [[ws st] states
        t (vals (:jobs st))
        :let [{:keys [bound attempt enclosure]} (:launch t)]
        :when (and (d/attempt-awaited? t) (d/attempt-recorded? t) (:launcher bound)
                   (false? (alive? (:launcher bound)))
                   ;; one that outlived its Launcher and is awaited here now is no longer gone
                   (not (try (adopt ws t) (catch Throwable _ false))))
        :let [k (try (kept (launch-id ws (:id t)) attempt) (catch Throwable _ nil))]]
    [enclosure
     {:key (str "outcome/" ws "/" (:id t) "/" attempt) :ws ws
      :command (merge {:command :record-outcome :job (:id t) :attempt attempt}
                      (turn/classify-exhaustion (turn/launcher-gone-outcome t)
                                                (:stderr k) (:forks-refused k) now))}
     (not-empty (:usage k))]))

(defn- opener-gone
  "The command cancelling every client Job of `states` whose opener `alive?` answers is gone while
   no Attempt of it is recorded — Pending, Starved, or admitted with nothing yet started — keyed
   as its opener would have ended it, so whichever lands first is the one. Nothing of such a Job
   runs: its process starts only once its Attempt's record is committed."
  [states alive?]
  (for [[ws st] states
        t (vals (:jobs st))
        :when (and (:opener t) (= :running (:status t)) (not (d/attempt-recorded? t))
                   (false? (alive? (:opener t))))]
    {:key (str "outcome/" ws "/" (:id t) "/" (:attempt t)) :ws ws
     :command {:command :record-outcome :job (:id t) :attempt (:attempt t) :outcome :cancelled
               :detail {:reason :opener-gone}}}))

(defonce ^:private unread-exits
  ;; [stream-key job-id] of each running service Job whose exit could not be read and was said so in
  ;; the log. It decides nothing but whether the line is written again.
  (atom #{}))

(defn- tell-unread-exit!
  "Write that the exit of service Job `t` of stream `k` cannot be read, for `e`: once per Job for as
   long as this process runs, since nothing else shows a Job left open on it."
  [k t ^Throwable e]
  (let [[before] (swap-vals! unread-exits conj [k (:id t)])]
    (when-not (contains? before [k (:id t)])
      (binding [*out* *err*]
        (println "nido-reaper - the exit of" (str (symbol (:type t))) (str "(" k ", job " (:id t) ")")
                 "cannot be read:" (or (ex-message e) (str e))
                 "- it stays open until it can be, or its session goes down")
        (flush)))))

(defonce ^:private retained
  ;; enclosure-id -> the last usage a pass sampled of it: what a service's Enclosure measured
  ;; while it lived, kept for the outcome of one whose process is gone by the time it is read.
  (atom {}))

(def ^:private level-usage
  "Usage figures that are levels, of which the largest sampled stands: every other is cumulative
   and its latest sample is the whole."
  #{:mem-peak :mem-bytes :cpu-pct})

(defn- retain!
  "Keep `usage`, sampled now of Enclosure `id`, merged with what was kept of it; answers the merge."
  [id usage]
  (get (swap! retained update id
              (fn [was]
                (reduce-kv (fn [m k v]
                             (let [u (get-in m [k :value]) w (:value v)]
                               (assoc m k (if (and (level-usage k) (int? u) (int? w) (> u w))
                                            (get m k) v))))
                           (or was {}) usage)))
       id))

(defn- metered-command
  "`envelope`'s outcome carrying Enclosure `id`'s meter: sampled now through `sample` where it
   answers, merged with what earlier passes kept of it [every-attempt-is-metered]."
  [envelope sample id]
  (if-not id
    envelope
    (let [now   (try (:usage (sample id)) (catch Throwable _ nil))
          usage (if (seq now) (retain! id now) (get @retained id))]
      (swap! retained dissoc id)
      (assoc-in envelope [:command :measured] (cond-> {:tokens {}} (seq usage) (assoc :usage usage))))))

(defn- enclosure-owners
  "{enclosure-id job} for every Enclosure an Attempt's record in `states` names — the Job, its
   Owner, as committed."
  [states]
  (into {}
        (for [[_ st] states
              t (vals (:jobs st))
              id (distinct (concat (keep :enclosure (get-in t [:machine :attempts]))
                                   (some-> (get-in t [:launch :enclosure]) vector)))]
          [id t])))

(defn- owner-ended?
  "Whether Job `t`, an Enclosure's Owner, has ended: terminal, and no end of an Attempt of it still
   awaited."
  [t]
  (and (contains? ended-statuses (:status t)) (not (d/attempt-awaited? t))))

(defn- service-job?
  "Whether `t` is a session service's Job — owned by its Session — whose Attempt's record is
   committed and whose end the core still awaits."
  [t]
  (and (= :session (get-in t [:owner :kind])) (= :running (:status t))
       (d/attempt-recorded? t) (string? (get-in t [:launch :bound :session]))))

(defn- service-jobs
  "[stream-key job down?] for every service Job of `states` (`service-job?`): down? when a down
   of its Session was committed at or after the Job was opened [service-launch-unawaited]."
  [states]
  (for [[k st] states
        :when (:session-stream st)
        t (sort-by :id (vals (:jobs st)))
        :when (service-job? t)
        :let [opened (get-in t [:machine :opened-at])
              down   (:down-at st)]]
    [k t (boolean (and down opened (>= down opened)))]))

(defn- unstarted-service-jobs
  "The command cancelling every service Job of `states` — a session-owned Job of a :service/
   type — whose Attempt was never recorded, once a down of its Session is committed at or after
   it was opened: its starter died between opening it and recording its Attempt, so no process of
   it ever ran and nothing else ends it [one-terminal-row]. Keyed as its starter would have ended
   it, so whichever lands first is the one."
  [states]
  (for [[k st] states
        :when (:session-stream st)
        t (sort-by :id (vals (:jobs st)))
        :let [opened (get-in t [:machine :opened-at])
              down   (:down-at st)]
        :when (and (= :session (get-in t [:owner :kind])) (= :running (:status t))
                   (= "service" (some-> (:type t) namespace))
                   (not (d/attempt-recorded? t))
                   down opened (>= down opened))]
    {:key (str "outcome/" k "/" (:id t) "/" (:attempt t)) :ws k
     :command {:command :record-outcome :job (:id t) :attempt (:attempt t) :outcome :cancelled
               :detail {:reason :session-down}}}))

(defn- service-outcome
  "The command recording service Job `t` of stream `k` ended as `outcome`, keyed as its starter
   would have, with the exit its process was seen to end with where one is known. Its meter is
   attached by `metered-command`."
  [k t outcome detail exit]
  (let [n (get-in t [:launch :attempt])]
    {:key (str "outcome/" k "/" (:id t) "/" n) :ws k
     :command (cond-> {:command :record-outcome :job (:id t) :attempt n :outcome outcome :detail detail}
                exit (assoc :exit exit))}))

(defonce ^:private chats-settled
  ;; The id of every chat Enclosure no reading lists that a pass of this process found ended
  ;; after its Session's down, so it is read no more.
  (atom #{}))
(defn- downed-chat-enclosures
  "The id of every chat Enclosure a Session of `states` opened before a down of it was committed."
  [states]
  (for [[_ st] states
        :when (:session-stream st)
        :let [down (:down-at st)]
        :when down
        {:keys [enclosure at]} (:chat-enclosures st)
        :when (<= at down)]
    (:id enclosure)))

(defn- job-enclosures
  "The id of every Enclosure an Attempt of a Job of stream state `st` was recorded in."
  [st]
  (for [t (vals (:jobs st))
        id (concat (keep :enclosure (get-in t [:machine :attempts]))
                   (some-> (get-in t [:launch :enclosure]) vector))]
    id))

(defn- session-hold
  "What Session `sk` of `states` — the one a unit's session runs on — still holds of that session:
   :unresolved when no Session is named for it — an :up from before Sessions were recorded on it,
   or one that never came up — since an unknown Session is never read as holding nothing; :clear
   when it is no Session this store holds, or one no service Job and no chat Enclosure was ever
   opened on, or a down of it is committed since its last Job or chat
   Enclosure was opened, each of its Jobs has ended and no Enclosure of them or of its chat is
   `still-live`; :owes-down when no such down is committed; else :running, its Enclosures not yet
   confirmed ended [owner-ends-state-ends] [reap-converges]."
  [states sk still-live]
  (let [st (get states sk)]
    (cond
      (nil? sk) :unresolved
      (not (:session-stream st)) :clear
      ;; a Session that only records which sessions it carries holds nothing for the reaper to end
      ;; first: what runs of the session is its own container's, and the removal, the session verb's
      ;; destroy, commits the down itself and stops that container before it takes anything
      (and (empty? (:jobs st)) (empty? (:chat-enclosures st))) :clear
      :else
      (let [down   (:down-at st)
            latest (reduce max 0 (concat (keep #(get-in % [:machine :opened-at]) (vals (:jobs st)))
                                         (keep :at (:chat-enclosures st))))]
        (cond (not (and down (>= down latest))) :owes-down
              (and (every? owner-ended? (vals (:jobs st)))
                   (not-any? still-live (concat (job-enclosures st)
                                                (keep #(get-in % [:enclosure :id]) (:chat-enclosures st)))))
              :clear
              :else :running)))))

(defn- ended-owner-units
  "{stream-key [unit ...]} for every stream of `states` whose Owner has ended — a workstream
   closed or discarded, a UnitOfWork over — and owes a unit's session its removal (`d/sessions-owed`
   wanting :destroyed), once every Job of it has ended and no Enclosure an Attempt of it was
   recorded in is `still-live`. A unit an attempt is still being made at (`in-flight?`, of
   [stream-key unit]) waits for it."
  [states still-live in-flight?]
  (into {}
        (for [[k st] states
              :let [units (keep #(when (and (= :destroyed (:want %)) (not (in-flight? [k (:unit %)])))
                                   (:unit %))
                                (d/sessions-owed st))]
              :when (and (seq units)
                         (every? owner-ended? (vals (:jobs st)))
                         (not-any? still-live (job-enclosures st)))]
          [k (vec (sort units))])))

(defn- carries-only-others?
  "Whether the Session unit `unit` of stream `k` of `states` ran its session on carries sessions and
   none of them is that one, by its worktree or its name — a start that failed recorded no worktree.
   It says whose what the Session holds is, not that the
   unit's session is down: a registry entry lost, or a session never recorded, reads the same.
   False where the Session is unknown, or records nobody it carries."
  [states k unit]
  (let [u (get-in states [k :units unit])
        {:keys [runtime cwd]} (:session u)
        members (:members (get states runtime))]
    (boolean (and runtime (seq members)
                  (not (contains? members (provision/unit-session-name u)))
                  (not-any? #(and cwd (= (str cwd) (:worktree %))) (vals members))))))

(defn- removable-units
  "{stream-key [unit ...]} of `ended-owner-units` whose session's Session — the one it runs on, as
   its :up or its down recorded it — holds nothing still: :clear by `session-hold`, or, where `left?` says so of
   [stream-key unit], nothing of that session. `still-live` is true of
   the ids the pass's reading found live, less those it confirmed ended [owner-ends-state-ends]."
  [states still-live in-flight? left?]
  (into {}
        (for [[k units] (ended-owner-units states still-live in-flight?)
              :let [units (filterv #(or (left? [k %])
                                        (= :clear (session-hold states
                                                                (get-in states [k :units % :session :runtime])
                                                                still-live)))
                                   units)]
              :when (seq units)]
          [k units])))

(defn- sessions-owing-a-down
  "[stream-key unit] for every unit of `ended-owner-units` whose Session owes a down before it is
   removed, or is not yet known (`session-hold` :owes-down or :unresolved): bringing it down names
   it."
  [states still-live in-flight?]
  (for [[k units] (ended-owner-units states still-live in-flight?)
        unit units
        :when (#{:owes-down :unresolved}
               (session-hold states (get-in states [k :units unit :session :runtime]) still-live))]
    [k unit]))

(defn- until-answered
  "Call `f` until `answered?` holds of what it answers, waiting `retry-ms` between calls, while
   `stop?` does not hold; its answer, or nil when stopped first."
  [f answered? retry-ms stop?]
  (loop []
    (let [r (f)]
      (cond (answered? r) r
            (stop?)       nil
            :else         (do (Thread/sleep (long retry-ms)) (recur))))))

(defn- saying-why
  "`f`, a reading `until-answered` makes again until it answers, printing on stderr what it waits on
   each time an Unavailable's :why is not the one said last: a core whose first pass waits on a
   runtime that refuses it serves nothing meanwhile, and its log is the only place that shows."
  [f what]
  (let [said (atom nil)]
    (fn []
      (let [{:keys [unavailable why] :as r} (f)]
        (when (and unavailable (not= why @said))
          (reset! said why)
          (binding [*out* *err*]
            (println (str "nido-reaper - waiting on " what ", asked again until it answers: " why))))
        r))))

(defn- retired-id?
  "Whether `e` is the refusal of an Enclosure id no driver of this process made: one a retired
   driver made — a store kept from before the runtime holds `nido-run-…` scopes and process
   groups."
  [e]
  (let [d (ex-data e)]
    (and (contains? d :enclosure) (not (contains? d :reason))
         (some-> (ex-message e) (clojure.string/starts-with? "No Enclosure driver made the id")))))

(defn ^{:malli/schema [:=> [:cat ifn? :any] ifn?]} gone-when-retired
  "`f`, a port call over one Enclosure id, answering `gone` for an id a retired driver made
   (`retired-id?`): nothing of it runs where no driver of this process can reach it, so it is read
   as ended and empty, and the Job recorded in it is settled as lost — never a throw that stops
   the pass, and with it the core's start."
  [f gone]
  (fn [id] (try (f id) (catch clojure.lang.ExceptionInfo e (if (retired-id? e) gone (throw e))))))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} reap!
  "One reaper pass over committed state. Options:
     :states    (fn []) -> {stream-key state}, as last committed
     :submit    (fn [envelope]) a command to the writer
     :alive?    (fn [launcher]) -> true, false, or nil where it cannot tell (`launcher-alive?`)
     :members   (fn [enclosure-id]) -> the Enclosure port's `members` reading of one Enclosure
                (default, through platform-launch's `call!`): what decides whether a listed-live
                service's Enclosure still holds its process
     :live      (fn []) -> the Enclosure port's `live` reading (default, through platform-launch's
                bounded call)
     :end!      (fn [enclosure-id]) -> the port's Ended (default likewise)
     :sample    (fn [enclosure-id]) -> the port's usage reading (default likewise)
     :retry-ms  how long to wait before making again a reading or an end not answered (default the policy's [:reaper :retry-ms])
     :stop?     (fn []) -> whether the reaper is stopping, which alone cuts a pass short
     :adopt     (fn [stream job]) -> whether this process now awaits Job map `job`'s current Attempt,
                whose Launcher is gone, because it ran apart from it (core-turn's `adopt!`); a Job it
                takes back is not failed. Default: none is
     :exited    (fn []) -> the Enclosure port's `exited` reading (default through platform-launch's
                bounded call): the Enclosures kept past their end, each removed (`:remove`, default
                the port's `remove!`) once its Job has ended or moved past the Attempt it ran
     :exit-of   (fn [stream job attempt]) -> how a service Attempt's process ended, platform-launch's
                Exit (default: `launch/exit-of` of its run directory)
     :kept      (fn [launch-id attempt]) -> what an Attempt's launcher and wrapper kept of it,
                platform-launch's KeptRecord (default `launch/kept-record`)
     :now       (fn []) -> epoch ms (default the wall clock)
     :start-grace-ms how long after its record a service Attempt with no member and no exit
                written is taken as still starting rather than gone (default the policy's
                [:reaper :start-grace-ms])
     :control   the provisioner's control ({:in-flight :attempt :attempt!}, see
                nido.core.provision/start): the attempts being made and what failed (default an
                empty one of its own)
     :remove!   (fn [attempt]) -> the keyed command recording that removal attempt's outcome: the
                removal port, which removes a unit's session — its worktree, state directory and
                database clone — as attempt `{:ws :unit :attempt :want :project :cwd}` names it,
                and is idempotent; core-provision's `remover` is the one the composition root
                supplies. Absent, a pass removes nothing
     :stop!     (fn [{:ws :unit :project :cwd}]) -> {:stopped :session}: whether the unit's session
                was brought down — its Session's down committed and its services stopped — before
                its removal, and the Session the verb names for it; core-provision's `stopper` is
                the one the composition root supplies. Absent, a session no Session is named for is
                never removed
   It cancels every client Job whose opener no longer runs while no Attempt of it is recorded,
   and ends every Job whose current Attempt is bound to a Launcher that no longer runs, failed —
   :resource-exhausted where what its run directory kept shows the host refused it, and carrying
   the usage kept there where no pass sampled its Enclosure — committed only once the reading has
   answered and that Attempt's Enclosure, listed live or not, is confirmed ended by `end!` — and
   every live Enclosure an Attempt's record names whose Job has ended, through the driver. A
   reading answered Unavailable, or an end not confirmed, is made again within the pass, never read
   as an empty Enclosure or an ended one, and the pass returns only once each has answered. An
   Enclosure no record of this store names is another's — another clutch's on this machine — and
   left alone.

   A session service's Job is ended from committed state [service-launch-unawaited]: once a down
   of its Session is committed since it was opened, its Enclosure is ended, whatever it still
   holds, and only once that end is confirmed is the Job committed :succeeded; while no such down
   is committed, a reading of its Enclosure's members that answers none — read until it answers,
   whether or not the driver lists the Enclosure live — commits it :failed, its
   Attempt carrying the exit `exit-of` reads, or none where the process went without one; an exit
   that could not be read decides nothing, is told in the log once per Job, and is read again by
   the next pass. One whose
   Attempt was never recorded started nothing, and is cancelled once such a down is committed.
   A Session's chat Enclosure opened before a down of its Session is ended the same way — one the
   reading does not list read by its members, and settled for this process once none is left —
   and nothing is committed of its end.

   Last, a workstream closed or discarded, or a UnitOfWork over, has each of its units' sessions
   removed through `:remove!` once every Job of it has ended and every Enclosure its Attempts were
   recorded in is confirmed not live by this pass, and the Session the session came up on is down
   with every Enclosure it holds — its service Jobs' and its chat's — confirmed ended, a service's
   by an end this pass made and had answered, since a listing can miss one
   [owner-ends-state-ends] — or the session was answered stopped in this pass and that Session
   carries only others, whose those Enclosures then are, and none is ended: a Session not down, or not yet named — the verb then names it, and it
   is recorded on the unit — is brought down through `:stop!`, and its
   Enclosures, ended by the passes that then find its down, are waited on before the removal; the removal is an
   attempt control keeps (one at a time per unit, shared with the provisioner), and its outcome
   is posted when it adds something (`nido.core.provision/settle`): a removal done is owed nothing
   again, one a kill cut short is owed still and made again, and one that failed is made again
   after the policy's backoff."
  [{:keys [states submit alive? live members end! sample retry-ms stop? exit-of kept now start-grace-ms remove! stop! control
           adopt exited remove]
    :or {alive? launcher-alive? kept launch/kept-record retry-ms (policy/of [:reaper :retry-ms])
         adopt (constantly false)
         stop? (constantly false) now #(System/currentTimeMillis)
         start-grace-ms (policy/of [:reaper :start-grace-ms])}}]
  (let [live    (or live #(enclosure/live launch/call!))
        control (or control {:in-flight (atom #{}) :attempt (constantly nil) :attempt! (fn [_ _ _])})
        {:keys [attempt attempt!]} control
        in-flight? #(contains? @(:in-flight control) %)
        ended   (atom #{})
        end!    (let [end! (gone-when-retired (or end! #(enclosure/end! launch/call! %)) {:ended true :retired true})]
                  (fn [id] (let [r (end! id)] (when (true? (:ended r)) (swap! ended conj id)) r)))
        sample  (gone-when-retired (or sample #(enclosure/sample launch/call! %)) {:usage {}})
        members (gone-when-retired (or members #(enclosure/members launch/call! %)) {:members []})
        exit-of (or exit-of (fn [k job n] (launch/exit-of (str "attempt:" n ":" (launch-id k job)))))
        await!  (fn [p] (when (instance? clojure.lang.IDeref p) (deref p 60000 nil)))
        ended!  (fn [id] (until-answered #(end! id) #(true? (:ended %)) retry-ms stop?))
        read!   (fn [id] (until-answered #(members id) #(not (:unavailable %)) retry-ms stop?))
        sts     (states)]
    (when-let [reading (until-answered (saying-why live "the reading of the live Enclosures")
                                       #(not (:unavailable %)) retry-ms stop?)]
      ;; A Job whose Launcher is gone is failed only once the reading has answered and its
      ;; Enclosure is confirmed ended [reap-converges]: never committed terminal while its processes
      ;; may still run. Ended whether listed or not: the listing is older than the word that the
      ;; Launcher is gone, and misses one started between the two; ending one that is gone answers
      ;; it ended. Each answered before the Enclosures are ended by owner.
      ;; Its meter is what this pass sampled before ending it, else — its process gone before
      ;; any pass sampled it — the usage its launcher kept [every-attempt-is-metered].
      (doseq [[enc envelope kept-usage] (launcher-gone sts alive? kept (now) adopt)
              :when (until-answered #(do (when (and (contains? (:live reading) enc) (not (contains? @retained enc)))
                                           (some->> (try (:usage (sample enc)) (catch Throwable _ nil))
                                                    not-empty (retain! enc)))
                                         (end! enc))
                                    #(true? (:ended %)) retry-ms stop?)]
        (await! (submit (metered-command envelope
                                         (fn [id] (when-not (contains? @retained id) {:usage kept-usage}))
                                         enc))))
      ;; A client Job whose opener is gone before any Attempt of it was recorded started nothing,
      ;; so it is cancelled at once, never left Pending in the dispatcher's queue.
      (doseq [envelope (opener-gone (states) alive?)]
        (await! (submit envelope)))
      ;; Read again, after the reading: what this pass failed has ended, and a Job that started
      ;; while the Enclosures were read is named by its record.
      (let [owners (enclosure-owners (states))]
        (doseq [id (sort (:live reading))
                :let [t (get owners id)]
                :when (and t (owner-ended? t))]
          (ended! id)))
      ;; A Job that has closed is forgotten, so what was told does not grow.
      (let [open (into #{} (map (fn [[k t]] [k (:id t)])) (service-jobs (states)))]
        (swap! unread-exits #(into #{} (filter open) %)))
      ;; Every Enclosure kept past its end — a Job's stopped container, kept for its exit — whose
      ;; Job has ended or moved on to a later Attempt: its outcome is recorded, so it goes. One no
      ;; record names is left alone, as every other reading here leaves it.
      (let [exited (or exited #(enclosure/exited launch/call!))
            remove (gone-when-retired (or remove #(enclosure/remove! launch/call! %)) nil)
            kept   (try (exited) (catch Throwable _ nil))
            owners (enclosure-owners (states))]
        (doseq [id (sort (:exited kept))
                :let [t (get owners id)]
                :when (and t (or (owner-ended? t) (not= id (get-in t [:launch :enclosure]))))]
          (try (remove id) (catch Throwable _ nil))))
      ;; A Session's service Jobs, from the same reading.
      (doseq [[k t down?] (service-jobs (states))
              :let [enc   (get-in t [:launch :enclosure])
                    n     (get-in t [:launch :attempt])
                    ;; Neither listed live nor absent from the listing decides: a driver may list
                    ;; a unit that holds no process (an active, empty slice), or miss one a
                    ;; listing raced. Its members decide, read through the port until they answer
                    ;; [reap-converges]; nil only when this pass is stopped first.
                    listed? (contains? (:live reading) enc)
                    held  (if down?
                            {:members []}
                            (read! enc))
                    live? (boolean (seq (:members held)))]
              :when held]
        ;; What a live service's Enclosure uses is kept each pass, so its outcome carries it even
        ;; once its process is gone [every-attempt-is-metered].
        (when (and live? (not down?))
          (some->> (try (:usage (sample enc)) (catch Throwable _ nil)) not-empty (retain! enc)))
        (cond
          down?
          (do (when listed? (some->> (try (:usage (sample enc)) (catch Throwable _ nil)) not-empty (retain! enc)))
              ;; Ended whether listed or not: a listing can miss one it raced, and ending one
              ;; that holds nothing answers it ended.
              (when (ended! enc)
                (await! (submit (metered-command (service-outcome k t :completed {:reason :session-down} nil)
                                                 (constantly nil) enc)))))

          (not live?)
          ;; An exit that could not be read is no evidence that none was kept, nor that the wrapper
          ;; is gone: nothing is committed on it, and the next pass reads again.
          (let [exit (try (exit-of k (:id t) n) (catch Throwable e (tell-unread-exit! k t e) nil))
                code (:exit exit)]
            (when (or (int? code)
                      (and (:unrecorded exit)
                           (> (- (now) (or (get-in t [:launch :at]) 0)) start-grace-ms)))
              (await! (submit (metered-command
                               (service-outcome k t :failed {:reason :service-exited}
                                                (if (int? code) {:code code} {:unrecorded true}))
                               sample enc)))))))
      (doseq [envelope (unstarted-service-jobs (states))]
        (await! (submit envelope)))
      ;; A Session's chat Enclosures, from the same reading: each one opened before a down of its
      ;; Session is ended [session-enclosure]. Nothing is committed of a chat, which is no Job: its
      ;; meter is its Session's row, folded at the down.
      ;; One the reading does not list — a chat in a container that runs on past it, which no
      ;; listing names — is read by its members until one reading finds none, once per process:
      ;; nothing starts in it after its Session's down, which records no chat Enclosure.
      (doseq [id (downed-chat-enclosures (states))
              :when (not (contains? @chats-settled id))]
        (if (contains? (:live reading) id)
          (ended! id)
          ;; A reading that threw found nothing out: it is asked again, as one that said so is.
          (let [held (until-answered (saying-why #(try (members id)
                                                       (catch Throwable t
                                                         {:unavailable true :why (or (ex-message t) (str (class t)))}))
                                                 (str "the members of the chat " id))
                                     #(not (:unavailable %)) retry-ms stop?)]
            (when (and held (or (empty? (:members held))
                                (true? (:ended (ended! id)))))
              (swap! chats-settled conj id)))))
      ;; An ended Owner's sessions, once nothing of it runs: what this pass did not confirm ended
      ;; still holds them [owner-ends-state-ends] [reap-converges].
      (when remove!
        (let [still-live #(and (not (contains? @ended %))
                               (contains? (:live reading) %))
              ;; The units whose session the verb answered stopped in this pass.
              stopped (atom #{})
              ;; Whether that session is down while another stays up on its Session, whose down is then
              ;; committed as that one stops: what the Session holds is the other's, and none of it is
              ;; ended here. Only a stop that answered says it is down, never whom the Session carries.
              left? (fn [[k unit :as u]] (and (contains? @stopped u) (carries-only-others? (states) k unit)))
              ;; Whether each service Enclosure of the Session unit `unit` of `k` runs on is
              ;; confirmed ended. A service that failed was committed so without ending its
              ;; Enclosure, and one no listing shows may have been missed by it: each is ended here,
              ;; which answers so for one that holds nothing.
              services-ended? (fn [k unit]
                                (let [sts (states)
                                      sk  (get-in sts [k :units unit :session :runtime])]
                                  (every? #(or (contains? @ended %) (ended! %))
                                          (distinct (job-enclosures (get sts sk))))))]
          ;; A session whose Session is still up is brought down first: its down committed, the
          ;; passes after it end what that Session holds, and only then is it removed.
          ;; One no Session is named for is brought down the same way, and the Session the verb
          ;; names is recorded on it before anything rests on it.
          (when stop!
            (doseq [[k unit] (sessions-owing-a-down (states) still-live in-flight?)
                    :let [st (get (states) k)
                          r  (try (stop! {:ws k :unit unit :project (get-in st [:units unit :project])
                                          :cwd (get-in st [:units unit :session :cwd])})
                                  (catch Throwable _ nil))]
                    :let [_ (when (:stopped r) (swap! stopped conj [k unit]))]
                    :when (and (:stopped r) (string? (:session r))
                               (not (get-in st [:units unit :session :runtime])))]
              (await! (submit {:key (str "reap/runtime/" k "/" unit "/" (:session r)) :ws k
                               :command {:command :record-session-runtime :unit unit
                                         :session (:session r)}}))))
          ;; Each removal is an attempt control keeps: made once at a time per unit, again only
          ;; after the policy's backoff when it failed, and posted only when that adds something.
          (doseq [[k units] (removable-units (states) still-live in-flight? left?)
                  a (d/sessions-owed (get (states) k))
                  :when (and (= :destroyed (:want a)) (some #{(:unit a)} units))
                  :let [t (now)]
                  :when (provision/claim! control [k (:unit a)])]
            (try
              (let [prior (provision/standing (attempt k (:unit a)))]
                (when (and (not (provision/backing-off? prior :destroyed t))
                           (or (left? [k (:unit a)]) (services-ended? k (:unit a))))
                  (let [a (assoc a :ws k :attempt (str (:unit a) " destroyed " t))
                        [post rec] (provision/settle (remove! a) prior :destroyed (now))
                        answer (when post (await! (submit post)))]
                    ;; kept once what was to be posted of it was decided
                    (when (or (nil? post) (provision/answered? answer))
                      (attempt! k (:unit a) rec)))))
              (finally (swap! (:in-flight control) disj [k (:unit a)])))))))
    nil))

;; ── the upgrade the landings owe ─────────────────────────────────────────────

(defn- unsettled-push
  "The hand-started landing's push over `states` that has stood unanswered longest, {:commit :at}, once
   that is longer than [:landing :settle-after-ms] at `now`: whoever made it is gone or could not
   say what main answered. Nil when there is none."
  [states now]
  (->> (for [st (vals states), [commit {:keys [at]}] (:hand-pushes st)] {:commit commit :at at})
       (filter #(>= (- now (:at %)) (policy/of [:landing :settle-after-ms])))
       (sort-by :at)
       first))

(defn- uncounted-try
  "The run `ended` ({:at :commit :words}, its commit cut short) where it was a try of the upgrade
   `states` still owe that nobody has counted: the landing it was for is unpaid, and no try was
   counted since it began. Nil otherwise."
  [ended states]
  (let [open (remove :failed? (mapcat :unpaid-landings (vals states)))]
    (when (and ended
               (some #(.startsWith ^String (:commit %) ^String (:commit ended)) open)
               (not-any? #(some-> (:tried-at %) (>= (:at ended))) open))
      ended)))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} pay-upgrade!
  "Start the upgrade the landings owe, when `landing/upgrade-due` says one is due over `:states`
   (fn []) ({ws state}) at `:now` and none runs: `:running?` (fn [owed]) whether an upgrade is under
   way, `:start!` (fn [owed]) the port starting the upgrade verb in a container of its own, which
   therefore outlives the core it restarts. What it paid, the verb submits.

   A try that ended and told nobody how it went — it never started, or its container was gone before
   the verb could say — is read from the port's `:ended` (fn []) and submitted (`:submit`) as one
   more try of the upgrade owed, with its reason, before another is started: so no reason a try did
   not start for leaves it owed without end or without a word [upgrade-tries-are-counted].

   An upgrade somebody else began (`:another?`, (fn [])) is awaited, never counted: while it runs what
   is owed is put off, so landings go on, and once it has ended what is owed is looked at again. Where
   the release that then serves holds the landing (`:served?`, (fn [owed])), it is paid without an
   upgrade of its own, one that had failed included [another-upgrade-is-awaited].

   What the release goes on from is made first, beside this core: `:prepare`, a port of the same shape
   with `:ready?` (fn [commit]) whether it stands for a commit, starts the same verb to make it alone.
   One under way is let finish, whatever lands meanwhile. Without that port nothing is made.

   A push a person's landing made and nobody answered for may owe one too: `:settle`, a port of the
   same shape, starts the same verb to read main for it alone, submitting that it landed or not
   [landed-leaves-the-upgrade-owed]. It is a port of its own, so it never withholds an upgrade."
  [{:keys [states now running? start! ended another? served? submit prepare settle]
    :or   {now #(System/currentTimeMillis) ended (constantly nil) another? (constantly false) served? (constantly false)}}]
  (let [sts    (states)
        ready? (:ready? prepare (constantly true))
        owed   (landing/upgrade-owed sts)
        ;; what no upgrade has put in: owed, or given up on and there until something puts it in
        unpaid (landing/upgrade-missing sts)
        due    (landing/upgrade-due sts (now) ready?)
        making (when prepare (landing/preparation-due sts (now) ready?))
        ;; keyed by `k`, so a core that looks again before this one is folded tells it once
        ;; — and only of what the answer can move: paid settles a landing given up on, a try does not
        tell!  (fn [k {:keys [paid?] :as command}]
                 (doseq [[ws st] sts
                         :let [commits (into [] (comp (remove #(and (not paid?) (:failed? %))) (map :commit))
                                             (:unpaid-landings st))]
                         :when (seq commits)]
                   (submit {:key (str "landing-upgrade/" k "/" ws) :ws ws
                            :command (merge {:command :answer-upgrade :commits commits :paid? false} command)})))]
    (when (and unpaid (not (running? unpaid)))
      (if (another?)
        (when due (tell! (str "behind/" (now)) {:behind? true}))
        (let [{:keys [at words]} (when owed (or (uncounted-try (ended) sts)
                                                (uncounted-try ((:ended prepare (constantly nil))) sts)))]
          (cond
            (served? unpaid) (tell! (str "served/" (now)) {:paid? true})
            at               (tell! (str "run/" at) {:tries (inc (:tries owed 0)) :words words :started-at at})
            due              (start! due)
            (and making (not ((:running? prepare) making))) ((:start! prepare) making)))))
    (when-let [push (and settle (unsettled-push sts (now)))]
      (when-not ((:running? settle) push)
        ((:start! settle) push))))
  nil)

;; ── review-claim lapses ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :nil]} lapse-claims!
  "Post the lapse of every review claim whose lease has passed (`d/claims-lapsing`): `:leases`
   (fn []) control's, `:submit` the writer's. A lease is read as passed no earlier than `:floor`
   (epoch ms; default none) — when control last started or woke — so a holder that could not renew
   while the core was stopped or the host slept renews within the grace before it lapses. Not
   waited for: the next look posts again any not decided."
  [{:keys [leases submit now grace floor] :or {now #(System/currentTimeMillis)
                                               grace (policy/of [:claim :lapse-grace-ms])
                                               floor 0}}]
  (let [t (now)
        ls (into {} (filter (fn [[_ l]] (and (int? (:until l)) (< (+ (max (:until l) floor) grace) t)))) (leases))]
    (doseq [c (d/claims-lapsing ls t grace)] (submit c)))
  nil)

;; ── which sessions are up ──────────────────────────────────────────────────────

(defn- one-at-a-time
  "`f`, called on a daemon thread of its own and awaited `ms`: throws where it did not answer in
   that time, and, started no second time, while that call still has not."
  [f ms]
  (let [asked (atom nil)]
    (fn [& args]
      (when-let [p @asked] (when-not (realized? p) (throw (ex-info "the reading before it has not ended" {}))))
      (let [p (promise)]
        (reset! asked p)
        (doto (Thread. ^Runnable #(deliver p (try {:ok (apply f args)} (catch Throwable t {:threw t}))) "nido-heartbeats")
          (.setDaemon true) (.start))
        (let [{:keys [ok threw]} (deref p ms {:threw (ex-info (str "not read within " ms " ms") {})})]
          (if threw (throw threw) ok))))))

(defn ^{:malli/schema [:=> [:cat :map] fn?]} presence-look
  "A look at the heartbeats of every session a Session carries, to be made every `:every` ms: (fn [])
   submits, and awaits a while, the commands that take the committed state to what was heard
   (`d/presence-owed`), and answers how many — none where nothing changed. `:states` (fn []) the
   committed state by stream, `:beats` (fn [[project session] …]) → {[project session] ms-or-nil},
   `:submit` the writer's.

   Silence counts from when this process began to listen, anew after a look that came long after the
   one before or took longer than its bounds allow (the host slept) and after one whose heartbeats
   could not be read, within `:read-ms`, at all: a look that slept as it read, or could not, decides
   nothing [unread-is-not-silent]. One session's that could not be read is left undecided alone. A
   command the writer has not answered yet is not sent again."
  [{:keys [states beats submit now every read-ms span log]
    :or {now #(System/currentTimeMillis) every (policy/of [:presence :look-ms])
         read-ms (policy/of [:presence :read-ms]) span heartbeat/span-ms
         log #(binding [*out* *err*] (println "nido.core.reconcile:" %))}}]
  (let [floor (atom (now)) seen (atom @floor) unread (atom {}) told (atom #{}) sent (atom {})
        read!  (one-at-a-time beats read-ms)
        slept? (fn [bound] (let [t (now) was @seen]
                             (reset! seen t)
                             (when (> (- t was) bound) (reset! floor t))))
        ;; which could not be read, said when that changes
        tell!  (fn [which why]
                 (when (not= which @told)
                   (reset! told which)
                   (log (cond (= :all which) (str "the sessions' heartbeats cannot be read, so none is taken to be down: " why)
                              (seq which)    (str "no heartbeat can be read of " (pr-str (sort which)) ", so nothing is taken to have changed there")
                              :else          "the sessions' heartbeats are read again"))))]
    (fn []
      (slept? (* 3 every))
      (try
        (let [sessions (for [[k st] (states) :when (and (:session-stream st) (seq (:members st)))]
                         [k (str (get-in st [:session-stream :project])) st])
              asked    (vec (for [[_ project st] sessions [n m] (:members st) :when (not (:lite? m))] [project n]))
              heard    (try (if (seq asked) (read! asked) {})
                            (catch Throwable t
                              (reset! floor (now))
                              (tell! :all (or (ex-message t) (str t)))
                              nil))]
          (if (or (slept? (+ read-ms (* 3 every))) (nil? heard))
            0
            (let [t    @seen ; when `slept?` just read the clock: a step of it since would be silence
                  not-read (into #{} (remove #(contains? heard %)) asked)
                  _    (tell! not-read nil)
                  _    (swap! unread #(merge (select-keys % asked) (zipmap not-read (repeat t))))
                  of   (fn [m project st] (into {} (for [n (keys (:members st)) :when (contains? m [project n])] [n (get m [project n])])))
                  open (swap! sent #(into {} (remove (comp realized? val)) %))
                  cs   (for [[k project st] sessions
                             c (d/presence-owed st {:now t :floor @floor :span span :beats (of heard project st) :unread (of @unread project st)})
                             :let [what [k (:name c) (:command c)]]
                             :when (not (contains? open what))]
                         [what {:key (str "presence/" k "/" (:name c) "/" (random-uuid)) :ws k :command c}])
                  said (mapv (fn [[what c]] (let [p (submit c)] (swap! sent assoc what p) p)) cs)
                  end  (+ (System/currentTimeMillis) read-ms)]
              (doseq [p said] (deref p (max 0 (- end (System/currentTimeMillis))) nil))
              (count said))))
        (finally (slept? (+ read-ms (* 3 every))))))))

;; ── reconcilers ──────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start a reconciler: `:converge` (fn [events]) is called on its thread with the events that
   arrived since the last call, or with [] on a resync when none did for `:resync-ms`."
  [{:keys [converge resync-ms name] :or {resync-ms (policy/of [:reaper :resync-ms]) name "nido-reconcile"}}]
  (let [q (LinkedBlockingQueue.)
        t (doto (Thread. ^Runnable
                         (fn []
                           (loop []
                             (let [first-e (.poll q (long (max 1 resync-ms)) TimeUnit/MILLISECONDS)]
                               (when-not (= ::stop first-e)
                                 (let [more (java.util.ArrayList.)]
                                   (.drainTo q more)
                                   (let [evs (cond-> [] first-e (conj first-e) true (into more))
                                         stop? (some #{::stop} evs)]
                                     (try (converge (vec (remove #{::stop} evs)))
                                          (catch Throwable e
                                            (binding [*out* *err*] (println name "-" (.getMessage e)))))
                                     (when-not stop? (recur))))))))
                         name)
            (.setDaemon true) (.start))]
    {:queue q :thread t}))

(defn ^{:malli/schema [:=> [:cat :map :any] :nil]} event!
  "Deliver an event to reconciler `r`."
  [r e]
  (.put ^LinkedBlockingQueue (:queue r) e)
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop reconciler `r` once it has converged on what it holds."
  [r]
  (.put ^LinkedBlockingQueue (:queue r) ::stop)
  (.join ^Thread (:thread r))
  nil)
