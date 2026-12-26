;; src/tasks/nido_commit_gate.clj
(ns tasks.nido-commit-gate
  "bb-task entrypoint: nido's commit gate, run as a Claude Code `PreToolUse`
   hook on Bash. Exit 2 with the reason on stderr blocks the command; 0 lets it
   run, saying where the project has a hook that could not judge it. Three judges: the project's own convention
   (`nido.session.commit-gate/judgement`), which fails open; a command the project has nido run as a
   job (`nido.session.commit-gate/job-refusal`), which does too; and `refusal`: a
   person's act is not run in a turn the core runs unless the person granted it. Writing down the
   goal of the turn's own workstream is an agent's to do, and needs no grant.

   A turn the core runs says so in its environment — NIDO_CORE_WS, its workstream's core key, and
   NIDO_CORE_UNIT for a unit's turn — and a grant is read from that workstream's state in the core,
   never from a ledger file. A background run's turn says NIDO_CORE_WORK instead: it has no
   workstream to hold a grant, and is refused what only a grant could admit (`never-a-runs?`).
   An agent nido starts for a verb run outside any workstream names a stream that is none, its
   clutch's operator: it is refused every person's act. The person's own chat names nothing."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.review-queue :as review-queue]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work.core :as wcore]
   [nido.platform.clutch :as clutch]
   [nido.platform.task-args :as task-args]
   [nido.session.commit-gate :as gate]
   [nido.session.run :as session-run]))

(defn- hook-input
  "The host's JSON on stdin, or nil when there is none. Only read when there is
   no console, so running the verb by hand in a terminal does not wait on a
   Ctrl-D (see `tasks.nido-boundary/hook-input`)."
  []
  (when (nil? (System/console))
    (try (json/parse-string (slurp *in*) true)
         (catch Exception _ nil))))

;; ── the person's acts ───────────────────────────────────────────────────────

(def ^:private person-kinds
  "The ledger kinds only a person's act writes."
  #{:intent :triage-accepted :phase-gate :blocker-answered :grant :merged :closed
    ;; a drain's: approving or rejecting a recipe, setting its mode, and observing its exit
    :recipe :recipe-rejected :autonomy-granted :autonomy-revoked :exit-observed
    ;; an Establish workstream's: starting it, and deciding its session's proposal
    :establish :establish-rejected :establish-concluded})

(def ^:private never-a-runs-kinds
  "The ledger kinds no background run's turn may append: those that set a drain's mode, and the
   conclusion of an Establish workstream."
  #{:autonomy-granted :autonomy-revoked :establish-concluded})

(def ^:private person-tasks
  "The nido tasks that do a person's act on any path they can take — whatever their arguments,
   and whether or not they then exit unsuccessfully. The review tasks are not here: what they
   write is a round's, never a person's act."
  #{"nido:workstream:blocker:answer" "nido:land:record"
    "nido:workstream:close" "nido:phase:advance" "nido:ticket:complete" "nido:ticket:apply"
    "nido:activate" "nido:deactivate"
    "nido:workstream:stage:advance" "nido:ticket:dismiss" "nido:recovery:restore"
    "nido:findings:resolve" "nido:status:backfill" "nido:workstream:fork"
    "nido:drain:start" "nido:drain:approve" "nido:drain:reject" "nido:drain:land" "nido:drain:close"
    "nido:drain:mode"
    ;; approving a drain's claim — its coordinator's turn only on the person's answer that says so
    ;; (`answered-claim?`)
    "nido:drain:claim"
    "nido:establish:start" "nido:establish:confirm" "nido:establish:reject"
    ;; sending a landing back for rework: the conductor does it through its send_back tool, which
    ;; runs the verb itself, never as a command of its turn
    "nido:workstream:send-back"
    ;; a landing of the workstream — a unit's turn's only under a :merge grant (`granted?`)
    "nido:workstream:pr:land"
    ;; the other landing verbs: never granted under any grant
    "nido:land" "nido:ship"})

