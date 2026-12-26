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
  "The deadline of a trivial probe this namespace shells out to (kill, ps)."
  30000)

(def ^:private live-children
  "Agent processes this JVM started and is still waiting on.

   nido disables babashka.process's destroy-tree shutdown hook globally, because
   it can park forever after a child has already exited (seen on macOS, where the
   desk and the test suite still run) and leaves every `bb nido:*` hanging in
   shutdown. The cost of that cure is orphans: kill a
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

(defn- read-proc
  "The contents of a /proc file, or nil where it cannot be read.
   Read as bytes, not with slurp: a /proc file reports size 0, and the stream slurp opens on it
   throws \"Invalid argument\" under babashka."
  [path]
  (try (when (fs/exists? path) (String. (fs/read-all-bytes path) "UTF-8")) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :double]]}
  load-average
  "The runtime's 1-minute load average, from /proc/loadavg. Returns nil when it does not read or
   parse.

   The 1-minute figure specifically — a reading meant to be interpreted next to
   an event that just happened, where the 5- and 15-minute averages still carry
   load that had drained before it."
  []
  ;; try/catch: every caller is observability, and instrumentation that can break its caller
  ;; is worse than no reading.
  (try
    ;; `0.52 0.58 0.59 1/1234 5678` — the first field.
    (some->> (read-proc "/proc/loadavg") str/trim (re-find #"^\d+\.\d+") parse-double)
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
  "This boot of the runtime's kernel: its identity — the id the kernel gives the boot,
   /proc/sys/kernel/random/boot_id — and the instant it began, /proc/stat's btime; nil when either
   cannot be read."
  []
  (try
    (let [id  (some-> (read-proc "/proc/sys/kernel/random/boot_id") str/trim)
          sec (some->> (read-proc "/proc/stat") (re-find #"(?m)^btime (\d+)") second)]
      (when (and sec (seq id))
        {:id id :began-at (str (java.time.Instant/ofEpochSecond (parse-long sec)))}))
    (catch Exception _ nil)))

;; ── scope names: the owner a scope was placed for ────────────────────────────
;;
;; Kept to read history: Metrology holds usage recorded under the systemd scopes an older release
;; placed (nido runs in its runtime now, and places none), and reads their owners back from the
;; names alone. A scope's unit name carries its owner. The full form
;; is nido-<kind>-<part>-…-<nonce>.scope, every byte of kind and parts outside [A-Za-z0-9_.:]
;; written \xNN, so a part never holds the "-" that separates parts. An owner too long for the
;; unit-name limit gets nido_s-<kind>-<part prefix>-…-<digest>-<nonce>.scope, which `scope-owner`
;; reports shortened and never as an owner; the full owner is then only in its Description.

(def ^:private unit-name-max
  "The limit on a unit name's length the older release's names kept to, its suffix included."
  255)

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

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  scope-owner
  "The owner unit name `unit` was placed for by an older release — {:kind :parts} exactly — or, for a
   name in the shortened form, {:kind :shortened true :prefixes [..] :digest ..} with no :parts,
   so no reader takes it for a full owner (the full owner is in the scope's Description). nil for
   any unit name that release did not build — the random and digest names scopes carried before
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

