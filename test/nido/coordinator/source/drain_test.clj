(ns nido.coordinator.source.drain-test
  "source-drain takes each census through the reader it is given — the drain's reading on main —
   appends it only when the reading moved, and fires at most one thing per drain per poll: a census failure, or the start of the
   oldest plan whose rested-on slices stand as it asks, within the in-flight cap."
  (:require
   [nido.test.drain-claim]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as sd]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.test.phases :as phases]
   [nido.test.reviews :as reviews]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private p :nido)

(def ^:private a-recipe
  {:steps ["s"] :ready-gates ["bb test"] :standing-orders [] :counter {:command "bb countdown"}})

(defn- census
  "A drain reading with `n` instances due and none exempt."
  [n]
  {:bound n :remaining n :due (vec (take n (concat ["g@a" "g@b"] (map #(str "g@e" %) (range)))))
   :exempt [] :generics {"g" "G holds."}})

(defn- counting [n] (fn [_project _w] (census n)))

(defn- with-recipe []
  (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))]
    (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
    d))

(defn- landed!
  "Slice `s` passing its review under its recipe version, then recorded landed — the record refuses
   a slice's landing before its review passed."
  [s]
  (reviews/review! p s :converged)
  (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :done :note "landed"})))

(deftest the-reading-is-the-drains
  (with-tmp
    (fn [_]
      (let [d    (with-recipe)
            read (atom nil)]
        (sd/take-census! p d (fn [project w] (reset! read [project (:id w)]) (census 1)))
        (is (= [p d] @read) "the reader is asked for this drain")
        (is (= {:bound 1 :remaining 1 :due ["g@a"] :exempt []}
               (select-keys (drain/newest-census (ws/read-ws p d)) [:bound :remaining :due :exempt])))
        (is (nil? (get-in (drain/newest-census (ws/read-ws p d)) [:groups])) "no counter's groups")))))

