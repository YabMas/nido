(ns nido.platform.clutch
  "Which clutches exist on this machine, and which one a process acts for.

   A clutch is one nido instance running a group of related projects, with a home of its own
   derived from its name: <machine directory>/homes/<name>. The machine directory is ~/.nido unless
   NIDO_MACHINE names another, as a test run's does; it lists the machine's clutches in
   clutches.edn and holds their homes under homes/, beside what is the host's rather than any one
   clutch's (the admission log, the fukan gate). The homes
   live inside the machine directory, never beside it, so they share its filesystem: where ~/.nido
   is a volume of its own (cheap clones of clusters on XFS), adopt and split move a home's files by
   renaming them, and every cluster a home clones lands on that volume.

     {:mothership \"mothership\"
      :clutches   [{:name \"mothership\" :band [8800 9000]} …]
      :sources    {{:slack-channel \"C…\"} \"mothership\", {:slack-app \"<fingerprint>\"} \"brian\"}}

   A band is [lo hi], both ends in it: its first port is the clutch's dashboard's. A home is never stored.

   The mothership may live on another machine. Then :mothership is {:host <ssh host> :home <its
   home there>} and no clutch listed here is the mothership; a mothership's machine lists, as
   :remotes [{:host <ssh host> :machine <machine directory there>} …], the machines whose clutches
   phone it home. :departed names, oldest first, the clutches that once lived here and moved to
   another machine (`move-away!`): their homes are still read as ones this machine's records can
   have been carried from.
   Everything that names an instance to the machine — its home, its port band,
   the Slack sources it owns — is derived here, so no other module knows there is more than one.
   This namespace is the only reader of NIDO_HOME and NIDO_MACHINE.

   A machine with no clutches.edn is not yet adopted: `current` answers [:legacy <home>], the home
   NIDO_HOME names, else the machine directory itself — today's ~/.nido, under today's names.

   Plain Clojure, no babashka.fs: the core's JVM resolves its home here too."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [nido.platform.io :as nio]
            [nido.platform.presence :as presence])
  (:import [java.nio.channels FileChannel]
           [java.nio.file Files StandardCopyOption StandardOpenOption]))

;; ── the environment, read here alone ─────────────────────────────────────────

(defn- env
  "The process's view: what NIDO_MACHINE and NIDO_HOME name, and its working directory."
  []
  {:machine (not-empty (System/getenv "NIDO_MACHINE"))
   :home    (not-empty (System/getenv "NIDO_HOME"))
   :cwd     (System/getProperty "user.dir")})

(defn- canonical
  "`p` as an absolute, normalized path string, symlinks resolved as far as they exist."
  [p]
  (let [f (io/file (str p))]
    (try (.getCanonicalPath f) (catch Exception _ (.getAbsolutePath f)))))

(def ^:private home-forms
  "A home's two spellings `path-under` reads a path under — as given and canonical — kept per home,
   since the codec asks for every string of every value it reads or writes and the canonical form
   costs a filesystem call."
  (let [memo (atom {})]
    (fn [home]
      (let [k (str home)]
        (or (get @memo k)
            (let [v (vec (distinct [k (canonical home)]))]
              (swap! memo assoc k v)
              v))))))

(defn- under? [dir path]
  (let [d (canonical dir) p (canonical path)]
    (or (= d p) (str/starts-with? p (str d "/")))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  machine-dir
  "The current machine directory: NIDO_MACHINE, else ~/.nido — the one directory a host's clutches
   share, so what is the host's rather than one clutch's (the admission log) is kept here."
  []
  (or (:machine (env)) (str (System/getProperty "user.home") "/.nido")))

(defn ^{:malli/schema [:function [:=> [:cat] :string] [:=> [:cat :string] :string]]}
  clutches-file
  "A machine directory's clutches.edn — the current machine directory's unless given another."
  ([] (clutches-file (machine-dir)))
  ([machine] (str machine "/clutches.edn")))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  home-of
  "The home of clutch `name` in machine directory `machine`: <machine>/homes/<name>, inside the
   machine directory so it shares its filesystem."
  [machine name]
  (str machine "/homes/" name))

;; ── the parse point: clutches.edn becomes a registry value here ──────────────

(def ^:private name-re #"[a-z][a-z0-9-]{0,30}")

(defn- band?
  "A Band, [lo hi] with both ends in it: two ports, lo no greater than hi."
  [b]
  (and (vector? b) (= 2 (count b)) (every? int? b) (< 0 (first b)) (<= (first b) (second b) 65535)))

(defn- absolute? [p] (and (string? p) (str/starts-with? p "/")))

(defn- remote-mothership?
  "A mothership on another machine: {:host <ssh host> :home <absolute path of its home there>}."
  [m]
  (and (map? m) (string? (:host m)) (not (str/blank? (:host m))) (absolute? (:home m))))

(defn- remote?
  "A machine whose clutches phone this machine's mothership: {:host <ssh host> :machine <absolute
   path of its machine directory there>}, and :volume <name> where that machine directory is a
   volume of the machine's nido runtime (mounted at :machine in its containers), not a directory
   ssh reaches."
  [r]
  (and (map? r) (string? (:host r)) (not (str/blank? (:host r))) (absolute? (:machine r))
       (or (nil? (:volume r)) (and (string? (:volume r)) (re-matches #"[A-Za-z0-9][A-Za-z0-9_.-]*" (:volume r))))))

(defn- source?
  "A Slack source: {:slack-channel <channel id>} or {:slack-app <app fingerprint>}."
  [s]
  (and (map? s) (= 1 (count s))
       (let [[k v] (first s)] (and (#{:slack-channel :slack-app} k) (string? v) (seq v)))))

(defn- ^{:malli/schema [:=> [:cat :any :string] :map]}
  parse-registry
  "The registry value `raw` (what clutches.edn held) is, or a throw naming `path` and what is wrong
   with it. Everything read from clutches.edn passes here first."
  [raw path]
  (let [bad (fn [why] (throw (ex-info (str path " is not a clutch list: " why)
                                      {:refused :malformed-clutches :path path})))]
    (when-not (map? raw) (bad "not a map"))
    (let [{:keys [mothership clutches sources remotes departed]} raw]
      (when-not (vector? clutches) (bad ":clutches is not a vector"))
      (doseq [{:keys [name band] :as c} clutches]
        (when-not (and (map? c) (string? name) (re-matches name-re name)) (bad (str "bad clutch name " (pr-str name))))
        (when-not (band? band) (bad (str "bad band " (pr-str band) " of " name))))
      (when-not (= (count clutches) (count (distinct (map :name clutches)))) (bad "a name is listed twice"))
      (when (and (string? mothership) (not (some #(= mothership (:name %)) clutches)))
        (bad (str "mothership " (pr-str mothership) " is not listed")))
      (when-not (or (nil? mothership) (string? mothership) (remote-mothership? mothership))
        (bad (str "bad mothership " (pr-str mothership) " — a listed clutch's name, or {:host :home}")))
      (when (and (seq clutches) (not mothership)) (bad "no mothership named"))
      (when-not (or (nil? remotes) (and (vector? remotes) (every? remote? remotes)))
        (bad ":remotes is not a vector of {:host :machine [:volume]}"))
      (when-not (or (nil? departed) (and (vector? departed) (every? #(and (string? %) (re-matches name-re %)) departed)))
        (bad ":departed is not a vector of clutch names"))
      (when-let [both (seq (filter (set departed) (map :name clutches)))]
        (bad (str (pr-str (first both)) " is both listed and departed")))
      (when-not (or (nil? sources) (map? sources)) (bad ":sources is not a map"))
      (doseq [[s owner] sources]
        (when-not (source? s) (bad (str "bad source " (pr-str s))))
        (when-not (some #(= owner (:name %)) clutches) (bad (str "source " (pr-str s) " owned by unlisted " (pr-str owner)))))
      {:mothership (if (map? mothership) (select-keys mothership [:host :home]) mothership)
       :clutches   (mapv #(select-keys % [:name :band]) clutches)
       :sources    (or sources {})
       :remotes    (mapv #(select-keys % [:host :machine :volume]) remotes)
       :departed   (vec departed)})))

(def ^:private cache (atom {}))

(def ^:private ^:dynamic *afresh*
  "Whether `read-registry` reads the file whatever is cached: so for whoever holds the list's lock
   (`with-machine-lock`), who writes back what it read."
  false)

(defn- read-registry
  "The parsed registry of machine directory `machine`, or nil when it is known to have no
   clutches.edn (`presence/present?`); throws where that cannot be told, as it does where the file
   does not read — a registry that could not be looked at is never read as none, which would
   resolve every home to the legacy one. Cached on the file's inode, finest modification time and
   size (`nio/file-stamp`), since a process resolves its home on almost every path it builds. A
   filesystem may give a freed inode out again within one tick of its clock, so under the list's
   lock nothing cached is answered (`*afresh*`)."
  [machine]
  (let [f (io/file (clutches-file machine))]
    (when (presence/present? f)
      (let [k   (nio/file-stamp (str f))
            hit (when-not *afresh* (get @cache (canonical f)))]
        ;; no stamp: the file went since it was seen, and nothing cached stands for it
        (if (and k (= k (:k hit)))
          (:v hit)
          (let [v (parse-registry (edn/read-string (slurp f)) (str f))]
            (swap! cache assoc (canonical f) {:k k :v v})
            v))))))

(defn- with-homes [machine {:keys [mothership clutches]}]
  (mapv (fn [{:keys [name] :as c}]
          (assoc c :home (home-of machine name) :machine machine :mothership? (= name mothership)))
        clutches))

(defn- clutches-in
  "Every clutch registered in machine directory `machine`, as `clutches` answers them."
  [machine]
  (if-let [r (read-registry machine)] (with-homes machine r) []))

(defn ^{:malli/schema [:=> [:cat] [:sequential :map]]}
  clutches
  "Every clutch the current machine directory registers: {:name :home :machine :band [lo hi]
   :mothership?}, its home derived as <machine directory>/homes/<name> and :mothership? whether
   clutches.edn names it the mothership — never, where the mothership lives on another machine.
   Empty on a machine not yet adopted."
  []
  (clutches-in (machine-dir)))

(defn ^{:malli/schema [:=> [:cat] [:maybe [:or [:tuple [:enum :here] :map]
                                             [:tuple [:enum :remote] [:map [:host :string] [:home :string]]]]]]}
  mothership
  "Where the current machine's mothership lives: [:here <clutch, as `clutches` answers it>] when
   this machine registers it, [:remote {:host :home}] when clutches.edn records it on another
   machine — reached by `:host` over ssh, its home `:home` there — and nil on a machine not yet
   adopted."
  []
  (let [m (machine-dir)]
    (when-let [r (read-registry m)]
      (if (map? (:mothership r))
        [:remote (:mothership r)]
        [:here (some #(when (:mothership? %) %) (with-homes m r))]))))

(defn ^{:malli/schema [:=> [:cat] [:sequential [:map [:host :string] [:machine :string]]]]}
  remotes
  "The machines whose clutches phone the mothership this machine registers, each {:host <ssh host>
   :machine <its machine directory there>}: what clutches.edn lists as :remotes. Empty on a machine
   not yet adopted."
  []
  (:remotes (read-registry (machine-dir)) []))

;; ── which clutch this process acts for ───────────────────────────────────────

(defn- unresolved
  "The refusal `current` answers when no clutch resolves: why, naming the machine's clutches and
   the way out, and those clutches."
  [why cs]
  [:refused {:why      (str why " — this machine's clutches: "
                            (if (seq cs) (str/join ", " (map #(str (:name %) " (" (:home %) ")") cs)) "none")
                            ". Set NIDO_HOME to one of their homes, or run from inside one.")
             :clutches (vec cs)}])

(defn- resolve-current
  "The pure resolution `current` makes from an environment view {:machine :home :cwd}."
  [{:keys [machine home cwd]}]
  (let [machine (or machine (str (System/getProperty "user.home") "/.nido"))]
    (if-let [r (read-registry machine)]
      (let [cs (with-homes machine r)]
        (if home
          (or (some #(when (= (canonical home) (canonical (:home %))) [:clutch %]) cs)
              (unresolved (str "NIDO_HOME " home " names no clutch registered in " (clutches-file machine)) cs))
          (or (some #(when (and cwd (under? (:home %) cwd)) [:clutch %]) cs)
              (unresolved (str "no clutch resolved: NIDO_HOME is unset and " cwd " is in no clutch's home") cs))))
      [:legacy (or home machine)])))

(defn ^{:malli/schema [:=> [:cat] [:or [:tuple [:enum :clutch] [:map [:name :string] [:home :string]
                                                                   [:band :Band] [:mothership? :boolean]]]
                                         [:tuple [:enum :legacy] :string]
                                         [:tuple [:enum :refused] [:map [:why :string]
                                                                        [:clutches [:sequential :map]]]]]]}
  current
  "The clutch this process acts for: the registered one whose home NIDO_HOME names, else the one
   whose home holds the working directory, as [:clutch {:name :home :machine :band :mothership?}].
   When none resolves it answers, as data, [:refused {:why :clutches}] — why, naming the clutches
   and the way out, and the clutches — and no default is fallen back on: a caller that needs a
   home throws :why, as ex-data :refused :no-clutch. On a machine not yet adopted (no clutches.edn) it answers
   [:legacy <home>]: NIDO_HOME, else the machine directory, ~/.nido."
  []
  (resolve-current (env)))

(defn- path-under
  "The part of `s` under home `home` when `s` is wholly a path there, or nil: a string that only
   mentions such a path, a line of prose or a diagnosis, is never one. It is the home itself
   (\"\"), or a path beneath it whose part under the home either holds no whitespace or names a
   file that exists — under `at`, the home the path is read in, `home` itself unless given — so a
   file whose own name holds a space is a path, and `<path> could not be read`, naming no file,
   is prose. Whatever the home's own path holds does not count."
  ([home s] (path-under home s home))
  ([home s at]
   (when (string? s)
     (some (fn [h]
             (cond (= s h) ""
                   (str/starts-with? s (str h "/"))
                   (let [rel (subs s (inc (count h)))]
                     (when (or (not (re-find #"\s" rel)) (.exists (io/file (str at) rel))) rel))))
           (home-forms home)))))

(defn ^{:malli/schema [:=> [:cat] [:map [:rehome fn?] [:origins [:vector :string]]]]}
  rehoming
  "{:rehome :origins}, both made from one reading of the machine's list. :rehome is a function
   rebasing a value a record held before records named their home's files
   home-relatively: a string that is wholly a path under a home the current clutch's records can
   have been carried from — the machine directory itself, the legacy home adopt moved into the
   mothership, each clutch registered before the current one, which split may have moved it
   out of, and each clutch departed to another machine (`move-away!`) — is answered as the same path under the current clutch's home. A clutch registered
   later never held one of them, since split moves records only into the clutch it registers.
   Only a whole value is rebased: a path inside a longer text — a diagnosis, a prompt, an error —
   is kept as written, and so is a path under any other home, which only another clutch's
   evidence (a phoned-home message) names. Every home lies inside the machine directory, so a path
   under a registered home — this one's included — is never read as one under the machine
   directory itself. It answers a value as it is on a machine not yet adopted, for a process
   acting for no clutch, and for anything not a string.

   :origins are those homes it rebases from, each once and sorted: with the home it rebases onto,
   all of the machine's list that decides what it answers. None where it rebases nothing."
  []
  (let [[tag c] (current)]
    (if (not= :clutch tag)
      {:rehome identity :origins []}
      (let [here    (:home c)
            all     (clutches-in (:machine c))
            ;; homes/ holds only homes, registered or not: nothing under it was the legacy home's
            homes   (conj (mapv :home all) (str (:machine c) "/homes"))
            gone    (map #(home-of (:machine c) %) (:departed (read-registry (:machine c))))
            earlier (->> (concat gone (map :home (take-while #(not= (:name c) (:name %)) all)))
                         (remove #(= (canonical here) (canonical %)))
                         distinct
                         vec)
            rebase  (fn [h text] (when-let [rel (path-under h text here)]
                                   (if (= "" rel) here (str here "/" rel))))]
        {:origins (vec (sort (distinct (conj earlier (str (:machine c))))))
         :rehome
         (fn [text]
           (cond
             ;; a path under a registered home is that home's, whatever lies above it
             (some #(path-under % text here) earlier) (some #(rebase % text) earlier)
             (some #(path-under % text here) homes)   text
             :else (or (rebase (:machine c) text) text)))}))))

(defn ^{:malli/schema [:=> [:cat] fn?]}
  rehomer
  "The function `rehoming` makes, for a caller that keeps nothing made with it."
  []
  (:rehome (rehoming)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  rehome
  "`text` as `rehomer` answers it: a value wholly a path under another home of this machine
   rebased onto the current clutch's home."
  [text]
  ((rehomer) text))

(defn- printers
  "The two ways nido writes data as text, by name: `pr-str`, and `pprint` as a typed entry's body is
   written."
  [fmt v]
  (case fmt :pr (pr-str v) :pprint (with-out-str (pprint/pprint v))))

(defn- whole-data
  "[value] when string `s` reads wholly as one EDN map or vector, else nil."
  [s]
  (when (re-find #"^[\[{]" s)
    (try (let [r (java.io.PushbackReader. (java.io.StringReader. s))
               v (edn/read {:eof ::none} r)]
           (when (and (coll? v) (= ::none (edn/read {:eof ::none} r)))
             [v]))
         (catch Exception _ nil))))

(defn- written-as
  "Which of nido's `printers` writes `v` as exactly the string `s`, or nil when none does."
  [s v]
  (try (some #(when (= s (printers % v)) %) [:pr :pprint])
       (catch Exception _ nil)))

(defn- within-serialized
  "String `s` with `f` applied to the data it holds, when it is wholly one EDN map or vector exactly
   as nido writes data as text (`printers`) — a typed ledger entry's body — and written again in
   that form; `s` itself where `f` changes nothing, and for text in any other form, prose included,
   which could not be written back identically. Printing a long entry costs far more than reading
   it, so the form is looked for only once `f` has changed something."
  [s f]
  (or (when-let [[v] (whole-data s)]
        (let [v' (f v)]
          (when (not= v v')
            (some-> (written-as s v) (printers v')))))
      s))

(defn ^{:malli/schema [:=> [:cat :string :any] :any]}
  home-refs
  "`x` with every string in it that is wholly a path under `home` replaced by {:home-relative
   <path under home>} — how a record a clutch keeps names its own home's files, so adopt or split
   can carry it whole into another home and it names them there. A string that is wholly
   serialized EDN data is encoded within, the same way, and kept as text. A string inside prose is
   kept as written, and so is a path under any other directory."
  [home x]
  (walk/postwalk (fn [v]
                   (if-let [rel (path-under home v)]
                     {:home-relative rel}
                     ;; Serialized text that never names the home holds no path under it, so it
                     ;; would be written back as it is: it is not read and printed again to say so.
                     (if (and (string? v) (some #(str/includes? v %) (home-forms home)))
                       (within-serialized v #(home-refs home %))
                       v)))
                 x))

(declare resolve-home-refs*)

(defn ^{:malli/schema [:function [:=> [:cat :string :any] :any] [:=> [:cat :string :any fn?] :any]]}
  resolve-home-refs
  "The inverse of `home-refs` under `home`, the home reading `x`: each {:home-relative …} is the
   path under `home`, and a string written before the encoding that is wholly a path under a home
   this clutch's records can have been carried from is rebased by `rehomer` — within a string that
   is wholly serialized EDN data too, which stays text. A reader resolving many values passes
   `rehome`, the rehomer it made once (`rehomer` reads the machine's list each time it is made)."
  ([home x] (resolve-home-refs* home x (delay (rehomer))))
  ([home x rehome] (resolve-home-refs* home x (delay rehome))))

(defn- resolve-home-refs*
  [home x rehome]
  (walk/postwalk (fn [v]
                   (cond
                     (and (map? v) (= 1 (count v)) (string? (:home-relative v)))
                     (let [rel (:home-relative v)] (if (= "" rel) (str home) (str home "/" rel)))
                     (and (string? v) (str/starts-with? v "/")) (@rehome v)
                     ;; Serialized text holding neither an encoded path nor a string that starts
                     ;; with one decodes to itself, so it is not read and printed again to say so:
                     ;; a nested string shows its quote in the text, escaped or not.
                     (and (string? v)
                          (or (str/includes? v ":home-relative") (str/includes? v "\"/")))
                     (within-serialized v #(resolve-home-refs* home % rehome))
                     :else v))
                 x))

(defn ^{:malli/schema [:function [:=> [:cat] [:map-of :string :string]]
                                  [:=> [:cat [:or :map :string]] [:map-of :string :string]]]}
  child-env
  "The environment that makes a child act for a clutch — the current one unless given one, as
   `current` or `register!` answers it ({:home :machine}), or the legacy home's path: its home as
   NIDO_HOME, with, for a registered clutch, the machine directory registering it as NIDO_MACHINE.
   The one place a home is handed on, so no child is given a home without the directory that
   registers it."
  ([] (let [[tag v] (current)]
         (when (= :refused tag) (throw (ex-info (:why v) (assoc v :refused :no-clutch))))
         (child-env v)))
  ([c]
   (if (string? c)
     {"NIDO_HOME" c}
     (cond-> {"NIDO_HOME" (str (:home c))}
       (:machine c) (assoc "NIDO_MACHINE" (str (:machine c)))))))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string]] :string]}
  shell-env
  "`env` (as `child-env` answers it) as a shell prefix of single-quoted assignments."
  [env]
  (apply str (for [[k v] (sort env)] (str k "='" (str/replace v "'" "'\"'\"'") "' "))))

;; ── writes to the machine directory's list ──────────────────────────────────

(def ^:private lock-monitor
  "A file lock is held per process, so threads of one process take this first." (Object.))

(defn- beside-machine
  "A file named for machine directory `machine` beside it, in its parent — the lock, which must
   outlive the directory's removal. Built from its canonical path, so every writer of one machine
   directory's list, whatever its temp directory or spelling of the path, names the same file."
  [machine suffix]
  (let [m (io/file (canonical machine))
        p (.getParentFile m)]
    ;; In nido's runtime the machine directory is a volume mounted at /nido/machine, and its parent
    ;; is each container's own, unwritable image directory: a lock there would be no container's
    ;; but the one holding it. There the volume's root holds it, which nothing removes.
    (if (and p (.isDirectory p) (not (.canWrite p)))
      (io/file m suffix)
      (io/file p (str (.getName m) suffix)))))

(defn- read-mark
  "The text of the lock file open on `ch`."
  [^FileChannel ch]
  (let [buf (java.nio.ByteBuffer/allocate (int (.size ch)))]
    (.read ch buf 0)
    (String. (.array buf))))

(defn- lock-mark!
  "What the lock file open on `ch`, locked, holds: a random mark, written here when it is empty."
  [^FileChannel ch]
  (when (zero? (.size ch))
    (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str (random-uuid)))) 0))
  (read-mark ch))

(defn- with-machine-lock
  "Run `f` holding an exclusive OS lock for machine directory `machine`, on a lock file beside it.
   remove-machine! deletes that file, and a lock held on a deleted file keeps out nobody who opens
   the path afterwards; so each lock file carries a mark of its own, and the lock is taken again
   until the file locked is the one at the path.

   A POSIX lock is dropped when its process closes any descriptor of the file, not only the one it
   was taken on. So the channel that reads the mark at the path stays open until `f` has run, and
   nothing here may open and close the lock file while the lock is held.

   `f` reads the list from the file, never from the cache."
  [machine f]
  (let [lockf (beside-machine machine ".clutches.lock")
        open  (fn [& opts] (FileChannel/open (.toPath lockf) (into-array StandardOpenOption opts)))]
    (.mkdirs (.getParentFile lockf))
    (locking lock-monitor
      (loop []
        ;; Released by closing a channel, which the OS also does when the process dies.
        (let [r (with-open [^FileChannel ch (open StandardOpenOption/CREATE StandardOpenOption/READ
                                                  StandardOpenOption/WRITE)]
                  (.lock ch)
                  (let [mark (lock-mark! ch)]
                    (when-let [there (try (open StandardOpenOption/READ)
                                          (catch java.nio.file.NoSuchFileException _ nil))]
                      (with-open [^FileChannel there there]
                        (when (= mark (read-mark there)) [(binding [*afresh* true] (f))])))))]
          (if r (first r) (recur)))))))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  remove-machine!
  "Remove machine directory `machine`, then what register! and claim-source! keep beside it — a temp
   file an older release's write cut short left there and, last, the lock file — holding the list's
   lock throughout, so a verb that made a machine directory for a child leaves nothing of it once
   the child has exited."
  [machine]
  (with-machine-lock machine
    (fn []
      (let [m    (io/file (canonical machine))
            lock (beside-machine machine ".clutches.lock")
            ;; in nido's runtime the lock lies in the directory itself: it and its directory go last
            kept (if (= m (.getParentFile lock)) #{(.toPath lock) (.toPath m)} #{})]
        ;; Files/walk follows no symlink, so nothing outside the directory is touched
        (when (.exists m)
          (with-open [paths (Files/walk (.toPath m) (make-array java.nio.file.FileVisitOption 0))]
            (doseq [^java.nio.file.Path p (remove kept (reverse (vec (iterator-seq (.iterator paths)))))]
              (Files/deleteIfExists p))))
        (doseq [^java.io.File f (.listFiles (.getParentFile m))
                :when (and (str/starts-with? (.getName f) (str (.getName m) ".clutches."))
                           (not= (.getName lock) (.getName f)))]
          (.delete f))
        (.delete lock)
        (when (seq kept) (.delete m))))))

(defn- write-registry!
  "Write registry `r` as machine directory `machine`'s clutches.edn through a temp file renamed into
   place. The temp file is written inside the machine directory, so the rename never crosses a
   filesystem: ~/.nido may be a volume of its own, its parent on another."
  [machine r]
  (let [target (io/file (clutches-file machine))
        tmp    (io/file (canonical machine) (str ".clutches.edn.tmp-" (System/nanoTime)))]
    (.mkdirs (.getParentFile target))
    (spit tmp (with-out-str (binding [*print-namespace-maps* false]
                              (prn (cond-> r
                                     (empty? (:remotes r))  (dissoc :remotes)
                                     (empty? (:departed r)) (dissoc :departed))))))
    (Files/move (.toPath tmp) (.toPath target)
                (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
    (swap! cache dissoc (canonical target))
    r))

(defn- overlaps?
  "Whether two bands, each [lo hi] with both ends in it, share a port."
  [[a b] [c d]]
  (and (<= a d) (<= c b)))

(defn- refuse! [kind msg data] (throw (ex-info msg (assoc data :refused kind))))

(defn- current-name-in
  "The name of the clutch this process acts for when it is registered in `machine`, else nil."
  [machine]
  (let [[tag v] (current)]
    (when (and (= :clutch tag) (= (canonical machine) (canonical (:machine v))))
      (:name v))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] [:maybe :string]]}
  name-refusal
  "Why no clutch named `name` stands beside those named `others`, naming both, or nil: one's name is the
   other's followed by -…, so what is named as the longer one's (nido-a-b-secrets, clutch a-b's) is named
   as the shorter one's too, whose containers could take it, before the longer one is there or after.
   `name` itself among `others` is no other. Pure."
  [name others]
  (when-let [o (some #(when (or (str/starts-with? (str %) (str name "-")) (str/starts-with? (str name) (str % "-"))) %) others)]
    (let [[short long] (sort-by count [(str name) (str o)])]
      (str "clutch " name " cannot stand beside clutch " o ": what is named nido-" long "-… is named as clutch " short
           "'s as well, whose containers could take it. Neither of two clutches may have the other's name followed by -…;"
           " give " name " another name"))))

(defn- registration-refusal!
  "Throw the refusal register! would give clutch request `c` in machine directory `machine` as its
   list stands now, or answer that list. The one statement of what register! refuses."
  [{:keys [name band sources] :as c} machine]
  (when-not (and (string? name) (re-matches name-re name))
    (refuse! :bad-clutch (str "a clutch's name is lowercase letters, digits and dashes: " (pr-str name)) {:clutch c}))
  (when-not (band? band)
    (refuse! :bad-clutch (str "a band is [lo hi] of ports, both ends in it: " (pr-str band)) {:clutch c}))
  (doseq [s sources]
    (when-not (source? s) (refuse! :bad-clutch (str "not a Slack source: " (pr-str s)) {:clutch c})))
  (let [r    (or (read-registry machine) {:mothership nil :clutches [] :sources {} :remotes [] :departed []})
        mine (current-name-in machine)]
    (when (some #{name} (:departed r))
      (refuse! :name-taken (str "a clutch named " name " left this machine; its home may still lie at "
                                (home-of machine name)) {:name name}))
    (when (some #(= name (:name %)) (:clutches r))
      (refuse! :name-taken (str "a clutch named " name " is already registered in " (clutches-file machine)) {:name name}))
    (when-let [why (name-refusal name (map :name (:clutches r)))]
      (refuse! :name-taken why {:name name}))
    (when-let [o (some #(when (overlaps? band (:band %)) %) (:clutches r))]
      (refuse! :band-overlap (str "band " band " shares a port with " (:name o) "'s " (:band o)) {:band band :with o}))
    (doseq [s sources]
      (when-let [owner (get (:sources r) s)]
        (when (not= owner mine)
          (refuse! :source-owned (str "source " (pr-str s) " is owned by clutch " owner) {:source s :owner owner}))))
    r))

(defn ^{:malli/schema [:function [:=> [:cat :map] :any] [:=> [:cat :map :string] :any]]}
  check-registration!
  "Refuse, as register! would, clutch request `c` in a machine directory's list as it stands now —
   the current machine directory's unless given another — changing nothing. For a verb that must
   know register! will take its clutch before it does anything it cannot undo."
  ([c] (check-registration! c (machine-dir)))
  ([c machine] (registration-refusal! c machine) nil))

(defn ^{:malli/schema [:function [:=> [:cat :map] :map] [:=> [:cat :map :string] :map]]}
  register!
  "Add clutch {:name :band [lo hi] :sources #{source …}} to a machine directory's clutches.edn —
   the current one unless given another, as a verb gives the machine directory it made for its
   child — and answer it as `clutches` does. Refuses (ex-data :refused) :bad-clutch for a malformed
   request, :name-taken for a name listed there or one that and a listed one extend each other
   (`name-refusal`), :band-overlap for a band sharing a port with another clutch's there, and
   :source-owned for a source owned there by a clutch other than the one this process acts for.
   With :remote-mothership {:host :home}, a machine directory that names no mothership yet records
   that one, on another machine, rather than making this clutch its mothership.
   Every other source given — one no clutch owns there, or one this process's clutch owns, as a
   split hands over its moved projects' — becomes the registered clutch's in the same write, as its
   one owner. The first clutch a machine directory registers is named its mothership; a later one
   never is, nor is any where the mothership lives on another machine."
  ([c] (register! c (machine-dir)))
  ([{:keys [name band sources remote-mothership] :as c} machine]
   (when (and remote-mothership (not (remote-mothership? remote-mothership)))
     (refuse! :bad-clutch (str "a mothership on another machine is {:host <ssh host> :home <its home there>}: "
                               (pr-str remote-mothership)) {:clutch c}))
   (with-machine-lock machine
     (fn []
       (let [r (registration-refusal! c machine)]
         (let [r' (-> r
                      (update :clutches conj {:name name :band band})
                      ;; a clutch that phones a mothership on another machine never becomes this
                      ;; machine's mothership by being registered first
                      (update :mothership #(or % (some-> remote-mothership (select-keys [:host :home])) name))
                      (update :sources merge (zipmap sources (repeat name))))]
           (write-registry! machine r')
           (some #(when (= name (:name %)) %) (with-homes machine r'))))))))

(defn ^{:malli/schema [:=> [:cat :map :string] :map]}
  ensure-registered!
  "Clutch {:name :band} as `clutches` answers it from machine directory `machine`'s list: the one
   registered under that name, whatever band it was registered with, else the one `register!`
   registers now. What bringing a clutch up in nido's runtime makes sure of before any of its
   containers resolves its home (`nido.platform.runtime/up!`)."
  [{:keys [name] :as c} machine]
  (or (some #(when (= name (:name %)) %) (clutches-in machine))
      (register! c machine)))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  claim-source!
  "Make Slack source `source` — {:slack-channel <channel id>} or {:slack-app <app fingerprint>} —
   the current clutch's in clutches.edn, answering {:source :owner}. Refuses (ex-data :refused
   :source-owned, :owner) a source another clutch owns. On a machine not yet adopted there is no
   list to claim in, and the legacy home runs every source it declares: {:source :owner :legacy}."
  [source]
  (when-not (source? source)
    (refuse! :bad-source (str "not a Slack source: " (pr-str source)) {:source source}))
  (let [[tag v] (current)]
    (when (= :refused tag) (throw (ex-info (:why v) (assoc v :refused :no-clutch))))
    (if (= :legacy tag)
      {:source source :owner :legacy}
      (let [machine (:machine v) me (:name v)]
        (with-machine-lock machine
          (fn []
            (let [r (read-registry machine) owner (get (:sources r) source)]
              (cond
                (= owner me) {:source source :owner me}
                owner (refuse! :source-owned
                               (str "source " (pr-str source) " is owned by clutch " owner ", not " me)
                               {:source source :owner owner})
                :else (do (write-registry! machine (assoc-in r [:sources source] me))
                          {:source source :owner me})))))))))

(defn ^{:malli/schema [:function [:=> [:cat :map] [:sequential :map]] [:=> [:cat :map :string] [:sequential :map]]]}
  add-remote!
  "Record, in a machine directory's clutches.edn — the current one unless given another — that the
   clutches of machine {:host <ssh host> :machine <its machine directory there>} phone this
   machine's mothership, answering the list's :remotes. Refuses (ex-data :refused) :bad-remote for
   a malformed one and :not-the-mothership where this machine registers no mothership. Adding one
   already listed changes nothing."
  ([remote] (add-remote! remote (machine-dir)))
  ([{:keys [host machine volume] :as remote} dir]
   (when-not (remote? remote)
     (refuse! :bad-remote (str "a remote is {:host <ssh host> :machine <absolute machine directory>}: " (pr-str remote))
              {:remote remote}))
   (with-machine-lock dir
     (fn []
       (let [r (read-registry dir)]
         (when-not (and r (string? (:mothership r)))
           (refuse! :not-the-mothership (str (clutches-file dir) " registers no mothership to phone home to")
                    {:machine dir}))
         (let [rm (cond-> {:host host :machine machine} volume (assoc :volume volume))]
           (if (some #{rm} (:remotes r))
             (:remotes r)
             (:remotes (write-registry! dir (update r :remotes (fnil conj []) rm))))))))))

(defn ^{:malli/schema [:function [:=> [:cat :string [:maybe :map]] :map]
                                  [:=> [:cat :string [:maybe :map] :string] :map]]}
  move-away!
  "Record, in a machine directory's clutches.edn — the current one unless given another — that
   clutch `name` no longer lives here: it leaves the list, the Slack sources it owned are owned by
   no clutch here, and its name is kept under :departed, so its home is still read as one this
   machine's records can have been carried from and no new clutch takes it. Where it was the
   mothership, `to` ({:host <ssh host> :home <its home there>}) is where it lives now, which
   phonehome then sends to; for any other clutch `to` is not needed. Answers the new list. Its home
   is left on disk: removing it is the person's call. Refuses (ex-data :refused) :no-such-clutch
   for a name not listed and :bad-mothership for a mothership moved with no valid `to`."
  ([name to] (move-away! name to (machine-dir)))
  ([name to dir]
   (with-machine-lock dir
     (fn []
       (let [r (read-registry dir)]
         (when-not (some #(= name (:name %)) (:clutches r))
           (refuse! :no-such-clutch (str "no clutch named " name " is registered in " (clutches-file dir)) {:name name}))
         (let [mother? (= name (:mothership r))]
           (when (and mother? (not (remote-mothership? to)))
             (refuse! :bad-mothership (str name " is the mothership: name where it lives now, {:host <ssh host> :home <its home there>}, not "
                                           (pr-str to))
                      {:to to}))
           (write-registry! dir (-> r
                                    (update :clutches (fn [cs] (filterv #(not= name (:name %)) cs)))
                                    (update :sources (fn [ss] (into {} (remove #(= name (val %))) ss)))
                                    (update :departed (fnil conj []) name)
                                    (cond-> mother? (assoc :mothership (select-keys to [:host :home])))))))))))

;; ── carrying a clutch to another machine ─────────────────────────────────────

(def ^:private path-goes-on
  "What, right after a directory's path, says the text names another file: a character a file name
   holds where it is written as a path — a letter, digit or mark of any script, or one of
   _ ~ - + @ % = # $ ^ * ( [ { — an escaped space, an `&` that joins no two commands and begins no
   entity, or full stops, `!` or `?` a sentence does not end at. Whitespace, quotes, `,` `;` `:` `|`
   and closing brackets end a path, as prose, serialized data and lists of paths write them."
  (str "[\\p{L}\\p{N}\\p{M}\\p{So}_~+@%=#$^*(\\[{-]"
       "|\\\\+ "
       "|&(?!&|\\s|$|\\w+;)"
       "|[.!?]+(?![.!?]|\\s|$|[\\\\\"'`,;:|)\\]}<>\\p{Pf}\\p{Pi}])"))

(def ^:private file-url
  "What, right before a directory's path, says it is the path of a file URL: `file:///x`, `file:/x`,
   `git+file:///x`, `file://localhost/x`, or an editor's `vscode://file/x`, the editors named. Any other
   URL names a host, `git://file/x` the one called file, and a path of that host's."
  (str "(?<=(?<![\\p{L}\\p{N}_])(?:file:|file://|file://localhost"
       "|(?:vscode|vscode-insiders|vscodium|cursor|windsurf|zed)://file))"))

(defn- url-form
  "How a URL writes the directory `dir`: `/x/my%20app` for `/x/my app`. What is no absolute path, as it is."
  [dir]
  (if (str/starts-with? dir "/") (.toASCIIString (java.net.URI. nil nil dir nil)) dir))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string]] [:vector :string]]}
  written-forms
  "Every way `relocator` finds a directory `moves` names written: as it is, and as a URL writes it. What
   holds none of them it leaves, so a search for them finds all it would change. Pure."
  [moves]
  (vec (distinct (mapcat (juxt identity url-form) (keys moves)))))

(def ^:private url-path-goes-on
  "`path-goes-on` in a URL, where `#` and `?` begin what is no more of the path."
  (-> path-goes-on (str/replace "=#$" "=$") (str/replace "|[.!?]+(?!" "|[.!]+(?!")))

(defn- relocation
  "What `relocator` finds the directories `moves` names by, and gives those a file URL names: {:re, whose
   first group is a key of :urls, a directory as a URL writes it, and whose second one of `moves`}."
  [moves]
  (let [quoted (fn [ks] (str/join "|" (map #(java.util.regex.Pattern/quote %) (sort-by (comp - count) ks))))
        urls   (into (into {} (remove #(str/includes? (key %) "%")) moves)
                     (map (fn [[from to]] [(url-form from) (url-form to)])) moves)]
    {:urls urls
     ;; either alternative begins by taking one of `written-forms` right where it stands, so the
     ;; lookahead in front changes no match: without it every lookbehind is tried at every character
     :re   (re-pattern (str "(?=" (quoted (written-forms moves)) ")(?:"
                            file-url "(" (quoted (keys urls)) ")(?!" url-path-goes-on ")"
                            "|(?<![\\p{L}\\p{N}\\p{M}_.~/-])(?<![\\p{L}\\p{N}\\p{M}_.~/-][+@%])(?<!(?<![\\p{L}\\p{N}_])file:)"
                            "(" (quoted (keys moves)) ")(?!" path-goes-on "))"))}))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :string]] fn?]}
  relocator
  "A function answering a string with every path under a key of `moves` ({old directory → new
   directory}, each absolute) named under that key's directory instead, anywhere in it — inside
   prose, serialized data or a JSON document too, as a clutch carried to another machine must name
   that machine's checkouts and home wherever its records wrote them. A key matches only as whole
   path components: not preceded by a character a path name holds, and followed by `/`, or by what
   ends a path where it is written (`path-goes-on` says what does not) — so /x/nido never matches
   /x/nido-worktrees, /x/nido.bak, /x/nido+data or /x/nido%20old, and does match in `in /x/nido, and`
   and at a sentence's end. The path of a file URL is one too (`file-url`), never that of a URL naming
   a host, nor `//x/nido`; there alone a key is matched as a URL writes it (`url-form`), and as it is
   where it holds no `%`, which a URL reads as an escape. A name holding a character that ends a path (an unescaped space, a
   comma) is read up to it. The longest matching key wins, so a key may map a directory inside
   another key's to itself and keep what lies there. Anything not a string is answered as it is."
  [moves]
  (if (empty? moves)
    identity
    (let [{:keys [re urls]} (relocation moves)
          forms (written-forms moves)]
      (fn [s]
        (if (and (string? s) (some #(str/includes? s %) forms))
          (str/replace s re (fn [[_ url plain]] (if url (get urls url) (get moves plain))))
          s)))))
