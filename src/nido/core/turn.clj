(ns nido.core.turn
  "The Attempt executor: it executes the Attempt of every Job the dispatcher admitted, through
   platform-launch, and reports each one's single outcome as a :record-outcome command keyed by
   stream, Job and Attempt, so a report the writer already holds is answered, not recorded twice.

   An executor is a map of these functions, and nothing above this namespace names a provider:
     :launch    (fn [attempt] -> {:argv [...] :env {...} :files {abs-path content}
                                  :executor-state {...}})
                what to start for `attempt`, which is {:job-dir :dir :attempt :spec :fresh?
                :resolution :resolved-call}: :dir is the Attempt's own directory for the executor's
                files, kept under :job-dir beside its Job's other Attempts, and an Attempt past the
                first resumes the Job with :resolution — but one marked :fresh?, following an
                Attempt the host refused resources to, starts the Job over as a first does. :executor-state — an agent's conversation — is
                committed on the Attempt's record before its process starts.
     :outcome   (fn [{:dir :stdout :exit}] -> outcome or nil)
                the one outcome a finished Attempt's output carries, or nil when it carries none;
                :exit is the code its process exited with, nil when it did not exit on its own
     :settled?  optional (fn [{:dir :stdout}] -> bool)
                whether the Attempt's output is at rest at a final answer, with nothing it waits for
   An outcome is {:outcome :completed|:asked|:failed|:cancelled ...}; an asked one carries
   :call {:id ...}, and any may carry the :output map its executor read off the Attempt's output.
   `parse-outcome` is where an executor's report becomes one: anything that is not one of the four
   is :failed.

   What it starts and how. After the commit that admits a Job to an Attempt, this executor makes
   the Attempt an Enclosure of its own, owned by the Job, and starts it with platform-launch's
   start-attempt!, whose recorder port this executor binds to the core's writer: the Attempt's
   record — its Enclosure, this process as its Launcher, its executor state — is committed before
   any process of it starts, and a record the core refuses starts nothing. It then awaits the one
   Outcome await-outcome! answers, watching the Attempt's start-to-close (its spec's :deadline-ms,
   else the executor's default) from that committed start. The launcher is the only reader of the
   run directory: what this executor needs of it — the Attempt's stdout, which its executor parses,
   its stderr and the forks the host refused it — is kept-record's. Admission is the
   dispatcher's: nothing here waits for memory.

   An Attempt is ended by asking the launcher — interrupting the thread that awaits it, which
   await-outcome! answers :on-request having ended its tree — when the store cancels its Job, and
   when it has given its final answer: every :check-ms, each Attempt whose output changed since it
   was last read is asked the executor's :settled?, and one that has read settled for :settle-ms is
   ended, whatever is still written to its output meanwhile, its outcome the one that output carries.

   Its Launcher is this process. A Job whose Attempt this process started is not taken back by a
   process that starts later: once this one no longer runs, the reaper (core-reconcile) ends the
   Job and its Enclosure. An Attempt a core before the factory design launched — it keeps a
   `run-<n>` directory and no record — is ended the same way, here, the first time its Job is seen.

   A finished Attempt that failed while the host refused it resources — its stderr says so, or
   the forks refused it say so — is reported :failed {:reason :resource-exhausted}, as is a start
   the host refused; the domain retries those later rather than counting them.

   The launcher's Job id for an Attempt is `<stream key>/<job id>`, as record-turns reads it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.edn :as edn]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.platform.admission :as admission]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch])
  (:import [java.io File]
           [java.net URLEncoder]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent LinkedBlockingQueue ScheduledExecutorService ScheduledThreadPoolExecutor TimeUnit]))

;; ── the port: what an outcome may be ─────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any] :map]} parse-outcome
  "`x`, an executor's report, as one of the four outcomes; anything else is :failed, saying why."
  [x]
  (let [o (:outcome x)]
    (cond
      (and (= :asked o) (string? (get-in x [:call :id])))     (select-keys x [:outcome :call])
      (= :asked o)                                             {:outcome :failed :detail {:reason :ask-without-call}}
      (#{:completed :failed :cancelled} o)                     (cond-> (select-keys x [:outcome :detail])
                                                                 (map? (:output x)) (assoc :output (:output x)))
      :else {:outcome :failed :detail {:reason :not-an-outcome :reported (pr-str x)}})))

;; ── where the executor keeps its files ───────────────────────────────────────