(deftest a-census-is-appended-only-when-it-moves
  (with-tmp
    (fn [_]
      (let [d (with-recipe)]
        (is (contains? (sd/take-census! p d (counting 4)) :census))
        (is (contains? (sd/take-census! p d (counting 4)) :unchanged))
        (is (contains? (sd/take-census! p d (counting 3)) :census))
        (is (= [4 3] (map :remaining (drain/censuses (ws/read-ws p d)))))
        (testing "a reading with no instance unbound reads the same as the census that recorded it"
          (let [none (fn [_ _] (assoc (census 3) :unbound []))]
            (is (contains? (sd/take-census! p d none) :unchanged))))
        (testing "an instance newly absent is a reading that moved, once"
          (let [gone (fn [_ _] (assoc (census 3) :absent ["g@gone"]))]
            (is (contains? (sd/take-census! p d gone) :census))
            (is (= ["g@gone"] (:absent (drain/newest-census (ws/read-ws p d)))))
            (is (contains? (sd/take-census! p d gone) :unchanged))
            (is (contains? (sd/take-census! p d (counting 3)) :census))))
        (testing "a reading whose every fabric law held reads the same as a census that recorded none"
          (let [held (fn [_ _] (merge (census 3) (#'drain/census-laws [])))]
            (is (contains? (sd/take-census! p d held) :unchanged))
            (is (contains? (sd/take-census! p d (fn [_ _] (assoc (census 3) :laws nil))) :unchanged))))
        (testing "a fabric law broken, or fixed, is a reading that moved"
          (let [broken (fn [n] (fn [_ _] (merge (census 3)
                                                (#'drain/census-laws [{:structure :fukan.fabric.claim/Claim
                                                                     :law "every claim has an owner" :key :owned
                                                                     :offenders (vec (repeat n ["c"]))}]))))]
            (is (contains? (sd/take-census! p d (broken 1)) :census))
            (is (= {:broken 1 :undecided 0
                    :rows [{:structure "fukan.fabric.claim/Claim" :law "every claim has an owner" :key "owned" :offenders 1}]}
                   (:laws (drain/newest-census (ws/read-ws p d)))))
            (is (contains? (sd/take-census! p d (broken 1)) :unchanged) "the same law broken the same way")
            (is (contains? (sd/take-census! p d (broken 2)) :census) "another offender")
            (is (contains? (sd/take-census! p d (counting 3)) :census) "fixed")
            (is (nil? (:laws (drain/newest-census (ws/read-ws p d)))) "a census with every law held records none")))
        (testing "a failed reading appends nothing"
          (is (= :reading-failed (:failed (sd/take-census! p d (fn [_ _] {:failed :reading-failed})))))
          (is (= 7 (count (drain/censuses (ws/read-ws p d))))))))))

(deftest the-first-reading-after-a-landing-is-kept-though-it-reads-the-same
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            _ (sd/take-census! p d (counting 4))
            c (:seq (drain/newest-census (ws/read-ws p d)))
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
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
            a  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b  (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :start :after-landing :census c})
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

(deftest a-drain-is-read-only-when-a-reading-is-owed
  ;; Reported from clutch brian: every poll read the whole of main, so a drain with nine plans ready
  ;; started nothing while main it had already counted was counted again.
  (with-tmp
    (fn [_]
      (let [d     (with-recipe)
            cfg   {:type :drain :project p :max-in-flight 1}
            reads (atom 0)
            fired (atom [])
            fail? (atom false)
            read  (fn [_ _] (swap! reads inc) (if @fail? {:failed :reading-failed} (census 4)))
            poll! (fn [] (reset! fired [])
                    (sst/write-state! (#'sd/instance-key cfg)
                                      (sd/poll-once! cfg (partial swap! fired conj) read)))
            reads-of (fn [f] (let [n @reads] (f) (- @reads n)))]
        (is (= 1 (reads-of poll!)) "no census yet")
        (let [c (:seq (drain/newest-census (ws/read-ws p d)))
              a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
              b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})]
          (is (= 0 (reads-of poll!)) "nothing landed since")
          (is (= [a] (map :plan @fired)) "and the slice starts all the same")
          (let [lp (sd/last-poll p d)
                s  (drain/start-slice! p d a :nido)]
            (is (= 0 (reads-of poll!)) "a slice under way is no landing")
            (is (= {:census c} (:outcome lp)) "the reading that appended the census")
            (is (= lp (sd/last-poll p d)) "a poll that reads nothing moves neither its date nor its outcome")
            (landed! s)
            (is (= 0 (reads-of poll!)) "landed, with as many plans ready as may run")
            (is (= [b] (map :plan @fired)))
            (drain/start-slice! p d b :nido)
            (is (= 1 (reads-of poll!)) "landed, and too few plans ready: the coordinator needs the count")
            (is (= 0 (reads-of poll!)) "once a landing")))
        (testing "an hour on"
          (let [later (str (.plusSeconds (java.time.Instant/now) 3601))]
            (with-redefs [clock/now-iso (constantly later)]
              (reset! fail? true)
              (is (= 1 (reads-of poll!)))
              (is (= 1 (reads-of poll!)) "a failed reading is taken again")
              (reset! fail? false)
              (is (= 1 (reads-of poll!)))
              (is (= 0 (reads-of poll!))))))
        (testing "a new recipe"
          (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r2" :recipe (assoc a-recipe :steps ["s2"])}))
          (is (= 1 (reads-of poll!)) "has no census of its own"))))))

(deftest a-plan-whose-start-was-refused-is-not-fired-again
  (with-tmp
    (fn [_]
      (let [d  (with-recipe)
            _  (sd/take-census! p d (counting 4))
            c  (:seq (drain/newest-census (ws/read-ws p d)))
            a  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            fired (atom [])
            poll! #(sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 4))]
        (drain/refuse-start! p d a :base-failed "conflict")
        (poll!)
        (is (empty? @fired) "refused, it waits for the coordinator to replace or withdraw it")
        (let [a2 (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c :replaces a})]
          (poll!)
          (is (= [a2] (map :plan @fired)) "the replacing plan is a new one"))))))

(deftest a-drain-the-core-closed-is-started-no-slice
  ;; its ledger has still to say so — its close on its exit was cut off, or is between its two writes —
  ;; so it stays among the open drains, where the person closes it again, and no plan of it starts
  (with-tmp
    (fn [_]
      (let [d     (with-recipe)
            c     (:census (sd/take-census! p d (counting 1)))
            plan  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            fired (atom [])
            poll! #(sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 1))
            real  @#'ws/core-state]
        (with-redefs-fn {#'ws/core-state (fn [project ws-id]
                                           (cond-> (real project ws-id) (= d ws-id) (assoc :closed? true)))}
          (fn []
            (poll!)
            (is (empty? @fired))
            (is (= {plan {:hold :unstartable :reason "the drain is closed"}}
                   (sd/plan-holds p (ws/read-ws p d) nil)))
            (is (= [d] (sd/open-drains p)) "still listed: its ledger is open")))
        (poll!)
        (is (= [plan] (map :plan @fired)) "open in the core, its plan starts")))))

(deftest a-reopened-drains-plan-is-fired-under-a-key-of-its-own
  ;; a start answered while the drain was closed keeps its key taken for good, so after a reopen the
  ;; plan would never start, nor, being the oldest, would any after it
  (with-tmp
    (fn [_]
      (let [d     (with-recipe)
            c     (:census (sd/take-census! p d (counting 1)))
            plan  (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            fired (atom [])
            poll! #(sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 1))]
        (poll!) (poll!)
        (is (= 1 (count (set (map :id @fired)))) "one key while nothing reopened it")
        (ws/close! p d :dropped)
        (ws/reopen! p d :triaging :person)
        (poll!)
        (is (= #{plan} (set (map :plan @fired))))
        (is (= 2 (count (set (map :id @fired)))) "reopened, it is asked for again")))))

(deftest a-newly-unbound-instance-is-fired-once
  ;; CR: an instance that left its role while holding wakes the coordinator, once
  (with-tmp
    (fn [_]
      (let [d     (with-recipe)
            fired (atom [])
            cfg   {:type :drain :project p}
            read  (fn [_ _] (assoc (census 1) :unbound ["g@left"]))]
        (sst/write-state! (#'sd/instance-key cfg) (sd/poll-once! cfg (partial swap! fired conj) read))
        (is (= [{:kind "instances-unbound" :instances ["g@left"] :drain d}]
               (map #(select-keys % [:kind :instances :drain]) @fired)))
        (is (m/validate sd/events (first @fired)))
        (reset! fired [])
        (sst/write-state! (#'sd/instance-key cfg) (sd/poll-once! cfg (partial swap! fired conj) read))
        (is (not-any? #(= "instances-unbound" (:kind %)) @fired) "an unchanged reading fires it no more")))))

(deftest an-unbound-wake-whose-delivery-failed-is-fired-again
  ;; The census is on the ledger before its wake is delivered, so the next poll reads nothing new:
  ;; the wake is owed until a delivery is accepted.
  (with-tmp
    (fn [_]
      (let [d       (with-recipe)
            cfg     {:type :drain :project p}
            answers (atom [])
            fired   (atom [])
            emit    (fn [fire]
                      (swap! fired conj fire)
                      (let [a (first @answers)]
                        (swap! answers rest)
                        (if (= :throw a) (throw (ex-info "emit" {})) (or a :delivered))))
            unbound (atom ["g@left"])
            poll!   (fn [& as]
                      (reset! answers as)
                      (reset! fired [])
                      (let [st (binding [*err* (java.io.StringWriter.)]
                                 (sd/poll-once! cfg emit (fn [_ _] (assoc (census 1) :unbound @unbound))))]
                        (sst/write-state! (#'sd/instance-key cfg) st)
                        (first (:drains st))))
            wakes   #(filterv (fn [f] (= "instances-unbound" (:kind f))) @fired)
            first-drain (poll! :failed)
            id      (:id (first (wakes)))]
        (is (= d (:drain first-drain)))
        (is (string? id))
        (is (nil? (:fired first-drain)) "nothing delivered is recorded as fired")
        (poll! :throw)
        (is (= [id] (mapv :id (wakes))) "fired again, under the same identity")
        (is (= id (:fired (poll! :delivered))))
        (is (= [["g@left"]] (mapv :instances (wakes))))
        (poll!)
        (is (empty? (wakes)) "delivered, it is fired no more")
        (testing "a census taken while a wake is owed leaves out nothing"
          (reset! unbound ["g@left" "g@b"])
          (with-redefs [clock/now-iso (constantly (str (.plusSeconds (java.time.Instant/now) 3700)))]
            (poll! :failed))
          (is (= [["g@b"]] (mapv :instances (wakes))))
          (reset! unbound ["g@left" "g@b" "g@c"])
          (with-redefs [clock/now-iso (constantly (str (.plusSeconds (java.time.Instant/now) 7600)))]
            (poll! :delivered)
            (is (= [["g@b" "g@c"]] (mapv :instances (wakes))))
            (poll!)
            (is (empty? (wakes)))))))))

(deftest a-failed-census-is-fired-not-recorded
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            fired (atom [])]
        (sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (fn [_ _] {:failed :reading-failed}))
        (is (= [{:kind "census-failed" :cause :reading-failed :drain d}]
               (map #(select-keys % [:kind :cause :drain]) @fired)))
        (is (m/validate sd/events (first @fired)))
        (is (empty? (drain/censuses (ws/read-ws p d))))))))

(deftest a-drain-without-an-approved-claim-is-skipped-quietly
  ;; [census-measured-by-nido]: :claim-owed already tells its coordinator; the census adds no signal
  (with-tmp
    (fn [_]
      (let [d     (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            read  (atom 0)
            fired (atom [])]
        (is (= {:skipped :no-claim} (sd/take-census! p d (fn [_ _] (swap! read inc) (census 1)))))
        (is (zero? @read) "nothing is read")
        (sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 1))
        (is (empty? @fired) "no census-failed is fired")
        (is (empty? (drain/censuses (ws/read-ws p d))) "and no census appended")
        (is (= :claim-owed (drain/drain-position p (ws/read-ws p d))) "its position stays")
        (testing "a reader answering :no-claim is skipped the same way"
          (let [d2 (with-recipe)]
            (is (= {:skipped :no-claim} (sd/take-census! p d2 (fn [_ _] {:failed :no-claim}))))))))))

(deftest a-drain-without-a-recipe-fires-nothing
  (with-tmp
    (fn [_]
      (let [_ (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            fired (atom [])]
        (sd/poll-once! {:type :drain :project p} (partial swap! fired conj) (counting 1))
        (is (empty? @fired))))))

(deftest a-drain-instance-polls-on-a-thread-of-its-own
  (with-tmp
    (fn [_]
      (let [_       (with-recipe)
            gate    (promise)
            started (atom 0)
            run     (fn [_ _] (swap! started inc) @gate (census 1))
            t0      (System/currentTimeMillis)
            inst    (#'sd/start-instance! {:type :drain :project p :poll "2m"} (fn [_]) run)]
        (try
          (is (< (- (System/currentTimeMillis) t0) 2000) "starting it waits on no reading")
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

(deftest a-reading-whose-exempt-list-alone-changed-is-appended
  (with-tmp
    (fn [_]
      (let [d  (with-recipe)
            ex [{:instance "g@x" :why "the design does not ask the claim of it"}]
            r1 (sd/take-census! p d (counting 1))
            r2 (sd/take-census! p d (fn [_ _] (assoc (census 1) :bound 2 :exempt ex)))
            r3 (sd/take-census! p d (fn [_ _] (assoc (census 1) :bound 2 :exempt ex)))]
        (is (:census r1))
        (is (:census r2) "an instance now exempt is a change")
        (is (:unchanged r3))
        (is (= ex (:exempt (drain/newest-census (ws/read-ws p d)))))))))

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
                           :drains [{:drain d :census {:failed :reading-failed :detail "no answer"}}]})
        (is (= {:at "2099-01-01T00:00:00Z" :outcome {:failed :reading-failed :detail "no answer"}}
               (sd/last-poll p d)))))))

(deftest a-poll-that-reads-nothing-keeps-the-last-reading
  (with-tmp
    (fn [_]
      (let [d     (with-recipe)
            c     (:census (sd/take-census! p d (counting 1)))
            cfg   {:type :drain :project p}
            save! #(sst/write-state! (#'sd/instance-key cfg) %)
            none  (fn [_ _] (throw (ex-info "read" {})))
            poll! (fn [emit read] (binding [*err* (java.io.StringWriter.)]
                                    (save! (sd/poll-once! cfg emit read))))]
        (testing "with no source state, the reading its newest census records"
          (poll! (fn [_]) none)
          (is (= {:at (:at (drain/newest-census (ws/read-ws p d))) :outcome {:census c}}
                 (sd/last-poll p d))))
        (testing "state persisted without :read-at is dated by the poll that read"
          (let [at (clock/now-iso)]
            (save! {:type :drain :source-config cfg :last-polled-at at
                    :drains [{:drain d :census {:unchanged c}}]})
            (with-redefs [clock/now-iso (constantly (str (.plusSeconds (java.time.Instant/parse at) 60)))]
              (poll! (fn [_]) none)
              (poll! (fn [_]) none)
              (is (= {:at at :outcome {:unchanged c}} (sd/last-poll p d))))))
        (testing "a poll that throws without reading"
          (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
          (let [before (sd/last-poll p d)]
            (poll! (fn [_] (throw (ex-info "emit" {}))) none)
            (is (= before (sd/last-poll p d)))))
        (testing "a reading that throws failed, and is taken again"
          (let [later (str (.plusSeconds (java.time.Instant/now) 3700))]
            (with-redefs [clock/now-iso (constantly later)]
              (poll! (fn [_]) none)
              (is (= {:at later :outcome {:failed :poll-failed :detail "read"}} (sd/last-poll p d)))
              (poll! (fn [_]) (counting 1))
              (is (= {:at later :outcome {:unchanged c}} (sd/last-poll p d))))))))))

(deftest a-poll-whose-drain-cannot-be-read-records-no-reading
  (with-tmp
    (fn [_]
      (let [cfg      {:type :drain :project p}
            save!    #(sst/write-state! (#'sd/instance-key cfg) %)
            poll!    (fn [read] (binding [*err* (java.io.StringWriter.)]
                                  (save! (sd/poll-once! cfg (fn [_]) read))))
            no-claim (fn [_ _] {:failed :no-claim})
            d        (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})]
        (poll! (counting 1))
        (is (nil? (sd/last-poll p d)) "no approved claim: nothing was read")
        (nido.test.drain-claim/claimed! p d)
        (poll! (counting 1))
        (is (nil? (sd/last-poll p d)) "no recipe: nothing was read")
        (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
        (poll! no-claim)
        (is (nil? (sd/last-poll p d)) "the reader answered :no-claim, having read nothing")
        (with-redefs [sd/take-census! (fn [& _] (throw (ex-info "before reading" {})))]
          (poll! (counting 1)))
        (is (nil? (sd/last-poll p d)) "a poll that threw before it read")
        (poll! (counting 1))
        (let [lp    (sd/last-poll p d)
              later (str (.plusSeconds (java.time.Instant/now) 3700))]
          (is (:census (:outcome lp)))
          (with-redefs [clock/now-iso (constantly later)]
            (poll! no-claim))
          (is (= lp (sd/last-poll p d)) "a skip after a reading keeps that reading"))
        (testing "an outcome persisted earlier for a poll that read nothing is no reading"
          (doseq [outcome [{:skipped :no-claim} {:failed :no-recipe}]
                  extra   [{} {:read-at "2099-01-01T00:00:00Z"}]]
            (save! {:type :drain :source-config cfg :last-polled-at "2099-01-01T00:00:00Z"
                    :drains [(merge {:drain d :census outcome} extra)]})
            (is (nil? (sd/last-poll p d)))))))))

(deftest next-start-is-the-plan-the-source-would-start
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 2))
            plan (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})]
        (is (= plan (:seq (sd/next-start p (ws/read-ws p d) nil))))
        (is (nil? (sd/next-start p (ws/read-ws p d) 0)) "none within a cap of zero")))))

(deftest next-start-without-a-cap-takes-the-polling-sources-own
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 2))
            a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})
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
            a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census c})
            s (drain/start-slice! p d a :nido)]
        (is (= b (:seq (sd/next-start p (ws/read-ws p d) 5))) "a started: b may start on top of it")
        (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "given up"}))
        (is (nil? (sd/next-start p (ws/read-ws p d) 5)) "a closed without landing: b never starts")))))

;; ── plan-holds: what holds each open plan from starting now ────────────────

(deftest plan-holds-reads-one-hold-per-open-plan
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})
            holds #(sd/plan-holds p (ws/read-ws p d) %)]
        (is (= {a nil b nil} (holds 5)) "every open plan is answered, and nothing holds either")
        (let [s (drain/start-slice! p d a :nido)]
          (is (= {b nil} (holds 5)) "a started plan is no open plan, and is not answered")
          (testing "the cap — reached, naming every slice in flight"
            (is (= {b {:hold :cap :cap 1 :slices [s]}} (holds 1)))
            (is (nil? (sd/next-start p (ws/read-ws p d) 1)) "and the scheduler starts nothing")))))))

