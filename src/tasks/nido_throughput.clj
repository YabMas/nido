(ns tasks.nido-throughput
  "`bb nido:throughput` — the host's throughput reading, a day at a time, for a person.

     bb nido:throughput                     yesterday
     bb nido:throughput :day 2026-12-03     that local calendar day
     bb nido:throughput :days 7             the seven days ending yesterday, one after another
     bb nido:throughput :day … :edn true    the reading as EDN

   Every figure is nido.metrology.throughput's; this prints it. A figure the records cannot give
   prints as unknown."
  (:require
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [nido.metrology.throughput :as throughput]
   [nido.platform.task-args :as task-args]))

(defn- fmt [x]
  (cond (= :unknown x) "unknown"
        (and (number? x) (not (integer? x))) (format "%.2f" (double x))
        :else (str x)))

(defn- q [m] (if (map? m) (str (fmt (:p50 m)) " / " (fmt (:p95 m))) "unknown"))

(defn- print-reading [{:keys [day zone by little little-by unadmitted service-oom-kills pressure]}]
  (println (str "── " day " (" zone ") ──"))
  (if (empty? by)
    (println "  no admissions logged")
    (do
      (println (format "  %-16s %-11s %8s %6s %8s %8s %8s %8s  %-17s %s"
                       "kind" "class" "admitted" "ended" "kill@cap" "kill-out" "running" "unknown"
                       "wait s p50/p95" "run s p50/p95"))
      (doseq [{:keys [kind class admitted ended killed-at-cap killed-outside-cap running unknown wait-s run-s]} by]
        (println (format "  %-16s %-11s %8d %6d %8d %8d %8d %8d  %-17s %s"
                         (name kind) (name class) admitted ended killed-at-cap killed-outside-cap
                         running unknown (q wait-s) (q run-s))))
      ))
  (when (seq little-by)
    (println "  Little's law per kind and class (allocations with a known span in the day):")
    (doseq [{:keys [kind class little]} little-by]
      (let [{:keys [allocations completed l lambda-per-hour w-s lambda-w]} little]
        (println (str "    " (name kind) " " (name class) ": " allocations " allocations, " completed
                      " completed: L " (fmt l) " · λ " (fmt lambda-per-hour) "/h · W " (fmt w-s)
                      " s · λW " (fmt lambda-w))))))
  (if (map? little)
    (let [{:keys [allocations completed l lambda-per-hour w-s lambda-w]} little]
      (println (str "  Little's law, every kind and class, over " allocations " allocations with a known span, "
                    completed " completed: L " (fmt l) " · λ " (fmt lambda-per-hour) "/h · W "
                    (fmt w-s) " s · λW " (fmt lambda-w))))
    (println "  Little's law: unknown — no allocation's span is known"))
  (println (str "  unadmitted: " (fmt (:jobs-slice unadmitted)) " Job container(s) outside an allocation"
                "; " (fmt (:started-by-services unadmitted)) " process(es) of a named kind started by nido's services outside one"
                (when-let [ks (not-empty (:started-by-services-kinds unadmitted))]
                  (str " (" (str/join ", " (for [[k n] ks] (str (name k) " " n))) ")"))
                " — " (:censuses unadmitted) " census(es) taken"
                (when-let [un (seq (filter #(= :unknown (:count %)) (:services unadmitted)))]
                  (str "; not known for " (str/join ", " (for [{:keys [clutch service censuses seen]} un]
                                                          (str clutch "'s " (name service)
                                                               (if (zero? censuses) " (no census)" (str " (looked at part of the day, " seen " seen)")))))))
                (when-let [us (seq (:jobs-slice-units unadmitted))]
                  (str "; Job unit(s) no admission names: " (str/join ", " (take 5 us))
                       (when (> (count us) 5) (str ", … " (- (count us) 5) " more; :edn true lists all"))))))
  (println (str "  OOM kills in nido's services: "
                (if (map? service-oom-kills)
                  (str/join ", " (for [[u n] service-oom-kills] (str u " " n)))
                  "unknown")))
  (let [p (fn [x] (if (map? x) (str (fmt (:pct x)) "% over " (fmt (:covered-h x)) " h") "unknown"))]
    (println (str "  pressure (some): memory " (p (:memory-some pressure)) " · cpu " (p (:cpu-some pressure))))))

(defn- yesterday [] (str (.minusDays (java.time.LocalDate/now) 1)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run-cmd
  "bb nido:throughput [:day yyyy-MM-dd | :days n] [:edn true] — the reading of a day, or of each of
   the n days ending yesterday."
  [& args]
  (let [[_ {:keys [day days edn]}] (task-args/split-args args #{:day})
        last-day (java.time.LocalDate/parse (str (or day (yesterday))))
        ds       (if days
                   (for [i (range (dec (long days)) -1 -1)] (str (.minusDays last-day i)))
                   [(str last-day)])]
    (doseq [d ds]
      (let [r (throughput/day d)]
        (if edn (pprint/pprint r) (print-reading r))))))
