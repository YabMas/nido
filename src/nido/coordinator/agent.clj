(ns nido.coordinator.agent
  "The one seam for an agent call that is not a Turn: a process its caller starts and waits on for
   a value — a review loop's reviewers, warden, fixer and amender, a design judge, a board title.
   No conversation runs through it: those are turns the core starts and drives.

   HIDES which provider runs a call. A call is nido's data — prompt, answer schema, tools profile,
   readable and writable dirs, model tier, resume handle, log path, budget — and the agent it names;
   the adapter `nido.executor.registry` gives for that agent maps it onto a command line, and the
   same adapter reads the call's output back as its report. Nothing past this namespace knows a
   provider's flags or output format.

   It is also how the Review band reaches the registry's policy over agents: `agents`,
   `default-agent`, `stand-in` and `executes?` pass the registry's answers on unchanged.

   See spec §Agent launch."
  (:require
   [babashka.fs :as fs]
   [nido.platform.admission :as admission]
   [nido.platform.process :as nprocess]
   [babashka.process :as p]
   [cheshire.core :as json]
   [clojure.java.io :as jio]
   [clojure.string :as str]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.executor.registry :as registry]))

(defn ^{:malli/schema [:=> [:cat :string] :int]}
  parse-budget-ms
  "Parse a budget string like '30m', '45m', '2h' into milliseconds, or throw.

   REFUSES rather than degrading, and that is the change. It used to answer nil
   for an absent budget and — quietly — for an unparseable one too, and the sole
   reader armed a kill timer only `when budget-ms`. So nil meant no timer at all:
   an agent launched with no budget, or with `1w`, or with `30 minutes`, ran
   until it finished or the machine did.

   A brake that silently is not there is worse than no brake, because the
   surrounding text goes on claiming it. So an undeclared or unreadable budget is
   now an error at the point of launch, where the caller can be named."
  [s]
  (when (or (nil? s) (and (string? s) (str/blank? s)))
    (throw (ex-info "no wall-clock budget declared — refusing to launch unbounded"
                    {:reason :budget-undeclared
                     :hint (str "declare :limits {:budget \"8h\"} on the trigger, or pass "
                                ":budget to launch!. A missing budget used to mean "
                                "infinite; it now means refuse.")})))
  (let [[_ n unit] (re-matches #"(\d+)([smhd])" (str s))]
    (when-not n
      (throw (ex-info (str "unreadable wall-clock budget " (pr-str s)
                           " — refusing to launch unbounded")
                      {:reason :budget-unreadable :budget s
                       :hint "expected <digits><s|m|h|d>, e.g. 30m, 2h, 8h"})))
    (* (Long/parseLong n)
       (case unit "s" 1000 "m" 60000 "h" 3600000 "d" 86400000))))

(def ^:dynamic *deadline-ms*
  "Epoch milliseconds after which no launch made on this thread may still be running, or nil for
   none. A review loop binds it to its own wall clock, so every agent it launches — judge, warden,
   fixer, amender — is cut to what the run has left, and a run cannot outlast its cap by a round.
   Conveyed into futures by `binding`, as dynamic vars are."
  nil)

(def ^:dynamic *deadline-source*
  "What set `*deadline-ms*`: `:own` for a run's own wall clock, `:turn-deadline` for the hosting
   core turn's deadline that cut it shorter, or nil when nothing says. A launch killed at the
   deadline names this, because a run's clock and its turn's are remedied in different places."
  nil)

(defn ^{:malli/schema [:=> [:cat [:maybe :int]] [:maybe :int]]}
  capped-budget-ms
  "`budget-ms` cut to what `*deadline-ms*` leaves, never below zero; `budget-ms` itself when no
   deadline is bound. Zero means the deadline has passed: a caller launches nothing."
  [budget-ms]
  (if-let [d *deadline-ms*]
    (let [left (max 0 (- d (System/currentTimeMillis)))]
      (if budget-ms (min budget-ms left) left))
    budget-ms))

(defn ^{:malli/schema [:=> [:cat] [:set :keyword]]}
  agents
  "Every agent a one-shot call may name — the registry's answer."
  []
  (registry/agents))

(defn ^{:malli/schema [:=> [:cat] :keyword]}
  default-agent
  "The agent a review is judged by when nothing names one — the registry's answer."
  []
  (registry/default-agent))

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :map]]}
  stand-in
  "The agent that judges in `agent`'s place and the refusals it stands in on — {:agent :on} — or
   nil: the registry's answer."
  [agent]
  (registry/stand-in agent))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  executes?
  "Whether `agent` runs commands of its own choosing — the registry's answer."
  [agent]
  (registry/executes? agent))

