(ns nido.review.launch
  "Launching a reviewer: which agent judges, running it read-only over a prompt and an answer
   schema through `nido.coordinator.agent/launch!`, its stand-in in its place when its refusal is
   one the registry names, and — when none could be run — why, in the vendor's own words.

   The agent is the run's own choice, else its project's, else the registry's default, all three
   reached through coordinator-agent, this band's one route to the registry. Every judge the
   review programs launch goes through `run-reviewer!`, and nothing past it knows which agent ran
   except by the `:judged-by` it answers with. It names no provider: an agent is an opaque keyword,
   and every reading of a reviewer's output comes from the call's report.

   Read-only is the call's tools profile, enforced by the adapter's CLI, never asked for in the
   prompt; what a reviewer may read beyond its cwd is nido's policy (`read-roots`), passed as the
   call's readable dirs."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.activity :as activity]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]
   [nido.platform.project :as project]
   [nido.session.lifecycle :as lifecycle]))

(def ^:dynamic *deadline-ms*
  "Epoch milliseconds after which a review launches nothing more, or nil for none. A review loop
   binds it to its own wall clock, and every agent it launches — judge, warden, fixer, amender — is
   handed a budget no longer than what the run has left (`budget-left-ms`): the review names its
   Jobs' budgets, and no clock of the review's cuts a Job it opened once it runs. Conveyed into
   futures by `binding`, as dynamic vars are."
  nil)

(def ^:dynamic *deadline-source*
  "What set `*deadline-ms*`: `:own` for a run's own wall clock, `:turn-deadline` for the hosting
   core turn's deadline that cut it shorter, or nil when nothing says. A launch killed at the
   deadline names this, because a run's clock and its turn's are remedied in different places."
  nil)

(defn ^{:malli/schema [:=> [:cat [:maybe :int]] [:maybe :int]]}
  budget-left-ms
  "`budget-ms` cut to what the review's deadline (`*deadline-ms*`) leaves, never below zero —
   `budget-ms` itself when none is bound; zero once it has passed, and a caller launches nothing.
   What a review names as the budget of a Job it opens."
  [budget-ms]
  (if-let [d *deadline-ms*]
    (let [left (max 0 (- d (System/currentTimeMillis)))]
      (if budget-ms (min budget-ms left) left))
    budget-ms))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :int]}
  budget-ms!
  "A review's duration, like `30m` or `2h`, in milliseconds — or thrown, naming the refusal
   `agent/parse-budget-ms` answers, for one absent or unreadable: a review that cannot say how
   long it may run launches nothing."
  [s]
  (let [ms (agent/parse-budget-ms s)]
    (if (map? ms)
      (throw (ex-info (case (:refused ms)
                        :budget-undeclared "no wall-clock budget declared — refusing to launch unbounded"
                        (str "unreadable wall-clock budget " (pr-str s) " — refusing to launch unbounded"))
                      {:reason (:refused ms) :budget s
                       :hint "expected <digits><s|m|h|d>, e.g. 30m, 2h, 8h"}))
      ms)))

