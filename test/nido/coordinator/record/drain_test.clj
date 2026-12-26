(ns nido.coordinator.record.drain-test
  "A drain's records are read off its own ledger, appended only through record-drain, and every
   append refuses what its citations do not support."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.drain :as lane]
   [nido.platform.core :as core]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.report :as report]
   [nido.core.client :as client]
   [nido.test.drain-claim :refer [claimed!]]
   [nido.test.phases :as phases]
   [nido.test.reviews :as reviews]
   [nido.test.units :as units]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@a.b" "g@a2" "g@a:12" "g@b" "g@b2" "g@c" "g@d" "g@left" "g@quiz" "g@src/a.clj:12" "g@src/b.clj:3" "g@x" "g@y"])

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private p :nido)

(def ^:private a-recipe
  {:steps ["move each call site behind the owning door"]
   :ready-gates ["bb test green" "review loop converged"]
   :standing-orders ["run the test-suite review prompt"]
   :counter {:command "bb countdown"}})

(defn- refused? [f]
  (try (f) false (catch clojure.lang.ExceptionInfo e (= :drain (:refused (ex-data e))))))

(defn- unclaimed []
  (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit "wrap-conn deleted"}))

(defn- chartered
  "A drain whose claim the person approved: the claim comes first, so every recipe follows one."
  []
  (claimed! p (unclaimed)))

(defn- with-recipe-and-census [d]
  (let [prop (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe})
        v    (drain/approve-recipe! p d prop)
        c    (drain/record-census! p d {:recipe v :remaining 10 :due due-all})]
    {:proposal prop :version v :census c}))

(deftest a-drain-is-read-from-its-birth-entry
  (with-tmp
    (fn [_]
      (let [d (chartered)
            w (ws/read-ws p d)]
        (is (drain/drain? w))
        (is (not (drain/slice? w)))
        (is (= "wrap-conn deleted" (:exit (drain/charter w))))
        (is (nil? (drain/version w)) "no recipe until the person approves one")))))

(deftest drain-kinds-refused-by-the-generic-append
  (with-tmp
    (fn [_]
      (let [d (chartered)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (ws/append-entry! p d {:kind :census}
                                       (pr-str {:format :census :recipe 2 :remaining 0 :due [] :by :nido}))))))))

