(ns nido.coordinator.daemon.launchctl
  "macOS LaunchAgent plist for the nido coordinator — the macOS half daemon-supervisor composes,
   and called by it alone. Pure rendering plus thin shell wrappers around launchctl. No nio2
   watchers, no state."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.launch :as launch]))

(def ^:private launchctl-ms
  "The deadline of one launchctl call (print, bootstrap, bootout, kickstart) or `id -u`."
  120000)

(defn ^{:malli/schema [:=> [:cat] :Path]}
  launch-agents-dir
  "~/Library/LaunchAgents. Wrapped so tests can redirect to a tempdir."
  []
  (str (fs/path (System/getProperty "user.home") "Library" "LaunchAgents")))

(def ^:dynamic *label*
  "The LaunchAgent label of the service these functions act on; the coordinator's unless bound
   (`nido.coordinator.daemon.supervisor/with-service`)."
  "dev.nido.coordinator")

(defn ^{:malli/schema [:=> [:cat] :string]}
  label
  "LaunchAgent service label (used in plist + launchctl targets)."
  []
  *label*)

(defn ^{:malli/schema [:=> [:cat] :Path]}
  plist-path
  "Absolute path to ~/Library/LaunchAgents/dev.nido.coordinator.plist."
  []
  (str (fs/path (launch-agents-dir) (str (label) ".plist"))))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  installed?
  "True iff the LaunchAgent plist exists on disk."
  []
  (fs/exists? (plist-path)))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  write-plist!
  "Write the plist contents to ~/Library/LaunchAgents/dev.nido.coordinator.plist.
   Creates the parent directory if missing. Overwrites any existing file."
  [contents]
  (let [p (plist-path)]
    (fs/create-dirs (fs/parent p))
    (spit p contents)))