(defn- path-part [s] (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(def ^:private renamed-prefixes
  "The stream-key prefixes stored history named in the old vocabulary, by today's
   (resources/nido/core/legacy-names.edn): a Job's directory made before the change is under the
   key its stream had then."
  (delay (into {} (map (fn [[old new]] [new old]))
               (:stream-prefixes (edn/read-string (slurp (io/resource "nido/core/legacy-names.edn")))))))

(defn- job-dir
  "The directory of Job `job` of the stream keyed `stream` under `root`, where its executor keeps
   what its Attempts share (an agent's conversation): the one made under the key the stream had
   before the factory vocabulary when that one exists, else the one under `stream`."
  ^File [root stream job]
  (let [dir #(io/file root (path-part %) (path-part job))
        old (some (fn [[new old]] (when (str/starts-with? stream new) (str old (subs stream (count new)))))
                  @renamed-prefixes)]
    (if (and old (.exists ^File (dir old))) (dir old) (dir stream))))

(defn- attempt-dir ^File [jdir n] (io/file jdir (str "attempt-" n)))

(defn- legacy-run-dir
  "Where a core before the factory design ran Attempt `n` of the Job in `jdir`: its run directory."
  ^File [jdir n]
  (io/file jdir (str "run-" n)))

(defn- launch-key
  "The launcher's Job id for Job `job` of stream `stream`: unique across the store's streams."
  [stream job]
  (str stream "/" job))

;; ── resource exhaustion ──────────────────────────────────────────────────────

(def ^:private exhaustion-signature
  "What a process says when the host refused it a process or thread: errno 11 under its names, and
   the JVM's, Bun's and bash's words for it."
  #"EAGAIN|Resource temporarily unavailable|error: 11\b|errno 11\b|thread limit|pthread_create|unable to create native thread|fork: retry|Cannot fork")

(defn- exhaustion-message?
  [s]
  (boolean (and s (re-find exhaustion-signature s))))

(defn- refusal-excerpt
  "The lines of `err` that carry the refusal signature, at most 2000 characters of them."
  [err]
  (let [s (str/join "\n" (filter #(re-find exhaustion-signature %) (str/split-lines err)))]
    (subs s 0 (min 2000 (count s)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string] [:maybe :int] :int] :map]} classify-exhaustion
  "`outcome`, a finished Attempt's, as `:resource-exhausted` when it failed and the host refused it
   resources: its whole stderr `err` says so, or `refused` forks were refused it while it ran, each
   as kept-record reads them back. An Attempt that completed or asked stays as it was, whatever the
   host did beside it. `now` is when it was seen, from which the conductor's backoff is counted."
  [outcome err refused now]
  (let [refused (when (and refused (pos? refused)) refused)]
    (if (and (= :failed (:outcome outcome))
             (or refused (exhaustion-message? err)))
      (assoc outcome :detail (cond-> {:reason :resource-exhausted :at now}
                               (:detail outcome) (assoc :was (:detail outcome))
                               refused           (assoc :pid-refusals refused)
                               (exhaustion-message? err) (assoc :message (refusal-excerpt err))))
      outcome)))

;; ── reporting ────────────────────────────────────────────────────────────────

(defn- report! [what ^Throwable t]
  (binding [*out* *err*] (println "nido.core.turn:" what "-" (or (.getMessage t) (str t)))))

(defn- submit-outcome!
  [{:keys [submit]} ws job n outcome]
  (submit {:key (str "outcome/" ws "/" job "/" n) :ws ws
           :command (merge {:command :record-outcome :job job :attempt n} outcome)}))

(defn- stderr-tail
  "The last of what an Attempt wrote to its stderr — its last twelve lines, at most 1500
   characters — or nil when it wrote nothing: the only word on why an agent that crashed died."
  [err]
  (when-not (str/blank? err)
    (let [tail (str/join "\n" (take-last 12 (remove str/blank? (str/split-lines (str/trim err)))))]
      (if (> (count tail) 1500) (subs tail (- (count tail) 1500)) tail))))

(defn- output-outcome
  "The outcome an ended Attempt's output carries, read by its executor from `kept` (kept-record):
   :failed with its actions unknown when it carries none, saying what it last wrote to stderr."
  [executor dir kept ended]
  (if-let [o (try ((:outcome executor) {:dir (str dir) :stdout (or (:stdout kept) "")
                                        :exit (when (= :exited (:ended ended)) (:exit ended))})
                  (catch Throwable t (report! (str "reading the outcome in " dir) t) nil))]
    (parse-outcome o)
    {:outcome :failed
     :detail (cond-> {:reason :ended-without-outcome}
               (stderr-tail (:stderr kept)) (assoc :stderr (stderr-tail (:stderr kept))))
     :actions-unknown? true}))

(defn- measured
  "What was measured of an ended Attempt beside its outcome, for its Job's AccountingRow: the
   tokens its executor reads off what it wrote (`kept`) — which the core's composition root
   replaces with its conversation's transcript's count wherever the host holds one
   [every-attempt-is-metered] — and what its Enclosure's driver sampled
   of it while it lived and at its end, as the launcher kept it — each figure marked partial where
   the driver cannot see it whole, and none where nothing could be read."
  [executor kept]
  (let [tokens (try (when-let [f (:tokens executor)] (f {:stdout (or (:stdout kept) "")}))
                    (catch Throwable t (report! "reading an Attempt's tokens" t) nil))
        usage  (:usage kept)]
    (cond-> {:tokens (or tokens {})}
      (seq usage) (assoc :usage usage))))

(defn- recorded-outcome
  "The outcome to record for an Attempt that ended with launcher Outcome `ended`: a clock that ran
   out cancels it, carrying the launcher's clock Outcome as :launched so its Job is Aborted, never
   merely cancelled [one-job-machine], and the output its executor reads off what it wrote; otherwise — it exited, or this executor asked the launcher to end it (settled,
   or the store cancelled its Job) — it is its output's, read as :resource-exhausted when it failed
   and the host refused it."
  [executor dir kept ended]
  (if (= :clock (:ended ended))
    ;; the output its executor reads off what it wrote before the clock ran out is kept: a command
    ;; that printed its report and then overran still says what it was about; and so is the last it
    ;; wrote to stderr where it carried no outcome [an-error-says-what-failed-stderr-kept]
    (let [{:keys [output detail]} (output-outcome executor dir kept ended)]
      (cond-> {:outcome :cancelled
               :detail (cond-> {:reason (if (= :heartbeat (:clock ended)) :heartbeat :deadline)}
                         (:stderr detail) (assoc :stderr (:stderr detail)))
               :launched ended}
        (map? output) (assoc :output output)))
    (classify-exhaustion (output-outcome executor dir kept ended) (:stderr kept) (:forks-refused kept)
                         (System/currentTimeMillis))))

;; ── the recorder port ────────────────────────────────────────────────────────

(defn- recorder
  "The recorder port for Attempt `n` of Job `job` of stream `ws`: its :attempt commits the record
   through the core's writer, with `executor-state`; it answers :committed with the commit's time,
   :refused with the core's reason, or :unreachable; its :began says on the gate that the
   Attempt's top process was started in its Enclosure, so its Job's lease holds from then on only
   while that process or the Enclosure lives (`admission/began!`). Its key names how many unknowns
   the Job's unit has had settled, `settled`, so a record refused while an unknown held the unit
   is asked for again once it settles, never answered by that cached refusal
   [effects-recorded-before-attempted-conductor-settles]."
  [{:keys [submit]} ws job n settled executor-state]
  {:attempt (fn [{:keys [enclosure bound]}]
              (let [o (deref (submit {:key (cond-> (str "attempt/" ws "/" job "/" n)
                                                     (pos? settled) (str "/u" settled))
                                      :ws ws
                                      :command (cond-> {:command :record-attempt :job job :attempt n
                                                        :enclosure enclosure :bound bound}
                                                 executor-state (assoc :executor-state executor-state))})
                             60000 ::timeout)
                    e (first (:events o))]
                (cond
                  (= ::timeout o)  {:recorded :unreachable :cause "the core's writer did not answer in 60s"}
                  (:refused o)     {:recorded :refused :reason (or (get-in o [:refused :reason]) :refused)}
                  (:at e)          {:recorded :committed :position (or (:position o) 0) :committed-at (:at e)}
                  :else            {:recorded :unreachable :cause (pr-str (or (:error o) o))})))
   :began   (fn [{:keys [enclosure process]}]
              (admission/began! enclosure process)
              {:recorded :committed})
   :owner   (fn [_] {:recorded :refused :reason :not-an-owned-process})})

;; ── the executor ─────────────────────────────────────────────────────────────

(defn- executor-of
  "The executor Job `t` runs on: the one its spec names, else the runner's default."
  [{:keys [executors default-executor]} t]
  (get executors (or (get-in t [:spec :executor]) default-executor)))

(defn- with-paths
  "`spec` with each `{{path/<n>}}` in its instructions replaced by the path its `:paths` names
   under `n`: whole values of the spec, which the store answers under the home reading it."
  [{:keys [paths] :as spec}]
  (if (and (seq paths) (string? (:instructions spec)))
    (update spec :instructions
            str/replace #"\{\{path/([^}]+)\}\}" (fn [[m n]] (or (some-> (get paths n) str) m)))
    spec))

(defn- enclosure-ended?
  "End what is left in Enclosure `id`, and whether it is confirmed to hold no process: a reading or
   an end not answered confirms nothing."
  [id]
  (try (let [m (enclosure/members launch/call! id)]
         (or (and (not (:unavailable m)) (empty? (:members m)))
             (true? (:ended (enclosure/end! launch/call! id)))))
       (catch Throwable t (report! (str "ending Enclosure " id) t) false)))

(defn- submit-stuck!
  "Report Attempt `n` of Job `job` of stream `ws` stuck: ended by the runner, yet its process has
   not gone. Keyed by the Attempt, so it is reported once."
  [{:keys [submit]} ws job n]
  (submit {:key (str "stuck/" ws "/" job "/" n) :ws ws
           :command {:command :record-stuck :job job :attempt n :reason :will-not-exit}}))

(defn- await!
  "On a thread of its own, await the started Attempt `started`, in Enclosure `enc-id`, of Job `job`
   of stream `ws` and report its outcome. One that was ended — by a clock, or because its Job was
   cancelled or it settled — has its Enclosure ended too: the launcher ends only the members it
   could read; so has one that exited having asked, whose call then waits with nothing of it
   running [ask-ends-the-turn]. When the first try does not confirm that Enclosure holds no process, the Attempt is
   reported stuck (`:record-stuck`, once) and the end is tried again every reaper :retry-ms until
   it is confirmed; only then is its outcome recorded, which clears the stuck report
   [a-run-that-will-not-end-reads-stuck]."
  [{:keys [live] :as runner} executor ws job n dir enc-id started]
  (let [k [ws job n]
        t (Thread. ^Runnable
                   (fn []
                     (try
                       (let [ended (launch/await-outcome! started)
                             _     (Thread/interrupted)
                             read  (fn [] (let [kept (launch/kept-record (launch-key ws job) n)]
                                            (assoc (recorded-outcome executor dir kept ended)
                                                   :measured (measured executor kept))))
                             exited (when (= :exited (:ended ended)) (read))
                             ;; What it left running when it exited on its own stays, but for a turn
                             ;; that asked: nothing of it runs on while its call waits [ask-ends-the-turn].
                             left? (and (or (nil? exited) (= :asked (:outcome exited)))
                                        (not (enclosure-ended? enc-id)))]
                         (when left?
                           (submit-stuck! runner ws job n)
                           ;; an end asked for meanwhile (a settle reading, a cancel) interrupts a
                           ;; wait, never the retries
                           (loop []
                             (try (Thread/sleep (long (policy/of [:reaper :retry-ms])))
                                  (catch InterruptedException _ nil))
                             (when-not (enclosure-ended? enc-id) (recur))))
                         (let [outcome (or exited (read))]
                           (swap! live dissoc k)
                           ;; an end asked for during the tries has nothing left to interrupt
                           (Thread/interrupted)
                           (submit-outcome! runner ws job n outcome)))
                       (catch Throwable e (report! (str "awaiting " k) e))))
                   (str "nido-attempt-" job "-" n))]
    (.setDaemon t true)
    (let [now (swap! live update k assoc :thread t :executor executor :dir dir)]
      (.start t)
      ;; An end asked for while it was being started reaches it now.
      (when (get-in now [k :ended-by]) (.interrupt t)))))

(defn- previous-stdout
  "What the Attempt before Attempt `n` of Job `job` of stream `ws` wrote to its stdout, as the
   launcher kept it — or, for one a core before the factory design ran, as its run directory under
   `jdir` kept it — or nil for a first Attempt or one that kept none."
  [ws job jdir n]
  (when (> n 1)
    (or (:stdout (launch/kept-record (launch-key ws job) (dec n)))
        (let [f (io/file (legacy-run-dir jdir (dec n)) "out")] (when (.exists f) (slurp f))))))

(defn- noting-refusal
  "Recorder port `rec` with the reason the core refused its Attempt's record, if it did, kept in
   `refusal`."
  [rec refusal]
  (update rec :attempt (fn [f] (fn [a] (let [r (f a)]
                                         (vreset! refusal (when (= :refused (:recorded r)) (:reason r)))
                                         r)))))

(defn- unadmit!
  "Give back Job `t` of stream `ws`'s admission, its Attempt's record having been refused because the
   host's gate did not admit it (`:not-admitted`): the Job is Starved again, the admission withdrawn
   so its budget does not run while it waits [waiting-spends-no-wall-clock-turn], and the dispatcher
   asks the gate for it again in the gate's order [order-is-class-then-arrival]. Held in `live`
   until a commit shows it waiting (`converge!`), so no commit converged on meanwhile starts it
   twice; let go at once where the core refuses to give it back."
  [{:keys [live submit]} ws t]
  (let [{job :id n :attempt} t
        k [ws job n]
        ;; the admission is named by when it began: one given back is withdrawn, so the next
        ;; takes its place in the count, never its start
        from (:from (peek (get-in t [:machine :admissions])))
        _ (swap! live assoc k {:unadmitted from})
        p (submit {:key (str "unadmit/" ws "/" job "/" n "/" from)
                   :ws ws :command {:command :unadmit-job :job job}})]
    (future
      (let [o (deref p 60000 {:error :timeout})]
        (when-not (seq (:events o))
          (when-not (:refused o) (report! (str "giving back " k "'s admission") (ex-info (str o) {})))
          ;; refused — no longer this admission's to give back — or not decided: a later commit
          ;; converged on starts it as that commit says
          (swap! live #(cond-> % (get-in % [k :unadmitted]) (dissoc k))))))))

(defn- launch!
  "Start Attempt `n` of Job `t` of stream `ws`."
  [{:keys [root default-deadline-ms live] :as runner} ws t]
  (let [{job :id n :attempt} t
        k        [ws job n]
        spec     (with-paths (:spec t))
        executor (executor-of runner t)
        jdir     (job-dir root ws job)
        dir      (attempt-dir jdir n)]
    (swap! live assoc k {:launching true})
    (try
      (if-not executor
        (do (swap! live dissoc k)
            (submit-outcome! runner ws job n {:outcome :failed :detail {:reason :no-such-executor
                                                                       :executor (:executor spec)}}))
        (let [_ (.mkdirs dir)
              deadline-ms (or (:deadline-ms spec) default-deadline-ms)
              {:keys [argv env files executor-state]}
              ((:launch executor) {:job-dir (str jdir) :dir (str dir) :attempt n :spec spec
                                   :fresh? (= n (:fresh t))
                                   :resolution (:resolution t) :resolved-call (:resolved-call t)
                                   :previous-stdout (previous-stdout ws job jdir n)})
              _   (doseq [[path content] files] (io/make-parents (io/file path)) (spit (io/file path) content))
              enc (enclosure/make {:kind :job :id (launch-key ws job)} :job {})
              ;; Which Job this is, for what runs inside it — a commit gate judging a person's act —
              ;; whatever the executor; a UnitOfWork's Job is told its UnitOfWork, never a
              ;; workstream: it has none to write to. NIDO_CORE_DEADLINE is the epoch millisecond its
              ;; start-to-close runs out at, read before its start is committed, so never late. And
              ;; the clutch this core acts for: the Attempt works in a worktree outside the home.
              env (merge env (clutch/child-env)
                         (cond-> {(if (:unit-of-work t) "NIDO_CORE_WORK" "NIDO_CORE_WS") ws
                                  "NIDO_CORE_JOB" job
                                  "NIDO_CORE_DEADLINE" (str (+ (System/currentTimeMillis) deadline-ms))}
                           (:unit t) (assoc "NIDO_CORE_UNIT" (:unit t))))
              refusal (volatile! nil)
              started (binding [launch/*recorder* (noting-refusal (recorder runner ws job n (or (:unknowns-settled t) 0) executor-state) refusal)]
                        (launch/start-attempt! {:id (launch-key ws job) :attempt n :argv (vec argv)
                                                :dir (str (or (:cwd spec) dir))
                                                :env (update-keys env str)
                                                :timeouts {:start-to-close deadline-ms}}
                                               enc))]
          (cond
            (:started started)
            (await! runner executor ws job n dir (:id enc) started)

            ;; The host's gate did not admit it before its record: nothing was committed, and the
            ;; Job, admitted and unrecorded, gives its admission back to wait at the gate, rather
            ;; than being left running with no process.
            (and (= :unrecorded (:refused started)) (= :not-admitted @refusal))
            (unadmit! runner ws t)

            :else
            (do (swap! live dissoc k)
                ;; A record the core refused is the core's word that the Job is no longer this
                ;; Attempt's to start; any other refusal is the Attempt's outcome.
                (when-not (= :unrecorded (:refused started))
                  (submit-outcome! runner ws job n
                                   (classify-exhaustion
                                    {:outcome :failed :detail {:reason :launch-failed :refused (:refused started)
                                                               :message (:because started)}}
                                    (:because started) nil (System/currentTimeMillis))))))))
      (catch Throwable e
        (swap! live dissoc k)
        (report! (str "launching " k) e)
        (submit-outcome! runner ws job n {:outcome :failed
                                          :detail {:reason :launch-failed :message (or (ex-message e) (str e))}})))))

(defn- end!
  "Ask the launcher to end live Attempt `k` ([ws job n]) because of `why` — the store cancelled its
   Job, or it settled: the thread awaiting it is interrupted, and await-outcome! ends its tree.
   Ending one already being ended does nothing."
  [{:keys [live]} k why]
  (let [[old _] (swap-vals! live #(if (and (contains? % k) (not (get-in % [k :ended-by])))
                                    (assoc-in % [k :ended-by] why)
                                    %))]
    ;; One still being started is interrupted once it is awaited (`await!`).
    (when (and (get-in old [k :thread]) (not (get-in old [k :ended-by])))
      (.interrupt ^Thread (get-in old [k :thread])))))

(defn- ^{:malli/schema [:=> [:cat :string] :boolean]} group-gone?
  "Whether process group `group` (\"-<pgid>\") is gone, asked with `kill -0` in the C locale: true
   only on ESRCH (\"No such process\"), false when the group answers. Any other answer — EPERM,
   which exits nonzero while the group lives, a timeout, a call that did not start — throws, so
   whoever asked leaves the group's Attempt for the next pass rather than reading it gone."
  [group]
  (let [r (launch/call! ["kill" "-0" "--" group] {:timeout-ms 5000 :env {"LC_ALL" "C"}})]
    (cond (or (:timed-out r) (:not-started r))
          (throw (ex-info "could not ask whether its group lives" r))
          (= 0 (:exit r)) false
          (re-find #"(?i)no such process" (str (:err r) (:out r))) true
          :else (throw (ex-info "could not tell whether its group lives" r)))))

(defn- retire-legacy!
  "End Attempt `n` of Job `t` of stream `ws`, which a core before the factory design started from
   run directory `rdir` and which no Launcher awaits: its process group — the wrapper took a
   session of its own, so its pid names it — ended through a bounded call, and the Job failed, its
   launcher gone, classified on the stderr and the refused forks that run directory kept, as the
   reaper classifies any other [start-is-recovery-ends-running-turns]. A group is gone only on
   ESRCH; any other answer — EPERM, a timeout, a call that did not start — leaves the Attempt for
   the next pass."
  [runner ws t rdir]
  (let [kept   (fn [n] (try (let [f (io/file rdir n)] (when (.exists f) (slurp f)))
                            (catch Throwable _ nil)))
        number (fn [n] (try (some-> (kept n) str/trim parse-long) (catch Throwable _ nil)))
        ;; the forks refused it, counted as kept-record counts them: its own cgroup's, plus the
        ;; rise at the launcher's cgroups from its launch to its end
        own    (number "pid-refusals")
        before (number "pid-refusals-before")
        after  (number "pid-refusals-after")
        shared (when (and before after (> after before)) (- after before))
        refused (when (or (and own (pos? own)) shared) (+ (or own 0) (or shared 0)))]
    ;; Its outcome is recorded only once it is known to have ended: a pid file missing or not
    ;; read, or a group the kill did not end, leaves the Job running, reported, for the next pass
    ;; to end again — never failed while what it started may still run. Returns whether it was.
    (if (try
          (let [pid (or (when (.exists (io/file rdir "pid"))
                          (some-> (slurp (io/file rdir "pid")) str/trim parse-long))
                        (throw (ex-info "its pid cannot be read" {:rdir (str rdir)})))
                  group (str "-" pid)
                  gone? #(group-gone? group)]
              (or (gone?)
                  (let [r (launch/call! ["kill" "-KILL" "--" group] {:timeout-ms 5000})]
                    (when (or (:timed-out r) (:not-started r))
                      (throw (ex-info "could not end its group" r)))
                    ;; what the kill ended is reaped by whoever holds it now, which takes a moment
                    (or (some (fn [_] (or (gone?) (do (Thread/sleep 100) false))) (range 20))
                        (throw (ex-info "its group outlived the kill" {:pid pid}))))))
          (catch Throwable e
            (report! (str "ending legacy Attempt " ws "/" (:id t) "/" (:attempt t)) e)
            false))
      (do (submit-outcome! runner ws (:id t) (:attempt t)
                           (classify-exhaustion {:outcome :failed :detail {:reason :launcher-gone :legacy true}
                                                 :actions-unknown? true}
                                                (kept "err") refused (System/currentTimeMillis)))
          true)
      false)))

(defn- retry-converge!
  "Converge stream `ws` again on the newest state handed for it, after `check-ms`: the next pass
   for a legacy Attempt not yet ended, which no commit need come to bring. One pending per stream."
  [{:keys [timer retrying check-ms] :as runner} ws]
  (let [[old _] (swap-vals! retrying conj ws)]
    (when-not (contains? old ws)
      (try
        (.schedule ^ScheduledExecutorService timer
                   ^Runnable (fn []
                               (swap! retrying disj ws)
                               ;; no state is captured: the executor converges on the newest it
                               ;; holds when it takes this, never on one a later commit replaced
                               ;; [a-retry-converges-on-the-newest-state]
                               (.put ^LinkedBlockingQueue (:queue runner) [{:ws ws ::retry true}]))
                   (long check-ms) TimeUnit/MILLISECONDS)
        (catch Exception _
          ;; stopped: the next core's start is its next pass
          (swap! retrying disj ws))))))

(defn- converge!
  "Start or end what stream `ws`'s committed `state` says, that this executor has not."
  [{:keys [root live] :as runner} ws state]
  (doseq [t (vals (:jobs state))
          :let [{job :id n :attempt} t
                k [ws job n]
                ;; An admission given back (`unadmit!`) is let go once this state has moved past
                ;; it — the Job waits again, was admitted anew, or ended — so a new admission
                ;; starts it.
                _ (when-let [from (get-in @live [k :unadmitted])]
                    (when (or (not= :running (:status t))
                              (not= :running (get-in t [:machine :state]))
                              (not= from (:from (peek (get-in t [:machine :admissions])))))
                      (swap! live #(cond-> % (get-in % [k :unadmitted]) (dissoc k)))))]]
    (cond
      ;; a client Job's Attempt is its opener's to start (`nido.coordinator.agent`)
      (and (= :running (:status t)) (nil? (:owner t)) (d/attempt-awaited? t) (not (d/attempt-recorded? t))
           (not (contains? @live k)))
      (let [rdir (legacy-run-dir (job-dir root ws job) n)]
        (cond
          (.exists (io/file rdir "launched"))
          (when-not (retire-legacy! runner ws t rdir)
            (retry-converge! runner ws))

          ;; none starts on a unit an unknown holds, whose record the core would refuse: once
          ;; its conductor settles it, the commit that says so starts it
          ;; [effects-recorded-before-attempted-conductor-settles]
          (empty? (get-in state [:units (:unit t) :unknowns]))
          (launch! runner ws (cond-> (assoc t :unknowns-settled
                                            (or (get-in state [:units (:unit t) :unknowns-settled]) 0))
                               (:unit-of-work state) (assoc :unit-of-work true)))))

      (and (= :cancelled (:status t)) (:ended-by t) (contains? @live k))
      (end! runner k (:ended-by t)))))

(defn- settle!
  "End every live Attempt that has given its final answer: its executor has read it settled at
   every check for :settle-ms. The window runs from the first settled reading, so a child still
   writing to its output after the answer cannot hold it open. Output is read again only once it
   changes."
  [{:keys [live settle-ms] :as runner}]
  (let [now (System/currentTimeMillis)]
    (doseq [[[ws job n :as k] {:keys [executor dir ended-by read-at settled-since thread]}] @live
            :let [settled? (:settled? executor)]
            :when (and thread settled? (not ended-by))]
      (let [kept     (launch/kept-record (launch-key ws job) n)
            modified (:last-write-ms kept)]
        (when modified
          (let [since (if (= read-at modified)
                        settled-since
                        (when (try (settled? {:dir (str dir) :stdout (or (:stdout kept) "")})
                                   (catch Throwable t (report! (str "settling " k) t) false))
                          (or settled-since now)))]
            (if (and since (<= settle-ms (- now since)))
              (end! runner k :settled)
              (swap! live #(cond-> % (contains? % k)
                             (update k assoc :read-at modified :settled-since since))))))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start an executor that starts the Attempts committed state says the dispatcher admitted, after
   the commit, each through platform-launch, and submits each one's outcome. Options:
     :root                 the directory executors keep their Jobs' files under
     :executors            {executor-kw executor}
     :default-executor     the executor-kw a Job whose spec names none runs on
     :submit               (fn [envelope]) -> a promise of its outcome (`nido.core.writer/submit!`)
     :default-deadline-ms  an Attempt's start-to-close when its spec names none
     :settle-ms            how long an Attempt reads settled before it is ended
     :check-ms             how often Attempts are checked for that
                           (each defaulting to the policy's [:turn …])
   Feed it committed changes with `changed!`; a starting core hands it every open stream so."
  [{:keys [root executors default-executor submit default-deadline-ms settle-ms check-ms]
    :or {default-deadline-ms (policy/of [:turn :default-deadline-ms])
         settle-ms           (policy/of [:turn :settle-ms])
         check-ms            (policy/of [:turn :check-ms])}}]
  (let [runner {:root root :executors executors :default-executor default-executor :submit submit
                :default-deadline-ms default-deadline-ms :settle-ms settle-ms :check-ms check-ms
                :live (atom {})
                :states (atom {})         ; ws -> the newest state converged on
                :retrying (atom #{})      ; ws with a converge pass scheduled (`retry-converge!`)
                :seen (atom {})           ; ws -> the newest position converged on
                :queue (LinkedBlockingQueue.)
                :timer (doto (ScheduledThreadPoolExecutor.
                              1 (reify java.util.concurrent.ThreadFactory
                                  (newThread [_ r] (doto (Thread. r "nido-attempt-settle") (.setDaemon true)))))
                         (.setRemoveOnCancelPolicy true))}
        t (doto (Thread. ^Runnable (fn []
                                     (loop []
                                       (let [x (.take ^LinkedBlockingQueue (:queue runner))]
                                         (when-not (= ::stop x)
                                           (doseq [{:keys [ws state pos] :as c} x
                                                   ;; Never converged on a snapshot older than
                                                   ;; one it already converged on; a retry, on the
                                                   ;; newest it holds.
                                                   :let [retry? (::retry c)
                                                         state (if retry? (get @(:states runner) ws) state)]
                                                   :when (and (some? state)
                                                              (not (and pos (some-> (get @(:seen runner) ws) (> pos)))))]
                                             (when pos (swap! (:seen runner) update ws (fnil max pos) pos))
                                             (when-not retry? (swap! (:states runner) assoc ws state))
                                             (try (converge! runner ws state)
                                                  (catch Throwable e (report! (str "converging " ws) e))))
                                           (recur)))))
                         "nido-attempt-executor")
            (.setDaemon true) (.start))]
    (.scheduleWithFixedDelay ^ScheduledExecutorService (:timer runner)
                             ^Runnable (fn [] (try (settle! runner)
                                                   (catch Throwable e (report! "settling" e))))
                             (long check-ms) (long check-ms) TimeUnit/MILLISECONDS)
    (assoc runner :thread t)))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} changed!
  "Hand the executor a commit's changes [{:ws :state} ...] without blocking: it converges on them
   on its own thread, so this may be the writer's publish."
  [runner changes]
  (.put ^LinkedBlockingQueue (:queue runner) (vec changes))
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop executing. An Attempt this process launched is not ended here: a Job whose Launcher no
   longer runs is ended by the reaper, with its Enclosure."
  [runner]
  (.put ^LinkedBlockingQueue (:queue runner) ::stop)
  (.shutdownNow ^ScheduledExecutorService (:timer runner))
  nil)
