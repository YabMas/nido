(ns nido.platform.desk
  "The person's machine, as a boundary. Whatever decides a person-facing effect
   — open a terminal at a directory running a command, open a URL, post a
   notification — asks for it with `request!` and never performs it itself.

   Where the person is, relative to nido's host, is this module's secret:

     here       the default. `request!` performs the effect in place, through
                nido.platform.desktop, exactly as nido always has.
     elsewhere  declared by `<nido-home>/desk/desk.edn` holding
                {:person :elsewhere}, and always so in nido's runtime, where
                nothing can reach the person's screen. `request!` records the
                effect in `<nido-home>/desk/effects.edn`, and a desk on the
                person's machine (`run!`) reads the records — through `stream!`
                on nido's host, over ssh, or in the clutch's cli container, over
                `docker exec` — and performs them there.

   The desk reads no file of nido's host itself: everything it performs arrives
   as a line `stream!` printed. A line becomes an effect only by parsing as one
   (`parse`); anything else is dropped and logged."
  (:refer-clojure :exclude [run!])
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.java.io :as jio]
   [clojure.string :as str]
   [malli.core :as m]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.desktop :as desktop]
   [nido.platform.enclosure.container :as container]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]))

(def ^:private http-url #"(?i)^https?://\S+$")

(def ^:private effect-schema
  (m/schema
   [:multi {:dispatch :kind}
    [:terminal [:map {:closed true}
                [:kind [:= :terminal]]
                [:dir [:and :string [:fn #(str/starts-with? % "/")]]]
                [:command {:optional true} [:maybe :string]]
                [:title {:optional true} [:maybe :string]]
                [:session {:optional true} [:maybe [:map {:closed true} [:project :string] [:name :string]]]]]]
    [:url [:map {:closed true}
           [:kind [:= :url]]
           [:url [:and :string [:re http-url]]]]]
    [:notify [:map {:closed true}
              [:kind [:= :notify]]
              [:message :string]
              [:title {:optional true} [:maybe :string]]
              [:subtitle {:optional true} [:maybe :string]]
              [:sound {:optional true} [:maybe :string]]]]]))

(def ^:private kept
  "How many records the effects file keeps. A desk reads within a second of a
   record landing; the tail is only for a desk reconnecting mid-burst."
  200)

(defn- desk-dir [] (str (fs/path (core/nido-root) "desk")))
(defn- effects-file [] (str (fs/path (desk-dir) "effects.edn")))
(defn- config-file [] (str (fs/path (desk-dir) "desk.edn")))

(defn- log! [& parts]
  (binding [*out* *err*] (println (apply str "[desk] " parts))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :Effect]]}
  parse
  "`x` as an Effect, or nil when it is not one. The only door from an untrusted
   value — a line read off the wire, a caller's map — to something performed."
  [x]
  (when (m/validate effect-schema x) x))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  person-elsewhere?
  "Whether the person sits at another machine than this one, as declared in
   this host's desk config — always in nido's runtime, a container no screen is
   attached to. Absent or unreadable config means they are here."
  []
  (or (container/runtime?)
      (= :elsewhere (:person (try (io/read-edn (config-file)) (catch Exception _ nil))))))

(defn ^{:malli/schema [:=> [:cat [:enum :here :elsewhere]] :any]}
  set-person!
  "Declare where the person sits relative to this host from now on: `:here`
   performs effects in place, `:elsewhere` records them for their desk."
  [where]
  (io/write-edn! (config-file) {:person where}))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  opens-terminals?
  "Whether a terminal effect will open a tab for the person: always when they
   are elsewhere (their desk opens it), and here only inside Warp, the one
   terminal whose URI scheme opens a tab in the current window."
  []
  (or (person-elsewhere?)
      (= "WarpTerminal" (System/getenv "TERM_PROGRAM"))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  perform!
  "Parse `effect` and carry it out on this machine; false when it does not
   parse or the machine refused it. Never throws."
  [effect]
  (if-let [e (parse effect)]
    (try
      (boolean
       (case (:kind e)
         :terminal (desktop/open-terminal! e)
         :url      (desktop/open-url! (:url e))
         :notify   (desktop/notify! (dissoc e :kind))))
      (catch Exception ex
        (log! "could not perform " (:kind e) ": " (ex-message ex))
        false))
    (do (log! "dropped a request that is not an Effect: " (pr-str effect))
        false)))

(defn- record!
  [e]
  (io/update-edn! (effects-file)
                  (fn [{:keys [next-seq effects] :or {next-seq 0}}]
                    {:next-seq (inc next-seq)
                     :effects  (->> (conj (vec effects) {:seq next-seq :at (core/now-iso) :effect e})
                                    (take-last kept)
                                    vec)})))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  request!
  "Ask for one effect. Performed in place when the person is at this host,
   recorded for their desk otherwise. A request that does not parse as an
   Effect is dropped and logged. Never throws: an effect is never worth failing
   its caller over."
  [effect]
  (try
    (cond
      (nil? (parse effect))  (log! "dropped a request that is not an Effect: " (pr-str effect))
      (person-elsewhere?)    (do (record! effect) true)
      :else                  (perform! effect))
    (catch Exception ex
      (log! "request failed: " (ex-message ex))
      nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe :int]] :map]}
  requests-since
  "The records after `cursor`, oldest first, as {:effects [{:seq :at :effect}]
   :cursor <next>}. A nil cursor reads nothing and answers where the log ends
   now — what a desk that just connected starts from, so it never performs
   what was asked before it was there. Throws (ex-data :refused :no-clutch) when this process acts
   for no clutch: an unreadable or absent file is an empty log, a home that cannot be named is not."
  [cursor]
  ;; The file is named outside the try: a process acting for no clutch has no effects file, and
  ;; must say so rather than read as a log nothing was ever recorded in.
  (let [f (effects-file)
        {:keys [next-seq effects] :or {next-seq 0}}
        (try (io/read-edn f) (catch Exception _ nil))]
    (if (nil? cursor)
      {:effects [] :cursor next-seq}
      {:effects (filterv #(>= (:seq %) cursor) effects)
       :cursor  next-seq})))