(defn ^{:malli/schema [:=> [:cat] :any]}
  remove-plist!
  "Delete the plist file if it exists. No-op when absent."
  []
  (when (installed?)
    (fs/delete (plist-path))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  working-directory
  "The checkout the installed plist runs the daemon from — its WorkingDirectory — or nil when no
   plist is installed."
  []
  (when (installed?)
    (some->> (slurp (plist-path))
             (re-find #"<key>WorkingDirectory</key>\s*<string>([^<]+)</string>")
             second)))

(defn ^{:malli/schema [:=> [:cat] :string]}
  current-uid
  "Resolve the current numeric user id via `id -u`. Read at call time."
  []
  (-> (launch/sh! {:timeout-ms 30000} "id" "-u") :out str/trim))

(defn ^{:malli/schema [:=> [:cat] :string]}
  target
  "Service target for launchctl subcommands: gui/<uid>/<label>."
  []
  (str "gui/" (current-uid) "/" (label)))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  sh!
  "Thin wrapper over `launch/sh!` that returns {:exit :out :err}.
   Wrapped so tests can stub launchctl invocations."
  [args]
  (launch/sh! {:timeout-ms launchctl-ms} args))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  loaded?
  "True iff `launchctl print <target>` reports the service as loaded
   (exit 0). Any non-zero exit is treated as 'not loaded'."
  []
  (zero? (:exit (sh! ["launchctl" "print" (target)]))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  bootstrap!
  "Load the plist into the user's launchd domain. RunAtLoad=true in the plist
   means the daemon also starts now. Returns the sh! result."
  []
  (sh! ["launchctl" "bootstrap" (str "gui/" (current-uid)) (plist-path)]))

(def ^:dynamic *unload-wait-ms*
  "How long bootout! waits for launchd to let go of the label once the bootout succeeded."
  30000)

(defn ^{:malli/schema [:=> [:cat] :map]}
  bootout!
  "Unload the service (kills the running daemon and stops respawn), and once launchctl answers
   the bootout succeeded, wait — up to *unload-wait-ms* — until launchd no longer has the label
   loaded. launchctl returns before a daemon slow to exit is gone, and a bootstrap of the same
   label meanwhile fails with \"Bootstrap failed: 5: Input/output error\": the reinstall an upgrade
   runs right after its bootout. Returns the bootout's sh! result."
  []
  (let [r (sh! ["launchctl" "bootout" (target)])]
    (when (zero? (:exit r))
      (let [deadline (+ (System/currentTimeMillis) *unload-wait-ms*)]
        (while (and (loaded?) (< (System/currentTimeMillis) deadline))
          (Thread/sleep 100))))
    r))

(defn ^{:malli/schema [:=> [:cat] :map]}
  kickstart!
  "Send SIGTERM to the running daemon and immediately start a fresh instance.
   Used by `bb nido:coordinator:restart`. Returns the sh! result."
  []
  (sh! ["launchctl" "kickstart" "-k" (target)]))

(defn- xml-escape
  "`s` as the text of a plist <string>: the three characters XML reads as markup written as
   entities, so a PATH naming /opt/A&B/bin reaches launchd as that directory."
  [s]
  (some-> s (str/escape {\& "&amp;" \< "&lt;" \> "&gt;"})))

(defn- xml-unescape
  "The text a plist <string> holds, its entity and character references decoded in one pass, as an
   XML reader decodes them: what one reference decodes to is never read as another."
  [s]
  (str/replace s #"&(#[xX][0-9a-fA-F]+|#[0-9]+|lt|gt|amp|quot|apos);"
               (fn [[whole ref]]
                 (case ref
                   "lt" "<" "gt" ">" "amp" "&" "quot" "\"" "apos" "'"
                   (try (String. (Character/toChars
                                  (if (#{\x \X} (get ref 1))
                                    (Integer/parseInt (subs ref 2) 16)
                                    (Integer/parseInt (subs ref 1)))))
                        (catch Exception _ whole))))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  plist-path-env
  "The PATH plist `text` gives its service, or nil when it sets none: the directories launchd
   hands it, entities decoded, read whole — never trimmed, as a
   directory may end in whitespace."
  [text]
  (some->> text (re-find #"<key>PATH</key>\s*<string>([^<]*)</string>") second xml-unescape not-empty))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  render-plist
  "Render the LaunchAgent plist XML for the coordinator.

   Inputs (all absolute paths / values that the plist will contain verbatim):
   - :bb-path   — absolute path to the bb binary
   - :nido-dir  — absolute path to the nido checkout (becomes WorkingDirectory)
   - :log-path  — absolute path for StandardOutPath + StandardErrorPath
   - :path-env  — PATH value injected into the daemon's environment
   - :nido-home — optional; set as the daemon's NIDO_HOME when present
   - :nido-machine — optional; set as the daemon's NIDO_MACHINE when present, the machine
     directory that registers :nido-home

   ProcessType Interactive, because the daemon serves the dashboard a person is
   waiting on. Left unset, launchd applies its light resource limits — throttled
   CPU and I/O — and on a loaded machine (load 23 on 14 cores) the same page
   rendered in 0.3s standalone took 1.2–1.4s from the daemon."
  [{:keys [bb-path nido-dir log-path path-env nido-home nido-machine argv]}]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
       "<plist version=\"1.0\">\n"
       "<dict>\n"
       "    <key>Label</key>\n"
       "    <string>" (xml-escape (label)) "</string>\n"
       "    <key>ProgramArguments</key>\n"
       "    <array>\n"
       (apply str (for [a (or argv [bb-path "nido:coordinator:run"])]
                    (str "        <string>" (xml-escape a) "</string>\n")))
       "    </array>\n"
       "    <key>WorkingDirectory</key>\n"
       "    <string>" (xml-escape nido-dir) "</string>\n"
       "    <key>RunAtLoad</key>\n"
       "    <true/>\n"
       "    <key>KeepAlive</key>\n"
       "    <true/>\n"
       "    <key>ProcessType</key>\n"
       "    <string>Interactive</string>\n"
       "    <key>ThrottleInterval</key>\n"
       "    <integer>10</integer>\n"
       "    <key>StandardOutPath</key>\n"
       "    <string>" (xml-escape log-path) "</string>\n"
       "    <key>StandardErrorPath</key>\n"
       "    <string>" (xml-escape log-path) "</string>\n"
       "    <key>EnvironmentVariables</key>\n"
       "    <dict>\n"
       "        <key>PATH</key>\n"
       "        <string>" (xml-escape path-env) "</string>\n"
       (when nido-home
         (str "        <key>NIDO_HOME</key>\n"
              "        <string>" (xml-escape nido-home) "</string>\n"))
       (when nido-machine
         (str "        <key>NIDO_MACHINE</key>\n"
              "        <string>" (xml-escape nido-machine) "</string>\n"))
       "    </dict>\n"
       "</dict>\n"
       "</plist>\n"))
