(ns nido.coordinator.reading.relation.recovery-test
  "The sessions whose failed start is held, as the relations keep them, against the recovery reading asked
   over every run, journal and release whole."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.core.domain :as d]
   [nido.test.relations :as r]))

(def ^:private failures ["f1" "f2" "f3" "f4"])
(def ^:private releases ["20261201-100000-aaaa" "20261202-100000-bbbb" "20261203-100000-aaaa"])

(defn- run [project id payload]
  [(str "work:" project "/" id)
   {:command :start-unit-of-work
    :unit-of-work {:id id :project project :goal "g" :trigger "session-recovery" :fired-at "2026-01-01T00:00:00Z" :payload payload}
    :spec {:executor :fake :instructions "i"}}])

(defn- record [w k rec] [k {:command :append-record :after (d/record-count (or (r/state w k) d/empty-state)) :record rec}])

(defn- a-session [f] (if (#{"f1" "f2"} f) "s1" "s2"))

(defn- a-command [rng w]
  (let [p (r/pick rng ["p" "q"]) f (r/pick rng failures) j (str "journal:" p "/recovery")
        id (r/pick rng ["r1" "r2" "n1"]) k (str "work:" p "/" id)
        a (str "journal:p/archive/old")
        phoned {:kind :session-phoned-home :failures [f] :release (r/pick rng releases) :defect {:id "d" :body "b"}}
        restored {:kind :session-restored :outcomes [{:failure f :outcome (r/pick rng [:restored :withdrawn :not-restored])}]}
        from {:holder "old" :seq 1 :ref {:adapter :session-recovery :id "c@f3" :failures "f4"}}]
    (case (int (r/pick rng (range 14)))
      0 [j {:command :open-journal :journal {:project p :name "recovery"}}]
      (1 2 3) (record w j (cond-> {:kind :start-failure :id f :failed-at "t" :project p :session (a-session f)}
                            (zero? (r/pick rng (range 5))) (assoc :origin {:source-type :session-failure})
                            (zero? (r/pick rng (range 6))) (dissoc :session)))
      (4 5) (run p id {:adapter (if (= "n1" id) :other "session-recovery") :id (str "c@" f "#1") :failures (str f ", f2")})
      (6 7) (record w k phoned)
      8 (record w k restored)
      9 (record w j {:kind :recovery-dismissed :recovery id :by :person})
      10 (record w j (merge {:kind :recovery-kept :key "k"}
                            (r/pick rng [{:settled [f]} {:held [(dissoc phoned :kind)]}])))
      (11 12) [d/release-stream {:command :record-running-release :release (r/pick rng releases)}]
      13 (if (r/state w a)
           (record w a (assoc (r/pick rng [phoned restored {:kind :closed :outcome :done :by :nido}]) :at "t" :from from))
           [a {:command :open-journal :journal {:project "p" :name "archive/old"}}]))))

(deftest a-start-is-held-while-the-readings-hold-it
  (let [held (atom 0)]
    (doseq [seed (range 1 9)]
      (r/call-in-world
       (fn [w]
         (r/a-walk w seed 120 a-command
                   (fn [i]
                     (swap! held + (count (r/rows w :held-start)))
                     (is (= [] (r/differences w [:held-start])) (str "seed " seed " at " i))))
         (is (= {} (r/undeclared w))))))
    (is (pos? @held) "some start was held at some step")))

(deftest a-held-start-is-said-on-the-workstreams-card
  (r/call-in-world
   (fn [w]
     (let [k "p/ws-a" j "journal:p/recovery"
           append! (fn [k rec] (apply r/commit! w (record w k rec)))
           held?   #(seq (r/rows w :ws-held-start {:ws k}))]
       (r/commit! w k (r/born "p" {:qa nil :landing :push-main})
                  {:command :open-unit :unit "u" :project "p" :goal "g"}
                  {:command :record-provision-outcome :unit "u" :attempt "p1" :want :up :outcome :failed
                   :session-name "s1" :detail {:message "pg would not start"}})
       (r/commit! w j {:command :open-journal :journal {:project "p" :name "recovery"}})
       (append! j {:kind :start-failure :id "f1" :failed-at "t" :project "p" :session "s1"})
       (is (not (held?)))
       (apply r/commit! w (run "p" "r1" {:adapter :session-recovery :id "c@f1"}))
       (append! "work:p/r1" {:kind :session-phoned-home :failures ["f1"] :release (releases 0) :defect {:id "d" :body "b"}})
       (is (not (held?)) "no release runs yet")
       (r/commit! w d/release-stream {:command :record-running-release :release (releases 2)})
       (is (held?) "another release of the same source runs")
       (is (= [] (r/differences w)))
       (testing "until other code runs"
         (r/commit! w d/release-stream {:command :record-running-release :release (releases 1)})
         (is (not (held?)))
         (is (= [] (r/differences w))))))))