(deftest plan-holds-reads-a-refused-start-first
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :census c})]
        (drain/refuse-start! p d b :base-failed "conflict")
        (is (= {:hold :refused} (get (sd/plan-holds p (ws/read-ws p d) 0) b))
            "refused, before its unmet rest and the full cap")
        (is (= a (:seq (sd/next-start p (ws/read-ws p d) 5))))))))

(deftest plan-holds-reads-a-drain-that-can-start-none
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})]
        ;; a new recipe version: no census cites it yet
        (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "again" :recipe (assoc a-recipe :steps ["t"])}))
        (let [h (get (sd/plan-holds p (ws/read-ws p d) 0) a)]
          (is (= :unstartable (:hold h)) "before the cap of zero")
          (is (re-find #"no census" (:reason h))))
        (is (nil? (sd/next-start p (ws/read-ws p d) 5)))))))

(deftest plan-holds-names-each-unmet-rest
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})
            e (drain/plan-slice! p d {:instances ["g@e0"] :rests-on [a b] :start :after-landing :census c})
            holds #(get (sd/plan-holds p (ws/read-ws p d) %) e)]
        (is (= {:hold :rests :plans [a b]} (holds 0)) "neither started — rests come before the cap")
        (let [sa (drain/start-slice! p d a :nido)]
          (landed! sa)
          (is (= {:hold :rests :plans [b]} (holds 5)) "a landed; b is all that holds it")
          (let [sb (drain/start-slice! p d b :nido)]
            (landed! sb)
            (is (nil? (holds 5)) "both landed: nothing holds it")
            (is (= e (:seq (sd/next-start p (ws/read-ws p d) 5))))))))))