(defn- call-agent
  "The agent a call runs on: the one it names, else the one a turn runs on by default."
  [agent]
  (or agent (registry/default-executor)))

(defn- caller-of
  "`agent`'s one-shot side, or throw: an agent nobody installed is a caller's mistake."
  [agent]
  (or (registry/caller agent)
      (throw (ex-info (str "no installed agent " (pr-str agent))
                      {:reason :unknown-agent :agent agent}))))

(defn ^{:malli/schema [:=> [:cat [:maybe :keyword] :string] :map]}
  read-log
  "The log a call by `agent` (nil: the default a call that names none runs on) left at `log-path`,
   read again by that agent's adapter as its report — `launch!`'s, less what only the process
   could say."
  [agent log-path]
  ((:read-call (caller-of (call-agent agent))) log-path))

(def ^:private watch-every
  "How many characters a line may grow by between two askings of the adapter's degenerate watch,
   so a line that never ends is still asked about."
  65536)

(defn- copy-stream!
  "Copy the call's stream from Reader `in` to the log at `log-path` (appended), each complete line
   as `line-fn` keeps it, until `in` ends — answering nil — or `degenerate` (nil for none) says the
   stream turned degenerate, answering its reason with nothing after that point copied.

   `degenerate` is asked of each line as it completes and of a line still being written each time
   it has grown by `watch-every` characters; blank lines run on into the line after them, so a
   whitespace run that spans newlines is asked about whole. The stream is read in chunks rather
   than lines, because the line to stop is the one that never ends. Once `abandoned` (an atom)
   holds true it copies nothing more and answers nil."
  [^java.io.Reader in log-path line-fn degenerate abandoned]
  (with-open [^java.io.Writer out (jio/writer log-path :append true)]
    (let [buf  (char-array 8192)
          line (StringBuilder.)
          seg  (StringBuilder.)]
      (loop [asked-at 0]
        (let [n (.read in buf)]
          (cond
            @abandoned nil
            (neg? n)
            (do (.write out (str line)) (.flush out) nil)
            :else
            (let [why (loop [i 0 asked-at asked-at]
                        (if (= i n)
                          (if (and degenerate (>= (- (.length seg) asked-at) watch-every))
                            (or (degenerate (str seg)) [::asked (.length seg)])
                            [::asked asked-at])
                          (let [c (aget buf i)]
                            (if (= c \newline)
                              (let [l (str line)]
                                (.write out (str (line-fn l) "\n"))
                                (.setLength line 0)
                                (if-let [why (when degenerate (degenerate (str seg)))]
                                  why
                                  (do (if (str/blank? l) (.append seg \newline) (.setLength seg 0))
                                      (recur (inc i) (min asked-at (.length seg))))))
                              (do (.append line c) (.append seg c)
                                  (recur (inc i) asked-at))))))]
              (.flush out)
              (if (vector? why)
                (recur (second why))
                (do (.write out (str line)) (.flush out) why)))))))))

