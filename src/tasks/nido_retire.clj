(ns tasks.nido-retire
  "The host's half of a clutch's cutover, run on the machine it leaves, outside nido's runtime.

   `bb nido:runtime:retire-host`, its first step. A host clutch's three services were supervised by
   the host — LaunchAgents on macOS, systemd --user units on Linux — with KeepAlive and RunAtLoad, so
   a core killed by hand came back, and the next login started the old core, intake and dashboard
   against the old home beside the runtime's: two intakes on one Slack app, two dashboards on one
   port. This verb takes them out of the host's hands for good, waits for the Attempts they left
   running, and ends every other process a record under the home names.

   `bb nido:runtime:carry-credentials`, run on the export before it is imported: the credentials
   only the host can read — its Keychain, `gh auth token`, the Claude token — written into the
   export beside the home, so the import stores them before anything of the clutch starts.

   It runs with the host's own babashka, outside every Enclosure — the host is no longer where nido
   runs — so it declares itself unenclosed, as the desk does (`launch/desk-unenclosed!`), and each
   process it starts is a bounded call under its deadline alone. The only processes it ends are
   ones a record under the home names by pid and shown to be the one recorded (`standing-of`), never
   one found by a pattern."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]
            [nido.platform.task-args :as task-args]
            [tasks.nido-clutch :as clutch-task]))

(def ^:private roles ["core" "intake" "dashboard"])

(defn- mac? [] (str/includes? (str/lower-case (System/getProperty "os.name")) "mac"))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:vector :string]]}
  unit-names
  "The names the host's supervisor knows clutch `clutch`'s services by, one per role: on macOS
   LaunchAgent labels dev.nido.<clutch>.<role>, on Linux systemd --user units
   nido-<clutch>-<role>.service; the legacy home's (no clutch) dev.nido.<role> / nido-<role>. Pure
   but for the OS it reads."
  [clutch]
  (vec (for [r roles]
         (if (mac?)
           (str "dev.nido." (when clutch (str clutch ".")) r)
           (str "nido-" (when clutch (str clutch "-")) r ".service")))))

(def retired-file
  "The record a successful retire leaves at the home's root, which an export run in the release
   image — where it cannot see the host's processes — requires before it copies a host's home. A
   retire removes an earlier one's as it starts: it vouches for the services that retire ended,
   never for the ones started again since."
  "retired-host.edn")

(defn- run [& argv]
  (launch/sh! {:timeout-ms 60000} argv))

(defn- uid [] (str/trim (:out (run "id" "-u"))))