(deftest a-slice-awaiting-its-merge-takes-no-slot
  ;; Reported from clutch brian: plan 85 rested on 71, whose slice had landed; the cap of 2 was full,
  ;; one slot a cleared slice whose landing had fallen to the person. Nothing said what held 85.
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 5))
            base   (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            first* (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census c})
            second (drain/plan-slice! p d {:instances ["g@e0"] :rests-on [] :census c})
            held   (drain/plan-slice! p d {:instances ["g@e1"] :rests-on [base] :start :after-landing :census c})
            sb (drain/start-slice! p d base :nido)
            _  (landed! sb)
            s1 (drain/start-slice! p d first* :nido)
            s2 (drain/start-slice! p d second :nido)]
        (reviews/review! p s1 :converged)
        (drain/clear-slice! p d s1)
        (is (= :slice-cleared (drain/slice-position p (ws/read-ws p s1))) "s1 waits on the person to land it")
        (is (= {held nil} (sd/plan-holds p (ws/read-ws p d) 2)) "its rest is met, and s1 fills no slot")
        (is (= held (:seq (sd/next-start p (ws/read-ws p d) 2))) "and that is what the scheduler decides on")
        (is (= {held {:hold :cap :cap 1 :slices [s2]}} (sd/plan-holds p (ws/read-ws p d) 1))
            "a full cap names the slices being worked on alone")
        (testing "its landing under way it takes none; that landing failed, it takes one again"
          (let [unit {:granted? true :grant-by "nido" :grant-occurrence 1}]
            (with-redefs [ws/units (fn [_ id] (when (= id s1) [unit]))]
              (is (= {held nil} (sd/plan-holds p (ws/read-ws p d) 2))))
            (with-redefs [ws/units (fn [_ id] (when (= id s1) [(assoc unit :landing-failed? true)]))]
              (is (= {held {:hold :cap :cap 2 :slices [s1 s2]}} (sd/plan-holds p (ws/read-ws p d) 2))))))))))