(defn- silent-for?
  "Block until `proc` exits — nil — or the file at `log-path` has not grown for `idle-ms` while
   it runs — true. Polled, so a silence is caught up to a tenth of `idle-ms` (at most 30s) late.

   A silence after the log has come to its agent's concluding message — `concluded?`, asked once
   per silence — is no stall: the agent is composing its answer, and only its budget ends that.
   Should the log grow again, the next silence is judged afresh."
  [^Process proc log-path idle-ms concluded?]
  (let [poll-ms (min 30000 (max 100 (quot idle-ms 10)))
        size    #(if (fs/exists? log-path) (fs/size log-path) -1)]
    (loop [seen (size) since (System/currentTimeMillis) excused? false]
      (Thread/sleep poll-ms)
      (when (.isAlive proc)
        (let [now (System/currentTimeMillis) s (size)]
          (cond (not= s seen)                                (recur s now false)
                excused?                                     (recur seen since true)
                (< (- now since) idle-ms)                    (recur seen since false)
                (and concluded? (concluded? (str log-path))) (recur seen since true)
                :else                                        (.isAlive proc)))))))

(def ^:dynamic *drain-ms*
  "How long the call's stream may stay open once its process has exited. A test seam: only a test
   binds it, to spend less of its run waiting out a drain it checks is bounded."
  10000)

(def ^:dynamic *kill-grace-ms*
  "How long an agent asked to stop at its budget or idle has before its whole tree is killed. A
   test seam, as `*drain-ms*` is."
  10000)

(def ^:dynamic *admit*
  "What launch! runs a call's argv through to be admitted: the argv that runs it, given it. Bound
   to the admission wrapper of an :agent-run; a test seam, which a test binds to `identity` to run
   its scripted agents without starting a wrapper process for each."
  (fn [argv] (admission/wrap-command :agent-run argv)))

(defn- stop!
  "SIGTERM `proc`, then a forcible kill of it alone `admission/wrapper-stop-ms` later if it is
   still alive: it runs the admission wrapper, which ends what it runs first."
  [^Process proc]
  (.destroy proc)
  (when-not (.waitFor proc admission/wrapper-stop-ms java.util.concurrent.TimeUnit/MILLISECONDS)
    (.destroyForcibly proc)))

(defn- call-env
  "The child's environment: this process's with the clutch it acts for (`nprocess/child-env` — a
   headless agent runs in a checkout outside the home, so its clutch reaches it only so), the
   caller's :env over it, the adapter's over both — a nil there removes the variable."
  [caller-env adapter-env]
  (reduce-kv (fn [m k v] (if (nil? v) (dissoc m k) (assoc m k v)))
             (merge (nprocess/child-env) (or caller-env {}))
             (or adapter-env {})))

(defn- write-answer!
  "Keep `answer` at `out-path` as JSON text (a string verbatim)."
  [out-path answer]
  (spit out-path (if (string? answer) answer (json/generate-string answer))))

(defn- settle
  "The report: the adapter's `reading` of the log under what the process said."
  [reading {:keys [exit timed-out? lapsed? degenerate stalled agent schema session-id log-path]}]
  (let [answered? (and (= :answered (:status reading))
                       (= 0 exit)
                       (or (not schema) (coll? (:answer reading))))
        status    (cond lapsed?                         :lapsed
                        timed-out?                      :timed-out
                        (or degenerate stalled)         :unavailable
                        answered?                       :answered
                        (= :unavailable (:status reading)) :unavailable
                        :else                           :failed)]
    (cond-> (assoc reading
                   :status status :agent agent :exit-code exit :timed-out? (boolean timed-out?)
                   :log-path log-path)
      lapsed?    (assoc :lapsed? true)
      session-id (assoc :session-id session-id)
      degenerate (assoc :unavailable {:signal :degenerate-output
                                      :message (str (name agent) " was stopped: its stream turned degenerate ("
                                                    (name degenerate) ")")})
      stalled    (assoc :unavailable {:signal :stalled
                                      :message (str (name agent) " was stopped: it wrote nothing for "
                                                    stalled)})
      (= :failed status)
      (assoc :why (or (some-> (:result-text reading) str str/trim not-empty)
                      (:last-line reading)
                      (if (and schema (= :answered (:status reading)))
                        "it answered with no structured answer"
                        (str "exited " exit)))))))