(def ^:private generic-appends
  "The nido tasks that append an entry of whatever :kind their arguments name."
  #{"nido:workstream:entry:add" "nido:ticket:append"})

(defn- appends-kind?
  "Whether the generic append's `args` may name one of `kinds`. A word the gate cannot read
   standing as the :kind, or where it could be the :kind key, may name one."
  [kinds args]
  (let [[pos opts] (try (task-args/split-args args) (catch Exception _ nil))
        kind       (:kind opts)]
    (boolean (or (= :opaque kind)
                 (some #{:opaque} pos)
                 (kinds (try (keyword kind) (catch Exception _ nil)))))))

(def ^:private firing-tasks
  "The nido tasks that start the run of the trigger their first argument names: a fire, and the
   release of one a breaker held back."
  #{"nido:trigger:fire" "nido:trigger:held:fire"})

(defn- starts-review-apply?
  "Whether the act starts the run that carries out a review-queue plan
   (`review-queue/apply-trigger`), or may: the trigger's name is a word the gate cannot read."
  [{:keys [kind task args]}]
  (boolean
   (when (and (= :nido-task kind) (firing-tasks task))
     (let [[[trigger]] (try (task-args/split-args args) (catch Exception _ nil))]
       (or (= :opaque trigger)
           (and (string? trigger) (= (name review-queue/apply-trigger) (name (keyword trigger)))))))))

(defn- persons-act
  "What a person's act `act` — one of commit-gate/acts — is, as a phrase, or nil. Pushing and
   opening or readying a PR are not a person's act; merging one is, and so is passing word on
   with a grant."
  [{:keys [kind verb task args] :as act}]
  (case kind
    :gh-pr     (cond (= "merge" verb) "gh pr merge"
                     (= :unread verb) "a gh command that may merge a pull request"
                     (and (= "api" verb) (:unread? act)) "a gh api call that may merge a pull request"
                     (= "api" verb)   "a gh api write that may merge a pull request")
    :nido-task (cond (person-tasks task) task
                     (= :unread task) "a nido task that may be one only the person runs"
                     (and (generic-appends task) (appends-kind? person-kinds args)) (str task " of a person's kind")
                     (starts-review-apply? act) (str task " of " (name review-queue/apply-trigger))
                     (and (= "nido:workstream:tell" task)
                          (or (some #(or (not (string? %)) (re-matches #"(?i):?grants" %)) args)
                              (contains? (second (try (task-args/split-args args #{:text :images}) (catch Exception _ nil))) :grants)))
                     "nido:workstream:tell with a grant")
    nil))

(def ^:private task-named
  "A nido task as a text names it: `nido:<verb>`, or `nido` with the verb as the next word — with or
   without its `nido:` — whatever stands between them that is no word. A word is letters, digits, `_` and `-`."
  #"(?<![\w:-])nido(?::|[^\w-]+(?:nido:)?)([a-z][a-z:-]*[a-z])(?![\w:-])")

(defn- acts-named
  "The person's acts a text the gate does not read names in plain words (`:text` of one of
   commit-gate/acts), as acts of that kind, each `:in-text?`; any other act as it is. A generic
   append names one with each of `person-kinds` that stands in the text as a word, words passed
   on do with the word `grants`, and a trigger's fire with the review-queue apply trigger's name. Which workstream or directory it is for is not read, so no
   grant covers it."
  [{:keys [kind text merges?] :as act}]
  (if (not= :unread kind)
    [act]
    (->> (concat (when merges? [{:kind :gh-pr :verb "merge"}])
                 (for [task (distinct (map #(str "nido:" (second %)) (re-seq task-named text)))
                       args (cond (generic-appends task) (for [k person-kinds :when (re-find (re-pattern (str "(?<![\\w-])" (name k) "(?![\\w-])")) text)]
                                                           [":kind" (name k)])
                                  (firing-tasks task) (let [t (name review-queue/apply-trigger)]
                                                        (when (re-find (re-pattern (str "(?<![\\w-])" t "(?![\\w-])")) text) [[t]]))
                                  (= "nido:workstream:tell" task) [(if (re-find #"(?<![\w-])grants(?![\w-])" text) [":grants"] [])]
                                  :else [[]])]
                   {:kind :nido-task :task task :args args}))
         (mapv #(assoc % :in-text? true)))))

(defn- landing-act?
  "Whether `act` lands the workstream by a route other than `nido:workstream:pr:land`."
  [{:keys [kind task]}]
  (or (= :gh-pr kind) (and (= :nido-task kind) (contains? #{"nido:land" "nido:ship"} task))))

(defn- never-a-runs?
  "Whether the person's act `act` is refused a background run's turn: one the gate cannot read;
   landing or merging, which takes the person's Land and a run has no workstream to hold one; giving a grant — an ask's
   answer, words passed on with one, a drain slice's Land — taking one back by sending a landing
   back, setting a drain's mode, confirming an Establish workstream's outcome, or starting the
   apply of a review-queue plan. The other person's
   acts are not refused there, because a run's skill is made to do them — a recovery restores the
   sessions it repaired."
  [{:keys [kind task args] :as act}]
  (or (landing-act? act)
      (= :unread task)
      (starts-review-apply? act)
      (#{"nido:drain:mode" "nido:drain:claim" "nido:drain:land" "nido:workstream:blocker:answer" "nido:workstream:tell"
        "nido:workstream:send-back" "nido:workstream:pr:land" "nido:establish:confirm"} task)
      (and (generic-appends task) (appends-kind? never-a-runs-kinds args))))

(defn- under?
  "Whether `dir` is `root` or a directory inside it both as written and where it really is: a path
   written under `root` may lead by a link into another working copy, and one written elsewhere is
   refused though a link leads it here. `..` drops the name before it, as the shell's `cd` reads it,
   before any link is followed. False when either cannot be resolved."
  [dir root]
  (boolean
   (when (and dir root)
     (try (let [dir (fs/normalize dir) root (fs/normalize root)]
            (and (fs/starts-with? dir root) (fs/starts-with? (fs/real-path dir) (fs/real-path root))))
          (catch Exception _ nil)))))

(defn- read-args
  "The options `args` name, as task-args reads them, or nil when the gate cannot read one."
  [args]
  (let [[pos opts] (try (task-args/split-args args #{:pr}) (catch Exception _ nil))]
    (when (and (some? opts) (not-any? #{:opaque} pos) (not-any? #{:opaque} (vals opts))) opts)))

(defn- goal-entry?
  "Whether `act` appends an :intent, a workstream's goal, through `nido:workstream:entry:add`."
  [{:keys [kind task args]}]
  (boolean (and (= :nido-task kind) (= "nido:workstream:entry:add" task) (appends-kind? #{:intent} args))))

(defn- own-goal?
  "Whether `act` writes the goal of workstream `ws-id` of `project`, the turn's own, naming it and
   the kind where the gate can read them. No grant is asked for: an agent writes down the goal of
   its own work. The goal's text is not judged here — a command may write the file it then
   appends — so a change to a goal that stands is `entry-add*`'s to refuse without a grant."
  [project ws-id {:keys [args] :as act}]
  (boolean
   (when (goal-entry? act)
     ;; where the text comes from may be a variable: it does not say whose goal it is
     (let [[pos opts] (try (task-args/split-args args) (catch Exception _ nil))
           said       (fn [k] (when-let [v (get opts k)] (cond (= :opaque v) ::unread (keyword? v) (name v) :else (str v))))]
       (and (not-any? #{:opaque} pos)
            (= "intent" (said :kind))
            (= ws-id (said :ws-id))
            (contains? #{nil (name project)} (said :project)))))))

(def ^:private plain-landing-form
  "The one line a landing is read in, a grammar over the words it may hold, one blank between two:
   a `cd` to a directory written in full, NIDO_HOME and NIDO_MACHINE as nido's briefings set them,
   the `nido` command, by name or where every image holds it, or `bb` and `--config` with a path (or
   the one variable nido's own words write it by), the verb and its options, and last what keeps its
   output — a file, `tail`, `tee`, an `echo` of its exit code. No character stands in it but those
   these words are made of: a line holding any other, a newline too, is no landing the gate can read."
  (let [text   "[\\w./:=-][\\w./:=#-]*" ; a `#` that opens a word opens a comment
        spaced "[\\w./:=#~ -]*"
        path   (str "(?:~?/[\\w./-]*|\"/[\\w./ -]*\"|'/[\\w./ -]*')")
        file   "~?[\\w/][\\w./-]*"
        word   (str "(?:" text "|\"" spaced "\"|'" spaced "')")
        code   "(?:\\w+=\\$\\?|\"[\\w:= ]*\\$\\?\")"]
    (re-pattern (str "(?:cd (" path ") && )?"
                     "((?:NIDO_(?:HOME|MACHINE)=" path " )*)"
                     "(?:(?:/usr/local/bin/)?nido (?:nido:)?|bb (?:--config (?:" path "|\"\\$\\{NIDO_HOME:-\\$HOME/\\.nido\\}/core/current/bb\\.edn\") )?nido:)"
                     "workstream:pr:land((?: " word ")*)"
                     "(?: >>? ?" file ")?(?: 2>&1)?"
                     "(?: \\| tee " file ")?(?: \\| tail -\\d+)?"
                     "(?:; ?echo " code "(?: >> ?" file ")?)?"
                     "(?:; ?(?:cat|tail -\\d+) " file ")?"))))

(defn- plain-landing
  "The landing `command`, run in `cwd`, is, as {:dir :args} — the directory it lands from and its
   options as written — or nil unless the whole command is one landing written plainly
   (`plain-landing-form`), setting no home but that of the clutch the gate runs for
   (`clutch/child-env`), where the grant is. The gate admits only what it can tell: of a landing
   written any other way it cannot tell where it runs or what it is given."
  [command cwd]
  (when-let [[_ dir sets args] (re-matches plain-landing-form command)]
    (let [bare #(str/replace % #"^([\"'])(.*)\1$" "$2")
          own? (fn [[_ n v]] (= (bare v) (get (clutch/child-env) n)))]
      (when (every? own? (re-seq #"(NIDO_\w+)=('[^']*'|\"[^\"]*\"|\S+)" sets))
        {:dir  (if dir (str/replace (bare dir) #"^~" (System/getProperty "user.home")) cwd)
         :args (mapv bare (re-seq #"\"[^\"]*\"|'[^']*'|\S+" args))}))))

(defn- granted?
  "Whether `act` is one the person granted to unit turn `turn` ({:ws :unit :state :landing}) by a
   :merge grant unspent in its workstream's core state: `nido:workstream:pr:land`, the command's one
   landing and written plainly (`:landing`, `plain-landing`), naming no PR or one the workstream
   records as its own (`ws/own-pr`), run in the unit's working copy, which it
   lands. Arguments the gate cannot read are granted nothing, a raw merge never is, and the
   conductor's turn is granted nothing: a grant is the person's to a unit. Who gave it is not
   asked: nido gives one to a drain's slice under the autonomy the person gave the drain."
  [{:keys [project ws-id unit state] {:keys [dir args] :as landing} :landing} {:keys [kind task]}]
  (boolean
   (when (and (= :nido-task kind) unit (= "nido:workstream:pr:land" task) landing (contains? (:grants state) :merge))
     (when-let [opts (read-args args)]
       (and (or (nil? (:ws-id opts)) (= ws-id (str (:ws-id opts))))
            (or (nil? (:pr opts))
                (some-> (try (ws/read-ws project ws-id) (catch Exception _ nil))
                        (ws/own-pr (:pr opts))))
            (under? dir (get-in state [:units unit :session :cwd])))))))

(defn- persons-answers
  "What the person answered the operator asks of a workstream with, whose core state is `state`, as
   [[questions answer] …], the questions as the ask put them: the answers its conductor was told of,
   waiting in its inbox or heard by one of its jobs. Only an ask
   the person answered is told so: a turn's own `nido:workstream:blocker:answer` is refused, and its
   `nido:workstream:tell` answers no ask (`nido-workstream/tell*`). Never read from a job's resolution, which a later call of the job
   replaces and which may be the conductor's own answer to a unit."
  [state]
  (for [{:keys [kind ask answer]} (concat (vals (:inbox state)) (mapcat (comp vals :hears) (vals (:jobs state))))
        :when (and (= :ask-answered kind) answer)
        :let  [content (get-in state [:operator-asks ask :content])]]
    [(mapv (comp str :question) (or (seq (:questions content)) [content])) answer]))

(defn- answered-claim?
  "Whether `act` carries out the person's own approval of a drain's claim in the turn of that drain's
   coordinator, `turn`: `nido:drain:claim` naming that drain, since one left out is read from the
   command's own directory or environment, and the claim that waits on them
   (`drain/pending-claim`), which an answer of theirs to an ask on this drain
   (`persons-answers`) says they approve (`drain/approves-claim?`). A withdrawn ask, an answer to
   another claim and any other words approve nothing."
  [{:keys [project ws-id unit state]} {:keys [kind task args]}]
  (boolean
   (when (and (= :nido-task kind) (nil? unit) (= "nido:drain:claim" task))
     (when-let [{:keys [design] :as opts} (read-args args)]
       (let [n (parse-long (str design))]
         (and n
              (= ws-id (some-> (:drain opts) str))
              (= (name project) (some-> (:project opts) name))
              (= n (:seq (drain/pending-claim (assoc (ws/read-ws project ws-id) :project project))))
              (some (fn [[questions answer]] (drain/approves-claim? questions answer n)) (persons-answers state))))))))

(defn- unreadable
  "Why a command is refused for `act`, read as `phrase`, which the gate could not read: what of the
   command that is, how to write it so that the gate can, and `theirs`, what to do where it is the
   person's after all."
  [act phrase theirs]
  (str "Blocked: the gate cannot read `" (:part act) "`, so this is " phrase ". Write out what it stands for in "
       "the command itself, or set it with a plain `R=word` or `for R in …` and use it as `$R`; a gh api call's "
       "path, method and query stand in the command, never in a file. If it is the person's to do, " theirs))

(defn- in-text
  "Why a command is refused for `act`, read as `phrase`, which stands in a text it hands to a
   program: how to run it so that the gate reads it, and `theirs`, what to do where it is the
   person's after all."
  [phrase theirs]
  (str "Blocked: this command hands a program a text that names " phrase ", and the gate reads shell only, so it "
       "cannot tell whether the program runs it. Run each nido task and `gh` command as a command of its own, not "
       "from inside such a text. If the text only mentions it, write the text to a file first, with `cat` or an edit, "
       "and hand the program the file. If it is the person's to do, " theirs))

(defn- unread?
  "Whether `act` is one the gate only says may be a person's, because it cannot read the command."
  [{:keys [verb task] :as act}]
  (boolean (or (:unread? act) (= :unread verb) (= :unread task))))

(def ^:private core-wait-ms
  "How long the gate waits on the core for one command, whatever it asks. The host lets a command run when its hook
   outlasts the hook's timeout, so the gate must have answered well before that."
  15000)

(defn- in-time
  "What `f`, which asks the core, answers, or nil when it throws or has not answered by `end`, in
   epoch ms: a read of the core has no bound of its own."
  [end f]
  (deref (future (try (f) (catch Throwable _ nil))) (max 0 (- end (System/currentTimeMillis))) nil))

(def ^:private review-apply-refusal
  "Why a turn's command that starts the apply of a review-queue plan, or may, must not run."
  (str "Blocked: this command starts `" (name review-queue/apply-trigger) "`, or names its trigger in a way the gate "
       "cannot read. That run writes a review-queue plan to the project's Review tickets, and only the person starts "
       "it, on the Operations page under Review queue, or nido's nightly run. Do not start it another way: say "
       "that the plan is there to decide. If you meant another trigger, write its name out in the command."))

(defn ^{:malli/schema [:=> [:cat :map [:? [:maybe :map]]] [:maybe :string]]}
  refusal
  "Why a Bash command must not run, or nil: a person's act — an answer, a landing, a PR
   merge or a close — run in a turn the core runs, judged over what the commit gate reads the
   command to do, unless an unspent grant in that workstream's core state admits it (`granted?`).
   A drain's coordinator carries out the person's answer approving its claim (`answered-claim?`).
   The goal of the turn's own workstream is its agent's to write (`own-goal?`); another's is not.
   In a background run's turn, which has no workstream, only what `never-a-runs?` names is refused.
   An agent whose environment names a stream that is no workstream is refused every person's act.
   A turn whose environment names nothing is the person's, and its acts are allowed. `env` is the hook's
   environment (default the process's). A core that does not answer within `core-wait-ms` admits
   nothing: the person's act waits, and every other command runs, since none asks the core."
  ([input] (refusal input nil))
  ([{:keys [tool_name tool_input cwd]} env]
   (let [env (or env (into {} (System/getenv)))
         k   (not-empty (get env "NIDO_CORE_WS"))
         run (not-empty (get env "NIDO_CORE_WORK"))]
     (when (and (or k run) (= "Bash" tool_name) (string? (:command tool_input)))
       (let [acts  (mapcat acts-named (gate/acts (:command tool_input) cwd))
             ask   (fn [act] (str "Blocked: " act " is the person's to do, and this is a turn nido runs. Ask the "
                                  "person instead, with nido's ask tool: say what they need to do and why."))
             [p ws-id] (when k (wcore/split-key k))
             ;; what the person's grant covers, where it stands unspent
             theirs (fn [state otherwise]
                      (if (contains? (:grants state) :merge)
                        (str "no grant covers it: theirs lands this workstream through `nido "
                             "workstream:pr:land`, run in the unit's working copy.")
                        otherwise))]
         (if ws-id
           (let [end   (+ (System/currentTimeMillis) core-wait-ms)
                 state (delay (in-time end #(wcore/state p ws-id)))
                 turn  (delay {:project p :ws-id ws-id :unit (get env "NIDO_CORE_UNIT") :state @state
                               :landing (plain-landing (:command tool_input) cwd)})]
             (when-let [[a act] (when-let [refused (some #(when-let [phrase (persons-act %)]
                                                            (when-not (or (own-goal? p ws-id %)
                                                                          (and (not (goal-entry? %)) @state
                                                                               (in-time end (fn [] (or (granted? @turn %) (answered-claim? @turn %))))))
                                                              [% phrase]))
                                                         acts)]
                                  ;; under a :merge grant the refusal is a landing's wherever in the command one
                                  ;; stands: it alone says which verb the grant lands by
                                  (or (when-let [landing (some #(when (landing-act? %)
                                                                  (when-let [phrase (persons-act %)] [% phrase]))
                                                               acts)]
                                        (when (contains? (:grants @state) :merge) landing))
                                      refused))]
               (cond
                 (:in-text? a)
                 (in-text act (theirs @state "ask them, or end the turn and say so where it is a landing."))

                 (starts-review-apply? a) review-apply-refusal

                 (goal-entry? a)
                 (str "Blocked: a turn nido runs writes the goal of its own workstream only, and the gate cannot tell "
                      "that this command does. Write it out: `nido workstream:entry:add "
                      ":project " (name p) " :ws-id " ws-id " :kind intent :file <edn>`.")

                 (unread? a)
                 (unreadable a act (theirs @state "ask them."))

                 (nil? @state)
                 (str "Blocked: " act " is the person's to do, and nido's core did not answer whether they "
                      "granted it. Nothing was refused for good: run the command again in a minute. If the "
                      "core still does not answer, end the turn and say so.")

                 (and (contains? (:grants @state) :merge) (landing-act? a))
                 (str "Blocked: " act " is the person's to do, even under their grant. The grant they "
                      "gave lands this workstream by its project's declared procedure through `nido "
                      "workstream:pr:land`, run in the unit's working copy.")

                 (and (contains? (:grants @state) :merge) (= "nido:workstream:pr:land" (:task a))
                      (get env "NIDO_CORE_UNIT"))
                 (str "Blocked: the person granted this landing, but the gate cannot tell that this command "
                      "is it: " (if-let [{:keys [args]} (:landing @turn)]
                                  (if (read-args args)
                                    "it names another workstream, pull request or directory"
                                    "it cannot read one of its arguments")
                                  "a landing is read only where it is written plainly")
                      ". Do not ask them again. Write it so, on one line, with nothing before it but the `cd`, in "
                      "no other program, branch, function or variable, every argument written out: `cd "
                      (get-in @state [:units (get env "NIDO_CORE_UNIT") :session :cwd])
                      " && nido workstream:pr:land`. After its options only this may "
                      "follow, any of it left out: ` > <file> 2>&1 | tail -40; echo \"EXIT=$?\"`.")

                 (or (landing-act? a) (= "nido:workstream:pr:land" (:task a)))
                 (str "Blocked: " act " is the person's to do, and this is a turn nido runs. Do not ask them "
                      "for it, and do not land another way. nido offers them its Land button once this "
                      "workstream's review has passed and its QA is settled; a drain's slice is granted by its "
                      "drain. Only then does nido start a turn to land in, with `nido "
                      "workstream:pr:land`. Say that the work is ready to land, or what is still "
                      "missing, and end the turn.")

                 (= "nido:drain:claim" (:task a))
                 (str "Blocked: " act " is the person's approval, and none of their answers here gives it for the claim "
                      "that waits. Ask them with nido's ask tool, one option reading exactly `Approve claim #<seq>`, the "
                      "claim's :design seq; once they choose it, run this again with every argument written out, "
                      ":project and :drain among them. They "
                      "can also approve it on the drain's card in the dashboard.")

                 :else (ask act))))
           (some #(when (or k (never-a-runs? %))
                    (when-let [act (persons-act %)]
                      (cond
                        (:in-text? %) (in-text act (if k "leave it undone and say so in your answer." "ask them."))
                        (starts-review-apply? %) review-apply-refusal
                        (unread? %) (unreadable % act (if k "leave it undone and say so in your answer." "ask them."))
                        k           (str "Blocked: " act " is the person's to do, and nido started this agent outside "
                                         "any workstream, so no grant of theirs can reach it. Leave it undone, and say "
                                         "in your answer what is left for them.")
                        :else       (ask act))))
                 acts)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  settings-cmd
  "Print the settings document that installs the gate (`nido.session.commit-gate/settings-json`):
   what the core writes into the settings of every run it starts, which loads no local settings."
  [& _args]
  (println (gate/settings-json)))

(defn- project-of
  "The project of the session the directory `dir` is in, running or stopped, or nil: found as
   `nido:run`, which a refusal names, finds it."
  [dir]
  (first (session-run/session-at dir)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  gate-cmd [& _args]
  (let [in (hook-input)
        ;; the person's acts first: the project's hook may take longer than the host waits
        refused (when in (or (refusal in) (gate/job-refusal in project-of)))
        {:keys [blocked unheld]} (when (and in (nil? refused)) (gate/judgement in))]
    (if-let [reason (or refused blocked)]
      (do (binding [*out* *err*] (println reason))
          (System/exit 2))
      ;; let through, and said both to the person and to the agent
      (do (when unheld
            (println (json/generate-string {:systemMessage unheld
                                            :hookSpecificOutput {:hookEventName "PreToolUse" :additionalContext unheld}})))
          (System/exit 0)))))
