(ns nido.platform.jj
  "Running jj from nido: a command in a directory, answered rather than thrown, and a project's
   spec dirs read back as files at a revision.

   Not every jj call in nido comes through here — several session, lane and daemon namespaces
   still shell to jj themselves. New jj calls belong here."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.launch :as launch]
            [nido.platform.shared-tmp :as shared-tmp]))

(def ^:private jj-ms
  "The deadline of one jj command: the mutation's (rebase, workspace add, op revert), since `jj!`
   runs those as well as reads."
  600000)

(defn- run-jj
  "The jj command `args` in `dir`, ended after `timeout-ms`: {:exit :out :err}."
  [dir timeout-ms args]
  (let [result (apply launch/sh! {:dir dir :timeout-ms timeout-ms} "jj" args)]
    {:exit (:exit result)
     :out (str/trim (:out result))
     :err (str/trim (:err result))}))

(defn ^{:malli/schema [:=> [:cat :Path [:* :any]] :ShellResult]}
  jj!
  "Run a jj command in the given directory. Returns {:exit :out :err}. Throws where it is given none:
   jj then runs what the repository's own `ui.default-command` names."
  [dir & args]
  (when (empty? args) (throw (ex-info "jj! was given no jj command" {:dir (str dir)})))
  (run-jj dir jj-ms args))

(defn ^{:malli/schema [:=> [:cat :Path] :boolean]}
  repo?
  "Whether `dir` is a jj repository: the repository's own directory, whose `.jj/repo` holds jj's
   data, or any workspace of one, whose `.jj/repo` is a file pointing there — colocated or not."
  [dir]
  (fs/directory? (str (fs/path dir ".jj"))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :string]]}
  git-store
  "The git store behind the jj repository at `dir` — a workspace's included, whose own directory
   holds none — as jj itself names it (`jj git root`), or nil when jj answers none. Reads no
   working copy."
  [dir]
  (let [{:keys [exit out]} (jj! (str dir) "--ignore-working-copy" "git" "root")]
    (when (zero? exit) (not-empty out))))

(defn- origin-fetch-mark
  "The file under the git store behind `dir` holding when nido last `k`ed (:started, :succeeded) a
   fetch of origin there, or nil when `dir` has no store jj names."
  [dir k]
  (some-> (git-store dir) (fs/path (str "nido-origin-fetch." (name k))) str))

(defn- note-origin-fetch! [dir k at]
  (when-let [f (origin-fetch-mark dir k)]
    (let [tmp (str f "." (random-uuid))]
      (spit tmp (str at))
      (fs/move tmp f {:replace-existing true :atomic-move true}))))

(defn ^{:malli/schema [:=> [:cat :Path [:? [:map [:ignore-working-copy? {:optional true} :boolean]
                                                    [:async? {:optional true} :boolean]
                                                    [:timeout-ms {:optional true} :int]]]]
                        [:maybe :ShellResult]]}
  fetch-origin!
  "Fetch origin in checkout `dir`, as `jj git fetch --remote origin` does, recording at the
   repository's git store when it started and, when it succeeded, when it did — whether or not it
   changed anything, which jj's operation log records only when it did. The one way nido fetches
   origin, so `origin-fetch` is the record of every fetch it made in that repository, from any of
   its workspaces. With :ignore-working-copy? it reads the checkout without snapshotting what is
   being edited there. A fetch still running after :timeout-ms, by default as long as any jj command
   may take, is ended and has failed. Returns {:exit :out :err}; with :async? it records the start, runs the
   fetch in the background and returns nil at once."
  [dir & [{:keys [ignore-working-copy? async? timeout-ms]}]]
  (try (note-origin-fetch! dir :started (System/currentTimeMillis)) (catch Exception _ nil))
  (let [fetch (fn []
                (let [args (concat (when ignore-working-copy? ["--ignore-working-copy"])
                                   ["git" "fetch" "--remote" "origin"])
                      r    (if timeout-ms (run-jj dir timeout-ms args) (apply jj! dir args))]
                  (when (zero? (:exit r))
                    (try (note-origin-fetch! dir :succeeded (System/currentTimeMillis)) (catch Exception _ nil)))
                  r))]
    (if async?
      (do (future (try (fetch) (catch Exception _ nil))) nil)
      (fetch))))

