(ns nido.coordinator.control.release
  "The current clutch's release, for a surface: whether it is behind what the clutch follows
   (`target` — origin's main on the mothership, the newest release tag elsewhere), and the person's
   update of it, started and read back; and how the upgrade onto a landing went.

   HIDES how the standing is derived (the release's recorded base against the target in the
   checkout the release came from, counted by jj), how stale a fetch may be before it is made again
   in the background, how an update is started so that the dashboard it restarts does not end it,
   where the update runs' output is kept, how a kept run of the upgrade the landings owe is read for
   the landings it pays, and how the services' releases are read to hold a landing.

   Every jj call reads the checkout with --ignore-working-copy: the checkout is a person's, and a
   reading of it must never snapshot what they are editing."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.core.release :as release]
            [nido.platform.clutch :as clutch]
            [nido.platform.jj :as jj]
            [nido.platform.kept-run :as kept-run]
            [nido.platform.launch :as launch]))

(def ^:private fresh-ms
  "How long a successful fetch of origin keeps a reading fresh, and how long after one was started
   no other is."
  (* 10 60 1000))

(def ^:private kept
  "How many update outputs the home keeps."
  10)

(defn- updates-dir [] (str (fs/path (:home (release/paths)) "updates")))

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
   not — `started` is when the last one that nido made (`jj/fetch-origin!`) or jj recorded was —
   and answer at once."
  [source started]
  (when (> (- (System/currentTimeMillis) (or started 0)) fresh-ms)
    (jj/fetch-origin! source {:ignore-working-copy? true :async? true})))

(def ^:private release-tag-re
  "A release tag's name, as bb nido:release cuts it: its date and its count within that day."
  #"^release/(\d{4}-\d{2}-\d{2})-(\d+)$")

(defn- release-tag-key
  "The order of release tag `tag`: by date, then n; nil for a name that is no release tag."
  [tag]
  (when-let [[_ date n] (re-matches release-tag-re (str tag))]
    [date (parse-long n)]))

(defn- origin-release-tags
  "The release tags checkout `dir` knows from origin, as it last fetched it."
  [dir]
  (->> (str/split-lines (jj-read dir "tag" "list" "--remote" "origin" "release/*"
                                 "-T" "if(remote == \"origin\", name ++ \"\\n\")"))
       (map str/trim)
       (filter release-tag-key)
       distinct))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  target
  "The revision the current clutch's release follows, read in checkout `dir` as it last fetched
   origin: `main@origin` for the mothership (and the legacy home); for every other clutch the
   newest release tag origin holds — the greatest `release/<yyyy-mm-dd>-<n>` by date, then n — or
   nil when it holds none. Never main for a clutch that is not the mothership
   [follows-main-or-releases]."
  [dir]
  (let [[tag c] (clutch/current)]
    (if (or (= :legacy tag) (and (= :clutch tag) (:mothership? c)))
      "main@origin"
      (some->> (seq (origin-release-tags dir)) (sort-by release-tag-key) last))))

(defn- origin-rev
  "The revset naming target `tgt` as origin holds it: `main@origin` as it is, and a release tag
   qualified by origin (`<tag>@origin`), so a local tag of the same name that points elsewhere is
   never what the target resolves to."
  [tgt]
  (if (= "main@origin" tgt) tgt (str tgt "@origin")))

(defn- origin-main
  "The commit of origin's main as checkout `dir` last fetched it, or nil when it cannot say."
  [dir]
  (try (not-empty (jj-read dir "log" "--no-graph" "-r" "main@origin" "-T" "commit_id"))
       (catch Exception _ nil)))

(defn- fresh?
  "Whether a fetch of origin that succeeded at `fetched-at` (nil when none is known) is fresh at `now`."
  [fetched-at now]
  (boolean (and fetched-at (<= (- now fetched-at) fresh-ms))))

(defn- unreadable [part why & [rel]]
  (cond-> {:reading :unreadable :part part :why why} rel (assoc :release rel)))

