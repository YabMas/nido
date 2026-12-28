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
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.core.client :as client]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.executor.registry :as registry]
   [nido.platform.admission :as admission]
   [nido.platform.claude-accounts :as accounts]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch :as launch]
   [nido.platform.process :as nprocess]
   [nido.platform.sealed :as sealed]))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]]
                        [:or :int [:map {:closed true}
                                   [:refused [:enum :budget-undeclared :budget-unreadable]]
                                   [:budget {:optional true} :any]]]]}
  parse-budget-ms
  "A budget string like '30m', '45m', '2h' in milliseconds, or, as a value and never thrown, the
   refusal naming why there is none: {:refused :budget-undeclared} for an absent or blank one,
   {:refused :budget-unreadable :budget s} for one it cannot read.

   Never nil. It used to answer nil for an absent budget and — quietly — for an unparseable one
   too, and the sole reader armed a kill timer only `when budget-ms`: an agent launched with no
   budget, or with `1w`, or with `30 minutes`, ran until it finished or the machine did. A brake
   that silently is not there is worse than no brake, so its caller is handed the refusal and
   launches nothing on it."
  [s]
  (if (or (nil? s) (and (string? s) (str/blank? s)))
    {:refused :budget-undeclared}
    (or (when-let [[_ n unit] (re-matches #"(\d+)([smhd])" (str s))]
          ;; a figure too large for a long is unreadable, never thrown
          (try (Math/multiplyExact (Long/parseLong n)
                                   (long (case unit "s" 1000 "m" 60000 "h" 3600000 "d" 86400000)))
               (catch NumberFormatException _ nil)
               (catch ArithmeticException _ nil)))
        {:refused :budget-unreadable :budget s})))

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

(defn- follower
  "A follower of a call's output, which the launcher keeps in the Attempt's record: `feed!` hands
   it what was written since it last read, and it hands each complete line, as `line-fn` keeps it,
   to `out` — appended to a log, or echoed — asking `degenerate` (nil for none) of each line as it
   completes and of a line still being written each time it has grown by `watch-every`
   characters — blank lines run on into the line after them, so a whitespace run that spans
   newlines is asked about whole. `feed!` answers the first reason `degenerate` gives, after
   which nothing more is appended; `flush!` writes the unfinished last line."
  [out line-fn degenerate]
  (let [line (StringBuilder.) seg (StringBuilder.) asked-at (volatile! 0) why (volatile! nil)]
    {:feed!  (fn [^String chunk]
               ;; line by line, not character by character: an interpreted loop over a listing of
               ;; megabytes takes longer than stopping the watch waits for it
               (when-not @why
                 (let [sb (StringBuilder.)]
                   (loop [i 0]
                     (when-not @why
                       (let [nl (.indexOf chunk "\n" (int i))]
                         (if (neg? nl)
                           (let [rest (subs chunk i)] (.append line rest) (.append seg rest))
                           (let [piece (subs chunk i nl)
                                 _     (do (.append line piece) (.append seg piece))
                                 l     (str line)]
                             (.append sb (str (line-fn l) "\n"))
                             (.setLength line 0)
                             (if-let [w (when degenerate (degenerate (str seg)))]
                               (vreset! why w)
                               (do (if (str/blank? l) (.append seg \newline) (.setLength seg 0))
                                   (vswap! asked-at min (.length seg))))
                             (recur (inc nl)))))))
                   (when (and (not @why) degenerate (>= (- (.length seg) @asked-at) watch-every))
                     (if-let [w (degenerate (str seg))] (vreset! why w) (vreset! asked-at (.length seg))))
                   (when (pos? (.length sb)) (out (str sb)))))
               @why)
     :flush! (fn [] (when (and (not @why) (pos? (.length line))) (out (str line)) (.setLength line 0)))}))

(defn- call-env
  "The child's environment: this process's with the clutch it acts for (`nprocess/child-env` — a
   headless agent runs in a checkout outside the home, so its clutch reaches it only so), the
   caller's :env over it, the adapter's over both — a nil there removes the variable."
  [caller-env adapter-env]
  (merge (nprocess/child-env) (or caller-env {}) (or adapter-env {})))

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
                        degenerate                      :unavailable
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
      stalled    (assoc :stalled (str (name agent) " was stopped: it wrote nothing for " stalled))
      (= :failed status)
      (assoc :why (or (some-> (:result-text reading) str str/trim not-empty)
                      (:last-line reading)
                      (if (and schema (= :answered (:status reading)))
                        "it answered with no structured answer"
                        (str "exited " exit)))))))

(defn- stream-env
  "What tells a launch the Job `job` it runs as and the `stream` that Job is on, by one variable
   alone: NIDO_CORE_WORK for a UnitOfWork's, NIDO_CORE_WS for any other. The other is removed (nil),
   whoever set it, and so is a unit that is not of that stream: the unit named is this process's,
   `env` its environment, and only where `stream` is the one it runs on itself."
  [stream job env]
  (let [work? (client/unit-of-work-key? stream)]
    {"NIDO_CORE_JOB"  job
     "NIDO_CORE_WORK" (when work? stream)
     "NIDO_CORE_WS"   (when-not work? stream)
     "NIDO_CORE_UNIT" (when (and (not work?) (= stream (get env "NIDO_CORE_WS")))
                        (get env "NIDO_CORE_UNIT"))}))

;; ── the Job ──────────────────────────────────────────────────────────────────

(defn- opener
  "The Owner a call's Job is opened under and the stream it is opened on: the Owner the call names
   — `:owner`, a Job owner on the `:stream` it names, any other on its own stream — else the Job
   this process runs as (`NIDO_CORE_JOB`, on `NIDO_CORE_WS` or `NIDO_CORE_WORK`), else, for a call
   that says `:or-operator? true` — a person's verb run in no Job — its clutch's :operator Owner;
   nil when none."
  [{:keys [owner stream or-operator?]}]
  (if owner
    (when-let [k (or stream (when (not= :job (:kind owner)) (:id owner)))]
      {:owner owner :stream k})
    (let [job (not-empty (System/getenv "NIDO_CORE_JOB"))
          k   (or (not-empty (System/getenv "NIDO_CORE_WS")) (not-empty (System/getenv "NIDO_CORE_WORK")))]
      (cond (and job k)   {:owner {:kind :job :id job} :stream k}
            or-operator?  (let [k (client/operator-key)] {:owner {:kind :operator :id k} :stream k})))))

(defn- not-reached
  "A core client's answer `o` as the JobAnswer saying the core refused it or was not reached, or
   nil when it committed."
  [o]
  (cond (client/unavailable? o) {:answer :unreachable
                                 :cause (str (get-in o [:unavailable :message] "the core did not answer"))}
        (:refused o)            {:answer :core-refused :reason (or (get-in o [:refused :reason]) :refused)}
        (:error o)              {:answer :unreachable :cause (pr-str (:error o))}))