(defn ^{:malli/schema [:=> [:cat :map :map] :map]}
  answer-report
  "The report a review reads of one agent call: `answer`, `agent/launch!`'s JobAnswer for `call`.
   A succeeded Job's typed output is the report itself. An ended Job's is its log read again by
   its agent's adapter (`agent/read-log`, over the call's own `:out-file`), under its committed
   JobState and the Outcome its Attempt ended with: an Aborted Job, or any clock's Outcome, is
   :timed-out — a heartbeat's with :stalled saying so; an end on request :lapsed once the review claim it ran under
   lapsed, else a stream stopped as degenerate (:unavailable, signal :degenerate-output); an exit
   the adapter's own reading, :answered read as :failed. A call that ran nothing — its budget or
   the core refused it, the core was unreachable, or its Attempt never started — is :failed,
   :why saying which."
  [answer {:keys [agent out-file idle]}]
  (let [who (or agent (agent/default-agent))]
    (case (:answer answer)
      :succeeded (:output answer)
      :ended
      (let [{:keys [ended clock exit] :as o} (:outcome answer)
            r    (if (and out-file (fs/exists? out-file))
                   (try (agent/read-log agent out-file)
                        (catch Exception e {:status :failed :result-text (ex-message e)}))
                   {:status :failed})
            code (if (= :exited ended) exit -1)
            base (assoc r :agent who :exit-code code :log-path out-file :timed-out? false)
            why  (or (some-> (:result-text r) str str/trim not-empty) (:last-line r)
                     (if o (str "exited " code) (str "its Job was " (name (:state answer)))))]
        (cond
          ;; Its committed JobState first: an Aborted launch — whichever clock ran out, its
          ;; budget, its heartbeat or one the dispatcher counted — is :timed-out, never retried
          ;; and never stood in for [one-job-machine] [review-runs-inside-a-wall-clock]. A
          ;; heartbeat's says it stalled.
          (or (= :aborted (:state answer)) (= :clock ended))
          (cond-> (assoc base :status :timed-out :timed-out? true)
            (= :heartbeat clock)
            (assoc :stalled (str (name who) " was stopped: it wrote nothing for " (or idle "its idle limit"))))
          (and (= :on-request ended) (activity/lapsed?))
          (assoc base :status :lapsed :lapsed? true)
          (and (= :on-request ended) (not= :cancelled (:state answer)))
          (assoc base :status :unavailable
                 :unavailable {:signal :degenerate-output
                               :message (str (name who) " was stopped: its stream turned degenerate")})
          (= :unavailable (:status r)) (assoc base :status :unavailable)
          :else (assoc base :status :failed :why why)))
      {:status :failed :agent who :exit-code -1 :log-path out-file :timed-out? false
       :why (case (:answer answer)
              :budget-refused (str "its budget was refused: " (name (:refused answer)))
              :core-refused   (str "the core refused its Job: " (name (:reason answer)))
              :unreachable    (str "the core could not be reached: " (:cause answer))
              :not-started    (str "it did not start: " (:because answer))
              (str "no answer: " (pr-str answer)))})))

(def ^:private reviewer-commands
  "The shell commands a reviewer whose shell is narrowed may run, as prefixes: the two `jj` reads
   the review prompt gives a reviewer to see the change with, and `grep` to filter what they print.
   Not `rg`, `sed` or `cat`, which the prompt also names: file tools answer the same questions with
   no way to write, while `rg --pre` runs a program and `sed -i` edits in place."
  ["jj --ignore-working-copy diff"
   "jj --ignore-working-copy file show"
   "grep"])