(defn- run-call!
  "One agent call run to completion and its report — `launch!` without the loop launch it keeps."
  [{:keys [agent run-id cwd budget idle out-file err-file env out-path schema session-id fresh-log?] :as call}]
  (let [;; BEFORE the spawn, and that ordering is the whole point: refused after it, the agent
        ;; would already be running with no timer to stop it.
        budget-ms (capped-budget-ms (parse-budget-ms budget))
        idle-ms   (some-> idle parse-budget-ms)
        agent     (call-agent agent)
        caller    (caller-of agent)
        log-path  (or out-file (when run-id (cstate/run-agent-log run-id))
                      (throw (ex-info "a call needs a :run-id or an :out-file for its log"
                                      {:reason :no-log})))
        facts     {:agent agent :schema schema :session-id session-id :log-path log-path}
        failed    (fn [exit why] (settle {:status :failed :result-text why} (assoc facts :exit exit)))
        ;; Everything up to the spawn, any step of which a full disk or a missing dir can refuse:
        ;; a call that could not be set up is a failed call, not a throw.
        prepared  (if (activity/lapsed?)
                    {:lapsed "not launched: the review claim this runs under lapsed"}
                    (try
                      (let [{:keys [argv refused] :as argv-of} ((:call-argv caller) (assoc call :log-path log-path))]
                        ;; The log's and stderr's directories, made here: nothing else writes into a
                        ;; run's directory before its first launch, and a redirect into a missing
                        ;; directory throws before the agent starts.
                        (doseq [f [log-path err-file] :when f]
                          (fs/create-dirs (fs/parent (fs/absolutize f))))
                        ;; What a caller reads after the call is this call's or absent, never an
                        ;; earlier one's left in place by a call that wrote nothing.
                        (when out-path (fs/delete-if-exists out-path))
                        (when fresh-log? (fs/delete-if-exists log-path))
                        (if refused
                          {:refused refused}
                          (let [_ (doseq [f (:clears argv-of)] (fs/delete-if-exists f))
                                ;; Where this call's stream starts in a log earlier calls may have
                                ;; written: its report is read from here on, never from a previous
                                ;; call's output.
                                log-from (if (fs/exists? log-path) (fs/size log-path) 0)
                                _ (doseq [[path content] (:files argv-of)] (spit path content))
                                ;; the agent waits for memory inside the launched process, under
                                ;; its lease — whichever adapter's agent it is. Admitted, it runs
                                ;; as a job in a scope of its own under a core run's caps, owned by
                                ;; its run (its log where it has none), so its use is not counted
                                ;; in its caller's scope. The scope is placed inside the wait, so a
                                ;; waiting call holds none, and systemd-run --scope execs the
                                ;; command: the agent stays the wrapper's child, which the budget
                                ;; kill and the lease's process cover both reach. Empty where the
                                ;; host places nothing.
                                owner    {:kind :agent :parts [(str (or run-id log-path))]}
                                admitted (*admit*
                                          (into (nprocess/place :job nprocess/run-limits owner) argv))]
                            (assoc argv-of :cmd admitted :log-from log-from))))
                      (catch Exception e
                        {:refused (str "could not set up the call to " (name agent) ": " (ex-message e))})))
        {:keys [cmd stdin line refused lapsed log-from] adapter-env :env} prepared]
    (cond
      lapsed
      (settle {:status :failed :result-text lapsed} (assoc facts :exit -1 :lapsed? true))

      refused
      (failed -1 refused)

      :else
      (let [;; The agent's pid, beside its log, for as long as it runs: the record by which a
            ;; reader of the home (adopt, split) sees it still running, one its daemon's death
            ;; left behind included. Gone once it exits.
            pid-file (str log-path "." (random-uuid) ".pid")
            proc (try (p/process cmd (cond-> {:dir cwd
                                              :env (call-env env adapter-env)
                                              ;; Closed when there is no prompt to give, so the
                                              ;; agent doesn't wait for input.
                                              :in  (or stdin "")
                                              :out :stream
                                              :err (if err-file :write :out)
                                              :shutdown nil}
                                       err-file (assoc :err-file (jio/file err-file))))
                      (catch Exception e e))
            proc (if (instance? Exception proc)
                   proc
                   (let [^Process jp (:proc proc)]
                     (.thenRun (.onExit jp) #(fs/delete-if-exists pid-file))
                     ;; unrecorded, it is not left running: nothing would hold or wait for it
                     (try (spit pid-file (str (.pid jp) "\n")) proc
                          (catch Exception e (p/destroy-tree proc) e))))]
        (if (instance? Exception proc)
          (failed -1 (str "could not start " (name agent) ": " (ex-message proc)))
          (let [jproc     ^Process (:proc proc)
                ;; read once, on the caller's thread: the kill and the drain run on others
                grace-ms  *kill-grace-ms*
                drain-ms  *drain-ms*
                timed-out (atom false)
                lapsed    (atom false)
                stalled   (atom nil)
                kill!     (fn []
                            (p/destroy proc)
                            (.waitFor jproc grace-ms java.util.concurrent.TimeUnit/MILLISECONDS)
                            (when (.isAlive jproc)
                              (p/destroy-tree proc)))
                timer     (future
                            (Thread/sleep budget-ms)
                            (when (.isAlive jproc)
                              (reset! timed-out true)
                              (kill!)))
                watch     (when idle-ms
                            (future (when (silent-for? jproc log-path idle-ms (:concluded? caller))
                                      (reset! stalled idle)
                                      (kill!))))]
            (nprocess/with-child-registered
              jproc
              (fn []
                ;; Launched under a review claim, the agent is ended with the claim when the claim
                ;; lapses: its holder can no longer say it runs, and another loop may take the
                ;; workstream.
                (let [unlapse (activity/on-lapse! #(when (.isAlive jproc)
                                                     (reset! lapsed true)
                                                     (p/destroy-tree proc)))]
                (try
                (let [abandoned  (atom false)
                      copied     (future
                                   (try
                                     (with-open [r (jio/reader (:out proc))]
                                       (when-let [why (copy-stream! r log-path (or line identity)
                                                                    (:degenerate caller) abandoned)]
                                         (stop! jproc)
                                         why))
                                     ;; A log that cannot be written stops the agent: nothing it
                                     ;; says from here on could be read back as its report.
                                     (catch Exception e
                                       (stop! jproc)
                                       [::copy-failed (str "could not keep " (name agent) "'s output: "
                                                           (ex-message e))])))
                      exit       (try (:exit @proc)
                                          (finally (future-cancel timer)
                                                   (some-> watch future-cancel)))
                      ;; Bounded: a command the agent left running can hold its stdout open past
                      ;; the agent itself, and nothing would ever end that wait. Abandoned, the
                      ;; copy writes nothing more to the log, which a later call may share.
                      copy       (let [d (deref copied drain-ms ::undrained)]
                                   (if (= ::undrained d) (do (reset! abandoned true) nil) d))
                      copy-fail  (when (vector? copy) (second copy))
                      degenerate (when (keyword? copy) copy)
                      reading    (if copy-fail
                                   {:status :failed :result-text copy-fail}
                                   (try ((:read-call caller) log-path log-from)
                                        (catch Exception e
                                          {:status :failed
                                           :result-text (str "could not read " (name agent) "'s output: "
                                                             (ex-message e))})))
                      report     (settle reading
                                         (assoc facts :exit exit :timed-out? @timed-out :lapsed? @lapsed
                                                :degenerate degenerate :stalled @stalled))]
                  (if (and out-path (= :answered (:status report)))
                    (try (write-answer! out-path (:answer report))
                         report
                         (catch Exception e
                           (assoc report :status :failed
                                  :why (str "could not keep its answer at " out-path ": " (ex-message e)))))
                    report))
                (finally (unlapse) (fs/delete-if-exists pid-file))))))))))))

