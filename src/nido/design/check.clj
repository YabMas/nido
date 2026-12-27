(ns nido.design.check
  "Does this worktree's code still stand up the design the project declared?

   nido drives projects; a project may declare its high-level structure as a fukan model in
   `canvas/`, and fukan will say whether the code obeys it. This namespace is the seam between
   the two: it locates a project's model, runs the checker over a worktree, and returns findings
   as data for whoever asked — a briefing being composed, a review stage, a landing gate.

   Two things it deliberately is not:

   - It is not a checker. Fukan owns what a violation is; this shells to `fukan.check` and reads
     what comes back. A second opinion about the design living here would be a second design.
   - It is not an opinion about what to DO with a violation. A session briefing wants to warn, a
     landing gate wants to refuse, a review loop wants to hand it to a fixer. Those are the
     callers' calls, which is why every reading here returns a status rather than exiting.

   A project with no `canvas/` answers `:unmodelled`, and that is not a failure. Most projects
   nido drives declare no design at all, and a seam that reported them as broken would be
   switched off within a week — after which it would not be there for the projects that do."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as e]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]
            [nido.platform.project :as project]
            [nido.platform.shared-tmp :as shared-tmp])
  (:import [java.nio.channels FileChannel]
           [java.nio.file OpenOption StandardOpenOption]
           [java.security MessageDigest]))

(def default-design
  "What a modelled project looks like when it says nothing: fukan's own conventions.

   `:cmd` is the documented way to consume fukan from another project — a `:fukan` alias whose
   `:extra-paths [\".\"]` puts the consumer's root on the classpath, making `canvas/` both
   discoverable and requirable. The VERB is appended to it, so one entry covers both questions a
   project can ask. A project that consumes fukan differently overrides it."
  {:src       "src"
   :spec-dirs ["canvas"]
   :cmd       ["clojure" "-M:fukan" "-m" "fukan.cli"]
   ;; No selection by default: most projects declare a design small enough to read whole, and a
   ;; default that scoped it would silently hide the rest. A project whose design has outgrown a
   ;; briefing sets `:select` in its registry entry — datalog `:where` clauses binding `?n`,
   ;; e.g. `[(Band ?n)]` for the architecture without the element detail underneath it.
   :select    nil})

(def ^:private check-timeout-ms
  "How long to wait for the checker, and for the element listing that shares its model build.
   It is a cold JVM plus a model build over the whole code tree plus every law, and on nido's own
   tree that is minutes: about two of them on a loaded host (11.5k structures, 32k relations),
   with fukan itself allowing each law 120s before it answers undecidable on its own. The ceiling
   exists only so a WEDGED checker cannot hold a landing or a review round forever; set below the
   checker's real cost, it answers `nobody could tell` for a check that would have answered.
   No session start waits on it — a briefing asks for the document (`describe`), whose budget
   is its own."
  600000)

(def ^:private describe-timeout-ms
  "How long to wait for a design DOCUMENT. Shorter than the check's budget on purpose: the
   model build behind it reads no code at all (~0.5s; the rest is JVM start), and this one is
   in the path of a session briefing, which must not sit for minutes waiting to say something
   it can equally well not say."
  60000)

(def ^:private render-admission-ms
  "How long a render's Job may wait to be admitted. A session's start holds a lease of its own
   while it waits for its briefing's render, so starts waiting for renders the machine has no room
   for, because of the starts, would wait on each other for good."
  60000)

(defn- config-of
  "The design configuration `project-name`'s registry entry lays over the defaults."
  [project-name]
  (assoc (merge default-design (:design (project/get-project (name project-name))))
         :project (name project-name)))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :string]]}
  spec-dirs
  "The dirs, relative to a worktree root, where `project-name` keeps its design declaration —
   whether or not they hold one in any given tree. `design-of` answers whether they do."
  [project-name]
  (vec (:spec-dirs (config-of project-name))))

(def ^:private worktree-file
  "A file at a worktree's root by which the tree says how fukan is to be run over it."
  "fukan.edn")

(defn- worktree-config
  "The `:cmd` the worktree's own `fukan.edn` states, or nothing. It is read from the tree being
   checked, not from the registry, because how the checker must be run belongs to the code it
   reads: a branch that adds a source root outside `src` — nido's dock library — has to be checked
   with it, and main, which has no such root, without. Only `:cmd` is taken; the rest of the file
   is the command's own to read."
  [worktree]
  (let [f (fs/path worktree worktree-file)]
    (when (fs/regular-file? f)
      (try (select-keys (edn/read-string (slurp (str f))) [:cmd])
           (catch Exception _ nil)))))

