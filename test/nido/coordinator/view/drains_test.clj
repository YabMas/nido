(ns nido.coordinator.view.drains-test
  "view-drains reads one value per drain: each slice in one board column read from its
   slice-position, progress from the first reading under the current recipe, every site once with
   the first status that holds — exempt among them, apart from residue — the decisions owed the
   person, and the next move from the value alone."
  (:require
   [nido.test.drain-claim]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.reading.card :as card]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.drain :as source-drain]
   [nido.coordinator.view.drains :as view]
   [nido.core.client :as client]
   [nido.test.units :as units]
   [nido.platform.core :as core]
   [nido.test.phases :as phases]
   [nido.test.reviews :as reviews]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@a.x" "g@a.y" "g@b" "g@c.r" "g@gen.q" "g@quiz"])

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
  (reviews/review! p s :converged))

(defn- implemented! [s]
  (ws/append-entry! p s {:kind :implementation-completed}
                    (pr-str {:format :implementation-completed :summary "done" :artifacts []})))

(defn- landed! [s]
  (passed! s)
  (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :done :note "landed"})))

(defn- given-up! [s]
  (ws/append-entry! p s {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "given up"})))

(defn- drain-with
  "A drain whose first census reads the instances `due` due — `g@<name>` each — and `exempt`."
  [due & [exempt]]
  (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "wrap-conn deleted"}))
        v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "first cut" :recipe a-recipe}))
        c (drain/record-census! p d {:recipe v :remaining (count due) :due (mapv #(str "g@" %) due)
                                     :exempt (vec exempt)})]
    {:d d :v v :c c}))