(defn ^{:malli/schema [:=> [:cat :Path] [:map [:started [:maybe :int]] [:succeeded [:maybe :int]]]]}
  origin-fetch
  "When nido last started a fetch of origin in the repository behind `dir`, and when one last
   succeeded (`fetch-origin!`), in epoch ms — each nil when none is recorded."
  [dir]
  (let [read (fn [k] (try (some-> (origin-fetch-mark dir k) slurp str/trim parse-long)
                          (catch Exception _ nil)))]
    {:started (read :started) :succeeded (read :succeeded)}))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  base-revset
  "`base` widened to its remote-tracking copy on origin, as a revset: what a branch counts as
   already on its base. A local bookmark nobody moves lags the remote that sessions rebase onto —
   brian's `main` sat days behind `main@origin` — and every commit origin gained in between would
   otherwise read as the branch's own. `present` makes a base with no remote, or no origin, its
   local bookmark alone. Anything other than a bare name (a remote ref, a revset) is returned as
   given, since it already says which copy it means."
  [base]
  (if (and (string? base) (re-matches #"[A-Za-z0-9_./-]+" base))
    (str "(" base " | present(" base "@origin))")
    (str base)))

(defn- forget-lost!
  "Take out what the repository behind `dir` still records of workspace `ws-name` once its directory
   is gone — lost, or left where the repository was carried from — so it can be made again: the name
   jj lists, and the git worktrees whose directories are gone, which git refuses to make again at the
   same path. True once done; nil, changing nothing, where the workspace stands in another directory."
  [dir ws-name]
  (let [{:keys [exit out]} (jj! dir "--ignore-working-copy" "workspace" "root" "--name" ws-name)]
    (when-not (and (zero? (long exit)) (repo? out))
      (jj! dir "--ignore-working-copy" "workspace" "forget" ws-name)
      (when-let [store (git-store dir)]
        (launch/sh! {:dir dir :timeout-ms jj-ms} "git" "--git-dir" store "worktree" "prune"))
      true)))

(defn ^{:malli/schema [:=> [:cat :Path :Path :string] [:maybe :string]]}
  on-main!
  "A workspace of the repository behind checkout `dir`, at `path` and named `ws-name`, made if it is
   missing — also where the repository still lists it in a directory that is gone (`forget-lost!`) —
   with origin fetched (`fetch-origin!`) and its working copy moved onto main as origin
   holds it (`base-revset`) whenever it sits anywhere else — `path`, or nil when jj could not make
   or move it. For a reader that must see main rather than whatever a person's checkout holds: a
   project's own checkout is theirs, and nothing keeps it current. Nobody edits in it; a reader
   holding it while another moves it is kept out by a lock beside it."
  [dir path ws-name]
  (let [path (str (fs/absolutize path))
        lock (str path ".lock")]
    (fs/create-dirs (fs/parent path))
    (with-open [ch (java.nio.channels.FileChannel/open
                    (fs/path lock)
                    (into-array java.nio.file.OpenOption
                                [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))]
      (let [_lk  (.lock ch)
            main (base-revset "main")
            add! #(zero? (long (:exit (jj! (str dir) "workspace" "add" "--name" ws-name "-r" main path))))]
        (when (or (repo? path) (add!) (and (forget-lost! (str dir) ws-name) (add!)))
          (fetch-origin! path {:ignore-working-copy? true})
          (jj! path "workspace" "update-stale")
          (let [at   (fn [rev] (let [{:keys [exit out]} (jj! path "--ignore-working-copy" "log" "--no-graph"
                                                             "-r" rev "-T" "commit_id")]
                                 (when (zero? (long exit)) (first (str/split-lines out)))))
                head (at (str "latest(" main ")"))]
            (when (and head (not= head (at "@-")))
              (jj! path "new" head))
            (when (= head (at "@-")) path)))))))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :string]]}
  current-change-id
  "Get the change_id of @ in the given directory."
  [dir]
  (let [{:keys [exit out]} (jj! dir "log" "-r" "@" "-T" "change_id" "--no-graph")]
    (when (zero? exit) out)))

(defn- exact-file
  "The fileset naming exactly the file `rel` (relative to the workspace root) — never `rel` bare,
   which jj parses as a pattern, trimming the whitespace it ends in and globbing what it holds."
  [rel]
  (str "root-file:\"" (str/escape rel {\\ "\\\\" \" "\\\"" \newline "\\n" \tab "\\t" \return "\\r"}) "\""))

