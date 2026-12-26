(ns tasks.nido-desk
  "Bb task entry points for the desk: the person's machine as nido's boundary."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.desk :as desk]
   [nido.platform.task-args :as task-args]
   [nido.session.state :as state]))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run-cmd
  "On the person's machine: hold the desk's connection to nido's host and
   perform what it asks for here."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        host     (some-> (:host opts) str)
        ctr      (some-> (:container opts) str)]
    (when-not (or host ctr)
      (binding [*out* *err*]
        (println "usage: bb nido:desk :host <ssh-host> [:remote-dir ~/Code/nido] [:remote-clutch <name> [:remote-machine <dir>]] [:dashboard-port 8800] [:local-port <port>]")
        (println "       bb nido:desk :container nido-<clutch>-cli   (a clutch in nido's runtime on this machine)")
        (println "       bb nido:desk :host <ssh-host> :container nido-<clutch>-cli :dashboard-port <p>   (one in that host's runtime)")
        (println "       either with :dry-run true to perform nothing and say what it would"))
      (System/exit 2))
    (desk/run! (cond-> {:host host}
                 ctr                    (assoc :container ctr)
                 (= "true" (str (:dry-run opts))) (assoc :dry-run true)
                 (:remote-dir opts)     (assoc :remote-dir (str (:remote-dir opts)))
                 (:remote-clutch opts)  (assoc :remote-clutch (name (:remote-clutch opts)))
                 (:remote-machine opts) (assoc :remote-machine (str (:remote-machine opts)))
                 (:dashboard-port opts) (assoc :dashboard-port (parse-long (str (:dashboard-port opts))))
                 (:local-port opts)     (assoc :local-port (parse-long (str (:local-port opts))))))))

(defn- live-app-ports
  "The app port of every session up on this host: what a person opens a
   session's localhost URL at."
  []
  (into #{} (comp (filter state/session-live?) (keep :app-port) (filter pos-int?))
        (vals (state/read-registry))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  stream-cmd
  "On nido's host, under a desk's ssh connection: print the effects requested
   from now on, one per line, and announce the app port of every session up
   here so the desk forwards it — a session's localhost URL then opens on the
   person's machine. Refused, exiting 1, when this process acts for no clutch — on a machine with
   clutches, a desk that names none."
  [& _]
  ;; A stream acting for no clutch would read no effects file and serve nothing, forever and
  ;; silently: refuse instead, on stderr, which the desk logs, and exit non-zero.
  (let [[tag v] (clutch/current)]
    (when (= :refused tag)
      (binding [*out* *err*]
        (println (str "desk stream REFUSED · " (:why v)
                      " A desk names its clutch: bb nido:desk :host <h> :remote-clutch <name>.")))
      (System/exit 1)))
  (desk/stream! {:ports live-app-ports}))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  person-cmd
  "Declare where the person sits relative to this host: :here or :elsewhere."
  [& args]
  (let [where (some-> (first args) str (subs 1) keyword)]
    (if (#{:here :elsewhere} where)
      (do (desk/set-person! where)
          (println (str "desk: the person is " (name where)
                        (when (= :elsewhere where) " — effects are recorded for their desk"))))
      (do (binding [*out* *err*] (println "usage: bb nido:desk:person :here|:elsewhere"))
          (System/exit 2)))))

(defn- usage-fail! [& lines]
  (binding [*out* *err*] (run! println lines))
  (System/exit 2))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:maybe :string]]}
  real-bb
  "Of the `bb`s on PATH, `candidates` in PATH order, the first that is babashka itself rather than a
   version manager's shim (mise's or asdf's resolves to its manager): a LaunchAgent runs with
   none of the shell's activation, where a shim may answer a different bb, or none."
  [candidates]
  (first (filter #(= "bb" (str (fs/file-name (fs/real-path %)))) candidates)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  install-cmd
  "On the person's Mac: write the LaunchAgent that keeps the desk of clutch <c> in nido's runtime
   running — dev.nido.desk.<c>, running `bb nido:desk :container nido-<c>-cli` from the nido checkout
   this runs in (or :checkout), on this machine's runtime or, with :host, on that ssh host's — and
   print the commands that load it and the checks that it took. It loads nothing itself."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        c        (some-> (:clutch opts) name)
        host     (some-> (:host opts) str)
        dport    (some-> (:dashboard-port opts) str parse-long)
        ;; `nido ui:open` prints an address on the port the runtime publishes, not on this one, and a
        ;; browser keeps the key per origin: read under another port, that address needs it put in
        lport    (some-> (:local-port opts) str parse-long)
        home     (str (fs/home))
        dir      (str (or (:dir opts) (fs/path home "Library" "LaunchAgents")))
        checkout (str (fs/absolutize (or (some-> (:checkout opts) str) (fs/cwd))))
        bb       (real-bb (map str (fs/which-all "bb")))
        docker   (some-> (fs/which (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker")) str)]
    (when (= "1" (System/getenv "NIDO_RUNTIME"))
      (usage-fail! "desk:install REFUSED · the desk runs on the person's Mac, not in nido's runtime: run it there, from a checkout of nido."))
    (when-not (and c (re-matches #"[a-z][a-z0-9-]{0,30}" c))
      (usage-fail! "usage: bb nido:desk:install :clutch <c> [:host <ssh-host> :dashboard-port <p> [:local-port <p>]] [:checkout <nido checkout>] [:dir <LaunchAgents dir>]"
                   "       :host for a clutch in another machine's runtime; :dashboard-port is the port that runtime publishes its dashboard on."))
    (when (and host (not dport))
      (usage-fail! "desk:install REFUSED · a desk of another machine's runtime forwards its dashboard: name :dashboard-port <p>."))
    (when-not (some-> (fs/path checkout "bb.edn") (#(when (fs/exists? %) (slurp (str %)))) (str/includes? "nido:desk"))
      (usage-fail! (str "desk:install REFUSED · " checkout " is no checkout of nido (no bb.edn with nido:desk): run it from one, or name it with :checkout.")))
    (when-not bb (usage-fail! "desk:install REFUSED · no bb on PATH but a version manager's shim: the desk runs under babashka, which a LaunchAgent reaches by its own path."))
    (when-not (or host docker) (usage-fail! "desk:install REFUSED · no docker on PATH: a desk of this machine's runtime reads it over docker exec."))
    (let [path (str/join ":" (distinct (concat (keep #(some-> % fs/parent str) [bb docker])
                                               ["/opt/homebrew/bin" "/usr/local/bin" "/usr/bin" "/bin" "/usr/sbin" "/sbin"])))
          log  (str (fs/path home "Library" "Logs" (str "nido-desk-" c ".log")))
          {:keys [plist label kept]}
          (desk/write-launch-agent! dir {:clutch c :host host :dashboard-port dport :local-port lport :bb bb
                                         :checkout checkout :path path :home home :log log})]
      (println (str "Wrote " plist " — the desk of clutch " c ", reading nido-" c "-cli"
                    (if host (str " on " host ", its dashboard on http://localhost:" (or lport dport)) " on this machine's runtime") "."))
      (when kept
        (println (str "The plist it replaced is kept at " kept " — to put that desk back, move it over " plist " and load it as below.")))
      (println "Load it (nothing here touches launchd):")
      (println (str "  launchctl bootout gui/$(id -u)/" label " 2>/dev/null; launchctl bootstrap gui/$(id -u) " plist))
      (println "Check it took:")
      (println (str "  launchctl print gui/$(id -u)/" label " | grep 'state = running'"))
      (println (str "  tail -n1 " log "   # [desk] reading the effects of nido-" c "-cli (or a `performed` line after it): connected")))))
