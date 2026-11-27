(ns nido.coordinator.source.drain-test
  "source-drain trusts a counter's output in one place, appends a census only when the reading
   moved, and fires at most one thing per drain per poll: a census failure, or the start of the
   oldest plan whose rested-on slices stand as it asks, within the in-flight cap."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as sd]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.review.stages :as stages]
   [tasks.nido-review :as review]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private p :nido)

(def ^:private a-recipe
  {:steps ["s"] :ready-gates ["bb test"] :standing-orders [] :counter {:command "bb countdown"}})

(defn- counting [n] (fn [_dir _cmd] {:remaining n :groups []}))

(defn- with-recipe []
  (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})]
    (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
    d))

(defn- landed!
  "Slice `s` passing its review under its recipe version, then recorded landed — the record refuses
   a slice's landing before its review passed."
  [s]
  (with-redefs [stages/project+ws-from-cwd (fn [_] [p s])]
    (review/append-review-entry! "/wt" {:status :converged :findings []
                                        :design (stages/discover-design-record "/wt")}
                                 {:summary {:rounds 1 :fix-attempts 0} :target {:base "main" :base-rev "abc"}}))
  (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :done :note "landed"})))

(deftest a-counter-is-read-once-and-strictly
  (is (= {:remaining 3 :groups [{:group "quiz" :n 3}]}
         (sd/read-counter "{:remaining 3 :groups [{:group \"quiz\" :n 3}]}")))
  (is (= {:remaining 0 :groups []} (sd/read-counter "{:remaining 0}")))
  (is (= {:failed :unreadable} (sd/read-counter "{:remaining")))
  (is (= {:failed :invalid} (sd/read-counter "{:remaining -1}")))
  (is (= {:failed :invalid} (sd/read-counter "42"))))

(deftest a-counter-that-exits-non-zero-failed
  (is (= :counter-failed (:failed (sd/run-counter (str (fs/temp-dir)) "exit 3"))))
  (is (= {:remaining 2 :groups []}
         (sd/run-counter (str (fs/temp-dir)) "echo '{:remaining 2}'"))))

(deftest the-counter-run-is-the-current-recipes
  (with-tmp
    (fn [_]
      (let [d   (with-recipe)
            ran (atom nil)]
        (sd/take-census! p d (fn [_dir cmd] (reset! ran cmd) {:remaining 1 :groups []}))
        (is (= "bb countdown" @ran))))))

(deftest a-census-is-appended-only-when-it-moves
  (with-tmp
    (fn [_]
      (let [d (with-recipe)]
        (is (contains? (sd/take-census! p d (counting 4)) :census))
        (is (contains? (sd/take-census! p d (counting 4)) :unchanged))
        (is (contains? (sd/take-census! p d (counting 3)) :census))
        (is (= [4 3] (map :remaining (drain/censuses (ws/read-ws p d)))))
        (testing "a failed reading appends nothing"
          (is (= :invalid (:failed (sd/take-census! p d (fn [_ _] {:failed :invalid})))))
          (is (= 2 (count (drain/censuses (ws/read-ws p d))))))))))

(deftest the-first-reading-after-a-landing-is-kept-though-it-reads-the-same
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            _ (sd/take-census! p d (counting 4))
            c (:seq (drain/newest-census (ws/read-ws p d)))
            s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c}) :nido)]
        (Thread/sleep 5)
        (landed! s)
        (Thread/sleep 5)
        (is (contains? (sd/take-census! p d (counting 4)) :census)
            "measured after the landing, with no progress: an observation the brake reads")
        (Thread/sleep 5)
        (is (contains? (sd/take-census! p d (counting 4)) :unchanged) "and only the first")
        (is (= [4 4] (map :remaining (drain/censuses (ws/read-ws p d)))))))))