(def ^:private files-per-show
  "How many files one `jj file show` is asked for: enough that a revision of thousands costs tens
   of processes, few enough that their names fit one command line."
  200)

(defn- write-batch!
  "Write each of `files` as it stood at `rev` under `dir`, read by one `jj file show`, and answer
   the set written. One jj did not answer for is absent from it, for the caller to ask for alone.

   The bytes as they stood: a source file's code is read from them, a resource may be binary, and
   what a reading digests is the revision's file — never jj!'s trimmed rendering of it, nor a text
   decoding of its bytes. So the output is cut as Latin-1, which maps every byte to one character
   and back, at a mark made for this call, which no file holds."
  [worktree rev dir flags files]
  (let [mark (str (random-uuid))
        out  (fs/create-temp-file {:prefix "nido-show-"})]
    (try
      (let [{:keys [exit]} (apply launch/sh! {:dir worktree :timeout-ms jj-ms :out-file (str out)}
                                  "jj" "file" "show" "-r" rev "-T" (str "\"" mark "\" ++ path ++ \"\\0\"")
                                  (concat (map exact-file files) flags))
            asked (set files)]
        (if-not (zero? (long exit))
          #{}
          (into #{}
                (keep (fn [piece]
                        (let [cut (str/index-of piece "\u0000")
                              f   (when cut (String. (.getBytes ^String (subs piece 0 cut) "ISO-8859-1") "UTF-8"))]
                          (when (asked f)
                            (let [target (fs/path dir f)]
                              (fs/create-dirs (fs/parent target))
                              (fs/write-bytes target (.getBytes ^String (subs piece (inc cut)) "ISO-8859-1"))
                              f)))))
                (rest (str/split (String. ^bytes (fs/read-all-bytes out) "ISO-8859-1")
                                 (re-pattern mark) -1)))))
      (finally (fs/delete-if-exists out)))))