(defn ^{:malli/schema [:=> [:cat :string :string] :map]}
  recorder
  "The recorder port platform-launch is bound to while it starts an Attempt of client Job `job` on
   stream `k`, in a process outside the core: the Attempt's record committed through the core
   client, answered :committed with the commit's time, :refused or :unreachable. It confirms no
   Owner: an owned process is no client Job's Attempt."
  [k job]
  {:attempt (fn [{:keys [attempt enclosure bound]}]
              (let [o (client/command! k (str "attempt/" k "/" job "/" attempt)
                                       {:command :record-attempt :job job :attempt attempt
                                        :enclosure enclosure :bound bound})
                    e (first (:events o))]
                (cond
                  (client/unavailable? o) {:recorded :unreachable :cause (str (get-in o [:unavailable :message]))}
                  (:refused o)            {:recorded :refused :reason (or (get-in o [:refused :reason]) :refused)}
                  (:at e)                 {:recorded :committed :position (or (:position o) 0) :committed-at (:at e)}
                  :else                   {:recorded :unreachable :cause (pr-str o)})))
   :began   (fn [{:keys [enclosure]}]
              (admission/began! enclosure)
              {:recorded :committed})
   :owner   client/owner-recorded})

(def ^:private terminal-statuses #{:completed :failed :cancelled})

(def ^:private row-statuses
  "A terminal JobState, as an AccountingRow's :outcome names it, as the Job's :status reads it."
  {:succeeded :completed :failed :failed :cancelled :cancelled :aborted :cancelled})

(defn- retired-job
  "Client Job `job` of stream `k` as its AccountingRow records it, for a Job its stream no longer
   holds — one settled and retired since (`nido.core.domain/settled-client-jobs-held`), whether or
   not its opener ever read it held: {:id :status :machine {:state} :retired? true}; nil when no
   row of it is folded, ::unreachable when the core does not answer."
  [k job]
  (let [r (client/accounting 0 (inc (System/currentTimeMillis)) k)]
    (if (client/unavailable? r)
      ::unreachable
      (when-let [row (some #(when (and (= k (:ws %)) (= job (:job %))) %) (:rows r))]
        {:id job :status (row-statuses (:outcome row) :failed) :machine {:state (:outcome row)}
         :retired? true}))))

(defn- job-of
  "Job `job` of stream `k` as last committed — as its AccountingRow records it once its stream no
   longer holds it (`retired-job`) — nil when neither is, or ::unreachable."
  [k job]
  (let [r (client/state k)]
    (cond (client/unavailable? r)                 ::unreachable
          (contains? (get-in r [:state :jobs]) job) (get-in r [:state :jobs job])
          :else                                   (retired-job k job))))

(def ^:dynamic *poll-ms*
  "How often an opener reads its Job back while it waits for its admission or watches it run. A
   test seam: only a test binds it shorter."
  1000)

(def ^:private unreachable-for-ms
  "How long the core may go unanswering while an opener waits on it before it gives up."
  (* 5 60 1000))

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe :map]]}
  job-end
  "How client Job `job` of stream `k` ended, as the core committed it, for a reader that did not
   open it: {:state :why :ran?} — its terminal JobState, the reason the core recorded in one word or
   nil, and whether an Attempt of it was begun, true where the core no longer tells. nil while it
   has not ended, or where the core did not say."
  [k job]
  (let [t (try (job-of k job) (catch Throwable _ nil))]
    (when (and (map? t) (terminal-statuses (:status t)))
      {:state (or (get-in t [:machine :state]) (:status t))
       :why   (some-> (or (get-in t [:detail :reason]) (:ended-by t) (get-in t [:machine :ended-by])) name)
       :ran?  (boolean (or (:retired? t) (seq (get-in t [:machine :attempts]))))})))

(defn- await-admitted
  "Wait until client Job `job` of stream `k` is admitted — its machine began an Attempt — or ends:
   :admitted, {:ended <status>} — with :never-fits, the gate's words, where it was refused as a
   request the host could never cover — or {:unreachable cause} once the core has not answered for
   `unreachable-for-ms`. Waiting on capacity is waiting, never a refusal: a Starved Job is admitted
   once its Requests fit."
  [k job]
  (loop [silent-since nil]
    (let [t (job-of k job) now (System/currentTimeMillis)]
      (cond
        ;; a Job neither held nor recorded by a row is waited on as a core that does not answer
        (or (= ::unreachable t) (nil? t))
        (if (and silent-since (> (- now silent-since) unreachable-for-ms))
          {:unreachable (if (nil? t)
                          "the core held no such Job, nor a row of it, while it waited to be admitted"
                          "the core stopped answering while the Job waited to be admitted")}
          (do (Thread/sleep (long *poll-ms*)) (recur (or silent-since now))))
        ;; its committed JobState where it has one: an Aborted Job's public status reads
        ;; :cancelled, and Aborted is a state of its own [one-job-machine]
        (terminal-statuses (:status t)) (cond-> {:ended (if (= :aborted (get-in t [:machine :state])) :aborted (:status t))}
                                          (= :never-fits (get-in t [:detail :reason]))
                                          (assoc :never-fits (str (get-in t [:detail :why]))))
        (seq (get-in t [:machine :attempts])) :admitted
        :else (do (Thread/sleep (long *poll-ms*)) (recur nil))))))

(defn- admitted
  "`await-admitted`, this process's own allocation standing aside meanwhile (`admission/stand-aside`):
   what it has reserved and not used never holds back the start its Job waits behind."
  [k job]
  (admission/stand-aside (fn [_] (await-admitted k job))))

(defn- end-job!
  "Record client Job `job` of stream `k` ended as `outcome`, its Attempt ended as `launched` where
   one ran and with `output` once it succeeded; whatever the core answers — a Job its owner's end
   already ended is refused, and that is the Job's word."
  [k job outcome launched output & [measured]]
  (client/command! k (str "outcome/" k "/" job "/1")
                   (cond-> {:command :record-outcome :job job :attempt 1 :outcome outcome}
                     launched (assoc :launched launched)
                     (= :completed outcome) (assoc :output output)
                     measured (assoc :measured measured))))

(defn- measured
  "What was measured of a client Job's ended Attempt, for its AccountingRow: the tokens its
   provider's report names (`report` :tokens, by model and kind), the conversation it ran in
   (`report` :session-id) and what its Enclosure's driver sampled of it while it lived and at its
   end, as the launcher kept it (`kept` :usage)."
  [report kept]
  (let [usage (:usage kept)]
    (cond-> {:tokens (or (:tokens report) {})}
      (:session-id report) (assoc :conversation (str (:session-id report)))
      (seq usage)          (assoc :usage usage))))

(defn- read-kept
  "What `caller`'s adapter reads of an agent call's own output as the launcher kept it (`kept`
   :stdout), or nil when nothing was kept or it does not read: a call that threw before its log
   was read still ran, and its tokens are read here [every-attempt-is-metered]."
  [caller kept]
  (when-let [out (and caller (not-empty (:stdout kept)))]
    (try (let [f (fs/create-temp-file {:prefix "nido-kept-" :suffix ".log"})]
           (try (spit (str f) out)
                ((:read-call caller) (str f) 0)
                (finally (fs/delete-if-exists f))))
         (catch Throwable _ nil))))

