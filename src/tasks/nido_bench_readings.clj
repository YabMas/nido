(ns tasks.nido-bench-readings
  "Bb task entry points for the readings bench (`nido.proto.readings.bench`, in test-jvm/): Murmur
   stepped over a read-only copy of a clutch's log, its derived readings — the R1 ledger folds,
   the discard rule, the R2 readings (standing, pipeline/of and status, the board row) and the R3
   readings across groups (the recipe binding, drain ↔ slice, loop progress, main → open units,
   the review lease, project gates) — compared with today's.

   `copy :clutch mothership` takes a copy of the log of a clutch whose home is on this machine into
   /tmp/mr0/<clutch> — in nido's runtime /nido/cache/mr0/<clutch>, which outlives the container the
   verb runs in — the copies' directory made mode 700, and refused when it is a symlink or another
   user's. The copy is made in a
   temporary sibling only its owner may read (mode 700) and renamed into place once every step
   succeeded, so a failed copy leaves nothing behind. sqlite3's `.backup` copies each database
   through SQLite's online backup API, as one consistent snapshot of that file while the core
   writes on; murmur.db and control.db are backed up one after the other, so the two snapshots are
   not of one moment — control.db may hold leases, refusals and attempts of commits murmur.db's
   copy does not reach. The bench tolerates that: no reading it compares reads what control keeps,
   and every position it samples below the head is read against control as it stands at the head
   anyway. The blobs follow (cloned where the file system can, after the backup: a blob is written before the
   transaction naming it commits), with what the store reads beside them.

   `copy :clutch brian :host devbox [:home <its home there>]` copies a clutch living on another
   machine the same way: on the host, the two databases are backed up through SQLite's online
   backup API from read-only connections (python3's sqlite3) into a directory under the host's /tmp
   whose name this side chooses up front; that, the blobs (after the backup, read from the live
   home), the accounting and the registry are fetched over rsync into the temporary sibling, which
   is renamed into place; the host's directory is removed on every exit, by the host's script and
   by this side. Neither copy writes data into the live home, though a read-only connection to a
   WAL database may touch its -shm file. In nido's runtime ssh goes by the clutch's own ssh
   credentials (`nido.platform.phonehome/with-ssh!`), so the verb runs in the cli. Where the host's
   machine directory is a volume of its own runtime — its :volume in clutches.edn — the same files
   are read in a short container there that mounts it, and come as one tar stream. The home
   defaults to the clutch's under the machine directory clutches.edn lists for the host (:remotes).
   Each copy holds copy.edn: the clutch, its host and its home there — the home its log's paths
   were written against, which the bench reads as rehomed to the copy's.

   `run :home <copy> [:at <pos> …] [:out <file>]` replaces this process with the bench's JVM
   (deps.edn alias :readings-bench), with the copy as its home — the copy's projects.edn its
   registry — and every core request answered in that process. :home and :out are read against
   the caller's working directory. It never reads or writes the live store.

   `measure :home <copy> …` runs the R4 measurements on the engine alone, and `holds :home <copy>`
   the start-failure holds (both in `nido.proto.readings.bench`'s JVM, held apart as `run` is).
   L2a: `l2a :home <copy> [:mode memory|check] …` runs R3's declaration through the bounded host
   (`nido.proto.readings.l2a`), and `props` the host's property checks on generated logs
   (`nido.proto.readings.bounded-props`). `standing-props` checks standing's relations, stepped
   over generated ledgers, against `of-design` over each whole ledger
   (`nido.proto.readings.standing-props`). `close-props` checks what a workstream was closed for
   against the core's own state, `clear-props` where a slice and its drain stand against
   `drain/slice-position` and `drain/drain-position`, and `slice-props` a drain's open slices against `work/open-slice?`, each
   over small stores of its own (`nido.proto.readings.close-props`, `nido.proto.readings.clear-props`,
   `nido.proto.readings.slice-props`). `serving :home <copy>` compares, after every fact of the copy,
   which of a Session's Jobs its state says serve with a scan of them (`nido.proto.readings.serving`).

   Examples:
     bb nido:bench:readings copy :clutch mothership
     bb nido:bench:readings copy :clutch brian :host devbox
     bb nido:bench:readings run :home /tmp/mr0/mothership"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.phonehome :as phonehome]))

(defn- copies-dir
  "Where the copies are kept: outside every home, and in nido's runtime on the cache volume, since a
   container's own /tmp goes with it."
  []
  (if (container/runtime?) "/nido/cache/mr0" "/tmp/mr0"))

(def ^:private root
  "This checkout: where deps.edn and its :readings-bench alias are."
  (str (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*))))))

