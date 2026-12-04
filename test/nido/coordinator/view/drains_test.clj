(ns nido.coordinator.view.drains-test
  "view-drains reads one value per drain: each slice in one board column read from its
   slice-position, progress from the first reading under the current recipe, every site once with
   the first status that holds — exempt among them, apart from residue — the decisions owed the
   person, and the next move from the value alone."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.view.drains :as view]
   [nido.core.client :as client]
   [nido.test.units :as units]
   [nido.platform.core :as core]
   [nido.review.stages :as stages]
   [tasks.nido-review :as review]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))
                       source-drain/last-poll (constantly nil)]
           (f))
         (finally (fs/delete-tree tmp)))))

(def ^:private p :brian)

(def ^:private a-recipe
  {:steps ["s"] :ready-gates ["g1" "g2"] :standing-orders [] :counter {:command "bb countdown"}})

(defn- passed! [s]
  (with-redefs [stages/project+ws-from-cwd (fn [_] [p s])]
    (review/append-review-entry! "/wt" {:status :converged :findings []
                                        :design (stages/discover-design-record "/wt")}
                                 {:summary {:rounds 1 :fix-attempts 0}
                                  :target {:base "main" :base-rev "abc"}})))

(defn- implemented! [s]
  (ws/append-entry! p s {:kind :implementation-completed}
                    (pr-str {:format :implementation-completed :summary "done" :artifacts []})))

(defn- landed! [s]
  (passed! s)
  (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :done :note "landed"})))

(defn- given-up! [s]
  (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "given up"})))

(defn- drain-with [groups & [exempt]]
  (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "wrap-conn deleted"})
        v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe}))
        c (drain/record-census! p d (cond-> {:recipe v :remaining (reduce + (map :n groups)) :groups groups}
                                      exempt (assoc :exempt exempt)))]
    {:d d :v v :c c}))

(defn- slice! [d c sites]
  (drain/start-slice! p d (drain/plan-slice! p d {:sites sites :rests-on [] :census c}) :nido))