(deftest a-reading-that-newly-reads-a-generic-computed-is-recorded
  ;; [a-census-reading-a-new-computed-generic-is-recorded]: the graduation a canvas drain's exit
  ;; owes (D9) is read off the recorded censuses, so one that differs only in it is kept
  (with-tmp
    (fn [_]
      (let [d        (with-recipe)
            computed (fn [_ _] (assoc (census 0) :computed ["g"]))]
        (is (contains? (sd/take-census! p d (counting 0)) :census))
        (is (empty? (drain/graduation-owed (ws/read-ws p d))))
        (is (contains? (sd/take-census! p d computed) :census) "same counts, newly computed: recorded")
        (is (= ["g"] (drain/graduation-owed (ws/read-ws p d))))
        (is (contains? (sd/take-census! p d computed) :unchanged) "and only once")
        (is (contains? (sd/take-census! p d (fn [_ _] (assoc (census 0) :computed []))) :census)
            "a census with none after one with some is recorded too")
        (is (= ["g"] (drain/graduation-owed (ws/read-ws p d))) "and the debt stands")))))

(deftest the-first-reading-after-a-claim-approval-is-recorded
  ;; [a-census-after-a-claim-approval-is-recorded]: a census before the newest approval answers
  ;; for no claim it approved, so the drain's debt is never read off it
  (with-tmp
    (fn [_]
      (let [d        (with-recipe)
            computed (fn [_ _] (assoc (census 0) :computed ["g"]))]
        (is (contains? (sd/take-census! p d computed) :census))
        (is (= ["g"] (drain/graduation-owed (ws/read-ws p d))))
        (nido.test.drain-claim/claimed! p d)
        (is (empty? (drain/graduation-owed (ws/read-ws p d))) "approved again: no census answers for the new claim yet")
        (is (contains? (sd/take-census! p d computed) :census) "the same reading, after the approval: recorded")
        (is (= ["g"] (drain/graduation-owed (ws/read-ws p d))) "and the debt is read off it")
        (is (contains? (sd/take-census! p d computed) :unchanged) "then repeated readings are not")))))