(defn- ended-state
  "The JobState an ended Attempt's Outcome, as nido read it, leaves its Job in: :cancelled when its
   owner's end or its review claim's lapse stopped it, :aborted on a clock, else :failed — a stream
   nido stopped as degenerate among them."
  [{:keys [ended]} cancelled? degenerate?]
  (cond cancelled?                                   :cancelled
        (= :clock ended)                             :aborted
        (and (= :on-request ended) (not degenerate?)) :cancelled
        :else                                        :failed))

(defn- committed-end
  "The JobState client Job `job` of stream `k` was committed ended in other than completed, read
   back once nido recorded its completion: :aborted or :failed where its record says so,
   :cancelled for a Job its owner's end cancelled — the core then records the completion as the
   Attempt's exit alone, or refuses it. nil where the Job reads completed, or cannot be read."
  [k job]
  (let [t (try (job-of k job) (catch Throwable _ nil))]
    (cond (not (map? t))                              nil
          (= :completed (:status t))                  nil
          (= :aborted (get-in t [:machine :state]))   :aborted
          (= :failed (:status t))                     :failed
          (= :cancelled (:status t))                  :cancelled
          :else                                       nil)))

(defn- as-committed
  "JobAnswer `answer` for client Job `job` of stream `k`, whose Attempt ended as `outcome`, read
   against the state the core committed once nido recorded its end: the Job's word wins where the
   core ended it otherwise first — a completion is no success where it was already cancelled,
   aborted or failed, and an end nido read as failed is the core's :aborted or :cancelled where the
   core so ended it."
  [k job answer outcome]
  (let [st (committed-end k job)]
    (cond
      (nil? st) answer
      (= :succeeded (:answer answer)) {:answer :ended :job job :state st :outcome outcome}
      (and (= :ended (:answer answer)) (#{:aborted :cancelled} st) (not= st (:state answer)))
      (assoc answer :state st)
      :else answer)))

(defn- launch-key [k job] (str k "/" job))

(defn- contained?
  "Whether the Job of agent call `call` gets a container that holds it to reading: a :read-only call
   where a Job's Enclosure is a container. Its adapter is told so, and what it says the call must
   write all the same is all the container lets it write."
  [call]
  (and (= :read-only (:tools call))
       (= :container (:driver (enclosure/make {:kind :job :id "reads"} :job {})))))

(defn- prepare!
  "Everything up to the start of call `call`'s process, any step of which a full disk or a missing
   dir can refuse: {:argv :stdin :line :env :log-from}, with :reads-only where its container is to
   hold it to reading, or {:refused why}. A command call's argv is its own."
  [{:keys [out-path fresh-log? err-file] :as call} caller log-path agent]
  (if-let [argv (:argv call)]
    {:argv argv :log-from 0}
    (try
      (let [{:keys [argv refused] :as argv-of} ((:call-argv caller) (assoc call :log-path log-path
                                                                                :contained? (contained? call)))]
        ;; The log's and stderr's directories, made here: nothing else writes into a run's directory
        ;; before its first launch.
        (doseq [f [log-path err-file] :when f] (fs/create-dirs (fs/parent (fs/absolutize f))))
        ;; What a caller reads after the call is this call's or absent, never an earlier one's left
        ;; in place by a call that wrote nothing.
        (when out-path (fs/delete-if-exists out-path))
        (when fresh-log? (fs/delete-if-exists log-path))
        (if refused
          {:refused refused}
          (do (doseq [f (:clears argv-of)] (fs/delete-if-exists f))
              (doseq [[path content] (:files argv-of)]
                ;; beside the log, where a Job can write, and partly the Job's words: led nowhere
                (sealed/write-new! path content))
              ;; Where this call's stream starts in a log earlier calls may have written: its report
              ;; is read from here on, never from a previous call's output.
              (assoc argv-of :log-from (if (fs/exists? log-path) (fs/size log-path) 0)))))
      (catch Exception e
        {:refused (str "could not set up the call to " (name agent) ": " (ex-message e))}))))

(def ^:dynamic *readmit-ms*
  "How long an opener waits before it starts its Job's Attempt again, the host's gate not having
   admitted it before its record. A test seam: only a test binds it shorter."
  30000)

(defn- start-admitted!
  "Start client Job `job` of stream `k`'s Attempt — `start` (fn [job recorder]) starts Job `job`'s
   Attempt through recorder port `recorder` — and, for as long as the core refuses its record
   because the host's gate did not admit it at once (`:not-admitted`), start it again as a fresh
   Job: `reopen!` (fn [job]) ends Job `job`, which committed nothing, waits `*readmit-ms*`, opens
   the call's next Job and awaits its admission, answering {:job <its id>} or, where none was
   admitted, {:answer <the call's answer>}. Waiting is bounded by no budget of the call's: the
   refused Job is ended rather than held admitted, so the dispatcher's budget — which counts a
   Job's admissions — never runs over the wait, and the budget arms afresh over the Job that is
   admitted and starts [waiting-spends-no-wall-clock-agent], so a call held longer than its budget
   still runs it whole. Answers {:job <the Job that started, or whose start was answered> :st
   <the start's answer>}, or {:answer …} from `reopen!`."
  [start k job reopen!]
  (loop [job job]
    (let [refusal (volatile! nil)
          st (start job (update (recorder k job) :attempt
                                (fn [f] (fn [a] (let [r (f a)]
                                                  (vreset! refusal (when (= :refused (:recorded r)) (:reason r)))
                                                  r)))))]
      (if (and (not (:started st)) (= :unrecorded (:refused st)) (= :not-admitted @refusal))
        (let [r (reopen! job)]
          (if (:job r) (recur (:job r)) r))
        {:job job :st st}))))

(def ^:dynamic *gone-retry-ms*
  "How long after a try that did not confirm that nothing of an unanswered start is left the next is
   made."
  5000)

(defn- until-over!
  "Wait until `try!`, a no-argument call, answers {:over true} of client Job `job` of stream `k`'s
   Attempt, so its Job is recorded over only then. Reported stuck once, when the first try confirms
   nothing, and what holds it said then, after `said`, and whenever the reason changes. No budget
   bounds it, and an interrupt of the caller is kept until it is done."
  [k job said try!]
  (let [interrupted (volatile! false)]
    (loop [told nil]
      (when-let [{:keys [enclosure why]} (let [r (try!)] (when-not (:over r) r))]
        (when (not= why told)
          (println (str said ": " (launch/held-for enclosure why))))
        (when-not told
          (try (client/command! k (str "stuck/" k "/" job "/1")
                                {:command :record-stuck :job job :attempt 1 :reason :will-not-exit})
               (catch Throwable _ nil)))
        (try (Thread/sleep (long *gone-retry-ms*))
             (catch InterruptedException _ (vreset! interrupted true)))
        (recur why)))
    (when @interrupted (.interrupt (Thread/currentThread)))))

(defn- await-gone!
  "Wait until it is confirmed that nothing of client Job `job` of stream `k`'s Attempt, whose start —
   in Enclosure `enclosure`, where it is known — was never answered for, runs or will
   (`launch/end-unanswered!`)."
  [k job enclosure]
  (until-over! k job (str "the start of " (launch-key k job) " was not answered")
               #(launch/end-unanswered! (launch-key k job) 1 enclosure)))

(defn- ended-whole
  "`outcome` of client Job `job` of stream `k`'s Attempt, once nothing of it runs: one that did not
   exit on its own was ended, which counts only when it is confirmed (`launch/end-ended!`)."
  [k job outcome]
  (when (not= :exited (:ended outcome))
    (until-over! k job (str (launch-key k job) " was ended") #(launch/end-ended! (launch-key k job) 1 nil)))
  outcome)

(defn- watch!
  "Watch the running Attempt of client Job `job` of stream `k`, awaited on `awaiting`: every
   `*poll-ms*` hand `feed!` what its output gained, and interrupt `awaiting` — which ends the
   Attempt with its tree — when its output turns degenerate (setting `degenerate`) or the core
   reads the Job cancelled, its owner having ended (setting `cancelled`) — or Aborted, its budget
   spent as the dispatcher counts it (setting `aborted`), which its public status also reads
   :cancelled. Answers a fn that stops the watch and hands `feed!` the rest of the output; once it
   returns `feed!` is not called again."
  [k job ^Thread awaiting feed! degenerate cancelled aborted]
  (let [stop?  (volatile! false)
        seen   (volatile! 0)
        done?  (volatile! false)
        lock   (Object.)
        lkey   (launch-key k job)
        ;; One drain at a time, and none once the last has run: the follower is not safe to feed
        ;; from two threads, and what its caller flushes and reads after the stop must be whole.
        drain! (fn [last?]
                 (locking lock
                   (when-not @done?
                     (when last? (vreset! done? true))
                     (let [out (or (:stdout (launch/kept-record lkey 1)) "")]
                       (when (> (count out) @seen)
                         (let [chunk (subs out @seen)]
                           (vreset! seen (count out))
                           (when-let [why (feed! chunk)]
                             (when (compare-and-set! degenerate nil why) (.interrupt awaiting)))))))))
        _ (doto (Thread. ^Runnable
                         (fn []
                           (loop [n 0]
                             (when-not @stop?
                               (try (drain! false)
                                    ;; the Job read back every fifth pass: its owner's end cancels it
                                    (when (zero? (mod n 5))
                                      (let [t (job-of k job)]
                                        (when (and (map? t) (= :cancelled (:status t)))
                                          ;; never once stopped: the awaiting thread is past it
                                          (locking lock
                                            (when (and (not @done?)
                                                       (compare-and-set! (if (= :aborted (get-in t [:machine :state]))
                                                                           aborted cancelled)
                                                                         false true))
                                              (.interrupt awaiting))))))
                                    (catch Throwable _ nil))
                               (try (Thread/sleep (long *poll-ms*)) (catch InterruptedException _ nil))
                               (recur (inc n)))))
                         (str "nido-follow-" job))
            (.setDaemon true) (.start))]
    ;; The watching thread is neither interrupted nor joined: an interrupt landing in its drain
    ;; would lose what that drain had taken, and a join gives up. The last drain waits for any drain
    ;; still running, and after it the watch feeds and interrupts nothing; the thread ends at its
    ;; next pass.
    (fn [] (vreset! stop? true)
      (try (drain! true) (catch Throwable _ nil)))))

(defn- answer-of
  "The JobAnswer for client Job `job` whose Attempt ended as `outcome` with `report`, nido having
   recorded it; :succeeded with the report as its typed output once it answered."
  [job outcome report cancelled? degenerate?]
  (if (and (= :answered (:status report)) (not cancelled?))
    {:answer :succeeded :job job :output report}
    {:answer :ended :job job :state (ended-state outcome cancelled? degenerate?) :outcome outcome}))

(defn- keep-launch!
  "Keep the :agent-launch record of the call that ran on `agent` as `loop-launch` and answered
   `answer`, started at `started` and ended at `ended` (epoch ms), on that loop's stream. Never
   throws: a record that could not be kept is said on stderr, and the launch it is of stands."
  [{:keys [project loop stage round role attempt]} agent answer started ended]
  (try
    (cond
      (not (and project loop (keyword? stage) (int? round) role attempt))
      (binding [*out* *err*]
        (println "nido: a launch of loop" loop "named no stage, round, role or attempt — not kept"))

      (not (records/append-loop! (records/loop-key project loop)
                                 [{:kind         :agent-launch
                                   :loop         (str loop)
                                   :launch       (str (random-uuid))
                                   :conversation (some-> (get-in answer [:output :session-id]) str)
                                   :provider     (or (get-in answer [:output :agent]) agent)
                                   :stage        stage
                                   :round        round
                                   :role         role
                                   :attempt      attempt
                                   :started-at   started
                                   :ended-at     ended
                                   :outcome      (case (:answer answer)
                                                   :succeeded (get-in answer [:output :status] :answered)
                                                   ;; its committed JobState first: Aborted — on any
                                                   ;; clock, its heartbeat's included — is :timed-out
                                                   :ended (if (or (= :aborted (:state answer))
                                                                  (= :clock (:ended (:outcome answer))))
                                                            :timed-out
                                                            :failed)
                                                   :failed)}]))
      (binding [*out* *err*]
        (println "nido: the launch record of loop" loop "did not reach its stream in time")))
    (catch Throwable t
      (binding [*out* *err*]
        (println "nido: the launch record of loop" loop "was not kept -" (ex-message t))))))

(defn ^{:malli/schema [:=> [:cat :map] :JobAnswer]}
  launch!
  "Open a Job of a named JobType for one agent call, have the core admit it, start its Attempt
   through platform-launch in this process and await it. Blocks.

   The Job is owned by the calling Job — the one this process runs as (`NIDO_CORE_JOB`, on
   `NIDO_CORE_WS` or `NIDO_CORE_WORK`) — or by the Owner the call names (`:owner`, with `:stream`
   for a Job owner), and opened on that Owner's stream under the call's `:job-type` (default the
   review role its `:loop-launch` names, else :agent-call). Its :budget is the call's own; no clock
   of its caller's cuts it, and a Job owned by another is ended when that one ends: the core
   cancels it, this call stops awaiting it and its Enclosure is reaped [owner-ends-enclosure-ends].
   It waits Pending or Starved until the dispatcher admits it — the machine's memory is among its
   Requests. Its Attempt runs in an Enclosure of its own, bound to this process as its Launcher,
   under its budget as its start-to-close and the call's :idle as its heartbeat.

   Nothing the agent starts may outlive the call — nobody is left to come back to a headless run —
   so its adapter offers it no background tasks and no self-scheduling, and lifts the provider's
   own idle ceiling on pending work: the budget and the :idle are its clocks.

   `call`, provider-neutral:
     :agent          the agent to run (default: the one a turn runs on by default)
     :job-type       the JobType it runs as
     :owner :stream  the Owner it is opened under, when not the calling Job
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
     :hooks          the hook entries a :full call carries, by event
     :model          a tier (:light, :strong) or a model's name from configuration
     :session-id     the resume handle, recorded under or — :resume? — continued
     :budget         REQUIRED. \"30m\" / \"2h\"; absent or unreadable is refused before anything is
                     opened
     :idle           optional, \"15m\": the Attempt is ended once its output has not grown for this
                     long — unless its adapter reads the log as ending in the agent's concluding
                     message (its caller's :concluded?): the agent is writing its answer, and its
                     budget alone ends it
     :out-file       the log this call's stream goes to, instead of the run's shared agent.log
     :fresh-log?     start the log empty rather than appending to what earlier calls wrote
     :err-file       where stderr goes, copied from the Attempt's record once it ends
     :env            extra environment, under the adapter's
     :caps           caps of its :job Enclosure over the class's own (`nido.platform.enclosure/make`)
     :cpu            the centicores (100 is one core) it requests of the machine, for a command
                     that knows its own parallelism — a test suite its shards; absent, its
                     JobType's figure
     :memory         the bytes it requests of the machine, for a command that knows what it takes
                     beyond its own Enclosure — a CI, whose containers are the runtime's; absent,
                     its kind's measured peak
     :or-operator?   with no :owner and run in no Job, open it under its clutch's :operator Owner
                     — what a person's verb does
     :quiet?         a command's output is not echoed (it is read back from :out-file)
     :tell-job?      false: the launch is not told its Job (NIDO_CORE_JOB and its stream), as a
                     test suite running over a core of its own must not be; every other launch,
                     an agent's or a command's, is, so what it opens is owned by it
     :on-start       (fn [started]) called with the Attempt's Started once it runs — its
                     :enclosure, which a caller that must end it at once ends
     :on-open        (fn [{:keys [stream job]}]) called with the Job each time the core took one
                     for this call, before it is admitted: how a caller names it to whoever reads
                     its end once this process is gone (`job-end`); what it throws is ignored
     :argv           a command to run instead of an agent: no adapter, its output echoed to this
                     process's stdout (and kept at :out-file where one is named), and the Job it
                     runs as is told it in NIDO_CORE_JOB, so what runs inside it opens its own Jobs
                     under it; it answered once it exited 0

   Answers a JobAnswer, a value and never thrown: :succeeded with the call's report as its typed
   output once the agent answered — :status :answered, with what the adapter read (:answer,
   :result-text, :num-turns, :session-id, :tool-calls, :usage, …), :exit-code, :agent and
   :log-path; :ended with the Job's other terminal state and the Outcome its Attempt ended with —
   the adapter's reading of it is `read-log`'s; or that nothing ran: :budget-refused,
   :core-refused (a lapsed review claim among the reasons — none is opened once the claim it runs
   under lapsed, and one running is ended when it lapses), :unreachable or :not-started.

   A call a review loop makes is handed `:loop-launch`, the loop launch it is —
   {:project :loop :stage :round :role :attempt}. As it ends, and before it answers, it keeps one
   :agent-launch record on that loop's stream (`nido.coordinator.record.records/append-loop!`):
   the conversation its provider started, the agent it ran on, when it started and ended, and
   how it ended. A record that cannot be kept never fails the call."
  [{:keys [loop-launch] :as call}]
  (let [started (System/currentTimeMillis)
        agent   (call-agent (:agent call))
        budget  (parse-budget-ms (:budget call))
        idle    (some-> (:idle call) parse-budget-ms)
        answer
        ;; Whatever throws before the Job's own try is reached — the core client interrupted while
        ;; it waits out a restart, an Owner that could not be recorded — is said as a value too,
        ;; the Job it may have opened ended.
        (try
        (cond
          (map? budget) {:answer :budget-refused :refused (:refused budget)}
          (map? idle)   {:answer :budget-refused :refused (:refused idle)}
          (activity/lapsed?) {:answer :core-refused :reason :review-claim-lapsed}
          ;; A caller's mistake is said as a value too, before anything is opened: an agent nobody
          ;; installed, or no log to read the report from.
          (and (nil? (:argv call)) (nil? (registry/caller agent)))
          {:answer :core-refused :reason :unknown-agent}
          (and (nil? (:argv call)) (nil? (:out-file call)) (nil? (:run-id call)))
          {:answer :core-refused :reason :no-log}
          :else
          (if-let [{:keys [owner stream]} (opener call)]
            (let [_        (when (= :operator (:kind owner)) (client/open-operator!))
                  command? (some? (:argv call))
                  caller   (when-not command? (caller-of agent))
                  log-path (or (:out-file call) (when (:run-id call) (cstate/run-agent-log (:run-id call)))
                               (when-not command?
                                 (throw (ex-info "a call needs a :run-id or an :out-file for its log"
                                                 {:reason :no-log}))))
                  type     (or (:job-type call) (:role loop-launch) (if command? :command :agent-call))
                  new-job  #(str (name type) "-" (subs (str (random-uuid)) 0 8))
                  job      (new-job)
                  told     (fn [job opened]
                             (when-let [f (:on-open call)]
                               (when-not (not-reached opened)
                                 (try (f {:stream stream :job job}) (catch Throwable _ nil))))
                             opened)
                  open!    (fn [job]
                             (told job (client/command! stream (str "open/" stream "/" job)
                                            (cond-> {:command :open-job :job job :type type :owner owner
                                                     :budget-ms budget
                                                     ;; the opener awaits it: gone before its
                                                     ;; Attempt is recorded, the reaper ends it
                                                     :launcher (launch/launcher)
                                                     :spec (if command?
                                                             {:argv (vec (:argv call))}
                                                             {:agent agent :log-path log-path})}
                                              ;; the review loop it is part of, which its row is
                                              ;; attributed by
                                              loop-launch (assoc :review (select-keys loop-launch [:loop :round :role :attempt]))
                                              (pos-int? (:cpu call)) (assoc :cpu (:cpu call))
                                              (pos-int? (:memory call)) (assoc :memory (:memory call))
                                              ;; the cap of the :job Enclosure it will start in,
                                              ;; what the machine's gate requests for a kind it
                                              ;; holds no measurement of [request-is-the-kinds-peak]
                                              (pos-int? (get-in call [:caps :memory]))
                                              (assoc :memory-cap (get-in call [:caps :memory]))))))
                  opened   (try (open! job)
                                    (catch Throwable e
                                      ;; it may have committed before the client gave up on it
                                      (try (end-job! stream job :cancelled nil nil) (catch Throwable _ nil))
                                      (throw e)))]
              (or (not-reached opened)
                  (let [ended (volatile! false)
                        ;; the call's current Job: a fresh one replaces a Job the host's gate did
                        ;; not admit at its start (`start-admitted!`)
                        jobv  (volatile! job)
                        ;; the Claude account a container's agent ran under, to mark spent where
                        ;; the account refused it
                        account (volatile! nil)
                        ;; whether that account's refusal was charged: a throw after the Attempt
                        ;; ran charges it once, never twice (r8-sessions N5)
                        charged (volatile! false)
                        ;; what the adapter read of the Attempt, once it has: a throw after it
                        ;; still meters the tokens and conversation it named
                        readv (volatile! nil)
                        ;; how the Attempt ended, once it has: a throw after it still answers
                        ;; the Job's terminal state and that Outcome, never that nothing ran
                        ranv  (volatile! nil)
                        ;; the Attempt's Started, once it started: a throw after it — its
                        ;; :on-start, its awaiting — ends that Attempt and answers how it ended
                        stv   (volatile! nil)
                        ;; the end last asked to be recorded: what the last way out records when
                        ;; every try of it threw, its meter with it
                        endv  (volatile! nil)
                        ;; Ended only once the core answered: recording an end can throw — the
                        ;; client interrupted as it waits out a restart — and is then made once
                        ;; more, under the same key, so an end that did commit is answered as it
                        ;; was. An interrupt met here is kept for the caller, never spent on
                        ;; losing the Attempt's meter [a-one-shot-call-is-metered-however-it-ends].
                        end!  (fn [outcome launched output & [m]]
                                (vreset! endv [outcome launched output m])
                                (let [interrupted (volatile! (Thread/interrupted))
                                      record!     #(end-job! stream @jobv outcome launched output m)]
                                  (try
                                    (let [o (try (record!)
                                                 (catch Throwable e
                                                   (when (or (Thread/interrupted) (instance? InterruptedException e))
                                                     (vreset! interrupted true))
                                                   (record!)))]
                                      (vreset! ended true)
                                      o)
                                    (finally (when @interrupted (.interrupt (Thread/currentThread)))))))
                        ;; The Job `old` whose start the host's gate refused is ended, so its
                        ;; admission stops counting against the budget, and after `*readmit-ms*`
                        ;; the call opens its next Job and awaits its admission.
                        reopen! (fn [old]
                                  (end-job! stream old :cancelled nil nil)
                                  (Thread/sleep (long *readmit-ms*))
                                  (let [nj (new-job)
                                        o  (open! nj)]
                                    (if-let [a (not-reached o)]
                                      (do (vreset! ended true) a)
                                      (let [_   (vreset! jobv nj)
                                            adm (admitted stream nj)]
                                        (cond
                                          (:unreachable adm) {:answer :unreachable :cause (:unreachable adm)}
                                          (:ended adm)       (do (vreset! ended true)
                                                                 {:answer :ended :job nj
                                                                  :state (case (:ended adm) :failed :failed :aborted :aborted :cancelled)})
                                          :else              {:job nj})))))]
                    (try
                      (let [adm (admitted stream job)]
                        (cond
                          (:unreachable adm) {:answer :unreachable :cause (:unreachable adm)}
                          (:never-fits adm)  (do (vreset! ended true)
                                                 {:answer :not-started :job job :refused :never-fits :because (:never-fits adm)})
                          (:ended adm)       (do (vreset! ended true)
                                                 {:answer :ended :job job
                                                  :state (case (:ended adm) :failed :failed :aborted :aborted :cancelled)})
                          :else
                          (let [{:keys [argv stdin line refused log-from reads-only] adapter-env :env}
                                (prepare! call caller log-path agent)]
                            (if refused
                              (do (end! :failed nil nil)
                                  {:answer :not-started :job job :refused :host-refused :because refused})
                              (let [started (start-admitted!
                                             (fn [job rec]
                                              (let [lkey (launch-key stream job)
                                                    enc  (enclosure/make {:kind :job :id lkey} :job
                                                                         {:caps (cond-> (or (:caps call) {})
                                                                                  reads-only (assoc :reads-only reads-only))})
                                                    ;; a container reads no Keychain: its agent is
                                                    ;; handed the current account's token
                                                    acct (when (= :container (:driver enc))
                                                           (accounts/for-call (System/currentTimeMillis)))]
                                              (vreset! account (:account acct))
                                              (binding [launch/*recorder* rec]
                                              (launch/start-attempt!
                                               (cond-> {:id lkey :attempt 1 :argv (vec argv)
                                                        :dir (str (fs/absolutize (or (:cwd call) ".")))
                                                        ;; A launch is the Job, a command's and an
                                                        ;; agent's alike: what runs inside it opens
                                                        ;; its own Jobs under it, never under the
                                                        ;; Job that launched it [an-agent-in-a-scope-of-its-own].
                                                        :env (cond-> (call-env (:env call) adapter-env)
                                                               ;; named, so the core hands its token to
                                                               ;; the container where this process
                                                               ;; reaches no secrets
                                                               acct (assoc "NIDO_CLAUDE_ACCOUNT" (:account acct)
                                                                           "CLAUDE_CODE_OAUTH_TOKEN" (:token acct))
                                                               (not= false (:tell-job? call))
                                                               (merge (stream-env stream job (System/getenv))))
                                                        :timeouts (cond-> {:start-to-close budget}
                                                                    idle (assoc :heartbeat idle))}
                                                 (string? stdin) (assoc :stdin stdin))
                                               enc))))
                                             stream job reopen!)
                                    {job :job st :st} started
                                    lkey    (when job (launch-key stream job))]
                                (cond
                                 (:answer started) started
                                 (not (:started st))
                                  (do (when (:may-run st) (await-gone! stream job (:may-run st)))
                                      (when-not (= :unrecorded (:refused st)) (end! :failed nil nil))
                                      {:answer :not-started :job job :refused (:refused st)
                                       :because (:because st)})
                                 :else
                                  (let [_          (vreset! stv st)
                                        _          (when-let [f (:on-start call)] (f st))
                                        degenerate (atom nil)
                                        cancelled  (atom false)
                                        aborted    (atom false)
                                        lapsed     (atom false)
                                        me         (Thread/currentThread)
                                        ;; the caller's, whichever thread the output is fed on
                                        caller-out *out*
                                        sink       (fn [^String x]
                                                     (when log-path (spit log-path x :append true))
                                                     ;; a command's output is its caller's to see
                                                     (when (and command? (not (:quiet? call)))
                                                       (binding [*out* caller-out] (print x) (flush))))
                                        {:keys [feed! flush!]} (follower sink (or line identity)
                                                                         (:degenerate caller))
                                        stop-watch (watch! stream job me feed! degenerate cancelled aborted)
                                        unlapse    (activity/on-lapse! #(do (reset! lapsed true) (.interrupt me)))
                                        outcome    (try (launch/await-outcome!
                                                             st
                                                             ;; an agent that has said what it found
                                                             ;; and is writing its answer unstreamed
                                                             ;; is no stall: its budget alone ends it
                                                             {:quiet-excused? (when (and log-path (:concluded? caller))
                                                                                #((:concluded? caller) (str log-path)))})
                                                        (finally (Thread/interrupted) (unlapse) (stop-watch)
                                                                 (Thread/interrupted)))
                                        ;; Ended because the dispatcher spent its budget: the
                                        ;; Attempt's own start-to-close in all but who saw it first
                                        ;; [review-runs-inside-a-wall-clock].
                                        outcome    (if (and @aborted (not= :clock (:ended outcome)))
                                                     {:ended :clock :clock :start-to-close}
                                                     outcome)
                                        _          (ended-whole stream job outcome)
                                        _          (vreset! ranv {:outcome outcome :cancelled? @cancelled
                                                                  :degenerate? (some? @degenerate)})
                                        _          (flush!)
                                        kept       (launch/kept-record lkey 1)
                                        ;; stderr to its own file where the call names one, else
                                        ;; after the stream in the log: a vendor's refusal printed
                                        ;; there is where its adapter reads it
                                        _          (try (if-let [f (:err-file call)]
                                                          (spit f (or (:stderr kept) ""))
                                                          (when (and log-path (seq (:stderr kept)))
                                                            (spit log-path (:stderr kept) :append true)))
                                                        (catch Exception _ nil))
                                        exit       (if (= :exited (:ended outcome)) (:exit outcome) -1)
                                        reading    (if command?
                                                     {:status (if (zero? exit) :answered :failed)}
                                                     (try ((:read-call caller) log-path log-from)
                                                          (catch Exception e
                                                            {:status :failed
                                                             :result-text (str "could not read " (name agent)
                                                                               "'s output: " (ex-message e))})))
                                        _          (vreset! readv reading)
                                        report     (settle reading
                                                           {:exit exit :agent agent :schema (:schema call)
                                                            :session-id (:session-id call) :log-path log-path
                                                            :timed-out? (= :clock (:ended outcome))
                                                            :stalled (when (= {:ended :clock :clock :heartbeat} outcome)
                                                                       (:idle call))
                                                            :lapsed? @lapsed :degenerate @degenerate})
                                        report     (if (and (:out-path call) (= :answered (:status report)))
                                                     (try (write-answer! (:out-path call) (:answer report)) report
                                                          (catch Exception e
                                                            (assoc report :status :failed
                                                                   :why (str "could not keep its answer at "
                                                                             (:out-path call) ": " (ex-message e)))))
                                                     report)
                                        answer     (answer-of job outcome report @cancelled (some? @degenerate))]
                                    (when-let [a @account]
                                      (when-let [r (when-not command? (accounts/refusal-of report))]
                                        (vreset! charged true)
                                        ;; a list of accounts that cannot be read takes no mark,
                                        ;; and costs the call nothing of what it answers
                                        (try (accounts/spent! a (:until r) (:why r))
                                             (catch Exception e
                                               (println (str "warning: account " a " was not marked spent: "
                                                             (ex-message e)))))))
                                    ;; the core keeps what says how it went, never the transcript
                                    (end! (if (= :succeeded (:answer answer)) :completed
                                              (if (= :cancelled (:state answer)) :cancelled :failed))
                                          outcome (select-keys report [:status :agent :session-id :exit-code
                                                                       :num-turns :usage])
                                          (measured reading kept))
                                    ;; its outcome recorded, what is kept of it past its end goes
                                    (launch/release! lkey 1)
                                    ;; a completion is no success where the Job had already ended —
                                    ;; cancelled or aborted — before it was recorded: its committed
                                    ;; state is the Job's word
                                    (as-committed stream job answer outcome))))))))
                      ;; Whatever throws once the Job is open — a spec platform-launch could not
                      ;; write, a log it could not read — ends the Job and is said as a value.
                      (catch Throwable e
                        ;; an Attempt that ran before the throw is metered all the same: its
                        ;; tokens and its Enclosure's usage, as the launcher kept them
                        ;; [every-attempt-is-metered]
                        (let [ran (or @ranv
                                      ;; started, but the throw came before its end was read: it
                                      ;; is ended here with its tree, and how it ended answered
                                      (when-let [st @stv]
                                        (let [o (try (.interrupt (Thread/currentThread))
                                                     (launch/await-outcome! st)
                                                     (catch Throwable _ {:ended :on-request})
                                                     (finally (Thread/interrupted)))]
                                          (ended-whole stream @jobv o)
                                          {:outcome o
                                           ;; ended at nido's request because the call threw
                                           :state (if (= :on-request (:ended o))
                                                    :failed
                                                    (ended-state o false false))})))
                              ;; thrown with its start not answered for: over once nothing of it is left
                              _ (when (and (not ran) (not @ended) (launch/start-open? (launch-key stream @jobv) 1))
                                  (await-gone! stream @jobv nil))
                              state (when ran (or (:state ran)
                                                  (ended-state (:outcome ran) (:cancelled? ran) (:degenerate? ran))))]
                          ;; an account that refused the Attempt is charged on this path too, from
                          ;; what the adapter read of it, so the next container's agent is not handed
                          ;; it again (r8-sessions N5)
                          (when-let [a (and ran (not command?) (not @charged) @account)]
                            (try (when-let [r (some-> @readv accounts/refusal-of)]
                                   (vreset! charged true)
                                   (accounts/spent! a (:until r) (:why r)))
                                 (catch Throwable _ nil)))
                          (when-not @ended
                            (let [kept (try (launch/kept-record (launch-key stream @jobv) 1)
                                            (catch Throwable _ nil))]
                              ;; always measured — empty where nothing is known — never unmetered
                              (try (end! (if (= :cancelled state) :cancelled :failed)
                                         (:outcome ran) nil (measured (or @readv (read-kept caller kept) {}) kept))
                                   (catch Throwable _ nil))))
                          (if ran
                            ;; the Attempt ran: its Job ended, with the Outcome it ended with
                            (as-committed stream @jobv {:answer :ended :job @jobv :state state
                                                        :outcome (:outcome ran)}
                                          (:outcome ran))
                            {:answer :not-started :job @jobv :refused :host-refused
                             :because (str "the call threw: " (or (ex-message e) (str e)))})))
                      (finally
                        ;; Every way out but one that recorded an end ends the Job, so nothing is
                        ;; left Pending in the dispatcher's queue for an opener that has gone. An
                        ;; end whose recording threw is made as it was asked, its meter with it.
                        (when-not @ended (apply end! (or @endv [:cancelled nil nil]))))))))
            {:answer :core-refused :reason :no-owner}))
        (catch Throwable e
          (when (instance? InterruptedException e) (.interrupt (Thread/currentThread)))
          {:answer :unreachable :cause (str "the call threw before its Job ran: " (or (ex-message e) (str e)))}))]
    ;; Whichever way the call ended, one that did not succeed keeps no answer where a caller would
    ;; read it as one: it is written before the Job's end is recorded, and that recording can throw,
    ;; or find the Job already ended otherwise [review-runs-inside-a-wall-clock].
    ;; A file that cannot be deleted is said, never thrown: the call still answers a value.
    (when (and (:out-path call) (not= :succeeded (:answer answer)))
      (try (fs/delete-if-exists (:out-path call))
           (catch Exception e
             (println (str "warning: could not delete the answer kept at " (:out-path call) ": "
                           (or (ex-message e) (str e)))))))
    (when loop-launch
      (keep-launch! loop-launch agent answer started (System/currentTimeMillis)))
    answer))

;; ── a Session's service Jobs ─────────────────────────────────────────────────

(defn- open-session!
  "Record Session `session` — its stream's key and its Owner's id — once: answers the core's
   outcome, a Session already recorded read as recorded."
  [{:keys [session project instance-id]}]
  (let [o (client/command! session (str "open/" session)
                           {:command :open-session
                            :session {:id session :project (str (name project)) :instance-id (str instance-id)}})]
    (if (= :stream-not-empty (get-in o [:refused :reason])) {:events []} o)))

(defn ^{:malli/schema [:=> [:cat :map] :Handed]}
  open-handed!
  "Open a session service's Job — owned by its Session, of the service JobType `:type`, carrying
   `:spec` — whose Attempt is started where it is handed, and answer it once the core admits it.
   `opts`: :session (its key, `client/session-key`), :project, :instance-id, :type, :spec. The
   Session's Owner is recorded first, so the Job is owned before it exists. A service Job requests
   nothing and carries no budget, so the core admits it as it opens it. Answers, a value and never
   thrown, :admitted with the Job's id — its Attempt is started under the launch id
   \"<session>/<job>\", with `recorder` bound — or the core's refusal, or that it was not reached."
  [{:keys [session type spec] :as opts}]
  (or (not-reached (open-session! opts))
      (let [job    (str (name type) "-" (subs (str (random-uuid)) 0 8))
            opened (client/command! session (str "open/" session "/" job)
                                    {:command :open-job :job job :type type
                                     :owner {:kind :session :id session} :spec (or spec {})})]
        (or (not-reached opened)
            (let [adm (admitted session job)]
              (cond (:unreachable adm) {:answer :unreachable :cause (:unreachable adm)}
                    (:ended adm)       {:answer :core-refused :reason :ended-before-admission}
                    :else              {:answer :admitted :job job}))))))

(defn ^{:malli/schema [:=> [:cat :map] :DownCommitted]}
  commit-session-down!
  "Commit a down of Session `(:session opts)` on its :session Owner, which stays held, for the
   program bringing it down — which stops none of its service processes before this answers
   :committed [service-launch-unawaited]: the reaper then ends every service Job opened before
   it, with its Enclosure, and records it succeeded. Answers, a value and never thrown,
   :committed, the core's refusal (:not-a-session for a Session no service Job was ever opened
   under), or that it was not reached. `:measured` — what its chat was metered at, {:conversations} —
   goes on the Session's AccountingRow [session-row]; `:stopped`, {:name :registered-at :looked-at}, is
   the session whose stop commits it, with when it looked who else is up: where another was registered
   since, that session alone is recorded down. The Session's chat ends with it [session-enclosure]."
  [{:keys [session measured stopped]}]
  (let [o (client/command! session (str "down/" session "/" (random-uuid))
                           (cond-> {:command :commit-session-down}
                             measured (assoc :measured measured)
                             stopped  (assoc :stopped stopped)))]
    (or (not-reached o) {:answer :committed :session session})))

;; ── a chat's Enclosure and conversations ─────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] [:or [:map {:closed true} [:answer [:= :opened]] [:enclosure :map]]
                                       [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
                                       [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]]]}
  open-chat-enclosure!
  "The Enclosure Session `(:session opts)`'s chat runs in until its next down [session-enclosure]:
   the one recorded on the Session since its latest down, else a :session Enclosure owned by the
   Session, made and recorded on it now — the Session recorded first, as `open-handed!` records it
   (`opts` :project and :instance-id). The reaper ends it once a down of the Session is committed.
   Answers, a value and never thrown, :opened with the Enclosure, the core's refusal, or that it
   was not reached."
  [{:keys [session] :as opts}]
  (or (not-reached (open-session! opts))
      (let [enc (enclosure/make {:kind :session :id session} :session {})
            o   (client/command! session (str "chat-enclosure/" session "/" (:id enc))
                                 {:command :open-chat-enclosure :enclosure enc})]
        (if (= :chat-enclosure-open (get-in o [:refused :reason]))
          ;; one recorded since the latest down stands: the chat runs in that one
          {:answer :opened :enclosure (get-in o [:refused :enclosure])}
          (or (not-reached o) {:answer :opened :enclosure enc})))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  record-session-member!
  "Record that Session `(:session opts)` carries the session named `(:name opts)` as `(:member
   opts)` says, and with `:up?` that it is up — opening the Session first when it is not yet, as a runtime that runs no service
   opens none otherwise. Answers, a value and never thrown, :recorded, the core's refusal (the same
   member recorded already among them), or that it was not reached."
  [{:keys [session name member up?] :as opts}]
  (or (not-reached (open-session! opts))
      (not-reached (client/command! session (str "member/" session "/" name "/" (random-uuid))
                                    (cond-> {:command :record-session-member :name (str name) :member member}
                                      up? (assoc :up? true))))
      {:answer :recorded}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  record-session-stopped!
  "Record that the session named `(:name opts)`, registered at `(:registered-at opts)` — where that
   is not known, one registered no later than `(:looked-at opts)` — was taken down on purpose while Session `(:session opts)` goes on for another. Answers as
   `record-session-member!` does."
  [{:keys [session name registered-at looked-at]}]
  (or (not-reached (client/command! session (str "stopped/" session "/" name "/" (random-uuid))
                                    {:command :record-session-stopped :name (str name)
                                     :registered-at registered-at :looked-at looked-at}))
      {:answer :recorded}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  record-session-member-left!
  "Record that Session `(:session opts)` no longer carries the session named `(:name opts)`,
   registered at `(:registered-at opts)`. Answers as `record-session-member!` does."
  [{:keys [session name registered-at]}]
  (or (not-reached (client/command! session (str "member-left/" session "/" name "/" (random-uuid))
                                    {:command :record-session-member-left :name (str name) :registered-at registered-at}))
      {:answer :recorded}))

(defn ^{:malli/schema [:=> [:cat :map] [:or [:map {:closed true} [:answer [:= :recorded]]]
                                       [:map {:closed true} [:answer [:= :core-refused]] [:reason :keyword]]
                                       [:map {:closed true} [:answer [:= :unreachable]] [:cause :string]]]]}
  record-chat-conversation!
  "Record that a chat runs conversation `(:conversation opts)` — the conversation id its agent
   keeps its transcript under — on the Session `(:session opts)` names, else on its clutch's
   operator, recorded first if it is not yet: the conversations a Session's row, or an operator
   day's, is metered from [session-row] [operator-day-row]. Answers, a value and never thrown,
   :recorded, the core's refusal, or that it was not reached."
  [{:keys [session conversation]}]
  (let [k (or session (client/operator-key))]
    (or (when-not session (not-reached (client/open-operator!)))
        (not-reached (client/command! k (str "chat-conversation/" k "/" conversation "/" (random-uuid))
                                      {:command :record-chat-conversation :conversation (str conversation)}))
        {:answer :recorded})))
