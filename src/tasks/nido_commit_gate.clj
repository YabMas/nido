;; src/tasks/nido_commit_gate.clj
(ns tasks.nido-commit-gate
  "bb-task entrypoint: nido's commit gate, run as a Claude Code `PreToolUse`
   hook on Bash. Exit 2 with the reason on stderr blocks the command; 0 lets it
   run. Two judges: the project's own convention
   (`nido.session.commit-gate/verdict`), which fails open, and `refusal`: a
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
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work.core :as wcore]
   [nido.platform.task-args :as task-args]
   [nido.session.commit-gate :as gate]))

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
    "nido:workstream:generation:open" "nido:activate" "nido:deactivate"
    "nido:workstream:stage:advance" "nido:ticket:dismiss" "nido:recovery:restore"
    "nido:findings:resolve" "nido:status:backfill" "nido:workstream:fork"
    "nido:drain:start" "nido:drain:approve" "nido:drain:reject" "nido:drain:land" "nido:drain:close"
    "nido:drain:mode"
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
                     (and (= "nido:workstream:tell" task)
                          (some #(or (not (string? %)) (re-matches #"(?i):?grants" %)) args))
                     "nido:workstream:tell with a grant")
    nil))

(def ^:private task-named
  "A nido task as a text names it: `nido:<verb>`, or `nido` with the verb as the next word, whatever
   stands between them that is no word. A word is letters, digits, `_` and `-`."
  #"(?<![\w:-])nido(?::|[^\w-]+)([a-z][a-z:-]*[a-z])(?![\w:-])")

(defn- acts-named
  "The person's acts a text the gate does not read names in plain words (`:text` of one of
   commit-gate/acts), as acts of that kind, each `:in-text?`; any other act as it is. A generic
   append names one with each of `person-kinds` that stands in the text as a word, and words passed
   on do with the word `grants`. Which workstream or directory it is for is not read, so no
   grant covers it."
  [{:keys [kind text merges?] :as act}]
  (if (not= :unread kind)
    [act]
    (->> (concat (when merges? [{:kind :gh-pr :verb "merge"}])
                 (for [task (distinct (map #(str "nido:" (second %)) (re-seq task-named text)))
                       args (cond (generic-appends task) (for [k person-kinds :when (re-find (re-pattern (str "(?<![\\w-])" (name k) "(?![\\w-])")) text)]
                                                           [":kind" (name k)])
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
   back, setting a drain's mode, or confirming an Establish workstream's outcome. The other person's
   acts are not refused there, because a run's skill is made to do them — a recovery restores the
   sessions it repaired."
  [{:keys [kind task args] :as act}]
  (or (landing-act? act)
      (= :unread task)
      (#{"nido:drain:mode" "nido:drain:land" "nido:workstream:blocker:answer" "nido:workstream:tell"
        "nido:workstream:send-back" "nido:workstream:pr:land" "nido:establish:confirm"} task)
      (and (generic-appends task) (appends-kind? never-a-runs-kinds args))))

(defn- under?
  "Whether `dir` is `root` or a directory inside it both as written and where it really is: a path
   written under `root` may lead by a link into another working copy, and one written elsewhere is
   refused though a link leads it here. False when either cannot be resolved."
  [dir root]
  (boolean
   (when (and dir root)
     (try (and (fs/starts-with? (str dir) (str root))
               (fs/starts-with? (fs/real-path dir) (fs/real-path root)))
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

(defn- granted?
  "Whether `act` is one the person granted to unit turn `turn` ({:ws :unit :state}) by a :merge
   grant unspent in its workstream's core state: `nido:workstream:pr:land` naming no PR or
   one the workstream records as its own (`ws/own-pr`), run in the unit's working copy, which it
   lands. Arguments the gate cannot read are granted nothing, a raw merge never is, and the
   conductor's turn is granted nothing: a grant is the person's to a unit. Who gave it is not
   asked: nido gives one to a drain's slice under the autonomy the person gave the drain."
  [{:keys [project ws-id unit state]} {:keys [kind task args dir]}]
  (boolean
   (when (and (= :nido-task kind) unit (= "nido:workstream:pr:land" task) (contains? (:grants state) :merge))
     (when-let [opts (read-args args)]
       (and (or (nil? (:ws-id opts)) (= ws-id (str (:ws-id opts))))
            (or (nil? (:pr opts))
                (some-> (try (ws/read-ws project ws-id) (catch Exception _ nil))
                        (ws/own-pr (:pr opts))))
            (under? dir (get-in state [:units unit :session :cwd])))))))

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

(defn ^{:malli/schema [:=> [:cat :map [:? [:maybe :map]]] [:maybe :string]]}
  refusal
  "Why a Bash command must not run, or nil: a person's act — an answer, a landing, a PR
   merge or a close — run in a turn the core runs, judged over what the commit gate reads the
   command to do, unless an unspent grant in that workstream's core state admits it (`granted?`).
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
             [p ws-id] (when k (wcore/split-key k))]
         (if ws-id
           (let [end   (+ (System/currentTimeMillis) core-wait-ms)
                 state (delay (in-time end #(wcore/state p ws-id)))
                 turn  (delay {:project p :ws-id ws-id :unit (get env "NIDO_CORE_UNIT") :state @state})]
             (when-let [[a act] (some #(when-let [phrase (persons-act %)]
                                         (when-not (or (own-goal? p ws-id %)
                                                       (and (not (goal-entry? %)) @state
                                                            (in-time end (fn [] (granted? @turn %)))))
                                           [% phrase]))
                                      acts)]
               (cond
                 (:in-text? a)
                 (in-text act "ask them, or end the turn and say so where it is a landing.")

                 (goal-entry? a)
                 (str "Blocked: a turn nido runs writes the goal of its own workstream only, and the gate cannot tell "
                      "that this command does. Write it out: `bb --config <nido>/bb.edn nido:workstream:entry:add "
                      ":project " (name p) " :ws-id " ws-id " :kind intent :file <edn>`.")

                 (unread? a)
                 (unreadable a act (if (and (contains? (:grants @state) :merge) (landing-act? a))
                                     (str "no grant covers it: theirs lands this workstream through `bb --config "
                                          "<nido>/bb.edn nido:workstream:pr:land`, run in the unit's working copy.")
                                     "ask them."))

                 (nil? @state)
                 (str "Blocked: " act " is the person's to do, and nido's core did not answer whether they "
                      "granted it. Nothing was refused for good: run the command again in a minute. If the "
                      "core still does not answer, end the turn and say so.")

                 (and (contains? (:grants @state) :merge) (landing-act? a))
                 (str "Blocked: " act " is the person's to do, even under their grant. The grant they "
                      "gave lands this workstream by its project's declared procedure through `bb "
                      "--config <nido>/bb.edn nido:workstream:pr:land`, run in the unit's working copy.")

                 (and (contains? (:grants @state) :merge) (= "nido:workstream:pr:land" (:task a))
                      (get env "NIDO_CORE_UNIT"))
                 (str "Blocked: the person granted this landing, but the gate cannot tell that this command "
                      "is it: " (cond (nil? (:dir a))             "it cannot tell which directory the landing runs in"
                                      (nil? (read-args (:args a))) "it cannot read one of its arguments"
                                      :else                        "it names another workstream, pull request or directory")
                      ". Do not ask them again. Run `bb --config <nido>/bb.edn nido:workstream:pr:land` "
                      "from the unit's working copy, "
                      (get-in @state [:units (get env "NIDO_CORE_UNIT") :session :cwd])
                      ", by a `cd` that opens the command and stands in no branch, loop or function, with "
                      "any argument written out rather than in a variable.")

                 (or (landing-act? a) (= "nido:workstream:pr:land" (:task a)))
                 (str "Blocked: " act " is the person's to do, and this is a turn nido runs. Do not ask them "
                      "for it, and do not land another way. nido offers them its Land button once this "
                      "workstream's review has passed and its QA is settled; a drain's slice is granted by its "
                      "drain. Only then does nido start a turn to land in, with `bb --config <nido>/bb.edn "
                      "nido:workstream:pr:land`. Say that the work is ready to land, or what is still "
                      "missing, and end the turn.")

                 :else (ask act))))
           (some #(when (or k (never-a-runs? %))
                    (when-let [act (persons-act %)]
                      (cond
                        (:in-text? %) (in-text act (if k "leave it undone and say so in your answer." "ask them."))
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

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  gate-cmd [& _args]
  (if-let [reason (when-let [in (hook-input)] (or (refusal in) (gate/verdict in)))]
    (do (binding [*out* *err*] (println reason))
        (System/exit 2))
    (System/exit 0)))