(defn ^{:malli/schema [:=> [:cat :project/id :string] [:maybe :DesignConfig]]}
  design-of
  "The design configuration for `project-name` in `worktree`, or nil when the project declares
   no design.

   Detection is by CONVENTION, not registration: a project is modelled iff its spec-dirs hold
   `.clj` files. Nothing to add to the registry, nothing to keep in sync with the tree — the
   canvas is checked into the repo, so its presence in a worktree is already the truth about
   whether that branch has a design. A project whose layout differs (a `src/main` root, a
   canvas somewhere else) overrides via `:design` in the project registry. A worktree whose
   `fukan.edn` names a `:cmd` is checked with that command (`worktree-config`).

   `project-name` may be a string or a keyword — callers hold it both ways, and a lookup that
   silently missed on the wrong one would fall back to the defaults and check the wrong tree."
  [project-name worktree]
  (let [cfg   (merge (config-of project-name) (worktree-config worktree))
        dirs  (for [d (:spec-dirs cfg)] (fs/path worktree d))
        files (mapcat #(when (fs/directory? %) (fs/glob % "**.clj")) dirs)]
    (when (seq files)
      (assoc cfg :files (mapv str (sort-by str files))))))

(def fukan-memory-max
  "The memory one fukan verb may hold: it runs in a :job Enclosure of its own capped at this, with
   no swap, wherever it is called from — a Job, a session briefing in the core, a person's shell.
   In nido's runtime that is its container's --memory, and its JVM sizes its default heap to three
   quarters of it (`-XX:MaxRAMPercentage=75`, the container driver's JAVA_OPTS); the harness's
   driver, outside the runtime, caps nothing. A verb
   the cap kills exits by signal, which reads as `:undecidable` like any check that did not
   complete."
  (* 8 1024 1024 1024))

(def fukan-caps
  "The caps of a fukan verb's :job Enclosure, as the Enclosure port takes them."
  {:memory fukan-memory-max})

(defn ^{:malli/schema [:=> [:cat [:sequential :string] :string :string [:sequential :string]] [:sequential :string]]}
  fukan-argv
  "The argv that runs fukan verb `verb` with `flags` through the configured `cmd`. Every fukan verb
   nido starts, a long-lived one included, starts so, in a :job Enclosure capped by `fukan-caps`
   its starter names; `worktree` is the tree it reads, which its starter runs it in."
  [cmd _worktree verb flags]
  (concat cmd [verb] flags))

(def ^:dynamic *runner*
  "The job port: (fn [argv {:dir :env :timeout-ms :caps}]) running a fukan process to its end as a
   :fukan-check Job in a :job Enclosure with `:caps` — owned by the calling Job, else its clutch's operator — answered as
   platform-launch's CallResult. The Design band reaches no job-client, so it arrives here, bound
   by every composition root that checks a design (bb.edn's :init). Unbound, no fukan process
   starts: a check never runs as no Job by omission [jobs-by-type]."
  nil)

(defn- run-check!
  "Run fukan `argv` in `dir` for at most `timeout-ms` through the job port: its {:exit :out :err},
   or `::timeout` once its budget ended it. A check that could not be started answers exit -1 with
   why on :err, and `:not-started true`, so no reader takes it for a run fukan finished. `on-start`, when given, is called once its Job is admitted and runs."
  [argv dir timeout-ms & [on-start]]
  (let [r (if-let [f *runner*]
            (f (vec argv) (cond-> {:dir (str dir) :timeout-ms timeout-ms :caps fukan-caps}
                            on-start (assoc :on-start (fn [_] (on-start)))))
            {:not-started true :message "no job port is bound in this process: a fukan check runs only as a Job"})]
    (cond (:timed-out r)   ::timeout
          (:not-started r) {:exit -1 :out "" :err (str (:message r)) :not-started true}
          :else            r)))

(defn- unanswered
  "Why fukan's finished run `done` gave no answer, where its output says nothing better: what it
   printed on stderr, and its exit. The exit is always named — a run killed by a signal prints
   nothing of it, and what stands on stderr is then a warning of an earlier moment."
  [{:keys [exit err not-started]}]
  (let [e (str/trim (str err))]
    (cond
      (str/blank? e) (str "fukan exited " exit)
      not-started    e
      :else          (str e " (fukan exited " exit ")"))))

(defn- run-fukan
  "Run one fukan verb over `worktree`, once its Job is admitted, or `::timeout`.
   The verb is appended to the configured `:cmd`, so a project that consumes fukan differently
   overrides one thing rather than two; it runs as a :fukan-check Job in a :job Enclosure capped
   by `fukan-caps`. `on-start`, when given, is called once its Job is admitted and runs."
  [{:keys [cmd]} worktree verb flags timeout-ms & [on-start]]
  ;; The Job's admission is its memory gate: the program runs on that allocation and takes no
  ;; lease of its own inside it [nested-work-runs-on-its-allocation].
  (run-check! (vec (fukan-argv cmd (str worktree) verb flags)) worktree timeout-ms on-start))

(defn- run-soon
  "`run-fukan`, or `::not-admitted` where its Job is still waiting to be admitted `wait-ms` after it
   was asked for — which cancels it."
  [design worktree verb flags timeout-ms wait-ms]
  (let [begun (promise)
        run   (future (try (run-fukan design worktree verb flags timeout-ms #(deliver begun true))
                           (finally (deliver begun true))))]
    (if (deref begun wait-ms nil)
      @run
      (do (future-cancel run) ::not-admitted))))

(defn- unrendered-message
  "Why a render that ran out of time did, and what to do about it.

   The two cases are not the same problem and must not get the same sentence. Asked WITHOUT a
   selection, the budget is not the fault — a whole model is simply more than a session can
   wait for, and the fix is to ask for less; nido's own canvas renders in seconds scoped to its
   bands and does not finish at all unscoped. Asked WITH one and still too slow, the selection
   is not the missing piece and saying so would send the reader after a knob they already
   turned."
  [{:keys [spec-dirs]} select]
  (str "the design did not render within " (quot describe-timeout-ms 1000) "s"
       (if select
         (str ", even scoped to " (pr-str select) "."
              " Reproduce it with `clojure -M:fukan -m fukan.cli describe --spec-dirs "
              (str/join "," spec-dirs) " --select '" (pr-str select) "'`.")
         (str ", and nothing narrowed it. A whole model is more than a session start can wait"
              " for once a project has more than a few dozen declarations. Ask fukan for the"
              " part that governs the area — `--select '[(Band ?n)]'` for the architecture —"
              " and record it as `:select` on the project's registry entry, or as `:scope` on"
              " the workstream's baseline."))))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:? [:maybe :any]]] :DesignDocument]}
  describe
  "The project's declared design as a document:

     {:status :unmodelled}                      no design declared — nothing to render
     {:status :described   :document \"…\"}      the declaration, as fukan renders it
     {:status :undecidable :error \"…\"}         fukan did not answer

   Asked of FUKAN rather than read off disk. Fukan is what knows what a design is: which
   vocabularies the project actually instantiated, which nodes are its own rather than the
   meta-grammar's, and how an instance was authored. Reading `canvas/**.clj` instead worked
   only for the case where a design happens to be one hand-written file — it pasted requires
   and helper fns along with the declarations, said nothing about a model that is partly
   extracted, and offered no way to select. `bands.clj` is a structure expressed through fukan,
   not a privileged shape this seam should know the outline of.

   `:undecidable` is reported rather than folded into `:unmodelled`, for the reason `check`
   keeps them apart and one sharper. A render is asked for at `session:up`, where the only
   available failure was to omit the section — so a project whose design is too large to render
   inside the budget briefed exactly like a project with no design at all, and the agent was
   told nothing either way. The larger the design, the more certainly it vanished.

   The document is COMPLETE, and the reader that has a budget is the one that applies it. This
   used to truncate at a briefing's cap, which is a fact about a briefing rather than about a
   design — and a second reader arrived that compares two renderings, for which a shared cap is
   not a smaller answer but a wrong one: every change past the cut would read as no change."
  ([project-name worktree] (describe project-name worktree nil))
  ([project-name worktree scope]
   (if-let [design (design-of project-name worktree)]
     (let [{:keys [spec-dirs]} design
           ;; an explicit scope WINS over the project's configured default: the caller that has
           ;; one got it from a baseline that read the code, and the default was set by someone
           ;; who had not
           select (or scope (:select design))
           done   (run-soon design worktree "describe"
                            (cond-> ["--spec-dirs" (str/join "," spec-dirs)]
                              select (conj "--select" (pr-str select)))
                            describe-timeout-ms render-admission-ms)]
       (cond
         (= ::not-admitted done)
         {:status :undecidable
          :error  (str "the design was not rendered: the machine had no room for the render's Job within "
                       (quot render-admission-ms 1000) "s (bb nido:queues:show says what holds it). "
                       "Run bb nido:design:check, or fukan describe, once it has.")}

         (= ::timeout done)
         {:status :undecidable :error (unrendered-message design select)}

         (not (zero? (long (:exit done))))
         {:status :undecidable
          :error  (unanswered done)}

         (str/blank? (str/trim (str (:out done))))
         {:status :undecidable :error "fukan rendered an empty document"}

         :else
         {:status :described :document (str/trim (:out done))}))
     {:status :unmodelled})))

(def ^:private revision-timeout-ms
  "How long reading which fukan answers may take: one classpath resolution, normally cached, and
   one jj read. Past it the revision is unread and the check runs as it would have."
  60000)

(defn- run-quietly
  "Run `argv` in `dir` and answer its {:exit :out :err}, or nil when it did not finish within
   `revision-timeout-ms` or could not start."
  ([argv dir] (run-quietly argv dir nil))
  ([argv dir extra-env]
   (let [r (launch/call! (vec argv) (cond-> {:dir (str dir) :timeout-ms revision-timeout-ms}
                                      extra-env (assoc :env extra-env)))]
     (when (:exit r) r))))

(defn- unread!
  "Throw that `what` could not be read, with the stderr of `out` when it has one."
  [what out]
  (throw (ex-info (str what (when-let [e (not-empty (str/trim (str (:err out))))] (str ": " e))) {})))

(defn- files-differ?
  "Whether the files under `root` differ from `tree`, the git tree of the commit the working copy
   sits on — its edits, snapshotted by jj or not. Read through the git store jj keeps
   (`git-dir`) over a throwaway index, so neither jj's working copy, its store's refs nor the
   workspace's files are written: an index read from `tree` is refreshed against the files, and
   any tracked file changed or gone, or any file git would track that `tree` lacks, is a
   difference. Throws when the store cannot answer."
  [root git-dir tree]
  (let [index (fs/create-temp-file {:prefix "nido-fukan-index"})
        env   {"GIT_DIR" (str git-dir) "GIT_WORK_TREE" (str root) "GIT_INDEX_FILE" (str index)}
        git   (fn [& argv] (run-quietly (into ["git"] argv) root env))]
    (try
      (let [read (git "read-tree" tree)]
        (when-not (and read (zero? (long (:exit read))))
          (unread! (str "git could not read the tree of " root "'s working copy") read))
        (git "update-index" "-q" "--refresh")
        (let [changed (git "diff-files" "--quiet")
              others  (git "ls-files" "--others" "--exclude-standard" "--exclude=/.jj/" "-z")]
          (when-not (and changed (#{0 1} (long (:exit changed))))
            (unread! (str "git could not compare the files of " root) changed))
          (when-not (and others (zero? (long (:exit others))))
            (unread! (str "git could not list the untracked files of " root) others))
          (or (= 1 (long (:exit changed))) (not (str/blank? (:out others))))))
      (finally (fs/delete-if-exists index)))))

(defn- classpath-argv
  "The argv that prints the classpath the configured `cmd` runs fukan on: its tokens before the
   main namespace's `-m`, `-Spath` after the executable. nil for a command that is not a
   `clojure`/`clj` invocation naming a main namespace, whose classpath nido cannot ask for."
  [cmd]
  (let [[exe & args] cmd
        [before after] (split-with #(not= "-m" %) args)]
    (when (and (#{"clojure" "clj"} (some-> exe fs/file-name str)) (second after))
      {:argv (into [exe "-Spath"] before)
       :main (second after)})))

(def ^:private fukan-cli "The namespace fukan's command line is." "fukan.cli")

(defn- providing-root
  "The root of the dependency on `classpath` that provides namespace `main`: the classpath entry
   holding its source file, walked up to the nearest directory with a deps.edn — the root
   `:local/root` names — or the jar itself. nil when no entry holds it."
  [classpath dir main]
  (let [rel   (str (str/replace (munge main) "." "/") ".clj")
        entry (some (fn [e]
                      (let [p (fs/path dir e)]
                        (cond (and (fs/directory? p) (fs/exists? (fs/path p rel))) p
                              (and (str/ends-with? e ".jar") (fs/exists? p))
                              (when (some #(= rel (str %))
                                          (try (with-open [z (java.util.zip.ZipFile. (str p))]
                                                 (mapv #(.getName ^java.util.zip.ZipEntry %)
                                                       (enumeration-seq (.entries z))))
                                               (catch Exception _ [])))
                                p))))
                    (str/split (str/trim (str classpath)) #":"))]
    (when entry
      (let [entry (fs/canonicalize entry)]
        (if (fs/directory? entry)
          (or (some #(when (fs/exists? (fs/path % "deps.edn")) %)
                    (take-while some? (iterate fs/parent entry)))
              entry)
          entry)))))

(defn- checkout-operation
  "The jj operation `root`'s files were last checked out or snapshotted at, read from the
   workspace's own record of it (`.jj/working_copy/checkout`, field 2 of jj's Checkout message),
   as hex. The view jj answers in is the repo's newest operation, which another workspace can have
   moved past the files on disk — a stale workspace — so it is this operation's @ that names the
   source fukan runs. Throws when the record cannot be read."
  [root]
  (let [bs (try (fs/read-all-bytes (fs/path root ".jj" "working_copy" "checkout"))
                (catch Exception _ (byte-array 0)))
        n  (alength ^bytes bs)
        varint (fn [i] (loop [i i shift 0 v 0]
                         (when (< i n)
                           (let [b (bit-and 0xff (aget ^bytes bs i))
                                 v (bit-or v (bit-shift-left (bit-and b 0x7f) shift))]
                             (if (< b 0x80) [v (inc i)] (recur (inc i) (+ shift 7) v))))))]
    (or (loop [i 0]
          (when-let [[k i] (when (< i n) (varint i))]
            (case (int (bit-and k 7))
              0 (when-let [[_ i] (varint i)] (recur i))
              2 (when-let [[len i] (varint i)]
                  (if (and (= 2 (bit-shift-right k 3)) (<= (+ i len) n))
                    (apply str (map #(format "%02x" (bit-and 0xff %)) (java.util.Arrays/copyOfRange ^bytes bs (int i) (int (+ i len)))))
                    (recur (+ i len))))
              nil)))
        (throw (ex-info (str "the operation " root "'s files were checked out at could not be read") {})))))

(defn- registered-checkout?
  "Whether `root` is the fukan project's registered checkout."
  [root]
  (boolean (when-let [d (:directory (project/get-project "fukan"))]
             (and (fs/exists? d) (= (str (fs/canonicalize d)) (str root))))))

(defn- checkout-revision
  "The revision of `root`, the top of a git checkout — a git dependency's fetched tree, a linked
   worktree or a plain clone: the commit its HEAD names, and whether its files differ from that
   commit's tree (`files-differ?`). Throws when git cannot say."
  [root]
  (let [ask    (fn [what & argv]
                 (let [r (run-quietly (into ["git"] argv) root)]
                   (when-not (and r (zero? (long (:exit r))) (not (str/blank? (:out r))))
                     (unread! (str "git could not read " what " of " root) r))
                   (str/trim (:out r))))
        commit (ask "the commit" "rev-parse" "--verify" "HEAD^{commit}")]
    {:kind         :checkout
     :root         (str root)
     :commit       commit
     :edited       (files-differ? root (ask "the store" "rev-parse" "--absolute-git-dir") (str commit "^{tree}"))
     :working-copy (registered-checkout? root)}))

(defn ^{:malli/schema [:=> [:cat :DesignConfig :string] :FukanRevision]}
  fukan-revision
  "Which fukan the configured command resolves, read as a check starts: the root that provides
   fukan's CLI (`fukan.cli`) on the command's classpath — whatever namespace the command enters
   through, a wrapper the worktree holds included; the command's main namespace only where no
   entry provides fukan's CLI — (`clojure -Spath` over the command's own
   aliases, in `worktree`) and, where that root is a jj workspace, the commit its working copy
   sits on, whether the copy holds edits of its own, and whether the root is the fukan project's
   registered checkout (`:working-copy`) rather than a workspace kept for a pin. The root is the
   one providing fukan's own `fukan.cli` where the classpath holds it, else `main`'s: a main that
   wraps fukan (a project's own script on the alias's `.` path) is provided by the worktree. The commit is read
   at the operation the files were checked out at (`checkout-operation`), not at jj's newest, so a
   workspace another one has made stale names the commit its files hold. A root that is no jj
   workspace but the top of a git checkout — as a git dependency's fetched tree is — is read the
   same way through git (`checkout-revision`).

   Reads and never moves it: jj is asked with --ignore-working-copy, so not even a snapshot is
   taken — the pin advances only when a person moves it, on purpose. Whether the copy holds edits
   is read from the files on disk against the tree of the commit reported (`files-differ?`), never
   from jj's record of the copy, since the files are what fukan runs. Whatever cannot be read —
   a copy on a merge, whose tree is no one commit's, included — is said under `:unread`, and the
   check it is carried on answers the same either way.

   The classpath is asked for in `worktree`, the very directory the check hands `run-fukan`, by
   the same executable under the same environment, so it reads every input the command's own
   resolution reads: the worktree's deps.edn (a `:fukan` alias the project declares), the user's
   (`CLJ_CONFIG`, else `XDG_CONFIG_HOME`/clojure, else ~/.clojure), and the PATH the executable is
   found on. Never re-derived from the design's `:files`: a worktree under a directory whose name
   repeats a spec dir would read another directory's deps than the one fukan ran in. Every other
   field is read off the root that classpath names."
  [{:keys [cmd]} worktree]
  (let [worktree (str worktree)]
   (try
     (let [{:keys [argv main]} (or (classpath-argv cmd)
                                   (throw (ex-info (str "the configured command " (pr-str (vec cmd))
                                                        " is no clojure -m invocation whose classpath can be read")
                                                   {})))
           cp   (run-quietly argv worktree)
           _    (when-not (and cp (zero? (long (:exit cp))))
                  (throw (ex-info (str "the classpath of " (str/join " " argv) " could not be read"
                                       (when-let [e (not-empty (str/trim (str (:err cp))))] (str ": " e)))
                                  {})))
           ;; fukan answers whatever the command enters through: a project may enter through a
           ;; wrapper of its own (nido's scripts.fukan-roots, in the worktree), and which fukan that
           ;; runs is the root providing fukan's CLI on the same classpath, never the wrapper's
           root (or (providing-root (:out cp) worktree fukan-cli)
                    (providing-root (:out cp) worktree main)
                    (throw (ex-info (str "there is no fukan here: nothing on the classpath of `" (str/join " " argv) "` provides "
                                                    (str/join " or " (distinct [fukan-cli main]))) {})))]
       (if-not (fs/directory? (fs/path root ".jj"))
         (if (fs/exists? (fs/path root ".git"))
           (checkout-revision root)
           {:kind :root :root (str root)})
         (let [jj   (fn [& argv] (run-quietly (into ["jj" "--ignore-working-copy" "--no-pager" "-R" (str root)] argv) root))
               out  (jj "--at-op" (checkout-operation root) "log" "-r" "@" "--no-graph" "-T"
                        "parents.map(|c| c.commit_id()).join(\",\")")
               parents (when (and out (zero? (long (:exit out)))) (str/trim (str (:out out))))
               _    (when (str/blank? parents)
                      (unread! (str "jj could not read the working copy of " root) out))
               ;; a merge's tree is no commit's tree, so there is no one commit to compare the files with
               _    (when (str/includes? parents ",")
                      (unread! (str "the working copy of " root " sits on a merge of " parents
                                    ", so whether its files hold edits cannot be read") nil))
               gd   (jj "git" "root")
               _    (when-not (and gd (zero? (long (:exit gd))) (not (str/blank? (:out gd))))
                      (unread! (str "jj names no git store for " root ", so its edits cannot be read") gd))]
           {:kind         :workspace
            :root         (str root)
            :commit       parents
            ;; the files fukan runs, against the commit reported — never jj's recorded `empty`,
            ;; which neither sees an edit since its last snapshot nor one reverted after it
            :edited       (files-differ? root (str/trim (:out gd)) (str parents "^{tree}"))
            :working-copy (registered-checkout? root)})))
     (catch Exception e
       {:kind :unread :unread (or (ex-message e) (str (class e)))}))))

(defn- parse-report
  "Read the checker's stdout. Unparseable output is UNDECIDABLE rather than clean: stdout is
   the report, and if it is not a report then nothing was decided. Lines before the report that
   are not EDN — what the Clojure CLI prints as it fetches a cold classpath (`Downloading: …`) — are
   passed over: the report is the map that starts a line."
  [out]
  (let [read-map (fn [s] (try (let [r (edn/read-string s)] (when (map? r) r)) (catch Exception _ nil)))]
    (or (read-map out)
        (some->> (re-find #"(?s)(?:^|\n)(\{.*)" (str out)) second read-map))))

;; ---------------------------------------------------------------------------------------------
;; The heavy readings — `check` and `elements` — are each a cold JVM and a model build over the
;; whole code tree, CPU-bound and single-threaded for minutes. Started side by side from every
;; session, review round and landing on the host, they starved each other until none finished
;; inside its budget (five at once on a loaded 14-core host each got ~7% of a core and all timed
;; out at 600s), and every design check and review on the host answered undecidable together.
;; Two things stop that: a reading whose inputs were already read is answered from what was
;; printed then, or from the identical reading running now; and every reading is a :fukan-check
;; Job, admitted by the host's gate against the machine's memory and cores, so no more of them run
;; at once than the machine can take.
;;
;; Nothing here holds a reading back in front of the gate. A host-wide slot taken before a
;; reading's Job was admitted, and held while it waited there, put a second line in front of the
;; gate's own, ordered by who locked first: a reading made inside a Job, which the gate asks for
;; ahead of every start that is not nested [order-is-class-then-arrival], queued behind readings
;; the gate held — and where those waited on memory its own ancestors held, it never got its turn
;; (2026-12-18: two landings' checks sat an hour each behind two readings starved at the gate,
;; behind the landing's own leases). An identical reading is waited on only once it runs, which
;; its Job's budget bounds.

(def ^:private inflight-wait-ms
  "How long a heavy reading waits for the identical reading running now to answer before it
   answers as one that did not finish. Not counted against its run budget."
  (* 60 60 1000))

(def ^:private cache-max-age-ms
  "How long a remembered reading is kept on disk."
  (* 3 24 60 60 1000))

(defn- gate-dir
  "The machine's directory for fukan's in-flight locks and remembered readings: one per
   machine directory, so every clutch on the host shares it and a test run (its own
   NIDO_MACHINE) has its own."
  []
  (fs/path (clutch/machine-dir) "fukan-gate"))

(def ^:private held-here
  "The lock files this process holds. The host drops a process's lock on a file when the process
   closes any channel of it, so a file held here is never opened a second time to try it."
  (atom #{}))

(defn- try-lock
  "`f`'s exclusive lock, for `unlock!`, or nil when another reading — of this process or another —
   holds it."
  [f]
  (locking held-here
    (when-not (contains? @held-here (str f))
      (fs/create-dirs (fs/parent f))
      (let [ch (FileChannel/open (.toPath (fs/file f))
                                 (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
        (try
          (if (.tryLock ch)
            (do (swap! held-here conj (str f)) {:file (str f) :channel ch})
            (do (.close ch) nil))
          (catch Throwable t (.close ch) (throw t)))))))

(defn- unlock! [{:keys [file ^FileChannel channel]}]
  (locking held-here
    (try (.close channel)
         (finally (swap! held-here disj file)))))

;; Two identical readings can both be admitted before either runs, and then both run. Each holds
;; a lock of its own, so the inputs read as in flight until the last of them is done: were only
;; the first to hold one, its crash would leave the other running with nothing to say so.

(defn- inflight-files
  "The lock files of the readings of inputs `k`, without end: the first is every reading's first
   choice, and each later one is created only while all before it are held."
  [k]
  (let [dir (fs/path (gate-dir) "inflight")]
    (map #(fs/path dir (str k (when (pos? %) (str "." %)) ".lock")) (range))))

(defn- claim-inflight
  "The first of the in-flight locks of inputs `k` that is free, held."
  [k]
  (some try-lock (inflight-files k)))

(defn- inflight?
  "Whether a reading of inputs `k` runs now. Takes nothing: each lock is probed and let go at once."
  [k]
  (boolean (some #(if-let [l (try-lock %)] (do (unlock! l) false) true)
                 (take-while fs/exists? (inflight-files k)))))

;; What a reading reads of the code, when it is not the whole tree: the base reading of an
;; implementation review, made over a tree holding only the change's files and the spec dirs.

(def ^:private source-exts [".clj" ".cljc" ".cljs"])

(defn- source-roots
  "Where `worktree`'s Clojure namespaces live, relative to it: `roots` when given, else the
   `:paths` its `deps.edn` declares, else the default design's `:src`."
  [worktree roots]
  (or (seq roots)
      (let [f (fs/path worktree "deps.edn")]
        (when (fs/regular-file? f)
          (try (seq (filter string? (:paths (edn/read-string (slurp (fs/file f))))))
               (catch Exception _ nil))))
      [(:src default-design)]))

(defn- normalize-below-root
  "`p`, a path relative to a tree's root, with its `.` segments, empty segments and resolved `..`
   segments gone — or nil when it is absolute, or names the root itself or anything outside it."
  [p]
  (when-not (str/starts-with? p "/")
    (let [segs (reduce (fn [acc seg]
                         (cond (or (nil? acc) (#{"" "."} seg)) acc
                               (= ".." seg) (when (seq acc) (pop acc))
                               :else (conj acc seg)))
                       []
                       (str/split p #"/"))]
      (when (seq segs) (str/join "/" segs)))))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  source-dirs
  "The directories, relative to `tree`, its Clojure namespaces live in: the string entries of the
   `:paths` its `deps.edn` declares — none when it declares none — or, with no `:paths` at all,
   the default design's `:src`; each with its `.`, empty and `..` segments resolved, and each a
   directory below the tree's root — never the root itself, which no directory of it stands for,
   nor one outside it, nor an absolute path."
  [tree]
  (let [f     (fs/path tree "deps.edn")
        deps  (when (fs/regular-file? f) (try (edn/read-string (slurp (fs/file f))) (catch Exception _ nil)))
        paths (if (contains? deps :paths) (filter string? (:paths deps)) [(:src default-design)])]
    (vec (distinct (keep normalize-below-root paths)))))

(defn- source-file?
  "Whether `rel` names a Clojure source file under one of `roots`."
  [roots rel]
  (and (some #(str/ends-with? rel %) source-exts)
       (some #(str/starts-with? rel (str (str/replace % #"/+$" "") "/")) roots)))

(defn- ns-file
  "The source file of namespace `n` under one of `roots` in `worktree`, relative to it, or nil."
  [worktree roots n]
  (let [rel (-> (str n) (str/replace "-" "_") (str/replace "." "/"))]
    (some (fn [root]
            (some #(let [p (str (str/replace root #"/+$" "") "/" rel %)]
                     (when (fs/regular-file? (fs/path worktree p)) p))
                  source-exts))
          roots)))

(defn ^{:malli/schema [:=> [:cat :string :ReadingScope] [:vector :string]]}
  reading-src
  "The `--src` a reading of `worktree` names — the code it extracts, relative to `worktree`: the
   Clojure source files of the change (`:changed`, relative paths — a deleted one, absent from the
   tree, is dropped, and so is one that is not source under a source root: a canvas, a test
   resource, a README), then the files of the design's `:scope` namespaces and of the namespaces a
   held design names as code (`:held`), each once, every one existing.

   The source roots are the project's own: `:roots` when the caller names them, else the
   `:paths` the tree's `deps.edn` declares, else the default design's `:src`. `worktree` need not
   be a jj workspace: any directory holding the tree is read the same. Empty when none of it is
   code: the reading is then built without code."
  [worktree {:keys [changed scope held roots]}]
  (let [roots (source-roots worktree roots)]
    (vec (distinct
          (concat (filter #(and (source-file? roots %) (fs/regular-file? (fs/path worktree %))) changed)
                  (keep #(ns-file worktree roots %) (concat scope held)))))))

(defn- await-unlocked
  "Wait while an identical reading of inputs `k` runs, and answer `:free` once none does or
   `answered?` says one of them has answered, or `::busy` when neither held at `deadline`
   (epoch ms). Holds nothing."
  [k answered? deadline]
  (loop []
    (cond
      (or (not (inflight? k)) (answered?))      :free
      (> (System/currentTimeMillis) deadline)   ::busy
      :else (do (Thread/sleep 1000) (recur)))))

(defn- hex [^bytes bs] (apply str (map #(format "%02x" (bit-and 0xff %)) bs)))

(defn- absolute-file? [x] (and (str/starts-with? x "/") (fs/regular-file? x)))

(defn- flag-parts
  "Every path `flags` may name, in their order: each comma-separated part, and the path of a
   `plane=path` part, as a facts flag names its file."
  [flags]
  (->> flags
       (mapcat #(str/split (str %) #","))
       (mapcat (fn [x] [x (second (str/split x #"=" 2))]))
       (remove str/blank?)))

(defn- command-inputs
  "The paths, relative to `worktree`, that the configured `cmd` reads beyond its flags: the tree's
   `fukan.edn`, the source roots it lists as `:extra-src`, and the file of the namespace the command
   enters through, at its path from the tree's root — none for fukan's own CLI, which is the
   fukan commit's. Throws when `fukan.edn` does not read, and when the tree holds no such file: a
   wrapper loaded from elsewhere decides what is read, and nothing here would tell it changed."
  [cmd worktree]
  (let [f    (fs/path worktree worktree-file)
        main (:main (classpath-argv cmd))]
    (concat [worktree-file]
            (when (fs/regular-file? f) (:extra-src (edn/read-string (slurp (fs/file f)))))
            (when (and main (not= fukan-cli main))
              (let [rel (str/replace (munge main) "." "/")]
                (or (seq (filter #(fs/regular-file? (fs/path worktree %)) (map #(str rel %) source-exts)))
                    (throw (ex-info (str "the tree holds no " rel ", which the command enters through") {}))))))))

(defn- files-at
  "The regular files at `d`, a path relative to `root` or absolute — `d` itself, or every file under
   it — each as [name file], the name starting with `d`. Empty when nothing is there."
  [root d]
  (let [p (fs/path root d)]
    (cond
      (fs/directory? p)
      (let [real (fs/canonicalize p)]
        (for [f (fs/glob real "**" {:hidden true :follow-links true})
              :when (fs/regular-file? f)]
          [(str d "/" (fs/relativize real f)) f]))
      (fs/regular-file? p) [[(str d) p]])))

(defn- reading-key
  "A name for everything a heavy reading of `worktree` reads, or nil when that cannot be told: the
   verb, its flags and command, the fukan commit that answers, the path and bytes of every file
   under the design's `src` and spec dirs, of deps.edn, of what the command itself reads
   (`command-inputs`) and at every path a flag names, a directory's files included — a relative one
   read in `worktree`, where fukan runs. A file a flag names absolutely is told by its place among
   the flags, not its path: a ledger or a facts file is written anew for each reading, and its name
   is no input. Only a fukan read at a commit — a jj workspace's or a git checkout's — with no
   edits of its own, is named — an edited or unread fukan could answer otherwise
   from one run to the next."
  [{:keys [cmd src spec-dirs]} worktree verb flags revision]
  (when (and (:commit revision) (false? (:edited revision)))
    (try
      (let [md   (MessageDigest/getInstance "SHA-256")
            add! (fn [^String s] (.update md (.getBytes s "UTF-8")) (.update md (byte-array 1)))
            root (fs/path (str worktree))
            parts (flag-parts flags)
            files (into (sorted-map)
                        (mapcat #(files-at root %))
                        (distinct (concat [src] spec-dirs ["deps.edn"] (command-inputs cmd root)
                                          (remove absolute-file? parts))))]
        (add! (pr-str [verb (mapv (fn [flag]
                                    (str/join "," (for [x (str/split (str flag) #"," -1)
                                                        :let [[plane file] (str/split x #"=" 2)]]
                                                    (cond (absolute-file? x)             "<file>"
                                                          (some-> file absolute-file?)   (str plane "=<file>")
                                                          :else                          x))))
                                  flags)
                       (vec cmd) (:root revision) (:commit revision)]))
        (doseq [[rel f] files]
          (add! rel)
          (.update md ^bytes (fs/read-all-bytes f))
          (.update md (byte-array 1)))
        ;; A liveness read's ledger and facts lie outside the worktree and change between readings
        ;; at the same path: their bytes are inputs as much as the source's are. In the flags' own
        ;; order, which is what tells one unnamed file from another.
        (doseq [part (filter absolute-file? parts)]
          (add! "<file>")
          (.update md ^bytes (fs/read-all-bytes part))
          (.update md (byte-array 1)))
        (hex (.digest md)))
      (catch Exception _ nil))))

(defn- remembered [k]
  (let [f (fs/path (gate-dir) "cache" (str k ".edn"))]
    (when (fs/exists? f)
      (try (let [r (edn/read-string (slurp (fs/file f)))] (when (map? r) r))
           (catch Exception _ nil)))))

(defn- remember!
  "Keep `done` under `k` when it is an answer fukan would print again for the same inputs: exit 0
   or 1 with a report on stdout. A signal, an OOM kill or a crash is not remembered."
  [k {:keys [exit out] :as done}]
  (when (and k (#{0 1} (some-> exit long)) (parse-report out))
    (try
      (let [dir (fs/path (gate-dir) "cache")
            tmp (fs/path dir (str k ".edn.tmp" (System/nanoTime)))]
        (fs/create-dirs dir)
        (spit (fs/file tmp) (pr-str (select-keys done [:exit :out :err])))
        (fs/move tmp (fs/path dir (str k ".edn")) {:replace-existing true :atomic-move true})
        (let [cutoff (- (System/currentTimeMillis) cache-max-age-ms)]
          (doseq [f (fs/list-dir dir)
                  :when (< (.toMillis (fs/last-modified-time f)) cutoff)]
            (fs/delete-if-exists f))))
      (catch Exception _ nil))))

(def ^:private readings-keep-ms
  "How long the readings log keeps a day: long enough to compare one fukan pin with the next."
  (* 120 24 3600 1000))

(defn- readings-dir [] (fs/path (gate-dir) "readings"))

(defn- day-of [ms] (str (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneOffset/UTC)))))

(defn- flag-values
  "Every value `flags` gives flag `f`, comma lists split."
  [flags f]
  (->> (partition 2 1 flags) (filter #(= f (first %))) (mapcat #(str/split (second %) #","))))

(defn- record-reading!
  "Append what one heavy reading cost to the machine's readings log, one EDN map per line in a
   file per UTC day: when, the project and verb, which fukan answered, how many code paths it was
   given and whether they were the design's code root (`:scope` `:whole`) or anything else
   (`:part`), whether a remembered reading answered it, and — for one fukan ran — its exit, its wall
   clock and the phases, queries and held relations its `--stats` said. Never throws: a log that
   could not be written loses a line, never a reading."
  [design verb flags revision rec]
  (try
    (let [now  (System/currentTimeMillis)
          dir  (readings-dir)
          src  (vec (flag-values flags "--src"))
          ;; whole when fukan was given the design's code root (or no code at all), part when it
          ;; was given anything else — a change's files, however few
          line (cond-> (merge {:at now :project (:project design) :verb verb
                               :fukan (:commit revision) :src (count src)
                               :scope (if (or (empty? src) (= src [(:src design)])) :whole :part)}
                              rec)
                 (:edited revision) (assoc :fukan-edited true))]
      (fs/create-dirs dir)
      (java.nio.file.Files/write (fs/path dir (str (day-of now) ".edn"))
                                 (.getBytes (str (pr-str line) "\n") "UTF-8")
                                 ^"[Ljava.nio.file.OpenOption;"
                                 (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/APPEND]))
      (let [oldest (day-of (- now readings-keep-ms))]
        (doseq [f (fs/list-dir dir)
                :when (neg? (compare (fs/file-name f) oldest))]
          (fs/delete-if-exists f))))
    (catch Exception _ nil)))

(defn- stats-of
  "What a run's `--stats` file says, cut to what the readings log keeps; nil when it says nothing."
  [f]
  (try
    (let [st (edn/read-string (slurp (fs/file f)))]
      (when (map? st)
        (cond-> {}
          (:phases st)  (assoc :phases (:phases st))
          (:queries st) (assoc :queries (get-in st [:queries :count]) :rows (get-in st [:queries :rows]))
          ;; every held relation as fukan reported it — its name, what deriving it cost, its rows
          (:held st)    (assoc :held (vec (:held st))))))
    (catch Exception _ nil)))

(defn- run-measured!
  "Run fukan verb `verb` as `run-fukan` does, with `--stats` asked for, and the record of what it
   cost beside its answer: [done rec]. `:ms` is the call's whole wall clock, and `:admission-ms`
   how much of it its Job waited to be admitted, when the job port said when it started; `on-run`,
   when given, is called each time a Job of it is admitted and runs. A fukan from before `--stats`
   refuses the flag, and is asked again without it — that run's admission counted too — and
   `before-retry`, when given, is called once the first Job ended and before the second is asked
   for, so what a caller holds while a Job runs it can give up before the next one waits."
  [design worktree verb flags timeout-ms & [{:keys [on-run before-retry]}]]
  (let [;; nowhere to write the stats is no reason not to read: fukan is then asked without them
        stats (try (shared-tmp/create-file! "nido-fukan-stats-" ".edn")
                   (catch Exception _ nil))
        admission (atom nil)
        run!  (fn [flags]
                (let [asked (System/currentTimeMillis)]
                  (run-fukan design worktree verb flags timeout-ms
                             #(do (swap! admission (fnil + 0) (- (System/currentTimeMillis) asked))
                                  (when on-run (on-run))))))]
    (try
      (let [t0   (System/currentTimeMillis)
            done (run! (cond-> (vec flags) stats (into ["--stats" (str stats)])))
            done (if (and stats (map? done) (= 2 (some-> (:exit done) long))
                          (str/includes? (str (:out done) (:err done)) "--stats"))
                   (do (when before-retry (before-retry)) (run! flags))
                   done)
            ms   (- (System/currentTimeMillis) t0)]
        [done (merge {:remembered false :ms ms}
                     (when-let [a @admission] {:admission-ms a})
                     (if (map? done) {:exit (:exit done)} {:timeout true})
                     ;; a Job that never started ran no fukan: logged as unrun, so no median
                     ;; counts its exit -1 as a reading
                     (when (and (map? done) (:not-started done)) {:unrun :start})
                     (some-> stats stats-of))])
      (finally (when stats (try (fs/delete-if-exists stats) (catch Exception _ nil)))))))

(defn- run-reading
  "Run heavy fukan verb `verb` (`check`, `elements`) over `worktree` as `run-fukan` does, but
   answered from a remembered reading of the same inputs when there is one, or from the identical
   reading running now once it answers. A reading holds an in-flight lock of its inputs only from the
   moment one of its Jobs runs until that Job's answer is remembered — given up before a second Job
   of it is asked for, never held while one waits at the gate — so one waits only on an identical
   reading that runs, and never on one the gate still holds: what holds a reading back is the gate
   alone, in the gate's own order. `timeout-ms` is the run's own budget and starts once
   its Job is admitted; `::timeout` when it ran out, or when the running identical reading had not
   answered within `inflight-wait-ms`. Every reading answered is recorded in the readings log
   (`record-reading!`) — a remembered one, and one that timed out waiting for its turn, too — with
   `:wait-ms` the time it waited for the identical reading."
  ([design worktree verb flags timeout-ms]
   (run-reading design worktree verb flags timeout-ms (fukan-revision design worktree)))
  ([design worktree verb flags timeout-ms revision]
   (let [k        (reading-key design worktree verb flags revision)
         t0       (System/currentTimeMillis)
         held     (atom nil)
         log!     #(record-reading! design verb flags revision %)
         from-memory #(when-let [r (some-> k remembered)] (log! {:remembered true}) r)]
     (try
       (or (from-memory)
           (if (and k (= ::busy (await-unlocked k #(remembered k) (+ t0 inflight-wait-ms))))
             (do (log! {:remembered false :timeout true :unrun :inflight
                        :wait-ms (- (System/currentTimeMillis) t0)})
                 ::timeout)
             (or (from-memory)
                 (let [waited     (- (System/currentTimeMillis) t0)
                       ;; held from its Job's run until its answer is remembered, beside that of
                       ;; any identical reading running too
                       claim!     #(when (and k (nil? @held)) (reset! held (claim-inflight k)))
                       release!   #(when-let [l @held] (reset! held nil) (unlock! l))
                       [done rec] (run-measured! design worktree verb flags timeout-ms
                                                 {:on-run claim! :before-retry release!})]
                   (log! (assoc rec :wait-ms waited))
                   (if (map? done) (do (remember! k done) done) ::timeout)))))
       (finally (some-> @held unlock!))))))

(defn ^{:malli/schema [:=> [:cat [:? [:maybe :int]]] [:vector :map]]}
  readings
  "The heavy readings this machine ran in the last `days` (7 by default), oldest first, as
   `record-reading!` logged them. A line that does not read is skipped."
  ([] (readings 7))
  ([days]
   (let [days   (or days 7)
         oldest (day-of (- (System/currentTimeMillis) (* days 24 3600 1000)))
         dir    (readings-dir)]
     (if-not (fs/directory? dir)
       []
       (->> (fs/list-dir dir)
            (filter #(not (neg? (compare (fs/file-name %) oldest))))
            (sort-by fs/file-name)
            (mapcat #(str/split-lines (slurp (fs/file %))))
            (keep #(try (let [m (edn/read-string %)] (when (map? m) m)) (catch Exception _ nil)))
            vec)))))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:? [:maybe :DesignConfig]]] :CheckResult]}
  check
  "Run the checker over `worktree` and return what it found:

     {:status :unmodelled}                         no design declared — nothing to say
     {:status :satisfied}                          every law holds
     {:status :violated    :violations [...]}      laws fired; each carries its named offenders
     {:status :undecidable :error \"…\"}             the check itself did not complete

   Every answer but `:unmodelled` also carries `:files` — where the declaration is written — and
   `:fukan`, which fukan answered (`fukan-revision`), read as the check starts.
   A reading that prints a violation has to name them, and asking for them separately meant
   resolving the same config twice.

   `:undecidable` is reported, never swallowed into `:satisfied`. A caller that cannot tell
   \"the design holds\" from \"nobody could tell\" will eventually wave through the branch that
   broke the checker."
  ([project-name worktree] (check project-name worktree (design-of project-name worktree)))
  ([project-name worktree design]
   (if-not design
     {:status :unmodelled}
     (let [;; the project the reading is logged under, when the config handed in names none
           design (cond-> design (nil? (:project design)) (assoc :project (some-> project-name name)))
           {:keys [src spec-dirs files]} design
           ;; read as the check starts, in the worktree the check is about to run fukan in, so it
           ;; names the fukan that run resolves
           fukan (fukan-revision design worktree)
           done (run-reading design worktree "check"
                             ["--src" src "--spec-dirs" (str/join "," spec-dirs)] check-timeout-ms fukan)
           ;; carried on every modelled answer, not just the ones that print it. A caller that
           ;; had to ask for the files separately was re-resolving a config this call already
           ;; holds, and two resolutions of "where is the declaration" can disagree once a
           ;; branch moves the canvas.
           with-files (fn [m] (cond-> (assoc m :fukan fukan) (seq files) (assoc :files (vec files))))]
       (with-files
         (if (= ::timeout done)
           {:status :undecidable
            :error  (str "the design check did not finish within "
                         (quot check-timeout-ms 1000) "s")}
           (let [{:keys [exit out]} done
                 report (parse-report out)]
             (case (long exit)
               0 {:status :satisfied}
               1 (if report
                   {:status :violated :violations (:violations report)}
                   {:status :undecidable :error (str "unreadable report: " (str/trim (str out)))})
               {:status :undecidable
                :error  (or (:error report) (unanswered done))}))))))))

(def ^:private load-trace-timeout-ms
  "How long to wait for a canvas namespace to be required on its own. One JVM and one namespace's
   load — a few seconds — so it has the renderer's budget, not the check's."
  60000)

(def ^:private unloaded-ns
  "The namespace fukan names when a canvas namespace fails to load. Fukan prints this phrase in the
   report it writes on stdout; it is read in this one place, and a caller reads the `:cause` it
   becomes, never the text."
  #"failed to load canvas namespace (\S+)")

(defn- canvas-ns
  "The namespace a canvas file under `worktree` declares, read off its path: `canvas/review/core.clj`
   is `canvas.review.core`. Nil for a path that is not a .clj file."
  [worktree file]
  (let [rel (str (fs/relativize (fs/absolutize worktree) (fs/absolutize (fs/path worktree file))))]
    (when (str/ends-with? rel ".clj")
      (-> rel (subs 0 (- (count rel) 4)) (str/replace "/" ".") (str/replace "_" "-")))))

(defn- load-cmd
  "The command that evaluates one form on the project's fukan classpath — `:load-cmd` when the
   project names one, else `:cmd` up to its `-m` (the main it runs), with `-e`. Nil when neither
   says how, in which case fukan's own error is all there is."
  [{:keys [cmd] :as design}]
  (or (:load-cmd design)
      (let [[head tail] (split-with #(not= "-m" %) cmd)]
        (when (seq tail) (vec (concat head ["-e"]))))))

(defn- load-error
  "What requiring `ns-name` on its own in `worktree` says, or nil when it loads. Clojure's own
   compiler error, with the classpath's warnings and the pointer to its report file dropped: that
   is the text that names the form which broke — for a duplicated (Operation …), the module that
   authors two instances of one name — where fukan's names whichever namespace required it first."
  [design worktree ns-name]
  (when-let [argv (load-cmd design)]
    ;; A fukan process like any reading: a :fukan-check Job, admitted as that Job and gated no
    ;; further inside it [nested-work-runs-on-its-allocation].
    (let [done (run-check! (conj (vec argv) (str "(require '" ns-name ")"))
                           worktree load-trace-timeout-ms)]
      (when (and (not= ::timeout done) (not (zero? (long (:exit done)))))
        (let [lines (->> (str/split-lines (str (:err done)))
                         (remove #(str/starts-with? % "WARNING:"))
                         (remove #(str/starts-with? % "Full report at"))
                         (remove #(re-find #"^/\S+\.edn$" (str/trim %))))]
          (not-empty (str/trim (str/join "\n" lines))))))))

(defn- load-failure
  "The `:load-failure` answer for a listing fukan refused because `named` would not load: the
   first of the `changed` canvas namespaces, then `named` itself, that fails to load on its own,
   with its own load error — or fukan's error alone when none can be traced."
  [design worktree named changed fukan-error]
  (let [candidates (distinct (concat (keep #(canvas-ns worktree %) changed) [named]))
        traced     (some (fn [n] (when-let [e (load-error design worktree n)] [n e])) candidates)]
    {:status :undecidable
     :cause  :load-failure
     :error  (if-let [[n e] traced]
               (str "canvas namespace " n " does not load: " e)
               fukan-error)}))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:? [:maybe [:vector :string]]]] :DeclaredElements]}
  elements
  "The declared design's elements as data, as fukan lists them for `worktree`:

     {:status :unmodelled}                                no design declared — nothing to list
     {:status :listed      :elements [...]}               one row per authored element
     {:status :undecidable :cause c :error \"…\"}         fukan did not answer

   A row's `:id` is the element's canvas identity (`canvas.review.record/review-record`) and its
   `:sort` the qualified sort it is declared under; `:ns` and `:file` are there only where its
   module pairs with code. Anything else fukan puts on a row is carried as it came.

   An empty listing is an answer only when fukan printed one. A caller resolving names against a
   listing reads every name missing from it as undeclared, so a run that timed out, failed, or
   printed something that is not a listing is `:undecidable`, never `[]`. The code is read to
   pair elements with it, which is why this has the check's budget and not the renderer's.

   `:cause` says, as data, why there is no listing, and a caller branches on it rather than on the
   error's text: `:timeout` when fukan did not finish, `:load-failure` when a canvas namespace does
   not load, `:unanswered` for any other run that printed no listing. A load failure's `:error` is
   that namespace's own load error, read by requiring it directly — first each of `changed` (paths
   relative to `worktree`, the canvas files a caller knows were edited), then the one fukan named —
   because fukan's error names the first namespace whose load failed, often a bystander that
   merely requires the one that broke."
  ([project-name worktree] (elements project-name worktree nil))
  ([project-name worktree changed]
   (if-let [{:keys [src spec-dirs] :as design} (design-of project-name worktree)]
     (let [done (run-reading design worktree "elements"
                             ["--src" src "--spec-dirs" (str/join "," spec-dirs)] check-timeout-ms)]
       (if (= ::timeout done)
         {:status :undecidable
          :cause  :timeout
          :limit-ms check-timeout-ms
          :error  (str "the element listing did not finish within "
                       (quot check-timeout-ms 1000) "s")}
         (let [{:keys [exit out err]} done
               listing (parse-report out)]
           (cond
             (not (zero? (long exit)))
             (let [e (or (some-> (:error listing) str str/trim not-empty)
                         (unanswered done))]
               (if-let [[_ named] (re-find unloaded-ns e)]
                 (load-failure design worktree named changed e)
                 {:status :undecidable :cause :unanswered :error e}))

             (vector? (:elements listing))
             {:status :listed :elements (:elements listing)}

             :else
             {:status :undecidable :cause :unanswered
              :error (str "unreadable listing: " (str/trim (str out)))}))))
     {:status :unmodelled})))

(defn ^{:malli/schema [:=> [:cat :project/id :string] :DomainReadings]}
  domain
  "The project's Lexicon readings as fukan answers them for the code in `worktree`:

     {:status :read        :readings {...}}           a vocabulary is declared, and here is what it is
     {:status :unmodelled  :readings {...}}           the code declares no vocabulary — the same keys, empty
     {:status :undecidable :cause c :error \"…\"}     fukan did not answer

   `:readings` is fukan's `domain` answer as it printed it — the vocabularies, the domain map, the
   context map, the footprint, the languages, the translators, the unread claims, the coverage and
   the unspoken words — read and never judged here. The code read is the design's `:src`, which
   must exist in `worktree`; the spec dirs are passed only where they do, since a vocabulary needs
   no canvas. A heavy reading like `check`: admitted by the host's gate, and answered from what was
   printed for the same inputs before.

   `:cause` says why there is no reading, as data: `:timeout` when fukan did not finish,
   `:unanswered` for any other run that printed no reading. An empty answer is a reading only when
   fukan printed one, so a vocabulary is never reported absent because nothing looked."
  [project-name worktree]
  (let [{:keys [src spec-dirs] :as design} (config-of project-name)
        present (filterv #(fs/directory? (fs/path worktree %)) spec-dirs)]
    (if-not (fs/directory? (fs/path worktree src))
      {:status :undecidable :cause :unanswered
       :error  (str "no " src " in " worktree " for fukan to read the vocabulary from")}
      (let [done (run-reading design worktree "domain"
                              (cond-> ["--src" src "--format" "edn"]
                                (seq present) (into ["--spec-dirs" (str/join "," present)]))
                              check-timeout-ms)]
        (if (= ::timeout done)
          {:status :undecidable :cause :timeout
           :error  (str "the domain readings did not finish within " (quot check-timeout-ms 1000) "s")}
          (let [{:keys [exit out err]} done
                readings (parse-report out)]
            (cond
              (and (zero? (long exit)) (map? (:vocabularies readings)))
              {:status   (if (seq (:vocabularies readings)) :read :unmodelled)
               :readings readings}

              (zero? (long exit))
              {:status :undecidable :cause :unanswered
               :error  (str "unreadable readings: " (str/trim (str out)))}

              :else
              {:status :undecidable :cause :unanswered
               :error  (or (some-> (:error readings) str str/trim not-empty)
                           (unanswered done))})))))))

(def statement-heads
  "The forms that declare a claim in a canvas: nido's Claim and the fabric's statement types."
  '#{Claim Guarantee Rely Assumption Requirement})

(def ^:private claim-sorts
  "The sorts, by name, whose instances are claims (`statement-heads`). A form's head is matched by
   its name, so a statement written through an alias (`fc/Rely`) is one too."
  (into #{} (map str) statement-heads))

(defn- instance-form?
  "Whether `form` is a named instance form, `(Sort name …)`."
  [form]
  (and (seq? form) (symbol? (first form)) (symbol? (second form))))

(defn ^{:malli/schema [:=> [:cat [:sequential :any]] [:sequential [:tuple :any [:maybe :string]]]]}
  canvas-statements
  "Every claim the canvas `forms` declare, at any depth, as `[form owner]`: a claim at top level is
   owned by the `:owner` it writes, one written inside an element's form by that element — the form
   it is written in fills its owner (fukan's clauses on elements, doc/STACK.md §4). Read from the
   forms' text: no canvas namespace is loaded. Every form is walked, whatever its head — a claim
   inside `(do …)` or a vector is a claim too, owned by the element enclosing it, if any."
  [forms]
  (letfn [(children [form] (if (map? form) (vals form) form))
          (walk [enclosing form]
            (cond
              (instance-form? form)
              (let [[head nm & body] form
                    here (when (claim-sorts (name head))
                           [[form (or enclosing (some-> (some #(when (map? %) %) body) :owner str))]])]
                (concat here (mapcat #(walk (str nm) %) (filter coll? body))))

              (coll? form)
              (mapcat #(walk enclosing %) (filter coll? (children form)))))]
    (mapcat #(walk nil %) forms)))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  claim-text
  "`s` with every run of whitespace one space — the form a claim's statement is compared in. A
   docstring wraps where a record's statement does not, and where a line breaks says nothing about
   what the claim is."
  [s]
  (str/trim (str/replace (str s) #"\s+" " ")))

(def ^:private canvas-read-opts
  "How a canvas file's text is read: every form, each auto-resolved keyword (`::k`, `::alias/k`)
   resolved against the file's own `ns` form, tagged literals kept as their value."
  {:all true :auto-resolve-ns true :read-cond :allow :features #{:bb :clj}
   :readers (fn [_] identity)})

(defn- canvas-files
  "`[file forms]` of every `.clj` file under `dir`'s `spec-dirs`; `forms` is nil for a file that
   does not read."
  [dir spec-dirs]
  (for [d     spec-dirs
        :let  [root (fs/path dir d)]
        :when (fs/directory? root)
        f     (fs/glob root "**.clj")]
    [f (try (e/parse-string-all (slurp (fs/file f)) canvas-read-opts)
            (catch Exception _ nil))]))

(defn- statement-ids
  "`[name id]` of every claim statement the canvas under `dir`'s `spec-dirs` declares, one per
   statement — two statements sharing a name and a namespace are two entries."
  [dir spec-dirs]
  (for [[_ forms] (canvas-files dir spec-dirs)
        :let  [ns (some #(when (and (seq? %) (= 'ns (first %))) (second %)) forms)]
        :when ns
        [[_ nm] _] (canvas-statements forms)]
    [(str nm) (str ns "/" nm)]))

(defn- canvas-unread?
  "Whether a `.clj` file under `dir`'s `spec-dirs` does not read — its statements, and so how many
   hold a name, are unknown."
  [dir spec-dirs]
  (boolean (some (comp nil? second) (canvas-files dir spec-dirs))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] [:map-of :string [:set :string]]]}
  claim-ids
  "`{name #{id}}` of every claim the canvas under `dir`'s `spec-dirs` declares — at top level or in
   an element's form — read from the files' text: a claim's id is its namespace and its name, and a
   name statements of different sorts share in different namespaces holds each of their ids. A file
   that does not read declares none."
  [dir spec-dirs]
  (reduce (fn [m [nm id]] (update m nm (fnil conj #{}) id))
          {}
          (statement-ids dir spec-dirs)))

(defn ^{:malli/schema [:=> [:cat :string :string [:sequential :string]] [:map-of :string :string]]}
  claim-renames
  "`{old-id new-id}` of every claim the canvas at `worktree` declares under another id than the one
   at `base-dir` — the same name, written in another namespace: moved, into its owner's form say.
   A name is what follows a claim only where one statement holds it at both trees: a name several
   statements share at either (nido's name-once law covers its Claim alone, not the fabric's other
   statement sorts) infers no move, and neither tree infers any where a canvas file does not
   read, since who else holds a name there is unknown."
  [base-dir worktree spec-dirs]
  (if (or (canvas-unread? base-dir spec-dirs) (canvas-unread? worktree spec-dirs))
    {}
    (let [was     (claim-ids base-dir spec-dirs)
          now     (claim-ids worktree spec-dirs)
          holders (fn [dir] (frequencies (map first (statement-ids dir spec-dirs))))
          held    [(holders base-dir) (holders worktree)]]
      ;; counted by statement, not by id: two statements sharing a name in one namespace are one id
      (into (sorted-map) (for [[nm olds] was
                               :let [news (get now nm)]
                               :when (every? #(= 1 (get % nm)) held)
                               :let [old (first olds) new (first news)]
                               :when (not= old new)]
                           [old new])))))

(defn ^{:malli/schema [:=> [:cat :project/id :string [:sequential :string] [:map-of :string :string]] :map]}
  retrace
  "fukan's `retrace` over the ledger `files` for the canvas at `worktree`: a copy of every record
   `renames` (`{old-id new-id}`) touches, naming the new ids — and, for a record traced at a node
   relating to one that moved (an argument resting on a moved claim), at that node's digest now:
   `{:status :carried :records [...]}`. A copy is not a new verdict or acceptance; its id names the
   record it copies (`<original id>~<digest>`). `{:status :undecidable :cause c :error \"…\"}`
   when fukan did not answer."
  [project-name worktree files renames]
  (if-let [{:keys [spec-dirs] :as design} (design-of project-name worktree)]
    (let [done (run-fukan design worktree "retrace"
                          ["--spec-dirs" (str/join "," spec-dirs)
                           "--ledger" (str/join "," files)
                           "--rename" (str/join "," (for [[o n] renames] (str o "=" n)))]
                          check-timeout-ms)]
      (cond
        (= ::timeout done)
        {:status :undecidable :cause :timeout
         :error (str "retrace did not finish within " (quot check-timeout-ms 1000) "s")}

        (zero? (long (:exit done)))
        (try {:status  :carried
              :records (into [] (comp (remove str/blank?)
                                      (map edn/read-string))
                             (str/split-lines (:out done)))}
             (catch Exception e
               {:status :undecidable :cause :unanswered :error (str "unreadable records: " (ex-message e))}))

        :else
        {:status :undecidable :cause :unanswered
         :error (unanswered done)}))
    {:status :unmodelled}))

(defn ^{:malli/schema [:=> [:cat :DeclaredElements] [:map-of :string :map]]}
  declared-claims
  "The claims `listing` holds — nido's Claim instances and the fabric's statement types — by id, a
   claim's instance name — each as its statement
   (`claim-text` of its docstring) and, as `:about`, the set of subjects its `:reads` names — the
   field a design record calls `:about`. Empty for a listing
   that is not `:listed`.

   Keying by name drops nothing only because the declaration's own law holds a Claim's name
   unique; a declaration breaking it is refused by the check."
  [listing]
  (into {}
        (keep (fn [{nm :name doc :doc refs :refs s :sort}]
                (when (claim-sorts (name s))
                  ;; a declaration from before the fabric (W5) named the subjects :about; read as
                  ;; :reads, so a branch's claims compare equal to its base's across the rename
                  [nm {:statement (claim-text doc) :about (set (or (:reads refs) (:about refs)))}])))
        (when (= :listed (:status listing)) (:elements listing))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:vector :string]] [:vector :string]] :string]}
  offender-line
  "One offender row as a line, its columns LABELLED by the law's own offender var names.

   A row is a tuple — a law binding an edge carries both ends and the bands they sit in — and
   four names in a line read as a four-hop chain, which is not what they are. The labels come
   from the law rather than from a per-law renderer here, so nido never holds a second, drifting
   copy of what each law's columns mean. A law that named its vars poorly renders poorly; a law
   that named them well is legible without nido knowing anything about it."
  [vars row]
  (if (= (count vars) (count row))
    (str/join "  " (map (fn [v x] (str (str/replace (str v) #"^\?" "") "=" x)) vars row))
    (str/join " · " row)))

(defn ^{:malli/schema [:=> [:cat :CheckResult] :string]}
  violation-text
  "The findings as text for a human or an agent to read. Empty string when there is nothing to
   say, so a caller can splice it into a document without testing first."
  [{:keys [status violations error]}]
  (case status
    (:unmodelled :satisfied) ""
    :undecidable (str "The design check did not complete: " error "\n")
    :violated
    (str/join "\n"
              (for [{:keys [law vars offenders]} violations]
                (str "✗ " law "\n"
                     (str/join "\n" (for [row offenders]
                                       (str "    " (offender-line vars row)))))))))

(defn ^{:malli/schema [:=> [:cat :project/id] :string]}
  unmodelled-line
  "The one sentence a terminal reading says when `project-name` declares no design.

   The seam's words, not each reading's. Three readings said this separately and each said it
   differently — one called the model a `design` and one called it a `structure` — and `diff`
   arrived saying it twice, inside the very change whose record had promised not to add a
   fourth. Only the seam knows what declaring no design means; the prefix and what to do next
   still belong to the reading, because a gate and a question are addressing different people."
  [project-name]
  (str (name project-name) " declares no design"))

(defn ^{:malli/schema [:=> [:cat :CheckResult] :Refusal]}
  refusal
  "A violated result as both terminal readings state it: `{:count <rows> :body \"…\"}`.

   The body is the part `design:check` and `land:check` say identically — the offenders, that
   one of the two sides is wrong, and where the declaration is. Their headlines differ because
   they address different people (one answers a question, one stops a landing), and so does what
   each says next.

   No exit code, and that is the line rather than an omission. `status-not-exit` is what lets a
   briefing warn where a gate refuses; a seam that returned a code would have decided for both.

   The count is ROWS, not laws. One law broken in forty places is one finding for a review and
   forty violations for a human deciding whether to look — and two readings that counted
   differently would describe the same branch two ways."
  [{:keys [violations files] :as result}]
  {:count (reduce + (map (comp count :offenders) violations))
   :body  (str (violation-text result)
               "\n\nEither the code moves or the declaration does — one of them is wrong."
               (when (seq files)
                 (str "\nThe declaration is in " (str/join ", " files) ".")))})

(defn- digest-of
  "A short stable name for a rendering.

   Its own four lines rather than `nido.review.digest`'s: the Design band may depend on Platform
   alone, and Review sits above it. The alternative is not sharing the function, it is inverting
   a dependency the band declaration exists to hold."
  [s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (->> (.digest md (.getBytes (str s) "UTF-8"))
         (map #(format "%02x" %))
         (apply str)
         (take 12)
         (apply str))))

(defn- unified
  "`before` against `after` as a unified diff, or nil when a diff could not be taken.

   Shelled to `diff`, which is on every machine this runs on and has had its edge cases found.
   Exit 1 means they differ and is the expected answer here; only 2 and above is a failure."
  [before after]
  (let [a (fs/create-temp-file {:prefix "design-base-" :suffix ".txt"})
        b (fs/create-temp-file {:prefix "design-head-" :suffix ".txt"})]
    (try
      (spit (str a) before)
      (spit (str b) after)
      (let [{:keys [exit out]} (launch/sh! {:timeout-ms 60000}
                                              "diff" "-u"
                                              "--label" "the design at the base"
                                              "--label" "the design on this branch"
                                              (str a) (str b))]
        (when (< (long exit) 2) out))
      (finally (fs/delete-if-exists a) (fs/delete-if-exists b)))))

(defn ^{:malli/schema [:=> [:cat :project/id :string :string [:? [:maybe :any]]] :DesignDiff]}
  diff
  "What this worktree changes about the project's declared design, against `base-dir` — a
   directory holding the spec dirs as they were at some base revision:

     {:status :unmodelled}                          no design declared here — nothing to compare
     {:status :unchanged  :digest \"…\"}             the declaration is what it was
     {:status :changed    :diff \"…\" :digest \"…\"}   what it became
     {:status :undecidable :error \"…\"}             one of the two ends would not render

   The reading that was missing. `check` answers whether the code obeys the declaration as it
   now stands, which is the same question for a branch that rewrote `canvas/` and one that
   touched only code — so a design change was the one change nothing here could show.

   A DIRECTORY, not a revision: this seam reads a declaration and never learns how it was
   fetched. The caller holds the revision, materializes it with
   `nido.platform.jj/materialize-spec-dirs!` and hands the result down.

   Both ends are rendered by fukan and diffed as TEXT, which is honest about what it is: a
   reordering would read as a change. Two renderings of the same specs are byte-identical across
   separate runs, so that is the only false positive available to it — and the alternative, a
   structural model diff, belongs in fukan rather than here.

   Adoption and DELETION are both changes, and neither end declaring one is what `:unmodelled`
   means. A branch that adds a canvas changed the declaration from nothing to something; one
   that removes the last of it changed it the other way, which is the change a reviewer would
   least like to have reported as \"this project declares no design\"."
  ([project-name worktree base-dir] (diff project-name worktree base-dir nil))
  ([project-name worktree base-dir scope]
   (let [head (describe project-name worktree scope)]
     (if (= :undecidable (:status head))
       {:status :undecidable
        :error  (str "this branch's design did not render: " (:error head))}
       (let [base     (describe project-name base-dir scope)
             base-doc (case (:status base)
                        :described  (:document base)
                        :unmodelled ""
                        ::failed)
             ;; An unmodelled HEAD is not by itself an unmodelled diff. A branch that DELETES
             ;; the last declaration changed the declared design from something to nothing —
             ;; the mirror of adopting fukan, and the change a reviewer would least like to
             ;; miss. Only when BOTH ends declare nothing is there no design here to have
             ;; changed.
             head-doc (if (= :unmodelled (:status head)) "" (:document head))]
         (cond
           (= ::failed base-doc)
           {:status :undecidable
            :error  (str "the base's design did not render: " (:error base))}

           (= "" base-doc head-doc)
           {:status :unmodelled}

           (= base-doc head-doc)
           {:status :unchanged :digest (digest-of head-doc)}

           :else
           (if-let [d (unified base-doc head-doc)]
             {:status :changed :diff d :digest (digest-of head-doc)}
             {:status :undecidable :error "the two renderings could not be diffed"})))))))

;; ---------------------------------------------------------------------------------------------
;; The fabric's liveness reading — what the Design stage asks of fukan each round.

(defn ^{:malli/schema [:=> [:cat :map] fn?]}
  trace-current?
  "Whether one `[id digest]` pair of a record's trace is current in `reading`: the digest the
   reading names for the node, or — where the reading says the node's digest with its docstring
   differs (`:digests-with-doc`, which a fukan from before docstrings left digests does not print)
   — that one, at which a record traced before docstrings left digests read exactly what the node
   holds now. The fabric reads a trace so; a reader comparing traces itself must too."
  [reading]
  (let [dg  (:digests reading)
        dgw (:digests-with-doc reading {})]
    (fn [[id d]] (and (some? d) (or (= d (get dg id)) (= d (get dgw id)))))))

(def ^:private liveness-timeout-ms
  "How long one liveness reading may take. A reading builds the declared design, the code it is
   given and the workstream's facts and ledger, then runs the calculus — on nido's own tree a
   median of eighty seconds, and past four minutes beside a full suite and other readings. One cut
   off is an answer lost, a landing refused or a review left without a verdict, so this ceiling
   stands well above the slowest that finishes and only catches a wedged reader."
  900000)

(defn ^{:malli/schema [:=> [:cat :project/id :string :LivenessInputs] :LivenessReading]}
  liveness
  "fukan's `liveness` over `worktree`: the design its canvas declares, when it declares one, the
   code at `(:src inputs)` (paths relative to `worktree`, directories or files), the ledger files
   `(:ledger inputs)` and the facts files `(:facts inputs)` (`{plane [path …]}`):

     {:status :read :nodes [...] :flags {...} :counts {...}
      :digests {id digest} :digests-with-doc {id digest}
      :fukan <revision>}                                      the reading
     {:status :undecidable :cause c :error \"…\"}             fukan did not answer

   A project with no canvas is read all the same, its design being facts nido holds; there is no
   :unmodelled answer here. Exit 1 is an answer — something is due, which is normal — so only a run
   that printed no reading is undecidable. Answered from a remembered reading when every file it
   reads, the ledger and facts included, is unchanged."
  [project-name worktree {:keys [ledger facts src]}]
  (let [design (or (design-of project-name worktree) (assoc (config-of project-name) :files []))
        fukan  (fukan-revision design worktree)
        flags  (vec (concat ["--spec-dirs" (str/join "," (:spec-dirs design))]
                            ;; no --src is no code: fukan's liveness has no default root, so a
                            ;; reading handed no files extracts nothing, never the whole tree
                            (when (seq src) ["--src" (str/join "," src)])
                            (mapcat (fn [f] ["--ledger" (str f)]) ledger)
                            (for [[plane fs] (sort-by key facts), f fs, x ["--facts" (str plane "=" f)]] x)))
        done   (run-reading design worktree "liveness" flags liveness-timeout-ms fukan)]
    (if (= ::timeout done)
      {:status :undecidable :cause :timeout
       :error (str "the liveness reading did not finish within " (quot liveness-timeout-ms 1000) "s")}
      (let [{:keys [exit out err]} done
            r (parse-report out)]
        (if (and (#{0 1} (long exit)) (map? r) (vector? (:nodes r)))
          (assoc r :status :read :fukan fukan)
          {:status :undecidable :cause :unanswered
           :error (unanswered done)})))))