(deftest what-rests-on-a-phased-slice-waits-for-its-last-phase
  ;; [slices-rest-on-slices] [rests-hold-names-unmet-rests]
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            a     (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            after (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :start :after-landing :census c})
            on    (drain/plan-slice! p d {:instances ["g@e0"] :rests-on [a] :start :on-top :census c})
            s     (drain/start-slice! p d a :nido)
            holds #(sd/plan-holds p (ws/read-ws p d) 5)
            held  {:hold :rests :plans [a]}
            n     (phases/two-phased! p s)]
        (is (= {after held on nil} (holds)))
        (reviews/review! p s :converged)
        (phases/first-landed! p s n)
        (is (= {after held on held} (holds)) "between phases: neither landed nor unlanded work to start on")
        (is (nil? (sd/next-start p (ws/read-ws p d) 5)))
        (is (= {after held on held} (sd/plan-holds p (ws/read-ws p d) 1)) "and it takes no slot")
        (phases/second-opened! p s n)
        (is (= {after held on nil} (holds)) "its next phase is work to start on")
        (is (= {:hold :cap :cap 1 :slices [s]} (get (sd/plan-holds p (ws/read-ws p d) 1) on))
            "which takes a slot again")
        (reviews/review! p s :converged)
        (phases/merged! p s n)
        (is (= {after nil on nil} (holds)) "the last phase landed")))))