(defn- forward-line
  "The stream's own line announcing the ports the desk should forward now."
  [ports]
  (str ";; forward" (apply str (map #(str " " %) (sort ports)))))

(defn- read-forward-line
  "The port set a `forward-line` announces, or nil for any other line."
  [line]
  (when-let [[_ ps] (re-matches #";; forward((?: \d+)*)" (str/trim line))]
    (into #{} (map parse-long) (remove str/blank? (str/split ps #" ")))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  stream!
  "Run on nido's host, under the desk's ssh connection: print every effect
   recorded from now on, one EDN map per line, until stdout closes. Starts at
   the log's current end — what was asked while no desk listened is not
   replayed — and prints a heartbeat comment every 15s so a dead connection is
   noticed from either side.

   With `{:ports f}`, `f` answers the set of this host's loopback ports the
   person's browser should reach — a session's app, say, whose URL names
   localhost. It is asked every 5s, and the set announced as a `;; forward`
   line whenever it differs from the last one announced; a throw keeps the
   last set. Comment lines are the stream's own, so an older desk skips them."
  [& [{:keys [ports]}]]
  (loop [cursor    (:cursor (requests-since nil))
         beat      (System/currentTimeMillis)
         announced nil
         asked     0]
    (let [{:keys [effects cursor]} (requests-since cursor)
          now  (System/currentTimeMillis)
          ask? (and ports (>= (- now asked) 5000))
          want (if ask? (try (set (ports)) (catch Exception _ announced)) announced)]
      ;; A write to a closed connection throws; the desk is gone, so is this.
      (try
        (doseq [{:keys [effect]} effects]
          (println (pr-str effect)))
        (when (and want (not= want announced)) (println (forward-line want)))
        (when (>= (- now beat) 15000) (println ";; beat"))
        (flush)
        (catch java.io.IOException _ (System/exit 0)))
      (Thread/sleep 500)
      (recur cursor (if (>= (- now beat) 15000) now beat) want (if ask? now asked)))))

(defn- sh-quote [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- remote-env
  "The shell prefix that makes the host's desk stream act for its clutch `name`, registered in
   machine directory `machine` (the host's ~/.nido when nil): the home and the machine directory,
   both from platform-clutch's child-env of the one clutch, double-quoted so the host's shell
   expands $HOME."
  [name machine]
  (let [m (or machine "$HOME/.nido")]
    (apply str (for [[k v] (sort (clutch/child-env {:home (clutch/home-of m name) :machine m}))]
                 (str k "=\"" (str/replace v #"[\\\"`]" #(str "\\" %)) "\" ")))))

(def ^:private name-host
  "The shell prefix that makes the host's end of the connection say its own name first, as a comment
   line of the stream. The desk sends it, so a host on an older release says it too."
  "printf ';; host %s\\n' \"$(hostname)\"; ")

(defn- read-host-line
  "The name nido's host gave itself in `line`, or nil for any other line."
  [line]
  (some-> (re-matches #";; host (\S+)\s*" line) second))

(defn- told-apart
  "`host-name`, the name nido's host gave itself, where it tells that host from this machine, which
   calls itself `here`; nil where both go by it, or where this machine's own name is not known. Pure."
  [host-name here]
  (when (and here (not= host-name here)) host-name))

(defn- this-machine
  "The name this machine's shells answer `hostname` with, or nil when it cannot be read."
  []
  (let [r (launch/sh! {:timeout-ms 5000} "hostname")]
    (when (zero? (:exit r)) (not-empty (str/trim (str (:out r)))))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :string] :Effect] :Effect]}
  localize
  "`e` as the person's machine performs it when nido runs on `host`, a machine that calls itself
   `host-name` (nil when that is not known): a terminal effect
   becomes a local tab running `ssh -t host` into the requested
   directory and command, so the command runs on nido's host and never in a
   local shell. It runs under the host user's login shell, because the PATH a
   person's tools are on (~/.local/bin, runtime shims) is set up at login and a
   bare ssh command never sees it. Other kinds are performed as they are.

   The tab may open on nido's host after all: Warp opens a new tab from an
   ssh session on the remote host, and there `ssh host` fails — a host rarely
   reaches itself by the name the person's machine knows it by. So the command
   runs in the tab's own shell where `hostname` answers `host-name` there, and
   through ssh everywhere else: a directory of the same path on another machine
   says nothing about whose machine it is."
  [host host-name e]
  (if (= :terminal (:kind e))
    (let [dir    (sh-quote (:dir e))
          cmd    (:command e)
          remote (str "cd " dir " && " (if (str/blank? cmd) "exec $SHELL -l" cmd))
          ssh    (str "ssh -t " (sh-quote host) " "
                      (sh-quote (str "exec $SHELL -lc " (sh-quote remote))))]
      (cond-> {:kind    :terminal
               :dir     (str (fs/home))
               :command (if (str/blank? host-name)
                          ssh
                          (str "if [ \"$(hostname)\" = " (sh-quote host-name) " ]; then cd " dir
                               (when-not (str/blank? cmd) (str " && " cmd))
                               "; else " ssh "; fi"))}
        (:title e) (assoc :title (:title e))))
    e))

(defn- in-dir
  "The shell line that runs `cmd` in directory `dir`, or, with none, a login shell there — where `dir`
   is not there, saying so, one where it stands."
  [dir cmd]
  (str "cd " (sh-quote dir) (if (str/blank? cmd) "; exec bash -l" (str " && " cmd))))

(defn- remote-session-shell
  "The bash, run on the runtime's own machine, that opens a shell in session `project`/`name`'s
   container — what the host's `nido shell` does there: ask the clutch's cli container
   `container` which container, directory and user (`nido session:shell`), then exec into it, at
   `dir`, running `cmd` when one is given."
  [container project name dir cmd]
  (str "line=$(docker exec -i " (sh-quote container) " nido session:shell :project " (sh-quote project) " "
       (sh-quote name) " | tail -n1) || exit 1; "
       "IFS=$'\\t' read -r c d u <<<\"$line\"; "
       "[ -n \"$c\" ] && [ -n \"$d\" ] || { echo \"nido shell: $line\" >&2; exit 1; }; "
       "exec docker exec -it ${u:+-u \"$u\"} -w \"$d\" -e TERM=\"${TERM:-xterm-256color}\" \"$c\" "
       "bash -lc " (sh-quote (in-dir dir cmd))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string :Effect] :Effect]}
  localize-container
  "`e` as the person's machine performs it when nido runs in the runtime, its
   effects read from the clutch's cli container `container` — on this machine
   when `host` is nil, else on the runtime of ssh host `host`: a terminal effect
   for a session becomes a local tab running `nido shell :project <p> <session>`
   — the host's `nido`, a shell in the session's container, told the clutch `container`
   is of whichever one the person's shell names (NIDO_RUNTIME_CLUTCH) — in the requested
   directory, the runtime's, with its command run there when it has one; for a
   remote runtime the tab runs the same over `ssh -t host` (`remote-session-shell`),
   since this machine's `nido` reaches only its own runtime. A terminal effect
   that names no session becomes a tab running a shell in the cli container at
   that directory, over ssh too where the runtime is remote. Other kinds are
   performed as they are."
  [host container e]
  (if (= :terminal (:kind e))
    (let [cmd (:command e)
          {:keys [project name]} (:session e)
          cli (str "docker exec -it -w " (sh-quote (:dir e)) " " (sh-quote container) " "
                   (if (str/blank? cmd) "bash -l" (str "bash -lc " (sh-quote cmd))))
          ssh #(str "ssh -t " (sh-quote host) " " (sh-quote (str "bash -c " (sh-quote %))))]
      (cond-> {:kind    :terminal
               :dir     (str (fs/home))
               :command (cond
                          (and project name host) (ssh (remote-session-shell container project name (:dir e) cmd))
                          (and project name)
                          (str (when-let [clutch (second (re-matches #"nido-(.+)-cli" container))]
                                 (str "NIDO_RUNTIME_CLUTCH=" (sh-quote clutch) " "))
                               "nido shell :project " (sh-quote project) " " (sh-quote name)
                               " -- env TERM=\"${TERM:-xterm-256color}\" bash -lc " (sh-quote (in-dir (:dir e) cmd)))
                          host (ssh cli)
                          :else cli)}
        (:title e) (assoc :title (:title e))))
    e))

(defn- read-line-effect
  "One line off the stream as an Effect, or nil. Comments and blank lines are
   the stream's own (heartbeats) and are skipped silently."
  [line]
  (let [s (str/trim line)]
    (when-not (or (str/blank? s) (str/starts-with? s ";"))
      (or (parse (try (edn/read-string s) (catch Exception _ ::unreadable)))
          (do (log! "dropped a line that is not an Effect: " s) nil)))))

(defn- forward!
  "Add (`op` \"forward\") or remove (\"cancel\") a forward of `port` on this
   machine's loopback to the same port on the host's, over the connection whose
   control socket is `ctl`. Answers whether ssh accepted it — false when the
   port is taken here."
  [ctl host op port]
  (let [spec (str "127.0.0.1:" port ":127.0.0.1:" port)]
    (zero? (:exit (launch/sh! {:timeout-ms 30000 :in ""} "ssh" "-S" ctl "-O" op "-L" spec host)))))

(defn- holds-clutch?
  "Whether the desk runs where a clutch of nido's runtime runs — inside the runtime, its clutch
   resolving — and so owns what it starts in that clutch's operator Enclosure. On the person's
   machine it never does: there no driver encloses, and the home a host ran before the cutover
   (its clutches.edn, its retired homes) still resolves a clutch while holding none that runs."
  []
  (and (= "1" (System/getenv "NIDO_RUNTIME"))
       (= :clutch (first (clutch/current)))))

(defn- connect!
  "Start the desk's ssh connection `cmd`, its stdout piped back to the desk and its stdin and stderr
   the desk's own, ending with the desk: on a machine that holds a clutch, in its clutch's operator
   Enclosure through start-owned!; on one that holds none, through start-tethered!, unrecorded and
   in no Enclosure [desk-owned-by-its-lifetime]. Answers the launcher's Spawned or Tethered, with
   :kept, where its exit is read from, when it was owned."
  [cmd]
  (let [streams {:in :inherit :out :pipe :err :inherit}]
    (if (holds-clutch?)
      (let [s (try (launch/start-owned! (launch/operator-enclosure) cmd streams :caller)
                   (catch Exception e {:started false :because (or (ex-message e) (str e))}))]
        (cond-> s (:started s) (assoc :kept (str (:enclosure s) "/" (:pid s)))))
      (launch/start-tethered! cmd streams))))

(defn- exit-of-connection
  "How the connection `c` ended, once its output has closed: the exit the launcher kept for an owned
   one, else nil."
  [c]
  (some-> (.orElse (java.lang.ProcessHandle/of (:pid c)) nil) .onExit (deref 5000 nil))
  (when-let [k (:kept c)] (:exit (launch/exit-of k))))

(defn- apply-forwards!
  "Make the connection forward exactly `want` (less `keep-out`, the ports the
   connection holds for itself), from `have`; answers what is forwarded now. A
   port that cannot be forwarded is logged and asked for again at the next
   announcement."
  [ctl host have want keep-out]
  (let [want (apply disj want keep-out)
        have (reduce (fn [h p] (if (forward! ctl host "cancel" p) (disj h p) h))
                     have (remove want have))]
    (reduce (fn [h p]
              (if (forward! ctl host "forward" p)
                (do (log! "forwarding localhost:" p) (conj h p))
                (do (log! "could not forward localhost:" p " — is it in use here?") h)))
            have (remove have want))))

(defn- perform-or-show!
  "Perform `e` here, or, on a desk run with :dry-run, only say what it would perform."
  [dry-run? e]
  (if dry-run?
    (do (log! "would perform " (pr-str e)) true)
    (perform! e)))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :string]]}
  container-stream-argv
  "The argv that reads the effects of clutch cli container `container`: `docker exec` of its
   `nido:desk:stream` on this machine, or, with `host`, the same run on that ssh host's runtime —
   never prompting, its dashboard's `dashboard-port` forwarded to `local-port` here (default the
   same), since a runtime publishes it only on its own machine's loopback. Pure."
  [{:keys [host container dashboard-port local-port]}]
  (let [exec (container/own-exec :works (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker") container
                                 ["bb" "--config" "/opt/nido/src/bb.edn" "nido:desk:stream"] {:stdin? true})]
    (if host
      (cond-> ["ssh" "-o" "BatchMode=yes" "-o" "ServerAliveInterval=15" "-o" "ServerAliveCountMax=2"
               "-o" "ExitOnForwardFailure=no"]
        dashboard-port (into ["-L" (str "127.0.0.1:" (or local-port dashboard-port) ":127.0.0.1:" dashboard-port)])
        true (into [host (str/join " " (map sh-quote (assoc exec 0 "docker")))]))
      exec)))

(defn- run-container!
  "The desk of a clutch in nido's runtime: read the effects `stream!` prints in the clutch's cli
   container `container` — on this machine over `docker exec`, or on ssh host `host`'s runtime
   over ssh (`container-stream-argv`) — and perform each here. A local runtime publishes the
   dashboard on this machine's loopback, so nothing is forwarded; a remote one's is forwarded.
   Reconnects as `run!` does."
  [{:keys [host container dry-run] :as opts}]
  (let [cmd (container-stream-argv opts)]
    (when-not (holds-clutch?) (launch/desk-unenclosed!))
    (loop [wait 1000]
      (log! "reading the effects of " container)
      (let [started (System/currentTimeMillis)
            conn    (connect! cmd)]
        (if-not (:started conn)
          (log! "could not start the connection to " container ": " (:because conn))
          (with-open [r (jio/reader (:out conn))]
            (doseq [line (line-seq r)]
              (when-let [e (read-line-effect line)]
                (log! (if (perform-or-show! dry-run (localize-container host container e)) "performed " "refused by this machine: ")
                      (name (:kind e)))))))
        (let [exit (when (:started conn) (exit-of-connection conn))
              wait (if (> (- (System/currentTimeMillis) started) 60000) 1000 (min 30000 (* 2 wait)))]
          (log! "connection to " container " ended (exit " exit "); retrying in " (quot wait 1000) "s")
          (Thread/sleep wait)
          (recur wait))))))

(defn- xml-text [s]
  (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  launch-agent-label
  "The LaunchAgent label of the desk of clutch `clutch`: dev.nido.desk.<clutch>."
  [{:keys [clutch]}]
  (str "dev.nido.desk." clutch))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  launch-agent-plist
  "The LaunchAgent that keeps the desk of clutch `clutch` in nido's runtime running on the person's
   Mac, at login and after any exit: `bb nido:desk :container nido-<clutch>-cli`, run by `bb` from
   nido checkout `checkout` — with `host`, the runtime on that ssh host, its `dashboard-port`
   forwarded to `local-port` here (default the same). `path` is the PATH it runs with, which must
   reach bb, docker and ssh: a LaunchAgent gets no login shell's. Its output is appended to `log`.
   Pure."
  [{:keys [clutch host dashboard-port local-port bb checkout path home log] :as opts}]
  (let [args (cond-> [bb "nido:desk" ":container" (str "nido-" clutch "-cli")]
               host           (into [":host" host])
               dashboard-port (into [":dashboard-port" (str dashboard-port)])
               local-port     (into [":local-port" (str local-port)]))
        s    (fn [v] (str "<string>" (xml-text v) "</string>"))]
    (str/join "\n"
              (concat
               ["<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"
                "<plist version=\"1.0\">"
                "<dict>"
                "  <key>Label</key>" (str "  " (s (launch-agent-label opts)))
                "  <key>ProgramArguments</key>"
                "  <array>"]
               (map #(str "    " (s %)) args)
               ["  </array>"
                "  <key>WorkingDirectory</key>" (str "  " (s checkout))
                "  <key>EnvironmentVariables</key>"
                "  <dict>"
                "    <key>PATH</key>" (str "    " (s path))
                "    <key>HOME</key>" (str "    " (s home))
                "  </dict>"
                "  <key>RunAtLoad</key>" "  <true/>"
                "  <key>KeepAlive</key>" "  <true/>"
                "  <key>ThrottleInterval</key>" "  <integer>10</integer>"
                "  <key>StandardOutPath</key>" (str "  " (s log))
                "  <key>StandardErrorPath</key>" (str "  " (s log))
                "</dict>"
                "</plist>"
                ""]))))

(defn ^{:malli/schema [:=> [:cat :string :map] :map]}
  write-launch-agent!
  "Write the desk's LaunchAgent (`launch-agent-plist` of `opts`) into directory `dir` — the
   person's ~/Library/LaunchAgents — as <label>.plist, and answer {:plist :label :kept}. A plist
   already there with other content is kept beside it as <label>.plist.before-runtime (once: an
   earlier one kept is never replaced), so the desk it ran can be put back. Never loads, unloads
   or bootstraps anything: what launchd runs changes only when the person bootstraps it."
  [dir opts]
  (let [label (launch-agent-label opts)
        plist (fs/path dir (str label ".plist"))
        kept  (fs/path dir (str label ".plist.before-runtime"))
        text  (launch-agent-plist opts)
        old   (when (fs/exists? plist) (slurp (str plist)))]
    (fs/create-dirs dir)
    (when (and old (not= old text) (not (fs/exists? kept)))
      (fs/copy plist kept))
    (when-not (= old text)
      (let [tmp (fs/path dir (str "." label ".plist." (random-uuid) ".tmp"))]
        (spit (str tmp) text)
        (fs/move tmp plist {:replace-existing true :atomic-move true})))
    {:plist (str plist) :label label :kept (when (fs/exists? kept) (str kept))}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  run!
  "Run the desk on the person's machine: hold an ssh connection to nido's
   `:host`, read the effects `stream!` prints there and perform each here, and
   forward `:dashboard-port` of the host's loopback (default 8800) to
   `:local-port` here (default the same). Every port set the stream announces
   is forwarded too, each to the same port here, so a localhost URL of the
   host's opens in a browser on this machine. `:remote-dir` is nido's checkout
   on the host (default ~/Code/nido); `:remote-clutch` names the clutch there
   the stream acts for, registered in `:remote-machine` (default the host's
   ~/.nido) — unnamed, the host resolves its own, as on a machine not yet
   adopted. Reconnects after a lost connection, waiting up to 30s between
   attempts; returns only when interrupted.

   With `:container` — the cli container of a clutch in nido's runtime — it reads
   the stream there over `docker exec` (`run-container!`): on this machine, or, with
   `:host` too, on that host's runtime over ssh, its `:dashboard-port` forwarded.
   With `:dry-run` it performs nothing, saying what it would."
  [{:keys [host container remote-dir remote-clutch remote-machine dashboard-port local-port dry-run]
    :or   {remote-dir "~/Code/nido" dashboard-port 8800} :as opts}]
  (if container
    (run-container! opts)
  (let [remote (str name-host "cd " remote-dir " && "
                    (when remote-clutch (remote-env remote-clutch remote-machine))
                    "bash -lc 'bb nido:desk:stream'")
        local  (or local-port dashboard-port)
        ;; A control socket, so forwards can be added to the live connection. Short, since macOS
        ;; caps a socket path near 104 bytes, and under /tmp rather than any nido home: the desk
        ;; runs on the person's machine, which may hold no clutch.
        ctl    (str (fs/path "/tmp" (str "nido-desk-" (System/getProperty "user.name"))
                             (str "ctl-" (subs (str (random-uuid)) 0 8))))
        cmd    ["ssh" "-o" "ServerAliveInterval=15" "-o" "ServerAliveCountMax=2"
                "-o" "ExitOnForwardFailure=no"
                "-o" "ControlMaster=yes" "-o" (str "ControlPath=" ctl)
                "-L" (str "127.0.0.1:" local ":127.0.0.1:" dashboard-port)
                host remote]]
    ;; On a machine that holds no clutch the desk runs in no Enclosure, and so does every bounded
    ;; call it makes [desk-owned-by-its-lifetime].
    (when-not (holds-clutch?) (launch/desk-unenclosed!))
    (fs/create-dirs (fs/parent ctl))
    (loop [wait 1000]
      (log! "connecting to " host " (dashboard on http://localhost:" local ")")
      (let [started (System/currentTimeMillis)
            ;; Ending with the desk, so a desk that is stopped takes its connection and the
            ;; port it forwards down with it instead of leaving an orphan holding both.
            conn    (connect! cmd)
            fwd     (atom #{})
            ;; what nido's host calls itself; a name this machine goes by too tells neither apart
            named   (atom nil)]
        (if-not (:started conn)
          (log! "could not start the connection to " host ": " (:because conn))
          (with-open [r (jio/reader (:out conn))]
            (doseq [line (line-seq r)]
              (if-let [want (read-forward-line line)]
                (swap! fwd #(apply-forwards! ctl host % want #{local}))
                (if-let [n (read-host-line line)]
                  (reset! named (told-apart n (this-machine)))
                  (when-let [e (read-line-effect line)]
                    (log! (if (perform-or-show! dry-run (localize host @named e)) "performed " "refused by this machine: ")
                          (name (:kind e)))))))))
        (let [exit (when (:started conn) (exit-of-connection conn))
              wait (if (> (- (System/currentTimeMillis) started) 60000) 1000 (min 30000 (* 2 wait)))]
          (log! "connection to " host " ended (exit " exit "); retrying in " (quot wait 1000) "s")
          (Thread/sleep wait)
          (recur wait)))))))
