(ns tasks.nido-trend
  "Bb task entry point for reading how the review loops converge across runs.

   Conventions: kwargs are `:keyword value`."
  (:require
   [nido.coordinator.record.trend :as trend]
   [nido.platform.task-args :as task-args])
  (:import
   [java.time LocalDate]))

(defn- pct [x] (if x (format "%3.0f%%" (* 100 x)) "   -"))
(defn- num* [x] (if x (format "%5.1f" (double x)) "    -"))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  trend-cmd
  "bb nido:review:trend [:days <n>] — weekly convergence per loop, and whether the last two weeks
   regressed against the two before. Exits 1 on a regression."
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
          (System/exit 1))
      (println "No regression across the last two weeks."))))
