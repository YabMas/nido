(ns tasks.nido-core
  "`bb nido:core:*` — the core daemon's supervised service and its releases.

     bb nido:core:install            install this checkout as a release and the supervised service
     bb nido:core:upgrade            make this checkout's code the running release, or restore the last
     bb nido:core:status             which release runs, and whether it answers
     bb nido:core:start / stop       the supervised service

   The service runs `clojure -M -m nido.core.release run <nido-dir>` in the nido home's
   `core/current`, so an upgrade only moves that link and restarts it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.coordinator.daemon.supervisor :as supervisor]
            [nido.core.release :as release]
            [nido.platform.process :as proc]))

(defn- nido-dir [] (str (fs/canonicalize (System/getProperty "user.dir"))))

(defn ^{:malli/schema [:=> [:cat :string] :string]} release-name
  "The name a release of checkout `dir` is installed under: its working-copy commit, and the time,
   so the same commit installed twice is told apart."
  [dir]
  (let [commit (try (str/trim (:out (p/sh {:dir dir} "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id.short(12)")))
                    (catch Exception _ ""))
        stamp (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss")
                       (java.time.LocalDateTime/now))]
    (str stamp (when (seq commit) (str "-" commit)))))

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
    {:bb-path (str (fs/which "bb")) :nido-dir (:current ps)
     :log-path (str (:core ps) "/core.log") :path-env (System/getenv "PATH")
     :nido-home (System/getenv "NIDO_HOME")
     :description "nido core" :kill-mode "process"
     :oom-policy "continue" :oom-score-adjust 100 :memory-low "8G"
     ;; Capped heap, and idle G1 hands committed memory back: uncapped, the default (¼ of RAM)
     ;; let bursts of large replies keep 8G committed with 2G live.
     :argv [clj "-J--enable-native-access=ALL-UNNAMED" "-J-Xmx4g" "-J-XX:G1PeriodicGCInterval=60000"
            "-M" "-m" "nido.core.release" "run" dir]}))

(defn ^{:malli/schema [:=> [:cat :keyword :string] :map]} bb-service-spec
  "The supervised service of bb process `k` — :intake, the intake host, or :dashboard — run from the
   nido checkout `dir`, which they read at start. Like the core's, it outlives a child's OOM kill."
  [k dir]
  (let [bb (str (fs/which "bb"))]
    {:bb-path bb :nido-dir dir :log-path (str (:core (release/paths)) "/" (name k) ".log")
     :path-env (System/getenv "PATH") :nido-home (System/getenv "NIDO_HOME")
     :description (str "nido " (name k)) :oom-policy "continue"
     :argv [bb "--config" (str dir "/bb.edn") (case k :intake "nido:intake:run" :dashboard "nido:ui")]}))

(defn- service! [verb] (supervisor/with-service :core verb))

