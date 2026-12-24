(ns nido.coordinator.work-drains-test
  "A drain's acts from the drains page and the gate inbox, and the positions its records place it
   at."
  (:require
   [nido.test.drain-claim]
   [nido.test.fake-core :as fake-core]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.source.notion-cache :as notion-cache]
   [nido.coordinator.view.drains :as view]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@b" "g@quiz"])

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(def ^:private a-recipe
  {:steps ["s"] :ready-gates ["g"] :standing-orders [] :counter {:command "bb countdown"}})

(deftest the-page-start-refuses-what-lane-drain-refuses
  (with-tmp
    (fn []
      (is (:refused (work/start-drain! "brian" {:exit "" :established-by-ws "x"})) "an exit is named")
      (is (:refused (work/start-drain! "brian" {:exit "x"})) "what established the pattern is named")
      (is (re-find #"holds no workstream" (:refused (work/start-drain! "brian" {:exit "x" :established-by-ws "nope"}))))
      (let [plain (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))]
        (is (re-find #"did not conclude its pattern established"
                     (:refused (work/start-drain! "brian" {:exit "y" :established-by-ws plain})))))
      (let [base (establish/start-establish! :brian "readers go through the door")
            _    (establish/conclude! :brian base
                                      (:seq (establish/propose-outcome!
                                             :brian base
                                             {:outcome :established :pattern "p" :edge-cases ["e"]
                                              :leverages {:own-landing? false :commits []}
                                              :counter {:command "bb countdown"}})))
            {:keys [ok]} (work/start-drain! "brian" {:exit "y" :established-by-ws base})]
        (is (string? ok) "a workstream that concluded its pattern established starts the drain")
        (is (contains? (set (map :ws-id (work/drains "brian"))) ok))))))

(deftest marking-a-slice-done-is-no-landing
  (with-tmp
    (fn []
      (let [d (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! :brian d (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! :brian d {:recipe v :remaining 3 :due due-all})
            s (drain/start-slice! :brian d (drain/plan-slice! :brian d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
        (is (= :refused (:decision (work/set-stage! :brian s :done))) "a slice is done only by landing")
        (is (not (source-drain/landed? :brian s)))
        (is (= :refused (:decision (work/set-stage! :brian d :done)))
            "a drain whose exit is not observed is not closed done")))))

(deftest a-drains-page-says-what-runs-on-a-slice-as-its-board-row-does
  (with-tmp
    (fn []
      (fake-core/with-fake-core
        (fn [core]
          (let [d     (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
                v     (drain/approve-recipe! :brian d (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe}))
                c     (drain/record-census! :brian d {:recipe v :remaining 3 :due due-all})
                s     (drain/start-slice! :brian d (drain/plan-slice! :brian d {:instances ["g@a"] :rests-on [] :census c}) :nido)
                row   #(:doing (first (filter (comp #{s} :ws-id) (work/list-workstreams :brian))))
                shown #(get-in (first (filter (comp #{s} :ws-id) (:slices (work/drain :brian d)))) [:doing :doing])]
            (fake-core/seed! core :brian s
                             [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                              {:command :start-job :job "u1" :unit "u" :spec {:executor :fake :instructions "i"}}])
            (is (= :working (:activity (row)) (:activity (shown))) "its turn runs, and both say so")
            (ws/close! :brian s :between-phases 1)
            (is (= :working (:activity (row)) (:activity (shown)))
                "its ledger waits between phases while the turn still runs, and both still say so")
            (ws/close! :brian s :dropped)
            (is (= nil (row) (shown)) "closed for good, neither says anything runs")))))))

(deftest a-pending-proposal-places-the-drain-whatever-lands-above-it
  (with-tmp
    (fn []
      (let [d  (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            v  (drain/approve-recipe! :brian d (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe}))
            p2 (drain/propose-recipe! :brian d {:reason "again" :recipe a-recipe})
            _  (drain/record-census! :brian d {:recipe v :remaining 3 :due due-all})
            pos (pipeline/of :brian d)]
        (is (= :recipe-proposed (:at pos)))
        (is (= p2 (:placed-by pos)) "the proposal pending approval placed it, not the census above it")
        (is (= {:decision :done} (work/resolve-gate! :brian d :approve-recipe (:placed-by pos)))
            "and approving the record it names is accepted")))))

(deftest the-page-rejects-a-proposal-with-its-reason
  (with-tmp
    (fn []
      (let [d  (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            pr (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe})]
        (is (:refused (work/drain-act! :brian d :reject "")) "a proposal is named")
        (is (:refused (work/drain-act! :brian d :reject (str pr))) "a reason is given")
        (is (:ok (work/drain-act! :brian d :reject (str pr " not this way"))))
        (is (= "not this way" (:rejection (first (drain/proposals (ws/read-ws :brian d))))))
        (is (:refused (work/drain-act! :brian d :reject (str pr " again"))) "only a pending proposal")))))

(deftest a-census-taken-on-demand-runs-off-the-request-once-at-a-time
  (with-tmp
    (fn []
      (let [d    (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            _    (drain/approve-recipe! :brian d (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe}))
            gate (promise)]
        (with-redefs [source-drain/take-census! (fn [_ _ _] @gate {:census 9})]
          (is (= {:started true} (work/drain-census! :brian d (constantly nil))) "answers at once")
          (is (= {:running true} (work/drain-census! :brian d (constantly nil))) "a second take waits for the first")
          (is (:running? (:take (work/drain :brian d))) "the page says it is running")
          (deliver gate :go)
          (loop [n 0] (when (and (< n 100) (:running? (:take (work/drain :brian d)))) (Thread/sleep 50) (recur (inc n))))
          (is (= {:census 9} (:outcome (:take (work/drain :brian d)))) "then what it came to"))))))

(deftest a-project-whose-drains-cannot-be-read-is-listed-with-why
  (with-tmp
    (fn []
      (with-redefs [project/list-projects (fn [] {"brian" {:directory "/x"}})
                    source-drain/open-drains (fn [_] (throw (ex-info "ledger unreadable" {})))]
        (is (= [{:project "brian" :unreadable "ledger unreadable"}] (work/drains "brian")))))))

(deftest the-person-sets-a-drains-mode-through-its-act
  ;; The mode's act posts here, which runs set-mode!.
  (with-tmp
    (fn []
      (let [d (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))]
        (is (re-find #"no recipe version" (:refused (work/drain-act! "brian" d :mode "autonomous"))))
        (drain/approve-recipe! :brian d (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe}))
        (is (int? (:ok (work/drain-act! "brian" d :mode "autonomous"))))
        (is (= :autonomous (:mode (drain/autonomy (ws/read-ws :brian d)))))
        (is (int? (:ok (work/drain-act! "brian" d :mode "supervised"))))
        (is (:refused (work/drain-act! "brian" d :mode "sideways")))))))