(defn- keep-launch!
  "Keep the :agent-launch record of the call that ran on `agent` as `loop-launch` and answered
   `report`, started at `started` and ended at `ended` (epoch ms), on that loop's stream. Never
   throws: a record that could not be kept is said on stderr, and the launch it is of stands."
  [{:keys [project loop stage round role attempt]} agent report started ended]
  (try
    (cond
      (not (and project loop (keyword? stage) (int? round) role attempt))
      (binding [*out* *err*]
        (println "nido: a launch of loop" loop "named no stage, round, role or attempt — not kept"))

      (not (records/append-loop! (records/loop-key project loop)
                                 [{:kind         :agent-launch
                                   :loop         (str loop)
                                   :launch       (str (random-uuid))
                                   :conversation (some-> (:session-id report) str)
                                   :provider     (or (:agent report) agent)
                                   :stage        stage
                                   :round        round
                                   :role         role
                                   :attempt      attempt
                                   :started-at   started
                                   :ended-at     ended
                                   :outcome      (:status report)}]))
      (binding [*out* *err*]
        (println "nido: the launch record of loop" loop "did not reach its stream in time")))
    (catch Throwable t
      (binding [*out* *err*]
        (println "nido: the launch record of loop" loop "was not kept -" (ex-message t))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  launch!
  "Run one agent call headlessly to completion, killed at its budget. Blocks.

   Nothing the agent starts may outlive the call — nobody is left to come back to a headless run
   — so its adapter offers it no background tasks and no self-scheduling, and lifts the provider's
   own idle ceiling on pending work: the budget, and the caller's :idle where it names one, are
   its clocks.

   `call`, provider-neutral:
     :agent          the agent to run (default: the one a turn runs on by default)
     :run-id         the run it belongs to, whose agent.log is the default log; optional when
                     :out-file names the log
     :cwd            working directory
     :first-message  the prompt
     :system-prompt  appended to the system prompt
     :schema         the answer's JSON schema, as JSON text; :out-path, where the answer is kept —
                     cleared before the call starts, so it holds this call's answer or nothing
     :tools          :full (default), :none, :read-only or :confined — see the adapter; with
                     :readable dirs, :writable dirs, :writable-files, :commands (prefixes) and
                     :exact-commands
     :model          a tier (:light, :strong) or a model's name from configuration
     :session-id     the resume handle, recorded under or — :resume? — continued
     :budget         REQUIRED. \"30m\" / \"2h\"; absent or unreadable is refused before anything is
                     spawned, cut to what `*deadline-ms*` leaves
     :idle           optional, \"15m\": the call is stopped once its log has not grown for this
                     long, and answers :unavailable with signal :stalled — a stream that went
                     silent, told apart from a call still working when its budget ran out. A log
                     its adapter reads as ending in the agent's concluding message (its caller's
                     :concluded?) is never stalled: the agent is writing its answer, and its
                     budget alone ends it
     :out-file       the log this call's stream goes to, instead of the run's shared agent.log
     :fresh-log?     start the log empty rather than appending to what earlier calls wrote
     :err-file       where stderr goes; absent, it is merged into the log
     :env            extra environment, under the adapter's

   Answers the call's report, never throwing for a call that could not finish. Tagged by how it
   ended — :status :answered, :timed-out (at its budget), :lapsed (ended with the review claim it
   runs under, :lapsed? true: none is launched once that claim has lapsed, and one running is
   killed when it does — `nido.coordinator.record.activity/on-lapse!`), :unavailable (the agent
   could not be run: :unavailable {:signal :message :retry-at}), or :failed (:why) — and carrying
   what the adapter read: :answer, :result-text, :result-error?, :num-turns, :cause, :session-id,
   :tool-calls, :tool-failed?, :refused-reads, :usage, :usage-limit, :last-line; with :exit-code,
   :timed-out?, :agent and :log-path.

   :num-turns is nil when no final result arrived — killed, or died mid-turn — and 0 when the agent
   did no work: a clean exit with no turns is no completion.

   Where the host places jobs the agent runs in a transient scope of its own
   (`nido.platform.process/place`), owned by {:kind :agent :parts [<run-id, else the log>]}, under
   the caps of a core run (`nido.platform.process/run-limits`); it stays this process's child.
   While it runs its pid is kept in a `<log>.<uuid>.pid` file beside its log, removed once it exits.
   It runs in the clutch this process acts for (`nido.platform.process/child-env`).

   A call a review loop makes is handed `:loop-launch`, the loop launch it is —
   {:project :loop :stage :round :role :attempt}: the loop's project and run id, the stage and
   round that make it and the review role it runs as, from the loop, and which attempt it is
   (:first, :retry, :relaunch or :stand-in), from whoever makes the attempt. As it ends, and
   before it answers, it keeps one :agent-launch record on that loop's stream
   (`nido.coordinator.record.records/append-loop!`) from its own report: the conversation its
   provider started, the agent it ran on, when it started and ended, and its :status as the
   outcome. A record that cannot be kept never fails the call. A call handed none keeps none."
  [{:keys [loop-launch] :as call}]
  (let [started (System/currentTimeMillis)
        report  (run-call! (dissoc call :loop-launch))]
    (when loop-launch
      (keep-launch! loop-launch (call-agent (:agent call)) report started (System/currentTimeMillis)))
    report))