(defn- held?
  "Whether the host's supervisor holds service `unit` now: true, false, or the words it answered
   where it did not say. Its file is no evidence: one moved aside, or deleted, leaves the service
   loaded until it is booted out."
  [unit]
  (if (str/ends-with? unit ".service")
    (let [{:keys [exit out err]} (run "systemctl" "--user" "show" "-p" "LoadState,ActiveState" unit)
          v (into {} (keep #(let [[k x] (str/split % #"=" 2)] (when x [k x]))) (str/split-lines (or out "")))]
      (cond (not (and (zero? exit) (v "LoadState") (v "ActiveState"))) (str/trim (str out err))
            (and (= "not-found" (v "LoadState")) (contains? #{"inactive" "failed"} (v "ActiveState"))) false
            :else true))
    ;; launchctl exits 113 for a service its domain does not hold, and otherwise for one it cannot ask of
    (let [{:keys [exit out err]} (run "launchctl" "print" (str "gui/" (uid) "/" unit))]
      (case (long exit) 0 true, 113 false, (str "launchctl print exited " exit ": " (str/trim (str err out)))))))

(defn- let-go?
  "Whether the supervisor holds `unit` no longer, asked for up to ten seconds: a boot out answers
   before its service has gone. True, or why not."
  [unit]
  (loop [n 20]
    (let [h (held? unit)]
      (cond (false? h) true
            (pos? n)   (do (Thread/sleep 500) (recur (dec n)))
            (true? h)  "the supervisor still holds it"
            :else      h))))

(defn- systemd-standing
  "Whether systemd neither runs service `unit` nor would start it at a login: {:ended? :gone? :said}, :gone?
   that it has no file of it, :said what it answered."
  [unit]
  (let [on   (str/trim (:out (run "systemctl" "--user" "is-active" unit)))
        {:keys [out err]} (run "systemctl" "--user" "is-enabled" unit)
        said (str/trim (str out))
        gone? (or (= "not-found" said)
                  ;; said of the unit by name: a bus that is not there is "No such file or directory" too
                  (and (= "" said)
                       (boolean (some #(and (str/includes? % unit) (re-find #"(?i)no such file|not[- ]found|could not be found" %))
                                      (str/split-lines (str err))))))]
    {:gone?  gone?
     :ended? (boolean (and (contains? #{"inactive" "failed" "unknown"} on)
                           (or gone? (contains? #{"disabled" "masked" "static" "linked"} said))))
     :said   (str "it is " on ", and " (if (= "" said) (str "whether a login starts it is not known: " (str/trim (str err))) said))}))

(defn- plist-of [unit] (fs/path (fs/home) "Library" "LaunchAgents" (str unit ".plist")))

(defn- unit-back
  "Why service `unit`, taken out of the host supervisor's hands, runs or would run again, or nil."
  [unit]
  (if (str/ends-with? unit ".service")
    (let [{:keys [ended? said]} (systemd-standing unit)] (when-not ended? said))
    (let [h (held? unit)]
      (cond (true? h) "the supervisor holds it again"
            h h
            (fs/exists? (plist-of unit)) (str "a login would start it: " (plist-of unit))))))

(defn- retire-unit!
  "Take service `unit` out of the host supervisor's hands: on macOS boot it out of the person's GUI
   domain and move its plist into ~/Library/LaunchAgents/retired-nido/, so no login loads it
   again; on Linux `systemctl --user disable --now`, then ask whether it runs and whether a login
   would start it: a disable that failed is :failed while the unit has a file, stopped or not. Answers what it did; `dry-run?` only says.
   :absent is the supervisor's own answer beside a missing file: a unit it still holds is retired
   again, whatever an earlier retire moved, and one it cannot be asked of is :failed, saying why."
  [unit dry-run?]
  (let [held (held? unit)]
    (if (str/ends-with? unit ".service")
      (cond (string? held) {:unit unit :did :failed :why held}
            (not held)     {:unit unit :did :absent}
            dry-run?       {:unit unit :did :would-disable}
            :else (let [off  (run "systemctl" "--user" "disable" "--now" unit)
                        off? (zero? (:exit off))
                        ;; disable knows the unit by its file; one whose file is gone is only stopped
                        stop (when-not off? (run "systemctl" "--user" "stop" unit))
                        {:keys [ended? gone? said]} (systemd-standing unit)]
                    (if (and ended? (or gone? off?))
                      {:unit unit :did :disabled}
                      {:unit unit :did :failed
                       :why (str/join " " (remove str/blank?
                                                  [(str/trim (str (:err off))) (str/trim (str (:err stop))) said]))})))
      (let [plist  (plist-of unit)
            into   (fs/path (fs/parent plist) "retired-nido" (str unit ".plist"))
            plist? (fs/exists? plist)]
        (cond (string? held)                 {:unit unit :did :failed :why held}
              (and (not held) (not plist?))  {:unit unit :did :absent}
              dry-run?                       {:unit unit :did :would-boot-out}
              :else (do (when held (run "launchctl" "bootout" (str "gui/" (uid) "/" unit)))
                        (when plist?
                          (fs/create-dirs (fs/parent into))
                          (fs/move plist into {:replace-existing true}))
                        (let [gone (let-go? unit)]
                          (cond-> (if (true? gone)
                                    {:unit unit :did :booted-out}
                                    {:unit unit :did :failed
                                     :why (str gone " — boot it out: launchctl bootout gui/" (uid) "/" unit)})
                            (fs/exists? into) (assoc :kept (str into))))))))))

(defn- alive? [pid]
  (boolean (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .isAlive)))

(defn- pid-of-file
  "The pid a record file names: its first line's first number, or a map's :pid."
  [f]
  (let [s (try (slurp (str f)) (catch Exception _ ""))]
    (or (some-> (re-find #"^\s*(\d+)\s*$" (first (str/split-lines (str s " ")))) second parse-long)
        (try (let [v (edn/read-string s)] (when (and (map? v) (int? (:pid v))) (:pid v)))
             (catch Exception _ nil)))))

(defn- recorded-alive?
  "Whether `pid`, recorded in file `f`, is the process still running: alive, and started no later
   than the record was written, so a pid the host reused since is not read as the recorded one."
  [pid f]
  (and (alive? pid)
       (let [started (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .info .startInstant (.orElse nil))]
         (or (nil? started)
             (<= (.toEpochMilli ^java.time.Instant started) (+ 2000 (.toMillis (fs/last-modified-time f))))))))

(defn- session-service?
  "Whether `file`, relative to the home, lies in the run directory of a session's service — a Job
   of a session's stream (`session:<project>/<instance>`, its launch directory
   launch/jobs/session%3A…), which runs as long as the session does: a front, a private cluster."
  [file]
  (str/starts-with? (str file) "launch/jobs/session%3A"))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :map]]}
  host-turns
  "The Attempts still running on the host out of home `home` — a turn, a check, a suite, which on
   a host outlived the core that started it: each pid record of an Attempt that wrote no exit yet
   (launch/jobs/<job>/attempt-<n>/, and the older core/turns/<ws>/<turn>/run-<n>/) whose recorded
   process still runs, as {:turn <its directory under the home> :pid}. A session's service is no
   such Attempt (`session-service?`): it ends with its session, never on its own."
  [home]
  (vec (for [[base pat] [["launch/jobs" "*/attempt-*/pid"] ["core/turns" "*/*/run-*/pid"]]
             :let [d (fs/path home base)]
             f (when (fs/directory? d) (fs/glob d pat))
             :when (not (session-service? (fs/relativize home f)))
             :when (not (fs/exists? (fs/path (fs/parent f) "exit")))
             :let [pid (pid-of-file f)]
             :when (and pid (recorded-alive? pid f))]
         {:turn (str (fs/relativize home (fs/parent f))) :pid pid})))

(defn- attempt-record?
  "Whether `file`, relative to the home, is the pid record of an Attempt the retire awaits
   (launch/jobs/<job>/attempt-<n>/pid, or the older core/turns/<ws>/<turn>/run-<n>/pid) — a turn, a
   check, a suite, never ended — and not a session's service (`session-service?`), which is ended
   with its session."
  [file]
  (boolean (and (or (re-matches #"launch/jobs/[^/]+/attempt-\d+/pid" (str file))
                    (re-matches #"core/turns/[^/]+/[^/]+/run-\d+/pid" (str file)))
                (not (session-service? file)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  to-end
  "Of `recorded` — every recorded pid a process holds, as the export's scan
   answers them ({:dir :file :pid}, relative to the home) — those the retire ends: every one but an
   Attempt's (`attempt-record?`), whatever else names its pid, each once by pid, as {:pid :files :postmaster?}.
   A record its process is younger than (:younger?) makes that process neither an Attempt nor a postmaster. Whatever a record
   under the home names: a session's REPL, its fronts, a private cluster, the shared, template and
   test clusters, a preview, a service a session started and the wrapper it runs under. A postmaster
   is one a cluster's postmaster.pid names. Postmasters last. Pure."
  [recorded]
  (->> (group-by :pid recorded)
       (remove (fn [[_ rs]] (some #(and (attempt-record? (:file %)) (not (:younger? %))) rs)))
       (map (fn [[pid rs]]
              {:pid pid
               :files (vec (sort (distinct (map :file rs))))
               :postmaster? (boolean (some #(and (= "postmaster.pid" (str (fs/file-name (:file %)))) (not (:younger? %))) rs))}))
       (sort-by (juxt :postmaster? :pid))
       vec))

(defn- started-ms
  "When process `pid` started, in epoch milliseconds, or nil where it is gone or the host does not say."
  [pid]
  (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) .info .startInstant (.orElse nil)
          (as-> ^java.time.Instant i (.toEpochMilli i))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map] [:sequential :string]] [:enum :recorded :doubt :other]]}
  standing-of
  "Whether a process that runs — `proc`, its :started (epoch ms), :args and :cwd, each nil where the
   host did not say — is the one `records` name by its pid (the export's scan's: :file, and where the
   entry says so when it was written, :at, the directories it names, :dirs, and its :instance-id). A
   pid the host gave to another process since is in a record too, and the file a registry is kept in
   is written again for any session, so its time alone shows nothing: of an entry that gives none, nothing
   shows that the process is older than it.
   :recorded — by one record, it started no later than the time the entry gives and its command line or its
   directory names the clutch: one of `roots` (the home, its projects' checkouts and worktrees), a
   directory of the entry's, or its session's instance. :other — by every record, it started after
   the entry was written and names none of it, both its command line and its directory read. Else :doubt. Pure."
  [{:keys [started args cwd]} records roots]
  (let [names? (fn [dirs s] (and s (seq dirs) (not= s ((clutch/relocator (zipmap dirs (repeat "\u0000"))) s))))
        of (fn [{:keys [file at dirs instance-id]}]
             (let [inst  (or instance-id (second (re-find #"^state/([^/]+)/" (str file))))
                   named (or (names? (into (vec roots) dirs) args) (names? (into (vec roots) dirs) cwd)
                             (and inst (re-find (re-pattern (str "(?<![\\w.-])" (java.util.regex.Pattern/quote inst) "(?![\\w.-])"))
                                                (str args " " cwd))))
                   late  (and at started (> started (+ at 2000)))]
               (cond (and named at started (not late)) :recorded
                     (and late (not named) args cwd)   :other
                     :else                             :doubt)))
        by (map of records)]
    (cond (some #{:recorded} by) :recorded
          (and (seq by) (every? #{:other} by)) :other
          :else :doubt)))

(declare clutch-roots canonical-or-self cwd-of)

(defn- standing
  "Process `pid`'s :standing (`standing-of`) by `records`, with what it was judged on: :started, :args, :cwd —
   :started read before the others, so what they say of a process that ended meanwhile, or of the one its pid
   went to, is told by `runs-still?`."
  [home pid records]
  (let [started (started-ms pid)
        ps   (run "ps" "-ww" "-o" "args=" "-p" (str pid))
        args (when (zero? (:exit ps)) (not-empty (str/trim (:out ps))))
        proc {:started started :args args :cwd (some-> (cwd-of pid) canonical-or-self)}]
    (assoc proc :standing (standing-of proc
                                       (for [r records]
                                         (update r :dirs #(into (set %) (map canonical-or-self) %)))
                                       (vec (distinct (cons (str home) (clutch-roots home))))))))

(defn- runs-still?
  "Whether the process `p` ({:pid}, and the :started it was found with) runs still — it, not another
   the host gave its pid to since."
  [{:keys [pid started]}]
  (and (alive? pid) (or (nil? started) (= started (started-ms pid)))))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :map]]}
  host-processes
  "Every process a record under home `home` names that still runs, but the host's Attempts
   (`to-end`), read by the export's own scan (`tasks.nido-clutch/recorded-processes`), each with its
   :standing — :recorded, or :doubt where nothing shows it is the one recorded — and the :started,
   :args and :cwd it was judged on. One shown to be another's (`standing-of`'s :other) is none, and
   neither is one that ended before it was judged (`runs-still?`). Refused where the host does not
   list its processes."
  [home]
  (let [recorded (clutch-task/recorded-processes (str home) [(str home)])
        by       (group-by :pid recorded)]
    (vec (for [p (to-end recorded)
               :let [p (merge p (standing home (:pid p) (by (:pid p))))]
               :when (and (not= :other (:standing p)) (runs-still? p))]
           p))))

(defn- await-gone
  "Wait up to `ms` for every process of `ps` to end; answers those that still run."
  [ps ms]
  (let [until (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [left (filterv runs-still? ps)]
        (if (or (empty? left) (> (System/currentTimeMillis) until))
          left
          (do (Thread/sleep 250) (recur)))))))

(def ^:dynamic *grace-ms*
  "How long the processes that are no postmaster, then the postmasters, are each given to end once
   signalled: {:term 20000 :fast 60000} unless a caller binds it."
  {:term 20000 :fast 60000})

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:vector :map]]}
  end-processes!
  "End `ps` (`to-end`'s) by their recorded pids: every process that is no postmaster first, by
   SIGTERM — they are the postmasters' clients — awaited; then each postmaster by SIGINT, Postgres's
   fast shutdown, which ends its clients' connections (SIGTERM is its smart shutdown, which waits
   for every client to leave), awaited. Each is looked at again as it is signalled: one that ended
   since, its pid another's now, is sent nothing. Never by pattern, never SIGKILL: what does not end
   is answered, for the person to see named. Answers what still runs."
  [ps]
  (let [{pms true others false} (group-by (comp boolean :postmaster?) ps)
        end! (fn [sig why {:keys [pid files] :as p}]
               (when (runs-still? p)
                 (println (str "  ending pid " pid " (SIG" sig why ") · " (str/join ", " files)))
                 (run "kill" (str "-" sig) (str pid))))]
    (doseq [p others] (end! "TERM" "" p))
    (let [left (await-gone others (:term *grace-ms*))]
      (doseq [p pms] (end! "INT" ", fast shutdown" p))
      (into left (await-gone pms (:fast *grace-ms*))))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] [:vector :map]]}
  ended-attempts
  "How each Attempt of `turns` (directories under home `home`) the retire waited for ended:
   {:turn :exit}, :exit the code its wrapper wrote, or nil for one that ended writing none (killed).
   One that wrote its exit is carried with it by the export, and the runtime's core reads its
   outcome from it once imported (`nido.platform.launch/apart-attempt?`) — never as gone with its
   launcher; one with none is recorded failed, its launcher gone."
  [home turns]
  (vec (for [t turns
             :let [f (fs/path home t "exit")]]
         {:turn t :exit (when (fs/exists? f)
                          (some-> (re-find #"-?\d+" (slurp (str f))) parse-long))})))

(defn- port-free? [port]
  (try (with-open [_ (java.net.Socket. "127.0.0.1" (int port))] false)
       (catch Exception _ true)))

(defn- home-and-port
  "The home clutch `clutch` lives in on this machine, and its dashboard's port: the first of its
   band in ~/.nido/clutches.edn, 8800 for the legacy home."
  [clutch machine]
  (let [m   (or machine (str (fs/path (fs/home) ".nido")))
        reg (try (edn/read-string (slurp (str (fs/path m "clutches.edn")))) (catch Exception _ nil))
        c   (some #(when (= clutch (:name %)) %) (:clutches reg))]
    (if clutch
      [(str (fs/path m "homes" clutch)) (or (first (:band c)) 8800)]
      [m 8800])))

(defn- describe [{:keys [pid files]}] (str "pid " pid " · " (str/join ", " files)))

(defn- running-line [{:keys [pid postmaster?] :as p}]
  (str "  STILL RUNNING · " (describe p) " — end it: kill -" (if postmaster? "INT " "TERM ") pid))

(defn- attempt-line [{:keys [turn pid]}]
  (str "  STILL RUNNING · Attempt " turn " pid " pid " — wait longer (:wait), or end it: kill -TERM " pid))

(defn- doubt-line [{:keys [pid cwd args] :as p}]
  (str "  IN DOUBT, not ended · " (describe p) " — nothing shows it is the process recorded: it runs "
       (if args (pr-str (subs args 0 (min 160 (count args)))) "a command line that could not be read") " in " (or cwd "a directory that could not be read")
       ". Look at it (ps -ww -p " pid "): end it yourself where it is the clutch's, else run this again with :leave ["
       pid "], which says it is not"))

(declare running-agents agent-line worktrees-of or-stop)

(def ^:private out-of-hands "retire-host INCOMPLETE · the services are out of the supervisor's hands")

(defn- record-retired!
  "Record under home `home` that its host is retired, as `record`, unless `look`, asked with nothing left to
   do but that write, answers lines saying what of the clutch runs: those then, else nil."
  [home record look]
  (let [text (pr-str record)]
    (or (seq (look))
        (do (spit (str (fs/path home retired-file)) text) nil))))

(defn- attempt-process
  "The Attempt `turn` (`host-turns`') as the process its record names, with its :standing, as `host-processes` answers one."
  [home {:keys [turn pid]}]
  (let [file (str turn "/pid")]
    (merge {:pid pid :files [file]} (standing home pid [{:file file}]))))

(defn- runs-again
  "What of the clutch at home `home` runs on this host, or would at a login, as the lines that name it: the
   processes its records name, `spared?` ({:pid :standing}) but for those the person says are not its, the agents of the person's, its
   Attempts, its dashboard's port `port` and its services `units`."
  [home units port spared?]
  (vec (concat
        (for [p (or-stop out-of-hands #(host-processes home)) :when (not (spared? p))]
          (if (= :recorded (:standing p)) (running-line p) (doubt-line p)))
        (map agent-line (or-stop out-of-hands #(running-agents home)))
        (for [t (host-turns home) :let [p (attempt-process home t)] :when (and (not (spared? p)) (runs-still? p))] (attempt-line t))
        (when-not (port-free? port) [(str "  dashboard port " port ": STILL BOUND — whatever listens there must stop")])
        (for [u units :let [why (unit-back u)] :when why] (str "  STILL LOADED · " u " " why)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  retire-host-cmd
  "`bb nido:runtime:retire-host [:clutch <c>] [:machine <dir>] [:wait <seconds>] [:stop-sessions
   true] [:leave [<pid> …]] [:dry-run true]` — on the machine a clutch leaves, the cutover's first step. As it starts,
   it removes the record an earlier retire left (`retired-file`), so one refused or INCOMPLETE leaves
   none for an export to trust; a dry run leaves it. First, before
   anything of the clutch is touched: refused (exit 1) while an agent of the person's works on what the cutover
   copies — the clutch's home, its projects' checkouts and worktrees (`running-agents`; the core's
   own turns are not the person's, `agents-and-turns`) — each named. Then: boot its three
   services out of the host's supervisor for good (`retire-unit!`), then wait up to :wait seconds
   (default 1800) for the Attempts they left running on the host to end, naming each that still
   runs, and saying how each it waited for ended (`ended-attempts`). Every other process a record
   under the home names (`host-processes`) is named; with :stop-sessions each shown to be the one
   recorded is ended (`end-processes!`) — postmasters by fast shutdown — one that is not is never
   ended but named with what it is, and the retire does not complete until it is gone or the person
   says, :leave with its pid, that it is not the clutch's, which the record keeps; and the registry is kept as written, so the
   export carries it and the runtime offers each session for revive. Once the host's Attempts
   ended, the person's agents are looked for again — one started meanwhile is named and the retire
   does not complete while it runs. It then checks the
   dashboard's port is free, so the runtime can publish it, and — all of that done, and nothing of it
   running again at one last look (`runs-again`) — records the retire at the home's root (`retired-file`). Exits 0 when nothing of the clutch runs on the host
   any more, 1 when something still does — each named with its pid and the record naming it, and
   the command that ends it — 2 on bad input."
  [& args]
  (let [[_ o]   (task-args/split-args args #{:clutch :machine})
        clutch  (some-> (:clutch o) name)
        dry?    (= "true" (str (:dry-run o)))
        stop?   (= "true" (str (:stop-sessions o)))
        wait-s  (or (some-> (:wait o) str parse-long) 1800)
        leave   (let [v (:leave o)] (set (if (coll? v) v (some-> v vector))))
        [home port] (home-and-port clutch (some-> (:machine o) str))]
    (when (= "1" (System/getenv "NIDO_RUNTIME"))
      (println "retire-host REFUSED · run it on the host the clutch leaves, not in nido's runtime")
      (System/exit 2))
    (when-not (every? int? leave)
      (println "retire-host REFUSED · :leave names pids: :leave [123 456]")
      (System/exit 2))
    (when-not (fs/directory? home)
      (println "retire-host REFUSED · no home at" home "— name the clutch, :clutch <c>")
      (System/exit 2))
    (launch/desk-unenclosed!)
    (println "retire-host ·" (or clutch "legacy home") "at" home (if dry? "(dry run)" ""))
    (when-not dry? (fs/delete-if-exists (fs/path home retired-file)))
    (when-let [{orig :home} (clutch-task/copied-from home)]
      ;; a copy of a live home (a rehearsal): the services its name and records name are the
      ;; original's, which a rehearsal must never stop, wait for or end
      (println "  a copy of" orig "(a rehearsal): no service is booted out and no process waited for or ended —"
               "they are the original's")
      (println (str "  dashboard port " port ": " (if (port-free? port) "free" "STILL BOUND")))
      (if (or dry? (not (port-free? port)))
        (do (println (if dry? "retire-host ok · nothing changed" "retire-host INCOMPLETE · the dashboard port is bound"))
            (System/exit (if dry? 0 1)))
        (do (spit (str (fs/path home retired-file)) (pr-str {:at (str (java.time.Instant/now)) :copy-of orig}))
            (println "retire-host ok · a copy: recorded")
            (System/exit 0))))
    ;; the person's agents first, before anything is booted out, waited for or ended: an agent
    ;; working on what the cutover copies would go on writing after it, and the sessions it works
    ;; in are the ones :stop-sessions ends under it. The core's own turns are not the person's —
    ;; they are waited for below.
    (when-not dry?
      (when-let [agents (seq (or-stop "retire-host REFUSED · nothing was touched" #(running-agents home)))]
        (doseq [a agents] (println (agent-line a)))
        (println "retire-host REFUSED · nothing was touched: an agent of yours works on what the cutover copies — end each named, then run this again")
        (System/exit 1)))
    (let [did (mapv #(retire-unit! % dry?) (unit-names clutch))]
      (doseq [{:keys [unit did why kept]} did]
        (println (str "  " unit ": " (name did) (when (seq why) (str " — " why)) (when kept (str " (plist kept at " kept ")")))))
      (let [until  (+ (System/currentTimeMillis) (* 1000 wait-s))
            waited (atom #{})
            ;; the person's word on a process counts only where nothing shows it is the recorded one
            left?  (fn [{:keys [pid standing]}] (boolean (and (leave pid) (not= :recorded standing))))
            left-turn? (fn [{:keys [pid] :as t}] (and (leave pid) (left? (attempt-process home t))))
            turns  (loop []
                     (let [t (vec (remove left-turn? (host-turns home)))]
                       (swap! waited into (map :turn t))
                       (if (or dry? (empty? t) (> (System/currentTimeMillis) until))
                         t
                         (do (println "  waiting for" (count t) "host Attempt(s):" (str/join ", " (map :turn t)))
                             (Thread/sleep 5000) (recur)))))
            _ (doseq [{:keys [turn exit]} (ended-attempts home (remove (set (map :turn turns)) (sort @waited)))]
                (println (str "  ended · " turn (if exit
                                                  (str " · exit " exit " — carried with its exit, its outcome read from it at import")
                                                  " · wrote no exit — recorded failed at import, its launcher gone"))))
            ;; once the host's Attempts ended, every claude or codex still running is the person's:
            ;; it would go on writing — a worktree, a conversation — after the import copies them,
            ;; and what it writes then stays on the host
            agents (when-not dry? (or-stop out-of-hands #(running-agents home)))
            _ (doseq [a agents] (println (agent-line a)))
            {[& procs] :recorded doubts :doubt} (group-by :standing (or-stop (if dry? "retire-host INCOMPLETE · nothing changed" out-of-hands)
                                                                              #(host-processes home)))
            {spared true doubt false} (group-by left? doubts)
            spared (into (vec spared) (comp (filter left-turn?) (map #(attempt-process home %))) (host-turns home))
            _ (doseq [p procs] (println (str "  " (if (and stop? (not dry?)) "to end" "runs") " · " (describe p))))
            _ (doseq [p spared] (println (str "  left, not the clutch's by your word · " (describe p))))
            left  (if (and stop? (not dry?) (seq procs)) (end-processes! procs) procs)
            failed (filter #(= :failed (:did %)) did)
            free?  (port-free? port)]
        (doseq [t turns] (println (attempt-line t)))
        (doseq [p left]
          (println (running-line p) (if stop? "" "(or run again with :stop-sessions true)")))
        (doseq [p doubt] (println (doubt-line p)))
        (doseq [{:keys [unit why]} failed] (println "  STILL LOADED ·" unit (or why "")))
        (println (str "  dashboard port " port ": " (if free? "free" "STILL BOUND — whatever listens there must stop")))
        ;; what was looked at first may be running again after the wait and the ends
        (if (and (or dry? (and (empty? failed) (empty? turns) (empty? left) (empty? doubt) (empty? agents) free?))
                 (not (when-not dry?
                        (when-let [again (record-retired! home
                                                          (cond-> {:at (str (java.time.Instant/now)) :units (mapv :unit did)
                                                                   :attempts (vec (sort @waited))}
                                                            (seq spared) (assoc :left (mapv #(select-keys % [:pid :files :args :cwd]) spared)))
                                                          #(runs-again home (map :unit did) port left?))]
                          (run! println again)
                          true))))
          (println "retire-host ok ·" (if dry? "nothing changed" "nothing of the clutch runs on this host"))
          (do (println "retire-host INCOMPLETE · what is named STILL, IN DOUBT or AGENT above runs: end it, then run this again")
              (System/exit 1)))))))

;; ── the credentials only the host reads ─────────────────────────────────────

(def ^:private intake-credentials
  "The credentials of a clutch's intake and dashboard the host kept per clutch: its Notion, Slack
   bot and Slack app tokens."
  ["nido-notion" "nido-slack" "nido-slack-app"])

(defn- printed
  "The credential a command that answered `r` printed: its output less the newline it ends the line
   with, and nothing else of it touched; nil where it failed or printed none."
  [r]
  (when (zero? (:exit r))
    (let [v (str/replace-first (str (:out r)) #"\r?\n\z" "")]
      (when-not (str/blank? v) v))))

(defn- keychain
  "The macOS Keychain's generic password under service `svc`, as it is kept (`printed`), or nil."
  [svc]
  (printed (run "security" "find-generic-password" "-s" svc "-w")))

(defn ^{:malli/schema [:=> [:cat :string :string :string] [:vector :string]]}
  keychain-items
  "The Keychain item names a host's clutch `clutch` at home `home` kept credential `svc` under, in
   the order they are tried: the per-clutch one (`<svc>@<clutch>@<home>`), then the bare one the
   legacy home used. Pure."
  [svc clutch home]
  [(str svc "@" clutch "@" home) svc])

(defn- host-identity
  "The `Name <email>` the person's commits are made under on this host and where it is read,
   {:who :from}: jj's configured one, else git's; nil where neither holds both."
  []
  (let [read (fn [& argv] (let [r (apply run argv)] (when (zero? (:exit r)) (not-empty (str/trim (:out r))))))
        who  (fn [from n e] (when (and n e) {:who (str n " <" e ">") :from from}))]
    (or (who "jj's user.name and user.email" (read "jj" "config" "get" "user.name") (read "jj" "config" "get" "user.email"))
        (who "git's global user.name and user.email" (read "git" "config" "--global" "user.name") (read "git" "config" "--global" "user.email")))))

(defn- write-credential! [dir svc v]
  (let [f (fs/path dir svc)]
    (fs/delete-if-exists f)
    (fs/create-file f {:posix-file-permissions (fs/str->posix "rw-------")})
    (spit (str f) v)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  carry-credentials-cmd
  "`bb nido:runtime:carry-credentials :into <export dir> [:claude-account <name>]` — on the machine
   the clutch leaves, after its export, before its import: write into the export's secrets/ every
   credential the host holds for the clutch that the export, run in the release image, could not
   read — its Notion and Slack tokens from the Keychain (`keychain-items`) on macOS, its GitHub
   token from `gh auth token`, the name its commits are made under from jj's configuration, else
   git's (`nido-committer`), and the Claude token from CLAUDE_CODE_OAUTH_TOKEN (else, on macOS,
   the Keychain's nido-claude-token) as account :claude-account (default main) — each where the
   export carries none, by value, 0600, never printed; and name them in the manifest, so the import
   stores every one before anything of the clutch starts. An export of a copy (a rehearsal) reads
   nothing of the host: only what the copy's own secrets/ carried. Names each credential present
   and each missing; exits 1 when the clutch would have no Claude account, no GitHub token or no
   name to commit under — nothing of it could run an agent, reach GitHub or push — and 2 on bad
   input."
  [& args]
  (let [[_ o] (task-args/split-args args #{:into :claude-account})
        dir   (some-> (:into o) str fs/absolutize str)
        mf    (some-> dir (fs/path "manifest.edn"))
        account (or (some-> (:claude-account o) name) "main")]
    (when-not (and dir (fs/exists? mf))
      (println "carry-credentials REFUSED · name an export: :into <dir> holding manifest.edn (bb nido:clutch:export)")
      (System/exit 2))
    (when (= "1" (System/getenv "NIDO_RUNTIME"))
      (println "carry-credentials REFUSED · run it on the host the clutch leaves, where its credentials are")
      (System/exit 2))
    (launch/desk-unenclosed!)
    (let [man  (edn/read-string (slurp (str mf)))
          c    (:clutch man)
          home (get-in man [:source :home])
          sd   (fs/path dir "secrets")
          have #(fs/exists? (fs/path sd %))
          _    (fs/create-dirs sd {:posix-file-permissions (fs/str->posix "rwx------")})
          host? (not (:rehearsal man))
          read! (fn [svc why v] (when (and v (not (have svc))) (write-credential! sd svc v) (println "  carried ·" svc "·" why)))]
      (println "carry-credentials ·" c (if host? (str "from this host's credentials for " home)
                                           "— a rehearsal's export: nothing of the host is read"))
      (when host?
        (when (mac?)
          (doseq [svc intake-credentials
                  :when (not (have svc))]
            (read! svc "Keychain" (some keychain (keychain-items svc c home)))))
        (when-not (have "nido-github")
          (read! "nido-github" "gh auth token" (printed (run "gh" "auth" "token"))))
        (when-not (have "nido-committer")
          (read! "nido-committer" "the name this host's commits are made under" (:who (host-identity))))
        (when-not (some #(str/starts-with? (str (fs/file-name %)) "claude-token-") (fs/list-dir sd))
          (read! (str "claude-token-" account) "the Claude token"
                 (or (not-empty (some-> (System/getenv "CLAUDE_CODE_OAUTH_TOKEN") str/trim))
                     (when (mac?) (keychain "nido-claude-token"))))))
      (let [names (vec (sort (for [f (fs/list-dir sd) :when (fs/regular-file? f)] (str (fs/file-name f)))))
            claude (filter #(str/starts-with? % "claude-token-") names)
            missing (cond-> (vec (remove (set names) intake-credentials))
                      (not (some #{"nido-github"} names)) (conj "nido-github")
                      (not (some #{"nido-committer"} names)) (conj "nido-committer")
                      (empty? claude) (conj "claude-token-<account>"))]
        (spit (str mf) (pr-str (assoc man :secrets names)))
        (println "  present ·" (str/join ", " names))
        (when (seq missing) (println "  missing ·" (str/join ", " missing)))
        (if (and (seq claude) (every? (set names) ["nido-github" "nido-committer"]))
          (println "carry-credentials ok ·" (count names) "credential(s) in" (str sd) "— the import stores them before the clutch starts")
          (do (println "carry-credentials INCOMPLETE · the clutch would run no agent without a Claude token, and reach no GitHub without nido-github, and push no commit without nido-committer:"
                       "set CLAUDE_CODE_OAUTH_TOKEN (claude setup-token) / log gh in / set jj's user.name and user.email, and run this again")
              (System/exit 1)))))))

;; ── the person's agents, and the move's disk: the preflight ─────────────────

(defn ^{:malli/schema [:=> [:cat :string] [:vector :map]]}
  agent-processes
  "The agents `ps -axo pid=,args=` output `ps-out` names as running: each process whose program —
   its first word, or the script a node or bun runs as its second — is named `claude` or `codex`,
   as {:pid :command}. Pure."
  [ps-out]
  (vec (for [line (str/split-lines (str ps-out))
             :let [[_ pid args] (re-matches #"\s*(\d+)\s+(.*)" line)]
             :when pid
             :let [ws (str/split (str/trim args) #"\s+")
                   base #(last (str/split (str %) #"/"))
                   prog (base (first ws))
                   agent? #(#{"claude" "codex"} %)]
             :when (or (agent? prog)
                       (and (#{"node" "bun"} prog) (agent? (base (second ws)))))]
         {:pid (parse-long pid) :command (subs args 0 (min 160 (count args)))})))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:sequential :string]] [:vector :map]]}
  agents-in
  "Of `agents` (`agent-processes`', each with its working directory as :cwd, or none where it could
   not be read), those working under one of `roots` — the clutch's home, its projects' checkouts
   and worktrees: an agent there writes what the import copies (a worktree, a session home, the
   conversation of a session nido runs). One whose directory could not be read is kept: it may be
   one. Pure."
  [agents roots]
  (let [under? (fn [d] (some #(or (= d %) (str/starts-with? (str d) (str % "/"))) roots))]
    (filterv #(or (nil? (:cwd %)) (under? (:cwd %))) agents)))

(defn- cwd-of [pid]
  (if (mac?)
    (some->> (run "lsof" "-a" "-p" (str pid) "-d" "cwd" "-Fn") :out str/split-lines
             (some #(when (str/starts-with? % "n") (subs % 1))))
    (try (str (fs/read-link (str "/proc/" pid "/cwd"))) (catch Exception _ nil))))

(defn- canonical-or-self [p] (try (str (fs/canonicalize p)) (catch Exception _ (str p))))

(defn- clutch-roots
  "Where an agent of the person's works on what the cutover copies: home `home`, and each project's
   checkout and worktrees directory its registry names."
  [home]
  (let [reg (try (edn/read-string (slurp (str (fs/path home "projects.edn")))) (catch Exception _ {}))]
    (vec (distinct
          (map canonical-or-self
               (cons (str home)
                     (for [[p e] reg :let [p (name p) d (str (:directory e))
                                           sess (try (edn/read-string (slurp (str (fs/path home "projects" p "session.edn"))))
                                                     (catch Exception _ nil))]
                           x [d (worktrees-of p d (:worktrees-dir sess))]]
                       x)))))))

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :int :int]]}
  parents
  "Each process's parent, {pid ppid}, from `ps -axo pid=,ppid=` output `ps-out`. Pure."
  [ps-out]
  (into {} (keep #(when-let [[_ p pp] (re-matches #"\s*(\d+)\s+(\d+).*" %)] [(parse-long p) (parse-long pp)]))
        (str/split-lines (str ps-out))))

(defn ^{:malli/schema [:=> [:cat :int [:map-of :int :int] [:set :int]] [:maybe :int]]}
  turn-of
  "The pid of `roots` (the host's running Attempts', `host-turns`) process `pid` descends from —
   itself, its parent, theirs, … by `parents` ({pid ppid}) — or nil: a process one descends from is
   the clutch's own turn, never the person's. Pure."
  [pid parents roots]
  (loop [p pid seen #{}]
    (cond (nil? p) nil
          (roots p) p
          (or (seen p) (<= p 1)) nil
          :else (recur (get parents p) (conj seen p)))))

(defn- agents-and-turns
  "The agents running on this host that work on what clutch home `home`'s cutover copies (`agents-in`
   its `clutch-roots`), split in two: {:person […] :core […]} — those of the core's own turns, each
   descending from an Attempt the host still runs (`host-turns`, `turn-of`, its :turn naming the
   Attempt's directory), and every other one, the person's. Throws where the host's processes could
   not be listed: that no agent runs is then not known, and a retire that took it so would leave one
   writing behind the copy."
  [home]
  (let [r  (run "ps" "-axo" "pid=,args=")
        p  (run "ps" "-axo" "pid=,ppid=")
        _  (doseq [{:keys [exit err out]} [r p] :when (or (not (zero? exit)) (str/blank? out))]
             (throw (ex-info (str "this host's processes could not be listed (ps exited " exit
                                  (when-not (str/blank? err) (str ": " (str/trim err)))
                                  "), so whether an agent of yours works on what the cutover copies is not known")
                             {:refused :ps})))
        pp (parents (:out p))
        turns (into {} (map (juxt :pid :turn)) (host-turns home))]
    (let [as (agents-in (into [] (comp (map #(assoc % :cwd (some-> (cwd-of (:pid %)) canonical-or-self)))
                                       ;; one that ended since the listing works nowhere
                                       (filter #(or (:cwd %) (alive? (:pid %)))))
                              (agent-processes (:out r)))
                        (clutch-roots home))
          tagged (mapv #(if-let [t (turn-of (:pid %) pp (set (keys turns)))] (assoc % :turn (turns t)) %) as)]
      {:person (filterv (complement :turn) tagged) :core (filterv :turn tagged)})))

(defn- or-stop
  "What `ask` answers; where it refuses, say `verdict` with why and exit 1."
  [verdict ask]
  (try (ask)
       (catch clojure.lang.ExceptionInfo e
         (println (str verdict " · " (ex-message e) " — run this again once ps answers"))
         (System/exit 1))))

(defn- running-agents
  "The person's agents running on this host that work on what clutch home `home`'s cutover copies:
   `agents-and-turns`' :person."
  [home]
  (:person (agents-and-turns home)))

(defn- agent-line
  "What the retire and the preflight say of a person's agent: where it runs, and how to end it."
  [{:keys [pid command cwd]}]
  (str "  AGENT RUNS · pid " pid " in " (or cwd "?") " · " command
       " — quit it where it runs (or, where it has no window, kill -TERM " pid ")"))

(defn ^{:malli/schema [:=> [:cat :string :string [:maybe :string]] :string]}
  worktrees-of
  "Project `p`'s worktrees directory, its checkout at `dir`, as its session.edn's :worktrees-dir
   `configured` (or nil) names it, read from a home on the host the clutch leaves
   (`tasks.nido-clutch/worktrees-of`, ~ being the person's home directory here). Pure but for the home directory ~ expands to."
  [p dir configured]
  (clutch-task/worktrees-of p dir configured (str (fs/home))))

(defn ^{:malli/schema [:=> [:cat :map [:map-of :string :string] [:set :string]] [:vector :string]]}
  code-gaps
  "What CODE ({name directory}, the cutover's) leaves out that the clutch needs, each said: every
   project's checkout of `projects` ({p {:directory :worktrees :harness}}) — the directory its
   registry names, or where that is not here (not one of `existing`: a clutch taken to another
   machine) one named as it is, which is where the import finds it; its worktrees
   directory where it is one of `existing` and lies outside the checkout (a session's worktree not
   copied is one revive cannot bring back); `fukan`, always — the release image's :fukan alias
   names its pin on the clutch's code volume, which every design reading of a project declaring no
   :fukan of its own runs (a canvas/ where it has one, else the fabric nido holds: converging a
   design, the implementation review and a landing's check all read it); and the checkout a project's harness.edn borrows
   from, by its name on the code volume (/nido/code/<name>/…). Pure."
  [projects code existing]
  (let [dirs (set (vals code))]
    (vec (concat
          (for [[p {:keys [directory worktrees]}] (sort projects)
                :let [inside? (or (= worktrees directory) (str/starts-with? (str worktrees) (str directory "/")))]
                gap [(when-not (or (dirs directory) (contains? code directory)
                                   (and (not (existing directory)) (contains? code (str (fs/file-name directory)))))
                       (str p "'s checkout " directory))
                     (when (and (existing worktrees) (not inside?) (not (dirs worktrees)) (not (contains? code worktrees)))
                       (str p "'s worktrees " worktrees))]
                :when gap]
            gap)
          (when (and (seq projects) (not (contains? code "fukan")))
            ["fukan (the release image's :fukan alias reads its pin, /nido/code/fukan-pin, for every design reading — a canvas/, the fabric's converge, review and land check: name its checkout as \"fukan\")"])
          (for [h (distinct (keep :harness (vals projects)))
                :when (not (contains? code h))]
            (str h " (a harness.edn borrows from /nido/code/" h ": name a checkout of it as \"" h "\")"))))))

(defn- here
  "Which of the checkouts and worktrees directories `projects` name are on this host, an empty one
   too: a directory that is there is asked for by name, never guessed to hold nothing of anyone's."
  [projects]
  (set (filter fs/directory? (mapcat (juxt :worktrees :directory) (vals projects)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  harness-source
  "The checkout a harness.edn's :from borrows from, by its name, or nil: /nido/code/<name>/… as the
   runtime's harness names it, or ~/Code/<name>/… (or the same under this user's home) as a host
   checkout from before the runtime still does — so a host's ~/Code/nido, left on the old main
   until its retire, still says nido borrows brian. Pure but for the home directory."
  [from]
  (let [home (str (fs/home))]
    (some (fn [prefix] (when (str/starts-with? (str from) (str prefix "/"))
                         (first (str/split (subs (str from) (inc (count prefix))) #"/"))))
          ["/nido/code" "~/Code" (str home "/Code")])))

(defn- kib [path]
  (some-> (launch/sh! {:timeout-ms 3600000} "du" "-sk" (str path)) :out (str/split #"\s") first parse-long (* 1024)))

(def ^:private docker-units
  {"B" 1 "kB" 1000 "KB" 1000 "MB" 1000000 "GB" 1000000000 "TB" 1000000000000})

(def ^:private h2-moved-types
  "What H2's copy of Docker's data root (/var/lib/docker) carries on a daemon running the containerd
   image store: its local volumes and its containers' state. Image content, layer snapshots and
   BuildKit's cache live in containerd's own root (/var/lib/containerd), which H2 leaves on `/`."
  #{"Local Volumes" "Containers"})

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:? :boolean]] [:maybe :int]]}
  docker-df-bytes
  "The bytes H2 copies when it moves Docker's data root, read off `docker system df --format
   '{{.Type}}\t{{.Size}}'` output `out`, each size in Docker's decimal units (B, kB, MB, GB, TB).
   On the containerd image store (`containerd-store?`) that is the Local Volumes and Containers rows
   alone (`h2-moved-types`); on the classic store everything Docker lists lives under its data root,
   so every row counts. nil where a counted line is not one Docker writes, or none is there: an
   unreadable size is never read as nothing to copy. Pure."
  [out & [containerd-store?]]
  (let [rows (remove str/blank? (str/split-lines (str out)))
        rows (if containerd-store?
               (filter #(contains? h2-moved-types (str/trim (first (str/split % #"\t" 2)))) rows)
               rows)
        bytes (for [r rows]
                (when-let [[_ n u] (re-matches #".*\t\s*([0-9]+(?:\.[0-9]+)?)\s*([kKMGT]?B)\s*" r)]
                  (some->> (get docker-units u) (* (parse-double n)) long)))]
    (when (and (seq bytes) (every? some? bytes)
               (or (not containerd-store?) (= (count bytes) (count h2-moved-types))))
      (reduce + 0 bytes))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :boolean]}
  containerd-store?
  "Whether `docker info -f '{{json .DriverStatus}}'` output `out` names the containerd image store
   (driver-type io.containerd.snapshotter.v1). false where it cannot be told, so every row of
   `docker-df-bytes` is counted: the guard may then ask too much, never too little. Pure."
  [out]
  (boolean (re-find #"io\.containerd\.snapshotter" (str out))))

(defn- existing-ancestor [dir]
  (loop [p (fs/absolutize dir)] (if (or (nil? p) (fs/exists? p)) (some-> p str) (recur (fs/parent p)))))

(defn- df-free [dir]
  (let [r (run "df" "-Pk" dir)]
    (when (zero? (:exit r))
      (some-> (:out r) str/split-lines last (str/split #"\s+") (nth 3 nil) parse-long (* 1024)))))

(defn- df-mount [dir]
  (let [r (run "df" "-Pk" dir)]
    (when (zero? (:exit r)) (some-> (:out r) str/split-lines last (str/split #"\s+") last))))

(defn- free-for-runtime
  "Where the runtime will write its volumes, the bytes free there, and the row of what the move must
   also put there that is not the clutch's: [free where extra-row]. On a Mac it is the disk OrbStack
   keeps its data on (the person's home's), whatever `data-root` says. Elsewhere it is `data-root`,
   the directory Docker's data root will be once the cutover's H2 has moved it (the XFS volume's
   `~/.nido/docker` on the devbox) — never the root being left, which may lie on another disk —
   measured at its nearest existing directory, since H2 makes it; nil free (a refusal) where none
   is given. Where Docker's current data root lies on another filesystem than `data-root`, H2 copies
   it there, so what H2 copies is a row of its own (`docker-df-bytes`: on the containerd image store
   its volumes and containers alone; nil, a refusal, where they cannot be read)."
  [data-root]
  (if (mac?)
    [(df-free (str (fs/home))) (str (fs/home) " (OrbStack's disk)") nil]
    (if (str/blank? data-root)
      [nil "no :data-root named (the directory Docker's data root will be in the runtime — on the devbox H2's ~/.nido/docker)" nil]
      (let [at   (existing-ancestor data-root)
            cur  (let [r (run "docker" "info" "-f" "{{.DockerRootDir}}")] (when (zero? (:exit r)) (str/trim (:out r))))
            same (and cur at (= (df-mount cur) (df-mount at)))
            ctrd (containerd-store? (:out (run "docker" "info" "-f" "{{json .DriverStatus}}")))
            row  (when-not same
                   [(str "Docker's data root " (or cur "(unreadable)") ", which H2 moves onto " data-root
                         (if ctrd
                           " — its volumes and containers (images and build cache stay in containerd's store on /)"
                           " — all of it (the classic image store keeps images and build cache there)"))
                    (when cur (docker-df-bytes (:out (run "docker" "system" "df" "--format" "{{.Type}}\t{{.Size}}")) ctrd))])]
        [(when at (df-free at)) (str data-root (when (not= at (str (fs/absolutize data-root))) (str " (measured at " at ")"))) row]))))

(defn- gib [n] (if n (format "%.1f GiB" (/ (double n) 1073741824)) "?"))

(defn ^{:malli/schema [:=> [:cat [:sequential [:tuple :string [:maybe :int]]] [:maybe :int] [:sequential :string]]
                       [:vector :string]]}
  preflight-refusals
  "Why the preflight refuses, each said, or none: `rows` ([what bytes], bytes nil where it could not
   be measured) of what the move writes, against `free` (nil where it could not be read), and
   `gaps` (`code-gaps`). What could not be measured refuses — a sum that leaves it out is no
   answer — and so does a sum that, with a tenth more, is not free. Pure."
  [rows free gaps]
  (let [unknown (keep (fn [[what b]] (when (nil? b) what)) rows)
        need    (reduce + 0 (keep second rows))]
    (cond-> []
      (seq unknown) (conj (str "could not measure " (str/join ", " unknown) " — nothing is known to fit"))
      (nil? free)   (conj "could not read what is free where the runtime writes")
      (and free (empty? unknown) (> (+ need (quot need 10)) free))
      (conj (str "the move writes " (gib need) " and " (gib free) " is free — free "
                 (gib (- (+ need (quot need 10)) free)) " more"))
      (seq gaps) (conj "CODE leaves out what the clutch needs (named above)"))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  preflight-cmd
  "`bb nido:runtime:preflight :clutch <c> [:machine <dir>] :code '{<name> <dir> …}' [:agent <home>] [:data-root <dir>]`
   — on the machine a clutch leaves, before anything of the cutover: what the move writes into the
   runtime, against what is free there. The home as the import streams it (less what export leaves
   behind and the history it leaves on the host, `tasks.nido-clutch/stream-filter`), each directory
   CODE names and what of the person's ~/.claude and ~/.codex (under :agent, default ~) the import
   carries (`tasks.nido-clutch/agent-carried`), one line each — on Linux also what H2 copies of
   Docker's current data root where it lies on another filesystem than :data-root: on the containerd
   image store its local volumes and containers alone (images and build cache stay in containerd's own
   root, which H2 leaves), on the classic store all of it (`docker-df-bytes`) — then their sum
   against the bytes free where the runtime will write: on a Mac OrbStack's disk, elsewhere
   :data-root, the directory H2 makes Docker's data root (required there: without it nothing is
   known to fit, a refusal) (`free-for-runtime`). Refuses (exit 1) where any of them could not be measured, where the sum and
   a tenth more is not free, and where CODE leaves out a checkout the clutch needs
   (`preflight-refusals`). Names every agent of the person's working on what the cutover copies,
   which the retire refuses for before it touches anything, apart from the core's own turns
   (`agents-and-turns`), which the retire waits for. Exits 2 on bad input."
  [& args]
  (let [[_ o] (task-args/split-args args #{:clutch :machine :agent :data-root})
        clutch (some-> (:clutch o) name)
        [home _] (home-and-port clutch (some-> (:machine o) str))
        code (into (sorted-map) (map (fn [[k v]] [(name k) (str v)])) (:code o))
        agent (or (some-> (:agent o) str) (str (fs/home)))]
    (when (= "1" (System/getenv "NIDO_RUNTIME"))
      (println "preflight REFUSED · run it on the host the clutch leaves") (System/exit 2))
    (when-not (and clutch (fs/directory? home) (seq code))
      (println "preflight REFUSED · name the clutch and its code: :clutch <c> :code '{<name> <dir> …}'") (System/exit 2))
    (launch/desk-unenclosed!)
    (let [copy?   (some? (clutch-task/copied-from home))
          reg     (try (edn/read-string (slurp (str (fs/path home "projects.edn")))) (catch Exception _ {}))
          projects (into (sorted-map)
                         (for [[p e] reg :let [p (name p) dir (str (:directory e))
                                               sess (try (edn/read-string (slurp (str (fs/path home "projects" p "session.edn"))))
                                                         (catch Exception _ nil))
                                               hf (fs/path dir ".claude" "harness.edn")
                                               from (try (:from (edn/read-string (slurp (str hf)))) (catch Exception _ nil))]]
                           [p {:directory dir
                               :worktrees (worktrees-of p dir (:worktrees-dir sess))
                               :harness (harness-source (str from))}]))
          gaps    (code-gaps projects code (here projects))
          filter  (clutch-task/stream-filter (clutch-task/export-exclusions (str home)))
          recent  (clutch-task/carried-logs (str home) (- (System/currentTimeMillis) (* 24 3600 1000)))
          home-b  (some-> (clutch-task/copy-bytes (str home) filter)
                          (+ (reduce + 0 (map #(fs/size (fs/path home %)) recent))))
          rows    (concat [[(str "the home " home " (less its history and its finer measurements)") home-b]]
                          (for [[k d] code] [(str "CODE " k " " d) (kib d)])
                          (for [[a dir] [[:claude ".claude"] [:codex ".codex"]]
                                e (clutch-task/agent-carried a)
                                :let [f (fs/path agent dir e)] :when (fs/exists? f)]
                            [(str "~/" dir "/" e) (kib f)]))
          [free where docker-row] (free-for-runtime (some-> (:data-root o) str))
          rows    (cond-> (vec rows) docker-row (conj docker-row))
          need    (reduce + 0 (keep second rows))
          {agents :person turns :core} (or-stop "preflight REFUSED" #(agents-and-turns home))
          why     (preflight-refusals rows free gaps)]
      (println "preflight ·" clutch "at" home (if copy? "(a copy: a rehearsal)" ""))
      (doseq [[what b] rows] (println (format "  %10s  %s" (gib b) what)))
      (println (format "  %10s  to write into the runtime, and a tenth more kept free" (gib need)))
      (println (format "  %10s  free at %s" (gib free) where))
      (doseq [g gaps] (println "  MISSING from CODE ·" g))
      (println (str "  signing · commits in the runtime are signed by a key made there (nido-" clutch "-signer), never by one of"
                    " yours: add its public half to GitHub as a SIGNING key before the first push (the cutover's signing step)"))
      (println (let [{:keys [who from]} (host-identity)]
                 (if who
                   (str "  committer · the clutch's commits are made under " who ", read here from " from
                        ": GitHub shows them as verified where that address is one of your account's")
                   "  committer · MISSING: neither jj nor git holds a user.name and user.email here, and no commit made without one can be pushed")))
      (doseq [a agents] (println (agent-line a)))
      (when (seq agents)
        (println "  each agent named is yours and must be ended before the retire (step 3): it refuses, touching nothing, while one runs —"
                 "what an agent writes after the import copies the code and conversations stays on this host"))
      (doseq [{:keys [pid turn]} turns]
        (println (str "  the core's turn · pid " pid " · " turn " — the retire waits for it (:wait); one still running"
                      " when the wait ends leaves the retire INCOMPLETE, run again: wait it out with a longer :wait, or end it"
                      " (kill -TERM " pid ") — one ended is recorded failed")))
      (if (seq why)
        (do (println "preflight REFUSED ·" (str/join "; " why))
            (System/exit 1))
        (println "preflight ok ·" (gib need) "to write," (gib free) "free")))))