(defn- restart-bb-services!
  "Restart the intake host and the dashboard from checkout `dir`, which they read only at start —
   each unit written as it renders now and the manager reloaded first, so an installed unit never
   lags the checkout that last upgraded it."
  [dir]
  (doseq [k [:intake :dashboard]]
    (let [r (supervisor/with-service k #(supervisor/install! (bb-service-spec k dir)))]
      (println (str "  " (name k) ": " (if (:ok? r) "restarted" (str "NOT restarted — " (:err r))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} install
  "Install this checkout as a release, point `current` at it, and install and start the core's
   supervised service; once it serves, the intake host's and the dashboard's, run from this
   checkout."
  [& _]
  (let [ps (release/paths) dir (nido-dir) rev (release-name dir)
        rdir (release/install-release! ps dir rev)]
    (fs/create-dirs (:core ps))
    (fs/delete-if-exists (:current ps))
    (fs/create-sym-link (:current ps) rdir)
    (let [r (service! #(supervisor/install! (service-spec dir)))]
      (println (if (:ok? r) (str "core installed: release " rev) (str "core NOT installed — " (:err r))))
      (when (and (:ok? r) (release/serving? (assoc ps :rev rev) 180000))
        (println "core serving on" (:socket ps))
        (doseq [k [:intake :dashboard]]
          (let [r (supervisor/with-service k #(supervisor/install! (bb-service-spec k dir)))]
            (println (str (name k) (if (:ok? r) " installed" (str " NOT installed — " (:err r)))))))))))

(defn- rebuild! [release-dir]
  (let [r (p/sh {:dir release-dir} "clojure" "-M" "-m" "nido.core.release" "rebuild")]
    (when-not (zero? (:exit r)) (throw (ex-info (str "rebuild failed: " (:err r)) {:dir release-dir})))
    (println " " (str/trim (:out r)))))

(defn- upgrade-reached
  "Whether cgroup `cg` is where a live session's process can sit that the upgrade moves into a
   scope named for its owner: the core's unit, the bb services' units and a run's scope, which its
   stop or restarts reach, and a session-service or Postgres scope an older release placed with no
   owner in its name, which nothing reading the name could attribute (a cluster there goes
   unmeasured). The scopes are asked of `nido.platform.process/run-scope?` and
   `legacy-session-scope?`, which alone read a scope's name."
  [cg]
  (let [leaf (last (str/split (str cg) #"/"))]
    (or (contains? #{"nido-core.service" "nido-intake.service" "nido-dashboard.service"} leaf)
        (proc/run-scope? leaf)
        (proc/legacy-session-scope? leaf))))

(defn- descendants-of [pid]
  (if-let [ph (.orElse (java.lang.ProcessHandle/of pid) nil)]
    (mapv #(.pid ^java.lang.ProcessHandle %) (iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle ph))))
    []))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} adopt-live-sessions!
  "Try to move every process a live session claims (`nido.core.release/session-claims` of
   home `(:home ps)`), each with its descendants now, that sits where the upgrade reaches it
   (`upgrade-reached`) into a session scope of its own at rank 200 (`nido.platform.process/adopt!`),
   owned as the record claiming it names it.
   Answers one {:pid :cgroup :adopted [..] :failed [{:pid :why}]} per service it tried: a process it
   could not move stays where it was — in nido-core.service the start's sweep spares it, since its
   session still claims it; in a bb unit, that unit's restart ends it, as restarts did before; in
   an older release's unnamed scope, it stays unattributed until it next starts."
  [ps]
  (vec (for [[pid owner] (sort-by key (release/session-claims (:home ps)))
             :let [cg (proc/cgroup-of pid)]
             :when (and cg (upgrade-reached cg))]
         (let [tree (into [pid] (filter #(some-> (proc/cgroup-of %) upgrade-reached)) (descendants-of pid))]
           (assoc (proc/adopt! tree :session owner) :pid pid :cgroup cg)))))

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
          :when (re-find #"/nido-(intake|dashboard)\.service$" cgroup)
          {p :pid} failed
          :when (not (proc/process-alive? p))]
    (println (str "  ended by the restart of " (last (str/split cgroup #"/")) ": " p))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} upgrade
  "Make this checkout's code the running release through a gated restart; when it does not bind
   the socket, the previous release is restored and started. Exits 1 when it was restored. A live
   upgrade restarts the intake host and the dashboard onto the checkout. Every start writes the
   service's unit as it renders now and reloads the manager first. Before it stops the core it
   tries to adopt every live session's process out of the units and run scopes the stop and the
   restarts reach (`adopt-live-sessions!`), and names each process it could not, and each one a
   restart then ended."
  [& _]
  (let [dir (nido-dir) rev (release-name dir)
        ;; Before the stop: a live session's process the core, a bb service or a run started is
        ;; moved out of what the stop and the restarts reach, wherever the manager will move it.
        tried (adopt-live-sessions! (release/paths))
        _ (report-adoptions! tried)
        r (release/upgrade! {:from-dir dir :rev rev
                             :stop! #(service! supervisor/stop!)
                             :start! #(service! (fn [] (supervisor/install! (service-spec dir))))
                             :rebuild! rebuild!})]
    (if (:live r)
      (do (println "core upgraded: release" (:live r) "is live")
          (restart-bb-services! dir)
          (report-ended! tried))
      (do (println "core upgrade REFUSED —" (:why r) "— restored" (:restored r))
          (System/exit 1)))))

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

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} status
  "Which release the core runs, and whether it answers on its socket."
  [& _]
  (let [ps (release/paths)
        rel (try (edn/read-string (slurp (:release-file ps))) (catch Exception _ nil))]
    (println "current: " (or (some-> (release/current-release ps) fs/file-name) "none"))
    (println "running: " (or (:rev rel) "unknown") (when-let [pid (:pid rel)] (str "(pid " pid ")")))
    (println "serving: " (if (release/serving? ps 2000) "yes" "NO"))
    (println "service: " (pr-str (service! supervisor/status)))
    (when-let [line (memory-floor-line (proc/unit-cgroup "nido-core.service"))]
      (println "floor:   " line))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} start [& _] (prn (service! supervisor/start!)))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} stop [& _] (prn (service! supervisor/stop!)))