(defn- git-worktrees
  "The worktrees git knows of for the checkout at `dir`, the main one included. A worktree a
   person or an agent added by hand lives wherever they put it — BR-7085's document-service
   worktree sits beside the checkout, not under it — and git's own list is the one place every
   one of them is named. None when `dir` is no git checkout, or git cannot be run."
  [dir]
  (try
    (let [{:keys [exit out]} (launch/sh! {:timeout-ms 120000}
                                         "git" "-C" (str dir) "worktree" "list" "--porcelain")]
      (when (zero? exit)
        (keep #(second (re-find #"^worktree (.+)$" %)) (str/split-lines out))))
    (catch Exception _ nil)))

(defn- project-roots
  "For one registered project: its checkout, its session worktrees directory, and every git
   worktree of the checkout."
  [[project-name {:keys [directory]}]]
  (when directory
    (concat [directory]
            (some-> (try (lifecycle/worktrees-dir (name project-name) directory)
                         (catch Exception _ nil))
                    vector)
            (git-worktrees directory))))

(def ^:private cited-path
  "An absolute or home-relative path as a record writes one: `~/Code/x/src/a.clj:41` gives
   `~/Code/x/src/a.clj`. The line suffix and any closing punctuation are not part of it."
  #"(?:^|[\s\"'`(\[{<])(~(?:/[\w.@+-]+)+|(?:/[\w.@+-]+){2,})")

(defn ^{:malli/schema [:=> [:cat] :string]}
  home-dir
  "The home directory, which no cited repository may be at or above (`repo-root`)."
  []
  (str (fs/home)))

(defn- outermost
  "`dirs` without any that lies inside another of them: `--add-dir` grants a directory's whole
   subtree, and a project's checkout already holds the worktrees under it."
  [dirs]
  (reduce (fn [kept d]
            (if (some #(or (= % d) (str/starts-with? d (str % "/"))) kept) kept (conj kept d)))
          [] (sort-by count dirs)))

(defn- repo-root
  "The nearest directory at or above `path` holding a `.git` or `.jj` — the repository a cited
   file lives in — or nil when there is none short of the home directory. Walks up from the
   nearest part of `path` that exists, so a citation of a file since deleted still names its repo.
   Never the home directory or anything above it: a stray repository there would hand a reviewer
   every checkout on the machine on the strength of one citation."
  [path]
  (let [home (home-dir)]
    (loop [f (fs/absolutize (fs/expand-home path))]
      (when (and f (str/starts-with? (str f) (str home "/")))
        (if (and (fs/directory? f)
                 (or (fs/exists? (fs/path f ".git")) (fs/exists? (fs/path f ".jj"))))
          (str f)
          (recur (fs/parent f)))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:vector :string]]}
  cited-repos
  "The repository of every path `text` names that has one (`repo-root`). A design that changes two
   repos names files in both, and its reviewer is owed both however the second was checked out."
  [text]
  (->> (re-seq cited-path (str text))
       (keep (comp repo-root second))
       distinct
       vec))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:? [:maybe :string]]] [:vector :string]]}
  read-roots
  "The directories a reviewer may read beyond its cwd:

   - every project nido drives: its checkout, its session worktrees directory, and every git
     worktree of the checkout wherever it was added;
   - the repository of every path `prompt` names (`cited-repos`), which is how a record reaches a
     repo nido does not drive, or a checkout made by hand;
   - nido's own records it is asked to cite: the ledgers under the nido root's `projects/` and the
     runs under its `runs/`, the directory `log-path` is in among them (the run's earlier rounds).

   Only those that exist; a project whose registry entry cannot be read adds nothing rather than
   failing the review.

   Each is a path a judge was refused before it was here: the project checkout alone left
   ~/Code/document-service-br-7085 — a git worktree beside the checkout, named on every clause of
   BR-7085's design — and the workstream's own ledger entries unread."
  ([log-path] (read-roots log-path nil))
  ([log-path prompt]
   (let [projects (try (project/list-projects) (catch Exception _ nil))
         root     (try (core/nido-root) (catch Exception _ nil))]
     (->> (concat (mapcat project-roots projects)
                  (cited-repos prompt)
                  (when root [(str (fs/path root "projects")) (str (fs/path root "runs"))])
                  (some-> log-path io/file .getAbsoluteFile .getParent vector))
          (map str)
          (filter #(.isDirectory (io/file %)))
          outermost))))


(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:? :any]] [:maybe :string]]}
  last-line
  "The line of the log at `log-path` most likely to say why the reviewer stopped, trimmed, or nil
   when the log says nothing or cannot be read — as the adapter of `reviewer` (default: the
   default reviewer) reads its own log. For a failure nothing classifies, the reviewer's own last
   words are usually the error, and the only other copy of them is at the end of a long log."
  ([log-path] (last-line log-path nil))
  ([log-path reviewer]
   (when log-path
     (:last-line (agent/read-log (or reviewer (agent/default-agent)) log-path)))))

;; ── Which agent judges ──────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  executes?
  "Whether `agent` runs commands of its own choosing, as against only reading the tree — how a
   record round knows whether its next reader can observe what an earlier judge did.
   coordinator-agent's answer, passed on."
  [agent]
  (agent/executes? agent))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :string]] :boolean]}
  tool-failed?
  "Whether the log `reviewer` streamed to `log-path` shows a tool call of its that was denied or
   errored — the only ground a judge's `tool-failure` cause can stand on. False when the log cannot
   be read, or `reviewer` is no installed agent."
  [reviewer log-path]
  (boolean
   (when (and log-path (contains? (agent/agents) reviewer))
     (:tool-failed? (agent/read-log reviewer log-path)))))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :string]] [:vector :string]]}
  refused-paths
  "The paths the log `reviewer` streamed to `log-path` shows it was refused reading — each a read
   nido did not grant, so whatever the judge needed there went unread however it ruled."
  [reviewer log-path]
  (if (and log-path (contains? (agent/agents) reviewer))
    (vec (:refused-reads (agent/read-log reviewer log-path)))
    []))

