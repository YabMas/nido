(ns nido.coordinator.record.drain-test
  "A drain's records are read off its own ledger, appended only through record-drain, and every
   append refuses what its citations do not support."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.workstream :as ws]
   [nido.core.client :as client]
   [nido.test.drain-claim :refer [claimed!]]
   [nido.test.units :as units]))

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
        c    (drain/record-census! p d {:recipe v :remaining 10 :groups [{:group "quiz" :n 4}]})]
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
                                       (pr-str {:format :census :recipe 2 :remaining 0 :groups [] :by :nido}))))))))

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
        (is (refused? #(drain/record-census! p d {:recipe (dec version) :remaining 3 :groups []})))))))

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
          (let [c (drain/record-census! p d {:recipe v :remaining 5 :groups []})
                plan (drain/plan-slice! p d {:sites ["quiz"] :rests-on [] :census c})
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
            newer (drain/record-census! p d {:recipe version :remaining 9 :groups []})]
        (is (refused? #(drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})))
        (let [a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census newer})
              b (drain/plan-slice! p d {:sites ["b"] :rests-on [a] :start :on-top :census newer})
              b2 (drain/plan-slice! p d {:sites ["b" "b2"] :rests-on [a] :census newer :replaces b})]
          (is (= {a :open b :replaced b2 :open}
                 (into {} (map (juxt :seq :state)) (drain/plans (ws/read-ws p d)))))
          (drain/withdraw-plan! p d b2 "folded into a")
          (is (= [a] (map :seq (drain/open-plans (ws/read-ws p d)))))
          (is (refused? #(drain/withdraw-plan! p d b2 "again"))))))))

(deftest misfits-clearances-and-residue
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)
            m (drain/record-misfit! p d {:slice s :site "src/a.clj:12" :note "job shape"})]
        (is (= [m] (map :seq (drain/open-misfits (ws/read-ws p d)))))
        (is (refused? #(drain/record-misfit! p d {:slice "ws-not-a-slice" :site "x" :note "y"})))
        (drain/answer-misfit! p d m {:as :carved :site "src/a.clj:12" :disposition {:to :closing}})
        (let [w (ws/read-ws p d)]
          (is (empty? (drain/open-misfits w)))
          (is (= [["src/a.clj:12" {:to :closing}]] (map (juxt :site :disposition) (drain/residue w)))))
        (drain/clear-slice! p d s [{:site "src/b.clj:3" :disposition {:to :closing}}])
        (let [w (ws/read-ws p d)
              [_ item] (drain/residue w)]
          (is (drain/cleared? w s))
          (is (= 2 (count (drain/residue w))))
          (let [f (drain/plan-slice! p d {:sites ["src/b.clj:3"] :rests-on [] :census census})]
            (drain/dispose-residue! p d (:seq item) {:to :follow-up :plan f})
            (is (= {:to :follow-up :plan f} (:disposition (second (drain/residue (ws/read-ws p d))))))))))))

(deftest a-site-the-coordinator-takes-off-a-slice-is-no-longer-its
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            n (drain/plan-slice! p d {:sites ["a" "b" "c" "d"] :rests-on [] :census census})
            s (drain/start-slice! p d n :nido)
            o (drain/start-slice! p d (drain/plan-slice! p d {:sites ["x"] :rests-on [] :census census}) :nido)
            plan #(first (filter (fn [q] (= n (:seq q))) (drain/plans %)))
            held #(let [w (ws/read-ws p d)] (drain/sites-held w s (plan w)))]
        (is (= ["a" "b" "c" "d"] (held)) "nothing taken off: every site of its plan")
        (let [m (drain/record-misfit! p d {:slice s :site "c" :note "only its callers can drain it"})]
          (drain/answer-misfit! p d m {:as :carved :site "c" :disposition {:to :closing}}))
        (is (= ["a" "b" "d"] (held)) "a site carved from its misfit")
        (drain/clear-slice! p d s [{:site "d" :disposition {:to :closing}}
                                   {:site "a:12" :disposition {:to :closing}}])
        (is (= ["a" "b"] (held)) "a site named at its clearance; a part of a site leaves it held")
        (drain/clear-slice! p d o [{:site "b" :disposition {:to :closing}}])
        (is (= ["a" "b"] (held)) "residue another slice left takes nothing off this one")))))

