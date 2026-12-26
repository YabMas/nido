(ns nido.session.failure
  "Failed session starts, kept where a process other than the one that failed can
   find them.

   A start's exception is otherwise shown wherever it happened — a terminal, a TUI
   panel, a Run's one-line :error — and then lost, and a failed Run's teardown
   deletes the instance state directory whose logs explain it. A record snapshots
   that evidence at the moment of failure, under ~/.nido/failures/, which no
   session's destroy, teardown or reclaim touches.

   A record is immutable once kept. Whether it has been recovered is not a fact
   about the failure but about what was done since, and is derived from the
   ledger by whoever asks."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.state :as state]))

(def ^:private tail-bytes
  "How much of each log a record keeps. Enough for a stack trace and the lines
   that led to it; a shared cluster's pg.log runs to hundreds of thousands of
   lines, and the record is read whole by every poll."
  16000)

(def ^:private text-cap
  "The longest string a record keeps from an exception's data. `:output` of a
   failed psql or jj call can be the whole program output."
  4000)

(defn ^{:malli/schema [:=> [:cat] :Path]}
  failures-dir
  "Where kept failures live: ~/.nido/failures/. Outside state/, which is per
   instance and deleted with it."
  []
  (str (fs/path (core/nido-home) "failures")))

(defn- failure-path [id]
  (str (fs/path (failures-dir) (str id ".edn"))))

(def ^:private id-time
  (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmssSSS")
             java.time.ZoneOffset/UTC))

(defn- new-id
  "The id of a failure kept at `instant`: that instant to the millisecond, then a
   random suffix. Sorting ids sorts failures by when they failed, so a reader can
   order and page them by listing filenames, without reading a record."
  [^java.time.Instant instant]
  (str (.format id-time instant) "-" (subs (str (random-uuid)) 0 8)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :int]]}
  id-ms
  "The epoch millisecond a failure with this id was kept at — the same millisecond
   as its :at — or nil for an id that does not carry one."
  [id]
  (try
    (.toEpochMilli (java.time.Instant/from (.parse id-time (subs (str id) 0 18))))
    (catch Exception _ nil)))

(defn- capped [s]
  (if (> (count s) text-cap)
    (str (subs s 0 text-cap) "…[truncated]")
    s))

