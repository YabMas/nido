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
   [cheshire.core :as json]
   [clojure.java.io :as io]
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
   the cwd, with every character but a letter or digit written `-`."
  (fs/path (fs/home) ".claude" "projects"))

(def ^:private codex-root
  "Codex's directory: it writes one JSONL per conversation, a rollout, under `sessions` by the day it
   began — moved to `archived_sessions` once archived — whose first line names the cwd."
  (fs/path (fs/home) ".codex"))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  transcripts-available?
  "Whether Claude Code's transcripts can be read at all; Codex's are `codex-last-seen`'s to say.

   Guarded because its absence is ambiguous in the dangerous direction: if the
   directory is gone or Claude Code changes where it writes, every session
   silently reads as never-driven. A signal that fails toward \"abandoned\" has
   to announce when it is blind."
  []
  (fs/exists? transcript-root))

(defn- jsonl-files
  "Every file under `root`, `depth` levels down at most, whose name ends in .jsonl and starts with
   `prefix`: [path last-written-ms]. Throws where a directory there does not list or a file's time
   does not read — a glob answers empty for the one, which would read as nobody's activity."
  [root depth prefix]
  (let [found (volatile! (transient []))]
    (fs/walk-file-tree root {:max-depth depth
                             :follow-links true
                             :visit-file (fn [f attrs]
                                           (let [n (str (fs/file-name f))]
                                             (when (and (str/ends-with? n ".jsonl") (str/starts-with? n prefix))
                                               (vswap! found conj! [(str f) (.toMillis (fs/last-modified-time f))])))
                                           :continue)
                             :visit-file-failed (fn [f e] (throw (ex-info (str f " does not read") {:path (str f)} e)))})
    (persistent! @found)))