(defn- slice! [d c names]
  (drain/start-slice! p d (drain/plan-slice! p d {:instances (mapv #(str "g@" %) names) :rests-on [] :census c}) :nido))

(defn- read-drain
  "Drain `d` as its page shows it, each slice handed in as the pipeline places it."
  [d]
  (view/drain p d (into {} (for [{:keys [ws-id]} (drain/slices (ws/read-ws p d))
                                 :let [at (pipeline/of p ws-id)]]
                             [ws-id (cond-> {:engagement :settled}
                                      (card/person-lands? at)            (assoc :lands :person)
                                      (= :slice-autonomous (:at at))     (assoc :lands :nido))]))))

(defn- col [r s] (:column (first (filter #(= s (:ws-id %)) (:slices r)))))

(deftest each-slice-sits-in-the-column-its-position-gives
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x" "a.y" "b.z"])
            s1 (slice! d c ["a.x"])
            s2 (slice! d c ["a.y"])
            s3 (slice! d c ["b.z"])]
        (is (= :building (col (read-drain d) s1)))
        (implemented! s1)
        (is (= :in-review (col (read-drain d) s1)) "implemented is in review, never building or started")
        (passed! s1)
        (is (= :ready-to-clear (col (read-drain d) s1)))
        (drain/clear-slice! p d s1)
        (is (= :awaiting-land (col (read-drain d) s1)))
        (testing "a landing granted on its unit is :landing while under way"
          (units/open-unit! p s1 "land-me")
          (client/command! (client/ws-key p s1) (str "land-" s1) {:command :give-grant :grant :merge :by "person"})
          (is (= :landing (col (read-drain d) s1)))
          (is (empty? (filter #(= :land (:kind %)) (:needs (read-drain d))))
              "a landing under way is no decision of the person's")
          (testing "and back to awaiting its Land once that landing failed"
            (ws/append-entry! p s1 {:kind :landing} (pr-str {:format :landing :step :refused :words "conflict"}))
            (is (= :awaiting-land (col (read-drain d) s1)))))
        (landed! s2)
        (is (= :landed (col (read-drain d) s2)))
        (given-up! s3)
        (let [r (read-drain d)]
          (is (= :closed (col r s3)) "a slice closed without landing is closed")
          (is (= :unbatched (:status (first (filter #(= "g@b.z" (:instance %)) (:instances r)))))
              "a closed slice holds no instance")
          (is (= 1 (get-in r [:progress :in-flight])) "in flight counts a.x (s1 landing), never the closed slice's b.z")
          (is (not-any? #(= s3 (:ws-id %)) (get-in r [:next :slices]))))))))

(deftest progress-is-measured-from-the-first-reading-under-the-recipe
  (with-tmp
    (fn []
      (let [{:keys [d v c]} (drain-with ["a.x" "a.y" "a.z"])
            _  (slice! d c ["a.x"])
            _  (drain/plan-slice! p d {:instances ["g@a.x" "g@a.y"] :rests-on [] :census c})]
        (let [pr (:progress (read-drain d))]
          (is (= {:remaining 3 :start 3 :drained 0 :rise 0 :in-flight 1 :untouched 1
                  :exempt 0 :since-previous nil :since-start 0 :rose? false}
                 pr)
              "untouched counts a.x once, though a slice and a plan both hold it"))
        (drain/record-census! p d {:recipe v :remaining 4 :due ["g@a.x" "g@a.y" "g@a.z" "g@a.w"]
                                   :exempt [{:instance "g@q" :why "the design does not ask the claim of it"}]})
        (let [r (read-drain d)]
          (is (= 0 (get-in r [:progress :drained])) "never negative")
          (is (= 1 (get-in r [:progress :rise])))
          (is (true? (get-in r [:progress :rose?])) "a new match rises the count")
          (is (= 1 (get-in r [:progress :exempt])))
          (is (= [0 1] (map :exempt (:readings r)))))))))

(deftest every-instance-once-with-the-first-status-that-holds
  ;; [coverage-sites-by-area] [exemption-apart-from-residue]
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x" "a.y" "b.w" "c.r"]
                                      [{:instance "g@gen.q" :why "the design does not ask the claim of it"}])
            s  (slice! d c ["a.x"])
            pl (drain/plan-slice! p d {:instances ["g@a.y" "g@c.r"] :rests-on [] :census c})
            _  (drain/move-instance! p d {:instance "g@c.r" :from pl :to :out})
            r  (read-drain d)
            by (into {} (map (juxt :instance identity)) (:instances r))]
        (is (= 5 (count (:instances r))) "each instance once")
        (is (= :exempt (:status (by "g@gen.q"))))
        (is (= "the design does not ask the claim of it" (:why (by "g@gen.q"))))
        (is (= :in-slice (:status (by "g@a.x"))))
        (is (= :planned (:status (by "g@a.y"))))
        (is (= :unbatched (:status (by "g@b.w"))) "residue: due, in no batch")
        (is (= :unbatched (:status (by "g@c.r"))) "moved out of every batch: still due")
        (is (= :out (:moved (by "g@c.r"))))
        (is (= ["g" "a.x"] ((juxt :generic :element) (by "g@a.x"))))
        (is (= #{"g@a.y" "g@b.w" "g@c.r"} (set (map :instance (:residue r))))
            "residue is every due instance no STARTED batch holds — an open plan's among them")
        (is (= ["g@c.r"] (:moved-out r)))
        (let [t (:tally r)]
          (is (= (:total t) (+ (:planned t) (:in-slice t) (:live t) (:unbatched t) (:exempt t)))))))))

(deftest instances-keep-their-status-until-a-new-recipe-is-read
  ;; [coverage-sites-by-area]
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x" "a.y" "b.w" "b.z"]
                                      [{:instance "g@gen.q" :why "the design does not ask the claim of it"}])
            read #(select-keys (read-drain d) [:instances :residue :tally])]
        (slice! d c ["a.x"])
        (drain/plan-slice! p d {:instances ["g@a.y"] :rests-on [] :census c})
        (let [before (read)]
          (is (= {:exempt 1 :live 0 :in-slice 1 :planned 1 :unbatched 2 :total 5} (:tally before)))
          (is (= ["g@a.y" "g@b.w" "g@b.z"] (map :instance (:residue before))))
          (let [v2 (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "again" :recipe a-recipe}))]
            (is (nil? (:census (read-drain d))) "nothing is read under the new recipe yet")
            (is (= before (read)) "a new recipe finishes no instance and forgets none")
            (drain/record-census! p d {:recipe v2 :remaining 1 :due ["g@b.w"]})
            (is (= {:exempt 0 :live 2 :in-slice 0 :planned 0 :unbatched 1 :total 3} (:tally (read)))
                "its first reading says what is live")))))))

(deftest moved-out-instances-name-why-the-drain-has-not-exited
  ;; S6: the next move names the instances moved out of every batch that are still due
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x"])]
        (drain/move-instance! p d {:instance "g@a.x" :to :out})
        (let [n (:next (read-drain d))]
          (is (= :coordinator (:owner n)))
          (is (re-find #"moved out of every batch and still due: g@a.x" (:why n))))))))

(deftest needs-carries-each-decision-and-the-next-move-follows
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x" "a.y"])]
        (is (= :coordinator (get-in (read-drain d) [:next :owner])) "no plan: the coordinator plans")
        (drain/plan-slice! p d {:instances ["g@a.y"] :rests-on [] :census c})
        (is (= :nido (get-in (read-drain d) [:next :owner])) "a plan it would start: nido starts it")
        (let [s    (slice! d c ["a.x"])
              r    (read-drain d)]
          (is (= :slice (get-in r [:next :owner])))
          (is (= [s] (map :ws-id (get-in r [:next :slices]))))
          (testing "a cleared slice whose review has not passed gets no Land card"
            (drain/clear-slice! p d s)
            (is (empty? (:needs (read-drain d)))))
          (passed! s)
          (let [r    (read-drain d)
                land (first (:needs r))]
            (is (= :land (:kind land)))
            (is (= ["g@a.x"] (:instances land)))
            (is (nil? (:pr land)) "no PR recorded")
            (is (= ["g1" "g2"] (get-in land [:checks :gates])))
            (is (true? (get-in land [:checks :review :passed?])))
            (is (= :person (get-in r [:next :owner]))))
          (let [prop (drain/propose-recipe! p d {:reason "amend" :recipe (assoc a-recipe :steps ["s" "t"])})
                need (first (filter #(= :proposal (:kind %)) (:needs (read-drain d))))]
            (is (= prop (:seq need)))
            (is (= {:add 1 :del 0} (get-in need [:counts :steps])))))))))

(deftest the-coordinator-owes-the-move-on-a-failed-poll-or-when-nothing-starts
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x"])]
        (with-redefs [source-drain/last-poll (constantly {:at "t" :outcome {:failed :counter-failed}})]
          (is (= :coordinator (get-in (read-drain d) [:next :owner]))))
        (let [s (slice! d c ["a.x"])]
          (given-up! s)
          (let [r (read-drain d)]
            (is (= :coordinator (get-in r [:next :owner])) "nothing would start, no slice in flight")
            (is (nil? (:next-start r)))))
        (is (= :coordinator (get-in (view/drain p d {d {:engagement :active}}) [:next :owner]))
            "a working conductor")))))

(deftest the-close-is-owed-at-zero
  (with-tmp
    (fn []
      (let [{:keys [d v]} (drain-with ["a.x"])]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (let [r (read-drain d)]
          (is (= :exhausted (get-in r [:steps :current])))
          (is (= [:close] (map :kind (:needs r)))))
        (testing "a pending proposal places the drain at :recipe-proposed: no close is owed"
          (drain/propose-recipe! p d {:reason "amend" :recipe (assoc a-recipe :steps ["s" "t"])})
          (is (= [:proposal] (map :kind (:needs (read-drain d))))))))))

(deftest an-escalation-carries-every-question-with-its-options
  (with-tmp
    (fn []
      (let [{:keys [d]} (drain-with ["a.x"])]
        (ws/append-entry! p d {:kind :blocker}
                          (pr-str {:format :blocker :summary "the counter overcounts" :after "the coordinator replans"
                                   :questions [{:id "q1" :question "Narrow the counter?"
                                                :options [{:label "Narrow" :summary "count only a.*"}
                                                          {:label "Keep" :summary "leave it"
                                                           :consequence "the census stays high"}]}
                                               {:id "q2" :question "Re-run the census now?"}]}))
        (let [e (first (filter #(= :escalation (:kind %)) (:needs (read-drain d))))]
          (is (= ["Narrow the counter?" "Re-run the census now?"] (map :question (:questions e))))
          (is (= [{:label "Narrow" :summary "count only a.*"}
                  {:label "Keep" :summary "leave it" :consequence "the census stays high"}]
                 (:options (first (:questions e))))
              "every option, its summary included"))))))

(deftest recipes-proposals-and-the-ledger
  (with-tmp
    (fn []
      (let [{:keys [d]} (drain-with ["a.x"])
            prop (drain/propose-recipe! p d {:reason "nope" :recipe a-recipe})]
        (drain/reject-proposal! p d prop "not now")
        (let [r (read-drain d)]
          (is (= ["first cut"] (map :reason (:recipes r))))
          (is (= [:approved :rejected] (map :standing (:proposals r))))
          (is (= "not now" (:rejection (second (:proposals r)))))
          (is (= (range 1 (inc (count (:entries r)))) (map :seq (:entries r))) "in the order appended")
          (is (every? :summary (:entries r)))
          (let [d2 (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "y"}))]
            (drain/approve-recipe! p d2 (drain/propose-recipe! p d2 {:reason "r" :recipe a-recipe}))
            (is (= :recipe-approved (get-in (view/drain p d2) [:steps :current])) "no census yet")
            (is (= :nido (get-in (view/drain p d2) [:next :owner])) "nido takes the first census")))))))

(deftest a-slice-is-no-drain
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x"])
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
      (let [{:keys [d v]} (drain-with ["a.x"])]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (is (= [:close] (map :kind (:needs (read-drain d)))))
        (let [n (drain/observe-exit! p d :person)]
          (ws/append-entry! p d {:kind :closed}
                            (pr-str {:format :closed :outcome :done :by :person
                                     :note (str "the drain's exit was observed at entry " n)})))
        (let [r (read-drain d)]
          (is (= [] (:needs r)) "no Close, nor anything else, once closed")
          (is (= :nobody (get-in r [:next :owner])) "supervised: nobody is left to move it"))))))

(deftest a-closed-drain-names-nobody-to-move-it
  ;; [next-move-derived-from-the-value]: its position ignores the closure
  (doseq [position [:drain-closing :drain-exhausted :draining]]
    (is (= :nobody (:owner (#'view/next-move {:ws-id "ws-d" :closed? true :position position :needs []}))) (str position))))

(deftest a-question-the-core-holds-is-the-persons-wherever-the-drain-stands
  ;; [next-move-derived-from-the-value]
  (let [waits {"ws-d" {:engagement :parked-at-gate :waits {:at :blocked :stage :answer-blocker :by :person}}}
        owner (fn [over] (:owner (#'view/next-move (merge {:ws-id "ws-d" :version 1 :readings [{:recipe 1}] :observed waits} over))))]
    (doseq [position [:claim-owed :drain-chartered :draining :drain-exhausted :drain-closing]]
      (is (= :person (owner {:position position})) (str position)))
    (is (= :person (owner {:position :draining :slices [{:ws-id "ws-s" :column :building :position :slice-started}]})))
    (is (= :coordinator (owner {:position :draining :observed (assoc-in waits ["ws-d" :engagement] :active)}))
        "work under way comes first")
    (is (= :coordinator (owner {:position :draining :observed {}})))))

(deftest a-drain-closed-in-the-core-alone-still-owes-its-close
  ;; the person's close of a supervised drain cut off before its ledger: the page keeps offering it
  (with-tmp
    (fn []
      (let [{:keys [d v]} (drain-with ["a.x"])
            real @#'ws/core-state]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (drain/observe-exit! p d :person)
        (with-redefs-fn {#'ws/core-state (fn [project ws-id]
                                           (cond-> (real project ws-id) (= d ws-id) (assoc :closed? true)))}
          (fn []
            (is (= [d] (map :ws-id (view/drains p))))
            (let [r (read-drain d)]
              (is (false? (:closed? r)))
              (is (= [:close] (map :kind (:needs r))))
              (is (= :person (get-in r [:next :owner]))))))))))

(deftest a-landed-slice-still-open-keeps-its-escalation
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x"])
            s (slice! d c ["a.x"])]
        (passed! s)
        (ws/append-entry! p s {:kind :merged} (pr-str {:format :merged :pr "o/r#1" :url "u" :title "t"}))
        (ws/append-entry! p s {:kind :blocker} a-blocker)
        (let [r (read-drain d)]
          (is (= :landed (col r s)) "it stands landed, its workstream not closed")
          (is (= [s] (map :ws-id (filter #(= :escalation (:kind %)) (:needs r))))))))))

(deftest needs-you-follows-the-drains-mode
  ;; [needs-you-carries-each-decision] [positions-owed-by-mode]
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x" "a.y"])
            s     (slice! d c ["a.x"])
            kinds #(set (map :kind (:needs (read-drain d))))]
        (passed! s)
        (drain/clear-slice! p d s)
        (is (contains? (kinds) :land) "supervised: the cleared slice's Land is the person's")
        (is (= {:mode :supervised} (:mode (read-drain d))))
        (drain/grant-autonomy! p d)
        (is (not (contains? (kinds) :land)) "autonomous: nido lands it")
        (is (= :nido (get-in (read-drain d) [:next :owner])))
        (testing "the drain's close follows the mode too"
          (drain/record-census! p d {:recipe (drain/version (ws/read-ws p d)) :remaining 0 :due []})
          (is (not (contains? (kinds) :close)))
          (drain/revoke-autonomy! p d)
          (is (contains? (kinds) :close)))
        (testing "a recipe change keeps it; a claim change lapses it, offering autonomy on the new claim"
          (drain/grant-autonomy! p d)
          (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "again" :recipe a-recipe}))
          (is (not (contains? (kinds) :autonomy)))
          (nido.test.drain-claim/claimed! p d)
          (let [c2 (:seq (drain/claim-approval (ws/read-ws p d)))
                n  (first (filter #(= :autonomy (:kind %)) (:needs (read-drain d))))]
            (is (= {:kind :autonomy :claim c2} (select-keys n [:kind :claim])))
            (is (int? (:lapsed-from n)))
            (drain/revoke-autonomy! p d)
            (is (not (contains? (kinds) :autonomy)) "staying supervised settles it")))))))

(deftest a-reading-that-reported-no-exemptions-says-so
  ;; [census-keeps-the-exempt-list-in-readings-perspectives-word-not-reported]
  (with-tmp
    (fn []
      (let [{:keys [d]} (drain-with ["a.x"])
            newest      drain/newest-census]
        (with-redefs [drain/newest-census #(some-> (newest %) (dissoc :exempt))]
          (is (= :not-reported (get-in (read-drain d) [:progress :exempt])) "never a count of zero"))))))

(deftest an-instance-moved-out-and-drained-since-is-still-known
  ;; [coverage-sites-by-area]: the plan that named it still does, whatever its batch holds now
  (with-tmp
    (fn []
      (let [{:keys [d v c]} (drain-with ["a.x" "c.r"])
            pl (drain/plan-slice! p d {:instances ["g@a.x" "g@c.r"] :rests-on [] :census c})]
        (drain/move-instance! p d {:instance "g@c.r" :from pl :to :out})
        (drain/record-census! p d {:recipe v :remaining 1 :due ["g@a.x"]})
        (let [r (read-drain d)
              i (first (filter #(= "g@c.r" (:instance %)) (:instances r)))]
          (is (= :live (:status i)))
          (is (= :out (:moved i)))
          (is (= {:plans [] :slices []} (:by i)) "no batch holds it")
          (is (= 2 (get-in r [:tally :total]))))))))

(deftest a-closed-slice-owes-nido-no-landing
  ;; [next-move-derived-from-the-value]: a closed slice is in no row, whatever position it was at
  (let [base  {:ws-id "ws-d" :version 1 :readings [{:recipe 1}]}
        owner (fn [column] (:owner (#'view/next-move
                                    (assoc base :slices [{:ws-id "ws-s" :position :slice-autonomous :lands :nido :column column}]))))]
    (is (= :nido (owner :awaiting-land)))
    (is (= :slice (:owner (#'view/next-move
                           (assoc base :slices [{:ws-id "ws-s" :position :slice-autonomous :column :awaiting-land}]))))
        "one the pipeline places elsewhere, its QA owed say, is the slice's own to settle")
    (is (= :slice (:owner (#'view/next-move
                           (assoc base :slices [{:ws-id "ws-s" :position :slice-landing :column :landing}]))))
        "a landing under way is the slice's own")
    (is (= :coordinator (owner :closed)))
    (is (= :coordinator (owner :landed)))))

(deftest a-drain-that-may-not-close-offers-no-close-and-says-what-it-waits-for
  ;; [no-drain-closes-with-something-open]
  (with-tmp
    (fn []
      (let [{:keys [d v]} (drain-with [])
            read (fn [m] (view/drain p d {d (merge {:engagement :settled} m)}))]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (is (= [:close] (map :kind (:needs (read {})))))
        (is (= :person (get-in (read {:close-held "a question on it waits" :waits {:at :blocked :stage :answer-blocker :by :person}})
                               [:next :owner]))
            "a question is the person's to answer")
        (let [r (read {:close-held "it may not close yet"})]
          (is (empty? (:needs r)))
          (is (= {:owner :coordinator :why "it may not close yet"} (:next r))))))))

(deftest a-slice-between-phases-is-named-only-when-nothing-else-can-move
  ;; [next-move-derived-from-the-value]: closed on its ledger, it cannot act; its gate is the person's
  (let [paused {:ws-id "ws-s" :column :building :position nil :unlandable {:reason :between-phases}}
        move   (fn [& [over]] (#'view/next-move (merge {:ws-id "ws-d" :version 1 :readings [{:recipe 1}] :slices [paused]} over)))]
    (is (= :person (:owner (move))))
    (is (clojure.string/includes? (:why (move)) "ws-s"))
    (is (= :nido (:owner (move {:next-start {:seq 9}}))) "a plan would start")
    (is (= :nido (:owner (move {:readings []}))))
    (is (= :coordinator (:owner (move {:residue [{:instance "g@a"}]}))) "an instance is left to plan")
    (is (= :coordinator (:owner (move {:misfits [{:seq 3}]}))))
    (is (= [:slice ["ws-t"]] ((juxt :owner #(map :ws-id (:slices %)))
                              (move {:slices [paused {:ws-id "ws-t" :column :building :position :slice-started}]})))
        "a slice at work is the one named")
    (is (= :coordinator (:owner (move {:slices []}))))))

(defn- claim-waits!
  "A drain whose claim, stating `rule`, waits on the person; answers [drain :design-seq]."
  []
  (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "every rule pure"})
        n #(count (:entries (ws/read-ws p d)))]
    (ws/append-entry! p d {:kind :intent}
                      (pr-str {:format :intent :goal "Rules are pure." :done-when ["Every rule is pure."]}))
    (ws/append-entry! p d {:kind :design}
                      (pr-str {:format :design :envisioned true :intent {:seq (n)} :summary "Three rules read a clock."
                               :scope ["app"] :serves {} :argue [] :establishes {"rule" [1]}
                               :design {:elements {"rule" {:doc "The rule."}}}}))
    [d (n)]))

(deftest a-waiting-claim-is-shown-always-and-owed-only-once-the-person-can-decide-it
  ;; [needs-you-carries-each-decision] [waiting-claim-shown-in-its-own-words]
  (with-tmp
    (fn []
      (let [[d n] (claim-waits!)
            read  (fn [landing] (view/drain p d {} (when landing {d landing})))]
        (doseq [landing [{:standing :held :generics [{:says "A rule is pure." :held-by "rule"}]}
                         {:standing :landed :commits ["3fa8"] :generics [{:says "A rule is pure." :held-by "rule"}]}
                         {:standing :several :commits ["3fa8" "b90c"]}]
                :let [v (read landing)]]
          (testing (:standing landing)
            (is (= [(:claim v)] (:needs v)))
            (is (= [:claim n (:standing landing) "Three rules read a clock."]
                   ((juxt :kind :seq :standing :summary) (:claim v))))
            (is (= :person (get-in v [:next :owner])))))
        (doseq [[landing owner] [[{:standing :missing} :coordinator] [{:standing :unread} :nido] [nil :nido]]
                :let [v (read landing)]]
          (testing (pr-str landing)
            (is (= n (:seq (:claim v))) "shown")
            (is (= [] (:needs v)) "and not counted")
            (is (= owner (get-in v [:next :owner])))))
        (testing "a closed drain owes and shows none"
          (ws/append-entry! p d {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "dropped"}))
          (is (= [nil []] ((juxt :claim :needs) (read {:standing :held})))))))))

(deftest a-slice-between-phases-is-in-flight-and-offered-no-land
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a"])
            s  (slice! d c ["a"])
            n  (phases/two-phased! p s)
            of #(first (:slices (read-drain d)))]
        (passed! s)
        (drain/clear-slice! p d s)
        (phases/first-landed! p s n)
        (is (= {:column :building :position nil :landed-at nil} (select-keys (of) [:column :position :landed-at])))
        (is (= :between-phases (:reason (:unlandable (of)))))
        (is (not-any? #(= :landing (:kind %)) (:needs (read-drain d))))
        (is (= :person (get-in (read-drain d) [:next :owner])) "its gate is all that is left to move")
        (phases/second-opened! p s n)
        (is (= :building (:column (of))) "its next phase is not cleared by the first's clearance")
        (passed! s)
        (is (= :ready-to-clear (:column (of))))
        (phases/merged! p s n)
        (is (= :landed (:column (of))))
        (is (some? (:landed-at (of))))))))

(deftest a-slice-nido-lands-is-not-shown-as-the-persons
  ;; [drain-states-said-by-the-state-level]
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a"])
            s (slice! d c ["a"])]
        (implemented! s)
        (passed! s)
        (drain/clear-slice! p d s)
        (with-redefs [drain/slice-position (constantly :slice-autonomous)]
          (is (= {:at :slice-autonomous :by :nido}
                 (select-keys (:waits (first (:slices (read-drain d)))) [:at :by]))))))))

(deftest a-cleared-slice-whose-batch-owes-a-review-says-what-holds-it
  ;; [new-controls-and-marks-are-house-components-state-words]
  (with-tmp
    (fn []
      (let [{:keys [d c]} (drain-with ["a.x" "a.y"])
            s     (slice! d c ["a.x" "a.y"])
            shown #(first (filter (comp #{s} :ws-id) (:slices (read-drain d))))]
        (drain/move-instance! p d {:instance "g@a.y" :from (:plan (shown)) :to :out})
        (implemented! s)
        (passed! s)
        (drain/clear-slice! p d s)
        (is (nil? (:waits (shown))) "nothing holds it")
        (drain/move-instance! p d {:instance "g@a.y" :to {:plan (:plan (shown))}})
        (is (= :awaiting-land (:column (shown))))
        (is (= {:at :slice-cleared :stage nil :by :agent :why (:message (:unlandable (shown)))} (:waits (shown))))
        (is (some? (:why (:waits (shown)))))))))