(defn- col [r s] (:column (first (filter #(= s (:ws-id %)) (:slices r)))))

(deftest each-slice-sits-in-the-column-its-position-gives
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 2} {:group "a.y" :n 2} {:group "b.z" :n 1}])
            s1 (slice! d c ["a.x"])
            s2 (slice! d c ["a.y"])
            s3 (slice! d c ["b.z"])]
        (is (= :building (col (view/drain p d) s1)))
        (implemented! s1)
        (is (= :in-review (col (view/drain p d) s1)) "implemented is in review, never building or started")
        (passed! s1)
        (is (= :ready-to-clear (col (view/drain p d) s1)))
        (drain/clear-slice! p d s1 [])
        (is (= :awaiting-land (col (view/drain p d) s1)))
        (testing "a landing granted on its unit is :landing while under way"
          (units/open-unit! p s1 "land-me")
          (client/command! (client/ws-key p s1) (str "land-" s1) {:command :give-grant :grant :merge :by "person"})
          (#'ws/forget! p s1)
          (is (= :landing (col (view/drain p d) s1)))
          (is (empty? (filter #(= :land (:kind %)) (:needs (view/drain p d))))
              "a landing under way is no decision of the person's")
          (testing "and back to awaiting its Land once that landing failed"
            (ws/append-entry! p s1 {:kind :landing} (pr-str {:format :landing :step :refused :words "conflict"}))
            (is (= :awaiting-land (col (view/drain p d) s1)))))
        (landed! s2)
        (is (= :landed (col (view/drain p d) s2)))
        (given-up! s3)
        (let [r (view/drain p d)]
          (is (= :closed (col r s3)) "a slice closed without landing is closed")
          (is (= :untouched (:status (first (filter #(= "b.z" (:site %)) (:sites r)))))
              "a closed slice covers no site")
          (is (= 2 (get-in r [:progress :in-flight])) "in flight counts a.x (s1 landing), never the closed slice's b.z")
          (is (not-any? #(= s3 (:ws-id %)) (get-in r [:next :slices]))))))))

(deftest progress-is-measured-from-the-first-reading-under-the-recipe
  (with-tmp
    (fn []
      (let [{:keys [d v c]} (drain-with [{:group "a.x" :n 3} {:group "a.y" :n 2} {:group "a.z" :n 1}])
            _  (slice! d c ["a.x"])
            _  (drain/plan-slice! p d {:sites ["a.x" "a.y"] :rests-on [] :census c})]
        (let [pr (:progress (view/drain p d))]
          (is (= {:remaining 6 :start 6 :drained 0 :rise 0 :in-flight 3 :untouched 1
                  :exempt :not-reported :since-previous nil :since-start 0 :rose? false}
                 pr)
              "untouched counts a.x once, though a slice and a plan both name it"))
        (drain/record-census! p d {:recipe v :remaining 8 :groups [{:group "a.x" :n 5} {:group "a.y" :n 2} {:group "a.z" :n 1}]
                                   :exempt []})
        (let [r (view/drain p d)]
          (is (= 0 (get-in r [:progress :drained])) "never negative")
          (is (= 2 (get-in r [:progress :rise])))
          (is (true? (get-in r [:progress :rose?])))
          (is (= 0 (get-in r [:progress :exempt])) "an empty list reports zero exempt")
          (is (= [nil 0] (map :exempt (:readings r))) "a reading with no list counts as not reported"))))))

(deftest every-site-once-with-the-first-status-that-holds
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 1} {:group "a.y" :n 1} {:group "b.w" :n 1}]
                                      [{:site "gen.q" :why "generated code"}])
            s  (slice! d c ["a.x"])
            _  (drain/plan-slice! p d {:sites ["a.y" "gen.q"] :rests-on [] :census c})
            _  (drain/clear-slice! p d s [{:site "c.r" :disposition {:to :closing}}])
            r  (view/drain p d)
            by (into {} (map (juxt :site identity)) (:sites r))]
        (is (= 5 (count (:sites r))) "each site once")
        (is (= :exempt (:status (by "gen.q"))) "exempt wins over the plan that names it")
        (is (= "generated code" (:why (by "gen.q"))))
        (is (= :residue (:status (by "c.r"))))
        (is (= :in-slice (:status (by "a.x"))))
        (is (= :planned (:status (by "a.y"))))
        (is (= :untouched (:status (by "b.w"))))
        (is (= "a.x" (:area (by "a.x"))))
        (let [t (:tally r)]
          (is (= (:total t) (+ (:planned t) (:in-slice t) (:landed t) (:residue t) (:exempt t) (:untouched t)))))))))

(deftest no-exempt-figure-without-an-exempt-list
  (with-tmp
    (fn []
      (let [{:keys [d]} (drain-with [{:group "a.x" :n 1}])
            r (view/drain p d)]
        (is (= :not-reported (get-in r [:tally :exempt])))
        (is (= :not-reported (get-in r [:progress :exempt])))
        (is (= [nil] (map :exempt (:readings r))))))))

(deftest needs-carries-each-decision-and-the-next-move-follows
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 1} {:group "a.y" :n 1}])]
        (is (= :coordinator (get-in (view/drain p d) [:next :owner])) "no plan: the coordinator plans")
        (drain/plan-slice! p d {:sites ["a.y"] :rests-on [] :census c})
        (is (= :nido (get-in (view/drain p d) [:next :owner])) "a plan it would start: nido starts it")
        (let [s    (slice! d c ["a.x"])
              r    (view/drain p d)]
          (is (= :slice (get-in r [:next :owner])))
          (is (= [s] (map :ws-id (get-in r [:next :slices]))))
          (testing "a cleared slice whose review has not passed gets no Land card"
            (drain/clear-slice! p d s [])
            (is (empty? (:needs (view/drain p d)))))
          (passed! s)
          (let [r    (view/drain p d)
                land (first (:needs r))]
            (is (= :land (:kind land)))
            (is (= ["a.x"] (:sites land)))
            (is (nil? (:pr land)) "no PR recorded")
            (is (= ["g1" "g2"] (get-in land [:checks :gates])))
            (is (true? (get-in land [:checks :review :passed?])))
            (is (= :person (get-in r [:next :owner]))))
          (let [prop (drain/propose-recipe! p d {:reason "amend" :recipe (assoc a-recipe :steps ["s" "t"])})
                need (first (filter #(= :proposal (:kind %)) (:needs (view/drain p d))))]
            (is (= prop (:seq need)))
            (is (= {:add 1 :del 0} (get-in need [:counts :steps])))))))))

(deftest the-coordinator-owes-the-move-on-a-failed-poll-or-when-nothing-starts
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 1}])]
        (with-redefs [source-drain/last-poll (constantly {:at "t" :outcome {:failed :counter-failed}})]
          (is (= :coordinator (get-in (view/drain p d) [:next :owner]))))
        (let [s (slice! d c ["a.x"])]
          (given-up! s)
          (let [r (view/drain p d)]
            (is (= :coordinator (get-in r [:next :owner])) "nothing would start, no slice in flight")
            (is (nil? (:next-start r)))))
        (is (= :coordinator (get-in (view/drain p d {d {:engagement :active}}) [:next :owner]))
            "a working conductor")))))

(deftest the-close-is-owed-at-zero
  (with-tmp
    (fn []
      (let [{:keys [d v]} (drain-with [{:group "a.x" :n 1}])]
        (drain/record-census! p d {:recipe v :remaining 0 :groups []})
        (let [r (view/drain p d)]
          (is (= :exhausted (get-in r [:steps :current])))
          (is (= [:close] (map :kind (:needs r)))))
        (testing "a pending proposal places the drain at :recipe-proposed: no close is owed"
          (drain/propose-recipe! p d {:reason "amend" :recipe (assoc a-recipe :steps ["s" "t"])})
          (is (= [:proposal] (map :kind (:needs (view/drain p d))))))))))

