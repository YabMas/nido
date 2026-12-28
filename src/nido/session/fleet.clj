(ns nido.session.fleet
  "What the live fleet of sessions costs the machine, and which of them nobody
   is driving.

   Two measurements shaped this namespace, and both cut against the obvious
   design. A brian dev JVM costs ~1.5 GB even when idle and fully collected —
   metaspace and code cache dominate and no GC hands them back (a forced full
   GC on a 47h-idle session returned 186 MB and uncommitted no heap at all) —
   so a session is never cheap, only cheaper. And the sessions holding the most
   memory are usually the ones being ACTIVELY driven: on the fleet that
   prompted this, one session in ten was genuinely abandoned, holding 1.8 GB of
   17.4 GB. An idle-reaper would not have prevented the crash it was proposed
   to prevent.

   So the number worth surfacing is the fleet TOTAL against the machine, at the
   one moment a human can act on it — just before another session is added. The
   idle list rides along as context, and stays ADVISORY: nothing here stops or
   kills anything. That is deliberate. A wrong candidate costs a line of text;
   a wrong reap costs a live nREPL and whatever was loaded in it.

   In nido's runtime every session is a container. What it holds is its container's memory, as
   the collector last recorded it under the container's name (handed in as `usage`); what the
   machine holds is the runtime's memory, read from its /proc wherever this runs."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.host :as host]
   [nido.session.state :as state]))

;; ── machine ─────────────────────────────────────────────────────────────────

(defn- ^:dynamic *read-memory*
  "MemTotal and MemAvailable of the runtime, from its /proc (`nido.platform.host`), or nil."
  []
  (try (:memory (host/read-host {:path "/"})) (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :int]]}
  machine-bytes
  "The runtime's memory in bytes — its /proc's MemTotal — or nil when it can't be read."
  []
  (:total-bytes (*read-memory*)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :int]]}
  in-use-bytes
  "Memory the runtime currently has committed: MemTotal less MemAvailable — the same reading the
   admission gate admits against. The fleet does not compete with an empty machine: free and
   reclaimable pages are excluded because they are available for the next allocation."
  []
  (when-let [{:keys [total-bytes available-bytes]} (*read-memory*)]
    (when (and total-bytes available-bytes) (- total-bytes available-bytes))))

;; ── the worktree -> session-home join ───────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat] :map]}
  session-homes
  "Map of worktree path -> session-home path, read from the `worktree` symlink
   that every session home carries.

   This join is load-bearing and must NEVER be reconstructed from the
   instance-id. An instance-id drops the branch prefix — `brian--learning-goals`
   is the session living at `~/.nido/sessions/brian/feat/learning-goals` — so
   deriving a home from an id yields a path that does not exist. Every signal
   keyed on the home then comes back empty and an actively-driven session reads
   as untouched for days. That is not a hypothetical: it is how the first
   version of this measurement labelled a session with a two-minute-old agent
   as idle for 71 hours."
  []
  (let [root (state/sessions-root)]
    (when (fs/exists? root)
      (into {}
            (comp (filter fs/sym-link?)
                  (keep (fn [link]
                          (when-let [target (some-> (fs/read-link link) str)]
                            [target (str (fs/parent link))]))))
            (fs/glob root "*/**/worktree" {:max-depth 5})))))

;; ── activity signals ────────────────────────────────────────────────────────

(def ^:private transcript-root
  "Claude Code writes one JSONL per conversation under a directory named after
   the cwd, with `/` and `.` flattened to `-`."
  (fs/path (fs/home) ".claude" "projects"))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  transcripts-available?
  "Whether the agent-transcript signal can be read at all.

   Guarded because its absence is ambiguous in the dangerous direction: if the
   directory is gone or Claude Code changes where it writes, every session
   silently reads as never-driven. A signal that fails toward \"abandoned\" has
   to announce when it is blind."
  []
  (fs/exists? transcript-root))

