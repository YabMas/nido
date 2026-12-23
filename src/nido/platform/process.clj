(ns nido.platform.process
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.admission :as admission]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]))

(def ^:private probe-ms
  "The deadline of a trivial probe this namespace shells out to (kill, ps, sysctl, busctl,
   systemctl show)."
  30000)

(def ^:private live-children
  "Agent processes this JVM started and is still waiting on.

   nido disables babashka.process's destroy-tree shutdown hook globally, because
   on macOS it parks forever after a child has already exited and leaves every
   `bb nido:*` hanging in shutdown. The cost of that cure is orphans: kill a
   review loop and its judge keeps running, keeps billing, and keeps writing to
   a run directory nothing will read.

   So the children are tracked instead, and one hook stops the ones that are
   still alive. It destroys only what is registered — never a process tree — so
   it cannot reproduce the hang it was written around."
  (atom #{}))

(defn ^{:malli/schema [:=> [:cat] :int]}
  stop-live-children!
  "Stop every registered child that is still running. Returns how many it
   stopped. Called from the shutdown hook, and directly by tests — a reaper that
   only runs at JVM exit is a reaper nothing can check."
  []
  (count
   (filter true?
           (for [^Process p @live-children]
             (try
               (when (.isAlive p)
                 (.destroy p)
                 ;; A judge given no chance to exit leaves a half-written answer
                 ;; file, which the next round would read as this round's. A child is
                 ;; an admission wrapper as often as not, and is killed here alone:
                 ;; it gets the wrapper's whole stop, so what it runs ends first.
                 (when-not (.waitFor p admission/wrapper-stop-ms java.util.concurrent.TimeUnit/MILLISECONDS)
                   (.destroyForcibly p))
                 true)
               (catch Throwable _ nil))))))

(def ^:private exit-notes
  "What this JVM must put on the record before it stops the children it started.

   SIGINT runs shutdown hooks, so the commonest way a person stops a long
   command is also the last moment nido's own code runs — and at that moment the
   only account of what was interrupted is in this process's memory. Each note
   is a nullary fn run for its effect.

   A note that throws is dropped rather than propagated. Shutdown is the one
   moment where an exception costs more than whatever it was reporting: the hook
   thread would die with the children still registered and still running."
  (atom #{}))

(defn ^{:malli/schema [:=> [:cat] :int]}
  run-exit-notes!
  "Run every registered exit note. Returns how many returned without throwing.
   Called from the shutdown hook, and directly by tests — for the reason
   `stop-live-children!` gives."
  []
  (count
   (filter true?
           (for [f @exit-notes]
             (try (f) true (catch Throwable _ nil))))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  at-exit!
  "What the shutdown hook does: put the notes on the record, then stop the
   children.

   THE ORDER IS THE WHOLE VALUE OF HAVING THE NOTES HERE. Destroying a child
   unblocks the thread that was reading it, which then spends the reap's own
   grace unwinding — so a note written after the reap races
   everything that unwinding does. Written before it, the note costs
   milliseconds out of a budget the reap already holds.

   Named rather than inlined into the hook so a test can call it: the ordering
   above is the claim, and a claim only the JVM's own exit can exercise is one
   nothing checks."
  []
  (run-exit-notes!)
  (stop-live-children!))

(defonce ^:private at-exit
  (delay
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable at-exit!))
    true))

(defn ^{:malli/schema [:=> [:cat [:=> [:cat] :any] [:=> [:cat] :any]] :any]}
  with-exit-note
  "Run `f` with `note!` registered to run at JVM shutdown, deregistering however
   f ends.

   Bracketed rather than registered once, because a note describes work that is
   under way: left standing past `f` it would fire on behalf of something that
   has already said how it ended."
  [note! f]
  @at-exit
  (swap! exit-notes conj note!)
  (try (f)
       (finally (swap! exit-notes disj note!))))

(defn ^{:malli/schema [:=> [:cat :any [:=> [:cat] :any]] :any]}
  with-child-registered
  "Run `f` with `proc` registered for shutdown, deregistering however f ends.

   Takes the java.lang.Process rather than babashka's map so both launchers can
   use it — one holds a process map, the other only ever had a shell call."
  [^Process proc f]
  @at-exit
  (swap! live-children conj proc)
  (try (f)
       (finally (swap! live-children disj proc))))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :int]] :map]}
  wait-within!
  "Wait for `proc` (a java.lang.Process) to exit, destroying it once `budget-ms` has passed — a
   SIGTERM, then a forcible kill of it alone `admission/wrapper-stop-ms` later if it is still
   alive, so an admission wrapper has ended what it runs first. nil waits without limit.
   Answers {:exit <int> :timed-out? <bool>}; :timed-out? is true only when this killed it."
  [^Process proc budget-ms]
  (if (nil? budget-ms)
    {:exit (.waitFor proc) :timed-out? false}
    (if (.waitFor proc (long budget-ms) java.util.concurrent.TimeUnit/MILLISECONDS)
      {:exit (.exitValue proc) :timed-out? false}
      (do (.destroy proc)
          (when-not (.waitFor proc admission/wrapper-stop-ms java.util.concurrent.TimeUnit/MILLISECONDS)
            (.destroyForcibly proc))
          {:exit (.waitFor proc) :timed-out? true}))))

(defn ^{:malli/schema [:=> [:cat :int] :boolean]}
  process-alive? [pid]
  (zero? (:exit (launch/sh! {:timeout-ms probe-ms} "kill" "-0" (str pid)))))

(defn ^{:malli/schema [:=> [:cat :int] [:or :int [:enum :gone :unknown]]]}
  process-started
  "When the process now running under `pid` started, in epoch milliseconds; :gone when nothing
   runs under it; :unknown when something does and the OS will not say when it started. A pid
   names whatever process holds it now, so its start is what tells the process a caller recorded
   from a later one given the same number. :unknown is not :gone: it says nothing either way."
  [pid]
  (let [ph (.orElse (java.lang.ProcessHandle/of pid) nil)]
    (if (or (nil? ph) (not (.isAlive ^java.lang.ProcessHandle ph)))
      :gone
      (if-let [start (.orElse (.startInstant (.info ^java.lang.ProcessHandle ph)) nil)]
        (.toEpochMilli ^java.time.Instant start)
        :unknown))))

(defn ^{:malli/schema [:=> [:cat :int] :any]}
  stop-process! [pid]
  (when (process-alive? pid)
    (launch/sh! {:timeout-ms probe-ms :out :inherit :err :inherit} "kill" (str pid))
    (loop [attempt 0]
      (cond
        (not (process-alive? pid)) :stopped
        (>= attempt 20) (do (launch/sh! {:timeout-ms probe-ms :out :inherit :err :inherit} "kill" "-9" (str pid)) :killed)
        :else (do (Thread/sleep 100) (recur (inc attempt)))))))

