(ns nido.coordinator.lane.pipeline-drain-test
  "A drain and a slice are placed on recipes of their own, never the standard arc: a slice owes no
   intent, baseline or design, and both are classified as origins the overview does not draw."
  (:require
   [nido.test.drain-claim]
   [nido.test.reviews :as reviews]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.core.client :as client]
   [nido.test.units :as units]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@b" "g@left" "g@quiz"])

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(def ^:private p :nido)

(def ^:private a-recipe
  {:steps ["s"] :ready-gates ["bb test"] :standing-orders [] :counter {:command "bb countdown"}})

(defn- at [ws-id] (:at (pipeline/of p ws-id)))
(defn- next-stage [ws-id] (get-in (pipeline/of p ws-id) [:next :stage]))

(deftest a-drain-follows-the-drain-recipe
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))]
        (is (= :drain-chartered (at d)))
        (is (= :propose-recipe (next-stage d)))
        (let [prop (drain/propose-recipe! p d {:reason "r" :recipe a-recipe})]
          (is (= :recipe-proposed (at d)))
          (is (= :human (get-in (pipeline/of p d) [:next :mode])) "approving a recipe is the person's")
          (let [v (drain/approve-recipe! p d prop)]
            (is (= :awaiting-census (at d)))
            (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            (is (= :draining (at d)))
            (is (= :coordinate (next-stage d)))
            (testing "a pending proposal outranks running"
              (drain/propose-recipe! p d {:reason "amend" :recipe a-recipe})
              (is (= :recipe-proposed (at d))))))))))

(deftest a-drain-at-zero-is-the-persons-to-close
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (is (= :drain-exhausted (at d)))
        (is (= :close-drain (next-stage d)))))))

(deftest a-slice-owes-no-intent-baseline-or-design
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            plan (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c})
            s (drain/start-slice! p d plan :nido)]
        (is (= :slice-started (at s)))
        (is (= :implement (next-stage s)) "straight to implementation")
        (drain/clear-slice! p d s)
        (is (= :slice-cleared (at s)))
        (is (= :land (next-stage s)))
        (is (= :human (get-in (pipeline/of p s) [:next :mode])) "landing is the person's while supervised")))))

(deftest a-slice-whose-qa-holds-is-placed-by-its-qa-not-to-land
  ;; [newest-walk-decides-placement]: a slice's QA holds its landing as any workstream's does.
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a" "g@b"] :rests-on [] :census c}) :nido)]
        (drain/move-instance! p d {:instance "g@b" :from (:plan (drain/slice-birth (ws/read-ws p s))) :to :out})
        (drain/clear-slice! p d s)
        (is (= :slice-cleared (at s)))
        (let [qa* (var-get #'nido.coordinator.reading.standing/qa*)]
          (with-redefs [nido.coordinator.reading.standing/qa* (fn [& args] (assoc (apply qa* args) :state :failed))]
            (is (= :qa-failed (at s)))
            (is (not= :land (next-stage s))))
          (with-redefs [nido.coordinator.reading.standing/qa* (fn [& args] (assoc (apply qa* args) :state :owed))]
            (is (#{:qa-owed :qa-unplanned} (at s)))
            (is (not= :land (next-stage s)))
            (testing "a passed review, then a build since (a failed walk's fix): the review is owed again"
              (reviews/review! p s :converged)
              (is (#{:qa-owed :qa-unplanned} (at s)) "the passed review stands: QA is next")
              (let [plan (:plan (drain/slice-birth (ws/read-ws p s)))]
                (drain/move-instance! p d {:instance "g@b" :to {:plan plan}})
                (is (= [:slice-implemented :review-slice] [(at s) (next-stage s)])
                    "an instance moved onto its batch: the review was not of it, whatever the clearance says")
                (drain/move-instance! p d {:instance "g@b" :from plan :to :out})
                (is (#{:qa-owed :qa-unplanned} (at s)) "and moved off it, the review covers its batch again"))
              (ws/append-entry! p s {:kind :implementation-completed}
                                (pr-str {:format :implementation-completed :summary "fix" :artifacts []}))
              (is (= :slice-implemented (at s)))
              (is (= :review-slice (next-stage s))))))))))

(deftest a-slice-is-never-reviewed-against-no-yardstick
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
        (ws/append-entry! p s {:kind :implementation-completed}
                          (pr-str {:format :implementation-completed :summary "done" :artifacts []}))
        (is (= :slice-implemented (at s)))
        (is (= :review-slice (next-stage s)) "never the design-only diff review")
        (testing "a review judged against no yardstick does not review the slice"
          (ws/append-entry! p s {:kind :review}
                            (pr-str {:format :fabric-review :status :converged :base "main" :rounds 1 :at-stake [] :live [] :unaccounted [] :agent [] :fixer [] :person [] :judged 0 :dropped 0}))
          (is (= :slice-implemented (at s)))
          (is (= :review-slice (next-stage s))))))))

(deftest drains-and-slices-are-their-own-origins
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
        (is (= :drain (wsv/ws-source (ws/read-ws p d))))
        (is (= :slice (wsv/ws-source (ws/read-ws p s))))))))

(deftest a-standard-workstream-is-placed-as-before
  (with-tmp
    (fn [_]
      (let [w (ws/create! p {})]
        (is (= :intake (at (:id w))))
        (is (= :establish-intent (next-stage (:id w))))))))

;; ── who owes a cleared slice and an exhausted drain follows the mode ───────────

(defn- mode [ws-id] (get-in (pipeline/of p ws-id) [:next :mode]))
(defn- owes [ws-id] (:owes (pipeline/of p ws-id)))