(defn- encode-path [p]
  (str/replace (str p) #"[/.]" "-"))

(defn- newest-mtime
  "Newest mtime in ms across the JSONL transcripts for `dir`, or nil if that
   cwd has no transcripts."
  [dir]
  (let [d (fs/path transcript-root (encode-path dir))]
    (when (fs/exists? d)
      (->> (fs/glob d "*.jsonl")
           (map #(.toMillis (fs/last-modified-time %)))
           (reduce max 0)
           (#(when (pos? %) %))))))

(defn ^{:malli/schema [:=> [:cat :Path :Path] [:maybe :int]]}
  agent-last-seen
  "Newest agent-transcript mtime across a session's worktree and session-home,
   in ms, or nil when no agent has ever run in either.

   This is the signal the old idle-watchdog lacked, and the reason it misfired.
   Worktree mtime misses an agent that is reading, grepping or thinking, and an
   agent holds no nREPL socket — but Claude Code appends to its transcript once
   per turn, so a working agent touches this file whatever it is doing. On a
   live fleet it separated cleanly: driven sessions read minutes, abandoned
   ones read tens of hours, with nothing in between."
  [worktree home]
  (->> [worktree home]
       (remove nil?)
       (keep newest-mtime)
       (reduce max 0)
       (#(when (pos? %) %))))

;; ── the snapshot ────────────────────────────────────────────────────────────

(def stale-agent-ms
  "How long a session must go untouched before it is offered as a candidate.

   24 hours, and the length is the whole point. The watchdog that had to be
   removed used 30 minutes, which is inside the range of ordinary work — a
   meeting, a long read, lunch — so it needed activity detection to be right
   in real time, and no signal is. Over a full day the signals stop flickering:
   on the fleet this was measured against, the gap between the driven cluster
   and the abandoned one was 44 hours wide."
  (* 24 60 60 1000))

(defn ^{:malli/schema [:=> [:cat :map :map] :boolean]}
  candidate?
  "Whether nobody appears to be driving this session.

   `signals` reports which probes actually answered — `{:transcripts? :usage?}`, the
   second for this session's own container — and EVERY one must have. A blind transcript probe makes every session look never-driven, and a blind usage
   reading makes every session look free to stop: a guard that reads a POSITIVE signal is
   disarmed by the very failure that suppresses that signal, and disarmed silently. Absence has to
   block, not clear. A process of a session's container (a shell, an editor, an nREPL client) is
   not seen from the container this runs in, so the transcript is the one activity signal — and
   why a candidate is only ever offered."
  [{:keys [idle-ms agent-seen-ms]}
   {:keys [transcripts? usage?]}]
  (boolean (and transcripts? usage?
                (or (nil? agent-seen-ms)
                    (> (or idle-ms 0) stale-agent-ms)))))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] :boolean]}
  signals-ok?
  "Whether every activity probe answered for this snapshot.

   Snapshot-wide, carried on each row because rows are what travel to callers.
   A surface that reports \"nothing is idle\" needs this: with the probes blind
   there are no candidates either, and the two states must not be told to a
   human in the same words."
  [rows]
  (every? :signals-ok? rows))

(defn ^{:malli/schema [:function [:=> [:cat] [:vector :map]]
                        [:=> [:cat [:maybe [:map-of :string number?]]] [:vector :map]]
                        [:=> [:cat [:maybe [:map-of :string number?]] fn?] [:vector :map]]]}
  snapshot
  "Every session up in the runtime with what it costs and what has touched it lately.

   Rows: :instance-id :project :session :worktree :home :container :bytes :runtime-bytes
         :agent-seen-ms :idle-ms :candidate? :signals-ok?

   `usage` is what each container holds now, {container-name bytes} — the collector's newest
   reading of each, which a caller reads off Metrology — or nil where it could not be read.
   `:runtime-bytes` is what the session's container holds; `:bytes` is what stopping this session
   releases — its container's, each session being a container of its own (unit sessions of one
   workstream share a runtime key, never a container). A session is up while the registry names
   its container and that container's heartbeat is fresh (`state/container-alive?`) — a container
   a crash or a reboot left stopped is not; one whose container has no reading is listed with its
   memory unknown, is no candidate, and leaves the snapshot's `signals-ok?` false. Given `up?`, asked of an entry, that says which are up instead."
  ([] (snapshot nil))
  ([usage] (snapshot usage state/container-alive?))
  ([usage up?]
   (let [homes   (session-homes)
         seen?   (transcripts-available?)
         now     (System/currentTimeMillis)
         live    (->> (state/read-registry) vals (filter :container) (filter up?))
         on      (frequencies (map :container live))]
     (->> live
          (map (fn [{:keys [instance-id project-name project-dir session-name container]}]
                 (let [home (get homes project-dir)
                       seen (when seen? (agent-last-seen project-dir home))
                       held (get usage container)
                       ;; its own container's reading: one that is missing vetoes this session alone
                       signals {:transcripts? seen? :usage? (some? held)}
                       row  {:instance-id   instance-id
                             :project       project-name
                             :session       session-name
                             :worktree      project-dir
                             :home          home
                             :container     container
                             :bytes         (if (< 1 (on container 0)) 0 held)
                             :runtime-bytes held
                             :agent-seen-ms seen
                             :idle-ms       (when seen (- now seen))}]
                   (assoc row
                          :signals-ok? (every? true? (vals signals))
                          :candidate?  (candidate? row signals)))))
          (sort-by (comp - #(or % 0) :bytes))
          vec))))

(defn ^{:malli/schema [:=> [:cat [:vector :map] [:maybe :project/id]] :map]}
  totals
  "Fleet arithmetic for a snapshot: what the sessions hold, what the machine
   holds, and the typical cost of one more.

   `:typical` is the median of the same-project rows rather than a constant —
   the spread within one project is wide (1.6–4.1 GB on brian for an identical
   -Xmx2g) and the median self-calibrates as the fleet changes. It is nil
   below two samples, where a median is a guess wearing a number's clothes.

   Both count each container once, however many registry entries name it."
  [rows project]
  (let [runtimes (vals (into {} (map (juxt #(or (:container %) (:instance-id %)) identity)) rows))
        same     (->> runtimes (filter #(= project (:project %))) (keep :runtime-bytes) sort vec)]
    {:sessions (count rows)
     :fleet    (reduce + 0 (keep :runtime-bytes runtimes))
     :in-use   (in-use-bytes)
     :machine  (machine-bytes)
     :typical  (when (>= (count same) 2)
                 (nth same (quot (count same) 2)))}))

(def budget-fraction
  "Fraction of physical RAM past which booting another session gets a question
   rather than a silent start.

   0.7 leaves nido's own services, its Jobs and the runtime's headroom room.
   Above it, the next session is the one that pushes the machine into swap —
   which is where this began: 18 sessions, swap grown to 17 GB, and the host's
   out-of-memory panel naming the terminal."
  0.7)

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  over-budget?
  "Whether booting one more session is projected to cross the budget. False
   whenever the machine facts could not be read — an unreadable probe must not
   manufacture a warning."
  [{:keys [in-use machine typical]}]
  (boolean (and in-use machine (pos? machine)
                (> (+ in-use (or typical 0)) (* budget-fraction machine)))))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:vector :map]]}
  candidates
  "Rows nobody appears to be driving, dearest first."
  [rows]
  (->> rows (filter :candidate?) (sort-by (comp - #(or % 0) :bytes)) vec))
