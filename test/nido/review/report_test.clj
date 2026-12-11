(ns nido.review.report-test
  (:require
   [nido.test.old-records :as old-records]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [cheshire.core :as json]
   [nido.review.report :as report]))

(use-fixtures :each old-records/writes-old-records)

(def clock (constantly (java.time.Instant/parse "2026-06-30T14:00:00Z")))

(defn- drive [events]
  (reduce (fn [r e] (report/apply-event r e clock))
          nil events))

(deftest init-sets-running-shape
  (let [r (report/init {:run-id "review-1" :cwd "/w" :base "main"
                        :started-at "2026-06-30T14:00:00Z"})]
    (is (= 1 (:schema r)))
    (is (= "running" (:status r)))
    (is (= {:cwd "/w" :base "main" :base-rev nil :files []} (:target r)))
    (is (= [] (:rounds r)))
    (is (nil? (:summary r)))))

(deftest machinery-sits-beside-the-target-and-not-inside-it
  (let [machinery {:root "/Users/x/Code/nido/src" :rev "cafe1234"}
        r (report/init {:run-id "review-1" :cwd "/w" :base "main"
                        :started-at "2026-06-30T14:00:00Z"
                        :machinery machinery})]
    (is (= machinery (:machinery r))
        "which copy of the loop ran is what tells a live defect in it from an artefact of a stale invocation")
    (is (nil? (:machinery (:target r)))
        "a run reviewing nido's own repo carries two revisions, and folding them together loses the distinction")))

(deftest a-report-with-no-machinery-stamp-still-has-the-key
  (let [r (report/init {:run-id "review-1" :cwd "/w" :base "main"
                        :started-at "2026-06-30T14:00:00Z"})]
    (is (contains? r :machinery)
        "present-and-nil, like :base-rev and :reason — a reader asks one question rather than two")))

(deftest what-the-caller-seeded-survives-the-whole-fold
  (let [machinery {:root "/Users/x/Code/nido/src" :rev "cafe1234"}
        context   {:has ["workstream ledger" "convergence cache"]
                   :missing ["design record" "project stance"]}
        final (reduce (fn [r e] (report/apply-event r e clock))
                      (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"
                                    :context context :machinery machinery})
                      [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
                       {:event :phase-started :iter 1 :phase :review :at "t1"}
                       {:event :phase-finished :iter 1 :phase :review :at "t2"
                        :ctx {:findings [] :overall-correctness "correct"}}
                       {:event :run-finalized :status :clean :at "t3"}])]
    (is (= machinery (:machinery final))
        "the loop cannot know which copy of itself is running, so a fold that overwrites the caller's answer leaves nothing able to tell a live defect from a stale invocation")
    (is (= context (get-in final [:target :context]))
        "whether the run reached the ledger, the cache, a design record and a stance is what says the report is worth trusting, and only the caller can answer it")))

(deftest a-record-runs-stamps-survive-the-engine-starting
  (let [tree    {:rev "71b6968e" :ahead 28}
        subject {:kind "baseline" :seq 39}
        launch  {:caller "cli" :max-iters 4}
        seeded  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"
                                  :launch launch})
                    (report/with-subject subject)
                    (report/with-judged-tree "/tmp/r/tree" tree))
        started (report/apply-event seeded
                                    {:event :run-started :run-id "r" :cwd "/w" :base nil :at "t1"}
                                    clock)]
    (is (= tree (get-in started [:target :tree]))
        "the judged revision outlives the produced directory, and without it no record run's report can say which tree its judges read")
    (is (= "/tmp/r/tree" (get-in started [:target :code-cwd])))
    (is (= subject (get-in started [:target :subject]))
        "what the run was pointed at is where a run that judged past a newer entry is read")
    (is (= launch (:launch started))
        "which caller started the run is what tells a duplicate from a re-run somebody wanted")
    (is (= "t1" (:started-at started))
        "the engine's own start is the run's start")))

(deftest review-round-records-findings-and-target
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :targets-resolved :iter 1 :at "t1a" :base-rev "BASE"
             :files ["src/a.clj" "src/b.clj"]
             :targets [{:label "one" :stack? false :status "pending"}
                       {:label "stack" :stack? true :status "pending"}]}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "bug" :file "/w/a.clj" :line-start 5 :line-end 6}]
                   :overall-correctness "incorrect"
                   :base-rev "BASE" :manifest "src/a.clj\nsrc/b.clj"}}])
        round (first (:rounds r))
        review (first (:phases round))]
    (is (= 1 (:round round)))
    (is (= "running" (:status round)))
    (is (= "review" (:phase review)))
    (is (= "ok" (:status review)))
    (is (= "incorrect" (:overall-correctness review)))
    (is (= 1 (count (:findings review))))
    (is (= "BASE" (:base-rev (:target r))))
    (is (= ["src/a.clj" "src/b.clj"] (:files (:target r))))
    (is (= 1 (:layers (:target r)))
        "the stack target is not a layer")))

(deftest targets-resolved-populates-the-target-before-any-review-finishes
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :targets-resolved :iter 1 :at "t1a" :base-rev "BASE"
             :files ["src/a.clj" "src/b.clj" "src/c.clj"]
             :targets [{:label "lower" :stack? false :status "pending"}
                       {:label "upper" :stack? false :status "skipped"}
                       {:label "stack" :stack? true :status "pending"}]}])
        review (first (:phases (first (:rounds r))))]
    ;; This is the state an INTERRUPTED run leaves behind: the review phase has
    ;; not finished and never will, and the report still says what it was for.
    (is (= "running" (:status review)))
    (is (= "BASE" (:base-rev (:target r))))
    (is (= 3 (count (:files (:target r)))))
    (is (= 2 (:layers (:target r))))
    (is (= ["lower" "upper" "stack"] (mapv :label (:layers review))))
    (is (= ["pending" "skipped" "pending"] (mapv :status (:layers review))))))

(deftest a-stack-carrying-no-brief-is-missing-layer-briefs
  ;; Four layers arrived with no parseable brief, and the run's target said it
  ;; was missing nothing: no reviewer was told what any layer claimed.
  (let [resolve (fn [targets]
                  (drive [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
                          {:event :phase-started :iter 1 :phase :review :at "t1"}
                          {:event :targets-resolved :iter 1 :at "t1a" :base-rev "BASE"
                           :files [] :targets targets}]))
        none    (resolve [{:label "lower" :stack? false :status "pending" :brief? false}
                          {:label "upper" :stack? false :status "pending" :brief? false}
                          {:label "stack" :stack? true :status "pending"}])
        one     (resolve [{:label "lower" :stack? false :status "pending" :brief? true}
                          {:label "upper" :stack? false :status "pending" :brief? false}
                          {:label "stack" :stack? true :status "pending"}])]
    (is (= ["layer briefs"] (get-in none [:target :context :missing])))
    (is (not-any? #{"layer briefs"} (get-in one [:target :context :missing]))
        "one layer's brief is a brief to read")
    (is (= [true false] (keep :brief? (:layers (first (:phases (first (:rounds one)))))))
        "each layer row says whether its brief was read")))

(deftest a-finished-review-replaces-the-seeded-rows-with-its-own
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :targets-resolved :iter 1 :at "t1a" :base-rev "BASE"
             :files [] :targets [{:label "one" :stack? false :status "pending"}]}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "bug" :from-layer "one"}]
                   :reviews  [{:target {:label "one"}}]
                   :skipped  []}}])
        review (first (:phases (first (:rounds r))))]
    (is (= [{:label "one" :status "reviewed" :stack? false :findings 1}]
           (:layers review))
        "the finished payload owns the rows; the seed only carries the round")))

(deftest a-converged-target-keeps-its-place-in-the-stack
  ;; to-review hands back two vectors, and the rows used to be concatenated in
  ;; that order — so a layer moved to the bottom of the list in the round it
  ;; converged, which reads as leaving the stack rather than as being unchanged.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :targets-resolved :iter 1 :at "t1a" :base-rev "B" :files []
             :targets [{:label "two" :index 2 :stack? false :status "pending"}
                       {:label "stack" :stack? true :status "pending"}
                       {:label "one" :index 1 :stack? false :status "skipped"}
                       {:label "three" :index 3 :stack? false :status "skipped"}]}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :reviews [{:target {:label "two" :index 2}}
                             {:target {:label "stack" :stack? true}}]
                   :skipped [{:label "one" :index 1} {:label "three" :index 3}]}}])
        review (first (:phases (first (:rounds r))))]
    (is (= ["one" "two" "three" "stack"] (mapv :label (:layers review)))
        "the finished payload is in stack order, composition last")))

(deftest seeded-rows-are-in-the-same-order-the-finished-ones-will-be
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :targets-resolved :iter 1 :at "t1a" :base-rev "B" :files []
             :targets [{:label "two" :index 2 :stack? false :status "pending"}
                       {:label "stack" :stack? true :status "pending"}
                       {:label "one" :index 1 :stack? false :status "skipped"}]}])
        review (first (:phases (first (:rounds r))))]
    (is (= ["one" "two" "stack"] (mapv :label (:layers review))))
    (is (= ["skipped" "pending" "pending"] (mapv :status (:layers review)))
        "a target sits in the same place from the moment it is named")))

(deftest an-unnumbered-row-keeps-the-order-it-arrived-in
  ;; A report written before :index existed, and the stack-of-one case that has
  ;; no layers to number. Stable sort, so nothing is shuffled.
  (is (= ["b" "a" "c"]
         (mapv :label (report/in-stack-order [{:label "b"} {:label "a"} {:label "c"}]))))
  (is (= ["b" "a" "stack"]
         (mapv :label (report/in-stack-order
                       [{:label "b"} {:label "stack" :stack? true} {:label "a"}])))
      "the composition still sorts last without any numbers around it"))

(deftest warden-and-fix-fill-in-the-round
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}] :overall-correctness "x"
                   :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden   {:decision :continue :reason "real"}
                   :findings [{:id "aa11" :title "b" :owner-layer "a"
                               :disposition :fix :handle "aa11" :sweep false}]}}
            {:event :phase-started :iter 1 :phase :fix :at "t5"}
            {:event :phase-finished :iter 1 :phase :fix :at "t6"
             :ctx {:history [{:iter 1 :fixes [{:layer "a" :commit "abc1234567"}]
                            :fixed-count 1}]}}])
        phases (:phases (first (:rounds r)))
        warden  (some #(when (= "warden" (:phase %)) %) phases)
        fix    (some #(when (= "fix" (:phase %)) %) phases)]
    (is (= "continue" (:decision warden)))
    (is (= [{:id "aa11" :owner-layer "a" :disposition :fix
             :handle "aa11" :sweep false}]
           (:rulings warden))
        "a ruling is the decision recorded against the finding, not the whole finding")
    (is (= [{:layer "a" :commit "abc1234567"}] (:fixes fix)))
    (is (= 1 (:fixed-count fix)))))

(deftest the-warden-phase-records-what-it-raised-as-well-as-what-it-ruled
  ;; A ruling row is an id and a disposition — enough to say what was decided
  ;; about a finding, not enough to say what the finding was. The review phase
  ;; folded before a promotion existed, so without this the report holds a
  ;; decision about a defect it never names.
  (let [promoted {:id "p1" :title "endpoint-only leaves the credentials in"
                  :file "src/speech/transport.clj" :line-start 288 :line-end 288
                  :priority 1 :from-layer "warden"}
        r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [] :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden {:decision :continue :reason "a sibling stands"}
                   :promoted [promoted]
                   :findings [(assoc promoted :disposition :fix :handle "p1"
                                     :owner-layer "speech-transport" :sweep false)]}}])
        warden (some #(when (= "warden" (:phase %)) %) (:phases (first (:rounds r))))]
    (is (= [promoted] (:promoted warden)))
    (is (= ["p1"] (map :id (:rulings warden)))
        "and it is ruled on like any other finding of the round"))
  (testing "a round that promoted nothing says nothing about promotions"
    (let [r (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :review :at "t1"}
              {:event :phase-finished :iter 1 :phase :review :at "t2"
               :ctx {:findings [] :base-rev "B" :manifest "a"}}
              {:event :phase-started :iter 1 :phase :warden :at "t3"}
              {:event :phase-finished :iter 1 :phase :warden :at "t4"
               :ctx {:warden {:decision :stop :reason "clean"}
                     :promoted [] :findings []}}])
          warden (some #(when (= "warden" (:phase %)) %) (:phases (first (:rounds r))))]
      (is (not (contains? warden :promoted))))))

(deftest an-indeterminate-warden-phase-keeps-the-answer-it-could-not-use
  ;; The parser's reason was all the phase kept, and one malformed answer held a
  ;; full set of rulings that then survived only in agent.log.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden {:decision :indeterminate :cause :unusable-answer
                            :reason "no json decision block"
                            :result-text "{\"findings\": [...]}"
                            :relaunched {:cause :launch-failed :reason "529 Overloaded"}}
                   :findings []}}])
        warden (some #(when (= "warden" (:phase %)) %) (:phases (first (:rounds r))))]
    (is (= "{\"findings\": [...]}" (:result-text warden)))
    (is (= {:cause "launch-failed" :reason "529 Overloaded"} (:relaunched warden))
        "a retried round says what the first asking failed on")))

(deftest new-round-closes-the-previous-as-continued
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}] :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:history [{:iter 1 :fixes [{:layer nil :commit "c1"}] :fixed-count 1}]}}
            {:event :phase-started :iter 2 :phase :review :at "t5"}])]
    (is (= "continued" (:status (first (:rounds r)))))
    (is (= "t4" (:ended-at (first (:rounds r)))))
    (is (= 2 (count (:rounds r))))
    (is (= "running" (:status (second (:rounds r)))))))

(deftest review-error-fails-round-and-run
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-errored :iter 1 :phase :review :at "t2"
             :error "codex review failed"}
            {:event :run-finalized :status :review-failed :ctx {} :at "t3"}])
        review (first (:phases (first (:rounds r))))]
    (is (= "error" (:status review)))
    (is (= "codex review failed" (:error review)))
    (is (= "failed" (:status (first (:rounds r)))))
    (is (= "review-failed" (:status r)))
    (is (= "t3" (:ended-at r)))))

(deftest clean-review-finalizes-clean
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []}}
            {:event :run-finalized :status :clean :ctx {} :at "t3"}])]
    (is (= "clean" (:status (first (:rounds r)))))
    (is (= "clean" (:status r)))
    (is (= {:rounds 1 :fix-attempts 0 :final-status "clean"} (:summary r)))))

(deftest a-round-that-read-nothing-is-not-clean
  ;; Both rounds end with an empty finding list; only one of them had a reviewer
  ;; look at anything. Nothing downstream can recover the difference, so the
  ;; round has to carry it.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :reviews [{:target {:label "stack" :stack? true}
                              :status :nothing-to-review}]}}
            {:event :run-finalized :status :nothing-to-review :ctx {} :at "t3"}])
        row (first (:layers (first (:phases (first (:rounds r))))))]
    (is (= "nothing-to-review" (:status (first (:rounds r)))))
    (is (= "nothing-to-review" (:status row)))
    (is (nil? (:findings row)) "no finding tally on a target nobody read")))

(deftest a-round-that-went-back-for-a-second-reading-is-not-clean
  ;; A round that read a patch nothing had read quiet before found nothing AND
  ;; settled nothing: convergence is earned by two such readings, so the run
  ;; went back for the other one. Reported clean, it is the round that ended the
  ;; run — and the report is the only place a reader can tell the two apart,
  ;; since both hold an empty finding list and no warden.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :read-once ["core"]
                   :reviews [{:target {:label "core" :index 1} :status :clean}]}}
            {:event :phase-started :iter 2 :phase :review :at "t3"}
            {:event :phase-finished :iter 2 :phase :review :at "t4"
             :ctx {:findings []
                   :reviews [{:target {:label "core" :index 1} :status :clean}]}}
            {:event :run-finalized :status :clean :ctx {} :at "t5"}])
        [one two] (:rounds r)
        row (first (:layers (first (:phases one))))]
    (is (= "read-once" (:status one)))
    (is (= "clean" (:status two)) "the round that paired it is the clean one")
    (is (true? (:read-once row))
        "and the layer row says which reading it was, beside the count that
         reads the same on both rounds")
    (is (= ["core"] (:read-once (first (:phases one)))))))

