(ns nido.bench.memory
  "Memory measurement harness for a project's dev JVM under nido.

   For each lever (a named variation of deps.edn + JVM opts + aliases),
   the harness:
     1. Mutates the session worktree's deps.edn if the lever requires it.
     2. Starts a session via the normal nido lifecycle (which boots PG +
        JVM + app in single-phase per B2).
     3. Snapshots the repl JVM's memory via `ps` (RSS) and `jcmd`
        (NativeMemoryTracking summary + heap info).
     4. Stops the session and restores deps.edn.

   Levers marked :cp-only? true skip boot and only report the classpath
   JAR size under the patched deps — a quick upper-bound for what
   removing those deps would save.

   Results land at ~/.nido/state/bench/<project>/<timestamp>/results.csv."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [nido.design.check :as design]
   [nido.platform.admission :as admission]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.host :as host]
   [nido.platform.launch :as launch]
   [nido.platform.process :as proc]
   [nido.session.engine :as engine]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]))

;; ---------------------------------------------------------------------------
;; Lever catalog
;; ---------------------------------------------------------------------------

(def default-jvm-extra-opts
  "Opts added to every bench variation so the JVM exposes native-memory
   tracking data. Cost: ~5-10% throughput + a per-class overhead. That's
   acceptable for a one-shot measurement.

   The `-J` prefix is required by the `clojure` CLI — without it,
   `-XX:…` would be parsed as an alias selector (`-X:…`), corrupting
   the launch line."
  ["-J-XX:NativeMemoryTracking=summary"])

