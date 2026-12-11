(ns tasks.nido-trend
  "Bb task entry points for reading how the review loops converge across runs, and releasing the
   improvement sweep's convergence hold.

   Conventions: kwargs are `:keyword value`."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.trend :as trend]
   [nido.platform.task-args :as task-args])
  (:import
   [java.time LocalDate]))

(defn- pct [x] (if x (format "%3.0f%%" (* 100 x)) "   -"))
(defn- num* [x] (if x (format "%5.1f" (double x)) "    -"))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  trend-cmd
  "bb nido:review:trend [:days <n>] — weekly convergence per loop, and whether the sweep's gate
   reads a regression today. Exits 1 on a regression."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        days     (or (some-> (:days opts) str parse-long) 56)
        today    (str (LocalDate/now))
        runs     (trend/read-recent! days)
        worse    (trend/regression runs today)]
    (println (format "%-9s %-10s %5s %7s %6s %6s %9s %7s"
                     "loop" "week of" "runs" "decided" "rounds" "min" "converged" "handed"))
    (doseq [[kind weeks] (trend/weekly runs)
            [w s] weeks]
      (println (format "%-9s %-10s %5d %7d %6s %6s %9s %7s"
                       (name kind) w (:runs s) (:decided s)
                       (num* (:median-rounds s)) (num* (:median-minutes s))
                       (pct (:converged s)) (pct (:handed s)))))
    (println)
    (if (seq worse)
      (do (println "Regressed — the last two weeks against the two before:")
          (doseq [r worse] (println "  " (trend/regression-line r)))
          (when-not (trend/released? :nido today)
            (println "\nThe improvement sweep holds while this stands. `bb nido:improvement:release :until <date> :note <why>` releases it."))
          (System/exit 1))
      (println "No regression across the last two weeks."))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  release-cmd
  "bb nido:improvement:release :until <YYYY-MM-DD> :note <why> [:project nido]"
  [& args]
  (let [[_ opts] (task-args/split-args args)
        project  (keyword (str (or (:project opts) "nido")))
        until    (some-> (:until opts) str)
        note     (some-> (:note opts) str)]
    (when-not (and until (re-matches #"\d{4}-\d{2}-\d{2}" until))
      (println "Missing :until <YYYY-MM-DD>") (System/exit 2))
    (when (str/blank? note) (println "Missing :note — say why the hold is released") (System/exit 2))
    (println "released through" until "—" (trend/release! project until note))))