(defn- plain
  "`x` as data an EDN reader gets back unchanged: collections kept, scalars that
   print readably kept, anything else — a Path, a Process, a Throwable — as its
   string."
  [x]
  (cond
    (map? x)        (into {} (map (fn [[k v]] [(plain k) (plain v)])) x)
    (vector? x)     (mapv plain x)
    (sequential? x) (mapv plain x)
    (set? x)        (into #{} (map plain) x)
    (string? x)     (capped x)
    (or (nil? x) (boolean? x) (number? x) (keyword? x) (symbol? x)) x
    :else           (capped (str x))))

(defn- error-of
  "The exception chain, outermost first. The cause is where a wrapped failure
   says what actually went wrong — `Re-hydration failed` says only where."
  [^Throwable t]
  (->> (iterate #(.getCause ^Throwable %) t)
       (take-while some?)
       (take 8)
       (mapv (fn [^Throwable e]
               (cond-> {:class   (.getName (class e))
                        :message (or (ex-message e) "")}
                 (ex-data e) (assoc :data (plain (ex-data e))))))))

(defn- tail
  "The last `tail-bytes` of the file at `path` as text, or nil when it cannot be
   read. Seeks rather than slurping, because the logs worth reading are exactly
   the ones too big to slurp."
  [path]
  (try
    (when (and path (fs/regular-file? path))
      (with-open [f (java.io.RandomAccessFile. (str path) "r")]
        (let [len   (.length f)
              start (max 0 (- len tail-bytes))
              buf   (byte-array (- len start))]
          (.seek f start)
          (.readFully f buf)
          (String. buf "UTF-8"))))
    (catch Exception _ nil)))

(defn- log-paths
  "Every log that can explain the failure: the logs kept under each of `state-ids`, and any log a
   service named in the exception it threw — a shared cluster's pg.log lives outside the
   instance."
  [state-ids chain]
  (let [own   (for [id (distinct (remove nil? state-ids))
                    :let [dir (state/log-dir id)]
                    :when (fs/directory? dir)
                    f (fs/glob dir "*.log")]
                (str f))
        named (for [{:keys [data]} chain
                    k [:log-path :pg-log]
                    :let [p (get data k)]
                    :when (string? p)]
                p)]
    (distinct (concat own named))))

(defn ^{:malli/schema [:=> [:cat :map :any] [:maybe :map]]}
  record!
  "Keep one failed start and return the record, or nil when it could not be
   written.

   `attempt` is what the caller was doing: :verb, :session, :project,
   :instance-id, :log-ids — the state directories its services log under, the
   instance's alone where absent — :opts (what the start was given, as far as it
   is plain data), :worktree-existed? and :origin — whose behalf it ran on, which
   is kept as the caller states it and never read here.

   Never throws. A failure to keep the record must not replace the failure it
   records; it is reported on stderr and the caller rethrows its own exception."
  [attempt t]
  (try
    (let [chain  (error-of t)
          now    (java.time.Instant/now)
          id     (new-id now)
          record (merge (plain (select-keys attempt [:verb :session :project :instance-id
                                                     :opts :worktree-existed? :origin]))
                        {:id    id
                         :at    (str now)
                         :error chain
                         :logs  (into {}
                                      (keep (fn [p] (when-let [s (tail p)] [p s])))
                                      (log-paths (or (:log-ids attempt) [(:instance-id attempt)]) chain))})]
      ;; A path under the home is kept relative to it, so a failure adopt or split carries into
      ;; another home names that home's files (`clutch/home-refs`).
      (io/write-edn! (failure-path id) (clutch/home-refs (str (fs/parent (failures-dir))) record))
      record)
    (catch Throwable e
      (binding [*out* *err*]
        (println (str "[nido] could not keep the failed start of "
                      (:session attempt) " — " (ex-message e))))
      nil)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  failure
  "One kept failure by id, or nil. The files its start was given — a run's directory among its
   :opts — are kept relative to the home it was kept in and read under this one
   (`clutch/resolve-home-refs`), so a failure adopt or split carried here restores the session
   with them where they now are. One kept before that encoding has a value wholly a path under a
   home this clutch's records can have been carried from rebased whole."
  [id]
  (try (some->> (io/read-edn (failure-path id))
                (clutch/resolve-home-refs (str (fs/parent (failures-dir)))))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  ids
  "The id of every kept failure, oldest first, read from filenames alone. The
   records grow without bound and each carries its log tails, so a reader that
   needs a few of them lists these and reads only those."
  []
  (let [dir (failures-dir)]
    (if-not (fs/directory? dir)
      []
      (->> (fs/glob dir "*.edn")
           (map #(str (fs/strip-ext (fs/file-name %))))
           sort
           vec))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  failures
  "Every kept failure, oldest first. A record that no longer reads is skipped
   rather than failing the listing — one torn file must not blind recovery to
   every other failure. Reads every record: prefer `ids` where a few will do."
  []
  (vec (keep failure (ids))))

(defn- whole-word
  "`s` matched only where it stands alone, so a short session name does not
   rewrite every word it happens to be part of."
  [s]
  (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote s) "(?![\\w-])")))

(defn- session-names
  "Every name session `session` of `project` is known by, longest first: its own, its state
   directory's id, its part of a host or container name, its database identifier, and its
   container's."
  [{:keys [session project]}]
  (when (seq session)
    (->> (cond-> [session (csession/session-part session) (declared/session-id session)]
           (seq project) (into [(state/session-key project session)
                                (state/file-safe (state/session-key project session))
                                (csession/container-name (or (not-empty (System/getenv "NIDO_CLUTCH")) "legacy")
                                                         project session)]))
         distinct
         (sort-by (comp - count)))))

(defn- unnamed
  "`s` without what names one session of `failure`: each of `session-names` where it stands alone —
   its database identifier also before a suffix a declaration adds (`<id>_test`) — and its container
   in whichever clutch."
  [s {:keys [session project] :as failure}]
  (let [quoted #(java.util.regex.Pattern/quote %)
        s (if (and (seq session) (seq project))
            (str/replace s (re-pattern (str "(?<![\\w-])nido-[a-z0-9-]+-" (quoted project) "-"
                                            (quoted (csession/session-part session)) "(?![\\w-])"))
                         "<session>")
            s)
        s (reduce #(str/replace %1 (whole-word %2) "<session>") s (session-names failure))]
    (cond-> s
      (seq session) (str/replace (re-pattern (str "(?<![\\w-])" (quoted (declared/session-id session)) "(?=_)"))
                                 "<session>"))))

(defn- normalised
  "An error message with what names one particular session taken out: that
   session's names and instance, then paths, uuids, object and memory addresses, hashes and numbers.
   `earlier?` normalises it as earlier releases did: the session's own name and its instance alone,
   no address, and no hash longer than 40 digits."
  [s {:keys [session instance-id] :as failure} earlier?]
  (cond-> (str s)
    (seq instance-id)                (str/replace (whole-word instance-id) "<instance>")
    (not earlier?)                   (unnamed failure)
    (and earlier? (seq session))     (str/replace (whole-word session) "<session>")
    ;; an address: 0x3f2a1b9c, or what a JVM prints an object by, Foo@3f2a1b
    (not earlier?)                   (str/replace #"\b0x[0-9a-fA-F]+\b|(?<=\w)@[0-9a-f]{1,8}\b" "<address>")
    true (-> (str/replace #"(?:~|/)[^\s'\"`,;:()]*" "<path>")
             (str/replace #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" "<uuid>")
             (str/replace (if earlier? #"\b[0-9a-f]{7,40}\b" #"\b[0-9a-f]{7,64}\b") "<hex>")
             (str/replace #"\d+" "<n>")
             (str/replace #"\s+" " ")
             str/trim)))

(defn- cause-text
  "What a failure's cause is keyed by: the structural refusal in its chain, or its chain's
   messages with what names one session normalised away (`cause`), as earlier releases did where
   `earlier?`. A service that did not come up is keyed by the service and the line that says what went
   wrong (:unhealthy, `nido.session.declared/await-healthy!`), never by the end of its log its message
   quotes, which moves with every line printed after it."
  ([failure] (cause-text failure false))
  ([failure earlier?]
   (let [chain   (:error failure)
         refusal (some #(when (:refused (:data %)) (select-keys (:data %) [:refused :reason :field]))
                       chain)]
     (if refusal
       (pr-str (into (sorted-map) refusal))
       (->> chain
            (map (fn [{:keys [message data] c :class}]
                   (let [{:keys [service line]} (when-not earlier? (:unhealthy data))]
                     (str c ": " (normalised (if service (str service " is not healthy: " line) message) failure earlier?)))))
            (str/join " <- "))))))

(defn- sha1-hex [^String text]
  (apply str (map #(format "%02x" (bit-and % 0xff))
                  (.digest (java.security.MessageDigest/getInstance "SHA-1") (.getBytes (str text) "UTF-8")))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  cause
  "The key two failures share when their errors differ only in what names one
   session — its names, its container's, paths, ports, ids and counts. The project is not part of it:
   causes are the clutch's, so one cause failing sessions of two projects is one
   cause, recovered by one run and, when it is a defect in nido's source, phoned
   home once; the project is kept only where that run is filed.

   An error that says structurally what refused the start — `:refused` in its data, with
   its `:reason` and `:field` — is that identity and nothing else of the chain, so no
   message text, which a session's name can rewrite, splits one refusal into two causes.

   A short hash rather than the text, because it travels in a workstream ref.
   The text a person reads is the failure's own message."
  [failure]
  (str "cause-" (subs (sha1-hex (cause-text failure)) 0 12)))

(defn- earlier-causes
  "The keys earlier releases gave `failure`'s cause, which a recovery fired under one still carries
   in its payload: the hash of the text as they normalised it, and, from before causes became the
   clutch's, `<project>-` and the hash of the project with that text."
  [failure]
  (let [text (cause-text failure true)]
    #{(str "cause-" (subs (sha1-hex text) 0 12))
      (str (:project failure) "-" (subs (sha1-hex (str (:project failure) "|" text)) 0 12))}))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :map] :boolean]}
  of-cause?
  "Whether `failure` is of cause `c` — a key `cause` answers, or the key an earlier release gave
   it, which a recovery fired then carries. The one test a persisted cause is matched by, so a
   recovery fired before the key changed still finds the failures it was fired for."
  [c failure]
  (boolean (and c (or (= c (cause failure)) (contains? (earlier-causes failure) c)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:sequential :map]] [:maybe :string]]}
  current-cause
  "Cause `c` under the key `cause` answers now: `c` itself, or, for a key an earlier release gave,
   the key of the first of `failures` of it (`of-cause?`); `c` when none of them is."
  [c failures]
  (if-let [f (some #(when (of-cause? c %) %) failures)] (cause f) c))
