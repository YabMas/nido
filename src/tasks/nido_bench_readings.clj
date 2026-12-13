(ns tasks.nido-bench-readings
  "Bb task entry points for the readings bench (`nido.proto.readings.bench`, in test-jvm/): Murmur
   stepped over a read-only copy of a clutch's log, its derived readings — the R1 ledger folds,
   the discard rule, and the R2 readings (standing, pipeline/of and status, the board row) —
   compared with today's.

   `copy :clutch mothership` takes a copy of the clutch's log into /tmp/mr0/<clutch> — /tmp/mr0
   made mode 700, and refused when it is a symlink or another user's — made in a
   temporary sibling only its owner may read (mode 700) and renamed into place once every step
   succeeded, so a failed copy leaves nothing behind. sqlite3's `.backup` copies each database
   through SQLite's online backup API, as one consistent snapshot of that file while the core
   writes on; murmur.db and control.db are backed up one after the other, so the two snapshots are
   not of one moment — control.db may hold leases, refusals and attempts of commits murmur.db's
   copy does not reach. The bench tolerates that: no reading it compares reads what control keeps,
   and every position it samples below the head is read against control as it stands at the head
   anyway. The blobs follow (APFS clones, after the backup: a blob is written before the
   transaction naming it commits), with what the store reads beside them. Only the mothership,
   which lives on this machine, is copied here.

   `run :home <copy> [:at <pos> …] [:out <file>]` replaces this process with the bench's JVM
   (deps.edn alias :readings-bench), with the copy as its home — the copy's projects.edn its
   registry — and every core request answered in that process. :home and :out are read against
   the caller's working directory. It never reads or writes the live store.

   Examples:
     bb nido:bench:readings copy :clutch mothership
     bb nido:bench:readings run :home /tmp/mr0/mothership"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]))

(def ^:private copies-dir "/tmp/mr0")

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

(defn- copy! [{:keys [clutch]}]
  (when-not (= "mothership" clutch)
    (throw (ex-info "only the mothership is copied from this machine: copy :clutch mothership" {:clutch clutch})))
  (let [home (clutch/home-of (clutch/machine-dir) clutch)
        d (str copies-dir "/" clutch)]
    (when (fs/exists? d)
      (throw (ex-info (str d " exists already; remove it to take a fresh copy") {:dir d})))
    ;; $1 the clutch's core dir, $2 its home, $3 the copies dir, $4 the target, $5 the clutch.
    (launch/exec! ["sh" "-c"
                   (str/join "\n"
                             ["set -e"
                              ;; The copies dir is this user's alone: made mode 700, and refused
                              ;; when it is a symlink or another user's, which could read the copy
                              ;; or swap what is renamed into it.
                              "if [ -L \"$3\" ]; then echo \"refusing $3: it is a symlink\" >&2; exit 1; fi"
                              "mkdir -p -m 700 \"$3\""
                              "if [ -L \"$3\" ] || [ ! -O \"$3\" ]; then echo \"refusing $3: it is not this user's own directory\" >&2; exit 1; fi"
                              "chmod 700 \"$3\""
                              "tmp=$(mktemp -d \"$3/.$5.partial.XXXXXX\")"
                              "trap 'rm -rf \"$tmp\"' EXIT"
                              ;; An interrupt exits, so the EXIT trap removes the partial copy.
                              "trap 'exit 1' INT TERM HUP"
                              "chmod 700 \"$tmp\""
                              "mkdir \"$tmp/core\""
                              "sqlite3 -readonly \"$1/murmur.db\" \".backup '$tmp/core/murmur.db'\""
                              "sqlite3 -readonly \"$1/control.db\" \".backup '$tmp/core/control.db'\""
                              "cp -cR \"$1/blobs\" \"$tmp/core/\""
                              "[ ! -e \"$1/accounting.edn\" ] || cp \"$1/accounting.edn\" \"$tmp/core/\""
                              "cp \"$2/projects.edn\" \"$tmp/\""
                              "if [ -e \"$4\" ]; then echo \"$4 appeared meanwhile; not replaced\" >&2; exit 1; fi"
                              "mv \"$tmp\" \"$4\""
                              "trap - EXIT"
                              "echo copied \"$5\" to \"$4\""])
                   "sh" (str home "/core") home copies-dir d clutch]
                  nil)))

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

(defn- run-bench! [args]
  (refuse-root-inside-a-home!)
  (launch/exec! (into ["env" "-u" "NIDO_HOME" "NIDO_CORE_LOCAL=1"
                       "clojure" "-J-Djava.io.tmpdir=/tmp" "-M:readings-bench" "run"]
                      (absolute-paths args))
                root))

(defn readings
  "`copy :clutch mothership` | `run :home <copy> [:at <pos> …] [:out <file>]`."
  [& args]
  (case (first args)
    "copy" (copy! (opts-of (rest args)))
    "run"  (run-bench! (rest args))
    (do (println "usage: bb nido:bench:readings copy :clutch mothership")
        (println "       bb nido:bench:readings run :home <copy> [:at <pos> ...] [:out <file>]")
        (System/exit 2))))
