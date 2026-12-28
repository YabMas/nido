(ns tasks.nido-core
  "`bb nido:core:*` — the core's release and its containers.

     bb nido:core:upgrade            make origin's main the running release, or restore the last
     bb nido:core:status             which release runs, and whether it answers
     bb nido:core:install / start / stop / update
                                     refused: the clutch is containers on nido's runtime

   nido runs in its runtime alone: a clutch is containers (`nido.platform.runtime`), brought up by
   `bb nido:runtime:up`, and a release is an image, `nido:<commit>`, which an upgrade moves the
   clutch onto (`tasks.nido-container/follow-upgrade`). No host service manager runs any part of it."
  (:refer-clojure :exclude [update])
  (:require [clojure.edn :as edn]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.core.api :as api]
            [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.enclosure.container :as container]
            [nido.platform.launch :as launch]
            [nido.platform.runtime :as runtime]
            [nido.platform.vcs-guard :as vcs-guard]
            [tasks.nido-container :as nido-container]))

(defn- exit! [code] (System/exit code))

(defn- line!
  "Print `s` as one physical line — every line break in it, as an error from a child's stderr
   carries, folded to ` ⏎ ` — and flush: a verdict is read from kept output line by line, so a
   reason that broke its line would lose it."
  [s]
  (println (str/replace (str s) #"[ \t]*(?:\r\n|\r|\n)[ \t]*" " ⏎ "))
  (flush))

(defn- runtime-only!
  "Refuse verb `verb`, which a host's service manager once ran: the clutch is containers on nido's
   runtime, brought up by `bb nido:runtime:up` and moved onto another release by
   `bb nido:core:upgrade` there."
  [verb]
  (line! (str verb " REFUSED · nido runs in its runtime, where the clutch is containers: "
              "bb nido:runtime:up brings it up (and down with bb nido:runtime:down), "
              "bb nido:core:upgrade in the runtime moves it onto another release"))
  (exit! 1))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} install [& _] (runtime-only! "nido:core:install"))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} start [& _] (runtime-only! "nido:core:start"))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} stop [& _] (runtime-only! "nido:core:stop"))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} update [& _] (runtime-only! "nido:core:update"))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} upgrade
  "One gated upgrade of the clutch this process runs in onto the release image built from a clean
   export of what the clutch follows — nido's main on the mothership, the newest release tag on every
   other clutch, never main there — fetched with its release tags from the URL the release carries
   into the origin store on the control volume, never a checkout (`:commit <c>`: that commit, where
   main holds it), or onto `:image sha256:<id>`, one built already, by its content id (a tag is
   refused). It runs in an upgrade container of its own (`nido.platform.runtime/upgrade!`): the new
   core is kept only once it serves, then intake and the dashboard are replaced and kept only once
   they serve, then the cli, and on any failure before the verdict every container is put back; the
   gates are never an upgrade's. This verb prints what the upgrade says up
   to its verdict line — `core upgraded…`, `core upgrade REFUSED — <why> — restored <previous>` or
   `core upgrade FAILED — <why> …` — and exits 1 for the latter two. With `:only dashboard` the
   dashboard alone moves onto the release (`nido.platform.runtime/upgrade-dashboard!`): the core,
   intake and the cli keep running, the dashboard is kept only once it serves and put back
   otherwise, and the verdict reads `dashboard moved…`, `dashboard move REFUSED…` or `dashboard move
   FAILED…`. What the release's readings go on from is made first, beside the services, in a container of
   the new release's image (`tasks.nido-container/upgrade-run`), and where it could not be made the
   upgrade is REFUSED, the current release running on; `:without-data true` goes on without it.
   Outside the runtime it refuses: nothing there runs a clutch."
  [& args]
  (when-not (container/runtime?) (runtime-only! "nido:core:upgrade"))
  (let [o (into {} (map (fn [[k v]] [(keyword (subs (str k) 1)) v]))
                (partition 2 (drop-while #(not (str/starts-with? (str %) ":")) args)))
        only (some-> (:only o) str)
        _    (when (and only (not= "dashboard" only))
               (line! (str "core upgrade REFUSED — :only names the dashboard alone, not " only " — nothing was stopped"))
               (exit! 1))
        without? (= "true" (str (:without-data o)))
        _    (when (and without? (not only))
               (line! "Upgrading without the board's data: the board shows no rows for some minutes, until the new release has made them."))
        code (try (nido-container/follow-upgrade (cond-> (select-keys o [:image :commit])
                                                   only (assoc :only :dashboard)
                                                   without? (assoc :without-data true)))
                  (catch Exception e
                    (line! (str (if only "dashboard move" "core upgrade") " FAILED — the upgrade failed: " (or (ex-message e) (str (class e)))))
                    1))]
    (when (pos? code) (exit! code))))

(defn- read-model-answers?
  "Whether the core's read socket answers with the position it holds."
  []
  (try (int? (:position (api/answer-of (:read-socket (release/paths)))))
       (catch Exception _ false)))

(def ^:private listing-ms
  "How long the core has to list the clutch's containers: this is what a person runs when a core is
   stuck, one that takes the question and answers nothing included."
  15000)

(defn- role-releases!
  "Print the release each of the clutch's core, intake and dashboard containers runs (its
   nido.release label, as the core lists the clutch's containers — `nido.platform.runtime/containers`,
   asked on core.sock, since the cli reaches no runtime), saying so plainly when the dashboard runs
   another release than the core: a Surface-only landing moved it alone, and the next upgrade of
   the whole clutch puts every role on one release. A listing the core does not answer, or not within `listing-ms`, says so."
  []
  (let [ns (runtime/names (str (System/getenv "NIDO_CLUTCH")))
        r  (deref (future (try (client/runtime! :containers {}) (catch Exception e {:refused (ex-message e)})))
                  listing-ms
                  {:refused (str "the core did not answer within " (quot listing-ms 1000) "s")})
        by (into {} (map (juxt :name #(get-in % [:labels "nido.release"]))) (:containers r))
        [c i d] (map #(get by (get ns %)) [:core :intake :dashboard])]
    (if-not (:containers r)
      (println "roles:    " (str "unread — " (or (:refused r) (get-in r [:unavailable :message]) (pr-str r))))
      (do (println "core:     " (or c "none"))
          (println "intake:   " (or i "none"))
          (println "dashboard:" (or d "none")
                   (if (= c d)
                     "(the core's release)"
                     (str "— NOT the core's release: a Surface-only landing moved the dashboard alone;"
                          " the next upgrade of the whole clutch puts every role on one release")))))))

(defn- gib [b] (format "%.1fG" (/ (double b) 1024 1024 1024)))

(defn- readings-line
  "What the readings' engine last said of itself (`<home>/core/derivation.edn`, written by
   `nido.core.derivation`), for the core whose release file reads `running` ({:mark}). Another core's
   word is told by the mark each core makes at its start and writes beside both: every core container
   numbers its processes alike. One that carries none is not said to be this core's."
  [home running]
  (let [f (fs/path home "core" "derivation.edn")
        {:keys [at state position lag caught-up-s step-ms commit-ms heap-after-collection-mb resident evicted
                store-bytes halts failure making? undeclared parses-not-kept followers-wrong] :as s}
        (try (when (fs/exists? f) (edn/read-string (slurp (str f)))) (catch Exception _ nil))
        times (fn [{:keys [p50-ms p99-ms]}] (if p99-ms (str p50-ms "/" p99-ms " ms") "none"))]
    (cond
      (nil? s)                      "never started here"
      (not (and (:mark s) (= (:mark s) (:mark running))))
      "not started since the core did"
      :else
      (str (name state) " at " (or position 0) ", " lag " behind"
           (when making? (str " · making the board's data, " (min 99 (quot (* 100 (or position 0)) (max 1 (+ (or position 0) (or lag 0))))) "% done"))
           (when caught-up-s (str " · caught up in " caught-up-s " s"))
           " · step " (times step-ms) " · commit " (times commit-ms) " (p50/p99)"
           " · heap " (or heap-after-collection-mb "?") " MB · " (or resident 0) " streams in memory, "
           (or evicted 0) " away · store " (gib (or store-bytes 0))
           (when halts (str " · halted " halts "x for memory"))
           (when undeclared (str " · entries read by relations not declared to: " (pr-str undeclared)))
           (when parses-not-kept (str " · " parses-not-kept " parsed entries not kept on disk, their file being locked"))
           (when followers-wrong
             (str " · rows a screen held were wrong and sent again " (:n followers-wrong) "x, last of "
                  (:rel followers-wrong) ": " (:why followers-wrong)))
           (when failure (str " · last failure " (:in-a-row failure) " in a row: " (:why failure)))
           " · said " (quot (- (System/currentTimeMillis) at) 1000) " s ago"))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]} status
  "Which release the core runs — and the release tag that release records, or that it records none, as
   the core said at its start — and whether it answers on its socket; whether the clutch's signer signs, or why
   nothing can be committed; and the release each of the core, intake
   and the dashboard runs, saying so when the dashboard runs another than the core (`role-releases!`); and what the
   readings' engine inside the core last said of itself. Outside the runtime it refuses: nothing
   there runs a clutch."
  [& _]
  (when-not (container/runtime?) (runtime-only! "nido:core:status"))
  (let [ps (release/paths)
        rel (try (edn/read-string (slurp (:release-file ps))) (catch Exception _ nil))]
    (println "current: " (or (System/getenv "NIDO_CONTAINER_IMAGE") "unknown") "(this container's release)")
    (println "running: " (or (:rev rel) "unknown") (when-let [pid (:pid rel)] (str "(pid " pid ")")))
    ;; what the core itself says it loaded: another container's process map is not read from here
    (when-let [line (:sqlite rel)] (println "sqlite:  " line))
    ;; the core's word again: this container's own release may be older, the cli kept through an upgrade
    (println "tag:     " (cond (:tag rel)           (:tag rel)
                               (contains? rel :tag) "none — the running release records no release tag"
                               :else                "unknown — the core has not said"))
    (println "serving: " (if (release/serving? ps 2000) "yes" "NO"))
    (println "reads:   " (if (read-model-answers?) "yes" "NO"))
    (println "readings:" (readings-line (:home ps) rel))
    (println "signer:  " (let [r (launch/call! [vcs-guard/sign-program "--check"] {:timeout-ms 30000})]
                           (str (when-not (= 0 (:exit r)) "NO — ")
                                (or (not-empty (str/trim (str (:out r)))) (:message r) "its signing program said nothing"))))
    (println "service: " (str "container " (:core (runtime/names (str (System/getenv "NIDO_CLUTCH"))))))
    (role-releases!)))