(deftest a-warden-stop-over-a-layer-read-once-is-not-a-stopped-round
  ;; The warden rules on findings and is never told which layers are on their
  ;; first reading, so its stop is about the findings and not about the run. The
  ;; round holds both halves of that, and only this status says so.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:id "aa11" :title "x"}]}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden {:decision :stop :reason "all settled"}
                   :read-once ["core"]
                   :findings [{:id "aa11" :title "x" :disposition :closed}]}}
            {:event :run-finalized :status :clean :ctx {} :at "t5"}])]
    (is (= "read-once" (:status (first (:rounds r)))))))

(deftest one-empty-layer-among-several-is-still-a-clean-round
  ;; The gate is EVERY read target, not any: a stack routinely holds one layer
  ;; whose diff a rebase emptied, and calling that round unreviewed would hide a
  ;; genuine clean bill on the layers that did have content.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :reviews [{:target {:label "one" :index 1} :status :nothing-to-review}
                             {:target {:label "two" :index 2} :status :clean}]}}
            {:event :run-finalized :status :clean :ctx {} :at "t3"}])]
    (is (= "clean" (:status (first (:rounds r)))))))

(deftest fix-noop-round-does-not-inherit-prior-commit
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}] :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:history [{:iter 1 :commit "c1" :fixed-count 2
                              :fixes [{:layer nil :commit "c1" :handed ["aa11" "bb22"]
                                       :fixed-count 2}]}]}}
            {:event :phase-started :iter 2 :phase :review :at "t5"}
            {:event :phase-finished :iter 2 :phase :review :at "t6"
             :ctx {:findings [{:title "b"}] :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 2 :phase :fix :at "t7"}
            ;; round-2 fix is a NOOP: history STILL has only the iter-1 entry
            {:event :phase-finished :iter 2 :phase :fix :at "t8"
             :ctx {:history [{:iter 1 :commit "c1" :fixed-count 2
                              :fixes [{:layer nil :commit "c1" :handed ["aa11" "bb22"]
                                       :fixed-count 2}]}]}}
            {:event :run-finalized :status :fix-noop :at "t9"}])
        r2-fix (->> (:rounds r) second :phases (some #(when (= "fix" (:phase %)) %)))]
    (is (nil? (:commit r2-fix)) "round-2 noop fix must not inherit round-1's commit")
    (is (nil? (:fixed-count r2-fix)) "round-2 noop fix has no fixed-count")
    (is (= 2 (:fix-attempts (:summary r))) "summary counts only the one real fix")))

(deftest the-summary-separates-repairs-nobody-ran
  ;; A repair nobody executed and a REPL-checked one published as one count,
  ;; and the debt reached a reader only when the design judge restated it.
  (let [fixes [{:layer "a" :commit "c1" :handed ["h1" "h2"] :repaired ["h1"] :fixed-count 1
                :verified {:ran? false :stated? false}}
               {:layer "b" :commit "c2" :handed ["h3"] :repaired ["h3"] :fixed-count 1
                :verified {:ran? true :what "bb test"}}]
        r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :fix :at "t1"}
            {:event :phase-finished :iter 1 :phase :fix :at "t2"
             :ctx {:fixes fixes
                   :history [{:iter 1 :fixed-count 2 :fixes fixes}]}}
            {:event :run-finalized :status :max-iters :at "t3"}])]
    (is (= 1 (:repairs-unverified (:summary r)))
        "the one id the unverified fixer repaired — not the one it left, not the verified one")))

(deftest repairs-dispatched-counts-every-launched-fixer-not-only-the-landed-ones
  ;; `:fixed-count` is written only by a LANDED fix, so a round whose fixer
  ;; wrote nothing summed to zero: two findings handed to a fixer that ran for
  ;; thirty minutes were published as "0 repairs dispatched", under a name and a
  ;; docstring that both promise dispatched. Every row naming a fixer the stage
  ;; launched carries `:handed`, and that is the list the fixer's own prompt was
  ;; built from.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}] :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:history [{:iter 1 :fixed-count 1
                              :fixes [{:layer "lower" :commit "c1" :handed ["aa11"]
                                       :fixed-count 1}]}]
                   :rolled-back [{:layer "middle" :handed ["bb22"] :conflicted ["x"]}]
                   :declined [{:layer "upper" :handed ["cc33" "dd44"] :timed-out? true}]
                   :launch-failed [{:layer "top" :handed ["ee55"] :exit-code 1}]
                   :unattempted [{:layer "highest" :handed ["ff66"]}]}}
            {:event :run-finalized :status :fix-conflicted :ctx {} :at "t5"}])]
    (is (= 4 (:fix-attempts (:summary r)))
        "one landed, one the stack rolled back and two handed to the fixer its
         budget killed — every one of them was a repair this run asked for. The
         layer the abort never reached and the fixer claude refused at the door
         are not: nothing was handed to a fixer that never ran")
    (is (= [{:layer "top" :handed ["ee55"] :exit-code 1}]
           (->> r :rounds first :phases (some #(when (= "fix" (:phase %)) %)) :launch-failed))
        "and the launch that never started is on the phase, exit and all, rather
         than nowhere")))

(deftest a-fixer-stranded-by-a-moved-workspace-was-still-dispatched
  ;; review-1e4b6342 published `0 repairs dispatched` over three fixers that ran
  ;; for 36 minutes. A fixer the stage stopped on before settling is a repair the
  ;; run asked for, whatever became of it, and its row is where its patch is.
  (let [row {:layer "middle" :handed ["bb22" "cc33"] :patch "/runs/r/fix-middle-round-1.patch"}
        r   (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :fix :at "t1"}
              {:event :phase-finished :iter 1 :phase :fix :at "t2"
               :ctx {:history [{:iter 1 :fixed-count 1
                                :fixes [{:layer "lower" :commit "c1" :handed ["aa11"]
                                         :fixed-count 1}]}]
                     :stranded [row]
                     :unattempted [{:layer "upper" :handed ["dd44"]}]}}
              {:event :run-finalized :status :workspace-drifted :ctx {} :at "t3"}])]
    (is (= 3 (:fix-attempts (:summary r)))
        "the landed one and both findings the stranded fixer was handed; not the
         layer the stop never reached")
    (is (= [row] (->> r :rounds first :phases (some #(when (= "fix" (:phase %)) %)) :stranded)))))

(deftest a-fix-phase-that-threw-still-says-what-it-did
  ;; review-1e4b6342's fix phase held one key, `error`, for a phase that ran
  ;; 36 minutes and launched three fixers — and the summary read
  ;; `fix-attempts 0` off it. The account the stage carried out is folded the
  ;; way a finished phase's is, under the error rather than instead of it.
  (let [msg "could not return the working copy to the top of the stack"
        r   (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :fix :at "t1"}
              {:event :phase-errored :iter 1 :phase :fix :at "t2" :error msg
               :ctx {:history [{:iter 1 :fixed-count 1
                                :fixes [{:layer "lower" :commit "c1" :handed ["aa11"]
                                         :fixed-count 1}]}]
                     :fixes [{:layer "lower" :commit "c1" :handed ["aa11"] :fixed-count 1}]
                     :stranded [{:layer "middle" :handed ["bb22"]}]
                     :unattempted [{:layer "upper" :handed ["cc33" "dd44"]}]}}
              {:event :run-finalized :status :stack-unmovable :ctx {} :at "t3"}])
        fix (first (:phases (first (:rounds r))))]
    (is (= "error" (:status fix)) "it is still the phase that failed")
    (is (= msg (:error fix)))
    (is (= ["lower"] (mapv :layer (:fixes fix))))
    (is (= [{:layer "upper" :handed ["cc33" "dd44"]}] (:unattempted fix))
        "the layer it never reached, rather than the absence of an err.log")
    (is (= 2 (:fix-attempts (:summary r)))
        "the landed repair and the stranded fixer were both dispatched; the owed
         layer was not")
    (is (= {:round 1 :phase "fix" :message msg} (report/errored r))
        "and the run can name where it stopped, which is what its readers title it by")))

(deftest an-errored-phase-with-no-account-keeps-the-rows-it-had
  ;; The engine hands over no ctx for a stage that gave none. If it handed the
  ;; one the stage was GIVEN, folding it would replace the rows the round seeded
  ;; before any reviewer ran with the empty ones that ctx implies.
  (let [r  (drive
            [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
             {:event :phase-started :iter 1 :phase :review :at "t1"}
             {:event :targets-resolved :iter 1 :base-rev "B" :files ["a.clj"]
              :targets [{:label "lower" :index 1 :status "pending"}]}
             {:event :phase-errored :iter 1 :phase :review :at "t2"
              :error "codex review failed"}
             {:event :run-finalized :status :review-failed :ctx {} :at "t3"}])
        ph (first (:phases (first (:rounds r))))]
    (is (= ["lower"] (mapv :label (:layers ph))))
    (is (= {:round 1 :phase "review" :message "codex review failed"} (report/errored r)))))

(deftest an-errored-phase-keeps-jj-s-own-words
  (let [err "Error: The working copy is stale (not updated since operation 77aa00)."
        r   (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 2 :phase :review :at "t1"}
              {:event :phase-errored :iter 2 :phase :review :at "t2"
               :error "jj could not resolve a merge base — cwd is not a reviewable workspace"
               :failure {:exit 1 :err err :base "main"}}
              {:event :run-finalized :status :review-failed :ctx {} :at "t3"}])
        ph  (first (:phases (first (:rounds r))))]
    (is (= "error" (:status ph)))
    (is (= [1 err "main"] ((juxt :exit :err :base) ph))
        "the message is the stage's reading of the refusal; the stderr is the refusal, and
         the run dir holds no other copy of it")))

(deftest a-failed-layer-row-carries-its-reviewer-s-last-line
  (let [ph (first (:phases (first (:rounds
            (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :review :at "t1"}
              {:event :phase-errored :iter 1 :phase :review :at "t2" :error "codex review failed"
               :ctx {:reviews [] :failed [{:label "upper" :index 2 :last-line "ERROR: model stream closed"}
                                          {:label "lower" :index 1}]
                     :review-aborted? true}}])))))]
    (is (= {"upper" "ERROR: model stream closed" "lower" nil}
           (into {} (map (juxt :label :last-line)) (:layers ph)))
        "`codex review failed` names no cause; the reviewer's last line usually does, and a row
         without one leaves a reader 100 KB of log to search")))

(deftest an-aborted-review-phase-keeps-what-its-survivors-found
  ;; The review stage now gives an account of a round it lost a reviewer in.
  ;; Folded as a finished phase, the account is what the rows are rebuilt from,
  ;; so the target that failed has to be in it or the round forgets it had one.
  (let [u  {:signal :usage-limit :message "You've hit your usage limit."
            :retry-at "Sep 22nd, 2026 1:14 PM"}
        r  (drive
            [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
             {:event :phase-started :iter 1 :phase :review :at "t1"}
             {:event :targets-resolved :iter 1 :base-rev "B" :files ["a.clj"]
              :targets [{:label "lower" :index 1 :status "pending"}
                        {:label "upper" :index 2 :status "pending"}]}
             {:event :target-moved :iter 1 :label "lower" :status "reviewed" :findings 1}
             {:event :target-moved :iter 1 :label "upper" :status "error"}
             {:event :phase-errored :iter 1 :phase :review :at "t2"
              :error (:message u)
              :ctx {:findings [{:id "p1" :title "Pin the speech impl" :from-layer "lower"}]
                    :reviews  [{:target {:label "lower" :index 1} :findings [{:id "p1"}]}]
                    :failed   [{:label "upper" :index 2}]
                    :review-aborted? true}}
             {:event :run-finalized :status :reviewer-unavailable
              :ctx {:unavailable u} :at "t3"}])
        ph (first (:phases (first (:rounds r))))]
    (is (= [["lower" "reviewed"] ["upper" "error"]] (mapv (juxt :label :status) (:layers ph)))
        "the lost target is still rowed as the one the reviewer died on")
    (is (= ["Pin the speech impl"] (mapv :title (:findings ph)))
        "the finding's body, where the row alone said `findings: 1`")
    (is (= "error" (:status ph)) "and the phase is still the one that failed")
    (is (= {:unavailable u} (:reason r))
        "the remedy and the reset hour, on the one key every reader of a finished
         run is sent to — it was null")))

(deftest a-run-no-phase-of-which-threw-names-no-error
  (is (nil? (report/errored
             (drive [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
                     {:event :phase-started :iter 1 :phase :review :at "t1"}
                     {:event :phase-finished :iter 1 :phase :review :at "t2"
                      :ctx {:findings []}}
                     {:event :run-finalized :status :clean :ctx {} :at "t3"}])))))

(deftest a-report-that-filed-a-dead-launch-as-a-decline-still-counts-it-as-none
  ;; report.json outlives the code that wrote it, and a later run re-summarizes
  ;; one it settles as an orphan — so a launch that never started, recorded as a
  ;; `:declined` row with `:ran? false`, must still count as no fixer.
  (let [r (report/orphaned
           {:run-id "r" :status "running"
            :rounds [{:round 1 :status "running"
                      :phases [{:phase "fix" :status "ok"
                                :declined [{:layer "core" :ran? true :handed ["aa11"]}
                                           {:layer "top" :ran? false :handed ["bb22"]}]}]}]}
           "t9")]
    (is (= 1 (:fix-attempts (:summary r))))))

(defn- through-json
  "`r` as a reader of the sealed report holds it — its loop stream's :report-final carries it
   through JSON."
  [r]
  (json/parse-string (json/generate-string r) true))

;; ---- rows moving while the phase is still running ------------------------

(def ^:private resolved
  [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
   {:event :phase-started :iter 1 :phase :review :at "t1"}
   {:event :targets-resolved :iter 1 :at "t1a" :base-rev "BASE" :files []
    :targets [{:label "lower" :stack? false :status "pending"}
              {:label "upper" :stack? false :status "pending"}
              {:label "stack" :stack? true  :status "pending"}]}])

(defn- rows [r]
  (:layers (first (:phases (first (:rounds r))))))

(deftest a-target-moves-its-own-row-and-only-its-own
  (let [r (drive (concat resolved
                         [{:event :target-moved :iter 1 :at "t2"
                           :label "lower" :status "running"}
                          {:event :target-moved :iter 1 :at "t3"
                           :label "lower" :status "reviewed" :findings 2}]))]
    (is (= ["reviewed" "pending" "pending"] (mapv :status (rows r))))
    (is (= 2 (:findings (first (rows r)))))))

(deftest a-row-never-moves-backwards
  ;; Targets report from worker threads; a late `running` arriving after the
  ;; `reviewed` it belongs to must not un-finish a target that is done.
  (let [r (drive (concat resolved
                         [{:event :target-moved :iter 1 :at "t2"
                           :label "lower" :status "reviewed" :findings 1}
                          {:event :target-moved :iter 1 :at "t3"
                           :label "lower" :status "running"}]))]
    (is (= "reviewed" (:status (first (rows r)))))
    (is (= 1 (:findings (first (rows r)))))))

(deftest a-move-for-an-unknown-label-changes-nothing
  (let [r (drive (concat resolved
                         [{:event :target-moved :iter 1 :at "t2"
                           :label "not-a-target" :status "reviewed" :findings 9}]))]
    (is (= ["pending" "pending" "pending"] (mapv :status (rows r))))))

(deftest a-skipped-row-is-not-reopened-by-a-move
  (let [r (drive (concat [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
                          {:event :phase-started :iter 1 :phase :review :at "t1"}
                          {:event :targets-resolved :iter 1 :at "t1a" :base-rev "B" :files []
                           :targets [{:label "done" :stack? false :status "skipped"}]}]
                         [{:event :target-moved :iter 1 :at "t2"
                           :label "done" :status "running"}]))]
    (is (= "skipped" (:status (first (rows r)))))))

;; ── A record loop's rounds ──────────────────────────────────────────────────

(deftest a-judge-phase-keeps-its-verdict-and-what-it-found
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:verdict :falsified}
                                         :findings [{:cites ["a"] :claim "x"}]}}
                                  nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= "falsified" (:verdict ph)))
    (is (= 1 (count (:findings ph))))))

(defn- design-judge-phase
  [record]
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record record :findings []}} nil)
              (report/apply-event {:event :run-finalized :status :asked :ctx {} :at "t3"} nil))]
    [(first (:rounds r)) (first (:phases (first (:rounds r))))]))

(deftest a-refused-design-answer-says-which-rule-and-what-it-found
  ;; Seen live: a refused answer's phase read findings [] beside a generic detail, so a judge whose
  ;; three findings were thrown away looked like one that found nothing.
  (let [[_ ph] (design-judge-phase {:outcome :unusable-answer :refused :asks-blank
                                    :detail  "the answer was refused (asks-blank): it recommended ask and left asks empty"
                                    :answer  {:recommend :ask :findings [{:claim "c1 misses it" :cites ["a.clj:1"]}]}})]
    (is (= "asks-blank" (:refused ph)) "the rule is a field a reader can count, not only prose")
    (is (= ["c1 misses it"] (mapv :claim (get-in ph [:answer :findings]))))
    (is (= "unjudged" (:status ph)) "and nothing was judged, whatever the answer said")))

(deftest a-design-judge-phase-keeps-its-relation-rulings-and-inconsistencies
  ;; A ruling reversed between rounds was findable only in the raw decision output; the report is
  ;; where a reader compares one round with the next.
  (let [[_ ph] (design-judge-phase {:recommend :proceed
                                    :checks [{:check :relation-honest :status :held :note "n"}]
                                    :relation-rulings [{:id "p" :ruling :stands :reason "kept"}]
                                    :relation-reversals [{:id "p" :ruling :breaks :reason "moves"}]
                                    :relation-contradicted ["p"]})]
    (is (= [{:id "p" :ruling :stands :reason "kept"}] (:relation-rulings ph)))
    (is (= [{:id "p" :ruling :breaks :reason "moves"}] (:relation-reversals ph))
        "the reversal not taken is the judge's, and recorded beside the ruling that stood")
    (is (= ["p"] (:relation-contradicted ph)))))

(deftest a-judge-phase-says-how-long-each-claim-has-been-refuted-running
  ;; A claim refuted every round by a different counterexample is one no rewording is settling.
  ;; Each round reads as an ordinary refutation; only the streak says the run is going round.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:format :baseline-review :verdict :falsified}
                                         :findings [] :refuted-running {"shape" 3 "c1" 1}}} nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= {"c1" 1 "shape" 3} (:refuted-running ph)))))

