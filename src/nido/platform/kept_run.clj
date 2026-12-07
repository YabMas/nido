(ns nido.platform.kept-run
  "A verb a long-lived process starts that has to outlive it — a dashboard the verb itself
   restarts — with its output kept where whoever comes next can read how it went.

   It starts the command through platform-launch's start-owned! in the Enclosure its caller names,
   which is what takes it out of its starter's reach: it lives until it exits or that Enclosure is
   ended.

   HIDES how its output
   reaches a file, the exit line appended to that file once the command ends — on every way it
   ends but SIGKILL, and never while the command still runs — and how the started process is
   recorded beside the file so a later reader can tell whether it still runs.

   The exit line is the file's contract with its readers: `<label> exited · <code>`, on a line of
   its own, after everything the command wrote."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.launch :as launch]))

(def ^:private keeper
  "Runs the command in its argv after the output file's path, the label, the directory and its
   added environment (JSON), its output appended to that file, waits for it, appends the exit line
   to that file — on a line of its own, after whatever the command left unfinished — and exits with
   the command's code. The line is written whether or not the starter still runs, on every way it
   ends but SIGKILL, and never while a command it started runs: a SIGTERM, SIGHUP or SIGINT it
   receives never ends it — one that arrives before the command's handle is held is kept and passed
   on once it is, one after is passed on at once — and the line waits for the command's exit
   whatever else went wrong. A command that cannot be started, or a signal before its start, writes
   why and an exit of -1. The launcher's wrapper it runs under gives it a session and group of its
   own."
  (str "import json,os,signal,subprocess,sys\n"
       "p=None\n"
       "pending=[]\n"
       "def fwd(n,_):\n"
       "  if p is None: pending.append(n); return\n"
       "  try: p.send_signal(n)\n"
       "  except OSError: pass\n"
       "for s in (signal.SIGTERM,signal.SIGHUP,signal.SIGINT): signal.signal(s,fwd)\n"
       "code=-1\n"
       "log,label,cwd,env=sys.argv[1],sys.argv[2],sys.argv[3],json.loads(sys.argv[4])\n"
       "try:\n"
       "  if pending: raise SystemExit(128+pending[0])\n"
       "  e=dict(os.environ)\n"
       "  for k,v in env.items():\n"
       "    if v is None: e.pop(k,None)\n"
       "    else: e[k]=v\n"
       "  out=open(log,'ab',0)\n"
       "  p=subprocess.Popen(sys.argv[6:],cwd=cwd,env=e,stdin=subprocess.DEVNULL,stdout=out,stderr=subprocess.STDOUT)\n"
       "  for n in pending:\n"
       "    try: p.send_signal(n)\n"
       "    except OSError: pass\n"
       "  code=p.wait()\n"
       "except BaseException as x:\n"
       "  if p is None:\n"
       "    with open(log,'ab') as f: f.write(('The %s could not be started: %r\\n' % (label,x)).encode('utf-8'))\n"
       "finally:\n"
       "  while p is not None and p.returncode is None:\n"
       "    try: code=p.wait()\n"
       "    except Exception: break\n"
       "  f=open(log,'ab+')\n"
       "  f.seek(0,2)\n"
       "  n=f.tell()\n"
       "  f.seek(max(n-1,0))\n"
       "  nl=b'' if n==0 or f.read(1)==b'\\n' else b'\\n'\n"
       "  f.write(nl+('%s exited \\u00b7 %d\\n' % (label,code)).encode('utf-8'))\n"
       "  f.close()\n"
       "sys.exit(code)\n"))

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

(defn- settled
  "A future of the exit code of the process `pid` started for `log` under `label` and kept by the
   launcher as `kept`, realised once the file holds its exit line or never can: a keeper that
   never ran, and so could not write one, has the line written for it — exit -1 — while the
   starter still runs. One ended by SIGKILL (exit ≥ 128, or none the launcher kept) may have left
   its command running and gets no line it could not vouch for."
  [kept log label pid]
  (future
    (some-> (.orElse (java.lang.ProcessHandle/of pid) nil) .onExit deref)
    (let [line (some #(exit-of label %) (str/split-lines (slurp log)))
          code (or line
                   (loop [n 0]
                     (let [e (launch/exit-of kept)]
                       (cond (:exit e) (:exit e)
                             (and (:running e) (< n 50)) (do (Thread/sleep 100) (recur (inc n)))
                             :else 137))))]
      (when (and (nil? line) (< -1 code 128))
        (append-line! log (str "The " label " could not be started (exit " code ")"))
        (append-line! log (str label " exited · -1")))
      code)))

(defn ^{:malli/schema [:=> [:cat [:map [:argv [:vector :string]] [:dir :string] [:log :string]
                                     [:label :string] [:enclosure :map]
                                     [:env {:optional true} [:map-of :string :string]]]]
                        :any]}
  start!
  "Start `:argv` in `:dir` with `:env` added to this process's environment (a nil value removing
   the variable), through platform-launch's start-owned! in the Enclosure `:enclosure` names, ending
   with that Enclosure rather than its caller, every byte it writes going to the file `:log` names,
   and answer the started process, recorded beside the file; once the command ends,
   `<label> exited · <code>` is appended to the file on a line of its own. A command start-owned!
   answers it started nothing for — whatever refusal its Spawned names, the host's included —
   writes that refusal and an exit of -1, and answers nil.

   The process answered — {:pid :enclosure :settled} — carries `:settled`, a future of its exit
   code realised only once the file holds its exit line or never can (`settled`)."
  [{:keys [argv dir log label env enclosure]}]
  (fs/create-dirs (fs/parent (fs/absolutize log)))
  (when-not (fs/exists? log) (fs/create-file log))
  (forget-orphans! (fs/parent (fs/absolutize log)))
  (let [abs (str (fs/absolutize log))
        sp  (try (launch/start-owned! enclosure
                                      (into ["python3" "-c" keeper abs label (str dir)
                                             (json/generate-string (or env {})) "--"]
                                            argv)
                                      {:in :kept :out :kept :err :kept} :enclosure)
                 (catch Exception e {:started false :because (or (ex-message e) (str e))}))]
    (if-not (:started sp)
      (do (append-line! log (str "The " label " could not be started: " (:because sp)))
          (append-line! log (str label " exited · -1"))
          nil)
      (let [pid (:pid sp)]
        (spit (record-path log) (pr-str {:pid pid :started (started-at pid)}))
        {:pid pid :enclosure (:enclosure sp)
         :settled (settled (str (:enclosure sp) "/" pid) log label pid)}))))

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
