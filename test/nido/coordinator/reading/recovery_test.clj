(ns nido.coordinator.reading.recovery-test
  "Which failed session starts are settled, owed and held, over recovery runs built here as plain
   values: a start is held only over a failure still owed, named under the source the clutch runs."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.reading.recovery :as recovery]))

(def ^:private r1 "20261201-100000-aaaa1111")
(def ^:private r1-again "20261203-100000-aaaa1111")
(def ^:private r2 "20261202-100000-bbbb2222")

(defn- run
  "A recovery run of `failures` with `records`, as the clutch's runs are handed in."
  [id status failures & records]
  {:id id :project :p :status status :records (vec records)
   :run {:fired-at (str "2026-12-0" (count failures) "T00:00:00Z")
         :payload {:adapter "session-recovery" :cause "cause-x" :id (str "cause-x@" (first failures))
                   :failures (apply str (interpose "," failures))}}})

(defn- phoned [release & failures] {:kind :session-phoned-home :release release :failures (vec failures) :at "2026-12-05T00:00:00Z"})
(defn- restored [failure outcome] {:kind :session-restored :outcomes [{:failure failure :outcome outcome}] :at "2026-12-06T00:00:00Z"})
(defn- failure [id session] {:id id :project "p" :session session})

(defn- held-start?
  ([runs release] (held-start? runs release {}))
  ([runs release more]
   (recovery/held-start? {:failures   [(failure "F1" "s1") (failure "F2" "s2")]
                          :recoveries (recovery/recoveries (merge {:runs runs} more))
                          :release    release}
                         "p" "s1")))

(deftest a-start-is-held-while-its-failure-is-phoned-home-under-the-source-that-runs
  (let [runs [(run "a" :done ["F1"] (phoned r1 "F1"))]]
    (is (held-start? runs r1))
    (is (held-start? runs r1-again) "the same commit installed again")
    (is (not (held-start? runs r2)) "other code runs")
    (is (not (held-start? runs nil)) "no release is known to run")
    (is (not (held-start? [(run "a" :done ["F1"] (phoned r1 "F2"))] r1)) "another session's failure")
    (is (not (held-start? [(run "a" :done ["F1"] {:kind :session-diagnosis :verdict :nido-defect :failures ["F1"]})] r1))
        "a diagnosis hands nothing off")))

(deftest a-settled-failure-holds-no-start
  (doseq [[what settling more]
          [["restored by a later recovery" (run "b" :done ["F1" "F1"] (restored "F1" :restored)) {}]
           ["withdrawn" (run "b" :done ["F1" "F1"] (restored "F1" :withdrawn)) {}]
           ["named by a recovery that closed" (run "b" :done ["F1" "F1"] {:kind :closed :outcome :done}) {}]
           ["named by a recovery a person dismissed" (run "b" :done ["F1" "F1"]) {:dismissed {"b" {:at "2026-12-07T00:00:00Z"}}}]
           ["kept settled by a split" nil {:kept [{:settled ["F1"]}]}]]]
    (testing what
      (is (not (held-start? (cond-> [(run "a" :done ["F1"] (phoned r1 "F1"))] settling (conj settling)) r1 more)))))
  (testing "a recovery that did not settle it leaves the start held"
    (is (held-start? [(run "a" :done ["F1"] (phoned r1 "F1")) (run "b" :done ["F1" "F1"] (restored "F1" :not-restored))] r1))))

(deftest what-a-split-kept-held-holds-as-the-record-did
  (is (held-start? [] r1 {:kept [{:held [{:release r1 :failures ["F1"]}]}]})))

(deftest a-recoverys-own-start-is-never-owed
  (let [own {:id "F3" :project "p" :session "s3" :origin {:source-type :session-failure}}]
    (is (= ["F1"] (map :id (recovery/owed [(failure "F1" "s1") own] []))))))

(deftest a-recovery-says-how-it-ended
  (let [of (fn [r & [more]] (first (recovery/recoveries (merge {:runs [r] :cause-of identity} more))))]
    (is (nil? (:closed (of (run "a" :running ["F1"])))) "still running")
    (is (= :done (:outcome (:closed (of (run "a" :done ["F1"] (restored "F1" :restored)))))))
    (is (= :dropped (:outcome (:closed (of (run "a" :done ["F1"]))))))
    (is (= :awaiting-review (-> (run "a" :done ["F1"] {:kind :blocker}) of :runs first :state)))
    (is (= :dismissed (:outcome (:closed (of (run "a" :failed ["F1"]) {:dismissed {"a" {:at "x"}}})))))
    (is (= "cause-x" (:cause (of (run "a" :done ["F1"])))))
    (is (empty? (recovery/recoveries {:runs [(assoc-in (run "a" :done ["F1"]) [:run :payload :adapter] :other)]}))
        "a run of another trigger is no recovery")))