(deftest a-judge-phase-names-the-clauses-that-left-a-subject-unruled
  ;; Watched: two phases said :unruled ["unbounded-concurrency"], and which clause was open could be
  ;; read only out of each round's out.json.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:format :baseline-review :verdict :sufficient
                                                  :unruled ["unbounded-concurrency"]
                                                  :incomplete-clauses {"unbounded-concurrency"
                                                                       ["unbounded-concurrency#2"]}}
                                         :findings []}} nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= ["unbounded-concurrency"] (:unruled ph)))
    (is (= {"unbounded-concurrency" ["unbounded-concurrency#2"]} (:incomplete-clauses ph)))))

(deftest a-judge-phase-names-the-subjects-it-held-and-called-unreadable
  ;; baseline-loop-0d4c0bf2, -fbd8e50f, -601b6cf1: report.json carried :unruled alone, and the
  ;; terminal :unruled read as a judge that said nothing; the ledger entry held :unchecked-over-held.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:format :baseline-review :verdict :sufficient
                                                  :unruled ["grooming"]
                                                  :unchecked-over-held ["grooming"]}
                                         :findings []}} nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= ["grooming"] (:unruled ph)))
    (is (= ["grooming"] (:unchecked-over-held ph)))))

(deftest a-judge-phase-explains-its-premise-rulings
  ;; design-loop-56106d7d: a run ended :premise-unconfirmed and the report held no premise ruling;
  ;; why was only in each round's raw out.json.
  (let [rulings [{:id "store-read-cost" :ruling :unchecked :out-of-reach true
                  :reason "the ~1 s read time is a host measurement"}
                 {:id "c2" :ruling :confirmed :reason "read" :checked-at ["src/a.clj:3"]}]
        r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :design-decision :recommend :proceed
                                                   :premise-rulings rulings}
                                          :findings []}} nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= rulings (:premise-rulings ph)))))

(deftest a-design-judge-phase-keeps-what-the-round-decided
  (let [[_ ph] (design-judge-phase
                {:format :design-decision :recommend :proceed :asks "worth it now?"
                 :confirmed ["c1"]
                 :checks [{:check :stratified :status :held :note "n"}
                          {:check :relation-honest :status :underivable :note "n"}]
                 :judged-by {:reviewer :claude :instead-of :codex}
                 :code-identity "tree-1"})]
    (is (= "proceed" (:recommend ph))
        "a design decision carries no :verdict, and the phase recorded verdict null for every one")
    (is (= "worth it now?" (:asks ph)))
    (is (= 0 (:findings-made ph)))
    (is (= [{:check "stratified" :status "held"} {:check "relation-honest" :status "underivable"}]
           (:derived ph))
        "held and underivable checks are what tell a proceed from a round that answered nothing")
    (is (= ["c1"] (:confirmed ph)))
    (is (= {:reviewer :claude :instead-of :codex} (:judged-by ph))
        "a stand-in's decision must not read as the configured reviewer's")
    (is (= "tree-1" (:code-identity ph)))))

(deftest a-judge-phase-accounts-for-every-claim-it-read
  ;; report.json listed 6 confirmed and 1 unchecked of the 10 claims a round judged: the 3 held owed
  ;; were on the ledger alone, and a round reading every claim owed read like one reading none.
  (let [r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :design-decision :recommend :proceed
                                                   :confirmed ["c1"] :owed ["c2" "c3"]
                                                   :overturns [{:id "c2" :seq 44 :ws-id "ws-1"}]}
                                          :rejudged {:seq 18 :because "passed" :was "proceed"}
                                          :findings []}} nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= ["c2" "c3"] (:owed ph)) "a claim held owed is a ruling, and the report must show it was read")
    (is (= [{:id "c2" :seq 44 :ws-id "ws-1"}] (:overturns ph))
        "a run reversing an earlier finding says so where the reversal was made")
    (is (= {:seq 18 :because "passed" :was "proceed"} (:rejudged ph))
        "a design judged again after it proceeded says why, or the second decision reads as unexplained"))
  (let [[_ ph] (design-judge-phase {:format :design-decision :recommend :proceed :confirmed ["c1"]})]
    (is (not-any? #(contains? ph %) [:owed :overturns :rejudged]) "absent when there is nothing to say")))

(deftest a-design-round-that-asked-a-person-is-not-clean
  (let [[round _] (design-judge-phase {:format :design-decision :recommend :ask :asks "scope?"
                                       :checks [{:check :stratified :status :held :note "n"}]})]
    (is (not= "clean" (:status round))
        "it handed an amender nothing because the repair is a person's, not because nothing was wrong"))
  (let [[round _] (design-judge-phase {:format :design-decision :recommend :proceed :asks ""
                                       :checks [{:check :stratified :status :held :note "n"}]})]
    (is (= "clean" (:status round)))))

(deftest a-design-round-that-asked-keeps-its-findings-in-the-report
  ;; report.json showed findings [] beside findings-made 4, so the terminal `broken at the end` had
  ;; nothing behind it but the ledger.
  (let [finding {:check :goal-served :claim "over-serves" :cites ["c"] :for-person true}
        r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :design-decision :recommend :ask
                                                   :asks "scope?" :findings [finding]}
                                          :findings [{:check :goal-served :status :broken :note "n"
                                                      :for-person true}]}}
                                   nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= 1 (:findings-made ph)))
    (is (= [{:check :goal-served :status :broken :note "n" :for-person true
             :claim "over-serves" :cites ["c"] :claim-ids []}]
           (:findings ph)))))

(deftest a-design-judge-phase-records-every-finding-its-decision-made
  ;; The :ask branch hands the report only the derivable part and a proceed hands it nothing, so the
  ;; evidence behind :asks, and what a proceed waived, were only in the judge's raw out.json.
  (let [phase (fn [record findings]
                (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                            (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
                            (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                                 :ctx {:record (assoc record :format :design-decision)
                                                       :findings findings}}
                                                nil))]
                  (first (:phases (first (:rounds r))))))
        asked (phase {:recommend :ask :asks "scope?"
                      :checks [{:check :goal-served :status :broken} {:check :stratified :status :broken}]
                      :findings [{:check :goal-served :claim-id "g" :claim "q" :cites ["c"] :for-person true}
                                 {:check :stratified :claim-id "s" :claim "d" :cites ["e"]}]}
                     [{:check :stratified :status :broken :claim-ids ["s"]}])
        waived (phase {:recommend :proceed
                       :checks [{:check :decomposable :status :broken}]
                       :findings [{:check :decomposable :claim-id "cut" :claim "w" :cites ["x"]}]}
                      [])]
    (is (= ["for-person" "derivable"] (map :as (:made asked)))
        "the question's evidence is on the report beside what the amender was handed")
    (is (= [{:check :goal-served :claim-id "g" :claim "q" :cites ["c"] :as "for-person"}]
           (filter #(= "for-person" (:as %)) (:made asked))))
    (is (= ["advisory"] (map :as (:made waived)))
        "a reader sees what the proceed waived, not an empty round under a contradicting reason")))

(deftest a-claim-refutation-row-reads-like-any-other-row
  (let [r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :design-decision :recommend :amend
                                                   :findings [{:claim-id "c2" :claim "other" :cites ["x"]}]}
                                          :findings [{:claim-ids ["c2"] :claim "other" :cites ["x"]}]}}
                                   nil))
        [row] (:findings (first (:phases (first (:rounds r)))))]
    (is (= ["refuted" "other"] [(:status row) (:note row)])
        "a row with no check, status or note reads as an empty finding to anyone scanning by check")))

(deftest a-broken-check-row-carries-the-judges-case-for-it
  ;; The row is keyed on the check, and the case behind it was left in the judge's out.json: a
  ;; refutation resting on a package page read exactly like one resting on the code.
  (let [finding {:check :goal-served :claim-id "c1" :claim "hashing works on macOS"
                 :cites ["ci/lib.sh:17"] :evidence ["Homebrew's formula page"]}
        r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :design-decision :recommend :amend
                                                   :findings [finding
                                                              {:claim-id "c2" :claim "other"
                                                               :cites ["x"]}]}
                                          :findings [{:check :goal-served :status :broken :note "n"
                                                      :claim-ids ["c1"]}
                                                     {:claim-ids ["c2"] :claim "other" :cites ["x"]}]}}
                                   nil))
        [row claim-row] (:findings (first (:phases (first (:rounds r)))))]
    (is (= (dissoc finding :check) (select-keys row [:claim-id :claim :cites :evidence]))
        "the claim, cites and evidence are what a reader weighs a disputable finding by")
    (is (= [:goal-served :broken] [(:check row) (:status row)]))
    (is (= "other" (:claim claim-row))
        "a claim finding is the judge's own finding already, and carries its case on itself")))

(deftest a-broken-check-is-reported-one-row-per-refutation-filed-under-it
  ;; ffb221: round 3 made four findings across three claims, all under goal-served, and the report
  ;; and the headline both recorded one finding, so no reader could tell which claims the
  ;; amendment no judge read had touched.
  (let [filed  (fn [id] {:check :goal-served :claim-id id :claim (str id " holds") :cites [id]})
        made   [(filed "one-deploy-charges-once") (filed "one-deploy-charges-once")
                (filed "one-last-life-per-process") (filed "bystander-charge-bounded")]
        handed [{:check :goal-served :status :broken :note "n"
                 :claim-ids ["one-deploy-charges-once" "one-last-life-per-process"
                             "bystander-charge-bounded"]}]
        rows   (report/per-refutation handed made)]
    (is (= 4 (count rows)))
    (is (= ["one-deploy-charges-once" "one-deploy-charges-once" "one-last-life-per-process"
            "bystander-charge-bounded"]
           (map :claim-id rows)))
    (is (every? #(= :goal-served (:check %)) rows) "each row still names the check it broke")
    (is (= 4 (count (report/per-refutation handed (conj made (assoc (filed "asked") :for-person true)))))
        "a finding filed for the person is the person's half of the check, not this row's")
    (is (= handed (report/per-refutation handed []))
        "a broken check nothing was filed under is still one row: its note is the defect")))

(deftest a-split-check-row-expands-only-into-the-filings-it-names
  ;; The design round hands a broken check's derivable half on as one row per claim and one per
  ;; claimless filing; design-loop-14c38bbf made 3 goal-served findings and reported 9 rows.
  (let [check  {:check :goal-served :status :broken :note "n"}
        made   [{:check :goal-served :claim-id "a" :claim "a holds"}
                {:check :goal-served :claim-id "b" :claim "b holds"}
                {:check :goal-served :claim-id "b" :claim "b holds, again"}
                {:check :goal-served :evidence ["x.clj:1"]}
                {:check :goal-served :evidence ["y.clj:2"]}
                {:check :goal-served :claim-id "p" :for-person true}
                {:check :goal-served :for-person true :evidence ["z.clj:3"]}]
        handed [(assoc check :claim-ids ["a"]) (assoc check :claim-ids ["b"])
                (assoc check :claim-ids [] :evidence ["x.clj:1"])
                (assoc check :claim-ids [] :evidence ["y.clj:2"])
                (assoc check :claim-ids ["p"] :for-person true :evidence ["z.clj:3"])]
        rows   (report/per-refutation handed made)]
    (is (= 7 (count rows)) "one row per filing, never a filing under every row of its check")
    (is (= [["a"] ["b"] ["b"] [] [] ["p"] []] (map :claim-ids rows)))
    (is (= [["x.clj:1"] ["y.clj:2"]] (map :evidence (subvec rows 3 5)))
        "each claimless row keeps the one filing it was split from")
    (is (= 2 (count (report/per-refutation [(assoc check :claim-ids [] :evidence ["x.clj:1"])
                                            (assoc check :claim-ids [] :evidence ["x.clj:1"])]
                                           [{:check :goal-served :evidence ["x.clj:1"]}
                                            {:check :goal-served :evidence ["x.clj:1"]}])))
        "two claimless filings citing the same code are one row each")
    (is (true? (every? :for-person (subvec rows 5)))
        "the person's half is one row and owns every filing on its side")))

(deftest a-record-round-names-the-entries-it-judged-and-appended
  (let [r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :design-decision :recommend :amend}
                                          :findings [] :judged-seq 14 :appended-seq 15}} nil)
               (report/apply-event {:event :phase-started :iter 1 :phase :amend :at "t3"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :amend :at "t4"
                                    :ctx {:retreats [] :amended? true
                                          :amend-delta {:changed ["c1"] :added ["c9"]}}} nil))
        [judge amend] (:phases (first (:rounds r)))]
    (is (= [14 15] [(:judged-seq judge) (:appended-seq judge)])
        "without them a round maps to the ledger only by filtering entries on the run id")
    (is (= {:changed ["c1"] :added ["c9"]} (:delta amend))
        "what an amendment moved is what the next judge re-reads, and it was only in the answer file")))

(deftest a-capped-run-says-what-its-cap-was
  (let [finish (fn [ctx] (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                             (report/apply-event {:event :run-finalized :status :max-iters
                                                  :ctx ctx :at "t1"} nil)
                             :summary))]
    (is (= 2 (:max-iters (finish {:config {:max-iters 2}})))
        "a max-iters stop says nothing about the record without the cap somebody asked for")
    (is (not (contains? (finish {:config {}}) :max-iters))
        "an uncapped run has no cap to report, and nil would read as one")))

(deftest a-judge-phase-names-its-claim-count-apart-from-its-checks
  ;; tool-call-wire-format: every judge phase read "checks": 8 beside four derived checks, and the
  ;; 8 was the claims asked. agentic-rag: 21 beside 4 — one word for two things in one record.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event
               {:event :phase-finished :iter 1 :phase :judge :at "t2"
                :ctx {:record {:format :design-decision :recommend :ask :reason "scope is the person's"
                               :checks [{:check :goal-served :status :broken}]}
                      :findings [] :claims 8
                      :asked-findings [{:check :goal-served :claim-ids ["tools"] :for-person true
                                        :note "which scope?"}]
                      :owes-reading {:seq 4 :read-once ["tools"]}
                      :disputes-ended [{:claim "fingerprint" :ended "unchecked"}]}} nil)
              (report/apply-event {:event :run-finalized :status :asked :at "t3"
                                   :ctx {:record {:format :design-decision :reason "scope is the person's"}
                                         :config {:max-iters 4}}} nil))
        judge (first (:phases (first (:rounds r))))]
    (is (= 8 (:claims judge)))
    (is (not (contains? judge :checks)) "the count is not called checks beside :derived")
    (is (= [{:check :goal-served :claim-ids ["tools"] :note "which scope?"}] (:asked judge))
        "a finding held for the person is on the phase, not only on the ledger")
    (is (= {:seq 4 :read-once ["tools"]} (:reads-again judge))
        "why the next round runs on nothing amended")
    (is (= [{:claim "fingerprint" :ended "unchecked"}] (:disputes-ended judge)))
    (is (= "scope is the person's" (get-in r [:reason :judge-reason]))
        "the last judgement's reason is on the report, a proceed's included")
    (is (= 1 (get-in r [:summary :counted])))))

