(ns nido.coordinator.lane.pipeline-drain-test
  "A drain and a slice are placed on recipes of their own, never the standard arc: a slice owes no
   intent, baseline or design, and both are classified as origins the overview does not draw."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.core.client :as client]
   [nido.test.units :as units]))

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
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})]
        (is (= :drain-chartered (at d)))
        (is (= :propose-recipe (next-stage d)))
        (let [prop (drain/propose-recipe! p d {:reason "r" :recipe a-recipe})]
          (is (= :recipe-proposed (at d)))
          (is (= :human (get-in (pipeline/of p d) [:next :mode])) "approving a recipe is the person's")
          (let [v (drain/approve-recipe! p d prop)]
            (is (= :awaiting-census (at d)))
            (drain/record-census! p d {:recipe v :remaining 4 :groups []})
            (is (= :draining (at d)))
            (is (= :coordinate (next-stage d)))
            (testing "a pending proposal outranks running"
              (drain/propose-recipe! p d {:reason "amend" :recipe a-recipe})
              (is (= :recipe-proposed (at d))))))))))

(deftest a-drain-at-zero-is-the-persons-to-close
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))]
        (drain/record-census! p d {:recipe v :remaining 0 :groups []})
        (is (= :drain-exhausted (at d)))
        (is (= :close-drain (next-stage d)))))))

(deftest a-slice-owes-no-intent-baseline-or-design
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :groups []})
            plan (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c})
            s (drain/start-slice! p d plan :nido)]
        (is (= :slice-started (at s)))
        (is (= :implement (next-stage s)) "straight to implementation")
        (drain/clear-slice! p d s [])
        (is (= :slice-cleared (at s)))
        (is (= :land (next-stage s)))
        (is (= :human (get-in (pipeline/of p s) [:next :mode])) "landing is the person's while supervised")))))

(deftest a-slice-is-never-reviewed-against-no-yardstick
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :groups []})
            s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c}) :nido)]
        (ws/append-entry! p s {:kind :implementation-completed}
                          (pr-str {:format :implementation-completed :summary "done" :artifacts []}))
        (is (= :slice-implemented (at s)))
        (is (= :review-slice (next-stage s)) "never the design-only diff review")
        (testing "a review judged against no yardstick does not review the slice"
          (ws/append-entry! p s {:kind :review}
                            (pr-str {:format :review-report :status :converged :base "main"
                                     :base-rev "a1b2c3d" :rounds 1 :fix-attempts 0
                                     :defects-settled 0 :findings-remaining 0
                                     :targets-reviewed 1 :targets-skipped 0
                                     :report-path nil :yardstick :none}))
          (is (= :slice-implemented (at s)))
          (is (= :review-slice (next-stage s))))))))

(deftest drains-and-slices-are-their-own-origins
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :groups []})
            s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c}) :nido)]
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
  "A converged review of slice `s` judged against recipe version `v`: what slice-unlandable asks of
   a slice before it admits its landing."
  [s v]
  (ws/append-entry! p s {:kind :review}
                    (pr-str {:format :review-report :status :converged :base "main"
                             :base-rev "a1b2c3d" :rounds 1 :fix-attempts 0
                             :defects-settled 0 :findings-remaining 0
                             :targets-reviewed 1 :targets-skipped 0
                             :report-path nil :recipe {:seq v}})))

(deftest positions-owed-follow-the-drains-mode
  ;; [positions-owed-by-mode]
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :groups []})
            s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c}) :nido)]
        (review-passed! s v)
        (drain/clear-slice! p d s [])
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
          (#'ws/forget! p s)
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
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))]
        (drain/record-census! p d {:recipe v :remaining 0 :groups []})
        (drain/grant-autonomy! p d)
        (is (= :drain-closing (at d)))
        (is (= :close-drain (next-stage d)))
        (is (nil? (owes d)) "no gate for an exhausted autonomous drain")
        (drain/revoke-autonomy! p d)
        (is (= :drain-exhausted (at d)))
        (is (some? (owes d)))))))

(deftest an-exhausted-autonomous-drain-with-uncovered-residue-is-the-persons
  ;; [positions-owed-by-mode] [stall-needs-you-as-error] — nido cannot close a drain whose residue no
  ;; landed slice covers, so it comes back to the person as a supervised drain's close does.
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 1 :groups []})
            s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c}) :nido)]
        (drain/clear-slice! p d s [{:site "left" :disposition {:to :closing}}])
        (drain/record-census! p d {:recipe v :remaining 0 :groups []})
        (drain/grant-autonomy! p d)
        (is (= :drain-exhausted (at d)) "its exit does not hold: not nido's to close")
        (is (= :human (mode d)))
        (is (some? (owes d)) "the person is owed its close, as on a supervised drain")))))

(deftest a-cleared-slice-nido-may-not-land-is-the-persons
  ;; [positions-owed-by-mode] [granted-slice-is-the-seats] — on an autonomous drain, a cleared slice
  ;; slice-unlandable refuses is never nido's to land, so it is owed as on a supervised drain.
  (with-tmp
    (fn [_]
      (let [d (drain/start-drain! p {:established-by {:commit "abcdef1"} :exit "x"})
            v (drain/approve-recipe! p d (drain/propose-recipe! p d {:reason "r" :recipe a-recipe}))
            c (drain/record-census! p d {:recipe v :remaining 4 :groups []})
            s (drain/start-slice! p d (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census c}) :nido)]
        (drain/clear-slice! p d s [])
        (drain/grant-autonomy! p d)
        (testing "its review has not passed: refused, so the person's"
          (is (= :slice-cleared (at s)))
          (is (= :human (mode s))))
        (testing "once admitted, nido's"
          (review-passed! s v)
          (is (= :slice-autonomous (at s)))
          (is (= :mechanical (mode s))))))))
