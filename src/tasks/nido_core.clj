(ns tasks.nido-core
  "`bb nido:core:*` — the core daemon's supervised service and its releases.

     bb nido:core:install            install this checkout as a release and the supervised service
     bb nido:core:upgrade            make this checkout, as it is when this is called, the running release,
                                     or restore the last
     bb nido:core:upgrade :only dashboard
                                     move the dashboard alone onto a release of this checkout
     bb nido:core:update             bring the clutch's own checkout onto what it follows (main, or
                                     the newest release tag), then upgrade from it
     bb nido:core:status             which release runs, its release tag, and whether it answers
     bb nido:core:start / stop       the supervised service

   The core and the intake host run the release the current clutch's home's `core/current` points
   at — the core `clojure -M -m nido.core.release run <nido-dir>` there, the intake host bb against
   that release's bb.edn — and the dashboard bb against the bb.edn of the release `core/dashboard`
   points at: the same release, but after a Surface-only landing, which moves the dashboard alone
   (`upgrade :only dashboard`). An upgrade moves both links and restarts all three; none of them
   reads the checkout's code. The units are the current clutch's, named by
   platform-clutch through the supervisor."
  (:refer-clojure :exclude [update])
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.coordinator.daemon.supervisor :as supervisor]
            [nido.coordinator.record.state :as cstate]
            [nido.core.api :as api]
            [nido.core.client :as client]
            [nido.core.code-key :as code-key]
            [nido.coordinator.control.release :as control-release]
            [nido.core.release :as release]
            [nido.core.sqlite :as sqlite]
            [nido.design.footprint :as footprint]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.jj :as jj]
            [nido.platform.launch :as launch]
            [nido.platform.process :as proc]
            [nido.platform.task-args :as task-args]))

(def ^:private jj-read-ms 120000)
(def ^:private verb-ms
  "How long a synchronous bb or clojure verb this namespace runs may take."
  1800000)

(defn- nido-dir [] (str (fs/canonicalize (System/getProperty "user.dir"))))

(defn- clutch-env
  "The current clutch's child-env as a service spec carries it, the environment every service
   runs with: its home, and the machine directory registering it — nil for the legacy home."
  []
  (let [e (clutch/child-env)] {:nido-home (get e "NIDO_HOME") :nido-machine (get e "NIDO_MACHINE")}))

(def ^:dynamic *path-env*
  "The PATH every service is installed with, as `service-path` derives it once per install or
   upgrade; nil reads the caller's own."
  nil)

(defn- path-env [] (or *path-env* (System/getenv "PATH")))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:map-of :keyword [:maybe :string]]] :string]} service-path
  "The PATH the services are installed with: the caller's own `caller`, then every directory the
   PATH of a definition in `before` — what the services ran with before this install or upgrade —
   names that the caller's does not. What a service could run therefore never depends on which
   shell ran the upgrade: a non-login ssh shell lacking ~/.local/bin no longer takes it from a core
   whose gate asks for what is there [service-path-never-narrows]. A directory comes off it only
   when a person edits it out of the definitions; one gone from disk is harmless."
  [caller before]
  (->> (cons caller (keep supervisor/path-env-of (vals (into (sorted-map) before))))
       (mapcat #(str/split (str %) #":"))
       (remove empty?)
       distinct
       (str/join ":")))