(deftest a-capped-report-counts-only-the-rounds-the-cap-counted
  ;; rag-preprocessing-duration: rounds 5 beside max-iters 4, two of them uncounted re-readings.
  (let [finish (fn [statuses]
                 (-> (reduce (fn [r [i st]]
                               (-> r
                                   (report/apply-event {:event :phase-started :iter i :phase :judge :at "t"} nil)
                                   (report/apply-event
                                    {:event :phase-finished :iter i :phase :judge :at "t"
                                     :ctx {:record (cond-> {:format :baseline-review :verdict :sufficient}
                                                     (= st :read-once) (assoc :read-once ["c1"]))
                                           :findings []}} nil)))
                             (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                             (map-indexed (fn [i st] [(inc i) st]) statuses))
                     (report/apply-event {:event :run-finalized :status :max-iters
                                          :ctx {:config {:max-iters 3}} :at "t9"} nil)
                     :summary))]
    (is (= {:rounds 5 :counted 3}
           (select-keys (finish [:read-once :read-once :read-once :read-once :clean]) [:rounds :counted]))
        "a round entered only to read again is not counted, and the round after it is")))

(deftest a-reviewers-answer-to-an-inherited-row-is-on-the-round
  ;; explore/content: two inherited rows answered repaired left the ledger with defects-settled 0
  ;; and no record of who closed them.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :review :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :review :at "t2"
                                   :ctx {:findings [] :reviews []
                                         :inherited-answered {"5a1ebf09" {:by "file-domain" :round 1
                                                                          :evidence "file.clj:40 — guarded"}}
                                         :paired-with-earlier [{:label "section-tree" :run-id "review-19f1" :round 2}]}}
                                  nil))
        review (first (:phases (first (:rounds r))))]
    (is (= [{:id "5a1ebf09" :evidence "file.clj:40 — guarded" :by "file-domain" :round 1}]
           (:inherited-answered review)))
    (is (= [{:label "section-tree" :run-id "review-19f1" :round 2}] (:paired-with-earlier review))
        "a layer that converged with an earlier run's reading names that run")
    (is (= 1 (:paired (report/coverage r))))))

(deftest a-convergence-a-later-reading-falsified-is-counted-per-target
  ;; ws-20261017-db8927: the two-reading rule is measured, not assumed.
  (let [warden (fn [r iter labels]
                 (-> r
                     (report/apply-event {:event :phase-started :iter iter :phase :warden :at "t1"} nil)
                     (report/apply-event {:event :phase-finished :iter iter :phase :warden :at "t2"
                                          :ctx {:findings [] :converged-then-found labels}}
                                         nil)))
        r      (-> (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                   (warden 3 ["markers"])
                   (warden 4 ["markers" "links"]))]
    (is (= 2 (:converged-then-found (report/coverage r))))
    (is (nil? (:converged-then-found (report/coverage (report/init {:run-id "r" :cwd "/w" :base "main"
                                                                     :started-at "t0"}))))
        "omitted when no convergence was falsified")))

(deftest a-review-is-attributed-to-the-last-round-that-read-a-design
  ;; explore/identity: round 1 judged under entry 27, round 2 errored before reading one, and the
  ;; whole judgement was refused as :no-design.
  (is (= 27 (report/judged-design-seq
             {:rounds [{:phases [{:phase "review" :design-seq 27}]}
                       {:phases [{:phase "error"}]}]})))
  (is (nil? (report/judged-design-seq {:rounds [{:phases [{:phase "review"}]}]}))))

(deftest a-record-report-names-the-tree-its-judges-read
  (let [r (report/with-judged-tree (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                                   "/runs/r/tree" {:rev "abc" :ahead 3})]
    (is (= "/w" (get-in r [:target :cwd])) "the ledger's worktree is still the run's cwd")
    (is (= "/runs/r/tree" (get-in r [:target :code-cwd])))
    (is (= {:rev "abc" :ahead 3} (get-in r [:target :tree]))
        "the directory is gone after the run; the revision is what says what was judged")))

(deftest a-run-counts-the-readings-its-stand-ins-made
  (let [by-claude {:reviewer :claude :instead-of :codex}
        r {:rounds [{:phases [{:phase "review" :layers [{:label "a" :judged-by by-claude}
                                                         {:label "b" :judged-by {:reviewer :codex}}]}]}
                    {:phases [{:phase "review" :layers [{:label "a" :judged-by by-claude}]}]}
                    {:phases [{:phase "judge" :judged-by by-claude}]}]}]
    (is (= [{:reviewer :claude :instead-of :codex :readings 3}] (report/stood-in r))
        "a run that completed on a reviewer nobody chose must say so somewhere durable"))
  (is (= [] (report/stood-in {:rounds [{:phases [{:phase "judge" :judged-by {:reviewer :codex}}]}]}))))

(deftest an-amend-phase-keeps-what-it-gave-up
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :amend :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :amend :at "t2"
                                   :ctx {:retreats [{:what :health-dropped :detail "d"}]}}
                                  nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= [{:what :health-dropped :detail "d"}] (:retreats ph)))))

(defn- record-round-status
  [judge-findings retreats]
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:verdict :falsified}
                                         :findings judge-findings}} nil))
        r (if retreats
            (-> r
                (report/apply-event {:event :phase-started :iter 1 :phase :amend :at "t3"} nil)
                (report/apply-event {:event :phase-finished :iter 1 :phase :amend :at "t4"
                                     :ctx {:retreats retreats}} nil))
            r)]
    (:status (first (:rounds (report/apply-event
                              r {:event :run-finalized :status :accurate :ctx {} :at "t5"} nil))))))

(deftest a-record-round-that-found-nothing-is-clean
  (is (= "clean" (record-round-status [] nil))))

(deftest a-record-round-that-gave-something-up-says-so
  (is (= "weakened" (record-round-status [{:cites ["a"]}] [{:what :health-dropped :detail "d"}]))))

(deftest a-record-round-whose-only-retreats-a-finding-ordered-or-the-amender-declared-continued
  ;; The headline counts these as requested and declared, not as weakenings; the row agrees.
  (is (= "continued" (record-round-status [{:cites ["a"]}]
                                          [{:what :disjunct-lost :detail "d" :ordered true}
                                           {:what :exception-added :detail "e" :declared true}])))
  (is (= "weakened" (record-round-status [{:cites ["a"]}]
                                         [{:what :disjunct-lost :detail "d" :ordered true}
                                          {:what :health-dropped :detail "h"}]))))

(deftest a-record-round-whose-judgement-the-ledger-refused-says-so
  ;; It read `clean` off its verdict, over a review no ledger entry holds.
  (let [refused {:message "Baseline-review stands on the goal at entry 1, which a later intent has replaced"
                 :reason  :goal-superseded}
        r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:verdict :sufficient} :findings []
                                          :append-refused refused}} nil)
               (report/apply-event {:event :run-finalized :status :goal-superseded :ctx {} :at "t3"} nil))
        rd (first (:rounds r))
        ph (last (:phases rd))]
    (is (= "judge-refused" (:status rd)) "a verdict the ledger did not take banked nothing")
    (is (= refused (:append-refused ph)) "the report keeps why, which is nowhere else once the run ends")
    (is (= "refused" (:status ph)) "and the phase is not the ✓ its verdict would draw")))

(deftest a-record-round-whose-amendment-the-ledger-refused-says-so
  ;; It read `continued` with an amend phase `ok`, so a reader saw the checks
  ;; still broken and nothing pointing at the complete answer to them.
  (let [r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:verdict :falsified} :findings [{:cites ["a"]}]}} nil)
               (report/apply-event {:event :phase-started :iter 1 :phase :amend :at "t3"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :amend :at "t4"
                                    :ctx {:retreats [] :amend-error "no"
                                          :amend-unappended "/run/amend-round-1.edn"}} nil)
               (report/apply-event {:event :run-finalized :status :amend-invalid :ctx {} :at "t5"} nil))
        rd (first (:rounds r))
        ph (last (:phases rd))]
    (is (= "amend-refused" (:status rd)))
    (is (= "refused" (:status ph)))
    (is (= "/run/amend-round-1.edn" (:unappended ph)))))

(deftest a-record-round-whose-amender-died-says-so
  ;; Its amend phase read `ok` beside a run ended :amend-noop, and nothing on it said the agent had
  ;; died — so a dead launch read as an amender that looked and declined.
  (let [launch {:exit-code 143 :timed-out? true :num-turns nil :log "/run/amend-round-1.log"
                :failed "killed on its budget"}
        r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:verdict :falsified} :findings [{:cites ["a"]}]}} nil)
               (report/apply-event {:event :phase-started :iter 1 :phase :amend :at "t3"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :amend :at "t4"
                                    :ctx {:status :amend-launch-failed :amend-launch launch}} nil)
               (report/apply-event {:event :run-finalized :status :amend-launch-failed :ctx {} :at "t5"} nil))
        rd (first (:rounds r))
        ph (last (:phases rd))]
    (is (= "failed" (:status ph)) "the phase says what its agent did, not that a file failed to appear")
    (is (= 143 (get-in ph [:launch :exit-code])) "and keeps the exit code, held nowhere else")
    (is (= "amend-failed" (:status rd)))))

(deftest a-judge-phase-with-no-verdict-is-not-ok
  ;; baseline-loop-f0fb8970's judge phase read `ok` next to outcome codex-failed and verdict null.
  (let [phase (fn [record]
                (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                    (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
                    (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                         :ctx {:record record :findings []}} nil)
                    :rounds first :phases last))]
    (is (= "unjudged" (:status (phase {:outcome :codex-failed :detail "codex exited 1"}))))
    (is (= "ok" (:status (phase {:verdict :sufficient}))))
    (is (= "ok" (:status (phase {:recommend :proceed})))
        "a design decision carries no verdict; its recommendation is the judgement")))

(deftest a-record-round-that-amended-cleanly-continues
  (is (= "continued" (record-round-status [{:cites ["a"]}] []))))

(deftest a-record-round-no-judge-read-is-not-clean
  ;; `standing` refused the premise before a judge launched, so the phase is ok
  ;; with no findings — which is also what a round a judge read and passed looks
  ;; like. Called clean, it was a bill nobody issued.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:outcome :goal-superseded :detail "d"}
                                         :findings []}} nil)
              (report/apply-event {:event :run-finalized :status :goal-superseded :ctx {} :at "t3"} nil))]
    (is (= "unjudged" (:status (first (:rounds r)))))))

(deftest a-record-round-with-no-amendment-yet-is-not-mistaken-for-a-review-round
  (is (= "ended" (record-round-status [{:cites ["a"]}] nil))))

(deftest a-reporter-that-is-no-layer-still-gets-a-row
  (testing "the mechanical design reviewer contributes findings but reviews the worktree rather
            than a range, so it is in no :reviews entry. Without a row its findings would be
            listed while every counted row read zero, which is the one way a summary can be
            worse than no summary."
    (let [rows (report/review-layers
                {:reviews  [{:target {:label "stack" :stack? true}}]
                 :skipped  []
                 :findings [{:from-layer "stack"} {:from-layer "design"} {:from-layer "design"}]})
          by   (into {} (map (juxt :label identity)) rows)]
      (is (= 2 (count rows)))
      (is (= 1 (:findings (get by "stack"))))
      (is (= 2 (:findings (get by "design"))))
      (is (= "reported" (:status (get by "design")))
          "reported, not reviewed — it looked at no range"))))

(deftest a-reviewed-row-says-who-judged-it
  ;; A row naming nobody reads as codex, which is wrong on a project configured
  ;; for claude.
  (let [judged {:reviewer :claude}
        [row]  (report/review-layers
                {:reviews  [{:target {:label "stack" :stack? true} :judged-by judged}]
                 :skipped  []
                 :findings []})]
    (is (= judged (:judged-by row)))))

(deftest a-skipped-layer-is-not-duplicated-as-a-reporter
  (let [rows (report/review-layers
              {:reviews  []
               :skipped  [{:label "base"}]
               :findings [{:from-layer "base"}]})]
    (is (= 1 (count rows)) "a converged layer's carried findings do not mint a second row")))

(deftest the-warden-phase-keeps-the-cross-round-identity
  ;; :handle and :same-as are what no-progress?, unfixable and the answered
  ;; cache all key on. Dropped from the report, every conclusion those reach is
  ;; unverifiable from the artifact that is supposed to explain the run.
  ;;
  ;; The handle is on the RULED FINDING and on nothing else — `apply-rulings`
  ;; resolves it and the warden's own answer never carries one — so this drives
  ;; the phase the way the loop does, off :findings.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2" :ctx {:findings []}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden   {:decision :continue}
                   :findings [{:id "f9" :title "stale contract" :handle "h1"
                               :same-as "f2" :owner-layer "core" :disposition :fix
                               :sweep false :because "same defect as round 2"}]}}])
        ruling (-> r :rounds first :phases (nth 1) :rulings first)]
    (is (= "h1" (:handle ruling)))
    (is (= "f2" (:same-as ruling)))))

(deftest a-ruled-class-says-so-in-the-report
  ;; :sweep is the difference between a round that repaired a line and one that
  ;; repaired a shape, and it is what the NEXT round has to be read against.
  ;; Absent from the report, recovering it means reading megabytes of agent.log.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2" :ctx {:findings []}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden   {:decision :continue}
                   :findings [{:id "f1" :title "one envelope" :handle "f1"
                               :disposition :fix :sweep true
                               :because "one instance of a class"}
                              ;; No ruling came back for this one; apply-rulings
                              ;; defaults it to :fix, and the fixer is handed it
                              ;; all the same.
                              {:id "f2" :title "unruled" :handle "f2"
                               :disposition :fix :sweep false
                               :because "the warden did not rule on this finding"}]}}])
        rulings (-> r :rounds first :phases (nth 1) :rulings)]
    (is (= [true false] (mapv :sweep rulings))
        "the sweep order the fixer was given is readable from the artifact alone")
    (is (= ["f1" "f2"] (mapv :id rulings))
        "a finding the warden passed over was still decided, so it is still a ruling")))

(deftest a-ruling-names-the-class-the-warden-put-it-in
  ;; Which findings the warden read as one class is what a sweep's scope is
  ;; judged against. Absent from the report, a reader rebuilds it from the
  ;; warden's prompt.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2" :ctx {:findings []}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden   {:decision :continue}
                   :findings [{:id "f1" :title "one envelope" :handle "f1"
                               :disposition :fix :sweep true}
                              {:id "f2" :title "another envelope" :handle "f2"
                               :disposition :fix :class-of "f1"}]}}])
        rulings (-> r :rounds first :phases (nth 1) :rulings)]
    (is (= [nil "f1"] (mapv :class-of rulings)))))

(deftest a-warden-that-could-not-rule-rules-on-nothing
  ;; A rate-limited or unparseable warden leaves the round's findings exactly as
  ;; the reviewers raised them — undecided. Listing them as rulings would report
  ;; a decision nobody made.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:id "f1" :title "unjudged"}]}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden   {:decision :indeterminate :cause :usage-limit
                              :reason "429"}
                   :findings [{:id "f1" :title "unjudged"}]}}])
        warden (-> r :rounds first :phases (nth 1))]
    (is (= "indeterminate" (:decision warden)))
    (is (= [] (:rulings warden)))))

(deftest a-skipped-row-carries-the-evidence-for-its-own-skip
  ;; "skipped" alone asserts a layer needed no review and offers nothing to
  ;; check it against — and a wrongly cached convergence hides a finding for as
  ;; long as the layer sits unchanged.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [] :reviews []
                   :skipped [{:label "core" :index 1 :patch-hash "abc123"
                              :converged-at "2026-09-07T10:44:41Z"}]}}])
        row (-> r :rounds first :phases first :layers first)]
    (is (= "skipped" (:status row)))
    (is (= "abc123" (:patch-hash row)))
    (is (= "2026-09-07T10:44:41Z" (:converged-at row)))))