(deftest an-escalation-carries-every-question-with-its-options
  (with-tmp
    (fn []
      (let [{:keys [d]} (drain-with [{:group "a.x" :n 1}])]
        (ws/append-entry! p d {:kind :blocker}
                          (pr-str {:format :blocker :summary "the counter overcounts" :after "the coordinator replans"
                                   :questions [{:id "q1" :question "Narrow the counter?"
                                                :options [{:label "Narrow" :summary "count only a.*"}
                                                          {:label "Keep" :summary "leave it"
                                                           :consequence "the census stays high"}]}
                                               {:id "q2" :question "Re-run the census now?"}]}))
        (let [e (first (filter #(= :escalation (:kind %)) (:needs (view/drain p d))))]
          (is (= ["Narrow the counter?" "Re-run the census now?"] (map :question (:questions e))))
          (is (= [{:label "Narrow" :summary "count only a.*"}
                  {:label "Keep" :summary "leave it" :consequence "the census stays high"}]
                 (:options (first (:questions e))))
              "every option, its summary included"))))))

(deftest recipes-proposals-and-the-ledger
  (with-tmp
    (fn []
      (let [{:keys [d]} (drain-with [{:group "a.x" :n 1}])
            prop (drain/propose-recipe! p d {:reason "nope" :recipe a-recipe})]
        (drain/reject-proposal! p d prop "not now")
        (let [r (view/drain p d)]
          (is (= ["first cut"] (map :reason (:recipes r))))
          (is (= [:approved :rejected] (map :standing (:proposals r))))
          (is (= "not now" (:rejection (second (:proposals r)))))
          (is (= (range 1 (inc (count (:entries r)))) (map :seq (:entries r))) "in the order appended")
          (is (every? :summary (:entries r)))
          (let [d2 (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "y"})]
            (drain/approve-recipe! p d2 (drain/propose-recipe! p d2 {:reason "r" :recipe a-recipe}))
            (is (= :recipe-approved (get-in (view/drain p d2) [:steps :current])) "no census yet")
            (is (= :nido (get-in (view/drain p d2) [:next :owner])) "nido takes the first census")))))))

(deftest a-slice-is-no-drain
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 1}])
            s (slice! d c ["a.x"])]
        (is (nil? (view/drain p s)))
        (is (= [d] (map :ws-id (view/drains p))))
        (is (= {:engagement :active} (:doing (first (:slices (view/drain p d {s {:engagement :active}}))))))))))

(def ^:private a-blocker
  (pr-str {:format :blocker :summary "stuck" :after "the slice resumes"
           :needs "Which base should it rebase on?"}))

(deftest a-closed-drain-owes-no-decision
  (with-tmp
    (fn []
      (let [{:keys [d v]} (drain-with [{:group "a.x" :n 1}])]
        (drain/record-census! p d {:recipe v :remaining 0 :groups []})
        (is (= [:close] (map :kind (:needs (view/drain p d)))))
        (let [n (drain/observe-exit! p d (constantly true) :person)]
          (ws/append-entry! p d {:kind :closed}
                            (pr-str {:format :closed :outcome :done :by :person
                                     :note (str "the drain's exit was observed at entry " n)})))
        (let [r (view/drain p d)]
          (is (= [] (:needs r)) "no Close, nor anything else, once closed")
          (is (not= :person (get-in r [:next :owner]))))))))

(deftest a-landed-slice-still-open-keeps-its-escalation
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 1}])
            s (slice! d c ["a.x"])]
        (passed! s)
        (ws/append-entry! p s {:kind :merged} (pr-str {:format :merged :pr "o/r#1" :url "u" :title "t"}))
        (ws/append-entry! p s {:kind :blocker} a-blocker)
        (let [r (view/drain p d)]
          (is (= :landed (col r s)) "it stands landed, its workstream not closed")
          (is (= [s] (map :ws-id (filter #(= :escalation (:kind %)) (:needs r))))))))))

(deftest needs-you-follows-the-drains-mode
  ;; [needs-you-carries-each-decision] [positions-owed-by-mode]
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with [{:group "a.x" :n 2}])
            s     (slice! d c ["a.x"])
            kinds #(set (map :kind (:needs (view/drain p d))))]
        (passed! s)
        (drain/clear-slice! p d s [])
        (is (contains? (kinds) :land) "supervised: the cleared slice's Land is the person's")
        (is (= {:mode :supervised} (:mode (view/drain p d))))
        (drain/grant-autonomy! p d)
        (is (not (contains? (kinds) :land)) "autonomous: nido lands it")
        (is (= :nido (get-in (view/drain p d) [:next :owner])))
        (testing "the drain's close follows the mode too"
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :groups []})
          (is (not (contains? (kinds) :close)))
          (drain/revoke-autonomy! p d)
          (is (contains? (kinds) :close)))
        (testing "a lapsed autonomy offers running autonomously under the current version"
          (drain/grant-autonomy! p d)
          (let [v2 (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "again" :recipe a-recipe}))
                n  (first (filter #(= :autonomy (:kind %)) (:needs (view/drain p d))))]
            (is (= {:kind :autonomy :version v2} (select-keys n [:kind :version])))
            (is (int? (:lapsed-from n)))
            (drain/revoke-autonomy! p d)
            (is (not (contains? (kinds) :autonomy)) "staying supervised settles it")))))))