(defn- checkout-base
  "The newest commit of origin's main that commit `commit` of checkout `dir` contains, its working copy
   where none is given, as the checkout last fetched main@origin, or nil when it is no jj checkout or
   knows no main@origin."
  [dir & [commit]]
  (let [{:keys [exit out]} (jj/jj! dir "log" "--no-graph" "-r" (str "heads(::" (or commit "@") " & ::present(main@origin))") "-T" "commit_id")]
    (when (zero? exit)
      (let [c (str/trim (str out))]
        (when (re-matches #"[0-9a-f]{40,}" c) c)))))

(def ^:private release-tag-re #"^release/(\d{4}-\d{2}-\d{2})-(\d+)$")

(defn- base-tag
  "The release tag naming commit `base` among the tags checkout `dir` knows — local or origin's,
   read after the caller fetched — the greatest by date, then n, when several do; nil when none
   does, `base` is nil, or jj cannot say."
  [dir base]
  (when base
    (let [{:keys [exit out]} (jj/jj! dir "--ignore-working-copy" "tag" "list" "--all-remotes" "release/*"
                                     "-T" "if(normal_target, name ++ \" \" ++ normal_target.commit_id() ++ \"\\n\")")]
      (when (zero? exit)
        (some->> (str/split-lines (str out))
                 (keep #(let [[tag commit] (str/split (str/trim %) #" ")]
                          (when-let [[_ date n] (and (= base commit) (re-matches release-tag-re (str tag)))]
                            [[date (parse-long n)] tag])))
                 (sort-by first) last second)))))

(defn- fetch-for-tag!
  "Fetch origin in checkout `dir` so the release tag naming its base is read from what origin
   holds now [upgrade-fetches-before-the-tag]; a fetch that fails is said and the tags the checkout
   already knows are read."
  [dir]
  (when (jj/repo? dir)
    (let [{:keys [exit err]} (try (jj/fetch-origin! dir) (catch Exception e {:exit -1 :err (ex-message e)}))]
      (when-not (zero? exit)
        (println (str "origin could not be fetched in " dir " — the release tag is read from the tags it knows: " err))))))

(defn- short-commit [commit] (some-> commit (subs 0 (min 12 (count commit)))))

(defn- checkout-commit
  "The commit of checkout `dir`'s working copy as it is now, or nil where it cannot be read."
  [dir]
  (try (not-empty (str/trim (:out (launch/sh! {:timeout-ms jj-read-ms :dir dir} "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id"))))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :string [:? [:maybe :string]]] :string]} release-name
  "The name a release of checkout `dir` is installed under: the time, so the same commit installed
   twice is told apart, the commit it is made of, the working copy's where none is given, and, when the
   checkout knows main@origin, the newest commit of that main it contains — the base the release records."
  [dir & [commit]]
  (let [commit (or commit (checkout-commit dir))
        base  (try (checkout-base dir commit) (catch Exception _ nil))
        stamp (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss")
                       (java.time.LocalDateTime/now))]
    (str stamp (when commit (str "-" (short-commit commit))) (when base (str "-" (subs base 0 12))))))

(defn ^{:malli/schema [:=> [:cat :string] :map]} service-spec
  "The core's supervised service, for the nido checkout `dir`. Stopping it stops the daemon only:
   a turn runs in a session of its own so it outlives the daemon (`nido.core.turn`), which systemd
   honours only under KillMode=process — under its default it kills the whole unit, and a turn
   that upgrades the core kills itself, and the upgrade with it, half way. What a stop leaves, the
   core's next start takes (`nido.core.release/sweep!`).

   It outlives a child's OOM kill (OOMPolicy=continue: systemd's default stops the unit, which is
   how a Chrome renderer's kill took the core down three times on 2026-11-27), ranks lowest of
   what nido starts (OOMScoreAdjust=100, the floor an unprivileged user unit reaches), and asks for
   a memory floor (MemoryLow=8G) the host grants only when every ancestor of the unit grants one,
   which above the user manager only root can — `bb nido:core:status` says whether it holds."
  [dir]
  (let [ps (release/paths)
        clj (or (some-> (fs/which "clojure") str) "clojure")]
    (merge {:bb-path (str (fs/which "bb")) :nido-dir (:current ps)
            :log-path (str (:core ps) "/core.log") :path-env (path-env)
            :description (str "nido core (" (core/nido-home) ")") :kill-mode "process"
            :oom-policy "continue" :oom-score-adjust 100 :memory-low "8G"
            ;; Capped heap, and idle G1 hands committed memory back: uncapped, the default (¼ of RAM)
            ;; let bursts of large replies keep 8G committed with 2G live.
            :argv [clj "-J--enable-native-access=ALL-UNNAMED" "-J-Xmx4g" "-J-XX:G1PeriodicGCInterval=60000"
                   "-M" "-m" "nido.core.release" "run" dir]}
           (clutch-env))))

(defn- dashboard-link!
  "The dashboard's own release link, `core/dashboard`, made pointing where `current` points when
   it does not exist yet — a clutch installed before the dashboard had one; its path."
  [ps]
  (let [link (or (:dashboard ps) (str (:core ps) "/dashboard"))]
    (when-not (or (fs/sym-link? link) (fs/exists? link))
      (when-let [target (or (release/current-release ps)
                            (when (fs/exists? (:current ps)) (:current ps)))]
        (fs/create-dirs (fs/parent link))
        (fs/create-sym-link link target)))
    link))

(defn ^{:malli/schema [:=> [:cat :keyword] :map]} bb-service-spec
  "The supervised service of process `k` — :intake, the intake host, :dashboard, or :read, the
   separate read model only release 9f7df2d6 ran (a JVM; every later core serves its reads itself)
   — run in the release under the clutch's home's `core/current`, or for the dashboard under its
   own link `core/dashboard` (made pointing where current points when it is absent), against that
   release's bb.edn or source tree, so it reads the release's code, never the checkout's. The
   definition names the link, not its target, so moving the link and restarting the service moves
   it, with no definition rewritten per release. Like the core's, it outlives a child's OOM kill.

   Refuses a release that carries no bb.edn — one installed before releases ran these services:
   no service is ever defined to run the checkout. A rollback onto such a release puts back the
   definitions the upgrade read instead (`restore-others!`)."
  [k]
  (let [bb  (str (fs/which "bb"))
        ps  (release/paths)
        cur (if (= :dashboard k) (dashboard-link! ps) (:current ps))]
    (when-not (fs/exists? (fs/path cur "bb.edn"))
      (throw (ex-info (str "the release at " cur " carries no bb.edn, so it cannot run the " (name k))
                      {:refused :release-without-bb-edn :service k})))
    (merge {:bb-path bb :nido-dir cur :log-path (str (:core ps) "/" (name k) ".log")
            :path-env (path-env)
            :description (str "nido " (name k) " (" (core/nido-home) ")") :oom-policy "continue"
            :argv (if (= :read k)
                    [(or (some-> (fs/which "clojure") str) "clojure") "-J--enable-native-access=ALL-UNNAMED"
                     "-J-Xmx4g" "-J-XX:G1PeriodicGCInterval=60000" "-M" "-m" "nido.core.release" "read"]
                    [bb "--config" (str cur "/bb.edn") (case k :intake "nido:intake:run" :dashboard "nido:ui")])}
           (clutch-env))))

(defn- service! [verb] (supervisor/with-service :core verb))

(def ^:private others
  "The services that may run beside the core, on the release it runs: a separate read model, which
   only one release ran (`separate-read-model?`), the intake host and the dashboard."
  [:read :intake :dashboard])

(defn- each-other!
  "Run supervisor verb `verb` on each service that may run beside the core (`others`), saying each outcome under `done`; answer nil when all succeeded, or why any did
   not. Each runs on its own: a verb that
   throws, whatever it throws, is that service's failure, and the other is still run."
  [verb done]
  (let [failed (keep (fn [k]
                       (let [r (try (supervisor/with-service k #(verb k))
                                    (catch Exception e {:ok? false :err (or (ex-message e) (str (class e)))}))]
                         (println (str "  " (name k) ": " (if (:ok? r) (or (:said r) done) (str "NOT " done " — " (str/trim (str (:err r)))))))
                         (when-not (:ok? r) (str (name k) " " (str/trim (str (:err r)))))))
                     others)]
    (when (seq failed) (str/join "; " failed))))

(def ^:private ready-timeout-ms
  "How long the intake host and the dashboard each have to serve once restarted. The intake host's
   first heartbeat comes only after its first pass, which on a clutch holding a large project (brian)
   takes over three minutes: a shorter wait rolls back a release that serves, and restores the old
   one onto the same wait."
  600000)

(defn ^{:malli/schema [:=> [:cat] :int]} upgrade-ms
  "How long `upgrade` may take that is told what its readings go on from, every step of it to its own
   bound, and so the least whoever runs it as a child must give it: one ended on the way may have
   stopped the core and put nothing back."
  []
  (+ (* 3 release/upgrade-timeout-ms)         ; the new core binds, says what it goes on from; the old one binds
     (* 2 ready-timeout-ms)                   ; the other two, on the new release and put back
     (* 2 verb-ms)                            ; the store converted, and back
     verb-ms))                                ; the rest: the fetch, the install, the gate's probes

(defn- dashboard-port
  "The port the current clutch's dashboard binds: its band's first, or 8800 on a machine not yet
   adopted — as `tasks.nido-ui` binds it."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :clutch  (first (:band c))
      :legacy  8800
      :refused (throw (ex-info (:why c) (assoc c :refused :no-clutch))))))

(defn- intake-heartbeat-since?
  "Whether the intake host has written its heartbeat at or after `since-ms`, from a live process:
   it writes one on every pass of its loop, so a host that started and serves has."
  [since-ms]
  (let [{:keys [heartbeat-at pid]} (try (edn/read-string (slurp (cstate/status-path)))
                                        (catch Exception _ nil))
        at (try (.toEpochMilli (java.time.Instant/parse (str heartbeat-at))) (catch Exception _ nil))]
    (boolean (and at (>= at since-ms) (int? pid)
                  (.orElse (.map (java.lang.ProcessHandle/of pid)
                                 (reify java.util.function.Function
                                   (apply [_ h] (.isAlive ^java.lang.ProcessHandle h))))
                           false)))))

(defn- read-model-answers?
  "Whether the core's read socket answers with the position it holds."
  []
  (try (let [c (api/connect (:read-socket (release/paths)))]
         (try (int? (:position (api/request c {:op :position})))
              (finally (api/disconnect c))))
       (catch Exception _ false)))

(declare dashboard-on-its-release?)

(defn- serving?
  "Whether service `k`, restarted at `since-ms`, serves: the intake host has written a heartbeat
   since; the dashboard answers on its port, from the release its link points at where it has one
   (`dashboard-on-its-release?`). A supervisor's exit code says only that the manager
   took the command: a host that dies loading its namespaces, or a dashboard that cannot bind,
   still answers 0."
  [k since-ms]
  (case k
    :read      (read-model-answers?)
    :intake    (intake-heartbeat-since? since-ms)
    :dashboard (and (proc/tcp-open? (dashboard-port))
                    (or (nil? (release/dashboard-release (release/paths))) (dashboard-on-its-release?)))))

(defn- tool
  "The path of OS command `cmd`: on the PATH, or in the system directories a service's PATH may
   leave out."
  [cmd]
  (or (some-> (fs/which cmd) str)
      (some #(let [f (str % "/" cmd)] (when (fs/executable? f) f)) ["/usr/sbin" "/usr/bin" "/sbin" "/bin"])
      (throw (ex-info (str cmd " is not installed, so who listens on a port cannot be read") {:command cmd}))))

(def ^:private listener-read-ms 10000)

(defn- listener-dirs
  "The real working directory of every process listening on TCP `port` that the OS lets this user
   read: from lsof on macOS, from ss and /proc on Linux."
  [port]
  (let [out (fn [& args] (str (:out (apply launch/sh! {:timeout-ms listener-read-ms} args))))]
    (if (fs/exists? "/proc/self/cwd")
      (->> (out (tool "ss") "-H" "-ltnp" (str "sport = :" port))
           (re-seq #"pid=(\d+)")
           (keep (fn [[_ pid]] (try (str (fs/read-link (str "/proc/" pid "/cwd"))) (catch Exception _ nil))))
           vec)
      (let [lsof (tool "lsof")]
        (->> (str/split-lines (out lsof "-nP" "-a" (str "-iTCP:" port) "-sTCP:LISTEN" "-t"))
             (filter #(re-matches #"\d+" %))
             (mapcat #(str/split-lines (out lsof "-a" "-p" % "-d" "cwd" "-Fn")))
             (keep #(second (re-matches #"n(/.*)" %)))
             vec)))))

(defn- dashboard-on-its-release?
  "Whether what listens on the dashboard's port runs the release the dashboard's link points at. A
   service runs in its release's directory, so the listener's real working directory names the
   release, whichever release it is; an open port alone may be another process's, or a dashboard
   still on the release it is being moved off."
  []
  (let [rel (release/dashboard-release (release/paths))]
    (boolean (and rel (some #{(str (fs/canonicalize rel))} (listener-dirs (dashboard-port)))))))

(defn- not-serving
  "Wait, up to `ready-timeout-ms`, for services `ks` — by default the intake host and the
   dashboard — restarted at `since-ms`, to show the first sign of serving, as `up?` (of a service
   and `since-ms`) reads it; nil once all do, or which did not."
  ([since-ms] (not-serving others since-ms))
  ([ks since-ms] (not-serving ks since-ms serving?))
  ([ks since-ms up?]
  (let [end (+ (System/currentTimeMillis) ready-timeout-ms)]
    (loop []
      (let [down (remove #(try (up? % since-ms) (catch Exception _ false)) ks)]
        (cond
          (empty? down) nil
          (< (System/currentTimeMillis) end) (do (Thread/sleep 1000) (recur))
          :else (str/join "; " (map #(str (name %) " did not serve within " (quot ready-timeout-ms 1000) "s")
                                    down))))))))

(defn- separate-read-model?
  "Whether the release `current` points at runs its read model as a service of its own: only
   release 9f7df2d6 did, its core serving no reads. Every other release's core serves its reads
   itself — before that release on the command socket, after it on the read socket — and has no
   separate service to run, which a rollback onto that one release must restore."
  []
  ;; read off its source, not its name — a name carries the commit its checkout was based on, which
  ;; a later checkout not yet fetched shares: only that release's read model defines `start`
  (let [f (fs/path (:current (release/paths)) "src/nido/core/read.clj")]
    (boolean (and (fs/exists? f)
                  (re-find #"(?m)^\(defn \^\{[^}]*\} start$" (slurp (str f)))))))

(defn- to-run
  "Of the services that may run beside the core, those the current release runs."
  []
  (if (separate-read-model?) others (remove #{:read} others)))

(defn- start-others!
  "Install the intake host and the dashboard anew from `bb-service-spec`, which restarts each on
   the release `current` points at — upgrade!'s :start-others! — and wait for each to serve; a
   separate read model is installed only for the release that ran one, and removed otherwise. Their
   definitions are written again, not merely restarted: one an earlier revision installed may run
   another code than the release (the checkout, under its bb.edn), and restarting it would leave
   that service there while the core runs the release. Answers nil once both serve, or why either
   was not installed or does not serve."
  []
  (let [since (System/currentTimeMillis)]
    (or (each-other! (fn [k] (if (and (= :read k) (not (separate-read-model?)))
                               ;; the socket file is left: the core may serve it; a reader asks by
                               ;; connecting, never by the file
                               (assoc (supervisor/uninstall!) :said "removed")
                               (try (supervisor/install! (bb-service-spec k))
                                    (catch clojure.lang.ExceptionInfo e
                                      {:ok? false :err (ex-message e)}))))
                     "started")
        (not-serving (to-run) since))))

(defn- definitions
  "Every service's installed definition, as the supervisor keeps it, read before an install or
   upgrade rewrites it: {:core :read :intake :dashboard}, each text or nil."
  []
  (into {} (map (fn [k] [k (supervisor/with-service k supervisor/definition)])) (cons :core others)))

(defn- restore-others!
  "upgrade!'s :restore-others!: put the intake host and the dashboard back on the release a refused
   upgrade linked back, each given back `before`, the definition the upgrade read before it
   rewrote it, a service that had none then being removed. Never rendered anew: what the upgrade
   wrote — its PATH, its environment, its argv — is what may have refused it, and the previous
   release served under what it had [restore-puts-back-every-definition]. Answers nil once each
   that had a definition serves, or why one does not."
  [before]
  (let [since (System/currentTimeMillis)]
    (or (each-other! (fn [k] (supervisor/put-definition! (get before k))) "put back")
        (not-serving (remove #(nil? (get before %)) others) since))))

(defn- refused-throws!
  "Supervisor outcome `r`, thrown when the manager refused it: a restore step is read as done
   unless it throws, so a refusal answered as data would go unnamed in the restore's verdict."
  [r]
  (when-not (:ok? r)
    (throw (ex-info (str (:did r) ": " (str/trim (str (:err r)))) r)))
  r)

(defn- stop-core!
  "upgrade!'s :stop!: stop the core, throwing when the manager refused the stop and the core still
   runs, so an upgrade never goes on beside it and a restore names a stop that did not take. A stop
   refused because nothing ran is a stop: launchd answers one of an unloaded service with an error."
  []
  (let [r (service! supervisor/stop!)]
    (if (and (not (:ok? r)) (:running? (service! supervisor/status)))
      (refused-throws! r)
      r)))

(defn- start-previous!
  "upgrade!'s :start-previous!: start the core again on the release a refused upgrade linked back,
   under the definition `before` it ran with, not the one the upgrade wrote. A core that had none
   is removed, as the others are [restore-puts-back-every-definition]: the restore then reads that
   no core serves, which is what there was. Throws when the manager refused it."
  [before]
  (refused-throws! (service! #(supervisor/put-definition! (:core before)))))

(defn- put-back-core!
  "upgrade!'s :put-back-core!: give the core back the definition `before` it had, without starting
   it, when a refused upgrade's restore does not start the previous core — there is none, or the
   store could not be converted back — so what the upgrade wrote, its PATH included, does not
   outlive the refusal; a core that had none is removed [restore-puts-back-every-definition].
   Throws when the manager refused it, so the restore names the step that did not come back."
  [before]
  (refused-throws! (service! #(supervisor/write-definition! (:core before)))))

(defn- unreachable
  "Why a core run from checkout `dir` would not pass its gate under the PATH the services are
   installed with (`*path-env*`), or nil: the gate's own probes, each run as that PATH would run it
   — asked before anything is stopped, so a PATH that cannot reach what the gate asks for refuses
   the upgrade instead of discovering it in a core that will not start [refuse-before-the-stop]."
  [dir]
  (let [path (path-env)
        bad  (release/gate nil {:probes (release/gate-probes dir nil) :path-env path})]
    (when (seq bad)
      (str (str/join ", " (map (fn [{:keys [problem what command]}]
                                 (if (= :not-on-path problem)
                                   (str (name what) " (" command " is not on it)")
                                   (str (name what) " does not answer")))
                               bad))
           " under the services' PATH " path))))

(declare exit!)

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} install
  "Install this checkout as a release, point `current` and the dashboard's link `dashboard` at it, and install and start the core's
   supervised service; once it serves, the intake host's and the dashboard's, run from that
   release, as an upgrade starts them (`start-others!`). On a clutch whose store records no
   operator yet, it first opens that store and records its operator (`release/set-up!`), so every
   bounded call it makes after runs in its operator Enclosure with that Owner durable. Every service
   is installed with `service-path`'s PATH, and nothing is installed when the gate's probes do not
   answer under it (`unreachable`). Exits 1 when the setup fails, that check refuses, the core does
   not serve or either of the others is not installed or does not serve.

   It refuses, installing nothing, on a clutch whose core is already installed under the
   supervisor: such a clutch takes a new release only through its own nido:core:upgrade, the
   gated restart that keeps the release that ran when the new one does not serve."
  [& _]
  (let [ps (release/paths)]
    (try (release/set-up! (:home ps) (nido-dir) (clutch/child-env))
         (catch clojure.lang.ExceptionInfo e (println "core NOT installed —" (ex-message e)) (System/exit 1)))
    (if (:installed? (service! supervisor/status))
      (do (println "core NOT installed — this clutch's core is already installed; run bb nido:core:upgrade to take this checkout")
          (exit! 1))
      (binding [*path-env* (service-path (System/getenv "PATH") (definitions))]
        (when-let [why (unreachable (nido-dir))]
          (println "core NOT installed —" why)
          (System/exit 1))
        (let [dir  (nido-dir)
              _    (fetch-for-tag! dir)
              rev  (release-name dir)
              base (checkout-base dir)
              rdir (release/install-release! ps dir rev base (base-tag dir base))]
          (fs/create-dirs (:core ps))
          (fs/delete-if-exists (:current ps))
          (fs/create-sym-link (:current ps) rdir)
          (let [dl (or (:dashboard ps) (str (:core ps) "/dashboard"))]
            (fs/delete-if-exists dl)
            (fs/create-sym-link dl rdir))
          (let [r (service! #(supervisor/install! (service-spec dir)))]
            (println (if (:ok? r) (str "core installed: release " rev) (str "core NOT installed — " (:err r))))
            (if-not (and (:ok? r) (release/serving? (assoc ps :rev rev) 180000))
              (do (println "core NOT serving on" (:socket ps)) (System/exit 1))
              (do (println "core serving on" (:socket ps))
                  (when-let [why (start-others!)]
                    (println "install FAILED —" why)
                    (System/exit 1))))))))))

(defn- rebuild! [release-dir]
  (let [r (launch/sh! {:timeout-ms verb-ms :dir release-dir} "clojure" "-M" "-m" "nido.core.release" "rebuild")]
    (when-not (zero? (:exit r)) (throw (ex-info (str "rebuild failed: " (:err r)) {:dir release-dir})))
    (println " " (str/trim (:out r)))))

(defn- upgrade-reached
  "Whether cgroup `cg` is where a live session's process can sit that the upgrade moves into a
   :session Enclosure of its own: the core's unit and the bb services' units, which its stop or
   restarts reach, and a Job's Enclosure — anything under nido-jobs.slice — whose cap or end would
   reach a session [upgrade-adopts-live-sessions-first]."
  [cg]
  (let [parts (str/split (str cg) #"/")]
    (or (contains? (into #{} (map #(str (:unit (clutch/service-name %)) ".service")) [:core :read :intake :dashboard])
                   (last parts))
        (boolean (some #{"nido-jobs.slice"} parts)))))

(defn- descendants-of [pid]
  (if-let [ph (.orElse (java.lang.ProcessHandle/of pid) nil)]
    (mapv #(.pid ^java.lang.ProcessHandle %) (iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle ph))))
    []))

(defn- claim-owner
  "The Owner of the :session Enclosure a claimed process is adopted into: the Session whose record
   names a service, read from its record under `home`; for a cluster's postmaster, or a service
   whose record names no project, its clutch's operator — a cluster is the project's, no Session's."
  [home {:keys [kind parts]}]
  (or (when (= :service kind)
        (let [instance (first parts)
              project  (try (:project-name (edn/read-string (slurp (str (fs/path home "state" instance "session.edn")))))
                            (catch Exception _ nil))]
          (when project {:kind :session :id (client/session-key project instance)})))
      {:kind :operator :id (client/operator-key)}))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} adopt-live-sessions!
  "Try to move every process a live session claims (`nido.core.release/session-claims` of
   home `(:home ps)`), each with its descendants now, that sits where the upgrade reaches it
   (`upgrade-reached`) into a :session Enclosure of its own through the Enclosure port's adopt!,
   owned by its Session (`claim-owner`).
   Answers one {:pid :cgroup :scope :adopted [..] :failed [{:pid :why}]} per service it tried: a
   process it could not move — every one, under a driver that adopts none — stays where it was:
   in the core's unit the start's sweep spares it, since its session still claims it; in a bb
   unit, that unit's restart ends it, as restarts did before."
  [ps]
  (vec (for [[pid claim] (sort-by key (release/session-claims (:home ps)))
             :let [cg (proc/cgroup-of pid)]
             :when (and cg (upgrade-reached cg))]
         (let [tree (into [pid] (filter #(some-> (proc/cgroup-of %) upgrade-reached)) (descendants-of pid))
               enc  (enclosure/make (claim-owner (:home ps) claim) :session {})]
           (assoc (enclosure/adopt! launch/call! enc tree) :pid pid :cgroup cg :scope (:id enc))))))

(defn- report-adoptions!
  "Print what the adoption did, naming each process it could not move."
  [tried]
  (doseq [{:keys [pid scope adopted failed]} tried]
    (when (seq adopted)
      (println (str "  session " pid ": adopted " (count adopted) " process(es) into " scope)))
    (doseq [{p :pid why :why} failed]
      (println (str "  session " pid ": NOT adopted " p " — " why)))))

(defn- report-ended!
  "Name each process the adoption could not move out of a bb unit that the unit's restart ended."
  [tried]
  (doseq [{:keys [cgroup failed]} tried
          :when (some #(str/ends-with? cgroup (str "/" (:unit (clutch/service-name %)) ".service"))
                      others)
          {p :pid} failed
          :when (not (proc/process-alive? p))]
    (println (str "  ended by the restart of " (last (str/split cgroup #"/")) ": " p))))

(defn- decode-store!
  "upgrade!'s :decode-store!: convert the store back to the format before `release-dir`'s, run as
   that release, which alone knows the format it wrote."
  [release-dir]
  (let [r (launch/sh! {:timeout-ms verb-ms :dir release-dir} "clojure" "-M" "-m" "nido.core.release" "decode-store")]
    (when-not (zero? (:exit r)) (throw (ex-info (str "store conversion failed: " (:err r)) {:dir release-dir})))
    (println " " (str/trim (:out r)))))

(defn- exit! [code] (System/exit code))

(defn- serves-now
  "nil when the core serves as the release `current` names and the intake host and the dashboard
   serve, else what does not — read within a short wait, for a verdict after an upgrade that never
   stopped anything."
  [ps]
  (let [rel  (some-> (release/current-release ps) fs/file-name str)
        core (when-not (and rel (release/serving? (assoc ps :rev rel) 10000))
               [(str "the core does not serve as " (or rel "any release"))])
        end  (+ (System/currentTimeMillis) 30000)
        down (loop []
               (let [down (remove #(serving? % (- (System/currentTimeMillis) 120000)) (to-run))]
                 (if (and (seq down) (< (System/currentTimeMillis) end))
                   (do (Thread/sleep 1000) (recur))
                   down)))]
    (when-let [all (seq (concat core (map #(str (name %) " does not serve") down)))]
      (str/join "; " all))))

(defn- line!
  "Print `s` as one physical line — every line break in it, as an error from a child's stderr
   carries, folded to ` ⏎ ` — and flush: an update's verdict is read from its kept output line by
   line [update-reported-after-the-restart], so a reason that broke its line would lose it."
  [s]
  (println (str/replace (str s) #"[ \t]*(?:\r\n|\r|\n)[ \t]*" " ⏎ "))
  (flush))

(defn- verdict!
  "Print the upgrade's one verdict line for answer `r` and answer the verb's exit code. A {:refused}
   answer — a failure before the core was stopped — says that the release `current` names goes on,
   nothing having been replaced, only when everything serves on it [upgrade-refuses-before-it-stops]."
  [ps r tried]
  (cond
    (:live r)
    (do (line! (str "core upgraded: release " (:live r) " is live, with the intake host and the dashboard"))
        (report-ended! tried)
        0)

    ;; A restore restarts the units too, so what it ended of what was not adopted is named as well.
    (contains? r :restored)
    (do (line! (str "core upgrade REFUSED — " (:why r) " — restored " (:restored r)))
        (report-ended! tried)
        1)

    (contains? r :unrestored)
    (do (line! (str "core upgrade FAILED — " (:why r) " — previous " (or (:unrestored r) "none") " not restored"))
        (report-ended! tried)
        1)

    :else
    (let [prev (or (try (some-> (release/current-release ps) fs/file-name str) (catch Exception _ nil)) "none")
          down (try (serves-now ps)
                    (catch Exception e (str "whether the services serve could not be read: "
                                            (or (ex-message e) (str (class e))))))]
      (if down
        (line! (str "core upgrade FAILED — " (:refused r) "; " down " — previous " prev " not restored"))
        (line! (str "core upgrade REFUSED — " (:refused r) " — " prev " goes on")))
      1)))

(defn- refusal-verdict!
  "The verdict of a failure `why` answered outside upgrade*'s steps — an argument the verb does not
   take, or a throw — and the verb's exit code: verdict!'s for a {:refused}, read from what serves
   now. A clutch whose paths cannot be resolved has no services to ask, and the line says so
   [upgrade-refuses-before-it-stops-verb]."
  [why]
  (let [[ps unread] (try [(release/paths) nil]
                         (catch Exception e [nil (or (ex-message e) (str (class e)))]))]
    (if ps
      (verdict! ps {:refused why} [])
      (do (line! (str "core upgrade FAILED — " why "; whether the services serve could not be read: " unread
                      " — previous unknown not restored"))
          1))))

(defn- with-tree
  "Call `f` with {:tree :commit}: a directory holding the parts a release copies, and the declaration in
   canvas/ (`not-the-cores` reads it), as commit `commit` of checkout `dir` holds them, its working copy as it is now where none is given, deleted when `f` ends. Of a
   checkout that is no jj repository, a copy of its files as they are now. Answers what `f` does, or
   {:refused why}: where the tree could not be had, or a file of it holds a conflict, whose markers a
   release would run."
  [dir commit f]
  (let [commit (when (jj/repo? dir) (or commit (checkout-commit dir) ""))
        rev    (or commit "the checkout")
        parts  release/copied-parts
        [tree why]
        (try (cond
               (nil? commit)
               (let [tree (str (fs/create-temp-dir {:prefix "nido-release-of-"}))]
                 (doseq [part (conj (vec parts) "canvas") :let [from (fs/path dir part)] :when (fs/exists? from)]
                   ((if (fs/directory? from) fs/copy-tree fs/copy) from (fs/path tree part)))
                 [tree nil])
               (= "" commit) [nil "the checkout's commit could not be read"]
               :else
               (let [{:keys [exit out err]} (apply jj/jj! dir "file" "list" "-r" commit "-T" "if(conflict, path ++ \" \")" parts)]
                 (cond (not (zero? exit)) [nil (str "the files of " rev " could not be read: " err)]
                       (not (str/blank? out)) [nil (str rev " holds conflicts in " (str/trim out))]
                       ;; canvas too: left out it would be a link, and a glob from a link finds nothing
                       :else (if-let [tree (jj/materialize-files! dir commit ["src" "resources" "libraries" "canvas"] ["bb.edn" "deps.edn"])]
                               [tree nil]
                               [nil (str "the tree of " rev " could not be read")]))))
             (catch Exception e [nil (or (ex-message e) (str (class e)))]))]
    (if why
      {:refused why}
      (try (f {:tree tree :commit commit}) (finally (fs/delete-tree tree))))))

(defn- prepare-readings!
  "Make what the readings of a release of the nido tree in `tree`, of `commit`, go on from, while the
   current release runs: `release/make-readings!`'s answer."
  [{:keys [tree commit]} say!]
  (say! (str "Preparing the board's data for release " (or (short-commit commit) "of this checkout")
             ". The current release goes on until it is ready."))
  (release/make-readings! tree say!))

(defn ^{:malli/schema [:=> [:cat :string :string fn?] :map]} prepare-readings-of!
  "`prepare-readings!` for a release of `commit`, out of the tree `checkout` holds at it, whatever the
   checkout itself is at. Answers {:failed why} where that tree could not be had."
  [checkout commit say!]
  (let [r (with-tree checkout commit #(prepare-readings! % say!))]
    (if-let [why (:refused r)] {:failed why} r)))

(defn- running
  "The releases the core and the dashboard of the clutch of `ps` run."
  [ps]
  (mapv #(some-> (% ps) str) [release/current-release release/dashboard-release]))

(defn- with-readings
  "Call `f`, holding the clutch's upgrade lock, with the name of the store of the readings `make!` made,
   or found standing, before the lock was taken: nothing is made under it, so no other upgrade waits
   for a making. Where that store stands no longer once the lock is held, the lock is let go and all of
   it begun again, once. Where the services run other releases by then than `before`, what they ran when
   the caller read what it goes onto, nothing is called: it could take them back. Answers what `f` does, or
   {:refused why}."
  [ps before make! f]
  (loop [again? true]
    (let [{:keys [ready failed]} (make!)
          r (if failed
              {:refused (str "the board's data could not be prepared: " failed)}
              (release/with-upgrade-lock ps #(cond (not= before (running ps)) {:refused "another upgrade moved the services meanwhile; run it again"}
                                                   (release/readings-stand? ps ready) (f ready)
                                                   :else ::gone)))]
      (cond (not= ::gone r) r
            again?          (recur false)
            :else           {:refused "the board's data was made twice, and deleted each time before the upgrade began"}))))

(defn- upgrade*
  "upgrade's steps, from resolving the clutch's paths to the verdict: answers the exit code. The release is
   installed from `made-of` (`with-tree`), never from the checkout as it is by now, whose name it records. `data` names
   what the new release's readings go on from, made before; nil where the person goes without. A release
   whose data stands no longer is not kept (`release/upgrade!`)."
  [{:keys [commit] :as made-of} data]
  (let [ps (release/paths)
        tried (atom [])
        r (release/with-upgrade-lock
           ps
           (fn []
             (let [prep (try
                          (let [dir    (nido-dir)
                                _      (fetch-for-tag! dir)
                                base   (checkout-base dir commit)
                                before (definitions)]
                            {:dir dir :rev (release-name dir commit) :base base :tag (base-tag dir base) :before before
                             ;; Read here, so a PATH that cannot be read refuses before anything stops.
                             :path (service-path (System/getenv "PATH") before)
                             ;; Before the stop: a live session's process the core, a bb service or a
                             ;; run started is moved out of what the stop and the restarts reach.
                             :tried (adopt-live-sessions! ps)})
                          (catch Exception e
                            {:refused (str "preparing the upgrade failed: " (or (ex-message e) (str (class e))))}))]
               (if (:refused prep)
                 prep
                 (let [{:keys [dir rev base tag before path]} prep]
                   (reset! tried (:tried prep))
                   (report-adoptions! (:tried prep))
                   (binding [*path-env* path]
                     (release/upgrade! {:from-dir dir :rev rev :base base :tag tag
                                        :made-of made-of :readings data
                                        :preflight! (fn [_] (unreachable dir))
                                        :stop! stop-core!
                                        :start! #(service! (fn [] (supervisor/install! (service-spec dir))))
                                        :start-previous! #(start-previous! before)
                                        :put-back-core! #(put-back-core! before)
                                        :rebuild! rebuild!
                                        :decode-store! decode-store!
                                        :start-others! start-others!
                                        :restore-others! #(restore-others! before)})))))))]
    (verdict! ps r @tried)))

(defn- upgrade-with-data
  "The upgrade onto a release of `commit`, else of the checkout as it is when this is called, with what its
   readings go on from: the store named `data`, which whoever runs
   this under its own hold of the upgrade lock saw stand under it; else one made here first
   (`with-readings`), or none where the person said so (`without?`). Refused, the current release
   running on, where it could not be made."
  [commit data without?]
  (when without?
    (line! "Upgrading without the board's data: the board shows no rows for some minutes, until the new release has made them."))
  (let [ps     (release/paths)
        before (when-not (or without? data) (running ps))
        r      (with-tree (nido-dir) commit
                 (fn [made-of]
                   (if before
                     (with-readings ps before #(prepare-readings! made-of line!) #(upgrade* made-of %))
                     (upgrade* made-of (when-not without? data)))))]
    (if (map? r) (refusal-verdict! (:refused r)) r)))

(defn- moved-dashboard-not-serving
  "Wait for the dashboard, restarted at `since-ms`, to answer on its port from the release its link
   points at; nil once it does, or why not."
  [since-ms]
  (not-serving [:dashboard] since-ms))

(defn- restart-dashboard!
  "move-dashboard!'s :restart!: install the dashboard's definition anew from `bb-service-spec`,
   which restarts it on the release the dashboard's own link points at, and nothing else. Throws
   when the manager refused it."
  []
  (refused-throws! (supervisor/with-service :dashboard #(supervisor/install! (bb-service-spec :dashboard)))))

(defn- restore-dashboard!
  "move-dashboard!'s :restore!: give the dashboard back `before`, the definition it ran under
   before the move rewrote it, never one rendered anew; a dashboard that had none is removed
   [restore-puts-back-every-definition]. Answers nil once it serves on the
   release its link points at, else why not — one that had no definition serves on neither release,
   and is said to. Throws when the manager refused it."
  [before]
  (let [since      (System/currentTimeMillis)
        definition (:dashboard before)]
    (refused-throws! (supervisor/with-service :dashboard #(supervisor/put-definition! definition)))
    (if definition
      (moved-dashboard-not-serving since)
      "the dashboard had no service before the move, so it was removed and serves on neither release")))

(defn- dashboard-verdict!
  "Print the dashboard move's one verdict line for answer `r` and answer the verb's exit code."
  [ps r]
  (let [core-rel (or (try (some-> (release/current-release ps) fs/file-name str) (catch Exception _ nil)) "none")]
    (cond
      (:live r)
      (do (line! (str "dashboard moved: release " (:live r) " is live on the dashboard alone"
                      " · the core and the intake host still run " core-rel))
          0)

      (contains? r :restored)
      (do (line! (str "dashboard move REFUSED — " (:why r) " — restored " (:restored r))) 1)

      (contains? r :unrestored)
      (do (line! (str "dashboard move FAILED — " (:why r) " — previous " (or (:unrestored r) "none") " not restored")) 1)

      :else
      (do (line! (str "dashboard move REFUSED — " (:refused r) ". Nothing was moved.")) 1))))

(defn- not-the-cores
  "nil when the tree in `dir` is, outside the Surface band, the one the release `current` names was made
   of — the same source of every namespace and the same pins — else why the dashboard cannot run it
   beside that core, naming what differs: such a dashboard could expect rows the core does not serve
   [dashboard-moved-by-hand-only-onto-the-cores-own]."
  [ps dir]
  (if-let [running (some-> (release/current-release ps) str)]
    (let [surface (footprint/surface-prefixes dir)
          outside (fn [root] (into {} (remove (fn [[n _]] (some #(str/starts-with? (str n) %) surface)))
                                   (code-key/sources root "libraries" "resources" "src")))
          [here there] [(outside dir) (outside running)]
          differ (sort (filter #(not= (here %) (there %)) (distinct (concat (keys here) (keys there)))))
          what   (cond (seq differ) (str (first differ) (when (next differ) (str " and " (dec (count differ)) " more")))
                       (not= (code-key/pins dir) (code-key/pins running)) "a pinned dependency")]
      (when what
        (str "this checkout differs from the running core (" (fs/file-name running) ") outside the dashboard: " what
             ". Upgrade all three with bb nido:core:upgrade")))
    "no release is current, so what the core runs cannot be told"))

(defn- upgrade-dashboard*
  "upgrade :only dashboard's steps, under the clutch's upgrade lock: install this checkout as a
   release and move the dashboard alone onto it (`release/move-dashboard!`), restarting only the
   dashboard and waiting, up to `ready-timeout-ms`, for it to serve on its port from that release. Refused
   where the checkout is another tree than the core's outside Surface (`not-the-cores`). A refused move
   gives the dashboard back the definition read before it (`restore-dashboard!`). The release is of
   `made-of` (`with-tree`). Answers the exit code."
  [{:keys [tree commit] :as made-of}]
  (let [ps (release/paths)
        r  (release/with-upgrade-lock
            ps
            (fn []
              (let [prep (try (let [dir  (nido-dir)
                                    _    (fetch-for-tag! dir)
                                    base (checkout-base dir commit)]
                                (if-let [why (not-the-cores ps tree)]
                                  {:refused why}
                                  {:dir dir :rev (release-name dir commit) :base base :tag (base-tag dir base)
                                   :before (definitions)}))
                              (catch Exception e
                                {:refused (str "preparing the move failed: " (or (ex-message e) (str (class e))))}))]
                (if (:refused prep)
                  prep
                  (let [{:keys [dir rev base tag before]} prep]
                    (binding [*path-env* (service-path (System/getenv "PATH") before)]
                      (release/move-dashboard! {:home (:home ps) :from-dir dir :rev rev :base base :tag tag :made-of made-of
                                                :restart! restart-dashboard!
                                                :restore! #(restore-dashboard! before)
                                                :serves? (fn [_] (nil? (moved-dashboard-not-serving (System/currentTimeMillis))))
                                                :timeout-ms ready-timeout-ms})))))))]
    (dashboard-verdict! ps r)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} upgrade
  "One gated restart of all three services onto a release of this checkout, through
   release/upgrade!, given the reinstall of the intake host and the dashboard as its :start-others!:
   the release is kept only once the core serves and both others serve on it; otherwise the
   previous release is restored, the core started on it and the others put back on it
   (`restore-others!`, with the definitions read before anything changed), and the verb exits 1. Acts on the
   current clutch's services alone, under its upgrade lock: a second upgrade of the clutch is
   refused, naming the process holding it, and changes nothing. Every start writes the service's
   unit as it renders now, with `service-path`'s PATH, and reloads the manager first; before it
   stops anything the upgrade asks the gate's probes under that PATH (`unreachable`) and refuses
   when one does not answer. A restore gives every service back the definition it had before the
   upgrade — the core's included — never one rendered anew. Before it stops the core it tries to adopt
   every live session's process out of the units and run scopes the stop and the restarts reach
   (`adopt-live-sessions!`), and names each process it could not, and each one a restart then
   ended.

   It prints one verdict line: `core upgraded: release <rev> is live…`; `core upgrade REFUSED —
   <why> — restored <previous>` when the previous release serves again; `core upgrade REFUSED — <why> —
   <running> goes on` when a failure before the stop left everything serving; `core upgrade FAILED — <why> — previous <previous> not
   restored` otherwise. It exits 1 for all but the first. No throw escapes it, its clutch's
   resolution included: one the steps below did not answer ends in the same verdict, read from what
   serves now, or in the FAILED line saying that could not be read (`refusal-verdict!`).

   The release is of the checkout as it stood when the verb was called, uncommitted edits included, and
   later edits are not in it; `:made-of <commit>` names another commit of it instead. What the new release's readings go on from is made of that
   same tree before anything else, the lock not held and the
   current release running on meanwhile, and where it cannot be, or another upgrade moved the services
   meanwhile, the upgrade is refused. `:readings
   <store>` names it instead, from a verb that holds the lock and runs this one as its child: then
   none is made. `:without-data true` upgrades
   all the same, for the day the running release is the broken one: the board is then without rows
   for some minutes, until the new release has made them.

   `:only dashboard` moves the dashboard alone instead (`upgrade-dashboard*`, under the same lock):
   the core, the intake host, `current` and `previous` are left as they are, and it prints one
   `dashboard moved: …`, `dashboard move REFUSED — …` or `dashboard move FAILED — …` line, exiting
   0 only for the first. Any other :only, or an argument that cannot be read, is refused with the
   core upgrade's verdict line, as any failure before the stop is."
  [& args]
  (let [[_ opts] (try (task-args/split-args args #{:readings :made-of}) (catch Exception e [nil {::bad (ex-message e)}]))
        made-of  (some-> (:made-of opts) str)
        only     (let [o (:only opts)] (cond (keyword? o) (name o) (some? o) (str o)))
        code (try (cond
                    (::bad opts)          (refusal-verdict! (::bad opts))
                    (= "dashboard" only)  (let [r (with-tree (nido-dir) made-of upgrade-dashboard*)]
                                            (if (map? r) (dashboard-verdict! (release/paths) r) r))
                    only                  (refusal-verdict! (str ":only takes dashboard alone, not " only))
                    :else                 (upgrade-with-data made-of (some-> (:readings opts) str) (= "true" (str (:without-data opts)))))
                  (catch Exception e
                    (refusal-verdict! (str "the upgrade failed: " (or (ex-message e) (str (class e)))))))]
    (when (pos? code) (exit! code))))

;; ── the person's update ──────────────────────────────────────────────────────

(defn- update-step [& xs] (line! (apply str "update · " xs)))

(defn- own-copied-changes
  "The paths a release copies that any of the checkout's own commits above main@origin changes —
   each commit read on its own, so a change a later commit undoes is still one of them."
  [dir]
  (let [read!   (fn [& args]
                  (let [{:keys [exit out err]} (apply jj/jj! dir args)]
                    (when-not (zero? exit) (throw (ex-info (str "its own changes could not be read: " err) {})))
                    (remove str/blank? (str/split-lines (str out)))))
        commits (read! "log" "--no-graph" "-r" "::@ ~ ::main@origin" "-T" "commit_id ++ \"\\n\"")
        paths   (distinct (mapcat #(read! "--ignore-working-copy" "diff" "--name-only" "-r" %) commits))]
    (filterv (fn [path] (some #(or (= path %) (str/starts-with? path (str % "/"))) release/copied-parts))
             paths)))

(defn- own-changes-refusal
  "Why no release can be made of `source` for its own changes, or nil."
  [source]
  (when-let [own (seq (own-copied-changes source))]
    (str "the checkout's own changes, in no commit of origin's, touch what a release copies: " (str/join ", " own))))

(defn- update-target
  "What an update brings the checkout `source` onto, origin fetched: {:main <commit> :tgt <its name>},
   or {:refused why}."
  [source]
  (update-step "checkout " source)
  (try
    (if-not (jj/repo? source)
      {:refused (str source " is not a jj repository")}
      (let [_ (update-step "fetching origin")
            {:keys [exit err]} (jj/fetch-origin! source)]
        (if-not (zero? exit)
          {:refused (str "origin could not be fetched: " err)}
          ;; what this clutch follows: origin's main on the mothership, the newest release
          ;; tag elsewhere [follows-main-or-releases]
          (let [tgt  (control-release/target source)
                ;; origin's commit of the target: a release tag qualified by origin, so a
                ;; local tag of that name pointing elsewhere is never it
                main (when tgt (:out (jj/jj! source "log" "--no-graph" "-r"
                                             (if (= "main@origin" tgt) tgt (str tgt "@origin")) "-T" "commit_id")))]
            (if-let [why (cond (nil? tgt)        "origin holds no release tag, and this clutch follows releases"
                               (str/blank? main) (str "the checkout knows no " tgt)
                               :else             (own-changes-refusal source))]
              {:refused why}
              {:main main :tgt tgt})))))
    (catch Exception e {:refused (str "the update failed before its rebase: " (or (ex-message e) (str (class e))))})))

(defn- rebase-and-upgrade
  "The update's steps under the upgrade lock: bring the checkout `source` onto the commit `main` and
   upgrade from it, onto the readings' store `data`. Answers the exit code. No step's throw escapes it:
   one from the rebase says the checkout was NOT put back, its state unknown; one starting the upgrade
   is an upgrade that did not succeed, so the rebase is put back. The checkout's own changes are asked
   for again before anything moves, since one may have been made while the data was: the release is of
   `main` itself, but the upgrade that installs it runs from the checkout."
  [source {:keys [main tgt]} data]
  (let [refuse (fn [why] (line! (str "update REFUSED · " why)) 1)
        why    #(or (ex-message %) (str (class %)))]
    (if-let [own (try (own-changes-refusal source) (catch Exception e (why e)))]
      (refuse own)
      (do
        (update-step "rebasing onto " (if (= "main@origin" tgt) "origin's main " (str tgt " ")) (subs main 0 12))
        (let [{:keys [op op-unknown failed not-undone threw]}
              (try (jj/rebase-onto-main! source main main)
                   (catch Exception e {:threw (str "the rebase failed: " (why e))}))]
          (cond
            threw
            (do (update-step "checkout NOT put back · " threw ", so what it holds is not known")
                (refuse threw))

            failed
            (do (when not-undone
                  (update-step "checkout NOT put back · its failed rebase could not be undone"))
                (refuse failed))

            :else
            (do
              (update-step "upgrading from " source)
              (let [code (try (:exit (launch/sh! {:timeout-ms (upgrade-ms)
                                                  :dir source :env (clutch/child-env)
                                                  :out :inherit :err :inherit}
                                                 "bb" "--config" (str source "/bb.edn") "nido:core:upgrade" ":readings" data ":made-of" main))
                              (catch Exception e
                                (line! (str "update · the upgrade could not be started: " (why e)))
                                1))]
                (when-not (zero? code)
                  (cond
                    op-unknown
                    (update-step "checkout NOT put back · its rebase " op-unknown)

                    (nil? op)
                    (update-step "checkout put back · the rebase recorded no operation to revert")

                    :else
                    (let [{:keys [exit err]} (try (jj/jj! source "op" "revert" op)
                                                  (catch Exception e {:exit -1 :err (why e)}))]
                      (if (zero? exit)
                        (update-step "checkout put back · reverted its rebase " op)
                        (update-step "checkout NOT put back · reverting its rebase " op " failed: " err)))))
                code))))))))

(defn- update*
  "The update of the clutch of `ps` from the checkout `source`: the exit code, or {:refused why}. What
   the release of the commit it goes onto needs is made out of that commit's tree before the lock is
   taken and before the checkout moves (`with-readings`)."
  [ps source]
  (let [before (running ps)
        {:keys [main refused] :as target} (update-target source)]
    (if refused
      {:refused refused}
      (with-readings ps before #(prepare-readings-of! source main line!) #(rebase-and-upgrade source target %)))))

(defn- running-rev
  "The name of the release the core runs, as `release.edn` records it, or nil when it records none."
  [ps]
  (some-> (try (edn/read-string (slurp (:release-file ps))) (catch java.io.FileNotFoundException _ nil))
          :rev str))

(defn- update-cmd*
  "update's steps, from resolving the clutch's paths to its last line: answers the exit code."
  []
  (let [ps (release/paths)
        ;; the RUNNING release — the one release.edn names — not core/current, which an
        ;; upgrade in flight or one that could not be restored may have moved past it
        [cur source threw] (try (let [rev (some-> (running-rev ps) not-empty)
                                      cur (some->> rev (fs/path (:releases ps)) str)]
                                  [cur (when (and cur (fs/exists? cur)) (release/release-source cur)) nil])
                                (catch Exception e
                                  [nil nil (or (ex-message e) (str (class e)))]))
        why (cond
              threw                  (str "the release could not be read: " threw)
              (nil? cur)             "no running release is recorded: core/release.edn names none"
              (not (fs/exists? cur)) (str "the running release " cur " is not installed")
              (nil? source)          (str "the running release " cur " records no source checkout"))
        r (if why {:refused why} (update* ps source))]
    (if (map? r)
      (do (line! (str "update REFUSED · " (:refused r))) 1)
      r)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} update
  "`bb nido:core:update`: bring the current clutch's own nido checkout — the source its running
   release records — onto what the clutch follows (`control-release/target`: origin's main on the
   mothership, the newest release tag elsewhere) and upgrade the clutch from it: fetch origin there,
   refuse while the checkout is no jj repository, no target resolves there, or its own changes (in no
   commit of origin's) touch a part a release copies, make what the target's release goes on from, then,
   under the upgrade lock, refuse for such changes made since, rebase its working
   copy onto the target (`jj/rebase-onto-main!`, which undoes itself when it fails) and run nido:core:upgrade in it as
   a child, under the hold. When that upgrade exits non-zero, revert the rebase's own operation, so
   the checkout holds again what it held before. Prints one `update · ` line per step, whether the
   checkout was put back among them, and exits non-zero on any refusal or a failed upgrade. No
   throw escapes it, its clutch's resolution included: one its steps did not answer prints an
   `update REFUSED · ` line [update-reported-after-the-restart]."
  [& _]
  (let [code (try (update-cmd*)
                  (catch Exception e
                    (line! (str "update REFUSED · the update failed: " (or (ex-message e) (str (class e)))))
                    1))]
    (when (pos? code) (exit! code))))

(defn- gib [n] (format "%.1fG" (/ (double n) 1024 1024 1024)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]} memory-floor-line
  "What the core's MemoryLow=8G buys on this host now, for the core running in cgroup `cgroup`,
   as the kernel derives it down the core's ancestors (`nido.platform.process/memory-floor-blocker`):
   nil where it runs in none (not running, or not Linux)."
  [cgroup]
  (when cgroup
    (if-let [{:keys [at low holds wants]} (proc/memory-floor-blocker cgroup)]
      (if (and (= at cgroup) (zero? low))
        "NOT effective — the installed core unit asks for no memory.low (bb nido:core:upgrade renders MemoryLow=8G)"
        (str "NOT effective — the core holds " (gib holds) " of the " (gib wants) " it asks for now; "
             at (if (zero? low) " grants no memory.low" (str " grants only " (gib low) " to share"))
             " (the one-time drop-ins in CLAUDE.md, \"The core's memory floor\")"))
      "effective (MemoryLow=8G)")))

(defn- readings-line
  "What the readings' engine last said of itself (`<home>/core/derivation.edn`, written by
   `nido.core.derivation`), for the core running as `pid`."
  [home pid]
  (let [f (fs/path home "core" "derivation.edn")
        {:keys [at state position lag caught-up-s step-ms commit-ms heap-after-collection-mb resident evicted
                store-bytes halts failure making? undeclared parses-not-kept followers-wrong] :as s}
        (try (when (fs/exists? f) (edn/read-string (slurp (str f)))) (catch Exception _ nil))
        times (fn [{:keys [p50-ms p99-ms]}] (if p99-ms (str p50-ms "/" p99-ms " ms") "none"))]
    (cond
      (nil? s)                      "never started here"
      (and pid (not= pid (:pid s))) "not started since the core did"
      :else
      (str (name state) " at " (or position 0) ", " lag " behind"
           (when making? (str " · making the board's data, " (min 99 (quot (* 100 (or position 0)) (max 1 (+ (or position 0) (or lag 0))))) "% done"))
           (when caught-up-s (str " · caught up in " caught-up-s " s"))
           " · step " (times step-ms) " · commit " (times commit-ms) " (p50/p99)"
           " · heap " (or heap-after-collection-mb "?") " MB · " (or resident 0) " streams in memory, "
           (or evicted 0) " away · store " (gib (or store-bytes 0))
           (when halts (str " · halted " halts "x for memory"))
           (when undeclared (str " · entries read by relations not declared to: " (pr-str undeclared)))
           (when parses-not-kept (str " · " parses-not-kept " parsed entries not kept on disk, their file being locked"))
           (when followers-wrong
             (str " · rows a screen held were wrong and sent again " (:n followers-wrong) "x, last of "
                  (:rel followers-wrong) ": " (:why followers-wrong)))
           (when failure (str " · last failure " (:in-a-row failure) " in a row: " (:why failure)))
           " · said " (quot (- (System/currentTimeMillis) at) 1000) " s ago"))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} status
  "Which release the core runs — and the release tag it records, or that it records none — and
   whether it answers on its socket; and the release each of the three services runs: the core's
   and the intake host's, `current`, and the dashboard's, its own link `dashboard` — saying so
   plainly when the dashboard runs another release than the core. Then what the readings' engine
   inside the core last said of itself."
  [& _]
  (let [ps (release/paths)
        rel (try (edn/read-string (slurp (:release-file ps))) (catch Exception _ nil))]
    (let [cur  (some-> (release/current-release ps) fs/file-name str)
          dash (some-> (release/dashboard-release ps) fs/file-name str)]
      (println "current: " (or cur "none"))
      (println "core:    " (or cur "none"))
      (println "intake:  " (or cur "none"))
      (println "dashboard:" (or dash "none")
               (if (= cur dash)
                 "(the core's release)"
                 (str "— NOT the core's release: a Surface-only landing moved the dashboard alone;"
                      " the next core upgrade puts all three on one release"))))
    (println "running: " (or (:rev rel) "unknown") (when-let [pid (:pid rel)] (str "(pid " pid ")")))
    ;; the tag the RUNNING release records — the one release.edn names — not current's, which an
    ;; upgrade in flight or one that could not be restored may have moved past it
    (println "tag:     " (let [dir (some->> (:rev rel) str not-empty (fs/path (:releases ps)) str)]
                           (cond
                             (nil? dir)            "unknown — no running release is recorded"
                             (not (fs/exists? dir)) (str "unknown — the running release " (:rev rel) " is not installed")
                             :else (or (release/release-tag dir) "none — the release records no release tag"))))
    (println "serving: " (if (release/serving? ps 2000) "yes" "NO"))
    (println "reads:   " (if (read-model-answers?) "yes" "NO"))
    (println "readings:" (readings-line (:home ps) (:pid rel)))
    (when-let [line (some-> (:rev rel) str not-empty (->> (fs/path (:releases ps)) str) (sqlite/line (:pid rel)))]
      (println "sqlite:  " line))
    (println "service: " (pr-str (service! supervisor/status)))
    (when-let [line (memory-floor-line (proc/unit-cgroup (str (:unit (clutch/service-name :core)) ".service")))]
      (println "floor:   " line))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} start [& _] (prn (service! supervisor/start!)))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} stop [& _] (prn (service! supervisor/stop!)))
