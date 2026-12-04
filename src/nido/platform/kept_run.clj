(ns nido.platform.kept-run
  "A verb a long-lived process starts that has to outlive it — a dashboard the verb itself
   restarts — with its output kept where whoever comes next can read how it went.

   HIDES how the command is taken out of its starter's reach (a session and process group of its
   own, and on Linux under a user systemd manager a transient scope of its own), how its output
   reaches a file, the exit line appended to that file once the command ends — on every way it
   ends but SIGKILL, and never while the command still runs — and how the started process is
   recorded beside the file so a later reader can tell whether it still runs.

   The exit line is the file's contract with its readers: `<label> exited · <code>`, on a line of
   its own, after everything the command wrote."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private own-session
  "Becomes a process in a session and process group of its own — so neither a signal to the
   starter's group nor a supervisor ending the starter's process group reaches it — that runs the
   command in its argv after the output file's path and the label, waits for it, appends the exit
   line to that file — on a line of its own, after whatever the command left unfinished — and
   exits with the command's code. The line is written whether or not the starter still runs, on
   every way it ends but SIGKILL, and never while a command it started runs: a SIGTERM, SIGHUP or
   SIGINT it receives never ends it — one that arrives before the command's handle is held is kept
   and passed on once it is, one after is passed on at once — and the line waits for the command's
   exit whatever else went wrong. A command that cannot be started, or a signal before its start,
   writes why and an exit of -1."
  (str "import os,signal,subprocess,sys\n"
       "p=None\n"
       "pending=[]\n"
       "def fwd(n,_):\n"
       "  if p is None: pending.append(n); return\n"
       "  try: p.send_signal(n)\n"
       "  except OSError: pass\n"
       "for s in (signal.SIGTERM,signal.SIGHUP,signal.SIGINT): signal.signal(s,fwd)\n"
       "code=-1\n"
       "label=sys.argv[2]\n"
       "try:\n"
       "  os.setsid()\n"
       "  if pending: raise SystemExit(128+pending[0])\n"
       "  p=subprocess.Popen(sys.argv[3:])\n"
       "  for n in pending:\n"
       "    try: p.send_signal(n)\n"
       "    except OSError: pass\n"
       "  code=p.wait()\n"
       "except BaseException as e:\n"
       "  if p is None:\n"
       "    sys.stderr.write('The %s could not be started: %r\\n' % (label,e))\n"
       "    sys.stderr.flush()\n"
       "finally:\n"
       "  while p is not None and p.returncode is None:\n"
       "    try: code=p.wait()\n"
       "    except Exception: break\n"
       "  f=open(sys.argv[1],'ab+')\n"
       "  f.seek(0,2)\n"
       "  n=f.tell()\n"
       "  f.seek(max(n-1,0))\n"
       "  nl=b'' if n==0 or f.read(1)==b'\\n' else b'\\n'\n"
       "  f.write(nl+('%s exited \\u00b7 %d\\n' % (label,code)).encode('utf-8'))\n"
       "  f.close()\n"
       "sys.exit(code)\n"))

(defn- own-scope
  "On Linux under a user systemd manager, what to run in front of a command so it is in a transient
   scope of its own — outside the cgroup of the service that started it, which systemd empties when
   that service's main process exits; empty where no manager can start one, and on macOS, where a
   session of its own is what takes it out of the service launchd ends."
  []
  (if-let [sr (when (str/starts-with? (str/lower-case (System/getProperty "os.name")) "linux")
                (some-> (fs/which "systemd-run") str))]
    (let [argv [sr "--user" "--scope" "--quiet" "--collect" "--"]]
      (if (try (zero? (:exit (deref (p/process (conj argv "true") {:out :discard :err :discard})
                                   10000 {:exit -1})))
               (catch Exception _ false))
        argv
        []))
    []))

(defn- exit-of
  "The exit code `line` records when it is `label`'s exit line, else nil."
  [label line]
  (some->> (re-find (re-pattern (str "^" (java.util.regex.Pattern/quote label) " exited · (-?\\d+)$")) line)
           second parse-long))

(defn- record-path
  "Where the process started for `log` is recorded: a hidden file beside it."
  [log]
  (str (fs/path (fs/parent (fs/absolutize log)) (str "." (fs/file-name log) ".pid"))))