(deftest a-poll-fires-one-start-within-the-cap
  (with-tmp
    (fn [_]
      (let [d  (with-recipe)
            _  (sd/take-census! p d (counting 4))
            c  (:seq (drain/newest-census (ws/read-ws p d)))
            a  (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c})
            b  (drain/plan-slice! p d {:sites ["b"] :rests-on [a] :start :after-landing :census c})
            fired (atom [])
            poll! #(sd/poll-once! {:type :drain :project p :max-in-flight 1} (partial swap! fired conj) (counting 4))]
        (poll!)
        (is (= [{:kind "start-slice" :plan a}] (map #(select-keys % [:kind :plan]) @fired)))
        (is (m/validate sd/events (first @fired)) "a fire is one variant of the source's payload union")
        (let [s (drain/start-slice! p d a :nido)]
          (reset! fired [])
          (poll!)
          (is (empty? @fired) "b rests on a, which has not landed — and the cap is full")
          (landed! s)
          (poll!)
          (is (= [b] (map :plan @fired)) "a landed: b may start"))))))

(deftest a-plan-whose-start-was-refused-is-not-fired-again
  (with-tmp
    (fn [_]
      (let [d  (with-recipe)
            _  (sd/take-census! p d (counting 4))
            c  (:seq (drain/newest-census (ws/read-ws p d)))
            a  (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c})
            fired (atom [])
            poll! #(sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 4))]
        (drain/refuse-start! p d a :base-failed "conflict")
        (poll!)
        (is (empty? @fired) "refused, it waits for the coordinator to replace or withdraw it")
        (let [a2 (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c :replaces a})]
          (poll!)
          (is (= [a2] (map :plan @fired)) "the replacing plan is a new one"))))))

(deftest a-failed-census-is-fired-not-recorded
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            fired (atom [])]
        (sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (fn [_ _] {:failed :unreadable}))
        (is (= [{:kind "census-failed" :cause :unreadable :drain d}]
               (map #(select-keys % [:kind :cause :drain]) @fired)))
        (is (m/validate sd/events (first @fired)))
        (is (empty? (drain/censuses (ws/read-ws p d))))))))

(deftest a-drain-without-a-recipe-fires-nothing
  (with-tmp
    (fn [_]
      (let [_ (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            fired (atom [])]
        (sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 1))
        (is (empty? @fired))))))

(deftest a-drain-instance-polls-on-a-thread-of-its-own
  (with-tmp
    (fn [_]
      (let [_       (with-recipe)
            gate    (promise)
            started (atom 0)
            run     (fn [_ _] (swap! started inc) @gate {:remaining 1 :groups []})
            t0      (System/currentTimeMillis)
            inst    (#'sd/start-instance! {:type :drain :project p :poll "2m"} (fn [_]) run)]
        (try
          (is (< (- (System/currentTimeMillis) t0) 2000) "starting it waits on no counter")
          (deliver gate :go)
          (is (loop [n 0]
                (cond (seq (drain/censuses (ws/read-ws p (first (sd/open-drains p))))) true
                      (> n 200) false
                      :else (do (Thread/sleep 50) (recur (inc n)))))
              "its own thread took the census, with nothing calling into it")
          (is (= 1 @started) "once, until its next poll is due")
          (finally ((:stop! inst))))))))

(deftest a-drain-source-keeps-its-state-apart-from-other-source-types
  (with-tmp
    (fn [_]
      (let [_    (with-recipe)
            cfg  {:type :drain :project p :poll "2m"}
            inst (#'sd/start-instance! cfg (fn [_]) (counting 1) {:manual? true})]
        ((:poll-now! inst))
        (is (nil? (sst/read-state (sources/config-hash {:type :improvement :project p :poll "2m"})))
            "an improvement source of the same project and poll does not find the drain's state")
        (is (= :drain (:type (sst/read-state (#'sd/instance-key cfg)))))))))

;; ── exemptions, the last poll, the next start ──────────────────────────────

(deftest a-counter-may-report-the-sites-it-exempts
  (is (= {:remaining 1 :groups [{:group "a" :n 1}] :exempt [{:site "b" :why "generated"}]}
         (sd/read-counter "{:remaining 1 :groups [{:group \"a\" :n 1}] :exempt [{:site \"b\" :why \"generated\"}]}")))
  (is (= {:remaining 0 :groups [] :exempt []} (sd/read-counter "{:remaining 0 :exempt []}"))
      "an empty list reports none exempt")
  (is (not (contains? (sd/read-counter "{:remaining 0}") :exempt))
      "no list is never read as an empty one")
  (testing "a malformed exempt list is :invalid"
    (is (= {:failed :invalid} (sd/read-counter "{:remaining 0 :exempt [{:site \"b\"}]}")) "no why")
    (is (= {:failed :invalid} (sd/read-counter "{:remaining 0 :exempt [{:why \"w\"}]}")) "no site")
    (is (= {:failed :invalid} (sd/read-counter "{:remaining 0 :exempt [{:site \"b\" :why \"\"}]}")) "blank why")
    (is (= {:failed :invalid}
           (sd/read-counter "{:remaining 0 :exempt [{:site \"b\" :why \"w\"} {:site \"b\" :why \"v\"}]}"))
        "a site exempt twice")
    (is (= {:failed :invalid}
           (sd/read-counter "{:remaining 1 :groups [{:group \"b\" :n 1}] :exempt [{:site \"b\" :why \"w\"}]}"))
        "a site both counted and exempt")
    (is (= {:failed :invalid} (sd/read-counter "{:remaining 0 :exempt {:site \"b\"}}")) "not a list")))

(deftest a-reading-whose-exempt-list-alone-changed-is-appended
  (with-tmp
    (fn [_]
      (let [d  (with-recipe)
            r1 (sd/take-census! p d (fn [_ _] {:remaining 1 :groups []}))
            r2 (sd/take-census! p d (fn [_ _] {:remaining 1 :groups [] :exempt []}))
            r3 (sd/take-census! p d (fn [_ _] {:remaining 1 :groups [] :exempt []}))
            r4 (sd/take-census! p d (fn [_ _] {:remaining 1 :groups [] :exempt [{:site "x" :why "y"}]}))]
        (is (:census r1))
        (is (:census r2) "a list where there was none is a change")
        (is (:unchanged r3))
        (is (:census r4) "a changed list is a change")
        (is (= [{:site "x" :why "y"}] (:exempt (drain/newest-census (ws/read-ws p d)))))))))

(deftest the-last-poll-is-read-from-the-source-state
  (with-tmp
    (fn [_]
      (let [d    (with-recipe)
            cfg  {:type :drain :project p :poll "2m"}
            inst (#'sd/start-instance! cfg (fn [_]) (counting 1) {:manual? true})]
        (is (nil? (sd/last-poll p d)) "nothing before any poll")
        ((:poll-now! inst))
        (let [lp (sd/last-poll p d)]
          (is (string? (:at lp)))
          (is (:census (:outcome lp))))
        (sst/write-state! (#'sd/instance-key cfg)
                          {:type :drain :source-config cfg :last-polled-at "2099-01-01T00:00:00Z"
                           :drains [{:drain d :census {:failed :counter-failed :detail "exit 1"}}]})
        (is (= {:at "2099-01-01T00:00:00Z" :outcome {:failed :counter-failed :detail "exit 1"}}
               (sd/last-poll p d)))))))

(deftest next-start-is-the-plan-the-source-would-start
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 2))
            plan (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c})]
        (is (= plan (:seq (sd/next-start p (ws/read-ws p d) nil))))
        (is (nil? (sd/next-start p (ws/read-ws p d) 0)) "none within a cap of zero")))))

(deftest next-start-without-a-cap-takes-the-polling-sources-own
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 2))
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:sites ["b"] :rests-on [] :census c})
            cfg {:type :drain :project p :poll "2m" :max-in-flight 1}]
        (drain/start-slice! p d a :nido)
        (is (= b (:seq (sd/next-start p (ws/read-ws p d) nil))) "no source has polled: the default cap")
        (sst/write-state! (#'sd/instance-key cfg)
                          {:type :drain :source-config cfg :last-polled-at "2099-01-01T00:00:00Z"
                           :drains [{:drain d :census {:unchanged c}}]})
        (is (nil? (sd/next-start p (ws/read-ws p d) nil))
            "the source polling the drain caps it at one, and one slice is in flight")))))

(deftest an-on-top-plan-resting-on-a-slice-given-up-on-never-starts
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 2))
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:sites ["b"] :rests-on [a] :start :on-top :census c})
            s (drain/start-slice! p d a :nido)]
        (is (= b (:seq (sd/next-start p (ws/read-ws p d) 5))) "a started: b may start on top of it")
        (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "given up"}))
        (is (nil? (sd/next-start p (ws/read-ws p d) 5)) "a closed without landing: b never starts")))))