(deftest the-exit-needs-zero-and-covered-residue
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)]
        (drain/clear-slice! p d s [{:site "left" :disposition {:to :closing}}])
        (is (refused? #(drain/observe-exit! p d (constantly true) :person)) "census still reads 10")
        (let [z (drain/record-census! p d {:recipe version :remaining 0 :groups []})]
          (is (refused? #(drain/observe-exit! p d (constantly true) :person)) "residue 'left' is covered by no slice")
          (let [r (drain/plan-slice! p d {:sites ["left"] :rests-on [] :census z})
                rs (drain/start-slice! p d r :nido)]
            (is (refused? #(drain/observe-exit! p d #{s} :person)) "the residue slice has not landed")
            (drain/observe-exit! p d #{s rs} :person)
            (is (some? (drain/exit-observed (ws/read-ws p d))))))))))

(deftest a-refused-verb-leaves-none-of-its-entries
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)
            m (drain/record-misfit! p d {:slice s :site "src/a.clj:12" :note "job shape"})
            entries #(count (:entries (ws/read-ws p d)))
            before  (entries)]
        (testing "a clearance whose residue cites no plan"
          (is (refused? #(drain/clear-slice! p d s [{:site "x" :disposition {:to :closing}}
                                                    {:site "y" :disposition {:to :follow-up :plan 999999}}])))
          (is (not (drain/cleared? (ws/read-ws p d) s)))
          (is (= before (entries))))
        (testing "a clearance whose residue is malformed"
          (is (thrown? clojure.lang.ExceptionInfo
                       (drain/clear-slice! p d s [{:site "x" :disposition {:to :nowhere}}])))
          (is (not (drain/cleared? (ws/read-ws p d) s)))
          (is (= before (entries))))
        (testing "a carved answer whose disposition cites no plan"
          (is (refused? #(drain/answer-misfit! p d m {:as :carved :site "src/a.clj:12"
                                                      :disposition {:to :follow-up :plan 999999}})))
          (is (= [m] (map :seq (drain/open-misfits (ws/read-ws p d)))))
          (is (= before (entries))))
        (testing "a slice start the drain's entry would refuse makes no workstream"
          (let [b  (drain/plan-slice! p d {:sites ["b"] :rests-on [] :census census})
                n  (count (ws/list-ids p))
                at (entries)]
            (is (thrown? clojure.lang.ExceptionInfo (drain/start-slice! p d b :someone)))
            (is (= n (count (ws/list-ids p))))
            (is (= at (entries)))
            (is (some #(= b (:seq %)) (drain/open-plans (ws/read-ws p d))))))
        (testing "a drain whose birth is malformed makes no workstream"
          (let [n (count (ws/list-ids p))]
            (is (thrown? clojure.lang.ExceptionInfo
                         (drain/start-drain! p {:established-by {:ws-id "ws-pattern"} :exit ""})))
            (is (= n (count (ws/list-ids p))))))))))

