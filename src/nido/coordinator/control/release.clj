(ns nido.coordinator.control.release
  "The current clutch's release, for a surface: whether it is behind what the clutch follows —
   nido's main on the mothership, the newest release tag on every other clutch
   (`runtime/release-target`) — and the person's update of it — the gated upgrade onto the release
   image built from that — started and read back; and how the upgrade onto a landing went.

   HIDES how the standing is derived (the commit the running release image was built from, which
   it names as NIDO_RELEASE, against what it follows in nido's main and release tags as the store on the control volume last fetched it
   from the URL the image carries — `nido.platform.runtime/origin-store`, never a checkout on the
   code volume, which a Job can write — counted by git), how stale a fetch may be before it is made
   again in the background, how an upgrade is started so that the dashboard it replaces does not
   end it — in the upgrader's own container, through the core — where the upgrades' output is
   kept (the home's core/upgrades/, one log and one exit file per upgrade, whoever started it), and
   how a run of the upgrade the landings owe is read for the landings it pays."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.clutch :as clutch]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]))

(def ^:private fresh-ms
  "How long a successful fetch of origin keeps a reading fresh, and how long after one was started
   no other is."
  (* 10 60 1000))

(def ^:private upgrade-ms
  "How long an upgrade that has written no exit reads as running: what the cli's follower waits."
  (* 90 60 1000))

(defn- running-release
  "The release this container's image is: the commit it was built from, as NIDO_RELEASE names it."
  []
  (not-empty (System/getenv "NIDO_RELEASE")))

(defn- upgrades-dir [] (str (fs/path (:core (release/paths)) "upgrades")))

(defn- store-read
  "`args` run by git in nido's origin store (`runtime/origin-store`): the trimmed output, or a
   throw naming why git could not answer."
  [& args]
  (let [{:keys [exit out err]} (launch/sh! {:timeout-ms 60000} "git" (str "--git-dir=" runtime/origin-store) args)]
    (if (zero? exit) (str/trim out) (throw (ex-info (if (str/blank? err) (str "git exited " exit) (str/trim err)) {})))))

(defn- fetch-in-background!
  "Start a fetch of nido's main into the origin store unless one was started within the bound,
   failed or not — `started` is when the last one was — and answer at once."
  [started]
  (when (> (- (System/currentTimeMillis) (or started 0)) fresh-ms)
    (future (try (runtime/fetch-origin! launch/call!) (catch Exception _ nil)))
    nil))

(defn- fresh?
  "Whether a fetch of origin that succeeded at `fetched-at` (nil when none is known) is fresh at `now`."
  [fetched-at now]
  (boolean (and fetched-at (<= (- now fetched-at) fresh-ms))))

(defn- unreadable [part why & [rel]]
  (cond-> {:reading :unreadable :part part :why why} rel (assoc :release rel)))

(defn ^{:malli/schema [:=> [:cat] :ReleaseStanding]}
  standing
  "The current clutch's ReleaseStanding, read now and stored nowhere. Its parts are read in order —
   the release this container's image is (NIDO_RELEASE), the commit it was built from as its base,
   what the clutch follows in the origin store on the control volume (`runtime/origin-store`, its
   source; `runtime/release-target`: nido's main on the mothership, the newest release tag
   elsewhere, never main there) — and at the first that cannot be read it answers {:reading
   :unreadable :part :why}, with :release once that was read: no count; a clutch following
   releases while origin holds none is unreadable at :main. Otherwise :target names the revision
   followed (`main@origin` or the tag) and :main its commit, :origin-main is nido's main whatever is
   followed, :behind is the number of commits of base..that commit, counted by git in that store,
   and :fresh says whether main was last fetched into it successfully within ten
   minutes, so 0 means current only while :fresh. When no fetch was started within those ten
   minutes, whether or not it succeeded, it starts one in the background and answers without
   waiting for it."
  []
  (let [why  #(or (ex-message %) (str (class %)))
        step (fn [f] (try (f) (catch Exception e {::threw (why e)})))
        rel  (running-release)]
    (cond
      (nil? rel) (unreadable :release "this container names no release: NIDO_RELEASE is unset — it runs no release image")
      :else
      (let [base (when-not (#{"unknown" "dev"} rel) (re-find #"^[0-9a-f]{7,40}" rel))]
        (cond
          (nil? base) (unreadable :base (str "release " rel " names no commit it was built from") rel)
          :else
          (let [source runtime/origin-store
                record (runtime/origin-fetched)
                success (:succeeded record)
                _      (step #(fetch-in-background! (max (or (:started record) 0) (or success 0))))
                origin-main (step #(store-read "rev-parse" "--verify" "-q" "refs/heads/main^{commit}"))
                tgt    (when-not (or (::threw origin-main) (str/blank? origin-main))
                         (step #(runtime/release-target launch/call! (runtime/follows-releases? (clutch/current)))))
                main   (:commit tgt)]
            (cond
              (::threw origin-main)
              (unreadable :main (str "nido's main could not be read in " source " (fetched from "
                                     (or (runtime/origin-url) "no URL this release carries") "): " (::threw origin-main)) rel)

              (str/blank? origin-main)
              (unreadable :main (str source " holds no main yet") rel)

              (::threw tgt)
              (unreadable :main (str "what the release follows could not be read in " source ": " (::threw tgt)) rel)

              (:refused tgt)
              (unreadable :main (:refused tgt) rel)

              :else
              (let [behind (step #(parse-long (store-read "rev-list" "--count" (str base ".." main))))]
                (if (::threw behind)
                  (unreadable :base (str "the base " base " the release records is not known to " source ": " (::threw behind)) rel)
                  {:reading :read :release rel :base base :source source :target (:target tgt) :main main
                   :origin-main origin-main
                   :fetched-at success
                   :fresh (fresh? success (System/currentTimeMillis))
                   :behind behind})))))))))

(defn ^{:malli/schema [:=> [:cat :ReleaseStanding :int] :ReleaseStanding]}
  standing-at
  "`standing`, read earlier, with whether it is fresh judged at `now` (epoch ms): what a surface shows
   of a standing it holds, so one read while the fetch was fresh does not stay current past the ten
   minutes."
  [{:keys [reading fetched-at] :as standing} now]
  (cond-> standing
    (= :read reading) (assoc :fresh (fresh? fetched-at now))))

;; ── the update ───────────────────────────────────────────────────────────────

(defn- upgrade-logs
  "The home's upgrade logs, the one written to last at the end: a landing's id (`land-…`) does not
   say when it started, as a person's does. A recovery's own log (`recover-…`,
   `runtime/recover-if-cut-off!`) is none of them: it gives the upgrade it puts back its verdict, in
   that upgrade's log. Nor is that of a making alone (`prep-…`, `runtime/start-landing!`), which moves
   nothing; one by hand goes on as its upgrade, in the same log. Nor is one that goes while they are
   looked through."
  []
  (let [dir (upgrades-dir)]
    (if (fs/directory? dir)
      (->> (fs/glob dir "*.log")
           (remove #(re-find #"^(recover|prep)-" (str (fs/file-name %))))
           (keep #(try [(.toMillis (fs/last-modified-time %)) (str (fs/file-name %)) %]
                       (catch java.nio.file.NoSuchFileException _ nil)))
           (sort-by (juxt first second))
           (mapv peek))
      [])))

(def ^:private untold-line #"^core upgrade UNKNOWN — (.*)$")
(def ^:private upgraded-line #"^core upgraded: release (\S+) is live")
(def ^:private refused-line #"^core upgrade REFUSED — (.*) — (?:nothing was stopped|this upgrade itself stopped nothing)$")
(def ^:private restored-line #"^core upgrade REFUSED — (.*) — restored (\S+)$")
(def ^:private unrestored-line #"^core upgrade FAILED — (.*) — previous (\S+) not restored$")
(def ^:private mixed-line #"^core upgrade MIXED — (.*) — the core stays on (\S+), .* are on (\S+) — repair")
(def ^:private moved-line #"^dashboard moved: release (\S+) is live on the dashboard alone · the core and the intake host still run (\S+)$")
(def ^:private move-refused-line #"^dashboard move REFUSED — (.*) — nothing was stopped$")
(def ^:private move-restored-line #"^dashboard move REFUSED — (.*) — restored (\S+)$")
(def ^:private move-unrestored-line #"^dashboard move FAILED — (.*) — previous (\S+) not restored$")

(defn ^{:malli/schema [:=> [:cat :string [:vector :string] [:maybe :int] :int] :UpdateOutcome]}
  read-outcome
  "The UpdateOutcome of the upgrade whose log `log` holds `lines`, its exit file `exit` (nil while
   none is written), last written `age-ms` ago: its verdict line, read once an exit is written;
   while none is, :running until the cli's follower would have given up on it. A dashboard-only
   upgrade — a Surface-only landing's, or `nido core:upgrade :only dashboard` — writes verdict lines
   of its own: moved reads :dashboard-moved, with the release the dashboard runs and the one the
   core still runs; its refusal, restore and failure read as an upgrade's do. One whose core served and whose others
   did not, over a store the previous core may not read, is :mixed. Pure."
  [log lines exit age-ms]
  (let [find (fn [re] (some #(re-find re %) lines))]
    (cond
      (and (nil? exit) (< age-ms upgrade-ms)) {:outcome :running :log log}
      (nil? exit) {:outcome :unknown :log log :why "the upgrade wrote no exit, and nothing has been written for 90 minutes"}
      :else
      (if-let [[_ rel] (find upgraded-line)]
        {:outcome :upgraded :log log :release rel}
        (if-let [[_ rel core] (find moved-line)]
          {:outcome :dashboard-moved :log log :release rel :core core}
         (if-let [[_ why rel others] (find mixed-line)]
          {:outcome :mixed :log log :release rel :others others :why why}
          (if-let [[_ why] (or (find refused-line) (find move-refused-line))]
            {:outcome :refused :log log :why why}
            (if-let [[_ why prev] (or (find restored-line) (find move-restored-line))]
              {:outcome :restored :log log :release prev :why why}
              (if-let [[_ why prev] (or (find unrestored-line) (find move-unrestored-line))]
                {:outcome :unrestored :log log :release (when-not (= "none" prev) prev) :why why}
                {:outcome :unknown :log log
                 ;; the asker's own line last: an upgrade that began after all says more
                 :why (or (second (find untold-line)) (str "the upgrade exited " exit " without a verdict line"))})))))))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :UpdateOutcome]]}
  last-update
  "How the newest upgrade of this clutch went — the dashboard's update or a person's
   `nido core:upgrade` — read from its log and exit file under the home's core/upgrades/, or nil
   when none is kept."
  []
  (let [at (volatile! (str (upgrades-dir)))]
    (try
      (when-let [log (some-> (peek (upgrade-logs)) str)]
        (vreset! at log)
        (let [ex (str/replace log #"\.log$" ".exit")]
          (read-outcome log (vec (str/split-lines (slurp log)))
                        (when (fs/exists? ex) (or (parse-long (str/trim (slurp ex))) -1))
                        (- (System/currentTimeMillis) (.toMillis (fs/last-modified-time log))))))
      (catch Exception e
        {:outcome :unknown :log @at :why (str "its output could not be read: " (or (ex-message e) (str (class e))))}))))

(defn ^{:malli/schema [:=> [:cat] [:or [:map {:closed true} [:log :string]] [:map {:closed true} [:refused :string]]]]}
  update!
  "Start the gated upgrade of the current clutch onto the release image built from what it follows
   — nido's main on the mothership, the newest release tag elsewhere — fetched by the upgrader into
   the origin store from the URL its image carries — in the upgrader's
   container, which outlives the dashboard it replaces, asked of the core where this process
   reaches no runtime; and answer {:log <file>}, where the upgrade writes, or {:refused <why>},
   starting nothing: while an upgrade runs, or where it could not be started. Every refusal but the
   first is kept as an upgrade's outcome of its own, so `last-update` says it."
  []
  (let [id   (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss-SSS") (java.time.LocalDateTime/now))
                  "-" (subs (str (random-uuid)) 0 6))
        log  (str (fs/path (upgrades-dir) (str id ".log")))
        ;; kept as this upgrade's own outcome, so the page that asked says why
        keep!   (fn [line]
                  (try (fs/create-dirs (upgrades-dir))
                       (spit log (str line "\n") :append true)
                       (spit (str (fs/path (upgrades-dir) (str id ".exit"))) "1")
                       (catch Exception _ nil)))
        refuse! (fn [why] (keep! (str "core upgrade REFUSED — " why " — nothing was stopped")) {:refused why})]
    (if (= :running (:outcome (last-update)))
      {:refused "an upgrade of this clutch is already running"}
      (try
        (let [arg {:id id}
              r   (if (container/delegated?)
                    (client/runtime! :upgrade arg)
                    (runtime/start-upgrade! launch/call! arg))]
          (cond
            (:started r) {:log log}
            ;; a core that never said may have started it all the same, or may yet: its log says so,
            ;; and nothing says here that nothing was stopped
            (:silent r) (if (fs/exists? log)
                          {:log log}
                          (let [why (get-in r [:unavailable :message])]
                            (keep! (str "core upgrade UNKNOWN — " why))
                            {:refused why}))
            :else
            (refuse! (str "the upgrade did not start: "
                          (or (:refused r) (get-in r [:unavailable :message]) (:message r) (pr-str r))))))
        (catch Exception e
          (refuse! (str "the update could not be started: " (or (ex-message e) (str (class e))))))))))

;; ── the upgrade a landing owes ───────────────────────────────────────────────

(defn- upgrade-went
  "How a run of the upgrade the landings owe went, from the file the core kept of it (`file`, named
   for when it started and the landing it was for), or nil while it runs: {:pays :dashboard-only?
   :log}, the commits its output says it pays and whether it moved the dashboard alone for them, with
   :words where it did not put the services onto them. One that started no container pays the landing
   its file names, for the services its file says, and its file is all it left."
  [file]
  (let [{:keys [started] :as answer} (edn/read-string (slurp (str file)))]
    (if-not started
      {:log   (str file)
       :pays  [(str/replace (str (fs/file-name file)) #"^\d+-|\.edn$" "")]
       :dashboard-only? (boolean (:dashboard-only answer))
       :words (str (if (= "landing-prepares" (str (fs/file-name (fs/parent file))))
                     "the board's data could not be prepared: it did not start: "
                     "the upgrade did not start: ")
                   (or (:refused answer) (:message answer) (get-in answer [:unavailable :message]) "nothing was answered"))}
      (when-not (runtime/verb-running? started)
        (let [dir      (runtime/verb-dir started)
              log      (str dir "/out")
              exit-f   (str dir "/exit")
              exit     (when (fs/exists? exit-f) (or (parse-long (str/trim (slurp exit-f))) -1))
              lines    (str/split-lines (slurp log))
              [_ alone pays] (some #(re-find #"^land · pays (the dashboard alone · )?(.+)$" %) lines)
              said     (->> lines (remove str/blank?) (map #(str/replace (str/trim %) #"^land · " "")))
              not-made (last (filter #(str/starts-with? % "core not upgraded") said))]
          (cond-> {:log log :dashboard-only? (some? alone) :pays (some-> pays (str/split #" "))}
            (or not-made (not= 0 exit))
            (assoc :words (or not-made
                              (when-not exit "the upgrade ended without saying how")
                              (last said)
                              (str "the upgrade exited " exit " and said nothing")))))))))

(defn- runs-landing?
  "Whether the services an upgrade was to move run a release holding the landing of `commit`, whoever
   put them there (`runtime/landing-served?`): the dashboard's, and unless `dashboard-only?` the
   core's, which the home says and this process's own image, the dashboard's, does not."
  [commit dashboard-only?]
  (boolean
   (when-let [core (:rev (edn/read-string (slurp (:release-file (release/paths)))))]
     (runtime/landing-served? launch/call! commit (boolean dashboard-only?) core))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map {:closed true} [:words :string] [:log :string]]]]}
  landing-upgrade
  "What did not complete of putting the clutch's services onto the landing of `commit`: the newest
   run of the upgrade that said it pays that commit, in the words that run printed, with where its
   output is kept. A run that could not make what the upgrade goes on from is one of them. Nil when
   one of those runs put the services there, when none has ended, when
   the services it was to move run the landing by now, and when none can be read."
  [commit]
  (try
    (let [went (->> ["landing-upgrades" "landing-prepares"]
                    (map #(fs/path (:core (release/paths)) %))
                    (filter fs/directory?)
                    (mapcat #(fs/glob % "*.edn"))
                    (sort-by #(or (some-> (re-find #"^\d+" (str (fs/file-name %))) parse-long) 0))
                    ;; one whose output was swept, or whose file is half written, says nothing
                    (keep #(try (upgrade-went %) (catch Exception _ nil)))
                    (filter (fn [{:keys [pays]}]
                              (some #(or (str/starts-with? % commit) (str/starts-with? commit %)) pays))))
          newest (last went)]
      (when (and newest (every? :words went)
                 (not (try (runs-landing? commit (:dashboard-only? newest)) (catch Exception _ false))))
        (select-keys newest [:words :log])))
    (catch Exception _ nil)))
