(ns nido.coordinator.work-drains-test
  "A drain's acts from the drains page and the gate inbox, and the positions its records place it
   at."
  (:require
   [nido.test.drain-claim]
   [nido.test.fake-core :as fake-core]
   [nido.test.reviews :as reviews]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.lane.drain :as drain-lane]
   [nido.coordinator.lane.findings :as findings]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.establish :as establish]
   [nido.coordinator.record.qa-test :as qt]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.source.notion-cache :as notion-cache]
   [nido.coordinator.view.drains :as view]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [tasks.nido-drain :as nido-drain]
   [tasks.nido-owed :as owed]))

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

(deftest a-drains-page-offers-land-only-where-the-pipeline-places-the-slice-to-land
  ;; [needs-you-carries-each-decision]
  (with-tmp
    (fn []
      (fake-core/with-fake-core
        (fn [_]
          (with-redefs [project/qa (constantly :browser)
                        source-drain/last-poll (constantly nil)]
            (let [d    (nido.test.drain-claim/claimed! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
                  v    (drain/approve-recipe! :brian d (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe}))
                  c    (drain/record-census! :brian d {:recipe v :remaining 3 :due due-all})
                  plan (drain/plan-slice! :brian d {:instances ["g@a"] :rests-on [] :census c})
                  s    (drain/start-slice! :brian d plan :nido)
                  add! (fn [kind record]
                         (ws/append-entry! :brian s {:kind kind} (pr-str (assoc record :format kind)))
                         (count (:entries (ws/read-ws :brian s))))
                  land (fn [at]
                         (is (= at (:at (pipeline/of :brian s))))
                         (let [r (work/drain :brian d)]
                           [(boolean (some #(= :land (:kind %)) (:needs r)))
                            (boolean (some #(= :person (:lands %)) (:slices r)))
                            (get-in r [:next :owner])]))]
              (reviews/review! :brian s :converged)
              (drain/clear-slice! :brian d s)
              (is (= [false false :slice] (land :qa-unplanned)))
              (let [q (add! :qa-plan (-> (qt/product-plan 1) (dissoc :design) (assoc :batch {:plan plan})))]
                (is (= [false false :slice] (land :qa-owed)))
                (add! :qa-walk (qt/walk q [["open" :pass] ["check" :fail]]))
                (is (= [false false :slice] (land :qa-failed)))
                (add! :qa-walk (qt/walk q [["open" :pass] ["check" :pass]]))
                (is (= [true true :person] (land :slice-cleared))))
              (add! :closed {:outcome :done :note "landed"})
              (findings/file! :brian s {:items [{:summary "off" :severity :tweak}]})
              (is (= [false false :slice] (land :findings-open)) "reopened by a findings round"))))))))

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

(deftest a-drain-s-decision-is-counted-though-nobody-activated-it
  (with-tmp
    (fn []
      (let [standing (atom :missing)
            d        (nido.test.drain-claim/claiming! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            row      (fn [] (first (filter #(= d (:ws-id %)) (work/list-workstreams :brian))))
            acts     (fn [] (mapv #(mapv :id (:actions %)) (work/gates :brian)))]
        (with-redefs [drain-lane/claim-landing (fn [& _] {:standing @standing :generics [{:says "It holds." :held-by "rule"}]
                                                          :commits ["aaaaaaaaaaaaaaaa" "bbbbbbbbbbbbbbbb"]})]
          (doseq [s [:missing :unread]]
            (reset! standing s)
            (is (not (:needs-you (row))) (str "a claim that reads " s " is nothing to decide"))
            (is (= :land-claim (get-in (row) [:position :next :stage])) "its landing is the move owed")
            (is (= [:land-claim nil] ((juxt :stage :person) (owed/owed :brian d))) "nido:owed says the same: no person's")
            (is (= [] (work/gates :brian))))
          (doseq [s [:held :landed]]
            (reset! standing s)
            (is (= :ask (:needs (row))))
            (is (= [[:approve-claim]] (acts)))
            (is (= :approve-claim (:person (owed/owed :brian d))))
            (is (re-find #"a person owes approve-claim" (owed/owed-line (owed/owed :brian d))) "though nobody activated it")
            (is (= "“It holds.” — held by rule." (get-in (first (work/gates :brian)) [:ask :questions 0 :context 0]))
                "the card says the claim in its own words"))
          (reset! standing :several)
          (is (= [[]] (acts)) "a button that names no commit would be refused")
          (let [{:keys [question questions]} (:ask (first (work/gates :brian)))]
            (is (= "Say which commit holds this drain's claim" question) "the one question the card and its row both draw")
            (is (re-find #"aaaaaaaaaaaa, bbbbbbbbbbbb.*on the command line" (get-in questions [0 :context 0])) "the card names them")
            (let [command (second (str/split-lines (get-in questions [0 :context 1])))
                  took    (atom nil)]
              (with-redefs [drain-lane/approve-claim! (fn [& args] (reset! took args) 1)]
                (with-out-str (apply nido-drain/claim-cmd (drop 2 (str/split (str/replace command "<commit>" "bbbbbbbbbbbb") #" ")))))
              (is (str/starts-with? command "nido drain:claim "))
              (is (= [:brian d {:design (:placed-by (pipeline/of :brian d)) :commit "bbbbbbbbbbbb"}] @took)
                  "and gives the command whole, as the verb takes it, with the commit alone to fill in"))))
        (drain/approve-claim! :brian d {:design (:placed-by (pipeline/of :brian d)) :commit "c1a1m00000"})
        (is (= [] (work/gates :brian)) "the coordinator owes the recipe")
        (drain/propose-recipe! :brian d {:reason "r" :recipe a-recipe})
        (is (= [[:approve-recipe]] (acts)))))))

(deftest a-held-row-follows-its-claim-onto-main
  (with-tmp
    (fn []
      (let [standing (atom :missing)
            d        (nido.test.drain-claim/claiming! :brian (drain/start-drain! :brian {:established-by {:commit "abcdef1"} :exit "x"}))]
        (with-redefs [drain-lane/claim-landing (fn [& _] {:standing @standing})]
          (let [e (#'work/refresh-entry :brian d nil)]
            (is (nil? (:gate e)))
            (is (identical? e (#'work/refresh-entry :brian d e)) "nothing moved")
            (reset! standing :landed)
            (is (:gate (#'work/refresh-entry :brian d e)) "main states it now, and the card appears")))))))