(deftest the-slice-that-left-residue-never-covers-it
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)]
        (testing "a follow-up is never the leaving slice's own plan"
          (is (refused? #(drain/clear-slice! p d s [{:site "a" :disposition {:to :follow-up :plan a}}]))))
        (drain/clear-slice! p d s [{:site "a" :disposition {:to :closing}}])
        (testing "nor is a re-disposition"
          (let [item (first (drain/residue (ws/read-ws p d)))]
            (is (refused? #(drain/dispose-residue! p d (:seq item) {:to :follow-up :plan a})))))
        (let [z (drain/record-census! p d {:recipe version :remaining 0 :groups []})]
          (is (= ["a"] (map :site (drain/uncovered-residue (ws/read-ws p d) #{s})))
              "the slice that left 'a' has landed, and covers nothing it left")
          (is (refused? #(drain/observe-exit! p d #{s} :person)))
          (let [r  (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census z})
                rs (drain/start-slice! p d r :nido)]
            (is (empty? (drain/uncovered-residue (ws/read-ws p d) #{s rs}))
                "a closing slice planned after the residue covers it once it lands")))))))

(deftest a-follow-up-covers-only-the-site-its-plan-names
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)
            b (drain/plan-slice! p d {:sites ["b"] :rests-on [] :census census})]
        (testing "a follow-up citing a plan that does not name the site is refused"
          (is (refused? #(drain/clear-slice! p d s [{:site "a2" :disposition {:to :follow-up :plan b}}]))))
        (drain/clear-slice! p d s [{:site "a2" :disposition {:to :closing}}])
        (let [item (first (drain/residue (ws/read-ws p d)))]
          (testing "and so is a re-disposition to one"
            (is (refused? #(drain/dispose-residue! p d (:seq item) {:to :follow-up :plan b}))))
          (let [bs (drain/start-slice! p d b :nido)]
            (drain/record-census! p d {:recipe version :remaining 0 :groups []})
            (is (= ["a2"] (map :site (drain/uncovered-residue (ws/read-ws p d) #{s bs})))
                "a landed slice planned for 'b' covers nothing at 'a2'")
            (is (refused? #(drain/observe-exit! p d #{s bs} :person)))))))))

(deftest a-closing-residue-a-started-plan-covers-is-not-disposed-again
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)]
        (drain/clear-slice! p d s [{:site "a2" :disposition {:to :closing}}])
        (let [item (first (drain/residue (ws/read-ws p d)))
              r    (drain/plan-slice! p d {:sites ["a2"] :rests-on [] :census census})
              b    (drain/plan-slice! p d {:sites ["a2"] :rests-on [] :census census})]
          (is (not (refused? #(drain/dispose-residue! p d (:seq item) {:to :closing})))
              "a plan covering it that has not started leaves it open to a new disposition")
          (drain/start-slice! p d r :nido)
          (is (refused? #(drain/dispose-residue! p d (:seq item) {:to :follow-up :plan b}))
              "a closing plan made after it and started covers it, as the closure reads it"))))))

(deftest residue-whose-covering-slice-was-given-up-on-is-disposed-again
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            a (drain/plan-slice! p d {:sites ["a"] :rests-on [] :census census})
            s (drain/start-slice! p d a :nido)]
        (drain/clear-slice! p d s [{:site "a2" :disposition {:to :closing}}])
        (let [item (first (drain/residue (ws/read-ws p d)))
              r    (drain/plan-slice! p d {:sites ["a2"] :rests-on [] :census census})
              b    (drain/plan-slice! p d {:sites ["a2"] :rests-on [] :census census})
              rs   (drain/start-slice! p d r :nido)]
          (ws/append-entry! p rs {:kind :closed} (pr-str {:format :closed :outcome :dismissed :note "given up"}))
          (is (not (refused? #(drain/dispose-residue! p d (:seq item) {:to :follow-up :plan b})))
              "a slice closed without landing covers nothing, so the item is open to a new disposition"))))))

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
            (drain/record-census! p d {:recipe v :remaining 3 :groups []})
            (is (= :draining (at) (standing)))
            (drain/record-census! p d {:recipe v :remaining 0 :groups []})
            (is (= :drain-exhausted (at) (standing)))))))))

(deftest a-slice-position-follows-its-records
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s   (drain/start-slice! p d (drain/plan-slice! p d {:sites ["quiz"] :rests-on [] :census census}) :nido)
            pos #(drain/slice-position p (ws/read-ws p s))]
        (is (= :slice-started (pos)))
        (ws/append-entry! p s {:kind :implementation-completed}
                          (pr-str {:format :implementation-completed :summary "done" :artifacts []}))
        (is (= :slice-implemented (pos)) "implemented, never read as started")
        (drain/clear-slice! p d s [])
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

(deftest a-census-keeps-its-exempt-list-exactly-when-it-has-one
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [version census]} (with-recipe-and-census d)
            with  (drain/record-census! p d {:recipe version :remaining 2 :groups []
                                             :exempt [{:site "a.b" :why "generated"}]})
            empty (drain/record-census! p d {:recipe version :remaining 1 :groups [] :exempt []})
            by    (into {} (map (juxt :seq identity)) (drain/censuses (ws/read-ws p d)))]
        (is (not (contains? (by census) :exempt)) "a reading without a list reads back without one")
        (is (= [{:site "a.b" :why "generated"}] (:exempt (by with))))
        (is (= [] (:exempt (by empty))) "an empty list reports none exempt")
        (is (thrown? clojure.lang.ExceptionInfo
                     (drain/record-census! p d {:recipe version :remaining 1 :groups []
                                                :exempt [{:site "x"}]}))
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
            (with-redefs [ws/entry-at-seq (fn [_ _ _] {:format :autonomy-granted :recipe 3 :by :person})]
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
            plan (drain/plan-slice! p d {:sites ["quiz"] :rests-on [] :census census})
            s    (drain/start-slice! p d plan :nido)]
        (is (refused? #(drain/grant-landing! p d {:slice s})) "supervised: the person's")
        (drain/grant-autonomy! p d)
        (is (refused? #(drain/grant-landing! p d {:slice "ws-other"})) "no slice of the drain")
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
        (drain/record-census! p d {:recipe version :remaining 0 :groups []})
        (is (refused? #(drain/observe-exit! p d (constantly true) :nido)) "supervised: the person's close")
        (drain/grant-autonomy! p d)
        (drain/observe-exit! p d (constantly true) :nido)
        (is (= :nido (:by (drain/exit-observed (ws/read-ws p d)))))))))

(deftest a-slices-landing-is-under-way-while-its-held-grant-has-not-failed
  ;; [positions-owed-by-mode] [landing-refusal-marked]: read off the slice's units, never its steps.
  (with-tmp
    (fn [_]
      (let [d (chartered)
            {:keys [census]} (with-recipe-and-census d)
            s    (drain/start-slice! p d (drain/plan-slice! p d {:sites ["quiz"] :rests-on [] :census census}) :nido)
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