(deftest a-reviewed-row-carries-the-patch-it-was-reviewed-at
  ;; The skip was auditable and the re-review was not, which is the direction
  ;; that costs agents: answering "why didn't this skip?" meant reading
  ;; review-cache.edn, a store outside the run that the next run on the same
  ;; branch overwrites.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :reviews [{:target {:label "core" :index 1 :patch-hash "h-core"}}
                             {:target {:label "wiring" :index 2 :patch-hash "h-wiring"}
                              :status :nothing-to-review}]
                   :skipped []}}])
        by (into {} (map (juxt :label identity))
                 (-> r :rounds first :phases first :layers))]
    (is (= "h-core" (:patch-hash (get by "core")))
        "two rounds of rows compared side by side answer whether the layer moved")
    (is (= "h-wiring" (:patch-hash (get by "wiring")))
        "a row nobody read is still a row the cache had a key for")))

(deftest a-composition-row-carries-the-range-its-key-was-derived-from
  ;; The composition's :patch-hash is derived from the range's patch and the
  ;; cut, and the cut reaches the report as the layer rows' own hashes. Without
  ;; the range's, a composition that failed to skip over unchanged layers names
  ;; no component — which is how a key that missed on every rebase survived
  ;; fourteen review runs.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :reviews [{:target {:label "core" :index 1 :patch-hash "h-core"}}
                             {:target {:label "stack" :stack? true
                                       :patch-hash "k-cut" :range-hash "h-range"}}]
                   :skipped []}}])
        row (last (-> r :rounds first :phases first :layers))]
    (is (= "stack" (:label row)))
    (is (= "k-cut" (:patch-hash row)))
    (is (= "h-range" (:range-hash row))
        "the key's other half; the cut's half is on the layer rows")))

(deftest a-conflicted-change-id-resolves-to-a-layer-within-the-report
  ;; `layers/conflicted` answers in change ids and every other account of the
  ;; run is by layer label, so a fix-conflicted report used to name two
  ;; twelve-character ids that nothing in the file mapped to anything — the
  ;; reader's only move was to open the branch and resolve them against jj.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []
                   :reviews [{:target {:label "diary-paging" :index 1
                                       :layer {:change "xlortuwzrtlu"}}}
                             {:target {:label "day-modal-design" :index 2
                                       :layer {:change "spxkmpurtnms"}}}
                             {:target {:label "stack" :stack? true}}]
                   :skipped []}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:iter 1 :history []
                   :conflicted ["spxkmpurtnms"]}}
            {:event :run-finalized :status :fix-conflicted :at "t5"}])
        phases (-> r :rounds first :phases)
        by-change (into {} (map (juxt :change :label))
                        (:layers (first (filter #(= "review" (:phase %)) phases))))
        conflicted (:conflicted (first (filter #(= "fix" (:phase %)) phases)))]
    (is (= ["day-modal-design"] (mapv by-change conflicted))
        "the report names the layer a human has to open, not the id jj knows it by")
    (is (nil? (some :change (filter :stack? (:layers (first phases)))))
        "the composition pass is no layer and has no change of its own")))

(deftest the-terminal-clean-round-keeps-its-correctness-verdict
  ;; It was the only round that dropped it, and it is the round the verdict is
  ;; most worth keeping for: the only evidence anyone looked.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [] :overall-correctness "correct"
                   :reviews [{:target {:label "stack" :stack? true} :status :clean}]}}
            {:event :run-finalized :status :clean :ctx {} :at "t3"}])]
    (is (= "correct" (-> r :rounds first :phases first :overall-correctness)))))

(deftest a-round-where-every-fixer-declined-still-records-why
  ;; Such a round writes no history entry, so the reasons have to come off the
  ;; ctx — otherwise the one round whose explanation a reader needs is the one
  ;; round that has none.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2" :ctx {:findings []}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:iter 1 :history []
                   :declined [{:layer "core" :ran? true :reason "spans two layers"}]}}])
        ph (-> r :rounds first :phases (nth 1))]
    (is (= [{:layer "core" :ran? true :reason "spans two layers"}] (:declined ph)))))

(deftest a-round-whose-fixers-all-declined-under-continue-reads-declined
  ;; It landed nothing and the run went on to another round; `ended` said the
  ;; run stopped there.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}] :base-rev "B" :manifest "a"}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden {:decision :continue :reason "real"}
                   :findings [{:id "aa11" :title "b" :owner-layer "a"
                               :disposition :fix :handle "aa11" :sweep false}]}}
            {:event :phase-started :iter 1 :phase :fix :at "t5"}
            {:event :phase-finished :iter 1 :phase :fix :at "t6"
             :ctx {:iter 1 :history []
                   :declined [{:layer "a" :ran? true :handed ["aa11"]
                               :absent [{:id "aa11"}]}]}}
            {:event :phase-started :iter 2 :phase :review :at "t7"}])]
    (is (= "declined" (:status (first (:rounds r)))))))

(deftest a-fix-phase-counts-the-partials-it-landed
  ;; `:fixed-count` leaves a partial out, so a round whose only landed repair
  ;; was partial read as a round that repaired nothing.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :fix :at "t1"}
            {:event :phase-finished :iter 1 :phase :fix :at "t2"
             :ctx {:iter 1
                   :history [{:iter 1 :fixes [{:layer "a" :commit "c1" :fixed-count 0
                                               :partial-landed 1}]
                              :fixed-count 0 :partial-landed 1}]}}])
        ph (-> r :rounds first :phases first)]
    (is (= 0 (:fixed-count ph)))
    (is (= 1 (:partial-landed ph)))))

(deftest a-repair-the-stack-refused-is-named-in-the-fix-phase
  ;; It is the one outcome with no other trace: the commit was rolled back, the
  ;; fixer's own log says it succeeded, and the findings return next round
  ;; looking as though nothing was ever tried on them.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2" :ctx {:findings []}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:iter 1 :history []
                   :rolled-back [{:layer "day-modal-design" :handed ["70529f24"]
                                  :conflicted ["xlortuwzrtlu"]}]}}])
        ph (-> r :rounds first :phases (nth 1))]
    (is (= [{:layer "day-modal-design" :handed ["70529f24"]
             :conflicted ["xlortuwzrtlu"]}]
           (:rolled-back ph)))))

(deftest an-aborted-fix-plan-accounts-for-the-fixers-it-never-launched
  ;; The fix stage stopped on a conflict it could not roll back, forfeiting
  ;; every layer above it. Before this the only record of a forfeited layer was
  ;; the ABSENCE of its fix-<layer>-round-N.err.log from the run dir — so the
  ;; report showed one fix and said nothing at all about the two findings the
  ;; abort dropped, which reads exactly like two findings a fixer let stand.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:id "dd463b20" :from-layer "diary-paging"}
                              {:id "4a9816d2" :from-layer "day-modal-design"}
                              {:id "d8496e53" :from-layer "day-modal-design"}]}}
            {:event :phase-started :iter 1 :phase :warden :at "t2"}
            {:event :phase-finished :iter 1 :phase :warden :at "t3"
             :ctx {:warden {:decision :continue :rulings []}}}
            {:event :phase-started :iter 1 :phase :fix :at "t3"}
            {:event :phase-finished :iter 1 :phase :fix :at "t4"
             :ctx {:iter 1
                   :history [{:iter 1 :fixed-count 1
                              :fixes [{:layer "diary-paging" :commit "d92edf80"
                                       :handed ["dd463b20"]}]}]
                   :conflicted ["xlortuwzrtlu" "spxkmpurtnms"]
                   :unattempted [{:layer "day-modal-design"
                                  :handed ["4a9816d2" "d8496e53"]}]}}
            {:event :run-finalized :status :fix-conflicted :at "t5"}])
        ph (first (filter #(= "fix" (:phase %)) (-> r :rounds first :phases)))]
    (is (= ["xlortuwzrtlu" "spxkmpurtnms"] (:conflicted ph))
        "what stopped the round, in the artifact its own terminal line points at —
         the change ids reached the workstream ledger and never report.json")
    (is (= [{:layer "day-modal-design" :handed ["4a9816d2" "d8496e53"]}]
           (:unattempted ph))
        "the findings the abort dropped, named — a reader cannot otherwise tell
         them from findings a fixer read and refused")
    (is (= "fix-conflicted" (-> r :rounds first :status))
        "a round that forfeited its own plan continued nothing; it was called
         `continued` because it happened to hold a fix")))

(deftest the-conflict-preflight-lands-on-the-target-whatever-it-said
  (testing "a stack read and found clean"
    (let [r (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :review :at "t1"}
              {:event :stack-conflicts :iter 1 :conflicted [] :at "t1"}])]
      (is (= [] (-> r :target :conflicted))
          "[] is an answer and an absent key is not — four runs on one branch
           ended holding the same two change ids with nothing saying whether
           they had been standing since the run before")))
  (testing "a stack holding markers"
    (let [r (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :review :at "t1"}
              {:event :stack-conflicts :iter 1 :at "t1"
               :conflicted ["xlortuwzrtlu" "spxkmpurtnms"]}])]
      (is (= ["xlortuwzrtlu" "spxkmpurtnms"] (-> r :target :conflicted))))))

(deftest a-round-that-never-fanned-out-is-not-a-clean-round
  ;; No findings and no warden is also the shape of a round a reviewer read and
  ;; liked, and "clean" is the report issuing a bill nobody wrote: this round
  ;; stopped before a reviewer opened a file.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :stack-conflicts :iter 1 :conflicted ["xlortuwzrtlu"] :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [] :conflicted ["xlortuwzrtlu"]}}
            {:event :run-finalized :status :stack-conflicted :at "t3"}])]
    (is (= "stack-conflicted" (-> r :rounds first :status)))
    (is (= ["xlortuwzrtlu"] (-> r :rounds first :phases first :conflicted))
        "on the phase as well as the target — the target says what the stack
         was, the phase says what ended this round")))

;; ---- what the run stopped on ----------------------------------------------

(def ^:private gave-up-ctx
  "The terminal ctx of a run the warden stage stopped over its own head: a park
   raised in round 3 has stood long enough, and a second one joined it later."
  {:unfixable ["09a09d87"]
   :carry {:parks {"bf629221" {:since 5 :owner-layer "render-absence-stream"
                               :title "the later one"}
                   "09a09d87" {:since 3 :owner-layer "source-row-variants"
                               :title "the source-row seam"
                               :because "no fixer has standing here"}}}})

(deftest a-run-that-gave-up-records-what-it-gave-up-on
  ;; The status is the KIND of ending; a reader of an unfixable run needs the
  ;; findings themselves, and had to infer them from the last warden's prose.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "the source-row seam"}]}}
            {:event :run-finalized :status :unfixable :ctx gave-up-ctx :at "t3"}])
        reason (:reason r)]
    (is (= "unfixable" (:status r)))
    (is (= ["09a09d87"] (:unfixable reason)))
    (is (= ["09a09d87" "bf629221"] (mapv :handle (:parked reason)))
        "oldest first: the round a question was raised in is what dates it, and
         a handover ordered by a map's hash is a handover a reader re-sorts")
    (is (= "no fixer has standing here" (:because (first (:parked reason))))
        "a list of anonymous questions is not a handover — the park's own words
         are the whole of what the human is being asked to answer")))

(deftest a-run-that-raised-nothing-still-records-what-the-warden-left-open
  ;; The case the counts cannot state: a warden that stops with `0 still open`
  ;; and knows about three things no reviewer raised. Until it had this slot the
  ;; list went into its `reason`, which the report keeps and the ledger does not
  ;; — so a ten-item handover ended in a run dir that is routinely reclaimed.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :warden :at "t1"}
            {:event :phase-finished :iter 1 :phase :warden :at "t2"
             :ctx {:warden {:decision :stop :reason "nothing worth fixing"
                            :standing [{:what "bb format is red on seven blocks"
                                        :why-no-finding "not a fixer's work"}]}
                   :findings []}}
            {:event :run-finalized :status :converged :at "t3"
             :ctx {:warden {:decision :stop :reason "nothing worth fixing"
                            :standing [{:what "bb format is red on seven blocks"
                                        :why-no-finding "not a fixer's work"}]}}}])
        ph (first (:phases (first (:rounds r))))]
    (is (= [{:what "bb format is red on seven blocks"
             :why-no-finding "not a fixer's work"}]
           (get-in r [:reason :standing]))
        "what the run stopped ON includes what it knew was open and raised as
         nothing — the one remainder none of the counts reaches")
    (is (= [{:what "bb format is red on seven blocks"
             :why-no-finding "not a fixer's work"}]
           (:standing ph))
        "and per round, because a later warden may drop an item and a reader
         asking why needs the round it was last named in")))

(deftest standing-comes-from-the-last-round-that-ran-a-warden
  ;; review-be5e2123 ended on a review-only re-reading. Its ctx had no warden,
  ;; and the two standing items the round before listed reached no ledger entry.
  (let [item {:what "the equivalence claim belongs with tfs-transport"}]
    (is (= [item] (:standing (report/stopped-on
                              {:history [{:iter 1 :warden {:standing [item]}}]}))))
    (is (nil? (:standing (report/stopped-on
                          {:warden {:standing []}
                           :history [{:iter 1 :warden {:standing [item]}}]})))
        "a terminal round that ran a warden has the last word, and dropping an item is its answer")))

(deftest a-row-no-layer-holds-is-standing-even-with-no-warden-to-list-it
  ;; review-830f5aec counted two inherited rows open that no layer label matched,
  ;; and neither id appeared anywhere in its report. No warden is shown those
  ;; rows, and a run that ends on a quiet round has no warden at all.
  (let [unplaced {:what "a vendored copy (/w/vendor/lib.clj:2) — left owed by the last review of this workstream"
                  :why-no-finding "it names no layer, and no layer of this stack touches its file"}
        r  (drive
            [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
             {:event :phase-started :iter 1 :phase :review :at "t1"}
             {:event :phase-finished :iter 1 :phase :review :at "t2"
              :ctx {:findings [] :unplaced [unplaced]}}
             {:event :run-finalized :status :unresolved :at "t3"
              :ctx {:findings [] :unplaced [unplaced]}}])
        ph (first (:phases (first (:rounds r))))]
    (is (= [unplaced] (get-in r [:reason :standing]))
        "the run's standing is what reaches the ledger, and a quiet round is the one
         most likely to end the run")
    (is (= [unplaced] (:unplaced ph))
        "and per round, because the stack can move under it"))

  (testing "beside the warden's own list, once each"
    (let [item {:what "bb format is red" :why-no-finding "not a fixer's work"}
          r    (drive
                [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
                 {:event :run-finalized :status :converged :at "t3"
                  :ctx {:warden {:decision :stop :standing [item]}
                        :unplaced [item {:what "x"}]}}])]
      (is (= [item {:what "x"}] (get-in r [:reason :standing]))))))

(deftest a-warden-that-leaves-nothing-standing-adds-no-key
  ;; Present-or-absent is the signal, as it is for every other key here: an
  ;; empty list on every clean run trains a reader to skip the section where it
  ;; says something.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :run-finalized :status :clean :at "t3"
             :ctx {:warden {:decision :stop :reason "clean" :standing []}}}])]
    (is (nil? (:reason r)))))

(deftest a-run-with-nothing-to-hand-over-hands-over-nothing
  ;; :reason is absent rather than an empty map, so its presence is itself the
  ;; signal that the run stopped ON something.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings []}}
            {:event :run-finalized :status :clean :ctx {} :at "t3"}])]
    (is (nil? (:reason r)))))

