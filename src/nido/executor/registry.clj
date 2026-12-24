(ns nido.executor.registry
  "The providers this build carries, behind one provider-neutral interface — the one place outside
   an adapter that names a provider.

   Every policy that names one lives here: the adapter each agent keyword maps to, the executor a
   turn runs on when its spec names none, the agent a review is judged by when nothing names one,
   which agent stands in for which and on which of its refusals, which agents run commands of
   their own choosing, and the health check each answers. Its callers — the core's composition
   root, and `nido.coordinator.agent` for every call that is not a Turn — hold an agent only as an
   opaque keyword that configuration or a record gave them."
  (:require [nido.executor.claude :as claude]
            [nido.executor.codex :as codex]
            [nido.executor.command :as command]))

(def ^:private installed
  "Every installed provider by its agent keyword: how to build its Turn executor (none for an
   adapter that runs no Turn), its one-shot side, whether it runs commands of its own choosing,
   and the command line that says it can run.

   codex's read-only sandbox runs anything that writes nothing, while claude's read-only shell
   admits only the reads a call names: a clause about what a host DOES — a binary missing, a script
   exiting 127 — is observed by the first and only inferred by the second."
  {:claude {:executor  claude/executor
            :caller    {:call-argv claude/call-argv :read-call claude/read-call}
            :executes? false
            :probe     ["claude" "--version"]}
   :codex  {:caller    {:call-argv codex/call-argv :read-call codex/read-call
                        :degenerate codex/degenerate :concluded? codex/concluded?}
            :executes? true
            :probe     ["codex" "--version"]}})

(def ^:private stand-ins
  "Who judges instead when an agent could not be run, and on which of its refusals.

   Codex's quota. A quota does not lift until a date, often days out, and the review it blocks is
   one another vendor's model can do. A stalled stream is never stood in for: its launch was
   Aborted on its heartbeat, and an Aborted launch is :timed-out. A credential is answered by
   logging in, and switching judges over one would keep a broken login hidden behind reviews that
   go on succeeding. A 429 passes in minutes, and capacity is retried on the same agent."
  {:codex {:agent :claude :on #{:usage-limit}}})

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  executors
  "Every installed Turn executor by its keyword, each built from the core's `opts` — :add-dirs,
   the directories every run can reach, :hooks, the hook entries every run carries, and :image, (fn [digest]) reading an image a spec names —
   and, under :command, the command executor, which runs a Job's declared argv and no agent: no
   provider, so no agent a call may name and no probe to answer."
  [opts]
  (-> (into {} (keep (fn [[k {:keys [executor]}]] (when executor [k (executor opts)]))) installed)
      (assoc :command (command/executor opts))))

(defn ^{:malli/schema [:=> [:cat] :keyword]}
  default-executor
  "The keyword of the executor a turn whose spec names none runs on."
  []
  :claude)

(defn ^{:malli/schema [:=> [:cat] :map]}
  probes
  "The health check each provider that runs Turns answers, as {what argv}: the core's gate asks
   them, and a provider that runs none is no reason to refuse to start."
  []
  (into {} (keep (fn [[k {:keys [executor probe]}]] (when executor [k probe]))) installed))

(defn ^{:malli/schema [:=> [:cat] [:set :keyword]]}
  agents
  "Every agent a one-shot call may name."
  []
  (set (keys installed)))

(defn ^{:malli/schema [:=> [:cat] :keyword]}
  default-agent
  "The agent a review is judged by when neither the run nor its project names one."
  []
  :codex)

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :map]]}
  stand-in
  "The agent that judges in `agent`'s place, and the refusals it stands in on — {:agent :on} — or
   nil for none."
  [agent]
  (get stand-ins agent))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  executes?
  "Whether `agent` runs commands of its own choosing. False for nil and for anything not an
   installed agent: a reading nobody can place is not one to credit with having observed anything."
  [agent]
  (boolean (get-in installed [agent :executes?])))

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :map]]}
  caller
  "The one-shot side of `agent`'s adapter — {:call-argv :read-call :degenerate :concluded?} — or
   nil when no such agent is installed."
  [agent]
  (get-in installed [agent :caller]))