(defn ^{:malli/schema [:=> [:cat] :ReleaseStanding]}
  standing
  "The current clutch's ReleaseStanding, read now from the release and its source checkout, and
   stored nowhere. Its parts are read in order — the release `current` names, the base it records,
   the checkout it records as its source, the target there (`target`: origin's main, or the newest
   release tag) — and at the first that cannot be read it answers {:reading :unreadable :part
   :why}, with :release once that was read: no count; a clutch following releases while origin
   holds none is unreadable at :main. Otherwise :target names the revision followed and :main its
   commit, :origin-main is origin's main whatever is followed (nil when the checkout cannot say —
   no count rests on it), and :behind is the number of commits of base..that commit, counted by jj in that checkout,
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
              (let [record  (jj/origin-fetch source)
                    success (max (or (:succeeded record) 0) (or (op-log-fetched-at source) 0))
                    success (when (pos? success) success)
                    _       (step #(fetch-in-background! source (max (or (:started record) 0) (or success 0))))
                    tgt     (step #(target source))
                    main    (when (string? tgt)
                              (step #(jj-read source "log" "--no-graph" "-r" (origin-rev tgt) "-T" "commit_id")))]
                (cond
                  (::threw tgt)
                  (unreadable :main (str "what the release follows could not be read in " source ": " (::threw tgt)) rel)

                  (nil? tgt)
                  (unreadable :main (str source " knows no release tag from origin, and this clutch follows releases") rel)

                  (::threw main)
                  (unreadable :main (str tgt " could not be read in " source ": " (::threw main)) rel)

                  (str/blank? main)
                  (unreadable :main (str source " knows no " tgt) rel)

                  :else
                  (let [behind (step #(count (remove str/blank? (str/split-lines
                                                                 (jj-read source "log" "--no-graph" "-r" (str base ".." main)
                                                                          "-T" "commit_id ++ \"\\n\"")))))]
                    (if (::threw behind)
                      (unreadable :base (str "the base " base " the release records is not known to " source ": " (::threw behind)) rel)
                      {:reading :read :release rel :base base :source source :target tgt :main main
                       :origin-main (if (= "main@origin" tgt) main (origin-main source))
                       :fetched-at success
                       :fresh (fresh? success (System/currentTimeMillis))
                       :behind behind})))))))))))

(defn ^{:malli/schema [:=> [:cat :ReleaseStanding :int] :ReleaseStanding]}
  standing-at
  "`standing`, read earlier, with whether it is fresh judged at `now` (epoch ms): what a surface shows
   of a standing it holds, so one read while the fetch was fresh does not stay current past the ten
   minutes."
  [{:keys [reading fetched-at] :as standing} now]
  (cond-> standing
    (= :read reading) (assoc :fresh (fresh? fetched-at now))))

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
(def ^:private kept-line #"^core upgrade REFUSED — (.*) — (\S+) goes on$")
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
       :why (or (second (find refused-line)) (str "the update exited " exit " before any upgrade started"))
       ;; A refusal whose rebase could not be undone left the checkout changed; any other did not.
       :checkout-back (not (some #(str/starts-with? % "update · checkout NOT put back") lines))}

      :else
      (if-let [[_ rel] (find upgraded-line)]
        {:outcome :upgraded :log log :release rel}
        (if-let [[_ why prev] (find restored-line)]
          {:outcome :restored :log log :release prev :why why :checkout-back back?}
          (if-let [[_ why prev] (find unrestored-line)]
            {:outcome :unrestored :log log :release (when-not (= "none" prev) prev) :why why :checkout-back back?}
            (if-let [[_ why rel] (find kept-line)]
              {:outcome :kept :log log :release rel :why why :checkout-back back?}
              {:outcome :unknown :log log
               :why (str "the update exited " exit " after its upgrade started without the upgrade's verdict")})))))))

(def ^:private ^:dynamic *starting* false)

(defonce ^:private start-monitor (Object.))

(defn- with-start-lock
  "Run `f` holding the home's update-start lock — an OS file lock on updates/start.lock, released
   with its holder — so deciding that no update runs and starting one is one step, and no reader
   sees a kept update between its file's creation and the process start! records for it.
   Re-entrant within the thread that holds it."
  [f]
  (if *starting*
    (f)
    (let [lock (fs/path (updates-dir) "start.lock")]
      (fs/create-dirs (updates-dir))
      (locking start-monitor
        (with-open [ch (java.nio.channels.FileChannel/open
                        lock
                        ^"[Ljava.nio.file.OpenOption;"
                        (into-array java.nio.file.OpenOption
                                    [java.nio.file.StandardOpenOption/CREATE
                                     java.nio.file.StandardOpenOption/WRITE]))]
          (.lock ch)
          (binding [*starting* true] (f)))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :UpdateOutcome]]}
  last-update
  "How the newest kept update went, as an UpdateOutcome read through kept-run's outcome — its
   verdict from that file's lines alone, whether it still runs from the process kept-run recorded
   for it — or nil when none is kept."
  []
  (let [read (fn []
               (when-let [log (some-> (peek (kept-updates)) str)]
                 (try (read-outcome log (kept-run/outcome log "update"))
                      (catch Exception e
                        {:outcome :unknown :log log :why (str "its output could not be read: " (or (ex-message e) (str (class e))))}))))]
    ;; A start lock that cannot be taken refuses every start too, so reading without it is safe.
    (try (with-start-lock read)
         (catch java.io.IOException _ (read)))))