(defn- encode-path [p]
  (str/replace (str p) #"[^A-Za-z0-9]" "-"))

(defn- in-or-below?
  "Whether path `p` is directory `dir` or lies below it, by their parts: /w/feat-2 is not in /w/feat."
  [p dir]
  (fs/starts-with? (fs/normalize p) (fs/normalize dir)))

(def ^:private transcript-cwds
  "The cwd each transcript read so far began in, by its path: its first lines never change."
  (atom {}))

(defn- transcript-cwd
  "The cwd transcript `f` began in, the first any of its first lines names, or nil where none does
   or it does not read."
  [f]
  (let [k (str f)]
    (or (get @transcript-cwds k)
        (when-let [cwd (try (with-open [r (io/reader k)]
                              (some (fn [line]
                                      (let [c (try (get (json/parse-string line) "cwd") (catch Exception _ nil))]
                                        (when (string? c) c)))
                                    (take 50 (line-seq r))))
                            (catch Exception _ nil))]
          (swap! transcript-cwds assoc k cwd)
          cwd))))

(defn- of-dir?
  "Whether transcript `f`, in the directory Claude named `project`, may be of a conversation begun in
   `dir` or below it, `project` starting as `dir`'s own name does. The name alone cannot tell
   /w/feat/src from /w/feat-src, so the cwd the transcript names does; one that names none, or one
   the directory is not named after — a move renames the directory and leaves what is in it — counts:
   a session wrongly held back from the offer costs nothing."
  [f project dir]
  (let [cwd (transcript-cwd f)]
    (or (nil? cwd)
        (not= project (encode-path cwd))
        (in-or-below? cwd dir))))

(defn- transcripts
  "Claude Code's transcripts, by the name of the directory each is in, one per cwd: {name [[path
   last-written-ms]]}. Throws where any does not list (`jsonl-files`)."
  []
  (group-by #(str (fs/file-name (fs/parent (first %)))) (jsonl-files transcript-root 2 "")))

(defn- newest-mtime
  "Newest mtime in ms across the JSONL transcripts of conversations begun in `dir` or below it, of
   `transcripts`, or nil if there is none. Newest first, so only what is newer than the answer is
   opened."
  [dir transcripts]
  (let [enc (encode-path dir)]
    (->> transcripts
         (filter (fn [[p _]] (or (= enc p) (str/starts-with? p (str enc "-")))))
         (mapcat (fn [[p files]] (map (fn [[f ms]] [ms f p]) files)))
         (sort-by (comp - first))
         (some (fn [[ms f p]] (when (of-dir? f p dir) ms))))))

(def ^:private rollout-dirs
  "The cwd each rollout read so far names, by its path: its first line never changes."
  (atom {}))

(defn- rollout-dir
  "The cwd rollout `f` names in its first line, or nil where it does not read. Near the line's
   start, ahead of the instructions that make it long, so only its first characters are read."
  [f]
  (let [k (str f)]
    (or (get @rollout-dirs k)
        (when-let [dir (try (with-open [r (io/reader k)]
                              (let [buf (char-array 4096)
                                    n   (.read r buf 0 4096)]
                                (some-> (re-find #"^\{[^\n]*?\"cwd\"\s*:\s*(\"(?:[^\"\\]|\\.)*\")" (String. buf 0 (max 0 n)))
                                        second json/parse-string)))
                            (catch Exception _ nil))]
          (swap! rollout-dirs assoc k dir)
          dir))))

(def stale-agent-ms
  "How long a session must go untouched before it is offered as a candidate.

   24 hours, and the length is the whole point. The watchdog that had to be
   removed used 30 minutes, which is inside the range of ordinary work — a
   meeting, a long read, lunch — so it needed activity detection to be right
   in real time, and no signal is. Over a full day the signals stop flickering:
   on the fleet this was measured against, the gap between the driven cluster
   and the abandoned one was 44 hours wide."
  (* 24 60 60 1000))

(defn- codex-last-seen
  "When Codex last wrote a conversation run in each directory, {cwd epoch-ms}, by its rollouts — or
   nil where a rollout written within `stale-agent-ms` does not say where it ran, which could be any
   session's; one written before that is no activity, whosever it is. One Codex never ran in is
   absent. Throws where its directory, or one it keeps rollouts in, does not list (`jsonl-files`)."
  []
  (let [recent (- (System/currentTimeMillis) stale-agent-ms)]
    (reduce (fn [acc [f ms]]
              (let [dir (rollout-dir f)]
                (cond dir            (update acc dir (fnil max 0) ms)
                      (<= recent ms) (reduced nil)
                      :else          acc)))
            {}
            (mapcat #(jsonl-files % 8 "rollout-")
                    (filter (comp #{"sessions" "archived_sessions"} str fs/file-name)
                            (fs/list-dir codex-root))))))

(defn- agents-last-seen
  "What the agents wrote, read once for a whole snapshot: {:claude Claude Code's `transcripts`,
   :codex what `codex-last-seen` says}, or nil where either cannot be told."
  []
  (try
    (when (transcripts-available?)
      (when-let [codex (codex-last-seen)]
        {:claude (transcripts) :codex codex}))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :Path :Path :map] [:maybe :int]]}
  agent-last-seen
  "When an agent last wrote a conversation begun in a session's worktree or session-home, or below
   either, in ms, or nil when none has: the newest of Claude Code's transcripts and Codex's rollouts
   `seen` (`agents-last-seen`) holds. An agent records the directory it runs in with its links
   resolved, so a worktree that is itself a link is looked for where it points too.

   This is the signal the old idle-watchdog lacked, and the reason it misfired.
   Worktree mtime misses an agent that is reading, grepping or thinking, and an
   agent holds no nREPL socket — but both agents append to their transcript as
   they work, so a working agent touches this file whatever it is doing. On a
   live fleet it separated cleanly: driven sessions read minutes, abandoned
   ones read tens of hours, with nothing in between."
  [worktree home {:keys [claude codex]}]
  (let [dirs (->> [worktree home]
                  (remove nil?)
                  (mapcat (fn [d] [(str d) (try (str (fs/real-path d)) (catch Exception _ (str d)))]))
                  distinct)]
    (->> (concat (keep #(newest-mtime % claude) dirs)
                 (for [[cwd ms] codex :when (some #(in-or-below? cwd %) dirs)] ms))
         (reduce max 0)
         (#(when (pos? %) %)))))

;; ── the snapshot ────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] :boolean]}
  candidate?
  "Whether nobody appears to be driving this session.

   `signals` reports which probes actually answered — `{:transcripts? :usage?}`, the
   second for this session's own container — and EVERY one must have. A blind transcript probe makes every session look never-driven, and a blind usage
   reading makes every session look free to stop: a guard that reads a POSITIVE signal is
   disarmed by the very failure that suppresses that signal, and disarmed silently. Absence has to
   block, not clear. A process of a session's container (a shell, an editor, an nREPL client) is
   not seen from the container this runs in, so what the agents wrote is the one activity signal — and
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
         wrote   (agents-last-seen)
         seen?   (some? wrote)
         now     (System/currentTimeMillis)
         live    (->> (state/read-registry) vals (filter :container) (filter up?))
         on      (frequencies (map :container live))]
     (->> live
          (map (fn [{:keys [instance-id project-name project-dir session-name container]}]
                 (let [home (get homes project-dir)
                       seen (when seen? (agent-last-seen project-dir home wrote))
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