(deftest nothing-starts-on-a-reopened-slice
  ;; [slices-rest-on-slices]: whether or not it had landed, by a merge or a close
  (with-tmp
    (fn [_]
      (doseq [land! [(fn [s] (reviews/review! p s :converged)
                             (ws/append-entry! p s {:kind :merged} (pr-str {:format :merged :pr "o/r#1" :url "u" :title "t"}))
                             (ws/close! p s :done))
                     landed!
                     (fn [s] (ws/close! p s :dropped))]]
        (let [d (with-recipe)
              {c :census} (sd/take-census! p d (counting 4))
              a     (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
              after (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :start :after-landing :census c})
              on    (drain/plan-slice! p d {:instances ["g@e0"] :rests-on [a] :start :on-top :census c})
              s     (drain/start-slice! p d a :nido)
              holds #(sd/plan-holds p (ws/read-ws p d) 5)
              held  {:hold :rests :plans [a]}]
          (land! s)
          (ws/reopen! p s :implementation)
          (is (= {after held on held} (holds)))
          (ws/close! p s :dropped)
          (is (= {after held on held} (holds)) "given up on since")
          (ws/reopen! p s :implementation)
          (landed! s)
          (is (= {after nil on nil} (holds)) "landed again"))))))

(deftest each-phase-that-lands-owes-a-reading
  ;; [a-drain-is-read-only-when-a-reading-is-owed]: main moved, whichever phase moved it
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)
            n (phases/two-phased! p s)
            reading #(do (Thread/sleep 5) (sd/take-census! p d (counting 4)))]
        (is (contains? (reading) :unchanged))
        (reviews/review! p s :converged)
        (phases/first-landed! p s n)
        (is (contains? (reading) :census) "the first phase")
        (is (contains? (reading) :unchanged))
        (phases/second-opened! p s n)
        (is (contains? (reading) :unchanged) "opening one moves nothing on main")
        (reviews/review! p s :converged)
        (phases/merged! p s n)
        (is (contains? (reading) :census) "the last")))))