(defn- kill-pg!
  "Run `kill -<sig> -- -<pgid>`, returning the exit code. Stderr is
   captured (not inherited) so the kernel's EPERM chatter for a vanished
   pgid doesn't reach the user's terminal — that condition is normal at
   teardown and is reported via the return value instead."
  [signal pgid]
  (:exit (launch/sh! {:timeout-ms probe-ms} "kill" (str "-" signal) "--" (str "-" pgid))))

(defn ^{:malli/schema [:=> [:cat :int] :any]}
  stop-process-group!
  "SIGTERM the whole process group pgid, escalating to SIGKILL after a
   grace period. Returns:
     :stopped — leader exited cleanly after SIGTERM
     :killed  — SIGKILL was required and signalled successfully
     :gone    — kill returned non-zero (Darwin returns EPERM when no
                member of the group can be signalled — typical when the
                pgid leader is already a zombie or every survivor has
                re-`setpgid`'d out). Treat as already-stopped: looping
                in this state would just spin against a dead group while
                bb itself stays blocked.
     nil      — leader pid was not alive on entry."
  [pgid]
  (let [leader-pid pgid]
    (when (process-alive? leader-pid)
      (if-not (zero? (kill-pg! "TERM" pgid))
        :gone
        (loop [attempt 0]
          (cond
            (not (process-alive? leader-pid)) :stopped
            (>= attempt 20)
            (if (zero? (kill-pg! "KILL" pgid)) :killed :gone)
            :else (do (Thread/sleep 100) (recur (inc attempt)))))))))

(defn ^{:malli/schema [:=> [:cat] :int]}
  awake-ms
  "Milliseconds on a clock that stands still while the host sleeps — only
   differences between two readings mean anything. A timeout on a process
   nido is waiting for belongs on this clock, not the wall's: a spawned JVM
   makes no progress while the laptop sleeps, and a wall-clock deadline spent
   asleep throws at the first wake, the process having had seconds of the
   budget. On macOS `System/nanoTime` is `mach_absolute_time`, which excludes
   sleep; if a platform's does not, this degrades to wall time, never worse."
  []
  (quot (System/nanoTime) 1000000))

(defn ^{:malli/schema [:=> [:cat :int] :boolean]}
  port-free? [port]
  (try
    (with-open [socket (java.net.ServerSocket.)]
      (.setReuseAddress socket false)
      (.bind socket (java.net.InetSocketAddress. "127.0.0.1" port))
      true)
    (catch Exception _
      false)))

(defn ^{:malli/schema [:=> [:cat :int] :boolean]}
  tcp-open? [port]
  (try
    (with-open [socket (java.net.Socket.)]
      (.connect socket (java.net.InetSocketAddress. "127.0.0.1" port) 500)
      true)
    (catch Exception _
      false)))

(defn- rest-of-band
  "The current clutch's band without its first port, which the clutch's dashboard binds and no pick
   or reservation answers, or nil on a machine not yet adopted, which has no band. A band holds both
   its ends, [lo hi]; the rest is answered half-open, [(inc lo) (inc hi)), as the searches below and
   a project's declared range take it, so its top port is in it."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :clutch  (let [[lo hi] (:band c)] [(inc lo) (inc hi)])
      :legacy  nil
      :refused (throw (ex-info (:why c) (assoc c :refused :no-clutch))))))

(defn- effective-range
  "Where a pick searches: `rng` (a declared [low high)) clipped to the rest of the clutch's band, or
   the whole of that rest where they share no port; `rng` itself before adoption, which may be nil."
  [rng]
  (let [rest (rest-of-band)]
    (cond
      (nil? rest) rng
      (nil? rng) rest
      :else (let [lo (max (first rng) (first rest)) hi (min (second rng) (second rest))]
              (if (< lo hi) [lo hi] rest)))))

(defn ^{:malli/schema [:=> [:cat :string :int :int] :int]}
  deterministic-port
  "A deterministic port from a seed string within [low, high) clipped to the rest of the current
   clutch's band — the band without its first port, the dashboard's — or within the whole of that
   rest where the two share no port; [low, high) itself on a machine not yet adopted. So a session's
   ports are the same every time it comes up. Throws when that range holds no port."
  [seed low high]
  (let [[lo hi] (effective-range [low high])
        h (-> seed hash long (bit-and 0x7fffffff))]
    (when (<= hi lo)
      (throw (ex-info "No port to choose: the range holds no port" {:seed seed :range [lo hi]})))
    (+ lo (mod h (- hi lo)))))

(def browser-blocked-ports
  "Ports every mainstream browser refuses to connect to (Chromium's
   kRestrictedPorts; Firefox and Safari block near-identical lists).

   A session's app port landing here is a silent trap: the service binds,
   listens, and answers curl, so `session:status` reports app alive/listening
   and every nido surface calls the session healthy — while the browser says
   ERR_UNSAFE_PORT and nothing can be tested. The failure looks like a dead
   session and isn't one.

   Listed for the whole port space, not just nido's ranges, because
   `find-available-port` walks upward from its preferred port and can leave
   any range it starts in."
  #{1 7 9 11 13 15 17 19 20 21 22 23 25 37 42 43 53 69 77 79 87 95
    101 102 103 104 109 110 111 113 115 117 119 123 135 137 138 139 143
    161 179 389 427 465 512 513 514 515 526 530 531 532 540 548 554 556 563
    587 601 636 989 990 993 995
    1719 1720 1723 2049
    3659      ; apple-sasl
    4045      ; lockd
    4190      ; sieve
    4444      ; nv-video / krb524
    5060 5061 ; sip / sips
    6000      ; X11
    6566      ; sane-port
    6665 6666 6667 6668 6669 6679 6697  ; irc
    10080})   ; amanda

(def ^:dynamic *picked-ports*
  "Within a runtime start, an atom of every port `find-available-port` has handed out in it — ports
   whose services have not bound them yet, so a free-socket probe alone would hand one out twice;
   nil outside a start. Bound once around the start, so every port its services pick, in or out of
   the pre-allocation, is drawn from one set."
  nil)

(def ^:dynamic *port-owner*
  "Who a port `find-available-port` picks is held for — a runtime's instance id within its start,
   a cluster's own name around its pick — or nil, when the pick is held for nobody. Every pick
   reads the ledger (`port-ledger-path`), a map of port to owner: a port another owner holds is
   never picked, bound or not, since a runtime's unbound ports are invisible to a socket probe. A
   pick made for an owner is published there, under the lock every pick takes."
  nil)

(defn- port-ledger-path []
  (str (fs/path (core/nido-home) "state" "ports.edn")))

