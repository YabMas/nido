(ns nido.metrology.throughput-test
  "The throughput reading from records stated here — admission lines, unit lifecycle events and
   counter series — with every figure it gives checked against what those records say, and every
   figure they cannot give read :unknown."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.metrology.store :as store]
   [nido.metrology.throughput :as sut]
   [nido.platform.admission :as admission]))

(def ^:private reading @#'sut/reading)

(def ^:private s 1000)
(def ^:private h (* 3600 s))
(def ^:private from (* 1000 h))
(def ^:private to (+ from (* 24 h)))

(defn- scope [n] (str "nido-run-p:ws" n "-t-1-0123456789abcdef.scope"))

(defn- adm [id unit at & {:as more}]
  (merge {:id id :kind :agent-run :unit unit :at at :arrival (- at (* 10 s)) :nested? false} more))

(defn- life [unit appeared vanished]
  (cond-> [{:at appeared :unit unit :event :appeared}]
    vanished (conj {:at vanished :unit unit :event :vanished})))

(defn- counter [& tvs] (vec (for [[t v] (partition 2 tvs)] {:t t :v v})))

(def ^:private records
  (let [a (scope 1) b (scope 2) c (scope 3) d (scope 4) e (scope 5) f (scope 6) g (scope 7)]
    {:from from :to to :now (+ to (* 2 h))
     :admissions
     [(adm "a" a (+ from h))                                 ; ends cleanly after 1h
      (adm "b" b (+ from (* 2 h)))                           ; killed at its own cap
      (adm "c" c (+ from (* 3 h)))                           ; gone; its slice counted a kill meanwhile
      (adm "c2" c (+ from (* 3 h) s) :nested? true)          ; nested in c: never an allocation
      (adm "d" d (+ from (* 4 h)))                           ; never read by a pass
      (adm "e" e (+ from (* 5 h)) :kind :fukan)              ; shares its unit with e2
      (adm "e2" e (+ from (* 5 h) s) :kind :fukan)
      (adm "f" f (- to h))                                   ; still running when read
      (adm "y" g (- from h))]                                ; admitted the day before, ends in it
     :events
     (concat (life (scope 1) (+ from h 15000) (+ from (* 2 h)))
             (life (scope 2) (+ from (* 2 h) 15000) (+ from (* 3 h)))
             (life (scope 3) (+ from (* 3 h) 15000) (+ from (* 3 h) (* 30 s)))
             (life (scope 5) (+ from (* 5 h) 15000) (+ from (* 6 h)))
             (life (scope 6) (- to h -15000) nil)
             (life (scope 7) (- from h -15000) (+ from h))
             (life "nido-run-p:wsX-t-1-aaaaaaaaaaaaaaaa.scope" (+ from (* 8 h)) (+ from (* 9 h))))
     :series
     {[(scope 1) :unit/oom-kills nil]  (counter (+ from h 15000) 0 (+ from (* 2 h) -15000) 0)
      [(scope 1) :unit/oom-events nil] (counter (+ from h 15000) 0)
      [(scope 2) :unit/oom-kills nil]  (counter (+ from (* 2 h) 15000) 0 (+ from (* 3 h) -15000) 3)
      [(scope 2) :unit/oom-events nil] (counter (+ from (* 3 h) -15000) 1)
      [(scope 3) :unit/oom-kills nil]  (counter (+ from (* 3 h) 15000) 0)
      [(scope 5) :unit/oom-kills nil]  (counter (+ from (* 5 h) 15000) 0)
      [(scope 7) :unit/oom-kills nil]  (counter (- from h -15000) 0 (+ from h -15000) 0)
      ["nido-jobs.slice" :unit/oom-kills nil]
      (counter from 4 (+ from (* 3 h)) 4 (+ from (* 3 h) (* 20 s)) 5 to 5)
      ["nido-core.service" :unit/oom-kills nil] (counter from 0 (+ from (* 12 h)) 2 (- to s) 2)
      ["nido-b-core" :unit/oom-kills nil] (counter from 0 (+ from (* 12 h)) 1 (- to s) 1)
      ["nido-b-p-my-core" :unit/oom-kills nil] (counter from 0 (+ from (* 12 h)) 1 (- to s) 1)
      ["host" :host/psi-memory-some-us nil] (counter from 0 (+ from (* 10 h)) (* 360 1000000))
      ["host" :host/psi-cpu-some-us nil] (counter from 1000 (+ from (* 10 h)) 1000)}}))

(deftest each-allocation-is-told-ended-killed-running-or-unknown
  (let [r   (reading records)
        row (fn [kind] (first (filter #(= kind (:kind %)) (:by r))))
        ar  (row :agent-run)]
    (is (= {:admitted 6 :ended 1 :killed-at-cap 1 :killed-outside-cap 0 :running 1 :unknown 3}
           (select-keys ar [:admitted :ended :killed-at-cap :killed-outside-cap :running :unknown]))
        "a ended; b killed at its cap; f running; c (its slice killed meanwhile), c2 (nested) and d
         (never read) unknown — y was admitted the day before and is not this day's admission")
    (is (= :unknown (:class ar)) "a log line states no class before phase 2")
    (is (= {:admitted 2 :unknown 2} (select-keys (row :fukan) [:admitted :unknown]))
        "two admissions sharing one scope: neither scope's life is its own")
    (testing "wait from the log, run from admission to the scope's vanishing"
      (is (= 10.0 (get-in ar [:wait-s :p50])))
      (is (= 3 (get-in ar [:run-s :n])) "a, b and c have a seen end")
      (is (= 3600.0 (get-in ar [:run-s :p50]))))))

(deftest a-kill-outside-the-scopes-own-cap-is-told-apart
  (let [u (scope 9)
        r (reading {:from from :to to :now to
                    :admissions [(adm "k" u (+ from h))]
                    :events (life u (+ from h 15000) (+ from (* 2 h)))
                    :series {[u :unit/oom-kills nil] (counter (+ from (* 2 h) -15000) 1)
                             [u :unit/oom-events nil] (counter (+ from (* 2 h) -15000) 0)}})]
    (is (= 1 (:killed-outside-cap (first (:by r)))))))

(deftest littles-law-over-the-allocations-whose-span-is-known
  (let [{:keys [allocations completed l lambda-per-hour w-s lambda-w]} (:little (reading records))]
    (is (= 5 allocations) "a, b, c, y with a seen end and f running; the never-read and shared ones are not")
    (is (= 4 completed) "a, b, c and y ended inside the day")
    (is (< (Math/abs (- lambda-per-hour (/ 4 24.0))) 1e-9))
    (is (number? w-s))
    (is (number? l))
    (is (number? lambda-w) "L and λW both given, so a person can compare them")))

(deftest what-started-outside-admission-and-what-the-kernel-killed-in-services
  (let [r (reading (assoc records :clutches ["b"]))]
    (is (= ["nido-run-p:wsX-t-1-aaaaaaaaaaaaaaaa.scope"] (get-in r [:unadmitted :jobs-slice-units]))
        "a job scope that appeared in the day and no admission names")
    (is (= :unknown (get-in r [:unadmitted :started-by-services])) "no census was taken that day")
    (is (= :unknown (get-in r [:unadmitted :jobs-slice])))
    (is (= {"nido-core.service" 2 "nido-b-core" 1} (:service-oom-kills r))
        "a clutch's service container by its exact name, never a session whose name ends like one")
    (is (< (Math/abs (- 1.0 (get-in r [:pressure :memory-some :pct]))) 1e-9)
        "360 s stalled over the 10 h the series covers: 1%")
    (is (= 0.0 (get-in r [:pressure :cpu-some :pct])))))

(deftest the-census-counts-each-process-once-over-the-day
  (let [p1 {:pid 11 :command "claude -p x"}
        p2 {:pid 12 :command "python3 job"}
        r  (reading (assoc records :censuses
                           [{:at (+ from 1000) :jobs-slice [p2] :started-by-services [(assoc p1 :service :core :kind :agent-run)]}
                            {:at (+ from 61000) :jobs-slice [p2] :started-by-services [(assoc p1 :service :core :kind :agent-run)]}
                            {:at (+ from 121000) :jobs-slice [] :started-by-services []}]))]
    (is (= 1 (get-in r [:unadmitted :jobs-slice])) "one process seen in two censuses is one")
    (is (= 1 (get-in r [:unadmitted :started-by-services])))
    (is (= {:agent-run 1} (get-in r [:unadmitted :started-by-services-kinds])))
    (is (= 3 (get-in r [:unadmitted :censuses])))
    (testing "a later process reusing a pid for the same command is another process"
      (let [a  {:pid 11 :command "claude -p x" :started "Wed Dec 16 09:00:00 2026" :service :core :kind :agent-run}
            r2 (reading (assoc records :censuses
                               [{:at (+ from 1000) :jobs-slice [] :started-by-services [a]}
                                {:at (+ from 61000) :jobs-slice []
                                 :started-by-services [(assoc a :started "Wed Dec 16 09:01:00 2026")]}]))]
        (is (= 2 (get-in r2 [:unadmitted :started-by-services])))
        (is (= {:agent-run 2} (get-in r2 [:unadmitted :started-by-services-kinds])))))
    (testing "a process that execs another program or retitles itself between censuses is still one"
      (let [a  {:pid 11 :command "bash -c claude" :started "Wed Dec 16 09:00:00 2026" :service :core :kind :agent-run}
            j  {:pid 12 :command "sh job.sh" :started "Wed Dec 16 09:00:00 2026"}
            r3 (reading (assoc records :censuses
                               [{:at (+ from 1000) :jobs-slice [j] :started-by-services [a]}
                                {:at (+ from 61000) :jobs-slice [(assoc j :command "python3 job")]
                                 :started-by-services [(assoc a :command "claude -p x")]}]))]
        (is (= 1 (get-in r3 [:unadmitted :jobs-slice])))
        (is (= 1 (get-in r3 [:unadmitted :started-by-services])))
        (is (= {:agent-run 1} (get-in r3 [:unadmitted :started-by-services-kinds])))))))

(defn- census
  "A census taken in `service`'s container of clutch `c`, `m` minutes into the day."
  [c service m & procs]
  {:at (+ from (* m 60000)) :clutch c :host (str "nido-" c "-" (name service)) :services [service]
   :started-by-services (vec (for [pid procs] {:pid pid :started "Wed Dec 16 09:00:00 2026" :command "claude -p x"
                                               :service service :kind :agent-run}))})

(defn- unadmitted [censuses & [clutches]]
  (:unadmitted (reading (assoc records :censuses (vec censuses) :clutches (or clutches ["a"])))))

(defn- counts [u] (into {} (map (juxt (juxt :clutch :service) :count)) (:services u)))

(deftest each-service-is-counted-from-its-own-container-s-census
  (testing "joined: a pid in two containers is two processes, and one in two censuses is one"
    (let [u (unadmitted [(census "a" :core 0 11) (census "a" :intake 0 11) (census "a" :dashboard 0)
                         (census "a" :core 1 11) (census "a" :intake 1) (census "a" :dashboard 1)])]
      (is (= {["a" :core] 1 ["a" :intake] 1 ["a" :dashboard] 0} (counts u)))
      (is (= 2 (:started-by-services u)))))
  (testing "a service no census looked at is unknown, and so is the sum"
    (let [u (unadmitted [(assoc (census "a" :intake 0) :jobs-slice [{:enclosure "e1"}])])]
      (is (= {["a" :core] :unknown ["a" :intake] 0 ["a" :dashboard] :unknown} (counts u)))
      (is (= :unknown (:started-by-services u)))
      (is (= 1 (:jobs-slice u)))))
  (testing "one whose censuses stopped while others went on is unknown, what it saw kept"
    (let [u (unadmitted (concat (for [m (range 0 60)] (census "a" :intake m))
                                (for [m (range 0 60)] (census "a" :dashboard m))
                                (for [m (range 0 30)] (census "a" :core m 11))))
          core (first (filter #(= :core (:service %)) (:services u)))]
      (is (= {:count :unknown :seen 1 :censuses 30} (select-keys core [:count :seen :censuses])))
      (is (= 0 ((counts u) ["a" :intake])))
      (is (= :unknown (:started-by-services u)))))
  (testing "a restart's gap, shorter than ten minutes, leaves it known"
    (is (= 1 ((counts (unadmitted (concat (for [m (range 0 60)] (census "a" :intake m))
                                          (for [m (concat (range 0 20) (range 26 60))] (census "a" :core m 11)))))
              ["a" :core]))))
  (testing "a clutch the machine lists and nobody looked at is unknown, never left out"
    (let [u (unadmitted (for [s [:core :intake :dashboard]] (census "a" s 0)) ["a" "b"])]
      (is (= 0 ((counts u) ["a" :core])))
      (is (= :unknown ((counts u) ["b" :core])))
      (is (= :unknown (:started-by-services u)))))
  (testing "no census could list the Job containers"
    (is (= :unknown (:jobs-slice (unadmitted [(census "a" :core 0)]))))))

(deftest a-day-with-no-records-is-unknown-never-an-error
  (let [r (reading {:from from :to to :now to :admissions [] :events [] :series {}})]
    (is (= [] (:by r)))
    (is (= :unknown (:little r)))
    (is (= :unknown (:service-oom-kills r)))
    (is (= {:memory-some :unknown :cpu-some :unknown} (:pressure r)))))

(deftest a-day-is-read-from-the-store-and-the-log
  (let [d    (str (fs/create-temp-dir))
        unit (scope 1)
        day  "2026-12-01"
        [f]  (#'sut/day-bounds day)]
    (try
      (with-redefs [nido.platform.core/nido-home (constantly d)]
        (with-redefs-fn {#'admission/*log-root* (constantly (fs/file d "log"))}
          (fn []
            (let [root (str (fs/path d "metrology"))
                  t1   (+ f h)]
              (store/append! root {:kind :fast :at t1 :covered #{unit}
                                   :points [{:unit unit :metric :unit/oom-kills :t t1 :v 0}]})
              (store/append! root {:kind :fast :at (+ t1 h) :covered #{} :points []})
              (fs/create-dirs (fs/path d "log"))
              (spit (str (fs/path d "log" (str (* 86400000 (quot t1 86400000)) ".edn")))
                    (pr-str (adm "a" unit (- t1 s))) :append true)
              (let [r (sut/day day)]
                (is (= day (:day r)))
                (is (= 1 (:admitted (first (:by r)))))
                (is (= 1 (+ (:ended (first (:by r))) (:unknown (first (:by r)))))
                    "its end is seen; with no slice counter recorded it cannot be called ended"))))))
      (finally (fs/delete-tree d)))))

(deftest littles-law-per-kind-and-class
  ;; [throughput-is-a-separate-reading]: L, λ and W per kind and class, beside the day's whole,
  ;; over every allocation whose span falls in the day, whenever it was admitted.
  (let [r (reading records)]
    (is (seq (:little-by r)))
    (doseq [{:keys [kind class little]} (:little-by r)]
      (is (and (number? (:l little)) (number? (:lambda-per-hour little))) (str kind " " class)))
    (is (>= (:allocations (:little r)) (reduce + (map (comp :allocations :little) (:little-by r))))
        "an allocation is counted under one kind and class at most")))

(deftest an-allocation-admitted-the-day-before-is-read-under-its-kind
  (let [u (scope 7)
        r (reading {:from from :to to :now to
                    :admissions [(assoc (adm "y" u (- from h)) :kind :old-kind)]
                    :events (life u (- from h -15000) (+ from h))
                    :series {}})]
    (is (empty? (filter #(= :old-kind (:kind %)) (:by r))) "admitted the day before: no row of the day's admissions")
    (is (= [:old-kind] (map :kind (:little-by r))) "but its span in the day is read under its kind")))

(deftest a-containers-reservation-is-no-allocation
  ;; it is logged with the unit of the script that asked for it, which is another start's
  (let [u     (scope 1)
        base  {:from 0 :to 100000 :now 100000 :events (life u 1000 50000) :series {} :censuses []}
        own   (adm "a" u 1000)
        whole (#'sut/reading (assoc base :admissions [own]))]
    (is (= whole (#'sut/reading (assoc base :admissions [own (assoc (adm "c" u 2000) :kind :container :pool "containers")]))))))

(defn- hourly
  "Hour buckets of a counter: [start first last] each."
  [& bs]
  (vec (for [[t a b] bs] {:t t :min a :max b :sum b :count 2 :last b :first a :first-t t})))

(deftest a-day-read-from-hourly-figures-says-no-more-than-they-do
  (let [unit (scope 1) t1 (+ from h)
        of   (fn [slice]
               (-> (reading {:from from :to to :now (+ to h) :admissions [(adm "a" unit (+ t1 s))]
                             :events (life unit (+ t1 (* 2 s)) (+ t1 (* 60 s)))
                             :series {[unit :unit/oom-kills nil] (hourly [t1 0 0])
                                      ["nido-jobs.slice" :unit/oom-kills nil] slice}})
                   :by first (select-keys [:ended :unknown])))]
    (is (= {:ended 1 :unknown 0} (of (hourly [(- t1 h) 0 3] [t1 3 3] [(+ t1 h) 4 4]))))
    (is (= {:ended 0 :unknown 1} (of (hourly [(- t1 h) 0 3] [t1 3 4] [(+ t1 h) 4 4])))
        "a kill in the hour it ended in may have been its own"))
  (is (= {"nido-core.service" 2}
         (:service-oom-kills (reading {:from from :to to :now to :admissions [] :events []
                                       :series {["nido-core.service" :unit/oom-kills nil] (hourly [from 1 2] [(+ from h) 2 3])}})))
      "a kill within the day's first hour is counted"))

(deftest a-day-before-a-move-is-read-from-the-hours-that-came-with-the-store
  (let [d    (str (fs/create-temp-dir)) root (str (fs/path d "metrology")) unit "nido-core.service"
        now  (System/currentTimeMillis)
        day  (.minusDays (java.time.LocalDate/now) 2)
        [f]  (#'sut/day-bounds (str day))]
    (try
      (doseq [t (range f (+ f (* 30 h)) (* 10 60 s))]
        (store/append! root {:kind :fast :at t :covered #{unit}
                             :points [{:unit unit :metric :unit/oom-kills :t t :v (if (< t (+ f (* 5 h))) 0 1)}
                                      {:unit "host" :metric :host/psi-cpu-some-us :t t :v (* 1000 (- t f))}]})
        (store/downsample! root t))
      (doseq [x (store/left-by-a-move root)] (fs/delete (fs/path root x)))
      (with-redefs [nido.platform.core/nido-home (constantly d)]
        (with-redefs-fn {#'admission/*log-root* (constantly (fs/file d "log"))}
          #(let [r (sut/day (str day))]
             (is (= {unit 1} (:service-oom-kills r)))
             (is (= 23.0 (get-in r [:pressure :cpu-some :covered-h])) "saying how much of the day it covers")
             (is (< 99 (get-in r [:pressure :cpu-some :pct]) 101)))))
      (finally (fs/delete-tree d)))))