(defn- started-at
  "When process `pid` started, as the host reports it, or nil when it cannot be told."
  [pid]
  (some-> (.orElse (java.lang.ProcessHandle/of pid) nil)
          .info .startInstant (.orElse nil) .toEpochMilli))

(defn- forget-orphans!
  "Delete every process record in `dir` whose kept file is gone — pruned by its caller."
  [dir]
  (doseq [rec (try (fs/glob dir ".*.pid") (catch Exception _ nil))
          :let [nm (str (fs/file-name rec))
                kept (fs/path dir (subs nm 1 (- (count nm) 4)))]
          :when (not (fs/exists? kept))]
    (try (fs/delete-if-exists rec) (catch Exception _ nil))))

(defn- append-line!
  "Append `text` to `log` on a line of its own."
  [log text]
  (let [f  (fs/file log)
        nl (if (and (pos? (.length f)) (not (str/ends-with? (slurp f) "\n"))) "\n" "")]
    (spit log (str nl text "\n") :append true)))

(defn ^{:malli/schema [:=> [:cat [:map [:argv [:vector :string]] [:dir :string] [:log :string]
                                     [:label :string] [:env {:optional true} [:map-of :string :string]]]]
                        :any]}
  start!
  "Start `:argv` in `:dir` with `:env` added to this process's environment, every byte it writes
   going to the file `:log` names, and answer the started process, recorded beside the file; once
   the command ends, `<label> exited · <code>` is appended to the file on a line of its own. A
   command that cannot be started writes why and an exit of -1, and answers nil.

   The process answered carries `:settled`, a future of its exit code that is realised only once
   the file holds its exit line or never can: a wrapper that never ran, and so could not write one,
   has the line written for it — exit -1 — while the starter still runs. A wrapper ended by
   SIGKILL (exit ≥ 128) may have left its command running and gets no line it could not vouch for."
  [{:keys [argv dir log label env]}]
  (fs/create-dirs (fs/parent (fs/absolutize log)))
  (when-not (fs/exists? log) (fs/create-file log))
  (forget-orphans! (fs/parent (fs/absolutize log)))
  (let [proc (try (p/process (into (own-scope) (into ["python3" "-c" own-session log label] argv))
                             {:dir dir :in :inherit :out :append :out-file (fs/file log)
                              :err :out :extra-env (or env {})})
                  (catch Exception e
                    (append-line! log (str "The " label " could not be started: " (or (ex-message e) (str e))))
                    (append-line! log (str label " exited · -1"))
                    nil))]
    (when proc
      (let [pid (.pid ^Process (:proc proc))]
        (spit (record-path log) (pr-str {:pid pid :started (started-at pid)})))
      (assoc proc :settled
             (future
               (let [code (:exit @proc)]
                 (when (and (< -1 code 128)
                            (not (some #(exit-of label %) (str/split-lines (slurp log)))))
                   (append-line! log (str "The " label " could not be started (exit " code ")"))
                   (append-line! log (str label " exited · -1")))
                 code))))))

(defn- still-runs?
  "Whether the process start! recorded for `log` still runs: the same process — its start time the
   one recorded, so a reused pid is not it."
  [log]
  (let [{:keys [pid started]} (try (edn/read-string (slurp (record-path log))) (catch Exception _ nil))]
    (boolean (and (int? pid)
                  (when-let [h (.orElse (java.lang.ProcessHandle/of pid) nil)]
                    (and (.isAlive ^java.lang.ProcessHandle h)
                         (or (nil? started) (= started (started-at pid)))))))))

(defn ^{:malli/schema [:=> [:cat :string :string]
                        [:map [:lines [:vector :string]] [:exit [:maybe :int]] [:running :boolean]]]}
  outcome
  "How the run kept in file `log` went: its lines, the exit code its `<label> exited · <code>` line
   records, or nil while no such line is there, and :running, true only while no such line is
   there and the process start! recorded for the file still runs — so a run killed without its
   exit line reads :exit nil and :running false. Throws when the file cannot be read."
  [log label]
  (let [lines (vec (str/split-lines (slurp log)))
        exit  (some #(exit-of label %) lines)]
    {:lines lines :exit exit :running (and (nil? exit) (still-runs? log))}))
