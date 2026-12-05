(ns nido.coordinator.control.release
  "The current clutch's release, for a surface: whether it is behind nido's main, and the person's
   update of it to main, started and read back.

   HIDES how the standing is derived (the release's recorded base against origin's main in the
   checkout the release came from, counted by jj), how stale a fetch may be before it is made again
   in the background, how an update is started so that the dashboard it restarts does not end it,
   and where the update runs' output is kept.

   Every jj call reads the checkout with --ignore-working-copy: the checkout is a person's, and a
   reading of it must never snapshot what they are editing."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.core.release :as release]
            [nido.platform.clutch :as clutch]
            [nido.platform.jj :as jj]
            [nido.platform.kept-run :as kept-run]))

(def ^:private fresh-ms
  "How long a successful fetch of origin keeps a reading fresh, and how long after one was started
   no other is."
  (* 10 60 1000))

(def ^:private kept
  "How many update outputs the home keeps."
  10)

(defn- updates-dir [] (str (fs/path (:home (release/paths)) "updates")))

(defn- fetch-record-path [] (str (fs/path (updates-dir) "fetch.edn")))

(defn- fetch-record
  "What this home recorded of the fetches it started in `source`: {:started ms :succeeded ms}."
  [source]
  (get (try (edn/read-string (slurp (fetch-record-path))) (catch Exception _ nil)) source))

(defn- note-fetch! [source k at]
  (locking fetch-record-path
    (let [all (try (edn/read-string (slurp (fetch-record-path))) (catch Exception _ nil))]
      (fs/create-dirs (updates-dir))
      (spit (fetch-record-path) (pr-str (assoc-in (or all {}) [source k] at))))))

(defn- jj-read
  "`args` run in `dir` without snapshotting its working copy: the trimmed output, or a throw naming
   why jj could not answer."
  [dir & args]
  (let [{:keys [exit out err]} (apply jj/jj! dir "--ignore-working-copy" args)]
    (if (zero? exit) out (throw (ex-info (if (str/blank? err) (str "jj exited " exit) err) {})))))