(defn- review-passed!
  "A converged review of slice `s` of its batch: what slice-unlandable asks of a slice before it
   admits its landing. (`_v`, the recipe version, moves nothing: a review cites the batch.)"
  [s _v]
  (reviews/review! p s :converged))

(deftest positions-owed-follow-the-drains-mode
  ;; [positions-owed-by-mode]
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
        (review-passed! s v)
        (drain/clear-slice! p d s)
        (testing "supervised: the cleared slice is the person's"
          (is (= :slice-cleared (at s)))
          (is (= :human (mode s))))
        (testing "autonomous: nido's, owing the person nothing"
          (drain/grant-autonomy! p d)
          (is (= :slice-autonomous (at s)))
          (is (= :mechanical (mode s)))
          (is (not= :human (mode s))))
        (testing "under way, under either mode: no person's move"
          (units/open-unit! p s "u1" {:session "s1"})
          (client/command! (client/ws-key p s) "grant" {:command :give-grant :grant :merge :by "nido"})
          (is (= :slice-landing (at s)))
          (is (not= :human (mode s)))
          (drain/revoke-autonomy! p d)
          (is (= :slice-landing (at s)) "a supervised drain's landing under way is still no person's move"))
        (testing "failed, on an autonomous drain whose three requests are spent: the person's"
          (drain/grant-autonomy! p d)
          (dotimes [_ 3] (drain/grant-landing! p d {:slice s}))
          (ws/append-entry! p s {:kind :landing} (pr-str {:format :landing :step :refused :words "no"}))
          (is (= :slice-cleared (at s)))
          (is (= :human (mode s))))))))

(deftest an-exhausted-autonomous-drain-is-nidos-to-close
  ;; [positions-owed-by-mode] [drain-closes-on-observed-exit]
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))]
        (drain/record-census! p d {:recipe v :remaining 0 :due []})
        (drain/grant-autonomy! p d)
        (is (= :drain-closing (at d)))
        (is (= :close-drain (next-stage d)))
        (is (nil? (owes d)) "no gate for an exhausted autonomous drain")
        (drain/revoke-autonomy! p d)
        (is (= :drain-exhausted (at d)))
        (is (some? (owes d)))))))

(deftest a-cleared-slice-nido-may-not-land-is-the-persons
  ;; [positions-owed-by-mode] [granted-slice-is-the-seats] — on an autonomous drain, a cleared slice
  ;; slice-unlandable refuses is never nido's to land, so it is owed as on a supervised drain.
  (with-tmp
    (fn [_]
      (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
        (drain/clear-slice! p d s)
        (drain/grant-autonomy! p d)
        (testing "its review has not passed: refused, so the person's"
          (is (= :slice-cleared (at s)))
          (is (= :human (mode s))))
        (testing "once admitted, nido's"
          (review-passed! s v)
          (is (= :slice-autonomous (at s)))
          (is (= :mechanical (mode s))))))))

(deftest a-question-or-a-finding-outranks-a-slices-landing-its-qa-and-its-drains-mode
  ;; [positions-owed-by-mode]
  (let [ask!     (fn [ws-id] (ws/append-entry! p ws-id {:kind :blocker}
                                               (pr-str {:format :blocker :summary "The landing stopped." :needs "Which of the two lands?" :after "The one chosen lands."})))
        find!    (fn [ws-id] (ws/append-entry! p ws-id {:kind :findings}
                                               (pr-str {:format :findings :round 1 :items [{:id "f1" :summary "a" :severity :tweak}]})))
        outranks (fn [ws-id placed]
                   (testing placed
                     (is (= placed (at ws-id)))
                     (find! ws-id)
                     (is (= :findings-open (at ws-id)))
                     (is (= :working-copy (mode ws-id)) "the agent's")
                     (ask! ws-id)
                     (is (= :blocked (at ws-id)))
                     (is (= :human (mode ws-id)))
                     (is (some? (owes ws-id)) "the person is asked")))
        started  (fn [f]
                   (with-tmp
                     (fn [_]
                       (let [d (nido.test.drain-claim/claimed! p (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"}))
                             v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))]
                         (f d v)))))
        cleared  (fn [f]
                   (started
                    (fn [d v]
                      (let [c (drain/record-census! p d {:recipe v :remaining 4 :due due-all})
                            s (drain/start-slice! p d (drain/plan-slice! p d {:instances ["g@a"] :rests-on [] :census c}) :nido)]
                        (review-passed! s v)
                        (drain/clear-slice! p d s)
                        (f d s)))))]
    (cleared (fn [_ s] (outranks s :slice-cleared)))
    (cleared (fn [d s] (drain/grant-autonomy! p d) (outranks s :slice-autonomous)))
    (cleared (fn [_ s]
               (units/open-unit! p s "u1" {:session "s1"})
               (client/command! (client/ws-key p s) "grant" {:command :give-grant :grant :merge :by "nido"})
               (outranks s :slice-landing)))
    (cleared (fn [_ s]
               (let [qa* (var-get #'nido.coordinator.reading.standing/qa*)]
                 (with-redefs [nido.coordinator.reading.standing/qa* (fn [& args] (assoc (apply qa* args) :state :failed))]
                   (outranks s :qa-failed)))))
    (started (fn [d v]
               (drain/record-census! p d {:recipe v :remaining 0 :due []})
               (outranks d :drain-exhausted)))
    (started (fn [d v]
               (drain/record-census! p d {:recipe v :remaining 0 :due []})
               (drain/grant-autonomy! p d)
               (testing "a recipe proposal pending on an exhausted drain is the person's to decide first"
                 (is (= :drain-closing (at d)))
                 (let [prop (drain/propose-recipe! p d {:reason "amend" :recipe a-recipe})]
                   (is (some? prop))
                   (is (= :recipe-proposed (at d)))
                   (is (= :human (mode d)))))))))