(deftest a-round-the-run-calls-unfixable-does-not-call-itself-escalated
  ;; The warden stage can end the run over the warden's head — a park that has
  ;; stood park-persists-for rounds stops it whatever the warden returned. Read
  ;; from the decision alone, the round printed one word and the run printed
  ;; another, both out of this same phase.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}]}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx (assoc gave-up-ctx
                         :warden {:decision :escalate :reason "the seam again"
                                  :rulings []})}
            {:event :run-finalized :status :unfixable :ctx gave-up-ctx :at "t5"}])
        warden (some #(when (= "warden" (:phase %)) %) (:phases (first (:rounds r))))]
    (is (= ["09a09d87"] (:unfixable warden))
        "the phase is the only place the decision and the override both sit")
    (is (= "unfixable" (:status (first (:rounds r)))))
    (is (= "escalate" (:decision warden))
        "and the warden's own answer is still there — it was overruled, not
         unsaid")))

(deftest a-warden-that-was-not-overruled-carries-no-override
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 1 :phase :review :at "t1"}
            {:event :phase-finished :iter 1 :phase :review :at "t2"
             :ctx {:findings [{:title "b"}]}}
            {:event :phase-started :iter 1 :phase :warden :at "t3"}
            {:event :phase-finished :iter 1 :phase :warden :at "t4"
             :ctx {:warden {:decision :escalate :reason "redesign" :rulings []}}}
            {:event :run-finalized :status :escalated :ctx {} :at "t5"}])
        warden (some #(when (= "warden" (:phase %)) %) (:phases (first (:rounds r))))]
    (is (nil? (:unfixable warden)))
    (is (= "escalated" (:status (first (:rounds r)))))))

;; ---- the design verdict --------------------------------------------------

(def ^:private a-verdict
  {:format :design-verdict :verdict :strained :round 2 :design-seq 3
   :reason "one seam is under pressure"
   :invariants-held ["a total is rounded exactly once"]
   :needs "amend the invariant's wording to scope it to the act"})

(deftest the-verdict-pass-leaves-its-answer-in-the-report
  ;; The pass is the most expensive thing a run does and its answer used to
  ;; reach only the ledger — so a run whose ledger refused it, or that had no
  ;; ledger at all, spent minutes of an agent and recorded nothing anywhere.
  (let [r (report/with-verdict
            (drive [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
                    {:event :run-finalized :status :converged :at "t3"}])
            {:outcome :answered :ledger :appended :verdict a-verdict})]
    (is (= a-verdict (get-in r [:design-verdict :verdict]))
        "the verdict is carried whole, so a refusal can be diagnosed from the report alone")
    (is (= "answered" (get-in r [:design-verdict :outcome])))
    (is (= "appended" (get-in r [:design-verdict :ledger])))
    (is (= "t3" (:ended-at r))
        ":ended-at is when the REVIEW ended; the verdict judges the finished run and must not move it")))

(deftest a-verdict-the-ledger-refused-is-still-in-the-report
  (let [r (report/with-verdict
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:outcome :answered :ledger :refused :verdict a-verdict
             :because "Invalid event report — [:needs] :malli.core/extra-key"})]
    (is (= a-verdict (get-in r [:design-verdict :verdict])))
    (is (= "refused" (get-in r [:design-verdict :ledger])))
    (is (str/includes? (get-in r [:design-verdict :because]) "extra-key")
        "a refusal names what the write contract objected to — it is a nido bug, not a bad verdict")))

(deftest a-pass-that-answered-nothing-still-says-it-ran
  (let [r (report/with-verdict
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:outcome :no-answer :because "its answer carried no verdict"})]
    (is (= "no-answer" (get-in r [:design-verdict :outcome]))
        "a pass that burned its budget and produced nothing is distinguishable from one that never ran")
    (is (not (contains? (:design-verdict r) :verdict)))
    (is (not (contains? (:design-verdict r) :ledger)))))

