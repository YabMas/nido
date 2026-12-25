(ns nido.coordinator.daemon.systemd
  "systemd --user unit for the nido coordinator — the Linux half daemon-supervisor composes, as
   launchctl is the macOS half. Pure rendering plus thin wrappers around `systemctl --user`.

   The unit is enabled under default.target, so with the user's lingering on (provisioned with
   the host) the daemon starts at boot without a login, and Restart=always brings it back after
   it exits — which is how a landing's owed restart is paid."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.launch :as launch]))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  unit-dir
  "~/.config/systemd/user. Wrapped so tests can redirect to a tempdir."
  []
  (str (fs/path (System/getProperty "user.home") ".config" "systemd" "user")))

(def ^:dynamic *unit*
  "The unit these functions act on, without its suffix; the coordinator's unless bound
   (`nido.coordinator.daemon.supervisor/with-service`)."
  "nido-coordinator")

(defn ^{:malli/schema [:=> [:cat] :string]}
  unit-name
  "The unit's name, as systemctl addresses it."
  []
  (str *unit* ".service"))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  unit-path
  "Absolute path of the unit file."
  []
  (str (fs/path (unit-dir) (unit-name))))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  installed?
  "True iff the unit file exists on disk."
  []
  (fs/exists? (unit-path)))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  write-unit!
  "Write the unit file, creating its directory. Overwrites any existing file."
  [contents]
  (let [path (unit-path)]
    (fs/create-dirs (fs/parent path))
    (spit path contents)))