(def default-levers
  "Per-brian lever definitions. Each lever mutates deps.edn and/or JVM
   opts along one axis so its memory delta is attributable.

   Fields:
     :name         - short kw identifier (row key in results.csv)
     :doc          - human description
     :cp-only?     - true → classpath-size only, don't boot
     :aliases      - :jvm-aliases override for session:up (defaults to
                     session.edn :defaults :jvm :aliases if absent)
     :extra-opts   - extra JVM opts appended to the default NMT flag
     :heap-max     - :jvm-heap-max override (string, e.g. \"2g\")
     :remove-deps  - set of symbols to remove from top-level :deps
     :remove-alias-deps - {alias-kw #{sym ...}} to remove from
                          :aliases <alias> :extra-deps"
  [{:name :baseline
    :doc "Current defaults (from session.edn + deps.edn)."}

   {:name :drop-techascent
    :doc "Remove techascent/* + scicloj/tablecloth (unused in src/main)."
    :remove-deps #{'techascent/tech.ml.dataset
                   'techascent/tech.ml.dataset.sql
                   'techascent/tech.viz
                   'scicloj/tablecloth}}

   {:name :drop-rad-dev
    :doc "Use Maven fulcro/fulcro-rad/pathom3 instead of local-repo sources."
    :aliases [:dev :cider/nrepl]}

   {:name :drop-dev-extras
    :doc "Strip Portal + clj-async-profiler + fulcro-inspect from :dev alias."
    :remove-alias-deps
    {:dev #{'djblue/portal
            'com.clojure-goes-fast/clj-async-profiler
            'com.fulcrologic/fulcro-inspect
            'criterium/criterium}}}

   {:name :slim-tika
    :doc "Drop tika-parsers-standard-package, keep tika-core."
    :remove-deps #{'org.apache.tika/tika-parsers-standard-package}}

   {:name :dedupe-aws-sdk
    :doc "Classpath-only: drop software.amazon.awssdk/*. Boot would fail (s3.clj uses both SDKs) — upper-bound only."
    :cp-only? true
    :remove-deps #{'software.amazon.awssdk/auth
                   'software.amazon.awssdk/s3}}

   {:name :string-dedup+meta-cap
    :doc "G1 string deduplication + MaxMetaspaceSize cap at 256m."
    :extra-opts ["-J-XX:+UseStringDeduplication"
                 "-J-XX:MaxMetaspaceSize=256m"]}

   {:name :zgc
    :doc "Switch from G1 to ZGC (better memory return to OS)."
    :extra-opts ["-J-XX:+UseZGC"]}

   {:name :drop-tika-entirely
    :doc "Classpath-only: drop all tika + bcjmail (hypothetical: move conversion to separate service)."
    :cp-only? true
    :remove-deps #{'org.apache.tika/tika-core
                   'org.apache.tika/tika-parsers-standard-package
                   'org.bouncycastle/bcjmail-jdk18on
                   'org.apache.pdfbox/pdfbox
                   'org.apache.poi/poi
                   'org.apache.poi/poi-ooxml}}])

;; ---------------------------------------------------------------------------
;; deps.edn mutation — reversible via backup file
;; ---------------------------------------------------------------------------

(defn- read-deps-edn [path]
  (edn/read-string (slurp path)))

(defn- write-deps-edn! [path data]
  ;; *print-meta* preserves metadata like ^:antq/exclude that deps.edn uses
  ;; for dep-bump tooling. Formatting changes vs. the hand-authored file,
  ;; but the content is equivalent and this file is restored from backup
  ;; after each lever runs.
  (binding [*print-meta* true]
    (spit path (with-out-str (pprint/pprint data)))))

(defn- apply-deps-patch! [deps-path {:keys [remove-deps remove-alias-deps]}]
  (when (or (seq remove-deps) (seq remove-alias-deps))
    (let [deps (read-deps-edn deps-path)
          deps' (cond-> deps
                  (seq remove-deps)
                  (update :deps #(apply dissoc % remove-deps))

                  (seq remove-alias-deps)
                  (update :aliases
                          (fn [aliases]
                            (reduce-kv
                             (fn [m alias-kw syms]
                               (update-in m [alias-kw :extra-deps]
                                          (fn [d] (apply dissoc d syms))))
                             aliases
                             remove-alias-deps))))]
      (write-deps-edn! deps-path deps'))))

(defn- backup-deps! [deps-path backup-path]
  (fs/copy deps-path backup-path {:replace-existing true}))

(defn- restore-deps! [deps-path backup-path]
  (when (fs/exists? backup-path)
    (fs/copy backup-path deps-path {:replace-existing true})))

;; ---------------------------------------------------------------------------
;; Measurement primitives
;; ---------------------------------------------------------------------------

(defn- jcmd
  "Run `jcmd <pid> <args...>`. Returns stdout on success, nil otherwise."
  [pid & args]
  (let [{:keys [exit out]} (launch/sh! {:timeout-ms 120000} "jcmd" (str pid) args)]
    (when (zero? exit) out)))

(defn- parse-nmt-summary
  "Parse `jcmd <pid> VM.native_memory summary` output into a map of
   category-name → {:reserved-bytes :committed-bytes}.

   Sample section we match:
       -                      Class (reserved=1234KB, committed=567KB)
                              (classes #…)"
  [text]
  (when text
    (let [unit->bytes {"KB" 1024 "MB" (* 1024 1024) "GB" (* 1024 1024 1024)}
          parse-size (fn [n-str u] (when (and n-str u)
                                     (* (parse-long n-str) (get unit->bytes u 1))))
          re #"-\s+(\w[\w\s]*?)\s+\(reserved=(\d+)(KB|MB|GB), committed=(\d+)(KB|MB|GB)\)"]
      (into {}
            (for [[_ cat r-n r-u c-n c-u] (re-seq re text)]
              [(str/trim cat)
               {:reserved-bytes (parse-size r-n r-u)
                :committed-bytes (parse-size c-n c-u)}])))))

(defn- nmt-total
  "Parse the Total line: `Total: reserved=…, committed=…`."
  [text]
  (when text
    (when-let [[_ r-n r-u c-n c-u]
               (re-find #"Total:\s+reserved=(\d+)(KB|MB|GB),\s+committed=(\d+)(KB|MB|GB)"
                        text)]
      (let [unit->bytes {"KB" 1024 "MB" (* 1024 1024) "GB" (* 1024 1024 1024)}]
        {:reserved-bytes (* (parse-long r-n) (unit->bytes r-u))
         :committed-bytes (* (parse-long c-n) (unit->bytes c-u))}))))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  snapshot
  "Return a memory snapshot for a pid: :rss, :nmt-total, and per-category
   committed bytes for the categories we care about. Unknown/unavailable
   fields are nil."
  [pid]
  (let [nmt-text (jcmd pid "VM.native_memory" "summary")
        nmt (parse-nmt-summary nmt-text)
        total (nmt-total nmt-text)
        get-committed (fn [cat] (get-in nmt [cat :committed-bytes]))]
    {:rss-bytes (proc/rss-bytes pid)
     :nmt-total-committed (:committed-bytes total)
     :nmt-total-reserved (:reserved-bytes total)
     :java-heap (get-committed "Java Heap")
     :class (get-committed "Class")
     :code (get-committed "Code")
     :gc (get-committed "GC")
     :thread (get-committed "Thread")
     :compiler (get-committed "Compiler")
     :internal (get-committed "Internal")
     :symbol (get-committed "Symbol")
     :other (get-committed "Other")
     :metaspace (get-committed "Metaspace")}))

;; ---------------------------------------------------------------------------
;; Classpath measurement (cp-only levers)
;; ---------------------------------------------------------------------------

(defn- classpath-size-bytes
  "Run `clj -Spath` in project-dir under the given aliases and sum every
   non-directory entry's size. Excludes source directories (which are
   tiny and would confuse the delta)."
  [project-dir aliases]
  (let [alias-str (when (seq aliases)
                    (str "-A:" (str/join ":" (map (fn [a] (if (keyword? a)
                                                             (subs (str a) 1)
                                                             (str a)))
                                                   aliases))))
        cmd (cond-> ["clojure" "-Spath"]
              alias-str (conj alias-str))
        {:keys [exit out]} (launch/sh! {:timeout-ms 1800000 :dir project-dir} cmd)]
    (if-not (zero? exit)
      nil
      (->> (str/split (str/trim out) #":")
           (map (fn [p]
                  (try
                    (when (and (fs/exists? p) (fs/regular-file? p))
                      (fs/size p))
                    (catch Exception _ nil))))
           (keep identity)
           (reduce + 0)))))

;; ---------------------------------------------------------------------------
;; Lever execution
;; ---------------------------------------------------------------------------

(defn- resolve-opts
  "Translate a lever into nido session:up opts. Merges NMT-summary into
   :jvm-extra-opts by default so every boot-measurable lever produces
   NMT data."
  [session-edn-defaults {:keys [aliases extra-opts heap-max]}]
  (cond-> {}
    aliases      (assoc :jvm-aliases aliases)
    heap-max     (assoc :jvm-heap-max heap-max)
    :always      (assoc :jvm-extra-opts
                        (vec (concat default-jvm-extra-opts
                                     (or extra-opts [])
                                     ;; Carry through any default extra-opts
                                     ;; declared in session.edn so our bench
                                     ;; doesn't silently drop project config.
                                     (or (get-in session-edn-defaults
                                                 [:jvm :extra-opts])
                                         []))))))

(defn- wait-for-repl-pid
  "After lifecycle/up! returns, the repl pid is in the registry. Pull it
   out once (up! already blocked on app start per B2)."
  [project-dir]
  (-> (state/read-registry) (get project-dir) :repl-pid))

(def ^:private default-settle-ms
  "Default time between successful up! return and the memory snapshot.
   5s is enough for the post-mount GC to settle in the common case; for
   slow-boot levers where background thread pools are still ramping up,
   pass a higher value via :settle-ms."
  5000)

(defn- settle-and-snapshot!
  "Sleep settle-ms to let JIT + background thread pools settle, then
   snapshot."
  [pid settle-ms]
  (Thread/sleep (long settle-ms))
  (snapshot pid))

(defn- refuse-inside-allocation!
  "Throw where a session's start made here would run on what is already admitted (`covered?`): it
   would take no lease of its own, so what it holds could not be told from what it runs inside."
  []
  (when (admission/covered? :session-start)
    (throw (ex-info "nido bench: a session is measured under a lease of its own, so run this outside every nido job — from your own terminal"
                    {:reason :inside-allocation}))))

(defn- run-boot!
  "Patch the deps for `lever`, boot the session with `opts` and snapshot it; the deps and the
   session are put back whatever happens."
  [{:keys [session-name worktree-dir settle-ms]
    :or {settle-ms default-settle-ms}} lever opts]
  (let [deps-path (str (fs/path worktree-dir "deps.edn"))
        backup-path (str (fs/path worktree-dir "deps.edn.bench-backup"))]
    (backup-deps! deps-path backup-path)
    (try
      (apply-deps-patch! deps-path (select-keys lever [:remove-deps :remove-alias-deps]))
      ;; Make sure no stale session is running.
      (try (lifecycle/down! session-name opts) (catch Exception _))
      (let [t-start (System/currentTimeMillis)
            _ (lifecycle/up! session-name opts)
            t-booted (System/currentTimeMillis)
            pid (wait-for-repl-pid (str (fs/path worktree-dir)))
            _ (when-not pid
                (throw (ex-info "no repl pid after boot"
                                {:lever (:name lever)})))
            snap (settle-and-snapshot! pid settle-ms)]
        (-> snap
            (assoc :lever (:name lever)
                   :phase :post-mount
                   :mode :boot
                   :boot-ms (- t-booted t-start)
                   :settle-ms settle-ms
                   :repl-pid pid)))
      (finally
        (try (lifecycle/down! session-name opts) (catch Exception _))
        (restore-deps! deps-path backup-path)))))

(defn- run-boot-lever!
  [{:keys [project-name session-name session-edn-defaults runtime-key] :as ctx} lever]
  (let [opts (cond-> (-> (resolve-opts session-edn-defaults lever)
                         (assoc :project project-name))
               runtime-key (assoc :runtime-key runtime-key))]
    ;; A boot is measured only on a runtime the session has to itself: with another session on it,
    ;; the down/up would leave and rejoin a JVM the lever never touched. Refused before any file is
    ;; patched; the down/up inside keep the hold.
    (lifecycle/with-runtime-to-itself :bench session-name opts (fn [_] (run-boot! ctx lever opts)))))

(defn- run-cp-lever!
  [{:keys [worktree-dir session-edn-defaults]} lever]
  (let [deps-path (str (fs/path worktree-dir "deps.edn"))
        backup-path (str (fs/path worktree-dir "deps.edn.bench-backup"))
        aliases (or (:aliases lever)
                    (get-in session-edn-defaults [:jvm :aliases]))]
    (backup-deps! deps-path backup-path)
    (try
      (apply-deps-patch! deps-path (select-keys lever [:remove-deps :remove-alias-deps]))
      {:lever (:name lever)
       :phase :classpath
       :mode :cp-only
       :classpath-bytes (classpath-size-bytes worktree-dir aliases)}
      (finally
        (restore-deps! deps-path backup-path)))))

;; ---------------------------------------------------------------------------
;; Worktree provisioning — ensure the bench worktree exists before we
;; start mutating files under it.
;; ---------------------------------------------------------------------------

(defn- ensure-worktree!
  [project-name session-name runtime-key]
  (let [[_ {:keys [directory]}] (or (find (config/read-projects) project-name)
                                    (throw (ex-info "unknown project"
                                                    {:project-name project-name})))
        wt-path (lifecycle/worktree-path project-name directory session-name)]
    (when-not (fs/exists? wt-path)
      (core/log-step (str "Creating bench worktree at " wt-path))
      ;; up! creates the worktree and starts the session. We immediately
      ;; bring it down so subsequent levers start from a clean slate.
      (lifecycle/up! session-name (cond-> {:project project-name}
                                    runtime-key (assoc :runtime-key runtime-key)))
      (try (lifecycle/down! session-name {:project project-name}) (catch Exception _)))
    wt-path))

;; ---------------------------------------------------------------------------
;; Orchestration + CSV output
;; ---------------------------------------------------------------------------

(defn- result-dir [project-name]
  (let [ts (str/replace (core/now-iso) #"[:.]" "-")]
    (str (fs/path (core/nido-home) "state" "bench" project-name ts))))

(def ^:private csv-columns
  [:lever :mode :rss-bytes :nmt-total-committed :java-heap :class :code :gc
   :thread :metaspace :classpath-bytes :boot-ms :settle-ms :repl-pid :error])

(defn- csv-header []
  (str (str/join "," (map name csv-columns)) "\n"))

(defn- csv-row [row]
  (str (str/join ","
                 (for [c csv-columns]
                   (let [v (get row c)]
                     (cond
                       (nil? v) ""
                       (keyword? v) (name v)
                       (string? v) (str "\"" (str/replace v "\"" "\"\"") "\"")
                       :else (str v)))))
       "\n"))

(defn- println-result [row]
  (let [fmt-mb #(if % (format "%.0f MB" (/ % 1024.0 1024.0)) "—")]
    (println
     (format "  %-28s %-9s rss=%-9s heap=%-9s class=%-9s code=%-9s cp=%-9s boot=%ss"
             (name (:lever row))
             (name (or (:mode row) "?"))
             (fmt-mb (:rss-bytes row))
             (fmt-mb (:java-heap row))
             (fmt-mb (:class row))
             (fmt-mb (:code row))
             (fmt-mb (:classpath-bytes row))
             (if (:boot-ms row) (format "%.1f" (/ (:boot-ms row) 1000.0)) "—")))))

(defn ^{:malli/schema [:=> [:cat :project/id [:* :any]] :any]}
  run-all!
  "Run all levers for a project and write a CSV with per-lever memory
   facts. Single positional arg: project-name. Options:
     :session-name  session name to use (default \"perf-bench\")
     :levers        vector of lever names to run (default: all)
     :settle-ms     ms to wait after up! before snapshot (default 5000).
                    Raise this when testing slow-boot levers — the snapshot
                    then reflects steady-state rather than still-ramping-up
                    background thread pools.
     :runtime-key   the key every start of the session comes up under — the
                    workstream holding it, which only the caller can name;
                    absent, the session's own."
  [project-name & {:keys [session-name levers settle-ms runtime-key]
                   :or {session-name "perf-bench"
                        settle-ms default-settle-ms}}]
  (refuse-inside-allocation!)
  (let [session-edn (engine/load-session-edn project-name)
        defaults (:defaults session-edn)
        worktree-dir (ensure-worktree! project-name session-name runtime-key)
        ctx {:project-name project-name
             :session-name session-name
             :runtime-key runtime-key
             :worktree-dir worktree-dir
             :session-edn-defaults defaults
             :settle-ms settle-ms}
        chosen (cond->> default-levers
                 (seq levers) (filter #(contains? (set levers) (:name %))))
        out-dir (result-dir project-name)
        csv-path (str (fs/path out-dir "results.csv"))]
    (fs/create-dirs out-dir)
    (spit csv-path (csv-header))
    (println (str "Bench run: project=" project-name
                  " session=" session-name
                  " worktree=" worktree-dir))
    (println (str "Results: " csv-path))
    (println (str (count chosen) " lever(s) to run."))
    (println)
    (let [results
          (doall
           (for [lever chosen]
             (let [row (try
                         (if (:cp-only? lever)
                           (run-cp-lever! ctx lever)
                           (run-boot-lever! ctx lever))
                         (catch Exception e
                           {:lever (:name lever)
                            :mode :error
                            :error (ex-message e)}))]
               (spit csv-path (csv-row row) :append true)
               (println-result row)
               row)))]
      (println)
      (println (str "Wrote " (count results) " row(s) to " csv-path))
      {:csv csv-path :rows results})))

;; ---------------------------------------------------------------------------
;; The admission cost table
;; ---------------------------------------------------------------------------
;;
;; What `nido.platform.admission` admits each job kind against: the peak resident size of the
;; job's whole process tree, sampled across its run. One entry per kind, each carrying the
;; measurement it came from; the gate refuses a kind with none rather than guess.

(def ^:private sample-ms 250)

(defn- wrapper?
  "Whether process `p` is an admission wrapper (`admission/wrap-command`): it is the gate's, not
   the job's, and is never in a sample."
  [{:keys [argv]}]
  (boolean (some #{"tasks.nido-admission"} argv)))

(defn- ^:dynamic *in-a-job?*
  "Whether process `pid` runs in a :job Enclosure, as its cgroup's path names it: a Job started
   beneath the sample is an allocation of its own from its first process on, before its lease names
   the Enclosure. A process that has ended is in none."
  [pid]
  (let [path (try (String. (java.nio.file.Files/readAllBytes (java.nio.file.Path/of (str "/proc/" pid "/cgroup") (into-array String []))) "UTF-8")
                  (catch Exception _ ""))]
    (boolean (some #(= :job (enclosure/class-of %)) (str/split (str/trim path) #"/")))))

(defn- tree-rss
  "Resident bytes of the sample's own processes under the `roots` (each root included), from one
   /proc read: those whose innermost covering lease is the sample's own — `own?` picks its leases
   among the live ones. Never an admission wrapper, and never a subtree another lease's wrapper heads: a
   start nested in the job is that lease's to pay for, as the gate counts it — nor a Job's
   (`*in-a-job?*`), which is its own lease's. A container's
   reservation (a lease naming a :pool) covers no process, so the script it names stays counted. A host that gives no
   process table (macOS) is a reading not taken, never a sample of nothing: it throws."
  [roots own?]
  (let [ps       (or (:processes (host/read-host {:path "/"}))
                     (throw (ex-info "nido bench: this host gives no process table — a cost cannot be measured here"
                                     {:reading :processes})))
        children (group-by :ppid ps)
        by-pid   (into {} (map (juxt :pid identity)) ps)
        foreign  (into #{} (comp (remove own?) (remove :pool) (keep #(get-in % [:container :pid]))) (:leases (admission/status)))]
    (loop [todo (vec (filter by-pid roots)) seen #{} total 0]
      (if-let [p (peek todo)]
        (cond
          (or (seen p) (foreign p) (*in-a-job?* p)) (recur (pop todo) (conj seen p) total)
          :else (recur (into (pop todo) (map :pid (children p)))
                       (conj seen p)
                       (+ total (if (wrapper? (by-pid p)) 0 (or (:rss-bytes (by-pid p)) 0)))))
        total))))

(defn- sampling
  "Sample `(roots)` every `sample-ms` until `(done?)`; answer the peak of what `tree-rss` counts
   as the sample's own, its leases picked by `own?`."
  [roots own? done?]
  (loop [peak 0]
    (let [peak (max peak (tree-rss (roots) own?))]
      (if (done?)
        peak
        (do (Thread/sleep (long sample-ms)) (recur peak))))))

(def ^:private sample-timeout-ms
  "How long one sample may run before it is ended and reads as broken."
  (* 60 60 1000))

(defn- run-job-sampled!
  "Run `argv` in `dir` to its end as the Job `run` — a job port's runner, (fn [argv {:dir
   :timeout-ms :caps :on-start}]) — opens it, in a :job Enclosure of its own with `caps` over its
   class's [jobs-by-type], sampling that Enclosure's memory as it runs: its peak, where the driver
   keeps one, else the most its members held at a sample. Answers `{:peak-bytes :exit :ms}`; an
   exit outside `ok-exits` is a broken sample and throws, as does no runner bound."
  [run argv dir & {:keys [ok-exits caps] :or {ok-exits #{0}}}]
  (let [run   (or run
                  (throw (ex-info "nido bench: no job port is bound, so the sample cannot run as its Job" {:argv argv})))
        t0    (System/currentTimeMillis)
        enc   (promise)
        r     (future (run (mapv str argv) (cond-> {:dir (str dir) :timeout-ms sample-timeout-ms
                                                    :on-start #(deliver enc (:enclosure %))}
                                             caps (assoc :caps caps))))
        reading (fn [id] (let [u (:usage (try (enclosure/sample launch/call! id) (catch Throwable _ nil)))]
                           (max (or (get-in u [:mem-peak :value]) 0) (or (get-in u [:mem-bytes :value]) 0))))
        peak  (loop [peak 0]
                (let [id   (deref enc 100 nil)
                      peak (if id (max peak (reading id)) peak)]
                  (if (realized? r)
                    peak
                    (do (Thread/sleep (long sample-ms)) (recur peak)))))
        {:keys [exit err timed-out not-started message]} @r
        exit  (cond timed-out :timed-out not-started :not-started :else exit)]
    (when-not (ok-exits exit)
      (throw (ex-info (str (str/join " " (take 4 argv)) "… exited " exit ": " (str/trim (str (or message err))))
                      {:argv argv :exit exit})))
    {:peak-bytes peak :exit exit :ms (- (System/currentTimeMillis) t0)}))

(def ^:private agent-prompt
  (str "Read bb.edn and README.md in this directory with your tools, then reply with one line: "
       "how many tasks bb.edn defines. Do not edit anything."))

(defn- cost-benches
  "Each admitted kind's bench: a description, and a thunk that runs one sample and answers its
   peak. Every sample starts its job under a lease of the job's kind, as nido starts it, admitted
   like any start — a kind with no cost yet requests its allocation's cap. `nido-dir` is the checkout measured over — nido's own canvas is the largest model a
   fukan reading here takes, and its tree what an agent run works in."
  [nido-dir {:keys [session-project session-name]}]
  {:fukan
   {:bench (str "fukan check over nido's canvas (" nido-dir ")")
    :run   (fn []
             (let [{:keys [cmd src spec-dirs]} (design/design-of "nido" nido-dir)]
               ;; A fukan reading like any nido starts — a :fukan-check Job in its capped
               ;; Enclosure; check exits 1 when the code does not stand the declaration up — a
               ;; reading all the same.
               (run-job-sampled! design/*runner*
                                 (vec (concat cmd ["check" "--src" src "--spec-dirs" (str/join "," spec-dirs)]))
                                 nido-dir :ok-exits #{0 1} :caps design/fukan-caps)))}

   :agent-run
   {:bench (str "claude -p over nido's checkout, reading two files with its tools")
    :run   (fn []
             ;; An agent run like any nido starts: a Job of its own in its :job Enclosure.
             (run-job-sampled! (service-job/command-runner :agent-run)
                               ["claude" "-p" agent-prompt "--output-format" "json"
                                "--setting-sources" "user,project" "--dangerously-skip-permissions"]
                               nido-dir))}

   :session-start
   {:bench (str "nido:session:up of " session-project "/" session-name
                " (worktree, shared PG attach, repl JVM, app), to the end of its start")
    :run   (fn []
             (refuse-inside-allocation!)
             (let [opts {:project session-project}
                   wt   (ensure-worktree! session-project session-name nil)
                   _    (try (lifecycle/down! session-name opts) (catch Exception _))
                   self (.pid (java.lang.ProcessHandle/current))
                   kids (fn [] (into [] (map #(.pid ^java.lang.ProcessHandle %))
                                     (iterator-seq (.iterator (.children (java.lang.ProcessHandle/current))))))
                   ;; A session's services are detached — a :process service's launching shell
                   ;; exits at once, pg_ctl daemonizes a session-owned postmaster — and the registry
                   ;; names the repl only once every service is up. The pid file each one writes
                   ;; the moment it starts is what names it for the whole start.
                   sdir (state/instance-state-dir
                         (engine/runtime-instance-id (str wt) session-project session-name))
                   detached (fn [] (into [] (keep #(some-> (try (slurp (str %)) (catch Exception _ nil))
                                                           str/split-lines first str/trim parse-long))
                                         (concat (fs/glob sdir "*.pid")
                                                 (fs/glob sdir "pg-data/postmaster.pid"))))
                   done (promise)
                   t0   (System/currentTimeMillis)
                   ;; This process holds the start's own lease; the briefing's fukan reading is a
                   ;; Job under a lease of its own, which `tree-rss` leaves out.
                   own? #(and (= self (:holder %)) (= :session-start (:kind %)))
                   peak (future (sampling #(into (kids) (detached)) own? #(realized? done)))]
               (try
                 (lifecycle/up! session-name opts)
                 (deliver done true)
                 {:peak-bytes @peak :exit 0 :ms (- (System/currentTimeMillis) t0) :self self}
                 (finally
                   (deliver done true)
                   (try (lifecycle/down! session-name opts) (catch Exception _))))))}})

(defn- cost-table-file [nido-dir]
  (fs/file nido-dir "resources" "nido" "admission" "costs.edn"))

(defn- host-name []
  (or (some-> (try (slurp "/etc/hostname") (catch Exception _ nil)) str/trim not-empty)
      (System/getenv "HOSTNAME")
      (.getHostName (java.net.InetAddress/getLocalHost))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  measure-costs!
  "Measure each admitted job kind's peak — the peak resident size of its whole process tree,
   sampled across `:samples` runs (default 3) — and write the admission cost table, one entry per
   kind with the measurement it came from. `:kinds` picks (default: every kind); a kind not
   measured this run keeps the entry it had. Writes into the checkout at `:nido-dir` (default:
   the one this runs from). Answers the table written."
  [{:keys [kinds samples nido-dir session-project session-name]
    :or   {samples 3 session-project "brian" session-name "cost-bench"}}]
  (let [nido-dir (str (or nido-dir (core/nido-source-dir)))
        benches  (cost-benches nido-dir {:session-project session-project :session-name session-name})
        kinds    (or (seq (map keyword kinds)) (keys benches))
        file     (cost-table-file nido-dir)
        old      (when (fs/exists? file) (edn/read-string (slurp file)))
        measured (into {}
                       (for [k kinds
                             :let [{:keys [bench run]} (or (benches k)
                                                           (throw (ex-info (str "no bench for kind " k) {:kind k})))
                                   _     (println (str "measuring " (name k) " — " bench))
                                   runs  (vec (for [i (range samples)]
                                                (let [r (run)]
                                                  (println (format "  sample %d: peak %.2f GiB in %.1fs" (inc i)
                                                                   (/ (double (:peak-bytes r)) 1073741824)
                                                                   (/ (:ms r) 1000.0)))
                                                  r)))]]
                         [k {:kind       k
                             :peak-bytes (apply max (map :peak-bytes runs))
                             :measured   {:at      (str (java.time.Instant/now))
                                          :host    (host-name)
                                          :samples samples
                                          :bench   (str "bb nido:bench:costs — " bench
                                                        "; peaks " (str/join ", " (map :peak-bytes runs)))}}]))
        ;; Nothing is replaced unless every new entry is one the gate reads as measured: a table it
        ;; refuses would refuse every start of every kind.
        _        (when-let [bad (seq (remove admission/valid-cost? (vals measured)))]
                   (throw (ex-info (str "nido bench: not a measurement, nothing written: "
                                        (str/join ", " (map #(str (name (:kind %)) " " (:peak-bytes %)) bad)))
                                   {:entries (vec bad)})))
        table    (merge (into {} (map (juxt :kind identity)) (:costs old)) measured)
        out      {:costs (vec (sort-by :kind (vals table)))}]
    (fs/create-dirs (fs/parent file))
    (spit file (str ";; The admission cost table: each job kind's measured peak, written by\n"
                    ";; `bb nido:bench:costs`. Never edit a figure by hand — re-measure it.\n"
                    (with-out-str (pprint/pprint out))))
    (println (str "wrote " file))
    out))