(def ^:dynamic *loop-launch*
  "The loop launch a launch made now would be, short of its role and attempt — {:project :loop},
   the project and run id of the review loop whose stream this process keeps, bound by the loop
   verb for as long as the stream is open; with :stage and :round, the stage's name and its round,
   bound by the loop engine around each stage. nil outside a loop: a launch no loop makes is handed
   none. A launch site hands `agent/launch!` (or `run-reviewer!`) this with its own role."
  nil)

(def ^:dynamic *refused*
  "An atom a run binds to hear of each launch the core never ran — the core unreachable, its Job
   or budget refused, its Attempt never started: `{:agent :refusal :why}` is conj'd onto it. Such a
   launch says nothing about what it was asked, and a run that counted it as an answer would
   report the work it never did. nil, the default, hears nothing."
  nil)

(def ^:private refusals
  "The JobAnswers that mean a launch never ran, for a reason outside the agent."
  #{:unreachable :core-refused :budget-refused :not-started})

(defn ^{:malli/schema [:=> [:cat :keyword :map] :nil]}
  note-refusal!
  "Tell `*refused*`, when bound, that `who`'s launch answered `answer` — if that answer is a
   refusal (`refusals`), never otherwise."
  [who answer]
  (when (and *refused* (refusals (:answer answer)))
    (swap! *refused* conj {:agent who :refusal (:answer answer)
                           :why (case (:answer answer)
                                  :unreachable    (str "the core could not be reached: " (:cause answer))
                                  :core-refused   (str "the core refused its Job: " (some-> (:reason answer) name))
                                  :budget-refused (str "its budget was refused: " (some-> (:refused answer) name))
                                  :not-started    (str "it did not start: " (:because answer)))}))
  nil)

(defn- attempt
  "`opts`'s loop launch as the attempt `a`, or nil when it was handed none."
  [opts a]
  (some-> (:loop-launch opts) (assoc :attempt a)))

(defn- stand-in-log
  "Where a stand-in writes its stream: beside the log of the reviewer it replaced, never over it.
   That log holds the line saying why the stand-in ran."
  [log-path stand-in]
  (str (str/replace log-path #"\.log$" "") "-" (name stand-in) ".log"))

(defn ^{:malli/schema [:=> [:cat :string :map] :string]}
  log-of
  "Where the reading `judged-by` names streamed, for a round that asked for `log-path`: the log
   itself, or a stand-in's beside it (`run-reviewer!`)."
  [log-path judged-by]
  (if (:instead-of judged-by)
    (stand-in-log log-path (:reviewer judged-by))
    log-path))

(defn ^{:malli/schema [:=> [:cat :keyword] :keyword]}
  other-reviewer
  "An installed agent that is not `reviewer` — who reads a record a second time, so that two
   agreeing readings are two judges agreeing rather than one judge sampled twice."
  [reviewer]
  (first (sort (disj (agent/agents) reviewer))))

(defn ^{:malli/schema [:=> [:cat :any :any] :keyword]}
  reviewer-for
  "The agent a run is judged by: `override`, the run's own choice, else `configured`, its
   project's `:reviewer` in projects.edn, else the registry's default. Either may be spelled as a
   keyword, a string or a symbol, which is how an EDN file and a command line spell it.

   A name that is no installed agent THROWS rather than falling back to the default. A misspelled
   `:reviewer` that quietly ran the default would look exactly like the setting working."
  [override configured]
  (if-let [chosen (or override configured)]
    (let [k (keyword (name chosen))
          installed (agent/agents)]
      (or (installed k)
          (throw (ex-info (str "unknown reviewer " (pr-str chosen) " — expected one of "
                               (str/join ", " (map name (sort installed))))
                          {:reason :unknown-reviewer :reviewer chosen}))))
    (agent/default-agent)))

(def ^:private transient-retries-ms
  "The :unavailable signals worth running the SAME reviewer again for, each with how long to
   wait before each re-run — one entry per retry, so its length is the retry bound.

   Capacity: the vendor shedding load, which a request moments later usually gets past. Each
   unretried capacity refusal ended a whole record run, or aborted a diff round and the clean layer
   reviews already paid for beside it. Two minutes is the most a vendor blip costs before the run
   says the reviewer was unavailable.

   A degenerate reply, once and at once: it is one bad sample of a prompt the same judge answers
   in minutes, and its prefix is no answer to keep — it lacks the schema's closing fields.

   Never a stall: a launch stopped on `judge-idle` was Aborted on its heartbeat, and an Aborted
   launch is :timed-out, never run again [review-runs-inside-a-wall-clock].

   Not a 429, whose window is minutes — a short backoff only spends the wait without outlasting it."
  {:capacity          [20000 60000]
   :degenerate-output [0]})

(defn- sleep!
  "Seam for tests."
  [ms]
  (Thread/sleep (long ms)))

(def judge-idle
  "How long a reviewer's log may go without growing before the launch is stopped as stalled.

   Above the longest silence an answering judge keeps: across 242 codex judges that answered, the
   gap from their last command to their written answer was at most ~13.5 minutes (p95 ~8). A
   judge that went silent and never answered stayed so until its budget killed it, 20 to 28
   minutes on.

   It does not hold once the judge has said what it found: codex writes a long schema's answer
   after its concluding message without streaming it, so that silence is left to the launch's
   budget (`agent/launch!`'s :idle)."
  "15m")

(defn- run-one!
  "One reviewer launch over `opts`, its stream to `log-path` from fresh: an earlier attempt's log
   is not this one's. It is handed the loop launch `opts` carries as the attempt `a`."
  [reviewer {:keys [cwd schema-path out-path prompt budget-ms] :as opts} log-path a]
  (let [schema (try (slurp schema-path) (catch Exception e e))]
    (if (instance? Exception schema)
      ;; A launch that could not be made answers as one, like every launch! that could not finish.
      {:status :failed :exit-code -1 :why (str "could not read the answer schema: " (ex-message schema))}
      (let [call {:agent reviewer :cwd cwd :first-message prompt
                  :schema schema :out-path out-path
                  :tools :read-only :commands reviewer-commands
                  :readable (read-roots log-path prompt)
                  :model :strong
                  ;; What the run's deadline leaves of it now, in whole seconds rounded up: the
                  ;; review names its judge's budget, and nothing cuts it once it runs.
                  :budget (str (max 1 (quot (+ (budget-left-ms budget-ms) 999) 1000)) "s")
                  :idle judge-idle
                  :out-file log-path
                  :fresh-log? true
                  ;; a person's verb run in no Job — a review of a worktree no workstream owns —
                  ;; opens its judges under its clutch's operator, as every person's verb does
                  :or-operator? true
                  :loop-launch (attempt opts a)}]
        (let [answer (agent/launch! call)]
          (note-refusal! reviewer answer)
          (answer-report answer call))))))

(defn- ran
  "What `run-reviewer!` answers of one launch's `report`."
  [report log-path judged-by]
  (cond-> {:exit (or (:exit-code report) -1) :log-path log-path :judged-by judged-by}
    (= :timed-out (:status report))   (assoc :timed-out true)
    (:stalled report)                 (assoc :stalled (:stalled report))
    (= :lapsed (:status report))      (assoc :lapsed true)
    (= :unavailable (:status report)) (assoc :unavailable (:unavailable report))
    (:usage-limit report)             (assoc :usage-limit (:usage-limit report)
                                             :result-text (:result-text report))
    (:usage report)                   (assoc :usage (:usage report))
    ;; why a launch that ran nothing ran nothing — the one line a reader of a silent judge needs
    (:why report)                     (assoc :why (:why report))))

(defn- room?
  "Whether the caller's deadline leaves any of `budget-ms` for another launch."
  [budget-ms]
  (pos? (budget-left-ms budget-ms)))

(defn- run-within!
  "`run-reviewer!` over a launch budget already settled: the primary, its transient retries, and
   its stand-in, each launched only while the deadline leaves room."
  [reviewer {:keys [budget-ms] :as opts} log-path judged-by]
  (let [r        (loop [retried {} a :first]
                   (let [r     (ran (run-one! reviewer opts log-path a) log-path judged-by)
                         sig   (get-in r [:unavailable :signal])
                         waits (get transient-retries-ms sig)
                         n     (get retried sig 0)]
                     (if (and (< n (count waits)) (room? budget-ms))
                       (do (sleep! (nth waits n))
                           (recur (assoc retried sig (inc n)) :retry))
                       r)))
        stand-in (agent/stand-in reviewer)
        u        (:unavailable r)]
    (if (and (contains? (:on stand-in) (:signal u)) (room? budget-ms))
      (let [who  (:agent stand-in)
            log' (stand-in-log log-path who)]
        (ran (run-one! who opts log' :stand-in) log'
             {:reviewer   who
              :executes?  (executes? who)
              :instead-of reviewer
              :because    (:message u)}))
      r)))

(def judge-budget
  "The wall clock one reviewer launch runs under when its caller names none — a diff round or a
   probe; a record loop's judges run under the run's own :budget. A judge only reads and reports,
   and before this cap existed one ran unbounded: 66 minutes on one baseline round."
  "30m")

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  run-reviewer!
  "Run `:reviewer` (`reviewer-for`'s default when absent) read-only over `opts` — :cwd, :prompt,
   :schema-path, :out-path, :log-path, :budget. When it could not be run for a refusal its
   stand-in covers, run the stand-in on the same prompt and schema, writing the same :out-path.

   Returns {:exit <int> :log-path <str> :judged-by <map>}, plus :unavailable when the last run left
   no answer because the reviewer could not be run — {:signal :message :retry-at}, so a caller
   tells an absent reviewer from a failed review without reading a log — :usage-limit and
   :result-text when the account's usage limit refused it, the launch report's own two fields that
   `nido.review.stages/usage-limited` reads, and :usage, the last run's token usage. :exit and :log-path are the LAST run's, since the stand-in's log is a
   different file. :judged-by says who that was: {:reviewer <kw> :executes? <bool>}, plus
   :instead-of and :because (the line that made it stand in) when it was a stand-in.

   The primary runs first every time, including on a round after one it could not run in. A quota
   can lift mid-run, and nothing says when except a date in the vendor's own wording.

   A primary whose run left a signal `transient-retries-ms` names is run again after each of its
   waits, over the same log, and only the last attempt is answered for. Still refused, it returns
   :unavailable like any other signal.

   Every launch runs under `:budget` (`judge-budget` when absent) and `judge-idle`, each cut to
   what the run's `*deadline-ms*` leaves, and no retry or stand-in is launched once that
   leaves nothing. A launch killed on its budget answers :timed-out true: it was still working,
   and another launch would work as long. One stopped on `judge-idle` was Aborted on its heartbeat
   and answers :timed-out true with :stalled, the line saying so — never relaunched, never stood
   in for [review-runs-inside-a-wall-clock]. A launch ended because the review claim it runs under lapsed
   answers :lapsed true, and nothing is launched after it. With nothing left on the deadline
   nothing is launched, and the answer is :timed-out with :exit -1.

   A :timed-out answer that is not a stall carries `:killed-on`: `:budget` when the launch ran its
   own budget, `:wall-clock` when the caller's deadline had cut it shorter — see `killed-line`.

   `:loop-launch` is the loop launch a caller with a loop hands — {:project :loop :stage :round
   :role}, `*loop-launch*` with its role — and keeps no record here: each launch is handed it on to
   `agent/launch!` with which attempt that launch is — :first, :retry after a transient refusal,
   :stand-in — and launch! keeps the record. A caller with no loop hands
   none, and its launches keep none."
  [{:keys [reviewer log-path budget] :as opts}]
  (let [reviewer  (or reviewer (agent/default-agent))
        own-ms    (budget-ms! (or budget judge-budget))
        budget-ms (budget-left-ms own-ms)
        opts      (assoc opts :budget-ms budget-ms)
        judged-by {:reviewer reviewer :executes? (executes? reviewer)}
        r         (if (zero? budget-ms)
                    {:exit -1 :log-path log-path :judged-by judged-by :timed-out true}
                    (run-within! reviewer opts log-path judged-by))]
    (cond-> r
      (and (:timed-out r) (not (:stalled r)))
      (assoc :killed-on (if (< budget-ms own-ms) :wall-clock :budget)))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :keyword]] :string]}
  killed-line
  "How `who`, a launch `run-reviewer!` answered :timed-out for, was killed, by the clock
   `killed-on` names: its own budget, or the run's wall clock — saying so when the hosting core
   turn's deadline had cut that clock (`*deadline-source*`), since more :wall-clock then
   buys nothing."
  [who killed-on]
  (case killed-on
    :wall-clock (str who " was killed on the run's wall clock"
                     (when (= :turn-deadline *deadline-source*)
                       ", which its core turn's deadline had cut"))
    :budget     (str who " was killed on its launch :budget")
    (str who " was killed on its wall-clock budget")))