(deftest a-landing-whose-merge-was-not-recorded-is-read-off-its-close
  ;; [a-drain-is-read-only-when-a-reading-is-owed]: both landings record the merge as best they can
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)
            n (phases/two-phased! p s)
            reading #(do (Thread/sleep 5) (sd/take-census! p d (counting 4)))
            at      #(sd/landed-at (ws/read-ws p s))
            of-last (fn [k] (:at (last (filter #(= k (:kind %)) (:entries (ws/read-ws p s))))))]
        (is (nil? (at)))
        (reviews/review! p s :converged)
        (phases/first-landed! p s n)
        (is (= (of-last :merged) (at)))
        (phases/second-opened! p s n)
        (is (= (of-last :merged) (at)) "the first phase's, till the second lands")
        (reading)
        (is (contains? (reading) :unchanged))
        (landed! s)
        (is (= (of-last :closed) (at)) "closed done with no :merged of its own")
        (is (contains? (reading) :census))
        (let [closed (at)]
          (ws/reopen! p s :implementation)
          (is (= closed (at)) "reopened, it landed when it did"))
        (reviews/review! p s :converged)
        (phases/merged! p s n)
        (is (= (of-last :merged) (at)))))))

(deftest a-phase-whose-merge-was-not-recorded-is-read-off-its-close-between-phases
  ;; [a-drain-is-read-only-when-a-reading-is-owed]
  (with-tmp
    (fn [_]
      (let [d (with-recipe)
            {c :census} (sd/take-census! p d (counting 4))
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)
            n (phases/two-phased! p s)
            cfg    {:type :drain :project p}
            reads  (atom 0)
            poll!  #(do (Thread/sleep 5)
                        (reset! reads 0)
                        (sst/write-state! (#'sd/instance-key cfg)
                                          (sd/poll-once! cfg (constantly :spawned)
                                                         (fn [_ _] (swap! reads inc) (census 4))))
                        @reads)
            append! (fn [e] (ws/append-entry! p s {:kind (:format e)} (pr-str e)))
            at     #(sd/landed-at (ws/read-ws p s))]
        (poll!)
        (is (= 0 (poll!)) "nothing landed since")
        (Thread/sleep 5)
        (ws/close! p s :between-phases n)
        (let [closed (at)]
          (is (some? closed))
          (is (= 1 (poll!)) "a phase landed, its :merged unrecorded")
          (is (= 0 (poll!)) "and is read for once")
          (testing "a findings round returned to the gate lands nothing"
            (append! {:format :findings :round 1 :between-phases n
                      :items [{:id "F1" :summary "off" :severity :tweak}]})
            (ws/reopen! p s :in-progress :person)
            (append! {:format :findings-resolved :round 1 :by "abc" :items ["F1"]})
            (ws/close! p s :between-phases n)
            (is (= closed (at)))
            (is (= 0 (poll!))))
          (phases/second-opened! p s n)
          (is (= closed (at)) "the first phase's, once its gate opened the next"))))))