(defn ^{:malli/schema [:=> [:cat] :any]}
  remove-unit!
  "Delete the unit file if it exists. No-op when absent."
  []
  (when (installed?) (fs/delete (unit-path))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  working-directory
  "The checkout the installed unit runs the daemon from, or nil when no unit is installed."
  []
  (when (installed?)
    (some->> (slurp (unit-path)) (re-find #"(?m)^WorkingDirectory=(.+)$") second str/trim)))

(defn- unescape
  "The characters the escape at the head of `cs` (the characters after a backslash) stands for, and
   the characters after it, as systemd decodes a C-style escape: `\\n`, `\\t`, `\\s`, `\\xHH`,
   `\\NNN` (octal), `\\uXXXX`, `\\UXXXXXXXX` and the rest. Any other character after a backslash
   is taken as it is."
  [cs]
  (let [c (first cs)
        code (fn [n radix]
               (let [ds (take n (rest cs))]
                 (when (= n (count ds))
                   (try [(String. (Character/toChars (Integer/parseInt (apply str ds) radix)))
                         (drop (inc n) cs)]
                        (catch Exception _ nil)))))
        simple {\a "\u0007" \b "\b" \f "\f" \n "\n" \r "\r" \t "\t" \v "\u000b" \s " "}]
    (or (when-let [r (simple c)] [r (rest cs)])
        (case c
          \x (code 2 16)
          \u (code 4 16)
          \U (code 8 16)
          nil)
        (when (and c (<= (int \0) (int c) (int \7)))
          (let [ds (take 3 cs)]
            (when (and (= 3 (count ds)) (every? #(<= (int \0) (int %) (int \7)) ds))
              [(String. (Character/toChars (Integer/parseInt (apply str ds) 8))) (drop 3 cs)])))
        [(str c) (rest cs)])))

(defn- words
  "The words of an Environment= value as systemd splits them: separated by whitespace, each
   unquoted — a double- or single-quoted stretch keeps its whitespace — and a backslash outside
   single quotes starting a C-style escape, decoded by `unescape`."
  [s]
  (loop [cs (seq s) word nil quote nil out []]
    (if-let [c (first cs)]
      (cond
        (and (= c \\) (not= quote \') (next cs))
        (let [[decoded more] (unescape (next cs))] (recur (seq more) (str word decoded) quote out))
        quote (if (= c quote) (recur (next cs) (str word) nil out) (recur (next cs) (str word c) quote out))
        (#{\" \'} c) (recur (next cs) (str word) c out)
        (#{\space \tab \newline \return} c) (recur (next cs) nil nil (cond-> out word (conj word)))
        :else (recur (next cs) (str word c) nil out))
      (cond-> out word (conj word)))))

(defn- quoted
  "`assignment` as one double-quoted word of an Environment= line, which `words` reads back whole:
   a PATH naming a directory with a space in it would otherwise be split there, and one with a `%`
   in it read as a specifier, so `%` is written `%%`, which systemd resolves to `%`. A control
   character — a newline above all, which would end the line — is written as a `\\xHH` escape."
  [assignment]
  (str "\"" (-> assignment
                (str/replace #"[\\\"]" #(str "\\" %))
                (str/replace #"[\x00-\x1f\x7f]" #(format "\\x%02x" (int (first %))))
                (str/replace "%" "%%")) "\""))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  path-env-of
  "The PATH unit file `text` gives its service, or nil when it sets none: of every Environment=
   assignment, quoted or not, the last to set PATH — a later one overrides an earlier one, as
   systemd reads them, and an empty Environment= clears what came before it; a `%%` read as the
   `%` systemd resolves it to. A line ends at a newline alone. Read whole, never trimmed: a directory may end in whitespace."
  [text]
  (some-> (reduce (fn [path [_ v]]
                    (if (str/blank? v)
                      nil
                      (reduce (fn [p w] (if (str/starts-with? w "PATH=") (str/replace (subs w 5) "%%" "%") p))
                              path (words v))))
                  nil
                  (re-seq #"(?md)^[ \t]*Environment[ \t]*=([^\n]*)" (or text "")))
          not-empty))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  sh!
  "`launch/sh!` of `args` under the deadline of a systemctl start/stop/daemon-reload, returning
   {:exit :out :err}. Wrapped so tests can stub systemctl."
  [args]
  (launch/sh! {:timeout-ms 120000} args))

(defn- systemctl! [& args]
  (sh! (into ["systemctl" "--user"] args)))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  active?
  "True iff systemd reports the unit active (running, or starting)."
  []
  (zero? (:exit (systemctl! "is-active" "--quiet" (unit-name)))))

(defn ^{:malli/schema [:=> [:cat] :map]}
  daemon-reload!
  "Make systemd re-read unit files after one was written or removed."
  []
  (systemctl! "daemon-reload"))

(defn ^{:malli/schema [:=> [:cat] :map]}
  enable!
  "Enable the unit at boot and (re)start it now."
  []
  (let [r (systemctl! "enable" (unit-name))]
    (if (zero? (:exit r)) (systemctl! "restart" (unit-name)) r)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  disable!
  "Stop the unit and disable it at boot."
  []
  (systemctl! "disable" "--now" (unit-name)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  start!
  "Start the installed unit."
  []
  (systemctl! "start" (unit-name)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  stop!
  "Stop the unit, leaving it installed and enabled at boot."
  []
  (systemctl! "stop" (unit-name)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  restart!
  "Stop the running daemon, if any, and start a fresh one."
  []
  (systemctl! "restart" (unit-name)))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  render-unit
  "The unit file for the coordinator, from the same inputs as the LaunchAgent plist:
   :bb-path, :nido-dir (WorkingDirectory), :log-path (stdout and stderr, appended) and
   :path-env (the daemon's PATH), and optionally :nido-home, set as the daemon's NIDO_HOME,
   :nido-machine, set as its NIDO_MACHINE — the machine directory that registers that home — and
   :kill-mode, the unit's KillMode — systemd's default, control-group, kills every process the
   service started when it stops, including those that left its session to outlive it — and the
   memory settings: :oom-policy (OOMPolicy — systemd's default, stop, stops the whole unit when
   the kernel OOM-kills any process in it), :oom-score-adjust and :memory-low.

   RestartSec=10 matches launchd's ThrottleInterval, so a daemon that dies at once on start is
   retried every ten seconds rather than spun."
  [{:keys [bb-path nido-dir log-path path-env nido-home nido-machine kill-mode oom-policy
           oom-score-adjust memory-low argv description]}]
  (str "[Unit]\n"
       "Description=" (or description "nido coordinator") "\n"
       "After=network-online.target\n"
       "Wants=network-online.target\n"
       "\n"
       "[Service]\n"
       "Type=simple\n"
       "ExecStart=" (str/join " " (or argv [bb-path "nido:coordinator:run"])) "\n"
       "WorkingDirectory=" nido-dir "\n"
       "Environment=" (quoted (str "PATH=" path-env)) "\n"
       (when nido-home (str "Environment=NIDO_HOME=" nido-home "\n"))
       (when nido-machine (str "Environment=NIDO_MACHINE=" nido-machine "\n"))
       "Restart=always\n"
       "RestartSec=10\n"
       (when kill-mode (str "KillMode=" kill-mode "\n"))
       (when oom-policy (str "OOMPolicy=" oom-policy "\n"))
       (when oom-score-adjust (str "OOMScoreAdjust=" oom-score-adjust "\n"))
       (when memory-low (str "MemoryLow=" memory-low "\n"))
       "StandardOutput=append:" log-path "\n"
       "StandardError=append:" log-path "\n"
       "\n"
       "[Install]\n"
       "WantedBy=default.target\n"))