(defn ^{:malli/schema [:=> [:cat] [:or [:map {:closed true} [:log :string]] [:map {:closed true} [:refused :string]]]]}
  update!
  "Start bb nido:core:update for the current clutch as a kept run in its source checkout, its
   output kept with the newest ten under the home's updates/, and answer {:log <file>}; or
   {:refused <why>}, starting nothing, while an update kept there still runs. The run outlives the
   dashboard the upgrade restarts. Deciding that none runs and starting it are one step, under the
   home's update-start lock, so two requests at once start one update and refuse the other."
  []
  (try
   (with-start-lock
    #(if (= :running (:outcome (last-update)))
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
                          :dir source :log log :label "update" :env (clutch/child-env)
                          :enclosure (launch/operator-enclosure)})
        {:log log})
      (catch Exception e
        {:refused (str "the update could not be started: " (or (ex-message e) (str (class e))))}))))
   (catch Exception e
     {:refused (str "the update could not be started: " (or (ex-message e) (str (class e))))})))

;; ── the upgrade a landing owes ───────────────────────────────────────────────

(defn- upgrade-went
  "How the kept upgrade run whose output is `log` went, by its own lines, or nil while it runs:
   {:pays :dashboard-only? :log}, the commits it printed that it pays and whether it moved the
   dashboard alone for them, with :words where it did not put the services onto them."
  [log]
  (let [{:keys [lines exit running]} (kept-run/outcome log "upgrade")
        [_ alone pays] (some #(re-find #"^land · pays (the dashboard alone · )?(.+)$" %) lines)
        said     (->> lines
                      (remove #(or (str/blank? %) (re-matches #"upgrade exited · -?\d+" %)))
                      (map #(str/replace (str/trim %) #"^land · " "")))
        not-made (last (filter #(str/starts-with? % "core not upgraded") said))]
    (when-not running
      (cond-> {:log log :dashboard-only? (some? alone) :pays (some-> pays (str/split #" "))}
        (or not-made (not= 0 exit))
        (assoc :words (or not-made
                          (when-not exit "the upgrade ended without saying how")
                          (last said)))))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :keyword] fn?] [:map-of :keyword [:maybe :string]]]}
  services-at
  "The base each release `services`, of :core and :dashboard, run records, whoever put them there, where
   it holds the landing of `commit`: it is that commit or descends from it; nil where it does not, or
   records none. Read in the checkout `in` answers of the release's directory;
   throws where that is none or cannot say."
  [commit services in]
  (update-vals
   (select-keys {:core release/current-release :dashboard release/dashboard-release} services)
   (fn [release-of]
     (let [dir  (release-of (release/paths))
           base (some-> dir release/release-base)]
       (when base
         (when-not (str/blank? (jj-read (or (in dir) (throw (ex-info "the release records no checkout" {})))
                                        "log" "--no-graph" "-r" (str commit " & ::" base) "-T" "commit_id"))
           base))))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map {:closed true} [:words :string] [:log :string]]]]}
  landing-upgrade
  "What did not complete of putting the clutch's services onto the landing of `commit`: the newest
   kept upgrade run that printed that it pays that commit, in the words that run printed, with where
   its output is kept. A run that could not make what the upgrade goes on from is one of them. Nil
   when one of those runs put the services there, when none has ended, when the services it was to
   move run the landing by now, and when none can be read."
  [commit]
  (try
    (let [went (->> ["landing-upgrades" "landing-prepares"]
                    (map #(fs/path (:core (release/paths)) %))
                    (filter fs/directory?)
                    (mapcat #(fs/glob % "*.log"))
                    (sort-by #(or (some-> (re-find #"^\d+" (str (fs/file-name %))) parse-long) 0))
                    (keep #(upgrade-went (str %)))
                    (filter (fn [{:keys [pays]}] (some #(str/starts-with? % commit) pays))))
          newest (last went)]
      (when (and newest (every? :words went) (not (try (every? some? (vals (services-at commit (if (:dashboard-only? newest) [:dashboard] [:core :dashboard])
                                                                                   release/release-source)))
                                                             (catch Exception _ false))))
        (select-keys newest [:words :log])))
    (catch Exception _ nil)))
