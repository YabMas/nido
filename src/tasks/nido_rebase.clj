(ns tasks.nido-rebase
  "The verb the core's rebase Job runs, and the rebase figures printed.

   `step-cmd` brings one unit's working copy onto one commit through lane-rebase and reports the
   outcome to the core unchanged [rebase-step-reports-what-bring-onto-answered]. It starts no agent
   and runs no check of the project [rebase-step-runs-no-agent] [rebase-step-runs-no-check].
   `figures-cmd` prints `nido.coordinator.view.rebases/figures`."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.coordinator.lane.rebase :as lrebase]
            [nido.coordinator.view.rebases :as view]
            [nido.core.client :as core-client]
            [nido.core.provision :as provision]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.launch :as launch]
            [nido.platform.task-args :as task-args]))

(defn- occupancy
  "The core's answer to whether somebody is in the session at `q`: this step's own container is
   nobody to it, and a core that did not answer has not said that nobody is there."
  [q]
  (let [{:keys [seen refused] :as a} (core-client/runtime! :occupancy q)]
    (if seen a {:seen :unknown :why (or refused "the core did not answer")})))

(defn- step
  "The outcome of bringing `unit` of workstream `ws-id` onto `onto`."
  [{:keys [project ws-id unit onto]}]
  (let [u   (get-in (core-client/value! (core-client/state (core-client/ws-key project ws-id)) :state)
                    [:units unit])
        cwd (get-in u [:session :cwd])]
    (if-not cwd
      {:outcome :failed :onto onto :words (str "unit " unit " has no working copy recorded")}
      ;; the unit's own project, where its session home is, which may not be its workstream's
      (lrebase/bring-onto! (keyword (or (:project u) project))
                           {:session   {:name (provision/unit-session-name (assoc u :id unit)) :path cwd}
                            :base      (:base u)
                            :occupancy occupancy}
                           onto))))

(defn- missing! [& words]
  (binding [*out* *err*] (println (apply str words)))
  (System/exit 2))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  step-cmd
  "`:project <p> :ws-id <ws> :unit <u> :onto <commit>`: bring the unit's working copy onto the commit
   and print the outcome as the report the core reads from a command Job. Exits 0 whatever the
   outcome: the report says it."
  [& args]
  (let [[_ {:keys [project ws-id unit onto]}] (task-args/split-args args #{:project :ws-id :unit :onto})
        [project ws-id unit onto :as given]   (map #(some-> % (cond-> (keyword? %) name) str) [project ws-id unit onto])]
    (when (some str/blank? given)
      (missing! "nido:rebase:step needs :project, :ws-id, :unit and :onto"))
    (println (str "NIDO-REPORT "
                  (pr-str (try (step {:project project :ws-id ws-id :unit unit :onto onto})
                               (catch Exception e
                                 {:outcome :failed :onto onto :words (or (ex-message e) (str (class e)))})))))))

;; ── the figures ─────────────────────────────────────────────────────────────

(def ^:private day-ms 86400000)

(def ^:private figures-ms
  "The deadline of one reading of the figures: the log of a clutch, read from its start."
  600000)

(defn- figures
  "`view/figures`, read on a JVM of its own when this process is babashka, which cannot open the log.
   That JVM runs in nido's source, so it is told this process's clutch, never left to read one off
   where it runs [across-clutches-by-owner]."
  [project from to]
  (if-not (System/getProperty "babashka.version")
    (view/figures project from to)
    (let [form (pr-str `(do (require 'nido.coordinator.view.rebases)
                            (println (str "FIGURES " (pr-str (nido.coordinator.view.rebases/figures ~project ~from ~to))))
                            (shutdown-agents)))
          {:keys [exit out err]} (launch/sh! {:dir (str (core/nido-source-dir)) :env (clutch/child-env) :timeout-ms figures-ms}
                                             "clojure" "-J--enable-native-access=ALL-UNNAMED" "-M" "-e" form)
          line (some #(when (str/starts-with? % "FIGURES ") (subs % 8)) (str/split-lines (str out)))]
      (when-not (and (zero? exit) line)
        (throw (ex-info (str "the rebase figures could not be read: " (str/trim (str err))) {:exit exit})))
      (edn/read-string line))))

(defn- minutes [ms] (if ms (str (Math/round (/ ms 60000.0)) " min") "none"))

(defn- day [ms] (str (java.time.Instant/ofEpochMilli ms)))

(defn- figure-lines
  "Figures `f` as `figures-cmd` prints them."
  [{:keys [project from to since turns delay owed]}]
  (cond-> [(str project " · rebases onto a moved main · " (day from) " to " (day to))
           (str "conductor turns woken by a moved main alone: " (:moved-main-alone turns) " of " (:all turns))
           (str "delay from a main move to its rebase: median " (minutes (:median-ms delay))
                ", p90 " (minutes (:p90-ms delay)) ", over " (:rebases delay) " rebases")
           ;; the fraction and its percentage over the same rebases: every one owed [agent-share-printed-over-all-owed]
           (str "owed rebases an agent was needed for: " (:agent owed) " of " (:all owed) " owed"
                (when-let [s (:agent-share owed)] (str " (" (Math/round (* 100.0 s)) "%)")))
           (str "owed rebases: " (:all owed) " · rebased " (:rebased owed) " · failed " (:failed owed)
                " · overtaken by a newer main " (:overtaken owed) " · dropped " (:dropped owed) " · still owed " (:open owed))]
    (and since (> since from)) (conj (str "the core's records begin " (day since) ": nothing before it is counted"))
    (nil? since)               (conj "the core holds no record of this project")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  figures-cmd
  "`:project <p> [:days <n>] [:to <yyyy-mm-dd>] [:edn true]`: the project's rebase figures over the
   `:days` (7) up to the end of day `:to` (UTC), or up to now."
  [& args]
  (let [[_ {:keys [project days to] as-edn :edn}] (task-args/split-args args #{:project :to})]
    (when (str/blank? (str project)) (missing! "nido:rebase:figures needs :project"))
    (let [until (if to
                  (+ day-ms (* day-ms (.toEpochDay (java.time.LocalDate/parse to))))
                  (System/currentTimeMillis))
          f     (figures (keyword (str/replace project #"^:" "")) (- until (* day-ms (or days 7))) until)]
      (if as-edn (prn f) (run! println (figure-lines f))))))