(defn- opts-of [args]
  (loop [[a & more] args m {}]
    (if (nil? a) m (recur (rest more) (assoc m (keyword (subs a 1)) (first more))))))

(defn- inside? [dir path]
  (let [d (str (fs/canonicalize dir)) p (str (fs/canonicalize path))]
    (or (= d p) (str/starts-with? p (str d "/")))))

(defn- live-dirs
  "Every directory a live nido keeps its homes in: ~/.nido and the machine directory."
  []
  (distinct [(str (System/getProperty "user.home") "/.nido") (clutch/machine-dir)]))

(defn- refuse-root-inside-a-home!
  "The bench's JVM runs with this checkout as its working directory, and a process resolves the
   home it acts for from its cwd among other things; so a checkout inside a live home is refused
   rather than trusted to be overridden."
  []
  (when-let [d (some #(when (inside? % root) %) (live-dirs))]
    (throw (ex-info (str "refusing to run the readings bench from " root ", which lies inside " d
                         "; run it from a checkout outside every nido home")
                    {:refused :checkout-inside-home :root root :dir d}))))

(def ^:private copies-dir-checks
  "The copies dir is this user's alone: made mode 700, and refused when it is a symlink or another
   user's, which could read the copy or swap what is renamed into it. $3 is the copies dir."
  ["if [ -L \"$3\" ]; then echo \"refusing $3: it is a symlink\" >&2; exit 1; fi"
   "mkdir -p -m 700 \"$3\""
   "if [ -L \"$3\" ] || [ ! -O \"$3\" ]; then echo \"refusing $3: it is not this user's own directory\" >&2; exit 1; fi"
   "chmod 700 \"$3\""])

(defn- manifest
  "What the copy is of, written beside it as copy.edn: the clutch, the host it lives on (nil for
   this machine) and its home there — the home every path its log names under it was written
   against, which the bench reads as rehomed to the copy's, as the store reads a home a clutch was
   carried from."
  [clutch host home]
  (pr-str {:clutch clutch :host host :source-home home}))

(defn- exit! [code] (System/exit code))

(def ^:private copy-ms
  "How long a copy from another machine may take: a store of many GB over a slow link."
  (* 6 60 60 1000))

(defn- over-ssh!
  "Run the program `(argv-of ssh)`, which reaches another machine with the argvs `ssh` makes
   (`phonehome/with-ssh!`), its output this process's; a failure ends this process with its exit."
  [argv-of]
  (let [r (phonehome/with-ssh! (fn [ssh run] (run {:timeout-ms copy-ms :out :inherit :err :inherit} (argv-of ssh))))]
    (when-not (= 0 (:exit r))
      (binding [*out* *err*] (println (str "copy: " (or (not-empty (str (:err r))) (str "exit " (:exit r))))))
      (exit! (:exit r)))
    r))

(defn- copy-local!
  "The copy of clutch `clutch`, which lives on this machine."
  [clutch d]
  (let [home (clutch/home-of (clutch/machine-dir) clutch)]
    ;; $1 the clutch's core dir, $2 its home, $3 the copies dir, $4 the target, $5 the clutch,
    ;; $6 the manifest.
    (launch/exec! ["sh" "-c"
                   (str/join "\n"
                             (concat
                              ["set -e"]
                              copies-dir-checks
                              ["tmp=$(mktemp -d \"$3/.$5.partial.XXXXXX\")"
                               "trap 'rm -rf \"$tmp\"' EXIT"
                               ;; An interrupt exits, so the EXIT trap removes the partial copy.
                               "trap 'exit 1' INT TERM HUP"
                               "chmod 700 \"$tmp\""
                               "mkdir \"$tmp/core\""
                               "sqlite3 -readonly \"$1/murmur.db\" \".backup '$tmp/core/murmur.db'\""
                               "sqlite3 -readonly \"$1/control.db\" \".backup '$tmp/core/control.db'\""
                               "if [ \"$(uname -s)\" = Darwin ]; then cp -cR \"$1/blobs\" \"$tmp/core/\"; else cp -R --reflink=auto \"$1/blobs\" \"$tmp/core/\"; fi"
                               "[ ! -e \"$1/accounting.edn\" ] || cp \"$1/accounting.edn\" \"$tmp/core/\""
                               "cp \"$2/projects.edn\" \"$tmp/\""
                               "printf '%s\\n' \"$6\" > \"$tmp/copy.edn\""
                               "if [ -e \"$4\" ]; then echo \"$4 appeared meanwhile; not replaced\" >&2; exit 1; fi"
                               "mv \"$tmp\" \"$4\""
                               "trap - EXIT"
                               "echo copied \"$5\" to \"$4\""]))
                   "sh" (str home "/core") home (copies-dir) d clutch (manifest clutch nil home)]
                  nil)))

(def ^:private backup-python
  "Python that backs murmur.db and control.db of core directory argv 1 up into directory argv 2
   through SQLite's online backup API, from read-only connections."
  (str/join "\n"
            ["import sqlite3, sys"
             "for n in ('murmur.db', 'control.db'):"
             "    src = sqlite3.connect('file:%s/%s?mode=ro' % (sys.argv[1], n), uri=True)"
             "    dst = sqlite3.connect('%s/%s' % (sys.argv[2], n))"
             "    src.backup(dst)"
             "    dst.close()"
             "    src.close()"]))

(def ^:private remote-backup
  "The script run on the remote host, its home as $1 and the directory to back up into as $2 — a
   name the local side chose, so it can remove it whatever happens here. It makes that directory
   under /tmp, mode 700 and refusing one that exists, and backs murmur.db and control.db up into it
   through SQLite's online backup API from read-only connections (python3's sqlite3; the host need
   not have the sqlite3 shell). Nothing is written into the live home; a read-only connection to a
   WAL database may still map or touch its -shm file, as the local copy's `sqlite3 -readonly`
   does. It removes the directory itself when it fails or is signalled; but ssh runs it with no
   pty, so a dropped connection sends it no HUP and it does not remove the directory then. The
   guarantee rests on the local side, which removes the directory on every exit — and, when the
   host cannot be reached to do so, says so (\"remove it by hand\"), naming it."
  (str/join "\n"
            ["set -e"
             "umask 077"
             "t=\"$2\""
             "case \"$t\" in /tmp/nido-mr0.*) ;; *) echo \"refusing backup dir $t\" >&2; exit 1 ;; esac"
             "mkdir -m 700 \"$t\""
             "trap 'rm -rf -- \"$t\"' EXIT"
             "trap 'exit 1' HUP INT TERM PIPE"
             "python3 - \"$1/core\" \"$t\" <<'PY'"
             backup-python
             "PY"
             "trap - EXIT"
             "echo done"]))

(defn- copy-remote!
  "The copy of clutch `clutch`, whose home is `home` on ssh host `host`: the two databases backed
   up into a directory under the host's /tmp whose name this side chooses before it starts
   (`remote-backup`), then fetched with the blobs and what the store reads beside them over rsync —
   the blobs after the backup, read from the live home, into which nothing is written — into a
   temporary sibling of the target only its owner may read, renamed into place once every step
   succeeded. The host's directory is removed by this side, which knows its name from the start,
   on every exit; the remote script removes it too when it fails or is signalled, but not on a
   dropped connection (no pty, so no HUP). If the host cannot be reached then, this side prints
   the directory to remove by hand. Every value handed to the remote shell (the host, the home, the directory) is
   checked to be a plain name or path that cannot start an option, since ssh hands its arguments
   to the remote shell to parse again. The rename at the end checks that the target is absent and
   then moves, so a target appearing between the two would receive the copy inside it — left as
   is: the copies dir is this user's alone (mode 700)."
  [clutch host home d]
  (when-not (re-matches #"/[A-Za-z0-9._/-]+" home)
    (throw (ex-info (str "refusing the remote home " (pr-str home) ": not a plain absolute path") {:home home})))
  (when-not (re-matches #"[A-Za-z0-9_][A-Za-z0-9._@-]*" host)
    (throw (ex-info (str "refusing the host " (pr-str host) ": not a plain ssh host name") {:host host})))
  ;; $1 the host, $2 its home, $3 the copies dir, $4 the target, $5 the clutch, $6 the manifest,
  ;; $7 the remote backup script, $8 ssh and its options, each quoted for a shell. They are run
  ;; through `nido-ssh`, a program of this copy's own: rsync splits what -e names at its spaces.
  (over-ssh!
   (fn [ssh]
                ["sh" "-c"
                 (str/join "\n"
                           (concat
                            ["set -e"]
                            copies-dir-checks
                            [;; the host by name: inside `cleanup`, $1 is the function's own
                             "host=\"$1\""
                             ;; the host's backup directory, named here before anything runs there
                             "rtmp=\"/tmp/nido-mr0.$(od -An -tx1 -N8 /dev/urandom | tr -d ' \\n')\""
                             "case \"$rtmp\" in /tmp/nido-mr0.????????????????) ;; *) echo \"bad backup dir name $rtmp\" >&2; exit 1 ;; esac"
                             "tmp=$(mktemp -d \"$3/.$5.partial.XXXXXX\")"
                             "bin=$(mktemp -d) || { rm -rf \"$tmp\"; exit 1; }"
                             "cleanup() { nido-ssh -n \"$host\" rm -rf -- \"$rtmp\" || echo \"could not remove $host:$rtmp; remove it by hand\" >&2; [ -z \"$tmp\" ] || rm -rf \"$tmp\"; rm -rf \"$bin\"; }"
                             "printf '#!/bin/sh\\nexec %s \"$@\"\\n' \"$8\" > \"$bin/nido-ssh\""
                             "chmod 700 \"$bin/nido-ssh\""
                             "PATH=\"$bin:$PATH\""
                             "trap cleanup EXIT"
                             "trap 'exit 1' INT TERM HUP"
                             "chmod 700 \"$tmp\""
                             "mkdir \"$tmp/core\""
                             "printf '%s\\n' \"$7\" | nido-ssh \"$host\" sh -s -- \"$2\" \"$rtmp\" >/dev/null"
                             "rsync -a -e nido-ssh \"$host:$rtmp/murmur.db\" \"$host:$rtmp/control.db\" \"$tmp/core/\""
                             ;; after the backup: a blob is written before the transaction naming it commits
                             "rsync -a -e nido-ssh \"$host:$2/core/blobs\" \"$tmp/core/\""
                             ;; absent (test answers 1) is fine; a connection that fails (255) is not
                             "if nido-ssh -n \"$host\" test -e \"$2/core/accounting.edn\"; then"
                             "  rsync -a -e nido-ssh \"$host:$2/core/accounting.edn\" \"$tmp/core/\""
                             "else rc=$?; [ \"$rc\" -eq 1 ] || { echo \"could not ask $host whether accounting.edn exists ($rc)\" >&2; exit 1; }; fi"
                             "rsync -a -e nido-ssh \"$host:$2/projects.edn\" \"$tmp/\""
                             "printf '%s\\n' \"$6\" > \"$tmp/copy.edn\""
                             "chmod -R go-rwx \"$tmp\""
                             "if [ -e \"$4\" ]; then echo \"$4 appeared meanwhile; not replaced\" >&2; exit 1; fi"
                             "mv \"$tmp\" \"$4\""
                             "tmp="
                             "echo copied \"$5\" from \"$host\" to \"$4\""]))
                 "sh" host home (copies-dir) d clutch (manifest clutch host home) remote-backup
                 (str/join " " (map #(str "'" (str/replace % "'" "'\\''") "'") (drop-last 2 (ssh host ""))))])))

(defn- volume-script
  "The POSIX shell script that writes, as one tar on stdout, what a copy holds of the clutch home
   `home`: the two databases backed up as `remote-backup` does, then the blobs, the accounting where
   there is one, and the registry."
  [home]
  (str/join "\n"
            ["set -e"
             "umask 077"
             "t=$(mktemp -d)"
             "mkdir \"$t/core\""
             (str "python3 - '" home "/core' \"$t/core\" <<'PY'")
             backup-python
             "PY"
             (str "cd '" home "'")
             "a=; [ ! -e core/accounting.edn ] || a=core/accounting.edn"
             "exec tar -cf - -C \"$t\" core/murmur.db core/control.db -C \"$PWD\" core/blobs projects.edn $a"]))

(defn- copy-volume!
  "The copy of clutch `clutch`, whose home is `home` on the machine volume of `remote`'s runtime
   ({:host :machine :volume}): `volume-script` run there in a short container that mounts the volume
   (`phonehome/remote-command`), its tar kept whole before any of it is unpacked, so a stream cut
   short is an exit and no copy."
  [clutch {:keys [host] :as remote} home d]
  (when-not (re-matches #"/[A-Za-z0-9._/-]+" home)
    (throw (ex-info (str "refusing the remote home " (pr-str home) ": not a plain absolute path") {:home home})))
  ;; $1 the host, $2 its home, $3 the copies dir, $4 the target, $5 the clutch, $6 the manifest; then
  ;; the ssh argv
  (over-ssh!
   (fn [ssh]
                (into ["sh" "-c"
                       (str/join "\n"
                                 (concat
                                  ["set -e"]
                                  copies-dir-checks
                                  ["tmp=$(mktemp -d \"$3/.$5.partial.XXXXXX\")"
                                   "trap 'rm -rf \"$tmp\"' EXIT"
                                   "trap 'exit 1' INT TERM HUP"
                                   "chmod 700 \"$tmp\""
                                   "host=$1 home=$2 to=$4 clutch=$5 manifest=$6"
                                   "shift 6"
                                   "\"$@\" < /dev/null > \"$tmp/copy.tar\""
                                   "tar -xf \"$tmp/copy.tar\" -C \"$tmp\""
                                   "rm \"$tmp/copy.tar\""
                                   "printf '%s\\n' \"$manifest\" > \"$tmp/copy.edn\""
                                   "chmod -R go-rwx \"$tmp\""
                                   "if [ -e \"$to\" ]; then echo \"$to appeared meanwhile; not replaced\" >&2; exit 1; fi"
                                   "mv \"$tmp\" \"$to\""
                                   "trap - EXIT"
                                   "echo copied \"$clutch\" from \"$host:$home\" to \"$to\""]))
                       "sh" host home (copies-dir) d clutch (manifest clutch host home)]
                      (ssh host (phonehome/remote-command remote (volume-script home)))))))

(defn- copy! [{:keys [clutch host home]}]
  (when-not (and (string? clutch) (re-matches #"[a-z][a-z0-9-]*" clutch))
    (throw (ex-info (str "copy needs :clutch <name>, got " (pr-str clutch)) {:clutch clutch})))
  (let [d      (str (copies-dir) "/" clutch)
        remote (some #(when (= host (:host %)) %) (clutch/remotes))]
    (when (fs/exists? d)
      (throw (ex-info (str d " exists already; remove it to take a fresh copy") {:dir d})))
    (if host
      (let [home (or home
                     (some-> remote :machine (clutch/home-of clutch))
                     (throw (ex-info (str host " is no remote this machine registers (clutches.edn :remotes); name the clutch's :home there")
                                     {:host host})))]
        ;; a home named by hand is a directory of the host's own, unless it lies on the volume
        (if (and (:volume remote) (str/starts-with? home (str (:machine remote) "/")))
          (copy-volume! clutch remote home d)
          (copy-remote! clutch host home d)))
      (do (when-not (fs/directory? (clutch/home-of (clutch/machine-dir) clutch))
            (throw (ex-info (str "no clutch " clutch " has its home on this machine: name the :host it lives on")
                            {:clutch clutch})))
          (copy-local! clutch d)))))

(defn- absolute-paths
  "`args` with the value after each :home and :out made absolute against this process's working
   directory — the caller's — since the bench runs with the checkout as its own."
  [args]
  (loop [[a & more] args out []]
    (cond
      (nil? a) out
      (and (#{":home" ":out"} a) (seq more))
      (recur (rest more) (conj out a (str (fs/absolutize (first more)))))
      :else (recur more (conj out a)))))

(defn- run-bench! [verb args]
  (refuse-root-inside-a-home!)
  (launch/exec! (into ["env" "-u" "NIDO_HOME" "NIDO_CORE_LOCAL=1"
                       "clojure" "-J-Djava.io.tmpdir=/tmp" "-M:readings-bench" verb]
                      (absolute-paths args))
                root))

(defn- run-guard!
  "The guard's test (`nido.proto.readings.guard`) in a JVM under the core's production flags
   (-Xmx4g, G1 with a periodic collection every 60 s, `nido_core.clj`), not the bench alias's 16 GB:
   java on the :readings-bench classpath, held apart from every live home as `run` is."
  [main args]
  (refuse-root-inside-a-home!)
  ;; one exec through the launch seam: the shell asks clojure for the classpath and replaces
  ;; itself with java; $@ are the guard's arguments
  (launch/exec! (into ["env" "-u" "NIDO_HOME" "NIDO_CORE_LOCAL=1" "sh" "-c"
                       (str "exec java --enable-native-access=ALL-UNNAMED -Xmx4g -XX:+UseG1GC"
                            " -XX:G1PeriodicGCInterval=60000 -Djava.io.tmpdir=/tmp"
                            " -cp \"$(clojure -Spath -A:readings-bench)\""
                            " clojure.main -m " main " \"$@\"")
                       "sh"]
                      (absolute-paths args))
                root))

(defn readings
  "`copy :clutch <name> [:host <ssh host> [:home <its home there>]]` | `run :home <copy> [:at <pos> …] [:out <file>] [:renewals simulated]` | `measure :home <copy> [:budget-mb n] [:tail n] [:variant no-tiers] [:only items] [:out <file>]`."
  [& args]
  (case (first args)
    "copy" (copy! (opts-of (rest args)))
    "run"  (run-bench! "run" (rest args))
    "measure" (run-bench! "measure" (rest args))
    "holds" (run-bench! "holds" (rest args))
    "l2a" (run-bench! "l2a" (rest args))
    "l2b" (run-bench! "l2b" (rest args))
    "props" (run-bench! "props" (rest args))
    "standing-props" (run-bench! "standing-props" (rest args))
    "close-props" (run-bench! "close-props" (rest args))
    "clear-props" (run-bench! "clear-props" (rest args))
    "slice-props" (run-bench! "slice-props" (rest args))
    "serving" (run-bench! "serving" (rest args))
    "guard" (run-guard! "nido.proto.readings.guard" (rest args))
    "guard-lib" (run-guard! "nido.proto.readings.l2b-guard" (rest args))
    "core-host" (run-guard! "nido.proto.readings.core-host" (rest args))
    (do (println "usage: bb nido:bench:readings copy :clutch mothership")
        (println "       bb nido:bench:readings copy :clutch <name> :host <ssh host> [:home <its home there>]")
        (println "       bb nido:bench:readings run :home <copy> [:at <pos> ...] [:out <file>] [:renewals simulated]")
        (println "       bb nido:bench:readings measure :home <copy> [:budget-mb n] [:tail n] [:variant no-tiers] [:only items] [:out <file>]")
        (System/exit 2))))