(deftest the-verdict-survives-the-round-trip-through-json
  (let [parsed (through-json (report/with-verdict
                               (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                               {:outcome :answered :ledger :appended :verdict a-verdict}))]
    (is (= "strained" (get-in parsed [:design-verdict :verdict :verdict])))
    (is (= ["a total is rounded exactly once"]
           (get-in parsed [:design-verdict :verdict :invariants-held]))
        "the sealed report is what a reader of the run opens, so the verdict has to be legible there")))

(deftest the-verdict-summary-is-the-headline-a-reader-gets-without-the-report
  ;; The analysis payload has to state it, because the run dir it would
  ;; otherwise be read out of is normally gone by then.
  (let [r (report/with-verdict
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:outcome :answered :ledger :appended
             :verdict (assoc a-verdict
                             :findings-classified
                             [{:finding "f1 — the sum" :as :implementation}
                              {:finding "f2 — the rounding" :as :implementation}
                              {:finding "f3" :as :baseline}]
                             :unraised [{:where "a.clj:3" :what "nobody raised it"}])})]
    (is (= "strained" (:design-verdict (report/verdict-summary r #{"f1" "f2"}))))
    (is (= 3 (:verdict-implementation (report/verdict-summary r #{"f1" "f2"})))
        "the implementation findings still owed, plus the defects no round raised:
         repair on the BRANCH the run dispatched nobody for")
    (is (= 1 (:verdict-implementation (report/verdict-summary r #{})))
        "a finding the run already settled is the loop working, not repair it
         owes — counted, `sound + 0` was unreachable for a run that fixed anything")))

(deftest the-summary-counts-the-invariants-the-judge-could-not-verify
  (let [r (report/with-verdict
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:outcome :answered :ledger :appended
             :verdict (assoc a-verdict :invariants-unverified
                             [{:invariant "linux-unchanged" :missing "the Linux run"}])})]
    (is (= 1 (:verdict-unverified (report/verdict-summary r #{})))
        "an owed verification must reach the headline, which is all a board reader sees"))
  (is (not (contains? (report/verdict-summary
                       (report/with-verdict
                         (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                         {:outcome :answered :ledger :appended :verdict a-verdict})
                       #{})
                      :verdict-unverified))))

(deftest the-summary-counts-the-defects-no-round-raised-apart
  ;; Summed into the kept count, two :unraised rows read `2 kept` on a run whose
  ;; every ruling was `fix`: a decision nobody made.
  (let [summary (fn [v] (report/verdict-summary
                         (report/with-verdict
                           (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                           {:outcome :answered :ledger :appended :verdict v})
                         #{}))]
    (is (= 2 (:verdict-unraised (summary (assoc a-verdict :unraised
                                                [{:where "a.clj:3" :what "one"}
                                                 {:where "b.clj:9" :what "two"}]))))
        "one per located defect, so the headline can put them on the open side")
    (is (= 1 (:verdict-unraised (summary (assoc a-verdict :verdict :invalidated
                                                :unraised [{:where "a.clj:3" :what "one"}]))))
        "a decision's rows are no more decided than a sound verdict's")
    (is (not (contains? (summary a-verdict) :verdict-unraised))
        "the :needs beside them is advice and names no defect")
    (is (not (contains? (summary (assoc a-verdict :unraised [])) :verdict-unraised)))))

(deftest a-carried-verdict-says-so-in-the-summary
  (let [r (report/with-verdict
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:outcome :answered :ledger :appended
             :verdict (assoc a-verdict :carried-from 18
                             :findings-classified [{:finding "b0229ac9" :as :implementation}])})]
    (is (= {:design-verdict "strained" :verdict-implementation 0
            :verdict-advice "amend the invariant's wording to scope it to the act" :design-carried-from 18}
           (report/verdict-summary r #{}))
        "an earlier run's classification is not this run's repair, and a reader
         has to know no judge read this run's code")))

(deftest a-pass-that-decided-nothing-summarises-to-nothing
  ;; Absence rather than a zero. A run whose ledger has no design record and one
  ;; whose judge came back `sound` are different, and a summary that flattened
  ;; them would put the first in the payload as a verdict it never got.
  (is (nil? (report/verdict-summary
             (report/with-verdict (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                                  {:outcome :no-answer :because "its answer carried no verdict"})
             #{})))
  (is (nil? (report/verdict-summary (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                                    #{}))))

(deftest the-verdict-summary-reads-a-report-that-has-been-through-json
  ;; The same value is keywords in the process that folded it and strings once
  ;; persisted. A reader that only knew the first would answer 0 implementation
  ;; findings exactly where the report has outlived its run.
  (let [sealed (through-json (report/with-verdict
                               (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                               {:outcome :answered :ledger :appended
                                :verdict (assoc a-verdict :findings-classified
                                                [{:finding "f1" :as :implementation}])}))]
    (is (= {:design-verdict "strained" :verdict-implementation 1
            :verdict-advice "amend the invariant's wording to scope it to the act"}
           (report/verdict-summary sealed #{"f1"})))))

;; ---- the rest of what the run's tail wrote --------------------------------

(deftest the-review-entrys-fate-is-in-the-report-beside-the-verdicts
  ;; The `:review` entry is the loop's memory: the next run reads its open list,
  ;; its standing needs and the verdict filed beside it. A refusal went to the
  ;; stderr of whoever ran the loop, which the run dir does not keep, so a run
  ;; whose entry never landed left artifacts identical to one whose did — while
  ;; the next run silently inherited the run before it.
  (let [r (report/with-review-entry
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:ledger :refused :ws-id "ws-1"
             :because "Invalid event review — [:status] :malli.core/invalid-type"})]
    (is (= "refused" (get-in r [:review-entry :ledger])))
    (is (= "ws-1" (get-in r [:review-entry :ws-id]))
        "named, because the workstream is where an analysis has to go and look")
    (is (str/includes? (get-in r [:review-entry :because]) "invalid-type")))
  (let [r (report/with-review-entry
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:ledger :appended :ws-id "ws-1"})]
    (is (= "appended" (get-in r [:review-entry :ledger])))
    (is (not (contains? (:review-entry r) :because))
        "an entry that landed owes no reason")))

(deftest the-review-entrys-fate-survives-the-round-trip-through-json
  (is (= {:ledger "no-workstream"}
         (:review-entry (through-json (report/with-review-entry
                                        (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                                        {:ledger :no-workstream}))))
      "the sealed report is what a reader of the run opens"))

(deftest a-deviation-stamp-says-which-layers-took-it
  ;; The stamp rewrites a commit on the reviewed branch, which an analysis of
  ;; the run may not go and read. It is best-effort per layer, so a partial
  ;; stamp shows only as the difference between the two lists.
  (let [r (report/with-deviations
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:owed ["voice-core" "voice-api"] :stamped ["voice-core"]})]
    (is (= ["voice-core" "voice-api"] (get-in r [:deviations :owed])))
    (is (= ["voice-core"] (get-in r [:deviations :stamped]))
        "voice-api ships an unqualified claim, and nothing else in the run says so"))
  (let [r (report/with-deviations
            (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
            {:owed ["voice-core"] :stamped [] :because "jj is unwell"})]
    (is (= "jj is unwell" (get-in r [:deviations :because])))))

(deftest a-run-with-no-deviation-says-nothing-about-stamping
  ;; Absence rather than two empty lists: `0 of 0 stamped` reads like a failure.
  (is (not (contains? (report/with-deviations
                        (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                        {:owed [] :stamped []})
                      :deviations))))

;; ── What an abort leaves in the report ──────────────────────────────────────

(deftest a-drift-refusal-reaches-the-reports-reason
  ;; The fix stage computes the revision the reviewers read and the one it
  ;; found, refuses on the difference, and until this key existed neither number
  ;; left the ctx: `report.json` held "reason": null on the one status whose
  ;; whole content is a pair of revisions.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :run-finalized :status :workspace-drifted
                   :ctx {:drift {:reviewed-at "8f1c0a3d" :now "2b7e49c1"}}
                   :at "2026-06-30T14:04:00Z"}])]
    (is (= {:reviewed-at "8f1c0a3d" :now "2b7e49c1"} (get-in r [:reason :drift])))))

(deftest a-fix-phase-that-never-ran-names-the-layers-it-was-owed
  ;; Otherwise it is a phase with an empty fix list and nothing beside it, which
  ;; is exactly what a round with no work at all produces. The only other record
  ;; of a fixer that never ran is the ABSENCE of its log from the run dir.
  (let [r  (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                    :at "2026-06-30T14:00:00Z"}
                   {:event :phase-started :iter 1 :phase :fix :at "2026-06-30T14:03:00Z"}
                   {:event :phase-finished :iter 1 :phase :fix
                    :ctx {:iter 1 :history []
                          :unattempted [{:layer "audio-start" :handed ["07f8a5ee"]}]}
                    :at "2026-06-30T14:03:01Z"}])
        ph (first (get-in r [:rounds 0 :phases]))]
    (is (= [{:layer "audio-start" :handed ["07f8a5ee"]}] (:unattempted ph)))))

(deftest applied-reshapes-remembers-what-the-context-forgot
  ;; A context is rebuilt every round, so a fold made in round 2 is gone from
  ;; the terminal value by the time a round 4 ends. The report is the only value
  ;; that holds the whole run — which is why this reads it rather than the ctx.
  (let [r {:rounds [{:round 2
                     :phases [{:phase "warden"}
                              {:phase "reshape"
                               :reshapes [{:title "the doc-ordering seam"
                                           :outcome "fold" :applied? true}
                                          {:title "unreachable span"
                                           :outcome "span-has-holes"}]}]}
                    {:round 4 :phases [{:phase "reshape" :reshapes []}]}]}
        [a :as all] (report/applied-reshapes r)]
    (is (= 1 (count all)) "a refused recut moved nothing and is a park, not a rewrite")
    (is (= "fold" (:outcome a)))
    (is (= 2 (:round a))
        "which round rewrote the stack — the revisions a reader holds moved with it")))

;; ---- the report a run leaves when its process disappears ------------------

(deftest a-run-that-ended-has-nothing-in-flight
  ;; `in-flight` is what the reconciler asks instead of trusting `:status`, and
  ;; the two must not be able to disagree: finalizing closes the round and
  ;; stamps the status in one fold, so a report holding a verdict must answer
  ;; nil here or that verdict is overwritable.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :review :at "2026-06-30T14:00:01Z"}
                  {:event :phase-finished :iter 1 :phase :review
                   :ctx {:findings []} :at "2026-06-30T14:02:00Z"}
                  {:event :run-finalized :status :clean :ctx {}
                   :at "2026-06-30T14:02:01Z"}])]
    (is (nil? (report/in-flight r)))))

(deftest what-a-dead-run-stopped-in-is-the-phase-that-was-still-open
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :review :at "2026-06-30T14:00:01Z"}
                  {:event :phase-finished :iter 1 :phase :review
                   :ctx {:findings [{:id "1"}]} :at "2026-06-30T14:02:00Z"}
                  {:event :phase-started :iter 1 :phase :fix :at "2026-06-30T14:02:01Z"}])]
    (is (= {:round 1 :phase "fix"} (report/in-flight r))
        "fix is the one phase whose agents rewrite the tree, so which phase it
         was is what a later claimant decides on")))

(deftest an-orphan-is-dated-when-it-was-last-seen-not-when-it-was-noticed
  ;; A run's :ended-at is a fact about the run. Stamping the reconciler's clock
  ;; would date every orphan to whenever somebody next reviewed the branch —
  ;; which can be days later, and is the reading `:started-at` is compared to.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :fix :at "2026-06-30T14:02:01Z"}])
        o (report/orphaned r "2026-06-30T14:06:00Z")]
    (is (= "orphaned" (:status o)))
    (is (= "2026-06-30T14:06:00Z" (:ended-at o)))
    (is (= {:round 1 :phase "fix"} (get-in o [:reason :orphaned]))
        "where a finished run carries what it judged, an orphan carries where it
         stopped — it reached no judgement to carry")
    (is (= "orphaned" (get-in o [:rounds 0 :status])))
    (is (= "orphaned" (get-in o [:rounds 0 :phases 0 :status]))
        "a phase still saying `running` is what the renderer draws a spinner
         for, so a terminal report would animate a stage that stopped hours ago")
    (is (= "2026-06-30T14:06:00Z" (get-in o [:rounds 0 :phases 0 :ended-at])))))

(deftest an-orphan-that-died-between-rounds-leaves-its-closed-rounds-alone
  ;; Only what was still open is restamped. A round the run closed itself
  ;; reached a status of its own, and overwriting it with `orphaned` would lose
  ;; the one thing that round did report.
  (let [r {:status "running"
           :rounds [{:round 1 :status "continued" :ended-at "t9"
                     :phases [{:phase "fix" :status "ok" :ended-at "t9"}]}]}
        o (report/orphaned r "2026-06-30T14:06:00Z")]
    (is (= "orphaned" (:status o)))
    (is (= "continued" (get-in o [:rounds 0 :status])))
    (is (nil? (:reason o))
        "nothing was in flight, so there is no phase to name")))

(deftest an-orphan-names-the-process-that-died
  ;; The settle runs in another process, often days later; the host stamped at
  ;; start is the only record of which process stopped answering.
  (let [host {:pid 412 :parent-pid 400 :parent-command "claude" :core {:run "ws-1"}}
        r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :fix :at "2026-06-30T14:02:01Z"}])
        r (assoc r :host host)
        o (report/orphaned r "2026-06-30T14:06:00Z")]
    (is (= {:round 1 :phase "fix" :host host} (get-in o [:reason :orphaned])))
    (is (= host (get-in o [:rounds 0 :host])) "the round closed for it says whose it was")))

(deftest a-stopped-run-names-no-dead-process
  ;; A person's stop is the run recording its own end: nothing died.
  (let [r (-> (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                       :at "2026-06-30T14:00:00Z"}
                      {:event :phase-started :iter 1 :phase :review :at "2026-06-30T14:00:01Z"}])
              (assoc :host {:pid 412}))
        o (report/interrupted r "2026-06-30T14:03:00Z")]
    (is (nil? (get-in o [:reason :interrupted :host])))
    (is (nil? (get-in o [:rounds 0 :host])))))

(deftest the-host-a-caller-stamps-survives-run-started
  (let [seeded (report/init {:run-id "review-1" :cwd "/w" :base "main" :started-at "t0"
                             :host {:pid 412}})
        r (report/apply-event seeded {:event :run-started :run-id "review-1" :cwd "/w"
                                      :base "main" :at "t1"} nil)]
    (is (= {:pid 412} (:host r)))))

;; ---- coverage ------------------------------------------------------------

(defn- reviewed-rows
  "A report whose only round holds one review phase over `rows`."
  [rows]
  {:status "running"
   :rounds [{:round 1 :status "running"
             :phases [{:phase "review" :status "running" :layers rows}]}]})

(deftest a-target-counts-as-read-only-once-a-reviewer-answered-for-it
  ;; The two are the answers this run reached ITSELF: a reviewer came back, and
  ;; an empty diff there was nothing to answer about.
  (is (= {:reviewed 2 :skipped 0}
         (report/coverage (reviewed-rows [{:label "a" :status "reviewed"}
                                          {:label "c" :status "nothing-to-review"}])))))

(deftest a-target-whose-reviewer-was-refused-is-not-a-target-it-read
  ;; Six launches refused at the door for quota published `6 targets read`, and
  ;; the analysis gate spent an hour of Opus on the strength of it.
  (is (= {:reviewed 0 :skipped 0}
         (report/coverage (reviewed-rows [{:label "a" :status "error"}
                                          {:label "stack" :status "error"}])))
      "an errored reviewer answered nothing about its target")
  (is (= {:reviewed 1 :skipped 0}
         (report/coverage
          {:rounds [{:round 1 :phases [{:phase "review" :layers [{:label "a" :status "reviewed"}]}]}
                    {:round 2 :phases [{:phase "review" :layers [{:label "a" :status "error"}]}]}]}))
      "a target read in round one and lost in round two was still read by this run"))

(deftest a-target-a-run-never-got-to-is-not-a-target-it-read
  ;; The miscount two gates spend an agent session on. A run killed inside its
  ;; first review phase leaves the row it was on saying `running` and the rows
  ;; behind it saying `pending`; counted as read, the briefing opens `1 targets
  ;; read this run` about a run in which zero were.
  (is (= {:reviewed 0 :skipped 0}
         (report/coverage (reviewed-rows [{:label "stack" :status "running"}
                                          {:label "a" :status "pending"}])))
      "neither read here nor remembered from an earlier run — the two numbers
       do not partition the targets, and inventing a partition is what put a
       never-opened row into :reviewed")
  (is (= {:reviewed 0 :skipped 0}
         (report/coverage (reviewed-rows [{:label "stack" :status "orphaned"}])))
      "and restamping the row terminal must not make it count: `orphaned` says
       the run stopped, not that it answered"))

(deftest a-target-the-cache-answered-for-in-every-round-is-skipped
  (is (= {:reviewed 1 :skipped 1}
         (report/coverage
          {:rounds [{:phases [{:phase "review"
                               :layers [{:label "a" :status "reviewed"}
                                        {:label "b" :status "skipped"}]}]}
                    {:phases [{:phase "review"
                               :layers [{:label "a" :status "skipped"}
                                        {:label "b" :status "skipped"}]}]}]}))
      "a layer opened in any round carries this run's verdict; only one skipped
       throughout is a verdict remembered from before"))

;; ---- the orphan restamp reaches the rows ---------------------------------

(deftest an-orphan-leaves-no-target-row-claiming-to-be-under-way
  ;; `running` is what the renderer draws a spinner for and `pending` is what
  ;; `coverage` used to count as read, so a row left in either is both a
  ;; terminal report that animates and a run overstating what it covered.
  (let [r (reviewed-rows [{:label "stack" :status "running"}
                          {:label "a" :status "pending"}
                          {:label "b" :status "skipped"}])
        o (report/orphaned r "2026-06-30T14:06:00Z")
        rows (get-in o [:rounds 0 :phases 0 :layers])]
    (is (= ["orphaned" "orphaned" "skipped"] (mapv :status rows))
        "only what was still in flight is restamped — a row the cache answered
         for reached a status of its own, and overwriting it would lose it")
    (is (= 3 (count rows))
        "restamped rather than dropped: the round names every target before it
         reviews any of them, so the rows are what say what this run set out to
         read")))

(deftest an-orphan-leaves-the-rows-of-a-phase-that-finished-alone
  ;; It died in `fix`, so its reviewers had already answered. Restamping their
  ;; rows would erase the one part of the run that did complete.
  (let [r {:status "running"
           :rounds [{:round 1 :status "running"
                     :phases [{:phase "review" :status "ok"
                               :layers [{:label "a" :status "reviewed" :findings 2}]}
                              {:phase "fix" :status "running"}]}]}
        o (report/orphaned r "2026-06-30T14:06:00Z")]
    (is (= "reviewed" (get-in o [:rounds 0 :phases 0 :layers 0 :status])))
    (is (= "orphaned" (get-in o [:rounds 0 :phases 1 :status])))))

;; ---- a run somebody stopped ----------------------------------------------

(deftest a-stopped-run-records-that-it-was-stopped
  ;; The commonest way a person ends a loop used to leave a report saying
  ;; `running` for the life of the run dir — the shape a crash leaves — so the
  ;; next claimant reconciled it as an orphan and bought an analysis session to
  ;; read a run that had nothing to say.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :review
                   :at "2026-06-30T14:00:01Z"}
                  {:event :targets-resolved :iter 1 :at "2026-06-30T14:00:02Z"
                   :targets [{:label "stack" :stack? true} {:label "a" :index 1}]}
                  {:event :run-interrupted :at "2026-06-30T14:00:03Z"}])]
    (is (= "interrupted" (:status r))
        "a decision, told apart from the accident `orphaned` names — a crash, a
         SIGKILL and a closed lid run no nido code on the way out and still
         reach the reconciler")
    (is (= "2026-06-30T14:00:03Z" (:ended-at r)))
    (is (= {:round 1 :phase "review"} (get-in r [:reason :interrupted]))
        "where it stopped, since it reached no judgement to carry")
    (is (= "interrupted" (get-in r [:rounds 0 :status])))
    (is (= ["interrupted" "interrupted"]
           (mapv :status (get-in r [:rounds 0 :phases 0 :layers])))
        "a row left `running` animates in a terminal report, and one left
         `pending` is a target claimed as covered by a run that never opened it")
    (is (= {:reviewed 0 :skipped 0} (report/coverage r))
        "and neither row counts as read: the run answered for nothing")))

(deftest a-stopped-run-is-final-and-nothing-later-may-restate-it
  ;; The reap comes after the note, and destroying a reviewer unblocks the
  ;; thread that was reading it. That thread then spends the reap's five-second
  ;; grace unwinding, and a :run-finalized out of it would republish the
  ;; interrupt as a verdict the loop reached — which is analysed like any other.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :review
                   :at "2026-06-30T14:00:01Z"}
                  {:event :run-interrupted :at "2026-06-30T14:00:03Z"}
                  {:event :phase-errored :iter 1 :phase :review
                   :error "stream closed" :at "2026-06-30T14:00:04Z"}
                  {:event :run-finalized :status :review-failed :ctx {}
                   :at "2026-06-30T14:00:05Z"}])]
    (is (= "interrupted" (:status r)))
    (is (= "2026-06-30T14:00:03Z" (:ended-at r))
        "the run ended when it was stopped, not when its unwinding finished")
    (is (nil? (get-in r [:rounds 0 :phases 0 :error]))
        "the reap's own consequences are not findings about the branch")))

(deftest a-run-stopped-mid-amend-keeps-what-its-amendment-moved
  ;; An amender stopped after the ledger took its amendment never finishes its phase, and the
  ;; phase's delta was written only on finishing — so the report said the round moved nothing
  ;; while the next run judged exactly what it moved.
  (let [judged (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                   (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
                   (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                        :ctx {:record {:format :baseline-review :verdict :falsified}
                                              :findings [] :judged-seq 16 :appended-seq 17}} nil))
        amending (report/apply-event judged {:event :phase-started :iter 1 :phase :amend :at "t3"} nil)
        stopped  (report/apply-event amending {:event :run-interrupted :at "t4"
                                               :amend-delta {:changed ["c1"]}} nil)
        amend    (last (get-in stopped [:rounds 0 :phases]))]
    (is (nil? (report/amend-judged-seq judged))
        "between phases nothing is being amended, so there is no amendment to look for")
    (is (= 16 (report/amend-judged-seq amending))
        "the entry an amendment in flight supersedes is the one its round's judge read")
    (is (= ["interrupted" {:changed ["c1"]}] [(:status amend) (:delta amend)])
        "the phase still reads as stopped, and says what its appended amendment moved")
    (is (nil? (:delta (last (get-in (report/apply-event judged {:event :run-interrupted :at "t4"
                                                                :amend-delta {:changed ["c1"]}} nil)
                                    [:rounds 0 :phases]))))
        "a delta is never pinned on a judge phase: only an amend in flight appended anything")))

(deftest a-run-stopped-mid-repair-is-left-for-the-reconciler
  ;; The one thing a stopped run leaves behind that the next run has to be told
  ;; about, and a report still saying `running` is the only channel that tells
  ;; it. Closing it here would hand the next claimant a branch nobody signed
  ;; off, silently.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :fix
                   :at "2026-06-30T14:02:01Z"}])]
    (is (nil? (report/interrupted r "2026-06-30T14:03:00Z")))
    (let [stamped (report/apply-event r {:event :run-interrupted :at "2026-06-30T14:03:00Z"}
                                      clock)]
      (is (= "running" (:status stamped))
          "left open, so the refusal that protects a tree left mid-repair still
           fires for the next claimant")
      (is (= "fix" (:phase (report/in-flight stamped))))
      (is (= "2026-06-30T14:03:00Z" (:interrupted-at stamped))
          "and stamped, because the report alone reads the same after a
           person's stop as after a crash — the difference is what the next
           reader needs")
      (is (= stamped (report/apply-event stamped {:event :run-finalized :status :fix-launch-failed
                                                  :ctx {} :at "2026-06-30T14:03:04Z"}
                                         clock))
          "the reap turns the killed fixer into a launch that never started;
           folding the unwinding would publish a person's stop as a machinery
           failure")
      (testing "and whoever settles it seals it as the person's stop"
        (let [closed (report/settled stamped "2026-06-30T15:00:00Z")]
          (is (= "interrupted" (:status closed)))
          (is (= "2026-06-30T14:03:00Z" (:ended-at closed))
              "when it was stopped, not when somebody next noticed"))))))

(deftest a-run-nobody-stopped-is-settled-as-an-orphan
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :fix
                   :at "2026-06-30T14:02:01Z"}])
        closed (report/settled r "2026-06-30T14:09:00Z")]
    (is (= "orphaned" (:status closed))
        "a crash runs no nido code on the way out, so nothing says a person
         decided anything — the accident label is the honest one")
    (is (= "2026-06-30T14:09:00Z" (:ended-at closed)))))

(deftest a-fix-phase-keeps-its-account-while-it-runs
  ;; A run killed on its fourth fixer used to publish `0 repairs dispatched`
  ;; over the three that landed: the phase folded its account once, at the end
  ;; the kill never reached.
  (let [fix {:layer "a1" :commit "c1" :handed ["h1"] :fixed-count 1}
        r   (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                     :at "2026-06-30T14:00:00Z"}
                    {:event :phase-started :iter 1 :phase :fix :at "2026-06-30T14:02:01Z"}
                    {:event :fix-progress :iter 1 :at "2026-06-30T14:02:02Z"
                     :ctx {:unattempted [{:layer "a1" :handed ["h1"]}
                                         {:layer "a2" :handed ["h2"]}]}}
                    {:event :fix-progress :iter 1 :at "2026-06-30T14:03:00Z"
                     :ctx {:history [{:iter 1 :fixes [fix] :fixed-count 1}]
                           :fixes [fix]
                           :unattempted [{:layer "a2" :handed ["h2"]}]}}
                    {:event :fix-progress :iter 1 :at "2026-06-30T14:03:01Z"
                     :fixing {:layer "a2" :handed ["h2"] :op "op-9"}
                     :ctx {:history [{:iter 1 :fixes [fix] :fixed-count 1}]
                           :fixes [fix]
                           :unattempted [{:layer "a2" :handed ["h2"]}]}}])
        ph  (get-in r [:rounds 0 :phases 0])]
    (is (= "running" (:status ph)) "an account so far is not a finished phase")
    (is (= [fix] (:fixes ph)) "the landed repair is on the report before the phase ends")
    (is (= {:layer "a2" :handed ["h2"] :op "op-9"} (:fixing (report/in-flight r)))
        "the fixer in flight and the operation that undoes it — what a stop
         mid-repair leaves that the tree cannot say")
    (is (= 1 (:fix-attempts (:summary (report/settled r "2026-06-30T14:09:00Z"))))
        "the dispatch count an orphan publishes is the one its fixers earned")
    (testing "and finishing replaces the account whole"
      (let [done (report/apply-event r {:event :phase-finished :iter 1 :phase :fix
                                        :at "2026-06-30T14:05:00Z"
                                        :ctx {:history [{:iter 1 :fixes [fix] :fixed-count 1}]
                                              :fixes [fix]}}
                                     clock)
            ph   (get-in done [:rounds 0 :phases 0])]
        (is (nil? (:fixing ph)) "no fixer is in flight in a finished phase")
        (is (nil? (:unattempted ph))
            "a layer the progress listed as owed and the finish reached must not
             stay listed as never attempted")))))

(deftest a-fix-row-from-before-handed-counts-its-landed-repairs
  ;; A report from before rows carried `:handed`, re-summarized when it is
  ;; settled: counting `:handed` alone published 0 repairs over seven landed.
  (let [r {:rounds [{:round 1 :phases [{:phase "fix" :fixes [{:layer "a" :fixed-count 3}
                                                             {:layer "b" :handed [] :fixed-count 2}]}]}]
           :status "running"}]
    (is (= 3 (:fix-attempts (:summary (report/settled r "t")))))
    (is (report/account-lost? {:status "running"
                               :rounds [{:round 1 :status "running"
                                         :phases [{:phase "fix" :status "running"}]}]})
        "a running fix phase with no account at all has a dispatch count nobody
         recorded, which is unknown rather than zero")))

(deftest a-report-rebuilds-the-rulings-a-dead-run-was-holding
  (let [r {:status "running"
           :rounds [{:round 1 :status "running"
                     :phases [{:phase "review" :status "ok"
                               :findings [{:id "f1" :title "Leaks" :file "a.clj" :line-start 3}]}
                              {:phase "warden" :status "ok"
                               :rulings [{:id "f1" :handle "h1" :disposition "fix"
                                          :owner-layer "a1"}]}
                              {:phase "fix" :status "running"
                               :fixes [{:layer "a1" :commit "c" :handed ["h1"]}]}]}]}
        final (report/as-final r)]
    (is (= [{:id "f1" :title "Leaks" :file "a.clj" :line-start 3 :handle "h1"
             :disposition :fix :owner-layer "a1"}]
           (:findings final))
        "a ruling is joined to what it ruled on, with the keyword every reader
         of a disposition compares")
    (is (= [{:layer "a1" :commit "c" :handed ["h1"]}] (:fixes final)))
    (is (false? (:review-aborted? final)))))

(deftest a-report-rebuilds-a-finding-its-fixer-settled-absent
  ;; The fix phase rules too. Rebuilt from the warden's rulings alone, the settled
  ;; finding comes back :fix and owed, and the round that landed nothing drops out
  ;; of the history it is the only record of.
  (let [round (fn [n phases] {:round n :status "ok" :phases phases})
        r {:status "running"
           :rounds [(round 1 [{:phase "review" :status "ok"
                               :findings [{:id "f1" :title "Leaks" :file "a.clj"}]}
                              {:phase "warden" :status "ok"
                               :rulings [{:id "f1" :disposition "fix"}]}
                              {:phase "fix" :status "ok"
                               :declined [{:layer nil :handed ["f1"]
                                           :absent [{:id "f1" :disposition "closed"
                                                     :authority "absent-at-head"
                                                     :because "gone at a.clj:3"}]}]}])
                    (round 2 [{:phase "review" :status "ok" :findings []}
                              {:phase "warden" :status "ok" :rulings []}])]}
        final (report/as-final r)]
    (is (= [[:closed "absent-at-head"]]
           (mapv (juxt :disposition :authority) (mapcat :findings (:history final)))))))

(deftest a-run-that-already-ended-is-not-restamped-as-stopped
  ;; A loop finalizes its report and then keeps going — the ledger entry, the
  ;; design verdict, the analysis envelope. Ctrl-C anywhere in there must not
  ;; discard the verdict it reached.
  (let [r (drive [{:event :run-started :run-id "review-1" :cwd "/w" :base "main"
                   :at "2026-06-30T14:00:00Z"}
                  {:event :phase-started :iter 1 :phase :review
                   :at "2026-06-30T14:00:01Z"}
                  {:event :run-finalized :status :clean :ctx {}
                   :at "2026-06-30T14:05:00Z"}])]
    (is (nil? (report/interrupted r "2026-06-30T14:05:01Z")))
    (is (= "clean" (:status (report/apply-event
                             r {:event :run-interrupted :at "2026-06-30T14:05:01Z"}
                             clock))))))

(deftest standing-carries-what-the-last-run-left-and-what-the-yardstick-lacks
  ;; A run named a misattached design record as standing; the next, quiet run
  ;; had no warden and wrote an entry with no trace of it.
  (let [prior {:what "the wrong design record was attached" :why-no-finding "a person checks"}
        off   {:what "the design record names none of this stack"}]
    (is (= [prior off]
           (:standing (report/stopped-on {:carry {:inherited-standing [prior]}
                                          :off-yardstick off})))
        "a quiet run carries the last run's standing, beside its own yardstick item")
    (is (= [{:what "still true"}]
           (:standing (report/stopped-on {:warden {:standing [{:what "still true"}]}
                                          :carry {:inherited-standing []}})))
        "a warden shown the list answered it: what it left out is gone")
    (is (= [prior]
           (:standing (report/stopped-on {:warden {:standing [prior]}
                                          :carry {:inherited-standing [prior]}})))
        "an item restated verbatim is one item")))

(deftest the-report-says-which-inherited-rows-left-the-run-unresolved
  ;; report.json read `unresolved` with a null reason and a clean last round;
  ;; the rows that decided the status were in the ledger entry and nowhere here.
  (let [ctx {:owed [{:id "f1" :title "this run's" :disposition :fix}
                    {:id "75dde695" :title "Apply the byte limit" :where "c.clj:328"
                     :disposition :fix :layer "core" :inherited true :handed true}]}]
    (is (= [{:id "75dde695" :title "Apply the byte limit" :where "c.clj:328"
             :disposition :fix :layer "core"}]
           (:inherited (report/stopped-on ctx))))
    (is (nil? (report/stopped-on {:owed [{:id "f1" :title "this run's"}]}))
        "the run's own remainder is in its rounds already")))

(deftest a-record-round-held-on-one-reading-is-not-clean
  ;; report.json rounds[2].status "clean" over a round whose verdict stood on a first reading, in a
  ;; run that then ended :max-iters — read as the round that ended the run, it was not one.
  (let [r (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
              (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
              (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                   :ctx {:record {:verdict :sufficient :read-once ["a"]}
                                         :findings []}} nil)
              (report/apply-event {:event :run-finalized :status :owed-second-reading
                                   :ctx {:owed-reading {:seq 4 :read-once ["a"]}} :at "t3"} nil))]
    (is (= "read-once" (:status (first (:rounds r)))))
    (is (= {:seq 4 :read-once ["a"]} (get-in r [:summary :owed-reading]))
        "the report names what the run still owed a reading of")))

(deftest a-fix-ruling-no-fixer-was-launched-for-is-on-the-reason
  ;; The cap ended a run after its warden ruled a sweep-bearing fix, and the report recorded no
  ;; trace of it: the next run re-ruled the finding with the sweep order gone.
  (let [ctx {:iter 3
             :findings [{:id "a" :handle "h1" :disposition :fix :owner-layer "lower"}
                        {:id "b" :handle "h2" :disposition :fix :owner-layer "upper" :sweep true
                         :because "every command returning a Persistence row" :title "t"}
                        {:id "c" :handle "h3" :disposition :park}]
             :carry {:fixer-launches {"lower" [{:round 3 :handed ["h1"] :ran? true}]
                                      "upper" [{:round 2 :handed ["h2"] :ran? true}]}}}]
    (is (= [{:id "h2" :title "t" :owner-layer "upper" :sweep true
             :because "every command returning a Persistence row"}]
           (report/ruled-not-dispatched ctx))
        "launched this round is dispatched; launched in an EARLIER round is not this ruling")
    (is (= (report/ruled-not-dispatched ctx) (:ruled-not-dispatched (report/stopped-on ctx))))
    (is (nil? (report/stopped-on (update ctx :findings (partial filterv #(not= "h2" (:handle %))))))
        "a run whose rulings all reached a fixer says nothing about it")))

(deftest a-run-stopped-between-rounds-matches-launches-against-its-last-round
  ;; review-93796fdb: stopped before round 8, its round-7 fixer handed f26a4fa7 was reported
  ;; "ruled, never dispatched" because the launches were matched against round 8.
  (let [ctx {:iter 8 :stopped "the run's wall clock of 1000ms ran out before round 8"
             :history [{:iter 6} {:iter 7}]
             :findings [{:id "a" :handle "f26a4fa7" :disposition :fix :owner-layer "lower"}
                        {:id "b" :handle "h2" :disposition :fix :owner-layer "upper"}]
             :carry {:fixer-launches {"lower" [{:round 7 :handed ["f26a4fa7"] :ran? true}]}}}]
    (is (= ["h2"] (mapv :id (report/ruled-not-dispatched ctx)))
        "the fixer handed it in the round its findings came from dispatched it")))

(deftest a-run-the-loop-stopped-says-why-on-its-reason
  (let [why "the run's wall clock of 900000ms (cut to its core turn's deadline) leaves 400000ms, less than the 600000ms its shortest round took, so round 3 did not start"]
    (is (= why (:stopped (report/stopped-on {:status :timed-out :error why :stopped why}))))
    (is (nil? (:stopped (report/stopped-on {:status :timed-out :error "codex was killed on its launch :budget"})))
        "a stage's throw is no stop of the loop's")))

(deftest a-cap-on-owed-readings-is-on-the-reason
  (is (= {:read-once ["lower"]}
         (:owed-reading (report/stopped-on {:owed-reading {:read-once ["lower"]}})))))

(deftest a-judge-phase-says-which-readings-and-runs-it-continued
  ;; Watched: a 1-round run that stopped sufficient had paired six single readings from a dead
  ;; run's entry, and its report held checks/confirmed/settled with nothing naming that entry.
  (let [r  (-> (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
               (report/apply-event {:event :phase-started :iter 1 :phase :judge :at "t1"} nil)
               (report/apply-event {:event :phase-finished :iter 1 :phase :judge :at "t2"
                                    :ctx {:record {:format :baseline-review :verdict :sufficient
                                                   :confirmed ["c1"]
                                                   :paired-with [{:id "c1" :seq 34 :ws-id "ws-1" :run-id "baseline-loop-dead"}]
                                                   :contradicts-read-once [{:id "c2" :seq 34 :ws-id "ws-1"}]
                                                   :contradicts-held-clause [{:clause "c3#2" :seq 33}]}
                                          :continues [{:run-id "baseline-loop-dead" :status "interrupted"}]
                                          :knock-ons [{:id "c2" :seq 34 :ws-id "ws-1" :moved ["c4"]}]
                                          :findings []}} nil))
        ph (first (:phases (first (:rounds r))))]
    (is (= [{:id "c1" :seq 34 :ws-id "ws-1" :run-id "baseline-loop-dead"}] (:paired-with ph))
        "why the round could end the run is the pairing, and the report is where a reader looks first")
    (is (= [{:id "c2" :seq 34 :ws-id "ws-1"}] (:contradicts-read-once ph)))
    (is (= [{:clause "c3#2" :seq 33}] (:contradicts-held-clause ph))
        "a clause held earlier in the run and ruled false here is a confirmation withdrawn, said where it happened")
    (is (= [{:run-id "baseline-loop-dead" :status "interrupted"}] (:continues ph))
        "a run picking up where another died says so, with how that one ended")
    (is (= [{:id "c2" :seq 34 :ws-id "ws-1" :moved ["c4"]}] (:knock-ons ph))
        "a refutation of a subject reopened by its sibling's amendment reads as that knock-on, not as the judge contradicting entry 34"))
  (let [[_ ph] (design-judge-phase {:format :design-decision :recommend :proceed :confirmed ["c1"]})]
    (is (not-any? #(contains? ph %) [:paired-with :contradicts-read-once :contradicts-held-clause :continues :knock-ons])
        "absent when the run continued nothing")))

(deftest the-target-names-what-a-record-run-was-pointed-at
  (let [r (report/with-subject (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})
                               {:seq 4 :named? true :newest-at-start 6
                                :skipped {:seq 6 :supersedes-subject? true}})]
    (is (= {:seq 4 :named? true :newest-at-start 6 :skipped {:seq 6 :supersedes-subject? true}}
           (get-in r [:target :subject]))
        "which entry the run was pointed at, and the newer one it was pointed past, are on the target")
    (is (= "/w" (get-in r [:target :cwd])) "beside what the target already pins"))
  (let [r (report/init {:run-id "r" :cwd "/w" :base nil :started-at "t0"})]
    (is (= r (report/with-subject r nil)) "a run with no subject to name leaves the target alone")))

(deftest targets-resolved-carries-the-stack-since-the-last-review-entry-onto-the-target
  ;; Watched: a run re-reviewed a stack reshaped after the previous run — a new transport layer,
  ;; domain reverted to its pre-fix hash — and :target recorded `layers: 3`.
  (let [previous {:seq 30 :layers [{:label "domain" :patch-hash "4e746c49"}]
                  :delta {:added ["transport"] :removed [] :changed []
                          :reverted [{:label "domain" :from "4e746c49" :to "b435bc54"}]}
                  :line "added transport · reverted domain (4e746c49→b435bc54)"}
        r (-> (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
              (report/apply-event {:event :targets-resolved :iter 1 :at "t1" :base-rev "B" :files []
                                   :targets [{:label "domain" :stack? false :status "pending" :index 1}
                                             {:label "transport" :stack? false :status "pending" :index 2}]
                                   :previous previous} nil))]
    (is (= previous (get-in r [:target :previous]))
        "the previous entry's layers and the delta against them are on the target, not in two run dirs")
    (is (= 2 (get-in r [:target :layers])))
    (let [r2 (report/apply-event r {:event :targets-resolved :iter 2 :at "t2" :base-rev "B" :files []
                                    :targets [{:label "domain" :stack? false :status "pending" :index 1}]} nil)]
      (is (= previous (get-in r2 [:target :previous]))
          "a later round, which sends none, leaves round 1's reading standing"))))

(deftest a-round-a-stale-park-stopped-before-reading-is-not-clean
  ;; The stop now comes before the round reads anything, so the round has no
  ;; rows, no findings and no warden — the exact shape of a clean round.
  (let [r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 4 :phase :review :at "t1"}
            {:event :phase-finished :iter 4 :phase :review :at "t2"
             :ctx {:findings [] :parks-stood ["edc1d304"] :unfixable ["edc1d304"]
                   :status :unfixable}}
            {:event :run-finalized :status :unfixable
             :ctx {:findings [] :unfixable ["edc1d304"]} :at "t3"}])
        round  (first (:rounds r))
        review (some #(when (= "review" (:phase %)) %) (:phases round))]
    (is (= ["edc1d304"] (:parks-stood review)))
    (is (= "unfixable" (:status round)))
    (is (true? (:review-aborted? (report/as-final r)))
        "it read nothing, so the round before's repairs are still unchecked")))

(deftest a-round-stopped-before-its-repairs-reads-unfixable-and-read
  ;; The round reviewed and ruled; the stop came after the warden, ahead of any
  ;; repair, because the park it carries would stop the next round.
  (let [ruled [{:id "aa11" :title "x" :disposition :fix}]
        r (drive
           [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
            {:event :phase-started :iter 3 :phase :review :at "t1"}
            {:event :phase-finished :iter 3 :phase :review :at "t2"
             :ctx {:findings [{:id "aa11" :title "x"}]}}
            {:event :phase-started :iter 3 :phase :warden :at "t3"}
            {:event :phase-finished :iter 3 :phase :warden :at "t4"
             :ctx {:warden {:decision :continue} :findings ruled}}
            {:event :phase-started :iter 3 :phase :reshape :at "t5"}
            {:event :phase-finished :iter 3 :phase :reshape :at "t6"
             :ctx {:findings ruled :parks-stood ["edc1d304"] :unfixable ["edc1d304"]
                   :status :unfixable}}
            {:event :run-finalized :status :unfixable
             :ctx {:findings ruled :unfixable ["edc1d304"]} :at "t7"}])
        round   (first (:rounds r))
        reshape (some #(when (= "reshape" (:phase %)) %) (:phases round))]
    (is (= ["edc1d304"] (:parks-stood reshape)))
    (is (= "unfixable" (:status round)) "not `continued`: nothing was repaired")
    (is (false? (:review-aborted? (report/as-final r)))
        "the stopping round read the branch, so the fold reads it as the last check")))

(deftest a-standing-verdicts-needs-is-flagged-as-owed
  (let [summary (fn [v] (report/verdict-summary
                         (report/with-verdict
                           (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                           {:outcome :answered :ledger :appended :verdict v})
                         #{}))]
    (is (= "Run the live suite." (:verdict-advice (summary {:verdict :sound :reason "r" :round 1
                                                            :needs "Run the live suite. Then the soak."})))
        "nothing else routes a standing verdict's advice to a person, and the headline carries one line of it")
    (is (nil? (:verdict-advice (summary {:verdict :invalidated :reason "r" :round 1 :needs "supersede"
                                         :invariants-broken [{:invariant "i" :finding "f"}]})))
        "a decision's needs reaches a person through the gate already")
    (is (nil? (:verdict-advice (summary {:verdict :sound :reason "r" :round 1}))))))

(deftest an-invariant-not-owed-yet-is-not-counted-owed
  (is (not (contains? (report/verdict-summary
                       (report/with-verdict
                         (report/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"})
                         {:outcome :answered :ledger :appended
                          :verdict {:verdict :sound :reason "r" :round 1
                                    :invariants-pending [{:invariant "one-writer" :missing "phase 2"}]}})
                       #{})
                      :verdict-unverified))
      "ten of twelve `verifications owed` were invariants the plan does not hold until its last phase"))

(deftest a-round-s-design-check-is-on-its-review-phase-even-when-satisfied
  (testing "a satisfied check raises no finding and so has no row; without this its duration is
            on no line of the report"
    (let [r (drive
             [{:event :run-started :run-id "r" :cwd "/w" :base "main" :at "t0"}
              {:event :phase-started :iter 1 :phase :review :at "t1"}
              {:event :phase-finished :iter 1 :phase :review :at "t2"
               :ctx {:findings [] :design-check {:status "satisfied" :ms 143000}}}])
          review (first (:phases (first (:rounds r))))]
      (is (= {:status "satisfied" :ms 143000} (:design-check review)))
      (is (empty? (:layers review)) "and it is no layer of the stack"))))