(defn- fetched-origin?
  "Whether an operation described by `description` is a fetch that fetched origin: jj describes
   one as `fetch from git remote(s) <remote>,<remote>…`."
  [description]
  (boolean (some-> (re-find #"^fetch from git remote\(s\) (\S+)" (str description))
                   second (str/split #",") set (contains? "origin"))))

(defn- op-log-fetched-at
  "When jj last recorded a fetch from origin that changed something in `source` — a fetch that
   changes nothing records no operation, and a fetch of another remote alone is none — or nil."
  [source]
  (try (some->> (jj-read source "op" "log" "--no-graph" "-n" "500" "-T"
                         "time.end().format(\"%s\") ++ \"\\t\" ++ description.first_line() ++ \"\\n\"")
                str/split-lines
                (keep #(let [[at description] (str/split % #"\t" 2)]
                         (when (fetched-origin? description) (some-> at str/trim parse-long))))
                first (* 1000))
       (catch Exception _ nil)))

(defn- fetch-in-background!
  "Start a fetch of origin in `source` unless one was started there within the bound, failed or
   not; answer at once."
  [source last-success]
  (let [now     (System/currentTimeMillis)
        started (max (or (:started (fetch-record source)) 0) (or last-success 0))]
    (when (> (- now started) fresh-ms)
      (note-fetch! source :started now)
      (future
        (try (let [{:keys [exit]} (jj/jj! source "--ignore-working-copy" "git" "fetch" "--remote" "origin")]
               (when (zero? exit) (note-fetch! source :succeeded (System/currentTimeMillis))))
             (catch Exception _ nil))))))

(defn- unreadable [part why & [rel]]
  (cond-> {:reading :unreadable :part part :why why} rel (assoc :release rel)))

(defn ^{:malli/schema [:=> [:cat] :ReleaseStanding]}
  standing
  "The current clutch's ReleaseStanding, read now from the release and its source checkout, and
   stored nowhere. Its parts are read in order — the release `current` names, the base it records,
   the checkout it records as its source, origin's main there — and at the first that cannot be
   read it answers {:reading :unreadable :part :why}, with :release once that was read: no count.
   Otherwise :behind is the number of commits of base..main@origin, counted by jj in that checkout,
   and :fresh says whether that checkout last fetched origin successfully within ten minutes, so 0
   means current only while :fresh. When no fetch of origin there was started within those ten
   minutes, whether or not it succeeded, it starts one in the background and answers without
   waiting for it."
  []
  (let [why  #(or (ex-message %) (str (class %)))
        step (fn [f] (try (f) (catch Exception e {::threw (why e)})))
        dir  (step #(release/current-release (release/paths)))]
    (cond
      (::threw dir) (unreadable :release (str "the release could not be read: " (::threw dir)))
      (nil? dir)    (unreadable :release "no release is installed: core/current names none")
      :else
      (let [rel  (str (fs/file-name dir))
            base (step #(release/release-base dir))]
        (cond
          (::threw base) (unreadable :base (str "the release's base could not be read: " (::threw base)) rel)
          (nil? base)    (unreadable :base "the release recorded no base — it was installed before releases recorded one" rel)
          :else
          (let [source (step #(release/release-source dir))]
            (cond
              (::threw source) (unreadable :source (str "the release's source could not be read: " (::threw source)) rel)
              (nil? source)    (unreadable :source "the release records no source checkout" rel)
              (not (jj/repo? source)) (unreadable :source (str "the release's source " source " is not a jj checkout") rel)
              :else
              (let [success (max (or (:succeeded (fetch-record source)) 0) (or (op-log-fetched-at source) 0))
                    success (when (pos? success) success)
                    _       (step #(fetch-in-background! source success))
                    main    (step #(jj-read source "log" "--no-graph" "-r" "main@origin" "-T" "commit_id"))]
                (cond
                  (::threw main)
                  (unreadable :main (str "origin's main could not be read in " source ": " (::threw main)) rel)

                  (str/blank? main)
                  (unreadable :main (str source " knows no main@origin") rel)

                  :else
                  (let [behind (step #(count (remove str/blank? (str/split-lines
                                                                 (jj-read source "log" "--no-graph" "-r" (str base "..main@origin")
                                                                          "-T" "commit_id ++ \"\\n\"")))))]
                    (if (::threw behind)
                      (unreadable :base (str "the base " base " the release records is not known to " source ": " (::threw behind)) rel)
                      {:reading :read :release rel :base base :source source :main main
                       :fetched-at success
                       :fresh (boolean (and success (<= (- (System/currentTimeMillis) success) fresh-ms)))
                       :behind behind})))))))))))

;; ── the update ───────────────────────────────────────────────────────────────

(defn- kept-updates
  "The home's kept update outputs, oldest first: their names sort by when each started."
  []
  (let [dir (updates-dir)]
    (if (fs/directory? dir)
      (vec (sort-by #(str (fs/file-name %)) (fs/glob dir "*.log")))
      [])))

(def ^:private upgraded-line #"^core upgraded: release (\S+) is live")
(def ^:private restored-line #"^core upgrade REFUSED — (.*) — restored (\S+)$")
(def ^:private unrestored-line #"^core upgrade FAILED — (.*) — previous (\S+) not restored$")
(def ^:private refused-line #"^update REFUSED · (.*)$")

(defn- read-outcome
  "An UpdateOutcome from kept-run's reading `o` of the kept update `log`."
  [log {:keys [lines exit running]}]
  (let [started? (some #(str/starts-with? % "update · upgrading from") lines)
        back?    (boolean (some #(str/starts-with? % "update · checkout put back") lines))
        find     (fn [re] (some #(re-find re %) lines))]
    (cond
      running {:outcome :running :log log}

      (nil? exit)
      {:outcome :unknown :log log :why "the update's process ended without recording its exit"}

      (not started?)
      {:outcome :refused :log log
       :why (or (second (find refused-line)) (str "the update exited " exit " before any upgrade started"))}

      :else
      (if-let [[_ rel] (find upgraded-line)]
        {:outcome :upgraded :log log :release rel}
        (if-let [[_ why prev] (find restored-line)]
          {:outcome :restored :log log :release prev :why why :checkout-back back?}
          (if-let [[_ why prev] (find unrestored-line)]
            {:outcome :unrestored :log log :release (when-not (= "none" prev) prev) :why why :checkout-back back?}
            {:outcome :unknown :log log
             :why (str "the update exited " exit " after its upgrade started without the upgrade's verdict")}))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :UpdateOutcome]]}
  last-update
  "How the newest kept update went, as an UpdateOutcome read through kept-run's outcome — its
   verdict from that file's lines alone, whether it still runs from the process kept-run recorded
   for it — or nil when none is kept."
  []
  (when-let [log (some-> (peek (kept-updates)) str)]
    (try (read-outcome log (kept-run/outcome log "update"))
         (catch Exception e
           {:outcome :unknown :log log :why (str "its output could not be read: " (or (ex-message e) (str (class e))))}))))

(defn ^{:malli/schema [:=> [:cat] [:or [:map {:closed true} [:log :string]] [:map {:closed true} [:refused :string]]]]}
  update!
  "Start bb nido:core:update for the current clutch as a kept run in its source checkout, its
   output kept with the newest ten under the home's updates/, and answer {:log <file>}; or
   {:refused <why>}, starting nothing, while an update kept there still runs. The run outlives the
   dashboard the upgrade restarts."
  []
  (if (= :running (:outcome (last-update)))
    {:refused "an update of this clutch is already running"}
    (try
      (let [dir    (updates-dir)
            stamp  (.format (.withZone (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss-SSSSSS'Z'")
                                       java.time.ZoneOffset/UTC)
                            (java.time.Instant/now))
            log    (str (fs/path dir (str stamp ".log")))
            source (or (some-> (release/current-release (release/paths)) release/release-source)
                       (throw (ex-info "the current release records no source checkout" {})))]
        (fs/create-dirs dir)
        (fs/create-file log)
        (doseq [old (drop-last kept (kept-updates))]
          (try (fs/delete-if-exists old) (catch Exception _ nil)))
        (kept-run/start! {:argv ["bb" "--config" (str source "/bb.edn") "nido:core:update"]
                          :dir source :log log :label "update" :env (clutch/child-env)})
        {:log log})
      (catch Exception e
        {:refused (str "the update could not be started: " (or (ex-message e) (str (class e))))}))))