(defn- held
  "The ports `ledger` holds for an owner other than `owner`. An owner that names a directory — a
   child's machine directory, which reserve-band! holds a band for — holds nothing once that
   directory is gone, so a verb killed before it released leaves nothing held."
  [ledger owner]
  (into #{} (keep (fn [[p o]]
                    (when (and (not= o owner)
                               (not (and (string? o) (str/starts-with? o "/") (not (fs/exists? o)))))
                      p)))
        ledger))

(defn- search-port
  "The first usable port from `preferred-port`, walking upward; within `rng` [lo hi) when given,
   wrapping at its top and never leaving it. An empty `rng` throws before any port is probed."
  [preferred-port max-attempts taken usable? rng]
  (let [[lo hi] rng
        start   (if (and rng (not (and (<= lo preferred-port) (< preferred-port hi)))) lo preferred-port)
        limit   (if rng (min max-attempts (dec (- hi lo))) max-attempts)
        step    (fn [port] (if (and rng (>= (inc port) hi)) lo (inc port)))]
    (when (and rng (<= hi lo))
      (throw (ex-info "Could not find free port: the range holds no port"
                      {:preferred-port preferred-port :range rng})))
    (loop [port start
           attempts 0]
      (cond
        (and (not (contains? browser-blocked-ports port))
             (not (contains? taken port))
             (not (some-> *picked-ports* deref (contains? port)))
             (usable? port))
        (do (some-> *picked-ports* (swap! conj port))
            port)

        (>= attempts limit)
        (throw (ex-info "Could not find free port"
                        {:preferred-port preferred-port :attempts max-attempts :range rng}))

        :else (recur (step port) (inc attempts))))))