(defn- names-nothing?
  "Whether a jj that exited non-zero with `err` answered that the revision names nothing — no such
   revision, or a revset that resolves to none. Any other failure answers nothing about it."
  [err]
  (boolean (re-find #"(?m)^Error: Rev(ision `.*` doesn't exist|set `.*` didn't resolve to any revisions)" (str err))))

(defn- materialize!
  "Write the files under `dirs` that `keep?` admits, and every file `paths` names, as they stood at
   `rev`, into a fresh directory named with `prefix`, beside a link to every other top-level entry
   of `worktree`, and answer it — nil when the revision names nothing. `flags` are handed to every
   jj call. A top-level directory holding a named file is the revision's, never linked, so it holds
   only the files named; a named file the revision does not hold is left out. A file it does hold
   that jj could not read throws, naming it as `:unreadable`, and leaves no directory: a tree
   missing it would read as a smaller revision. So does a listing jj did not answer, naming the
   revision: it would read as one that names nothing."
  [worktree rev dirs prefix keep? flags paths]
  ;; each path NUL-terminated and read untrimmed: a path is the revision's exactly, whatever
  ;; whitespace it ends in
  (let [{:keys [exit out err]} (apply launch/sh! {:dir worktree :timeout-ms jj-ms}
                                      "jj" "file" "list" "-r" rev "-T" "path ++ \"\\0\"" flags)]
    (if-not (zero? (long exit))
      (when-not (names-nothing? err)
        (throw (ex-info (str "the files of " rev " could not be listed: " (str/trim (str err)))
                        {:unreadable rev :rev rev :exit exit})))
      (let [named  (set paths)
            top    #(first (str/split % #"/"))
            under? (fn [f] (some #(str/starts-with? f (str % "/")) dirs))
            wanted (->> (str/split (str out) #"\u0000")
                        (remove empty?)
                        (filter (fn [f] (or (named f) (and (keep? f) (under? f))))))
            dir    (shared-tmp/create-dir! prefix)
            ;; a materialized dir's root, a root holding a named file, and every root a written
            ;; file sits in or is, are the revision's; a classpath cache or a VCS store is the
            ;; worktree's own — none is to be read, or written, through a link
            unlinked (-> #{".cpcache" ".git" ".jj"}
                         (into (map top) dirs)
                         (into (map top) (filter #(str/includes? % "/") paths))
                         (into (map top) wanted))]
        (try
          (doseq [entry (fs/list-dir worktree)
                  :let [nm (str (fs/file-name entry))]
                  :when (not (or (unlinked nm) (named nm)))]
            (fs/create-sym-link (fs/path dir nm) (fs/absolutize entry)))
          (doseq [batch (partition-all files-per-show wanted)
                  :let [written (write-batch! worktree rev dir flags batch)]
                  f (remove written batch)]
            (let [target (fs/path dir f)]
              (fs/create-dirs (fs/parent target))
              ;; `f` is one the revision lists, and jj answers 0 for a symlink or a conflicted file
              ;; too, so any other exit is a read that failed
              (let [{:keys [exit err]} (apply launch/sh! {:dir worktree :timeout-ms jj-ms :out-file (str target)}
                                              "jj" "file" "show" "-r" rev (exact-file f) flags)]
                (when-not (zero? (long exit))
                  (throw (ex-info (str f " could not be read at " rev ": " (str/trim (str err)))
                                  {:unreadable f :rev rev :exit exit}))))))
          (str dir)
          (catch Throwable e (fs/delete-tree dir) (throw e)))))))

(defn ^{:malli/schema [:=> [:cat :string :string [:vector :string] [:vector :string]] [:maybe :string]]}
  materialize-files!
  "Every file under `dirs`, and the files `paths` names
   (relative to `worktree`) besides, as they stood at `rev`, beside a link to everything else
   `worktree` holds. A top-level directory holding a named file or under `dirs` is the revision's,
   not linked, so it holds only those files — a reading handed them reads nothing else from it. A
   named file the revision does not hold is left out: at the base, a file the change adds does not
   exist yet. Throws when its files could not be listed, or one it does hold could not be read. The implementation review's base reading is the caller: the change's files at its
   base, the spec dirs and every classpath root as `dirs` — its code and the resources it reads."
  [worktree rev dirs paths]
  (materialize! worktree rev dirs "nido-design-base-" (constantly true) [] paths))

(defn ^{:malli/schema [:=> [:cat :string :string [:vector :string]] [:maybe :string]]}
  materialize-spec-dirs!
  "Write the spec dirs as they stood at `rev` into a fresh directory, beside a link to everything
   else the worktree holds, and answer it. The caller deletes it, which removes the links and never
   what they point at.

   The design seam (`nido.design.check`) is handed the directory and never the revision: whoever
   holds the revision resolves it here to a tree — the design diff, the landing gate, the
   dashboard's explorer — so the seam reads a declaration without knowing how it was fetched.

   The links are what let fukan run there at all. Its documented command resolves the `:fukan`
   alias from the project's `deps.edn` where it runs, and puts that directory on the classpath as
   `.` — so a directory holding the declaration alone has no fukan to read it with, and one linking
   the worktree's spec dirs reads the wrong declaration. Only the spec dirs are the base's; what
   reads them is the worktree's, as it is at the other end of a diff.

   File by file rather than a second workspace: a workspace costs a checkout of the whole repo
   and has to be forgotten afterwards, and what is wanted is a few dozen small files. nil when
   the revision names nothing, which is the caller's cue to say so rather than to diff against
   an empty design and report the whole declaration as new. Throws when its files could
   not be listed, or one of them could not be read."
  [worktree rev spec-dirs]
  (materialize! worktree rev spec-dirs "nido-design-base-" #(str/ends-with? % ".clj") [] []))

(defn ^{:malli/schema [:=> [:cat :string :string [:vector :string]] [:maybe :string]]}
  materialize-tree!
  "Write every file under `dirs` as it stood at `rev` into a fresh directory, beside a link to
   everything else `worktree` holds, and answer it — nil when the revision names nothing. The
   caller deletes it. Throws when its files could not be listed, or one of them could not be read.

   `materialize-spec-dirs!` for a reading that needs the code as well as the declaration: fukan's
   domain readings, and its explorer drawing a plane its producers read from the source, read
   the source roots at the revision, so those are written whole rather than only their `.clj`
   declarations. Read without snapshotting the working copy: `worktree` may be a person's
   checkout, and naming a revision must not record their edits."
  [worktree rev dirs]
  (materialize! worktree rev dirs "nido-tree-" (constantly true) ["--ignore-working-copy"] []))