(deftest a-recipe-is-only-an-approved-proposal
  (with-tmp
    (fn [_]
      (let [d (chartered)
            prop (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe})]
        (is (nil? (drain/version (ws/read-ws p d))) "a proposal alone is no recipe")
        (is (= [prop] (map :seq (drain/pending-proposals (ws/read-ws p d)))))
        (let [v (drain/approve-recipe! p d prop)
              w (ws/read-ws p d)]
          (is (= v (drain/version w)))
          (is (empty? (drain/pending-proposals w)))
          (is (refused? #(drain/approve-recipe! p d prop)) "approved twice"))))))

(deftest a-census-cites-the-current-recipe
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)]
        (is (= census (:seq (drain/newest-census (ws/read-ws p d)))))
        (is (refused? #(drain/record-census! p d {:recipe (dec version) :remaining 3 :due due-all})))))))

(deftest a-record-in-hand-is-read-without-reading-the-workstream-again
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            w     (ws/read-ws p d)
            reads (atom 0)
            read-ws ws/read-ws]
        (with-redefs [ws/read-ws (fn [& args] (swap! reads inc) (apply read-ws args))]
          (is (= version (drain/version w)))
          (is (= census (:seq (drain/newest-census w))))
          (is (= [census] (map :seq (drain/censuses w))))
          (is (empty? (drain/plans w))))
        (is (zero? @reads) "a brief folds one record hundreds of times for each slice")))))

(deftest no-slice-without-recipe-and-census
  (with-tmp
    (fn [_]
      (let [d (chartered)]
        (testing "no recipe"
          (is (= "the drain has no recipe" (drain/startable (ws/read-ws p d) 99))))
        (let [prop (drain/propose-recipe! p d {:reason "r" :recipe a-recipe})
              v    (drain/approve-recipe! p d prop)]
          (testing "a recipe but no census under it"
            (is (= "the drain has no census under its current recipe" (drain/startable (ws/read-ws p d) 99)))
            (let [before (count (ws/list-ids p))]
              (is (refused? #(drain/start-slice! p d 99 :nido)))
              (is (= before (count (ws/list-ids p))) "refused before any workstream is made")))
          (let [c (drain/record-census! p d {:recipe v :remaining 5 :due due-all})
                plan (drain/plan-slice! p d {:instances ["g@quiz"] :rests-on [] :census c})
                s (drain/start-slice! p d plan :nido)
                sw (ws/read-ws p s)
                dw (ws/read-ws p d)]
            (is (drain/slice? sw))
            (is (= d (drain/drain-of sw)))
            (is (= v (drain/slice-version sw)))
            (is (= [s] (map :ws-id (drain/slices dw))) "the drain lists its slice from its own ledger")
            (is (empty? (drain/open-plans dw)) "the start consumed the plan")
            (is (refused? #(drain/start-slice! p d plan :nido)) "a consumed plan starts nothing")))))))

(deftest plans-are-made-from-the-newest-census
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            newer (drain/record-census! p d {:recipe version :remaining 9 :due due-all})]
        (is (refused? #(drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census})))
        (let [a (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census newer})
              b (drain/plan-slice! p d {:instances ["g@b"] :rests-on [a] :start :on-top :census newer})
              b2 (drain/plan-slice! p d {:instances ["g@b" "g@b2"] :rests-on [a] :census newer :replaces b})]
          (is (= {a :open b :replaced b2 :open}
                 (into {} (map (juxt :seq :state)) (drain/plans (ws/read-ws p d)))))
          (drain/withdraw-plan! p d b2 "folded into a")
          (is (= [a] (map :seq (drain/open-plans (ws/read-ws p d)))))
          (is (refused? #(drain/withdraw-plan! p d b2 "again"))))))))

(deftest a-plan-is-a-batch-of-due-instances
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)]
        (is (refused? #(drain/plan-slice! p d {:instances ["g@nowhere"] :rests-on [] :census census}))
            "an instance the census does not read due is no batch's")
        (drain/plan-slice! p d {:instances ["g@a" "g@b"] :rests-on [] :census census})
        (is (= ["g@a" "g@b"] (:instances (first (drain/plans (ws/read-ws p d))))))))))

(deftest misfits-are-of-instances-and-answered-by-d7
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:instances ["g@a" "g@b" "g@c"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)]
        (is (refused? #(drain/record-misfit! p d {:slice s :instance "g@d" :note "not mine"}))
            "an instance its batch does not hold")
        (is (refused? #(drain/record-misfit! p d {:slice "ws-not-a-slice" :instance "g@a" :note "y"})))
        (let [m (drain/record-misfit! p d {:slice s :instance "g@a" :note "job shape"})]
          (is (= [m] (map :seq (drain/open-misfits (ws/read-ws p d)))))
          (testing "a move answer cites a move of that instance"
            (is (refused? #(drain/answer-misfit! p d m {:as :moved :move 1})))
            (is (refused? #(drain/answer-misfit! p d m {:as :proposed})) "a legacy answer is never written")
            (is (refused? #(drain/answer-misfit! p d m {:as :carved})))
            (let [other (drain/move-instance! p d {:instance "g@b" :from a :to :out})]
              (is (refused? #(drain/answer-misfit! p d m {:as :moved :move other})) "a move of another instance"))
            (let [mv (drain/move-instance! p d {:instance "g@a" :from a :to :closing})]
              (drain/answer-misfit! p d m {:as :moved :move mv})
              (is (empty? (drain/open-misfits (ws/read-ws p d)))))))
        (testing "a design change cites a :design entry of the drain"
          (let [m2 (drain/record-misfit! p d {:slice s :instance "g@c" :note "again"})]
            (is (refused? #(drain/answer-misfit! p d m2 {:as :design-change :design 1})) "entry 1 is the charter")
            (drain/answer-misfit! p d m2 {:as :disputed :rebuttal "r-1"})
            (is (= {:as :disputed :rebuttal "r-1"} (:answer (last (drain/misfits (ws/read-ws p d))))))
            (testing "the ruling on a slice's instance is the newest answer to its misfits, while that disputes it"
              (is (= {"g@c" "r-1"} (drain/rulings (ws/read-ws p d) s)))
              (is (= {} (drain/rulings (ws/read-ws p d) "ws-other")) "never another slice's")
              (let [m3 (drain/record-misfit! p d {:slice s :instance "g@c" :note "once more"})]
                (is (= {"g@c" "r-1"} (drain/rulings (ws/read-ws p d) s)) "an open misfit answers nothing yet")
                (drain/answer-misfit! p d m3 {:as :escalated :asks "Is g@c in the claim?"})
                (is (= {} (drain/rulings (ws/read-ws p d) s)) "a later answer that disputes nothing ends it"))
              (testing "newest by when it was answered, not by when its misfit was met"
                (let [older (drain/record-misfit! p d {:slice s :instance "g@c" :note "first met"})
                      newer (drain/record-misfit! p d {:slice s :instance "g@c" :note "met after"})]
                  (drain/answer-misfit! p d newer {:as :escalated :asks "Does g@c hold?"})
                  (is (= {} (drain/rulings (ws/read-ws p d) s)))
                  (drain/answer-misfit! p d older {:as :disputed :rebuttal "r-2"})
                  (is (= {"g@c" "r-2"} (drain/rulings (ws/read-ws p d) s))))))))))))

(deftest a-ruling-reads-as-what-the-rebuttal-it-cites-says
  ;; [a-ruling-is-weighed-never-obeyed]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:instances ["g@a" "g@b" "g@c"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)
            rb (fn [id text] {:id id :aim "g@a" :against :truth :by "coordinator" :at (java.util.Date. 1) :text text})
            dispute! (fn [instance said]
                       (drain/answer-misfit! p d (drain/record-misfit! p d {:slice s :instance instance :note "n"})
                                             {:as :disputed :rebuttal said}))]
        (rf/write-records! p d [(rb "r-1" "regions.edn lists a under Domain.")])
        (rf/write-project-records! p "a-run" [(rb "r-9" "home.edn says so.")])
        (dispute! "g@a" "r-1")
        (dispute! "g@b" "Not in the claim (r-9).")
        (dispute! "g@c" "bands.clj places it elsewhere.")
        (is (= {"g@a" "regions.edn lists a under Domain."
                "g@b" "Not in the claim (r-9).\n    r-9 reads: home.edn says so."
                "g@c" "bands.clj places it elsewhere."}
               (drain/rulings (ws/read-ws p d) s))
            "an id reads as its record's text; the coordinator's own words stand, what they cite after them")))))

(defn- escalatable
  "A drain with an open misfit at g@a: [drain misfit-seq slice]."
  []
  (let [d (chartered)
        {:keys [census]} (with-recipe-and-census d)
        a (drain/plan-slice! p d {:instances ["g@a" "g@b"] :rests-on [] :census census})
        s (drain/start-slice! p d a :nido)]
    [d (drain/record-misfit! p d {:slice s :instance "g@a" :note "job shape"}) s]))

(defn- entry [d n] (ws/entry-at-seq p d n))

(deftest an-escalated-misfit-raises-a-blocker-its-answer-cites
  (with-tmp
    (fn [_]
      (let [[d m s] (escalatable)
            q  "Should g@a's job shape be in the claim?"
            n  (drain/answer-misfit! p d m {:as :escalated :asks q})
            answered (entry d n)
            b  (entry d (:blocker answered))]
        (testing "an-escalated-misfit-raises-a-blocker: on the drain, asking s, naming instance, slice and note"
          (is (= :blocker (:format b)))
          (is (= q (:needs b)))
          (is (every? #(str/includes? (:summary b) %) ["g@a" s "job shape"])))
        (testing "an-escalated-answer-cites-its-blocker: the blocker appended just before it"
          (is (= (dec n) (:blocker answered)))
          (is (= {:as :escalated :asks q} (:answer answered))))
        (is (empty? (drain/open-misfits (ws/read-ws p d))) "the misfit itself is answered")))))

(deftest a-refused-escalation-appends-nothing
  (with-tmp
    (fn [_]
      (let [[d m] (escalatable)
            before (count (:entries (ws/read-ws p d)))]
        (is (thrown? Exception (drain/answer-misfit! p d m {:as :escalated :asks "not a question"}))
            "a blocker's question ends in '?'")
        (is (thrown? Exception (drain/answer-misfit! p d m {:as :escalated :asks ""})))
        (is (refused? #(drain/answer-misfit! p d 999 {:as :escalated :asks "Why?"})) "no open misfit 999")
        (let [w (ws/read-ws p d)]
          (is (= before (count (:entries w))) "neither a :blocker nor a :misfit-answered")
          (is (empty? (drain/open-escalations w)))
          (is (= [m] (map :seq (drain/open-misfits w))) "the misfit stays open"))))))

(deftest an-escalated-misfit-stays-open-until-answered
  ;; The reported case: a misfit escalated, then the brief read "Open escalations: none".
  (with-tmp
    (fn [_]
      (let [[d m] (escalatable)
            q  "Should g@a's job shape be in the claim?"
            n  (drain/answer-misfit! p d m {:as :escalated :asks q})
            b  (:blocker (entry d n))]
        (is (= [b] (map :seq (drain/open-escalations (ws/read-ws p d)))))
        (is (str/includes? (lane/coordinator-brief p d) (str "Open escalations: " q)))
        (testing "a later append on the drain does not close it"
          (drain/record-misfit! p d {:slice (:slice (entry d m)) :instance "g@b" :note "other"})
          (is (= [b] (map :seq (drain/open-escalations (ws/read-ws p d))))))
        (ws/append-entry! p d {:kind :blocker-answered}
                          (pr-str {:format :blocker-answered :blocker-seq b :summary "yes, widen the claim"}))
        (is (empty? (drain/open-escalations (ws/read-ws p d))) "the person's answer closes it")
        (is (str/includes? (lane/coordinator-brief p d) "Open escalations: none"))))))

(deftest a-move-takes-an-instance-off-a-batch-and-never-unbinds-it
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            n (drain/plan-slice! p d {:instances ["g@a" "g@b" "g@c" "g@d"] :rests-on [] :census census})
            o (drain/plan-slice! p d {:instances ["g@x" "g@c"] :rests-on [] :census census})
            plan #(first (filter (fn [x] (= % (:seq x))) (drain/plans (ws/read-ws p d))))
            held #(drain/batch-held (ws/read-ws p d) (plan %))]
        (is (= ["g@a" "g@b" "g@c" "g@d"] (held n)))
        (drain/move-instance! p d {:instance "g@c" :from n :to {:plan o}})
        (is (= ["g@a" "g@b" "g@d"] (held n)) "moved to another plan naming it")
        (is (= ["g@x" "g@c"] (held o)) "the plan it moved to holds it")
        (drain/move-instance! p d {:instance "g@d" :from n :to :out})
        (is (= ["g@a" "g@b"] (held n)) "moved out of every batch")
        (drain/move-instance! p d {:instance "g@x" :from o :to :closing})
        (is (= ["g@a" "g@b"] (held n)) "a move off another plan takes nothing off this one")
        (testing "refusals"
          (is (refused? #(drain/move-instance! p d {:instance "g@d" :from n :to :out})) "n no longer holds it")
          (is (refused? #(drain/move-instance! p d {:instance "g@a" :from n :to {:plan o}})) "o does not name it")
          (is (refused? #(drain/move-instance! p d {:instance "g@nowhere" :to :out})) "due nowhere"))
        (testing "a move never unbinds: the census still reads it due, and it is residue"
          (drain/start-slice! p d n :nido)
          (is (some #{"g@d"} (drain/unbatched p (ws/read-ws p d))))
          (is (= :out (get (drain/moved-to (ws/read-ws p d)) "g@d")))
          (is (some #{"g@d"} (drain/moved-out-due (ws/read-ws p d)))))))))

(deftest a-clearance-names-nothing-left-behind
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census}) :nido)]
        (drain/clear-slice! p d s)
        (is (drain/cleared? (ws/read-ws p d) s))
        (is (refused? #(drain/clear-slice! p d "ws-not-a-slice")))))))

(deftest a-return-withdraws-the-clearance-and-grants-nothing
  ;; [a-return-withdraws-the-clearance] [a-return-is-the-coordinators-word-and-no-grant]
  ;; [no-landing-requested-without-a-standing-clearance]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s  (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census}) :nido)
            s2 (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@b"] :rests-on [] :census census}) :nido)
            w  #(ws/read-ws p d)]
        (drain/grant-autonomy! p d)
        (drain/clear-slice! p d s)
        (drain/clear-slice! p d s2)
        (let [before (count (:entries (w)))]
          (doseq [blank ["" "  \n" nil]]
            (is (refused? #(drain/return-slice! p d s blank)) "a blank note"))
          (is (= before (count (:entries (w)))) "and a refusal appends nothing"))
        (let [n (drain/return-slice! p d s " state the PR body's claims\n")]
          (is (= {:format :slice-returned :slice s :note "state the PR body's claims" :by :coordinator}
                 (dissoc (ws/entry-at-seq p d n) :seq :at)))
          (is (= [n] (map :seq (drain/standing-returns (w) s)))))
        (is (not (drain/cleared? (w) s)))
        (is (drain/cleared? (w) s2) "another slice's clearance stands")
        (is (refused? #(drain/grant-landing! p d {:slice s})) "nido requests no landing on a withdrawn clearance")
        (is (= :slice-started (drain/slice-position p (ws/read-ws p s))) "placed as an uncleared slice is")
        (drain/clear-slice! p d s)
        (is (drain/cleared? (w) s) "cleared again")
        (is (empty? (drain/standing-returns (w) s)))
        (is (int? (drain/grant-landing! p d {:slice s})))
        (testing "a return is the coordinator's record alone"
          (is (thrown? clojure.lang.ExceptionInfo
                       (ws/append-entry! p d {:kind :slice-returned}
                                         (pr-str {:format :slice-returned :slice s :note "x" :by :coordinator}))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (report/validate-event :slice-returned {:format :slice-returned :slice s :note "x" :by :person})))
          (is (thrown? clojure.lang.ExceptionInfo
                       (report/validate-event :slice-returned {:format :slice-returned :slice s :note "x" :by :coordinator
                                                               :grants [:merge]}))))))))

(deftest only-an-open-slice-not-landing-is-returned
  ;; [only-an-open-slice-not-landing-is-returnable]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            start  #(drain/start-slice! p d (drain/plan-slice! p d {:instances [%] :rests-on [] :census census}) :nido)
            why    #(drain/unreturnable p (ws/read-ws p d) %)
            s      (start "g@a")
            closed (start "g@b")]
        (is (nil? (why s)))
        (is (str/includes? (why "ws-other") "no slice of"))
        (ws/append-entry! p closed {:kind :closed} (pr-str {:format :closed :outcome :dropped :note "given up"}))
        (is (str/includes? (why closed) "is closed"))
        (is (refused? #(drain/return-slice! p d closed "more")))
        (testing "a landing under way, whoever granted it, refuses it; a failed one does not"
          (units/open-unit! p s "u1" {:session "s1"})
          (client/command! (client/ws-key p s) "g1" {:command :give-grant :grant :merge :by "person"})
          (is (str/includes? (why s) "landing is under way"))
          (is (refused? #(drain/return-slice! p d s "more")))
          (ws/append-entry! p s {:kind :landing} (pr-str {:format :landing :step :refused :words "conflict"}))
          (is (nil? (why s))))
        (testing "a slice whose unit merged has landed, before its ledger says so"
          (with-redefs [ws/units (constantly [{:id "u1" :merged? true :granted? false}])]
            (is (str/includes? (why s) "has landed"))))
        (testing "a closed drain returns nothing"
          (ws/append-entry! p d {:kind :closed} (pr-str {:format :closed :outcome :dropped :note "stopped"}))
          (is (refused? #(drain/return-slice! p d s "more"))))))))

(deftest a-slice-or-drain-closed-in-the-core-alone-is-not-returnable
  ;; [only-an-open-slice-not-landing-is-returnable]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            start #(drain/start-slice! p d (drain/plan-slice! p d {:instances [%] :rests-on [] :census census}) :nido)
            why   #(drain/unreturnable p (ws/read-ws p d) %)
            drop! (fn [id]
                    (is (not (:refused (client/command! (client/ws-key p id) (str "drop-" id)
                                                        {:command :close-workstream :outcome :dropped}))))
                    (is (nil? (ws/closure (ws/read-ws p id))) "its ledger does not say so yet"))
            s     (start "g@a")
            other (start "g@b")]
        (drop! s)
        (is (= (str s " is closed") (why s)))
        (is (refused? #(drain/return-slice! p d s "more")))
        (is (nil? (why other)))
        (drop! d)
        (is (= (str d " is closed") (why other)))
        (is (refused? #(drain/return-slice! p d other "more")))))))

(deftest the-exit-is-every-instance-live-or-exempt
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version]} (with-recipe-and-census d)]
        (is (not (drain/exit-holds? (ws/read-ws p d))))
        (is (refused? #(drain/observe-exit! p d :person)) "census still reads instances due")
        (drain/record-census! p d {:recipe version :remaining 0 :bound 3 :due []
                                   :exempt [{:instance "g@q" :why "the design does not ask the claim of it"}]})
        (is (drain/exit-holds? (ws/read-ws p d)) "an exempt instance does not hold the drain open")
        (drain/observe-exit! p d :person)
        (is (= :person (:by (drain/exit-observed (ws/read-ws p d)))))))))

(deftest a-slice-given-up-on-holds-no-instance
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census}) :nido)]
        (is (not (some #{"g@a"} (drain/unbatched p (ws/read-ws p d)))) "a started batch holds it")
        (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "given up"}))
        (is (some #{"g@a"} (drain/unbatched p (ws/read-ws p d))) "closed without landing: residue again")))))

(deftest a-slice-the-core-alone-holds-dropped-holds-no-instance
  ;; [residue-is-derived]: a Drop closes a slice in the core before its ledger says so
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census}) :nido)
            residue? #(boolean (some #{"g@a"} (drain/unbatched p (ws/read-ws p d))))]
        (is (not (residue?)))
        (with-redefs [ws/shut? (fn [_ id] (= id s))]
          (is (residue?))
          (testing "but one the core closed as a phase's landing holds its own until its ledger is closed"
            (let [n (phases/two-phased! p s)]
              (reviews/review! p s :converged)
              (phases/merged! p s n)
              (is (not (residue?))))))))))

;; ── positions, proposals, rejection, the exempt list ───────────────────────

(deftest positions-are-read-in-record-drain
  (with-tmp
    (fn [_]
      (let [d (unclaimed)
            at #(drain/drain-position p (ws/read-ws p d))
            standing #(drain/drain-standing (ws/read-ws p d))]
        (is (= :claim-owed (at) (standing)) "the claim comes first")
        (is (refused? #(drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe}))
            "no recipe before an approved claim")
        (claimed! p d)
        (is (= :drain-chartered (at) (standing)))
        (let [prop (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe})]
          (is (= :recipe-proposed (at)) "a pending proposal outranks the standing")
          (is (= :drain-chartered (standing)) "the standing reads beneath the proposal")
          (let [v (drain/approve-recipe! p d prop)]
            (is (= :awaiting-census (at) (standing)))
            (drain/record-census! p d {:recipe v :remaining 3 :due due-all})
            (is (= :draining (at) (standing)))
            (drain/record-census! p d {:recipe v :remaining 0 :due []})
            (is (= :drain-exhausted (at) (standing)))))))))

(deftest a-slice-position-follows-its-records
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s   (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@quiz"] :rests-on [] :census census}) :nido)
            pos #(drain/slice-position p (ws/read-ws p s))]
        (is (= :slice-started (pos)))
        (ws/append-entry! p s {:kind :implementation-completed}
                          (pr-str {:format :implementation-completed :summary "done" :artifacts []}))
        (is (= :slice-implemented (pos)) "implemented, never read as started")
        (drain/clear-slice! p d s)
        (is (= :slice-cleared (pos)))))))

(deftest a-proposal-is-rejected-with-a-reason
  (with-tmp
    (fn [_]
      (let [d    (chartered)
            {:keys [version]} (with-recipe-and-census d)
            prop (drain/propose-recipe! p d {:reason "widen" :recipe a-recipe})]
        (is (= [prop] (map :seq (drain/pending-proposals (ws/read-ws p d)))))
        (is (refused? #(drain/reject-proposal! p d version "no")) "a :recipe is no proposal")
        (drain/reject-proposal! p d prop "too broad")
        (let [w  (ws/read-ws p d)
              by (into {} (map (juxt :seq identity)) (drain/proposals w))]
          (is (empty? (drain/pending-proposals w)) "no longer pending")
          (is (= :rejected (:standing (by prop))))
          (is (= "too broad" (:rejection (by prop))))
          (is (= :approved (:standing (first (drain/proposals w)))))
          (is (= :drain-chartered (drain/drain-standing (ws/read-ws p (chartered))))))
        (is (refused? #(drain/reject-proposal! p d prop "again")) "a proposal not pending is refused")
        (is (refused? #(drain/approve-recipe! p d prop)) "a rejected proposal is approved no more")))))

(deftest an-older-proposal-is-passed-over
  (with-tmp
    (fn [_]
      (let [d  (chartered)
            p1 (drain/propose-recipe! p d {:reason "one" :recipe a-recipe})
            p2 (drain/propose-recipe! p d {:reason "two" :recipe a-recipe})]
        (drain/approve-recipe! p d p2)
        (is (= {p1 :passed-over p2 :approved}
               (into {} (map (juxt :seq :standing)) (drain/proposals (ws/read-ws p d)))))))))

(deftest a-census-carries-its-exempt-instances
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            with  (drain/record-census! p d {:recipe version :remaining 2 :due due-all
                                             :exempt [{:instance "g@a.b" :why "generated"}]})
            empty (drain/record-census! p d {:recipe version :remaining 1 :due due-all :exempt []})
            by    (into {} (map (juxt :seq identity)) (drain/censuses (ws/read-ws p d)))]
        (is (= [] (:exempt (by census))) "every reading carries its exempt list")
        (is (= [{:instance "g@a.b" :why "generated"}] (:exempt (by with))))
        (is (= [] (:exempt (by empty))) "an empty list reports none exempt")
        (is (thrown? clojure.lang.ExceptionInfo
                     (drain/record-census! p d {:recipe version :remaining 1 :due due-all
                                                :exempt [{:instance "g@x"}]}))
            "an exempt entry without its why is refused")))))

(deftest misfits-and-recipes-are-read-whole
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version proposal]} (with-recipe-and-census d)
            w (ws/read-ws p d)]
        (is (= [version] (map :seq (drain/recipes w))))
        (is (= proposal (:proposal (first (drain/recipes w)))))
        (is (= [] (drain/misfits w)))))))

;; ── the mode, and nido's landing requests ───────────────────────────────────

(deftest a-drains-mode-is-the-persons-and-of-its-claim
  ;; [drain-mode-is-the-persons] autonomy is granted on the claim, and lapses only when it changes
  (with-tmp
    (fn [_]
      (let [d (unclaimed)]
        (is (= {:mode :supervised} (drain/autonomy (ws/read-ws p d))) "every drain starts supervised")
        (is (refused? #(drain/grant-autonomy! p d)) "no claim to trust yet")
        (is (refused? #(drain/revoke-autonomy! p d)) "nothing granted to revoke")
        (claimed! p d)
        (is (refused? #(drain/grant-autonomy! p d)) "no recipe version to run yet")
        (let [{:keys [version]} (with-recipe-and-census d)
              claim (:seq (drain/claim-approval (ws/read-ws p d)))]
          (drain/grant-autonomy! p d)
          (is (= {:mode :autonomous :version version :claim claim} (drain/autonomy (ws/read-ws p d))))
          (is (= {:claim claim :recipe version :by :person}
                 (select-keys (last (ws/entries-of p d :autonomy-granted)) [:claim :recipe :by])))
          (is (refused? #(drain/grant-autonomy! p d)) "autonomous already")
          (testing "a recipe change the person signs off keeps the drain autonomous"
            (let [v2 (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "widen" :recipe a-recipe}))]
              (is (= {:mode :autonomous :version v2 :claim claim} (drain/autonomy (ws/read-ws p d))))))
          (testing "a claim change lapses it, writing nothing more"
            (claimed! p d)
            (let [claim2 (:seq (drain/claim-approval (ws/read-ws p d)))]
              (is (= {:mode :supervised :lapsed-from claim} (drain/autonomy (ws/read-ws p d))))
              (testing "and the person may trust the new claim, or stay supervised"
                (drain/grant-autonomy! p d)
                (is (= claim2 (:claim (drain/autonomy (ws/read-ws p d)))))
                (drain/revoke-autonomy! p d)
                (is (= {:mode :supervised} (drain/autonomy (ws/read-ws p d))))
                (is (refused? #(drain/revoke-autonomy! p d)) "revoked already"))))
          (testing "a grant from before claims, citing only a recipe, has lapsed"
            (with-redefs [entry/parsed-row (fn [_ row] {:format :autonomy-granted :recipe 3 :by :person :seq (:seq row)})]
              (is (= {:mode :supervised :lapsed-from 3}
                     (drain/autonomy {:project p :id "ws-old" :entries [{:seq 1 :kind :autonomy-granted}]})))))
          (testing "a closed drain is granted nothing"
            (ws/append-entry! p d {:kind :closed} (pr-str {:format :closed :outcome :dropped :by :person}))
            (is (refused? #(drain/grant-autonomy! p d)))))))))

(deftest nido-requests-a-slices-landing-at-most-three-times-and-only-autonomous
  ;; [autonomous-pass-grants-cleared-landings] [failed-landing-renewed-to-a-cap]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            plan (drain/plan-slice! p d {:instances ["g@quiz"] :rests-on [] :census census})
            s    (drain/start-slice! p d plan :nido)]
        (is (refused? #(drain/grant-landing! p d {:slice s})) "supervised: the person's")
        (drain/grant-autonomy! p d)
        (is (refused? #(drain/grant-landing! p d {:slice "ws-other"})) "no slice of the drain")
        (is (refused? #(drain/grant-landing! p d {:slice s})) "not cleared")
        (drain/clear-slice! p d s)
        (dotimes [_ 3] (drain/grant-landing! p d {:slice s}))
        (is (refused? #(drain/grant-landing! p d {:slice s})) "a fourth request is refused")
        (let [g (drain/landing-grants p (ws/read-ws p d) s)]
          (is (= 3 (count (:requests g))))
          (is (every? #(= :nido (:by %)) (:requests g)))
          (is (= {:granted? false :under-way? false :failed? false}
                 (select-keys g [:granted? :under-way? :failed?]))
              "no unit holds a grant: no landing under way"))))))

(deftest only-an-autonomous-drain-is-closed-by-nido
  ;; [drain-closes-on-observed-exit]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version]} (with-recipe-and-census d)]
        (drain/record-census! p d {:recipe version :remaining 0 :due []})
        (is (refused? #(drain/observe-exit! p d :nido)) "supervised: the person's close")
        (drain/grant-autonomy! p d)
        (drain/observe-exit! p d :nido)
        (is (= :nido (:by (drain/exit-observed (ws/read-ws p d)))))))))

(deftest a-slices-landing-is-under-way-while-its-held-grant-has-not-failed
  ;; [positions-owed-by-mode] [landing-refusal-marked]: read off the slice's units, never its steps.
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s    (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@quiz"] :rests-on [] :census census}) :nido)
            g    #(drain/landing-grants p (ws/read-ws p d) s)]
        (units/open-unit! p s "u1" {:session "s1"})
        (is (false? (:under-way? (g))))
        (client/command! (client/ws-key p s) "grant-1" {:command :give-grant :grant :merge :by "person"})
        (is (= {:granted? true :grant-by "person" :under-way? true :failed? false}
               (select-keys (g) [:granted? :grant-by :under-way? :failed?])))
        (ws/append-entry! p s {:kind :landing} (pr-str {:format :landing :step :refused :words "conflict"}))
        (is (= {:under-way? false :failed? true} (select-keys (g) [:under-way? :failed?]))
            "a refused step under the grant fails the landing")))))

;; ── the drain's claim ───────────────────────────────────────────────────────

(defn- claim-design!
  "Append to drain `d` the intent and a :design entry stating `generics` through the held design,
   established by the holder `rule`; its seq."
  [d generics]
  (let [first? (not-any? #(= :intent (:kind %)) (:entries (ws/read-ws p d)))]
    (ws/append-entry! p d {:kind :intent}
                      (pr-str (cond-> {:format :intent :goal "Every renderer is pure."
                                       :done-when ["Every renderer is pure."]}
                                (not first?) (assoc :independent true)))))
  (ws/append-entry! p d {:kind :design}
                    (pr-str {:format :design :envisioned true
                             :intent {:seq (count (:entries (ws/read-ws p d)))}
                             :summary "Every renderer is pure." :scope ["app.render"]
                             :serves {} :argue [] :establishes {"rule" [1]}
                             :design (cond-> {:elements {"rule" {:doc "The rule."}}}
                                       (seq generics) (assoc :generics generics))}))
  (count (:entries (ws/read-ws p d))))

(def ^:private pure {"pure" {:doc "The renderer has no side effects." :owner "rule"
                             :select '[(plays ?r ?n)]}})

(deftest a-held-claim-is-folded-into-the-held-design-at-approval
  (with-tmp
    (fn [_]
      (let [d   (unclaimed)
            dsn (claim-design! d pure)]
        (testing "before approval the held design has no generic"
          (is (empty? (:generics (rf/read-design p)))))
        (let [n (drain/approve-claim! p d {:design dsn :held true})]
          (testing "approval folds the claim's delta in now — before any recipe or code — and records it"
            (is (= pure (:generics (rf/read-design p))))
            (is (contains? (:elements (rf/read-design p)) "rule"))
            (is (= ["rule"] (rf/read-standing p))
                "in the same act the generic's holder stands, so its Pattern stays wanted after exit")
            (is (= {:design dsn :held true :seq n}
                   (select-keys (drain/claim-approval (ws/read-ws p d)) [:design :held :seq])))))))))

(deftest a-claim-approval-refuses-what-it-cannot-cite
  (with-tmp
    (fn [_]
      (let [d (chartered)]
        (testing "a seq that is no :design entry"
          (is (refused? #(drain/approve-claim! p d {:design 1 :held true}))))
        (let [bare (claim-design! d nil)]
          (testing "a held design stating no generic: there is nothing to establish, and nothing is folded"
            (is (refused? #(drain/approve-claim! p d {:design bare :held true})))
            (is (empty? (:elements (rf/read-design p))))
            (is (empty? (rf/read-standing p)) "and nothing stands"))
          (testing "neither, or both, of a fold and a commit"
            (is (refused? #(drain/approve-claim! p d {:design bare})))
            (is (refused? #(drain/approve-claim! p d {:design bare :held true :commit "abcdef12"})))))
        (testing "a canvas commit is cited, with no fold"
          (let [dsn (claim-design! d nil)
                n   (drain/approve-claim! p d {:design dsn :commit "abcdef1234"})]
            (is (= "abcdef1234" (:commit (drain/claim-approval (ws/read-ws p d)))))
            (is (empty? (rf/read-standing p)) "a claim cited by commit stands nothing: the canvas keeps it wanted")
            (is (= n (:seq (drain/claim-approval (ws/read-ws p d)))))
            (is (empty? (:elements (rf/read-design p))))))))))

(deftest only-the-claim-that-waits-is-approved
  (with-tmp
    (fn [_]
      (let [d     (unclaimed)
            older (claim-design! d nil)
            dsn   (claim-design! d nil)]
        (is (refused? #(drain/approve-claim! p d {:design older :commit "abcdef1234"})) "a claim a later one replaced")
        (drain/approve-claim! p d {:design dsn :commit "abcdef1234"})
        (is (refused? #(drain/approve-claim! p d {:design dsn :commit "abcdef1234"})) "one approved already")
        (is (= dsn (:design (drain/claim-approval (ws/read-ws p d)))))))))

(deftest approval-is-the-whole-answer-or-a-questions-choice
  (doseq [[questions answer] [[["Approve it?"] "Approve claim #7"] [["Approve it?"] " approve claim #7.\n"]
                              [["Which — mode?" "Approve it?"] "1. Which — mode? — One\n2. Approve it? — Approve claim #7\n   The person's comment on question 2:\n     Go."]]]
    (is (drain/approves-claim? questions answer 7) answer))
  (doseq [[questions answer] [[["Approve it?"] nil] [["Approve it?"] "Approve claim #70"] [["Approve it?"] "Do not approve claim #7"]
                              [["Approve it?"] "Not yet:\nApprove claim #7"] [["Which?"] "1. Which? — Not yet — approve claim #7"]
                              [["Approve it?"] "1. Approve it? — no option chosen\n   The person's comment on question 1:\n     Approve claim #7"]]]
    (is (not (drain/approves-claim? questions answer 7)) answer)))

(deftest a-claim-waiting-on-the-person-places-the-drain
  (with-tmp
    (fn [_]
      (let [d (unclaimed)
            at #(drain/drain-position p (ws/read-ws p d))]
        (let [dsn (claim-design! d nil)]
          (is (= dsn (:seq (drain/pending-claim (ws/read-ws p d)))))
          (is (= :claim-proposed (at)) "envisioned, waiting on the person")
          (drain/approve-claim! p d {:design dsn :commit "abcdef1234"})
          (is (nil? (drain/pending-claim (ws/read-ws p d))))
          (is (= :drain-chartered (at))))
        (drain/propose-recipe! p d {:reason "r" :recipe a-recipe})
        (is (= :recipe-proposed (at)))
        (testing "every proposal cites the claim it is a method for"
          (is (every? :claim (ws/entries-of p d :recipe-proposed))))
        (testing "a newer claim outranks a pending recipe proposal"
          (claim-design! d nil)
          (is (= :claim-proposed (at))))))))

(deftest a-census-is-the-claims-instances-in-a-reading
  (let [reading {:generics [{:generic "pure" :holder "rule" :doc "Every renderer is pure."}
                            {:generic "other" :holder "elsewhere" :doc "Not this drain's."}]
                 :nodes    [{:node "pure@a" :kind :claim :status :live :instance-of "pure"}
                            {:node "pure@b" :kind :claim :status :due :instance-of "pure"
                             :why [{:because :no-valid-evidence}]}
                            {:node "pure@c" :kind :claim :status :due :instance-of "pure"
                             :why [{:because :rebutted :by ["r-9"]}]}
                            {:node "pure@d" :kind :claim :status :unread :instance-of "pure"}
                            {:node "pure@e" :kind :claim :status :moot :instance-of "pure"}
                            {:node "other@a" :kind :claim :status :due :instance-of "other"}
                            {:node "plain" :kind :claim :status :due}]}]
    (is (= {:bound     5
            :remaining 3
            :due       ["pure@b" "pure@c" "pure@d"]
            :exempt    [{:instance "pure@e" :why "the design does not ask the claim of it"}]
            :unbound   []
            :generics  {"pure" "Every renderer is pure."}}
           (drain/census-of reading ["rule"]))
        "only the generics the claim's holders hold; one a review found failing stays due, and only one the design does not ask for is exempt")
    (is (= 0 (:bound (drain/census-of reading []))) "no holder, no instance")
    (testing "an instance the reading flags unbound — it left its role while holding — is named, and
              only of the drain's own generics"
      (is (= ["pure@gone"]
             (:unbound (drain/census-of (assoc reading :flags {:unbound [{:instance "pure@gone" :generic "pure" :held-at 100}
                                                                         {:instance "other@x" :generic "other" :held-at 100}]})
                                        ["rule"])))))))

(deftest a-census-records-the-fabric-laws-the-reading-breaks
  (let [reading {:generics [] :nodes []
                 :laws     [{:structure :fukan.fabric.claim/Claim :law "every claim has an owner" :key :owned
                             :vars ["?c"] :offenders [["a"] ["b"]]}
                            {:structure :fukan.fabric.role/Role :law "a role is played" :undecided :evaluate
                             :reason "boom"}]}]
    (is (= {:broken 1 :undecided 1
            :rows [{:structure "fukan.fabric.claim/Claim" :law "every claim has an owner" :key "owned" :offenders 2}
                   {:structure "fukan.fabric.role/Role" :law "a role is played" :undecided :evaluate}]}
           (:laws (drain/census-of reading ["rule"])))
        "each law's name, and its offenders counted — or how it could not be decided")
    (is (not (contains? (drain/census-of (assoc reading :laws []) ["rule"]) :laws))
        "every law held: no :laws at all")
    (is (not (contains? (drain/census-of (dissoc reading :laws) ["rule"]) :laws))
        "a reading from a fukan with no laws: none")))

(deftest an-instance-of-a-changed-claim-is-retired-not-unbound
  ;; CR: :unbound is a fix taking a player out of an UNCHANGED role; an instance that stopped being
  ;; produced because the person approved a claim change went with the old claim
  (let [reading {:generics [{:generic "pure" :holder "rule" :doc "Pure."}]
                 :nodes    []
                 :flags    {:unbound [{:instance "pure@fixed" :generic "pure" :held-at 300}
                                      {:instance "pure@old-claim" :generic "pure" :held-at 100}
                                      {:instance "pure@unknown" :generic "pure"}]}}]
    (is (= ["pure@fixed"] (:unbound (drain/census-of reading ["rule"] 200)))
        "held after the newest approval: the role lost it to a fix")
    (is (= ["pure@fixed" "pure@old-claim"] (:unbound (drain/census-of reading ["rule"])))
        "with no approval instant, every instance held at a known instant counts")
    (is (= [] (:unbound (drain/census-of reading [] 200))) "no holder, nothing unbound")
    (is (not-any? #{"pure@unknown"} (:unbound (drain/census-of reading ["rule"] 200)))
        "a held verdict at no known instant is not newer than the approval: never unbound")))

(deftest an-instance-whose-element-is-gone-is-absent-not-unbound
  (let [reading {:generics [{:generic "pure" :holder "rule" :doc "Pure."}]
                 :nodes    []
                 :whole-code? true
                 :flags    {:unbound [{:instance "pure@deleted" :generic "pure" :held-at 300 :element :absent}
                                      {:instance "pure@fixed" :generic "pure" :held-at 300 :element :present}
                                      {:instance "pure@unread" :generic "pure" :held-at 300 :element :unread}
                                      {:instance "pure@unsaid" :generic "pure" :held-at 300}
                                      {:instance "pure@old-claim" :generic "pure" :held-at 100 :element :absent}
                                      {:instance "other@deleted" :generic "other" :held-at 300 :element :absent}]}}
        of      #(select-keys (drain/census-of % ["rule"] 200) [:unbound :absent])
        all     ["pure@deleted" "pure@fixed" "pure@unread" "pure@unsaid"]]
    (is (= {:unbound ["pure@fixed" "pure@unread" "pure@unsaid"] :absent ["pure@deleted"]} (of reading))
        "only one the reading says is gone, of the drain's own generics and its current claim")
    (testing "a reading not said to hold the whole code tells nothing gone"
      (is (= {:unbound all} (of (assoc reading :whole-code? false))))
      (is (= {:unbound all} (of (dissoc reading :whole-code?)))))
    (testing "a fukan that says nothing of the element leaves every one unbound"
      (is (= {:unbound all}
             (of (update-in reading [:flags :unbound] (partial mapv #(dissoc % :element)))))))))

(deftest an-absent-instance-holds-no-drain-open
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version]} (with-recipe-and-census d)
            census! #(drain/record-census! p d (merge {:recipe version :remaining 0 :bound 3 :due [] :exempt []} %))]
        (census! {:absent ["g@deleted"] :unbound ["g@left"]})
        (is (not (drain/exit-holds? (ws/read-ws p d))) "one still unbound holds it")
        (census! {:absent ["g@deleted"]})
        (let [w (ws/read-ws p d)]
          (is (= ["g@deleted"] (:absent (drain/newest-census w))) "still named")
          (is (drain/exit-holds? w))
          (is (= :drain-exhausted (drain/drain-standing w)))
          (is (empty? (drain/newly-unbound w))))
        (census! {:absent ["g@deleted"] :remaining 1 :due ["g@renamed"]})
        (is (not (drain/exit-holds? (ws/read-ws p d))) "a renamed player is due under its new name")))))

(deftest an-unbound-instance-holds-the-drain-open
  ;; CR decision 3: an unstable role means the claim no longer says what was drained
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version]} (with-recipe-and-census d)]
        (drain/record-census! p d {:recipe version :remaining 0 :bound 3 :due [] :exempt [] :unbound ["g@left"]})
        (is (not (drain/exit-holds? (ws/read-ws p d))))
        (is (= :draining (drain/drain-standing (ws/read-ws p d))) "never exhausted while one is unbound")
        (is (= ["g@left"] (drain/newly-unbound (ws/read-ws p d))))
        (is (refused? #(drain/observe-exit! p d :person)))
        (drain/record-census! p d {:recipe version :remaining 0 :bound 3 :due [] :exempt [] :unbound ["g@left"]})
        (is (empty? (drain/newly-unbound (ws/read-ws p d))) "named once, when it first reads unbound")
        (drain/record-census! p d {:recipe version :remaining 0 :bound 2 :due [] :exempt []})
        (is (drain/exit-holds? (ws/read-ws p d)) "the role restated, it holds")
        (is (= :drain-exhausted (drain/drain-standing (ws/read-ws p d))))))))

;; ── the graduation of a computed generic (D9) ──────────────────────────────

(deftest a-census-names-the-computed-generics
  (let [reading {:generics [{:generic "pure" :holder "rule" :doc "Pure." :source "computed"}
                            {:generic "lean" :holder "rule" :doc "Lean." :source "judged"}
                            {:generic "tidy" :holder "rule" :doc "Tidy."}
                            {:generic "other" :holder "elsewhere" :doc "Not this drain's." :source "computed"}]
                 :nodes    [{:node "pure@a" :kind :claim :status :live :instance-of "pure" :computed true}
                            {:node "tidy@a" :kind :claim :status :live :instance-of "tidy" :computed true}
                            {:node "lean@a" :kind :claim :status :live :instance-of "lean"}]}]
    (is (= ["pure" "tidy"] (:computed (drain/census-of reading ["rule"])))
        "computed by its generic row's :source, or by an instance row; only the drain's own generics")
    (is (not (contains? (drain/census-of (update reading :generics #(remove (comp #{"pure" "tidy"} :generic) %))
                                         ["rule"])
                        :computed))
        "a claim of judged generics carries no :computed")))

(defn- exhausted!
  "Drain `d` with a recipe and a census reading zero that names `computed`; the recipe version."
  [d computed]
  (let [{:keys [version]} (with-recipe-and-census d)]
    (drain/record-census! p d (cond-> {:recipe version :remaining 0 :bound 2 :due [] :exempt []}
                                (seq computed) (assoc :computed computed)))
    version))

(deftest a-canvas-drain-with-a-computed-generic-owes-its-graduation
  (with-tmp
    (fn [_]
      (let [d (chartered)
            v (exhausted! d ["pure"])
            w #(ws/read-ws p d)]
        (is (drain/exit-holds? (w)))
        (is (= ["pure"] (drain/graduation-owed (w))))
        (testing "the exit is refused until the graduation is given"
          (is (refused? #(drain/observe-exit! p d :person)))
          (is (= :graduation-owed (try (drain/observe-exit! p d :person) nil
                                       (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
        (testing "the graduation removes the generic from the reading, and it is still owed"
          (drain/record-census! p d {:recipe v :remaining 0 :bound 0 :due [] :exempt []})
          (is (= ["pure"] (drain/graduation-owed (w)))))
        (testing "given to the close, the observation names it"
          (let [n (drain/observe-exit! p d :person "9a9a9a9a")]
            (is (= "9a9a9a9a" (:graduated (ws/entry-at-seq p d n))))))))))

(deftest a-recorded-graduation-lets-the-drain-close
  (with-tmp
    (fn [_]
      (let [d (chartered)
            _ (exhausted! d ["pure"])
            w #(ws/read-ws p d)]
        (drain/grant-autonomy! p d)
        (is (refused? #(drain/observe-exit! p d :nido)) "nido's close too, until it is recorded")
        (let [g (drain/record-graduation! p d "7b7b7b7b")]
          (is (= {:commit "7b7b7b7b" :generics ["pure"] :seq g}
                 (select-keys (drain/graduation (w)) [:commit :generics :seq]))))
        (is (empty? (drain/graduation-owed (w))))
        (is (refused? #(drain/record-graduation! p d "7b7b7b7b")) "a drain owing none records none")
        (let [n (drain/observe-exit! p d :nido)]
          (is (= "7b7b7b7b" (:graduated (ws/entry-at-seq p d n))) "the observation names the recorded commit"))))))

(deftest a-graduation-settles-only-the-generics-it-names
  (with-tmp
    (fn [_]
      (let [d (chartered)
            v (exhausted! d ["pure"])
            w #(ws/read-ws p d)]
        (drain/record-graduation! p d "7b7b7b7b")
        (drain/record-census! p d {:recipe v :remaining 0 :bound 2 :due [] :exempt [] :computed ["pure" "tidy"]})
        (is (= ["tidy"] (drain/graduation-owed (w))) "one first read computed after it is owed still")
        (is (refused? #(drain/observe-exit! p d :person)))
        (drain/record-graduation! p d "8c8c8c8c")
        (is (= ["tidy"] (:generics (drain/graduation (w)))))
        (is (empty? (drain/graduation-owed (w))))
        (is (= "7b7b7b7b, 8c8c8c8c" (:graduated (ws/entry-at-seq p d (drain/observe-exit! p d :person))))
            "the observation names each commit")))))

(deftest a-graduation-records-only-what-was-checked
  (with-tmp
    (fn [_]
      (let [d (chartered)
            v (exhausted! d ["pure"])
            w #(ws/read-ws p d)]
        ;; the commit was checked to replace pure; tidy is first read computed after the check
        (drain/record-census! p d {:recipe v :remaining 0 :bound 2 :due [] :exempt [] :computed ["pure" "tidy"]})
        (testing "the coordinator's record takes only the generics checked"
          (drain/record-graduation! p d "7b7b7b7b" ["pure"])
          (is (= ["pure"] (:generics (drain/graduation (w)))))
          (is (= ["tidy"] (drain/graduation-owed (w))))
          (is (refused? #(drain/record-graduation! p d "7b7b7b7b" ["pure"])) "none checked is owed"))
        (testing "the person's close is refused for a generic its commit was not checked for"
          (is (= :graduation-owed (try (drain/observe-exit! p d :person "9a9a9a9a" []) nil
                                       (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
          (is (pos-int? (drain/observe-exit! p d :person "9a9a9a9a" ["tidy"]))))))))

(deftest a-drain-owing-a-graduation-is-not-placed-for-the-drain-pass
  ;; [stall-needs-you-as-error-four-waits]: :drain-closing waits on nido's drain pass, which does
  ;; not close a drain owing a graduation — so such a drain is not placed there
  (with-tmp
    (fn [_]
      (let [d  (chartered)
            _  (exhausted! d ["pure"])
            at #(drain/drain-position p (ws/read-ws p d))]
        (drain/grant-autonomy! p d)
        (is (= :drain-exhausted (at)) "owing its graduation: the person's, not the drain pass's")
        (drain/record-graduation! p d "7b7b7b7b")
        (is (= :drain-closing (at)) "recorded, nido's drain pass closes it")))))

(deftest a-drain-owing-no-graduation-closes-as-before
  (with-tmp
    (fn [_]
      (testing "a canvas drain with no computed generic"
        (let [d (chartered)]
          (exhausted! d nil)
          (is (empty? (drain/graduation-owed (ws/read-ws p d))))
          (is (refused? #(drain/observe-exit! p d :person "9a9a9a9a")) "and is given none")
          (is (nil? (:graduated (ws/entry-at-seq p d (drain/observe-exit! p d :person)))))))
      (testing "a held design: its guard stays judged, whatever the census reads computed"
        (let [d   (unclaimed)
              dsn (claim-design! d pure)]
          (drain/approve-claim! p d {:design dsn :held true})
          (exhausted! d ["pure"])
          (is (empty? (drain/graduation-owed (ws/read-ws p d))))
          (is (pos-int? (drain/observe-exit! p d :person))))))))

(deftest the-graduation-is-planned-as-a-slice-of-its-graduation-claims
  (with-tmp
    (fn [_]
      (let [d (chartered)
            _ (exhausted! d nil)
            c (:seq (drain/newest-census (ws/read-ws p d)))]
        (is (refused? #(drain/plan-slice! p d {:graduation true :census c})) "owing none, none is planned")
        (is (refused? #(drain/plan-slice! p d {:instances [] :census c})) "an ordinary batch names an instance"))
      (let [d (chartered)
            _ (exhausted! d ["pure"])
            c (:seq (drain/newest-census (ws/read-ws p d)))]
        (is (refused? #(drain/plan-slice! p d {:graduation true :instances ["g@a"] :census c})))
        (let [n (drain/plan-slice! p d {:graduation true :census c})]
          ;; [a-graduation-is-judged-by-its-slice]: its batch is each owed generic's graduation claim
          (is (= {:graduation true :instances ["pure-graduated"]}
                 (select-keys (assoc (first (filter #(= n (:seq %)) (drain/plans (ws/read-ws p d))))
                                     :instances (:instances (ws/entry-at-seq p d n)))
                              [:graduation :instances]))))))))

(deftest a-slices-next-phase-is-reviewed-cleared-and-requested-anew
  ;; [a-return-withdraws-the-clearance]
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s   (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census census}) :nido)
            n   (phases/two-phased! p s)
            w   #(ws/read-ws p d)
            pos #(drain/slice-position p (ws/read-ws p s))
            done! #(ws/append-entry! p s {:kind :implementation-completed}
                                     (pr-str {:format :implementation-completed :summary "done" :artifacts []
                                              :design {:seq n}}))]
        (drain/grant-autonomy! p d)
        (done!)
        (reviews/review! p s :converged)
        (drain/clear-slice! p d s)
        (dotimes [_ 3] (drain/grant-landing! p d {:slice s}))
        (phases/first-landed! p s n)
        (is (not (some #{"g@a"} (drain/unbatched p (w)))) "between phases its batch holds what it held")
        (is (str/includes? (drain/unreturnable p (w) s) "is closed"))
        (phases/second-opened! p s n)
        (is (= :slice-started (pos)) "the first phase's records place nothing in the next")
        (is (not (drain/cleared? (w) s)))
        (is (not (ws/slice-review-passed? (ws/read-ws p s))))
        (is (empty? (:requests (drain/landing-grants p (w) s))) "its landing requests are counted anew")
        (testing "an open unit beside the merged one of the first phase leaves it returnable"
          (with-redefs [ws/units (constantly [{:id "u1" :merged? true} {:id "u2" :open? true}])]
            (is (nil? (drain/unreturnable p (w) s)))))
        (done!)
        (is (= :slice-implemented (pos)))
        (reviews/review! p s :converged)
        (is (= :slice-reviewed (pos)))
        (drain/clear-slice! p d s)
        (is (= :slice-autonomous (pos)))
        (is (int? (drain/grant-landing! p d {:slice s})))))))