(defn ^{:malli/schema [:=> [:cat :int :int [:? [:map [:probe {:optional true} [:enum :bind :listen]] [:range {:optional true} [:tuple :int :int]]]]] :int]}
  find-available-port
  "The first port at or above `preferred-port` that is free AND openable by a browser, not one
   this runtime start already handed out (`*picked-ports*`), which it is then recorded as, and not
   one another owner holds in the ledger (`*port-owner*`). See `browser-blocked-ports` for why free
   is not sufficient. Free means bindable (`:probe :bind`, the default) or, with `:probe :listen`,
   that nothing listens there — for a server that rebinds a port still in TIME_WAIT, and keeps its
   preferred port across restarts so. The ledger is read, and a pick for an owner published to it,
   under one lock every pick takes, so two picks at once, in any processes, never take one port; a
   published pick is held until release-ports! of its owner. A pick for an owner the ledger already
   holds a port for takes that port again when it is usable, before any search, so a server
   restarted keeps its port — within a runtime's start, whose servers share an owner, only its
   preferred one; and one pick outside a runtime's start (no `*picked-ports*`) lets go
   of the owner's other held ports that nothing holds open, the reservations of the server it
   replaces, so a restart never strands one. A held port something still holds open stays held.

   Where the machine is adopted the search never leaves the rest of the current clutch's band (the
   band without its first port, the dashboard's), wrapping within `:range` — a range a project
   declares — clipped to that rest; before adoption it walks upward from `preferred-port`. The one way nido chooses a port for any server it starts but
   the dashboard."
  ([preferred-port max-attempts]
   (find-available-port preferred-port max-attempts {}))
  ([preferred-port max-attempts {:keys [probe range] :or {probe :bind}}]
   (let [path    (port-ledger-path)
         owner   *port-owner*
         ;; Before adoption a pick walks upward from its preferred port, as it always has.
         rng     (when (rest-of-band) (effective-range range))
         usable? (case probe :bind port-free? :listen (complement tcp-open?))]
     (io/with-file-lock (io/lock-path-for path)
       (fn []
         (let [ledger (or (io/read-edn path) {})
               ;; what the ledger already holds for this owner, a port its stopped server bound
               mine   (when owner
                        (->> ledger
                             (keep (fn [[p o]] (when (= o owner) p)))
                             (remove #(some-> *picked-ports* deref (contains? %)))
                             (filter #(or (nil? rng) (and (<= (first rng) %) (< % (second rng)))))
                             sort))
               ;; Within a runtime's start several servers pick for one owner, so what it holds may
               ;; be another of theirs: a server takes its preferred port again, or walks on from it
               ;; past the others' as it did when it first picked.
               reused (some #(when (and (not (contains? browser-blocked-ports %)) (usable? %)) %)
                            (if *picked-ports* (filter #{preferred-port} mine) mine))
               port   (or (when reused (some-> *picked-ports* (swap! conj reused)) reused)
                          (search-port preferred-port max-attempts (held ledger owner) usable? rng))
               ;; one server's pick, outside a runtime's start: its other held ports that nothing
               ;; holds open any more are the reservations of a server that stopped, let go here
               stale  (when (and owner (nil? *picked-ports*))
                        (set (filter #(and (not= port %) (usable? %)) mine)))
               ledger' (cond-> (into {} (remove (fn [[p _]] (contains? stale p))) ledger)
                         owner (assoc port owner))]
           (when (not= ledger ledger')
             (io/write-edn! path ledger'))
           port))))))

(defn ^{:malli/schema [:=> [:cat :string :int] :Band]}
  reserve-band!
  "Hold `n` consecutive ports for `owner` — the machine directory of a child the caller runs — and
   answer them as a Band, [lo hi] with both ends held: the band of that child's clutch. They lie in
   the rest of the current clutch's band, without its first port; on a machine not yet adopted
   there is no band, and they are found above 20000. Each is free and held by nobody when reserved, and all are published to
   the port ledger under the lock every pick takes, so neither a pick nor another reservation of
   this clutch answers one until release-ports! of `owner`. An owner whose directory is gone holds
   nothing (`held`)."
  [owner n]
  (let [path       (port-ledger-path)
        [blo bhi]  (or (rest-of-band) [20000 60000])]
    (io/with-file-lock (io/lock-path-for path)
      (fn []
        (let [ledger (or (io/read-edn path) {})
              taken  (held ledger owner)
              ok?    (fn [p] (and (not (contains? taken p))
                                  (not (contains? browser-blocked-ports p))
                                  (port-free? p)))
              lo     (loop [lo blo]
                       (cond
                         (> (+ lo n) bhi)
                         (throw (ex-info (str "no " n " consecutive free ports in " [blo (dec bhi)])
                                         {:owner owner :n n :band [blo (dec bhi)]}))
                         :else (if-let [bad (some #(when-not (ok? %) %) (range lo (+ lo n)))]
                                 (recur (inc bad))
                                 lo)))]
          (io/write-edn! path (into ledger (map (fn [p] [p owner])) (range lo (+ lo n))))
          [lo (+ lo n -1)])))))

(defn ^{:malli/schema [:=> [:cat :int] :any]}
  port-holder
  "Who the current clutch's port ledger holds `port` for, or nil when it holds it for nobody."
  [port]
  (get (or (io/read-edn (port-ledger-path)) {}) port))

(defn ^{:malli/schema [:=> [:cat :any :any] :int]}
  held-port!
  "`port`, when the current clutch's port ledger holds it for `owner`; else throws. The one check
   for a server handed its port by its caller rather than picking it: a port platform-process
   picked for that owner, never one it picked for nobody, another owner's, or 0."
  [port owner]
  (if (and (int? port) (some? owner) (= (str owner) (port-holder port)))
    port
    (throw (ex-info (str "port " port " is not held for " owner " in this clutch's port ledger")
                    {:port port :owner owner}))))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  release-ports!
  "Drop every port the ledger holds for `owner` — a runtime whose start failed or which was
   stopped, a child that has exited, or a cluster split moved to another clutch — but any one a
   server still listens on: a release that races the end of the process it was for, or follows a
   stop that did not take, keeps that port held, so nothing is handed a port still in use. It is
   let go of once free, by a later release or by the owner's next pick (`find-available-port`)."
  [owner]
  (let [path (port-ledger-path)]
    (when (fs/exists? path)
      (io/update-edn! path (fn [ledger]
                             (into {} (remove (fn [[p o]] (and (= o owner) (not (tcp-open? p)))))
                                   ledger))))))

(def ^:private chat-owner-prefix "chat:")

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string] [:set :int]] :any]}
  keep-ports-for-chat!
  "Hold every port the ledger holds for `owner`, a runtime that stopped, for the chat still running
   in the Enclosures `chats` instead, but those of `except`: the ports its runtime came up on
   again. The chat may still name them, so nobody else is handed one while it runs: it finds a
   closed port there, never another session's app. They are let go of by the reaper, once those
   Enclosures hold no process (`chat-ports`)."
  [owner chats except]
  (let [path (port-ledger-path)
        to   (str chat-owner-prefix (str/join "+" chats))]
    (when (and (seq chats) (fs/exists? path))
      (io/update-edn! path (fn [ledger]
                             (into {} (map (fn [[p o]] [p (if (and (= o owner) (not (contains? except p))) to o)]))
                                   ledger))))))

(defn ^{:malli/schema [:=> [:cat] [:sequential [:map [:owner :string] [:chats [:vector :string]]]]]}
  chat-ports
  "Who the ledger holds ports for on a chat's behalf (`keep-ports-for-chat!`): each owner, as
   `release-ports!` takes it, with the ids of the Enclosures its chat runs in."
  []
  (->> (vals (or (io/read-edn (port-ledger-path)) {}))
       (filter #(and (string? %) (str/starts-with? % chat-owner-prefix)))
       distinct
       (mapv (fn [o] {:owner o :chats (str/split (subs o (count chat-owner-prefix)) #"\+")}))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  quoted [s]
  (str "'" (str/replace s "'" "'\"'\"'") "'"))

(def ^:private caller-shell-startup
  "Variables that make every non-interactive shell source a file at startup.
   They reach nido from whoever called it: Claude Code exports a project's
   `.claude/settings.json` `env` into every process an agent's Bash tool starts,
   and brian sets `BASH_ENV=env.sh` there."
  ["BASH_ENV" "ENV"])

(defn ^{:malli/schema [:=> [:cat] [:map-of :string :string]]}
  inherited-env
  "This process's environment — the seam a test replaces to stand in for a caller's."
  []
  (into {} (System/getenv)))

(defn ^{:malli/schema [:=> [:cat] [:map-of :string :string]]}
  child-env
  "The environment of a process nido starts: this process's, with the clutch it acts for
   (`clutch/child-env`). A child runs in a worktree, a checkout or a chat directory outside the
   home far more often than in it, so one handed only this process's environment would resolve no
   clutch from its cwd when this process resolved its own from its; every environment nido builds
   for a child starts from this one."
  []
  (merge (inherited-env) (clutch/child-env)))

(defn ^{:malli/schema [:=> [:cat [:maybe [:map-of :string :string]]] [:map-of :string :string]]}
  project-shell-env
  "The whole environment for a shell nido starts to run a project's own code (a
   project-command, a service, a setup step): nido's environment without the
   shell-startup variables its caller exported, with `extra` on top, so `extra`
   may still set them.

   The project command must run as it does from a person's terminal, not
   differently because an agent called it. Inherited, a relative `BASH_ENV`
   (brian's `env.sh`) is sourced by every bash under it whose cwd holds that
   file, and brian's `env.sh` runs `git`. A test that puts a bash-script `git`
   stub first on PATH then recurses: each stub's startup runs `git`, which is
   the stub. On 2026-11-25 that recursed about 47,600 levels deep under a
   seat's `nido:run ci-light`, until the core's cgroup ran out of tasks.

   Pass the result as `:env`, not `:extra-env`: `:extra-env` merges into the
   inherited environment and cannot remove anything from it.

   It carries the clutch this process acts for, as every `child-env` does."
  [extra]
  (merge (apply dissoc (child-env) caller-shell-startup)
         extra))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]}
  log-tail [path lines]
  (if-not (fs/exists? path)
    ""
    (->> (slurp path)
         str/split-lines
         (take-last lines)
         (str/join "\n"))))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe :int]]}
  rss-bytes
  "Resident set size of a pid in bytes, via `ps -o rss= -p <pid>`. The
   `ps` column is KiB on Darwin and Linux, multiplied here by 1024.
   Returns nil if the pid is missing or ps fails."
  [pid]
  (when (pos-int? pid)
    (let [{:keys [exit out]} (launch/sh! {:timeout-ms probe-ms} "ps" "-o" "rss=" "-p" (str pid))]
      (when (zero? exit)
        (some-> out str/trim parse-long (* 1024))))))

(defn- read-proc
  "The contents of a /proc file, or nil where the host has none (macOS) or it cannot be read.
   Read as bytes, not with slurp: a /proc file reports size 0, and the stream slurp opens on it
   throws \"Invalid argument\" under babashka."
  [path]
  (try (when (fs/exists? path) (String. (fs/read-all-bytes path) "UTF-8")) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :double]]}
  load-average
  "The machine's 1-minute load average — from /proc/loadavg on Linux, `sysctl -n vm.loadavg`
   elsewhere. Returns nil when neither reads or parses.

   Shelled out rather than read from the JVM: babashka does not expose
   java.lang.management, so the ManagementFactory route the same code would take
   on the JVM is unavailable here.

   The 1-minute figure specifically — a reading meant to be interpreted next to
   an event that just happened, where the 5- and 15-minute averages still carry
   load that had drained before it."
  []
  ;; Absolute path: /usr/sbin is not on a launchd agent's default PATH, so the
  ;; bare name resolves interactively and throws under the daemon — which is
  ;; where this is actually read. try/catch because a missing or changed sysctl
  ;; must degrade to "unknown", never propagate: every caller is observability,
  ;; and instrumentation that can break its caller is worse than no reading.
  (try
    (if-let [proc (read-proc "/proc/loadavg")]
      ;; `0.52 0.58 0.59 1/1234 5678` — the first field.
      (some-> (re-find #"^\d+\.\d+" (str/trim proc)) parse-double)
      (let [{:keys [exit out]} (launch/sh! {:timeout-ms probe-ms} "/usr/sbin/sysctl" "-n" "vm.loadavg")]
        (when (zero? exit)
          ;; `{ 1.83 2.05 2.11 }` — braces and all, so take the first numeric field.
          (some-> (re-find #"\d+\.\d+" (str out)) parse-double))))
    (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe :int]] :string]}
  human-bytes
  "Format a byte count as a short human-readable string (e.g. \"1.8 GB\").
   Returns \"—\" when v is nil."
  [v]
  (if (nil? v)
    "—"
    (let [units ["B" "KB" "MB" "GB" "TB"]]
      (loop [n (double v) us units]
        (if (or (< n 1024.0) (= 1 (count us)))
          (format "%.1f %s" n (first us))
          (recur (/ n 1024.0) (rest us)))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :map]]}
  host-boot
  "This host boot: its identity — the id the kernel gives the boot — and the instant it began,
   from the kernel's boot time; nil when either cannot be read. On Linux the id is
   /proc/sys/kernel/random/boot_id and the instant /proc/stat's btime; on macOS the
   kern.bootsessionuuid and kern.boottime sysctls.

   Not the boot time as identity: macOS moves kern.boottime when it corrects the clock, so its
   seconds can change within one boot. On 2026-10-27 one boot read as 1792861351 and then
   1792861352, and a daemon restart took the second for a new boot and restarted 51 sessions."
  []
  (try
    (if-let [boot-id (read-proc "/proc/sys/kernel/random/boot_id")]
      (let [id  (str/trim boot-id)
            sec (some->> (read-proc "/proc/stat") (re-find #"(?m)^btime (\d+)") second)]
        (when (and sec (seq id))
          {:id id :began-at (str (java.time.Instant/ofEpochSecond (parse-long sec)))}))
      ;; By absolute path: the daemon runs under launchd, whose PATH has no /usr/sbin, and a
      ;; bare `sysctl` there reads as an unknown boot — every reboot then went unrecorded.
      (let [sysctl (fn [k] (:out (launch/sh! {:timeout-ms probe-ms :check? true} "/usr/sbin/sysctl" "-n" k)))
            sec    (second (re-find #"sec = (\d+)" (sysctl "kern.boottime")))
            id     (str/trim (str (sysctl "kern.bootsessionuuid")))]
        (when (and sec (seq id))
          {:id id :began-at (str (java.time.Instant/ofEpochSecond (parse-long sec)))})))
    (catch Exception _ nil)))

;; ── placement: where a process sits in the host's memory ─────────────────────
;;
;; Three placements, ranked. The core is its own unit (rendered by the daemon's adapter, rank
;; 100, the floor an unprivileged user unit reaches). A SESSION's service runs in a transient
;; scope of its own in `sessions-slice` at rank 200 with no memory cap. A JOB — a core run, a
;; fukan verb — runs in a scope of its own in `jobs-slice` with a hard cap at rank 900, so a
;; runaway is killed among the jobs and a host-wide OOM prefers a job to the core or a session.
;; How a placement is made is this namespace's alone: a caller names the placement and limits it
;; wants and runs the prefix it is given in front of its command.
;;
;; No call site under src/ places through here any more: every process nido starts sits in an
;; Enclosure, placed by its driver (`nido.platform.enclosure.systemd` builds the scope, ranks,
;; caps and the jobs slice's ceiling) [host-protections-kept]. `place` and `adopt!` stay, unused,
;; while the landed metrology claims (canvas/claims/metrology.clj) still name them; the factory
;; design did not restate those claims, and retiring them is the person's call.

(def jobs-slice
  "The slice every job's scope sits in. Its dash makes it `nido.slice/nido-jobs.slice`."
  "nido-jobs.slice")

(def sessions-slice
  "The slice every session service's scope sits in, beside the jobs' under `nido.slice`."
  "nido-sessions.slice")

(def ranks
  "The oom_score_adj each placement gives the process it starts, which every descendant that does
   not set its own inherits. The core's own rank (100) is its unit's, rendered by the daemon."
  {:job 900 :session 200})

(def jobs-slice-limits
  "What every job together may hold: the ceiling on `jobs-slice`. 48G is the host's 89 GB less
   the core (~6 GB), the sessions (~25-30 GB) and about 8 GB for the desktop and kernel; past
   MemoryHigh the kernel throttles jobs, at MemoryMax its memory-cgroup OOM picks one among them."
  {"MemoryHigh" "40G" "MemoryMax" "48G" "MemorySwapMax" "0"})

(def job-heap-option
  "The JVM option every job runs with, appended to any JAVA_TOOL_OPTIONS it already has: a JVM
   sizes its default heap at a quarter of its cgroup's cap, so under an 8G job that is 2 GB. At
   three quarters the heap fills the cap it is killed at; an explicit -Xmx still wins."
  "-XX:MaxRAMPercentage=75")

(def ^:private pre-job-heap-var
  "Where a job keeps the JAVA_TOOL_OPTIONS it was started with, for a session placed beneath it to
   restore: \"x\" before the value when it had one, empty when it had none. Set by the outermost
   job only, so a job beneath a job keeps what preceded them both."
  "NIDO_PRE_JOB_JAVA_TOOL_OPTIONS")

(defn- rank-script
  "The shell that becomes the placed command: it sets its own oom_score_adj — inherited by the
   command it execs, which keeps its pid — and its JVM options, then execs its arguments verbatim.
   A job appends the heap option; a session started beneath a job puts back what preceded the
   job's, so the option sizes only JVMs a job's cap bounds. A rank the kernel refuses still runs
   the command."
  [placement]
  (str "echo " (get ranks placement) " > /proc/self/oom_score_adj 2>/dev/null; "
       (case placement
         :job     (str "if [ -z \"${" pre-job-heap-var "+x}\" ]; then "
                       pre-job-heap-var "=\"${JAVA_TOOL_OPTIONS+x}${JAVA_TOOL_OPTIONS-}\"; "
                       "export " pre-job-heap-var "; fi; "
                       "JAVA_TOOL_OPTIONS=\"${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }" job-heap-option "\"; "
                       "export JAVA_TOOL_OPTIONS; ")
         :session (str "if [ -n \"${" pre-job-heap-var "+x}\" ]; then "
                       "if [ -n \"$" pre-job-heap-var "\" ]; then "
                       "JAVA_TOOL_OPTIONS=\"${" pre-job-heap-var "#x}\"; export JAVA_TOOL_OPTIONS; "
                       "else unset JAVA_TOOL_OPTIONS; fi; "
                       "unset " pre-job-heap-var "; fi; "))
       "exec \"$@\""))

(def run-limits
  "The caps every agent run is placed under, whoever starts it — a core run's scope and a headless
   agent's alike: the processes and threads it may hold at once (TasksMax) and its memory
   (MemoryMax, with no swap). The values and why are `nido.core.turn/run-tasks-max` and
   `nido.core.turn/run-memory-max`'s; they live here so a launcher below Core places by them too."
  {:tasks-max 8000 :memory-max "12G"})

;; ── scope names: the owner a scope was placed for ────────────────────────────
;;
;; A scope's unit name carries its owner, so whoever reads a cgroup path — systemctl, a person, a
;; sampler walking the tree — holds the owner with no second record to keep in step. The full form
;; is nido-<kind>-<part>-…-<nonce>.scope, every byte of kind and parts outside [A-Za-z0-9_.:]
;; written \xNN, so a part never holds the "-" that separates parts. An owner too long for the
;; unit-name limit gets nido_s-<kind>-<part prefix>-…-<digest>-<nonce>.scope, which `scope-owner`
;; reports shortened and never as an owner; the full owner is then only in its Description.

(def ^:private unit-name-max
  "systemd's limit on a unit name's length, its suffix included."
  255)

(def ^:private nonce-hex 16)
(def ^:private digest-hex 16)

(defn- escape-part
  "`s` with every UTF-8 byte outside [A-Za-z0-9_.:] written \\xNN (lowercase hex)."
  [s]
  (let [sb (StringBuilder.)]
    (doseq [b (.getBytes (str s) java.nio.charset.StandardCharsets/UTF_8)]
      (let [c (bit-and (int b) 0xff)]
        (if (or (<= 48 c 57) (<= 65 c 90) (<= 97 c 122) (#{95 46 58} c))
          (.append sb (char c))
          (.append sb (format "\\x%02x" c)))))
    (str sb)))

(defn- unescape-part
  "The string `escape-part` wrote as `s`, or nil when `s` is not one it writes."
  [s]
  (let [out (java.io.ByteArrayOutputStream.)
        n   (count s)]
    (loop [i 0]
      (cond
        (= i n)
        (let [v (String. (.toByteArray out) java.nio.charset.StandardCharsets/UTF_8)]
          (when (= s (escape-part v)) v))

        (= \\ (.charAt ^String s i))
        (when-let [[_ hex] (and (<= (+ i 4) n) (re-matches #"\\x([0-9a-f]{2})" (subs s i (+ i 4))))]
          (.write out (Integer/parseInt hex 16))
          (recur (+ i 4)))

        :else (do (.write out (int (.charAt ^String s i))) (recur (inc i)))))))

(defn- hex-digest [^String s n]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256")
                   (.getBytes s java.nio.charset.StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) d)) 0 n)))

(defn- nonce []
  (subs (str/replace (str (java.util.UUID/randomUUID)) "-" "") 0 nonce-hex))

(defn ^{:malli/schema [:=> [:cat [:map [:kind :keyword] [:parts [:vector :string]]]] :string]}
  scope-name
  "A unit name for a transient scope placed for `owner` — {:kind <keyword> :parts [<key part>…]},
   e.g. {:kind :run :parts [<stream key> <turn id> <run number>]} — unique to this call: no two
   placements share a scope, and a scope still being collected is never reused. The full form
   where it fits systemd's 255-character limit, from which `scope-owner` gives the owner back
   exactly; else the shortened form, which `scope-owner` reports as shortened."
  [{:keys [kind parts]}]
  (when (empty? parts)
    (throw (ex-info "A scope's owner names at least one key part" {:kind kind})))
  (let [k     (escape-part (name kind))
        enc   (mapv escape-part parts)
        n     (nonce)
        full  (str (str/join "-" (concat ["nido" k] enc [n])) ".scope")]
    (if (<= (count full) unit-name-max)
      full
      (let [digest (hex-digest (str/join "-" (cons k enc)) digest-hex)
            fixed  (+ (count "nido_s-") (count k) 1 (count enc) digest-hex 1 nonce-hex (count ".scope"))
            room   (max 0 (quot (- unit-name-max fixed) (max 1 (count enc))))
            prefix (fn [^String p] (subs p 0 (min room (count p))))]
        (str (str/join "-" (concat ["nido_s" k] (map prefix enc) [digest n])) ".scope")))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  scope-owner
  "The owner unit name `unit` was built for by `scope-name` — {:kind :parts} exactly — or, for a
   name in the shortened form, {:kind :shortened true :prefixes [..] :digest ..} with no :parts,
   so no reader takes it for a full owner (the full owner is in the scope's Description). nil for
   any unit name `scope-name` did not build — the random and digest names scopes carried before
   owners were named among them. Pure: the name alone. A path is read by its last
   segment, so a cgroup path answers as its scope does."
  [unit]
  (let [leaf (last (str/split (str unit) #"/"))]
    (when-let [[_ body] (re-matches #"(.+)\.scope" (str leaf))]
      (let [segs (str/split body #"-" -1)
            nonce? #(re-matches #"[0-9a-f]{16}" (str %))]
        (case (first segs)
          "nido"
          (when (and (>= (count segs) 4) (nonce? (peek segs)))
            (let [kind  (unescape-part (second segs))
                  parts (mapv unescape-part (subvec segs 2 (dec (count segs))))]
              (when (and (seq kind) (every? some? parts)
                         (> (count leaf) 0) (<= (count leaf) unit-name-max))
                {:kind (keyword kind) :parts parts})))

          "nido_s"
          (when (and (>= (count segs) 5) (nonce? (peek segs))
                     (re-matches #"[0-9a-f]{16}" (nth segs (- (count segs) 2))))
            (let [kind (unescape-part (second segs))]
              (when (seq kind)
                {:kind (keyword kind) :shortened true
                 :prefixes (subvec segs 2 (- (count segs) 2))
                 :digest (nth segs (- (count segs) 2))})))

          nil)))))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]} run-scope?
  "Whether unit name `unit` (or a cgroup path, read by its last segment) is a run's scope: one
   `scope-owner` reads as a :run, full or shortened, or one in the form runs' scopes were named
   before owners were — nido-run-<16 hex digits>.scope — which `scope-owner` answers nil for, since
   that name carries no owner to give back. Pure: the name alone."
  [unit]
  (let [leaf (last (str/split (str unit) #"/"))]
    (boolean (or (= :run (:kind (scope-owner leaf)))
                 (re-matches #"nido-run-[0-9a-f]{16}\.scope" (str leaf))))))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]} legacy-session-scope?
  "Whether unit name `unit` (or a cgroup path, read by its last segment) is a scope a release older
   than owner-named scopes placed a session's service or a Postgres cluster in —
   nido-session-<32 hex>.scope or nido-pg-<32 hex>.scope — whose name carries no owner, so
   `scope-owner` answers nil for it and nothing reading the name can attribute what it holds.
   Pure: the name alone."
  [unit]
  (let [leaf (last (str/split (str unit) #"/"))]
    (boolean (re-matches #"nido-(?:session|pg)-[0-9a-f]{32}\.scope" (str leaf)))))

(defn- owner-description
  "The scope's Description: its full owner, for a person reading systemctl --user status."
  [{:keys [kind parts]}]
  (str "nido " (name kind) " " (pr-str (vec parts))))

(defn ^{:malli/schema [:=> [:cat :string [:enum :job :session] :map [:maybe [:map [:kind :keyword] [:parts [:vector :string]]]]] [:vector :string]]}
  placement-argv
  "What to run in front of a command so it is placed at `placement` through `systemd-run`: a
   transient user scope of its own named for `owner` (`scope-name`), its Description the full
   owner, in the placement's slice, with its rank and IOAccounting on. A :job scope carries
   `:memory-max` (a systemd size, e.g. \"12G\"), MemorySwapMax=0 and OOMPolicy=kill — a job past
   its cap dies whole — and `:tasks-max` when given. A :session scope carries no memory cap and
   OOMPolicy=continue, so an OOM kill of one process in it never stops the rest. The command after
   it reaches the process verbatim: systemd-run expands no `$`. Only the availability probe, here,
   passes no owner, and systemd names its scope."
  [systemd-run placement {:keys [memory-max tasks-max]} owner]
  (into [systemd-run "--user" "--scope" "--quiet" "--collect" "--expand-environment=no"]
        (concat
         (when owner [(str "--unit=" (scope-name owner)) (str "--description=" (owner-description owner))])
         [(str "--slice=" (if (= :job placement) jobs-slice sessions-slice))
          "-p" "IOAccounting=yes"]
         (case placement
           :job     (concat ["-p" (str "MemoryMax=" memory-max) "-p" "MemorySwapMax=0" "-p" "OOMPolicy=kill"]
                            (when tasks-max ["-p" (str "TasksMax=" tasks-max)]))
           :session ["-p" "OOMPolicy=continue"])
         ["--" "sh" "-c" (rank-script placement) "sh"])))

(defn- size-bytes
  "A systemd size (\"48G\", \"512M\", \"0\") in bytes."
  [s]
  (let [[_ n u] (re-find #"^(\d+)([KMGT]?)$" (str s))]
    (* (parse-long n) (case u "K" 1024 "M" (* 1024 1024) "G" (* 1024 1024 1024)
                         "T" (* 1024 1024 1024 1024) 1))))

(defn- bus-call
  "Call the user manager's D-Bus method `method` with signature `sig` and `args`; whether it
   answered. Through busctl, the manager's own client: nothing here links a D-Bus library."
  [method sig & args]
  (try
    (zero? (:exit (launch/sh! {:timeout-ms probe-ms}
                         (into ["busctl" "--user" "call" "org.freedesktop.systemd1"
                                "/org/freedesktop/systemd1" "org.freedesktop.systemd1.Manager"
                                method sig]
                               (map str args)))))
    (catch Exception _ false)))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  ensure-jobs-slice!
  "Give `jobs-slice` its ceiling (`jobs-slice-limits`), at runtime, whether or not it is active
   yet: the manager loads the slice to take them. Whether it answered."
  []
  (apply bus-call "SetUnitProperties" "sba(sv)" jobs-slice "true" (count jobs-slice-limits)
         (mapcat (fn [[k v]] [k "t" (size-bytes v)]) jobs-slice-limits)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :map] :boolean]}
  placement-available?
  "Whether `systemd-run` (a path, or nil for none) can place a job on this host: the jobs' slice
   takes its ceiling and a job scope with `limits` — every property a job is placed with — starts
   `true` and exits 0 within 10s. A binary on PATH proves no manager answers, and a systemd too
   old for a flag would refuse every job, so the probe is a placement."
  [systemd-run limits]
  (boolean
   (when systemd-run
     (try
       (when (ensure-jobs-slice!)
         (zero? (:exit (launch/sh! {:timeout-ms 10000 :err :out}
                                   (conj (placement-argv systemd-run :job limits nil) "true")))))
       (catch Exception _ false)))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  host-systemd-run
  "systemd-run's path on this host when it is Linux and has one on PATH; nil elsewhere (macOS)."
  []
  (when (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux")
    (some (fn [d] (let [f (java.io.File. ^String d "systemd-run")] (when (.canExecute f) (str f))))
          (str/split (or (System/getenv "PATH") "") (re-pattern java.io.File/pathSeparator)))))

(def ^:private host-placement
  (delay (let [sr (host-systemd-run)]
           (when (placement-available? sr {:memory-max "1G"}) sr))))

(defn ^{:malli/schema [:=> [:cat [:enum :job :session] :map [:map [:kind :keyword] [:parts [:vector :string]]]] [:vector :string]]}
  place
  "What to run in front of a command to place it at `placement` with `limits`, in a scope named
   for `owner` ({:kind :parts}, `scope-name`) — through the `:systemd-run` the limits carry, where a
   caller probed one itself, else the host's, probed once per process — or [] where neither
   places, and the command starts where its caller is, as before placements."
  [placement limits owner]
  (if-let [sr (or (:systemd-run limits) @host-placement)]
    (placement-argv sr placement (dissoc limits :systemd-run) owner)
    []))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe :string]]}
  cgroup-of
  "The cgroup v2 path `pid` is in, as /proc/<pid>/cgroup names it; nil when it cannot be read."
  [pid]
  (some->> (read-proc (str "/proc/" pid "/cgroup"))
           str/split-lines
           (some #(when (str/starts-with? % "0::") (subs % 3)))))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :int]]}
  cgroup-pids
  "The processes in cgroup `cgroup` (a path as `cgroup-of` names it), its own members only; empty
   when it cannot be read."
  [cgroup]
  (vec (keep parse-long (some-> (read-proc (str "/sys/fs/cgroup" cgroup "/cgroup.procs"))
                                str/split-lines))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  unit-cgroup
  "The cgroup of user unit `unit` (e.g. \"nido-core.service\") as the user manager names it, or
   nil when it has none: a unit not running, or a host without one. Asked of the manager, so it
   answers the same from a login session's scope as from inside the manager's own tree."
  [unit]
  (try
    (let [{:keys [exit out]} (launch/sh! {:timeout-ms probe-ms}
                                         "systemctl" "--user" "show" "-p" "ControlGroup" "--value" unit)
          cg (str/trim (str out))]
      (when (and (zero? exit) (str/starts-with? cg "/")) cg))
    (catch Exception _ nil)))

(defn- recursive-protection?
  "Whether the cgroup2 hierarchy is mounted with memory_recursiveprot (systemd's default), under
   which a cgroup's protection it does not claim is shared among its children by their usage."
  []
  (boolean (some->> (read-proc "/proc/mounts") (re-find #"(?m)^\S+ /sys/fs/cgroup cgroup2 \S*memory_recursiveprot"))))

(defn- effective-protection
  "The kernel's `effective_protection` (mm/page_counter.c): what a cgroup using `usage` and asking
   for `setting` holds of the `parent-effective` its parent holds, when the parent uses
   `parent-usage` and its children together claim `siblings` (each its usage up to its setting).
   Claims past what the parent holds are scaled down to it; with `recursive?` what the children
   leave unclaimed is shared among them by their unprotected usage."
  [usage parent-usage setting parent-effective siblings recursive?]
  (let [protected (min usage setting)]
    (cond
      (> siblings parent-effective) (quot (*' protected parent-effective) siblings)
      (and recursive? (> parent-effective siblings) (> usage protected) (> parent-usage siblings))
      (+' protected (quot (*' (-' parent-effective siblings) (-' usage protected)) (-' parent-usage siblings)))
      :else protected)))

(defn ^{:malli/schema [:=> [:cat :string [:? :string] [:? :boolean]] [:maybe :map]]}
  memory-floor-blocker
  "Why the MemoryLow on cgroup `cgroup` does not hold in full now, or nil when it does: derived as
   the kernel derives effective protection (`effective-protection`), from the top-level cgroup —
   which holds what it asks for — down every ancestor to `cgroup`, from each level's memory.low
   and memory.current and its siblings'. Answers {:at the first level holding less than `cgroup`
   asks for, :low that level's memory.low, :holds what `cgroup` holds, :wants what it asks for (its
   memory.low, up to its usage)}. A snapshot: a share depends on usage, so it moves with load. Only
   root can raise a floor above the user manager. Read under the hierarchy mounted at `root`
   (default /sys/fs/cgroup, as the host mounts it), with `recursive?` memory_recursiveprot."
  ([cgroup] (memory-floor-blocker cgroup "/sys/fs/cgroup" (recursive-protection?)))
  ([cgroup root recursive?]
   (let [num (fn [dir file] (let [v (some-> (read-proc (str dir "/" file)) str/trim)]
                              (cond (= "max" v) Long/MAX_VALUE v (or (parse-long v) 0) :else 0)))
         low (fn [dir] (num dir "memory.low"))
         usage (fn [dir] (num dir "memory.current"))
         parts (vec (remove str/blank? (str/split cgroup #"/")))
         chain (mapv #(str "/" (str/join "/" (take % parts))) (range 1 (inc (count parts))))
         dir #(str root %)
         elows (reduce (fn [acc cg]
                         (let [parent (str/replace cg #"/[^/]+$" "")
                               kids (->> (fs/list-dir (dir parent)) (filter fs/directory?) (map str))
                               siblings (reduce +' 0 (map #(min (usage %) (low %)) kids))]
                           (conj acc (effective-protection (usage (dir cg)) (usage (dir parent)) (low (dir cg))
                                                           (peek acc) siblings recursive?))))
                       [(low (dir (first chain)))]
                       (rest chain))
         target (dir (peek chain))
         wants (min (usage target) (low target))
         holds (peek elows)]
     (when (or (zero? (low target)) (< holds wants))
       (let [at (or (some (fn [[cg e]] (when (< e wants) cg)) (map vector chain elows)) (peek chain))]
         {:at at :low (low (dir at)) :holds holds :wants wants})))))

(defn ^{:malli/schema [:=> [:cat [:sequential :int] [:enum :session] :map] :map]}
  adopt!
  "Move the live processes `pids` into a transient scope of their own at `placement` — today
   only :session: `sessions-slice`, OOMPolicy=continue, rank 200 — through the user manager,
   which moves them while they run. Answers {:scope name :adopted [pid] :failed [{:pid :why}]}:
   a pid the manager would not move stays where it was, and is named; so is one it moved whose
   rank the kernel refused, which sits in the scope at the rank it had. The scope is named for
   `owner` ({:kind :parts}, `scope-name`) and described by it."
  [pids placement owner]
  (let [unit (scope-name owner)
        live (filterv process-alive? pids)
        gone (mapv (fn [p] {:pid p :why "not running"}) (remove (set live) pids))]
    (if (empty? live)
      {:scope nil :adopted [] :failed gone}
      (if (apply bus-call "StartTransientUnit" "ssa(sv)a(sa(sv))" unit "fail" 6
                 (concat ["PIDs" "au" (count live)] live
                         ["Slice" "s" sessions-slice "OOMPolicy" "s" "continue"
                          "CollectMode" "s" "inactive-or-failed"
                          "Description" "s" (owner-description owner)
                          "IOAccounting" "b" "true" 0]))
        (let [moved? (fn [p] (some-> (cgroup-of p) (str/ends-with? (str "/" unit))))]
          ;; The manager answers before it has moved every pid; give it a moment to.
          (loop [n 0] (when (and (< n 20) (not (every? moved? live))) (Thread/sleep 50) (recur (inc n))))
          (let [{moved true missed false} (group-by (comp boolean moved?) live)
                rank (get ranks placement)
                {ranked true unranked false}
                (group-by (fn [p] (try (spit (str "/proc/" p "/oom_score_adj") (str rank)) true
                                       (catch Exception _ false)))
                          moved)]
            {:scope unit :adopted (vec ranked)
             :failed (-> gone
                         (into (map (fn [p] {:pid p :why "the manager did not move it"})) missed)
                         (into (map (fn [p] {:pid p :why (str "moved into " unit " but its oom_score_adj "
                                                               rank " was refused")}))
                               unranked))}))
        {:scope nil :adopted []
         :failed (into gone (map (fn [p] {:pid p :why "the manager refused the scope"})) live)}))))
